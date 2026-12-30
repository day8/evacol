# How a view is maintained: signed changes through the query's steps

A [materialised view](views.md) is not recomputed when the database
changes. Its query is compiled into a pipeline of **steps**, one for
each clause of `:where`. A transaction enters the pipeline as
**signed changes**: each fact it removed, with a weight of `-1`, and
each fact it added, with a weight of `+1`. Every step turns the
changes in its input into the changes in its output and passes those
to the next step. What leaves the last step is the change to the
view's result.

The technique is called **differential dataflow**. The dataflow is the
pipeline of steps. It is differential because only changes travel
along it. The work a transaction causes follows from the facts it
changed and the rows those facts join with, not from the size of the
database.

## A view is a pipeline of steps { #steps }

`d/materialise` compiles each clause of the query into one step, in
the order the clauses are written. `d/q` compiles a query in the same
way, then [evaluates it once](execution.md) and keeps nothing. A view
keeps its steps and their working state in the database value. Two
things add to the picture later on this page: [an `or`](#or) is one
step that holds a pipeline for each branch, and
[a collection input](#inputs) is a step of its own. A call to a
[rule](query-rules.md#rules) adds nothing. It is replaced by the clauses
of the rule before any step is made, so the steps are those of the
query written out.

A step has up to two inputs.

* The **left input** is the [bindings](eav.md#patterns) produced by
  the step before it. The first step receives a single starting
  binding, which holds the view's scalar inputs and is otherwise
  empty.
* The **right input** is the rows of the step's **source**: the EV
  table of the attribute a pattern names, or the result of the view a
  view clause names. Only a pattern has a right input.

A pattern step joins its two inputs. For each binding on the left it
finds the rows on the right that agree with it, and it extends the
binding with the pattern's other variables. A predicate step passes on
the bindings that satisfy its test. An arithmetic expression passes on
each binding with one more variable. After the last step, a
**projection** turns each binding into a result row by taking the
values of the `:find` variables.

For example, the query of the view `:seniors` lists the engineers who
earn at least $100,000. It compiles to four steps.

| Step | Clause | Left input binds | Source | Output binds |
| ---: | --- | --- | --- | --- |
| 1 | `[?e :dept :engineering]` | nothing | `:dept` | `?e` |
| 2 | `[?e :salary ?pay]` | `?e` | `:salary` | `?e`, `?pay` |
| 3 | `[(>= ?pay 100000)]` | `?e`, `?pay` | none | `?e` |
| 4 | `[?e :name ?name]` | `?e` | `:name` | `?e`, `?name` |

Step 3 passes on `?e` alone because nothing after it uses `?pay`.
[Cancellation](#cancellation) depends on that.

Registering the view is the first run of the pipeline, not a separate
algorithm. The starting binding enters step 1 as one addition, each
step finds its matches in the whole database, and the rows that come
out are the first result. The code below registers `:seniors` on the
three employees used across this guide.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(def db0 (d/materialise db :seniors seniors))

(d/view db0 :seniors) ;; => #{[101 "Maya"]}
```

One kind of view does not run this pipeline. A view in the
[value-count form](maintain-aggregates.md#value-counts) is built and updated
from one count for each value, so it keeps no index of its left input
and reports `:left-keys` as 0.

## A transaction arrives as signed changes { #signed-changes }

A **signed change** is a row with a **weight**. A weight of `+1` says
the row was added and `-1` says it was removed. The changes a
transaction makes to an attribute are its changed facts, each an
`[entity value]` pair with its weight. Replacing a value is two
changes, the old fact with `-1` and the new fact with `+1`. The
changes are net for the whole transaction, so an edit that restates
the current value is no change at all.

The same form is used at every point of the pipeline. A step receives
the changed facts of its source as changes to its right input. It
receives the changes that left the step before it as changes to its
left input, where the rows are bindings. The changes that leave the
projection are result rows with a weight of `+1` or `-1`. The
[transaction report](transaction-reference.md#report-keys) that `d/with`
returns shows the first under `:changes` and the last under
`:view-changes`.

For example, Bob's raise from $95,000 to $105,000 replaces one
`:salary` fact. The report's `:work` entry counts the changes that
left each of the four steps, as
[`:stage-deltas`](#stage-deltas).

```clojure
(def first-raise (d/with db0 [{:db/id 102 :salary 105000}]))
(def db1 (:db-after first-raise))

(get-in first-raise [:changes :salary])
;; => {[102 95000] -1 [102 105000] 1}
(get-in first-raise [:work :seniors :stage-deltas]) ;; => [0 2 1 1]
(:view-changes first-raise) ;; => {:seniors {[102 "Bob"] 1}}
```

The two salary changes are all that enters the pipeline.

| Step | What leaves it | Count |
| ---: | --- | ---: |
| 1 | Nothing. No `:dept` fact changed. | 0 |
| 2 | Both changes join with Bob's binding. `?e = 102, ?pay = 95000` has `-1` and `?e = 102, ?pay = 105000` has `+1`. | 2 |
| 3 | Only 105000 passes the test. `?e = 102` has `+1`. | 1 |
| 4 | The name is looked up. `?e = 102, ?name = "Bob"` has `+1`. | 1 |

The projection turns the last change into the row `[102 "Bob"]` with
`+1`, and Bob enters the view. Maya's and Nora's facts take no part.

## Equal rows add their weights { #cancellation }

**Within one transaction, a step adds together the weights of equal
rows in its output. A row whose weights add up to zero is dropped.**
Nothing about that row reaches the next step. This is cancellation,
and it is how a transaction that changes facts can leave a view
untouched.

Rows become equal when the pipeline stops carrying the variable that
told them apart. Each step keeps in its output only the variables that
something later still needs: a later clause, `:find` or `:with`. A
variable is dropped after its last use. In `:seniors` the last use of
`?pay` is the predicate, so step 3 passes on `?e` alone.

For example, Bob's second raise, from $105,000 to $115,000, again
replaces one `:salary` fact. This time both salaries pass the test.
With `?pay` dropped, the output of step 3 is `?e = 102` with `-1` and
`?e = 102` with `+1`. They add up to zero.

```clojure
(def second-raise (d/with db1 [{:db/id 102 :salary 115000}]))
(def db2 (:db-after second-raise))

(get-in second-raise [:changes :salary])
;; => {[102 105000] -1 [102 115000] 1}
(get-in second-raise [:work :seniors :stage-deltas]) ;; => [0 2 0 0]
(:view-changes second-raise) ;; => {}
(identical? (d/view db1 :seniors) (d/view db2 :seniors)) ;; => true
```

Step 4 receives nothing and looks up no name. `:view-changes` is
empty, and the view's result is
[the same object](view-transactions.md#result-identity) as before.

![On the first raise, only Bob's new salary qualifies, so the name lookup receives +1 for ID 102. On the second, both salaries qualify. After dropping the amounts, −1 and +1 for 102 cancel before the lookup.](differential-dataflow.svg)

Cancellation depends on what the query returns. A variable named in
`:find` is needed to the end, so it is never dropped. The view below
is `:seniors` with `?pay` added to `:find`. The same second raise now
produces two different bindings at steps 2 to 4, and they can't
cancel.

```clojure
(def seniors-with-pay
  '[:find ?e ?name ?pay
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(def paid (d/materialise db1 :paid seniors-with-pay))
(def paid-raise (d/with paid [{:db/id 102 :salary 115000}]))

(get-in paid-raise [:work :paid :stage-deltas]) ;; => [0 2 2 2]
(:view-changes paid-raise)
;; => {:paid {[102 "Bob" 105000] -1 [102 "Bob" 115000] 1}}
```

A step can produce the same binding twice in four ways, and it looks
for equal rows only when one of them applies.

* **It drops a variable**, as step 3 of `:seniors` does.
* **Its pattern has a wildcard.** `[?e :skill _]` produces one binding
  for each skill of an entity, and they are all `?e` alone.
* **Both of its inputs changed.** The two terms of the
  [join rule](#join-rule) can produce one binding with opposite
  weights.
* **It is an [`or`](#or).** A binding that satisfies two branches
  arrives once from each.

Every other step produces a different binding for each change it
passes on. A table never holds a fact twice, so two bindings that a
pattern extends differ afterwards wherever the bindings or the facts
differed before. Such a step compares nothing, and its changes go to
the next step as they are. The last step can leave the adding to the
[projection](#support-counts), which adds weights as it counts, when
what it passes on is exactly the variables the projection reads.

## A change on one side of a join meets the rows on the other { #join-rule }

A pattern step is a join of its left input with its right input, and
either or both can change in one transaction. The **join rule** gives
the change in the step's output as the sum of two terms. The symbol
`⋈` means “joined with”.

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
that are equal then add, as described above.

Each step applies the rule to its own inputs. A step whose two inputs
are both unchanged is skipped. A later step can still have work,
because its source may have changed when nothing reached it from the
left.

Before any step runs, the view asks whether the transaction can reach
it at all. A changed fact can only produce a change through the second
term, at a step that reads its attribute and holds a binding it joins
with. So for each step that reads a changed attribute, the view looks
in the [index of the step's left input](#what-a-step-retains) for a
binding under the key of each changed fact. When no step holds one,
nothing can leave any step. No step runs, and the view's state and
result are the objects they were. An application with many views pays
this one search for each view that a transaction passes by. A view
with an [`or`](#or) or a [pulled column](#pulled-columns), and one in
the value-count form, does not ask and runs its steps.

For example, the transaction below gives Bob his second raise and
corrects his name. The salary changes cancel at step 3 as before, so
step 4 receives nothing on its left. Its source did change, and the
second term joins the two `:name` changes with the binding for 102
that the step already holds.

```clojure
(def renamed (d/with db1 [{:db/id 102 :salary 115000 :name "Robert"}]))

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
(def moved (d/with db1 [{:db/id 102 :dept :sales}]))

(get-in moved [:changes :dept])
;; => {[102 :engineering] -1 [102 :sales] 1}
(get-in moved [:work :seniors :stage-deltas]) ;; => [1 1 1 1]
(:view-changes moved) ;; => {:seniors {[102 "Bob"] -1}}
```

<details markdown="1">
<summary>When both inputs of a step change in one transaction</summary>

The transaction below moves Bob to Sales and gives him his second
raise. At step 2 the left input changes, because `?e = 102` arrives
with `-1`, and so does the source, because Bob's `:salary` fact is
replaced.

* The first term joins the left change with the new source. Bob's
  salary is now 115000, so it gives `?e = 102, ?pay = 115000` with
  `-1`.
* The second term joins the two salary changes with the old left
  input, which still holds Bob. It gives `?e = 102, ?pay = 105000`
  with `-1` and `?e = 102, ?pay = 115000` with `+1`.

The two changes for 115000 add up to zero. What remains is the removal
of `?e = 102, ?pay = 105000`, the one binding that existed before the
transaction and does not exist after it.

```clojure
(def both (d/with db1 [{:db/id 102 :dept :sales :salary 115000}]))

(get-in both [:work :seniors :stage-deltas]) ;; => [1 1 1 1]
(:view-changes both) ;; => {:seniors {[102 "Bob"] -1}}
```

</details>

## What a step retains { #what-a-step-retains }

**Each pattern step keeps an index of its left input**: every binding
that has reached the step, with its weight, grouped by the values the
step uses to find rows in its source. The second term of the join rule
reads this index. It is what lets a changed fact find the bindings it
joins with, without the earlier steps running again.

A binding is in the index because it reached the step, whether or not
it goes on to appear in the result. Step 2 of `:seniors` holds Maya
and Bob, the two engineers, from the moment the view is built. Bob
earns too little to be in the result, yet his raise finds his binding
there under the key 102.

A step replaces its index after it has computed its output, which is
how the second term sees the old left input. A step whose left input
didn't change keeps the index it had. Predicates and expressions keep
nothing, because their output depends on one binding at a time. A
pattern step inside a branch of an [`or`](#or) keeps its index like
any other.

[`d/explain`](#explain) reports the number of keys in each step's
index as `:left-keys`. The first raise adds one key to step 4, which
holds the engineers who passed the test.

```clojure
(mapv :left-keys (:steps (d/explain db0 :seniors))) ;; => [1 2 0 1]
(mapv :left-keys (:steps (d/explain db1 :seniors))) ;; => [1 2 0 2]
```

A step does not keep its source. It reads the source from the database
value by the [access path](execution.md#access-paths) chosen when the
query was compiled, for example by entity ID in the EV table, through
a [reverse index](indexes.md#reverse-index) or through an arrangement.

These indexes are part of what a view costs in memory, with its
arrangements, its support counts and its result. Their size follows
the number of bindings that reach each step, not the size of the
result, so a clause that rejects many rows is cheaper early in
`:where` than late. The order of the steps is the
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

### Arrangements kept by a view { #arrangements-kept-by-a-view }

A pattern step that must find rows by something other than entity ID,
where no reverse index exists, reads an
[arrangement](execution.md#arrangements). A view builds its
arrangements when it is registered, stores them in the database value
and updates each one in every transaction that changes its source.

For example, the view below pairs the employees who share a
department. Its second step knows `?d` and needs every entity with
that department, and `:dept` has no reverse index.

```clojure
(def same-dept
  '[:find ?a ?b
    :where
    [?a :dept ?d]
    [?b :dept ?d]
    [(< ?a ?b)]])

(def paired (d/materialise db :same-dept same-dept))

(d/view paired :same-dept) ;; => #{[101 102]}
(mapv :access (:steps (d/explain paired :same-dept)))
;; => [:scan :arranged nil]
```

## Projection and support counts { #support-counts }

The projection keeps a **support count** for every row of the result:
the number of bindings that currently produce that row. **A row enters
the result when its count rises from zero and leaves when its count
returns to zero.** A change that moves the count between two positive
numbers alters the count and nothing else. The result is untouched and
no change is reported.

Counts are needed because `:find` usually returns fewer variables than
the query binds, so several bindings can project to one row. The
weight of a binding carries the same information inside the pipeline.
When a step drops a variable, the bindings that differed only in that
variable become one binding whose weight is the sum of theirs.

For example, the view below lists the departments that have at least
one employee on $100,000 or more. After Bob's first raise, Engineering
is supported twice, by Maya and by Bob. Lowering Maya's salary takes
one supporter away and the row stays. Lowering Bob's as well takes the
last one away and the row leaves.

```clojure
(def six-figure-depts
  '[:find ?dept
    :where
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :dept ?dept]])

(def by-dept (d/materialise db1 :six-figure-depts six-figure-depts))

(d/view by-dept :six-figure-depts) ;; => #{[:engineering] [:sales]}

(def maya-cut (d/with by-dept [{:db/id 101 :salary 90000}]))

(get-in maya-cut [:work :six-figure-depts])
;; => {:stage-deltas [2 1 1] :output-count 0}
(d/view (:db-after maya-cut) :six-figure-depts)
;; => #{[:engineering] [:sales]}

(def bob-cut (d/with (:db-after maya-cut) [{:db/id 102 :salary 95000}]))

(get-in bob-cut [:work :six-figure-depts])
;; => {:stage-deltas [2 1 1] :output-count 1}
(get-in bob-cut [:view-changes :six-figure-depts])
;; => {[:engineering] -1}
```

The two transactions send the same number of changes through the same
steps. In both, one change reaches the projection:
`?dept = :engineering` with `-1`. The first lowers the support count
of `[:engineering]` from 2 to 1, and the second lowers it from 1 to 0.

An aggregate is computed from the same counts. The projection keeps
them for the rows that feed each group and updates a group from the
rows that entered or left it, as
[Maintaining aggregates](maintain-aggregates.md#maintained-aggregates)
describes.

## Negation compares existence before and after { #negation }

A [negated pattern](query-absence.md#negation), `(not […])`, keeps a binding
when no fact matches the pattern. **Its step compares whether a match
exists before the transaction with whether one exists after it.** The
step can't use the join rule, because the answer depends on whether
any match exists and not on how many there are.

For each lookup key that the transaction's changes touch, the step
looks for a match in the database before the transaction and in the
database after it.

* If the two answers agree, nothing is passed on.
* If a match has appeared, the bindings the step holds under that key
  are passed on with their weights negated. They no longer qualify.
* If the last match has gone, those bindings are passed on with their
  weights. They qualify now.

Because both tests read a complete database, a replacement never shows
the step a moment in which the fact is missing. A binding that arrives
on the left during the transaction is tested against the database
after it.

For example, the view below lists the employees who have no
department. Moving Bob to Sales removes one `:dept` fact for 102 and
adds another. A match exists before and after, so nothing leaves the
step. Retracting his department outright removes the only match, and
his row enters the view.

```clojure
(def unassigned
  '[:find ?e ?name
    :where
    [?e :name ?name]
    (not [?e :dept _])])

(def staffed (d/materialise db :unassigned unassigned))

(d/view staffed :unassigned) ;; => #{}

(def transfer (d/with staffed [{:db/id 102 :dept :sales}]))

(get-in transfer [:changes :dept])
;; => {[102 :engineering] -1 [102 :sales] 1}
(get-in transfer [:work :unassigned :stage-deltas]) ;; => [0 0]
(:view-changes transfer) ;; => {}

(def removal (d/with staffed [[:db/retract 102 :dept]]))

(get-in removal [:work :unassigned :stage-deltas]) ;; => [0 1]
(:view-changes removal) ;; => {:unassigned {[102 "Bob"] 1}}
```

## An `or` adds the changes of its branches { #or }

A [disjunction](query-or.md#or) compiles to one step that holds a
pipeline of its own for each branch. A changed binding that reaches
the step is sent down every branch. A changed fact goes to the pattern
steps inside the branches that read its attribute, and each of those
keeps an index of its left input as any pattern step does. **The
output of the step is the sum of what its branches put out.**

A sum adds weights. A binding that satisfies two branches leaves the
step with weight 2, one for each way of deriving it. Nothing after the
step has to know. A later step carries the weight along, and the
projection's [support count](#support-counts) turns it back into one
row. So the row is in the result once and an aggregate counts it once.
When one of the two branches stops holding, the weight falls from 2 to
1, the support count stays above zero and no change is reported. The
row leaves when its last branch lets go.

For example, the view below lists everyone who is in Engineering or
earns at least $100,000. Maya qualifies both ways. Moving her to Sales
takes one way from her, and the view is unchanged. Cutting her pay
then takes the other, and her row leaves.

```clojure
(def valued
  '[:find ?e
    :where
    [?e :salary ?pay]
    (or [?e :dept :engineering] [(>= ?pay 100000)])])

(def with-or (d/materialise db :valued valued))

(d/view with-or :valued) ;; => #{[101] [102] [103]}

(def moved (d/with with-or [{:db/id 101 :dept :sales}]))

(get-in moved [:work :valued])  ;; => {:stage-deltas [0 1] :output-count 0}
(:view-changes moved)           ;; => {}

(def lowered (d/with (:db-after moved) [{:db/id 101 :salary 90000}]))

(get-in lowered [:work :valued])         ;; => {:stage-deltas [2 1] :output-count 1}
(get-in lowered [:view-changes :valued]) ;; => {[101] -1}
```

In both transactions one change leaves the `or`: `?e = 101` with `-1`.
The first lowers the support count of `[101]` from 2 to 1, and the
second lowers it from 1 to 0. `:stage-deltas` has one number for the
whole `or`, whatever happens inside its branches.

An [`or-join`](query-or.md#or-join) works the same way, with one more
task. A variable that is local to a branch is dropped where the branch
ends. The bindings that differed only in that variable become one
binding whose weight is the sum of theirs, as when
[a step drops a variable](#cancellation) that nothing later uses.

## `get-else` is two branches that cannot both hold { #get-else }

An [optional value](query-absence.md#get-else) compiles to the step that an
`or` compiles to, with two branches. The first is the pattern
`[?e :attr ?v]`. The second is the negation `(not [?e :attr _])`
followed by an expression that binds the default. An entity either has
the fact or lacks it, so exactly one branch holds for each binding
that reaches the step, and its weight is never more than 1.

A fact that arrives moves an entity from one branch to the other. In
the database below Bob reports to Maya, and Nora has no manager.
Giving Nora her first manager takes the binding with the default out
of the second branch and puts the binding with the manager into the
first. Both changes leave the step, and the view reports one row that
left and one that entered.

```clojure
(def reporting
  (-> (d/empty-db {:name    {:type :string}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 120000}
                  {:db/id 102 :name "Bob"  :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :salary 105000}])))

