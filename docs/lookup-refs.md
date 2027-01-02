# Lookup refs and upsert: naming an entity by a unique value

An entity ID is the database's own name for an entity. A program often
knows the entity by something else: an email address, a product code,
or the key that a server uses for it. A **lookup ref** names an
existing entity by such a value, wherever a
[transaction](transactions.md#transactions) takes an entity ID.

An **upsert** covers the case in which the program cannot say whether
the entity exists. A map that carries the value updates the entity
that holds it, and creates the entity when none does.

The examples use `team`: the three employees of the staff table, each
with an email address, and with the skills and managers that
[Transactions](transactions.md#assertion) gave them. `error-message`
returns the message of the exception that a call throws.

```clojure
(require '[evacol.core :as d])

;; The schema: the three attributes of the staff table and four more.
(def schema
  {:name    {:type :string}
   :email   {:type :string :unique? true}
   :dept    {:type :keyword :index? true}
   :salary  {:type :int}
   :active  {:type :boolean}
   :skill   {:type :keyword :many? true}
   :manager {:type :ref}})

;; The three employees of the staff table.
(def staff
  (d/db-with (d/empty-db schema)
    [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
     {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
     {:db/id 103 :name "Nora" :dept :sales       :salary 105000}]))

;; The same employees with email addresses, skills and managers.
(def team
  (d/db-with staff
    [{:db/id 101 :email "maya@example.com" :skill [:sql]}
     {:db/id 102 :email "bob@example.com" :skill [:sql :python] :manager 101}
     [:db/add 103 :email "nora@example.com"]
     [:db/add 103 :manager 102]
     [:db/add 103 :active false]]))

;; The message of the exception that a call throws.
(defn error-message [f]
  (try (f) (catch :default error (ex-message error))))
```

## A lookup ref names an entity by a unique value { #lookup-refs }

A lookup ref is a vector of an attribute and a value, such as
`[:email "bob@example.com"]`. It stands for the entity that has that
value for that attribute. The attribute must be
[`:unique?`](values.md#schema), so that the value belongs to at most
one entity.

A transaction accepts a lookup ref wherever it accepts the ID of an
existing entity.

* **As the entity of an edit.** It can be the `:db/id` of an entity
  map and the `e` of `:db/add`, `:db/retract` and `:db/retractEntity`.
* **As the value of a `:ref` attribute.** It can be the value in a
  map, in `:db/add` and in `:db/retract`.

Outside a transaction, `(d/entid db ref)` returns the ID that a lookup
ref names, or `nil` when no entity holds the value.

For example, the transaction below names all three employees by email.
It gives Bob a salary, makes Maya the manager of Nora and takes one of
Bob's skills away. The last call uses `:name`, which is not unique.

```clojure
;; Three edits that name employees by email: a salary for Bob, Maya as
;; Nora's manager, and :python taken from Bob.
(def renamed
  (d/with team [{:db/id [:email "bob@example.com"] :salary 99000}
                [:db/add [:email "nora@example.com"] :manager [:email "maya@example.com"]]
                [:db/retract [:email "bob@example.com"] :skill :python]]))

;; The changes are recorded under the entity IDs.
(:changes renamed)
;; => {:salary {[102 95000] -1 [102 99000] 1} :manager {[103 102] -1 [103 101] 1} :skill {[102 :python] -1}}

;; Outside a transaction, d/entid resolves a lookup ref.
(d/entid team [:email "bob@example.com"]) ;; => 102
(d/entid team [:email "zed@example.com"]) ;; => nil

;; :name is not a unique attribute.
(error-message #(d/db-with team [[:db/add [:name "Bob"] :salary 1]]))
;; => "A lookup ref needs a unique attribute"
```

Every change is recorded under an entity ID. The three addresses were
resolved to `102`, `103` and `101` when the edits were applied.
`:name` is refused although only one employee is called Bob, because
the schema does not declare it `:unique?`.

## A lookup ref is resolved against the transaction so far { #lookup-ref-resolution }

A lookup ref is resolved when its edit is applied, and it sees the
effect of the edits before it. It finds an entity that an earlier edit
of the same transaction created or gave the value to. It does not find
an entity from which an earlier edit took the value away.

[Uniqueness is checked once, on the outcome](transaction-report.md#uniqueness),
so two entities can hold one value for part of a transaction. The
value names neither of them while they do, and a lookup ref that asks
for it then throws.

When no entity holds the value, a lookup ref that is the entity of an
addition throws, because the edit has no entity to add to. One that is
the entity of a retraction changes nothing, as the retraction of an ID
with no facts changes nothing. The reference gives
[the outcome in every position](transaction-reference.md#lookup-ref-outcomes).

The first transaction below creates Rae and names her by her address
in its second edit. Nobody in `team` has the address
`zed@example.com`: the second call adds a fact to that missing entity
and the third retracts it. In the fourth, Nora is given Bob's address
before the lookup ref asks whose it is.

```clojure
;; The first edit creates Rae, and the second names her by her address.
(get-in (d/with team [{:name "Rae" :email "rae@example.com"}
                      [:db/add [:email "rae@example.com"] :dept :sales]])
        [:changes :dept])
;; => {[104 :sales] 1}

;; Nobody has this address, so an addition to its entity throws.
(error-message #(d/db-with team [[:db/add [:email "zed@example.com"] :salary 1]]))
;; => "A lookup ref names no entity"

;; A retraction of that entity changes nothing.
(identical? team (d/db-with team [[:db/retractEntity [:email "zed@example.com"]]]))
;; => true

;; Nora is given Bob's address, so two entities hold it when it is looked up.
(error-message #(d/db-with team [[:db/add 103 :email "bob@example.com"]
                                 [:db/add [:email "bob@example.com"] :salary 1]
                                 [:db/add 102 :email "rob@example.com"]]))
;; => "Unique value already in use"
```

Rae's address was found although `team` does not hold it, because the
first edit of the same transaction gave it to her. Without its second
edit the last transaction succeeds, because Bob has another address by
the time uniqueness is checked.

## An upsert attribute lets a map name an existing entity { #upsert }

A program that receives records from elsewhere usually cannot say
whether each record is new. A row from a server carries the server's
key and no EvaCol ID. To store the row, the program would have to ask
whether an entity already has that key, and then write either an
update or a new entity. An upsert is both in one edit: it updates the
entity if there is one and inserts it if there is not.

An **upsert attribute** is one declared with `:unique? true` and
`:upsert? true`. An entity map with no `:db/id`, or with a
[temporary ID](new-entities.md#temporary-ids), ordinarily describes a
new entity. When the map carries a value of an upsert attribute, an
**upsert value**, and an entity already holds that value, the map is
about that entity instead.
Its facts are asserted about the entity by the
[usual rules](transactions.md#replace-or-accumulate), and no ID is
allocated. When no entity holds the value, the map creates one as
before, and the new entity holds the value from then on. The value is
also looked for among the earlier edits of the same transaction, so
two maps of one transaction that carry the same new value are about
one new entity.

The same holds for `[:db/add e a v]` whose `e` is a temporary ID.
Every use of one temporary ID in a transaction names one entity, so a
temporary ID that one edit finds to be an existing entity names that
entity in every other edit: in the edits that come before it and in
every reference to it. The transaction has the result it would have
with the ID of that entity written wherever the temporary ID stands.
The [`:tempids`](new-entities.md#tempids) of the report map the
temporary ID to the ID of that entity. This is how a program learns
which entity a record turned out to be.

For example, `directory` below has the schema of `team` with `:email`
made an upsert attribute. The transaction that follows
holds three records keyed by email. Bob and Maya exist, and Rae does
not.

```clojure
;; Maya and Bob, under the schema of team with :email made an upsert attribute.
(def directory
  (d/db-with (d/empty-db (assoc-in schema [:email :upsert?] true))
             [{:db/id 101 :name "Maya" :email "maya@example.com" :dept :engineering}
              {:db/id 102 :name "Bob" :email "bob@example.com" :dept :engineering}]))

;; Three records keyed by email. Bob and Maya exist, and Rae does not.
(def synced
  (d/with directory [{:email "bob@example.com" :dept :sales :skill [:sql]}
                     {:db/id -1 :email "rae@example.com" :name "Rae" :manager -2}
                     {:db/id -2 :email "maya@example.com" :active true}]))

;; -1 is the new entity 103, and -2 turned out to be Maya, entity 101.
(:tempids synced) ;; => {-1 103 -2 101}
(select-keys (:changes synced) [:dept :name :manager])
;; => {:dept {[102 :engineering] -1 [102 :sales] 1} :name {[103 "Rae"] 1} :manager {[103 101] 1}}
```

The first map has no ID and Bob's address, so it changed Bob's
department. Rae's address was new, and she became entity `103`, the
only entity to gain a name. Her map refers to `-2` before the third
map shows that `-2` is Maya, and her manager is `101`.

## What an upsert does not do { #upsert-limits }

Three rules limit an upsert.

* **It applies only to an entity named without an ID.** An edit with
  an explicit ID or with a lookup ref already says which entity it is
  about. That holds also when the lookup ref finds an entity that the
  transaction created. Giving the entity a value that another entity
  holds is a [uniqueness](transaction-report.md#uniqueness) conflict.
* **It needs `:upsert? true`.** A value of a plain `:unique?`
  attribute never redirects an edit. It is a conflict when another
  entity holds it.
* **One map, or one temporary ID, is about one entity.** Upsert values
  under it that belong to two entities make the transaction throw. The
  reference gives
  [the exact rule](transaction-reference.md#upsert-resolution).

Each of the next three transactions is a conflict. The first gives
Bob, named by his ID, the address that Maya holds. In the second, one
temporary ID carries the addresses of two people. The third is applied
to `team`, whose `:email` is unique and does not upsert.

```clojure
;; Bob, named by his ID, is given the address that Maya holds.
(error-message #(d/with directory [{:db/id 102 :email "maya@example.com"}]))
;; => "Unique value already in use"

;; One temporary ID carries the addresses of two people.
(error-message #(d/with directory [{:db/id -1 :email "bob@example.com"}
                                   {:db/id -1 :email "maya@example.com"}]))
;; => "Upsert values name two entities"

;; In team, :email is unique and does not upsert.
(error-message #(d/db-with team [{:email "bob@example.com" :dept :sales}]))
;; => "Unique value already in use"
```
