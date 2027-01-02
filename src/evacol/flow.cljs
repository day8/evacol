(ns evacol.flow
  "A signed, left-deep join pipeline with persistent arrangements."
  (:require [evacol.binding :as binding :refer [add-weight add-weight! exact]]
            [evacol.histogram :as histogram]
            [evacol.ordered :as ordered]
            [evacol.query :as q]
            [evacol.project :as project]
            [evacol.pulled :as pulled]
            [evacol.shape :as shape]
            [evacol.storage :as storage]))

;; Between two steps a batch of changes is a JavaScript array that holds a
;; binding and then its weight, for each change. A step appends to the array
;; and looks nothing up. Equal bindings are added together, which hashes
;; them, only where a step can make one binding twice: when it drops
;; variables (:retain), reads a pattern with a wildcard, is an or, or had
;; both of its inputs change. Everywhere else the bindings that leave a step
;; differ by construction. An array is made and read inside one call of
;; advance. No step, index or result ever holds one.

(defn- size [delta] (/ (alength delta) 2))

(defn- push! [out binding w]
  (.push out binding (exact w binding))
  nil)

(defn- consolidate
  "Add the weights of equal bindings and leave out those that come to zero."
  [delta]
  (let [n (alength delta)
        sums (loop [i 0 m (transient {})]
               (if (< i n)
                 (recur (+ i 2) (add-weight! m (aget delta i) (aget delta (inc i))))
                 (persistent! m)))
        out (array)]
    (reduce-kv (fn [_ b w] (.push out b w) nil) nil sums)
    out))

(defn- settle
  "What leaves a step: its output with the variables that no later step
   reads dropped, and equal bindings added together where there can be any."
  [step raw merged?]
  (let [vars (:retain step)
        n (alength raw)
        kept (if vars
               (let [out (js/Array. n)]
                 (loop [i 0]
                   (when (< i n)
                     (aset out i (binding/retain (aget raw i) vars))
                     (aset out (inc i) (aget raw (inc i)))
                     (recur (+ i 2))))
                 out)
               raw)]
    (if (and (> n 2) (or vars merged?)) (consolidate kept) kept)))

(defn- left-index [index key-fn changes]
  ;; Only the map is transient. A bucket stays a small persistent map.
  (let [n (alength changes)]
    (loop [i 0 m (transient (or index {}))]
      (if (< i n)
        (let [binding (aget changes i)
              k (key-fn binding)
              bucket (add-weight (get m k {}) binding (aget changes (inc i)))]
          (recur (+ i 2) (if (zero? (count bucket)) (dissoc! m k) (assoc! m k bucket))))
        (persistent! m)))))

(defn- from-left [db {:keys [terms negative? left-key source access] :as step} delta out]
  (let [n (alength delta)
        ;; A single-valued column read by entity gives one value or none:
        ;; no set of values and no sequence of rows is made for it.
        table (when (and (= access :entity) (not (get-in db [:schema source :many?])))
                (get-in db [:tables source]))
        entity (nth terms 0)
        variable? (binding/variable? entity)]
    (loop [i 0]
      (when (< i n)
        (let [binding (aget delta i)
              w (aget delta (inc i))]
          (if table
            (let [e (if variable? (get binding entity) entity)
                  v (when (number? e) (storage/lookup-one table e))]
              (if negative?
                (when (nil? v) (push! out binding w))
                (when (some? v)
                  (when-some [b (q/unify terms binding (array e v))] (push! out b w)))))
            (let [rows (q/candidates db step (left-key binding))]
              (if negative?
                (when-not (seq rows) (push! out binding w))
                (reduce (fn [_ row]
                          (when-some [b (q/unify terms binding row)] (push! out b w)))
                        nil rows))))
          (recur (+ i 2)))))
    out))

(defn- from-right [{:keys [terms left right-key]} delta out]
  (reduce-kv
   (fn [_ row w]
     (reduce-kv
      (fn [_ binding support]
        (when-some [b (q/unify terms binding row)] (push! out b (* w support))))
      nil (get left (right-key row) {})))
   nil delta)
  out)

