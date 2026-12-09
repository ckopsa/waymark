(ns waymark10.server.routes.powers
  "The power door over HTTP (docs/spec-peering.md R-7.1): on each
  engine, not only for peering.

  `GET /api/-/powers` — the `waymark_powers` document: the live
  servers' tools the presented grant admits, with each mounted peer's
  tools it holds under `{peer}~` (`peer-surface/powers-merged`).
  `POST /api/-/powers/{tool}` — `{arguments, why}` gives the
  `waymark_power` answer. A `{peer}~{tool}` name is forwarded to that
  peer's own power door (peer-calls/power!, R-7.3); the `~` decides
  before any name resolves here (R-3.3). Every other name is the power
  door's, judged as the MCP door judges it (gate-proxy/invoke-for).

  A call a peer sent may not name a `~` tool: protocol 1 has no chains
  (R-3.5).

  The routes ride routes/gate.clj's module and its `:static` bucket,
  for the reason that file gives."
  (:require [clojure.string :as str]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peer-surface :as peer-surface]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(defn- named!
  "The gate door's refusal of the anonymous, verbatim."
  [req]
  (let [principal (router/principal-of req)]
    (when (or (nil? principal)
              (= (:id principal) (:id t/anonymous)))
      (throw (p/problem :not-found 404 "Not found"
                        {:detail "No such route."})))))

(defn- query-param ^String [req k]
  (or (get-in req [:query-params k])
      (when-let [^String v (second (re-find (re-pattern (str "(?:^|&)" k "=([^&]*)"))
                                            (str (:query-string req))))]
        (java.net.URLDecoder/decode v "UTF-8"))))

(defn narrowing
  "`?tools=a,b` and `?include=index`, as waymark_powers takes its
  `tools` and `include` (ticket 8af6d816); routes/gate.clj reads it too."
  [req]
  (let [tools (query-param req "tools")
        include (query-param req "include")]
    (cond-> {}
      (some? tools) (assoc :tools (vec (remove str/blank? (str/split (str tools) #","))))
      (some? include) (assoc :include include))))

(defn- document [eng rpc]
  (fn [req]
    (named! req)
    (let [vis (router/visibility-of req)]
      (router/json-response
       200 (peer-surface/powers-narrowed
            (peer-surface/powers-merged eng vis (router/principal-of req)
                                        (gate/affordances-for rpc vis))
            (narrowing req))))))

(defn- invoke [eng rpc]
  (fn [req]
    (named! req)
    (let [tool (str (get-in req [:path-params :tool]))
          {:keys [arguments why]} (router/read-body req)
          args (cond-> (if (map? arguments) arguments {})
                 (and (some? why) (nil? (:why arguments))) (assoc :why why))
          principal (router/principal-of req)
          vis (router/visibility-of req)]
      (router/json-response
       200 (cond
             (not (str/includes? tool "~"))
             (gate/invoke-for rpc vis tool args
                              {:caller (:id principal) :principal principal})

             (:waymark10/peer-call req)
             (throw (p/problem :not-found 404 "Not found"
                               {:detail (str "No power tool " (pr-str tool) ".")}))

             :else (peer-calls/power! eng vis principal tool args))))))

(defn static
  "The two routes, for routes/gate.clj's `:static` bucket."
  [eng rpc]
  [["/api/-/powers" {:get (document eng rpc)}]
   ["/api/-/powers/:tool" {:post (invoke eng rpc)}]])
