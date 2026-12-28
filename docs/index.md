---
title: Columnar EAV and materialised views
hide:
  - toc
  - path
---

<div class="ec-home" markdown="1">

# EvaCol

**EvaCol** is a ClojureScript library that provides an immutable,
in-memory entity–attribute–value (EAV) database with incrementally maintained
Datalog views.

!!! warning
    This is currently just a prototype (with promise)

## What's interesting?

* **Fast queries and bulk loads** via a [<s>novel</s>](novel.md)
  columnar index. See the
  [timings against DataScript](datascript-benchmarks.md).
* **Incrementally maintained Datalog queries.** Drawing on ideas from
  [differential dataflow](https://www.cidrdb.org/cidr2013/Papers/CIDR13_Paper111.pdf),
  [materialised views](views.md) update as the underlying facts change.
  While EvaCol is independent of re-frame2, it is no coincidence that
  these views can act as the substrate for re-frame2 subscriptions.
* **Small implementation and bundle.** Approximately 4,100 lines of
  ClojureScript. Adding EvaCol to our sample application costs just
  22.2 KiB of gzipped JavaScript, or 25.6 KiB with live queries.

## Columnar indexes?

An EAV database with Datalog is usually built on three
[covering indexes](about-indexes.md#covering-indexes): EAV, AEV and
AVE. Each is a sorted copy of the facts, so each fact is stored two or
three times. (AVE is sometimes partial, covering only some
attributes.) EvaCol also has three indexes, but only the first holds
every fact:

* **[EV per A](storage.md)** is the workhorse. Each attribute
  (A) has its own EV table of two columns, entity IDs and values. The
  table is stored as two parallel vectors, one per column, built on
  JavaScript typed arrays for vectorised scans, with WebAssembly SIMD
  as an option.
* **[The entity directory](ea.md)** is an `EA` index, and almost
  trivial. It maps each entity ID to the set of its attributes and
  holds no values. A Datalog query never reads it; `d/pull` does, to
  put an entity back together.
* **[Reverse indexes](indexes.md)** are `VE per A` indexes, partial
  and mostly optional. They go from an exact value (V) to its entities
  (E), so an attribute that has one keeps its facts a second time.
  References and unique attributes get one automatically. Any other
  attribute gets one only if you declare it, and you probably won't
  need to.

Three structures are listed, but `EV per A` does nearly all the work.
`EA` matters only when a whole entity is read (`d/pull`) or removed,
and declaring a reverse index yourself is unusual.

## Scope and limits { #scope }

EvaCol is an in-memory database for one ClojureScript program. It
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
* **Declared attributes and integer IDs.** Every attribute is
  declared with a type in the [schema](values.md#schema), and an
  [entity ID](values.md#entity-ids) is a positive integer that the
  caller chooses or the database allocates.
* **A subset of Datalog.**
  [What the query language omits](queries.md#limits) is listed with
  its grammar.

Like [DataScript](https://github.com/tonsky/datascript), EvaCol
treats the database as an immutable value. The test suite
[cross-checks](testing.md#datascript-cross-checks) a fixed set of
query shapes against DataScript, and
[Differences from DataScript](datascript.md#not-supported) lists what
has no equivalent here.

## re-frame2

With the optional [adapter](re-frame2.md#adapter), a Datalog query
becomes a re-frame2 subscription that stays current as the facts
change.

## Acknowledgments

[Nikita Prokopov](https://github.com/tonsky) created the most excellent
[DataScript](https://github.com/tonsky/datascript). Without it, EvaCol
wouldn't exist. By way of reciprocity, I hope that one day some of the
techniques here will be good enough to make their way into a faster
DataScript.

</div>
