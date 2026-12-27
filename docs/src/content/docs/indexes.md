---
title: 'Reverse indexes: from an exact value to its entities'
description: What a reverse index stores, which attributes have one, what it costs, and when declaring one is worth it.
---

A **reverse index** maps each distinct value of one attribute to the
set of entity IDs that have it. It answers “which entities have this
value?” with one lookup in a map. Without it, the same question is
answered by a scan of the attribute's values.

A reverse index belongs to one attribute, and for most attributes it
is optional. It never changes the result of a query, only the work
that produces the result. In return it takes memory and adds work to
every transaction that edits the attribute.

## The same facts, keyed by value { #reverse-index }

An attribute's [EV table](/re-frame2-dataflow/storage/#ev-table) is ordered by entity
ID. Given an ID, Dataflow finds it in the E column and reads the value
beside it. Given a value, the table offers nowhere to start, and every
value has to be tested. A reverse index holds the attribute's facts
grouped the other way. Each distinct value is a key, and beside it is
the set of IDs of the entities that have that value.

For example, three employees have the departments below. The table has
a row for each fact. The index has an entry for each distinct value.

| EV table for `:dept` | Reverse index on `:dept` |
| --- | --- |
| `101 → :engineering` | `:engineering → #{101 102}` |
| `102 → :engineering` | `:sales → #{103}` |
| `103 → :sales` | |

Both columns state the same three facts, and each serves one direction
of lookup.

| What is known | Pattern | Read from | Answer |
| --- | --- | --- | --- |
| The employee, `102` | `[102 :dept ?dept]` | EV table | `:engineering` |
| The department, `:engineering` | `[?e :dept :engineering]` | Reverse index | `101` and `102` |

