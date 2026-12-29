(ns evacol.retention-test
  "What outlives a query holds no database. A plan is kept with its query
   vector, the plan of a view is kept in every later database, and a live
   query keeps its plan for as long as it is subscribed. None of them may
   keep the database that the plan was compiled against. Each case holds
   what an application holds, drops the database, forces a collection and
   asks a weak reference whether the database is gone."
  (:require [cljs.test :refer-macros [deftest is async]]
            [evacol.core :as d]
            [evacol.live :as live]))

(def ^:private schema
  {:name {:type :string} :team {:type :string} :age {:type :int}
   :salary {:type :int} :sex {:type :keyword} :follows {:type :ref :many? true}})

(defn- staff []
  (d/db-with (d/empty-db schema)
             (mapv (fn [i] {:db/id i :name (if (zero? (mod i 8)) "Ivan" (str "N" (mod i 8)))
                            :team (str "T" (mod i 5)) :age (mod (* i 37) 60)
                            :salary (* 100 (mod (* i 13) 90)) :sex (if (odd? i) :male :female)
                            :follows [(inc (mod i 40))]})
                   (range 1 41))))

(defn- edited
  "A later database with the same schema, in which every column of db has
   been replaced."
  [db]
  (d/db-with db [{:db/id 1 :name "Changed" :team "Other" :age 61 :salary 1 :sex :female :follows [3]}]))

