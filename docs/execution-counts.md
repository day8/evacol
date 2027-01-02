# Counts and aggregates: one pass over a column that builds no row

A query that asks only for a number needs no rows. When its clauses
are [membership tests](execution-scans.md#strategies) and its `:find`
is a count, `d/q` counts the values that pass while it scans them.
When it aggregates one numeric value, it folds the aggregate from the
column of that value. Neither writes an array of entity IDs or builds
a binding on the way.

The examples use three employees.

```clojure
(require '[evacol.core :as d])

;; Three employees, each with a name, a department and a salary.
(def staff
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## A fused count tests and counts in one pass { #fused-counts }

A **fused count** tests the values of a block and counts the matches
in the same loop. It produces a number. No array of IDs is written
and no row is built on the way. Combining the two operations in one
pass is called **operator fusion**.

`d/q` fuses a count in four cases. The second and third are built on
an **integer test**, a membership test that compares an `:int`
attribute with a number once. An exact value of an indexed attribute
is not an integer test.

| `:where` holds | `:find` holds | What the pass does |
| --- | --- | --- |
| One membership test on a single-valued attribute: an `:int`, `:long`, `:double` or `:ref` column compared with a number, or `=` or `not=` on a `:string`, `:keyword`, `:any` or `:boolean` attribute | `(count ?e)` | Counts the matching values in the V column. On a column with a dictionary it finds the value's code in each block and counts the rows that hold it. The E column is not read. |
| An integer test and an exact value of a second attribute | `(count ?e)` | Tests the integer and the second attribute's code at each position together. |
| An integer test and a pattern that binds another attribute's value | That value and `(count ?e)` | Adds each matching position to the counter for the value or the code at that position. |
| One membership test with two predicates on a single-valued `:int`, `:long`, `:double` or `:ref` column: a lower bound, `>` or `>=`, and an upper bound, `<` or `<=`, each against a number | `(count ?e)` | Counts the values that pass the lower bound, counts the values that the upper bound turns away, and subtracts. Each count is a pass of the first case. |

For example, the first query below is the first case on a number
column and the second is the first case on a column with a
dictionary.

```clojure
(d/q '[:find (count ?e) :where [?e :salary ?pay] [(>= ?pay 100000)]] staff)
;; => #{[2]}

(d/q '[:find (count ?e) :where [?e :dept :engineering]] staff)
;; => #{[2]}
```

## A count between two bounds is two counts, subtracted { #range-counts }

The last row of [the table](#fused-counts) is a range, such as
`[?e :salary ?pay] [(>= ?pay 90000)] [(< ?pay 120000)]`. Every value
that the upper bound turns away has passed the lower bound, so the
difference of the two counts is the number of values between the
bounds. When the bounds cross, nothing is counted and the answer is
[the empty set](aggregate-functions.md#empty-input). Any other pair of
predicates is counted as the length of the scan's array of IDs.

For example, three salaries are at least $90,000 and one of those is
not below $120,000, so the first query answers 2. The bounds of the
second cross.

```clojure
(d/q '[:find (count ?e)
       :where [?e :salary ?pay] [(>= ?pay 90000)] [(< ?pay 120000)]]
     staff)
;; => #{[2]}

;; The bounds cross: no salary is at least 120000 and below 90000.
(d/q '[:find (count ?e)
       :where [?e :salary ?pay] [(>= ?pay 120000)] [(< ?pay 90000)]]
     staff)
;; => #{}
```

## Two tables are read by position where their blocks line up { #lined-up-blocks }

The count of an integer test with an exact value, and the count for
each value beside an integer test (the second and third rows of
[the table](#fused-counts)), read two tables by position. That is
valid only when the two tables **line up**: they have the same blocks,
and each pair of blocks holds the same run of consecutive IDs.
Position 1 of one block is then the same entity as position 1 of the
other. For the count with an exact value, that value must be on a
`:string`, `:keyword`, `:any` or `:boolean` attribute without a
reverse index.

For example, the first query below counts the engineers earning at
least $100,000. The second counts, for each department, the employees
who pass the salary test.

```clojure
;; An exact value of :dept, and an integer test on :salary.
(def senior-engineers
  '[:find (count ?e)
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]])

