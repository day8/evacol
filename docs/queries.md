# Datalog queries: the clauses, inputs and limits EvaCol supports

An EvaCol **query** is a vector of plain data with up to eight
sections. `:find` names what to return, `:where` lists the clauses
that must hold, `:in` names the inputs, `:with` changes how
aggregates count and `:keys` names the positions of a row.
`:order-by`, `:limit` and `:offset` put the rows in an order and
return some of them. A **clause** is one entry of `:where`. There are
nine kinds: a pattern, a predicate, an arithmetic expression, an
optional value, a test for absence, a negation, a disjunction, a call
to a rule and a view clause.

The language is a subset of the Datalog that DataScript and Datomic
accept. It covers patterns over declared attributes, joins, inputs
that bind one value or many, comparison predicates, arithmetic, three
text predicates, a default for a value that is absent with `get-else`,
the test `missing?`, the negation of one pattern, disjunction with
`or` and `or-join`, rules that name a group of clauses, six
aggregates, a pull expression in `:find`, and the collection, tuple
and scalar forms of a result. Beyond that subset, a query can put its
rows in an order and return a window of them. It has no attribute
variables and no recursive rules.
[What the language omits](#limits) gives the full list.

[EAV and Datalog](eav.md) explains the ideas these forms rest on:
what a pattern matches, how a shared variable joins two patterns and
what a predicate tests.

The examples use the three employees of the staff table. `:manager`
is a [reference](eav.md#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000 :manager 102}])))
```

## A query is a vector with up to eight sections { #query-shape }

Each section starts with its keyword and runs to the next keyword, or
to the end of the vector.

| Section | Holds | Required |
| --- | --- | --- |
| `:find` | One **term** for each column of the result. A term is a variable, an [aggregate](aggregates.md) such as `(sum ?pay)` or a [pull expression](#pull-in-find) such as `(pull ?e [:name])`. The terms can be written in a [form](#find-forms) that returns a vector of values, one row or one value. | Yes |
| `:keys`, `:strs` or `:syms` | One name for each `:find` term. Each row is then [returned as a map](#return-maps). | No |
| `:with` | Variables that keep rows apart for the aggregates and are not returned. See [`:with`](aggregates.md#with). | No |
| `:in` | `$` for the database, then one binding for each [input](#inputs), and `%` for a set of [rules](#rules). | No |
| `:where` | One or more clauses. | Yes |
| `:order-by` | One or more [order terms](#order-terms), which put the rows in an order. | No |
| `:limit` | The largest number of rows to return. See [`:limit` and `:offset`](#limit-and-offset). | No |
| `:offset` | The number of rows to skip first. | No |

The sections are conventionally written in the order shown. Each may
appear once. A second `:find`, a keyword that is not in the table, or
a query written as a list in place of a vector is rejected.

`(d/q query db & inputs)` runs a query. It takes the query, a
[database](values.md#database-values) and one further argument for
each input that `:in` names. It returns a set of rows, or the
[form that `:find` asks for](#find-forms), and a vector in place of
the set when the query [asks for an order](#order-and-limit). The quote
in front of the vector
[passes it to `d/q` as data](eav.md#in-clojurescript).

For example, the query below has the two required sections and a
single clause.

```clojure
(d/q '[:find ?name :where [?e :name ?name]] db)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

`d/q` computes its answer from the database it is given and keeps
nothing afterwards. `d/materialise` and a live query accept the same
query vector and keep its result current. The three are compared under
[choosing between `d/q`, a view and a live query](views.md#choosing).

A query contains no code. Its operators are symbols that the engine
looks up in a fixed table, and the table holds only the operators on
this page, the six aggregate functions and `pull`. Nothing in a query is
evaluated as a function.

`:where` holds clauses of these kinds.

| Clause | Example | What it does |
| --- | --- | --- |
| [Pattern](#patterns) | `[?e :salary ?pay]` | Matches the facts of one attribute and binds variables. |
| [Predicate](#predicates) | `[(>= ?pay 100000)]` | Keeps a match when a test of two bound values holds. |
| [Arithmetic expression](#arithmetic) | `[(/ ?pay 12) ?monthly]` | Computes a number and binds it to a new variable. |
| [Optional value](#get-else) | `[(get-else $ ?e :manager 0) ?boss]` | Binds the value of an attribute, or a default where the entity has none. |
| [Test for absence](#missing) | `[(missing? $ ?e :manager)]` | Keeps a match when the entity has no value for the attribute. |
| [Negation](#negation) | `(not [?e :dept :sales])` | Keeps a match when no fact fits the pattern. |
| [Disjunction](#or) | `(or [?e :dept :sales] [?e :level 5])` | Keeps a match that satisfies any one of its branches. |
| [View clause](#view-clauses) | `[(:view :eligible) ?e ?name]` | Matches the rows of a materialised view. |

## A pattern has three positions and a declared attribute { #patterns }

A [pattern](eav.md#patterns) is a vector with exactly three positions:
entity, attribute and value. The attribute must be a keyword that the
[schema](values.md#schema) declares. The entity and the value can each
be a constant, a variable or the wildcard `_`.

| In the entity or value position | A fact matches when | Binds |
| --- | --- | --- |
| A constant, such as `102`, `"Bob"` or `:sales` | It has exactly that entity or value. | Nothing |
| A variable that is already bound | It agrees with the variable's value. This is a [join](eav.md#joins). | Nothing |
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

A [derived attribute](derive.md#derive) is declared by the call
that creates it, and a pattern can match it like any other attribute.

`nil` cannot appear in a pattern. An entity without a value for an
attribute [has no fact for it](values.md#missing-values), and
[negation](#negation) is the way to ask for such entities.

## `:in` names the database and the inputs { #inputs }

`:in` declares the query's parameters. Its first entry is `$`, which
stands for the database. Every further entry is a **binding**, and
`d/q` takes one extra argument for each, in the same order. An input
variable is bound before the clauses that use it, so any clause can
use it. The entry `%` is no binding: its argument is a set of
[rules](#rules).

A binding has one of four shapes. The shape says how the argument
supplies values to the variables.

| Binding | Its argument | What it binds |
| --- | --- | --- |
| `?x` | One value | `?x` to the value. This is a **scalar** input. |
| `[?x ...]` | A collection of values | `?x` to each element in turn |
| `[?x ?y]` | One tuple | `?x` to its first item and `?y` to its second |
| `[[?x ?y]]` | A collection of tuples | `?x` and `?y` together, to each tuple in turn |

An input variable can stand wherever a bound variable can, including
the entity or value position of a pattern and either side of a
predicate.

The query below takes two scalar inputs, a department and a salary
threshold. `?dept` stands in the value position of a pattern and
`?minimum` is an operand of a predicate.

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

### A collection input binds a variable to each element in turn { #collection-inputs }

A scalar input asks about one value. A **collection input** asks
about any of several: the people in any of these departments, or the
names behind these IDs. Its binding is a vector that holds the
variable and the symbol `...`, such as `[?dept ...]`, and its argument
is a collection. The variable takes each element in turn, and the
result is the union of what the query finds for each.

```clojure
(def in-depts
  '[:find ?name
    :in $ [?dept ...]
    :where [?e :dept ?dept] [?e :name ?name]])

(d/q in-depts db [:engineering :sales]) ;; => #{["Maya"] ["Bob"] ["Nora"]}
(d/q in-depts db [:sales :legal])       ;; => #{["Nora"]}

(d/q '[:find ?e ?name :in $ [?e ...] :where [?e :name ?name]] db [101 103 999])
;; => #{[101 "Maya"] [103 "Nora"]}
```

The second call names a department that nobody is in, and the last
names an ID that no entity has. An element that matches nothing adds
nothing.

Four rules cover the edges.

* **The collection is any ClojureScript collection or sequence.** A
  vector, a list and a set are accepted, and so is a sequence such as
  the result of `map`, `filter`, `keys` or `range`. A map is accepted
  too, and its elements are its `[key value]` entries. The argument is
  copied into a vector on each call, so a sequence has
  to end: an endless one never returns. `nil`, a string, a number, a
  keyword and a JavaScript array or object are not collections, and
  each is an error.
* **An empty collection gives an empty result.** No element means no
  match can start, whatever the clauses say.
* **A repeated element counts once.** The collection is read as a set,
  so `[:sales :sales]` is the same input as `[:sales]`, for the rows
  and for every [aggregate](aggregates.md).
* **Two collections give every combination.** With `[?dept ...]` and
  `[?minimum ...]` the query is asked about each department with each
  threshold.

The calls below show these rules in order: an argument that is not a
collection, a lazy sequence, an empty collection, a count over a
collection that repeats an element, and two collections.

```clojure
(try (d/q in-depts db :sales) (catch :default error (ex-message error)))
;; => "A collection input must be a collection or a sequence, such as a vector, a set or the result of map"

(d/q in-depts db (map identity [:sales])) ;; => #{["Nora"]}

(d/q in-depts db []) ;; => #{}

(d/q '[:find ?dept (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]
     db [:engineering :sales :engineering])
;; => #{[:engineering 2] [:sales 1]}

(d/q '[:find ?name ?minimum
       :in $ [?dept ...] [?minimum ...]
       :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)] [?e :name ?name]]
     db [:engineering :sales] [100000 110000])
;; => #{["Maya" 100000] ["Maya" 110000] ["Nora" 100000]}
```

Each element is bound as one value. A vector inside the collection
is a value like any other, and the query does not look inside it.

### A tuple and a relation bind several variables together { #tuple-and-relation-inputs }

A **tuple input** passes several values in one argument. Its binding
is a vector of variables, such as `[?dept ?minimum]`, and its argument
is a vector, a list or any other sequence. Each variable takes the
item in its own position. A `_` in the binding skips a position, items past the last
position are ignored, and an argument with too few items is an error.
Like a scalar, a tuple binds each variable once.

A **relation input** is a collection of such tuples. Its binding
wraps the tuple in a second vector, `[[?dept ?minimum]]`, and the
variables take the items of each tuple in turn. Two collection inputs
would pair every department with every threshold. A relation keeps
each department with its own threshold.

```clojure
(def paid-in-pair
  '[:find ?name
    :in $ [?dept ?minimum]
    :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)] [?e :name ?name]])

(d/q paid-in-pair db [:engineering 100000]) ;; => #{["Maya"]}

(def paid-in-any
  '[:find ?name
    :in $ [[?dept ?minimum]]
    :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)] [?e :name ?name]])

(d/q paid-in-any db [[:engineering 100000] [:sales 90000]]) ;; => #{["Maya"] ["Nora"]}
(d/q paid-in-any db {:engineering 90000 :sales 110000})     ;; => #{["Maya"] ["Bob"]}
```

The last call passes a map. Its entries are the tuples, so each key
is a department and each value is that department's threshold. The
rules for a collection input hold for a relation as well: no tuples
give no rows, and a repeated tuple counts once.

### The arguments must match `:in` exactly { #arguments }

* The number of arguments equals the number of bindings. One too few
  or one too many is an error.
* A variable is named in `:in` once, across all the bindings.
* No argument is `nil`, and none holds a `nil`.
* The argument of a scalar binding is a plain immutable value: a
  finite number, a string, a keyword, a boolean, a symbol or a UUID,
  or a ClojureScript vector, list, set or map of those. `NaN`, an
  infinity, a JavaScript array, a JavaScript object and a lazy
  sequence are rejected.
* The argument of a collection, tuple or relation binding is a
  collection or a sequence, and each of its elements is a plain
  immutable value by the same rule. A tuple inside a relation may be
  a sequence as well.
* A query without `:in` takes no arguments after the database.

The call below leaves out the second argument.

```clojure
(try
  (d/q paid-in db :sales)
  (catch :default error (ex-message error)))
;; => "Expected :find, :where and one argument for each :in binding"
```

`d/materialise` takes inputs in the same way and fixes them for the
life of the [view](views.md#materialise).

## A predicate tests two bound values { #predicates }

A [predicate](eav.md#predicates) is written `[(op x y)]`: a vector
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
applied to [each distinct string of a block](execution.md#dictionary-scans)
once.

## `get-else` binds a value, or a default where there is none { #get-else }

A pattern drops a match when the entity has no fact for its
attribute. `[?e :manager ?boss]` matches Bob and Nora and says nothing
about Maya, who has no manager. An **optional value** keeps such a
match. The clause `[(get-else $ ?e :manager 0) ?boss]` binds `?boss`
to the entity's manager where it has one, and to the default `0`
where it has none.

The call has four operands, in this order.

| Operand | Holds |
| --- | --- |
| `$` | The database. It is always written. |
| Entity | A variable that an earlier clause or `:in` bound, or an entity ID. |
| Attribute | A declared attribute with one value for each entity. It can be a [derived attribute](derive.md). |
| Default | Any value but `nil`, or a variable that an earlier clause or `:in` bound. |

After the call comes the variable that receives the value.

```clojure
(d/q '[:find ?name ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager 0) ?boss]]
     db)
;; => #{["Maya" 0] ["Bob" 101] ["Nora" 102]}
```

The default is a value like any other once it is bound. A predicate
can test it and an aggregate can count it. It need not have the type
of the attribute: the default below is a string beside a reference
attribute, and the second query takes its default from an input.

```clojure
(d/q '[:find ?name ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager "nobody") ?boss]]
     db)
;; => #{["Maya" "nobody"] ["Bob" 101] ["Nora" 102]}

(d/q '[:find ?boss (count ?e)
       :in $ ?none
       :where [?e :name _] [(get-else $ ?e :manager ?none) ?boss]]
     db -1)
;; => #{[-1 1] [101 1] [102 1]}
```

Where the variable after the call is already bound, the clause tests
the match and binds nothing. It keeps the match when the value, or the
default where there is no value, equals what the variable holds. The
query below asks who has entity 101 as their manager when a missing
manager counts as 101.

```clojure
(d/q '[:find ?name
       :in $ ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager 101) ?boss]]
     db 101)
;; => #{["Maya"] ["Bob"]}
```

The entity can be any bound value. An ID with no facts has no value
for the attribute, and neither has a value that is not an entity ID,
such as a string. Both get the default. A
[lookup ref](values.md#lookup-refs) is such a value too: the clause
reads it as the vector it is and does not resolve it. `d/entid` turns
a lookup ref into an ID before the query runs.

```clojure
(d/q '[:find ?e ?pay :in $ [?e ...] :where [(get-else $ ?e :salary 0) ?pay]]
     db [101 999])
;; => #{[101 120000] [999 0]}
```

The forms below are rejected when the query is compiled.

* **A many-valued attribute.** An entity can hold several values of
  it, and the clause binds one. A pattern binds each of them, and
  [`missing?`](#missing) finds the entities with none.
* **An attribute that the schema does not declare**, or the name of a
  view. A pattern refuses an undeclared attribute too, since a
  misspelt name would otherwise give the default for every entity.
* **`nil` as the default.** A variable is never bound to `nil`. The
  check that refuses `nil` anywhere in a query refuses it here, and
  its message is `Queries and inputs must use immutable finite values`.
* **An entity that is not yet bound.** The clause reads one entity for
  each match that reaches it. It cannot search the attribute for
  entities.
* **A default that is a variable with no value yet**, or the blank
  `_`. The default is a value, an input or a variable that an earlier
  clause bound.
* **An output that is not a variable**, such as `_`.
* **A clause of another shape.** The call names the database as `$`,
  then the entity, the attribute and the default, and one output
  follows it. `get-some`, which DataScript has beside `get-else`, is
  refused by name.

```clojure
(try
  (d/q '[:find ?e ?boss :where [(get-else $ ?e :manager 0) ?boss] [?e :name _]] db)
  (catch :default error (ex-message error)))
;; => "get-else needs a bound entity"
```

A [view maintains an optional value](differential.md#get-else) as it
does any other clause.

## `missing?` keeps a match when the entity has no value { #missing }

The clause `[(missing? $ ?e :manager)]` keeps a match when the entity
has no fact for the attribute. It binds nothing. It is the negation
`(not [?e :manager _])` under the name that DataScript and Datomic
give it, and the two forms compile to the same step.

```clojure
(d/q '[:find ?name :where [?e :name ?name] [(missing? $ ?e :manager)]] db)
;; => #{["Maya"]}
```

The entity is a bound variable or an entity ID, and the attribute is
declared. Unlike `get-else`, the attribute can be many-valued: the
match is kept when the entity has none of its values.

`missing?` cannot stand inside `not`. Its negation is the pattern
itself, `[?e :manager _]`, and the message says so.

## `(not […])` keeps a match when no fact fits { #negation }

A **negation** is a list holding the symbol `not` and one pattern,
such as `(not [?e :manager _])`. It keeps a match when the database
has no fact that fits the pattern, and rejects the match when at least
one fact does. It binds nothing.

A negation holds a pattern and nothing else. A predicate, an
arithmetic expression, a `get-else` or a `missing?` inside `not` is
rejected with a message that says what `not` takes. A predicate is
negated by its opposite, such as `[(<= ?pay 100000)]` for
`[(> ?pay 100000)]`, and the value of a `get-else` is tested by a
predicate after it.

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
A [view maintains a negation](differential.md#negation) as it does
any other clause.

## `(or …)` keeps a match that satisfies any branch { #or }

The clauses of `:where` are joined by “and”: a match must satisfy
every one. A **disjunction** joins clauses by “or”. It is a list
holding the symbol `or` and one or more **branches**, and it keeps a
match that satisfies at least one of them. A branch is a single
clause, or a list holding the symbol `and` and several clauses that
must all hold.

The first query below returns everyone who works in Sales or reports
to Maya, who is entity 101. In the second, one branch is a group: it
asks for the people in Engineering who also earn more than 100,000.

```clojure
(d/q '[:find ?name
       :where [?e :name ?name]
       (or [?e :dept :sales] [?e :manager 101])]
     db)
;; => #{["Bob"] ["Nora"]}

(d/q '[:find ?name
       :where [?e :name ?name] [?e :salary ?pay]
       (or [?e :dept :sales]
           (and [?e :dept :engineering] [(> ?pay 100000)]))]
     db)
;; => #{["Maya"] ["Nora"]}
```

**A match that satisfies two branches is kept once.** The result is a
set, and an aggregate counts the matches, not the branches that
accepted them. Bob is in Engineering and reports to Maya, so he
satisfies both branches below, and the count is still two.

```clojure
(d/q '[:find (count ?e) :where (or [?e :dept :engineering] [?e :manager 101])] db)
;; => #{[2]}
```

**A branch can be any clause.** That includes a pattern, a predicate,
an arithmetic expression, a text predicate, a negation, a view clause
and another `or`. Inside a group the
[order of the clauses](#clause-order) matters as it does in `:where`:
a predicate can use what the query bound before the `or` and what its
own group bound before it. A group written outside an `or` is
rejected, because `:where` is already one.

**Every branch must bind the same variables.** A branch may use any
variable that is bound before the `or`, and it need not use them all.
A variable that the `or` is the first to bind is different: the
clauses after the `or` rely on it, so every branch has to bind it.
In the first query below both branches bind `?a` and `?b`, and it
returns each pair that is joined by `:manager` in either direction.
The second fails, because only one branch binds `?boss`.

```clojure
(d/q '[:find ?a ?b :where (or [?a :manager ?b] [?b :manager ?a])] db)
;; => #{[102 101] [101 102] [103 102] [102 103]}

(try
  (d/q '[:find ?name
         :where [?e :name ?name]
         (or [?e :dept :sales] [?e :manager ?boss])]
       db)
  (catch :default error (ex-message error)))
;; => "Every branch of or must bind the same variables"
```

### `or-join` gives each branch variables of its own { #or-join }

A branch often needs a variable that the rest of the query has no use
for. “In Sales, or managed by someone in Engineering” needs the
manager in its second branch alone, and `or` rejects that, since the
first branch does not bind it.

`or-join` lifts the rule. It is a list holding the symbol `or-join`,
a vector of variables and the branches. The vector names the variables
that the branches share with the rest of the query. Every other
variable in a branch is **local** to that branch: it is unrelated to
a variable of the same name outside the `or-join` or in another
branch, and it is gone when the branch ends.

```clojure
(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [?e]
                [?e :dept :sales]
                (and [?e :manager ?boss] [?boss :dept :engineering]))]
     db)
;; => #{["Bob"] ["Nora"]}
```

Bob's manager is Maya, who is in Engineering. Nora is in Sales, and
her manager is in Engineering as well, so she satisfies both branches
and is returned once.

The listed variables follow the rule of `or`. One that is not yet
bound must be bound by every branch. One that is already bound may be
left out of a branch. The vector lists each variable once.

A value from outside reaches a branch only through the vector, and an
`:in` input is no exception. A branch that compares against a
variable it never binds has nothing to compare with. When that
variable is bound outside the `or-join`, the error names it. Listing
`?least` in the vector makes the query below valid.

```clojure
(try (d/q '[:find ?name
            :in $ ?least
            :where [?e :name ?name]
            (or-join [?e] (and [?e :salary ?pay] [(> ?pay ?least)]))]
          db 100000)
     (catch :default error (ex-message error)))
;; => "A branch of or-join uses ?least from outside it. List a variable in the vector of the or-join to use its value in a branch"
```

A local variable never multiplies a match. However many values it
takes, the match is kept once, as with any two ways of satisfying an
`or`, and the clauses after the `or-join` run once for it. This makes
an `or-join` with one branch a way to ask whether anything fits
without keeping what was found. The query below counts the people who
have somebody reporting to them.

```clojure
(d/q '[:find (count ?e) :where [?e :name _] (or-join [?e] [?r :manager ?e])] db)
;; => #{[2]}
```

The vector can list nothing. An `or-join` that shares no variable
with the rest of the query is a test of the database. While some
branch has a match, every row that reaches the `or-join` goes on,
once. While none has, no row does. The first query below returns
every name because somebody earns more than 110,000. The second
returns none, since nobody is in Legal and nobody earns 1.

```clojure
(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [] (and [?p :salary ?pay] [(> ?pay 110000)]))]
     db)
;; => #{["Maya"] ["Bob"] ["Nora"]}

(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [] [?p :dept :legal] [?p :salary 1])]
     db)
;; => #{}
```

A [view maintains a disjunction](differential.md#or) as it does any
other clause.

## A rule names a group of clauses { #rules }

Several queries often need the same few clauses. “Earns at least
100,000” is a pattern and a predicate, and every query that asks it
repeats both. A **rule** gives such a group of clauses a name, and a
query **calls** the rule where it would have written the clauses.

A rule is a vector. Its first element is the **head**, a list holding
the rule's name and one or more variables. The rest are the clauses
of its **body**. Rules are data: a vector of them is passed to a
query as an input, and `%` in `:in` marks where.

```clojure
(def rules
  '[[(well-paid ?p) [?p :salary ?pay] [(>= ?pay 100000)]]
    [(reports-to ?p ?boss) [?p :manager ?boss]]])

(d/q '[:find ?name :in $ % :where (well-paid ?e) [?e :name ?name]] db rules)
;; => #{["Maya"] ["Nora"]}
```

A call is a list holding the name of a rule and one **argument** for
each variable of its head. The call matches what the body matches
when each head variable stands for its argument. A variable as an
argument joins the call to the rest of the query, as a variable in a
pattern does. A constant fixes the position, and `_` leaves it open.

```clojure
(d/q '[:find ?name :in $ % :where (reports-to ?e 101) [?e :name ?name]] db rules)
;; => #{["Bob"]}

(d/q '[:find (count ?e) :in $ % :where (reports-to ?e _)] db rules)
;; => #{[2]}
```

**EvaCol replaces each call by the clauses of its rule before it
compiles the query.** A query with rules is therefore the query
written out. It returns the same result and runs the same steps, and
a [view](views.md#a-views-inputs-are-fixed) of it is maintained in
the same way. The clauses stand where the call stood, so the
[order of the clauses](#clause-order) applies to a call: a rule whose
body tests a variable is called after the clause that binds it.

**A variable that the head does not list belongs to the rule.**
`?pay` in `well-paid` is unrelated to a `?pay` in the query or in
another call, and the query cannot read it. The query below uses
`?pay` for a value of its own, the department, and the salary test
inside the rule is undisturbed.

```clojure
(d/q '[:find ?name ?pay
       :in $ %
       :where [?e :name ?name] [?e :dept ?pay] (well-paid ?e)]
     db rules)
;; => #{["Maya" :engineering] ["Nora" :sales]}
```

### Several definitions of one rule mean any of them { #rule-definitions }

A name can be defined more than once. Every definition lists the same
number of variables, and a call matches when the body of any one of
them does. Below, a person is senior who earns at least 110,000 or
who has somebody reporting to them. Maya qualifies both ways and is
returned once.

A rule can also call another rule. `senior-boss` pairs each person
with their manager when the manager is senior.

```clojure
(def more-rules
  '[[(senior ?p) [?p :salary ?pay] [(>= ?pay 110000)]]
    [(senior ?p) [?r :manager ?p]]
    [(reports-to ?p ?boss) [?p :manager ?boss]]
    [(senior-boss ?p ?boss) (reports-to ?p ?boss) (senior ?boss)]])

(d/q '[:find ?name :in $ % :where (senior ?e) [?e :name ?name]] db more-rules)
;; => #{["Maya"] ["Bob"]}

(d/q '[:find ?name ?boss-name
       :in $ %
       :where (senior-boss ?e ?b) [?e :name ?name] [?b :name ?boss-name]]
     db more-rules)
;; => #{["Bob" "Maya"] ["Nora" "Bob"]}
```

A call to a rule of several definitions becomes an
[`or-join`](#or-join) that lists the variables of the call and has a
branch for each definition. A call to a rule of one definition
becomes the clauses themselves. When every argument of a call is a
constant, the `or-join` lists nothing, and the call is a test of the
database: `(senior 101)` lets every row through while Maya is
senior.

A call can stand wherever a clause can: in `:where`, in a branch of
an `or` or an `or-join`, in an `(and …)` group and in the body of a
rule.

```clojure
(d/q '[:find ?name
       :in $ %
       :where [?e :name ?name] (or (senior ?e) [?e :dept :sales])]
     db more-rules)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

Inside `(not …)` a call has to name a rule of one definition whose
body is one pattern, since [`not` holds one pattern](#negation). A
variable inside `not` must be bound already, so a variable of the
rule's own, and one that the call gives `_` for, is written `_` in
the pattern. The query below asks who reports to nobody. A rule whose
pattern holds such a variable in two positions is rejected inside
`not`, since `_` cannot say that the two hold the same value.

```clojure
(d/q '[:find ?name
       :in $ %
       :where [?e :name ?name] (not (reports-to ?e _))]
     db more-rules)
;; => #{["Maya"]}
```

A set of rules is checked in two parts. The head of every definition
is checked when a query that takes the set is compiled. A definition
with a constant in its head, with a head variable that its body never
uses, or with a name that the language uses already, such as `or`, is
rejected whether or not the query calls it. A body is checked only
where a call puts its clauses into a query, so a mistake in the body
of a rule that the query never calls goes unnoticed. A call is
rejected when no rule has its name, when it gives the wrong number of
arguments, and when an argument is a list, since a call does not
evaluate its arguments. An error in a clause that a rule gave names
the rule whose body holds the clause.

A call can stand at most 100 rules deep, and one query can replace at
most 1,000 calls, a number that rules of several definitions reach
quickly when they call one another, because each definition repeats
the calls of its body.

Rules are passed as any other [input](#arguments) is, so they are
plain immutable data, and `%` can stand anywhere after `$`. `d/q`
keeps the steps it compiled for a query and a set of rules, and
[finds them again](execution.md#clause-order) when it is given the
same query and the same rules. Rules that are the same object are
found at once. Rules that are another object are compared with the
ones kept, item by item, on each call. A program therefore keeps its
rules in a `def`.

These are the rules of Datalog, which name clauses for a query to
use. [A rules engine in 30 lines](rules.md) is about another kind of
rule, one that acts when its conditions come to hold.

### A rule cannot call itself { #recursive-rules }

Since a call is replaced by clauses, a rule that reached itself,
directly or through other rules, would be replaced without end. A
query that calls such a rule is rejected, and the message names the
path.

```clojure
(try
  (d/q '[:find ?boss :in $ % :where (above 103 ?boss)]
       db
       '[[(above ?p ?boss) [?p :manager ?boss]]
         [(above ?p ?boss) [?p :manager ?m] (above ?m ?boss)]])
  (catch :default error (ex-message error)))
;; => "Rule above calls itself, through above → above. A call is replaced by the clauses of its rule, so a rule cannot be recursive. d/closure maintains every pair that a reference attribute reaches in one or more steps"
```

The rule above is the one that recursion is most often wanted for:
everyone above a person, however many steps up.
[`d/closure`](recursion.md#closure) computes that for a reference
attribute and keeps it current, as an attribute that a pattern can
match, in a rule as anywhere else.

## A view clause matches the rows of a view { #view-clauses }

A view clause such as `[(:view :eligible) ?e ?name]` matches the rows
of a [materialised view](views.md#composing-views) where a pattern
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
  [leaving a variable out of `:find` can return fewer rows](eav.md#many-values).
* **The rows have no order.** A printed result may list them in any
  order. A query with [`:order-by`](#order-and-limit) returns a vector
  of rows in order instead.
* **A single value still comes in a row.** A query for one value
  returns a set holding one row with one entry, unless `:find` asks
  for [the value alone](#find-forms).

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
value out of a one-row, one-column result with `ffirst`. The
[scalar form](#find-forms) asks the query for that value directly.

A term that is an aggregate changes what a row stands for. The result
then has one row for each group of matches.

## `:find` can ask for a vector of values, one row or one value { #find-forms }

A set of rows is the general result. Three other forms serve the
cases where it is more than the caller wants: a list of single
values, a query that matches one row, and a query for one value.
**Each form presents the same rows in another way.** The clauses find
the rows as they always do, and the form says what to make of them.

| Form | `:find` is written | `d/q` returns | With no match |
| --- | --- | --- | --- |
| Relation | `:find ?name ?pay` | A set of rows | `#{}` |
| Collection | `:find [?name ...]` | A vector that holds the one value of each row | `[]` |
| Tuple | `:find [?name ?pay]` | One row, as a vector | `nil` |
| Scalar | `:find ?name .` | The one value of one row | `nil` |

The collection and the scalar form take one term, and the tuple form
takes one or more. A term is what it is in a row: a variable, an
aggregate or a pull expression. The three dots and the single dot are
written as they appear here.

```clojure
(sort (d/q '[:find [?name ...] :where [?e :name ?name]] db))
;; => ("Bob" "Maya" "Nora")

(d/q '[:find [?name ?pay] :where [102 :name ?name] [102 :salary ?pay]] db)
;; => ["Bob" 95000]

(d/q '[:find ?pay . :where [102 :salary ?pay]] db) ;; => 95000

(d/q '[:find (count ?e) . :where [?e :dept :engineering]] db) ;; => 2

(d/q '[:find [(min ?pay) (max ?pay)] :where [?e :salary ?pay]] db)
;; => [95000 120000]
```

**A collection holds each distinct value once, in no order.** It is
made from the rows, and the rows are a set. Two employees in one
department give that department once. The vector can be counted and
walked, and a caller who needs an order sorts it, as the first example
does. The order is not defined, and it can differ between a fresh
query and a [view](views.md#forms) of the same query on the same
database, so two collections are compared as sets or after sorting.
A query [with an order](#ordered-forms) is the exception, and its
collection is in that order.

```clojure
(sort (d/q '[:find [?dept ...] :where [?e :dept ?dept]] db))
;; => (:engineering :sales)
```

**The tuple and the scalar form are for a query with one row.** When
the query matches several rows, the form returns one of them, and
which one is not defined. A query that can match many rows either
reduces them to one row with an aggregate, as the count does above,
or is written in the relation or the collection form, or
[puts its rows in an order](#ordered-forms) and so says which row is
the first.

**No match gives `nil`, for an aggregate too.** An aggregate over
[no matches has no row](aggregates.md#empty-input), so a count of
nothing in the scalar form is `nil` and not 0.

```clojure
(d/q '[:find (count ?e) . :where [?e :dept :legal]] db) ;; => nil
(or (d/q '[:find (count ?e) . :where [?e :dept :legal]] db) 0) ;; => 0
```

A form is the whole of `:find`. A collection or a tuple beside
another term, a dot that does not end the section and a collection
of two terms are each rejected when the query is compiled, with a
message that shows the form.

```clojure
(try (d/q '[:find [?name ...] ?pay :where [?e :name ?name] [?e :salary ?pay]] db)
     (catch :default error (ex-message error)))
;; => "A collection form such as [?name ...] or a tuple form such as [?name ?age] is the whole of :find"
```

A [materialised view](views.md#forms) and a
[live query](re-frame2.md#forms) accept every form, and make the
value from the rows that `d/q` finds: the same values in a
collection, and one row of the same result in a tuple or a scalar. A
[derived attribute](derive.md#derive) is
made of rows of an entity and a value, so its query is in the
relation form.

### `:keys`, `:strs` and `:syms` return each row as a map { #return-maps }

A row is read by position, and the positions are those of `:find`. A
section of names lets the caller read a row by name. `:keys` takes
one symbol for each `:find` term, and each row becomes a map from
those names, as keywords, to the values of the row. `:strs` gives the
same map with strings as its keys, and `:syms` with symbols.

```clojure
(d/q '[:find ?name ?pay :keys name pay
       :where [?e :name ?name] [?e :salary ?pay] [(> ?pay 100000)]]
     db)
;; => #{{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}}

(d/q '[:find [?name ?pay] :strs name pay :where [102 :name ?name] [102 :salary ?pay]] db)
;; => {"name" "Bob" "pay" 95000}
```

The names go with a row. The relation form then returns a set of
maps, and the tuple form one map, or `nil` when nothing matches. The
collection and the scalar form return values and not rows, so a
section of names is rejected with either. A query has one of the
three sections, with as many names as `:find` has terms and no name
twice.

```clojure
(try (d/q '[:find ?name ?pay :keys name :where [?e :name ?name] [?e :salary ?pay]] db)
     (catch :default error (ex-message error)))
;; => ":keys takes one name for each :find element: 2 here, and 1 given"
```

## `(pull ?e pattern)` returns an entity's map in a row { #pull-in-find }

A query returns entity IDs, and a program usually wants the attributes
of those entities. A **pull expression** in `:find` returns them in
the row. `(pull ?e pattern)` stands where a variable would, and its
column holds the map that [`d/pull`](pull.md) returns for the entity
bound to `?e`.

```clojure
(d/q '[:find ?e (pull ?e [:name :dept])
       :where [?e :salary ?pay] [(>= ?pay 100000)]]
     db)
;; => #{[101 {:db/id 101 :name "Maya" :dept :engineering}] [103 {:db/id 103 :name "Nora" :dept :sales}]}
```

The pattern is any [pull pattern](pull.md#attribute-vector): a list of
attributes, `*`, a map that [follows a reference](pull.md#nested),
an underscore that [reads one backwards](pull.md#reverse) and
[three dots that repeat](pull.md#recursion). The query below returns
each employee who has a manager, with the manager's name inside the
map.

```clojure
(d/q '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :manager _]] db)
;; => #{[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}] [{:db/id 103 :name "Nora" :manager {:db/id 102 :name "Bob"}}]}
```

The pattern can also be an input. `:in` names a variable for it, and
the argument is the pattern. The form `(pull $ ?e pattern)`, which
names the database, is accepted and means the same.

```clojure
(d/q '[:find (pull ?e ?card) :in $ ?card :where [?e :dept :sales]] db [:name :salary])
;; => #{[{:db/id 103 :name "Nora" :salary 105000}]}
```

The variable is found as any other variable is. The clauses decide
which rows there are, and each row then gets its maps. Three things
follow.

* **Several expressions can stand in one `:find`.** They can pull
  different variables, or the same variable with different patterns.
* **A pulled variable can stand beside an aggregate.** It is one of
  the variables that the rows are [grouped by](aggregates.md), and
  `:with` works as it does elsewhere.
* **The entities are pulled together.** Each distinct entity of a
  column is pulled once, in [one batch](pull.md#nested-batches) for
  the column, however many rows it stands in.

```clojure
(d/q '[:find (pull ?m [:name]) (count ?e) :where [?e :manager ?m]] db)
;; => #{[{:db/id 101 :name "Maya"} 1] [{:db/id 102 :name "Bob"} 1]}

(d/q '[:find (pull ?e [:name]) (pull ?m [:name :dept]) :where [?e :manager ?m] [?e :dept :sales]] db)
;; => #{[{:db/id 103 :name "Nora"} {:db/id 102 :name "Bob" :dept :engineering}]}
```

The map in a row always holds `:db/id`. `d/pull` returns `nil` for an
ID with no facts, and a row cannot leave its column out, so an entity
with no facts gives a map of its ID alone. That is also what a
[nested pattern returns](pull.md#nested) for a reference to such an
entity. In the query below the IDs are inputs, and 999 names nothing.

```clojure
(d/q '[:find (pull ?e [:name]) :in $ [?e ...] :where [(missing? $ ?e :manager)]] db [101 999])
;; => #{[{:db/id 101 :name "Maya"}] [{:db/id 999}]}
```

A pulled variable must be bound to entity IDs. A row whose value is a
string, a keyword or any other value that cannot be an ID throws when
the query runs. A positive whole number is read as an ID whatever
attribute it came from, as `d/pull` reads any number it is given.

```clojure
(try
  (d/q '[:find (pull ?name [:dept]) :where [_ :name ?name]] db)
  (catch :default error (ex-message error)))
;; => "A pulled variable must be bound to entity IDs"
```

The rule is about the rows that the query finds, so
[`:limit` and `:offset`](#order-and-limit) do not relax it. They cut a
window, and only the entities of the window are pulled, yet a row
outside the window with such a value throws all the same. The window
below holds no row at all.

```clojure
(try
  (d/q '[:find (pull ?name [:dept]) :where [_ :name ?name] :limit 0] db)
  (catch :default error (ex-message error)))
;; => "A pulled variable must be bound to entity IDs"
```

A [`get-else`](#get-else) default that feeds a pulled variable must
therefore be an entity ID itself. With
`[(get-else $ ?e :manager 0) ?m]` and `(pull ?m [:name])`, the default
0 is no ID: the query throws for an entity with no manager, and a view
rejects any transaction that leaves an entity without one.

**A row is hashed and compared, and a map from `d/pull` is not.** The
rows of a result are a set. A set hashes its members and compares
them, and both descend into a map on the call stack. A
[recursive pattern](pull.md#recursion) lets the data decide how deep a
map nests, and a map some thousands of levels deep is too deep for the
stack: from about 1,500 levels in a development build and 3,000 in a
release build on V8. The query then throws
`A pulled map nests too deep for a row`, with the pattern in the
message. A fresh query meets the limit in a result of more than eight
rows, since a smaller set compares its rows and hashes none. A view
meets it whatever its size: it hashes each map as the map enters, so
`d/materialise` throws for a map that deep, and the view rejects the
transaction that would nest one that deep. A recursion with a depth,
such as `{:manager 100}`, keeps the map shallow, and `d/pull` returns
a chain of any length.

**The collection form returns the maps and nothing else.** A query
with one pulled column gives a set of rows that each hold one map.
Written as `[(pull ?e pattern) ...]`, it returns a vector of the
maps, one for each distinct entity. The scalar form returns one map.

```clojure
(d/q '[:find [(pull ?e [:name]) ...] :where [?e :dept :sales]] db)
;; => [{:db/id 103 :name "Nora"}]

(d/q '[:find (pull ?e [:name :dept]) . :where [?e :name "Bob"]] db)
;; => {:db/id 102 :name "Bob" :dept :engineering}
```

A fresh query in the collection, the tuple or the scalar form puts no
map in a set, so it hashes none. It costs less than the relation form
for the same maps, as [the comparison](datascript-benchmarks.md#forms)
measures, and the limit on depth above does not apply to it: such a
query returns a map of any depth. So does a query with
[an order, a limit or an offset](#order-and-limit) in any form, since
its result is a vector. A view keeps its rows as a set in every form,
so the limit holds for a view in every form, at one row as at a
thousand. A view with a window keeps the rows of the window that way,
and [meets the limit when a row enters the window](views.md#pulled-columns).

A pattern that is wrong is rejected with the message that `d/pull`
gives for it, when the query is compiled. A [materialised view](views.md#pulled-columns)
and a [live query](re-frame2.md#pulled-columns) accept a pull
expression and keep its maps current. A
[derived attribute](derive.md#derive) does not, since it stores one
value for each entity.

## `:order-by`, `:limit` and `:offset` return a window of the rows in order { #order-and-limit }

A screen that lists entities usually shows them sorted, and often
shows one page of them. A set has no order and no first rows, so a
caller with only a set must sort the whole result and cut it after
every change. Three sections move that work into the query.
`:order-by` puts the rows in an order, `:offset` skips rows from the
front, and `:limit` keeps no more than the number of rows it names.
The rows that remain are the **window**.

**A query with any of the three sections returns a vector of rows in
order, where it would otherwise return a set.** The rows are the same
rows: each distinct row appears once, and each has one entry for each
`:find` term.

```clojure
(d/q '[:find ?pay ?name
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [[120000 "Maya"] [105000 "Nora"]]
```

The query finds three rows, puts the highest salary first and returns
the first two.

### An order term is an element of `:find` { #order-terms }

`:order-by` holds one or more **order terms**. A term names an element
of `:find` exactly as it is written there: a variable, or an
[aggregate](aggregates.md) such as `(count ?e)`. Written alone, a term
puts the lowest value first. Written as `[element :asc]` or
`[element :desc]`, it gives the direction. The first term decides the
order, and each later term decides between rows that the terms before
it leave level.

```clojure
(d/q '[:find ?dept ?name
       :where [?e :dept ?dept] [?e :name ?name]
       :order-by ?dept [?name :desc]]
     db)
;; => [[:engineering "Maya"] [:engineering "Bob"] [:sales "Nora"]]
```

An aggregate is ordered by its value for each group, so a query can
return the largest groups.

```clojure
(d/q '[:find ?dept (count ?e)
       :where [?e :dept ?dept]
       :order-by [(count ?e) :desc]
       :limit 1]
     db)
;; => [[:engineering 2]]
```

A term must be in `:find` so that every row carries the values that
place it. A term that names anything else is rejected with “An
:order-by term must be an element of :find. Add it to :find to order
by it”.

A [pulled column](#pull-in-find) has no order of its own, and a term
that names one is rejected with “A pulled column has no order. Order
by a variable of :find”. To order the maps of entities, put the
variable that orders them in `:find` beside the pull.

```clojure
(d/q '[:find ?pay (pull ?e [:name])
       :where [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora"}]]
```

The rows are put in order and cut before any entity is pulled, so the
query above reads the names of two employees however many have a
salary.

### The rest of the row places rows that the terms leave level { #ties }

No two rows of a result are level. Where every order term gives the
same answer for two rows, the other elements of `:find` decide, from
the left, lowest first. The order therefore depends on the rows alone,
and a query run twice on the same database returns the same vector.

The query below orders by department alone, highest first. Bob and
Maya are level, and their names place them.

```clojure
(d/q '[:find ?dept ?name
       :where [?e :dept ?dept] [?e :name ?name]
       :order-by [?dept :desc]]
     db)
;; => [[:sales "Nora"] [:engineering "Bob"] [:engineering "Maya"]]
```

For a pulled column, the value that places a row is the ID of the
pulled entity.

### Values are compared in one fixed order { #order-of-values }

Values of one type are in the order of that type.

| Type | Order |
| --- | --- |
| Booleans | `false`, then `true`. |
| Numbers | Numeric order. An entity ID is a number. |
| Strings | By UTF-16 code unit, as JavaScript's `<` compares them. Every capital letter comes before every small letter, so `"Zed"` comes before `"adam"`, and no locale is applied. |
| Keywords | By the full name as a string, namespace included: `:a/k` comes before `:k`. |
| Vectors and lists | Element by element. Of two that begin alike, the shorter comes first. |
| Sets and maps | A set by its elements in order, a map by its entries in the order of their keys. |

A column of an [`:any` attribute](values.md#schema) can hold values of
several types. They are placed by type first, in the order of the
table: booleans, numbers, strings, keywords, symbols, UUIDs, vectors
and lists, sets, then maps.

Strings have no other order. No clause computes a string, so a query
cannot order by a name in lower case unless an attribute holds it. An
application that needs an order that ignores case, or the order of a
language, either stores the key to sort by in an attribute of its own
and orders by that, or leaves the three sections out and
[sorts the result where it is used](re-frame2.md#ordering).

### `:limit` and `:offset` cut the window { #limit-and-offset }

`:offset n` skips the first `n` rows of the order. `:limit n` keeps at
most `n` of the rows that follow. Each takes one whole number, zero
or more. Either may be written without the other.

Either may also be written without `:order-by`. The rows are then in
the order that places level rows: the elements of `:find` from the
left, lowest first.

```clojure
(d/q '[:find ?name :where [_ :name ?name] :limit 2] db)
;; => [["Bob"] ["Maya"]]
(d/q '[:find ?name :where [_ :name ?name] :offset 2] db)
;; => [["Nora"]]
```

A window can be empty, and its value is then the empty vector. That is
the answer for a limit of zero, for an offset at or past the number of
rows, and for a query that matches nothing.

```clojure
(d/q '[:find ?name :where [_ :name ?name] :order-by ?name :offset 3] db) ;; => []
```

A limit or an offset can be an [`:in` variable](#inputs) that is given
a whole number. One query then answers every page.

```clojure
(def page
  '[:find ?name
    :in $ ?size ?from
    :where [_ :name ?name]
    :order-by ?name
    :limit ?size
    :offset ?from])

(d/q page db 2 0) ;; => [["Bob"] ["Maya"]]
(d/q page db 2 2) ;; => [["Nora"]]
```

A [view](views.md#windows) accepts the same three sections and keeps
its window current as transactions arrive.

### Each form of `:find` shows the window { #ordered-forms }

The three sections go with every [form of `:find`](#find-forms). The
rows are put in order and cut as described above, and the form is
then made from the window.

| Form | With an order, `d/q` returns | With no match |
| --- | --- | --- |
| Relation | A vector of rows in order | `[]` |
| Relation with `:keys`, `:strs` or `:syms` | A vector of maps in order | `[]` |
| Collection | A vector of values in order | `[]` |
| Tuple | The first row of the window | `nil` |
| Scalar | The first value of the window | `nil` |

```clojure
(d/q '[:find ?name ?pay :keys name pay
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}]

(d/q '[:find [?name ...] :where [?e :name ?name] :order-by [?name :desc]] db)
;; => ["Nora" "Maya" "Bob"]
```

**The tuple and the scalar form return the first row of the order.**
Without an order they return one row of several, and which one is not
defined. With an order the row is the first after the offset, so the
query below is the best-paid employee, and with `:offset 1` it is the
second. Each takes one row, so a limit above one changes nothing, and
a limit of zero gives `nil`.

```clojure
(def best-paid
  '[:find [?name ?pay]
    :where [?e :name ?name] [?e :salary ?pay]
    :order-by [?pay :desc]])

(d/q best-paid db)                     ;; => ["Maya" 120000]
(d/q (into best-paid [:offset 1]) db) ;; => ["Nora" 105000]
```

**A collection is ordered by its one term.** The collection form has
one term, and an order term is an element of `:find`, so a vector of
names can be in the order of the names and in no other. A collection
of [pulled maps](#pull-in-find) is in the order of the entities' IDs,
since a pulled column is placed by its ID. To put maps in the order
of a value, name the value in `:find` beside the pull and take rows,
or maps of rows.

```clojure
(d/q '[:find ?pay (pull ?e [:name]) :keys pay person
       :where [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     db)
;; => [{:pay 120000 :person {:db/id 101 :name "Maya"}} {:pay 105000 :person {:db/id 103 :name "Nora"}}]
```

### What the three sections reject { #order-refusals }

| Form | Message |
| --- | --- |
| A term that is not an element of `:find` | “An :order-by term must be an element of :find. Add it to :find to order by it” |
| A term in a vector that is not `[element :asc]` or `[element :desc]`, or `nil` as a term | “An :order-by term is an element of :find, or [element :asc] or [element :desc]” |
| A direction after a term and outside brackets, as in `:order-by ?pay :desc` | “An :order-by term with a direction is written in brackets, as in [?pay :desc]” |
| Another keyword as a term, as in `:order-by :pay` | “An :order-by term is an element of :find, or [element :asc] or [element :desc], and :pay is not a section of a query” |
| A pull expression as a term | “A pulled column has no order. Order by a variable of :find” |
| One element named by two terms | “An :order-by names each element once” |
| `:order-by` with no term | “Expected at least one term after :order-by” |
| A limit that is negative, not whole, not a number, `nil`, missing, or a variable that `:in` does not bind to one value | “:limit takes a whole number, zero or more, or an :in variable that is given one” |
| A keyword as a limit, as in `:limit :all` | “:limit takes a whole number, zero or more, or an :in variable that is given one, and :all is not a section of a query” |
| The same for an offset | The two messages above, with `:offset` for `:limit` |

A keyword in a query starts a section, so a keyword that is written
where a term or a number belongs is read as a section that does not
exist. The message names the section it was written in, since that
section is most likely the one it was meant for. To take every row,
leave `:limit` out.

A limit or an offset that arrives as an input is checked twice. Every
input must be a value that a database can hold, so `nil` and a number
that is not finite are refused, as for any input, with `Queries and
inputs must use immutable finite values`. An input that passes and is
not a whole number, such as `"3"` or `1.5`, gets the message of its
section.

[`d/derive`](derive.md#derive) refuses a query with any of the three
sections, and a [view clause](#view-clauses) cannot read a view that
has one. Both are described under [views](views.md#windows).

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
| `get-else` | Its entity, and its default where that is a variable | Its result, where that is not yet bound |
| `missing?` | Its entity | Nothing |
| Negation | Every variable in its pattern | Nothing |
| `or` | What each branch needs, by the rules of its own clauses | The variables its branches bind, which are the same in every branch |
| `or-join` | What each branch needs among the listed variables | Each listed variable that is not yet bound |
| Call to a [rule](#rules) | What the clauses of the rule need, once each head variable stands for its argument | What those clauses bind among the arguments |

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
[How a query runs](execution.md#clause-order) describes. `d/q` can
read the columns in another order, as in
[late materialisation](execution.md#late-materialisation), and a
result never depends on that reordering.

## What the language omits { #limits }

The language leaves out the forms below. All of them belong to
Datalog as DataScript or Datomic define it. An unsupported section,
`:find` term, input form or clause form is rejected with an error.
[Differences from DataScript](datascript.md#queries) covers moving
existing queries across.

A constant is not interpreted. A list or a vector written as an
operand, as an entity or as an input is plain data, and the query is
accepted. A nested call is not evaluated. `[(= ?pay (* 12 10000))]`
compares each salary with a list and matches nothing, and in an
arithmetic expression the list throws “Expected numeric operands”
when a match reaches it. A lookup ref such as `[:name "Bob"]`, in the
entity position or passed as an input, is not resolved and matches
nothing. [`d/entid`](values.md#lookup-refs) turns a lookup ref into an
ID before the query runs.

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
* **Required variables in `or-join`.** The form
  `(or-join [[?x] ?y] …)`, which insists that `?x` is bound before
  the clause, is rejected. So is a group `(and …)` that is not a
  branch of an `or`.
* **Negation of several clauses.** `(not …)` holds one pattern or one
  view clause. There is no `not-join` and no `not` around a group of
  clauses.
* **Recursive rules.** A [rule](#rules) cannot call itself, directly
  or through another rule, so a query cannot recurse. The one
  recursive computation is the
  [transitive closure](recursion.md#closure) of a reference attribute,
  which `d/closure` maintains as an attribute that a pattern can
  match. Rules are given as data, not as a string to be read.
* **Functions.** A predicate or an expression uses one of the
  operators on this page, with two operands. `get-else` and
  `missing?` are the only built-ins that read the database. A query
  cannot call a ClojureScript function or any other built-in, such as
  `get-some` or `ground`.

In `:in`:

* **More than one database.** `:in` names one database, `$`.
* **Nested bindings.** A binding has one of the
  [four shapes](#inputs). A binding inside a binding, such as
  `[[?x ?y] ...]` or `[?x [?y ...]]`, is rejected. So is a binding
  that names no variable and would ignore its argument: a lone `_`,
  `[_ ...]`, `[_ _]` and `[[_ _]]`.

In `:find`:

* **Other aggregates.** There are
  [six aggregate functions](aggregates.md#aggregate-functions) and no
  way to add one.

The sections that order are EvaCol's own, and they have a limit of
their own. [`:order-by`](#order-terms) names elements of `:find` and
compares [values in one fixed order](#order-of-values), in which
strings go by code unit. An order by a computed key, an order that
ignores case and the order of a language are a sort in the caller,
and [a subscription](re-frame2.md#ordering) is the place for it.
