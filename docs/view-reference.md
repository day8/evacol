# View reference: what a view takes from a query, what it shows, its limits and every message

A [materialised view](views.md) is a named query whose result a
database keeps current. [`d/materialise`](api.md#materialise)
registers one,
[`d/view`](api.md#view) reads its result and
[`d/drop-view`](api.md#drop-view) removes it.

Each function, each form and each section of a query is taught on the
page that its row in the tables below links to. The exact rules, the
limits, [the choice between a fresh query, a view and a live
query](#choosing) and [every message](#messages) are here.

The examples use the three employees of the staff table. `:manager`
is a reference to the person an employee reports to. Bob reports to
Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

;; The staff table, with :manager. Bob reports to Maya, and Nora to Bob.
(def staff
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales :salary 105000 :manager 102}])))

;; The message of the error that a call throws.
(defn message [f] (try (f) (catch :default error (ex-message error))))
```

## Three functions make, read and remove a view { #functions }

| Call | Returns | Taught in |
| --- | --- | --- |
| `(d/materialise db name query & inputs)` | A new database that holds the view and its result. | [`d/materialise`](views.md#materialise) |
| `(d/view db name)` | The result of the view in that database. Nothing is computed. | [`d/view`](views.md#reading-a-view) |
| `(d/drop-view db name)` | A new database without the view. | [`d/drop-view`](view-composition.md#drop-view) |

**The name** is a keyword other than `:db/id`. It names no attribute
of the schema and no view that the database already has. Views,
derived attributes and closures share one set of names.

**The database given to a call is unchanged.** A view is part of a
[database value](views.md#database-value). `d/materialise`,
`d/drop-view` and a transaction each return a new database, and the
one they were given keeps the views and the results it had.

[`d/explain`](explain.md#explain-keys) takes the arguments of `d/view`
and describes how the view reads its sources and what it keeps.

## What each part of a query may be in a view { #query-parts }

`d/materialise` takes a query as `d/q` does, with every section and
every kind of clause, and
[what the language omits](queries.md#limits) it omits for a view too.
The table says what is particular to a view. Its last column links to
the account of how a view keeps that part current.

| Part of a query | In a view | Taught in | Kept current by |
| --- | --- | --- | --- |
| Patterns, predicates and arithmetic | As in `d/q`. A predicate or an expression that throws for a row which a transaction brings [refuses the transaction](view-transactions.md#views-can-reject-a-transaction). | [`d/materialise`](views.md#materialise) | [Signed changes](differential.md#signed-changes) |
| Inputs | Fixed when the view is registered. A collection, a tuple or a relation that is given as a collection or a sequence is copied into a vector then, and the view and [its snapshot](#snapshots) keep the copy. | [Fixed inputs](views.md#a-views-inputs-are-fixed) | [A source that never changes](maintain-sources.md#inputs) |
| Rules | Fixed with the inputs. Each call is replaced by the clauses of its rule when the view is registered, so the view is that of the query written out and does the same work for a transaction. | [Fixed inputs](views.md#a-views-inputs-are-fixed) | The clauses of the rule |
| Negation and `missing?` | As in `d/q`. | [Absent values](query-absence.md#negation) | [Negation](maintain-clauses.md#negation) |
| `or` and `or-join` | As in `d/q`. | [Or and or-join](query-or.md#or) | [`or`](maintain-clauses.md#or) |
| `get-else` | As in `d/q`. | [Absent values](query-absence.md#get-else) | [`get-else`](maintain-clauses.md#get-else) |
| Aggregates and `:with` | As in `d/q`. A function that throws for a value which a transaction brings refuses the transaction. | [Aggregates](aggregates.md) | [A view of aggregates](maintain-aggregates.md#maintained-aggregates) |
| View clause | Reads a view that was registered earlier. It cannot read a view with a pulled column, or one with an order, a limit or an offset. | [A view clause](view-composition.md#composing-views) | [Views that read views](maintain-sources.md#views-on-views) |
| The forms of `:find`, and `:keys`, `:strs` and `:syms` | Every form. [The table of forms](#form-table) says what each shows. | [Forms of a view](view-forms.md#forms) | The rows, as for any view |
| Pull expression | Yes, within [five limits](#pulled-column-limits). | [Pulled columns](view-pull.md#pulled-columns) | [A pulled column](maintain-pull.md#pulled-columns) |
| `:order-by`, `:limit` and `:offset` | Yes, on [five conditions](#window-conditions). | [Windows](view-windows.md#windows) | [An order](maintain-windows.md#windows) |

## What `d/view` returns for each form, and what a change of rows keeps { #form-table }

| Form of `:find` | `d/view` returns | With no row | When a row enters or leaves |
| --- | --- | --- | --- |
| Relation | A set of rows | `#{}` | The set is new. A row that stayed is the object it was. |
| Relation with `:keys`, `:strs` or `:syms` | A set of maps | `#{}` | The set is new. The map of a row that stayed is the object it was. |
| Collection | A vector of the one value of each row | `[]` | The vector is made again from every row. A value that stayed is the object it was, which matters when the values are pulled maps. |
| Tuple | One row, as a vector, or as a map with `:keys`, `:strs` or `:syms` | `nil` | The row shown stays while it is in the result. |
| Scalar | The one value of one row | `nil` | The value shown stays while its row is in the result. |

