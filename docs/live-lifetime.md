# The lifetime of a live query: when its view is built, shared and released

The view of a [live query](re-frame2.md) belongs to a reaction and
not to the database, so the reaction decides who shares the view and
how long it lives. **The first read builds the view, every subscriber
of the same subscription vector in one frame shares it, each new
database value advances it, and the last subscriber to leave releases
it.** The application's part is to give back each subscription it
takes.

The examples are the registrations of the
[integration project](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs),
in its namespace `example.team`. That project has its own database of
two employees, separate from the three used on the other pages: Maya,
ID 101, on $99,000 and Eli, ID 102, on $120,000. Its `::start` event
stores the database in app-db at `[::team :current]`, and `::pay`
replaces it with the result of `d/db-with`. Each read is made in
`frame`, one running instance of the application. The code needs
re-frame2, so the documentation checker does not run it. It runs in
[a REPL in the integration project](testing.md#integration-repl),
where the keywords written `::earners` and `::team` here are
`::team/earners` and `::team/team`.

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
```

## Lifetime and sharing follow the reaction { #lifetime }

A **frame** holds one running instance of an application: its app-db
and its cache of subscriptions. Within a frame, re-frame2 keeps one
reaction for each distinct subscription vector, however many
components subscribe to it. A live query belongs to that reaction.

* **Shared.** Subscribers in the same frame with the same subscription
  vector share one reaction, one view and one result. A different
  argument or a different frame means a different reaction with its
  own view.
* **Kept out of the database.** The view is not written into the
  database value or into app-db. `d/snapshot` of the database lists no
  definition for it.

The subscription `::earners` is the IDs of everyone who earns at
least a given amount. Below, two subscribers in `frame` and one in a
second frame ask for the same subscription vector.

```cljs
(rf/reg-sub ::earners
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

(def a (rf/subscribe [::earners 100000] opts))
(def b (rf/subscribe [::earners 100000] opts))

(def other (rf/make-frame {:initial-events [[::start]]}))
(def c (rf/subscribe [::earners 100000] {:frame other}))

(identical? a b) ;; => true
(identical? a c) ;; => false
```

## The first read builds the view, and a new database value advances it { #built-and-advanced }

* **Built on first read.** The first evaluation of the handler builds
  the view from the facts in the database at that moment. With the
  plain-atom adapter, that is the first dereference or the first
  watch. Until then `live/status` returns `nil`.
* **Advanced on change.** When the handler is next given a different
  database value, the view is advanced by the changes that separate
  the two databases. An event that changed nothing the query reads
  [costs the live query very little](live-cost.md#event-cost).
* **Stable when unchanged.** When an advance leaves the result as it
  was, subscribers receive the same object as before, and a watch on
  the reaction is not notified.

Below, the first event gives Eli $125,000. He passed the threshold
before the raise and passes it after.

```cljs
(live/status a) ;; => nil
(def before @a)

before ;; => #{[102]}
(select-keys (live/status b) [:builds :advances])
;; => {:builds 1 :advances 0}

(rf/dispatch-sync [::pay {:edits [[102 125000]]}] opts)

(identical? before @a) ;; => true
(select-keys (live/status a) [:builds :advances])
;; => {:builds 1 :advances 1}
```

An advance is not the same as a changed result. `:advances` is 1,
because a salary changed and the view had to process the change. The
result is the same object, so a watch would receive nothing. The
[lifecycle check](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
puts a watch on a subscription and raises Maya's salary twice, to
$100,000 and then to $110,000. The view advances twice and the watch
is notified once, for the raise that changed the result.

The second event gives Maya $105,000, in `frame` alone. The frame
`other` has an app-db of its own, and its live query a result of its
own.

```cljs
(rf/dispatch-sync [::pay {:edits [[101 105000]]}] opts)

@b ;; => #{[101] [102]}
@c ;; => #{[102]}
```

## The last subscriber to leave releases the view { #in-an-application }

When the last subscriber unsubscribes, re-frame2 disposes of the
reaction and the view is released. A later subscriber gets a new
reaction, which builds a new view from the facts current at that
time. The view is also released if the query throws while the view
is being built or advanced.

**The application matches each programmatic `rf/subscribe` with one
`rf/unsubscribe`.** Removing a watch does not unsubscribe. A component
takes and releases its subscriptions through the usual lifecycle of
its adapter. The integration checks run on the plain-atom adapter in
ClojureScript, so unmount behaviour under another adapter is for the
application to verify.

```cljs
(rf/unsubscribe a)
(some? (live/status b)) ;; => true

(rf/unsubscribe b)
(live/status b) ;; => nil

(def again (rf/subscribe [::earners 100000] opts))

(identical? again b) ;; => false
@again ;; => #{[101] [102]}
(select-keys (live/status again) [:builds :advances])
;; => {:builds 1 :advances 0}
```

The first `rf/unsubscribe` leaves one subscriber, and the view stays.
The second disposes of the reaction and releases the view. The
subscriber that comes afterwards is given another reaction, whose
first read builds a view from the database as the two raises left it.

**A dependent subscription holds its input.** An ordinary subscription
can take a live query as its input. It holds that input until it is
disposed itself, so the live query outlives its own direct
subscribers. For example, `::headcount` counts the rows of
`::members`, a live query of the engineers who earn at least $100,000
that is registered in the same way as `::earners`.

```cljs
(rf/reg-sub ::headcount
  {:inputs [[::members]]}
  (fn [[members] _] (count members)))

(def members (rf/subscribe [::members] opts))
(def total (rf/subscribe [::headcount] opts))

@total ;; => 2

(rf/unsubscribe members)
(some? (live/status members)) ;; => true

(rf/unsubscribe total)
(live/status members) ;; => nil
```

**A single answer leaves nothing behind.** `rf/subscribe-once` reads a
subscription once, and `rf/compute-sub` computes one against an
app-db value that the caller supplies. Neither leaves a live query
behind.

## A reader that misses edits catches up, or builds again { #missed-edits }

A live query advances from the database value it last read to the one
it is given next. When one transaction separates the two, the view
receives that transaction's changes whole. When several separate
them, EvaCol adds their changes together and advances the view once.
Changes that cancel disappear, so a raise followed by its reversal
leaves nothing to process, and no intermediate result is produced.

A reader falls behind when nothing evaluates the handler between
transactions. With a watch on the reaction, the plain-atom adapter
evaluates it on every change. Without a watch, evaluation waits for
the next read, and several database values can pass in the meantime.

Below, two events pass before `again` is read. `:last-batches` in the
status map is the number of transactions that the most recent advance
covered.

```cljs
(rf/dispatch-sync [::pay {:edits [[101 95000]]}] opts)
(rf/dispatch-sync [::pay {:edits [[101 96000]]}] opts)

@again ;; => #{[102]}
(select-keys (live/status again) [:builds :advances :last-batches])
;; => {:builds 1 :advances 1 :last-batches 2}
```

The changes are added together only [up to a limit](live-cost.md#catch-up-limits).
Past it, the next read builds the view again from the database it is
given. The same happens when no chain of transactions leads from the
database last read to the new one, as after an undo, a `d/restore` or
a switch to an unrelated branch. The limit bounds an optimisation,
not correctness. The result is right at any gap, and a view that is
built again with a result equal to the previous one still hands
subscribers the previous object.

## Database values in app-db are opaque { #database-values-in-app-db }

A database value in app-db is not plain data. It holds references to
private typed arrays, so a printed app-db or a JSON copy of it can't
be turned back into a database. Persistence and server rendering go
through [`d/snapshot` and `d/restore`](values.md#save-and-restore),
which carry the stored facts and the definitions of the database's
views.

Undo is done by keeping the earlier database value. The integration
project stores the current database and the previous one side by side,
and its `::undo` event puts the previous one back. No transaction
leads from the current database to the previous one, so a live query
then builds its view again. Below, the undo takes Maya from $96,000
back to $95,000, which leaves the result as it was.

```cljs
(def held @again)

(rf/dispatch-sync [::undo] opts)

(identical? held @again) ;; => true
(select-keys (live/status again) [:builds :advances])
;; => {:builds 2 :advances 1}
```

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
