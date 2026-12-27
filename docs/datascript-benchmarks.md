# Dataflow and DataScript timed on the same workloads { #dataflow-vs-datascript }

**Dataflow was faster on the fresh queries, grouped counts and bulk
loads in this run. DataScript handled individual inserts and removals
faster.** Counting the salaries above $50,000 among 20,000 people took
0.225 ms in Dataflow and 25.5 ms in DataScript. Loading 16,384
employees in a single transaction took 64.7 ms in Dataflow and
414.4 ms in DataScript. Adding 1,024 people with one transaction per
person took 71.4 ms in Dataflow and 43.4 ms in DataScript. The biggest
differences came from how much of the answer the caller needed and
whether it could reuse work from a previous query.

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2026-12-26 · [Dataflow 76173dd](https://github.com/day8/re-frame2-dataflow/tree/76173dd2d70601ac9172b94ae934329b7df27eae) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 84 paired cases, Dataflow had the lower median in **71**, DataScript in **12**, and 1 tied. Another 16 measured Dataflow alone.

<!-- /results:overview -->

These are local measurements of a prototype. The tally gives every case
equal weight, including related queries at different sizes. A small
timing difference can reflect noise. The rows that resemble an
application's own work are the ones that bear on it.

[Explore all results](https://day8.github.io/re-frame2-dataflow/compare/) ·
[Download the interactive comparison](https://github.com/day8/re-frame2-dataflow/raw/refs/heads/main/bench/datascript/comparison.html) ·
[Download the page medians (CSV)](https://github.com/day8/re-frame2-dataflow/raw/refs/heads/main/bench/datascript/results.csv)

The explorer holds every case of the run. It filters by workload and
size, searches by operation and can show only the cases where DataScript
was quicker. The download is the same
[HTML file](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/comparison.html),
for use offline. It includes all sizes, block-size controls and the
measurements unique to Dataflow.

**Reading the tables.** Lower time wins. A 2× ratio means the quicker
operation took half as long. A dash means only Dataflow was measured.
One millisecond (ms) is 1,000 microseconds (µs).

## A wider answer costs more { #what-does-a-wider-answer-cost }

The cost of a fresh query depends on how much of the answer the caller
asks for. The four queries below select the same 9,994 people out of
20,000, those with a salary above $50,000. The first returns a count,
the second the IDs and the last two the IDs with the salaries. Dataflow
had the lower median for all four, and its lead was greatest for the
count.

<!-- results:salary -->

| Operation | Results | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Count salaries above $50,000 | 1 | 0.225 ms | 25.5 ms | Dataflow 113× |
| Return IDs with salaries above $50,000 | 9,994 | 4.7 ms | 19.9 ms | Dataflow 4.23× |
| Return IDs and salaries above $50,000 | 9,994 | 9.3 ms | 21.3 ms | Dataflow 2.29× |
| Return IDs and salaries using a supplied threshold | 9,994 | 8.8 ms | 18.7 ms | Dataflow 2.12× |

<!-- /results:salary -->

Neither library has a reverse index on these attributes. In Dataflow
the count [finishes in the salary column](execution.md#vectorised-scans).
Returning IDs requires building 9,994 result rows. Including salaries
gives each row another column. The last row supplies the same threshold
through `:in`.

### Selecting and returning several attributes { #filtering-and-projecting-several-fields }

Dataflow also had the lower median for every query that selects people
by one or two attributes and returns further attributes of the same
people. Each row below is a fresh query on the 20,000-person database.

<!-- results:people -->

| Operation | Results | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find IDs for people named Ivan | 2,500 | 1.7 ms | 5.8 ms | Dataflow 3.41× |
| Return IDs and ages for people named Ivan | 2,500 | 3.2 ms | 13.9 ms | Dataflow 4.34× |
| Return IDs and ages for men named Ivan | 1,249 | 2.3 ms | 20 ms | Dataflow 8.7× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 2.8 ms | 27.3 ms | Dataflow 9.75× |
| Return the same answer with both filters first | 1,249 | 2.8 ms | 24.6 ms | Dataflow 8.79× |
| Find aliases by name and age, no hits | 0 | 0.25 ms | 3.525 ms | Dataflow 14.1× |
| Find aliases by name and age, with hits | 102 | 1.9 ms | 35.2 ms | Dataflow 18.5× |

<!-- /results:people -->

The [people fixture](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/fixtures.cljs)
gives each person a name, surname, age, sex, salary and zero or more
aliases.

The query below is the three-attribute case with its two
constant-valued patterns first, which is the fifth row of the table.
The benchmark also runs it with the surname and age patterns ahead of
the pattern on sex. Both orders must produce exactly the same set of
rows.

```clojure
[:find ?e ?last ?age
 :where [?e :name "Ivan"] [?e :sex :male]
        [?e :last-name ?last] [?e :age ?age]]
```

Dataflow can check the two constant-valued patterns
[before it reads surnames and ages](execution.md#late-materialisation),
because each person has at most one of each. A person may have several
aliases, so the alias queries take a
[different path](https://github.com/day8/re-frame2-dataflow/blob/main/DESIGN.md#returning-several-fields).
The two alias cases differ only in the name supplied. The case with
hits matters because a miss can avoid constructing the result entirely.

### Joins from one person to another { #joins-between-entities }

Every query above stays on one entity. It selects people and returns
attributes of the same people. A join between entities starts from one
set of people and arrives at another, either by following a reference
or by matching a value that both hold, and the timings above do not
predict what it costs.

DataScript's own benchmark has no join of this kind outside its
[recursive rule](#graph-reachability). The first seven queries below
are the first two steps of that rule, written as ordinary joins. The
[fixture](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/fixtures.cljs)
gives the 20,000 people the `:follows` reference of DataScript's
benchmark, arranged as the tree that benchmark builds. Each person
follows three others, and everyone but the first has exactly one
follower. The last two queries join on a value that is not a
reference. Neither schema declares an index, and each library keeps
its own index on a reference.

<!-- results:joins -->

<!-- /results:joins -->

[How a query runs](execution.md#joins) describes the access path that
each direction of a join takes and what it costs.

### Fetching a page of records { #fetching-a-page-of-records }

`pull-many` fetches names, ages and salaries for IDs the application
already has, in the caller's order. Dataflow had the lower median for a
40-row viewport and for a 1,024-row export from the same 20,000 people.
Scattered IDs cost it more than consecutive ones at both sizes.

<!-- results:pulls -->

| Operation | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Fetch 40 consecutive IDs | 0.03125 ms | 0.1125 ms | Dataflow 3.6× |
| Fetch 40 scattered IDs | 0.06875 ms | 0.1125 ms | Dataflow 1.64× |
| Fetch 1,024 consecutive IDs | 0.4 ms | 2.6 ms | Dataflow 6.5× |
| Fetch 1,024 scattered IDs | 0.6 ms | 4.1 ms | Dataflow 6.83× |

<!-- /results:pulls -->

[Pull many](pull.md#pull-many) describes how Dataflow reads a batch of
IDs.

## Fresh queries and transactions { #fresh-queries-and-transactions }

On a second fixture of 16,384 employees, Dataflow had the lower median
for the load, the pull, the single edit and each of the four rows that
run a fresh query. The single-value edit was nearly equal in the two
libraries.

<!-- results:employees -->

| Operation | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Load employees in a single transaction | 64.7 ms | 414.4 ms | Dataflow 6.4× |
| Fetch one complete employee by ID | 2.051 µs | 3.906 µs | Dataflow 1.9× |
| Change one value | 14.06 µs | 14.84 µs | Dataflow 1.06× |
| Find all engineers by indexed department | 1.45 ms | 2.25 ms | Dataflow 1.55× |
| Find employees earning at least $140,000 | 1.55 ms | 10.55 ms | Dataflow 6.81× |
| Find engineers earning at least $100,000 | 1.9 ms | 9.4 ms | Dataflow 4.95× |
| Give one raise, then find eligible engineers | 2.25 ms | 10.1 ms | Dataflow 4.49× |

<!-- /results:employees -->

The fixture has two facts per employee. One in four works in
Engineering. Both databases index department and leave salary
unindexed. The last two rows list the engineers earning at least
$100,000. In the last row, employee 1 first gets a raise from $67,919
to $110,000, so the list grows by one.

### The code behind the raise { #the-code-behind-the-raise }

The fixture builds 16,384 employees, each with a department and a
salary, and loads the same rows into a Dataflow database and a
DataScript database. The benchmark fixture has its own attribute
names: `:dept` holds a string and the salary is `:pay`, where the
other pages use a keyword for `:dept` and call the salary `:salary`.
The code below shows the fixture, the query and the edit that the
benchmark runs for the last row, for both libraries. The
[benchmark build](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/shadow-cljs.edn)
supplies the two ClojureScript namespaces. The
[harness](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/browser.cljs)
uses the same inputs.

```clojure
(require '[re-frame2.dataflow :as d])
(require '[datascript.core :as ds])

(defn person [id]
  {:db/id id
   :dept (if (= 1 (mod id 4)) "Eng" "Sales")
   :pay (+ 60000 (mod (* id 7919) 100000))})

(def rows (mapv person (range 1 16385)))
(def db (d/db-with (d/empty-db {:dept {:type :string :index? true}
                                :pay  {:type :int}}) rows))
(def ref-db (ds/db-with (ds/empty-db {:dept {:db/index true}}) rows))

(def eligible
  '[:find ?e
    :where [?e :dept "Eng"]
           [?e :pay ?p]
           [(>= ?p 100000)]])

(def edit [[:db/add 1 :pay 110000]])

(count (d/q eligible db))                          ;; => 2457
(count (d/q eligible (d/db-with db edit)))         ;; => 2458
(count (ds/q eligible (ds/db-with ref-db edit)))   ;; => 2458
```

The query returns actual IDs. Calling `count` consumes the result in the
timer. The harness compares the complete answers separately.

## Grouped counts, with and without a predicate { #why-a-filter-changes-the-result }

A count grouped by an indexed attribute needs no scan in Dataflow. It
reads the sizes of the sets in that attribute's reverse index, which is
one of the [count shortcuts](execution.md#count-shortcuts). A predicate
on another attribute removes the shortcut, because the reverse index on
department says nothing about salary. The query then has to test
salaries and
[count the matching department codes](https://github.com/day8/re-frame2-dataflow/blob/main/DESIGN.md#counting-a-selection-by-department).
Dataflow had the lower median in both cases, by a wider margin without
the predicate.

The two queries below count the employees in each department, first all
of them and then those earning at least $100,000. Both return two
numbers.

```clojure
(def grouped
  '[:find ?dept (count ?e)
    :where [?e :dept ?dept]])

(def filtered
  '[:find ?dept (count ?e)
    :where [?e :dept ?dept]
           [?e :pay ?p]
           [(>= ?p 100000)]])

(d/q grouped db)                    ;; => #{["Eng" 4096] ["Sales" 12288]}
(d/q filtered db)                   ;; => #{["Eng" 2457] ["Sales" 7372]}
(set (ds/q filtered ref-db))        ;; => #{["Eng" 2457] ["Sales" 7372]}
```

<!-- results:groups -->

| Operation | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Count employees in two indexed departments | 0.04375 ms | 34.8 ms | Dataflow 795× |
| Count people earning at least $100,000 by department | 0.35 ms | 47.9 ms | Dataflow 137× |
| Count employees in 16 teams without an index | 0.2375 ms | 48.3 ms | Dataflow 203× |
| Count employees in 1,024 teams without an index | 6.033 ms | 58.4 ms | Dataflow 9.68× |

<!-- /results:groups -->

The last two rows use separate databases of the same size with one team
attribute per employee and no reverse index. Every team has the same
number of members. They show how the number of groups affects the work
of building a result.

## The cost of transactions, singly and in batches { #how-much-does-each-transaction-cost }

DataScript was faster at individual inserts and removals. Dataflow was
faster when the same people were added in one transaction, and the two
libraries were nearly equal when the removals were made in one
transaction.

<!-- results:writes -->

| Operation | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Add people, one transaction per fact | 88.1 ms | 51.9 ms | DataScript 1.7× |
| Add people, one transaction per person | 71.4 ms | 43.4 ms | DataScript 1.65× |
| Add people, 64 per transaction | 52.9 ms | 37.3 ms | DataScript 1.42× |
| Add people in one transaction | 6.9 ms | 38.6 ms | Dataflow 5.59× |
| Remove odd IDs individually in order | 76.6 ms | 24.4 ms | DataScript 3.14× |
| Remove odd IDs individually in scattered order | 58.3 ms | 18.7 ms | DataScript 3.12× |
| Remove odd IDs in one transaction | 15.3 ms | 15.7 ms | Dataflow 1.03× |

<!-- /results:writes -->

The [write fixture](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/workloads.cljs)
adds five facts per person, in a fixed order. Each of the first four rows
builds the same database of 1,024 people. Each of the last three starts
with that database and removes every odd ID. Times cover **all transactions
in the row**. The interactive comparison also has the 128-person run.

Dataflow had the shortest bulk load. Its
[initial loader](values.md#load-an-initial-batch) packs the columns
directly from the staged additions. These timings cover a vector loaded
before any query is active. With separate transactions, each new
database [must leave its parent intact](blocks.md#updating). Changing
several attributes of a person in one transaction also lets the
[entity directory](ea.md#entity-directory) publish a single final field
set for that person. A batch suits edits whose readers can wait for the
whole transaction.

### The effect of a smaller block { #does-a-smaller-block-help }

With 64 rows per block in place of the default 512, Dataflow's times
for one transaction per person fell in both cases measured.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 71.4 ms | 47.2 ms |
| Remove odd IDs individually in scattered order | 58.3 ms | 33.5 ms |

<!-- /results:blocks -->

These Dataflow controls change only the target
[block size](blocks.md#block-size). The same 1,024 people are added, or
half of them removed. A smaller block can reduce copying during an
edit. It can also mean visiting more blocks during a scan, which this
table does not time. A choice of block size needs both workloads
measured.

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 33.9 ms. One raise followed by a
read of the view took 0.03281 ms, and one raise followed by a fresh
query took 2.25 ms.
[When a view repays its cost](views.md#when-a-view-pays-off) gives the
general rule.

The code below materialises the `eligible` query on the employee
fixture. `d/materialise` computes the initial result and retains enough
information to update it when facts change.

```clojure
(def live (d/materialise db :eligible eligible))
(def updated (d/db-with live edit))

(count (d/view updated :eligible))                  ;; => 2458
(= (d/view updated :eligible)
   (ds/q eligible (ds/db-with ref-db edit)))       ;; => true
```

The following table compares two **Dataflow** strategies. The first
row is a one-time setup cost. Each of the other rows includes the edit.

<!-- results:views -->

| Operation | 4,096 employees | 16,384 employees |
| --- | ---: | ---: |
| Create the eligible engineers view | 13.1 ms | 33.9 ms |
| Give one raise and read the maintained result | 0.04219 ms | 0.03281 ms |
| Give one raise, then find eligible engineers | 0.85 ms | 2.25 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 33.9 ms to build. Each edit and read costs 0.03281 ms versus 2.25 ms for a fresh Dataflow query. At that rate, **16 edits and reads** would recover the build cost.

<!-- /results:payoff -->

This estimate divides setup time by the saving on each edit. Each sample
starts at the same parent database. Moving an entire department could
change many more rows. Rendering and subscription setup are outside the
timer.

### Editing a wider result { #editing-a-wider-result }

With the three-attribute result of the people fixture kept as a view,
one edit followed by a read of the view was much quicker than the same
edit followed by a fresh query, in either library. The cost to set
against that is the build of the view.

<!-- results:peopleViews -->

| Operation | Dataflow | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Change one value | 17.97 µs | 23.44 µs | Dataflow 1.3× |
| Edit and run the three-field query again | 2.3 ms | 23.3 ms | Dataflow 10.1× |
| Build the three-field result as a view | 52 ms | — | — |
| Apply one edit with that view active | 32.81 µs | — | — |
| Read the existing view and its result count | 0.2502 µs | — | — |
| Edit and read the maintained three-field result | 23.44 µs | — | — |

<!-- /results:peopleViews -->

In the 20,000-person fixture, one edit removes a person from the
three-attribute result. Each row is a separate measurement. The last
row times the entire edit and read together. The read accesses a
persistent set and counts its rows. Rendering all 1,248 remaining rows
would add work. The fresh-query row compares fresh execution across the
two libraries. The final row, set against the fresh-query row, shows
what paying for a view up front buys.

## Graph reachability { #graph-reachability }

After one edge is cut, Dataflow updated its
[transitive closure](recursion.md#closure) faster than DataScript
evaluated a recursive rule again, on every shape measured. Building the
closure from nothing was faster in Dataflow on the chains and the two
smaller trees, and faster in DataScript on the two larger trees.

Each case asks which pairs of vertices are connected by one or more
edges. Dataflow builds a closure with `d/closure` and DataScript
evaluates a recursive rule. In the last column Dataflow updates its
existing closure after an edge is cut, while DataScript applies the
same edit and reruns the rule. **Each time pair lists Dataflow /
DataScript.**

<!-- results:graphs -->

| Shape | Pairs | Build | Pairs after cut | Cut and answer |
| --- | ---: | ---: | ---: | ---: |
| Tree of depth 3, 3 children | 102 | 0.9 ms / 2.4 ms | 89 | 0.25 ms / 2 ms |
| Tree of depth 5, 3 children | 1,641 | 9 ms / 9.6 ms | 1,520 | 1.287 ms / 8.9 ms |
| Tree of depth 7, 3 children | 21,324 | 174.1 ms / 141.6 ms | 20,231 | 14.75 ms / 130.5 ms |
| Tree of depth 4, 6 children | 5,910 | 50.7 ms / 37.4 ms | 5,651 | 6.513 ms / 35.4 ms |
| 3 chains of 10 edges | 165 | 1.3 ms / 7.4 ms | 155 | 0.275 ms / 7.8 ms |
| 3 chains of 30 edges | 1,395 | 11.1 ms / 53.3 ms | 1,365 | 0.625 ms / 48.9 ms |
| 5 chains of 30 edges | 2,325 | 16.8 ms / 56.8 ms | 2,295 | 0.5625 ms / 51.9 ms |

<!-- /results:graphs -->

The cut always starts at a root, so only one starting vertex needs its
reachable set recomputed. Removing an edge with many ancestors could
change the balance substantially.

## The commands that reproduce this run { #run-the-comparison }

The comparison runs from the repository root, with
[Node and a JDK](start.md#run-the-examples) installed. The first
compilation fetches DataScript.

```sh
npm ci
npx playwright install chromium
npm run test:datascript
npm run bench:datascript
```

`npm run test:datascript` checks answers without timing them.
`npm run bench:datascript` runs all five suites in one optimised
browser build. `npm run bench:datascript -- --suite people` is a
shorter run of one suite. The other suites are `employees`, `joins`,
`writes` and `graphs`. If the compiler says that `shadow-cljs` is missing in the
benchmark subdirectory, the command uses the installation in the
repository root.

The [runner](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/run.mjs) saves samples and work counters
as JSON under `out/datascript/`. It writes page medians to `all.csv` or
the selected suite's CSV. Repeat runs replace those local outputs.

### A comparison of two Dataflow builds { #compare-two-builds }

The runner can time two builds of Dataflow against each other. The
first compiled script is saved under another name, with
`Copy-Item out/datascript/main.js out/before.js` in PowerShell or
`cp out/datascript/main.js out/before.js` in a POSIX shell. The harness,
fixtures and dependencies stay identical. After the implementation
changes, the saved script is passed as the baseline.

```sh
npm run bench:datascript -- --suite people --baseline out/before.js
```

The runner alternates builds on fresh pages. A positive Dataflow change
in milliseconds means the new build took longer. The difference means
something only when set against the spread of page medians, and a close
result needs repeating.

### How the published numbers are refreshed { #refresh-the-published-numbers }

`npm run bench:datascript -- --record` records a new comparison. It
requires committed library and benchmark sources. It runs every suite
and updates the [CSV](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/results.csv),
[run details](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/results.json), tables and interactive
file together. The command makes local edits and leaves publication to
the maintainer, who reviews the interpretation of the results before
committing.

`npm run docs:datascript` regenerates the tables and the interactive
file from the recorded CSV without timing anything. On this page it
rewrites only the marked results sections, so prose is edited outside
them. CI runs
`npm run docs:datascript -- --check` to catch drift. It also checks
[answer compatibility](testing.md#datascript-cross-checks).
Elapsed time never gates a merge.

## How the timings were collected { #how-the-timings-were-collected }

<!-- results:machine -->

Windows · Intel Core Ultra 9 275HX · Node v26.13.0 · headless Chromium 147.0.7727.15

<!-- /results:machine -->

* Both libraries run in the same optimised ClojureScript build. Optional
  WebAssembly SIMD was off. The [Node benchmark](measurements.md#when-to-materialise)
  uses DataScript's JavaScript API separately.
* The [timing loop](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/timing.cljs)
  alternates which library runs first. Short calls run in batches. Each
  size uses three fresh pages. Each page uses five warmups and 21 samples,
  or two warmups and seven samples for employee loads, writes,
  three-attribute view builds and graphs. The tables use the median of
  the three page medians. Ratios use those times before display rounding.
* The [workloads](https://github.com/day8/re-frame2-dataflow/blob/main/bench/datascript/src/comparison/workloads.cljs)
  adapt [DataScript's own benchmarks](https://github.com/tonsky/datascript/blob/1.8.1/bench/datascript/bench/datascript.cljc).
  Explicit positive IDs identify the same people across transactions.
  The page pulls and block-size controls are specific to this comparison.
* The harness checks full results outside the timers. The write cases
  compare all final facts against the expected set. The [branching history](testing.md#branching-history)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
