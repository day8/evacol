# Install Dataflow and run the examples

Dataflow is a ClojureScript library. It needs nothing at runtime
except ClojureScript, and it works with or without re-frame2. A
project uses it from a checkout of the repository, by putting the
library's `src` directory on its classpath.

The same checkout checks this documentation. One command runs the
code examples on the checked pages and compares each result shown
with the value the library returns. The interactive examples on
[EAV and Datalog](eav.md) and the [browser playground](playground.md)
run in a browser and need no installation.

**This library is a prototype.** The API is experimental.

## Repository setup and the example check { #run-the-examples }

The repository needs Node 24 and JDK 21. `npm ci` installs the other
development tools, among them shadow-cljs, the build tool that
compiles ClojureScript. The first build downloads the compiler's
dependencies.

```sh
git clone https://github.com/day8/re-frame2-dataflow.git
cd re-frame2-dataflow
npm ci
```

`npm run tutorial`, run from the repository root, checks the examples.

```sh
npm run tutorial
```

The command runs the `clojure` code blocks of each page in its list
of checked pages and compares every result shown there with the value
the library returns.
[Documentation examples](testing.md#documentation-examples) describes
how. A passing run prints each result beside its page and line
number, and ends with a line that begins `PASS` and gives the number
of examples and the number of pages. The first result that differs
stops the run with an error.

The command needs no server, no browser and no checkout of re-frame2.
Code that needs re-frame2 is not run by it.

## A ClojureScript REPL in the repository { #start-a-clojurescript-repl }

A REPL started in the repository has the library on its classpath, so
it can evaluate the examples one form at a time.
`npx shadow-cljs node-repl`, run from the repository root after
`npm ci`, starts a ClojureScript REPL that evaluates in Node.

```sh
npx shadow-cljs node-repl
```

The REPL is ready when it prints `ready!`, which can appear after the
first prompt. A form entered before then can fail with
`No available JS runtime`. The same form succeeds once `ready!` has
appeared. `:repl/quit` ends the session.

## The conventions of the code examples { #reading-the-examples }

Every ClojureScript example on this site is a piece of a REPL session.
A comment that begins `;; =>` gives the value of the form before it.
The conventions below hold on every page.

* **`d` is the library.** The first block of a page requires
  `re-frame2.dataflow` under the alias `d`, so `d/q` is that
  namespace's function `q`.
* **`;; =>` marks a result.** The comment sits on the same line as its
  form or on the line after it. A form without one is evaluated for
  its effect, which is usually a definition.
* **Results are compared by value.** A set or a map can print its
  entries in an order other than the one on the page. A REPL also
  prints commas between the entries of a map, which the pages leave
  out.
* **Each page is one session.** The blocks of a page run from top to
  bottom, and a later block uses the names that earlier blocks on the
  same page defined. No page uses a definition from another page.
  Pages reuse names such as `db`, so a session begun on one page does
  not carry over to another.
* **Data is shown without a call.** A block that holds only a query,
  a few facts or a layout is there to be read. It is not part of the
  session.

For example, the three forms below assume that earlier blocks of
their page defined `db` as the three employees of the staff table.
This page is not a checked page, so the block is not run.

```cljs
(def raised (d/db-with db [{:db/id 102 :salary 105000}]))

(d/pull raised [:salary] 102) ;; => {:db/id 102 :salary 105000}

(d/q '[:find ?e :where [?e :dept :engineering]] db)
;; => #{[101] [102]}
```

The first form defines `raised` and shows no result. The second
returns a map, which a REPL prints as
`{:db/id 102, :salary 105000}`. The third returns a set of two rows,
which a REPL can equally print as `#{[102] [101]}`.

## Dataflow as a dependency of a project { #add-dataflow-to-a-project }

A project takes Dataflow as source. The library's `deps.edn` declares
one source directory, `src`, and no dependencies, so a project that
already has ClojureScript needs nothing more.

A tools.deps project with the Dataflow checkout beside it adds a
local dependency.

```edn
{:deps {day8/re-frame2-dataflow {:local/root "../re-frame2-dataflow"}}}
```

A standalone shadow-cljs project adds `"../re-frame2-dataflow/src"` to
`:source-paths` instead.

Application code requires `re-frame2.dataflow`. Two more namespaces
are optional. `re-frame2.dataflow.simd` turns on
[WebAssembly SIMD](simd.md#enabling), and `re-frame2.dataflow.live`
connects queries to [re-frame2 subscriptions](re-frame2.md#adapter).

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
