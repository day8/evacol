# A fuller rules engine in 65 lines

The engine of [A rules engine in 30 lines](rules.md) passes a database
round a loop, and the settled database is all that it returns. The
engine on this page passes a **session** round the loop: a plain
immutable value that holds the database, the rules, the matches
waiting to act, the facts that each match supports and a log.

With that much kept, 65 lines supply most of
[what the 30 lines leave out](rules-acting.md#limits). A rule acts on
the matches that were present before it. A rule of higher priority
acts first, and can cancel a match of lower priority. A fact that a
rule inferred is withdrawn when the last match behind it goes. An
effect is returned to the caller as data. The engine is still an
example of what [materialised views](views.md) make possible, and is
not part of the library.

## The whole engine { #engine }

The matching is done as the 30 lines do it. Each rule's query is a
view, [`d/with`](transaction-report.md#transaction-report) applies a
transaction, and the report's
[`:view-changes`](view-transactions.md#view-changes) marks each row
that entered a view with `1` and each row that left with `-1`. A row
of a rule's view is a match. The engine writes a **match** as a pair
`[rule row]`, the rule's name and the row.

The engine differs in what becomes of a match. A row that entered a
view is not acted on at once. It joins the session's `:waiting` set,
and `fire` decides which waiting matches act next. Five functions
divide the work.

* **`session`** registers each rule's query as a view and puts every
  row that a view already holds in `:waiting`.
* **`transact`** applies one transaction and takes in its report. A
  row that entered waits. A row that left stops waiting, if it had not
  acted. If it had acted, its rule's `:undo` is asked and the facts it
  inferred lose a supporter. A fact with no supporter left is
  retracted by a further transaction, taken in the same way.
* **`fire`** applies the caller's transaction and then repeats a
  **round**: the waiting matches of the highest priority act on the
  same database, and what they ask for is applied as one transaction.
  When no match waits, it returns the session.
* **`ask`** calls one function of the rules, `:then` for one, with
  each match whose rule has it.
* **`why`** gives the matches that support an inferred fact.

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

## A session is a value, and `fire` returns a new one { #session }

`session` takes a database and a vector of rules and returns a map.
`fire` takes a session and a transaction and returns another session.
Nothing is changed in place, so the session that the caller passed in
is as it was, which is how a
[database value](values.md#database-values) behaves.

| Key | What it holds |
| --- | --- |
| `:db` | The database, with a view for each rule. |
| `:rules` | The rules, by name. |
| `:waiting` | The matches that have not acted yet, as a set. |
| `:inferred` | For each match that inferred facts, those facts. |
| `:support` | For each inferred fact, the number of matches that support it. |
| `:effects` | What the matches that acted in the last `fire` asked the caller to do. |
| `:log` | What became of each match in the last `fire`. |

A rule is still a map, and `:name`, `:query`, `:then` and `:undo` mean
what they mean [to the 30 lines](rules.md#rules). Three entries are
new, and all three are optional.

* **`:priority`** is a number, `0` if absent. Matches of a higher
  priority act in an earlier round.
* **`:infer`** is a function of the database and a match. It returns
  facts that hold while the match holds, and
  [the engine withdraws them](rules-inferred.md#infer).
* **`:effect`** is a function of the database and a match. It returns
  a description of work to be done outside the database.

The warehouse is the one that the 30 lines manage, with one more
attribute, `:status`. `reorder` gives an item whose stock is below its
minimum, and which no order refers to, an order for twice its minimum.
It now has an `:effect` as well. `approve` marks an order for 100
units or more as awaiting approval. A sale takes the nuts down to 40
and the washers down to 5.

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
   :query '[:find ?order :where [?order :qty ?qty] [(>= ?qty 100)]]
   :then  (fn [_ [order]] [{:db/id order :approval :pending}])})

(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])

(def shop (session stocked [reorder approve]))
(def settled (fire shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q orders (:db settled)) ;; => #{["nut" 100] ["washer" 40]}
(d/q orders (:db shop))    ;; => #{}
```

`settled` holds the two orders that `reorder` placed. `shop` holds
none: it is the session it was before the sale.

## A match that is already present waits to act { #present }

`d/materialise` computes a view and reports nothing, so the 30 lines
[do not act](rules-acting.md#fires-once) on a match that existed when
the rules were installed. `session` reads each new view with `d/view`
and puts its rows in `:waiting`, where the next `fire` finds them.

In `low` the washers are below their minimum before any rule exists.
The session made from it has that match waiting, and a `fire` with an
empty transaction lets it act.

```clojure
(def low (d/db-with stocked [{:db/id 103 :stock 5}]))
(def opened (session low [reorder approve]))

(:waiting opened) ;; => #{[:reorder [103 20]]}

(def caught-up (fire opened []))
(d/q orders (:db caught-up)) ;; => #{["washer" 40]}
(:waiting caught-up)         ;; => #{}
```

## `:effect` describes work for the caller { #effects }

Work that lies outside the database, such as sending a purchase order
to a supplier, cannot be applied by a transaction. Nor should a rule
do it inside the loop, because `fire` can still
[give up](rules-inferred.md#not-settling) and leave the caller with
the session they had.

`:effect` returns a description of the work, as data. `fire` calls it
for each match that acts and gathers the descriptions under
`:effects`. It performs none of them: that is for the caller, once
`fire` has returned. Matches that act in one round come in no fixed
order, so the example compares a set.

```clojure
(set (:effects settled)) ;; => #{[:purchase 102 100] [:purchase 103 40]}
```

`:effects` holds the effects of one `fire`, and the next `fire` starts
it empty. A delivery of bolts gives no rule a match, and asks for
nothing.

```clojure
(:effects (fire settled [{:db/id 101 :stock 900}])) ;; => []
```

## The highest priority acts first and can cancel a match { #priority }

In each round `fire` takes the waiting matches whose rule has the
highest priority and leaves the others waiting. The matches it took
act as a batch, as every match does in the 30 lines: each reads the
same database, and their operations make one transaction. The
session's [`:log`](rules-inferred.md#log) has an entry
`[round what match]` for each match that acted. The sale gave
`reorder` two matches, and both acted in round 1.

```clojure
(for [[round what [rule]] (:log settled) :when (= what :acted)] [round rule])
;; => [[1 :reorder] [1 :reorder] [2 :approve]]
```

A round's transaction can take the row of a waiting match out of its
view. That match is **cancelled**: it leaves `:waiting` without having
acted, so it adds no fact and asks for no effect.

`retire` says that a discontinued item has no minimum. Suppose the
sale that empties the washers comes with the news that they are
discontinued. With no priority, `retire` and `reorder` act in the same
round, and the washers are ordered all the same.

```clojure
(def retire
  {:name  :retire
   :query '[:find ?item
            :where [?item :status :discontinued] [?item :minimum ?m] [(> ?m 0)]]
   :then  (fn [_ [item]] [{:db/id item :minimum 0}])})

(def sale [{:db/id 102 :stock 40} {:db/id 103 :stock 5 :status :discontinued}])

(def together (fire (session stocked [reorder approve retire]) sale))

(d/q orders (:db together)) ;; => #{["nut" 100] ["washer" 40]}
```

With a priority of 10, `retire` acts in round 1 and the two matches of
`reorder` wait. Its transaction sets the minimum of the washers to 0,
their row leaves `:reorder`, and that match is cancelled. Round 2 has
one match of `reorder` left, for the nuts. The washers are never
ordered, no purchase is asked for, and the log has the cancelled
match.

```clojure
(def held
  (fire (session stocked [reorder approve (assoc retire :priority 10)]) sale))

(d/q orders (:db held)) ;; => #{["nut" 100]}
(:effects held)         ;; => [[:purchase 102 100]]

(filter (fn [[_ what]] (= what :cancelled)) (:log held))
;; => [[1 :cancelled [:reorder [103 20]]]]
```
