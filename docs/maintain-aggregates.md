# How a view of aggregates is maintained: a count, a total and an index of values for each group

A [view](views.md#materialise) whose query has
[aggregates](aggregates.md) does not add its groups up again when the
database changes. For each group it keeps a count of rows, a running
total and an index of values, as its aggregates need. A transaction
edits those from the rows that entered or left the group, and the
other members of the group are not read.

The changes arrive as they do for any view.
[Signed changes](differential.md#signed-changes) pass through the
steps, and the [support counts](maintain-cancellation.md#support-counts) of the
projection say which rows entered and which left. For a query with
aggregates those rows are the distinct rows over the
[basis](aggregates.md#basis), and each one edits the state of its
group.

The examples use the staff table with two additions. Tess is a fourth
employee who earns the same as Nora in the same department, and
`:skill` is a [many-valued attribute](eav.md#many-values).

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill can hold many values.
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}
                   :skill  {:type :keyword :many? true}})
      ;; Four employees. Nora and Tess earn the same, in the same department.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000 :skill [:sql]}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :skill [:sql :python]}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}
                  {:db/id 107 :name "Tess" :dept :sales       :salary 105000}])))
```

## What a view of aggregates keeps { #maintained-aggregates }

The projection of a view of aggregates keeps the state below. It is
what lets a group move from its old value to its new one.

| The view keeps | Used for |
| --- | --- |
| A [support count](maintain-cancellation.md#support-counts) for each basis row: the number of bindings that produce it | Deciding when a row joins its group and when it leaves |
| For each group, the number of rows | `count`, and the divisor of `avg` |
| For each group, a running total for each variable under `sum` or `avg` | `sum` and `avg`. No copy of the values is kept. |
| For each group, a frequency index for each variable under `min`, `max` or `count-distinct`: each value with the number of rows that hold it | `min`, `max` and `count-distinct`. The index is ordered only when `min` or `max` uses it, and aggregates on the same variable share one index. |
| For each group, the row it last published | Deciding whether the group's result changed |

Only the groups whose basis rows joined or left are touched, and a
touched group reports a change only when its new row differs from the
row it last published.

For example, the database below has two views over the same clauses.
`:payroll` keeps running totals and `:lowest` keeps a frequency index.
Nora and Tess both earn 105000, so the index for Sales holds that
value twice. Nora's salary is raised first, then Tess's.

```clojure
(def with-views
  (-> db
      ;; :payroll keeps a count and a running total for each department.
      (d/materialise :payroll
        '[:find ?dept (count ?e) (sum ?pay) (avg ?pay)
          :where [?e :dept ?dept] [?e :salary ?pay]])
      ;; :lowest keeps a frequency index of the salaries of each department.
      (d/materialise :lowest
        '[:find ?dept (min ?pay)
          :with ?e
          :where [?e :dept ?dept] [?e :salary ?pay]])))

;; Nora's raise, from 105000 to 110000. Tess still earns 105000.
(def first-raise (d/with with-views [{:db/id 103 :salary 110000}]))
;; A row is the department, its count, its total and its average.
(:view-changes first-raise)
;; => {:payroll {[:sales 2 210000 105000] -1 [:sales 2 215000 107500] 1}}

;; Tess's raise removes the last row on 105000.
(def second-raise
  (d/with (:db-after first-raise) [{:db/id 107 :salary 115000}]))
(get-in second-raise [:view-changes :lowest])
;; => {[:sales 105000] -1 [:sales 110000] 1}
```

Nora's raise takes 105000 from the Sales total and adds 110000, and
the `:payroll` row for Sales is replaced. `:lowest` has no entry. Its
index still holds 105000 once, so the minimum is unchanged. A single
remembered minimum could not have shown that. Tess's raise removes the
last row on 105000, and the next minimum, 110000, is the first entry
of the ordered index. Neither transaction touches Engineering.

## A group leaves the view with its last row { #empty-groups }

A group exists only while at least one row belongs to it, in a view as
[in a query](aggregate-functions.md#empty-input). When the last row of
a group goes, the view drops the row for that group and the state it
kept for it. When the last group goes, the view is the empty set. A
count never falls to a row holding zero.

For example, the view below counts the employees who earn at least
120000. Maya is the only one. A transaction then lowers her salary to
110000.

```clojure
;; A count of the employees who earn at least ?minimum.
(def top-paid
  '[:find (count ?e)
    :in $ ?minimum
    :where [?e :salary ?pay] [(>= ?pay ?minimum)]])

(def tracked (d/materialise db :top-paid top-paid 120000))
(d/view tracked :top-paid) ;; => #{[1]}

