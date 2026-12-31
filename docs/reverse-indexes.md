# Reverse index benchmarks: lookups, counts, load time and memory { #when-to-add-a-reverse-index }

A [reverse index](indexes.md#reverse-index) maps each value of one
attribute to the set of entities that have it. In this run it made
exact-value lookups and counts quicker, and the gain grew with the
size of the table. With one million employees, **counting one team's
members** took 0.75 ms without an index and 0.003 ms with one. The
index gave little to a query that returns thousands of IDs and nothing
to one that tests a range. **Returning the same 62,500 IDs** took
19.2 ms without the index and 19.7 ms with it, and the pages of the two
settings overlapped. The index also added load time, memory and time
on each edit. At one million employees, the index on team took the
load from 552.4 ms to 911.7 ms, retained 78.41 MiB more heap and
took an edit from 6.5 µs to 7.4 µs.

The run compares the same fresh queries, loads and edits with and
without a reverse index on the attribute they use, at four sizes from
1,000 to one million employees. The benchmark fixture has its own
attribute names: the profile path is `:path`, the team is a string
under `:team` and the salary is `:pay`, where the other pages use a
keyword under `:dept` and call the salary `:salary`.

## When a reverse index is worth adding { #when-to-add }

A [reverse index](indexes.md#reverse-index) is worth adding when an
attribute is looked up by exact value often enough that the scans it
saves outweigh what it costs: a longer load, slower edits to that
attribute and more memory. It saves the most when the answer is a
count or a few IDs. It saves the least when the answer is a large
share of the table.

| What you need | Where to start |
| --- | --- |
| An occasional exact match | Scan the column. Measure how often you repeat the lookup. |
| Frequent equality lookups or counts | Estimate the payback for that attribute. |
| Thousands of IDs for one value | Time the full result. Fetching IDs is only part of the job. |
| Values above a threshold | Keep the scan. This index supports equality. |

The scan is the place to start. A V column is compact and quick to
scan, so an occasional exact match rarely justifies an index.
References and unique attributes need no decision, because they are
[always indexed](indexes.md#references-and-unique-attributes-are-always-indexed).

[A count of one team and a list of its members](#counting-a-team-or-listing-its-members)
show the most and the least that the index saves. The count reads the
size of a set. The list has to build a row for each ID either way, and
building them is most of its time.

Whether the saving repays the cost depends on how many lookups happen
between one load and the next. The
[break-even estimate](#does-the-index-pay-for-itself) gives the
arithmetic, and the [cost tables](#load-time-memory-and-writes) give
the load time, memory and edit time for three kinds of attribute.

A query whose result is read again after every transaction is a
different case. A [materialised view](measurements.md#when-a-view-pays-off)
keeps that result current, so the fresh query that an index would
speed up runs far less often.

## Finding one profile { #finding-one-profile }

An exact match on a string that one employee has was quicker with the
reverse index at every size. Without the index the time grew with the
table. With it, every lookup took 0.004 ms or less. At one million
employees the lookup took 1.85 ms without the index and 0.002 ms with
it.

**Reading the tables.** **off → on** gives the two measurements with
`:index? false` and `:index? true`. Read times are milliseconds per
fresh `d/q` call.

| Employees | Find one ID (ms) | Absent path (ms) | Approx. hits to break even |
| ---: | ---: | ---: | ---: |
| 1,000 | 0.013 → 0.004 | 0.01 → 0.004 | 150 |
| 10,000 | 0.041 → 0.004 | 0.021 → 0.004 | 320 |
| 100,000 | 0.194 → 0.003 | 0.119 → 0.003 | 450 |
| 1,000,000 | 1.85 → 0.002 | 1.975 → 0.002 | 590 |

Each employee has a string such as `"profile/7000"`. The strings happen
to be distinct. The schema doesn't declare a uniqueness constraint.
The unindexed query must look through the column even after finding one
match because another employee could have the same path. The final
column estimates the number of successful lookups that would recover
the extra load time, assuming no edits.

A 1.85 ms scan may be fine for a screen that opens once. At one million
employees the index saves about 1.85 ms on each hit, but adds 1.09 seconds
to loading and retains about 54 MiB of extra JavaScript heap.

## Counting a team or listing its members { #counting-a-team-or-listing-its-members }

With the reverse index, a count of one team took between 0.003 ms and
0.005 ms and a count of all 16 teams between 0.009 ms and 0.014 ms, at
every size. Without it, both counts grew with the table, to 0.75 ms
and 1.1 ms at one million employees. Returning one team's IDs gained
nothing dependable from the index. At one million employees it took
19.2 ms without the index and 19.7 ms with it.

The three queries are a count of one team, the IDs of the same team and
a count of the members of each of the 16 teams.

```edn
[:find (count ?e) :where [?e :team "team/0"]]
[:find ?e         :where [?e :team "team/0"]]
[:find ?t (count ?e) :where [?e :team ?t]]
```

| Employees | Return one team's IDs (ms) | Count one team (ms) | Count all 16 teams (ms) |
| ---: | ---: | ---: | ---: |
| 1,000 | 0.034 → 0.028 | 0.005 → 0.005 | 0.013 → 0.013 |
| 10,000 | 0.194 → 0.194 | 0.014 → 0.005 | 0.027 → 0.014 |
| 100,000 | 1.2 → 1.25 | 0.086 → 0.003 | 0.116 → 0.011 |
| 1,000,000 | 19.2 → 19.7 | 0.75 → 0.003 | 1.1 → 0.009 |

With the index, both counts use a
[count shortcut](execution-shortcuts.md#count-shortcuts). They read the sizes of
existing sets, one for a single team and 16 for the grouped count.
Without it, both counts are taken from the codes inside each block.
The grouped count tallies every code, and the count of one team counts
the rows that hold that team's code.

The ID query has to build a set of one-element rows either way, and
that work is most of its time. At one million employees the three
pages without the index took 18.4, 19.2 and 21.6 ms, and the three with it
took 19.6, 19.7 and 22.1 ms. At 100,000 employees the medians were
1.2 ms and 1.25 ms. Timings include constructing the result and
exclude rendering the list in the browser.

## Exact salaries and salary ranges { #exact-salaries-and-salary-ranges }

A reverse index serves [exact values only](indexes.md#exact-values-only).
An exact salary lookup at one million employees took 0.7 ms without
the index and 0.006 ms with it. Both range queries scan the same
integer column with either setting, so the index gives them nothing to
use.

| Employees | Exact salary, return IDs (ms) | Range, return IDs (ms) | Range, count only (ms) |
| ---: | ---: | ---: | ---: |
| 1,000 | 0.016 → 0.005 | 0.078 → 0.081 | 0.009 → 0.008 |
| 10,000 | 0.02 → 0.003 | 0.438 → 0.425 | 0.012 → 0.011 |
| 100,000 | 0.081 → 0.003 | 4.4 → 4.4 | 0.069 → 0.07 |
| 1,000,000 | 0.7 → 0.006 | 45.7 → 41 | 0.588 → 0.588 |

The integer salary repeats every 100,000 employees. The exact query
returns one ID at the first three sizes and ten at one million.
The range is `salary >= 140000`. At one million employees, 200,000
qualify.

Only equality uses the [reverse index](https://github.com/day8/evacol/blob/main/src/evacol/storage.cljs).
The map has no ordering by salary, and both settings run the same
scan. The range columns still differ a little between fresh pages. At
one million employees the list of IDs took 45.7 ms off and 41 ms on,
and the count took 0.588 ms with either setting. In a
separate check at that size, I reused one Chromium page for six loads
(on, off, off, on, on, off) and ran it three times. The range count
took between 0.8 and 1.3 ms with the index off and between 0.825 and
1.2 ms with it on. I wouldn't use the fresh-page difference as a
reason to index a range query.

## Load time, memory and writes { #load-time-memory-and-writes }

The reverse index made every load longer and retained extra heap, and
in ten of the twelve pairs it added time to each edit of the
indexed attribute. For example, at one million employees the index on
the profile path took the load from 716 ms to 1808.2 ms and retained
53.72 MiB more.

| Attribute | Employees | Load (ms) | Extra heap (MiB) | Edit (µs) |
| --- | ---: | ---: | ---: | ---: |
| Profile | 1,000 | 1.5 → 2.9 | 0.05 | 7.4 → 9.6 |
| Profile | 10,000 | 12.4 → 24.1 | 0.25 | 9.6 → 12.5 |
| Profile | 100,000 | 81.4 → 166.7 | 3.28 | 13.7 → 12.1 |
| Profile | 1,000,000 | 716 → 1808.2 | 53.72 | 16.4 → 14.8 |
| Team | 1,000 | 1.4 → 2.3 | 0.08 | 6.2 → 9.2 |
| Team | 10,000 | 11.5 → 17.9 | 0.17 | 7.6 → 9.4 |
| Team | 100,000 | 65 → 105 | 3.06 | 5.5 → 7.6 |
| Team | 1,000,000 | 552.4 → 911.7 | 78.41 | 6.5 → 7.4 |
| Salary | 1,000 | 1.6 → 2.7 | 0.08 | 8.4 → 12.1 |
| Salary | 10,000 | 10 → 16.1 | 0.40 | 6.6 → 8 |
| Salary | 100,000 | 58.3 → 113.9 | 3.07 | 6.3 → 7.8 |
| Salary | 1,000,000 | 503 → 906 | 34.02 | 7.4 → 8.6 |

Each row measures a separate database with a single attribute per entity.
The heap column gives the extra memory retained with the index on.
An edit replaces one existing value in its own transaction. Edit times
are in **microseconds**.

The columns' typed arrays have identical sizes in each pair. The extra
heap is the difference between two estimates of retained JavaScript heap,
including the index's maps and sets. It excludes typed-array backing
storage, peak construction memory and browser process overhead.

The extra heap follows the number of entities that share a value. The
entry for a value that one entity has
[holds that entity's ID and no set](indexes.md#maintenance). The
profile paths are all distinct, so their index retains between 26 and
57 bytes for each employee. A salary has one holder up to 100,000
employees and ten at one million, where its index grows from 3.07 MiB
to 34.02 MiB. Each of the 16 teams has one set, which holds a
sixteenth of the employees.

## The break-even estimate { #does-the-index-pay-for-itself }

A reverse index pays for itself when the time it saves on reads exceeds
the time it adds to loading and writing. The estimate takes a fixed
time between loads and compares the two, with every term in the same
unit of time.

```text
read saving per call = unindexed read time − indexed read time
extra work = extra load time + number of edits × extra time per edit
reads to break even = extra work / read saving per call
```

For one million employees, counting one team saves about 0.75 ms.
The extra load takes 359 ms, so it takes about **480 counts** to
recover that time. If 10,000 people change teams, the measured extra
0.9 µs per edit adds about 9 ms, which raises the estimate to about
490 counts. For a screen that only lists the members, this run shows
no dependable read saving to recover the cost.

These estimates assume the measured mix of values and a steady cost per
call. They are rough guides. For a screen that reads the same query on
every edit, a [materialised view](measurements.md#when-to-materialise)
changes how often a fresh query runs, and its cost belongs in the
comparison.

## The commands that reproduce these measurements { #reproduce-the-measurements }

The benchmark runs at the repository root, after the
[development setup](start.md#run-the-examples).

```sh
npx playwright install chromium
npm run bench:indexes
```

`npm run bench:indexes -- 1000 10000` is a smaller run. Each run
writes individual samples to `out/indexes/samples.json` and page medians
to `out/indexes/pages.csv`.

[Workloads and answer checks](https://github.com/day8/evacol/blob/main/bench/indexes.cljs) ·
[Chromium runner](https://github.com/day8/evacol/blob/main/scripts/bench-indexes.mjs) ·
[Recorded page medians](https://github.com/day8/evacol/blob/main/bench/indexes-2027-01-01.csv)

* **Environment.** 1 January 2027, Windows, Intel Core Ultra 9 275HX,
  headless Chromium 147.0.7727.15 and the [c77445a engine](https://github.com/day8/evacol/tree/c77445a)
  compiled with advanced optimisation. Optional WebAssembly SIMD was off.
  The machine was doing other work during the run.
* **Design.** Three pairs of fresh pages per attribute and size, 72 pages
  overall. The order was off/on, on/off, off/on. Each pair used identical
  synthetic values, no materialised views and no application rendering.
  The runner checks row counts, index settings, complete query answers,
  edited values, the unchanged parent database and a lookup by value
  after the edit.
* **Sampling.** Each query and edit workload had five warmups, batch
  calibration and 15 timed samples per page. Each edit workload applies
  128 separate transactions, each to the database the previous one
  returned. An edit time is the elapsed time divided by the total number
  of transactions. Each table reports the median of three page medians.
* **Loading and memory.** Each page warms the loader on 1,000 rows.
  A timed load starts with prebuilt entity maps and an empty database.
  At the four sizes each page timed seven, three, one and one loads
  respectively. The runner requests garbage collection before and after
  loading and reads V8 heap usage with the input maps released. Browser
  scheduling, compilation and collection can move the timings. Inspect
  the page medians before relying on a small difference.
