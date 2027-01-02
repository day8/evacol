# EvaCol and DataScript timed on the same workloads { #evacol-vs-datascript }

**EvaCol had the lower time on every query, every fetch of records,
every bulk load and every batched write in this run. DataScript had
the lower time where each transaction adds or removes one person or
one fact, and by less than a tenth at building the closure of the two
larger trees.**

The size of EvaCol's lead follows how much of an answer it can take
straight from its columns. A count builds no rows, and came back
hundreds of times sooner. A query on one entity that returns a few
thousand rows was 3 to 13 times quicker. A join from one entity to
another was 1.4 to 4 times quicker, and the lead was smallest where
the result was largest: by then both libraries spend most of their
time building rows.

The table has one case for each kind of work, at the largest size
measured, in order from EvaCol's widest lead to DataScript's.

<!-- results:summary -->

| Kind of work | Measured case | EvaCol | DataScript | Lower time |
| --- | --- | ---: | ---: | ---: |
| A count | Count salaries above $50,000 | 0.01797 ms | 13.6 ms | EvaCol 757× |
| A count for each group | Count employees in 16 teams without an index | 0.02969 ms | 20.2 ms | EvaCol 680× |
| Records with the records they refer to | Fetch 1,024 people, each with their leader | 0.1125 ms | 2.3 ms | EvaCol 20.4× |
| Several conditions on one entity | Return IDs, surnames and ages for men named Ivan | 0.65 ms | 8.2 ms | EvaCol 12.6× |
| A bulk load | Load employees in a single transaction | 15.4 ms | 175 ms | EvaCol 11.4× |
| Records by ID | Fetch 40 scattered IDs | 6.641 µs | 57.81 µs | EvaCol 8.71× |
| A large result | Return IDs and salaries above $50,000 | 2.8 ms | 9.8 ms | EvaCol 3.5× |
| A join between entities | Find the people an Ivan follows | 2.8 ms | 7.1 ms | EvaCol 2.54× |
| A join with a large result | Return every follow with the age of the person followed | 21.2 ms | 30.6 ms | EvaCol 1.44× |
| A recursive closure, built from nothing | Tree of depth 7, 3 children • build | 62.7 ms | 57.8 ms | DataScript 1.08× |
| One person to a transaction | Add people, one transaction per person | 26.5 ms | 21.1 ms | DataScript 1.26× |
| One removal to a transaction | Remove odd IDs individually in scattered order | 20.3 ms | 13 ms | DataScript 1.56× |

<!-- /results:summary -->

Both libraries did the same work on the same data, in one optimised
ClojureScript build in headless Chromium.

<!-- results:run -->

