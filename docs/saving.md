# Loading an initial batch, and saving and restoring a database

The first facts of a database usually arrive together, from a server
or from storage. `d/db-with` loads such a batch by a shorter path than
an ordinary [transaction](transactions.md#transactions) takes, and
gives the same database.

A [snapshot](values.md#save-and-restore) is the plain data that
`d/snapshot` returns. It holds what cannot be computed again: the
schema, the facts and the
[allocation mark](new-entities.md#allocation-mark). `d/restore`
rebuilds a database from those, and the restored database goes on
allocating IDs where the saved one stopped.

The examples use the schema of [Database values](values.md#schema)
and the three employees of the staff table, given as rows with Nora's
row first.

```clojure
(require '[evacol.core :as d])

;; The schema: the three attributes of the staff table and four more.
(def schema
  {:name    {:type :string}
   :email   {:type :string :unique? true}
   :dept    {:type :keyword :index? true}
   :salary  {:type :int}
   :active  {:type :boolean}
   :skill   {:type :keyword :many? true}
   :manager {:type :ref}})

;; The three employees as rows of ID, name, department and salary.
(def rows
  [[103 "Nora" :sales       105000]
   [101 "Maya" :engineering 120000]
   [102 "Bob"  :engineering 95000]])
```

## `d/db-with` loads the first facts attribute by attribute { #load-an-initial-batch }

An ordinary transaction applies its edits in order and then compares
the outcome with the parent database. An empty database has nothing to
compare with. When the database has no facts and the transaction holds
only entity maps and `[:db/add e a v]` edits, `d/db-with` hands the
transaction to the **loader**, which checks and gathers the values of
each attribute and then stores the facts of each attribute once. Such
a transaction is an **initial batch**.

The rules of a transaction still hold, and the input need not be in
entity ID order.

A vector, a list and the lazy result of `map` or `for` all qualify. A
database that already has facts, or a transaction that contains a
retraction, takes the ordinary path. So does every call to `d/with`.

The loader gathers each attribute without regard to the order of the
edits, so it gives up a batch whose result can depend on that order.
The ordinary path then reads the batch, and the result is the one that
the rules of a transaction require. The reference lists
[what makes the loader give up](transaction-reference.md#loader).

For example, `batch` below is a lazy sequence of entity maps followed
by two `:db/add` edits. `d/db-with` loads it into an empty database,
and `d/with` applies it to another by the ordinary path.

```clojure
;; A lazy sequence: an entity map for each row, then two :db/add edits.
(def batch
  (concat
    (for [[id name dept salary] rows]
      {:db/id id :name name :dept dept :salary salary})
    [[:db/add 102 :manager 101]
     [:db/add 103 :manager 102]]))

;; d/db-with gives the batch to the loader. d/with takes the ordinary path.
(def loaded (d/db-with (d/empty-db schema) batch))
(def edited (:db-after (d/with (d/empty-db schema) batch)))

(vec (d/datoms loaded :salary))
;; => [[101 120000] [102 95000] [103 105000]]
(vec (d/datoms loaded :manager)) ;; => [[102 101] [103 102]]
(= (d/snapshot loaded) (d/snapshot edited)) ;; => true
```

The salaries are in entity ID order although the input was not. The
two paths gave databases with equal snapshots.

## A snapshot holds the schema, the facts and the allocation mark { #snapshot }

Three keys of a snapshot hold the contents of the database.

* `:schema` is the schema.
* `:facts` is a map from each attribute of the schema to the vector of
  its `[entity value]` pairs. An attribute with no facts has an empty
  vector.
* `:max-id` is the allocation mark.

The pairs of an attribute are in a vector, in entity ID order,
because that is how its table holds them. `d/snapshot` reads each
table out as it stands, where putting the pairs in a set would hash
every fact of the database.

Under a single-valued attribute an entity has one pair, so the vector
is the same however the database was built. Under a many-valued
attribute the pairs of one entity stand together, in the order in
which the table stores that entity's values. That order depends on
how the values were written.

The mark is saved because it cannot be computed from the facts: the
entity with the highest ID may have been retracted. Everything that
can be computed from the schema, the facts and the mark is left out.

The two other keys are `:format`, which names the layout of the
snapshot, and `:definitions`, which lists the views of the database
and is empty when it has none. A view is a query whose result the
database keeps current. The reference describes
[every key](transaction-reference.md#snapshot-keys).

The smallest example is a database with one attribute and one fact.

```clojure
;; The five keys of a snapshot, for one attribute and one fact.
(d/snapshot (d/db-with (d/empty-db {:salary {:type :int}})
                       [{:db/id 102 :salary 95000}]))
;; => {:format :evacol/v1 :max-id 102 :schema {:salary {:type :int}} :facts {:salary [[102 95000]]} :definitions []}
```

The next snapshots are of `loaded`, of `skilled`, which is `loaded`
with three skills, and of `trimmed`, which is `loaded` without Nora,
the entity with the highest ID.

```clojure
(def snap (d/snapshot loaded))

;; The pairs of an attribute, and the empty vector of :skill.
(get-in snap [:facts :dept])
;; => [[101 :engineering] [102 :engineering] [103 :sales]]
(get-in snap [:facts :skill]) ;; => []

;; Bob gets two skills and Maya one, with Maya's added last.
(def skilled
  (d/db-with loaded [{:db/id 102 :skill [:sql :design]}
                     [:db/add 101 :skill :clojure]]))

(get-in (d/snapshot skilled) [:facts :skill])
;; => [[101 :clojure] [102 :sql] [102 :design]]

;; Nora, the entity with the highest ID, is retracted.
(def trimmed (d/db-with loaded [[:db/retractEntity 103]]))

(get-in (d/snapshot trimmed) [:facts :name]) ;; => [[101 "Maya"] [102 "Bob"]]
(:max-id (d/snapshot trimmed)) ;; => 103
```

In `loaded` nobody has a skill, and `:skill` has its empty vector. In
`skilled` Maya's pair comes before Bob's although her skill was added
last, and Bob's two pairs stand together. The highest ID among the
facts of `trimmed` is `102`, and its mark is still `103`.

## `d/restore` rebuilds the database from a snapshot { #restore }

`d/restore` checks the snapshot, creates an empty database from
`:schema` and loads `:facts` as one
[initial batch](#load-an-initial-batch). Every value is checked
against the schema as in any transaction, and a fact must name real
IDs: a negative number is an error here and not a temporary ID. The
pairs of an attribute may come in any order, so a program can put a
snapshot together itself. The reference lists
[what `d/restore` refuses](transaction-reference.md#messages-restore).

The restored database continues allocating where the saved one
stopped. Its mark is `:max-id`, or the highest ID among the facts if
that is higher.

A snapshot printed with `pr-str` is EDN text, and
`cljs.reader/read-string` reads it back. A value of an `:any`
attribute must itself be readable EDN to survive that journey.

```clojure
(require '[cljs.reader :as reader])

;; The snapshot goes to EDN text and back, and a database is built from it.
(def text (pr-str snap))
(def recovered (d/restore (reader/read-string text)))

(= snap (d/snapshot recovered)) ;; => true
(vec (d/datoms recovered :salary))
;; => [[101 120000] [102 95000] [103 105000]]
;; The two database values are not =, though they hold the same facts.
(= recovered loaded) ;; => false

;; A database restored from trimmed goes on from trimmed's mark of 103.
(def revived (d/restore (d/snapshot trimmed)))

(get-in (d/with revived [{:name "Omar"}]) [:changes :name])
;; => {[104 "Omar"] 1}
```

The restored database has the same facts. Nobody in `loaded` has a
skill, so its snapshot equals the original as it stands. That need
not hold where a many-valued attribute has facts: a restore writes
every value again, and the restored database may store an entity's
values in another order than the saved one did. Its snapshot is then
compared with the original as any two are,
[with each vector as a set](#compare).

The two database values are not `=`, because each has storage of its
own. In `revived`, a new employee is `104` and not `103`, the ID that
Nora had.

A snapshot holds the facts of one database. To keep a history, keep
each database value, or a snapshot of each, that the history needs.

## Two snapshots are compared with each vector of facts as a set { #compare }

`=` does not compare the facts of two databases: two that were each
built by transactions of their own are not equal, though they hold
the same facts. Their snapshots are compared instead. Two databases
hold the same facts when the `:schema` of their snapshots are equal
and each attribute has the same pairs in both.
The order of the values of one entity is not part of the facts, so the
vectors of a many-valued attribute are compared as sets. Where no
many-valued attribute has facts, the snapshots can be compared as they
stand.

For example, `facts-of` below makes a set of every vector. `together`
and `in-turn` give Bob the same two skills, the first in one
transaction and the second in two.

```clojure
;; The facts of a database, with each vector of pairs as a set.
(defn facts-of [db]
  (update-vals (:facts (d/snapshot db)) set))

;; Bob gets two skills in one transaction.
(def together (d/db-with loaded [{:db/id 102 :skill [:sql :design]}]))

;; Bob gets the same two skills in two transactions.
(def in-turn
  (-> loaded
      (d/db-with [[:db/add 102 :skill :sql]])
      (d/db-with [[:db/add 102 :skill :design]])))

;; The two snapshots hold Bob's skills in different orders.
(get-in (d/snapshot together) [:facts :skill]) ;; => [[102 :sql] [102 :design]]
(get-in (d/snapshot in-turn) [:facts :skill]) ;; => [[102 :design] [102 :sql]]
(= (d/snapshot together) (d/snapshot in-turn)) ;; => false
;; As sets, the facts are equal.
(= (facts-of together) (facts-of in-turn)) ;; => true
```

The two tables store Bob's skills in different orders, so the
snapshots differ, and the sets of pairs are equal.

The comparison reads all of the data. Two whole snapshots are equal
only when the allocation marks are equal too, and two databases can
reach the same facts with different marks.
