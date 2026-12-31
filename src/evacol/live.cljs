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
;; True once `adapter` has wrapped an adapter. Only a debug build writes or
;; reads it. A handler that runs with no reaction has been left unmanaged by a
;; program that wrapped no adapter, and is told so. Under a wrapped adapter it
;; is a caller such as rf/compute-sub, which wants the one answer it gets.
(def ^:private ^boolean wrapped? false)

;; A build option, set with :closure-defines {evacol.live/live-only true}.
;; A handler that finds no view of its own answers with d/q. With the option
;; it answers with a view that it builds and drops, so that an application
;; that never calls d/q does not carry the fresh query engine.
(goog-define live-only false)

;; What a reaction keeps of one query. An owner holds nil before the first
;; read, a state while it follows a database, and ::closed afterwards.
;;
;; Every subscription of a frame is evaluated on every event, and most of
;; them find that nothing they read has changed. So a state is changed in
;; place as it follows a database, and only a build makes another. Nothing
;; outside this namespace is given one.
;;
;; handler and inputs say whose state it is, and query-v is a vector whose
;; arguments were found equal to inputs. db is the database the state reads,
;; and the state is counted among the readers of db. shown is what the
;; subscription sees and deps the plan's :deps as an array. The rest are
;; the counters that `status` reports: marks says which of :last-work and
;; :last-batches the map has, and in which order.
(deftype State [handler ^:mutable inputs ^:mutable query-v
                ^:mutable db ^:mutable arrangements
                ^:mutable plan ^:mutable shown deps
                builds ^:mutable advances ^:mutable skips
                ^:mutable work ^:mutable batches ^:mutable marks])

(defn status
  "Diagnostic counters for a materialised reaction. Nil before first evaluation
   or after disposal. No facts, arguments or result tuples are returned."
  [reaction]
  (when-let [owner (.get owners reaction)]
    (let [^State state @owner]
      (when (instance? State state)
        (let [stats {:builds (.-builds state) :advances (.-advances state) :skips (.-skips state)}
              work (.-work state)
              batches (.-batches state)]
          (assoc (case (.-marks state)
                   0 stats
                   1 (assoc stats :last-batches batches)
                   2 (assoc stats :last-work work :last-batches batches)
                   (assoc stats :last-batches batches :last-work work))
                 :indexes (shared/describe (.-db state) (.-arrangements state))))))))

(defn- release!
  "Let go of what the owner holds and leave replacement with it. An owner
   that is closed stays closed."
  [owner replacement]
  (let [^State state @owner]
    (when-not (= ::closed state)
      (vreset! owner replacement)
      (when (instance? State state)
        (shared/release! (.-db state) (.-arrangements state))
        (transition/release! (.-db state))))))

(defn- rows [plan] (get-in plan [:projection :result]))

(defn- result
  "What the subscription sees: the rows, or the value that the form of
   :find makes of them."
  [plan]
  (if (some? (:shape plan)) (:shown plan) (rows plan)))

(defn- build
  "A state for db that holds no index yet and is not counted among the
   readers of db."
  [db query inputs handler ^State old]
  ;; Select only indexes this plan reads. Each may already be maintained
  ;; by the database or by a different reaction on the same source value.
  (let [[prepared plan] (flow/prepare (assoc db :arrangements {}) query inputs
                                      (shared/lookup db))
        before (when old (.-plan old))
        prior (rows before)
        ;; Equality descends a map on the call stack. Maps that a recursive
        ;; pattern nested too deep for that count as a new result.
        plan (if (and prior (if (some :recursive? (:pulls plan))
                              (try (= prior (rows plan)) (catch :default _ false))
                              (= prior (rows plan))))
               (assoc-in plan [:projection :result] prior)
               plan)
        ;; The value shown before stands where its rows do.
        plan (if (and (:shape plan) before) (shape/carry before plan) plan)]
    (State. handler inputs nil db (:arrangements prepared)
            plan (result plan) (to-array (:deps plan))
            (if old (inc (.-builds old)) 1) (if old (.-advances old) 0) (if old (.-skips old) 0)
            nil nil 0)))

(defn- once
  "The answer of a view that is built for one read and dropped. Nothing is
   retained for it, so nothing is released, and it starts from no earlier
   state: the one an owner holds may be another query's."
  [db query inputs]
  (.-shown ^State (build db query inputs nil nil)))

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

(defn- reads?
  "Whether any of the changed sources is one the plan reads."
  [deps changes]
  (let [n (alength deps)]
    (loop [i 0]
      (cond
        (== i n) false
        (contains? changes (aget deps i)) true
        :else (recur (inc i))))))

(defn- move!
  "Make next-db the database that the state reads, with the arrangements
   its plan was left with, and let the one before go."
  [^State state next-db arrangements]
  (let [db (.-db state)
        held (.-arrangements state)]
    (if (and (identical? arrangements held) (settled? db next-db held))
      ;; Nothing the arrangements index has changed, so they are held as before.
      (do (transition/observe! next-db)
          (set! (.-db state) next-db))
      ;; Take the new references first since unchanged columns may be
      ;; shared across edits.
      (let [indexes (shared/retain! next-db arrangements)]
        (transition/observe! next-db)
        (set! (.-db state) next-db)
        (set! (.-arrangements state) indexes)
        (shared/release! db held)))
    (transition/release! db)))

(defn- ^boolean current?
  "Whether a state is still the one its owner holds, reading db."
  [owner ^State state db]
  (and (identical? state @owner) (identical? db (.-db state))))

