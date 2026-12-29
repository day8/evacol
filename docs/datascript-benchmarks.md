# EvaCol and DataScript timed on the same workloads { #evacol-vs-datascript }

**EvaCol was faster on every fresh query, on grouped counts and on
bulk loads in this run. DataScript was faster at individual inserts
and removals, and at building the closure of the two larger trees.
The two were level on inserts in batches of 64.**
Counting the salaries above $50,000 among 20,000 people took
0.03672 ms in EvaCol and 23.3 ms in DataScript. Loading 16,384
employees in a single transaction took 26.7 ms in EvaCol and 316 ms
in DataScript. Fetching 1,024 people together with their leaders took
0.15 ms in EvaCol and 3.05 ms in DataScript. Creating 1,024 people
with temporary IDs in one transaction took 2.3 ms in EvaCol and
47 ms in DataScript. Updating 1,024 people from maps keyed by a
unique email address took 15.6 ms in EvaCol and 29.9 ms in DataScript.
Finding the people with any of 16 surnames among 20,000 took 7.275 ms
in EvaCol and 11.7 ms in DataScript.
Adding 1,024 people with one transaction per person took 34.5 ms in
EvaCol and 25.6 ms in DataScript. The biggest
differences came from how much of the answer the caller needed and
whether it could reuse work from a previous query.

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2026-12-29 · [EvaCol 3d45c1d](https://github.com/day8/evacol/tree/3d45c1d716d42cd3aa046edd689d80e270ab64d9) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 230 paired cases, EvaCol had the lower median in **219**, DataScript in **11**, and 0 tied. Another 80 measured EvaCol alone.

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
| Count salaries above $50,000 | 1 | 0.03672 ms | 23.3 ms | EvaCol 635× |
| Return IDs with salaries above $50,000 | 9,994 | 3.6 ms | 17.1 ms | EvaCol 4.75× |
| Return IDs and salaries above $50,000 | 9,994 | 5.6 ms | 17.5 ms | EvaCol 3.13× |
| Return IDs and salaries using a supplied threshold | 9,994 | 5.7 ms | 19.4 ms | EvaCol 3.4× |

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
| Find IDs for people named Ivan | 2,500 | 1.075 ms | 4.3 ms | EvaCol 4× |
| Return IDs and ages for people named Ivan | 2,500 | 1.575 ms | 10.5 ms | EvaCol 6.67× |
| Return IDs and ages for men named Ivan | 1,249 | 1 ms | 13.9 ms | EvaCol 13.9× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 1.325 ms | 19.5 ms | EvaCol 14.7× |
| Return the same answer with both filters first | 1,249 | 1.375 ms | 18.4 ms | EvaCol 13.4× |
| Find aliases by name and age, no hits | 0 | 0.03789 ms | 2.75 ms | EvaCol 72.6× |
| Find aliases by name and age, with hits | 102 | 0.6875 ms | 29.4 ms | EvaCol 42.8× |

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
| Find the people an Ivan follows | 2,502 | 4.8 ms | 9.9 ms | EvaCol 2.06× |
| Return those people with their ages | 2,502 | 5.1 ms | 14.1 ms | EvaCol 2.76× |
| Find the people who follow an Ivan | 2,499 | 3.9 ms | 9.9 ms | EvaCol 2.54× |
| Find the people two follows away from an Ivan | 2,502 | 6.4 ms | 13.7 ms | EvaCol 2.14× |
| Find the men an Ivan follows | 1,252 | 3.9 ms | 13.5 ms | EvaCol 3.46× |
| Return the same answer starting from the men | 1,252 | 10.7 ms | 17.4 ms | EvaCol 1.63× |
| Return every follow with the age of the person followed | 19,999 | 26.6 ms | 34 ms | EvaCol 1.28× |
| Find everyone with the surname of person 1 | 645 | 0.7125 ms | 2.15 ms | EvaCol 3.02× |
| Find pairs of Ivans who are the same age | 30,327 | 194.5 ms | 238.8 ms | EvaCol 1.23× |

<!-- /results:joins -->

EvaCol had the lower median on every join through the reference
that begins with the 2,500 people named Ivan. From an Ivan to the
people that Ivan follows, `:follows` is read by entity ID. From an
Ivan to that Ivan's followers the lookup is by value, through the
reverse index that every reference has. The two directions took
4.8 ms and 3.9 ms. A second step along the reference added 1.6 ms,
and the age of the person reached added 0.3 ms.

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
as many bindings into the join as the first. It took 10.7 ms where
the first took 3.9 ms. DataScript also took longer in the second
order, 17.4 ms against 13.5 ms.

The seventh row has no clause that narrows it. It reads all 19,999
follows and returns each with the age of the person followed. EvaCol's
lead on it was small in this run: 26.6 ms against 34 ms, and 3.175 ms
against 3.362 ms on the 2,000-person database.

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
took 194.5 ms in EvaCol and 238.8 ms in DataScript, the longest in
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
| Find people with either of two names | 5,000 | 3.563 ms | 5.7 ms | EvaCol 1.6× |
| Return IDs, surnames and ages for men with either name | 2,498 | 3 ms | 27.4 ms | EvaCol 9.13× |
| Count the people with each of three names | 3 | 0.2375 ms | 22.4 ms | EvaCol 94.3× |
| Find people who match one of eight pairs of name and age | 176 | 3.463 ms | 47.9 ms | EvaCol 13.8× |
| Return IDs and surnames for 16 surnames | 10,328 | 7.275 ms | 11.7 ms | EvaCol 1.61× |
| The same 16 surnames, with the surname indexed | 10,328 | 8.725 ms | 15.1 ms | EvaCol 1.73× |
| Return names and ages for 40 scattered IDs | 40 | 0.2836 ms | 8.641 ms | EvaCol 30.5× |
| Return names and ages for 1,024 scattered IDs | 1,024 | 3.9 ms | 13.45 ms | EvaCol 3.45× |
| Return salaries of the Ivans with one of 16 surnames | 1,291 | 7.813 ms | 18.2 ms | EvaCol 2.33× |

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
| Find people named Ivan or aged 35 | 2,677 | 3.425 ms | 7.9 ms | EvaCol 2.31× |
| Count people named Ivan or aged 35 | 1 | 5.638 ms | 10.4 ms | EvaCol 1.84× |
| Return surnames and ages of men named Ivan or surnamed L7 | 1,523 | 5.8 ms | 28.8 ms | EvaCol 4.97× |
| Return salaries of Ivans under 20 or paid over $90,000 | 684 | 2.55 ms | 17.8 ms | EvaCol 6.98× |
| Find Ivans aged 35 or known as A3 | 678 | 12.82 ms | 38.2 ms | EvaCol 2.98× |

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
| Edit and run the two-name query again | 4.462 ms | 7 ms | EvaCol 1.57× |
| Build the two-name result as a view | 79.2 ms | — | — |
| Edit and read the maintained two-name result | 37.89 µs | — | — |
| Edit and run the name-or-age query again | 3.613 ms | 8.2 ms | EvaCol 2.27× |
| Build the name-or-age result as a view | 11.4 ms | — | — |
| Edit and read the maintained name-or-age result | 49.22 µs | — | — |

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
<!-- /results:rules -->

PROSE-RULES

<!-- results:ruleViews -->
<!-- /results:ruleViews -->

PROSE-RULE-VIEWS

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
| Return every person with their salary, or 0 | 20,000 | 11.52 ms | 129.3 ms | EvaCol 11.2× |
| Count people whose salary, or 0, is under $50,000 | 1 | 19.64 ms | 141.7 ms | EvaCol 7.22× |
| Find the people with no salary | 5,000 | 7.556 ms | 64.6 ms | EvaCol 8.55× |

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
| Return a map of three attributes for each of 40 people | 40 | 0.2094 ms | 2.116 ms | EvaCol 10.1× |
| The same map for 1,024 scattered people | 1,024 | 3.813 ms | 10.75 ms | EvaCol 2.82× |
| Return a map with the leader inside for each of 40 people | 40 | 0.2344 ms | 2.469 ms | EvaCol 10.5× |
| The same nested map for 1,024 scattered people | 1,024 | 5.338 ms | 16.6 ms | EvaCol 3.11× |
| Return a map of three attributes for everyone named Ivan | 2,500 | 4.95 ms | 16.6 ms | EvaCol 3.35× |
| Return a map with the leader inside for everyone named Ivan | 2,500 | 8.9 ms | 29.2 ms | EvaCol 3.28× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 3.35 ms | — | — |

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
| Build the nested maps of the Ivans as a view | 18.9 ms | — | — |
| Change an Ivan's age and run the query again | 8.1 ms | 28.6 ms | EvaCol 3.53× |
| Change an Ivan's age and read the view | 33.2 µs | — | — |
| Change a leader's age and run the query again | 7.7 ms | 26.4 ms | EvaCol 3.43× |
| Change a leader's age and read the view | 43.75 µs | — | — |
| Name one more person Ivan and run the query again | 9.8 ms | 29.6 ms | EvaCol 3.02× |
| Name one more person Ivan and read the view | 50.39 µs | — | — |
| Rename an Ivan and run the query again | 9 ms | 31.2 ms | EvaCol 3.47× |
| Rename an Ivan and read the view | 35.16 µs | — | — |
| Change an Ivan's age and run the flat query again | 6.1 ms | 17.9 ms | EvaCol 2.93× |
| Change an Ivan's age and read the view of flat maps | 26.56 µs | — | — |
| Change the age of someone an Ivan leads and read the view of teams | 17.58 µs | — | — |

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
| Count the Ivans, as one number | 1 | 0.02344 ms | 4.225 ms | EvaCol 180× |
| Count the Ivans with their lowest and highest age, as one row | 1 | 0.15 ms | 10.65 ms | EvaCol 71× |
| Return the IDs of the Ivans, as a vector | 2,500 | 0.8937 ms | 3.85 ms | EvaCol 4.31× |
| Return each Ivan's ID and age, as a map for each row | 2,500 | 3.475 ms | 11.8 ms | EvaCol 3.4× |
| Return a map for each Ivan, as a vector | 2,500 | 1.8 ms | 18.2 ms | EvaCol 10.1× |
| Return a map for each Ivan, as rows | 2,500 | 5.15 ms | 16.2 ms | EvaCol 3.15× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 3 ms | 13.8 ms | EvaCol 4.6× |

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
collection took 1.8 ms, the rows 5.15 ms and the two calls 3 ms.

A [view shows the form](views.md#forms) that its query asks for. The
rows below make one edit and read the result, from a fresh query in
both libraries and from a view in EvaCol.

<!-- results:formViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Name one more person Ivan and count again | 0.03438 ms | 3.75 ms | EvaCol 109× |
| Name one more person Ivan and read the maintained count | 25.39 µs | — | — |
| Name one more person Ivan and return the vector of IDs again | 1.006 ms | 3.95 ms | EvaCol 3.93× |
| Name one more person Ivan and read the maintained vector of IDs | 0.1098 ms | — | — |
| Change an Ivan's age and return the vector of maps again | 1.7 ms | 17 ms | EvaCol 10× |
| Change an Ivan's age and read the maintained vector of maps | 0.1297 ms | — | — |

<!-- /results:formViews -->

A view keeps the rows and makes the form from them. One row enters
the count's result and one leaves, and the number shown is the new
row's. The vector of IDs is built again from its 2,501 rows whenever a
row enters or leaves, so its time grows with its length. It took
0.1098 ms where the count took 25.39 µs, and the difference is the
cost of building the vector. With 251 IDs, among 2,000 people, the
two took 38.67 µs and 32.81 µs. The vector of maps pulls the one entity that changed and is built
again in the same way.

### A list in an order { #sorting-in-the-caller }

No section of a query sorts its result or returns a part of it. The
[caller sorts](queries.md#limits), and
[a subscription](re-frame2.md#ordering) is where a re-frame2
application does it. The rows below time that work in EvaCol alone.
Each changes one person's age, reads a row of age and ID for every
person, sorts the rows with a comparator and takes the first 20.

<!-- results:ordering -->

| Operation | 2,000 people | 20,000 people |
| --- | ---: | ---: |
| Change an age, query every age, sort and take 20 | 3.213 ms | 28.8 ms |
| Build the view of every age and ID | 9.5 ms | 73.7 ms |
| Change an age, read that view, sort and take 20 | 1.85 ms | 17.3 ms |
| The same, then pull the maps of those 20 | 1.975 ms | 17.6 ms |
| Build the view of every age and map | 15.7 ms | 141.8 ms |
| Change an age, read the view of maps, sort and take 20 | 2.088 ms | 26 ms |

<!-- /results:ordering -->

The first row runs the query again after the edit, and the third
reads a view of the same rows. Both sort every row. Reading the view
costs nothing and the edit costs microseconds, so the third row's
17.3 ms at 20,000 people is the sort.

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

### Fetching a page of records { #fetching-a-page-of-records }

`pull-many` fetches names, ages and salaries for IDs the application
already has, in the caller's order. EvaCol had the lower median for a
40-row viewport and for a 1,024-row export from the same 20,000 people.
Scattered IDs cost it more than consecutive ones at both sizes.

<!-- results:pulls -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Fetch 40 consecutive IDs | 0.0125 ms | 0.1 ms | EvaCol 8× |
| Fetch 40 scattered IDs | 0.06172 ms | 0.1078 ms | EvaCol 1.75× |
| Fetch 1,024 consecutive IDs | 0.1687 ms | 2.85 ms | EvaCol 16.9× |
| Fetch 1,024 scattered IDs | 0.3406 ms | 5.25 ms | EvaCol 15.4× |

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
| Fetch 40 people, each with their leader | 79 | 0.009766 ms | 0.1125 ms | EvaCol 11.5× |
| Fetch the same 40 people with one call each | 79 | 0.1117 ms | 0.1125 ms | EvaCol 1.01× |
| Fetch 1,024 people, each with their leader | 2,047 | 0.15 ms | 3.05 ms | EvaCol 20.3× |
| Fetch 1,024 scattered people, each with their leader | 2,047 | 0.3406 ms | 4.65 ms | EvaCol 13.7× |
| Build the same 1,024 maps from two flat pulls | 2,047 | 0.8187 ms | — | — |
| Fetch 1,024 people, each with the three they follow | 4,096 | 0.4125 ms | 8.6 ms | EvaCol 20.8× |
| Fetch 1,024 people, each with the three they lead | 4,096 | 0.6563 ms | 11.5 ms | EvaCol 17.5× |
| Fetch 1,024 people, each with every leader above them | 6,625 | 0.4938 ms | 14.5 ms | EvaCol 29.4× |
| Fetch one person with everyone below them | 1,093 | 0.4812 ms | 3.25 ms | EvaCol 6.75× |

<!-- /results:nested -->

EvaCol had the lower median on every pull of a batch, by 7 to 29
times. `d/pull-many` reads
[one level of the pattern at a time](pull.md#nested-batches) for the
whole request. For the third row it reads the names and the leaders of
the 1,024 people, sorts the 341 leaders they share between them and
reads those names in a second pass. Each leader's map is built once
and placed in the result of everyone that person leads.

The second row asks for the first row's 40 people with a separate
`d/pull` for each. One entity leaves no batch to read together, and
the two libraries were level on it, at 0.1117 ms and 0.1125 ms for
the 40 calls.

The fifth row builds the result of the third without a nested pattern:
one flat `d/pull-many` for the people, a second for their leaders and
a merge in application code. It took 0.8187 ms, about five times as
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
| Load employees in a single transaction | 26.7 ms | 316 ms | EvaCol 11.8× |
| Fetch one complete employee by ID | 1.587 µs | 3.809 µs | EvaCol 2.4× |
| Change one value | 13.28 µs | 14.45 µs | EvaCol 1.09× |
| Find all engineers by indexed department | 1.55 ms | 2.313 ms | EvaCol 1.49× |
| Find employees earning at least $140,000 | 1.313 ms | 10.02 ms | EvaCol 7.64× |
| Find engineers earning at least $100,000 | 1.375 ms | 7.225 ms | EvaCol 5.25× |
| Give one raise, then find eligible engineers | 1.388 ms | 7.4 ms | EvaCol 5.33× |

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
| Count employees in two indexed departments | 0.001636 ms | 35.4 ms | EvaCol 21600× |
| Count people earning at least $100,000 by department | 0.1547 ms | 38.7 ms | EvaCol 250× |
| Count employees in 16 teams without an index | 0.1359 ms | 43.5 ms | EvaCol 320× |
| Count employees in 1,024 teams without an index | 4.167 ms | 43.4 ms | EvaCol 10.4× |

<!-- /results:groups -->

The last two rows use separate databases of the same size with one team
attribute per employee and no reverse index. Every team has the same
number of members. They show how the number of groups affects the work
of building a result.

## The cost of transactions, singly and in batches { #how-much-does-each-transaction-cost }

DataScript was faster at individual inserts and removals. EvaCol was
faster when the same people were added in one transaction, and by a
seventh when the removals were made in one transaction. With 64 people
to a transaction the two were level, 21.1 ms against 21.3 ms.

<!-- results:writes -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Add people, one transaction per fact | 50.4 ms | 34.7 ms | DataScript 1.45× |
| Add people, one transaction per person | 34.5 ms | 25.6 ms | DataScript 1.35× |
| Add people, 64 per transaction | 21.1 ms | 21.3 ms | EvaCol 1.01× |
| Add people in one transaction | 2.5 ms | 20.5 ms | EvaCol 8.2× |
| Remove odd IDs individually in order | 44.3 ms | 14.6 ms | DataScript 3.03× |
| Remove odd IDs individually in scattered order | 39.3 ms | 13.9 ms | DataScript 2.83× |
| Remove odd IDs in one transaction | 9.7 ms | 11.4 ms | EvaCol 1.18× |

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
one at a time took about two thirds as long in EvaCol. Adding them
one at a time took about an eighth less time in this run.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 34.5 ms | 30.1 ms |
| Remove odd IDs individually in scattered order | 39.3 ms | 24.9 ms |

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
| Create people with temporary IDs in one transaction | 2.3 ms | 47 ms | EvaCol 20.4× |
| Create people from maps with no ID in one transaction | 2.4 ms | 47.5 ms | EvaCol 19.8× |
| Create people with temporary IDs, one transaction per person | 37.4 ms | 47.5 ms | EvaCol 1.27× |
| Create people who follow each other in one transaction | 3.3 ms | 60.6 ms | EvaCol 18.4× |
| Create as many again in a database that holds them | 30 ms | 61.3 ms | EvaCol 2.04× |

<!-- /results:create -->

EvaCol had the lower median in every row. The loads into an empty
database go through its
[initial loader](values.md#load-an-initial-batch), which packs each
column once, and DataScript took 18 to 20 times as long.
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
| Create people with temporary IDs in one transaction | 2.3 ms | 2.1 ms |
| Create people with temporary IDs, one transaction per person | 37.4 ms | 37.2 ms |
| Create people who follow each other in one transaction | 3.3 ms | 3.5 ms |
| Create as many again in a database that holds them | 30 ms | 28.3 ms |

<!-- /results:explicit -->

Allocation added 0.2 ms to the first load. In the other three rows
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
| Update everyone from maps keyed by email, in one transaction | 15.6 ms | 29.9 ms | EvaCol 1.92× |
| The same maps, each with a temporary ID | 13.6 ms | 26.3 ms | EvaCol 1.93× |
| Update everyone by email, one transaction per person | 18.2 ms | 30.6 ms | EvaCol 1.68× |
| Maps keyed by email, each referring to an earlier map | 26.3 ms | 46.5 ms | EvaCol 1.77× |
| The first 128 people as maps keyed by email, each referring to later maps | 2.9 ms | 351.5 ms | EvaCol 121× |
| Update half of the people and create the other half | 15.7 ms | 36.2 ms | EvaCol 2.31× |
| Load people keyed by email into an empty database | 4.3 ms | 75.4 ms | EvaCol 17.5× |
| Set a value by lookup ref, one transaction per person | 11.1 ms | 16.4 ms | EvaCol 1.48× |
| Set a value by lookup ref for everyone in one transaction | 6.7 ms | 12.9 ms | EvaCol 1.93× |
| Fetch 1,024 scattered people by lookup ref | 0.7125 ms | 6.45 ms | EvaCol 9.05× |

<!-- /results:keyed -->

EvaCol had the lower median in every row. Where everyone is updated
from maps in one transaction, with or without temporary IDs, it took
about half as long as DataScript. EvaCol reads such a transaction on its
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
| Update everyone from maps keyed by email, in one transaction | 15.6 ms | 8.7 ms |
| Update everyone by email, one transaction per person | 18.2 ms | 13.2 ms |
| Maps keyed by email, each referring to an earlier map | 26.3 ms | 18.4 ms |
| The first 128 people as maps keyed by email, each referring to later maps | 2.9 ms | 1.5 ms |
| Set a value by lookup ref, one transaction per person | 11.1 ms | 9.6 ms |
| Set a value by lookup ref for everyone in one transaction | 6.7 ms | 5.2 ms |
| Fetch 1,024 scattered people by lookup ref | 0.7125 ms | 0.2312 ms |

<!-- /results:keyedIds -->

Naming everyone by email in one transaction of maps took 15.6 ms where
explicit IDs took 8.7 ms, so the lookups added about seven
microseconds a person. Each map asks the index who holds its address before any of
its facts is staged, and again when the address itself is staged.
With one transaction per person the two took 18.2 ms and 13.2 ms.

A lookup ref is resolved once. In this run the rows that set a salary
through one took longer than their twins:
11.1 ms against 9.6 ms with one transaction per person, and 6.7 ms
against 5.2 ms in a single transaction. The maps that refer to earlier
maps took 26.3 ms against 18.4 ms. The maps with forward
references took nearly twice as long as their twin, 2.9 ms against
1.5 ms for 128 people, which is the price of the placeholders. A pull
by lookup ref took about three times as long as the same pull by ID,
0.7125 ms against 0.2312 ms for 1,024 people. The pull by ID reads sorted IDs in batches, and each lookup
ref adds one probe of the index before that.

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 35.2 ms. One raise followed by a
read of the view took 0.02969 ms, and one raise followed by a fresh
query took 1.388 ms.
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
| Create the eligible engineers view | 11 ms | 35.2 ms |
| Give one raise and read the maintained result | 0.03398 ms | 0.02969 ms |
| Give one raise, then find eligible engineers | 0.4375 ms | 1.388 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 35.2 ms to build. Each edit and read costs 0.02969 ms versus 1.388 ms for a fresh EvaCol query. At that rate, **26 edits and reads** would recover the build cost.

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
| Change one value | 13.09 µs | 18.16 µs | EvaCol 1.39× |
| Edit and run the three-field query again | 1.6 ms | 23.1 ms | EvaCol 14.4× |
| Build the three-field result as a view | 42.2 ms | — | — |
| Apply one edit with that view active | 30.47 µs | — | — |
| Read the existing view and its result count | 0.1282 µs | — | — |
| Edit and read the maintained three-field result | 28.52 µs | — | — |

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
| Tree of depth 3, 3 children | 102 | 0.525 ms / 1.537 ms | 89 | 0.15 ms / 1.6 ms |
| Tree of depth 5, 3 children | 1,641 | 6.4 ms / 7 ms | 1,520 | 0.7781 ms / 6.3 ms |
| Tree of depth 7, 3 children | 21,324 | 96.2 ms / 85.1 ms | 20,231 | 9.794 ms / 87.9 ms |
| Tree of depth 4, 6 children | 5,910 | 25.4 ms / 20.7 ms | 5,651 | 3.409 ms / 18.9 ms |
| 3 chains of 10 edges | 165 | 0.65 ms / 3.287 ms | 155 | 0.05625 ms / 2.5 ms |
| 3 chains of 30 edges | 1,395 | 5.412 ms / 24.74 ms | 1,365 | 0.1719 ms / 26.3 ms |
| 5 chains of 30 edges | 2,325 | 8.688 ms / 28.53 ms | 2,295 | 0.1938 ms / 31.5 ms |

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
`npm run bench:datascript` runs all twelve suites in one optimised
browser build. `npm run bench:datascript -- --suite people` is a
shorter run of one suite. The other suites are `employees`, `joins`,
`nested`, `writes`, `create`, `keyed`, `choices`, `optional`,
`forms`, `rules` and `graphs`. If the compiler says that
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
  and upserts, the inputs and disjunctions and the block-size controls
  are specific to this comparison.
* The harness checks full results outside the timers. The write cases
  compare all final facts against the expected set. The [branching history](testing.md#branching-history)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
