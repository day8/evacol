(ns evacol.flow
  "A signed, left-deep join pipeline with persistent arrangements."
  (:require [evacol.binding :as binding]
            [evacol.histogram :as histogram]
            [evacol.ordered :as ordered]
            [evacol.query :as q]
            [evacol.project :as project]
            [evacol.pulled :as pulled]
            [evacol.shape :as shape]))

(defn- emit [weights tuple change]
  (if (nil? tuple)
    weights
    (let [n (+ (get weights tuple 0) change)]
      (when-not (js/Number.isSafeInteger n)
        (throw (ex-info "Weight overflow" {:tuple tuple})))
      (if (zero? n) (dissoc weights tuple) (assoc weights tuple n)))))

(defn- left-index [index key-fn changes]
  (reduce-kv (fn [m binding w]
               (let [k (key-fn binding)
                     bucket (emit (get m k {}) binding w)]
                 (if (seq bucket) (assoc m k bucket) (dissoc m k))))
             (or index {}) changes))

(defn- from-left [db {:keys [terms negative? left-key] :as step} delta]
  (reduce-kv
   (fn [out binding w]
     (let [rows (q/candidates db step (left-key binding))]
       (if negative?
         (if (seq rows) out (emit out binding w))
         (reduce (fn [m row] (emit m (q/unify terms binding row) w)) out rows))))
   {} delta))

(defn- from-right [{:keys [terms left right-key]} out delta]
  (reduce-kv
   (fn [m row w]
     (reduce-kv
      (fn [acc binding support]
        (emit acc (q/unify terms binding row) (* w support)))
      m (get left (right-key row) {})))
   out delta))

