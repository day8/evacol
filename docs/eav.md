---
hide:
  - toc
  - path
---

# Facts as triples, queries as patterns

!!! warning
    This page is a quick introduction to EAV and Datalog. If you already
    know them, skip it.

**EAV** stores information as individual **facts**. Each fact says one
thing about one entity, in three parts: the entity, an attribute and a
value. **Datalog** queries those facts by **pattern**. A pattern is a
fact with variables in the positions you don't know, and the answer is
every way of filling them in.

The rest of EvaCol builds on these two ideas. The examples on this
page run in your browser against three employees, and each query can
be edited where it stands.

## A fact is an entity, an attribute and a value { #eav }

A fact is a **triple**, written in square brackets.

```edn
[102 :salary 95000]
```

* **Entity.** The thing the fact is about, identified by a number.
  `102` is an **entity ID**. Two entities can share a name and never
  an ID.
* **Attribute.** The property being stated. An attribute is a
  *keyword*, a name beginning with a colon, such as `:salary`.
* **Value.** What the property is. `95000` is a number. A value can
  also be a string, a keyword or another entity's ID.

The triple says “entity 102 has a salary of 95000”. This form is
**entity–attribute–value**, or EAV. A database is a set of such facts.

A table is another view of the same information. A row gathers the
facts that share an entity. A column gathers the facts that share an
attribute. A cell is one fact: its entity is the row's ID, its
attribute is the column heading and its value is the cell's content.

The table below holds three employees. Click on a cell in the table to
see the `fact` it represents.

<div id="staff" markdown="1">

| ID | Name | Department | Salary |
| ---: | --- | --- | ---: |
| 101 | Maya | Engineering | $120,000 |
| 102 | Bob | Engineering | $95,000 |
| 103 | Nora | Sales | $105,000 |

</div>

Bob's row is three facts with the same entity ID.

```edn
[102 :name   "Bob"]
[102 :dept   :engineering]
[102 :salary 95000]
```

`"Bob"` is a string. `:engineering` is a keyword used as a label for a
department. The dollar sign and comma in the table are formatting.
The stored value is the number `95000`.

## A pattern is a fact with variables { #patterns }

A **pattern** has the same three positions as a fact. A **variable**,
a name beginning with `?`, stands in each position whose content you
don't know. Text after `;` is a comment.

```edn
[102 :salary 95000]    ; a fact
[102 :salary ?pay]     ; a pattern
```

A pattern **matches** every fact that agrees with its known parts.
Each match **binds** the pattern's variables to the corresponding
parts of that fact. The pattern above matches the fact above and
binds `?pay` to `95000`.

A **Datalog** query is a vector with two parts. `:where` lists the
patterns to match. `:find` lists the variables to return. The result
is a **set** of rows, written `#{…}`. Each row is a vector with one
entry for each `:find` variable. A set has no order and holds each
distinct row once.

The query below asks for the salary of entity `102`.

<div class="ec-lab" id="pay" data-label="Find a salary" data-try="Try 103" data-from="102" data-to="103" markdown="1">

```edn
[:find ?pay
 :where [102 :salary ?pay]]
```

</div>

Its result is `#{[95000]}`, one row with one column. With `103` in
place of `102`, the pattern matches `[103 :salary 105000]` instead
and the result is `#{[105000]}`.

Each editor on this page runs on its own, against the facts introduced
so far. **Reset** restores its starting query. **See the matches**
lists the bindings after each line of `:where`.

## A pattern matches every fact that fits { #matches }

A variable can stand in any position, and a pattern can match more
than one fact. Each matching fact produces its own binding, and so its
own row in the result.

With the variable in the entity position, a pattern asks which
entities have a given value. The query below asks who works in
Engineering. The variable is called `?e` for “entity”. Any name
beginning with `?` would do, provided `:find` and `:where` agree.

