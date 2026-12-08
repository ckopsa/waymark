(ns waymark10.server.peering.counts
  "What a mounting engine counts of the calls it forwards through a
  peer's long poll (docs/spec-peering.md R-2.4): calls offered, handed,
  answered and returned, each with the time of its last one, the
  polls of the peer that wait in THIS process now, and the polls it
  received and those answered other than 200, with the last one's
  sentence.

  IN MEMORY, per process: a restart starts them at zero. `served-by`, a
  short random id of this process, and `served-since`, its start, are
  written beside them, so two processes that answer for one address
  show as two ids. The row is written at most each `flush-ms`, so a
  poll does not write it each time."
  (:require [waymark10.server.peers :as peers])
  (:import (java.time Instant)
           (java.util UUID)))

(set! *warn-on-reflection* true)

(defonce served-by
  ;; this process's short random id, answered with each poll too
  (subs (str (UUID/randomUUID)) 0 8))

(defonce served-since
  ;; when this process started counting
  (str (Instant/now)))

(def flush-ms
  "The least time between two writes of one peer's counts on its row."
  10000)

(defonce ^:private counts
  ;; peer id → {:calls_offered n :calls_offered_at "…" … :polls_open n
  ;;            :polls_received n … :poll_failure "…"}
  (atom {}))

(defonce ^:private flushes
  ;; peer id → {:at the ms of its last write, :pending true while a
  ;; later write is set}
  (atom {}))

(defn of
  "The counts of peer `id` in this process, as its row carries them."
  [id]
  (merge {:polls_open 0}
         (get @counts (str id))
         {:served_by served-by :served_since served-since}))

(defn polls-open
  "How many polls of peer `id` wait in this process now."
  [id]
  (long (get-in @counts [(str id) :polls_open] 0)))

(defn- write! [eng k]
  (swap! flushes assoc k {:at (System/currentTimeMillis)})
  ;; read under the row's lock, so a later write never carries older counts
  (try (peers/counted! eng k #(of k)) (catch Exception _ nil)))

(defn- flush!
  "Write peer `id`'s counts now when the last write is `flush-ms` old,
  else once when it will be."
  [eng id]
  (let [k (str id)
        at (get-in @flushes [k :at] 0)
        left (- (+ (long at) (long flush-ms)) (System/currentTimeMillis))]
    (if-not (pos? left)
      (write! eng k)
      (let [[before _] (swap-vals! flushes assoc-in [k :pending] true)]
        (when-not (get-in before [k :pending])
          (future (Thread/sleep left) (write! eng k)))))
    nil))

(defn count!
  "Count `n` calls of `what` (:calls_offered, :calls_handed,
  :calls_answered, :calls_returned or :polls_received) for peer `id`,
  with the time."
  [eng id what n]
  (when (pos? (long n))
    (swap! counts update (str id)
           (fn [m] (-> m
                       (update what (fnil + 0) n)
                       (assoc (keyword (str (name what) "_at")) (str (Instant/now))))))
    (flush! eng id)))

(defn poll-opened!
  "A poll of peer `id` waits in this process."
  [eng id]
  (swap! counts update-in [(str id) :polls_open] (fnil inc 0))
  (flush! eng id))

(defn poll-closed!
  "A poll of peer `id` stopped waiting."
  [eng id]
  (swap! counts update-in [(str id) :polls_open] #(max 0 (dec (long (or % 1)))))
  (flush! eng id))

(defn poll-received!
  "A poll of peer `id` arrived, before its signature is judged."
  [eng id]
  (count! eng id :polls_received 1))

(defn poll-failed!
  "A poll of peer `id` was answered other than 200; `why` is one sentence,
  its status and its reason."
  [eng id why]
  (swap! counts update (str id)
         (fn [m] (-> m
                     (update :polls_failed (fnil + 0) 1)
                     (assoc :polls_failed_at (str (Instant/now)) :poll_failure why))))
  (flush! eng id))
