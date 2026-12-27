---
title: 'Datalog queries: the clauses, inputs and limits Dataflow supports'
description: The clauses, inputs and predicates that Dataflow’s subset of Datalog supports, and what it omits.
---

A Dataflow **query** is a vector of plain data with up to four
sections. `:find` names what to return, `:where` lists the clauses
that must hold, `:in` names the inputs and `:with` changes how
aggregates count. A **clause** is one entry of `:where`. There are
five kinds: a pattern, a predicate, an arithmetic expression, a
negation and a view clause.

The language is a subset of the Datalog that DataScript and Datomic
accept. It covers patterns over declared attributes, joins, scalar
inputs, comparison predicates, arithmetic, three text predicates, the
negation of one pattern and six aggregates. It has no attribute
variables, no disjunction, no rules and no result shape other than a
set of rows. [What the language omits](#limits) gives the full list.

[EAV and Datalog](/re-frame2-dataflow/eav/) explains the ideas these forms rest on:
what a pattern matches, how a shared variable joins two patterns and
what a predicate tests.

The examples use the three employees of the staff table. `:manager`
is a [reference](/re-frame2-dataflow/eav/#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[re-frame2.dataflow :as d])

(def db
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000 :manager 102}])))
```

## A query is a vector with up to four sections { #query-shape }

Each section starts with its keyword and runs to the next keyword, or
to the end of the vector.

| Section | Holds | Required |
| --- | --- | --- |
| `:find` | One **term** for each column of the result. A term is a variable or an [aggregate](/re-frame2-dataflow/aggregates/) such as `(sum ?pay)`. | Yes |
| `:with` | Variables that keep rows apart for the aggregates and are not returned. See [`:with`](/re-frame2-dataflow/aggregates/#with). | No |
| `:in` | `$` for the database, then one variable for each [input](#inputs). | No |
| `:where` | One or more clauses. | Yes |

The sections are conventionally written in the order shown. Each may
appear once. A second `:find`, a keyword other than these four, or a
query written as a list in place of a vector is rejected.

`(d/q query db & inputs)` runs a query. It takes the query, a
[database](/re-frame2-dataflow/values/#database-values) and one further argument for
each input that `:in` names. It returns a set of rows. The quote in
front of the vector
[passes it to `d/q` as data](/re-frame2-dataflow/eav/#in-clojurescript).

For example, the query below has the two required sections and a
single clause.

```clojure
(d/q '[:find ?name :where [?e :name ?name]] db)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

`d/q` computes its answer from the database it is given and keeps
nothing afterwards. `d/materialise` and a live query accept the same
query vector and keep its result current. The three are compared under
[choosing between `d/q`, a view and a live query](/re-frame2-dataflow/views/#choosing).

A query contains no code. Its operators are symbols that the engine
looks up in a fixed table, and the table holds only the operators on
this page and the six aggregate functions. Nothing in a query is
evaluated as a function.

`:where` holds clauses of these kinds.

| Clause | Example | What it does |
| --- | --- | --- |
| [Pattern](#patterns) | `[?e :salary ?pay]` | Matches the facts of one attribute and binds variables. |
| [Predicate](#predicates) | `[(>= ?pay 100000)]` | Keeps a match when a test of two bound values holds. |
| [Arithmetic expression](#arithmetic) | `[(/ ?pay 12) ?monthly]` | Computes a number and binds it to a new variable. |
| [Negation](#negation) | `(not [?e :dept :sales])` | Keeps a match when no fact fits the pattern. |
| [View clause](#view-clauses) | `[(:view :eligible) ?e ?name]` | Matches the rows of a materialised view. |

## A pattern has three positions and a declared attribute { #patterns }

A [pattern](/re-frame2-dataflow/eav/#patterns) is a vector with exactly three positions:
entity, attribute and value. The attribute must be a keyword that the
[schema](/re-frame2-dataflow/values/#schema) declares. The entity and the value can each
be a constant, a variable or the wildcard `_`.

| In the entity or value position | A fact matches when | Binds |
| --- | --- | --- |
| A constant, such as `102`, `"Bob"` or `:sales` | It has exactly that entity or value. | Nothing |
| A variable that is already bound | It agrees with the variable's value. This is a [join](/re-frame2-dataflow/eav/#joins). | Nothing |
| A variable that is not yet bound | Always. | The variable, to that part of the fact |
| The wildcard `_` | Always. | Nothing |

A variable is already bound when `:in` names it or an earlier clause
has bound it.

The first query below has a constant entity and the second a constant
value. In the third, `?e` is unbound in the first pattern and bound in
the second, so the second pattern reads the name of each engineer the
first one found.

```clojure
(d/q '[:find ?pay :where [102 :salary ?pay]] db) ;; => #{[95000]}
(d/q '[:find ?e :where [?e :dept :sales]] db)    ;; => #{[103]}

(d/q '[:find ?e ?name :where [?e :dept :engineering] [?e :name ?name]] db)
;; => #{[101 "Maya"] [102 "Bob"]}
```

The wildcard asks only that a fact exists. The query below returns
every employee who has a manager, whoever the manager is. Maya has no
`:manager` fact and is absent. Each `_` stands alone, so two wildcards
in one query are unrelated.

```clojure
(d/q '[:find ?e :where [?e :manager _]] db) ;; => #{[102] [103]}
```

An attribute that the schema does not declare is an error. It is not
treated as an attribute with no facts.

```clojure
(try
  (d/q '[:find ?e :where [?e :age ?years]] db)
  (catch :default error (ex-message error)))
;; => "Expected [entity known-attribute value]"
```

The same error rejects an **attribute variable**, a variable in the
attribute position such as `[?e ?a "Bob"]`. It also rejects a pattern
with two positions or four. The short form `[?e :name]` is written
`[?e :name _]`.

A [derived attribute](/re-frame2-dataflow/derive/#derive) is declared by the call
that creates it, and a pattern can match it like any other attribute.

`nil` cannot appear in a pattern. An entity without a value for an
attribute [has no fact for it](/re-frame2-dataflow/values/#missing-values), and
[negation](#negation) is the way to ask for such entities.

## `:in` names the database and the scalar inputs { #inputs }

`:in` declares the query's parameters. Its first entry is `$`, which
stands for the database. Every further entry is a variable, and `d/q`
takes one extra argument for each, in the same order. An input
variable is bound before the first clause runs, so any clause can use
it.

An input is a **scalar**: one value bound to one variable. It can
stand wherever a bound variable can, including the entity or value
position of a pattern and either side of a predicate.

The query below takes a department and a salary threshold. `?dept`
stands in the value position of a pattern and `?minimum` is an operand
of a predicate.

```clojure
(def paid-in
  '[:find ?name
    :in $ ?dept ?minimum
    :where
    [?e :dept ?dept]
    [?e :salary ?pay]
    [(>= ?pay ?minimum)]
    [?e :name ?name]])

(d/q paid-in db :engineering 100000) ;; => #{["Maya"]}
(d/q paid-in db :sales 100000)       ;; => #{["Nora"]}
(d/q paid-in db :sales 110000)       ;; => #{}

(d/q '[:find ?name :in $ ?e :where [?e :name ?name]] db 102)
;; => #{["Bob"]}
```

The same query vector serves every set of arguments. The last query
passes an entity ID as its input.

The arguments must match `:in` exactly.

* The number of arguments equals the number of input variables. One
  too few or one too many is an error.
* A variable is listed in `:in` once.
* No argument is `nil`.
* Each argument is a plain immutable value: a finite number, a string,
  a keyword, a boolean, a symbol or a UUID, or a ClojureScript vector,
  list, set or map of those. `NaN`, an infinity, a JavaScript array
  and a JavaScript object are rejected.
* A query without `:in` takes no arguments after the database.

The call below leaves out the second argument.

```clojure
(try
  (d/q paid-in db :sales)
  (catch :default error (ex-message error)))
;; => "Expected :find, :where and matching scalar :in arguments"
```

`d/materialise` takes inputs in the same way and fixes them for the
life of the [view](/re-frame2-dataflow/views/#materialise).

## A predicate tests two bound values { #predicates }

A [predicate](/re-frame2-dataflow/eav/#predicates) is written `[(op x y)]`: a vector
holding one list, which holds an operator and exactly two operands.
Each operand is a constant or a variable that is already bound. The
predicate keeps a match when the test holds and rejects it otherwise.
It binds nothing.

| Operator | The test holds when | Operands |
| --- | --- | --- |
| `=` | The two are equal. | Any values |
| `not=` | The two differ. | Any values |
| `<`, `<=` | The first is less than the second, or at most equal to it. | Numbers only |
| `>`, `>=` | The first is greater than the second, or at least equal to it. | Numbers only |

The query below compares a bound variable with a constant.

```clojure
(d/q '[:find ?name
       :where [?e :salary ?pay] [(< ?pay 100000)] [?e :name ?name]]
     db)
;; => #{["Bob"]}
```

Both operands can be variables. The next query pairs employees who
share a department. Its two patterns pair every employee with everyone
in the same department, themselves included. `[(not= ?a ?b)]` rejects
the pairs in which both IDs are the same. Maya and Bob remain, once in
each order. Nora is alone in Sales.

```clojure
(d/q '[:find ?a ?b
       :where [?a :dept ?dept] [?b :dept ?dept] [(not= ?a ?b)]]
     db)
;; => #{[101 102] [102 101]}
```

The four ordered operators accept numbers and nothing else. They do
not put strings or keywords in alphabetical order. An operand of
another type throws when the predicate meets it.

```clojure
(try
  (d/q '[:find ?e :where [?e :name ?name] [(< ?name "C")]] db)
  (catch :default error (ex-message error)))
;; => "Expected numeric operands"
```

A test for equality with a constant needs no predicate. The constant
can be written in the pattern, so `[?e :dept :sales]` does the work of
`[?e :dept ?dept] [(= ?dept :sales)]`.

## An arithmetic expression binds a new variable { #arithmetic }

An arithmetic **expression** is written `[(op x y) ?result]`. It
applies `+`, `-`, `*` or `/` to two numbers and binds the answer to
the variable after the list. That variable must be new: neither `:in`
nor an earlier clause may have bound it. The operands follow the rule
for a predicate. Each is a constant or a variable that is already
bound, and both must be numbers.

The query below divides each salary by twelve.

```clojure
(d/q '[:find ?name ?monthly
       :where [?e :name ?name] [?e :salary ?pay] [(/ ?pay 12) ?monthly]]
     db)
;; => #{["Maya" 10000] ["Bob" 7916.666666666667] ["Nora" 8750]}
```

The arithmetic is JavaScript's. `/` is floating-point division, so
Bob's 95000 divided by 12 is `7916.666666666667`. It is neither a
ratio nor a truncated integer.

Once bound, the result is an ordinary variable. `:find` can return it,
a later predicate can test it and a later expression can take it as an
operand. An expression has two operands, and an operand written as a
call [is not evaluated](#limits), so a longer calculation is a
sequence of expressions. The query below adds 10000 to each salary,
then keeps the employees whose new salary reaches 110000.

```clojure
(d/q '[:find ?name ?raised
       :where
       [?e :salary ?pay]
       [(+ ?pay 10000) ?raised]
       [(>= ?raised 110000)]
       [?e :name ?name]]
     db)
;; => #{["Maya" 130000] ["Nora" 115000]}
```

The result must be a finite number. Division by zero throws, and so
does a result too large for a JavaScript number.

```clojure
(try
  (d/q '[:find ?share :where [?e :salary ?pay] [(/ ?pay 0) ?share]] db)
  (catch :default error (ex-message error)))
;; => "Non-finite arithmetic result"
```

## A text predicate tests one string against another { #text-predicates }

Three predicates work on strings. They have the form of any other
predicate, with the string under test first and the text to look for
second.

| Predicate | The test holds when |
| --- | --- |
| `[(starts-with? ?s ?part)]` | `?s` begins with `?part`. |
| `[(ends-with? ?s ?part)]` | `?s` ends with `?part`. |
| `[(includes? ?s ?part)]` | `?part` occurs somewhere in `?s`. |

Matching is literal and case-sensitive, and it compares JavaScript
UTF-16 code units. An empty search string matches every string. There
is no regular expression syntax, no locale conversion and no Unicode
normalisation.

The first three queries below apply one predicate each to the
employees' names. The last two show the rules about case and the empty
string.

```clojure
(d/q '[:find ?name :where [?e :name ?name] [(starts-with? ?name "Bo")]] db)
;; => #{["Bob"]}
(d/q '[:find ?name :where [?e :name ?name] [(ends-with? ?name "a")]] db)
;; => #{["Maya"] ["Nora"]}
(d/q '[:find ?name :where [?e :name ?name] [(includes? ?name "o")]] db)
;; => #{["Bob"] ["Nora"]}

(d/q '[:find ?name :where [?e :name ?name] [(starts-with? ?name "bo")]] db)
;; => #{}
(d/q '[:find ?name :where [?e :name ?name] [(includes? ?name "")]] db)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

The fourth query finds nothing because `"bo"` and `"Bo"` differ in
case. The fifth matches every name because its search string is empty.

Either operand can be a constant, an input or any other bound
variable. The query below takes the prefix as an input.

```clojure
(def by-name
  '[:find ?e ?name
    :in $ ?prefix
    :where [?e :name ?name]
           [(starts-with? ?name ?prefix)]])

(d/q by-name db "Bo") ;; => #{[102 "Bob"]}
(d/q by-name db "M")  ;; => #{[101 "Maya"]}
```

Both operands must be strings. A number, a keyword or any other value
throws “Expected two strings”. A match on the whole string needs no
predicate, because the pattern `[?e :name "Bob"]` already states it.

Where the predicate stands affects how a fresh query evaluates it.
Placed directly after the pattern that binds the string, it can be
applied to [each distinct string of a block](/re-frame2-dataflow/execution/#dictionary-scans)
once.

## `(not […])` keeps a match when no fact fits { #negation }

A **negation** is a list holding the symbol `not` and one pattern,
such as `(not [?e :manager _])`. It keeps a match when the database
has no fact that fits the pattern, and rejects the match when at least
one fact does. It binds nothing.

Every variable in the negated pattern must already be bound, by `:in`
or by an earlier clause. The wildcard `_` is allowed and means “any
entity” or “any value”. A negation therefore tests matches that other
clauses produced. It cannot produce matches of its own.

The first query below returns the employees with no `:manager` fact.
The second returns those with no fact saying they work in Sales.

```clojure
(d/q '[:find ?name :where [?e :name ?name] (not [?e :manager _])] db)
;; => #{["Maya"]}
(d/q '[:find ?name :where [?e :name ?name] (not [?e :dept :sales])] db)
;; => #{["Maya"] ["Bob"]}
```

A variable that nothing else binds makes the query an error. In the
query below `?boss` appears only inside the negation. With `_` in its
place the query is the first one above.

```clojure
(try
  (d/q '[:find ?name :where [?e :name ?name] (not [?e :manager ?boss])] db)
  (catch :default error (ex-message error)))
;; => "Negation requires bound variables or wildcards. Nil is not a fact."
```

A negation holds one pattern or one [view clause](#view-clauses).
A query can list several negations, and a match must pass every one.
There is no form that negates several clauses as a group.
A [view maintains a negation](/re-frame2-dataflow/differential/#negation) as it does
any other clause.

## A view clause matches the rows of a view { #view-clauses }

A view clause such as `[(:view :eligible) ?e ?name]` matches the rows
of a [materialised view](/re-frame2-dataflow/views/#composing-views) where a pattern
matches the facts of an attribute. The view must already exist in the
database being queried, and the clause gives one constant, variable or
`_` for each column of the view.

## The result is a set of rows { #results }

`d/q` returns a ClojureScript set. Each element is a **row**: a vector
with one entry for each `:find` term, in the order the terms are
written. Every variable in `:find` must be bound by `:where` or by
`:in`, or the query is rejected with “Invalid :find term or unbound
variable”.

Four consequences follow from the result being a set of vectors.

* **No match gives the empty set.** The result is `#{}`, never `nil`.
* **Each distinct row appears once.** Matches that agree on every
  `:find` term produce one row, so
  [leaving a variable out of `:find` can return fewer rows](/re-frame2-dataflow/eav/#many-values).
* **The rows have no order.** A printed result may list them in any
  order.
* **The shape never varies.** A query for a single value still returns
  a set holding one row with one entry.

```clojure
(d/q '[:find ?pay ?name :where [?e :name ?name] [?e :salary ?pay]] db)
;; => #{[120000 "Maya"] [95000 "Bob"] [105000 "Nora"]}

(d/q '[:find ?dept :where [?e :dept ?dept]] db)
;; => #{[:engineering] [:sales]}

(d/q '[:find ?e :where [?e :dept :legal]] db) ;; => #{}

(ffirst (d/q '[:find ?pay :where [102 :salary ?pay]] db)) ;; => 95000
```

The first result has its columns in `:find` order, salary first. The
second has two rows for three employees, because Maya and Bob give the
same row. The third matches nothing. The last line takes the single
value out of a one-row, one-column result with `ffirst`.

A term that is an aggregate changes what a row stands for. The result
then has one row for each group of matches.

## A clause can use only what earlier clauses bound { #clause-order }

The binding rules follow the order in which the clauses are written.
A variable is bound from the clause that first binds it onwards: an
input from the start, a pattern variable from its pattern and the
result of an expression from that expression.

Each kind of clause has its own requirement.

| Clause | Must already be bound | Binds |
| --- | --- | --- |
| Pattern | Nothing | Each of its variables that is not yet bound |
| View clause | Nothing | Each of its variables that is not yet bound |
| Predicate | Every variable among its operands | Nothing |
| Arithmetic expression | Every variable among its operands. Its result must not be bound. | Its result |
| Negation | Every variable in its pattern | Nothing |

`:find` and `:with` may name only variables that are bound by the end
of `:where`.

These rules are checked when the query is compiled, before any fact is
read. The type of an operand is checked later, when a match reaches
the clause. The query below puts its predicate first, where `?pay` is
not yet bound. With the predicate after the `:salary` pattern, the
same clauses are accepted.

```clojure
(try
  (d/q '[:find ?name
         :where [(>= ?pay 100000)] [?e :salary ?pay] [?e :name ?name]]
       db)
  (catch :default error (ex-message error)))
;; => "Expected a binary predicate or an arithmetic expression with a fresh output"
```

The written order also decides how much work a query does, as
[How a query runs](/re-frame2-dataflow/execution/#clause-order) describes. `d/q` can
read the columns in another order, as in
[late materialisation](/re-frame2-dataflow/execution/#late-materialisation), and a
result never depends on that reordering.

## What the language omits { #limits }

The language leaves out the forms below. All but the last belong to
Datalog as DataScript or Datomic define it. An unsupported section,
`:find` term, input form or clause form is rejected with an error.
[Differences from DataScript](/re-frame2-dataflow/datascript/#queries) covers moving
existing queries across.

A constant is not interpreted. A list or a vector written as an
operand, as an entity or as an input is plain data, and the query is
accepted. A nested call is not evaluated. `[(= ?pay (* 12 10000))]`
compares each salary with a list and matches nothing, and in an
arithmetic expression the list throws “Expected numeric operands”
when a match reaches it. A lookup ref such as `[:name "Bob"]`, in the
entity position or passed as an input, is not resolved and matches
nothing.

```clojure
(d/q '[:find ?e :where [?e :salary ?pay] [(= ?pay (* 12 10000))]] db)
;; => #{}
(d/q '[:find ?pay :where [[:name "Bob"] :salary ?pay]] db) ;; => #{}
```

In `:where`:

* **Attribute variables.** The attribute of a pattern is always a
  declared keyword. `[?e ?a ?v]`, which would search every attribute,
  is rejected.
* **Patterns of other lengths.** A pattern has three positions. The
  two-position form `[?e :name]` and a pattern that begins with a
  database, `[$ ?e :name ?n]`, are rejected.
* **Disjunction.** There is no `or` and no `or-join`. A match must
  satisfy every clause.
* **Negation of several clauses.** `(not …)` holds one pattern or one
  view clause. There is no `not-join` and no `not` around a group of
  clauses.
* **Rules and recursion.** A query cannot define or call a rule, so it
  cannot recurse. The one recursive computation is the
  [transitive closure](/re-frame2-dataflow/recursion/#closure) of a reference attribute,
  which `d/closure` maintains as an attribute that a pattern can
  match.
* **Functions.** A predicate or an expression uses one of the
  operators on this page, with two operands. A query cannot call a
  ClojureScript function or any other built-in.

In `:in`:

* **More than one database.** `:in` names one database, `$`.
* **Collection, tuple and relation inputs.** Each input binds one
  variable to one value. The binding forms `[?x ...]`, `[?x ?y]` and
  `[[?x ?y]]` are rejected, and so is the rules input `%`.

In `:find`:

* **Other result shapes.** The result is always a set of rows. The
  scalar form `?x .`, the collection form `[?x ...]`, the tuple form
  `[?x ?y]` and map results with `:keys` are rejected.
* **Pull expressions.** `:find` cannot hold `(pull ?e […])`. A query
  returns entity IDs, and [`d/pull-many`](/re-frame2-dataflow/pull/#pull-many) reads the
  attributes of those IDs.
* **Other aggregates.** There are
  [six aggregate functions](/re-frame2-dataflow/aggregates/#aggregate-functions) and no
  way to add one.
* **Ordering and limits.** No section sorts the rows or returns only
  some of them. The result is a set, and the caller sorts or truncates
  it.
