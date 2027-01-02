# EV per A: one pair of columns for each attribute

<span id="columnar-eav-one-ev-table-per-attribute"></span>
<span id="eav"></span>
<span id="one-ev-table-per-attribute"></span>
<span id="why-keep-facts-in-several-orders"></span>
<span id="what-does-the-t-in-eavt-mean"></span>
<span id="which-names-reach-the-screen"></span>
<span id="how-does-a-pull-put-bobs-row-back-together"></span>
<span id="how-the-directory-stores-fields"></span>
<span id="searching-by-prefix"></span>

EvaCol keeps each [fact](eav.md#eav) in one table, chosen by the
fact's attribute. **EV per A** is the name of this layout. Every
attribute (A) has one table of two columns, entity IDs (E) and values
(V). The same position in both columns describes one fact, and the
rows are in order of entity ID.

Grouping the facts by attribute puts values of one type side by side.
A test on salaries then reads the salary values and nothing else.

## An attribute selects an EV table { #ev-table }

An **EV table** holds every fact of one attribute as a pair, an entity
ID and a value. The attribute is not stored in the pair. It is the key
that selects the table, so it is recorded once for the whole table and
not once in every fact.

A database value holds a map from attribute to EV table. The
[schema](values.md#schema) declares the attributes, so it fixes which
tables exist and the type of value each one holds. An attribute with
no facts has an empty table. A [derived attribute](derive.md#derive)
has a table of the same kind, which the library fills.

A pair has no third part. In particular, the tables carry no
[transaction ID](about-indexes.md#what-does-the-t-in-eavt-mean).

For example, the three employees used throughout these pages each have
a name, a department and a salary. Their nine facts fill three EV
tables of three rows each.

![Three attribute keys select three two-column tables. In the salary table, reading down E gives 101, 102, 103 and reading down V gives 120000, 95000, 105000.](attribute-map.svg)

The fact `[102 :salary 95000]` is the pair `[102 95000]` in the table
that `:salary` selects. Bob's name and department are in the other two
tables, under the same ID.

The layout is a form of vertical partitioning, and
[How novel is “EV per A”?](novel.md) traces the earlier work that
describes it.

## The E and V columns are paired by position { #paired-columns }

An EV table is two columns of equal length. The **E column** holds
entity IDs and the **V column** holds values. Position `i` of the E
column and position `i` of the V column together make one fact. A row
is not stored as an object. It exists only as a position that the two
columns share.

The rows are in ascending order of entity ID, the order of an
[AEV index](about-indexes.md#why-keep-facts-in-several-orders). An
entity with several values for the attribute has several adjacent
rows, and the order of those rows is unspecified.

For example, this is the salary table of the three employees, with
each column written across the page.

```text
:salary
Position        0        1        2
E             101      102      103
V          120000    95000   105000
```

Position 1 holds `102` in E and `95000` in V. Together with the
table's key, that is the fact `[102 :salary 95000]`.

The two columns are not stored as two long arrays. A table is cut into
[blocks](blocks.md#blocks), 512 rows each by default, and each block
encodes its part of the two columns compactly. The pairing by position
holds within every block.

## A column holds one type, and a scan reads only V { #one-type-per-column }

In a single list of every fact, the value position holds strings,
keywords and numbers mixed together. In an EV table, every value has
the one type that the schema declares for the attribute. Two things
follow.

* **A column is stored in a form that suits its type.** Salaries
  declared as `:int` fill a typed array of 32-bit integers, four bytes
  each. Departments declared as `:keyword` are stored as small codes,
  one byte each for the three employees.
  [Values in a block](block-values.md#v-encoding) lists the encoding
  for every type.
* **A test on one attribute reads one column.** A scan applies the
  test to each value in the V column. It consults the E column only
  for the positions that pass, to report which entities matched. No
  other table is read.

For example, a test for salaries of at least 100,000 reads three
integers.

```text
Position                    0        1        2
V                      120000    95000   105000
V >= 100000               yes       no      yes
E at passing positions    101               103
```

The names and departments of the three employees are never read.
[Scans](execution-scans.md#vectorised-scans) describes scans in
full.

The layout provides no order by value. Finding the entities that have
a given value means scanning the whole V column, unless the attribute
has a [reverse index](indexes.md#reverse-index).

## `d/datoms` returns one table in entity order { #datoms }

`(d/datoms db attr)` returns the rows of one EV table as
`[entity value]` pairs, in ascending order of entity ID. It is the
most direct view of the layout. The attribute is the argument, so it
does not appear in the pairs. Each pair holds the value itself,
however the table encodes it. An attribute that the schema does not
declare throws `Unknown attribute`.

The result can be reduced or turned into a sequence. The examples wrap
it in `vec`. The name comes from DataScript, where `datoms`
[does a different job](datascript.md#shared-names).

The database below holds the three employees. Its schema also declares
`:mentors`, a [reference](eav.md#references) that can hold
[many values](eav.md#many-values) and has no facts yet.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :mentors is a reference that can hold many values.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :mentors {:type :ref :many? true}})
      ;; The three employees. :mentors has no facts yet.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The rows of the :salary table, as [entity value] pairs.
(vec (d/datoms staff :salary))
;; => [[101 120000] [102 95000] [103 105000]]

(vec (d/datoms staff :dept))
;; => [[101 :engineering] [102 :engineering] [103 :sales]]

;; An attribute with no facts has an empty table.
(vec (d/datoms staff :mentors)) ;; => []
```

Each call reads one table. A salary pair is one position of the
diagram above, the entry in E with the entry in V beneath it. The
department table stores codes, and the pairs show the keywords. The
`:mentors` table has no rows.

## A lookup by entity ID finds one block, then one position { #lookup-by-entity-id }

An EV table is ordered by entity ID, so the value of a known entity is
found without a scan. The lookup selects the table by attribute, finds
the block that covers the ID, finds the entity's position in that
block's E column and reads the V column at the same position. This is
the direction the layout favours.

When the IDs in a table are consecutive, the position is a
subtraction. The salary table above starts at ID `101`, so Bob's
position is `102 − 101 = 1`, and position 1 of V holds `95000`.

[`d/pull`](pull.md#pull) reads each value this way. A pattern whose
entity is already known, as a constant or through a variable that an
earlier clause bound, can be answered the same way.
[Access paths and joins](execution-paths.md#access-paths) lists the other ways a
pattern reaches its facts.

The two queries below supply the entity and the attribute. An ID with
no row in the table matches nothing.

```clojure
;; The entity and the attribute are known, and the value is asked for.
(d/q '[:find ?pay :where [102 :salary ?pay]] staff) ;; => #{[95000]}
;; No row of the :salary table has the ID 104.
(d/q '[:find ?pay :where [104 :salary ?pay]] staff) ;; => #{}
```

<details markdown="1">
<summary>How does the lookup work across blocks and gaps?</summary>

A table keeps its blocks in a list, in order of the first entity ID
of each block, with those first IDs in an array beside it. The lookup
halves that array until it has the last block whose first ID is less
than or equal to the requested ID. Subtracting the block's first ID
from the requested ID gives an offset.

* In a block of consecutive IDs, the offset is the position, provided
  it falls within the block.
* Any other block
  [stores the offset of every row](blocks.md#e-encoding), in ascending
  order. A binary search finds the first row with the requested
  offset. Further values of the same entity follow it directly.

A requested ID that lies below the first block, beyond the end of a
consecutive block or between two stored offsets has no row, and the
lookup returns nothing.

For `b` blocks, `n` rows in the selected block and `r` values
returned, the cost is `O(log b + 1)` for consecutive IDs and
`O(log b + log n + r)` for stored offsets, not counting the hashing of
the values returned.

</details>

## Positions line up within one table, and IDs match across tables { #missing-and-repeated-values }

A position has meaning only inside one EV table. The same entity can
sit at different positions in two tables, so two tables are related by
entity ID and never by position. Two properties of the layout cause
this.

* **A missing value has no row.** A table has a row only for a fact
  that exists. An entity with no value for an attribute does not
  appear in that attribute's table, and nothing marks the gap. The
  rows of later entities close up, so each sits one position earlier
  than it does in a table where the entity has a value.
* **A many-valued attribute repeats the ID.** Each value is a row of
  its own. An entity with two values appears twice in the E column, in
  adjacent rows.

A table never holds the same pair twice. A stored zero or `false` is a
value and has a row.
[Transactions](transactions.md#missing-values) explains what absence
means to a query.

For example, the transaction below retracts Bob's salary and records
that Maya mentors both Bob and Nora.

```clojure
(def revised
  ;; Bob's salary goes, and Maya gets two values for :mentors.
  (d/db-with staff [[:db/retract 102 :salary]
                    {:db/id 101 :mentors [102 103]}]))

;; The :salary table after the retraction, and the :name table beside it.
(vec (d/datoms revised :salary))
;; => [[101 120000] [103 105000]]

(vec (d/datoms revised :name))
;; => [[101 "Maya"] [102 "Bob"] [103 "Nora"]]

;; The E column of the :mentors table.
(mapv first (d/datoms revised :mentors)) ;; => [101 101]

;; The same two rows, as a set of pairs.
(set (d/datoms revised :mentors))
;; => #{[101 102] [101 103]}
```

The salary table has two rows and no slot for Bob. Nora is at position
1 of `:salary` and at position 2 of `:name`. Her ID is `103` in both.
The `:mentors` table has two rows with `101` in E, one for each
reference. The last example compares the pairs as a set because the
order of Maya's two rows is unspecified.

A query that combines two attributes therefore matches their rows by
ID. A [fused count](execution-counts.md#lined-up-blocks) reads two tables by
position only after it has checked that both blocks hold the same run
of consecutive IDs.
