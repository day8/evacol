# Aggregates: groups, the counting basis and `:with`

An **aggregate** is a `:find` term such as `(sum ?pay)` that reduces
many matches to one value. The plain variables beside it in `:find`
divide the matches into **groups**, and the result has one row for
each group.

An aggregate does not work on facts or on entities. It works on a set
of distinct rows. The variables that make two rows distinct are the
**basis**: every variable that `:find` uses, plus any that `:with`
lists. Two employees on the same salary in the same department are one
row unless the basis holds something that tells them apart.

The examples use the staff table with two additions. Tess is a fourth
employee who earns the same as Nora in the same department, and
`:skill` is a [many-valued attribute](eav.md#many-values).

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}
                   :skill  {:type :keyword :many? true}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000 :skill [:sql]}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :skill [:sql :python]}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000}
                  {:db/id 107 :name "Tess" :dept :sales       :salary 105000}])))
```

## The plain variables in `:find` form the groups { #groups }

An aggregate term is a list holding a function and one variable, such
as `(count ?e)`. `:find` can mix aggregate terms and plain variables
in any order. The plain variables are the **group key**. Matches with
the same values for the key belong to one group, and each group gives
one row: the key, and one value for each aggregate, in `:find` order.

A `:find` with no plain variable has an empty key, so every match
belongs to a single group and the result has one row.

The first query below counts the employees of each department. The
second has no group key and counts them all.

```clojure
(d/q '[:find ?dept (count ?e) :where [?e :dept ?dept]] db)
;; => #{[:engineering 2] [:sales 2]}

(d/q '[:find (count ?e) :where [?e :dept _]] db)
;; => #{[4]}
```

## The basis decides which rows are distinct { #basis }

The **basis** of a query with aggregates is the list of every variable
that `:find` uses, as a group key or as the argument of an aggregate,
followed by every variable in `:with`. Before anything is grouped,
each match of `:where` is cut down to the basis variables, and matches
that are then equal become one row. The aggregates see those distinct
rows and nothing else.

This is the rule that makes every query result a set, applied before
the aggregates run and not after. A query without aggregates
[returns each distinct row once](query-patterns.md#results), so it returns
fewer rows when `:find` leaves out a variable. A query with aggregates
counts and adds fewer rows when the basis leaves one out. The variable
most often left out is the entity.

For example, Nora and Tess both work in Sales and both earn 105000. A
query for department and salary returns one row for the two of them.
With `?e` in `:find` it returns two.

```clojure
(d/q '[:find ?dept ?pay :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 120000] [:engineering 95000] [:sales 105000]}

(d/q '[:find ?dept ?pay ?e :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 120000 101] [:engineering 95000 102] [:sales 105000 103] [:sales 105000 107]}
```

`sum` adds up the same distinct rows. In the query below the basis is
`?dept` and `?pay`. Sales has one row over that basis, so its payroll
comes out as 105000 when the true figure is 210000. Engineering is
right only because Maya and Bob earn different amounts.

```clojure
(d/q '[:find ?dept (sum ?pay) :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 215000] [:sales 105000]}
```

The argument of an aggregate joins the basis for every aggregate in
the query. A `(count ?e)` beside the sum puts `?e` in the basis, and
the sum is then correct.

```clojure
(d/q '[:find ?dept (count ?e) (sum ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 215000] [:sales 2 210000]}
```

An average can hide the fault. One row of 105000 and two rows of
105000 have the same mean, so the average for Sales is right while
the sum beside it is wrong.

```clojure
(d/q '[:find ?dept (sum ?pay) (avg ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 215000 107500] [:sales 105000 105000]}
```

The values of an input are not rows of the basis. A
[collection input](query-inputs.md#collection-inputs) is read as a
set, so one that repeats an element is the same input as one that
names it once, for every aggregate as for the rows. The query below
is given Engineering twice and counts its two employees once each.

```clojure
(d/q '[:find ?dept (count ?e) :in $ [?dept ...] :where [?e :dept ?dept]]
     db [:engineering :sales :engineering])
;; => #{[:engineering 2] [:sales 2]}
```

## `:with` adds a variable to the basis without returning it { #with }

`:with` is a section of the query, beside `:find`, `:in` and `:where`.
It lists variables that belong in the basis and are not wanted in the
result. A `:with` variable is not a group key and does not appear in
the rows. Its only effect is to keep apart matches that would
otherwise collapse.

The query below is the last one again with `:with ?e`. Each employee
is now a separate row, and the payroll for Sales is 210000.

```clojure
(d/q '[:find ?dept (sum ?pay) (avg ?pay)
       :with ?e
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 215000 107500] [:sales 210000 105000]}
```

Every `:with` variable must be bound by `:where` or `:in`, or the
query is rejected with “Unbound variable in :with”. In a query that
has no aggregate, `:with` changes nothing. The result is the set of
`:find` rows, as it would be without it.

```clojure
(d/q '[:find ?dept :with ?e :where [?e :dept ?dept]] db)
;; => #{[:engineering] [:sales]}
```

The basis is the unit of counting, so choosing it means deciding what
one row stands for. `:with ?e` makes a row stand for an entity. For a
many-valued attribute, the entity and the value together stand for one
fact. The query below counts over `:skill`, where Bob has two values.

```clojure
(d/q '[:find (count ?e) (count-distinct ?e)
       :with ?skill
       :where [?e :skill ?skill]]
     db)
;; => #{[3 2]}
```

The basis is `?e` and `?skill`, which gives three rows, one for each
`:skill` fact. `count` returns the three rows. `count-distinct` returns
the two different employees among them.

A variable in the basis that has several values for one entity
multiplies that entity's rows. Both queries below add the salaries of
the employees who have a skill. With `?skill` in the basis Bob is two
rows and his 95000 is added twice. With `?e` alone he is one.

```clojure
(d/q '[:find (sum ?pay)
       :with ?e ?skill
       :where [?e :salary ?pay] [?e :skill ?skill]]
     db)
;; => #{[310000]}

(d/q '[:find (sum ?pay)
       :with ?e
       :where [?e :salary ?pay] [?e :skill ?skill]]
     db)
;; => #{[215000]}
```

## The six aggregate functions { #aggregate-functions }

There are six aggregate functions. Each takes exactly one argument, a
variable that `:where` or `:in` binds, and gives one value for each
group. In the table, “rows” means the distinct rows of one group over
the basis.

| Term | Value for a group | Argument values |
| --- | --- | --- |
| `(count ?x)` | The number of rows. | Any |
| `(count-distinct ?x)` | The number of different values of `?x` among the rows. | Any |
| `(sum ?x)` | The sum of `?x` over the rows. | Finite numbers |
| `(avg ?x)` | The sum divided by the number of rows. | Finite numbers |
| `(min ?x)` | The least `?x`. | Finite numbers |
| `(max ?x)` | The greatest `?x`. | Finite numbers |

A function that is not in the table, a constant argument and a second
argument are each rejected with “Invalid :find term or unbound
variable”.

The query below uses five of the six on each department.

```clojure
(d/q '[:find ?dept (count ?e) (sum ?pay) (avg ?pay) (min ?pay) (max ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 215000 107500 95000 120000] [:sales 2 210000 105000 105000 105000]}
```

`count` does not look at the values of its argument. It returns the
number of rows in the group, and its argument matters only because it
joins the basis. `count-distinct` looks at the values and counts the
different ones. In the query below Sales has two rows and one distinct
salary.

```clojure
(d/q '[:find ?dept (count ?pay) (count-distinct ?pay)
       :with ?e
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 2] [:sales 2 1]}
```

`min`, `max` and `count-distinct` give the same answer whether or not
equal values have collapsed, so they are correct without the entity in
the basis. `count`, `sum` and `avg` are not.

```clojure
(d/q '[:find (min ?pay) (max ?pay) :where [?e :salary ?pay]] db)
;; => #{[95000 120000]}
```

A query with no group key that aggregates one numeric column, like the
one above, is answered by
[one pass over that column](execution.md#column-aggregates).

`sum`, `avg`, `min` and `max` accept finite numbers only. `min` and
`max` do not put strings or keywords in order.

```clojure
(try
  (d/q '[:find (max ?name) :where [?e :name ?name]] db)
  (catch :default error (ex-message error)))
;; => "Expected a finite aggregate number"
```

## Empty input gives the empty set { #empty-input }

A group exists only while at least one row belongs to it. When
`:where` matches nothing there are no groups, and the result is the
empty set. This holds for a query with no group key as well. A count
over no matches is `#{}`. It is not a row holding zero.

```clojure
(d/q '[:find (count ?e) :where [?e :dept :legal]] db) ;; => #{}
```

The same applies to one group among several. In the query below nobody
in Sales earns 110000 or more, so Sales has no row. It does not appear
with a count of zero.

```clojure
(d/q '[:find ?dept (count ?e)
       :in $ ?minimum
       :where [?e :dept ?dept] [?e :salary ?pay] [(>= ?pay ?minimum)]]
     db 110000)
;; => #{[:engineering 1]}
```

A [materialised view](views.md#materialise) follows the same rule.
When the last row of a group goes, the view drops the row for that
group. When the last group goes, the view is the empty set.

For example, the view below counts the employees who earn at least
120000. Maya is the only one. A transaction then lowers her salary to
110000.

```clojure
(def top-paid
  '[:find (count ?e)
    :in $ ?minimum
    :where [?e :salary ?pay] [(>= ?pay ?minimum)]])

(def tracked (d/materialise db :top-paid top-paid 120000))
(d/view tracked :top-paid) ;; => #{[1]}

(def cut (d/with tracked [{:db/id 101 :salary 110000}]))
(:view-changes cut)                ;; => {:top-paid {[1] -1}}
(d/view (:db-after cut) :top-paid) ;; => #{}
(d/view tracked :top-paid)         ;; => #{[1]}
```

The [transaction report](values.md#transaction-report) shows the row
`[1]` leaving the view and nothing taking its place. `tracked` is the
earlier database, and its view still holds `#{[1]}`. A caller that
wants a number reads the empty set as zero. In the
[scalar form](query-forms.md#find-forms), `(count ?e) .` gives the number
alone, and `nil` in place of the empty set.

## What a materialised aggregate retains { #maintained-aggregates }

This section applies when a query with aggregates is registered as a
[view](views.md#materialise). The view keeps the state below, which
lets it move a group from its old value to its new one without
reading the other members of the group again.

| The view keeps | Used for |
| --- | --- |
| A [support count](differential.md#support-counts) for each basis row: the number of matches that produce it | Deciding when a row joins its group and when it leaves |
| For each group, the number of rows | `count`, and the divisor of `avg` |
| For each group, a running total for each variable under `sum` or `avg` | `sum` and `avg`. No copy of the values is kept. |
| For each group, a frequency index for each variable under `min`, `max` or `count-distinct`: each value with the number of rows that hold it | `min`, `max` and `count-distinct`. The index is ordered only when `min` or `max` uses it, and aggregates on the same variable share one index. |
| For each group, the row it last published | Deciding whether the group's result changed |

A transaction reaches the view as
[signed changes](differential.md#signed-changes). Only the groups
whose basis rows joined or left are touched, and a touched group
reports a change only when its new row differs from the row it last
published.

For example, the database below has two views over the same clauses.
`:payroll` keeps running totals and `:lowest` keeps a frequency index.
Nora and Tess both earn 105000, so the index for Sales holds that
value twice. Nora's salary is raised first, then Tess's.

```clojure
(def with-views
  (-> db
      (d/materialise :payroll
        '[:find ?dept (count ?e) (sum ?pay) (avg ?pay)
          :where [?e :dept ?dept] [?e :salary ?pay]])
      (d/materialise :lowest
        '[:find ?dept (min ?pay)
          :with ?e
          :where [?e :dept ?dept] [?e :salary ?pay]])))

(def first-raise (d/with with-views [{:db/id 103 :salary 110000}]))
(:view-changes first-raise)
;; => {:payroll {[:sales 2 210000 105000] -1 [:sales 2 215000 107500] 1}}

(def second-raise
  (d/with (:db-after first-raise) [{:db/id 107 :salary 115000}]))
(get-in second-raise [:view-changes :lowest])
;; => {[:sales 105000] -1 [:sales 110000] 1}
```

Nora's raise takes 105000 from the Sales total and adds 110000, and
the `:payroll` row for Sales is replaced. `:lowest` has no entry. Its
index still holds 105000 once, so the minimum is unchanged. A single
remembered minimum could not have shown that. Tess's raise removes the
last row on 105000, and the next minimum, 110000, is the first entry
of the ordered index. Neither transaction touches Engineering.

## A count by value keeps one count for each value { #value-counts }

One shape of query needs less state. When the whole of `:where` is a
single pattern with a variable in both positions, such as
`[?e :skill ?skill]`, and `:find` returns the value variable alone or
with `(count ?e)` or `(count-distinct ?e)`, a view takes the
**value-count form**. It keeps one count for each distinct value of
the attribute and no support count for individual matches.

The form is sound because an [EV table](storage.md#ev-table) stores
each pair of entity and value once, even for a many-valued attribute.
Within one value, the pairs, the entities and the distinct entities
are therefore equal in number. Building such a view
[has been measured](measurements.md#counting-by-value).

[`d/explain`](differential.md#explain) reports the form under
`:value-counts`, and [`:stage-deltas`](differential.md#stage-deltas)
then has a single entry, the number of values whose count changed. In
the transaction below Maya drops SQL and Nora gains it.

```clojure
(def by-skill
  (d/materialise db :by-skill
    '[:find ?skill (count ?e) :where [?e :skill ?skill]]))

(d/view by-skill :by-skill) ;; => #{[:sql 2] [:python 1]}
(:value-counts (d/explain by-skill :by-skill))
;; => {:attribute :skill :groups 2}
(:value-counts (d/explain with-views :payroll)) ;; => nil

(def swap
  (d/with by-skill [[:db/retract 101 :skill :sql]
                    [:db/add 103 :skill :sql]]))
(:view-changes swap)                          ;; => {}
(get-in swap [:work :by-skill :stage-deltas]) ;; => [0]
```

Bob is counted under both of his skills. The count for `:sql` falls by
one and rises by one, so no count changed and nothing is published.
`:payroll` has two patterns and a sum, so it is an ordinary aggregate
view. So is a view whose query has any of the following.

* A second clause of any kind: another pattern, a predicate, an
  expression or a negation.
* A constant, an input or `_` in the pattern.
* A view clause that names a view made by `d/materialise`.
* A `:find` without the value variable, such as
  `[:find (count ?e) :where [?e :skill ?skill]]`.
* A group key or an aggregate other than those named above, such as
  `[:find ?e (count ?skill) …]` or a `sum`.

## `sum` and `avg` keep exact totals and round once { #numeric-behaviour }

`sum` and `avg` are computed exactly and rounded once. Every input
must be a finite number. The engine keeps the total with no rounding
error and returns the JavaScript number nearest to the true sum or the
true average. `min` and `max` return one of the stored values
unchanged. `count` and `count-distinct` return integers.

### How the total is kept { #how-the-total-is-kept }

While the inputs and the running total are safe integers, the engine
uses ordinary addition and subtraction. Otherwise it keeps an exact
running total as a JavaScript `BigInt`. Every finite binary64 number
is an integer multiple of 2⁻¹⁰⁷⁴, and the `BigInt` holds the total as
a whole number of those units.

Keeping that integer lets a later retraction cancel the original
addition exactly. A view can therefore take a value out of a total
without reading the other members of the group again. This costs more
arithmetic for each update than small integers do. When the total
becomes a safe integer again, the ordinary path resumes.

### How a result is rounded { #how-a-result-is-rounded }

The returned values are JavaScript numbers. `sum` and `avg` each round
once, to the nearest binary64 value, and a halfway case goes to the
even significand. `avg` divides the exact total by the number of rows
before it rounds. It does not divide the rounded sum.

The difference shows even for 0.1, 0.2 and 0.3.

```clojure
(def readings
  (d/db-with (d/empty-db {:reading {:type :double}})
             [{:db/id 1 :reading 0.1}
              {:db/id 2 :reading 0.2}
              {:db/id 3 :reading 0.3}]))

(d/q '[:find (sum ?x) (avg ?x) :with ?e :where [?e :reading ?x]] readings)
;; => #{[0.6 0.2]}

(+ 0.1 0.2 0.3) ;; => 0.6000000000000001
(/ 0.6 3)       ;; => 0.19999999999999998
```

The sum rounds to `0.6` and the average to `0.2`. JavaScript addition
rounds after each step and gives `0.6000000000000001`. Dividing the
rounded sum by three gives `0.19999999999999998`.

### When a result overflows { #when-a-result-overflows }

Only a requested result that rounds to infinity throws. An
intermediate total can go beyond the binary64 range as long as the
answer that is returned fits.

In the example below both readings are the largest finite binary64
number. Their exact total is outside the range. The average is inside
it and is returned. The sum is not, and throws.

```clojure
(def extremes
  (d/db-with (d/empty-db {:reading {:type :double}})
             [{:db/id 1 :reading 1.7976931348623157e308}
              {:db/id 2 :reading 1.7976931348623157e308}]))

(d/q '[:find (avg ?x) :with ?e :where [?e :reading ?x]] extremes)
;; => #{[1.7976931348623157e308]}

(try
  (d/q '[:find (sum ?x) :with ?e :where [?e :reading ?x]] extremes)
  (catch :default error (ex-message error)))
;; => "Expected a finite aggregate number"
```

### What exactness does not cover { #what-exactness-does-not-cover }

The inputs already have binary64 precision. A `0.1` stored in a
`:double` attribute is the binary64 number nearest to one tenth, and
an exact total of such numbers is not a decimal total. For decimal
currency, store integer units such as cents and keep the returned
total within the safe integer range.

The exact total belongs to `sum` and `avg`. An
[arithmetic expression](query-predicates.md#arithmetic) in `:where` is ordinary
JavaScript arithmetic.
