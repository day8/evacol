# Views that read views, and dropping a view

A query can read the rows of a view in the way a pattern reads the
facts of an attribute, with a **view clause**. When the query of a
view holds a view clause, that view is computed from the other one,
and each transaction brings the two up to date in turn.
`d/drop-view` removes a view from a database, and it refuses to
remove a view that another view reads.

The examples use the three employees of the staff table and the view
`:seniors`, which holds the engineers who earn at least $100,000. By
`db2` Bob has had two raises of $10,000, so the view holds Maya and
Bob.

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

;; Each engineer who earns at least $100,000, as an ID and a name.
(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

;; The view :seniors, and then Bob's two raises of $10,000.
(def db0 (d/materialise db :seniors seniors))
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))
(def db2 (d/db-with db1 [{:db/id 102 :salary 115000}]))
```

## A view clause reads the rows of a view { #composing-views }

The clause `[(:view :name) term …]` matches the rows of the view
`:name`. It has one term for each column of that view's `:find`, in
order, and a term is a variable, a constant or the wildcard `_`. A
variable is bound to the value of its column, a constant keeps the
rows that hold it there, and `_` ignores its column. The clause can
stand beside patterns and share variables with them, as one pattern
does with another.

The first query below reads the names in `:seniors`. The second asks
for the row of entity 102. The third joins the rows of the view to a
pattern, and returns the salaries, which the view does not hold.

```clojure
;; The names in :seniors. The wildcard ignores the column of IDs.
(d/q '[:find ?name :where [(:view :seniors) _ ?name]] db2)
;; => #{["Maya"] ["Bob"]}
;; The row of entity 102. A constant keeps the rows that hold it.
(d/q '[:find ?name :where [(:view :seniors) 102 ?name]] db2)
;; => #{["Bob"]}
;; The view clause joined to a pattern, which supplies the salary.
(d/q '[:find ?name ?pay :where [(:view :seniors) ?e ?name] [?e :salary ?pay]] db2)
;; => #{["Maya" 120000] ["Bob" 115000]}
```

The view must already be registered in the database that the query
reads, and the number of terms must equal its number of columns.
Otherwise the query is rejected. The clause below gives one term for
a view of two columns.

```clojure
(try (d/q '[:find ?e :where [(:view :seniors) ?e]] db2)
     (catch :default e (ex-message e)))
;; => "Unknown view or invalid tuple width"
```

## A view that reads a view is brought up to date after it { #dependent-views }

A view clause is valid in the query of another view. A view whose
query reads another view **depends on** it. A view can read only the
views that were registered before it, and a transaction brings a view
up to date before any view that reads it. The first view therefore
has its final rows for the transaction when the dependent view is
brought up to date. Its changed rows are the only thing the dependent
view receives from it, so a transaction that
leaves the first view unchanged gives the dependent view
[nothing to do](maintain-sources.md#views-on-views).

For example, `:headcount` counts the rows of `:seniors` with the
[aggregate](aggregates.md) `count`. Moving Bob to Sales removes his
row from `:seniors`, and the count follows in the same transaction.

```clojure
;; :headcount counts the rows of :seniors, so it depends on that view.
(def counted
  (d/materialise db2 :headcount
    '[:find (count ?e) :where [(:view :seniors) ?e _]]))

(d/view counted :headcount) ;; => #{[2]}

;; Bob moves to Sales, which takes his row out of :seniors.
(def moved (d/with counted [{:db/id 102 :dept :sales}]))

;; The one transaction changed both views.
(:view-changes moved)
;; => {:seniors {[102 "Bob"] -1} :headcount {[2] -1 [1] 1}}
;; The count after the move, and the count in the earlier database.
(d/view (:db-after moved) :headcount) ;; => #{[1]}
(d/view counted :headcount)           ;; => #{[2]}
```

The [report](view-transactions.md#view-changes) lists both views.
Bob's row left `:seniors`, and the one row of `:headcount` was
replaced. The last line reads the earlier database, which still holds
the count it had before the move.

Composition suits a result that several other queries start from. The
shared view is computed and updated once, and a transaction that
leaves its rows unchanged stops there. Keeping only the columns the
other queries need makes that more likely. A single query is better
left whole, because the extra view also takes time and memory to build
and update.

## `d/drop-view` removes a view and its state { #drop-view }

`(d/drop-view db name)` returns a database without the view. Its
query, its result and its working state are gone from that database,
and later transactions no longer update it. The facts are untouched.
A name the database doesn't have throws `Unknown view`.

* **Dependent views go first.** A view that another view reads can't
  be dropped. The call throws `View still has dependents`, and the
  error's data lists them.
* **Earlier databases keep their views.** `d/drop-view` returns a new
  database value, as a transaction does. A database from before the
  call still has the view and its result.

For example, `:seniors` can't be dropped from `counted` while
`:headcount` reads it. Dropping the two in the other order succeeds.

```clojure
;; :headcount reads :seniors, so :seniors can't be dropped first.
(try (d/drop-view counted :seniors)
     (catch :default e [(ex-message e) (ex-data e)]))
;; => ["View still has dependents" {:view :seniors :dependents [:headcount]}]

;; The dependent view is dropped first, and then the view it read.
(def bare (-> counted (d/drop-view :headcount) (d/drop-view :seniors)))

(try (d/view bare :seniors) (catch :default e (ex-message e)))
;; => "Unknown view"
;; The facts remain, and the earlier database keeps its views.
(d/q seniors bare)          ;; => #{[101 "Maya"] [102 "Bob"]}
(d/view counted :headcount) ;; => #{[2]}
```

`bare` has no view, so `d/view` throws. The facts remain, so a fresh
query still finds both engineers, and `counted` still has both of its
views.

A view made with `d/materialise` stays in its database, and in every
database made from that one, until `d/drop-view` removes it.
