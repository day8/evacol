# Values in a block: typed arrays, dictionaries and string columns

A [block](blocks.md#blocks) stores its part of the V column in a form
that suits the attribute's type. Numbers and booleans fill a typed
array. A value of a type that tends to repeat is listed once in the
block, and each row holds a small number that points into the list. A
block of strings is stored in one of two ways, and each block chooses
for itself.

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

## The attribute's type decides how a block stores V { #v-encoding }

The attribute's `:type` in the [schema](values.md#schema) decides how
a block stores V. A number goes into a typed array whose width the
type fixes. A keyword, an `:any` value or a repeated string goes into
the block's dictionary once, and the V column holds a code for each
row. A boolean is held as a code as well, and the dictionary of its
block is always `[false true]`.

A **dictionary** is one block's list of its distinct values. A
**code** is the position of a value in that list, held as an unsigned
integer in the narrowest typed array that fits.

| Attribute type | V representation | Typed bytes per V |
| --- | --- | ---: |
| `:int` | Signed `Int32Array` | 4 |
| `:ref` | Positive ID in a `Uint32Array` | 4 |
| `:long` | Safe integer in a `Float64Array` | 8 |
| `:double` | Finite number in a `Float64Array` | 8 |
| `:boolean` | Code `0` or `1` in a `Uint8Array`, for the dictionary `[false true]` | 1 |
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

The `:bytes` entry of [`d/table-info`](blocks.md#measuring) gives the
typed bytes of each table, and [`d/datoms`](storage.md#datoms)
resolves the department codes.

```clojure
;; The typed bytes of the :name, :dept and :salary tables.
(mapv #(:bytes (d/table-info staff %)) [:name :dept :salary])
;; => [0 3 12]

;; d/datoms returns the keywords, and not the codes 0 0 1.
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
;; The block that holds Bob's name is direct: the strings, and no codes.
(d/string-block staff :name 102)
;; => {:entities [101 102 103] :strings ["Maya" "Bob" "Nora"] :codes nil}

;; Two of the three offices are the same.
(def with-offices
  (d/db-with staff [{:db/id 101 :office "Sydney"}
                    {:db/id 102 :office "Sydney"}
                    {:db/id 103 :office "Perth"}]))

;; A dictionary block: :strings is the dictionary, and each row has a code.
(d/string-block with-offices :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Perth"] :codes [0 0 1]}

;; In staff, Bob has no office.
(d/string-block staff :office 102) ;; => nil
```

Moving Bob to an office that nobody else uses leaves three distinct
strings. The block that the transaction writes is direct.

```clojure
;; Bob moves to an office that nobody else uses.
(def darwin (d/db-with with-offices [{:db/id 102 :office "Darwin"}]))

;; Three distinct strings, so the new block is direct.
(d/string-block darwin :office 102)
;; => {:entities [101 102 103] :strings ["Sydney" "Darwin" "Perth"] :codes nil}
```

The figure shows three of these blocks. All have consecutive IDs from
`101`, so none [stores an E array](blocks.md#e-encoding). The salaries
fill an `Int32Array`, the names are held directly, and the offices are
three one-byte codes beside a dictionary of two strings.

![A consecutive block starts at ID 101. The office dictionary maps code 0 to Sydney and 1 to Perth. The array of codes is 0, 0, 1, so employees 101 and 102 share Sydney.](inside-a-block.svg)

The dictionary serves searches as well as space. A search tests each
distinct string once and then compares codes, as the second half of
the figure shows.
[Scans](execution-scans.md#dictionary-scans) describes those
scans. The [playground](playground.md#string-columns) shows both kinds
of block for six people, using `d/string-block`.
