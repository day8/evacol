# How a query runs: lookups, scans, ID intersection and counts

`d/q` evaluates a query in two parts. It first compiles each clause
of `:where` into a **step**, in the order the clauses are written, and
gives every pattern step an **access path**: the way that step finds
its rows, chosen from what is already known when the step runs. It
then runs the steps and returns the rows that `:find` asks for.

No planner estimates costs or chooses a join order. The steps keep the
written order. A few fixed rules decide when the leading clauses can
be answered a whole column at a time: by a scan over a typed array, by
intersecting sorted arrays of entity IDs, by a count that builds no
row, or by an aggregate folded from one column. Those strategies may read the columns in an order other than the
written one, which never changes the result.

The examples use three employees. The schema also declares `:manager`,
a [reference](eav.md#references) to another employee, which holds no
facts at first.

```clojure
(require '[evacol.core :as d])

(def staff
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## One step for each clause, in the order written { #clause-order }

Compiling a query turns each clause of `:where` into one step and
keeps the steps in the order of the clauses. A
[materialised view](views.md) compiles its query once, with the same
compiler, and keeps [the same steps](differential.md#steps).

Two things add to that. An [`or`](query-or.md#or) is one step, and it
holds a list of steps for each of its branches, compiled in the same
way from what is bound where the `or` stands. A
[collection or relation input](query-inputs.md#collection-inputs) is a step
that joins the rows of the input. It stands just before the first
clause that names one of its variables, so that the clause finds them
bound. The exception is a pattern that can find its value by entity ID
without the input: the input step follows that pattern and tests the
value it found.

`d/q` keeps the steps of a query it has compiled and gives them the
inputs of each call, so a query is compiled once and not once for
each call. This works because the steps do not depend on the value of
an input. They depend on which variables the inputs bind, and `:in`
says that. The values go in when the steps run: a scalar or a tuple
goes into the binding that every match starts from, and a collection
or a relation fills its input step. Each call reads and checks its
inputs as the first call did, so an input that is refused is refused
in the same words whichever call brings it. What is kept holds no
facts and no result, so reusing it never changes a result.

What is kept does hold some of what a caller passed. The rules the
query was compiled with are kept, since the steps were made from
them. When no other input is a collection of any kind, a relation
and a tuple included, the inputs of the call that compiled the query
are kept too, and beside them the inputs of the last call, its rules
among them, so that a call with the same inputs again has nothing to
bind. A collection, a relation or a tuple is never kept, so a query
holds on to no rows of its caller.

`d/q` finds the steps it kept in one of two ways. A query vector that
the program holds, in a `def` for example, finds them by being the
same object. A vector that is built anew for each call, as a quoted
query inside a function is, finds them by its value. `d/q` hashes the
vector to find a query it kept under that hash, and then compares the
two, item by item and type by type, so that a list never passes for a
vector. That is two walks of the query, one for the hash and one for
the comparison, and the two together are a small part of what
compiling it costs. `d/q` keeps the steps of such a query the second
time it compiles it. A query that is built once and never seen again,
as one with a changing value in its text is, therefore leaves no
steps behind.

For example, both expressions below ask about three employees. The
first holds its vector and compiles the query once. The second writes
its query where it is used, so each call builds the vector anew, and
it compiles the query twice: for the first call and for the second,
whose steps the third call finds. Its variables have other names, so
it is another query than `name-of`. Had it the text of `name-of`,
which was compiled just before, its first call would be the second
compile of that text, and the two calls after it would find the steps.

```clojure
(def name-of '[:find ?name . :in $ ?e :where [?e :name ?name]])

(mapv #(d/q name-of staff %) [101 102 103])
;; => ["Maya" "Bob" "Nora"]

(mapv #(d/q '[:find ?n . :in $ ?who :where [?who :name ?n]] staff %) [101 102 103])
;; => ["Maya" "Bob" "Nora"]
```

`d/q` remembers 256 queries for finding by value. A query that is
found becomes the newest of them. When one more is compiled, the
oldest makes room for it, and its steps go with it: that is the query
that was found longest ago, or one that was compiled once and not
asked again. A query that a program keeps asking therefore stays for
as long as fewer than 256 other queries come between two of its
calls. A vector that the program holds keeps its steps for as long as
the program holds the vector, whatever that count.

A call pays for a compile in these cases.

* **The schema is another one.** A step takes its access path from
  the schema, so the steps are kept for one schema, and a database
  with another attribute, or one made by another call of
  `d/empty-db`, compiles the query again. A query keeps its steps for
  one schema at a time, so one query that is used with two schemas in
  turn is compiled at every change from one to the other.
* **A value in the text of the query changes.** A query built with
  another constant for each call, such as
  `[:find ?name :where [102 :name ?name]]` with the ID put in, is a
  new query each time. It is compiled each time. Each one also takes
  one of the 256 places until newer queries have pushed it out, and a
  program that makes many of them leaves fewer places for the queries
  it asks again. That is the stronger reason to pass the value as an
  input, which avoids both.
* **More queries are found by value than there are places.** A query
  that is written where it is used loses its steps when 256 other
  queries have come since its last call, and its next call compiles
  it. A program with that many queries in use at once keeps them in
  `def`s, where each keeps its steps whatever the count.
* **The query had to be copied.** A query that holds a lazy sequence,
  as one whose clause was built with `map` does, is copied before it
  is read, and the steps belong to the copy. Nothing is kept for such
  a query, so every call compiles it.
* **The query reads a view** made by `d/materialise`, which belongs
  to one database and not to a schema.
* **A pull pattern is an input.** A pattern is read into the steps,
  which then serve that pattern alone.
* **A collection input is empty.** No match can start, so the query
  compiles to nothing that is worth keeping.

A set of [rules](query-rules.md#rules) is part of the query, since each
call to a rule was replaced by the clauses of that rule when the query
was compiled. The steps are therefore reused when the next call passes
the same rules: the same object, or rules that equal it in every item
and type. Rules that are another object are compared on each call, so
a program that keeps its rules in a `def` spares that walk.

Compiling a query with rules costs what compiling the query written
out costs and a little more for each call that is replaced, whatever
the size of the set. The checked definitions of a set of rules are
kept with the rules object, so the set is read once, and each later
compile, of this query or of another that is given the same object,
looks up only the rules it calls. Rules that had to be copied, because
they were given as a lazy sequence or held something that can change,
are read in full on every call, and their query is compiled on every
call.

Run step by step, a query passes a set of bindings through the steps
one after another. It starts with a single binding, which holds the
scalar and tuple [`:in` inputs](query-inputs.md#inputs) if the query has
any. A pattern step extends each binding with every row that matches
it, and drops a binding that matches none. A negated pattern keeps a
binding only when no row matches. A predicate keeps a binding when its
test holds, and an arithmetic expression adds one variable to each
binding. An input step extends each binding with every row of its
collection, or, when its variables are already bound, keeps the
bindings whose values are among those rows. An `or` step gives the
same bindings to every branch and passes on what each branch produces.
A [`get-else`](query-absence.md#get-else) step reads its attribute by entity
ID for each binding and adds the value it finds, or the default. It
drops no binding. After the last step, `:find` turns the bindings
into rows, and the result set holds each distinct row once.

The bindings move through the steps one at a time. A step hands each
binding on as it makes it, and the step after it takes that binding
before the next one is made, so a query keeps no collection of
bindings between two steps. Its time and its memory therefore grow in
proportion to the bindings that pass through its steps. Two kinds of
step do collect the bindings that reach them before they go on. An
`or` step collects them because every branch reads them, and a pattern
step on the [`:arranged`](#access-paths) path collects them because it
[counts them](#arrangements) to decide how to read its column.

For example, a query that groups 200,000 people by last name, counts
each group and sums its salaries passes 200,000 bindings through two
steps. In Chromium 147 one call of it took about 0.6 s, and the same
query over 20,000 people took less than 0.1 s.

Because a binding passes through every step before the next one is
made, one call reaches from the first step to the last, and its depth
follows the number of clauses. In Chromium 147 a query of 1,000
expression clauses, each on the result of the one before, runs. One of
a few thousand such clauses exceeds the call stack of the JavaScript
engine, which then throws a `RangeError`.

A [pull expression](query-pull.md#pull-in-find) is not a step. The steps
and `:find` produce rows that hold an entity ID in its column. The
distinct IDs of the column are then sorted and pulled in
[one batch](pull-many.md#nested-batches), and each row gets its map. An
entity that stands in a hundred rows is pulled once, and a pattern
three levels deep costs three reads of the tables however many rows
there are. The pattern is compiled with the query, so a query whose
steps are reused does not read its pattern again. A pattern that is
given as an input is the exception: it is read into the steps, which
then serve that pattern alone, so such a query is compiled on each
call.

The order of the clauses matters in three ways. It fixes what is known
when each step runs, which decides that step's access path. It fixes
how many bindings reach each step, so a clause that few entities
satisfy belongs before a clause that many satisfy. And a predicate
placed directly after the pattern that binds its variable can be
applied [during a scan](#vectorised-scans), before any binding is
built. [Clause order](queries.md#clause-order) lists what must be
bound before each kind of clause.

For example, the query below has four clauses and compiles to four
steps.

```clojure
(def engineers
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(d/q engineers staff) ;; => #{[101 "Maya"]}
```

Step by step, the department step finds Maya and Bob, the salary step
reads a salary for each of them, the predicate drops Bob and the name
step runs for Maya alone.

## Each pattern step has an access path { #access-paths }

An **access path** is the method a pattern step uses to find the rows
that match. The compiler chooses it from the positions of the pattern
that are **known** when the step runs. A position is known when it
holds a constant, an `:in` input or a variable bound by an earlier
clause. A wildcard `_` and a variable appearing for the first time are
unknown.

A pattern names its attribute, which selects one
[EV table](storage.md#ev-table). That leaves two positions, the entity
and the value, and six access paths.

| Access path | Chosen when | How the step finds rows |
| --- | --- | --- |
| `:scan` | Neither position is known. | Reads the EV table from end to end. |
| `:entity` | The entity is known and the value is not. | [Finds the ID](storage.md#lookup-by-entity-id) in the EV table and reads the values stored for it. |
| `:exact` | Both positions are known. | Finds the ID and checks that it has that value. |
| `:reverse` | The value is known, the entity is not, and the attribute has a [reverse index](indexes.md#reverse-index). | Looks the value up in the reverse index. |
| `:literal` | The value is a constant, the entity is not known, the attribute has no reverse index, and no earlier clause has bound a variable. | Scans the V column once for the value. |
| `:arranged` | The value is known, the entity is not, the attribute has no reverse index, and the value is an `:in` input or an earlier clause has bound a variable. | Looks the value up in an [arrangement](#arrangements). |

The last two differ in how often the step can run. Until a clause
binds a variable, only the single starting binding reaches the step,
so a constant is found by one scan. Once a variable is bound, the step
can run once for each of many bindings, and an index pays for itself.
A value that arrives as an `:in` input is looked up in an arrangement
even in the first clause, so that queries which differ only in that
input can [share the arrangement](re-frame2.md#shared-arrangements).

A [view clause](queries.md#view-clauses), `[(:view :name) …]`, reads
the rows of a view. It is `:scan` when none of its columns is known
and `:exact` when all are. With some columns known, a clause on a view
made by `d/materialise` is always `:arranged`, because such a view has
no entity order and no reverse index. A clause that names a
[derived attribute](derive.md#derive) or a
[closure](recursion.md#closure) is planned exactly like a pattern on
that attribute, because it has an EV table. A closure is a reference
and so has a reverse index as well. With its first column known the
clause is `:entity`, and with its second it is `:reverse`.

A predicate or an arithmetic expression reads no table and has no
access path. A negated pattern gets one by the same rules. So does a
pattern inside a branch of an `or`, from what is known where the `or`
stands and what its branch has bound so far. An input step reads no
table either. Its access is `:given`: its rows came with the query,
and it looks them up by the variables that are already bound.

[`d/explain`](differential.md#explain) reports the access path of each
step of a view, under `:access`. A fresh query compiles to the same
steps, so the function below materialises a query in a database value
that is thrown away and returns its access paths. A step without one
shows its `:kind` instead.

```clojure
(defn access-paths [db query & inputs]
  (let [probe (apply d/materialise db :probe query inputs)]
    (mapv #(:access % (:kind %)) (:steps (d/explain probe :probe)))))

(access-paths staff engineers)
;; => [:literal :entity :expression :entity]

(access-paths staff '[:find ?e ?pay :where [?e :salary ?pay]])
;; => [:scan]

(access-paths staff '[:find ?name
                      :where [?e :name ?name] [?e :dept :engineering]])
;; => [:scan :exact]

(access-paths staff '[:find ?e :in $ ?dept :where [?e :dept ?dept]] :sales)
;; => [:arranged]

(access-paths staff '[:find ?e :where [?e :manager 101]])
;; => [:reverse]

(access-paths staff '[:find ?e :in $ [?dept ...] :where [?e :dept ?dept]]
              [:sales :legal])
;; => [:given :arranged]

(access-paths staff '[:find ?name :in $ [?dept ...]
                      :where [?e :manager 101] [?e :dept ?dept] [?e :name ?name]]
              [:sales :legal])
;; => [:reverse :entity :given :entity]
```

In `engineers` the department pattern comes first and has a constant
value, so it is `:literal`. When the salary and name patterns run,
`?e` is bound, so both are `:entity`. In the third query the
department pattern comes after `?e` is bound, so both of its positions
are known. In the fourth, the department arrives as an input and
`:dept` has no reverse index, so the step uses an arrangement. In the fifth,
`:manager` is a reference, and every reference has a reverse index.
In the sixth, the collection of departments is a step of its own
before the pattern that names `?dept`. In the last, `?e` is bound when
the department pattern runs, so the pattern reads the department by
entity ID and the input step follows it as a test.

A view uses a step's access path when it is built, and afterwards only
for the changed bindings that reach that step. Changes to the step's
own source go through the
[index of its left input](differential.md#what-a-step-retains). A
fresh query uses the access path wherever it runs step by step. It
often answers the leading clauses by one of the
[column-at-a-time strategies](#strategies) instead.

## An arrangement is an index a query builds for itself { #arrangements }

An **arrangement** is an index that a query builds when a step has to
find rows by something other than entity ID and no reverse index
exists. That is the case for a value lookup on an attribute without a
reverse index, and for a lookup by some of its columns into a view
made by `d/materialise`. The arrangement maps each combination of the
known columns to the set of rows that have it. For an attribute, that
is each value to its `[entity value]` rows, the information a reverse
index would hold. Where an arrangement lives depends on who runs the
query.

* **A fresh query** builds the arrangement while it runs and discards
  it when `d/q` returns. Building it reads every row of the source,
  however few of them the query goes on to use. On an attribute,
  `d/q` rarely builds one. For a single binding, one scan of the V
  column for that value does the job. For several, it notes the
  values that the bindings ask for and reads the column once, keeping
  the IDs of the rows that hold one of them. Each binding then takes
  the IDs for its value, and the joined bindings are produced one at
  a time, so the join holds no more than the column however many
  bindings come out of it. It builds the arrangement only when more
  bindings arrive than the attribute has rows, or when the pattern is
  negated. A fresh query does not use an
  arrangement that the database keeps for a view.
* **A materialised view** has its arrangements built by
  `d/materialise` and stored in the database value. Each transaction
  that changes the source applies the same
  [signed changes](differential.md#signed-changes) to the arrangement.
  Views that look up the same source by the same columns share one,
  and `d/drop-view` removes it when no remaining view uses it.
* **Live queries** share arrangements
  [between subscriptions](re-frame2.md#shared-arrangements), outside
  the database value. The last subscription to close releases them.

For example, the query below finds everyone in Bob's department. The
first step reads the department of entity `102`. The second has a
value and no entity, on an attribute without a reverse index.

```clojure
(def colleagues '[:find ?e :where [102 :dept ?d] [?e :dept ?d]])

(access-paths staff colleagues) ;; => [:entity :arranged]
(d/q colleagues staff)          ;; => #{[101] [102]}
```

One binding reaches the second step, so `d/q` scans the `:dept` column
once for `:engineering` and builds nothing.

## Clauses that only test one entity are answered a column at a time { #strategies }

Running step by step builds a binding for every row it touches. Before
doing that, `d/q` looks at the start of `:where` for clauses that only
decide which entities qualify. It can answer those one column at a
time.

A **membership test** is a pattern whose only contribution to the
query is whether an entity passes. Its entity position holds the same
variable as the first pattern of `:where`, and its value position
takes one of five forms.

| Value position | Example | The entity passes when |
| --- | --- | --- |
| A wildcard | `[?e :salary _]` | It has a salary. |
| A constant or an `:in` input | `[?e :dept :engineering]` | It has that value. |
| A variable that nothing else uses | `[?e :salary ?pay]` | It has a salary. |
| A variable used only by the predicate that follows | `[?e :salary ?pay] [(>= ?pay 100000)]` | It has a value that passes the predicate. |
| A variable used only by the two predicates that follow | `[?e :salary ?pay] [(>= ?pay 90000)] [(< ?pay 120000)]` | It has a value that passes both predicates. |

In the last two forms the predicates are part of the test, and each
has to be **scannable**. A scannable predicate comes directly after
its pattern, or directly after the one scannable predicate that does.
It names the pattern's variable first and compares it with a constant
or an input, using an operator that the column can scan for. A
pattern takes at most two predicates. A third predicate on the same
variable is another clause that needs the value, so the pattern is
not a membership test. `=` and
`not=` are scanned on every type. `<`, `<=`, `>` and `>=` against a
number are scanned on `:int`, `:long`, `:double` and `:ref`. The
[text predicates](query-predicates.md#text-predicates) against a string are
scanned on `:string`.

A pattern is not a membership test when it is negated, when it reads a
view made by `d/materialise`, when its entity variable is an `:in`
input, or when its value variable is needed later by `:find`, by
[`:with`](aggregates.md#with) or by another clause.

`d/q` collects membership tests from the first clause onward and stops
at the first clause that is not one. What happens next depends on the
clauses that remain and on `:find`.

| Shape of the query | Strategy |
| --- | --- |
| Every clause is a membership test. `:find` is the entity variable. | [ID intersection](#id-intersection). |
| Every clause is a membership test. `:find` holds only `(count ?e)` or `(count-distinct ?e)`, alone or beside `:in` inputs. | A [count shortcut](#count-shortcuts) or a [fused count](#fused-counts) where one applies. Otherwise the length of the intersected array of IDs. |
| One pattern binds a value and every other clause is a membership test. `:find` is that value with counts of the entity. | A [count for each value](#counts-for-each-value), fused with the test where it can be. |
| The membership tests are followed by one pattern that reaches the tested entity through a single-valued reference. `:find` only counts the referring entity. | [Set sizes in the reference's reverse index](#counts-through-a-reference). |
| `:find` has no [aggregate](aggregates.md). Every clause is a pattern on a single-valued attribute of one entity, or a scannable predicate. | [Late materialisation](#late-materialisation). |
| `:find` holds only aggregates of one value. The membership tests, if any, are followed by the one pattern that binds that value from a numeric column. | A [column aggregate](#column-aggregates). |
| Anything else. | ID intersection over the leading membership tests. Each surviving ID starts one binding, and the remaining steps run step by step. With no leading membership test, the whole query runs step by step. |

A query that begins with a
[collection input](query-inputs.md#collection-inputs) can use these
strategies as well. When the clauses that follow the collection start
with a membership test, `d/q` can run those clauses once for each
element, with the element as a constant, and unite the answers. The
other way is a single pass: the elements become bindings, and the
first pattern joins them all at once, as any [step](#clause-order)
does.
The runs give each element the strategies above, and the single pass
reads the pattern's column once however many elements there are.
`d/q` chooses by what one run reads and what it builds.

| What each run does | Elements that get a run each |
| --- | --- |
| Finds its element in a [reverse index](indexes.md#reverse-index), so it reads only the matching rows. | Any number. |
| Scans a numeric or a string column and only counts the matches. | Up to 64. |
| Scans a string column and builds rows, other aggregates or IDs. | Up to 32. |
| Scans a numeric column and builds rows or other aggregates. | Up to 16. |
| Scans a numeric column and returns the IDs alone. | Up to 4. |
| Scans a `:keyword` or `:any` column. | Up to 2. |

The column in the table is the first one that the clauses test
without a reverse index. A run that builds rows scans that column and
reads the others only for the rows that match. A run that counts or
returns IDs alone scans every column it tests, so its limit is divided
by the number of those columns. A larger collection is answered by the
single pass.

The limits come from timing both ways in turn on 20,000 rows, with
elements that match 10 rows each. The runs cost as much as the single
pass at about 128 elements for a count over a numeric column and 46
over a string column, at about 20 for rows from a numeric column, at
about 5 for IDs alone, between 30 and 42 for rows or IDs from a string
column and at 2 for a keyword column. Each limit sits below its point.

The rule does not know how many rows an element matches, and that
moves the point. A run that counts or intersects IDs costs the same
however many rows match, while the single pass builds a binding for
every match. Where each element matched 1% of the rows or more, the
runs were ahead at every size timed, from 2 to 64 elements: by 6 to 8
times for a count, and by about 2 times for pairs of a name and an
age. So a collection just past a limit can be answered up to 6 times
slower than the runs would have managed, and one just under a limit
up to 2.3 times slower than the single pass.

The answers of the runs unite only when `:find` has no aggregate, or
when the collection's variable is one of its grouping terms, so that
no two elements share a group. In every other case the query runs
step by step from the rows of the collection.

The strategy never changes the result. It changes which columns are
read, how much of each and in what order. Late materialisation reads
the output columns last, and a count for each value reads the grouping
column last, wherever the query writes them. Two queries with the same
tests and a different `:find` can therefore do different work.

## A vectorised scan applies one test to a whole block { #vectorised-scans }

A **vectorised scan** reads one V column
[block](blocks.md#blocks) by block and applies one test to every value
in the block. Its result is the positions that pass. The E and V
columns of a block are
[paired by position](storage.md#paired-columns), so each position
gives an entity ID without a search. The scan builds nothing for a
value that fails and reads no other attribute.

A membership test with two predicates, such as a range, is still one
scan. The first predicate is applied to the whole block, and the
second only to the values at the positions that passed.

A scan evaluates a membership test that no reverse index can answer.
It also serves a `:literal` step, and a `:scan` step followed by a
scannable predicate when that pattern is the first clause of `:where`.
A `:scan` step later in `:where` reads every row.

For example, the query below is one scan of the three salaries. The
test passes at positions 0 and 2, where the E column holds `101` and
`103`. [EV per A](storage.md#one-type-per-column) shows the same scan
position by position.

```clojure
(d/q '[:find ?e :where [?e :salary ?pay] [(>= ?pay 100000)]] staff)
;; => #{[101] [103]}
```

The loop that applies the test depends on the type of the column. An
`:int` column is an `Int32Array`, and its values are compared with the
number one at a time in JavaScript. With
[WebAssembly SIMD](simd.md) enabled they are compared four at a time.
`:long`, `:double` and `:ref` columns are scanned by a JavaScript loop
over their typed arrays. A column with a dictionary is scanned
[through the dictionary](#dictionary-scans).

**Limits.** A scan visits every value of the attribute, so its cost
grows with the table whether it finds one match or thousands. A
predicate that is not scannable is evaluated one binding at a time.
`[(<= 100000 ?pay)]` returns the same rows as `[(>= ?pay 100000)]`,
but every salary is read into a binding before it is tested.

## A dictionary scan tests each distinct value once { #dictionary-scans }

On a dictionary-encoded column the scan applies its test to the
dictionary, not to the rows. A block of a `:keyword` or `:any` column,
or of a `:string` column with repeats, stores each distinct value once
and a small integer [code](blocks.md#v-encoding) for each row. The
scan evaluates the test once for each distinct value and then finds
the rows by comparing codes. A code has meaning only inside its own
block, so the value is looked up again in the dictionary of every
block.

* **An exact value.** The scan looks the value up in the block's
  dictionary. If it is absent, the block's codes are not read.
  Otherwise the scan searches the codes for that one code.
* **`not=`.** The scan finds the value's code and keeps every row with
  a different code.
* **A text predicate.** `starts-with?`, `ends-with?` and `includes?`
  are tested once against each dictionary entry. The search string can
  be a constant or an input.

For example, the `:dept` block holds the dictionary
`[:engineering :sales]` and the codes `0 0 1`. The membership test
`[?e :dept :engineering]` becomes a search for code `0`, which is at
positions 0 and 1.

```clojure
(d/q '[:find ?e :where [?e :dept :engineering]] staff)
;; => #{[101] [102]}
```

A block of a `:string` column whose strings are all distinct
[stores no codes](blocks.md#string-columns). The position of a string
is its code. An exact match finds the string in the block and reads
the ID at that position. A text predicate has to test every string.
The three names in `staff` are distinct, so the query below tests all
three.

```clojure
(d/q '[:find ?e :where [?e :name ?n] [(starts-with? ?n "M")]] staff)
;; => #{[101]}
```

<details id="searching-by-prefix" markdown="1">
<summary>How does a prefix search use the dictionary?</summary>

A search for names starting with `"Mc"` over a block of five rows
tests only the distinct strings. In the block below there are three.

```text
E                   [ 13,  19,  21,  39,  40 ]
V codes             [  0,   1,   0,   2,   1 ]
dictionary          ["McKay", "Liu", "McNeil"]
starts-with? "Mc"   [  yes,    no,     yes  ]
matching E          [ 13,  21,  39 ]
```

If no string matched, the scan would skip the codes. If one matched,
it would search for that code. Here two match, so the scan tests the
five codes against a mask that marks the matching dictionary entries.

A scan that returns only IDs allocates the mask once and reuses it for
every block. A block whose dictionary is larger than the block size
gets a mask of its own. The scan writes the matching IDs straight into
the result array. The
[string search measurements](measurements.md#string-searches) compare
repeated team strings with distinct profile paths.

</details>

## ID intersection combines tests on one entity { #id-intersection }

Several membership tests on one entity are evaluated independently.
Each test runs over its own column and produces a sorted array of the
matching entity IDs, without repeats. Two arrays are **intersected**
by walking them together from the start and keeping the IDs that
appear in both. `d/q` uses ID intersection for the leading membership
tests whenever a count or late materialisation does not replace it.

For example, the query below has two membership tests and asks for the
entity alone.

```clojure
(d/q '[:find ?e
       :where
       [?e :dept :engineering]
       [?e :salary ?pay]
       [(>= ?pay 100000)]]
     staff)
;; => #{[101]}
```

The department scan produces `[101 102]` and the salary scan produces
`[101 103]`. Both arrays are in ID order, so one pass over the two
finds the common ID. Matching is by ID and not by position, so the two
tables can be split into blocks at different IDs, and an entity can be
missing from either.

* The tests run in the order written. Once the intersection is empty,
  the remaining columns are not scanned.
* An entity with several matching values of a
  [many-valued attribute](eav.md#many-values) contributes its ID once.
* An exact value on an attribute with a reverse index is not scanned.
  Its IDs are taken from the index and sorted. When that one test is
  the whole query, the set in the index is already the answer and
  nothing is sorted.

**Limits.** Each test scans its whole column, however few IDs the
earlier tests left. The salary scan above reads Nora's salary and
reports `103`, although Nora is not an engineer.

## Late materialisation reads output values last { #late-materialisation }

**[Late materialisation](https://www.cs.umd.edu/~abadi/papers/abadiicde2007.pdf#page=3)**
delays reading a value until its row is known to qualify. `d/q` uses
it when a query returns values without an aggregate and every pattern
reads a single-valued attribute of one entity.

The evaluator moves the patterns that test ahead of the patterns that
only supply output. The first test is answered from its own column, by
a scan or, for an exact value on an indexed attribute, from the
reverse index. For each entity that passes, the remaining tests are
checked by entity ID, in the order written, up to the first that
fails. The output values are read last, by entity ID, and only for the
entities that passed every test.

For example, the `engineers` query returns a name for each engineer
earning at least $100,000. Its tests are the department pattern and
the salary pattern with its predicate. The name pattern only supplies
output.

| ID | Department | Salary read | Name read |
| --- | --- | --- | --- |
| 101 | Engineering | 120000 passes | Maya |
| 102 | Engineering | 95000 fails | Skipped |
| 103 | Sales | Skipped | Skipped |

An entity that lacks an output attribute drops out at that read, as
the pattern requires. A stored `false` is a value and stays.

A [`get-else`](query-absence.md#get-else) on the same entity is one more
output column. Its read gives the default where the column has no
value, so no entity drops out there. That holds when its default is a
constant or an `:in` input and its result is not tested by a later
clause. Otherwise the query runs step by step.

The query under [ID intersection](#id-intersection) has the same two
tests and does different work. With `:find ?e` alone, each test scans
its whole column, and the salary scan reports Nora. With `?name` in
`:find`, only the first test scans, and the second is checked for the
two engineers it found.

**Limits.** Late materialisation is also not used when two patterns
share a value variable, or when a clause is a negation, a
`missing?`, an arithmetic expression or a predicate that is not
scannable.

## A fused count tests and counts in one pass { #fused-counts }

A **fused count** tests the values of a block and counts the matches
in the same loop. It produces a number. No array of IDs is written
and no row is built on the way. Combining the two operations in one
pass is called **operator fusion**.

`d/q` fuses a count in four cases. The second and third are built on
an **integer test**, a membership test that compares an `:int`
attribute with a number.

| `:where` holds | `:find` holds | What the pass does |
| --- | --- | --- |
| One membership test on a single-valued attribute: a number column compared with a number, or `=` or `not=` on a `:string`, `:keyword`, `:any` or `:boolean` attribute | `(count ?e)` | Counts the matching values in the V column. On a column with a dictionary it finds the value's code in each block and counts the rows that hold it. The E column is not read. |
| An integer test and an exact value of a second attribute | `(count ?e)` | Tests the integer and the second attribute's code at each position together. |
| An integer test and a pattern that binds another attribute's value | That value and `(count ?e)` | Adds each matching position to the counter for the code at that position. |
| One membership test with two predicates on a single-valued number column: a lower bound, `>` or `>=`, and an upper bound, `<` or `<=`, each against a number | `(count ?e)` | Counts the values that pass the lower bound, counts the values that the upper bound turns away, and subtracts. Each count is a pass of the first case. |

The fourth case is a range, such as
`[?e :salary ?pay] [(>= ?pay 90000)] [(< ?pay 120000)]`. Every value
that the upper bound turns away has passed the lower bound, so the
difference of the two counts is the number of values between the
bounds. When the bounds cross, nothing is counted and the answer is
[the empty set](aggregate-functions.md#empty-input). Any other pair of
predicates is counted as the length of the scan's array of IDs.

The second and third cases read two tables by position. That is valid
only when the two tables line up: they have the same blocks, and each
pair of blocks holds the same run of consecutive IDs. Position 1 of
one block is then the same entity as position 1 of the other. In the
second case the exact value must be on a `:string`, `:keyword`, `:any`
or `:boolean` attribute without a reverse index.

For example, the first query below counts the engineers earning at
least $100,000. The second is the third case, a count for each
department of the employees who pass the salary test.

```clojure
(def senior-engineers
  '[:find (count ?e)
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]])

(d/q senior-engineers staff) ;; => #{[1]}

(d/q '[:find ?dept (count ?e)
       :where
       [?e :dept ?dept]
       [?e :salary ?pay]
       [(>= ?pay 100000)]]
     staff)
;; => #{[:engineering 1] [:sales 1]}
```

The `:dept` and `:salary` blocks both cover the consecutive IDs `101`
to `103`, and code `0` means `:engineering` in this block. The
[fused count](https://github.com/day8/evacol/blob/main/src/evacol/storage.cljs)
of the first query checks both tests at each position and increments
a counter.

| Position | Department code | Salary | Add to count? |
| ---: | ---: | ---: | --- |
| 0 | 0 | 120000 | Yes |
| 1 | 0 | 95000 | No, below the threshold |
| 2 | 1 | 105000 | No, different department |

In the second query the salary test passes at positions 0 and 2, which
hold the department codes `0` and `1`, so each counter reaches one.
Totals from different blocks are merged by value.

**Limits.** When any pair of blocks fails to line up, the partial
count is discarded and the query matches by ID. The fused count of two
tests falls back to ID intersection. The count for each value falls
back to reading the grouping column for each ID that passed the test.

In the database below, Bob's salary has been retracted.
[`d/datoms`](storage.md#datoms) lists the two salaries that remain.
Nora's salary is now at position 1 of `:salary` and her department is
still at position 2 of `:dept`, so the first query takes the fallback.

```clojure
(def unpaid (d/db-with staff [[:db/retract 102 :salary]]))

(vec (d/datoms unpaid :salary)) ;; => [[101 120000] [103 105000]]
(d/q senior-engineers unpaid)   ;; => #{[1]}
```

## Count shortcuts answer a count without listing entities { #count-shortcuts }

A **count shortcut** answers a count without testing a value or
listing an ID. Most of them read a number that the database already
keeps for another purpose. There are five, and each fits one shape of
query. A count is never zero. When nothing matches, each of these
queries returns [the empty set](aggregate-functions.md#empty-input).

### Row counts { #row-counts }

A single-valued attribute has at most one row for each entity, so the
number of rows in its EV table is the number of entities that have the
attribute. The query below reads that number. A many-valued attribute
can have several rows for one entity, so its entities are counted from
the field sets instead.

```clojure
(d/q '[:find (count ?e) :where [?e :salary _]] staff) ;; => #{[3]}
(d/q '[:find (count ?e) :where [?e :salary _]] unpaid) ;; => #{[2]}
```

### Field-set counts { #field-set-counts }

Entities with the same attributes share one
[field set](ea.md#field-sets), and the database keeps the number of
entities in each. The count of entities that have every one of several
attributes is the sum over the field sets that contain them all. No EV
table is read.

For example, the query below counts the employees who have both a
department and a salary. In `unpaid`, Bob has no salary, so there are
two field sets. Maya and Nora share `#{:name :dept :salary}`, whose
count is 2. Bob has `#{:name :dept}`, whose count is 1. Only the first
contains both attributes, and its count is the answer.

```clojure
(d/q '[:find (count ?e) :where [?e :dept _] [?e :salary _]] unpaid)
;; => #{[2]}
```

**Limits.** A field set records which attributes an entity has and
nothing about their values, so a test on a value still needs the
column. The shortcut is also bounded. It is used while the database
has at most 32 field sets, and beyond four only while no tested
attribute has fewer rows than there are field sets. Past that the
query intersects sorted arrays of IDs. The bound changes the route and
never the answer.

### The size of a set in a reverse index { #index-set-sizes }

A lookup in a reverse index
[returns a set](indexes.md#what-a-lookup-returns), and the size of the
set is the count. The shortcut applies when one exact value of an
indexed attribute is the only test.

For example, in `org` Bob reports to Maya and Nora reports to Bob.
`:manager` is a reference, so it has a reverse index, and the count
below is the size of the set stored under `101`.

```clojure
(def org
  (d/db-with staff [[:db/add 102 :manager 101]
                    [:db/add 103 :manager 102]]))

(d/q '[:find (count ?e) :where [?e :manager 101]] org) ;; => #{[1]}
```

### Counts for each value { #counts-for-each-value }

A query made of one pattern with both positions unknown, whose `:find`
is the value with a count of the entity, asks how many entities have
each value. With a reverse index, each count is the size of one set.
Without one, `d/q` counts the codes in each block and merges the block
totals by value. A block without codes contributes one count for each
row. The E column is not read.

```clojure
(d/q '[:find ?dept (count ?e) :where [?e :dept ?dept]] staff)
;; => #{[:engineering 2] [:sales 1]}

(d/q '[:find ?boss (count ?e) :where [?e :manager ?boss]] org)
;; => #{[101 1] [102 1]}
```

The first query counts the three codes of the `:dept` block. The
second reads two set sizes from the reverse index on `:manager`.
Counting rows is the same as counting entities here because each
`[entity value]` pair is stored once, also for a many-valued
attribute. A view of this shape
[keeps one count for each value](maintain-aggregates.md#value-counts).

**Limits.** With membership tests added, the query has to find the
entities that pass first, in a fused count when it can be. A join, a
second grouping variable, a `sum` for each value or another `:with`
variable needs the individual bindings.

### Counts through a single-valued reference { #counts-through-a-reference }

A query can count the entities that refer to a selected group of
entities without visiting them. When membership tests select the
targets and the reference is single-valued, the count is the sum of
the sizes of the targets' sets in the reference's reverse index. Each
referring entity points at one target, so the sets of two targets
cannot overlap and their sizes can be added.

For example, the query below counts the employees whose manager is in
Engineering.

```clojure
(d/q '[:find (count ?e)
       :where
       [?boss :dept :engineering]
       [?e :manager ?boss]]
     org)
;; => #{[2]}
```

The membership test selects the engineers, `[101 102]`. The reverse
index on `:manager` holds `101 → #{102}` and `102 → #{103}`, and the
answer is the sum of the two sizes. The
[count measurements](measurements.md#counts-and-page-reads) time a
query of this shape that adds 16 set sizes.

**Limits.** With a many-valued reference the sets can overlap, so the
query lists the referring entities and counts the distinct ones. It
does the same when a further clause tests the referring entity, when
`:with` names another variable, or when `:find` asks for anything
besides the count.

## An aggregate of one numeric column is folded from the column { #column-aggregates }

A query that aggregates one value and has no grouping variable is
answered by one pass over that value's column. No binding is built.
The pass keeps a row count, an [exact total](aggregate-functions.md#numeric-behaviour),
a minimum and a maximum, and the single result row is made from them
at the end.

The pass is used when all of these hold.

* Every `:find` term is `sum`, `avg`, `min` or `max` of the value, or
  a `count`.
* The value is bound by one pattern on an `:int`, `:long` or `:double`
  attribute, and no other clause uses it. That pattern is the last
  clause, and any clause before it is a membership test on the same
  entity.
* The [counting basis](aggregates.md#basis) holds both the entity and
  the value, as it does with `:with ?e`. Each stored
  `[entity value]` pair is then one row of the basis. `min` and `max`
  are folded without the entity in the basis as well, because a
  repeated value does not change them.

With no membership test, the pass reads the whole V column. When the
terms are only counts, `min` and `max`, it is one loop over the typed
array of each block, with no call for a value. A `sum` or an `avg`
adds each value to the exact total as it is read. With
membership tests, `d/q` [intersects their IDs](#id-intersection) and
reads the value of each surviving ID.

For example, the first query below totals every salary and finds the
largest. The second averages the salaries of the engineers.

```clojure
(d/q '[:find (sum ?pay) (max ?pay) :with ?e :where [?e :salary ?pay]]
     staff)
;; => #{[320000 120000]}

(d/q '[:find (avg ?pay)
       :with ?e
       :where [?e :dept :engineering] [?e :salary ?pay]]
     staff)
;; => #{[107500]}
```

**Limits.** A query with a grouping variable runs step by step, and so
does `count-distinct`. A `sum`, an `avg` or a `count` whose basis
lacks the entity is over the distinct values and runs step by step. So
does an aggregate of a `:ref` or a non-numeric attribute, and one of a
many-valued attribute that follows a membership test.

## A window is selected, or cut from a sort { #windows }

A query with [`:order-by`, `:limit` or `:offset`](query-order.md#order-and-limit)
runs its clauses as any query does and arrives at the same set of
rows. The order is applied to that set, in one of two ways.

* **Selection.** When the window ends early in the order, the query
  never sorts the rows that come after it. It keeps the rows up to the
  end of the window found so far, with the last of them at hand, and
  compares each further row with that one row. Most rows cost one
  comparison and are dropped. The rows kept are sorted at the end.
* **A sort of every row**, from which the window is cut. This is the
  cheaper way when the window reaches far into the result, and the
  only way when there is no limit.

The end of the window is the offset plus the limit, so an offset
counts against selection: the page that starts at row 10,000 selects
10,020 rows to return 20. Selection is used when the rows found are
more than 32 times the rows up to the end of the window, for values
that sort quickly, and more than 4 times for others.

A sort compares the same rows many times, and reading a value out of
a row is most of the cost of a comparison. When the values that the
first order term compares are all numbers or all strings, the sort
reads them once into an array of their own and compares them there. It
reads two rows again only when those values are equal. This makes the
sort about three times as fast, which is why it wins sooner for such
values.

```clojure
(d/q '[:find ?pay ?name
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 1]
     staff)
;; => [[120000 "Maya"]]
```

A [pull expression](query-pull.md#pull-in-find) is filled in last, for
the rows of the window alone. A
[form of `:find`](query-order.md#ordered-forms) is then made from the
window. The tuple and the scalar form need its first row alone, so
they ask for a window of one row.

A fresh query does this work each time it runs. A
[view with an order](view-windows.md#windows) keeps the rows in order between
transactions, so a transaction costs a search for each row it changes
however deep the window is.

## The direction of a join decides its cost { #joins }

A join between two entities is a step like any other, and its cost
depends on which end of the link is already bound. Going from a
reference to the entity it names is a lookup by entity ID, the
`:entity` access path. Going the other way, from an entity to the
entities that refer to it, is a lookup by value. On a reference that
is `:reverse`, because every `:ref` attribute has a reverse index.

For example, the first query below finds the name of Nora's manager,
and the second finds everyone who reports to an engineer.

```clojure
(def manager-of
  '[:find ?name :where [103 :manager ?boss] [?boss :name ?name]])

(def reports
  '[:find ?e :where [?boss :dept :engineering] [?e :manager ?boss]])

(access-paths org manager-of) ;; => [:entity :entity]
(d/q manager-of org)          ;; => #{["Bob"]}

(access-paths org reports)    ;; => [:literal :reverse]
(d/q reports org)             ;; => #{[102] [103]}
```

`manager-of` reads Nora's `:manager` by ID, which gives `102`, and
then reads the name of `102` by ID. `reports` starts from the two
engineers and looks each of them up in the reverse index on
`:manager`.

A join through a value that has no reverse index, as in the
`colleagues` query, costs each fresh query a pass over the whole
column, as [the section on arrangements](#arrangements) describes. A
[reverse index](indexes.md#when-to-add) on the joined attribute avoids
that, and so does a [view](measurements.md#when-a-view-pays-off).

Run step by step, a query can also produce many intermediate bindings
before it returns a small result, because each step extends every
binding it is given and no step looks ahead. A pattern with no known
position is the worst case. It is a `:scan` step that pairs every
binding with every row of its table. The comparison with DataScript
[times nine joins between people](datascript-benchmarks.md#joins-between-entities).
