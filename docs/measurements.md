# Measured costs: queries, loading, edits, memory and bundle size { #measurements-and-bundle-size }

A fresh count over 65,536 employees with a salary predicate took
0.55 ms. Loading 12,288 facts about 4,096 people in one transaction
took 13.6 ms. With one [materialised view](views.md) active, 128 edits
in one transaction took between 1.3 ms and 2.4 ms. A database of
81,920 facts about 32,768 entities retained about 0.64 MiB. In a small
re-frame2 app, the database and a fresh query added 21,439 bytes
gzipped.

These figures come from Dataflow's own benchmarks, which measure the
library by itself.

**Measurement conditions.** Unless otherwise indicated, the Chromium
benchmarks use [3a47b4e](https://github.com/day8/re-frame2-dataflow/tree/3a47b4e).
The app and playground sizes use
[65e845b](https://github.com/day8/re-frame2-dataflow/tree/65e845b).
The Node and subscription timings use
[e40ae37](https://github.com/day8/re-frame2-dataflow/tree/e40ae37).
All runs used Windows on 25 December 2026, Intel Core Ultra 9 275HX, Chromium
147.0.7727.15 and Node 26.13.0. Timings are in milliseconds. Each
benchmark uses synthetic data and checks its answers outside the timer.
The timings exclude rendering. The figures describe synthetic data on
one machine. They do not predict the timings of an application, which
also depend on its data distribution, its target devices, browser
scheduling, compilation and garbage collection.

## Counts and page reads { #counts-and-page-reads }

A fresh count over 65,536 employees with a salary predicate took
0.55 ms in JavaScript and 0.225 ms with [SIMD](simd.md) enabled. Two
counts that use a count shortcut took 0.0625 ms each. A pull of 40
records took 0.025 ms for adjacent IDs and 0.0453 ms for scattered
ones.

| Fresh count | JavaScript | SIMD enabled |
|---|---:|---:|
| Salary test | 0.55 ms | 0.225 ms |
| Salary test with no matches | 0.525 ms | 0.2 ms |
| Salary test and membership in one team | 0.512 ms | 0.275 ms |
| Matching employees in each team | 1.313 ms | 1 ms |

The [consumer fixture](https://github.com/day8/re-frame2-dataflow/blob/main/bench/perf.cljs) creates 65,536 employees, 16 distinct
team strings and 64 departments. Each employee has one department
reference. The benchmark fixtures have their own attribute names: the
team is a string under `:team` and the salary is `:pay`, where the
other pages use a keyword under `:dept` and call the salary `:salary`.
A fresh query includes compilation and result construction. The salary
predicate tests for at least 110,000. Every run checks the returned
counts or records.

Counting employees with both a team and a salary took **0.0625 ms**.
Counting employees in one region took **0.0625 ms**. Each uses a
[count shortcut](execution.md#count-shortcuts): the first reads how
many entities have each [field set](ea.md#field-sets), and the second,
written with the department pattern first, adds the sizes of 16
disjoint reverse-index entries.

| Pull salary and team for supplied IDs | Adjacent IDs | Scattered IDs |
|---|---:|---:|
| 40 records | 0.025 ms | 0.0453 ms |
| 4,096 records | 2.1 ms | 4.1 ms |

The pull timings are for `d/pull-many` and include creating the vector
of maps. The caller has already selected the IDs.
[Pull many](pull.md#pull-many) describes how a scattered request is read.

These are medians of five fresh page medians in Chromium, with four
warmups and 15 samples per page. The timings are for
[f58556d](https://github.com/day8/re-frame2-dataflow/tree/f58556d).
`node scripts/bench-browser.mjs --consumers`, run after
`npm run bench:browser`, checks one page. With the path of another
compatible compiled module as an extra argument, it runs five
alternating pairs.

## Loading facts { #loading-facts }

Loading 12,288 facts about 4,096 people into an empty database, in one
transaction, took 13.6 ms as `:db/add` edits and 16.5 ms as entity
maps. Both figures are Chromium medians.

| Input to `d/db-with` | Median |
| --- | ---: |
| 12,288 `:db/add` operations | 13.6 ms |
| 4,096 entity maps | 16.5 ms |

Each person has a team name, a distinct profile path and an integer
salary. Each sample starts with an empty database and one transaction
containing the same 12,288 facts. The time includes validation,
staging, packing the columns and publishing the database. Input
parsing, constructing the transaction and declaring the schema happen
outside the timer. No reverse index, view or live query needs
maintenance here. Appending to populated tables is a different
workload. [Loading an initial batch](values.md#load-an-initial-batch)
describes the path this benchmark takes.

**Chromium sampling.** The browser benchmark uses four warmups and 15 timed
samples per operation per page. The reported timings are medians of
five page medians from the current build in a paired run. For short
queries the benchmark divides the sample time by the number of calls,
16 for string searches and four for a single-team count. Treat small
differences near the timer resolution with caution.

## String searches { #string-searches }

Over 16 repeated team strings, an exact match and a prefix search each
took about 0.65 ms to return 1,024 IDs. Over 16,384 distinct profile
paths, a prefix search took 0.84 ms to return one ID, where an exact
match took 0.10 ms. A search that matched nothing took under 0.1 ms.

| Fresh query | IDs returned | Chromium median |
| --- | ---: | ---: |
| Exact team string | 1,024 | 0.65 ms |
| Team prefix `"team/0"` | 1,024 | 0.64 ms |
| Absent substring in team strings | 0 | 0.09 ms |
| Exact profile path | 1 | 0.10 ms |
| Profile prefix `"profile/7000"` | 1 | 0.84 ms |
| Absent profile path | 0 | 0.08 ms |

The read and edit benchmarks use 16,384 people, 16 equally frequent
team strings and 16,384 distinct profile paths. Neither string
attribute has a declared reverse index.

A team prefix is tested against the 16 strings in each block's
[dictionary](blocks.md#string-columns), and the scan
[skips the codes](execution.md#dictionary-scans) when none of them
matches, while a profile prefix is tested against every path, even when
it returns only one ID. An exact match is the cheaper query when the
full path is known.

## Counting by value { #counting-by-value }

On 16,384 people, a fresh count of one team took 0.2 ms and a fresh
count of all 16 teams took 0.4 ms. Building a materialised view of the
16 counts took 0.3 ms.

| Operation on 16,384 people | Chromium median |
| --- | ---: |
| Count the members of one team | 0.2 ms |
| Count people in each of 16 teams | 0.4 ms |
| Build a materialised view of the 16 counts | 0.3 ms |

Each of 32 blocks contains all 16 strings. The grouped view counts 16,384
byte codes and combines 512 block totals by string. It keeps 16 counts of
1,024 each. This [value-count form](aggregates.md#value-counts) of a
view applies because each entity and team pair is unique. A join can
produce several matches per person, so a query with one may need to
track distinct contributions.

The [grouped counts with a predicate](datascript-benchmarks.md#why-a-filter-changes-the-result)
in the DataScript comparison show what changes when the count covers
only employees earning at least $100,000 in each department. The two
benchmarks use different datasets and sampling methods.

## Editing a batch { #editing-a-batch }

With one materialised view active, 128 edits took between 1.3 ms and
2.4 ms as one transaction, and between 2.3 ms and 2.9 ms as 128
separate transactions. Building that view took **10.6 ms** in Chromium.

| Attribute changed | One transaction | 128 separate transactions |
| --- | ---: | ---: |
| Team | 2.4 ms | 2.9 ms |
| Salary | 1.3 ms | 2.8 ms |
| Profile path | 1.8 ms | 2.3 ms |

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
**0.64 MiB for the database**, including the integer columns. The same
two attributes on every entity retained 0.39 MiB with consecutive IDs
and 3.98 MiB with IDs 1,024 apart. The benchmark measures what a
database retains, and what loading and editing it cost, as the number
of field sets and the spacing of the entity IDs vary.

| Attributes per entity | Facts | Field sets | EV typed arrays | Retained | Load | 64 edits | Extra for history |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Same two | 65,536 | 1 | 256 KiB | 0.39 MiB | 104.3 ms | 4.6 ms | 490 KiB |
| Four field sets of one to four | 81,920 | 4 | 416 KiB | 0.64 MiB | 117.3 ms | 4.6 ms | 482 KiB |
| Same ten | 327,680 | 1 | 1,280 KiB | 1.50 MiB | 423.6 ms | 4.0 ms | 499 KiB |
| Varying subsets of ten | 164,006 | 1,023 | 961 KiB | 1.56 MiB | 241.0 ms | 9.0 ms | 570 KiB |
| Same two, IDs 1,024 apart | 65,536 | 1 | 512 KiB | 3.98 MiB | 158.0 ms | 4.8 ms | 558 KiB |

In a filled page with four field sets, the
[entity directory](ea.md#how-the-directory-stores-fields) uses one byte
per ID for the codes. Pages, their dictionaries of field sets, the
columns themselves and the rest of the database add to that.

The first four cases use consecutive entity IDs. Some columns omit
entities and need explicit offsets. The last case uses a sparse directory.
Adding 4,096 widely spaced IDs to the first case retained about 440 KiB
more. The cost of sparse extensions differs from the cost of loading a
sparse database from scratch.

The [storage fixture](https://github.com/day8/re-frame2-dataflow/blob/main/bench/compact.cljs) changes one attribute on each of
64 entities in 64 separate transactions. It keeps the parent and all 64
children for the history measurement. Every initial pull is checked. The
fixture checks the edited entities in the earlier and the new databases
and compares the final database with the result of one batch. It also
measures that batch, changes to nearby IDs and a mix of additions and
value replacements separately.

`npm run bench:storage` runs these cases. The [runner](https://github.com/day8/re-frame2-dataflow/blob/main/scripts/bench-storage.mjs)
uses three fresh pages per case. The [recorded page results](https://github.com/day8/re-frame2-dataflow/blob/main/bench/directory-d17a1c8.csv)
use headless Chromium 147.0.7727.15 on Windows, 26 December 2026.
Each edit timing is the median of 11 samples after three warmups, then
the median across pages. Load time is the median of three loads. After
a 2,048-entity warmup the runner requests garbage collection and measures
the difference in V8 heap and backing storage after loading, releasing
the input and requesting collection again. These are estimates of retained
memory. Peak loading memory and browser process overhead are excluded.

Against an earlier build that kept the directory as a map, the current
directory retains much less on dense IDs and somewhat more for history
and for sparse additions. The map baseline retained 3.91 MiB for the
case with four field sets. It used less extra space for the history of
64 edits (457 KiB) and took 4.4 ms for the edits. Extending the
two-attribute database with sparse IDs took 208 KiB in the map
baseline. The initial saving on dense data comes with a cost for
outliers. How much that cost matters depends on the number of earlier
databases an application actually keeps.

The recorded baseline uses the library at `adf50a8` with the fixture at
`d17a1c8`. A paired comparison compiles the same benchmark fixture
against both versions of the library. The first `out/compact/main.js`
is saved under a different name and passed to the second run with
`npm run bench:storage -- --baseline out/before.js`. Both builds use
the same input. Build order alternates across passes.

## Memory for undo { #memory-for-undo }

Keeping every database of an edit history retains
[the block that each edit copied](blocks.md#updating), not a copy of
the column for each edit. With the parent and all 128 results kept, the
salary column retained 327,680 typed bytes, against 65,536 for one
database.

| Attribute | One database, typed bytes | Two databases, typed bytes | 129 databases, typed bytes | String slots in 129 databases |
| --- | ---: | ---: | ---: | ---: |
| Team | 16,384 | 32,768 | 81,920 | 512 |
| Profile path | 0 | 0 | 0 | 81,920 |
| Salary | 65,536 | 131,072 | 327,680 | 0 |

The browser benchmark counts shared typed arrays once with
`d/retained-info`. [Measuring a table](blocks.md#measuring) gives the
scope of each counter. Each row covers only the edited attribute. The
three histories keep one database, the parent and its batch result, or
the parent and all 128 individual results.

The profile column illustrates why typed bytes alone can mislead.
The consecutive IDs need no typed array, and distinct strings need no
typed array of codes. Each rename still copies a block of string
references. The full history retains 81,920 such slots across distinct
arrays. The team blocks share their dictionaries because these moves
preserve the set of team strings.

These counts exclude the memory occupied by the text, JavaScript objects,
reverse indexes and the state of materialised views. A heap profiler
measures the whole application.

## A view read after an edit costs less than a fresh query { #when-to-materialise }

On 16,384 people, an edit followed by a read of a materialised view
took 0.038 ms, and the same edit followed by a fresh query took
1.386 ms. These figures come from the Node benchmark, and the
[Chromium run of the same comparison](datascript-benchmarks.md#when-a-maintained-view-pays-off)
reports different numbers.
[When a view repays its cost](views.md#when-a-view-pays-off) gives the
rule for choosing between a view and a fresh query.

| Operation | Samples | 4,096 median | 16,384 median | 16,384 p95 |
| --- | ---: | ---: | ---: | ---: |
| Apply the edit alone | 151 | 0.019 ms | 0.021 ms | 0.045 ms |
| Apply the edit and read the view | 151 | 0.038 ms | 0.038 ms | 0.076 ms |
| Apply the edit and run a fresh query | 31 | 0.578 ms | 1.386 ms | 2.339 ms |

In the Node benchmark, one in four people works in Engineering. A salary
edit moves one engineer across a threshold of 100,000. Each sample
starts from the same database, which has a reverse index on department.
The view is already built when timing starts.

Both ways of reading return 614 IDs for the smaller dataset and 2,458
for the larger one. The benchmark checks the complete answers against
each other and DataScript JS 1.8.1, then counts the results in each timed
sample. For this table and the integer scans below, each size ran in
three separate Node processes. Each process used four warmups per row
and the stated sample count. The tables show the median of the three
medians and the median of the three 95th percentiles for the larger dataset.

The table leaves out the cost of building and retaining the view. One
edit can change thousands of result rows in a join. A graph can have
[quadratically many reachable pairs](recursion.md#cost). A screen that
is reopened pays to rebuild its view. A realistic test uses the
application's own distribution of edits and reads.

## Integer scans { #integer-scans }

A scan that returns IDs gains little from SIMD. On 16,384 people,
finding the IDs with a salary of at least 140,000 took 0.889 ms in
scalar JavaScript and 0.801 ms with WebAssembly SIMD. Both times
include constructing the result set.
[What vectorisation buys](simd.md#what-does-vectorisation-buy-us) sets
this beside the larger gain for a count.

| Scan | 4,096 median | 16,384 median | 16,384 p95 |
| --- | ---: | ---: | ---: |
| Scalar JavaScript | 0.308 ms | 0.889 ms | 1.678 ms |
| WebAssembly SIMD | 0.286 ms | 0.801 ms | 1.133 ms |

The Node benchmark runs this query separately from the view comparison
above. It scans a signed 32-bit column. Each row has four warmups and
31 samples.

[SIMD is opt-in](simd.md#enabling). The benchmark checks that both
scans return the same IDs. The SIMD row appears only when the module
loads. Apart from this row and the SIMD column under
[Counts and page reads](#counts-and-page-reads), every timing on this
page uses the default scalar setting.

## Arrangements shared between live queries { #sharing-live-indexes }

Live queries that differ only in an argument
[share one arrangement](re-frame2.md#shared-arrangements), so the first
subscription pays to build it and the others do not. Without a reverse
index, opening one subscription took 11.31 ms and opening eight took
26.16 ms. With a declared reverse index, opening one took 2.19 ms.

| Reverse index | Subscriptions | Open and read | Transfer and read |
| --- | ---: | ---: | ---: |
| None (arrangement) | 1 | 11.31 ms | 2.21 ms |
| None (arrangement) | 8 | 26.16 ms | 4.20 ms |
| Declared with `:index? true` | 1 | 2.19 ms | 1.75 ms |
| Declared with `:index? true` | 8 | 18.87 ms | 3.76 ms |

The [benchmark](https://github.com/day8/re-frame2-dataflow/blob/main/integration/src/example/fanout.cljs)
loads 4,096 people across eight teams. Each subscription asks for the
IDs of people on a different team. A transaction moves 128 people, then
the application reads every active subscription.
`npm run bench:subscriptions` runs it, given the
[re-frame2 integration setup](testing.md#re-frame2-integration).

In the rows labelled “None (arrangement)”, the team attribute has no
reverse index, and the [arrangement](execution.md#arrangements) that
the first reader builds contains 4,096 row memberships. The eight live
queries keep eight separate results. Closing the last subscription
releases the arrangement. A declared reverse index suits an application
in which opening latency matters and which can afford the index's load,
memory and write costs even with no readers.

These are Node medians over 21 samples following five warmups. Each sample
uses a fresh frame and a preloaded database. Opening includes the first
read. Updates include synchronous dispatch and the next read. The timers
exclude loading the database, checking the results and closing subscriptions.
All teams still have 512 people, so the check verifies the actual IDs.

## Browser bundle size { #browser-bundle-size }

In this [small re-frame2 app](https://github.com/day8/re-frame2-dataflow/tree/main/integration/src/size), the database
and a fresh query add **21,439 bytes gzipped** to a plain app using maps.
The database with a live query adds **24,921 bytes gzipped**.

| Application | Raw | gzip 9 | Brotli 11 |
| --- | ---: | ---: | ---: |
| Plain re-frame2 app with maps | 424,004 | 119,830 | 99,457 |
| App with database and fresh query | 488,284 | 141,269 | 117,071 |
| App with database and live query | 498,263 | 144,751 | 120,014 |

Each build creates a frame, takes input from the DOM, dispatches edits
and displays the same qualifying employees. The table gives the total
JavaScript bytes under advanced optimisation, excluding source maps
and HTML. The compiler removes unused code, so the cost in your app
depends on the features it already uses and the entry points you call.

The standalone playground includes the runtime and demo UI.
It ships 249,405 bytes of JavaScript, 62,064 bytes
with gzip 9 and 52,409 bytes with Brotli 11. The offline HTML totals
269,975 bytes before compression. The measurements use Node 26.13.0,
Dataflow `b9b46f8` and the pinned re-frame2 revision in the integration setup.

`npm run size` produces these figures. It needs the same integration
setup as the subscription benchmark, and `npx playwright install chromium`.
The [script](https://github.com/day8/re-frame2-dataflow/blob/main/scripts/size.mjs) verifies the initial render and four edits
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

`npm run bench:browser` builds and runs the [Chromium benchmark](https://github.com/day8/re-frame2-dataflow/blob/main/bench/perf.cljs).
The next command checks fresh counts and page reads in that build.
`npm run bench` compiles the [Node benchmark](https://github.com/day8/re-frame2-dataflow/blob/main/bench/bench.cljs) and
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
