# The log: what became of each match, and what it asked for

`fire` returns the settled session and says nothing of how it got
there. When an order is missing, or a fact has gone that should have
stayed, the developer needs to know which matches acted, in which
round, what each one asked for, and which matches went without acting.
This page has the engine keep that as a **log**, and has the log
survive when the rules do not settle.

The examples continue with the warehouse: three items, each with a
stock and a minimum, and the rules `reorder`, `approve`, `retire` and
`on-order` of the pages before. A [match](rules.md#rules) is a row of
the result of a rule's query, which the engine writes with the rule's
name, as `[:reorder [103 20]]`.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 78 lines of the engine as
[the page before](rules-effects.md#effects) leaves it, and the
warehouse. Evaluate them to run this page by itself.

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

(def on-order
  {:name  :on-order
   :query '[:find ?item ?order :where [?order :item ?item]]
   :infer (fn [_ [item _]]
            [[item :status :on-order]])})
```

</details>

## The log has an entry for each thing that became of a match { #log }

The session's `:log` is a vector of entries, in the order in which
things happened during the last `fire`. An entry is a map.

| Key | What it holds |
| --- | --- |
| `:match` | The match, `[rule row]`: the rule's name and a row of the result of its query. |
| `:round` | The round. Round `0` is the caller's transaction, and the rounds in which matches act count from `1`. |
| `:did` | What became of the match in that round. |

| `:did` | What happened |
| --- | --- |
| `:acted` | The match acted. |
| `:cancelled` | The round's transaction took the row out of its view while the match waited. It never acted. |
| `:gone` | The round's transaction took the row out of its view after the match had acted. Its `:undo` was asked, and each fact it inferred lost a supporter. |

`note` is new. It adds entries to the log, each stamped with the
session's round and with what became of its match. `act` notes the
matches of its batch as `:acted`. `transact` notes each row that left:
`:cancelled` if the match was waiting, `:gone` if it had acted. `fire`
empties the log before it starts. The engine is now 86 lines.

```clojure
(defn- note
  "Add entries to the log, each with the round and what became of its match."
  [s did entries]
  (update s :log into (for [entry entries] (assoc entry :round (:round s) :did did))))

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
        dropped (for [match (filter waiting left)] {:match match})
        undone  (ask s [:undo] (remove waiting left))
        s       (-> s (note :cancelled dropped) (note :gone undone))
        back    (concat (mapcat :undo undone) retractions)]
    (if (seq back) (recur s back) s)))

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
        (note :acted asked)
        (transact (concat (mapcat :then asked) adds)))))

(defn fire
  "Apply a transaction, then let the waiting matches act, the highest priority
  first, until none waits. The effects they ask for are returned, not performed."
  ([session tx] (fire session tx 16))
  ([session tx limit]
   (loop [s (transact (assoc session :round 0 :effects [] :log []) tx)]
     (let [rank  (fn [[name row]] [(- (get-in s [:rules name :priority] 0)) name row])
           batch (first (partition-by (comp first rank) (sort-by rank (:waiting s))))]
       (cond
         (empty? batch)       s
         (= (:round s) limit) (throw (ex-info "The rules did not settle" s))
         :else                (recur (act s batch)))))))
```

A sale takes the washers down to 5. The match of `reorder` acted in
round 1 and went in the same round, because the order it placed took
its row out of the view. The order is a match of `on-order`, which
acted in round 2. `brief` picks three keys out of an entry.

```clojure
(def brief (juxt :round :did :match))

(def placed (fire (session stocked [reorder on-order]) [{:db/id 103 :stock 5}]))

(count (:log placed)) ;; => 3
(map brief (take 2 (:log placed)))
;; => ([1 :acted [:reorder [103 20]]] [1 :gone [:reorder [103 20]]])
(brief (last (:log placed))) ;; => [2 :acted [:on-order [103 104]]]
```

A match that a higher priority [cancelled](rules-priority.md#cancelled)
is in the log as well, which is the one place where it can be seen.
Here the washers are discontinued in the sale that empties them, and
`retire` acts first.

```clojure
(def sale [{:db/id 102 :stock 40} {:db/id 103 :stock 5 :status :discontinued}])

(def held
  (fire (session stocked [reorder approve (assoc retire :priority 10)]) sale))

(filter (fn [entry] (= :cancelled (:did entry))) (:log held))
;; => ({:match [:reorder [103 20]] :round 1 :did :cancelled})
```

## An entry holds what the match asked for { #asked }

`ask` returns a map for each match, with the match and what each of
its rule's functions returned. `note` keeps that map as the entry. The
entry of a match that acted therefore has `:then`, `:infer` and
`:effect`, for each of those that its rule has, and the entry of a
match that is gone has `:undo` when its rule defines one. (The log
records matches going `:gone` rather than listing individual
`withdraw` retractions.)

```clojure
(def entry (first (:log placed)))

(:then entry)                 ;; => [{:item 103 :qty 40}]
(:effect entry)               ;; => [:purchase 103 40]
(:infer (last (:log placed))) ;; => [[103 :status :on-order]]
```

`approve-while-large` is `approve` with an
[`:undo`](rules-acting.md#undo) that removes the mark from an order
that is no longer large. The nuts are sold down, ordered and marked.
The order is then cut from 100 units to 60 in the caller's own
transaction, which is round `0`. The log of that `fire` has one entry,
and it holds the operation that `:undo` returned.

```clojure
(def approve-while-large
  (assoc approve :undo (fn [_ [order]] [[:db/retract order :approval]])))

(def cut
  (-> (session stocked [reorder approve-while-large])
      (fire [{:db/id 102 :stock 40}])
      (fire [{:db/id 104 :qty 60}])))

(count (:log cut)) ;; => 1
(first (:log cut))
;; => {:match [:approve [104]] :undo [[:db/retract 104 :approval]] :round 0 :did :gone}
```

## Rules that do not settle leave their log in the error { #not-settling }

A log matters most when `fire` [gives up](rules-settling.md#limit),
and a call that throws returns nothing. The error's `ex-data` is the
session as it stood at the limit. Its `:log` shows which rule kept
acting, and its `:waiting` holds the matches that were next.

The rule below reads the stock of the bolts and writes back one more.
Each new value is a new match, and each new match asks for another value.
The match for 500 bolts is present at the start, so an empty transaction
is enough to set the rule going. The limit here is 2 rounds.

```clojure
(def runaway
  {:name  :runaway
   :query '[:find ?n :where [101 :stock ?n]]
   :then  (fn [_ [n]] [{:db/id 101 :stock (inc n)}])})

(def looping (session stocked [runaway]))

(def stuck
  (try (fire looping [] 2)
       (catch :default error (ex-data error))))

(map brief (take-last 2 (:log stuck)))
;; => ([2 :acted [:runaway [501]]] [2 :gone [:runaway [501]]])
(:then (first (:log stuck))) ;; => [{:db/id 101 :stock 501}]
(:waiting stuck)             ;; => #{[:runaway [502]]}
```

The log reads as the loop ran: a match acts, asks for one more bolt,
and goes as the new stock replaces its row. The caller's session is
untouched, as ever: the database of `looping` holds the stock it began
with.

```clojure
(d/q '[:find ?n :where [101 :stock ?n]] (:db looping)) ;; => #{[500]}
```
