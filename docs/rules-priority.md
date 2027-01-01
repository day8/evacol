# Priority: which matches act first, and how a match is cancelled

In the engine of [the page before](rules-session.md#engine) every
waiting match acts in the next round, and all of them read the same
database. A rule cannot act before another, so it cannot stop another
from acting on facts that it was about to change. This page gives a
rule a **priority**. The matches of the highest priority act first,
and a match whose row leaves its view while it waits never acts. A
[match](rules.md#rules) is a row of the result of a rule's query,
which the engine writes with the rule's name, as
`[:reorder [102 50]]`.

The examples continue with the warehouse: three items, each with a
stock and a minimum, the rule `reorder`, which orders twice the
minimum of an item that has fallen below it, and the rule `approve`,
which marks an order for 100 units or more as awaiting approval.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 50 lines of the engine as
[the page before](rules-session.md#engine) leaves it, and the
warehouse. Evaluate them to run this page by itself.

```clojure
(require '[evacol.core :as d])

(defn session
  "A database with a view for each rule, in which every match already present waits."
  [db rules]
  (let [db (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
                   db rules)]
    {:db db :rules (zipmap (map :name rules) rules) :round 0
     :waiting (set (for [{:keys [name]} rules, row (d/view db name)] [name row]))}))

(defn- ask
  "Call the named functions of each match's rule. Returns a map for each match."
  [{:keys [db rules]} entries matches]
  (for [[name row :as match] matches]
    (into {:match match}
          (for [entry entries :let [f (get-in rules [name entry])] :when f]
            [entry (f db row)]))))

(defn- transact
  "Apply a transaction. Rows that entered a view wait. Rows that left stop waiting,
  and what the :undo of those that had acted asks for is applied in turn."
  [{:keys [db rules waiting] :as s} tx]
  (let [{:keys [db-after view-changes]} (d/with db tx)
        changed (for [name (keys rules), [row weight] (get view-changes name)]
                  [weight [name row]])
        left    (sort (for [[weight match] changed :when (neg? weight)] match))
        entered (for [[weight match] changed :when (pos? weight)] match)
        s       (assoc s :db db-after
                         :waiting (into (reduce disj waiting left) entered))
        back    (mapcat :undo (ask s [:undo] (remove waiting left)))]
    (if (seq back) (recur s back) s)))

(defn- act
  "Let a batch of matches act on the same database, and apply what they ask for
  as one transaction."
  [s batch]
  (-> (update s :waiting #(reduce disj % batch))
      (update :round inc)
      (transact (mapcat :then (ask s [:then] batch)))))

(defn fire
  "Apply a transaction, then let the waiting matches act until none waits."
  ([session tx] (fire session tx 16))
  ([session tx limit]
   (loop [s (transact (assoc session :round 0) tx)]
     (let [batch (sort (:waiting s))]
       (cond
         (empty? batch)       s
         (= (:round s) limit) (throw (ex-info "The rules did not settle" s))
         :else                (recur (act s batch)))))))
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

(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])
```

</details>

## Matches that act together cannot stop each other { #together }

`retire` says that a discontinued item has no minimum, which is how
the warehouse stops reordering it. Suppose the sale that takes the
washers down to 5 comes with the news that they are discontinued. The
sale gives `retire` a match for the washers and `reorder` a match for
the washers and one for the nuts.

```clojure
(def retire
  {:name  :retire
   :query '[:find ?item
            :where [?item :status :discontinued] [?item :minimum ?m] [(> ?m 0)]]
   :then  (fn [_ [item]] [{:db/id item :minimum 0}])})

(def sale [{:db/id 102 :stock 40} {:db/id 103 :stock 5 :status :discontinued}])

(def together (fire (session stocked [reorder approve retire]) sale))

(d/q orders (:db together)) ;; => #{["nut" 100] ["washer" 40]}
(:round together)           ;; => 2
```

All three matches acted in round 1. `reorder` read a database in which
the washers still had a minimum of 20, and ordered 40 of an item that
the warehouse no longer stocks. `retire` set the minimum to 0 in the
same transaction, too late to matter.

## The highest priority acts first { #priority }

A rule may hold an entry **`:priority`**, a number, which is `0` if
absent. CLIPS, Drools and Clara call it **salience**. In each round
`fire` takes the waiting matches whose rule has
the highest priority and leaves the others waiting. The matches it
took act as a batch, as before: each reads the same database, and
their operations make one transaction.

`fire` is the one function that changes. `rank` gives a match a sort
key: the priority, negated so that the highest sorts first, then the
rule's name and the match's row, which keep the
[fixed order](rules-session.md#order). The batch is the run of matches
at the front of the sorted list that share a priority. The engine is
now 52 lines.

```clojure
(defn fire
  "Apply a transaction, then let the waiting matches act, the highest priority
  first, until none waits."
  ([session tx] (fire session tx 16))
  ([session tx limit]
   (loop [s (transact (assoc session :round 0) tx)]
     (let [rank  (fn [[name row]] [(- (get-in s [:rules name :priority] 0)) name row])
           batch (first (partition-by (comp first rank) (sort-by rank (:waiting s))))]
       (cond
         (empty? batch)       s
         (= (:round s) limit) (throw (ex-info "The rules did not settle" s))
         :else                (recur (act s batch)))))))
```

The batch is chosen afresh in every round, from the matches that wait
at that moment. A match of high priority that a round creates
therefore acts in the next round, ahead of matches of lower priority
that have waited for longer. Priority orders the matches that act and
nothing else: the `:undo` of a match that leaves is asked inside
`transact`, whatever the priority of its rule.

## A match whose row leaves while it waits is cancelled { #cancelled }

A round's transaction can take the row of a waiting match out of its
view. `transact` removes that match from `:waiting`, and it is
**cancelled**: it never acts, so it adds no fact. Its `:undo` is not
asked either, because it did nothing to take back.

With a priority of 10, `retire` acts alone in round 1 and the two
matches of `reorder` wait. Its transaction sets the minimum of the
washers to 0, their row leaves `:reorder`, and that match is
cancelled. Round 2 has one match of `reorder` left, for the nuts, and
round 3 has the match of `approve` for their order.

```clojure
(def held
  (fire (session stocked [reorder approve (assoc retire :priority 10)]) sale))

(d/q orders (:db held)) ;; => #{["nut" 100]}
(:round held)           ;; => 3
```

The washers are never ordered. Priority did not decide that by
itself: it let `retire` change the facts first, and the change took
the other rule's match away. A rule of higher priority whose action
leaves the other's row in its view delays that match and does not
cancel it.
