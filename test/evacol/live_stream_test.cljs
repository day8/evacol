(ns evacol.live-stream-test
  "Many live queries over a seeded stream of events: transactions, undo,
   branches, restored databases, readers that lag, close and open again,
   changed arguments, a missing database, composite handlers and calls
   outside a reaction. Every read is compared with a fresh query. The
   record of the stream holds, for each read, the result, whether it was
   the object read before and what live/status reported, and for each
   event which recent databases have readers and which hold a shared
   index."
  (:require [cljs.test :refer-macros [deftest is async]]
            [clojure.string :as str]
            [evacol.core :as d]
            [evacol.live :as live]
            [evacol.shared :as shared]
            [evacol.transition :as transition]))

(def ^:private teams ["A" "B" "C" "D"])

(defn- start []
  (-> (d/empty-db {:team {:type :string} :salary {:type :int} :other {:type :boolean}})
      (d/db-with (mapv (fn [i] {:db/id i :team (nth teams (mod i 3)) :salary (+ 10 (* 7 i))})
                       (range 1 13)))
      (d/derive :bonus {:type :double}
                '[:find ?e ?b :where [?e :salary ?s] [(/ ?s 10) ?b]])
      (d/materialise :eligible
                     '[:find ?e ?t :where [?e :bonus ?b] [(>= ?b 4)] [?e :team ?t]])))

;; Each query with a function that draws its arguments.
(def ^:private queries
  [['[:find ?e :in $ ?t :where [?e :team ?t]] (fn [pick] [(nth teams (pick 4))])]
   ['[:find ?e ?peer :where [?e :team ?t] [?peer :team ?t] [(not= ?e ?peer)]] (fn [_] [])]
   ['[:find ?t (sum ?s) :with ?e :where [?e :team ?t] [?e :salary ?s]] (fn [_] [])]
   ['[:find ?e ?peer :in $ ?least
      :where [?e :salary ?s] [(>= ?s ?least)] [?e :team ?t]
             [(:view :eligible) ?peer ?t] [(not= ?e ?peer)]]
    (fn [pick] [(* 10 (pick 8))])]
   ['[:find (pull ?e [:team :salary :bonus]) . :in $ ?e :where [?e :team _]] (fn [pick] [(inc (pick 14))])]
   ;; Throws while anyone has a salary of nothing.
   ['[:find ?ratio :where [?e :salary ?s] [(/ 1000 ?s) ?ratio]] (fn [_] [])]
   ['[:find ?s ?e :where [?e :salary ?s] :order-by [?s :desc] ?e :limit 3] (fn [_] [])]
   ;; Reads an attribute that few events change.
   ['[:find ?e :where [?e :other true]] (fn [_] [])]
   ['[:find ?e :in $ [?t ...] :where [?e :team ?t]] (fn [pick] [(vec (take (pick 3) teams))])]
   ['[:find ?t (count ?e) :keys team heads :where [?e :team ?t]] (fn [_] [])]])

;; A slot is one reaction. Most hold one query. The last two are composite:
;; two queries, and one query called twice with different arguments.
(def ^:private slots
  [[0] [1] [2] [3] [4] [5] [6] [7] [8] [9] [0] [3] [0 3] [8 8]])

;; A slot reads when the event's number is a multiple of this. Twelve
;; transactions are more than a handoff covers.
(def ^:private lags [1 1 2 1 3 1 5 1 12 2 1 1 4 1])

(defn- generator
  "A function of n that gives the next number of a fixed sequence below n."
  [seed]
  (let [state (volatile! seed)]
    (fn [n] (mod (quot (vswap! state #(mod (* % 48271) 2147483647)) 7) n))))

(defn- open
  "A reaction for a slot, as an adapter wrapped by live/adapter makes it."
  [handlers parts pick]
  (let [close (volatile! nil)
        base {:make-derived-value (fn [_ f] (fn [x] (f x)))
              :add-on-dispose! (fn [_ f] (vreset! close f))
              :dispose! (fn [_] (@close))}
        vectors (mapv (fn [k] (volatile! (into [:sub] ((second (queries k)) pick)))) parts)
        compute (if (= 1 (count parts))
                  (fn [db] ((handlers (first parts)) db @(first vectors)))
                  (fn [db] (mapv (fn [k v] ((handlers k) db @v)) parts vectors)))]
    {:read ((:make-derived-value (live/adapter base)) [:app-db] compute)
     :close (fn [] (@close))
     :vectors vectors
     :parts parts
     :home (volatile! nil)
     :last (volatile! ::none)
     :open? (volatile! true)}))

(defn- fresh [slot db]
  (try
    (let [answers (mapv (fn [k v] (apply d/q (first (queries k)) db (subvec @v 1)))
                        (:parts slot) (:vectors slot))]
      (if (= 1 (count answers)) (first answers) answers))
    (catch :default _ ::error)))

(defn- edit
  "The next transaction."
  [pick i]
  (let [e (inc (pick 14))]
    (case (pick 12)
      (0 1 2) [{:db/id e :salary (+ 5 (pick 90))}]
      (3 4) [{:db/id e :team (nth teams (pick 4))}]
      5 [{:db/id e :other (odd? i)}]
      6 [{:db/id e :other true} {:db/id (inc (pick 14)) :salary (+ 5 (pick 90))}]
      7 [[:db/retractEntity e]]
      8 [{:db/id e :team (nth teams (pick 4)) :salary (+ 5 (pick 90))}]
      9 (if (zero? (pick 3)) [{:db/id e :salary 0}] [{:db/id e :other false}])
      ;; More edits than one handoff holds.
      10 (if (zero? (pick 4))
           (mapv (fn [j] {:db/id (+ 100 j) :salary (+ i j) :other (even? j)}) (range 140))
           [{:db/id e :salary (+ 5 (pick 90))}])
      11 [{:db/id (inc (pick 14)) :salary 40} {:db/id e :team "A"}])))

(defn record
  "Run the stream. Returns its record, a line for each read and each event,
   and what was found wrong."
  [seed events]
  (let [pick (generator seed)
        handlers (mapv (fn [[q]] (live/query [] q)) queries)
        state (volatile! (mapv #(open handlers % pick) slots))
        history (volatile! [(start)])
        lines (volatile! [])
        wrong (volatile! [])
        warn (.-warn js/console)
        line! (fn [& xs] (vswap! lines conj (str/join " " xs)))
        read! (fn [i j db]
                (let [{:keys [read parts vectors home last]} (nth @state j)
                      before (live/status read)
                      actual (try (read db) (catch :default _ ::error))
                      after (live/status read)
                      inputs (subvec @(first vectors) 1)
                      same? (identical? actual @last)]
                  (when (some? db)
                    (when-not (= actual (fresh (nth @state j) db))
                      (vswap! wrong conj [i j :differs-from-a-fresh-query])))
                  ;; A read that found no state builds one for these arguments.
                  (when (and (nil? before) (some? after)) (vreset! home inputs))
                  (if (and (some? before) (some? after) (= inputs @home) (= 1 (count parts)))
                    ;; The state served this read, as it served the one before.
                    (do (when (and (= actual @last) (not same?))
                          (vswap! wrong conj [i j :equal-and-not-identical]))
                        (vreset! last actual))
                    (vreset! last (if (and (some? after) (= inputs @home) (= 1 (count parts)))
                                    actual
                                    ::none)))
                  (line! i j (hash actual) (if same? "same" "new") (pr-str after))))]
    (try
      (set! (.-warn js/console) (fn [& _] nil))
      (dotimes [i events]
        (let [past @history
              current (peek past)
              back (fn [] (nth past (max 0 (- (count past) 1 (inc (pick 12))))))
              kind (pick 100)
              j (pick (count slots))
              slot (nth @state j)
              [what next-db]
              (cond
                (< kind 55) [:edit (d/db-with current (edit pick i))]
                (< kind 65) [:undo (back)]
                (< kind 73) [:branch (d/db-with (back) (edit pick i))]
                (< kind 77) [:restore (d/restore (d/snapshot current))]
                (< kind 83) (do (when @(:open? slot)
                                  ((:close slot))
                                  (vreset! (:open? slot) false))
                                [:close current])
                (< kind 89) (do (when-not @(:open? slot)
                                  (vswap! state assoc j (open handlers (nth slots j) pick)))
                                [:open current])
                (< kind 94) (let [v (first (:vectors slot))]
                              ;; Other arguments, or the same ones in another vector.
                              (vreset! v (if (zero? (pick 3))
                                           (vec @v)
                                           (into [:sub] ((second (queries (first (:parts slot)))) pick))))
                              [:arguments current])
                (< kind 97) (do (read! i j nil) [:missing current])
                :else (let [k (pick (count queries))
                            inputs ((second (queries k)) pick)
                            answer (try (apply (handlers k) current [(into [:sub] inputs)])
                                        (catch :default _ ::error))]
                        (line! i "outside" k (hash answer))
                        [:outside current]))]
          (vswap! history conj next-db)
          (dotimes [j (count slots)]
            (when (zero? (mod i (if @(:open? (nth @state j)) (nth lags j) 7)))
              (read! i j next-db)))
          (let [recent (take-last 16 @history)]
            (line! i (name what)
                   (apply str (map #(if (transition/observed? %) 1 0) recent))
                   (apply str (map #(if ((shared/lookup %) :team [1]) 1 0) recent))
                   (apply str (map #(if ((shared/lookup %) :eligible [1]) 1 0) recent))))))
      ;; Closing every reaction leaves no database with a reader or an index.
      (doseq [slot @state] (when @(:open? slot) ((:close slot))))
      (doseq [db @history]
        (when (or (transition/observed? db)
                  ((shared/lookup db) :team [1])
                  ((shared/lookup db) :eligible [1]))
          (vswap! wrong conj [:held-after-closing])))
      (finally (set! (.-warn js/console) warn)))
    {:lines @lines :wrong @wrong}))

(defn digest [lines] (hash (str/join "\n" lines)))

(deftest a-stream-of-events-reads-as-fresh-queries-do-and-leaves-the-same-record
  ;; The numbers are the records of these streams on the commit before the
  ;; state of a live query became an object that is changed in place.
  (doseq [[seed events lines-expected expected] [[11 700 5568 -2070939527]
                                                 [20261230 700 6054 1680908842]]]
    (let [{:keys [lines wrong]} (record seed events)]
      (is (= [] (vec (take 5 wrong))) (str "seed " seed))
      (is (= lines-expected (count lines)) (str "seed " seed))
      (is (= expected (digest lines)) (str "seed " seed)))))

(deftest a-live-query-keeps-alive-only-the-database-it-last-read
  ;; A thousand events with two queries that no event concerns, one that
  ;; every event changes, one that lags and one that was closed. Afterwards
  ;; none of the databases they passed through is reachable but the last.
  ;; Collection is forced, which Node allows and a browser does not.
  (async done
    (let [collect (try (.setFlagsFromString (js/require "v8") "--expose-gc")
                       (.runInNewContext (js/require "vm") "gc")
                       (catch :default _ nil))
          refs (array)
          reaction (fn [query]
                     (let [close (volatile! nil)
                           handler (live/query [] query)
                           base {:make-derived-value (fn [_ f] (fn [x] (f x)))
                                 :add-on-dispose! (fn [_ f] (vreset! close f))
                                 :dispose! (fn [_] (@close))}]
                       [((:make-derived-value (live/adapter base)) [:app-db] #(handler % [:sub]))
                        (fn [] (@close))]))
          [unmoved close-unmoved!] (reaction '[:find ?e :where [?e :other true]])
          [moved close-moved!] (reaction '[:find ?e ?s :where [?e :salary ?s]])
          [joined close-joined!] (reaction '[:find ?e ?peer :where [?e :team ?t] [?peer :team ?t]])
          [lagging close-lagging!] (reaction '[:find ?t (sum ?s) :with ?e :where [?e :team ?t] [?e :salary ?s]])
          [closed close-closed!] (reaction '[:find ?e :where [?e :salary ?s] [(> ?s 50)]])
          final (loop [i 0 db (start)]
                  (.push refs (js/WeakRef. db))
                  (unmoved db)
                  (moved db)
                  (joined db)
                  (when (zero? (mod i 5)) (lagging db))
                  (when (< i 10) (closed db))
                  (when (= i 10) (close-closed!))
                  (if (< i 1000)
                    (recur (inc i) (d/db-with db [{:db/id (inc (mod i 12)) :salary (+ 1000 i)}]))
                    (do (lagging db) db)))
          alive (fn [] (vec (keep-indexed (fn [i ref] (when (some? (.deref ref)) i)) refs)))]
      (is (= 1001 (.-length refs)))
      (is (= 1000 (:advances (live/status moved))))
      (is (= 1000 (:skips (live/status unmoved)) (:skips (live/status joined))))
      (if-not (fn? collect)
        (done)
        ;; A reference made in this turn holds its target until the turn ends.
        (js/setTimeout
         (fn []
           (collect)
           (js/setTimeout
            (fn []
              (collect)
              ;; The first database is left out. The plans were compiled on
              ;; it, and what a compiled plan holds is not the live layer's.
              (is (= [1000] (vec (remove zero? (alive))))
                  "of the databases the queries followed, only the last is reachable")
              (is (= (d/q '[:find ?e ?s :where [?e :salary ?s]] final) (moved final)))
              (close-unmoved!)
              (close-moved!)
              (close-joined!)
              (close-lagging!)
              (is (not (transition/observed? final)))
              (done))
            0))
         0)))))
