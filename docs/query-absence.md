# Absent values in a query: `not`, `missing?` and `get-else`

An entity without a value for an attribute
[has no fact for it](transactions.md#missing-values). A pattern matches
facts, so it cannot find what is not there. `[?e :manager ?boss]`
matches Bob and Nora and says nothing about Maya, who has no manager.

Three kinds of clause ask about absence. A **negation** keeps a match
when no fact fits a pattern. `missing?` is the negation that asks
whether an entity has any value for one attribute. An **optional
value**, written with `get-else`, keeps every match and binds a
default where the value is absent.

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

## `(not […])` keeps a match when no fact fits { #negation }

A negation is a list holding the symbol `not` and one pattern, such
as `(not [?e :manager _])`. It keeps a match when the database has no
fact that fits the pattern, and rejects the match when at least one
fact does. It binds nothing.

Every variable in the negated pattern must already be bound, by `:in`
or by an earlier clause. The wildcard `_` is allowed and means “any
entity” or “any value”. A negation therefore tests matches that other
clauses produced. It cannot produce matches of its own.

The first query below returns the employees with no `:manager` fact.
The second returns those with no fact saying they work in Sales.

```clojure
;; The employees with no :manager fact.
(d/q '[:find ?name :where [?e :name ?name] (not [?e :manager _])] db)
;; => #{["Maya"]}
;; The employees with no fact that says they work in Sales.
(d/q '[:find ?name :where [?e :name ?name] (not [?e :dept :sales])] db)
;; => #{["Maya"] ["Bob"]}
```

A variable that nothing else binds makes the query an error. In the
query below `?boss` appears only inside the negation. With `_` in its
place the query is the first one above.

```clojure
;; ?boss appears only inside the negation, so nothing binds it.
(try
  (d/q '[:find ?name :where [?e :name ?name] (not [?e :manager ?boss])] db)
  (catch :default error (ex-message error)))
;; => "Negation requires bound variables or wildcards. Nil is not a fact."
```

A negation holds one pattern. A comparison is negated
by its opposite, such as `[(<= ?pay 100000)]` for `[(> ?pay 100000)]`.
A [text predicate](query-predicates.md#text-predicates) has no
opposite, so `:where` cannot negate one.
A query can list several negations, and a match must pass every one.
There is no form that negates several clauses as a group.

## `missing?` keeps a match when the entity has no value { #missing }

The clause `[(missing? $ ?e :manager)]` keeps a match when the entity
has no fact for the attribute. It binds nothing. It is the negation
`(not [?e :manager _])` under the name that DataScript and Datomic
give it, and EvaCol treats the two forms as one clause. The `$` stands
for the database and is always written.

```clojure
;; missing? asks the same question as (not [?e :manager _]).
(d/q '[:find ?name :where [?e :name ?name] [(missing? $ ?e :manager)]] db)
;; => #{["Maya"]}
```

The entity is a bound variable or an entity ID, and the attribute is
declared. The attribute can be many-valued: the match is kept when the
entity has none of its values.

`missing?` cannot stand inside `not`. Its negation is the pattern
itself, `[?e :manager _]`, and the message says so.

```clojure
;; A missing? cannot stand inside not.
(try
  (d/q '[:find ?name :where [?e :name ?name] (not [(missing? $ ?e :manager)])] db)
  (catch :default error (ex-message error)))
;; => "not takes a pattern. The negation of [(missing? $ ?entity :attribute)] is the pattern [?entity :attribute _]"
```

## `get-else` binds a value, or a default where there is none { #get-else }

A negation drops the matches that have a value, and a pattern drops
those that have none. An optional value keeps both. The clause
`[(get-else $ ?e :manager 0) ?boss]` binds `?boss` to the entity's
manager where it has one, and to the default `0` where it has none.

The call has four operands, in this order.

| Operand | Holds |
| --- | --- |
| `$` | The database. It is always written. |
| Entity | A variable that an earlier clause or `:in` bound, or an entity ID. |
| Attribute | A declared single-valued attribute. |
| Default | Any value but `nil`, or a variable that an earlier clause or `:in` bound. |

After the call comes the variable that receives the value.

```clojure
;; Each employee with their manager, or with 0 where they have none.
(d/q '[:find ?name ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager 0) ?boss]]
     db)
;; => #{["Maya" 0] ["Bob" 101] ["Nora" 102]}
```

The default is a value like any other once it is bound. A predicate
can test it and an [aggregate](aggregates.md) can count it. It need
not have the type of the attribute: the default below is a string
beside a reference attribute, and the second query takes its default
from an input.

```clojure
;; The default is a string, beside a reference attribute.
(d/q '[:find ?name ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager "nobody") ?boss]]
     db)
;; => #{["Maya" "nobody"] ["Bob" 101] ["Nora" 102]}

;; The default comes from an input, and an aggregate counts it as a value.
(d/q '[:find ?boss (count ?e)
       :in $ ?none
       :where [?e :name _] [(get-else $ ?e :manager ?none) ?boss]]
     db -1)
;; => #{[-1 1] [101 1] [102 1]}
```

The entity can be any bound value. An ID with no facts has no value
for the attribute, and neither has a value that is not an entity ID,
such as a string. Both get the default.

```clojure
;; 999 has no facts, so it gets the default.
(d/q '[:find ?e ?pay :in $ [?e ...] :where [(get-else $ ?e :salary 0) ?pay]]
     db [101 999])
;; => #{[101 120000] [999 0]}
```

The attribute must be single-valued. For a many-valued attribute, a
pattern binds each of its values and `missing?` finds the entities
with none. A `get-else` cannot stand inside `not`: the value
it binds is tested by a predicate after it. The query reference lists
[every form that `get-else` rejects](queries.md#get-else-refusals),
and says what the clause does when the variable after it is already
bound.
