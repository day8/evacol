# Leave the fresh query engine out of a build that has only live queries

`d/q` is the **fresh query engine**: the code that answers a query
from the facts and keeps nothing. A view is built and advanced by
other code. An application whose every query is a subscription made
with [`live/query`](re-frame2.md) may never call `d/q` itself, and it
still carries the fresh engine, because a handler that is called
[where it has no view of its own](live-cost.md#unowned) answers with
`d/q`.

**The build option `evacol.live/live-only` takes that one call out.**
In a build that sets it, a handler with no view of its own builds the
view for its database and its arguments, reads the value and drops
the view. Nothing in `evacol.live` then refers to the fresh engine,
and an advanced build leaves the engine out. The answer is the one
that a subscription gives at its first read, and it costs more than
the fresh query that it replaces.

## The option is one entry of the build { #setting }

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

**The option takes about 27 KB out of a release build, which is about
9 KB after gzip.** That is the difference between two builds of one
small re-frame2 app, with the option and without it, as
[`npm run size`](testing.md#browser-checks) prints it. The command
fails when the engine is still in the build that sets the option.

**One call of `d/q` gives the saving back.** The engine leaves only
when nothing reaches it. A call of `d/q` anywhere in the application
keeps the engine in the bundle whatever the option says, and a handler
then builds a view where the engine that is there would have answered
for less. So the option is for an application that never calls `d/q`.

**Three signs show that the option took effect.**

* `evacol.live/live-only` reads `true` in a build that sets it.
* A release build with the option, and with no call of `d/q` anywhere,
  is smaller than the same build without the option by about the
  amount given above.
* The [warning](live-cost.md#messages) that a development build logs
  when a handler runs with no reaction and no adapter was wrapped says
  `building a view that it drops`, where a default build says
  `running a fresh query`.

## The answer is the one a subscription gives at its first read { #answers }

**Nothing outlasts the call.** No
[arrangement](live-cost.md#shared-arrangements), which is an index of
an attribute by value that live queries share, is held for the view.
The database gains no reader, and `live/status` has nothing to report
for the call.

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

**Two more differences are not differences of value.** A set of rows
that equals the set `d/q` returns may be walked in another order, so
code that takes the first of the rows, or shows them as `seq` gives
them, can meet them in another order. And two calls that find no rows
may return one and the same empty collection, where `d/q` returns a
new one at each call.

## A view that is dropped costs more than a fresh query { #cost }

A build sets up what an advance would need, and a fresh query does
not. With the option, the call pays for one build every time, and the
second and later queries of a composite handler pay it at every
evaluation of the handler. For a query that finds no rows by the
value of an argument, a build costs two to nine times what `d/q`
costs.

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

## An argument's value costs far more, unless the attribute has an index { #arguments }

A view finds the rows of an argument's value in an arrangement of the
whole attribute, where `d/q` scans for the one value. A managed
reaction builds that arrangement once and shares it. A view that is
dropped makes it for one lookup, and the next call makes it again.
For the employees of one team, the team an argument, that is 22 times
what `d/q` costs at 200 employees, 47 times at 2,000 and 59 times at
20,000, where one call takes 26 ms.

Two things take that cost away. Each leaves about five times what
`d/q` costs, which is close to what the query costs with the team
written in it.

* **An index on the attribute.** A
  [reverse index](indexes.md#reverse-index) declared with
  `:index? true` stands in for the arrangement, so the build makes
  none.
* **A live query that already reads the attribute by value.** While a
  managed live query keeps the arrangement, the build takes that one
  and makes none of its own.

**So an application that sets the option keeps its handlers out of
the [seven places](live-cost.md#unowned) in which a handler has no
view of its own.** One subscription for each query does that for a
composite handler and for an argument from app-db. What then remains
is a call with no reaction, such as `rf/compute-sub`, a test and a
first value that an adapter computes without one. Each pays for one
build.
