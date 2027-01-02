# Blocks: the immutable pieces of an EV table

An [EV table](storage.md#ev-table) is stored as a series of **blocks**.
A block is an immutable chunk of the table, 512 rows by default, that
holds the E and V entries for one range of entity IDs. Each block
picks its own encoding for each column. A run of consecutive IDs needs
no array at all, and a keyword or a repeated string becomes a
[small code](block-values.md#v-encoding).

Blocks are also the unit of change. A transaction never alters a
block. It [writes new arrays](block-updates.md#updating) for the
blocks whose facts changed and shares every other block with the
parent database.

The database below holds the three employees used throughout these
pages. Its schema also declares `:office` and `:mentors`, which have
no facts yet.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :office and :mentors are declared and have no facts yet.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :office  {:type :string}
                   :mentors {:type :ref :many? true}})
      ;; The three employees.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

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
another [block size](block-updates.md#block-size).

A block is never modified after it is written, and neither is a block
list. A typed array can be written to, so the table holds one opaque
token for its block list, and the list, the blocks and their arrays
are reachable only through a `WeakMap` that is private to the
library. They are reclaimed once no database holds the token. Two
block lists are equal when they hold the same
blocks in the same order. No public function returns an array that a
caller could write to. `d/datoms` and
[`d/string-block`](block-values.md#string-columns) return
ClojureScript values, never the arrays themselves.

Blocks are part of the database value. No file, connection or worker
stands behind them. A database value that is still referenced keeps
its blocks. When no database value and no read in progress refers to a
block, its arrays become eligible for garbage collection. A
[snapshot](transaction-reference.md#snapshot-keys) holds facts and not blocks, so
`d/restore` builds the blocks of every table again.

`(d/table-info db attr)` [describes the table](#measuring) of one
attribute as a map, and the `:blocks` entry of the map is the number
of blocks. Each populated table of `staff` has three rows, which fit
in one block. A table with no facts has no blocks.

```clojure
;; A table of three rows, and then a table with no facts.
(:blocks (d/table-info staff :salary))  ;; => 1
(:blocks (d/table-info staff :mentors)) ;; => 0
```

## A block stores entity IDs as offsets, or not at all { #e-encoding }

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

The `:bytes` entry of `d/table-info` is the size of a table's typed
arrays, so it shows whether a block stores offsets. For example, the
three salaries of `staff` have consecutive IDs and take 12 bytes, four
for each value. The transaction below retracts Bob's salary and
records that Maya mentors Bob and Nora. The new salary block stores
two values and the offsets `0` and `2`, one byte each. The `:mentors`
block holds the ID `101` twice, so it stores the offsets `0` and `0`.
Recording Bob's salary again restores the run.

```clojure
(def revised
  ;; A gap in the IDs of :salary, and a repeated ID in :mentors.
  (d/db-with staff [[:db/retract 102 :salary]
                    {:db/id 101 :mentors [102 103]}]))

;; Three values of four bytes. Then two values, and two offsets of one byte.
(:bytes (d/table-info staff :salary))   ;; => 12
(:bytes (d/table-info revised :salary)) ;; => 10

;; Bob's salary is recorded again, and no offsets are stored.
(def restored (d/db-with revised [{:db/id 102 :salary 95000}]))

(:bytes (d/table-info restored :salary)) ;; => 12
```

In a larger block the offsets outweigh the value that was removed, and
a retraction makes the table larger. A full block of 512 consecutive
salaries takes 2,048 bytes. Retracting one salary from the middle
leaves 511 values and adds 511 offsets of two bytes each.

```clojure
;; One full block: 512 consecutive IDs, each with a salary.
(def full
  (d/db-with (d/empty-db {:salary {:type :int}})
             (for [id (range 1 513)] {:db/id id :salary 50000})))

;; 512 values of four bytes, and no E array.
(:bytes (d/table-info full :salary)) ;; => 2048

;; Without the salary of entity 256: 511 values, and 511 offsets of two bytes.
(:bytes (d/table-info (d/db-with full [[:db/retract 256 :salary]]) :salary))
;; => 3066
```

## `d/table-info` reports the rows, blocks and typed bytes of one table { #measuring }

`(d/table-info db attr)` describes the table of one attribute in one
database. Its byte count covers typed arrays and nothing else, so it
understates the memory in use. It returns a map with six keys.

| Key | Value |
| --- | --- |
| `:type` | The attribute's type. |
| `:rows` | The number of rows, one for each fact. |
| `:blocks` | The number of blocks. |
| `:block-size` | The target number of rows in a block. |
| `:bytes` | The total size of the E and V typed arrays. |
| `:indexed?` | `true` when the attribute has a [reverse index](indexes.md#reverse-index). |

`:bytes` leaves out the lists of distinct values, the arrays in which
a block [holds strings directly](block-values.md#string-columns) and
the text of every string. It also leaves out the block list, the
objects that hold each block, the reverse index and the rest of the
database. A heap profiler measures the whole application.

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
;; All six keys, for one table.
(d/table-info staff :salary)
;; => {:type :int :rows 3 :blocks 1 :block-size 512 :bytes 12 :indexed? false}

;; The typed bytes of all five tables of a database, added up.
(defn typed-bytes [db]
  (reduce + (map #(:bytes (d/table-info db %))
                 [:name :dept :salary :office :mentors])))

(typed-bytes staff)   ;; => 15
(typed-bytes revised) ;; => 23
```

The three distinct names contribute no typed bytes. The string
references, the text, the lists of distinct values, the map of tables,
the [entity directory](ea.md#entity-directory), the reverse indexes
and the object overhead all take further memory, and they can dominate
a database this small.

The two totals describe one database each. Adding them counts twice
every array that both databases hold.
[`d/retained-info`](block-updates.md#retained-info) describes the
tables of one attribute in several databases and counts whatever they
share once.
