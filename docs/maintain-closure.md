# How a closure is maintained: a search for an added link, a fresh walk for a removed one

A [transitive closure](recursion.md#closure) is the one view that has
no steps. It holds every pair of entities joined by a
path of links, to any depth, and no query can say that. So `d/closure`
is maintained by an algorithm of its own. Like any view it receives
[signed changes](differential.md#signed-changes), here the changed
links of its source attribute, and puts out signed changes: the pairs
that became reachable and the pairs that stopped being so.

The closure is not computed again from all the links. Only the
entities whose reachable set could have changed are examined, and an
added link is treated differently from a removed one. An added link
can only extend a set, so the search carries on from what is already
known. A removed link may or may not have been the last path, so the
set is found again by a walk.

The examples use the four users of
[Transitive closure](recursion.md#closure). An arrow means “follows”,
and `:follows` holds one fact for each arrow.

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
      ;; The closure of :follows, under the name :reachable.
      (d/closure :reachable :follows)))

;; Every pair of users joined by a path of links.
(d/view network :reachable)
;; => #{[1 2] [1 3] [1 4] [2 4] [3 4]}
```

## A transaction is handled in four parts { #how-closure-is-maintained }

A transaction that changes the source attribute updates the closure in
the same transaction. To do this the closure retains three maps: each
entity's direct targets, the set each entity reaches, and the set of
entities that reach each entity. They are part of the database value,
so an earlier database keeps its own.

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

A closure has no steps, so its entry under `:work` in the transaction
report has no
[`:stage-deltas`](differential.md#stage-deltas). It has two counts of
its own. `:roots-visited` is the number of entities examined, and
`:roots-recomputed` is the number that needed a fresh walk.
[`d/explain`](differential.md#explain) has no `:steps` for a closure
either, and names the attribute it follows under `:closure`.

```clojure
(d/explain network :reachable)
;; => {:dependencies #{:follows} :rows 5 :closure :follows}
```

## An added link extends the sets that reach its source { #added-links }

The transaction below adds one link, in which user 4 follows user 3
back. It closes the cycle `3 → 4 → 3`, and it shows the first two
parts.

```clojure
;; User 4 follows user 3 back, which closes a cycle.
(def back (d/with network [[:db/add 4 :follows 3]]))

;; The work of the closure, and the pairs that became reachable.
(get-in back [:work :reachable]) ;; => {:roots-visited 4 :roots-recomputed 0}
(get-in back [:changes :reachable]) ;; => {[2 3] 1 [3 3] 1 [4 3] 1 [4 4] 1}
```

Four entities are examined: user 4 and the three that already reached
it. None needs a fresh walk. User 1 gains nothing, because it already
reached user 3.

An added link can leave the closure as it was. A direct link from
user 1 to user 4 adds a fact to `:follows` and no pair to
`:reachable`, because user 1 already reached user 4. The view's result
is then [the same object](view-transactions.md#result-identity) as before.

```clojure
;; User 1 already reaches user 4, through 2 and through 3.
(def shortcut (d/with network [[:db/add 1 :follows 4]]))

;; Only :follows changed.
(:changes shortcut) ;; => {:follows {[1 4] 1}}
(identical? (d/view network :reachable)
            (d/view (:db-after shortcut) :reachable))
;; => true
```

## A removed link takes a pair away only when no other path remains { #removed-links }

A walk through the final graph finds every pair that still has a path,
whichever link was removed. When user 1 unfollows user 2, user 4 is
still reached through user 3.

```clojure
;; User 1 unfollows user 2.
(def report (d/with network [[:db/retract 1 :follows 2]]))
(def edited (:db-after report))

(get-in report [:work :reachable]) ;; => {:roots-visited 1 :roots-recomputed 1}
;; One pair is lost. [1 4] still has a path through user 3.
(get-in report [:changes :reachable]) ;; => {[1 2] -1}
(d/view edited :reachable) ;; => #{[1 3] [1 4] [2 4] [3 4]}
```

Nobody reaches user 1, so user 1 alone is examined, and one walk finds
its set again.

Removing user 1's last link removes its remaining pairs. User 1 then
has no fact at all, stored or derived, so `d/pull` returns `nil`.
`network`, the earlier database, still has both links and all five
pairs.

```clojure
;; User 1's last link goes.
(def isolated (d/db-with edited [[:db/retract 1 :follows 3]]))

(d/view isolated :reachable) ;; => #{[2 4] [3 4]}
(d/pull isolated '[*] 1) ;; => nil
;; The earlier database still has all five pairs.
(count (d/view network :reachable)) ;; => 5
```

The cost of both cases follows the number of reachable pairs, and
[What a closure costs](recursion.md#cost) gives the measure.
