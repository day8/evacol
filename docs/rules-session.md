# A session: a value in which matches wait to act

The [30 lines](rules-settling.md#engine) pass a database round a loop.
A match exists in them only as a row in one round's report, and it
acts in the next round or never. Two things follow. A match that was
present before the rules were installed
[never acts](rules-acting.md#fires-once), because no report lists it.
And no match can be held back while another acts, because nothing
holds a match from one round to the next.

This page rewrites the engine round a **session**: a plain immutable
value that holds the database, the rules and the matches that are
waiting to act. Every function changes, so the engine is shown whole.
It is now 50 lines.

## The engine keeps the matches that have not acted { #engine }

The matching is done as before. Each rule's query is a view,
[`d/with`](transaction-report.md#transaction-report) applies a
transaction, and the report's
[`:view-changes`](view-transactions.md#view-changes) marks each row
that entered a view with `1` and each row that left with `-1`. A
[match](rules.md#rules) is still a row of the result of a rule's
query. The engine now writes it with the rule's name, as a pair
`[rule row]` such as `[:reorder [102 50]]`.

The engine differs in what becomes of a match. A new match is not
acted on at once. It joins the session's `:waiting` set,
and `fire` decides which waiting matches act next. CLIPS and Drools
call such a set the **agenda**. Five functions divide the work.

* **`session`** registers each rule's query as a view and puts every
  row that a view already holds in `:waiting`, as a match.
* **`ask`** calls functions of the rules. It takes a vector of entry
  keys, such as `[:then]`, and some matches, and returns a map for each
  match holding `:match` and what each function returned (designed so
  later steps can request `:then`, `:infer` and `:effect` together and
  feed the maps straight into a log).
* **`transact`** applies one transaction and takes in its report. A
  match whose row entered a view waits. A match whose row left stops
  waiting, if it had not acted. If it had acted, its rule's
  [`:undo`](rules-acting.md#undo)
  is asked immediately, and what the `:undo` functions return is
  applied by a further transaction before the next round (unlike the
  30-line engine, `:undo` runs inside `transact` before any `:then`
  and outside `:round` and the round limit).
* **`act`** lets a batch of matches act. They stop waiting, each
  `:then` reads the same database, and what they return is applied as
  one transaction.
* **`fire`** applies the caller's transaction and then repeats a
  **round**, in which every waiting match acts, until no match waits.
  At the [limit of rounds](rules-settling.md#limit) it throws, and the
  error's data is the session as it stood.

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
| `:round` | The number of rounds that the last `fire` took. |

A rule is the map it was, with `:name`, `:query`, `:then` and
optionally `:undo`. The session holds the rules, so `fire` is no
longer passed them. The warehouse is the one of the pages before:
three items, the rule `reorder`, which orders twice the minimum of an
item that has fallen below it, and the rule `approve`, which marks an
order for 100 units or more as awaiting approval. A sale takes the
nuts down to 40 and the washers down to 5.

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
```

</details>

```clojure
(def orders
  '[:find ?sku ?qty :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]])

(def shop (session stocked [reorder approve]))
(def settled (fire shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q orders (:db settled)) ;; => #{["nut" 100] ["washer" 40]}
(d/q orders (:db shop))    ;; => #{}
(:round settled)           ;; => 2
(:waiting settled)         ;; => #{}
```

`settled` holds the two orders that `reorder` placed in round 1, and
in round 2 `approve` marked the larger one. `shop` holds no order: it
is the session it was before the sale.

## A match that is already present waits to act { #present }

`d/materialise` computes a view and reports nothing, which is why the
30 lines do not act on a match that existed when the rules were
installed. `session` reads each new view with
[`d/view`](views.md#reading-a-view) and puts its rows in `:waiting`
as matches, where the next `fire` finds them.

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

A match leaves `:waiting` in one of two ways. It acts, in `act`. Or
its row leaves the view first, in `transact`, and it never acts. A
match is therefore in one of three states: it waits, it has acted and
its row is still in the view, or it is gone. `:undo` is for the
second kind, and `transact` tells the two apart by whether the match
was waiting when its row left.

## The matches of a round act in a fixed order { #order }

`:waiting` is a set, and the order in which a set gives up its members
is not one to rely on. `fire` sorts the waiting matches, by the name
of the rule and then by the row, and `transact` sorts the rows that
left in the same way. The operations of a round are therefore in the
same order on every run, and so is what depends on that order. A new
entity takes the next free ID. The match `[:reorder [102 50]]` sorts
before `[:reorder [103 20]]`, so the order for nuts is `104` every
time.

```clojure
(d/q '[:find ?order ?sku :where [?order :item ?item] [?item :sku ?sku]]
     (:db settled))
;; => #{[104 "nut"] [105 "washer"]}
```

The sort in both `fire` and `transact` compares rows with `compare`,
so the rows of one rule must be comparable with each other: avoid
maps, sets, pulled columns, or a column that holds a number in one
row and a string in another, any of which makes `sort` throw.
