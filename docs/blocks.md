# Blocks: how an EV table is encoded, measured and updated

An [EV table](storage.md#ev-table) is stored as a series of **blocks**.
A block is an immutable chunk of the table, 512 rows by default, that
holds the E and V entries for one range of entity IDs. Each block
picks its own encoding for each column. A run of consecutive IDs needs
no array at all, and a keyword or a repeated string becomes a small
code.

Blocks are also the unit of change. A transaction never alters a
block. It writes new arrays for the blocks whose facts changed and
shares every other block with the parent database.

## A table is an ordered list of immutable blocks { #blocks }

A block holds the rows of one EV table for a range of entity IDs. It
has up to four parts.

* The first entity ID in the block.
* The E column, which some blocks omit.
* The V column, in a form chosen by the attribute's type.
* A list of the block's distinct values, for the types that use one.

A **typed array** is a JavaScript array of fixed-width numbers, such
as an `Int32Array` or a `Uint8Array`. The numeric parts of a block are
typed arrays. Within a block, the E and V columns stay
[paired by position](storage.md#paired-columns).

The table keeps its blocks in a **block list**: the blocks in order of
entity ID, with the first entity ID of each block in an array beside
them. The blocks' ranges do not overlap, and all the rows of one
entity are in the same block.
[Lookup by entity ID](storage.md#lookup-by-entity-id) starts in the
block list. The target is 512 rows a block unless the schema sets
another [block size](#block-size).

A block is never modified after it is written, and neither is a block
list. The table holds one opaque token for its block list, and the
list, the blocks and their arrays are reachable only through a table
that is private to the library. Two block lists are equal when they
hold the same blocks in the same order. No public function returns an
array that a caller could write to. `d/datoms` and `d/string-block`
return ClojureScript values, never the arrays themselves.

Blocks are part of the database value. No file, connection or worker
stands behind them. A database value that is still referenced keeps
its blocks. When no database value and no read in progress refers to a
block, its arrays become eligible for garbage collection. A
[snapshot](transaction-reference.md#snapshot-keys) holds facts and not blocks, so
`d/restore` packs every table again.

The database below holds the three employees used throughout these
pages. Its schema also declares `:office` and `:mentors` for later
examples. Each populated table has three rows, which fit in one block.
A table with no facts has no blocks.

```clojure
(require '[evacol.core :as d])

(def staff
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :office  {:type :string}
                   :mentors {:type :ref :many? true}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(:blocks (d/table-info staff :salary))  ;; => 1
(:blocks (d/table-info staff :mentors)) ;; => 0
```

## How the block stores E { #e-encoding }

A block records its first entity ID and stores every ID as an
**offset** from it. The offsets go in the narrowest unsigned typed
array that holds the largest of them. When the IDs are consecutive
with no repeats, the offset of a row equals its position, and the
block stores no E array at all.

| IDs in this block | Storage per E | How to read the offset |
| --- | ---: | --- |
| Consecutive, no repeats | 0 bytes | Use the position within the block. |
| Otherwise, largest offset up to 255 | 1 byte | Read a `Uint8Array`. |
| Largest offset from 256 to 65,535 | 2 bytes | Read a `Uint16Array`. |
| Larger offset | 4 bytes | Read a `Uint32Array`. |

An ID is the block's first ID plus the row's offset. The largest
offset is the last ID minus the first, so the width depends on how far
the IDs in one block spread and not on how large they are. A block
that starts at 3,000,000,000 and whose last ID is 900 places further
on needs two bytes per offset.

Two things end a consecutive run. An entity with no value for the
attribute [leaves a gap](storage.md#missing-and-repeated-values), and
an entity with several values repeats its ID. The first and last ID
cannot tell a full run from a run with one repeat and one gap, such as
`101 101 103`, so the block writer checks every ID before it omits the
array. A retraction can therefore force the new block to store
offsets, and adding the fact back lets the next block omit them again.
Entity IDs never change to close a gap.

For example, the three salaries of `staff` have consecutive IDs and
take 12 bytes, four for each value. The transaction below retracts
Bob's salary and records that Maya mentors Bob and Nora. The new
salary block stores two values and the offsets `0` and `2`, one byte
each. The `:mentors` block holds the ID `101` twice, so it stores the
offsets `0` and `0`. Recording Bob's salary again restores the run.

```clojure
(def revised
  (d/db-with staff [[:db/retract 102 :salary]
                    {:db/id 101 :mentors [102 103]}]))

(:bytes (d/table-info staff :salary))   ;; => 12
(:bytes (d/table-info revised :salary)) ;; => 10

(def restored (d/db-with revised [{:db/id 102 :salary 95000}]))

(:bytes (d/table-info restored :salary)) ;; => 12
```

In a larger block the offsets outweigh the value that was removed, and
a retraction makes the table larger. A full block of 512 consecutive
salaries takes 2,048 bytes. Retracting one salary from the middle
leaves 511 values and adds 511 offsets of two bytes each.

```clojure
(def full
  (d/db-with (d/empty-db {:salary {:type :int}})
             (for [id (range 1 513)] {:db/id id :salary 50000})))

(:bytes (d/table-info full :salary)) ;; => 2048

(:bytes (d/table-info (d/db-with full [[:db/retract 256 :salary]]) :salary))
;; => 3066
```

## How the block stores V { #v-encoding }

The attribute's `:type` in the [schema](values.md#schema) decides how
a block stores V. A number or a boolean goes into a typed array whose
width the type fixes. A keyword, an `:any` value or a repeated string
goes into the block's dictionary once, and the V column holds a code
for each row.

A **dictionary** is one block's list of its distinct values. A
**code** is the position of a value in that list, held as an unsigned
integer in the narrowest typed array that fits.

| Attribute type | V representation | Typed bytes per V |
| --- | --- | ---: |
| `:int` | Signed `Int32Array` | 4 |
| `:ref` | Positive ID in a `Uint32Array` | 4 |
| `:long` | Safe integer in a `Float64Array` | 8 |
| `:double` | Finite number in a `Float64Array` | 8 |
| `:boolean` | Zero or one in a `Uint8Array` | 1 |
| `:string`, all distinct in this block | One JavaScript string reference per row | 0 |
| `:keyword`, `:any`, `:string` with repeats | Unsigned index into a block-local dictionary | 1, 2 or 4 |

The safe integer range is −9,007,199,254,740,991 to
9,007,199,254,740,991. A dictionary of up to 256 distinct values uses
one byte per code. Up to 65,536 values fit in two bytes, and a larger
dictionary uses four.

A code has meaning only inside its own block. The same value can have
a different code in the next block, and its code can change when a
transaction writes the block again. Values from two blocks are
compared as values, after their codes are resolved. Queries, `d/pull`
and `d/datoms` return values and never codes.

For example, the three populated tables of `staff` hold one block
each.

| Table | V column of its block | Typed bytes |
| --- | --- | ---: |
| `:name` | The strings `"Maya"`, `"Bob"` and `"Nora"`, held directly | 0 |
| `:dept` | The codes `0 0 1` in a `Uint8Array`, with the dictionary `:engineering`, `:sales` | 3 |
| `:salary` | `120000 95000 105000` in an `Int32Array` | 12 |

[`d/datoms`](storage.md#datoms) resolves the department codes.

```clojure
(mapv #(:bytes (d/table-info staff %)) [:name :dept :salary])
;; => [0 3 12]

(vec (d/datoms staff :dept))
;; => [[101 :engineering] [102 :engineering] [103 :sales]]
```

## The two kinds of string column { #string-columns }

A block of a `:string` attribute is stored in one of two ways, chosen
when the block is written.

* **Direct block.** When every string in the block is distinct, the
  block keeps the strings themselves, one for each row, and no codes.
  A dictionary would list every string once and the codes would count
  `0 1 2` and onwards, so the position of a row already serves as its
  code.
* **Dictionary block.** When any string occurs twice, the block keeps
  a dictionary of the distinct strings and a typed array of codes, as
  a keyword column does.

The choice belongs to the block. One table can hold blocks of both
kinds, and a block changes kind when a transaction writes it again and
the condition has changed.

`(d/string-block db attr e)` returns a copy of the block that holds
entity `e`, as a map with three keys. It is a diagnostic, and nothing
in an application depends on it.

| Key | Value |
| --- | --- |
| `:entities` | The entity ID of every row, rebuilt from the first ID and the offsets. |
| `:strings` | The strings of a direct block in row order, or the dictionary. |
| `:codes` | The code of every row, or `nil` for a direct block. |

It returns `nil` when the entity has no value for the attribute. It
throws when the attribute is not of type `:string` or `e` is not a
valid entity ID.

For example, the three names are distinct, so the name block is
direct. Two of the three offices are the same, so the office block has
a dictionary.

```clojure
(d/string-block staff :name 102)
;; => {:entities [101 102 103] :strings ["Maya" "Bob" "Nora"] :codes nil}

(def with-offices
  (d/db-with staff [{:db/id 101 :office "Sydney"}
                    {:db/id 102 :office "Sydney"}
                    {:db/id 103 :office "Perth"}]))

(d/string-block with-offices :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Perth"] :codes [0 0 1]}

(d/string-block staff :office 102) ;; => nil
```

Moving Bob to an office that nobody else uses leaves three distinct
strings. The block that the transaction writes is direct.

```clojure
(def darwin (d/db-with with-offices [{:db/id 102 :office "Darwin"}]))

(d/string-block darwin :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Darwin" "Perth"] :codes nil}
```

The figure shows three of these blocks. All have consecutive IDs from
`101`, so none stores an E array. The salaries fill an `Int32Array`,
the names are held directly, and the offices are three one-byte codes
beside a dictionary of two strings.

![A consecutive block starts at ID 101. The office dictionary maps code 0 to Sydney and 1 to Perth. The array of codes is 0, 0, 1, so employees 101 and 102 share Sydney.](inside-a-block.svg)

The dictionary serves searches as well as space. A search tests each
distinct string once and then compares codes, as the second half of
the figure shows.
[Scans](execution-scans.md#dictionary-scans) describes those
scans. The [playground](playground.md#string-columns) shows both kinds
of block for six people, using `d/string-block`.

## `d/table-info` and `d/retained-info` report what a table occupies { #measuring }

Two functions report the size of an attribute's table. `d/table-info`
describes one table in one database. `d/retained-info` describes the
tables of one attribute in several databases and counts whatever they
share once. Their byte counts cover typed arrays and nothing else, so
they understate the memory in use.

`(d/table-info db attr)` returns a map with six keys.

| Key | Value |
| --- | --- |
| `:type` | The attribute's type. |
| `:rows` | The number of rows, one for each fact. |
| `:blocks` | The number of blocks. |
| `:block-size` | The target number of rows in a block. |
| `:bytes` | The total size of the E and V typed arrays. |
| `:indexed?` | `true` when the attribute has a [reverse index](indexes.md#reverse-index). |

`(d/retained-info dbs attr)` takes a collection of database values and
returns a map with four keys. A block, a typed array or a dictionary
that several of the databases share is counted once.

| Key | Value |
| --- | --- |
| `:blocks` | The number of distinct blocks. |
| `:buffers` | The number of distinct typed arrays in those blocks. |
| `:bytes` | The total size of those typed arrays. |
| `:dictionary-entries` | The number of slots in the distinct dictionaries and direct string arrays. |

`:bytes` leaves out the dictionaries, the direct string arrays and the
text of every string. It also leaves out the block list, the objects
that hold each block, the reverse index and the rest of the database.
`:dictionary-entries` counts slots and not text. The same string can
occupy a slot in several dictionaries, and the JavaScript engine
decides how much memory the text takes. A `:boolean` block counts two
entries, for `false` and `true`. A heap profiler measures the whole
application.

For example, the typed arrays of `staff` total 15 bytes and those of
`revised` total 23. `staff` holds nine facts and `revised` holds ten.

| Typed arrays | `staff` | `revised` |
| --- | ---: | ---: |
| Entity offsets, one byte each where needed | 0 bytes | 4 bytes |
| Department codes, one byte each | 3 bytes | 3 bytes |
| Salaries, four bytes each | 12 bytes | 8 bytes |
| Mentor references, four bytes each | 0 bytes | 8 bytes |
| **Total** | **15 bytes** | **23 bytes** |

```clojure
(d/table-info staff :salary)
;; => {:type :int :rows 3 :blocks 1 :block-size 512 :bytes 12 :indexed? false}

(defn typed-bytes [db]
  (reduce + (map #(:bytes (d/table-info db %))
                 [:name :dept :salary :office :mentors])))

(typed-bytes staff)   ;; => 15
(typed-bytes revised) ;; => 23
```

The three distinct names contribute no typed bytes. The string
references, the text, the dictionaries, the map of tables, the entity
directory, the reverse indexes and the object overhead all take
further memory, and they can dominate a database this small.

Adding the two totals counts the arrays that both databases hold
twice. `d/retained-info` counts them once. The transaction that made
`revised` left the department table alone, so both databases have the
same department block. It wrote a new salary block, with two bytes of
offsets and eight of values, beside the 12 bytes that `staff` keeps.

```clojure
(d/retained-info [staff revised] :dept)
;; => {:bytes 3 :buffers 1 :blocks 1 :dictionary-entries 2}

(d/retained-info [staff revised] :salary)
;; => {:bytes 22 :buffers 3 :blocks 2 :dictionary-entries 0}
```

The [memory-for-undo measurements](measurements.md#memory-for-undo)
use `d/retained-info` to count what a history of 129 database values
retains.

## What a transaction copies and what it shares { #updating }

A transaction never changes a block. For each block that holds a
changed fact, it writes new arrays and puts a new block into a new
block list, which is a copy of the old list with one pointer for each
block. Every other block of that table, and every table that the
transaction did not edit, is shared with the parent database. The
parent keeps all of its arrays and stays
[valid](values.md#database-values).

The copy of the block list is the one part of an edit that grows with
the table. An edit copies one pointer for each block of the table it
edits, and an edit that packs a block again copies the first entity ID
of each block as well. At 512 rows a block, that is about 400 pointers
for a table of 200,000 rows and about 3,900 for a table of two
million. A tree of blocks would copy a short path at any size, and
would pay for it with a search down the tree at every lookup. Up to a
few hundred thousand rows the flat list saves more in the search than
it pays in the copy. At about a million rows the two are level, and
beyond that an edit of the table costs more than it would with a
tree. [Each database that is kept](measurements.md#memory-for-undo)
holds the list that its edit made.

An edit to one fact copies at most one block of one table. It often
copies less, because the new block can share a column or a dictionary
with the block it replaces. A transaction with several changes to one
block writes that block once, with all of them, and never once for
each fact.

For example, a raise for Bob changes one salary. The IDs are the same
as before, so the new block needs new values and nothing else. Of the
typed arrays, the transaction writes one array of three salaries, 12
bytes. Both databases have the same name block.

```clojure
(def raised (d/db-with staff [{:db/id 102 :salary 105000}]))

(vec (d/datoms raised :salary))
;; => [[101 120000] [102 105000] [103 105000]]

(vec (d/datoms staff :salary))
;; => [[101 120000] [102 95000] [103 105000]]

(d/retained-info [staff raised] :salary)
;; => {:bytes 24 :buffers 2 :blocks 2 :dictionary-entries 0}

(d/retained-info [staff raised] :name)
;; => {:bytes 0 :buffers 0 :blocks 1 :dictionary-entries 3}
```

A block that stores E offsets shares them in the same way. The salary
block of `revised` has two bytes of offsets and eight of values. A
raise for Nora writes eight new bytes of values, and the two blocks
share one offset array. Together they retain 18 bytes in three
arrays.

```clojure
(def nora-raised (d/db-with revised [{:db/id 103 :salary 110000}]))

(d/retained-info [revised nora-raised] :salary)
;; => {:bytes 18 :buffers 3 :blocks 2 :dictionary-entries 0}
```

The tables receive the net [changes](transaction-report.md#transaction-report) of
a transaction. An edit that states a fact already present changes
nothing, and the new database shares the whole table.

```clojure
(def unchanged (d/db-with staff [{:db/id 102 :salary 95000}]))

(d/retained-info [staff unchanged] :salary)
;; => {:bytes 12 :buffers 1 :blocks 1 :dictionary-entries 0}
```

Given a database with no entities and a transaction made only of
additions, `d/db-with` takes a
[shorter path](saving.md#load-an-initial-batch). The loader packs each
table straight from the transaction. `d/with` does not take it.

Outside the EV tables, a transaction
[updates the reverse index](indexes.md#maintenance) of an edited
attribute, and the [entity directory](ea.md#entity-directory) when an
entity gains or loses an attribute.

<details markdown="1">
<summary>When can a transaction reuse an array?</summary>

A new block shares an array with the block it replaces when the change
leaves the contents of that array exactly right. The engine recognises
the cases below. In each but the last, the entity concerned has a
single row in the block.

| Change within one block | Arrays written | Arrays shared |
| --- | --- | --- |
| A number or a reference replaced by another | V | E |
| One of several rows with the same value changed to another value already in the dictionary | Codes | E and the dictionary |
| The only row with a value changed to a value new to the block | Dictionary | E and the codes |
| A direct string changed to a string new to the block | Direct strings | E |
| One fact appended after the last ID of a block that is not full | V, and E when offsets are needed | The dictionary |
| One fact appended after the last ID of a full block | A new block of one row | The full block |
| Rows removed, and none added | V, and E when offsets are needed | The dictionary |

The two rows for an appended fact apply when that fact is the
transaction's only change to the table, and the appended value must
already be in the dictionary. A dictionary is shared only while every
entry is in use and no new entry is needed. Strings stay in a direct
array only while they remain distinct, and behind a dictionary only
while one of them repeats.

The last row covers any number of removals from one block, of one
entity or of many, whatever the transaction does to the table's other
blocks. The rows that stay are copied to new arrays in one pass, in
the order they had. A row that stays keeps its code, so the dictionary
is shared when each of its entries still occurs among those rows. When
an entry would go unused, or the strings that stay would all be
distinct, the block is packed again and gets a dictionary of its own.
A block that loses every row is dropped.

For example, the transaction below removes three of six departments.
Both entries of the dictionary still occur among the three rows that
stay. The first block has six bytes of codes. The second has three,
and three bytes of offsets because its IDs are no longer consecutive.
The two blocks share one dictionary, so `d/retained-info` counts two
entries and not four.

```clojure
(def crew
  (d/db-with (d/empty-db {:dept {:type :keyword}})
             (for [id (range 1 7)]
               {:db/id id :dept (if (odd? id) :engineering :sales)})))

(def smaller
  (d/db-with crew [[:db/retract 2 :dept]
                   [:db/retract 3 :dept]
                   [:db/retract 6 :dept]]))

(vec (d/datoms smaller :dept))
;; => [[1 :engineering] [4 :sales] [5 :engineering]]

(d/retained-info [crew smaller] :dept)
;; => {:bytes 12 :buffers 3 :blocks 2 :dictionary-entries 2}
```

The same sharing applies to several replacements in one block. Each
addition must replace the single row of a different entity, every old
code must remain in use and no new code may be needed. The engine
copies the changed array once for the whole batch. An equal number of
additions and retractions is not enough. Removing one row from each of
two entities and adding two rows to the first changes E.

For example, moving Bob from Sydney to Perth changes one of two
`"Sydney"` rows to a string already in the dictionary. The new block
has new codes. Both blocks share one dictionary of two entries.

```clojure
(def moved (d/db-with with-offices [{:db/id 102 :office "Perth"}]))

(d/string-block moved :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Perth"] :codes [0 1 1]}

(d/retained-info [with-offices moved] :office)
;; => {:bytes 6 :buffers 2 :blocks 2 :dictionary-entries 2}
```

When no case applies, the engine packs the block again.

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

</details>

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
  can add any number of new values without reading those the entity has.
* Otherwise the rows of the entity are searched. Where the entity has
  a block to itself, of numbers or of distinct strings, a search is
  one scan of its values, and a transaction makes up to eight. A
  transaction makes one search where the block has
  [codes](#v-encoding), since the search compares the values of the
  entity one by one, and where other entities share the block, since a
  scan runs on through their rows.

A transaction that would need one search more reads all the values
into a set, as it does for an entity with few. So does a transaction
that takes a second value away, or that both gives the entity values
and takes one away.

Storage then writes the block.

* **Values added.** An entity with more values than the
  [target](#block-size) has a block to itself. Its rows all have the
  same ID, so sorting would move none of them. The engine copies the
  old rows into new arrays behind the new values, and nothing is done
  row by row.
* **One value taken away**, as the transaction's only change to the
  attribute. The engine finds the row by a search that starts at the
  entity's first row and copies the arrays without that row, also when
  other entities share the block.

Three limits apply.

* A block with codes is packed again when the entity gains a value.
  It is packed again too when the value taken away had the only row
  of its dictionary entry, or leaves the strings of the block distinct.
* For a unique attribute the transaction reads all the values of the
  entity, since a lookup ref and an upsert ask for them as a set.
* Any other write takes the [general way](#updating): the block is
  packed again when an entity that shares it gains a value, and when
  values come and go in one transaction.

## `:block-size` sets the target rows in a block { #block-size }

`:block-size` is a schema option that sets the target number of rows
in each block of one attribute's table. It is a positive integer and
defaults to 512. Any other value throws when the database is created.

The block is what a small edit copies, so the size trades the cost of
an edit against the number of blocks. A smaller block means less
copying when a transaction touches it. It also means more blocks for
the same rows, so a scan visits more of them, and each block carries
its own dictionary. The
[comparison with DataScript](datascript-benchmarks.md) times the same
transactions with blocks of 512 rows and of 64. Both kinds of work
need measuring before the size is changed.

The size is a target, and the block writer departs from it in four
cases.

* When more rows remain than one block holds, the next block takes the
  target number of rows or half of the remaining rows, whichever is
  smaller. The last two blocks of a run are therefore about equal, and
  a block that overflows splits into two halves.
* A split never separates the rows of one entity. An entity with more
  values than the target gets a larger block of its own.
* A fact appended after the last ID of a full block starts a new
  block, and the full block is shared as it is, when that fact is the
  transaction's only change to the table. Otherwise the full block is
  repacked with the new fact and split.
* Blocks are never merged. A block that loses every row is dropped
  from the block list, and a block that loses some stays as a smaller
  block. This favours sharing over compaction.

For example, 2,000 salaries loaded in one transaction fill four blocks
at the default size, of 512, 512, 488 and 488 rows. With a target of
64 rows the same salaries fill 32 blocks.

```clojure
(defn blocks-for [spec]
  (-> (d/empty-db {:salary spec})
      (d/db-with (for [id (range 1 2001)] {:db/id id :salary 50000}))
      (d/table-info :salary)
      :blocks))

(blocks-for {:type :int})                ;; => 4
(blocks-for {:type :int :block-size 64}) ;; => 32
```
