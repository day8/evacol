# EvaCol

[![Tests](https://github.com/day8/evacol/actions/workflows/test.yml/badge.svg)](https://github.com/day8/evacol/actions/workflows/test.yml)

**EvaCol** is a ClojureScript library that provides an immutable,
in-memory EAV (entity–attribute–value) database with incrementally
maintained Datalog views.

> [!WARNING]
> Currently an alpha prototype, but showing considerable promise.

## What's interesting?

* Implements a
  [~~novel~~](https://day8.github.io/evacol/novel/)
  columnar index structure which provides
  [sizzling speed](https://day8.github.io/evacol/datascript-benchmarks/)
  and a compact memory representation.
* **Incrementally maintained Datalog queries.** Drawing on ideas from
  [differential dataflow](https://www.cidrdb.org/cidr2013/Papers/CIDR13_Paper111.pdf),
  [materialised views](https://day8.github.io/evacol/views/)
  update as the underlying facts change.
* **A capable substrate** for interesting layers, such as a
  [rules engine in 30 lines](https://day8.github.io/evacol/rules/)
  or
  [re-frame2 subscriptions](https://day8.github.io/evacol/re-frame2/).
* **Database as a value.** Every transaction returns a new database
  value that
  [shares its unchanged blocks](https://day8.github.io/evacol/block-updates/)
  with the old one.
* **Familiar DataScript-style API.** Substantially similar, but not
  identical. The
  [differences](https://day8.github.io/evacol/datascript/)
  are listed, and the test suite
  [cross-checks](https://day8.github.io/evacol/testing/#datascript-cross-checks)
  query results against DataScript.
* **Small browser bundle.** In a small re-frame2 app, EvaCol adds
  about
  [43 KiB gzipped](https://day8.github.io/evacol/measurements/#browser-bundle-size)
  for the database and fresh queries, or about 53 KiB with live
  queries.

## Columnar indexes?

An EAV database with Datalog is usually built on three
[covering indexes](https://day8.github.io/evacol/about-indexes/#covering-indexes):
EAV, AEV and AVE. Each is a sorted copy of the facts, so each fact is
stored two or three times. (AVE is sometimes partial, covering only
some attributes.) EvaCol also has three indexes, but only the first
holds every fact:

* **[EV per A](https://day8.github.io/evacol/storage/)**
  is the workhorse. Each attribute (A) has its own EV table of two
  columns, entity IDs and values. The table is stored as two parallel
  vectors, one per column, built on JavaScript typed arrays for
  vectorised scans, with WebAssembly SIMD as an option.
* **[The entity directory](https://day8.github.io/evacol/ea/)**
  is an `EA` index, and almost trivial. It maps each entity ID to the
  set of its attributes and holds no values. A Datalog query never
  reads it; `d/pull` does, to put an entity back together.
* **[Reverse indexes](https://day8.github.io/evacol/indexes/)**
  are `VE per A` indexes, partial and mostly optional. They go from an
  exact value (V) to its entities (E), so an attribute that has one
  keeps its facts a second time. References and unique attributes get
  one automatically. Any other attribute gets one only if you declare
  it, and you probably won't need to.

Three structures are listed, but `EV per A` does nearly all the work.
`EA` matters only when a whole entity is read (`d/pull`) or removed,
and declaring a reverse index yourself is unusual.

## Scope and limits

EvaCol is an in-memory database for one ClojureScript program. It
holds the current facts, answers Datalog queries over them and keeps
the results of named queries current as the facts change. Everything
else is left to the application. The limits are these.

* **A prototype.** The API is experimental and can change.
* **Memory only.** There is no server, no persistent log and no file
  on disk. A program that wants to keep a database stores the plain
  data returned by
  [`d/snapshot`](https://day8.github.io/evacol/values/#save-and-restore).
* **Current facts only.** A database holds no history and no
  transaction IDs, and the library retains no earlier database on its
  own. Keeping an
  [earlier database value](https://day8.github.io/evacol/values/#database-values)
  is the application's decision.
* **Synchronous, in one JavaScript realm.** A query or a transaction
  runs to completion in the page or worker that called it. No work
  moves to a background thread, so a large transaction or a large join
  can block a browser's main thread while it runs.
* **Declared attributes and integer IDs.** Every attribute is
  declared with a type in the
  [schema](https://day8.github.io/evacol/values/#schema),
  and an
  [entity ID](https://day8.github.io/evacol/values/#entity-ids)
  is a positive integer that the caller chooses or the database
  allocates.
* **A subset of Datalog.**
  [What the query language omits](https://day8.github.io/evacol/queries/#limits)
  is listed with its grammar.

Like [DataScript](https://github.com/tonsky/datascript), EvaCol
treats the database as an immutable value. The test suite
[cross-checks](https://day8.github.io/evacol/testing/#datascript-cross-checks)
a fixed set of query shapes against DataScript, and
[Differences from DataScript](https://day8.github.io/evacol/datascript/#not-supported)
lists what has no equivalent here.

## Where to start

* **New to EAV or Datalog?** Start with
  [EAV and Datalog](https://day8.github.io/evacol/eav/), which
  introduces facts, patterns and joins with interactive examples in
  the browser.
* **Already know DataScript or Datomic?** Read
  [Database values](https://day8.github.io/evacol/values/) for the
  schema and transaction model, and
  [Differences from DataScript](https://day8.github.io/evacol/datascript/)
  for what carries over and what changes.
* **Want to run examples locally?** Follow
  [Install and run](https://day8.github.io/evacol/start/) to check
  the examples or start a ClojureScript REPL.
* **Want to watch incremental views update?** Open the
  [browser playground](https://day8.github.io/evacol/playground/)
  (no installation needed).

## Acknowledgements

[Nikita Prokopov](https://github.com/tonsky) created the most excellent
[DataScript](https://github.com/tonsky/datascript). Without it, EvaCol
wouldn't exist. By way of reciprocity, I hope that one day some of the
techniques here will be good enough to make their way into a faster
DataScript.

## Checks

Use Node.js 24 and JDK 21. From the repository root, run `npm ci` once
to install the dependencies.
Start with `npm run tutorial` to check the examples. See
[How EvaCol is tested](https://day8.github.io/evacol/testing/) for
what each command verifies.

```sh
npm run tutorial
npm run docs:datascript -- --check
npm test
npm run test:release
npm run build
npx playwright install chromium
npm run test:browser
npm run test:datascript
npm run bench
npm run bench:browser
```

For `npm run test:integration` and `npm run size`, check out `re-frame2`
alongside this repository. Both commands read the core sources from
`../re-frame2/implementation/core/src`.

## Build Documentation

[Zensical](https://zensical.org/docs/) builds the site from `docs/`.
Install [uv](https://docs.astral.sh/uv/getting-started/installation/) to run
the pinned version of Zensical. After `npm ci`, run these commands from the
repository root.

```sh
npm run site
npx playwright install chromium
npm run test:site
python -m http.server 8000 --bind 127.0.0.1 --directory out/site
```

[Open the local site](http://127.0.0.1:8000/) to try the inline Datalog
examples, the standalone playground and the interactive benchmark comparison.
After editing Markdown or the inline examples, run `npm run site:docs`
to reuse the existing playground.
Add new pages to the navigation in `zensical.toml`.

The test workflow checks the site on pull
requests. A successful build on `main` publishes the tested files to GitHub Pages.
