(ns evacol.live
  "Subscription-owned queries. The adapter owns lifetimes, the database owns facts."
  (:require [evacol.core :as d]
            [evacol.flow :as flow]
            [evacol.query :as q]
            [evacol.shape :as shape]
            [evacol.shared :as shared]
            [evacol.transition :as transition]))

;; The binding lasts for a single synchronous computation, never for a frame.
;; The persistent owner is the concrete reaction supplied by the adapter.
(def ^:dynamic ^:private *owner* nil)
(defonce ^:private owners (js/WeakMap.))
(defonce ^:private adapters (js/WeakMap.))

(defn status
  "Diagnostic counters for a materialised reaction. Nil before first evaluation
   or after disposal. No facts, arguments or result tuples are returned."
  [reaction]
  (when-let [owner (.get owners reaction)]
    (let [{:keys [stats db arrangements]} @owner]
      (when stats (assoc stats :indexes (shared/describe db arrangements))))))

(defn- release! [owner replacement]
  (let [state @owner]
    (vreset! owner replacement)
    (when-let [db (:db state)]
      (shared/release! db (:arrangements state))
      (transition/release! db))))

(defn- rows [plan] (get-in plan [:projection :result]))

(defn- result
  "What the subscription sees: the rows, or the value that the form of
   :find makes of them."
  [plan]
  (if (some? (:shape plan)) (:shown plan) (rows plan)))

(defn- build [db query inputs old]
  ;; Select only indexes this plan reads. Each may already be maintained
  ;; by the database or by a different reaction on the same source value.
  (let [[prepared plan] (flow/prepare (assoc db :arrangements {}) query inputs
                                      (shared/lookup db))
        prior (rows (:plan old))
        ;; Equality descends a map on the call stack. Maps that a recursive
        ;; pattern nested too deep for that count as a new result.
        plan (if (and prior (if (some :recursive? (:pulls plan))
                              (try (= prior (rows plan)) (catch :default _ false))
                              (= prior (rows plan))))
               (assoc-in plan [:projection :result] prior)
               plan)
        ;; The value shown before stands where its rows do.
        plan (if (and (:shape plan) (:plan old)) (shape/carry (:plan old) plan) plan)]
    {:db db :plan plan :arrangements (:arrangements prepared)
     :stats (-> (or (:stats old) {:builds 0 :advances 0 :skips 0})
                (update :builds inc)
                (dissoc :last-work :last-batches))}))

(defn- settled?
  "Whether the arrangements that a reaction reads are held for next-db just
   as they are for db: each indexes a table or a view that is the same
   object in both, and the database keeps the same arrangements of its own
   for it. Taking them for next-db and letting them go for db would then
   raise and lower the same count."
  [db next-db arrangements]
  (reduce-kv (fn [_ source _]
               (if (and (identical? (shared/relation db source) (shared/relation next-db source))
                        (identical? (get (:arrangements db) source) (get (:arrangements next-db) source)))
                 true
                 (reduced false)))
             true arrangements))

(defn- step [{:keys [db plan arrangements stats] :as old} next-db changes span]
  (if (some #(contains? changes %) (:deps plan))
    (let [before (assoc db :arrangements arrangements)
          prepared (assoc next-db :arrangements arrangements)
          after (if (seq arrangements)
                  (let [reuse (shared/lookup next-db)]
                    (reduce-kv #(q/maintain %1 %2 %3 reuse) prepared changes))
                  prepared)
          [next-plan _ work] (flow/advance before after plan changes)]
      (assoc old :db next-db :plan next-plan :arrangements (:arrangements after)
             :stats (assoc stats :advances (inc (:advances stats)) :last-work work :last-batches span)))
    (assoc old :db next-db
           :stats (-> stats
                      (assoc :skips (inc (:skips stats)) :last-batches span)
                      (dissoc :last-work)))))

(defn- evaluate! [owner db query inputs handler]
  (let [old @owner
        previous (:db old)]
    (if (identical? db previous)
      (result (:plan old))
      (let [handed (and previous (transition/handoff previous db))
            next-state (if handed
                         (step old db (:changes handed) (:span handed))
                         ;; First read, undo, restore or an expired handoff.
                         ;; Never guess a delta from an ID.
                         (assoc (build db query inputs old) :handler handler :inputs inputs))]
        ;; Publish only after the whole query succeeds.
        (if (and handed
                 (identical? (:arrangements next-state) (:arrangements old))
                 (settled? previous db (:arrangements old)))
          ;; Nothing the arrangements index has changed, so they are held as before.
          (do (transition/observe! db)
              (vreset! owner next-state)
              (transition/release! previous))
          ;; Take the new references first since unchanged columns may be
          ;; shared across edits.
          (let [indexes (shared/retain! db (:arrangements next-state))]
            (transition/observe! db)
            (release! owner (assoc next-state :arrangements indexes))))
        (result (:plan next-state))))))

(defn query
  "Layer-one handler for rf/reg-sub. Path selects a database in app-db.
   Arguments following the subscription ID supply the query's inputs.
   Outside a managed reaction, use a fresh query."
  [path query-form]
  (when-not (and (vector? path) (vector? query-form))
    (throw (ex-info "Expected a database path and a query vector" {})))
  (let [handler (js-obj)
        warned? (when ^boolean goog.DEBUG (volatile! false))]
    (fn [app-db query-v]
      (let [db (get-in app-db path)
            inputs (subvec query-v 1)
            owner *owner*
            old (when owner @owner)
            ;; A composite handler can call several queries synchronously.
            ;; Only the first may use this reaction's incremental state.
            own? (and owner (or (nil? old)
                                (and (identical? handler (:handler old))
                                     (= inputs (:inputs old)))))]
        (cond
          (nil? db) (do (when (and own? old) (release! owner nil)) (q/blank query-form))
          (not own?) (do
                       (when ^boolean goog.DEBUG
                         (when (and (nil? owner) (not @warned?))
                           (vreset! warned? true)
                           (js/console.warn "live/query is running a fresh query outside a managed reaction. Wrap your re-frame2 adapter with live/adapter to maintain the result.")))
                       (apply d/q query-form db inputs))
          :else (try
                  (evaluate! owner db query-form inputs handler)
                  (catch :default error
                    (release! owner nil)
                    (throw error))))))))

(defn- make-owned [make listen dispose sources f]
  (let [owner (volatile! nil)
        compute (fn [input] (binding [*owner* owner] (f input)))
        reaction (try (make sources compute)
                      (catch :default error
                        (release! owner ::closed)
                        (throw error)))
        close! (fn [& _]
                 (.delete owners reaction)
                 (release! owner ::closed))]
    (try
      (.set owners reaction owner)
      (listen reaction close!)
      reaction
      (catch :default error
        (close!)
        (dispose reaction)
        (throw error)))))

(defn adapter
  "Decorate the adapter once at rf/init!. Re-frame shares one reaction per
   frame and concrete query vector. Its disposal releases the incremental plan."
  [{make :make-derived-value listen :add-on-dispose! dispose :dispose! :as base}]
  (when-not (every? fn? [make listen dispose])
    (throw (ex-info "Live queries require disposable derived values" {})))
  (or (.get adapters base)
      (let [wrapped (assoc base :make-derived-value
                           (fn [sources f]
                             (if (= 1 (count sources))
                               (make-owned make listen dispose sources f)
                               (make sources f))))]
        (.set adapters base wrapped)
        (.set adapters wrapped wrapped)
        wrapped)))
