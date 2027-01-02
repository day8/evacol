# Access paths and joins: how a pattern step finds its rows

A pattern step has to find the rows of its attribute that match. An
[EV table](storage.md#ev-table) is in order of entity ID, so a step
that has the entity reads its rows directly. A step that has only the
value needs another way in: a reverse index, a scan of the column, or
an index that the query builds for itself. The way a step finds its
rows is its access path.

A join is a pattern step that has one of its positions from an earlier
clause. Which position that is depends on the direction in which the
query crosses from one entity to the other, so the direction of a join
decides its access path and its cost.

The examples use three employees. The schema also declares `:manager`,
a [reference](eav.md#references) to another employee. `staff` holds no
`:manager` facts. In `org`, Bob reports to Maya and Nora reports to
Bob.

```clojure
(require '[evacol.core :as d])

(def staff
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; Three employees. None has a manager.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The same three, with Bob reporting to Maya and Nora reporting to Bob.
(def org
  (d/db-with staff [[:db/add 102 :manager 101]
                    [:db/add 103 :manager 102]]))
```

## The access path follows from what is known { #access-paths }

An **access path** is the method a pattern step uses to find the rows
that match. The compiler chooses it from the positions of the pattern
that are **known** when the step runs. A position is known when it
holds a constant, an `:in` input or a variable bound by an earlier
clause. A wildcard `_` and a variable appearing for the first time are
unknown.

A pattern names its attribute, which selects one EV table. That leaves
two positions, the entity and the value, and six access paths. Three
of them need no way in by value.

* **`:scan`**, when neither position is known. The step reads the EV
  table from end to end.
* **`:entity`**, when the entity is known and the value is not. The
  step [finds the ID](storage.md#lookup-by-entity-id) in the EV table
  and reads the values stored for it.
* **`:exact`**, when both positions are known. The step finds the ID
  and checks that it has that value.

A predicate or an arithmetic expression reads no table and has no
access path.

[`d/explain`](explain.md#step-keys) reports the access path of each
step of a view under `:access`, and
[a fresh query compiles to the same steps](execution.md#clause-order).
The function below registers a query as a view in a database value
that is thrown away and returns its access paths. A step without one
shows its `:kind` instead.

```clojure
;; The access path of each step of a query, or the kind of a step that has none.
(defn access-paths [db query & inputs]
  (let [probe (apply d/materialise db :probe query inputs)]
    (mapv #(:access % (:kind %)) (:steps (d/explain probe :probe)))))

(access-paths staff '[:find ?e ?pay :where [?e :salary ?pay]])
;; => [:scan]

(access-paths staff '[:find ?pay :where [102 :salary ?pay]])
;; => [:entity]

(access-paths staff '[:find ?name
                      :where [?e :name ?name] [?e :dept :engineering]])
;; => [:scan :exact]

(access-paths staff '[:find ?e ?pay
                      :where [?e :salary ?pay] [(>= ?pay 100000)]])
;; => [:scan :expression]
```

The first query knows neither position of its pattern. The second has
the entity as a constant. In the third, the department pattern comes
after `?e` is bound and names a constant, so both of its positions are
known. The predicate of the fourth is a step without an access path.

## A known value is found through an index or by a scan { #value-lookups }

With the value known and the entity not, the matching rows can be
anywhere in the table. Three access paths cover the case. Which one a
step gets depends on the attribute and on how often the step can run.

* **`:reverse`**, when the attribute has a
  [reverse index](indexes.md#reverse-index). The step looks the value
  up in it.
* **`:literal`**, when the attribute has none, the value is a constant
  and no earlier clause has bound a variable. The step scans the V
  column once for the value.
* **`:arranged`**, when the attribute has none and the value is an
  `:in` input, or an earlier clause has bound a variable. The step
  looks the value up in an [arrangement](#arrangements).

The last two differ in how often the step can run. Until a clause
binds a variable, only the single starting binding reaches the step,
so a constant is found by one scan. Once a variable is bound, the step
can run once for each of many bindings, and an index pays for itself.
A value that arrives as an `:in` input is looked up in an arrangement
even in the first clause, so that
[live queries](live-cost.md#shared-arrangements) which differ only in
that input can share one arrangement.

```clojure
;; In the first three queries the value is known and the entity is not.
(access-paths staff '[:find ?e :where [?e :manager 101]])
;; => [:reverse]

(access-paths staff '[:find ?e :where [?e :dept :engineering]])
;; => [:literal]

(access-paths staff '[:find ?e :in $ ?dept :where [?e :dept ?dept]] :sales)
;; => [:arranged]

(def engineers
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(access-paths staff engineers)
;; => [:literal :entity :expression :entity]
```

`:manager` is a reference, and every reference has a reverse index.
`:dept` has none, so a constant department in the first clause is
`:literal`, and a department that arrives as an input is `:arranged`.
In `engineers`, `?e` is bound when the salary and name patterns run,
so both are `:entity`.

The access path is what a step does when the query runs
[step by step](execution.md#bindings). For the clauses at the start of
`:where`, `d/q` often
[reads the columns directly](execution-scans.md#strategies) instead.
The execution reference has
[the access path of every kind of step](execution-reference.md#access-path-table)
in one table.

## An arrangement is an index a query builds for itself { #arrangements }

An **arrangement** is an index that a query builds when a step has to
find rows by something other than entity ID and no reverse index
exists. That is the case for a value lookup on an attribute without a
reverse index, and for a lookup by some of its columns into a view
made by `d/materialise`. The arrangement maps each combination of the
known columns to the set of rows that have it. For an attribute, that
is each value to its `[entity value]` rows, the information a reverse
index would hold.

A fresh query builds an arrangement while it runs and discards it when
`d/q` returns. Building it reads every row of the source, however few
of them the query goes on to use, so on an attribute `d/q` rarely
builds one. It does one of two things in its place.

* For a single binding, one scan of the V column for that value does
  the job.
* For several, it notes the values that the bindings ask for and reads
  the column once, keeping the IDs of the rows that hold one of them.
  Each binding then takes the IDs for its value, and the joined
  bindings are produced one at a time, so the join holds no more than
  the column however many bindings come out of it.

It builds the arrangement only when more bindings arrive than the
attribute has rows, or when the pattern is negated. To choose, the
step counts the bindings that reach it, so it collects them before it
goes on, as an [`or` step](execution.md#bindings) does.

For example, the query below finds everyone in Bob's department. The
first step reads the department of entity `102`. The second has a
value and no entity, on an attribute without a reverse index.

```clojure
(def colleagues '[:find ?e :where [102 :dept ?d] [?e :dept ?d]])

(access-paths staff colleagues) ;; => [:entity :arranged]
(d/q colleagues staff)          ;; => #{[101] [102]}
```

One binding reaches the second step, so `d/q` scans the `:dept` column
once for `:engineering` and builds nothing.

## The direction of a join decides its cost { #joins }

A join between two entities is a step like any other, and its cost
depends on which end of the link is already bound. Going from a
reference to the entity it names is a lookup by entity ID, the
`:entity` access path. Going the other way, from an entity to the
entities that refer to it, is a lookup by value. On a reference that
is `:reverse`, because every `:ref` attribute has a reverse index.

For example, the first query below finds the name of Nora's manager,
and the second finds everyone who reports to an engineer.

```clojure
;; From a reference to the entity it names.
(def manager-of
  '[:find ?name :where [103 :manager ?boss] [?boss :name ?name]])

;; From an entity to the entities that refer to it.
(def reports
  '[:find ?e :where [?boss :dept :engineering] [?e :manager ?boss]])

(access-paths org manager-of) ;; => [:entity :entity]
(d/q manager-of org)          ;; => #{["Bob"]}

(access-paths org reports)    ;; => [:literal :reverse]
(d/q reports org)             ;; => #{[102] [103]}
```

`manager-of` reads Nora's `:manager` by ID, which gives `102`, and
then reads the name of `102` by ID. `reports` starts from the two
engineers and looks each of them up in the reverse index on
`:manager`.

A join through a value that has no reverse index, as in the
`colleagues` query, costs each fresh query a pass over the whole
column. A [reverse index](reverse-indexes.md#when-to-add) on the joined
attribute avoids that, and so does a
[view](measurements.md#when-a-view-pays-off).

Run step by step, a query can also produce many intermediate bindings
before it returns a small result, because each step extends every
binding it is given and no step looks ahead. A pattern with no known
position is the worst case. It is a `:scan` step that pairs every
binding with every row of its table. The comparison with DataScript
[times nine joins between people](datascript-benchmarks.md#joins-between-entities).
