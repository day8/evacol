# How EvaCol is tested: the checks, their commands and what each one establishes

EvaCol is checked in five ways. The examples of the documentation are
run, and each printed result is compared with the real one. The
storage and query engine are compared with simple reference models.
Query results are compared with DataScript's. The re-frame2
integration is run against the re-frame2 sources. The built site and
the playground are driven in a browser.

A further check, for maintainers, confirms that the embedded
WebAssembly module matches its C source. CI runs every check in the
table below on each push and pull request, and the site is published
only from a run on `main` in which they all pass. The commands run
from the repository root after the [setup](start.md#run-the-examples).
The browser checks also need Chromium, which
`npx playwright install chromium` installs.

| What is checked | Command | Also needs |
| --- | --- | --- |
| [Documentation examples](test-docs.md#documentation-examples) | `npm run tutorial` | |
| [Benchmark tables against the recorded results](test-docs.md#benchmark-tables) | `npm run docs:datascript -- --check` | |
| [Engine against reference models](#storage-and-simd-tests) | `npm test`, `npm run test:release` | |
| [Query results against DataScript](#datascript-cross-checks) | `npm test`, `npm run test:datascript` | Chromium for the second |
| [re-frame2 integration](#re-frame2-integration), and [the examples of the pages on live queries](test-docs.md#live-pages) | `npm run test:integration` | The re-frame2 core sources |
| [Playground](#browser-checks) | `npm run build`, then `npm run test:browser` | Chromium |
| [Built site](test-docs.md#site-check) | `npm run site`, then `npm run test:site` | Chromium and uv |
| [Embedded WebAssembly](#rebuilding-the-wasm-module) | `node wasm/build.mjs --check` | Clang and LLD 23 |

[The tests by subject](test-library.md) says what the tests of each
subject run.

## Library tests against reference models { #storage-and-simd-tests }

The library tests compare the engine with reference models that use
none of its machinery: a plain set of `[entity value]` pairs, ordinary
entity maps, a breadth-first search and a test applied to one array
element at a time. The same edits go to the engine and to the model,
and the two must agree.

```sh
npm test
npm run test:release
```

`npm test` compiles the test namespaces under `test/` and runs them in
Node. `npm run test:release` runs the same assertions on the advanced
ClojureScript build.

The tests are described by subject, from storage and the SIMD kernels
through the kinds of clause, the forms of a result, views and live
queries to the reuse of a plan.
[The library tests, subject by subject](test-library.md#library-tests)
says what the tests of each subject run and what they compare the
engine with.

These tests run in Node. Their generated histories come from fixed
seeds, so every run repeats the same cases, and a pass says nothing
about a history that was not generated.

### A longer branching history { #branching-history }

The history that the
[property tests](https://github.com/day8/evacol/blob/main/test/evacol/properties_test.cljs)
generate can be lengthened without recompiling. The
default is 48 transactions for each of three fixed seeds. After
`npm run test:release`, the same compiled checks run with a longer
history when `EVACOL_HISTORY_STEPS` is set, to an integer of at
least 48. The example below runs 1,024 transactions per seed. In a
POSIX shell, run

```sh
EVACOL_HISTORY_STEPS=1024 node out/tests.js
```

In PowerShell, run

```powershell
$env:EVACOL_HISTORY_STEPS = '1024'
node out/tests.js
```

Every fifth transaction branches from an older database. The reference
model computes headcounts by name and tag, shared names, prefix
matches, payroll and joins from plain employee maps. The checks
compare each transaction's signed changes, view contents, fresh
queries and result identity, then read every earlier database again.
The history deliberately keeps the old states live, so memory
consumption grows with the number of transactions.

## DataScript cross-checks { #datascript-cross-checks }

Query results are compared with DataScript 1.8.1 in two suites. One
runs in Node against DataScript's published JavaScript package. The
other runs in Chromium against its native ClojureScript API. In both,
the same edits are applied to the two libraries, and each query must
return the same rows from DataScript, from a fresh EvaCol query and
from a materialised view.

```sh
npm test
npm run test:datascript
```

The suite in Node is one test file, which `npm test` runs with the
library tests. `npm run test:datascript` runs the suite in Chromium
and checks the
[benchmark workloads](datascript-benchmarks.md#run-the-comparison)
without collecting timings.

The queries that are compared cover grouping, `:with`, a numeric
predicate, reference traversal, a self-join, negation, inputs, `or`
and `or-join`, rules, `get-else`, `missing?`, pull expressions, nested
pulls and the forms of a result. The transactions cover new entities,
temporary IDs, lookup refs and upserts.
[The comparisons with DataScript, history by history](test-library.md#datascript-comparisons)
gives the queries and the transactions of each suite with their
counts, and links each case in which the two libraries part.

These checks cover the query shapes they name. They cannot establish
general DataScript compatibility.

## re-frame2 integration { #re-frame2-integration }

The integration check runs [live queries](re-frame2.md#live-query)
against the real re-frame2 subscription cache, in real frames, with
re-frame2's plain-atom adapter under Node. It verifies that
subscribers share one result, that the result advances when the
database changes and that the query is released with its last
subscriber.

```sh
npm ci
npm run test:integration
```

The command needs a `re-frame2` checkout beside this repository. It
reads the core sources from `../re-frame2/implementation/core/src`.
The compiler and React come from this repository's development
dependencies. The test prints `PASS re-frame2 subscriptions` followed
by the behaviours it checked. It runs once more in a build that sets
[`live-only`](live-cost.md#live-only), and that run's line ends
`with the build option live-only`. The command then runs
[the examples of the pages on live queries](test-docs.md#live-pages).
Shadow may warn that the child project
has no local compiler. The command uses the root installation and
writes to `integration/.shadow-cljs`.

[The examples of the integration project](test-library.md#integration-examples)
says what the pay example and the lifecycle checks of that project
run.

The check uses the plain-atom adapter, and CI runs it against one
pinned revision of re-frame2. It does not establish how a UI adapter
mounts and unmounts components. An application has to verify that with
its own adapter.

### Reproducing the pinned CI build { #pinned-ci-build }

This procedure is for maintainers who need the same re-frame2 sources
that CI uses. CI checks out
[the re-frame2 core source](https://github.com/day8/re-frame2/tree/a76a8945390131f82093c926c37f70f356d59feb/implementation/core/src)
at a fixed revision. A fresh checkout can reproduce this setup without
the rest of the re-frame2 implementation or its dependencies. In a
POSIX shell, start with an unused `integration/upstream` path.

```sh
npm ci
git init integration/upstream
git -C integration/upstream remote add origin https://github.com/day8/re-frame2.git
git -C integration/upstream sparse-checkout set --no-cone '/implementation/core/src/'
git -C integration/upstream fetch --depth=1 --filter=blob:none origin a76a8945390131f82093c926c37f70f356d59feb
git -C integration/upstream checkout --detach FETCH_HEAD
export REFRAME2_SRC=upstream/implementation/core/src
npm run test:integration
```

`REFRAME2_SRC` resolves relative to `integration/`. It can also be an
absolute path to the directory containing `re_frame/core.cljc`.

### A REPL in the integration project { #integration-repl }

The integration project's namespaces, such as `example.team`, are not
on the library's source path. A REPL that can load them starts from
`integration/`, with the same `REFRAME2_SRC` setting as the check.

```sh
cd integration
node ../node_modules/shadow-cljs/cli/runner.js node-repl
```

When the REPL prints `ready!`, the forms below load the example's
registrations and install the wrapped plain-atom adapter.

```cljs
(require '[example.team :as team])
(require '[re-frame.core :as rf])
(require '[re-frame.substrate.plain-atom :as plain])
(require '[evacol.live :as live])
(rf/init! (live/adapter plain/adapter))
```

## Browser checks { #browser-checks }

The playground, [the built site](test-docs.md#site-check) and three
small application bundles each have a check that drives Chromium
through Playwright. Each of the three checks runs without network
access and fails on a page error.

The playground check needs `npm run build`, which compiles the
release bundle and writes the single-file offline playground.

```sh
npm run build
npx playwright install chromium
npm run test:browser
```

[The browser check](https://github.com/day8/evacol/blob/main/scripts/browser.mjs)
exercises edits, cancellation, branches, undo and reset at two
viewport widths using the actual release bundle. At the narrow width
it loads the single-file offline playground and fails if that file
requests any other resource. At each state it uses the playground's
own verify button, which compares a fresh query with the view, and it
checks that the page does not scroll sideways. It also works the
string-column explorer and the filters of the offline benchmark
comparison page.

`npm run size` builds four advanced bundles of a small re-frame2 app.
Before printing their [sizes](measurements.md#browser-bundle-size), it
verifies the initial render and four edits in each build offline in
Chromium. It needs the re-frame2 sources, as the integration check
does. The fourth bundle is the live build compiled with
[`live-only`](live-cost.md#live-only). The command fails unless that
bundle is more than 10,000 bytes smaller than the live build, which
is how it knows that the option still leaves the fresh query engine
out.

CI also runs the Chromium benchmark, with `npm run bench:browser` and
`node scripts/bench-browser.mjs --consumers`. That run checks the
benchmark's answers. Its timings are informational.

Chromium is the only browser these checks use.

## Rebuilding the WebAssembly module { #rebuilding-the-wasm-module }

This procedure is for maintainers who change the C source of the SIMD
module. Normal development and tests only need the checked-in
ClojureScript.

The committed module is generated from
[select.c](https://github.com/day8/evacol/blob/main/wasm/select.c)
and embedded as base64 text in
`src/evacol/simd_bytes.cljs`. CI runs
`node wasm/build.mjs --check` with Clang and LLD 23 on Linux to verify
that the embedded bytes match the C source.

To regenerate, use Node 18 or newer and Clang with a matching
WebAssembly linker on PATH. The current bytes were generated with
Clang and LLD 23.1.8 on Linux. From the repository root run

```sh
node wasm/build.mjs
node wasm/build.mjs --check
```

The first command rewrites the embedded file. The second compares the
generated source to the committed file and changes nothing. Both
refuse a module that has imports. The script runs `clang-23` by
default. Set `CLANG` to the compiler executable to use another
installation. Different toolchains can emit different bytecode, so the
check can fail under another compiler version with the C source
unchanged.
