# Forms, rules and pull expressions in a live query

The query of a [live query](re-frame2.md) is written as any query is.
It can ask for a [form of `:find`](query-forms.md#find-forms), call
[rules](query-rules.md#rules) and hold a
[pull expression](query-pull.md#pull-in-find). The subscription's
value is then one value, one row, a vector or rows of maps, as `d/q`
would return it. **The view behind the subscription keeps that value
current, and a component is given a new object only for the part that
changed.**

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
with a keyword written `::earner-count` here typed `::team/earner-count`.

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

## A live query gives the form that `:find` asks for { #forms }

The query can be written in any
[form of `:find`](query-forms.md#find-forms). The subscription's value
then has the form that `d/q` returns for it: a vector of values for
the collection form, one row for the tuple form, one value for the
scalar form, and maps where the query has `:keys`, `:strs` or
`:syms`. A component that wants a number subscribes to a number and
has no row to take apart.

```cljs
;; The scalar form: the number of people who earn at least ?minimum.
(rf/reg-sub ::earner-count
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (count ?e) . :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

@(rf/subscribe [::earner-count 100000] opts)  ;; => 1
@(rf/subscribe [::earner-count 1000000] opts) ;; => nil
```

A count of nothing [has no row](query-forms.md#find-forms), so the second
subscription is `nil`, and a component that shows it writes
`(or n 0)`.

The value is made from the rows that a fresh query finds. Where a
form leaves a choice open, which is the order of a collection and the
row to show among several, the subscription's choice can differ from
a fresh query's. A query [with an order](live-lists.md#sorted-pages)
leaves neither choice open. Its collection is in the order of the
query, and its tuple or scalar is the first row of that order.

## The value shown keeps its identity where its rows do { #form-identity }

The value keeps its identity as
[a view's does](view-forms.md#form-identity). When an event changes
no row of the result, the subscription's value is the object it was,
and no component that reads it has anything to do.

* **Rows as maps**, under `:keys`, `:strs` or `:syms`, are a new set
  when a row changes, and the map of each row that stayed is the same
  object.
* **A collection** is a new vector when a row changes, and each value
  in it that stayed is the same object.
* **A tuple or a scalar** goes on showing its row while that row is
  in the result. A row of plain values that changes is another row,
  so when a value in the row shown changes, any row that qualifies may
  be shown next. A row with a [pulled map](#pulled-columns) is
  another row only when its entity or a plain value beside the map
  changes, so it goes on showing the same entity as the map changes.

## Rules reach a live query as an argument { #rules }

A query that calls [rules](query-rules.md#rules) takes them as the input
`%`, and the inputs of a live query are the arguments of its
subscription vector. A component should not have to carry the rules
in every `subscribe`, so the registered handler adds them. The
function that `live/query` returns takes app-db and a subscription
vector, and a handler that calls it with the rules appended keeps the
subscription vector short.

```cljs
;; Two rules: an engineer, and a person paid at least ?minimum.
(def rules
  '[[(engineer ?e) [?e :dept :engineering]]
    [(well-paid ?e ?minimum) [?e :salary ?pay] [(>= ?pay ?minimum)]]])

;; The live query takes the rules as its last input, %.
(def well-paid-engineers
  (live/query [::team :current]
              '[:find [?name ...] :in $ ?minimum %
                :where (engineer ?e) (well-paid ?e ?minimum) [?e :name ?name]]))

;; The handler appends the rules, so a subscription vector has none.
(rf/reg-sub ::well-paid-engineers
  {:sensitive [[]]}
  (fn [app-db subscription] (well-paid-engineers app-db (conj subscription rules))))

@(rf/subscribe [::well-paid-engineers 100000] opts) ;; => ["Eli"]
```

One set of rules in a `def` serves every subscription that calls
them, and a change to a rule changes them all. Each call is replaced
by the clauses of its rule when the live query is first read, so the
subscription is maintained as the query written out would be: an
edit to a salary costs it what it costs
[any live query](live-cost.md#event-cost) that reads salaries.

A handler written this way gives the live query a new vector each
time re-frame2 runs it. The live query compares the arguments in it
with the ones it holds and keeps its view when they are equal. `rules`
is the same object each time, so the comparison ends at a glance. A
subscription vector that reaches `live/query` as re-frame2 passed it
is the same object every time, and its arguments are
[compared once](live-cost.md#event-cost).

A handler can call several functions that `live/query` returned, and
only the first call is kept current. The reference gives
[the rule](live-cost.md#handler-rules).

## A live query can return maps { #pulled-columns }

The query of a live query can hold a
[pull expression](query-pull.md#pull-in-find) in `:find`. The
subscription's value is then a set of rows of maps, ready for a
component to show, and the reaction keeps the maps current as a
[view with a pulled column](view-pull.md#pulled-columns) does. The
integration project registers a subscription for a card of everyone
who earns at least a given amount.

```cljs
;; A card, as a pulled map, for everyone who earns at least ?minimum.
(rf/reg-sub ::cards
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (pull ?e [:name :salary]) :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

(def cards (rf/subscribe [::cards 100000] opts))

@cards
;; => #{[{:db/id 102 :name "Eli" :salary 120000}]}
```

A query that returned `?e` alone would change only when someone
crossed the threshold, and a component that pulled each ID for itself
would have no cue to pull again after a raise. With the pull in the
query, the subscription has a new value whenever a fact inside one of
its maps changes. Below, Eli is given $125,000. He passed the
threshold before the raise and passes it after, and his map is new.

```cljs
;; Eli is given $125,000. He passes the threshold before and after.
(rf/dispatch-sync [::pay {:edits [[102 125000]]}] opts)

@cards
;; => #{[{:db/id 102 :name "Eli" :salary 125000}]}
```

A raise for Eli replaces Eli's row. Every other row is the same
object as before, so a component that is given one row and compares
it by identity does not render again. A change to a fact that neither
`:where` nor a pull read, such as an attribute that neither names and
no `*` covers, leaves the whole value identical and the reaction does
no work.

The pattern can follow references, as in
`(pull ?e [:name {:manager [:name]}])`. The subscription then also
changes when the manager's name does. A pattern can be an input, and
then each subscription vector with a different pattern is a separate
live query, as with any other argument.
