# Effects: work for the caller, returned as data

Some of what a rule calls for lies outside the database. An order
placed in the warehouse's books also has to reach a supplier, and no
transaction can send it. A rule's function could send it, but a rule's
function runs inside the loop, and the loop can still
[give up](rules-settling.md#limit). The caller would keep the session
they had, with no order in it, and the supplier would have one.

This page gives a rule an entry `:effect`, which describes the work
and does not do it. `fire` gathers the descriptions and returns them
with the session.

The examples continue with the warehouse: three items, each with a
stock and a minimum, and the rules `reorder`, which orders twice the
minimum of an item that has fallen below it, `approve`, which marks a
large order as awaiting approval, and `retire`, which sets the minimum
of a discontinued item to 0. A [match](rules.md#rules) is a row of
the result of a rule's query, which the engine writes with the rule's
name, as `[:reorder [102 50]]`.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 77 lines of the engine as
[the page before](rules-inferred.md#why) leaves it, and the warehouse
without `reorder`, which this page defines. Evaluate them to run this
page by itself.

```clojure
(require '[evacol.core :as d])

(defn session
  "A database with a view for each rule, in which every match already present waits."
  [db rules]
  (let [db (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
                   db rules)]
    {:db db :rules (zipmap (map :name rules) rules) :round 0
     :waiting (set (for [{:keys [name]} rules, row (d/view db name)] [name row]))
     :inferred {} :support {}}))

(defn- ask
  "Call the named functions of each match's rule. Returns a map for each match."
  [{:keys [db rules]} entries matches]
  (for [[name row :as match] matches]
    (into {:match match}
          (for [entry entries :let [f (get-in rules [name entry])] :when f]
            [entry (f db row)]))))

(defn- withdraw
  "Take matches out of the support of the facts they inferred. Returns the session
  and a retraction for each fact left with no support."
  [{:keys [inferred support] :as s} matches]
  (let [lost    (frequencies (mapcat inferred matches))
        orphans (for [[fact n] lost :when (= n (support fact))] fact)]
    [(assoc s :inferred (reduce dissoc inferred matches)
              :support  (reduce dissoc (merge-with - support lost) orphans))
     (for [[e a v] orphans] [:db/retract e a v])]))

(defn- transact
  "Apply a transaction. Rows that entered a view wait. Rows that left stop waiting
  and stop supporting facts. What the :undo of those that had acted asks for, and
  the retraction of each fact left with no support, is applied in turn."
  [{:keys [db rules waiting] :as s} tx]
  (let [{:keys [db-after view-changes]} (d/with db tx)
        changed (for [name (keys rules), [row weight] (get view-changes name)]
                  [weight [name row]])
        left    (sort (for [[weight match] changed :when (neg? weight)] match))
        entered (for [[weight match] changed :when (pos? weight)] match)
        s       (assoc s :db db-after
                         :waiting (into (reduce disj waiting left) entered))
        [s retractions] (withdraw s left)
        undone  (ask s [:undo] (remove waiting left))
        back    (concat (mapcat :undo undone) retractions)]
    (if (seq back) (recur s back) s)))

(defn- act
  "Let a batch of matches act on the same database: record what they infer, and
  apply what they ask for as one transaction."
  [{:keys [support] :as s} batch]
  (let [asked    (ask s [:then :infer] batch)
        inferred (for [{:keys [match infer]} asked :when infer] [match infer])
        facts    (mapcat :infer asked)
        adds     (for [[e a v] (remove support facts)] [:db/add e a v])]
    (-> (update s :waiting #(reduce disj % batch))
        (update :round inc)
        (update :inferred into inferred)
        (update :support #(merge-with + % (frequencies facts)))
        (transact (concat (mapcat :then asked) adds)))))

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

(defn why
  "The matches that support an inferred fact."
  [session fact]
  (for [[match facts] (:inferred session) :when (some #{fact} facts)] match))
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

(def approve
  {:name  :approve
   :query '[:find ?order
            :where
            [?order :qty ?qty]
            [(>= ?qty 100)]]
   :then  (fn [_ [order]]
            [{:db/id order :approval :pending}])})

(def retire
  {:name  :retire
   :query '[:find ?item
            :where [?item :status :discontinued] [?item :minimum ?m] [(> ?m 0)]]
   :then  (fn [_ [item]] [{:db/id item :minimum 0}])})

(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])
```

</details>

## `:effect` describes work, and `fire` returns the descriptions { #effects }

**`:effect`** is a function of the database and a match, as `:then`
is. Unlike `:then`, `:undo` and `:infer` (which return collections of
operations or facts), `:effect` returns a single value describing work
to be done — or `nil` for no effect, since `act` gathers them with
`keep` — in whatever form the caller will understand. `reorder` now
has one. Its `:then` records the order in the database, and its
`:effect` asks for a purchase.

```clojure
(def reorder
  {:name   :reorder
   :query  '[:find ?item ?minimum
             :where
             [?item :stock ?n]
             [?item :minimum ?minimum]
             [(< ?n ?minimum)]
             (not [_ :item ?item])]
   :then   (fn [_ [item minimum]] [{:item item :qty (* 2 minimum)}])
   :effect (fn [_ [item minimum]] [:purchase item (* 2 minimum)])})
```

Two functions change. `act` asks each match of the batch for its
`:effect` with the rest, and adds what it returns to the session's
`:effects`. `fire` empties `:effects` before it starts, so the key
holds the effects of one call. The engine is now 78 lines.

```clojure
(defn- act
  "Let a batch of matches act on the same database: record what they infer and
  the effects they ask for, and apply their operations as one transaction."
  [{:keys [support] :as s} batch]
  (let [asked    (ask s [:then :infer :effect] batch)
        inferred (for [{:keys [match infer]} asked :when infer] [match infer])
        facts    (mapcat :infer asked)
        adds     (for [[e a v] (remove support facts)] [:db/add e a v])]
    (-> (update s :waiting #(reduce disj % batch))
        (update :round inc)
        (update :inferred into inferred)
        (update :support #(merge-with + % (frequencies facts)))
        (update :effects into (keep :effect asked))
        (transact (concat (mapcat :then asked) adds)))))

(defn fire
  "Apply a transaction, then let the waiting matches act, the highest priority
  first, until none waits. The effects they ask for are returned, not performed."
  ([session tx] (fire session tx 16))
  ([session tx limit]
   (loop [s (transact (assoc session :round 0 :effects []) tx)]
     (let [rank  (fn [[name row]] [(- (get-in s [:rules name :priority] 0)) name row])
           batch (first (partition-by (comp first rank) (sort-by rank (:waiting s))))]
       (cond
         (empty? batch)       s
         (= (:round s) limit) (throw (ex-info "The rules did not settle" s))
         :else                (recur (act s batch)))))))
```

A sale takes the nuts down to 40 and the washers down to 5. The
settled session holds the two orders, and a purchase to make for each.

```clojure
(def shop (session stocked [reorder approve]))
(def settled (fire shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q orders (:db settled)) ;; => #{["nut" 100] ["washer" 40]}
(:effects settled)         ;; => [[:purchase 102 100] [:purchase 103 40]]
```

`:effects` is a vector, in the order in which the matches acted: round
by round, and within a round in the
[fixed order](rules-session.md#order) of the batch.

The next `fire` starts `:effects` empty. A delivery of bolts gives no
rule a match, and asks for nothing.

```clojure
(:effects (fire settled [{:db/id 101 :stock 900}])) ;; => []
```

## Only a match that acts asks for an effect { #acted }

`:effect` is called when a match acts, with `:then`. A match that is
[cancelled](rules-priority.md#cancelled) never acts, so it asks for
nothing. Suppose the sale comes with the news that the washers are
discontinued, and `retire` has a priority of 10. It acts first, the
match of `reorder` for the washers is cancelled, and one purchase is
asked for where the sale above asked for two.

```clojure
(def sale [{:db/id 102 :stock 40} {:db/id 103 :stock 5 :status :discontinued}])

(def held
  (fire (session stocked [reorder approve (assoc retire :priority 10)]) sale))

(:effects held) ;; => [[:purchase 102 100]]
```

A call of `fire` that throws returns no session, and so no effects.
Nothing has been sent that the facts do not record. `:undo` does not
emit effects directly; when cancelling a match requires compensating
external work, `:undo` can assert a state fact (such as
`:cancel-requested`) and another rule's `:effect` can describe the
cancellation.

## The caller performs the effects { #perform }

The engine attaches no meaning to an effect. Once `fire` has returned,
the caller goes through `:effects` and does the work, in its own code
and at a time of its choosing. Here the work is to write a line for
each purchase into an outbox.

```clojure
(def outbox (atom []))

(doseq [[kind item qty] (:effects settled)]
  (when (= kind :purchase)
    (swap! outbox conj (str "Order " qty " of item " item))))

@outbox ;; => ["Order 100 of item 102" "Order 40 of item 103"]
```

Because a rule's functions only return data, `fire` can be called
again with the same session and the same transaction, and it returns
the same facts and the same effects. A test compares them with `=`,
and nothing has to be intercepted.

```clojure
(= (:effects settled)
   (:effects (fire shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}])))
;; => true
```
