# Recursive pull: a pattern repeated along a chain of references

A [map in a pull pattern](pull-references.md#nested) follows a
reference for one level, and a pattern that spells out each level goes
only as far as it was written. A chain of references has no fixed
length: Nora's manager has a manager, who may have one too.

A **recursive** map follows the reference again from every entity it
reaches. In place of an inner pattern it holds three dots, to go as
far as the reference leads, or a number, to go that many levels.

The examples use the three employees of the staff table. `:manager` is
a reference to the person an employee reports to. In `staff`, Bob
reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill holds many values, and :manager is a reference.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}
                   :manager {:type :ref}})
      ;; The three employees of the staff table.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; Bob reports to Maya, and Nora reports to Bob.
(def staff
  (d/db-with db [[:db/add 102 :manager 101]
                 [:db/add 103 :manager 102]]))
```

## Three dots repeat the pattern along a reference { #recursion }

A map whose value is the symbol **`...`** follows the reference for as
long as it leads somewhere. At each entity it reaches, it applies the
pattern that holds the map, the map included.

`[:name {:manager ...}]` therefore reads “return the name, and return
the manager in the same way”. The pattern holds a symbol, so it is
quoted. The pull below follows `:manager` from Nora to the top of the
chain.

```clojure
;; From Nora up the chain of managers, as far as it leads.
(d/pull staff '[:name {:manager ...}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
```

Maya has no manager. The reference runs out at her, and her map has no
`:manager` key, as in any pull.

The key can be
[a reference read backwards](pull-references.md#reverse).
`{:_manager ...}` returns the entities that report to an entity, each
with the entities that report to it: the whole tree below. The pull
below returns everyone under Maya.

```clojure
;; Everyone under Maya: each entity with those who report to it.
(d/pull staff '[:name {:_manager ...}] 101)
;; => {:db/id 101 :name "Maya" :_manager #{{:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}}}
```

## A number in place of the dots sets a depth { #recursion-depth }

A positive integer in place of `...` sets a **depth**. `{:manager 2}`
expands two levels from the entity being pulled. A reference past the
last level is still returned, as a map of its ID alone.

The first pull below follows `:manager` from Nora for one level, and
the second for two.

```clojure
;; One level: Bob is expanded, and Maya is a map of her ID alone.
(d/pull staff [:name {:manager 1}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101}}}
;; Two levels reach Maya.
(d/pull staff [:name {:manager 2}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
```

With a depth of one, Bob is expanded and Maya is not: her map holds
her ID alone, which shows that Bob has a manager without saying
anything about her. A depth of two reaches Maya, and the result is the
one that the three dots gave.

## Recursion ends in one of three ways { #recursion-ends }

Every recursive pull ends, whatever the data holds. Along each path it
stops for one of three reasons.

* **The reference runs out.** An entity without the reference has no
  entry for it. The pull from Nora to the top of the chain ended this
  way.
* **The depth is used up.** The pull with a depth of one ended this
  way.
* **The path comes back to an entity it has already expanded.** When
  the pattern has been applied to an entity further up the same path,
  a reference to that entity is returned as a map of its ID alone. A
  cycle of references therefore ends after one turn.

The database below closes the chain into a cycle by making Nora the
manager of Maya.

```clojure
;; Nora becomes Maya's manager, which closes the chain into a cycle.
(def circular (d/db-with staff [[:db/add 101 :manager 103]]))

;; The pull stops where the path comes back to Nora.
(d/pull circular '[:name {:manager ...}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya" :manager {:db/id 103}}}}
```

The pull goes from Nora to Bob to Maya. Maya's manager is Nora, who is
already on the path, so the pull returns Nora's ID and stops.

A reference that is not expanded always looks the same, then: a map
holding `:db/id` and nothing else. That is also how
[a target with no facts](pull-references.md#nested-many) comes back.

A chain can be long. `d/pull` and `d/pull-many` return a chain of
20,000 entities whole, which is the longest that the tests follow:
along a single-valued reference such as `:manager`, along a
many-valued one, and along a reference read backwards. The pull
reference gives
[the rules for nested recursive patterns, several recursive keys and an entity reached along two paths](pull-reference.md#recursion-rules).
