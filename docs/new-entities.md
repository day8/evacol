# New entities: allocated IDs and temporary IDs

A [transaction](transactions.md#transactions) can add an entity
without choosing its ID. An entity map that has no `:db/id` describes
an entity that does not exist yet, and the database **allocates** the
ID. A **temporary ID** names such an entity for the length of one
transaction, so that the other edits of the transaction can refer to
it, and the [report](transaction-report.md#transaction-report) of
`d/with` says which ID it received.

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

## A map without `:db/id` creates a new entity { #new-entities }

For an entity map that has no `:db/id` entry, the database allocates
the ID: it chooses the ID and asserts the map's facts about it. A
`:db/id` of `nil` counts as absent. Two maps without `:db/id` are two
entities, even when the maps are equal.

A new entity must be given at least one fact, because an entity
[exists only through its facts](values.md#entity-ids). A map with no
attributes, or with nothing but empty collections, throws.

For example, the transaction below adds two employees to `team`
without choosing their IDs. The last call is a map that asserts
nothing.

```clojure
;; Two maps without :db/id: two new employees.
(def hired
  (d/db-with team [{:name "Omar" :dept :sales}
                   {:name "Pia" :dept :engineering :manager 101}]))

(vec (d/datoms hired :name))
;; => [[101 "Maya"] [102 "Bob"] [103 "Nora"] [104 "Omar"] [105 "Pia"]]

;; A map that asserts nothing.
(error-message #(d/db-with team [{}]))
;; => "A new entity needs at least one fact"
```

The highest ID in `team` is `103`, so Omar is `104` and Pia is `105`.

The ID of a new entity can be read from the report, whose `:changes`
hold each new fact with its entity.

```clojure
;; The report shows the ID that Omar was given.
(:changes (d/with team [{:name "Omar" :dept :sales}]))
;; => {:name {[104 "Omar"] 1} :dept {[104 :sales] 1}}
```

## The allocation mark decides the next ID { #allocation-mark }

Each database value carries an **allocation mark**, the highest entity
ID that it or any database it descends from has used. A new entity
gets the mark plus one, and the mark of the new database rises to
match. An empty database has a mark of zero, so its first new entity
is `1`.

Four rules govern the mark.

* **An explicit ID raises it.** A fact added with an ID above the
  mark, as its entity or as the value of a `:ref` attribute, moves the
  mark to that ID. A new entity is therefore never given an ID that a
  reference already names.
* **It never falls.** Retracting an entity does not free its ID, so an
  ID that has left the database is not given to another entity later.
* **It belongs to the database value.** Two transactions applied to
  the same parent each start from the parent's mark, so two
  [branches](values.md#database-values) can give the same ID to
  different entities.
* **A failed transaction allocates nothing.** It returns no database,
  and the parent's mark is as it was.

Within one transaction, new entities created by maps without `:db/id`
take their IDs in the order in which their maps appear. Every one of
those IDs is above every
explicit ID that the transaction names, in an addition or in a
retraction, wherever in the transaction that ID appears. An explicit
ID therefore never refers to an entity that the same transaction
creates. A transaction that needs an ID above 4,294,967,295 throws.

For example, the first two transactions below retract Pia and then
add another employee. The third and the fourth are applied to `team`
separately, and each adds one employee. The last adds an employee to a
database in which Nora's manager is `200`, an ID with no facts of its
own.

```clojure
;; Pia, entity 105, is retracted, and then Quinn is added.
(def refilled
  (-> hired
      (d/db-with [[:db/retractEntity 105]])
      (d/db-with [{:name "Quinn"}])))

(vec (d/datoms refilled :name))
;; => [[101 "Maya"] [102 "Bob"] [103 "Nora"] [104 "Omar"] [106 "Quinn"]]

;; Two branches of team. Each gives its new employee the next ID.
(get-in (d/with team [{:name "Omar"}]) [:changes :name]) ;; => {[104 "Omar"] 1}
(get-in (d/with team [{:name "Uma"}]) [:changes :name])  ;; => {[104 "Uma"] 1}

;; Nora's manager becomes 200, an ID with no facts, before Vic is added.
(get-in (d/with (d/db-with team [[:db/add 103 :manager 200]]) [{:name "Vic"}])
        [:changes :name])
;; => {[201 "Vic"] 1}
```

Quinn is `106`, and `105` stays unused. Omar and Uma are both `104`,
each in a database of their own. The reference to `200` raised the
mark, so Vic is `201`.

## A negative ID is a temporary ID { #temporary-ids }

A map without `:db/id` cannot be mentioned anywhere else in its
transaction, because it has no ID to be mentioned by. A temporary ID
gives a new entity a name that lasts for one transaction. It is a
negative integer, written where the entity ID goes: as the `:db/id` of
an entity map or as the `e` of `[:db/add e a v]`. Real IDs are
positive, so the sign tells the two apart.

Every use of one temporary ID within a transaction names the same new
entity. The database allocates one real ID for it and stores that ID
wherever the temporary ID stood. The number carries no meaning beyond
the transaction: `-1` in the next transaction is another entity.

A temporary ID may also be the value of a `:ref` attribute, single or
many-valued, in a map or in `:db/add`. One transaction can therefore
create several entities that refer to each other. A reference may come
before the edit that describes its entity. Under an attribute of any
other type, a negative number is an ordinary value. An entity map
nested inside another map as the value of a `:ref` attribute is an
error, so each new entity is written as an edit of its own.

New entities take their IDs in the order in which the transaction
first mentions them, as an entity or as a reference. A map without
`:db/id` takes its turn in the same order.

A temporary ID must be the entity of at least one fact that the
transaction adds. One that appears only as a reference throws, and the
reference lists
[the other uses that throw](transaction-reference.md#temporary-id-rules).

For example, the first transaction below creates two employees, Rae
as `-1` and Sam as `-2`. Its first edit makes Sam Nora's manager, and
Rae reports to him too. In the second transaction, `-1` is a manager
with no facts of its own.

```clojure
;; Rae is -1 and Sam is -2. Sam is referred to before his own map.
(def hiring
  (d/with team [[:db/add 103 :manager -2]
                {:db/id -1 :name "Rae" :dept :sales :manager -2}
                {:db/id -2 :name "Sam" :dept :sales}
                [:db/add -1 :skill :sql]]))

;; The managers: Nora, 103, and Rae, 105, both report to Sam, 104.
(vec (d/datoms (:db-after hiring) :manager))
;; => [[102 101] [103 104] [105 104]]
(get-in hiring [:changes :skill]) ;; => {[105 :sql] 1}

;; -1 is only a reference here, so the new entity has no fact.
(error-message #(d/with team [[:db/add 103 :manager -1]]))
;; => "A new entity needs at least one fact"
```

The first edit mentions `-2` before any edit mentions `-1`, so Sam is
`104` and Rae is `105`, although Rae's map comes before Sam's. Both
references to Sam were written before his own map, and both hold
`104`. The last edit of the first transaction adds a skill to Rae by
the same temporary ID.

## `:tempids` reports the ID behind each temporary ID { #tempids }

The report of `d/with` holds the allocation under `:tempids`, a map
from each temporary ID of the transaction to the real ID it received.
A map without `:db/id` has no entry there, because it has no temporary
ID to be listed under. An entity whose ID the program needs afterwards
should be given a temporary ID.

The first report below is that of `hiring`. The second transaction
adds Omar with a map that has no `:db/id` and Pia under a temporary
ID.

```clojure
;; The real ID behind each temporary ID of hiring.
(:tempids hiring) ;; => {-1 105 -2 104}

;; Omar has no temporary ID, so only Pia is reported.
(:tempids (d/with team [{:name "Omar"}
                        {:db/id -1 :name "Pia"}]))
;; => {-1 105}
```

Omar took `104`, and only Pia's ID is reported.
