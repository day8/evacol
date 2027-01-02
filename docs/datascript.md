# Differences from DataScript: what carries over and what changes

EvaCol and [DataScript](https://github.com/tonsky/datascript) share
eight function names, and each of the eight behaves differently in
EvaCol, `entid` the least. What carries over is the model. A database
is an immutable value, a transaction returns a new one, and a Datalog
query returns a set of rows. The schema, the transaction forms and
the shapes of several results do not carry over.

EvaCol has no connection, no recursive rules and no transaction IDs
or history. A program that builds database values and runs queries
against them has to change its schema and its transactions. A program
that passes a connection around needs new application code as well.

## The eight shared names { #shared-names }

The shared names are `empty-db`, `db-with`, `with`, `q`, `pull`,
`pull-many`, `datoms` and `entid`. Each takes arguments of a familiar
shape. For every one but `entid`, what it accepts and what it returns
are different, and `datoms` is a different operation altogether.
`entid` differs only in what it refuses.

The [DataScript 1.8.1 API](https://cljdoc.org/d/datascript/datascript/1.8.1/api/datascript.core)
lists 50 public entries. Excluding seven JVM-only entries and the
`data-readers` map leaves 42 documented ClojureScript functions. Eight
of them have names in common with `evacol.core`. The count
measures names alone. One of the names, `q`, covers a whole query
language.

| Call in EvaCol | How it differs from DataScript |
| --- | --- |
| `(d/empty-db schema)` | The [schema](values.md#schema) declares every attribute and its `:type` in advance. `:many?` allows several values, `:index?` adds a [reverse index](indexes.md#reverse-index) and `:unique?` rejects a value that another entity already holds. `:unique?` stands for `:db.unique/value`, and `:unique?` with `:upsert?` for `:db.unique/identity`. A transaction, a pull or a query that names an undeclared attribute throws. |
| `(d/db-with db tx)` | A [transaction](transactions.md#transactions) accepts entity maps, `:db/add`, `:db/retract` and `:db/retractEntity`, with positive integer IDs. An entity map without `:db/id` is a [new entity](new-entities.md#new-entities) and a negative integer is a [temporary ID](new-entities.md#temporary-ids), as in DataScript, though [the edges differ](#temporary-ids). A [lookup ref](lookup-refs.md#lookup-refs) names an entity by a unique value and an [upsert attribute](lookup-refs.md#upsert) lets a map name an existing entity, as in DataScript, and again [the edges differ](#lookup-refs). There are no string tempids, nested entity maps, transaction functions or `:db/current-tx`. |
| `(d/with db tx)` | The [report](transaction-report.md#transaction-report) holds both databases, as `:db-before` and `:db-after`. It has no `:tx-data` or `:tx-meta`. It has `:changes`, the net signed changes for each attribute, together with `:view-changes` and `:work`. Its `:tempids` holds the negative temporary IDs and no `:db/current-tx`. |
| `(d/q query db & inputs)` | The result is a set of rows, each a vector, or those rows in the [form that `:find` asks for](query-forms.md#find-forms). Rows are always a set, where DataScript returns [a sequence or a vector](#find-forms) for some queries. Only [part of the query language](#queries) is accepted. |
| `(d/pull db attrs id)` | [`d/pull`](pull.md#pull) takes a vector of attributes, `*`, [maps that follow references](pull-references.md#nested), [references read backwards](pull-references.md#reverse) and [recursion](pull-recursion.md#recursion). It accepts [part of the pull grammar](#nested-pull). The result for an existing entity always includes `:db/id`. A reference comes back as an ID unless a map follows it, a many-valued attribute as a set and a missing entity as `nil`. The ID may be a [lookup ref](pull.md#lookup-refs). |
| `(d/pull-many db attrs ids)` | [`d/pull-many`](pull-many.md#pull-many) applies the same pull to every ID. The result keeps the caller's order, repeats a repeated ID and holds `nil` for each missing entity. |
| `(d/datoms db attr)` | A different operation. [`d/datoms`](storage.md#datoms) takes one attribute and returns its `[entity value]` pairs in entity ID order. A pair carries no transaction ID, and there is no choice among EAVT, AEVT and AVET. |
| `(d/entid db id)` | Returns the ID that an ID or a [lookup ref](lookup-refs.md#lookup-refs) names, and `nil` for a lookup ref that names no entity, as in DataScript. The lookup ref must be a vector, and its value is checked against the type of its attribute. |

For example, the block below builds the three employees used across
this site and gives Bob a reference to his manager. The schema names
all four attributes, and each entity map carries its own ID.

```clojure
(require '[evacol.core :as d])

;; The staff table, with :manager. Bob reports to Maya.
(def team
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000
                   :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; For each of these four calls, DataScript returns a different value.
(d/pull team [:name] 101)     ;; => {:db/id 101 :name "Maya"}
(d/pull team [:manager] 102)  ;; => {:db/id 102 :manager 101}
(d/pull team '[*] 999)        ;; => nil
(vec (d/datoms team :salary)) ;; => [[101 120000] [102 95000] [103 105000]]

;; Bob's raise, as the net changes of its transaction.
(:changes (d/with team [[:db/add 102 :salary 105000]]))
;; => {:salary {[102 95000] -1 [102 105000] 1}}
```

A call that succeeds can still break the code that reads its result.
DataScript's pull of `[:name]` yields `{:name "Maya"}`, without the
`:db/id`. Its pull of a reference attribute can return a map
containing an ID, where EvaCol returns the number `101`. In
DataScript 1.8.1 a `[*]` pull of an ID that has no facts returns a map
holding that ID, where EvaCol returns `nil`. `d/datoms` returns the
pairs of one attribute, not datoms from a chosen index. `:changes`
records Bob's raise as two signed changes under `:salary`: his old
salary with a weight of `-1` and his new one with `+1`.

### A nested pull returns different shapes { #nested-pull }

Both libraries accept a map in a pull pattern, an underscore before a
reference and `...` or a depth for recursion, and
`[:name {:manager ...} :_manager]` means the same thing in each. The
maps that come back differ in eight ways.

| Case | DataScript | EvaCol |
| --- | --- | --- |
| `:db/id` | Present only where the pattern asks for it. | Present in the map of every entity, at every depth. |
| A many-valued reference | A vector of maps, cut off after 1,000 unless the pattern sets a limit. | A set of maps, with no limit. |
| A reference to an entity with no facts | Dropped, unless the inner pattern asks for `:db/id`. | Kept, as a map holding the ID alone. |
| An entity for which nothing is found | `nil`, because the map would be empty. | A map holding `:db/id`, because the entity exists. |
| `:_manager` as a plain element | A vector of maps, each holding a `:db/id`. | A set of IDs. |
| `:_manager` on an ID with no facts | The entities that refer to the ID. | `nil`, because the entity does not exist. |
| A reference past the depth of `{:manager 2}` | Left out. | Kept, as a map holding the ID alone. |
| Recursion around a cycle | Stops at an entity it reached through the recursive reference. The entity the pull started from is expanded a second time. | Stops at any entity already on the path, the starting one included. |

The pull below follows Bob's reference to his manager.

```clojure
(d/pull team [:name {:manager [:name]}] 102)
;; => {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}
```

DataScript returns `{:name "Bob" :manager {:name "Maya"}}` for the
same pattern.

EvaCol accepts part of the pull grammar: attributes, `*`,
references read backwards, and maps from a reference to a pattern, to
`...` or to a depth. It rejects the rest. The attribute options
`:limit`, `:default`, `:as` and `:xform` all throw, in their
vector form and in the older list form. A schema has no component attributes,
so the wildcard never expands a reference by itself.

### New entities and temporary IDs differ at the edges { #temporary-ids }

Both libraries create an entity from a map without `:db/id` and from
a negative temporary ID. Both resolve a temporary ID that is the value
of a reference attribute, give out IDs in order of first mention, and
report the result under `:tempids`. Both remember the highest ID used,
so an ID is not given out again after its entity is retracted. A
transaction that stays within those features leaves the same facts in
both libraries, and the same IDs when the two databases start from the
same highest ID and no new entity is first mentioned as a reference
held by another new entity.

The cases below are where they part. The DataScript column describes
version 1.8.1.

| Case | DataScript | EvaCol |
| --- | --- | --- |
| A string as a temporary ID | Accepted. | Throws. A temporary ID is a negative integer. |
| `:tempids` in the report | Also holds `:db/current-tx`. | Holds the temporary IDs alone, because there are no transaction IDs. |
| The ID of a map without `:db/id` | Not in `:tempids`. | Not in `:tempids` either. Give the map a temporary ID to learn it. |
| A new entity with no facts, as `{}` or `{:db/id -1}` | Does nothing, and `-1` gets no entry in `:tempids`. | Throws. An entity exists only through its facts, so the map would name nothing. |
| A temporary ID used only as a reference value | Throws. | Throws, with a different message. |
| An explicit ID later in the transaction that equals an ID just allocated | Both edits land on one entity. | Cannot happen. Allocation starts above every explicit ID that the transaction names, in an addition or in a retraction. |
| Two new entities, one of which refers to the other before either has another fact | Numbers the entity referred to first. In a map this depends on which entry DataScript reads first. | Numbers the entity that holds the reference first. |
| A reference to an ID above every entity ID | Does not move the next ID, so a later new entity can take the ID that the reference names. | Raises the [allocation mark](new-entities.md#allocation-mark), so a new entity never takes that ID. |

### Lookup refs and upserts differ at the edges { #lookup-refs }

Both libraries let a pair of a unique attribute and a value stand for
the entity that holds the value. Both accept the pair as the entity of
a transaction edit, as the value of a reference and as the ID given to
`pull`, `pull-many` and `entid`. Both resolve it against the
transaction so far, so it finds an entity that an earlier edit of the
same transaction created. A pair that names no entity makes an
addition throw, leaves a retraction with nothing to do and makes a
pull return `nil`, in both.

Both libraries also let an entity map or a temporary ID that carries
an identity value name the entity that holds it, and both report that
entity under `:tempids`. In both, a reference to such a temporary ID
follows it to the entity, and two new maps with one new value are one
new entity.

The cases below are where they part. The DataScript column describes
version 1.8.1.

| Case | DataScript | EvaCol |
| --- | --- | --- |
| Declaring the attribute | `:db/unique :db.unique/value` allows a lookup ref. `:db.unique/identity` allows an upsert as well. | `:unique? true` allows a lookup ref. `:upsert? true` beside it allows an upsert as well. |
| The form of a lookup ref | Any sequential collection of two elements. | A vector of two elements. |
| A lookup ref whose value is `nil` or of another type than the attribute | Names no entity. | Throws. Every value is checked against the attribute's `:type`. |
| A pair under a many-valued reference attribute in an entity map | One lookup ref when its attribute is `:db.unique/identity`. Otherwise two references. | One lookup ref whenever it is a vector of two elements that begins with a keyword. |
| When a unique value is checked | As each edit is applied. A transaction in which two entities exchange their values throws. | Once, [on the result](transaction-report.md#uniqueness), so the exchange succeeds. |
| A lookup ref or an upsert value while two entities hold the value | Cannot happen. | Throws, because the value names neither entity. |
| An explicit ID or a lookup ref given an identity value that another entity holds | Throws at that edit, as a conflicting upsert. | Throws when the transaction ends, as a value in use, unless a later edit takes the value from the other entity. |
| A temporary ID that an upsert value resolved to another new entity after it had a fact of its own, when the temporary ID that created that entity is then resolved to an existing one | Throws, because the first temporary ID would be resolved a second time. | Both temporary IDs name the existing entity. |
| A retraction whose entity is a lookup ref that names no entity | Does nothing, and does not look at the value. | Changes nothing, after checking the attribute and the value. A reference value that names no entity throws. |
| A new entity that a later edit of the transaction leaves with no facts | Stores nothing and reports an ID for it. | Throws. An entity exists only through its facts. |
| `[:db/retract e a]` on an identity attribute of an entity that the same transaction named by an upsert value | Can throw, as a conflicting upsert. Naming a value in the retraction avoids it only when the value is the entity's own. | Removes the values. |
| A lookup ref as a query input or in a pattern | Resolved to the entity's ID. | [Plain data](queries.md#limits), which matches nothing. `d/entid` resolves it before the query runs. |

An upsert changes how DataScript numbers new entities in one case.
When a temporary ID has a fact before an upsert value resolves it to
another entity, DataScript has numbered it by then, and it leaves that
ID unused. The new entities numbered after it are one higher than in
EvaCol, which chooses IDs once it has read the whole transaction and
leaves no gap. Otherwise new entities are numbered as
[the section above](#temporary-ids) describes.

## Which queries port { #queries }

A query ports unchanged when it uses only the part of Datalog that
EvaCol implements: patterns whose attribute is a declared keyword,
joined by shared variables, with inputs, predicates, disjunctions and
aggregates. EvaCol rejects a section or a clause form outside that
part with an error. It does not interpret a constant, so a lookup ref
or a nested call written where a value belongs is accepted as plain
data and is not resolved or evaluated. `d/entid` resolves a lookup ref
to an ID that the query can take as an input.
[The limits of the query language](queries.md#limits) lists what is
left out.

For example, the query below finds everyone who earns at least a given
amount. It uses two declared attributes, one database, a scalar input
and a numeric predicate, and its text is the same in both libraries.

```clojure
;; Each person who earns at least ?minimum, which is an input.
(def paid
  '[:find ?e ?name
    :in $ ?minimum
    :where
    [?e :salary ?pay]
    [(>= ?pay ?minimum)]
    [?e :name ?name]])

(d/q paid team 100000) ;; => #{[101 "Maya"] [103 "Nora"]}
```

The query carries over. The database it runs against does not: `team`
was built from EvaCol's schema and transactions, so the facts have
to be loaded into a new EvaCol database first.

Queries fall into four groups.

* **Ports as written.** Patterns with a fixed attribute, joins on
  repeated variables, constants, the wildcard `_`, `:in` inputs in
  the scalar, collection, tuple and relation forms, arithmetic,
  comparison predicates, `get-else` on a single-valued attribute,
  `missing?`, `(not [...])` around one pattern, `or` and
  `or-join` with `(and …)` groups as branches, `:with`, the six
  aggregates, the collection, tuple and scalar forms of `:find`,
  `:keys`, `:strs` and `:syms`, and rules that do not call
  themselves, passed as `%`. The forms
  [differ at the edges](#find-forms), and so do [rules](#rules). Keep the
  [clause order](queries.md#clause-order), so that a variable is bound
  before a predicate or a negation uses it.
* **Ports with a different result.** A pull expression inside `:find`
  is accepted, and its maps have
  [EvaCol's shape](#pull-in-find), not DataScript's.
* **Needs rewriting.** Attribute variables, several databases, a binding nested inside
  another, arbitrary functions and built-ins such as `get-some` and
  `ground`, `not-join`, a `not` around several clauses, required
  variables in `or-join` and recursive rules. For one recursive rule,
  reachability along a reference attribute,
  [`d/closure`](recursion.md#closure) maintains the transitive
  closure. It does not evaluate arbitrary recursive rules.
* **Needs its numbers checked.** EvaCol accumulates finite
  floating-point sums and averages exactly and
  [rounds the result once](aggregate-functions.md#numeric-behaviour). Ordered
  comparisons require numbers.

An attribute that the schema does not declare is an error in an
EvaCol query. DataScript 1.8.1 returns the empty set for the same
query, so a misspelt attribute that went unnoticed there stops the
query here.

```clojure
;; :nickname is not in the schema.
(try (d/q '[:find ?e :where [?e :nickname _]] team)
     (catch :default error (ex-message error)))
;; => "Expected [entity known-attribute value]"
```

A variable written in both positions of one pattern is one value in
EvaCol, so `[?x :manager ?x]` matches only an entity that is its own
manager. DataScript 1.8.1 does not compare the two positions in the
pattern that first binds the variable. It answers `#{[101]}` to the
query below, the value of Bob's `:manager` fact. Where an earlier
clause has bound the variable, the two libraries agree.

```clojure
;; Nobody is their own manager.
(d/q '[:find ?x :where [?x :manager ?x]] team) ;; => #{}
```

### Inputs and disjunction differ only in what is accepted { #inputs-and-or }

[Collection, tuple and relation inputs](query-inputs.md#collection-inputs),
[`or`](query-or.md#or) and [`or-join`](query-or.md#or-join) give the
same rows in both libraries. An empty collection gives no rows and a
repeated element counts once. A tuple may hold items to spare. The
branches of an `or` must bind the same variables, a group `(and …)`
is only a branch, and a variable outside the list of an `or-join` is
local to its branch. A match that two branches accept is one row and
counts once in an aggregate.

The libraries part in the forms and values they accept. The tests pin
the differences below, and a form that neither list names is
untested. EvaCol refuses each of the following with an error.

| Form or value | DataScript 1.8.1 | EvaCol |
| --- | --- | --- |
| `nil` as the argument of a collection binding | Reads it as an empty collection and returns no rows | Refused |
| A JavaScript array as that argument | Accepted | Refused. The argument is a ClojureScript collection or sequence, lazy or not. |
| A binding inside a binding, such as `[[?x ?y] ...]` or `[[?x [?y ...]]]` | Accepted | Refused |
| A binding that names no variable: a lone `_`, `[_ ...]`, `[_ _]` or `[[_ _]]` | Ignores its argument | Refused |
| `(or-join [[?x] ?y] …)` | Requires `?x` to be bound before the clause | Refused |
| `(or-join (?x) …)`, with the variables in a list | Accepted | Refused. The variables are in a vector. |
| `(not …)` around several clauses, or `not-join`, as a branch | Accepted | Refused. A negation holds one pattern. |

For example, `nil` in place of a collection is an error here.

```clojure
(try (d/q '[:find ?e :in $ [?name ...] :where [?e :name ?name]] team nil)
     (catch :default error (ex-message error)))
;; => "A collection input must be a collection or a sequence, such as a vector, a set or the result of map"
```

One form goes the other way. DataScript refuses an `or` whose branch
holds an `or-join` with a local variable, because it counts the local
variable among those that the branches must share. EvaCol accepts the
query, since a local variable ends inside its `or-join`.

```clojure
;; An or whose second branch is an or-join. ?boss is local to it.
(d/q '[:find ?name
       :where [?e :name ?name]
       (or [?e :dept :sales]
           (or-join [?e] (and [?e :manager ?boss] [?boss :dept :engineering])))]
     team)
;; => #{["Bob"] ["Nora"]}
```

### `get-else` and `missing?` differ at the edges { #optional-values }

[`get-else`](query-absence.md#get-else) and
[`missing?`](query-absence.md#missing) give the same rows in both libraries
for a declared, single-valued attribute: the value where the entity
has one and the default where it has none. In both, `nil` is refused
as the default and a default of another type than the attribute is
accepted, the entity must be bound before the clause, and an output
variable that is already bound turns the clause into a test. In both,
an entity bound to a number that is no ID, such as 1.5, gets the
default, and a string under `missing?` is kept, since it has no fact.

The tests pin the differences below.

| Form or value | DataScript 1.8.1 | EvaCol |
| --- | --- | --- |
| A many-valued attribute | Binds one of the entity's values, the first in sort order | Refused. A pattern binds each value. |
| An attribute that no schema declares | Binds the default for every entity | Refused, as an undeclared attribute is in a pattern |
| An entity bound to a string or a keyword | Refused when the query runs | Has no facts, so it gets the default |
| An entity bound to a [lookup ref](lookup-refs.md#lookup-refs) | Resolved, and the value of the entity it names is bound | Read as a vector, which has no facts, so it gets the default. `d/entid` resolves the lookup ref before the query runs. |
| `get-else` or `missing?` inside `not` | Accepted | Refused with a message that says what `not` takes. The negation of `[(missing? $ ?e :a)]` is the pattern `[?e :a _]`, and the value of a `get-else` is tested by a predicate after it. |
| `get-some` | Binds a pair of the first attribute found and its value | Refused by name. No clause binds a pair. |

For example, a many-valued attribute is an error here.

```clojure
;; :tag is many-valued, and Maya has two tags.
(def tagged
  (d/db-with (d/empty-db {:name {:type :string} :tag {:type :string :many? true}})
             [{:db/id 1 :name "Maya" :tag ["b" "a"]}]))

(try (d/q '[:find ?e ?tag :where [?e :name _] [(get-else $ ?e :tag "none") ?tag]] tagged)
     (catch :default error (ex-message error)))
;; => "get-else needs a single-valued attribute. A pattern binds each value of a many-valued one"
```

DataScript 1.8.1 answers `#{[1 "a"]}` to the same query.

### The forms of a result differ at the edges { #find-forms }

The [collection, tuple and scalar forms](query-forms.md#find-forms) of
`:find` are written as DataScript writes them, and so are
[`:keys`, `:strs` and `:syms`](query-forms.md#return-maps). Each term can
be a variable, an aggregate or a pull expression in both libraries.
Both return `[]` for a collection with no match and `nil` for a
tuple or a scalar, the count of nothing included. The two part in the
cases below.

| Case | DataScript 1.8.1 | EvaCol |
| --- | --- | --- |
| Rows, or rows as maps under `:keys`, with an aggregate, a pull expression or `:with` | A sequence under an aggregate or a pull expression and a vector under `:with`, in the Clojure and ClojureScript API. A set otherwise. | Always a set |
| A collection, or rows, under `:with` and no aggregate | One value or row for each binding of the `:with` variables, so a value can repeat | Each distinct value or row once. [`:with` changes nothing](aggregates.md#with) where there is no aggregate. |
| A tuple with `:keys` and no match | A map of each name to `nil` | `nil` |
| The same name twice in `:keys` | Accepted. The later position has the key. | Refused |
| A name that is not a symbol, as in `:keys "name"` | The section is ignored, and plain rows are returned | Refused |
| An empty tuple, `[:find [] …]` | `[]` | Refused |
| Several rows under the tuple or the scalar form | One of them | One of them. A [view](view-forms.md#one-row) goes on showing the row it shows while that row is in the result. |
| A collection, a tuple or a scalar of [pulled maps](#pull-in-find) | DataScript's maps | EvaCol's maps, with the differences listed below |

The first row is read from the source of DataScript's `q`, which
makes a vector of the rows for `:with` and a lazy sequence of them
for an aggregate or a pull expression. Its JavaScript API returns an
array in every case.

Both libraries refuse `:keys` beside the collection or the scalar
form, a count of names that differs from the count of `:find` terms,
two sections of names in one query, and a collection or a tuple
written beside another term.

```clojure
;; A collection under :with and no aggregate: each department once.
(sort (d/q '[:find [?dept ...] :with ?e :where [?e :dept ?dept]] team))
;; => (:engineering :sales)

;; A tuple with :keys and no match: no entity has the ID 999.
(d/q '[:find [?name ?pay] :keys name pay :where [999 :name ?name] [999 :salary ?pay]] team)
;; => nil
```

DataScript 1.8.1 answers the first query with `:engineering` twice,
once for each engineer, and the second with
`{:name nil :pay nil}`.

### Rules port unless they recurse { #rules }

[Rules](query-rules.md#rules) are written as DataScript writes them: a
vector of definitions passed as the input `%`, each a head and the
clauses of its body, with several definitions of one name meaning any
of them. A call takes variables, constants and `_`, with or without
`$` before the name, and a rule can call other rules. A variable
that the head does not list is the rule's own in both libraries.

EvaCol replaces each call by the clauses of its rule when the query
is compiled, where DataScript evaluates a rule as the query runs.
The results agree except in the cases below.

| Case | DataScript 1.8.1 | EvaCol |
| --- | --- | --- |
| A rule that calls itself, directly or through other rules | Evaluated | Refused when a query calls it, with the path in the message. [`d/closure`](recursion.md#closure) maintains the pairs that a reference attribute reaches. A recursive rule that the query never calls is no obstacle. |
| A call inside `(not …)` | Any rule | A rule of one definition whose body is one pattern, since [`not` holds one pattern](query-absence.md#negation). A variable of the rule's own, or one given `_`, is written `_` in the pattern, and a rule that holds such a variable twice is refused. |
| A call inside `(not …)` whose arguments are all constants, `(not (mentor 2 1))` | Refused | Answered |
| A constant as the argument of a variable that a `(not …)` in the body uses | Refused | Answered |
| A rule that calls a rule that calls a third, as `great` does over `grand` over `mentor` | Refused: “Insufficient bindings” | Answered |
| `_` as an argument | The blank is written into the body, so each place where the variable stood matches on its own | The variable stays one variable, which the rest of the query cannot read |
| The head that lists first what must arrive bound, `[(rule [?a] ?b) …]` | Parsed, and not read as Datomic reads it. One variable in the vector is given no value: a pattern that uses it matches any value, and a predicate that uses it fails for want of a binding. With two, as in `[(r [?team ?pay] ?e) [?e :team ?team] [?e :pay ?pay]]`, the call `(r "Legal" 95 ?e)` returns nothing. | The variables in the vector are the first arguments, as in Datomic, so that call returns whoever is in Legal on a pay of 95. Nothing checks that they arrive bound, since each clause already says what it needs. An empty vector is refused. |
| A constant as the argument of a variable that an `or-join` in the body lists | Refused, since the constant is written into the vector of the `or-join` | The constant takes the variable's place and leaves the vector, which may then [list nothing](query-or.md#or-join) |
| A call with more or fewer arguments than the head has variables | Answered. An extra argument is ignored, and a missing one leaves its variable open. | Refused |
| A head variable that the body never uses | Accepted, and left unbound | Refused |
| Rules given as a string of EDN | Read | Refused. Rules are data. |

Both libraries refuse a call to a name that no rule defines, a call
in a query that has no `%`, definitions of one name with different
numbers of variables, a variable twice in one head, a definition
with no clause and a vector in a head that is not its first element.
In both, a clause of a rule runs where the call
stands, so a rule that tests a variable is called after the clause
that binds it.

```clojure
;; One rule: ?p reports to ?boss, whose department is ?dept.
(def reporting
  '[[(under ?p ?boss ?dept) [?p :manager ?boss] [?boss :dept ?dept]]])

;; Everyone whose manager is in Engineering.
(d/q '[:find ?name :in $ % :where (under ?e ?b :engineering) [?e :name ?name]] team reporting)
;; => #{["Bob"]}

;; Everyone whose manager is in Sales. The blank is the manager.
(d/q '[:find ?name :in $ % :where (under ?e _ :sales) [?e :name ?name]] team reporting)
;; => #{}
```

Both libraries give the first answer. The second query asks for
everyone whose manager is in Sales, and nobody's is. DataScript 1.8.1
answers it with Bob. It writes the blank into both patterns of the
rule, which then share no variable, so its query asks for everyone
who has a manager while anyone at all is in Sales.

### A pull in `:find` returns EvaCol's maps { #pull-in-find }

A [pull expression in `:find`](query-pull.md#pull-in-find) is accepted in
the forms DataScript accepts: `(pull ?e pattern)`, `(pull $ ?e pattern)`,
a pattern given through `:in`, several expressions, one variable
pulled twice, and a pull beside an aggregate or `:with`. The rows are
the same rows. The maps in them are the maps of
[EvaCol's pull](#nested-pull), so every difference listed there
applies, and two more follow from the map standing in a row.

| Case | DataScript 1.8.1 | EvaCol |
| --- | --- | --- |
| `:db/id` in the map | Only where the pattern asks for it | Always |
| An entity with none of the attributes asked for | `nil` in the column, or a map of the ID where the pattern asks for `:db/id` | A map of the ID alone |
| A reverse reference to an ID that has no facts | Shown | Not shown, as in `d/pull`. The map is the ID alone. |
| A pulled variable bound to a string or a keyword | Refused when the query runs | Refused when the query runs |
| A pulled variable bound to a number that names no entity | `nil`, or a map of the ID where the pattern asks for `:db/id` | A map of the ID alone |

With `:db/id` written at every level of DataScript's pattern, and its
vectors read as sets, the two libraries return equal rows for the
patterns the cross-checks cover, apart from the reverse reference in
the table and the cases under [nested pull](#nested-pull).

```clojure
;; Nora's manager is the ID 999, which has no facts.
(d/q '[:find (pull ?boss [:name]) :where [103 :manager ?boss]]
     (d/db-with team [[:db/add 103 :manager 999]]))
;; => #{[{:db/id 999}]}
```

DataScript 1.8.1 answers `#{[nil]}` to that query, and
`#{[{:db/id 999}]}` when the pattern is `[:db/id :name]`.

A view with a pulled column has no counterpart in DataScript, which
keeps no query result current.

The results of the shared part are
[cross-checked against DataScript 1.8.1](testing.md#datascript-cross-checks)
for a fixed set of query shapes. Those checks do not establish general
compatibility. A port should run its own queries and transactions on
both libraries and compare the shapes of the results as well as the
values, including missing facts, rows produced by more than one
binding, replacements and retractions. DataScript's
[query parser](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/parser.cljc)
and [core API](https://github.com/tonsky/datascript/blob/1.8.1/src/datascript/core.cljc)
define what its side accepts.

### Order, limit and offset are EvaCol's own { #order-and-limit }

DataScript's `q` returns a set, and its query language has no section
that orders the rows or returns some of them. A DataScript program
sorts and cuts the result in the caller. EvaCol adds
[`:order-by`, `:limit` and `:offset`](query-order.md#order-and-limit),
with which a query returns a vector of rows in order, and a view keeps
such a window current. The three go with
[every form of `:find`](query-order.md#ordered-forms): maps in order
under `:keys`, a collection in order, and the first row for the tuple
and the scalar form, which in DataScript return one row of several
without saying which.

The three keywords are those of XTDB 1.x, which takes them as keys of
its query map: `:order-by [[?pay :desc]]`, `:limit 10` and
`:offset 90`. Datomic takes `:limit` and `:offset` as arguments beside
the query, and has nothing that orders the rows. EvaCol writes the
three as sections of its query vector.

| | DataScript 1.8.1 | Datomic | XTDB 1.x | EvaCol |
| --- | --- | --- | --- | --- |
| Order | None | None | `:order-by` in the query map | `:order-by` section |
| Limit and offset | None | Arguments beside the query | `:limit` and `:offset` in the query map | `:limit` and `:offset` sections |
| A term that orders | — | — | `[element direction]`. An aggregate is restated as it is written in `:find`. | An element of `:find`, alone or as `[element direction]` |
| Result with an order | — | — | A bag, which can hold a row twice | A vector in which each distinct row appears once |
| Kept current | No | No | No | Yes, in a view or a live query |

A query that must also run on DataScript leaves the three sections
out and sorts in the caller. The rows are the same rows on both
libraries.

```clojure
;; The two highest salaries, ordered and cut by the query.
(d/q '[:find ?pay ?name
       :where [?e :name ?name] [?e :salary ?pay]
       :order-by [?pay :desc]
       :limit 2]
     team)
;; => [[120000 "Maya"] [105000 "Nora"]]

;; The same rows, sorted and cut in the caller.
(->> (d/q '[:find ?pay ?name :where [?e :name ?name] [?e :salary ?pay]] team)
     (sort-by first >)
     (take 2)
     vec)
;; => [[120000 "Maya"] [105000 "Nora"]]
```

## No connection: the program holds the current database { #no-connection }

EvaCol has no connection object. `d/db-with` and `d/with` take a
database and return a new one. Nothing is mutated and nobody is
notified, so the program decides where the current database is kept
and who hears about a change. There is no `create-conn`, `transact!`
or `listen!`.

In a re-frame2 application the database is kept in app-db. An event
handler computes the next database with `d/db-with` and returns it as
part of the new app-db value. A
[live query](re-frame2.md#live-query) keeps a query's result current
for as long as a subscription uses it. Without re-frame2, the program
holds the current database wherever it keeps its other state and
replaces it after each transaction.

A live query reports changes to the result of one query. It does not
replace a listener that has to see every transaction. Code that needs
the net facts of each transaction calls `d/with` where the transaction
is made and reads `:changes` from the report.

## DataScript features with no equivalent { #not-supported }

Some DataScript features have no counterpart in EvaCol, and code
that depends on one of them needs a replacement written for the
application. The connection, the transaction features and the query
forms are covered above. The table lists the rest.

| DataScript feature | What EvaCol has |
| --- | --- |
| Lazy `entity` navigation | Nothing lazy. `d/pull` returns a plain map in which a reference is an ID, unless [a map in the pattern](pull-references.md#nested) follows it. |
| Pull options `:limit`, `:default`, `:as` and `:xform` | None. A pull returns every value under the attribute's own name, and leaves out an attribute the entity lacks. |
| A transaction ID on every datom | None. A fact is an entity, an attribute and a value, as [the T in EAVT](about-indexes.md#what-does-the-t-in-eavt-mean) explains. `d/with` reports what one transaction changed. Undo keeps the [earlier database](values.md#database-values). |
| Filtered databases | No equivalent. |
| Index ranges | EvaCol keeps no index sorted by value. A range is a predicate in a query. |
| Schema replacement | The declared attributes are fixed by `d/empty-db`. The only later addition is a read-only [derived attribute](derive.md#derive). |
| DataScript serialisation | [`d/snapshot` and `d/restore`](values.md#save-and-restore), in EvaCol's own format. `d/restore` does not read a saved DataScript database. |
