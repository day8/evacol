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
  ;; The schema. :skill holds many values.
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}
                   :skill  {:type :keyword :many? true}})
      ;; Four employees. Nora and Tess earn the same in the same department.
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

The examples use three of the
[six functions](aggregate-functions.md#aggregate-functions). `count`
gives the number of rows in a group, `sum` adds a variable up over
them, and `avg` is that sum divided by their number.

The first query below counts the employees of each department. The
second has no group key and counts them all.

```clojure
;; The number of employees in each department.
(d/q '[:find ?dept (count ?e) :where [?e :dept ?dept]] db)
;; => #{[:engineering 2] [:sales 2]}

;; No group key: one group, and one row.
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
;; Nora and Tess give one row: the same department and the same salary.
(d/q '[:find ?dept ?pay :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 120000] [:engineering 95000] [:sales 105000]}

;; With ?e in :find, they are two rows.
(d/q '[:find ?dept ?pay ?e :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 120000 101] [:engineering 95000 102] [:sales 105000 103] [:sales 105000 107]}
```

`sum` adds up the same distinct rows. In the query below the basis is
`?dept` and `?pay`. Sales has one row over that basis, so its payroll
comes out as 105000 when the true figure is 210000. Engineering is
right only because Maya and Bob earn different amounts.

```clojure
;; The basis is ?dept and ?pay, so Sales adds one row of 105000.
(d/q '[:find ?dept (sum ?pay) :where [?e :dept ?dept] [?e :salary ?pay]] db)
;; => #{[:engineering 215000] [:sales 105000]}
```

The argument of an aggregate joins the basis for every aggregate in
the query. A `(count ?e)` beside the sum puts `?e` in the basis, and
the sum is then correct.

```clojure
;; (count ?e) puts ?e in the basis, and the sum is right.
(d/q '[:find ?dept (count ?e) (sum ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 2 215000] [:sales 2 210000]}
```

An average can hide the fault. One row of 105000 and two rows of
105000 have the same mean, so the average for Sales is right while
the sum beside it is wrong.

```clojure
;; The sum for Sales is wrong, and the average beside it is right.
(d/q '[:find ?dept (sum ?pay) (avg ?pay)
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 215000 107500] [:sales 105000 105000]}
```

A [collection input](query-inputs.md#collection-inputs) is read as a
set before any row is made, so one that repeats an element is the
same input as one that names it once, for every aggregate as for the
rows. The query below is given Engineering twice and counts its two
employees once each.

```clojure
;; Engineering is given twice and counted once.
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

The query below is the query for the sum and the average again, now
with `:with ?e`. Each employee is now a separate row, and the payroll
for Sales is 210000.

```clojure
(d/q '[:find ?dept (sum ?pay) (avg ?pay)
       :with ?e  ;; Keeps each employee a row of their own.
       :where [?e :dept ?dept] [?e :salary ?pay]]
     db)
;; => #{[:engineering 215000 107500] [:sales 210000 105000]}
```

Every `:with` variable must be bound by `:where` or `:in`, or the
query is rejected with “Unbound variable in :with”. In a query that
has no aggregate, `:with` changes nothing. The result is the set of
`:find` rows, as it would be without it.

```clojure
;; No aggregate, so :with changes nothing.
(d/q '[:find ?dept :with ?e :where [?e :dept ?dept]] db)
;; => #{[:engineering] [:sales]}
```

The basis is the unit of counting, so choosing it means deciding what
one row stands for. `:with ?e` makes a row stand for an entity. For a
many-valued attribute, the entity and the value together stand for one
fact. The query below counts over `:skill`, where Bob has two values,
and uses a fourth function, `count-distinct`.

```clojure
;; The basis is ?e and ?skill: a row for each :skill fact. The result is
;; the number of those facts and the number of employees who hold them.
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
;; With ?skill in the basis, Bob is two rows and his salary is added twice.
(d/q '[:find (sum ?pay)
       :with ?e ?skill
       :where [?e :salary ?pay] [?e :skill ?skill]]
     db)
;; => #{[310000]}

;; With ?e alone, he is one row.
(d/q '[:find (sum ?pay)
       :with ?e
       :where [?e :salary ?pay] [?e :skill ?skill]]
     db)
;; => #{[215000]}
```
