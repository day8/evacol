# Aggregate functions: the six functions, empty input and exact totals

An [aggregate](aggregates.md) reduces the rows of a group to one value
with one of six functions: `count`, `count-distinct`, `sum`, `avg`,
`min` and `max`. The rows are the distinct rows of the group over the
[basis](aggregates.md#basis). A function that counts or adds rows
therefore depends on what the basis keeps apart, and a function that
only compares values does not.

A group with no row does not exist, so an aggregate over nothing gives
no row, and not a zero. Where there are rows, `sum` and `avg` add them
without rounding error and round the answer once.

The examples use the staff table with two additions. Tess is a fourth
employee who earns the same as Nora in the same department, and
`:skill` is a [many-valued attribute](eav.md#many-values).

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill holds many values.
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}
                   :skill  {:type :keyword :many? true}})
      ;; Four employees. Nora and Tess earn the same in the same department.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000 :skill [:sql]}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :skill [:sql :python]}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}
                  {:db/id 107 :name "Tess" :dept :sales       :salary 105000}])))
```

## The six aggregate functions { #aggregate-functions }

Each function takes exactly one argument, a variable that `:where` or
`:in` binds, and gives one value for each group. In the table, “rows”
means the distinct rows of one group over the basis.

| Term | Value for a group | Argument values |
| --- | --- | --- |
| `(count ?x)` | The number of rows. | Any |
| `(count-distinct ?x)` | The number of different values of `?x` among the rows. | Any |
| `(sum ?x)` | The sum of `?x` over the rows. | Finite numbers |
| `(avg ?x)` | The sum divided by the number of rows. | Finite numbers |
| `(min ?x)` | The least `?x`. | Finite numbers |
| `(max ?x)` | The greatest `?x`. | Finite numbers |

The query below uses five of the six on each department.

```clojure
;; Five of the six functions, on the salaries of each department.
(d/q '[:find ?dept (count ?e) (sum ?pay) (avg ?pay) (min ?pay) (max ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 215000 107500 95000 120000] [:sales 2 210000 105000 105000 105000]}
```

`sum`, `avg`, `min` and `max` accept finite numbers only. `min` and
`max` do not put strings or keywords in order.

```clojure
;; max takes numbers, and a name is a string.
(try
  (d/q '[:find (max ?name) :where [?e :name ?name]] db)
  (catch :default error (ex-message error)))
;; => "Expected a finite aggregate number"
```

A function that is not in the table is rejected with “Invalid :find
term or unbound variable”, and there is no way to add a seventh. The
query reference lists
[every list that is refused as an aggregate term](queries.md#aggregate-rules).

## `count`, `sum` and `avg` depend on the basis, and the other three do not { #functions-and-the-basis }

`count` does not look at the values of its argument. It returns the
number of rows in the group, and its argument matters only because it
joins the basis. `count-distinct` looks at the values and counts the
different ones. In the query below Sales has two rows and one distinct
salary.

```clojure
;; Sales has two rows and one distinct salary.
(d/q '[:find ?dept (count ?pay) (count-distinct ?pay)
       :with ?e
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 2] [:sales 2 1]}
```

`min`, `max` and `count-distinct` give the same answer whether or not
equal values have collapsed into one row, so they are correct without
the entity in the basis. `count`, `sum` and `avg` are not. The two
queries below differ only in `:with ?e`. Nora and Tess, on the same
salary, are one row in the first and two in the second. The count,
the sum and the average change, and the other three values do not.

```clojure
;; Without ?e in the basis, Nora and Tess are one row.
(d/q '[:find (count ?pay) (sum ?pay) (avg ?pay) (min ?pay) (max ?pay) (count-distinct ?pay)
       :where [?e :salary ?pay]]
     db)
;; => #{[3 320000 106666.66666666667 95000 120000 3]}

;; With it, they are two. The count, the sum and the average change.
(d/q '[:find (count ?pay) (sum ?pay) (avg ?pay) (min ?pay) (max ?pay) (count-distinct ?pay)
       :with ?e
       :where [?e :salary ?pay]]
     db)
;; => #{[4 425000 106250 95000 120000 3]}
```

## Empty input gives the empty set { #empty-input }

A group exists only when at least one row belongs to it. When `:where`
matches nothing there are no groups, and the result is the empty set.
This holds for a query with no group key as well. A count over no
matches is `#{}`. It is not a row holding zero.

```clojure
;; Nobody is in :legal: no group, and so no row.
(d/q '[:find (count ?e) :where [?e :dept :legal]] db) ;; => #{}
```

The same applies to one group among several. In the query below nobody
in Sales earns 110000 or more, so Sales has no row. It does not appear
with a count of zero.

```clojure
;; Nobody in Sales earns 110,000 or more, so Sales has no row.
(d/q '[:find ?dept (count ?e)
       :in $ ?minimum
       :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)]]
     db 110000)
;; => #{[:engineering 1]}
```

A caller that wants a number reads the empty set as zero.

## `sum` and `avg` keep exact totals and round once { #numeric-behaviour }

`sum` and `avg` are computed exactly and rounded once. The values of a
group are added into a total with no rounding error, and the result is
the JavaScript number nearest to the true sum or the true average.
`avg` divides the exact total by the number of rows before it rounds.
It does not divide the rounded sum. `min` and `max` return one of the
stored values unchanged, and `count` and `count-distinct` return
integers.

A JavaScript number is a 64-bit float, which holds most decimal
fractions only approximately, and JavaScript's own `+` rounds to such
a number after every addition. The difference shows even for 0.1, 0.2
and 0.3, stored below as three readings of type `:double`.

```clojure
;; Three readings of type :double.
(def readings
  (d/db-with (d/empty-db {:reading {:type :double}})
             [{:db/id 1 :reading 0.1}
              {:db/id 2 :reading 0.2}
              {:db/id 3 :reading 0.3}]))

;; The query adds the readings exactly and rounds once.
(d/q '[:find (sum ?x) (avg ?x) :with ?e :where [?e :reading ?x]] readings)
;; => #{[0.6 0.2]}

;; JavaScript rounds after every addition.
(+ 0.1 0.2 0.3) ;; => 0.6000000000000001
(/ 0.6 3)       ;; => 0.19999999999999998
```

The sum rounds to `0.6` and the average to `0.2`. JavaScript rounds
after the first addition and again after the second, and gives
`0.6000000000000001`. Dividing the rounded sum by three gives
`0.19999999999999998`. The total is exact for the numbers as stored,
and a stored 0.1 is not one tenth.

The query reference says
[how the total is kept](queries.md#aggregate-totals),
[when a result is too large to return](queries.md#aggregate-overflow)
and [what the exactness does not cover](queries.md#aggregate-exactness).
