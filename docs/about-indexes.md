---
hide:
  - toc
  - path
---

# Indexes: several sorted copies, or one table per attribute

An **index** is data ordered so that a lookup goes straight from what
is known to what is wanted, without reading everything else.

In an EAV database, what is known is part of a fact. The pattern
`[102 :salary ?pay]` supplies an entity and an attribute and asks for
the value. `[?e :salary 95000]` supplies the attribute and the value
and asks for the entity. Both match the same fact,
`[102 :salary 95000]`, from opposite ends. The indexes a database
keeps decide which of those lookups are quick.

Most EAV databases keep several **covering indexes**, each holding
all the facts in a different sorted order. EvaCol keeps **one EV
table per attribute** and makes it cheap to scan, with two smaller
structures for the lookups a scan serves badly.

## An index is judged by its key, its entry and its upkeep { #what-an-index-gives-you }

An index has a **key**, the part a lookup supplies, and an **entry**,
the part it returns. Three properties decide how useful it is.

* **Where a lookup can start.** An index keyed by salary helps when a
  salary is known. It does nothing for a question that starts from an
  employee's ID.
* **Whether the entry is the answer.** An entry can simply point to
  the place where the answer is stored, which costs a second read. A
  [covering index](https://www.sqlite.org/queryplanner.html#covering_indexes)
  contains the answer itself.
* **What it costs to keep.** An index is extra data. It takes memory,
  and an edit has to update every index that contains the changed
  fact.

For example, a salary index could hold “$95,000 → row 17”. Learning
the employee's ID then takes a second read, of row 17. An index that
holds “$95,000 → employee 102” gives the ID directly. It covers the
question “who earns $95,000?” It does not cover the employee's name,
which is another fact.

## A covering index is a sorted copy of every fact { #covering-indexes }

The conventional design sorts the complete set of facts and keeps the
sorted copy as an index. Every entry is a whole fact, so the index
covers whatever it finds. What remains to choose is the order, and an
index is named after it. **EAV** sorts by entity, then by attribute,
then by value.

### A sorted index is quick only from its leading parts { #why-keep-facts-in-several-orders }

A sorted index answers a lookup quickly only when the lookup supplies
the leading parts of its order. In EAV, all the facts about one entity
sit together. A lookup that supplies the entity goes straight to them.
One that supplies the entity and the attribute arrives at a single
value. One that supplies only a value gets no help from EAV, because
value is the last thing it sorts by. The matching facts could be
anywhere.

A fact has three parts, so there are six possible orders, and no
single one puts every useful combination first. A database that wants
several kinds of lookup to be quick keeps the same facts in several
orders. Three of them cover the common cases.

| Index | Sorted by | Quick when the lookup supplies | For example |
| --- | --- | --- | --- |
| EAV | Entity, attribute, value | The entity, with or without the attribute | Everything about Bob |
| AEV | Attribute, entity, value | The attribute, with or without the entity | Every salary |
| AVE | Attribute, value, entity | The attribute and a value, or a range of values | Who earns $95,000? |

For example, the six facts below are the names and salaries of three
employees. Each choice shows them in one index order. **Bold** marks
the parts that the lookup supplies.

<div id="index-orders" markdown="1">

<fieldset>
  <legend>Sort the six facts as</legend>
  <label><input type="radio" name="order" value="eav" checked> EAV, for everything about Bob</label>
  <label><input type="radio" name="order" value="aev"> AEV, for all salaries</label>
  <label><input type="radio" name="order" value="ave"> AVE, for who earns $95,000</label>
</fieldset>

<div class="ec-eav" markdown="1">

**EAV** keeps each entity's facts together. Bob's facts are the run that begins at ID `102` and ends where the ID changes.

| Entity | Attribute | Value |
| --- | --- | --- |
| 101 | :name | "Maya" |
| 101 | :salary | 120000 |
| **102** | :name | "Bob" |
| **102** | :salary | 95000 |
| 103 | :name | "Nora" |
| 103 | :salary | 105000 |

</div>

<div class="ec-aev" markdown="1">

**AEV** keeps each attribute's facts together, in entity order. The salaries are the run that begins at `:salary` and ends where the attribute changes.

| Attribute | Entity | Value |
| --- | --- | --- |
| :name | 101 | "Maya" |
| :name | 102 | "Bob" |
| :name | 103 | "Nora" |
| **:salary** | 101 | 120000 |
| **:salary** | 102 | 95000 |
| **:salary** | 103 | 105000 |

</div>

<div class="ec-ave" markdown="1">

**AVE** orders each attribute's facts by value. A search for `:salary` and `95000` together arrives at ID `102`.

| Attribute | Value | Entity |
| --- | --- | --- |
| :name | "Bob" | 102 |
| :name | "Maya" | 101 |
| :name | "Nora" | 103 |
| **:salary** | **95000** | 102 |
| :salary | 105000 | 103 |
| :salary | 120000 | 101 |

</div>

</div>

AEV and AVE hold exactly the same facts and both begin with the
attribute, yet they serve different lookups. In AEV, finding
`:salary` is easy, but `95000` could be anywhere among the salaries.
In AVE the amounts themselves are in order.

### A query turns each pattern into one index lookup { #how-a-query-uses-them }

A query engine turns each pattern in `:where` into one index lookup.
It chooses the index whose leading parts are the ones the pattern
supplies. A variable bound by an earlier pattern counts as supplied
in a later one, so the value found by one lookup becomes the key for
the next. That hand-over is how a join is carried out.

For example, the query below asks for the name of everyone earning
$95,000.

```edn
[:find ?name
 :where [?e :salary 95000]
        [?e :name ?name]]
```

1. The first pattern supplies an attribute and a value. An AVE lookup
   returns `102`, binding `?e` to Bob's ID.
2. The second pattern is now `[102 :name ?name]`. An EAV lookup with
   `102` and `:name` returns `"Bob"`.

The answer is `#{["Bob"]}`.

### Each extra order costs memory and work on every edit { #what-the-extra-orders-cost }

Each additional order takes space, and each has to be kept current.
When Bob gets a raise, every index containing his salary has to
reflect the new amount. So a database chooses which orders to keep,
and for which attributes.

[DataScript](https://cljdoc.org/d/datascript/datascript/1.8.1/api/datascript.core#datoms)
keeps EAVT and AEVT for every fact. Its AVET covers references, unique
attributes and those explicitly indexed by value.
[Datomic](https://docs.datomic.com/indexes/index-model.html) also keeps
VAET for references. Datalog itself doesn't prescribe a set of indexes.

<details id="what-does-the-t-in-eavt-mean" markdown="1">
<summary>What does the T in EAVT mean?</summary>

`T` identifies the transaction that asserted a fact. If Bob's name and
salary arrived together, they share a transaction ID. A later raise
gives his new salary a new transaction ID. His name keeps its original
one. That shows which current facts came from the same update.
DataScript [doesn't retain a full history by default](https://github.com/tonsky/datascript#history).

EvaCol stores the current facts in each database value. The EV tables
carry no transaction IDs. The [report](transaction-report.md#transaction-report)
from `d/with` lists what a transaction changed, and keeping the
earlier database value is how an edit is undone.

</details>

## EvaCol keeps one complete copy and scans a column { #evacol-indexes }

EvaCol makes a different trade. It keeps one complete copy of the
facts, in a layout that is compact and quick to read in bulk. A lookup
that follows the layout's order is a direct read. A lookup that goes
against it becomes a scan of one column. Two smaller structures
handle the cases where a scan is the wrong tool. One of them, the
reverse index, holds an attribute's facts a second time.

A pattern in an EvaCol query always names its attribute, so every
lookup begins by choosing a table. The table below sets the two
designs side by side.

| The lookup supplies | With covering indexes | In EvaCol |
| --- | --- | --- |
| Entity and attribute | Search EAV | Find the ID in the attribute's EV table |
| Attribute | Read a run of AEV | Read the attribute's EV table |
| Attribute and an exact value | Search AVE | Scan the V column, or use a reverse index |
| Attribute and a range of values | Read a run of AVE | Scan the V column |
| Entity alone | Read a run of EAV | Read the entity directory, then each EV table it names |

A query can also build an index of its own while it runs, when a join
has to find facts by value and the attribute has no reverse index.
That index is an [arrangement](execution-paths.md#arrangements): it
maps each value to the facts that hold it.

### An EV table gives the access of AEV { #ev-per-a }

Each attribute (A) selects an [EV table](storage.md#ev-table): two
columns of equal length, entity IDs (E) and values (V), ordered by ID.
The same position in both columns describes one fact. Choosing the
table by attribute and reading it in ID order is what AEV offers.
There is no second copy sorted by value.

To go from a value to an entity, EvaCol scans the V column and reads
the ID at each matching position. A scan looks at every value of the
attribute, so its cost grows with the table, where the cost of a
sorted search hardly grows at all. EvaCol accepts that because
[a scan of a typed column is cheap](execution-scans.md#vectorised-scans).

For example, the `:salary` table of the six facts holds the IDs
`101 102 103` beside the salaries `120000 95000 105000`. Bob's salary
is found by searching the IDs for `102`. “Who earns $95,000?” is
answered by scanning the salaries and reading the ID at the matching
position.

### The entity directory does the job of EAV for a pull { #entity-directory }

The EV tables are reached by attribute. Given only an entity ID, they
can't say which tables hold something for it without asking each one.
The [entity directory](ea.md#entity-directory) maps every ID to the
set of attributes that entity has, and holds no values. A
[`d/pull`](pull.md#pull) of every attribute reads that entry, then
fetches each value from its EV table.

For example, the entry for `102` in the six facts is
`#{:name :salary}`. A pull of everything about Bob reads those two
tables and no others.

### A reverse index gives the exact-match half of AVE { #reverse-index }

A [reverse index](indexes.md#reverse-index) belongs to one attribute.
It maps each distinct value to the set of entity IDs that have it, so
an exact match needs no scan. It is a map, not a sorted list, so a
range such as `>= 100000` still scans the column. References and
unique attributes have one automatically, and any other attribute has
one when its schema entry says `:index? true`.

For example, a reverse index on `:salary` maps `95000` to `#{102}`.
“Who earns $95,000?” becomes one lookup.

## An edit updates every structure that holds the fact { #what-an-edit-costs }

An edit has to update every structure that contains the changed fact.
With covering indexes, that is every order the fact appears in. In
EvaCol it is one [block](blocks.md#blocks) of one EV table, a piece
of 512 rows by default, plus the reverse index if the attribute has
one. The entity directory changes only when an entity gains or loses
an attribute.

For example, suppose Bob gets a raise to $105,000, the same as Nora.
A database with all three covering orders removes
`[102 :salary 95000]` from EAV, AEV and AVE and inserts
`[102 :salary 105000]` at its sorted position in each. EvaCol does
the following.

| Structure | Work for this edit |
| --- | --- |
| EV table for `:salary` | Replace the amount beside ID `102` in the salary block. The names stay untouched. |
| Entity directory | None. Bob still has the same attributes. |
| Reverse index on `:salary`, if enabled | Remove the entry for `95000` and add Bob to Nora's set, giving `105000 → #{102 103}`. |
