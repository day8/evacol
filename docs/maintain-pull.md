# How a pulled column is maintained: a map for each entity, and the entities each map read

A view whose `:find` holds a
[pull expression](query-pull.md#pull-in-find) runs its pipeline of
steps unchanged. The clauses and the projection produce rows in which
the pulled column holds an entity ID. A **stage** is a part of a view
that follows the projection, and a view with a
[pulled column](view-pull.md#pulled-columns) has one. It turns each
row of IDs into the row of maps that the view shows, and it is the
only part of the view that knows about maps. A stage is not a step.
The name of [`:stage-deltas`](differential.md#stage-deltas) uses the
word for a step, and that key has no number for a stage.

The stage keeps the map of each entity it has pulled, and which
entities each map read. A changed fact then leads to the maps that
read its entity, and only those are pulled again.

The examples use three employees, of whom Bob reports to Maya. The
view `:cards` holds a card for everyone who has a manager, which is
Bob, and each card shows the name of the manager.

```clojure
(require '[evacol.core :as d])

;; Three employees. Bob reports to Maya.
(def reporting
  (-> (d/empty-db {:name    {:type :string}
                   :salary  {:type :int}
                   :manager {:type :ref}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 120000}
                  {:db/id 102 :name "Bob"  :salary 95000 :manager 101}
                  {:db/id 103 :name "Nora" :salary 105000}])))

;; A card for everyone who has a manager, with the name of the manager.
(def carded
  (d/materialise reporting :cards
    '[:find (pull ?e [:name {:manager [:name]}]) :where [?e :manager _]]))

(d/view carded :cards)
;; => #{[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}]}
```

## The stage keeps a map for each entity and what the map read { #pulled-columns }

For each pull expression the stage keeps three things.

* **The map of each entity** that a row pulls. An entity that stands
  in many rows has one map.
* **The rows that show each entity**, so that a changed map leads to
  the rows to replace.
* **The pulls that read each entity.** A flat pattern reads the pulled
  entity alone, and keeps nothing here. A pattern that
  [follows a reference](pull-references.md#nested) also reads the entities it
  reached, at any depth, and each of those leads back to the pulled
  entities whose maps read it. The entities that one pull read are the
  entities inside its map, since every map holds `:db/id`.

[`d/explain`](differential.md#explain) reports the stage under
`:pulls`, with one map for each pull expression. `:entities` is the
number of entities the stage holds a map for, and `:entities-read` is
the number of entities that those maps read. Bob's map is the one map
of `:cards`, and it read two entities, Bob and Maya.

```clojure
;; What the stage keeps, with one map for each pull expression.
(:pulls (d/explain carded :cards))
;; => [{:variable ?e :pattern [:name {:manager [:name]}] :entities 1 :entities-read 2}]
```

## A transaction pulls again the maps that read a changed entity { #pull-stage }

A transaction reaches the stage as two inputs: the rows of IDs that
entered and left the projection, and the changed facts. The stage does
five things with them, in this order.

1. A row that left takes its row of maps out of the result.
2. Each changed fact names the entities whose maps may have changed.
   A fact `[e a v]` of an attribute that the pattern reads forwards
   was read by the pulls that read `e`. A fact of an attribute that
   the pattern reads backwards was read by the pulls that read `v`.
   The stage looks both up among the pulls that read each entity.
3. Those entities, and the entities of rows that entered, are pulled
   again in [one batch](pull-many.md#nested-batches). A new map that equals
   the old one is dropped and the old object is kept.
4. Each row that shows a map which did change is replaced: the old row
   leaves and the new one enters.
5. A row that entered is added with its maps, and an entity that no
   row shows any more is forgotten.

A row that leaves is not pulled. Its entity is forgotten with the row,
unless another row still shows it.

The two transactions below show the second of the five. A new salary
for Maya changes a fact of an attribute that neither the clause nor
the pattern names, so the view is
[not advanced](maintain-sources.md#views-on-views) at all. A new name
for her finds Bob's map through the entities it read.

```clojure
;; A new salary for Maya. Neither the clause nor the pattern names :salary.
(:work (d/with carded [{:db/id 101 :salary 125000}])) ;; => {}

;; A new name for Maya, which Bob's map read.
(def new-name (d/with carded [{:db/id 101 :name "Maya R."}]))

(get-in new-name [:work :cards])
;; => {:stage-deltas [0] :output-count 2 :entities-pulled 1}
;; The row with the old map leaves, and the row with the new map enters.
(get-in new-name [:view-changes :cards])
;; => {[{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}] -1 [{:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya R."}}] 1}
```

The entry under `:work` has three keys. `:stage-deltas` has one
number, for the one step of the clause, and none for the stage. It is
`[0]` because no row of IDs changed: the clause reads `:manager` and
nobody's manager changed. `:output-count` counts the rows of maps that
entered and left. `:entities-pulled`, which only a view with a pulled
column reports, is the number of entities whose map the stage pulled
in this transaction: here Bob, whose map holds Maya's name.

## The work of the stage follows the change, not the view { #pull-cost }

A transaction costs one lookup for each changed fact of an attribute
the pattern reads, one pull for each entity whose map read a changed
entity, and one replaced row for each row that shows a changed map. A
view of ten thousand cards in which one name changes pulls the cards
that show that name. Renaming someone who is the manager in a
thousand cards pulls a thousand maps, since each of them did change.

## A wildcard and a reverse reference read more than their attributes { #wildcard-and-reverse }

Two kinds of pattern make every attribute of the database a source of
the view, so that a change to any attribute advances it. They differ
in what they then pull.

* **`*` reads every attribute.** The view pulls again the maps that
  read the changed entity, whatever the attribute. A map that comes
  out equal is dropped, and the result keeps its identity.
* **A [reverse reference](pull-references.md#reverse) depends on whether an
  entity exists.** `d/pull` shows the references to an entity only
  when the entity has a fact of its own. So the first fact of an
  entity, or the retraction of its last, can change a map whatever
  the attribute of that fact. For a changed fact of an attribute that
  the pattern does not name, the stage asks whether a map read the
  fact's entity and, if one did, whether the entity had a fact before
  the transaction and has one after it. That is at most three lookups
  for the fact. It pulls only when the answer changed, so an edit to
  an unrelated attribute of a team's member pulls nothing. A change to
  an attribute that the pattern names costs what it costs any pattern.

## A view with a pulled column is advanced last { #pull-order }

A view with a pulled column is the exception to
[the order in which views are advanced](maintain-sources.md#views-on-views).
It is advanced after every other view of the transaction, so that a
map which shows a [derived attribute](derive.md) reads its final
value.
[A snapshot lists the views in this order](view-reference.md#update-order),
and the example there registers a view with a pulled column first and
finds it last.

When a derived attribute is registered or dropped later, no
transaction reports the facts that arrive or go. The views whose
pattern holds `*` or a reverse reference then pull every map again:
`*` names one more attribute or one fewer, and an entity whose only
facts were of that attribute comes into existence or goes out of it.
