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
row in the two tables below links to. The exact rules,
[every message that refuses a query](#messages) and the limits are
here.

The examples use the three employees of the staff table. `:manager`
is a [reference](eav.md#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; The three employees. Bob reports to Maya, and Nora reports to Bob.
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
| [View clause](view-composition.md#composing-views) | `[(:view :eligible) ?e ?name]` | Matches the rows of a materialised view. [Its rules](#view-clauses) are below. |

A query contains no code. Its operators are symbols that the engine
looks up in a fixed table, and the table holds only the operators of
the clauses above, the six
[aggregate functions](aggregate-functions.md#aggregate-functions) and `pull`.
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

### What an argument may be { #argument-values }

`d/q` takes one argument for each binding, in the order of `:in`.

* **The number of arguments equals the number of bindings.** One too
  few or one too many is an error, and a query without `:in` takes no
  arguments after the database.
* **A variable is named in `:in` once**, across all the bindings.
* **No argument is `nil`**, and none holds a `nil`.
* **A scalar** is a plain immutable value: a finite number, a string,
  a keyword, a boolean, a symbol or a UUID, or a ClojureScript vector,
  list, set or map of those. `NaN`, an infinity, a JavaScript array, a
  JavaScript object and a lazy sequence are rejected. So is a sorted
  map, alone or inside another value, as it is
  [when it is stored](values.md#schema): `(into {} m)` gives a plain
  map with the same entries.
* **A collection** is a ClojureScript collection or a sequence. A
  vector, a list and a set are accepted, and so is a sequence such as
  the result of `map`, `filter`, `keys` or `range`. A map is accepted
  too, and its elements are its `[key value]` entries. `nil`, a
  string, a number, a keyword and a JavaScript array or object are not
  collections, and each is an error. Each element is a plain immutable
  value by the rule for a scalar.
* **A tuple** is a vector, a list or any other sequence, with an item
  for each position of its binding. Items past the last position are
  ignored, and an argument with too few items is an error. A `_` in a
  tuple or a relation binding passes over its position, and at least
  one position names a variable.
* **A relation** is a collection by the rule above, and each of its
  tuples is a vector, a list or a sequence.
* **A collection, a tuple and a relation are copied** into a vector on
  each call, so a sequence has to end: an endless one never returns.

The call below gives one argument to a query that names two inputs.

```clojure
;; Two inputs are named, and one argument is given.
(try
  (d/q '[:find ?name
         :in $ ?dept ?minimum
         :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)] [?e :name ?name]]
       db :sales)
  (catch :default error (ex-message error)))
;; => "Expected :find, :where and one argument for each :in binding"
```

## What each kind of clause needs bound, and what it binds { #clause-order }

The clauses of `:where` are checked in the order they are written,
each against the variables that `:in` and the clauses before it have
bound. [Predicates and arithmetic](query-predicates.md#bound-before-use)
explains the rule and shows a query that breaks it, with the message
it gets. The table gives the requirement of each kind of clause.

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

A query that breaks one of these requirements is refused when it is
compiled, whatever the database holds. The type of an operand is no
part of that check: it is tested each time a match reaches the
clause.

[How a query runs](execution.md#order-costs) says what the written
order costs. `d/q` can read the columns in another order, as in
[late materialisation](execution-results.md#late-materialisation), and a
result never depends on that reordering.

## What `get-else` does with a bound output, and what it rejects { #get-else-refusals }

A [`get-else`](query-absence.md#get-else) binds the variable after
the call. Where that variable is already bound, the clause tests the
match and binds nothing. It keeps the match when the value, or the
default where there is no value, equals what the variable holds. The
query below asks who has entity 101 as their manager when a missing
manager counts as 101.

```clojure
;; Who has 101 as their manager, when a missing manager counts as 101.
(d/q '[:find ?name
       :in $ ?boss
       :where [?e :name ?name] [(get-else $ ?e :manager 101) ?boss]]
     db 101)
;; => #{["Maya"] ["Bob"]}
```

The attribute can be a [derived attribute](derive.md). The entity can
be any bound value, and one that is not an entity ID gets the default.
A [lookup ref](lookup-refs.md#lookup-refs) is such a value: the clause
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
;; The get-else stands before the pattern that binds ?e.
(try
  (d/q '[:find ?e ?boss :where [(get-else $ ?e :manager 0) ?boss] [?e :name _]] db)
  (catch :default error (ex-message error)))
;; => "get-else needs a bound entity"
```

## An `or-join` that lists no variable is a test of the database { #or-join-test }

The vector of an [`or-join`](query-or.md#or-join) can list nothing.
Such an `or-join` shares no variable with the rest of the query, so
its answer is the same for every match that reaches it. If some branch
has a match, every match that reaches the `or-join` goes on, once. If
none has, no match does. The first query below returns every name
because somebody earns more than 110,000. The second returns none,
since nobody is in Legal and nobody earns 1.

```clojure
;; Somebody earns more than 110,000, so every name is returned.
(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [] (and [?p :salary ?pay] [(> ?pay 110000)]))]
     db)
;; => #{["Maya"] ["Bob"] ["Nora"]}

;; Nobody is in Legal and nobody earns 1, so none is.
(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [] [?p :dept :legal] [?p :salary 1])]
     db)
;; => #{}
```

## What a call to a rule becomes, how rules are checked, and the limits on calls { #rule-checks }

[Rules](query-rules.md#rules) are passed as any other
[input](#argument-values) is, so they are plain immutable data.

**What a call becomes.** A call to a rule of one definition becomes
the clauses of that definition. Inside an `or`, where the definition
has variables of its own, those clauses stand in an `or-join` that
keeps the variables to their branch. A call to a rule of
[several definitions](query-rules.md#rule-definitions) becomes an
[`or-join`](query-or.md#or-join) that lists the variables of the call
and has a branch for each definition. When every argument of such a
call is a constant, the `or-join` lists nothing, and the call is
[a test of the database](#or-join-test): with the two definitions of
`senior` that the lesson gives, `(senior 101)` lets every match
through when Maya, who is entity 101, is senior. A call may begin
with `$` for the database: `($ well-paid ?e)` means what
`(well-paid ?e)` means. Outside `not`, a `_` given as an argument
leaves the variable of the head one variable of the rule's own, so
its occurrences in the body still join with each other.

**What is kept between calls.** `d/q` keeps the steps it compiled for
a query and a set of rules, and
[finds them again](execution-reference.md#rules-kept) at once when a later
call passes the same query and the same rules object. A set of rules
that is built again for each call is compared with the one kept, item
by item.

**How a set of rules is checked.** The check has two parts. The head
of every definition is checked when a query that takes the set is
compiled. A definition with a constant in its head, with a head
variable that its body never uses, or with a name that the language
uses already, such as `or`, is rejected whether or not the query calls
it. A body is checked only where a call puts its clauses into a query,
so a mistake in the body of a rule that the query never calls goes
unnoticed. A call is rejected when no rule has its name, when it gives
the wrong number of arguments, and when an argument is a list, since a
call does not evaluate its arguments. An error in a clause that a rule
gave names the rule whose body holds the clause.

**A head that begins with a vector.** The head of a definition can
begin with a vector of variables, as in
`[(paid-in [?least ?dept] ?e) …]`. Datomic writes in that vector the
variables that must arrive bound. EvaCol accepts the form and reads
the variables of the vector as head variables like the ones after it,
in the order written, so a call gives one argument for each:
`(paid-in 100000 ?dept ?e)`. The vector adds no check of its own. What
a call needs bound is
[what the clauses of the body need](#clause-order), which in the rule
below is `?least`, for its predicate. `?dept` stands in the vector
too, and the call below gives it a variable that nothing has bound.
The call binds it. The vector is the first item after the name, holds
at least one variable, and is the only vector of the head.

```clojure
;; The call gives 100000 for ?least. ?dept stands in the vector too, and
;; the call binds it.
(d/q '[:find ?name ?dept
       :in $ %
       :where (paid-in 100000 ?dept ?e) [?e :name ?name]]
     db
     '[[(paid-in [?least ?dept] ?e)
        [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?least)]]])
;; => #{["Maya" :engineering] ["Nora" :sales]}
```

**The limits.** A call can stand at most 100 rules deep, and one query
can replace at most 1,000 calls, a number that rules of several
definitions reach quickly when they call one another, because each
definition repeats the calls of its body.

**A call inside `not`.** `(not …)` takes one pattern, so a call can
stand inside it only where the call becomes one: the rule has
[one definition, and its body is one pattern](query-rules.md#rule-definitions).
A variable inside `not` must be bound already, so a variable of the
rule's own, and one that the call gives `_` for, is written `_` in the
pattern. The query below asks who reports to nobody. A rule whose
pattern holds such a variable in two positions is rejected inside
`not`, since `_` cannot say that the two hold the same value.

```clojure
;; Who reports to nobody: a call inside not.
(d/q '[:find ?name
       :in $ %
       :where [?e :name ?name] (not (reports-to ?e _))]
     db
     '[[(reports-to ?p ?boss) [?p :manager ?boss]]])
;; => #{["Maya"]}
```

## What an aggregate term holds, and how `sum` and `avg` add { #aggregate-rules }

An [aggregate term](aggregates.md#groups) is a list of two items in
`:find`: the name of one of the
[six functions](aggregate-functions.md#aggregate-functions), then a
variable that `:in` or `:where` binds. A list of another shape is no
aggregate term. A name outside the six, a constant or `_` in place of
the variable, a variable that nothing binds, a list of one item, and a
list of three that is no pull expression are each refused when the
query is compiled, with `Invalid :find term or unbound variable`.

**The basis.** The [basis](aggregates.md#basis) holds each of these
variables once: the plain variables of `:find`, the entity variable
of each pull expression in `:find`, the argument of each aggregate,
and the variables of [`:with`](aggregates.md#with). `:with` holds
variables that `:in` or `:where` binds, and nothing else.

**The values.** `count` and `count-distinct` take values of any type.
The other four functions refuse a value that is not a finite number,
with `Expected a finite aggregate number`. The type of a value is no
part of the check made when the query is compiled. It is tested
when a row reaches the function, so a query that asks for the greatest
of a column of strings is refused only once it has a row. A view makes
the same test on each row that a transaction brings it, and
[rejects the transaction](view-transactions.md#views-can-reject-a-transaction)
whose row fails.

### An exact total is a number or a `BigInt` { #aggregate-totals }

[`sum` and `avg`](aggregate-functions.md#numeric-behaviour) add the
values of a group into one total. A **safe integer** is a whole number
below 2⁵³ in size, which is what JavaScript's `Number.isSafeInteger`
accepts. While every value and the total are safe integers, the
total is an ordinary number, and the engine uses ordinary addition and
subtraction. Otherwise the total is a JavaScript `BigInt`. Binary64 is
the 64-bit floating-point format of a JavaScript number. Every finite
binary64 number is an integer multiple of 2⁻¹⁰⁷⁴, and the `BigInt`
holds the total as a whole number of those units. A total that comes
back to a safe integer becomes an ordinary number again.

The result is made from the total in one rounding, to the nearest
binary64 value, and a result that lies halfway between two of them
goes to the one with the even significand. `sum` rounds the total, and
`avg` rounds the total divided by the number of rows.

[A view](maintain-aggregates.md#exact-totals) keeps the total of each
group between transactions and subtracts from it.

### Only a result that rounds to infinity is refused { #aggregate-overflow }

A total can pass the range of binary64 as long as the result that is
asked for lies inside it. In the example below both readings are the
largest finite binary64 number. Their exact total is outside the
range. The average is inside it and is returned. The sum is not, and
throws.

```clojure
;; Two readings, each the largest finite binary64 number.
(def extremes
  (d/db-with (d/empty-db {:reading {:type :double}})
             [{:db/id 1 :reading 1.7976931348623157e308}
              {:db/id 2 :reading 1.7976931348623157e308}]))

;; The average is inside the range.
(d/q '[:find (avg ?x) :with ?e :where [?e :reading ?x]] extremes)
;; => #{[1.7976931348623157e308]}

;; The sum is outside it.
(try
  (d/q '[:find (sum ?x) :with ?e :where [?e :reading ?x]] extremes)
  (catch :default error (ex-message error)))
;; => "Expected a finite aggregate number"
```

### The exactness is of the addition, not of the values { #aggregate-exactness }

The values already have binary64 precision. A `0.1` stored in a
`:double` attribute is the binary64 number nearest to one tenth, and
an exact total of such numbers is not a decimal total. For decimal
currency, store integer units such as cents and keep the returned
total within the range of safe integers.

The exact total belongs to `sum` and `avg`. An
[arithmetic expression](query-predicates.md#arithmetic) in `:where` is
ordinary JavaScript arithmetic.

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
yet a row outside the window whose value is not an entity ID throws
all the same. The window below holds no row at all.

```clojure
;; :limit 0 leaves no row in the window, and the query still throws.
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
[recursive pattern](pull-recursion.md#recursion) lets the data decide how deep a
map nests, and a map some thousands of levels deep is too deep for the
stack: from about 1,500 levels in a development build and 3,000 in a
release build on V8. The query then throws
`A pulled map nests too deep for a row`, with the pattern in the
message. A fresh query whose rows are a set meets the limit in a
result of more than eight rows, since a smaller set compares its rows
and hashes none. It meets it in a single row too when the deep part of
the map lies below a set of more than eight maps inside it: that set
hashes its maps as the row is pulled. A view
meets it whatever its size: it hashes each map as the map enters, so
`d/materialise` throws for a map that deep, and the view rejects the
transaction that would nest one that deep. A recursion with a depth,
such as `{:manager 100}`, keeps the map shallow, and `d/pull` puts no
map in a row: it returns a chain of 20,000 entities whole, which is
the longest that the tests follow.

A fresh query in the
[collection, the tuple or the scalar form](query-pull.md#pull-forms)
puts no map in a set, so it hashes none. It costs less than the
relation form for the same maps, as
[the comparison](datascript-benchmarks.md#forms) measures, and the
limit on depth does not apply to it: such a query returns the map that
`d/pull` returns, of any depth. So does a query with
[an order, a limit or an offset](query-order.md#order-and-limit) in
any form, since its result is a vector. Each of them throws what
`d/pull` throws,
`A set of pulled maps nests too deep to compare`, for
[two maps of nine keys or more in one set, each above a long chain](pull-reference.md#recursion-rules).
A view keeps its rows as a set
in every form, so the limit holds for a view in every form, at one row
as at a thousand. A view with a window keeps the rows of the window
that way, and
[meets the limit when a row enters the window](view-reference.md#pulled-column-limits).

## Values are compared in one fixed order { #order-of-values }

[`:order-by`](query-order.md#order-terms) compares the values of a
term. Values of one type are in the order of that type.

| Type | Order |
| --- | --- |
| Booleans | `false`, then `true`. |
| Numbers | Numeric order. An entity ID is a number. |
| Strings | By UTF-16 code unit, as JavaScript's `<` compares them. Every capital letter comes before every small letter, so `"Zed"` comes before `"adam"`, and no locale is applied. |
| Keywords | By the full name as a string, namespace included: `:a/k` comes before `:k`. |
| Symbols | By the full name as a string, namespace included, as keywords are. |
| UUIDs | By the text of the UUID as a string. |
| Vectors and lists | Element by element. Of two that begin alike, the shorter comes first. |
| Sets and maps | A set by its elements in order, a map by its entries in the order of their keys. |

A column of an [`:any` attribute](values.md#schema) can hold values of
several types. They are placed by type first, in this order: booleans,
numbers, strings, keywords, symbols, UUIDs, vectors and lists, sets,
then maps.

Strings have no other order. No clause computes a string, so a query
cannot order by a name in lower case unless an attribute holds it. An
application that needs an order that ignores case, or the order of a
language, either stores the key to sort by in an attribute of its own
and orders by that, or leaves `:order-by`, `:limit` and `:offset` out
and [sorts the result where it is used](live-lists.md#ordering).

## Each message, its cause and where it is explained { #messages }

A query that is refused throws an error, and `ex-message` gives the
text in the first column. The tables hold every message that `d/q`,
`d/materialise`, a live query or `d/derive` gives for a query. Where
a message takes a name, a number or a form from the query, the table
shows it with an example in that place, such as the rule `paid` or
the variable `?least`.

Most refusals are found when the query is compiled, before any fact
is read. The others are found while the query runs, and their causes
speak of a match or a row.

### The query as a whole { #messages-query }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Queries must be vectors` | The query is a list, or some other value that is not a vector. | [Sections](#query-shape) |
| `Missing query section` | A value stands before the first keyword of the query. | [Sections](#query-shape) |
| `Unexpected or duplicate query section` | A section is written twice, or a keyword that names no section stands before any section or in `:find`, `:with`, `:in` or `:where`. | [Sections](#query-shape) |
| `Expected :find, :where and one argument for each :in binding` | `:find` or `:where` is missing or empty, `:in` does not begin with `$`, or the arguments are more or fewer than the bindings. | [What an argument may be](#argument-values) |
| `Queries and inputs must use immutable finite values` | The query or an argument holds `nil`, `NaN`, an infinity, a JavaScript array or object, a sorted map, or another value that is not plain immutable data. | [What an argument may be](#argument-values) |
| `Invalid computed query form` | A list of the query or of its rules is a sequence that a program computed, and it has more than 1,024 items. | [Sections](#query-shape) |
| `A variable cannot be named ?x@1, since @ marks the names that a rule and an or-join give the variables they keep to themselves` | A variable of the query or of its rules has `@` in its name. No reader produces such a name, so a program built it, as `(symbol "?x@1")` does. A symbol of such a name inside a constant vector is refused as well. | [`or-join`](query-or.md#or-join) |

### `:in` and the arguments { #messages-in }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]` | A binding has another shape: a second database, one binding inside another, or one that names no variable, such as `_` or `[_ ...]`. | [Bindings](#bindings) and [what the language omits](#limits) |
| `An :in variable is bound twice` | Two bindings name one variable, or one binding names it twice. | [What an argument may be](#argument-values) |
| `% is given twice in :in. A query takes one set of rules` | `:in` holds `%` more than once. | [Rules](query-rules.md#rules) |
| `A collection input must be a collection or a sequence, such as a vector, a set or the result of map` | The argument of `[?x ...]` or of `[[?x ?y]]` is `nil`, a string, a number, a keyword or a JavaScript array or object. | [Collection inputs](query-inputs.md#collection-inputs) |
| `A tuple input must be a vector, a list or a sequence with a value for each position` | The argument of `[?x ?y]`, or a tuple of a relation, is not a vector, a list or a sequence, or it has fewer items than the binding has positions. | [What an argument may be](#argument-values) |

### Patterns and view clauses { #messages-patterns }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected [entity known-attribute value]` | A pattern names an attribute that the schema does not declare, has a variable as its attribute, or has two positions or four. | [Patterns](query-patterns.md#patterns) |
| `Expected a fact pattern` | A clause is neither a vector nor a list that the language reads: a number or a map, `(not …)` around two clauses, or `not-join`. | [What the language omits](#limits) |
| `Unknown view or invalid tuple width` | A view clause names a view that the database does not hold, or gives more or fewer terms than the view has columns. | [View clauses](#view-clauses) |
| `A view with a pulled column cannot be read by a view clause` | A view clause names a view whose query has a pull expression. | [What a pulled column rules out](view-pull.md#pulled-column-rules) |
| `A view with an order, a limit or an offset cannot be read by a view clause` | A view clause names a view whose query has `:order-by`, `:limit` or `:offset`. | [A view is one window](view-windows.md#one-window) |

### Predicates and arithmetic { #messages-predicates }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected a binary predicate or an arithmetic expression with a fresh output` | A predicate or an expression is not well formed. Its operator is not one of the language's, it has more or fewer than two operands, an operand is a variable that is not yet bound, a predicate has an output, or the output of an expression is missing, is no variable or is already bound. A call to any other function gets this message too. | [A clause can use only what earlier clauses bound](query-predicates.md#bound-before-use) |
| `Expected numeric operands` | A match reached `<`, `<=`, `>`, `>=` or an arithmetic expression with an operand that is not a number. | [Predicates](query-predicates.md#predicates) |
| `Expected two strings` | A match reached a text predicate with an operand that is not a string. | [Text predicates](query-predicates.md#text-predicates) |
| `Non-finite arithmetic result` | A match reached an expression that divides by zero, or whose result is too large for a JavaScript number. | [Arithmetic](query-predicates.md#arithmetic) |

### Negation, `missing?` and `get-else` { #messages-absence }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Negation requires bound variables or wildcards. Nil is not a fact.` | A variable in the pattern of a `not` is bound neither by `:in` nor by an earlier clause. | [Negation](query-absence.md#negation) |
| `not takes a pattern, such as (not [?entity :attribute ?value]). A predicate, an arithmetic expression or get-else cannot stand inside it` | A `not` holds a predicate, an arithmetic expression or a `get-else`. | [Negation](query-absence.md#negation) |
| `not takes a pattern. The negation of [(missing? $ ?entity :attribute)] is the pattern [?entity :attribute _]` | A `not` holds a `missing?`. | [`missing?`](query-absence.md#missing) |
| `Expected [(missing? $ ?entity :attribute)]` | A `missing?` does not hold `$`, an entity and an attribute and nothing more, or an output follows it. | [`missing?`](query-absence.md#missing) |
| `missing? needs a known attribute` | The attribute of a `missing?` is not declared, or is the name of a view. | [`missing?`](query-absence.md#missing) |
| `missing? needs a bound entity` | The entity of a `missing?` is `_` or a variable that is not yet bound. | [`missing?`](query-absence.md#missing) |
| `Expected [(get-else $ ?entity :attribute default) ?value]` | A `get-else` does not hold `$`, an entity, an attribute and a default and nothing more, or it is not followed by exactly one output. | [What `get-else` rejects](#get-else-refusals) |
| `get-else needs a known attribute` | The attribute of a `get-else` is not declared, or is the name of a view. | [What `get-else` rejects](#get-else-refusals) |
| `get-else needs a single-valued attribute. A pattern binds each value of a many-valued one` | The attribute of a `get-else` is many-valued. | [What `get-else` rejects](#get-else-refusals) |
| `get-else needs a bound entity` | The entity of a `get-else` is `_` or a variable that is not yet bound. | [What `get-else` rejects](#get-else-refusals) |
| `The default of get-else is a value or a bound variable` | The default is a variable that is not yet bound, or `_`. | [What `get-else` rejects](#get-else-refusals) |
| `get-else binds a variable` | The output of a `get-else` is not a variable. | [What `get-else` rejects](#get-else-refusals) |
| `get-some is not supported. [(get-else $ ?entity :attribute default) ?value] binds the value of one attribute, or a default` | A clause calls `get-some`. | [What `get-else` rejects](#get-else-refusals) |

### `or` and `or-join` { #messages-or }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected at least one branch` | An `or` or an `or-join` has no branch. | [`or`](query-or.md#or) |
| `Expected (and clause …)` | An `(and)` group holds no clause. | [`or`](query-or.md#or) |
| `An (and …) group is only a branch of or` | An `(and …)` group stands in `:where` outside any `or`. | [`or`](query-or.md#or) |
| `Every branch of or must bind the same variables` | A variable that the `or` is the first to bind is bound by some of its branches and not by others. | [`or`](query-or.md#or) |
| `Expected (or-join [?variable …] branch …)` | The vector of an `or-join` is missing, lists a variable twice or holds something that is not a variable, such as the vector of required variables in `(or-join [[?x] ?y] …)`. | [`or-join`](query-or.md#or-join) |
| `Every branch of or-join must bind each listed variable that is not yet bound` | A listed variable that nothing has bound yet is left unbound by a branch. | [`or-join`](query-or.md#or-join) |
| `A branch of or-join uses ?least from outside it. List a variable in the vector of the or-join to use its value in a branch` | A branch needs the value of a variable that is bound outside the `or-join` and that the vector does not list. | [`or-join`](query-or.md#or-join) |

### Rules and calls { #messages-rules }

| Message | Cause | Explained in |
| --- | --- | --- |
| `(well-paid …) reads as a call to a rule, and the query was given no rules. Pass them as an input, with :in $ % and the rules after the database` | A clause is a list that begins with a name, and `:in` has no `%`. | [Rules](query-rules.md#rules) |
| `Rules are a vector of definitions, each [(name ?variable …) clause …]` | The argument of `%` is not a vector or a list of definitions. | [How rules are checked](#rule-checks) |
| `A rule is [(name ?variable …) clause …], with at least one variable and one clause` | A definition has no name, no variable in its head or no clause in its body. | [How rules are checked](#rule-checks) |
| `A rule cannot be named or, which a query reads as its own word` | A rule is named `and`, `or`, `or-join`, `not`, `not-join`, `$`, `%`, `_`, `.` or `...`. | [How rules are checked](#rule-checks) |
| `The head of rule paid can begin with a vector of the variables that arrive bound, as in [(paid [?a ?b] ?c) …]. The vector comes first and holds at least one variable` | The vector of a head is empty, is not the first item after the name, or holds a vector. | [A head that begins with a vector](#rule-checks) |
| `The head of rule paid lists each of its variables once, and holds no constant. A value is tested in the body, as in [(= ?x 1)], or given by the call` | A head holds a constant, or one variable twice. | [How rules are checked](#rule-checks) |
| `A clause of a rule is a vector or a list. Rule paid holds :salary` | A body holds something that is neither, such as a keyword. | [How rules are checked](#rule-checks) |
| `Rule paid lists ?x in its head, and no clause of its body uses it` | A variable of a head stands in no clause of its body. | [How rules are checked](#rule-checks) |
| `Rule paid is defined with 1 and with 2 arguments. Every definition of a rule takes the same number` | Two definitions of one name list different numbers of variables. | [Several definitions](query-rules.md#rule-definitions) |
| `After $ a call names its rule, as in ($ rule ?x)` | A call that begins with `$` has no name after it. | [How rules are checked](#rule-checks) |
| `No rule is named paid. The rules given are: senior, well-paid` | A call names a rule that the set does not define. | [How rules are checked](#rule-checks) |
| `Rule well-paid takes 1 argument, and this call gives 2` | A call gives more or fewer arguments than the head has variables. | [How rules are checked](#rule-checks) |
| `An argument of a call is a variable, a constant or _. (inc ?x) is a list, and a call does not evaluate one` | An argument of a call is a list. | [How rules are checked](#rule-checks) |
| `Rule above calls itself, through above → above. A call is replaced by the clauses of its rule, so a rule cannot be recursive. d/closure maintains every pair that a reference attribute reaches in one or more steps` | A rule reaches itself, directly or through other rules. | [A rule cannot call itself](query-rules.md#recursive-rules) |
| `The call to rule a is more than 100 rules deep, under a → b → c → d → …. A chain of rules that long is not supported` | A call stands more than 100 rules deep. | [The limits on calls](#rule-checks) |
| `The rules of this query come to more than 1,000 calls once each call is replaced by its clauses. A rule of several definitions that calls another multiplies the clauses. The count ran out in rule senior` | One query replaces more than 1,000 calls. | [The limits on calls](#rule-checks) |
| `not takes one pattern, so a rule called inside it has one definition whose body is one pattern, such as [(flagged ?e) [?e :flag true]]` | A call inside `not` names a rule of several definitions, or one whose body is not a single pattern. | [A call inside `not`](#rule-checks) |
| `A rule called inside not gives one pattern, in which a variable of its own or one that the call leaves blank is written _. ?x stands twice in [?x :manager ?x], and _ cannot say that the two are the same` | Inside `not`, the pattern of the rule holds one such variable in two positions. | [A call inside `not`](#rule-checks) |
| `Expected [entity known-attribute value]. The clause comes from a call to rule well-paid` | Any message of these tables, for a clause that the body of a rule gave. The sentence that names the rule is added to it. | [How rules are checked](#rule-checks) |

### `:find`, its forms and the names of a row { #messages-find }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected :find, :where and one argument for each :in binding` | `:find` names nothing to return. It is the message of [the query as a whole](#messages-query) for a section that is missing or empty. | [The result](query-patterns.md#results) |
| `Invalid :find term or unbound variable` | A term of `:find` is a variable that neither `:in` nor `:where` binds, a list that is neither an aggregate term nor a pull expression, or something that is no term. | [The result](query-patterns.md#results) and [aggregate terms](#aggregate-rules) |
| `A collection form such as [?name ...] or a tuple form such as [?name ?age] is the whole of :find` | A collection or a tuple form stands beside another term. | [Forms](query-forms.md#find-forms) |
| `The scalar form is one element and then a dot, as in [:find ?name . :where …]` | The dot that ends `:find` follows more than one term, no term, or something that is no term. | [Forms](query-forms.md#find-forms) |
| `A dot ends the scalar form, which is one element and then the dot, as in [:find ?name . :where …]` | A dot stands in `:find` and does not end it. | [Forms](query-forms.md#find-forms) |
| `The collection form is one element and then ..., as in [:find [?name ...] :where …]` | A vector that ends in `...` holds more than one term, or none. | [Forms](query-forms.md#find-forms) |
| `... ends the collection form, which is a vector of one element and then ..., as in [:find [?name ...] :where …]` | `...` stands in `:find` outside a vector. | [Forms](query-forms.md#find-forms) |
| `The tuple form holds the elements of one row, as in [:find [?name ?age] :where …]` | The vector of a tuple form is empty, or holds something that is no term. | [Forms](query-forms.md#find-forms) |
| `A dot ends :find in the scalar form, so it goes before :with, as in [:find (sum ?pay) . :with ?e :where …]` | A dot stands in `:with`. | [`:with`](aggregates.md#with) |
| `Unbound variable in :with` | `:with` names a variable that neither `:in` nor `:where` binds, or holds something that is no variable. | [`:with`](aggregates.md#with) |
| `Expected a finite aggregate number` | A row reached `sum`, `avg`, `min` or `max` with a value that is not a finite number, or a sum is too large for a JavaScript number. | [The six aggregate functions](aggregate-functions.md#aggregate-functions) and [a result that rounds to infinity](#aggregate-overflow) |
| `Expected one of :keys, :strs and :syms, since a row becomes one map` | A query has two of the three sections. | [Rows as maps](query-forms.md#return-maps) |
| `:keys takes a symbol for each :find element, as in :keys name age` | A name is not a symbol. | [Rows as maps](query-forms.md#return-maps) |
| `:keys takes a symbol for each :find element, as in :keys name age, and :name is not a section of a query` | A name is written as a keyword, which is read as a section. | [Rows as maps](query-forms.md#return-maps) |
| `:keys takes one name for each :find element: 2 here, and 1 given` | There are more or fewer names than terms of `:find`. | [Rows as maps](query-forms.md#return-maps) |
| `:keys names each position once, since two positions cannot share a key` | A name is given twice. | [Rows as maps](query-forms.md#return-maps) |
| `:keys, :strs and :syms name the positions of a row, so they go with rows or with the tuple form. The scalar form gives a value, not a row` | A section of names stands with the scalar or the collection form. | [Rows as maps](query-forms.md#return-maps) |

The messages of `:strs` and `:syms` begin with their own keyword.
These messages call a term of `:find` an element.

### Pull expressions { #messages-pull }

| Message | Cause | Explained in |
| --- | --- | --- |
| `Expected (pull ?entity pattern) in :find` | A pull expression does not hold a variable and a pattern, with or without `$` before them. | [Pull in a query](query-pull.md#pull-in-find) |
| `A pull pattern is a vector, or an :in variable that is given one` | The pattern is neither a vector nor an `:in` variable bound to one vector. | [Pull in a query](query-pull.md#pull-in-find) |
| `A pulled variable must be bound to entity IDs` | A row, inside the window or outside it, holds a value that is not an entity ID in a pulled column. | [Pulled IDs](query-pull.md#pulled-ids) and [every row](#pulled-ids-in-every-row) |
| `A pulled map nests too deep for a row, which is hashed and compared. Give the recursion a depth, as in {:leader 100}, or read the entity with d/pull. Pattern: [:name {:manager ...}]` | A row of a set holds a map that a recursive pattern nested some thousands of levels deep. | [The depth of a pulled map](#pulled-map-depth) |
| `A set of pulled maps nests too deep to compare. Give the recursion a depth, as in {:manager 100}.` | A query in a form that takes a map of any depth pulled a set in which two maps of nine keys or more each hold a chain some thousands of levels deep, as `d/pull` would. | [The depth of a pulled map](#pulled-map-depth) and [the rules of a recursive key](pull-reference.md#recursion-rules) |

A pull pattern that is wrong gets the message that
[`d/pull`](pull-reference.md#messages) gives for it. One that holds a
value that [no query may hold](#argument-values), such as a sorted
map, is refused with the rest of the query before the pattern is read,
with `Queries and inputs must use immutable finite values`.

### `:order-by`, `:limit` and `:offset` { #order-refusals }

| Message | Cause | Explained in |
| --- | --- | --- |
| `An :order-by term must be an element of :find. Add it to :find to order by it` | An order term names something that is not a term of `:find`. | [Order terms](query-order.md#order-terms) |
| `An :order-by term is an element of :find, or [element :asc] or [element :desc]` | An order term is a vector that is not a term with `:asc` or `:desc`, or it is `nil`. | [Order terms](query-order.md#order-terms) |
| `An :order-by term with a direction is written in brackets, as in [?pay :desc]` | A direction stands after an order term and outside brackets, as in `:order-by ?pay :desc`. | [Order terms](query-order.md#order-terms) |
| `An :order-by term is an element of :find, or [element :asc] or [element :desc], and :pay is not a section of a query` | Another keyword stands as an order term, as in `:order-by :pay`. | [Order terms](query-order.md#order-terms) |
| `A pulled column has no order. Order by a variable of :find` | An order term names a pull expression. | [Order terms](query-order.md#order-terms) |
| `An :order-by names each element once` | Two order terms name one term of `:find`. | [Order terms](query-order.md#order-terms) |
| `Expected at least one term after :order-by` | `:order-by` holds no order term. | [Order terms](query-order.md#order-terms) |
| `:limit takes a whole number, zero or more, or an :in variable that is given one` | A limit is negative, not whole, not a number, `nil` or missing, or it is a variable that `:in` does not bind to one value. | [`:limit` and `:offset`](query-order.md#limit-and-offset) |
| `:limit takes a whole number, zero or more, or an :in variable that is given one, and :all is not a section of a query` | A keyword stands as a limit, as in `:limit :all`. | [`:limit` and `:offset`](query-order.md#limit-and-offset) |
| `:offset takes a whole number, zero or more, or an :in variable that is given one` | The same faults in an offset. | [`:limit` and `:offset`](query-order.md#limit-and-offset) |
| `:offset takes a whole number, zero or more, or an :in variable that is given one, and :all is not a section of a query` | A keyword stands as an offset. | [`:limit` and `:offset`](query-order.md#limit-and-offset) |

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
has one. Both are among
[the conditions that an order sets on a view](view-reference.md#window-conditions).

### A query given to `d/derive` { #messages-derive }

| Message | Cause | Explained in |
| --- | --- | --- |
| `A derived attribute is made of [entity value] rows. Write :find ?entity ?value, with no collection, tuple or scalar form and no :keys, :strs or :syms` | The query is in the collection, the tuple or the scalar form, or names the positions of its rows. | [What `d/derive` refuses](view-reference.md#derive-and-closure) |
| `Derived attributes require [entity value] results` | `:find` has more or fewer than two terms. | [`d/derive`](derive.md#derive) |
| `A derived attribute cannot hold a pulled map` | A term of `:find` is a pull expression. | [`d/derive`](derive.md#derive) |
| `A derived attribute cannot have an order, a limit or an offset` | The query has `:order-by`, `:limit` or `:offset`. | [The conditions of an order](view-reference.md#window-conditions) |

## A view clause matches the rows of a view { #view-clauses }

A view clause such as `[(:view :eligible) ?e ?name]` matches the rows
of a [materialised view](view-composition.md#composing-views) where a pattern
matches the facts of an attribute. The view must already exist in the
database being queried, and the clause gives one constant, variable or
`_` for each column of the view. A view clause can be a branch of an
[`or`](query-or.md#or), and a
[negation](query-absence.md#negation) holds one pattern or one view
clause.

## Which parts of a query a view, a live query and a derived attribute take { #same-query-elsewhere }

`d/q` computes its answer from the database it is given. It keeps no
result: a second call computes the answer again. `d/materialise`, a
live query and `d/derive` take a query vector as `d/q` does and keep
its result current. `d/q`, a view and a live query are compared under
[choosing between `d/q`, a view and a live query](view-reference.md#choosing).

The columns for `d/materialise` and for a live query say only whether
each takes the part. The view reference says
[what each part may be in a view](view-reference.md#query-parts), and
the live query reference
[what each may be in a live query](live-cost.md#query-parts), with
the limits and where each is taught.

| Part of a query | `d/materialise` | Live query | `d/derive` |
| --- | --- | --- | --- |
| Inputs and rules | Yes, fixed when the view is made | Yes, as arguments of the subscription | Yes, [fixed when the attribute is defined](derive.md#inputs) |
| Aggregates | Yes | Yes | Yes, as the value of each entity: `:find ?boss (count ?e)` |
| Negation | Yes | Yes | Yes |
| Disjunction | Yes | Yes | Yes |
| Optional value | Yes | Yes | [Yes](derive.md#derive) |
| The forms of `:find` and the names of a row | Every form | Every form | [No](view-reference.md#derive-and-closure). The query is in the relation form and has [two terms, an entity and its value](derive.md#derive). |
| Pull expression | Yes | Yes | [No](derive.md#derive) |
| `:order-by`, `:limit` and `:offset` | Yes | Yes | [No](view-reference.md#derive-and-closure) |

Each row of a derived attribute's query becomes a fact of that
attribute, which is why the query returns rows of an entity and a
plain value, with no form, no pulled map and no order.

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
nothing. [`d/entid`](lookup-refs.md#lookup-refs) turns a lookup ref into an
ID before the query runs.

```clojure
;; (* 12 10000) is a list, and it is not evaluated.
(d/q '[:find ?e :where [?e :salary ?pay] [(= ?pay (* 12 10000))]] db)
;; => #{}
;; A lookup ref in the entity position is not resolved.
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
  `not` takes. A comparison is negated by its opposite. A
  [text predicate](query-predicates.md#text-predicates) has no
  opposite, so `:where` cannot negate one.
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
  [six aggregate functions](aggregate-functions.md#aggregate-functions) and no
  way to add one.

The sections that order are EvaCol's own, and they have a limit of
their own. [`:order-by`](query-order.md#order-terms) names terms of
`:find` and compares [values in one fixed order](#order-of-values), in
which strings go by code unit. An order by a computed key, an order
that ignores case and the order of a language are a sort in the
caller, and [a subscription](live-lists.md#ordering) is the place for
it.
