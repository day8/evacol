# Pull reference: pattern elements, results, how entities are read and messages

[`d/pull`](api.md#pull) returns the facts of one entity as a map, and
[`d/pull-many`](api.md#pull-many) returns such a map for each entity
of a collection. Both take a **pattern**, a vector that says which
attributes to return and which references to follow.

The patterns are part of the pull syntax of DataScript. The maps that
come back are not the same, and
[A nested pull returns different shapes](datascript.md#nested-pull)
lists the differences.

Each element of a pattern is taught in the section that its row in the
first table links to. The exact rules,
[every message that refuses a pull](#messages) and what a pull reads
are here.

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

## A pattern holds six kinds of element { #pattern-elements }

| Element | What the map holds for it | Taught in |
| --- | --- | --- |
| A declared attribute, such as `:name` | The value, under the attribute. A many-valued attribute gives a set of values and a reference gives an ID. | [The pattern](pull.md#attribute-vector) and [the result](pull.md#result) |
| `*` | An entry for every attribute the entity has. | [The pattern](pull.md#attribute-vector) |
| `:db/id` | Nothing more. Every map holds its ID. | [The pattern](pull.md#attribute-vector) |
| A reference with an underscore, such as `:_manager` or `:org/_parent` | Under that key, the set of IDs of the entities that refer to this one. | [Reverse references](pull-references.md#reverse) |
| A map to a pattern, such as `{:manager [:name]}` or `{:_manager [:name]}` | Under the key, the map of the entity at the other end, pulled with the inner pattern. A many-valued reference gives a set of maps, and so does any reference with an underscore. | [Nested maps](pull-references.md#nested) and [sets of maps](pull-references.md#nested-many) |
| A map to `...` or to a positive integer, such as `{:manager ...}` or `{:manager 2}` | The same, with the pattern that holds the map as the inner pattern, to any depth or to that depth. | [Three dots](pull-recursion.md#recursion) and [a depth](pull-recursion.md#recursion-depth) |

An element adds no entry where there is nothing to hold: the entity
has no value for the attribute, or no entity refers to it.

A map can have several keys. Each is an element with an inner pattern
of its own. The empty vector `[]` is the pattern of no elements.

One attribute can be named more than once, and the pattern is still
accepted.

* **A plain attribute named twice, or beside `*`, is returned once.**
* **A map decides over a plain attribute.** An attribute that is named
  plainly and as the key of a map is returned as the map asks,
  whichever of the two comes first.
* **The later of two maps decides.** An attribute that is the key of
  two maps is returned as the second one asks.

```clojure
;; A map decides over the plain attribute.
(d/pull staff [{:manager [:name]} :manager] 102)
;; => {:db/id 102 :manager {:db/id 101 :name "Maya"}}
;; The later of two maps decides.
(d/pull staff [{:manager [:name]} {:manager [:dept]}] 102)
;; => {:db/id 102 :manager {:db/id 101 :dept :engineering}}
```

An underscore turns a reference around only when the schema declares
no attribute of that exact name. Where a schema declares `:_score`,
the element `:_score` is that attribute. No attribute can arrive
later and turn a reverse reference into itself:
[`d/derive` and `d/closure`](view-reference.md#derive-and-closure)
refuse the name `:_manager` in a database that has `:manager`.

## What stands for an entity with no facts { #entities-without-facts }

An entity has facts when some fact has its ID in the entity position.
An ID that only other entities' references hold has none.

| Where the entity is named | With facts | With no facts | Taught in |
| --- | --- | --- | --- |
| The ID given to `d/pull` | Its map | `nil` | [The result](pull.md#result) |
| A lookup ref given to `d/pull` | The map of the entity that holds the value | `nil`, when no entity holds the value | [Lookup refs](pull.md#lookup-refs) |
| A position of the collection given to `d/pull-many` | Its map, at every position that names it | `nil` at that position | [`d/pull-many`](pull-many.md#pull-many) |
| The other end of a reference that a map follows | Its map | A map of its ID alone, `{:db/id 104}` | [A target with no facts](pull-references.md#nested-many) |
| A recursive reference past its depth, or back to an entity on its own path | A map of its ID alone | A map of its ID alone | [The ways recursion ends](pull-recursion.md#recursion-ends) |

## A pattern is checked before any entity is read { #pattern-check }

The whole pattern is checked, at every depth, when the call is made.
A pattern that is wrong therefore throws whatever the entities are:
for an ID with no facts, for a lookup ref that names no entity and for
an empty collection of IDs. With a pattern that is right, an empty
collection gives the empty vector.

```clojure
;; The message of the exception that a call throws.
(defn message [f] (try (f) (catch :default error (ex-message error))))

;; A right pattern and a wrong one: for an ID with no facts, then for no IDs.
(d/pull db [:name] 999)                                 ;; => nil
(message (fn [] (d/pull db [{:manager [:email]}] 999))) ;; => "Unknown attribute"
(d/pull-many db [:name] [])                             ;; => []
(message (fn [] (d/pull-many db [:email] [])))          ;; => "Unknown attribute"
```

The first refused pattern is wrong one level down, in the inner
pattern of its map.

## What a recursive key repeats, counts and stops at { #recursion-rules }

* **The repeated pattern is the one that holds the map.** In
  `[:dept {:manager [:name {:manager ...}]}]` the recursive map stands
  in `[:name {:manager ...}]`. That pattern is repeated, and `:dept`
  is returned once, at the top.
* **A depth counts from the entity where the repeated pattern is first
  applied.** `{:manager 2}` expands the two managers above that
  entity and returns a third as a map of its ID alone.
* **Each recursive key counts its own depth.** A map can hold several,
  as in `{:manager 2 :_manager 1}`, and a level along one of them uses
  up none of another's.
* **Only a return along the same path stops the recursion.** An entity
  reached along two paths is expanded on each, so the result is always
  a tree. The path begins at the entity where the repeated pattern is
  first applied.
* **A long chain is followed without the call stack.** The entities of
  the path being followed are kept in a list. A set of more than eight
  maps hashes each of them, and the hash of a map is made of the
  hashes of the maps inside it. When a map nests too deep for that,
  `d/pull` and `d/pull-many` first give every map and set inside it
  its hash, the deepest first, from a list as well, and then build
  the set. The tests follow a
  chain of 20,000 entities with both functions, along a single-valued
  reference, a many-valued one and a reference read backwards, and
  below an entity with eight, nine and twelve targets, and each comes
  back whole. A query that puts such a map in a row has
  [a limit on its depth](queries.md#pulled-map-depth).
* **Two maps of nine keys or more can be too deep to compare.** A set
  of more than eight maps compares some of its maps with each other.
  When two of them have nine keys or more and each holds, under a
  single-valued reference, a chain some thousands of entities long
  (or its own copy of one chain, which a depth makes), the comparison
  can follow both chains to their ends on the call stack before it
  meets a value that differs. Whether it does depends on the names of
  the keys, which decide the order a map of that size is compared in,
  so a pattern fails every time or never. `d/pull` and `d/pull-many`
  then throw `A set of pulled maps nests too deep to compare. Give the
  recursion a depth, as in {:manager 100}.`, with the engine's error
  as the cause. A depth keeps the maps shallow.

The pull below is the pattern of the first rule, applied to Nora.

```clojure
;; :dept comes once, at the top. The inner pattern is repeated.
(d/pull staff '[:dept {:manager [:name {:manager ...}]}] 103)
;; => {:db/id 103 :dept :sales :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
```

A recursive pull builds its tree each time it is called.
[`d/closure`](recursion.md#closure) is the maintained counterpart: it
keeps every pair of entities joined by a chain of one reference, as a
view that each transaction updates.

## How a pull reads its entities { #reading }

A pull reads
[one level of the pattern at a time](pull-many.md#nested-batches) for
every ID of the request, and `d/pull` is a request of one ID. For each
attribute that the level names it reads that attribute's
[EV table](storage.md#ev-table) with the IDs in ascending order. It
[finds the block](storage.md#lookup-by-entity-id) that covers an ID,
reads from that block every ID of the request that falls in it, and
then finds the block of the next ID. The blocks between two IDs that
are far apart are never visited.

A value of the entity's own that is found shows that the entity has
facts. Only an ID with no such value under the level is looked up in the
[entity directory](ea.md#entity-directory), which says whether the
result is a map of the ID alone or `nil`. `*` is read through the
directory: the entry of an ID names the attributes that the entity
has, and only the EV tables of those attributes are read for it.
[Every reference has a reverse index](indexes.md#references-and-unique-attributes-are-always-indexed),
so reading one backwards is a lookup in that index and no table is
scanned.

What a level costs depends on the order of its IDs. Below the top
level the IDs are those that the references lead to, and the pull puts
them in ascending order before it reads them.

| Request | How it is read |
| --- | --- |
| IDs in ascending order | Each requested EV table is walked once, in step with the IDs. This is the cheapest order to pull in. |
| IDs in any other order | The IDs are sorted internally first. Each result is still written at the caller's position. |
| A level that holds `*` | One read of the entity directory for each ID, then one lookup in the EV table of each attribute the entity has. |

In the [pull measurements](measurements.md#counts-and-page-reads),
pulling two attributes for 4,096 of 65,536 employees took 0.45 ms when
the IDs were adjacent and 0.66 ms when they were scattered.

A map is shared within one key of the pattern and not between keys.
The entities at the other end of a key are made distinct before they
are read, so each is read once and gets one map, which every entity
that refers to it through that key holds. An entity that two keys
lead to is read for each key and gets a map from each. Below, Maya's
manager is Bob and Bob's manager is Maya, so `:manager` and
`:_manager` both lead from Maya to Bob.

```clojure
;; Maya's manager becomes Bob, whose manager is Maya.
(def pair (d/db-with staff [[:db/add 101 :manager 102]]))
;; :manager and :_manager both lead from Maya to Bob.
(def maya (d/pull pair [{:manager [:name]} {:_manager [:name]}] 101))

maya
;; => {:db/id 101 :manager {:db/id 102 :name "Bob"} :_manager #{{:db/id 102 :name "Bob"}}}
;; Each key built a map of its own for Bob.
(identical? (:manager maya) (first (:_manager maya))) ;; => false
```

## A query, a view and a live query take the same patterns { #patterns-elsewhere }

| Where the pattern stands | What it gives | Explained in |
| --- | --- | --- |
| A pull expression in the `:find` of a query, `(pull ?e pattern)` | A map in each row. An entity with no facts gives a map of its ID alone, since a row cannot leave its column out. | [Pull in a query](query-pull.md#pull-in-find) and [its limits](queries.md#pull-limits) |
| A pull expression in the query of a view | Rows of maps that the view keeps current. | [Pulled columns](view-pull.md#pulled-columns) |
| A pull expression in a live query of re-frame2 | A subscription whose value is rows of maps. | [A live query can return maps](live-results.md#pulled-columns) |

The view reference says
[which edits change a view of IDs and which a view with a pulled column](view-reference.md#ids-or-maps).

## Each message, its cause and where it is explained { #messages }

A pull that is refused throws an error, and `ex-message` gives the
text in the first column. The table holds every message that `d/pull`
and `d/pull-many` give. `d/pull-many` gives each of them for any ID or
lookup ref of its collection.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Pull expects an attribute vector` | The pattern is not a vector. A list or a set of attributes is refused, and so is a single keyword. | [The pattern](pull.md#attribute-vector) |
| `Unknown attribute` | An element is a keyword that the schema does not declare, or a value that is no element at all, such as a string, a vector, a sequence or a sorted map: a map in a pattern is a plain one. A sequence is refused unread, so it need not end. The key of a map, or the attribute of a lookup ref, is not declared. | [The pattern](pull.md#attribute-vector) |
| `A nested pull needs a reference attribute` | The key of a map is a declared attribute whose type is not `:ref`. | [Nested maps](pull-references.md#nested) |
| `A reverse pull needs a reference attribute` | An underscore stands before an attribute whose type is not `:ref`, as an element or as the key of a map. | [Reverse references](pull-references.md#reverse) |
| `A map in a pull needs a pattern, ... or a depth` | The value of a map is not a vector, `...` or a positive integer, as in `{:manager :name}` and `{:manager 0}`. | [Nested maps](pull-references.md#nested) and [recursion](pull-recursion.md#recursion) |
| `Entity IDs must be positive uint32 integers` | An ID is not a whole number from 1 to 4,294,967,295. | [Entity IDs](values.md#entity-ids) |
| `A lookup ref is a vector of an attribute and a value` | A vector stands for the entity and does not hold two items. | [Lookup refs](pull.md#lookup-refs) |
| `A lookup ref needs a unique attribute` | The attribute of a lookup ref is not declared with `:unique? true`. | [Lookup refs](pull.md#lookup-refs) |
| `Value does not match the attribute type` | The value of a lookup ref is not of its attribute's type, such as a number for a string attribute. | [Lookup refs](pull.md#lookup-refs) |
| `A sorted map cannot be stored, so make it a plain map with (into {} m)` | The value of a lookup ref under an `:any` attribute is a sorted map, or holds one as the first thing in it that is rejected. No entity holds such a value. | [The eight types](values.md#schema) |
| `A set of pulled maps nests too deep to compare. Give the recursion a depth, as in {:manager 100}.` | A set of more than eight maps compared two maps of nine keys or more that each hold a chain some thousands of entities long, and met no value that differs before the chains. The cause of the exception is the engine's error for its call stack. | [The rules of a recursive key](#recursion-rules) |

The attribute options of DataScript's pull, `:limit`, `:default`,
`:as` and `:xform`, are written as a vector or a list inside the
pattern, so each is refused with `Unknown attribute`.

The first call below is refused for an attribute option. Together the
calls give each message of the table but two:
`A nested pull needs a reference attribute`, which is shown
[where a map in the pattern is taught](pull-references.md#nested), and
the last, which takes a chain some thousands of entities long. The
staff schema has no unique attribute, so the last two calls each make
a database that has one.

```clojure
;; An attribute option of DataScript's pull, written as a vector.
(message (fn [] (d/pull db [[:skill :limit 2]] 102)))
;; => "Unknown attribute"
(message (fn [] (d/pull db '(:name) 102)))
;; => "Pull expects an attribute vector"
(message (fn [] (d/pull staff [:_name] 101)))
;; => "A reverse pull needs a reference attribute"
(message (fn [] (d/pull staff [{:manager :name}] 102)))
;; => "A map in a pull needs a pattern, ... or a depth"
;; 0 is not an entity ID.
(message (fn [] (d/pull-many db [:name] [101 0])))
;; => "Entity IDs must be positive uint32 integers"
(message (fn [] (d/pull db [:name] [:name])))
;; => "A lookup ref is a vector of an attribute and a value"
(message (fn [] (d/pull db [:name] [:name "Bob"])))
;; => "A lookup ref needs a unique attribute"
;; The last two calls each make a database that has a unique attribute.
(message (fn [] (d/pull (d/empty-db {:email {:type :string :unique? true}}) [:email] [:email 7])))
;; => "Value does not match the attribute type"
(message (fn [] (d/pull (d/empty-db {:key {:type :any :unique? true}}) [:key] [:key (sorted-map 5 1)])))
;; => "A sorted map cannot be stored, so make it a plain map with (into {} m)"
```