<div class="ec-lab" id="engineers" data-label="Find employee IDs" data-try="Try :sales" data-from=":engineering" data-to=":sales" markdown="1">

```edn
[:find ?e
 :where [?e :dept :engineering]]
```

</div>

Two facts match, and each gives `?e` a different value.

| Matching fact | Binding |
| --- | --- |
| `[101 :dept :engineering]` | `?e = 101` |
| `[102 :dept :engineering]` | `?e = 102` |

The result is `#{[101] [102]}`. With `:sales` as the value, only
`[103 :dept :sales]` matches and the result is `#{[103]}`.

## A shared variable joins patterns { #joins }

A query can list several patterns, and all of them must match. **A
variable that appears in more than one pattern must have the same
value in each.** This is a **join**. It is how a query combines
several facts about one entity.

The query below puts a name beside each engineer's ID. Both patterns
use `?e`, so the department fact and the name fact must belong to the
same entity.

<div class="ec-lab" id="names" data-label="Join IDs to names" data-try="Try ?other" data-from="?e :name" data-to="?other :name" markdown="1">

```edn
[:find ?e ?name
 :where
 [?e :dept :engineering]
 [?e :name ?name]]
```

</div>

For Bob, the department pattern binds `?e` to `102`. The second
pattern then behaves as `[102 :name ?name]`, which only `"Bob"` fits.
The result is `#{[101 "Maya"] [102 "Bob"]}`.

Patterns that share no variable are not joined. Every match of one is
paired with every match of the other. With `?other` in place of the
second `?e`, the first pattern still finds two engineers and the
second now accepts all three names for each of them. That makes six
rows, one of which is `[102 "Nora"]`. Both halves of that row are
true, because 102 is an engineer and somebody is named Nora. The
pairing is what went wrong. **See the matches** shows `?e = 102`
beside `?other = 103` in that row.

## A predicate tests a bound value { #predicates }

A **predicate** is a test that keeps or rejects a match. It sits in
`:where` among the patterns, in an extra pair of brackets, with the
operator first. `[(>= ?pay 100000)]` keeps a match when `?pay` is
greater than or equal to 100,000. A predicate matches no facts itself,
so an earlier pattern must already have bound each variable it uses.

A variable can be used in `:where` without being returned. The result
has only the columns named in `:find`.

The query below finds the engineers who earn at least $100,000. It
matches each engineer's salary, tests the amount and then looks up
the name.

<div class="ec-lab" id="live-query" data-label="Find qualifying engineers" data-try="Try 95000" data-from="100000" data-to="95000" markdown="1">

```edn
[:find ?e ?name
 :where
 [?e :dept :engineering]
 [?e :salary ?pay]
 [(>= ?pay 100000)]
 [?e :name ?name]]
```

</div>

The result is `#{[101 "Maya"]}`. Nora never matches the department
pattern. Bob matches it and fails the test, and **See the matches**
shows the line at which his row disappears. `?pay` is used by the test
and is absent from the result.

The comparison is inclusive. With a threshold of `95000`, Bob's salary
passes and the result gains `[102 "Bob"]`. With `>` in place of `>=`
at that threshold, he drops out again.

## An attribute can hold many values { #many-values }