(defn- follow!
  "The answer for next-db by the changes handed to a state, which is taken
   there with it. Nothing of the state changes until the whole query has
   succeeded.

   A value may be a map type of the caller's own, and reading one runs the
   caller's code: when the batches of a handoff are added together, and
   when an advance compares a changed value with an argument. That code can
   close the reaction or read it again. So everything is read from the
   state before any of it can run, and the state is written only if it is
   then still as it was; otherwise the answer is given and nothing kept."
  [owner ^State state next-db handed]
  (let [db (.-db state)
        arrangements (.-arrangements state)
        plan (.-plan state)
        shown (.-shown state)
        changes (transition/changes handed)]
    (if (reads? (.-deps state) changes)
      (let [before (assoc db :arrangements arrangements)
            prepared (assoc next-db :arrangements arrangements)
            after (if (seq arrangements)
                    (let [reuse (shared/lookup next-db)]
                      (reduce-kv #(q/maintain %1 %2 %3 reuse) prepared changes))
                    prepared)
            [next-plan _ work] (flow/advance before after plan changes)
            shown (result next-plan)]
        (when (current? owner state db)
          (move! state next-db (:arrangements after))
          (set! (.-plan state) next-plan)
          (set! (.-shown state) shown)
          (set! (.-advances state) (inc (.-advances state)))
          (set! (.-work state) work)
          ;; :last-work goes after :last-batches where a skip had left that alone.
          (when (< (.-marks state) 2) (set! (.-marks state) (+ 2 (.-marks state))))
          (set! (.-batches state) (transition/span handed)))
        shown)
      (do (when (current? owner state db)
            (move! state next-db arrangements)
            (set! (.-skips state) (inc (.-skips state)))
            (set! (.-work state) nil)
            (set! (.-marks state) 1)
            (set! (.-batches state) (transition/span handed)))
          shown))))

(defn- evaluate!
  "The answer for db. state is what the owner held when this read began:
   nil, or the state of this handler and these arguments."
  [owner ^State state db query inputs handler]
  (if (and state (identical? db (.-db state)))
    (.-shown state)
    (if-some [handed (when state (transition/handoff (.-db state) db))]
      (follow! owner state db handed)
      ;; First read, undo, restore or an expired handoff.
      ;; Never guess a delta from an ID.
      (let [^State built (build db query inputs handler state)]
        ;; A build realises a lazy sequence among the arguments, which runs
        ;; code of the caller's. If that closed the reaction or read it
        ;; again, the owner no longer holds what this read began with, and
        ;; the answer is given without being kept.
        (when (identical? state @owner)
          ;; Publish only after the whole query succeeds. Take the new
          ;; references first since unchanged columns may be shared across edits.
          (set! (.-arrangements built) (shared/retain! db (.-arrangements built)))
          (transition/observe! db)
          (release! owner built))
        (.-shown built)))))

(defn query
  "Layer-one handler for rf/reg-sub. Path selects a database in app-db.
   Arguments following the subscription ID supply the query's inputs.
   Outside a managed reaction each call is a fresh query, or with the
   build option live-only a view that is built and dropped."
  [path query-form]
  (when-not (and (vector? path) (vector? query-form))
    (throw (ex-info "Expected a database path and a query vector" {})))
  (let [handler (js-obj)
        warned? (when ^boolean goog.DEBUG (volatile! false))]
    (fn [app-db query-v]
      (let [db (get-in app-db path)
            owner *owner*
            ;; Nil, ::closed or a state, which is the only one read as a state.
            ^State old (when owner @owner)
            ;; A composite handler can call several queries synchronously.
            ;; Only the first may use this reaction's incremental state.
            ^State state (when (and (instance? State old) (identical? handler (.-handler old))) old)
            ;; re-frame2 hands a reaction the same query vector every time.
            ;; A vector whose arguments were found equal to the state's is
            ;; known by identity from then on.
            known? (and state (identical? query-v (.-query-v state)))]
        (if (and known? (identical? db (.-db state)))
          (.-shown state)
          (let [inputs (if known? (.-inputs state) (subvec query-v 1))
                ;; Comparing the arguments realises a lazy sequence among
                ;; them, which runs code of the caller's. The state is still
                ;; this reaction's only if the owner holds it afterwards.
                own? (and owner (or (nil? old) known?
                                    (and state (= inputs (.-inputs state)) (identical? state @owner))))]
            (cond
              (nil? db) (do (when (and own? old) (release! owner nil)) (q/blank query-form))
              (not own?) (do
                           (when ^boolean goog.DEBUG
                             (when (and (nil? owner) (not wrapped?) (not @warned?))
                               (vreset! warned? true)
                               (js/console.warn (str "live/query is " (if ^boolean live-only "building a view that it drops" "running a fresh query")
                                                     " outside a managed reaction. Wrap your re-frame2 adapter with live/adapter to maintain the result."))))
                           (if ^boolean live-only
                             (once db query-form inputs)
                             (apply d/q query-form db inputs)))
              :else (try
                      (let [shown (evaluate! owner state db query-form inputs handler)]
                        ;; The state has served a vector whose arguments are
                        ;; its own. A state that was built again is another
                        ;; object, which meets the vector at its next read.
                        (when (and state (not known?))
                          (set! (.-inputs state) inputs)
                          (set! (.-query-v state) query-v))
                        shown)
                      (catch :default error
                        (release! owner nil)
                        (throw error))))))))))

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
  (when ^boolean goog.DEBUG (set! wrapped? true))
  (or (.get adapters base)
      (let [wrapped (assoc base :make-derived-value
                           (fn [sources f]
                             (if (= 1 (count sources))
                               (make-owned make listen dispose sources f)
                               (make sources f))))]
        (.set adapters base wrapped)
        (.set adapters wrapped wrapped)
        wrapped)))
