---
title: 'Differences from DataScript: what carries over and what changes'
description: What a DataScript program can keep and what it has to change to run on Dataflow.
---

Dataflow and [DataScript](https://github.com/tonsky/datascript) share
seven function names, and each of the seven behaves differently in
Dataflow. What carries over is the model. A database is an immutable
value, a transaction returns a new one, and a Datalog query returns a
set of rows. The schema, the transaction forms and the shapes of
several results do not carry over.

Dataflow has no connection, no tempids, no lookup refs, no nested
pull, no rules and no transaction IDs or history. A program that
builds database values and runs queries against them has to change
its schema and its transactions. A program that passes a connection
around, uses lookup refs in transactions or renders a component from
a nested pull needs new application code as well.

## The seven shared names { #shared-names }

The shared names are `empty-db`, `db-with`, `with`, `q`, `pull`,
`pull-many` and `datoms`. Each takes arguments of a familiar shape.
What it accepts and what it returns are different, and `datoms` is a
different operation altogether.

The [DataScript 1.8.1 API](https://cljdoc.org/d/datascript/datascript/1.8.1/api/datascript.core)
lists 50 public entries. Excluding seven JVM-only entries and the
`data-readers` map leaves 42 documented ClojureScript functions. Seven
of them have names in common with `re-frame2.dataflow`. The count
measures names alone. One of the names, `q`, covers a whole query
language.

| Call in Dataflow | How it differs from DataScript |
| --- | --- |
| `(d/empty-db schema)` | The [schema](/re-frame2-dataflow/values/#schema) declares every attribute and its `:type` in advance. `:many?` allows several values, `:index?` adds a [reverse index](/re-frame2-dataflow/indexes/#reverse-index) and `:unique?` rejects a value that another entity already holds. A transaction, a pull or a query that names an undeclared attribute throws. |
| `(d/db-with db tx)` | A [transaction](/re-frame2-dataflow/values/#transactions) accepts entity maps, `:db/add`, `:db/retract` and `:db/retractEntity`, all with explicit positive integer IDs. You allocate the IDs. There are no tempids, lookup refs, nested entity maps or identity upserts. |
| `(d/with db tx)` | The [report](/re-frame2-dataflow/values/#transaction-report) holds both databases, as `:db-before` and `:db-after`. It has no `:tx-data`, `:tempids` or `:tx-meta`. It has `:changes`, the net signed changes for each attribute, together with `:view-changes` and `:work`. |
| `(d/q query db & inputs)` | The result is always a set of rows, each a vector. Only [part of the query language](#queries) is accepted. |
| `(d/pull db attrs id)` | [`d/pull`](/re-frame2-dataflow/pull/#pull) takes a flat vector of attributes or `'[*]`. The result for an existing entity always includes `:db/id`. A reference comes back as an ID, a many-valued attribute as a set and a missing entity as `nil`. |
| `(d/pull-many db attrs ids)` | [`d/pull-many`](/re-frame2-dataflow/pull/#pull-many) applies the same flat pull to every ID. The result keeps the caller's order, repeats a repeated ID and holds `nil` for each missing entity. |
| `(d/datoms db attr)` | A different operation. [`d/datoms`](/re-frame2-dataflow/storage/#datoms) takes one attribute and returns its `[entity value]` pairs in entity ID order. A pair carries no transaction ID, and there is no choice among EAVT, AEVT and AVET. |

For example, the block below builds the three employees used across
this site and gives Bob a reference to his manager. The schema names
all four attributes, and each entity map carries its own ID.

```clojure
(require '[re-frame2.dataflow :as d])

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
containing an ID, where Dataflow returns the number `101`. In
DataScript 1.8.1 a `[*]` pull of an ID that has no facts returns a map
holding that ID, where Dataflow returns `nil`. `d/datoms` returns the
pairs of one attribute, not datoms from a chosen index. `:changes`
records Bob's raise as two signed changes under `:salary`: his old
salary with a weight of `-1` and his new one with `+1`.

## Which queries port { #queries }

A query ports unchanged when it uses only the part of Datalog that
Dataflow implements: patterns whose attribute is a declared keyword,
joined by shared variables, with scalar inputs, predicates and
aggregates. Dataflow rejects a section or a clause form outside that
part with an error. It does not interpret a constant, so a lookup ref
or a nested call written where a value belongs is accepted as plain
data and is not resolved or evaluated.
[The limits of the query language](/re-frame2-dataflow/queries/#limits) lists what is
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
was built from Dataflow's schema and transactions, so the facts have
to be loaded into a new Dataflow database first.

Queries fall into three groups.

* **Ports as written.** Patterns with a fixed attribute, joins on
  repeated variables, constants, the wildcard `_`, scalar `:in`
  inputs, arithmetic, comparison predicates, `(not [...])` around one
  pattern, `:with` and the six aggregates. Keep the
  [clause order](/re-frame2-dataflow/queries/#clause-order), so that a variable is bound
  before a predicate or a negation uses it.
* **Needs rewriting.** Scalar, collection, tuple and map return forms,
  pull expressions inside `:find`, attribute variables, several
  databases, relation or collection inputs, arbitrary functions,
  disjunctions, `not-join` and rules. For one recursive rule,
  reachability along a reference attribute,
  [`d/closure`](/re-frame2-dataflow/recursion/#closure) maintains the transitive
  closure. It does not evaluate arbitrary recursive rules.
* **Needs its numbers checked.** Dataflow accumulates finite
  floating-point sums and averages exactly and
  [rounds the result once](/re-frame2-dataflow/aggregates/#numeric-behaviour). Ordered
  comparisons require numbers.

An attribute that the schema does not declare is an error in a
Dataflow query. DataScript 1.8.1 returns the empty set for the same
query, so a misspelt attribute that went unnoticed there stops the
query here.

```clojure
(try (d/q '[:find ?e :where [?e :nickname _]] team)
     (catch :default error (ex-message error)))
;; => "Expected [entity known-attribute value]"
```

The results of the shared part are
[cross-checked against DataScript 1.8.1](/re-frame2-dataflow/testing/#datascript-cross-checks)
for a fixed set of query shapes. Those checks do not establish general
compatibility. A port should run its own queries and transactions on
both libraries and compare the shapes of the results as well as the
values, including missing facts, rows produced by more than one
binding, replacements and retractions. DataScript's
[query parser](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/parser.cljc)
and [core API](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/core.cljc)
define what its side accepts.

## No connection: the program holds the current database { #no-connection }

Dataflow has no connection object. `d/db-with` and `d/with` take a
database and return a new one. Nothing is mutated and nobody is
notified, so the program decides where the current database is kept
and who hears about a change. There is no `create-conn`, `transact!`
or `listen!`.

In a re-frame2 application the database is kept in app-db. An event
handler computes the next database with `d/db-with` and returns it as
part of the new app-db value. A
[live query](/re-frame2-dataflow/re-frame2/#live-query) keeps a query's result current
for as long as a subscription uses it. Without re-frame2, the program
holds the current database wherever it keeps its other state and
replaces it after each transaction.

A live query reports changes to the result of one query. It does not
replace a listener that has to see every transaction. Code that needs
the net facts of each transaction calls `d/with` where the transaction
is made and reads `:changes` from the report.

## DataScript features with no equivalent { #not-supported }

Some DataScript features have no counterpart in Dataflow, and code
that depends on one of them needs a replacement written for the
application. The connection, the transaction features and the query
forms are covered above. The table lists the rest.

| DataScript feature | What Dataflow has |
| --- | --- |
| Lazy `entity` navigation | Nothing lazy. `d/pull` returns a plain map in which a reference is an ID. Following it takes another pull or a join in a query. |
| Nested pull patterns | A flat vector of attributes, or `'[*]`. |
| A transaction ID on every datom | None. A fact is an entity, an attribute and a value, as [the T in EAVT](/re-frame2-dataflow/about-indexes/#what-does-the-t-in-eavt-mean) explains. `d/with` reports what one transaction changed. Undo keeps the [earlier database](/re-frame2-dataflow/values/#database-values). |
| Filtered databases | No equivalent. |
| Index ranges | Dataflow keeps no index sorted by value. A range is a predicate in a query. |
| Schema replacement | The declared attributes are fixed by `d/empty-db`. The only later addition is a read-only [derived attribute](/re-frame2-dataflow/derive/#derive). |
| DataScript serialisation | [`d/snapshot` and `d/restore`](/re-frame2-dataflow/values/#save-and-restore), in Dataflow's own format. `d/restore` does not read a saved DataScript database. |
