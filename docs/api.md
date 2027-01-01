# API reference: every public function

The library has three public namespaces.

| Namespace | Alias on this site | Holds |
| --- | --- | --- |
| `evacol.core` | `d` | The database: facts, queries, views, saving. |
| `evacol.live` | `live` | The optional connection to re-frame2 subscriptions. |
| `evacol.simd` | `simd` | The switch for the WebAssembly scan module. |

Every other namespace under `evacol` is internal and can
change without notice.

An entry gives a function's arguments, its return value and the
conditions under which it throws, and links to the page that explains
the idea. A function that “returns a database” returns a new immutable
value and leaves its argument as it was.

For complete error-message tables, grammar limits, execution budgets
and `d/explain` keys, see the seven topic references:

| Topic | Reference page |
| --- | --- |
| Schema, edits, snapshots and messages | [Schema and edit reference](transaction-reference.md) |
| Pull syntax, recursion and messages | [Pull reference](pull-reference.md) |
| Query grammar, order, limits and messages | [Query reference](queries.md) |
| Views, forms, windows and messages | [View reference](view-reference.md) |
| Plans, access paths, strategies and limits | [Execution reference](execution-reference.md) |
| `d/explain` keys and `:work` counts | [Explain and work counts](explain.md) |
| re-frame2 live queries, costs and messages | [Live query reference](live-cost.md) |

## The functions at a glance { #summary }

