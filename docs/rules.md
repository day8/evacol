# A rules engine in 30 lines

Using EvaCol's [materialised views](views.md), you can write a rules
engine in 30 lines of ClojureScript. It is a small engine of the same
kind as [Clara](https://www.clara-rules.org/) and
[O'Doyle Rules](https://github.com/oakes/odoyle-rules): you give it
rules and facts, and it acts whenever the facts come to satisfy a
rule.

So few lines are enough because the hard part of a rules engine is
the matching, and a view already does it.

The rules here pair a condition with an action. A Datalog
[rule](query-rules.md#rules), which names a group of clauses for a query
to call, is a different thing with the same name.

## An engine matches, then acts, until nothing follows { #the-job }

A **rule** pairs a condition with an action: *when an item's stock
falls below its minimum, order more*. The condition is a pattern over
the facts, and it usually joins several of them, here an item, its
stock and its minimum. One combination of facts that satisfies the
condition is a **match**.

A **rules engine** holds a set of rules and a set of facts, and it has
two jobs.

* **Matching.** After every change to the facts, find the matches that
  appeared and the matches that went, for every rule.
* **Acting.** Carry out the action of each new match. An action
  usually adds facts, those facts can give another rule a match, and
  the engine keeps going until no rule has anything left to do.

Acting is a loop. Matching is where the cost lies. The plain way to
match is to test every condition against all the facts after every
change. That work grows with the number of facts, even when one fact
changed and one match is affected.

## Rete remembers the partial matches { #rete }

Clara and O'Doyle both match with the
[Rete algorithm](https://en.wikipedia.org/wiki/Rete_algorithm), which
Charles Forgy devised in the 1970s. Rete compiles the conditions of
the rules into a network of nodes and keeps a memory at each node.

* **A test node**, which Rete calls an alpha node, checks one fact by
  itself, such as "the attribute is `:stock`", and remembers the facts
  that passed.
* **A join node**, or beta node, pairs what arrives from two nodes
  above it, wherever the two sides agree on the variables they share.
  It remembers each
  **partial match** it has made: a combination of facts that satisfies
  the condition as far as that node.
* **The last node of a rule** receives the partial matches that have
  passed every join. Each one is a match, and the rule's action is
  due.

A new fact enters at the top of the network and travels down. At each
join it meets only the partial matches remembered on the other side,
so the work follows from that one fact and what it joins with. A
retracted fact travels the same way and removes the partial matches
that were built from it. Rete spends memory on partial matches to
avoid repeating the joins.

## Differential dataflow does the same job for a view { #views-match }

EvaCol keeps a [materialised view](views.md) current by
[differential dataflow](differential.md), and the technique does for a
query what Rete does for a rule's condition.

The view's query is compiled into a pipeline of steps, one for each
clause. A transaction enters the pipeline as signed changes: `-1` for
each fact it removed and `+1` for each fact it added. A pattern step
is a join, and it
[keeps an index](differential.md#what-a-step-retains) of the partial
matches that have reached it. A changed fact finds what it joins with
in that index, and the earlier steps do not run again. What leaves the
last step is the change to the view's result.

Each part of Rete has a counterpart.

| In Rete | In an EvaCol view |
| --- | --- |
| The network compiled from a rule's condition | The pipeline of steps compiled from a query |
| The facts that a test node remembers | The table of the attribute that a pattern names, read where it is |
| The partial matches that a join node remembers | The index that a pattern step keeps |
| A partial match passes the last join | A row enters the view, with a weight of `+1` |
| A partial match is removed from the last node | A row leaves the view, with a weight of `-1` |

Two things differ. Rete as first described takes one fact at a time,
and a view takes a whole transaction as one batch of changes. And a
view's memory is immutable and belongs to the
[database value](values.md#database-values), so a database made from
another one carries its own matches and leaves the other's alone.

With the matching done, a rules engine on EvaCol is the loop and
nothing more. [`d/with`](transaction-report.md#transaction-report) applies a
transaction and reports, for each view, the rows that entered and the
rows that left. The engine passes those rows to the rules' actions and
applies what they return, until a round returns nothing.

## The whole engine { #engine }

The code below is that engine, complete. It is an example of what
views make possible and is not part of the library.
[What the engine leaves out](#limits) lists what a complete engine
does that this one does not.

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

## A rule is a query and a function { #rules }

A rule is a map with up to four entries.

* **`:name`** is a keyword. It becomes the name of the rule's view.
* **`:query`** is the condition, written as a
  [query](queries.md#query-shape). Each row of its result is one
  match.
* **`:then`** is the action. It is a function of the database and one
  match, and it returns [transaction operations](transactions.md#transactions).
  It changes nothing itself.
* **`:undo`** is the action for a match that has gone. It is optional,
  and [`:undo` acts when a row leaves](#undo) describes it.

The two rules below manage the stock of a small warehouse. `reorder`
says that an item whose stock is below its minimum, and which no order
refers to, gets an order for twice its minimum. `approve` says that an
order for 100 units or more is marked as awaiting approval. An order
is an entity of its own, with the item it is for and a quantity.

```clojure
(def stocked
  (-> (d/empty-db {:sku      {:type :string}
                   :stock    {:type :int}
                   :minimum  {:type :int}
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

(d/view shop :reorder) ;; => #{}
```

`install` registers each query with
[`d/materialise`](views.md#materialise). Every item is above its
minimum, so `:reorder` starts with no rows.

The action of `reorder` returns a map with no `:db/id`, which
[creates a new entity](new-entities.md#new-entities). The action of
`approve` returns a map that names the order it was given, which adds
a fact to that order.

## The view reports each new match { #matching }

[`d/with`](transaction-report.md#transaction-report) applies a transaction and
returns a report. The report's `:view-changes` maps each view that
changed to its changed rows, with `1` for a row that entered the
result and `-1` for a row that left. A row that entered a rule's view
is a match that the transaction created.

A sale takes the nuts down to 40 and the washers down to 5.

```clojure
(def round-1 (d/with shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(:view-changes round-1) ;; => {:reorder {[102 50] 1 [103 20] 1}}
```

Two rows entered `:reorder`, one for each item that fell below its
minimum. The database did not run the query again to find them. It
[worked them out from the two facts that changed](differential.md),
which is why the cost of matching follows the size of the change and
not the size of the warehouse.

The action of `reorder` asks for one order per row. Applying those two
orders is a second transaction, and it has consequences of its own.

```clojure
(def round-2
  (d/with (:db-after round-1) [{:item 102 :qty 100} {:item 103 :qty 40}]))

(:view-changes round-2)
;; => {:reorder {[102 50] -1 [103 20] -1} :approve {[104] 1}}
```

Both rows left `:reorder`, because each item now has an order that
refers to it and the [negation](query-absence.md#negation) in the query no
longer holds. The order for 100 nuts was given the ID `104`, and it
entered `:approve`. The action of `approve` asks for one more fact.

```clojure
(def round-3 (d/with (:db-after round-2) [{:db/id 104 :approval :pending}]))

(:view-changes round-3) ;; => {}
```

No view gained a row, so no rule has anything to do. The database has
**settled**.

## `fire` repeats the round until no rule adds anything { #settle }

`fire` is that sequence as a loop. One pass through the loop is a
**round**, and a round has three steps.

1. **Apply the transaction** with `d/with`, and keep the new database
   and the report.
2. **Collect the actions.** `actions` goes through the rules in order.
   For each rule it takes the rows that the rule's view gained or
   lost. It calls `:then` with the new database and each row that
   entered, and `:undo` with each row that left, and gathers the
   operations returned. A rule that lacks the function is passed over.
3. **Decide.** With no operations, the database has settled and `fire`
   returns it. Otherwise the operations become the transaction of the
   next round.

`fire` reaches the same warehouse in one call.

```clojure
(def settled (fire shop rules [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(d/q '[:find ?sku ?qty
       :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]]
     settled)
;; => #{["nut" 100] ["washer" 40]}

(d/q '[:find ?sku
       :where [?order :approval :pending] [?order :item ?item] [?item :sku ?sku]]
     settled)
;; => #{["nut"]}
```

All the actions of a round go into one transaction. Each action in the
round therefore reads the same database, and the round's facts
[take effect together](transaction-report.md#order-and-atomicity). The order of
the rules does not decide which of them act. It decides only the order
of their operations within the round's transaction.

`fire` never changes the database it was given, because a
[database is a value](values.md#database-values). `shop` still has no
orders, and the caller chooses whether to keep `settled`.

```clojure
(d/q '[:find ?order :where [?order :item _]] shop) ;; => #{}
```

## A rule acts when a row enters its view { #fires-once }

An action runs for a row that entered a view. It does not run again
while the row stays. `approve` relies on this. The order for nuts
stays in `:approve` for as long as its quantity is 100, yet the rule
marked it once. When a manager grants the approval, no row enters any
view, so nothing puts `:pending` back.

```clojure
(def nut-order (ffirst (d/q '[:find ?order :where [?order :item 102]] settled)))

(def granted (fire settled rules [{:db/id nut-order :approval :granted}]))

(d/q '[:find ?state :in $ ?order :where [?order :approval ?state]]
     granted nut-order)
;; => #{[:granted]}
```

A rule acts again when its row leaves and later comes back. The
condition of `reorder` includes "no order refers to the item", so
placing the order takes the row out of the view. Suppose the washers
arrive, which removes their order, and a sale on the same day leaves
15 in stock. That is still below the minimum of 20. The row enters
`:reorder` again and the rule places a second order.

```clojure
(def first-order (ffirst (d/q '[:find ?order :where [?order :item 103]] granted)))

(def restocked
  (fire granted rules [[:db/retractEntity first-order] {:db/id 103 :stock 15}]))

(def second-order (ffirst (d/q '[:find ?order :where [?order :item 103]] restocked)))

(some? second-order)         ;; => true
(= first-order second-order) ;; => false
```

Two consequences follow from acting on rows that enter.

* **`:find` decides what counts as a new match.** A row is its values.
  `reorder` returns the item and its minimum and leaves the stock out,
  so a further fall in stock produces the same row and the rule stays
  quiet. Had `:find` included `?n`, every sale of a short item would
  be a new row and a new order.
* **Rows present at installation are not new.** `install` computes
  each view and reports nothing, so a rule does not act on the matches
  that already exist. To have the rules act on the first facts,
  install the rules on an empty database and load the facts with
  `fire`.

## `:undo` acts when a row leaves { #undo }

A match goes when a fact it rested on is retracted or changed. The
report lists the row with `-1`, and `actions` calls the rule's `:undo`
with it. `:undo` is a function of the database and the row, as
`:then` is, and it returns the operations that should follow.

Neither rule so far has one, so nothing follows when their matches go.
Suppose the order for nuts, whose approval was granted, is cut from
100 units to 60. It leaves `:approve`, and its approval stays.

```clojure
(def approval
  '[:find ?state :in $ ?order :where [?order :approval ?state]])

(d/q approval (fire granted rules [{:db/id nut-order :qty 60}]) nut-order)
;; => #{[:granted]}
```

An approval of 100 units should not carry over to a different order.
The rule below is `approve` with an `:undo` that removes the mark from
an order that no longer needs one. A rule is a map, so `assoc` makes
the variant, and it reads the view that `approve` already has.

```clojure
(def approve-while-large
  (assoc approve :undo (fn [_ [order]] [[:db/retract order :approval]])))

(d/q approval
     (fire granted [reorder approve-while-large] [{:db/id nut-order :qty 60}])
     nut-order)
;; => #{}
```

A fact that changes can take one row out of a view and put another in
within the same round. After the sale and before any order was placed,
raising the minimum for nuts from 50 to 60 replaces one row of
`:reorder` with another.

```clojure
(:view-changes (d/with (:db-after round-1) [{:db/id 102 :minimum 60}]))
;; => {:reorder {[102 50] -1 [102 60] 1}}
```

For each rule, `actions` takes the rows that left before the rows that
entered. The operations of `:undo` therefore come first in the round's
transaction, and those of `:then`
[have the last word](transaction-report.md#order-and-atomicity).

`:undo` states what to take back. The engine does not work it out,
because it keeps no record of which facts an action added.

## Rules that keep adding facts are stopped { #not-settling }

Nothing guarantees that a set of rules settles. The rule below reads
an item's stock and writes back one more. Its `:find` includes the
stock, so each new value is a new row, and each new row asks for
another value.

```clojure
(def runaway
  {:name  :runaway
   :query '[:find ?item ?n :where [?item :stock ?n]]
   :then  (fn [_ [item n]] [{:db/id item :stock (inc n)}])})

(def looping (install stocked [runaway]))

(try
  (fire looping [runaway] [{:db/id 101 :stock 501}])
  (catch :default error (ex-message error)))
;; => "The rules did not settle"
```

`fire` counts its rounds and throws when the actions of the last
allowed round still ask for more. The limit is 16 unless a fourth
argument gives another. Because no database was changed along the way,
a failed call leaves the caller where it started: `looping` still
holds the stock it was installed with.

```clojure
(d/q '[:find ?n :where [101 :stock ?n]] looping) ;; => #{[500]}
```

## What the engine leaves out { #limits }

The engine above is a demonstration. An engine that an application
could depend on, as Clara and O'Doyle are, does more.

* **Withdrawing what a rule added.** A fact that an action added
  outlives its match unless `:undo` removes it. Clara removes it
  without being told, which it calls
  [truth maintenance](https://www.clara-rules.org/docs/truthmaint/).
  For a fact that should hold exactly while a condition holds, EvaCol
  needs no rule. A [derived attribute](derive.md) is that, and the
  database adds and withdraws its facts without a loop.
* **Priority.** Every rule with a new row acts in the same round. No
  rule can go first, or prevent another from acting.
* **Effects.** An action returns facts and nothing else. Sending a
  request or writing to storage has no place in the loop, and `fire`
  does not tell the caller which rules acted.
* **A record of the rounds.** `fire` returns the settled database. It
  keeps no trace of the transactions that led there, which is what a
  developer needs when the rules do not settle.
* **A notation for rules.** A rule here is a map holding a quoted
  query and a function.
