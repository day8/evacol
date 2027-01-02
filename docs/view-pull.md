# Pulled columns: a view whose rows hold entity maps

A view of entity IDs says which entities qualify. It does not change
when a name, or any other attribute that its query does not read,
changes on one of them. A caller who pulls those IDs to show the
entities is therefore not told when to pull again.

The `:find` of a view can hold a
[pull expression](query-pull.md#pull-in-find) in place of the ID. A
column made by a pull expression is a **pulled column**. The view
then stores rows of maps, and it keeps the maps current as it keeps
the rows current. **A transaction that changes a fact which a pull
read replaces the rows that show the map, and no others.**

The examples use the three employees of the staff table. `:manager`
is a reference to the person an employee reports to. Bob reports to
Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

;; The staff table, with :manager. Bob reports to Maya, and Nora to Bob.
(def staff
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales :salary 105000 :manager 102}])))
```

## A pulled column follows every fact its pull read { #pulled-columns }

A pull reads the facts that its pattern names. Such a fact can belong
to the pulled entity, to an entity that the pattern
[reaches through a reference](pull-references.md#nested), or to an
entity that [refers back](pull-references.md#reverse) to one of
those. A change to any of them changes the map, and the view replaces
each row that shows it.

The view `:cards` below holds a card for each engineer, with the name
of the engineer's manager inside it. `:ids` is a view of the same
engineers as IDs.

```clojure
(def carded
  (-> staff
      ;; The engineers, as IDs.
      (d/materialise :ids '[:find ?e :where [?e :dept :engineering]])
      ;; The same engineers, each as a card: a name and the manager's name.
      (d/materialise :cards
        '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :dept :engineering]])))

(d/view carded :ids) ;; => #{[101] [102]}
(d/view carded :cards)
;; => #{[{:db/id 101 :name "Maya"}] [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}]}
```

Maya's name is in two of these maps: her own, and Bob's, where she is
the manager. Renaming her replaces both rows.
[`:view-changes`](view-transactions.md#view-changes) reports each
replaced row as one row that left and one that entered. It has no
entry for `:ids`, whose rows hold no name.

```clojure
;; Maya is renamed. Her name is in her own card and in Bob's.
(def renamed (d/with carded [{:db/id 101 :name "Maya R."}]))

(d/view (:db-after renamed) :cards)
;; => #{[{:db/id 101 :name "Maya R."}] [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya R."}}]}
;; Two rows of :cards left and two entered. :ids has no entry.
(count (get-in renamed [:view-changes :cards])) ;; => 4
(contains? (:view-changes renamed) :ids)        ;; => false
```

The rows themselves enter and leave as in any view. When an engineer
moves to Sales, their row leaves with its map.

```clojure
;; Bob moves to Sales.
(d/view (d/db-with carded [{:db/id 102 :dept :sales}]) :cards)
;; => #{[{:db/id 101 :name "Maya"}]}
```

## A fact that neither `:where` nor a pull read changes nothing { #unread-facts }

The `:where` of `:cards` reads `:dept`, and its pattern names `:name`
and `:manager`. Neither reads `:salary`, so a raise for Bob leaves
the view alone. So does a new name for Nora, who is in Sales and
manages nobody in the view. The result
[keeps its identity](view-transactions.md#result-identity) across
both.

```clojure
;; A raise for Bob and a new name for Nora. No card reads either fact.
(def raised (d/db-with carded [{:db/id 102 :salary 99000} {:db/id 103 :name "Nora B."}]))

(identical? (d/view carded :cards) (d/view raised :cards)) ;; => true
```

The view pulls again only the entities whose maps read a changed
fact, so the work of a transaction
[follows the change and not the size of the view](maintain-pull.md#pull-cost).
A `*` and a reverse reference
[read more than their attributes](maintain-pull.md#wildcard-and-reverse).

## A row that is not replaced is the same object { #row-identity }

Identity holds for a single row too. When one row of a view is
replaced, every other row is the same vector as before and holds the
same map, so a reader that compares rows with `identical?` redraws
only what changed. Below, Bob gets a new manager and Maya's row is
untouched.

```clojure
;; Bob gets a new manager, Nora.
(def moved-up (d/db-with carded [{:db/id 102 :manager 103}]))
;; The row of :cards whose map has the given ID.
(defn card [db id] (first (filter #(= id (:db/id (first %))) (d/view db :cards))))

(card moved-up 102) ;; => [{:db/id 102 :name "Bob" :manager {:db/id 103 :name "Nora"}}]
;; Maya's row is the same object in both databases.
(identical? (card carded 101) (card moved-up 101)) ;; => true
```

## What a pulled column rules out { #pulled-column-rules }

Two rules come with a pulled column.

* **No view clause can read the view.** A
  [view clause](view-composition.md#composing-views) joins on values,
  and a map is the end of a result. A query that names such a view in
  a clause is rejected. A view with a pulled column can still read
  other views.
* **The pulled variable must be bound to entity IDs**,
  [as in a fresh query](query-pull.md#pulled-ids). The rule holds for
  every row that a transaction brings to the view, so a transaction
  that would put any other value in the column
  [is refused](view-transactions.md#views-can-reject-a-transaction).

```clojure
;; :cards has a pulled column, so a view clause can't read it.
(try (d/q '[:find ?card :where [(:view :cards) ?card]] carded)
     (catch :default e (ex-message e)))
;; => "A view with a pulled column cannot be read by a view clause"
```

The view reference gives
[every limit of a pulled column](view-reference.md#pulled-column-limits),
among them how deep a map can nest.
