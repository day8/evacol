(ns size.live
  (:require [re-frame.substrate.plain-atom :as plain]
            [evacol.live :as live]
            [size.app :as app]
            [size.db :as db]))

(defn init []
  (app/start! (live/adapter plain/adapter) db/initial db/change-pay
              (live/query [:team] db/query)))
