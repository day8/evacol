# Live query reference: the rules of the adapter and the handler, what an event costs, the limits, the counters and every message

A [live query](re-frame2.md) is a view that a re-frame2 subscription
owns. [`live/adapter`](api.md#live-adapter) lets a reaction own one,
[`live/query`](api.md#live-query) makes a subscription handler from a
query, and [`live/status`](api.md#live-status) reports the work done
for a reaction.

Each function and each part of a query is taught on the page that its
row in the tables below links to. The exact rules, the costs with
their figures, the limits and [every message](#messages) are here.

The examples are the registrations of the
[integration project](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs),
written in its namespace `example.team`. That project has its own
database of two employees, separate from the three used on the other
pages: Maya, ID 101, on $99,000 and Eli, ID 102, on $120,000. Its
`::start` event stores the database in app-db at `[::team :current]`,
and `::pay` replaces it with the result of `d/db-with`. A call names
the frame it means, here `frame`,
[because re-frame2 has no default frame](re-frame2.md#adapter).

The code needs re-frame2, so
[the integration check](test-docs.md#live-pages) runs it and compares
each value shown with the one returned. A reader runs it in
[a REPL in the integration project](testing.md#integration-repl). The
forms given there load `example.team` under the alias `team`, install
the wrapped adapter and leave the reader in the namespace `cljs.user`.
The `ns` form, the functions and the registrations shown here belong
to the project's files and are not typed. Every other form is typed,
with a keyword written `::earners` here typed `::team/earners`.

```cljs
(ns example.team
  (:require [re-frame.core :as rf]
            [evacol.core :as d]
            [evacol.live :as live]))

(defn initial-snapshot []
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 99000 :dept :engineering}
                  {:db/id 102 :name "Eli" :salary 120000 :dept :engineering}])))

(def frame (rf/make-frame {:initial-events [[::start]]}))
(def opts {:frame frame})

(rf/reg-sub ::earners
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))
```

## Three functions install, make and inspect a live query { #functions }

| Call | Returns | Taught in |
| --- | --- | --- |
| `(live/adapter adapter)` | An adapter whose reactions can each own one live query. | [`live/adapter`](re-frame2.md#adapter) |
| `(live/query path query)` | A handler for `rf/reg-sub`: a function of app-db and a subscription vector. | [`live/query`](re-frame2.md#live-query) |
| `(live/status reaction)` | A map of [counters](#status) for the live query that the reaction owns, or `nil`. | [An event advances the view](re-frame2.md#events) |

## What each part of a query may be in a live query { #query-parts }

`live/query` takes a query as `d/q` does, with every section and
every kind of clause, and
[what the language omits](queries.md#limits) it omits for a live
query too. The table says what is particular to a live query.

| Part of a query | In a live query | Taught in |
| --- | --- | --- |
| Inputs | The arguments of the subscription vector, matched in order to the bindings that follow `$` in `:in`. Each subscription vector with other arguments is a live query of its own. | [`live/query`](re-frame2.md#live-query) |
| Rules | An argument, as every input is. The registered handler appends them, so that a subscriber need not. Each call is replaced by the clauses of its rule when the view is built. | [Rules](live-results.md#rules) |
| Patterns, predicates and arithmetic, negation, `or`, `get-else`, aggregates and view clauses | As in `d/q`. A view clause reads a view of the database at the path. | [The lessons on queries](query-patterns.md) |
| The forms of `:find`, and `:keys`, `:strs` and `:syms` | Every form. The value is made from the rows that `d/q` finds, [as a view's is](view-reference.md#form-table). | [Forms](live-results.md#forms) |
| Pull expression | Yes. Every row holds an entity ID in the pulled position, [as for a view](view-reference.md#pulled-column-limits). | [Maps](live-results.md#pulled-columns) |
| `:order-by`, `:limit` and `:offset` | Yes. A limit and an offset that are `:in` variables make the page an argument of the subscription. | [A sorted page](live-lists.md#sorted-pages) |

## What `live/adapter` asks of an adapter, and which reactions it manages { #adapter-rules }

* **The adapter must support disposal.** It has to supply the
  functions `:make-derived-value`, `:add-on-dispose!` and `:dispose!`.
  Otherwise `live/adapter` throws “Live queries require disposable
  derived values”.
* **Wrapping twice is harmless.** Wrapping the same adapter again, or
  wrapping the result, returns the same wrapped adapter.
* **Only a reaction with one source is managed.** A subscription that
  reads app-db directly has one source, and that is the kind
  `live/query` is written for. A reaction with several sources, such
  as a subscription that combines two others, is created exactly as
  the original adapter creates it.
* **Without the wrapper, results are still correct.** A `live/query`
  handler that runs outside a managed reaction
  [runs a fresh `d/q` on every evaluation](#unowned). In a debug build
  of a program that has wrapped no adapter, each such handler logs one
  console warning the first time that happens. Once a program has
  wrapped an adapter, nothing is logged. `(live/status reaction)` then
  tells the two apart: after a read that found a database at the path,
  it is a map for a managed reaction and `nil` for any other.

## What the handler does with its path, its arguments and a missing database { #handler-rules }

* **The path and the query are vectors.** `live/query` throws
  “Expected a database path and a query vector” for anything else. It
  checks nothing more: the query itself is checked when the
  subscription is first read.
* **An empty path means app-db is the database.**
  `(live/query [] query)` reads app-db itself.
* **There is one argument for each binding of `:in`.** A subscription
  vector with more or fewer has the handler throw the
  [message of `d/q`](#messages) when it is read.
* **The argument for a
  [collection binding](query-inputs.md#collection-inputs) is a
  collection**, as in `[::people-on ["team-0" "team-1"]]`. A list or a
  lazy sequence with the same elements is the same argument, and a
  subscription that builds its collection afresh keeps its view.
* **A missing database gives an empty result.** When nothing is at the
  path, the handler releases any view it held and returns the value
  that the query's form has for no rows.
* **Only the first call in a composite handler is incremental.** A
  handler can call the function that `live/query` returns as one part
  of a larger computation, and it can call several. The reaction has
  room for one live query, and the first call takes it. Every other
  call [runs as a fresh query](#unowned) each time the handler is
  evaluated. All of them return correct results.

| Query | Value when no database is at the path |
| --- | --- |
| Relation, with or without `:keys`, `:strs` or `:syms` | `#{}` |
| Relation with `:order-by`, `:limit` or `:offset` | `[]` |
| Collection | `[]` |
| Tuple or scalar | `nil` |

Below, no event has run in the frame `unstarted`, so its app-db holds
no database. [`::earner-count`](live-results.md#forms) is in the
scalar form and [`::ranked`](live-lists.md#sorted-pages) has an
order.

```cljs
(def unstarted {:frame (rf/make-frame {})})

@(rf/subscribe [::earners 100000] unstarted)      ;; => #{}
@(rf/subscribe [::earner-count 100000] unstarted) ;; => nil
@(rf/subscribe [::ranked 1 0] unstarted)          ;; => []
```

## A handler with no view of its own answers with a fresh query { #unowned }

A managed reaction owns one view, which belongs to one handler and
one set of arguments. A handler made by `live/query` that is called
where no view is its own has none to advance. It runs `d/q` with its
query and the arguments it was given, and keeps nothing. The answer
is right every time, and every time it is paid for in full.

A handler has no view of its own in seven places.

| The handler is called | How often |
| --- | --- |
| With no reaction: by `rf/compute-sub`, by a test, at a REPL or in a render on a server | Once for each call. |
| Under an adapter that `live/adapter` never wrapped | Each time re-frame2 evaluates the subscription. |
| In a reaction [with several sources](#adapter-rules) | Each time re-frame2 evaluates the subscription. |
| As the second or a later query of a [composite handler](#handler-rules) | Each time the handler is evaluated, which is after every event that changes app-db while the subscription is in use. |
| With other arguments than the reaction's view was built with: by a composite handler that calls one function twice, or by a handler that takes an argument from app-db, such as a selected team, and passes it on | Each time the handler is evaluated while the arguments are not those of the first read. |
| In a reaction that was disposed and is read again | At every such read. |
| For a subscription that has no reaction yet, by an adapter that computes its first value without one | Once for each such read. |

The first five are met on re-frame2's plain-atom adapter, which is the
one [EvaCol is checked on](#checked). The last two are read from
re-frame2's source for Reagent and for Fresco, at
[the revision that CI pins](testing.md#pinned-ci-build), and were not
run.

* **Reagent.** A reaction of the Reagent adapter disposes itself when
  its last watcher leaves. re-frame2 keeps that reaction in its cache
  while a call of `rf/subscribe` or a dependent subscription still
  holds it, and a later read evaluates it again. `live/adapter` let
  the view go when the reaction was disposed, so every evaluation from
  then on is of the sixth row.
* **Fresco.** A subscription that a render reads before it has a
  reaction is computed with none, as `rf/compute-sub` computes it,
  which is the seventh row.

**One subscription for each query keeps a view for each.** A handler
that is the whole of its subscription, under the wrapped adapter, is
in none of the rows from the second to the fifth. A composite handler
leaves the fourth and the fifth when each of its queries is
registered as a subscription of its own and the handler takes them as
its inputs,
[as a list sorted in a subscription does](live-lists.md#ordering). An
argument from app-db leaves the fifth when the component passes it in
the subscription vector.

## The build option `live-only` leaves the fresh query engine out of the bundle { #live-only }

`d/q` is the fresh query engine: the code that answers a query from
the facts and keeps nothing. A view is built and advanced by other
code. An application whose every query is a subscription made with
`live/query` may never call `d/q` itself, and it still carries the
fresh engine, because a handler [with no view of its own](#unowned)
calls it.

`evacol.live/live-only` is a build option for such an application. In
a build that sets it, a handler with no view of its own builds the
view for its database and its arguments, reads the value and drops
the view. Nothing in `evacol.live` then refers to the fresh engine,
and an advanced build leaves it out.

| | |
| --- | --- |
| Name | `evacol.live/live-only` |
| Kind | A boolean that the compiler reads. A running application cannot change it. |
| Default | `false`: a handler with no view of its own runs `d/q`. |
| Set with | `:closure-defines {evacol.live/live-only true}` |

The entry goes in a build of `shadow-cljs.edn`, as below, and in the
options map of the ClojureScript compiler where that is used directly.

```edn
{:builds
 {:app {:target :browser
        :modules {:main {:init-fn my.app/init}}
        :closure-defines {evacol.live/live-only true}}}}
```

**The option saves 8.7 KB of gzip, and one call of `d/q` gives it
back.** In the
[small re-frame2 app](measurements.md#browser-bundle-size) it takes
26.7 KB off the live build, which is 8.7 KB of gzip. The engine leaves
only when nothing else reaches it. A call of `d/q` anywhere in the
application keeps it in the bundle whatever the option says, and the
handler then builds a view where the engine that is there would have
answered for less. So the option is for an application that never
calls `d/q`. [`npm run size`](testing.md#browser-checks) builds that
app with the option, and fails if the engine is still in it.

**Nothing outlasts the call.** No [arrangement](#shared-arrangements)
is held for the view, the database gains no reader, and `live/status`
has nothing to report for it.

**The value is that of a managed reaction's first read.** For nearly
every query that is the value `d/q` returns. The two part in four
ways, and three of them are refusals.

| The query | By default, as `d/q` | With the option |
| --- | --- | --- |
| A collection, a tuple or a scalar with no `:order-by` | The order of the collection, and the row that the tuple or the scalar shows among several, are those that `d/q` finds. | They are [those of a subscription](live-results.md#forms): the same elements, at times in another order, and at times another row of the result. |
| A map that a [recursive pattern](pull-recursion.md#recursion) nests some thousands of levels deep, in a collection, a tuple or a scalar, in rows with an order, or in a set of eight rows or fewer | [Returned](queries.md#pulled-map-depth). | Refused: `A pulled map nests too deep for a row`, as [a pulled column](view-reference.md#pulled-column-limits) is. |
| A row that the query derives in more than 2^53 ways, which is the most that a number counts exactly | Answered. | Refused: [`Weight overflow`](view-reference.md#messages). |
| A tuple or a scalar with a pull, where a row other than the one shown holds a value that is no entity ID in the pulled position | Answered from the row shown. | Refused: `A pulled variable must be bound to entity IDs`. |

A query that `d/q` refuses is refused with the option as well. The
message is at times the one a view gives, and the data of the error
may name another of the values that are at fault.

**A build costs more than a fresh query, and the call pays for one
every time.** A build sets up what an advance would need, and a fresh
query does not. For a query that finds no rows by the value of an
argument, that is two to nine times what `d/q` costs. The second and
later queries of a composite handler pay it at every evaluation of
the handler.

The figures are for one call of a handler with no reaction, timed in
Chromium, on a database of employees. Each has a team, which is one
of sixteen, a pay, a path and a department, which is one of 64 and
has a region.

| Query | By default, 2,000 employees | With the option | By default, 20,000 employees | With the option |
| --- | ---: | ---: | ---: | ---: |
| The employees of one team, the team written in the query | 42 µs | 0.18 ms | 0.33 ms | 1.6 ms |
| Each employee's path with the region of the department, a join of three patterns | 2.3 ms | 11 ms | 28 ms | 128 ms |
| The path and pay of those on one team who earn at least an amount | 46 µs | 0.31 ms | 0.38 ms | 2.7 ms |
| The count of employees on each team | 15 µs | 53 µs | 38 µs | 74 µs |
| The pay of those on one of two teams, with an `or` | 0.91 ms | 7.6 ms | 9.4 ms | 86 ms |
| A map of path and pay for each employee of one team | 0.19 ms | 0.40 ms | 2.3 ms | 4.5 ms |
| The path and pay of one employee, the ID an argument | 4.9 µs | 34 µs | 5.1 µs | 36 µs |
| The employees of one team, the team an argument | 50 µs | 2.3 ms | 0.45 ms | 26 ms |
| The same, with `:index? true` on `:team` | 39 µs | 0.19 ms | 0.39 ms | 1.9 ms |
| The same, while another live query reads `:team` by value | 40 µs | 0.18 ms | 0.33 ms | 1.6 ms |
| The employees of one team with their pay, the team an argument | 65 µs | 2.2 ms | 0.63 ms | 24 ms |
| The same, with `:index? true` on `:team` | 68 µs | 0.43 ms | 0.64 ms | 3.8 ms |
| The employees of two teams, the teams a collection argument | 0.15 ms | 2.2 ms | 1.3 ms | 23 ms |
| The same, with `:index? true` on `:team` | 0.14 ms | 0.39 ms | 1.6 ms | 4.1 ms |

**A value that is an argument costs far more, unless the attribute
has an index.** A view finds the rows of an argument's value in an
[arrangement](#shared-arrangements) of the whole attribute, where
`d/q` scans for the one value. A managed reaction builds that
arrangement once and shares it. A build that is dropped makes it for
one lookup, and the next call makes it again. For the employees of one
team that is 22 times what `d/q` costs at 200 employees, 47 times at
2,000 and 59 times at 20,000, where one call takes 26 ms.

Two things take that cost away, and leave about five times, which is
close to what the query costs with the team written in it. A
[reverse index](indexes.md#reverse-index) declared with `:index? true`
stands in for the arrangement, so the build makes none. And while a
managed live query reads the attribute by value, the build takes the
arrangement which that one keeps.

**So an application that sets the option keeps its handlers out of
the seven places.** [One subscription for each query](#unowned) does
that for a composite handler and for an argument from app-db. What
then remains is a call with no reaction, such as `rf/compute-sub`, a
test and a first value that an adapter computes without one. Each
pays for one build.

## An event costs a live query by how far it reaches { #event-cost }

re-frame2 evaluates a frame's subscriptions again once an event has
replaced app-db, so the handler of every live query runs after every
event. A screen holds many subscriptions and most events concern few
of them. What a live query pays for an event that is not its own
therefore matters as much as what it pays to advance. For a reader
that [keeps up](live-lifetime.md#missed-edits), the handler does one
of three things, and the cheapest that applies.

* **App-db changed and the database value is the same object.** The
  handler returns the result it holds.
* **The database changed, in nothing the query reads.** The handler
  takes the changes that lead from the database it last read to the
  new one and finds no attribute or view of the query among them. It
  moves to the new database: it is counted among the readers of the
  new value and no longer among those of the old, and
  [`:skips`](#status) rises by one. The view is not touched, so this
  costs the same for any query and any size of database.
* **The database changed in something the query reads.** The view is
  advanced by [the changes](differential.md#signed-changes), as a
  view in the database is.

The view may answer only for the arguments it was built with, so the
handler must know that they are the same before any of the three.
re-frame2 gives a reaction the same subscription vector on every
evaluation. The live query compares the arguments the first time it is
given a vector again, and from then on knows that vector by identity.
A handler that [makes a vector of its own](live-results.md#rules) for
the live query has the arguments compared on every evaluation.

The figures are for an application with 147 subscriptions to live
queries over 2,000 tasks, in Chromium on re-frame2's plain-atom
adapter. Each is one synchronous dispatch and one read of every
subscription, divided by the number of subscriptions, so it includes
the transaction and re-frame2's own work, which the subscriptions
share. With 55 subscriptions the last row is between 6 µs and 7 µs.
Reading a subscription when app-db has not changed at all costs
0.5 µs.

| Event | For each of 147 subscriptions |
| --- | ---: |
| Changes a value in app-db beside the database | 0.9 µs |
| Edits an attribute that no query reads | 2 µs |
| Edits one attribute of one task, or adds or removes a task, so that about three of the results change | 4.7 µs |

## A gap of up to eight transactions and 256 changes is bridged { #catch-up-limits }

A live query that was not read between transactions
[catches up at its next read](live-lifetime.md#missed-edits). What
that read does depends on what separates the database it last read
from the one it is given. A **signed row change** is one row added or
one row removed, as
[a transaction hands it to a view](differential.md#signed-changes).

| Between the two databases | The view |
| --- | --- |
| One transaction | Is advanced by that transaction's changes, however many there are. |
| Two to eight transactions with at most 256 signed row changes in total | Is advanced once, by the sum of the changes. `:last-batches` is the number of transactions. |
| More than eight transactions, or more than 256 signed row changes | Is built again. |
| No chain of transactions | Is built again. |

The total counts the rows of derived attributes and of materialised
views in the database as well as stored facts. A replaced value
normally counts as two changes. Changes are kept only downstream of a
database that a live query is reading, so a transaction anywhere else
does no work for this.

Below, nine events pass unread, and then eight. Each gives Maya
another salary of $100,000 or more.

```cljs
(def earners (rf/subscribe [::earners 100000] opts))

@earners ;; => #{[102]}

(doseq [salary (range 100000 100009)]
  (rf/dispatch-sync [::pay {:edits [[101 salary]]}] opts))

@earners ;; => #{[101] [102]}
(select-keys (live/status earners) [:builds :advances])
;; => {:builds 2 :advances 0}

(doseq [salary (range 100009 100017)]
  (rf/dispatch-sync [::pay {:edits [[101 salary]]}] opts))

@earners ;; => #{[101] [102]}
(select-keys (live/status earners) [:builds :advances :last-batches])
;; => {:builds 2 :advances 1 :last-batches 8}
```

## Arrangements are shared across arguments { #shared-arrangements }

An **arrangement** is
[an index that a query builds for itself](execution-paths.md#arrangements)
when it must find rows by something other than their entity ID. For
an attribute it maps each value to the entities that have it.

Subscriptions with different arguments have different results, and
each has its own view. They can still share an arrangement. Live
queries that look up the same attribute or view by the same columns
use one arrangement between them. It is held outside the database
value for as long as at least one live query reads it.

For example, the integration project's
[benchmark](https://github.com/day8/evacol/blob/main/integration/src/example/fanout.cljs)
registers a subscription for the IDs of the people on one team.

```cljs
(rf/reg-sub ::people (live/query [:team] '[:find ?e :in $ ?team :where [?e :team ?team]]))
```

The team is an input, so `[::people "team-0"]` and
`[::people "team-1"]` are separate live queries with separate
results. Each finds its rows by the value of `:team`. All of them read
one arrangement, which maps each team to the entity IDs on it. A live
query that takes a collection of teams, with `:in $ [?team ...]`,
reads the same arrangement and looks each of its teams up in it.

* **The first live query builds it.** Later ones reuse it when they
  read the same attribute or view by the same key columns.
* **It follows the table, not the database value.** The arrangement
  belongs to one value of the table that it indexes, which is the
  [table of one attribute's facts](storage.md) or the result of a
  view. A transaction that edits only other attributes leaves that
  table, and the arrangement, as they were.
* **An edit is applied once.** After a transaction changes the
  attribute, the first live query to read the new database updates the
  arrangement. The others reuse that work when they read the same
  database. A live query still on the earlier database keeps a correct
  arrangement for it.
* **The last live query releases it.** An arrangement with no readers
  is dropped.
* **The database's own arrangement comes first.** When a materialised
  view in the database already keeps the same arrangement, live
  queries read that one and build nothing.

A [reverse index](indexes.md#reverse-index) declared with
`:index? true` removes the need for the arrangement. It stays in the
database with no subscribers at all. That costs work at load time and
on every edit to the attribute, and it can make the first read
cheaper. The
[benchmark with one and with eight subscriptions](measurements.md#sharing-live-indexes)
measures both choices.

## What a sorted page costs to open and to keep current { #page-costs }

A live query [with an order](live-lists.md#opening-a-page) is built
from every row of its query, and an edit then reaches its page at a
cost that does not grow with the list.

The figures are for a page of 20, timed in Chromium. The last two
rows are there to compare. A live query that finds the same pay and
people, with no order and no pull, shows what any live query costs to
open, and the page's query run once with `d/q` keeps nothing.

| | 2,000 people | 20,000 people |
| --- | ---: | ---: |
| One edit that moves a row into a page on screen | 49 µs | 50 µs |
| Open another page as a live query | 3.8 ms | 38 ms |
| Open a live query of the same pay and people, with no order and no pull | 2.8 ms | 30 ms |
| A fresh query for the page, run once | 1.7 ms | 16 ms |

Twenty live queries of a page each keep all the rows in order, and at
20,000 people an edit costs the twenty of them 1 ms together, where it
costs one window of 400 rows 0.13 ms. The table gives a fresh query
for a page as about two fifths of what opening a live one costs.

## `live/status` reports the work done for a reaction { #status }

`(live/status reaction)` returns a map of counters for the live query
that a reaction owns. It returns `nil` before the first evaluation and
after disposal. The map contains no facts, no query arguments and no
result rows.

| Key | Meaning |
| --- | --- |
| `:builds` | How many times the view was built from the facts: the first read and every time it was built again. |
| `:advances` | How many times the view was advanced by changes to something the query reads. |
| `:skips` | How many times a new database value arrived whose net changes touched nothing the query reads. |
| `:last-batches` | The number of transactions covered by the most recent advance or skip. Absent after a build. |
| `:last-work` | The work of the most recent advance, in the form `d/with` reports under [`:work`](view-reference.md#report) for a view, including [`:stage-deltas`](differential.md#stage-deltas). Absent after a build or a skip. |
| `:indexes` | One entry for each arrangement the view reads. `:owner` is `:live` when live queries hold it and `:database` when a materialised view does. `:keys` is its number of distinct keys. A `:live` entry also has `:readers`, the number of live queries sharing it. A reverse index adds no entry. |

The map below is that of `earners` after the eight events under
[the limits of a gap](#catch-up-limits). The query of `::earners`
looks nothing up by value, so it reads no arrangement.

```cljs
(live/status earners)
;; => {:builds 2 :advances 1 :skips 0 :last-work {:stage-deltas [2 0] :output-count 0} :last-batches 8 :indexes []}
```

The next two events take Maya's salary down and back, and no read
comes between them. Their changes cancel, so the read that follows
finds nothing to advance by. It is a skip, and a skip leaves no
`:last-work`.

```cljs
(rf/dispatch-sync [::pay {:edits [[101 95000]]}] opts)
(rf/dispatch-sync [::pay {:edits [[101 100016]]}] opts)

@earners ;; => #{[101] [102]}
(live/status earners)
;; => {:builds 2 :advances 1 :skips 1 :last-batches 2 :indexes []}
```

For `:readers`, the
[lifecycle check](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
opens two subscriptions that look up one attribute by value, with
different arguments. Each reports `:readers 2`. A transaction then
changes that attribute and one subscription reads the new database.
Each now reports `:readers 1`, because the two are on different
databases. When the second subscription reads, both report 2 again.

## Database values in app-db are opaque { #database-values-in-app-db }

A database value in app-db is not plain data. It holds references to
private typed arrays, so a printed app-db or a JSON copy of it can't
be turned back into a database. Persistence and server rendering go
through [`d/snapshot` and `d/restore`](values.md#save-and-restore),
which carry the stored facts and the definitions of the database's
views.

Live queries are not part of what is kept. A snapshot lists no
definition for one, and after a restored database is stored each live
query [builds its view again](live-lifetime.md#missed-edits). Neither
undo nor a restored snapshot brings back a live query that was
released. Earlier database values and result rows that the
application still holds stay in memory for as long as it holds them.

A database value or a query result can also reach a re-frame2 trace.
The integration project classifies as sensitive the app-db path that
holds the current database and the one it keeps for undo. It also
marks the edit batch on the pay event and the output of the
live-query subscriptions, which is what `{:sensitive [[]]}` does in
the registration of `::earners`. These declarations affect trace
projection only. Subscription arguments can still appear in traces,
and the handlers still receive the data. re-frame2's
[guidance on trace classification](https://github.com/day8/re-frame2/blob/a76a8945390131f82093c926c37f70f356d59feb/docs/core/how-to/keep-secrets-out-of-traces.md)
covers what to review before connecting a sink or exporting a trace.

## What the integration check establishes, and what it leaves to an application { #checked }

`evacol.live` is checked against re-frame2's own subscription cache,
in real frames, on re-frame2's plain-atom adapter, in ClojureScript
under Node. CI runs the check at
[one pinned revision of re-frame2](testing.md#pinned-ci-build), and
runs it a second time in a build that sets [`live-only`](#live-only).
The check also [runs the examples of this group](test-docs.md#live-pages):
it compares each value shown with the one returned, and each function
and registration shown with the one in the project's file.
[The tests by subject](test-library.md#integration-examples) lists what
else the check covers. It does not establish how the adapter of a user
interface mounts and unmounts components, which an application
verifies with its own adapter.

## Each message, its cause and where it is explained { #messages }

`evacol.live` has two messages of its own, and one warning that it
logs and does not throw.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Live queries require disposable derived values` | `live/adapter` is given an adapter that lacks one of the functions `:make-derived-value`, `:add-on-dispose!` and `:dispose!`, or holds something that is not a function under one of those keys. | [The rules of the adapter](#adapter-rules) |
| `Expected a database path and a query vector` | `live/query` is given a path or a query that is not a vector. | [The rules of the handler](#handler-rules) |
| `live/query is running a fresh query outside a managed reaction. Wrap your re-frame2 adapter with live/adapter to maintain the result.` | A warning on the console, in a debug build, the first time a handler made by `live/query` runs with no reaction to own its view while `live/adapter` has wrapped no adapter. Once it has wrapped one there is no warning: `rf/compute-sub` calls the handler with no reaction under any adapter, and a fresh query is then what it should run. A build that sets [`live-only`](#live-only) says `building a view that it drops` where this says `running a fresh query`. | [The rules of the adapter](#adapter-rules) |

A handler made by `live/query` checks its query as `d/q` does and
runs it, so it also gives
[every message that refuses a query](queries.md#messages). It gives
them when the subscription is read, and not when `live/query` is
called. The two that a subscription meets most are below.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected :find, :where and one argument for each :in binding` | The subscription vector has more or fewer arguments than the query has bindings after `$`. | [`:in` and the arguments](queries.md#messages-in) |
| `A pulled variable must be bound to entity IDs` | A row of the result holds a value that is not an entity ID in the position of a pull expression. | [The limits of a pulled column](view-reference.md#pulled-column-limits) |

**A live query cannot refuse a transaction.** A view in the database
that cannot be brought up to date
[refuses the transaction](view-transactions.md#views-can-reject-a-transaction).
By the time a live query is given a database, the event has stored
it. The handler releases its view and throws the message of the
cause, with no `Updating view` before it, and the next evaluation
builds the view again and throws again while the cause stands.

**re-frame2 decides what a subscriber sees of a message.** The
handler throws. re-frame2, at
[the revision these pages were checked against](#checked), catches the
error, reports it as `:rf.error/sub-exception` with the message, and
gives the subscription the value `nil`.

```cljs
(try (live/adapter {}) (catch :default e (ex-message e)))
;; => "Live queries require disposable derived values"
(try (live/query :team '[:find ?e :where [?e :name _]]) (catch :default e (ex-message e)))
;; => "Expected a database path and a query vector"

@(rf/subscribe [::earners] opts) ;; => nil
```

The last read has no argument for `?minimum`, and re-frame2 reports
`:rf.error/sub-exception` with the first message of the second table.
