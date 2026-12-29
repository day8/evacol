(ns evacol.shape-test
  "The forms of :find other than plain rows, and rows as maps."
  (:require [cljs.test :refer-macros [deftest is testing]]
            [evacol.core :as d]))

(def ^:private schema
  {:name {:type :string} :dept {:type :keyword} :salary {:type :int}
   :manager {:type :ref} :tag {:type :string :many? true} :active {:type :boolean}})

(def ^:private team
  (d/db-with (d/empty-db schema)
             [{:db/id 101 :name "Maya" :dept :engineering :salary 120000 :tag ["lead" "oncall"]}
              {:db/id 102 :name "Bob" :dept :engineering :salary 95000 :manager 101 :active false}
              {:db/id 103 :name "Nora" :dept :sales :salary 105000 :manager 102 :active true}]))

(defn- message [f]
  (try (f) nil
       (catch :default e
         (if (instance? ExceptionInfo e) (ex-message e) (str "RAW " e)))))

(deftest a-fresh-query-gives-its-form
  (testing "the collection form is a vector of the one value of each row"
    (let [names (d/q '[:find [?name ...] :where [_ :name ?name]] team)]
      (is (vector? names))
      (is (= #{"Maya" "Bob" "Nora"} (set names)))
      (is (= 3 (count names))))
    (is (= [:engineering :sales] (sort (d/q '[:find [?dept ...] :where [_ :dept ?dept]] team))))
    (is (= [] (d/q '[:find [?e ...] :where [?e :dept :legal]] team)))
    (is (= [3] (d/q '[:find [(count ?e) ...] :where [?e :name _]] team))))
  (testing "the tuple form is one row"
    (is (= ["Bob" 95000] (d/q '[:find [?name ?pay] :where [102 :name ?name] [102 :salary ?pay]] team)))
    (is (= [3 320000] (d/q '[:find [(count ?e) (sum ?pay)] :where [?e :salary ?pay]] team)))
    (is (= ["Bob"] (d/q '[:find [?name] :where [102 :name ?name]] team)))
    (is (nil? (d/q '[:find [?name ?pay] :where [?e :dept :legal] [?e :name ?name] [?e :salary ?pay]] team))))
  (testing "the scalar form is one value"
    (is (= 95000 (d/q '[:find ?pay . :where [102 :salary ?pay]] team)))
    (is (= 3 (d/q '[:find (count ?e) . :where [?e :name _]] team)))
    (is (= 2 (d/q '[:find (count ?e) . :in $ ?dept :where [?e :dept ?dept]] team :engineering)))
    (is (nil? (d/q '[:find ?pay . :where [?e :dept :legal] [?e :salary ?pay]] team)))
    ;; No match gives no group, so a count of nothing is nil and not 0.
    (is (nil? (d/q '[:find (count ?e) . :where [?e :dept :legal]] team)))
    ;; False is a value.
    (is (false? (d/q '[:find ?on . :where [102 :active ?on]] team))))
  (testing "one of several rows, and always one of them"
    (is (contains? #{"Maya" "Bob" "Nora"} (d/q '[:find ?name . :where [_ :name ?name]] team)))
    (is (contains? #{["Maya" 120000] ["Bob" 95000] ["Nora" 105000]}
                   (d/q '[:find [?name ?pay] :where [?e :name ?name] [?e :salary ?pay]] team)))))

(deftest a-row-as-a-map
  (is (= #{{:name "Maya" :pay 120000} {:name "Bob" :pay 95000} {:name "Nora" :pay 105000}}
         (d/q '[:find ?name ?pay :keys name pay :where [?e :name ?name] [?e :salary ?pay]] team)))
  (is (= #{{"name" "Maya" "pay" 120000} {"name" "Bob" "pay" 95000} {"name" "Nora" "pay" 105000}}
         (d/q '[:find ?name ?pay :strs name pay :where [?e :name ?name] [?e :salary ?pay]] team)))
  (is (= #{{'name "Maya" 'pay 120000} {'name "Bob" 'pay 95000} {'name "Nora" 'pay 105000}}
         (d/q '[:find ?name ?pay :syms name pay :where [?e :name ?name] [?e :salary ?pay]] team)))
  (is (= #{{:person/name "Bob"}} (d/q '[:find ?name :keys person/name :where [102 :name ?name]] team)))
  (is (= #{{:dept :engineering :heads 2 :pay 215000} {:dept :sales :heads 1 :pay 105000}}
         (d/q '[:find ?dept (count ?e) (sum ?pay) :keys dept heads pay
                :where [?e :dept ?dept] [?e :salary ?pay]]
              team)))
  (is (= {:name "Bob" :pay 95000}
         (d/q '[:find [?name ?pay] :keys name pay :where [102 :name ?name] [102 :salary ?pay]] team)))
  (is (nil? (d/q '[:find [?name ?pay] :keys name pay :where [?e :dept :legal] [?e :name ?name] [?e :salary ?pay]]
                 team)))
  (is (= #{} (d/q '[:find ?name :keys name :where [?e :dept :legal] [?e :name ?name]] team)))
  ;; The sections may come in any order, as they always could.
  (is (= #{{:name "Bob"}} (d/q '[:keys name :where [102 :name ?name] :find ?name] team)))
  (is (= #{{:who {:db/id 102 :name "Bob"} :pay 95000}}
         (d/q '[:find (pull ?e [:name]) ?pay :keys who pay :where [?e :salary ?pay] [(< ?pay 100000)]] team))))

(deftest a-pull-in-each-form
  (let [maps (d/q '[:find [(pull ?e [:name {:manager [:name]}]) ...] :where [?e :dept :engineering]] team)]
    (is (vector? maps))
    (is (= #{{:db/id 101 :name "Maya"} {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}}
           (set maps)))
    (is (= maps (d/pull-many team [:name {:manager [:name]}] (mapv :db/id maps)))))
  (is (= [] (d/q '[:find [(pull ?e [:name]) ...] :where [?e :dept :legal]] team)))
  (is (= {:db/id 103 :name "Nora" :tag #{}}
         (update (d/q '[:find (pull ?e [:name]) . :where [?e :dept :sales]] team) :tag #(or % #{}))))
  (is (nil? (d/q '[:find (pull ?e [:name]) . :where [?e :dept :legal]] team)))
  (is (= [{:db/id 103 :name "Nora"} 105000 {:db/id 102 :name "Bob"}]
         (d/q '[:find [(pull ?e [:name]) ?pay (pull ?m [:name])]
                :where [?e :dept :sales] [?e :salary ?pay] [?e :manager ?m]]
              team)))
  (is (= {:who {:db/id 103 :name "Nora"} :pay 105000}
         (d/q '[:find [(pull ?e [:name]) ?pay] :keys who pay :where [?e :dept :sales] [?e :salary ?pay]] team)))
  (testing "a pattern given as an input"
    (is (= [{:db/id 103 :name "Nora"}]
           (d/q '[:find [(pull ?e ?p) ...] :in $ ?p :where [?e :dept :sales]] team [:name]))))
  (testing "a variable that is no entity ID is refused, as in rows"
    (is (= "A pulled variable must be bound to entity IDs"
           (message #(d/q '[:find [(pull ?n [:name]) ...] :where [_ :name ?n]] team))))
    (is (= "A pulled variable must be bound to entity IDs"
           (message #(d/q '[:find (pull ?n [:name]) . :where [_ :name ?n]] team))))))

(deftest forms-that-are-refused
  (let [said #(message (fn [] (d/q % team)))]
    (testing "the scalar form"
      (doseq [q ['[:find ?a ?b . :where [?a :manager ?b]]
                 '[:find . :where [?a :manager ?b]]
                 '[:find [?a ...] . :where [?a :manager ?b]]]]
        (is (re-find #"scalar form is one element and then a dot" (str (said q))) (pr-str q))))
    (testing "the collection form"
      (doseq [q ['[:find [?a ?b ...] :where [?a :manager ?b]]
                 '[:find [...] :where [?a :manager ?b]]
                 '[:find [[?a] ...] :where [?a :manager ?b]]]]
        (is (re-find #"collection form is one element and then \.\.\." (str (said q))) (pr-str q))))
    (testing "the tuple form"
      (doseq [q ['[:find [] :where [?a :manager ?b]]
                 '[:find [[?a ...]] :where [?a :manager ?b]]
                 '[:find [?a [?b]] :where [?a :manager ?b]]]]
        (is (re-find #"tuple form holds the elements of one row" (str (said q))) (pr-str q))))
    (testing "a form beside other terms"
      (doseq [q ['[:find [?a ...] ?b :where [?a :manager ?b]]
                 '[:find [?a ?b] ?b :where [?a :manager ?b]]
                 '[:find ?a [?b ...] :where [?a :manager ?b]]]]
        (is (re-find #"is the whole of :find" (str (said q))) (pr-str q)))
      (is (re-find #"\.\.\. ends the collection form" (str (said '[:find ?a ... :where [?a :manager _]]))))
      (is (re-find #"A dot ends the scalar form" (str (said '[:find ?a . ?b ?a :where [?a :manager ?b]]))))
      (is (re-find #"A dot ends the scalar form" (str (said '[:find ?a . ?b :where [?a :manager ?b]])))))
    (testing "names for the positions of a row"
      (is (re-find #":keys takes one name for each :find element: 2 here, and 1 given"
                   (str (said '[:find ?a ?b :keys a :where [?a :manager ?b]]))))
      (is (re-find #":strs takes one name for each :find element: 1 here, and 2 given"
                   (str (said '[:find ?a :strs a b :where [?a :manager _]]))))
      (is (re-find #":syms takes one name for each :find element"
                   (str (said '[:find [?a ?b] :syms a :where [?a :manager ?b]]))))
      (is (re-find #":keys names each position once"
                   (str (said '[:find ?a ?b :keys a a :where [?a :manager ?b]]))))
      (is (re-find #":keys takes a symbol for each :find element"
                   (str (said '[:find ?a :keys "a" :where [?a :manager _]]))))
      (is (re-find #":keys takes a symbol for each :find element"
                   (str (said '[:find ?a :keys [a] :where [?a :manager _]]))))
      (is (re-find #"Expected one of :keys, :strs and :syms"
                   (str (said '[:find ?a :keys a :strs a :where [?a :manager _]]))))
      (is (re-find #"go with rows or with the tuple form. The collection form gives a value"
                   (str (said '[:find [?a ...] :keys a :where [?a :manager _]]))))
      (is (re-find #"go with rows or with the tuple form. The scalar form gives a value"
                   (str (said '[:find ?a . :keys a :where [?a :manager _]]))))
      (is (re-find #"Unexpected or duplicate query section"
                   (str (said '[:find ?a :keys a :keys b :where [?a :manager _]]))))
      ;; A keyword after :keys starts a section, and no section has that name.
      (is (re-find #"Unexpected or duplicate query section"
                   (str (said '[:find ?a :keys :a :where [?a :manager _]])))))
    (testing "the element itself is checked as in rows"
      (is (= "Invalid :find term or unbound variable" (said '[:find [?x ...] :where [?a :manager _]])))
      (is (= "Invalid :find term or unbound variable" (said '[:find ?x . :where [?a :manager _]])))
      (is (= "Invalid :find term or unbound variable" (said '[:find [(median ?a) ...] :where [?a :manager _]]))))
    (testing "every refusal is an ex-info"
      (doseq [q ['[:find [?a ...] :where] '[:find [nil ...] :where [?a :manager _]]
                 '[:find [?a ...] . . :where [?a :manager _]] '[:find [. ...] :where [?a :manager _]]
                 '[:find [... ...] :where [?a :manager _]] '[:find ... . :where [?a :manager _]]
                 '[:find [?a .] :where [?a :manager _]] '[:find [?a ... ?b] :where [?a :manager ?b]]
                 '[:find ?a :keys :where [?a :manager _]] '[:find ?a :keys . :where [?a :manager _]]
                 '[:find ?a :keys ... :where [?a :manager _]] '[:keys a b :find ?a :where [?a :manager _]]
                 '[:find (pull ?a [:name]) . . :where [?a :manager _]]
                 '[:find [(pull ?a) ...] :where [?a :manager _]]]]
        (let [m (said q)]
          (is (and (string? m) (not (re-find #"^RAW" m))) (pr-str q m)))))))

(defn- relation-of
  "The query of plain rows that a query in another form shows."
  [query]
  (let [[find tail] (split-with (complement #{:with :in :where :keys :strs :syms}) (rest query))
        find (vec find)
        elements (cond
                   (= '. (peek find)) [(first find)]
                   (and (vector? (first find)) (= '... (peek (first find)))) [(ffirst find)]
                   (vector? (first find)) (first find)
                   :else find)
        tail (loop [out [] [x & more :as xs] tail]
               (cond
                 (empty? xs) out
                 (#{:keys :strs :syms} x) (recur out (drop-while (complement keyword?) more))
                 :else (recur (conj out x) more)))]
    (into (into [:find] elements) tail)))

(defn- names-of [query]
  (when-some [[kind & more] (seq (drop-while (complement #{:keys :strs :syms}) query))]
    (mapv (case kind :keys keyword :strs str identity) (take-while (complement keyword?) more))))

(defn- form-of [query]
  (let [find (vec (take-while (complement keyword?) (rest query)))]
    (cond
      (= '. (peek find)) :scalar
      (and (vector? (first find)) (= '... (peek (first find)))) :collection
      (vector? (first find)) :tuple
      :else :relation)))

(defn- shows?
  "Whether a value is what a form may show of these rows."
  [query rows shown]
  (let [names (names-of query)
        as-row (fn [m] (if names (mapv #(get m %) names) m))]
    (case (form-of query)
      :relation (= shown (into #{} (map #(zipmap names %)) rows))
      :collection (and (vector? shown) (= (count shown) (count rows))
                       (= (set shown) (into #{} (map first) rows)))
      :tuple (if (empty? rows) (nil? shown) (contains? rows (as-row shown)))
      :scalar (if (empty? rows) (nil? shown) (contains? rows [shown])))))

(def ^:private shaped
  [['[:find [?name ...] :where [_ :name ?name]]]
   ['[:find [?e ...] :where [?e :salary ?pay] [(> ?pay 100)]]]
   ['[:find ?name . :where [?e :name ?name] [?e :salary ?pay] [(> ?pay 150)]]]
   ['[:find (count ?e) . :where [?e :dept :sales]]]
   ['[:find [(count ?e) (sum ?pay) (max ?pay)] :where [?e :salary ?pay]]]
   ['[:find [?e ?name] :where [?e :name ?name] [?e :dept :sales]]]
   ['[:find ?e ?name :keys id name :where [?e :name ?name]]]
   ['[:find ?dept (count ?e) (sum ?pay) :strs dept heads pay :where [?e :dept ?dept] [?e :salary ?pay]]]
   ['[:find [?dept (count ?e)] :syms dept heads :where [?e :dept ?dept]]]
   ['[:find [(sum ?pay) ...] :with ?e :where [?e :salary ?pay]]]
   ['[:find [?dept ...] :where [?e :dept ?dept] (or [?e :tag "oncall"] [?e :manager _])]]
   ['[:find [?e ...] :in $ [?dept ...] :where [?e :dept ?dept]] [:sales :legal]]
   ['[:find ?pay . :in $ ?e :where [(get-else $ ?e :salary -1) ?pay]] 3]
   ['[:find [?pay ...] :where [?e :name _] [(get-else $ ?e :salary -1) ?pay]]]
   ['[:find [(pull ?e [:name :salary {:manager [:name]}]) ...] :where [?e :name _]]]
   ['[:find (pull ?e [:name :tag]) . :where [?e :dept :sales]]]
   ['[:find [(pull ?e [:name]) (pull ?m [:name :salary])] :where [?e :manager ?m] [?m :dept :sales]]]
   ['[:find (pull ?e [:name]) ?pay :keys who pay :where [?e :salary ?pay] [(< ?pay 120)]]]
   ['[:find [(pull ?m [:name :_manager]) (count ?e)] :keys boss reports :where [?e :manager ?m]]]
   ['[:find [?t ...] :where [_ :tag ?t]]]
   ['[:find ?on . :where [_ :active ?on]]]])

(defn- make-rng [seed]
  (let [state (volatile! (+ 31337 (* 7919 seed)))]
    (fn [n] (mod (quot (vswap! state #(mod (+ (* % 1103515245) 12345) 2147483648)) 65536) n))))

(defn- random-tx [rng]
  (let [e #(inc (rng 9))
        one (fn []
              (case (rng 14)
                0 [:db/add (e) :name (str "n" (rng 4))]
                1 [:db/retract (e) :name]
                (2 3) [:db/add (e) :salary (* 50 (rng 5))]
                4 [:db/retract (e) :salary]
                (5 6) [:db/add (e) :dept ([:sales :engineering :legal] (rng 3))]
                7 [:db/retract (e) :dept]
                8 [:db/add (e) :manager (e)]
                9 [:db/retract (e) :manager]
                10 [:db/add (e) :tag (["oncall" "lead" "new"] (rng 3))]
                11 [:db/retract (e) :tag (["oncall" "lead" "new"] (rng 3))]
                12 [:db/add (e) :active (zero? (rng 2))]
                [:db/retractEntity (e)]))]
    (vec (repeatedly (inc (rng 3)) one))))

(defn- twin [k] (keyword (str (name k) "-rows")))

(defn- register [db named]
  (reduce (fn [db [k query & inputs]]
            (-> (apply d/materialise db k query inputs)
                (as-> db (apply d/materialise db (twin k) (relation-of query) inputs))))
          db named))

(deftest random-edits-keep-each-form-in-step-with-its-rows
  (let [named (map-indexed (fn [i entry] (into [(keyword (str "s" i))] entry)) shaped)
        compared (volatile! 0)
        kept (volatile! 0)
        check (fn [label before db]
                (doseq [[k query & inputs] named]
                  (let [rows (d/view db (twin k))
                        shown (d/view db k)
                        fresh (apply d/q query db inputs)]
                    (vswap! compared inc)
                    (is (= rows (apply d/q (relation-of query) db inputs)) (pr-str label k))
                    (is (shows? query rows shown) (pr-str label k shown rows))
                    (is (shows? query rows fresh) (pr-str label k fresh rows))
                    (when before
                      (let [was-rows (d/view before (twin k))
                            was (d/view before k)]
                        ;; Rows that did not change show the identical value.
                        (when (identical? was-rows rows)
                          (vswap! kept inc)
                          (is (identical? was shown) (pr-str label k)))
                        ;; One row is shown for as long as it is among the rows.
                        (when (and (#{:scalar :tuple} (form-of query)) (some? was))
                          (let [names (names-of query)
                                row (cond (= :scalar (form-of query)) [was]
                                          names (mapv #(get was %) names)
                                          :else was)]
                            (when (contains? rows row)
                              (is (identical? was shown) (pr-str label k was shown))))))))))]
    (doseq [seed (range 24)]
      (let [rng (make-rng seed)
            start (d/empty-db schema)
            early (if (even? seed) (register start named) start)]
        (loop [db early i 0]
          (when (< i 40)
            (let [db (if (and (odd? seed) (= i 12)) (register db named) db)
                  ;; A snapshot rebuilds every view with its form.
                  db (if (and (= i 25) (zero? (mod seed 3))) (d/restore (d/snapshot db)) db)
                  next-db (d/db-with db (random-tx rng))]
              (when (contains? (:plans next-db) :s0)
                (check [seed i] (when (contains? (:plans db) :s0) db) next-db))
              (recur next-db (inc i)))))))
    (is (< 15000 @compared))
    (is (< 1000 @kept))))

(deftest a-view-shows-its-form
  (let [db (-> team
               (d/materialise :names '[:find [?name ...] :where [_ :name ?name]])
               (d/materialise :heads '[:find (count ?e) . :where [?e :dept :engineering]])
               (d/materialise :boss '[:find [?name ?pay] :keys name pay
                                      :where [?e :name ?name] [?e :salary ?pay] [(> ?pay 110000)]])
               (d/materialise :people '[:find ?e ?name :keys id name :where [?e :name ?name]])
               (d/materialise :legal '[:find ?e . :where [?e :dept :legal]])
               (d/materialise :maps '[:find [(pull ?e [:name :salary]) ...] :where [?e :dept :engineering]]))]
    (is (= #{"Maya" "Bob" "Nora"} (set (d/view db :names))))
    (is (vector? (d/view db :names)))
    (is (= 2 (d/view db :heads)))
    (is (= {:name "Maya" :pay 120000} (d/view db :boss)))
    (is (= #{{:id 101 :name "Maya"} {:id 102 :name "Bob"} {:id 103 :name "Nora"}} (d/view db :people)))
    (is (nil? (d/view db :legal)))
    (is (= #{{:db/id 101 :name "Maya" :salary 120000} {:db/id 102 :name "Bob" :salary 95000}}
           (set (d/view db :maps))))
    (testing "a transaction that leaves the rows alone leaves each value identical"
      (let [after (d/db-with db [[:db/add 103 :tag "new"]])]
        (doseq [k [:names :heads :boss :people :legal :maps]]
          (is (identical? (d/view db k) (d/view after k)) (str k)))))
    (testing "the report gives the rows that entered and left, whatever the form"
      (let [report (d/with db [[:db/add 104 :name "Omar"] [:db/add 104 :dept :engineering]])
            after (:db-after report)]
        (is (= {["Omar"] 1} (get-in report [:view-changes :names])))
        (is (= {[2] -1 [3] 1} (get-in report [:view-changes :heads])))
        (is (= {[104 "Omar"] 1} (get-in report [:view-changes :people])))
        (is (= 3 (d/view after :heads)))
        (is (= #{"Maya" "Bob" "Nora" "Omar"} (set (d/view after :names))))
        (is (contains? (d/view after :people) {:id 104 :name "Omar"}))
        ;; A map that stays is the same object in the new set and the new vector.
        (is (identical? (some #(when (= 101 (:id %)) %) (d/view db :people))
                        (some #(when (= 101 (:id %)) %) (d/view after :people))))
        (is (identical? (some #(when (= 101 (:db/id %)) %) (d/view db :maps))
                        (some #(when (= 101 (:db/id %)) %) (d/view after :maps))))
        (is (= 1 (get-in report [:work :maps :entities-pulled])))))
    (testing "a scalar goes to nil and comes back"
      (let [gone (d/db-with db [[:db/retract 101 :dept] [:db/retract 102 :dept]])
            back (d/db-with gone [[:db/add 102 :dept :engineering]])]
        (is (nil? (d/view gone :heads)))
        (is (= 1 (d/view back :heads)))))
    (testing "the row shown stays while it is among the rows"
      (let [db (d/materialise team :any '[:find ?name . :where [_ :name ?name]])
            shown (d/view db :any)
            more (d/db-with db [{:db/id 104 :name "Aaron"} {:db/id 105 :name "Zed"}])
            id (ffirst (d/q '[:find ?e :in $ ?n :where [?e :name ?n]] db shown))
            left (d/db-with more [[:db/retract id :name shown]])]
        (is (= shown (d/view more :any)))
        (is (not= shown (d/view left :any)))
        (is (contains? #{"Maya" "Bob" "Nora" "Aaron" "Zed"} (d/view left :any)))))))

(deftest a-view-clause-reads-the-rows-behind-a-form
  (let [db (-> team
               (d/materialise :rich '[:find [?e ...] :where [?e :salary ?pay] [(> ?pay 100000)]])
               (d/materialise :top '[:find ?e ?pay :keys id pay :where [?e :salary ?pay] [(> ?pay 100000)]])
               (d/materialise :rich-names '[:find [?name ...] :where [(:view :rich) ?e] [?e :name ?name]])
               (d/materialise :top-depts '[:find ?dept . :where [(:view :top) ?e _] [?e :dept ?dept] [?e :name "Nora"]]))]
    (is (= #{"Maya" "Nora"} (set (d/view db :rich-names))))
    (is (= :sales (d/view db :top-depts)))
    (let [after (d/db-with db [[:db/add 102 :salary 130000]])]
      (is (= #{"Maya" "Nora" "Bob"} (set (d/view after :rich-names))))
      (is (= (set (d/q '[:find [?name ...] :where [(:view :rich) ?e] [?e :name ?name]] after))
             (set (d/view after :rich-names)))))
    (is (re-find #"View still has dependents" (message #(d/drop-view db :rich))))
    (is (= #{:top :top-depts} (set (keys (:plans (-> db (d/drop-view :rich-names) (d/drop-view :rich)))))))))

(deftest a-derived-attribute-needs-plain-rows
  (doseq [q ['[:find [?e ...] :where [?e :name _]]
             '[:find [?e ?pay] :where [?e :salary ?pay]]
             '[:find ?e . :where [?e :name _]]
             '[:find ?e ?pay :keys e pay :where [?e :salary ?pay]]]]
    (is (re-find #"A derived attribute is made of \[entity value\] rows"
                 (str (message #(d/derive team :pay {:type :int} q))))
        (pr-str q)))
  ;; The database is as it was, and the name is free.
  (is (= #{[102 95000]} (d/q '[:find ?e ?p :where [?e :pay2 ?p] [(< ?p 100000)]]
                             (d/derive team :pay2 {:type :int} '[:find ?e ?pay :where [?e :salary ?pay]])))))

(deftest explain-names-the-form
  (let [db (-> team
               (d/materialise :names '[:find [?name ...] :where [_ :name ?name]])
               (d/materialise :boss '[:find [?name ?pay] :keys name pay :where [?e :name ?name] [?e :salary ?pay]])
               (d/materialise :plain '[:find ?name :where [_ :name ?name]])
               (d/materialise :none '[:find ?e . :where [?e :dept :legal]]))]
    (is (= :collection (:form (d/explain db :names))))
    (is (= 3 (:rows (d/explain db :names))))
    (is (= {:form :tuple :names [:name :pay] :rows 3}
           (select-keys (d/explain db :boss) [:form :names :rows])))
    (is (not (contains? (d/explain db :plain) :form)))
    (is (= {:form :scalar :rows 0} (select-keys (d/explain db :none) [:form :rows])))
    (is (thrown? ExceptionInfo (d/explain db :absent)))
    (is (thrown? ExceptionInfo (d/view db :absent)))
    ;; A scalar view that shows nil is still a view, and can be dropped.
    (is (nil? (d/view db :none)))
    (is (not (contains? (:plans (d/drop-view db :none)) :none)))
    ;; A name that showed a form shows rows when it is registered again as rows.
    (let [plain '[:find ?name :where [_ :name ?name]]
          again (d/materialise (d/drop-view db :names) :names plain)]
      (is (set? (d/view again :names)))
      (is (= (d/q plain again) (d/view again :names)))
      (is (vector? (d/view db :names))))))

(deftest a-snapshot-keeps-the-form
  (let [db (-> team
               (d/materialise :names '[:find [?name ...] :where [_ :name ?name]])
               (d/materialise :heads '[:find (count ?e) . :where [?e :dept :engineering]])
               (d/materialise :people '[:find ?e ?name :strs id name :where [?e :name ?name]]))
        again (d/restore (d/snapshot db))]
    (is (= (set (d/view db :names)) (set (d/view again :names))))
    (is (= 2 (d/view again :heads)))
    (is (= (d/view db :people) (d/view again :people)))
    (is (= 3 (d/view (d/db-with again [[:db/add 9 :dept :engineering]]) :heads)))))

(defn- chain [n]
  (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref}})
             (mapv (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i n) (assoc :leader (inc i))))
                   (range 1 (inc n)))))

(defn- levels [m] (loop [m m n 0] (if (map? m) (recur (:leader m) (inc n)) n)))

(deftest a-fresh-collection-of-maps-is-not-hashed
  ;; Rows of maps are a set, and a set hashes each map down its whole depth.
  ;; A collection and a single row are read off the IDs and hash nothing.
  (let [db (chain 20000)
        ids (vec (range 1 21))
        deep "A pulled map nests too deep for a row"]
    (is (re-find (re-pattern deep)
                 (str (message #(d/q '[:find (pull ?e [:name {:leader ...}]) :in $ [?e ...] :where [?e :name _]]
                                     db ids)))))
    (let [maps (d/q '[:find [(pull ?e [:name {:leader ...}]) ...] :in $ [?e ...] :where [?e :name _]] db ids)]
      (is (= 20 (count maps)))
      (is (= (range 20000 19980 -1) (map levels maps))))
    (is (= 19999 (levels (d/q '[:find (pull ?e [:name {:leader ...}]) . :where [?e :name "p2"]] db))))
    (is (= 19998 (levels (first (d/q '[:find [(pull ?e [:name {:leader ...}]) ?n]
                                       :where [?e :name ?n] [(= ?n "p3")]]
                                     db)))))
    ;; A view keeps rows of maps and compares them, so the limit holds there.
    (is (re-find (re-pattern deep)
                 (str (message #(d/materialise db :deep
                                               '[:find [(pull ?e [:name {:leader ...}]) ...]
                                                 :in $ [?e ...] :where [?e :name _]]
                                               ids)))))))
