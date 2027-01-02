# How a join is maintained: the join rule and the index each step keeps

A pattern step is a join of the bindings that reach it with the rows
of its source, and one transaction can change either side or both. The
**join rule** says which rows each changed side meets on the other.
To apply the rule without running the earlier steps again, each
pattern step keeps an index of the bindings that have reached it.
Those indexes are the state that the steps of a view hold between
transactions.

The examples use the three employees and the view `:seniors` of
[Signed changes](differential.md#steps). `db1` is the database after
Bob's first raise, from $95,000 to $105,000, which brought him into
the view.

```clojure
(require '[evacol.core :as d])

;; The three employees.
(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The engineers who earn at least 100000.
(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

;; The view, and then Bob's first raise, from 95000 to 105000.
(def db0 (d/materialise db :seniors seniors))
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))

(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
```

## A change on one side of a join meets the rows on the other { #join-rule }

A pattern step has a
[left input and a right input](differential.md#steps). The
**join rule** gives the change in the step's output as the sum of two
terms. The symbol `⋈` means “joined with”.

```text
change in join = (change in left ⋈ new right)
               + (old left ⋈ change in right)
```

* The first term takes each changed binding on the left and finds its
  matches in the source **as it is after the transaction**.
* The second term takes each changed row of the source and finds its
  matches among the left bindings **as they were before the
  transaction**.

Using the new right in one term and the old left in the other counts
the case where both sides change exactly once. The first term already
includes it, because the new right contains the right's changes. The
second term would count it again if it read the new left.

Weights multiply across the join. A binding of weight `2` joined with
a removed row of weight `-1` gives an output of weight `-2`. Outputs
that are equal then
[add their weights](maintain-cancellation.md#cancellation).

Each step applies the rule to its own inputs. A step whose two inputs
are both unchanged is skipped. A later step can still have work,
because its source may have changed when nothing reached it from the
left.

## A changed fact enters through the second term { #which-term }

A changed fact is a change to the right input of the step that reads
its attribute, so it enters the pipeline through the second term of
that step. What the step puts out is a change to the left input of the
next step, and it travels on through the first term.

For example, the transaction below gives Bob his second raise, from
$105,000 to $115,000, and corrects his name. The two salary changes
enter at step 2 and cancel at step 3, so step 4 receives nothing on
its left. Its source did change, and the second term joins the two
`:name` changes with the binding for 102 that the step already holds.

```clojure
;; Bob's second raise and a new name, in one transaction.
(def renamed (d/with db1 [{:db/id 102 :salary 115000 :name "Robert"}]))

;; Step 2 puts out the salary changes, and step 4 the name changes.
(get-in renamed [:work :seniors :stage-deltas]) ;; => [0 2 0 2]
(:view-changes renamed)
;; => {:seniors {[102 "Bob"] -1 [102 "Robert"] 1}}
```

A change of department shows both terms at work. Moving Bob to Sales
replaces a `:dept` fact. Step 1 uses the second term. The removed fact
`[102 :engineering]` joins with the starting binding the step holds
and gives `?e = 102` with `-1`. The added fact `[102 :sales]` doesn't
fit the pattern. From there the change travels on the left. Steps 2
and 4 use the first term and look up Bob's salary and name in the
database after the transaction.

```clojure
;; Bob moves to Sales: one :dept fact is replaced.
(def moved (d/with db1 [{:db/id 102 :dept :sales}]))

;; Two changes enter at step 1, and one, the removal of Bob, leaves every step.
(get-in moved [:changes :dept])
;; => {[102 :engineering] -1 [102 :sales] 1}
(get-in moved [:work :seniors :stage-deltas]) ;; => [1 1 1 1]
(:view-changes moved) ;; => {:seniors {[102 "Bob"] -1}}
```

<details markdown="1">
<summary>When both inputs of a step change in one transaction</summary>

The transaction below is applied to `db0`, where Bob earns $95,000 and
is not in the view. It moves him to Sales and raises his salary to
$105,000. At step 2 the left input changes, because `?e = 102` arrives
with `-1`, and so does the source, because Bob's `:salary` fact is
replaced.

* The first term joins the left change with the new source. Bob's
  salary is now 105000, so it gives `?e = 102, ?pay = 105000` with
  `-1`.
* The second term joins the two salary changes with the old left
  input, which still holds Bob. It gives `?e = 102, ?pay = 95000`
  with `-1` and `?e = 102, ?pay = 105000` with `+1`.

The two changes for 105000 add up to zero. What remains is the removal
of `?e = 102, ?pay = 95000`, the one binding that existed before the
transaction and does not exist after it. The predicate rejects it, as
it did when the view was built, and the view is untouched.

Had the second term read the new left input, which no longer holds
Bob, it would have given nothing. The `-1` for 105000 would then have
passed the predicate and taken out of the view a row that was never in
it.

```clojure
;; In db0, Bob moves to Sales and gets a raise in one transaction.
(def both (d/with db0 [{:db/id 102 :dept :sales :salary 105000}]))

;; One change leaves steps 1 and 2, and the predicate of step 3 rejects it.
(get-in both [:work :seniors :stage-deltas]) ;; => [1 1 0 0]
(:view-changes both) ;; => {}
```

</details>

## Each pattern step keeps an index of its left input { #what-a-step-retains }

**Each pattern step keeps an index of its left input**: every binding
that has reached the step, with its weight, grouped by the values the
step uses to find rows in its source, which are the binding's **key**.
The second term of the join rule reads this index. It is what lets a
changed fact find the bindings it joins with, without the earlier
steps running again.

A binding is in the index because it reached the step, whether or not
it goes on to appear in the result. Step 2 of `:seniors` holds Maya
and Bob, the two engineers, from the moment the view is built. Bob
earns too little to be in the result, yet his raise finds his binding
there under the key 102.

A step replaces its index after it has computed its output, which is
how the second term sees the old left input. A step whose left input
didn't change keeps the index it had. Predicates and expressions keep
nothing, because their output depends on one binding at a time.

[`d/explain`](differential.md#explain) reports the number of keys in
each step's index as `:left-keys`. The first raise adds one key to
step 4, which holds the engineers who passed the test.

```clojure
;; The keys in the index of each step, before and after the first raise.
(mapv :left-keys (:steps (d/explain db0 :seniors))) ;; => [1 2 0 1]
(mapv :left-keys (:steps (d/explain db1 :seniors))) ;; => [1 2 0 2]
```

These indexes are part of what a view costs in memory, with its
support counts and its result. Their size follows the number of
bindings that reach each step, not the size of the result, so a clause
that rejects many rows is cheaper early in `:where` than late. The
order of the steps is the
[order of the clauses](execution.md#clause-order).

All of this state is immutable and belongs to the database value, as
the view's result does. A transaction builds new state for the steps
that changed and shares the rest with the earlier database. Two
databases made from the same parent each carry their own.

The changes that pass from one step to the next are not state. They
are working data of one transaction: a flat array that holds each
binding followed by its weight, written by one step, read by the next
and dropped when the transaction ends. Nothing that can be altered is
kept in the database value or returned to a caller.

## A view keeps the arrangements its steps read { #arrangements-kept-by-a-view }

A step does not keep its source. It reads the source from the database
value by the [access path](execution-paths.md#access-paths) chosen when the
query was compiled, for example by entity ID in the EV table or
through a [reverse index](indexes.md#reverse-index). A pattern step
that must find rows by something other than entity ID, where no
reverse index exists, reads an
[arrangement](execution-paths.md#arrangements). A view builds its
arrangements when it is registered, stores them in the database value
and updates each one in every transaction that changes its source. An
arrangement is part of what the view costs in memory, as the indexes
of its steps are.

For example, the view below pairs the employees who share a
department. Its second step knows `?d` and needs every entity with
that department, and `:dept` has no reverse index. `d/explain` reports
the access path of each pattern step as `:access`.

```clojure
;; Pairs of employees who share a department, each pair once.
(def same-dept
  '[:find ?a ?b
    :where
    [?a :dept ?d]
    [?b :dept ?d]
    [(< ?a ?b)]])

(def paired (d/materialise db :same-dept same-dept))

(d/view paired :same-dept) ;; => #{[101 102]}
;; The access path of each step. The predicate has none.
(mapv :access (:steps (d/explain paired :same-dept)))
;; => [:scan :arranged nil]
```

## How this differs from the original differential dataflow { #relation-to-differential-dataflow }

EvaCol takes two ideas from differential dataflow: changes that
carry signed weights, and indexes that a join keeps between updates.
It applies them to one batch of net changes between two database
values, which for a view kept in the database is one transaction. A
[live query](live-lifetime.md#missed-edits) that missed a few transactions
receives their summed changes as one batch.

The [original model](https://www.microsoft.com/en-us/research/publication/composable-incremental-and-iterative-data-parallel-computation-with-naiad/)
also records when each change applies. That lets a computation tell an
update to its input from a new iteration of a loop. EvaCol leaves
this out.

* **No times.** Every change in the pipeline belongs to the one batch
  being applied. The before and after of the join rule are the two
  database values.
* **No general recursion.** A view can't read itself. The one
  recursive computation, the [transitive closure](recursion.md#closure)
  of a reference attribute, is built in.
* **No distributed progress tracking and no separate runtime.** The
  pipeline is written in ClojureScript, is held as immutable data and
  runs synchronously.
