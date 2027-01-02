# Scans: tests on one entity, answered a column at a time

Running [step by step](execution.md#bindings) builds a binding for
every row it touches. Many queries begin with clauses that only decide
which entities qualify, and those clauses need no binding. Each is
answered from the V column of its attribute by a **scan**, which
applies one test to every value of the column, a
[block](blocks.md#blocks) at a time. The scans of several tests each
give a sorted array of entity IDs, and the arrays are intersected.

The examples use three employees.

```clojure
(require '[evacol.core :as d])

;; Three employees, each with a name, a department and a salary.
(def staff
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))
```

## Clauses that only test one entity are answered a column at a time { #strategies }

`d/q` looks for those clauses at the start of `:where`, before it runs
any step.

A **membership test** is a pattern whose only contribution to the
query is whether an entity passes. Its entity position holds the same
variable as the first pattern of `:where`, and its value position
takes one of five forms.

| Value position | Example | The entity passes when |
| --- | --- | --- |
| A wildcard | `[?e :salary _]` | It has a salary. |
| A constant or an `:in` input | `[?e :dept :engineering]` | It has that value. |
| A variable that nothing else uses | `[?e :salary ?pay]` | It has a salary. |
| A variable used only by the predicate that follows | `[?e :salary ?pay] [(>= ?pay 100000)]` | It has a value that passes the predicate. |
| A variable used only by the two predicates that follow | `[?e :salary ?pay] [(>= ?pay 90000)] [(< ?pay 120000)]` | It has a value that passes both predicates. |

In the last two forms the predicates are part of the test, and each
has to be **scannable**. A scannable predicate comes directly after
its pattern, or directly after the one scannable predicate that does.
It names the pattern's variable first and compares it with a constant
or an input, using an operator that the column can scan for. `=` and
`not=` are scanned on every type. `<`, `<=`, `>` and `>=` against a
number are scanned on `:int`, `:long`, `:double` and `:ref`. The
[text predicates](query-predicates.md#text-predicates) against a
string are scanned on `:string`.

`d/q` collects membership tests from the first clause onward and stops
at the first clause that is not one. Each **strategy** is a way of
answering the clauses at the start of `:where` from their columns, in
place of running them as steps. In the general one, every test gives
the IDs that pass it, each ID that passes all of them starts one
binding, and the clauses that remain run step by step from those
bindings. Some shapes of query run no step at all, such as one whose
`:find` asks for the tested entity alone, or for a count of it. The
execution reference has
[the strategy for each shape of query](execution-reference.md#strategy-by-shape)
and the patterns that are no membership test. A query that begins with
a collection input can be answered
[in the same ways, one element at a time](execution-reference.md#collection-input-runs).

A strategy never changes the result. It changes which columns are
read, how much of each and in what order. For example, the two queries
below ask for the same employees. The predicate of the first is
scannable. The predicate of the second names the constant first, so it
is not: every salary is read into a binding before it is tested.

```clojure
;; Scannable: the predicate names ?pay first.
(d/q '[:find ?e :where [?e :salary ?pay] [(< ?pay 100000)]] staff)
;; => #{[102]}

;; Not scannable: the predicate names the constant first.
(d/q '[:find ?e :where [?e :salary ?pay] [(> 100000 ?pay)]] staff)
;; => #{[102]}
```

## A vectorised scan applies one test to a whole block { #vectorised-scans }

A **vectorised scan** reads one V column block by block and applies
one test to every value in the block. Its result is the positions that
pass. The E and V columns of a block are
[paired by position](storage.md#paired-columns), so each position
gives an entity ID without a search. The scan builds nothing for a
value that fails and reads no other attribute.

A membership test with two predicates, such as a range, is still one
scan. The first predicate is applied to the whole block, and the
second only to the values at the positions that passed.

A scan evaluates a membership test that no reverse index can answer.
It also serves a pattern step on the
[`:literal` access path](execution-paths.md#value-lookups), and one on
the `:scan` path that is followed by a scannable predicate when that
pattern is the first clause of `:where`. A `:scan` step later in
`:where` reads every row.

For example, the query below is one scan of the three salaries. The
test passes at positions 0 and 2, where the E column holds `101` and
`103`. [EV per A](storage.md#one-type-per-column) shows the same scan
position by position.

```clojure
;; One membership test: a pattern and its scannable predicate.
(d/q '[:find ?e :where [?e :salary ?pay] [(>= ?pay 100000)]] staff)
;; => #{[101] [103]}
```

The loop that applies the test depends on the type of the column. An
`:int` column is an `Int32Array`, and its values are compared with the
number one at a time in JavaScript. With
[WebAssembly SIMD](simd.md) enabled they are compared four at a time.
`:long`, `:double` and `:ref` columns are scanned by a JavaScript loop
over their typed arrays. A column with a dictionary is scanned
[through the dictionary](#dictionary-scans).

**Limits.** A scan visits every value of the attribute, so its cost
grows with the table whether it finds one match or thousands. A
predicate that is not scannable is evaluated one binding at a time.

## A dictionary scan tests each distinct value once { #dictionary-scans }

On a dictionary-encoded column the scan applies its test to the
dictionary, not to the rows. A block of a `:keyword`, `:any` or
`:boolean` column, or of a `:string` column with repeats, stores each
distinct value once and a small integer [code](block-values.md#v-encoding)
for each row. The
scan evaluates the test once for each distinct value and then finds
the rows by comparing codes. A code has meaning only inside its own
block, so the value is looked up again in the dictionary of every
block.

* **An exact value.** The scan looks the value up in the block's
  dictionary. If it is absent, the block's codes are not read.
  Otherwise the scan searches the codes for that one code.
* **`not=`.** The scan finds the value's code and keeps every row with
  a different code.
* **A text predicate.** `starts-with?`, `ends-with?` and `includes?`
  are tested once against each dictionary entry. The search string can
  be a constant or an input.

For example, the `:dept` block holds the dictionary
`[:engineering :sales]` and the codes `0 0 1`. The membership test
`[?e :dept :engineering]` becomes a search for code `0`, which is at
positions 0 and 1.

```clojure
;; An exact value, on a column with a dictionary.
(d/q '[:find ?e :where [?e :dept :engineering]] staff)
;; => #{[101] [102]}
```

A block of a `:string` column whose strings are all distinct
[stores no codes](block-values.md#string-columns). The position of a string
is its code. An exact match finds the string in the block and reads
the ID at that position. A text predicate has to test every string.
The three names in `staff` are distinct, so the query below tests all
three.

```clojure
;; A text predicate, on a block of distinct strings.
(d/q '[:find ?e :where [?e :name ?n] [(starts-with? ?n "M")]] staff)
;; => #{[101]}
```

<details id="searching-by-prefix" markdown="1">
<summary>How does a prefix search use the dictionary?</summary>

A search for names starting with `"Mc"` over a block of five rows
tests only the distinct strings. In the block below there are three.

```text
E                   [ 13,  19,  21,  39,  40 ]
V codes             [  0,   1,   0,   2,   1 ]
dictionary          ["McKay", "Liu", "McNeil"]
starts-with? "Mc"   [  yes,    no,     yes  ]
matching E          [ 13,  21,  39 ]
```

If no string matched, the scan would skip the codes. If one matched,
it would search for that code. Here two match, so the scan tests the
five codes against a mask that marks the matching dictionary entries.

A scan that returns only IDs allocates the mask once and reuses it for
every block. A block whose dictionary is larger than the block size
gets a mask of its own. The scan writes the matching IDs straight into
the result array. The
[string search measurements](measurements.md#string-searches) compare
repeated team strings with distinct profile paths.

</details>

## ID intersection combines tests on one entity { #id-intersection }

Several membership tests on one entity are evaluated independently.
Each test runs over its own column and produces a sorted array of the
matching entity IDs, without repeats. Two arrays are **intersected**
by walking them together from the start and keeping the IDs that
appear in both. This is how `d/q` combines the tests it collected
wherever it needs the IDs that pass them all: in the general strategy,
and when `:find` asks for the tested entity alone, as below.

For example, the query below has two membership tests and asks for the
entity alone.

```clojure
(d/q '[:find ?e
       :where
       ;; Two membership tests on ?e. The second has a predicate.
       [?e :dept :engineering]
       [?e :salary ?pay]
       [(>= ?pay 100000)]]
     staff)
;; => #{[101]}
```

The department scan produces `[101 102]` and the salary scan produces
`[101 103]`. Both arrays are in ID order, so one pass over the two
finds the common ID. Matching is by ID and not by position, so the two
tables can be split into blocks at different IDs, and an entity can be
missing from either.

* The tests run in the order written. Once the intersection is empty,
  the remaining columns are not scanned.
* An entity with several matching values of a
  [many-valued attribute](eav.md#many-values) contributes its ID once.
* An exact value on an attribute with a reverse index is not scanned.
  Its IDs are taken from the index and sorted. When that one test is
  the whole query, the set in the index is already the answer and
  nothing is sorted.

**Limits.** Each test scans its whole column, however few IDs the
earlier tests left. The salary scan above reads Nora's salary and
reports `103`, although Nora is not an engineer.
