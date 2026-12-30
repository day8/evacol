# Rules: a name for a group of clauses

Several queries often need the same few clauses. “Earns at least
100,000” is a pattern and a predicate, and every query that asks it
repeats both. A **rule** gives such a group of clauses a name, and a
query **calls** the rule where it would have written the clauses.

EvaCol replaces each call by the clauses of its rule before it
compiles the query, so a query with rules is the same query written
out. These are the rules of Datalog, which name clauses for a query
to use. [A rules engine in 30 lines](rules.md) is about another kind
of rule, one that acts when its conditions come to hold.

The examples use the three employees of the staff table. `:manager`
is a [reference](eav.md#references) to the person an employee reports
to. Bob reports to Maya, and Nora reports to Bob.

```clojure
(require '[evacol.core :as d])

(def db
  (-> (d/empty-db {:name    {:type :string}
                   :dept    {:type :keyword}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :dept :engineering :salary 120000}
                  {:db/id 102 :name "Bob"  :dept :engineering :salary 95000  :manager 101}
                  {:db/id 103 :name "Nora" :dept :sales       :salary 105000 :manager 102}])))
```

## A rule has a head and a body, and a query calls it { #rules }

A rule is a vector. Its first element is the **head**, a list holding
the rule's name and one or more variables. The rest are the clauses
of its **body**. Rules are data: a vector of them is passed to a
query as an input, and `%` in `:in` marks where. `%` is no binding and
names no variable. It can stand anywhere after `$`, and its argument
is plain immutable data, as every argument is.

```clojure
(def rules
  '[[(well-paid ?p) [?p :salary ?pay] [(>= ?pay 100000)]]
    [(reports-to ?p ?boss) [?p :manager ?boss]]])

(d/q '[:find ?name :in $ % :where (well-paid ?e) [?e :name ?name]] db rules)
;; => #{["Maya"] ["Nora"]}
```

A call is a list holding the name of a rule and one **argument** for
each variable of its head. The call matches what the body matches
when each head variable stands for its argument. A variable as an
argument joins the call to the rest of the query, as a variable in a
pattern does. A constant fixes the position, and `_` leaves it open.

```clojure
(d/q '[:find ?name :in $ % :where (reports-to ?e 101) [?e :name ?name]] db rules)
;; => #{["Bob"]}

(d/q '[:find (count ?e) :in $ % :where (reports-to ?e _)] db rules)
;; => #{[2]}
```

**A call is replaced by the clauses of its rule.** The query returns
the same result and runs the same steps as the query written out. The
clauses stand where the call stood, so the
[order of the clauses](query-predicates.md#bound-before-use) applies
to a call: a rule whose body tests a variable is called after the
clause that binds it.

**A variable that the head does not list belongs to the rule.**
`?pay` in `well-paid` is unrelated to a `?pay` in the query or in
another call, and the query cannot read it. The query below uses
`?pay` for a value of its own, the department, and the salary test
inside the rule is undisturbed.

```clojure
(d/q '[:find ?name ?pay
       :in $ %
       :where [?e :name ?name] [?e :dept ?pay] (well-paid ?e)]
     db rules)
;; => #{["Maya" :engineering] ["Nora" :sales]}
```

A program keeps its rules in a `def`. `d/q` keeps the steps it
compiled for a query and a set of rules, and
[finds them again](execution.md#clause-order) at once when a later
call passes the same query and the same rules object.

## Several definitions of one rule mean any of them { #rule-definitions }

A name can be defined more than once. Every definition lists the same
number of variables, and a call matches when the body of any one of
them does. Below, a person is senior who earns at least 110,000 or
who has somebody reporting to them. Maya qualifies both ways and is
returned once.

A rule can also call another rule. `senior-boss` pairs each person
with their manager when the manager is senior.

```clojure
(def more-rules
  '[[(senior ?p) [?p :salary ?pay] [(>= ?pay 110000)]]
    [(senior ?p) [?r :manager ?p]]
    [(reports-to ?p ?boss) [?p :manager ?boss]]
    [(senior-boss ?p ?boss) (reports-to ?p ?boss) (senior ?boss)]])

(d/q '[:find ?name :in $ % :where (senior ?e) [?e :name ?name]] db more-rules)
;; => #{["Maya"] ["Bob"]}

(d/q '[:find ?name ?boss-name
       :in $ %
       :where (senior-boss ?e ?b) [?e :name ?name] [?b :name ?boss-name]]
     db more-rules)
;; => #{["Bob" "Maya"] ["Nora" "Bob"]}
```

A call to a rule of several definitions becomes an
[`or-join`](query-or.md#or-join) that lists the variables of the call
and has a branch for each definition. A call to a rule of one
definition becomes the clauses themselves. When every argument of a
call is a constant, the `or-join` lists nothing, and the call is a
test of the database: `(senior 101)` lets every match through while
Maya is senior.

A call can stand wherever a clause can: in `:where`, in a branch of
an `or` or an `or-join`, in an `(and …)` group and in the body of a
rule.

```clojure
(d/q '[:find ?name
       :in $ %
       :where [?e :name ?name] (or (senior ?e) [?e :dept :sales])]
     db more-rules)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

Inside `(not …)` a call has to name a rule of one definition whose
body is one pattern, since
[`not` holds one pattern](query-absence.md#negation). The query
reference gives
[the exact rule for a call inside `not`, the checks that a set of rules passes and the limits on calls](queries.md#rule-checks).

## A rule cannot call itself { #recursive-rules }

Since a call is replaced by clauses, a rule that reached itself,
directly or through other rules, would be replaced without end. A
query that calls such a rule is rejected, and the message names the
path.

```clojure
(try
  (d/q '[:find ?boss :in $ % :where (above 103 ?boss)]
       db
       '[[(above ?p ?boss) [?p :manager ?boss]]
         [(above ?p ?boss) [?p :manager ?m] (above ?m ?boss)]])
  (catch :default error (ex-message error)))
;; => "Rule above calls itself, through above → above. A call is replaced by the clauses of its rule, so a rule cannot be recursive. d/closure maintains every pair that a reference attribute reaches in one or more steps"
```

The rule above is the one that recursion is most often wanted for:
everyone above a person, however many steps up.
[`d/closure`](recursion.md#closure) computes that for a reference
attribute and keeps it current, as an attribute that a pattern can
match, in a rule as anywhere else.