(def bosses
  (d/materialise reporting :bosses
    '[:find ?name ?boss
      :where [?e :name ?name] [(get-else $ ?e :manager 0) ?boss]]))

(d/view bosses :bosses) ;; => #{["Maya" 0] ["Bob" 101] ["Nora" 0]}

(def promoted (d/with bosses [{:db/id 103 :manager 101}]))

(get-in promoted [:work :bosses])         ;; => {:stage-deltas [0 2] :output-count 2}
(get-in promoted [:view-changes :bosses]) ;; => {["Nora" 0] -1 ["Nora" 101] 1}
```

[`missing?`](query-absence.md#missing) is the negated pattern alone, and is
maintained as [any negation](#negation) is.

## A collection input is a source that never changes { #inputs }

A [collection or relation input](query-inputs.md#collection-inputs) is
fixed when the view is registered, so it is compiled into the pipeline
as a step of its own: a join whose right input is the rows of the
collection. A changed binding that reaches the step is joined with
those rows. Because the rows never change, the second term of the
[join rule](#join-rule) is always empty, and the step keeps no index
of its left input.

The step stands just before the first clause that names one of the
input's variables, so that the clause finds them bound. There is one
exception. When that clause is a pattern that can already find its
value by entity ID, the input step follows the pattern and tests the
value the pattern found. A collection of departments placed after
`[?e :dept ?dept]`, with `?e` bound, is then one lookup for each
entity and one test of membership, where binding the department first
would look each entity up once for every department.

An input that no clause names joins after the last clause when
`:find` or `:with` shows one of its variables. When nothing shows
them, its elements cannot change the result and it adds no step. An
input with no elements leaves the view empty for good, since no match
can start.

A scalar or a tuple input is not a step. Its values are in the
starting binding.

## Views that read other views { #views-on-views }

A step that reads another view through a
[view clause](view-composition.md#composing-views) receives that view's changed
rows on its right, as a pattern step receives changed facts.

To **advance** a view is to run its pipeline for one transaction.
**Views are advanced in the order in which they were registered.** A
view can read only views that were registered before it, so each view
is advanced after every view it reads and sees their final rows for
the transaction.

**A view is advanced only if one of its sources changed.** The sources
are the attributes and views named in its clauses. When the
transaction changed none of those attributes and none of those views
reported a change, the view is skipped. Its state and its result are
shared with the earlier database, and it has no entry in `:work`.

For example, `:headcount` counts the rows of `:seniors`. On Bob's
second raise `:seniors` cancels the change and reports nothing, so
`:headcount` is not advanced.

```clojure
(def counted
  (d/materialise db1 :headcount
    '[:find (count ?e) :where [(:view :seniors) ?e _]]))

(:work (d/with counted [{:db/id 102 :salary 115000}]))
;; => {:seniors {:stage-deltas [0 2 0 0] :output-count 0}}
```

A [derived attribute](derive.md#derive) is advanced in the same
way, and its changed rows are also written to its EV table.
`d/closure` is advanced in the same order by
[an algorithm of its own](recursion.md#how-closure-is-maintained).

## A pulled column is a last stage that keeps a map for each entity { #pulled-columns }

A view whose `:find` holds a
[pull expression](query-pull.md#pull-in-find) runs the pipeline above
unchanged. The clauses and the projection produce rows in which the
pulled column holds an entity ID. One more stage follows the
projection. It turns each row of IDs into the row of maps that the
view shows, and it is the only part of the view that knows about
maps.

For each pull expression the stage keeps three things.

* **The map of each entity** that a row pulls. An entity that stands
  in many rows has one map.
* **The rows that show each entity**, so that a changed map leads to
  the rows to replace.
* **The pulls that read each entity.** A flat pattern reads the pulled
  entity alone, and keeps nothing here. A pattern that
  [follows a reference](pull-references.md#nested) also reads the entities it
  reached, at any depth, and each of those leads back to the pulled
  entities whose maps read it. The entities that one pull read are the
  entities inside its map, since every map holds `:db/id`.

A transaction reaches the stage as two inputs: the rows of IDs that
entered and left, and the changed facts. The stage does five things
with them, in this order.

1. A row that left takes its row of maps out of the result.
2. Each changed fact names the entities whose maps may have changed.
   A fact `[e a v]` of an attribute that the pattern reads forwards
   was read by the pulls that read `e`. A fact of an attribute that
   the pattern reads backwards was read by the pulls that read `v`.
   The stage looks both up in the third relation above.
3. Those entities, and the entities of rows that entered, are pulled
   again in [one batch](pull-many.md#nested-batches). A new map that equals
   the old one is dropped and the old object is kept.
4. Each row that shows a map which did change is replaced: the old row
   leaves and the new one enters.
5. A row that entered is added with its maps, and an entity that no
   row shows any more is forgotten.

The view below, over the database of the
[`get-else` example](#get-else), shows the second step. It holds a
card for everyone who has a manager, which is Bob. His map read two
entities, Bob and Maya. A new salary for Maya changes a fact
of an attribute that the pattern does not name, so the view is not
advanced at all. A new name for her finds Bob's map through the
entities it read.

```clojure
(def carded
  (d/materialise reporting :cards
    '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :manager _]]))

(d/view carded :cards)
;; => #{[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}]}

(:work (d/with carded [{:db/id 101 :salary 125000}])) ;; => {}

(def new-name (d/with carded [{:db/id 101 :name "Maya R."}]))

(get-in new-name [:work :cards])
;; => {:stage-deltas [0] :output-count 2 :entities-pulled 1}
(get-in new-name [:view-changes :cards])
;; => {[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}] -1 [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya R."}}] 1}
```

`:stage-deltas` is all zeros, because no row of IDs changed: the
clause reads `:manager` and nobody's manager changed. `:output-count`
counts the rows of maps that entered and left. `:entities-pulled` is
the number of entities whose map the stage pulled in this transaction:
here Bob, whose map holds Maya's name.

**The work of the stage follows the change, not the view.** A
transaction costs one lookup for each changed fact of an attribute
the pattern reads, one pull for each entity whose map read a changed
entity, and one replaced row for each row that shows a changed map. A
view of ten thousand cards in which one name changes pulls the cards
that show that name. Renaming someone who is the manager in a
thousand cards pulls a thousand maps, since each of them did change.

Two kinds of pattern wake the view for a change to any attribute of
the database. They differ in what they then pull.

* **`*` reads every attribute.** The view pulls again the maps that
  read the changed entity, whatever the attribute. A map that comes
  out equal is dropped, and the result keeps its identity.
* **A [reverse reference](pull-references.md#reverse) depends on whether an
  entity exists.** `d/pull` shows the references to an entity only
  when the entity has a fact of its own. So the first fact of an
  entity, or the retraction of its last, can change a map whatever
  the attribute of that fact. For a changed fact of an attribute that
  the pattern does not name, the stage asks whether a map read the
  fact's entity and, if one did, whether the entity had a fact before
  the transaction and has one after it. That is at most three lookups
  for the fact. It pulls only when the answer changed, so an edit to
  an unrelated attribute of a team's member pulls nothing. A change to
  an attribute that the pattern names costs what it costs any pattern.

A view with a pulled column is advanced after every other view of the
transaction, so that a map which shows a
[derived attribute](derive.md) reads its final value. When a derived
attribute is registered or dropped later, no transaction reports the
facts that arrive or go. The views whose pattern holds `*` or a
reverse reference then pull every map again: `*` names one more
attribute or one fewer, and an entity whose only facts were of that
attribute comes into existence or goes out of it.

A row that leaves is not pulled. Its entity is forgotten with the row,
unless another row still shows it.

[`d/explain`](#explain) reports the stage under `:pulls`.

```clojure
(:pulls (d/explain carded :cards))
;; => [{:variable ?e :pattern [:name {:manager [:name]}] :entities 1 :entities-read 2}]
```

## An order is a stage that keeps every row in order and shows a window { #windows }

A view whose query has
[`:order-by`, `:limit` or `:offset`](query-order.md#order-and-limit) runs
the pipeline above unchanged. The clauses and the projection produce
the rows of the query as signed changes, as for any view. One more
stage follows the projection. It keeps the rows in order, and the
window it cuts from them is the result that the view shows.

The stage keeps two things.

* **Every row, in order.** The rows after the window are kept because
  one of them moves in when a row of the window leaves, and the rows
  before an offset because they decide where the window starts.
* **The window**, as the vector that `d/view` returns.

The rows are held in **chunks**: sorted arrays of up to 256 rows,
under one list of the chunks in order. A row is found by a binary
search of the list and then of one chunk. A change copies the list and
the chunks it lands in, and shares every other chunk with the state
before it, so an earlier database keeps its rows and a transaction
copies a few hundred references. The stage holds one reference for
each row beyond what the projection already keeps.

A transaction reaches the stage as the rows that entered and left the
projection. The stage does three things with them.

1. **It takes out each row that left and puts in each row that
   entered**, at the place the order gives it. When the change is one
   row in eight or more, the rows that stay and the rows that enter
   are sorted together instead, which reads every row once.
2. **It decides whether the window can have changed.** When the window
   is full and every changed row sorts after its last row, it cannot,
   and the stage stops. The result is the vector that was there.
3. **Otherwise it reads the window again from the chunks** and
   compares it with the window before, in one pass over the two. The
   rows found in one and not the other are the change that the view
   reports, and a row found in both stays the object it was.

A row has one place in the order, fixed by its own values, so a
window holds different rows whenever it holds them in a different
order. The stage never reports a row that only moved.

With a [pulled column](#pulled-columns), the stage that pulls follows
this one. It receives the window as rows of IDs, and the rows that
entered and left the window, so it pulls and keeps the entities of the
window alone. An edit to an entity below the window pulls nothing, and
the view reports [`:entities-pulled`](#pulled-columns) as `0` for it.
The one thing it does for a row outside the window is to test, as the
row enters the result, that each pulled position holds
[an entity ID](view-reference.md#pulled-column-limits). That reads the row and pulls
nothing.

A [form of `:find`](view-windows.md#window-forms) is made from the window
after both stages. The window is a vector already, so the collection
form takes the one value of each row and the tuple and the scalar form
take the first row, for which the stage keeps a window of one. Under
`:keys` the view keeps the maps in a second vector, each at the place
of its row. Both windows are in order and a row that stays is the same
object, so one pass pairs the new window with the one before: a row
found at its place keeps its map, and a map is made for each row that
entered. No row is hashed or looked up. The stage that pulls keeps
its rows of maps beside the rows of IDs in the same way, and makes a
row of maps again when an entity in it changed. A window that did not
change makes nothing.

```clojure
(def ranked
  (d/materialise db :best-paid
    '[:find ?pay ?name
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(:order (d/explain ranked :best-paid))
;; => {:by [[?pay :desc]] :limit 2 :offset 0 :rows-in-order 3}

(:view-changes (d/with ranked [{:db/id 102 :salary 99000}]))
;; => {}
(:view-changes (d/with ranked [{:db/id 102 :salary 110000}]))
;; => {:best-paid {[110000 "Bob"] 1 [105000 "Nora"] -1}}
```

The first raise leaves Bob below the window. His row is replaced among
the rows in order, the test in step 2 holds, and the view reports
nothing. The second raise puts his row inside the window, and Nora's
leaves.

The cost of a transaction follows from the three steps. Each changed
row costs a search and the copy of one chunk. A change at or before
the end of the window adds a pass over the window. Nothing in the
stage reads every row, unless the transaction changes an eighth of
them.

A window with no limit is the exception, because the window is then
every row from the offset on. Each transaction that changes the rows
reads all of them and builds a new vector. The figures below are for
one transaction that moves one row to the top, and a read of the view
after it. A view of the same rows with no order is beside them. They
were timed in Node on a release build, and
[the comparison](datascript-benchmarks.md#order-and-limit) records
the first two sizes in a browser.

| Rows in the view | No order | Window of 20 | No limit |
| ---: | ---: | ---: | ---: |
| 2,000 | 0.02 ms | 0.03 ms | 0.1 ms |
| 20,000 | 0.02 ms | 0.03 ms | 1 ms |
| 200,000 | 0.02 ms | 0.03 ms | 25 ms |

Those figures are for rows. A window shown as maps under `:keys`, or
with pulled maps, has a second vector to make beside the first, and
the pass that pairs the two costs a little more than the pass that
made the first. So a long window of maps costs two to two and a half
times what the same window of rows does. In Chromium, for one row
that enters at the top:

| The window | As rows | As maps under `:keys` |
| --- | ---: | ---: |
| 2,000 rows of 20,000 | 0.09 ms | 0.19 ms |
| Every row of 2,000 | 0.07 ms | 0.14 ms |
| Every row of 20,000 | 0.66 ms | 1.6 ms |

A window of 2,000 rows that each hold a pulled map costs 0.22 ms, and
0.30 ms when those rows are also maps under `:keys`, which is a pass
for each. A short window shows none of this: a window of 20 of the
same rows costs 34 µs as rows and 35 µs as maps under `:keys`.

## `:stage-deltas` counts the changes that left each step { #stage-deltas }

The `:work` entry of a transaction report has one entry for each view
that the transaction advanced. For a view made with `d/materialise` or
`d/derive`, that entry is a map with two keys.

* **`:stage-deltas`** is a vector with one number for each step, in
  the order of the clauses. Each number counts the distinct rows that
  left the step: the bindings in its output after variables were
  dropped and equal rows were added together, leaving out those whose
  weights came to zero. An `or` is one step and has one number.
* **`:output-count`** is the number of result rows that entered or
  left the view.

For a view in the value-count form, `:stage-deltas` has a single
entry, the number of values whose count changed, and `:output-count`
is as for any view. A closure reports counters of its own.

The code below applies two further transactions: a pay cut for Bob
from $95,000 to $85,000, and a new name for Nora. The table then
collects the numbers for `:seniors`.

```clojure
(def cut (d/with db0 [{:db/id 102 :salary 85000}]))

(get-in cut [:changes :salary]) ;; => {[102 95000] -1 [102 85000] 1}
(get-in cut [:work :seniors])   ;; => {:stage-deltas [0 2 0 0] :output-count 0}

(get-in (d/with db1 [{:db/id 103 :name "Norah"}]) [:work :seniors])
;; => {:stage-deltas [0 0 0 0] :output-count 0}
```

| Transaction | `:stage-deltas` | Effect on `:seniors` |
| --- | --- | --- |
| First raise, $95,000 to $105,000 | `[0 2 1 1]` | Bob enters. |
| Second raise, $105,000 to $115,000 | `[0 2 0 0]` | None. Both salaries pass, then cancel. |
| Second raise, with Bob renamed | `[0 2 0 2]` | `[102 "Robert"]` replaces `[102 "Bob"]`. |
| Bob moves to Sales | `[1 1 1 1]` | Bob leaves. |
| Pay cut, $95,000 to $85,000 | `[0 2 0 0]` | None. Neither salary passes. |
| Nora renamed | `[0 0 0 0]` | None. Nora is not an engineer. |

**A zero says that nothing left the step. It does not say that the
step did no work.** In the second raise and in the pay cut, step 3
tested two salaries. When Nora was renamed, step 4 searched its index
for a binding under 103 and found none. The other three zeros of that
transaction mark steps that were skipped, because neither of their
inputs changed. The number alone can't tell the two cases apart.

**The counts don't say why nothing left a step.** The second raise and
the pay cut have the same counts. In the raise both salaries pass the
test and then cancel. In the cut neither passes. Telling rejection
from cancellation needs the signed facts in `:changes` as well,
because they hold the salaries.

**A view with no entry was not advanced.** That differs from an entry
of all zeros, such as the one for Nora's new name, where the view was
advanced and nothing left any step.

## `d/explain` describes a view's steps and state { #explain }

`(d/explain db name)` returns a map that describes how the view named
`name` reads its sources and how much each step retains. It reads the
view's state and changes nothing. A name the database doesn't have
throws `Unknown view`.

| Key | Value |
| --- | --- |
| `:dependencies` | The set of attributes and views the view reads. |
| `:rows` | The number of rows in the result. |
| `:form` | For a view whose query asks for a [form other than rows](view-forms.md#forms): `:collection`, `:tuple` or `:scalar`, and `:relation` for rows as maps. |
| `:names` | For a view with `:keys`, `:strs` or `:syms`, the key of each position. |
| `:steps` | A vector with one map for each step, for a view made with `d/materialise` or `d/derive`. |
| `:value-counts` | For a view in the value-count form, a map of its `:attribute` and its number of `:groups`. |
| `:order` | For a view with an [order, a limit or an offset](#windows), a map of its order terms under `:by`, its `:offset`, its `:limit` when it has one, and the number of `:rows-in-order` that it keeps. |
| `:closure` | For a closure, the reference attribute it follows. |
| `:pulls` | For a view with [pulled columns](#pulled-columns), a vector with one map for each pull expression: its `:variable`, its `:pattern`, the number of `:entities` it holds a map for and the number of `:entities-read` by those pulls. |

Each map in `:steps` has the keys below. A key that doesn't apply to
the step is absent.

| Key | Value |
| --- | --- |
| `:kind` | `:pattern`, `:expression`, `:or` or `:input`. A predicate is an expression. |
| `:branches` | For an `or`, a vector with one entry for each branch: the vector of that branch's steps, each described by these same keys. |
| `:get-else` | For the step of a [`get-else`](#get-else), which is described as an `or` of two branches, a map of its `:attribute` and its `:default`. |
| `:variables` | For an input step, the variables its collection or relation binds. |
| `:elements` | For an input step, the number of distinct rows it was given. |
| `:source` | The attribute or view a pattern reads. |
| `:negative?` | Whether a pattern is negated. |
| `:cols` | The positions of the source row that are known when the step runs. For an attribute, `0` is the entity ID and `1` is the value. For an input step, the positions among its `:variables`. |
| `:access` | The pattern's [access path](execution.md#access-paths), one of six keywords. An input step has `:given`. |
| `:expr` | The form of a predicate or expression. |
| `:scan-filter` | The operator and constant of a predicate that the first step applied during its scan when the view was built. |
| `:retain` | The variables the step's output keeps. Present when a variable bound so far is no longer needed. |
| `:left-keys` | The number of keys in the step's index of left bindings. |

For example, these are the parts of the result for `:seniors` after
the first raise. Step 2 looks up `:salary` by entity ID and holds two
keys. Step 3 is the predicate, and it keeps `?e` alone.

```clojure
(dissoc (d/explain db1 :seniors) :steps)
;; => {:dependencies #{:dept :salary :name} :rows 2}
(get-in (d/explain db1 :seniors) [:steps 1])
;; => {:kind :pattern :source :salary :cols [0] :negative? false :access :entity :left-keys 2}
(get-in (d/explain db1 :seniors) [:steps 2])
;; => {:kind :expression :expr (>= ?pay 100000) :retain [?e] :left-keys 0}
```

## How this differs from the original differential dataflow { #relation-to-differential-dataflow }

EvaCol takes two ideas from differential dataflow: changes that
carry signed weights, and indexes that a join keeps between updates.
It applies them to one batch of net changes between two database
values, which for a view kept in the database is one transaction. A
[live query](re-frame2.md#missed-edits) that missed a few transactions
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
