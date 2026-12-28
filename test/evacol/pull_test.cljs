(ns evacol.pull-test
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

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

(defn- oracle [db pattern e]
  (when-some [whole (d/pull db '[*] e)]
    (let [target #(or (oracle db %1 %2) {:db/id %2})
          value #(if (= "_" (subs (name %) 0 1)) (referrers db % e) (get whole %))
          plain (filter keyword? pattern)]
      (reduce (fn [m [k sub]]
                (let [v (value k)]
                  (cond
                    (nil? v) m
                    (set? v) (assoc m k (into #{} (map #(target sub %)) v))
                    :else (assoc m k (target sub v)))))
              (reduce (fn [m k] (if-some [v (value k)] (assoc m k v) m))
                      (if (some #{'*} pattern) whole {:db/id e})
                      (remove #{:db/id} plain))
              (mapcat seq (filter map? pattern))))))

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
        not-vector "Pull expects an attribute vector"]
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
                               [not-vector [{:boss :name}]]
                               [not-vector [{:boss {:boss [:name]}}]]
                               [not-vector [{:boss '(:name)}]]
                               [not-vector [{:boss nil}]]]]
      ;; Entity 1 has no boss and entity 99 has no facts. Neither saves a
      ;; bad pattern, and nor does an empty request.
      (doseq [id [4 1 99]]
        (is (fails-with? message #(d/pull a pattern id)) (pr-str pattern)))
      (is (fails-with? message #(d/pull-many a pattern [])) (pr-str pattern))
      (is (fails-with? message #(d/pull-many a pattern [4 99])) (pr-str pattern)))
    (is (fails-with? "Entity IDs must be positive uint32 integers"
                     #(d/pull a [{:boss [:name]}] 0)))
    (is (fails-with? "Entity IDs must be positive uint32 integers"
                     #(d/pull-many a [{:boss [:name]}] [1 4294967296])))))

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

(def ^:private patterns
  '[[{:boss [:name]}]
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

(deftest a-derived-reference-can-be-followed
  (let [a (d/closure (db) :above :boss)]
    (is (= {:db/id 4 :name "Joan"
            :above #{{:db/id 3 :name "Mary"} {:db/id 2 :name "Grace"} {:db/id 1 :name "Ada"}}}
           (d/pull a [:name {:above [:name]}] 4)))
    (is (= (oracle a '[* {:above [:name {:above [:name]}]}] 4)
           (d/pull a '[* {:above [:name {:above [:name]}]}] 4)))
    (is (= {:db/id 2 :_above #{{:db/id 3 :name "Mary"} {:db/id 4 :name "Joan"}}}
           (d/pull a [{:_above [:name]}] 2)))))

(deftest a-larger-graph-in-any-request-order
  (let [n 600
        people (for [e (range 1 (inc n))]
                 (cond-> {:db/id e :name (str "P" e) :follows (mapv #(inc (mod (* e %) n)) [3 7 11])}
                   (pos? (mod e 5)) (assoc :boss (inc (quot e 5)))
                   (zero? (mod e 3)) (assoc :salary e)))
        a (d/db-with (d/empty-db schema) people)
        pattern [:name :salary :_boss {:boss [:name {:boss [:salary]}]
                                        :follows [:name {:boss [:name]}]
                                        :_follows [:name {:_boss [:salary]}]}]]
    (doseq [ids [(range 1 (inc n)) (range n 0 -1) (map #(inc (mod (* 37 %) n)) (range 200))
                 [600 1 600 4000 2] (range 100 140)]]
      (is (= (mapv #(oracle a pattern %) ids) (d/pull-many a pattern ids))))))
