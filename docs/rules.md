# A rules engine is a view for each rule and a loop

Using EvaCol's [materialised views](views.md), you can write a rules
engine in 30 lines of ClojureScript. It is a small engine of the same
kind as [Clara](https://www.clara-rules.org/) and
[O'Doyle Rules](https://github.com/oakes/odoyle-rules): you give it
rules and facts, and it acts whenever the facts come to satisfy a
rule.

So few lines are enough because the hard part of a rules engine is
the matching, and a view already does it.

This page and the nine after it build the engine one step at a time,
on one small warehouse. This page has the smallest engine that does
the job, in 24 lines. The next two bring it to
[the 30 lines](rules-settling.md#engine), which can take back what a
rule did and stop rules that never settle. The last has
[an engine of 102 lines](rules-whole.md) with sessions, priorities,
inferred facts, effects, a log and adding or removing rules at runtime.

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
clause. A transaction enters the pipeline as signed changes: each fact
with a **weight**, `-1` if the transaction removed it and `+1` if it
added it. A pattern step is a join, and it
[keeps an index](maintain-joins.md#what-a-step-retains) of the partial
matches that have reached it. A changed fact finds what it joins with
in that index, and the earlier steps do not run again. What leaves the
last step is the change to the view's result, signed in the same way.

Each part of Rete has a counterpart.

| In Rete | In an EvaCol view |
| --- | --- |
| The network compiled from a rule's condition | The pipeline of steps compiled from a query |
| The facts that a test node remembers | The facts of the attribute that a pattern names, read from the database where they are |
| The partial matches that a join node remembers | The index that a pattern step keeps |
| A partial match passes the last join | A row enters the view, with a weight of `+1` |
| A partial match is removed from the last node | A row leaves the view, with a weight of `-1` |

Two things differ. Rete as first described takes one fact at a time,
and a view takes a whole transaction as one batch of changes. And a
view's memory is immutable and belongs to the
[database value](values.md#database-values), so a database made from
another one carries its own matches and leaves the other's alone.

## The smallest engine { #engine }

With the matching done, a rules engine on EvaCol is the loop and
nothing more. [`d/with`](transaction-report.md#transaction-report)
applies a transaction and returns a report. The report's
[`:view-changes`](view-transactions.md#view-changes) maps each view
that changed to its changed rows, with `1` for a row that entered the
result and `-1` for a row that left.
The engine keeps a view for each rule. A row that entered a rule's
view is a new match, and the engine passes each new match to the
rule's action and applies what the actions return, until they return
nothing.

The code below is that engine, in 24 lines. It is an example of what
views make possible and is not part of the library.

```clojure
(require '[evacol.core :as d])

(defn install
  "Register the query of each rule as a view."
  [db rules]
  (reduce (fn [db {:keys [name query]}] (d/materialise db name query))
          db rules))

(defn- actions
  "What the rules ask for, given the rows each view gained."
  [db rules changed]
  (vec (for [{:keys [name then]} rules
             [row weight] (get changed name)
             :when (pos? weight)
             op (then db row)]
         op)))

(defn fire
  "Apply a transaction, then let the rules act until a round adds nothing."
  [db rules tx]
  (let [report (d/with db tx)
        db     (:db-after report)
        ops    (actions db rules (:view-changes report))]
    (if (empty? ops) db (recur db rules ops))))
```

* **`install`** registers the query of each rule as a view, with
  [`d/materialise`](views.md#materialise).
* **`actions`** goes through the rules in order. For each rule it
  takes the rows that the rule's view gained, which are the rule's new
  matches, calls the rule's action with the new database and each
  match, and gathers the operations returned.
* **`fire`** is the loop. One pass through it is a **round**. A round
  applies a transaction with `d/with`, keeps the new database and
  collects the actions for the changes in the report. With no
  operations, the database has **settled** and `fire` returns it.
  Otherwise the operations are the transaction of the next round.

## A rule is a query and a function { #rules }

A rule is a map with three entries.

* **`:name`** is a keyword. It becomes the name of the rule's view, so
  it cannot be `:db/id`, a schema attribute or another rule's name.
* **`:query`** is the condition, written as a plain relation
  [query](queries.md#query-shape) with no `:in` inputs and no `:find`
  form or return maps. A match is one row of its result,
  such as `[102 50]` for the first rule below: item 102 and its
  minimum of 50. A match rests on several facts at once, here a stock,
  a minimum and the absence of an order, and is not one of them.
* **`:then`** is the action. It is a function of the database and one
  match, and it returns [transaction operations](transactions.md#transactions).
  It changes nothing itself.

The two rules below manage the stock of a small warehouse. `reorder`
says that an item whose stock is below its minimum, and which no order
refers to, gets an order for twice its minimum. `approve` says that an
order for 100 units or more is marked as awaiting approval. An order
is an entity of its own, with the item it is for and a quantity. The
schema also gives an item a `:status`, which the rules of later pages
read and write.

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

(def rules [reorder approve])

(def shop (install stocked rules))

(d/view shop :reorder) ;; => #{}
```

Every item is above its minimum, so `:reorder` starts with no rows.

The action of `reorder` returns a map with no `:db/id`, which
[creates a new entity](new-entities.md#new-entities). The action of
`approve` returns a map that names the order it was given, which adds
a fact to that order.

## The view reports each new match, and `fire` repeats the round { #matching }

A row that entered a rule's view is a match that the transaction
created, and the report's `:view-changes` lists it. A sale takes the
nuts down to 40 and the washers down to 5.

```clojure
(def round-1 (d/with shop [{:db/id 102 :stock 40} {:db/id 103 :stock 5}]))

(:view-changes round-1) ;; => {:reorder {[102 50] 1 [103 20] 1}}
```

Two rows entered `:reorder`, a match for each item that fell below its
minimum. The database
[worked them out from the two facts that changed](differential.md)
and did not run the query again.

The action of `reorder` asks for one order per match. Applying those two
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

No view gained a row, so no rule has anything to do, and the database
has settled. `fire` does as a loop what the three calls of `d/with`
did by hand, and reaches the same warehouse in one call.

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
[take effect together](transaction-report.md#order-and-atomicity).
