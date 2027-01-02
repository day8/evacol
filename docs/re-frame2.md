# Live queries in re-frame2: a subscription that owns a view

A **live query** is a [materialised view](views.md) that belongs to a
re-frame2 subscription and not to the database. The query's result is
the subscription's value. The view is built when the subscription is
first read, it is brought up to date when the database value held in
application state is replaced, and it is released when the last
subscriber leaves. Nothing is written into the database value.

In [re-frame2](https://github.com/day8/re-frame2), **app-db** is the
application's state, an **event** replaces it with its next value, and
a **subscription** is a named value computed from it, which a
component reads while it is on screen. With a live query, app-db holds
a [database value](values.md#database-values), and an event handler
only stores the next one. **The subscription then follows the facts
that the event's transaction changed, and the query is not run
again.** No handler and no component works out which rows to add or
remove.

re-frame2 is optional. Everything in `evacol.core` runs in
plain ClojureScript, and the library does not depend on re-frame2.
The namespace `evacol.live` adds live queries through
three functions, `live/adapter`, `live/query` and `live/status`.
[Choosing between `d/q`, a view and a live query](view-reference.md#choosing)
compares the three ways to get a result.

The examples are the registrations of the
[integration project](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs),
written in its namespace `example.team`. That project has its own
database of two employees, separate from the three used on the other
pages: Maya, ID 101, on $99,000 and Eli, ID 102, on $120,000. Its
`::start` event stores the database in app-db at `[::team :current]`,
and `::pay` replaces it with the result of `d/db-with`.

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
```

## `live/adapter` ties a view's lifetime to a reaction { #adapter }

An **adapter** connects re-frame2 to the library that draws the user
interface, and `rf/init!` installs one when the application starts.
The adapter creates each **reaction**, the container that holds a
subscription's current value. `rf/subscribe` returns the reaction, and
a component dereferences it to read the value.

`(live/adapter adapter)` returns an adapter that does one more thing.
When it creates a reaction, it gives the reaction a private place to
keep one live query, and it registers a callback that releases the
live query when re-frame2 disposes of the reaction, as it does when
the last subscriber leaves. The application installs the wrapped
adapter in place of the original, once, at startup. The reference says
[what `live/adapter` asks of an adapter and which reactions it manages](live-cost.md#adapter-rules).

A **frame** is one running instance of the application, with an
app-db of its own, and it is made after the adapter is installed.
re-frame2 has no default frame. A call made where no frame is
established raises `:rf.error/no-frame-context`, and none is
established at the top level of a namespace or at a REPL, so each
`rf/subscribe` and `rf/dispatch-sync` on these pages is given `opts`,
which names the frame. A component under a frame boundary, and the
body of `rf/with-frame`, have a frame established, and there the call
with one argument is ordinary re-frame2.

The examples wrap re-frame2's plain-atom adapter, from the namespace
`re-frame.substrate.plain-atom`, which needs no user interface.

```cljs
;; The wrapped adapter is installed once, when the application starts.
(rf/init! (live/adapter plain/adapter))

;; The frame, started with the event ::start. opts names it in each call.
(def frame (rf/make-frame {:initial-events [[::start]]}))
(def opts {:frame frame})
```

## `live/query` makes a query a subscription handler { #live-query }

`(live/query path query)` returns a handler for `rf/reg-sub`. `path`
is a vector that locates the database value inside app-db, as `get-in`
would. `query` is a query vector in the
[grammar that `d/q` accepts](queries.md#query-shape), and the
subscription's value is what `d/q` returns for it.

A **subscription vector** is a subscription's ID followed by any
arguments, such as `[::earners 100000]`. The arguments become the
query's [inputs](query-inputs.md#inputs). They are matched in order to
the bindings that follow `$` in `:in`, and there must be exactly as
many arguments as bindings. A query with no `:in` takes a subscription
vector that holds the ID alone.

For example, the integration project registers a subscription for the
IDs of everyone who earns at least a given amount.

```cljs
;; A subscription for the ID of everyone who earns at least ?minimum.
(rf/reg-sub ::earners
  {:sensitive [[]]}
  ;; The path of the database value in app-db, and then the query.
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))
```

The database value is at `[::team :current]` in app-db. The
subscription vector `[::earners 100000]` binds `?minimum` to `100000`.
The option `{:sensitive [[]]}` is re-frame2's and not the live
query's: it keeps the subscription's value
[out of traces](live-cost.md#database-values-in-app-db).

Without the wrapped adapter, a subscription made with `live/query`
still has the right value. Its handler then runs a fresh query each
time re-frame2 runs it, and no view is kept.

## The first read builds the view, and each event advances it { #events }

`rf/subscribe` takes a subscription vector and the frame and returns
the reaction, and `@` reads the reaction's value. The first read
builds the view from the facts in the database at that moment.

```cljs
;; ?minimum is 100000. The first read builds the view.
(def earners (rf/subscribe [::earners 100000] opts))

@earners ;; => #{[102]}
```

Only Eli earns $100,000 or more.

An event handler computes the next database value with `d/db-with`
and stores it at the path that the subscriptions read. For example,
the handler of the integration project's
[benchmark](https://github.com/day8/evacol/blob/main/integration/src/example/fanout.cljs)
applies a transaction to the database, which that project keeps at
`:team`.

```cljs
;; The handler applies a transaction and stores the database that results.
(rf/reg-event ::move (fn [{:keys [db]} [_ tx]] {:db (update db :team d/db-with tx)}))
```

That is all a handler does for the subscriptions. A subscription
handler never writes to app-db, and a live query has no need to,
because its view lives with the reaction. The `::pay` event of these
examples takes a batch of edits, each an ID and a salary, and stores
what the function below returns. The function keeps the database it
replaced beside the new one, which is how the project
[undoes an edit](live-lifetime.md#missed-edits).

```cljs
;; The next app-db for a batch of edits, each an ID and a salary.
(defn- apply-pay [db edits]
  (let [current (get-in db [::team :current])
        tx (mapv (fn [[id salary]] {:db/id id :salary salary}) edits)
        updated (d/db-with current tx)]
    ;; Edits that change nothing leave app-db as it was.
    (if (identical? updated current)
      db
      (assoc db ::team {:current updated :previous current}))))
```

When the subscription's handler is next given a different database
value, the view is **advanced**: it is brought up to date by the
changes that separate the two databases, as
[a transaction brings a view in the database up to date](views.md#database-value).
`(live/status reaction)` returns counts of the work done for a
reaction. `:builds` is the number of times its view was built from the
facts, and `:advances` is the number of times the view was advanced.

```cljs
;; Maya is given $105,000, which takes her past the threshold.
(rf/dispatch-sync [::pay {:edits [[101 105000]]}] opts)

@earners ;; => #{[101] [102]}
(select-keys (live/status earners) [:builds :advances])
;; => {:builds 1 :advances 1}
```

The event gave Maya $105,000, and the next read has her row. The view
was built once, by the first read, and the raise advanced it. The
examples use `rf/dispatch-sync` so that the read which follows an
event is deterministic. An application uses ordinary dispatch for
events from the user interface.

## Subscribers of one subscription vector share one result { #sharing }

Within a frame, re-frame2 keeps one reaction for each distinct
subscription vector, however many components subscribe to it. A live
query belongs to that reaction. Subscribers with the same query and
the same arguments are therefore given one reaction, one view and one
result, and a subscription vector with another argument is a separate
live query with a result of its own.

```cljs
;; A second subscriber to the same vector, and one with another argument.
(def again (rf/subscribe [::earners 100000] opts))
(def high  (rf/subscribe [::earners 110000] opts))

;; The same vector gives the same reaction, and nothing more is built.
(identical? earners again) ;; => true
(select-keys (live/status again) [:builds :advances])
;; => {:builds 1 :advances 1}

;; Another argument is another live query, with a view of its own.
@high ;; => #{[102]}
(select-keys (live/status high) [:builds :advances])
;; => {:builds 1 :advances 0}
```

The second subscriber was given the reaction of the first, and nothing
was built for it. `[::earners 110000]` has a view of its own, which
its first read built from the database as the raise left it. Maya's
$105,000 does not pass that threshold, so its result is Eli alone.