| Function | What it does |
| --- | --- |
| [`d/empty-db`](#empty-db) | Creates a database from a schema. |
| [`d/db-with`](#db-with) | Applies a transaction and returns the new database. |
| [`d/with`](#with) | Applies a transaction and returns a report of what changed. |
| [`d/pull`](#pull) | Returns one entity as a map. |
| [`d/pull-many`](#pull-many) | Returns one map per entity ID, in the order given. |
| [`d/entid`](#entid) | Returns the entity ID that an ID or a lookup ref names. |
| [`d/datoms`](#datoms) | Returns the `[entity value]` pairs of one attribute. |
| [`d/q`](#q) | Runs a Datalog query from scratch. |
| [`d/materialise`](#materialise) | Registers a named query whose result is kept current. |
| [`d/view`](#view) | Reads the current result of a view. |
| [`d/derive`](#derive) | Keeps a two-column query as a read-only attribute. |
| [`d/closure`](#closure) | Keeps every pair reachable through a reference attribute. |
| [`d/drop-view`](#drop-view) | Removes a view. |
| [`d/explain`](#explain) | Reports how a view reads its inputs and what it retains. |
| [`d/snapshot`](#snapshot) | Converts a database to plain data. |
| [`d/restore`](#restore) | Rebuilds a database from a snapshot. |
| [`d/table-info`](#table-info) | Reports the size of one attribute's table. |
| [`d/retained-info`](#retained-info) | Reports the memory several databases hold between them. |
| [`d/string-block`](#string-block) | Shows how one block of a string attribute is stored. |
| [`live/adapter`](#live-adapter) | Wraps a re-frame2 adapter so that subscriptions can own views. |
| [`live/query`](#live-query) | Makes a subscription handler from a query. |
| [`live/status`](#live-status) | Reports the counts of one live query. |
| [`simd/enable!`](#simd-enable) | Loads the WebAssembly module. |
| [`simd/disable!`](#simd-disable) | Returns to the JavaScript loop. |
| [`simd/enabled?`](#simd-enabled) | Says whether the module is loaded. |
| [`simd/count-i32`](#simd-count-i32) | Counts the values of an `Int32Array` that pass a comparison. |
| [`simd/select-i32`](#simd-select-i32) | Returns the positions of the values that pass a comparison. |

## Creating and changing a database { #database }

### `(d/empty-db schema)` { #empty-db }

Returns a database with no facts. `schema` is a map from attribute
keyword to a map of options.

| Option | Value | Default |
| --- | --- | --- |
| `:type` | One of `:int`, `:long`, `:double`, `:boolean`, `:string`, `:keyword`, `:ref`, `:any`. Required. | |
| `:many?` | `true` if an entity may hold several values. | `false` |
| `:unique?` | `true` if no two entities may hold the same value. | `false` |
| `:upsert?` | `true`, on a `:unique?` attribute, if a map or a temporary ID that carries a value names the entity that holds it. | `false` |
| `:index?` | `true` to keep a reverse index. Always on for `:ref` and for `:unique?`. | `false` |
| `:block-size` | The target number of rows in each block, a positive integer. | `512` |

Throws when `schema` is not a map, when an attribute is not a keyword
or is `:db/id`, when `:type` is missing or unknown, when an option has
another name, when a flag is not a boolean, when `:upsert?` is set
without `:unique?`, or when `:block-size` is not a positive integer.

Explained in [Database values](values.md#schema).

### `(d/db-with db tx)` { #db-with }

Applies the transaction `tx` to `db` and returns the new database. It
is `(:db-after (d/with db tx))` with one difference in cost: when `db`
holds no facts and `tx` contains only additions, the facts are packed
straight into blocks.

`tx` is a sequential collection of edits. Each edit is one of:

| Edit | Effect |
| --- | --- |
| `{:db/id e, attribute value, …}` | Adds each value to entity `e`. A many-valued attribute takes a vector, set or list of values. Without `:db/id`, the entity is new and the database [allocates its ID](new-entities.md#new-entities). |
| `[:db/add e a v]` | Adds one value. On a single-valued attribute it replaces the current value. |
| A negative integer as `e` in either form above | A [temporary ID](new-entities.md#temporary-ids). Each use of it in the transaction names the same new entity. It may also be the value of a `:ref` attribute. |
| A vector `[attribute value]` as `e` in any form | A [lookup ref](lookup-refs.md#lookup-refs): the entity that holds that value of a `:unique?` attribute. It may also be the value of a `:ref` attribute. When no entity holds the value, it throws in an addition or as the value of a `:ref` attribute (in an addition or a retraction), and changes nothing only in the `e` position of a retraction. |
| A value of an `:upsert?` attribute, in a map with no `:db/id` or under a temporary ID | The map or the temporary ID [names the entity that holds the value](lookup-refs.md#upsert), if there is one, in place of a new entity. |
| `[:db/retract e a v]` | Removes that value if the entity holds it. |
| `[:db/retract e a]` | Removes every value of attribute `a` from entity `e`. |
| `[:db/retractEntity e]` | Removes every fact about `e` and every reference to `e` held by another entity. |

An entity ID is an integer from 1 to 4,294,967,295. Edits apply in
order and the transaction is atomic: if any edit is invalid, or a
unique value would be held twice, or
[a view rejects the result](view-transactions.md#views-can-reject-a-transaction),
the call throws and no database is produced.

Explained in [Transactions](transactions.md#transactions).

### `(d/with db tx)` { #with }

Applies the transaction and returns a report.

| Key | Value |
| --- | --- |
| `:db-before` | The database passed in. |
| `:db-after` | The new database. |
| `:changes` | A map from attribute to its net changes. Each change maps an `[entity value]` pair to `1` (now present) or `-1` (no longer present). Derived attributes that changed are included. |
| `:view-changes` | A map from view name to the rows that entered (`1`) or left (`-1`) its result. A view whose result did not change is absent. |
| `:work` | A map from view name to counts, for each view that reads a changed attribute or view. A view defined by a query reports `:stage-deltas` and `:output-count`, and with a [pulled column](maintain-pull.md#pulled-columns) also `:entities-pulled`. A closure reports `:roots-visited` and `:roots-recomputed`. |
| `:tempids` | A map from each [temporary ID](new-entities.md#temporary-ids) in `tx` to the real ID allocated for it, or to the ID of the entity that an [upsert value](lookup-refs.md#upsert) showed it to be. A map without `:db/id` has no entry. |

Explained in [Order, atomicity and the report](transaction-report.md#transaction-report). The
counts are explained in
[Explain and work counts](explain.md#work-keys).

## Reading facts { #reading }

### `(d/pull db attrs id)` { #pull }

Returns the entity `id` as a map from attribute to value, with the ID
under `:db/id`. `id` is an entity ID or a
[lookup ref](pull.md#lookup-refs). `attrs` is a pattern: a vector of attribute keywords,
in which the symbol `*` stands for every attribute the entity has. An
attribute the entity lacks is left out. A many-valued attribute comes
back as a set. An entity with no facts gives `nil`, and so does a lookup ref that
names no entity.

A map in the pattern, such as `{:manager [:name]}`, follows a
reference. Its key is a reference attribute and its value is the
pattern for the entity that the reference names. That entity's map
takes the place of its ID, and a many-valued reference becomes a set
of maps.

An underscore before the name of a reference attribute reads it
backwards. `:_manager` returns the set of IDs of the entities whose
`:manager` is `id`, and `{:_manager [:name]}` returns the set of
their maps.

In a map, the symbol `...` or a positive integer in place of the
inner pattern repeats the pattern that holds the map: without a limit,
or for that many levels. A reference past the depth, or back to an
entity already on the path, comes back as a map of its ID alone.

Throws when `attrs` is not a vector, when it names an attribute that is
not in the schema, when a map's key or an attribute read backwards is
not a reference, when a map's value is not a pattern, `...` or a
positive integer, or when `id` is neither a valid entity ID nor a
lookup ref on a unique attribute.

Explained in [Pull](pull.md#pull),
[A map in the pattern follows a reference](pull-references.md#nested),
[An underscore reads a reference backwards](pull-references.md#reverse) and
[Three dots repeat the pattern along a reference](pull-recursion.md#recursion). [The pull reference](pull-reference.md#messages) gives each message.

### `(d/pull-many db attrs ids)` { #pull-many }

Returns a vector with one `d/pull` result for each ID or lookup ref in
`ids`, in the order given. A repeated ID gives a repeated map, and an
entity with no facts gives `nil` at its position. Throws as `d/pull` does, and checks
`attrs` even when `ids` is empty.

Explained in [Pull many entities](pull-many.md#pull-many) and [A pattern is checked before any entity is read](pull-reference.md#pattern-check).

### `(d/entid db id)` { #entid }

Returns the entity ID that `id` names. An entity ID is returned as it
is, whether or not the entity has any facts. A lookup ref, a vector of
a `:unique?` attribute and a value, gives the ID of the entity that
holds the value, or `nil` when no entity does.

Throws when `id` is neither an entity ID nor a vector of two elements,
when the attribute is unknown or not unique, or when the value does not
fit the attribute's type.

Explained in [Lookup refs and upsert](lookup-refs.md#lookup-refs).

### `(d/datoms db attr)` { #datoms }

Returns the `[entity value]` pairs of one attribute in ascending order
of entity ID. A many-valued attribute gives one pair per value. The
result can be reduced or turned into a sequence. Wrap it in `vec` or
`set` to hold on to it. Throws for an attribute that is not in the
schema.

Explained in [EV per A](storage.md#datoms).

### `(d/q query db & inputs)` { #q }

Evaluates `query` against `db` and returns a set of rows. Each row is a
vector with one element for each entry of `:find`: the value of a
variable, the result of an aggregate, or the map of an entity for a
[pull expression](query-pull.md#pull-in-find) such as
`(pull ?e [:name])`. `inputs` supplies
one argument for each [binding](queries.md#bindings) that follows `$` in
`:in`, in order: a value for a variable, a collection for
`[?x ...]`, a tuple for `[?x ?y]`, a collection of tuples for
`[[?x ?y]]` and a vector of [rules](query-rules.md#rules) for `%`.

`:find` can ask for [another form](query-forms.md#find-forms).
`[?x ...]` returns a vector that holds the one value of each row,
`[?x ?y]` returns one row and `?x .` returns one value. The last two
return `nil` when nothing matches. With
[`:keys`, `:strs` or `:syms`](query-forms.md#return-maps) each row is a
map.

A query with
[`:order-by`, `:limit` or `:offset`](query-order.md#order-and-limit)
returns a vector of rows in order in place of the set. In
[another form](query-order.md#ordered-forms) it returns maps or values in
that order, or the first row.

No result is kept between calls. Only the compiled steps of a query
are remembered, as
[How a query runs](execution.md#plan-reuse) describes. Throws on an
invalid or unsupported query or input, or on a runtime value error
(see [every query message](queries.md#messages)).

Explained in [Patterns and results](query-patterns.md#running-a-query)
and the lessons after it. The language is defined in the
[query reference](queries.md#query-shape). The evaluation is described
in [How a query runs](execution.md).

## Views { #views }

### `(d/materialise db name query & inputs)` { #materialise }

Returns a database in which the result of `query` is kept current
under `name`. Every later transaction on that database, and on
the databases that descend from it, updates the result.

`name` must be a keyword other than `:db/id` that is not already the
name of an attribute or a view, and the call throws otherwise. `inputs`
is as for `d/q`, [rules](query-rules.md#rules) included. The query may
read a view registered earlier with a clause of the form
`[(:view :other) ?x …]`.

A [pull expression](view-pull.md#pulled-columns) in `:find` makes a view
whose rows hold maps. The maps are kept current with every fact that
their pulls read, and such a view cannot be read by a view clause. A
view with `:order-by`, `:limit` or `:offset` likewise cannot be read
by a view clause. See the
[view reference](view-reference.md#messages) for every message.

Explained in [Materialised views](views.md#materialise).

### `(d/view db name)` { #view }

Returns the current result of the view `name`: a set of rows, the
[form that its query asks for](view-forms.md#forms), or a vector in order
for a view [with an order](view-windows.md#windows). When a transaction
leaves the result unchanged, the new database returns the identical
object. Throws for a name that is not a view.

Explained in [Materialised views](views.md#reading-a-view).

### `(d/derive db name spec query & inputs)` { #derive }

Does what `d/materialise` does and also stores the result as a
read-only attribute called `name`. The query must return two columns,
an entity ID and a value. `spec` is a schema entry for the new
attribute, as given to `d/empty-db`, without `:upsert?`. Throws when
`spec` is not a map, when it sets `:upsert?`, when the query does
not have exactly two `:find` terms, when one of them is a pull
expression, when the query asks for a
[form other than rows](query-forms.md#find-forms), or when it has
`:order-by`, `:limit` or `:offset`.

The attribute can be pulled, queried and read with `d/view`. A
transaction cannot edit it. A transaction that would give the attribute
a value of the wrong type, or two values where `spec` allows one,
throws.

Explained in [Derived attributes](derive.md#derive).

### `(d/closure db name attr)` { #closure }

Returns a database that keeps, under `name`, every pair `[from to]` in
which `to` can be reached from `from` by following `attr` one or more
times. `attr` must have the type `:ref`, and the call throws otherwise.
The result is a view and also a read-only, many-valued reference
attribute.

Explained in [Transitive closure](recursion.md#closure).

### `(d/drop-view db name)` { #drop-view }

Returns a database without the view `name`. For a derived attribute or
a closure it also removes the attribute. Throws when `name` is not a
view. Throws when another view reads it, and names the dependents in
the error data. Remove those first.

Explained in [Composing and dropping](view-composition.md#drop-view).

### `(d/explain db name)` { #explain }

Returns a description of the view `name`. Throws when `name` is not a
view.

| Key | Value |
| --- | --- |
| `:dependencies` | The set of attributes and views it reads. |
| `:rows` | The number of rows in its result. |
| `:form` | Present when the query asks for a [form other than rows](view-forms.md#forms): `:collection`, `:tuple` or `:scalar`, and `:relation` for rows as maps. |
| `:names` | Present with `:keys`, `:strs` or `:syms`. The key of each position. |
| `:steps` | For a view defined by a query, one map per step: where it reads from (`:source`), its access path (`:access`) and the number of join keys it retains (`:left-keys`), among others. |
| `:value-counts` | Present when the view is kept as [a count per value](maintain-aggregates.md#value-counts). Holds the `:attribute` and the number of `:groups`. |
| `:order` | Present for a view with an order, a limit or an offset. Holds the order terms under `:by`, the `:offset`, the `:limit` when there is one, and the number of `:rows-in-order` that the view keeps. |
| `:closure` | Present for a closure. Holds the source attribute. |
| `:pulls` | Present for a view with a pulled column. One map per pull expression: its `:variable`, its `:pattern`, the number of `:entities` it holds a map for and the number of `:entities-read`. |

Explained in [Explain and work counts](explain.md#explain-keys).

## Saving and restoring { #saving }

### `(d/snapshot db)` { #snapshot }

Returns the database as plain data that can be printed, stored and
[compared](saving.md#compare).

| Key | Value |
| --- | --- |
| `:format` | `:evacol/v1` |
| `:max-id` | The [allocation mark](new-entities.md#allocation-mark), the highest entity ID the database has used. |
| `:schema` | The schema, without derived attributes. |
| `:facts` | A map from attribute to a vector of `[entity value]` pairs in entity ID order. The values of one entity of a many-valued attribute come in the order they are stored, so [two snapshots are compared](saving.md#compare) with each vector as a set. |
| `:definitions` | A vector with one entry per view, in [the order in which a transaction brings the views up to date](view-reference.md#update-order): `[:materialise name query inputs]`, `[:derive name spec query inputs]` or `[:closure name attr]`. |

The results of views, the facts of derived attributes, the reverse
indexes and the blocks are left out, because `d/restore` rebuilds
them.

### `(d/restore snapshot)` { #restore }

Returns a database built from a snapshot. It checks the schema and
every fact again, then registers each definition in order, which
recomputes each view. New entities of the restored database get IDs
above `:max-id`, and above the highest ID among the facts. The pairs
of an attribute may come in any order. Throws when the format is not
recognised, a key is missing or the data is malformed.

Both are explained in [Load, save and restore](saving.md#snapshot).

## Inspecting storage { #inspecting-storage }

These three functions report on the layout. Each throws for an
attribute that is not in the schema.

### `(d/table-info db attr)` { #table-info }

Returns a map describing the table of one attribute: `:type`, `:rows`,
`:blocks`, `:block-size`, `:bytes` and `:indexed?`. `:bytes` counts the
typed arrays of the E and V columns. It leaves out dictionaries, the
reverse index and the list that holds the blocks.

### `(d/retained-info dbs attr)` { #retained-info }

Takes a collection of databases and returns what the tables of `attr`
in all of them hold between them, counting each shared block, typed
array and dictionary once: `:bytes`, `:buffers`, `:blocks` and
`:dictionary-entries`. It measures what keeping earlier databases
costs.

### `(d/string-block db attr e)` { #string-block }

Returns a copy of the block that holds entity `e` in a string
attribute: `:entities`, `:strings` and `:codes`. `:codes` is `nil` for
a block that stores its strings directly. Returns `nil` when `e` has no
value for `attr`. Throws when `attr` is not a `:string` attribute or
`e` is not a valid entity ID.

`d/table-info` is explained in [Blocks](blocks.md#measuring),
`d/retained-info` in [Block updates](block-updates.md#retained-info)
and `d/string-block` under
[string columns](block-values.md#string-columns).

## `evacol.live` { #live }

### `(live/adapter base)` { #live-adapter }

Takes a re-frame2 adapter map and returns one whose derived values can
own a view. `base` must supply the functions `:make-derived-value`,
`:add-on-dispose!` and `:dispose!`, and the call throws otherwise.
Wrapping the same adapter twice returns the same wrapped adapter.

### `(live/query path query-form)` { #live-query }

Returns a handler for `rf/reg-sub`. `path` is a vector that locates a
database in app-db, and `query-form` is a query vector. The call throws
when either is not a vector. The values that follow the subscription
ID in a subscription vector become the query's inputs. The query may
hold a [pull expression](live-results.md#pulled-columns), and the
subscription's rows then hold maps. The subscription's value is a set
of rows, the [form that `:find` asks for](live-results.md#forms), or a
vector for a query [with an order](live-lists.md#sorted-pages).

Under an adapter wrapped by `live/adapter`, the handler keeps the
result current from one database to the next. It runs `d/q` each time
instead in three cases: without a wrapped adapter, in a subscription
that has more than one input signal, and for the second and later
queries called inside one handler. When there is no database at
`path`, it returns what the query's form gives for no rows, which is
`#{}` for a set of rows, `[]` for rows in an order and for a
collection, and `nil` for a tuple or a scalar.

### `(live/status reaction)` { #live-status }

Returns the counts (`:builds`, `:advances`, `:skips`) and shared
arrangements (`:indexes`) of one live query. `:last-batches` is
present after an advance or a skip, and `:last-work` after an advance
only. Returns `nil` for an unmanaged reaction, before the first
evaluation against a database, when no database is at `path`, after
an error, or after disposal. No facts, arguments or result rows are
included.

All three are explained in
[Live queries in re-frame2](re-frame2.md), and
[the reference of that group](live-cost.md) has their exact rules.

## `evacol.simd` { #simd }

### `(simd/enable!)` { #simd-enable }

Tries to load the WebAssembly module and returns `true` if it is now
in use. Where WebAssembly or its SIMD instructions are unavailable, or
a content security policy forbids it, the call returns `false` and
queries keep using JavaScript.

### `(simd/disable!)` { #simd-disable }

Releases the module's memory and returns `false`. Queries use
JavaScript from then on.

### `(simd/enabled?)` { #simd-enabled }

Returns `true` while the module is loaded.

### `(simd/count-i32 values op k)` { #simd-count-i32 }

Returns the number of elements of `values` for which `(op element k)`
holds. `values` is an `Int32Array`, `op` is one of the symbols `=`,
`not=`, `<`, `<=`, `>` and `>=`, and `k` is a number.

A second form, `(simd/count-i32 values op k codes code)`, counts only
the positions at which `codes` (a `Uint8Array`, `Uint16Array` or
`Uint32Array`) holds `code` (an integer from 0 to 4,294,967,295).
`codes` must be as long as `values`.

Throws when an argument is not of these kinds.

### `(simd/select-i32 values op k)` { #simd-select-i32 }

Returns a `Uint32Array` of the positions, in ascending order, of the
elements that pass the same comparison. Throws when `values` is not an
`Int32Array`, `op` is not one of the six symbols or `k` is not a
number.

Both functions work whether or not the module is loaded. While it is
loaded, a query's scans of an `:int` column run the same loops through
two internal functions, `simd/counter` and `simd/selector`, which
resolve the comparison once for a whole column. An application has no
need to call any of them.

Explained in [WebAssembly SIMD](simd.md#enabling).