A table cell holds one value. In EAV each value is its own fact, so an
entity can have several facts for the same attribute. The
[schema](values.md#schema) declares which attributes allow that.
`:salary` holds one value for each entity, and a new salary replaces
the old one. `:skill` is declared to hold many.

An entity with no value for an attribute has no such fact. Nothing is
stored in its place, and the database says nothing either way.

For example, Bob lists two skills, Maya lists one and Nora none.

```edn
[101 :skill :sql]    ; Maya has one skill
[102 :skill :sql]    ; Bob has two
[102 :skill :python]
```

There is no `:skill` fact for Nora. The facts don't say that she lacks
SQL. They don't mention her.

Because a result is a set, returning fewer columns can return fewer
rows. The query below returns three rows, one for each fact.

<div class="ec-lab" id="skills" data-extra="skills" data-label="List skills" data-try="Skills only" data-from="?e ?skill" data-to="?skill" markdown="1">

```edn
[:find ?e ?skill
 :where [?e :skill ?skill]]
```

</div>

`[101 :sql]` and `[102 :sql]` are different rows. With only `?skill`
in `:find`, both become `[:sql]`, which a set holds once. The result
is then `#{[:sql] [:python]}`.

## A value can refer to another entity { #references }

A **reference** is an attribute whose value is another entity's ID.
References connect entities to one another.

A query follows a reference with an ordinary join. The variable in the
value position of one pattern appears in the entity position of
another.

For example, `:manager` records who each employee reports to.

```edn
[102 :manager 101]    ; Bob reports to Maya
[103 :manager 102]    ; Nora reports to Bob
```

The value of the first fact is the entity of a fact about Maya.

```text
[102 :manager 101]
              └──→ [101 :name "Maya"]
```

The query below returns each employee's name with their manager's
name. The second pattern binds `?boss` to the manager's ID, and the
third uses `?boss` as its entity.

<div class="ec-lab" id="managers" data-extra="managers" data-label="Look up a manager" markdown="1">

```edn
[:find ?employee ?manager
 :where
 [?e :name ?employee]
 [?e :manager ?boss]
 [?boss :name ?manager]]
```

</div>

The result is `#{["Bob" "Maya"] ["Nora" "Bob"]}`. Maya has no
`:manager` fact, so no row has her in the first column. With `?e` in
the last pattern instead of `?boss`, the name lookup would return to
the employee and every row would pair a name with itself.

## The same queries in ClojureScript { #in-clojurescript }

The editors above take a query vector. In ClojureScript the same
vector is quoted, so that it is passed as data, and given to `d/q`
with a database. `d/q` returns the set of rows.
[Database values](values.md) describes the schema, and
[Transactions](transactions.md) the edits used here to build the
database.

```clojure
(require '[evacol.core :as d])

(def db  ;; The schema, and then the three employees of the staff table.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :skill   {:type :keyword :many? true}  ;; Holds many values.
                   :manager {:type :ref}})                ;; A reference.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}])))

(d/q '[:find ?pay :where [102 :salary ?pay]] db) ;; => #{[95000]}
(d/q '[:find ?e :where [?e :dept :engineering]] db) ;; => #{[101] [102]}
(d/q '[:find ?e ?name :where [?e :dept :engineering] [?e :name ?name]] db)
;; => #{[101 "Maya"] [102 "Bob"]}

(def engineers  ;; The engineers who earn at least 100,000.
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?pay]
    [(>= ?pay 100000)]
    [?e :name ?name]])

(d/q engineers db) ;; => #{[101 "Maya"]}
```

The skill and manager facts are added with `:db/add`, one fact at a
time. `d/db-with` returns a new database and leaves `db` as it was.

```clojure
(def staff
  (d/db-with db [[:db/add 101 :skill :sql]
                 [:db/add 102 :skill :sql]
                 [:db/add 102 :skill :python]
                 [:db/add 102 :manager 101]     ;; Bob reports to Maya.
                 [:db/add 103 :manager 102]]))  ;; Nora reports to Bob.

(d/q '[:find ?e ?skill :where [?e :skill ?skill]] staff)
;; => #{[101 :sql] [102 :sql] [102 :python]}
(d/q '[:find ?skill :where [?e :skill ?skill]] staff)
;; => #{[:sql] [:python]}

(d/q '[:find ?employee ?manager
       :where
       [?e :name ?employee]
       [?e :manager ?boss]
       [?boss :name ?manager]]
     staff)
;; => #{["Bob" "Maya"] ["Nora" "Bob"]}

(d/q '[:find ?skill :where [?e :skill ?skill]] db) ;; => #{}
```

<script defer src="assets/lesson.js"></script>
