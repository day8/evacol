(ns example.smoke
  (:require [example.lifecycle :as lifecycle :refer [check]]
            [example.team :as team]
            [re-frame.core :as rf]
            [re-frame.substrate.plain-atom :as plain]
            [evacol.core :as d]
            [evacol.live :as live]))

(defn- exercise! [frame]
  (let [opts     {:frame frame}
        state    #(rf/app-db-value frame)
        snapshot #(get-in (state) [::team/team :current])
        edit!    #(rf/dispatch-sync [::team/pay {:edits %}] opts)
        pay!     #(edit! [[101 %]])
        members  (rf/subscribe [::team/members] opts)
        total    (rf/subscribe [::team/headcount] opts)
        cards    (rf/subscribe [::team/cards 100000] opts)
        card     (fn [id] (first (filter #(= id (:db/id (first %))) @cards)))
        earning  (rf/subscribe [::team/earner-count 100000] opts)
        top      (rf/subscribe [::team/highest-paid 0 1] opts)
        named    (rf/subscribe [::team/well-paid-engineers 100000] opts)
        ranked   (rf/subscribe [::team/ranked 1 0] opts)
        next-up  (rf/subscribe [::team/ranked 1 1] opts)
        cut      (rf/subscribe [::team/ranked-page 1 1] opts)
        eli      #{[102 "Eli"]}]
    (try
      (let [initial (snapshot)]
        (check (and (= eli @members) (= 1 @total)) "Unexpected initial team")
        (check (= #{[{:db/id 102 :name "Eli" :salary 120000}]} @cards) "Unexpected initial cards")
        (check (= 1 @earning) "A scalar count should be a bare number")
        (check (= [[120000 102]] @top) "Unexpected first page")
        (check (= ["Eli"] @named) "A subscription with rules should name the one engineer")
        (let [nobody (rf/subscribe [::team/earner-count 1000000] opts)]
          (check (nil? @nobody) "A count of nothing should be nil")
          (rf/unsubscribe nobody))
        (check (= [{:pay 120000 :person {:db/id 102 :name "Eli"}}] @ranked) "Unexpected first page")
        (check (= [{:pay 99000 :person {:db/id 101 :name "Maya"}}] @next-up) "Unexpected second page")
        ;; The same page, cut from one longer window by a second subscription.
        (check (= @next-up @cut) "A page cut from a longer window should be the page that the query cuts")
        (let [beyond (rf/subscribe [::team/ranked-page 20 40] opts)]
          (check (= [] @beyond) "A page past the end of the window should be empty")
          (rf/unsubscribe beyond))
        (pay! 100000)
        (let [qualified (snapshot)
              both @members
              eli-card (card 102)
              top-page @ranked]
          (check (= #{[101 "Maya"] [102 "Eli"]} both) "Employee should join")
          (check (= 2 @total) "Wrong count")
          (check (= 2 @earning) "The scalar count should follow an edit")
          (check (= #{"Eli" "Maya"} (set @named)) "A subscription with rules should follow an edit")
          (check (= 1 (:advances (live/status named))) "A subscription with rules should advance, not rebuild")
          (check (= [{:db/id 101 :name "Maya" :salary 100000}] (card 101)) "Card should join")
          (check (= [{:pay 100000 :person {:db/id 101 :name "Maya"}}] @next-up) "The second page should follow the salary")
          (check (= @next-up @cut) "A page cut from a longer window should follow the salary")
          (pay! 110000)
          (check (= [{:db/id 101 :name "Maya" :salary 110000}] (card 101)) "Card should follow the salary")
          (check (identical? eli-card (card 102)) "An unchanged card should keep identity")
          (check (identical? top-page @ranked) "A page that no edit reached should keep identity")
          (check (= (d/q '[:find (pull ?e [:name :salary]) :in $ ?minimum
                           :where [?e :salary ?pay] [(>= ?pay ?minimum)]]
                         (snapshot) 100000)
                    @cards)
                 "Cards should equal a fresh query")
          (check (= 110000 (:salary (d/pull (snapshot) [:salary] 101))) "Pay did not change")
          (check (identical? both @members) "Unchanged rows should keep identity")
          (check (= 2 (:advances (live/status members))) "Expected two incremental advances")
          (let [raised (snapshot)]
            (pay! 110000)
            (check (identical? raised (snapshot)) "Duplicate edit should reuse the snapshot")
            (rf/dispatch-sync [::team/undo] opts)
            (check (identical? qualified (snapshot)) "Undo should restore the exact snapshot")
            (pay! 98000)
            (check (and (= eli @members) (= 1 @total) (= 1 @earning)) "Employee should leave")
            (let [branch (::team/team (state))
                  visible @members]
              (edit! [[101 150000] [102 "invalid"]])
              (check (= :invalid-salary (::team/error (state))) "Expected rejected batch")
              (check (identical? branch (::team/team (state))) "Rejected batch consumed undo")
              (check (= 98000 (:salary (d/pull (snapshot) [:salary] 101))) "Partial write")
              (check (and (identical? visible @members) (= 1 @total)) "Rejected batch changed UI"))
            (rf/dispatch-sync [::team/undo] opts)
            (check (identical? qualified (snapshot)) "Undo lost after failed edit")
            (doseq [salary (take 24 (cycle [90000 95000 100000 120000]))]
              (let [previous @members
                    expected (if (< salary 100000) eli both)]
                (pay! salary)
                (check (nil? (::team/error (state))) "Stale validation error")
                (check (= expected @members) "Stale membership")
                (check (= (count expected) @total) "Stale downstream count")
                (when (= previous expected)
                  (check (identical? previous @members) "Result identity changed"))))
            (check (= 99000 (:salary (d/pull initial [:salary] 101))) "Parent snapshot changed")
            (check (= 110000 (:salary (d/pull raised [:salary] 101))) "Sibling salary changed")
            (check (= both (d/q team/seniors raised)) "Sibling view changed")
            ;; A page of a sorted list. Both now earn 120000, and the lower ID
            ;; comes first. The page's IDs go to a query that pulls their maps.
            (check (= [[120000 101]] @top) "A tie should go to the lower ID")
            (let [page (rf/subscribe [::team/cards-of (mapv second @top)] opts)]
              (try
                (check (= [{:db/id 101 :name "Maya" :salary 120000}] @page) "Unexpected page of maps")
                (pay! 125000)
                (check (= [[125000 101]] @top) "The page should follow the sort key")
                (check (= [{:db/id 101 :name "Maya" :salary 125000}] @page) "The page's maps should follow a raise")
                (let [shown @page]
                  (edit! [[102 119000]])
                  (check (= [[125000 101]] @top) "A raise off the page should leave the page alone")
                  (check (identical? shown @page) "A raise off the page should leave its maps alone"))
                (edit! [[102 130000]])
                (check (= [[130000 102]] @top) "The page should turn to the new highest")
                (finally (rf/unsubscribe page)))))))
      (finally
        (rf/unsubscribe top)
        (rf/unsubscribe named)
        (rf/unsubscribe earning)
        (rf/unsubscribe cut)
        (rf/unsubscribe next-up)
        (rf/unsubscribe ranked)
        (rf/unsubscribe cards)
        (rf/unsubscribe total)
        (rf/unsubscribe members)))))

;; Three handlers that have no view of their own: the second query of a
;; composite handler, a pure read with an argument, and a scalar pull that
;; d/q answers from the row it shows and a view refuses for another row.
(def ^:private members (live/query [::team/team :current] team/seniors))
(def ^:private paid
  (live/query [::team/team :current] '[:find ?e . :in $ ?pay :where [?e :salary ?pay]]))
(def ^:private named-by-pay
  (live/query [::team/team :current] '[:find (pull ?v [:name]) . :where [?e :salary ?v]]))

(rf/reg-sub ::members-and-paid
  {:sensitive [[]]}
  (fn [app-db [_ pay]] [(members app-db [::members]) (paid app-db [::paid pay])]))

(defn- unowned! [frame]
  (let [app-db (rf/app-db-value frame)
        both   (rf/subscribe [::members-and-paid 120000] {:frame frame})
        odd    {::team/team {:current (d/db-with (team/initial-snapshot)
                                                 [{:db/id 101 :salary 102} {:db/id 102 :salary -1}])}}]
    (try
      (check (= [#{[102 "Eli"]} 102] @both) "Wrong second query of a composite handler")
      (rf/dispatch-sync [::team/pay {:edits [[101 120000] [102 121000]]}] {:frame frame})
      (check (= [#{[101 "Maya"] [102 "Eli"]} 101] @both) "The second query did not follow an edit")
      (finally (rf/unsubscribe both)))
    (check (= #{[102]} (rf/compute-sub [::lifecycle/at-salary 120000] app-db)) "Wrong pure read with an argument")
    (check (= (if live/live-only "A pulled variable must be bound to entity IDs" {:db/id 102 :name "Eli"})
              (try (named-by-pay odd [::named-by-pay]) (catch :default refused (ex-message refused))))
           "A scalar pull beside a value that is no entity ID")))

(defn main []
  (rf/init! (live/adapter plain/adapter))
  (lifecycle/with-team! exercise!)
  (lifecycle/with-team! unowned!)
  (lifecycle/run-checks!)
  (println (str "PASS re-frame2 subscriptions, snapshot identity, undo, branching, failed transactions and lifecycle"
                (when live/live-only ", with the build option live-only"))))

(defn main-live-only
  "The same run in a build that sets the option, where a handler with no
   view of its own builds one and drops it."
  []
  (check live/live-only "This build does not set evacol.live/live-only")
  (main))
