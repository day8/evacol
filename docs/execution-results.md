# Building the result: values read last, maps pulled once, and a window

Finding which entities qualify is one part of a query, and building
the rows of its result is the other. `d/q` puts off each piece of that
second part until it knows which rows need it. It reads an output
value only for an entity that passed every test. It pulls the map of
an entity once, however many rows the entity stands in. It sorts no
more rows than the window asks for, and it makes the form that `:find`
asks for from the rows that are left.

The examples use three employees. In `unpaid`, Bob's salary has been
retracted.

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

;; Bob's salary is retracted.
(def unpaid (d/db-with staff [[:db/retract 102 :salary]]))
```

## Late materialisation reads output values last { #late-materialisation }

**[Late materialisation](https://www.cs.umd.edu/~abadi/papers/abadiicde2007.pdf#page=3)**
delays reading a value until its row is known to qualify. `d/q` uses
it when a query returns values without an aggregate and every pattern
reads a single-valued attribute of one entity.

The evaluator moves the patterns that test ahead of the patterns that
only supply output. The first test is answered from its own column, by
a [scan](execution-scans.md#vectorised-scans) or, for an exact value
on an indexed attribute, from the reverse index. For each entity that
passes, the remaining tests are checked by entity ID, in the order
written, up to the first that fails. The output values are read last,
by entity ID, and only for the entities that passed every test.

For example, the query below returns a name for each engineer earning
at least $100,000. Its tests are the department pattern and the salary
pattern with its predicate. The name pattern only supplies output.

```clojure
(def engineers
  '[:find ?e ?name
    :where
    [?e :dept :engineering] ;; a test
    [?e :salary ?pay]       ;; a test, with the predicate below
    [(>= ?pay 100000)]
    [?e :name ?name]])      ;; output only, read last

(d/q engineers staff) ;; => #{[101 "Maya"]}
```

| ID | Department | Salary read | Name read |
| --- | --- | --- | --- |
| 101 | Engineering | 120000 passes | Maya |
| 102 | Engineering | 95000 fails | Skipped |
| 103 | Sales | Skipped | Skipped |

The query under [ID intersection](execution-scans.md#id-intersection)
has the same two tests and does different work. With `:find ?e` alone,
each test scans its whole column, and the salary scan reports Nora.
With `?name` in `:find`, only the first test scans, and the second is
checked for the two engineers it found.

An entity that lacks an output attribute drops out at that read, as
the pattern requires. A stored `false` is a value and stays. A
[`get-else`](query-absence.md#get-else) on the same entity is one more
output column. Its read gives the default where the column has no
value, so no entity drops out there. That holds when its default is a
constant or an `:in` input and its result is not tested by a later
clause. Otherwise the query runs step by step.

For example, Bob has no salary in `unpaid`. The first query below
reads the salary with a pattern and loses him. The second reads it
with `get-else` and keeps him.

```clojure
;; The salary is read by a pattern.
(d/q '[:find ?e ?pay :where [?e :dept :engineering] [?e :salary ?pay]]
     unpaid)
;; => #{[101 120000]}

;; The salary is read by get-else, with a default of 0.
(d/q '[:find ?e ?pay
       :where [?e :dept :engineering] [(get-else $ ?e :salary 0) ?pay]]
     unpaid)
;; => #{[101 120000] [102 0]}
```

**Limits.** Late materialisation is not used when two patterns share a
value variable, or when a clause is a negation, a `missing?`, an
arithmetic expression or a predicate that is not
[scannable](execution-scans.md#strategies).

## A pulled column is filled in one batch { #pulled-columns }

A [pull expression](query-pull.md#pull-in-find) is not a step. The
steps and `:find` produce rows that hold an entity ID in its column.
The distinct IDs of the column are then sorted and pulled in
[one batch](pull-many.md#nested-batches), and each row gets its map.
An entity that stands in a hundred rows is pulled once, and a pattern
three levels deep costs three reads of the tables however many rows
there are.

The pull pattern is compiled with the query, so a query whose
[plan is reused](execution.md#plan-reuse) does not read its pattern
again. A pattern given as an input is
[the exception](execution-reference.md#compile-again).

For example, the query below pairs Maya with everyone in her
department. She stands in two rows, and both rows hold the one map
that was pulled for her: the second expression asks whether the two
maps are the same object.

```clojure
;; Maya is ?b in both rows, beside herself and beside Bob.
(d/q '[:find ?a (pull ?b [:name])
       :where [?b :name "Maya"] [?b :dept ?d] [?a :dept ?d]]
     staff)
;; => #{[101 {:db/id 101 :name "Maya"}] [102 {:db/id 101 :name "Maya"}]}

;; The map of each of the two rows, compared as objects.
(let [[one other] (map second (d/q '[:find ?a (pull ?b [:name])
                                     :where [?b :name "Maya"] [?b :dept ?d] [?a :dept ?d]]
                                   staff))]
  (identical? one other))
;; => true
```

## A window is selected, or cut from a sort { #windows }

A query with [`:order-by`, `:limit` or `:offset`](query-order.md#order-and-limit)
runs its clauses as any query does and arrives at the same set of
rows. The order is applied to that set, in one of two ways.

* **Selection.** When the window ends early in the order, the query
  never sorts the rows that come after it. It keeps the rows up to the
  end of the window found so far, with the last of them at hand, and
  compares each further row with that one row. Most rows cost one
  comparison and are dropped. The rows kept are sorted at the end.
* **A sort of every row**, from which the window is cut. This is the
  cheaper way when the window reaches far into the result, and the
  only way when there is no limit.

The end of the window is the offset plus the limit, so an offset
counts against selection: the page that starts at row 10,000 selects
10,020 rows to return 20. Selection is used when the rows found are
many times the rows up to the end of the window, and
[how many times](execution-reference.md#limits) depends on how quickly
the values sort.

A sort compares the same rows many times, and reading a value out of
a row is most of the cost of a comparison. When the values that the
first order term compares are all numbers or all strings, a sort of
[more than a few dozen rows](execution-reference.md#limits) reads them
once into an array of their own and compares them there. It reads two
rows again only when those values are equal. This makes the sort about
three times as fast, which is why it wins sooner for such values.

For example, the query below asks for the highest salary. It finds
three rows, which is not many times one, so its window is cut from a
sort.

```clojure
;; The window is the first row, in descending order of salary.
(d/q '[:find ?pay ?name
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 1]
     staff)
;; => [[120000 "Maya"]]
```

## The pulled maps and the form of `:find` come after the window { #forms-last }

A pull expression is filled in last, for the rows of the window alone.
A [form of `:find`](query-order.md#ordered-forms) is then made from
the window. The tuple and the scalar form need its first row alone, so
they ask for a window of one row.

For example, the first query below pulls one map, for the one row of
its window. The second is in the tuple form and has no `:limit`. It is
answered as a window of one row.

```clojure
;; A pull expression, and a window of one row.
(d/q '[:find ?pay (pull ?e [:name])
       :where [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 1]
     staff)
;; => [[120000 {:db/id 101 :name "Maya"}]]

;; The tuple form, with no :limit.
(d/q '[:find [?pay ?name]
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]]
     staff)
;; => [120000 "Maya"]
```