* **A transaction that changes no row returns the identical value**,
  in every form.
* **The rows stay the unit of everything else.**
  [`:view-changes`](#report) lists rows, a view clause matches rows,
  and `d/explain` counts them under `:rows` and names the form under
  `:form`.
* **A collection has no defined order**, and the order can differ
  between a fresh query and a view of the same query on the same
  database.
* **A tuple and a scalar choose a row once.** `d/q` and `d/view` can
  show different rows where several qualify. A row with a pulled map
  stays the row shown for as long as its entity qualifies, with the
  map as it is now. A change to a plain value beside the map in a
  tuple makes another row, as it does in a row of plain values.
* **An order settles the choice.** With `:order-by`, `:limit` or
  `:offset` the relation and the collection form return a vector in
  order, the tuple and the scalar form return the first row and the
  first value, and every form equals what `d/q` returns.
* **A restored view shows the same form**, since
  [a snapshot](#snapshots) saves its query. A tuple or a scalar with
  several rows to choose from can show another of them after
  `d/restore`.

```clojure
;; The collection form: the engineers' names as a vector.
(def named
  (d/materialise staff :names
    '[:find [?name ...] :where [?e :dept :engineering] [?e :name ?name]]))

;; d/explain names the form and counts the rows behind it.
(select-keys (d/explain named :names) [:form :rows]) ;; => {:form :collection :rows 2}

;; The scalar form with no row: nobody is in the department :legal.
(d/view (d/materialise staff :lawyer '[:find ?name . :where [?e :dept :legal] [?e :name ?name]])
        :lawyer)
;; => nil
```

## Which edits change a view of IDs, and which a view with a pulled column { #ids-or-maps }

| `:find` of the view | The result changes when | The result stays the same object when |
| --- | --- | --- |
| `?e` | An entity begins or ceases to satisfy `:where`. | An attribute of one of its entities changes that `:where` does not read. |
| `(pull ?e pattern)` | An entity begins or ceases to satisfy `:where`, or a fact that one of the pulls read changes. | A fact changes that neither `:where` nor any pull read. |

[Pulled columns](view-pull.md#pulled-columns) shows both views across
one change of name.

## Five limits of a view with a pulled column { #pulled-column-limits }

* **No view clause reads the view.** A query that names it in a view
  clause is refused with `A view with a pulled column cannot be read
  by a view clause`. The view's own query can hold view clauses.
* **`d/derive` refuses the query**, with `A derived attribute cannot
  hold a pulled map`.
* **Every row holds an entity ID in the pulled position.**
  `d/materialise` throws `A pulled variable must be bound to entity
  IDs` when a row of the database holds another value there, and a
  transaction that brings such a row is refused. A `get-else` default
  that feeds the pulled variable must be an ID for the same reason:
  with a default of 0, retracting the attribute from one entity is
  such a transaction. With `:order-by`, `:limit` or `:offset` the view
  pulls the entities of its window alone, and it still tests the
  pulled position of each row that enters the result, as
  [a fresh query does](queries.md#pulled-ids-in-every-row). The
  transaction that is refused is the one that writes the value,
  wherever its row stands in the order.
* **A map nests only as deep as a row can be hashed.** The limit is
  that of [a fresh query](queries.md#pulled-map-depth) whose rows are
  a set, which meets it in a set of more than eight rows, or in one
  row whose map holds a set of more than eight maps above its deep
  part. A view meets it at any size
  and in every form: `d/materialise` throws for a map that deep, and a
  transaction that would nest one that deep is refused.
* **With a window, the depth of a map is tested when its row enters
  the window.** How deep a map nests is known only once it is pulled,
  and the view pulls the rows of the window and no others. So
  `d/materialise` succeeds while a row with a map too deep stands
  outside the window, and the transaction that brings the row in is
  refused. That transaction need not touch the row or its map:
  retracting a row above it moves it up. A recursion with a depth,
  such as `{:manager 100}`, keeps every map shallow and rules this
  out.

The view below pulls the manager of each person in Sales, with 0
where there is none. Nora has a manager when the view is registered.

```clojure
(def bosses
  (d/materialise staff :bosses
    '[:find (pull ?m [:name]) :where [?e :dept :sales] [(get-else $ ?e :manager 0) ?m]]))

(d/view bosses :bosses) ;; => #{[{:db/id 102 :name "Bob"}]}
;; Retracting Nora's manager would put 0 in the pulled position.
(message (fn [] (d/db-with bosses [[:db/retract 103 :manager]])))
;; => "Updating view :bosses failed. A pulled variable must be bound to entity IDs"
```

## Five conditions that an order sets on a view { #window-conditions }

* **The limit and the offset are fixed.** A number written in the
  query and a number given as an input are both part of the view's
  definition. A [live query](live-lists.md#sorted-pages) takes the page
  as an argument of its subscription.
* **Without a limit the window is every row from the offset on.**
  Each transaction that changes the rows then
  [reads all of them](maintain-windows.md#window-cost), and
  [Measured costs](measurements.md#window-maintenance) gives the
  figures.
* **The order is the query's.** An order term is a term of `:find`,
  and values are compared in
  [one fixed order](queries.md#order-of-values), strings by code unit.
  A list in an order that a query cannot give is
  [sorted where it is used](live-lists.md#ordering).
* **No view clause reads the view.** A query that names it in a view
  clause is refused with `A view with an order, a limit or an offset
  cannot be read by a view clause`.
* **`d/derive` refuses the query**, with `A derived attribute cannot
  have an order, a limit or an offset`.

The tuple and the scalar form show the first row, so their view
[keeps a window of one row](maintain-windows.md#window-forms). With a
pulled column
[the window is cut before anything is pulled](maintain-windows.md#window-pull).
`:view-changes` lists the rows that entered and
left the window, and not those that entered and left the rows outside
it.

The limit of the view below arrives as an input.

```clojure
(def paged
  (d/materialise staff :page
    '[:find ?pay ?name
      :in $ ?n
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit ?n]
    2))  ;; The value of ?n.

(d/view paged :page) ;; => [[120000 "Maya"] [105000 "Nora"]]
```

## The order in which a transaction brings views up to date { #update-order }

Views are brought up to date
[in the order of their registration](maintain-sources.md#views-on-views),
except that a view with a pulled column
[comes after every other view](maintain-pull.md#pull-order), whenever
it was registered. A view is
[left alone](maintain-sources.md#views-on-views) when the transaction
changed no attribute and no view that it reads.

`d/snapshot` lists the views in this order. Below, `:cards` is
registered first and listed last.

```clojure
(def registered
  (-> staff
      (d/materialise :cards '[:find (pull ?e [:name]) :where [?e :dept :engineering]])
      (d/materialise :ids '[:find ?e :where [?e :dept :engineering]])
      (d/materialise :headcount '[:find (count ?e) :where [(:view :ids) ?e]])))

;; The names of the views, in the order of the snapshot's definitions.
(mapv second (:definitions (d/snapshot registered))) ;; => [:ids :headcount :cards]
```

## What the report of a transaction holds for a view { #report }

| Key of the report | Holds for a view | The view has an entry |
| --- | --- | --- |
| `:view-changes` | A map from each row that entered the result to `1` and from each row that left it to `-1`. A row whose value changed is two rows. | When a row entered or left, which for a tuple or a scalar may be a row that the view does not show. |
| `:work` | Counts of the work done to bring the view up to date. | When the transaction changed an attribute or a view that it reads, whether or not its result changed. |

The rows under `:view-changes` are rows
[whatever form the view shows](#form-table), and for a view with an
order they are the rows that entered and left
[the window](#window-conditions).
[`:view-changes`](view-transactions.md#view-changes) is taught with
the report.
[A rules engine](https://day8.github.io/evacol-rules/guide-engine/)
is built on it: a row that entered a view is a rule's cue to act.

The entry of a view under `:work` is a map of counts, not times.
[Explain and work counts](explain.md#work-keys) lists its keys for
each kind of view, and
[says how to read them](explain.md#reading-the-counts).

The view `:engineers` below reads `:dept` and `:name`. The first
transaction moves Nora to Engineering and changes the result. The
second gives her a new name while she is in Sales: the view is
brought up to date and its result stays as it was. The third changes
a salary, which the view does not read.

```clojure
;; The engineers, as an ID and a name. The view reads :dept and :name.
(def watched
  (d/materialise staff :engineers
    '[:find ?e ?name
      :where [?e :dept :engineering]
             [?e :name ?name]]))

;; Nora moves to Engineering, and the result changes.
(def report (d/with watched [{:db/id 103 :dept :engineering}]))

(:view-changes report) ;; => {:engineers {[103 "Nora"] 1}}
(:work report) ;; => {:engineers {:stage-deltas [1 1] :output-count 1}}

;; A new name for Nora in Sales: work is done, and no row changes.
(select-keys (d/with watched [{:db/id 103 :name "Nora B."}]) [:view-changes :work])
;; => {:view-changes {} :work {:engineers {:stage-deltas [0 0] :output-count 0}}}
;; A salary, which the view does not read: no entry under :work.
(select-keys (d/with watched [{:db/id 103 :salary 110000}]) [:view-changes :work])
;; => {:view-changes {} :work {}}
```

A transaction that a view cannot be brought up to date with returns
no report and no database. It throws, and the error carries the name
of the view under `:view`, beside the data of the error that the view
met.

## A view registered before the first facts follows the load { #loading }

`d/db-with` gives the first facts of an empty database to
[a loader](transaction-reference.md#loader). A view gives the same
result whichever path loaded the facts. A view that exists before the
load still costs work during it: it receives the changes for the
attributes it reads, and a [live query](re-frame2.md#live-query) that
is already open on the database needs the complete set of changes.
Loading the data before registering views avoids building those
changes.

```clojure
(def early
  (-> (d/empty-db {:name {:type :string} :dept {:type :keyword}})
      ;; The view is registered while the database is empty.
      (d/materialise :engineers
        '[:find ?name :where [?e :dept :engineering] [?e :name ?name]])
      ;; The first facts arrive afterwards, and the view follows the load.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering}
                  {:db/id 103 :name "Nora" :dept :sales}])))

(d/view early :engineers) ;; => #{["Maya"]}
```

## A snapshot saves the definition of a view and none of its rows { #snapshots }

[`d/snapshot`](saving.md#snapshot) puts one entry for each view in
`:definitions`, in the order in which
[a transaction brings the views up to date](#update-order).

| The view was made with | Its entry |
| --- | --- |
| `d/materialise` | `[:materialise name query inputs]` |
| `d/derive` | `[:derive name spec query inputs]` |
| `d/closure` | `[:closure name attribute]` |

An entry holds the query as it was given and the inputs as the view
keeps them: a collection as the vector it was copied into, and a set
of rules whole. No row of a result is saved. Two databases have the
same views when the `:definitions` of their snapshots are equal.

[`d/restore`](saving.md#restore) registers each definition in turn,
which runs every query in `:definitions` again and computes each
result from the facts. A large join or a transitive closure can
produce a large result from a small definition.

```clojure
;; The entry of :page: its query as given, and its input in a vector.
(first (:definitions (d/snapshot paged)))
;; => [:materialise :page [:find ?pay ?name :in $ ?n :where [?e :name ?name] [?e :salary ?pay] :order-by [?pay :desc] :limit ?n] [2]]

;; A collection input that is given as a lazy sequence.
(def some-names
  (d/materialise staff :some
    '[:find ?name :in $ [?e ...] :where [?e :name ?name]]
    (map inc [100 101])))

;; The entry keeps the input as the vector it was copied into.
(peek (first (:definitions (d/snapshot some-names)))) ;; => [[101 102]]

;; d/restore registers each definition and computes its result again.
(d/view (d/restore (d/snapshot registered)) :headcount) ;; => #{[2]}
```

## What `d/derive` and `d/closure` add to a view { #derive-and-closure }

Two other functions register a view and do more with its result. Each
is a view to `d/view` and to `d/drop-view`, and dropping one also
removes its attribute from the database.

| Function | What it adds | What it refuses | Explained in |
| --- | --- | --- | --- |
| `d/derive` | It writes the rows of the view back into the database as a read-only attribute. | A specification that is not a map, that sets `:upsert?` or that [a schema would refuse](transaction-reference.md#messages-schema). A query that is not in the relation form with two terms, an entity and a value: a collection, a tuple or a scalar form, `:keys`, `:strs` or `:syms`, a pull expression, and `:order-by`, `:limit` or `:offset`. [The query reference](queries.md#messages-derive) gives each message. A name that a pull pattern reads as a [reverse reference](pull-references.md#reverse), such as `:_manager` in a database that has `:manager`. | [Derived attributes](derive.md#derive) |
| `d/closure` | It maintains every pair of entities that one reference attribute joins in one or more steps. | An attribute that is not a reference, and a name that a pull pattern reads as a reverse reference. It takes no query. | [Transitive closure](recursion.md#closure) |

A derived attribute adds a check to every transaction. The rows of
its view must fit [the type and the cardinality](derive.md#spec) that
the attribute declares, and a transaction whose rows do not is
[refused](view-transactions.md#views-can-reject-a-transaction).

## Choosing between `d/q`, a view and a live query { #choosing }

A live query is a view that belongs to a
[re-frame2](re-frame2.md#live-query) subscription and not to the
database. A component of the user interface reads the subscription
while it is on screen, and the view is released
[when the last reader leaves](live-lifetime.md#in-an-application).

The three ways of getting a result take the same query. They differ
in how long the result is kept and in who releases it.

| What is needed | Use | How long the result is kept |
| --- | --- | --- |
| One answer from one database | `(d/q query db)` | For that call. Nothing is retained. |
| A result that stays current, that other queries read, or whose definition `d/snapshot` saves | `d/materialise`, read with `d/view` | In that database and every database made from it, until `d/drop-view`. |
| A result for an open screen in a re-frame2 application | `live/query` in a subscription | While at least one subscriber remains. Nothing is written into the database value. |

`d/q` is also the choice when the inputs differ from call to call,
because a view's inputs are fixed. A live query keeps its working
state outside the database value, so the database carries no views
that exist only for the screen.

Between `d/q` and a view the question is one of cost: a view is paid
for when it is built and at each transaction, and a fresh query at
each read.
[When a view repays its cost](measurements.md#when-a-view-pays-off)
measures both for one query.

## Each message, its cause and where it is explained { #messages }

A call that is refused throws an error, and `ex-message` gives the
text in the first column. The table holds every message that
`d/materialise`, `d/view` and `d/drop-view` give of their own, and
those that a view clause and a transaction give for a view.

`d/materialise` checks its query as `d/q` does and runs it once, so
it also gives [every message that refuses a query](queries.md#messages).
A message that is found while a query runs, such as `Expected numeric
operands`, comes bare from `d/materialise` when a row already in the
database causes it, and after `Updating view` from the transaction
that brings the row.

| Message | Cause | Explained in |
| --- | --- | --- |
| `Invalid or duplicate view name` | The name given to `d/materialise`, `d/derive` or `d/closure` is not a keyword, is `:db/id`, or is already the name of an attribute or of a view. | [`d/materialise`](views.md#materialise) |
| `A derived attribute cannot have the name of a reverse reference` | The name given to `d/derive` or `d/closure` begins with an underscore and the rest of it names an attribute of the database, as `:_manager` does beside `:manager` and `:org/_parent` beside `:org/parent`. A pull pattern reads such a name as a reverse reference, and an attribute of that name would change what a pattern already in a view means. The data of the error holds the name under `:attribute` and the attribute it would be read from under `:reference`. | [What `d/derive` and `d/closure` refuse](#derive-and-closure) |
| `Unknown view` | `d/view`, `d/drop-view` or `d/explain` is given a name under which the database holds no view. | [`d/view`](views.md#reading-a-view) |
| `View still has dependents` | `d/drop-view` names a view, a derived attribute or a closure that another view reads: in a clause, as the attribute of a closure, or by name in a pull pattern, where `*` does not count. The data of the error holds the name under `:view` and the views that read it under `:dependents`. | [`d/drop-view`](view-composition.md#drop-view) |
| `Derived attributes require a specification` | The `spec` given to `d/derive` is not a map. | [`d/derive`](derive.md#derive) |
| `A derived attribute cannot upsert` | The `spec` given to `d/derive` sets `:upsert?` to a truthy value. | [`d/derive`](derive.md#derive) |
| `Closure needs a reference attribute` | The attribute given to `d/closure` is not declared with `:type :ref`. | [`d/closure`](recursion.md#closure) |
| `Updating view :bosses failed.` followed by the message of the cause | A transaction changed a fact that the view `:bosses` reads, and the view could not be brought up to date. The data of the error is that of the cause, with the name under `:view`. | [A view can reject a transaction](view-transactions.md#views-can-reject-a-transaction) |
| `Unknown view or invalid tuple width` | A view clause names a view that the database does not hold, or gives more or fewer terms than the view has columns. | [A view clause](view-composition.md#composing-views) |
| `Weight overflow` | The query derives one row of a view, or one binding on the way to a row, in more ways than a number counts exactly, which is 9,007,199,254,740,991. Each of five patterns that share only a value takes any entity that has the value, whichever the other four take, so 1,553 such entities derive one row in 1,553 × 1,553 × 1,553 × 1,553 × 1,553 ways, which is 9,033,525,579,302,993. Under `:tuple` the data of the error holds what was being counted: a row of the view, or a binding as a map from each variable to its value. | [The support count of a row](maintain-cancellation.md#support-counts) |
| `A view with a pulled column cannot be read by a view clause` | A view clause names a view whose query has a pull expression. | [What a pulled column rules out](view-pull.md#pulled-column-rules) |
| `A view with an order, a limit or an offset cannot be read by a view clause` | A view clause names a view whose query has `:order-by`, `:limit` or `:offset`. | [A view is one window](view-windows.md#one-window) |
| `A pulled variable must be bound to entity IDs` | A row of a view with a pulled column holds a value that is not an entity ID in the pulled position, inside the window or outside it. | [The limits of a pulled column](#pulled-column-limits) |
| `A pulled map nests too deep for a row, which is hashed and compared. Give the recursion a depth, as in {:leader 100}, or read the entity with d/pull. Pattern: [:name {:manager ...}]` | A row of a view holds a map that a recursive pattern nested some thousands of levels deep. | [The depth of a pulled map](queries.md#pulled-map-depth) and [the limits of a pulled column](#pulled-column-limits) |

The calls below give each message of the table but three.
`Updating view` is the result of the example under
[the limits of a pulled column](#pulled-column-limits), `Weight
overflow` needs 1,553 entities, and the last message needs a chain of
some thousands of entities.

```clojure
;; Each call is refused, and message returns the text of its error.
(message (fn [] (d/materialise registered :ids '[:find ?e :where [?e :dept :sales]])))
;; => "Invalid or duplicate view name"
(message (fn [] (d/derive staff :_manager {:type :ref} '[:find ?e ?m :where [?e :manager ?m]])))
;; => "A derived attribute cannot have the name of a reverse reference"
(message (fn [] (d/view staff :ids)))
;; => "Unknown view"
(message (fn [] (d/drop-view registered :ids)))
;; => "View still has dependents"
(message (fn [] (d/q '[:find ?e :where [(:view :ids) ?e _]] registered)))
;; => "Unknown view or invalid tuple width"
(message (fn [] (d/q '[:find ?card :where [(:view :cards) ?card]] registered)))
;; => "A view with a pulled column cannot be read by a view clause"
(message (fn [] (d/q '[:find ?name :where [(:view :page) _ ?name]] paged)))
;; => "A view with an order, a limit or an offset cannot be read by a view clause"
(message (fn [] (d/materialise staff :depts '[:find (pull ?name [:dept]) :where [_ :name ?name]])))
;; => "A pulled variable must be bound to entity IDs"
```
