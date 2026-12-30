(ns evacol.differential-test
  "A generated differential test of views. A seeded stream of transactions
   runs over a database that carries a view of every kind. After every
   transaction each view must equal its query run fresh, the reported
   change must equal the difference of the two results, and a result that
   did not change must be the object it was. Some transactions are applied
   twice to one value, some steps go back to an older value, and each view
   has a live query that reads at its own pace, closes and reopens. At the
   end every database value kept along the way must still show what it
   showed, and a snapshot must restore to the same facts."
  (:require [cljs.test :refer-macros [deftest is]]
            [clojure.set :as set]
            [evacol.core :as d]
            [evacol.live :as live]))

(defn- rng [seed]
  (let [s (volatile! (inc (mod seed 2147483646)))]
    (fn [n]
      (vswap! s #(mod (* 48271 %) 2147483647))
      (mod (quot @s 7) n))))

(defn- schema [block-size]
  (let [o (if block-size {:block-size block-size} {})]
    {:name (merge {:type :string} o)
     :email (merge {:type :string :unique? true} o)
     :dept (merge {:type :keyword :index? true} o)
     :age (merge {:type :int} o)
     :salary (merge {:type :int} o)
     :score (merge {:type :double} o)
     :tags (merge {:type :keyword :many? true :index? true} o)
     :alias (merge {:type :string :many? true} o)
     :boss (merge {:type :ref} o)
     :friend (merge {:type :ref :many? true} o)
     :active {:type :boolean}
     :note {:type :any}}))

(def ^:private attrs [:name :email :dept :age :salary :score :tags :alias :boss :friend :active :note])
(def ^:private depts [:eng :ops :sales :red])
(def ^:private tags [:red :green :blue :eng :ops])
(def ^:private notes [[1 2] :k "text" 7])
;; Twice the largest of these does not fit the derived attribute, so a
;; transaction that writes it is refused.
(def ^:private salaries [0 10000 20000 30000 40000 50000 60000 70000 80000 90000 100000
                         -20000 2000000000 -2000000000 25 41])

(def ^:private rules
  '[[(senior ?e) [?e :age ?a] [(>= ?a 50)]]
    [(senior ?e) [?e :salary ?s] [(>= ?s 80000)]]
    [(linked ?a ?b) [?a :friend ?b]]
    [(linked ?a ?b) [?b :friend ?a]]
    [(linked ?a ?b) [?a :boss ?b]]
    [(tagged ?e ?t) [?e :tags ?t]]
    [(tagged ?e ?t) [?e :boss ?b] (tagged-direct ?b ?t)]
    [(tagged-direct ?e ?t) [?e :tags ?t]]])

