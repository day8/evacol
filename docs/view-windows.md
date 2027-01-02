# Windows: a view of the first rows in an order

A query can
[put its rows in an order and return a window of them](query-order.md#order-and-limit)
with `:order-by`, `:limit` and `:offset`. A view accepts the same
sections. Its result is then a vector of rows in order, and **each
transaction moves rows into and out of the window without sorting the
result again.** The ten highest salaries, or one page of a sorted
list, can be kept current in this way.

The examples use the three employees of the staff table.

```clojure
(require '[evacol.core :as d])

;; The staff table. Maya and Bob are engineers, and Nora is in Sales.
(def staff
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## A view with an order keeps a window of its rows current { #windows }

The view keeps every row that the query finds
[in order](maintain-windows.md#windows), and not only the rows of the
window. The view below holds the two highest salaries.

```clojure
;; The two highest salaries, each with a name, highest first.
(def ranked
  (d/materialise staff :best-paid
    '[:find ?pay ?name
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view ranked :best-paid)
;; => [[120000 "Maya"] [105000 "Nora"]]
```

Bob's row is not shown, and it is kept, since it is the row that
moves in when one of the two leaves.

```clojure
;; Maya's salary is retracted. Her row leaves, and Bob's moves in.
(d/view (d/db-with ranked [[:db/retract 101 :salary]]) :best-paid)
;; => [[105000 "Nora"] [95000 "Bob"]]
```

## A window changes only when a row enters or leaves it { #window-changes }

A row's place among the others depends on its own values and nothing
else. A row can therefore not pass another while staying the same
row: an employee whose salary changes has
[another row](view-transactions.md#view-changes), which enters as the
old one leaves. A row that stays moves only as other rows enter or
leave before it. So a window changes only when a row enters or leaves
it, and `:view-changes` reports all that happened to it as rows with
`1` and `-1`, as for any view.

```clojure
;; Bob's raise to $110,000 puts his new row above Nora's.
(def bob-up (d/with ranked [{:db/id 102 :salary 110000}]))

(d/view (:db-after bob-up) :best-paid)
;; => [[120000 "Maya"] [110000 "Bob"]]
(get-in bob-up [:view-changes :best-paid])
;; => {[110000 "Bob"] 1 [105000 "Nora"] -1}
```

Bob's old row was outside the window, so its leaving is not reported.
His new row entered, and it pushed Nora's out.

A transaction whose changes all fall outside the window
[leaves the result the identical vector](view-transactions.md#result-identity),
and reports nothing for the view.

```clojure
;; A cut for Bob, whose row is outside the window before and after.
(def bob-down (d/with ranked [{:db/id 102 :salary 90000}]))

(identical? (d/view ranked :best-paid) (d/view (:db-after bob-down) :best-paid))
;; => true
(:view-changes bob-down) ;; => {}
```

## With a pulled column, the maps are those of the window { #window-pull }

With a [pulled column](view-pull.md#pulled-columns), the window is
cut first and
[only its entities are pulled](maintain-windows.md#window-pull). The view
follows the facts that the maps of the window read. An edit to an
entity outside the window changes nothing in the result, unless a map
in the window reads that entity through a reference. When a
map in the window changes, the row that shows it is replaced at its
place in a new vector, and the other rows are the objects they were.

Below, Bob is outside the window and Nora is the second row of it.

```clojure
;; The two highest salaries, each with a map pulled for its entity.
(def top-two
  (d/materialise staff :top-cards
    '[:find ?pay (pull ?e [:name])
      :where [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view top-two :top-cards)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora"}]]

;; Bob is outside the window, so his new name changes nothing.
(identical? (d/view top-two :top-cards)
            (d/view (d/db-with top-two [{:db/id 102 :name "Robert"}]) :top-cards))
;; => true

;; Nora is in the window, so her new name replaces her row.
(def nora-b (d/db-with top-two [{:db/id 103 :name "Nora B."}]))

(d/view nora-b :top-cards)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora B."}]]
;; Maya's row is the object it was.
(identical? (first (d/view top-two :top-cards)) (first (d/view nora-b :top-cards)))
;; => true
```

## A form of `:find` shows the window { #window-forms }

A view with an order accepts every
[form of `:find`](query-order.md#ordered-forms), and the form is made
from the window. With `:keys` the result is a vector of maps in
order. The collection form gives a vector of values in order. The
tuple and the scalar form give the first row and the first value. An
order leaves no choice open, so in every form the view's value equals
the value that `d/q` returns for the same query.

```clojure
;; The same window with :keys: a vector of maps in order.
(def listed
  (d/materialise staff :pay-list
    '[:find ?name ?pay :keys name pay
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view listed :pay-list)
;; => [{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}]

;; Bob's raise puts his row in the window in place of Nora's.
(def bob-in (d/db-with listed [{:db/id 102 :salary 110000}]))

(d/view bob-in :pay-list)
;; => [{:name "Maya" :pay 120000} {:name "Bob" :pay 110000}]
;; Maya's map is the same object in the new vector.
(identical? (first (d/view listed :pay-list)) (first (d/view bob-in :pay-list)))
;; => true
```

Bob's row entered the window and Nora's left it. The vector is new,
and Maya's map is the object it was, so a component that renders her
line has nothing to do. A transaction that changes nothing in the
window returns the identical vector of maps, as it does for rows.
`:view-changes` reports the rows that entered and left the window as
rows, whatever form the view shows.

The tuple and the scalar form show the first row of the order. The
rows behind it are kept in order as for any window, and the next one
moves up when the first leaves.

```clojure
;; The tuple form with an order: the row of the highest salary.
(def led
  (d/materialise staff :best-paid-person
    '[:find [?name ?pay]
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]]))

(d/view led :best-paid-person) ;; => ["Maya" 120000]
;; Maya's salary is retracted, and the next row moves up.
(d/view (d/db-with led [[:db/retract 101 :salary]]) :best-paid-person)
;; => ["Nora" 105000]
```

## A view is one window { #one-window }

**The limit and the offset are fixed**, as
[every input of a view is](views.md#a-views-inputs-are-fixed). A view
is one window. Another page of the same list is another view, or a
fresh query.

**A view with no limit shows every row from its offset on.** With
`:order-by` alone, or with a large limit, each transaction that
changes the rows builds a new vector of all of them, at
[a cost that grows with their number](maintain-windows.md#window-cost). A
limit keeps that cost to the size of the window.

**No view clause can read the view**, as none can read a view with a
[pulled column](view-pull.md#pulled-column-rules).

```clojure
;; :best-paid has an order and a limit, so a view clause can't read it.
(try (d/q '[:find ?name :where [(:view :best-paid) _ ?name]] ranked)
     (catch :default e (ex-message e)))
;; => "A view with an order, a limit or an offset cannot be read by a view clause"
```

The view reference gives
[every condition that an order sets on a view](view-reference.md#window-conditions).
