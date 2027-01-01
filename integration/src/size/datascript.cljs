(ns size.datascript
  "The app of size.query with DataScript in the place of EvaCol, for a
   size to set beside EvaCol's. It requires nothing of EvaCol, so the
   query is written out here and not taken from size.db."
  (:require [re-frame.substrate.plain-atom :as plain]
            [datascript.core :as ds]
            [size.app :as app]))

(def query
  '[:find ?e ?name
    :where [?e :dept :engineering]
           [?e :salary ?s]
           [(>= ?s 100000)]
           [?e :name ?name]])

(defn init []
  (app/start! plain/adapter
              (fn [rows] (ds/db-with (ds/empty-db) rows))
              (fn [team id salary] (ds/db-with team [{:db/id id :salary salary}]))
              (fn [{:keys [team]} _] (ds/q query team))))
