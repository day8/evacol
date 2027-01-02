# `d/explain` and the work counts: what a view keeps and what a transaction cost it

Two instruments show how a view is maintained.
[`d/explain`](api.md#explain) describes one view as it stands in a
database value: its sources, its steps and the size of what it keeps.
The `:work` key of a
[transaction report](transaction-report.md#transaction-report) counts
what one transaction did to each view.

The tables below hold every key of both, the views that have it and
what its value is. A key that a lesson teaches has a link to the
section that shows it.

The examples use the three employees and the view `:seniors` of
[Signed changes](differential.md#steps). `db0` is the database in
which the view is registered, and `db1` is the database after Bob's
first raise, from $95,000 to $105,000.

```clojure
(require '[evacol.core :as d])

;; The three employees.
(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The engineers who earn at least 100000.
(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

;; The view, and then Bob's first raise, from 95000 to 105000.
(def db0 (d/materialise db :seniors seniors))
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))
```

## The keys of `d/explain` { #explain-keys }

`(d/explain db name)` takes a database and the name of a view, a
derived attribute or a closure. A name that the database does not hold
throws `Unknown view`.

| Key | Present for | Value | Taught in |
| --- | --- | --- | --- |
| `:dependencies` | Every view. | The set of attributes and views that the view reads. | [Views as sources](maintain-sources.md#views-on-views) |
| `:rows` | Every view. | The number of rows in the result, whatever its form. With a window, the rows of the window. | [Signed changes](differential.md#explain) |
| `:steps` | A view made with `d/materialise` or `d/derive`. | A vector with one map for each step, in order. | [The keys of a step](#step-keys) |
| `:form` | A view whose query asks for a form other than rows. | `:collection`, `:tuple` or `:scalar`, and `:relation` for rows as maps. | [Forms of a view](view-forms.md#forms) |
| `:names` | A view with `:keys`, `:strs` or `:syms`. | The key of each position. | [Forms of a view](view-forms.md#forms) |
| `:value-counts` | A view in the value-count form. | A map of its `:attribute` and its number of `:groups`. | [A count by value](maintain-aggregates.md#value-counts) |
| `:order` | A view with an order, a limit or an offset. | A map of its order terms under `:by`, its `:offset`, its `:limit` when it has one, and the number of `:rows-in-order` that it keeps. | [Maintaining windows](maintain-windows.md#windows) |
| `:pulls` | A view with a pulled column. | A vector with one map for each pull expression: its `:variable`, its `:pattern`, the number of `:entities` it holds a map for and the number of `:entities-read` by those pulls. | [Maintaining pulled columns](maintain-pull.md#pulled-columns) |
| `:closure` | A closure, which has no `:steps`. | The reference attribute it follows. | [Maintaining closure](maintain-closure.md#how-closure-is-maintained) |

A view in the value-count form has `:steps` as well, holding the one
pattern of its query. The view is built and updated from its counts
and not through that step, so the step keeps no index and reports
`:left-keys` as `0`.

For example, the view below shows its rows as maps under `:keys`, so
it has `:form` and `:names`. The last line asks for a view that does
not exist.

```clojure
;; A view that shows its rows as maps, under :keys.
(def keyed
  (d/materialise db :directory
    '[:find ?e ?name :keys id name :where [?e :name ?name]]))

;; Every key of the view but :steps.
(dissoc (d/explain keyed :directory) :steps)
;; => {:dependencies #{:name} :rows 3 :form :relation :names [:id :name]}

;; No view has the name :juniors.
(try (d/explain db1 :juniors) (catch :default e (ex-message e)))
;; => "Unknown view"
```

### Which views take the value-count form { #value-count-form }

A view has `:value-counts` when the whole of its `:where` is a single
pattern with a variable in each position, and its `:find` returns the
value variable alone or with `(count ?e)` or `(count-distinct ?e)`.
[A count by value](maintain-aggregates.md#value-counts) teaches the
form. A view whose query has any of the following is an ordinary view
of aggregates.

* A second clause of any kind: another pattern, a predicate, an
  expression or a negation.
* A constant, an input or `_` in the pattern, or one variable in both
  of its positions.
* A view clause that names a view made by `d/materialise`.
* A `:find` without the value variable, such as
  `[:find (count ?e) :where [?e :skill ?skill]]`.
* A group key or an aggregate other than `count` and
  `count-distinct` of the entity, such as `[:find ?e (count ?skill) …]`
  or a `sum`.

## The keys of a step { #step-keys }

Each map in `:steps` has the keys below. A key that does not apply to
the step is absent.

| Key | Present for | Value | Taught in |
| --- | --- | --- | --- |
| `:kind` | Every step. | `:pattern`, `:expression`, `:or` or `:input`. A predicate is an expression, and a negation is a pattern. | [Signed changes](differential.md#explain) |
| `:source` | A pattern. | The attribute or view that the pattern reads. | [Signed changes](differential.md#explain) |
| `:negative?` | A pattern. | Whether the pattern is negated. | [Negation](maintain-clauses.md#negation) |
| `:access` | A pattern and an input step. | The pattern's access path, one of six keywords. An input step has `:given`. | [Access paths](execution-paths.md#access-paths) |
| `:cols` | A pattern and an input step. | The positions of the source row that are known when the step runs. For an attribute, `0` is the entity ID and `1` is the value. For an input step, the positions among its `:variables`. | |
| `:left-keys` | Every step but an `or`. | The number of keys in the step's index of its left input. It is `0` for a predicate, an expression and an input step, which keep no index. | [The index of a step](maintain-joins.md#what-a-step-retains) |
| `:retain` | A step at which a variable bound so far is no longer needed. | The variables that the step's output keeps. | [A variable in `:find`](maintain-cancellation.md#find-keeps-variables) |
| `:expr` | A predicate and an expression. | The form of the predicate or expression. | |
| `:scan-filter` | The first step, when its scan applied a predicate as the view was built. A transaction still runs the step of the predicate. | The operator of that predicate, and its constant or the value of its `:in` variable. | |
| `:branches` | An `or`. | A vector with one entry for each branch: the vector of that branch's steps, each described by the keys of this table. | [An `or`](maintain-clauses.md#or) |
| `:get-else` | The step of a `get-else`, which is described as an `or` of two branches. | A map of its `:attribute` and its `:default`. | [`get-else`](maintain-clauses.md#get-else) |
| `:variables` | An input step. | The variables that its collection or relation binds. | [A collection input](maintain-sources.md#inputs) |
| `:elements` | An input step. | The number of distinct rows it was given. | [A collection input](maintain-sources.md#inputs) |

For example, these are two steps of `:seniors` after the first raise.
Step 2 looks up `:salary` by entity ID and holds two keys. Step 3 is
the predicate, and it keeps `?e` alone.

```clojure
;; Step 2, the pattern on :salary, and then step 3, the predicate.
(get-in (d/explain db1 :seniors) [:steps 1])
;; => {:kind :pattern :source :salary :cols [0] :negative? false :access :entity :left-keys 2}
(get-in (d/explain db1 :seniors) [:steps 2])
;; => {:kind :expression :expr (>= ?pay 100000) :retain [?e] :left-keys 0}
```

## The keys of an entry under `:work` { #work-keys }

`:work` is a map from the name of a view to a map of counts. A view
has an entry when the transaction
[advanced it](maintain-sources.md#views-on-views): when the
transaction changed an attribute that the view reads, or a view that
it reads reported a change. The entry is there whether or not the
result of the view changed. Every value is a count of rows or of
entities, and none is a time.

| Key | Reported by | Counts | Taught in |
| --- | --- | --- | --- |
| `:stage-deltas` | A view made with `d/materialise` or `d/derive`. | A vector with one number for each step, in order. Each number counts the distinct bindings that left the step: those in its output after variables were dropped and equal rows were added together, leaving out the ones whose weights came to zero. An `or` is one step and has one number, and an input step has one too. | [Signed changes](differential.md#stage-deltas) |
| `:stage-deltas` | A view in the value-count form. | A vector of one number, the number of values whose count changed. | [A count by value](maintain-aggregates.md#value-counts) |
| `:output-count` | A view made with `d/materialise` or `d/derive`. | The number of result rows that entered or left the view. A replaced row counts twice. With a window, the rows are those of the window. | [Signed changes](differential.md#stage-deltas) |
| `:entities-pulled` | A view with a pulled column. | The number of entities whose map was pulled in the transaction. | [Maintaining pulled columns](maintain-pull.md#pull-stage) |
| `:roots-visited` | A closure. | The number of entities that were examined. | [Maintaining closure](maintain-closure.md#how-closure-is-maintained) |
| `:roots-recomputed` | A closure. | The number of entities that needed a fresh walk. | [Maintaining closure](maintain-closure.md#how-closure-is-maintained) |

A [live query](live-cost.md#status) reports the entry of its most
recent advance in the same form, under `:last-work`.

## What the counts say, and what they do not { #reading-the-counts }

A count says how many changes left a step and nothing more. It does
not say whether the step did any work, or why nothing left it, and an
entry of zeros is not the same as no entry. The six transactions below
are applied to `:seniors`, each to the database named in its line, and
the table sets their counts beside their effect.

```clojure
;; The :stage-deltas of :seniors for one transaction.
(defn deltas [db tx]
  (get-in (d/with db tx) [:work :seniors :stage-deltas]))

(deltas db0 [{:db/id 102 :salary 105000}])                ;; => [0 2 1 1]
(deltas db1 [{:db/id 102 :salary 115000}])                ;; => [0 2 0 0]
(deltas db1 [{:db/id 102 :salary 115000 :name "Robert"}]) ;; => [0 2 0 2]
(deltas db1 [{:db/id 102 :dept :sales}])                  ;; => [1 1 1 1]
(deltas db0 [{:db/id 102 :salary 85000}])                 ;; => [0 2 0 0]
(deltas db1 [{:db/id 103 :name "Norah"}])                 ;; => [0 0 0 0]
```

| Transaction | `:stage-deltas` | Effect on `:seniors` |
| --- | --- | --- |
| First raise, $95,000 to $105,000 | `[0 2 1 1]` | Bob enters. |
| Second raise, $105,000 to $115,000 | `[0 2 0 0]` | None. Both salaries pass, then cancel. |
| Second raise, with Bob renamed | `[0 2 0 2]` | `[102 "Robert"]` replaces `[102 "Bob"]`. |
| Bob moves to Sales | `[1 1 1 1]` | Bob leaves. |
| Pay cut, $95,000 to $85,000 | `[0 2 0 0]` | None. Neither salary passes. |
| Nora renamed | `[0 0 0 0]` | None. Nora is not an engineer. |

**A zero says that nothing left the step. It does not say that the
step did no work.** In the second raise and in the pay cut, step 3
tested two salaries. In the same two transactions step 1 was skipped,
because neither of its inputs changed. The number alone can't tell the
two cases apart.

**The counts don't say why nothing left a step.** The second raise and
the pay cut have the same counts. In the raise both salaries pass the
test and then [cancel](maintain-cancellation.md#cancellation). In the
cut neither passes. Telling rejection from cancellation needs the
signed facts in `:changes` as well, because they hold the salaries.

**An entry of all zeros is not a missing entry.** When Nora was
renamed, `:name` had changed, so the view was advanced. It searched
the index of step 4 for a binding under 103, found none and
[ran no step](maintain-sources.md#quiet-transactions). A view with no
entry was not advanced at all, because none of its sources changed.
