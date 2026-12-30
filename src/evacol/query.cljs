(ns evacol.query
  "Compile a finite, data-only Datalog subset. Both evaluators share the
   language and row matcher. Batch evaluation never uses incremental state."
  (:require [clojure.string :as str]
            [evacol.binding :as binding]
            [evacol.comparison :as cmp]
            [evacol.facts :as facts]
            [evacol.histogram :as histogram]
            [evacol.ordered :as ordered]
            [evacol.project :as project]
            [evacol.pulled :as pulled]
            [evacol.rules :as rules]
            [evacol.shape :as shape]
            [evacol.storage :as storage]))

(defn- fail [reason form]
  (throw (ex-info reason {:form form})))

(defn variable? [term]
  (and (symbol? term) (str/starts-with? (name term) "?")))

(defn- resolve-term [row t]
  (if (variable? t) (get row t) t))

(def ^:private order-term
  "An :order-by term is an element of :find, or [element :asc] or [element :desc]")

(defn- amount [k]
  (str k " takes a whole number, zero or more, or an :in variable that is given one"))

(defn- stray
  "What to say of a keyword that is not a section of a query, from the
   section that it was written in. A section that takes no keyword names
   what it does take, since the keyword was most likely meant for it."
  [part parts x]
  (cond
    (#{:keys :strs :syms} part)
    (str part " takes a symbol for each :find element, as in :keys name age, and "
         x " is not a section of a query")
    (and (= :order-by part) (#{:asc :desc} x))
    (let [term (peek (:order-by parts))]
      (str "An :order-by term with a direction is written in brackets, as in "
           (pr-str [(if (or (nil? term) (vector? term)) '?name term) x])))
    (= :order-by part) (str order-term ", and " x " is not a section of a query")
    (#{:limit :offset} part) (str (amount part) ", and " x " is not a section of a query")
    :else "Unexpected or duplicate query section"))

(defn- sections [query]
  (when-not (vector? query) (fail "Queries must be vectors" query))
  (second
   (reduce
    (fn [[part parts] x]
      (if (keyword? x)
        (do
          (when (contains? parts x) (fail "Unexpected or duplicate query section" x))
          (when-not (#{:find :with :in :where :keys :strs :syms :order-by :limit :offset} x)
            (fail (stray part parts x) x))
          [x (assoc parts x [])])
        (if part [part (update parts part conj x)] (fail "Missing query section" x))))
    [nil {}] query)))

(def ^:private arithmetic
  {'+ (fn [a b] (+ a b)) '- (fn [a b] (- a b)) '* (fn [a b] (* a b)) '/ (fn [a b] (/ a b))})

(defn- known?
  "Whether a term has a value when its clause runs: a constant, or a
   variable that an input or an earlier clause bound."
  [bound t]
  (and (some? t) (not= '_ t) (or (not (variable? t)) (contains? bound t))))

(defn- expression [bound [expr output :as clause]]
  (let [[op x y] expr
        pred (cmp/predicates op)
        f (or pred (arithmetic op))]
    (when-not (and f (= 3 (count expr)) (= (if pred 1 2) (count clause))
                   (or pred (and (variable? output) (not (contains? bound output))))
                   (every? #(known? bound %) [x y]))
      (fail "Expected a binary predicate or an arithmetic expression with a fresh output" clause))
    (let [text? (cmp/text op)
          numeric? (not (or text? (#{'= 'not=} op)))]
      {:kind :expression
       :next-bound (if pred bound (conj bound output))
       :expr expr
       :run (fn [binding]
              (let [a (resolve-term binding x)
                    b (resolve-term binding y)]
                (when (and text? (not (and (string? a) (string? b))))
                  (fail "Expected two strings" expr))
                (when (and numeric? (not (and (number? a) (number? b))))
                  (fail "Expected numeric operands" expr))
                (if pred
                  (when (f a b) binding)
                  (let [value (f a b)]
                    (when-not (js/Number.isFinite value)
                      (fail "Non-finite arithmetic result" expr))
                    (assoc binding output value)))))})))

;; A plan outlives the query that compiled it, and a function keeps every
;; variable of the scope it was made in. The two functions that give a
;; step its keys are therefore made here, where the scope holds the terms
;; or the columns and no database.
(defn- binding-key [key-terms]
  (fn [b] (binding/pick #(resolve-term b %) key-terms)))

(defn- row-key [cols]
  (fn [row] (binding/pick row cols)))

(defn- pattern [db params bound clause negative?]
  (when-not (vector? clause) (fail "Expected a fact pattern" clause))
  (let [[e a v] clause
        from-view? (seq? e)
        [source terms]
        (if from-view?
          (let [[marker name] e]
            (when-not (and (= :view marker) (= 2 (count e)) (get-in db [:plans name])
                           (= (dec (count clause)) (get-in db [:plans name :width])))
              (fail "Unknown view or invalid tuple width" clause))
            (when (get-in db [:plans name :pulls])
              (fail "A view with a pulled column cannot be read by a view clause" clause))
            (when (get-in db [:plans name :ordered])
              (fail "A view with an order, a limit or an offset cannot be read by a view clause" clause))
            [name (subvec clause 1)])
          (do
            (when-not (and (= 3 (count clause)) (contains? (:schema db) a))
              (fail "Expected [entity known-attribute value]" clause))
            [a [e v]]))
        vars (set (filter variable? terms))
        cols (vec (keep-indexed #(when (known? bound %2) %1) terms))
        key-terms (mapv terms cols)
        access (cond
                 (empty? cols) :scan
                 (= (count cols) (count terms)) :exact
                 (not (contains? (:tables db) source)) :arranged
                 (= cols [0]) :entity
                 (get-in db [:schema source :index?]) :reverse
                 ;; Until a clause binds a variable only the seed can arrive, so
                 ;; a constant is scanned once. An input keeps its shared index.
                 (and (= bound params) (not (variable? (second terms)))) :literal
                 :else :arranged)]
    (when (or (some nil? terms) (and negative? (not (every? bound vars))))
      (fail "Negation requires bound variables or wildcards. Nil is not a fact." clause))
    {:kind :pattern :source source :terms terms :cols cols
     :negative? negative? :access access :next-bound (into bound vars)
     :left-key (binding-key key-terms)
     :right-key (row-key cols)}))

(defn- optional
  "[(get-else $ ?e :attribute default) ?v]. The value of a single-valued
   attribute, or the default for an entity that has none, so the match is
   kept where a pattern would drop it. A view keeps it as two branches
   that cannot both hold: the fact, and its absence with the default. A
   fresh query reads the column once for each binding instead."
  [db params bound [[_ src e a default :as call] out :as clause]]
  (do
    (when-not (and (= 5 (count call)) (= 2 (count clause)) (= '$ src))
      (fail "Expected [(get-else $ ?entity :attribute default) ?value]" clause))
    (when-not (and (contains? (:schema db) a) (contains? (:tables db) a))
      (fail "get-else needs a known attribute" clause))
    (when (get-in db [:schema a :many?])
      (fail "get-else needs a single-valued attribute. A pattern binds each value of a many-valued one" clause))
    (when-not (known? bound e)
      (fail "get-else needs a bound entity" clause))
    (when-not (known? bound default)
      (fail "The default of get-else is a value or a bound variable" clause))
    (when-not (variable? out)
      (fail "get-else binds a variable" clause))
    (let [test? (contains? bound out)
          next-bound (conj bound out)
          absent (pattern db params bound [e a '_] true)]
      {:kind :or
       :optional {:entity e :attribute a :default default :value out :test? test?}
       :branches [{:steps [(pattern db params bound [e a out] false)]}
                  {:steps [absent
                           {:kind :expression :expr (first clause) :next-bound next-bound
                            :run (if test?
                                   (fn [b] (when (= (get b out) (resolve-term b default)) b))
                                   (fn [b] (assoc b out (resolve-term b default))))}]}]
       :deps #{a}
       :next-bound next-bound})))

(defn- absent
  "[(missing? $ ?e :attribute)], the negation of [?e :attribute _]."
  [db params bound [[_ src e a :as call] :as clause]]
  (when-not (and (= 4 (count call)) (= 1 (count clause)) (= '$ src))
    (fail "Expected [(missing? $ ?entity :attribute)]" clause))
  (when-not (and (contains? (:schema db) a) (contains? (:tables db) a))
    (fail "missing? needs a known attribute" clause))
  (when-not (known? bound e)
    (fail "missing? needs a bound entity" clause))
  (pattern db params bound [e a '_] true))

(defn- live-variables [terms]
  (into #{} (filter variable?) (tree-seq sequential? seq terms)))

(defn all-steps
  "Every step that reads or tests, including those inside the branches of an or."
  [steps]
  (mapcat (fn [step]
            (if (= :or (:kind step))
              (all-steps (mapcat :steps (:branches step)))
              [step]))
          steps))

(defn- rename
  "Apply f to each variable of a clause. A variable stands in a position
   of a pattern, as an argument of an expression or in the vector of an
   or-join. A symbol inside a constant, such as the stored vector [?x 1],
   is data and is left alone."
  [clause f]
  (cond
    (vector? clause) (rules/in-clause clause f)
    ;; A clause that a rule gave keeps the mark of its rule.
    (seq? clause) (with-meta (apply list (first clause) (map #(rename % f) (rest clause))) (meta clause))
    :else clause))

(declare compile-clause compile-branch)

(defn- compile-or
  "A step that holds one list of steps for each branch. Every branch starts
   from the bindings that reach the or, and the step's output is the union.
   The branches of or bind the same new variables. In or-join the listed
   variables are the ones shared with the rest of the query, and every
   other variable is local to its branch: it is renamed to a symbol that
   no reader produces, so that it cannot meet a variable outside."
  [{:keys [ids] :as env} bound [op & args :as clause]]
  (let [join? (= 'or-join op)
        shared (when join? (first args))
        branches (if join? (rest args) args)]
    (when (empty? branches)
      (fail "Expected at least one branch" clause))
    ;; A vector that lists nothing shares nothing: the or-join is a test
    ;; that some branch matches.
    (when (and join? (not (and (vector? shared) (every? variable? shared)
                               (or (empty? shared) (apply distinct? shared)))))
      (fail "Expected (or-join [?variable …] branch …)" clause))
    (let [listed (set shared)
          compiled
          (mapv
           (fn [branch]
             (let [id (when join? (vswap! ids inc))
                   local (fn [v] (if (contains? listed v) v (symbol (str (name v) "@" id))))
                   steps
                   (if-not join?
                     (compile-branch env bound branch clause)
                     (try
                       (compile-branch env bound (rename branch local) clause)
                       (catch :default error
                         ;; A name from outside is a new variable inside unless
                         ;; the vector lists it. Say so when that is all that
                         ;; keeps the branch from compiling.
                         (let [seen (volatile! [])
                               _ (rename branch #(do (vswap! seen conj %) %))
                               outer (filterv #(and (contains? bound %) (not (contains? listed %)))
                                              (distinct @seen))
                               visible #(if (contains? bound %) % (local %))]
                           (if (and (seq outer)
                                    (try (compile-branch env bound (rename branch visible) clause) true
                                         (catch :default _ false)))
                             (fail (str "A branch of or-join uses " (str/join ", " outer)
                                        " from outside it. List a variable in the vector of the"
                                        " or-join to use its value in a branch")
                                   clause)
                             (throw error))))))
                   fresh (into #{} (remove bound) (:next-bound (peek steps)))]
               (cond-> {:steps steps :fresh fresh}
                 ;; A fresh query marks each binding that enters such a branch
                 ;; with its position, under a key that no query can name.
                 (and join? (some (complement listed) fresh))
                 (assoc :locals (vec (remove listed fresh))
                        :binds (filterv listed fresh)
                        :tag (symbol (str "@" id))))))
           branches)
          fresh (if join? (into #{} (remove bound) shared) (:fresh (first compiled)))]
      (when-not (every? #(if join? (every? (:fresh %) fresh) (= fresh (:fresh %))) compiled)
        (fail (if join?
                "Every branch of or-join must bind each listed variable that is not yet bound"
                "Every branch of or must bind the same variables")
              clause))
      {:kind :or
       :branches (mapv #(dissoc % :fresh) compiled)
       :deps (into #{} (keep :source) (all-steps (mapcat :steps compiled)))
       :next-bound (into bound fresh)})))

(defn- no-rules [called clause]
  (fail (str "(" called " …) reads as a call to a rule, and the query was given no rules. "
             "Pass them as an input, with :in $ % and the rules after the database")
        clause))

(defn- compile-clause [{:keys [db params] :as env} bound clause]
  (if (seq? clause)
    (let [op (first clause)]
      (cond
        (or (= 'or op) (= 'or-join op)) (compile-or env bound clause)
        (= 'and op) (fail "An (and …) group is only a branch of or" clause)
        (and (= 'not op) (= 2 (count clause)))
        (let [inner (second clause)]
          (when (rules/call? inner) (no-rules (first inner) clause))
          ;; A view clause also begins with a list, and it is a pattern.
          (when (and (vector? inner) (seq? (first inner)) (not= :view (ffirst inner)))
            (fail (if (= 'missing? (ffirst inner))
                    (str "not takes a pattern. The negation of [(missing? $ ?entity :attribute)] "
                         "is the pattern [?entity :attribute _]")
                    (str "not takes a pattern, such as (not [?entity :attribute ?value]). "
                         "A predicate, an arithmetic expression or get-else cannot stand inside it"))
                  clause))
          (pattern db params bound inner true))
        (rules/call? clause) (no-rules op clause)
        :else (pattern db params bound clause false)))
    (if (and (vector? clause) (seq? (first clause)) (not= :view (ffirst clause)))
      (case (ffirst clause)
        get-else (optional db params bound clause)
        missing? (absent db params bound clause)
        get-some (fail (str "get-some is not supported. [(get-else $ ?entity :attribute default) ?value] "
                            "binds the value of one attribute, or a default")
                       clause)
        (expression bound clause))
      (pattern db params bound clause false))))

(defn- compile-top
  "The step of one clause, of :where or of a branch. A clause that a rule
   gave says so when it does not compile, since the query shows only the
   call. The rule named is the one whose body holds the clause, so an
   error that already names a rule passes through."
  [env bound clause]
  (if-some [rule (:rule (meta clause))]
    (try
      (compile-clause env bound clause)
      (catch :default error
        (throw (if (:rule (ex-data error))
                 error
                 (ex-info (str (str/replace (ex-message error) #"\.$" "")
                               ". The clause comes from a call to rule " rule)
                          (assoc (ex-data error) :rule rule) error)))))
    (compile-clause env bound clause)))

(defn- compile-branch
  "The steps of one branch: a single clause, or the clauses of (and …)."
  [env bound branch clause]
  (let [clauses (if (and (seq? branch) (= 'and (first branch))) (rest branch) [branch])]
    (when (empty? clauses) (fail "Expected (and clause …)" clause))
    (reduce (fn [steps c]
              (conj steps (compile-top env (or (:next-bound (peek steps)) bound) c)))
            [] clauses)))

(defn- tuple-form? [form]
  (and (vector? form) (some variable? form)
       (every? #(or (variable? %) (= '_ %)) form)))

(defn- bind-input
  "Read one :in binding with its argument. A scalar or a tuple extends the
   seed, the one binding that every match starts from. A collection or a
   relation is a constant set of rows, which a step of its own joins.
   The argument of a collection, tuple or relation binding is any Clojure
   collection or sequence. It is copied into a vector, :arg, so that what
   a view keeps cannot change. A sequence has to end."
  [form value]
  (let [checked (fn [xs]
                  (when-not (every? facts/immutable? xs)
                    (fail "Queries and inputs must use immutable finite values" form))
                  xs)
        tuple (fn [value]
                (when-not (sequential? value)
                  (fail "A tuple input must be a vector, a list or a sequence with a value for each position" form))
                (checked (vec value)))
        row (fn [positions items]
              (when (< (count items) (count positions))
                (fail "A tuple input must be a vector, a list or a sequence with a value for each position" form))
              (into [] (keep-indexed #(when (variable? %2) (nth items %1))) positions))
        elements (fn [value]
                   ;; Nil, a string, a number, a keyword and a JavaScript array
                   ;; or object are no collection.
                   (when-not (coll? value)
                     (fail "A collection input must be a collection or a sequence, such as a vector, a set or the result of map" form))
                   (vec value))]
    (cond
      (variable? form)
      (do (checked [value]) {:seed {form value} :arg value})
      (and (vector? form) (= 2 (count form)) (variable? (first form)) (= '... (second form)))
      (let [xs (checked (elements value))]
        {:terms [(first form)] :rows (into #{} (map vector) xs) :arg xs})
      (and (vector? form) (= 1 (count form)) (tuple-form? (first form)))
      (let [tuples (mapv tuple (elements value))]
        {:terms (filterv variable? (first form))
         :rows (into #{} (map #(row (first form) %)) tuples)
         :arg tuples})
      (tuple-form? form)
      (let [items (tuple value)]
        {:seed (zipmap (filter variable? form) (row form items)) :arg items})
      :else (fail "Expected an :in binding of ?x, [?x ...], [?x ?y] or [[?x ?y]]" form))))

(defn- given-rows
  "Give an input step the rows of its collection or relation: how many
   there are, and the lookup on the positions already bound."
  [step rows]
  (let [cols (:cols step)]
    (assoc step :elements (count rows) :given (group-by #(binding/pick % cols) rows))))

(defn- input-step
  "Join the rows of a collection or relation input. They never change, so
   the lookup on the positions already bound is built here, once."
  [bound {:keys [terms rows]}]
  (let [cols (vec (keep-indexed #(when (contains? bound %2) %1) terms))
        key-terms (mapv terms cols)]
    (given-rows {:kind :input :access :given :terms terms :cols cols :elements 0
                 :given nil
                 :next-bound (into bound terms)
                 :left-key (fn [b] (binding/pick #(get b %) key-terms))}
                rows)))

(defn- compile-where
  "One step for each clause, in the order written, and one for each
   collection or relation input. An input joins just before the first
   clause that names one of its variables, so that the clause finds them
   bound. The exception is a pattern that can already look its value up by
   entity: the input follows it, and tests the value instead of supplying it.
   An input that no clause names joins last."
  [env given relations where shown]
  (let [bound-of (fn [acc] (or (:next-bound (peek (:steps acc))) given))
        add (fn [acc form step] (-> acc (update :steps conj step) (update :forms conj form)))
        join (fn [acc input] (add acc (:terms input) (input-step (bound-of acc) input)))
        acc (reduce
             (fn [acc clause]
               (let [used (live-variables clause)
                     named? (fn [input] (some used (:terms input)))
                     [e _ v] (when (and (vector? clause) (= 3 (count clause))) clause)
                     tests? (fn [input]
                              (and (variable? v) (some #{v} (:terms input))
                                   (not (some #{e} (:terms input)))))
                     due (filter named? (:pending acc))
                     acc (reduce join (update acc :pending #(remove named? %)) (remove tests? due))
                     late (first (filter tests? due))
                     looked-up? (and late (not (seq? e)) (not= '_ e)
                                     (or (not (variable? e)) (contains? (bound-of acc) e)))
                     acc (if (and late (not looked-up?)) (join acc late) acc)
                     acc (add acc clause (compile-top env (bound-of acc) clause))]
                 (if looked-up? (join acc late) acc)))
             {:steps [] :forms [] :pending relations} where)]
    ;; An input that no clause names multiplies the rows only if :find or
    ;; :with shows its variables. Unseen, its elements change nothing.
    (reduce join acc (filter #(some shown (:terms %)) (:pending acc)))))

(defn- select-scan [db seed [p guard :as steps]]
  ;; Scan an initial comparison directly on typed buffers or dictionary entries.
  ;; Keep the ordinary expression in the differential program for later edits.
  (let [[op t y] (:expr guard)
        c (resolve-term seed y)
        [e v] (:terms p)]
    (if (and (= :scan (:access p)) (not (:negative? p))
             (contains? (:tables db) (:source p))
             (variable? v) (= t v) (not= e v)
             (or (not (variable? y)) (contains? seed y))
             (cmp/scannable? (get-in db [:schema (:source p) :type]) op c))
      (assoc-in steps [0 :scan-filter] [op c])
      steps)))

(defn- prune-bindings [steps clauses find with]
  ;; A discarded variable may have several witnesses. The edge still carries
  ;; their weight, so a later retraction cannot erase a surviving answer.
  (loop [i (dec (count steps)) live (live-variables [find with]) out steps]
    (if (neg? i)
      out
      (let [bound (:next-bound (steps i))
            keep-vars (filterv live bound)]
        (recur (dec i) (into live (live-variables (clauses i)))
               (if (= (count bound) (count keep-vars)) out
                   (assoc-in out [i :retain] keep-vars)))))))

(defn- realise-form [form]
  ;; A list holds an operator or the branches of an or. Copy computed forms
  ;; before retaining them and bound the read even for a lazy infinite seq.
  (cond
    (vector? form) (mapv realise-form form)
    (seq? form) (do
                  (when (and (not (facts/persistent-list? form)) (> (bounded-count 1025 form) 1024))
                    (fail "Invalid computed query form" :query))
                  (apply list (map realise-form form)))
    :else form))

(defn- window-fault
  "What to say when the first value that no query can hold, such as nil,
   stands under :order-by, :limit or :offset: what that section takes."
  [query]
  (when (vector? query)
    (loop [part nil xs (seq query)]
      (when xs
        (let [x (first xs)]
          (cond
            (keyword? x) (recur x (next xs))
            (facts/immutable? x) (recur part (next xs))
            (= :order-by part) order-term
            (#{:limit :offset} part) (amount part)))))))

(defn- data-query [query]
  (if (facts/immutable? query)
    query
    (let [copy (realise-form query)]
      (when-not (facts/immutable? copy)
        (fail (or (window-fault copy) "Queries and inputs must use immutable finite values") :query))
      copy)))

(defn- whole
  "What a :limit or an :offset section asks for: the whole number, zero or
   more, that is written there or given to its :in variable. Nil when
   there is no section, and false for anything else."
  [seed section]
  (when section
    (let [x (first section)
          n (if (variable? x) (get seed x) x)]
      (and (= 1 (count section)) (js/Number.isSafeInteger n) (>= n 0) n))))

(defn- first-rows
  "The limit of a window. The scalar and the tuple form show one row."
  [single? limit]
  (if single? (min 1 (or limit 1)) limit))

(defn- window-spec
  "What :order-by, :limit and :offset ask of the rows that :find names. An
   order term is an element of :find as it is written there, which is
   ascending, or that element with :asc or :desc. A limit or an offset is a
   whole number, or an :in variable that is given one. The scalar and the
   tuple form show the first row, so they keep a window of one."
  [find seed order-by limit offset single?]
  (let [given (fn [section k]
                (let [n (whole seed section)]
                  (when (false? n) (fail (amount k) (into [k] section)))
                  n))
        place (fn [element]
                (loop [i 0]
                  (cond
                    (== i (count find)) nil
                    (= element (nth find i)) i
                    :else (recur (inc i)))))
        by (mapv (fn [term]
                   (let [pair? (and (vector? term) (= 2 (count term))
                                    (contains? #{:asc :desc} (second term)))
                         element (if pair? (first term) term)]
                     (when (and (vector? term) (not pair?))
                       (fail order-term term))
                     (when (pulled/element? element)
                       (fail "A pulled column has no order. Order by a variable of :find" term))
                     (when (nil? (place element))
                       (fail "An :order-by term must be an element of :find. Add it to :find to order by it" term))
                     [element (if pair? (second term) :asc)]))
                 order-by)
        limit (given limit :limit)]
    (when (and (some? order-by) (empty? order-by))
      (fail "Expected at least one term after :order-by" :order-by))
    (when-not (or (empty? by) (apply distinct? (map first by)))
      (fail "An :order-by names each element once" (into [:order-by] order-by)))
    (assoc (ordered/compile (mapv (fn [[element direction]] [(place element) direction]) by)
                            (count find) (first-rows single? limit) (given offset :offset))
           :by by)))

(defn- without
  "The inputs or the :in bindings without the one at position at, where
   the rules stand."
  [xs at]
  (let [xs (vec xs)] (into (subvec xs 0 at) (subvec xs (inc at)))))

(defn compile-query [db query inputs]
  (let [query (data-query query)
        {:keys [find where in with strs syms order-by limit offset] named :keys} (sections query)
        forms (vec (rest in))]
    (when-not (and (seq where) (seq find) (or (nil? in) (= '$ (first in)))
                   (= (count inputs) (count forms)))
      (fail "Expected :find, :where and one argument for each :in binding" query))
    (let [;; Rules are the argument of %. Each call to one is replaced by the
          ;; clauses it stands for, and what follows compiles those.
          at (.indexOf forms '%)
          rules? (not (neg? at))
          rules (when rules?
                  (when-not (= at (.lastIndexOf forms '%))
                    (fail "% is given twice in :in. A query takes one set of rules" query))
                  ;; Rules that were read before were immutable as given, and are
            ;; not walked again.
            (let [given (nth inputs at)]
              (if (rules/kept? given) given (some-> given data-query))))
          where (if rules?
                  (rules/expand rules where (and (some? rules) (identical? rules (nth inputs at))))
                  where)
          forms (if rules? (without forms at) forms)
          inputs (if rules? (without inputs at) inputs)
          ;; The :in bindings. The name forms is given to the clauses below.
          bound-by forms
          ;; Scalar inputs alone need none of the work below for a
          ;; collection or a relation, which joins through a step of its own.
          scalar? (every? variable? forms)
          _ (when (and scalar? (not (every? facts/immutable? inputs)))
              (fail "Queries and inputs must use immutable finite values" :query))
          bindings (when-not scalar? (mapv bind-input forms inputs))
          seed (if scalar? (zipmap forms inputs) (into {} (keep :seed) bindings))
          relations (when-not scalar? (not-empty (filterv :terms bindings)))
          names (if scalar? forms (filter variable? (flatten forms)))
          _ (when-not (or (nil? (next names)) (apply distinct? names))
              (fail "An :in variable is bound twice" query))
          given (if scalar? (set forms) (set (keys seed)))
          ;; A form other than plain rows is a way to show the rows found.
          shown (when (shape/marked? find named strs syms) (shape/compile find named strs syms query))
          find (if shown (:find shown) find)
          ;; An order and a window apply to the rows that :find names.
          windowed? (or order-by limit offset)
          single? (and windowed? (contains? #{:scalar :tuple} (get-in shown [:shape :form])))
          window (when windowed?
                   (window-spec find seed order-by limit offset single?))
          ;; A pulled column is found as the ID of its entity. A pattern
          ;; that is an input is read into the plan, which then serves no
          ;; other pattern.
          pulls (when (pulled/present? find) (pulled/compile db seed find))
          fixed? (and pulls (some #(and (pulled/element? %) (contains? seed (last %))) find))
          find (if pulls (:find pulls) find)
          env {:db db :params given :ids (volatile! 0)}
          {:keys [steps forms]}
          (if relations
            (compile-where env given relations where (live-variables [find with]))
            {:forms where
             :steps (reduce (fn [steps clause]
                              (conj steps (compile-top env (or (:next-bound (peek steps)) given) clause)))
                            [] where)})
          {:keys [kind source access terms negative? cols]} (first steps)
          [e v] terms
          projection (project/compile-find find (or with []) (:next-bound (peek steps)))
          plan {:query query :seed seed :width (count find)
                :steps (prune-bindings (select-scan db seed steps) forms find with)
                :deps (into #{} (keep :source)
                            (if (some #(= :or (:kind %)) steps) (all-steps steps) steps))
                :projection projection}
          plan
      (cond
        scalar?
        (if (and (= 1 (count steps)) (= access :scan) (not negative?)
                 (contains? (:tables db) source) (variable? e) (variable? v) (not= e v)
                 (histogram/fits? find e v))
          (assoc plan :histogram source)
          plan)
        ;; No element, so no match can ever start.
        (some #(empty? (:rows %)) relations)
        (assoc plan :inputs (mapv :arg bindings) :void? true)
        :else
        (cond-> (assoc plan :inputs (mapv :arg bindings))
          ;; A fresh query may answer a leading collection one element at a
          ;; time. The answers unite as sets when there is no aggregate, or
          ;; when the collection's variables are grouping keys, so that no
          ;; two elements share a group.
          (and (= :input kind) (empty? cols) (next steps)
               (or (nil? (:basis projection)) (every? (set (:keys projection)) terms)))
          (assoc :each? true)
          (and (= 1 (count steps)) (= access :scan) (not negative?)
               (contains? (:tables db) source) (variable? e) (variable? v) (not= e v)
               (histogram/fits? find e v))
          (assoc :histogram source)))]
      (cond-> (if pulls (pulled/attach db plan (:pulls pulls)) plan)
        shown (assoc :shape (:shape shown))
        window (assoc :ordered window)
        ;; What rebind needs to give the plan other inputs: the :in
        ;; bindings, and the window when an input sets its size. A plan
        ;; for a collection with no element has no steps worth keeping.
        (not (or fixed? (:void? plan)))
        (assoc :rebind {:forms bound-by :scalar? scalar?
                        :window (when (or (variable? (first limit)) (variable? (first offset)))
                                  [limit offset single?])})
        ;; The plan keeps its own copy of the rules among its inputs, where
        ;; % stands, so that a view can be built again from what it holds.
        rules? (as-> plan
                     (let [others (or (:inputs plan) (vec inputs))]
                       (assoc plan :rules at
                              :inputs (into (conj (subvec others 0 at) rules) (subvec others at)))))))))

;; A fresh query keeps the plan of a query and gives it the inputs of each
;; call. Everything in a plan that comes from the value of an input is set
;; by rebind: the seed, the rows of each input step, the filter of a first
;; scan and the size of a window. Nothing else in compile-query reads a
;; value: the steps, their access paths and :find depend on which
;; variables the inputs bind, and those are in the query.

(defn unbound
  "A plan without the values of the inputs it was compiled for. A fresh
   query keeps this of a plan that was compiled for a collection, so
   that what it keeps holds no collection of a caller. Only a view reads
   :inputs."
  [plan]
  (dissoc (assoc plan :seed nil :steps (mapv #(dissoc % :given :scan-filter) (:steps plan)))
          :inputs))

(defn rebind
  "The plan of a query for the inputs of another call, from the plan it
   compiled to, or nil when the query has to be compiled for them. The
   inputs are read and checked as the compiler reads them. Whatever the
   compiler would refuse or would compile to another plan gives nil, so
   that the compiler says what it always said: another number of inputs,
   a scalar that is not immutable, a limit or an offset that is no whole
   number, and a collection with no element."
  [db plan inputs]
  (let [{:keys [forms scalar? window]} (:rebind plan)
        at (:rules plan)]
    (when (== (count inputs) (cond-> (count forms) at inc))
      (let [args (if at (without inputs at) inputs)]
        (when (or (not scalar?) (every? facts/immutable? args))
          (let [bindings (when-not scalar? (mapv bind-input forms args))
                relations (when bindings (filterv :terms bindings))
                seed (if scalar? (zipmap forms args) (into {} (keep :seed) bindings))
                [limit offset single?] window
                limit (whole seed limit)
                offset (whole seed offset)]
            (when-not (or (false? limit) (false? offset) (some #(empty? (:rows %)) relations))
              (let [rows (into {} (map (juxt :terms :rows)) relations)
                    steps (:steps plan)
                    ;; The plan may be one that was compiled for other values.
                    steps (if (:scan-filter (nth steps 0)) (update steps 0 dissoc :scan-filter) steps)
                    steps (cond->> steps
                            (seq relations)
                            (mapv #(if (= :input (:kind %)) (given-rows % (get rows (:terms %))) %)))]
                (cond-> (assoc plan :seed seed :steps (select-scan db seed steps))
                  (:inputs plan) (dissoc :inputs)
                  window (update :ordered assoc :limit (first-rows single? limit)
                                 :offset (or offset 0)))))))))))

(defn blank
  "What a query gives when it finds nothing, read from its :find alone."
  [query]
  (let [{:keys [find strs syms order-by limit offset] named :keys} (sections (data-query query))
        ordered? (some? (or order-by limit offset))]
    (cond
      (shape/marked? find named strs syms)
      (shape/blank (:shape (shape/compile find named strs syms query)) ordered?)
      ordered? []
      :else #{})))

(defn unify [terms binding row]
  (loop [b binding i 0]
    (if (= i (count terms))
      b
      (let [term (nth terms i)
            x (nth row i)]
        (cond
          (= term '_) (recur b (inc i))
          (and (variable? term) (not (contains? b term))) (recur (assoc b term x) (inc i))
          (= x (resolve-term b term)) (recur b (inc i))
          :else nil)))))

(defn- rows [db source]
  (if-let [t (get-in db [:tables source])]
    (storage/entries t)
    (get-in db [:views source])))

(defn- alter-index [index k row w]
  (if (pos? w)
    (assoc index k (conj (get index k #{}) row))
    (let [remaining (disj (get index k) row)]
      (if (seq remaining) (assoc index k remaining) (dissoc index k)))))

(defn- index-rows [right-key rows]
  ;; Only the map is transient. A transient bucket would keep its spare
  ;; slots for as long as a view retains the index.
  (persistent!
   (reduce (fn [m row]
             (let [k (right-key row)]
               (assoc! m k (conj (get m k #{}) row))))
           (transient {}) rows)))

(defn arrange
  "Build each required lookup once. Attributes already sorted by E or
   indexed by V use their native access path."
  ([db steps] (arrange db steps nil))
  ([db steps reuse]
   (reduce (fn [d {:keys [access source cols right-key]}]
             (if (and (= access :arranged) (not (get-in d [:arrangements source cols])))
               (let [index (or (when reuse (reuse source cols))
                               (index-rows right-key (rows d source)))]
                 (assoc-in d [:arrangements source cols] index))
               d))
           db (all-steps steps))))

(defn maintain
  ([db source delta] (maintain db source delta nil))
  ([db source delta reuse]
   (if-let [indexes (get-in db [:arrangements source])]
     (assoc-in db [:arrangements source]
               (reduce-kv
                (fn [m cols index]
                  (assoc m cols
                         (or (when reuse (reuse source cols))
                             (reduce-kv #(alter-index %1 (binding/pick %2 cols) %2 %3) index delta))))
                {} indexes))
     db)))

(defn candidates [db {:keys [source access cols scan-filter given]} key]
  (let [t (get-in db [:tables source])
        x (first key)]
    (case access
      :given (get given key)
      :scan (if scan-filter
              (storage/scan t (first scan-filter) (second scan-filter))
              (rows db source))
      :entity (when (number? x) (map #(vector x %) (storage/lookup t x)))
      :reverse (storage/seek-rows t x)
      :literal (storage/scan t '= x)
      :arranged (get-in db [:arrangements source cols key])
      :exact (when (if t
                     (and (number? x) (contains? (storage/lookup t x) (second key)))
                     (contains? (get-in db [:views source]) key))
               [key]))))

(defn- extend-row [db {:keys [left-key terms negative?] :as step} binding]
  ;; The candidates can be the rows of a column, which are reduced as the
  ;; bindings of a step are. A negation stops at the first row that fits.
  (let [rows (candidates db step (left-key binding))]
    (if negative?
      (when-not (reduce (fn [_ row] (when (unify terms binding row) (reduced true))) nil rows) [binding])
      (eduction (keep #(unify terms binding %)) rows))))

(defn- membership-prefix
  "Compile independent constraints on a common entity into ordered ID scans.
   Stop as soon as any other variable has to survive a scan. A value may be
   compared once, or twice as a range is, by the clauses that follow its
   pattern, and the last of them has to be the last to read it."
  [db steps seed]
  (let [entity (first (:terms (first steps)))]
    (when (and (variable? entity) (not (contains? seed entity)))
      (loop [i 0 scans []]
        (let [{:keys [source negative? terms retain]} (get steps i)
              [e v] terms
              guard (get steps (inc i))
              [op x y] (:expr guard)
              k (resolve-term seed y)
              after (get steps (+ i 2))
              [op2 x2 y2] (:expr after)
              k2 (resolve-term seed y2)
              kind (get-in db [:schema source :type])
              fixed? (fn [t] (or (not (variable? t)) (contains? seed t)))
              drops? (fn [step] (and (:retain step) (not (some #{v} (:retain step)))))
              tested? (and (= x v) (fixed? y) (cmp/scannable? kind op k))
              scan (when (and (= e entity) (not negative?) (not= e v)
                              (contains? (:tables db) source))
                     (cond
                       (= v '_) [source nil nil]
                       (or (not (variable? v)) (contains? seed v))
                       [source '= (resolve-term seed v)]
                       (and retain (not (some #{v} retain))) [source nil nil]
                       (and tested? (drops? guard)) [source op k]
                       (and tested? (= x2 v) (fixed? y2) (drops? after)
                            (cmp/scannable? kind op2 k2))
                       [source op k op2 k2]))]
          (if scan
            ;; A scan with a comparison takes its guards with it.
            (recur (+ i (if (and (variable? v) (not (contains? seed v)) (second scan))
                          (quot (inc (count scan)) 2)
                          1))
                   (conj scans scan))
            (when (seq scans)
              {:entity entity :scans scans :tail (subvec steps i)})))))))

(defn- matching-ids [db scans]
  (reduce
   (fn [acc [a op k op2 k2]]
     (if (and acc (zero? (alength acc)))
       (reduced acc)
       (let [ids (storage/select-ids (get-in db [:tables a]) op k op2 k2)]
         (if acc (storage/intersect-ids! acc ids) ids))))
   nil scans))

(defn- entity-join [table [entity value] negative? bindings]
  ;; :entity fixes the ID and leaves only a fresh variable or wildcard.
  ;; A scalar read avoids allocating a key, a singleton set and a row.
  (let [read (storage/column-reader table)]
    (eduction (keep (fn [b]
                      (let [e (resolve-term b entity)
                            v (when (number? e) (read e))]
                        (if negative?
                          (when (nil? v) b)
                          (when (some? v) (if (= '_ value) b (assoc b value v)))))))
              bindings)))

(defn- table-join
  "A transducer that extends bindings through a stored attribute. The
   access path says which positions are known, so a match adds only the
   unknown ones. That needs no key, no candidate row and no unification
   of every term, which extend-row pays for each binding. Nil when the
   step has to unify: a :literal seed, or one variable in both positions."
  [table {:keys [access terms scan-filter]} many? index]
  (let [[entity value] terms
        e-var? (variable? entity)
        v-var? (variable? value)
        e-of (fn [b] (if e-var? (get b entity) entity))
        v-of (fn [b] (if v-var? (get b value) value))
        ;; Rows are [e v] and the value is known. A wildcard binds nothing.
        with-entity (fn [b rows]
                      (if e-var?
                        (map (fn [row] (assoc b entity (nth row 0))) rows)
                        (map (fn [_] b) rows)))]
    (case access
      :exact (if many?
               (filter (fn [b]
                         (let [e (e-of b)]
                           (and (number? e) (contains? (storage/lookup table e) (v-of b))))))
               (let [read (storage/column-reader table)]
                 (filter (fn [b]
                           (let [e (e-of b)
                                 v (when (number? e) (read e))]
                             ;; False is a stored value. Nil means no fact.
                             (and (some? v) (= v (v-of b))))))))
      :entity (mapcat (fn [b]
                        (let [e (e-of b)]
                          (when (number? e)
                            (let [vs (storage/lookup table e)]
                              (if v-var?
                                (map (fn [v] (assoc b value v)) vs)
                                (map (fn [_] b) vs)))))))
      :reverse (mapcat (fn [b] (with-entity b (storage/seek-rows table (v-of b)))))
      :arranged (mapcat (fn [b] (with-entity b (get index [(v-of b)]))))
      :scan (when-not (and e-var? (= entity value))
              (mapcat (fn [b]
                        (eduction (map (fn [row]
                                         (cond-> b
                                           e-var? (assoc entity (nth row 0))
                                           v-var? (assoc value (nth row 1)))))
                                  (if scan-filter
                                    (storage/scan table (first scan-filter) (second scan-filter))
                                    (storage/entries table))))))
      nil)))

(defn- probe-join
  "Join bindings with a column on its value when the column has no index
   and no more bindings arrive than it has rows. Read the column once and
   keep the entity IDs of each value that a binding asks for, which is at
   most one ID for each row. The joined bindings are then produced one at
   a time, so a join with a large output holds no more than the column. An
   index on the whole column would cost more to build than this join."
  [table [entity value] bindings]
  (let [found (into {} (map (fn [b] [(resolve-term b value) (array)])) bindings)
        bind? (variable? entity)]
    (storage/reduce-matches table nil nil
                            (fn [_ e v] (when-some [ids (get found v)] (.push ids e)) nil)
                            nil)
    (eduction (mapcat (fn [b]
                        (eduction (map (if bind? (fn [e] (assoc b entity e)) (fn [_] b)))
                                  (get found (resolve-term b value)))))
              bindings)))

(defn- place [tag]
  (fn [i binding] (assoc binding tag i)))

(defn- once-each
  "A transducer over the bindings that leave a branch of or-join with local
   variables. A local variable ends with its branch, so however many values
   it took, one binding goes on for each binding that entered and each set
   of values the branch gave the listed variables. The steps that follow
   then do not repeat for every witness. Each entering binding carries its
   position through the branch, so a witness is recognised by a number and
   no binding is compared or hashed."
  [rows {:keys [tag binds]}]
  (fn [rf]
    (let [seen (if (empty? binds) (js/Uint8Array. (count rows)) (object-array (count rows)))]
      (fn
        ([] (rf))
        ([acc] (rf acc))
        ([acc reached]
         (let [i (get reached tag)]
           (if (empty? binds)
             (if (zero? (aget seen i))
               (do (aset seen i 1) (rf acc (nth rows i)))
               acc)
             (let [values (mapv #(get reached %) binds)
                   had (aget seen i)]
               (if (contains? had values)
                 acc
                 (do (aset seen i (conj (or had #{}) values))
                     (rf acc (reduce-kv (fn [b j v] (assoc b v (nth values j))) (nth rows i) binds))))))))))))

(defn- run-steps [db prepared bindings steps]
  (reduce
   (fn [bs {:keys [kind run access source terms cols negative?] :as step}]
     (let [table (get-in db [:tables source])
           many? (get-in db [:schema source :many?])
           ;; A step hands its bindings on as an eduction and the step after
           ;; it reduces them, so no collection is kept between two steps.
           ;; No step walks an eduction as a sequence. A sequence collects
           ;; all that one input produces in an array and takes it from the
           ;; front, and V8 moves a large array for every item taken.
           join (fn [index rows]
                  (when (and table (not negative?))
                    (some-> (table-join table step many? index) (eduction rows))))]
       (cond
         (= kind :expression) (eduction (keep run) bs)
         (= kind :or)
         (if-some [{:keys [entity attribute default value test?]} (:optional step)]
           ;; A get-else reads its column once for each binding. Its two
           ;; branches cannot both hold, so nothing is kept between them.
           (let [read (storage/column-reader (get-in db [:tables attribute]))]
             (eduction (keep (fn [b]
                               (let [e (resolve-term b entity)
                                     found (when (number? e) (read e))
                                     v (if (some? found) found (resolve-term b default))]
                                 (if test?
                                   (when (= v (get b value)) b)
                                   (assoc b value v)))))
                       bs))
           ;; Each branch reads the same bindings. One that two branches
           ;; accept arrives twice, and the result is a set.
           (let [rows (into [] bs)]
             (when (seq rows)
               (eduction (mapcat (fn [branch]
                                   (if (:locals branch)
                                     (eduction (once-each rows branch)
                                               (run-steps db prepared (eduction (map-indexed (place (:tag branch))) rows)
                                                          (:steps branch)))
                                     (run-steps db prepared rows (:steps branch)))))
                         (:branches step)))))
         (and (= access :entity) (not many?)) (entity-join table terms negative? bs)
         (= access :arranged)
         ;; The step counts its bindings and may read them twice.
         (let [rows (vec bs)]
           (cond
             (empty? rows) nil
             ;; One incoming key needs just a single scan.
             (and table (== 1 (count rows)))
             (extend-row db (assoc step :access :literal) (first rows))
             (and table (not negative?) (<= (count rows) (:rows table)))
             (probe-join table terms rows)
             :else
             (let [indexed (vswap! prepared arrange [step])]
               (or (join (get-in indexed [:arrangements source cols]) rows)
                   (eduction (mapcat #(extend-row indexed step %)) rows)))))
         :else (or (join nil bs) (eduction (mapcat #(extend-row db step %)) bs)))))
   bindings steps))

(defn- run-tail [db seed-rows steps projection]
  (project/batch projection
                 (run-steps db (volatile! (assoc db :arrangements {})) seed-rows steps)))

(defn- grouped-scan [db seed entity tail terms]
  ;; Permit one EV pair to supply the group key anywhere among independent
  ;; membership scans. A shared variable or :with witness survives pruning,
  ;; so membership-prefix will leave a tail and we keep the ordinary join.
  (let [{:keys [source negative?] [e v] :terms} (first tail)]
    (when (and (not negative?) (contains? (:tables db) source)
               (variable? e) (or (nil? entity) (= e entity)) (not (contains? seed e))
               (variable? v) (not= e v) (not (contains? seed v))
               (histogram/fits? terms e v))
      (let [rest-steps (subvec tail 1)
            more (when (seq rest-steps) (membership-prefix db rest-steps seed))]
        (when (or (empty? rest-steps) (and (= e (:entity more)) (empty? (:tail more))))
          {:source source :scans (:scans more)})))))

(defn- presence-count [db scans]
  ;; Each entity belongs to exactly one live field set. Avoid enumerating
  ;; sets if combinations themselves are numerous relative to the inputs.
  ;; The cap limits work on diverse schemas. It never determines an answer.
  (let [pool (:field-sets db) n (count pool)]
    (when (and (<= n 32)
               (every? (fn [[a op]] (and (nil? op)
                                         (or (<= n 4) (<= n (get-in db [:tables a :rows]))))) scans))
      (let [attrs (mapv first scans)]
        (reduce-kv (fn [total fields [_ size]]
                     (if (every? #(contains? fields %) attrs) (+ total size) total))
                   0 pool)))))

(defn- count-members [db scans]
  (let [[[a op k again k2] [b op2 v twice]] scans
        tables (:tables db)]
    (cond
      (and (= 1 (count scans)) (not (get-in db [:schema a :many?])))
      (if again
        (storage/count-between (get tables a) op k again k2)
        (storage/count-matches (get tables a) op k))
      (nil? op) (presence-count db scans)
      ;; A pair of columns is counted together only with one comparison each.
      (and (= 2 (count scans)) (nil? again) (nil? twice))
      (cond
        (and (= op '=) (not= :int (:type (get tables a))))
        (storage/paired-count (get tables b) op2 v (get tables a) k)
        (= op2 '=) (storage/paired-count (get tables a) op k (get tables b) v)))))

(defn- count-result [terms n]
  (if (pos? n) #{(mapv (constantly n) terms)} #{}))

(defn- disjoint-count [db entity scans tail {:keys [terms basis]}]
  ;; A single-valued reference puts each child in at most one reverse
  ;; bucket. Counting a child plus any other witness is a different query.
  (let [{:keys [source access negative?] [child parent] :terms} (first tail)]
    (when (and (= access :reverse) (not negative?) (= parent entity)
               (variable? child) (not= child parent)
               (= [child] basis) (histogram/counts-only? terms child)
               (= :ref (get-in db [:schema source :type]))
               (not (get-in db [:schema source :many?])))
      (let [index (get-in db [:tables source :index])
            ids (matching-ids db scans)]
        (count-result terms
                      (loop [i 0 n 0]
                        (if (== i (alength ids)) n
                            (recur (inc i) (+ n (storage/entry-count (get index (aget ids i))))))))))))

(defn- project-members [db scans terms count? seed]
  ;; A single reverse lookup already has unique IDs and their cardinality.
  ;; Only an intersection or an ordered consumer needs a sorted vector.
  (let [[a op k again] (first scans)
        index (when (and (= 1 (count scans)) (= '= op) (nil? again)) (get-in db [:tables a :index]))
        entry (when index (get index k))
        total (when count? (if index (storage/entry-count entry) (count-members db scans)))
        ids (when (and (nil? index) (nil? total)) (matching-ids db scans))]
    (cond
      ;; A term that is no count is an input, the same for every member.
      count? (let [n (or total (alength ids))]
               (if (pos? n) #{(mapv #(if (symbol? %) (get seed %) n) terms)} #{}))
      index (persistent! (storage/reduce-entry (fn [out e] (conj! out [e])) (transient #{}) entry))
      :else (loop [i 0 out (transient #{})]
              (if (== i (alength ids))
                (persistent! out)
                (recur (inc i) (conj! out [(aget ids i)])))))))

(defn- projection-columns
  "Each free value comes from exactly one single-valued column of the
   same entity. Only total comparisons against constants may move earlier.
   A get-else is a column that gives its default where it has no value.
   It never comes first, since the first column says which entities there
   are: the entity of a get-else is bound by a pattern before it."
  [db steps seed]
  (let [entity (first (:terms (first steps)))]
    (when (and (variable? entity) (not (contains? seed entity)))
      (loop [i 0 bound #{entity} filters [] fields []]
        (if (= i (count steps))
          (into filters fields)
          (let [{:keys [source terms negative?] :as step} (steps i)
                [e v] terms
                table (get-in db [:tables source])
                free? (and (variable? v) (not (contains? seed v)))
                [op x y] (:expr (get steps (inc i)))
                k (resolve-term seed y)
                fixed? (fn [t] (or (not (variable? t)) (contains? seed t)))
                guarded? (and free? (= x v) (fixed? y)
                              (cmp/scannable? (:type table) op k))
                ;; A second comparison of the same value, as in a range.
                [op2 x2 y2] (:expr (get steps (+ i 2)))
                k2 (resolve-term seed y2)
                twice? (and guarded? (= x2 v) (fixed? y2)
                            (cmp/scannable? (:type table) op2 k2))]
            (cond
              (and table (= entity e) (not negative?)
                   (not (get-in db [:schema source :many?]))
                   (not (contains? bound v)))
              (let [column (cond
                             twice? [table op k v nil nil op2 k2]
                             guarded? [table op k v]
                             free? [table nil nil v]
                             (= '_ v) [table nil nil nil]
                             :else [table '= (resolve-term seed v) nil])
                    filter? (or guarded? (not free?))]
                (recur (+ i (cond twice? 3 guarded? 2 :else 1)) (if free? (conj bound v) bound)
                       (if filter? (conj filters column) filters)
                       (if filter? fields (conj fields column))))
              ;; Only a step that reads no source of its own can be a get-else.
              (nil? table)
              (when-some [{target :entity :keys [attribute default value test?]} (:optional step)]
                (when (and (= entity target) (not test?) (not (contains? bound value))
                           (or (not (variable? default)) (contains? seed default)))
                  (recur (inc i) (conj bound value) filters
                         (conj fields [(get-in db [:tables attribute]) nil nil value
                                       (resolve-term seed default) true])))))))))))

(defn- project-columns
  "Adds the rows to `out`, a transient set, and returns it. Without one the
   result is a new set."
  [columns entity seed terms out]
  ;; Slots are private scratch for one result. Missing values eliminate a
  ;; row, including when the output omits that column. False is a value.
  (let [[[table op k _ _ _ op2 k2] & more] columns
        values (js/Array. (inc (count columns)))
        readers (into-array (map (fn [[t op k _ default optional? op2 k2]]
                                   (let [read (storage/column-reader t)
                                         pred (cmp/predicates op)
                                         pred2 (cmp/predicates op2)]
                                     (cond
                                       optional? (fn [e] (let [x (read e)] (if (some? x) x default)))
                                       pred2 (fn [e] (let [x (read e)]
                                                       (when (and (some? x) (pred x k) (pred2 x k2)) x)))
                                       pred (fn [e] (let [x (read e)] (when (and (some? x) (pred x k)) x)))
                                       :else read)))
                                 more))
        slots (into {entity 0} (map-indexed (fn [i [_ _ _ v]] [v (inc i)]) columns))
        positions (mapv #(or (get slots %) (dec (.push values (seed %)))) terms)
        slot #(aget values %)
        emit (fn [out e v]
               (aset values 0 e)
               (aset values 1 v)
               (loop [i 0]
                 (if (== i (alength readers))
                   (conj! out (binding/pick slot positions))
                   (if-some [x ((aget readers i) e)]
                     (do (aset values (+ 2 i) x) (recur (inc i)))
                     out))))]
    (if out
      (storage/reduce-matches table op k op2 k2 emit out)
      (persistent! (storage/reduce-matches table op k op2 k2 emit (transient #{}))))))

(defn- fold-column
  "Aggregate one numeric column without building a binding. With E and V in
   the basis, each stored pair is one basis row. Without E the basis rows are
   the distinct values, and only min and max ignore how often a value repeats."
  [db entity scans tail {:keys [terms basis sums]}]
  (let [{:keys [source access] [e v] :terms} (first tail)
        table (get-in db [:tables source])
        pairs? (some #{e} basis)
        fits? (fn [term]
                (and (seq? term)
                     (case (first term)
                       (min max) (= v (second term))
                       (sum avg) (and pairs? (= v (second term)))
                       count pairs?
                       false)))]
    (when (and (= 1 (count tail)) (#{:int :long :double} (:type table))
               (every? fits? terms) (some #{v} basis) (not= e v)
               ;; Either access path means this step is the first to bind V,
               ;; so the pattern is not negated and V is no input. The
               ;; reader below returns one value for each selected ID.
               (if scans
                 (and (= e entity) (= access :entity)
                      (not (get-in db [:schema source :many?])))
                 (= access :scan)))
      (let [sum? (seq sums)
            acc #js [0 0 js/Infinity (- js/Infinity)]
            step (fn [acc _ x]
                   (project/finite x)
                   (aset acc 0 (inc (aget acc 0)))
                   (when sum? (aset acc 1 (project/add-number (aget acc 1) x)))
                   (aset acc 2 (min (aget acc 2) x))
                   (aset acc 3 (max (aget acc 3) x))
                   acc)]
        (cond
          scans (let [ids (matching-ids db scans)
                      read (storage/column-reader table)]
                  (dotimes [i (alength ids)]
                    (when-some [x (read (aget ids i))] (step acc nil x))))
          sum? (storage/reduce-matches table nil nil step acc)
          ;; A count, a least and a greatest need no call for each value.
          :else (some-> (storage/extremes! table acc) project/finite))
        (let [[n total low high] acc]
          (if (zero? n)
            #{}
            #{(mapv (fn [[op]]
                      (case op
                        count n min low max high
                        (project/rounded total (if (= 'sum op) 1 n))))
                    terms)}))))))

(declare scan-all)

(defn- element-limit
  "How many elements are worth a run each, or nil for any number. The runs
   replace one pass that reads the first pattern's column once and looks
   each value up among the elements, so the answer depends on what a run
   reads and on what it builds.

   A run that finds its element in a reverse index reads only the matches
   and is always worth it. A run that scans a column reads every row of
   it. On 20,000 rows where an element matches 10, with both ways timed in
   turn, the runs cost as much as the one pass at about 128 elements when
   a run only counts the matches in a numeric column and 46 in a string
   column, at about 20 when it builds rows from a numeric column, at about
   5 when it returns IDs alone, at 30 to 42 for rows or IDs from a string
   column, whose values the pass has to hash, and at 2 for a keyword
   column, which is slow to scan. Each limit is set under its point.

   A run that builds rows scans the first column and reads the others for
   the rows that match. A run that counts or returns IDs alone scans every
   column it tests, so its limit is shared among them. Such a run costs the
   same however many rows match, while the one pass builds a binding for
   each match, so the limit for a count is set high."
  [db {:keys [entity scans tail]} projection]
  (let [indexed? #(get-in db [:schema (first %) :index?])
        scanned (remove indexed? scans)
        counts? (and (:basis projection) (empty? tail))
        ids? (and (nil? (:basis projection)) (empty? tail) (= [entity] (:terms projection)))
        every-column? (or counts? ids?)]
    (when (and (seq scanned) (or every-column? (not (indexed? (first scans)))))
      (let [limit (case (get-in db [:schema (ffirst scanned) :type])
                    (:keyword :any) 2
                    :string (if counts? 64 32)
                    (cond counts? 64 ids? 4 :else 16))]
        (max 1 (quot limit (if every-column? (count scanned) 1)))))))

(defn- gather [out rows]
  (if out (reduce conj! out rows) rows))

(defn- each-element
  "Answer a query that starts with a collection once for each element,
   with the element in the seed, when ID scans can answer each run and
   the runs cost less than the one pass they replace. The plan says
   whether the answers unite as sets. The runs add their rows to one set."
  [db {:keys [seed steps projection] :as plan}]
  (let [{:keys [terms given]} (nth steps 0)
        rows (get given [])
        tail (subvec steps 1)
        seeded (fn [row] (into seed (map vector terms row)))]
    (when-some [prefix (when (seq rows) (membership-prefix db tail (seeded (first rows))))]
      (let [limit (element-limit db prefix projection)]
        (when (or (nil? limit) (<= (count rows) limit))
          (persistent!
           (reduce (fn [out row] (scan-all db (assoc plan :seed (seeded row) :steps tail) out))
                   (transient #{}) rows)))))))

(defn- scan-all
  "The rows of a plan, as a new set or added to the transient set `out`."
  [db {:keys [seed steps projection]} out]
  (let [{:keys [entity scans tail] :or {tail steps}} (membership-prefix db steps seed)
        terms (:terms projection)
        group (when (and (:basis projection) (seq tail)) (grouped-scan db seed entity tail terms))
        ;; With no tail, the columns still serve a row that shows an input.
        columns (when (and (nil? (:basis projection)) (or (seq tail) (not= [entity] terms)))
                  (projection-columns db steps seed))
        buckets (when (and scans (= 1 (count tail)) (:basis projection))
                  (disjoint-count db entity scans tail projection))
        folded (fold-column db entity scans tail projection)]
    (cond
      buckets (gather out buckets)
      folded (gather out folded)
      group
      (let [all (into (or scans []) (:scans group))
            table (get-in db [:tables (:source group)])
            counts (when (= 1 (count all))
                     (let [[a op k again] (first all)]
                       (when-not again
                         (storage/grouped-matches (get-in db [:tables a]) op k table))))]
        (gather out (histogram/batch (or counts (storage/selected-counts table (matching-ids db all))) terms)))

      (and scans (empty? tail)
           (or (= [entity] terms)
               ;; A count beside inputs: the inputs are the same for every member.
               (and (:basis projection)
                    (histogram/counts-only? (if (empty? seed) terms (remove #(contains? seed %) terms))
                                            entity))))
      (gather out (project-members db scans terms (some? (:basis projection)) seed))

      columns
      (project-columns columns (first (:terms (first steps))) seed terms out)

      scans
      ;; One binding for each ID. The first step reduces them as they are made.
      (let [ids (matching-ids db scans)]
        (gather out (run-tail db (eduction (map #(assoc seed entity (aget ids %))) (range (alength ids)))
                              tail projection)))

      ;; A filter attached to the first scan has already checked its guard.
      :else
      (gather out (run-tail db [seed] (if (:scan-filter (first steps))
                                        (cons (first steps) (subvec steps 2))
                                        steps)
                            projection)))))

(defn- scan-batch [db plan]
  (or (when (:each? plan) (each-element db plan))
      (scan-all db plan nil)))

(defn batch [db {:keys [histogram projection void? pulls shape ordered] :as plan}]
  (let [rows (cond
               void? #{}
               histogram (histogram/batch (storage/value-counts (get-in db [:tables histogram])) (:terms projection))
               :else (scan-batch db plan))]
    (cond
      ;; The rows are put in order and cut first, so only the entities of
      ;; the window are pulled, and a form shows the window. Every row is
      ;; held to the rule that a pulled variable holds entity IDs.
      ordered (let [_ (when pulls (pulled/check pulls rows))
                    rows (ordered/top ordered rows)
                    rows (if pulls (pulled/fill db pulls rows nil []) rows)]
                (if shape (shape/fresh shape rows true) rows))
      (nil? shape) (if pulls (pulled/fill db pulls rows) rows)
      pulls (pulled/shaped db pulls shape rows)
      :else (shape/fresh shape rows false))))
