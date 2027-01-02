# WebAssembly SIMD: four integer comparisons in one instruction

**SIMD** stands for “single instruction, multiple data”. One machine
instruction applies the same operation to several values at once.
EvaCol uses it for one job: comparing the values of an `:int` column
with a number. A block keeps its integers side by side in an
`Int32Array`, and one WebAssembly instruction compares four of them
with the same threshold.

SIMD is optional and off by default. With it off, the same
[vectorised scans](execution-scans.md#vectorised-scans) run as a JavaScript
loop that compares one value at a time, the **scalar** path. A query
returns the same result either way. Only the time differs.

## Three functions switch SIMD on and off { #enabling }

The switch is three functions in the namespace
`evacol.simd`. The namespace also holds two functions over arrays,
[`simd/count-i32` and `simd/select-i32`](api.md#simd), which the
library calls and an application seldom needs.

| Function | What it does | Returns |
| --- | --- | --- |
| `(simd/enable!)` | Loads the WebAssembly module, unless it is already loaded. | `true` if the module is loaded afterwards, `false` if it could not be loaded. |
| `(simd/disable!)` | Drops the module and its memory. Scans go back to the JavaScript loop. | `false` |
| `(simd/enabled?)` | Reports the current setting and changes nothing. | `true` while the module is loaded. |

`enable!` does not throw when the module cannot be loaded. It returns
`false`, and the JavaScript loop stays in use. Called when the module
is already loaded, it returns `true` and does nothing else.

The switch belongs to the JavaScript realm, such as a page, a worker
or a Node process. It is not part of a database value. It applies to
every database and every query in that realm, and each worker makes
its own choice. Changing it leaves existing database values and query
results intact. Loading is synchronous and makes no network request,
because the bytes of the module are embedded in the library and the
module imports nothing.

For example, the code below runs the same two queries with the switch
off and then on. The column holds the salaries of the three employees
used across these pages and two more, so the SIMD loop handles one
group of four values and one value left over.

```clojure
(require '[evacol.core :as d])
(require '[evacol.simd :as simd])

;; Five salaries: one group of four values, and one value left over.
(def salaries
  (d/db-with (d/empty-db {:salary {:type :int}})
             [{:db/id 101 :salary 120000}
              {:db/id 102 :salary 95000}
              {:db/id 103 :salary 105000}
              {:db/id 104 :salary 85000}
              {:db/id 105 :salary 115000}]))

;; The same test twice: for the IDs, and for a count.
(def well-paid
  '[:find ?e :where [?e :salary ?pay] [(>= ?pay 100000)]])

(def how-many
  '[:find (count ?e) :where [?e :salary ?pay] [(>= ?pay 100000)]])

;; With the switch off, the scan is a JavaScript loop.
(simd/disable!) ;; => false
(simd/enabled?) ;; => false

(def scalar (d/q well-paid salaries))
scalar ;; => #{[101] [103] [105]}

;; With the switch on, the same queries give the same results.
(simd/enable!)  ;; => true
(simd/enabled?) ;; => true

(= scalar (d/q well-paid salaries)) ;; => true
(d/q how-many salaries)             ;; => #{[3]}

(simd/disable!) ;; => false
```

`enable!` returns `true` here because Node, which checks these
examples, supports WebAssembly SIMD. The ID query returns the same set
under both settings. The last line leaves the switch off, which is the
default.

## Only the comparison of `:int` values runs in WebAssembly { #what-runs-in-wasm }

The module contains two loops over an `Int32Array`. Each takes one of
`=`, `not=`, `<`, `<=`, `>` and `>=` and one number, and compares four
values in each instruction. Up to three values left over at the end
are compared one at a time.

* The **selector** returns the positions of the values that pass, in
  ascending order. It serves every scan of an `:int` column that needs
  to know which rows matched: a query that returns IDs or values, an
  [ID intersection](execution-scans.md#id-intersection) and a count for each
  value of another attribute.
* The **counter** returns how many values pass, and no positions. It
  keeps a running total in each of the four lanes and adds the four
  totals at the end. It serves a
  [fused count](execution-counts.md#fused-counts).

The counter can apply a second test in the same pass, an exact value
of a second attribute whose blocks cover the same consecutive IDs.
Each block looks the requested value up in its own dictionary. The
counter then compares one single-byte code beside each integer and
counts the rows where both tests pass.

Only the comparison runs in WebAssembly. Turning positions into entity
IDs, intersecting sorted arrays of IDs, building the result set and
the rest of the query run in ClojureScript.

## The JavaScript loop is the default and the fallback { #fallbacks }

The JavaScript loop is the default. It also takes over whenever the
module is unavailable or would not compare a value exactly as
JavaScript does. The result of the query is the same in every case.

| Situation | What happens |
| --- | --- |
| `enable!` has not been called, or `disable!` was called last | Every scan uses the JavaScript loop. |
| The module cannot load | `enable!` returns `false`. This happens when the host has no WebAssembly SIMD, when its byte order differs from WebAssembly's, or when the page's content security policy blocks compilation. |
| The number is not a 32-bit integer | A fractional number such as `99999.5`, or one outside the signed 32-bit range, is compared in JavaScript so that it is not coerced. |
| The column is not `:int` | `:long`, `:double` and `:ref` columns are scanned in JavaScript. So is a dictionary-encoded column on its own. |
| A test compares the value twice, as a range does | The selector applies the first comparison, and the second is made in JavaScript at the positions that passed. A [count between two bounds](execution-counts.md#range-counts) runs the counter once for each bound. |
| The second test of a count has codes wider than one byte | That block is counted by the JavaScript loop. A block needs wider codes when it holds more than 256 distinct values. |
| The two blocks of such a count do not line up | The query intersects sorted arrays of IDs instead. The integer scan inside that intersection still uses the selector. |
| The query does not scan | A lookup by entity ID, a lookup in a reverse index and a transaction that carries a few signed changes through a view compare no column. |

## SIMD saves more on a count than on a list of IDs { #what-does-vectorisation-buy-us }

SIMD shortens the comparison and nothing else. What it buys depends on
how much of a query's time the comparison is. Two published
measurements show the range.

| Query | Returns | JavaScript | SIMD enabled |
| --- | --- | ---: | ---: |
| Salaries of at least 110,000 among 65,536 employees | One count | 0.045 ms | 0.020 ms |
| Salaries of at least 140,000 among 16,384 people | A set of IDs | 0.505 ms | 0.515 ms |

The first row is a count,
[measured in Chromium](measurements.md#counts-and-page-reads). For
65,536 salaries, the 32-bit value arrays occupy **256 KiB**. The count
reads those values and returns one number. It skips the E column and
every other attribute, so the comparison is most of its work.

The second row returns IDs,
[measured in Node](measurements.md#integer-scans). The comparison is
shortened here too, but the query also has to collect the matching IDs
and build a row for each of them in the result set. That work is the
same under both settings. The time includes copying the values into
WebAssembly memory and constructing the result set. At 4,096 people
the two medians were 0.167 ms and 0.162 ms, so the two settings were
level at both sizes.

Both rows are medians. They come from different runs, with different
sizes, thresholds and JavaScript hosts, so each row compares only its
own two settings.

## SIMD costs one 64 KiB page and a copy of every value scanned { #memory-and-cost }

The module owns one fixed 64 KiB page of WebAssembly memory. Each call
copies its input into a private area of that page, in batches of up to
8,192 rows. The selector returns the matching positions in a typed
array of its own, independent of the private area. Calls run
synchronously and never call back into the application.

| Loop | Copied in | Returned |
| --- | --- | --- |
| Selector | Four bytes for each row | Four bytes for each match |
| Counter | Four bytes for each row, and one more for each row when a code is tested | One number |

The selector writes its matches into the area it reads from. It
overwrites a group of four values only after loading it, and a group
yields at most four matches, so the writes cannot overtake the reads.

Because of the copies, SIMD is not always the faster setting. Small
blocks and high match rates can favour the JavaScript loop. Timing
representative queries under both settings, including the cost of
gathering the result rows, settles which to use.
