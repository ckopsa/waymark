(ns waymark10.server.peer-attempts
  "The attempt keys of forwarded writes (docs/spec-peering.md R-9.6,
  piece 6): rule 3 of `waymark10.client` on the mounting engine. A write
  forwarded to a peer carries an `Idempotency-Key`, and the key is
  written HERE, with (principal, peer, method, path, sha256 of the body),
  BEFORE the call is sent. When the answer is lost — the 30 seconds ran
  out, and the other engine possibly applied the write — the same call
  from the same principal in 24 hours finds the key and sends it again,
  and the other engine replays its first answer (`invoke.clj`). The
  table, not the caller, keeps the key, so the MCP door replays too.

  A DEFINITE ANSWER FORGETS THE KEY (`forget!`): a key is kept for the
  call whose answer nobody read, and a later call that means a second
  write is not answered with the first one.

  The table is ensured on first use per storage, as the pull fires'
  table is (pull_fires.clj): engine state, not a kind. The in-memory
  twin keeps its attempts in this process."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [waymark10.server.store :as store]
            [waymark10.server.store.postgres])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.sql Timestamp)
           (java.time Instant)
           (java.util UUID)))

(set! *warn-on-reflection* true)

(def keep-seconds
  "How long an attempt key is found again (R-9.6)."
  86400)

(def ^:private jdbc-opts {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private ddl
  ["CREATE TABLE IF NOT EXISTS waymark10_peer_attempt (
      principal text NOT NULL,
      peer text NOT NULL,
      method text NOT NULL,
      path text NOT NULL,
      body_sha256 text NOT NULL,
      attempt_key text NOT NULL,
      created_at timestamptz NOT NULL,
      PRIMARY KEY (principal, peer, method, path, body_sha256))"
   "CREATE INDEX IF NOT EXISTS ix_wm10_peer_attempt_created
      ON waymark10_peer_attempt (created_at)"])

(defn- postgres? [storage]
  (instance? waymark10.server.store.postgres.PostgresStorage storage))

(defonce ^:private ensured (atom #{}))

(defn- ensure! [storage tx]
  (when-not (contains? @ensured storage)
    (doseq [sql ddl]
      (jdbc/execute! tx [sql]))
    (swap! ensured conj storage)))

(defonce ^:private in-memory
  ;; identity hash of a storage with no table → tuple → {:key :at}
  (atom {}))

(defn- ts ^Timestamp [^Instant i] (Timestamp/from i))

(defn sha256
  "The hex sha256 of `s`, read as UTF-8; of the empty string for nil."
  [s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256")
                   (.getBytes (str (or s "")) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) d))))

(defn- tuple-of
  "The five values one attempt is found by."
  [{:keys [principal peer method path body]}]
  [(str principal) (str peer) (str method) (str path) (sha256 body)])

(defn key-of!
  "The `Idempotency-Key` of `attempt` — {:principal :peer :method :path
  :body} — written before the call is sent: `given`, the caller's own,
  when there is one; else the key the same call was given in the last
  24 hours; else a new one. `now` is an Instant."
  [storage attempt given ^Instant now]
  (let [tuple (tuple-of attempt)
        given (some-> given str not-empty)
        cutoff (.minusSeconds now (long keep-seconds))]
    (if (postgres? storage)
      (store/with-tx storage
        (fn [tx]
          (ensure! storage tx)
          (jdbc/execute! tx ["DELETE FROM waymark10_peer_attempt WHERE created_at < ?" (ts cutoff)])
          (:attempt_key
           (jdbc/execute-one!
            tx
            (into [(str "INSERT INTO waymark10_peer_attempt"
                        " (principal, peer, method, path, body_sha256, attempt_key, created_at)"
                        " VALUES (?, ?, ?, ?, ?, ?, ?)"
                        " ON CONFLICT (principal, peer, method, path, body_sha256) DO UPDATE SET attempt_key = "
                        (if given "EXCLUDED.attempt_key" "waymark10_peer_attempt.attempt_key")
                        " RETURNING attempt_key")]
                  (conj tuple (or given (str (UUID/randomUUID))) (ts now)))
            jdbc-opts))))
      (let [k (System/identityHashCode storage)]
        (-> (swap! in-memory update k
                   (fn [m]
                     (let [m (into {} (filter (fn [[_ v]] (.isAfter ^Instant (:at v) cutoff))) m)
                           kept (get m tuple)]
                       (cond
                         given (assoc m tuple {:key given :at now})
                         kept m
                         :else (assoc m tuple {:key (str (UUID/randomUUID)) :at now})))))
            (get-in [k tuple :key]))))))

(defn forget!
  "Drop the key of `attempt`: its answer came back."
  [storage attempt]
  (let [tuple (tuple-of attempt)]
    (if (postgres? storage)
      (store/with-tx storage
        (fn [tx]
          (ensure! storage tx)
          (jdbc/execute! tx (into ["DELETE FROM waymark10_peer_attempt
                                     WHERE principal = ? AND peer = ? AND method = ?
                                       AND path = ? AND body_sha256 = ?"]
                                  tuple))))
      (swap! in-memory update (System/identityHashCode storage) dissoc tuple))
    nil))
