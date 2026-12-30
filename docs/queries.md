# Query reference: sections, kinds of clause, binding rules, refusals and limits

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

Each section and each kind of clause is taught on the page that its
row in the two tables below links to. This page holds the exact
rules: what each kind of clause needs bound, the values an argument
may be, the forms that are refused with their messages, and the
limits.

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
| `:find` | One **term** for each column of the result. A term is a variable, an [aggregate](aggregates.md) such as `(sum ?pay)` or a [pull expression](query-pull.md#pull-in-find) such as `(pull ?e [:name])`. The terms can be written in a [form](query-forms.md#find-forms) that returns a vector of values, one row or one value. | Yes |
| `:keys`, `:strs` or `:syms` | One name for each `:find` term. Each row is then [returned as a map](query-forms.md#return-maps). | No |
| `:with` | Variables that keep rows apart for the aggregates and are not returned. See [`:with`](aggregates.md#with). | No |
| `:in` | `$` for the database, then one binding for each [input](query-inputs.md#inputs), and `%` for a set of [rules](query-rules.md#rules). | No |
| `:where` | One or more clauses. | Yes |
| `:order-by` | One or more [order terms](query-order.md#order-terms), which put the rows in an order. | No |
| `:limit` | The largest number of rows to return. See [`:limit` and `:offset`](query-order.md#limit-and-offset). | No |
| `:offset` | The number of rows to skip first. | No |

The sections are conventionally written in the order shown. Each may
appear once. A second `:find`, a keyword that is not in the table, or
a query written as a list in place of a vector is rejected.

`(d/q query db & inputs)` [runs a query](query-patterns.md#running-a-query).
It takes the query, a [database](values.md#database-values) and one
further argument for each input that `:in` names. It returns a
[set of rows](query-patterns.md#results), or the
[form that `:find` asks for](query-forms.md#find-forms), and a vector
in place of the set when the query
[asks for an order](query-order.md#order-and-limit).

`:where` holds clauses of these kinds.

| Clause | Example | What it does |
| --- | --- | --- |
| [Pattern](query-patterns.md#patterns) | `[?e :salary ?pay]` | Matches the facts of one attribute and binds variables. |
| [Predicate](query-predicates.md#predicates) | `[(>= ?pay 100000)]` | Keeps a match when a test of two bound values holds. The operators are `=`, `not=`, `<`, `<=`, `>` and `>=`, and for [strings](query-predicates.md#text-predicates) `starts-with?`, `ends-with?` and `includes?`. |
| [Arithmetic expression](query-predicates.md#arithmetic) | `[(/ ?pay 12) ?monthly]` | Computes a number with `+`, `-`, `*` or `/` and binds it to a new variable. |
| [Optional value](query-absence.md#get-else) | `[(get-else $ ?e :manager 0) ?boss]` | Binds the value of an attribute, or a default where the entity has none. |
| [Test for absence](query-absence.md#missing) | `[(missing? $ ?e :manager)]` | Keeps a match when the entity has no value for the attribute. |
| [Negation](query-absence.md#negation) | `(not [?e :dept :sales])` | Keeps a match when no fact fits the pattern. |
| [Disjunction](query-or.md#or) | `(or [?e :dept :sales] [?e :level 5])` | Keeps a match that satisfies any one of its branches. [`or-join`](query-or.md#or-join) gives each branch variables of its own. |
| [Call to a rule](query-rules.md#rules) | `(well-paid ?e)` | Stands for the clauses of the rule it names. |
| [View clause](#view-clauses) | `[(:view :eligible) ?e ?name]` | Matches the rows of a materialised view. |

A query contains no code. Its operators are symbols that the engine
looks up in a fixed table, and the table holds only the operators of
the clauses above, the six
[aggregate functions](aggregates.md#aggregate-functions) and `pull`.
Nothing in a query is evaluated as a function.

The attribute of a pattern is one that the
[schema](values.md#schema) declares. A
[derived attribute](derive.md#derive) is declared by the call that
creates it, and a pattern can match it like any other attribute.

## A binding has one of four shapes { #bindings }

`:in` holds `$`, which stands for the database, and one **binding**
for each [input](query-inputs.md#inputs). The shape of a binding says
how its argument supplies values to the variables.

| Binding | Its argument | What it binds |
| --- | --- | --- |
| `?x` | One value | `?x` to the value. This is a **scalar** input. |
| `[?x ...]` | A [collection](query-inputs.md#collection-inputs) of values | `?x` to each element in turn |
| `[?x ?y]` | One [tuple](query-inputs.md#tuple-and-relation-inputs) | `?x` to its first item and `?y` to its second |
| `[[?x ?y]]` | A collection of tuples, which is a relation | `?x` and `?y` together, to each tuple in turn |

The entry `%` is no binding: its argument is a set of
[rules](query-rules.md#rules).

### The arguments must match `:in` exactly { #argument-values }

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
| Call to a [rule](query-rules.md#rules) | What the clauses of the rule need, once each head variable stands for its argument | What those clauses bind among the arguments |

`:find` and `:with` may name only variables that are bound by the end
of `:where`.

These rules are checked when the query is compiled, before any fact is
read. The type of an operand is checked later, when a match reaches
the clause. [Predicates and arithmetic](query-predicates.md#bound-before-use)
shows a query that breaks the rule and the message it gets.

The written order also decides how much work a query does, as
[How a query runs](execution.md#clause-order) describes. `d/q` can
read the columns in another order, as in
[late materialisation](execution.md#late-materialisation), and a
result never depends on that reordering.

## What `get-else` does with a bound output, and what it rejects { #get-else-refusals }

A [`get-else`](query-absence.md#get-else) binds the variable after
the call. Where that variable is already bound, the clause tests the
match and binds nothing. It keeps the match when the value, or the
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

The attribute can be a [derived attribute](derive.md). The entity can
be any bound value, and one that is not an entity ID gets the default.
A [lookup ref](values.md#lookup-refs) is such a value: the clause
reads it as the vector it is and does not resolve it. `d/entid` turns
a lookup ref into an ID before the query runs.

The forms below are rejected when the query is compiled.

* **A many-valued attribute.** An entity can hold several values of
  it, and the clause binds one. A pattern binds each of them, and
  [`missing?`](query-absence.md#missing) finds the entities with none.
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

## How a set of rules is checked, and the limits on calls { #rule-checks }

[Rules](query-rules.md#rules) are passed as any other
[input](#argument-values) is, so they are plain immutable data.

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

Inside `(not …)` a call has to name a rule of one definition whose
body is one pattern, since
[`not` holds one pattern](query-absence.md#negation). A variable
inside `not` must be bound already, so a variable of the rule's own,
and one that the call gives `_` for, is written `_` in the pattern.
The query below asks who reports to nobody. A rule whose pattern holds
such a variable in two positions is rejected inside `not`, since `_`
cannot say that the two hold the same value.

```clojure
(d/q '[:find ?name
       :in $ %
       :where [?e :name ?name] (not (reports-to ?e _))]
     db
     '[[(reports-to ?p ?boss) [?p :manager ?boss]]])
;; => #{["Maya"]}
```

## The limits of a pull expression { #pull-limits }

A [pull expression](query-pull.md#pull-in-find) puts the map of an
entity in each row. Two limits follow from that: the variable holds
an entity ID in every row, and a map in a set of rows has a greatest
depth.

### Every row must hold an entity ID, inside the window or not { #pulled-ids-in-every-row }

[A pulled variable must be bound to entity IDs](query-pull.md#pulled-ids).
The rule is about the rows that the query finds, so
[`:limit` and `:offset`](query-order.md#limit-and-offset) do not relax
it. They cut a window, and only the entities of the window are pulled,
yet a row outside the window with such a value throws all the same.
The window below holds no row at all.

```clojure
(try
  (d/q '[:find (pull ?name [:dept]) :where [_ :name ?name] :limit 0] db)
  (catch :default error (ex-message error)))
;; => "A pulled variable must be bound to entity IDs"
```

A [`get-else`](query-absence.md#get-else) default that feeds a pulled
variable must therefore be an entity ID itself. With
`[(get-else $ ?e :manager 0) ?m]` and `(pull ?m [:name])`, the default
0 is no ID: the query throws for an entity with no manager, and a view
rejects any transaction that leaves an entity without one.

### A map in a set of rows can nest only so deep { #pulled-map-depth }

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

A fresh query in the
[collection, the tuple or the scalar form](query-pull.md#pull-forms)
puts no map in a set, so it hashes none. It costs less than the
relation form for the same maps, as
[the comparison](datascript-benchmarks.md#forms) measures, and the
limit on depth does not apply to it: such a query returns a map of any
depth. So does a query with
[an order, a limit or an offset](query-order.md#order-and-limit) in
any form, since its result is a vector. A view keeps its rows as a set
in every form, so the limit holds for a view in every form, at one row
as at a thousand. A view with a window keeps the rows of the window
that way, and
[meets the limit when a row enters the window](views.md#pulled-columns).

## Values are compared in one fixed order { #order-of-values }

[`:order-by`](query-order.md#order-terms) compares the values of a
term. Values of one type are in the order of that type.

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

## What `:order-by`, `:limit` and `:offset` reject { #order-refusals }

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

## A view clause matches the rows of a view { #view-clauses }

A view clause such as `[(:view :eligible) ?e ?name]` matches the rows
of a [materialised view](views.md#composing-views) where a pattern
matches the facts of an attribute. The view must already exist in the
database being queried, and the clause gives one constant, variable or
`_` for each column of the view. A view clause can be a branch of an
[`or`](query-or.md#or), and a
[negation](query-absence.md#negation) holds one pattern or one view
clause.

## A view, a live query and a derived attribute take the same query { #same-query-elsewhere }

`d/q` computes its answer from the database it is given and keeps
nothing afterwards. `d/materialise` and a live query accept the same
query vector and keep its result current. The three are compared under
[choosing between `d/q`, a view and a live query](views.md#choosing).

* **Inputs and rules.** `d/materialise` takes inputs as `d/q` does and
  fixes them for the life of the [view](views.md#materialise). A query
  with rules is the query written out, so a
  [view](views.md#a-views-inputs-are-fixed) of it is maintained in the
  same way.
* **Clauses.** A view maintains a
  [negation](differential.md#negation), a
  [disjunction](differential.md#or) and an
  [optional value](differential.md#get-else) as it does any other
  clause.
* **Forms.** A [materialised view](views.md#forms) and a
  [live query](re-frame2.md#forms) accept every
  [form of `:find`](query-forms.md#find-forms), and make the value
  from the rows that `d/q` finds: the same values in a collection, and
  one row of the same result in a tuple or a scalar. The order of a
  collection is not defined, and it can differ between a fresh query
  and a view of the same query on the same database. A
  [derived attribute](derive.md#derive) is made of rows of an entity
  and a value, so its query is in the relation form.
* **Pull expressions.** A
  [materialised view](views.md#pulled-columns) and a
  [live query](re-frame2.md#pulled-columns) accept a pull expression
  and keep its maps current. A derived attribute does not, since it
  stores one value for each entity.
* **Order and limit.** A [view](views.md#windows) accepts
  `:order-by`, `:limit` and `:offset` and keeps its window current as
  transactions arrive.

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
  clauses. A predicate, an arithmetic expression, a `get-else` or a
  `missing?` inside `not` is rejected with a message that says what
  `not` takes.
* **Recursive rules.** A [rule](query-rules.md#recursive-rules)
  cannot call itself, directly or through another rule, so a query
  cannot recurse. The one recursive computation is the
  [transitive closure](recursion.md#closure) of a reference attribute,
  which `d/closure` maintains as an attribute that a pattern can
  match. Rules are given as data, not as a string to be read.
* **Functions.** A predicate or an expression uses one of the
  operators in [the table of clauses](#query-shape), with two
  operands. `get-else` and `missing?` are the only built-ins that read
  the database. A query cannot call a ClojureScript function or any
  other built-in, such as `get-some` or `ground`.

In `:in`:

* **More than one database.** `:in` names one database, `$`.
* **Nested bindings.** A binding has one of the
  [four shapes](#bindings). A binding inside a binding, such as
  `[[?x ?y] ...]` or `[?x [?y ...]]`, is rejected. So is a binding
  that names no variable and would ignore its argument: a lone `_`,
  `[_ ...]`, `[_ _]` and `[[_ _]]`.

In `:find`:

* **Other aggregates.** There are
  [six aggregate functions](aggregates.md#aggregate-functions) and no
  way to add one.

The sections that order are EvaCol's own, and they have a limit of
their own. [`:order-by`](query-order.md#order-terms) names elements of
`:find` and compares [values in one fixed order](#order-of-values), in
which strings go by code unit. An order by a computed key, an order
that ignores case and the order of a language are a sort in the
caller, and [a subscription](re-frame2.md#ordering) is the place for
it.
