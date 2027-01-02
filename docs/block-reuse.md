# Which arrays a write shares, and when it packs a block again

A transaction [writes a new block](block-updates.md#updating) in place
of each block that holds a changed fact. The new block need not be new
throughout. Where a change leaves the contents of an array exactly
right, the new block shares that array with the block it replaces, and
the engine recognises a fixed set of such changes. For any other
change it **packs** the block again: it builds every array of the
block afresh from the rows. One write is handled apart. Where an
entity has a block of numbers or of distinct strings to itself, a
transaction that only gives it more values
[copies the block](#many-values) with the new values in front, and
does not pack it.

The examples start from the three employees used throughout these
pages. In `with-offices` two of the three offices are the same, so the
office block has a [dictionary](block-values.md#string-columns).

```clojure
(require '[evacol.core :as d])

;; The three employees. Nobody has an office yet.
(def staff
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}
                   :office {:type :string}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; Maya and Bob get the same office, and Nora another.
(def with-offices
  (d/db-with staff [{:db/id 101 :office "Sydney"}
                    {:db/id 102 :office "Sydney"}
                    {:db/id 103 :office "Perth"}]))
```

## The changes that leave an array as it was { #array-reuse }

The table lists the changes that the engine recognises, with the
arrays that the new block gets of its own and those it shares with the
block it replaces. In the first four cases, the entity concerned has a
single row in the block.

| Change within one block | Arrays written | Arrays shared |
| --- | --- | --- |
| A number or a reference replaced by another | V | E |
| One of several rows with the same value changed to another value already in the dictionary | Codes | E and the dictionary |
| The only row with a value changed to a value new to the block | Dictionary | E and the codes |
| A direct string changed to a string new to the block | Direct strings | E |
| One fact appended after the last ID of a block that is not full | V, and E when offsets are needed | The dictionary, where the block has one |
| One fact appended after the last ID of a full block | A new block of one row | The full block |
| Rows removed, and none added | V, and E when offsets are needed | The dictionary |

The two rows for an appended fact apply when that fact is the
transaction's only change to the table and the entity has no row in
the block yet. After a full block, a value of any kind starts the new
block. In a block that is not full, a value that goes behind a
dictionary must already be in the dictionary and a direct string must
be new to the block, while a number, a reference and a boolean are
always appended. A dictionary is shared only while every entry is in
use and no new entry is needed. The dictionary of a `:boolean` block
is always `[false true]`, and it is kept through an append or a
removal that leaves one of the two in use, though replacing the only
`false` or `true` packs the block again. Strings stay in a direct
array only while they remain distinct, and behind a dictionary only
while one of them repeats.

The same sharing applies to several replacements in one block. Each
addition must replace the single row of a different entity, every old
code must remain in use and no new code may be needed. The engine
copies the changed array once for the whole batch. An equal number of
additions and retractions is not enough. Removing one row from each of
two entities and adding two rows to the first changes E.

For example, moving Bob from Sydney to Perth changes one of two
`"Sydney"` rows to a string already in the dictionary. The new block
has new codes. Both blocks share one dictionary of two entries, which
[`d/retained-info`](block-updates.md#retained-info) counts once.

```clojure
;; Bob moves to Perth, a string already in the dictionary.
(def moved (d/db-with with-offices [{:db/id 102 :office "Perth"}]))

;; The dictionary is as it was. Bob's code was 0 and is now 1.
(d/string-block moved :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Perth"] :codes [0 1 1]}

;; Two arrays of three codes, and one dictionary of two entries.
(d/retained-info [with-offices moved] :office)
;; => {:bytes 6 :buffers 2 :blocks 2 :dictionary-entries 2}
```

## Rows removed from a block are copied in one pass { #removals }

The last row of the table of [changes](#array-reuse) covers any number
of removals from one block, of one entity or of many, whatever the
transaction does to the table's other blocks. The rows that stay are
copied to new arrays in one pass, in the order they had. A row that
stays keeps its code, so the dictionary is shared when each of its
entries still occurs among those rows. When an entry would go unused,
or the strings that stay would all be distinct, the block is packed
again and gets a dictionary of its own. A block that loses every row
is dropped.

For example, the transaction below removes three of six departments.
Both entries of the dictionary still occur among the three rows that
stay. The first block has six bytes of codes. The second has three,
and three bytes of offsets because its IDs are no longer consecutive.
The two blocks share one dictionary, so `d/retained-info` counts two
entries and not four.

```clojure
;; Six entities: the odd IDs in :engineering and the even IDs in :sales.
(def crew
  (d/db-with (d/empty-db {:dept {:type :keyword}})
             (for [id (range 1 7)]
               {:db/id id :dept (if (odd? id) :engineering :sales)})))

;; Three of the six rows are removed.
(def smaller
  (d/db-with crew [[:db/retract 2 :dept]
                   [:db/retract 3 :dept]
                   [:db/retract 6 :dept]]))

;; The rows that stay, in the order they had.
(vec (d/datoms smaller :dept))
;; => [[1 :engineering] [4 :sales] [5 :engineering]]

;; 6 bytes of codes in crew. In smaller, 3 of codes and 3 of offsets.
(d/retained-info [crew smaller] :dept)
;; => {:bytes 12 :buffers 3 :blocks 2 :dictionary-entries 2}
```

## Any other change packs the block again { #repacking }

When a change is none of those in [the table](#array-reuse), the
engine packs the block again.

1. It routes every change to a block by the parent's block boundaries.
   The boundaries of the new table can differ, for example after the
   first entity of a block is removed.
2. For each touched block, it collects the surviving rows and the
   additions in scratch space that belongs to the transaction, sorts
   them by entity ID and packs new arrays. The original arrays are not
   touched.
3. It writes a new block list that has the new blocks in place of the
   old one.

A block of numbers or of distinct strings that holds the values of one
entity is not packed when the transaction only gives that entity more
values. The engine [copies it](#many-values) with the new values in
front.

## A write to an entity with many values copies that entity's block { #many-values }

An entity can have thousands of values of one
[many-valued attribute](eav.md#many-values). A transaction that gives
it a few more, or takes one away, costs a search and a copy of the
entity's block, not a pass over its values.

A transaction must know which of the values it is given the entity
already has, because only the others are
[changes](transaction-report.md#transaction-report). Up to eight
values it reads into a set. For an entity with more than eight values
of an attribute that is not unique, it asks about each value it is
given.

* A [reverse index](indexes.md#reverse-index) says in one probe that
  the entity lacks a value. The probe is not a search, so a transaction
  can add any number of new values without reading those the entity
  has. A value that the probe finds the entity to hold is searched
  for, as it is without an index.
* Otherwise the rows of the entity are searched. Where the entity has
  a block to itself, of numbers or of distinct strings, a search is
  one scan of its values, and a transaction makes up to eight. A
  transaction makes one search where the block has
  [codes](block-values.md#v-encoding), since the search compares the
  values of the entity one by one, and where other entities share the
  block, since a scan runs on through their rows.

A transaction that would need one search more reads all the values
into a set, as it does for an entity with few. So does a transaction
that takes a second value away, or that both gives the entity values
and takes one away.

Storage then writes the block.

* **Values added.** An entity with more values than the
  [target](block-updates.md#block-size) has a block to itself. Its
  rows all have the same ID, so sorting would move none of them. The
  engine copies the old rows into new arrays behind the new values,
  the order that packing the block again would give, and nothing is
  done row by row.
* **One value taken away**, as the transaction's only change to the
  attribute. The engine finds the row by a search that starts at the
  entity's first row and copies the arrays without that row, also when
  other entities share the block.

For example, with a `:block-size` of 4, five mentors give entity 101
a block to itself. A sixth is copied in ahead of the five, and the
block is neither split nor packed again.

```clojure
;; Five mentors for entity 101, with a target of 4 rows a block.
(def dense-mentors
  (-> (d/empty-db {:mentors {:type :ref :many? true :block-size 4}})
      (d/db-with [{:db/id 101 :mentors [201 202 203 204 205]}])))

;; A sixth mentor for the same entity.
(def with-sixth
  (d/db-with dense-mentors [[:db/add 101 :mentors 206]]))

;; Still one block, now of six rows.
(select-keys (d/table-info with-sixth :mentors) [:rows :blocks])
;; => {:rows 6 :blocks 1}
;; The new value is in front.
(first (d/datoms with-sixth :mentors))
;; => [101 206]
```

Three limits apply.

* A block with codes is packed again when the entity gains a value.
  It is packed again too when the value taken away had the only row
  of its dictionary entry, or leaves the strings of the block distinct.
* For a unique attribute the transaction reads all the values of the
  entity, since a lookup ref and an upsert ask for them as a set.
* Any other write takes the [general way](#repacking): the block is
  packed again when an entity that shares it gains a value, and when
  values come and go in one transaction.
