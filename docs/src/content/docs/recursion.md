---
title: 'Transitive closure: every entity reachable through a reference attribute'
description: How d/closure derives every entity reachable through a reference attribute and keeps the result current.
---

**Transitive closure** is the one recursive query that Dataflow
maintains. A query can follow a [reference](/re-frame2-dataflow/eav/#references) a fixed
number of links, with one pattern for each link. It has
[no recursive rules](/re-frame2-dataflow/queries/#limits), so it can't follow one to an
unknown depth. `d/closure` covers that case for a single reference
attribute. It derives a second attribute that holds, for each entity,
every entity reachable through one or more of those references.

## `d/closure` keeps every reachable pair of one attribute { #closure }

`(d/closure db name attr)` returns a new database with a
[derived attribute](/re-frame2-dataflow/derive/#derive) `name`. Each fact of `attr` is a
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
* It doesn't add recursive rules to the query language. A query still
  can't define one of its own.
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
(require '[re-frame2.dataflow :as d])

(def network
  (-> (d/empty-db {:follows {:type :ref :many? true}})
      (d/db-with [[:db/add 1 :follows 2]
                  [:db/add 1 :follows 3]
                  [:db/add 2 :follows 4]
                  [:db/add 3 :follows 4]])
      (d/closure :reachable :follows)))

(d/pull network '[*] 1)
;; => {:db/id 1 :follows #{2 3} :reachable #{2 3 4}}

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
(try (d/closure (d/empty-db {:salary {:type :int}}) :chain :salary)
     (catch :default e (ex-message e)))
;; => "Closure needs a reference attribute"
```

The result is a derived attribute, and everything said of one applies
to it. It is read-only. It is read by pull, by a pattern and as a
view. Other views can be defined over it, and `d/drop-view` removes
it. Because it is a reference, it has a
[reverse index](/re-frame2-dataflow/indexes/#reverse-index) automatically, so the same
pairs answer the question from the other end.

```clojure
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
(def mutual (d/db-with network [[:db/add 4 :follows 3]]))

(d/q '[:find ?x :where [?x :reachable ?x]] mutual) ;; => #{[3] [4]}
(d/pull mutual '[*] 3) ;; => {:db/id 3 :follows #{4} :reachable #{3 4}}
(:reachable (d/pull mutual '[*] 1)) ;; => #{2 3 4}
```

A cycle adds a finite number of pairs. Each pair is stored once,
however many paths or laps lead to it.

A query that wants only the other entities excludes the start with a
predicate. The query below takes the start as an input.

```clojure
(def others
  '[:find ?end
    :in $ ?start
    :where [?start :reachable ?end]
           [(not= ?start ?end)]])

(d/q others mutual 3) ;; => #{[4]}
```

User 3 reaches itself and user 4. The predicate drops the first of
those rows.

## How a transaction updates the closure { #how-closure-is-maintained }

A transaction that changes the source attribute updates the closure in
the same transaction. The closure is not computed again from all the
links. Only the entities whose reachable set could have changed are
examined, and an added link is treated differently from a removed one.
An added link can only extend a set, so the search carries on from
what is already known. A removed link may or may not have been the
last path, so the set is found again by a walk.

To do this the closure retains three maps: each entity's direct
targets, the set each entity reaches, and the set of entities that
reach each entity. They are part of the database value, so an earlier
database keeps its own.

One transaction is handled in four parts.

1. **Find the entities to examine.** For each changed link from `a` to
   `b`, these are `a` and every entity that reached `a` before the
   transaction. The earlier map is enough even when several links
   change at once. On any path that is new or lost, the links before
   the first changed one did not change, so the entity at the start
   already reached that link's source.
2. **Extend for added links.** An entity affected only by additions
   starts from the targets of the added links. The search follows
   links in the final graph and goes on only from entities it did not
   reach before.
3. **Walk again for removed links.** An entity affected by a removal
   gets a fresh walk through the final graph. That handles cycles and
   alternative paths without counting paths. An entity is walked at
   most once in a transaction.
4. **Emit the changes.** Each newly reachable pair becomes a
   change of `+1` and each lost pair a change of `-1`. The derived
   attribute, the view and any view that reads them receive only
   those changes.

Where another view reports
[`:stage-deltas`](/re-frame2-dataflow/differential/#stage-deltas), the `:work` entry for
a closure has two counts. `:roots-visited` is the number of entities
examined and `:roots-recomputed` is the number that needed a fresh
walk.

The link `4 → 3` that made the cycle is an addition. Applied with
`d/with`, it shows the first two parts.

```clojure
(def back (d/with network [[:db/add 4 :follows 3]]))

(get-in back [:work :reachable]) ;; => {:roots-visited 4 :roots-recomputed 0}
(get-in back [:changes :reachable]) ;; => {[2 3] 1 [3 3] 1 [4 3] 1 [4 4] 1}
```

Four entities are examined: user 4 and the three that already reached
it. None needs a fresh walk. User 1 gains nothing, because it already
reached user 3.

An added link can leave the closure as it was. A direct link from
user 1 to user 4 adds a fact to `:follows` and no pair to
`:reachable`, because user 1 already reached user 4. The view's result
is then [the same object](/re-frame2-dataflow/views/#result-identity) as before.

```clojure
(def shortcut (d/with network [[:db/add 1 :follows 4]]))

(:changes shortcut) ;; => {:follows {[1 4] 1}}
(identical? (d/view network :reachable)
            (d/view (:db-after shortcut) :reachable))
;; => true
```

A removed link takes a pair away only when no other path remains.
When user 1 unfollows user 2, user 4 is still reached through user 3.

```clojure
(def report (d/with network [[:db/retract 1 :follows 2]]))
(def edited (:db-after report))

(get-in report [:work :reachable]) ;; => {:roots-visited 1 :roots-recomputed 1}
(get-in report [:changes :reachable]) ;; => {[1 2] -1}
(:reachable (d/pull edited '[*] 1)) ;; => #{3 4}
```

Nobody reaches user 1, so user 1 alone is examined, and one walk finds
its set again.

Removing user 1's last link removes its remaining pairs. User 1 then
has no facts at all, stored or derived, so `d/pull` returns `nil`.
`network` still has both links.

```clojure
(def isolated (d/db-with edited [[:db/retract 1 :follows 3]]))

(d/view isolated :reachable) ;; => #{[2 4] [3 4]}
(d/pull isolated '[*] 1) ;; => nil
(d/q others isolated 1) ;; => #{}
(:follows (d/pull network '[*] 1)) ;; => #{2 3}
```

## What a closure costs { #cost }

The closure stores one row for every reachable pair, and the number of
pairs sets its cost. That number can grow much faster than the number
of links. A ring of N entities has N links and N² pairs, because every
entity reaches every entity, itself included.

The pairs are held in the view's result, in the derived attribute's EV
table and reverse index, and in the closure's two maps of who reaches
whom. All of these grow with the number of pairs.

The work of a transaction follows the same measure. An added link
costs a search from its source and from each entity that reaches the
source. A removed link costs a fresh walk from each of those entities,
over everything the entity still reaches. Removing one link from a
ring walks from every entity.

For example, a ring of four entities has four links and sixteen pairs.
Removing one link leaves a chain with six pairs, and all four entities
are walked to establish that.

```clojure
(def ring
  (-> (d/empty-db {:next {:type :ref}})
      (d/db-with [[:db/add 1 :next 2]
                  [:db/add 2 :next 3]
                  [:db/add 3 :next 4]
                  [:db/add 4 :next 1]])
      (d/closure :onward :next)))

(count (d/view ring :onward)) ;; => 16

(def cut (d/with ring [[:db/retract 4 :next 1]]))

(get-in cut [:work :onward]) ;; => {:roots-visited 4 :roots-recomputed 4}
(count (d/view (:db-after cut) :onward)) ;; => 6
```

A closure repays that cost when queries ask about reachability
repeatedly and from many starting points. For an occasional question
from one starting point, a walk over the links in application code may
be the better fit.
[Graph reachability](/re-frame2-dataflow/datascript-benchmarks/#graph-reachability)
times the closure against a recursive DataScript rule on trees and
chains.
