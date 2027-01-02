# Inputs and other views as sources, and when a transaction passes a view by

The right input of a pattern step is usually the EV table of an
attribute, which any transaction can change. Two other sources can
stand on the right of a step. The rows of a collection input never
change, and the result of another view changes only when that view
reports a change.

What a view reads also settles whether a transaction concerns it at
all. A view none of whose sources changed is skipped. A view whose
sources changed only in rows that meet none of its bindings runs no
step.

The examples use the three employees and the view `:seniors` of
[Signed changes](differential.md#steps). `db1` is the database after
Bob's first raise, from $95,000 to $105,000, which brought him into
the view.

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

(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
```

## A collection input is a source that never changes { #inputs }

A [collection or relation input](query-inputs.md#collection-inputs) is
fixed when the view is registered, so it is compiled into the pipeline
as a step of its own: a join whose right input is the rows of the
collection. A changed binding that reaches the step is joined with
those rows. Because the rows never change, the second term of the
[join rule](maintain-joins.md#join-rule) is always empty, and the step
keeps no
[index of its left input](maintain-joins.md#what-a-step-retains).

A scalar or a tuple input is not a step. Its values are in the
starting binding.

The input step stands where
[a fresh query puts it](execution.md#clause-order): just before the
first clause that names one of the input's variables, or just after
that clause when it is a pattern that can already find its value by
entity ID. A collection of departments placed after
`[?e :dept ?dept]`, with `?e` bound, is then one lookup for each
entity and one test of membership, where binding the department first
would look each entity up once for every department.

For example, the two views below list the names of the people in a
collection of departments, which here holds Engineering alone. Their
queries differ in the order of two clauses. In `:dept-first` the
pattern on `:dept` comes first and has nothing bound, so the input
step stands before it. In `:name-first` the same pattern follows one
that binds `?e`, so the input step stands after it.
[`d/explain`](differential.md#explain) gives an input step the kind
`:input`.

```clojure
(def chosen
  (-> db
      ;; The pattern on :dept comes first, with nothing bound.
      (d/materialise :dept-first
        '[:find ?name
          :in $ [?dept ...]
          :where [?e :dept ?dept] [?e :name ?name]]
        [:engineering])
      ;; The same pattern follows one that binds ?e.
      (d/materialise :name-first
        '[:find ?name
          :in $ [?dept ...]
          :where [?e :name ?name] [?e :dept ?dept]]
        [:engineering])))

;; Where the input step stands in each view, and the keys of each step's index.
(mapv :kind (:steps (d/explain chosen :dept-first)))
;; => [:input :pattern :pattern]
(mapv :kind (:steps (d/explain chosen :name-first)))
;; => [:pattern :pattern :input]
(mapv :left-keys (:steps (d/explain chosen :dept-first)))
;; => [0 1 2]
(mapv :left-keys (:steps (d/explain chosen :name-first)))
;; => [1 3 0]

;; Nora moves to Engineering, which replaces one :dept fact.
(def joined (d/with chosen [{:db/id 103 :dept :engineering}]))

