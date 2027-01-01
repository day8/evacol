# Facts that a rule infers, and how the engine withdraws them

A rule's `:then` adds facts for good. They stay when the match has
gone, unless the rule has an [`:undo`](rules-acting.md#undo) that
removes them, and writing the `:undo` is the rule author's work. Many
rules state a conclusion instead: facts that hold while the match
holds, and no longer. This page gives a rule an entry `:infer` for
such facts. The engine counts the matches that support each one, adds
the fact with the first and retracts it with the last. Other engines
call this
[truth maintenance](https://www.clara-rules.org/docs/truthmaint/).

The examples continue with the warehouse: three items, each with a
stock and a minimum, and the rule `reorder`, which gives an item whose
stock is below its minimum an order for twice its minimum. A
[match](rules.md#rules) is a row of the result of a rule's query,
which the engine writes with the rule's name, as
`[:reorder [103 20]]` for the washers and their minimum.

<details markdown="1">
<summary>The engine so far, and the warehouse</summary>

These are the 52 lines of the engine as
[the page before](rules-priority.md#priority) leaves it, and the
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
```

</details>

## `:infer` returns facts that hold while the match holds { #infer }

**`:infer`** is a function of the database and a match, as `:then` is.
It returns a collection of facts, each a vector `[e a v]` of an
entity, an attribute and a value.

To withdraw a fact later, the engine has to remember two things, and
the session gains a key for each.

| Key | What it holds |
| --- | --- |
| `:inferred` | For each match that inferred facts, those facts. |
| `:support` | For each inferred fact, the number of matches that support it. |

`session` starts both empty. `act` now asks each match of the batch
for `:infer` as well as `:then`. It records the facts against the
match, counts one more supporter for each fact, and adds
`[:db/add e a v]` to the round's transaction for each fact that had no
supporter.

```clojure
(defn session
  "A database with a view for each rule, in which every match already present waits."
  [db rules]
  (let [db (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
                   db rules)]
    {:db db :rules (zipmap (map :name rules) rules) :round 0
     :waiting (set (for [{:keys [name]} rules, row (d/view db name)] [name row]))
     :inferred {} :support {}}))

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
```

`on-order` says that an item is on order while an order refers to it.
A sale takes the washers down to 5. In round 1 `reorder` places an
order, which is given the ID `104` and is a match of `on-order`. In
round 2 that match infers the status of the washers.

```clojure
(def on-order
  {:name  :on-order
   :query '[:find ?item ?order :where [?order :item ?item]]
   :infer (fn [_ [item _]]
            [[item :status :on-order]])})

(def shop (session stocked [reorder on-order]))

(def placed (fire shop [{:db/id 103 :stock 5}]))

(def status '[:find ?status :where [103 :status ?status]])

(d/q status (:db placed)) ;; => #{[:on-order]}
(:support placed)         ;; => {[103 :status :on-order] 1}
(:inferred placed)        ;; => {[:on-order [103 104]] [[103 :status :on-order]]}
```

One query defines this fact, and for a single-query conclusion a
[derived attribute](derive.md) does the same without a loop. `:infer`
comes into its own when several rules contribute to one attribute,
when a rule uses ClojureScript logic or emits facts across several
attributes, when it draws conclusions beside its other work, or when
you want `why` to explain which rule matches support a fact. Note
that `:support` tracks exact `[e a v]` facts: if a second rule or
manual edit overwrites a single-valued inferred attribute with a
different value, `:support` still counts the earlier fact until its
supporting match leaves.

## A fact goes with its last supporter { #support }

When the row of a match that acted leaves its view, the match stops
supporting what it inferred. `withdraw` takes such matches out of
`:inferred` and takes one from the count of each of their facts. A
fact that keeps a supporter stays. A fact whose count reaches zero is
an orphan: `withdraw` returns `[:db/retract e a v]` for it.

`transact` calls `withdraw` with the matches that have gone. It applies the
retractions, with what the `:undo` functions asked for, in a further
transaction before the next round. That transaction is taken in like
any other, so a match that rested on a withdrawn fact goes in its
turn.

```clojure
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
```

Suppose a buyer places a second order for washers by hand. It is a
second match of `on-order`, and a second supporter of the fact that is
already there.

```clojure
(def fact [103 :status :on-order])

(def doubled (fire placed [{:item 103 :qty 10}]))

(get (:support doubled) fact) ;; => 2
```

The first order arrives, and its entity is removed. One supporter has
gone and the fact stays.

```clojure
(def one-in (fire doubled [[:db/retractEntity 104]]))

(d/q status (:db one-in))    ;; => #{[:on-order]}
(get (:support one-in) fact) ;; => 1
```

The second order arrives, with enough washers to pass the minimum. The
last supporter has gone, and the engine retracts the fact. No rule
said how.

```clojure
(def all-in (fire one-in [[:db/retractEntity 105] {:db/id 103 :stock 55}]))

(d/q status (:db all-in)) ;; => #{}
(:support all-in)         ;; => {}
```

## `why` gives the matches behind a fact { #why }

The session's `:inferred` already answers a question that is hard to
answer from the database alone: why does this fact hold? `why` reads
it for the matches that inferred a fact. With it, the engine is now
77 lines.

```clojure
(defn why
  "The matches that support an inferred fact."
  [session fact]
  (for [[match facts] (:inferred session) :when (some #{fact} facts)] match))
```

Each match names its rule and the row that satisfied it. The fact had
two supporters after the second order, one after the first delivery
and none after the second.

```clojure
(set (why doubled fact)) ;; => #{[:on-order [103 104]] [:on-order [103 105]]}
(why one-in fact)        ;; => ([:on-order [103 105]])
(why all-in fact)        ;; => ()
```

`why` gives no match for a fact that no rule inferred, such as one
that a transaction asserted.

```clojure
(why all-in [103 :stock 55]) ;; => ()
```
