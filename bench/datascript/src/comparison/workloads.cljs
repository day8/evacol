(ns comparison.workloads
  "Optimised browser workloads. Each operation starts from a fixed snapshot.
   All checks and input construction stay outside the measured calls."
  (:require [comparison.fixtures :as f]
            [comparison.timing :refer [measure query-pair samples]]
            [comparison.verify :as verify :refer [check]]
            [datascript.core :as ds]
            [evacol.core :as d]))

;; Calls per sample for [EvaCol DataScript] at 20,000 people. A sample
;; should last a few milliseconds, well above the browser's 0.1 ms timer
;; step. The 2,000-person database gets eight times as many.
(def ^:private batches
  {:q1 [8 2] :q2 [4 1] :q3 [4 1] :q4 [4 1] :q4-early [4 1]
   :q5-miss [256 4] :q5-hit [8 1] :salary-count [128 1] :salary-ids [2 1]
   :same-surname [8 4]})

(defn- batch-for [n k]
  (let [scale (if (< n 10000) 8 1)]
    (mapv #(* scale %) (batches k [1 1]))))

(defn- pulls [pass db ref label ids]
  (let [pattern [:db/id :name :age :salary]
        left #(d/pull-many db pattern ids)
        right #(ds/pull-many ref pattern ids)]
    (check label (right) (left))
    (assoc (measure pass label (if (= 40 (count ids)) [256 64] [32 2])
                    (fn [_] (count (left))) (fn [_] (count (right))))
           :rows (count ids))))

(defn- maintained [n pass db ref]
  (let [k :q4 q f/q4
        tx [[:db/add 1 :sex :female]]
        view (d/materialise db k q)
        report (d/with view tx)
        ref2 (ds/db-with ref tx)
        expected (ds/q q ref2)
        rows (count expected)]
    (verify/relation :q4-before (ds/q q ref) (d/view view k))
    (verify/relation :q4-after expected (d/q q (d/db-with db tx)))
    (verify/relation :q4-maintained expected (d/view (:db-after report) k))
    (check :q4-one-less (dec (count (d/view view k))) rows)
    [(samples pass "q4-build" 1 (fn [_] (d/materialise db k q)) nil 2 7)
     (measure pass "edit" 512 (fn [_] (d/db-with db tx)) (fn [_] (ds/db-with ref tx)))
     (assoc (measure pass "q4-edit+fresh" (batch-for n :q4)
                     (fn [_] (count (d/q q (d/db-with db tx))))
                     (fn [_] (count (ds/q q (ds/db-with ref tx)))))
            :rows rows)
     (measure pass "q4-edit+maintain" 256 (fn [_] (d/db-with view tx)) nil)
     (assoc (measure pass "q4-read" 32768 (fn [_] (count (d/view view k))) nil)
            :rows (inc rows))
     (assoc (measure pass "q4-edit+view" 256
                     (fn [_] (count (d/view (d/db-with view tx) k))) nil)
            :rows rows :work (get-in report [:work k]))]))

(defn people [n pass]
  (let [rows (mapv f/person (range 1 (inc n)))
        db (d/db-with (d/empty-db f/schema) rows)
        ref (ds/db-with (ds/empty-db f/reference) rows)
        queries (mapv (fn [[k q & args :as spec]]
                        (verify/relation [k :initial] (apply ds/q q ref args)
                                         (d/view (verify/attach db spec) k))
                        (apply query-pair pass (name k) (batch-for n k) q db ref args))
                      (into f/queries f/salary-controls))
        result (into {} (map (juxt :op :rows)) queries)]
    (check :miss 0 (result "q5-miss"))
    (check :positive true (pos? (result "q5-hit")))
    (check :predicate (result "qpred1") (result "qpred2"))
    (check :projection (result "qpred1") (result "salary-ids"))
    (check :count #{[(result "salary-ids")]} (d/q f/salary-count db))
    (check :clause-order (d/q f/q4 db) (d/q f/q4-early db))
    {:n n :pass pass
     :operations (into queries
                       (concat (maintained n pass db ref)
                               (for [size [40 1024] stride [1 521]]
                                 (pulls pass db ref
                                        (str "pull-" size (if (= 1 stride) "-ordered" "-scattered"))
                                        (mapv #(inc (mod (* stride %) n)) (range size))))))}))

(defn joins [n pass]
  (let [rows (mapv #(f/follower n %) (range 1 (inc n)))
        db (d/db-with (d/empty-db f/follow-schema) rows)
        ref (ds/db-with (ds/empty-db f/follow-reference) rows)
        ;; A view may not take an attribute's name, and one case is :follows.
        queries (mapv (fn [[k q]]
                        (let [probe (d/materialise db :probe q)]
                          (verify/relation [k :initial] (ds/q q ref) (d/view probe :probe))
                          (assoc (query-pair pass (name k) (batch-for n k) q db ref)
                                 :access (mapv #(name (:access % (:kind %)))
                                               (:steps (d/explain probe :probe))))))
                      f/joins)
        result (into {} (map (juxt :op :rows)) queries)
        ivans (filter #(= "Ivan" (:name %)) rows)
        pairs #(quot (* % (dec %)) 2)]
    ;; Person 1 is an Ivan and the only person nobody follows.
    (check :edges (dec n) (result "all-follows"))
    (check :followers (dec (count ivans)) (result "followers"))
    (check :ages (result "follows") (result "follows-age"))
    (check :two-steps true (pos? (result "two-steps")))
    (check :same-surname (count (filter #(= (:last-name (first rows)) (:last-name %)) rows))
           (result "same-surname"))
    (check :same-age (reduce + (map pairs (vals (frequencies (map :age ivans)))))
           (result "same-age"))
    (check :clause-order (d/q f/both-ends db) (d/q f/both-ends-reversed db))
    {:n n :pass pass :operations queries}))

(defn- entity-maps [x]
  (cond
    (map? x) (reduce + 1 (map entity-maps (vals x)))
    (coll? x) (reduce + (map entity-maps x))
    :else 0))

(defn- nested-pull [pass db ref label batch pattern ids]
  (let [left #(d/pull-many db pattern ids)
        right #(ds/pull-many ref pattern ids)]
    (check label (mapv verify/as-sets (right)) (left))
    (assoc (measure pass label batch (fn [_] (count (left))) (fn [_] (count (right))))
           :rows (entity-maps (left)))))

(defn- by-hand
  "A nested pull of each person's leader without a nested pattern: one
   flat pull for the people, a second for their leaders, then a merge."
  [db ids]
  (let [people (d/pull-many db [:name :leader] ids)
        leaders (vec (into (sorted-set) (keep :leader) people))
        found (zipmap leaders (d/pull-many db [:name] leaders))]
    (mapv #(if-some [leader (:leader %)] (assoc % :leader (found leader)) %) people)))

(defn nested [n pass]
  (let [rows (mapv #(f/member n %) (range 1 (inc n)))
        db (d/db-with (d/empty-db f/org-schema) rows)
        ref (ds/db-with (ds/empty-db f/org-reference) rows)
        page (vec (range 1 41))
        export (vec (range 1 1025))
        scattered (mapv #(inc (mod (* 521 %) n)) (range 1024))
        run (fn [label batch pattern ids] (nested-pull pass db ref label batch pattern ids))
        stitched #(by-hand db export)]
    (check :by-hand (d/pull-many db f/with-leader export) (stitched))
    ;; Person 14 is three follows below the first, so the tree under
    ;; them holds about one person in 27.
    (check :singly (d/pull-many db f/with-leader page) (mapv #(d/pull db f/with-leader %) page))
    (check :singly-reference (mapv #(verify/as-sets (ds/pull ref f/with-leader %)) page)
           (mapv #(d/pull db f/with-leader %) page))
    {:n n :pass pass
     :operations [(run "leader-40" [512 32] f/with-leader page)
                  (assoc (measure pass "leader-40-singly" [128 32]
                                  (fn [_] (count (mapv #(d/pull db f/with-leader %) page)))
                                  (fn [_] (count (mapv #(ds/pull ref f/with-leader %) page))))
                         :rows (entity-maps (d/pull-many db f/with-leader page)))
                  (run "leader-1024" [32 2] f/with-leader export)
                  (run "leader-1024-scattered" [32 2] f/with-leader scattered)
                  (assoc (measure pass "leader-1024-by-hand" 16 (fn [_] (count (stitched))) nil)
                         :rows (entity-maps (stitched)))
                  (run "follows-1024" [16 1] f/with-follows export)
                  (run "led-1024" [16 1] f/with-led export)
                  (run "chain-1024" [16 1] f/with-leaders export)
                  (run "tree" [16 2] f/with-tree [14])]}))

(defn- fact-check [label expected db ref & [attrs]]
  (let [ours (for [a (or attrs (keys f/schema)) [e v] (d/datoms db a)] [e a v])
        theirs (map (juxt :e :a :v) (ds/datoms ref :eavt))]
    (verify/relation [label :evacol] ours expected)
    (verify/relation [label :datascript] theirs expected)))

(defn writes [n pass]
  ;; Identical datoms in the same order. Vary only the transaction boundaries.
  (let [attrs [:name :last-name :sex :age :salary]
        add (mapv (fn [i]
                    (let [row (f/person i)]
                      (mapv #(vector :db/add i % (row %)) attrs)))
                  (range 1 (inc n)))
        all (into [] cat add)
        facts (into #{} (map #(subvec % 1)) all)
        empty-d (d/empty-db f/schema)
        empty-s (ds/empty-db f/reference)
        compact (d/empty-db (update-vals f/schema #(assoc % :block-size 64)))
        db (d/db-with empty-d all)
        small-db (d/db-with compact all)
        ref (ds/db-with empty-s all)
        ;; The whole workload is one call. The small size needs several.
        calls (if (< n 512) 8 1)
        run (fn [label left right batches expected & [control?]]
              (let [a #(reduce d/db-with left batches)
                    b #(reduce ds/db-with right batches)]
                (fact-check label expected (a) (b))
                ;; The smaller-block controls change EvaCol alone. Verify
                ;; against the same reference but avoid retiming it.
                (assoc (samples pass label calls (fn [_] (a))
                                (when-not control? (fn [_] (b))) 2 7)
                       :transactions (count batches) :facts (reduce + (map count batches)))))
        ;; All write sizes are powers of two. The odd stride visits every
        ;; deletion batch exactly once, in a different order.
        removals (mapv (fn [batch] (mapv #(assoc % 0 :db/retract) batch)) (take-nth 2 add))
        left (into #{} (filter #(even? (first %))) facts)
        scattered (mapv #(removals (mod (* 37 %) (count removals))) (range (count removals)))]
    {:n n :pass pass
     :operations [(run "add-fact" empty-d empty-s (mapv vector all) facts)
                  (run "add-person" empty-d empty-s add facts)
                  (run "add-64-people" empty-d empty-s
                       (mapv #(into [] cat %) (partition-all 64 add)) facts)
                  (run "add-all" empty-d empty-s [all] facts)
                  (run "retract-ordered" db ref removals left)
                  (run "retract-scattered" db ref scattered left)
                  (run "retract-batch" db ref [(into [] cat removals)] left)
                  (run "add-person-block64" compact empty-s add facts :control)
                  (run "retract-scattered-block64" small-db ref scattered left :control)]}))

(defn- newcomer
  "Person i as an entity map with the five facts of the write cases. id
   turns a position into the map's :db/id and, with follows?, into the
   IDs of the three people that person follows."
  [n id follows? i]
  (let [row (f/person i)]
    (cond-> (into {:db/id (id i)} (map (fn [a] [a (row a)])) [:name :last-name :sex :age :salary])
      follows? (assoc :follows (into [] (comp (filter #(<= % n)) (map id))
                                     (range (dec (* 3 i)) (+ 2 (* 3 i))))))))

(defn- entity-facts [rows]
  (into #{} (mapcat (fn [row]
                      (for [[a v] (dissoc row :db/id) x (if (vector? v) v [v])]
                        [(:db/id row) a x])))
        rows))

(defn creates [n pass]
  ;; The people of the write cases as entity maps. A temporary ID -i is
  ;; first mentioned in position i, so both libraries turn it into the same
  ;; ID and each case ends with the facts of its twin with explicit IDs.
  (let [people (range 1 (inc n))
        rows (fn [id follows?] (mapv #(newcomer n id follows? %) people))
        attrs (keys f/follow-schema)
        plain (rows identity false)
        linked (rows identity true)
        later (rows #(+ n %) true)
        fresh [(d/empty-db f/follow-schema) (ds/empty-db f/follow-reference) #{}]
        full [(d/db-with (first fresh) linked) (ds/db-with (second fresh) linked)
              (entity-facts linked)]
        calls (if (< n 512) 8 1)
        run (fn [label [left right held] batches twin & [solo?]]
              (let [a #(reduce d/db-with left batches)
                    b #(reduce ds/db-with right batches)
                    added (entity-facts twin)]
                (fact-check label (into held added) (a) (b) attrs)
                ;; The twins with explicit IDs time EvaCol alone.
                (assoc (samples pass label calls (fn [_] (a)) (when-not solo? (fn [_] (b))) 2 7)
                       :transactions (count batches) :facts (count added))))
        temporary (rows - false)]
    {:n n :pass pass
     :operations [(run "temp-all" fresh [temporary] plain)
                  (run "auto-all" fresh [(mapv #(dissoc % :db/id) plain)] plain)
                  (run "temp-person" fresh (mapv vector temporary) plain)
                  (run "temp-follows" fresh [(rows - true)] linked)
                  (run "temp-existing" full [(rows - true)] later)
                  (run "explicit-all" fresh [plain] plain :solo)
                  (run "explicit-person" fresh (mapv vector plain) plain :solo)
                  (run "explicit-follows" fresh [linked] linked :solo)
                  (run "explicit-existing" full [later] later :solo)]}))

(defn keyed [n pass]
  ;; n people who are each known by an email, a unique attribute that
  ;; upserts. Every write case names each person once and gives them a new
  ;; salary: by the email in a map, by a lookup ref, or by an explicit ID
  ;; in a twin that times EvaCol alone.
  (let [people (range 1 (inc n))
        email #(str "p" % "@example.com")
        attrs (keys f/keyed-schema)
        base (mapv #(assoc (newcomer n identity true %) :email (email %)) people)
        pay #(inc (:salary (f/person %)))
        raise (fn [rows] (mapv #(assoc % :salary (pay (:db/id %))) rows))
        raised (entity-facts (raise base))
        ;; Everyone but the first is followed by exactly one person.
        leader #(quot (inc %) 3)
        led (into raised (map (fn [i] [i :follows (leader i)])) (rest people))
        fresh [(d/empty-db f/keyed-schema) (ds/empty-db f/keyed-reference)]
        full (mapv #(%1 %2 base) [d/db-with ds/db-with] fresh)
        ;; Half of the people are there. The other half arrive with the
        ;; same transaction and nothing but an email and a salary.
        plain (mapv #(dissoc % :follows) base)
        present (subvec plain 0 (quot n 2))
        half (mapv #(%1 %2 present) [d/db-with ds/db-with] fresh)
        slim (fn [id i] (cond-> {:email (email i) :salary (pay i)} id (assoc :db/id (id i))))
        mixed (into (entity-facts (raise present))
                    (mapcat (fn [i] [[i :email (email i)] [i :salary (pay i)]]))
                    (drop (quot n 2) people))
        calls (if (< n 512) 8 1)
        run (fn [label [left right] batches expected & [solo?]]
              (let [a #(reduce d/db-with left batches)
                    b #(reduce ds/db-with right batches)]
                (fact-check label expected (a) (b) attrs)
                (assoc (samples pass label calls (fn [_] (a)) (when-not solo? (fn [_] (b))) 2 7)
                       :transactions (count batches) :facts (count expected))))
        by-email (mapv #(slim nil %) people)
        by-temp (mapv #(slim - %) people)
        by-id (mapv #(slim identity %) people)
        back (mapv #(cond-> (slim - %) (< 1 %) (assoc :follows [(- (leader %))])) people)
        back-id (mapv #(cond-> (slim identity %) (< 1 %) (assoc :follows [(leader %)])) people)
        ;; DataScript reads a transaction again for each temporary ID that
        ;; it gave a new ID before an upsert value showed the entity to
        ;; exist, so its time grows with the square of such a batch. This
        ;; case stays at 128 maps to keep the run short.
        m (min n 128)
        early (take m people)
        within (fn [i] (filterv #(<= % m) (:follows (base (dec i)) [])))
        forward (mapv #(assoc (slim - %) :follows (mapv - (within %))) early)
        forward-id (mapv #(assoc (slim identity %) :follows (within %)) early)
        raised-early (entity-facts (into (raise (subvec base 0 m)) (subvec base m)))
        set-ref (mapv #(vector :db/add [:email (email %)] :salary (pay %)) people)
        set-id (mapv #(vector :db/add % :salary (pay %)) people)
        ;; Fetch up to 1,024 people in a scattered order.
        chosen (mapv #(inc (mod (* 37 %) n)) (range (min n 1024)))
        pattern [:db/id :name :age :salary]
        fetch (fn [label ids solo?]
                (let [[db ref] full
                      a #(d/pull-many db pattern ids)
                      b #(ds/pull-many ref pattern ids)]
                  (check label (b) (a))
                  (assoc (measure pass label (if (< n 512) [256 16] [32 2])
                                  (fn [_] (count (a))) (when-not solo? (fn [_] (count (b)))))
                         :rows (count ids))))]
    {:n n :pass pass
     :operations [(run "upsert-all" full [by-email] raised)
                  (run "upsert-temp" full [by-temp] raised)
                  (run "upsert-person" full (mapv vector by-email) raised)
                  (run "upsert-back" full [back] led)
                  (run "upsert-forward" full [forward] raised-early)
                  (run "upsert-half" half [by-email] mixed)
                  (run "load-keyed" fresh [(mapv #(dissoc % :db/id) plain)] (entity-facts plain))
                  (run "ref-person" full (mapv vector set-ref) raised)
                  (run "ref-all" full [set-ref] raised)
                  (fetch "pull-ref" (mapv #(vector :email (email %)) chosen) false)
                  (run "id-all" full [by-id] raised :solo)
                  (run "id-person" full (mapv vector by-id) raised :solo)
                  (run "id-back" full [back-id] led :solo)
                  (run "id-forward" full [forward-id] raised-early :solo)
                  (run "id-set-person" full (mapv vector set-id) raised :solo)
                  (run "id-set-all" full [set-id] raised :solo)
                  (fetch "pull-id" chosen true)]}))

(defn- shape [pass [kind depth width :as spec]]
  (let [key (str (name kind) "-" depth "x" width)
        tx (f/edges spec)
        [db ref] (f/graph tx)
        cut [(assoc (first tx) 0 :db/retract)]
        fresh #(d/closure % :paths :link)
        live (fresh db)
        report (d/with live cut)
        before (f/reachable ref)
        after (f/reachable (ds/db-with ref cut))]
    (verify/relation [key :initial] before (d/view live :paths))
    (verify/relation [key :cut] after (d/view (:db-after report) :paths))
    (verify/relation [key :rebuild] after (d/view (fresh (d/db-with db cut)) :paths))
    (check [key :disconnected] true (< (count after) (count before)))
    [(assoc (samples pass (str key "-build") (if (< (count tx) 200) 8 1)
                     (fn [_] (count (d/view (fresh db) :paths)))
                     (fn [_] (count (f/reachable ref))) 2 7)
            :rows (count before) :edges (count tx))
     (assoc (samples pass (str key "-cut+view") [32 1]
                     (fn [_] (count (d/view (d/db-with live cut) :paths)))
                     (fn [_] (count (f/reachable (ds/db-with ref cut)))) 2 7)
            :rows (count after) :work (get-in report [:work :paths]))]))

(defn graphs [pass]
  {:pass pass :operations (into [] (mapcat #(shape pass %)) f/graph-shapes)})

(defn- kept
  "A view of the query against a fresh query after the same edit. The
   edit takes one row out of the result."
  [pass db ref label [q & args] tx batch]
  (let [k :kept
        view (apply d/materialise db k q args)
        report (d/with view tx)
        expected (apply ds/q q (ds/db-with ref tx) args)]
    (verify/relation [label :before] (apply ds/q q ref args) (d/view view k))
    (verify/relation [label :after] expected (d/view (:db-after report) k))
    (check [label :one-less] (dec (count (d/view view k))) (count expected))
    [(measure pass (str label "-build") 1 (fn [_] (apply d/materialise db k q args)) nil)
     (assoc (measure pass (str label "-edit+fresh") batch
                     (fn [_] (count (apply d/q q (d/db-with db tx) args)))
                     (fn [_] (count (apply ds/q q (ds/db-with ref tx) args))))
            :rows (count expected))
     (assoc (measure pass (str label "-edit+view") 256
                     (fn [_] (count (d/view (d/db-with view tx) k))) nil)
            :rows (count expected) :work (get-in report [:work k]))]))

(def ^:private choice-batches
  {:in-names-2 [8 1] :in-surnames-16 [4 1] :in-names-q4 [4 1] :in-ids-40 [256 32]
   :in-ids-1024 [8 2] :in-after-lookup [8 1] :in-pairs [8 1] :in-count [8 1]
   :or-two [8 1] :or-count [8 1] :or-then-join [4 1] :or-after-join [4 1] :or-join [4 1]})

(defn choices [n pass]
  (let [rows (mapv f/person (range 1 (inc n)))
        db (d/db-with (d/empty-db f/schema) rows)
        ref (ds/db-with (ds/empty-db f/reference) rows)
        indexed (d/db-with (d/empty-db f/indexed-schema) rows)
        indexed-ref (ds/db-with (ds/empty-db f/indexed-reference) rows)
        scale (if (< n 10000) 8 1)
        batch (fn [k] (mapv #(* scale %) (choice-batches k)))
        resolved (mapv (fn [[k q & args]] (into [k q] (map #(if (fn? %) (% n) %)) args)) f/choices)
        queries (mapv (fn [[k q & args :as spec]]
                        (verify/relation [k :view] (apply ds/q q ref args)
                                         (d/view (verify/attach db spec) k))
                        (apply query-pair pass (name k) (batch k) q db ref args))
                      resolved)
        surnames (nth (first (filter #(= :in-surnames-16 (first %)) resolved)) 2)
        result (into {} (map (juxt :op :rows)) queries)]
    (check :ids-40 40 (result "in-ids-40"))
    (check :ids-1024 (min n 1024) (result "in-ids-1024"))
    (check :count #{[(result "or-two")]} (d/q (second (nth resolved 9)) db))
    (check :indexed (d/q f/by-surnames db surnames) (d/q f/by-surnames indexed surnames))
    {:n n :pass pass
     :operations
     (-> queries
         (conj (query-pair pass "in-surnames-16-indexed" (batch :in-surnames-16)
                           f/by-surnames indexed indexed-ref surnames))
         ;; Person 1 is an Ivan aged 35.
         (into (kept pass db ref "in-names" [f/by-names ["Ivan" "N3"]]
                     [[:db/add 1 :name "N5"]] (batch :in-names-2)))
         (into (kept pass db ref "or" [f/either]
                     [[:db/add 1 :name "N5"] [:db/add 1 :age 36]] (batch :or-two))))}))

(def ^:private rule-batches
  {:rule-one [4 1] :rule-nested [4 1] :rule-two [8 1] :rule-two-after [4 1]})

(defn rules
  "Queries that call rules, each beside the same query written out."
  [n pass]
  (let [rows (mapv f/person (range 1 (inc n)))
        db (d/db-with (d/empty-db f/schema) rows)
        ref (ds/db-with (ds/empty-db f/reference) rows)
        scale (if (< n 10000) 8 1)
        batch (fn [k] (mapv #(* scale %) (rule-batches k)))
        pairs (into []
                    (mapcat
                     (fn [[k ruled written]]
                       (check [k :written] (d/q written db) (d/q ruled db f/rules))
                       (verify/relation [k :view] (ds/q ruled ref f/rules)
                                        (d/view (verify/attach db [k ruled f/rules]) k))
                       [(query-pair pass (name k) (batch k) ruled db ref f/rules)
                        (query-pair pass (str (name k) "-written") (batch k) written db ref)]))
                    f/ruled)]
    {:n n :pass pass
     :operations
     (-> pairs
         ;; Person 1 is a man named Ivan, aged 35.
         (into (kept pass db ref "rule-one" [f/ruled-q4 f/rules]
                     [[:db/add 1 :sex :female]] (batch :rule-one)))
         (into (kept pass db ref "rule-two" [f/ruled-either f/rules]
                     [[:db/add 1 :name "N5"] [:db/add 1 :age 36]] (batch :rule-two))))}))

(def ^:private optional-batches
  {:get-else [4 1] :get-else-count [8 1] :missing [16 1]
   :pull-flat-40 [128 32] :pull-flat-1024 [8 2] :pull-nested-40 [128 16] :pull-nested-1024 [8 1]
   :pull-where [2 1] :pull-where-nested [2 1]})

(defn- pulled-view
  "A view with a pulled column against a fresh query after the same edit."
  [pass db ref k label q tx batch]
  (let [view (d/materialise db k q)
        report (d/with view tx)
        expected (ds/q q (ds/db-with ref tx))]
    (verify/relation [label :before] (ds/q q ref) (d/view view k))
    (verify/relation [label :after] expected (d/view (:db-after report) k))
    (check [label :changed] true (some? (get-in report [:view-changes k])))
    [(assoc (measure pass (str label "-edit+fresh") batch
                     (fn [_] (count (d/q q (d/db-with db tx))))
                     (fn [_] (count (ds/q q (ds/db-with ref tx)))))
            :rows (count expected))
     (assoc (measure pass (str label "-edit+view") 256
                     (fn [_] (count (d/view (d/db-with view tx) k))) nil)
            :rows (count expected))]))

(defn optional [n pass]
  (let [rows (mapv #(f/unsalaried n %) (range 1 (inc n)))
        db (d/db-with (d/empty-db f/org-schema) rows)
        ref (ds/db-with (ds/empty-db f/org-reference) rows)
        scale (if (< n 10000) 8 1)
        batch (fn [k] (mapv #(* scale %) (optional-batches k)))
        page (vec (range 1 41))
        scattered (mapv #(inc (mod (* 521 %) n)) (range 1024))
        run (fn [k q & args] (apply query-pair pass (name k) (batch k) q db ref args))
        by-hand #(d/pull-many db f/card (sort (map first (d/q f/ivan-ids db))))
        ivans (into (sorted-set) (map first) (d/q f/ivan-ids db))
        ;; An Ivan above the first, whose leader is not an Ivan, and someone
        ;; who is neither.
        led (first (filter #(and (< 4 %) (not (ivans (quot (inc %) 3)))) ivans))
        other (first (remove ivans (range 2 n)))
        queries [(run :get-else f/salary-or-zero)
                 (run :get-else-count f/low-paid)
                 (run :missing f/unpaid)
                 (run :pull-flat-40 f/cards page)
                 (run :pull-flat-1024 f/cards scattered)
                 (run :pull-nested-40 f/nested-cards page)
                 (run :pull-nested-1024 f/nested-cards scattered)
                 (run :pull-where f/ivan-cards)
                 (run :pull-where-nested f/ivan-nested-cards)]
        result (into {} (map (juxt :op :rows)) queries)]
    (check :everyone n (result "get-else"))
    (check :unpaid (quot n 4) (result "missing"))
    (check :page 40 (result "pull-flat-40"))
    (check :export 1024 (result "pull-nested-1024"))
    (check :ivans (count ivans) (result "pull-where"))
    (check :by-hand (into #{} (map vector) (by-hand)) (d/q f/ivan-cards db))
    (check :page-maps (into #{} (map vector) (d/pull-many db f/card-with-leader page))
           (d/q f/nested-cards db page))
    {:n n :pass pass
     :operations
     (-> queries
         (conj (assoc (measure pass "pull-where-by-hand" (batch :pull-where)
                               (fn [_] (count (by-hand))) nil)
                      :rows (count ivans))
               (assoc (measure pass "pull-view-build" 1
                               (fn [_] (d/materialise db :cards f/ivan-nested-cards)) nil)
                      :rows (count ivans)))
         ;; Person 1 is an Ivan aged 35.
         (into (pulled-view pass db ref :cards "pull-view-own" f/ivan-nested-cards
                            [[:db/add 1 :age 36]] (batch :pull-where-nested)))
         (into (pulled-view pass db ref :cards "pull-view-leader" f/ivan-nested-cards
                            [[:db/add (quot (inc led) 3) :age 101]] (batch :pull-where-nested)))
         (into (pulled-view pass db ref :cards "pull-view-enter" f/ivan-nested-cards
                            [[:db/add other :name "Ivan"]] (batch :pull-where-nested)))
         (into (pulled-view pass db ref :cards "pull-view-leave" f/ivan-nested-cards
                            [[:db/add 1 :name "N5"]] (batch :pull-where-nested)))
         (into (pulled-view pass db ref :flat "pull-view-flat" f/ivan-cards
                            [[:db/add 1 :age 36]] (batch :pull-where)))
         ;; Person 2 is led by person 1, an Ivan. The pattern of the teams
         ;; does not name an age, so the view wakes and pulls nothing.
         (conj (let [view (d/materialise db :teams f/ivan-teams)
                     tx [[:db/add 2 :age 99]]
                     report (d/with view tx)]
                 (check :teams (d/q f/ivan-teams (:db-after report)) (d/view (:db-after report) :teams))
                 (check :team-of-one true
                        (contains? (d/view view :teams)
                                   [(d/pull db [:db/id :name {:_leader [:db/id :name]}] 1)]))
                 (check :teams-pulled 0 (get-in report [:work :teams :entities-pulled]))
                 (assoc (measure pass "pull-view-team-edit+view" 256
                                 (fn [_] (count (d/view (d/db-with view tx) :teams))) nil)
                        :rows (count ivans)))))}))

(def ^:private form-batches
  {:scalar-count [64 8] :tuple-range [8 2] :collection-ids [16 4] :keyed-rows [4 1]
   :collection-maps [2 1] :rows-of-maps [2 1] :order [1 1]})

(defn- by-age-then-id [a b]
  (let [d (- (nth a 0) (nth b 0))]
    (if (zero? d) (- (nth a 1) (nth b 1)) d)))

(defn- by-age-then-map [a b]
  (let [d (- (nth a 0) (nth b 0))]
    (if (zero? d) (- (:db/id (nth a 1)) (:db/id (nth b 1))) d)))

(defn- first-page
  "The first 20 rows in an order: what a caller does with a result."
  [order rows]
  (into [] (take 20) (sort order rows)))

(defn- shown
  "A view in a form other than rows against a fresh query in both
   libraries after the same edit. same? compares what the two give."
  [pass db ref k label q tx batch same? size]
  (let [view (d/materialise db k q)
        report (d/with view tx)
        expected (ds/q q (ds/db-with ref tx))]
    (check [label :before] true (same? (ds/q q ref) (d/view view k)))
    (check [label :after] true (same? expected (d/view (:db-after report) k)))
    (check [label :fresh] true (same? expected (d/q q (d/db-with db tx))))
    (check [label :changed] true (some? (get-in report [:view-changes k])))
    [(assoc (measure pass (str label "-edit+fresh") batch
                     (fn [_] (size (d/q q (d/db-with db tx))))
                     (fn [_] (size (ds/q q (ds/db-with ref tx)))))
            :rows (size expected))
     (assoc (measure pass (str label "-edit+view") 256
                     (fn [_] (size (d/view (d/db-with view tx) k))) nil)
            :rows (size expected))]))

(defn forms [n pass]
  (let [rows (mapv #(f/unsalaried n %) (range 1 (inc n)))
        db (d/db-with (d/empty-db f/org-schema) rows)
        ref (ds/db-with (ds/empty-db f/org-reference) rows)
        scale (if (< n 10000) 8 1)
        batch (fn [k] (mapv #(* scale %) (form-batches k)))
        ivans (into (sorted-set) (map first) (d/q f/ivan-ids db))
        other (first (remove ivans (range 2 n)))
        same-bag? (fn [a b] (and (= (count a) (count b)) (= (set a) (set b))))
        pair (fn [k q same? size]
               (let [theirs (ds/q q ref)
                     ours (d/q q db)]
                 (check k true (same? theirs ours))
                 (assoc (measure pass (name k) (batch k)
                                 (fn [_] (size (d/q q db))) (fn [_] (size (ds/q q ref))))
                        :rows (size ours))))
        by-hand #(d/pull-many db f/card (sort (map first (d/q f/ivan-ids db))))
        their-hand #(ds/pull-many ref f/card (sort (map first (ds/q f/ivan-ids ref))))
        ;; Person 2 is not an Ivan, and has an age that the edit changes.
        aged [[:db/add 2 :age 0]]
        ordered (d/materialise db :ages f/by-age)
        mapped (d/materialise db :cards-by-age f/cards-by-age)
        page (first-page by-age-then-id (d/view (d/db-with ordered aged) :ages))
        page-ids (mapv second page)
        their-page (first-page by-age-then-id (ds/q f/by-age (ds/db-with ref aged)))]
    (check :count (count ivans) (d/q f/ivan-count db))
    (check :maps-in-order (by-hand) (d/q f/ivan-card-collection db))
    (check :rows-are-the-collection (into #{} (map vector) (d/q f/ivan-card-collection db))
           (d/q f/ivan-cards db))
    (check :page their-page page)
    (check :page-first [0 2] (first page))
    (check :page-of-maps
           (mapv second (first-page by-age-then-map (d/view (d/db-with mapped aged) :cards-by-age)))
           (d/pull-many (d/db-with db aged) f/card page-ids))
    (check :page-pulled (d/pull-many (d/db-with db aged) f/card (sort page-ids))
           (d/q f/page-cards (d/db-with db aged) page-ids))
    {:n n :pass pass
     :operations
     (-> [(pair :scalar-count f/ivan-count = (constantly 1))
          (pair :tuple-range f/ivan-range = (constantly 1))
          (pair :collection-ids f/ivan-collection same-bag? count)
          (pair :keyed-rows f/ivan-keyed (fn [a b] (= (set a) b)) count)
          (pair :collection-maps f/ivan-card-collection same-bag? count)
          (pair :rows-of-maps f/ivan-cards (fn [a b] (= (set a) b)) count)
          (do (check :by-hand (their-hand) (by-hand))
              (assoc (measure pass "maps-by-hand" (batch :collection-maps)
                              (fn [_] (count (by-hand))) (fn [_] (count (their-hand))))
                     :rows (count ivans)))]
         (into (shown pass db ref :n "count" f/ivan-count [[:db/add other :name "Ivan"]]
                      (batch :scalar-count) = (constantly 1)))
         (into (shown pass db ref :ids "ids" f/ivan-collection [[:db/add other :name "Ivan"]]
                      (batch :collection-ids) same-bag? count))
         ;; Person 1 is an Ivan aged 35.
         (into (shown pass db ref :maps "maps" f/ivan-card-collection [[:db/add 1 :age 36]]
                      (batch :collection-maps) same-bag? count))
         (conj (assoc (measure pass "order-edit+fresh" (batch :order)
                               (fn [_] (count (first-page by-age-then-id (d/q f/by-age (d/db-with db aged)))))
                               (fn [_] (count (first-page by-age-then-id (ds/q f/by-age (ds/db-with ref aged))))))
                      :rows n)
               (assoc (measure pass "order-build" 1 (fn [_] (d/materialise db :ages f/by-age)) nil)
                      :rows n)
               (assoc (measure pass "order-edit+view" (first (batch :order))
                               (fn [_] (count (first-page by-age-then-id
                                                          (d/view (d/db-with ordered aged) :ages))))
                               nil)
                      :rows n)
               (assoc (measure pass "order-edit+view+maps" (first (batch :order))
                               (fn [_]
                                 (let [next-db (d/db-with ordered aged)
                                       ids (mapv second (first-page by-age-then-id (d/view next-db :ages)))]
                                   (count (d/q f/page-cards next-db ids))))
                               nil)
                      :rows n)
               (assoc (measure pass "order-maps-build" 1
                               (fn [_] (d/materialise db :cards-by-age f/cards-by-age)) nil)
                      :rows n)
               (assoc (measure pass "order-maps-edit+view" (first (batch :order))
                               (fn [_] (count (first-page by-age-then-map
                                                          (d/view (d/db-with mapped aged) :cards-by-age))))
                               nil)
                      :rows n)))}))

(def ^:private ordered-batches
  {:order-top-20 [4 1] :order-all [1 1] :order-names-20 [4 1] :order-names-all [1 1]
   :order-cards-20 [4 1] :order-keys-20 [4 1] :order-first [4 1]})

(defn- cut
  "What a caller of DataScript does for a window: sort the rows, then take
   the first of them."
  [rows order limit]
  (let [sorted (sort order rows)]
    (vec (if limit (take limit sorted) sorted))))

(defn- cards
  "The 20 best paid as rows of maps, from DataScript: the query, the sort
   and the take, then one pull-many for the people of the window."
  [ref]
  (let [top (cut (ds/q f/paid ref) f/highest-first 20)]
    (mapv (fn [row m] [(nth row 0) m]) top (ds/pull-many ref f/best-paid-card (mapv #(nth % 1) top)))))

(defn- window-view
  "A view that keeps a window, read after one edit. The edit is checked
   against the same query run fresh."
  [pass view k label q tx batch]
  (let [after (d/db-with view tx)]
    (check [label :after] (d/q q after) (d/view after k))
    (assoc (measure pass (str label "-edit+view") batch
                    (fn [_] (count (d/view (d/db-with view tx) k))) nil)
           :rows (count (d/view after k)))))

(defn ordered [n pass]
  (let [rows (mapv f/person (range 1 (inc n)))
        db (d/db-with (d/empty-db f/schema) rows)
        ref (ds/db-with (ds/empty-db f/reference) rows)
        scale (if (< n 10000) 8 1)
        batch (fn [k] (mapv #(* scale %) (ordered-batches k)))
        pair (fn [k q plain order limit]
               (let [expected (cut (ds/q plain ref) order limit)
                     actual (d/q q db)]
                 (check [k :rows] expected actual)
                 (assoc (measure pass (name k) (batch k)
                                 (fn [_] (count (d/q q db)))
                                 (fn [_] (count (cut (ds/q plain ref) order limit))))
                        :rows (count actual))))
        ranked (d/q f/paid-in-order db)
        best (nth (nth ranked 0) 1)
        inside (nth (nth ranked 5) 1)
        [low below] (nth ranked (quot n 2))
        ;; Three edits of a salary: one that stays below the window, one
        ;; that enters it at the top, and one that takes the best paid out.
        stay [[:db/add below :salary (dec low)]]
        enter [[:db/add below :salary 100001]]
        leave [[:db/add best :salary 0]]
        top (d/materialise db :top f/best-paid)
        ;; The window in two other forms. A caller of DataScript makes maps
        ;; of the 20 rows it kept, and finds one row with a pass over the rows.
        keyed (fn [rows] (mapv (fn [row] {:pay (nth row 0) :id (nth row 1)}) rows))
        maps-by-hand (fn [source] (keyed (cut (ds/q f/paid source) f/highest-first 20)))
        first-by-hand (fn [source]
                        (reduce (fn [a b] (if (neg? (f/highest-first b a)) b a)) (ds/q f/paid source)))
        maps-view (d/materialise db :maps f/best-paid-maps)
        first-view (d/materialise db :first f/best-paid-one)
        cards-view (d/materialise db :cards f/best-paid-cards)
        all (d/materialise db :all f/paid-in-order)
        ;; A view with no order. Its caller sorts the set and takes the window.
        plain (d/materialise db :paid f/paid)
        by-hand (fn [tx] (cut (d/view (d/db-with plain tx) :paid) f/highest-first 20))
        aged (fn [e] [[:db/add e :age 101]])
        pulled (fn [tx] (get-in (d/with cards-view tx) [:work :cards :entities-pulled]))]
    (check :cards (cards ref) (d/q f/best-paid-cards db))
    (check :maps (maps-by-hand ref) (d/q f/best-paid-maps db))
    (check :first (first-by-hand ref) (d/q f/best-paid-one db))
    (check :maps-view (d/q f/best-paid-maps db) (d/view maps-view :maps))
    (check :first-view (d/q f/best-paid-one db) (d/view first-view :first))
    (check :first-entered [100001 below] (d/view (d/db-with first-view enter) :first))
    (check :kept-map true (identical? (first (d/view maps-view :maps))
                                      (second (d/view (d/db-with maps-view enter) :maps))))
    (check :window (d/q f/best-paid db) (d/view top :top))
    (check :by-hand (d/view (d/db-with top enter) :top) (by-hand enter))
    (check :unmoved true (identical? (d/view top :top) (d/view (d/db-with top stay) :top)))
    (check :entered [100001 below] (first (d/view (d/db-with top enter) :top)))
    (check :left false (contains? (set (map second (d/view (d/db-with top leave) :top))) best))
    (check :kept-maps 20 (get-in (d/explain cards-view :cards) [:pulls 0 :entities]))
    (check :kept-rows n (get-in (d/explain cards-view :cards) [:order :rows-in-order]))
    (check :pulled-below 0 (pulled (aged below)))
    (check :pulled-inside 1 (pulled (aged inside)))
    (check :pulled-entering 1 (pulled enter))
    (check :cards-unmoved true
           (identical? (d/view cards-view :cards) (d/view (d/db-with cards-view (aged below)) :cards)))
    {:n n :pass pass
     :operations
     [(pair :order-top-20 f/best-paid f/paid f/highest-first 20)
      (pair :order-all f/paid-in-order f/paid f/highest-first nil)
      (pair :order-names-20 f/first-surnames f/surnamed f/by-text 20)
      (pair :order-names-all f/surnames-in-order f/surnamed f/by-text nil)
      (assoc (measure pass "order-cards-20" (batch :order-cards-20)
                      (fn [_] (count (d/q f/best-paid-cards db)))
                      (fn [_] (count (cards ref))))
             :rows 20)
      (assoc (measure pass "order-keys-20" (batch :order-keys-20)
                      (fn [_] (count (d/q f/best-paid-maps db)))
                      (fn [_] (count (maps-by-hand ref))))
             :rows 20)
      (assoc (measure pass "order-first" (batch :order-first)
                      (fn [_] (count (d/q f/best-paid-one db)))
                      (fn [_] (count (first-by-hand ref))))
             :rows 1)
      (assoc (measure pass "order-enter-edit+fresh" (batch :order-top-20)
                      (fn [_] (count (d/q f/best-paid (d/db-with db enter))))
                      (fn [_] (count (cut (ds/q f/paid (ds/db-with ref enter)) f/highest-first 20))))
             :rows 20)
      (assoc (measure pass "order-view-build" 1 (fn [_] (d/materialise db :top f/best-paid)) nil)
             :rows 20)
      (assoc (measure pass "order-by-hand-edit+view" (batch :order-all)
                      (fn [_] (count (by-hand enter))) nil)
             :rows 20)
      (window-view pass top :top "order-view-outside" f/best-paid stay 256)
      (window-view pass top :top "order-view-enter" f/best-paid enter 256)
      (window-view pass top :top "order-view-leave" f/best-paid leave 256)
      (window-view pass maps-view :maps "order-keys-enter" f/best-paid-maps enter 256)
      (assoc (window-view pass first-view :first "order-first-enter" f/best-paid-one enter 256)
             :rows 1)
      (assoc (measure pass "order-cards-build" 1
                      (fn [_] (d/materialise db :cards f/best-paid-cards)) nil)
             :rows 20)
      (window-view pass cards-view :cards "order-cards-outside" f/best-paid-cards (aged below) 256)
      (window-view pass cards-view :cards "order-cards-inside" f/best-paid-cards (aged inside) 256)
      (window-view pass cards-view :cards "order-cards-enter" f/best-paid-cards enter 256)
      (assoc (measure pass "order-all-build" 1 (fn [_] (d/materialise db :all f/paid-in-order)) nil)
             :rows n)
      ;; With no limit the window is every row, and a change builds it again.
      (window-view pass all :all "order-all" f/paid-in-order enter 16)]}))