(def ^:private specs
  [;; joins, and projections that drop a variable
   {:k :literal :q '[:find ?e ?a :where [?e :name "N1"] [?e :age ?a]]}
   {:k :wide :q '[:find ?e ?n ?a :where [?e :name ?n] [?e :age ?a]]}
   {:k :names :q '[:find ?n :where [?e :name ?n]]}
   {:k :dept-names :q '[:find ?d ?n :where [?e :dept ?d] [?e :name ?n]]}
   {:k :boss-name :q '[:find ?e ?bn :where [?e :boss ?b] [?b :name ?bn]]}
   {:k :reports-of :q '[:find ?b ?e :where [?b :name "N1"] [?e :boss ?b]]}
   {:k :colleagues :q '[:find ?a ?b :where [?a :dept ?d] [?b :dept ?d]]}
   {:k :same-age :q '[:find ?a ?b :where [?a :age ?x] [?b :age ?x]]}
   {:k :emails :q '[:find ?e ?m :where [?e :email ?m]]}
   {:k :actives :q '[:find ?e :where [?e :active true]]}
   {:k :notes :q '[:find ?e ?x :where [?e :note ?x]]}
   {:k :const-entity :q '[:find ?n :where [3 :name ?n]]}
   {:k :exact :q '[:find ?e :where [?e :age ?a] [?e :salary ?a]]}
   ;; many-valued attributes and wildcards
   {:k :tag-rows :q '[:find ?e ?t :where [?e :tags ?t]]}
   {:k :tagged-any :q '[:find ?e :where [?e :tags _]]}
   {:k :named-tagged :q '[:find ?e ?n :where [?e :name ?n] [?e :tags _]]}
   {:k :tag-pairs :q '[:find ?x ?y :where [?e :tags ?x] [?e :tags ?y]]}
   {:k :mutual :q '[:find ?a ?b :where [?a :friend ?b] [?b :friend ?a]]}
   {:k :two-hop :q '[:find ?a ?c :where [?a :friend ?b] [?b :friend ?c]]}
   ;; not, missing? and get-else
   {:k :not-eng :q '[:find ?e :where [?e :name ?n] (not [?e :dept :eng])]}
   {:k :not-many :q '[:find ?e :where [?e :name _] (not [?e :tags :red])]}
   {:k :no-salary :q '[:find ?e :where [?e :name _] [(missing? $ ?e :salary)]]}
   {:k :salary-or-zero :q '[:find ?e ?s :where [?e :name _] [(get-else $ ?e :salary 0) ?s]]}
   {:k :age-default :q '[:find ?e :where [?e :name _] [(get-else $ ?e :age 0) ?a] [(< ?a 30)]]}
   ;; or and or-join
   {:k :either :q '[:find ?e :where (or [?e :name "N1"] [?e :age 30])]}
   {:k :dept-or-tag :q '[:find ?e ?x :where [?e :name ?n] (or [?e :dept ?x] [?e :tags ?x])]}
   {:k :or-join-local :q '[:find ?e :where [?e :name ?n]
                           (or-join [?e] [?e :tags ?t] (and [?e :friend ?f] [?f :tags ?t]))]}
   {:k :or-join-none :q '[:find ?e :where [?e :name "N2"] (or-join [] [?x :dept :ops] [?x :tags :red])]}
   {:k :or-last :q '[:find ?e :where (or [?e :dept :eng] [?e :tags :red] [?e :active true])]}
   {:k :or-first :q '[:find ?e ?n :where (or [?e :dept :eng] [?e :tags :red]) [?e :name ?n]]}
   ;; rules
   {:k :rule-senior :q '[:find ?e ?n :in $ % :where (senior ?e) [?e :name ?n]] :in [rules]}
   {:k :rule-linked :q '[:find ?a ?b :in $ % :where (linked ?a ?b)] :in [rules]}
   {:k :rule-tagged :q '[:find ?t :in $ % :where [?e :dept :eng] (tagged ?e ?t)] :in [rules]}
   {:k :rule-not :q '[:find ?a :in $ % :where [?a :name "N2"] (not (tagged-direct ?a :red))] :in [rules]}
   ;; predicates, and arithmetic that maps many rows to one
   {:k :age-gt :q '[:find ?e ?a :where [?e :age ?a] [(> ?a 40)]]}
   {:k :age-band :q '[:find ?e :in $ ?lo ?hi :where [?e :age ?a] [(>= ?a ?lo)] [(< ?a ?hi)]] :in [30 45]}
   {:k :doubled :q '[:find ?e ?v :where [?e :salary ?s] [(* ?s 2) ?v]]}
   {:k :zeroed :q '[:find ?v :where [?e :age ?a] [(* ?a 0) ?v]]}
   {:k :decade :q '[:find ?v ?n :where [?e :age ?a] [?e :name ?n] [(- ?a ?a) ?v]]}
   ;; inputs with repeated elements
   {:k :coll-in :q '[:find ?e ?n :in $ [?n ...] :where [?e :name ?n]] :in [["N1" "N2" "N1"]]}
   {:k :rel-in :q '[:find ?e :in $ [[?n ?d]] :where [?e :name ?n] [?e :dept ?d]]
    :in [[["N1" :eng] ["N2" :ops] ["N1" :eng]]]}
   ;; aggregates
   {:k :reports-count :q '[:find ?b (count ?e) :where [?e :boss ?b]]}
   {:k :dept-stats :q '[:find ?d (sum ?s) (avg ?s) (min ?s) (max ?s) (count-distinct ?n)
                        :where [?e :dept ?d] [?e :salary ?s] [?e :name ?n]]}
   {:k :score-sum :q '[:find (sum ?sc) (avg ?sc) :where [?e :score ?sc]]}
   {:k :score-with :q '[:find ?d (sum ?sc) :with ?e :where [?e :dept ?d] [?e :score ?sc]]}
   {:k :friend-age-sum :q '[:find ?a (sum ?x) (count ?b) :where [?a :friend ?b] [?b :age ?x]]}
   {:k :max-age-by-tag :q '[:find ?t (max ?a) (min ?a) :where [?e :tags ?t] [?e :age ?a]]}
   ;; views that read views
   {:k :name-counts :q '[:find ?n (count ?e) :where [?e :name ?n]]}
   {:k :shared-names :q '[:find ?n ?k :where [(:view :name-counts) ?n ?k] [(> ?k 3)]]}
   {:k :literal-tags :q '[:find ?e ?t :where [(:view :literal) ?e _] [?e :tags ?t]]}
   {:k :wide-names :q '[:find ?n :where [(:view :wide) _ ?n _]]}
   {:k :not-view :q '[:find ?e :where [?e :dept ?d] (not [(:view :literal) ?e _])]}
   {:k :view-count :q '[:find (count ?e) :where [(:view :age-gt) ?e _]]}
   ;; a derived attribute, a closure, and views that read them
   {:k :double-pay :reg :derive :spec {:type :int} :q '[:find ?e ?v :where [?e :salary ?s] [(* ?s 2) ?v]]}
   {:k :rich :q '[:find ?e ?n :where [?e :double-pay ?v] [(> ?v 100000)] [?e :name ?n]]}
   {:k :reports :reg :closure :attr :boss}
   {:k :all-reports :q '[:find ?b (count ?a) :where [?a :reports ?b]]}
   {:k :reports-names :q '[:find ?a ?n :where [?a :reports ?b] [?b :name ?n]]}
   ;; the collection, :keys and scalar forms
   {:k :name-coll :shaped? true :q '[:find [?n ...] :where [?e :name ?n]]}
   {:k :keyed :shaped? true :q '[:find ?e ?a :keys id age :where [?e :name "N1"] [?e :age ?a]]}
   {:k :eng-count :shaped? true :q '[:find (count ?e) . :where [?e :dept :eng]]}
   ;; pulled columns
   {:k :cards :q '[:find (pull ?e [:db/id :name :age {:boss [:name]} :tags]) :where [?e :dept :eng]]}
   {:k :cards2 :q '[:find ?e (pull ?e [:name :salary :alias]) :where [?e :age ?a] [(> ?a 50)]]}
   ;; ordered views, with and without a limit
   {:k :by-age :ordered? true :q '[:find ?n ?a :where [?e :name ?n] [?e :age ?a] :order-by ?a [?n :desc]]}
   {:k :top-paid :ordered? true :q '[:find ?e ?s :where [?e :salary ?s] :order-by [?s :desc] ?e :limit 5]}
   {:k :age-page :ordered? true :q '[:find ?e ?a :where [?e :age ?a] :order-by ?a ?e :limit 4 :offset 3]}
   {:k :dept-size :ordered? true :q '[:find ?d (count ?e) :where [?e :dept ?d]
                                      :order-by [(count ?e) :desc] ?d :limit 2]}
   {:k :first-seven :ordered? true :q '[:find ?e ?a :where [?e :age ?a] :limit 7]}
   {:k :tagged-young :ordered? true :q '[:find ?e ?a :where (or [?e :age 30] [?e :tags :red]) [?e :age ?a]
                                         :order-by ?a ?e :limit 6]}
   {:k :top-cards :ordered? true :q '[:find ?e ?s (pull ?e [:name :tags {:boss [:name]}])
                                      :where [?e :salary ?s] :order-by [?s :desc] ?e :limit 3]}
   {:k :all-cards :ordered? true :q '[:find ?e (pull ?e [:name :age]) :where [?e :dept :ops]
                                      :order-by [?e :desc]]}])

(defn- person [r i n]
  (let [nm (str "N" (r 6))
        dept (nth depts (r 4))
        age (+ 20 (r 41))
        score (* 0.1 (r 100))
        active (zero? (r 2))
        ts (vec (distinct (mapv (fn [_] (nth tags (r 5))) (range (r 4)))))
        al (vec (distinct (mapv (fn [_] (str "A" (r 9))) (range (r 3)))))
        fr (vec (distinct (mapv (fn [_] (inc (r n))) (range (r 4)))))
        sal? (pos? (r 4))
        sal (* 10000 (r 11))
        boss? (and (> i 1) (pos? (r 5)))
        boss (inc (r (max 1 (dec i))))
        note? (zero? (r 3))
        note (nth notes (r 4))]
    (cond-> {:db/id i :name nm :email (str "u" i "-0") :dept dept :age age :score score
             :active active :tags ts :alias al :friend fr}
      sal? (assoc :salary sal)
      boss? (assoc :boss boss)
      note? (assoc :note note))))

(defn- op [r max-id]
  (let [e (inc (r max-id))
        e2 (inc (r max-id))
        kind (r 20)
        a (r 41) b (r 6) c (r 4) s (r (count salaries)) t (r 5) x (r 100) y (r 9) z (r 8)]
    (case kind
      0 [:db/add e :age (+ 20 a)]
      1 [:db/add e :name (str "N" b)]
      2 [:db/add e :dept (nth depts c)]
      3 [:db/add e :salary (nth salaries s)]
      (4 5) [:db/add e :tags (nth tags t)]
      6 [:db/retract e :tags (nth tags t)]
      7 [:db/add e :friend e2]
      8 [:db/retract e :friend e2]
      9 (if (> e 1) [:db/add e :boss (inc (mod x (dec e)))] [:db/add e :age 33])
      10 [:db/retract e (nth [:salary :boss :tags :age :dept :friend :alias :score] z)]
      11 [:db/retractEntity e]
      12 [:db/add e :score (* 0.1 (- x 30))]
      13 [:db/add e :active (zero? (mod x 2))]
      14 [:db/add e :alias (str "A" y)]
      15 [:db/retract e :alias (str "A" y)]
      16 [:db/add e :note (nth notes c)]
      17 [:db/add e :email (str "u" e "-" (mod x 3))]
      18 [:db/add e :age (+ 20 a)]
      19 [:db/add e :name (str "N" b)])))

(defn- gen-tx
  "A transaction and the highest ID after it: one fact, several, a new
   entity, an edit of every entity, or a change undone in the same
   transaction."
  [r max-id step]
  (let [kind (r 20)]
    (cond
      (< kind 10) [[(op r max-id)] max-id]
      (< kind 15) (let [n (+ 2 (r 3))] [(mapv (fn [_] (op r max-id)) (range n)) max-id])
      (< kind 17) (let [n (+ 5 (r 11))] [(mapv (fn [_] (op r max-id)) (range n)) max-id])
      (= kind 17) (let [id (inc max-id)
                        p (person r id max-id)
                        extra (op r id)]
                    [[p extra] id])
      (= kind 18) [(mapv (fn [e] [:db/add e :age (+ 20 (mod (+ e step) 41))]) (range 1 (inc max-id))) max-id]
      :else (let [e (inc (r max-id)) t (nth tags (r 5)) a (+ 20 (r 41)) b (+ 20 (r 41))]
              [[[:db/add e :age a] [:db/add e :tags t] [:db/add e :age b] [:db/retract e :tags t]
                [:db/add e :name "N1"] [:db/add e :name (str "N" (r 6))]]
               max-id]))))

(defn- register [db]
  (reduce (fn [db {:keys [k q in reg spec attr]}]
            (case reg
              :derive (apply d/derive db k spec q in)
              :closure (d/closure db k attr)
              (apply d/materialise db k q in)))
          db specs))

(defn- difference [was now]
  (merge (zipmap (set/difference now was) (repeat 1))
         (zipmap (set/difference was now) (repeat -1))))

(defn- same?
  "An ordered result is compared as it stands, and the collection form
   without its order."
  [{:keys [ordered?]} a b]
  (if (or ordered? (not (vector? a)) (not (vector? b)))
    (= a b)
    (= (frequencies a) (frequencies b))))

(defn- fresh-results
  "A function from a view to its query run fresh on db, each run once."
  [db]
  (let [seen (volatile! {})]
    (fn [{:keys [k q in]}]
      (if (contains? @seen k)
        (get @seen k)
        (let [rows (apply d/q q db in)]
          (vswap! seen assoc k rows)
          rows)))))

(defn- check!
  "Compare every view of the database after with a fresh run, the reported
   change with the difference, and the identity of what did not change."
  [note! before report fresh]
  (let [after (:db-after report)]
    (doseq [{:keys [k q shaped?] :as view} specs]
      (let [was (d/view before k)
            now (d/view after k)]
        (when (and q (not (same? view (fresh view) now)))
          (note! [k :differs-from-fresh]))
        (when (and (= was now) (not (identical? was now)))
          (note! [k :equal-not-identical]))
        (when (and (not shaped?)
                   (not= (difference (set was) (set now)) (get-in report [:view-changes k] {})))
          (note! [k :view-changes-wrong]))))))

(defn- reaction [compute]
  (let [close (volatile! nil)
        adapter (live/adapter {:make-derived-value (fn [_ f] (fn [x] (f x)))
                               :add-on-dispose! (fn [_ f] (vreset! close f))
                               :dispose! (fn [_] (@close))})]
    [((:make-derived-value adapter) [:state] compute) #(@close)]))

(defn- open [{:keys [q in]}]
  (let [handler (live/query [] q)]
    (conj (reaction (fn [db] (handler db (into [:sub] in)))) (volatile! nil))))

(defn- copy
  "A result in a container of its own, so that a later change made in
   place to the one the database holds would show."
  [x]
  (cond (set? x) (into #{} x) (vector? x) (into [] x) :else x))

(defn- kept [db step]
  {:db db :step step
   :views (mapv #(copy (d/view db (:k %))) specs)
   :facts (mapv #(vec (d/datoms db %)) attrs)})

(defn- unchanged? [{:keys [db views facts]}]
  (let [fresh (fresh-results db)]
    (and (= facts (mapv #(vec (d/datoms db %)) attrs))
         (every? true? (map (fn [view was]
                              (let [now (d/view db (:k view))]
                                (and (= was now)
                                     (or (nil? (:q view)) (same? view (fresh view) now)))))
                            specs views)))))

(defn- run
  "Apply steps generated transactions. Return what went wrong, and counts
   of what the stream held."
  [seed steps block-size]
  (let [r (rng seed)
        n 40
        db (register (d/db-with (d/empty-db (schema block-size)) (mapv #(person r % n) (range 1 (inc n)))))
        errors (volatile! [])
        counts (volatile! {:refused 0 :branches 0 :returns 0 :reads 0 :moved 0})
        live-views (filterv :q specs)
        readers (volatile! (mapv open live-views))]
    (check! (fn [x] (vswap! errors conj (into [0] x))) db {:db-after db} (fresh-results db))
    (loop [step 1 db db max-id n saved [(kept db 0)]]
      (if (> step steps)
        (do
          ;; Live queries were handed changes, and were not only built again.
          (doseq [k [:advances :skips]]
            (vswap! counts assoc k (reduce + (map (fn [[read!]] (get (live/status read!) k 0)) @readers))))
          (run! (fn [[_ close!]] (close!)) @readers)
          ;; Every database kept along the way still shows what it showed.
          (doseq [value saved]
            (when-not (unchanged? value)
              (vswap! errors conj [(:step value) :older-value-changed])))
          (let [back (d/restore (d/snapshot db))]
            (when-not (= (mapv #(set (d/datoms db %)) attrs) (mapv #(set (d/datoms back %)) attrs))
              (vswap! errors conj [:restore :facts-differ]))
            (doseq [view specs]
              (when-not (same? view (d/view db (:k view)) (d/view back (:k view)))
                (vswap! errors conj [:restore (:k view) :view-differs]))))
          {:errors @errors :counts @counts :saved (count saved)})
        (let [[tx next-max] (gen-tx r max-id step)
              branch? (zero? (r 5))
              [tx2 _] (gen-tx r next-max step)
              return? (zero? (r 25))
              back (r (count saved))
              reopen (r (count live-views))
              note! (fn [x] (vswap! errors conj (into [step] x)))
              report (try (d/with db tx) (catch :default error (ex-message error)))]
          (if (string? report)
            (do (vswap! counts update :refused inc)
                (recur (inc step) db max-id saved))
            (let [after (:db-after report)
                  fresh (fresh-results after)]
              (check! note! db report fresh)
              (vswap! counts update :moved + (count (:view-changes report)))
              ;; A second transaction applied to the same value.
              (when branch?
                (when-some [other (try (d/with db tx2) (catch :default _ nil))]
                  (vswap! counts update :branches inc)
                  (check! (fn [x] (note! (conj x :branch))) db other (fresh-results (:db-after other)))))
              (when (zero? (mod step 17))
                (let [[_ close!] (nth @readers reopen)]
                  (close!)
                  (vswap! readers assoc reopen (open (nth live-views reopen)))))
              ;; A live query reads at its own pace, so some catch up over
              ;; several transactions.
              (dotimes [j (count live-views)]
                (when (zero? (mod (+ step j) (inc (mod j 4))))
                  (let [view (nth live-views j)
                        [read! _ last-shown] (nth @readers j)]
                    (try
                      (let [shown (read! after)
                            was @last-shown]
                        (vswap! counts update :reads inc)
                        (when-not (same? view shown (fresh view))
                          (note! [(:k view) :live-differs-from-fresh]))
                        (when (and (some? was) (= was shown) (not (identical? was shown)))
                          (note! [(:k view) :live-equal-not-identical]))
                        (vreset! last-shown shown))
                      (catch :default error
                        (note! [(:k view) :live-threw (ex-message error)]))))))
              (let [saved (if (zero? (mod step 5)) (conj saved (kept after step)) saved)]
                (if return?
                  (do (vswap! counts update :returns inc)
                      (recur (inc step) (:db (nth saved back)) next-max saved))
                  (recur (inc step) after next-max saved))))))))))

(deftest views-follow-their-queries-through-generated-transactions
  (doseq [[seed steps block-size] [[1 130 nil] [20261230 130 4] [77 130 16]]]
    (let [{:keys [errors counts saved]} (run seed steps block-size)]
      (is (= [] (vec (take 20 errors))) (str "seed " seed ", block size " block-size))
      ;; The stream held each kind of step it is meant to.
      (is (every? pos? (vals counts)) (str "seed " seed " " (pr-str counts)))
      (is (< 20 saved)))))
