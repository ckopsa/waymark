(ns waymark10.server.peering.remote
  "The serving side of a peer's surface (docs/spec-peering.md § 4, piece
  4): what this engine publishes to an engine it serves, and when.

  THE PUBLICATION IS WHAT peer:<id> MAY READ (R-4.1, R-4.2): the
  discovery its serve grant projects — the kinds, their entries, the
  domains and the decisions, as `well-known` builds them — and the powers
  that grant admits. It is PUT to /api/-/peers/{remote_id}/surface on
  the other engine, signed by this row's key.

  IT IS SENT WHEN THE HASH CHANGES (R-4.1). `tick!` reckons the hash of
  each serving peer after boot and each minute after (the :peers
  module's hook), and sends a changed one only. A power whose server
  goes dark stays in the publication as it was last sent; the dark list
  rides `hello` instead (R-4.12), so a door that flickers publishes
  nothing."
  (:require [waymark10.resource :as res]
            [waymark10.server.discover :as discover]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peer-surface :as surface]
            [waymark10.server.peers :as peers]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.wire :as wire])
  (:import (java.time Instant)
           (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(set! *warn-on-reflection* true)

(defn dark-tools
  "Each mirrored tool whose server is dark now: `dark` on the hello
  answer (R-4.12)."
  [eng]
  (vec (sort (for [row (servers/rows eng)
                   :when (= :dark (:state row))
                   tool (get-in row [:data :tools])]
               (servers/prefixed-name row (str (:name tool)))))))

(defn- serving? [row]
  (and (= "live" (some-> (:state row) name)) (true? (get-in row [:data :serve]))))

(defn- visibility
  "What peer `row` may read here: its serve grant's visibility, or nil
  while that grant is not active."
  [eng row]
  (when-some [gid (some-> (get-in row [:data :serve_grant]) str not-empty)]
    (when (= :active (:standing (grants/grant-standing eng gid)))
      (grants/visibility eng gid (op/principal peers/principal-prefix row)))))

(defn discovery
  "The well-known document's kinds, their entries, its domains and its
  decisions, as `vis` reads them (R-4.2)."
  [eng vis]
  (let [rs (cond->> (inv/resources eng)
             (not (:vocabulary-open? vis)) (filter (fn [[k _]] ((:kind? vis) k))))
        served (set (map key rs))]
    (cond-> {:waymark "10"
             :name (or (:name eng) "waymark")
             :kinds (vec (sort (map (comp name key) rs)))
             :resources (into (sorted-map)
                              (map (fn [[k r]] [(name k) (discover/entry r served)]))
                              rs)}
      (some (comp :domain val) rs)
      (assoc :domains (->> rs (keep (comp :domain val)) (map name) distinct sort vec))

      (some (comp res/decision val) rs)
      (assoc :decisions (->> rs (filter (comp res/decision val)) (map (comp name key)) sort vec)))))

(defonce ^:private sent
  ;; peer id → {:hash :powers} of the last publication the other engine took
  (atom {}))

(defn- with-dark
  "`powers`, keeping each entry of the last publication whose server is
  dark now (R-4.12)."
  [powers before dark]
  (reduce (fn [pw sect]
            (update pw sect #(into (or % {})
                                   (filter (fn [[tool _]] (contains? dark (str tool))))
                                   (get before sect))))
          powers [:links :actions]))

(defn publication
  "What peer `row` may read here, as R-4.1 shapes it; nil when it serves
  nothing."
  [eng row]
  (when (serving? row)
    (when-some [vis (visibility eng row)]
      (let [pub {:protocol 1
                 :waymark "10"
                 :discovery (discovery eng vis)
                 :powers (with-dark (gate/affordances-for eng vis)
                                    (:powers (get @sent (str (:id row))))
                                    (set (dark-tools eng)))}]
        (assoc pub :hash (surface/hash-of pub))))))

(defn publish!
  "Send peer `id` this engine's surface when its hash changed since the
  last one the other engine took, or always with `force?` → the answer
  {:status :body}, {:status 0 :why}, or nil when nothing was sent."
  ([eng id] (publish! eng id false))
  ([eng id force?]
   (let [row (peers/peer-row eng id)
         d (:data row)
         pub (when row (publication eng row))]
     (when (and pub (or force? (not= (:hash pub) (:hash (get @sent (str id))))))
       (let [k (some->> (:own_key d) (secrets/value-of eng) :value peers/private-key)
             url (some-> (:url d) str not-empty)]
         (if-not (and k url (:remote_id d))
           {:status 0 :why "This peer has no url, key or row there to publish to."}
           (let [resp (peers/send! url :put (str "/api/-/peers/" (:remote_id d) "/surface")
                                   k (wire/write-json pub))
                 body (try (wire/read-json (str (:body resp))) (catch Exception _ (:body resp)))]
             (when (peers/ok? resp)
               (swap! sent assoc (str id) (select-keys pub [:hash :powers]))
               (peers/seen! eng id (Instant/now)))
             (assoc resp :body body))))))))

(defn tick!
  "Reckon the surface of each peer this engine serves, and send each one
  that changed."
  [eng]
  (when (contains? (inv/resources eng) :peer)
    (let [st (:storage eng)]
      (doseq [row (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 500})))
              :when (serving? row)]
        (try (publish! eng (:id row)) (catch Exception _ nil))))))

(defn start!
  "The reckoning at boot and each minute after → its executor (the
  :peers module's hook)."
  [eng]
  (let [ex (Executors/newSingleThreadScheduledExecutor
            (reify ThreadFactory
              (newThread [_ r] (doto (Thread. ^Runnable r "peer-surface") (.setDaemon true)))))]
    (.scheduleWithFixedDelay ex ^Runnable (fn [] (try (tick! eng) (catch Throwable _ nil)))
                             0 60 TimeUnit/SECONDS)
    ex))

(defn stop! [ex]
  (when ex (.shutdownNow ^ScheduledExecutorService ex)))
