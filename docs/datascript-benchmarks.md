# EvaCol and DataScript timed on the same workloads { #evacol-vs-datascript }

**EvaCol was faster on nearly every fresh query, on grouped counts
and on bulk loads in this run. DataScript was faster at individual
inserts and removals, and at one join that pairs people by a shared
value.** Counting the salaries above $50,000 among 20,000 people took
0.025 ms in EvaCol and 17.7 ms in DataScript. Loading 16,384
employees in a single transaction took 20.7 ms in EvaCol and 254.5 ms
in DataScript. Fetching 1,024 people together with their leaders took
0.1094 ms in EvaCol and 2.2 ms in DataScript. Creating 1,024 people
with temporary IDs in one transaction took 2.3 ms in EvaCol and
39.5 ms in DataScript. Updating 1,024 people from maps keyed by a
unique email address took 14.1 ms in EvaCol and 28.4 ms in DataScript.
Adding 1,024 people with one transaction per person took 29.9 ms in
EvaCol and 21.6 ms in DataScript. The biggest
differences came from how much of the answer the caller needed and
whether it could reuse work from a previous query.

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2026-12-28 · [EvaCol ebc6c0c](https://github.com/day8/evacol/tree/ebc6c0c8a512cc988c9fc13decd20eb64151eadd) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 148 paired cases, EvaCol had the lower median in **135**, DataScript in **13**, and 0 tied. Another 40 measured EvaCol alone.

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
| Count salaries above $50,000 | 1 | 0.025 ms | 17.7 ms | EvaCol 708× |
| Return IDs with salaries above $50,000 | 9,994 | 2.45 ms | 12.3 ms | EvaCol 5.02× |
| Return IDs and salaries above $50,000 | 9,994 | 3.8 ms | 12.4 ms | EvaCol 3.26× |
| Return IDs and salaries using a supplied threshold | 9,994 | 3.9 ms | 13.6 ms | EvaCol 3.49× |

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
| Find IDs for people named Ivan | 2,500 | 0.7 ms | 3.2 ms | EvaCol 4.57× |
| Return IDs and ages for people named Ivan | 2,500 | 1.125 ms | 8.3 ms | EvaCol 7.38× |
| Return IDs and ages for men named Ivan | 1,249 | 0.8 ms | 11.2 ms | EvaCol 14× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 0.975 ms | 14.7 ms | EvaCol 15.1× |
| Return the same answer with both filters first | 1,249 | 0.9 ms | 11.2 ms | EvaCol 12.4× |
| Find aliases by name and age, no hits | 0 | 0.02266 ms | 1.35 ms | EvaCol 59.6× |
| Find aliases by name and age, with hits | 102 | 0.4375 ms | 19.3 ms | EvaCol 44.1× |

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
| Find the people an Ivan follows | 2,502 | 3.6 ms | 7.7 ms | EvaCol 2.14× |
| Return those people with their ages | 2,502 | 4.5 ms | 12.7 ms | EvaCol 2.82× |
| Find the people who follow an Ivan | 2,499 | 3.3 ms | 8.5 ms | EvaCol 2.58× |
| Find the people two follows away from an Ivan | 2,502 | 5.5 ms | 11.9 ms | EvaCol 2.16× |
| Find the men an Ivan follows | 1,252 | 3 ms | 10.3 ms | EvaCol 3.43× |
| Return the same answer starting from the men | 1,252 | 10 ms | 16 ms | EvaCol 1.6× |
| Return every follow with the age of the person followed | 19,999 | 23.8 ms | 29.5 ms | EvaCol 1.24× |
| Find everyone with the surname of person 1 | 645 | 0.6125 ms | 2.3 ms | EvaCol 3.76× |
| Find pairs of Ivans who are the same age | 30,327 | 472.3 ms | 266.5 ms | DataScript 1.77× |

<!-- /results:joins -->

EvaCol had the lower median on every join through the reference
that begins with the 2,500 people named Ivan. From an Ivan to the
people that Ivan follows, `:follows` is read by entity ID. From an
Ivan to that Ivan's followers the lookup is by value, through the
reverse index that every reference has. The two directions cost about
the same, 3.6 ms and 3.3 ms. A second step along the reference added
1.9 ms, and the age of the person reached added 0.9 ms.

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
as many bindings into the join as the first. It took 10 ms where the
first took 3 ms. DataScript also took longer in the second order,
16 ms against 10.3 ms.

The seventh row has no clause that narrows it. It reads all 19,999
follows and returns each with the age of the person followed. The two
libraries were closest on it among the joins through the reference:
23.8 ms in EvaCol against 29.5 ms. On the 2,000-person database
EvaCol's lead was an eighth.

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
DataScript had the lower median on this query at both sizes, by 1.77×
at 20,000 people.

[How a query runs](execution.md#joins) describes the access path that
each direction of a join takes and what it costs.

### Choosing among values, and between clauses { #inputs-and-disjunction }

A [collection input](queries.md#collection-inputs) asks one question
of several values: the people with any of these names, or the names
of these 40 people. An [`or`](queries.md#or) accepts a person on
either of two tests. Both run here on the 20,000 people of the
queries above, and neither schema declares an index except in the row
that says so.

<!-- results:inputs -->
<!-- /results:inputs -->

The first four rows give the collection to the value of the first
pattern, where no index exists. EvaCol answers a short collection
[once for each element](execution.md#strategies), each with the scan
that a constant would get, and adds the rows to one result. A count
for each name comes from the number of matches and builds no rows.
The row with eight pairs is a
[relation input](queries.md#tuple-and-relation-inputs), which binds a
name and an age together.

The two libraries were closest on the 16 surnames. That answer holds
10,328 of the 20,000 people, and most of the time goes to building
its rows in either library. An index on the surname changes little
for the same reason.

A collection of entity IDs reads each attribute by ID, so its cost
follows the number of IDs and not the size of the database. In the
last row the surname is known only after the Ivans are found. EvaCol
reads each Ivan's surname by ID and
[tests it against the collection](execution.md#clause-order).

<!-- results:disjunctions -->
<!-- /results:disjunctions -->

An `or` runs each branch over the bindings that reach it and adds the
results, and a person whom both branches accept counts once. In the
first three rows the `or` is the first clause, so each branch is a
scan of one column. In the last two it follows a pattern that has
bound the person, so each branch reads or tests one value for an Ivan
already found.

A [view](views.md) over either kind of query is updated from the
changed facts alone.

<!-- results:choiceViews -->
<!-- /results:choiceViews -->

Each edit takes one person out of the result. The view rows time
EvaCol alone, since DataScript has no maintained result, and its
fresh query after the same edit is the row to set them against.
[How a view maintains an `or`](differential.md#or) and
[a collection input](differential.md#inputs) describes the work
behind the last row of each group.

### Fetching a page of records { #fetching-a-page-of-records }

`pull-many` fetches names, ages and salaries for IDs the application
already has, in the caller's order. EvaCol had the lower median for a
40-row viewport and for a 1,024-row export from the same 20,000 people.
Scattered IDs cost it more than consecutive ones at both sizes.

<!-- results:pulls -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Fetch 40 consecutive IDs | 7.422 µs | 62.5 µs | EvaCol 8.42× |
| Fetch 40 scattered IDs | 39.06 µs | 67.19 µs | EvaCol 1.72× |
| Fetch 1,024 consecutive IDs | 0.1031 ms | 1.65 ms | EvaCol 16× |
| Fetch 1,024 scattered IDs | 0.2062 ms | 3.2 ms | EvaCol 15.5× |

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
| Fetch 40 people, each with their leader | 79 | 8.789 µs | 96.87 µs | EvaCol 11× |
| Fetch the same 40 people with one call each | 79 | 0.1055 ms | 0.1031 ms | DataScript 1.02× |
| Fetch 1,024 people, each with their leader | 2,047 | 0.1094 ms | 2.2 ms | EvaCol 20.1× |
| Fetch 1,024 scattered people, each with their leader | 2,047 | 0.2656 ms | 3.8 ms | EvaCol 14.3× |
| Build the same 1,024 maps from two flat pulls | 2,047 | 0.65 ms | — | — |
| Fetch 1,024 people, each with the three they follow | 4,096 | 0.3312 ms | 6.6 ms | EvaCol 19.9× |
| Fetch 1,024 people, each with the three they lead | 4,096 | 0.5438 ms | 10.3 ms | EvaCol 18.9× |
| Fetch 1,024 people, each with every leader above them | 6,625 | 0.325 ms | 9.1 ms | EvaCol 28× |
| Fetch one person with everyone below them | 1,093 | 0.2938 ms | 2.2 ms | EvaCol 7.49× |

<!-- /results:nested -->

EvaCol had the lower median on every pull of a batch, by 7 to 28
times. `d/pull-many` reads
[one level of the pattern at a time](pull.md#nested-batches) for the
whole request. For the third row it reads the names and the leaders of
the 1,024 people, sorts the 341 leaders they share between them and
reads those names in a second pass. Each leader's map is built once
and placed in the result of everyone that person leads.

The second row asks for the first row's 40 people with a separate
`d/pull` for each. One entity leaves no batch to read together, and
the two libraries were level on it, at 0.1055 ms and 0.1031 ms for
the 40 calls.

The fifth row builds the result of the third without a nested pattern:
one flat `d/pull-many` for the people, a second for their leaders and
a merge in application code. It took 0.65 ms, about six times as
long as the nested pull.

The sixth and seventh rows follow a reference that leads to several
people. The sixth goes forwards, to the three people each person
follows. The seventh goes
[backwards](pull.md#reverse) along `:leader`, to the three people each
person leads, through the reverse index. Going backwards took about
two thirds longer than going forwards.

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
| Load employees in a single transaction | 20.7 ms | 254.5 ms | EvaCol 12.3× |
| Fetch one complete employee by ID | 1.099 µs | 2.393 µs | EvaCol 2.18× |
| Change one value | 8.203 µs | 9.57 µs | EvaCol 1.17× |
| Find all engineers by indexed department | 1.013 ms | 1.475 ms | EvaCol 1.46× |
| Find employees earning at least $140,000 | 0.775 ms | 6.125 ms | EvaCol 7.9× |
| Find engineers earning at least $100,000 | 0.8688 ms | 4.75 ms | EvaCol 5.47× |
| Give one raise, then find eligible engineers | 0.95 ms | 5.275 ms | EvaCol 5.55× |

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
| Count employees in two indexed departments | 0.0008911 ms | 22 ms | EvaCol 24700× |
| Count people earning at least $100,000 by department | 0.1234 ms | 33.6 ms | EvaCol 272× |
| Count employees in 16 teams without an index | 0.0875 ms | 29 ms | EvaCol 331× |
| Count employees in 1,024 teams without an index | 3.533 ms | 38.2 ms | EvaCol 10.8× |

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
| Add people, one transaction per fact | 43.9 ms | 29.6 ms | DataScript 1.48× |
| Add people, one transaction per person | 29.9 ms | 21.6 ms | DataScript 1.38× |
| Add people, 64 per transaction | 16.4 ms | 17.3 ms | EvaCol 1.05× |
| Add people in one transaction | 2.1 ms | 17.2 ms | EvaCol 8.19× |
| Remove odd IDs individually in order | 44.8 ms | 14.8 ms | DataScript 3.03× |
| Remove odd IDs individually in scattered order | 43.8 ms | 16.3 ms | DataScript 2.69× |
| Remove odd IDs in one transaction | 11.8 ms | 13.3 ms | EvaCol 1.13× |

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
one at a time took about three fifths as long in EvaCol. Adding them
one at a time took about a fifth longer.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 29.9 ms | 35.6 ms |
| Remove odd IDs individually in scattered order | 43.8 ms | 27.8 ms |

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

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Create people with temporary IDs in one transaction | 2.3 ms | 39.5 ms | EvaCol 17.2× |
| Create people from maps with no ID in one transaction | 2 ms | 39 ms | EvaCol 19.5× |
| Create people with temporary IDs, one transaction per person | 32.5 ms | 39.6 ms | EvaCol 1.22× |
| Create people who follow each other in one transaction | 3.4 ms | 58.9 ms | EvaCol 17.3× |
| Create as many again in a database that holds them | 29.6 ms | 62 ms | EvaCol 2.09× |

<!-- /results:create -->

EvaCol had the lower median in every row. The loads into an empty
database go through its
[initial loader](values.md#load-an-initial-batch), which packs each
column once, and DataScript took 17 to 20 times as long.
With one transaction per person only the first transaction can use the
loader, and EvaCol's lead was a fifth. The last row is one ordinary
transaction on a database that already holds 1,024 people, and EvaCol
took half as long.

The next table is EvaCol alone. It sets each case beside the same
people added with IDs chosen in advance, so the difference in a row is
what allocation costs.

<!-- results:explicit -->

| EvaCol alone | IDs from the database | Explicit IDs |
| --- | ---: | ---: |
| Create people with temporary IDs in one transaction | 2.3 ms | 2.1 ms |
| Create people with temporary IDs, one transaction per person | 32.5 ms | 33.5 ms |
| Create people who follow each other in one transaction | 3.4 ms | 3.2 ms |
| Create as many again in a database that holds them | 29.6 ms | 26.1 ms |

<!-- /results:explicit -->

Allocation added about a tenth to the transaction on an existing
database and 0.2 ms to each of the two loads. The row with one
transaction per person is within the variation between pages. EvaCol stages each new entity
under a slot number until it has read the whole transaction, because
the ID must be above every explicit ID in the transaction. A temporary
ID is looked up in a map each time it is mentioned, and a map with no
ID needs no lookup.

### Naming entities by a unique value { #lookup-refs-and-upserts }

A transaction can name an entity by a value instead of an ID, with a
[lookup ref](values.md#lookup-refs) or with an entity map that carries
an [upsert value](values.md#upsert). In this suite each of the people
of the write cases also has an email address, which is unique and
upserts in EvaCol and is `:db.unique/identity` in DataScript. Each
write case names every person once and gives them a new salary, in a
database that already holds all of them. Two rows differ: one starts
with half of the people and creates the rest, and one loads everyone
into an empty database. Both libraries accept the same transactions,
and their final facts are compared before either is timed.

<!-- results:keyed -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Update everyone from maps keyed by email, in one transaction | 14.1 ms | 28.4 ms | EvaCol 2.01× |
| The same maps, each with a temporary ID | 12.5 ms | 25.9 ms | EvaCol 2.07× |
| Update everyone by email, one transaction per person | 17.9 ms | 28 ms | EvaCol 1.56× |
| Maps keyed by email, each referring to an earlier map | 21.1 ms | 36.7 ms | EvaCol 1.74× |
| The first 128 people as maps keyed by email, each referring to later maps | 2.8 ms | 315.2 ms | EvaCol 113× |
| Update half of the people and create the other half | 16.9 ms | 35 ms | EvaCol 2.07× |
| Load people keyed by email into an empty database | 5.3 ms | 88.7 ms | EvaCol 16.7× |
| Set a value by lookup ref, one transaction per person | 13.5 ms | 18.6 ms | EvaCol 1.38× |
| Set a value by lookup ref for everyone in one transaction | 7.2 ms | 13.7 ms | EvaCol 1.9× |
| Fetch 1,024 scattered people by lookup ref | 0.7188 ms | 6.45 ms | EvaCol 8.97× |

<!-- /results:keyed -->

EvaCol had the lower median in every row. Where everyone is updated
from maps in one transaction, with or without temporary IDs, it took
half as long as DataScript. EvaCol reads such a transaction on its
ordinary ordered path and finds the entity of each map with one
lookup in the
[reverse index](indexes.md#references-and-unique-attributes-are-always-indexed)
of the email attribute. The load into an empty database goes through
the [initial loader](values.md#load-an-initial-batch) and took a
seventeenth of DataScript's time. Fetching 1,024 people by lookup ref
took a ninth.

The fifth row is the one large difference. Each of its 128 maps has a
temporary ID and lists the people it follows by their temporary IDs,
and the maps of those people come later in the transaction. DataScript
gives a temporary ID a new entity ID when it first meets it as a
reference. When a later map shows that the ID belongs to an existing
person, it reads the transaction again from the start, once for each
such ID, so its time grows with the square of the batch. A separate
run with all 1,024 people written this way took DataScript 18.3
seconds, which is why the row stops at 128. EvaCol stages such a
reference under a placeholder and replaces the placeholder when the
map arrives. Maps that refer only to earlier maps, as in the fourth
row, need no second reading in either library.

The next table is EvaCol alone. It sets each case beside the same
edits with every person named by ID, so the difference in a row is
what naming by a value costs.

<!-- results:keyedIds -->

| EvaCol alone | Named by email | Named by ID |
| --- | ---: | ---: |
| Update everyone from maps keyed by email, in one transaction | 14.1 ms | 8.7 ms |
| Update everyone by email, one transaction per person | 17.9 ms | 13.1 ms |
| Maps keyed by email, each referring to an earlier map | 21.1 ms | 19.3 ms |
| The first 128 people as maps keyed by email, each referring to later maps | 2.8 ms | 1.3 ms |
| Set a value by lookup ref, one transaction per person | 13.5 ms | 11.1 ms |
| Set a value by lookup ref for everyone in one transaction | 7.2 ms | 6.2 ms |
| Fetch 1,024 scattered people by lookup ref | 0.7188 ms | 0.2469 ms |

<!-- /results:keyedIds -->

Naming everyone by email in one transaction of maps took 14.1 ms
where explicit IDs took 8.7 ms, so the lookups added about five
microseconds a person. Each map asks the index who holds its address
before any of its facts is staged, and again when the address itself
is staged. With one transaction per person the same work is a smaller
part of the whole, 17.9 ms against 13.1 ms.

A lookup ref costs less than an upsert value, because it is resolved
once. Setting a salary through one took 13.5 ms against 11.1 ms with
one transaction per person, and 7.2 ms against 6.2 ms in a single
transaction. The maps with forward references took twice as long as
their twin, 2.8 ms against 1.3 ms for 128 people, which is the price
of the placeholders. A pull by lookup ref took about three times as
long as the same pull by ID, 0.72 ms against 0.25 ms for 1,024
people. The pull by ID reads sorted IDs in batches, and each lookup
ref adds one probe of the index before that.

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 23.8 ms. One raise followed by a
read of the view took 0.01895 ms, and one raise followed by a fresh
query took 0.95 ms.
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
| Create the eligible engineers view | 6.4 ms | 23.8 ms |
| Give one raise and read the maintained result | 0.0207 ms | 0.01895 ms |
| Give one raise, then find eligible engineers | 0.2875 ms | 0.95 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 23.8 ms to build. Each edit and read costs 0.01895 ms versus 0.95 ms for a fresh EvaCol query. At that rate, **26 edits and reads** would recover the build cost.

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
| Change one value | 7.813 µs | 11.33 µs | EvaCol 1.45× |
| Edit and run the three-field query again | 0.9 ms | 13.1 ms | EvaCol 14.6× |
| Build the three-field result as a view | 27.5 ms | — | — |
| Apply one edit with that view active | 16.8 µs | — | — |
| Read the existing view and its result count | 0.1526 µs | — | — |
| Edit and read the maintained three-field result | 15.63 µs | — | — |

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
| Tree of depth 3, 3 children | 102 | 0.65 ms / 1.838 ms | 89 | 0.1969 ms / 1.7 ms |
| Tree of depth 5, 3 children | 1,641 | 9 ms / 10.6 ms | 1,520 | 1.034 ms / 8.3 ms |
| Tree of depth 7, 3 children | 21,324 | 141.3 ms / 116.5 ms | 20,231 | 11.19 ms / 103.8 ms |
| Tree of depth 4, 6 children | 5,910 | 31.4 ms / 26.9 ms | 5,651 | 5.044 ms / 28.8 ms |
| 3 chains of 10 edges | 165 | 0.8 ms / 5.237 ms | 155 | 0.09688 ms / 4.7 ms |
| 3 chains of 30 edges | 1,395 | 7.775 ms / 34.32 ms | 1,365 | 0.2406 ms / 32.7 ms |
| 5 chains of 30 edges | 2,325 | 12.16 ms / 40.99 ms | 2,295 | 0.2469 ms / 43.9 ms |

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
`npm run bench:datascript` runs all nine suites in one optimised
browser build. `npm run bench:datascript -- --suite people` is a
shorter run of one suite. The other suites are `employees`, `joins`,
`nested`, `writes`, `create`, `keyed`, `choices` and `graphs`. If the compiler says that `shadow-cljs` is missing in the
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

Windows · Intel(R) Core(TM) Ultra 9 275HX · Node v26.13.0 · headless Chromium 147.0.7727.15

<!-- /results:machine -->

* Both libraries run in the same optimised ClojureScript build. Optional
  WebAssembly SIMD was off. The [Node benchmark](measurements.md#when-to-materialise)
  uses DataScript's JavaScript API separately.
* The [timing loop](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/timing.cljs)
  alternates which library runs first. Short calls run in batches. Each
  size uses three fresh pages. Each page uses five warmups and 21 samples,
  or two warmups and seven samples for employee loads, writes, new entities,
  transactions that name entities by value, three-attribute view builds
  and graphs. The tables use the median of
  the three page medians. Ratios use those times before display rounding.
* The [workloads](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/workloads.cljs)
  adapt [DataScript's own benchmarks](https://github.com/tonsky/datascript/blob/1.8.1/bench/datascript/bench/datascript.cljc).
  Explicit positive IDs identify the same people across transactions.
  The page pulls, the nested pulls, the new entities, the lookup refs
  and upserts, the inputs and disjunctions and the block-size controls
  are specific to this comparison.
* The harness checks full results outside the timers. The write cases
  compare all final facts against the expected set. The [branching history](testing.md#branching-history)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
