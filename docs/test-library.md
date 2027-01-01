# The tests by subject: what is run and what it is compared with

Each entry of this catalogue names a subject and says what its tests
run and what the result is compared with, with a link to each test
file. Every file under `test/evacol/` is on the page: those that no
entry describes are in [a list of their own](#other-test-files).
[How EvaCol is tested](testing.md) gives the command of each suite,
what a pass establishes and what it leaves open.

## The library tests, subject by subject { #library-tests }

The files of these entries are under `test/evacol/`. `npm test` and
`npm run test:release`
[run them in Node](testing.md#storage-and-simd-tests).

* **Storage.** The
  [storage tests](https://github.com/day8/evacol/blob/main/test/evacol/storage_test.cljs)
  check typed round trips, dictionary widths, runs of consecutive
  entity IDs, numeric comparisons, block sharing across branches and
  retained parents. A deterministic test compares transactions with a
  plain set of pairs, both with and without a
  [reverse index](indexes.md#reverse-index). Another reads a column
  for a batch of IDs, as [a pull does](pull-reference.md#reading), and
  compares what it gathers with the rows the table was loaded from:
  for IDs in one block, in neighbouring blocks and many blocks apart,
  before the first block and past the last, IDs that no row has, an ID
  given several times and IDs out of order, in tables of no block, of
  one and of more than a thousand. The
  [removal tests](https://github.com/day8/evacol/blob/main/test/evacol/trim_test.cljs)
  take rows out of blocks of numbers, keywords and strings, of one
  value and of many, and pin
  [which arrays the shorter block shares](block-reuse.md#removals): the
  dictionary while every entry is in use, and for strings while one
  repeats. Generated removals at three block sizes are compared with
  a plain set of facts. The
  [block tests](https://github.com/day8/evacol/blob/main/test/evacol/blocks_test.cljs)
  run generated transactions over every stored type at three block
  sizes, and at two of them with the SIMD kernels on as well. After
  each transaction they
  ask every reader of storage, and the queries that one column
  answers, and compare each answer with one worked out from a plain
  map of the facts. Among those queries are a count, a least and a
  greatest of a column that holds both `0` and `-0`, and a value
  compared twice, as a range is. Every earlier database is asked
  again at the end. The same tests pin when two tables are equal, that
  a table hashed before an edit has a hash of its own after it, that
  a count for each value comes in the same order beside two
  comparisons as beside one, and that no typed array can be reached
  from a database value or from the rows it hands out.
* **Writes to many-valued attributes.** The
  [many-valued tests](https://github.com/day8/evacol/blob/main/test/evacol/many_valued_test.cljs)
  run a seeded stream of transactions beside a plain model, a map
  from each entity to its values. The stream writes eleven many-valued
  attributes of every type, with and without a
  [reverse index](indexes.md#reverse-index), in every form: `:db/add`,
  `:db/retract`, a map with one value or with a collection, a
  retracted attribute, a retracted entity, lookup refs, temporary IDs
  and upserts. It adds a value that is present, retracts one that is
  absent, and writes one value twice in a transaction. Two entities
  hold more values than a block, in blocks of 16, 512 and 4,096 rows.
  After each transaction the report, `d/datoms`, `d/pull`, two views,
  two derived attributes and two live queries must agree with the
  model, each table must count the bytes that its arrays hold, and
  databases kept along the way must still show what they showed. The
  values of an entity [have no order](transactions.md#assertion) that
  a caller may rely on. The engine stores them in one all the same,
  and the model predicts it from the order in which the report lists
  the new values. That order it predicts too, for up to eight changes
  of an attribute that are not references given as temporary IDs, so
  a write that moved a value would fail. Some values share a hash,
  and the stream writes them together, so that the order among them
  is predicted too. A second test reads no clock. It counts the values
  that a transaction puts into a set and the rows that it packs again.
  For a transaction that adds one value or three to an entity with
  20,000 values, or retracts one, that count must stay under 64, where
  making the set or packing the block counts 20,000 or more. The test
  names the writes that do: one to a block of keywords or of values of
  type `:any`, and a transaction that both adds a value and retracts
  another. The search of the entity's rows is not in this count. Two
  more tests count it. A transaction of 320 writes to one entity
  [searches its values](block-reuse.md#many-values) eight times where the
  entity has a block of numbers or of distinct strings to itself, and
  once where the values lie behind a dictionary or the entity shares
  its block, and then reads them into a set. So does a transaction
  made only of retractions of values that the entity lacks. A
  transaction that adds 300 values to an indexed attribute searches
  not at all, though another entity has every one of them. An entity
  with eight values is read as a set and searched not at all, and one
  with nine is searched once. A transaction that gives an entity a
  value and takes another away must report the one that went first. A
  value that two entities of one block share must be found among the
  rows of the entity that is written. A table of one entity with many
  values that was hashed and then written to must have a hash of its
  own, whichever way the write took through storage.
* **SIMD.** The
  [SIMD tests](https://github.com/day8/evacol/blob/main/test/evacol/simd_test.cljs)
  compare the scalar path and the WebAssembly path with elementwise
  predicates, over subarrays, signed limits, tails, chunk boundaries and
  retained results. A scan must use the module's loops only while it is
  loaded. Under Node the WebAssembly module is required to load, so a
  fallback to the scalar path cannot silently replace the SIMD checks.
* **Generated histories.** The
  [property tests](https://github.com/day8/evacol/blob/main/test/evacol/properties_test.cljs)
  maintain an independent model of ordinary entity maps. Each branch
  checks the facts, the results, the signed changes, the retained
  parent database and the reuse of an unchanged result's identity.
* **Inputs and disjunction.** The
  [input tests](https://github.com/day8/evacol/blob/main/test/evacol/inputs_test.cljs)
  and the
  [disjunction tests](https://github.com/day8/evacol/blob/main/test/evacol/or_test.cljs)
  run every binding shape and every kind of branch as a fresh query
  and as a view, and pin the message of each form that is refused.
  Every kind of ClojureScript collection and sequence is passed as an
  argument and must come back from a snapshot as a vector. A symbol
  that begins with `?` inside a stored vector must stay a constant
  inside an `or-join`, and a chain of `or-join` clauses whose local
  variables have many values each must answer as its view does. Two
  variables of one name in two namespaces must stay two variables
  among those that an `or-join` or a rule keeps to itself, fresh and
  as a view, and a variable with `@` in its name must be refused by
  name in a query, in `:in` and in a rule. An
  `or-join` that lists nothing is checked against queries that hold
  no `or-join`: beside other clauses, nested in a branch and inside
  another of its kind, fresh and as a view through 150 transactions.
  Each view is followed through a list of transactions: after every
  one it must equal its query run fresh, and the change it reported
  must be exactly the difference from its result before. Two
  generated histories add an answer that uses neither feature. A
  query with a collection input must equal the union of the same
  query run with each element as a scalar input, and a query with an
  `or` must equal the union of the queries that take one branch from
  each `or`. The first of these is also checked for collections of 1
  to 130 elements over a numeric, a string, a keyword and an indexed
  column, so that each size on either side of every
  [limit of the per-element strategy](execution-reference.md#collection-input-runs) is
  covered.
* **Rules.** The
  [rule tests](https://github.com/day8/evacol/blob/main/test/evacol/rules_test.cljs)
  write 58 queries twice, once with calls to
  [rules](query-rules.md#rules) and once with the clauses written out,
  and the two must return the same rows. Each pair is registered as
  two views and followed through 150 transactions. After every one
  the view with rules must equal its query run fresh and the view
  written out, and the two views must report the same change. The
  history ends in a snapshot and a restore, which must keep the rules
  of each view. A query that calls rules of one definition must
  compile to the steps of its clauses, a query that calls a rule of
  several must compile to the steps of the `or-join` written out, and
  a variable that belongs to a rule must not multiply a count or a
  sum. Other tests pin the
  message of each form that is refused, a recursive rule and the path
  it takes among them, and the rule that an error names. A chain of
  rules is called at the greatest depth allowed and one deeper, and a
  tower of rules of two definitions at the most calls allowed and
  past it. Further tests check that the steps kept for a query are
  used again only with the rules they were compiled with, that a set
  of rules is read once, and that rules built with `cons` over an
  array are read on every call.
* **Optional values and pulled columns.** The
  [optional-value tests](https://github.com/day8/evacol/blob/main/test/evacol/optional_test.cljs)
  run [`get-else`](query-absence.md#get-else) and
  [`missing?`](query-absence.md#missing) with every kind of default, entity
  and output, inside the branches of an `or`, under collection inputs
  and through a derived attribute, and pin the message of each form
  that is refused. The
  [pulled-column tests](https://github.com/day8/evacol/blob/main/test/evacol/pulled_test.cljs)
  compare each row of a query that holds a
  [pull expression](query-pull.md#pull-in-find) with `d/pull` of the same
  entity, for flat, nested, reverse and recursive patterns. In both
  files each view is followed through a list of transactions, as the
  views of inputs and disjunction are. Generated histories of 30
  transactions from 40 seeds add entities by temporary ID and by
  upsert, retract entities, and change facts one and two references
  away from the pulled entity. After the last transaction, what each
  view with a pulled column keeps must equal what the same view keeps
  when it is registered on the final database, so a map or an index
  entry that should have been forgotten fails the test. A view that
  pulled every map again in every transaction would pass all of that,
  so one test reads the number of entities pulled from the
  transaction report: one for an entity's own attribute, one for each
  map that shows a shared entity, none for a row that leaves, and none
  for an unrelated attribute under a pattern with a reverse reference.
  A fresh query in the scalar or the tuple form shows one row, and is
  checked to refuse a value that is no entity ID in a row it does not
  show, with the message that the same query gives as a view and with
  a limit. `d/derive` and `d/closure` are checked to refuse a name
  that a pattern reads as a reverse reference, with a view that pulls
  it and with none, so that a view, a fresh query and a restored
  snapshot read one thing; a name with an underscore that reads
  nothing backwards stays an attribute of its own.
  A stored `false` is checked as a value on each path that reads a
  `get-else`, and a chain of 20,000 references is checked to be
  refused by name in a row. The
  [pull tests](https://github.com/day8/evacol/blob/main/test/evacol/pull_test.cljs)
  follow a chain of 20,000 entities to its end by a loop, with `d/pull`
  and with `d/pull-many`: along a single-valued reference, a
  many-valued one and a reference read backwards, and below an entity
  with eight, nine and twelve targets, since a set of more than eight
  maps hashes them. A fresh query is checked to return the same map
  in the scalar, the collection and the tuple form and in rows with an
  order or a limit, and to refuse it by name in a set of rows, as a
  view does in every form. Two maps of nine keys in one set, each
  above such a chain of its own, are checked to be refused by name.
  A pattern of attributes is read from the columns and `*` through the
  [entity directory](ea.md#how-pull-uses-the-entry), so one test sets
  `d/pull` and `d/pull-many` of seven such patterns beside maps made
  from `*` alone, for one ID and for many, in order, reversed,
  scattered, far apart, repeated and with no facts.
  A sequence inside a pattern, at the top, in a nested pattern, as
  the key of a map and as its value, must be refused by `d/pull` and
  `d/pull-many` in the words of any other entry that is no attribute,
  on a schema of six attributes and of fourteen, with none of the
  sequence read. The same sequence in a pull expression of a fresh
  query, of a view and of an input must be refused as well.
  Other tests
  check that an unchanged row is the same object after another row
  changed, and that a pattern with `*` follows a derived attribute
  that is registered or dropped later.
* **The forms of a result.** The
  [form tests](https://github.com/day8/evacol/blob/main/test/evacol/shape_test.cljs)
  register 21 queries in the
  [collection, tuple and scalar forms](query-forms.md#find-forms) and as
  maps, each beside the same query in plain rows. Through 40 random
  transactions from each of 24 seeds, the value a view shows must be
  made of that view's rows, and so must a fresh query. A view whose
  rows did not change must show the identical value, and a tuple or
  a scalar view must go on showing its row while that row is in the
  result. The histories pass through a snapshot and a restore. Other
  tests pin the message of each form that is refused, and check that a
  fresh collection of maps returns a chain of 20,000 references that
  a row would refuse.
* **Transitive closure.** The
  [closure tests](https://github.com/day8/evacol/blob/main/test/evacol/closure_test.cljs)
  compare with fresh breadth-first searches. They include a cycle that
  loses its only link from outside and pairs that are reachable by
  more than one path.
* **Order and windows.** The
  [stage tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_test.cljs)
  take the stage that keeps rows in order on its own, with no
  database. They check that one order holds over values of every
  type, with `=` values level and no others, and they compare a fresh
  window with a plain sort at sizes on either side of the point where
  [selection gives way to a sort](execution-results.md#windows). Then they
  apply generated changes of rows, a few rows at a time and hundreds
  at a time, to windows at the start of the order, far into it, past
  its end and with no limit. After each change the window must equal
  a plain sort of all the rows cut to the window, the rows reported
  must be the difference of the two windows, an unchanged window must
  be the same vector and a row that stays the same object. One test
  makes many states from one state and checks that the first is as it
  was. The
  [view tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_views_test.cljs)
  run fifteen queries with [`:order-by`, `:limit` or
  `:offset`](query-order.md#order-and-limit) as views, registered before
  the data, after it and midway, through 600 generated transactions.
  The queries order by variables and by aggregates, and include pulled
  columns, an `or`, a collection input, a `get-else`, and a limit and
  an offset given as inputs. After each transaction every view must
  equal its query run fresh and a sort of the unordered query written
  in the test. Other tests check that a view of pulled maps keeps maps
  for the entities of its window alone, pin the message of each form
  that is refused, restore a snapshot, and follow three live queries.
  One more sorts DataScript's unordered rows in the test and requires
  the same vector. The
  [form tests](https://github.com/day8/evacol/blob/main/test/evacol/ordered_forms_test.cljs)
  run seventeen queries that join an order to a
  [form of `:find`](query-order.md#ordered-forms): maps under `:keys`,
  `:strs` and `:syms`, collections, tuples and scalars, with pulled
  maps, an offset, a rule and a limit given as an input. As views,
  through 400 generated transactions, each must equal its query run
  fresh and the plain rows sorted and cut in the test. As live
  queries they follow 60 transactions each and must be built once. In
  both, a map that stays in a window must be the same object.
* **Aggregates.** The
  [aggregation tests](https://github.com/day8/evacol/blob/main/test/evacol/project_test.cljs)
  compare incremental and full group results across every transition
  of a small set. The least and the greatest of a numeric column are
  read without a look for a number that is not finite, so the same
  tests pin that no write stores one. `##NaN`, `##Inf` and `##-Inf`
  must be refused under `:int`, `:long` and `:double` by a transaction
  on a database that holds facts, under a many-valued attribute and by
  `d/restore` of a snapshot that holds one. A derived attribute whose
  query divides by zero must be refused when it is derived and by a
  later transaction.
* **Every kind of view on one database.** The
  [differential test](https://github.com/day8/evacol/blob/main/test/evacol/differential_test.cljs)
  registers 71 views on one database: filters, joins through
  arrangements and reverse indexes, negation, `or`, `get-else`,
  collection inputs, rules, aggregates, value counts, views that read
  views, pulled columns, the forms of `:find`, and orders with and
  without a window. It applies 130 generated transactions from each
  of three seeds, each seed at a block size of its own. A transaction
  adds, replaces
  and retracts facts and retracts entities. One step in five applies
  two transactions to the same value, so the history branches, and
  some steps go back to an older value. After every transaction
  each view must equal its query run fresh, the change it reported
  must be the difference from its result before, and a view whose
  result did not change must show the same object. Live queries of
  the same queries read some values and skip others, close and open
  again, and must agree with the fresh query whenever they read.
  Values saved along the way must be unchanged at the end, and a
  snapshot must restore the same facts and the same views. The
  [step tests](https://github.com/day8/evacol/blob/main/test/evacol/flow_test.cljs)
  pin [`:stage-deltas`](differential.md#stage-deltas) in each case
  where one step can produce the same binding twice: a wildcard
  while only one input of its step changes, a variable that is
  dropped, both inputs of a join changing in one transaction, and
  two branches of an `or`. Two more pin the count of the last step:
  where it passes on exactly what `:find` shows, so that the
  projection adds the equal rows, and where `:with` keeps a variable
  that `:find` does not show, so that the step adds for itself. The
  fresh query would not show a mistake in any of these, because the
  result is the same whether or not equal bindings were added
  together before the next step. A last test derives one row in more
  ways than a number counts exactly, with five patterns over a value
  that 1,553 entities share, and pins
  [`Weight overflow`](view-reference.md#messages) from `d/materialise`
  and from a transaction under the view.
* **Live queries through a stream of events.** The
  [stream test](https://github.com/day8/evacol/blob/main/test/evacol/live_stream_test.cljs)
  keeps fourteen reactions over ten queries through 700 generated
  events from each of two seeds. An event is a transaction, a return
  to an older database, a transaction on an older one, a restored
  snapshot, a reaction closed or opened, other arguments for a
  reaction, a read with no database, or a call outside any reaction.
  Some reactions read every database and some one in several, and one
  falls further behind than
  [a reader can catch up](live-cost.md#catch-up-limits). Two are
  composite handlers. Every read must equal its queries run fresh,
  and a result equal to the one before must be the same object. The
  test also keeps a record of the stream: for each read the result,
  whether it was the same object and what `live/status` reported, and
  for each event which recent databases had readers and which had a
  shared arrangement. The record is fixed, so a change to a count or
  to the moment a reader lets go shows even where every result is
  still right. Two numbers fix it. One covers what the live query
  decides. The other covers `:last-work` and the size of each
  arrangement, which the view's steps decide, so a failure says whose
  part moved.
* **Fresh queries and views.** A fresh query and a
  [materialised view](views.md) are evaluated by different code. The
  tests require both to return the same rows for the same query, which
  checks each against the other. The two share the query compiler,
  the row matcher, the [access-path](execution-paths.md#access-paths) lookup
  and the storage layer, so this comparison does not test those.
* **Growth of a fresh query.** The
  [growth tests](https://github.com/day8/evacol/blob/main/test/evacol/growth_test.cljs)
  run eighteen queries that send the many rows of one step into a step
  of another kind, over columns in blocks of 512 rows and again in
  blocks of 4,096, where a column with one value for each entity is a
  single block. The many rows come from a first clause, from
  a cardinality-many attribute, or from a later clause that reads a
  reverse index. While a query runs they count how often the
  first item is taken off an array of more than 1,024 items, which is
  how a step that held its rows back would hand them on, and the count
  must be zero. The same count is taken while the rows of `d/datoms`
  are walked as a sequence, over a column in one block and over one
  entity with 30,000 values. A second test counts the rows that five
  negations compare with their bindings. One row that fits settles a
  binding, so a negation must not read the rows after it. Neither test
  reads a clock.
* **What a plan keeps.** The
  [retention tests](https://github.com/day8/evacol/blob/main/test/evacol/retention_test.cljs)
  hold what an application holds: a query vector, a later database
  with a view in it, a subscription to a live query. For seventeen
  queries they drop the database that the plan was compiled against,
  force a collection and ask a weak reference whether that database is
  gone. A live query must still hold the database it last read. A
  second test takes five live queries through a thousand transactions,
  one of them closed on the way and one reading every fifth database,
  and requires that only the last database is still reachable. Both
  tests take their collector from Node while they run and fail where
  there is none.
* **A plan that is used again.** The
  [plan reuse tests](https://github.com/day8/evacol/blob/main/test/evacol/plan_reuse_test.cljs)
  call each of 47 queries 24 times, with inputs that change their
  value and their kind between calls. A fixed seed draws them from
  entity IDs, strings, keywords, numbers, booleans, `nil`,
  collections, values that the data does not hold and values that are
  refused, and three databases of two schemas take the calls in turn.
  Each call is made through one query object and through a new equal
  vector. Both must give what the same call gives when the query is
  compiled for it: the same result of the same type, or the same
  refusal in the same words. The queries cover every form of `:find`,
  aggregates, `not`, `or`, `or-join`, `get-else`, `missing?`,
  expressions, rules, pulls, an order with a limit and an offset, and
  collection, relation and tuple inputs. Further tests count how often
  a query is compiled when its inputs change, run six queries that
  hold a list where a vector belongs after and before the query they
  equal, compile more queries than are remembered by value and count
  which are still found, and check that a query built once leaves no
  plan and that a refused query takes the place of none. One more
  gives a kept plan a scalar that is not immutable, a limit and an
  offset that are no whole numbers, and requires each to be refused
  as a first call refuses it, in the same words and with the same
  data, while the compiler is
  [not entered](execution-reference.md#compile-again). The retention
  tests drop a literal query, a query found by its value, a query
  called with a hundred arguments and queries given collections of
  5,000 items. The database, the result and the
  collections must all be gone, and the query of a kept plan must go
  when more queries than are kept have followed it.

## The comparisons with DataScript, history by history { #datascript-comparisons }

[The DataScript cross-checks](testing.md#datascript-cross-checks) are
two suites, and each applies the same edits to DataScript 1.8.1 and to
EvaCol.

### The reference test, in Node { #datascript-reference-test }

The
[reference test](https://github.com/day8/evacol/blob/main/test/evacol/datascript_test.cljs)
is part of `npm test`. It uses DataScript 1.8.1 from npm, translating
keyword attributes to the JavaScript API's strings. For each of 65
database states it compares six results from DataScript with both a
fresh query and a materialised view. The cases cover grouping, a
numeric predicate, reference traversal, a self-join, negation and
`:with`. That is 390 comparisons across six query shapes. A second
history of 97 database states compares 24 more queries in the same
three ways. They take collection, tuple and relation
[inputs](query-inputs.md#inputs) or use [`or`](query-or.md#or) and
[`or-join`](query-or.md#or-join), several with aggregates, and a
further check pins the
[forms that only one library accepts](datascript.md#inputs-and-or).
A third history of 97 database states compares 20 queries that use
`get-else`, `missing?` or a pull expression in `:find`, alone and
beside aggregates, `:with`, `or` and collection inputs. DataScript's
pattern names `:db/id` at every level and its vectors are read as
sets. A further check pins the
[cases where the two part](datascript.md#optional-values).
A fourth history of 98 database states compares 17 queries in the
[collection, tuple and scalar forms](query-forms.md#find-forms) and with
`:keys`, `:strs` and `:syms`, over aggregates, pull expressions,
`or`, collection inputs and `get-else`. A collection is compared as
a count of each value, and each tuple and scalar query matches one
row at most, so both libraries have one answer to give. A further
check pins the
[cases where the two part](datascript.md#find-forms).
A fifth history of 97 database states compares 25 queries that call
[rules](query-rules.md#rules), with the same rules given to DataScript:
rules of one definition and of several, rules that call rules,
constants and `_` as arguments, and calls inside `or`, `or-join`
and `not`, beside aggregates and inputs. A further check pins the
[cases where the two part](datascript.md#rules).
Separate
checks record the [differences](datascript.md#shared-names) for
selected pulls, references, missing IDs and undeclared attributes,
and the [differences in a nested pull](datascript.md#nested-pull).
Seven transactions that create entities, from maps with no ID and from
[temporary IDs](new-entities.md#temporary-ids), are applied to both
libraries. After each one the IDs reported and every stored fact must
agree. A last check pins the
[cases where the two part](datascript.md#temporary-ids): a new entity
with no facts, an explicit ID that meets an allocated one, a reference
above every entity ID and a string as a temporary ID.

[Lookup refs](lookup-refs.md#lookup-refs) and
[upserts](lookup-refs.md#upsert) are compared on 12,000 random
transactions, 6,000 from each of two seeds.
Each is a handful of edits over three people that mixes entity maps,
temporary IDs, lookup refs, upsert values and retractions. The two
libraries must leave the same facts and report the same temporary IDs,
or both refuse the transaction. New entities may be numbered in a
different order, and a transaction in which a defect of DataScript
1.8.1 gives two temporary IDs one entity is counted apart. A
transaction that only one library refuses must be
one of the [documented differences](datascript.md#lookup-refs), and a
further check pins each of those differences with a transaction of
its own. A second check runs 20,000 random transactions in EvaCol
alone, 10,000 from each of two seeds: the transaction with each
temporary ID replaced by the ID it came to stand for must leave the
same facts and the same allocation mark. The additions of 4,000 more
random transactions are
loaded into an empty database twice, by the
[loader](saving.md#load-an-initial-batch) and by the ordered path, and
the two results must agree.

### The browser suite, in Chromium { #datascript-browser-suite }

`npm run test:datascript` checks the native ClojureScript APIs in
Chromium. The
[browser suite](https://github.com/day8/evacol/blob/main/bench/datascript/src/comparison/verify.cljs)
compares both libraries with explicit answers for 12 small cases. It
also exercises a regression adapted from DataScript issue 373, which
checks EvaCol's original 4,096 indexed values after changes on two
independent branches. Twelve [nested pull](pull-references.md#nested) patterns
run in both libraries on 40 people: references followed forwards and
backwards, several levels deep, and recursion along references that
have no cycle. DataScript's vectors are compared as sets, and its
pattern names `:db/id` at every level, since EvaCol always returns
it. Six transactions that create entities also run in both libraries,
the first of them 40 people who refer to each other by temporary IDs.
The IDs reported and all stored facts must agree after each, and
EvaCol's loader of an empty database must allocate as its ordered
transaction does. Five transactions of lookup refs and upserts run in
both libraries on 40 people who each have a unique email address. The
temporary IDs and the stored facts must agree after each, and so must
pulls by lookup ref and the transactions that both libraries refuse.
Twenty-one queries with `get-else`, `missing?` or a pull expression
run on the same 40 people through 60 transactions. After each one
DataScript's answer, a fresh EvaCol query and a materialised view
must agree. One of the queries takes its pull pattern as an input,
which DataScript's JavaScript API cannot be given.

A separate history in the browser suite runs 20 queries on an initial
database and 48 transactions, branching from an earlier database every
fifth transaction. Five of the queries take a collection or a relation
input or use `or` and `or-join`, and three call rules. Each transaction gets three answers. DataScript
runs the query, EvaCol runs it on a database with no views, and
EvaCol reads it from a materialised view. The suite checks the exact
added and removed rows against the difference between the two
DataScript answers, then rereads the parent and ultimately every saved
database. The same command checks the
[benchmark workloads](datascript-benchmarks.md#run-the-comparison)
without collecting timings.

## The examples of the integration project { #integration-examples }

[The re-frame2 integration check](testing.md#re-frame2-integration)
runs the examples of the project in `integration/`.

The integration project has its own database of two employees. The
[pay example](https://github.com/day8/evacol/blob/main/integration/src/example/smoke.cljs)
moves Maya over the threshold, raises her salary again without
changing membership, repeats a no-op, undoes an edit and branches. A
subscription in the scalar form follows the same edits as a bare
count.
Invalid pay in the second row of a batch leaves both the current
database and the one kept for undo intact. A further 24 edits check
the count and the membership together. A subscription with
[an order and a limit](live-lists.md#sorted-pages) shows two pages of
maps, which must follow a raise and stay identical when no edit
reaches them. The example ends with
[a list sorted in a subscription](live-lists.md#ordering): a
subscription sorts the rows of a live query and takes a page, a second
live query pulls the maps of that page, and a raise off the page must
leave those maps identical.

The
[lifecycle checks](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
verify sharing, disposal, one-shot reads, watches, argument and frame
isolation, skipped edits, dependent subscriptions and frame
destruction. They also check that a subsequent transaction finds no
live reader after release.

## The other test files under `test/evacol/` { #other-test-files }

`npm test` and `npm run test:release` run these files as well. Each is
listed with what its tests cover.

* [allocation_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/allocation_test.cljs):
  new entities, from a map with no `:db/id` and from a negative
  temporary ID, and the allocation mark that says which ID comes next:
  after a failed transaction, over derived facts and the entities that
  a derived reference names, in a snapshot and in a load into an empty
  database.
* [consumers_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/consumers_test.cljs):
  projections of several attributes of the entities that match, with
  many-valued attributes and rows of nine entries or more, each set
  beside a map that `assoc` built from a pull of `*`, hits of a
  reverse index, and counts of entities, among them a count through a
  reference.
* [core_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/core_test.cljs):
  `evacol.core` on a small database: the order and atomicity of a
  transaction, query safety, a pull of named attributes for a missing
  entity, a negation and a scalar input in a view, one query object
  reused across schemas, derived attributes, views and inputs, a
  closure with the views that depend on it, and the arrangements that
  views share.
* [edge_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/edge_test.cljs):
  queries that cross the boundary between membership scans and
  ordinary bindings, each checked against an answer worked out from
  sets of facts: fresh joins on single keys, `false`, missing values
  and many values, and the transitions between a membership test and a
  join.
* [flow_perf_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/flow_perf_test.cljs):
  what the steps of a view keep: an edit that a predicate cancels
  leaves the whole plan unchanged, and a step whose output is empty
  still retains its new left input.
* [histogram_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/histogram_test.cljs):
  counts of entities in each group: an entity that belongs to many
  groups, membership that is not a count of facts, filtered counts
  over values that entities share, with the SIMD kernels off and on
  and with and without a reverse index, and a change published only
  for an actual transition.
* [live_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/live_test.cljs):
  the contract of the adapter for live queries, without real frames:
  an index shared by relation and key until its last release, counts
  of readers, a catch-up that is bounded, the edit budget of skipped
  updates, the warning for a query that no adapter manages, and live
  queries with an `or`, rules, a pulled column, a recursive pull and
  each form of `:find` that follow edits and let go, and one whose
  `or-join` holds two variables of one name in two namespaces.
* [load_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/load_test.cljs):
  the load of a first batch beside the ordered editor: the two must
  build the same database and fail with the same errors, also where
  views and derived attributes exist. The reverse indexes that one
  batch builds must equal those that single transactions build, and
  the indexes are checked again after a random history.
* [lookup_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/lookup_test.cljs):
  naming an entity by a value: a lookup ref on a unique attribute, in
  an edit, in `d/entid` and in `d/pull`, and a map or a temporary ID
  that an upsert attribute resolves to an entity, with the clashes
  that are refused, the allocation mark, views, a restore and a load
  into an empty database.
* [membership_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/membership_test.cljs):
  membership tests and the joins that follow them: scans with
  unsigned IDs and `false`, every comparison operator over every
  numeric type against a plain filter of `d/datoms`, counts read from
  codes, and each reader of a reverse index while a value gains and
  loses entities.
* [ordered_windows_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/ordered_windows_test.cljs):
  what a window owes beside its value: it refuses what the same query
  with no order refuses, a reader keeps the rows and the maps that
  stay, a change costs the rows that moved, and the rows are kept in
  chunks that split and join while an earlier database keeps its own.
* [pages_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/pages_test.cljs):
  the pages of the [entity directory](ea.md): a page that is promoted,
  one that goes from sparse to dense and back, snapshots that stay
  independent across page boundaries, and one directory change
  published for each entity.
* [snapshot_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/snapshot_test.cljs):
  a snapshot that is printed, read back and restored, an edit compared
  with its parent without walking a maintained index, a view dropped
  from one database alone, and an arrangement that lives as long as a
  view reads it. The other tests are about the facts of a snapshot,
  with a single-valued and a many-valued attribute of each type. The
  same facts are built by the loader, by the ordered editor, an entity
  at a time, with additions and retractions on the way, and through a
  restore. Each single-valued attribute must be stored in entity ID
  order by every route. Each vector of a snapshot must be the table as
  it is stored, and the snapshots must be equal once each vector is
  made a set, while the snapshots themselves must differ, because the
  routes do not store the values of one entity in one order. A
  snapshot must survive text with values of every type, restore the
  facts, the views, the derived attributes, the closures and the
  allocation mark, and be read with its vectors in any order.
  `d/restore` must refuse, by its own message, a set where a vector
  belongs, a pair that is not a vector of two, two pairs for one
  entity of a single-valued attribute, an entity or a reference that
  is no ID, a value of another type and a snapshot without `:max-id`.
* [sorted_map_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/sorted_map_test.cljs):
  a sorted map refused by name under `:any`: as the value itself and
  inside a map, a map of ten entries, a sorted map, a vector, a list
  or a set, by each form of edit and each form of upsert value, on an
  empty database and on one that holds the plain value of the same
  shape, in a retraction, a lookup ref, a restore and the check of a
  derived fact, with the database unchanged each time and the sorted
  map that was met in the data of the error. The sorted map is named
  when it is the first thing in the value that is refused, and a
  value with `NaN` or another refused thing before it keeps the
  message of every refused value, in each order and whatever was
  refused just before. A value refused at its first element keeps
  its message, in under a second, beside a chain of 100,000 levels,
  a vector of a million numbers and 24 levels that each hold the next
  one twice, and a sorted map past a thousand levels or a million
  numbers is named. Writes, retractions and comparisons of plain
  maps that follow a refusal go through, the same entries in a plain
  map are stored and read back, and a query refuses a sorted map in
  its text and in each kind of input, as `d/pull` and `d/pull-many`
  refuse one in a pattern. After a refusal by a transaction, a load,
  a lookup ref, a query, an input or a view, and after the check is
  asked by itself, the check must hold no sorted map of the caller's.
  A sorted set is checked to give, by every
  one of those routes, what a plain set of the same elements gives.
* [string_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/string_test.cljs):
  string columns: `d/string-block`, codes that widen and narrow on a
  branch, replacements in batches that copy no unchanged column,
  literal UTF-16 matching across layouts, how often a predicate is
  evaluated over a dictionary, many-valued strings with a reverse
  index, and values of the wrong type refused without coercion.
* [text_scan_test.cljs](https://github.com/day8/evacol/blob/main/test/evacol/text_scan_test.cljs):
  text scans in storage: direct and coded strings in one scan, several
  matches for one entity, and an exact match over codes of every
  width, for strings, keywords and values of type `:any`.

[maintained.cljs](https://github.com/day8/evacol/blob/main/test/evacol/maintained.cljs)
holds checks that the tests of maintained views share, and no test of
its own.
