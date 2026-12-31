# How EvaCol is tested: checked examples, cross-checks and browser suites

EvaCol is checked in five ways. The `clojure` code blocks on the
pages listed in
[scripts/tutorial.mjs](https://github.com/day8/evacol/blob/main/scripts/tutorial.mjs)
are run, and each printed result is compared with the real one. The
examples on `datascript-benchmarks.md` and `start.md` are not run by
that script. Those of `re-frame2.md` and the four pages `live-*.md`
need re-frame2, and [the integration check](#live-pages) runs them.
The storage
and query engine are compared
with simple reference models. Query results are compared with
DataScript's. The re-frame2 integration is run against the re-frame2
sources. The built site and the playground are driven in a browser.

A further check, for maintainers, confirms that the embedded
WebAssembly module matches its C source. CI runs every check in the
table below on each push and pull request, and the site is published
only from a run on `main` in which they all pass. The commands run
from the repository root after the [setup](start.md#run-the-examples).
The browser checks also need Chromium, which
`npx playwright install chromium` installs.

| What is checked | Command | Also needs |
| --- | --- | --- |
| Documentation examples | `npm run tutorial` | |
| Engine against reference models | `npm test`, `npm run test:release` | |
| Query results against DataScript | `npm test`, `npm run test:datascript` | Chromium for the second |
| re-frame2 integration, and the examples of the pages on live queries | `npm run test:integration` | The re-frame2 core sources |
| Playground | `npm run build`, then `npm run test:browser` | Chromium |
| Built site | `npm run site`, then `npm run test:site` | Chromium and uv |
| Embedded WebAssembly | `node wasm/build.mjs --check` | Clang and LLD 23 |

## Documentation examples { #documentation-examples }

Every `clojure` code block on a checked page is run, and each value
written after [`;; =>`](start.md#reading-the-examples) is compared
with the value the code returns. A page that shows a wrong result
fails the check.

```sh
npm run tutorial
```

The command runs `scripts/tutorial.mjs`, which turns each page named
in its list into a ClojureScript namespace. It then compiles those
namespaces and runs them in Node.

* **Which fences run.** Only a fence tagged `clojure` that is written
  with three backticks at the left margin. A fence that is not run
  says so by its tag: `edn` for data, `text` for a figure, printed
  output or code that is not meant to run, `sh` or `powershell` for a
  command.
* **Each page is one session.** The `clojure` fences of a page are
  joined from top to bottom into one namespace, so a later block can
  use what an earlier one defined. A `(require '[…])` on a line of its
  own moves into the namespace declaration. A name defined on one page
  is not visible on another.
* **How a `;; =>` line is compared.** The line ends one example. The
  forms since the previous example in the same fence are evaluated in
  order, and the value of the last one is compared with the text after
  `;; =>`, read as quoted data. The comparison is ClojureScript `=`,
  so a set or a map matches whatever order it is printed in. The
  expected value has to fit on that one line.
* **Other forms run for their effect.** Forms with no `;; =>` after
  them in their fence, such as a closing `def`, are evaluated and not
  compared.

A passing example prints its page, line and value, and the run ends
with a `PASS` line that counts the examples and the pages. A mismatch
stops the run and reports the page, the line, the expected value and
the actual one. An example that throws is reported with its page and
line. The script also rejects an unclosed fence, a `;; =>` with no
expression or no expected value, and a listed page that has no
`;; =>` at all.

The script refuses, with the page and the line, what it would
otherwise skip without a word:

* **A fence of code that it would not read.** A `clojure` fence that
  is indented, as in a list item or a callout, that stands in a
  quotation or that is written with more than three backticks, and a
  fence whose tag is another spelling of Clojure, such as `clj` or
  `cljs`. A block of code that folds is written
  `<details markdown="1">` with its fences at the margin.
* **A fence that does not say what it is.** A fence with no tag or
  with a tag that is not among those above, and any fence written
  with `~~~`. A fence that is not run may be indented.
* **A value that it would not compare.** A value after `;; =>` in a
  fence that is not run, or outside every fence, as in an indented
  block or in `<pre>`. A comment in a fence that is run which holds
  `=>` and is not written `;; =>`. A form that begins with `(` at the
  left margin of an `edn` fence.
* **A page that nothing runs.** The pages that are in no list of
  pages that are run are held to the same rules, and such a page holds
  no fence of Clojure. The script's table of exceptions names
  `datascript-benchmarks.md`, `start.md` and this page, each with the
  number of such fences it holds and the reason that nothing runs
  them, and a page with another number fails. A page that is listed
  twice fails too.

All the pages run in one Node process. A setting that is global to
the process, such as the [SIMD switch](simd.md#enabling), carries over
from one page to the pages that run after it.

The check establishes that the examples return the values shown, in a
development build under Node. It does not cover the fences of Clojure
that the script's table excuses, a fence tagged as not run, or code
outside a fence that shows no value after `;; =>`. Code that needs
re-frame2 cannot run here. The
[integration check](#live-pages) runs the pages on live queries and
compares the values they show in the same way. The check compares
values only. A statement in prose, a timing or a published benchmark figure
is compared with nothing. The benchmark tables have one narrower
check: `npm run docs:datascript -- --check` fails when the
[DataScript comparison](datascript-benchmarks.md) page is out of step
with the recorded results.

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

* **Storage.** The
  [storage tests](https://github.com/day8/evacol/blob/main/test/evacol/storage_test.cljs)
  check typed round trips, dictionary widths, runs of consecutive
  entity IDs, numeric comparisons, block sharing across branches and
  retained parents. A deterministic test compares transactions with a
  plain set of pairs, both with and without a
  [reverse index](indexes.md#reverse-index). The
  [removal tests](https://github.com/day8/evacol/blob/main/test/evacol/trim_test.cljs)
  take rows out of blocks of numbers, keywords and strings, of one
  value and of many, and pin
  [which arrays the shorter block shares](block-reuse.md#removals): the
  dictionary while every entry is in use, and for strings while one
  repeats. Generated removals at three block sizes are compared with
  a plain set of facts. The
  [block tests](https://github.com/day8/evacol/blob/main/test/evacol/blocks_test.cljs)
  run generated transactions over every stored type at three block
  sizes, and at two of them with the SIMD kernels on as well. After
  each transaction they
  ask every reader of storage, and the queries that one column
  answers, and compare each answer with one worked out from a plain
  map of the facts. Among those queries are a count, a least and a
  greatest of a column that holds both `0` and `-0`, and a value
  compared twice, as a range is. Every earlier database is asked
  again at the end. The same tests pin when two tables are equal, that
  a table hashed before an edit has a hash of its own after it, that
  a count for each value comes in the same order beside two
  comparisons as beside one, and that no typed array can be reached
  from a database value or from the rows it hands out.
* **Writes to many-valued attributes.** The
  [many-valued tests](https://github.com/day8/evacol/blob/main/test/evacol/many_valued_test.cljs)
  run a seeded stream of transactions beside a plain model, a map
  from each entity to its values. The stream writes eleven many-valued
  attributes of every type, with and without a
  [reverse index](indexes.md#reverse-index), in every form: `:db/add`,
  `:db/retract`, a map with one value or with a collection, a
  retracted attribute, a retracted entity, lookup refs, temporary IDs
  and upserts. It adds a value that is present, retracts one that is
  absent, and writes one value twice in a transaction. Two entities
  hold more values than a block, in blocks of 16, 512 and 4,096 rows.
  After each transaction the report, `d/datoms`, `d/pull`, two views,
  two derived attributes and two live queries must agree with the
  model, each table must count the bytes that its arrays hold, and
  databases kept along the way must still show what they showed. The
  values of an entity [have no order](transactions.md#assertion) that
  a caller may rely on. The engine stores them in one all the same,
  and the model predicts it from the order in which the report lists
  the new values. That order it predicts too, for up to eight changes
  of an attribute that are not references given as temporary IDs, so
  a write that moved a value would fail. Some values share a hash,
  and the stream writes them together, so that the order among them
  is predicted too. A second test reads no clock. It counts the values
  that a transaction puts into a set and the rows that it packs again.
  For a transaction that adds one value or three to an entity with
  20,000 values, or retracts one, that count must stay under 64, where
  making the set or packing the block counts 20,000 or more. The test
  names the writes that do: one to a block of keywords or of values of
  type `:any`, and a transaction that both adds a value and retracts
  another. The search of the entity's rows is not in this count. Two
  more tests count it. A transaction of 320 writes to one entity
  [searches its values](block-reuse.md#many-values) eight times where the
  entity has a block of numbers or of distinct strings to itself, and
  once where the values lie behind a dictionary or the entity shares
  its block, and then reads them into a set. So does a transaction
  made only of retractions of values that the entity lacks. A
  transaction that adds 300 values to an indexed attribute searches
  not at all, though another entity has every one of them. An entity
  with eight values is read as a set and searched not at all, and one
  with nine is searched once. A transaction that gives an entity a
  value and takes another away must report the one that went first. A
  value that two entities of one block share must be found among the
  rows of the entity that is written. A table of one entity with many
  values that was hashed and then written to must have a hash of its
  own, whichever way the write took through storage.
* **SIMD.** The
  [SIMD tests](https://github.com/day8/evacol/blob/main/test/evacol/simd_test.cljs)
  compare the scalar path and the WebAssembly path with elementwise
  predicates, over subarrays, signed limits, tails, chunk boundaries and
  retained results. A scan must use the module's loops only while it is
  loaded. Under Node the WebAssembly module is required to load, so a
  fallback to the scalar path cannot silently replace the SIMD checks.
* **Generated histories.** The
  [property tests](https://github.com/day8/evacol/blob/main/test/evacol/properties_test.cljs)
  maintain an independent model of ordinary entity maps. Each branch
  checks the facts, the results, the signed changes, the retained
  parent database and the reuse of an unchanged result's identity.
* **Inputs and disjunction.** The
  [input tests](https://github.com/day8/evacol/blob/main/test/evacol/inputs_test.cljs)
  and the
  [disjunction tests](https://github.com/day8/evacol/blob/main/test/evacol/or_test.cljs)
  run every binding shape and every kind of branch as a fresh query
  and as a view, and pin the message of each form that is refused.
  Every kind of ClojureScript collection and sequence is passed as an
  argument and must come back from a snapshot as a vector. A symbol
  that begins with `?` inside a stored vector must stay a constant
  inside an `or-join`, and a chain of `or-join` clauses whose local
  variables have many values each must answer as its view does. An
  `or-join` that lists nothing is checked against queries that hold
  no `or-join`: beside other clauses, nested in a branch and inside
  another of its kind, fresh and as a view through 150 transactions.
  Each view is followed through a list of transactions: after every
  one it must equal its query run fresh, and the change it reported
  must be exactly the difference from its result before. Two
  generated histories add an answer that uses neither feature. A
  query with a collection input must equal the union of the same
  query run with each element as a scalar input, and a query with an
  `or` must equal the union of the queries that take one branch from
  each `or`. The first of these is also checked for collections of 1
  to 130 elements over a numeric, a string, a keyword and an indexed
  column, so that each size on either side of every
  [limit of the per-element strategy](execution-reference.md#collection-input-runs) is
  covered.
* **Rules.** The
  [rule tests](https://github.com/day8/evacol/blob/main/test/evacol/rules_test.cljs)
  write 58 queries twice, once with calls to
  [rules](query-rules.md#rules) and once with the clauses written out,
  and the two must return the same rows. Each pair is registered as
  two views and followed through 150 transactions. After every one
  the view with rules must equal its query run fresh and the view
  written out, and the two views must report the same change. The
  history ends in a snapshot and a restore, which must keep the rules
  of each view. A query that calls rules of one definition must
  compile to the steps of its clauses, a query that calls a rule of
  several must compile to the steps of the `or-join` written out, and
  a variable that belongs to a rule must not multiply a count or a
  sum. Other tests pin the
  message of each form that is refused, a recursive rule and the path
  it takes among them, and the rule that an error names. A chain of
  rules is called at the greatest depth allowed and one deeper, and a
  tower of rules of two definitions at the most calls allowed and
  past it. Further tests check that the steps kept for a query are
  used again only with the rules they were compiled with, that a set
  of rules is read once, and that rules built with `cons` over an
  array are read on every call.
* **Optional values and pulled columns.** The
  [optional-value tests](https://github.com/day8/evacol/blob/main/test/evacol/optional_test.cljs)
  run [`get-else`](query-absence.md#get-else) and
  [`missing?`](query-absence.md#missing) with every kind of default, entity
  and output, inside the branches of an `or`, under collection inputs
  and through a derived attribute, and pin the message of each form
  that is refused. The
  [pulled-column tests](https://github.com/day8/evacol/blob/main/test/evacol/pulled_test.cljs)
  compare each row of a query that holds a
  [pull expression](query-pull.md#pull-in-find) with `d/pull` of the same
  entity, for flat, nested, reverse and recursive patterns. In both
  files each view is followed through a list of transactions, as the
  views of inputs and disjunction are. Generated histories of 30
  transactions from 40 seeds add entities by temporary ID and by
  upsert, retract entities, and change facts one and two references
  away from the pulled entity. After the last transaction, what each
  view with a pulled column keeps must equal what the same view keeps
  when it is registered on the final database, so a map or an index
  entry that should have been forgotten fails the test. A view that
  pulled every map again in every transaction would pass all of that,
  so one test reads the number of entities pulled from the
  transaction report: one for an entity's own attribute, one for each
  map that shows a shared entity, none for a row that leaves, and none
  for an unrelated attribute under a pattern with a reverse reference.
  A stored `false` is checked as a value on each path that reads a
  `get-else`, and a chain of 20,000 references is checked to be
  refused by name in a row. The
  [pull tests](https://github.com/day8/evacol/blob/main/test/evacol/pull_test.cljs)
  follow a chain of 20,000 entities to its end by a loop, with `d/pull`
  and with `d/pull-many`: along a single-valued reference, a
  many-valued one and a reference read backwards, and below an entity
  with eight, nine and twelve targets, since a set of more than eight
  maps hashes them. A fresh query is checked to return the same map
  in the scalar, the collection and the tuple form and in rows with an
  order or a limit, and to refuse it by name in a set of rows, as a
  view does in every form. Two maps of nine keys in one set, each
  above such a chain of its own, are checked to be refused by name.
  Other tests
  check that an unchanged row is the same object after another row
  changed, and that a pattern with `*` follows a derived attribute
  that is registered or dropped later.
* **The forms of a result.** The
  [form tests](https://github.com/day8/evacol/blob/main/test/evacol/shape_test.cljs)
  register 21 queries in the
  [collection, tuple and scalar forms](query-forms.md#find-forms) and as
  maps, each beside the same query in plain rows. Through 40 random
  transactions from each of 24 seeds, the value a view shows must be
  made of that view's rows, and so must a fresh query. A view whose
  rows did not change must show the identical value, and a tuple or
  a scalar view must go on showing its row while that row is in the
  result. The histories pass through a snapshot and a restore. Other
  tests pin the message of each form that is refused, and check that a
  fresh collection of maps returns a chain of 20,000 references that
  a row would refuse.
* **Transitive closure.** The
  [closure tests](https://github.com/day8/evacol/blob/main/test/evacol/closure_test.cljs)
  compare with fresh breadth-first searches. They include a cycle that
  loses its only link from outside and pairs that are reachable by
  more than one path.
* **Order and windows.** The
  [stage tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_test.cljs)
  take the stage that keeps rows in order on its own, with no
  database. They check that one order holds over values of every
  type, with `=` values level and no others, and they compare a fresh
  window with a plain sort at sizes on either side of the point where
  [selection gives way to a sort](execution-results.md#windows). Then they
  apply generated changes of rows, a few rows at a time and hundreds
  at a time, to windows at the start of the order, far into it, past
  its end and with no limit. After each change the window must equal
  a plain sort of all the rows cut to the window, the rows reported
  must be the difference of the two windows, an unchanged window must
  be the same vector and a row that stays the same object. One test
  makes many states from one state and checks that the first is as it
  was. The
  [view tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_views_test.cljs)
  run fifteen queries with [`:order-by`, `:limit` or
  `:offset`](query-order.md#order-and-limit) as views, registered before
  the data, after it and midway, through 600 generated transactions.
  The queries order by variables and by aggregates, and include pulled
  columns, an `or`, a collection input, a `get-else`, and a limit and
  an offset given as inputs. After each transaction every view must
  equal its query run fresh and a sort of the unordered query written
  in the test. Other tests check that a view of pulled maps keeps maps
  for the entities of its window alone, pin the message of each form
  that is refused, restore a snapshot, and follow three live queries.
  One more sorts DataScript's unordered rows in the test and requires
  the same vector. The
  [form tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_forms_test.cljs)
  run seventeen queries that join an order to a
  [form of `:find`](query-order.md#ordered-forms): maps under `:keys`,
  `:strs` and `:syms`, collections, tuples and scalars, with pulled
  maps, an offset, a rule and a limit given as an input. As views,
  through 400 generated transactions, each must equal its query run
  fresh and the plain rows sorted and cut in the test. As live
  queries they follow 60 transactions each and must be built once. In
  both, a map that stays in a window must be the same object.
* **Aggregates.** The
  [aggregation tests](https://github.com/day8/evacol/blob/main/test/evacol/project_test.cljs)
  compare incremental and full group results across every transition
  of a small set.
* **Every kind of view on one database.** The
  [differential test](https://github.com/day8/evacol/blob/main/test/evacol/differential_test.cljs)
  registers 71 views on one database: filters, joins through
  arrangements and reverse indexes, negation, `or`, `get-else`,
  collection inputs, rules, aggregates, value counts, views that read
  views, pulled columns, the forms of `:find`, and orders with and
  without a window. It applies 130 generated transactions from each
  of three seeds, each seed at a block size of its own. A transaction
  adds, replaces
  and retracts facts and retracts entities. One step in five applies
  two transactions to the same value, so the history branches, and
  some steps go back to an older value. After every transaction
  each view must equal its query run fresh, the change it reported
  must be the difference from its result before, and a view whose
  result did not change must show the same object. Live queries of
  the same queries read some values and skip others, close and open
  again, and must agree with the fresh query whenever they read.
  Values saved along the way must be unchanged at the end, and a
  snapshot must restore the same facts and the same views. The
  [step tests](https://github.com/day8/evacol/blob/main/test/evacol/flow_test.cljs)
  pin [`:stage-deltas`](differential.md#stage-deltas) in each case
  where one step can produce the same binding twice: a wildcard
  while only one input of its step changes, a variable that is
  dropped, both inputs of a join changing in one transaction, and
  two branches of an `or`. Two more pin the count of the last step:
  where it passes on exactly what `:find` shows, so that the
  projection adds the equal rows, and where `:with` keeps a variable
  that `:find` does not show, so that the step adds for itself. The
  fresh query would not show a mistake in any of these, because the
  result is the same whether or not equal bindings were added
  together before the next step.
* **Live queries through a stream of events.** The
  [stream test](https://github.com/day8/evacol/blob/main/test/evacol/live_stream_test.cljs)
  keeps fourteen reactions over ten queries through 700 generated
  events from each of two seeds. An event is a transaction, a return
  to an older database, a transaction on an older one, a restored
  snapshot, a reaction closed or opened, other arguments for a
  reaction, a read with no database, or a call outside any reaction.
  Some reactions read every database and some one in several, and one
  falls further behind than
  [a reader can catch up](live-cost.md#catch-up-limits). Two are
  composite handlers. Every read must equal its queries run fresh,
  and a result equal to the one before must be the same object. The
  test also keeps a record of the stream: for each read the result,
  whether it was the same object and what `live/status` reported, and
  for each event which recent databases had readers and which had a
  shared arrangement. The record is fixed, so a change to a count or
  to the moment a reader lets go shows even where every result is
  still right. Two numbers fix it. One covers what the live query
  decides. The other covers `:last-work` and the size of each
  arrangement, which the view's steps decide, so a failure says whose
  part moved.
* **Fresh queries and views.** A fresh query and a
  [materialised view](views.md) are evaluated by different code. The
  tests require both to return the same rows for the same query, which
  checks each against the other. The two share the query compiler,
  the row matcher, the [access-path](execution-paths.md#access-paths) lookup
  and the storage layer, so this comparison does not test those.
* **Growth of a fresh query.** The
  [growth tests](https://github.com/day8/evacol/blob/main/test/evacol/growth_test.cljs)
  run eighteen queries that send the many rows of one step into a step
  of another kind, over columns in blocks of 512 rows and again in
  blocks of 4,096, where a column with one value for each entity is a
  single block. The many rows come from a first clause, from
  a cardinality-many attribute, or from a later clause that reads a
  reverse index. While a query runs they count how often the
  first item is taken off an array of more than 1,024 items, which is
  how a step that held its rows back would hand them on, and the count
  must be zero. The same count is taken while the rows of `d/datoms`
  are walked as a sequence, over a column in one block and over one
  entity with 30,000 values. A second test counts the rows that five
  negations compare with their bindings. One row that fits settles a
  binding, so a negation must not read the rows after it. Neither test
  reads a clock.
* **What a plan keeps.** The
  [retention tests](https://github.com/day8/evacol/blob/main/test/evacol/retention_test.cljs)
  hold what an application holds: a query vector, a later database
  with a view in it, a subscription to a live query. For seventeen
  queries they drop the database that the plan was compiled against,
  force a collection and ask a weak reference whether that database is
  gone. A live query must still hold the database it last read. A
  second test takes five live queries through a thousand transactions,
  one of them closed on the way and one reading every fifth database,
  and requires that only the last database is still reachable. Both
  tests take their collector from Node while they run and fail where
  there is none.
* **A plan that is used again.** The
  [plan reuse tests](https://github.com/day8/evacol/blob/main/test/evacol/plan_reuse_test.cljs)
  call each of 47 queries 24 times, with inputs that change their
  value and their kind between calls. A fixed seed draws them from
  entity IDs, strings, keywords, numbers, booleans, `nil`,
  collections, values that the data does not hold and values that are
  refused, and three databases of two schemas take the calls in turn.
  Each call is made through one query object and through a new equal
  vector. Both must give what the same call gives when the query is
  compiled for it: the same result of the same type, or the same
  refusal in the same words. The queries cover every form of `:find`,
  aggregates, `not`, `or`, `or-join`, `get-else`, `missing?`,
  expressions, rules, pulls, an order with a limit and an offset, and
  collection, relation and tuple inputs. Further tests count how often
  a query is compiled when its inputs change, run six queries that
  hold a list where a vector belongs after and before the query they
  equal, compile more queries than are remembered by value and count
  which are still found, and check that a query built once leaves no
  plan and that a refused query takes the place of none. The retention
  tests drop a literal query, a query found by its value, a query
  called with a hundred arguments and queries given collections of
  5,000 items. The database, the result and the
  collections must all be gone, and the query of a kept plan must go
  when more queries than are kept have followed it.

These tests run in Node. Their generated histories come from fixed
seeds, so every run repeats the same cases, and a pass says nothing
about a history that was not generated.

### A longer branching history { #branching-history }

The generated history can be lengthened without recompiling. The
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

The
[reference test](https://github.com/day8/evacol/blob/main/test/evacol/datascript_test.cljs)
is part of `npm test`. It uses DataScript 1.8.1 from npm, translating
keyword attributes to the JavaScript API's strings. For each of 65
database states it compares six results from DataScript with both a
fresh query and a materialised view. The cases cover grouping, a
numeric predicate, reference traversal, a self-join, negation and
`:with`. That is 390 comparisons across six query shapes. A second
history of 97 database states compares 24 more queries in the same
three ways. They take collection, tuple and relation
[inputs](query-inputs.md#inputs) or use [`or`](query-or.md#or) and
[`or-join`](query-or.md#or-join), several with aggregates, and a
further check pins the
[forms that only one library accepts](datascript.md#inputs-and-or).
A third history of 97 database states compares 20 queries that use
`get-else`, `missing?` or a pull expression in `:find`, alone and
beside aggregates, `:with`, `or` and collection inputs. DataScript's
pattern names `:db/id` at every level and its vectors are read as
sets. A further check pins the
[cases where the two part](datascript.md#optional-values).
A fourth history of 98 database states compares 17 queries in the
[collection, tuple and scalar forms](query-forms.md#find-forms) and with
`:keys`, `:strs` and `:syms`, over aggregates, pull expressions,
`or`, collection inputs and `get-else`. A collection is compared as
a count of each value, and each tuple and scalar query matches one
row at most, so both libraries have one answer to give. A further
check pins the
[cases where the two part](datascript.md#find-forms).
A fifth history of 97 database states compares 25 queries that call
[rules](query-rules.md#rules), with the same rules given to DataScript:
rules of one definition and of several, rules that call rules,
constants and `_` as arguments, and calls inside `or`, `or-join`
and `not`, beside aggregates and inputs. A further check pins the
[cases where the two part](datascript.md#rules).
Separate
checks record the [differences](datascript.md#shared-names) for
selected pulls, references, missing IDs and undeclared attributes,
and the [differences in a nested pull](datascript.md#nested-pull).
Seven transactions that create entities, from maps with no ID and from
[temporary IDs](new-entities.md#temporary-ids), are applied to both
libraries. After each one the IDs reported and every stored fact must
agree. A last check pins the
[cases where the two part](datascript.md#temporary-ids): a new entity
with no facts, an explicit ID that meets an allocated one, a reference
above every entity ID and a string as a temporary ID.

[Lookup refs](lookup-refs.md#lookup-refs) and
[upserts](lookup-refs.md#upsert) are compared on 6,000 random transactions.
Each is a handful of edits over three people that mixes entity maps,
temporary IDs, lookup refs, upsert values and retractions. The two
libraries must leave the same facts and report the same temporary IDs,
or both refuse the transaction. New entities may be numbered in a
different order. A transaction that only one library refuses must be
one of the [documented differences](datascript.md#lookup-refs), and a
further check pins each of those differences with a transaction of
its own. The additions of the same random transactions are also
loaded into an empty database twice, by the
[loader](saving.md#load-an-initial-batch) and by the ordered path, and
the two results must agree.

`npm run test:datascript` checks the native ClojureScript APIs in
Chromium. The
[browser suite](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/verify.cljs)
compares both libraries with explicit answers for 12 small cases. It
also exercises a regression adapted from DataScript issue 373, which
checks EvaCol's original 4,096 indexed values after changes on two
independent branches. Twelve [nested pull](pull-references.md#nested) patterns
run in both libraries on 40 people: references followed forwards and
backwards, several levels deep, and recursion along references that
have no cycle. DataScript's vectors are compared as sets, and its
pattern names `:db/id` at every level, since EvaCol always returns
it. Six transactions that create entities also run in both libraries,
the first of them 40 people who refer to each other by temporary IDs.
The IDs reported and all stored facts must agree after each, and
EvaCol's loader of an empty database must allocate as its ordered
transaction does. Five transactions of lookup refs and upserts run in
both libraries on 40 people who each have a unique email address. The
temporary IDs and the stored facts must agree after each, and so must
pulls by lookup ref and the transactions that both libraries refuse.
Twenty-one queries with `get-else`, `missing?` or a pull expression
run on the same 40 people through 60 transactions. After each one
DataScript's answer, a fresh EvaCol query and a materialised view
must agree. One of the queries takes its pull pattern as an input,
which DataScript's JavaScript API cannot be given.

A separate history in the browser suite runs 20 queries on an initial
database and 48 transactions, branching from an earlier database every
fifth transaction. Five of the queries take a collection or a relation
input or use `or` and `or-join`, and three call rules. Each transaction gets three answers. DataScript
runs the query, EvaCol runs it on a database with no views, and
EvaCol reads it from a materialised view. The suite checks the exact
added and removed rows against the difference between the two
DataScript answers, then rereads the parent and ultimately every saved
database. The same command checks the
[benchmark workloads](datascript-benchmarks.md#run-the-comparison)
without collecting timings.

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
by the behaviours it checked, and then runs
[the examples of the pages on live queries](#live-pages). Shadow may
warn that the child project
has no local compiler. The command uses the root installation and
writes to `integration/.shadow-cljs`.

The integration project has its own database of two employees. The
[pay example](https://github.com/day8/evacol/blob/main/integration/src/example/smoke.cljs)
moves Maya over the threshold, raises her salary again without
changing membership, repeats a no-op, undoes an edit and branches. A
subscription in the scalar form follows the same edits as a bare
count.
Invalid pay in the second row of a batch leaves both the current
database and the one kept for undo intact. A further 24 edits check
the count and the membership together. A subscription with
[an order and a limit](live-lists.md#sorted-pages) shows two pages of
maps, which must follow a raise and stay identical when no edit
reaches them. The example ends with
[a list sorted in a subscription](live-lists.md#ordering): a
subscription sorts the rows of a live query and takes a page, a second
live query pulls the maps of that page, and a raise off the page must
leave those maps identical.

The
[lifecycle checks](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
verify sharing, disposal, one-shot reads, watches, argument and frame
isolation, skipped edits, dependent subscriptions and frame
destruction. They also check that a subsequent transaction finds no
live reader after release.

The check uses the plain-atom adapter, and CI runs it against one
pinned revision of re-frame2. It does not establish how a UI adapter
mounts and unmounts components. An application has to verify that with
its own adapter.

### The examples of the pages on live queries { #live-pages }

The pages of the group [re-frame2](re-frame2.md) need re-frame2, so
`npm run tutorial` cannot run their examples.
`npm run test:integration` runs them, after the checks above.
[scripts/live-pages.mjs](https://github.com/day8/evacol/blob/main/scripts/live-pages.mjs)
reads the `cljs` code blocks of each page as the page tells a reader
to type them into [the REPL of this project](#integration-repl).

* **The project's forms are compared and not run.** The `ns` form,
  each function and each registration that a page shows is compared
  with the form of the same name in
  [team.cljs](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs),
  or in
  [fanout.cljs](https://github.com/day8/evacol/blob/main/integration/src/example/fanout.cljs)
  for a registration that the first file does not have. A page may
  leave out comments, `^:private` and the docstring of `ns`. Any other
  difference fails the check. A `def` that the file also defines, such
  as `rules`, is compared in the same way, and is run as well, because
  a reader types it.
* **Every other form is run, in the order of the page.** A keyword
  written `::earners` is read as `::team/earners`. Each page is a
  namespace and a frame of its own, with the wrapped plain-atom
  adapter installed.
* **Each printed result is compared with the real one**, by the
  comparison that the tutorial uses. A set or a map is compared as a
  value, so the order in which its elements are printed is not
  checked.

A result that differs stops the run with the page, the line, the form
and the two values. A form that differs from the project's stops it
before anything is compiled, with the page's version and the file's
where they part. A run with no fault ends with `PASS` and the number
of examples.

Nothing else checks these pages, so the check refuses what it would
otherwise pass over without a word. Each of these stops it before
anything is compiled, with the page and the line:

* **A fence of code that it would not read.** It reads a fence that is
  written with three backticks at the left margin and tagged exactly
  `cljs`. A `cljs` fence that is indented or in a quotation is
  refused, and so is one whose tag holds `clj` or `clojure` and is
  anything but `cljs`, such as `clojure` or `cljs title="…"`. A fence
  that is not code of the page takes one of the tags of
  [a fence that is not run](#documentation-examples) and is not read.
  A fence with any other tag, or with none, is refused, and so is any
  fence written with `~~~`.
* **A value that it would not compare.** A value is written after
  `;; =>`. A comment in a fence of code that holds `=>` in any other
  form, such as `; =>`, is refused, and so is a value after `;; =>`
  in a fence that is not read or outside every fence.
* **A typed form that registers.** A form that is run is refused when
  it holds a symbol whose name begins `reg-`, under any alias and at
  any depth. It would put its handler in place of the project's for
  the rest of the run.

The check covers the five pages of its list, which is in
`scripts/lesson-check.mjs` beside what the two checks share. Like the
tutorial, it compares values only: a statement in prose or a timing is
compared with nothing.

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

The playground, the built site and three small application bundles
each have a check that drives Chromium through Playwright. Each of the
three runs without network access and fails on a page error.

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

The site check needs the built site, and building it needs
[uv](https://docs.astral.sh/uv/getting-started/installation/) to run
the pinned version of Zensical.

```sh
npm run site
npx playwright install chromium
npm run test:site
```

[The site check](https://github.com/day8/evacol/blob/main/scripts/test-site.mjs)
serves the files in `out/site` under the path the site is published
at, without contacting the live site. It loads every page with its
icon and images, and requires every internal link to reach an existing
page and anchor. It works the editable queries and the index-order
selector, follows the redirects from retired URLs, opens the
playground and the benchmark explorer, steps through both animated
explainers, confirms that every page is in the sidebar and runs one
search.

Before it opens the browser, the site check measures every page, and a
page of more than 300 lines, or of more than six sections that begin
`##`, fails it with the page, the count and the ceiling, because a
page that long should become two. A page that is looked up and not
read through, such as a reference, has no ceiling. A page that is over
the ceiling and not yet divided is held to the number in the table,
for the lines or the sections that it is over. Both kinds are listed,
each with its reason, in the one table of
[scripts/page-size.mjs](https://github.com/day8/evacol/blob/main/scripts/page-size.mjs).

`npm run size` builds three advanced bundles of a small re-frame2 app.
Before printing their [sizes](measurements.md#browser-bundle-size), it
verifies the initial render and four edits in each build offline in
Chromium. It needs the re-frame2 sources, as the integration check
does.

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
