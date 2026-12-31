(ns evacol.live-stream-test
  "Many live queries over a seeded stream of events: transactions, undo,
   branches, restored databases, readers that lag, close and open again,
   changed arguments, a missing database, composite handlers and calls
   outside a reaction. Every read is compared with a fresh query. The
   record of the stream holds, for each read, the result, whether it was
   the object read before and what live/status reported, and for each
   event which recent databases have readers and which hold a shared
   index."
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.string :as str]
            [goog.object :as gobj]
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

(defn- decided
  "What the live layer decides of a status: its counts, which of the two
   last figures it reports and in which order, and who holds each index
   and how many read it."
  [status]
  (when status
    (-> (if (contains? status :last-work) (assoc status :last-work '_) status)
        (update :indexes (fn [indexes] (mapv #(dissoc % :keys) indexes))))))

(defn- measured
  "What the engine decides of a status: the rows that the last advance
   moved and the count of keys in each index."
  [status]
  (when status [(:last-work status) (mapv :keys (:indexes status))]))

(defn record
  "Run the stream. :lines is its whole record, a line for each read and
   each event. :live holds of every line what the live layer decides and
   :work what the engine decides. :wrong is what was found wrong."
  [seed events]
  (let [pick (generator seed)
        handlers (mapv (fn [[q]] (live/query [] q)) queries)
        state (volatile! (mapv #(open handlers % pick) slots))
        history (volatile! [(start)])
        lines (volatile! [])
        live (volatile! [])
        work (volatile! [])
        wrong (volatile! [])
        warn (.-warn js/console)
        line! (fn [to & xs] (vswap! to conj (str/join " " xs)))
        read! (fn [i j db]
                (let [{:keys [read parts vectors home last]} (nth @state j)
                      before (live/status read)
                      actual (try (read db) (catch :default _ ::error))
                      after (live/status read)
                      inputs (subvec @(first vectors) 1)
                      same (if (identical? actual @last) "same" "new")]
                  (when (some? db)
                    (when-not (= actual (fresh (nth @state j) db))
                      (vswap! wrong conj [i j :differs-from-a-fresh-query])))
                  ;; A read that found no state builds one for these arguments.
                  (when (and (nil? before) (some? after)) (vreset! home inputs))
                  (if (and (some? before) (some? after) (= inputs @home) (= 1 (count parts)))
                    ;; The state served this read, as it served the one before.
                    (do (when (and (= actual @last) (= same "new"))
                          (vswap! wrong conj [i j :equal-and-not-identical]))
                        (vreset! last actual))
                    (vreset! last (if (and (some? after) (= inputs @home) (= 1 (count parts)))
                                    actual
                                    ::none)))
                  (line! lines i j (hash actual) same (pr-str after))
                  (line! live i j (hash actual) same (pr-str (decided after)))
                  (line! work i j (pr-str (measured after)))))]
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
                        (doseq [to [lines live]] (line! to i "outside" k (hash answer)))
                        [:outside current]))]
          (vswap! history conj next-db)
          (dotimes [j (count slots)]
            (when (zero? (mod i (if @(:open? (nth @state j)) (nth lags j) 7)))
              (read! i j next-db)))
          (let [recent (take-last 16 @history)]
            (doseq [to [lines live]]
              (line! to i (name what)
                     (apply str (map #(if (transition/observed? %) 1 0) recent))
                     (apply str (map #(if ((shared/lookup %) :team [1]) 1 0) recent))
                     (apply str (map #(if ((shared/lookup %) :eligible [1]) 1 0) recent)))))))
      ;; Closing every reaction leaves no database with a reader or an index.
      (doseq [slot @state] (when @(:open? slot) ((:close slot))))
      (doseq [db @history]
        (when (or (transition/observed? db)
                  ((shared/lookup db) :team [1])
                  ((shared/lookup db) :eligible [1]))
          (vswap! wrong conj [:held-after-closing])))
      (finally (set! (.-warn js/console) warn)))
    {:lines @lines :live @live :work @work :wrong @wrong}))

(defn digest [lines] (hash (str/join "\n" lines)))

;; A folder named by this variable of the environment is given the whole
;; record of each stream, a file for each seed. The records of two commits
;; can then be compared line for line.
(def ^:private record-folder "EVACOL_LIVE_RECORD")

(defn- write-where-asked [seed lines]
  (when (exists? js/process)
    (when-some [folder (gobj/get (gobj/get js/process "env") record-folder)]
      (let [fs (js/require "fs")]
        (js-invoke fs "mkdirSync" folder #js {:recursive true})
        (js-invoke fs "writeFileSync" (str folder "/live-stream-" seed ".txt")
                   (str (str/join "\n" lines) "\n"))))))

(deftest a-stream-of-events-reads-as-fresh-queries-do-and-leaves-the-same-record
  ;; A stream is pinned by two numbers, so that a failure says whose part
  ;; moved. The first is of what the live layer decides: each result, whether
  ;; it was the object read before, the counts of live/status and the order
  ;; of its keys, who reads each index, and which databases have a reader or
  ;; an index after each event. The second is of what the engine decides:
  ;; :last-work and the count of keys in each index.
  (doseq [[seed events lines-expected live-expected work-expected]
          [[11 700 5568 -1884717867 827736665]
           [20261230 700 6054 -1536536767 1636613142]]]
    (let [{:keys [lines live work wrong]} (record seed events)
          how (str " Seed " seed ". Set " record-folder " to a folder, and this test"
                   " writes the whole record there, to compare two commits line for line.")]
      (write-where-asked seed lines)
      (is (= [] (vec (take 5 wrong)))
          (str "A read differs from a fresh query, an equal result is another object,"
               " or something is held after every reaction has closed. Seed " seed "."))
      (is (= lines-expected (count lines)) (str "The stream has another count of reads." how))
      (is (= live-expected (digest live))
          (str "The live layer's part of the record moved: a count of live/status or the"
               " order of its keys, the readers of an index, or the moment a database"
               " loses its reader or its index." how))
      (is (= work-expected (digest work))
          (str "The engine's part of the record moved: :last-work, or the count of keys"
               " in an index. If the other number holds, nothing of the live layer moved." how)))))
