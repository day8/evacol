# How a view is maintained: signed changes through the query's steps

A [materialised view](views.md) is not recomputed when the database
changes. Its query is compiled into a pipeline of **steps**, one for
each clause of `:where`. A transaction enters the pipeline as
**signed changes**: each fact it removed, with a weight of `-1`, and
each fact it added, with a weight of `+1`. Every step turns the
changes in its input into the changes in its output and passes those
to the next step. What leaves the last step is the change to the
view's result.

The technique is called **differential dataflow**. The dataflow is the
pipeline of steps. It is differential because only changes travel
along it. The work a transaction causes follows from the facts it
changed and the rows those facts join with, not from the size of the
database.

The examples use three employees and one query, which lists the
engineers who earn at least $100,000.

```clojure
(require '[evacol.core :as d])

;; Three employees, each with a name, a department and a salary.
(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The engineers who earn at least 100000. Each clause becomes one step.
(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])
```

## A view is a pipeline of steps { #steps }

`d/materialise` compiles its query as `d/q` does, into
[one step for each clause](execution.md#clause-order), in the order
the clauses are written. `d/q` runs the steps once and keeps no result
and no state from the run, so its next call finds every match again. A
view keeps its steps, and the state they hold between transactions, in
the database value.
As in a fresh query, an [`or`](maintain-clauses.md#or) is one step
that holds a pipeline for each branch, and a
[collection input](maintain-sources.md#inputs) is a step of its own. A
call to a [rule](query-rules.md#rules) adds nothing. It is replaced by
the clauses of the rule before any step is made, so the steps are
those of the query written out.

A step has up to two inputs.

* The **left input** is the [bindings](eav.md#patterns) produced by
  the step before it. The first step receives a single starting
  binding, which holds the view's scalar and tuple inputs and is
  otherwise empty.
* The **right input** is the rows of the step's **source**: the EV
  table of the attribute a pattern names, or the result of the view a
  [view clause](view-composition.md#composing-views) names. A
  predicate and an arithmetic expression have a left input alone.

A pattern step joins its two inputs. For each binding on the left it
finds the rows on the right that agree with it, and it extends the
binding with the pattern's other variables. A predicate step passes on
the bindings that satisfy its test. An arithmetic expression passes on
each binding with one more variable. After the last step, a
**projection** turns each binding into a result row by taking the
values of the `:find` variables.

For example, the query `seniors` compiles to four steps.

| Step | Clause | Left input binds | Source | Output binds |
| ---: | --- | --- | --- | --- |
| 1 | `[?e :dept :engineering]` | nothing | `:dept` | `?e` |
| 2 | `[?e :salary ?pay]` | `?e` | `:salary` | `?e`, `?pay` |
| 3 | `[(>= ?pay 100000)]` | `?e`, `?pay` | none | `?e` |
| 4 | `[?e :name ?name]` | `?e` | `:name` | `?e`, `?name` |

Step 3 passes on `?e` alone because nothing after it uses `?pay`.

Registering the view is the first run of the pipeline, not a separate
algorithm. The starting binding enters step 1 as one addition, each
step finds its matches in the whole database, and the rows that come
out are the first result. The code below registers the query as the
view `:seniors`.

```clojure
(def db0 (d/materialise db :seniors seniors))

;; The first result. Maya is the one engineer on 100000 or more.
(d/view db0 :seniors) ;; => #{[101 "Maya"]}
```

## A transaction arrives as signed changes { #signed-changes }

A **signed change** is a row with a **weight**. A weight of `+1` says
the row was added and `-1` says it was removed. The changes a
transaction makes to an attribute are its changed facts, each an
`[entity value]` pair with its weight. Replacing a value is two
changes, the old fact with `-1` and the new fact with `+1`. The
changes are net for the whole transaction, so an edit that restates
the current value is no change at all.

The same form is used at every point of the pipeline. A step receives
the changed facts of its source as changes to its right input. It
receives the changes that left the step before it as changes to its
left input, where the rows are bindings. The changes that leave the
projection are result rows with a weight of `+1` or `-1`. The
[transaction report](transaction-reference.md#report-keys) that `d/with`
returns shows the first under `:changes` and the last under
`:view-changes`.

For example, Bob's raise from $95,000 to $105,000 replaces one
`:salary` fact.

```clojure
;; Bob's raise, from 95000 to 105000. d/with returns the transaction report.
(def first-raise (d/with db0 [{:db/id 102 :salary 105000}]))
(def db1 (:db-after first-raise))

;; The changed facts that enter the pipeline, and the row that leaves it.
(get-in first-raise [:changes :salary])
;; => {[102 95000] -1 [102 105000] 1}
(:view-changes first-raise) ;; => {:seniors {[102 "Bob"] 1}}
```

The two salary changes are all that enters the pipeline, and one
change leaves it: the row `[102 "Bob"]` with `+1`. Maya's and Nora's
facts take no part.

## `:stage-deltas` counts the changes that left each step { #stage-deltas }

The report also says how far the changes travelled. Its `:work` key
holds one entry for each view that reads an attribute, or another
view, that the transaction changed, whether or not the view's own
result changed. For a view defined by a query, the entry is a map with
these two keys.

* **`:stage-deltas`** is a vector with one number for each step, in
  the order of the steps. Each number counts the changes that left the
  step: the distinct bindings in its output. In the name of the key, a
  stage is a step and a delta is a change. What follows the
  projection, a [pulled column](maintain-pull.md) or a
  [window](maintain-windows.md), has no number here.
* **`:output-count`** is the number of result rows that entered or
  left the view. A row that is replaced counts twice, once as the row
  that left and once as the row that entered.

Both are counts, not times.

```clojure
;; The work of the first raise in the view :seniors.
(get-in first-raise [:work :seniors])
;; => {:stage-deltas [0 2 1 1] :output-count 1}
```

The four numbers follow the two salary changes through the four steps.

| Step | What leaves it | Count |
| ---: | --- | ---: |
| 1 | Nothing. No `:dept` fact changed. | 0 |
| 2 | Both changes join with Bob's binding. `?e = 102, ?pay = 95000` has `-1` and `?e = 102, ?pay = 105000` has `+1`. | 2 |
| 3 | Only 105000 passes the test. `?e = 102` has `+1`. | 1 |
| 4 | The name is looked up. `?e = 102, ?name = "Bob"` has `+1`. | 1 |

The projection turns the last change into the row `[102 "Bob"]` with
`+1`, the one row that `:output-count` counts.

A change stops at the step that rejects it. A pay cut for Bob, from
$95,000 to $85,000, sends two changes out of step 2 as his raise did.
Neither salary passes the test of step 3, so nothing reaches step 4
and the view is as it was.

```clojure
;; A pay cut for Bob, from 95000 to 85000.
(def cut (d/with db0 [{:db/id 102 :salary 85000}]))

;; Two changes leave step 2. The test of step 3 rejects both.
(get-in cut [:work :seniors]) ;; => {:stage-deltas [0 2 0 0] :output-count 0}
(:view-changes cut)           ;; => {}
```

[What the counts say](explain.md#reading-the-counts) sets out what can
and cannot be read from them.

## `d/explain` describes a view as it stands { #explain }

`:work` describes one transaction. `(d/explain db name)` describes the
view named `name` as it stands in the database `db`: what it reads,
how many rows it holds and what each of its steps is. It returns a
map, and it reads the view's state without changing anything.

| Key | Value |
| --- | --- |
| `:dependencies` | The set of attributes and views that the view reads. |
| `:rows` | The number of rows in the result. |
| `:steps` | A vector with one map for each step, in order. |

Each map in `:steps` describes one step. `:kind` says what the step
is: `:pattern` for a pattern, and `:expression` for a predicate as for
an arithmetic expression. `:source` is the attribute or view that a
pattern reads.

```clojure
;; The map without its :steps, then the kind and the source of each step.
(dissoc (d/explain db1 :seniors) :steps)
;; => {:dependencies #{:dept :salary :name} :rows 2}
(mapv :kind (:steps (d/explain db1 :seniors)))
;; => [:pattern :pattern :expression :pattern]
(mapv :source (:steps (d/explain db1 :seniors)))
;; => [:dept :salary nil :name]
```

The four maps are the four rows of the table of steps, and after the
first raise the view holds two rows, Maya's and Bob's.

A step's map has more keys than these two, and a view that does more
than run its steps has more keys beside `:steps`.
[Explain and work counts](explain.md#explain-keys) lists them all.
