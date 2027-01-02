# Block updates: what a transaction copies and what it shares

A transaction leaves every [block](blocks.md#blocks) as it was. It
writes a new block in place of each one that holds a changed fact, and
the new database shares all the others with its parent. An edit
therefore costs what it writes again, and an earlier database that is
kept costs what the two do not share. The schema option `:block-size`
sets the target number of rows in a block, and with it how much a
small edit copies.

The database `staff` holds the three employees used throughout these
pages. `revised` is `staff` after a transaction that retracts Bob's
salary and records that Maya mentors Bob and Nora, so its salary block
[stores an offset](blocks.md#e-encoding) for each of its two rows.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :mentors is a reference that can hold many values.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :mentors {:type :ref :many? true}})
      ;; The three employees.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; Bob's salary is retracted, and Maya mentors Bob and Nora.
(def revised
  (d/db-with staff [[:db/retract 102 :salary]
                    {:db/id 101 :mentors [102 103]}]))
```

## `d/retained-info` counts what several databases hold between them { #retained-info }

`(d/retained-info dbs attr)` takes a collection of database values and
describes the tables of one attribute in all of them. A block, a typed
array or a dictionary that several of the databases share is counted
once. It returns a map with four keys.

| Key | Value |
| --- | --- |
| `:blocks` | The number of distinct blocks. |
| `:buffers` | The number of distinct typed arrays in those blocks. |
| `:bytes` | The total size of those typed arrays. |
| `:dictionary-entries` | The number of slots in the distinct dictionaries and direct string arrays. |

`:bytes` covers typed arrays and nothing else, as the `:bytes` of
[`d/table-info`](blocks.md#measuring) does, so it understates the
memory in use and leaves out what that count leaves out.
`:dictionary-entries` counts slots and not text. The same string can
occupy a slot in several dictionaries, and the JavaScript engine
decides how much memory the text takes. A `:boolean` block counts two
entries, `false` and `true`, which
[its dictionary always holds](block-values.md#v-encoding).

For example, the department table has three typed bytes in `staff` and
three in `revised`. Adding the two counts one array twice, because the
transaction that made `revised` left the department table alone and
both databases have the same department block. `d/retained-info`
counts it once. The transaction wrote a new salary block, with two
bytes of offsets and eight of values, beside the 12 bytes that `staff`
keeps.

```clojure
;; Both databases have the same :dept block, so it is counted once.
(d/retained-info [staff revised] :dept)
;; => {:bytes 3 :buffers 1 :blocks 1 :dictionary-entries 2}

;; 12 bytes in staff. In revised, 2 bytes of offsets and 8 of values.
(d/retained-info [staff revised] :salary)
;; => {:bytes 22 :buffers 3 :blocks 2 :dictionary-entries 0}
```

The [memory-for-undo measurements](measurements.md#memory-for-undo)
use `d/retained-info` to count what a history of 129 database values
retains.

## A transaction writes new blocks and shares the rest { #updating }

A transaction never changes a block. For each block that holds a
changed fact, it writes new arrays and puts a new block into a new
block list, which is a copy of the old list with one pointer for each
block. Every other block of that table, and every table that the
transaction did not edit, is shared with the parent database. The
parent keeps all of its arrays and stays
[valid](values.md#database-values).

The copy of the block list is the one part of an edit that grows with
the table. An edit copies one pointer for each block of the table it
edits. An edit that changes the first ID of a block, or that adds,
splits or drops a block, copies the first entity ID of each block as
well. So does one that
[packs a block again](block-reuse.md#repacking), which builds its
arrays afresh from its rows. At 512 rows a block, that is about 400
pointers for a table of 200,000 rows and about 3,900 for a table of
two million. A tree of blocks would copy a short path at any size, and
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
;; A raise for Bob changes one salary.
(def raised (d/db-with staff [{:db/id 102 :salary 105000}]))

(vec (d/datoms raised :salary))
;; => [[101 120000] [102 105000] [103 105000]]

;; The parent database keeps its own block.
(vec (d/datoms staff :salary))
;; => [[101 120000] [102 95000] [103 105000]]

;; Two salary blocks, each with one array of 12 bytes.
(d/retained-info [staff raised] :salary)
;; => {:bytes 24 :buffers 2 :blocks 2 :dictionary-entries 0}

;; One name block, which both databases share.
(d/retained-info [staff raised] :name)
;; => {:bytes 0 :buffers 0 :blocks 1 :dictionary-entries 3}
```

A block that stores E offsets shares them in the same way. The salary
block of `revised` has two bytes of offsets and eight of values. A
raise for Nora writes eight new bytes of values, and the two blocks
share one offset array. Together they retain 18 bytes in three
arrays.

```clojure
;; A raise for Nora, in the block that stores offsets.
(def nora-raised (d/db-with revised [{:db/id 103 :salary 110000}]))

;; Two arrays of values, 8 bytes each, and one array of offsets, 2 bytes.
(d/retained-info [revised nora-raised] :salary)
;; => {:bytes 18 :buffers 3 :blocks 2 :dictionary-entries 0}
```

A raise is one of the
[changes that leave an array as it was](block-reuse.md#array-reuse).
For a change that is not among them, the engine packs the block again,
with [one exception](block-reuse.md#many-values): more values for an
entity that has a block to itself.

The tables receive the net [changes](transaction-report.md#transaction-report) of
a transaction. An edit that states a fact already present changes
nothing, and the new database shares the whole table.

```clojure
;; Bob's salary is already 95000, so the transaction changes nothing.
(def unchanged (d/db-with staff [{:db/id 102 :salary 95000}]))

;; One block, which both databases share.
(d/retained-info [staff unchanged] :salary)
;; => {:bytes 12 :buffers 1 :blocks 1 :dictionary-entries 0}
```

Given a database with no entities and a transaction made only of
additions, `d/db-with` takes a
[shorter path](saving.md#load-an-initial-batch). The loader packs each
table straight from the transaction. `d/with` does not take it.

Outside the EV tables, a transaction
[updates the reverse index](indexes.md#maintenance) of an edited
attribute, and the
[entity directory](ea.md#when-the-directory-changes) when an entity
gains or loses an attribute.

## `:block-size` sets the target rows in a block { #block-size }

`:block-size` is a schema option that sets the target number of rows
in each block of one attribute's table. It is a positive integer and
defaults to 512. Any other value throws when the database is created.

The block is what a small edit copies, so the size trades the cost of
an edit against the number of blocks. A smaller block means less
copying when a transaction touches it. It also means more blocks for
the same rows, so a scan visits more of them, and each block carries
its own dictionary. The
[comparison with DataScript](datascript-benchmarks.md#does-a-smaller-block-help)
times the same transactions with blocks of 512 rows and of 64. Both
kinds of work need measuring before the size is changed.

The size is a target, and the block writer departs from it in four
cases.

* When more rows remain than one block holds, the next block takes the
  target number of rows or half of the remaining rows, whichever is
  smaller. The last two blocks of a run are therefore about equal, and
  a block that overflows splits into two halves.
* A split never separates the rows of one entity. An entity with more
  values than the target gets a larger block of its own.
* A fact appended after the last ID of a full block starts a new
  block, and the full block is shared as it is,
  [under the conditions](block-reuse.md#array-reuse) for an appended
  fact. Otherwise the full block is packed again with the new fact and
  split.
* Blocks are never merged. A block that loses every row is dropped
  from the block list, and a block that loses some stays as a smaller
  block. This favours sharing over compaction.

For example, 2,000 salaries loaded in one transaction fill four blocks
at the default size, of 512, 512, 488 and 488 rows. With a target of
64 rows the same salaries fill 32 blocks.
[`d/table-info`](blocks.md#measuring) gives the number of blocks.

```clojure
;; The number of blocks that 2,000 salaries fill, for a schema entry of :salary.
(defn blocks-for [spec]
  (-> (d/empty-db {:salary spec})
      (d/db-with (for [id (range 1 2001)] {:db/id id :salary 50000}))
      (d/table-info :salary)
      :blocks))

(blocks-for {:type :int})                ;; => 4
(blocks-for {:type :int :block-size 64}) ;; => 32
```
