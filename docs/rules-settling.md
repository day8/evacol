# Rules that never settle are stopped at a limit of rounds

An action adds facts, and those facts can give a rule a new match, the
same rule included. Nothing guarantees that this ever ends. The `fire`
of [the page before](rules-acting.md) goes round until a round asks
for nothing, so on such rules it would never return. This page gives
`fire` a limit of rounds, after which it throws.

The examples continue with the [warehouse](rules.md#rules): three
items, each with a stock and a minimum, the rule `reorder`, which
orders twice the minimum of an item that has fallen below it, and the
rule `approve`, which marks an order for 100 units or more as awaiting
approval.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 25 lines of the engine as
[the page before](rules-acting.md#undo) leaves it, and the warehouse.
Evaluate them to run this page by itself.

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

## A rule can give itself a new match for ever { #not-settling }

The rule below reads an item's stock and writes back one more. A
[match](rules.md#rules) is a row of the result of a rule's query, and
this rule's `:find` includes the stock. Each new value is therefore a
new match, and each new match asks for another value.

```clojure
(def runaway
  {:name  :runaway
   :query '[:find ?item ?n :where [?item :stock ?n]]
   :then  (fn [_ [item n]] [{:db/id item :stock (inc n)}])})

(def looping (install stocked [runaway]))
```

One more bolt sets it going. The round's report has a row that
entered, which is a new match. The action asks for a stock of 502, and
the report of the transaction that applies it has a new match in its
turn.

```clojure
(def round-1 (d/with looping [{:db/id 101 :stock 501}]))

(:view-changes round-1) ;; => {:runaway {[101 500] -1 [101 501] 1}}

((:then runaway) (:db-after round-1) [101 501]) ;; => [{:db/id 101 :stock 502}]

(:view-changes (d/with (:db-after round-1) [{:db/id 101 :stock 502}]))
;; => {:runaway {[101 501] -1 [101 502] 1}}
```

Every round leaves the engine where the round before left it, one bolt
later. A loop that waits for a round with no operations waits for
ever.

Rules need not be this plain to do it. Two rules keep each other going
when the action of each gives the other a new match.

## `fire` counts its rounds and throws at the limit { #limit }

An engine cannot tell rules that will settle from rules that will not,
so it sets a bound. `fire` is the one function that changes. It
numbers its rounds from 0 and takes a limit, which is 16 unless a
fourth argument gives another. When the actions of round number
`limit` still ask for more, it throws. The engine is now 30 lines.

```clojure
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

The error is an `ex-info`, and its data holds the limit that was
reached.

```clojure
(def stuck
  (try (fire looping [runaway] [{:db/id 101 :stock 501}])
       (catch :default error error)))

(ex-message stuck) ;; => "The rules did not settle"
(ex-data stuck)    ;; => {:rounds 16}
```

The limit is the number of times that the rules may ask for more. The
sale of the first page needs two: `reorder` asks for the orders, and
`approve` then asks for the approval. A limit of 2 lets it settle, and
a limit of 1 does not.

```clojure
(def sale [{:db/id 102 :stock 40} {:db/id 103 :stock 5}])

(d/q '[:find ?sku
       :where [?order :approval :pending] [?order :item ?item] [?item :sku ?sku]]
     (fire shop rules sale 2))
;; => #{["nut"]}

(try (fire shop rules sale 1)
     (catch :default error (ex-data error)))
;; => {:rounds 1}
```

A limit that is too low stops rules that would have settled, so 16 is
a guess that suits rules whose chains are short. Rules that pass work
down a long chain need a higher one.

## A call that throws leaves the caller's database as it was { #unchanged }

`fire` never changes the database it was given, because a
[database is a value](values.md#database-values) and each round makes
a new one. The caller chooses whether to keep what a call returns, and
a call that throws returns nothing. `looping` still holds the stock it
was installed with, and none of the 17 transactions that `fire`
applied before it gave up.

```clojure
(d/q '[:find ?n :where [101 :stock ?n]] looping) ;; => #{[500]}
```

## The engine so far, whole { #engine }

The block below is the engine as it now stands: `install` as the
[first page](rules.md#engine) wrote it, `actions` as the
[second page](rules-acting.md#undo) left it, and the `fire` above.
These 30 lines are a working rules engine for a project that has
EvaCol.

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
