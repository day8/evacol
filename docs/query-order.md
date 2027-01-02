# Ordered results: `:order-by`, `:limit` and `:offset`

A screen that lists entities usually shows them sorted, and often
shows one page of them. A set has no order and no first rows, so a
caller with only a set must sort the whole result and cut it each
time. Three sections move that work into the query.
`:order-by` puts the rows in an order, `:offset` skips rows from the
front, and `:limit` keeps no more than the number of rows it names.
The rows that remain are the **window**.

The examples use the three employees of the staff table. `:manager`
is a [reference](eav.md#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; The three employees. Bob reports to Maya, and Nora reports to Bob.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000 :manager 102}])))
```

## A query with an order returns a vector of rows { #order-and-limit }

**A query with any of the three sections returns a vector of rows in
order, where it would otherwise return a set.** The rows are the same
rows: each distinct row appears once, and each has one entry for each
term of `:find`.

```clojure
;; The two highest salaries, highest first.
(d/q '[:find ?pay ?name
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [[120000 "Maya"] [105000 "Nora"]]
```

The query finds three rows, puts the highest salary first and returns
the first two.

## An order term names a term of `:find` { #order-terms }

`:order-by` holds one or more **order terms**. An order term names a
term of `:find` exactly as it is written there: a variable, or an
[aggregate](aggregates.md) such as `(count ?e)`. Written alone, an
order term puts the lowest value first. Written as `[term :asc]` or
`[term :desc]`, it gives the direction. The first order term decides
the order, and each later one decides between rows that the order
terms before it leave level.

```clojure
;; By department, lowest first, and then by name, highest first.
(d/q '[:find ?dept ?name
       :where [?e :dept ?dept] [?e :name ?name]
       :order-by ?dept [?name :desc]]
     db)
;; => [[:engineering "Maya"] [:engineering "Bob"] [:sales "Nora"]]
```

Numbers are in numeric order. Strings are compared by UTF-16 code
unit, so every capital letter comes before every small letter, and
keywords are compared by their names. The query reference gives
[the order of every type of value](queries.md#order-of-values) and
[each form that the three sections reject, with its message](queries.md#order-refusals).

An aggregate is ordered by its value for each group, so a query can
return the largest groups.

```clojure
;; The department with the most employees.
(d/q '[:find ?dept (count ?e)
       :where [?e :dept ?dept]
       :order-by [(count ?e) :desc]
       :limit 1]
     db)
