# Database values: schema, transactions and saving

An EvaCol **database** is an immutable value. No function changes one
in place. A **transaction** takes a database and a batch of edits and
returns a new database, and the database it was given stays valid and
unchanged.

A **schema**, fixed when the database is created, declares which
attributes exist and what each may hold. Every fact enters or leaves
through a transaction, which is checked against the schema and takes
effect as a whole or not at all. `d/snapshot` turns a database into
plain data that a program can store, and `d/restore` turns that data
back into a database.

## A database is an immutable value { #database-values }

`d/empty-db` returns a database that has a schema and no facts.
`d/db-with` takes a database and a transaction and returns another
database. Every function that reads, such as
[`d/q`](query-patterns.md#running-a-query) and [`d/pull`](pull.md#pull), takes the
database to read as an argument. The library keeps no current database
of its own and has [no connection object](datascript.md#no-connection).
The program holds the values it wants, for example in a var, an atom
or re-frame2's app-db.

Three consequences follow.

* **The earlier database stays valid.** Code that holds it reads the
  same facts whatever transactions are applied afterwards.
* **Undo is keeping the earlier value.** There is nothing to roll
  back. The database from before the transaction is still there.
* **A database can branch.** Two transactions applied to the same
  parent database give two independent databases.

A new database is not a full copy. It shares with its parent every
[block](blocks.md#updating) that the transaction did not touch. A
database kept for undo keeps alive the blocks, index entries and view
results that later transactions replaced, so a long history has a
cost. That cost has been
[measured](measurements.md#memory-for-undo).

A database holds its current facts and no record of how it came to
hold them. Facts carry no
[transaction IDs](about-indexes.md#what-does-the-t-in-eavt-mean).
There is no log and no query “as of” an earlier time. The history of a
program's data is the set of database values the program chooses to
keep. What one transaction changed is available from the
[transaction report](#transaction-report).

For example, the database below holds the three employees of the
staff table. Two transactions are then applied to it separately. One
gives Bob a raise and the other moves him to Sales.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(def raised (d/db-with db [{:db/id 102 :salary 105000}]))
(def moved  (d/db-with db [{:db/id 102 :dept :sales}]))

(d/pull raised [:dept :salary] 102)
;; => {:db/id 102 :dept :engineering :salary 105000}
(d/pull moved [:dept :salary] 102)
;; => {:db/id 102 :dept :sales :salary 95000}
(d/pull db [:dept :salary] 102)
;; => {:db/id 102 :dept :engineering :salary 95000}
```

`d/pull` returns the requested attributes of one entity as a map,
with the ID under `:db/id`. The three calls read the same entity from
three databases. Neither branch contains the other's edit. `db` is as
it was, so holding `db` is the undo. A database value also carries its
[materialised views](views.md#materialise), so each branch has its own
results.

## The schema declares every attribute { #schema }

The **schema** is the map given to `d/empty-db`. Each key is an
attribute, and each value is a map that declares the attribute's
`:type` and its options. A transaction, a pull or a query that names
an attribute missing from the schema throws.

The schema is fixed when the database is created. No function adds an
attribute to it or removes one afterwards. The only kind of attribute
that can be added later is a
[derived attribute](derive.md#derive), whose facts are computed by
a view.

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
| `:any` | An immutable value: a keyword, string, boolean, symbol, UUID or finite number, or a map, vector, list or set built from such values. |

The type also decides how a block
[encodes the values](blocks.md#v-encoding). `:any` rejects mutable
JavaScript objects and ClojureScript records.

A specification may also set five options.

| Option | Default | Meaning |
| --- | --- | --- |
| `:many?` | `false` | With `true`, the attribute is [many-valued](eav.md#many-values): an entity may hold several values of it. [Replace or accumulate](#replace-or-accumulate) gives the rule. |
| `:unique?` | `false` | With `true`, a value may belong to at most one entity. [Uniqueness](#uniqueness) gives the rule. |
| `:upsert?` | `false` | With `true`, on an attribute that is also `:unique?`, an entity map or a temporary ID that carries a value [names the entity that holds it](#upsert). |
| `:index?` | `false` | With `true`, the database keeps a [reverse index](indexes.md#declaring) from each value to the entities that have it. A `:ref` attribute and a `:unique?` attribute always have one. |
| `:block-size` | `512` | The target number of rows in each [block](blocks.md#block-size) of the attribute's EV table. A positive integer. |

`d/empty-db` throws when the schema is not a map, when an attribute is
not a keyword or is `:db/id`, when `:type` is missing or is not one of
the eight, when a specification has an option other than these five,
when `:many?`, `:unique?`, `:upsert?` or `:index?` is not a boolean,
when `:upsert?` is set on an attribute that is not `:unique?`, or when
`:block-size` is not a positive integer.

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
database then [allocates](#new-entities) its ID. Or it names an
existing entity by a value that only that entity holds, with a
[lookup ref](#lookup-refs) or an [upsert value](#upsert).

An entity is not declared or created. It exists while at least one
fact has its ID in the entity position, and it stops existing when the
last such fact is removed. `d/pull` returns `nil` for an ID with no
such fact.

A `:ref` value is an entity ID with the same range. EvaCol does not
require the entity it names to have any facts.

For example, the first call below uses an ID outside the range, and
the transaction after it makes entity `999` Nora's manager.

```clojure
(error-message #(d/db-with staff [{:db/id 0 :name "Zed"}]))
;; => "Entity IDs must be positive uint32 integers"

(def dangling (d/db-with staff [[:db/add 103 :manager 999]]))

(d/pull dangling [:name :manager] 103)
;; => {:db/id 103 :name "Nora" :manager 999}
(d/pull dangling '[*] 999) ;; => nil
```

The reference is stored although entity `999` has no facts of its own,
and pulling `999` returns `nil`. The quoted `'[*]` asks for every
attribute the entity has.

## A transaction is an ordered batch of edits { #transactions }

A **transaction** is one call to `d/db-with` or `d/with`. Its second
argument is a sequential collection of **edits**: a vector, a list or
a lazy sequence. Both functions apply the edits in the same way.
`d/db-with` returns the new database. `d/with` returns a report that
contains it.

An edit has one of five forms.

| Edit | Effect |
| --- | --- |
| `{:db/id e :a v …}` | Asserts one fact about entity `e` for each attribute in the map. Without `:db/id`, the entity is a [new one](#new-entities). |
| `[:db/add e a v]` | Asserts the fact `[e a v]`. |
| `[:db/retract e a v]` | Removes the fact `[e a v]`. |
| `[:db/retract e a]` | Removes every value that entity `e` has for attribute `a`. |
| `[:db/retractEntity e]` | Removes every fact about entity `e` and every reference to it. |

In every form `e` is an entity ID or a [lookup ref](#lookup-refs), `a`
must be an attribute in the schema and `v` must fit the attribute's
type. In the two forms that assert, `e` may instead be a
[temporary ID](#temporary-ids). A derived attribute
is read-only, and an edit that names one throws. An edit in any other
form throws.

### Entity maps and `:db/add` assert facts { #assertion }

`[:db/add e a v]` asserts one fact: entity `e` has value `v` for
attribute `a`. An **entity map** asserts several facts about one
entity. Its `:db/id` entry gives the entity, and every other entry is
an attribute with its value. For a many-valued attribute the value in
the map must be a vector, a set or a list, and each element becomes a
fact of its own.

An entity map merges. It asserts the facts it lists and leaves the
entity's other attributes as they were. The entity need not have any
facts beforehand.

For example, the transaction below adds email addresses, skills and
managers to the three employees, using both forms.

```clojure
(def team
  (d/db-with staff
    [{:db/id 101 :email "maya@example.com" :skill [:sql]}
     {:db/id 102 :email "bob@example.com" :skill [:sql :python] :manager 101}
     [:db/add 103 :email "nora@example.com"]
     [:db/add 103 :manager 102]
     [:db/add 103 :active false]]))

(d/pull team [:name :email :skill :manager] 102)
;; => {:db/id 102 :name "Bob" :email "bob@example.com" :skill #{:sql :python} :manager 101}
(d/pull team [:name :email :manager :active] 103)
;; => {:db/id 103 :name "Nora" :email "nora@example.com" :manager 102 :active false}
```

Bob's map did not mention `:name`, and he still has it. His two skills
are two facts, which `d/pull` returns as a set. A many-valued attribute
given a bare value in a map throws.

```clojure
(error-message #(d/db-with team [{:db/id 103 :skill :sql}]))
;; => "Many-valued map entries require a collection"
```

### A single value is replaced and many values accumulate { #replace-or-accumulate }

What an assertion does to the values already present depends on the
attribute's `:many?` option.

* **Single-valued**, the default. An entity has at most one value.
  Asserting a value replaces the one the entity had.
* **Many-valued**, with `:many? true`. An entity has a set of values.
  Asserting a value adds it to the set. The set holds each distinct
  value once, and its values have no order.

Asserting a fact that the database already holds changes nothing, for
either kind.

For example, the map below asserts a salary and a skill for Bob, who
already has one salary and two skills.

```clojure
(def promoted (d/db-with team [{:db/id 102 :salary 99000 :skill [:rust]}]))

(d/pull promoted [:salary :skill] 102)
;; => {:db/id 102 :salary 99000 :skill #{:sql :python :rust}}
```

The new salary took the place of the old one, and the new skill joined
the other two. Replacing the whole set of a many-valued attribute
takes a [retraction](#retraction) first.

### Retraction removes a value, an attribute or an entity { #retraction }

A retraction removes facts. It is how an entity comes to have no value
for an attribute, because [`nil` is not a value](#missing-values) and
cannot be asserted in its place. The three forms differ in how much
they remove.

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
(def fewer (d/db-with team [[:db/retract 102 :skill :python]]))
(d/pull fewer [:skill] 102) ;; => {:db/id 102 :skill #{:sql}}

(def cleared (d/db-with team [[:db/retract 102 :skill]]))
(d/pull cleared [:name :skill] 102) ;; => {:db/id 102 :name "Bob"}

(def replaced
  (d/db-with team [[:db/retract 102 :skill]
                   {:db/id 102 :skill [:rust]}]))
(d/pull replaced [:skill] 102) ;; => {:db/id 102 :skill #{:rust}}
```

`[:db/retractEntity 102]` removes Bob. In `team` he has seven facts of
his own, and Nora's `:manager` fact refers to him.

```clojure
(def departed (d/db-with team [[:db/retractEntity 102]]))

(d/pull departed '[*] 102) ;; => nil
(d/pull departed [:name :manager] 103) ;; => {:db/id 103 :name "Nora"}
(d/pull team [:name :manager] 103)
;; => {:db/id 103 :name "Nora" :manager 102}
```

Entity `102` no longer exists in `departed`. Nora has lost the one
fact that referred to him and kept the rest.

`:db/retractEntity` does not edit derived attributes. Their views
recompute them from the facts that remain, and an entity for which a
view still derives a fact is still returned by `d/pull`.

### A map without `:db/id` creates a new entity { #new-entities }

An entity map that has no `:db/id` entry describes an entity that does
not exist yet. The database **allocates** its ID: it chooses the ID
and asserts the map's facts about it. A `:db/id` of `nil` counts as
absent.

Each database value carries an **allocation mark**, the highest entity
ID that it or any database it descends from has used. A new entity
gets the mark plus one, and the mark of the new database rises to
match. An empty database has a mark of zero, so its first new entity
is `1`.

Four rules govern the mark.

* **An explicit ID raises it.** A fact added with an ID above the
  mark, as its entity or as the value of a `:ref` attribute, moves the
  mark to that ID. A new entity is therefore never given an ID that a
  reference already names.
* **It never falls.** Retracting an entity does not free its ID, so an
  ID that has left the database is not given to another entity later.
* **It belongs to the database value.** Two transactions applied to
  the same parent each start from the parent's mark, so two
  [branches](#database-values) can give the same ID to different
  entities.
* **A failed transaction allocates nothing.** It returns no database,
  and the parent's mark is as it was.

Within one transaction, new entities take their IDs in the order in
which their maps appear. Every one of those IDs is above every
explicit ID that the transaction names, in an addition or in a
retraction, wherever in the transaction that ID appears. An explicit
ID therefore never refers to an entity that the same transaction
creates. Two maps without `:db/id` are two entities, even when the
maps are equal.

A new entity must be given at least one fact, because an entity
[exists only through its facts](#entity-ids). A map with no
attributes, or with nothing but empty collections, throws. So does a
transaction that needs an ID above 4,294,967,295.

For example, the transaction below adds two employees to `team`
without choosing their IDs.

```clojure
(def hired
  (d/db-with team [{:name "Omar" :dept :sales}
                   {:name "Pia" :dept :engineering :manager 101}]))

(d/pull hired [:name :dept] 104) ;; => {:db/id 104 :name "Omar" :dept :sales}
(d/pull hired [:name :manager] 105) ;; => {:db/id 105 :name "Pia" :manager 101}
```

The highest ID in `team` is `103`, so Omar is `104` and Pia is `105`.
The next two transactions retract Pia and then add another employee.

```clojure
(def refilled
  (-> hired
      (d/db-with [[:db/retractEntity 105]])
      (d/db-with [{:name "Quinn"}])))

(d/pull refilled [:name] 105) ;; => nil
(d/pull refilled [:name] 106) ;; => {:db/id 106 :name "Quinn"}

(error-message #(d/db-with team [{}]))
;; => "A new entity needs at least one fact"
```

Quinn is `106`, and `105` stays unused. The last call is a map that
asserts nothing.

The ID of a new entity can be read from the
[transaction report](#transaction-report), whose `:changes` hold each
new fact with its entity. A temporary ID reports it directly.

### A negative ID is a temporary ID { #temporary-ids }

A map without `:db/id` cannot be mentioned anywhere else in its
transaction, because it has no ID to be mentioned by. A **temporary
ID** gives a new entity a name that lasts for one transaction. It is a
negative integer, written where the entity ID goes: as the `:db/id` of
an entity map or as the `e` of `[:db/add e a v]`. Real IDs are
positive, so the sign tells the two apart.

Every use of one temporary ID within a transaction names the same new
entity. The database allocates one real ID for it, by the rules for
[a map without `:db/id`](#new-entities), and stores that ID wherever
the temporary ID stood. The number carries no meaning beyond the
transaction: `-1` in the next transaction is another entity.

A temporary ID may also be the value of a `:ref` attribute, single or
many-valued, in a map or in `:db/add`. One transaction can therefore
create several entities that refer to each other. A reference may come
before the edit that describes its entity. Under an attribute of any
other type, a negative number is an ordinary value.

The value of a `:ref` attribute is an ID, real or temporary, or a
[lookup ref](#lookup-refs). An entity map nested inside another map as
that value is an error, so each new entity is written as an edit of
its own.

New entities take their IDs in the order in which the transaction
first mentions them, as an entity or as a reference. A map without
`:db/id` takes its turn in the same order.

`d/with` returns the allocation in its
[report](#transaction-report). `:tempids` maps each temporary ID to
the real ID it received. A map without `:db/id` has no entry there,
because it has no temporary ID to be listed under. An entity whose ID
the program needs afterwards should be given a temporary ID.

Three uses throw.

* **A temporary ID with no fact.** Each temporary ID must be the
  entity of at least one fact that the transaction adds. One that
  appears only as a reference, or only as the `:db/id` of a map with
  no attributes, throws.
* **A temporary ID in a retraction.** A new entity has nothing to
  retract. `:db/retract` and `:db/retractEntity` reject a temporary
  ID as the entity and as the value.
* **A value that is neither kind of ID.** Zero, a fraction, a string
  and a number outside the range are errors as before. Only a map may
  leave the ID out, and `[:db/add nil a v]` throws.

For example, the transaction below creates two employees. Rae reports
to Sam, who is also made Nora's manager.

```clojure
(def hiring
  (d/with team [{:db/id -1 :name "Rae" :dept :sales :manager -2}
                {:db/id -2 :name "Sam" :dept :sales}
                [:db/add 103 :manager -2]
                [:db/add -1 :skill :sql]]))

(:tempids hiring) ;; => {-1 104 -2 105}
(d/pull (:db-after hiring) [:name :manager :skill] 104)
;; => {:db/id 104 :name "Rae" :manager 105 :skill #{:sql}}
(d/pull (:db-after hiring) [:manager] 103) ;; => {:db/id 103 :manager 105}
```

Rae's map mentions `-1` and then `-2`, so Rae is `104` and Sam is
`105`. The reference to Sam was written before Sam's own map. The last
edit adds a skill to Rae by the same temporary ID.

Each of the next three transactions breaks one of the rules.

```clojure
(error-message #(d/with team [[:db/add 103 :manager -1]]))
;; => "A new entity needs at least one fact"

(error-message #(d/with team [[:db/retractEntity -1]]))
;; => "A temporary ID cannot be retracted"

(error-message #(d/with team [{:db/id -1.5 :name "Tia"}]))
;; => "Entity IDs must be positive uint32 integers"
```

In the first, `-1` is a manager with no facts of its own. The second
retracts an entity that does not exist yet. In the third, `-1.5` is
not an integer.

### A lookup ref names an entity by a unique value { #lookup-refs }

An entity ID is the database's own name for an entity. A program often
knows the entity by something else: an email address, a product code,
or the key that a server uses for it. A **lookup ref** names an entity
by such a value. It is a vector of an attribute and a value, such as
`[:email "bob@example.com"]`, and it stands for the entity that has
that value for that attribute.

The attribute must be `:unique?`, so that the value belongs to at most
one entity. A unique attribute always has a
[reverse index](indexes.md#references-and-unique-attributes-are-always-indexed),
which finds that entity in one lookup.

A transaction accepts a lookup ref wherever it accepts the ID of an
existing entity.

* **As the entity of an edit.** It can be the `:db/id` of an entity
  map and the `e` of `:db/add`, `:db/retract` and `:db/retractEntity`.
* **As the value of a `:ref` attribute.** It can be the value in a
  map, in `:db/add` and in `:db/retract`. In a map, a many-valued
  `:ref` attribute takes a collection of IDs and lookup refs. A vector
  of two elements that begins with a keyword is read there as one
  lookup ref, because no collection of references begins with a
  keyword.

Outside a transaction, `d/pull` and `d/pull-many`
[take a lookup ref in place of an ID](pull.md#lookup-refs), and
`(d/entid db ref)` returns the ID that a lookup ref names, or `nil`.

A lookup ref is resolved when its edit is applied, against the
transaction so far. It finds an entity that an earlier edit of the
same transaction created or gave the value to. It does not find an
entity from which an earlier edit took the value away.

[Uniqueness is checked on the final table](#uniqueness), so two
entities can hold one value for part of a transaction. The value
names neither of them while they do, and a lookup ref that asks for it
then throws.

When no entity holds the value, the outcome depends on where the
lookup ref stands.

* **The entity of an addition.** The edit has no entity to add to, and
  it throws.
* **The entity of a retraction.** The edit changes nothing, as the
  retraction of an ID with no facts changes nothing. Its attribute and
  its value are still checked, as they are for such an ID.
* **The value of a `:ref` attribute.** The edit throws, in an addition
  and in a retraction.

A lookup ref throws wherever it stands when its attribute is not
`:unique?`, when it is not a vector of exactly two elements, or when
its value does not fit the type of its attribute.

For example, the transaction below names all three employees by email.
It gives Bob a salary, makes Maya the manager of Nora and takes one of
Bob's skills away.

```clojure
(def renamed
  (d/db-with team [{:db/id [:email "bob@example.com"] :salary 99000}
                   [:db/add [:email "nora@example.com"] :manager [:email "maya@example.com"]]
                   [:db/retract [:email "bob@example.com"] :skill :python]]))

(d/pull renamed [:salary :skill] 102) ;; => {:db/id 102 :salary 99000 :skill #{:sql}}
(d/pull renamed [:manager] 103) ;; => {:db/id 103 :manager 101}

(d/entid team [:email "bob@example.com"]) ;; => 102
(d/entid team [:email "zed@example.com"]) ;; => nil
```

Nobody in `team` has the address `zed@example.com`. The first call
below adds a fact to that missing entity and the second retracts it.
The third uses `:name`, which is not unique. In the fourth, Nora is
given Bob's address before the lookup ref asks whose it is.

```clojure
(error-message #(d/db-with team [[:db/add [:email "zed@example.com"] :salary 1]]))
;; => "A lookup ref names no entity"

(identical? team (d/db-with team [[:db/retractEntity [:email "zed@example.com"]]]))
;; => true

(error-message #(d/db-with team [[:db/add [:name "Bob"] :salary 1]]))
;; => "A lookup ref needs a unique attribute"

(error-message #(d/db-with team [[:db/add 103 :email "bob@example.com"]
                                 [:db/add [:email "bob@example.com"] :salary 1]
                                 [:db/add 102 :email "rob@example.com"]]))
;; => "Unique value already in use"
```

Without its second edit the last transaction succeeds, because Bob has
another address by the time uniqueness is checked.

### An upsert attribute lets a map name an existing entity { #upsert }

A program that receives records from elsewhere usually cannot say
whether each record is new. A row from a server carries the server's
key and no EvaCol ID. To store the row, the program would have to ask
whether an entity already has that key, and then write either an
update or a new entity. An **upsert** is both in one edit: it updates
the entity if there is one and inserts it if there is not.

An **upsert attribute** is one declared with `:unique? true` and
`:upsert? true`. An entity map with no `:db/id`, or with a
[temporary ID](#temporary-ids), ordinarily describes a new entity.
When the map carries a value of an upsert attribute and an entity
already holds that value, the map is about that entity instead. Its
facts are asserted about the entity by the
[usual rules](#replace-or-accumulate), and no ID is allocated. When no
entity holds the value, the map creates one as before, and the new
entity holds the value from then on.

The same holds for `[:db/add e a v]` whose `e` is a temporary ID.
Every use of one temporary ID in a transaction names one entity, so a
temporary ID that one edit finds to be an existing entity names that
entity in every other edit: in the edits that come before it and in
every reference to it. The transaction has the result it would have
with the ID of that entity written wherever the temporary ID stands.
The `:tempids` of the
[report](#transaction-report) map the temporary ID to the ID of that
entity. This is how a program learns which entity a record turned out
to be.

An upsert value is resolved as a [lookup ref](#lookup-refs) is,
against the transaction so far. Two maps of one transaction that carry
the same new value are therefore one new entity: the first map creates
it and the second finds it.

Three rules limit what an upsert does.

* **It applies only to an entity named without an ID.** An edit with
  an explicit ID or with a lookup ref already says which entity it is
  about. That holds also when the lookup ref finds an entity that the
  transaction created. Giving the entity a value that another entity
  holds is a [uniqueness](#uniqueness) conflict.
* **It needs `:upsert? true`.** A value of a plain `:unique?`
  attribute never redirects an edit. It is a conflict when another
  entity holds it.
* **A name is resolved once.** A temporary ID, or one map with no
  `:db/id`, is a name. A name begins by standing for a new entity of
  its own. An upsert value that another entity holds resolves the name
  to that entity, and the facts already given under the name go with
  it. The other entity can be a stored one or one that another name
  created earlier in the transaction, because an entity created
  earlier in the transaction counts as an entity. Once a name is
  resolved, an upsert value under it that any other entity holds makes
  the transaction throw. So does a map whose upsert values belong to
  two entities.

A name that created a new entity is not resolved by creating it. A
later upsert value can still resolve it to another entity, and the
names that were resolved to its entity go with it.

For example, `directory` below has the schema of the earlier examples
with `:email` made an upsert attribute. The transaction that follows
holds three records keyed by email. Bob and Maya exist, and Rae does
not.

```clojure
(def directory
  (d/db-with (d/empty-db (assoc-in schema [:email :upsert?] true))
             [{:db/id 101 :name "Maya" :email "maya@example.com" :dept :engineering}
              {:db/id 102 :name "Bob" :email "bob@example.com" :dept :engineering}]))

(def synced
  (d/with directory [{:email "bob@example.com" :dept :sales :skill [:sql]}
                     {:db/id -1 :email "rae@example.com" :name "Rae" :manager -2}
                     {:db/id -2 :email "maya@example.com" :active true}]))

(:tempids synced) ;; => {-1 103 -2 101}
(d/pull (:db-after synced) [:name :dept :skill] 102)
;; => {:db/id 102 :name "Bob" :dept :sales :skill #{:sql}}
(d/pull (:db-after synced) [:name :manager] 103)
;; => {:db/id 103 :name "Rae" :manager 101}
```

The first map has no ID and Bob's address, so it changed Bob's
department and added a skill. Rae's address was new, and she became
entity `103`. Her map refers to `-2` before the third map shows that
`-2` is Maya, and her manager is `101`.

Each of the next four transactions is a conflict. The first gives
Bob, named by his ID, the address that Maya holds. In the second, one
temporary ID carries the addresses of two people. In the third, `-1`
creates Rae and her address resolves `-2` to her, so `-2` cannot
then carry Bob's address. The fourth is applied to `team`, whose
`:email` is unique and does not upsert.

```clojure
(error-message #(d/with directory [{:db/id 102 :email "maya@example.com"}]))
;; => "Unique value already in use"

(error-message #(d/with directory [{:db/id -1 :email "bob@example.com"}
                                   {:db/id -1 :email "maya@example.com"}]))
;; => "Upsert values name two entities"

(error-message #(d/with directory [{:db/id -1 :email "rae@example.com" :name "Rae"}
                                   {:db/id -2 :email "rae@example.com" :dept :sales}
                                   [:db/add -2 :email "bob@example.com"]]))
;; => "Upsert values name two entities"

(error-message #(d/db-with team [{:email "bob@example.com" :dept :sales}]))
;; => "Unique value already in use"
```

## Absent is not nil, zero or false { #missing-values }

For each entity and attribute the database either holds a fact or
holds nothing. Absence is not stored. There is no placeholder and no
null, and asserting `nil` throws for every type. Zero, `false` and the
empty string are ordinary values, and each is a stored fact like any
other.

Reads keep the two cases apart. A [pattern](eav.md#patterns) matches
stored facts only, so an entity without the fact produces no row.
`d/pull` leaves an absent attribute out of its map.
[EV per A](storage.md#missing-and-repeated-values) shows the same rule
in the storage layout.

For example, in `team` only Nora has an `:active` fact, and its value
is `false`. The transaction below marks Maya as active and sets Bob's
salary to zero.

```clojure
(def flagged (d/db-with team [{:db/id 101 :active true}
                              {:db/id 102 :salary 0}]))

(d/q '[:find ?e ?active :where [?e :active ?active]] flagged)
;; => #{[101 true] [103 false]}
(d/pull flagged [:name :salary :active] 102)
;; => {:db/id 102 :name "Bob" :salary 0}

(error-message #(d/db-with team [[:db/add 102 :active nil]]))
;; => "Value does not match the attribute type"
```

The query returns a row for Nora's `false` and none for Bob, who has
no `:active` fact. His pull has no `:active` key, and it does have his
salary of zero.

## Edits apply in order and take effect together { #order-and-atomicity }

The edits of a transaction are applied in the order written, and each
one sees the effect of those before it. The transaction then compares
the outcome with the parent database and keeps the net change. The new
database is the parent with that change applied.

Three rules follow.

* **Order matters** when two edits touch the same entity and
  attribute. The later edit acts on what the earlier one left.
* **Only the net change counts.** An edit that a later edit undoes
  leaves no change. A transaction with no net change returns the
  database it was given, the same object.
* **A transaction is atomic.** If any edit is invalid, the call throws
  and returns no database. The same holds when the uniqueness check
  fails or
  [a view rejects the result](views.md#views-can-reject-a-transaction). No
  database ever holds part of a transaction.

The `replaced` transaction above retracts Bob's skills and then asserts
one. With the two edits in the opposite order, the retraction also
removes the skill asserted before it.

```clojure
(def reversed
  (d/db-with team [{:db/id 102 :skill [:rust]}
                   [:db/retract 102 :skill]]))

(d/pull reversed [:skill] 102) ;; => {:db/id 102}
```

`:db/retractEntity` follows the same rule. It removes the facts and
references asserted by earlier edits of its transaction, and a later
edit can give the entity facts again. In the transaction below the
first edit makes Bob Maya's manager, the second removes Bob and the
third asserts a name for ID `102`.

```clojure
(def rehired
  (d/db-with team [[:db/add 101 :manager 102]
                   [:db/retractEntity 102]
                   [:db/add 102 :name "Robert"]]))

(d/pull rehired '[*] 102)             ;; => {:db/id 102 :name "Robert"}
(d/pull rehired [:name :manager] 101) ;; => {:db/id 101 :name "Maya"}
```

Entity `102` has only the fact asserted after the retraction, and Maya
has no manager.

The transaction below changes Bob's salary and changes it back. Its
net change is empty, so the result is `team` itself.

```clojure
(identical? team (d/db-with team [{:db/id 102 :salary 1}
                                  {:db/id 102 :salary 95000}]))
;; => true
```

## Uniqueness is checked on the final table { #uniqueness }

`:unique? true` declares that each value of an attribute belongs to at
most one entity. The check runs after every edit of the transaction
has been applied, against the attribute's final EV table. If two
entities would then hold the same value, the transaction throws and
returns no database.

Because the check looks only at the final table, a transaction can
pass through a state that breaks the rule. Two entities can swap their
values in one transaction.

A unique attribute does not redirect an edit. Asserting a unique value
that another entity holds is a conflict. The one exception is an
[upsert attribute](#upsert), under which an edit that names its entity
without an ID is about the entity that holds the value.

For example, the first transaction below gives Nora the address that
Bob holds, and the second swaps the two addresses.

```clojure
(error-message #(d/db-with team [{:db/id 103 :email "bob@example.com"}]))
;; => "Unique value already in use"

(def swapped
  (d/db-with team [{:db/id 102 :email "nora@example.com"}
                   {:db/id 103 :email "bob@example.com"}]))

(d/pull swapped [:email] 102) ;; => {:db/id 102 :email "nora@example.com"}
(d/pull swapped [:email] 103) ;; => {:db/id 103 :email "bob@example.com"}
```

After the first edit of the swap, both employees have Nora's address.
The second edit resolves the clash before the check runs.

## `d/with` returns a report of what a transaction changed { #transaction-report }

`d/with` applies a transaction as `d/db-with` does and returns a
**report**, a map with six keys. `d/db-with` returns the database that
the report holds under `:db-after`.

| Key | Content |
| --- | --- |
| `:db-before` | The database given to `d/with`. |
| `:db-after` | The new database. When the transaction has no net change, it is the same object as `:db-before`. |
| `:changes` | A map from attribute to the net changes in its facts. Each change maps an `[entity value]` pair to `1` for a fact added or `-1` for a fact removed. Derived attributes that changed are included. |
| `:view-changes` | A map from view name to the net changes in its result. Each change maps a row to `1` when it entered the result or `-1` when it left. |
| `:work` | A map from view name to counts of the work done to bring that view up to date. |
| `:tempids` | A map from each [temporary ID](#temporary-ids) in the transaction to the real ID it received, or to the ID of the existing entity that an [upsert value](#upsert) showed it to be. It is empty when the transaction has none. |

The values in `:changes` and `:view-changes` are
[signed changes](differential.md#signed-changes). An attribute or a
view with no net change has no entry, and a single value that was
replaced appears as one removal and one addition.

`:work` has an entry for each view that reads an attribute or a view
that changed. For a view defined by a query the entry holds
`:stage-deltas`, one count for each step of the query, and
`:output-count`, the number of rows that entered or left the result.
One replaced row counts twice. A view with a
[pulled column](differential.md#pulled-columns) adds
`:entities-pulled`, the number of entities whose map it pulled.
[How a view is maintained](differential.md#stage-deltas) explains how
to read the counts. For a
[transitive closure](recursion.md#how-closure-is-maintained) the entry
holds `:roots-visited` and `:roots-recomputed`. All of these are
counts, not times.

A report refers to both databases, so keeping a report keeps both
alive.

For example, [`d/materialise`](views.md#materialise) below registers
the view `:engineers`, a query whose result the database keeps
current. The transaction that follows moves Nora to Engineering and
exchanges one of Bob's skills for another.

```clojure
(def watched
  (d/materialise team :engineers
    '[:find ?e ?name
      :where [?e :dept :engineering]
             [?e :name ?name]]))

(def report
  (d/with watched [{:db/id 103 :dept :engineering}
                   [:db/retract 102 :skill :python]
                   [:db/add 102 :skill :rust]]))

(:changes report)
;; => {:dept {[103 :sales] -1 [103 :engineering] 1} :skill {[102 :python] -1 [102 :rust] 1}}
(:view-changes report) ;; => {:engineers {[103 "Nora"] 1}}
(:work report) ;; => {:engineers {:stage-deltas [1 1] :output-count 1}}
```

Nora's department was replaced, so `:dept` has a removal and an
addition. Bob's `:sql` skill did not change and has no entry. The view
gained one row.

## Loading an initial batch { #load-an-initial-batch }

`d/db-with` loads the first facts of a database column by column. It
takes this path when the database has no facts and the transaction is
a sequential collection that holds only entity maps and
`[:db/add e a v]` edits. The loader checks and gathers the values of
each attribute, then packs each EV table once. There is no parent data
to compare the edits with. The result holds the same facts, and gives
the same view results, as the ordinary path.

The rules of a transaction still hold.

* Every value is checked against the schema.
* On a single-valued attribute a later assertion replaces an earlier
  one. A many-valued attribute accumulates distinct values.
* Uniqueness is checked on the final table.
* A map without `:db/id` and a [temporary ID](#temporary-ids) each
  name a [new entity](#new-entities).
* The input need not be in entity ID order.

A vector, a list and the lazy result of `map` or `for` all qualify. A
database that already has facts, or a transaction that contains a
retraction, takes the ordinary path. So does every call to `d/with`.

The loader gathers each attribute without regard to the order of the
edits, so it gives up a batch whose result can depend on that order.
The ordinary path then reads the batch and gives the result that the
rules of a transaction require. Three things make the loader give up:
a [lookup ref](#lookup-refs), which can name an entity that an earlier
edit of the batch created, a unique value given to two entities, which
an [upsert](#upsert) can show to be one, and an upsert value that a
later edit replaces.

Views and live queries that exist before the load still cost work. A
view registered on the empty database receives the changes for the
attributes it reads, and a [live query](re-frame2.md#live-query)
already open on it needs the complete set of changes. Loading the data
before registering views avoids building those changes.

A lazy input can still occupy memory alongside the loader's staging
maps. Splitting a load into several transactions can lower the peak,
at the cost of extra work and intermediate databases, and only the
first of them uses the loader. The time a load takes has been
[measured](measurements.md#loading-facts).

For example, the transaction below is a lazy sequence of entity maps
followed by two `:db/add` edits, with Nora's row first.

```clojure
(def rows
  [[103 "Nora" :sales       105000]
   [101 "Maya" :engineering 120000]
   [102 "Bob"  :engineering 95000]])

(def loaded
  (d/db-with (d/empty-db schema)
    (concat
      (for [[id name dept salary] rows]
        {:db/id id :name name :dept dept :salary salary})
      [[:db/add 102 :manager 101]
       [:db/add 103 :manager 102]])))

(vec (d/datoms loaded :salary))
;; => [[101 120000] [102 95000] [103 105000]]
(d/pull loaded [:name :salary :manager] 103)
;; => {:db/id 103 :name "Nora" :salary 105000 :manager 102}
```

[`d/datoms`](storage.md#datoms) lists the `[entity value]` pairs of
one attribute. The salary table is in entity ID order although the
input was not.

## `d/snapshot` returns plain data and `d/restore` rebuilds the database { #save-and-restore }

`d/snapshot` returns the contents of a database as plain ClojureScript
data, called a **snapshot**, and `d/restore` builds a database from
one. A snapshot can be printed, stored, sent to another process and
compared. A database value cannot. It is opaque. It refers to typed
arrays and compiled query functions, and a printed copy or a JSON copy
of it cannot bring those back.

A snapshot is a map with five keys.

| Key | Content |
| --- | --- |
| `:format` | The keyword `:evacol/v1`. |
| `:max-id` | The [allocation mark](#new-entities): the highest entity ID that the database or one of its ancestors has used. |
| `:schema` | The schema, without derived attributes. `:index? true` appears on every `:ref` and `:unique?` attribute. |
| `:facts` | A map from each attribute in `:schema` to the set of its `[entity value]` pairs. An attribute with no facts has an empty set. |
| `:definitions` | A vector with one entry for each view, in the order the views were registered. An entry is `[:materialise name query inputs]`, `[:derive name spec query inputs]` or `[:closure name attribute]`. |

The snapshot holds the facts that transactions supplied, the
definitions of the views and the allocation mark. It leaves out
everything that can be computed from them: view results, derived
facts, reverse indexes, blocks and compiled queries. The mark cannot
be computed from the facts, because the entity with the highest ID
may have been retracted.

The smallest example is a database with one attribute, one fact and
no views.

```clojure
(d/snapshot (d/db-with (d/empty-db {:salary {:type :int}})
                       [{:db/id 102 :salary 95000}]))
;; => {:format :evacol/v1 :max-id 102 :schema {:salary {:type :int}} :facts {:salary #{[102 95000]}} :definitions []}
```

The next snapshot is of the database from the transaction report,
which has the `:engineers` view.

```clojure
(def snap (d/snapshot (:db-after report)))

(get-in snap [:schema :manager]) ;; => {:type :ref :index? true}
(get-in snap [:facts :dept])
;; => #{[101 :engineering] [102 :engineering] [103 :engineering]}
(:definitions snap)
;; => [[:materialise :engineers [:find ?e ?name :where [?e :dept :engineering] [?e :name ?name]] []]]
```

The definition holds the view's name, its query and its inputs, of
which this view has none. The view's three rows are not in the
snapshot.

`d/restore` checks the snapshot, creates an empty database from
`:schema`, loads `:facts` as one
[initial batch](#load-an-initial-batch) and registers each definition
in order, which computes each view again. It reads no cached result
and no generated code. Every value is checked against the schema as in
any transaction, and a fact must name real IDs: a negative number is
an error here and not a [temporary ID](#temporary-ids). `d/restore`
also throws when `:format` is not the keyword above, when the keys of
`:facts` are not exactly the attributes of `:schema`, when a table is
not a set of pairs, when a single-valued attribute has two pairs for
one entity, when `:max-id` is present and is not an integer from 0 to
4,294,967,295, or when a definition is malformed.

The restored database continues allocating where the saved one
stopped. Its mark is `:max-id`, or the highest ID among the facts if
that is higher. A snapshot written before EvaCol allocated IDs has no
`:max-id`. `d/restore` accepts it and takes the mark from the facts
alone.

A snapshot printed with `pr-str` is EDN text, and
`cljs.reader/read-string` reads it back. A value of an `:any`
attribute must itself be readable EDN to survive that journey.

```clojure
(require '[cljs.reader :as reader])

(def text (pr-str snap))
(def recovered (d/restore (reader/read-string text)))

(= snap (d/snapshot recovered)) ;; => true
(d/view recovered :engineers)
;; => #{[101 "Maya"] [102 "Bob"] [103 "Nora"]}
(= recovered (:db-after report)) ;; => false
```

The restored database has the same facts and the same view, and its
snapshot equals the original. [`d/view`](views.md#reading-a-view)
reads the view's result. The two database values are not `=`,
because each has blocks and compiled functions of its own. Whether two
databases hold the same facts and definitions is a comparison of the
`:schema`, `:facts` and `:definitions` of their snapshots, which
reads all of the data. The whole snapshots are equal only when the
allocation marks are equal too, and two databases can reach the same
facts with different marks.

Restoring runs every query in `:definitions`. A large join or a
transitive closure can produce a large result from a small definition,
so a snapshot should come from a trusted source and be of bounded
size.

A snapshot holds the facts of one database. To keep a history, keep
each database value, or a snapshot of each, that the history needs.
