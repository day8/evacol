# Cancellation and support counts: how changed facts can leave a view untouched

A transaction that changes facts a view reads does not always change
the view. Two things stop a change that makes no difference. Inside
the pipeline, [signed changes](differential.md#signed-changes) for
equal rows add their weights, and a row whose weights come to zero
goes no further. That is **cancellation**. After the last step, the
projection keeps a **support count** for each row of the result, and a
row enters or leaves the result only when its count leaves zero or
returns to it.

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
    [(>= ?pay 100000)] ;; the last use of ?pay
    [?e :name ?name]])

;; The view, and then Bob's first raise, from 95000 to 105000.
(def db0 (d/materialise db :seniors seniors))
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))

(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
```

## Equal rows add their weights { #cancellation }

**Within one transaction, a step adds together the weights of equal
rows in its output. A row whose weights add up to zero is dropped.**
Nothing about that row reaches the next step, and
[`:stage-deltas`](differential.md#stage-deltas) counts the rows that
are left after the adding.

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
;; Bob's second raise, from 105000 to 115000.
(def second-raise (d/with db1 [{:db/id 102 :salary 115000}]))
(def db2 (:db-after second-raise))

;; The two changes enter, leave step 2, and add up to zero at step 3.
(get-in second-raise [:changes :salary])
;; => {[102 105000] -1 [102 115000] 1}
(get-in second-raise [:work :seniors :stage-deltas]) ;; => [0 2 0 0]
(:view-changes second-raise) ;; => {}
(identical? (d/view db1 :seniors) (d/view db2 :seniors)) ;; => true
```

Step 4 receives nothing and looks up no name. `:view-changes` is
empty, and the view's result is
[the same object](view-transactions.md#result-identity) as before.

The counts are those of
[the pay cut](differential.md#stage-deltas), `[0 2 0 0]`, for another
reason. There neither salary passed the test of step 3. Here both
passed and then cancelled. The counts do not say which happened; the
salaries under `:changes` do.

![On the first raise, only Bob's new salary qualifies, so the name lookup receives +1 for ID 102. On the second, both salaries qualify. After dropping the amounts, −1 and +1 for 102 cancel before the lookup.](differential-dataflow.svg)

## A variable in `:find` is carried to the end { #find-keeps-variables }

Cancellation depends on what the query returns. A variable named in
`:find` is needed to the end, so it is never dropped. The view below
is `:seniors` with `?pay` added to `:find`. The same second raise now
produces two different bindings at steps 2 to 4, and they can't
cancel.

```clojure
;; The query of :seniors, with ?pay in :find as well.
(def seniors-with-pay
  '[:find ?e ?name ?pay
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(def paid (d/materialise db1 :paid seniors-with-pay))
;; The same second raise.
(def paid-raise (d/with paid [{:db/id 102 :salary 115000}]))

;; Two bindings leave each of steps 2 to 4, and they differ in ?pay.
(get-in paid-raise [:work :paid :stage-deltas]) ;; => [0 2 2 2]
(:view-changes paid-raise)
;; => {:paid {[102 "Bob" 105000] -1 [102 "Bob" 115000] 1}}
```

[`d/explain`](differential.md#explain) shows which variables a step
passes on. The map of a step has `:retain`, the variables of its
output, once a variable that the clauses have bound is no longer
needed. `:seniors` leaves `?pay` out from step 3 on. `:paid` needs
every variable to the end, so none of its steps has the key.

```clojure
;; The variables that each step passes on, where one has been dropped.
(mapv :retain (:steps (d/explain paid :seniors)))
;; => [nil nil [?e] [?e ?name]]
(mapv :retain (:steps (d/explain paid :paid)))
;; => [nil nil nil nil]
```

## The projection keeps a support count for each row { #support-counts }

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
;; The departments with at least one employee on 100000 or more.
(def six-figure-depts
  '[:find ?dept
    :where
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :dept ?dept]])

(def by-dept (d/materialise db1 :six-figure-depts six-figure-depts))

(d/view by-dept :six-figure-depts) ;; => #{[:engineering] [:sales]}

;; Maya's salary falls below 100000. Bob still supports the row.
(def maya-cut (d/with by-dept [{:db/id 101 :salary 90000}]))

(get-in maya-cut [:work :six-figure-depts])
;; => {:stage-deltas [2 1 1] :output-count 0}
(d/view (:db-after maya-cut) :six-figure-depts)
;; => #{[:engineering] [:sales]}

;; Bob's falls too, and the last supporter of [:engineering] is gone.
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

## A step compares rows only where two can be equal { #where-rows-are-compared }

Adding weights means finding the equal rows, and a step looks for them
only when it can produce the same binding twice. Four things make that
possible.

* **It drops a variable**, as step 3 of `:seniors` does.
* **Its pattern has a wildcard.** `[?e :skill _]`, over a many-valued
  attribute, produces one binding for each skill of an entity, and
  they are all `?e` alone.
* **Both of its inputs changed.** The step then works out its output
  in two parts, one from each input, and the two can hold one binding
  with opposite weights.
  [The join rule](maintain-joins.md#join-rule) gives the parts, and
  [its last example](maintain-joins.md#which-term) shows two that
  cancel.
* **It is an `or`.** A binding that satisfies two branches arrives
  once from each, and
  [its weights add](maintain-clauses.md#or).

Every other step produces a different binding for each change it
passes on. A table never holds a fact twice, so two bindings that a
pattern extends differ afterwards wherever the bindings or the facts
differed before. Such a step compares nothing, and its changes go to
the next step as they are. The last step can leave the adding to the
projection, which adds weights as it counts, when what it passes on is
exactly the variables the projection reads.
