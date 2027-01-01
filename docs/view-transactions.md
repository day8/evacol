# Views and transactions: an unchanged result, the changed rows and a refused transaction

A transaction on a database with views brings each view up to date
before it returns. A transaction that leaves the rows of a view as
they were returns the very same result object, so one comparison
tells a reader that nothing changed. The report of a transaction
lists the rows that entered and left each view. And a transaction
that a view cannot be brought up to date with is refused, as a
transaction with an invalid edit is.

The examples use the three employees of the staff table and the view
`:seniors`, which holds the engineers who earn at least $100,000.
`db0` is the database with the view.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(def db0 (d/materialise db :seniors seniors))
```

## An unchanged result keeps its identity { #result-identity }

**A transaction that leaves a view's result unchanged returns the very
same result object.** `d/view` on the new database and on the earlier
one then return values that are `identical?`, not only equal. A new
set is built only when a row enters or leaves the result.

The rule looks at the rows of the result, not at the facts the query
read. A transaction can change a fact that the query tests and still
leave every row as it was.

For example, Bob earns $95,000 and gets two raises of $10,000. The
first takes him past the threshold and adds his row. The second
changes his salary again, but `:seniors` returns only IDs and names,
and neither of those changed. **The database changed twice and the
result changed once.**

```clojure
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))
(def db2 (d/db-with db1 [{:db/id 102 :salary 115000}]))

(d/view db0 :seniors) ;; => #{[101 "Maya"]}
(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
(d/view db2 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}

(identical? (d/view db0 :seniors) (d/view db1 :seniors)) ;; => false
(identical? (d/view db1 :seniors) (d/view db2 :seniors)) ;; => true

(d/q '[:find ?pay :where [102 :salary ?pay]] db2) ;; => #{[115000]}
(= (d/view db2 :seniors) (d/q seniors db2))       ;; => true
```

Each of the three databases returns its own result. `db1` and `db2`
hold different salaries for Bob and share one result object, which
still equals a fresh query on `db2`. The
[browser playground](playground.md) applies the same two raises and
reports the identity of the result after each.

Identity gives a reader an inexpensive test. `identical?` compares two
references whatever the size of the result, and a true answer means
that nothing which depends on the result needs to be recomputed or
redrawn.

## `:view-changes` lists the rows that entered and left { #view-changes }

The [report](transaction-report.md#transaction-report) that `d/with`
returns has two keys for views. `:view-changes` maps each view whose
underlying rows changed to its changed rows, with `1` for a row that
entered the result and `-1` for a row that left. A view whose rows
did not change is absent. (For an unordered
[tuple or scalar view](view-forms.md#form-identity), a row that is
not the one currently shown can enter or leave and appear in
`:view-changes` while `d/view` keeps its identity.)

```clojure
(:view-changes (d/with db0 [{:db/id 102 :salary 105000}]))
;; => {:seniors {[102 "Bob"] 1}}
(:view-changes (d/with db1 [{:db/id 102 :salary 115000}]))
;; => {}
```

The other key, `:work`, holds
[counts of the work done](view-reference.md#report) to bring each
view up to date.

**A row with a new value is another row.** A row is its values and
nothing more, so a change to one of them is reported as two rows: the
old row left and the new one entered. Identity is not kept across such
a change, since the set of rows is a different set.

The view `:senior-pay` below holds the name and the salary of the
same engineers. `with-pay` has both views, and Bob's second raise
reaches both.

```clojure
(def with-pay
  (d/materialise db1 :senior-pay
    '[:find ?name ?pay
      :where
      [?e :dept :engineering]
      [?e :salary ?pay]
      [(>= ?pay 100000)]
      [?e :name ?name]]))

(def second-raise (d/with with-pay [{:db/id 102 :salary 115000}]))

(:view-changes second-raise)
;; => {:senior-pay {["Bob" 105000] -1 ["Bob" 115000] 1}}
(identical? (d/view with-pay :senior-pay)
            (d/view (:db-after second-raise) :senior-pay))
;; => false
```

Bob's row of `:senior-pay` was replaced. `:seniors` has no entry,
because its rows hold no salary and its result kept its identity.

## A view can reject a transaction { #views-can-reject-a-transaction }

A transaction must leave every view of the database computable. Each
view that reads a fact the transaction changed is brought up to date
as part of the transaction. If that update throws, the transaction
throws and returns no database. A value that the schema accepts can
therefore still be refused.

The exception's message begins `Updating view`, names the view and
ends with the original message. Its data is the original data with the
view's name added under `:view`.

For example, `:level` below is an `:any` attribute, so it accepts
both a number and a string. The view's
[predicate](query-predicates.md#predicates) `[(>= ?level 3)]` needs a
number on each side.

```clojure
(def levels
  (-> (d/empty-db {:name {:type :string} :level {:type :any}})
      (d/db-with [{:db/id 101 :name "Maya" :level 3}
                  {:db/id 102 :name "Bob"  :level 2}
                  {:db/id 103 :name "Nora"}])))

(def graded
  (d/materialise levels :senior
    '[:find ?name
      :where [?e :level ?level]
             [(>= ?level 3)]
             [?e :name ?name]]))

(d/view graded :senior) ;; => #{["Maya"]}

(d/pull (d/db-with levels [{:db/id 103 :level "principal"}]) [:level] 103)
;; => {:db/id 103 :level "principal"}

(try (d/db-with graded [{:db/id 103 :level "principal"}])
     (catch :default error [(ex-message error) (:view (ex-data error))]))
;; => ["Updating view :senior failed. Expected numeric operands" :senior]

(d/view (d/db-with graded [{:db/id 103 :level 4}]) :senior)
;; => #{["Maya"] ["Nora"]}
```

The same edit succeeds on `levels`, which has no view, and fails on
`graded`, whose view cannot compare `"principal"` with `3`. `graded`
is the database it was, and the last line applies to it a transaction
that the view can follow.
