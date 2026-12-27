---
title: Columnar EAV and materialised views
hide:
  - toc
  - path
---

<div class="df-home" markdown="1">

# re-frame2-dataflow

**re-frame2-dataflow** is a ClojureScript library that provides an immutable,
in-memory entity–attribute–value (EAV) database with incrementally maintained
Datalog views.

!!! warning
    This is currently just a prototype (with promise)

## What's interesting?

* **Very fast queries.** Facts are stored in compact columns, which a
  query scans quickly using JavaScript typed arrays and optional
  WebAssembly SIMD.
* **Incrementally maintained Datalog queries.** Drawing on ideas from
  [differential dataflow](https://www.cidrdb.org/cidr2013/Papers/CIDR13_Paper111.pdf),
  [materialised views](views.md) update as the underlying facts change.
  Multiple re-frame2 subscriptions can share a view until the last
  subscriber disappears.
* **Small implementation and bundle.** Approximately 3,400 lines of
  ClojureScript. Adding Dataflow to our sample application costs just
  20.9 KiB of gzipped JavaScript, or 24.3 KiB with live queries.

## Columnar EAV?

*Columnar* describes the implementation, which is hidden from you and
is where the sizzling speed comes from. On the surface, Dataflow is an
ordinary EAV datastore that you query with Datalog.

Underneath, Dataflow keeps none of the usual
[covering indexes](about-indexes.md#covering-indexes) (EAV, AEV, AVE).
It has one workhorse and two helpers.

* **[EV per A](storage.md)** is the [<s>novel</s>](novel.md)
  workhorse. Each attribute has its own pair of columns, entity IDs and
  values, laid out for vectorised scans.
* **[The entity directory](ea.md)** is an `EA` index. It maps each
  entity ID to the set of its attributes. A Datalog query never reads
  it; `d/pull` does, to put an entity back together.
* **[Reverse indexes](indexes.md)** are `VE per A`. They go from an
  exact value to its entities. References and unique attributes get
  one automatically, and for any other attribute you probably won't
  need one.

Three structures are listed, but EV per A does nearly all the work.
`d/pull` adds the entity directory, and declaring a reverse index
yourself is unusual.

## Scope and limits { #scope }

Dataflow is an in-memory database for one ClojureScript program. It
holds the current facts, answers Datalog queries over them and keeps
the results of named queries current as the facts change. Everything
else is left to the application. The limits are these.

* **A prototype.** The API is experimental and can change.
* **Memory only.** There is no server, no persistent log and no file
  on disk. A program that wants to keep a database stores the plain
  data returned by [`d/snapshot`](values.md#save-and-restore).
* **Current facts only.** A database holds no history and no
  transaction IDs, and the library retains no earlier database on its
  own. Keeping an
  [earlier database value](values.md#database-values) is the
  application's decision.
* **Synchronous, in one JavaScript realm.** A query or a transaction
  runs to completion in the page or worker that called it. No work
  moves to a background thread, so a large transaction or a large join
  can block a browser's main thread while it runs.
* **Declared attributes and explicit IDs.** Every attribute is
  declared with a type in the [schema](values.md#schema), and the
  caller supplies every [entity ID](values.md#entity-ids).
* **A subset of Datalog.**
  [What the query language omits](queries.md#limits) is listed with
  its grammar.

Like [DataScript](https://github.com/tonsky/datascript), Dataflow
treats the database as an immutable value. The test suite
[cross-checks](testing.md#datascript-cross-checks) a fixed set of
query shapes against DataScript, and
[Differences from DataScript](datascript.md#not-supported) lists what
has no equivalent here.

## re-frame2 is optional

Don't let the name fool you: **Dataflow doesn't depend on re-frame2.**
It is a database you can use on its own.

With the optional [adapter](re-frame2.md#adapter), a Datalog query
becomes a re-frame2 subscription that stays current as the facts
change. If re-frame2 ever offers that directly, I'll probably rename
Dataflow first.

## Acknowledgments

[Nikita Prokopov](https://github.com/tonsky) created the most excellent
[DataScript](https://github.com/tonsky/datascript). Without it, Dataflow
wouldn't exist.

By way of reciprocity, I hope that one day some of the techniques here
make their way into a faster DataScript.

</div>
