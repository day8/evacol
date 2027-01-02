# How `not`, `or` and `get-else` are maintained: existence before and after, and a pipeline for each branch

Three kinds of clause compile to a step that the
[join rule](maintain-joins.md#join-rule) does not describe. A negation
depends on whether a match exists and not on how many there are, so
its step compares existence before the transaction with existence
after it. An `or` is one step that holds a pipeline for each branch
and adds together what the branches put out. A `get-else` is an `or`
of two branches that cannot both hold.

The examples use the three employees of
[Signed changes](differential.md), and for `get-else` a second
database in which Bob reports to Maya.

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
```

## Negation compares existence before and after { #negation }

A [negated pattern](query-absence.md#negation), `(not […])`, keeps a
binding when no fact matches the pattern. It compiles to a pattern
step, which keeps
[an index of its left input](maintain-joins.md#what-a-step-retains) as
any pattern step does. **The step compares whether a match exists
before the transaction with whether one exists after it.** It can't
use the join rule, because the answer depends on whether any match
exists and not on how many there are.

For each key that the transaction's changes touch, the step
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
;; The employees who have no department.
(def unassigned
  '[:find ?e ?name
    :where
    [?e :name ?name]
    (not [?e :dept _])])

(def staffed (d/materialise db :unassigned unassigned))

(d/view staffed :unassigned) ;; => #{}

;; Bob moves to Sales. A :dept fact for 102 exists before and after.
(def transfer (d/with staffed [{:db/id 102 :dept :sales}]))

(get-in transfer [:changes :dept])
;; => {[102 :engineering] -1 [102 :sales] 1}
(get-in transfer [:work :unassigned :stage-deltas]) ;; => [0 0]
(:view-changes transfer) ;; => {}

;; Bob's department is retracted outright, so the only match is gone.
(def removal (d/with staffed [[:db/retract 102 :dept]]))

(get-in removal [:work :unassigned :stage-deltas]) ;; => [0 1]
(:view-changes removal) ;; => {:unassigned {[102 "Bob"] 1}}
```

[`d/explain`](differential.md#explain) marks the step with
`:negative?`.

```clojure
;; Whether each of the two steps is a negation.
(mapv :negative? (:steps (d/explain staffed :unassigned)))
;; => [false true]
```

## An `or` adds the changes of its branches { #or }

A [disjunction](query-or.md#or) is one step with a pipeline for each
branch. A changed binding that reaches
the step is sent down every branch. A changed fact goes to the pattern
steps inside the branches that read its attribute, and each of those
keeps an index of its left input as any pattern step does. **The
output of the step is the sum of what its branches put out.**

A sum adds weights. A binding that satisfies two branches leaves the
step with weight 2, one for each way of deriving it. Nothing after the
step has to know. A later step carries the weight along, and the
projection's
[support count](maintain-cancellation.md#support-counts) turns it back
into one row. So the row is in the result once and an aggregate counts
it once. When one of the two branches stops holding, the weight falls
from 2 to 1, the support count stays above zero and no change is
reported. The row leaves when its last branch lets go.

For example, the view below lists everyone who is in Engineering or
earns at least $100,000. Maya qualifies both ways. Moving her to Sales
takes one way from her, and the view is unchanged. Cutting her pay
then takes the other, and her row leaves.

```clojure
;; Everyone who is in Engineering or earns at least 100000.
(def valued
  '[:find ?e
    :where
    [?e :salary ?pay]
    (or [?e :dept :engineering] [(>= ?pay 100000)])])

(def with-or (d/materialise db :valued valued))

(d/view with-or :valued) ;; => #{[101] [102] [103]}

;; Maya moves to Sales, and still qualifies by her salary.
(def moved (d/with with-or [{:db/id 101 :dept :sales}]))

(get-in moved [:work :valued])  ;; => {:stage-deltas [0 1] :output-count 0}
(:view-changes moved)           ;; => {}

;; Her pay is cut as well, and her last branch lets go.
(def lowered (d/with (:db-after moved) [{:db/id 101 :salary 90000}]))

(get-in lowered [:work :valued])         ;; => {:stage-deltas [2 1] :output-count 1}
(get-in lowered [:view-changes :valued]) ;; => {[101] -1}
```

In both transactions one change leaves the `or`: `?e = 101` with `-1`.
The first lowers the support count of `[101]` from 2 to 1, and the
second lowers it from 1 to 0.

`:stage-deltas` has one number for the whole `or`, whatever happens
inside its branches. `d/explain` describes it as one step of the kind
`:or`, and lists the steps of each branch under `:branches`.

```clojure
(mapv :kind (:steps (d/explain with-or :valued))) ;; => [:pattern :or]
;; The branches of the or, which is the step at index 1.
(count (:branches (get-in (d/explain with-or :valued) [:steps 1])))
;; => 2
```

An [`or-join`](query-or.md#or-join) works the same way, with one more
task. A variable that is local to a branch is dropped where the branch
ends. The bindings that differed only in that variable become one
binding whose weight is the sum of theirs, as when
[a step drops a variable](maintain-cancellation.md#cancellation) that
nothing later uses.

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
;; Bob reports to Maya. Maya and Nora have no manager.
(def reporting
  (-> (d/empty-db {:name    {:type :string}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 120000}
                  {:db/id 102 :name "Bob"  :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :salary 105000}])))

;; Each name with the manager, or 0 where there is none.
(def bosses
  (d/materialise reporting :bosses
    '[:find ?name ?boss
      :where [?e :name ?name] [(get-else $ ?e :manager 0) ?boss]]))

(d/view bosses :bosses) ;; => #{["Maya" 0] ["Bob" 101] ["Nora" 0]}

;; Nora gets her first manager.
(def promoted (d/with bosses [{:db/id 103 :manager 101}]))

;; Both changes leave the step: the default goes, and the manager comes.
(get-in promoted [:work :bosses])         ;; => {:stage-deltas [0 2] :output-count 2}
(get-in promoted [:view-changes :bosses]) ;; => {["Nora" 0] -1 ["Nora" 101] 1}
```

`d/explain` describes the step as an `or` and names the attribute and
the default under `:get-else`.

```clojure
(:get-else (get-in (d/explain bosses :bosses) [:steps 1]))
;; => {:attribute :manager :default 0}
```

[`missing?`](query-absence.md#missing) is the negated pattern alone, and is
maintained as [any negation](#negation) is.
