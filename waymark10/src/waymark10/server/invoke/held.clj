(ns waymark10.server.invoke.held
  "A partial bulk's rows that did not land, and the rows a HOLD held
  (ticket 2ebdd214; moved out of waymark10.server.invoke for size,
  scripts/ns-size-check.sh).

  `:hold?` and `:on-held`, when bulk! is given both, are the router's
  seam for a hold: in a partial bulk a refused row whose problem
  `hold?` answers true is no refusal but held, and once every item ran
  `on-held` is called with the held items, each {:id :input :error},
  and answers what the report's `held` says of the ONE held call it
  minted. When it throws a refusal, the held rows are refused with its
  sentence. `:within` rides every item, so the engine's replay of that
  held call is judged as the person's yes."
  (:require [waymark10.server.invoke.fan-out :refer [problem-reason refusal?]]))

(set! *warn-on-reflection* true)

(defn- refuse
  "`rep` with row `id` refused by `e`, after the caller's own pass over
  a refused row (`refused!`). The problem rides the entry: the router
  counts and logs the 409s, and bulk! strips it from the report."
  [rep {:keys [refused! href]} id e]
  (refused! id e)
  (-> rep
      (update :refused inc)
      (update :refusals conj {:self (href id)
                              :reason (problem-reason e)
                              :problem (ex-data e)})))

(defn caught
  "`rep` once item `it` threw `e` in the partial loop: held when its
  refusal is a hold this call may wait on, refused when it is any
  other refusal, failed when it is no refusal at all. `seams` carries
  bulk!'s :hold?, :on-held, :refused!, :href and :kind."
  [rep {:keys [id] :as it} e {:keys [hold? on-held href kind] :as seams}]
  (cond
    (and hold? on-held (refusal? e) (hold? (ex-data e)))
    (update rep :held (fnil conj []) (assoc (select-keys it [:id :input]) :error e))

    (refusal? e) (refuse rep seams id e)

    :else
    (do (binding [*out* *err*]
          (println "waymark10 bulk item error:" (name kind) id "-" (ex-message e)))
        (-> rep
            (update :failed inc)
            (update :refusals conj
                    {:self (href id)
                     :reason "Internal error while processing this item."})))))

(defn settle
  "`rep` once every item ran: its held rows become ONE held call
  (`on-held`), whose answer the report's `held` carries. A hold with
  nobody to wait on throws a refusal, and every held row is refused
  with its sentence."
  [rep {:keys [on-held] :as seams}]
  (if-some [held (seq (:held rep))]
    (try
      (assoc rep :held (on-held (vec held)))
      (catch Exception e
        (if (refusal? e)
          (reduce #(refuse %1 seams (:id %2) e) (dissoc rep :held) held)
          (throw e))))
    rep))
