# Materialised views: keeping a query result current

A **materialised view** is a named query whose result the database
keeps current. `d/materialise` registers the query and computes its
result once. After that, every transaction updates the result from
the facts it changed, and `d/view` reads the stored result without
running the query. A call to `d/q` computes its answer from the facts
each time it is made, and these pages call it a **fresh query**.

<span id="one-list-two-readers-in-re-frame2"></span>

A view moves work from the read to the write. It takes time and
memory to build, and each transaction that changes a fact the view
reads does some extra work. In return a read costs one lookup. A view
therefore suits a result that is read after many transactions, and a
fresh query suits a result that is read once.
[When a view repays its cost](measurements.md#when-a-view-pays-off)
works out the break-even for one query.

The examples use the three employees of the staff table.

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

## `d/materialise` registers a query and computes its result once { #materialise }

`(d/materialise db name query & inputs)` returns a new database that
holds the query, its current result and the working state needed to
update that result. The database passed in is unchanged.

* **`name`** is a keyword, and the view is read and removed by it. It
  can't be `:db/id`, the name of an attribute or the name of a view
  the database already has. Any of those throws
  `Invalid or duplicate view name`.
* **`query`** is a query vector, as [`d/q`](queries.md#query-shape)
  takes it. A view accepts every section and every kind of clause
  that `d/q` accepts, and the view reference says
  [what each may be in a view](view-reference.md#query-parts).
* **`inputs`** are the values for the query's
  [`:in` variables](query-inputs.md#inputs), in order.

The query below lists the engineers who earn at least $100,000. `d/q`
answers it once. `d/materialise` registers it as the view `:seniors`.

```clojure
;; Each engineer who earns at least $100,000, as an ID and a name.
(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

;; A fresh query computes the result from the facts.
(d/q seniors db) ;; => #{[101 "Maya"]}

;; The query is registered as the view :seniors, and computed once.
(def db0 (d/materialise db :seniors seniors))

;; A name that an attribute already has is refused.
(try (d/materialise db0 :salary seniors) (catch :default e (ex-message e)))
;; => "Invalid or duplicate view name"
```

`db0` holds the facts of `db` and the view. The second call fails
because `:salary` is already the name of an attribute.

## `d/view` returns the stored result { #reading-a-view }

`(d/view db name)` returns the view's result. For a query that
returns a set of rows, as `seniors` does, the result is that set: it
equals what `d/q` returns for the view's query and inputs on that
database. `d/view` runs nothing. The result is stored in the database
value and is fetched by name. A name the database doesn't have throws
`Unknown view`.

For example, `db0` has the view and `db`, the database that was passed
to `d/materialise`, does not.

```clojure
;; Reading the view runs no query.
(d/view db0 :seniors) ;; => #{[101 "Maya"]}
(= (d/view db0 :seniors) (d/q seniors db0)) ;; => true

;; db is the database from before the view was registered.
(try (d/view db :seniors) (catch :default e (ex-message e)))
;; => "Unknown view"
```

## A view belongs to one database value { #database-value }

A database is an [immutable value](values.md#database-values), and a
view is part of that value as its facts are. **A transaction on a
database that has views returns a new database with the results
brought up to date, and the earlier database keeps the results it
had.** From registration on, the view takes part in every transaction
on `db0` and on the databases made from it, whether the transaction is
applied with `d/db-with` or with `d/with`.

For example, Bob earns $95,000, and a raise of $10,000 takes him past
the threshold of `seniors`.

```clojure
;; Bob gets a raise of $10,000, and the view follows.
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))

(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
(d/view db0 :seniors) ;; => #{[101 "Maya"]}
(= (d/view db1 :seniors) (d/q seniors db1)) ;; => true

;; Another transaction on db0: Maya moves to Sales.
(d/view (:db-after (d/with db0 [{:db/id 101 :dept :sales}])) :seniors)
;; => #{}
```

`db1` has Bob's row, and `db0`, the database from before the raise,
still has the result it had. The last transaction starts from `db0`
again and moves Maya to Sales. `d/with` returns a
[report](transaction-report.md#transaction-report), and the database
under its `:db-after` has no senior engineer. One database has led to
two others, and each of the three holds the result that fits its own
facts.

## A view's inputs are fixed { #a-views-inputs-are-fixed }

The inputs given to `d/materialise` belong to the view's definition.
The view is kept current for those values and no others. A different
value needs a second view under another name, or a fresh query. A
[collection input](query-inputs.md#collection-inputs) is fixed in the
same way: the view follows exactly the elements it was registered
with. A set of [rules](query-rules.md#rules) is an input as well, and
the view keeps the rules it was given.

For example, the query below takes its threshold as the input
`?minimum`. The view `:six-figures` is registered with 100000. A
fresh query with 95000 returns a different result and has no effect
on the view.

```clojure
;; Each employee who earns at least ?minimum, which is an input.
(def paid-at-least
  '[:find ?e ?name
    :in $ ?minimum
    :where
    [?e :salary ?pay]
    [(>= ?pay ?minimum)]
    [?e :name ?name]])

;; The view is registered with 100000 for ?minimum.
(def with-floor (d/materialise db :six-figures paid-at-least 100000))

(d/view with-floor :six-figures) ;; => #{[101 "Maya"] [103 "Nora"]}
;; A fresh query with another value leaves the view as it was.
(d/q paid-at-least with-floor 95000)
;; => #{[101 "Maya"] [102 "Bob"] [103 "Nora"]}
(d/view with-floor :six-figures) ;; => #{[101 "Maya"] [103 "Nora"]}

;; Bob's salary becomes $99,000.
(d/view (d/db-with with-floor [{:db/id 102 :salary 99000}]) :six-figures)
;; => #{[101 "Maya"] [103 "Nora"]}
```

The last line gives Bob $99,000, which passes 95000 and not 100000.
The view is kept for 100000, so it does not gain his row.
