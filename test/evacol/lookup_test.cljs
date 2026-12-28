(ns evacol.lookup-test
  "Naming an entity by a value: a lookup ref on a unique attribute, and a
   map or temporary ID that an upsert attribute resolves to an entity."
  (:require [cljs.test :refer-macros [deftest is]]
            [evacol.core :as d]))

(def ^:private schema
  {:name {:type :string}
   :email {:type :string :unique? true :upsert? true}
   :badge {:type :int :unique? true}
   :alias {:type :keyword :unique? true :upsert? true :many? true}
   :score {:type :int}
   :skill {:type :keyword :many? true}
   :manager {:type :ref}
   :members {:type :ref :many? true}
   :desk {:type :ref :unique? true :upsert? true}})

(defn- staff []
  (d/db-with (d/empty-db schema)
             [{:db/id 101 :name "Maya" :email "maya@x.com" :badge 1 :alias [:m :boss] :skill [:sql]}
              {:db/id 102 :name "Bob" :email "bob@x.com" :badge 2 :manager 101 :skill [:go]}]))

(defn- message [f]
  (try (f) nil (catch :default error (ex-message error))))

(defn- data [f]
  (try (f) nil (catch :default error (ex-data error))))

(defn- facts
  "Every stored fact, as a set of [entity attribute value]."
  [db]
  (into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms db a)))) (keys schema)))

(defn- added
  "The facts that tx adds to db and the ones it takes away."
  [db tx]
  (let [before (facts db)
        after (facts (d/db-with db tx))]
    [(set (remove before after)) (set (remove after before))]))

(defn- next-id
  "The ID that the next new entity of db gets."
  [db]
  (ffirst (keys (get-in (d/with db [{:name "probe"}]) [:changes :name]))))

