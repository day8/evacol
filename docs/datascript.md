# Differences from DataScript: what carries over and what changes

EvaCol and [DataScript](https://github.com/tonsky/datascript) share
seven function names, and each of the seven behaves differently in
EvaCol. What carries over is the model. A database is an immutable
value, a transaction returns a new one, and a Datalog query returns a
set of rows. The schema, the transaction forms and the shapes of
several results do not carry over.

EvaCol has no connection, no lookup refs, no rules and no
transaction IDs or history. A program that builds database values
and runs queries against them has to change its schema and its
transactions. A program that passes a connection around or uses
lookup refs in transactions needs new application code as well.

## The seven shared names { #shared-names }

The shared names are `empty-db`, `db-with`, `with`, `q`, `pull`,
`pull-many` and `datoms`. Each takes arguments of a familiar shape.
What it accepts and what it returns are different, and `datoms` is a
different operation altogether.

The [DataScript 1.8.1 API](https://cljdoc.org/d/datascript/datascript/1.8.1/api/datascript.core)
lists 50 public entries. Excluding seven JVM-only entries and the
`data-readers` map leaves 42 documented ClojureScript functions. Seven
of them have names in common with `evacol.core`. The count
measures names alone. One of the names, `q`, covers a whole query
language.

| Call in EvaCol | How it differs from DataScript |
| --- | --- |
| `(d/empty-db schema)` | The [schema](values.md#schema) declares every attribute and its `:type` in advance. `:many?` allows several values, `:index?` adds a [reverse index](indexes.md#reverse-index) and `:unique?` rejects a value that another entity already holds. A transaction, a pull or a query that names an undeclared attribute throws. |
| `(d/db-with db tx)` | A [transaction](values.md#transactions) accepts entity maps, `:db/add`, `:db/retract` and `:db/retractEntity`, with positive integer IDs. An entity map without `:db/id` is a [new entity](values.md#new-entities) and a negative integer is a [temporary ID](values.md#temporary-ids), as in DataScript, though [the edges differ](#temporary-ids). There are no string tempids, lookup refs, nested entity maps, identity upserts, transaction functions or `:db/current-tx`. |
| `(d/with db tx)` | The [report](values.md#transaction-report) holds both databases, as `:db-before` and `:db-after`. It has no `:tx-data` or `:tx-meta`. It has `:changes`, the net signed changes for each attribute, together with `:view-changes` and `:work`. Its `:tempids` holds the negative temporary IDs and no `:db/current-tx`. |
| `(d/q query db & inputs)` | The result is always a set of rows, each a vector. Only [part of the query language](#queries) is accepted. |
| `(d/pull db attrs id)` | [`d/pull`](pull.md#pull) takes a vector of attributes, `*`, [maps that follow references](pull.md#nested), [references read backwards](pull.md#reverse) and [recursion](pull.md#recursion). It accepts [part of the pull grammar](#nested-pull). The result for an existing entity always includes `:db/id`. A reference comes back as an ID unless a map follows it, a many-valued attribute as a set and a missing entity as `nil`. |
| `(d/pull-many db attrs ids)` | [`d/pull-many`](pull.md#pull-many) applies the same pull to every ID. The result keeps the caller's order, repeats a repeated ID and holds `nil` for each missing entity. |
| `(d/datoms db attr)` | A different operation. [`d/datoms`](storage.md#datoms) takes one attribute and returns its `[entity value]` pairs in entity ID order. A pair carries no transaction ID, and there is no choice among EAVT, AEVT and AVET. |

For example, the block below builds the three employees used across
this site and gives Bob a reference to his manager. The schema names
all four attributes, and each entity map carries its own ID.

```clojure
(require '[evacol.core :as d])

(def team
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000
                   :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(d/pull team [:name] 101)     ;; => {:db/id 101 :name "Maya"}
(d/pull team [:manager] 102)  ;; => {:db/id 102 :manager 101}
(d/pull team '[*] 999)        ;; => nil
(vec (d/datoms team :salary)) ;; => [[101 120000] [102 95000] [103 105000]]

(:changes (d/with team [[:db/add 102 :salary 105000]]))
;; => {:salary {[102 95000] -1 [102 105000] 1}}
```

A call that succeeds can still break the code that reads its result.
DataScript's pull of `[:name]` yields `{:name "Maya"}`, without the
`:db/id`. Its pull of a reference attribute can return a map
containing an ID, where EvaCol returns the number `101`. In
DataScript 1.8.1 a `[*]` pull of an ID that has no facts returns a map
holding that ID, where EvaCol returns `nil`. `d/datoms` returns the
pairs of one attribute, not datoms from a chosen index. `:changes`
records Bob's raise as two signed changes under `:salary`: his old
salary with a weight of `-1` and his new one with `+1`.

### A nested pull returns different shapes { #nested-pull }

Both libraries accept a map in a pull pattern, an underscore before a
reference and `...` or a depth for recursion, and
`[:name {:manager ...} :_manager]` means the same thing in each. The
maps that come back differ in eight ways.

| Case | DataScript | EvaCol |
| --- | --- | --- |
| `:db/id` | Present only where the pattern asks for it. | Present in the map of every entity, at every depth. |
| A many-valued reference | A vector of maps, cut off after 1,000 unless the pattern sets a limit. | A set of maps, with no limit. |
| A reference to an entity with no facts | Dropped, unless the inner pattern asks for `:db/id`. | Kept, as a map holding the ID alone. |
| An entity for which nothing is found | `nil`, because the map would be empty. | A map holding `:db/id`, because the entity exists. |
| `:_manager` as a plain element | A vector of maps, each holding a `:db/id`. | A set of IDs. |
| `:_manager` on an ID with no facts | The entities that refer to the ID. | `nil`, because the entity does not exist. |
| A reference past the depth of `{:manager 2}` | Left out. | Kept, as a map holding the ID alone. |
| Recursion around a cycle | Stops at an entity it reached through the recursive reference. The entity the pull started from is expanded a second time. | Stops at any entity already on the path, the starting one included. |

The pull below follows Bob's reference to his manager.

```clojure
(d/pull team [:name {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}
```

DataScript returns `{:name "Bob" :manager {:name "Maya"}}` for the
same pattern.

EvaCol accepts part of the pull grammar: attributes, `*`,
references read backwards, and maps from a reference to a pattern, to
`...` or to a depth. It rejects the rest. The attribute options
`:limit`, `:default`, `:as` and `:xform` all throw, in their
vector form and in the older list form. A schema has no component attributes,
so the wildcard never expands a reference by itself.

### New entities and temporary IDs differ at the edges { #temporary-ids }

Both libraries create an entity from a map without `:db/id` and from
a negative temporary ID. Both resolve a temporary ID that is the value
of a reference attribute, give out IDs in order of first mention, and
report the result under `:tempids`. Both remember the highest ID used,
so an ID is not given out again after its entity is retracted. A
transaction that stays within those features gets the same IDs from
both libraries when the two databases start from the same highest ID.

The cases below are where they part. The DataScript column describes
version 1.8.1.

| Case | DataScript | EvaCol |
| --- | --- | --- |
| A string as a temporary ID | Accepted. | Throws. A temporary ID is a negative integer. |
| `:tempids` in the report | Also holds `:db/current-tx`. | Holds the temporary IDs alone, because there are no transaction IDs. |
| The ID of a map without `:db/id` | Not in `:tempids`. | Not in `:tempids` either. Give the map a temporary ID to learn it. |
| A new entity with no facts, as `{}` or `{:db/id -1}` | Does nothing, and `-1` gets no entry in `:tempids`. | Throws. An entity exists only through its facts, so the map would name nothing. |
| A temporary ID used only as a reference value | Throws. | Throws, with a different message. |
| An explicit ID later in the transaction that equals an ID just allocated | Both edits land on one entity. | Cannot happen. Allocation starts above every explicit ID that the transaction names, in an addition or in a retraction. |
| A reference to an ID above every entity ID | Does not move the next ID, so a later new entity can take the ID that the reference names. | Raises the [allocation mark](values.md#new-entities), so a new entity never takes that ID. |

## Which queries port { #queries }

A query ports unchanged when it uses only the part of Datalog that
EvaCol implements: patterns whose attribute is a declared keyword,
joined by shared variables, with scalar inputs, predicates and
aggregates. EvaCol rejects a section or a clause form outside that
part with an error. It does not interpret a constant, so a lookup ref
or a nested call written where a value belongs is accepted as plain
data and is not resolved or evaluated.
[The limits of the query language](queries.md#limits) lists what is
left out.

For example, the query below finds everyone who earns at least a given
amount. It uses two declared attributes, one database, a scalar input
and a numeric predicate, and its text is the same in both libraries.

```clojure
(def paid
  '[:find ?e ?name
    :in $ ?minimum
    :where
    [?e :salary ?pay]
    [(>= ?pay ?minimum)]
    [?e :name ?name]])

(d/q paid team 100000) ;; => #{[101 "Maya"] [103 "Nora"]}
```

The query carries over. The database it runs against does not: `team`
was built from EvaCol's schema and transactions, so the facts have
to be loaded into a new EvaCol database first.

Queries fall into three groups.

* **Ports as written.** Patterns with a fixed attribute, joins on
  repeated variables, constants, the wildcard `_`, scalar `:in`
  inputs, arithmetic, comparison predicates, `(not [...])` around one
  pattern, `:with` and the six aggregates. Keep the
  [clause order](queries.md#clause-order), so that a variable is bound
  before a predicate or a negation uses it.
* **Needs rewriting.** Scalar, collection, tuple and map return forms,
  pull expressions inside `:find`, attribute variables, several
  databases, relation or collection inputs, arbitrary functions,
  disjunctions, `not-join` and rules. For one recursive rule,
  reachability along a reference attribute,
  [`d/closure`](recursion.md#closure) maintains the transitive
  closure. It does not evaluate arbitrary recursive rules.
* **Needs its numbers checked.** EvaCol accumulates finite
  floating-point sums and averages exactly and
  [rounds the result once](aggregates.md#numeric-behaviour). Ordered
  comparisons require numbers.

An attribute that the schema does not declare is an error in an
EvaCol query. DataScript 1.8.1 returns the empty set for the same
query, so a misspelt attribute that went unnoticed there stops the
query here.

```clojure
(try (d/q '[:find ?e :where [?e :nickname _]] team)
     (catch :default error (ex-message error)))
;; => "Expected [entity known-attribute value]"
```

The results of the shared part are
[cross-checked against DataScript 1.8.1](testing.md#datascript-cross-checks)
for a fixed set of query shapes. Those checks do not establish general
compatibility. A port should run its own queries and transactions on
both libraries and compare the shapes of the results as well as the
values, including missing facts, rows produced by more than one
binding, replacements and retractions. DataScript's
[query parser](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/parser.cljc)
and [core API](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/core.cljc)
define what its side accepts.

## No connection: the program holds the current database { #no-connection }

EvaCol has no connection object. `d/db-with` and `d/with` take a
database and return a new one. Nothing is mutated and nobody is
notified, so the program decides where the current database is kept
and who hears about a change. There is no `create-conn`, `transact!`
or `listen!`.

In a re-frame2 application the database is kept in app-db. An event
handler computes the next database with `d/db-with` and returns it as
part of the new app-db value. A
[live query](re-frame2.md#live-query) keeps a query's result current
for as long as a subscription uses it. Without re-frame2, the program
holds the current database wherever it keeps its other state and
replaces it after each transaction.

A live query reports changes to the result of one query. It does not
replace a listener that has to see every transaction. Code that needs
the net facts of each transaction calls `d/with` where the transaction
is made and reads `:changes` from the report.

## DataScript features with no equivalent { #not-supported }

Some DataScript features have no counterpart in EvaCol, and code
that depends on one of them needs a replacement written for the
application. The connection, the transaction features and the query
forms are covered above. The table lists the rest.

| DataScript feature | What EvaCol has |
| --- | --- |
| Lazy `entity` navigation | Nothing lazy. `d/pull` returns a plain map in which a reference is an ID, unless [a map in the pattern](pull.md#nested) follows it. |
| Pull options `:limit`, `:default`, `:as` and `:xform` | None. A pull returns every value under the attribute's own name, and leaves out an attribute the entity lacks. |
| A transaction ID on every datom | None. A fact is an entity, an attribute and a value, as [the T in EAVT](about-indexes.md#what-does-the-t-in-eavt-mean) explains. `d/with` reports what one transaction changed. Undo keeps the [earlier database](values.md#database-values). |
| Filtered databases | No equivalent. |
| Index ranges | EvaCol keeps no index sorted by value. A range is a predicate in a query. |
| Schema replacement | The declared attributes are fixed by `d/empty-db`. The only later addition is a read-only [derived attribute](derive.md#derive). |
| DataScript serialisation | [`d/snapshot` and `d/restore`](values.md#save-and-restore), in EvaCol's own format. `d/restore` does not read a saved DataScript database. |
