# Live queries in re-frame2: a subscription that owns a view

A **live query** is a [materialised view](views.md) that belongs to a
re-frame2 subscription and not to the database. The view is built when
the subscription is first read. It is advanced when the database value
held in application state is replaced, and it is released when the
last subscriber leaves. The query's result is the subscription's
value, and nothing is written into the database value.

In [re-frame2](https://github.com/day8/re-frame2), a **subscription**
is a named value computed from **app-db**, the application's state,
and registered with `rf/reg-sub`. A component reads the subscription
while it is on screen and stops when it leaves. With a live query,
app-db holds a [database value](values.md#database-values) and the
subscription's handler is a Datalog query over it. An event handler
only stores the next database value. No handler or component works
out which rows to add or remove.

re-frame2 is optional. Everything in `evacol.core` runs in
plain ClojureScript, and the library does not depend on re-frame2.
The namespace `evacol.live` adds live queries through
three functions, `live/adapter`, `live/query` and `live/status`.
[Choosing between `d/q`, a view and a live query](view-reference.md#choosing)
compares the three ways to get a result.

## `live/adapter` ties a view's lifetime to a reaction { #adapter }

An **adapter** connects re-frame2 to a view library, and `rf/init!`
installs one when the application starts. The adapter creates each
**reaction**, the container that holds a subscription's current
value. `rf/subscribe` returns the reaction, and a component
dereferences it to read the value.

`(live/adapter adapter)` returns an adapter that does one more thing.
When it creates a reaction, it gives the reaction a private place to
keep one live query, and it registers a callback that releases the
live query when the reaction is disposed. The application installs the
wrapped adapter in place of the original, once, at startup.

```cljs
(rf/init! (live/adapter adapter))
```

Four rules apply.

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
  handler that runs outside a managed reaction runs a fresh `d/q` on
  every evaluation. In a debug build, each such handler logs one
  console warning the first time that happens.

## `live/query` makes a query a subscription handler { #live-query }

`(live/query path query)` returns a handler for `rf/reg-sub`. `path`
is a vector that locates the database value inside app-db, as `get-in`
would. `query` is a query vector in the
[grammar that `d/q` accepts](queries.md#query-shape). The
subscription's value is the query's result: a set of rows, the
[form that `:find` asks for](#forms), or a vector for a query
[with an order](#sorted-pages).

A **subscription vector** is a subscription's ID followed by any
arguments, such as `[::earners 100000]`. The arguments become the
query's [inputs](query-inputs.md#inputs). They are matched in order to the
bindings that follow `$` in `:in`, and there must be exactly as many
arguments as bindings. The argument for a
[collection binding](query-inputs.md#collection-inputs) is a collection, as
in `[::people-on ["team-0" "team-1"]]`. A list or a lazy sequence with
the same elements is the same argument, and a subscription that
builds its collection afresh keeps its view. A query with no `:in`
takes a subscription vector that holds the ID alone.

For example, the
[integration project](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs)
registers a subscription for the IDs of everyone who earns at least a
given amount.

```cljs
(rf/reg-sub ::earners
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))
```

The database value is at `[::team :current]` in app-db. The
subscription vector `[::earners 100000]` binds `?minimum` to `100000`.
`[::earners 110000]` is a different subscription vector, so it is a
separate live query with its own result. The option
`{:sensitive [[]]}` concerns traces and is covered
[below](#database-values-in-app-db).

### A live query gives the form that `:find` asks for { #forms }

The query can be written in any
[form of `:find`](query-forms.md#find-forms). The subscription's value
then has the form that `d/q` returns for it: a vector of values for
the collection form, one row for the tuple form, one value for the
scalar form, and maps where the query has `:keys`, `:strs` or
`:syms`. It is made from the rows that a fresh query finds. Where a
form leaves a choice open, which is the order of a collection and the
row to show among several, the subscription's choice can differ from
a fresh query's. A component that wants a number subscribes to a
number and has no row to take apart.

```cljs
(rf/reg-sub ::earner-count
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (count ?e) . :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

@(rf/subscribe [::earner-count 100000])  ;; => 1
@(rf/subscribe [::earner-count 1000000]) ;; => nil
```

A count of nothing [has no row](query-forms.md#find-forms), so the second
subscription is `nil`, and a component that shows it writes
`(or n 0)`.

The value keeps its identity as [a view's does](view-forms.md#form-identity). Rows
that did not change give the same object, so nothing downstream runs.
A collection is a new vector when a row changes, and each value in it
that stayed is the same object. A tuple or a scalar goes on showing
its row while that row is in the result. A row of plain values that
changes is another row, so when a value in the row shown changes, any
row that qualifies may be shown next. A row with a
[pulled map](#pulled-columns) keeps showing the same entity while it
qualifies.

A query [with an order](#sorted-pages) leaves neither choice open. Its
collection is in the order of the query, and its tuple or scalar is
the first row of that order.

### Rules reach a live query as an argument { #rules }

A query that calls [rules](query-rules.md#rules) takes them as the input
`%`, and the inputs of a live query are the arguments of its
subscription vector. A component should not have to carry the rules
in every `subscribe`, so the registered handler adds them. The
function that `live/query` returns takes app-db and a subscription
vector, and a handler that calls it with the rules appended keeps the
subscription vector short.

```cljs
(def rules
  '[[(engineer ?e) [?e :dept :engineering]]
    [(well-paid ?e ?minimum) [?e :salary ?pay] [(>= ?pay ?minimum)]]])

(def well-paid-engineers
  (live/query [::team :current]
              '[:find [?name ...] :in $ ?minimum %
                :where (engineer ?e) (well-paid ?e ?minimum) [?e :name ?name]]))

(rf/reg-sub ::well-paid-engineers
  {:sensitive [[]]}
  (fn [app-db subscription] (well-paid-engineers app-db (conj subscription rules))))

@(rf/subscribe [::well-paid-engineers 100000]) ;; => ["Eli"]
```

One set of rules in a `def` serves every subscription that calls
them, and a change to a rule changes them all. Each call is replaced
by the clauses of its rule when the live query is first read, so the
subscription is maintained as the query written out would be: an
edit to a salary costs it what it costs
[any live query](#lifetime) that reads salaries.

A handler written this way gives the live query a new vector on every
evaluation. The live query compares the arguments in it with the ones
it holds and keeps its view when they are equal. `rules` is the same
object each time, so the comparison ends at a glance. A subscription
vector that reaches `live/query` as re-frame2 passed it is the same
object on every evaluation, and its arguments are
[compared once](#event-cost).

### A live query can return maps { #pulled-columns }

The query of a live query can hold a
[pull expression](query-pull.md#pull-in-find) in `:find`. The
subscription's value is then a set of rows of maps, ready for a view
function, and the reaction keeps the maps current as a
[view with a pulled column](view-pull.md#pulled-columns) does. The
integration project registers a subscription for a card of everyone
who earns at least a given amount.

```cljs
(rf/reg-sub ::cards
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (pull ?e [:name :salary]) :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

@(rf/subscribe [::cards 100000])
;; => #{[{:db/id 102 :name "Eli" :salary 120000}]}
```

A query that returned `?e` alone would change only when someone
crossed the threshold, and a component that pulled each ID for itself
would have no cue to pull again after a raise. With the pull in the
query, the subscription has a new value whenever a fact inside one of
its maps changes. A raise for Eli replaces Eli's row. Every other row
is the same object as before, so a component that is given one row
and compares it by identity does not render again. A change to a fact
that no pull read, such as an attribute the pattern does not name,
leaves the whole value identical and the reaction does no work.

The pattern can follow references, as in
`(pull ?e [:name {:manager [:name]}])`. The subscription then also
changes when the manager's name does. A pattern can be an input, and
then each subscription vector with a different pattern is a separate
live query, as with any other argument.

### A live query can return a sorted page { #sorted-pages }

The query of a live query can
[order its rows and return a window of them](query-order.md#order-and-limit).
The subscription's value is then a vector in order, and the reaction
keeps the window current as a
[view with an order](view-windows.md#windows) does. The vector holds rows, or
what the [form of `:find`](#forms) makes of each row: with `:keys` it
is a vector of maps, which is what a list component wants. A limit
and an offset written as `:in` variables make the page an argument of
the subscription. The integration project registers the best-paid
people, a page at a time.

```cljs
(rf/reg-sub ::ranked
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?pay (pull ?e [:name]) :keys pay person
                :in $ ?size ?from
                :where [?e :salary ?pay]
                :order-by [?pay :desc] :limit ?size :offset ?from]))

@(rf/subscribe [::ranked 1 0])
;; => [{:pay 120000 :person {:db/id 102 :name "Eli"}}]
@(rf/subscribe [::ranked 1 1])
;; => [{:pay 99000 :person {:db/id 101 :name "Maya"}}]
```

A list component renders the vector as it is. An edit that changes
nothing on the page leaves the value identical, so the component does
not render again, and an edit to one person on the page replaces that
person's map and keeps the others. An edit that moves a person onto
the page puts the map in at its place and drops the last one. Only the
people on the page are pulled, however long the list is.

Keeping a page current and opening a page are two costs, and only the
first is small. Each subscription vector is its own reaction, so a
page at another offset is another live query, and a live query starts
with a build: it finds every row of its query and puts them in order,
since any of those rows may later move into its page. The page is
short, and the work of opening it is the work of the whole list. Once
it is open, an edit reaches the page at a cost that does not grow with
the list.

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

A screen that stays on one page is well served by a live query for
that page. A screen that moves between pages should not open a live
query for each, and has two ways not to.

**Keep one window that is longer than a page, and cut the page from
it.** One live query with a limit of several pages is opened once. A
second subscription takes it as its input and returns the part to
show, so moving to another page builds nothing. The integration
project registers one beside `::ranked`.

```cljs
(rf/reg-sub ::ranked-page
  {:inputs [[::ranked 400 0]] :sensitive [[]]}
  (fn [[ranked] [_ size from]]
    (let [end (count ranked)]
      (subvec ranked (min from end) (min (+ from size) end)))))

@(rf/subscribe [::ranked-page 1 1])
;; => [{:pay 99000 :person {:db/id 101 :name "Maya"}}]
```

A map that stays in the window is the object it was, so a component
that renders one line does no more work than it does for a page that
the query cut. The window pulls every person in it, 400 here where a
page pulls 20, so its length is a choice: long enough for the pages a
user is likely to reach. The same subscription serves a screen that
shows many pages of one list at once. Twenty live queries of a page
each keep all the rows in order, and at 20,000 people an edit costs
the twenty of them 1 ms together, where it costs one window of 400
rows 0.13 ms.

**For a list that is paged through quickly, run a fresh query for
each page.** A page that is on screen for a moment gains little from
being kept current, and the table gives a fresh query for it as about
two fifths of what opening a live one costs. A handler that
calls `d/q` on the database value with the limit and the offset is
such a query. It runs again whenever app-db changes while its page is
on screen, so it suits a page that is soon left or a list that
seldom changes.

Three further rules govern the handler.

* **An empty path means app-db is the database.**
  `(live/query [] query)` reads app-db itself.
* **A missing database gives an empty result.** When nothing is at the
  path, the handler returns `#{}` and releases any view it held. In
  another form it returns that form's value for no rows: `[]` for a
  collection, and `nil` for a tuple or a scalar. A query with an
  order, a limit or an offset returns `[]` where it would return
  `#{}`.
* **Only the first call in a composite handler is incremental.** A
  handler can call the function that `live/query` returns as one part
  of a larger computation, and it can call several. The reaction has
  room for one live query, and the first call takes it. Every other
  call runs as a fresh query each time the handler is evaluated. All
  of them return correct results.

## Lifetime and sharing follow the reaction { #lifetime }

A **frame** holds one running instance of an application: its app-db
and its cache of subscriptions. Within a frame, re-frame2 keeps one
reaction for each distinct subscription vector, however many
components subscribe to it. A live query belongs to that reaction, so
the reaction decides who shares the view and how long it lives.

* **Shared.** Subscribers in the same frame with the same subscription
  vector share one reaction, one view and one result. A different
  argument or a different frame means a different reaction with its
  own view.
* **Built on first read.** The first evaluation of the handler builds
  the view from the facts in the database at that moment. With the
  plain-atom adapter, that is the first dereference or the first
  watch.
* **Advanced on change.** When the handler is next given a different
  database value, the view is advanced by the changes that separate
  the two databases. If none of those changes touches an attribute or
  view that the query reads, the advance is skipped. If app-db changed
  elsewhere and the database value is the same object, the previous
  result is returned at once.
* **Stable when unchanged.** When an advance leaves the result as it
  was, subscribers receive [the same object](view-transactions.md#result-identity)
  as before, and a watch on the reaction is not notified.
* **Released with the last subscriber.** When the last subscriber
  unsubscribes, re-frame2 disposes of the reaction and the view is
  released. A later subscriber gets a new reaction, which builds a new
  view from the facts current at that time.
* **Kept out of the database.** The view is not written into the
  database value or into app-db. `d/snapshot` of the database lists no
  definition for it.
* **Released on error.** If the query throws while its view is being
  built or advanced, the view is released before the error is thrown
  again.

The example below subscribes twice to `[::team/earners 100000]` in one
frame, changes one salary and reads again. It uses the integration
project's registrations. That project has its own database of two
employees, separate from the three used on the other pages: Maya, ID
101, on $99,000 and Eli, ID 102, on $120,000. The `::team/start` event
stores that database at `[::team/team :current]`, and `::team/pay`
replaces it with the result of `d/db-with`.

The code needs re-frame2, so the documentation checker does not run
it. It runs in
[a REPL in the integration project](testing.md#integration-repl),
with the wrapped plain-atom adapter installed and `example.team`
under the alias `team`. The keywords registered there as `::earners` and
`::team` are therefore written `::team/earners` and `::team/team`.

```cljs
(let [frame (rf/make-frame {:initial-events [[::team/start]]})
      opts  {:frame frame}
      a     (rf/subscribe [::team/earners 100000] opts)
      b     (rf/subscribe [::team/earners 100000] opts)]
  (try
    (let [before @a]
      (rf/dispatch-sync [::team/pay {:edits [[101 105000]]}] opts)
      (let [after @b]
        [(identical? a b) before after
         (select-keys (live/status b) [:builds :advances])]))
    (finally
      (rf/unsubscribe a)
      (rf/unsubscribe b)
      (rf/destroy-frame! frame))))
;; => [true #{[102]} #{[101] [102]} {:builds 1 :advances 1}]
```

The four parts of the result show the rules at work.

| Part | What it shows |
| --- | --- |
| `true` | `a` and `b` are the same reaction. The frame and the subscription vector are the same, so the two subscribers share it. |
| `#{[102]}` | The first dereference built the view. Only Eli earns $100,000 or more. |
| `#{[101] [102]}` | The pay event stored a database in which Maya earns $105,000. The read through `b` returns the advanced result. |
| `{:builds 1 :advances 1}` | One build and one advance served both subscribers. |

The first `rf/unsubscribe` leaves one subscriber, and the view stays.
The second disposes of the reaction and releases the view.

An advance is not the same as a changed result. With `110000` in both
subscription vectors, both reads return `#{[102]}`. `:advances` is
still 1, because the salary changed and the view had to process the
change. The result is the same object, so a watch would receive
nothing. The
[lifecycle check](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
puts a watch on a subscription and raises Maya's salary twice, to
$100,000 and then to $110,000. The view advances twice and the watch
is notified once, for the raise that changed the result.

## Arrangements are shared across arguments { #shared-arrangements }

Subscriptions with different arguments have different results, and
each has its own view. They can still share an
[arrangement](execution.md#arrangements). Live queries that look up
the same attribute or view by the same columns use one arrangement
between them. It is held outside the database value for as long as at
least one live query reads it.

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
  belongs to one value of the EV table, or of the view's result, that
  it indexes. A transaction that edits only other attributes leaves
  that table, and the arrangement, as they were.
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

## A reader that misses edits catches up within limits { #missed-edits }

A live query advances from the database value it last read to the one
it is given next. When one transaction separates the two, the view
receives that transaction's changes whole. When several separate
them, EvaCol adds their signed changes together and advances the
view once, up to a limit. Past the limit the view is rebuilt from the
facts. The limit bounds an optimisation, not correctness. The result
is right at any gap.

A reader falls behind when nothing evaluates the handler between
transactions. With a watch on the reaction, the plain-atom adapter
evaluates it on every change. Without a watch, evaluation waits for
the next read, and several database values can pass in the meantime.

* **One transaction.** The changes from a database to its direct child
  are always handed over complete, however many there are.
* **A short gap.** The
  [signed changes](differential.md#signed-changes) of the transactions
  are summed and the view advances once on the net change. Changes
  that cancel disappear, so a raise followed by its reversal leaves
  nothing to process. No intermediate result is produced.
* **The limits.** A gap is bridged when it spans at most eight
  transactions and at most 256 signed row changes in total. The total
  counts the rows of derived attributes and of materialised views in
  the database as well as stored facts. A replaced value normally
  counts as two changes.
* **Beyond the limits.** If either limit is exceeded, the next read
  rebuilds the view from the database it is given. The same happens
  when no chain of transactions leads from the database last read to
  the new one, as after an undo, a `d/restore` or a switch to an
  unrelated branch.

A rebuild whose result equals the previous one still hands subscribers
the previous object. Changes are kept only downstream of a database
that a live query is reading, so a transaction anywhere else does no
work for this.

The lifecycle check exercises both sides of the limit. After two
unread transactions, one read advances the view once and
`:last-batches` is 2. After nine, the read rebuilds the view and
`:builds` rises to 2.

## An event costs a live query by how far it reaches { #event-cost }

re-frame2 evaluates a frame's subscriptions again once an event has
replaced app-db, so the handler of every live query runs after every
event. A screen holds many subscriptions and most events concern few
of them. What a live query pays for an event that is not its own
therefore matters as much as what it pays to advance. For a reader
that [keeps up](#missed-edits), the handler does one of three things,
and the cheapest that applies.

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
A handler that [makes a vector of its own](#rules) for the live
query has the arguments compared on every evaluation.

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

## `live/status` reports the work done for a reaction { #status }

`(live/status reaction)` returns a map of counters for the live query
that a reaction owns. It returns `nil` before the first evaluation and
after disposal. The map contains no facts, no query arguments and no
result rows.

| Key | Meaning |
| --- | --- |
| `:builds` | How many times the view was built from the facts: the first read and every rebuild. |
| `:advances` | How many times the view was advanced by changes to something the query reads. |
| `:skips` | How many times a new database value arrived whose net changes touched nothing the query reads. |
| `:last-batches` | The number of transactions covered by the most recent advance or skip. Absent after a build. |
| `:last-work` | The work of the most recent advance, in the form `d/with` reports under `:work` for a view, including [`:stage-deltas`](differential.md#stage-deltas). Absent after a build or a skip. |
| `:indexes` | One entry for each arrangement the view reads. `:owner` is `:live` when live queries hold it and `:database` when a materialised view does. `:keys` is its number of distinct keys. A `:live` entry also has `:readers`, the number of live queries sharing it. A reverse index adds no entry. |

For example, the lifecycle check opens two subscriptions that look up
one attribute by value, with different arguments. Each reports
`:readers 2`. A transaction then changes that attribute and one
subscription reads the new database. Each now reports `:readers 1`,
because the two are on different databases. When the second
subscription reads, both report 2 again.

## An order that a query cannot give is sorted in a subscription { #ordering }

[`:order-by`](query-order.md#order-terms) orders rows by values of
`:find`, compared in [one fixed order](queries.md#order-of-values).
That covers a list by salary, or by a name as it is stored. It does
not cover an order by a computed key, an order of names that ignores
case, or the order of a language. A screen that needs one of those sorts the result where
it is used. In re-frame2 that place is a subscription. A live query
with no order keeps the rows current, and an ordinary subscription
that takes the live query as its input sorts the rows and takes the
part to show.

The rows carry the sort key. In the integration project, `::by-pay`
is a row of salary and ID for each person. `::highest-paid` sorts
those rows and takes a page of them. Its comparator is a simple one,
which `::ranked` above leaves to the query. The pattern is the same
for any comparator.

```cljs
(rf/reg-sub ::by-pay
  {:sensitive [[]]}
  (live/query [::team :current] '[:find ?pay ?e :where [?e :salary ?pay]]))

(defn- highest-first [[pay id] [other-pay other-id]]
  (if (= pay other-pay) (compare id other-id) (compare other-pay pay)))

(rf/reg-sub ::highest-paid
  {:inputs [[::by-pay]] :sensitive [[]]}
  (fn [[rows] [_ offset size]]
    (into [] (comp (drop offset) (take size)) (sort highest-first rows))))

@(rf/subscribe [::highest-paid 0 20])
;; => [[120000 102] [99000 101]]
```

Three things follow from doing the work there.

* **The order is the program's.** The comparator is ordinary code. It
  can sort by several keys, by a computed value or by the rules of a
  language. It should settle every tie, as this one does by ID,
  because rows have no order of their own to fall back on.
* **The sort runs when the rows change, and not otherwise.** A
  transaction that changes no salary leaves `::by-pay` the
  [identical set](view-transactions.md#result-identity), so `::highest-paid` is
  not computed again.
* **The sort takes every row.** Each change to a row sorts all of
  them again, so the cost of an edit grows with the length of the
  list and not with the size of the page. An edit to a
  [window that the query keeps](#sorted-pages) costs the same at any
  length, though opening that window does not.
  [The comparison](datascript-benchmarks.md#sorting-in-the-caller)
  times the sort at 2,000 and at 20,000 rows, and
  [the window beside it](datascript-benchmarks.md#order-and-limit).

### A page of maps sorted this way comes from a second query { #paging }

A list usually shows more than its sort key. For a short list, the
rows of `::by-pay` can carry what is shown, such as the name beside
the salary. A [pull expression](#pulled-columns) in those rows would
build a map for every person and keep each one current, for a screen
that shows twenty. A query with an order pulls the page alone, and a
list sorted in a subscription can do the same with a second query.

The pattern for a long list is two queries. The first is the one
above: a sort key and an ID for every person, sorted and cut by a
subscription. The second pulls the maps of the IDs it is given, and
the component gives it the IDs of the page.

```cljs
(rf/reg-sub ::cards-of
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find [(pull ?e [:name :salary]) ...] :in $ [?e ...]
                :where [?e :name _]]))

(let [ids   (mapv second @(rf/subscribe [::highest-paid 0 20]))
      cards @(rf/subscribe [::cards-of ids])
      by-id (into {} (map (juxt :db/id identity)) cards)]
  (mapv by-id ids))
;; => [{:db/id 102 :name "Eli" :salary 120000} {:db/id 101 :name "Maya" :salary 99000}]
```

The IDs are a [collection input](query-inputs.md#collection-inputs), and
the [collection form](query-forms.md#find-forms) returns the maps as a
vector. That vector has no order, so the last lines put the maps in
the order of the page. The pattern `[?e :name _]` gives the query its
`:where`, and passes each ID that still has a name.

Only the maps of the page are pulled, and they are kept current. A
change to a fact that one of them shows replaces that map. A change to
anyone off the page leaves the vector identical. When the page turns,
the component subscribes with other IDs. That is another subscription
vector and so [another live query](#lifetime), and the query of the
old page is released with its last subscriber.

**The second query removes the cost of the maps and leaves the cost
of the sort.** The list of sort keys still has a row for every
person, and it is sorted again whenever one of those rows changes.
A list that is too long to sort on each change needs an order that a
query can keep: the application stores the key to sort by in an
attribute, and a query [orders by it](#sorted-pages).

## What the application is responsible for { #in-an-application }

An application has three duties: to install the wrapped adapter, to
replace the database value in app-db from its event handlers, and to
release each subscription it takes. Building, advancing and releasing
the views is then the library's work.

**Startup.** The adapter passes through `live/adapter` on its way to
`rf/init!`, as [above](#adapter).

**Event handlers.** A handler computes the next database value with
`d/db-with` and stores it at the path the subscriptions read. For
example, the benchmark's handler applies a transaction to the database
at `:team`.

```cljs
(rf/reg-event ::move (fn [{:keys [db]} [_ tx]] {:db (update db :team d/db-with tx)}))
```

That is all a handler does for the subscriptions. A subscription
handler never writes to app-db, and a live query has no need to,
because its view lives with the reaction.

**Subscribing and unsubscribing.** Each programmatic `rf/subscribe` is
matched by one `rf/unsubscribe`. Removing a watch does not
unsubscribe. A component takes and releases its subscriptions through
the usual lifecycle of its adapter. The integration checks run on the
plain-atom adapter in ClojureScript, so unmount behaviour under
another adapter is for the application to verify.

**Dependent subscriptions.** An ordinary subscription can take a live
query as its input. It holds that input until it is disposed itself,
so the live query outlives its own direct subscribers. For example,
`::headcount` counts the rows of `::members`, a live query registered
in the same way as `::earners`.

```cljs
(rf/reg-sub ::headcount
  {:inputs [[::members]]}
  (fn [[members] _] (count members)))
```

**Single answers.** `rf/subscribe-once` reads a subscription once, and
`rf/compute-sub` computes one against an app-db value that the caller
supplies. Neither leaves a live query behind.

**Dispatch.** The two-subscriber example uses `rf/dispatch-sync` so
that the read which follows it is deterministic. An application uses
ordinary dispatch for events from the user interface.

## Database values in app-db are opaque { #database-values-in-app-db }

A database value in app-db is not plain data. It holds references to
private typed arrays, so a printed app-db or a JSON copy of it can't
be turned back into a database. Persistence and server rendering go
through [`d/snapshot` and `d/restore`](values.md#save-and-restore),
which carry the stored facts and the definitions of the database's
views.

Undo is done by keeping the earlier database value. The integration
project stores the current database and the previous one side by side,
and its undo event puts the previous one back. A live query then
rebuilds, as [above](#missed-edits).

Live queries are not part of what is kept. Neither undo nor a restored
snapshot brings back a live query that was released. Earlier database
values and result rows that the application still holds stay in
memory for as long as it holds them.

A database value or a query result can also reach a re-frame2 trace.
The integration project classifies the app-db path that holds both
database values as sensitive. It also marks the edit batch on the pay
event and the output of the live-query subscriptions, which is what
`{:sensitive [[]]}` does in the registration of `::earners`. These
declarations affect trace projection only. Subscription arguments can
still appear in traces, and the handlers still receive the data.
re-frame2's
[guidance on trace classification](https://github.com/day8/re-frame2/blob/a76a8945390131f82093c926c37f70f356d59feb/docs/core/how-to/keep-secrets-out-of-traces.md)
covers what to review before connecting a sink or exporting a trace.
