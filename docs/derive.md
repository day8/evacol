# Derived attributes: a view stored as a read-only attribute

A **derived attribute** is a two-column
[materialised view](views.md) that the database writes back as a
read-only attribute. Each row of the view is an entity ID and a value,
and the database stores those rows as facts under the attribute's
name. `d/derive` defines one from a query. From then on it is pulled
and matched like an attribute whose facts were transacted, and every
transaction keeps it current.

`d/closure` defines a derived attribute without a query. It holds the
[transitive closure](recursion.md#closure) of a reference attribute.

## `d/derive` defines an attribute from a two-column query { #derive }

`(d/derive db name spec query & inputs)` returns a new database in
which `name` is both a view and an attribute.

* `name` is a keyword that obeys the
  [rules for a view name](views.md#materialise). It can't be `:db/id`,
  an existing attribute or an existing view. Nor can it be the name
  of an existing attribute with an underscore before it, such as
  `:_manager` beside `:manager`, which a pull pattern reads as a
  [reverse reference](pull-references.md#reverse).
* `spec` is a [schema](values.md#schema) entry, such as
  `{:type :double}`. It declares the type of the derived values and
  takes the same options as the entry for a stored attribute except
  `:upsert?`, which is refused because a derived attribute is
  read-only.
* `query` must be in the relation form with exactly two `:find`
  terms (no collection, tuple or scalar form, no `:keys`, `:strs` or
  `:syms`, and no `:order-by`, `:limit` or `:offset`; see
  [the query reference](queries.md#messages-derive)). The first column
  of every row is an entity ID and the second is that entity's value.
  Neither term can be a [pull expression](query-pull.md#pull-in-find):
  an attribute holds values, and the call throws `A derived attribute
  cannot hold a pulled map`. The clauses can use
  [`get-else`](query-absence.md#get-else), which gives every entity a value
  where a pattern would leave some without one.
* `inputs` are the query's [inputs](query-inputs.md#inputs), fixed when
  the attribute is defined.

For example, the query below divides each annual salary by twelve, and
`d/derive` stores the result as `:monthly`.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(def monthly
  '[:find ?e ?m
    :where [?e :salary ?annual]
           [(/ ?annual 12) ?m]])

(def paid (d/derive db :monthly {:type :double} monthly))

(d/pull paid [:name :monthly] 101)
;; => {:db/id 101 :name "Maya" :monthly 10000}
```

[`d/pull`](pull.md#pull) returns the derived value beside the stored
name. No transaction ever mentioned `:monthly`. `paid` is a new
database, and `db` still has three attributes.

## Reading a derived attribute { #reading }

A derived attribute is read by pull, by a pattern and as a view.

* `d/pull` returns it with the entity's other attributes, and `'[*]`
  includes it.
* A pattern names it in the attribute position, in a fresh query or in
  the definition of another view.
* `d/view` returns all its rows as a set, because it is also a view. A
  [view clause](queries.md#view-clauses) reads those rows in a query.
* A [pull expression](query-pull.md#pull-in-find) in `:find` reads it as
  `d/pull` does. A view with a
  [pulled column](view-pull.md#pulled-columns) shows the value that the
  same transaction gave the attribute.

```clojure
(d/pull paid '[*] 103)
;; => {:db/id 103 :name "Nora" :dept :sales :salary 105000 :monthly 8750}

(d/q '[:find ?name
       :where [?e :monthly ?m]
              [(>= ?m 8500)]
              [?e :name ?name]]
     paid)
;; => #{["Maya"] ["Nora"]}

(d/view paid :monthly)
;; => #{[101 10000] [102 7916.666666666667] [103 8750]}
```

The rows are held in an [EV table](storage.md#ev-table) of their own,
so a pull or a pattern reads `:monthly` the way it reads `:salary`.
The division is not repeated on each read. It ran once for every
employee when the attribute was defined, and it runs again only for an
employee whose salary changes.

## A derived attribute is kept current and is read-only { #read-only }

A derived attribute changes only when the facts its query reads
change. A transaction that edits a source attribute updates the
derived attribute in the same transaction. The
[report](transaction-reference.md#report-keys) from `d/with` lists the derived
rows in `:changes`, beside the stored facts that caused them, and
again in `:view-changes`.

For example, a raise for Bob replaces one salary fact and one monthly
fact.

```clojure
(def raise (d/with paid [{:db/id 102 :salary 105000}]))

(:changes raise)
;; => {:salary {[102 95000] -1 [102 105000] 1} :monthly {[102 7916.666666666667] -1 [102 8750] 1}}

(d/pull (:db-after raise) [:monthly] 102) ;; => {:db/id 102 :monthly 8750}
(d/pull paid [:monthly] 102) ;; => {:db/id 102 :monthly 7916.666666666667}
```

Each entry is a [signed change](differential.md#signed-changes). `-1`
removes a row and `1` adds one. `paid` keeps the earlier figure.

The attribute is read-only. An edit that names it, in any form,
throws.

```clojure
(try (d/db-with paid [[:db/add 102 :monthly 9000]])
     (catch :default e (ex-message e)))
;; => "Derived attributes are read-only"
```

## The spec is checked against every row { #spec }

The spec is a statement about the query's result, and the database
holds the query to it. Each row is checked when the attribute is
defined and whenever a later transaction adds one.

* The first column must be an [entity ID](values.md#entity-ids).
* The second column must be a value of the declared `:type`.
* An entity can have only one value, unless the spec says
  `:many? true`.
* With `:unique? true`, no two entities can have the same value. A
  [lookup ref](lookup-refs.md#lookup-refs) can then name an entity by it.

If a row fails at definition, `d/derive` throws. If a row fails later,
the transaction that produced it is
[rejected](view-transactions.md#views-can-reject-a-transaction). `d/db-with` or
`d/with` throws and no new database is returned.

For example, monthly pay can't be declared as `:int`, because Bob's
figure is not a whole number.

```clojure
(try (d/derive db :monthly {:type :int} monthly)
     (catch :default e (ex-message e)))
;; => "Value does not match the attribute type"
```

Cardinality fails in the same way. The query below pairs each employee
with everyone else in the same department. Declared without
`:many? true`, it holds while Maya and Bob are the only two engineers.

```clojure
(def colleagues
  '[:find ?e ?other
    :where [?e :dept ?d]
           [?other :dept ?d]
           [(not= ?e ?other)]])

(def paired (d/derive db :colleague {:type :ref} colleagues))

(d/pull paired [:colleague] 101) ;; => {:db/id 101 :colleague 102}
```

A transaction that moves Nora to engineering would give each engineer
two colleagues. It is rejected, and `paired` is unchanged.

```clojure
(try (d/db-with paired [{:db/id 103 :dept :engineering}])
     (catch :default e (ex-message e)))
;; => "Updating view :colleague failed. Derived attribute produced multiple values"

(d/pull paired [:dept] 103) ;; => {:db/id 103 :dept :sales}
```

The data of the error names the attribute and one entity that would
have two values. When several would, as all three do here, it names
the one with the lowest ID.

```clojure
(try (d/db-with paired [{:db/id 103 :dept :engineering}])
     (catch :default e (select-keys (ex-data e) [:attribute :id])))
;; => {:attribute :colleague :id 101}
```

With `:many? true` in the spec, the same transaction succeeds and each
entity's value is a set.

```clojure
(def team (d/derive db :colleague {:type :ref :many? true} colleagues))
(def moved (d/db-with team [{:db/id 103 :dept :engineering}]))

(d/pull team [:colleague] 101) ;; => {:db/id 101 :colleague #{102}}
(d/pull moved [:colleague] 101) ;; => {:db/id 101 :colleague #{102 103}}
```

## Inputs are fixed at definition { #inputs }

A derived attribute's query can take inputs, which follow the
query in the call and are
[fixed at definition](views.md#a-views-inputs-are-fixed), as for any
view. For example, the divisor `4` below defines a quarterly figure
beside the monthly one.

```clojure
(def per-period
  '[:find ?e ?amount
    :in $ ?periods
    :where [?e :salary ?annual]
           [(/ ?annual ?periods) ?amount]])

(def both (d/derive paid :quarterly {:type :double} per-period 4))

(d/pull both [:monthly :quarterly] 103)
;; => {:db/id 103 :monthly 8750 :quarterly 26250}
```

## `d/drop-view` removes the attribute and its table { #dropping }

[`d/drop-view`](view-composition.md#drop-view) removes a derived attribute
completely: the view, the schema entry and the EV table. As with any
view, a view that reads it must be dropped first. The database passed
in keeps the attribute.

```clojure
(def plain (d/drop-view paid :monthly))

(d/pull plain '[*] 102)
;; => {:db/id 102 :name "Bob" :dept :engineering :salary 95000}
(d/pull paid [:monthly] 102) ;; => {:db/id 102 :monthly 7916.666666666667}
```

A derived attribute costs what a view costs, plus a second copy of its
rows. The database holds them once as the view's result and once in
the EV table. [`d/snapshot`](transaction-reference.md#snapshot-keys) saves the
definition without the derived facts, and `d/restore` computes them
again.

Choose `d/derive` over `d/materialise` when callers need the result
inside `d/pull` (including `'[*]`), as an indexed pattern in other
queries, or with `:unique?` / cardinality enforcement on every
transaction. When only the set of rows is needed, or the result has
more or fewer than two columns, a form, a pull expression or an
order, use `d/materialise` to avoid the extra EV table.
