# Execution reference: kept plans, access paths, strategies, limits and messages

`d/q` compiles a query into a [plan](execution.md) and keeps it, gives
each pattern step an [access path](execution-paths.md#access-paths),
answers the clauses at the start of `:where` from their columns where
a [strategy](execution-scans.md#strategies) fits, and builds the
result. The lessons of this group teach those one at a time. The exact
rules, every limit with its number and what a query throws while it
runs are here.

The examples use three employees. The schema also declares `:manager`,
a [reference](eav.md#references) to another employee. `staff` holds no
`:manager` facts. In `org`, Bob reports to Maya and Nora reports to
Bob.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; Three employees. None has a manager.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The same three, with Bob reporting to Maya and Nora reporting to Bob.
(def org
  (d/db-with staff [[:db/add 102 :manager 101]
                    [:db/add 103 :manager 102]]))
```

## How a plan is found again, and how long it is kept { #what-is-kept }

[The plan is compiled once and reused](execution.md#plan-reuse)
teaches the two ways in which a call finds a plan. Each has a lifetime
of its own.

| The query is | Its plan is found by | The plan is kept |
| --- | --- | --- |
| A vector that the program holds, in a `def` for example | Being the same object. | For as long as the program holds the vector. |
| A vector that is built anew for each call | Its value. `d/q` hashes the vector to find a query it kept under that hash, and then compares the two, item by item and type by type, so that a list never passes for a vector. | From the second time the query is compiled, and for as long as it is one of the 256 queries that were found by value most recently. |

`d/q` remembers 256 queries for finding by value. A query that is
found becomes the newest of them. When one more is compiled, the
oldest makes room for it, and its plan goes with it: that is the query
that was found longest ago, or one that was compiled once and not
asked again. A query that a program keeps asking therefore stays for
as long as fewer than 256 other queries come between two of its
calls.

A place is taken by the text of a query, whoever holds it. A query in
a `def` takes one when it is compiled, so the first call of an inline
query with the same text is the second compile of that text, and the
calls after it find the plan.

Beside its steps, a plan holds some of what a caller passed. The rules
the query was compiled with are kept, since the steps were made from
them. When no other input is a collection of any kind, a relation and
a tuple included, the inputs of the call that compiled the query are
kept too, and beside them the inputs of the last call, its rules among
them, so that a call with the same inputs again has nothing to bind. A
collection, a relation or a tuple is never kept, so a query holds on
to no rows of its caller.

## The calls that compile a query again { #compile-again }

A call compiles its query when no plan is found for it, and in the
cases below.

| A call compiles the query when | Because |
| --- | --- |
| The schema is another one. | A step takes its access path from the schema, so a plan is kept for one schema. A database with another attribute, or one made by another call of `d/empty-db`, compiles the query again. A query keeps its plan for one schema at a time, so one query that is used with two schemas in turn is compiled at every change from one to the other. |
| A value in the text of the query changes. | A query built with another constant for each call is a new query each time. Each one also takes one of the 256 places until newer queries have pushed it out, and a program that makes many of them leaves fewer places for the queries it asks again. An input avoids both. |
| More queries are found by value than there are places. | A query that is written where it is used loses its plan when 256 other queries have come since its last call. A program with that many queries in use at once keeps them in `def`s, where each keeps its plan whatever the count. |
| The query had to be copied. | A query that holds a lazy sequence, as one whose clause was built with `map` does, is copied before it is read, and the plan belongs to the copy. Nothing is kept for such a query. |
| The text of the query holds a sorted set, and the query is built anew for each call. | A sorted set throws when it is asked for an element that it cannot compare with its own, so `d/q` never compares one with the query it kept, and such a query is never found by value. Held in a `def`, it is found by being the same object, as any query is. Rules that hold a sorted set and arrive as another object for each call have their query compiled for each call, for the same reason. A query or rules that hold a sorted map have no plan to find: the compiler [refuses them](queries.md#argument-values) at every call. |
| The query reads a view made by `d/materialise`. | Such a view belongs to one database and not to a schema. |
| A [pull pattern](query-pull.md#pull-in-find) is an input. | The pattern is read into the plan, which then serves that pattern alone. |
| A collection or relation input is empty. | No match can start, so the query compiles to nothing that is worth keeping. |
| The arguments are more or fewer than the bindings of `:in`. | A plan reads one argument for each binding, so the call goes to the compiler, which refuses it. An input that a kept plan refuses compiles nothing: [each call reads and checks its inputs](execution.md#plan-reuse) as the first call did. |
| The rules are not [the rules of the plan](#rules-kept). | Each call to a rule was replaced by the clauses of that rule. |

For example, `all-names` is one vector that is used with two schemas
in turn, and it is compiled for each of the three calls. The last line
gives a query a collection with no element. Here and in the next
section the examples print results, which are the same however often a
query is compiled. How often it was compiled is stated and cannot be
printed.

```clojure
;; A database with another schema.
(def interns
  (d/db-with (d/empty-db {:name {:type :string}})
             [{:db/id 1 :name "Ivo"}]))

(def all-names '[:find [?name ...] :where [_ :name ?name]])

;; One query vector, used with two schemas in turn.
(mapv #(sort (d/q all-names %)) [staff interns staff])
;; => [("Bob" "Maya" "Nora") ("Ivo") ("Bob" "Maya" "Nora")]

;; A collection input with no element.
(d/q '[:find ?e :in $ [?dept ...] :where [?e :dept ?dept]] staff [])
;; => #{}
```

## A set of rules is part of the plan { #rules-kept }

A set of [rules](query-rules.md#rules) is part of the query, since
each call to a rule was replaced by the clauses of that rule when the
query was compiled. The plan is therefore reused when the next call
passes the same rules: the same object, or rules that equal it in
every item and type. Rules that are another object are compared on
each call, so a program that keeps its rules in a `def` spares that
walk.

Compiling a query with rules costs what compiling the query written
out costs and a little more for each call that is replaced, whatever
the size of the set. The checked definitions of a set of rules are
kept with the rules object, so the set is read once, and each later
compile, of this query or of another that is given the same object,
looks up only the rules it calls. Rules that had to be copied, because
they were given as a lazy sequence or held something that can change,
are read in full on every call, and their query is compiled on every
call.

For example, the second call below passes rules that are another
object and equal the first in every item.

```clojure
(def rules '[[(well-paid ?e) [?e :salary ?pay] [(>= ?pay 100000)]]])
(def well-paid '[:find [?e ...] :in $ % :where (well-paid ?e)])

(sort (d/q well-paid staff rules))           ;; => (101 103)
;; Another object, which equals rules in every item.
(sort (d/q well-paid staff (into [] rules))) ;; => (101 103)
```

## The access path of each kind of step { #access-path-table }

A pattern on an attribute gets its access path from the two positions
that are [known](execution-paths.md#access-paths) when its step runs.

| Known | Further condition | Access | What the step reads | Taught in |
| --- | --- | --- | --- | --- |
| Neither position | | `:scan` | Every row of the EV table | [What is known](execution-paths.md#access-paths) |
| The entity | | `:entity` | The rows of that ID, found by its place in the E column | [What is known](execution-paths.md#access-paths) |
| Both positions | | `:exact` | The rows of that ID, tested for the value | [What is known](execution-paths.md#access-paths) |
| The value | The attribute has a reverse index. | `:reverse` | The entry of the value in the reverse index | [A known value](execution-paths.md#value-lookups) |
| The value | No reverse index. The value is a constant, and no earlier clause has bound a variable. | `:literal` | The V column, in one scan for the value | [A known value](execution-paths.md#value-lookups) |
| The value | No reverse index. The value is an `:in` input, or an earlier clause has bound a variable. | `:arranged` | The entry of the value in an arrangement, or [what a fresh query reads in its place](execution-paths.md#arrangements) | [A known value](execution-paths.md#value-lookups) |

Every other kind of step follows from that table.

| Step | Access |
| --- | --- |
| A predicate or an arithmetic expression | None. It reads no table. |
| An input step | `:given`. Its rows came with the query, and it looks them up by the variables that are already bound. |
| A negated pattern | By the table. |
| `missing?` | `:entity`, as the negated pattern `[?e :a _]` that it compiles to. |
| `get-else` | None. `d/explain` describes it as an `:or` with `:get-else`, and `d/q` reads the attribute's column once for each binding. |
| A pattern inside a branch of an `or` | By the table, from what is known where the `or` stands and what its branch has bound so far. |
| A [view clause](queries.md#view-clauses) on a view made by `d/materialise` | `:scan` when none of its columns is known and `:exact` when all are. With some columns known it is always `:arranged`, because such a view has no entity order and no reverse index. |
| A clause that names a [derived attribute](derive.md#derive) | By the table, because a derived attribute has an EV table. |
| A clause that names a [closure](recursion.md#closure) | By the table. A closure is a reference and so has a reverse index as well: with its first column known the clause is `:entity`, and with its second it is `:reverse`. |

The examples below use the function `access-paths` of
[Access paths and joins](execution-paths.md#access-paths), which
returns the `:access` that `d/explain` reports for each step, or the
`:kind` of a step that has none. `paid` holds a view of the salaries
and `chain` a closure of `:manager`.

```clojure
;; The access path of each step of a query, or the kind of a step that has none.
(defn access-paths [db query & inputs]
  (let [probe (apply d/materialise db :probe query inputs)]
    (mapv #(:access % (:kind %)) (:steps (d/explain probe :probe)))))

(access-paths staff '[:find ?e :in $ [?dept ...] :where [?e :dept ?dept]]
              [:sales :legal])
;; => [:given :arranged]

(access-paths staff '[:find ?name :in $ [?dept ...]
                      :where [?e :manager 101] [?e :dept ?dept] [?e :name ?name]]
              [:sales :legal])
;; => [:reverse :entity :given :entity]

(access-paths staff '[:find ?e :where [?e :dept :engineering] (not [?e :salary 95000])])
;; => [:literal :exact]

;; A view of the salaries.
(def paid (d/materialise staff :paid '[:find ?e ?pay :where [?e :salary ?pay]]))

(access-paths paid '[:find ?e ?pay :where [?e :dept :sales] [(:view :paid) ?e ?pay]])
;; => [:literal :arranged]

;; A closure of :manager, named :above.
(def chain (d/closure org :above :manager))

(access-paths chain '[:find ?boss :where [103 :above ?boss]])
;; => [:entity]

(access-paths chain '[:find ?e :where [?e :above 101]])
;; => [:reverse]
```

The first two show an input step, before its pattern and after a
pattern that reads the value by entity ID. The negated pattern has
both positions known. The view clause has one of two columns known.
The closure is read by its first column and then by its second.

## The strategy for each shape of query { #strategy-by-shape }

A strategy starts from the
[membership tests](execution-scans.md#strategies) at the start of
`:where`. A pattern is not a membership test when it is negated, when
it reads a view made by `d/materialise`, when its entity is a
constant, `_` or an `:in` input, when one variable stands in both
positions, as in `[?e :manager ?e]`, or when its value variable is
needed later by `:find`, by [`:with`](aggregates.md#with) or by another
clause. A pattern takes at most two predicates. A third predicate on
the same variable is another clause that needs the value, so the
pattern is not a membership test.

What happens after the tests are collected depends on the clauses that
remain and on `:find`. `d/q` tries the shapes in the order of the
table and takes the first that fits, so a query of membership tests
that returns IDs or a count is not left to late materialisation.

| Shape of the query | Strategy |
| --- | --- |
| The membership tests are followed by one pattern that reaches the tested entity through a single-valued reference. `:find` only counts the referring entity. | [Set sizes in the reference's reverse index](execution-shortcuts.md#counts-through-a-reference). |
| `:find` holds only `sum`, `avg`, `min`, `max` and `count` of one value. The membership tests, if any, are followed by the one pattern that binds that value from an `:int`, `:long` or `:double` column. [The limits of a column aggregate](execution-counts.md#column-aggregates) name the queries of this shape that run step by step. | A [column aggregate](execution-counts.md#column-aggregates). |
| One pattern binds a value and every other clause is a membership test. `:find` is that value with counts of the entity. | A [count for each value](execution-shortcuts.md#counts-for-each-value), [fused with the test](execution-counts.md#lined-up-blocks) where it can be. |
| Every clause is a membership test. `:find` is the entity variable. | [ID intersection](execution-scans.md#id-intersection). |
| Every clause is a membership test. `:find` holds only `(count ?e)` or `(count-distinct ?e)`, alone or beside `:in` inputs. | A [count shortcut](execution-shortcuts.md#count-shortcuts) or a [fused count](execution-counts.md#fused-counts) where one applies. Otherwise the length of the intersected array of IDs. |
| `:find` has no [aggregate](aggregates.md). Every clause is a pattern on a single-valued stored attribute of one entity variable, a scannable predicate on the value of the pattern before it, or a `get-else` on the same entity. | [Late materialisation](execution-results.md#late-materialisation). |
| Anything else. | ID intersection over the leading membership tests. Each surviving ID starts one binding, and the remaining steps run step by step. With no leading membership test, the whole query runs step by step. |

Two strategies read a column later than the query writes it. Late
materialisation reads the output columns last, and a count for each
value reads the grouping column last. Two queries with the same tests
and a different `:find` can therefore do different work. For example,
the two queries below share three clauses. The first takes ID
intersection and the second takes a fused count, and they agree on the
two employees.

```clojure
(def tests '[[?e :dept :engineering] [?e :salary ?pay] [(>= ?pay 90000)]])

;; The same three clauses with :find ?e, and with :find (count ?e).
(d/q (into '[:find ?e :where] tests) staff)         ;; => #{[101] [102]}
(d/q (into '[:find (count ?e) :where] tests) staff) ;; => #{[2]}
```

## A leading collection or relation input gets a run for each element, or a single pass { #collection-input-runs }

A query that begins with a
[collection or relation input](query-inputs.md#collection-inputs) can
use the strategies of [the table of shapes](#strategy-by-shape) as
well. When the clauses that follow the input start with a membership
test, `d/q` can run those clauses once for each distinct element or
tuple, with its values as constants, and unite the answers. The other
way is a single pass: the elements become bindings, and the first
pattern joins them all at once, as any [step](execution.md#clause-order)
does. The runs give each element a strategy of its own, and the single
pass reads the pattern's column once however many elements there are.
`d/q` chooses by what one run reads and what it builds, and by the
number of distinct elements or tuples.

| What each run does | Distinct elements that get a run each |
| --- | --- |
| Finds its rows by an equality on an attribute declared with `:index? true`, and so reads only the matching rows, from the [reverse index](indexes.md#reverse-index). | Any number. |
| Scans a numeric or a string column and only counts the matches. | Up to 64. |
| Scans a string column and builds rows, other aggregates or IDs. | Up to 32. |
| Scans a numeric column and builds rows or other aggregates. | Up to 16. |
| Scans a numeric column and returns the IDs alone. | Up to 4. |
| Scans a `:keyword` or `:any` column. | Up to 2. |

The column in the table is the first one that the clauses test
without a reverse index, and a `:boolean` column has the limits of a
numeric one. A run that builds rows scans that column and reads the
others only for the rows that match. A run that counts or returns IDs
alone scans every column it tests, so its limit is divided by the
number of those columns, rounded down, and is never less than 1. A
larger collection is answered by the single pass.

A reverse index answers an equality alone. A wildcard, or a comparison
such as `>`, scans the column of an indexed attribute as it would any
other, and that column is one of those that the run scans.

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

For example, both queries below give two departments to a pattern on
`:dept`, a keyword column, so each department gets a run. The second
has an aggregate, and its answers unite because `?dept` is its
grouping term.

```clojure
(d/q '[:find ?e :in $ [?dept ...] :where [?e :dept ?dept]]
     staff [:sales :legal])
;; => #{[103]}

;; An aggregate whose grouping term is the variable of the collection.
(d/q '[:find ?dept (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]
     staff [:sales :engineering])
;; => #{[:sales 1] [:engineering 2]}
```

## Every limit, with its number { #limits }

| What is limited | The number | Past it | Taught in |
| --- | --- | --- | --- |
| The queries that `d/q` remembers for finding by value | 256 | The query that was found longest ago loses its plan, and its next call compiles it. | [How a plan is found again](#what-is-kept) |
| The bindings that reach a step on the `:arranged` path of an attribute, for one read of the column to answer them | As many as the attribute has rows | The step builds an arrangement. A negated pattern builds one for any number of bindings above one. | [An arrangement](execution-paths.md#arrangements) |
| The predicates of one membership test | 2 | The pattern is not a membership test. | [The strategy for each shape](#strategy-by-shape) |
| The elements of a leading collection that get a run each | 1 to 64, by what a run reads and builds and by how many columns it scans | The collection is answered by a single pass. | [A leading collection input](#collection-input-runs) |
| The field sets of a database, for a [field-set count](execution-shortcuts.md#field-set-counts) | 32, and beyond four only while no tested attribute has fewer rows than there are field sets | The query intersects sorted arrays of IDs. | [Field-set counts](execution-shortcuts.md#field-set-counts) |
| The rows up to the end of a window, for it to be [selected](execution-results.md#windows) | Fewer than a 32nd of the rows found, for values that sort quickly, and fewer than a quarter for others | The window is cut from a sort of every row. | [A window](execution-results.md#windows) |
| The rows of a sort, for it to compare them as they are | 32 | The sort reads the values of its first order term once into an array of their own, when they are all numbers or all strings, and compares them there. | [A window](execution-results.md#windows) |
| The clauses of `:where` that follow one another | A few thousand | The JavaScript engine throws a `RangeError`. | Under this table |

The values that sort quickly are numbers and strings: the factor is 32
when the first order term of the first row found compares a number or
a string.

The last limit is the depth of one call. Because a binding passes
through every step before the next one is made, one call reaches from
the first step to the last, and its depth follows the number of
clauses. In Chromium 147 a query of 1,000 expression clauses, each on
the result of the one before, runs. One of a few thousand such clauses
exceeds the call stack of the JavaScript engine, which then throws a
`RangeError`.

The number of bindings is not limited, and the time of a query grows
with it. For example, a query that groups 200,000 people by last name,
counts each group and sums its salaries passes 200,000 bindings
through two steps. In Chromium 147 one call of it took about 0.6 s,
and the same query over 20,000 people took less than 0.1 s.

## What a view and a live query do with the same plan { #views-and-live-queries }

A [materialised view](views.md) compiles its query once, with the
compiler that `d/q` uses, and keeps
[the same steps](differential.md#steps). It parts from a fresh query
in what it does with a step afterwards, and a
[live query](re-frame2.md) parts from both in where its arrangements
live.

* **The access path.** A view uses the access path of a step when it
  is built, and afterwards only for the changed bindings that reach
  that step. Changes to the step's own source go through the
  [index of its left input](maintain-joins.md#what-a-step-retains).
* **An arrangement of a view.** A view has its arrangements built by
  `d/materialise` and stored in the database value. Each transaction
  that changes the source applies the same
  [signed changes](differential.md#signed-changes) to the arrangement.
  Views that look up the same source by the same columns share one,
  and `d/drop-view` removes it when no remaining view uses it. A fresh
  query does not use an arrangement that the database keeps for a
  view.
* **An arrangement of a live query.** Live queries share arrangements
  [between subscriptions](live-cost.md#shared-arrangements), outside
  the database value. The last subscription to close releases them.
* **A count for each value.** A view whose query has the shape of a
  [count for each value](execution-shortcuts.md#counts-for-each-value)
  [keeps one count for each value](maintain-aggregates.md#value-counts).
* **A window.** A fresh query selects or sorts its window each time it
  runs. A [view with an order](view-windows.md#windows) keeps the rows
  in order between transactions, so a transaction costs a search for
  each row it changes however deep the window is.

## What a query throws while it runs { #messages }

A query that the language refuses is refused when it is compiled,
whatever facts the database holds, and the query reference has
[each of those messages](queries.md#messages). Seven of the messages in
its table come later and depend on the facts. Four come while the
steps run, from a value that a binding brings to a clause or to an
aggregate: `Expected numeric operands`, `Expected two strings` and
`Non-finite arithmetic result` from a
[predicate or an expression](queries.md#messages-predicates), and
`Expected a finite aggregate number` from an
[aggregate](queries.md#messages-find). Such a message depends on the
bindings that reach the clause, and so on the facts and on the clauses
before it. Three come after the last step, from a
[pulled column](queries.md#messages-pull):
`A pulled variable must be bound to entity IDs`, when any row that the
query found holds another value there,
`A pulled map nests too deep for a row`, and
`A set of pulled maps nests too deep to compare`. The one error that is not a
message of EvaCol is the `RangeError` of [the deepest query](#limits).

For example, the predicate below compares a name with a number. No
employee is in the legal department, so no binding reaches the
predicate of the first query. Nora reaches the predicate of the
second.

```clojure
;; The predicate compares a name with a number.
(d/q '[:find ?e :where [?e :dept :legal] [?e :name ?n] [(> ?n 5)]] staff)
;; => #{}

(try
  (d/q '[:find ?e :where [?e :dept :sales] [?e :name ?n] [(> ?n 5)]] staff)
  (catch :default error (ex-message error)))
;; => "Expected numeric operands"
```
