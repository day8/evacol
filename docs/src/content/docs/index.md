---
title: Columnar EAV and materialised views
tableOfContents: false
hero:
  title: re-frame2-dataflow
  tagline: >-
    A ClojureScript library that provides an immutable, in-memory
    entity–attribute–value (EAV) database with incrementally maintained
    Datalog views.
  image:
    file: ../../assets/logo.svg
  actions:
    - text: Install and run
      link: /re-frame2-dataflow/start/
      icon: right-arrow
    - text: Try it in the browser
      link: /re-frame2-dataflow/try/
      variant: minimal
---

:::caution
This is currently just a prototype (with promise)
:::

## What's interesting?

* **Very fast queries and bulk loads.** Both come from a
  [~~novel~~](/re-frame2-dataflow/novel/) columnar index structure.
* **Incrementally maintained Datalog queries.** Drawing on ideas from
  [differential dataflow](https://www.cidrdb.org/cidr2013/Papers/CIDR13_Paper111.pdf),
  [materialised views](/re-frame2-dataflow/views/) update as the underlying facts change.
  Multiple re-frame2 subscriptions can share a view until the last
  subscriber disappears.
* **Small implementation and bundle.** Approximately 3,400 lines of
  ClojureScript. Adding Dataflow to our sample application costs just
  21.3 KiB of gzipped JavaScript, or 24.6 KiB with live queries.

## Columnar indexes?

Dataflow implements a variation on the traditional
[covering indexes](/re-frame2-dataflow/about-indexes/#covering-indexes)
(EAV, AEV, AVE). Each of those is a sorted copy of every fact.
Dataflow stores a fact once, in one workhorse index, and adds two
helpers:

* **[EV per A](/re-frame2-dataflow/storage/)** is the workhorse. Each attribute
  (A) has its own EV table of two columns, entity IDs and values. The
  table is stored as two parallel vectors, one per column, built on
  JavaScript typed arrays for vectorised scans, with WebAssembly SIMD
  as an option.
* **[The entity directory](/re-frame2-dataflow/ea/)** is an `EA` index. It maps each
  entity ID to the set of its attributes. A Datalog query never reads
  it; `d/pull` does, to put an entity back together.
* **[Reverse indexes](/re-frame2-dataflow/indexes/)** are optional `VE per A` indexes.
  They go from an exact value (V) to its entities (E). References and
  unique attributes get one automatically. Any other attribute gets one
  only if you declare it, and you probably won't need to.

Three structures are listed, but `EV per A` does nearly all the work.
`EA` matters only when a whole entity is read (`d/pull`) or removed,
and declaring a reverse index yourself is unusual.

## Scope and limits { #scope }

Dataflow is an in-memory database for one ClojureScript program. It
holds the current facts, answers Datalog queries over them and keeps
the results of named queries current as the facts change. Everything
else is left to the application. The limits are these.

* **A prototype.** The API is experimental and can change.
* **Memory only.** There is no server, no persistent log and no file
  on disk. A program that wants to keep a database stores the plain
  data returned by [`d/snapshot`](/re-frame2-dataflow/values/#save-and-restore).
* **Current facts only.** A database holds no history and no
  transaction IDs, and the library retains no earlier database on its
  own. Keeping an
  [earlier database value](/re-frame2-dataflow/values/#database-values) is the
  application's decision.
* **Synchronous, in one JavaScript realm.** A query or a transaction
  runs to completion in the page or worker that called it. No work
  moves to a background thread, so a large transaction or a large join
  can block a browser's main thread while it runs.
* **Declared attributes and explicit IDs.** Every attribute is
  declared with a type in the [schema](/re-frame2-dataflow/values/#schema), and the
  caller supplies every [entity ID](/re-frame2-dataflow/values/#entity-ids).
* **A subset of Datalog.**
  [What the query language omits](/re-frame2-dataflow/queries/#limits) is listed with
  its grammar.

Like [DataScript](https://github.com/tonsky/datascript), Dataflow
treats the database as an immutable value. The test suite
[cross-checks](/re-frame2-dataflow/testing/#datascript-cross-checks) a fixed set of
query shapes against DataScript, and
[Differences from DataScript](/re-frame2-dataflow/datascript/#not-supported) lists what
has no equivalent here.

## re-frame2 is optional

Don't let the name fool you: **Dataflow doesn't depend on re-frame2.**
It is a database you can use on its own.

With the optional [adapter](/re-frame2-dataflow/re-frame2/#adapter), a Datalog query
becomes a re-frame2 subscription that stays current as the facts
change. If re-frame2 ever offers that directly, I'll probably rename
Dataflow first.

## Acknowledgments

[Nikita Prokopov](https://github.com/tonsky) created the most excellent
[DataScript](https://github.com/tonsky/datascript). Without it, Dataflow
wouldn't exist.

By way of reciprocity, I hope that one day some of the techniques here
make their way into a faster DataScript.
