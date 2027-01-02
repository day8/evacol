# Pull in a query: an entity's map in each row

A query often returns entity IDs, and a program usually wants the
attributes of those entities. A **pull expression** in `:find`
returns them in the row. `(pull ?e pattern)` stands where a variable
would, and its column holds the map that [`d/pull`](pull.md) returns
for the entity bound to `?e`.

The clauses decide which rows there are, as in any query, and each
row then gets its maps.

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

## `(pull ?e pattern)` returns an entity's map in a row { #pull-in-find }

A pull expression is a list holding the symbol `pull`, a variable and
a pattern. The query below finds the employees who earn at least
100,000 and returns each ID beside a map of the name and department.

```clojure
;; Those who earn at least 100,000: each ID beside a map.
(d/q '[:find ?e (pull ?e [:name :dept])
       :where [?e :salary ?pay] [(>= ?pay 100000)]]
     db)
;; => #{[101 {:db/id 101 :name "Maya" :dept :engineering}] [103 {:db/id 103 :name "Nora" :dept :sales}]}
```

The pattern is any [pull pattern](pull.md#attribute-vector): a vector
of attributes, `*`, a map that [follows a reference](pull-references.md#nested),
an underscore that [reads one backwards](pull-references.md#reverse) and
[three dots that repeat](pull-recursion.md#recursion). A pattern that is wrong
is rejected with the message that `d/pull` gives for it, before the
query runs. The query below returns each employee who has a
manager, with the manager's name inside the map.

```clojure
;; Each employee who has a manager, with the manager's name in the map.
(d/q '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :manager _]] db)
;; => #{[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}] [{:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob"}}]}
```

The pattern can also be an input. `:in` names a variable for it, and
the argument is the pattern. The form `(pull $ ?e pattern)`, which
names the database, is accepted and means the same.

```clojure
;; The pattern is the input ?card.
(d/q '[:find (pull ?e ?card) :in $ ?card :where [?e :dept :sales]] db [:name :salary])
;; => #{[{:db/id 103 :name "Nora" :salary 105000}]}
```

## The rows are found first, and their entities are pulled together { #pulled-together }

The variable of a pull expression is found as any other variable is,
and the maps are made once the rows are known. Three things follow.

* **Several expressions can stand in one `:find`.** They can pull
  different variables, or the same variable with different patterns.
* **A pulled variable can stand beside an aggregate.** It is one of
  the variables that the rows are [grouped by](aggregates.md#groups),
  and `:with` works as it does elsewhere.
* **The entities are pulled together.** Each distinct entity of a
  column is pulled once, in [one batch](pull-many.md#nested-batches) for
  the column, however many rows it stands in. The batch is read as one
  [`d/pull-many`](pull-many.md#pull-many) call over those entities
  would read it.

```clojure
;; Each manager's map, beside the number who report to them.
(d/q '[:find (pull ?m [:name]) (count ?e) :where [?e :manager ?m]] db)
;; => #{[{:db/id 101 :name "Maya"} 1] [{:db/id 102 :name "Bob"} 1]}

;; Two pull expressions: each person in Sales, and their manager.
(d/q '[:find (pull ?e [:name]) (pull ?m [:name :dept]) :where [?e :manager ?m] [?e :dept :sales]] db)
;; => #{[{:db/id 103 :name "Nora"} {:db/id 102 :name "Bob" :dept :engineering}]}
```

## A pulled variable holds entity IDs, and every ID gets a map { #pulled-ids }

The map in a row always holds `:db/id`. `d/pull` returns `nil` for an
ID with no facts, and a row cannot leave its column out, so an entity
with no facts gives a map of its ID alone. That is also what a
[nested pattern returns](pull-references.md#nested-many) for a reference to such an
entity. In the query below the IDs are inputs, and 999 names nothing.

```clojure
;; The IDs are inputs. 999 names nothing and gets a map of its ID alone.
(d/q '[:find (pull ?e [:name]) :in $ [?e ...] :where [(missing? $ ?e :manager)]] db [101 999])
;; => #{[{:db/id 101 :name "Maya"}] [{:db/id 999}]}
```

A pulled variable must be bound to entity IDs. A row whose value is a
string, a keyword or any other value that cannot be an ID throws when
the query runs. A whole number from 1 to 4,294,967,295 is read as an
ID whatever attribute it came from, as `d/pull` reads any entity ID
it is given.

```clojure
;; ?name is bound to strings, which cannot be entity IDs.
(try
  (d/q '[:find (pull ?name [:dept]) :where [_ :name ?name]] db)
  (catch :default error (ex-message error)))
;; => "A pulled variable must be bound to entity IDs"
```

## The collection form returns the maps and nothing else { #pull-forms }

A pull expression is a term of `:find`, so it can be written in any
[form](query-forms.md#find-forms). A query with one pulled column
gives a set of rows that each hold one map. Written as
`[(pull ?e pattern) ...]`, it returns a vector of the maps, one for
each distinct entity. One call then does the work of a query for the
IDs and a [`d/pull-many`](pull-many.md#pull-many) of them. The scalar
form returns one map.

```clojure
;; The collection form: a vector of the maps.
(d/q '[:find [(pull ?e [:name]) ...] :where [?e :dept :sales]] db)
;; => [{:db/id 103 :name "Nora"}]

;; The scalar form: one map.
(d/q '[:find (pull ?e [:name :dept]) . :where [?e :name "Bob"]] db)
;; => {:db/id 102 :name "Bob" :dept :engineering}
```

A set hashes and compares the rows it holds, maps included, so a set
of rows cannot hold a map that a
[recursive pattern](pull-recursion.md#recursion) has nested some thousands of
levels deep. The query reference gives
[that limit, the forms it does not apply to and the other limits of a pull expression](queries.md#pull-limits).
