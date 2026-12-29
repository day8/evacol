# EvaCol and DataScript timed on the same workloads { #evacol-vs-datascript }

**EvaCol was faster on every fresh query, on grouped counts and on
bulk loads in this run. DataScript was faster at individual inserts
and removals, and at building the closure of the two larger trees.
The two were level on inserts in batches of 64.**
Counting the salaries above $50,000 among 20,000 people took
0.02734 ms in EvaCol and 18.7 ms in DataScript. Loading 16,384
employees in a single transaction took 22 ms in EvaCol and 268.9 ms
in DataScript. Fetching 1,024 people together with their leaders took
0.1125 ms in EvaCol and 2.2 ms in DataScript. Creating 1,024 people
with temporary IDs in one transaction took 2.3 ms in EvaCol and
42.5 ms in DataScript. Updating 1,024 people from maps keyed by a
unique email address took 10.8 ms in EvaCol and 21.8 ms in DataScript.
Finding the people with any of 16 surnames among 20,000 took 4.4 ms
in EvaCol and 7.6 ms in DataScript.
Adding 1,024 people with one transaction per person took 29.1 ms in
EvaCol and 20.2 ms in DataScript. The biggest
differences came from how much of the answer the caller needed and
whether it could reuse work from a previous query.

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2026-12-29 · [EvaCol ac6b03d](https://github.com/day8/evacol/tree/ac6b03d8e9db1e04eca30f55a53540a153ef2edb) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 250 paired cases, EvaCol had the lower median in **240**, DataScript in **10**, and 0 tied. Another 88 measured EvaCol alone.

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
| Count salaries above $50,000 | 1 | 0.02734 ms | 18.7 ms | EvaCol 684× |
| Return IDs with salaries above $50,000 | 9,994 | 2.7 ms | 12.9 ms | EvaCol 4.78× |
| Return IDs and salaries above $50,000 | 9,994 | 4.5 ms | 14.3 ms | EvaCol 3.18× |
| Return IDs and salaries using a supplied threshold | 9,994 | 4.7 ms | 16.4 ms | EvaCol 3.49× |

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
| Find IDs for people named Ivan | 2,500 | 0.6875 ms | 2.65 ms | EvaCol 3.85× |
| Return IDs and ages for people named Ivan | 2,500 | 1.075 ms | 8.1 ms | EvaCol 7.53× |
| Return IDs and ages for men named Ivan | 1,249 | 0.75 ms | 10.8 ms | EvaCol 14.4× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 0.925 ms | 14.5 ms | EvaCol 15.7× |
| Return the same answer with both filters first | 1,249 | 0.95 ms | 13.9 ms | EvaCol 14.6× |
| Find aliases by name and age, no hits | 0 | 0.02305 ms | 1.25 ms | EvaCol 54.2× |
| Find aliases by name and age, with hits | 102 | 0.4375 ms | 21 ms | EvaCol 48× |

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
| Return those people with their ages | 2,502 | 4.6 ms | 12.6 ms | EvaCol 2.74× |
| Find the people who follow an Ivan | 2,499 | 3.2 ms | 8.6 ms | EvaCol 2.69× |
| Find the people two follows away from an Ivan | 2,502 | 5 ms | 10.8 ms | EvaCol 2.16× |
| Find the men an Ivan follows | 1,252 | 3 ms | 10.7 ms | EvaCol 3.57× |
| Return the same answer starting from the men | 1,252 | 9.9 ms | 16.8 ms | EvaCol 1.7× |
| Return every follow with the age of the person followed | 19,999 | 24.7 ms | 31.7 ms | EvaCol 1.28× |
| Find everyone with the surname of person 1 | 645 | 0.6375 ms | 2.05 ms | EvaCol 3.22× |
| Find pairs of Ivans who are the same age | 30,327 | 189.1 ms | 229.5 ms | EvaCol 1.21× |

<!-- /results:joins -->

EvaCol had the lower median on every join through the reference
that begins with the 2,500 people named Ivan. From an Ivan to the
people that Ivan follows, `:follows` is read by entity ID. From an
Ivan to that Ivan's followers the lookup is by value, through the
reverse index that every reference has. The two directions took
3.6 ms and 3.2 ms. A second step along the reference added 1.4 ms,
and the age of the person reached added 1 ms.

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
as many bindings into the join as the first. It took 9.9 ms where
the first took 3 ms. DataScript also took longer in the second
order, 16.8 ms against 10.7 ms.

The seventh row has no clause that narrows it. It reads all 19,999
follows and returns each with the age of the person followed. EvaCol's
lead on it was small in this run: 24.7 ms against 31.7 ms, and 1.913 ms
against 2.063 ms on the 2,000-person database.

The last two rows join on a value that is not a reference, and
neither database indexes it. To find everyone with the surname of
person 1, EvaCol has one surname to look for, and it
[scans the surname column once](execution.md#arrangements). Pairing
the Ivans of the same age costs far more. The join on age extends
each of the 2,500 Ivans to all 200 people of that age, about 500,000
candidate pairs. The test on the second name and the comparison of
IDs then reduce them to 30,327. EvaCol groups the Ivans by age and
[reads the age column once](execution.md#arrangements) to find those
people, and it still creates a binding for every candidate. The query
took 189.1 ms in EvaCol and 229.5 ms in DataScript, the longest in
the table for both.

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

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find people with either of two names | 5,000 | 2.575 ms | 4.4 ms | EvaCol 1.71× |
| Return IDs, surnames and ages for men with either name | 2,498 | 1.725 ms | 15.4 ms | EvaCol 8.93× |
| Count the people with each of three names | 3 | 0.1375 ms | 13 ms | EvaCol 94.5× |
| Find people who match one of eight pairs of name and age | 176 | 1.888 ms | 25.1 ms | EvaCol 13.3× |
| Return IDs and surnames for 16 surnames | 10,328 | 4.4 ms | 7.6 ms | EvaCol 1.73× |
| The same 16 surnames, with the surname indexed | 10,328 | 4.45 ms | 7.7 ms | EvaCol 1.73× |
| Return names and ages for 40 scattered IDs | 40 | 0.1406 ms | 3.637 ms | EvaCol 25.9× |
| Return names and ages for 1,024 scattered IDs | 1,024 | 2.188 ms | 6.95 ms | EvaCol 3.18× |
| Return salaries of the Ivans with one of 16 surnames | 1,291 | 4.388 ms | 10.4 ms | EvaCol 2.37× |

<!-- /results:inputs -->

The first four rows give the collection to the value of the first
pattern, where no index exists. EvaCol answers a short collection
[once for each element](execution.md#strategies), each with the scan
that a constant would get, and adds the rows to one result. A count
for each name comes from the number of matches and builds no rows.
The row with eight pairs is a
[relation input](queries.md#tuple-and-relation-inputs), which binds a
name and an age together.

The two libraries were closest on the largest answers: 5,000 people
for the two names and 10,328 for the 16 surnames. Most of the time
there goes to building the rows, in either library, and an index on
the surname changes little for the same reason.

A collection of entity IDs reads each attribute by ID, so its cost
follows the number of IDs and not the size of the database. In the
last row the surname is known only after the Ivans are found. EvaCol
reads each Ivan's surname by ID and
[tests it against the collection](execution.md#clause-order).

<!-- results:disjunctions -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find people named Ivan or aged 35 | 2,677 | 1.825 ms | 4.5 ms | EvaCol 2.47× |
| Count people named Ivan or aged 35 | 1 | 2.838 ms | 6 ms | EvaCol 2.11× |
| Return surnames and ages of men named Ivan or surnamed L7 | 1,523 | 3.275 ms | 17.7 ms | EvaCol 5.4× |
| Return salaries of Ivans under 20 or paid over $90,000 | 684 | 1.625 ms | 11.9 ms | EvaCol 7.32× |
| Find Ivans aged 35 or known as A3 | 678 | 6.95 ms | 19 ms | EvaCol 2.73× |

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

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Edit and run the two-name query again | 2.512 ms | 4.4 ms | EvaCol 1.75× |
| Build the two-name result as a view | 45 ms | — | — |
| Edit and read the maintained two-name result | 20.31 µs | — | — |
| Edit and run the name-or-age query again | 2 ms | 5.2 ms | EvaCol 2.6× |
| Build the name-or-age result as a view | 5.7 ms | — | — |
| Edit and read the maintained name-or-age result | 27.73 µs | — | — |

<!-- /results:choiceViews -->

Each edit takes one person out of the result. The view rows time
EvaCol alone, since DataScript has no maintained result, and its
fresh query after the same edit is the row to set them against.
[How a view maintains an `or`](differential.md#or) and
[a collection input](differential.md#inputs) describes the work
behind the last row of each group.

### Clauses named by a rule { #rules }

A [rule](queries.md#rules) names a group of clauses, and a query
calls it where it would have written them. Both libraries take the
same rules as the `%` input. Each query below runs on the 20,000
people of the queries above, and the row beneath it is the same query
with its clauses written out.

<!-- results:rules -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return IDs, surnames and ages for men named Ivan, with two tests as rules | 1,249 | 0.85 ms | 15.5 ms | EvaCol 18.2× |
| The same query with its clauses written out | 1,249 | 0.8 ms | 10.8 ms | EvaCol 13.5× |
| The same answer through one rule that calls the other two | 1,249 | 0.75 ms | 10.8 ms | EvaCol 14.4× |
| That query written out, both tests first | 1,249 | 0.75 ms | 9.1 ms | EvaCol 12.1× |
| Find people named Ivan or aged 35, as a rule of two definitions | 2,677 | 2.012 ms | 6.2 ms | EvaCol 3.08× |
| The same query written as an or | 2,677 | 2.075 ms | 5.3 ms | EvaCol 2.55× |
| Find Ivans aged 35 or known as A3, as a rule of two definitions | 678 | 7.4 ms | 21.2 ms | EvaCol 2.86× |
| The same query written as an or-join | 678 | 7.05 ms | 19.4 ms | EvaCol 2.75× |

<!-- /results:rules -->

EvaCol [replaces each call by the clauses of its rule](queries.md#rules)
when it compiles the query, and keeps the compiled steps for the
query and its rules. A query with rules then runs the steps of the
query written out, so nothing in the query separates the two rows of
a pair. On each of the three pages, the two EvaCol times of every
pair at 20,000 people were within a tenth of each other. At 2,000
people the first three pairs were as close. In the last pair the
query with the rule was the slower on all three pages, by 8% to 31%,
which the steps do not account for, since they are the same. A rule
of two definitions becomes an
[`or-join`](queries.md#or-join) with a branch for each, so the last
two pairs are the [disjunctions above](#inputs-and-disjunction) under
another name.

DataScript evaluates a rule while the query runs. Its first three
queries with rules took longer than the query written out on every
page, at both sizes. The last did so on every page at 2,000 people,
and on one page of the three at 20,000.

A [view](views.md) over a query with rules is the view of the query
written out, and is updated from the changed facts alone.

<!-- results:ruleViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Edit and run the query of one-definition rules again | 0.85 ms | 14.6 ms | EvaCol 17.2× |
| Build its result as a view | 25 ms | — | — |
| Edit and read the maintained result | 14.84 µs | — | — |
| Edit and run the query of the two-definition rule again | 2.1 ms | 6.3 ms | EvaCol 3× |
| Build its result as a view | 6.3 ms | — | — |
| Edit and read the maintained result | 23.44 µs | — | — |

<!-- /results:ruleViews -->

The first edit takes one man named Ivan out of the result of the
first query above, and the second takes one person out of the result
of the fifth. The view rows time EvaCol alone, since DataScript has
no maintained result, and its fresh query with the same rules after
the same edit is the row to set them against.

### A value that may be absent, and maps in the rows { #optional-values }

[`get-else`](queries.md#get-else) binds the value of an attribute or
a default, and [`missing?`](queries.md#missing) finds the entities
with no value. A [pull expression](queries.md#pull-in-find) puts an
entity's map in each row. All three run here on the 20,000 people of
the [nested pulls](#nested-pulls), with the salary of every fourth
person left out.

<!-- results:optionalValues -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return every person with their salary, or 0 | 20,000 | 10 ms | 109.8 ms | EvaCol 11× |
| Count people whose salary, or 0, is under $50,000 | 1 | 16.49 ms | 109.8 ms | EvaCol 6.66× |
| Find the people with no salary | 5,000 | 5.675 ms | 46 ms | EvaCol 8.11× |

<!-- /results:optionalValues -->

The first row returns a row for every person, 15,000 of them with a
salary and 5,000 with the default. EvaCol reads the salary as
[one more output column](execution.md#late-materialisation) of the
person, so each row costs about what a row costs when a plain pattern
reads the salary. The count tests the defaulted
value with a predicate, which a column cannot do, and runs
[step by step](execution.md#clause-order). `missing?` is a negated
pattern and is timed as one.

<!-- results:pulledRows -->

| Operation | Rows | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return a map of three attributes for each of 40 people | 40 | 0.175 ms | 1.722 ms | EvaCol 9.84× |
| The same map for 1,024 scattered people | 1,024 | 2.787 ms | 7.75 ms | EvaCol 2.78× |
| Return a map with the leader inside for each of 40 people | 40 | 0.2008 ms | 2.006 ms | EvaCol 9.99× |
| The same nested map for 1,024 scattered people | 1,024 | 3.938 ms | 12.4 ms | EvaCol 3.15× |
| Return a map of three attributes for everyone named Ivan | 2,500 | 4.75 ms | 15.8 ms | EvaCol 3.33× |
| Return a map with the leader inside for everyone named Ivan | 2,500 | 7.1 ms | 24.2 ms | EvaCol 3.41× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 2.35 ms | — | — |

<!-- /results:pulledRows -->

In the first four rows the people are a
[collection of IDs](queries.md#collection-inputs), 40 in order or
1,024 scattered, and the pattern is flat or follows the reference to
the leader. In the next two the query finds the 2,500 people named
Ivan by scanning the names. A query with a collection input is
[compiled on every call](execution.md#clause-order), and for 40 people
that is most of EvaCol's time.

The last row is the same result got the older way: a query for the
IDs of the Ivans, then one `d/pull-many` over the sorted IDs. It
returns a vector of maps where the pull expression returns a set of
rows, and building that set, which hashes every map, is the
difference between the two rows. The
[collection form](#forms) returns that vector from the one call.

A [view](views.md#pulled-columns) keeps the maps current. The rows
below build the nested maps of the Ivans as a view and then make four
edits: to an Ivan's own age, to the age of someone who leads an Ivan,
and to a name so that one person enters the result or leaves it. The
next pair repeats the first edit on a view of flat maps.

The last row is a view of another shape: each Ivan with the people
that Ivan leads, read through a
[reverse reference](pull.md#reverse). The edit changes the age of
someone an Ivan leads. The pattern does not name an age, so the view
is woken, finds that the person had facts before and has them after,
and pulls nothing.

<!-- results:pulledViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Build the nested maps of the Ivans as a view | 18.3 ms | — | — |
| Change an Ivan's age and run the query again | 7.55 ms | 26.5 ms | EvaCol 3.51× |
| Change an Ivan's age and read the view | 28.13 µs | — | — |
| Change a leader's age and run the query again | 7.3 ms | 24.3 ms | EvaCol 3.33× |
| Change a leader's age and read the view | 30.86 µs | — | — |
| Name one more person Ivan and run the query again | 7.25 ms | 24.4 ms | EvaCol 3.37× |
| Name one more person Ivan and read the view | 30.86 µs | — | — |
| Rename an Ivan and run the query again | 7.05 ms | 25 ms | EvaCol 3.55× |
| Rename an Ivan and read the view | 24.22 µs | — | — |
| Change an Ivan's age and run the flat query again | 4.85 ms | 14.8 ms | EvaCol 3.05× |
| Change an Ivan's age and read the view of flat maps | 23.44 µs | — | — |
| Change the age of someone an Ivan leads and read the view of teams | 15.23 µs | — | — |

<!-- /results:pulledViews -->

Each fresh query builds every map again. The view pulls the one
entity whose map read the changed fact and replaces the one row that
shows it, so its time does not grow with the number of rows. The view
rows time EvaCol alone, and each includes the transaction that makes
the edit.
[How a pulled column is maintained](differential.md#pulled-columns)
describes the work behind them.

### A vector of values, one row or one value { #forms }

`:find` can ask for its rows in
[another form](queries.md#find-forms). The collection form returns a
vector of single values, the tuple form one row and the scalar form
one value, and `:keys` turns each row into a map. DataScript has
every one of these, so each row below runs the same query in both
libraries. The people are those of the optional values, and 2,500 of
the 20,000 are named Ivan.

<!-- results:forms -->

| Operation | Rows | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Count the Ivans, as one number | 1 | 0.025 ms | 3.488 ms | EvaCol 140× |
| Count the Ivans with their lowest and highest age, as one row | 1 | 0.1375 ms | 8.25 ms | EvaCol 60× |
| Return the IDs of the Ivans, as a vector | 2,500 | 0.725 ms | 3.075 ms | EvaCol 4.24× |
| Return each Ivan's ID and age, as a map for each row | 2,500 | 2.9 ms | 10.3 ms | EvaCol 3.55× |
| Return a map for each Ivan, as a vector | 2,500 | 1.7 ms | 16.5 ms | EvaCol 9.71× |
| Return a map for each Ivan, as rows | 2,500 | 4.95 ms | 16.1 ms | EvaCol 3.25× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 2.65 ms | 13.2 ms | EvaCol 4.98× |

<!-- /results:forms -->

A form is made from the rows once the query has found them. The
scalar and the tuple take one row. The collection takes the first
value of each row. `:keys` builds a map for each row and puts the
maps in a set.

The last three rows return the same 2,500 maps in three ways. As
rows, each map goes into a set, and a set hashes its members. As a
collection, EvaCol reads the maps of the distinct entities in one
pass and hashes nothing. The last row is the older way to get that
vector, a query for the IDs and then one `d/pull-many`. The
collection took 1.7 ms, the rows 4.95 ms and the two calls 2.65 ms.

A [view shows the form](views.md#forms) that its query asks for. The
rows below make one edit and read the result, from a fresh query in
both libraries and from a view in EvaCol.

<!-- results:formViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Name one more person Ivan and count again | 0.03437 ms | 3.638 ms | EvaCol 106× |
| Name one more person Ivan and read the maintained count | 19.14 µs | — | — |
| Name one more person Ivan and return the vector of IDs again | 0.8625 ms | 3.3 ms | EvaCol 3.83× |
| Name one more person Ivan and read the maintained vector of IDs | 88.28 µs | — | — |
| Change an Ivan's age and return the vector of maps again | 1.6 ms | 15.8 ms | EvaCol 9.87× |
| Change an Ivan's age and read the maintained vector of maps | 0.1121 ms | — | — |

<!-- /results:formViews -->

A view keeps the rows and makes the form from them. One row enters
the count's result and one leaves, and the number shown is the new
row's. The vector of IDs is built again from its 2,501 rows whenever a
row enters or leaves, so its time grows with its length. It took
88.28 µs where the count took 19.14 µs, and the difference is the
cost of building the vector. With 251 IDs, among 2,000 people, the
two took 21.48 µs and 17.97 µs. The vector of maps pulls the one entity that changed and is built
again in the same way.

### Rows in order, and a window of them { #order-and-limit }

A query can [put its rows in an order and return a window of
them](queries.md#order-and-limit). DataScript has no order, so its
column times what a DataScript program does instead: it runs the query
without the three sections, sorts the rows in the caller with a
comparator written for those rows, and takes the window. Both sides
must return the same vector before either is timed. The people are
those of the [queries](#filtering-and-projecting-several-fields).

<!-- results:orderedQueries -->
<!-- /results:orderedQueries -->

EvaCol [selects a short window without sorting the
rows](execution.md#windows), and sorts all of them when the window is
the whole result. The last three rows are the window of 20 in
[other forms](queries.md#ordered-forms). For the pulled maps, EvaCol
pulls the 20 people of the window, and the DataScript side does the
same with one `pull-many` after its sort. For rows as maps, the
DataScript side makes maps of the 20 rows it kept. For the first row,
it finds the row with one pass over the result and sorts nothing.

A [view with an order](views.md#windows) keeps every row in order and
shows the window. The rows below edit one fact and read the view. The
first row is the alternative, the same edit followed by the query run
again on each library.

<!-- results:orderedViews -->
<!-- /results:orderedViews -->

The view rows time EvaCol alone, and each includes the transaction
that makes the edit. A window of 20 costs the same whether the edit
falls below it or moves a row into it, since either one replaces a
row among the rows in order and then reads at most 20 rows. A view of
rows as maps makes one map for the row that entered and keeps the
other 19, and a view of the first row keeps a window of one. The view
of pulled maps pulls a person only when a row enters the window or a
map in it changes. The last row is a view with no limit, whose window is
every row: each change builds that vector again, so its time grows
with the number of rows.
[How a window is maintained](differential.md#windows) describes the
work behind these rows.

### An order that the caller sorts { #sorting-in-the-caller }

An order term is a value of `:find`, compared in
[one fixed order](queries.md#order-of-values). For any other order,
such as one that ignores case or follows a language, the query leaves
the three sections out and the [caller sorts](queries.md#limits).
[A subscription](re-frame2.md#ordering) is where a re-frame2
application does it. The rows below time that work in EvaCol alone,
on the people of the [optional values](#optional-values). Each
changes one person's age, reads a row of age and ID for every person,
sorts the rows with a comparator and takes the first 20.

<!-- results:ordering -->

| Operation | 2,000 people | 20,000 people |
| --- | ---: | ---: |
| Change an age, query every age, sort and take 20 | 1.9 ms | 29.2 ms |
| Build the view of every age and ID | 5.6 ms | 76.9 ms |
| Change an age, read that view, sort and take 20 | 1.175 ms | 16.9 ms |
| The same, then pull the maps of those 20 | 1.375 ms | 17.2 ms |
| Build the view of every age and map | 10.9 ms | 134.4 ms |
| Change an age, read the view of maps, sort and take 20 | 1.488 ms | 21.7 ms |

<!-- /results:ordering -->

The first row runs the query again after the edit, and the third
reads a view of the same rows. Both sort every row. Reading the view
costs nothing and the edit costs microseconds, so the third row's
16.9 ms at 20,000 people is the sort.

The last three rows end with the maps of the 20 people. The fourth
row takes the 20 IDs from the sorted rows and gives them to a query
with a [collection input](queries.md#collection-inputs) that pulls
their maps, so 20 maps are pulled however long the list is, and the
row's time is the third's to within the noise of the run. The last
two rows keep a view with every person's map beside the age and sort
that. The view of maps takes nearly twice as long to build and holds
a map for each person. Its sort is slower too, because a tie between two
ages is settled by an ID that is read out of a map. Pulling the page
alone removes the cost of the maps and leaves the cost of the sort.
A [window that a view keeps](#order-and-limit) has neither cost, and
it is the choice wherever the order is one that a query can give.

### Fetching a page of records { #fetching-a-page-of-records }

`pull-many` fetches names, ages and salaries for IDs the application
already has, in the caller's order. EvaCol had the lower median for a
40-row viewport and for a 1,024-row export from the same 20,000 people.
Scattered IDs cost it more than consecutive ones at both sizes.

<!-- results:pulls -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Fetch 40 consecutive IDs | 8.203 µs | 70.31 µs | EvaCol 8.57× |
| Fetch 40 scattered IDs | 42.19 µs | 75 µs | EvaCol 1.78× |
| Fetch 1,024 consecutive IDs | 0.1094 ms | 1.8 ms | EvaCol 16.5× |
| Fetch 1,024 scattered IDs | 0.2094 ms | 3.4 ms | EvaCol 16.2× |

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
| Fetch 40 people, each with their leader | 79 | 7.813 µs | 90.63 µs | EvaCol 11.6× |
| Fetch the same 40 people with one call each | 79 | 0.1023 ms | 0.1031 ms | EvaCol 1.01× |
| Fetch 1,024 people, each with their leader | 2,047 | 0.1125 ms | 2.2 ms | EvaCol 19.6× |
| Fetch 1,024 scattered people, each with their leader | 2,047 | 0.275 ms | 4.15 ms | EvaCol 15.1× |
| Build the same 1,024 maps from two flat pulls | 2,047 | 0.6437 ms | — | — |
| Fetch 1,024 people, each with the three they follow | 4,096 | 0.3125 ms | 6 ms | EvaCol 19.2× |
| Fetch 1,024 people, each with the three they lead | 4,096 | 0.4688 ms | 8.3 ms | EvaCol 17.7× |
| Fetch 1,024 people, each with every leader above them | 6,625 | 0.3125 ms | 8.8 ms | EvaCol 28.2× |
| Fetch one person with everyone below them | 1,093 | 0.2938 ms | 2.05 ms | EvaCol 6.98× |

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
the two libraries were level on it, at 0.1023 ms and 0.1031 ms for
the 40 calls.

The fifth row builds the result of the third without a nested pattern:
one flat `d/pull-many` for the people, a second for their leaders and
a merge in application code. It took 0.6437 ms, nearly six times as
long as the nested pull.

The sixth and seventh rows follow a reference that leads to several
people. The sixth goes forwards, to the three people each person
follows. The seventh goes
[backwards](pull.md#reverse) along `:leader`, to the three people each
person leads, through the reverse index. Going backwards took about
half as long again as going forwards.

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
| Load employees in a single transaction | 22 ms | 268.9 ms | EvaCol 12.2× |
| Fetch one complete employee by ID | 1.367 µs | 3.198 µs | EvaCol 2.34× |
| Change one value | 9.961 µs | 11.13 µs | EvaCol 1.12× |
| Find all engineers by indexed department | 1.281 ms | 1.863 ms | EvaCol 1.45× |
| Find employees earning at least $140,000 | 0.9313 ms | 7.3 ms | EvaCol 7.84× |
| Find engineers earning at least $100,000 | 0.9625 ms | 5.275 ms | EvaCol 5.48× |
| Give one raise, then find eligible engineers | 1.006 ms | 5.8 ms | EvaCol 5.76× |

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
| Count employees in two indexed departments | 0.001196 ms | 27.3 ms | EvaCol 22800× |
| Count people earning at least $100,000 by department | 0.1266 ms | 30.9 ms | EvaCol 244× |
| Count employees in 16 teams without an index | 0.09688 ms | 31.5 ms | EvaCol 325× |
| Count employees in 1,024 teams without an index | 4.067 ms | 41.1 ms | EvaCol 10.1× |

<!-- /results:groups -->

The last two rows use separate databases of the same size with one team
attribute per employee and no reverse index. Every team has the same
number of members. They show how the number of groups affects the work
of building a result.

## The cost of transactions, singly and in batches { #how-much-does-each-transaction-cost }

DataScript was faster at individual inserts and removals. EvaCol was
faster when the same people were added in one transaction, and by an
eighth when the removals were made in one transaction. With 64 people
to a transaction the two were level, 17 ms against 17.1 ms.

<!-- results:writes -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Add people, one transaction per fact | 41.5 ms | 30.8 ms | DataScript 1.35× |
| Add people, one transaction per person | 29.1 ms | 20.2 ms | DataScript 1.44× |
| Add people, 64 per transaction | 17 ms | 17.1 ms | EvaCol 1.01× |
| Add people in one transaction | 2.2 ms | 17.9 ms | EvaCol 8.14× |
| Remove odd IDs individually in order | 40.9 ms | 14.6 ms | DataScript 2.8× |
| Remove odd IDs individually in scattered order | 42.5 ms | 16.2 ms | DataScript 2.62× |
| Remove odd IDs in one transaction | 10.5 ms | 12 ms | EvaCol 1.14× |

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

With 64 rows per block in place of the default 512, EvaCol removed
people one at a time in about half the time. Adding them one at a
time took the same time with either size, to within the spread of
the run.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 29.1 ms | 29.7 ms |
| Remove odd IDs individually in scattered order | 42.5 ms | 21 ms |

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
| Create people with temporary IDs in one transaction | 2.3 ms | 42.5 ms | EvaCol 18.5× |
| Create people from maps with no ID in one transaction | 2.1 ms | 38.6 ms | EvaCol 18.4× |
| Create people with temporary IDs, one transaction per person | 31.3 ms | 39.1 ms | EvaCol 1.25× |
| Create people who follow each other in one transaction | 2.9 ms | 54.9 ms | EvaCol 18.9× |
| Create as many again in a database that holds them | 30.2 ms | 63.3 ms | EvaCol 2.1× |

<!-- /results:create -->

EvaCol had the lower median in every row. The loads into an empty
database go through its
[initial loader](values.md#load-an-initial-batch), which packs each
column once, and DataScript took 18 to 19 times as long.
With one transaction per person only the first transaction can use the
loader, and DataScript took about a quarter longer. The last row is one ordinary
transaction on a database that already holds 1,024 people, and EvaCol
took half as long.

The next table is EvaCol alone. It sets each case beside the same
people added with IDs chosen in advance, so the difference in a row is
what allocation costs.

<!-- results:explicit -->

| EvaCol alone | IDs from the database | Explicit IDs |
| --- | ---: | ---: |
| Create people with temporary IDs in one transaction | 2.3 ms | 2.2 ms |
| Create people with temporary IDs, one transaction per person | 31.3 ms | 37.4 ms |
| Create people who follow each other in one transaction | 2.9 ms | 3.4 ms |
| Create as many again in a database that holds them | 30.2 ms | 26.6 ms |

<!-- /results:explicit -->

Allocation added 0.1 ms to the first load. In the other three rows
the two columns are within the variation between pages. EvaCol stages each new entity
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
| Update everyone from maps keyed by email, in one transaction | 10.8 ms | 21.8 ms | EvaCol 2.02× |
| The same maps, each with a temporary ID | 9.9 ms | 20 ms | EvaCol 2.02× |
| Update everyone by email, one transaction per person | 14.5 ms | 22.3 ms | EvaCol 1.54× |
| Maps keyed by email, each referring to an earlier map | 19.6 ms | 31.5 ms | EvaCol 1.61× |
| The first 128 people as maps keyed by email, each referring to later maps | 2.3 ms | 260.4 ms | EvaCol 113× |
| Update half of the people and create the other half | 11.7 ms | 26.2 ms | EvaCol 2.24× |
| Load people keyed by email into an empty database | 3.8 ms | 61.9 ms | EvaCol 16.3× |
| Set a value by lookup ref, one transaction per person | 10.5 ms | 13.9 ms | EvaCol 1.32× |
| Set a value by lookup ref for everyone in one transaction | 5.7 ms | 10.8 ms | EvaCol 1.89× |
| Fetch 1,024 scattered people by lookup ref | 0.5844 ms | 5.15 ms | EvaCol 8.81× |

<!-- /results:keyed -->

EvaCol had the lower median in every row. Where everyone is updated
from maps in one transaction, with or without temporary IDs, it took
about half as long as DataScript. EvaCol reads such a transaction on its
ordinary ordered path and finds the entity of each map with one
lookup in the
[reverse index](indexes.md#references-and-unique-attributes-are-always-indexed)
of the email attribute. The load into an empty database goes through
the [initial loader](values.md#load-an-initial-batch) and took a
sixteenth of DataScript's time. Fetching 1,024 people by lookup ref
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
| Update everyone from maps keyed by email, in one transaction | 10.8 ms | 7.5 ms |
| Update everyone by email, one transaction per person | 14.5 ms | 11.6 ms |
| Maps keyed by email, each referring to an earlier map | 19.6 ms | 19.9 ms |
| The first 128 people as maps keyed by email, each referring to later maps | 2.3 ms | 1.5 ms |
| Set a value by lookup ref, one transaction per person | 10.5 ms | 11 ms |
| Set a value by lookup ref for everyone in one transaction | 5.7 ms | 6.1 ms |
| Fetch 1,024 scattered people by lookup ref | 0.5844 ms | 0.2469 ms |

<!-- /results:keyedIds -->

Naming everyone by email in one transaction of maps took 10.8 ms where
explicit IDs took 7.5 ms, so the lookups added about three
microseconds a person. Each map asks the index who holds its address before any of
its facts is staged, and again when the address itself is staged.
With one transaction per person the two took 14.5 ms and 11.6 ms.

A lookup ref is resolved once, with one probe of the index, so it
adds about what one of a map's lookups adds: a microsecond or two a
person, and a millisecond or two over these 1,024 people. That is
less than one row varies from page to page of a recording. In this
one the by-ID twin of the fifth row took 11.0 ms, 11.4 ms and 8.0 ms
on the three pages. So the table cannot tell the rows that set a
salary through a lookup ref from their twins, nor the maps that refer
to earlier maps: each came out ahead of its twin on two pages and
behind on the third. The maps with forward
references took half as long again as their twin, 2.3 ms against
1.5 ms for 128 people, which is the price of the placeholders. A pull
by lookup ref took more than twice as long as the same pull by ID,
0.5844 ms against 0.2469 ms for 1,024 people. The pull by ID reads sorted IDs in batches, and each lookup
ref adds one probe of the index before that.

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 29.1 ms. One raise followed by a
read of the view took 0.02734 ms, and one raise followed by a fresh
query took 1.006 ms.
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
| Create the eligible engineers view | 6.9 ms | 29.1 ms |
| Give one raise and read the maintained result | 0.0209 ms | 0.02734 ms |
| Give one raise, then find eligible engineers | 0.3125 ms | 1.006 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 29.1 ms to build. Each edit and read costs 0.02734 ms versus 1.006 ms for a fresh EvaCol query. At that rate, **30 edits and reads** would recover the build cost.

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
| Change one value | 8.008 µs | 11.33 µs | EvaCol 1.41× |
| Edit and run the three-field query again | 0.975 ms | 14.8 ms | EvaCol 15.2× |
| Build the three-field result as a view | 30 ms | — | — |
| Apply one edit with that view active | 19.92 µs | — | — |
| Read the existing view and its result count | 0.09155 µs | — | — |
| Edit and read the maintained three-field result | 17.97 µs | — | — |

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
| Tree of depth 3, 3 children | 102 | 0.425 ms / 1.05 ms | 89 | 0.1062 ms / 1.1 ms |
| Tree of depth 5, 3 children | 1,641 | 4.4 ms / 4.8 ms | 1,520 | 0.6344 ms / 4.5 ms |
| Tree of depth 7, 3 children | 21,324 | 69.9 ms / 60.6 ms | 20,231 | 5.984 ms / 55.3 ms |
| Tree of depth 4, 6 children | 5,910 | 14.6 ms / 13.2 ms | 5,651 | 2.378 ms / 13.1 ms |
| 3 chains of 10 edges | 165 | 0.425 ms / 2.338 ms | 155 | 0.05 ms / 2.2 ms |
| 3 chains of 30 edges | 1,395 | 3.737 ms / 16.79 ms | 1,365 | 0.1219 ms / 16.7 ms |
| 5 chains of 30 edges | 2,325 | 6.625 ms / 22.89 ms | 2,295 | 0.1438 ms / 23.8 ms |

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
`npm run bench:datascript` runs all thirteen suites in one optimised
browser build. `npm run bench:datascript -- --suite people` is a
shorter run of one suite. The other suites are `employees`, `joins`,
`nested`, `writes`, `create`, `keyed`, `choices`, `optional`,
`forms`, `rules`, `ordered` and `graphs`. If the compiler says that
`shadow-cljs` is missing in the benchmark subdirectory, the command uses the installation in the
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
  and upserts, the inputs and disjunctions, the queries with rules,
  the rows in order and the block-size controls are specific to this
  comparison.
* The harness checks full results outside the timers. The write cases
  compare all final facts against the expected set. The [branching history](testing.md#branching-history)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
