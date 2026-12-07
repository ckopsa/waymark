(ns waymark10.stored-query
  "A stored query on a remote kind (docs/spec-peering.md § 14.3, piece
  10): the law a saved view or a dashboard slot on `{peer}~{kind}` is
  judged by when it is written.

  A view or a slot on a remote kind keeps its query, not a result: the
  remote engine answers it live, as the viewer
  (waymark10.server.peering.stored, R-14.22). This engine holds none of
  the remote kind's declaration, so the one law it can judge is the
  peer's PUBLISHED `filters` (R-14.21): each key of the stored `where`
  must be one of them. The same judgment runs again on each read, so a
  filter the peer stopped publishing answers a refusal that names it
  (R-14.25).

  The guards read the publication through the hook `publisher`, which
  waymark10.server.peering.stored fills when it loads: this namespace
  requires no server namespace, as ref-wall does not."
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

(defonce ^{:doc "What reads a peer's published entry for a remote kind, (fn
  [find-rows kind]) → the entry or nil, or nil when no server loaded."}
  publisher (atom nil))

(defonce ^{:doc "What runs a stored query on a remote kind, (fn [eng principal vis
  q]) → its answer (waymark10.server.peering.stored/run), or nil when no
  server loaded. A watch's held read runs its remote cues through it."}
  runner (atom nil))

(defn remote?
  "Does `target` name a kind of a peer, `{peer}~{kind}`? A dotted name
  after the `~` is a power, not a kind."
  [target]
  (boolean (re-matches #"[^~\s]+~[^~.\s]+" (str target))))

(defn not-taken
  "The sentence a local feature that does not take a kind of a peer in
  this version refuses with (docs/spec-peering.md R-14.35): it names
  `kind` and `feature`. No period: each wall ends it as its own
  sentence does."
  [feature kind]
  (str kind " is a kind of a peer, and " feature
       " does not take a kind of a peer in this version"))

(defn published-filters
  "The filter names remote kind `kind` publishes, read through
  `find-rows` (a guard ctx's :find), as a vector; nil when no standing
  peer publishes the kind, or nothing can read the publication."
  [find-rows kind]
  (when-some [f @publisher]
    (when find-rows
      (when-some [entry (f find-rows (str kind))]
        (mapv #(if (keyword? %) (name %) (str %)) (:filters entry))))))

(defn filter-problems
  "R-14.21, R-14.25: each key of `where`, the parsed {field-keyword
  value} map, judged against `filters`, the names remote kind `kind`
  publishes; a nil `filters` is a kind no peer publishes. Returns
  problem strings, empty when clean."
  [kind filters where]
  (if (nil? filters)
    [(str "target " (pr-str (str kind)) " names no kind a peer publishes")]
    (let [known (set filters)]
      (into []
            (keep (fn [[k _]]
                    (let [n (if (keyword? k) (name k) (str k))]
                      (when-not (contains? known n)
                        (str "filter " n " is not a filter " kind " publishes"
                             (when (seq filters)
                               (str " (it publishes " (str/join ", " filters) ")")))))))
            where))))
