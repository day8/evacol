# EvaCol and DataScript timed on the same workloads { #evacol-vs-datascript }

**EvaCol was faster on nearly every fresh query, on grouped counts
and on bulk loads in this run. DataScript was faster at individual
inserts and removals, and at one join that pairs people by a shared
value.** Counting the salaries above $50,000 among 20,000 people took
0.02656 ms in EvaCol and 18.7 ms in DataScript. Loading 16,384
employees in a single transaction took 20 ms in EvaCol and 257.4 ms
in DataScript. Fetching 1,024 people together with their leaders took
0.1125 ms in EvaCol and 2.35 ms in DataScript. Adding 1,024 people
with one transaction per person took 33.7 ms in EvaCol and 23.9 ms in
DataScript. The biggest differences came from how much of the answer
the caller needed and whether it could reuse work from a previous
query.

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2026-12-28 · [EvaCol ed25fcf](https://github.com/day8/evacol/tree/ed25fcf08e7ae0ae7189e91863aa2b19553efd1d) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 118 paired cases, EvaCol had the lower median in **104**, DataScript in **14**, and 0 tied. Another 18 measured EvaCol alone.

<!-- /results:overview -->

These are local measurements of a prototype. The tally gives every case
equal weight, including related queries at different sizes. A small
timing difference can reflect noise. The rows that resemble an
application's own work are the ones that bear on it.

[Explore all results](https://day8.github.io/evacol/compare/) ·
[Download the interactive comparison](https://github.com/day8/evacol/raw/refs/heads/main/bench/datascript/comparison.html) ·
[Download the page medians (CSV)](https://github.com/day8/evacol/raw/refs/heads/main/bench/datascript/results.csv)

The explorer holds every case of the run. It filters by workload and
size, searches by operation and can show only the cases where DataScript
was quicker. The download is the same
[HTML file](https://github.com/day8/evacol/blob/main/bench/datascript/comparison.html),
for use offline. It includes all sizes, block-size controls and the
measurements unique to EvaCol.

**Reading the tables.** Lower time wins. A 2× ratio means the quicker
operation took half as long. A dash means only EvaCol was measured.
One millisecond (ms) is 1,000 microseconds (µs).

## A wider answer costs more { #what-does-a-wider-answer-cost }

The cost of a fresh query depends on how much of the answer the caller
asks for. The four queries below select the same 9,994 people out of
20,000, those with a salary above $50,000. The first returns a count,
the second the IDs and the last two the IDs with the salaries. EvaCol
had the lower median for all four, and its lead was greatest for the
count.

<!-- results:salary -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Count salaries above $50,000 | 1 | 0.02656 ms | 18.7 ms | EvaCol 704× |
| Return IDs with salaries above $50,000 | 9,994 | 2.85 ms | 13.1 ms | EvaCol 4.6× |
| Return IDs and salaries above $50,000 | 9,994 | 3.8 ms | 12.6 ms | EvaCol 3.32× |
| Return IDs and salaries using a supplied threshold | 9,994 | 4 ms | 13.4 ms | EvaCol 3.35× |

<!-- /results:salary -->

Neither library has a reverse index on these attributes. In EvaCol
the count [finishes in the salary column](execution.md#vectorised-scans).
Returning IDs requires building 9,994 result rows. Including salaries
gives each row another column. The last row supplies the same threshold
through `:in`.

### Selecting and returning several attributes { #filtering-and-projecting-several-fields }

EvaCol also had the lower median for every query that selects people
by one or two attributes and returns further attributes of the same
people. Each row below is a fresh query on the 20,000-person database.

<!-- results:people -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find IDs for people named Ivan | 2,500 | 0.7625 ms | 3.5 ms | EvaCol 4.59× |
| Return IDs and ages for people named Ivan | 2,500 | 1.25 ms | 8.9 ms | EvaCol 7.12× |
| Return IDs and ages for men named Ivan | 1,249 | 0.85 ms | 11.3 ms | EvaCol 13.3× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 1.025 ms | 16 ms | EvaCol 15.6× |
| Return the same answer with both filters first | 1,249 | 1.025 ms | 13.3 ms | EvaCol 13× |
| Find aliases by name and age, no hits | 0 | 0.025 ms | 1.6 ms | EvaCol 64× |
| Find aliases by name and age, with hits | 102 | 0.4375 ms | 18.8 ms | EvaCol 43× |

<!-- /results:people -->

The [people fixture](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/fixtures.cljs)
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

EvaCol can check the two constant-valued patterns
[before it reads surnames and ages](execution.md#late-materialisation),
because each person has at most one of each. A person may have several
aliases, so the alias queries take a
[different path](https://github.com/day8/evacol/blob/main/DESIGN.md#returning-several-fields).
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
[fixture](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/fixtures.cljs)
gives the 20,000 people the `:follows` reference of DataScript's
benchmark, arranged as the tree that benchmark builds. Each person
follows three others, and everyone but the first has exactly one
follower. The last two queries join on a value that is not a
reference. Neither schema declares an index, and each library keeps
its own index on a reference.

<!-- results:joins -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find the people an Ivan follows | 2,502 | 3.5 ms | 7.5 ms | EvaCol 2.14× |
| Return those people with their ages | 2,502 | 3.9 ms | 10.3 ms | EvaCol 2.64× |
| Find the people who follow an Ivan | 2,499 | 2.6 ms | 6.1 ms | EvaCol 2.35× |
| Find the people two follows away from an Ivan | 2,502 | 4.7 ms | 9.3 ms | EvaCol 1.98× |
| Find the men an Ivan follows | 1,252 | 3.2 ms | 11 ms | EvaCol 3.44× |
| Return the same answer starting from the men | 1,252 | 10.2 ms | 16.9 ms | EvaCol 1.66× |
| Return every follow with the age of the person followed | 19,999 | 24.8 ms | 33.1 ms | EvaCol 1.33× |
| Find everyone with the surname of person 1 | 645 | 0.725 ms | 2.45 ms | EvaCol 3.38× |
| Find pairs of Ivans who are the same age | 30,327 | 482.4 ms | 269 ms | DataScript 1.79× |

<!-- /results:joins -->

EvaCol had the lower median on every join through the reference
that begins with the 2,500 people named Ivan. From an Ivan to the
people that Ivan follows, `:follows` is read by entity ID. From an
Ivan to that Ivan's followers the lookup is by value, through the
reverse index that every reference has. The lookup by value was the
quicker of the two in this run, at 2.6 ms against 3.5 ms. A second
step along the reference added 1.2 ms, and the age of the person
reached added 0.4 ms.

The fifth and sixth rows return the same 1,252 pairs, the men an Ivan
follows. Their clauses are the same and only the order differs.

```clojure
;; The fifth row begins with the Ivans.
[:find ?e ?f
 :where [?e :name "Ivan"] [?e :follows ?f] [?f :sex :male]]

;; The sixth row begins with the men.
[:find ?e ?f
 :where [?f :sex :male] [?e :follows ?f] [?e :name "Ivan"]]
```

EvaCol runs the clauses
[in the order written](execution.md#clause-order), and each step
extends every binding that the step before it produced. About 10,000
of the 20,000 people are men, so the second order carries four times
as many bindings into the join as the first. It took 10.2 ms where the
first took 3.2 ms. DataScript also took longer in the second order,
16.9 ms against 11 ms.

The seventh row has no clause that narrows it. It reads all 19,999
follows and returns each with the age of the person followed. The two
libraries were closest on it among the joins through the reference:
24.8 ms in EvaCol against 33.1 ms. On the 2,000-person database they
were within a tenth of each other.

The last two rows join on a value that is not a reference, and
neither database indexes it. To find everyone with the surname of
person 1, EvaCol has one surname to look for, and it
[scans the surname column once](execution.md#arrangements). Pairing
the Ivans of the same age costs far more. The join on age extends
each of the 2,500 Ivans to all 200 people of that age, about 500,000
candidate pairs. The test on the second name and the comparison of
IDs then reduce them to 30,327. EvaCol builds an
[arrangement](execution.md#arrangements) of the age column to find
those people, and it still creates a binding for every candidate.
DataScript had the lower median on this query at both sizes, by 1.79×
at 20,000 people.

[How a query runs](execution.md#joins) describes the access path that
each direction of a join takes and what it costs.

### Fetching a page of records { #fetching-a-page-of-records }

`pull-many` fetches names, ages and salaries for IDs the application
already has, in the caller's order. EvaCol had the lower median for a
40-row viewport and for a 1,024-row export from the same 20,000 people.
Scattered IDs cost it more than consecutive ones at both sizes.

<!-- results:pulls -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Fetch 40 consecutive IDs | 7.813 µs | 67.19 µs | EvaCol 8.6× |
| Fetch 40 scattered IDs | 41.41 µs | 73.44 µs | EvaCol 1.77× |
| Fetch 1,024 consecutive IDs | 0.1125 ms | 1.8 ms | EvaCol 16× |
| Fetch 1,024 scattered IDs | 0.1938 ms | 3.05 ms | EvaCol 15.7× |

<!-- /results:pulls -->

[Pull many](pull.md#pull-many) describes how EvaCol reads a batch of
IDs.

### Fetching records with the records they refer to { #nested-pulls }

A [nested pull](pull.md#nested) returns each entity together with the
entities it refers to. The fixture is the 20,000 people of the
[joins](#joins-between-entities) with their reference stored in both
directions. Each person follows three others, and each person's one
follower is also their single-valued `:leader`. A pull can then go up
to one leader, down to the three people followed, or along either
reference to its end. Both libraries get the same pattern, which asks
for the ID and the name at every level, and the two results must agree
before either is timed.

<!-- results:nested -->

| Operation | Maps returned | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Fetch 40 people, each with their leader | 79 | 0.008008 ms | 0.1 ms | EvaCol 12.5× |
| Fetch the same 40 people with one call each | 79 | 91.41 µs | 96.88 µs | EvaCol 1.06× |
| Fetch 1,024 people, each with their leader | 2,047 | 0.1125 ms | 2.35 ms | EvaCol 20.9× |
| Fetch 1,024 scattered people, each with their leader | 2,047 | 0.275 ms | 4.05 ms | EvaCol 14.7× |
| Build the same 1,024 maps from two flat pulls | 2,047 | 0.6625 ms | — | — |
| Fetch 1,024 people, each with the three they follow | 4,096 | 0.35 ms | 6.2 ms | EvaCol 17.7× |
| Fetch 1,024 people, each with the three they lead | 4,096 | 0.5375 ms | 10 ms | EvaCol 18.6× |
| Fetch 1,024 people, each with every leader above them | 6,625 | 0.3937 ms | 11.7 ms | EvaCol 29.7× |
| Fetch one person with everyone below them | 1,093 | 0.3625 ms | 2.65 ms | EvaCol 7.31× |

<!-- /results:nested -->

EvaCol had the lower median on every pull of a batch, by 7 to 30
times. `d/pull-many` reads
[one level of the pattern at a time](pull.md#nested-batches) for the
whole request. For the third row it reads the names and the leaders of
the 1,024 people, sorts the 341 leaders they share between them and
reads those names in a second pass. Each leader's map is built once
and placed in the result of everyone that person leads.

The second row asks for the first row's 40 people with a separate
`d/pull` for each. One entity leaves no batch to read together, and
the two libraries were level on it, at 91.41 µs and 96.88 µs for the
40 calls.

The fifth row builds the result of the third without a nested pattern:
one flat `d/pull-many` for the people, a second for their leaders and
a merge in application code. It took 0.6625 ms, about six times as
long as the nested pull.

The sixth and seventh rows follow a reference that leads to several
people. The sixth goes forwards, to the three people each person
follows. The seventh goes
[backwards](pull.md#reverse) along `:leader`, to the three people each
person leads, through the reverse index. Going backwards took about
one and a half times as long as going forwards.

The last two rows are [recursive](pull.md#recursion). The eighth
returns each of the 1,024 people with their leader, that leader's
leader and so on up to the first person. That is 6,625 maps of 1,024
people. EvaCol builds each person's map once, and everyone below a
person holds the same map. The ninth returns one person with the 1,092
people below them.

The two libraries give the same pattern different shapes. EvaCol
returns the people followed or led as a set of maps and DataScript
returns a vector, so the harness compares the vectors as sets.
[A nested pull returns different shapes](datascript.md#nested-pull)
lists the other differences.

## Fresh queries and transactions { #fresh-queries-and-transactions }

On a second fixture of 16,384 employees, EvaCol had the lower median
for the load, the pull, the single edit and each of the four rows that
run a fresh query. The single-value edit was the closest of them.

<!-- results:employees -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Load employees in a single transaction | 20 ms | 257.4 ms | EvaCol 12.9× |
| Fetch one complete employee by ID | 1.318 µs | 3.101 µs | EvaCol 2.35× |
| Change one value | 10.16 µs | 11.72 µs | EvaCol 1.15× |
| Find all engineers by indexed department | 1.181 ms | 1.8 ms | EvaCol 1.52× |
| Find employees earning at least $140,000 | 0.9688 ms | 7.85 ms | EvaCol 8.1× |
| Find engineers earning at least $100,000 | 1.112 ms | 6.2 ms | EvaCol 5.57× |
| Give one raise, then find eligible engineers | 1.15 ms | 6.25 ms | EvaCol 5.43× |

<!-- /results:employees -->

The fixture has two facts per employee. One in four works in
Engineering. Both databases index department and leave salary
unindexed. The last two rows list the engineers earning at least
$100,000. In the last row, employee 1 first gets a raise from $67,919
to $110,000, so the list grows by one.

### The code behind the raise { #the-code-behind-the-raise }

The fixture builds 16,384 employees, each with a department and a
salary, and loads the same rows into an EvaCol database and a
DataScript database. The benchmark fixture has its own attribute
names: `:dept` holds a string and the salary is `:pay`, where the
other pages use a keyword for `:dept` and call the salary `:salary`.
The code below shows the fixture, the query and the edit that the
benchmark runs for the last row, for both libraries. The
[benchmark build](https://github.com/day8/evacol/blob/main/bench/datascript/shadow-cljs.edn)
supplies the two ClojureScript namespaces. The
[harness](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/browser.cljs)
uses the same inputs.

```clojure
(require '[evacol.core :as d])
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

A count grouped by an indexed attribute needs no scan in EvaCol. It
reads the sizes of the sets in that attribute's reverse index, which is
one of the [count shortcuts](execution.md#count-shortcuts). A predicate
on another attribute removes the shortcut, because the reverse index on
department says nothing about salary. The query then has to test
salaries and
[count the matching department codes](https://github.com/day8/evacol/blob/main/DESIGN.md#counting-a-selection-by-department).
EvaCol had the lower median in both cases, by a wider margin without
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

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Count employees in two indexed departments | 0.001111 ms | 28.3 ms | EvaCol 25500× |
| Count people earning at least $100,000 by department | 0.1297 ms | 31.4 ms | EvaCol 242× |
| Count employees in 16 teams without an index | 0.09375 ms | 31.3 ms | EvaCol 334× |
| Count employees in 1,024 teams without an index | 3.467 ms | 36.6 ms | EvaCol 10.6× |

<!-- /results:groups -->

The last two rows use separate databases of the same size with one team
attribute per employee and no reverse index. Every team has the same
number of members. They show how the number of groups affects the work
of building a result.

## The cost of transactions, singly and in batches { #how-much-does-each-transaction-cost }

DataScript was faster at individual inserts and removals. EvaCol was
faster when the same people were added in one transaction, and the two
libraries were nearly equal when the removals were made in one
transaction.

<!-- results:writes -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Add people, one transaction per fact | 45.4 ms | 31.9 ms | DataScript 1.42× |
| Add people, one transaction per person | 33.7 ms | 23.9 ms | DataScript 1.41× |
| Add people, 64 per transaction | 20.8 ms | 19.1 ms | DataScript 1.09× |
| Add people in one transaction | 2.2 ms | 18.5 ms | EvaCol 8.41× |
| Remove odd IDs individually in order | 42.1 ms | 13.5 ms | DataScript 3.12× |
| Remove odd IDs individually in scattered order | 45.8 ms | 16.7 ms | DataScript 2.74× |
| Remove odd IDs in one transaction | 12.2 ms | 12.8 ms | EvaCol 1.05× |

<!-- /results:writes -->

The [write fixture](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/workloads.cljs)
adds five facts per person, in a fixed order. Each of the first four rows
builds the same database of 1,024 people. Each of the last three starts
with that database and removes every odd ID. Times cover **all transactions
in the row**. The interactive comparison also has the 128-person run.

EvaCol had the shortest bulk load. Its
[initial loader](values.md#load-an-initial-batch) packs the columns
directly from the staged additions. These timings cover a vector loaded
before any query is active. With separate transactions, each new
database [must leave its parent intact](blocks.md#updating). Changing
several attributes of a person in one transaction also lets the
[entity directory](ea.md#entity-directory) publish a single final field
set for that person. A batch suits edits whose readers can wait for the
whole transaction.

### The effect of a smaller block { #does-a-smaller-block-help }

With 64 rows per block in place of the default 512, removing people
one at a time took a little over half as long in EvaCol. Adding them
one at a time took a little longer.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 33.7 ms | 35.4 ms |
| Remove odd IDs individually in scattered order | 45.8 ms | 25.4 ms |

<!-- /results:blocks -->

These EvaCol controls change only the target
[block size](blocks.md#block-size). The same 1,024 people are added, or
half of them removed. A smaller block can reduce copying during an
edit. It can also mean visiting more blocks during a scan, which this
table does not time. A choice of block size needs both workloads
measured.

### Creating entities whose IDs the database allocates { #new-entities }

A transaction can leave the choice of an ID to the database, with a
[map that has no `:db/id`](values.md#new-entities) or with a
[temporary ID](values.md#temporary-ids). Both libraries accept the
same transactions here and allocate the same IDs. The people are those
of the write cases above, as entity maps of five facts each. In the
last two rows each person also follows up to three others, named by
their temporary IDs. The last row starts from a database that already
holds 1,024 such people, and the others start from an empty one. The
final facts of both libraries are compared before either is timed.

<!-- results:create -->

<!-- /results:create -->

The next table is EvaCol alone. It sets each case beside the same
people added with IDs chosen in advance, so the difference in a row is
what allocation costs.

<!-- results:explicit -->

<!-- /results:explicit -->

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 30.6 ms. One raise followed by a
read of the view took 0.02246 ms, and one raise followed by a fresh
query took 1.15 ms.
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

The following table compares two **EvaCol** strategies. The first
row is a one-time setup cost. Each of the other rows includes the edit.

<!-- results:views -->

| Operation | 4,096 employees | 16,384 employees |
| --- | ---: | ---: |
| Create the eligible engineers view | 6 ms | 30.6 ms |
| Give one raise and read the maintained result | 0.01934 ms | 0.02246 ms |
| Give one raise, then find eligible engineers | 0.25 ms | 1.15 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 30.6 ms to build. Each edit and read costs 0.02246 ms versus 1.15 ms for a fresh EvaCol query. At that rate, **28 edits and reads** would recover the build cost.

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

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Change one value | 8.203 µs | 12.11 µs | EvaCol 1.48× |
| Edit and run the three-field query again | 1.025 ms | 15.1 ms | EvaCol 14.7× |
| Build the three-field result as a view | 31.1 ms | — | — |
| Apply one edit with that view active | 18.36 µs | — | — |
| Read the existing view and its result count | 0.1617 µs | — | — |
| Edit and read the maintained three-field result | 18.36 µs | — | — |

<!-- /results:peopleViews -->

In the 20,000-person fixture, one edit removes a person from the
three-attribute result. Each row is a separate measurement. The last
row times the entire edit and read together. The read accesses a
persistent set and counts its rows. Rendering all 1,248 remaining rows
would add work. The fresh-query row compares fresh execution across the
two libraries. The final row, set against the fresh-query row, shows
what paying for a view up front buys.

## Graph reachability { #graph-reachability }

After one edge is cut, EvaCol updated its
[transitive closure](recursion.md#closure) faster than DataScript
evaluated a recursive rule again, on every shape measured. Building the
closure from nothing was faster in EvaCol on the chains and the two
smaller trees, and faster in DataScript on the two larger trees.

Each case asks which pairs of vertices are connected by one or more
edges. EvaCol builds a closure with `d/closure` and DataScript
evaluates a recursive rule. In the last column EvaCol updates its
existing closure after an edge is cut, while DataScript applies the
same edit and reruns the rule. **Each time pair lists EvaCol /
DataScript.**

<!-- results:graphs -->

| Shape | Pairs | Build | Pairs after cut | Cut and answer |
| --- | ---: | ---: | ---: | ---: |
| Tree of depth 3, 3 children | 102 | 0.4875 ms / 1.6 ms | 89 | 0.1469 ms / 1.6 ms |
| Tree of depth 5, 3 children | 1,641 | 6.3 ms / 6.9 ms | 1,520 | 0.7781 ms / 6.7 ms |
| Tree of depth 7, 3 children | 21,324 | 100.4 ms / 82.2 ms | 20,231 | 8.459 ms / 70.7 ms |
| Tree of depth 4, 6 children | 5,910 | 20.8 ms / 18.5 ms | 5,651 | 2.788 ms / 17.1 ms |
| 3 chains of 10 edges | 165 | 0.4875 ms / 3.15 ms | 155 | 0.075 ms / 3.5 ms |
| 3 chains of 30 edges | 1,395 | 5.412 ms / 23.09 ms | 1,365 | 0.1563 ms / 22.8 ms |
| 5 chains of 30 edges | 2,325 | 8.95 ms / 29.76 ms | 2,295 | 0.1781 ms / 32.2 ms |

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
`npm run bench:datascript` runs all seven suites in one optimised
browser build. `npm run bench:datascript -- --suite people` is a
shorter run of one suite. The other suites are `employees`, `joins`,
`nested`, `writes`, `create` and `graphs`. If the compiler says that `shadow-cljs` is missing in the
benchmark subdirectory, the command uses the installation in the
repository root.

The [runner](https://github.com/day8/evacol/blob/main/bench/datascript/run.mjs) saves samples and work counters
as JSON under `out/datascript/`. It writes page medians to `all.csv` or
the selected suite's CSV. Repeat runs replace those local outputs.

### A comparison of two EvaCol builds { #compare-two-builds }

The runner can time two builds of EvaCol against each other. The
first compiled script is saved under another name, with
`Copy-Item out/datascript/main.js out/before.js` in PowerShell or
`cp out/datascript/main.js out/before.js` in a POSIX shell. The harness,
fixtures and dependencies stay identical. After the implementation
changes, the saved script is passed as the baseline.

```sh
npm run bench:datascript -- --suite people --baseline out/before.js
```

The runner alternates builds on fresh pages. A positive EvaCol change
in milliseconds means the new build took longer. The difference means
something only when set against the spread of page medians, and a close
result needs repeating.

### How the published numbers are refreshed { #refresh-the-published-numbers }

`npm run bench:datascript -- --record` records a new comparison. It
requires committed library and benchmark sources. It runs every suite
and updates the [CSV](https://github.com/day8/evacol/blob/main/bench/datascript/results.csv),
[run details](https://github.com/day8/evacol/blob/main/bench/datascript/results.json), tables and interactive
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
* The [timing loop](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/timing.cljs)
  alternates which library runs first. Short calls run in batches. Each
  size uses three fresh pages. Each page uses five warmups and 21 samples,
  or two warmups and seven samples for employee loads, writes, new entities,
  three-attribute view builds and graphs. The tables use the median of
  the three page medians. Ratios use those times before display rounding.
* The [workloads](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/workloads.cljs)
  adapt [DataScript's own benchmarks](https://github.com/tonsky/datascript/blob/1.8.1/bench/datascript/bench/datascript.cljc).
  Explicit positive IDs identify the same people across transactions.
  The page pulls, the nested pulls, the new entities and the block-size
  controls are specific to this comparison.
* The harness checks full results outside the timers. The write cases
  compare all final facts against the expected set. The [branching history](testing.md#branching-history)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
