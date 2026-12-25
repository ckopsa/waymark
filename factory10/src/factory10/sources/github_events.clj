(ns factory10.sources.github-events
  "Whether GitHub's events arrive for each repository (ticket 004d9509).

  A SILENT REPOSITORY IS SEEN. A repository whose webhook was never
  made sends the `github` integration nothing, and the house falls back
  to the forge pass's timer without a word. So the pass reads the
  newest receipts of that integration, names each one's repository by
  its body's `repository.full_name`, and writes on each active policy
  when it read them (`github_events_read_at`) and the newest event that
  named its repository (`github_event_at`). The stamp only moves
  forward: an event once seen stays seen when later receipts push it
  out of the window. `factory10.resources.repo-policy/github-silence`
  judges the two, and the summary line and the owner card say it.

  A house with no `github` integration row is not judged: there the
  timer is the design, not a fallback."
  (:require [jsonista.core :as j]
            [waymark10.server.store :as store]
            [waymark10.time :refer [instant-of]])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def window
  "How many of the newest receipts one pass reads."
  500)

(defn- integration-id [eng]
  (let [st (:storage eng)]
    (some-> (store/with-tx st
              (fn [tx] (first (store/query-rows st tx :integration
                                                {:name "github"} {:limit 1}))))
            :id
            str)))

(defn repository-of
  "The repository a receipt's body names, or nil: a body cut at 64 KB
  is no JSON, and names none."
  [body]
  (try
    (let [named (some-> body str j/read-value (get "repository") (get "full_name"))]
      (when (string? named) (not-empty named)))
    (catch Exception _ nil)))

(defn- later [^Instant a ^Instant b]
  (cond (nil? a) b (nil? b) a (.isAfter b a) b :else a))

(defn heard
  "{repository newest-receipt-instant} over the newest `window` receipts
  of the `github` integration, or nil when there is no such
  integration or its receipts could not be read."
  [eng log-fn]
  (try
    (when-some [iid (integration-id eng)]
      (let [st (:storage eng)
            rows (store/with-tx st
                   (fn [tx] (store/query-rows st tx :integration_event
                                              {:integration iid}
                                              {:limit window :newest-first true})))]
        (reduce (fn [m raw]
                  (let [repo (repository-of (get-in raw [:data :body]))
                        at (instant-of (:created-at raw))]
                    (if (and repo at) (update m repo later at) m)))
                {}
                rows)))
    (catch Exception e
      (log-fn "the github integration's receipts were not read ("
              (ex-message e) ")")
      nil)))

(defn marks
  "The marks the pass writes on `policy` from `heard`: none when there
  was nothing to judge by, else when it read and the newest event that
  named the policy's repository, which never moves back."
  [policy heard ^Instant at]
  (if (nil? heard)
    {}
    (let [d (:data policy)
          seen (later (instant-of (:github_event_at d))
                      (get heard (str (:repository d))))]
      (cond-> {:github_events_read_at at}
        seen (assoc :github_event_at seen)))))
