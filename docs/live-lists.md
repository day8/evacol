# Sorted lists and pages in a live query

The query of a [live query](re-frame2.md) can
[order its rows and return a window of them](query-order.md#order-and-limit).
The subscription's value is then a vector in order, which a list
component renders as it is. **Keeping a page current costs little,
and opening one costs the work of the whole list**, so a screen that
moves between pages wants one longer window or a fresh query, and not
a live query for each page.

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
with a keyword written `::ranked` here typed `::team/ranked`.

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

## A live query can return a sorted page { #sorted-pages }

With `:order-by`, `:limit` or `:offset` in its query, a live query
keeps a window current as a
[view with an order](view-windows.md#windows) does. The vector holds
rows, or what the [form of `:find`](live-results.md#forms) makes of
each row: with `:keys` it is a vector of maps, which is what a list
component wants. A limit and an offset written as `:in` variables
make the page an argument of the subscription. The integration
project registers the best-paid people, a page at a time.

```cljs
;; The best-paid people as maps, a page at a time.
(rf/reg-sub ::ranked
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?pay (pull ?e [:name]) :keys pay person
                ;; The size of the page and its offset are arguments.
                :in $ ?size ?from
                :where [?e :salary ?pay]
                :order-by [?pay :desc] :limit ?size :offset ?from]))

;; Two pages of one person each: the first, and the one after it.
(def first-page (rf/subscribe [::ranked 1 0] opts))
(def second-page (rf/subscribe [::ranked 1 1] opts))

@first-page
;; => [{:pay 120000 :person {:db/id 102 :name "Eli"}}]
@second-page
;; => [{:pay 99000 :person {:db/id 101 :name "Maya"}}]
```

An edit that changes nothing on the page leaves the value identical,
so the component does not render again, and an edit to one person on
the page replaces that person's map and keeps the others. An edit
that moves a person onto the page puts the map in at its place and
drops the last one. Only the people on the page are pulled, however
long the list is.

Below, Maya is given $100,000. She is the whole of the second page,
and the first page is not touched. Maya keeps that salary in every
example that follows.

```cljs
;; The value of the first page before the event.
(def shown @first-page)

;; Maya is given $100,000. She is on the second page alone.
(rf/dispatch-sync [::pay {:edits [[101 100000]]}] opts)

(identical? shown @first-page) ;; => true
@second-page
;; => [{:pay 100000 :person {:db/id 101 :name "Maya"}}]
```

## Each page is a live query of its own, built from every row { #opening-a-page }

Keeping a page current and opening a page are two costs, and only the
first is small. Each subscription vector is its own reaction, so a
page at another offset is another live query, and a live query starts
with a build: it finds every row of its query and puts them in order,
since any of those rows may later move into its page. The page is
short, and the work of opening it is the work of the whole list. Once
it is open, an edit reaches the page at a cost that does not grow with
the list. The reference gives
[both costs at 2,000 and at 20,000 people](live-cost.md#page-costs).

A screen that stays on one page is well served by a live query for
that page. A screen that moves between pages should not open a live
query for each, and has two ways not to.

**Keep one window that is longer than a page, and cut the page from
it.** One live query with a limit of several pages is opened once. A
second subscription takes it as its input, named under `:inputs`, and
returns the part to show, so moving to another page builds nothing.
The integration project registers one beside `::ranked`.

```cljs
;; A window of 400 rows is the input, and the page is cut from it.
(rf/reg-sub ::ranked-page
  {:inputs [[::ranked 400 0]] :sensitive [[]]}
  (fn [[ranked] [_ size from]]
    (let [end (count ranked)]
      (subvec ranked (min from end) (min (+ from size) end)))))

;; The second page of one person, with no live query of its own.
@(rf/subscribe [::ranked-page 1 1] opts)
;; => [{:pay 100000 :person {:db/id 101 :name "Maya"}}]
```

A map that stays in the window is the object it was, so a component
that renders one line does no more work than it does for a page that
the query cut. The window pulls every person in it, 400 here, where a
live query for one page pulls that page alone. Its length is
therefore a choice: long enough for the pages a user is likely to
reach. A page that starts past the end of the window is empty. The
same subscription serves a screen that shows many pages of one list
at once, where a live query for each page would keep all the rows in
order once for each.

**For a list that is paged through quickly, run a fresh query for
each page.** A page that is on screen for a moment gains little from
being kept current, and a fresh query for it costs less than opening
a live one. A handler that calls `d/q` on the database value with the
limit and the offset is such a query. It runs again whenever app-db
changes while its page is on screen, so it suits a page that is soon
left or a list that seldom changes.

## An order that a query cannot give is sorted in a subscription { #ordering }

[`:order-by`](query-order.md#order-terms) orders rows by values of
`:find`, compared in [one fixed order](queries.md#order-of-values).
That covers a list by salary, or by a name as it is stored. It does
not cover an order by a computed key, an order of names that ignores
case, or the order of a language. A screen that needs one of those
sorts the result where it is used. In re-frame2 that place is a
subscription. A live query with no order keeps the rows current, and
an ordinary subscription that takes the live query as its input sorts
the rows and takes the part to show.

The rows carry the sort key. In the integration project, `::by-pay`
is a row of salary and ID for each person. `::highest-paid` sorts
those rows and takes a page of them. Its arguments are the offset and
then the size, where those of `::ranked` are the size and then the
offset. Its comparator is a simple one, which `::ranked` leaves to
the query. The pattern is the same for any comparator.

```cljs
;; A live query with no order: a salary and an ID for each person.
(rf/reg-sub ::by-pay
  {:sensitive [[]]}
  (live/query [::team :current] '[:find ?pay ?e :where [?e :salary ?pay]]))

;; The comparator: the highest salary first, and a tie settled by ID.
(defn- highest-first [[pay id] [other-pay other-id]]
  (if (= pay other-pay) (compare id other-id) (compare other-pay pay)))

;; An ordinary subscription sorts those rows and takes a page of them.
(rf/reg-sub ::highest-paid
  {:inputs [[::by-pay]] :sensitive [[]]}
  (fn [[rows] [_ offset size]]
    (into [] (comp (drop offset) (take size)) (sort highest-first rows))))

;; A page of 20 from the start of the list.
@(rf/subscribe [::highest-paid 0 20] opts)
;; => [[120000 102] [100000 101]]
```

Three things follow from sorting in a subscription.

* **The order is the program's.** The comparator is ordinary code. It
  can sort by several keys, by a computed value or by the rules of a
  language. It should settle every tie, as this one does by ID,
  because rows have no order of their own to fall back on.
* **The sort runs when the rows change, and not otherwise.** An event
  that changes no salary leaves `::by-pay` the
  [identical set](live-results.md#form-identity), so `::highest-paid`
  is not computed again.
* **The sort takes every row.** Each change to a row sorts all of
  them again, so the cost of an edit grows with the length of the
  list and not with the size of the page. An edit to a
  [window that the query keeps](#sorted-pages) costs the same at any
  length, though opening that window does not.
  [The comparison](datascript-benchmarks.md#sorting-in-the-caller)
  times the sort at 2,000 and at 20,000 rows, and
  [the window beside it](datascript-benchmarks.md#order-and-limit).

## A page of maps sorted this way comes from a second query { #paging }

A list usually shows more than its sort key. For a short list, the
rows of `::by-pay` can carry what is shown, such as the name beside
the salary. A [pull expression](live-results.md#pulled-columns) in
those rows would build a map for every person and keep each one
current, for a screen that shows twenty. A query with an order pulls
the page alone, and a list sorted in a subscription can do the same
with a second query.

The pattern for a long list is two queries. The first is `::by-pay`
with `::highest-paid`: a sort key and an ID for every person, sorted
and cut by a subscription. The second pulls the maps of the IDs it is
given, and the component gives it the IDs of the page.

```cljs
;; The maps of the IDs it is given, which are a collection input.
(rf/reg-sub ::cards-of
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find [(pull ?e [:name :salary]) ...] :in $ [?e ...]
                :where [?e :name _]]))

;; The IDs of the page, the maps of those IDs, and the maps in page order.
(let [ids   (mapv second @(rf/subscribe [::highest-paid 0 20] opts))
      cards @(rf/subscribe [::cards-of ids] opts)
      by-id (into {} (map (juxt :db/id identity)) cards)]
  (mapv by-id ids))
;; => [{:db/id 102 :name "Eli" :salary 120000} {:db/id 101 :name "Maya" :salary 100000}]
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
vector and so [another live query](re-frame2.md#sharing), and the
query of the old page is released with its last subscriber.

**The second query removes the cost of the maps and leaves the cost
of the sort.** The list of sort keys still has a row for every
person, and it is sorted again whenever one of those rows changes.
A list that is too long to sort on each change needs an order that a
query can keep: the application stores the key to sort by in an
attribute, and a query [orders by it](#sorted-pages).