(defn- anti-right [before after {:keys [left right-key] :as step} delta out]
  ;; Only transitions through zero affect the answer. Count against the
  ;; complete snapshots so a replacement cannot briefly expose an absence.
  (run! (fn [k]
          (when-let [bindings (get left k)]
            (let [had (boolean (seq (q/candidates before step k)))
                  has (boolean (seq (q/candidates after step k)))]
              (when-not (= had has)
                (reduce-kv (fn [_ row w] (push! out row (if has (- w) w))) nil bindings)))))
        (into #{} (map right-key) (keys delta)))
  out)

(defn- advance-step [before after {:keys [kind run left negative?] :as step} dl dr]
  (let [out (array)]
    (if (= kind :expression)
      (let [n (alength dl)]
        (loop [i 0]
          (when (< i n)
            (when-some [b (run (aget dl i))] (push! out b (aget dl (inc i))))
            (recur (+ i 2)))))
      ;; dL join R_new + L_old join dR includes the cross term exactly once.
      (do
        (when (pos? (alength dl)) (from-left after step dl out))
        (when-not (or (zero? (count dr)) (zero? (count left)))
          (if negative?
            (anti-right before after step dr out)
            (from-right step dr out)))))
    out))

(declare advance-steps)

(defn- advance-or
  "Send the same changes through every branch and add what comes out. A
   binding that two branches accept leaves with weight two. Projection's
   support count turns that back into one row, which stays until the last
   branch lets go."
  [before after {:keys [branches] :as step} delta changes]
  (let [out (array)]
    [(reduce
      (fn [step i]
        (let [{:keys [steps locals]} (nth branches i)
              [active reached] (advance-steps before after steps delta changes false)
              n (alength reached)]
          ;; A variable local to a branch of or-join ends with the branch.
          (loop [j 0]
            (when (< j n)
              (.push out
                     (if locals (reduce dissoc (aget reached j) locals) (aget reached j))
                     (aget reached (inc j)))
              (recur (+ j 2))))
          (if (identical? active steps) step (assoc-in step [:branches i :steps] active))))
      step (range (count branches)))
     out]))

(defn- advance-steps
  "Carry a batch of changes through a list of steps. Return the steps with
   their new left indexes, the changes that left the last step, and the
   number that left each step."
  [before after steps delta changes top?]
  (loop [i 0 active steps delta delta work []]
    (if (= i (count steps))
      [active delta work]
      (let [step (nth steps i)
            left? (pos? (alength delta))
            ;; The projection drops and adds for a last step marked :fused.
            fused? (and top? (:fused step))]
        (if (= :or (:kind step))
          ;; A branch can hold a source that changed, even with no input.
          (if (and (not left?) (not-any? #(contains? changes %) (:deps step)))
            (recur (inc i) active delta (conj work 0))
            (let [[next-step out] (advance-or before after step delta changes)
                  next-delta (if fused? out (settle step out true))]
              (recur (inc i)
                     (if (identical? next-step step) active (assoc active i next-step))
                     next-delta (conj work (size next-delta)))))
          (let [dr (get changes (:source step))]
            ;; An idle stage has no work, but a later source can still change.
            (if (and (not left?) (zero? (count dr)))
              (recur (inc i) active delta (conj work 0))
              (let [;; The initial column scan already evaluated its guard.
                    scanned? (and top? (nil? before) (= i 1) (:scan-filter (first steps)))
                    raw (if scanned? delta (advance-step before after step delta dr))
                    next-delta (if fused?
                                 raw
                                 (settle step raw
                                         (and (not scanned?)
                                              (or (and left? (pos? (count dr))) (some #{'_} (:terms step))))))
                    ;; Only a join with a changed left input needs a new index.
                    ;; The rows of an input never change, so it needs none.
                    active (if (and left? (:source step))
                             (assoc active i (update step :left left-index (:left-key step) delta))
                             active)]
                (recur (inc i) active next-delta (conj work (size next-delta)))))))))))

(defn- join-pipeline
  "Seed a new plan with one empty (or parameter) binding. On every subsequent
   call only the input changes and each stage's previous left index are needed."
  [before after {:keys [steps projection seed void?] :as plan} changes]
  (let [[active delta work] (advance-steps before after steps
                                           (if (or before void?) (array) (array seed 1)) changes true)
        [projected output distinct] (project/advance projection delta)
        ;; The rows that left a fused last step are those the projection counted.
        work (if (:fused (peek steps)) (assoc work (dec (count work)) distinct) work)]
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

(defonce ^:private idle (array))

(defn- idle-work
  "What an advance reports when nothing left any of n steps."
  [n]
  (or (aget idle n)
      (aset idle n {:stage-deltas (vec (repeat n 0)) :output-count 0})))

(defn- watch
  "What a plan is asked when a transaction may pass it by, worked out once
   since the steps of a plan read what they read for good. An array: the
   work of an advance that nothing left any step of, and then for each step
   that reads a source its place among the steps, the source and the
   function that gives the key of a row of it. Nil for a plan that is
   never passed by: an or decides for itself, a pulled column reads facts
   that no step does, and the value-count form has no steps to ask."
  [plan]
  (when-not (or (:pulls plan) (:histogram plan))
    (let [steps (:steps plan)
          n (count steps)
          out (array (idle-work n))]
      (loop [i 0]
        (if (== i n)
          out
          (let [step (nth steps i)]
            (when-not (= :or (:kind step))
              (when-some [source (:source step)]
                (.push out i source (:right-key step)))
              (recur (inc i)))))))))

(defn- quiet
  "The work to report when the changes meet no binding that the steps
   hold, and nil when they meet one: every step that reads a changed
   source has no binding under the key of any changed row. Nothing then
   leaves any step, no index changes and the result stands."
  [plan changes]
  (when-some [watched (:watch plan)]
    (let [steps (:steps plan)
          n (alength watched)]
      (loop [i 1]
        (if (== i n)
          (aget watched 0)
          (let [dr (get changes (aget watched (inc i)))]
            (cond
              (zero? (count dr)) (recur (+ i 3))
              (let [left (:left (nth steps (aget watched i)))]
                (or (zero? (count left))
                    (let [right-key (aget watched (+ i 2))]
                      (reduce-kv (fn [_ row _]
                                   (if (contains? left (right-key row)) (reduced false) true))
                                 true dr))))
              (recur (+ i 3))
              :else nil)))))))

(defn advance [before after plan changes]
  (if-some [work (when (some? before) (quiet plan changes))]
    [plan {} work]
    (let [moved (cond
                  (:ordered plan) (ordered-pipeline before after plan changes)
                  (:pulls plan) (pulled-pipeline before after plan changes)
                  (:histogram plan) (histogram/advance before after plan changes)
                  :else (join-pipeline before after plan changes))]
      ;; A form other than plain rows shows the rows, once they have moved.
      (if (:shape plan)
        (assoc moved 0 (shape/present (nth moved 0) (nth moved 1)))
        moved))))

(defn- fuse
  "Mark the last step when the projection keeps the very variables that the
   step's :retain keeps. The projection then drops the others and adds equal
   rows together, once, and the step does neither."
  [plan]
  (let [steps (:steps plan)
        vars (:retain (peek steps))
        {:keys [basis terms]} (:projection plan)]
    ;; They differ when :with keeps a variable that :find does not show.
    (if (and vars (= (set vars) (set (or basis (filter symbol? terms)))))
      (assoc-in plan [:steps (dec (count steps)) :fused] true)
      plan)))

(defn prepare
  "Compile and seed one query against this snapshot, with its right-side indexes."
  ([db query inputs] (prepare db query inputs nil))
  ([db query inputs reuse]
   (let [plan (fuse (q/compile-query db query inputs))
         plan (assoc plan :watch (watch plan))
         prepared (q/arrange db (:steps plan) reuse)
         [loaded] (advance nil prepared plan {})]
     [prepared loaded])))