;; => [[:engineering 2]]
```

An order term must name a term of `:find` so that every row carries
the values that place it. An order term that names anything else is
rejected. The messages call a term of `:find` an element, as in “An
:order-by term must be an element of :find. Add it to :find to order
by it”.

A [pulled column](query-pull.md#pull-in-find) has no order of its
own, and an order term that names one is rejected as well. To order
the maps of entities, put the variable that orders them in `:find`
beside the pull.

```clojure
;; ?pay stands in :find beside the pull, so that it can order the maps.
(d/q '[:find ?pay (pull ?e [:name])
       :where [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora"}]]
```

The rows are put in order and cut before any entity is pulled, so the
query above reads the names of two employees however many have a
salary.

## The rest of the row places rows that the order terms leave level { #ties }

No two rows of a result are level. Where every order term gives the
same answer for two rows, the other terms of `:find` decide, from
the left, lowest first. The order therefore depends on the rows alone,
and a query run twice on the same database returns the same vector.

The query below orders by department alone, highest first. Bob and
Maya are level, and their names place them.

```clojure
;; Bob and Maya are level on department, so their names place them.
(d/q '[:find ?dept ?name
       :where [?e :dept ?dept] [?e :name ?name]
       :order-by [?dept :desc]]
     db)
;; => [[:sales "Nora"] [:engineering "Bob"] [:engineering "Maya"]]
```

For a pulled column, the value that places a row is the ID of the
pulled entity.

## `:limit` and `:offset` cut the window { #limit-and-offset }

`:offset n` skips the first `n` rows of the order. `:limit n` keeps at
most `n` of the rows that follow. Each takes one whole number, zero
or more. Either may be written without the other.

Either may also be written without `:order-by`. The rows are then in
the order that places level rows: the terms of `:find` from the
left, lowest first.

```clojure
;; No :order-by: the names are in order, lowest first.
(d/q '[:find ?name :where [_ :name ?name] :limit 2] db)
;; => [["Bob"] ["Maya"]]
(d/q '[:find ?name :where [_ :name ?name] :offset 2] db)
;; => [["Nora"]]
```

A window can be empty, and its value is then the empty vector. That is
the answer for a limit of zero, for an offset at or past the number of
rows, and for a query that matches nothing.

```clojure
;; An offset at the number of rows leaves an empty window.
(d/q '[:find ?name :where [_ :name ?name] :order-by ?name :offset 3] db) ;; => []
```

A limit or an offset can be an
[`:in` variable](query-inputs.md#inputs) that is given a whole number.
One query then answers every page.

```clojure
;; One page of names. The size of a page and its start are inputs.
(def page
  '[:find ?name
    :in $ ?size ?from
    :where [_ :name ?name]
    :order-by ?name
    :limit ?size
    :offset ?from])

;; The first page of two names, and the second.
(d/q page db 2 0) ;; => [["Bob"] ["Maya"]]
(d/q page db 2 2) ;; => [["Nora"]]
```

## Each form of `:find` shows the window { #ordered-forms }

The three sections go with every
[form of `:find`](query-forms.md#find-forms). The rows are put in
order and cut as described above, and the form is then made from the
window.

| Form | With an order, `d/q` returns | With no match |
| --- | --- | --- |
| Relation | A vector of rows in order | `[]` |
| Relation with `:keys`, `:strs` or `:syms` | A vector of maps in order | `[]` |
| Collection | A vector of values in order | `[]` |
| Tuple | The first row of the window | `nil` |
| Scalar | The first value of the window | `nil` |

```clojure
;; The relation form with :keys: a vector of maps in order.
(d/q '[:find ?name ?pay :keys name pay
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}]

;; The collection form: a vector of values in order.
(d/q '[:find [?name ...] :where [?e :name ?name] :order-by [?name :desc]] db)
;; => ["Nora" "Maya" "Bob"]
```

**The tuple and the scalar form return the first row of the order.**
Without an order they return one row of several, and which one is not
defined. With an order the row is the first after the offset, so the
query below is the best-paid employee, and with `:offset 1` it is the
second. Each takes one row, so a limit above one changes nothing, and
a limit of zero gives `nil`.

```clojure
;; The tuple form: the first row of the order.
(def best-paid
  '[:find [?name ?pay]
    :where [?e :name ?name] [?e :salary ?pay]
    :order-by [?pay :desc]])

;; The best-paid employee, and with :offset 1 the second.
(d/q best-paid db)                     ;; => ["Maya" 120000]
(d/q (into best-paid [:offset 1]) db) ;; => ["Nora" 105000]
```

**A collection is ordered by its one term.** The collection form has
one term of `:find`, and an order term names a term of `:find`, so a
vector of names can be in the order of the names and in no other. A
pulled column cannot stand in `:order-by`, so a collection of
[pulled maps](query-pull.md#pull-forms) takes `:limit` or `:offset`
alone, and is then in ascending order of the entities' IDs. To put
maps in the order of a value, name the value in `:find` beside the
pull and take rows, or maps of rows.

```clojure
;; Rows as maps, in the order of ?pay, which stands beside the pull.
(d/q '[:find ?pay (pull ?e [:name]) :keys pay person
       :where [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [{:pay 120000 :person {:db/id 101 :name "Maya"}} {:pay 105000 :person {:db/id 103 :name "Nora"}}]
```
