# Query inputs: `:in` with one value, a collection, a tuple or a relation

A query with its values written into it answers one question. The
pattern `[?e :dept :sales]` asks about Sales and about no other
department. An **input** is a value that the caller passes beside the
query, so that one query vector serves every department. The `:in`
section names the inputs, and `d/q` takes one argument for each.

An input supplies one value, a collection of values to take in turn,
a tuple that fills several variables at once, or a collection of such
tuples.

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

## `:in` names the database and the inputs { #inputs }

`:in` declares the query's parameters. Its first entry is `$`, which
stands for the database. Every further entry is a **binding**, and
`d/q` takes one extra argument for each, in the same order. An input
variable is bound before the clauses that use it, so any clause can
use it.

The simplest binding is a variable, such as `?dept`. Its argument is
one value, and the variable is bound to that value. This is a
**scalar** input.

An input variable can stand wherever a bound variable can, including
the entity or value position of a pattern and either side of a
[predicate](eav.md#predicates). `:find` can return it too.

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

## A collection input binds a variable to each element in turn { #collection-inputs }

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
  copied into a vector on each call, so a sequence has to end: an
  endless one never returns. `nil`, a string, a number, a keyword and
  a JavaScript array or object are not collections, and each is an
  error.
* **An empty collection gives an empty result.** No element means no
  match can start, whatever the clauses say.
* **A repeated element counts once.** The collection is read as a set,
  so `[:sales :sales]` is the same input as `[:sales]`.
* **Two collections give every combination.** With `[?dept ...]` and
  `[?minimum ...]` the query is asked about each department with each
  threshold.

The calls below show an argument that is not a collection, a lazy
sequence, an empty collection and two collections.

```clojure
(try (d/q in-depts db :sales) (catch :default error (ex-message error)))
;; => "A collection input must be a collection or a sequence, such as a vector, a set or the result of map"

(d/q in-depts db (map identity [:sales])) ;; => #{["Nora"]}

(d/q in-depts db []) ;; => #{}

(d/q '[:find ?name ?minimum
       :in $ [?dept ...] [?minimum ...]
       :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)] [?e :name ?name]]
     db [:engineering :sales] [100000 110000])
;; => #{["Maya" 100000] ["Maya" 110000] ["Nora" 100000]}
```

Each element is bound as one value. A vector inside the collection
is a value like any other, and the query does not look inside it.

## A tuple and a relation bind several variables together { #tuple-and-relation-inputs }

A **tuple input** passes several values in one argument. Its binding
is a vector of variables, such as `[?dept ?minimum]`, and its argument
is a vector, a list or any other sequence. Each variable takes the
item in its own position. A `_` in the binding skips a position, items
past the last position are ignored, and an argument with too few items
is an error. Like a scalar, a tuple binds each variable once.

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

## The arguments must match `:in` exactly { #arguments }

`d/q` takes one argument for each binding, in the order of `:in`. One
too few or one too many is an error, and a query without `:in` takes
no arguments after the database. The call below leaves out the second
argument of `paid-in`.

```clojure
(try
  (d/q paid-in db :sales)
  (catch :default error (ex-message error)))
;; => "Expected :find, :where and one argument for each :in binding"
```

A variable is named in `:in` once, across all the bindings. An
argument is plain immutable data, and no argument is `nil` or holds a
`nil`. The query reference lists
[the values each shape of binding accepts](queries.md#argument-values).