(get-in joined [:work :dept-first :stage-deltas]) ;; => [0 1 1]
(get-in joined [:work :name-first :stage-deltas]) ;; => [0 2 1]
(:view-changes joined)
;; => {:dept-first {["Nora"] 1} :name-first {["Nora"] 1}}
```

Moving Nora to Engineering replaces one `:dept` fact. In `:dept-first`
only the added fact meets the binding that the input step put out. In
`:name-first` both changes leave the pattern, and the input step
passes on the one whose department is in the collection. The input
step keeps no index, so it reports no keys wherever it stands.

An input that no clause names joins after the last clause when
`:find` or `:with` shows one of its variables. When nothing shows
them, its elements cannot change the result and it adds no step. An
input with no elements leaves the view empty for good, since no match
can start.

## A view that reads a view receives its changed rows { #views-on-views }

A step that reads another view through a
[view clause](view-composition.md#composing-views) receives that view's changed
rows on its right, as a pattern step receives changed facts.

To **advance** a view is to run its pipeline for one transaction.
**Views are advanced in the order in which they were registered**,
except that a view with a
[pulled column](maintain-pull.md#pull-order) is advanced after every
other view. A view can read only views that were registered before it,
so each view is advanced after every view it reads and sees their
final rows for the transaction.

**A view is advanced only if one of its sources changed.** The sources
are the attributes and views named in its clauses, and for a view with
a [pulled column](maintain-pull.md#pull-stage) the attributes that its
pull pattern reads as well. `d/explain` lists them under
`:dependencies`. When the transaction changed none of those attributes
and none of those views reported a change, the view is skipped. Its
state and its result are shared with the earlier database, and it has
no entry in `:work`. To decide, the transaction looks up each attribute
and view that has changed so far among the view's sources, and it does
nothing else for a view that it skips.

For example, `:headcount` counts the rows of `:seniors`. Moving Bob to
Sales takes his row out of `:seniors`, and `:headcount` receives that
one changed row. On Bob's second raise, from $105,000 to $115,000,
`:seniors` [cancels the change](maintain-cancellation.md#cancellation)
and reports nothing, so `:headcount` is not advanced.

```clojure
;; A view that counts the rows of the view :seniors.
(def counted
  (d/materialise db1 :headcount
    '[:find (count ?e) :where [(:view :seniors) ?e _]]))

(:dependencies (d/explain counted :headcount)) ;; => #{:seniors}

;; Bob moves to Sales. :seniors reports a change, so :headcount is advanced.
(:work (d/with counted [{:db/id 102 :dept :sales}]))
;; => {:seniors {:stage-deltas [1 1 1 1] :output-count 1} :headcount {:stage-deltas [1] :output-count 2}}

;; Bob's second raise. :seniors reports nothing, so :headcount has no entry.
(:work (d/with counted [{:db/id 102 :salary 115000}]))
;; => {:seniors {:stage-deltas [0 2 0 0] :output-count 0}}
```

The one changed row replaces the row `[2]` of `:headcount` by `[1]`,
which `:output-count` counts as two.

A [derived attribute](derive.md#derive) is advanced in the same
way, and its changed rows are also written to its EV table.
`d/closure` is advanced in the same order by
[an algorithm of its own](maintain-closure.md#how-closure-is-maintained).

## A change that meets no binding runs no step { #quiet-transactions }

A view whose source changed is advanced, but the change may have
nothing to join with. Before any step runs, the view asks whether the
transaction can reach it at all. A changed fact, or a changed row of
a view that it reads, can only produce a change through the
[second term of the join rule](maintain-joins.md#which-term), at a
step that reads its source and holds a binding it joins with. So for
each step that reads a changed attribute or a changed view, the view
looks in the index of the step's left input for a binding under the
key of each changed row. When no step holds one, nothing
can leave any step. No step runs, and the view's state and result are
the objects they were.

Which steps read a source, and which source each reads, is fixed when
the view is registered. So the view lists those steps once, when it is
registered, and the search goes down that list and reads no other
step. An application with many views pays this one search for each
view that a transaction passes by.

A view with an [`or`](maintain-clauses.md#or), a view with a
[`get-else`](maintain-clauses.md#get-else), which is an `or`, and a
view with a [pulled column](maintain-pull.md#pulled-columns) do not
ask, and run their steps: each keeps state that this search does not
see. A view that keeps
[one count for each value](maintain-aggregates.md#value-counts) does
not ask either. It updates its counts and runs no step.

A view that a transaction passes by in this way was still advanced, so
it has an entry in `:work`, and every count in the entry is zero. For
example, `:name` is a source of `:seniors`, and step 4 holds the
bindings of Maya and Bob under the keys 101 and 102. A new name for
Nora is a change under 103.

```clojure
;; A new name for Nora, who is not in the view.
(def norah (d/with db1 [{:db/id 103 :name "Norah"}]))

(:work norah)
;; => {:seniors {:stage-deltas [0 0 0 0] :output-count 0}}
(identical? (d/view db1 :seniors) (d/view (:db-after norah) :seniors))
;; => true
```
