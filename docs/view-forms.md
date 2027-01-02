# Forms of a view: what `d/view` shows and what the view keeps

A query can ask for its result in a
[form](query-forms.md#find-forms): a vector of values, one row, one
value, or maps in place of rows. A view of such a query shows that
form, so `d/view` returns the kind of value that `d/q` returns for
the query.

**The view still keeps rows.** A form is a way of showing rows, so
the view keeps its rows current as every view does and keeps the
value it shows beside them. What reads the rows of a view reads rows
as before, and the value shown keeps as much of its identity across a
transaction as its form allows.

The examples use the three employees of the staff table. Maya and Bob
are the engineers.

```clojure
(require '[evacol.core :as d])

;; The staff table. Maya and Bob are engineers, and Nora is in Sales.
(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## A view shows the form its query asks for { #forms }

A view's query can be written in any
[form of `:find`](query-forms.md#find-forms), with or without
[`:keys`](query-forms.md#return-maps). The value is made from the
rows that a fresh query finds. Rows as maps are therefore equal to
the fresh result, and a collection holds the same values, each once
and [in no defined order](query-forms.md#find-forms).

For example, `:payroll` is the total of the engineers' salaries as
one number, `:names` is their names as a vector, and `:roster` is a
map for each of them.

```clojure
(def shown
  (-> db
      ;; One number: the total of the engineers' salaries.
      (d/materialise :payroll
        '[:find (sum ?pay) . :with ?e :where [?e :dept :engineering] [?e :salary ?pay]])
      ;; A vector: the engineers' names.
      (d/materialise :names
        '[:find [?name ...] :where [?e :dept :engineering] [?e :name ?name]])
      ;; A map for each engineer, with the keys :name and :pay.
      (d/materialise :roster
        '[:find ?name ?pay :keys name pay
          :where [?e :dept :engineering] [?e :name ?name] [?e :salary ?pay]])))

;; d/view returns each value in its form. The names are sorted here,
;; because the vector comes in no defined order.
(d/view shown :payroll)      ;; => 215000
(sort (d/view shown :names)) ;; => ("Bob" "Maya")
(d/view shown :roster)
;; => #{{:name "Maya" :pay 120000} {:name "Bob" :pay 95000}}

;; A third engineer is hired, and the values follow.
(def hire [{:db/id 104 :name "Asha" :dept :engineering :salary 90000}])
(def hired (d/db-with shown hire))

(d/view hired :payroll)      ;; => 305000
(sort (d/view hired :names)) ;; => ("Asha" "Bob" "Maya")
```

## The report and a view clause read rows, whatever the form { #rows-behind-a-form }

Whatever reads the rows of a view reads them as it does for a view
with no form.

* **A transaction reports rows.**
  [`:view-changes`](view-transactions.md#view-changes) lists the rows
  that entered and left. A scalar is reported as a row of one value,
  and a map under `:keys` as the row it was made from.
* **A view clause matches rows.** `[(:view :names) ?name]` matches
  each name, and `[(:view :payroll) ?total]` matches the one row of
  the total.

```clojure
;; The report lists rows for each view, whatever form the view shows.
(:view-changes (d/with shown hire))
;; => {:payroll {[215000] -1 [305000] 1} :names {["Asha"] 1} :roster {["Asha" 90000] 1}}

;; A view clause reads the rows behind the vector and the number.
(d/q '[:find (count ?name) . :where [(:view :names) ?name]] hired) ;; => 3
(d/q '[:find ?total . :where [(:view :payroll) ?total]] hired)     ;; => 305000
```

## The value shown keeps what it can of its identity { #form-identity }

**The value shown keeps its identity as the rows do.** A transaction
that leaves the rows unchanged
[returns the very same](view-transactions.md#result-identity) vector,
map or set of maps. When rows change, each form keeps what it can.

* **Rows as maps.** The set is new, and the map of every row that
  stayed is the same object. One map is built for each row that
  entered.
* **A collection.** The vector is made again from the rows whenever
  a row enters or leaves, and each value that stayed is the same
  object. The cost of such a change grows in proportion to the length
  of the vector, where a set of rows is updated at a cost that does
  not, and [the comparison](datascript-benchmarks.md#forms) measures
  the difference.

Below, Nora is in Sales, so her new name changes no row of `:names`
and the vector is the same object. The hire changed a row of each
view. It built a new vector for `:names` and a new set for `:roster`,
in which Maya's map is the map it was.

```clojure
;; Nora is in Sales, so her new name changes no row of either view.
(def nora (d/db-with hired [{:db/id 103 :name "Nora B"}]))

(identical? (d/view hired :names) (d/view nora :names))  ;; => true
(identical? (d/view shown :names) (d/view hired :names)) ;; => false

;; The map of :roster that holds the given name.
(defn entry [db who] (first (filter (fn [row] (= who (:name row))) (d/view db :roster))))

;; The hire made a new set, in which Maya's map is the same object.
(identical? (d/view shown :roster) (d/view hired :roster))   ;; => false
(identical? (entry shown "Maya") (entry hired "Maya"))       ;; => true
```

## A tuple or a scalar keeps to the row it shows { #one-row }

When the query matches several rows, the tuple and the scalar form
show one of them, and
[which one is not defined](query-forms.md#find-forms). **A view goes
on showing that row for as long as it is in the result, and turns to
another only when it leaves.** A row that changes is another row: when
a value in the row shown changes, that row has left, and the view may
show any row that qualifies.

A fresh query has no earlier answer to keep to, so `d/q` and `d/view`
can show different rows of such a result. A query
[with an order](view-windows.md#window-forms) says which row is the
first, and its view and a fresh query then agree.

The view below shows the name of one engineer, Maya or Bob. A third
engineer joins, and the view shows the name it showed before.

```clojure
;; The scalar form shows one name, and two engineers qualify.
(def one
  (d/materialise db :an-engineer
    '[:find ?name . :where [?e :dept :engineering] [?e :name ?name]]))

(contains? #{"Maya" "Bob"} (d/view one :an-engineer)) ;; => true
;; After the hire, the view shows the name it showed before.
(= (d/view one :an-engineer) (d/view (d/db-with one hire) :an-engineer))
;; => true
```
