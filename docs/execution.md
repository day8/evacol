# How a query runs: steps in the written order, and a plan that is kept

`d/q` answers a query in two parts. It first **compiles** the query:
each clause of `:where` becomes a **step**, in the order the clauses
are written. It then runs the steps and returns what `:find` asks for.
The steps, with what `:find` makes of what leaves the last of them,
are the **plan** of the query, and `d/q` keeps the plan of a query it
has compiled.

No planner estimates costs or chooses an order for the steps. They
keep the written order, so the order in which a query is written
decides how much work it does.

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

## One step for each clause, in the order written { #clause-order }

Compiling a query turns each clause of `:where` into one step and
keeps the steps in the order of the clauses. A pattern becomes a step
that reads the facts of its attribute. A predicate or an arithmetic
expression becomes a step that computes from values already found.

Three things add to that. An [`or`](query-or.md#or) is one step, and
it holds a list of steps for each of its branches, compiled in the
same way from what is bound where the `or` stands. A
[collection or relation input](query-inputs.md#collection-inputs) is
an **input step**, which joins the rows of the input. It stands just
before the first clause that names one of its variables, so that the
clause finds them bound. The exception is a pattern that can find its
value by entity ID without the input: the input step follows that
pattern and tests the value it found. A call to a
[rule](query-rules.md#rules) is no step. It is replaced by the clauses
of the rule before any step is made.

`d/q` does not show its steps. A [materialised view](views.md)
compiles its query with the same compiler, into the same steps, and
[`d/explain`](explain.md#step-keys) describes each step of a view as a
map. Its `:kind` is `:pattern`, `:expression`, `:or` or `:input`. A
predicate is an expression, and a `get-else` is described as an `or`.
The function below registers a query as a view in a database value
that is thrown away, and returns the kind of each step.

```clojure
;; The kind of each step of a query, as d/explain describes a view of it.
(defn step-kinds [db query & inputs]
  (let [probe (apply d/materialise db :probe query inputs)]
    (mapv :kind (:steps (d/explain probe :probe)))))

;; Four clauses: a pattern, a pattern, a predicate and a pattern.
(def engineers
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(d/q engineers staff)        ;; => #{[101 "Maya"]}
(step-kinds staff engineers) ;; => [:pattern :pattern :expression :pattern]

;; A pattern, and an or with two branches.
(step-kinds staff '[:find ?e :where [?e :dept :sales]
                    (or [?e :salary 95000] [?e :salary 105000])])
;; => [:pattern :or]

;; A collection input, whose variable the first clause names.
(step-kinds staff '[:find ?e :in $ [?dept ...] :where [?e :dept ?dept]]
            [:sales :legal])
;; => [:input :pattern]

;; Here ?e is bound before the clause that names ?dept.
(step-kinds org '[:find ?name :in $ [?dept ...]
                  :where [?e :manager 101] [?e :dept ?dept] [?e :name ?name]]
            [:sales :legal])
;; => [:pattern :pattern :input :pattern]
```

`engineers` has four clauses and four steps, and the `or` is one step
whatever its branches hold. The collection of departments is a step
before the pattern that names `?dept`. In the last query `?e` is bound
when that pattern runs, so the input step follows it as a test.

## A binding passes through the steps { #bindings }

A **binding** holds one value for each variable that is bound so far.
It is what the query lessons call a
[match](query-patterns.md#patterns), as it stands at one step. On
these pages the word never means an entry of `:in`, which
[Inputs](query-inputs.md#inputs) also calls a binding.

A query that is **run step by step** passes bindings through its steps
one after another. It starts with a single binding, which holds the
scalar and tuple inputs of `:in` if the query has any, and each kind
of step does one thing to the bindings that reach it.

* A pattern step extends each binding with every row that matches it,
  and drops a binding that matches none. A negated pattern keeps a
  binding only when no row matches.
* A predicate keeps a binding when its test holds, and an arithmetic
  expression adds one variable to each binding.
* An input step extends each binding with every row of its collection,
  or, when its variables are already bound, keeps the bindings whose
  values are among those rows.
* An `or` step gives the same bindings to every branch and passes on
  what each branch produces.
* A [`get-else`](query-absence.md#get-else) step reads its attribute
  by entity ID for each binding and adds the value it finds, or the
  default. It drops no binding.

After the last step, `:find` turns the bindings into rows, and the
result set holds each distinct row once.

The bindings that leave a step are the matches of the clauses up to
it, so a query made of those clauses alone returns them. For example,
the three queries below hold the first clause of `engineers`, the
first two and the first three.

```clojure
;; The first clause of engineers.
(d/q '[:find ?e :where [?e :dept :engineering]] staff)
;; => #{[101] [102]}

;; The first two clauses.
(d/q '[:find ?e ?pay :where [?e :dept :engineering] [?e :salary ?pay]] staff)
;; => #{[101 120000] [102 95000]}

;; The first three clauses.
(d/q '[:find ?e ?pay
       :where [?e :dept :engineering] [?e :salary ?pay] [(>= ?pay 100000)]]
     staff)
;; => #{[101 120000]}
```

Run step by step, the department step of `engineers` finds Maya and
Bob, the salary step reads a salary for each of them, the predicate
drops Bob and the name step runs for Maya alone.

The bindings move through the steps one at a time. A step hands each
binding on as it makes it, and the step after it takes that binding
before the next one is made, so a query keeps no collection of
bindings between two steps. Its time therefore grows in proportion to
the bindings that pass through its steps, and its memory in proportion
to the rows that reach the end. Two kinds of step do collect the
bindings that reach them before they go on: an `or` step, because
every branch reads them, and a step that reads an
[arrangement](execution-paths.md#arrangements).

`d/q` does not run every step of every query in this way. Where the
clauses at the start of `:where` only test one entity, it
[answers them from their columns](execution-scans.md#strategies)
before it makes a binding, and it may read those columns in another
order than the written one. That changes the work and never the
result, which is always the result of running the steps.
`d/explain` describes the steps, and not what `d/q` does in their
place.

## The written order decides the work { #order-costs }

The order of the clauses matters in three ways.

* It fixes which variables are bound when each step runs, and a
  pattern step finds its rows by what is bound:
  [by entity ID, by value or by reading the whole table](execution-paths.md#access-paths).
* It fixes how many bindings reach each step, so a clause that few
  entities satisfy belongs before a clause that many satisfy.
* A predicate written directly after the pattern that binds its
  variable can be
  [applied to the column](execution-scans.md#strategies), before any
  binding is built.

[Clause order](queries.md#clause-order) lists what must be bound
before each kind of clause.

For example, both queries below name the employees who report to an
engineer. The last two lines count the bindings that leave the first
step of each.

```clojure
;; The engineers first, then the employees who report to them.
(def boss-first
  '[:find ?name
    :where [?boss :dept :engineering] [?e :manager ?boss] [?e :name ?name]])

;; Every employee first, then the manager, then the manager's department.
(def name-first
  '[:find ?name
    :where [?e :name ?name] [?e :manager ?boss] [?boss :dept :engineering]])

(d/q boss-first org) ;; => #{["Bob"] ["Nora"]}
(d/q name-first org) ;; => #{["Bob"] ["Nora"]}

;; The bindings that leave the first step of boss-first, and of name-first.
(count (d/q '[:find ?boss :where [?boss :dept :engineering]] org)) ;; => 2
(count (d/q '[:find ?e ?name :where [?e :name ?name]] org))        ;; => 3
```

The results are equal and the work is not. `boss-first` passes one
binding for each engineer to its second step. `name-first` passes one
for each employee, and its second step drops Maya, who has no manager.
In a database of many employees and few engineers, the second order
carries a binding for every employee through its first two steps.

## The plan is compiled once and reused { #plan-reuse }

`d/q` gives the plan it kept the inputs of each call, so a query is
compiled once and not once for each call. This works because the steps
do not depend on the value of an input. They depend on which variables
the inputs bind, and `:in` says that. The values go in when the steps
run: a scalar or a tuple goes into the binding that every match starts
from, and a collection or a relation fills its input step. Each call
reads and checks its inputs as the first call did, so an input that is
refused is refused in the same words whichever call brings it. A plan
holds no facts and no result, so reusing it never changes a result.

`d/q` finds the plan it kept in one of two ways. A query vector that
the program holds, in a `def` for example, finds its plan by being the
same object. A vector that is built anew for each call, as a quoted
query inside a function is, finds its plan by its value, at the cost
of two walks of the query, a small part of what compiling it costs.
`d/q` keeps the plan of such a query the second time it compiles it,
so a query that is built once and never seen again leaves no plan
behind.

For example, the first expression below holds its vector and compiles
the query once. The second builds its vector anew for each call and
compiles it twice: for the first call and for the second, whose plan
the third call finds. The results show that a plan made for one call
answers another. How often the query was compiled is stated and cannot
be printed.

```clojure
;; The program holds this vector, so the query is compiled once.
(def name-of '[:find ?name . :in $ ?e :where [?e :name ?name]])

(mapv #(d/q name-of staff %) [101 102 103])
;; => ["Maya" "Bob" "Nora"]

;; This vector is built anew for each of the three calls.
(mapv #(d/q '[:find ?n . :in $ ?who :where [?who :name ?n]] staff %) [101 102 103])
;; => ["Maya" "Bob" "Nora"]
```

A value that changes from call to call therefore belongs in `:in` and
not in the text of the query. `[:find ?name :where [102 :name ?name]]`
with the ID put in is a new query for each ID, and each one is
compiled. The execution reference lists
[every call that compiles its query again](execution-reference.md#compile-again)
and [how long a plan is kept](execution-reference.md#what-is-kept).
