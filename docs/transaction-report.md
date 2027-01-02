# A transaction as a whole: the order of its edits, atomicity, uniqueness and the report

The edits of a [transaction](transactions.md#transactions) are applied
in order, and the transaction takes effect as a whole or not at all.
What the new database gains and loses is the **net change**: the
difference between the parent database and the outcome of all the
edits together. A unique attribute is checked once, on that outcome.

`d/with` applies a transaction as `d/db-with` does and returns a
**report**, a map that holds the database before, the database after
and the net change between them.

The examples use `team`: the three employees of the staff table, each
with an email address, and with the skills and managers that
[Transactions](transactions.md#assertion) gave them. `error-message`
returns the message of the exception that a call throws.

```clojure
(require '[evacol.core :as d])

;; The schema: the three attributes of the staff table and four more.
(def schema
  {:name    {:type :string}
   :email   {:type :string :unique? true}
   :dept    {:type :keyword :index? true}
   :salary  {:type :int}
   :active  {:type :boolean}
   :skill   {:type :keyword :many? true}
   :manager {:type :ref}})

;; The three employees of the staff table.
(def staff
  (d/db-with (d/empty-db schema)
    [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
     {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
     {:db/id 103 :name "Nora" :dept :sales       :salary 105000}]))

;; The same employees with email addresses, skills and managers.
(def team
  (d/db-with staff
    [{:db/id 101 :email "maya@example.com" :skill [:sql]}
     {:db/id 102 :email "bob@example.com" :skill [:sql :python] :manager 101}
     [:db/add 103 :email "nora@example.com"]
     [:db/add 103 :manager 102]
     [:db/add 103 :active false]]))

;; The message of the exception that a call throws.
(defn error-message [f]
  (try (f) (catch :default error (ex-message error))))
```

## Edits apply in order and take effect together { #order-and-atomicity }

The edits of a transaction are applied in the order written, and each
one sees the effect of those before it. The transaction then compares
the outcome with the parent database, the one the transaction was
applied to, and keeps the net change. The new database is the parent
with that change applied.

Three rules follow.

* **Order matters** when two edits touch the same entity and
  attribute. The later edit acts on what the earlier one left.
* **Only the net change counts.** An edit that a later edit undoes
  leaves no change. A transaction with no net change returns the
  database it was given, the same object.
* **A transaction is atomic.** If any edit is invalid, the call throws
  and returns no database. The same holds when the
  [uniqueness check](#uniqueness) fails. No database ever holds part
  of a transaction.

A transaction that retracts Bob's skills and then asserts one
[leaves him that one](transactions.md#retraction). With the two edits
in the opposite order, the retraction also removes the skill asserted
before it.

```clojure
;; The assertion comes first, so the retraction removes :rust too.
(def reversed
  (d/db-with team [{:db/id 102 :skill [:rust]}
                   [:db/retract 102 :skill]]))

(set (d/datoms reversed :skill)) ;; => #{[101 :sql]}
```

`:db/retractEntity` follows the same rule. It removes the facts and
references asserted by earlier edits of its transaction, and a later
edit can give the entity facts again. In the transaction below the
first edit makes Bob Maya's manager, the second removes Bob and the
third asserts a name for ID `102`.

```clojure
(def rehired
  (d/db-with team [[:db/add 101 :manager 102]       ;; Bob is Maya's manager.
                   [:db/retractEntity 102]          ;; Bob is removed.
                   [:db/add 102 :name "Robert"]]))  ;; ID 102 gets a name.

(vec (d/datoms rehired :name))
;; => [[101 "Maya"] [102 "Robert"] [103 "Nora"]]
(vec (d/datoms rehired :salary))  ;; => [[101 120000] [103 105000]]
(vec (d/datoms rehired :manager)) ;; => []
```

Entity `102` has the name asserted after the retraction and has lost
its salary with its other facts. Maya has no manager, because the
reference that the first edit asserted was removed by the second.

The transaction below changes Bob's salary and changes it back. Its
net change is empty, so the result is `team` itself.

```clojure
;; Bob's salary is changed and changed back, so there is no net change.
(identical? team (d/db-with team [{:db/id 102 :salary 1}
                                  {:db/id 102 :salary 95000}]))
;; => true
```

## Uniqueness is checked once, on the outcome { #uniqueness }

`:unique? true` declares that each value of an attribute belongs to at
most one entity. The check runs after every edit of the transaction
has been applied, on the facts that the attribute then holds. If two
entities would hold the same value, the transaction throws and returns
no database.

Because the check looks only at the outcome, a transaction can pass
through a state that breaks the rule. Two entities can swap their
values in one transaction.

A unique attribute does not change which entity an edit is about.
Asserting a unique value that another entity holds is a conflict. The
one exception is an [upsert attribute](lookup-refs.md#upsert), under
which a map with no `:db/id` is about the entity that holds the value.

For example, the first transaction below gives Nora the address that
Bob holds, and the second swaps the two addresses.

```clojure
;; Nora is given the address that Bob holds.
(error-message #(d/db-with team [{:db/id 103 :email "bob@example.com"}]))
;; => "Unique value already in use"

;; Bob and Nora swap addresses in one transaction.
(def swapped
  (d/db-with team [{:db/id 102 :email "nora@example.com"}
                   {:db/id 103 :email "bob@example.com"}]))

(vec (d/datoms swapped :email))
;; => [[101 "maya@example.com"] [102 "nora@example.com"] [103 "bob@example.com"]]
```

After the first edit of the swap, both employees have Nora's address.
The second edit resolves the clash before the check runs.

## `d/with` returns a report of what a transaction changed { #transaction-report }

The report is a map. `d/db-with` returns the database that it holds
under `:db-after`. Four of its keys describe the transaction.

| Key | Content |
| --- | --- |
| `:db-before` | The database given to `d/with`. |
| `:db-after` | The new database. When the transaction has no net change, it is the same object as `:db-before`. |
| `:changes` | A map from attribute to the net changes in its facts. Each change maps an `[entity value]` pair to `1` for a fact added or `-1` for a fact removed. |
| `:tempids` | A map from each [temporary ID](new-entities.md#temporary-ids), a name that a transaction gives to a new entity, to the entity ID behind it. It is empty when the transaction has none. |

An attribute with no net change has no entry in `:changes`, and a
single value that was replaced appears as one fact removed and one
fact added.

The report has two more keys, `:view-changes` and `:work`. They
describe the views of the database, which are queries whose results
the database keeps current, and both are empty maps when the database
has none. The view reference
[describes both](view-reference.md#report).

A report refers to both databases, so keeping a report keeps both
alive.

For example, the first transaction below moves Nora to Engineering and
exchanges one of Bob's skills for another. The second changes Bob's
salary and changes it back.

```clojure
;; Nora moves to Engineering, and Bob's :python is exchanged for :rust.
(def report
  (d/with team [{:db/id 103 :dept :engineering}
                [:db/retract 102 :skill :python]
                [:db/add 102 :skill :rust]]))

;; The net change by attribute: -1 for a fact removed, 1 for a fact added.
(:changes report)
;; => {:dept {[103 :sales] -1 [103 :engineering] 1} :skill {[102 :python] -1 [102 :rust] 1}}
(vec (d/datoms (:db-after report) :dept))
;; => [[101 :engineering] [102 :engineering] [103 :engineering]]
(identical? team (:db-before report)) ;; => true
(:tempids report) ;; => {}
(select-keys report [:view-changes :work]) ;; => {:view-changes {} :work {}}

;; A transaction with no net change.
(def undone
  (d/with team [{:db/id 102 :salary 1}
                {:db/id 102 :salary 95000}]))

(:changes undone) ;; => {}
(identical? team (:db-after undone)) ;; => true
```

Nora's department was replaced, so `:dept` has a fact removed and a
fact added. Bob's `:sql` skill did not change and has no entry. `team`
has no views, so the two keys that describe views are empty. The
second report has no changes, and its two databases are one object.
