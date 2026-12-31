# Measured costs: queries, loading, edits, memory and bundle size { #measurements-and-bundle-size }

A fresh count over 65,536 employees with a salary predicate took
0.045 ms. Loading 12,288 facts about 4,096 people in one transaction
took 3.2 ms. With one [materialised view](views.md) active, 128 edits
in one transaction took between 0.5 ms and 1.0 ms. A database of
81,920 facts about 32,768 entities retained about 0.62 MiB. In a small
re-frame2 app, the database and a fresh query added 22,779 bytes
gzipped.

These figures come from EvaCol's own benchmarks, which measure the
library by itself.

**Measurement conditions.** The timings use
[b7ff9ff](https://github.com/day8/evacol/tree/b7ff9ff).
The app and playground sizes use
[7979f47](https://github.com/day8/evacol/tree/7979f47),
a later commit whose library also has nested pulls and ID allocation.
All runs used Windows, Intel Core Ultra 9 275HX, Chromium 147.0.7727.15
and Node 26.13.0. The timings were taken on 27 December 2026 and the
sizes on 28 December. Each timing is the median of five runs of its benchmark,
or of three for the storage benchmark. A run was repeated when a short
control benchmark, taken before and after it, showed the machine
running slower than usual. Timings are in milliseconds. Each benchmark
uses synthetic data and checks its answers outside the timer. The
timings exclude rendering. The figures describe synthetic data on one
machine. They do not predict the timings of an application, which
also depend on its data distribution, its target devices, browser
scheduling, compilation and garbage collection.

## Counts and page reads { #counts-and-page-reads }

A fresh count over 65,536 employees with a salary predicate took
0.045 ms in JavaScript and 0.021 ms with [SIMD](simd.md) enabled. Two
counts that use a count shortcut took 0.0033 ms and 0.0062 ms. A pull
of 40 records took 0.0052 ms for adjacent IDs and 0.0098 ms for
scattered ones.

| Fresh count | JavaScript | SIMD enabled |
|---|---:|---:|
| Salary test | 0.045 ms | 0.021 ms |
| Salary test with no matches | 0.041 ms | 0.020 ms |
| Salary test and membership in one team | 0.073 ms | 0.049 ms |
| Matching employees in each team | 0.438 ms | 0.356 ms |

The [consumer fixture](https://github.com/day8/evacol/blob/main/bench/perf.cljs) creates 65,536 employees, 16 distinct
team strings and 64 departments. Each employee has one department
reference. The benchmark fixtures have their own attribute names: the
team is a string under `:team` and the salary is `:pay`, where the
other pages use a keyword under `:dept` and call the salary `:salary`.
`d/q` [compiles each query once](execution.md#plan-reuse) and
reuses the steps for the other calls of a sample, so a timing covers
running the steps and constructing the result. The salary predicate
tests for at least 110,000. Every run checks the returned counts or
records.

Counting employees with both a team and a salary took **0.0033 ms**.
Counting employees in one region took **0.0062 ms**. Each uses a
[count shortcut](execution-shortcuts.md#count-shortcuts): the first reads how
many entities have each [field set](ea.md#field-sets), and the second,
written with the department pattern first, adds the sizes of 16
disjoint reverse-index entries.

| Pull salary and team for supplied IDs | Adjacent IDs | Scattered IDs |
|---|---:|---:|
| 40 records | 0.0052 ms | 0.0098 ms |
| 4,096 records | 0.43 ms | 0.61 ms |

The pull timings are for `d/pull-many` and include creating the vector
of maps. The caller has already selected the IDs.
[The pull reference](pull-reference.md#reading) describes how a scattered request is read.
The timing for 40 scattered records was taken again on 31 December
2026 at [cb4cf6c](https://github.com/day8/evacol/tree/cb4cf6c), the
commit from which a pull reads a table block by block for IDs in any
order. The commit before it took 0.0152 ms in the same run of five
alternating pairs.

Each run takes the median of five fresh page medians in Chromium, with
four warmups and 15 samples per page.
`node scripts/bench-browser.mjs --consumers`, run after
`npm run bench:browser`, checks one page. With the path of another
compatible compiled module as an extra argument, it runs five
alternating pairs.

## Loading facts { #loading-facts }

Loading 12,288 facts about 4,096 people into an empty database, in one
transaction, took about 3.2 ms, whether the facts were given as
`:db/add` edits or as entity maps. Both figures are Chromium medians.

| Input to `d/db-with` | Median |
| --- | ---: |
| 12,288 `:db/add` operations | 3.20 ms |
| 4,096 entity maps | 3.15 ms |

Each person has a team name, a distinct profile path and an integer
salary. Each sample starts with an empty database and one transaction
containing the same 12,288 facts. The time includes validation,
staging, packing the columns and publishing the database. Input
parsing, constructing the transaction and declaring the schema happen
outside the timer. No reverse index, view or live query needs
maintenance here. Appending to populated tables is a different
workload. [Loading an initial batch](saving.md#load-an-initial-batch)
describes the path this benchmark takes.

**Chromium sampling.** The browser benchmark uses four warmups and 15 timed
samples per operation per page. Chromium's timer steps in tenths of a
millisecond, so a sample repeats its operation until the sample lasts
at least 4 ms, and the time is divided by the number of calls. A run
is the median of five page medians from the current build in a paired
run, and the reported timings are medians of five runs.

## String searches { #string-searches }

Over 16 repeated team strings, an exact match and a prefix search each
took about 0.25 ms to return 1,024 IDs. Over 16,384 distinct profile
paths, a prefix search took 0.29 ms to return one ID, where an exact
match took 0.02 ms. A search that matched nothing took about 0.02 ms.

| Fresh query | IDs returned | Chromium median |
| --- | ---: | ---: |
| Exact team string | 1,024 | 0.244 ms |
| Team prefix `"team/0"` | 1,024 | 0.247 ms |
| Absent substring in team strings | 0 | 0.017 ms |
| Exact profile path | 1 | 0.022 ms |
| Profile prefix `"profile/7000"` | 1 | 0.288 ms |
| Absent profile path | 0 | 0.020 ms |

The read and edit benchmarks use 16,384 people, 16 equally frequent
team strings and 16,384 distinct profile paths. Neither string
attribute has a declared reverse index.

A team prefix is tested against the 16 strings in each block's
[dictionary](block-values.md#string-columns), and the scan
[skips the codes](execution-scans.md#dictionary-scans) when none of them
matches, while a profile prefix is tested against every path, even when
it returns only one ID. An exact match is the cheaper query when the
full path is known.

## Counting by value { #counting-by-value }

On 16,384 people, a fresh count of one team took 0.015 ms and a fresh
count of all 16 teams took 0.066 ms. Building a materialised view of
the 16 counts took 0.097 ms.

| Operation on 16,384 people | Chromium median |
| --- | ---: |
| Count the members of one team | 0.015 ms |
| Count people in each of 16 teams | 0.066 ms |
| Build a materialised view of the 16 counts | 0.097 ms |

Each of 32 blocks contains all 16 strings. The grouped view counts 16,384
byte codes and combines 512 block totals by string. It keeps 16 counts of
1,024 each. This [value-count form](maintain-aggregates.md#value-counts) of a
view applies because each entity and team pair is unique. A join can
produce several matches per person, so a query with one may need to
track distinct contributions.

The [grouped counts with a predicate](datascript-benchmarks.md#why-a-filter-changes-the-result)
in the DataScript comparison show what changes when the count covers
only employees earning at least $100,000 in each department. The two
benchmarks use different datasets and sampling methods.

## Editing a batch { #editing-a-batch }

With one materialised view active, 128 edits took between 0.5 ms and
1.0 ms as one transaction, and between 0.8 ms and 1.0 ms as 128
separate transactions. Building that view took **4.4 ms** in Chromium.

| Attribute changed | One transaction | 128 separate transactions |
| --- | ---: | ---: |
| Team | 1.00 ms | 1.00 ms |
| Salary | 0.54 ms | 0.96 ms |
| Profile path | 0.80 ms | 0.84 ms |

The view selects IDs from one team with salaries of at least 100,000.
Each timing covers all 128 edits, including publishing the new
databases and keeping the view current. The edits touch all 32 blocks.

Team and salary edits can affect the view's result. Profile paths are
independent of this view. The benchmark checks every edited value, the
unchanged parent database and agreement with a fresh query. Both
transaction patterns produce the same final facts here. A single batch
suits changes that belong together. Separate transactions suit readers
that need each intermediate state.

## Memory, load time and edit time as field sets and ID spacing vary { #directory-and-columns }

For 32,768 entities with four field sets, Chromium retained about
**0.62 MiB for the database**, including the integer columns. The same
two attributes on every entity retained 0.39 MiB with consecutive IDs
and 3.62 MiB with IDs 1,024 apart. The benchmark measures what a
database retains, and what loading and editing it cost, as the number
of field sets and the spacing of the entity IDs vary.

| Attributes per entity | Facts | Field sets | EV typed arrays | Retained | Load | 64 edits | Extra for history |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Same two | 65,536 | 1 | 256 KiB | 0.39 MiB | 31.3 ms | 1.5 ms | 458 KiB |
| Four field sets of one to four | 81,920 | 4 | 416 KiB | 0.62 MiB | 36.2 ms | 1.5 ms | 463 KiB |
| Same ten | 327,680 | 1 | 1,280 KiB | 1.49 MiB | 99.5 ms | 1.5 ms | 437 KiB |
| Varying subsets of ten | 164,006 | 1,023 | 961 KiB | 1.58 MiB | 68.2 ms | 2.7 ms | 485 KiB |
| Same two, IDs 1,024 apart | 65,536 | 1 | 512 KiB | 3.62 MiB | 47.1 ms | 1.5 ms | 522 KiB |

In a filled page with four field sets, the
[entity directory](ea.md#how-the-directory-stores-fields) uses one byte
per ID for the codes. Pages, their dictionaries of field sets, the
columns themselves and the rest of the database add to that.

The first four cases use consecutive entity IDs. Some columns omit
entities and need explicit offsets. The last case uses a sparse directory.
Adding 4,096 widely spaced IDs to the first case retained about 460 KiB
more. The cost of sparse extensions differs from the cost of loading a
sparse database from scratch.

The [storage fixture](https://github.com/day8/evacol/blob/main/bench/compact.cljs) changes one attribute on each of
64 entities in 64 separate transactions. It keeps the parent and all 64
children for the history measurement. Every initial pull is checked. The
fixture checks the edited entities in the earlier and the new databases
and compares the final database with the result of one batch. It also
measures that batch, changes to nearby IDs and a mix of additions and
value replacements separately.

`npm run bench:storage` runs these cases. The [runner](https://github.com/day8/evacol/blob/main/scripts/bench-storage.mjs)
uses three fresh pages per case. The [recorded page results](https://github.com/day8/evacol/blob/main/bench/directory-2026-12-27.csv)
hold three runs of it, nine pages for each case and build, from
headless Chromium 147.0.7727.15 on Windows, 27 December 2026.
Each edit timing is the median of 11 samples after three warmups, then
the median across pages. Load time is the median of three loads. After
a 2,048-entity warmup the runner requests garbage collection and measures
the difference in V8 heap and backing storage after loading, releasing
the input and requesting collection again. These are estimates of retained
memory. Peak loading memory and browser process overhead are excluded.

Against an earlier build that kept the directory as a map, the current
directory retains much less on dense IDs and more for sparse
additions. The map baseline retained 3.90 MiB for the case with four
field sets, where the current build retains 0.62 MiB. The history of
64 edits cost the two builds about the same, 455 KiB in the baseline
for that case, and so did the edits, at 1.6 ms. Extending the
two-attribute database with sparse IDs took 203 KiB in the map
baseline, less than half of what it takes now. The initial saving on
dense data comes with a cost for outliers. How much that cost matters
depends on how many widely spaced IDs an application adds.

The recorded baseline uses the library at `adf50a8` with the current
fixture. A paired comparison compiles the same benchmark fixture
against both versions of the library. The first `out/compact/main.js`
is saved under a different name and passed to the second run with
`npm run bench:storage -- --baseline out/before.js`. Both builds use
the same input. Build order alternates across passes.

## Memory for undo { #memory-for-undo }

Keeping every database of an edit history retains
[the block that each edit copied](block-updates.md#updating), not a copy of
the column for each edit. With the parent and all 128 results kept, the
salary column retained 327,680 typed bytes, against 65,536 for one
database.

| Attribute | One database, typed bytes | Two databases, typed bytes | 129 databases, typed bytes | String slots in 129 databases |
| --- | ---: | ---: | ---: | ---: |
| Team | 16,384 | 32,768 | 81,920 | 512 |
| Profile path | 0 | 0 | 0 | 81,920 |
| Salary | 65,536 | 131,072 | 327,680 | 0 |

The browser benchmark counts shared typed arrays once with
`d/retained-info`. [Block updates](block-updates.md#retained-info) gives the
scope of each counter. Each row covers only the edited attribute. The
three histories keep one database, the parent and its batch result, or
the parent and all 128 individual results.

The profile column illustrates why typed bytes alone can mislead.
The consecutive IDs need no typed array, and distinct strings need no
typed array of codes. Each rename still copies a block of string
references. The full history retains 81,920 such slots across distinct
arrays. The team blocks share their dictionaries because these moves
preserve the set of team strings.

Each edit also copies the [block list](block-updates.md#updating) of the
table it edits, and each kept database holds the copy that its edit
made: one pointer for each block of the table, whatever the edit
changed. An edit that packs a block again, as an edit of a string to
a value new to its block usually does, copies the first entity ID of
each block as well. The typed bytes above count neither. A table of a
few thousand rows has a handful of blocks. A table of two million rows,
at 512 rows a block, has about 3,900, so a long history of edits to a
table of that size keeps more memory in block lists than in the blocks
that the edits copied.

These counts exclude the memory occupied by the text, JavaScript objects,
reverse indexes and the state of materialised views. A heap profiler
measures the whole application.

## A view read after an edit costs less than a fresh query { #when-to-materialise }

On 16,384 people, an edit followed by a read of a materialised view
took 0.020 ms, and the same edit followed by a fresh query took
0.842 ms. These figures come from the Node benchmark, and the
[Chromium run of the same comparison](datascript-benchmarks.md#when-a-maintained-view-pays-off)
reports different numbers.
[When a view repays its cost](#when-a-view-pays-off) gives the
rule for choosing between a view and a fresh query.

| Operation | Samples | 4,096 median | 16,384 median | 16,384 p95 |
| --- | ---: | ---: | ---: | ---: |
| Apply the edit alone | 151 | 0.010 ms | 0.010 ms | 0.033 ms |
| Apply the edit and read the view | 151 | 0.023 ms | 0.020 ms | 0.038 ms |
| Apply the edit and run a fresh query | 31 | 0.265 ms | 0.842 ms | 1.326 ms |

In the Node benchmark, one in four people works in Engineering. A salary
edit moves one engineer across a threshold of 100,000. Each sample
starts from the same database, which has a reverse index on department.
The view is already built when timing starts.

Both ways of reading return 614 IDs for the smaller dataset and 2,458
for the larger one. The benchmark checks the complete answers against
each other and DataScript JS 1.8.1, then counts the results in each timed
sample. For this table and the integer scans below, each run started
three separate Node processes for each size. Each process used four
warmups per row and the stated sample count. A run takes the median of
the three medians, and of the three 95th percentiles for the larger
dataset. The tables show the median of five runs.

The table leaves out the cost of building and retaining the view. One
edit can change thousands of result rows in a join. A graph can have
[quadratically many reachable pairs](recursion.md#cost). A screen that
is reopened pays to rebuild its view. A realistic test uses the
application's own distribution of edits and reads.

### When a view repays its cost { #when-a-view-pays-off }

**A view repays its cost when the same result is read after many
transactions.** Building the view is paid once. It does more than one
run of the query does, because it also builds the state that later
updates use. From then on each transaction pays to update the view
where it would otherwise pay to run the query again. The view comes
out ahead when those savings add up to more than the cost of building
it. For a result that is read once, `d/q` is cheaper.

The figures below come from one
[Chromium run](datascript-benchmarks.md#fresh-queries-and-transactions)
of [EvaCol 0ba9084](https://github.com/day8/evacol/tree/0ba908445ed9d5484cd04d90feb4544b125e21ca)
and DataScript 1.8.1 on 16,384 employees. Both databases indexed
department and left salary unindexed. The query returned only the IDs
of the engineers earning at least $100,000. Each sample changed one
salary, starting from the same database. The timings exclude screen
rendering.

| Work on those employees | Median time |
| --- | ---: |
| Find eligible IDs once with DataScript | 5.7 ms |
| Find eligible IDs once with EvaCol | 1.06 ms |
| Build an EvaCol view once | 29.3 ms |
| Give one raise and run the EvaCol query again | 1.09 ms |
| Give one raise and read the updated EvaCol view | 0.025 ms |

In this run the saving on each raise repaid the cost of building the
view after an estimated 28 edits and reads: 29.3 ms, divided by the
1.065 ms that each read of the view saved.
[The comparison](datascript-benchmarks.md#when-a-maintained-view-pays-off)
works the figure out again for its current recording.

These figures describe one query, one size of database and one kind
of edit. DataScript was faster at individual inserts and removals.
A more complex join can do much more work than a column scan does, and
edits that affect many rows deserve a measurement of their own.
Queries and view updates run synchronously, so a long one can block a
browser's main thread. Three further things move the break-even point.

* **The size of the result.** Building thousands of result rows can
  cost more than the scan that finds them, so a total and a full list
  cost different amounts. The measurement should use the result the
  screen displays.
* **A reverse index.** A [reverse index](reverse-indexes.md#when-to-add) can
  replace the scan in the fresh query with a lookup. Its cost is the
  time to build the index and to keep it current.
* **Several readers.** Subscriptions can
  [share part of their work](#sharing-live-indexes),
  and each feature adds to the
  [size of the browser bundle](#browser-bundle-size).

## Integer scans { #integer-scans }

A scan that returns IDs gains little from SIMD. On 16,384 people,
finding the IDs with a salary of at least 140,000 took 0.551 ms in
scalar JavaScript and 0.516 ms with WebAssembly SIMD. Both times
include constructing the result set.
[What vectorisation buys](simd.md#what-does-vectorisation-buy-us) sets
this beside the larger gain for a count.

| Scan | 4,096 median | 16,384 median | 16,384 p95 |
| --- | ---: | ---: | ---: |
| Scalar JavaScript | 0.172 ms | 0.551 ms | 0.834 ms |
| WebAssembly SIMD | 0.152 ms | 0.516 ms | 0.906 ms |

The Node benchmark runs this query separately from the view comparison
above. It scans a signed 32-bit column. Each row has four warmups and
31 samples.

[SIMD is opt-in](simd.md#enabling). The benchmark checks that both
scans return the same IDs. The SIMD row appears only when the module
loads. Apart from this row and the SIMD column under
[Counts and page reads](#counts-and-page-reads), every timing on this
page uses the default scalar setting.

## Keeping a window current { #window-maintenance }

A view with an order
[reads its window again](maintain-windows.md#window-cost) only when a
changed row sorts at or before the end of the window. A window with no
limit is every row from the offset on, so each transaction that
changes its rows reads them all. The figures below are for
one transaction that moves one row to the top, and a read of the view
after it. A view of the same rows with no order is beside them. They
were timed in Node on a release build, and
[the comparison](datascript-benchmarks.md#order-and-limit) records
the first two sizes in a browser.

| Rows in the view | No order | Window of 20 | No limit |
| ---: | ---: | ---: | ---: |
| 2,000 | 0.02 ms | 0.03 ms | 0.1 ms |
| 20,000 | 0.02 ms | 0.03 ms | 1 ms |
| 200,000 | 0.02 ms | 0.03 ms | 25 ms |

Those figures are for rows. A window shown as maps under `:keys`, or
with pulled maps, has a second vector to make beside the first, and
the pass that pairs the two costs a little more than the pass that
made the first. So a long window of maps costs two to two and a half
times what the same window of rows does. In Chromium, for one row
that enters at the top:

| The window | As rows | As maps under `:keys` |
| --- | ---: | ---: |
| 2,000 rows of 20,000 | 0.09 ms | 0.19 ms |
| Every row of 2,000 | 0.07 ms | 0.14 ms |
| Every row of 20,000 | 0.66 ms | 1.6 ms |

A window of 2,000 rows that each hold a pulled map costs 0.22 ms, and
0.30 ms when those rows are also maps under `:keys`, which is a pass
for each. A short window shows none of this: a window of 20 of the
same rows costs 34 µs as rows and 35 µs as maps under `:keys`.

These two tables are later than the timings under Measurement
conditions. The first was recorded on 29 December 2026 at
[f145e86](https://github.com/day8/evacol/tree/f145e86) and the second
on 30 December 2026.

## Arrangements shared between live queries { #sharing-live-indexes }

Live queries that differ only in an argument
[share one arrangement](live-cost.md#shared-arrangements), so the first
subscription pays to build it and the others do not. Without a reverse
index, opening one subscription took 5.95 ms and opening eight took
15.68 ms. With a declared reverse index, opening one took 1.40 ms.

| Reverse index | Subscriptions | Open and read | Transfer and read |
| --- | ---: | ---: | ---: |
| None (arrangement) | 1 | 5.95 ms | 1.16 ms |
| None (arrangement) | 8 | 15.68 ms | 2.22 ms |
| Declared with `:index? true` | 1 | 1.40 ms | 0.91 ms |
| Declared with `:index? true` | 8 | 11.89 ms | 1.96 ms |

The [benchmark](https://github.com/day8/evacol/blob/main/integration/src/example/fanout.cljs)
loads 4,096 people across eight teams. Each subscription asks for the
IDs of people on a different team. A transaction moves 128 people, then
the application reads every active subscription.
`npm run bench:subscriptions` runs it, given the
[re-frame2 integration setup](testing.md#re-frame2-integration).

In the rows labelled “None (arrangement)”, the team attribute has no
reverse index, and the [arrangement](execution-paths.md#arrangements) that
the first reader builds contains 4,096 row memberships. The eight live
queries keep eight separate results. Closing the last subscription
releases the arrangement. A declared reverse index suits an application
in which opening latency matters and which can afford the index's load,
memory and write costs even with no readers.

Each run takes Node medians over 21 samples following five warmups. Each sample
uses a fresh frame and a preloaded database. Opening includes the first
read. Updates include synchronous dispatch and the next read. The timers
exclude loading the database, checking the results and closing subscriptions.
All teams still have 512 people, so the check verifies the actual IDs.

## Browser bundle size { #browser-bundle-size }

In this [small re-frame2 app](https://github.com/day8/evacol/tree/main/integration/src/size), the database
and a fresh query add **22,779 bytes gzipped** to a plain app using maps.
The database with a live query adds **26,206 bytes gzipped**.

| Application | Raw | gzip 9 | Brotli 11 |
| --- | ---: | ---: | ---: |
| Plain re-frame2 app with maps | 424,004 | 119,830 | 99,457 |
| App with database and fresh query | 492,028 | 142,609 | 118,325 |
| App with database and live query | 501,981 | 146,036 | 121,101 |

Each build creates a frame, takes input from the DOM, dispatches edits
and displays the same qualifying employees. The table gives the total
JavaScript bytes under advanced optimisation, excluding source maps
and HTML. The compiler removes unused code, so the cost in your app
depends on the features it already uses and the entry points you call.

The standalone playground includes the runtime and demo UI.
It ships 262,171 bytes of JavaScript, 66,910 bytes
with gzip 9 and 56,550 bytes with Brotli 11. The offline HTML totals
282,666 bytes before compression. The measurements use Node 26.13.0,
EvaCol `7979f47` and the pinned re-frame2 revision in the integration setup.

`npm run size` produces these figures. It needs the same integration
setup as the subscription benchmark, and `npx playwright install chromium`.
The [script](https://github.com/day8/evacol/blob/main/scripts/size.mjs) verifies the initial render and four edits
in each build offline in Chromium before printing the sizes.

## The commands that run the benchmarks { #run-the-benchmarks }

Every benchmark on this page runs from the repository root, with Node
and a JDK installed as described in [setup](start.md#run-the-examples).

```sh
npm ci
npx playwright install chromium
npm run bench:browser
node scripts/bench-browser.mjs --consumers
npm run bench:storage
npm run bench
node out/bench.js 16384
```

`npm run bench:browser` builds and runs the [Chromium benchmark](https://github.com/day8/evacol/blob/main/bench/perf.cljs).
The next command checks fresh counts and page reads in that build.
`npm run bench` compiles the [Node benchmark](https://github.com/day8/evacol/blob/main/bench/bench.cljs) and
runs it with 4,096 people. The last command runs it with 16,384.

`npm run bench:datascript` runs the DataScript comparison. It checks
the complete answers from both ClojureScript libraries in Chromium and
saves the individual samples.
[One workload or a saved build](datascript-benchmarks.md#compare-two-builds)
narrows it to a specific change. `npm run bench:indexes` compares the
same queries with and without a reverse index, with a separate page for
each setting. The subscription and size benchmarks also need the
re-frame2 sources.

<span id="check-the-answers"></span>
<span id="repeat-a-longer-branching-history"></span>
