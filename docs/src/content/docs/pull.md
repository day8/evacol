---
title: "Pull: one entity's facts as a map"
description: How d/pull and d/pull-many return the facts about an entity as a map.
---

**Pull** takes an entity ID and returns that entity's facts as one
map, with an entry for each attribute. `d/pull` does this for one ID
and `d/pull-many` for a collection of IDs. A query answers “which
entities?” with a set of rows. Pull answers “what is known about this
entity?” with a map.

Pull finds an entity's attributes through the
[entity directory](/re-frame2-dataflow/ea/#entity-directory), so it reads only the
[EV tables](/re-frame2-dataflow/storage/#ev-table) that hold something for the ID.

## `d/pull` returns one entity as a map { #pull }

`(d/pull db attrs id)` takes a database, a vector of attributes and an
entity ID. It returns a map with the ID under `:db/id` and one entry
for each requested attribute that the entity has. When the database
holds no fact about the ID, it returns `nil`.

The examples use the three employees of the staff table. The
[schema](/re-frame2-dataflow/values/#schema) also declares `:skill`, which can hold many
values, and `:manager`, whose value is another employee's ID. No
employee has either of them yet. The last form below pulls Bob's name
and salary.

```clojure
(require '[re-frame2.dataflow :as d])

(def db
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(d/pull db [:name :salary] 102)
;; => {:db/id 102 :name "Bob" :salary 95000}
```

The map gathers two of Bob's [facts](/re-frame2-dataflow/eav/#eav), `[102 :name "Bob"]`
and `[102 :salary 95000]`. Their shared entity becomes the value of
`:db/id`. Each attribute becomes a key, with the fact's value under
it.

### The attribute vector is flat { #attribute-vector }

Each element of the attribute vector is an attribute declared in the
schema, and the result has an entry for each one the entity has. Two
vectors have a meaning of their own.

* **`'[*]`** asks for every attribute the entity has. The quote passes
  the symbol `*` as data. The wildcard is the whole vector. It can't
  be mixed with attribute names.
* **`[]`** asks for no attributes, so the result is `:db/id` alone.
  That makes the empty vector a test of whether an entity exists.

`:db/id` is always returned. Listing it in the vector is allowed and
changes nothing. The three pulls below use each of these forms.

```clojure
(d/pull db '[*] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000}
(d/pull db [] 102)             ;; => {:db/id 102}
(d/pull db [:db/id :name] 102) ;; => {:db/id 102 :name "Bob"}
```

The wildcard returns Bob's three attributes. `:skill` and `:manager`
are declared, but Bob has no fact for either, so the map has no entry
for them.

Anything else in the vector throws. An attribute that the schema
doesn't declare is an error, where an attribute that the entity lacks
is only left out. Pull has no nested form, and a map such as
`{:manager [:name]}` is rejected as an unknown attribute. The argument
must be a vector, so a list or a set of attributes throws as well. So
does an ID that is not a valid [entity ID](/re-frame2-dataflow/values/#entity-ids).

The pull below asks for `:email`, which the schema doesn't declare.

```clojure
(try (d/pull db [:name :email] 102)
     (catch :default error (ex-message error)))
;; => "Unknown attribute"
```

### The result leaves out what is missing { #result }

The result is an ordinary ClojureScript map, or `nil`. Four rules
decide its content.

* **A missing attribute is omitted.** The map has no key for an
  attribute the entity lacks, and no `nil` stands in for it.
  [An absent value](/re-frame2-dataflow/values/#missing-values) is the absence of a
  fact.
* **A missing entity is `nil`.** An entity exists while at least one
  fact has it as its entity. Being the value of another entity's
  reference is not enough. The attribute names are checked even then,
  so an unknown attribute throws for a missing entity too.
* **A reference comes back as an ID.** Pull returns the number and
  doesn't follow it. Pulling the entity it names takes a second call.
* **A many-valued attribute comes back as a set**, even when it holds
  one value. With no values it is omitted, like any other missing
  attribute.

The first two rules show in `db`, where nobody has a manager and no
entity has the ID `999`.

```clojure
(d/pull db [:name :manager] 102) ;; => {:db/id 102 :name "Bob"}
(d/pull db '[*] 999)             ;; => nil
(d/pull db [] 999)               ;; => nil
```

Bob's map has no `:manager` key. A pull of `999` returns `nil`
whatever it asks for.

`:manager` is a [reference](/re-frame2-dataflow/eav/#references). The database below
adds two of them: Bob reports to Maya, and Nora reports to Bob.

```clojure
(def staff
  (d/db-with db [[:db/add 102 :manager 101]
                 [:db/add 103 :manager 102]]))

(d/pull staff [:name :manager] 102)
;; => {:db/id 102 :name "Bob" :manager 101}
(d/pull staff [:name] (:manager (d/pull staff [:manager] 102)))
;; => {:db/id 101 :name "Maya"}
```

The first pull returns `101`, Maya's ID, and nothing else about her.
The second passes that ID to another pull to get her name.

`:skill` is [many-valued](/re-frame2-dataflow/eav/#many-values). The database below
gives Maya one skill and Bob two. Nora has none.

```clojure
(def skilled
  (d/db-with staff [[:db/add 101 :skill :sql]
                    [:db/add 102 :skill :sql]
                    [:db/add 102 :skill :python]]))

(d/pull skilled [:name :skill] 102)
;; => {:db/id 102 :name "Bob" :skill #{:sql :python}}
(d/pull skilled [:name :skill] 101)
;; => {:db/id 101 :name "Maya" :skill #{:sql}}
(d/pull skilled [:name :skill] 103)
;; => {:db/id 103 :name "Nora"}
```

Maya's single skill is still a set. Nora's map has no `:skill` key. It
doesn't hold an empty set.

## `d/pull-many` returns one result for each ID, in the order given { #pull-many }

`(d/pull-many db attrs ids)` applies one attribute vector to a
collection of IDs. It returns a vector with one result for each ID, in
the order the IDs were given. Each result follows the rules of
`d/pull`. An ID that appears twice produces two results, and an ID
with no entity produces `nil` at its position. The result therefore
lines up with the request, position for position.

The request below repeats `102` and includes `999`, which no entity
has.

```clojure
(d/pull-many db [:name] [102 999 101 102])
;; => [{:db/id 102 :name "Bob"} nil {:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"}]
```

Four IDs give four results. `999` has no facts, so the second position
is `nil`. `102` was asked for twice and is returned twice.

The attribute vector is checked before any ID is read. An unknown
attribute throws even when the collection of IDs is empty. In the
example below, `:name` is declared and `:email` is not.

```clojure
(d/pull-many db [:name] []) ;; => []
(try (d/pull-many db [:email] [])
     (catch :default error (ex-message error)))
;; => "Unknown attribute"
```

### The display order and the visible window are chosen before the pull { #display-order }

`d/pull-many` keeps the caller's order because a query result has
none. [`d/q` returns a set of rows](/re-frame2-dataflow/eav/#in-clojurescript). The
order in which entities are displayed is the caller's choice, made by
sorting the IDs taken from those rows. When only part of a long list
is on screen, it is cheapest to cut the sorted IDs down to that window
before pulling, so that maps are built only for the entities that will
be shown.

The example below finds every employee, sorts the IDs, keeps the first
two as the visible window and pulls those.

```clojure
(def everyone (d/q '[:find ?e :where [?e :name _]] db))
everyone ;; => #{[101] [102] [103]}

(def window (take 2 (sort (map first everyone))))
(d/pull-many db [:name :salary] window)
;; => [{:db/id 101 :name "Maya" :salary 120000} {:db/id 102 :name "Bob" :salary 95000}]
```

The query matched three employees and `d/pull-many` built two maps.
Nora's was never assembled.

Ascending IDs are the cheapest order to pull in. `d/pull-many` then
walks each requested EV table once, in step with the IDs. A long
request in any other order is sorted internally first, and each result
is still written at the caller's position. A short request whose IDs
are out of order or far apart is read with one lookup for each ID. In
the [pull measurements](/re-frame2-dataflow/measurements/#counts-and-page-reads),
pulling two attributes for 4,096 of 65,536 employees took 0.43 ms when
the IDs were adjacent and 0.61 ms when they were scattered.
