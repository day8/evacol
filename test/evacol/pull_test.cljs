(ns evacol.pull-test
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]
            [evacol.pull]))

(defn- fails-with? [message f]
  (try (f) false
       (catch cljs.core/ExceptionInfo e (= message (ex-message e)))))

(def ^:private schema
  {:name {:type :string}
   :salary {:type :int :block-size 2}
   :tags {:type :keyword :many? true}
   :boss {:type :ref}
   :mentor {:type :ref}
   :follows {:type :ref :many? true :block-size 2}})

;; 4 reports to 3, 3 to 2 and 2 to 1. Entity 5 has a boss with no facts.
(def ^:private staff
  [{:db/id 1 :name "Ada" :salary 95 :tags [:east] :follows [2 3]}
   {:db/id 2 :name "Grace" :salary 100 :boss 1 :mentor 1 :follows [1]}
   {:db/id 3 :name "Mary" :salary 120 :boss 2 :follows [1 2 4 77]}
   {:db/id 4 :name "Joan" :boss 3 :mentor 2}
   {:db/id 5 :name "Lone" :boss 99}])

(defn- db [] (d/db-with (d/empty-db schema) staff))

;; Independent oracle. It reads each entity with the wildcard alone and
;; follows the references itself. A query finds who refers to an entity.
(defn- referrers [db k e]
  (let [a (keyword (namespace k) (subs (name k) 1))]
    (not-empty (into #{} (map first)
                     (d/q [:find '?e :in '$ '?v :where ['?e a '?v]] db e)))))

;; A recursive key applies the whole pattern again, unless the target is
;; already above it on the path or the key's depth is used up.
(defn- oracle
  ([db pattern e] (oracle db pattern e #{} {}))
  ([db pattern e above depths]
   (when-some [whole (d/pull db '[*] e)]
     (let [above (conj above e)
           target (fn [k sub id]
                    (or (cond
                          (vector? sub) (oracle db sub id)
                          (above id) nil
                          (= '... sub) (oracle db pattern id above depths)
                          (pos? (depths k sub))
                          (oracle db pattern id above (assoc depths k (dec (depths k sub)))))
                        {:db/id id}))
           value #(if (= "_" (subs (name %) 0 1)) (referrers db % e) (get whole %))
           plain (filter keyword? pattern)]
       (reduce (fn [m [k sub]]
                 (let [v (value k)]
                   (cond
                     (nil? v) m
                     (set? v) (assoc m k (into #{} (map #(target k sub %)) v))
                     :else (assoc m k (target k sub v)))))
               (reduce (fn [m k] (if-some [v (value k)] (assoc m k v) m))
                       (if (some #{'*} pattern) whole {:db/id e})
                       (remove #{:db/id} plain))
               (mapcat seq (filter map? pattern)))))))

(deftest a-map-replaces-a-reference-with-its-entity
  (let [a (db)]
    (is (= {:db/id 2 :name "Grace" :boss {:db/id 1 :name "Ada"}}
           (d/pull a [:name {:boss [:name]}] 2)))
    (is (= {:db/id 4 :boss {:db/id 3 :salary 120 :boss {:db/id 2 :boss {:db/id 1 :name "Ada"}}}}
           (d/pull a [{:boss [:salary {:boss [{:boss [:name :boss]}]}]}] 4)))
    ;; Two references in one map, and the same reference listed plainly.
    (is (= {:db/id 4 :boss {:db/id 3} :mentor {:db/id 2 :salary 100}}
           (d/pull a [{:boss [] :mentor [:salary]} :boss] 4)))
    ;; Ada has no boss, so the key is left out as any missing attribute is.
    (is (= {:db/id 1 :name "Ada"} (d/pull a [:name {:boss [:name]}] 1)))
    (is (= {:db/id 1} (d/pull a [{}] 1)))
    (is (nil? (d/pull a [:name {:boss [:name]}] 99)))))

(deftest a-map-decides-over-a-plain-entry-for-the-same-key
  (let [a (db)
        grace {:db/id 2 :boss {:db/id 1 :name "Ada"} :_boss #{{:db/id 3 :name "Mary"}}}]
    (is (= grace
           (d/pull a [:boss :_boss {:boss [:name] :_boss [:name]}] 2)
           (d/pull a [{:boss [:name] :_boss [:name]} :_boss :boss] 2)
           (d/pull a [{:_boss [:name]} :_boss :boss {:boss [:name]}] 2)))
    ;; The later of two maps decides between them.
    (is (= {:db/id 2 :boss {:db/id 1 :salary 95}}
           (d/pull a [{:boss [:name]} {:boss [:salary]}] 2)))
    (is (= {:db/id 4 :boss {:db/id 3 :boss {:db/id 2 :boss {:db/id 1}}}}
           (d/pull a '[{:boss [:name]} {:boss ...}] 4)))
    (is (= {:db/id 4 :boss {:db/id 3 :name "Mary"}}
           (d/pull a '[{:boss ...} {:boss [:name]}] 4)))))

(deftest one-map-serves-every-reference-to-the-same-entity
  (let [a (d/db-with (db) [[:db/add 4 :boss 2] [:db/add 5 :boss 2]])
        [mary joan lone again] (d/pull-many a [:name {:boss [:name {:boss [:name]}]}] [3 4 5 3])
        chains (d/pull-many a '[:name {:boss ...}] [3 4 5])]
    (is (= {:db/id 2 :name "Grace" :boss {:db/id 1 :name "Ada"}}
           (:boss mary) (:boss joan) (:boss lone) (:boss again)))
    (is (identical? (:boss mary) (:boss joan)))
    (is (identical? (:boss mary) (:boss lone)))
    (is (= [{:db/id 3 :name "Mary"} {:db/id 4 :name "Joan"} {:db/id 5 :name "Lone"}]
           (mapv #(dissoc % :boss) chains)))
    (is (apply identical? (map :boss chains)))))

(deftest a-set-of-maps-of-any-size-is-an-ordinary-set
  ;; Entity 1 refers to n others and each of them refers back to it.
  (doseq [n [1 2 7 8 9 10 33 100]]
    (let [others (range 2 (+ 2 n))
          a (d/db-with (d/empty-db schema)
                       (into [{:db/id 1 :name "hub" :follows (vec others)}]
                             (map #(hash-map :db/id % :name (str "n" %) :boss 1))
                             others))
          maps (into #{} (map #(hash-map :db/id % :name (str "n" %))) others)
          expect (fn [k v]
                   (is (= maps v) [n k])
                   (is (set? v) [n k])
                   (is (= n (count v)) [n k])
                   (is (= (hash maps) (hash v)) [n k])
                   (is (every? #(contains? v %) maps) [n k])
                   (is (not (contains? v {:db/id 2})) [n k])
                   (is (= maps (conj v (first maps)) (into #{} v)) [n k])
                   (is (= (disj maps (first maps)) (disj v (first maps))) [n k]))]
      (expect :follows (:follows (d/pull a [{:follows [:name]}] 1)))
      (expect :_boss (:_boss (d/pull a [{:_boss [:name]}] 1)))
      (expect :depth (:follows (d/pull a '[:name {:follows 1}] 1)))
      (expect :back (:_boss (d/pull a '[:name {:_boss ...}] 1)))
      (is (= (set others) (:_boss (d/pull a [:_boss] 1)))))))

(deftest a-target-with-no-facts-keeps-its-id
  (let [a (db)]
    (is (= {:db/id 5 :boss {:db/id 99}} (d/pull a [{:boss [:name]}] 5)))
    (is (= {:db/id 5 :boss {:db/id 99}} (d/pull a [{:boss '[*]}] 5)))
    (is (= #{{:db/id 1 :name "Ada"} {:db/id 2 :name "Grace"}
             {:db/id 4 :name "Joan"} {:db/id 77}}
           (:follows (d/pull a [{:follows [:name]}] 3))))))

(deftest a-many-valued-reference-is-a-set-of-maps
  (let [a (db)
        ada (d/pull a [:name {:follows [:name {:follows [:salary]}]}] 1)]
    (is (= {:db/id 1 :name "Ada"
            :follows #{{:db/id 2 :name "Grace" :follows #{{:db/id 1 :salary 95}}}
                       {:db/id 3 :name "Mary"
                        :follows #{{:db/id 1 :salary 95} {:db/id 2 :salary 100}
                                   {:db/id 4} {:db/id 77}}}}}
           ada))
    (is (set? (:follows ada)))
    (is (= {:db/id 2 :follows #{{:db/id 1 :tags #{:east}}}}
           (d/pull a [{:follows [:tags]}] 2)))
    ;; A set of one map, as a single plain value is a set of one.
    (is (= #{{:db/id 1}} (:follows (d/pull a [{:follows []}] 2))))))

(deftest the-wildcard-mixes-with-other-entries
  (let [a (db)
        whole (d/pull a '[*] 3)]
    (is (= {:db/id 3 :name "Mary" :salary 120 :boss 2 :follows #{1 2 4 77}} whole))
    (is (= whole (d/pull a '[* :name] 3) (d/pull a '[:db/id * *] 3)))
    (is (= (assoc whole :boss {:db/id 2 :name "Grace"})
           (d/pull a '[* {:boss [:name]}] 3)
           (d/pull a '[{:boss [:name]} *] 3)))
    (is (= {:db/id 4 :boss {:db/id 3 :name "Mary" :salary 120 :boss 2 :follows #{1 2 4 77}}}
           (d/pull a '[{:boss [*]}] 4)))
    (is (= {:db/id 4 :boss (assoc whole :boss {:db/id 2 :name "Grace" :salary 100
                                               :boss 1 :mentor 1 :follows #{1}})}
           (d/pull a '[{:boss [* {:boss [*]}]}] 4)))
    (is (nil? (d/pull a '[* {:boss [:name]}] 99)))))

(deftest every-level-is-checked-before-an-id-is-read
  (let [a (db)
        unknown "Unknown attribute"
        not-ref "A nested pull needs a reference attribute"
        not-pattern "A map in a pull needs a pattern, ... or a depth"]
    (doseq [[message pattern] [[unknown [{:missing [:name]}]]
                               [unknown [{:boss [:missing]}]]
                               [unknown [:name {:boss [{:boss [:name :missing]}]}]]
                               [unknown '[* :missing]]
                               [unknown [{:boss ['? :name]}]]
                               [unknown [:name "boss"]]
                               [unknown [[:boss]]]
                               [not-ref [{:name [:name]}]]
                               [not-ref [{:tags []}]]
                               [not-ref [{:boss [{:salary []}]}]]
                               [not-pattern [{:boss :name}]]
                               [not-pattern [{:boss {:boss [:name]}}]]
                               [not-pattern [{:boss '(:name)}]]
                               [not-pattern [{:boss nil}]]
                               [not-pattern [{:boss 0}]]
                               [not-pattern [{:boss -1}]]
                               [not-pattern [{:boss 1.5}]]
                               [not-pattern [{:boss "..."}]]
                               [not-pattern '[{:boss ..}]]
                               [not-pattern '[{:follows [{:_boss *}]}]]
                               [unknown '[:name ...]]
                               [unknown [:name 2]]
                               [not-ref '[{:name ...}]]
                               [unknown '[{:boss [{:missing ...}]}]]]]
      ;; Entity 1 has no boss and entity 99 has no facts. Neither saves a
      ;; bad pattern, and nor does an empty request.
      (doseq [id [4 1 99]]
        (is (fails-with? message #(d/pull a pattern id)) (pr-str pattern)))
      (is (fails-with? message #(d/pull-many a pattern [])) (pr-str pattern))
      (is (fails-with? message #(d/pull-many a pattern [4 99])) (pr-str pattern)))
    (is (fails-with? "Entity IDs must be positive uint32 integers"
                     #(d/pull a [{:boss [:name]}] 0)))
    (is (fails-with? "Entity IDs must be positive uint32 integers"
                     #(d/pull-many a [{:boss [:name]}] [1 4294967296])))
    ;; Every ID is checked before the first is read, whatever the pattern.
    (doseq [pattern ['[:name {:boss [:name]}] '[{:boss ...}] '[{:_boss 2}] '[* {:follows [*]}]]
            id [0 -1 1.5 4294967296 "1" nil :a]]
      (is (fails-with? "Entity IDs must be positive uint32 integers"
                       #(d/pull a pattern id))
          [pattern id])
      (is (fails-with? "Entity IDs must be positive uint32 integers"
                       #(d/pull-many a pattern [1 2 id]))
          [pattern id]))))

(deftest a-sequence-in-a-pattern-is-refused-and-none-of-it-is-read
  ;; A sequence need not end, so a pattern that holds one is refused before
  ;; it is hashed or looked up. These count how far they are read, and
  ;; throw where an endless one would hang.
  (let [read (volatile! 0)
        endless #(map (fn [i] (when (< 1000 (vswap! read inc)) (throw (js/Error. "read past 1,000"))) i)
                      (range))
        ;; More attributes than an array map holds, so that a lookup hashes its key.
        wide (d/db-with (d/empty-db (into schema (map (fn [i] [(keyword (str "extra" i)) {:type :int}]))
                                          (range 8)))
                        staff)
        unknown "Unknown attribute"
        needs "A map in a pull needs a pattern, ... or a depth"]
    (doseq [db [(db) wide]
            [message pattern] [[unknown [(endless)]]
                               [unknown [:name (endless)]]
                               [unknown [{:boss [(endless)]}]]
                               [unknown [{(endless) [:name]}]]
                               [needs [{:boss (endless)}]]
                               [needs [:name {:boss [:name {:mentor (endless)}]}]]]]
      (is (fails-with? message #(d/pull db pattern 2)))
      (is (fails-with? message #(d/pull-many db pattern [1 2]))))
    (is (zero? @read))
    ;; A query copies a computed form, with a bound, and refuses an argument
    ;; that is not plain data, before a pattern in either reaches the pull.
    (let [q [:find (list 'pull '?e [:name (range)]) :where '[?e :name _]]]
      (is (fails-with? "Invalid computed query form" #(d/q q wide)))
      (is (fails-with? "Invalid computed query form" #(d/materialise wide :v q)))
      (is (fails-with? "Queries and inputs must use immutable finite values"
                       #(d/q '[:find (pull ?e ?p) :in $ ?p :where [?e :name _]] wide [(range)]))))))

(deftest an-underscore-reads-a-reference-backwards
  (let [a (db)]
    (is (= {:db/id 1 :name "Ada" :_boss #{2}} (d/pull a [:name :_boss] 1)))
    (is (= {:db/id 2 :_boss #{{:db/id 3 :name "Mary"}}} (d/pull a [{:_boss [:name]}] 2)))
    ;; Two entities have Grace as mentor or boss, one through each attribute.
    (is (= {:db/id 2 :_mentor #{4} :_boss #{3}} (d/pull a [:_mentor :_boss] 2)))
    ;; A many-valued reference is read backwards in the same way.
    (is (= {:db/id 1 :_follows #{{:db/id 2 :name "Grace"} {:db/id 3 :name "Mary"}}}
           (d/pull a [{:_follows [:name]}] 1)))
    ;; Nobody refers to entity 5, so both keys are left out.
    (is (= {:db/id 5 :name "Lone"} (d/pull a [:name :_boss {:_follows [:name]}] 5)))
    ;; Entities 99 and 77 are referred to and have no facts of their own.
    (is (nil? (d/pull a [:_boss] 99)))
    (is (nil? (d/pull a [{:_follows [:name]}] 77)))
    ;; The wildcard covers the entity's own attributes alone.
    (is (= (d/pull a '[*] 1) (dissoc (d/pull a '[* :_boss] 1) :_boss)))
    (is (= #{2} (:_boss (d/pull a '[* :_boss] 1))))
    ;; Forwards and back again: Mary's boss with everyone who reports to him.
    (is (= {:db/id 3 :boss {:db/id 2 :name "Grace" :_boss #{{:db/id 3 :name "Mary"}}}}
           (d/pull a [{:boss [:name {:_boss [:name]}]}] 3)))
    (is (= [{:db/id 1 :_boss #{2}} nil {:db/id 4} {:db/id 1 :_boss #{2}}]
           (d/pull-many a [:_boss] [1 99 4 1])))))

(deftest a-reverse-entry-follows-the-current-facts
  (let [a (db)
        b (d/db-with a [[:db/add 4 :boss 1] [:db/retract 2 :boss 1] [:db/add 5 :follows 1]])
        c (d/db-with b [[:db/retractEntity 4]])]
    (is (= #{2} (:_boss (d/pull a [:_boss] 1))))
    (is (= #{4} (:_boss (d/pull b [:_boss] 1))))
    (is (= {:db/id 1} (d/pull c [:_boss] 1)))
    (is (= #{2 3 5} (:_follows (d/pull b [:_follows] 1))))
    (is (= #{2 3} (:_follows (d/pull a [:_follows] 1))))))

(deftest reverse-names-resolve-against-the-schema
  (let [a (d/db-with (d/empty-db {:_x {:type :int} :x {:type :ref}
                                  :org/parent {:type :ref} :label {:type :string}})
                     [{:db/id 1 :_x 7 :label "root"} {:db/id 2 :x 1 :org/parent 1}
                      {:db/id 3 :org/parent 1}])]
    ;; A declared attribute keeps its name, underscore and all.
    (is (= {:db/id 1 :_x 7} (d/pull a [:_x] 1)))
    (is (= {:db/id 1 :org/_parent #{2 3}} (d/pull a [:org/_parent] 1)))
    (is (= {:db/id 1 :org/_parent #{{:db/id 2 :x 1} {:db/id 3}}}
           (d/pull a [{:org/_parent [:x]}] 1)))
    (doseq [[message pattern] [["A reverse pull needs a reference attribute" [:_label]]
                               ["A reverse pull needs a reference attribute" [{:_label [:x]}]]
                               ["A nested pull needs a reference attribute" [{:_x [:label]}]]
                               ["Unknown attribute" [:_missing]]
                               ["Unknown attribute" [{:_missing []}]]
                               ["A reverse pull needs a reference attribute" [:__x]]
                               ["Unknown attribute" [:parent]]
                               ["Unknown attribute" [{:org/_parent [:_label2]}]]]
            id [1 2 99]]
      (is (fails-with? message #(d/pull a pattern id)) (pr-str pattern))
      (is (fails-with? message #(d/pull-many a pattern [])) (pr-str pattern)))))

(deftest three-dots-apply-the-pattern-again
  (let [a (db)
        chain {:db/id 4 :name "Joan"
               :boss {:db/id 3 :name "Mary"
                      :boss {:db/id 2 :name "Grace" :boss {:db/id 1 :name "Ada"}}}}]
    (is (= chain (d/pull a '[:name {:boss ...}] 4)))
    (is (= (:boss chain) (d/pull a '[:name {:boss ...}] 3)))
    (is (= {:db/id 1 :name "Ada"} (d/pull a '[:name {:boss ...}] 1)))
    ;; Backwards the same pattern returns the tree below Ada.
    (is (= {:db/id 1 :_boss #{{:db/id 2 :_boss #{{:db/id 3 :_boss #{{:db/id 4}}}}}}}
           (d/pull a '[{:_boss ...}] 1)))
    ;; The repeated pattern is the one that holds the map, not the outer one.
    (is (= {:db/id 4 :salary nil :boss (:boss chain)}
           (assoc (d/pull a '[:salary {:boss [:name {:boss ...}]}] 4) :salary nil)))
    (is (= {:db/id 5 :name "Lone" :boss {:db/id 99}} (d/pull a '[:name {:boss ...}] 5)))
    (is (= [chain nil (:boss chain) chain] (d/pull-many a '[:name {:boss ...}] [4 99 3 4])))))

(deftest a-depth-limits-the-levels
  (let [a (db)]
    (is (= {:db/id 4 :name "Joan" :boss {:db/id 3 :name "Mary" :boss {:db/id 2}}}
           (d/pull a [:name {:boss 1}] 4)))
    (is (= {:db/id 4 :name "Joan"
            :boss {:db/id 3 :name "Mary" :boss {:db/id 2 :name "Grace" :boss {:db/id 1}}}}
           (d/pull a [:name {:boss 2}] 4)))
    ;; The chain ends before the depth does.
    (is (= (d/pull a '[:name {:boss ...}] 4) (d/pull a [:name {:boss 3}] 4)
           (d/pull a [:name {:boss 40}] 4)))
    ;; One level of a many-valued reference, with the next level as IDs.
    (is (= {:db/id 2 :follows #{{:db/id 1 :follows #{{:db/id 2} {:db/id 3}}}}}
           (d/pull a [{:follows 1}] 2)))
    ;; Each key counts its own levels along the path.
    (is (= {:db/id 4 :boss {:db/id 3 :boss {:db/id 2 :boss {:db/id 1} :mentor {:db/id 1}}}
            :mentor {:db/id 2 :boss {:db/id 1} :mentor {:db/id 1}}}
           (d/pull a '[{:boss ... :mentor 1}] 4)))))

(deftest recursion-stops-at-an-entity-already-on-the-path
  (let [a (d/db-with (db) [[:db/add 1 :boss 4] {:db/id 6 :name "Loop" :boss 6}])]
    (is (= {:db/id 6 :name "Loop" :boss {:db/id 6}} (d/pull a '[:name {:boss ...}] 6)))
    (is (= {:db/id 4 :boss {:db/id 3 :boss {:db/id 2 :boss {:db/id 1 :boss {:db/id 4}}}}}
           (d/pull a '[{:boss ...}] 4)))
    (is (= {:db/id 2 :boss {:db/id 1 :boss {:db/id 4 :boss {:db/id 3 :boss {:db/id 2}}}}}
           (d/pull a '[{:boss ...}] 2)))
    ;; Grace is expanded under Ada and again under Mary. Each path stops
    ;; where it would return to an entity above it.
    (is (= {:db/id 1 :name "Ada"
            :follows #{{:db/id 2 :name "Grace" :follows #{{:db/id 1}}}
                       {:db/id 3 :name "Mary"
                        :follows #{{:db/id 1} {:db/id 4 :name "Joan"} {:db/id 77}
                                   {:db/id 2 :name "Grace" :follows #{{:db/id 1}}}}}}}
           (d/pull a '[:name {:follows ...}] 1)))
    ;; A depth is counted even when the path is a cycle.
    (is (= {:db/id 6 :boss {:db/id 6}} (d/pull a [{:boss 5}] 6)))
    ;; An inner pattern starts a path of its own.
    (is (= {:db/id 2 :boss {:db/id 1 :boss {:db/id 4 :boss {:db/id 3 :boss {:db/id 2 :boss {:db/id 1}}}}}}
           (d/pull a '[{:boss [{:boss ...}]}] 2)))))

(def ^:private patterns
  '[[{:boss [:name]}]
    [:name {:boss ...}]
    [:name {:follows ...}]
    [* {:_boss ... :mentor 1}]
    [{:follows 2 :boss [:name {:_follows 1}]}]
    [:name {:follows [{:boss ... :_follows ...}]} {:_follows 3}]
    [:name :_boss :_follows]
    [{:_boss [:name {:_boss [:name :_mentor]}]}]
    [* :_mentor {:_follows [* {:boss [:_boss]}] :boss [{:_follows []}]}]
    [:name {:boss [:name :salary {:boss [:name]}]}]
    [:name :tags {:follows [:name {:boss [:name]}]}]
    [* {:follows [* {:follows [:db/id]}] :mentor []}]
    [{:boss [*]} {:mentor [:name]} :salary]
    [{:follows [{:follows [{:follows [{:follows [:name]}]}]}]}]])

(deftest nested-pulls-agree-with-flat-pulls-that-follow-references-by-hand
  (let [a (db)
        b (d/db-with a [[:db/retract 3 :follows 2] [:db/add 4 :follows 4]
                        [:db/retractEntity 1] [:db/add 77 :name "New"]])]
    (doseq [snap [a b a]
            pattern patterns
            id [1 2 3 4 5 77 99]]
      (is (= (oracle snap pattern id) (d/pull snap pattern id)) (pr-str pattern id)))
    (doseq [snap [a b]
            pattern patterns
            ids [[] [1 2 3 4 5] [5 4 3 3 99 1 77] (take 300 (cycle [3 99 1 4]))]]
      (is (= (mapv #(oracle snap pattern %) ids) (d/pull-many snap pattern ids))
          (pr-str pattern ids)))))

(deftest a-depth-is-counted-along-each-path
  ;; Entity 2 is reached twice: straight from 1, with one level of
  ;; :follows left, and through 3, with none.
  (let [a (d/db-with (d/empty-db schema)
                     [{:db/id 1 :name "n1" :boss 2 :follows [3]}
                      {:db/id 2 :name "n2" :follows [5]}
                      {:db/id 3 :name "n3" :boss 2}
                      {:db/id 5 :name "n5"}])
        pattern '[:name {:boss ... :follows 1}]
        expected {:db/id 1 :name "n1"
                  :boss {:db/id 2 :name "n2" :follows #{{:db/id 5 :name "n5"}}}
                  :follows #{{:db/id 3 :name "n3"
                              :boss {:db/id 2 :name "n2" :follows #{{:db/id 5}}}}}}]
    (is (= expected (oracle a pattern 1)))
    (is (= expected (d/pull a pattern 1)))
    (is (= [expected (oracle a pattern 3) expected] (d/pull-many a pattern [1 3 1])))
    (is (= (oracle a '[:name {:follows 1 :boss ...}] 1) (d/pull a '[:name {:follows 1 :boss ...}] 1)))))

(deftest small-graphs-with-cycles-agree-with-the-oracle
  ;; Seven entities whose references are drawn by a fixed sequence. Most
  ;; of these graphs have cycles and entities reached along several paths.
  (let [patterns '[[:name {:boss ...}]
                   [:name {:follows ...}]
                   [{:boss ... :follows ...}]
                   [:name {:boss ... :follows 1}]
                   [:name {:boss 2 :follows 1 :_mentor ...}]
                   [{:_boss ... :_follows 2}]
                   [:name {:follows 3}]
                   [* {:mentor ... :_boss 1 :follows [:name {:boss ...}]}]
                   [{:follows [{:follows ... :boss 1}] :_follows ...}]]]
    (doseq [seed [1 2 3 4 5 6]]
      (let [state (atom seed)
            draw (fn [n] (mod (swap! state #(mod (+ 12345 (* 1103515245 %)) 2147483648)) n))
            people (vec (for [e (range 1 8)]
                          (cond-> {:db/id e :name (str "n" e)}
                            (pos? (draw 4)) (assoc :boss (inc (draw 8)))
                            (zero? (draw 3)) (assoc :mentor (inc (draw 7)))
                            (pos? (draw 3)) (assoc :follows (vec (distinct [(inc (draw 7)) (inc (draw 7))]))))))
            a (d/db-with (d/empty-db schema) people)
            ids (vec (range 1 9))]
        (doseq [pattern patterns]
          (let [expected (mapv #(oracle a pattern %) ids)]
            (is (= expected (d/pull-many a pattern ids)) (pr-str seed pattern))
            (is (= (vec (rseq expected)) (d/pull-many a pattern (vec (rseq ids)))) (pr-str seed pattern))
            (is (= expected (mapv #(d/pull a pattern %) ids)) (pr-str seed pattern))))))))

(deftest a-compiled-pattern-serves-its-own-schema-only
  (let [a (db)
        other (d/db-with (d/empty-db {:name {:type :string} :_boss {:type :string}
                                      :boss {:type :string}})
                         [{:db/id 2 :name "Else" :_boss "itself" :boss "text"}])
        pattern [:name :_boss]
        nested [:name {:boss [:name]}]]
    (dotimes [_ 2]
      (is (= {:db/id 2 :name "Grace" :_boss #{3}} (d/pull a pattern 2)))
      (is (= {:db/id 2 :name "Else" :_boss "itself"} (d/pull other pattern 2)))
      (is (= {:db/id 2 :name "Grace" :boss {:db/id 1 :name "Ada"}} (d/pull a nested 2)))
      (is (fails-with? "A nested pull needs a reference attribute" #(d/pull other nested 2)))
      (is (fails-with? "A nested pull needs a reference attribute" #(d/pull-many other nested []))))
    ;; A list equals a vector of the same entries and is still no pattern.
    (is (= [:name {:boss [:name]}] [:name {:boss (list :name)}]))
    (is (fails-with? "A map in a pull needs a pattern, ... or a depth"
                     #(d/pull a [:name {:boss (list :name)}] 2)))
    (is (fails-with? "A map in a pull needs a pattern, ... or a depth"
                     #(d/pull-many a [:name {:boss (list :name)}] [2])))
    (is (fails-with? "Pull expects an attribute vector"
                     #(d/pull a (list :name {:boss [:name]}) 2)))
    ;; No new attribute gives the same pattern a new meaning. One that goes does.
    (is (fails-with? "A derived attribute cannot have the name of a reverse reference"
                     #(d/closure a :_boss :boss)))
    (let [own '[:find ?e ?b :where [?e :name _] [(+ ?e 0) ?b]]
          both (-> (d/empty-db {:name {:type :string}})
                   (d/derive :_boss {:type :ref} own) (d/derive :boss {:type :ref} own)
                   (d/db-with [{:db/id 7 :name "Ada"}]))]
      (is (= {:db/id 7 :name "Ada" :_boss 7} (d/pull both pattern 7)))
      (is (= {:db/id 7 :name "Ada" :_boss #{7}} (d/pull (d/drop-view both :_boss) pattern 7))))))

(deftest a-sorted-map-is-not-asked-for-the-keys-of-a-compiled-pattern
  ;; A compiled pattern is found again by its hash and then compared with
  ;; the new one. A whole number is its own hash, so a map keyed by the
  ;; hash of :boss has the hash of a map keyed by :boss. When that map is
  ;; sorted it cannot compare a keyword with its number, so it must not be
  ;; asked whether it holds :boss.
  (let [a (db)
        kept [:name {:boss [:name]}]
        twin [:name (sorted-map (hash :boss) [:name])]
        want {:db/id 2 :name "Grace" :boss {:db/id 1 :name "Ada"}}]
    (is (== (hash kept) (hash twin)))
    (is (= want (d/pull a kept 2)))
    (is (fails-with? "Unknown attribute" #(d/pull a twin 2)))
    (is (fails-with? "Unknown attribute" #(d/pull-many a twin [2])))
    ;; A query takes no sorted map anywhere in its text, and says so before
    ;; it reads the pattern.
    (is (fails-with? "Queries and inputs must use immutable finite values"
                     #(d/q [:find (list 'pull '?e twin) :where ['?e :name '_]] a)))
    ;; This one equals the kept pattern and can be asked for :boss. Were it
    ;; compared with the kept pattern, it would be given the kept levels.
    (testing "a sorted map of attributes is no pattern, before and after the map it equals"
      (let [sorted [:name (sorted-map :boss [:name])]]
        (is (= kept sorted))
        (is (== (hash kept) (hash sorted)))
        (is (= want (d/pull a kept 2)))
        (is (fails-with? "Unknown attribute" #(d/pull a sorted 2)))
        (is (fails-with? "Unknown attribute" #(d/pull-many a [:name (sorted-map :boss [:name])] [2])))
        (is (= want (d/pull a kept 2)))))))

(deftest a-derived-reference-can-be-followed
  (let [a (d/closure (db) :above :boss)]
    (is (= {:db/id 4 :name "Joan"
            :above #{{:db/id 3 :name "Mary"} {:db/id 2 :name "Grace"} {:db/id 1 :name "Ada"}}}
           (d/pull a [:name {:above [:name]}] 4)))
    (is (= (oracle a '[* {:above [:name {:above [:name]}]}] 4)
           (d/pull a '[* {:above [:name {:above [:name]}]}] 4)))
    (is (= {:db/id 2 :_above #{{:db/id 3 :name "Mary"} {:db/id 4 :name "Joan"}}}
           (d/pull a [{:_above [:name]}] 2)))))

(deftest a-long-chain-and-a-shared-ancestor
  (let [n 3000
        half (quot n 2)
        a (d/db-with (d/empty-db schema)
                     (for [e (range 1 (inc n))]
                       (cond-> {:db/id e :salary e} (< e n) (assoc :boss (inc e)))))
        depth (fn [m] (loop [m m i 0] (if-some [b (:boss m)] (recur b (inc i)) i)))
        rows (d/pull-many a '[:salary {:boss ...}] [1 half 1 n])]
    (is (= [(dec n) (- n half) (dec n) 0] (mapv depth rows)))
    (is (= {:db/id n :salary n} (get-in (first rows) (repeat (dec n) :boss))))
    ;; The chain above the middle entity is built once and shared.
    (is (identical? (get-in (first rows) (repeat (dec half) :boss)) (second rows)))
    (is (identical? (first rows) (nth rows 2)))
    (is (= 7 (depth (d/pull a [{:boss 6}] 1))))))

;; A set of more than eight maps asks each of them for its hash, and the
;; hash of a map is made of the hashes of the maps inside it. The tests
;; below put a chain of 20,000 entities inside one map of such a set. No
;; map that deep is compared with another or printed here, since both
;; descend it on the call stack. It is followed to its end by a loop.

(def ^:private tree-schema
  {:name {:type :string}
   :children {:type :ref :many? true}
   :parent {:type :ref}})

(defn- tree
  "Entity 1 with `wide` children, 2 to wide+1. Below each child in `heads`
   hangs the one chain of `deep` entities, 101 to 100+deep, each the only
   child of the one above it. :children points down and :parent up."
  ([wide deep] (tree wide deep #{2}))
  ([wide deep heads]
   (d/db-with (d/empty-db tree-schema)
              (concat
               [{:db/id 1 :name "root" :children (vec (range 2 (+ 2 wide)))}]
               (for [c (range 2 (+ 2 wide))]
                 (cond-> {:db/id c :name (str "c" c) :parent 1}
                   (and (heads c) (pos? deep)) (assoc :children [101])))
               (for [i (range 1 (inc deep))]
                 (let [id (+ 100 i)]
                   (cond-> {:db/id id :name (str "n" i) :parent (if (== i 1) 2 (dec id))}
                     (< i deep) (assoc :children [(inc id)]))))))))

(defn- followed
  "How many steps down a pulled map goes along a key, and the map at the
   end. A set is left by a member that goes on, or by its first."
  [m k]
  (loop [m m steps 0]
    (let [v (get m k)]
      (cond
        (nil? v) [steps m]
        (map? v) (recur v (inc steps))
        :else (recur (or (some #(when (some? (get % k)) %) v) (first v)) (inc steps))))))

(defn- reached
  "How many targets a pulled map has under a key, then what `followed`
   finds below it."
  [m k]
  (into [(count (get m k))] (followed m k)))

(def ^:private down-and-up
  [[:children '[:name {:children ...}]]
   [:_parent '[:name {:_parent ...}]]])

(deftest a-set-of-more-than-eight-above-a-chain-of-twenty-thousand-is-pulled-whole
  (let [deep 20000
        end {:db/id (+ 100 deep) :name (str "n" deep)}]
    (doseq [wide [9 12]
            :let [a (tree wide deep)]
            [k pattern] down-and-up]
      (testing (str wide " targets along " k)
        (testing "with d/pull"
          (is (= [wide (inc deep) end] (reached (d/pull a pattern 1) k))))
        (testing "with d/pull-many"
          (is (= [wide (inc deep) end] (reached (first (d/pull-many a pattern [1])) k))))))))

(deftest a-set-of-eight-above-a-chain-of-twenty-thousand-is-pulled-whole
  ;; A set of eight or fewer asks no map for its hash as it is built.
  (let [deep 20000
        a (tree 8 deep)
        end {:db/id (+ 100 deep) :name (str "n" deep)}]
    (doseq [[k pattern] down-and-up]
      (testing (str k)
        (is (= [8 (inc deep) end] (reached (d/pull a pattern 1) k)))
        (is (= [8 (inc deep) end] (reached (first (d/pull-many a pattern [1])) k)))))))

(deftest more-than-eight-followed-entities-with-a-chain-of-twenty-thousand-above-one
  ;; The set is made where a link is followed, and the chain is of maps
  ;; that lie directly inside maps, with no set between them.
  (let [deep 20000
        a (d/db-with (d/empty-db tree-schema)
                     (concat
                      [{:db/id 1 :name "root" :children (vec (range 2 11))}]
                      (for [c (range 2 11)]
                        (cond-> {:db/id c :name (str "c" c)} (== c 2) (assoc :parent 101)))
                      (for [i (range 1 (inc deep))]
                        (cond-> {:db/id (+ 100 i) :name (str "n" i)}
                          (< i deep) (assoc :parent (+ 101 i))))))
        pattern '[:name {:children [:name {:parent ...}]}]
        end {:db/id (+ 100 deep) :name (str "n" deep)}
        above (fn [m]
                (into [(count (:children m))]
                      (followed (some #(when (:parent %) %) (:children m)) :parent)))]
    (is (= [9 deep end] (above (d/pull a pattern 1))))
    (is (= [9 deep end] (above (first (d/pull-many a pattern [1])))))))

(deftest a-set-of-more-than-eight-above-a-chain-of-twenty-thousand-in-a-pattern-inside-another
  (let [deep 20000
        a (tree 9 deep)
        end {:db/id (+ 100 deep) :name (str "n" deep)}]
    (testing "a link leads to an entity whose pattern goes on by itself"
      (is (= [9 (inc deep) end]
             (reached (:parent (d/pull a '[:name {:parent [:name {:children ...}]}] 3)) :children))))
    (testing "a pattern that goes on by itself has a link to one that does too"
      (is (= [9 (inc deep) end]
             (reached (:parent (d/pull a '[:name {:parent ... :children [:name {:children ...}]}] 3))
                      :children))))))

(def ^:private wide-schema
  (into {:children {:type :ref :many? true}}
        (map (fn [i] [(keyword (str "a" i)) {:type :int}]))
        (range 1 9)))

(deftest maps-of-nine-keys-in-a-chain-of-twenty-thousand-below-a-set-of-more-than-eight
  ;; A map of nine keys or more is kept another way than a smaller one.
  (let [deep 20000
        facts (fn [id]
                (into {:db/id id}
                      (map (fn [i] [(keyword (str "a" i)) (+ (* 10 id) i)]))
                      (range 1 9)))
        a (d/db-with (d/empty-db wide-schema)
                     (concat
                      [(assoc (facts 1) :children (vec (range 2 11)))]
                      (for [c (range 2 11)]
                        (cond-> (facts c) (== c 2) (assoc :children [101])))
                      (for [i (range 1 (inc deep))]
                        (cond-> (facts (+ 100 i)) (< i deep) (assoc :children [(+ 101 i)])))))
        end (facts (+ 100 deep))]
    (is (== 9 (count end)))
    (doseq [pattern ['[:a1 :a2 :a3 :a4 :a5 :a6 :a7 :a8 {:children ...}]
                     '[* {:children ...}]]]
      (testing (pr-str pattern)
        (is (= [9 (inc deep) end] (reached (d/pull a pattern 1) :children)))
        (is (= [9 (inc deep) end] (reached (first (d/pull-many a pattern [1])) :children)))))))

(deftest two-of-more-than-eight-targets-lead-to-one-chain-of-twenty-thousand
  (let [deep 20000
        a (tree 9 deep #{2 3})
        end {:db/id (+ 100 deep) :name (str "n" deep)}
        both (fn [m]
               (let [[x y] (filter :children (:children m))]
                 (into [(count (:children m))
                        (identical? (first (:children x)) (first (:children y)))]
                       (concat (followed x :children) (followed y :children)))))]
    (testing "the chain is built once, and both targets hold the one map"
      (is (= [9 true deep end deep end] (both (d/pull a '[:name {:children ...}] 1))))
      (is (= [9 true deep end deep end] (both (first (d/pull-many a '[:name {:children ...}] [1]))))))
    (testing "a depth has the chain built for each target"
      (is (= [9 deep end deep end]
             (let [found (both (d/pull a '[:name {:children 30000}] 1))]
               (into [(first found)] (drop 2 found))))))))

(deftest a-set-of-more-than-eight-pulled-maps-is-the-set-of-its-maps
  (let [a (tree 12 2)
        leaves (for [c (range 3 14)] {:db/id c :name (str "c" c)})]
    (doseq [[k pattern] down-and-up]
      (testing (str k)
        (let [head {:db/id 2 :name "c2" k #{{:db/id 101 :name "n1" k #{{:db/id 102 :name "n2"}}}}}
              want {:db/id 1 :name "root" k (set (cons head leaves))}
              m (d/pull a pattern 1)
              s (get m k)]
          (is (= want m))
          (is (= m want))
          (is (== (hash want) (hash m)))
          (is (= [want] (d/pull-many a pattern [1])))
          (is (== 12 (count s)))
          (is (= s (set (seq s))))
          (is (== (hash s) (hash (set (seq s)))))
          (is (every? #(contains? s %) (cons head leaves)))
          (is (not (contains? s {:db/id 3 :name "c2"}))))))))

(deftest a-map-and-a-set-keep-their-hash-where-the-pull-reads-it
  ;; The walk before a set of deep maps reads these fields of ClojureScript.
  ;; Were one renamed, a map that has its hash would be looked into again
  ;; along every path to it, and no other test would notice. The pull's own
  ;; test of the field is asked too, before each hash is there and after.
  (let [small (assoc {} :a 1)
        wide (into {} (map (fn [i] [i i])) (range 9))
        few (conj #{} :a)
        unhashed? @#'evacol.pull/unhashed?]
    (is (instance? PersistentHashMap wide))
    (is (nil? (.-__hash ^PersistentArrayMap small)))
    (is (= [true true true] (mapv unhashed? [small wide few])))
    (is (== (hash small) (.-__hash ^PersistentArrayMap small)))
    (is (== (hash wide) (.-__hash ^PersistentHashMap wide)))
    (is (== (hash few) (.-__hash ^PersistentHashSet few)))
    (is (= [false false false] (mapv unhashed? [small wide few])))
    (is (= [:a 1] (vec (.-arr ^PersistentArrayMap small))))
    (is (instance? PersistentArrayMap (.-hash-map ^PersistentHashSet few)))))

(deftest two-maps-of-nine-keys-alike-down-two-chains-of-twenty-thousand-are-refused-by-name
  ;; A set of more than eight compares its first maps with each other, and
  ;; a map of nine keys or more is compared key by key in the order that
  ;; it keeps its keys, which the names of the keys decide. Items 2 and 3
  ;; each stand above a chain of their own, and every entity has the same
  ;; eight values. Where the reference is kept before :db/id, nothing tells
  ;; the two apart before the ends of the chains.
  (let [deep 20000
        scalars (mapv #(keyword (str "a" %)) (range 1 9))
        facts (fn [id] (into {:db/id id} (map (fn [a] [a 7])) scalars))
        chains (fn [link deep]
                 (let [chain (fn [from]
                               (for [i (range 1 (inc deep))]
                                 (cond-> (facts (+ from i)) (< i deep) (assoc link (+ from i 1)))))]
                   (d/db-with (d/empty-db (assoc wide-schema link {:type :ref}))
                              (concat
                               [(assoc (facts 1) :children (vec (range 2 11)))]
                               (for [c (range 2 11)]
                                 (cond-> (facts c) (== c 2) (assoc link 101) (== c 3) (assoc link 50001)))
                               (chain 100)
                               (chain 50000)))))
        pattern (fn [link depth] (conj scalars {:children (conj scalars {link depth})}))
        item (fn [m id] (some #(when (== id (:db/id %)) %) (:children m)))
        ;; Whether a map that has the reference keeps it before :db/id.
        first? (fn [link]
                 (let [order (vec (keys (item (d/pull (chains link 2) (pattern link '...) 1) 2)))]
                   (< (.indexOf order link) (.indexOf order :db/id))))
        names [:next :to :link :then :after :succ]
        before (first (filter first? names))
        after (first (remove first? names))
        thrown (fn [f] (try (f) nil (catch :default e e)))]
    (is (some? before) "one of the names is kept before :db/id")
    (when before
      (let [a (chains before deep)
            whole (pattern before '...)]
        (doseq [[label f] [["d/pull" #(d/pull a whole 1)]
                           ["d/pull-many" #(d/pull-many a whole [1])]
                           ["the scalar form of a query"
                            #(d/q [:find (list 'pull '?e whole) '. :where '[?e :children _]] a)]
                           ["rows in an order"
                            #(d/q [:find '?e (list 'pull '?e whole) :where '[?e :children _] :order-by '?e] a)]]]
          (testing label
            (let [e (thrown f)]
              (is (instance? ExceptionInfo e))
              (is (= (str "A set of pulled maps nests too deep to compare. "
                          "Give the recursion a depth, as in {:manager 100}.")
                     (ex-message e)))
              (is (= {:maps 9} (ex-data e)))
              (is (instance? js/RangeError (ex-cause e))))))
        (testing "a depth keeps the maps shallow: 100 entities, and the next as its ID alone"
          (is (= [101 101]
                 (let [m (d/pull a (pattern before 100) 1)]
                   [(first (followed (item m 2) before)) (first (followed (item m 3) before))]))))))
    (is (some? after) "one of the names is kept after :db/id")
    (when after
      (testing "with :db/id kept first, the two differ at once"
        (let [a (chains after deep)]
          (is (= [deep (facts (+ 100 deep)) deep (facts (+ 50000 deep))]
                 (let [m (d/pull a (pattern after '...) 1)]
                   (into (followed (item m 2) after) (followed (item m 3) after))))))))))

;; While this is true, one Unordered throws when it is compared with another.
(def ^:private armed (volatile! false))

(def ^:private no-order (js/Error. "no order"))

;; A vector of one keyword to the library, which reads a value by its
;; protocols, and to = a value that has no answer about another of its kind.
(deftype Unordered [k]
  IVector
  (-assoc-n [this _ _] this)
  ISeqable
  (-seq [_] (list k))
  IHash
  (-hash [_] (hash k))
  IEquiv
  (-equiv [_ other]
    (if (and @armed (instance? Unordered other)) (throw no-order) false)))

(deftest an-error-of-another-kind-in-the-second-try-is-thrown-as-it-is
  ;; Only the failure of the call stack is told by name, and it is told
  ;; apart by the message of the error. So the other error here is a
  ;; js/Error with a message of its own. No value built from ClojureScript's
  ;; own collections makes = throw one, now that a sorted map is not
  ;; stored: a set catches every js/Error that comparing its elements
  ;; throws. An Unordered throws it from its own comparison, and it stands
  ;; in a pulled map as the value of an attribute, where nothing catches.
  ;; Item 2 stands above a chain, so the first try fails at its hash,
  ;; before any map is compared. In the second try an item with one
  ;; Unordered meets an item with the other, where the attribute that holds
  ;; them is kept before :db/id.
  (let [scalars (mapv #(keyword (str "a" %)) (range 1 9))
        one (Unordered. :one)
        other (Unordered. :other)
        caught (fn [f]
                 (vreset! armed true)
                 (try (f) nil (catch :default e e) (finally (vreset! armed false))))
        made (fn [what ones others deep]
               (let [facts (fn [id v] (into {:db/id id what v} (map (fn [a] [a 7])) scalars))]
                 (d/db-with (d/empty-db (assoc wide-schema what {:type :any} :next {:type :ref}))
                            (concat
                             [(assoc (facts 1 one) :children (vec (range 2 (+ 2 ones others))))]
                             (for [c (range 2 (+ 2 ones))]
                               (cond-> (facts c one) (and (== c 2) (pos? deep)) (assoc :next 5001)))
                             (for [c (range (+ 2 ones) (+ 2 ones others))]
                               (facts c other))
                             (for [i (range 1 (inc deep))]
                               (cond-> {:db/id (+ 5000 i) :a1 i} (< i deep) (assoc :next (+ 5001 i))))))))
        pattern (fn [what] (conj scalars what {:children (conj scalars what {:next '...})}))
        ;; Whether a map of an item keeps the attribute before :db/id.
        first? (fn [what]
                 (let [m (d/pull (made what 9 0 0) (pattern what) 1)
                       order (vec (keys (some #(when (== 3 (:db/id %)) %) (:children m))))]
                   (< (.indexOf order what) (.indexOf order :db/id))))
        what (first (filter first? [:what :note :v :any :w :x]))]
    (is (instance? js/Error no-order))
    (is (not (instance? ExceptionInfo no-order)))
    (is (false? (evacol.pull/overflow? no-order)))
    (is (false? (= one other)))
    (is (identical? no-order (caught #(= one other))))
    (is (identical? no-order (caught #(= {:k one} {:k other}))))
    (is (nil? (caught #(= #{one} #{other}))) "a set catches it, so no set can hold the two")
    (is (some? what) "one of the names is kept before :db/id")
    (when what
      (let [a (made what 1000 50 20000)]
        (is (identical? no-order (caught #(d/pull a (pattern what) 1))))))))

(deftest a-fresh-query-in-a-form-that-hashes-no-row-returns-such-a-map-whole
  ;; The scalar, the collection and the tuple form put no map in a set, and
  ;; the rows of a query with an order or a limit are a vector. None hashes
  ;; or compares a row, so each takes the map that d/pull returns.
  (let [deep 20000
        end {:db/id (+ 100 deep) :name (str "n" deep)}
        down #(reached % :children)]
    (doseq [wide [9 12]
            :let [a (tree wide deep)
                  whole [wide (inc deep) end]]]
      (testing (str wide " targets")
        (testing "the scalar form"
          (is (= whole
                 (down (d/q '[:find (pull ?e [:name {:children ...}]) . :where [?e :name "root"]] a)))))
        (testing "the collection form"
          (is (= [whole]
                 (mapv down (d/q '[:find [(pull ?e [:name {:children ...}]) ...] :where [?e :name "root"]] a)))))
        (testing "the tuple form"
          (is (= [1 whole]
                 (let [[e m] (d/q '[:find [?e (pull ?e [:name {:children ...}])] :where [?e :name "root"]] a)]
                   [e (down m)]))))
        (testing "rows in an order with a limit"
          (is (= [[1 whole]]
                 (mapv (fn [[e m]] [e (down m)])
                       (d/q '[:find ?e (pull ?e [:name {:children ...}]) :where [?e :name "root"]
                              :order-by ?e :limit 1]
                            a)))))
        (testing "rows with a limit and no order"
          (is (= [[whole]]
                 (mapv (fn [[m]] [(down m)])
                       (d/q '[:find (pull ?e [:name {:children ...}]) :where [?e :name "root"] :limit 1] a)))))
        (testing "rows as maps in an order"
          (is (= [[1 whole]]
                 (mapv (fn [row] [(:id row) (down (:it row))])
                       (d/q '[:find ?e (pull ?e [:name {:children ...}]) :keys id it
                              :where [?e :name "root"] :order-by ?e]
                            a)))))
        (testing "the scalar form with a limit"
          (is (= whole
                 (down (d/q '[:find (pull ?e [:name {:children ...}]) . :where [?e :name "root"] :limit 1]
                            a)))))))))

(deftest a-row-of-a-query-or-of-a-view-refuses-such-a-map-as-any-map-too-deep
  ;; A set of rows hashes and compares its rows, and a view does so in every
  ;; form. A map this deep can be neither hashed nor compared, and the pull
  ;; of such a row leaves the map as it is, so the row is refused by name.
  (let [refused #"^A pulled map nests too deep for a row"
        said (fn [f] (str (try (f) nil (catch :default e (ex-message e)))))]
    (doseq [wide [9 12]
            :let [a (tree wide 20000)]]
      (testing (str wide " targets")
        (testing "the rows of a fresh query"
          (is (re-find refused
                       (said #(d/q '[:find (pull ?e [:name {:children ...}]) :where [?e :name "root"]] a)))))
        (testing "the rows of a fresh query as maps"
          (is (re-find refused
                       (said #(d/q '[:find ?e (pull ?e [:name {:children ...}]) :keys id it
                                     :where [?e :name "root"]]
                                   a)))))
        (doseq [[form query] [["rows" '[:find (pull ?e [:name {:children ...}]) :where [?e :name "root"]]]
                              ["the scalar form" '[:find (pull ?e [:name {:children ...}]) .
                                                   :where [?e :name "root"]]]
                              ["the collection form" '[:find [(pull ?e [:name {:children ...}]) ...]
                                                       :where [?e :name "root"]]]
                              ["the tuple form" '[:find [?e (pull ?e [:name {:children ...}])]
                                                  :where [?e :name "root"]]]
                              ["rows in an order with a limit"
                               '[:find ?e (pull ?e [:name {:children ...}]) :where [?e :name "root"]
                                 :order-by ?e :limit 1]]]]
          (testing (str "a view, " form)
            (is (re-find refused (said #(d/materialise a :deep query))))))))))

(deftest a-larger-graph-in-any-request-order
  (let [n 600
        people (for [e (range 1 (inc n))]
                 (cond-> {:db/id e :name (str "P" e) :follows (mapv #(inc (mod (* e %) n)) [3 7 11])}
                   (pos? (mod e 5)) (assoc :boss (inc (quot e 5)))
                   (zero? (mod e 3)) (assoc :salary e)))
        a (d/db-with (d/empty-db schema) people)
        pattern '[:name :salary :_boss {:boss [:name {:boss [:salary]}]
                                         :follows [:name {:boss [:name {:boss ...}]}]
                                         :_follows [:name {:_boss [:salary {:_boss 2}]}]}]]
    (doseq [ids [(range 1 (inc n)) (range n 0 -1) (map #(inc (mod (* 37 %) n)) (range 200))
                 [600 1 600 4000 2] (range 100 140)]]
      (is (= (mapv #(oracle a pattern %) ids) (d/pull-many a pattern ids))))))

(deftest a-pattern-of-attributes-reads-what-the-wildcard-reads
  ;; d/pull and d/pull-many read a pattern of attributes from the columns
  ;; of those attributes, for the whole request at once, where the
  ;; wildcard reads one entity through the directory. The oracle is made
  ;; of the wildcard alone, so the two ways are set against each other:
  ;; for one ID and for many, in order, in reverse, scattered, far apart,
  ;; given twice and with no facts, in columns of a few blocks and of
  ;; hundreds.
  (let [n 1500
        top (* 3 n)
        people (for [k (range 1 (inc n))]
                 (cond-> {:db/id (* 3 k) :name (str "P" k)}
                   (pos? (mod k 5)) (assoc :boss (* 3 (inc (quot k 5))))
                   (zero? (mod k 3)) (assoc :salary k)
                   (zero? (mod k 7)) (assoc :tags [:east :west])
                   (zero? (mod k 4)) (assoc :follows (mapv #(* 3 (inc (mod (* k %) n))) [3 7 11]))))
        a (d/db-with (d/empty-db schema) people)]
    (is (< 200 (:blocks (d/table-info a :salary))))
    (doseq [pattern [[:name] [:salary] [:name :salary :tags :boss :follows] [:follows :tags]
                     [:db/id] [] [:salary :db/id :salary :name]]
            ids [[3] [4] [top] [(inc top)] [4294967295]
                 (range 3 400 3) (range 1 200) (range top 0 -7)
                 [3 top] [top 3] [3 3 top top 4 4]
                 (map #(inc (mod (* 7919 %) top)) (range 100))
                 (range 3 top 600) (range 1 (+ top 50) 2)]]
      (let [expected (mapv #(oracle a pattern %) ids)]
        (is (= expected (d/pull-many a pattern ids)) (str pattern))
        (is (= expected (mapv #(d/pull a pattern %) ids)) (str pattern))))))
