(ns evacol.transition
  "Short-lived handoff from committed snapshots to external query plans.
   No state here participates in snapshot equality or serialisation.")

;; Only active readers retain deltas. A mailbox holds no snapshots or plans.
;; Parent and child identities are weak keys. Descendants can forward a
;; mailbox handle, which is emptied synchronously on the final release.
(defonce ^:private observed (js/WeakMap.))
(defonce ^:private pending (js/WeakMap.))
(def ^:private max-batches 8)
(def ^:private max-edits 256)

;; One for each database that is read. `readers` counts the plans reading
;; it. `mailbox` maps a descendant to the changes that lead to it, and is
;; nil once the last reader has gone. Every reader moves its count on
;; every event, so the count is a field and not a new value.
(deftype Seat [^:mutable readers ^:mutable mailbox])

;; The changes from a database that is read to one descendant: a batch for
;; each transaction between them and the count of their edits. `net` is the
;; batches added together, worked out for the first reader that asks.
(deftype Handoff [batches size ^:mutable net])

(defn observed? [db]
  (or (.has observed db)
      (boolean (some (fn [^Seat seat] (.-mailbox seat)) (.get pending db)))))

(defn observe!
  "Count one more reader of db. Returns the seat, which the reader may hand
   back to release! and to handoff."
  [db]
  (if-some [^Seat seat (.get observed db)]
    (do (set! (.-readers seat) (inc (.-readers seat))) seat)
    (let [seat (Seat. 1 (js/WeakMap.))]
      (.set observed db seat)
      seat)))

(defn release!
  ([db] (when-some [seat (.get observed db)] (release! db seat)))
  ([db ^Seat seat]
   (when (zero? (set! (.-readers seat) (dec (.-readers seat))))
     (set! (.-mailbox seat) nil)
     (.delete observed db))
   nil))

(defn- net-change [prior changes]
  (reduce-kv
   (fn [out source edits]
     (if-let [rows (get out source)]
       (let [net (reduce-kv (fn [m row w]
                              (let [n (+ w (get m row 0))]
                                (if (zero? n) (dissoc m row) (assoc m row n))))
                            rows edits)]
         (if (seq net) (assoc out source net) (dissoc out source)))
       (assoc out source edits)))
   prior changes))

(defn- forward [handles ^Seat seat parent child changes size]
  (if-some [mailbox (.-mailbox seat)]
    (let [^Handoff prior (.get mailbox parent)
          total (if prior (+ size (.-size prior)) size)]
      ;; A direct child always gets its complete delta. A longer handoff is
      ;; optional and bounded. Consolidate only if a reader actually uses it.
      (if (and prior (> total max-edits))
        handles
        (let [batches (conj (if prior (.-batches prior) []) changes)]
          (.set mailbox child (Handoff. batches total (when-not prior changes)))
          (if (and (< (count batches) max-batches) (< total max-edits))
            (conj handles seat)
            handles))))
    handles))

(defn record! [parent child changes]
  ;; No user callbacks or plan maintenance on speculative branches.
  (let [direct (.get observed parent)
        routes (.get pending parent)]
    (when (or direct routes)
      (let [size (reduce-kv (fn [n _ rows] (+ n (count rows))) 0 changes)
            handles (reduce #(forward %1 %2 parent child changes size)
                            (if direct (forward [] direct parent child changes size) []) routes)]
        (when (seq handles) (.set pending child handles)))))
  nil)

(defn handoff
  "What is kept of the way from the database of this seat to child, or nil.
   Every reader of the one database is given the same object."
  [^Seat seat child]
  (when-some [mailbox (.-mailbox seat)]
    (when-some [found (.get mailbox child)] found)))

(defn changes [^Handoff handed]
  (if-some [net (.-net handed)]
    net
    (set! (.-net handed) (reduce net-change (.-batches handed)))))

(defn span [^Handoff handed] (count (.-batches handed)))

(defn between [parent child]
  (when-some [seat (.get observed parent)]
    (when-some [handed (handoff seat child)] (changes handed))))