;; Maya was the only one, and her salary falls to 110000.
(def cut (d/with tracked [{:db/id 101 :salary 110000}]))
(:view-changes cut)                ;; => {:top-paid {[1] -1}}
(d/view (:db-after cut) :top-paid) ;; => #{}
(d/view tracked :top-paid)         ;; => #{[1]}
```

The [transaction report](transaction-reference.md#report-keys) shows the row
`[1]` leaving the view and nothing taking its place. `tracked` is the
earlier database, and its view still holds `#{[1]}`.

## A total is exact, so a retraction undoes its addition { #exact-totals }

A view keeps no copy of the values under `sum` or `avg`, so it has
nothing to add up again when a value leaves. It subtracts the value
from the running total. That is sound only for a total with no rounding
error, and the total has none:
[`sum` and `avg` add exactly](aggregate-functions.md#numeric-behaviour).
The total is an ordinary number while the values and the total are
safe integers, which are the whole numbers below 2⁵³ in size, and
[a `BigInt`](queries.md#aggregate-totals), JavaScript's integer of any
size, otherwise. Subtracting a value from it cancels the addition of
that value exactly, whatever was added in between.

The `BigInt` costs more arithmetic for each update than an ordinary
number does, which is why a total that comes back to a safe integer is
not left as one.

For example, the view below adds three readings. A fourth, of 1e16,
enters and then leaves. No JavaScript number lies between 1e16 and
1e16 + 2, so while the fourth reading is in, the sum is 1e16. The
total still holds the 0.6, and the sum is 0.6 again once the fourth
reading is retracted. The same addition and subtraction in JavaScript lose it.

```clojure
;; Three readings, and a view of their sum.
(def readings
  (-> (d/empty-db {:reading {:type :double}})
      (d/db-with [{:db/id 1 :reading 0.1}
                  {:db/id 2 :reading 0.2}
                  {:db/id 3 :reading 0.3}])
      (d/materialise :total
        '[:find (sum ?x) :with ?e :where [?e :reading ?x]])))

(d/view readings :total) ;; => #{[0.6]}

;; A fourth reading, of 1e16, enters.
(def spiked (d/db-with readings [{:db/id 4 :reading 1e16}]))
(d/view spiked :total) ;; => #{[1e16]}

;; It is retracted, and the 0.6 is still in the total.
(def settled (d/db-with spiked [[:db/retract 4 :reading 1e16]]))
(d/view settled :total) ;; => #{[0.6]}

;; The same addition and subtraction in JavaScript.
(- (+ 0.6 1e16) 1e16) ;; => 0
```

## A count by value keeps one count for each value { #value-counts }

One shape of query needs less state. When the whole of `:where` is a
single pattern with a variable in both positions, such as
`[?e :skill ?skill]`, and `:find` returns the value variable alone or
with `(count ?e)` or `(count-distinct ?e)`, a view takes the
**value-count form**. It keeps one count for each distinct value of
the attribute and no support count for each row of the basis.

The form is sound because an [EV table](storage.md#ev-table) stores
each pair of entity and value once, even for a many-valued attribute.
Within one value, the pairs, the entities and the distinct entities
are therefore equal in number. Building such a view
[has been measured](measurements.md#counting-by-value).

[`d/explain`](differential.md#explain) reports the form under
`:value-counts`, and [`:stage-deltas`](differential.md#stage-deltas)
then has a single entry, the number of values whose count changed. In
the transaction below Maya drops SQL and Nora gains it.

```clojure
;; One pattern with a variable in both positions, and a count of the entity.
(def by-skill
  (d/materialise db :by-skill
    '[:find ?skill (count ?e) :where [?e :skill ?skill]]))

(d/view by-skill :by-skill) ;; => #{[:sql 2] [:python 1]}
;; d/explain reports the form for :by-skill, and not for :payroll.
(:value-counts (d/explain by-skill :by-skill))
;; => {:attribute :skill :groups 2}
(:value-counts (d/explain with-views :payroll)) ;; => nil

;; Maya drops SQL and Nora gains it, so the count for :sql is as it was.
(def swap
  (d/with by-skill [[:db/retract 101 :skill :sql]
                    [:db/add 103 :skill :sql]]))
(:view-changes swap)                          ;; => {}
(get-in swap [:work :by-skill :stage-deltas]) ;; => [0]
```

Bob is counted under both of his skills. The count for `:sql` falls by
one and rises by one, so no count changed and nothing is published.
`:payroll` has two patterns and a sum, so it is an ordinary view of
aggregates.
[Explain and work counts](explain.md#value-count-form) lists what else
makes a view an ordinary one.