2027-01-01 · [EvaCol c77445a](https://github.com/day8/evacol/tree/c77445a29dd5a7bc18d5c9e63436ad9669922ed5) · DataScript 1.8.1 · Chromium 147.0.7727.15

<!-- /results:run -->

<!-- results:overview -->

Of 266 paired cases, EvaCol had the lower median in **256**, DataScript in **10**, and 0 tied. Another 114 measured EvaCol alone.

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
| Count salaries above $50,000 | 1 | 0.01797 ms | 13.6 ms | EvaCol 757× |
| Return IDs with salaries above $50,000 | 9,994 | 1.8 ms | 9 ms | EvaCol 5× |
| Return IDs and salaries above $50,000 | 9,994 | 2.8 ms | 9.8 ms | EvaCol 3.5× |
| Return IDs and salaries using a supplied threshold | 9,994 | 2.8 ms | 10.8 ms | EvaCol 3.86× |

<!-- /results:salary -->

Neither library has a reverse index on these attributes. In EvaCol
the count [finishes in the salary column](execution-counts.md#fused-counts).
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
| Find IDs for people named Ivan | 2,500 | 0.5125 ms | 1.7 ms | EvaCol 3.32× |
| Return IDs and ages for people named Ivan | 2,500 | 0.775 ms | 4.7 ms | EvaCol 6.06× |
| Return IDs and ages for men named Ivan | 1,249 | 0.525 ms | 5.4 ms | EvaCol 10.3× |
| Return IDs, surnames and ages for men named Ivan | 1,249 | 0.65 ms | 8.2 ms | EvaCol 12.6× |
| Return the same answer with both filters first | 1,249 | 0.675 ms | 8.3 ms | EvaCol 12.3× |
| Find aliases by name and age, no hits | 0 | 0.01836 ms | 1 ms | EvaCol 54.5× |
| Find aliases by name and age, with hits | 102 | 0.275 ms | 12.4 ms | EvaCol 45.1× |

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
;; The ID, surname and age of each man named Ivan.
[:find ?e ?last ?age
 :where [?e :name "Ivan"] [?e :sex :male]
        [?e :last-name ?last] [?e :age ?age]]
```

EvaCol can check the two constant-valued patterns
[before it reads surnames and ages](execution-results.md#late-materialisation),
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
| Find the people an Ivan follows | 2,502 | 2.8 ms | 7.1 ms | EvaCol 2.54× |
| Return those people with their ages | 2,502 | 3.6 ms | 11.9 ms | EvaCol 3.31× |
| Find the people who follow an Ivan | 2,499 | 3.1 ms | 8.3 ms | EvaCol 2.68× |
| Find the people two follows away from an Ivan | 2,502 | 4 ms | 11.1 ms | EvaCol 2.77× |
| Find the men an Ivan follows | 1,252 | 2.5 ms | 10.4 ms | EvaCol 4.16× |
| Return the same answer starting from the men | 1,252 | 9.3 ms | 15.9 ms | EvaCol 1.71× |
| Return every follow with the age of the person followed | 19,999 | 21.2 ms | 30.6 ms | EvaCol 1.44× |
| Find everyone with the surname of person 1 | 645 | 0.625 ms | 1.75 ms | EvaCol 2.8× |
| Find pairs of Ivans who are the same age | 30,327 | 123.6 ms | 209.1 ms | EvaCol 1.69× |

<!-- /results:joins -->

EvaCol had the lower median on every join through the reference
that begins with the 2,500 people named Ivan. From an Ivan to the
people that Ivan follows, `:follows` is read by entity ID. From an
Ivan to that Ivan's followers the lookup is by value, through the
reverse index that every reference has. The two directions took
2.8 ms and 3.1 ms. A second step along the reference added 1.2 ms,
and the age of the person reached added 0.8 ms.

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
as many bindings into the join as the first. It took 9.3 ms where
the first took 2.5 ms. DataScript also took longer in the second
order, 15.9 ms against 10.4 ms.

The seventh row has no clause that narrows it. It reads all 19,999
follows and returns each with the age of the person followed. It is
the row of the table on which the two libraries were closest:
21.2 ms against 30.6 ms in DataScript at 20,000 people, and 1.5 ms
against 1.65 ms at 2,000.

The last two rows join on a value that is not a reference, and
neither database indexes it. To find everyone with the surname of
person 1, EvaCol has one surname to look for, and it
[scans the surname column once](execution-paths.md#arrangements). Pairing
the Ivans of the same age costs far more. The join on age extends
each of the 2,500 Ivans to all 200 people of that age, about 500,000
candidate pairs. The test on the second name and the comparison of
IDs then reduce them to 30,327. EvaCol groups the Ivans by age and
[reads the age column once](execution-paths.md#arrangements) to find those
people, and it still creates a binding for every candidate. The query
took 123.6 ms in EvaCol and 209.1 ms in DataScript, the longest in
the table for both.

[Access paths and joins](execution-paths.md#joins) describes the access path that
each direction of a join takes and what it costs.

### Choosing among values, and between clauses { #inputs-and-disjunction }

A [collection input](query-inputs.md#collection-inputs) asks one question
of several values: the people with any of these names, or the names
of these 40 people. An [`or`](query-or.md#or) accepts a person on
either of two tests. Both run here on the 20,000 people of the
queries above, and neither schema declares an index except in the row
that says so.

<!-- results:inputs -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Find people with either of two names | 5,000 | 2.388 ms | 4.5 ms | EvaCol 1.88× |
| Return IDs, surnames and ages for men with either name | 2,498 | 1.825 ms | 19.8 ms | EvaCol 10.8× |
| Count the people with each of three names | 3 | 0.1 ms | 14.8 ms | EvaCol 148× |
| Find people who match one of eight pairs of name and age | 176 | 1.537 ms | 32.9 ms | EvaCol 21.4× |
| Return IDs and surnames for 16 surnames | 10,328 | 5.25 ms | 8.7 ms | EvaCol 1.66× |
| The same 16 surnames, with the surname indexed | 10,328 | 5 ms | 9.4 ms | EvaCol 1.88× |
| Return names and ages for 40 scattered IDs | 40 | 0.1059 ms | 4.397 ms | EvaCol 41.5× |
| Return names and ages for 1,024 scattered IDs | 1,024 | 1.988 ms | 8.35 ms | EvaCol 4.2× |
| Return salaries of the Ivans with one of 16 surnames | 1,291 | 5.6 ms | 11.8 ms | EvaCol 2.11× |

<!-- /results:inputs -->

The first four rows give the collection to the value of the first
pattern, where no index exists. EvaCol answers a short collection
[once for each element](execution-reference.md#collection-input-runs), each with the scan
that a constant would get, and adds the rows to one result. A count
for each name comes from the number of matches and builds no rows.
The row with eight pairs is a
[relation input](query-inputs.md#tuple-and-relation-inputs), which binds a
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
| Find people named Ivan or aged 35 | 2,677 | 2.287 ms | 5.6 ms | EvaCol 2.45× |
| Count people named Ivan or aged 35 | 1 | 3.225 ms | 6.5 ms | EvaCol 2.02× |
| Return surnames and ages of men named Ivan or surnamed L7 | 1,523 | 3.725 ms | 19.7 ms | EvaCol 5.29× |
| Return salaries of Ivans under 20 or paid over $90,000 | 684 | 1.825 ms | 14.3 ms | EvaCol 7.84× |
| Find Ivans aged 35 or known as A3 | 678 | 6.85 ms | 24.2 ms | EvaCol 3.53× |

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
| Edit and run the two-name query again | 2.725 ms | 4.6 ms | EvaCol 1.69× |
| Build the two-name result as a view | 35.9 ms | — | — |
| Edit and read the maintained two-name result | 24.61 µs | — | — |
| Edit and run the name-or-age query again | 2.413 ms | 5.8 ms | EvaCol 2.4× |
| Build the name-or-age result as a view | 5.4 ms | — | — |
| Edit and read the maintained name-or-age result | 29.69 µs | — | — |

<!-- /results:choiceViews -->

Each edit takes one person out of the result. The view rows time
EvaCol alone, since DataScript has no maintained result, and its
fresh query after the same edit is the row to set them against.
[How a view maintains an `or`](maintain-clauses.md#or) and
[a collection input](maintain-sources.md#inputs) describes the work
behind the last row of each group.

### Clauses named by a rule { #rules }

A [rule](query-rules.md#rules) names a group of clauses, and a query
calls it where it would have written them. Both libraries take the
same rules as the `%` input. Each query below runs on the 20,000
people of the queries above, and the row beneath it is the same query
with its clauses written out.

<!-- results:rules -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return IDs, surnames and ages for men named Ivan, with two tests as rules | 1,249 | 0.675 ms | 13.3 ms | EvaCol 19.7× |
| The same query with its clauses written out | 1,249 | 0.675 ms | 10 ms | EvaCol 14.8× |
| The same answer through one rule that calls the other two | 1,249 | 0.7 ms | 11.2 ms | EvaCol 16× |
| That query written out, both tests first | 1,249 | 0.825 ms | 9.6 ms | EvaCol 11.6× |
| Find people named Ivan or aged 35, as a rule of two definitions | 2,677 | 1.813 ms | 6.5 ms | EvaCol 3.59× |
| The same query written as an or | 2,677 | 1.825 ms | 4.8 ms | EvaCol 2.63× |
| Find Ivans aged 35 or known as A3, as a rule of two definitions | 678 | 5.875 ms | 19.1 ms | EvaCol 3.25× |
| The same query written as an or-join | 678 | 6.15 ms | 19.7 ms | EvaCol 3.2× |

<!-- /results:rules -->

EvaCol [replaces each call by the clauses of its rule](query-rules.md#rules)
when it compiles the query, and keeps the compiled steps for the
query and its rules. A query with rules then runs the steps of the
query written out, so nothing in the query separates the two rows of
a pair. The two EvaCol medians were within a tenth of each other in
seven of the eight pairs, taking both sizes, and so were the two
times on 22 of the 24 pages. The eighth pair is the rule that calls
two others, at 20,000 people, where the query with the rule had the
lower median, 0.7 ms against 0.825 ms. On the two pages that
differed by more than a tenth, the query with the rule was the
quicker on one, by 18%, and the slower on the other, by 23%. The
steps account for neither, since they are the same. A rule
of two definitions becomes an
[`or-join`](query-or.md#or-join) with a branch for each, so the last
two pairs are the [disjunctions above](#inputs-and-disjunction) under
another name.

DataScript evaluates a rule while the query runs. Its query with
rules had the higher median in seven of the eight pairs, taking both
sizes, and took longer than the query written out on 21 of the 24
pages. The exception is the last pair at 20,000 people, where the
query with the rule was the quicker on all three pages, by 3% to 6%.

A [view](views.md) over a query with rules is the view of the query
written out, and is updated from the changed facts alone.

<!-- results:ruleViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Edit and run the query of one-definition rules again | 0.8 ms | 16.6 ms | EvaCol 20.7× |
| Build its result as a view | 8.4 ms | — | — |
| Edit and read the maintained result | 14.84 µs | — | — |
| Edit and run the query of the two-definition rule again | 1.838 ms | 6.8 ms | EvaCol 3.7× |
| Build its result as a view | 4 ms | — | — |
| Edit and read the maintained result | 22.27 µs | — | — |

<!-- /results:ruleViews -->

The first edit takes one man named Ivan out of the result of the
first query above, and the second takes one person out of the result
of the fifth. The view rows time EvaCol alone, since DataScript has
no maintained result, and its fresh query with the same rules after
the same edit is the row to set them against.

### A value that may be absent, and maps in the rows { #optional-values }

[`get-else`](query-absence.md#get-else) binds the value of an attribute or
a default, and [`missing?`](query-absence.md#missing) finds the entities
with no value. A [pull expression](query-pull.md#pull-in-find) puts an
entity's map in each row. All three run here on the 20,000 people of
the [nested pulls](#nested-pulls), with the salary of every fourth
person left out.

<!-- results:optionalValues -->

| Operation | Results | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return every person with their salary, or 0 | 20,000 | 9.225 ms | 108.3 ms | EvaCol 11.7× |
| Count people whose salary, or 0, is under $50,000 | 1 | 16.8 ms | 123.2 ms | EvaCol 7.33× |
| Find the people with no salary | 5,000 | 4.688 ms | 47.6 ms | EvaCol 10.2× |

<!-- /results:optionalValues -->

The first row returns a row for every person, 15,000 of them with a
salary and 5,000 with the default. EvaCol reads the salary as
[one more output column](execution-results.md#late-materialisation) of the
person, so each row costs about what a row costs when a plain pattern
reads the salary. The count tests the defaulted
value with a predicate, which a column cannot do, and runs
[step by step](execution.md#bindings). `missing?` is a negated
pattern and is timed as one.

<!-- results:pulledRows -->

| Operation | Rows | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return a map of three attributes for each of 40 people | 40 | 0.1305 ms | 1.666 ms | EvaCol 12.8× |
| The same map for 1,024 scattered people | 1,024 | 2.987 ms | 10.55 ms | EvaCol 3.53× |
| Return a map with the leader inside for each of 40 people | 40 | 0.1578 ms | 2.306 ms | EvaCol 14.6× |
| The same nested map for 1,024 scattered people | 1,024 | 3.638 ms | 12.8 ms | EvaCol 3.52× |
| Return a map of three attributes for everyone named Ivan | 2,500 | 4.25 ms | 13.8 ms | EvaCol 3.25× |
| Return a map with the leader inside for everyone named Ivan | 2,500 | 5.85 ms | 20 ms | EvaCol 3.42× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 1.95 ms | — | — |

<!-- /results:pulledRows -->

In the first four rows the people are a
[collection of IDs](query-inputs.md#collection-inputs), 40 in order or
1,024 scattered, and the pattern is flat or follows the reference to
the leader. In the next two the query finds the 2,500 people named
Ivan by scanning the names.

The last row is the same result got the older way: a query for the
IDs of the Ivans, then one `d/pull-many` over the sorted IDs. It
returns a vector of maps where the pull expression returns a set of
rows, and building that set, which hashes every map, is the
difference between the two rows. The
[collection form](#forms) returns that vector from the one call.

A [view](view-pull.md#pulled-columns) keeps the maps current. The rows
below build the nested maps of the Ivans as a view and then make four
edits: to an Ivan's own age, to the age of someone who leads an Ivan,
and to a name so that one person enters the result or leaves it. The
next pair repeats the first edit on a view of flat maps.

The last row is a view of another shape: each Ivan with the people
that Ivan leads, read through a
[reverse reference](pull-references.md#reverse). The edit changes the age of
someone an Ivan leads. The pattern does not name an age, so the view
is woken, finds that the person had facts before and has them after,
and pulls nothing.

<!-- results:pulledViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Build the nested maps of the Ivans as a view | 12.2 ms | — | — |
| Change an Ivan's age and run the query again | 6.05 ms | 20.6 ms | EvaCol 3.4× |
| Change an Ivan's age and read the view | 26.95 µs | — | — |
| Change a leader's age and run the query again | 5.9 ms | 21 ms | EvaCol 3.56× |
| Change a leader's age and read the view | 25 µs | — | — |
| Name one more person Ivan and run the query again | 6.1 ms | 21.8 ms | EvaCol 3.57× |
| Name one more person Ivan and read the view | 30.47 µs | — | — |
| Rename an Ivan and run the query again | 6.25 ms | 21.3 ms | EvaCol 3.41× |
| Rename an Ivan and read the view | 18.36 µs | — | — |
| Change an Ivan's age and run the flat query again | 4.3 ms | 12.9 ms | EvaCol 3× |
| Change an Ivan's age and read the view of flat maps | 16.41 µs | — | — |
| Change the age of someone an Ivan leads and read the view of teams | 12.11 µs | — | — |

<!-- /results:pulledViews -->

Each fresh query builds every map again. The view pulls the one
entity whose map read the changed fact and replaces the one row that
shows it, so its time does not grow with the number of rows. The view
rows time EvaCol alone, and each includes the transaction that makes
the edit.
[How a pulled column is maintained](maintain-pull.md#pulled-columns)
describes the work behind them.

### A vector of values, one row or one value { #forms }

`:find` can ask for its rows in
[another form](query-forms.md#find-forms). The collection form returns a
vector of single values, the tuple form one row and the scalar form
one value, and `:keys` turns each row into a map. DataScript has
every one of these, so each row below runs the same query in both
libraries. The people are those of the optional values, and 2,500 of
the 20,000 are named Ivan.

<!-- results:forms -->

| Operation | Rows | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Count the Ivans, as one number | 1 | 0.02188 ms | 3.25 ms | EvaCol 149× |
| Count the Ivans with their lowest and highest age, as one row | 1 | 0.125 ms | 7.25 ms | EvaCol 58× |
| Return the IDs of the Ivans, as a vector | 2,500 | 0.5938 ms | 2.5 ms | EvaCol 4.21× |
| Return each Ivan's ID and age, as a map for each row | 2,500 | 2.35 ms | 8.7 ms | EvaCol 3.7× |
| Return a map for each Ivan, as a vector | 2,500 | 1.25 ms | 11.1 ms | EvaCol 8.88× |
| Return a map for each Ivan, as rows | 2,500 | 3.95 ms | 13.8 ms | EvaCol 3.49× |
| Query the Ivans, then pull their maps in a second call | 2,500 | 2.05 ms | 10.5 ms | EvaCol 5.12× |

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
collection took 1.25 ms, the rows 3.95 ms and the two calls 2.05 ms.

A [view shows the form](view-forms.md#forms) that its query asks for. The
rows below make one edit and read the result, from a fresh query in
both libraries and from a view in EvaCol.

<!-- results:formViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Name one more person Ivan and count again | 0.02656 ms | 3.15 ms | EvaCol 119× |
| Name one more person Ivan and read the maintained count | 19.14 µs | — | — |
| Name one more person Ivan and return the vector of IDs again | 0.7188 ms | 2.6 ms | EvaCol 3.62× |
| Name one more person Ivan and read the maintained vector of IDs | 0.1004 ms | — | — |
| Change an Ivan's age and return the vector of maps again | 1.5 ms | 14.5 ms | EvaCol 9.67× |
| Change an Ivan's age and read the maintained vector of maps | 0.102 ms | — | — |

<!-- /results:formViews -->

A view keeps the rows and makes the form from them. One row enters
the count's result and one leaves, and the number shown is the new
row's. The vector of IDs is built again from its 2,501 rows whenever a
row enters or leaves, so its time grows with its length. It took
0.1004 ms where the count took 19.14 µs, and the difference is the
cost of building the vector. With 251 IDs, among 2,000 people, the
two took 22.66 µs and 20.31 µs. The vector of maps pulls the one
entity that changed and is built again in the same way.

### Rows in order, and a window of them { #order-and-limit }

A query can [put its rows in an order and return a window of
them](query-order.md#order-and-limit). DataScript has no order, so its
column times what a DataScript program does instead: it runs the query
without the three sections, sorts the rows in the caller with a
comparator written for those rows, and takes the window. Both sides
must return the same vector before either is timed. The people are
those of the [queries](#filtering-and-projecting-several-fields).

<!-- results:orderedQueries -->

| Operation | Rows | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: | ---: |
| Return the 20 highest salaries, highest first | 20 | 9.25 ms | 23.9 ms | EvaCol 2.58× |
| Return every salary, highest first | 20,000 | 12.4 ms | 21.7 ms | EvaCol 1.75× |
| Return the first 20 people by surname | 20 | 10.25 ms | 30.6 ms | EvaCol 2.99× |
| Return everyone by surname | 20,000 | 20.7 ms | 27.6 ms | EvaCol 1.33× |
| Return a map for each of the 20 best paid | 20 | 10.63 ms | 22.4 ms | EvaCol 2.11× |
| Return the 20 highest salaries, each row as a map | 20 | 8.4 ms | 22.1 ms | EvaCol 2.63× |
| Return the highest salary and whose it is, as one row | 1 | 8.4 ms | 11.2 ms | EvaCol 1.33× |

<!-- /results:orderedQueries -->

EvaCol [selects a short window without sorting the
rows](execution-results.md#windows), and sorts all of them when the window is
the whole result. It finds the rows first, as any query does, and for
a short window that is most of the time: the 20 highest salaries took
9.25 ms and every salary in order 12.4 ms. The last three rows are the window of 20 in
[other forms](query-order.md#ordered-forms). For the pulled maps, EvaCol
pulls the 20 people of the window, and the DataScript side does the
same with one `pull-many` after its sort. For rows as maps, the
DataScript side makes maps of the 20 rows it kept. For the first row,
it finds the row with one pass over the result and sorts nothing, and
that row is one of the two closest of the seven, 8.4 ms against
11.2 ms.

A [view with an order](view-windows.md#windows) keeps every row in order and
shows the window. The rows below edit one fact and read the view. The
first row is the alternative, the same edit followed by the query run
again on each library.

<!-- results:orderedViews -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Raise someone into the 20 best paid and run the query again | 8.8 ms | 21.3 ms | EvaCol 2.42× |
| Raise someone, read a view of every salary, and sort and take in the caller | 10.9 ms | — | — |
| Build the 20 highest salaries as a view | 33.2 ms | — | — |
| Change a salary below the window and read the view | 17.19 µs | — | — |
| Raise someone into the window and read the view | 17.97 µs | — | — |
| Lower the best paid out of the window and read the view | 18.36 µs | — | — |
| Raise someone into the window and read the view of rows as maps | 19.14 µs | — | — |
| Raise someone to the top and read the view of the first row | 17.58 µs | — | — |
| Build the maps of the 20 best paid as a view | 31 ms | — | — |
| Change the age of someone below the window and read the view of maps | 9.766 µs | — | — |
| Change the age of someone in the window and read the view of maps | 19.14 µs | — | — |
| Raise someone into the window and read the view of maps | 29.3 µs | — | — |
| Build every salary in order as a view | 33.6 ms | — | — |
| Raise someone to the top of every salary in order and read the view | 0.3625 ms | — | — |

<!-- /results:orderedViews -->

The view rows time EvaCol alone, and each includes the transaction
that makes the edit. The second row is what the view replaces: the
same edit, a read of a view with no order, and a sort and a take of
20 in the caller. It took 10.9 ms at 20,000 people and 0.9125 ms at
2,000. The window took 17.97 µs and 21.09 µs, so its cost does not
follow the number of rows. A window of 20 costs about the same
whether the edit falls below it or moves a row into it, since either
one replaces a row among the rows in order and then reads at most 20
rows. A view of
rows as maps makes one map for the row that entered and keeps the
other 19, and a view of the first row keeps a window of one. The view
of pulled maps pulls a person only when a row enters the window or a
map in it changes. The last row is a view with no limit, whose window is
every row: each change builds that vector again, so its time grows
with the number of rows, from 56.25 µs at 2,000 people to 0.3625 ms
at 20,000. Each view is built once, and a view with an order took
33.2 ms to build, about what the plain view of as many rows in
[the next section](#sorting-in-the-caller) took, 32.2 ms.
[How a window is maintained](maintain-windows.md#windows) describes the
work behind these rows.

### An order that the caller sorts { #sorting-in-the-caller }

An order term is a value of `:find`, compared in
[one fixed order](queries.md#order-of-values). For any other order,
such as one that ignores case or follows a language, the query leaves
the three sections out and the [caller sorts](queries.md#limits).
[A subscription](live-lists.md#ordering) is where a re-frame2
application does it. The rows below time that work in EvaCol alone,
on the people of the [optional values](#optional-values). Each
changes one person's age, reads a row of age and ID for every person,
sorts the rows with a comparator and takes the first 20.

<!-- results:ordering -->

| Operation | 2,000 people | 20,000 people |
| --- | ---: | ---: |
| Change an age, query every age, sort and take 20 | 1.863 ms | 23.9 ms |
| Build the view of every age and ID | 2.6 ms | 32.2 ms |
| Change an age, read that view, sort and take 20 | 1.063 ms | 15.8 ms |
| The same, then pull the maps of those 20 | 1.175 ms | 16.7 ms |
| Build the view of every age and map | 6.9 ms | 101.7 ms |
| Change an age, read the view of maps, sort and take 20 | 1.225 ms | 23.8 ms |

<!-- /results:ordering -->

The first row runs the query again after the edit, and the third
reads a view of the same rows. Both sort every row. Reading the view
costs nothing and the edit costs microseconds, so the third row's
15.8 ms at 20,000 people is the sort.

The last three rows end with the maps of the 20 people. The fourth
row takes the 20 IDs from the sorted rows and gives them to a query
with a [collection input](query-inputs.md#collection-inputs) that pulls
their maps, so 20 maps are pulled however long the list is, and the
row's time is the third's to within the noise of the run. The last
two rows keep a view with every person's map beside the age and sort
that. The view of maps takes about three times as long to build and holds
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
| Fetch 40 consecutive IDs | 4.297 µs | 54.69 µs | EvaCol 12.7× |
| Fetch 40 scattered IDs | 6.641 µs | 57.81 µs | EvaCol 8.71× |
| Fetch 1,024 consecutive IDs | 0.08125 ms | 1.4 ms | EvaCol 17.2× |
| Fetch 1,024 scattered IDs | 0.1594 ms | 2.5 ms | EvaCol 15.7× |

<!-- /results:pulls -->

[The pull reference](pull-reference.md#reading) describes how EvaCol reads a batch of
IDs.

### Fetching records with the records they refer to { #nested-pulls }

A [nested pull](pull-references.md#nested) returns each entity together with the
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
| Fetch 40 people, each with their leader | 79 | 5.859 µs | 93.75 µs | EvaCol 16× |
| Fetch the same 40 people with one call each | 79 | 0.03828 ms | 0.1094 ms | EvaCol 2.86× |
| Fetch 1,024 people, each with their leader | 2,047 | 0.1125 ms | 2.3 ms | EvaCol 20.4× |
| Fetch 1,024 scattered people, each with their leader | 2,047 | 0.2594 ms | 4.35 ms | EvaCol 16.8× |
| Build the same 1,024 maps from two flat pulls | 2,047 | 0.6563 ms | — | — |
| Fetch 1,024 people, each with the three they follow | 4,096 | 0.2938 ms | 6.1 ms | EvaCol 20.8× |
| Fetch 1,024 people, each with the three they lead | 4,096 | 0.4063 ms | 8.8 ms | EvaCol 21.7× |
| Fetch 1,024 people, each with every leader above them | 6,625 | 0.3125 ms | 9.5 ms | EvaCol 30.4× |
| Fetch one person with everyone below them | 1,093 | 0.2375 ms | 2.1 ms | EvaCol 8.84× |

<!-- /results:nested -->

EvaCol had the lower median on every pull of a batch, by 8.8 to 30
times. `d/pull-many` reads
[one level of the pattern at a time](pull-many.md#nested-batches) for the
whole request. For the third row it reads the names and the leaders of
the 1,024 people, sorts the 341 leaders they share between them and
reads those names in a second pass. Each leader's map is built once
and placed in the result of everyone that person leads.

The second row asks for the first row's 40 people with a separate
`d/pull` for each. One entity leaves no batch to read together, and
EvaCol's lead is the smallest of the table: it took 0.03828 ms and
DataScript 0.1094 ms for the 40 calls.

The fifth row builds the result of the third without a nested pattern:
one flat `d/pull-many` for the people, a second for their leaders and
a merge in application code. It took 0.6563 ms, nearly six times as
long as the nested pull.

The sixth and seventh rows follow a reference that leads to several
people. The sixth goes forwards, to the three people each person
follows. The seventh goes
[backwards](pull-references.md#reverse) along `:leader`, to the three people each
person leads, through the reverse index. Going backwards took about
two fifths longer than going forwards.

The last two rows are [recursive](pull-recursion.md#recursion). The eighth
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
| Load employees in a single transaction | 15.4 ms | 175 ms | EvaCol 11.4× |
| Fetch one complete employee by ID | 0.5859 µs | 2.319 µs | EvaCol 3.96× |
| Change one value | 5.469 µs | 7.227 µs | EvaCol 1.32× |
| Find all engineers by indexed department | 0.725 ms | 1.037 ms | EvaCol 1.43× |
| Find employees earning at least $140,000 | 0.55 ms | 4.95 ms | EvaCol 9× |
| Find engineers earning at least $100,000 | 0.6187 ms | 3.2 ms | EvaCol 5.17× |
| Give one raise, then find eligible engineers | 0.6063 ms | 3.425 ms | EvaCol 5.65× |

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

;; One employee. One in four is in "Eng", and the pay varies with the ID.
(defn person [id]
  {:db/id id
   :dept (if (= 1 (mod id 4)) "Eng" "Sales")
   :pay (+ 60000 (mod (* id 7919) 100000))})

;; 16,384 employees, loaded into an EvaCol and a DataScript database.
(def rows (mapv person (range 1 16385)))
(def db (d/db-with (d/empty-db {:dept {:type :string :index? true}
                                :pay  {:type :int}}) rows))
(def ref-db (ds/db-with (ds/empty-db {:dept {:db/index true}}) rows))

;; Each engineer on a pay of at least $100,000.
(def eligible
  '[:find ?e
    :where [?e :dept "Eng"]
           [?e :pay ?p]
           [(>= ?p 100000)]])

;; The raise takes employee 1, an engineer, past $100,000.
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
one of the [count shortcuts](execution-shortcuts.md#count-shortcuts). A predicate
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
;; DataScript returns a sequence under an aggregate, hence the set.
(set (ds/q filtered ref-db))        ;; => #{["Eng" 2457] ["Sales" 7372]}
```

<!-- results:groups -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Count employees in two indexed departments | 0.0009155 ms | 16 ms | EvaCol 17500× |
| Count people earning at least $100,000 by department | 0.08437 ms | 19.8 ms | EvaCol 235× |
| Count employees in 16 teams without an index | 0.02969 ms | 20.2 ms | EvaCol 680× |
| Count employees in 1,024 teams without an index | 0.8667 ms | 25.1 ms | EvaCol 29× |

<!-- /results:groups -->

The last two rows use separate databases of the same size with one team
attribute per employee and no reverse index. Every team has the same
number of members. They show how the number of groups affects the work
of building a result.

## The cost of transactions, singly and in batches { #how-much-does-each-transaction-cost }

DataScript was faster at individual inserts and removals. EvaCol was
faster when the same people were added in one transaction, and took
three tenths less time when the removals were made in one
transaction. With 64 people to a transaction EvaCol took a fifth
less, 13.5 ms against 16.7 ms.

<!-- results:writes -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Add people, one transaction per fact | 41.8 ms | 28.5 ms | DataScript 1.47× |
| Add people, one transaction per person | 26.5 ms | 21.1 ms | DataScript 1.26× |
| Add people, 64 per transaction | 13.5 ms | 16.7 ms | EvaCol 1.24× |
| Add people in one transaction | 1.9 ms | 15.4 ms | EvaCol 8.11× |
| Remove odd IDs individually in order | 20.9 ms | 13.2 ms | DataScript 1.58× |
| Remove odd IDs individually in scattered order | 20.3 ms | 13 ms | DataScript 1.56× |
| Remove odd IDs in one transaction | 7.9 ms | 11.3 ms | EvaCol 1.43× |

<!-- /results:writes -->

The [write fixture](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/workloads.cljs)
adds five facts per person, in a fixed order. Each of the first four rows
builds the same database of 1,024 people. Each of the last three starts
with that database and removes every odd ID. Times cover **all transactions
in the row**. The interactive comparison also has the 128-person run.

EvaCol had the shortest bulk load. Its
[initial loader](saving.md#load-an-initial-batch) packs the columns
directly from the staged additions. These timings cover a vector loaded
before any query is active. With separate transactions, each new
database [must leave its parent intact](block-updates.md#updating). Changing
several attributes of a person in one transaction also lets the
[entity directory](ea.md#entity-directory) publish a single final field
set for that person. A batch suits edits whose readers can wait for the
whole transaction.

### The effect of a smaller block { #does-a-smaller-block-help }

With 64 rows per block in place of the default 512, EvaCol removed
people one at a time in about a tenth less time. Adding them one at
a time took the same time with either size, to within the spread of
the run.

<!-- results:blocks -->

| One transaction per person | 512 rows per block | 64 rows per block |
| --- | ---: | ---: |
| Add people, one transaction per person | 26.5 ms | 25.7 ms |
| Remove odd IDs individually in scattered order | 20.3 ms | 18.1 ms |

<!-- /results:blocks -->

These EvaCol controls change only the target
[block size](block-updates.md#block-size). The same 1,024 people are added, or
half of them removed. A smaller block can reduce copying during an
edit. It can also mean visiting more blocks during a scan, which this
table does not time. A choice of block size needs both workloads
measured.

### Creating entities whose IDs the database allocates { #new-entities }

A transaction can leave the choice of an ID to the database, with a
[map that has no `:db/id`](new-entities.md#new-entities) or with a
[temporary ID](new-entities.md#temporary-ids). Both libraries accept the
same transactions here and allocate the same IDs. The people are those
of the write cases above, as entity maps of five facts each. In the
last two rows each person also follows up to three others, named by
their temporary IDs. The last row starts from a database that already
holds 1,024 such people, and the others start from an empty one. The
final facts of both libraries are compared before either is timed.

<!-- results:create -->

| Operation | EvaCol | DataScript | Lower time |
| --- | ---: | ---: | ---: |
| Create people with temporary IDs in one transaction | 2.5 ms | 46 ms | EvaCol 18.4× |
| Create people from maps with no ID in one transaction | 2.3 ms | 45.1 ms | EvaCol 19.6× |
| Create people with temporary IDs, one transaction per person | 34 ms | 45.3 ms | EvaCol 1.33× |
| Create people who follow each other in one transaction | 3.5 ms | 60.6 ms | EvaCol 17.3× |
| Create as many again in a database that holds them | 25.8 ms | 59 ms | EvaCol 2.29× |

<!-- /results:create -->

EvaCol had the lower median in every row. The loads into an empty
database go through its
[initial loader](saving.md#load-an-initial-batch), which packs each
column once, and DataScript took 17 to 20 times as long.
With one transaction per person only the first transaction can use the
loader, and DataScript took about a third longer. The last row is one ordinary
transaction on a database that already holds 1,024 people, and EvaCol
took less than half as long.

The next table is EvaCol alone. It sets each case beside the same
people added with IDs chosen in advance, so the difference in a row is
what allocation costs.

<!-- results:explicit -->

| EvaCol alone | IDs from the database | Explicit IDs |
| --- | ---: | ---: |
| Create people with temporary IDs in one transaction | 2.5 ms | 2.2 ms |
| Create people with temporary IDs, one transaction per person | 34 ms | 33.3 ms |
| Create people who follow each other in one transaction | 3.5 ms | 3.2 ms |
| Create as many again in a database that holds them | 25.8 ms | 22.2 ms |

<!-- /results:explicit -->

Allocation added 0.3 ms to the first load, and 3.6 ms to the last row,
which adds as many people again to a database that holds them. In the
other two rows the two columns are within the variation between
pages. EvaCol stages each new entity
under a slot number until it has read the whole transaction, because
the ID must be above every explicit ID in the transaction. A temporary
ID is looked up in a map each time it is mentioned, and a map with no
ID needs no lookup.

### Naming entities by a unique value { #lookup-refs-and-upserts }

A transaction can name an entity by a value instead of an ID, with a
[lookup ref](lookup-refs.md#lookup-refs) or with an entity map that carries
an [upsert value](lookup-refs.md#upsert). In this suite each of the people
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
| Update everyone from maps keyed by email, in one transaction | 9 ms | 21.3 ms | EvaCol 2.37× |
| The same maps, each with a temporary ID | 8.1 ms | 18.9 ms | EvaCol 2.33× |
| Update everyone by email, one transaction per person | 11.9 ms | 21.2 ms | EvaCol 1.78× |
| Maps keyed by email, each referring to an earlier map | 17.2 ms | 32.8 ms | EvaCol 1.91× |
| The first 128 people as maps keyed by email, each referring to later maps | 2 ms | 254.5 ms | EvaCol 127× |
| Update half of the people and create the other half | 9.2 ms | 23 ms | EvaCol 2.5× |
| Load people keyed by email into an empty database | 3.6 ms | 62.5 ms | EvaCol 17.4× |
| Set a value by lookup ref, one transaction per person | 8.8 ms | 14.3 ms | EvaCol 1.63× |
| Set a value by lookup ref for everyone in one transaction | 4.8 ms | 11.8 ms | EvaCol 2.46× |
| Fetch 1,024 scattered people by lookup ref | 0.7719 ms | 5.35 ms | EvaCol 6.93× |

<!-- /results:keyed -->

EvaCol had the lower median in every row. Where everyone is updated
from maps in one transaction, with or without temporary IDs, it took
less than half as long as DataScript. EvaCol reads such a transaction on its
ordinary ordered path and finds the entity of each map with one
lookup in the
[reverse index](indexes.md#references-and-unique-attributes-are-always-indexed)
of the email attribute. The load into an empty database goes through
the [initial loader](saving.md#load-an-initial-batch) and took a
seventeenth of DataScript's time. Fetching 1,024 people by lookup ref
took a seventh.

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
| Update everyone from maps keyed by email, in one transaction | 9 ms | 6.2 ms |
| Update everyone by email, one transaction per person | 11.9 ms | 11.1 ms |
| Maps keyed by email, each referring to an earlier map | 17.2 ms | 14.5 ms |
| The first 128 people as maps keyed by email, each referring to later maps | 2 ms | 1 ms |
| Set a value by lookup ref, one transaction per person | 8.8 ms | 8.2 ms |
| Set a value by lookup ref for everyone in one transaction | 4.8 ms | 3.6 ms |
| Fetch 1,024 scattered people by lookup ref | 0.7719 ms | 0.1969 ms |

<!-- /results:keyedIds -->

Naming everyone by email in one transaction of maps took 9 ms where
explicit IDs took 6.2 ms, so the lookups added about three
microseconds a person. Each map asks the index who holds its address before any of
its facts is staged, and again when the address itself is staged.
With one transaction per person the two took 11.9 ms and 11.1 ms.

A lookup ref is resolved once, with one probe of the index, so it
adds about what one of a map's lookups adds: about a microsecond a
person, and about a millisecond over these 1,024 people. The two rows
that set a salary through a lookup ref took 0.6 ms and 1.2 ms longer
than their twins, and the maps that refer to earlier maps took 2.7 ms
longer. Each was behind its twin on two pages of the three and ahead
of it on the other. That is about what one row varies from page to
page of a recording: in this one the by-ID twin of the fifth row took
8.2 ms, 10.4 ms and 5.6 ms. The maps with forward
references took twice as long as their twin, 2 ms against
1 ms for 128 people, which is the price of the placeholders. A pull
by lookup ref took nearly four times as long as the same pull by ID,
0.7719 ms against 0.1969 ms for 1,024 people. The pull by ID reads sorted IDs in batches, and each lookup
ref adds one probe of the index before that.

## When a materialised view pays off { #when-a-maintained-view-pays-off }

At 16,384 employees, building a [materialised view](views.md) of the
engineers' salary query above took 6 ms. One raise followed by a
read of the view took 0.01465 ms, and one raise followed by a fresh
query took 0.6063 ms.
[When a view repays its cost](measurements.md#when-a-view-pays-off) gives the
general rule.

The code below materialises the `eligible` query on the employee
fixture. `d/materialise` computes the initial result and retains enough
information to update it when facts change.

```clojure
;; The view of the eligible engineers, and the database after the raise.
(def live (d/materialise db :eligible eligible))
(def updated (d/db-with live edit))

(count (d/view updated :eligible))                  ;; => 2458
;; The view equals DataScript's answer after the same raise.
(= (d/view updated :eligible)
   (ds/q eligible (ds/db-with ref-db edit)))       ;; => true
```

The following table compares two **EvaCol** strategies. The first
row is a one-time setup cost. Each of the other rows includes the edit.

<!-- results:views -->

| Operation | 4,096 employees | 16,384 employees |
| --- | ---: | ---: |
| Create the eligible engineers view | 1.6 ms | 6 ms |
| Give one raise and read the maintained result | 0.01328 ms | 0.01465 ms |
| Give one raise, then find eligible engineers | 0.1875 ms | 0.6063 ms |

<!-- /results:views -->

<!-- results:payoff -->

At 16,384 employees, the view costs 6 ms to build. Each edit and read costs 0.01465 ms versus 0.6063 ms for a fresh EvaCol query. At that rate, **11 edits and reads** would recover the build cost.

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
| Change one value | 4.883 µs | 8.984 µs | EvaCol 1.84× |
| Edit and run the three-field query again | 0.75 ms | 9.2 ms | EvaCol 12.3× |
| Build the three-field result as a view | 7.8 ms | — | — |
| Apply one edit with that view active | 14.84 µs | — | — |
| Read the existing view and its result count | 0.07019 µs | — | — |
| Edit and read the maintained three-field result | 14.45 µs | — | — |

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
smaller trees, and faster in DataScript on the two larger trees, by
8% and by 3%.

Each case asks which pairs of vertices are connected by one or more
edges. EvaCol builds a closure with `d/closure` and DataScript
evaluates a recursive rule. In the last column EvaCol updates its
existing closure after an edge is cut, while DataScript applies the
same edit and reruns the rule. **Each time pair lists EvaCol /
DataScript.**

<!-- results:graphs -->

| Shape | Pairs | Build | Pairs after cut | Cut and answer |
| --- | ---: | ---: | ---: | ---: |
| Tree of depth 3, 3 children | 102 | 0.375 ms / 1.075 ms | 89 | 0.0875 ms / 0.9 ms |
| Tree of depth 5, 3 children | 1,641 | 4.2 ms / 4.8 ms | 1,520 | 0.4625 ms / 4.5 ms |
| Tree of depth 7, 3 children | 21,324 | 62.7 ms / 57.8 ms | 20,231 | 4.837 ms / 51.6 ms |
| Tree of depth 4, 6 children | 5,910 | 13.8 ms / 13.4 ms | 5,651 | 2.031 ms / 13.2 ms |
| 3 chains of 10 edges | 165 | 0.4125 ms / 2.412 ms | 155 | 0.04062 ms / 2.2 ms |
| 3 chains of 30 edges | 1,395 | 3.7 ms / 17.44 ms | 1,365 | 0.1 ms / 19.2 ms |
| 5 chains of 30 edges | 2,325 | 6.237 ms / 21.72 ms | 2,295 | 0.0875 ms / 21.1 ms |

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
  compare all final facts against the expected set. The [branching history](test-library.md#datascript-browser-suite)
  checks intermediate states. The measurements exclude input construction,
  network traffic, serialisation and UI work.
