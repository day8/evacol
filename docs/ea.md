# The entity directory: which attributes each entity has

The [EV tables](storage.md#ev-table) are reached by attribute, so an
ID on its own doesn't say which tables hold a fact about that entity.
The **entity directory** records it. It maps each entity ID to the set
of attributes that entity has, and it holds no values. A
[`d/pull`](pull.md#pull) of every attribute reads the entry for the
ID, then fetches each value from that attribute's EV table.

## The entity directory maps an ID to its attributes { #entity-directory }

The entity directory has one entry for each entity that has at least
one fact. The entry is the set of that entity's attributes. By analogy
with EV, its shape is EA: an entity beside its attributes.

The examples use three employees. The [schema](values.md#schema) also
declares `:skill`, which can hold many values, and `:manager`, whose
value is another employee's ID. In `db` nobody has either. In `staff`,
Bob reports to Maya and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :skill can hold many values, and :manager is a reference.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}
                   :manager {:type :ref}})
      ;; Three employees, each with a name, a department and a salary.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

;; The same three, with a manager for Bob and for Nora.
(def staff
  (d/db-with db [[:db/add 102 :manager 101]
                 [:db/add 103 :manager 102]]))
```

Each of the three employees in `db` has a name, a department and a
salary, so the directory of `db` has three entries.

```text
101 → #{:name :dept :salary}
102 → #{:name :dept :salary}
103 → #{:name :dept :salary}
```

Bob's name, department and salary are not here. They are in the
`:name`, `:dept` and `:salary` tables, each beside the ID `102`.

Without the directory, a pull of every attribute, written `'[*]`,
would have to ask every table in the schema whether it holds something
for the ID, and the cost would grow with the number of declared
attributes. With it, the pull goes to the tables named in the entry
and to no others.

### How pull uses the entry { #how-pull-uses-the-entry }

`d/pull` with `'[*]` turns an ID into a map as follows.

1. It looks up the ID in the directory. If there is no entry, the
   result is `nil` and no table is read.
