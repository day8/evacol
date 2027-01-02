# Queries: patterns in `:where` and the set of rows they return

A **query** asks a question of a database. It is a vector of plain
data with two required sections. `:where` lists the **clauses** that
must hold, and `:find` names what to return. The clause that reads
facts is the **pattern**. Every way of satisfying all the clauses at
once is a match, and the matches give the **rows** of the result.

[Facts as triples, queries as patterns](eav.md) introduces a pattern,
a variable and a join in the browser. In ClojureScript the same
queries are run with `d/q`.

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

## `d/q` runs a query against one database { #running-a-query }

`(d/q query db)` takes a query and a
[database](values.md#database-values) and returns a set of rows. Each
section of the query starts with its keyword and runs to the next
keyword, or to the end of the vector. The quote in front of the vector
[passes it to `d/q` as data](eav.md#in-clojurescript).

For example, the query below has the two required sections and a
single clause.

```clojure
;; The name of every entity that has one.
(d/q '[:find ?name :where [?e :name ?name]] db)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

`d/q` computes its answer from the database it is given. It keeps no
result: a second call computes the answer again. A query is data and
contains no code: nothing in it is evaluated as a function. The query
reference lists
[every section a query can have and every kind of clause](queries.md#query-shape).

## A pattern has three positions and a declared attribute { #patterns }

A [pattern](eav.md#patterns) is a vector with exactly three positions:
entity, attribute and value. The attribute must be a keyword that the
[schema](values.md#schema) declares. The entity and the value can each
be a constant, a variable or the wildcard `_`.

The clauses are read in the order they are written. What reaches a
clause is a **match**: one value for each variable that the clauses
before it have bound. A pattern extends the match with each fact that
fits, and a match that no fact fits is dropped.

| In the entity or value position | A fact fits when | Binds |
| --- | --- | --- |
| A constant, such as `102`, `"Bob"` or `:sales` | It has exactly that entity or value. | Nothing |
| A variable that is already bound | It agrees with the variable's value. This is a [join](eav.md#joins). | Nothing |
| A variable that is not yet bound | Always. | The variable, to that part of the fact |
| The wildcard `_` | Always. | Nothing |

A variable is already bound when an earlier clause has bound it.

The first query below has a constant entity and the second a constant
value. In the third, `?e` is unbound in the first pattern and bound in
the second, so the second pattern reads the name of each engineer the
first one found.

```clojure
;; A constant in the entity position, and then one in the value position.
(d/q '[:find ?pay :where [102 :salary ?pay]] db) ;; => #{[95000]}
(d/q '[:find ?e :where [?e :dept :sales]] db)    ;; => #{[103]}

;; A join on ?e: each engineer, with their name.
(d/q '[:find ?e ?name :where [?e :dept :engineering] [?e :name ?name]] db)
;; => #{[101 "Maya"] [102 "Bob"]}
```

The wildcard asks only that a fact exists. The query below returns
every employee who has a manager, whoever the manager is. Maya has no
`:manager` fact and is absent. Each `_` stands alone, so two wildcards
in one query are unrelated.

```clojure
;; Every employee who has a manager, whoever the manager is.
(d/q '[:find ?e :where [?e :manager _]] db) ;; => #{[102] [103]}
```

An attribute that the schema does not declare is an error. It is not
treated as an attribute with no facts.

```clojure
;; The schema does not declare :age.
(try
  (d/q '[:find ?e :where [?e :age ?years]] db)
  (catch :default error (ex-message error)))
;; => "Expected [entity known-attribute value]"
```

The same error rejects an **attribute variable**, a variable in the
attribute position such as `[?e ?a "Bob"]`. It also rejects a pattern
with two positions or four. A pattern that leaves the value out,
`[?e :name]`, is written `[?e :name _]`.

`nil` cannot appear in a pattern. An entity without a value for an
attribute [has no fact for it](transactions.md#missing-values), and a
[negation](query-absence.md#negation) is the way to ask for such
entities.

## The result is a set of rows { #results }

`d/q` returns a ClojureScript set. Each element is a **row**: a vector
with one entry for each **term** of `:find`, in the order the terms
are written. A term here is a variable. Every variable in `:find` must
be bound by `:where`, or the query is rejected with “Invalid :find
term or unbound variable”.

Four consequences follow from the result being a set of vectors.

* **No match gives the empty set.** The result is `#{}`, never `nil`.
* **Each distinct row appears once.** Matches that agree on every
  `:find` term produce one row, so
  [leaving a variable out of `:find` can return fewer rows](eav.md#many-values).
* **The rows have no order.** A printed result may list them in any
  order. A query with [`:order-by`](query-order.md#order-and-limit)
  returns a vector of rows in order instead.
* **A single value still comes in a row.** A query for one value
  returns a set holding one row with one entry, unless `:find` asks
  for [the value alone](query-forms.md#find-forms).

```clojure
;; The columns are in :find order: salary, then name.
(d/q '[:find ?pay ?name :where [?e :name ?name] [?e :salary ?pay]] db)
;; => #{[120000 "Maya"] [95000 "Bob"] [105000 "Nora"]}

;; Maya and Bob give the same row, and a set holds it once.
(d/q '[:find ?dept :where [?e :dept ?dept]] db)
;; => #{[:engineering] [:sales]}

;; No match gives the empty set.
(d/q '[:find ?e :where [?e :dept :legal]] db) ;; => #{}

;; ffirst takes the one value out of the one row.
(ffirst (d/q '[:find ?pay :where [102 :salary ?pay]] db)) ;; => 95000
```

The first result has its columns in `:find` order, salary first. The
second has two rows for three employees, because Maya and Bob give the
same row. The third matches nothing. The last line takes the single
value out of a one-row, one-column result with `ffirst`.
