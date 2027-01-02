# How a window is maintained: every row kept in order, and the window read again only when it can have changed

A view whose query has
[`:order-by`, `:limit` or `:offset`](query-order.md#order-and-limit) runs
its pipeline of steps unchanged. The clauses and the projection
produce the rows of the query as
[signed changes](differential.md#signed-changes), as for any view. One
more stage follows the projection. It keeps every row in order, and
the [window](view-windows.md#windows) it cuts from them is the result that
the view shows.

A transaction puts its changed rows into the order. It reads the
window again only when a changed row sorts at or before the end of the
window.

The examples use three employees and a view of the two best paid.

```clojure
(require '[evacol.core :as d])

;; Three employees, each with a name, a department and a salary.
(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The two best paid, in descending order of salary.
(def ranked
  (d/materialise db :best-paid
    '[:find ?pay ?name
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view ranked :best-paid) ;; => [[120000 "Maya"] [105000 "Nora"]]
```

## The stage keeps every row in order, and the window { #windows }

The stage keeps two things.

* **Every row, in order.** The rows after the window are kept because
  one of them moves in when a row of the window leaves, and the rows
  before an offset because they decide where the window starts.
* **The window**, as the vector that `d/view` returns.

The rows are held in **chunks**: sorted arrays of up to 256 rows,
under one list of the chunks in order. A row is found by a binary
search of the list and then of one chunk. A change copies the list and
the chunks it lands in, and shares every other chunk with the state
before it, so an earlier database keeps its rows and a transaction
copies a few hundred references. The stage holds one reference for
each row beyond what the projection already keeps.

[`d/explain`](differential.md#explain) reports the stage under
`:order`: the order terms under `:by`, the `:offset`, the `:limit`
when the query has one, and `:rows-in-order`, the number of rows the
stage keeps. `:rows` is the number of rows in the window.

```clojure
;; The stage keeps three rows in order, and the window holds two.
(:order (d/explain ranked :best-paid))
;; => {:by [[?pay :desc]] :limit 2 :offset 0 :rows-in-order 3}
(:rows (d/explain ranked :best-paid)) ;; => 2
```

## A transaction edits the order, then decides whether the window changed { #window-stage }

A transaction reaches the stage as the rows that entered and left the
projection. The stage does three things with them.

1. **It takes out each row that left and puts in each row that
   entered**, at the place the order gives it. When the change is one
   row in eight or more, the rows that stay and the rows that enter
   are sorted together instead, which reads every row once.
2. **It decides whether the window can have changed.** When the window
   is full and every changed row sorts after its last row, it cannot,
   and the stage stops. The result is the vector that was there.
3. **Otherwise it reads the window again from the chunks** and
   compares it with the window before, in one pass over the two. The
   rows found in one and not the other are the change that the view
   reports, and a row found in both stays the object it was.

A row has one place in the order, fixed by its own values, so a
window holds different rows whenever it holds them in a different
order. The stage never reports a row that only moved.

For example, two raises for Bob, each applied to `ranked`, end on
either side of the window's last row.

```clojure
;; A raise that leaves Bob below the last row of the window.
(def below (d/with ranked [{:db/id 102 :salary 99000}]))

(get-in below [:work :best-paid]) ;; => {:stage-deltas [0 2] :output-count 0}
(:view-changes below)             ;; => {}
(identical? (d/view ranked :best-paid)
            (d/view (:db-after below) :best-paid))
;; => true

;; A raise that puts Bob inside the window.
(def above (d/with ranked [{:db/id 102 :salary 110000}]))

(get-in above [:work :best-paid]) ;; => {:stage-deltas [0 2] :output-count 2}
(:view-changes above)
;; => {:best-paid {[110000 "Bob"] 1 [105000 "Nora"] -1}}
```

Both raises send the same two changes through the steps, and both
replace Bob's row among the rows in order. The first leaves him below
the window. The window is full and his row sorts after its last row,
so the stage stops there: the view reports nothing and its result is
the vector it was. The second puts his row inside the window, and
Nora's leaves.

## What a transaction costs the stage { #window-cost }

The cost of a transaction follows from the three things the stage
does. Each changed row costs a search and the copy of one chunk. A
change at or before the end of the window adds a pass over the window.
Nothing in the stage reads every row, unless the transaction changes
an eighth of them.

A window with no limit is the exception, because the window is then
every row from the offset on. Each transaction that changes the rows
reads all of them and builds a new vector.
[Measured costs](measurements.md#window-maintenance) records what that
costs at three sizes, beside a window of 20 rows and a view with no
order.

## With a pulled column, only the entities of the window are pulled { #window-pull }

With a [pulled column](maintain-pull.md#pulled-columns), the stage
that pulls follows the stage that keeps the order. It receives the
window as rows of IDs, and the rows that entered and left the window,
so it pulls and keeps the entities of the window alone. An edit to an
entity below the window pulls nothing, and the view reports
[`:entities-pulled`](maintain-pull.md#pull-stage) as `0` for it.
The one thing it does for a row outside the window is to test, as the
row enters the result, that each pulled position holds
[an entity ID](view-reference.md#pulled-column-limits). That reads the row and pulls
nothing.

For example, the view below shows the two best paid as maps. The stage
that keeps the order holds three rows, and the stage that pulls holds
a map for the two entities of the window. Bob is below the window. A
new name for him advances the view, because the pattern reads `:name`,
and pulls nothing.

```clojure
;; The two best paid, with a map for each.
(def top-two
  (d/materialise db :top-cards
    '[:find ?pay (pull ?e [:name])
      :where [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

;; The window, then the rows kept in order and the entities that have a map.
(d/view top-two :top-cards)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora"}]]
(get-in (d/explain top-two :top-cards) [:order :rows-in-order]) ;; => 3
(get-in (d/explain top-two :top-cards) [:pulls 0 :entities])    ;; => 2

;; A new name for Bob, who is below the window.
(get-in (d/with top-two [{:db/id 102 :name "Robert"}]) [:work :top-cards])
;; => {:stage-deltas [0] :output-count 0 :entities-pulled 0}
```

## A form of `:find` is made from the window { #window-forms }

A [form of `:find`](view-windows.md#window-forms) is made from the
window after both stages. The window is a vector already, so the collection
form takes the one value of each row and the tuple and the scalar form
take the first row, for which the stage keeps a window of one. Under
`:keys` the view keeps the maps in a second vector, each at the place
of its row. Both windows are in order and a row that stays is the same
object, so one pass pairs the new window with the one before: a row
found at its place keeps its map, and a map is made for each row that
entered. No row is hashed or looked up. The stage that pulls keeps
its rows of maps beside the rows of IDs in the same way, and makes a
row of maps again when an entity in it changed. A window that did not
change makes nothing.

For example, the query below asks for a tuple and has no `:limit`.
`d/explain` reports a limit of 1, the window of one row that the stage
keeps for the form, with all three rows in order behind it. When
Maya's row leaves, Nora's moves up.

```clojure
;; The tuple form, with an order and no :limit.
(def led
  (d/materialise db :best-paid-person
    '[:find [?name ?pay]
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]]))

(d/view led :best-paid-person) ;; => ["Maya" 120000]
;; A window of one row, with all three rows in order behind it.
(:order (d/explain led :best-paid-person))
;; => {:by [[?pay :desc]] :limit 1 :offset 0 :rows-in-order 3}
;; Without Maya's salary, her row leaves.
(d/view (d/db-with led [[:db/retract 101 :salary]]) :best-paid-person)
;; => ["Nora" 105000]
```
