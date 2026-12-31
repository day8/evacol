(ns evacol.live-test
  "Exercise the adapter contract. The integration suite uses real frames."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.shared :as shared]
            [evacol.transition :as transition]))

(defn- handed
  "The changes kept for a reader of parent that leads to child, or nil
   when none are kept."
  [parent child]
  (some-> (transition/handoff parent child) transition/changes))

(defn- reaction [compute]
  (let [close (volatile! nil)
        base {:make-derived-value (fn [_ f] (fn [x] (f x)))
              :add-on-dispose! (fn [_ f] (vreset! close f))
              :dispose! (fn [_] (@close))}
        adapter (live/adapter base)]
    (is (identical? adapter (live/adapter base)))
    (is (identical? adapter (live/adapter adapter)))
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(defn- example []
  (-> (d/empty-db {:team {:type :string} :salary {:type :int} :other {:type :boolean}})
      (d/db-with [{:db/id 1 :team "A" :salary 20}
                  {:db/id 2 :team "A" :salary 40}
                  {:db/id 3 :team "B" :salary 50}])
      (d/derive :bonus {:type :double}
                '[:find ?e ?b :where [?e :salary ?s] [(/ ?s 10) ?b]])
      (d/materialise :eligible
                     '[:find ?e ?t :where [?e :bonus ?b] [(>= ?b 4)] [?e :team ?t]])))

(deftest live-indexes-and-durable-sources
  (let [db (example)]
    (doseq [query ['[:find ?e ?peer :where [?e :team ?t] [?peer :team ?t] [(not= ?e ?peer)]]
                   '[:find ?e ?peer :where [?e :team ?t] [(:view :eligible) ?peer ?t]]
                   '[:find ?t (sum ?b) :with ?e :where [?e :team ?t] [?e :bonus ?b]]
                   '[:find ?t (count ?e) :where [?e :team ?t]]]]
      (let [handler (live/query [] query)
            [read! close!] (reaction #(handler % [:lookup]))
            initial (read! db)
            skipped (d/db-with db [{:db/id 1 :other true}])]
        (is (= initial (d/q query db)))
        (is (identical? initial (read! skipped)))
        (is (= 1 (:skips (live/status read!))))
        (let [last-db (reduce (fn [before tx]
                                (let [child (d/db-with before tx)]
                                  (is (= (d/q query child) (read! child)))
                                  child))
                              skipped
                              [[{:db/id 1 :team "B" :salary 45} {:db/id 2 :team "C"}]
                               [[:db/retractEntity 3] [:db/add 2 :team "B"]]
                               [{:db/id 1 :salary 25 :team "A"}]])]
          (is (= 3 (:advances (live/status read!))))
          (let [answer (read! last-db)]
            (is (identical? answer (read! (d/restore (d/snapshot last-db)))))
            (is (= 2 (:builds (live/status read!)))))
          (is (= #{} (read! nil)))
          (is (nil? (live/status read!)))
          (is (= initial (read! db)))
          (close!)
          (is (nil? (live/status read!)))
          (is (= initial (read! db)))
          (is (nil? (handed db (d/db-with db [{:db/id 1 :other true}])))))))))

;; Every test wraps its adapter when it runs, so no adapter is wrapped while
;; the test namespaces load. This is the one place that sees what a handler
;; does in an application that never called live/adapter.
(def ^:private warned-before-any-adapter
  (let [handler (live/query [] '[:find ?e :where [?e :team "B"]])
        db (example)
        calls (volatile! [])
        prior (.-warn js/console)]
    (try
      (set! (.-warn js/console) (fn [msg] (vswap! calls conj msg)))
      (dotimes [_ 2] (handler db [:team]))
      @calls
      (finally (set! (.-warn js/console) prior)))))

(deftest warn-once-for-unmanaged-queries-while-no-adapter-is-wrapped
  (if ^boolean goog.DEBUG
    (do (is (= 1 (count warned-before-any-adapter)))
        (is (re-find #"live/query is running a fresh query outside a managed reaction\. Wrap .* with live/adapter"
                     (str (first warned-before-any-adapter)))))
    (is (empty? warned-before-any-adapter))))

;; rf/compute-sub calls a handler with no reaction under any adapter. Once an
;; adapter is wrapped, the advice to wrap one would be wrong.
(deftest no-warning-for-unmanaged-queries-once-an-adapter-is-wrapped
  (let [handler (live/query [] '[:find ?e :where [?e :team "B"]])
        [read! close!] (reaction #(handler % [:team]))
        db (example)
        calls (volatile! [])
        prior (.-warn js/console)]
    (try
      (set! (.-warn js/console) (fn [msg] (vswap! calls conj msg)))
      (is (= #{} (handler nil [:team])))
      (is (= #{[3]} (read! db)))
      (dotimes [_ 2] (is (= #{[3]} (handler db [:team]))))
      (is (empty? @calls))
      (finally (set! (.-warn js/console) prior) (close!)))))

;; A handler has no state of its own with no reaction, as the second query
;; of a composite handler and in a reaction that was closed. It then answers
;; with d/q. With the build option live-only it answers with live/once, which
;; builds the view, reads it and lets it go. The tests are one compile, which
;; does not set the option, so they call the handler for the first of these
;; and the function for the second.
(def ^:private once @#'live/once)

(def ^:private unowned
  [['[:find ?e :in $ ?t :where [?e :team ?t]] ["A"]]
   ['[:find ?e ?peer :where [?e :team ?t] [?peer :team ?t] [(not= ?e ?peer)]] []]
   ['[:find ?e ?peer :where [?e :team ?t] [(:view :eligible) ?peer ?t]] []]
   ['[:find ?t (sum ?b) :with ?e :where [?e :team ?t] [?e :bonus ?b]] []]
   ['[:find [(pull ?peer [:team :salary]) ...] :in $ ?t :where [?e :team ?t] [?peer :team ?t]] ["A"]]
   ['[:find ?s ?e :in $ ?t :where [?e :team ?t] [?e :salary ?s] :order-by [?s :desc] :limit 1] ["A"]]])

(defn- held
  "What is kept for a database outside its value: an index of :team, an
   index of the view :eligible, and a reader."
  [db]
  [(some? ((shared/lookup db) :team [1])) (some? ((shared/lookup db) :eligible [1]))
   (transition/observed? db)])

(deftest a-handler-with-no-state-of-its-own-keeps-nothing
  (let [db (example)
        nothing [false false false]
        holder (live/query [] '[:find ?e :where [?e :salary ?s] [(> ?s 45)]])
        indexed (volatile! 0)]
    (doseq [[query args] unowned]
      (let [handler (live/query [] query)
            query-v (into [:sub] args)
            fresh (apply d/q query db args)
            [read! close!] (reaction #(handler % query-v))
            answer (read! db)
            status (live/status read!)
            kept (held db)]
        (is (peek kept))
        (is (every? #(= 1 %) (keep :readers (:indexes status))))
        (when (some true? (pop kept)) (vswap! indexed inc))
        ;; With no reaction, beside a reaction that reads the same query.
        (dotimes [_ 20]
          (is (= fresh (handler db query-v)))
          (is (= answer (once db query args))))
        (is (= status (live/status read!)))
        ;; As the second query of a composite handler.
        (let [[both! close-both!] (reaction (fn [x] [(holder x [:holder]) (handler x query-v) (once x query args)]))]
          (dotimes [_ 20] (is (= [#{[3]} fresh answer] (both! db))))
          (is (= {:builds 1 :advances 0 :skips 0 :indexes []} (live/status both!)))
          (close-both!))
        (is (= status (live/status read!)))
        (is (= kept (held db)))
        (close!)
        (is (= nothing (held db)))
        ;; In the reaction that was closed, and with no reaction and no reader.
        (dotimes [_ 20]
          (is (= fresh (read! db) (handler db query-v)))
          (is (= answer (once db query args))))
        (is (nil? (live/status read!)))
        (is (= nothing (held db)))
        (let [child (d/db-with db [{:db/id 1 :other true}])]
          (is (= nothing (held child)))
          (is (nil? (transition/handoff db child))))
        ;; An index that a call had kept would have a second reader here.
        (let [[again! close-again!] (reaction #(handler % query-v))]
          (is (= answer (again! db)))
          (is (= status (live/status again!)))
          (close-again!))
        (is (= nothing (held db)))))
    ;; Most of the queries read an index, so there was one to keep.
    (is (<= 4 @indexed))))

(deftest a-view-built-for-one-read-answers-as-a-first-read-does
  ;; Where d/q and a view part: the order of a collection that the query
  ;; gives no order, a map that a recursive pattern nests too deep for a
  ;; row, a row derived in more ways than a number counts exactly, and a
  ;; value that is no entity ID in a pulled row that a scalar does not show.
  ;; live/once answers and refuses as the first read of a reaction does, and
  ;; the handler with no state of its own as d/q does.
  (let [db (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref} :score {:type :int}})
                      (into [{:db/id 2 :score 3} {:db/id 3 :score -1}]
                            (map (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i 20000) (assoc :leader (inc i)))))
                            (range 1 20001)))
        cards '[:find [(pull ?e [:name]) ...] :in $ [?e ...] :where [?e :name _]]
        ids (vec (range 1 20))
        managed (fn [query args]
                  (let [handler (live/query [] query)
                        [read! close!] (reaction #(handler % (into [:sub] args)))]
                    (try (read! db) (finally (close!)))))
        unmanaged (fn [query args] ((live/query [] query) db (into [:sub] args)))
        shown (managed cards [ids])]
    (is (= 19 (count shown)))
    (is (= shown (once db cards [ids])))
    (is (= (d/q cards db ids) (unmanaged cards [ids])))
    (is (= (set shown) (set (unmanaged cards [ids]))))
    (doseq [[refused query args answer?]
            [[#"A pulled map nests too deep for a row"
              '[:find (pull ?e [:name {:leader ...}]) . :in $ ?e :where [?e :name _]] [1] map?]
             ;; Each or-join is true once for every entity with a name.
             [#"Weight overflow"
              (into '[:find ?e :where [?e :name "p1"]] (repeat 4 '(or-join [?e] [?x :name _]))) [] #(= #{[1]} %)]
             [#"A pulled variable must be bound to entity IDs"
              '[:find (pull ?s [:name]) . :where [?e :score ?s]] [] #(= {:db/id 3 :name "p3"} %)]]]
      (is (thrown-with-msg? js/Error refused (managed query args)))
      (is (thrown-with-msg? js/Error refused (once db query args)))
      (is (answer? (unmanaged query args)) (str refused)))))

(deftest nested-computations-never-borrow-another-answer
  (let [names (live/query [] '[:find ?t :where [?e :team ?t]])
        above (live/query [] '[:find ?e :in $ ?n :where [?e :salary ?s] [(> ?s ?n)]])
        [read! close!] (reaction (fn [db] [(above db [:above 30]) (above db [:above 45])
                                           (names db [:names])]))
        db (example)]
    (is (= [#{[2] [3]} #{[3]} #{["A"] ["B"]}] (read! db)))
    (is (= [#{[1] [2] [3]} #{[1] [3]} #{["A"] ["B"]}]
           (read! (d/db-with db [{:db/id 1 :salary 60}]))))
    (close!)))

(deftest queries-with-equal-rows-in-one-reaction-each-show-their-own-form
  ;; Only the first query of a composite handler has the reaction's state.
  ;; The rows of a later one may equal the rows that state holds, and the
  ;; value shown for those rows is of the first query's form of :find. So a
  ;; later query starts from no earlier state, as d/q and as live/once.
  (let [db (example)
        collection '[:find [?e ...] :where [?e :team "B"]]
        scalar '[:find ?e . :where [?e :team "B"]]
        relation '[:find ?e :where [?e :team "B"]]
        shown {collection [3] scalar 3 relation #{[3]}}]
    (doseq [order [[collection scalar relation] [scalar collection relation] [relation scalar collection]]]
      (let [handlers (mapv #(live/query [] %) order)
            expected (mapv shown order)
            [read! close!] (reaction (fn [x] (mapv #(% x [:sub]) handlers)))
            [once! close-once!] (reaction (fn [x] (into [((first handlers) x [:sub])]
                                                         (map #(once x % []))
                                                         (rest order))))
            child (d/db-with db [{:db/id 1 :other true}])]
        (is (= expected (read! db) (once! db)))
        (is (= expected (read! child) (once! child)))
        (close!)
        (close-once!)))))

(deftest failed-update-releases-the-previous-snapshot
  (let [handler (live/query [] '[:find ?ratio :where [?e :salary ?s] [(/ 1 ?s) ?ratio]])
        [read! close!] (reaction #(handler % [:ratio]))
        db (example)
        answer (read! db)
        broken (d/db-with db [{:db/id 1 :salary 0}])]
    (is (thrown? js/Error (read! broken)))
    (is (nil? (live/status read!)))
    (is (nil? (handed db broken)))
    (is (= answer (read! db)))
    (close!)))

(def ^:private by-team '[:find ?e :in $ ?t :where [?e :team ?t]])

(defn- on-team [t]
  (let [handler (live/query [] by-team)]
    (reaction #(handler % [:team t]))))

(defn- readers [r] (get-in (live/status r) [:indexes 0 :readers]))
(defn- team-index [db] ((shared/lookup db) :team [1]))

(deftest shared-by-relation-and-key-until-final-release
  (let [db (example)
        [a close-a!] (on-team "A")
        [b close-b!] (on-team "B")]
    (is (= #{[1] [2]} (a db)))
    (let [first-index (team-index db)
          sibling (d/db-with db [{:db/id 2 :other true}])]
      (is (= #{[3]} (b sibling)))
      (is (identical? first-index (team-index sibling)))
      (is (= 2 (readers a) (readers b)))
      (let [left (d/db-with db [{:db/id 1 :team "B"}])
            right (d/db-with sibling [{:db/id 3 :team "A"}])]
        (is (= #{[2]} (a left)))
        (is (= 1 (readers a) (readers b)))
        (is (= #{} (b right)))
        (is (nil? (team-index db)))
        (is (not (identical? (team-index right) (team-index left))))
        (is (= #{[1] [3]} (b left)))
        (is (nil? (team-index right)))
        (is (= 2 (readers a)))
        (close-b!)
        (is (= 1 (readers a)))
        (close-a!)
        (is (nil? (team-index left)))))))

(deftest reader-counts-follow-a-stream-and-return-to-zero
  ;; Three live queries read one index of :team. A transaction that leaves
  ;; :team as it is moves none of them to another index, and one that
  ;; changes it moves each as it reads. An index is counted once for each
  ;; reader on its value of the attribute, and no value keeps an index
  ;; once its last reader has closed.
  (let [counts #(select-keys (live/status %) [:builds :advances :skips])
        d0 (example)
        [a close-a!] (on-team "A")
        [b close-b!] (on-team "B")
        [c close-c!] (on-team "A")]
    (is (= #{[1] [2]} (a d0) (c d0)))
    (is (= #{[3]} (b d0)))
    (is (= 3 (readers a) (readers b) (readers c)))
    ;; Each transaction is made after a reader has seen the value before
    ;; it, so that the reader is handed the changes and builds nothing.
    (let [first-index (team-index d0)
          d1 (d/db-with d0 [{:db/id 1 :other true}])
          shown (a d1)
          _ (is (= #{[3]} (b d1)))
          d2 (d/db-with d1 [{:db/id 3 :salary 55}])]
      ;; :team is untouched, so a and b stay on the index they hold while
      ;; c still reads the first value.
      (is (identical? shown (a d2)))
      (is (= #{[3]} (b d2)))
      (is (= 3 (readers a) (readers b) (readers c)))
      (is (identical? first-index (team-index d2)))
      (is (= {:builds 1 :advances 0 :skips 2} (counts a) (counts b)))
      ;; :team changes. Each reader moves when it reads.
      (let [d3 (d/db-with d2 [{:db/id 1 :team "B"}])]
        (is (= #{[2]} (a d3)))
        (is (= 1 (readers a)))
        (is (= 2 (readers b) (readers c)))
        (is (= #{[1] [3]} (b d3)))
        (is (= 2 (readers a) (readers b)))
        (is (= 1 (readers c)))
        (is (identical? first-index (team-index d0)))
        ;; c catches up over three transactions and lets the first index go.
        (is (= #{[2]} (c d3)))
        (is (= {:builds 1 :advances 1 :skips 0} (counts c)))
        (is (= 3 (readers a) (readers b) (readers c)))
        (is (every? nil? (map team-index [d0 d1 d2])))
        (let [d4 (d/db-with d3 [{:db/id 2 :other true} {:db/id 2 :salary 45}])]
          (is (= #{[2]} (a d4) (c d4)))
          (is (= #{[1] [3]} (b d4)))
          (is (= 3 (readers a) (readers b) (readers c)))
          (close-b!)
          (is (= 2 (readers a) (readers c)))
          (let [[b close-b!] (on-team "B")
                _ (is (= #{[1] [3]} (b d4)))
                _ (is (= 3 (readers a) (readers b) (readers c)))
                d5 (d/db-with d4 [{:db/id 2 :team "C"}])]
            (is (= #{} (a d5)))
            (is (= {:builds 1 :advances 2 :skips 3} (counts a)))
            (is (= 1 (readers a)))
            (is (= 2 (readers b) (readers c)))
            (close-a!)
            (is (nil? (team-index d5)))
            (is (some? (team-index d4)))
            (close-b!)
            (is (= 1 (readers c)))
            (close-c!)
            (is (every? nil? (map team-index [d0 d1 d2 d3 d4 d5])))))))))

(deftest durable-and-explicit-indexes-do-not-need-a-private-copy
  (let [db (d/materialise (example) :a by-team "A")
        [read! close!] (on-team "B")
        child (do (is (= #{[3]} (read! db)))
                  (d/db-with db [{:db/id 2 :team "B"}]))]
    (is (= #{[2] [3]} (read! child)))
    (is (= [{:owner :database :keys 2}] (:indexes (live/status read!))))
    (is (= #{[1]} (d/view child :a)))
    (let [detached (d/drop-view child :a)]
      (is (= #{[2] [3]} (read! detached)))
      (is (= 1 (readers read!)))
      (close!)
      (is (nil? (team-index detached)))
      (is (some? (team-index child)))))
  (let [db (d/empty-db {:team {:type :string :index? true}})
        [read! close!] (on-team "A")]
    (is (= #{} (read! db)))
    (is (= [] (:indexes (live/status read!))))
    (close!)))

(deftest different-keys-on-one-named-relation
  (let [db (example)
        team (live/query [] '[:find ?e :in $ ?t :where [(:view :eligible) ?e ?t]])
        person (live/query [] '[:find ?t :in $ ?e :where [(:view :eligible) ?e ?t]])
        [a close-a!] (reaction #(team % [:q "A"]))
        [b close-b!] (reaction #(person % [:p 3]))]
    (is (= #{[2]} (a db)))
    (is (= #{["B"]} (b db)))
    (is (= 1 (readers a) (readers b)))
    (close-a!)
    (is (nil? ((shared/lookup db) :eligible [1])))
    (is (some? ((shared/lookup db) :eligible [0])))
    (close-b!)
    (is (nil? ((shared/lookup db) :eligible [0])))))

(deftest failed-activation-does-not-acquire-an-index
  (let [db (example)
        handler (live/query [] '[:find ?x :in $ ?t :where [?e :team ?t] [(/ ?e 0) ?x]])
        [read! close!] (reaction #(handler % [:fail "A"]))]
    (is (thrown? js/Error (read! db)))
    (is (nil? (team-index db)))
    (is (nil? (live/status read!)))
    (close!)))

(deftest catch-up-is-bounded-and-branch-local
  (let [db (example)
        [a close-a!] (on-team "A")
        [b close-b!] (on-team "B")
        initial (a db)]
    (is (= #{[3]} (b db)))
    (let [child (d/db-with db [{:db/id 1 :team "B"}])
          _ (is (= #{[1] [3]} (b child)))
          reverted (d/db-with child [{:db/id 1 :team "A"}])
          fork (d/db-with child [{:db/id 2 :team "B"}])]
      (is (= {} (handed db reverted)))
      (is (identical? initial (a reverted)))
      (is (= 2 (:last-batches (live/status a))))
      (is (= 1 (:skips (live/status a))))
      (is (= #{[1] [2] [3]} (b fork)))
      (is (= 1 (:last-batches (live/status b))))
      (is (= #{} (a fork)))
      (is (= 2 (:builds (live/status a))))
      (is (= 2 (readers b)))
      (let [versions (vec (reductions (fn [d i] (d/db-with d [{:db/id 1 :team (str i)}]))
                                      fork (range 9)))]
        (is (= #{} (a (versions 8))))
        (is (= 8 (:last-batches (live/status a))))
        (is (= #{[2] [3]} (b (versions 9))))
        (is (= 2 (:builds (live/status b))))
        (is (nil? (handed fork (versions 8))))))
    (close-a!)
    (close-b!)))

(deftest skipped-updates-cross-empty-state-and-honour-the-edit-budget
  (let [db (d/db-with (d/empty-db {:team {:type :string}}) [{:db/id 1 :team "A"}])
        [a close!] (on-team "A")]
    (is (= #{[1]} (a db)))
    (let [cleared (d/db-with db [[:db/retractEntity 1]])
          added (d/db-with cleared [{:db/id 2 :team "A"}])]
      (is (= #{[2]} (a added)))
      (is (= 2 (:last-batches (live/status a))))
      (let [large (d/db-with added (mapv #(hash-map :db/id % :team "A") (range 3 260)))
            last-db (d/db-with large [[:db/retractEntity 3]])]
        (is (some? (handed added large)))
        (is (nil? (handed added last-db)))
        (is (= (d/q by-team last-db "A") (a last-db)))
        (is (= 2 (:builds (live/status a))))
        (close!)
        (is (not (transition/observed? last-db)))))))

(deftest staggered-readers-of-a-changing-named-view
  ;; A shared right-side lookup has different left bindings in each plan.
  ;; Compare skipped batches and branched history against fresh evaluations.
  (let [q '[:find ?e ?peer :in $ ?minimum
            :where [?e :salary ?s] [(>= ?s ?minimum)] [?e :team ?t]
                   [(:view :eligible) ?peer ?t] [(not= ?e ?peer)]]
        handler (live/query [] q)
        [fast release-fast!] (reaction #(handler % [:eligible 20]))
        [slow release-slow!] (reaction #(handler % [:eligible 40]))
        start (example)]
    (is (= (d/q q start 20) (fast start)))
    (is (= (d/q q start 40) (slow start)))
    (let [end (reduce
               (fn [parent i]
                 (let [db (if (zero? (mod i 23)) start parent)
                       child (d/db-with db [{:db/id (inc (mod i 7))
                                             :team (if (odd? i) "A" "B")
                                             :salary (+ 10 (mod (* i 13) 47))}])]
                   (is (= (d/q q child 20) (fast child)))
                   (when (zero? (mod i 5))
                     (is (= (d/q q child 40) (slow child)))
                     (is (= 2 (readers slow) (readers fast))))
                   child))
               start (range 101))]
      (is (= 5 (:last-batches (live/status slow))))
      (release-fast!)
      (is (= 1 (readers slow)))
      (release-slow!)
      (is (nil? ((shared/lookup end) :eligible [1]))))))

(deftest a-collection-argument-shares-and-releases-the-index
  ;; A live query whose argument is a collection reads the same index as
  ;; one whose argument is a single value.
  (let [db (example)
        handler (live/query [] '[:find ?e :in $ [?t ...] :where [?e :team ?t]])
        [both close-both!] (reaction #(handler % [:teams ["A" "B"]]))
        [none close-none!] (reaction #(handler % [:teams []]))
        [a close-a!] (on-team "A")]
    (is (= #{[1] [2] [3]} (both db)))
    (is (= #{[1] [2]} (a db)))
    (is (= #{} (none db)))
    (is (identical? (team-index db) ((shared/lookup db) :team [1])))
    (is (= 3 (readers both) (readers a) (readers none)))
    (let [child (d/db-with db [{:db/id 1 :team "C"} {:db/id 4 :team "B"}])]
      (is (= #{[2] [3] [4]} (both child)))
      (is (= #{[2]} (a child)))
      (is (= #{} (none child)))
      (is (= 1 (:advances (live/status both))))
      (is (= 1 (:builds (live/status both))))
      (is (nil? (team-index db)))
      (is (= 3 (readers both)))
      (close-a!)
      (close-none!)
      (is (= 1 (readers both)))
      (is (= #{[2] [3] [4]} (both child)))
      (close-both!)
      (is (nil? (team-index child))))))

(deftest equal-collections-of-any-type-keep-one-view
  ;; A subscription may build its argument afresh on every run. A list, a
  ;; lazy sequence and a vector with the same elements are one argument, so
  ;; the reaction keeps its view and advances it.
  (let [db (example)
        query '[:find ?e :in $ [?t ...] :where [?e :team ?t]]
        handler (live/query [] query)
        argument (volatile! ["A" "B"])
        [read! close!] (reaction #(handler % [:teams @argument]))]
    (is (= #{[1] [2] [3]} (read! db)))
    (let [end (reduce (fn [before [i same]]
                        (let [child (d/db-with before [{:db/id (+ 10 i) :team (if (odd? i) "A" "C")}])]
                          (vreset! argument same)
                          (is (= (d/q query child ["A" "B"]) (read! child)) (pr-str same))
                          (is (= 1 (:builds (live/status read!))) (pr-str same))
                          (is (= (inc i) (:advances (live/status read!))) (pr-str same))
                          child))
                      db
                      (map-indexed vector [(list "A" "B") (map identity ["A" "B"]) (concat ["A"] ["B"])
                                           (seq ["A" "B"]) (subvec ["x" "A" "B"] 1) ["A" "B"]]))]
      (is (= #{[1] [2] [3] [11] [13] [15]} (read! end)))
      (close!)
      (is (nil? (team-index end))))))

(deftest a-live-query-with-an-or-follows-edits-and-lets-go
  (let [db (example)
        query '[:find ?e ?peer :in $ [?t ...]
                :where [?e :team ?t]
                (or-join [?e ?peer] (and [?e :team ?x] [?peer :team ?x] [(not= ?e ?peer)])
                         (and [?peer :salary ?s] [(> ?s 45)] [(not= ?e ?peer)]))]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:peers ["A" "C"]]))
        fresh #(d/q query % ["A" "C"])]
    (is (= #{[1 2] [2 1] [1 3] [2 3]} (read! db) (fresh db)))
    ;; The first pattern and the pattern in the first branch read one index.
    (is (= 1 (count (:indexes (live/status read!)))))
    (let [last-db (reduce (fn [before tx]
                            (let [child (d/db-with before tx)]
                              (is (= (fresh child) (read! child)) (pr-str tx))
                              child))
                          db
                          [[{:db/id 3 :team "C" :salary 40}]
                           [{:db/id 4 :team "C" :salary 90}]
                           [[:db/retractEntity 1]]
                           [{:db/id 2 :team "B"} {:db/id 4 :salary 10}]
                           [{:db/id 5 :team "A" :salary 46} {:db/id 6 :team "A"}]])]
      (is (= 5 (:advances (live/status read!))))
      (is (= 1 (:builds (live/status read!))))
      (is (some? (team-index last-db)))
      (close!)
      (is (nil? (team-index last-db)))
      (is (nil? (live/status read!))))))

(deftest a-live-query-follows-a-recursive-pull-of-some-hundred-levels
  (let [db (d/db-with (d/empty-db {:name {:type :string} :leader {:type :ref}})
                      (mapv (fn [i] (cond-> {:db/id i :name (str "p" i)} (< i 300) (assoc :leader (inc i))))
                            (range 1 301)))
        query '[:find (pull ?e [:name {:leader ...}]) :in $ [?e ...] :where [?e :name _]]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:up [1]]))
        far (fn [rows] (loop [m (ffirst rows)] (if-some [above (:leader m)] (recur above) m)))
        initial (read! db)
        child (d/db-with db [[:db/add 300 :name "end"]])
        now (read! child)]
    (is (= (d/q query db [1]) initial))
    (is (= "p300" (:name (far initial))))
    (is (= "end" (:name (far now))))
    (is (= (d/q query child [1]) now))
    (is (= 1 (get-in (live/status read!) [:last-work :entities-pulled])))
    ;; A database that no handoff leads to is read afresh, and an equal
    ;; result is the object the reaction already gave.
    (is (identical? now (read! (d/restore (d/snapshot child)))))
    (close!)))

(deftest a-live-query-with-a-pulled-column-follows-edits-and-lets-go
  (let [db (example)
        query '[:find (pull ?e [:team :salary :bonus]) :in $ [?e ...]
                :where [(get-else $ ?e :salary 0) ?s] [(< ?s 100)]]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:cards [1 2 9]]))
        fresh #(d/q query % [1 2 9])
        initial (read! db)
        skipped (d/db-with db [{:db/id 1 :other true}])
        card (fn [rows e] (ffirst (filter #(= e (:db/id (first %))) rows)))]
    (is (= #{[{:db/id 1 :team "A" :salary 20 :bonus 2}] [{:db/id 2 :team "A" :salary 40 :bonus 4}]
             [{:db/id 9}]}
           initial (fresh db)))
    ;; No clause and no pattern reads :other, so the reaction does no work.
    (is (identical? initial (read! skipped)))
    (is (= 1 (:skips (live/status read!))))
    (let [last-db (reduce (fn [before tx]
                            (let [was (read! before)
                                  child (d/db-with before tx)
                                  now (read! child)]
                              (is (= (fresh child) now) (pr-str tx))
                              ;; The map of an entity that no fact changed is the same object.
                              (when-not (some #{2} (map second tx))
                                (is (identical? (card was 2) (card now 2)) (pr-str tx)))
                              child))
                          skipped
                          [[[:db/add 1 :salary 30]]
                           [[:db/add 9 :team "C"]]
                           [[:db/add 3 :salary 60]]
                           [[:db/add 9 :salary 500]]
                           [[:db/retractEntity 1] [:db/add 9 :salary 50]]
                           [[:db/add 2 :team "B"]]])]
      ;; Entity 3 is not among the inputs, but a salary is read by the clauses.
      (is (= 6 (:advances (live/status read!))))
      (is (= 1 (:builds (live/status read!))))
      (close!)
      (is (nil? (live/status read!))))))

(deftest a-live-pull-of-everything-follows-every-attribute
  (let [db (example)
        query '[:find ?e (pull ?e [*]) :in $ ?team :where [?e :team ?team]]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:team "A"]))]
    (is (= (d/q query db "A") (read! db)))
    (reduce (fn [before tx]
              (let [child (d/db-with before tx)]
                (is (= (d/q query child "A") (read! child)) (pr-str tx))
                child))
            db
            [[{:db/id 1 :other true}]
             [[:db/add 2 :salary 90]]
             [[:db/add 3 :team "A"]]
             [[:db/retract 1 :other true] [:db/add 2 :team "B"]]])
    (is (= 4 (:advances (live/status read!))))
    (close!)))

(deftest a-live-query-gives-the-form-that-find-asks-for
  ;; A subscription sees the value itself: a number, a vector, a row or a
  ;; set of maps. The rows behind it are followed as for any live query.
  (let [db (example)
        rows-of (fn [q child & inputs] (apply d/q q child inputs))
        cases [['[:find (count ?e) . :where [?e :team "A"]]
                '[:find (count ?e) :where [?e :team "A"]]
                (fn [rows shown] (if (empty? rows) (nil? shown) (= rows #{[shown]})))]
               ['[:find [?e ...] :where [?e :salary ?s] [(> ?s 30)]]
                '[:find ?e :where [?e :salary ?s] [(> ?s 30)]]
                (fn [rows shown] (and (vector? shown) (= (count rows) (count shown))
                                      (= rows (into #{} (map vector) shown))))]
               ['[:find [?t (sum ?s)] :where [?e :team ?t] [?e :salary ?s] [(> ?s 45)]]
                '[:find ?t (sum ?s) :where [?e :team ?t] [?e :salary ?s] [(> ?s 45)]]
                (fn [rows shown] (if (empty? rows) (nil? shown) (contains? rows shown)))]
               ['[:find ?t (count ?e) :keys team heads :where [?e :team ?t]]
                '[:find ?t (count ?e) :where [?e :team ?t]]
                (fn [rows shown] (= shown (into #{} (map #(zipmap [:team :heads] %)) rows)))]
               ['[:find [(pull ?e [:team :salary]) ...] :where [?e :team "A"]]
                '[:find (pull ?e [:team :salary]) :where [?e :team "A"]]
                (fn [rows shown] (and (vector? shown) (= rows (into #{} (map vector) shown))))]]]
    (doseq [[query plain shows?] cases]
      (let [handler (live/query [] query)
            [read! close!] (reaction #(handler % [:lookup]))
            initial (read! db)
            skipped (d/db-with db [{:db/id 1 :other true}])]
        (is (shows? (rows-of plain db) initial) (pr-str query initial))
        (is (identical? initial (read! skipped)) (pr-str query))
        (let [last-db (reduce (fn [before tx]
                                (let [child (d/db-with before tx)
                                      was (read! before)
                                      now (read! child)]
                                  (is (shows? (rows-of plain child) now) (pr-str query tx now))
                                  ;; Rows that are the same show the identical value.
                                  (when (= (rows-of plain before) (rows-of plain child))
                                    (is (identical? was now) (pr-str query tx)))
                                  child))
                              skipped
                              [[{:db/id 1 :team "B" :salary 45} {:db/id 2 :team "C"}]
                               [{:db/id 3 :other false}]
                               [[:db/retractEntity 3] [:db/add 2 :team "B"]]
                               [{:db/id 1 :salary 25 :team "A"} {:db/id 4 :team "A" :salary 60}]
                               [[:db/retractEntity 1] [:db/retractEntity 2] [:db/retractEntity 4]]
                               [{:db/id 5 :team "A" :salary 70}]])]
          (is (= 1 (:builds (live/status read!))))
          ;; A database that no handoff leads to is read afresh, and the
          ;; same rows show the value the reaction already gave.
          (let [answer (read! last-db)]
            (is (identical? answer (read! (d/restore (d/snapshot last-db)))) (pr-str query))
            (is (= 2 (:builds (live/status read!)))))
          ;; With no database there are no rows, and each form says so its own way.
          (is (= (apply d/q query (d/empty-db {:team {:type :string} :salary {:type :int}}) [])
                 (read! nil))
              (pr-str query))
          (close!)
          (is (nil? (live/status read!))))))))

(deftest a-query-that-names-nothing-is-refused-once-there-is-a-database
  ;; With no database a live query reads the form of its :find and compiles
  ;; nothing, so a query that finds no element under no name gives no rows.
  ;; It is refused when there is a database to compile it for.
  (doseq [names [:keys :strs :syms]
          :let [handler (live/query [] [:find names :where '[?e :team ?t]])
                [read! close!] (reaction #(handler % [:lookup]))]]
    (is (= #{} (read! nil)) (str names))
    (is (thrown-with-msg? js/Error #"^Expected :find, :where and one argument for each :in binding$"
                          (read! (example)))
        (str names))
    (close!)))

(deftest a-live-scalar-keeps-its-row-while-the-row-is-there
  (let [db (example)
        query '[:find ?e . :where [?e :team _]]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:lookup]))
        shown (read! db)
        ;; Past eight rows a set orders them by hash, so its first row
        ;; changes as rows arrive. The row shown does not.
        grow (fn [db ids team]
               (reduce (fn [db i]
                         (let [db (d/db-with db [{:db/id i :team team}])]
                           (is (= shown (read! db)) (pr-str i))
                           db))
                       db ids))
        more (grow db (range 10 50) "Z")
        ;; Built anew from the same rows, and built anew after other rows changed.
        rebuilt (d/restore (d/snapshot more))
        changed (d/restore (d/snapshot (d/db-with more (mapv (fn [i] {:db/id i :team "Y"}) (range 50 70)))))]
    (is (contains? #{1 2 3} shown))
    (is (= 1 (:builds (live/status read!))))
    (is (= shown (read! rebuilt)))
    (is (= 2 (:builds (live/status read!))))
    ;; The query built anew is advanced, and goes on showing its row.
    (grow rebuilt (range 70 90) "X")
    (is (= 2 (:builds (live/status read!))))
    (is (= shown (read! changed)))
    (is (= 3 (:builds (live/status read!))))
    (grow changed (range 90 100) "W")
    (let [left (d/db-with changed [[:db/retractEntity shown]])]
      (is (some? (read! left)))
      (is (not= shown (read! left))))
    (close!)))

(deftest a-live-pulled-single-row-stays-on-its-entity
  ;; A pulled map changes when its entity does. The subscription goes on
  ;; showing that entity, with its new map, until the entity leaves the result.
  (doseq [[query who] [['[:find (pull ?e [:team :salary]) . :where [?e :team "A"]] identity]
                       ['[:find [(pull ?e [:salary]) ?t] :keys who team :where [?e :team ?t]] :who]]]
    (let [alone (d/db-with (d/empty-db {:team {:type :string} :salary {:type :int}})
                           [{:db/id 1 :team "A" :salary 10}])
          handler (live/query [] query)
          [read! close!] (reaction #(handler % [:lookup]))
          pay (fn [db] ((juxt :db/id :salary) (who (read! db))))
          _ (is (= [1 10] (pay alone)))
          ;; Forty more qualify, so the entity shown is one row of a set in hash order.
          db (d/db-with alone (mapv (fn [i] {:db/id i :team "A" :salary (* 10 i)}) (range 2 42)))
          raise (fn [db salary]
                  (let [db (d/db-with db [[:db/add 1 :salary salary]])]
                    (is (= [1 salary] (pay db)) (pr-str query salary))
                    db))
          raised (reduce raise db (range 500 540))
          ;; An edit to an entity that is not shown leaves the same object.
          aside (d/db-with raised [[:db/add 2 :salary 1]])
          _ (is (identical? (read! raised) (read! aside)) (pr-str query))
          ;; Built anew after the entity changed, the query is still on the entity.
          rebuilt (d/restore (d/snapshot (d/db-with aside [[:db/add 1 :salary 7] [:db/add 2 :salary 2]])))]
      (is (= 1 (:builds (live/status read!))))
      (is (= [1 7] (pay rebuilt)) (pr-str query))
      (is (= 2 (:builds (live/status read!))))
      ;; Built anew with its map as it was and another row changed, it shows the same object.
      (let [answer (read! rebuilt)
            again (d/restore (d/snapshot (d/db-with rebuilt [[:db/add 2 :salary 3]])))]
        (is (identical? answer (read! again)) (pr-str query))
        (is (= 3 (:builds (live/status read!))))
        (let [after (raise (raise again 8) 9)
              left (d/db-with after [[:db/retract 1 :team]])]
          (is (some? (read! left)))
          (is (not= 1 (first (pay left))) (pr-str query))))
      (close!))))

(deftest a-live-query-with-an-or-join-that-lists-nothing-follows-edits
  ;; The or-join shares no variable with the query. It lets every row
  ;; through while someone is on team C or earns 90, and none otherwise.
  (let [db (example)
        query '[:find ?e :in $ ?t
                :where [?e :team ?t] (or-join [] [?x :team "C"] (and [?x :salary ?s] [(>= ?s 90)]))]
        handler (live/query [] query)
        [read! close!] (reaction (fn [db] (handler db [:team "A"])))
        fresh (fn [db] (d/q query db "A"))]
    (is (= #{} (read! db) (fresh db)))
    (reduce (fn [before [tx expected]]
              (let [child (d/db-with before tx)]
                (is (= expected (fresh child) (read! child)) (pr-str tx))
                child))
            db
            [[[{:db/id 3 :team "C"}] #{[1] [2]}]
             [[{:db/id 4 :team "A" :salary 95}] #{[1] [2] [4]}]
             [[{:db/id 3 :team "B"}] #{[1] [2] [4]}]
             [[{:db/id 4 :salary 10}] #{}]
             [[{:db/id 5 :team "C" :salary 99}] #{[1] [2] [4]}]
             [[[:db/retractEntity 5] {:db/id 1 :team "B"}] #{}]])
    (is (= 6 (:advances (live/status read!))))
    (is (= 1 (:builds (live/status read!))))
    (close!)
    (is (nil? (live/status read!)))))

(deftest a-live-query-with-rules-follows-edits-and-lets-go
  (let [db (example)
        rules '[[(peer ?a ?b) [?a :team ?t] [?b :team ?t] [(not= ?a ?b)]]
                [(rich ?e) [?e :salary ?s] [(>= ?s 40)]]
                [(rich ?e) [?e :other true]]]
        query '[:find ?a ?b :in $ % ?least :where (peer ?a ?b) (rich ?a) [?b :salary ?s] [(>= ?s ?least)]]
        handler (live/query [] query)
        [read! close!] (reaction #(handler % [:peers rules 10]))
        fresh #(d/q query % rules 10)]
    (is (= #{[2 1]} (read! db) (fresh db)))
    (let [last-db (reduce (fn [before tx]
                            (let [child (d/db-with before tx)]
                              (is (= (fresh child) (read! child)) (pr-str tx))
                              child))
                          db
                          [[{:db/id 1 :other true}]
                           [{:db/id 3 :team "A"}]
                           [[:db/retractEntity 2]]
                           [{:db/id 4 :team "A" :salary 5} {:db/id 1 :other false}]
                           [{:db/id 4 :salary 60} {:db/id 5 :team "B" :other true}]])]
      (is (= #{[3 1] [3 4] [4 1] [4 3]} (read! last-db)))
      (is (= 5 (:advances (live/status read!))))
      (is (= 1 (:builds (live/status read!))))
      (is (some? (team-index last-db)))
      (close!)
      (is (nil? (team-index last-db)))
      (is (nil? (live/status read!)))))
  ;; The rules are an argument of the subscription, so other rules are
  ;; another subscription with a state of its own.
  (let [db (example)
        query '[:find ?e :in $ % :where (chosen ?e)]
        handler (live/query [] query)
        [low! close-low!] (reaction #(handler % [:chosen '[[(chosen ?e) [?e :salary ?s] [(< ?s 45)]]]]))
        [high! close-high!] (reaction #(handler % [:chosen '[[(chosen ?e) [?e :salary ?s] [(>= ?s 45)]]]]))]
    (is (= #{[1] [2]} (low! db)))
    (is (= #{[3]} (high! db)))
    (let [later (d/db-with db [{:db/id 1 :salary 70}])
          low (low! later)]
      (is (= #{[2]} low))
      (is (= #{[1] [3]} (high! later)))
      ;; An attribute that no clause of the rule reads is skipped.
      (is (identical? low (low! (d/db-with later [{:db/id 1 :other true}]))))
      (is (= 1 (:skips (live/status low!)))))
    (close-low!)
    (close-high!)))

(deftest the-last-reader-to-leave-a-database-empties-its-mailbox-at-once
  ;; A database is observed while a reader could still be handed the
  ;; changes that lead to it. When the last reader of an ancestor moves on
  ;; or closes, what the ancestor kept for its descendants goes with it.
  (let [db (example)
        [a close-a!] (on-team "A")
        [b close-b!] (on-team "B")]
    (is (not (transition/observed? db)))
    (a db)
    (b db)
    (let [child (d/db-with db [{:db/id 1 :other true}])
          grandchild (d/db-with child [{:db/id 2 :other true}])]
      (is (every? transition/observed? [db child grandchild]))
      (is (= #{:other} (set (keys (handed db grandchild)))))
      (close-a!)
      ;; b still reads the first database.
      (is (every? transition/observed? [db child grandchild]))
      (is (some? (handed db child)))
      (is (= #{[3]} (b grandchild)))
      (is (= {:builds 1 :advances 0 :skips 1 :last-batches 2}
             (dissoc (live/status b) :indexes)))
      ;; Nobody reads the first database now, so nothing leads to the child.
      (is (not (transition/observed? db)))
      (is (not (transition/observed? child)))
      (is (transition/observed? grandchild))
      (is (nil? (handed db child)))
      ;; A transaction on a database that nobody can reach keeps nothing.
      (let [aside (d/db-with child [{:db/id 3 :other true}])]
        (is (not (transition/observed? aside)))
        (is (nil? (handed child aside))))
      (let [next-db (d/db-with grandchild [{:db/id 3 :team "A"}])]
        (is (transition/observed? next-db))
        (close-b!)
        (is (not-any? transition/observed? [db child grandchild next-db]))
        (is (nil? (handed grandchild next-db)))))))

(deftest arguments-are-compared-once-for-each-query-vector
  ;; re-frame2 gives a reaction the same query vector every time, and the
  ;; arguments in it are compared the first time it is seen again. Other
  ;; arguments, or the same ones in another vector, are told apart as before.
  (let [db (example)
        handler (live/query [] by-team)
        vector-a [:team "A"]
        given (volatile! vector-a)
        [read! close!] (reaction #(handler % @given))
        counts #(select-keys (live/status read!) [:builds :advances :skips])]
    (is (= #{[1] [2]} (read! db)))
    (let [moved (reduce (fn [before i]
                          (let [child (d/db-with before [{:db/id (+ 10 i) :team "A"}])]
                            (is (= (d/q by-team child "A") (read! child)))
                            child))
                        db (range 3))
          shown (read! moved)
          aside (d/db-with moved [{:db/id 1 :other true}])]
      (is (= {:builds 1 :advances 3 :skips 0} (counts)))
      (is (identical? shown (read! aside)))
      (is (= {:builds 1 :advances 3 :skips 1} (counts)))
      ;; Other arguments in this reaction run a fresh query, or with the build
      ;; option live-only build a view and drop it. Either leaves the state
      ;; of the reaction alone, however often their vector is given.
      (vreset! given [:team "B"])
      (let [later (d/db-with aside [{:db/id 20 :team "B"}])
            later-still (d/db-with later [{:db/id 21 :team "B"} {:db/id 22 :team "A"}])]
        (is (= #{[3] [20]} (read! later)))
        (is (= #{[3] [20] [21]} (read! later-still)))
        (is (= #{[3] [20]} (read! later)))
        (is (= {:builds 1 :advances 3 :skips 1} (counts)))
        ;; The same arguments in another vector are the reaction's own again.
        (vreset! given (vec vector-a))
        (is (identical? shown (read! later)))
        (is (= {:builds 1 :advances 4 :skips 1} (counts)))
        (vreset! given vector-a)
        (is (identical? shown (read! (d/db-with later [{:db/id 2 :other true}]))))
        (is (= {:builds 1 :advances 4 :skips 2} (counts)))))
    (close!))
  ;; An argument that the query refuses is refused however often its
  ;; vector is seen, and leaves the reaction with nothing.
  (let [db (example)
        handler (live/query [] '[:find ?e :in $ ?least :where [?e :salary ?s] [(> ?s ?least)]])
        vector [:above ##NaN]
        [read! close!] (reaction #(handler % vector))]
    (dotimes [_ 3] (is (thrown? js/Error (read! db))))
    (is (nil? (live/status read!)))
    (is (not (transition/observed? db)))
    (close!))
  ;; One vector given to two handlers and to one handler twice: the first
  ;; call owns the state, and a later call of the same handler is served by it.
  (let [db (example)
        above (live/query [] '[:find ?e :in $ ?n :where [?e :salary ?s] [(> ?s ?n)]])
        below (live/query [] '[:find ?e :in $ ?n :where [?e :salary ?s] [(< ?s ?n)]])
        vector [:pay 30]
        [read! close!] (reaction (fn [db] [(above db vector) (below db vector) (above db vector)]))]
    (is (= [#{[2] [3]} #{[1]} #{[2] [3]}] (read! db)))
    (let [[first-answer second-answer third-answer] (read! (d/db-with db [{:db/id 1 :salary 60}]))]
      (is (= [#{[1] [2] [3]} #{}] [first-answer second-answer]))
      (is (identical? first-answer third-answer))
      (is (= {:builds 1 :advances 1 :skips 0}
             (select-keys (live/status read!) [:builds :advances :skips]))))
    (close!)))

(deftest a-reaction-closed-by-its-own-arguments-takes-nothing-from-other-readers
  ;; A lazy sequence among the arguments is realised when the arguments are
  ;; compared, or when a first read builds, and realising it can run code
  ;; that closes the reaction. The closing has released the state, so the
  ;; read must not follow that state, or it would let go a second time of
  ;; a place among the readers and of an index that others hold.
  (let [by-teams '[:find ?e :in $ [?t ...] :where [?e :team ?t]]
        peers '[:find ?e ?peer :where [?e :team ?t] [?peer :team ?t] [(not= ?e ?peer)]]
        teams-handler (live/query [] by-teams)
        peers-handler (live/query [] peers)
        counts #(select-keys (live/status %) [:builds :advances :skips])]
    (let [db (example)
          given (volatile! [:teams ["A" "B"]])
          [closing close-closing!] (reaction #(teams-handler % @given))
          [same close-same!] (reaction #(teams-handler % [:teams ["A" "B"]]))
          [other close-other!] (reaction #(peers-handler % [:peers]))]
      (closing db)
      (same db)
      (other db)
      (is (= 3 (readers same) (readers other)))
      (let [child (d/db-with db [{:db/id 3 :team "A"}])]
        (vreset! given [:teams (lazy-seq (close-closing!) (list "A" "B"))])
        (is (= (d/q by-teams child ["A" "B"]) (closing child)))
        (is (nil? (live/status closing)))
        ;; The two others are where they were, and go on from there.
        (is (= {:builds 1 :advances 0 :skips 0} (counts same) (counts other)))
        (is (= 2 (readers same) (readers other)))
        (is (= (d/q by-teams child ["A" "B"]) (same child)))
        (is (= (d/q peers child) (other child)))
        (is (= {:builds 1 :advances 1 :skips 0} (counts same) (counts other)))
        (let [grandchild (d/db-with child [{:db/id 4 :team "B"}])]
          (is (= (d/q by-teams grandchild ["A" "B"]) (same grandchild)))
          (is (= (d/q peers grandchild) (other grandchild)))
          (is (= {:builds 1 :advances 2 :skips 0} (counts same) (counts other)))
          (is (= 2 (readers same) (readers other)))
          (close-same!)
          (close-other!)
          (is (= [false false false] (mapv transition/observed? [db child grandchild])))
          (is (= [false false false] (mapv #(some? (team-index %)) [db child grandchild]))))))
    ;; A first read builds, and the build realises the sequence. A reaction
    ;; that this closes is left with no state, no place among the readers
    ;; and no index.
    (let [db (example)
          close (volatile! nil)
          [read! close!] (reaction #(teams-handler % [:teams (lazy-seq (@close) (list "A" "B"))]))]
      (vreset! close close!)
      (is (= (d/q by-teams db ["A" "B"]) (read! db)))
      (is (nil? (live/status read!)))
      (is (not (transition/observed? db)))
      (is (not (team-index db))))
    ;; A sequence that closes the reaction and then throws. The error leaves
    ;; the reaction closed, so a later read of it is answered and keeps
    ;; nothing that nobody would let go.
    (let [db (example)
          close (volatile! nil)
          given (volatile! [:teams (lazy-seq (@close) (throw (js/Error. "No teams")))])
          [read! close!] (reaction #(teams-handler % @given))]
      (vreset! close close!)
      (is (thrown-with-msg? js/Error #"No teams" (read! db)))
      (vreset! given [:teams ["A" "B"]])
      (is (= (d/q by-teams db ["A" "B"]) (read! db)))
      (is (not (transition/observed? db)))
      (is (not (team-index db))))))

;; A map type of a caller's own. A query takes one as an argument and a
;; database as a value, since it is a map and not a record. Reading it runs
;; what is armed, once.
(def ^:private armed (volatile! nil))

(defn- fire! []
  (when-some [f @armed]
    (vreset! armed nil)
    (f)))

(deftype Watched [m]
  IMap
  (-dissoc [_ k] (Watched. (dissoc m k)))
  ICounted
  (-count [_] (fire!) (count m))
  ILookup
  (-lookup [_ k] (fire!) (get m k))
  (-lookup [_ k not-found] (fire!) (get m k not-found))
  IAssociative
  (-contains-key? [_ k] (fire!) (contains? m k))
  (-assoc [_ k v] (Watched. (assoc m k v)))
  ICollection
  (-conj [_ entry] (Watched. (conj m entry)))
  ISeqable
  (-seq [_] (fire!) (seq m))
  IEquiv
  (-equiv [_ other] (fire!) (= m (if (instance? Watched other) (.-m ^Watched other) other)))
  IHash
  (-hash [_] (fire!) (hash m))
  IKVReduce
  (-kv-reduce [_ f init] (fire!) (reduce-kv f init m)))

(defn- disturbed
  "Four reactions read one database, and `watched` follows it to another
   while a map of the caller's own is read on the way. By :argument the
   map is the argument of `watched`, which an advance compares with a
   changed value. By :value it is a value in the second of two
   transactions, which are added together for `watched` though it reads
   nothing they changed. The action closes `watched` or reads it again:
   inside the first reading of the map if `inside?`, and otherwise once the
   read has returned. Returns what the reactions report at each step."
  [way action inside?]
  (let [by-note '[:find ?e :in $ ?n :where [?e :note ?n]]
        pairs '[:find ?e ?f :where [?e :note ?n] [?f :note ?n] [(not= ?e ?f)]]
        note-handler (live/query [] by-note)
        pairs-handler (live/query [] pairs)
        team-handler (live/query [] by-team)
        map-of-its-own (Watched. {:k 1})
        db (d/db-with (d/empty-db {:note {:type :any} :team {:type :string}})
                      [{:db/id 1 :note {:k 1} :team "A"} {:db/id 2 :note {:k 2} :team "A"}
                       {:db/id 3 :note {:k 1} :team "B"} {:db/id 4 :note {:k 2} :team "B"}])
        argument? (= way :argument)
        vector (if argument? [:note map-of-its-own] [:team "A"])
        fresh #(if argument? (d/q by-note % {:k 1}) (d/q by-team % "A"))
        [watched close-watched!] (reaction #((if argument? note-handler team-handler) % vector))
        [same close-same!] (reaction #(note-handler % [:note {:k 2}]))
        [other close-other!] (reaction #(pairs-handler % [:pairs]))
        [aside close-aside!] (reaction #(team-handler % [:team "B"]))
        statuses #(mapv live/status [watched same other aside])
        others (fn [db]
                 (is (= (d/q by-note db {:k 2}) (same db)))
                 (is (= (d/q pairs db) (other db)))
                 (is (= (d/q by-team db "B") (aside db)))
                 (statuses))
        report (volatile! [])
        note! #(vswap! report conj %)]
    ;; Its second read makes the vector known to the reaction, so that no
    ;; later read compares the arguments.
    (is (= (fresh db) (watched db) (watched db)))
    (note! (others db))
    (let [between (when-not argument?
                    (d/db-with db (mapv (fn [e] {:db/id e :note {:k e}}) (range 11 23))))
          child (if argument?
                  (d/db-with db [{:db/id 5 :note {:k 1} :team "A"}])
                  (d/db-with between [{:db/id 11 :note map-of-its-own}]))
          act (case action
                :close close-watched!
                :read-again #(watched child))]
      (vreset! armed (if inside? act (fn [] nil)))
      (is (= (fresh child) (watched child)))
      (is (nil? @armed) "The map was read on the way")
      (when-not inside? (act))
      (note! (statuses))
      (note! (others child))
      (let [grandchild (d/db-with child [{:db/id 6 :note {:k 2} :team "B"}])]
        (when (= action :read-again)
          (is (= (fresh grandchild) (watched grandchild))))
        (note! (others grandchild))
        ;; A reaction is closed once, so that anything kept for a closed
        ;; one is still there to be seen.
        (is (nil? (doseq [close! (cond-> [close-same! close-other! close-aside!]
                                   (= action :read-again) (conj close-watched!))]
                    (close!))))
        (is (= [false false false false]
               (mapv #(boolean (and % (transition/observed? %))) [db between child grandchild])))))
    @report))

(deftest a-map-of-the-callers-own-that-closes-or-reads-its-reaction-while-it-is-followed
  ;; Reading a map type of the caller's own runs the caller's code, and a
  ;; reaction reads one while it follows a database. If that code closes the
  ;; reaction or reads it again, every reaction is left as it would be had
  ;; the same been done just after the read: each answer right, each count
  ;; moved once, and no database observed once all are closed.
  (doseq [way [:argument :value]
          action [:close :read-again]]
    (let [after (disturbed way action false)
          inside (disturbed way action true)]
      (dotimes [step (count after)]
        (is (= (after step) (inside step))
            (str "By " way ", " action ", step " step))))))