(d/q senior-engineers staff) ;; => #{[1]}

;; The same integer test, with a count for each value of :dept.
(d/q '[:find ?dept (count ?e)
       :where
       [?e :dept ?dept]
       [?e :salary ?pay]
       [(>= ?pay 100000)]]
     staff)
;; => #{[:engineering 1] [:sales 1]}
```

The `:dept` and `:salary` blocks both cover the consecutive IDs `101`
to `103`, and code `0` means `:engineering` in this block. The
[fused count](#fused-counts)
of the first query checks both tests at each position and increments
a counter.

| Position | Department code | Salary | Add to count? |
| ---: | ---: | ---: | --- |
| 0 | 0 | 120000 | Yes |
| 1 | 0 | 95000 | No, below the threshold |
| 2 | 1 | 105000 | No, different department |

In the second query the salary test passes at positions 0 and 2, which
hold the department codes `0` and `1`, so each counter reaches one.
Totals from different blocks are merged by value.

**Limits.** When any pair of blocks fails to line up, the partial
count is discarded and the query matches by ID. The fused count of two
tests falls back to
[ID intersection](execution-scans.md#id-intersection). The count for
each value falls back to reading the grouping column for each ID that
passed the test.

In the database below, Bob's salary has been retracted.
[`d/datoms`](storage.md#datoms) lists the two salaries that remain.
Nora's salary is now at position 1 of `:salary` and her department is
still at position 2 of `:dept`, so the first query takes the fallback.

```clojure
;; Without Bob's salary, the two tables no longer line up.
(def unpaid (d/db-with staff [[:db/retract 102 :salary]]))

(vec (d/datoms unpaid :salary)) ;; => [[101 120000] [103 105000]]
;; The query matches by ID, and the answer is the same.
(d/q senior-engineers unpaid)   ;; => #{[1]}
```

## An aggregate of one numeric column is folded from the column { #column-aggregates }

A query that aggregates one value and has no grouping variable is
answered by one pass over that value's column. No binding is built.
The pass keeps a row count, an [exact total](aggregate-functions.md#numeric-behaviour),
a minimum and a maximum, and the single result row is made from them
at the end.

The pass is used when all of these hold.

* Every `:find` term is `sum`, `avg`, `min` or `max` of the value, or
  a `count`.
* The value is bound by one pattern on an `:int`, `:long` or `:double`
  attribute, and no other clause uses it. That pattern is the last
  clause, and any clause before it is a membership test on the same
  entity.
* The [counting basis](aggregates.md#basis) holds both the entity and
  the value, as it does with `:with ?e`. Each stored
  `[entity value]` pair is then one row of the basis. `min` and `max`
  are folded without the entity in the basis as well, because a
  repeated value does not change them.

With no membership test, the pass reads the whole V column. When the
terms are only counts, `min` and `max`, it is one loop over the typed
array of each block, with no call for a value. A `sum` or an `avg`
adds each value to the exact total as it is read. With membership
tests, `d/q` [intersects their IDs](execution-scans.md#id-intersection)
and reads the value of each surviving ID.

For example, the first query below totals every salary and finds the
largest. The second averages the salaries of the engineers. The third
asks for the two extremes, which need no `:with`.

```clojure
;; :with ?e puts the entity in the counting basis, so each stored pair is a row.
(d/q '[:find (sum ?pay) (max ?pay) :with ?e :where [?e :salary ?pay]]
     staff)
;; => #{[320000 120000]}

;; One membership test, before the pattern that binds ?pay.
(d/q '[:find (avg ?pay)
       :with ?e
       :where [?e :dept :engineering] [?e :salary ?pay]]
     staff)
;; => #{[107500]}

(d/q '[:find (min ?pay) (max ?pay) :where [?e :salary ?pay]] staff)
;; => #{[95000 120000]}
```

**Limits.** Among these aggregates, a query with a grouping variable
runs step by step, and so does a `count-distinct` of the value. A `sum`,
an `avg` or a `count` whose basis lacks the entity is over the
distinct values and runs step by step. So does an aggregate of a
`:ref` or a non-numeric attribute, and one of a many-valued attribute
that follows a membership test.
