# Transactions: asserting, replacing and retracting facts

A **transaction** is how facts enter and leave a
[database](values.md#database-values). It is a batch of **edits**,
and its result is a new database. An edit either **asserts** facts,
so that the new database holds them, or **retracts** facts, so that it
does not.

What an assertion does to a value that is already there depends on the
attribute: a single value is replaced, and many values accumulate. An
entity with no value for an attribute has no fact for it, and `nil` is
not a value, so a value is taken away by a retraction and never by
asserting `nil` in its place.

The examples use the three employees of the staff table and the
schema of [Database values](values.md#schema). `error-message` returns
the message of the exception that a call throws.

```clojure
(require '[evacol.core :as d])

;; The schema: the three attributes of the staff table and four more.
(def schema
  {:name    {:type :string}
   :email   {:type :string :unique? true}
   :dept    {:type :keyword :index? true}
   :salary  {:type :int}
   :active  {:type :boolean}
   :skill   {:type :keyword :many? true}
   :manager {:type :ref}})

;; The three employees of the staff table.
(def staff
  (d/db-with (d/empty-db schema)
    [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
     {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
     {:db/id 103 :name "Nora" :dept :sales       :salary 105000}]))

;; The message of the exception that a call throws.
(defn error-message [f]
  (try (f) (catch :default error (ex-message error))))
```

## A transaction is an ordered batch of edits { #transactions }

One call to `d/db-with` applies a transaction. The transaction is the
second argument, a sequential collection of edits: a vector, a list or
a lazy sequence. `d/db-with` returns the new database.
[`d/with`](transaction-report.md#transaction-report) applies the edits
in the same way and returns a report of what they changed.

An edit has one of five forms.

| Edit | Effect |
| --- | --- |
| `{:db/id e :a v …}` | Asserts one fact about entity `e` for each attribute in the map. Without `:db/id`, the entity is a [new one](new-entities.md#new-entities). |
| `[:db/add e a v]` | Asserts the fact `[e a v]`. |
| `[:db/retract e a v]` | Removes the fact `[e a v]`. |
| `[:db/retract e a]` | Removes every value that entity `e` has for attribute `a`. |
| `[:db/retractEntity e]` | Removes every fact about entity `e` and every reference to it. |

The first two forms are **additions** and the last three are
**retractions**.

In every form `e` is an [entity ID](values.md#entity-ids), `a` must be
an attribute in the schema and `v` must fit the attribute's type. An
edit in any other form throws, and the reference gives
[what may stand in each position](transaction-reference.md#edit-positions).
Two other ways of writing `e` name an entity without its ID: a
[temporary ID](new-entities.md#temporary-ids) names a new entity in an
addition, and a [lookup ref](lookup-refs.md#lookup-refs) names an
existing one by a unique value.

## Entity maps and `:db/add` assert facts { #assertion }

`[:db/add e a v]` asserts one fact: entity `e` has value `v` for
attribute `a`. An **entity map** asserts several facts about one
entity. Its `:db/id` entry gives the entity, and every other entry is
an attribute with its value. For a many-valued attribute the value in
the map must be a vector, a set or a list, and each element becomes a
fact of its own. A lazy sequence, such as the result of `map` or
`for`, is refused until `vec` or `set` makes a collection of it.

An entity map merges. It asserts the facts it lists and leaves the
entity's other attributes as they were. The entity need not have any
facts beforehand.

For example, the transaction below adds email addresses, skills and
managers to the three employees, using both forms.

```clojure
(def team
  (d/db-with staff
    ;; Two entity maps. Each asserts several facts about one entity.
    [{:db/id 101 :email "maya@example.com" :skill [:sql]}
     {:db/id 102 :email "bob@example.com" :skill [:sql :python] :manager 101}
     ;; Three :db/add edits. Each asserts one fact.
     [:db/add 103 :email "nora@example.com"]
     [:db/add 103 :manager 102]
     [:db/add 103 :active false]]))

(set (d/datoms team :skill))   ;; => #{[101 :sql] [102 :sql] [102 :python]}
(vec (d/datoms team :manager)) ;; => [[102 101] [103 102]]
(vec (d/datoms team :name))    ;; => [[101 "Maya"] [102 "Bob"] [103 "Nora"]]
```

Bob's two skills are two facts. `d/datoms` gives a many-valued
attribute one pair for each value, and the examples wrap those pairs
in `set`, because the values of one entity have no order. No map
mentioned `:name`, and the three names are as they were.

A many-valued attribute given a bare value in a map throws.

```clojure
;; :skill is many-valued, and :sql is a bare value.
(error-message #(d/db-with team [{:db/id 103 :skill :sql}]))
;; => "Many-valued map entries require a collection"
```

## A single value is replaced and many values accumulate { #replace-or-accumulate }

What an assertion does to the values already present depends on the
attribute's `:many?` option.

* **Single-valued**, the default. An entity has at most one value.
  Asserting a value replaces the one the entity had.
* **Many-valued**, with `:many? true`. An entity has a set of values.
  Asserting a value adds it to the set. The set holds each distinct
  value once.

Asserting a fact that the database already holds changes nothing, for
either kind.

For example, the map below asserts a salary and two skills for Bob,
who already has one salary and the skills `:sql` and `:python`.

```clojure
;; A new salary and two skills for Bob, who has :sql and :python.
(def promoted (d/db-with team [{:db/id 102 :salary 99000 :skill [:rust :sql]}]))

(vec (d/datoms promoted :salary))
;; => [[101 120000] [102 99000] [103 105000]]
(set (d/datoms promoted :skill))
;; => #{[101 :sql] [102 :sql] [102 :python] [102 :rust]}
```

The new salary took the place of the old one, and `:rust` joined the
other two skills. Bob already had `:sql`, and asserting it again
changed nothing. Replacing the whole set of a many-valued attribute
takes a [retraction](#retraction) first.

## Retraction removes a value, an attribute or an entity { #retraction }

A retraction removes facts. The three forms differ in how much they
remove.

* `[:db/retract e a v]` removes the single fact `[e a v]`. If the
  database does not hold that fact, the edit has no effect.
* `[:db/retract e a]` removes every value that entity `e` has for
  attribute `a`.
* `[:db/retractEntity e]` removes every fact whose entity is `e`. It
  also removes every fact of a `:ref` attribute whose value is `e`,
  whichever entity holds it.

The first two forms are shown below on Bob's skills. `replaced`
combines a retraction with an entity map to give him a new set.

```clojure
;; One value is retracted: Bob loses :python.
(def fewer (d/db-with team [[:db/retract 102 :skill :python]]))
(set (d/datoms fewer :skill)) ;; => #{[101 :sql] [102 :sql]}

;; The attribute is retracted: Bob loses every skill.
(def cleared (d/db-with team [[:db/retract 102 :skill]]))
(set (d/datoms cleared :skill)) ;; => #{[101 :sql]}

;; A retraction and then an entity map: Bob's skills become :rust alone.
(def replaced
  (d/db-with team [[:db/retract 102 :skill]
                   {:db/id 102 :skill [:rust]}]))
(set (d/datoms replaced :skill)) ;; => #{[101 :sql] [102 :rust]}
```

`[:db/retractEntity 102]` removes Bob. In `team` he has seven facts of
his own, and Nora's `:manager` fact refers to him.

```clojure
;; Bob is removed: every fact about entity 102, and every reference to it.
(def departed (d/db-with team [[:db/retractEntity 102]]))

(vec (d/datoms departed :name))    ;; => [[101 "Maya"] [103 "Nora"]]
;; The :manager facts before and after. Nora's reference to Bob went too.
(vec (d/datoms team :manager))     ;; => [[102 101] [103 102]]
(vec (d/datoms departed :manager)) ;; => []
```

Entity `102` no longer exists in `departed`. Both `:manager` facts are
gone. `[102 101]` was a fact of Bob's own, and `[103 102]` was Nora's
reference to him. Nora has lost that one fact and kept the rest.

## Absent is not nil, zero or false { #missing-values }

For each entity and attribute the database either holds a fact or
holds nothing. Absence is not stored. There is no placeholder and no
null, and asserting `nil` throws for every type. An entity that is to
lose a value loses the fact, by a [retraction](#retraction). Zero,
`false` and the empty string are ordinary values, and each is a stored
fact like any other.

Reads keep the two cases apart. `d/datoms` lists stored facts and a
[pattern](eav.md#patterns) matches stored facts, so an entity without
the fact gives no pair and no row.

For example, in `team` only Nora has an `:active` fact, and its value
is `false`. The transaction below marks Maya as active and sets Bob's
salary to zero.

```clojure
;; Maya is marked as active, and Bob's salary is set to zero.
(def flagged (d/db-with team [{:db/id 101 :active true}
                              {:db/id 102 :salary 0}]))

;; Who has an :active fact, and its value.
(d/q '[:find ?e ?active :where [?e :active ?active]] flagged)
;; => #{[101 true] [103 false]}
(vec (d/datoms flagged :salary))
;; => [[101 120000] [102 0] [103 105000]]

;; nil is not a value, so it cannot be asserted.
(error-message #(d/db-with team [[:db/add 102 :active nil]]))
;; => "Value does not match the attribute type"
```

The query returns a row for Nora's `false` and none for Bob, who has
no `:active` fact. His salary of zero is a fact beside the other two.