(defn- anti-right [before after {:keys [left right-key] :as step} out delta]
  ;; Only transitions through zero affect the answer. Count against the
  ;; complete snapshots so a replacement cannot briefly expose an absence.
  (reduce (fn [m k]
            (if-let [bindings (get left k)]
              (let [had (boolean (seq (q/candidates before step k)))
                    has (boolean (seq (q/candidates after step k)))]
                (if (= had has) m
                    (reduce-kv (fn [acc row w] (emit acc row (if has (- w) w))) m bindings)))
              m))
          out (into #{} (map right-key) (keys delta))))

(defn- prune [step delta]
  (if-let [vars (:retain step)]
    (reduce-kv (fn [m b w] (emit m (binding/retain b vars) w)) {} delta)
    delta))

(defn- advance-step [before after {:keys [kind run left negative?] :as step} dl dr]
  (if (= kind :expression)
    (reduce-kv (fn [m b w] (emit m (run b) w)) {} dl)
    ;; dL join R_new + L_old join dR includes the cross term exactly once.
    (let [base (if (zero? (count dl)) {} (from-left after step dl))]
      (cond
        (or (zero? (count dr)) (zero? (count left))) base
        negative? (anti-right before after step base dr)
        :else (from-right step base dr)))))

(declare advance-steps)

(defn- advance-or
  "Send the same changes through every branch and add what comes out. A
   binding that two branches accept leaves with weight two. Projection's
   support count turns that back into one row, which stays until the last
   branch lets go."
  [before after {:keys [branches] :as step} delta changes]
  (reduce
   (fn [[step out] i]
     (let [{:keys [steps locals] :as branch} (nth branches i)
           [active reached] (advance-steps before after steps delta changes false)
           ;; A variable local to a branch of or-join ends with the branch.
           reached (if locals
                     (reduce-kv (fn [m b w] (emit m (reduce dissoc b locals) w)) {} reached)
                     reached)]
       [(if (identical? active steps) step (assoc-in step [:branches i :steps] active))
        (if (zero? (count out)) reached (reduce-kv emit out reached))]))
   [step {}] (range (count branches))))

(defn- advance-steps
  "Carry a batch of changes through a list of steps. Return the steps with
   their new left indexes, the changes that left the last step, and the
   number that left each step."
  [before after steps delta changes top?]
  (loop [i 0 active steps delta delta work []]
    (if (= i (count steps))
      [active delta work]
      (let [step (nth steps i)
            left? (pos? (count delta))]
        (if (= :or (:kind step))
          ;; A branch can hold a source that changed, even with no input.
          (if (and (not left?) (not-any? #(contains? changes %) (:deps step)))
            (recur (inc i) active delta (conj work 0))
            (let [[next-step out] (advance-or before after step delta changes)
                  next-delta (prune step out)]
              (recur (inc i)
                     (if (identical? next-step step) active (assoc active i next-step))
                     next-delta (conj work (count next-delta)))))
          (let [dr (get changes (:source step))]
            ;; An idle stage has no work, but a later source can still change.
            (if (and (not left?) (zero? (count dr)))
              (recur (inc i) active delta (conj work 0))
              (let [;; The initial column scan already evaluated its guard.
                    raw (if (and top? (nil? before) (= i 1) (:scan-filter (first steps)))
                          delta
                          (advance-step before after step delta dr))
                    next-delta (prune step raw)
                    ;; Only a join with a changed left input needs a new index.
                    ;; The rows of an input never change, so it needs none.
                    active (if (and left? (:source step))
                             (assoc active i (update step :left left-index (:left-key step) delta))
                             active)]
                (recur (inc i) active next-delta (conj work (count next-delta)))))))))))

(defn- join-pipeline
  "Seed a new plan with one empty (or parameter) binding. On every subsequent
   call only the input changes and each stage's previous left index are needed."
  [before after {:keys [steps projection seed void?] :as plan} changes]
  (let [[active delta work] (advance-steps before after steps
                                           (if (or before void?) {} {seed 1}) changes true)
        [projected output] (project/advance projection delta)]
    [(cond-> plan
       (not (identical? active steps)) (assoc :steps active)
       (not (identical? projected projection)) (assoc :projection projected))
     output {:stage-deltas work :output-count (count output)}]))

(defn- pulled-pipeline
  "The pipeline of a plan with pulled columns. Its clauses find rows of
   entity IDs, kept in :base as any projection is. The stage after it
   holds the rows of maps, which are the result that the view shows."
  [before after {:keys [pulls base] :as plan} changes]
  (let [stage (if base (:projection plan) (pulled/start pulls))
        ;; The clauses run as the plan of any view does, on its own projection.
        inner (if base (assoc plan :projection base) plan)
        [found moved stats] (if (:histogram plan)
                              (histogram/advance before after inner changes)
                              (join-pipeline before after inner changes))
        [next-stage output pulled] (pulled/advance before after pulls stage moved changes false)]
    [(if (and base (identical? found inner) (identical? next-stage stage))
       plan
       (assoc found :base (:projection found) :projection next-stage))
     output (assoc stats :output-count (count output) :entities-pulled pulled)]))

(defn refresh
  "Pull every entity of a plan again, after a change that no transaction
   reports. Return the plan and the rows that entered and left."
  [db {:keys [pulls projection ordered window] :as plan}]
  (let [[stage output] (if ordered
                         (pulled/window nil db pulls projection (:result window) {} {} true)
                         (pulled/advance nil db pulls projection {} {} true))
        plan (if (identical? stage projection) plan (assoc plan :projection stage))]
    [(if (:shape plan) (shape/present plan output) plan) output]))

(defn- ordered-pipeline
  "The pipeline of a plan with an order, a limit or an offset. Its clauses
   find rows, kept in :base as any projection is. The stage after them
   keeps every row in order and cuts the window, which is the result that
   the view shows. With a pulled column the window is kept in :window as
   rows of IDs, and a last stage shows its rows as maps, so only the
   entities of the window are pulled. Every row that enters the result is
   held to the rule that a pulled variable holds entity IDs, as it is in a
   view with no order."
  [before after {:keys [ordered pulls base] :as plan} changes]
  (let [stage (when base (:projection plan))
        inner (if base (assoc plan :projection base) plan)
        [found moved stats] (if (:histogram plan)
                              (histogram/advance before after inner changes)
                              (join-pipeline before after inner changes))
        _ (when pulls (pulled/check-entering pulls moved))
        window (cond (nil? base) ordered/start pulls (:window plan) :else stage)
        [next-window entered] (ordered/advance ordered window moved)
        [next-stage output pulled] (if pulls
                                     (pulled/window before after pulls stage (:result next-window)
                                                    entered changes false)
                                     [next-window entered])]
    [(if (and base (identical? found inner) (identical? next-window window) (identical? next-stage stage))
       plan
       (cond-> (assoc found :base (:projection found) :projection next-stage)
         pulls (assoc :window next-window)))
     output (cond-> (assoc stats :output-count (count output))
              pulls (assoc :entities-pulled pulled))]))

(defn advance [before after plan changes]
  (let [moved (cond
                (:ordered plan) (ordered-pipeline before after plan changes)
                (:pulls plan) (pulled-pipeline before after plan changes)
                (:histogram plan) (histogram/advance before after plan changes)
                :else (join-pipeline before after plan changes))]
    ;; A form other than plain rows shows the rows, once they have moved.
    (if (:shape plan)
      (assoc moved 0 (shape/present (nth moved 0) (nth moved 1)))
      moved)))

(defn prepare
  "Compile and seed one query against this snapshot, with its right-side indexes."
  ([db query inputs] (prepare db query inputs nil))
  ([db query inputs reuse]
   (let [plan (q/compile-query db query inputs)
         prepared (q/arrange db (:steps plan) reuse)
         [loaded] (advance nil prepared plan {})]
     [prepared loaded])))
