# Materialised views: keeping a query result current

A **materialised view** is a named query whose result the database
keeps current. `d/materialise` registers the query and computes its
result once. After that, every transaction updates the result from
the facts it changed, and `d/view` reads the stored result without
running the query.

A view moves work from the read to the write. It takes time and
memory to build, and each transaction that changes a fact the view
reads does some extra work. In return a read costs one lookup, and a
transaction that leaves the result unchanged hands back the very same
result object.

## `d/materialise` registers a query and computes its result once { #materialise }

`(d/materialise db name query & inputs)` returns a new database that
holds the query, its current result and the working state needed to
update that result. The database passed in is unchanged.

* **`name`** is a keyword. It identifies the view to `d/view`, to
  `d/drop-view` and to other queries. It can't be `:db/id`, the name
  of an attribute or the name of a view the database already has. Any
  of those throws `Invalid or duplicate view name`.
* **`query`** is a query vector, as [`d/q`](queries.md#query-shape)
  takes it. A view and a fresh query share one compiler, so a view
  accepts the same clauses and has the same
  [limits](queries.md#limits).
* **`inputs`** are the values for the query's
  [`:in` variables](query-inputs.md#inputs), in order.

The query below lists the engineers who earn at least $100,000. `d/q`
answers it once. `d/materialise` registers it as the view `:seniors`.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(d/q seniors db) ;; => #{[101 "Maya"]}

(def db0 (d/materialise db :seniors seniors))

(try (d/materialise db0 :salary seniors) (catch :default e (ex-message e)))
;; => "Invalid or duplicate view name"
```

`db0` holds the facts of `db` and the view. The second call fails
because `:salary` is already the name of an attribute.

From registration on, the view takes part in every transaction on
`db0` and on the databases made from it. If updating a view throws,
the transaction throws and
[no new database is produced](#views-can-reject-a-transaction).

Two other functions register a view and do more with its result.
[`d/derive`](derive.md#derive) writes a two-column result back
into the database as a read-only attribute.
[`d/closure`](recursion.md#closure) maintains the transitive closure
of a reference attribute.

### A view's inputs are fixed { #a-views-inputs-are-fixed }

The inputs given to `d/materialise` belong to the view's definition.
The view is kept current for those values and no others. A different
value needs a second view under another name, or a fresh query. A
[collection input](query-inputs.md#collection-inputs) is fixed in the same
way: the view follows exactly the elements it was registered with. A
collection given as a sequence is copied into a vector when the view
is registered, and the view and its snapshot keep the copy.

A set of [rules](query-rules.md#rules) is an input as well. Each call to
a rule is replaced by the clauses of the rule when the view is
registered, so the view is maintained exactly as a view of the query
written out would be, and it does the same work for a transaction.
The view keeps the rules it was given, and a
[snapshot](transaction-reference.md#snapshot-keys) saves them with the query.

For example, the query below takes its threshold as the input
`?minimum`. The view `:six-figures` is registered with 100000. A
fresh query with 95000 returns a different result and has no effect
on the view.

```clojure
(def paid-at-least
  '[:find ?e ?name
    :in $ ?minimum
    :where
    [?e :salary ?pay]
    [(>= ?pay ?minimum)]
    [?e :name ?name]])

(def with-floor (d/materialise db :six-figures paid-at-least 100000))

(d/view with-floor :six-figures) ;; => #{[101 "Maya"] [103 "Nora"]}
(d/q paid-at-least with-floor 95000)
;; => #{[101 "Maya"] [102 "Bob"] [103 "Nora"]}
(d/view with-floor :six-figures) ;; => #{[101 "Maya"] [103 "Nora"]}
```

## `d/view` returns the stored result { #reading-a-view }

`(d/view db name)` returns the view's result. It is a set of rows, or
a vector of rows for a query [with an order](#windows), and it is
equal to what `d/q` returns for the view's query and inputs on that
database, or those rows in the
[form that the query asks for](#forms). `d/view` runs nothing. The
result is stored in the database
value and is fetched by name. A name the database doesn't have throws
`Unknown view`.

**A view belongs to one database value.** A transaction on a database
that has views returns a new database with the updated results. The
[earlier database](values.md#database-values) keeps the results it
had, in the same way that it keeps its facts.

For example, `db0` has the view and `db`, the database that was passed
to `d/materialise`, does not.

```clojure
(d/view db0 :seniors) ;; => #{[101 "Maya"]}
(= (d/view db0 :seniors) (d/q seniors db0)) ;; => true

(try (d/view db :seniors) (catch :default e (ex-message e)))
;; => "Unknown view"
```

[`d/explain`](differential.md#explain) takes the same two arguments
and describes how the view reads its sources.

## An unchanged result keeps its identity { #result-identity }

**A transaction that leaves a view's result unchanged returns the very
same result object.** `d/view` on the new database and on the earlier
one then return values that are `identical?`, not only equal. A new
set is built only when a row enters or leaves the result.

The rule looks at the rows of the result, not at the facts the query
read. A transaction can change a fact that the query tests and still
leave every row as it was.

For example, Bob earns $95,000 and gets two raises of $10,000. The
first takes him past the threshold and adds his row. The second
changes his salary again, but `:seniors` returns only IDs and names,
and neither of those changed. **The database changed twice and the
result changed once.**

```clojure
(def db1 (d/db-with db0 [{:db/id 102 :salary 105000}]))
(def db2 (d/db-with db1 [{:db/id 102 :salary 115000}]))

(d/view db0 :seniors) ;; => #{[101 "Maya"]}
(d/view db1 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}
(d/view db2 :seniors) ;; => #{[101 "Maya"] [102 "Bob"]}

(identical? (d/view db0 :seniors) (d/view db1 :seniors)) ;; => false
(identical? (d/view db1 :seniors) (d/view db2 :seniors)) ;; => true

(d/q '[:find ?pay :where [102 :salary ?pay]] db2) ;; => #{[115000]}
(= (d/view db2 :seniors) (d/q seniors db2))       ;; => true
```

Each of the three databases returns its own result. `db1` and `db2`
hold different salaries for Bob and share one result object, which
still equals a fresh query on `db2`. The
[browser playground](playground.md) applies the same two raises and
reports the identity of the result after each.

Identity gives a reader an inexpensive test. `identical?` compares two
references whatever the size of the result, and a true answer means
that nothing which depends on the result needs to be recomputed or
redrawn. A view that reads `:seniors` has
[nothing to process](differential.md#views-on-views) after the second
raise.

Identity is not kept when any row changes. If `:find` also returned
`?pay`, the second raise would replace Bob's row and produce a new
set. [Cancellation](differential.md#cancellation) shows that case.

<details markdown="1">
<summary>Which rows did a transaction add or remove?</summary>

`d/with` applies a transaction as `d/db-with` does and returns a
[report](transaction-report.md#transaction-report) in place of the bare database.
The report's `:view-changes` maps each view that changed to its
changed rows, with `1` for a row that entered the result and `-1` for
a row that left. A view whose result kept its identity is absent.

```clojure
(:view-changes (d/with db0 [{:db/id 102 :salary 105000}]))
;; => {:seniors {[102 "Bob"] 1}}
(:view-changes (d/with db1 [{:db/id 102 :salary 115000}]))
;; => {}
```

[A rules engine in 30 lines](rules.md) is built on this report:
a row that entered a view is a rule's cue to act.

</details>

## A view can reject a transaction { #views-can-reject-a-transaction }

A transaction must leave every view of the database computable. Each
view whose inputs changed is brought up to date as part of the
transaction. If that update throws, the transaction throws and returns
no database. A value that the schema accepts can therefore still be
refused.

The exception's message begins `Updating view`, names the view and
ends with the original message. Its data is the original data with the
view's name added under `:view`.

For example, `:level` below is an `:any` attribute, so it accepts
both a number and a string. The view's
[predicate](query-predicates.md#predicates) `[(>= ?level 3)]` needs a number
on each side.

```clojure
(def levels
  (-> (d/empty-db {:name {:type :string} :level {:type :any}})
      (d/db-with [{:db/id 101 :name "Maya" :level 3}
                  {:db/id 102 :name "Bob"  :level 2}
                  {:db/id 103 :name "Nora"}])))

(def graded
  (d/materialise levels :senior
    '[:find ?name
      :where [?e :level ?level]
             [(>= ?level 3)]
             [?e :name ?name]]))

(d/view graded :senior) ;; => #{["Maya"]}

(d/pull (d/db-with levels [{:db/id 103 :level "principal"}]) [:level] 103)
;; => {:db/id 103 :level "principal"}

(try (d/db-with graded [{:db/id 103 :level "principal"}])
     (catch :default error [(ex-message error) (:view (ex-data error))]))
;; => ["Updating view :senior failed. Expected numeric operands" :senior]
```

The same edit succeeds on `levels`, which has no view, and fails on
`graded`, whose view cannot compare `"principal"` with `3`.

A [derived attribute](derive.md#spec) adds a check of the same kind.
The rows its view produces must fit the type and the cardinality the
attribute declares.

## A view can read another view { #composing-views }

A query can read the rows of a view in the way a pattern reads facts.
The clause `[(:view :name) term …]` matches the rows of the view
`:name`. It has one term for each column of that view's `:find`, in
order, and a term is a variable, a constant or the wildcard `_`. The
view must already be registered in the database, and the number of
terms must equal its number of columns. Otherwise the query is
rejected with `Unknown view or invalid tuple width`.

The clause is valid in a fresh query and in the query of another view.
A view that reads another view **depends on** it. Within one
transaction the first view is updated first, and its changed rows are
the only input the dependent view receives from it. A transaction
that leaves the first view unchanged gives the dependent view nothing
to do.

For example, `:headcount` counts the rows of `:seniors` with the
[aggregate](aggregates.md) `count`. Moving Bob to Sales removes his
row from `:seniors`, and the count follows.

```clojure
(def counted
  (d/materialise db2 :headcount
    '[:find (count ?e) :where [(:view :seniors) ?e _]]))

(d/view counted :headcount) ;; => #{[2]}
(d/q '[:find ?name :where [(:view :seniors) _ ?name]] counted)
;; => #{["Maya"] ["Bob"]}

(def moved (d/db-with counted [{:db/id 102 :dept :sales}]))

(d/view moved :seniors)     ;; => #{[101 "Maya"]}
(d/view moved :headcount)   ;; => #{[1]}
(d/view counted :headcount) ;; => #{[2]}
```

The last line reads the earlier database, which still holds the count
it had before the move.

Composition suits a result that several other queries start from. The
shared view is computed and updated once, and a transaction that
leaves its rows unchanged stops there. Keeping only the columns the
other queries need makes that more likely. A single query is better
left whole, because the extra view also takes time and memory to build
and update.

## A view shows the form its query asks for { #forms }

A view's query can be written in any
[form of `:find`](query-forms.md#find-forms), with or without
[`:keys`](query-forms.md#return-maps). `d/view` then returns a value in
the form that `d/q` returns for that query: a vector of values, one
row, one value, or maps in place of rows. The value is made from the
rows that a fresh query finds. Rows as maps are therefore equal to
the fresh result, a collection holds the same values in
[an order of its own](query-forms.md#find-forms), and a tuple or a scalar
shows one row of the same result. A query
[with an order](#window-forms) settles both, and its view shows what
`d/q` returns. **The view still keeps rows.** A
form is a way of showing rows, so the view maintains its rows as
every view does and keeps the value it shows beside them.

For example, `:payroll` is the total of the engineers' salaries as
one number, and `:names` is their names as a vector.

```clojure
(def shown
  (-> db2
      (d/materialise :payroll
        '[:find (sum ?pay) . :with ?e :where [?e :dept :engineering] [?e :salary ?pay]])
      (d/materialise :names
        '[:find [?name ...] :where [?e :dept :engineering] [?e :name ?name]])))

(d/view shown :payroll)      ;; => 235000
(sort (d/view shown :names)) ;; => ("Bob" "Maya")

(def hire [{:db/id 104 :name "Asha" :dept :engineering :salary 90000}])
(def hired (d/db-with shown hire))

(d/view hired :payroll)      ;; => 325000
(sort (d/view hired :names)) ;; => ("Asha" "Bob" "Maya")
```

Whatever reads the rows of a view reads them as before.

* **A transaction reports rows.** `:view-changes` lists the rows that
  entered and left, and `:work` counts rows, whatever the view shows.
* **A view clause matches rows.** `[(:view :names) ?name]` matches
  each name, and `[(:view :payroll) ?total]` matches the one row of
  the total.
* **`d/explain` counts rows** under `:rows`, and names the form under
  `:form`.

```clojure
(:view-changes (d/with shown hire))
;; => {:payroll {[235000] -1 [325000] 1} :names {["Asha"] 1}}

(d/q '[:find (count ?name) . :where [(:view :names) ?name]] hired) ;; => 3

(select-keys (d/explain hired :names) [:form :rows]) ;; => {:form :collection :rows 3}
```

**The value shown keeps its identity as the rows do.** A transaction
that leaves the rows unchanged returns the very same vector or map.
When rows change, each form keeps what it can.

* **Rows as maps.** The set is new, and the map of every row that
  stayed is the same object. One map is built for each row that
  entered, and the view keeps its rows and its maps.
* **A collection.** The vector is made again from the rows whenever
  a row enters or leaves, so the cost of such a change grows in
  proportion to the length of the vector, where a set of rows is
  updated at a cost that does not. Each value that stayed is the same
  object, which matters where the values are
  [pulled maps](#pulled-columns).
* **One row or one value.** When the query matches several rows, the
  tuple and the scalar form show one of them. The view goes on
  showing that row for as long as it is in the result, and turns to
  another only when it leaves. A row of plain values that changes is
  another row: when a value in the row shown changes, that row has
  left, and the view may show any row that qualifies. A row with a
  [pulled map](#pulled-columns) keeps showing the same entity while
  it qualifies, with the map as it is now. A fresh query has no
  earlier answer to keep to, so `d/q` and `d/view` can show different
  rows of such a result.

```clojure
(def nora (d/db-with hired [{:db/id 103 :name "Nora B"}]))

(identical? (d/view hired :names) (d/view nora :names))  ;; => true
(identical? (d/view shown :names) (d/view hired :names)) ;; => false
```

Nora is in Sales, so her new name changes no row of `:names` and the
vector is the same object. The hire changed a row and built a new
vector.

In [the comparison](datascript-benchmarks.md#forms), a view that shows
2,500 IDs as a vector takes several times as long to follow a
transaction that adds one as a view of one count takes for the same
transaction. The difference is the time to make the vector again,
and it grows with the length of the vector.

A [derived attribute](derive.md#derive) stores rows of an entity and
a value, and `d/derive` rejects a query in any other form. A
[snapshot](transaction-reference.md#snapshot-keys) saves the query of a view, so
a restored view shows the same form, though a tuple or a scalar with
several rows to choose from can show another of them.

## A pulled column follows every fact its pull read { #pulled-columns }

The `:find` of a view can hold a
[pull expression](query-pull.md#pull-in-find). The view then stores rows
of maps, and it keeps the maps current as it keeps the rows current.
**A transaction that changes a fact which a pull read replaces the
rows that show the map, and no others.** The fact can belong to the
pulled entity, to an entity that the pattern reaches through a
reference, or to an entity that refers back to one of those.

The view below holds a card for each engineer, with the name of the
engineer's manager inside it. The staff here have a `:manager`
reference: Bob reports to Maya.

```clojure
(def staff
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales :salary 105000 :manager 102}])
      (d/materialise :cards
        '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :dept :engineering]])))

(d/view staff :cards)
;; => #{[{:db/id 101 :name "Maya"}] [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}]}
```

Maya's name is in two of these maps: her own, and Bob's, where she is
the manager. Renaming her replaces both rows. `:view-changes` reports
each replaced row as one row that left and one that entered.

```clojure
(def renamed (d/with staff [{:db/id 101 :name "Maya R."}]))

(d/view (:db-after renamed) :cards)
;; => #{[{:db/id 101 :name "Maya R."}] [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya R."}}]}
(count (get-in renamed [:view-changes :cards])) ;; => 4
```

A fact that no pull read changes nothing. The pattern names `:name`
and `:manager`, so a raise for Bob leaves the view alone, and so does
anything that happens to Nora, who is in Sales and manages nobody in
the view. The result
[keeps its identity](#result-identity) across both.

```clojure
(def raised (d/db-with staff [{:db/id 102 :salary 99000} {:db/id 103 :name "Nora B."}]))

(identical? (d/view staff :cards) (d/view raised :cards)) ;; => true
```

Identity holds for a single row too. When one row of a view is
replaced, every other row is the same vector as before and holds the
same map, so a reader that compares rows with `identical?` redraws
only what changed. Below, Bob gets a new manager and Maya's row is
untouched.

```clojure
(def moved-up (d/db-with staff [{:db/id 102 :manager 103}]))
(defn card [db id] (first (filter #(= id (:db/id (first %))) (d/view db :cards))))

(card moved-up 102) ;; => [{:db/id 102 :name "Bob" :manager {:db/id 103 :name "Nora"}}]
(identical? (card staff 101) (card moved-up 101)) ;; => true
```

The rows themselves enter and leave as in any view. When an engineer
moves to Sales, their row leaves with its map, and the view forgets
the entity.

A pulled column sets three limits on a view.

* **No view clause can read it.** A
  [view clause](#composing-views) joins on values, and a map is the
  end of a result. A query that names such a view in a clause is
  rejected with `A view with a pulled column cannot be read by a view
  clause`. A view with a pulled column can still read other views.
* **It cannot be a derived attribute.** [`d/derive`](derive.md#derive)
  throws `A derived attribute cannot hold a pulled map`.
* **A pulled variable must be bound to entity IDs**, as in a fresh
  query. A transaction that would put any other value in the column
  [throws, and no database is produced](#views-can-reject-a-transaction).
  A `get-else` default that feeds the variable must be an ID for the
  same reason: with a default of 0, retracting the attribute from one
  entity is such a transaction. The rule holds for every row of the
  query. A view with [an order and a limit](#windows) pulls the
  entities of its window alone, and it still reads the pulled
  position of each row that enters the result. So the transaction
  that is refused is the one that writes the value, wherever its row
  stands in the order.
* **A map can nest only as deep as a row can be hashed.** A
  recursive pattern that would nest a map some thousands of levels
  deep is refused by `d/materialise`, and a transaction that would
  nest one that deep is rejected in the same way. The limit is that of
  a [fresh query](queries.md#pulled-map-depth), and it holds for a view of
  any size and in any [form](#forms): a fresh query meets it only in a
  result of more than eight rows.
* **Under an order and a limit, a map is examined when its row enters
  the window.** How deep a map nests is known only once it is pulled,
  and a view with [a window](#windows) pulls the rows of the window
  and no others. Such a view is therefore built while a row with a
  map that deep stands after its window, and it refuses the
  transaction that would bring the row in. That transaction need not
  touch the row or its map: retracting a row above it moves it up,
  and the retraction is what throws. A recursion with a depth, such as
  `{:manager 100}`, keeps every map shallow and rules this out.

A view with a pulled column is updated after every other view in a
transaction, whatever the order of registration. Its maps can show a
[derived attribute](derive.md), and they then show the value that the
same transaction gave it.
[How a pulled column is maintained](differential.md#pulled-columns)
describes what the view keeps and what a transaction costs.

## A view with an order keeps a window of its rows current { #windows }

A query can [put its rows in an order and return a window of
them](query-order.md#order-and-limit) with `:order-by`, `:limit` and
`:offset`. A view accepts the same sections. Its result is then a
vector of rows in order, and **each transaction moves rows into and
out of the window without sorting the result again.**

The view below holds the two highest salaries.

```clojure
(def ranked
  (d/materialise staff :best-paid
    '[:find ?pay ?name
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view ranked :best-paid)
;; => [[120000 "Maya"] [105000 "Nora"]]
```

To do this the view keeps every row of the query in order, not only
the rows of the window. Bob's row is not shown, and it is kept, since
it is the row that moves in when one of the two leaves.

```clojure
(d/view (d/db-with ranked [[:db/retract 101 :salary]]) :best-paid)
;; => [[105000 "Nora"] [95000 "Bob"]]
```

A row's place depends on its own values and nothing else. A row can
therefore not move while staying the same row: an employee whose
salary changes has a different row, which enters as the old one
leaves. So a window changes only when a row enters or leaves it, and
[`:view-changes`](transaction-reference.md#report-keys) reports all that
happened to it as rows with `1` and `-1`, as for any view.

```clojure
(def bob-up (d/with ranked [{:db/id 102 :salary 110000}]))

(d/view (:db-after bob-up) :best-paid)
;; => [[120000 "Maya"] [110000 "Bob"]]
(get-in bob-up [:view-changes :best-paid])
;; => {[110000 "Bob"] 1 [105000 "Nora"] -1}
```

Bob's old row was outside the window, so its leaving is not reported.
His new row entered, and it pushed Nora's out.

A transaction whose changes all fall outside the window
[leaves the result the identical vector](#result-identity), and
reports nothing for the view.

```clojure
(def bob-down (d/db-with ranked [{:db/id 102 :salary 90000}]))

(identical? (d/view ranked :best-paid) (d/view bob-down :best-paid))
;; => true
```

With a [pulled column](#pulled-columns), the window is cut first and
only its entities are pulled. The view keeps one map for each entity
that the window shows, however many rows the query finds, and it
follows the facts that those maps read. An edit to an entity outside
the window changes nothing in the result.

```clojure
(def top-two
  (d/materialise staff :top-cards
    '[:find ?pay (pull ?e [:name])
      :where [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view top-two :top-cards)
;; => [[120000 {:db/id 101 :name "Maya"}] [105000 {:db/id 103 :name "Nora"}]]
(get-in (d/explain top-two :top-cards) [:pulls 0 :entities]) ;; => 2
(get-in (d/explain top-two :top-cards) [:order :rows-in-order]) ;; => 3

(identical? (d/view top-two :top-cards)
            (d/view (d/db-with top-two [{:db/id 102 :name "Robert"}]) :top-cards))
;; => true
```

When a map in the window changes, the row that shows it is replaced at
its place in a new vector, and the other rows are the objects they
were.

### A form of `:find` shows the window { #window-forms }

A view with an order accepts every
[form of `:find`](query-order.md#ordered-forms), and the form is made from
the window. With `:keys` the result is a vector of maps in order. The
collection form gives a vector of values in order. The tuple and the
scalar form give the first row and the first value. An order leaves no
choice open, so in every form the view's value equals the value that
`d/q` returns for the same query.

```clojure
(def listed
  (d/materialise staff :pay-list
    '[:find ?name ?pay :keys name pay
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]
      :limit 2]))

(d/view listed :pay-list)
;; => [{:name "Maya" :pay 120000} {:name "Nora" :pay 105000}]

(def bob-in (d/db-with listed [{:db/id 102 :salary 110000}]))

(d/view bob-in :pay-list)
;; => [{:name "Maya" :pay 120000} {:name "Bob" :pay 110000}]
(identical? (first (d/view listed :pay-list)) (first (d/view bob-in :pay-list)))
;; => true
```

Bob's row entered the window and Nora's left it. The vector is new,
and Maya's map is the object it was, so a component that renders her
line has nothing to do. A transaction that changes nothing in the
window returns the identical vector of maps, as it does for rows.

The tuple and the scalar form show one row, so their view keeps a
window of one. The rows behind it are kept in order as for any window,
and the next one moves up when the first leaves.

```clojure
(def led
  (d/materialise staff :best-paid-person
    '[:find [?name ?pay]
      :where [?e :name ?name] [?e :salary ?pay]
      :order-by [?pay :desc]]))

(d/view led :best-paid-person) ;; => ["Maya" 120000]
(d/view (d/db-with led [[:db/retract 101 :salary]]) :best-paid-person)
;; => ["Nora" 105000]
(:order (d/explain led :best-paid-person))
;; => {:by [[?pay :desc]] :limit 1 :offset 0 :rows-in-order 3}
```

[`:view-changes`](transaction-reference.md#report-keys) reports the rows that
entered and left the window as rows, whatever form the view shows.

An order sets five conditions on a view.

* **The limit and the offset are fixed**, as
  [every input of a view is](#a-views-inputs-are-fixed). A view is one
  window. A [live query](re-frame2.md#sorted-pages) takes the page as
  an argument of the subscription.
* **A window with no limit is rebuilt when it changes.** A view with
  `:order-by` alone, or with a large limit, shows every row, and each
  transaction that changes its rows builds a new vector of all of
  them. A limit keeps that cost to the size of the window. Rows shown
  as maps under `:keys`, or with pulled maps, have a second vector of
  the same length made beside the first, so such a window costs two
  to two and a half times what its rows alone cost.
  [How a window is maintained](differential.md#windows) gives the
  figures.
* **The order is the query's.** An order term is a value of `:find`,
  and strings are compared
  [by code unit](queries.md#order-of-values). A list in an order that
  a query cannot give is
  [sorted where it is used](re-frame2.md#ordering).
* **No view clause can read it.** A query that names such a view in a
  [view clause](#composing-views) is rejected with `A view with an
  order, a limit or an offset cannot be read by a view clause`.
* **It cannot be a derived attribute.**
  [`d/derive`](derive.md#derive) throws `A derived attribute cannot
  have an order, a limit or an offset`.

## `d/drop-view` removes a view and its state { #drop-view }

`(d/drop-view db name)` returns a database without the view. Its
query, its result and its working state are gone from that database,
and later transactions no longer update it. The facts are untouched.
A name the database doesn't have throws `Unknown view`.

* **Dependent views go first.** A view that another view reads can't
  be dropped. The call throws `View still has dependents`, and the
  error's data lists them.
* **Earlier databases keep their views.** `d/drop-view` returns a new
  database value, as a transaction does. A database from before the
  call still has the view and its result.

For example, `:seniors` can't be dropped from `counted` while
`:headcount` reads it. Dropping the two in the other order succeeds.

```clojure
(try (d/drop-view counted :seniors) (catch :default e (ex-data e)))
;; => {:view :seniors :dependents [:headcount]}

(def bare (-> counted (d/drop-view :headcount) (d/drop-view :seniors)))

(:definitions (d/snapshot bare)) ;; => []
(d/q seniors bare)               ;; => #{[101 "Maya"] [102 "Bob"]}
(d/view counted :headcount)      ;; => #{[2]}
```

`:definitions` is the list of registered views in the plain data that
[`d/snapshot`](transaction-reference.md#snapshot-keys) returns. It is empty for
`bare`. The facts remain, so a fresh query still finds both engineers,
and `counted` still has both of its views.

Dropping a derived attribute also removes its column from the
database.

<span id="one-list-two-readers-in-re-frame2"></span>

A view made with `d/materialise` stays until something drops it. When
a result is wanted only while a screen is open, a
[live query](re-frame2.md#live-query) in re-frame2 ties the view to
its subscribers and releases it
[when the last one leaves](re-frame2.md#lifetime).

## Choosing between `d/q`, a view and a live query { #choosing }

The three ways of getting a result take the same query. They differ
in how long the result is kept and in who releases it.

| What is needed | Use | How long the result is kept |
| --- | --- | --- |
| One answer from one database | `(d/q query db)` | For that call. Nothing is retained. |
| A result that stays current, that other queries read, or whose definition `d/snapshot` saves | `d/materialise`, read with `d/view` | In that database and every database made from it, until `d/drop-view`. |
| A result for an open screen in a re-frame2 application | `live/query` in a subscription | While at least one subscriber remains. Nothing is written into the database value. |

`d/q` is also the choice when the inputs differ from call to call,
because a view's inputs are fixed. A live query is a view owned by a
re-frame2 subscription. It keeps its working state outside the
database value, so the database carries no views that exist only for
the screen.

## When a view repays its cost { #when-a-view-pays-off }

**A view repays its cost when the same result is read after many
transactions.** Building the view is paid once. It does more than one
run of the query does, because it also builds the state that later
updates use. From then on each transaction pays to update the view
where it would otherwise pay to run the query again. The view comes
out ahead when those savings add up to more than the cost of building
it. For a result that is read once, `d/q` is cheaper.

The figures below come from one
[Chromium run](datascript-benchmarks.md#fresh-queries-and-transactions)
of [EvaCol 0ba9084](https://github.com/day8/evacol/tree/0ba908445ed9d5484cd04d90feb4544b125e21ca)
and DataScript 1.8.1 on 16,384 employees. Both databases indexed
department and left salary unindexed. The query returned only the IDs
of the engineers earning at least $100,000. Each sample changed one
salary, starting from the same database. The timings exclude screen
rendering.

| Work on those employees | Median time |
| --- | ---: |
| Find eligible IDs once with DataScript | 5.7 ms |
| Find eligible IDs once with EvaCol | 1.06 ms |
| Build an EvaCol view once | 29.3 ms |
| Give one raise and run the EvaCol query again | 1.09 ms |
| Give one raise and read the updated EvaCol view | 0.025 ms |

In this run the saving on each raise repaid the cost of building the
view after an estimated 28 edits and reads: 29.3 ms, divided by the
1.065 ms that each read of the view saved.
[The comparison](datascript-benchmarks.md#when-a-maintained-view-pays-off)
works the figure out again for its current recording.

These figures describe one query, one size of database and one kind
of edit. DataScript was faster at individual inserts and removals.
A more complex join can do much more work than a column scan does, and
edits that affect many rows deserve a measurement of their own.
Queries and view updates run synchronously, so a long one can block a
browser's main thread. Three further things move the break-even point.

* **The size of the result.** Building thousands of result rows can
  cost more than the scan that finds them, so a total and a full list
  cost different amounts. The measurement should use the result the
  screen displays.
* **A reverse index.** A [reverse index](indexes.md#when-to-add) can
  replace the scan in the fresh query with a lookup. Its cost is the
  time to build the index and to keep it current.
* **Several readers.** Subscriptions can
  [share part of their work](measurements.md#sharing-live-indexes),
  and each feature adds to the
  [size of the browser bundle](measurements.md#browser-bundle-size).
