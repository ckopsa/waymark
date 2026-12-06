(ns waymark10.server.peering.refs
  "Refs between engines (docs/spec-peering.md § 14.2, piece 9a).

  `ref-state` is the one read each guard makes of a remote ref,
  `{peer}~{kind}:{id}` (waymark10.ref-wall/remote-ref), R-14.15: a GET
  of the row through the link (peer-calls/forward!), limited to 5
  seconds. It answers

  - {:ref :known :state :version}: the row stands, in that state;
  - {:ref :gone}: the other engine answered 404 or 403 — it answers the
    two alike for a row out of the serve grant — or no standing peer
    publishes the kind, or the caller does not see it (the owner rule
    and the grant decide, as for a read at the mount, R-14.14);
  - {:ref :unknown}: the peer is away or not live, or the read timed
    out.

  Each answer names its `:peer`. A write reads it as its caller,
  {:principal :grant}, before it opens its transaction
  (invoke.reads/reading-refs); its guards get that answer through the
  ctx hook `:ref-state`. It refuses to run inside a store transaction.
  The engine's own release reads with no caller (nil): the ref was
  judged as its writer when it was written, and the serve grant judges
  the read."
  (:require [waymark10.ref-wall :as ref-wall]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.store :as store]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(def limit-ms
  "How long a guard waits on the other engine for a ref (R-14.15)."
  5000)

(defn- sees?
  "Does `caller`, {:principal :grant}, see remote kind `full` (R-14.14)?
  The grant's `:surface` names what it names; no grant, a person who
  reads by role, is judged by the owner rule alone."
  [eng find-rows caller full]
  (let [vis (when-some [s (:surface (:grant caller))] {:surface s})]
    (owner/sees? find-rows (owner/caller-of eng (:principal caller) vis) vis full)))

(defn ref-state
  "R-14.15: what remote ref `v` reads for `caller` on `eng`, or nil when
  `v` names no peer."
  [eng caller v]
  ;; a slow peer holds no transaction open: a write reads its refs
  ;; before it opens one (ref-wall/*read*)
  (when store/*in-tx*
    (throw (ex-info (str "ref-state read " (pr-str (str v))
                         " inside a store transaction (R-14.15).")
                    {:ref (str v)})))
  (when-some [{:keys [peer kind id full]} (ref-wall/remote-ref v)]
    (let [find-rows (owner/finder eng)
          row (owner/peer-named find-rows peer)
          href (some-> row owner/publication-of
                       (get-in [:discovery :resources (keyword kind) :href]) str not-empty)]
      (if-not (and row href (or (nil? caller) (sees? eng find-rows caller full)))
        {:ref :gone :peer peer}
        (let [resp (binding [peer-calls/*answer-ms* limit-ms]
                     (peer-calls/forward! eng (str (:id row))
                                          (cond-> {:method :get
                                                   :path (str href "/" id)
                                                   :headers {"accept" "application/json"}}
                                            (:principal caller)
                                            (assoc :caller {:principal (str (:id (:principal caller)))}))))
              status (long (or (:status resp) 0))
              doc (when (= 200 status)
                    (try (wire/read-json (str (:body resp))) (catch Exception _ nil)))]
          (cond
            (map? doc) {:ref :known :peer peer
                        :state (some-> (:state doc) name)
                        :version (some-> (or (get-in doc [:meta :version]) (:version doc)) str)}
            ;; a pause on the other engine reads as away (R-14.19)
            (= :paused (peer-calls/not-served resp)) {:ref :unknown :peer peer}
            (contains? #{403 404 410} status) {:ref :gone :peer peer}
            :else {:ref :unknown :peer peer}))))))

(reset! ref-wall/reader #'ref-state)
