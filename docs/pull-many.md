# Pull many entities: one call, one result for each ID

`d/pull-many` applies one [pattern](pull.md#attribute-vector) to a
collection of entity IDs. It returns a vector with one result for each
ID, in the order the IDs were given, and each result is what
[`d/pull`](pull.md#pull) returns for that ID.

It is the call for a list of entities. One call reads each level of
the pattern once for the whole request, where a `d/pull` for each ID
reads every level again for every entity.

The examples use the three employees of the staff table. `:manager` is
a reference to the person an employee reports to. In `staff`, Bob
reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill holds many values, and :manager is a reference.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}
                   :manager {:type :ref}})
      ;; The three employees of the staff table.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; Bob reports to Maya, and Nora reports to Bob.
(def staff
  (d/db-with db [[:db/add 102 :manager 101]
                 [:db/add 103 :manager 102]]))
```

## `d/pull-many` returns one result for each ID, in the order given { #pull-many }

`(d/pull-many db attrs ids)` takes a database, a pattern and a
collection of IDs. Each result in the vector it returns follows the
[rules of a `d/pull` result](pull.md#result). Three more rules make
the vector line up with the request, position for position.

* **An ID that appears twice produces two results.**
* **An ID with no entity produces `nil` at its position.**
* **A [lookup ref](pull.md#lookup-refs) may stand in place of any
  ID.** One that names no entity also produces `nil`.

The request below repeats `102` and includes `999`, which no entity
has.

```clojure
;; 102 is asked for twice, and no entity has the ID 999.
(d/pull-many db [:name] [102 999 101 102])
;; => [{:db/id 102 :name "Bob"} nil {:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"}]
```

Four IDs give four results. `999` has no facts, so the second position
is `nil`. `102` was asked for twice and is returned twice.

The staff schema has no unique attribute, so the next request is made
of a second database, in which each person has an email address that
nobody else has. It names Maya by her address, Bob by his ID, and then
an address that nobody has.

```clojure
;; A second database, in which :email is unique.
(def contacts
  (-> (d/empty-db {:name  {:type :string}
                   :email {:type :string :unique? true}})
      (d/db-with [{:db/id 101 :name "Maya" :email "maya@example.com"}
                  {:db/id 102 :name "Bob"  :email "bob@example.com"}])))

;; Maya by her address, Bob by his ID, and an address that nobody has.
(d/pull-many contacts [:name] [[:email "maya@example.com"] 102 [:email "zed@example.com"]])
;; => [{:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"} nil]
```

Maya is found by her address, and the result has `nil` in its third
position.

## The display order and the visible window are chosen before the pull { #display-order }

`d/pull-many` keeps the caller's order.
[`d/q` returns a set of rows](eav.md#in-clojurescript), which has no
order unless the query
[asks for one](query-order.md#order-and-limit). Where the caller
chooses the order in which entities are displayed, it does so by
sorting those rows and taking the IDs from them in that order. When
only part of a long list is on screen, it is cheapest to cut the
sorted IDs down to that **window** before pulling, so that maps are
built only for the entities that will be shown.

The example below finds every employee with their name, sorts the rows
by name, keeps the first two IDs as the visible window and pulls
those.

```clojure
;; Every employee with their name, as a set of rows.
(def named (d/q '[:find ?e ?name :where [?e :name ?name]] db))
named ;; => #{[101 "Maya"] [102 "Bob"] [103 "Nora"]}

;; The rows sorted by name, and the IDs of the first two: the window.
(def window (take 2 (map first (sort-by second named))))
window ;; => (102 101)
;; Maps are built for the window alone.
(d/pull-many db [:name :salary] window)
;; => [{:db/id 102 :name "Bob" :salary 95000} {:db/id 101 :name "Maya" :salary 120000}]
```

The query matched three employees and `d/pull-many` built two maps,
Bob's before Maya's as the window has them. Nora's was never
assembled.

The order of the IDs changes what the call costs and never what it
returns. The pull reference gives
[how a batch is read for each order of its IDs](pull-reference.md#reading).

A query can also return the maps in its rows, with a
[pull expression in `:find`](query-pull.md).

## A nested pattern is read one level at a time { #nested-batches }

`d/pull-many` doesn't apply a
[nested pattern](pull-references.md#nested) to one entity after
another. It reads the top level of the pattern for every requested ID.
It then collects the IDs that their references lead to and reads the
next level once for all of them. A pattern three levels deep therefore
costs three such reads, however many entities were asked for.

An entity that several others refer to through the same reference of
the pattern is read once and its map is built once. Each of those
references holds that same map.

In the database below, Bob and Nora both report to Maya. The pull asks
for the two of them with their manager.

```clojure
;; Now Bob and Nora both report to Maya.
(def flat-team (d/db-with staff [[:db/add 103 :manager 101]]))

;; The two of them, each with their manager.
(def reports (d/pull-many flat-team [:name {:manager [:name]}] [102 103]))
reports
;; => [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}} {:db/id 103 :name "Nora" :manager {:db/id 101 :name "Maya"}}]
;; Both results hold one and the same map for Maya.
(identical? (:manager (first reports)) (:manager (second reports))) ;; => true
```

The two results hold one map for Maya, which `identical?` confirms.
The maps are immutable, so sharing one changes nothing a caller can
see except the memory used.

[Recursion](pull-recursion.md#recursion) is read in the same way. The
pull first finds every entity that the recursive references can reach
from the requested IDs, one batch of references at a time. It reads
them all together and then assembles each result along its own path.

A request for many entities should therefore be one `d/pull-many`
call. A `d/pull` for each ID returns the same maps, and reads every
level again for every ID. Below, a `d/pull` for each of the two IDs
takes the place of the one `d/pull-many` call, and each builds a map
for Maya.

```clojure
;; A d/pull for each ID, in place of the one d/pull-many call.
(def one-by-one
  (mapv (fn [id] (d/pull flat-team [:name {:manager [:name]}] id)) [102 103]))

;; The maps are equal, and each d/pull built a map of its own for Maya.
(= reports one-by-one) ;; => true
(identical? (:manager (first one-by-one)) (:manager (second one-by-one))) ;; => false
```
