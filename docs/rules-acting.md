# When a rule acts: rows that enter, rows that leave and rules that never settle

The engine of [A rules engine in 30 lines](rules.md) acts on the
changes to a view, not on its contents. A rule's action runs for a row
that enters the rule's view, once, and a second function runs for a
row that leaves. Because an action can make another row enter, a set
of rules may never come to rest, and the engine gives up after a fixed
number of rounds.

These are rules that act. A Datalog [rule](query-rules.md#rules),
which names a group of clauses for a query to call, is a different
thing with the same name.

In the engine a rule is a map holding a query, which is its condition,
a function `:then`, which is its action, and optionally a function
`:undo`. `install` registers each rule's query as a
[materialised view](views.md), and each row of the view is a match.
`fire` works in rounds. A round applies a transaction with `d/with`
and reads the [`:view-changes`](view-transactions.md#view-changes) of
its [report](transaction-report.md#transaction-report), which marks
each row that entered a view with `1` and each row that left with
`-1`.
`actions` calls the rules' functions with those rows, and the
[operations](transactions.md#transactions) they return are the
transaction of the next round. When they return none, the database has
settled and `fire` returns it.

The examples continue with the [warehouse](rules.md#rules) that the
engine was shown on: three items, each with a stock and a minimum, and
two rules. `reorder` gives an item whose stock is below its minimum,
and which no order refers to, an order for twice its minimum.
`approve` marks an order for 100 units or more as awaiting approval. A
sale has taken the nuts down to 40 and the washers down to 5, and
`settled` is the database that `fire` returned for it. It holds an
order for 100 nuts, which `approve` marked `:pending`, and an order
for 40 washers.

<details markdown="1">
<summary>The engine, which the examples call</summary>

These are the 30 lines of [the engine](rules.md#engine), as that page
lists them.

```clojure
(require '[evacol.core :as d])

(defn install
  "Register the query of each rule as a view."
  [db rules]
  (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
          db rules))

(defn- actions
  "What the rules ask for, given the rows each view gained and lost."
  [db rules changed]
  (vec (for [{:keys [name then undo]} rules
             [row weight] (sort-by val (get changed name))
             :let [act (if (pos? weight) then undo)]
             :when act
             op (act db row)]
         op)))

(defn fire
  "Apply a transaction, then let the rules act until a round adds nothing."
  ([db rules tx] (fire db rules tx 16))
  ([db rules tx limit]
   (loop [db db, tx tx, round 0]
     (let [report (d/with db tx)
           db     (:db-after report)
           ops    (actions db rules (:view-changes report))]
       (cond
         (empty? ops)    db
         (= round limit) (throw (ex-info "The rules did not settle" {:rounds limit}))
         :else           (recur db ops (inc round)))))))
```

</details>

```clojure
(def stocked
  (-> (d/empty-db {:sku      {:type :string}
                   :stock    {:type :int}
                   :minimum  {:type :int}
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

(def settled (fire shop rules [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q '[:find ?sku ?qty
       :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]]
     settled)
;; => #{["nut" 100] ["washer" 40]}
```

## A rule acts when a row enters its view { #fires-once }

An action runs for a row that entered a view. It does not run again
while the row stays. `approve` relies on this. The order for nuts
stays in `:approve` for as long as its quantity is 100, yet the rule
marked it once. When a manager grants the approval, no row enters any
view, so nothing puts `:pending` back.

```clojure
(def nut-order (ffirst (d/q '[:find ?order :where [?order :item 102]] settled)))

(def granted (fire settled rules [{:db/id nut-order :approval :granted}]))

(d/q '[:find ?state :in $ ?order :where [?order :approval ?state]]
     granted nut-order)
;; => #{[:granted]}
```

A rule acts again when its row leaves and later comes back. The
condition of `reorder` includes "no order refers to the item", so
placing the order takes the row out of the view. Suppose the washers
arrive, which removes their order, and a sale on the same day leaves
15 in stock. That is still below the minimum of 20. The row enters
`:reorder` again and the rule places a second order.

```clojure
(def first-order (ffirst (d/q '[:find ?order :where [?order :item 103]] granted)))

(def restocked
  (fire granted rules [[:db/retractEntity first-order] {:db/id 103 :stock 15}]))

(def second-order (ffirst (d/q '[:find ?order :where [?order :item 103]] restocked)))

(some? second-order)         ;; => true
(= first-order second-order) ;; => false
```

Two consequences follow from acting on rows that enter.

* **`:find` decides what counts as a new match.** A row is its values.
  `approve` returns the order and leaves the quantity out, so raising
  the order for nuts from 100 units to 150 produces the same row and
  the rule stays quiet. Had `:find` included `?qty`, the change would
  be a new row, and the rule would put `:pending` back over an
  approval that was granted.
* **Rows present at installation are not new.** `install` computes
  each view and reports nothing, so a rule does not act on the matches
  that already exist. To have the rules act on the first facts,
  install the rules on an empty database and load the facts with
  `fire`.

The report for that rise in quantity lists no view. The row of
`:approve` is the one it was, so no action runs.

```clojure
(:view-changes (d/with granted [{:db/id nut-order :qty 150}])) ;; => {}
```

## `:undo` acts when a row leaves { #undo }

A match goes when a fact it rested on is retracted or changed. The
report lists the row with `-1`, and `actions` calls the rule's `:undo`
with it. `:undo` is a function of the database and the row, as
`:then` is, and it returns the operations that should follow.

Neither `reorder` nor `approve` has one, so nothing follows when their
matches go. Suppose the order for nuts, whose approval was granted, is
cut from 100 units to 60. It leaves `:approve`, and its approval
stays.

```clojure
(def approval
  '[:find ?state :in $ ?order :where [?order :approval ?state]])

(d/q approval (fire granted rules [{:db/id nut-order :qty 60}]) nut-order)
;; => #{[:granted]}
```

An approval of 100 units should not carry over to a different order.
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

A fact that changes can take one row out of a view and put another in
within the same round. `sold` below is the warehouse after the sale
and before any order was placed. Raising the minimum for nuts from 50
to 60 replaces one row of `:reorder` with another.

```clojure
(def sold (d/db-with shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(:view-changes (d/with sold [{:db/id 102 :minimum 60}]))
;; => {:reorder {[102 50] -1 [102 60] 1}}
```

For each rule, `actions` takes the rows that left before the rows that
entered. A rule's `:undo` operations therefore come before its `:then`
operations in the round's transaction, and those of `:then`
[have the last word](transaction-report.md#order-and-atomicity).

`:undo` states what to take back. The engine does not work it out,
because it keeps no record of which facts an action added.

## Rules that keep adding facts are stopped { #not-settling }

Nothing guarantees that a set of rules settles. The rule below reads
an item's stock and writes back one more. Its `:find` includes the
stock, so each new value is a new row, and each new row asks for
another value.

```clojure
(def runaway
  {:name  :runaway
   :query '[:find ?item ?n :where [?item :stock ?n]]
   :then  (fn [_ [item n]] [{:db/id item :stock (inc n)}])})

(def looping (install stocked [runaway]))

(try
  (fire looping [runaway] [{:db/id 101 :stock 501}])
  (catch :default error (ex-message error)))
;; => "The rules did not settle"
```

`fire` counts its rounds and throws when the actions of the last
allowed round still ask for more. The limit is 16 unless a fourth
argument gives another.

`fire` never changes the database it was given, because a
[database is a value](values.md#database-values) and each round makes
a new one. The caller chooses whether to keep what a call returns, and
a call that throws leaves them where they started. `looping` still
holds the stock it was installed with.

```clojure
(d/q '[:find ?n :where [101 :stock ?n]] looping) ;; => #{[500]}
```

## What the engine leaves out { #limits }

The 30 lines are the loop and nothing more.
[A fuller rules engine in 65 lines](rules-fuller.md) adds everything
below but the notation, and lists
[what it leaves out](rules-inferred.md#limits) in its turn.

* **Matches already present.** A rule [does not act](#fires-once) on a
  match that existed at installation. The fuller engine
  [has such a match wait](rules-fuller.md#present) for the first `fire`.
* **Withdrawing what a rule added.** A fact that an action added
  outlives its match unless `:undo` removes it. Clara removes it
  without being told, which it calls
  [truth maintenance](https://www.clara-rules.org/docs/truthmaint/),
  and the fuller engine does so for
  [the facts that a rule infers](rules-inferred.md#infer).
  For a fact that should hold exactly while a condition holds, EvaCol
  needs no rule. A [derived attribute](derive.md) is that, and the
  database adds and withdraws its facts without a loop.
* **Priority.** Every rule with a new row acts in the same round, on
  the same database. No rule can act in an earlier round than another,
  or [prevent another from acting](rules-fuller.md#priority).
* **Effects.** An action returns facts and nothing else, and `fire`
  does not [tell the caller](rules-fuller.md#effects) which rules acted.
* **A record of the rounds.** `fire` returns the settled database. It
  keeps no [trace of what led there](rules-inferred.md#log), which is
  what a developer needs when the rules do not settle.
* **A notation for rules.** A rule here is a map holding a quoted
  query and a function.
