# Adding and removing rules while a session runs

`session` takes every rule at the start. An application that switches
a rule on while it runs would have to make a new session from the
database, and in a new session
[every match waits](rules-session.md#present). Each rule would act
again on matches that it acted on long ago, and `approve` would put
`:pending` back over approvals that were granted. This page adds a
rule to a session that is running, so that only the new rule's matches
wait, and removes a rule together with what it left waiting and what
it alone supported.

The examples continue with the warehouse: three items, each with a
stock and a minimum, and the rules `reorder`, `approve` and `on-order`
of the pages before. A [match](rules.md#rules) is a row of the result
of a rule's query, which the engine writes with the rule's name, as
`[:approve [104]]`.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 86 lines of the engine as
[the page before](rules-log.md#log) leaves it, and the warehouse.
Evaluate them to run this page by itself.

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

(defn- note
  "Add entries to the log, each with the round and what became of its match."
  [s did entries]
  (update s :log into (for [entry entries] (assoc entry :round (:round s) :did did))))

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

(def on-order
  {:name  :on-order
   :query '[:find ?item ?order :where [?order :item ?item]]
   :infer (fn [_ [item _]]
            [[item :status :on-order]])})

(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])
```

</details>

## A rule that is added has its present matches wait { #add-rule }

Adding a rule is what `session` does for each of its rules: register
the query as a view, keep the rule by its name, and put the rows that
the view already holds in `:waiting`. `add-rule` does that for one
rule and a session, and `session` becomes `add-rule` applied to each
rule in turn, starting from a session with no rules.

```clojure
(defn add-rule
  "Register a rule's query as a view, and have the rows it already holds wait."
  [{:keys [db] :as s} {:keys [name query] :as rule}]
  (let [db (d/materialise db name query)]
    (-> (assoc s :db db)
        (assoc-in [:rules name] rule)
        (update :waiting into (for [row (d/view db name)] [name row])))))

(defn session
  "A database with a view for each rule, in which every match already present waits."
  [db rules]
  (reduce add-rule
          {:db db :rules {} :round 0 :waiting #{}
           :inferred {} :support {} :effects [] :log []}
          rules))
```

The session below starts with `reorder` alone. A sale takes the nuts
down to 40, and `reorder` places an order for 100, which nothing
marks.

```clojure
(def approvals '[:find ?order ?state :where [?order :approval ?state]])

(def sold (fire (session stocked [reorder]) [{:db/id 102 :stock 40}]))

(d/q orders (:db sold))    ;; => #{["nut" 100]}
(d/q approvals (:db sold)) ;; => #{}
```

`approve` is then added. The order is already in its view, so that
match waits, and the next `fire` lets it act. Nothing else waits:
`reorder` does not act a second time, and no purchase is asked for.

```clojure
(def watched (add-rule sold approve))

(:waiting watched) ;; => #{[:approve [104]]}

(def approved (fire watched []))

(d/q approvals (:db approved))           ;; => #{[104 :pending]}
(map (juxt :did :match) (:log approved)) ;; => ([:acted [:approve [104]]])
(:effects approved)                      ;; => []
```

## A rule that is removed takes its waiting matches with it { #remove-rule }

Removing a rule undoes what adding it did, and one thing more.
`remove-rule` [drops the view](view-composition.md#drop-view), forgets
the rule and takes its matches out of `:waiting`. It also calls
`withdraw` with every match of the rule that inferred facts, and
applies the retractions that come back with `transact`. The engine is
now 102 lines.

```clojure
(defn remove-rule
  "Drop a rule's view, forget its waiting matches and withdraw what it alone supported."
  [{:keys [db waiting inferred] :as s} name]
  (let [mine?    (fn [[rule]] (= rule name))
        [s back] (withdraw s (filter mine? (keys inferred)))]
    (-> (assoc s :db (d/drop-view db name) :waiting (set (remove mine? waiting)))
        (update :rules dissoc name)
        (transact back))))
```

Suppose `approve` is removed while its match still waits. The match is
forgotten, and the order is never marked.

```clojure
(def unwatched (remove-rule watched :approve))

(:waiting unwatched)                      ;; => #{}
(keys (:rules unwatched))                 ;; => (:reorder)
(d/q approvals (:db (fire unwatched []))) ;; => #{}
```

A fact that a rule's `:then` added stays when the rule is removed, as
it stays when its match goes. The rule's
[`:undo`](rules-acting.md#undo) is not asked, because no match went:
the rule did.

```clojure
(d/q approvals (:db (remove-rule approved :approve))) ;; => #{[104 :pending]}
```

To change a rule, remove it and add the new one. Every match of the
new rule waits, those that the old one acted on included, so the new
rule's `:then` and `:effect` are asked for them again. A fact that
only the old rule supported is withdrawn, and is back after the next
`fire` if the new rule infers it.

## A removed rule's inferred facts go, unless another match supports them { #withdrawn }

A fact that a rule [inferred](rules-inferred.md#infer) holds while a
match supports it. A rule that is removed has no matches, so each of
its facts loses those supporters, and a fact left with none is
retracted. `on-order` is added to the session and infers the status of
the nuts. Removing it withdraws the status.

```clojure
(def status '[:find ?item ?status :where [?item :status ?status]])

(def tracked (fire (add-rule sold on-order) []))

(d/q status (:db tracked))                         ;; => #{[102 :on-order]}
(d/q status (:db (remove-rule tracked :on-order))) ;; => #{}
```

A fact that a match of another rule also supports stays. `also` is
`on-order` under another name, which is enough to give the fact a
second supporter. With both rules in the session, removing one leaves
the fact, and [`why`](rules-inferred.md#why) names the match that
still holds it up.

```clojure
(def fact [102 :status :on-order])

(def both (fire (add-rule tracked (assoc on-order :name :also)) []))

(get (:support both) fact) ;; => 2

(def one (remove-rule both :on-order))

(d/q status (:db one)) ;; => #{[102 :on-order]}
(why one fact)         ;; => ([:also [102 104]])
```

The retractions go through `transact`, as every change to the facts
does. A match of another rule that rested on a withdrawn fact
therefore goes in its turn, and a match that the retraction creates
waits for the next `fire`. `remove-rule` leaves `:round` and `:log`
as they were, so the entry of a match that those retractions cancel,
or that goes by them, is added to the log of the last `fire`, under
that `fire`'s last round.
