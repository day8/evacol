# Pull: one entity's facts as a map

**Pull** takes an entity ID and returns that entity's facts as one
map, with an entry for each attribute. A query answers “which
entities?” with a set of rows. Pull answers “what is known about this
entity?” with a map.

`d/pull` reads one entity. What it returns is chosen by a **pattern**,
a vector that lists the attributes wanted. A pattern is plain data, as
a query is.

The examples use the three employees of the staff table. The
[schema](values.md#schema) also declares `:skill`, which can hold many
values, and `:manager`, whose value is another employee's ID. No
employee has either of them yet.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill holds many values, and :manager is a reference.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}
                   :manager {:type :ref}})
      ;; The three employees. None has a skill or a manager yet.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## `d/pull` returns one entity as a map { #pull }

`(d/pull db attrs id)` takes a
[database](values.md#database-values), a pattern and an entity ID. The
result is a map with the ID under `:db/id` and one entry for each
requested attribute that the entity has. When the database holds no
fact about the ID, it returns `nil`.

The pull below asks for Bob's name and salary.

```clojure
;; Bob's name and salary.
(d/pull db [:name :salary] 102)
;; => {:db/id 102 :name "Bob" :salary 95000}
```

The map gathers two of Bob's [facts](eav.md#eav), `[102 :name "Bob"]`
and `[102 :salary 95000]`. Their shared entity becomes the value of
`:db/id`. Each attribute becomes a key, with the fact's value under
it.

Because a pattern is data, a program can keep one in a var and read
any entity with it. The pattern below serves two employees.

```clojure
;; One pattern, kept in a var, reads two employees.
(def card [:name :dept])

(d/pull db card 101) ;; => {:db/id 101 :name "Maya" :dept :engineering}
(d/pull db card 103) ;; => {:db/id 103 :name "Nora" :dept :sales}
```

## The pattern lists what to return { #attribute-vector }

Most elements of a pattern are attributes declared in the schema, and
the result has an entry for each one the entity has. Two other
elements, `*` and `:db/id`, have a meaning of their own.

* **`*`** is the **wildcard**. It asks for every attribute the entity
  has. It is a symbol, so the pattern is quoted to pass it as data:
  `'[*]`. The name of a declared attribute beside it adds nothing,
  since the wildcard already covers it.
* **`:db/id`** is always returned. Listing it is allowed and changes
  nothing.

The empty pattern `[]` asks for no attributes, so the result is
`:db/id` alone. That makes it a test of whether an entity exists. The
three pulls below use the wildcard, the empty pattern and `:db/id`.

```clojure
;; The wildcard, the empty pattern, and :db/id beside an attribute.
(d/pull db '[*] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000}
(d/pull db [] 102)             ;; => {:db/id 102}
(d/pull db [:db/id :name] 102) ;; => {:db/id 102 :name "Bob"}
```

The wildcard returns Bob's three attributes. `:skill` and `:manager`
are declared, but Bob has no fact for either, so the map has no entry
for them.

An attribute that the schema doesn't declare is an error, where an
attribute that the entity lacks is only left out. The pull below asks
for `:email`, which the schema doesn't declare.

```clojure
;; The schema does not declare :email.
(try (d/pull db [:name :email] 102)
     (catch :default error (ex-message error)))
;; => "Unknown attribute"
```

A pattern can hold two more kinds of element, a map and an attribute
with an underscore before its name. Both
[follow a reference](pull-references.md) to another entity. Anything
else in the pattern throws. So does a pattern that is not a vector,
and an ID that is not a valid [entity ID](values.md#entity-ids). The
pull reference lists
[every element a pattern can hold](pull-reference.md#pattern-elements)
and [every message](pull-reference.md#messages).

## The result leaves out what is missing { #result }

The result is an ordinary ClojureScript map, or `nil`. Four rules
decide its content.

* **A missing attribute is omitted.** The map has no key for an
  attribute the entity lacks, and no `nil` stands in for it.
  [An absent value](transactions.md#missing-values) is the absence of a
  fact.
* **A missing entity is `nil`.** An entity exists while at least one
  fact has it as its entity.
* **A reference comes back as an ID.** Pull returns the number.
  Returning the entity it names takes
  [a map in the pattern](pull-references.md#nested).
* **A many-valued attribute comes back as a set**, even when it holds
  one value. With no values it is omitted, like any other missing
  attribute.

The first two rules show in `db`, where nobody has a manager and no
entity has the ID `999`.

```clojure
;; Bob has no manager, and no entity has the ID 999.
(d/pull db [:name :manager] 102) ;; => {:db/id 102 :name "Bob"}
(d/pull db '[*] 999)             ;; => nil
(d/pull db [] 999)               ;; => nil
```

Bob's map has no `:manager` key. A pull of `999` returns `nil`
whatever it asks for.

`:manager` is a [reference](eav.md#references). The database below
adds two of them: Bob reports to Maya, and Nora reports to Bob.

```clojure
;; Bob reports to Maya, and Nora reports to Bob.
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
;; Maya gets one skill and Bob two. Nora has none.
(def skilled
  (d/db-with staff [[:db/add 101 :skill :sql]
                    [:db/add 102 :skill :sql]
                    [:db/add 102 :skill :python]]))

;; The skills of Bob, of Maya and of Nora.
(d/pull skilled [:name :skill] 102)
;; => {:db/id 102 :name "Bob" :skill #{:sql :python}}
(d/pull skilled [:name :skill] 101)
;; => {:db/id 101 :name "Maya" :skill #{:sql}}
(d/pull skilled [:name :skill] 103)
;; => {:db/id 103 :name "Nora"}
```

Maya's single skill is still a set. Nora's map has no `:skill` key. It
doesn't hold an empty set.

## A lookup ref can stand for the ID { #lookup-refs }

The third argument of `d/pull` names an entity, and an entity can be
named by a value as well as by its ID. A
[lookup ref](lookup-refs.md#lookup-refs) is a vector of a unique attribute
and a value, such as `[:email "bob@example.com"]`. It stands for the
entity that holds that value, and `d/pull` accepts one in place of the
ID.

The result is the same map that the ID would give, with the entity's
own ID under `:db/id`. When no entity holds the value the result is
`nil`, as it is for an ID with no facts. `(d/entid db ref)` returns
the ID alone.

The staff schema has no unique attribute, so the example below uses a
second database in which each person has an email address that nobody
else has.

```clojure
;; A second database, in which :email is unique.
(def contacts
  (-> (d/empty-db {:name  {:type :string}
                   :email {:type :string :unique? true}})
      (d/db-with [{:db/id 101 :name "Maya" :email "maya@example.com"}
                  {:db/id 102 :name "Bob"  :email "bob@example.com"}])))

;; A lookup ref in place of the ID. Nobody has the second address.
(d/pull contacts [:name] [:email "bob@example.com"])
;; => {:db/id 102 :name "Bob"}
(d/pull contacts [:name] [:email "zed@example.com"]) ;; => nil
(d/entid contacts [:email "bob@example.com"]) ;; => 102
```

Bob is found by his address. Nobody has the address `zed@example.com`,
so that pull returns `nil`.
