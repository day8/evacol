# Alternatives in a query: `or` and `or-join`

The clauses of `:where` are joined by “and”: a match must satisfy
every one. A **disjunction** joins clauses by “or”. It holds several
**branches** and keeps a match that satisfies at least one of them.

A disjunction has two forms. In `or`, every branch binds the same
variables, because the clauses after it rely on them. `or-join` names
the variables that its branches share with the rest of the query, and
each branch can then use others of its own.

The examples use the three employees of the staff table. `:manager`
is a [reference](eav.md#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  ;; The schema. :manager is a reference to another employee.
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      ;; The three employees. Bob reports to Maya, and Nora reports to Bob.
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000 :manager 102}])))
```

## `(or …)` keeps a match that satisfies any branch { #or }

An `or` is a list holding the symbol `or` and one or more branches. A
branch is a single clause, or a list holding the symbol `and` and
several clauses that must all hold.

The first query below returns everyone who works in Sales or reports
to Maya, who is entity 101. In the second, one branch is a group: it
asks for the people in Engineering who also earn more than 100,000.

```clojure
;; Everyone who works in Sales or reports to Maya, entity 101.
(d/q '[:find ?name
       :where [?e :name ?name]
       (or [?e :dept :sales] [?e :manager 101])]
     db)
;; => #{["Bob"] ["Nora"]}

;; Everyone in Sales, and everyone in Engineering on more than 100,000.
(d/q '[:find ?name
       :where [?e :name ?name] [?e :salary ?pay]
       (or [?e :dept :sales]
           (and [?e :dept :engineering] [(> ?pay 100000)]))]
     db)
;; => #{["Maya"] ["Nora"]}
```

**A match that satisfies two branches is kept once.** Bob is in
Engineering and reports to Maya, so he satisfies both branches below.
The result is a set, so Bob is returned once, and an
[aggregate](aggregates.md) counts him once, since its rows are
distinct over `?e`. The count is two.

```clojure
;; Bob satisfies both branches and is counted once.
(d/q '[:find (count ?e) :where (or [?e :dept :engineering] [?e :manager 101])] db)
;; => #{[2]}
```

**A branch can be any clause.** That includes a pattern, a predicate,
an arithmetic expression, a text predicate, a negation and another
`or`. Inside a group the
[order of the clauses](query-predicates.md#bound-before-use) matters
as it does in `:where`: a predicate can use what the query bound
before the `or` and what its own group bound before it. A group
written outside an `or` is rejected, because `:where` is already one.

**Every branch must bind the same variables.** A branch may use any
variable that is bound before the `or`, and it need not use them all.
A variable that the `or` is the first to bind is different: the
clauses after the `or` rely on it, so every branch has to bind it.
In the first query below both branches bind `?a` and `?b`, and it
returns each pair that is joined by `:manager` in either direction.
The second fails, because only one branch binds `?boss`.

```clojure
;; Each pair that :manager joins, in either direction.
(d/q '[:find ?a ?b :where (or [?a :manager ?b] [?b :manager ?a])] db)
;; => #{[102 101] [101 102] [103 102] [102 103]}

;; Only the second branch binds ?boss.
(try
  (d/q '[:find ?name
         :where [?e :name ?name]
         (or [?e :dept :sales] [?e :manager ?boss])]
       db)
  (catch :default error (ex-message error)))
;; => "Every branch of or must bind the same variables"
```

## `or-join` gives each branch variables of its own { #or-join }

A branch often needs a variable that the rest of the query has no use
for. “In Sales, or managed by someone in Engineering” needs the
manager in its second branch alone, and `or` rejects that, since the
first branch does not bind it.

`or-join` lifts the rule. It is a list holding the symbol `or-join`,
a vector of variables and the branches. The vector names the variables
that the branches share with the rest of the query. Every other
variable in a branch is **local** to that branch: it is unrelated to
a variable of the same name outside the `or-join` or in another
branch, and it is gone when the branch ends.

```clojure
;; Everyone in Sales, or managed by someone in Engineering.
(d/q '[:find ?name
       :where [?e :name ?name]
       (or-join [?e]  ;; ?e is shared, and ?boss is local to its branch.
                [?e :dept :sales]
                (and [?e :manager ?boss] [?boss :dept :engineering]))]
     db)
;; => #{["Bob"] ["Nora"]}
```

Bob's manager is Maya, who is in Engineering. Nora is in Sales, and
her manager is in Engineering as well, so she satisfies both branches
and is returned once.

The listed variables follow the rule of `or`. One that is not yet
bound must be bound by every branch. One that is already bound may be
left out of a branch. The vector lists each variable once.

A value from outside reaches a branch only through the vector, and an
`:in` input is no exception. A branch that compares against a
variable it never binds has nothing to compare with. When that
variable is bound outside the `or-join`, the error names it. Listing
`?least` in the vector makes the query below valid. A pattern gives
no such error: a variable that the vector leaves out is a variable of
the branch's own there, and the pattern matches any value for it.

```clojure
;; ?least is bound outside the or-join, and the vector does not list it.
(try (d/q '[:find ?name
            :in $ ?least
            :where [?e :name ?name]
            (or-join [?e] (and [?e :salary ?pay] [(> ?pay ?least)]))]
          db 100000)
     (catch :default error (ex-message error)))
;; => "A branch of or-join uses ?least from outside it. List a variable in the vector of the or-join to use its value in a branch"
```

A local variable never multiplies a match. However many values it
takes, the match is kept once, as with any two ways of satisfying an
`or`, and the clauses after the `or-join` run once for it. This makes
an `or-join` with one branch a way to ask whether anything fits
without keeping what was found. The query below counts the people who
have somebody reporting to them. `?r` is local, so the reports
themselves stay out of the query.

```clojure
;; The people who have somebody reporting to them. ?r is local.
(d/q '[:find (count ?e) :where [?e :name _] (or-join [?e] [?r :manager ?e])] db)
;; => #{[2]}
```

The vector can list nothing: an `or-join` that shares no variable
with the rest of the query is
[a test of the database](queries.md#or-join-test).
