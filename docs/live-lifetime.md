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

;; The project's database: Maya and Eli, both engineers.
(defn initial-snapshot []
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 99000 :dept :engineering}
                  {:db/id 102 :name "Eli" :salary 120000 :dept :engineering}])))

;; The frame, started with the event ::start. opts names it in each call.
(def frame (rf/make-frame {:initial-events [[::start]]}))
(def opts {:frame frame})
```

## Sharing stops at the frame { #lifetime }

A **frame** holds one running instance of an application: its app-db
and its cache of subscriptions. The
[one reaction for each subscription vector](re-frame2.md#sharing) is
kept in that cache, so the same subscription vector in a second frame
is a second reaction, with a view of its own. The view is in neither
app-db nor the database value, and
[`d/snapshot` of the database](live-cost.md#database-values-in-app-db)
lists no definition for it.

The subscription `::earners` is the IDs of everyone who earns at
least a given amount. Below, two subscribers in `frame` and one in a
second frame ask for the same subscription vector.

```cljs
;; A subscription for the ID of everyone who earns at least ?minimum.
(rf/reg-sub ::earners
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

;; Two subscribers to one subscription vector, in one frame.
(def a (rf/subscribe [::earners 100000] opts))
(def b (rf/subscribe [::earners 100000] opts))

;; A second frame, and a subscriber to the same vector there.
(def other (rf/make-frame {:initial-events [[::start]]}))
(def c (rf/subscribe [::earners 100000] {:frame other}))

;; a and b are one reaction. c, in the other frame, is another.
(identical? a b) ;; => true
(identical? a c) ;; => false
```

## An advance is not a changed result { #built-and-advanced }

The view is
[built by the first read and advanced by each new database value](re-frame2.md#events).
With the plain-atom adapter the first read is the first dereference or
the first watch, and until then `live/status` returns `nil`. An event
that changed nothing the query reads
[costs the live query very little](live-cost.md#event-cost). **When an
advance leaves the result as it was, subscribers receive
[the same object](view-transactions.md#result-identity) as before, and
a watch on the reaction is not notified.**

Below, the first event gives Eli $125,000. He passed the threshold
before the raise and passes it after.

```cljs
;; Nothing has read the reaction yet, so it has no live query.
(live/status a) ;; => nil
;; The first read builds the view.
(def before @a)

before ;; => #{[102]}
(select-keys (live/status b) [:builds :advances])
;; => {:builds 1 :advances 0}

;; Eli is given $125,000, which changes no row of the result.
(rf/dispatch-sync [::pay {:edits [[102 125000]]}] opts)

;; The view advanced, and the result is the object it was.
(identical? before @a) ;; => true
(select-keys (live/status a) [:builds :advances])
;; => {:builds 1 :advances 1}
```

`:advances` is 1, because a salary changed and the view had to
process the change. The result is the same object, so a watch would
receive nothing. The
[lifecycle check](https://github.com/day8/evacol/blob/main/integration/src/example/lifecycle.cljs)
puts a watch on a subscription and raises Maya's salary twice, to
$100,000 and then to $110,000. The view advances twice and the watch
is notified once, for the raise that changed the result.

The frame bounds an event as it bounds sharing. The second event
gives Maya $105,000, in `frame` alone. The frame `other` has an app-db
of its own, and its live query a result of its own.

```cljs
;; Maya is given $105,000, in frame alone.
(rf/dispatch-sync [::pay {:edits [[101 105000]]}] opts)

;; b is in frame and has her row. c is in the other frame.
@b ;; => #{[101] [102]}
@c ;; => #{[102]}
```

## The last subscriber to leave releases the view { #in-an-application }

When the last subscriber unsubscribes, or when the frame itself is
destroyed with `rf/destroy-frame!`, re-frame2 disposes of the
reaction and the view is released. A later subscriber gets a new
reaction, which builds a new view from the facts current at that
time. The view is also released if the query throws while the view
is being built or advanced.

**The application matches each programmatic `rf/subscribe` with one
`rf/unsubscribe`.** Removing a watch does not unsubscribe. A component
takes and releases its subscriptions through the usual lifecycle of
its adapter, which is
[for the application to verify](live-cost.md#checked).

```cljs
;; One subscriber leaves, and the view stays for the other.
(rf/unsubscribe a)
(some? (live/status b)) ;; => true

;; The last subscriber leaves, and the view is released.
(rf/unsubscribe b)
(live/status b) ;; => nil

;; A later subscriber is given a new reaction, which builds a new view.
(def again (rf/subscribe [::earners 100000] opts))

(identical? again b) ;; => false
@again ;; => #{[101] [102]}
(select-keys (live/status again) [:builds :advances])
;; => {:builds 1 :advances 0}
```

The first `rf/unsubscribe` leaves one subscriber, and the view stays.
The second releases it. The subscriber that comes afterwards is given
another reaction, whose first read builds a view from the database as
the two raises left it.

**A dependent subscription holds its input.** An ordinary subscription
can take a live query as its input. It holds that input until it is
disposed itself, so the live query outlives its own direct
subscribers. For example, `::headcount` counts the rows of
`::members`, a live query of the engineers who earn at least $100,000
that is registered in the same way as `::earners`.

```cljs
;; An ordinary subscription whose input is the live query ::members.
(rf/reg-sub ::headcount
  {:inputs [[::members]]}
  (fn [[members] _] (count members)))

(def members (rf/subscribe [::members] opts))
(def total (rf/subscribe [::headcount] opts))

@total ;; => 2

;; The direct subscriber leaves, and ::headcount still holds its input.
(rf/unsubscribe members)
(some? (live/status members)) ;; => true

;; ::headcount is disposed, and the live query is released with it.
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

A reader falls behind when nothing runs the handler between
transactions. With a watch on the reaction, the plain-atom adapter
runs it on every change. Without a watch, the handler waits for the
next read, and several database values can pass in the meantime.

Below, two events pass before `again` is read. `:last-batches` in the
status map is the number of transactions that the most recent advance
covered.

```cljs
;; Two events pass with no read between them.
(rf/dispatch-sync [::pay {:edits [[101 95000]]}] opts)
(rf/dispatch-sync [::pay {:edits [[101 96000]]}] opts)

@again ;; => #{[102]}
;; One advance covered the two transactions.
(select-keys (live/status again) [:builds :advances :last-batches])
;; => {:builds 1 :advances 1 :last-batches 2}
```

The changes are added together only
[up to a limit](live-cost.md#catch-up-limits). Past it, the next read
builds the view again from the database it is given. The same happens
when no chain of transactions leads from the database last read to
the new one, as after an undo, a `d/restore` or a switch to an
unrelated branch. The limit bounds an optimisation, not correctness.
The result is right at any gap, and a view that is built again with a
result equal to the previous one still hands subscribers the previous
object.

Undo is such a case. The integration project stores the current
database and the previous one side by side, and its `::undo` event
puts the previous one back. Below, the undo takes Maya from $96,000
back to $95,000, which leaves the result as it was.

```cljs
;; The result before the undo.
(def held @again)

;; The undo puts the previous database back: Maya is on $95,000 again.
(rf/dispatch-sync [::undo] opts)

;; The view was built again, and subscribers keep the previous object.
(identical? held @again) ;; => true
(select-keys (live/status again) [:builds :advances])
;; => {:builds 2 :advances 1}
```
