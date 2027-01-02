# Transitive closure: every entity reachable through a reference attribute

**Transitive closure** is the one recursive query that EvaCol
maintains. A query can follow a [reference](eav.md#references) a fixed
number of links, with one pattern for each link. Its [rules cannot be recursive](query-rules.md#recursive-rules), so it
can't follow one to an unknown depth. `d/closure` covers that case for a single reference
attribute. It derives a second attribute that holds, for each entity,
every entity reachable through one or more of those references.

A [recursive pull](pull-recursion.md#recursion) also follows a reference to any
depth. It builds a tree of maps for the IDs it is given, each time it
is called, and nothing keeps that tree current afterwards.

## `d/closure` keeps every reachable pair of one attribute { #closure }

`(d/closure db name attr)` returns a new database with a
[derived attribute](derive.md#derive) `name`. Each fact of `attr` is a
**link** from its entity to its value, and a **path** is a chain of
one or more links. An entity `a` has the value `b` under `name` when a
path leads from `a` to `b`.
The set of all such pairs is the **transitive closure** of `attr`. The
database keeps it current as links are added and removed.

The operation does that one thing, within these limits.

* It follows one attribute, which must have the type `:ref`. It takes
  no query and no inputs.
* It records that `b` is reachable from `a`, once. It doesn't list the
  paths, count them or find the shortest.
* It doesn't add recursive rules to the query language. A
  [rule](query-rules.md#rules) still can't call itself.
* It stores every reachable pair. Its memory and its work grow with
  the number of pairs, which can be far larger than the number of
  links. [What a closure costs](#cost) gives the measure.

For example, four users follow one another as shown. An arrow means
“follows”, and `:follows` holds one fact for each arrow.

```text
1 → 2 → 4
1 → 3 → 4
```

```clojure
(require '[evacol.core :as d])

(def network
  (-> (d/empty-db {:follows {:type :ref :many? true}})
      ;; One fact for each arrow of the figure.
      (d/db-with [[:db/add 1 :follows 2]
                  [:db/add 1 :follows 3]
                  [:db/add 2 :follows 4]
                  [:db/add 3 :follows 4]])
      ;; :reachable holds every user that a path of :follows leads to.
      (d/closure :reachable :follows)))

(d/pull network '[*] 1)
;; => {:db/id 1 :follows #{2 3} :reachable #{2 3 4}}

;; The closure as a view: one row for each reachable pair.
(d/view network :reachable)
;; => #{[1 2] [1 3] [1 4] [2 4] [3 4]}
```

User 1 follows two users and reaches three. User 4 appears once in
that set although two paths lead to it. Four links produce five pairs.

## The result is a many-valued reference { #result }

The derived attribute always has the spec `{:type :ref :many? true}`.
The source attribute can hold one reference for each entity or many.
An attribute of any other type is refused.

```clojure
;; :salary holds integers, and a closure follows references.
(try (d/closure (d/empty-db {:salary {:type :int}}) :chain :salary)
     (catch :default e (ex-message e)))
;; => "Closure needs a reference attribute"
```

The result is a derived attribute, and everything said of one applies
to it. It is read-only. It is read by pull, by a pattern and as a
view. Other views can be defined over it, and `d/drop-view` removes
it. Because it is a reference, it has a
[reverse index](indexes.md#reverse-index) automatically, so the same
pairs answer the question from the other end.

```clojure
;; The same pairs from the other end: each user who reaches user 4.
(d/q '[:find ?start :where [?start :reachable 4]] network)
;; => #{[1] [2] [3]}
```

Users 1, 2 and 3 all reach user 4.

The source can itself be a derived attribute of type `:ref`. A query
can then select or combine links first, and the closure follows the
result.

## A path has at least one link { #cycles }

The closure holds paths of one or more links. A path of no links
doesn't count, so an entity is not reachable from itself merely
because it exists. It reaches itself exactly when it lies on a cycle.
A link from an entity to itself is a cycle of one link.

For example, no user in `network` reaches itself. The database below
adds one link, in which user 4 follows user 3 back. Users 3 and 4 are
then on the cycle `3 → 4 → 3`. Users 1 and 2 lead into the cycle and
are not on it.

```clojure
;; User 4 follows user 3 back, which puts 3 and 4 on a cycle.
(def mutual (d/db-with network [[:db/add 4 :follows 3]]))

;; The users who reach themselves.
(d/q '[:find ?x :where [?x :reachable ?x]] mutual) ;; => #{[3] [4]}
(d/pull mutual '[*] 3) ;; => {:db/id 3 :follows #{4} :reachable #{3 4}}
;; User 1 leads into the cycle and is not on it.
(:reachable (d/pull mutual '[*] 1)) ;; => #{2 3 4}
```

A cycle adds a finite number of pairs. Each pair is stored once,
however many paths or laps lead to it.

A query that wants only the other entities excludes the start with a
predicate. The query below takes the start as an input.

```clojure
;; Each entity that ?start reaches, apart from ?start itself.
(def others
  '[:find ?end
    :in $ ?start
    :where [?start :reachable ?end]
           [(not= ?start ?end)]])

(d/q others mutual 3) ;; => #{[4]}
```

User 3 reaches itself and user 4. The predicate drops the first of
those rows.

## What a closure costs { #cost }

The closure stores one row for every reachable pair, and the number of
pairs sets its cost. That number can grow much faster than the number
of links. A ring of N entities has N links and N² pairs, because every
entity reaches every entity, itself included.

The pairs are held in the view's result, in the derived attribute's EV
table and reverse index, and in two maps that the closure keeps for
its own use: the entities that each entity reaches, and the entities
that reach each entity. All of these grow with the number of pairs.

The work of a transaction follows the same measure. An added link
costs a search from its source and from each entity that reaches the
source. A removed link costs a fresh walk from each of those entities,
over everything the entity still reaches. Removing one link from a
ring walks from every entity.
[Maintaining closure](maintain-closure.md#how-closure-is-maintained)
describes both, and the two counts that a
[transaction report](transaction-report.md#transaction-report) gives
for a closure under `:work`: `:roots-visited`, the entities examined,
and `:roots-recomputed`, those that needed a fresh walk.

For example, a ring of four entities has four links and sixteen pairs.
Removing one link leaves a chain with six pairs, and all four entities
are walked to establish that.

```clojure
;; A ring of four entities: 1 to 2 to 3 to 4, and back to 1.
(def ring
  (-> (d/empty-db {:next {:type :ref}})
      (d/db-with [[:db/add 1 :next 2]
                  [:db/add 2 :next 3]
                  [:db/add 3 :next 4]
                  [:db/add 4 :next 1]])
      (d/closure :onward :next)))

;; Every entity reaches all four, itself included.
(count (d/view ring :onward)) ;; => 16

;; One link is removed, which leaves the chain 1 to 2 to 3 to 4.
(def cut (d/with ring [[:db/retract 4 :next 1]]))

;; All four entities were walked afresh, and six pairs remain.
(get-in cut [:work :onward]) ;; => {:roots-visited 4 :roots-recomputed 4}
(count (d/view (:db-after cut) :onward)) ;; => 6
```

A closure repays that cost when queries ask about reachability
repeatedly and from many starting points. For an occasional question
from one starting point, a walk over the links in application code may
be the better fit.
[Graph reachability](datascript-benchmarks.md#graph-reachability)
times the closure against a recursive DataScript rule on trees and
chains.