The index is an addition to the EV table and never a replacement for
it. The table still holds every fact and still answers every lookup by
entity ID. For a [many-valued attribute](/re-frame2-dataflow/eav/#many-values), an
entity appears in the set of each value it has.

## Declaring a reverse index { #declaring }

An attribute has a reverse index when its [schema](/re-frame2-dataflow/values/#schema)
entry says `:index? true`. A reference or a unique attribute has one
whether or not the schema asks for it.

The schema is given to `d/empty-db`, so the choice is made when the
database is created. The index is filled as facts are loaded and kept
current by every later transaction.

The two databases below hold the same three employees. `plain` has no
reverse index. `indexed` has one on `:dept` and one on `:salary`.

```clojure
(require '[re-frame2.dataflow :as d])

(def employees
  [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
   {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
   {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])

(def plain
  (d/db-with (d/empty-db {:name   {:type :string}
                          :dept   {:type :keyword}
                          :salary {:type :int}})
             employees))

(def indexed
  (d/db-with (d/empty-db {:name   {:type :string}
                          :dept   {:type :keyword :index? true}
                          :salary {:type :int     :index? true}})
             employees))

(:indexed? (d/table-info plain :dept))   ;; => false
(:indexed? (d/table-info indexed :dept)) ;; => true
```

[`d/table-info`](/re-frame2-dataflow/blocks/#measuring) describes one attribute's table.
Its `:indexed?` entry says whether that attribute has a reverse index.

### References and unique attributes are always indexed { #references-and-unique-attributes-are-always-indexed }

Every attribute of type `:ref` and every attribute declared
`:unique? true` has a reverse index. Dataflow needs these lookups for
its own work. Each fact added to a
[unique attribute](/re-frame2-dataflow/values/#uniqueness) is checked by asking which
entities have its value.
[`[:db/retractEntity e]`](/re-frame2-dataflow/values/#retraction) finds the references
to `e` by asking which entities have `e` as a value. For these
attributes `:index?` has no effect, and `:index? false` doesn't remove
the index.

The schema below never mentions `:index?`. Its reference and its
unique attribute are indexed, and its plain string is not.

```clojure
(def links
  (d/empty-db {:manager {:type :ref}
               :email   {:type :string :unique? true}
               :name    {:type :string}}))

(mapv #(:indexed? (d/table-info links %)) [:manager :email :name])
;; => [true true false]
```

## The query is the same with or without the index { #same-query }

A query never mentions an index. `d/q` uses the reverse index when a
pattern supplies an exact value for an indexed attribute and leaves
the entity open. Otherwise it reads the EV table. The value can be a
constant in the pattern, a [query input](/re-frame2-dataflow/queries/#inputs), or a
variable bound by an earlier pattern.
[How a query runs](/re-frame2-dataflow/execution/#access-paths) describes how each
pattern gets its access path.

The query below asks who works in Engineering. It runs unchanged
against both databases.

```clojure
(def engineers '[:find ?e :where [?e :dept :engineering]])

(d/q engineers plain)   ;; => #{[101] [102]}
(d/q engineers indexed) ;; => #{[101] [102]}
```

Against `plain`, the query scans the three department values and keeps
the IDs beside the matches. Against `indexed`, it reads the set stored
under `:engineering`. The results are equal.

In the next query the value comes from a variable. The first pattern
reads Bob's department and binds `?d`. The second then has a value and
no entity.

```clojure
(def colleagues '[:find ?e :where [102 :dept ?d] [?e :dept ?d]])

(d/q colleagues plain)   ;; => #{[101] [102]}
(d/q colleagues indexed) ;; => #{[101] [102]}
```

With the index, the second pattern is one lookup under the value of
`?d`. Without it, the query finds the matching rows by a scan, or by
building an [arrangement](/re-frame2-dataflow/execution/#arrangements) for that step.

## A reverse index answers exact matches, not ranges { #exact-values-only }

A reverse index is a map. It finds an entry by equality and keeps its
keys in no order, so it serves a pattern that names one exact value
and nothing else. A range predicate such as `[(>= ?pay 100000)]` scans
the V column whether or not `:salary` is indexed. So does a
[text predicate](/re-frame2-dataflow/queries/#text-predicates) such as `starts-with?` on
an indexed string. The
[AVE order](/re-frame2-dataflow/about-indexes/#why-keep-facts-in-several-orders) of a
conventional EAV database keeps an attribute's values sorted, so it
serves a range as well.

For example, the first query below names one salary. The second asks
for a range of them.

```clojure
(def exactly  '[:find ?e :where [?e :salary 95000]])
(def at-least '[:find ?e :where [?e :salary ?pay] [(>= ?pay 100000)]])

(d/q exactly indexed)  ;; => #{[102]}
(d/q at-least indexed) ;; => #{[101] [103]}
(d/q at-least plain)   ;; => #{[101] [103]}
```

`exactly` is one lookup under `95000`. `at-least` does the same work
against either database, a
[vectorised scan](/re-frame2-dataflow/execution/#vectorised-scans) of the three
salaries. The index on `:salary` plays no part in it. The
[index benchmarks](/re-frame2-dataflow/reverse-indexes/#exact-salaries-and-salary-ranges)
time both kinds of query with the index on and off.

## A lookup returns a set of entity IDs { #what-a-lookup-returns }

A lookup returns the set of entity IDs stored under the value. When no
entity has the value, there is no entry and the pattern matches
nothing. Three consequences follow from the answer being a set of IDs
and no more.

**A count is the size of the set.** A set knows its size. A query that
counts the entities with one value reads that number and visits no ID.
For example, the query below counts the engineers.

```clojure
(def headcount '[:find (count ?e) :where [?e :dept :engineering]])

(d/q headcount indexed) ;; => #{[2]}
(d/q headcount plain)   ;; => #{[2]}
```

Against `indexed`, the 2 is the size of `#{101 102}`. Against `plain`,
the query [counts the matching codes](/re-frame2-dataflow/execution/#fused-counts) in
the column. A count for every
department is read the same way, one set size for each value.

```clojure
(d/q '[:find ?dept (count ?e) :where [?e :dept ?dept]] indexed)
;; => #{[:engineering 2] [:sales 1]}
```

[Count shortcuts](/re-frame2-dataflow/execution/#count-shortcuts) lists the counts that
a query answers from set sizes.

**Other attributes still need their tables.** The index holds IDs. A
query that wants anything else about those entities takes each ID to
another attribute's EV table. For example, the query below returns
each engineer's name beside the ID.

```clojure
(d/q '[:find ?e ?name
       :where [?e :dept :engineering]
              [?e :name ?name]]
     indexed)
;; => #{[101 "Maya"] [102 "Bob"]}
```

The index supplies `101` and `102`. The two names come from two
[lookups by entity ID](/re-frame2-dataflow/storage/#lookup-by-entity-id) in the `:name`
table.

**The result still has to be built.** Every ID in the set becomes a
row of the result. When tens of thousands of entities share a value,
building those rows can cost more than finding the IDs did, and the
index saves only the finding. The set also has no order. A query that
[intersects](/re-frame2-dataflow/execution/#id-intersection) it with the IDs from
another clause first copies the IDs into a sorted array.

## What a transaction does to the index { #maintenance }

A transaction keeps the index in step with the EV table. For each fact
it removes from an indexed attribute, it takes the entity's ID out of
the entry for that fact's value. For each fact it adds, it puts the ID
into the entry for the new value. An entry that loses its last ID is
removed together with its key, and a value seen for the first time
gets a new entry. The table and its index change in the same
transaction.

Only the sets for the values that the transaction removes or adds are
replaced. Every other set is shared with the earlier database. The
earlier database keeps its own index, as it keeps
[everything else](/re-frame2-dataflow/values/#database-values), and goes on answering
from it.

The example below moves Bob to Sales. One fact,
`[102 :dept :engineering]`, is replaced by another,
`[102 :dept :sales]`.

```clojure
(def moved (d/db-with indexed [{:db/id 102 :dept :sales}]))

(d/q engineers moved) ;; => #{[101]}
(d/q '[:find ?e :where [?e :dept :sales]] moved) ;; => #{[102] [103]}
(d/q headcount moved) ;; => #{[1]}

(d/q engineers indexed) ;; => #{[101] [102]}
(d/q headcount indexed) ;; => #{[2]}
```

Two sets differ between the two databases.

| Value | Set in `indexed` | Set in `moved` |
| --- | --- | --- |
| `:engineering` | `#{101 102}` | `#{101}` |
| `:sales` | `#{103}` | `#{102 103}` |

`moved` answers from the new sets. `indexed` still lists Bob as an
engineer.

This upkeep is the price of the index. Loading puts every fact of the
attribute into a set. Each later edit to the attribute updates a set
for the old value, the new value or both, on top of the change to the
EV table. Edits to other attributes cost nothing extra. The sets also
take memory beside the table, which they don't replace.

A value that only one entity has costs the least. Its entry holds that
entity's ID alone, and no set is built until a second entity takes the
value. When all but one of the entities give the value up, the entry
goes back to a single ID. The index of a unique attribute therefore
holds no sets at all.

A [snapshot](/re-frame2-dataflow/values/#save-and-restore) doesn't contain the index.
`d/restore` builds it again, from the schema in the snapshot, as it
loads the facts.

## When a reverse index is worth adding { #when-to-add }

A reverse index is worth adding when an attribute is looked up by
exact value often enough that the scans it saves outweigh what it
costs: a longer load, slower edits to that attribute and more memory.
It saves the most when the answer is a count or a few IDs. It saves
the least when the answer is a large share of the table.

| What you need | Where to start |
| --- | --- |
| An occasional exact match | Scan the column. Measure how often you repeat the lookup. |
| Frequent equality lookups or counts | Estimate the payback for that attribute. |
| Thousands of IDs for one value | Time the full result. Fetching IDs is only part of the job. |
| Values above a threshold | Keep the scan. This index supports equality. |

The scan is the place to start. A V column is compact and quick to
scan, so an occasional exact match rarely justifies an index.
References and unique attributes need no decision, because they are
always indexed.

The [index benchmarks](/re-frame2-dataflow/reverse-indexes/#counting-a-team-or-listing-its-members)
show both ends of the range. With one million employees in 16 teams,
counting one team's members took 1.375 ms without an index and
0.004 ms with one. Returning the same 62,500 IDs took 29 ms without
the index and 23.5 ms with it, a difference no larger than the spread
between runs. The count reads the size of a set. The list has to build
62,500 rows either way, and building them is most of its time.

Whether the saving repays the cost depends on how many lookups happen
between one load and the next. In the same benchmark the index on the
team attribute added 544 ms to the load, which about 400 counts
repay. The
[break-even estimate](/re-frame2-dataflow/reverse-indexes/#does-the-index-pay-for-itself)
gives the arithmetic, and the
[cost tables](/re-frame2-dataflow/reverse-indexes/#load-time-memory-and-writes) give the
load time, memory and edit time for three kinds of attribute.

A query whose result is read again after every transaction is a
different case. A [materialised view](/re-frame2-dataflow/views/#when-a-view-pays-off)
keeps that result current, so the fresh query that an index would
speed up runs far less often.
