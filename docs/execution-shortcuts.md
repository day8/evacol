# Count shortcuts: counts read from numbers the database already keeps { #count-shortcuts }

A **count shortcut** answers a count without building bindings or
visiting every entity it counts. Most of them read a number that the
database already keeps for another purpose: the length of a table, the
number of entities in a [field set](ea.md#field-sets), the size of a
set in a reverse index. There are five, and each fits one shape of
query.

A count is never zero. When nothing matches, a query that a shortcut
answers returns [the empty set](aggregate-functions.md#empty-input).

The examples use three employees. The schema also declares `:manager`,
a [reference](eav.md#references) to another employee. `staff` holds no
`:manager` facts. In `unpaid`, Bob's salary has been retracted. In
`org`, Bob reports to Maya and Nora reports to Bob. The examples print
the counts. How each was reached is stated.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; Three employees. None has a manager.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; Bob's salary is retracted.
(def unpaid (d/db-with staff [[:db/retract 102 :salary]]))

;; Bob reports to Maya, and Nora reports to Bob.
(def org
  (d/db-with staff [[:db/add 102 :manager 101]
                    [:db/add 103 :manager 102]]))
```

## Row counts { #row-counts }

A single-valued attribute has at most one row for each entity, so the
number of rows in its EV table is the number of entities that have the
attribute. The query below reads that number. A many-valued attribute
can have several rows for one entity, so its entities are counted from
the field sets instead.

```clojure
;; The number of rows in the :salary table of each database.
(d/q '[:find (count ?e) :where [?e :salary _]] staff) ;; => #{[3]}
(d/q '[:find (count ?e) :where [?e :salary _]] unpaid) ;; => #{[2]}
```

## Field-set counts { #field-set-counts }

Entities with the same attributes share one
[field set](ea.md#field-sets), and the database keeps the number of
entities in each. The count of entities that have every one of several
attributes is the sum over the field sets that contain them all. No EV
table is read.

For example, the query below counts the employees who have both a
department and a salary. In `unpaid`, Bob has no salary, so there are
two field sets. Maya and Nora share `#{:name :dept :salary}`, whose
count is 2. Bob has `#{:name :dept}`, whose count is 1. Only the first
contains both attributes, and its count is the answer.

```clojure
;; Both patterns test only that the attribute is present.
(d/q '[:find (count ?e) :where [?e :dept _] [?e :salary _]] unpaid)
;; => #{[2]}
```

**Limits.** A field set records which attributes an entity has and
nothing about their values, so a test on a value still needs the
column. The shortcut is also used only while the database has
[few field sets](execution-reference.md#limits). Past that bound the
query [intersects sorted arrays of IDs](execution-scans.md#id-intersection).
The bound changes the route and never the answer.

## The size of a set in a reverse index { #index-set-sizes }

A lookup in a reverse index
[returns a set](indexes.md#what-a-lookup-returns), and the size of the
set is the count. The shortcut applies when one exact value of an
indexed attribute is the only test.

For example, `:manager` is a reference, so it has a reverse index, and
the count below is the size of the set stored under `101`.

```clojure
;; The employees whose manager is Maya, entity 101.
(d/q '[:find (count ?e) :where [?e :manager 101]] org) ;; => #{[1]}
```

## Counts for each value { #counts-for-each-value }

A query made of one pattern with both positions unknown, whose `:find`
is the value with a count of the entity, asks how many entities have
each value. With a reverse index, each count is the size of one set.
Without one, `d/q` counts the codes in each block and merges the block
totals by value. A block without codes contributes one count for each
row. The E column is not read.

```clojure
;; How many employees each department has.
(d/q '[:find ?dept (count ?e) :where [?e :dept ?dept]] staff)
;; => #{[:engineering 2] [:sales 1]}

;; How many employees report to each manager.
(d/q '[:find ?boss (count ?e) :where [?e :manager ?boss]] org)
;; => #{[101 1] [102 1]}
```

The first query counts the three codes of the `:dept` block. The
second reads two set sizes from the reverse index on `:manager`.
Counting rows is the same as counting entities here because each
`[entity value]` pair is stored once, also for a many-valued
attribute.

**Limits.** With membership tests added, the query has to find the
entities that pass first, in a
[fused count](execution-counts.md#lined-up-blocks) when it can be. A
join, a second grouping variable, a `sum` for each value or another
`:with` variable needs the individual bindings.

## Counts through a single-valued reference { #counts-through-a-reference }

A query can count the entities that refer to a selected group of
entities without visiting them. When
[membership tests](execution-scans.md#strategies) select the targets
and the reference is single-valued, the count is the sum of the sizes
of the targets' sets in the reference's reverse index. Each referring
entity points at one target, so the sets of two targets cannot overlap
and their sizes can be added.

For example, the query below counts the employees whose manager is in
Engineering.

```clojure
(d/q '[:find (count ?e)
       :where
       [?boss :dept :engineering] ;; the membership test selects the targets
       [?e :manager ?boss]]       ;; a single-valued reference to a target
     org)
;; => #{[2]}
```

The membership test selects the engineers, `[101 102]`. The reverse
index on `:manager` holds `101 → #{102}` and `102 → #{103}`, and the
answer is the sum of the two sizes. The
[count measurements](measurements.md#counts-and-page-reads) time a
query of this shape that adds 16 set sizes.

**Limits.** With a many-valued reference the sets can overlap, so the
query lists the referring entities and counts the distinct ones. It
does the same when a further clause tests the referring entity, when
`:with` names another variable, or when `:find` asks for anything
besides the count.
