# Predicates, arithmetic and text tests in a query

A pattern reads facts. Two other kinds of clause read none and work
on the values that a match already holds. A **predicate** tests those
values and keeps the match or drops it. An arithmetic **expression**
computes a number from them and binds it to a new variable.

Neither can find a value for a variable, so each stands after the
clauses that bind what it uses. The operator of either is a symbol
that the engine looks up in a fixed table, which holds, for these two
kinds of clause, six comparisons, the four operations of arithmetic
and three tests on strings. A query cannot call a ClojureScript
function.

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

## A predicate tests two bound values { #predicates }

A [predicate](eav.md#predicates) is written `[(op x y)]`: a vector
holding one list, which holds an operator and exactly two operands.
Each operand is a constant or a variable that is already bound. The
predicate keeps a match when the test holds and rejects it otherwise.
It binds nothing.

| Operator | The test holds when | Operands |
| --- | --- | --- |
| `=` | The two are equal. | Any values |
| `not=` | The two differ. | Any values |
| `<`, `<=` | The first is less than the second, or at most equal to it. | Numbers only |
| `>`, `>=` | The first is greater than the second, or at least equal to it. | Numbers only |

The query below compares a bound variable with a constant.

```clojure
;; The employees who earn less than 100,000.
(d/q '[:find ?name
       :where [?e :salary ?pay] [(< ?pay 100000)] [?e :name ?name]]
     db)
;; => #{["Bob"]}
```

Both operands can be variables. The next query pairs employees who
share a department. Its two patterns pair every employee with everyone
in the same department, themselves included. `[(not= ?a ?b)]` rejects
the pairs in which both IDs are the same. Maya and Bob remain, once in
each order. Nora is alone in Sales.

```clojure
;; Pairs of different employees who share a department.
(d/q '[:find ?a ?b
       :where [?a :dept ?dept] [?b :dept ?dept] [(not= ?a ?b)]]
     db)
;; => #{[101 102] [102 101]}
```

The four ordered operators accept numbers and nothing else. They do
not put strings or keywords in alphabetical order. An operand of
another type throws when the predicate meets it.

```clojure
;; < takes numbers, and a name is a string.
(try
  (d/q '[:find ?e :where [?e :name ?name] [(< ?name "C")]] db)
  (catch :default error (ex-message error)))
;; => "Expected numeric operands"
```

A test for equality with a constant needs no predicate. The constant
can be written in the pattern, so `[?e :dept :sales]` does the work of
`[?e :dept ?dept] [(= ?dept :sales)]`.

## An arithmetic expression binds a new variable { #arithmetic }

An arithmetic expression is written `[(op x y) ?result]`. It applies
`+`, `-`, `*` or `/` to two numbers and binds the answer to the
variable after the list. That variable must be new: neither `:in` nor
an earlier clause may have bound it. The operands follow the rule for
a predicate. Each is a constant or a variable that is already bound,
and both must be numbers.

The query below divides each salary by twelve.

```clojure
;; Each salary, divided by twelve.
(d/q '[:find ?name ?monthly
       :where [?e :name ?name] [?e :salary ?pay] [(/ ?pay 12) ?monthly]]
     db)
;; => #{["Maya" 10000] ["Bob" 7916.666666666667] ["Nora" 8750]}
```

The arithmetic is JavaScript's. `/` is floating-point division, so
Bob's 95000 divided by 12 is `7916.666666666667`. It is neither a
ratio nor a truncated integer.

Once bound, the result is an ordinary variable. `:find` can return it,
a later predicate can test it and a later expression can take it as an
operand. An expression has two operands, and an operand written as a
call [is not evaluated](queries.md#limits), so a longer calculation is
a sequence of expressions. The query below adds 10000 to each salary,
then keeps the employees whose new salary reaches 110000.

```clojure
;; The employees whose salary, with 10,000 added, reaches 110,000.
(d/q '[:find ?name ?raised
       :where
       [?e :salary ?pay]
       [(+ ?pay 10000) ?raised]  ;; Binds ?raised.
       [(>= ?raised 110000)]     ;; Tests it.
       [?e :name ?name]]
     db)
;; => #{["Maya" 130000] ["Nora" 115000]}
```

The result must be a finite number. Division by zero throws, and so
does a result too large for a JavaScript number.

```clojure
;; Division by zero.
(try
  (d/q '[:find ?share :where [?e :salary ?pay] [(/ ?pay 0) ?share]] db)
  (catch :default error (ex-message error)))
;; => "Non-finite arithmetic result"
```

## A text predicate tests one string against another { #text-predicates }

Three predicates work on strings. They have the form of any other
predicate, with the string under test first and the text to look for
second.

| Predicate | The test holds when |
| --- | --- |
| `[(starts-with? ?s ?part)]` | `?s` begins with `?part`. |
| `[(ends-with? ?s ?part)]` | `?s` ends with `?part`. |
| `[(includes? ?s ?part)]` | `?part` occurs somewhere in `?s`. |

Matching is literal and case-sensitive, and it compares JavaScript
UTF-16 code units. An empty search string matches every string. There
is no regular expression syntax, no locale conversion and no Unicode
normalisation.

The first three queries below apply one predicate each to the
employees' names. The last two show the rules about case and the empty
string.

```clojure
;; Names that begin with "Bo", that end with "a" and that include "o".
(d/q '[:find ?name :where [?e :name ?name] [(starts-with? ?name "Bo")]] db)
;; => #{["Bob"]}
(d/q '[:find ?name :where [?e :name ?name] [(ends-with? ?name "a")]] db)
;; => #{["Maya"] ["Nora"]}
(d/q '[:find ?name :where [?e :name ?name] [(includes? ?name "o")]] db)
;; => #{["Bob"] ["Nora"]}

;; The case differs, so nothing matches.
(d/q '[:find ?name :where [?e :name ?name] [(starts-with? ?name "bo")]] db)
;; => #{}
;; An empty search string matches every name.
(d/q '[:find ?name :where [?e :name ?name] [(includes? ?name "")]] db)
;; => #{["Maya"] ["Bob"] ["Nora"]}
```

The fourth query finds nothing because `"bo"` and `"Bo"` differ in
case. The fifth matches every name because its search string is empty.

Either operand can be a constant, an input or any other bound
variable. The query below takes the prefix as an input.

```clojure
;; Names that begin with a prefix, which is an input.
(def by-name
  '[:find ?e ?name
    :in $ ?prefix
    :where [?e :name ?name]
           [(starts-with? ?name ?prefix)]])

(d/q by-name db "Bo") ;; => #{[102 "Bob"]}
(d/q by-name db "M")  ;; => #{[101 "Maya"]}
```

Both operands must be strings. A number, a keyword or any other value
throws “Expected two strings”. A match on the whole string needs no
predicate, because the pattern `[?e :name "Bob"]` already states it.

A text predicate placed directly after the pattern that binds its
string [costs less](execution-scans.md#dictionary-scans) than one placed
later.

## A clause can use only what earlier clauses bound { #bound-before-use }

A variable is bound from the clause that first binds it onwards: an
input from the start, a pattern variable from its pattern and the
result of an expression from that expression. A predicate or an
expression must therefore stand after the clause that binds each
variable among its operands.

The rule is checked before any fact is read. The type of an operand is checked later, when a match reaches
the clause. The query below puts its predicate first, where `?pay` is
not yet bound. With the predicate after the `:salary` pattern, the
same clauses are accepted.

```clojure
;; The predicate stands first, where ?pay is not yet bound.
(try
  (d/q '[:find ?name
         :where [(>= ?pay 100000)] [?e :salary ?pay] [?e :name ?name]]
       db)
  (catch :default error (ex-message error)))
;; => "Expected a binary predicate or an arithmetic expression with a fresh output"
```

The message is the one for any predicate or expression that is not
well formed. It does not name the variable.

The written order also decides how much work a query does, as
[How a query runs](execution.md#order-costs) describes. The query
reference lists
[what each kind of clause needs bound and what it binds](queries.md#clause-order).
