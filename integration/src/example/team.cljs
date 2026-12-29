(ns example.team
  "These registrations work with a UI adapter or the headless smoke test."
  (:require [re-frame.core :as rf]
            [evacol.core :as d]
            [evacol.live :as live]))

(def seniors
  '[:find ?e ?name
    :where
    [?e :dept :engineering]
    [?e :salary ?s]
    [(>= ?s 100000)]
    [?e :name ?name]])

(defn initial-snapshot []
  (-> (d/empty-db {:name   {:type :string}
                   :dept   {:type :keyword}
                   :salary {:type :int}})
      (d/db-with [{:db/id 101 :name "Maya" :salary 99000 :dept :engineering}
                  {:db/id 102 :name "Eli" :salary 120000 :dept :engineering}])))

;; Keep the live snapshot and the undo slot together behind one classified path.
(rf/reg-classification ::snapshots {:sensitive [[::team]]})

(rf/reg-event ::start
  (fn [{:keys [db]} _]
    {:db (assoc (dissoc db ::error) ::team {:current (initial-snapshot)})}))

(defn- apply-pay [db edits]
  (let [current (get-in db [::team :current])
        tx (mapv (fn [[id salary]] {:db/id id :salary salary}) edits)
        updated (d/db-with current tx)]
    (if (identical? updated current)
      db
      (assoc db ::team {:current updated :previous current}))))

(rf/reg-event ::pay
  {:sensitive [[:edits]]}
  (fn [{:keys [db]} [_ {:keys [edits]}]]
    (try
      {:db (apply-pay (dissoc db ::error) edits)}
      (catch :default cause
        ;; A rejected salary leaves both the active database and undo slot intact.
        (if (= :salary (:attribute (ex-data cause)))
          {:db (assoc db ::error :invalid-salary)}
          (throw cause))))))

(rf/reg-event ::undo
  (fn [{:keys [db]} _]
    (let [db (dissoc db ::error)]
      {:db (if-let [previous (get-in db [::team :previous])]
             (assoc db ::team {:current previous})
             db)})))

(rf/reg-sub ::members
  {:sensitive [[]]}
  (live/query [::team :current] seniors))

(rf/reg-sub ::earners
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?e :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

;; Each row holds a map, and the map follows the facts it was pulled from.
(rf/reg-sub ::cards
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (pull ?e [:name :salary]) :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

;; Rules name the clauses that several subscriptions share. They are an
;; input of the query, and the handler appends them, so a component
;; subscribes with the threshold alone.
(def rules
  '[[(engineer ?e) [?e :dept :engineering]]
    [(well-paid ?e ?minimum) [?e :salary ?pay] [(>= ?pay ?minimum)]]])

(def ^:private well-paid-engineers
  (live/query [::team :current]
              '[:find [?name ...] :in $ ?minimum %
                :where (engineer ?e) (well-paid ?e ?minimum) [?e :name ?name]]))

(rf/reg-sub ::well-paid-engineers
  {:sensitive [[]]}
  (fn [app-db subscription] (well-paid-engineers app-db (conj subscription rules))))

;; The best paid first, a page at a time, each row as a map. The query
;; keeps the order and pulls the people of the page alone. The page is
;; an argument.
(rf/reg-sub ::ranked
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find ?pay (pull ?e [:name]) :keys pay person
                :in $ ?size ?from
                :where [?e :salary ?pay]
                :order-by [?pay :desc] :limit ?size :offset ?from]))

;; A page cut from one longer window. Each page of ::ranked is a live
;; query of its own, which is built when the page is opened. This reads
;; one window of 400, so moving to another page builds nothing.
(rf/reg-sub ::ranked-page
  {:inputs [[::ranked 400 0]] :sensitive [[]]}
  (fn [[ranked] [_ size from]]
    (let [end (count ranked)]
      (subvec ranked (min from end) (min (+ from size) end)))))

(rf/reg-sub ::headcount
  {:inputs [[::members]]}
  (fn [[members] _] (count members)))

;; The scalar form of :find gives one number where rows would give a set
;; that holds one row. A count of nothing is no row, so the value is nil
;; when nobody qualifies.
(rf/reg-sub ::earner-count
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find (count ?e) . :in $ ?minimum
                :where [?e :salary ?pay] [(>= ?pay ?minimum)]]))

;; An order that a query cannot give is sorted here. A live query keeps
;; a row of sort key and ID for each person, and an ordinary subscription
;; sorts the rows with a comparator of its own and takes a page.
(rf/reg-sub ::by-pay
  {:sensitive [[]]}
  (live/query [::team :current] '[:find ?pay ?e :where [?e :salary ?pay]]))

(defn- highest-first [[pay id] [other-pay other-id]]
  (if (= pay other-pay) (compare id other-id) (compare other-pay pay)))

(rf/reg-sub ::highest-paid
  {:inputs [[::by-pay]] :sensitive [[]]}
  (fn [[rows] [_ offset size]]
    (into [] (comp (drop offset) (take size)) (sort highest-first rows))))

;; The maps of the entities given, and of no others. A component passes
;; the IDs of the page it shows, so a long list pulls one page of maps.
(rf/reg-sub ::cards-of
  {:sensitive [[]]}
  (live/query [::team :current]
              '[:find [(pull ?e [:name :salary]) ...] :in $ [?e ...]
                :where [?e :name _]]))
