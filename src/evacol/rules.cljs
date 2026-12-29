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

;; A chain of calls longer than the first ends in a stack overflow, and
;; rules of several definitions that call each other can come to millions
;; of clauses. Both are refused by name before either happens.
(def ^:private deepest 100)
(def ^:private most-calls 1000)

(defn call?
  "A clause that calls a rule: a list that begins with a name, or with $
   and a name."
  [clause]
  (and (seq? clause) (symbol? (first clause)) (not (contains? words (first clause)))))

(defn in-clause
  "Apply f to each variable of a pattern or of an expression. A variable
   stands in a position of a pattern, or as an argument or the output of
   an expression. A symbol inside a constant, such as the stored vector
   [?x 1], is data and is left alone. The clause keeps its metadata."
  [clause f]
  (let [term #(if (variable? %) (f %) %)
        head (first clause)]
    (with-meta
      (if (and (seq? head) (not= :view (first head)))
        ;; [(operator argument …) output]
        (into [(apply list (first head) (map term (rest head)))] (map term) (subvec clause 1))
        (mapv term clause))
      (meta clause))))

(defn- visible
  "The variables of a clause that the clauses beside it can see. Of an
   or-join those are the ones its vector lists."
  [clause]
  (cond
    (vector? clause) (let [head (first clause)]
                       (filter variable? (if (seq? head) (concat (rest head) (rest clause)) clause)))
    (and (seq? clause) (= 'or-join (first clause)))
    (filter variable? (tree-seq sequential? seq (second clause)))
    (call? clause) (filter variable? (rest clause))
    (seq? clause) (mapcat visible (rest clause))
    :else nil))

(defn- parse
  "The definitions of each name, as {name [{:head [?a …] :body [clause …]} …]}.
   Every head is checked here. A body is compiled, and so checked, when a
   query calls its rule."
  [rules]
  (when-not (and (sequential? rules) (every? sequential? rules))
    (fail "Rules are a vector of definitions, each [(name ?variable …) clause …]" rules))
  (reduce
   (fn [table definition]
     (let [[head & body] definition
           [rule & listed] (when (seq? head) head)
           ;; As in Datomic, a head can begin with a vector of the variables
           ;; that must arrive bound. Every clause here says what it needs,
           ;; so the two kinds are one list.
           bracket (when (vector? (first listed)) (first listed))
           params (if bracket (into bracket (rest listed)) (vec listed))]
       (when-not (and (symbol? rule) (not (variable? rule)) (seq listed) (seq body))
         (fail "A rule is [(name ?variable …) clause …], with at least one variable and one clause"
               definition))
       (when (or (contains? words rule) (contains? '#{$ % _ . ...} rule))
         (fail (str "A rule cannot be named " rule ", which a query reads as its own word") definition))
       (when (or (and bracket (empty? bracket)) (some vector? params))
         (fail (str "The head of rule " rule " can begin with a vector of the variables that arrive bound, "
                    "as in [(" rule " [?a ?b] ?c) …]. The vector comes first and holds at least one variable")
               definition))
       (when-not (and (every? variable? params) (apply distinct? params))
         (fail (str "The head of rule " rule " lists each of its variables once, and holds no constant. "
                    "A value is tested in the body, as in [(= ?x 1)], or given by the call")
               definition))
       (when-not (every? #(or (vector? %) (seq? %)) body)
         (fail (str "A clause of a rule is a vector or a list. Rule " rule " holds "
                    (pr-str (first (remove #(or (vector? %) (seq? %)) body))))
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

(defn- substitute
  "Apply f to each variable of a clause that the scope around it can see.
   Inside an or-join that is each variable its vector lists. Any other
   belongs to its branch, and takes g. A listed variable that f turns into
   a constant leaves the vector, which may then list nothing. A clause
   keeps the name of the rule it came from."
  [clause f g]
  (let [out (cond
              (vector? clause) (in-clause clause f)
              (and (seq? clause) (= 'or-join (first clause)) (vector? (second clause)))
              (let [[_ listed & branches] clause
                    seen (set (filter variable? listed))
                    inner #(if (contains? seen %) (f %) (g %))]
                (apply list 'or-join
                       ;; Anything else in the vector stays, for the compiler to refuse.
                       (into []
                             (comp (mapcat #(if (variable? %)
                                              (let [given (f %)] (when (variable? given) [given]))
                                              [%]))
                                   (distinct))
                             listed)
                       (map #(substitute % inner g) branches)))
              (seq? clause) (apply list (first clause) (map #(substitute % f g) (rest clause)))
              :else clause)]
    (if-some [m (meta clause)] (with-meta out m) out)))

(declare expand-all)

(defn- instantiate
  "The clauses that stand for one call. context says where the call is: at
   the :top of :where or of a branch of or-join, where a clause can bring
   variables of its own; in a branch of :or, where every branch has to
   bind the same variables; or inside :not, which holds one pattern."
  [{:keys [table ids calls] :as env} context stack clause]
  (let [[rule & args] (if (= '$ (first clause)) (rest clause) clause)
        definitions (get table rule)
        arity (count (:head (first definitions)))]
    (when-not (symbol? rule)
      (fail "After $ a call names its rule, as in ($ rule ?x)" clause))
    (when-not definitions
      (fail (str "No rule is named " rule ". The rules given are: " (str/join ", " (sort (keys table))))
            clause))
    (when-not (= arity (count args))
      (fail (str "Rule " rule " takes " arity (if (= 1 arity) " argument" " arguments")
                 ", and this call gives " (count args))
            clause))
    (when-some [odd (first (filter seq? args))]
      (fail (str "An argument of a call is a variable, a constant or _. " (pr-str odd)
                 " is a list, and a call does not evaluate one")
            clause))
    (when (some #{rule} stack)
      (fail (str "Rule " rule " calls itself, through "
                 (str/join " → " (conj (subvec stack (.indexOf stack rule)) rule))
                 ". A call is replaced by the clauses of its rule, so a rule cannot be recursive. "
                 "d/closure maintains every pair that a reference attribute reaches in one or more steps")
            clause))
    (when (<= deepest (count stack))
      (fail (str "The call to rule " rule " is more than " deepest " rules deep, under "
                 (str/join " → " (take 4 stack)) " → …. A chain of rules that long is not supported")
            clause))
    (when (< most-calls (vswap! calls inc))
      (fail (str "The rules of this query come to more than 1,000 calls once each call is replaced by "
                 "its clauses. A rule of several definitions that calls another multiplies the clauses. "
                 "The count ran out in rule " rule)
            clause))
    (let [shared (into [] (comp (filter variable?) (distinct)) args)
          several? (some? (next definitions))
          ;; A clause keeps the first rule that marks it, which is the one
          ;; whose body holds it.
          mark #(if (:rule (meta %)) % (vary-meta % assoc :rule rule))
          bodies
          (mapv (fn [{:keys [head body]}]
                  (let [id (vswap! ids inc)
                        own #(symbol (str (name %) "@r" id))
                        ;; An argument of _ leaves its variable to the rule.
                        given (into {} (remove #(= '_ (val %))) (zipmap head args))
                        body (expand-all env (if (= :or context) (if several? :top :or) :top)
                                         (conj stack rule) body)]
                    {:given given
                     :body body
                     :locals? (boolean (some #(not (contains? given %)) (mapcat visible body)))
                     :clauses (mapv #(mark (substitute % (fn [v] (if (contains? given v) (get given v) (own v)))
                                                       own))
                                    body)}))
                definitions)]
      (cond
        (= :not context)
        (let [[{:keys [given body]}] bodies
              pattern (first body)
              own? #(and (variable? %) (not (contains? given %)))]
          ;; not takes one pattern, so that is all a rule can give it.
          (when-not (and (not several?) (nil? (next body)) (vector? pattern)
                         (not (and (seq? (first pattern)) (not= :view (ffirst pattern)))))
            (fail (str "not takes one pattern, so a rule called inside it has one definition "
                       "whose body is one pattern, such as [(flagged ?e) [?e :flag true]]")
                  clause))
          ;; Inside not a variable has to be bound already, so one that is
          ;; the rule's own, or that the call left blank, is written _.
          (when-some [twice (first (filter #(next (filter #{%} pattern)) (filter own? pattern)))]
            (fail (str "A rule called inside not gives one pattern, in which a variable of its own or one "
                       "that the call leaves blank is written _. " twice " stands twice in "
                       (pr-str pattern) ", and _ cannot say that the two are the same")
                  clause))
          [(mark (with-meta (list 'not (mapv #(cond (own? %) '_ (variable? %) (get given %) :else %) pattern))
                   (meta pattern)))])

        (or several? (and (= :or context) (:locals? (first bodies))))
        [(mark (apply list 'or-join shared
                      (map (fn [{:keys [clauses]}]
                             (if (next clauses) (apply list 'and clauses) (first clauses)))
                           bodies)))]

        :else (:clauses (first bodies))))))

(defn- expand-all
  "Clauses with each call to a rule replaced, at any depth of or, or-join,
   and and not."
  [env context stack clauses]
  (let [branch (fn [context b]
                 (let [group? (and (seq? b) (= 'and (first b)))
                       clauses (expand-all env context stack (if group? (rest b) [b]))]
                   (cond
                     (empty? clauses) b
                     (next clauses) (apply list 'and clauses)
                     :else (first clauses))))]
    (into []
          (mapcat
           (fn [clause]
             (cond
               (not (seq? clause)) [clause]
               (call? clause) (instantiate env context stack clause)
               (= 'or (first clause)) [(apply list 'or (map #(branch :or %) (rest clause)))]
               (and (= 'or-join (first clause)) (next clause))
               [(apply list 'or-join (second clause) (map #(branch :top %) (drop 2 clause)))]
               (and (= 'not (first clause)) (= 2 (count clause)) (call? (second clause)))
               (instantiate env :not stack (second clause))
               :else [clause])))
          clauses)))

;; The checked definitions of a set of rules, kept for as long as the set
;; itself is, so that a query compiled again reads only the rules it calls.
(defonce ^:private tables (js/WeakMap.))

(defn kept?
  "True for rules that were read before. They were immutable as given."
  [rules]
  (.has tables rules))

(defn expand
  "The clauses of :where with each call to a rule replaced by the clauses
   of the rule. rules is the argument of %, already checked to be data.
   keep? says that it was immutable as given, so that what is read from it
   holds for the same object given again."
  [rules where keep?]
  (let [table (or (when keep? (.get tables rules))
                  (let [table (parse rules)]
                    (when keep? (.set tables rules table))
                    table))]
    (expand-all {:table table :ids (volatile! 0) :calls (volatile! 0)} :top [] where)))
