(ns evacol.rules
  "Datalog rules. A rule names a group of clauses, and a query calls it
   where it would write them. A plan knows nothing of rules: each call in
   :where is replaced by the clauses it stands for before anything is
   compiled, so a query with rules runs, and a view of it is maintained,
   as the query written out would be.

   A rule of one definition takes the place of its call. A rule of several
   becomes an or-join with a branch for each. A variable that the head does
   not list belongs to the rule: it takes a name that no reader produces
   and no other call shares. Since a call is replaced by clauses, a rule
   that reached itself would never end, and is refused."
  (:require [clojure.string :as str]))

(defn- fail [reason form]
  (throw (ex-info reason {:form form})))

(defn- variable? [x]
  (and (symbol? x) (str/starts-with? (name x) "?")))

(def ^:private words '#{and or or-join not not-join})

(defn- call?
  "A clause that calls a rule: a list that begins with a name, or with $
   and a name."
  [clause]
  (and (seq? clause) (symbol? (first clause)) (not (contains? words (first clause)))))

(defn- visible
  "The variables of a clause that the clauses beside it can see. Of an
   or-join those are the ones its vector lists."
  [clause]
  (cond
    (vector? clause) (let [head (first clause)]
                       ;; A pattern, or [(operator argument …) output].
                       (filter variable? (if (seq? head) (concat (rest head) (rest clause)) clause)))
    (and (seq? clause) (= 'or-join (first clause)))
    (filter variable? (tree-seq sequential? seq (second clause)))
    (call? clause) (filter variable? (rest clause))
    (seq? clause) (mapcat visible (rest clause))
    :else nil))

(defn- parse
  "The definitions of each name, as {name [{:head [?a …] :body [clause …]} …]}."
  [rules]
  (when-not (and (sequential? rules) (every? sequential? rules))
    (fail "Rules are a vector of definitions, each [(name ?variable …) clause …]" rules))
  (reduce
   (fn [table definition]
     (let [[head & body] definition
           [rule & params] (when (seq? head) head)
           ;; DataScript lists the variables that must arrive bound in a
           ;; vector of their own. Every clause here says what it needs, so
           ;; the two kinds are one list.
           params (into [] (mapcat #(if (vector? %) % [%])) params)]
       (when-not (and (symbol? rule) (not (variable? rule)) (seq params) (seq body))
         (fail "A rule is [(name ?variable …) clause …], with at least one variable and one clause"
               definition))
       (when (or (contains? words rule) (contains? '#{$ % _ . ...} rule))
         (fail (str "A rule cannot be named " rule ", which a query reads as its own word") definition))
       (when-not (and (every? variable? params) (apply distinct? params))
         (fail (str "The head of rule " rule " lists each of its variables once, and holds no constant. "
                    "A value is tested in the body, as in [(= ?x 1)], or given by the call")
               definition))
       (when-some [unused (seq (remove (set (mapcat visible body)) params))]
         (fail (str "Rule " rule " lists " (str/join ", " unused) " in its head, and no clause of its body "
                    "uses it")
               definition))
       (when-some [other (first (get table rule))]
         (when-not (= (count params) (count (:head other)))
           (fail (str "Rule " rule " is defined with " (count (:head other)) " and with " (count params)
                      " arguments. Every definition of a rule takes the same number")
                 definition)))
       (update table rule (fnil conj []) {:head params :body (vec body)})))
   {} rules))

(defn- with-unit
  "An or-join lists at least one variable, and one whose branches share
   none with the clauses around it has none to list. Each branch then
   binds a variable of its own making to the same value, and the or-join
   lists that."
  [unit branches]
  (apply list 'or-join [unit]
         (map (fn [branch]
                (concat (if (and (seq? branch) (= 'and (first branch))) branch (list 'and branch))
                        [[(list '+ 0 0) unit]]))
              branches)))

(defn- substitute
  "Apply f to each variable of a clause that the scope around it can see.
   Inside an or-join that is each variable its vector lists. Any other
   belongs to its branch, and takes g. A listed variable that f turns into
   a constant leaves the vector."
  [clause f g]
  (let [term #(if (variable? %) (f %) %)]
    (cond
      (vector? clause)
      (let [head (first clause)]
        (if (and (seq? head) (not= :view (first head)))
          ;; [(operator argument …) output]
          (into [(apply list (first head) (map term (rest head)))] (map term) (subvec clause 1))
          (mapv term clause)))
      (and (seq? clause) (= 'or-join (first clause)) (vector? (second clause)))
      (let [[_ listed & branches] clause
            seen (set (filter variable? listed))
            inner #(if (contains? seen %) (f %) (g %))
            ;; Anything else in the vector stays, for the compiler to refuse.
            kept (into []
                       (comp (mapcat #(if (variable? %)
                                        (let [given (f %)] (when (variable? given) [given]))
                                        [%]))
                             (distinct))
                       listed)
            branches (map #(substitute % inner g) branches)]
        (if (and (empty? kept) (seq listed))
          (with-unit (g (symbol "?unit@")) branches)
          (apply list 'or-join kept branches)))
      (seq? clause) (apply list (first clause) (map #(substitute % f g) (rest clause)))
      :else clause)))

(declare expand-all)

(defn- instantiate
  "The clauses that stand for one call. context says where the call is: at
   the :top of :where or of a branch of or-join, where a clause can bring
   variables of its own, or in a branch of :or, where every branch has to
   bind the same variables."
  [{:keys [table ids] :as env} context stack clause]
  (let [[rule & args] (if (= '$ (first clause)) (rest clause) clause)
        definitions (get table rule)
        arity (count (:head (first definitions)))]
    (when-not definitions
      (fail (str "No rule is named " rule ". The rules given are: " (str/join ", " (sort (keys table))))
            clause))
    (when-not (= arity (count args))
      (fail (str "Rule " rule " takes " arity (if (= 1 arity) " argument" " arguments")
                 ", and this call gives " (count args))
            clause))
    (when (some #{rule} stack)
      (fail (str "Rule " rule " calls itself, through "
                 (str/join " → " (conj (subvec stack (.indexOf stack rule)) rule))
                 ". A call is replaced by the clauses of its rule, so a rule cannot be recursive. "
                 "d/closure maintains every pair that a reference attribute reaches in one or more steps")
            clause))
    (let [shared (into [] (comp (filter variable?) (distinct)) args)
          several? (some? (next definitions))
          bodies
          (mapv (fn [{:keys [head body]}]
                  (let [id (vswap! ids inc)
                        own #(symbol (str (name %) "@r" id))
                        ;; An argument of _ leaves its variable to the rule.
                        given (into {} (remove #(= '_ (val %))) (zipmap head args))
                        body (expand-all env (if several? :top context) (conj stack rule) body)]
                    {:locals? (boolean (some #(not (contains? given %)) (mapcat visible body)))
                     :clauses (mapv #(substitute % (fn [v] (if (contains? given v) (get given v) (own v))) own)
                                    body)}))
                definitions)
          wrap? (or several? (and (= :or context) (:locals? (first bodies))))
          branches (map (fn [{:keys [clauses]}]
                          (if (next clauses) (apply list 'and clauses) (first clauses)))
                        bodies)
          mark #(with-meta % {:rule rule})]
      (cond
        (not wrap?) (mapv mark (:clauses (first bodies)))
        ;; A call that gives only constants shares no variable.
        (empty? shared) [(mark (with-unit (symbol (str "?unit@r" (vswap! ids inc))) branches))]
        :else [(mark (apply list 'or-join shared branches))]))))

(defn- expand-all
  "Clauses with each call to a rule replaced, at any depth of or, or-join,
   and and not."
  [env context stack clauses]
  (let [;; A clause made of others says which rule gave it a clause, so
        ;; that a clause that does not compile can name the rule.
        from (fn [form parts] (with-meta form (some #(when (:rule (meta %)) (meta %)) parts)))
        branch (fn [context b]
                 (let [group? (and (seq? b) (= 'and (first b)))
                       clauses (expand-all env context stack (if group? (rest b) [b]))]
                   (cond
                     (empty? clauses) b
                     (next clauses) (from (apply list 'and clauses) clauses)
                     :else (first clauses))))
        join (fn [head branches] (from (apply list (concat head branches)) branches))]
    (into []
          (mapcat
           (fn [clause]
             (cond
               (not (seq? clause)) [clause]
               (call? clause) (instantiate env context stack clause)
               (= 'or (first clause)) [(join ['or] (mapv #(branch :or %) (rest clause)))]
               (and (= 'or-join (first clause)) (next clause))
               [(join ['or-join (second clause)] (mapv #(branch :top %) (drop 2 clause)))]
               (and (= 'not (first clause)) (= 2 (count clause)) (call? (second clause)))
               (let [[inner & more] (instantiate env :top stack (second clause))]
                 ;; not takes one pattern, so that is all a rule can give it.
                 (when-not (and (nil? more) (vector? inner)
                                (not (and (seq? (first inner)) (not= :view (ffirst inner)))))
                   (fail (str "not takes one pattern, so a rule called inside it has one definition "
                              "whose body is one pattern, such as [(flagged ?e) [?e :flag true]]")
                         clause))
                 [(with-meta (list 'not inner) (meta inner))])
               :else [clause])))
          clauses)))

(defn expand
  "The clauses of :where with each call to a rule replaced by the clauses
   of the rule. rules is the argument of %, already checked to be data."
  [rules where]
  (expand-all {:table (parse rules) :ids (volatile! 0)} :top [] where))
