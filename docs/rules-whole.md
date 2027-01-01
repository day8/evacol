# The whole rules engine in 102 lines, and what it leaves out

The engine that the nine pages before this one built, a step at a
time, is 102 lines of ClojureScript. This page has it in one block. It
is an example of what [materialised views](views.md) make possible,
and is not part of the library.

## The engine { #engine }

The block needs nothing but `evacol.core`. Five of its functions are
for the caller: `session`, `fire`, `add-rule`, `remove-rule` and
`why`. The other five are private.

```clojure
(require '[evacol.core :as d])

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

(defn remove-rule
  "Drop a rule's view, forget its waiting matches and withdraw what it alone supported."
  [{:keys [db waiting inferred] :as s} name]
  (let [mine?    (fn [[rule]] (= rule name))
        [s back] (withdraw s (filter mine? (keys inferred)))]
    (-> (assoc s :db (d/drop-view db name) :waiting (set (remove mine? waiting)))
        (update :rules dissoc name)
        (transact back))))
```

## What each step added { #steps }

The matching was never written. Every step below is bookkeeping round
a view for each rule, and the two that cost most are the session,
which holds a match until it acts, and the support counts, which say
when an inferred fact has lost its last reason.

| Step | What it added | Lines after it |
| --- | --- | --- |
| [The smallest engine](rules.md#engine) | A view for each rule, and a loop | 24 |
| [`:undo`](rules-acting.md#undo) | A function for a match that goes | 25 |
| [A limit of rounds](rules-settling.md#limit) | An error for rules that never settle | 30 |
| [A session](rules-session.md#engine) | Matches that wait, matches present at the start, a fixed order | 50 |
| [Priority](rules-priority.md#priority) | An order among rules, and matches that are cancelled | 52 |
| [Inferred facts](rules-inferred.md#infer) | Support counts, withdrawal and `why` | 77 |
| [Effects](rules-effects.md#effects) | Work for the caller, as data | 78 |
| [The log](rules-log.md#log) | What became of each match, and what it asked for | 86 |
| [Rules that come and go](rules-changing.md#add-rule) | `add-rule` and `remove-rule` | 102 |

## A rule and a session, entry by entry { #entries }

A rule is a map. `:name` and `:query` are required, and every function
takes the database and a [match](rules.md#rules), which is a row of
the result of the rule's query.

| Entry | What it is |
| --- | --- |
| `:name` | A keyword. It names the rule and its view. |
| `:query` | The condition, as a [query](queries.md#query-shape). Each row of its result is a match. |
| [`:then`](rules.md#rules) | Returns transaction operations, applied when the match acts. What they add stays. |
| [`:undo`](rules-acting.md#undo) | Returns operations, applied when the row of a match that acted leaves the view. |
| [`:priority`](rules-priority.md#priority) | A number, `0` if absent. The waiting matches of the highest priority act first. |
| [`:infer`](rules-inferred.md#infer) | Returns facts `[e a v]` that hold while the match does. The engine adds and withdraws them. |
| [`:effect`](rules-effects.md#effects) | Returns a description of work for the caller. |

A rule's name is the name of a view, so it cannot be `:db/id`, the
name of an attribute or that of another rule. Its query takes no
input and is in the [relation form](query-forms.md#find-forms),
without `:keys`, `:strs` or `:syms`, since the engine takes each row
of `:view-changes` as a match. The engine
[sorts the rows](rules-session.md#order), so no column holds a map or
a set, or a number in one row and a string in another.

A session is a map as well, and `fire` returns a new one.

| Key | What it holds |
| --- | --- |
| `:db` | The database, with a view for each rule. |
| `:rules` | The rules, by name. |
| `:waiting` | The matches that have not acted yet, as a set of `[rule row]`. |
| `:round` | The number of rounds that the last `fire` took. |
| `:inferred` | For each match that inferred facts, those facts. |
| `:support` | For each inferred fact, the number of matches that support it. |
| `:effects` | What the matches that acted in the last `fire` asked the caller to do. |
| `:log` | What became of each match in the last `fire`, and what it asked for. |

## One sale through every part { #run }

The warehouse has its three items and all four rules. `reorder` orders
twice the minimum of an item that has fallen below it and asks for a
purchase. `approve` marks an order for 100 units or more. `on-order`
infers an item's status from its orders. `retire`, with a priority of
10, sets the minimum of a discontinued item to 0. One sale takes the
nuts down to 40 and the washers down to 5, and discontinues the
washers.

<details markdown="1">
<summary>The warehouse</summary>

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
  {:name     :retire
   :priority 10
   :query    '[:find ?item
               :where [?item :status :discontinued] [?item :minimum ?m] [(> ?m 0)]]
   :then     (fn [_ [item]] [{:db/id item :minimum 0}])})

(def on-order
  {:name  :on-order
   :query '[:find ?item ?order :where [?order :item ?item]]
   :infer (fn [_ [item _]]
            [[item :status :on-order]])})

(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])

(def status '[:find ?item ?status :where [?item :status ?status]])
```

</details>

```clojure
(def shop
  (-> (session stocked [reorder approve retire])
      (add-rule on-order)))

(def settled
  (fire shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5 :status :discontinued}]))

(d/q orders (:db settled)) ;; => #{["nut" 100]}
(:effects settled)         ;; => [[:purchase 102 100]]
(d/q status (:db settled)) ;; => #{[102 :on-order] [103 :discontinued]}
```

The washers were not ordered, one purchase is asked for, and the nuts
are on order. The log says how. `retire` acted first and cancelled the
match of `reorder` for the washers. `reorder` then ordered the nuts,
and the order gave `approve` and `on-order` a match each.

```clojure
(def acted (filter (fn [entry] (= :acted (:did entry))) (:log settled)))

(map (juxt :round (comp first :match)) acted)
;; => ([1 :retire] [2 :reorder] [3 :approve] [3 :on-order])

(frequencies (map :did (:log settled))) ;; => {:acted 4 :cancelled 1 :gone 2}
(why settled [102 :status :on-order])   ;; => ([:on-order [102 104]])
```

The nuts arrive. The delivery removes the order and raises the stock
in one transaction, and no rule acts. The two matches that rested on
the order are gone, and the status that one of them inferred is
withdrawn.

```clojure
(def delivered (fire settled [[:db/retractEntity 104] {:db/id 102 :stock 140}]))

(map (juxt :did :match) (:log delivered))
;; => ([:gone [:approve [104]]] [:gone [:on-order [102 104]]])

(d/q status (:db delivered)) ;; => #{[103 :discontinued]}
(:round delivered)           ;; => 0
```

## What the engine leaves out { #limits }

The 102 lines are a demonstration. An engine that an application could
depend on, as [Clara](https://www.clara-rules.org/) and
[O'Doyle Rules](https://github.com/oakes/odoyle-rules) are, does more.
The first two below were weighed for this engine and left out, because
each costs lines for a promise that it would half keep.

* **Groups in which one rule wins.** Every waiting match of the
  highest priority acts. Some engines let rules form a group in which
  one acts and the others are dropped. That is about eight lines in
  `fire`, and it would decide only among matches that wait at the same
  moment: a match that arrives a round later would still act. Here a
  rule stops another by acting first and changing the facts, as
  [`retire` does](rules-priority.md#cancelled).
* **A fact asserted by hand that a rule also infers.** An inferred
  fact is stored as any fact is, so the engine retracts it with its
  last supporter even when a transaction had asserted it too. Sparing
  it is about six lines and a query for each inferred fact, and it
  would spare only a fact that was asserted before a rule inferred it.
  Asserting a fact that the database already holds changes nothing,
  so the engine could not see a later one. Nor does it see a
  transaction, or a second rule, that replaces the value of an
  inferred single-valued attribute: `:support` goes on counting the
  earlier fact until its match goes. An attribute that rules infer is
  best left to the rules. The sale above asserts `:status` for the
  washers all the same, and does no harm only because `retire` keeps
  `on-order` from matching them.
* **Time and events.** EvaCol has no clock. A rule cannot wait, or
  match on the absence of a fact for an interval, unless the caller
  adds the time as facts.
* **Inferred entities.** `:infer` names facts about entities that
  exist. A conclusion that is a new entity, such as an order, has no
  ID until a transaction adds it, and still needs `:then` and `:undo`.
* **Shared conditions.** Each rule's view does its own matching. Two
  rules with a common condition match it twice, unless the common part
  is made [a view that both read](view-composition.md#composing-views).
* **A notation for rules.** A rule is a map holding a quoted query and
  functions, where Clara and O'Doyle give a rule a form of its own.
