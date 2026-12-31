(ns evacol.load-test
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]
            [evacol.transition :as transition]
            [evacol.storage :as storage]))

(def ^:private schema
  {:code {:type :string :unique? true :block-size 5}
   :enabled {:type :boolean :index? true}
   :mentor {:type :ref}
   :tags {:type :any :many? true :block-size 4}
   :name {:type :string}})

(defn- saved
  "The snapshot of db with the facts of each attribute as a set. A vector
   has the values of one entity in the order they are stored, which the
   loader and the ordered editor do not share."
  [db]
  (update (d/snapshot db) :facts update-vals set))

(defn- check-load [tx]
  (let [blank (d/empty-db schema)
        loaded (d/db-with blank tx)
        reference (:db-after (d/with blank tx))
        retract [[:db/retractEntity 2]]]
    (is (= (saved reference) (saved loaded)))
    (is (= (saved (d/db-with reference retract))
           (saved (d/db-with loaded retract))))
    (doseq [id [1 2 3 4 5 7 19 32 100 4294967295]]
      (is (= (d/pull reference '[*] id) (d/pull loaded '[*] id))))
    (doseq [query ['[:find ?e :where [?e :enabled false]]
                   '[:find ?e :where [?e :mentor 2]]
                   '[:find ?e :where [?e :code "c/2"]]]]
      (is (= (d/q query reference) (d/q query loaded))))
    (is (empty? (:directory blank)))))

(defn- check-directory [db]
  (let [by-id (reduce (fn [m a]
                        (reduce (fn [out [e _]] (update out e (fnil conj #{}) a))
                                m (d/datoms db a)))
                      {} (keys (:schema db)))]
    (is (= by-id (:directory db)))
    (is (= (count (set (vals by-id))) (count (:field-sets db))))
    (is (nil? (first (remove (fn [[fields n]] (= n (second (get (:field-sets db) fields))))
                             (frequencies (vals by-id))))))
    (is (nil? (first (remove (fn [[_ attrs]] (identical? attrs (first (get (:field-sets db) attrs))))
                             (:directory db)))))))

(deftest directory-sharing-across-edits
  (let [db (d/db-with (d/empty-db schema)
                      [{:db/id 1 :name "Ada" :tags [:a :b :b]}
                       {:db/id 2 :tags [:x] :name "May"}
                       [:db/add 3 :name "Joe"] [:db/add 3 :tags 5]
                       {:db/id 4 :tags []}])
        both (get-in db [:directory 1])
        same (d/db-with db [[:db/retract 1 :tags :a] [:db/add 3 :name "Mo"]])
        one (d/db-with same [[:db/retract 1 :tags :b]])
        back (d/db-with one [[:db/add 1 :tags 42] {:db/id 4 :tags [0] :name "Lou"}])
        view (d/derive back :copy {:type :string} '[:find ?e ?s :where [?e :name ?s]])
        dropped (d/drop-view view :copy)
        branch (d/db-with one [[:db/retractEntity 2] [:db/retractEntity 3]])
        gone (d/db-with branch [[:db/retractEntity 1]])]
    (is (identical? (:directory db) (:directory same)))
    (is (identical? (:field-sets db) (:field-sets same)))
    (is (every? #(identical? both (get-in back [:directory %])) [1 2 3 4]))
    (is (= #{:name} (get-in one [:directory 1])))
    (is (= #{:name :tags} (get-in db [:directory 1])))
    (is (empty? (:field-sets gone)))
    (is (= (d/snapshot back) (d/snapshot dropped)))
    (doseq [x [db same one back view dropped branch gone (d/restore (d/snapshot view))]]
      (check-directory x))))

(deftest different-attribute-combinations
  (let [attrs (mapv #(keyword (str "k" %)) (range 10))
        row (fn [e] (reduce-kv (fn [r bit a] (if (bit-test e bit) (assoc r a e) r))
                                {:db/id e} attrs))
        init (d/empty-db (zipmap attrs (repeat {:type :int})))
        tx (mapv row (range 1 2049))
        loaded (d/db-with init tx)
        edited (:db-after (d/with init tx))
        child (d/db-with loaded (mapv #(vector :db/retractEntity %) (range 1 1025)))]
    (is (= 1023 (count (:field-sets loaded))))
    (doseq [db [loaded edited child]] (check-directory db))))

(deftest initial-load-and-ordered-editor-agree
  (let [rows (mapv (fn [e] {:db/id e :code (str "c/" e) :mentor (inc (mod e 5))
                            :enabled (odd? e) :tags [false e {:id e} {:id e}]})
                   (range 100 0 -1))
        additions (into [] (mapcat (fn [e] [[:db/add e :name (str "p" e)]
                                            [:db/add e :tags e]
                                            [:db/add e :tags {:id e}]])) (range 1 101))]
    (doseq [tx [rows additions
                (into rows additions)
                (into rows [[:db/add 1 :enabled false]
                            [:db/add 2 :code "c/1"] [:db/add 1 :code "c/2"]
                            {:db/id 4294967295 :name "last"}])
                (into rows [[:db/retractEntity 2] [:db/add 2 :name "again"]])
                (into rows [[:db/retract 3 :tags] [:db/retract 1 :mentor 2]])]]
      (check-load tx))))

(deftest failures-and-no-ops
  (let [blank (d/empty-db schema)]
    (doseq [invalid [[{:db/id 1 :name "ok"} [:db/add 2 :name 7]]
                     [{:db/id 0 :name "bad"}]
                     [{:db/id 1 :tags "bad"}]
                     [[:db/add 1 :code "x"] [:db/add 2 :code "x"]]
                     [[:db/add 1 :bad 1]]
                     [[:db/add 1 :enabled false] [:db/add 1 :enabled 0]]
                     [[:db/add 1 :tags nil]]]]
      (is (thrown? js/Error (d/db-with blank invalid))))
    (doseq [noop [[] [{:db/id 1}] [{:db/id 1 :tags []}]
                  [[:db/add 1 :name "temp"] [:db/retractEntity 1]]]]
      (is (identical? blank (d/db-with blank noop))))))

(deftest load-errors-match-the-ordered-editor
  ;; Each attribute has been seen before it fails. "name" is not :name.
  (let [blank (d/empty-db schema)
        derived (d/derive blank :alias {:type :string} '[:find ?e ?n :where [?e :name ?n]])
        failure (fn [f db tx]
                  (try (f db tx) nil
                       (catch :default e [(ex-message e) (ex-data e)])))
        unknown (fn [a] ["Unknown attribute" {:attribute a}])]
    (doseq [[db tx expected]
            [[blank [{:db/id 1 :name "ok"} [:db/add 2 :name 7]]
              ["Value does not match the attribute type" {:attribute :name :type :string :value 7}]]
             [blank [{:db/id 1 :name "ok"} {:db/id 2 :name "ok" :tags [1 nil]}]
              ["Value does not match the attribute type" {:attribute :tags :type :any :value nil}]]
             [blank [{:db/id 1 :tags [1]} {:db/id 2 :tags "bad"}]
              ["Many-valued map entries require a collection" {:attribute :tags}]]
             [blank [{:db/id 1 :name "ok"} {:db/id 0 :name "bad"}]
              ["Entity IDs must be positive uint32 integers" {:id 0}]]
             [blank [[:db/add 1 :name "ok"] [:db/add 0 :bad 1]]
              ["Entity IDs must be positive uint32 integers" {:id 0}]]
             [blank [[:db/add 1 :name "ok"] [:db/add 1 :bad 1]] (unknown :bad)]
             [blank [[:db/add 1 :bad 1] [:db/add 1 :bad 1]] (unknown :bad)]
             [blank [{:db/id 1 :name "ok"} {:db/id 2 :name "ok" :load-test/name "x"}]
              (unknown :load-test/name)]
             [blank [[:db/add 1 :name "ok"] [:db/add 1 "name" "x"]] (unknown "name")]
             [blank [{:db/id 1 :name "ok"} {:db/id 2 "name" "x"}] (unknown "name")]
             [blank [{:db/id 1 :name "ok"} {:db/id 2 'name "x"}] (unknown 'name)]
             [blank [[:db/add 1 :name "ok"] [:db/add 1 nil "x"]] (unknown nil)]
             [blank [[:db/add 1 :code "x"] [:db/add 2 :code "x"]]
              ["Unique value already in use" {:attribute :code :value "x"}]]
             [derived [{:db/id 1 :name "ok"} {:db/id 2 :name "ok" :alias "x"}]
              ["Derived attributes are read-only" {:attribute :alias}]]
             [derived [[:db/add 1 :name "ok"] [:db/add 1 :alias "x"]]
              ["Derived attributes are read-only" {:attribute :alias}]]]]
      (is (= expected (failure d/db-with db tx)))
      (is (= expected (failure d/with db tx))))
    (is (= {:db/id 2 :name "b" :tags #{1 2}}
           (d/pull (d/db-with blank [{:db/id 1 :name "a" :tags [1]} [:db/add 2 :tags 1]
                                     {:db/id 2 :name "b" :tags #{2}}])
                   '[*] 2)))))

(deftest initial-load-serves-existing-readers
  (let [blank (d/empty-db schema)
        tx [{:db/id 1 :enabled false}]
        query '[:find ?e :where [?e :enabled false]]
        tracked (d/materialise blank :disabled query)]
    (is (= #{[1]} (d/view (d/db-with tracked tx) :disabled)))
    (transition/observe! blank)
    (try
      (is (= {:enabled {[1 false] 1}}
             (transition/changes (transition/handoff blank (d/db-with blank tx)))))
      (finally (transition/release! blank)))))

(deftest bulk-load-sequences-and-restore-with-readers
  (let [base (-> (d/empty-db schema)
                 (d/derive :alias {:type :string} '[:find ?e ?n :where [?e :name ?n]])
                 (d/materialise :pairs '[:find ?a ?b :where [?a :alias ?n] [?b :alias ?n]]))
        rows [{:db/id 1 :name "first" :enabled false :tags [1 1 2]}
              [:db/add 1 :name "shared"] {:db/id 2 :name "shared"}]
        expected (d/with base rows)
        load-table storage/load-table
        calls (volatile! 0)]
    (transition/observe! base)
    (try
      (with-redefs [storage/load-table (fn [t rs] (vswap! calls inc) (load-table t rs))]
        (let [child (d/db-with base (map identity rows))
              checkpoint (d/snapshot child)
              copy (d/restore checkpoint)]
          (is (= 6 @calls))
          (is (= checkpoint (d/snapshot (:db-after expected)) (d/snapshot copy)))
          (is (= (:views child) (:views (:db-after expected)) (:views copy)))
          (is (= (merge (:changes expected) (:view-changes expected))
                 (transition/changes (transition/handoff base child))))
          (is (identical? base (d/db-with base (list {:db/id 1 :tags []}))))
          (is (= #{[2 2]} (d/view (d/db-with child [[:db/retractEntity 1]]) :pairs)))))
      (finally (transition/release! base)))
    (check-load (map identity (conj rows [:db/retractEntity 1])))
    (is (thrown? js/Error (d/db-with base (list [:db/add 1 :alias "x"]))))))

(deftest runtime-errors-identify-the-view-and-preserve-the-parent
  (let [base (-> (d/empty-db {:payload {:type :any}})
                 (d/materialise :large '[:find ?e :where [?e :payload ?p] [(> ?p 5)]]))]
    (doseq [db [base (d/db-with base [[:db/add 1 :payload 6]])]]
      (let [before (d/snapshot db)
            err (try (d/db-with db [[:db/add 1 :payload "text"]])
                     (catch :default ex ex))]
        (is (= {:form '(> ?p 5) :view :large} (ex-data err)))
        (is (re-find #":large" (ex-message err)))
        (is (some? (ex-cause err)))
        (is (= before (d/snapshot db)))
        (is (= #{[1]} (d/view (d/db-with db [[:db/add 1 :payload 7]]) :large)))))))

(deftest sparse-load-retains-untouched-tables
  (let [fields (mapv #(keyword (str "field-" %)) (range 512))
        a (first fields)
        blank (d/empty-db (zipmap fields (repeat {:type :int})))
        loaded (d/db-with blank [[:db/add 9 a 1] [:db/add 9 a 2]])]
    (is (= {:db/id 9 a 2} (d/pull loaded '[*] 9)))
    (is (every? #(identical? (get-in blank [:tables %]) (get-in loaded [:tables %]))
                (rest fields)))))

(deftest indexed-singleton-and-multiple-values-share-one-block
  (let [start (d/db-with (d/empty-db {:tag {:type :string :many? true :index? true}})
                         [{:db/id 9 :tag ["c"]} {:db/id 1 :tag ["a" "b"]}])
        last-row (d/db-with start [[:db/retract 9 :tag "c"] [:db/add 9 :tag "d"]])
        multi (d/db-with last-row [[:db/add 1 :tag "d"] [:db/retract 1 :tag "a"]])
        matches (fn [db tag]
                  (d/q '[:find ?e :in $ ?tag :where [?e :tag ?tag]] db tag))]
    (is (= #{[9]} (matches start "c")))
    (is (empty? (matches last-row "c")))
    (is (= #{[9]} (matches last-row "d")))
    (is (= #{[1] [9]} (matches multi "d")))
    (is (= #{"b" "d"} (:tag (d/pull multi [:tag] 1))))
    (is (= #{"a" "b"} (:tag (d/pull start [:tag] 1))))))

(def ^:private entry-schema
  {:code {:type :string :unique? true :block-size 5}
   :label {:type :string :index? true :block-size 4}
   :mentor {:type :ref :block-size 4}
   :peers {:type :ref :many? true :block-size 4}
   :tags {:type :any :many? true :index? true :block-size 4}})

(defn- index-of [db a] (get-in db [:tables a :index]))

(defn- expected-index
  "From the stored pairs alone: one entity is a bare ID, several are a set."
  [db a]
  (reduce-kv (fn [m v es] (assoc m v (if (= 1 (count es)) (first es) es)))
             {}
             (reduce (fn [m [e v]] (update m v (fnil conj #{}) e)) {} (d/datoms db a))))

(defn- check-entries [db]
  ;; The same facts as one first batch, and through a snapshot.
  (let [snap (d/snapshot db)
        batch (d/db-with (d/empty-db entry-schema)
                         (for [[a pairs] (:facts snap) [e v] pairs] [:db/add e a v]))
        restored (d/restore snap)]
    (doseq [a (keys entry-schema)]
      (is (= (expected-index db a) (index-of db a) (index-of batch a) (index-of restored a))
          (str a)))))

(defn- random-generator [seed]
  (let [state (volatile! seed)]
    (fn [bound]
      (mod (vswap! state #(mod (* 48271 %) 2147483647)) bound))))

(deftest one-batch-and-single-transactions-build-equal-indexes
  ;; Forty entities share their labels, mentors, peers and tags. A third of
  ;; the facts are added and retracted again, so many values that end with
  ;; one entity, or with none, had several on the way.
  (let [pick (random-generator 4711)
        shuffled (fn [xs] (mapv second (sort-by first (mapv #(vector (pick 100000) %) xs))))
        adds (vec (for [e (range 1 41)
                        [a v] (concat [[:code (str "c/" e)] [:label (str "l" (mod (* e e) 23))]
                                       [:mentor (inc (mod (* e e) 19))]]
                                      (for [p [(inc (mod e 9)) (inc (mod (* e e) 31))]] [:peers p])
                                      (for [t [(nth [:a :b [1] {:k 1} "s"] (mod e 5)) [:pair (quot e 2)]]]
                                        [:tags t]))]
                    [:db/add e a v]))
        kept? (fn [[_ e a _ :as add]] (pos? (mod (+ e (hash add)) 3)))
        kept (filterv kept? adds)
        dropped (filterv (complement kept?) adds)
        batch (d/db-with (d/empty-db entry-schema) kept)
        stepwise (reduce #(d/db-with %1 [%2]) (d/empty-db entry-schema) (shuffled adds))
        trimmed (reduce (fn [db [_ e a v]] (d/db-with db [[:db/retract e a v]]))
                        stepwise (shuffled dropped))]
    (is (< 60 (count dropped) (count kept)))
    (is (= (saved batch) (saved trimmed)))
    (is (not= (saved batch) (saved stepwise)))
    (doseq [a (keys entry-schema)]
      (is (= (expected-index batch a) (index-of batch a) (index-of trimmed a)) (str a))
      ;; Both forms of entry are present, so the comparison covers each.
      (when-not (= a :code)
        (is (some number? (vals (index-of trimmed a))) (str a))
        (is (some set? (vals (index-of trimmed a))) (str a))))
    (is (every? number? (vals (index-of trimmed :code))))
    (doseq [db [batch stepwise trimmed]] (check-entries db))))

(deftest indexes-after-a-random-history
  ;; Additions, replacements, retractions, unique swaps and retracted
  ;; entities in any order. A refused transaction changes nothing.
  (let [pick (random-generator 90210)
        attrs (vec (keys entry-schema))
        value (fn [a e] (case a
                          :code (str "c/" e "/" (pick 2))
                          :label (str "l" (pick 6))
                          (:mentor :peers) (inc (pick 12))
                          :tags (nth [:a :b [1] {:k 1} "s" 7] (pick 6))))
        operation (fn [db]
                    (let [a (attrs (pick (count attrs)))
                          e (inc (pick 12))
                          stored (vec (d/datoms db a))
                          codes (vec (d/datoms db :code))]
                      (case (pick 10)
                        0 [[:db/retractEntity e]]
                        1 [[:db/retract e a]]
                        (2 3) (if-let [[e v] (when (seq stored) (stored (pick (count stored))))]
                                [[:db/retract e a v]]
                                [])
                        4 (if (< 1 (count codes))
                            (let [[e1 c1] (codes (pick (count codes)))
                                  [e2 c2] (codes (pick (count codes)))]
                              [[:db/add e1 :code c2] [:db/add e2 :code c1]])
                            [])
                        5 [[:db/add e a (value a e)] [:db/add (inc (pick 12)) :label (value :label 0)]
                           [:db/add (inc (pick 12)) :peers (inc (pick 12))]]
                        ;; Claim a code that an entity already has.
                        6 (if-let [[_ c] (when (seq codes) (codes (pick (count codes))))]
                            [[:db/add e :code c]]
                            [])
                        [[:db/add e a (value a e)]])))
        refused (volatile! 0)]
    (loop [n 0 db (d/empty-db entry-schema) history []]
      (when (< n 260)
        (let [base (if (and (seq history) (zero? (mod n 23))) (history (pick (count history))) db)
              tx (operation base)
              child (try (d/db-with base tx)
                         (catch :default error
                           (is (= "Unique value already in use" (ex-message error)))
                           (vswap! refused inc)
                           base))]
          (check-entries child)
          (recur (inc n) child (conj history child)))))
    (is (pos? @refused))))
