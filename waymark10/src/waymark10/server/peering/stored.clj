(ns waymark10.server.peering.stored
  "Stored queries on remote kinds (docs/spec-peering.md § 14.3, piece
  10).

  A saved view or a dashboard tile on `{peer}~{kind}` is a STORED QUERY:
  the local row keeps `{kind, where, sort, fields}` and nothing else
  (R-14.21). `run` sends it to the other engine through the link
  (peer-calls/forward!), as the viewer, limited to 5 seconds, and the
  answer is not kept (R-14.22). It answers

  - {:state \"ok\" :total :body}: the other engine answered the query;
  - {:state \"away\" :seen_at}: the peer is away or not live, or gave no
    answer in the 5 seconds (R-14.23);
  - {:state \"refused\" :problems}: a filter the query names is no longer
    published (R-14.25), or the other engine refused the query;
  - {:state \"gone\"}: no standing peer publishes the kind, or the viewer
    does not see it — one answer for the two, as at the mount.

  Each answer names its `:peer`. `tiles` runs the tiles of a dashboard,
  the remote ones in parallel; a remote tile is a count, `rows=none`
  (R-14.23). A local tile is the collection it always was, which the
  client reads itself.

  Loading this namespace fills waymark10.stored-query/publisher, so the
  saved_view and dashboard_slot guards judge a remote `where` against
  the published `filters`."
  (:require [clojure.string :as str]
            [waymark10.saved-view :as sv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.owner :as owner]
            [waymark10.stored-query :as sq]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(def limit-ms
  "How long one stored query waits on the other engine (R-14.23)."
  5000)

(def ^:private away-types
  "The link's problems that say the peer did not answer."
  #{"peer-away" "peer-timeout" "peer-not-live"})

(defn- json-of [s]
  (if (map? s) s (try (wire/read-json (str s)) (catch Exception _ nil))))

(defn- problem-type
  "The last segment of a problem document's `type`."
  [doc]
  (some-> (:type doc) str (str/split #"/") last (str/replace #"^:" "")))

(defn query-string
  "Stored query `q` as the query string of the collection door: its
  `where` as stored (already in the door's own grammar), `sort`,
  `fields`, and `rows=none` for a count."
  [{:keys [where sort fields count?]}]
  (->> [(some-> where str str/trim not-empty)
        (some->> sort str str/trim not-empty (str "sort="))
        (when (seq fields) (str "fields=" (str/join "," (map name fields))))
        (when count? "rows=none")]
       (remove nil?)
       (str/join "&")
       not-empty))

(defn- away [pn row]
  {:state "away" :peer pn :seen_at (get-in row [:data :seen_at])})

(defn run
  "R-14.22: stored query `q`, {:kind :where :sort :fields :count?}, on a
  remote kind, answered live by the other engine for the viewer
  `principal`, whose visibility is `vis`."
  [eng principal vis {:keys [kind where] :as q}]
  (let [find-rows (owner/finder eng)
        [pn k] (owner/split kind)
        row (when pn (owner/peer-named find-rows pn))
        entry (some-> row owner/publication-of (get-in [:discovery :resources (keyword k)]))
        href (some-> (:href entry) str not-empty)]
    (if-not (and href
                 (owner/sees? find-rows (owner/caller-of eng principal vis) vis (str kind)))
      {:state "gone" :peer pn}
      (if-some [ps (seq (sq/filter-problems
                         kind (mapv #(if (keyword? %) (name %) (str %)) (:filters entry))
                         (sv/parse-where where)))]
        {:state "refused" :peer pn :problems (vec ps)}
        (let [resp (binding [peer-calls/*answer-ms* limit-ms]
                     (peer-calls/forward!
                      eng (str (:id row))
                      (cond-> {:method :get
                               :path href
                               :query (query-string q)
                               :headers {"accept" "application/json"}}
                        (:id principal) (assoc :caller {:principal (str (:id principal))}))))
              status (long (or (:status resp) 0))
              doc (json-of (:body resp))]
          (cond
            (= 200 status) {:state "ok" :peer pn
                            :total (get-in doc [:data :total])
                            :body doc}
            (contains? away-types (problem-type doc)) (away pn row)
            (contains? #{403 404 410} status) {:state "gone" :peer pn}
            :else {:state "refused" :peer pn
                   :problems [(str (or (:detail doc) (:title doc)
                                       (str "peer " pn " answered " status)))]}))))))

(defn tiles
  "R-14.23: one tile for each slot row of `slots`, in their order, as
  the viewer `principal` with visibility `vis`. A remote tile runs its
  count through `run`, each in parallel with the others; one that has
  no answer in its 5 seconds shows `away`. A local tile says `local`,
  and the client reads its collection as it always has."
  [eng principal vis slots]
  (let [base (fn [slot]
               {:slot (str (:id slot))
                :label (get-in slot [:data :label])
                :target (str (get-in slot [:data :target]))})
        running (mapv (fn [slot]
                        (let [b (base slot)]
                          (if (sq/remote? (:target b))
                            [b (future
                                 (dissoc (run eng principal vis
                                              {:kind (:target b)
                                               :where (get-in slot [:data :where])
                                               :count? true})
                                         :body))]
                            [b nil])))
                      slots)]
    (mapv (fn [[b f]]
            (if (nil? f)
              (assoc b :state "local")
              (let [t (deref f (+ (long limit-ms) 1000) ::late)]
                (if (= ::late t)
                  (let [[pn _] (owner/split (:target b))]
                    (future-cancel f)
                    (merge b (away pn (owner/peer-named (owner/finder eng) pn))))
                  (merge b t)))))
          running)))

(reset! sq/publisher #'owner/published)
(reset! sq/runner #'run)