(def ^:private cases
  "A label, a query and its inputs. Every kind of clause and every form of
   :find whose plan is kept is here."
  [["a scan" '[:find ?e ?n :where [?e :name ?n]]]
   ["a lookup" '[:find ?e :where [?e :name "Ivan"]]]
   ["a join" '[:find ?e ?f ?a :where [?e :follows ?f] [?f :age ?a]]]
   ["not" '[:find ?e :where [?e :name "Ivan"] (not [?e :sex :male])]]
   ["or" '[:find ?e :where (or [?e :name "Ivan"] [?e :age 35])]]
   ["or-join" '[:find ?e :where [?e :name "Ivan"] (or-join [?e] [?e :age 35] (and [?e :follows ?f] [?f :sex :male]))]]
   ["get-else" '[:find ?e ?s :where [?e :name "Ivan"] [(get-else $ ?e :salary 0) ?s]]]
   ["missing?" '[:find ?e :where [?e :name "Ivan"] [(missing? $ ?e :salary)]]]
   ["an expression" '[:find ?e ?t :where [?e :salary ?s] [(> ?s 500)] [(* ?s 2) ?t]]]
   ["an aggregate" '[:find ?t (count ?e) (sum ?s) :where [?e :team ?t] [?e :salary ?s]]]
   ["a count of each value" '[:find ?t (count ?e) :where [?e :team ?t]]]
   ["a pull" '[:find (pull ?e [:name :age {:follows [:name]}]) :where [?e :name "Ivan"]]]
   [":keys" '[:find ?e ?a :keys id age :where [?e :name "Ivan"] [?e :age ?a]]]
   ["an order and a limit" '[:find ?e ?a :where [?e :age ?a] :order-by [?a :desc] ?e :limit 5]]
   ["a scalar input" '[:find ?n ?a :in $ ?e :where [?e :name ?n] [?e :age ?a]] 7]
   ["a collection input" '[:find ?e ?a :in $ [?n ...] :where [?e :name ?n] [?e :age ?a]] ["Ivan" "N1"]]
   ["rules" '[:find ?e ?n :in $ % :where (named ?e ?n)] '[[(named ?e ?n) [?e :name ?n]]]]])

(defn- copied
  "The same query as a new object, so that no case finds the plan of another."
  [form]
  (cond (vector? form) (mapv copied form)
        (seq? form) (apply list (map copied form))
        :else form))

(defn- collector
  "A function that forces a full collection. Node gives one to a context
   made after the flag is set, so the suite needs no flag on its command
   line. This throws where there is none, and the test fails."
  []
  (js-invoke (js/require "v8") "setFlagsFromString" "--expose-gc")
  (let [collect! (js-invoke (js/require "vm") "runInNewContext" "gc")]
    (when-not (fn? collect!) (throw (js/Error. "No way to force a collection")))
    collect!))

(defn- watched
  "Weak references to a database and to one of its columns. The column
   says whether the data went with the database."
  [label db]
  #js [label (js/WeakRef. db) (js/WeakRef. (get-in db [:tables :age]))])

(defn- alive? [watch i] (some? (js-invoke (aget watch i) "deref")))

(defn- reaction
  "A subscription as the re-frame2 adapter makes one. Returns the function
   that reads it for a database."
  [query inputs]
  (let [handler (live/query [] query)
        close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    ((:make-derived-value adapter) [:state] #(handler % (into [:rows] inputs)))))

(defn- set-up
  "Run every case. Return what the application still holds, the watches
   on databases that nothing should keep, and the watches on databases
   that are held on purpose."
  []
  (let [held (array) gone (array) kept (array)]
    (doseq [[label query & inputs] cases]
      ;; A fresh query run twice. The caller keeps the query and the later database.
      (let [db (staff) later (edited db) query (copied query)]
        (apply d/q query db inputs)
        (apply d/q query later inputs)
        (.push held query later)
        (.push gone (watched (str "A query with " label ", kept as a value") db)))
      ;; A view. The caller keeps a later database, which holds the view's plan.
      (let [db (staff)
            later (edited (apply d/materialise db :watched (copied query) inputs))]
        (.push held later)
        (.push gone (watched (str "A view with " label) db)))
      ;; A live query that was built on one database and advanced to the
      ;; next. The caller keeps the subscription.
      (let [db (staff) read! (reaction (copied query) inputs)]
        (read! db)
        ;; The transaction follows the read, as in an application, so the
        ;; query is advanced and not built again.
        (let [later (edited db)]
          (read! later)
          (.push held read!)
          (.push gone (watched (str "A live query with " label) db))
          ;; It holds the database it last read, by design.
          (.push kept (watched (str "A live query with " label) later)))))
    (let [db (staff) later (edited (d/derive db :double {:type :int} '[:find ?e ?d :where [?e :age ?a] [(* ?a 2) ?d]]))]
      (.push held later)
      (.push gone (watched "A derived attribute" db)))
    (let [db (staff)
          named (d/materialise db :named '[:find ?e ?n :where [?e :name ?n]])
          later (edited (d/materialise named :ivans '[:find ?e ?a :where [(:view :named) ?e "Ivan"] [?e :age ?a]]))]
      (.push held later)
      (.push gone (watched "A view" db) (watched "A view that reads a view" named)))
    (let [db (staff)]
      (.push held db)
      (.push kept (watched "The caller" db)))
    #js [held gone kept]))

(deftest what-outlives-a-query-keeps-no-database
  (async done
    (let [collect! (collector)
          state (set-up)
          gone (aget state 1)
          kept (aget state 2)]
      ;; A weak reference stays whole until the task that made it has
      ;; ended, so the collections and the questions come in later tasks.
      (js/setTimeout
       (fn []
         (collect!)
         (js/setTimeout
          (fn []
            (collect!)
            (dotimes [i (alength gone)]
              (let [watch (aget gone i)]
                (is (not (alive? watch 1)) (str (aget watch 0) " keeps the database it first read"))
                (is (not (alive? watch 2)) (str (aget watch 0) " keeps a column of the database it first read"))))
            ;; What is held on purpose is still there, so the collector
            ;; did not simply clear everything.
            (dotimes [i (alength kept)]
              (let [watch (aget kept i)]
                (is (alive? watch 1) (str (aget watch 0) " holds this database"))))
            (is (= (+ 2 (* 4 (count cases)) 1) (alength (aget state 0))))
            (done))
          20))
       20))))
