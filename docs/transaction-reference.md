# Schema and edit reference: what may stand in each position, the exact rules and every message

A schema declares the attributes of a database, and a transaction
changes its facts with edits of five forms. A transaction can name an
entity by an ID, by a temporary ID, by a lookup ref or by an upsert
value. `d/with` reports what a transaction changed, the first batch of
an empty database goes through a loader, and `d/snapshot` and
`d/restore` turn a database into plain data and back.

Each of these is taught on the page that its row in the table below
links to. The exact rules,
[every message that refuses a schema, a transaction or a snapshot](#messages)
and
[what the later parts of the site add to a database value](#beyond-the-facts)
are here.

| Form | Example | Taught in |
| --- | --- | --- |
| Schema | `{:email {:type :string :unique? true}}` | [The schema](values.md#schema), with the eight types and the five options |
| Entity map | `{:db/id 102 :salary 99000}` | [Assertion](transactions.md#assertion) |
| `:db/add` | `[:db/add 102 :skill :rust]` | [Assertion](transactions.md#assertion) and [replace or accumulate](transactions.md#replace-or-accumulate) |
| Retraction | `[:db/retract 102 :skill :python]`, `[:db/retract 102 :skill]` | [Retraction](transactions.md#retraction) |
| Retraction of an entity | `[:db/retractEntity 102]` | [Retraction](transactions.md#retraction) |
| Map without `:db/id` | `{:name "Omar"}` | [New entities](new-entities.md#new-entities) and the [allocation mark](new-entities.md#allocation-mark) |
| Temporary ID | `{:db/id -1 :name "Rae"}` | [Temporary IDs](new-entities.md#temporary-ids) |
| Lookup ref | `[:email "bob@example.com"]` | [Lookup refs](lookup-refs.md#lookup-refs) |
| Upsert value | `{:email "bob@example.com" :dept :sales}` | [Upsert](lookup-refs.md#upsert) |
| Report | `(d/with db tx)` | [The report](transaction-report.md#transaction-report) |
| Initial batch | `(d/db-with (d/empty-db schema) tx)` | [Loading the first facts](saving.md#load-an-initial-batch) |
| Snapshot | `(d/restore (d/snapshot db))` | [What a snapshot holds](saving.md#snapshot) and [`d/restore`](saving.md#restore) |

The examples use `team`, the three employees of the staff table with
email addresses, skills and managers, and `directory`, two of them
under a schema whose `:email` is an upsert attribute. `error-message`
returns the message of the exception that a call throws.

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

;; The same employees with email addresses, skills and managers.
(def team
  (d/db-with staff
    [{:db/id 101 :email "maya@example.com" :skill [:sql]}
     {:db/id 102 :email "bob@example.com" :skill [:sql :python] :manager 101}
     [:db/add 103 :email "nora@example.com"]
     [:db/add 103 :manager 102]
     [:db/add 103 :active false]]))

;; Maya and Bob, under the schema of team with :email made an upsert attribute.
(def directory
  (d/db-with (d/empty-db (assoc-in schema [:email :upsert?] true))
             [{:db/id 101 :name "Maya" :email "maya@example.com" :dept :engineering}
              {:db/id 102 :name "Bob" :email "bob@example.com" :dept :engineering}]))

;; The message of the exception that a call throws.
(defn error-message [f]
  (try (f) (catch :default error (ex-message error))))
```

## What may stand in each position of an edit { #edit-positions }

The transaction given to `d/db-with` or `d/with` must be sequential,
and each of its elements a map or a vector. In a vector, the first
element and the number of elements select the form.

| Edit | `e` | `v` |
| --- | --- | --- |
| `{:db/id e :a v …}` | An entity ID, a temporary ID or a lookup ref. Absent or `nil` for a new entity. | A value of the attribute's type. For a many-valued attribute, a vector, a set or a list of such values. For a `:ref` attribute, also a temporary ID or a lookup ref. |
| `[:db/add e a v]` | An entity ID, a temporary ID or a lookup ref. | One value of the attribute's type. For a `:ref` attribute, also a temporary ID or a lookup ref. |
| `[:db/retract e a v]` | An entity ID or a lookup ref. | One value of the attribute's type. For a `:ref` attribute, also a lookup ref. |
| `[:db/retract e a]` | An entity ID or a lookup ref. | |
| `[:db/retractEntity e]` | An entity ID or a lookup ref. | |

These rules hold in every form.

* **`a` is a stored attribute of the schema.** A
  [derived attribute](derive.md#read-only) is computed by a view and
  is read-only, so an edit that names one throws.
* **No value is `nil`.**
* **`[:db/add e a v]` takes one value**, of a many-valued attribute
  too. `[:db/add 102 :skill [:sql :rust]]` offers a vector where one
  keyword belongs, and throws.
* **An empty collection in a map asserts nothing.** A map that holds
  nothing else gives a new entity no fact.
* **A retraction that finds nothing changes nothing.** That covers a
  fact the database does not hold and an ID with no facts. A
  `:db/retractEntity` of such an ID still retracts every reference
  that another entity holds to it. The attribute and the value of the
  edit are checked all the same.
* **An entity map as the value of a `:ref` attribute is refused.** The
  value does not fit the type.

The three calls below give a transaction that is no sequence, a vector
that matches no form, and an edit that is neither a map nor a vector.

```clojure
;; A map where a sequence of edits belongs.
(error-message #(d/db-with team {:db/id 102 :salary 99000}))
;; => "Expected a sequence of operations"

;; A :db/add with no value, which matches no form.
(error-message #(d/db-with team [[:db/add 102 :salary]]))
;; => "Invalid transaction operation"

;; The brackets of the transaction are missing.
(error-message #(d/db-with team [:db/retractEntity 102]))
;; => "Expected a vector operation or entity map"
```

In the last call the brackets of the transaction are missing, so its
first edit is the keyword `:db/retractEntity`. The messages call an
edit an operation.

## Where a temporary ID may stand { #temporary-id-rules }

A temporary ID is a negative safe integer, so none is below
−9,007,199,254,740,991. It may be the `:db/id` of an
entity map, the `e` of `[:db/add e a v]` and the value of a `:ref`
attribute in either of those. Three uses throw.

| Use | Message |
| --- | --- |
| A temporary ID that is the entity of no fact the transaction adds: one that stands only as a reference, or only as the `:db/id` of a map with no attributes. | `A new entity needs at least one fact` |
| A temporary ID as the `e` of `:db/retract` or `:db/retractEntity`, or as the value of `[:db/retract e a v]` under a `:ref` attribute. A new entity has nothing to retract. | `A temporary ID cannot be retracted` |
| A number where the entity goes that is neither an entity ID nor a negative safe integer: zero, a fraction, or a number above 4,294,967,295. A string and `nil` get the same message, since only a map may leave the ID out. | `Entity IDs must be positive uint32 integers` |

```clojure
;; A temporary ID as the entity of a retraction.
(error-message #(d/with team [[:db/retractEntity -1]]))
;; => "A temporary ID cannot be retracted"

;; A fraction where the entity goes.
(error-message #(d/with team [{:db/id -1.5 :name "Tia"}]))
;; => "Entity IDs must be positive uint32 integers"
```

## What a lookup ref does in each position { #lookup-ref-outcomes }

| Position | An entity holds the value | No entity holds the value |
| --- | --- | --- |
| The `:db/id` of a map, or the `e` of `:db/add` | The edit is about that entity. | Throws `A lookup ref names no entity`. |
| The `e` of `:db/retract` or `:db/retractEntity` | The edit retracts from that entity. | Changes nothing. The attribute and the value of the edit are still checked. |
| The value of a `:ref` attribute, in a map, in `:db/add` or in `:db/retract` | The reference names that entity. | Throws `A lookup ref names no entity`. |
| The argument of `d/entid` | Returns the ID. | Returns `nil`. |
| The ID given to [`d/pull`](pull.md#lookup-refs), or one of the IDs given to [`d/pull-many`](pull-many.md#pull-many) | Returns the map of that entity. | Returns `nil`. The Pull reference lists [what stands for an entity with no facts](pull-reference.md#entities-without-facts). |

In every position a lookup ref throws when it is not a vector of
exactly two elements, when its attribute is not in the schema or is
not `:unique?`, and when its value does not fit the type of its
attribute.

In an entity map, a many-valued `:ref` attribute takes a collection of
IDs, temporary IDs and lookup refs. A vector of two elements that
begins with a keyword is read there as one lookup ref, because no
collection of references begins with a keyword.

A unique attribute always has a
[reverse index](indexes.md#references-and-unique-attributes-are-always-indexed),
and a lookup ref is resolved by one lookup in it.

## Which entity a name comes to stand for { #upsert-resolution }

A temporary ID, or one map with no `:db/id`, is a **name**. A name
begins by standing for a new entity of its own. An upsert value that
another entity holds **resolves** the name to that entity, and the
facts already given under the name go with it. The other entity can be
a stored one or one that another name created earlier in the
transaction, because an entity created earlier in the transaction
counts as an entity.

An upsert value is resolved as a
[lookup ref](lookup-refs.md#lookup-ref-resolution) is, against the
transaction so far. Two maps of one transaction that carry the same
new value are therefore one new entity: the first map creates it and
the second finds it.

Once a name is resolved, an upsert value under it that any other
entity holds makes the transaction throw. So does a map whose upsert
values belong to two entities.

A name that created a new entity is not resolved by creating it. A
later upsert value can still resolve it to another entity, and the
names that were resolved to its entity go with it.

In the first transaction below, `-1` creates Rae, and her address
resolves `-2` to her. `-2` cannot then carry Bob's address. In the
second it is `-1` that carries Bob's address. `-1` created an entity
and was not resolved, so the address resolves it to Bob, entity 102,
and `-2` goes with it.

```clojure
;; -1 creates Rae, her address resolves -2 to her, and -2 then carries Bob's.
(error-message #(d/with directory [{:db/id -1 :email "rae@example.com" :name "Rae"}
                                   {:db/id -2 :email "rae@example.com" :dept :sales}
                                   [:db/add -2 :email "bob@example.com"]]))
;; => "Upsert values name two entities"

;; Here -1 carries Bob's address, so -1 and -2 both come to stand for Bob.
(:tempids (d/with directory [{:db/id -1 :email "rae@example.com" :name "Rae"}
                             {:db/id -2 :email "rae@example.com" :dept :sales}
                             [:db/add -1 :email "bob@example.com"]]))
;; => {-1 102 -2 102}
```

## The six keys of a report { #report-keys }

| Key | Holds | Exact rules |
| --- | --- | --- |
| `:db-before` | The parent database, as it was passed in. | |
| `:db-after` | The result of the transaction. | The same object as `:db-before` when the transaction has no net change. |
| `:changes` | For each attribute, a map from `[entity value]` to `1` or `-1`. | Only an attribute with a net change has an entry. A [derived attribute](derive.md#read-only) that changed is included, beside the stored facts that caused the change. |
| `:view-changes` | For each view whose result changed, a map from a row to `1` or `-1`. | The view reference gives [the rules of the two keys for views](view-reference.md#report). |
| `:work` | For each view that the transaction brought up to date, counts of the work done. | [The same section](view-reference.md#report) of the view reference. |
| `:tempids` | A map from temporary ID to entity ID. | The ID is the one allocated, or the ID of the existing entity that an [upsert value](#upsert-resolution) resolved the temporary ID to. A map without `:db/id` has no entry. |

The values under `:changes` and `:view-changes` are
[signed changes](differential.md#signed-changes).

## When the loader takes a batch, and when it hands the batch on { #loader }

`d/db-with` gives a transaction to the loader when three things hold:
the database has no facts, the transaction is a sequential collection,
and every edit is an entity map or `[:db/add e a v]`. `d/with` never
uses the loader. `d/restore` loads the facts of a snapshot through it.

The loader hands a batch on to the ordinary path when the result can
depend on the order of the edits. The result is then the one the
ordinary path gives, at the ordinary cost. Four things cause it.

* **A lookup ref**, which can name an entity that an earlier edit of
  the batch created.
* **A unique value given to two entities**, which an upsert can show
  to be one entity.
* **An upsert value that a later edit replaces.**
* **A batch that needs an ID above 4,294,967,295**, under a schema
  with an upsert attribute. The loader counts a new entity for each
  name, and an upsert can show two names to be one entity.

A view that is registered before the first facts are loaded
[follows the load, at a cost](view-reference.md#loading).

A lazy input can still occupy memory alongside the loader's staging
maps. Splitting a load into several transactions can lower the peak,
at the cost of extra work and intermediate databases, and only the
first of them uses the loader. The time a load takes has been
[measured](measurements.md#loading-facts).

## The five keys of a snapshot { #snapshot-keys }

| Key | Content |
| --- | --- |
| `:format` | The keyword `:evacol/v1`. |
| `:max-id` | The [allocation mark](new-entities.md#allocation-mark): the highest entity ID that the database or one of its ancestors has used. |
| `:schema` | The schema, without derived attributes. `:index? true` appears on every `:ref` and `:unique?` attribute. |
| `:facts` | A map whose keys are exactly the attributes in `:schema`. Under each is the vector of that attribute's `[entity value]` pairs, which is empty for an attribute with no facts. `d/snapshot` writes the pairs in entity ID order, and the pairs of one entity of a many-valued attribute in the order its values are stored, which depends on how they were written. `d/restore` reads the pairs in any order, and reads a pair that comes twice under a many-valued attribute as one fact. |
| `:definitions` | A vector with one entry for each view. The view reference says [what an entry holds, in what order the entries stand and what `d/restore` does with them](view-reference.md#snapshots). |

A snapshot leaves out view results, derived facts, reverse indexes,
blocks and compiled queries. `d/restore` computes each of them again,
and reads no cached result and no generated code.

`d/restore` runs the query of every entry of `:definitions` again,
so a snapshot should come from a trusted source and be of bounded
size. The view reference says
[why a small definition can cost much](view-reference.md#snapshots).

For example, the schema given to `d/empty-db` said nothing of an
index on `:manager`, and the snapshot of `team` shows one.

```clojure
(get-in (d/snapshot team) [:schema :manager]) ;; => {:type :ref :index? true}
```

`d/restore` requires all five keys. Where `:max-id` is below the
highest ID among the facts, the mark of the restored database is that
ID.

## Storage, views and derived attributes in a database value { #beyond-the-facts }

* **Shared storage.** The facts of an attribute are stored in blocks,
  and a new database shares with its parent every
  [block](block-updates.md#updating) that the transaction did not touch. A
  database kept for undo keeps alive the blocks, index entries and
  view results that later transactions replaced, so a long history has
  a cost, which has been [measured](measurements.md#memory-for-undo).
* **Encoding.** The `:type` of an attribute decides how a block
  [encodes the values](block-values.md#v-encoding).
* **Views.** A database value carries its
  [materialised views](views.md#database-value), and a view can
  [refuse a transaction](view-transactions.md#views-can-reject-a-transaction).
  The [view reference](view-reference.md) gives the rules.
* **Derived attributes.** The schema gains an attribute after the
  database is created in one way only, as a
  [derived attribute](derive.md#derive), whose facts a view computes.
  `:db/retractEntity` does not edit derived attributes. Their views
  compute them again from the facts that remain, and an entity for
  which a view still derives a fact is still
  [returned by `d/pull`](pull-reference.md#entities-without-facts).
* **An undeclared attribute** throws in a transaction, in a
  [pull](pull-reference.md#messages) and in a
  [query](query-patterns.md#patterns).
* **An absent value** is left out of the map that
  [a pull returns](pull-reference.md#pattern-elements), is asked for
  in a query with a [negation](query-absence.md#negation), and has
  [no row in the storage layout](storage.md#missing-and-repeated-values).

## A sorted map under `:any` is rejected wherever it stands { #sorted-maps }

Under an [`:any` attribute](values.md#schema), a sorted map is
rejected wherever it stands in a value: as the value itself, as a key
or a value of a map, or as an element of a vector, a list or a set. A
database compares the values it holds with `=`, and ClojureScript's
`=` throws when it looks a key of a plain map up in a sorted map that
cannot order the key against its own, as `(= {:y 1} (sorted-map 5 1))`
does. A sorted set is accepted as it is: `=` of a plain set and a
sorted set gives `false` where that of the two maps throws.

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
;; A database with one :any attribute, and a sorted map.
(def notes (d/empty-db {:note {:type :any}}))
(def by-key (sorted-map :b 2 :a 1))

;; The sorted map as the value itself.
(error-message #(d/db-with notes [[:db/add 1 :note by-key]]))
;; => "A sorted map cannot be stored, so make it a plain map with (into {} m)"

;; The same entries in a plain map.
(vec (d/datoms (d/db-with notes [[:db/add 1 :note (into {} by-key)]]) :note))
;; => [[1 {:a 1 :b 2}]]

;; The sorted map inside a vector. The error's data holds it under :sorted,
;; and the vector is stored once that map is made plain.
(def found
  (try (d/db-with notes [[:db/add 1 :note [:x by-key]]])
       (catch :default error (:sorted (ex-data error)))))

(identical? found by-key) ;; => true
(vec (d/datoms (d/db-with notes [[:db/add 1 :note [:x (into {} found)]]]) :note))
;; => [[1 [:x {:a 1 :b 2}]]]
```

## Each message, its cause and where it is explained { #messages }

A schema, a transaction or a snapshot that is refused throws an error.
`ex-message` gives the text in the first column, and `ex-data` gives a
map that identifies the fault: the attribute, the value, the ID, the
lookup ref or the edit. That map is empty for `Schema must be a map`
and `Expected a sequence of operations`, and for `A new entity needs
at least one fact` when the entity is that of a map with no `:db/id`
whose facts a later edit of the transaction retracts. A call that
throws returns no database.

### The schema { #messages-schema }

`d/empty-db` gives these, and so does `d/restore` for the `:schema` of
a snapshot.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Schema must be a map` | The schema is not a map. | [The schema](values.md#schema) |
| `Invalid or duplicate attribute` | An attribute is not a keyword, or is `:db/id`. | [The schema](values.md#schema) |
| `Invalid attribute specification` | A specification is not a map, its `:type` is missing or is not one of the eight, it has an option other than the five, or `:many?`, `:unique?`, `:upsert?` or `:index?` is not a boolean. | [The schema](values.md#schema) |
| `An upsert attribute must be unique` | `:upsert?` is set on an attribute that is not `:unique?`. | [Upsert](lookup-refs.md#upsert) |
| `Expected a positive block size` | `:block-size` is not a positive safe integer. | [The schema](values.md#schema) |

### The transaction and its edits { #messages-edits }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected a sequence of operations` | The transaction is not a sequential collection: it is a map, a set or a single value. | [Positions of an edit](#edit-positions) |
| `Expected a vector operation or entity map` | An edit is neither a map nor a vector. | [Positions of an edit](#edit-positions) |
| `Invalid transaction operation` | A vector edit matches none of the forms: its first element is not `:db/add`, `:db/retract` or `:db/retractEntity`, or it has the wrong number of elements for that keyword. | [The five forms](transactions.md#transactions) |
| `Unknown attribute` | An edit or a lookup ref names an attribute that is not in the schema. `d/datoms` gives the same message. | [The schema](values.md#schema) |
| `Derived attributes are read-only` | An edit names a derived attribute. | [Derived attributes](derive.md#read-only) |
| `Value does not match the attribute type` | A value does not fit the `:type` of its attribute. `nil` fits no type. Under a `:ref` attribute, the value is not an entity ID, a temporary ID or a lookup ref. The value of a lookup ref is checked in the same way. | [The eight types](values.md#schema) and [absent values](transactions.md#missing-values) |
| `A sorted map cannot be stored, so make it a plain map with (into {} m)` | A value under an `:any` attribute is a sorted map, or holds one at any depth, and the sorted map is the first thing in the value that is rejected. The value of a lookup ref is checked in the same way. | [A sorted map under `:any`](#sorted-maps) |
| `Many-valued map entries require a collection` | In an entity map, the value of a many-valued attribute is not a vector, a set or a list. A lazy sequence, such as the result of `map` or `for`, is none of the three. | [Assertion](transactions.md#assertion) |
| `Unique value already in use` | Two entities hold one value of a `:unique?` attribute when the transaction ends. A lookup ref or an upsert value that asks for a value while two entities hold it gets the same message. | [Uniqueness](transaction-report.md#uniqueness) and [how a lookup ref is resolved](lookup-refs.md#lookup-ref-resolution) |

### Entity IDs, new entities and temporary IDs { #messages-entities }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Entity IDs must be positive uint32 integers` | The entity of an edit is not an integer from 1 to 4,294,967,295, a temporary ID or a lookup ref. `d/entid` gives the same message for an argument that is neither an entity ID nor a vector, and `d/restore` for a fact whose entity is not an entity ID. | [Entity IDs](values.md#entity-ids) and [temporary IDs](#temporary-id-rules) |
| `A new entity needs at least one fact` | A map with no `:db/id` has no attributes or only empty collections, a temporary ID is the entity of no fact, or a later edit of the transaction took away every fact that an earlier one gave a new entity. | [New entities](new-entities.md#new-entities) and [temporary IDs](#temporary-id-rules) |
| `A temporary ID cannot be retracted` | A temporary ID is the `e` of `:db/retract` or `:db/retractEntity`, or the value of `[:db/retract e a v]` under a `:ref` attribute. | [Temporary IDs](#temporary-id-rules) |
| `No entity IDs are left` | A new entity would need an ID above 4,294,967,295. | [The allocation mark](new-entities.md#allocation-mark) |

### Lookup refs and upsert values { #messages-lookup }

A lookup ref given to `d/entid` gets the first two. So does one given
to `d/pull` or `d/pull-many`, and the Pull reference lists
[every message of a pull](pull-reference.md#messages).

| Message | Cause | Explained in |
| --- | --- | --- |
| `A lookup ref is a vector of an attribute and a value` | A lookup ref has more or fewer than two elements. | [Lookup refs](lookup-refs.md#lookup-refs) |
| `A lookup ref needs a unique attribute` | The attribute of a lookup ref is not `:unique?`. | [Lookup refs](lookup-refs.md#lookup-refs) |
| `A lookup ref names no entity` | No entity holds the value, and the lookup ref is the entity of an addition or the value of a `:ref` attribute. | [A lookup ref in each position](#lookup-ref-outcomes) |
| `Upsert values name two entities` | A name that is already resolved carries an upsert value that another entity holds, or the upsert values of one map belong to two entities. | [Which entity a name stands for](#upsert-resolution) |

### A database that has views { #messages-views }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Updating view :senior failed.` followed by the message of the cause | The view `:senior` could not be brought up to date with the facts of the transaction. | [A view can reject a transaction](view-transactions.md#views-can-reject-a-transaction) |
| `Derived attribute produced multiple values`, after `Updating view` and the name of the attribute | The transaction would give a single-valued derived attribute two values for one entity. | [The spec of a derived attribute](derive.md#spec) |

### Restoring a snapshot { #messages-restore }

`d/restore` also gives the [messages of a schema](#messages-schema)
for `:schema`, `Entity IDs must be positive uint32 integers` for the
entity of a fact, `Value does not match the attribute type` and
`A sorted map cannot be stored, so make it a plain map with (into {} m)`
for its value,
`Unique value already in use` for facts that give one value of a
`:unique?` attribute to two entities, and the messages of
`d/materialise`, `d/derive` and `d/closure` for a definition.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Invalid snapshot structure or format` | `:format` is not `:evacol/v1`, `:schema` or `:facts` is not a map, the keys of `:facts` are not exactly the attributes of `:schema`, `:definitions` is not a vector of vectors, or `:max-id` is missing or is not an integer from 0 to 4,294,967,295. | [The keys of a snapshot](#snapshot-keys) |
| `Invalid snapshot table` | The facts of an attribute are not a vector: a set of pairs is refused. Or an element of the vector is not a vector of two elements, or a single-valued attribute has two pairs for one entity, also where the two are the same pair. | [The keys of a snapshot](#snapshot-keys) |
| `Invalid snapshot definition` | An entry of `:definitions` is not `[:materialise name query inputs]`, `[:derive name spec query inputs]` or `[:closure name attribute]`. | [What a snapshot saves of a view](view-reference.md#snapshots) |
