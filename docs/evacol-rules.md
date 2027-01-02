# EvaCol Rules: a rules engine built on EvaCol

[**EvaCol Rules**](https://day8.github.io/evacol-rules/) is a small
rules engine for ClojureScript, with the same intent as
[Clara](https://www.clara-rules.org/) and
[O'Doyle Rules](https://github.com/oakes/odoyle-rules).

Facts are stored in an EAV datastore provided by the underlying
library, EvaCol. Rules are built up from Datalog queries across those
facts, and they are triggered using
[differential dataflow](differential.md) instead of the traditional
Rete algorithm.

**Performance:** I've
[benchmarked](https://day8.github.io/evacol-rules/benchmarks/) Clara
(Rete) to be, say, ~3x faster than this differential dataflow
solution. But EvaCol Rules is likely fast enough for most use cases,
and it has the considerable advantage of working hand-in-glove with an
EAV datastore.

## See it in action

A rule is a map. Its main keys are:

* `:id` names the rule.
* `:query` is the condition, and each row of the query's result is a
  match.
* `:then` takes a match and returns an effect map: `:tx` holds the
  facts to add, and `:fx` describes effects for the caller.

The rule below orders more of an item whose stock has fallen below its
minimum.

```clojure
(require '[evacol.core :as d])
(require '[evacol-rules.core :as rules])

;; This is the EAV database.
(def db
  ;; The schema. An item has a :sku, a :stock and a :minimum.
  ;; An order has an :item and a :qty.
  (-> (d/empty-db {:sku     {:type :string}
                   :stock   {:type :int}
                   :minimum {:type :int}
                   :item    {:type :ref}
                   :qty     {:type :int}})
      ;; Two items, each with a stock above its minimum.
      (d/db-with [{:db/id 101 :sku "bolt" :stock 500 :minimum 200}
                  {:db/id 102 :sku "nut"  :stock 80  :minimum 50}])))

;; This is a rule, with a matching query and an associated action.
(def reorder
  {:id    :stock/reorder
   ;; An item whose stock is below its minimum, and which no order refers to.
   :query '[:find ?item ?minimum
            :where
            [?item :stock ?n]
            [?item :minimum ?minimum]
            [(< ?n ?minimum)]
            (not [_ :item ?item])]
   ;; Add an order for twice the minimum, and ask the caller for a purchase.
   :then  (fn [{{:keys [item minimum]} :match}]
            {:tx [{:item item :qty (* 2 minimum)}]
             :fx [[:purchase {:item item :qty (* 2 minimum)}]]})})

;; A session holds a database, and what has become of each rule's matches.
(def shop (rules/session db [reorder]))

;; Imagine that a sale takes the nuts down to 40.
;; fire applies that transaction, and lets the rules act until they settle.
(def sold (rules/fire [reorder] shop [{:db/id 102 :stock 40}]))

;; Let's look at what happened.
;; Find the orders, as the :sku of the item and the quantity.
(d/q '[:find ?sku ?qty
       :where [?order :item ?item] [?order :qty ?qty] [?item :sku ?sku]]
     (:db sold))
;; => #{["nut" 100]}

;; The side effects that the rule asked the caller to perform.
(:fx sold) ;; => [[:purchase {:item 102 :qty 100}]]
```
