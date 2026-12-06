(ns waymark10.server.peering.gone
  "The record of the refs that read gone from a peer, in the store
  (docs/spec-peering.md R-14.19).

  Each local row that holds a remote ref which read `gone` at its last
  re-read is a row of `waymark10_peer_gone_ref`, beside
  `waymark10_peer_event`: the peer, the local kind and row id, the
  field, the ref and the time it read gone. The memory store keeps the
  same record. It is no kind and adds no law revision.

  waymark10.ref-wall's `gone-refs` is its cache in the process:
  `ref-wall/mark-ref!` writes the two in one step (`ref-wall/keeper`),
  and the boot fills the cache from it (`load!`), so \"gone from
  laptop\" and the held cue stay through a restart, with no frame and no
  link report in between. A row leaves it when the ref reads known
  again (mark-ref!), and, after a committed write (`after-write`), when
  the local row drops the ref and when the peer is retired."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [waymark10.ref-wall :as ref-wall]
            [waymark10.server.store :as store]
            [waymark10.server.store.postgres]))

(set! *warn-on-reflection* true)

(def ^:private jdbc-opts {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private ddl
  ["CREATE TABLE IF NOT EXISTS waymark10_peer_gone_ref (
      peer text NOT NULL,
      kind text NOT NULL,
      row_id text NOT NULL,
      field text,
      ref text NOT NULL,
      gone_at timestamptz NOT NULL DEFAULT now(),
      PRIMARY KEY (kind, row_id, ref))"
   "CREATE INDEX IF NOT EXISTS waymark10_peer_gone_ref_peer ON waymark10_peer_gone_ref (peer)"])

(defn- postgres? [storage]
  (instance? waymark10.server.store.postgres.PostgresStorage storage))

(defonce ^:private ensured (atom #{}))

(defn- in-tx
  "`f` of a transaction on `storage`, its table ensured."
  [storage f]
  (store/with-tx storage
    (fn [tx]
      (when-not (contains? @ensured storage)
        (doseq [sql ddl]
          (jdbc/execute! tx [sql]))
        (swap! ensured conj storage))
      (f tx))))

(defonce ^:private in-memory
  ;; identity hash of a storage with no table → [kind id ref] →
  ;; {:peer :field :at}
  (atom {}))

(defn- mem-key [storage]
  (System/identityHashCode storage))

(defn put!
  "Remote ref `ref` of peer `peer` read gone for each local row
  [kind id field] of `rows`. A row recorded already keeps its time."
  [storage rows ref peer]
  (when (seq rows)
    (if (postgres? storage)
      (in-tx storage
        (fn [tx]
          (doseq [[k id f] rows]
            (jdbc/execute! tx ["INSERT INTO waymark10_peer_gone_ref (peer, kind, row_id, field, ref)
                                VALUES (?, ?, ?, ?, ?)
                                ON CONFLICT (kind, row_id, ref)
                                DO UPDATE SET peer = EXCLUDED.peer, field = EXCLUDED.field"
                               peer k id f ref]))))
      (swap! in-memory update (mem-key storage)
             (fn [m] (reduce (fn [m [k id f]]
                               (update m [k id ref]
                                       #(assoc (or % {:at (java.time.Instant/now)}) :peer peer :field f)))
                             m rows)))))
  nil)

(defn drop!
  "Let remote ref `ref` go for each local row [kind id] of `rows`."
  [storage rows ref]
  (when (seq rows)
    (if (postgres? storage)
      (in-tx storage
        (fn [tx]
          (doseq [[k id] rows]
            (jdbc/execute! tx ["DELETE FROM waymark10_peer_gone_ref WHERE kind = ? AND row_id = ? AND ref = ?"
                               k id ref]))))
      (swap! in-memory update (mem-key storage)
             #(apply dissoc % (for [[k id] rows] [k id ref])))))
  nil)

(defn- drop-peer! [storage peer]
  (if (postgres? storage)
    (in-tx storage
      #(jdbc/execute! % ["DELETE FROM waymark10_peer_gone_ref WHERE peer = ?" peer]))
    (swap! in-memory update (mem-key storage)
           #(into {} (remove (fn [[_ v]] (= peer (:peer v)))) %)))
  nil)

(defn entries
  "The record on `storage`, as [kind id ref peer], sorted."
  [storage]
  (if (postgres? storage)
    (in-tx storage
      (fn [tx]
        (mapv (juxt :kind :row_id :ref :peer)
              (jdbc/execute! tx ["SELECT kind, row_id, ref, peer FROM waymark10_peer_gone_ref
                                  ORDER BY kind, row_id, ref"]
                             jdbc-opts))))
    (vec (sort (for [[[k id ref] v] (get @in-memory (mem-key storage))]
                 [k id ref (:peer v)])))))

(defn load!
  "The boot's step: fill ref-wall's cache from the record on `eng`'s
  store. A store that cannot answer — a read-only replica that has no
  table yet — leaves the cache as it was."
  [eng]
  (try (ref-wall/fill! (entries (:storage eng)))
       (catch Exception e
         (binding [*out* *err*]
           (println "waymark10: the refs gone from a peer were not read:" (ex-message e)))))
  nil)

(defn after-write
  "R-14.19, after a committed write of `kind` on `eng`, `res` its
  result: a peer retired here lets each of its refs go, and a local row
  of the record whose data no longer holds a ref lets that ref go. → nil."
  [eng kind _action-name res]
  (let [row (:row res)
        k (name kind)
        id (str (:id row))
        st (:storage eng)]
    (when (and (= "peer" k) (= "retired" (some-> (:state row) name)))
      (let [p (str (get-in row [:data :name]))]
        (drop-peer! st p)
        (ref-wall/forget-peer! p)))
    (when-some [refs (not-empty (get @ref-wall/gone-refs [k id]))]
      (let [held (pr-str (:data row))]
        (doseq [ref (keys refs) :when (not (str/includes? held ref))]
          (drop! st [[k id]] ref)
          (ref-wall/forget! [[k id]] ref))))
    nil))

(reset! ref-wall/keeper
        {:put! (fn [eng rows ref peer] (put! (:storage eng) rows ref peer))
         :drop! (fn [eng rows ref] (drop! (:storage eng) rows ref))})
