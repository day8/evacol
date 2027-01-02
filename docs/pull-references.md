# Pull across references: nested maps and reverse references

A [reference](eav.md#references) names another entity by its ID, and a
plain attribute in a [pull pattern](pull.md#attribute-vector) returns
that ID. A **map** in the pattern returns the entity as well: the pull
follows the reference and puts the map of the entity it names inside
the map of the entity that refers to it.

A pattern can also read a reference from its other end, with an
underscore before the attribute's name. One pull then returns an
entity together with the entities it refers to and the entities that
refer to it.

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

## A map in the pattern follows a reference { #nested }

A map in the pattern has a reference attribute as its key and a second
pattern, the **inner pattern**, as its value. The pull applies the
inner pattern to the entity that the reference names, and puts the
resulting map where the ID would have been. A pattern that holds such
a map is a **nested pattern**.

`{:manager [:name]}` therefore reads “follow `:manager` and return the
`:name` found there”. The pull below asks for Bob's name and for the
name of his manager.

```clojure
;; Bob's name, and the name of his manager.
(d/pull staff [:name {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}
```

The inner map is what `(d/pull staff [:name] 101)` returns. It follows
the [rules of any pull result](pull.md#result), so it carries Maya's
`:db/id` and leaves out what she lacks. Three rules follow.

* **The inner pattern is a pattern like any other.** It can be `[]`,
  it can hold `*`, and it can hold maps of its own, so one pull can
  follow references as deep as the pattern is written.
* **An entity without the reference has no entry for it.** The
  attribute is missing, and a missing attribute is left out.
* **Only a reference can be followed.** The key of the map must be an
  attribute declared with `:type :ref`.

When a pattern names the same reference plainly and in a map, the map
decides. That lets `*` return every attribute while a map expands one
of them. A map can hold several references, each with its own pattern.

The pulls below go two references deep, combine the wildcard with a
map, and ask for the manager of Maya, who has none.

```clojure
;; Two references deep: Nora, her manager and his manager.
(d/pull staff [:name {:manager [:name {:manager [:name]}]}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
;; The wildcard, with a map that expands :manager.
(d/pull staff '[* {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000 :manager {:db/id 101 :name "Maya"}}
;; Maya has no manager.
(d/pull staff [:name {:manager [:name]}] 101)
;; => {:db/id 101 :name "Maya"}
```

Nora's map holds Bob's, which holds Maya's. With the wildcard, Bob's
`:manager` is Maya's map where a plain `'[*]` would have returned
`101`. Maya's own map has no `:manager` key.

A map whose key is not a reference throws, whichever entity is asked
for. `:name` is a string, so it can't be followed.

```clojure
;; :name holds a string, so it cannot be followed.
(try (d/pull staff [{:name [:name]}] 102)
     (catch :default error (ex-message error)))
;; => "A nested pull needs a reference attribute"
```

The pull reference gives
[what decides when a pattern names one attribute twice](pull-reference.md#pattern-elements)
and [every message that refuses a pattern](pull-reference.md#messages).

## A many-valued reference returns a set of maps, and a target with no facts a map of its ID alone { #nested-many }

A [many-valued](eav.md#many-values) reference names several entities.
Followed by a map in the pattern, it comes back as a set of maps, one
for each entity it names.

A reference can also name an entity that no fact is about. Such a
target comes back as a map of its ID alone. The reference is a fact,
so it keeps its entry, and the ID is all that is known about the
entity it names. A pull of that ID on its own still returns `nil`.

A team shows both. The database below gives the team `201` three
members. Two of them have a name and the third, `104`, has no facts at
all.

```clojure
;; :members is a many-valued reference. The team 201 has three members,
;; and member 104 has no facts.
(def teams
  (-> (d/empty-db {:name    {:type :string}
                   :members {:type :ref :many? true}})
      (d/db-with [{:db/id 101 :name "Maya"}
                  {:db/id 102 :name "Bob"}
                  {:db/id 201 :name "Platform" :members [101 102 104]}])))

;; The members come back as a set of maps.
(d/pull teams [:name {:members [:name]}] 201)
;; => {:db/id 201 :name "Platform" :members #{{:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"} {:db/id 104}}}
;; A pull of 104 on its own.
(d/pull teams [:name] 104) ;; => nil
```

`:members` is a set of three maps. The map for `104` holds its ID and
nothing else, and pulling `104` directly returns `nil`.

## An underscore reads a reference backwards { #reverse }

A reference is a fact about the entity that refers. Bob's fact
`[102 :manager 101]` belongs to Bob, and Maya has no fact that names
him. A pull of Maya can still ask who refers to her. An underscore
before the attribute's name turns the reference around: **`:_manager`**
stands for every entity whose `:manager` is the entity being pulled.
A reference read this way is a **reverse reference**. In a namespaced
attribute the underscore goes before the name, so `:org/_parent` reads
`:org/parent` backwards. The attribute must be a reference: `:_name`
throws, because `:name` holds a string.

An attribute written with the underscore goes in the two places where
a reference attribute goes.

* **As a plain element**, `:_manager` returns the IDs of those
  entities.
* **As the key of a map**, `{:_manager [:name]}` returns their maps,
  each pulled with the inner pattern.

Either way the result is a set under the key `:_manager`, because any
number of entities can refer to the same one. That holds whether
`:manager` is single-valued or many-valued. When no entity refers to
this one, the key is left out.

The pulls below ask who reports to each of the three employees. The
last writes the underscore before `:name`.

```clojure
;; Who reports to Maya, as IDs.
(d/pull staff [:name :_manager] 101)
;; => {:db/id 101 :name "Maya" :_manager #{102}}
;; Who reports to Bob, as maps.
(d/pull staff [:name {:_manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}
;; Nobody reports to Nora.
(d/pull staff [:name :_manager] 103)
;; => {:db/id 103 :name "Nora"}
;; :name is not a reference, so it cannot be read backwards.
(try (d/pull staff [:name :_name] 101)
     (catch :default error (ex-message error)))
;; => "A reverse pull needs a reference attribute"
```

Maya's map holds the set of IDs `#{102}`. Bob's holds a set of one
map, for Nora. Nobody reports to Nora, so her map has no `:_manager`
key. `:_name` is refused whichever entity is asked for.

Two limits apply.

* **`*` does not include it.** The wildcard returns the entity's own
  attributes. A reference read backwards has to be named.
* **The entity must have facts of its own.** Being referred to gives
  an entity no [existence](pull.md#result), so member `104` below
  pulls as `nil`.

Below, the wildcard says nothing of who reports to Maya until
`:_manager` stands beside it. In `teams`, `:members` is many-valued
and is read backwards in the same way.

```clojure
;; The wildcard alone says nothing of who reports to Maya.
(d/pull staff '[*] 101)
;; => {:db/id 101 :name "Maya" :dept :engineering :salary 120000}
;; :_manager has to be named beside it.
(d/pull staff '[* :_manager] 101)
;; => {:db/id 101 :name "Maya" :dept :engineering :salary 120000 :_manager #{102}}
;; A many-valued reference is read backwards in the same way.
(d/pull teams [:name :_members] 101)
;; => {:db/id 101 :name "Maya" :_members #{201}}
;; Member 104 has no facts of its own.
(d/pull teams [:_members] 104) ;; => nil
```

The two directions combine. The pull below goes forwards from Nora to
her manager and then backwards to everyone who reports to him.

```clojure
;; From Nora to her manager, then backwards to all who report to him.
(d/pull staff [:name {:manager [:name {:_manager [:name]}]}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}}
```
