# Forms of a result: a vector of values, one row, one value, or maps

A set of rows is the general result of a query, and it is often more
than the caller wants: a list of single values, the one row that a
query matches, or one value. `:find` can be written in a **form**
that returns each of these directly, and a section of names turns
each row into a map.

**Each form presents the same rows in another way.** The clauses find
the rows as they always do, and the form says what to make of them.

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

## `:find` can ask for a vector of values, one row or one value { #find-forms }

The form with no brackets and no dot is the **relation** form, which
returns the set of rows. There are three others.

| Form | `:find` is written | `d/q` returns | With no match |
| --- | --- | --- | --- |
| Relation | `:find ?name ?pay` | A set of rows | `#{}` |
| Collection | `:find [?name ...]` | A vector that holds the one value of each row | `[]` |
| Tuple | `:find [?name ?pay]` | One row, as a vector | `nil` |
| Scalar | `:find ?name .` | The one value of one row | `nil` |

The collection and the scalar form take one term, and the tuple form
takes one or more. A term is a variable or an
[aggregate](aggregates.md), as in the relation form. The three dots
and the single dot are written as they appear here.

```clojure
;; The collection form: a vector of the names.
(sort (d/q '[:find [?name ...] :where [?e :name ?name]] db))
;; => ("Bob" "Maya" "Nora")

;; The tuple form: one row.
(d/q '[:find [?name ?pay] :where [102 :name ?name] [102 :salary ?pay]] db)
;; => ["Bob" 95000]

;; The scalar form: one value, of a variable and then of an aggregate.
(d/q '[:find ?pay . :where [102 :salary ?pay]] db) ;; => 95000

(d/q '[:find (count ?e) . :where [?e :dept :engineering]] db) ;; => 2

;; The tuple form with two aggregates.
(d/q '[:find [(min ?pay) (max ?pay)] :where [?e :salary ?pay]] db)
;; => [95000 120000]
```

**A collection holds each distinct value once, in no order.** It is
made from the rows, and the rows are a set. Two employees in one
department give that department once. The vector can be counted and
walked, and a caller who needs an order sorts it, as the first example
does. The order is not defined, so two collections are compared as
sets or after sorting. A query
[with an order](query-order.md#ordered-forms) is the exception, and
its collection is in that order.

```clojure
;; Two employees are in Engineering, and it comes once.
(sort (d/q '[:find [?dept ...] :where [?e :dept ?dept]] db))
;; => (:engineering :sales)
```

**The tuple and the scalar form are for a query with one row.** When
the query matches several rows, the form returns one of them, and
which one is not defined. A query that can match many rows either
reduces them to one row with an aggregate, as the count does above,
or is written in the relation or the collection form, or
[puts its rows in an order](query-order.md#ordered-forms) and so says
which row is the first.

**No match gives `nil`, for an aggregate too.** An aggregate over
[no matches has no row](aggregate-functions.md#empty-input), so a count of
nothing in the scalar form is `nil` and not 0.

```clojure
;; No match gives nil, and the caller reads nil as 0.
(d/q '[:find (count ?e) . :where [?e :dept :legal]] db) ;; => nil
(or (d/q '[:find (count ?e) . :where [?e :dept :legal]] db) 0) ;; => 0
```

A form is the whole of `:find`. A collection or a tuple beside
another term, a dot that does not end the section and a collection
of two terms are each rejected before the query runs, with a
message that shows the form.

```clojure
;; A collection form beside another term.
(try (d/q '[:find [?name ...] ?pay :where [?e :name ?name] [?e :salary ?pay]] db)
     (catch :default error (ex-message error)))
;; => "A collection form such as [?name ...] or a tuple form such as [?name ?age] is the whole of :find"
```

## `:keys`, `:strs` and `:syms` return each row as a map { #return-maps }

A row is read by position, and the positions are those of `:find`. A
section of names lets the caller read a row by name. `:keys` takes
one symbol for each `:find` term, and each row becomes a map from
those names, as keywords, to the values of the row. `:strs` gives the
same map with strings as its keys, and `:syms` with symbols.

```clojure
;; :keys names the two positions, and each row becomes a map.
(d/q '[:find ?name ?pay :keys name pay
       :where [?e :name ?name] [?e :salary ?pay] [(> ?pay 100000)]]
     db)
;; => #{{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}}

;; The tuple form with :strs: one map, with strings as its keys.
(d/q '[:find [?name ?pay] :strs name pay :where [102 :name ?name] [102 :salary ?pay]] db)
;; => {"name" "Bob" "pay" 95000}
```

The names go with a row. The relation form then returns a set of
maps, and the tuple form one map, or `nil` when nothing matches. The
collection and the scalar form return values and not rows, so a
section of names is rejected with either. A query has one of the
three sections, with as many names as `:find` has terms and no name
twice.

```clojure
;; One name for two terms.
(try (d/q '[:find ?name ?pay :keys name :where [?e :name ?name] [?e :salary ?pay]] db)
     (catch :default error (ex-message error)))
;; => ":keys takes one name for each :find element: 2 here, and 1 given"
```