(deftest an-upsert-attribute-is-declared-in-the-schema
  (is (= "An upsert attribute must be unique"
         (message #(d/empty-db {:email {:type :string :upsert? true}}))))
  (is (= "Invalid attribute specification"
         (message #(d/empty-db {:email {:type :string :unique? true :upsert? 1}}))))
  (is (= "A derived attribute cannot upsert"
         (message #(d/derive (staff) :twin {:type :string :unique? true :upsert? true}
                             '[:find ?e ?v :where [?e :email ?v]]))))
  ;; The setting is part of the schema, so a snapshot keeps it.
  (let [db (staff)
        back (d/restore (d/snapshot db))]
    (is (true? (get-in (d/snapshot db) [:schema :email :upsert?])))
    (is (= (facts db) (facts back)))
    (is (= {-1 102} (:tempids (d/with back [{:db/id -1 :email "bob@x.com"}]))))))

(deftest entid-names-an-entity
  (let [db (staff)]
    (is (= 102 (d/entid db 102)))
    (is (= 999 (d/entid db 999)))
    (is (= 102 (d/entid db [:email "bob@x.com"])))
    (is (= 101 (d/entid db [:badge 1])))
    (is (= 101 (d/entid db [:alias :boss])))
    (is (nil? (d/entid db [:email "nobody@x.com"])))
    (is (= "Entity IDs must be positive uint32 integers" (message #(d/entid db -1))))
    (is (= "Entity IDs must be positive uint32 integers" (message #(d/entid db "102"))))
    (is (= "A lookup ref needs a unique attribute" (message #(d/entid db [:name "Bob"]))))
    (is (= "Unknown attribute" (message #(d/entid db [:nope "Bob"]))))
    (is (= "A lookup ref is a vector of an attribute and a value"
           (message #(d/entid db [:email "bob@x.com" 1]))))
    (is (= "A lookup ref is a vector of an attribute and a value" (message #(d/entid db [:email]))))
    (is (= "Value does not match the attribute type" (message #(d/entid db [:email 5]))))
    (is (= "Value does not match the attribute type" (message #(d/entid db [:email nil]))))
    ;; A derived attribute can be unique, and is then a way to name an entity.
    (let [derived (d/derive db :handle {:type :string :unique? true}
                            '[:find ?e ?v :where [?e :name ?v]])]
      (is (= 102 (d/entid derived [:handle "Bob"]))))))

(deftest pull-takes-a-lookup-ref
  (let [db (staff)]
    (is (= {:db/id 102 :name "Bob"} (d/pull db [:name] [:email "bob@x.com"])))
    (is (= {:db/id 102 :name "Bob" :manager {:db/id 101 :name "Maya"}}
           (d/pull db [:name {:manager [:name]}] [:email "bob@x.com"])))
    (is (= (d/pull db '[*] 101) (d/pull db '[*] [:badge 1])))
    (is (nil? (d/pull db [:name] [:email "nobody@x.com"])))
    (is (nil? (d/pull db '[*] [:email "nobody@x.com"])))
    (is (nil? (d/pull db [:name {:manager [:name]}] [:email "nobody@x.com"])))
    ;; The pattern is checked even when the lookup ref names no entity.
    (is (= (message #(d/pull db [:nope] 999)) (message #(d/pull db [:nope] [:email "nobody@x.com"]))))
    (is (some? (message #(d/pull db [:nope] [:email "nobody@x.com"]))))
    (is (= "Pull expects an attribute vector" (message #(d/pull db :name [:email "nobody@x.com"]))))
    (is (= "A lookup ref needs a unique attribute" (message #(d/pull db [:name] [:name "Bob"]))))
    ;; A batch mixes IDs and lookup refs and keeps the caller's order.
    (is (= [{:db/id 102 :name "Bob"} nil {:db/id 101 :name "Maya"} nil {:db/id 102 :name "Bob"}]
           (d/pull-many db [:name] [[:email "bob@x.com"] [:email "nobody@x.com"] 101 999 [:badge 2]])))
    (is (= [nil] (d/pull-many db [:name] [[:email "nobody@x.com"]])))
    (is (= [(d/pull db '[*] 102)] (d/pull-many db '[*] [[:email "bob@x.com"]])))
    (is (= [{:db/id 102 :manager {:db/id 101 :name "Maya"}} nil]
           (d/pull-many db [{:manager [:name]}] [[:badge 2] [:badge 9]])))
    (is (= "Entity IDs must be positive uint32 integers"
           (message #(d/pull-many db [:name] [[:badge 2] nil]))))
    (is (= "Entity IDs must be positive uint32 integers"
           (message #(d/pull-many db [:name] [[:badge 2] "x"]))))))

(deftest a-lookup-ref-names-the-entity-of-an-operation
  (let [db (staff)
        bob [:email "bob@x.com"]]
    (is (= [#{[102 :score 7]} #{}] (added db [{:db/id bob :score 7}])))
    (is (= [#{[102 :score 7]} #{}] (added db [[:db/add bob :score 7]])))
    (is (= [#{[102 :name "Rob"]} #{[102 :name "Bob"]}] (added db [[:db/add [:badge 2] :name "Rob"]])))
    (is (= [#{} #{[102 :skill :go]}] (added db [[:db/retract bob :skill :go]])))
    (is (= [#{} #{[102 :skill :go]}] (added db [[:db/retract bob :skill]])))
    (is (= [#{} #{[102 :name "Bob"] [102 :email "bob@x.com"] [102 :badge 2] [102 :manager 101]
                  [102 :skill :go]}]
           (added db [[:db/retractEntity bob]])))
    ;; A lookup ref can change the very value that named the entity.
    (is (= [#{[102 :email "rob@x.com"]} #{[102 :email "bob@x.com"]}]
           (added db [{:db/id bob :email "rob@x.com"}])))
    ;; No temporary ID is involved.
    (is (= {} (:tempids (d/with db [{:db/id bob :score 7}]))))
    ;; A lookup ref leaves the allocation mark alone.
    (is (= 103 (next-id (d/db-with db [{:db/id bob :score 7}]))))))

(deftest a-lookup-ref-that-names-no-entity
  (let [db (staff)
        nobody [:email "nobody@x.com"]
        no "A lookup ref names no entity"]
    ;; An addition needs its entity.
    (is (= no (message #(d/with db [{:db/id nobody :score 7}]))))
    (is (= no (message #(d/with db [[:db/add nobody :score 7]]))))
    (is (= {:lookup nobody} (data #(d/with db [[:db/add nobody :score 7]]))))
    (is (= no (message #(d/with db [[:db/add 102 :manager nobody]]))))
    (is (= no (message #(d/with db [{:db/id 102 :members [101 nobody]}]))))
    (is (= no (message #(d/with db [[:db/retract 102 :manager nobody]]))))
    ;; A retraction of an entity that is not there changes nothing, as it
    ;; does with an ID that no entity has.
    (is (identical? db (:db-after (d/with db [[:db/retract nobody :skill :go]]))))
    (is (identical? db (:db-after (d/with db [[:db/retract nobody :skill]]))))
    (is (identical? db (:db-after (d/with db [[:db/retractEntity nobody]]))))
    ;; The attribute of such a retraction is still checked.
    (is (= "Unknown attribute" (message #(d/with db [[:db/retract nobody :nope 1]]))))
    (is (= "Unknown attribute" (message #(d/with db [[:db/retract nobody :nope]]))))
    ;; A malformed lookup ref is an error wherever it stands.
    (doseq [tx [[[:db/retractEntity [:name "Bob"]]]
                [[:db/add [:name "Bob"] :score 1]]
                [{:db/id [:name "Bob"] :score 1}]
                [[:db/add 102 :manager [:name "Maya"]]]]]
      (is (= "A lookup ref needs a unique attribute" (message #(d/with db tx))) (pr-str tx)))
    (is (= "A lookup ref is a vector of an attribute and a value"
           (message #(d/with db [[:db/add [:email] :score 1]]))))
    (is (= "Value does not match the attribute type"
           (message #(d/with db [[:db/add [:email 5] :score 1]]))))
    (is (= "Entity IDs must be positive uint32 integers"
           (message #(d/with db [[:db/add '(:email "bob@x.com") :score 1]]))))))

(deftest a-lookup-ref-is-a-reference-value
  (let [db (staff)
        maya [:email "maya@x.com"]
        bob [:email "bob@x.com"]]
    (is (= [#{[101 :manager 102]} #{}] (added db [[:db/add 101 :manager bob]])))
    (is (= [#{[101 :manager 102]} #{}] (added db [{:db/id 101 :manager bob}])))
    (is (= [#{[103 :name "Nora"] [103 :manager 101]} #{}] (added db [{:name "Nora" :manager maya}])))
    ;; Under a many-valued reference, a collection of lookup refs and IDs.
    (is (= [#{[101 :members 102] [101 :members 101]} #{}]
           (added db [{:db/id 101 :members [bob 101]}])))
    (is (= [#{[101 :members 102]} #{}] (added db [{:db/id 101 :members #{bob}}])))
    ;; One lookup ref is one reference, not a collection of two.
    (is (= [#{[101 :members 102]} #{}] (added db [{:db/id 101 :members bob}])))
    (is (= [#{[101 :members 102]} #{}] (added db [[:db/add 101 :members bob]])))
    ;; A retraction names the reference to take away.
    (is (= [#{} #{[102 :manager 101]}] (added db [[:db/retract 102 :manager maya]])))
    (is (= [#{} #{}] (added db [[:db/retract 102 :manager bob]])))
    ;; Under any other type a vector is a value, or a mismatch.
    (is (= "Value does not match the attribute type"
           (message #(d/with db [[:db/add 101 :name bob]]))))
    ;; A lookup ref as a reference raises nothing: its entity exists.
    (is (= 103 (next-id (d/db-with db [[:db/add 101 :manager bob]]))))))

(deftest a-lookup-ref-sees-the-transaction-so-far
  (let [db (staff)]
    ;; An entity added earlier in the transaction, under an explicit ID.
    (is (= [#{[300 :email "new@x.com"] [300 :score 1]} #{}]
           (added db [{:db/id 300 :email "new@x.com"} [:db/add [:email "new@x.com"] :score 1]])))
    ;; One added under a temporary ID, or by a map with no ID.
    (let [report (d/with db [{:db/id -1 :email "new@x.com"}
                             [:db/add [:email "new@x.com"] :score 1]
                             {:db/id 101 :manager [:email "new@x.com"]}])]
      (is (= {-1 103} (:tempids report)))
      (is (= {:db/id 103 :email "new@x.com" :score 1} (d/pull (:db-after report) '[*] 103)))
      (is (= 103 (:manager (d/pull (:db-after report) [:manager] 101)))))
    (is (= [#{[103 :badge 9] [103 :score 1]} #{}]
           (added db [{:badge 9} {:db/id [:badge 9] :score 1}])))
    ;; A value that an earlier operation took away names nobody.
    (is (= "A lookup ref names no entity"
           (message #(d/with db [[:db/retract 102 :email "bob@x.com"]
                                 [:db/add [:email "bob@x.com"] :score 1]]))))
    (is (= "A lookup ref names no entity"
           (message #(d/with db [[:db/add 102 :email "rob@x.com"]
                                 [:db/add [:email "bob@x.com"] :score 1]]))))
    (is (= "A lookup ref names no entity"
           (message #(d/with db [[:db/retractEntity 102]
                                 [:db/add [:email "bob@x.com"] :score 1]]))))
    ;; The new value names the entity from then on.
    (is (= [#{[102 :email "rob@x.com"] [102 :score 1]} #{[102 :email "bob@x.com"]}]
           (added db [[:db/add 102 :email "rob@x.com"] [:db/add [:email "rob@x.com"] :score 1]])))
    ;; A value that moves from one entity to another within the transaction.
    (is (= [#{[101 :badge 2] [101 :score 5]} #{[102 :badge 2] [101 :badge 1]}]
           (added db [[:db/retract 102 :badge 2] [:db/add 101 :badge 2] [:db/add [:badge 2] :score 5]])))
    ;; A retraction through a lookup ref that names a new entity. What is
    ;; left of the entity must still be a fact.
    (is (= [#{[103 :email "new@x.com"]} #{}]
           (added db [{:db/id -1 :email "new@x.com" :score 4 :skill [:go :sql]}
                      [:db/retract [:email "new@x.com"] :score 4]
                      [:db/retract [:email "new@x.com"] :skill]])))
    (is (= "A new entity needs at least one fact"
           (message #(d/with db [{:db/id -1 :email "new@x.com"} [:db/retractEntity [:email "new@x.com"]]]))))
    ;; Retracting a new entity takes the references to it along.
    (is (= "A new entity needs at least one fact"
           (message #(d/with db [{:db/id -1 :email "new@x.com"} [:db/add 101 :manager -1]
                                 [:db/retractEntity [:email "new@x.com"]]]))))))

(deftest lookup-refs-load-into-an-empty-database
  ;; The loader hands a batch with a lookup ref to the ordered editor.
  (let [tx [{:db/id 5 :name "Maya" :email "maya@x.com"}
            {:db/id 6 :name "Bob" :manager [:email "maya@x.com"]}
            [:db/add [:email "maya@x.com"] :score 9]
            {:name "Nora" :members [[:email "maya@x.com"] 6]}]
        loaded (d/db-with (d/empty-db schema) tx)
        edited (:db-after (d/with (d/empty-db schema) tx))]
    (is (= #{[5 :name "Maya"] [5 :email "maya@x.com"] [5 :score 9] [6 :name "Bob"] [6 :manager 5]
             [7 :name "Nora"] [7 :members 5] [7 :members 6]}
           (facts loaded) (facts edited)))
    (is (= 8 (next-id loaded) (next-id edited)))
    (is (= "A lookup ref names no entity"
           (message #(d/db-with (d/empty-db schema) [{:db/id [:email "maya@x.com"] :score 9}]))))))

(deftest a-map-with-an-upsert-value-updates-its-entity
  (let [db (staff)]
    ;; No ID: the map is about Bob, because Bob holds the email.
    (let [report (d/with db [{:email "bob@x.com" :name "Rob" :score 3 :skill [:sql]}])]
      (is (= {} (:tempids report)))
      (is (= {:db/id 102 :name "Rob" :email "bob@x.com" :badge 2 :manager 101 :score 3
              :skill #{:go :sql}}
             (d/pull (:db-after report) '[*] 102)))
      (is (= {[102 "Bob"] -1 [102 "Rob"] 1} (get-in report [:changes :name])))
      (is (= 103 (next-id (:db-after report)))))
    ;; A temporary ID is reported with the ID of the entity it turned out to be.
    (let [report (d/with db [{:db/id -1 :email "bob@x.com" :score 3}])]
      (is (= {-1 102} (:tempids report)))
      (is (= {[102 3] 1} (get-in report [:changes :score])))
      (is (= 103 (next-id (:db-after report)))))
    ;; A map that says nothing new changes nothing, and finds the entity.
    (let [report (d/with db [{:db/id -1 :email "bob@x.com"}])]
      (is (= {-1 102} (:tempids report)))
      (is (identical? db (:db-after report))))
    ;; A value that nobody holds makes a new entity, as before.
    (let [report (d/with db [{:db/id -1 :email "nora@x.com" :name "Nora"}])]
      (is (= {-1 103} (:tempids report)))
      (is (= {:db/id 103 :name "Nora" :email "nora@x.com"} (d/pull (:db-after report) '[*] 103))))
    ;; Any value of a many-valued upsert attribute names the entity, and
    ;; the other values are added to it.
    (is (= [#{[101 :alias :chief] [101 :score 1]} #{}]
           (added db [{:alias [:boss :chief] :score 1}])))
    ;; A unique attribute that does not upsert still refuses a second holder.
    (is (= "Unique value already in use" (message #(d/with db [{:badge 2 :name "Twin"}]))))
    (is (= "Unique value already in use" (message #(d/with db [{:db/id -1 :badge 2}]))))
    ;; An explicit ID is not open to an upsert.
    (is (= "Unique value already in use" (message #(d/with db [{:db/id 101 :email "bob@x.com"}]))))
    (is (= "Unique value already in use" (message #(d/with db [{:db/id 900 :email "bob@x.com"}]))))
    (is (= "Unique value already in use" (message #(d/with db [[:db/add 101 :email "bob@x.com"]]))))))

(deftest a-temporary-id-upserts-through-db-add
  (let [db (staff)]
    (doseq [tx [[[:db/add -1 :email "bob@x.com"] [:db/add -1 :score 3]]
                ;; The fact that names the entity comes last, so the facts
                ;; before it were staged for a new entity.
                [[:db/add -1 :score 3] [:db/add -1 :email "bob@x.com"]]
                [{:db/id -1 :score 3} {:db/id -1 :email "bob@x.com"}]
                [{:db/id -1 :score 3} [:db/add -1 :email "bob@x.com"]]]]
      (let [report (d/with db tx)]
        (is (= {-1 102} (:tempids report)) (pr-str tx))
        (is (= {:score {[102 3] 1}} (:changes report)) (pr-str tx))
        (is (= 103 (next-id (:db-after report))) (pr-str tx))))
    ;; Operations keep their order when the entity is found late: the name
    ;; written last wins, whichever way the entity was named.
    (is (= "B" (:name (d/pull (d/db-with db [[:db/add -1 :name "A"] [:db/add 102 :name "B"]
                                              [:db/add -1 :email "bob@x.com"]])
                              [:name] 102))))
    (is (= "A" (:name (d/pull (d/db-with db [[:db/add 102 :name "B"] [:db/add -1 :name "A"]
                                              [:db/add -1 :email "bob@x.com"]])
                              [:name] 102))))
    ;; Many-valued facts staged before the entity was found add to its own.
    (is (= #{:go :sql :rust}
           (:skill (d/pull (d/db-with db [[:db/add -1 :skill :sql] [:db/add -1 :skill :rust]
                                           [:db/add -1 :email "bob@x.com"]])
                           [:skill] 102))))
    ;; The email is replaced first, so the old one names nobody by then.
    (is (= [#{[102 :email "rob@x.com"]} #{[102 :email "bob@x.com"]}]
           (added db [[:db/add -1 :email "bob@x.com"] [:db/add -1 :email "rob@x.com"]])))))

(deftest references-follow-an-upserted-temporary-id
  (let [db (staff)]
    (doseq [tx [;; The reference comes after the map that finds the entity.
                [{:db/id -1 :email "bob@x.com"} {:db/id -2 :name "Nora" :manager -1 :members [-1 101]}]
                ;; The reference comes first, to a temporary ID with no facts yet.
                [{:db/id -2 :name "Nora" :manager -1 :members [-1 101]} {:db/id -1 :email "bob@x.com"}]
                [{:db/id -2 :name "Nora" :manager -1 :members [-1 101]} [:db/add -1 :email "bob@x.com"]]]]
      (let [report (d/with db tx)]
        (is (= {-1 102 -2 103} (:tempids report)) (pr-str tx))
        (is (= {:db/id 103 :name "Nora" :manager 102 :members #{101 102}}
               (d/pull (:db-after report) '[*] 103))
            (pr-str tx))
        (is (= 104 (next-id (:db-after report))) (pr-str tx))))
    ;; An entity that refers to itself through its temporary ID.
    (is (= [#{[102 :manager 102]} #{[102 :manager 101]}]
           (added db [{:db/id -1 :email "bob@x.com" :manager -1}])))
    ;; References to it from a new entity that is retracted along the way.
    (is (= [#{[101 :members 102]} #{}]
           (added db [[:db/add 101 :members -1] [:db/retractEntity 900] {:db/id -1 :email "bob@x.com"}])))
    ;; The referring entity is retracted after the reference was written.
    (is (= [#{} #{[101 :name "Maya"] [101 :email "maya@x.com"] [101 :badge 1] [101 :alias :m]
                  [101 :alias :boss] [101 :skill :sql] [102 :manager 101]}]
           (added db [[:db/add 101 :manager -1] [:db/retractEntity 101] {:db/id -1 :email "bob@x.com"}])))
    ;; The entity is retracted and then named again by its old value, which
    ;; nobody holds any more: the map is a new entity.
    (let [report (d/with db [[:db/add 101 :manager -1] [:db/retractEntity 102]
                             {:db/id -1 :email "bob@x.com"}])]
      (is (= {-1 103} (:tempids report)))
      (is (= {:db/id 101 :manager 103} (d/pull (:db-after report) [:manager] 101)))
      (is (nil? (d/pull (:db-after report) '[*] 102))))))

(deftest new-maps-with-one-upsert-value-are-one-entity
  (let [db (staff)]
    (doseq [tx [[{:email "nora@x.com" :name "Nora"} {:email "nora@x.com" :score 5}]
                [{:db/id -1 :email "nora@x.com" :name "Nora"} {:db/id -2 :email "nora@x.com" :score 5}]
                [{:email "nora@x.com" :name "Nora"} {:db/id -2 :email "nora@x.com" :score 5}]
                [{:db/id -1 :email "nora@x.com" :name "Nora"} [:db/add -2 :email "nora@x.com"]
                 [:db/add -2 :score 5]]
                ;; The second name already has a fact of its own.
                [{:db/id -1 :email "nora@x.com" :name "Nora"} [:db/add -2 :score 5]
                 [:db/add -2 :email "nora@x.com"]]
                [[:db/add -2 :score 5] {:email "nora@x.com" :name "Nora"} [:db/add -2 :email "nora@x.com"]]]]
      (let [report (d/with db tx)
            ids (set (vals (:tempids report)))]
        (is (= #{[103 :email "nora@x.com"] [103 :name "Nora"] [103 :score 5]}
               (first (added db tx)))
            (pr-str tx))
        (is (contains? #{#{} #{103}} ids) (pr-str tx))
        (is (= 104 (next-id (:db-after report))) (pr-str tx))))
    ;; The later map wins a single-valued attribute.
    (is (= "Second" (:name (d/pull (d/db-with db [{:email "nora@x.com" :name "First"}
                                                    {:email "nora@x.com" :name "Second"}])
                                   [:name] 103))))
    ;; A new entity under an explicit ID is found the same way.
    (let [report (d/with db [{:db/id 300 :email "nora@x.com"} {:db/id -1 :email "nora@x.com" :score 5}])]
      (is (= {-1 300} (:tempids report)))
      (is (= 301 (next-id (:db-after report)))))
    ;; A name that joined a new entity goes along when the name that
    ;; created the entity turns out to be Bob.
    (let [report (d/with db [[:db/add -1 :name "A"] {:db/id -2 :alias [:q]} [:db/add -1 :alias :q]
                             [:db/add -2 :email "bob@x.com"] {:db/id -3 :alias [:q] :score 8}])]
      (is (= {-1 102 -2 102 -3 102} (:tempids report)))
      (is (= {:db/id 102 :name "A" :alias #{:q} :score 8}
             (d/pull (:db-after report) [:name :alias :score] 102)))
      (is (= 103 (next-id (:db-after report)))))
    ;; It cannot itself turn out to be Bob, because it has an entity already.
    (is (= "Upsert values name two entities"
           (message #(d/with db [[:db/add -1 :name "A"] {:db/id -2 :alias [:q]} [:db/add -1 :alias :q]
                                 [:db/add -1 :email "bob@x.com"]]))))
    ;; References to two names that turn out to be one entity.
    (let [report (d/with db [{:db/id 101 :members [-1 -2]} {:db/id -1 :email "nora@x.com"}
                             {:db/id -2 :email "nora@x.com" :name "Nora"}])]
      (is (= {-1 103 -2 103} (:tempids report)))
      (is (= #{103} (:members (d/pull (:db-after report) [:members] 101)))))))

(deftest upsert-values-that-name-two-entities
  (let [db (staff)
        two "Upsert values name two entities"]
    ;; Two upsert attributes of one map.
    (is (= two (message #(d/with db [{:email "bob@x.com" :alias [:boss]}]))))
    (is (= #{101 102} (set (:ids (data #(d/with db [{:email "bob@x.com" :alias [:boss]}]))))))
    ;; Two values of one many-valued upsert attribute.
    (let [db (d/db-with db [[:db/add 102 :alias :b]])]
      (is (= two (message #(d/with db [{:alias [:boss :b]}]))))
      (is (= 101 (d/entid db [:alias :boss]))))
    ;; One temporary ID in two maps, or in two operations.
    (is (= two (message #(d/with db [{:db/id -1 :email "bob@x.com"} {:db/id -1 :email "maya@x.com"}]))))
    (is (= two (message #(d/with db [[:db/add -1 :email "bob@x.com"] [:db/add -1 :alias :boss]]))))
    (is (= -1 (:tempid (data #(d/with db [[:db/add -1 :email "bob@x.com"] [:db/add -1 :alias :boss]])))))
    (is (= two (message #(d/with db [[:db/add -1 :score 1] [:db/add -1 :email "bob@x.com"]
                                     [:db/add -1 :alias :boss]]))))
    ;; A failed transaction leaves the database as it was.
    (is (= 103 (next-id db)))
    ;; A new value next to a held one is no conflict: the entity gets it.
    (is (= [#{[102 :alias :rob]} #{}] (added db [{:email "bob@x.com" :alias [:rob]}])))))

(deftest upserts-and-retractions-in-one-transaction
  (let [db (staff)]
    ;; The value is taken from Bob first, so the map is a new entity.
    (let [report (d/with db [[:db/retract 102 :email "bob@x.com"]
                             {:db/id -1 :email "bob@x.com" :name "New"}])]
      (is (= {-1 103} (:tempids report)))
      (is (= {:db/id 103 :email "bob@x.com" :name "New"} (d/pull (:db-after report) '[*] 103)))
      (is (nil? (:email (d/pull (:db-after report) [:email] 102)))))
    (is (= {-1 103} (:tempids (d/with db [[:db/retract [:email "bob@x.com"] :email]
                                          {:db/id -1 :email "bob@x.com" :name "New"}]))))
    ;; The map comes first and finds Bob. Bob then loses the value.
    (is (= [#{[102 :score 4]} #{[102 :email "bob@x.com"]}]
           (added db [{:db/id -1 :email "bob@x.com" :score 4} [:db/retract 102 :email "bob@x.com"]])))
    ;; Bob is found and then retracted altogether.
    (let [report (d/with db [{:db/id -1 :email "bob@x.com" :score 4} [:db/retractEntity 102]])]
      (is (= {-1 102} (:tempids report)))
      (is (nil? (d/pull (:db-after report) '[*] 102))))
    ;; The retraction of an ID above the mark, next to an upsert and a new entity.
    (let [report (d/with db [[:db/retractEntity 103] {:db/id -1 :email "bob@x.com" :score 4}
                             {:db/id -2 :name "Nora"}])]
      (is (= {-1 102 -2 104} (:tempids report)))
      (is (= {:db/id 104 :name "Nora"} (d/pull (:db-after report) '[*] 104))))
    ;; A temporary ID stays out of a retraction, even once it names an entity.
    (is (= "A temporary ID cannot be retracted"
           (message #(d/with db [{:db/id -1 :email "bob@x.com"} [:db/retract -1 :skill :go]]))))
    (is (= "A temporary ID cannot be retracted"
           (message #(d/with db [{:db/id -1 :email "bob@x.com"} [:db/retract 101 :manager -1]]))))))

(deftest upserts-and-the-allocation-mark
  (let [db (staff)
        report (d/with db [{:db/id -1 :name "Nora"} {:db/id -2 :email "bob@x.com" :manager -3}
                           {:name "Omar"} {:db/id -3 :email "pia@x.com"} {:email "maya@x.com" :score 1}])]
    ;; An upserted name takes no ID. New entities take theirs in order of
    ;; first mention, and a reference is a mention.
    (is (= {-1 103 -2 102 -3 104} (:tempids report)))
    (is (= #{[103 :name "Nora"] [102 :manager 104] [105 :name "Omar"] [104 :email "pia@x.com"]
             [101 :score 1]}
           (first (added db [{:db/id -1 :name "Nora"} {:db/id -2 :email "bob@x.com" :manager -3}
                             {:name "Omar"} {:db/id -3 :email "pia@x.com"}
                             {:email "maya@x.com" :score 1}]))))
    (is (= 106 (next-id (:db-after report))))
    ;; A new entity still needs a fact, and an upserted one already has some.
    (is (= "A new entity needs at least one fact"
           (message #(d/with db [{:db/id -1 :email "bob@x.com"} [:db/add 101 :manager -2]]))))
    (is (= "A new entity needs at least one fact" (message #(d/with db [{:alias []}]))))
    (is (= {-1 102} (:tempids (d/with db [{:db/id -1 :email "bob@x.com"} [:db/add 101 :manager -1]]))))))

(deftest upserts-load-into-an-empty-database
  (let [empty (d/empty-db schema)]
    ;; Without a repeated value the loader takes the batch.
    (let [tx [{:email "a@x.com" :name "A"} {:db/id -1 :email "b@x.com" :name "B" :manager -2}
              {:db/id -2 :email "c@x.com"}]]
      (is (= (facts (d/db-with empty tx)) (facts (:db-after (d/with empty tx)))))
      (is (= 4 (next-id (d/db-with empty tx)))))
    ;; A value given twice is one entity, as it is in the ordered editor.
    (doseq [tx [[{:email "a@x.com" :name "A"} {:email "a@x.com" :score 2}]
                [{:db/id -1 :email "a@x.com" :name "A"} {:db/id -2 :email "a@x.com" :score 2}]
                [{:db/id 1 :email "a@x.com" :name "A"} {:email "a@x.com" :score 2}]
                [{:email "a@x.com" :name "A"} [:db/add -5 :score 2] [:db/add -5 :email "a@x.com"]]
                [{:alias [:a :b] :name "A"} {:alias [:b :c] :score 2}]]]
      (let [loaded (d/db-with empty tx)]
        (is (= (facts loaded) (facts (:db-after (d/with empty tx)))) (pr-str tx))
        (is (= #{1} (into #{} (map first) (facts loaded))) (pr-str tx))
        (is (= {:db/id 1 :name "A" :score 2} (d/pull loaded [:name :score] 1)) (pr-str tx))
        (is (= 2 (next-id loaded)) (pr-str tx))))
    ;; A value that found an entity and was then replaced leaves no repeat
    ;; behind. The batch still goes to the editor, because the value goes.
    (doseq [tx [[{:db/id 3 :email "a@x.com"} {:db/id -1 :email "a@x.com" :score 2}
                 {:db/id -1 :email "b@x.com"}]
                [{:db/id 3 :email "a@x.com"} {:db/id -1 :email "a@x.com" :score 2}
                 {:db/id 3 :email "b@x.com"}]]]
      (is (= #{[3 :email "b@x.com"] [3 :score 2]}
             (facts (d/db-with empty tx)) (facts (:db-after (d/with empty tx))))
          (pr-str tx)))
    ;; Two maps share a plain unique value and an upsert value. They are one
    ;; entity, which holds the unique value once.
    (is (= #{[1 :badge 7] [1 :email "a@x.com"] [1 :name "B"]}
           (facts (d/db-with empty [{:badge 7 :email "a@x.com" :name "A"}
                                    {:badge 7 :email "a@x.com" :name "B"}]))))
    ;; Two explicit IDs with one value are still two entities, which is an error.
    (is (= "Unique value already in use"
           (message #(d/db-with empty [{:db/id 1 :email "a@x.com"} {:db/id 2 :email "a@x.com"}]))))
    (is (= "Unique value already in use"
           (message #(d/db-with empty [{:badge 1 :name "A"} {:badge 1 :name "B"}]))))))

(deftest a-unique-reference-can-upsert
  ;; A desk belongs to one person. The desk is an entity, so the value that
  ;; names the person is a reference.
  (let [db (d/db-with (staff) [{:db/id 200 :name "Desk"} [:db/add 102 :desk 200]])]
    (is (= 102 (d/entid db [:desk 200])))
    (is (= [#{[102 :score 6]} #{}] (added db [{:desk 200 :score 6}])))
    (is (= {-1 102} (:tempids (d/with db [{:db/id -1 :desk 200 :score 6}]))))
    ;; The reference is itself a lookup ref.
    (let [db (d/db-with db [[:db/add 200 :badge 77]])]
      (is (= [#{[102 :score 6]} #{}] (added db [{:desk [:badge 77] :score 6}]))))
    ;; The desk is new in this transaction, and two maps claim it.
    (let [report (d/with db [{:db/id -1 :name "New desk"} {:db/id -2 :desk -1 :name "Nora"}
                             {:db/id -3 :desk -1 :score 6}])]
      (is (= {-1 201 -2 202 -3 202} (:tempids report)))
      (is (= {:db/id 202 :desk 201 :name "Nora" :score 6} (d/pull (:db-after report) '[*] 202))))
    ;; The desk is referred to before the map that finds it to be desk 200.
    (let [db (d/db-with db [[:db/add 200 :email "desk@x.com"]])
          report (d/with db [{:db/id -2 :desk -1 :score 6} {:db/id -1 :email "desk@x.com"}])]
      (is (= {-1 200 -2 102} (:tempids report)))
      (is (= {[102 6] 1} (get-in report [:changes :score])))
      (is (= 201 (next-id (:db-after report)))))))

(deftest views-see-the-entity-behind-a-name
  (let [db (-> (staff)
               (d/materialise :scores '[:find ?e ?s :where [?e :score ?s]])
               (d/derive :boss-name {:type :string}
                         '[:find ?e ?n :where [?e :manager ?m] [?m :name ?n]]))
        report (d/with db [{:db/id -1 :email "bob@x.com" :score 3}
                           {:name "Nora" :manager [:email "bob@x.com"]}])]
    (is (= {[102 3] 1} (get-in report [:view-changes :scores])))
    (is (= #{[102 3]} (d/view (:db-after report) :scores)))
    (is (= {[103 "Bob"] 1} (get-in report [:changes :boss-name])))
    (is (= "Bob" (:boss-name (d/pull (:db-after report) [:boss-name] 103))))))

(deftest a-restore-does-not-upsert
  ;; A saved fact names its entity by ID, whatever its attribute.
  (let [db (staff)
        saved (d/snapshot db)]
    (is (= (facts db) (facts (d/restore saved))))
    (is (some? (message #(d/restore (update-in saved [:facts :email] conj [900 "bob@x.com"])))))
    (is (some? (message #(d/restore (update-in saved [:facts :manager] conj [102 [:email "maya@x.com"]])))))
    (is (some? (message #(d/restore (update-in saved [:facts :name] conj [[:email "bob@x.com"] "Rob"])))))))

(deftest a-temporary-id-under-an-upsert-reference-names-its-own-entity
  ;; A temporary ID and the key that a new entity is staged under are both
  ;; negative numbers. Desk C is the fourth new entity of the transaction,
  ;; and -2 must not be read as the second.
  (let [report (d/with (staff) [{:db/id -5 :name "Desk A"} {:db/id -6 :name "Desk B"}
                                {:db/id -7 :desk -6 :name "Nora"}
                                {:db/id -2 :name "Desk C"}
                                {:desk -2 :name "Omar"}])
        after (:db-after report)]
    (is (= {-5 103 -6 104 -7 105 -2 106} (:tempids report)))
    (is (= {:db/id 105 :desk 104 :name "Nora"} (d/pull after '[*] 105)))
    (is (= {:db/id 107 :desk 106 :name "Omar"} (d/pull after '[*] 107))))
  ;; A desk that nothing has mentioned yet belongs to nobody.
  (let [report (d/with (staff) [{:db/id -7 :desk -6 :name "Nora"} {:desk -1 :name "Omar"}
                                {:db/id -6 :name "Desk B"} {:db/id -1 :name "Desk C"}])]
    (is (= {-7 103 -6 104 -1 106} (:tempids report)))
    (is (= {:db/id 105 :desk 106 :name "Omar"} (d/pull (:db-after report) '[*] 105))))
  ;; The same desk, named by its temporary ID and then by a lookup ref.
  (let [report (d/with (staff) [{:db/id -6 :name "Desk B" :badge 60}
                                {:db/id -7 :desk -6 :name "Nora"}
                                {:desk [:badge 60] :score 4}])]
    (is (= {-6 103 -7 104} (:tempids report)))
    (is (= {:db/id 104 :desk 103 :name "Nora" :score 4} (d/pull (:db-after report) '[*] 104)))))

(deftest a-value-that-two-entities-hold-names-neither
  ;; Uniqueness is checked on the result, so two entities can hold one value
  ;; for part of a transaction. Nothing is found by the value meanwhile.
  (let [db (staff)]
    (is (= [#{} #{}]
           (added db [{:db/id 102 :email "maya@x.com"} {:db/id 102 :email "bob@x.com"}])))
    (is (= "Unique value already in use"
           (message #(d/db-with db [{:db/id 102 :email "maya@x.com"}
                                    [:db/add [:email "maya@x.com"] :score 1]
                                    {:db/id 102 :email "bob@x.com"}]))))
    (is (= "Unique value already in use"
           (message #(d/db-with db [{:db/id 102 :email "maya@x.com"}
                                    {:email "maya@x.com" :score 1}
                                    {:db/id 102 :email "bob@x.com"}]))))
    (is (= {:attribute :email :value "maya@x.com"}
           (data #(d/db-with db [{:db/id 102 :email "maya@x.com"}
                                 [:db/retractEntity [:email "maya@x.com"]]]))))
    ;; Three new entities are given one value before the first lookup.
    (is (= "Unique value already in use"
           (message #(d/db-with db [{:db/id 300 :badge 9} {:db/id 301 :badge 9} {:db/id 302 :badge 9}
                                    [:db/add [:badge 9] :score 1]]))))
    ;; Once one of the two gives the value up, it names the other.
    (is (= [#{[102 :email "maya@x.com"] [102 :score 1] [101 :email "m2@x.com"]}
            #{[102 :email "bob@x.com"] [101 :email "maya@x.com"]}]
           (added db [{:db/id 102 :email "maya@x.com"} {:db/id 101 :email "m2@x.com"}
                      [:db/add [:email "maya@x.com"] :score 1]])))
    (is (= [#{[301 :badge 9] [301 :score 1]} #{}]
           (added db [{:db/id 300 :badge 9} {:db/id 301 :badge 9} [:db/retractEntity 300]
                      [:db/add [:badge 9] :score 1]])))))

(deftest a-name-that-exists-leaves-the-allocation-mark-alone
  ;; The only new name turns out to be Bob, so no ID is given out, and the
  ;; ID that the retraction names does not move the mark.
  (let [report (d/with (staff) [[:db/retract 5000 :score] [:db/add 101 :members -1]
                                {:db/id -1 :email "bob@x.com"}])]
    (is (= {-1 102} (:tempids report)))
    (is (= {[101 102] 1} (get-in report [:changes :members])))
    (is (= 103 (next-id (:db-after report)))))
  ;; With a new entity as well, its ID clears the one that was retracted.
  (let [report (d/with (staff) [[:db/retract 5000 :score] [:db/add 101 :members -1]
                                {:db/id -1 :email "bob@x.com"} {:db/id -2 :name "Nora"}])]
    (is (= {-1 102 -2 5001} (:tempids report)))))

(deftest a-batch-of-lookup-refs-is-checked-ref-by-ref
  ;; d/pull-many keeps the table of the last attribute it resolved. Every
  ;; ref is still checked, whatever came before it.
  (let [db (staff)]
    (is (= [102 101 101 102 nil 101]
           (mapv :db/id (d/pull-many db [:name] [[:badge 2] [:email "maya@x.com"] [:badge 1] [:badge 2]
                                                 [:badge 3] [:alias :boss]]))))
    (is (= "Value does not match the attribute type"
           (message #(d/pull-many db [:name] [[:badge 2] [:badge "2"]]))))
    (is (= "Value does not match the attribute type"
           (message #(d/pull-many db [:name] [[:email "bob@x.com"] [:email nil]]))))
    (is (= "A lookup ref is a vector of an attribute and a value"
           (message #(d/pull-many db [:name] [[:badge 2] [:badge 2 3]]))))
    (is (= "A lookup ref needs a unique attribute"
           (message #(d/pull-many db [:name] [[:badge 2] [:score 2]]))))
    (is (= "Unknown attribute" (message #(d/pull-many db [:name] [[:badge 2] [:nope 2]]))))))

;; The cases below use a second schema, with two single-valued upsert
;; attributes and both kinds of reference.
(def ^:private keyed
  {:name {:type :string}
   :email {:type :string :unique? true :upsert? true}
   :code {:type :int :unique? true :upsert? true}
   :score {:type :int}
   :boss {:type :ref}
   :peers {:type :ref :many? true}})

(defn- people []
  (d/db-with (d/empty-db keyed)
             [{:db/id 1 :name "one" :email "e1" :code 1}
              {:db/id 2 :name "two" :email "e2" :code 2 :boss 1}
              {:db/id 3 :name "three" :email "e3" :peers [1 2]}]))

(defn- kept
  "Every fact of a database with the keyed schema."
  [db]
  (into #{} (mapcat (fn [a] (map (fn [[e v]] [e a v]) (d/datoms db a)))) (keys keyed)))

(defn- change
  "What tx does to db: the temporary IDs it reports, the facts it adds
   and the facts it takes away."
  [db tx]
  (let [before (kept db)
        report (d/with db tx)
        after (kept (:db-after report))]
    [(:tempids report) (set (remove before after)) (set (remove after before))]))

(deftest a-retraction-reaches-a-reference-written-with-a-temporary-id
  ;; A reference is written with a temporary ID, and a later upsert value
  ;; shows which entity the ID names. A retraction in between names that
  ;; entity. The result is the one that the entity's ID gives where the
  ;; temporary ID stands.
  (let [db (people)]
    (doseq [[tx same] [[[[:db/add 2 :boss -1] [:db/retract 2 :boss 1] {:db/id -1 :email "e1"}]
                        [[:db/add 2 :boss 1] [:db/retract 2 :boss 1] {:db/id 1 :email "e1"}]]
                       [[[:db/add 1 :boss -1] [:db/retract 1 :boss 2] {:db/id -1 :email "e2"}]
                        [[:db/add 1 :boss 2] [:db/retract 1 :boss 2] {:db/id 2 :email "e2"}]]
                       [[[:db/add 1 :peers -1] [:db/retract 1 :peers [:email "e2"]] [:db/add -1 :code 2]]
                        [[:db/add 1 :peers 2] [:db/retract 1 :peers [:email "e2"]] [:db/add 2 :code 2]]]
                       [[[:db/add 3 :peers -1] [:db/retract 3 :peers 1] [:db/add -1 :code 1]]
                        [[:db/add 3 :peers 1] [:db/retract 3 :peers 1] [:db/add 1 :code 1]]]]]
      (is (= (rest (change db same)) (rest (change db tx))) (pr-str tx)))
    (is (= [{-1 1} #{} #{[2 :boss 1]}]
           (change db [[:db/add 2 :boss -1] [:db/retract 2 :boss 1] {:db/id -1 :email "e1"}])))
    (is (= [{-1 2} #{} #{}]
           (change db [[:db/add 1 :boss -1] [:db/retract 1 :boss 2] {:db/id -1 :email "e2"}])))
    (is (= [{-1 2} #{} #{}]
           (change db [[:db/add 1 :peers -1] [:db/retract 1 :peers [:email "e2"]] [:db/add -1 :code 2]])))
    (is (= [{-1 1} #{} #{[3 :peers 1]}]
           (change db [[:db/add 3 :peers -1] [:db/retract 3 :peers 1] [:db/add -1 :code 1]])))
    ;; The temporary ID names a new entity, which a lookup ref also finds.
    (is (= [{-2 4 -1 4} #{[4 :email "new"]} #{}]
           (change db [{:db/id -2 :email "new"} [:db/add 3 :peers -1]
                       [:db/retract 3 :peers [:email "new"]] {:db/id -1 :email "new"}])))
    ;; The same edits with the entity known before the reference is written.
    (is (= [{-1 1} #{} #{[2 :boss 1]}]
           (change db [{:db/id -1 :email "e1"} [:db/add 2 :boss -1] [:db/retract 2 :boss 1]])))
    (is (= [{-1 1} #{} #{[2 :boss 1]}]
           (change db [[:db/add -1 :name "one"] [:db/add 2 :boss -1] [:db/retract 2 :boss 1]
                       {:db/id -1 :email "e1"}])))
    ;; A retraction that comes before the reference leaves it alone.
    (is (= [{-1 1} #{} #{}]
           (change db [[:db/retract 2 :boss 1] [:db/add 2 :boss -1] {:db/id -1 :email "e1"}])))
    (is (= [{-1 2} #{[3 :boss 2]} #{}]
           (change db [[:db/retract 3 :peers 9] [:db/add 3 :boss -1] {:db/id -1 :email "e2"}])))))

(deftest a-name-that-has-an-entity-stays-with-it
  (let [db (people)
        two "Upsert values name two entities"]
    ;; -1 joins the new entity of -2, and is then given a value of entity 2.
    (is (= two (message #(d/with db [{:db/id -2 :email "new" :name "N"} {:db/id -1 :email "new"}
                                     [:db/add -1 :code 2]]))))
    (is (= {:attribute :code :value 2 :ids [-2 2] :tempid -1}
           (data #(d/with db [{:db/id -2 :email "new" :name "N"} {:db/id -1 :email "new"}
                              [:db/add -1 :code 2]]))))
    ;; In either order.
    (is (= two (message #(d/with db [{:db/id -2 :email "new"} {:db/id -1 :email "new"}
                                     {:db/id -1 :email "e1"}]))))
    (is (= two (message #(d/with db [{:db/id -2 :email "new"} {:db/id -1 :email "e1"}
                                     {:db/id -1 :email "new"}]))))
    ;; In two maps or in one.
    (is (= two (message #(d/with db [{:email "n1" :name "A"} {:code 7 :name "B"}
                                     {:db/id -3 :email "n1"} {:db/id -3 :code 7}]))))
    (is (= two (message #(d/with db [{:email "n1" :name "A"} {:code 7 :name "B"}
                                     {:db/id -3 :email "n1" :code 7}]))))
    (is (= two (message #(d/with db [{:email "n1" :name "A"} {:code 7 :name "B"}
                                     [:db/add -3 :email "n1"] [:db/add -3 :code 7]]))))
    ;; The name that created a new entity can still turn out to be an
    ;; older one, and the names that joined it go along.
    (is (= [{-2 2 -1 2} #{[2 :email "new"]} #{[2 :email "e2"]}]
           (change db [{:db/id -2 :email "new"} {:db/id -1 :email "new"} [:db/add -2 :code 2]])))
    (is (= [{-2 4 -1 4} #{[4 :email "new"] [4 :code 7] [4 :name "B"]} #{}]
           (change db [{:db/id -2 :email "new"} {:db/id -1 :code 7 :name "B"} [:db/add -2 :code 7]])))
    ;; Once it has, it stays too.
    (is (= two (message #(d/with db [{:db/id -2 :email "new"} [:db/add -2 :code 2]
                                     [:db/add -2 :email "e1"]]))))))

(deftest a-lookup-ref-never-upserts
  (let [db (people)]
    ;; The lookup ref finds a new entity. A value that entity 1 holds is
    ;; then an ordinary clash, as it is for an ID.
    (is (= "Unique value already in use"
           (message #(d/with db [{:email "new" :score 1} {:db/id [:email "new"] :code 9}
                                 {:db/id [:email "new"] :code 1}]))))
    (is (= "Unique value already in use"
           (message #(d/with db [{:email "new" :score 1} [:db/add [:email "new"] :code 1]]))))
    ;; A later edit can free the value.
    (is (= [{} #{[4 :email "new"] [4 :score 1] [4 :code 1] [1 :code 8]} #{[1 :code 1]}]
           (change db [{:email "new" :score 1} [:db/add [:email "new"] :code 1] [:db/add 1 :code 8]])))
    ;; A value that nobody holds is added to the new entity.
    (is (= [{-1 4} #{[4 :email "new"] [4 :code 9] [4 :score 2]} #{}]
           (change db [{:db/id -1 :email "new"} {:db/id [:email "new"] :code 9}
                       [:db/add [:code 9] :score 2]])))))

(deftest a-clash-reports-ids-the-caller-knows
  (let [db (people)]
    ;; A new entity is the temporary ID it was created under.
    (is (= {:ids [1 -2] :tempid -1}
           (select-keys (data #(d/with db [{:db/id -2 :email "new"} {:db/id -1 :email "e1"}
                                           {:db/id -1 :email "new"}]))
                        [:ids :tempid])))
    ;; One that a map with no ID created is left out.
    (is (= {:ids [1] :tempid -3}
           (select-keys (data #(d/with db [{:email "n1" :name "A"} {:db/id -3 :email "e1"}
                                           {:db/id -3 :email "n1"}]))
                        [:ids :tempid])))
    (is (= [2] (:ids (data #(d/with db [{:email "n1" :name "A"} {:email "n1" :code 2}])))))
    (is (= [1 2] (:ids (data #(d/with db [{:email "e1" :code 2}])))))))

(deftest the-loader-leaves-the-last-id-to-the-editor
  ;; The loader counts a new entity for the second map before it can see
  ;; that the map names the first.
  (let [tx [{:db/id 4294967295 :email "a"} {:email "a" :score 1}]
        loaded (d/db-with (d/empty-db keyed) tx)]
    (is (= #{[4294967295 :email "a"] [4294967295 :score 1]} (kept loaded)))
    (is (= (kept loaded) (kept (:db-after (d/with (d/empty-db keyed) tx)))))
    (is (= "No entity IDs are left"
           (message #(d/db-with (d/empty-db keyed) [{:db/id 4294967295 :email "a"} {:email "b"}]))))
    (is (= "No entity IDs are left"
           (message #(d/db-with (d/empty-db {:score {:type :int}})
                                [{:db/id 4294967295 :score 1} {:score 2}]))))))

(deftest a-lookup-ref-without-an-attribute
  (let [db (people)]
    (is (= "Unknown attribute" (message #(d/pull db [:score] [nil "x"]))))
    (is (= "Unknown attribute" (message #(d/entid db [nil "x"]))))
    (is (= "Unknown attribute" (message #(d/pull-many db [:score] [[nil "x"]]))))
    (is (= "Unknown attribute" (message #(d/pull-many db [:score] [[:email "e1"] [nil "x"]]))))))

(deftest a-retraction-for-nobody-still-checks-its-value
  ;; The lookup ref names no entity, so nothing is retracted. The value is
  ;; checked as it is for an ID that has no facts.
  (let [db (people)]
    (doseq [[a v] [[:score "junk"] [:boss -1] [:boss [:score 10]] [:boss [:email]] [:boss [:nope 1]]
                   [:boss [:email "yy"]] [:nope 1]]]
      (let [by-id (message #(d/with db [[:db/retract 99 a v]]))]
        (is (some? by-id) (pr-str a v))
        (is (= by-id (message #(d/with db [[:db/retract [:email "zz"] a v]]))) (pr-str a v))))
    (is (= [{} #{} #{}]
           (change db [[:db/retract [:email "zz"] :score 10] [:db/retract [:email "zz"] :boss 2]
                       [:db/retract [:email "zz"] :boss [:email "e1"]] [:db/retract [:email "zz"] :score]
                       [:db/retractEntity [:email "zz"]]])))))
