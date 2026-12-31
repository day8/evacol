# Database values: immutability, the schema, entity IDs and snapshots

An EvaCol **database** is an immutable value. No function changes one
in place. A **transaction** is a batch of edits. Applying one to a
database returns a new database, and the database it was applied to
stays valid and unchanged.

A **schema**, fixed when the database is created, declares which
attributes exist and what each may hold. Every fact is about an
entity, and an integer ID names the entity. A database lives in the
memory of the program that holds it, and it leaves that program as
plain data.

The examples use the three employees of the staff table from
[EAV and Datalog](eav.md).

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## A database is an immutable value { #database-values }

`d/empty-db` returns a database that has a schema and no facts.
`d/db-with` takes a database and a transaction and returns another
database. A transaction is a vector of edits. This page uses two
kinds, which [Transactions](transactions.md#assertion) explains: a
map, which gives the entity under `:db/id` a value for each of its
other keys, and `[:db/add e a v]`, which adds one fact.

The library keeps no current database of its own and has
[no connection object](datascript.md#no-connection). The program holds
the values it wants, for example in a var, an atom or re-frame2's
app-db.

Every function that reads takes the database to read as an argument.
[`d/q`](eav.md#in-clojurescript) runs a query against it.
[`(d/datoms db attr)`](api.md#datoms) returns the facts of one
attribute as `[entity value]` pairs, in ascending order of entity ID.
The attribute is the argument, so the pairs leave it out. The result
can be reduced or turned into a sequence, and the examples wrap it in
`vec`.

Three consequences follow from immutability.

* **The earlier database stays valid.** Code that holds it reads the
  same facts whatever transactions are applied afterwards.
* **Undo is keeping the earlier value.** There is nothing to roll
  back. The database from before the transaction is still there.
* **A database can branch.** Two transactions applied to the same
  parent database give two independent databases.

A new database is not a full copy. It shares with its parent all the
storage that the transaction did not touch, so an earlier database
that is kept costs only what later transactions replaced.

A database holds its current facts and no record of how it came to
hold them. Facts carry no
[transaction IDs](about-indexes.md#what-does-the-t-in-eavt-mean).
There is no log and no query “as of” an earlier time. The history of a
program's data is the set of database values the program chooses to
keep. What one transaction changed is available from the
[report](transaction-report.md#transaction-report) of that
transaction.

For example, two transactions are applied below to `db` separately.
One gives Bob a raise and the other moves him to Sales. The query
`bob` asks for the department and the salary of entity `102`.

```clojure
(def raised (d/db-with db [{:db/id 102 :salary 105000}]))
(def moved  (d/db-with db [{:db/id 102 :dept :sales}]))

(vec (d/datoms raised :salary)) ;; => [[101 120000] [102 105000] [103 105000]]
(vec (d/datoms moved :dept))    ;; => [[101 :engineering] [102 :sales] [103 :sales]]

(def bob '[:find ?dept ?pay :where [102 :dept ?dept] [102 :salary ?pay]])

(d/q bob raised) ;; => #{[:engineering 105000]}
(d/q bob moved)  ;; => #{[:sales 95000]}
(d/q bob db)     ;; => #{[:engineering 95000]}
```

`d/datoms` shows each edit among the facts of its attribute. The three
calls to `d/q` read the same entity from three databases. Neither
branch contains the other's edit. `db` is as it was, so holding `db`
is the undo.

## The schema declares every attribute { #schema }

The **schema** is the map given to `d/empty-db`. Each key is an
attribute, and each value is a map, the attribute's **specification**,
that declares its `:type` and its options. A transaction or a query
that names an attribute missing from the schema throws. The schema is
fixed when the database is created: no transaction adds an attribute
to it or removes one.

`:type` is required. It names one of eight types, and a transaction
rejects a value that does not fit. `nil` fits none of them.

| `:type` | Accepts |
| --- | --- |
| `:int` | An integer from -2,147,483,648 to 2,147,483,647, the signed 32-bit range. |
| `:long` | A JavaScript safe integer, from -9,007,199,254,740,991 to 9,007,199,254,740,991. |
| `:double` | Any finite number. `NaN` and the infinities are rejected. |
| `:boolean` | `true` or `false`. |
| `:string` | A string. |
| `:keyword` | A keyword. |
| `:ref` | An [entity ID](#entity-ids). The value is a [reference](eav.md#references) to another entity. |
| `:any` | An immutable value: a keyword, string, boolean, symbol, UUID or finite number, or a map, vector, list or set built from such values. A mutable JavaScript object, a ClojureScript record and a sorted map are rejected. |

A sorted map is rejected wherever it stands in a value: as the value
itself, as a key or a value of a map, or as an element of a vector, a
list or a set. A database compares the values it holds with `=`, and
ClojureScript's `=` throws when it looks a key of a plain map up in a
sorted map that cannot order the key against its own, as
`(= {:y 1} (sorted-map 5 1))` does. A sorted set is accepted as it
is: `=` of a plain set and a sorted set gives `false` where that of
the two maps throws.

The remedy is for the sorted map itself, wherever it stands.
`(into {} m)` gives a plain map with the same entries, and the value
that holds this map in its place is accepted. On a value that only
holds a sorted map, `into` changes nothing. So the data of the error
holds the sorted map that was met, under `:sorted`, beside the whole
value under `:value`.

A value is read from its start, a map by its keys and then by its
values, and it is rejected for the first thing in it that no value
may hold. So a value that holds several sorted maps is rejected for
one of them at a time, and where one sorted map holds another, the
outer one is met first. A value that holds something else that is
rejected, such as `NaN`, in a place that is read before its sorted
map gets `Value does not match the attribute type`, and the sorted
map is named once that is put right.

The first transaction below is rejected, and its message names the
remedy. The second stores the same entries in a plain map. The third
gives the sorted map inside a vector, and the data of its error holds
the map to make plain.

```clojure
(def notes (d/empty-db {:note {:type :any}}))
(def by-key (sorted-map :b 2 :a 1))

(try (d/db-with notes [[:db/add 1 :note by-key]])
     (catch :default error (ex-message error)))
;; => "A sorted map cannot be stored, so make it a plain map with (into {} m)"

(vec (d/datoms (d/db-with notes [[:db/add 1 :note (into {} by-key)]]) :note))
;; => [[1 {:a 1 :b 2}]]

(def found
  (try (d/db-with notes [[:db/add 1 :note [:x by-key]]])
       (catch :default error (:sorted (ex-data error)))))

(identical? found by-key) ;; => true
(vec (d/datoms (d/db-with notes [[:db/add 1 :note [:x (into {} found)]]]) :note))
;; => [[1 [:x {:a 1 :b 2}]]]
```

A specification may also set five options.

| Option | Default | Meaning |
| --- | --- | --- |
| `:many?` | `false` | With `true`, the attribute is [many-valued](eav.md#many-values): an entity may hold several values of it. [Replace or accumulate](transactions.md#replace-or-accumulate) gives the rule. |
| `:unique?` | `false` | With `true`, a value may belong to at most one entity. [Uniqueness](transaction-report.md#uniqueness) gives the rule. |
| `:upsert?` | `false` | With `true`, on an attribute that is also `:unique?`, an edit that carries a value and states no entity ID is about [the entity that holds the value](lookup-refs.md#upsert). |
| `:index?` | `false` | With `true`, the database keeps a [reverse index](indexes.md#declaring) from each value to the entities that have it. A `:ref` attribute and a `:unique?` attribute always have one. |
| `:block-size` | `512` | A setting of the storage layout. The facts of an attribute are stored in [blocks](block-updates.md#block-size), and this is the target number of facts in each. A positive integer. |

`d/empty-db` checks every specification and throws for one that it
cannot accept. The reference lists
[each such fault with its message](transaction-reference.md#messages-schema).

The examples below use this schema. It has the three attributes of
the staff table and four more.

```clojure
(def schema
  {:name    {:type :string}
   :email   {:type :string :unique? true}
   :dept    {:type :keyword :index? true}
   :salary  {:type :int}
   :active  {:type :boolean}
   :skill   {:type :keyword :many? true}
   :manager {:type :ref}})

(def staff
  (d/db-with (d/empty-db schema)
    [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
     {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
     {:db/id 103 :name "Nora" :dept :sales       :salary 105000}]))
```

No two employees may share an `:email`. `:dept` has a reverse index.
An employee may have several `:skill` values. `:manager` refers to
another employee.

The three calls below each break one rule of the schema.
`error-message` returns the message of the exception that a call
throws.

```clojure
(defn error-message [f]
  (try (f) (catch :default error (ex-message error))))

(error-message #(d/empty-db {:name {:type :string :indexed true}}))
;; => "Invalid attribute specification"

(error-message #(d/db-with staff [[:db/add 102 :nickname "Bobby"]]))
;; => "Unknown attribute"

(error-message #(d/db-with staff [[:db/add 102 :salary "high"]]))
;; => "Value does not match the attribute type"
```

`:indexed` is not an option, `:nickname` is not in the schema and
`"high"` is not an `:int`. Each exception also carries data that
identifies the fault, which `ex-data` returns.

## An entity ID is chosen by the caller or allocated by the database { #entity-ids }

An [entity ID](eav.md#eav) is an integer from 1 to 4,294,967,295, the
range of an unsigned 32-bit integer. A transaction names an entity in one
of three ways. It states the ID. It marks the entity as new, and the
database then [allocates](new-entities.md#new-entities) its ID. Or it
names an existing entity by a value that only that entity holds, with
a [lookup ref](lookup-refs.md#lookup-refs) or an
[upsert value](lookup-refs.md#upsert).

An entity is not declared, and nothing but a fact creates one. It
exists while at least one fact has its ID in the entity position, and
it stops existing when the last such fact is removed.

A `:ref` value is an entity ID with the same range. EvaCol does not
require the entity it names to have any facts.

For example, the first call below uses an ID outside the range, and
the transaction after it makes entity `999` Nora's manager.

```clojure
(error-message #(d/db-with staff [{:db/id 0 :name "Zed"}]))
;; => "Entity IDs must be positive uint32 integers"

(def dangling (d/db-with staff [[:db/add 103 :manager 999]]))

(vec (d/datoms dangling :manager)) ;; => [[103 999]]
(d/q '[:find ?name :where [999 :name ?name]] dangling) ;; => #{}
```

The reference is stored although entity `999` has no facts of its own,
and a query for its name finds nothing.

## A database leaves the program as plain data { #save-and-restore }

A database value cannot be printed, stored or sent to another
process. It is opaque. It refers to typed arrays and to functions,
and a printed copy or a JSON copy of it cannot bring those back.

`d/snapshot` returns the contents of a database as plain ClojureScript
data, called a **snapshot**, and `d/restore` builds a database from
one. A snapshot can be printed, stored, sent and
[compared](saving.md#compare).

For example, `saved` below is a snapshot of `staff`, and `restored` is
a database built from it.

```clojure
(def saved (d/snapshot staff))
(def restored (d/restore saved))

(get-in saved [:facts :salary]) ;; => [[101 120000] [102 95000] [103 105000]]
(vec (d/datoms restored :salary)) ;; => [[101 120000] [102 95000] [103 105000]]
(= saved (d/snapshot restored)) ;; => true
```

The snapshot holds the salaries as a vector of `[entity value]` pairs
in entity ID order, which is plain data. The database built from it
holds the same salaries. No employee of `staff` has a `:skill`, the
one many-valued attribute of the schema, so a snapshot of that
database equals the first as it stands. Under a many-valued attribute
a restore may store an entity's values in another order, and the two
snapshots are then compared with each vector as a set.
[Load, save and restore](saving.md#snapshot) describes what a snapshot
holds and how `d/restore` rebuilds a database from it.
