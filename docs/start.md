# Install EvaCol and run the examples

EvaCol is a ClojureScript library. It needs nothing at runtime
except ClojureScript, and it works with or without re-frame2. A
project uses it from a checkout of the repository, by putting the
library's `src` directory on its classpath.

The same checkout checks this documentation. One command runs the
code examples on the checked pages and compares each result shown
with the value the library returns. The interactive examples on
[EAV and Datalog](eav.md) and the [browser playground](playground.md)
run in a browser and need no installation.

**EvaCol is an alpha prototype.** Its API is experimental and can
change.

## Repository setup and the example check { #run-the-examples }

The repository needs Node 24 and JDK 21. `npm ci` installs the other
development tools, among them shadow-cljs, the build tool that
compiles ClojureScript. The first build downloads the compiler's
dependencies.

```sh
git clone https://github.com/day8/evacol.git
cd evacol
npm ci
```

`npm run tutorial`, run from the repository root, checks the examples.

```sh
npm run tutorial
```

The command runs the `clojure` code blocks of each page in its list
of checked pages and compares every result shown there with the value
the library returns.
[Documentation examples](test-docs.md#documentation-examples) describes
how. A passing run prints each result beside its page and line
number, and ends with a line that begins `PASS` and gives the number
of examples and the number of pages. The first result that differs
stops the run with an error.

The command needs no server, no browser and no checkout of re-frame2.
Code that needs re-frame2 is not run by it: the
[integration check](test-docs.md#live-pages) runs the examples of the
pages on live queries.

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
appeared. Evaluating `(require '[evacol.core :as d])` followed by
`(d/empty-db {:name {:type :string}})` confirms that the library is
on the classpath. `:repl/quit` ends the session.

## The conventions of the code examples { #reading-the-examples }

Every ClojureScript example on this site is a piece of a REPL session.
A comment that begins `;; =>` gives the value of the form before it.
The conventions below hold on every page.

* **`d` is the library.** The first block of a page requires
  `evacol.core` under the alias `d`, so `d/q` is that
  namespace's function `q`.
* **`;; =>` marks a result.** The comment sits on the same line as its
  form or on the line after it. A form without one is evaluated for
  its effect, which is usually a definition.
* **A comment without `=>` is a note for the reader.** It begins `;;`
  and says what the code beside it is for. Nothing is compared with
  it.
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
their page defined `db` as the three employees of
[the staff table](eav.md#eav).
This page is not a checked page, so the block is not run.

```cljs
;; Bob gets a raise.
(def raised (d/db-with db [{:db/id 102 :salary 105000}]))

(d/pull raised [:salary] 102) ;; => {:db/id 102 :salary 105000}

(d/q '[:find ?e :where [?e :dept :engineering]] db)
;; => #{[101] [102]}
```

The first form defines `raised` and shows no result. The second
returns a map, which a REPL prints as
`{:db/id 102, :salary 105000}`. The third returns a set of two rows,
which a REPL can equally print as `#{[102] [101]}`.

## EvaCol as a dependency of a project { #add-evacol-to-a-project }

A project takes EvaCol as source. The library's `deps.edn` declares
one source directory, `src`, and no dependencies, so a project that
already has ClojureScript needs nothing more.

A tools.deps project with the EvaCol checkout beside it adds a
local dependency.

```edn
{:deps {day8/evacol {:local/root "../evacol"}}}
```

A standalone shadow-cljs project adds `"../evacol/src"` to
`:source-paths` instead.

Application code requires `evacol.core`. Two more namespaces
are optional. `evacol.simd` turns on
[WebAssembly SIMD](simd.md#enabling), and `evacol.live`
connects queries to [re-frame2 subscriptions](re-frame2.md#adapter).
