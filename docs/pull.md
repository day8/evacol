# Pull: an entity's facts as a map, and the entities it refers to

**Pull** takes an entity ID and returns that entity's facts as one
map, with an entry for each attribute. `d/pull` does this for one ID
and `d/pull-many` for a collection of IDs. A query answers “which
entities?” with a set of rows. Pull answers “what is known about this
entity?” with a map. Where a fact is a reference to another entity,
the pull can [follow it](#nested) and return that entity's map too.
A query can also ask for the maps itself, with a
[pull expression in `:find`](#in-a-query).

Pull finds an entity's attributes through the
[entity directory](ea.md#entity-directory), so it reads only the
[EV tables](storage.md#ev-table) that hold something for the ID.

The patterns are part of the pull syntax of DataScript. The maps that
come back are not the same, and
[A nested pull returns different shapes](datascript.md#nested-pull)
lists the differences.

## `d/pull` returns one entity as a map { #pull }

`(d/pull db attrs id)` takes a database, a **pattern** and an entity
ID. The pattern is a vector that lists the attributes to return. The
result is a map with the ID under `:db/id` and one entry for each
requested attribute that the entity has. When the database holds no
fact about the ID, it returns `nil`.

The examples use the three employees of the staff table. The
[schema](values.md#schema) also declares `:skill`, which can hold many
values, and `:manager`, whose value is another employee's ID. No
employee has either of them yet. The last form below pulls Bob's name
and salary.

```clojure
(require '[evacol.core :as d])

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

The map gathers two of Bob's [facts](eav.md#eav), `[102 :name "Bob"]`
and `[102 :salary 95000]`. Their shared entity becomes the value of
`:db/id`. Each attribute becomes a key, with the fact's value under
it.

### The pattern lists what to return { #attribute-vector }

Most elements of a pattern are attributes declared in the schema, and
the result has an entry for each one the entity has. Four other
elements have a meaning of their own.

* **`*`** asks for every attribute the entity has. It is a symbol, so
  the pattern is quoted to pass it as data: `'[*]`. Attribute names
  beside it add nothing, since it already covers them.
* **`:db/id`** is always returned. Listing it is allowed and changes
  nothing.
* **A map** such as `{:manager [:name]}`
  [follows a reference](#nested) to another entity.
* **An attribute with an underscore before its name**, such as
  `:_manager`, [reads a reference backwards](#reverse).

The empty pattern `[]` asks for no attributes, so the result is
`:db/id` alone. That makes it a test of whether an entity exists. The
three pulls below use the wildcard, the empty pattern and `:db/id`.

```clojure
(d/pull db '[*] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000}
(d/pull db [] 102)             ;; => {:db/id 102}
(d/pull db [:db/id :name] 102) ;; => {:db/id 102 :name "Bob"}
```

The wildcard returns Bob's three attributes. `:skill` and `:manager`
are declared, but Bob has no fact for either, so the map has no entry
for them.

Anything else in the pattern throws. An attribute that the schema
doesn't declare is an error, where an attribute that the entity lacks
is only left out. The pattern must be a vector, so a list or a set of
attributes throws as well. So does an ID that is not a valid
[entity ID](values.md#entity-ids).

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
  [An absent value](values.md#missing-values) is the absence of a
  fact.
* **A missing entity is `nil`.** An entity exists while at least one
  fact has it as its entity. Being the value of another entity's
  reference is not enough. The attribute names are checked even then,
  so an unknown attribute throws for a missing entity too.
* **A reference comes back as an ID.** Pull returns the number.
  Returning the entity it names takes
  [a map in the pattern](#nested).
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

`:manager` is a [reference](eav.md#references). The database below
adds two of them: Bob reports to Maya, and Nora reports to Bob.

```clojure
(def staff
  (d/db-with db [[:db/add 102 :manager 101]
                 [:db/add 103 :manager 102]]))

(d/pull staff [:name :manager] 102)
;; => {:db/id 102 :name "Bob" :manager 101}
```

The pull returns `101`, Maya's ID, and nothing else about her.

`:skill` is [many-valued](eav.md#many-values). The database below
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

### A lookup ref can stand for the ID { #lookup-refs }

The third argument of `d/pull` names an entity, and an entity can be
named by a value as well as by its ID. A
[lookup ref](values.md#lookup-refs) is a vector of a unique attribute
and a value, such as `[:email "bob@example.com"]`. It stands for the
entity that holds that value, and `d/pull` accepts one in place of the
ID.

The result is the same map that the ID would give, with the entity's
own ID under `:db/id`. When no entity holds the value the result is
`nil`, as it is for an ID with no facts. The pattern is checked in
either case. [`d/pull-many`](#pull-many) accepts lookup refs among its
IDs, and `(d/entid db ref)` returns the ID alone.

The staff schema has no unique attribute, so the example below uses a
second database in which each person has an email address that nobody
else has.

```clojure
(def contacts
  (-> (d/empty-db {:name  {:type :string}
                   :email {:type :string :unique? true}})
      (d/db-with [{:db/id 101 :name "Maya" :email "maya@example.com"}
                  {:db/id 102 :name "Bob"  :email "bob@example.com"}])))

(d/pull contacts [:name] [:email "bob@example.com"])
;; => {:db/id 102 :name "Bob"}
(d/pull contacts [:name] [:email "zed@example.com"]) ;; => nil
(d/entid contacts [:email "bob@example.com"]) ;; => 102

(d/pull-many contacts [:name] [[:email "maya@example.com"] 102 [:email "zed@example.com"]])
;; => [{:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"} nil]
```

Bob is found by his address. Nobody has the address `zed@example.com`,
so that pull returns `nil`, and the batch has `nil` in its third
position.

## A map in the pattern follows a reference { #nested }

A reference names another entity, and a plain attribute in the pattern
returns only that entity's ID. A **map** in the pattern returns the
entity as well. Its key is a reference attribute and its value is a
second pattern. The pull applies the second pattern to the entity that
the reference names, and puts the resulting map where the ID would
have been.

`{:manager [:name]}` therefore reads “follow `:manager` and return the
`:name` found there”. The pull below asks for Bob's name and for the
name of his manager.

```clojure
(d/pull staff [:name {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}
```

The inner map is what `(d/pull staff [:name] 101)` returns. It follows
the [rules of any pull result](#result), so it carries Maya's
`:db/id` and leaves out what she lacks. Five rules cover the rest.

* **The inner pattern is a pattern like any other.** It can be `[]`,
  it can hold `*`, and it can hold maps of its own, so one pull can
  follow references as deep as the pattern is written.
  [Three dots](#recursion) in place of the inner pattern follow a
  reference for as long as it leads somewhere.
* **An entity without the reference has no entry for it.** The
  attribute is missing, and a missing attribute is left out.
* **A many-valued reference comes back as a set of maps**, one for
  each entity it names.
* **A target with no facts comes back as a map of its ID alone.** The
  reference is a fact, so it keeps its entry, and the ID is all that
  is known about the entity it names. A pull of that ID on its own
  still returns `nil`.
* **Only a reference can be followed.** The key of the map must be an
  attribute declared with `:type :ref`. The whole pattern is checked,
  at every depth, before any entity is read.

A map can hold several references, each with its own pattern. When a
pattern names the same reference plainly and in a map, the map
decides. That lets `*` return every attribute while a map expands one
of them.

The pulls below go two references deep, combine the wildcard with a
map, and ask for the manager of Maya, who has none.

```clojure
(d/pull staff [:name {:manager [:name {:manager [:name]}]}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
(d/pull staff '[* {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000 :manager {:db/id 101 :name "Maya"}}
(d/pull staff [:name {:manager [:name]}] 101)
;; => {:db/id 101 :name "Maya"}
```

Nora's map holds Bob's, which holds Maya's. With the wildcard, Bob's
`:manager` is Maya's map where a plain `'[*]` would have returned
`101`. Maya's own map has no `:manager` key.

A team is a small example of a many-valued reference. The database
below gives the team `201` three members. Two of them have a name and
the third, `104`, has no facts at all.

```clojure
(def teams
  (-> (d/empty-db {:name    {:type :string}
                   :members {:type :ref :many? true}})
      (d/db-with [{:db/id 101 :name "Maya"}
                  {:db/id 102 :name "Bob"}
                  {:db/id 201 :name "Platform" :members [101 102 104]}])))

(d/pull teams [:name {:members [:name]}] 201)
;; => {:db/id 201 :name "Platform" :members #{{:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"} {:db/id 104}}}
(d/pull teams [:name] 104) ;; => nil
```

`:members` is a set of three maps. The map for `104` holds its ID and
nothing else, and pulling `104` directly returns `nil`.

A map whose key is not a reference throws, whichever entity is asked
for. `:name` is a string, so it can't be followed.

```clojure
(try (d/pull staff [{:name [:name]}] 102)
     (catch :default error (ex-message error)))
;; => "A nested pull needs a reference attribute"
```

### An underscore reads a reference backwards { #reverse }

A reference is a fact about the entity that refers. Bob's fact
`[102 :manager 101]` belongs to Bob, and Maya has no fact that names
him. A pull of Maya can still ask who refers to her. An underscore
before the attribute's name turns the reference around: **`:_manager`**
stands for every entity whose `:manager` is the entity being pulled.

It goes in the two places where a reference attribute goes.

* **As a plain element**, `:_manager` returns the IDs of those
  entities.
* **As the key of a map**, `{:_manager [:name]}` returns their maps,
  each pulled with the inner pattern.

Either way the result is a set under the key `:_manager`, because any
number of entities can refer to the same one. That holds whether
`:manager` is single-valued or many-valued. When no entity refers to
this one, the key is left out.

Three limits apply.

* **The entity must have facts of its own.**
  [An entity exists](#result) while a fact has it as its entity. An ID
  that other entities refer to, and that has no facts, still pulls as
  `nil`.
* **`*` does not include it.** The wildcard returns the entity's own
  attributes. A reference read backwards has to be named.
* **The attribute must be a reference.** `:_name` throws, because
  `:name` holds a string. Where the schema itself declares an
  attribute whose name begins with an underscore, that attribute is
  read as itself.

In a namespaced attribute the underscore goes before the name, so
`:org/_parent` reads `:org/parent` backwards.
[Every reference has a reverse index](indexes.md#references-and-unique-attributes-are-always-indexed),
so reading one backwards is a lookup in that index and no table is
scanned.

In `staff`, Bob reports to Maya and Nora reports to Bob. The pulls
below ask who reports to each of the three.

```clojure
(d/pull staff [:name :_manager] 101)
;; => {:db/id 101 :name "Maya" :_manager #{102}}
(d/pull staff [:name {:_manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}
(d/pull staff [:name :_manager] 103)
;; => {:db/id 103 :name "Nora"}
```

Maya's map holds the set of IDs `#{102}`. Bob's holds a set of one
map, for Nora. Nobody reports to Nora, so her map has no `:_manager`
key.

The two directions combine. The pull below goes forwards from Nora to
her manager and then backwards to everyone who reports to him.

```clojure
(d/pull staff [:name {:manager [:name {:_manager [:name]}]}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}}
```

In `teams`, `:members` is many-valued and is read backwards in the
same way. Member `104` is named by the team and has no facts, so it
pulls as `nil` whatever the pattern asks.

```clojure
(d/pull teams [:name :_members] 101)
;; => {:db/id 101 :name "Maya" :_members #{201}}
(d/pull teams [:_members] 104) ;; => nil
```

### Three dots repeat the pattern along a reference { #recursion }

A chain of references has no fixed length. Nora's manager has a
manager, who may have one too, and a pattern that spells out each
level goes only as far as it was written. A map whose value is the
symbol **`...`** follows the reference for as long as it leads
somewhere. At each entity it reaches, it applies the pattern that
holds the map, the map included.

`[:name {:manager ...}]` therefore reads “return the name, and return
the manager in the same way”. A positive integer in place of `...`
sets a depth: `{:manager 2}` expands two levels below the entity
being pulled.

Recursion ends in one of three ways.

* **The reference runs out.** An entity without the reference has no
  entry for it, as in any pull.
* **The depth is used up.** A reference past the last level is still
  returned, as a map of its ID alone.
* **The path comes back to an entity it has already expanded.** When
  the pattern has been applied to an entity further up the same path,
  a reference to that entity is returned as a map of its ID alone. A
  cycle of references therefore ends after one turn.

A reference that is not expanded always looks the same, then: a map
holding `:db/id` and nothing else. That is also how
[a target with no facts](#nested) comes back.

Recursion combines with the rest of the pattern in four ways.

* **It works backwards.** `{:_manager ...}` returns the whole tree of
  reports below an entity.
* **It repeats the pattern that holds the map.** In
  `[:dept {:manager [:name {:manager ...}]}]` the repeated pattern is
  `[:name {:manager ...}]`, so `:dept` is returned once, at the top.
* **Each key counts its own depth.** A map can hold several recursive
  keys, and a level along one of them uses up none of another's.
* **An entity reached along two paths is expanded on each.** Only a
  return to an entity on the same path ends the recursion, so the
  result is always a tree.

The pattern holds a symbol, so it is quoted. The three pulls below
follow `:manager` from Nora to the top, follow it for one level, and
return everyone below Maya.

```clojure
(d/pull staff '[:name {:manager ...}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
(d/pull staff [:name {:manager 1}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101}}}
(d/pull staff '[:name {:_manager ...}] 101)
;; => {:db/id 101 :name "Maya" :_manager #{{:db/id 102 :name "Bob" :_manager #{{:db/id 103 :name "Nora"}}}}}
```

With a depth of one, Bob is expanded and Maya is not: her map holds
her ID alone, which shows that Bob has a manager without saying
anything about her.

The database below closes the chain into a cycle by making Nora the
manager of Maya.

```clojure
(def circular (d/db-with staff [[:db/add 101 :manager 103]]))

(d/pull circular '[:name {:manager ...}] 103)
;; => {:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya" :manager {:db/id 103}}}}
```

The pull goes from Nora to Bob to Maya. Maya's manager is Nora, who is
already on the path, so the pull returns Nora's ID and stops.

A recursive pull builds its tree each time it is called.
[`d/closure`](recursion.md#closure) is the maintained counterpart: it
keeps every pair of entities joined by a chain of one reference, as a
view that each transaction updates.

## `d/pull-many` returns one result for each ID, in the order given { #pull-many }

`(d/pull-many db attrs ids)` applies one pattern to a collection of
IDs. It returns a vector with one result for each ID, in
the order the IDs were given. Each result follows the rules of
`d/pull`. An ID that appears twice produces two results, and an ID
with no entity produces `nil` at its position. A
[lookup ref](#lookup-refs) may stand in place of any ID, and one that
names no entity also produces `nil`. The result therefore
lines up with the request, position for position.

The request below repeats `102` and includes `999`, which no entity
has.

```clojure
(d/pull-many db [:name] [102 999 101 102])
;; => [{:db/id 102 :name "Bob"} nil {:db/id 101 :name "Maya"} {:db/id 102 :name "Bob"}]
```

Four IDs give four results. `999` has no facts, so the second position
is `nil`. `102` was asked for twice and is returned twice.

The pattern is checked before any ID is read. An unknown attribute
throws even when the collection of IDs is empty. In the
example below, `:name` is declared and `:email` is not.

```clojure
(d/pull-many db [:name] []) ;; => []
(try (d/pull-many db [:email] [])
     (catch :default error (ex-message error)))
;; => "Unknown attribute"
```

### The display order and the visible window are chosen before the pull { #display-order }

`d/pull-many` keeps the caller's order.
[`d/q` returns a set of rows](eav.md#in-clojurescript), which has no
order unless the query
[asks for one](query-order.md#order-and-limit). Where the caller chooses
the order in which entities are displayed, it does so by sorting the
IDs taken from those rows. When only part of a long list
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
the [pull measurements](measurements.md#counts-and-page-reads),
pulling two attributes for 4,096 of 65,536 employees took 0.43 ms when
the IDs were adjacent and 0.61 ms when they were scattered.

### A nested pattern is read one level at a time { #nested-batches }

`d/pull-many` doesn't apply a [nested pattern](#nested) to one entity
after another. It reads the top level of the pattern for every
requested ID. It then collects the IDs that their references lead to,
puts them in ascending order and reads the next level once for all of
them, with the same walk of each EV table that a flat request gets. A
pattern three levels deep therefore costs three such reads, however
many entities were asked for.

An entity that several others refer to is read once and its map is
built once. Every reference to it holds that same map.

In the database below, Bob and Nora both report to Maya. The pull asks
for the two of them with their manager.

```clojure
(def flat-team (d/db-with staff [[:db/add 103 :manager 101]]))

(def reports (d/pull-many flat-team [:name {:manager [:name]}] [102 103]))
reports
;; => [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}} {:db/id 103 :name "Nora" :manager {:db/id 101 :name "Maya"}}]
(identical? (:manager (first reports)) (:manager (second reports))) ;; => true
```

The two results hold one map for Maya, which `identical?` confirms.
The maps are immutable, so sharing one changes nothing a caller can
see except the memory used.

[Recursion](#recursion) is read in the same way. The pull first finds
every entity that the recursive references can reach from the
requested IDs, one batch of references at a time. It reads them all
together and then assembles each result along its own path. The pull
keeps the entities of the current path in a list of its own, so a
chain thousands of entities long doesn't exhaust the call stack.

That holds for the map that `d/pull` and `d/pull-many` return. A
[pull expression in a query](query-pull.md#pull-in-find) puts the map in
a row of a set, and a set hashes and compares its rows on the call
stack. There a map nested some thousands of levels deep is refused
with a message that names the pattern, and a depth in the pattern
avoids it. A view refuses such a map whatever the number of its rows,
and a fresh query refuses it in a result of more than eight rows.

A request for many entities should therefore be one `d/pull-many`
call. A `d/pull` for each ID returns the same maps, and reads every
level again for every ID.

## A query can return the maps in its rows { #in-a-query }

A query and a pull are usually used together: the query finds the
entities and the pull reads them. A
[pull expression in `:find`](query-pull.md#pull-in-find) does both in
one call. `(pull ?e pattern)` takes the place of the variable, and
each row holds the map of the entity where it would have held the ID.
The pattern is any pattern on this page.

```clojure
(d/q '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :salary ?pay] [(< ?pay 100000)]]
     staff)
;; => #{[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}]}
```

The query pulls the distinct entities of the column in one batch, in
ascending order of ID, so it reads the EV tables as one
[`d/pull-many`](#nested-batches) call over those entities would. The
maps differ from those of `d/pull` in one respect. `d/pull` returns
`nil` for an ID with no facts. A row always has its column, so there
the entity is a map of its ID alone, as it is where a
[nested pattern](#nested) meets a reference to such an entity.

Written in the [collection form](query-forms.md#find-forms), the query
returns the maps as a vector with no rows around them. That is the
value that `d/pull-many` returns for the IDs of the query, from one
call.

```clojure
(d/q '[:find [(pull ?e [:name]) ...] :where [?e :salary ?pay] [(< ?pay 100000)]] staff)
;; => [{:db/id 102 :name "Bob"}]
```

Two cases still call for `d/pull-many`.

* **A window in an order that the caller sorts.** A query with
  [`:order-by` and `:limit`](query-order.md#order-terms) returns the first
  twenty of a list and pulls those twenty alone. For an order that a
  query cannot give, such as one that ignores case, query for the IDs
  and the sort key, sort, cut, and
  [pull the window](#display-order). A pull expression in that query
  would build a map for every row. Where the window has to stay
  current, [a query pulls the IDs of the window](re-frame2.md#paging)
  in place of `d/pull-many`.
* **IDs that are already known.** A pull by ID needs no query.

A [materialised view](views.md#pulled-columns) accepts a pull
expression and keeps the maps current. That is what the two-call form
cannot do: a view of IDs does not change when an attribute of one of
its entities does, so a caller who pulls from it has nothing to tell
them when to pull again.
