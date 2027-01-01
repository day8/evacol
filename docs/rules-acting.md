# When a rule acts: once for each new match, and `:undo` for a match that goes

The [smallest engine](rules.md#engine) acts on the changes to a view,
not on its contents. A rule's action runs once for each new
[match](rules.md#rules), when the match's row enters the rule's view.
Nothing runs when the row leaves, so a fact that an action added stays
when its match has gone. This page gives a rule a second function,
`:undo`, which the engine calls for a match that goes.

The examples continue with the [warehouse](rules.md#rules) of that
page: three items, each with a stock and a minimum, and two rules.
`reorder` gives an item whose stock is below its minimum, and which no
order refers to, an order for twice its minimum. `approve` marks an
order for 100 units or more as awaiting approval. A sale has taken the
nuts down to 40 and the washers down to 5, and `settled` is the
database that `fire` returned for it. It holds an order for 100 nuts,
which `approve` marked `:pending`, and an order for 40 washers.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 24 lines of [the smallest engine](rules.md#engine), and
the warehouse as that page defines it. Evaluate them to run this page
by itself.

```clojure
(require '[evacol.core :as d])

(defn install
  "Register the query of each rule as a view."
  [db rules]
  (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
          db rules))

(defn- actions
  "What the rules ask for, given the rows each view gained."
  [db rules changed]
  (vec (for [{:keys [name then]} rules
             [row weight] (get changed name)
             :when (pos? weight)
             op (then db row)]
         op)))

(defn fire
  "Apply a transaction, then let the rules act until a round adds nothing."
  [db rules tx]
  (let [report (d/with db tx)
        db     (:db-after report)
        ops    (actions db rules (:view-changes report))]
    (if (empty? ops) db (recur db rules ops))))
```

```clojure
(def stocked
  (-> (d/empty-db {:sku      {:type :string}
                   :stock    {:type :int}
                   :minimum  {:type :int}
                   :status   {:type :keyword}
                   :item     {:type :ref}
                   :qty      {:type :int}
                   :approval {:type :keyword}})
      (d/db-with [{:db/id 101 :sku "bolt"   :stock 500 :minimum 200}
                  {:db/id 102 :sku "nut"    :stock 80  :minimum 50}
                  {:db/id 103 :sku "washer" :stock 30  :minimum 20}])))

(def reorder
  {:name  :reorder
   :query '[:find ?item ?minimum
            :where
            [?item :stock ?n]
            [?item :minimum ?minimum]
            [(< ?n ?minimum)]
            (not [_ :item ?item])]
   :then  (fn [_ [item minimum]]
            [{:item item :qty (* 2 minimum)}])})

(def approve
  {:name  :approve
   :query '[:find ?order
            :where
            [?order :qty ?qty]
            [(>= ?qty 100)]]
   :then  (fn [_ [order]]
            [{:db/id order :approval :pending}])})

(def rules [reorder approve])

(def shop (install stocked rules))
```

</details>

```clojure
(def settled (fire shop rules [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q '[:find ?sku ?qty
       :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]]
     settled)
;; => #{["nut" 100] ["washer" 40]}
```

## A rule acts when a match appears { #fires-once }

An action runs once for each new match: a row of the result of the
rule's query, such as `[102 50]` for `reorder`, the nuts and their
minimum. It does not run again while the match holds. `approve` relies
on this. The order for nuts stays a match of `approve` for as long as
its quantity is 100, yet the rule marked it once. When a manager
grants the approval, no new match appears, so nothing puts `:pending`
back.

```clojure
(def nut-order (ffirst (d/q '[:find ?order :where [?order :item 102]] settled)))

(def granted (fire settled rules [{:db/id nut-order :approval :granted}]))

(d/q '[:find ?state :in $ ?order :where [?order :approval ?state]]
     granted nut-order)
;; => #{[:granted]}
```

A rule acts again when a match goes and later comes back. The
condition of `reorder` includes "no order refers to the item", so
placing the order takes the match's row out of the view. Suppose the
washers arrive, which removes their order, and a sale on the same day
leaves 15 in stock. That is still below the minimum of 20. The row
enters `:reorder` again, which is a new match, and the rule places a
second order.

```clojure
(def first-order (ffirst (d/q '[:find ?order :where [?order :item 103]] granted)))

(def restocked
  (fire granted rules [[:db/retractEntity first-order] {:db/id 103 :stock 15}]))

(def second-order (ffirst (d/q '[:find ?order :where [?order :item 103]] restocked)))

(some? second-order)         ;; => true
(= first-order second-order) ;; => false
```

Two consequences follow from acting on new matches.

* **`:find` decides what counts as a new match.** A match is the
  values of its row. `approve` returns the order and leaves the
  quantity out, so raising the order for nuts from 100 units to 150
  produces the same row, and the rule stays quiet. Had `:find`
  included `?qty`, the change would be a new row and so a new match,
  and the rule would put `:pending` back over an approval that was
  granted.
* **Matches present at installation are not new.** `install` computes
  each view and reports nothing, so a rule does not act on the matches
  that already exist.
  [A session](rules-session.md#present) has such a match wait for the
  first `fire`.

The report for that rise in quantity lists no view. The row of
`:approve` is the one it was, so there is no new match and no action
runs.

```clojure
(:view-changes (d/with granted [{:db/id nut-order :qty 150}])) ;; => {}
```

## A match that goes leaves its facts behind { #left-behind }

A match goes when a fact it rested on is retracted or changed, and the
report lists its row with `-1`. The smallest engine reads only the
rows with `1`, so nothing follows. Suppose the order for nuts, whose
approval was granted, is cut from 100 units to 60. It leaves
`:approve`, and its approval stays.

```clojure
(def approval
  '[:find ?state :in $ ?order :where [?order :approval ?state]])

(def cut (d/with granted [{:db/id nut-order :qty 60}]))

(get-in (:view-changes cut) [:approve [nut-order]]) ;; => -1

(d/q approval (fire granted rules [{:db/id nut-order :qty 60}]) nut-order)
;; => #{[:granted]}
```

An approval of 100 units should not carry over to a different order.
The action added the fact, and only the rule can say what should
become of it.

## `:undo` acts when a match goes { #undo }

A rule may hold a fourth entry, **`:undo`**. It is a function of the
database and a match, as `:then` is, and it returns the operations
that should follow when the match goes.

`actions` is the one function that changes. It now takes every changed
row of a rule's view, and calls `:undo` with a row that left, which is
a match that has gone, and `:then` with a row that entered, which is a
new match. A rule that lacks the function is passed over, so `:undo`
is optional. The engine is now 25 lines.

```clojure
(defn- actions
  "What the rules ask for, given the rows each view gained and lost."
  [db rules changed]
  (vec (for [{:keys [name then undo]} rules
             [row weight] (sort-by val (get changed name))
             :let [act (if (pos? weight) then undo)]
             :when act
             op (act db row)]
         op)))
```

The rule below is `approve` with an `:undo` that removes the mark from
an order that no longer needs one. A rule is a map, so `assoc` makes
the variant, and it reads the view that `approve` already has.

```clojure
(def approve-while-large
  (assoc approve :undo (fn [_ [order]] [[:db/retract order :approval]])))

(d/q approval
     (fire granted [reorder approve-while-large] [{:db/id nut-order :qty 60}])
     nut-order)
;; => #{}
```

`:undo` states what to take back. The engine does not work it out,
because it keeps no record of which facts an action added. Nor does it
check what `:undo` returns: the name says what the function is for,
and the rule decides the operations. From
[the session](rules-session.md#present) on, the engine asks `:undo`
only for a match that acted, because one that never acted has nothing
to take back.
[Facts that a rule infers](rules-inferred.md) are the ones that the
engine withdraws by itself.

## A match that goes is handled before a new one { #order }

A fact that changes can end one match and begin another within the
same round. `sold` below is the warehouse after the sale and before
any order was placed. Raising the minimum for nuts from 50 to 60
replaces one row of `:reorder` with another.

```clojure
(def sold (d/db-with shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(:view-changes (d/with sold [{:db/id 102 :minimum 60}]))
;; => {:reorder {[102 50] -1 [102 60] 1}}
```

`actions` sorts a rule's changed rows by their weight, so it takes the
rows that left before the rows that entered. A rule's `:undo`
operations therefore come before its `:then` operations in the round's
transaction, and those of `:then`
[have the last word](transaction-report.md#order-and-atomicity): a
retraction by the rule's `:undo` cannot remove what its `:then` writes
to the same entity and attribute.