2. For each attribute of the entry it
   [finds the ID in the EV table](storage.md#lookup-by-entity-id) and
   puts the value, or the set of values, into the map.

![Bob's ID 102 leads to a set of three attribute names. The name, department and salary tables each supply a value for his profile.](entity-pull.svg)

A vector of attribute names already says which tables to read, so
`d/pull` goes to those tables first and looks for the ID in each. A
value that it finds shows that the entity exists. The directory is
asked only when no value is found. An entry then means that the entity
has other attributes, and the result is a map of the ID alone. No
entry means `nil`.

The table below lists what four pulls read in `db`, whose schema
declares five attributes.

| Pull | Entry read | Tables read | Result |
| --- | --- | --- | --- |
| `(d/pull db '[*] 102)` | `#{:name :dept :salary}` | `:name`, `:dept`, `:salary` | A map of Bob's three values |
| `(d/pull db [:name :manager] 102)` | Not read | `:name`, `:manager` | `{:db/id 102 :name "Bob"}` |
| `(d/pull db [:manager] 102)` | `#{:name :dept :salary}` | `:manager` | `{:db/id 102}` |
| `(d/pull db [:name] 999)` | None | `:name` | `nil` |

The first pull reads three tables and leaves `:skill` and `:manager`
alone. A schema with hundreds of attributes would add nothing to its
work. The second pull finds Bob's name, so it never reads his entry.
The third finds no manager for Bob, and his entry shows that he exists.

[`d/pull-many`](pull-many.md#pull-many) with a vector of attribute names
reads each requested table once for the whole batch, and asks the
directory about the IDs for which it found no value. With `'[*]` it
performs one pull for each ID.

A [derived attribute](derive.md#derive) is entered in the directory
like a stored one, so a pull with `'[*]` returns it as well.

### A query doesn't read the entries { #a-query-doesnt-read-the-entries }

A Datalog query never looks up an entry in the directory. Each of its
patterns names an attribute, so the query already knows which table to
read. What a query can use is the
[count kept for each field set](#field-sets).

## Entities with the same attributes share a field set { #field-sets }

A **field set** is one immutable set of attribute names, shared by
every entity that has exactly those attributes. The directory doesn't
keep a separate set for each entity. An entry points at a field set,
and entities with the same attributes point at the same one. A million
employees who each have a name, a department and a salary share a
single field set.

Beside each field set, the database keeps a **count** of the entities
that currently use it.

In `db`, all three employees share one field set,
`#{:name :dept :salary}`, and its count is 3. In `staff`, Bob and Nora
also have a manager, so there are two.

| Field set | Employees | Count |
| --- | --- | ---: |
| `#{:name :dept :salary}` | Maya | 1 |
| `#{:name :dept :salary :manager}` | Bob and Nora | 2 |

The counts say how many entities have each set of attributes, without
any entry or any value being read. A count query that tests only
whether attributes are present
[is answered from them](execution-shortcuts.md#field-set-counts).

For example, the query below counts the employees who have both a
department and a manager.

```clojure
;; The two patterns test only that an entity has the attribute.
(def managed '[:find (count ?e) :where [?e :dept _] [?e :manager _]])

(d/q managed staff) ;; => #{[2]}
```

Only the second field set contains both `:dept` and `:manager`, and
its count is 2.

## The directory changes only when an entity gains or loses an attribute { #when-the-directory-changes }

A transaction changes the directory only for the entities whose set of
attributes is different afterwards. A transaction that changes values
and leaves every entity with the same attributes doesn't touch it, and
the new database shares the whole directory with the earlier one.

| Edit | Effect on the directory |
| --- | --- |
| The first fact about a new ID | A new entry |
| A fact for an attribute the entity didn't have | The entry changes to the field set that includes the attribute |
| A new value for an attribute the entity already has | None |
| One value more, or one fewer, for a many-valued attribute that keeps at least one | None |
| Retracting the only value the entity has for an attribute | The entry changes to the field set without the attribute |
| Retracting the entity's last fact | The entry is removed, and `d/pull` returns `nil` |

When an entry changes from one field set to another, the count of the
old one falls by one and the count of the new one rises by one. A
field set whose count reaches zero is dropped from the new database.
The earlier database keeps its own entries and counts.

The two databases above show the second case. From `db` to `staff`,
Bob and Nora each gained `:manager`. Their two entries changed to a
new field set, and the count of the original fell from 3 to 1. Two
skills for Bob would add one attribute, `:skill`, to his entry, and a
third skill would change nothing.

The example below retracts Nora's manager, which returns her entry to
the field set it had in `db`.

```clojure
;; Nora loses her only value for :manager.
(def promoted (d/db-with staff [[:db/retract 103 :manager]]))

(d/pull promoted '[*] 103)
;; => {:db/id 103 :name "Nora" :dept :sales :salary 105000}
(d/q managed promoted) ;; => #{[1]}
(d/q managed staff)    ;; => #{[2]}
```

In `promoted`, the field set with `:manager` has a count of 1. `staff`
still reports 2, from its own counts.

[`[:db/retractEntity e]`](transactions.md#retraction) removes every fact
about an entity, and with them its entry.

```clojure
;; Every fact about Nora, entity 103, is retracted.
(def departed (d/db-with staff [[:db/retractEntity 103]]))

(d/pull departed '[*] 103) ;; => nil
;; The earlier database still has her entry.
(d/pull staff [:name] 103) ;; => {:db/id 103 :name "Nora"}
```

`departed` has no entry for `103`. `staff` still has Nora's.

<details id="how-the-directory-stores-fields" markdown="1">
<summary>How the directory is stored</summary>

The directory has two forms. Both answer the same lookup, from an ID
to its field set.

The first form is an ordinary persistent map from entity ID to field
set. The three employees on this page are held this way.

The second form divides the entity IDs into **pages** of 512
consecutive IDs: 1 to 512, 513 to 1,024, and so on. Page boundaries
are fixed. They have nothing to do with where an EV table splits into
[blocks](blocks.md#blocks). Each page takes one of four layouts,
depending on how many entities it holds and how many field sets they
use.

| Entities on the page | Layout of the page |
| --- | --- |
| Fewer than 32 | A small map from position to field set |
| 32 or more, using up to 255 field sets | A list of the page's field sets, and one byte for each of the 512 IDs holding a code into that list |
| All 512, using one field set | The list alone, with no codes |
| Using more than 255 field sets | One direct reference to a field set for each ID |

For example, suppose a page holds forty employees with IDs 101 to 140.
Maya has a name, a department and a salary. The other thirty-nine also
have a manager.

```text
Entity ID        …  100  101  102  103  …  140  141  …
Field-set code   …    0    1    2    2  …    2    0  …

0  absent
1  #{:name :dept :salary}
2  #{:name :dept :salary :manager}
```

Code `0` marks an ID with no entity. The other codes index the page's
own list, so a code has no meaning outside its page.

The form is chosen when the database is first loaded. An
[initial batch](saving.md#load-an-initial-batch) of additions loaded
into an empty database builds pages when at least half of the occupied
pages hold 32 or more entities. Otherwise it builds the persistent map.
Later transactions edit whichever form the database has, so a database
that starts small and grows one transaction at a time keeps the map.
[Measured costs](measurements.md#directory-and-columns) gives the
memory retained for uniform, varied and sparse data.

A transaction works out the final field set of each entity whose
attributes changed, however many of its attributes were edited. In the
paged form it then copies only the pages that contain such an entity.
Every other page is shared with the earlier database.

A page with a list keeps in it only the field sets that its entities
have now. When an entity moves to a field set that is new to the page,
the set joins the list. If the entity was the only one on the page
with its old field set, the new set takes the old one's place in the
list instead, and the page shares its codes with the earlier page. An
entity that gains one attribute after another, each in its own
transaction, is usually that case from its second attribute on.

</details>
