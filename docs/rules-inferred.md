# Facts that a rule infers: support, withdrawal, the log and rules that never settle

A rule's `:then` adds facts for good. They stay when the match has
gone, unless the rule has an [`:undo`](rules-acting.md#undo) that
removes them. In the engine of
[A fuller rules engine in 65 lines](rules-fuller.md) a rule may also
carry `:infer`, which states a conclusion: facts that hold while the
match holds. The engine counts the matches that support each such
fact, adds the fact with the first and retracts it with the last.
Other engines call this
[truth maintenance](https://www.clara-rules.org/docs/truthmaint/).

In that engine a **session** is a map that holds the database, the
rules and the matches waiting to act. A match is written `[rule row]`:
the rule's name and a row of the view that holds the rule's query.
`fire` takes a session and a transaction and returns a new session. It
applies the transaction, then lets the waiting matches act in rounds
until none waits. The examples continue with the
[warehouse](rules-fuller.md#session) of that page: three items, each
with a stock and a minimum, and the rule `reorder`, which gives an
item whose stock is below its minimum an order for twice its minimum.

<details markdown="1">
<summary>The engine, which the examples call</summary>

These are the 65 lines of [the engine](rules-fuller.md#engine), as
that page lists them.

```clojure
(require '[evacol.core :as d])

(defn session
  "A database with a view for each rule, in which every match already present waits."
  [db rules]
  (let [db (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
                   db rules)]
    {:db db :rules (zipmap (map :name rules) rules)
     :waiting (set (for [{:keys [name]} rules, row (d/view db name)] [name row]))
     :inferred {} :support {} :effects [] :log []}))

(defn- ask
  "Call one function of the rules, :then for one, with each match whose rule has it."
  [{:keys [db rules]} entry matches]
  (into {} (for [[name row :as match] matches
                 :let [f (get-in rules [name entry])] :when f]
             [match (f db row)])))

(defn- transact
  "Apply a transaction. Rows that entered a view wait. Rows that left stop waiting
  and stop supporting facts, and a fact left with no support is retracted in turn."
  [{:keys [db rules waiting inferred support log] :as s} tx round]
  (let [{:keys [db-after view-changes]} (d/with db tx)
        changed (for [name (keys rules), [row weight] (get view-changes name)]
                  [weight [name row]])
        left    (for [[weight match] changed :when (neg? weight)] match)
        entered (for [[weight match] changed :when (pos? weight)] match)
        lost    (frequencies (mapcat inferred left))
        orphans (for [[fact n] lost :when (= n (support fact))] fact)
        events  (for [match left] [round (if (waiting match) :cancelled :gone) match])
        s       (assoc s :db db-after, :log (into log events)
                         :waiting  (into (reduce disj waiting left) entered)
                         :inferred (reduce dissoc inferred left)
                         :support  (reduce dissoc (merge-with - support lost) orphans))
        back    (concat (mapcat val (ask s :undo (remove waiting left)))
                        (for [[e a v] orphans] [:db/retract e a v]))]
    (if (seq back) (recur s back round) s)))

(defn fire
  "Apply a transaction, then let the waiting matches act, the highest priority
  first, until none waits. The effects they ask for are returned, not performed."
  ([session tx] (fire session tx 16))
  ([session tx limit]
   (loop [s (transact (assoc session :effects [] :log []) tx 0), round 1]
     (let [priority (fn [[name]] (get-in s [:rules name :priority] 0))
           batch    (first (partition-by priority (sort-by priority > (:waiting s))))
           inferred (ask s :infer batch)
           facts    (mapcat val inferred)
           adds     (for [[e a v] (remove (:support s) facts)] [:db/add e a v])
           ops      (concat (mapcat val (ask s :then batch)) adds)]
       (cond
         (empty? batch)  s
         (> round limit) (throw (ex-info "The rules did not settle" s))
         :else (recur (-> s (update :waiting #(reduce disj % batch))
                            (update :inferred merge inferred)
                            (update :support #(merge-with + % (frequencies facts)))
                            (update :effects into (keep val (ask s :effect batch)))
                            (update :log into (for [match batch] [round :acted match]))
                            (transact ops round))
                      (inc round)))))))

(defn why
  "The matches that support an inferred fact."
  [session fact]
  (for [[match facts] (:inferred session) :when (some #{fact} facts)] match))
```

</details>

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
```

## `:infer` returns facts that hold while the match holds { #infer }

`:infer` is a function of the database and a match, as `:then` is. It
returns a collection of facts, each a vector `[e a v]` of an entity,
an attribute and a value.

When a match acts, `fire` records the facts it inferred against the
match, in the session's `:inferred`, and counts one more supporter for
each fact, in `:support`. A fact that had no supporter is added by
`[:db/add e a v]` in the round's transaction.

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
```

One query defines this fact, and for such a fact a
[derived attribute](derive.md) does the same without a loop. `:infer`
is for a conclusion that a rule draws beside its other work.

## A fact goes with its last supporter { #support }

When a match that acted has gone, `transact` takes one from the count
of each fact it inferred. A fact that keeps a supporter stays. A fact
whose count reaches zero is retracted by `[:db/retract e a v]`, in a
transaction that is applied before the next round.

`why` gives the matches that support a fact. Suppose a buyer places a
second order for washers by hand. It is a second match of `on-order`,
and a second supporter of the fact that is already there.

```clojure
(def fact [103 :status :on-order])

(def doubled (fire placed [{:item 103 :qty 10}]))

(why doubled fact) ;; => [[:on-order [103 104]] [:on-order [103 105]]]
```

The first order arrives, and its entity is removed. One supporter has
gone and the fact stays.

```clojure
(def one-in (fire doubled [[:db/retractEntity 104]]))

(d/q status (:db one-in)) ;; => #{[:on-order]}
(why one-in fact)         ;; => [[:on-order [103 105]]]
```

The second order arrives, with enough washers to pass the minimum. The
last supporter has gone, and the engine retracts the fact. No rule
said how.

```clojure
(def all-in (fire one-in [[:db/retractEntity 105] {:db/id 103 :stock 55}]))

(d/q status (:db all-in)) ;; => #{}
(why all-in fact)         ;; => []
```

## The log records what became of each match { #log }

The session's `:log` holds an entry `[round what match]` for each
match that something happened to in the last `fire`. Round `0` is the
caller's transaction, and the rounds in which matches act count from
`1`.

| `what` | What happened |
| --- | --- |
| `:acted` | The match acted in this round. |
| `:cancelled` | The round's transaction took the row out of its view while the match waited. It never acted. |
| `:gone` | The round's transaction took the row out of its view after the match had acted. Its `:undo` was asked, and each fact it inferred lost a supporter. |

The match of `reorder` acted in round 1 and went in the same round,
because the order it placed took its row out of the view. The last
delivery removed an order in the caller's own transaction, so its
entry is of round `0`.

```clojure
(take 2 (:log placed))
;; => [[1 :acted [:reorder [103 20]]] [1 :gone [:reorder [103 20]]]]
(last (:log placed)) ;; => [2 :acted [:on-order [103 104]]]
(:log all-in)        ;; => [[0 :gone [:on-order [103 105]]]]
```

[A match that a higher priority cancelled](rules-fuller.md#priority)
is logged as `:cancelled`.

## Rules that do not settle leave their session in the error { #not-settling }

Nothing guarantees that a set of rules settles. `fire` counts its
rounds and throws when matches still wait after the last round it
allows. The limit is 16 rounds unless a third argument gives another.

The error's `ex-data` is the session as it stood when `fire` gave up.
Its `:log` shows which rule kept acting, and its `:waiting` holds the
matches that were next.

The rule below reads the stock of the bolts and writes back one more.
Each new value is a new row, and each new row asks for another value.
The row for 500 bolts is present at the start, so an empty transaction
is enough to set the rule going.

```clojure
(def runaway
  {:name  :runaway
   :query '[:find ?n :where [101 :stock ?n]]
   :then  (fn [_ [n]] [{:db/id 101 :stock (inc n)}])})

(def looping (session stocked [runaway]))

(def stuck
  (try (fire looping [] 2)
       (catch :default error error)))

(ex-message stuck) ;; => "The rules did not settle"

(take-last 2 (:log (ex-data stuck)))
;; => [[2 :acted [:runaway [501]]] [2 :gone [:runaway [501]]]]
(:waiting (ex-data stuck)) ;; => #{[:runaway [502]]}
```

A call that throws leaves the caller where they started. `looping` is
the session it was, and its database holds the stock it began with.

```clojure
(d/q '[:find ?n :where [101 :stock ?n]] (:db looping)) ;; => #{[500]}
```

## What the engine leaves out { #limits }

The 65 lines are a demonstration, as the 30 are. An engine that an
application could depend on, as [Clara](https://www.clara-rules.org/)
and [O'Doyle Rules](https://github.com/oakes/odoyle-rules) are, does
more.

* **Rules added and removed while a session runs.** `session` takes
  every rule at the start. Adding one later would register its view
  and queue its rows. Removing one would
  [drop its view](view-composition.md#drop-view), forget its waiting
  matches and withdraw what it alone supported.
* **Groups in which one rule wins.** Every waiting match of the
  highest priority acts. A rule stops another only by changing the
  facts so that the other's row leaves its view.
* **Time and events.** EvaCol has no clock. A rule cannot wait, or
  match on the absence of a fact for an interval, unless the caller
  adds the time as facts.
* **Inferred entities.** `:infer` names facts about entities that
  exist. A conclusion that is a new entity, such as an order, has no
  ID until a transaction adds it, and still needs `:then` and `:undo`.
  An inferred fact is also stored as any fact is, so a fact that was
  asserted by hand as well goes with its last supporter.
* **Shared conditions.** Each rule's view does its own matching. Two
  rules with a common condition match it twice, unless the common part
  is made [a view that both read](view-composition.md#composing-views).
* **A notation for rules.** A rule is a map holding a quoted query and
  functions.
