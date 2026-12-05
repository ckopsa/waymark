(ns waymark10.server.routes.relays
  "The routes a relay stands on (relay epic 3636bb58, pieces 1 and 2;
  docs/spec-relay.md):

      GET  /api/-/relays/{id}/hello           the check, proved
      PUT  /api/-/relays/{id}/servers         the servers it serves
      GET  /api/-/relays/{id}/calls?wait=n    its long poll
      POST /api/-/relays/{id}/calls/{call}    one call's answer

  THE CREDENTIAL IS A SIGNATURE, and nothing else. Two headers,
  `Waymark-Relay-Timestamp` and `Waymark-Relay-Signature`, never an
  Authorization bearer: wrap-identity reads every bearer as OIDC and
  refuses the rest, so the require-auth gate (oidc-rp/wrap) lets these
  paths through and `authenticate!` judges them. Every route under
  `/api/-/relays/{id}/` calls it first.

  Nothing here logs the signature or echoes it."
  (:require [clojure.string :as str]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.problems :as p]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.server.relays :as relays]
            [waymark10.server.router :as router]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.io InputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(def timestamp-header
  "Seconds since the epoch, as ring spells the header (lower case)."
  "waymark-relay-timestamp")

(def signature-header
  "The base64 Ed25519 signature over `relays/signed-string`."
  "waymark-relay-signature")

(def skew-seconds
  "How far a request's timestamp may be from the engine's clock."
  60)

(defn- now-of ^Instant [eng]
  (or (instant-of ((:now-fn eng))) (Instant/now)))

(defn body-of
  "The request's body as bytes, read once; empty when it has none."
  ^bytes [req]
  (let [b (:body req)]
    (cond
      (nil? b) (byte-array 0)
      (bytes? b) b
      (string? b) (.getBytes ^String b StandardCharsets/UTF_8)
      (instance? InputStream b) (.readAllBytes ^InputStream b)
      :else (.getBytes (str b) StandardCharsets/UTF_8))))

(defn- path-of
  "The path with its query string, as the relay signed it."
  [req]
  (str (:uri req)
       (when-some [q (not-empty (str (:query-string req)))]
         (str "?" q))))

(defn- refuse! [why]
  (throw (p/problem :unauthenticated 401 "Unauthenticated" {:detail why})))

(defn verify!
  "The signature check a relay and a peer share (docs/spec-peering.md
  R-2.1). `row` is {:state :data {:peer_public_key :previous_peer_key}},
  nil when the id names none; `noun` is the word its sentences say. →
  {:body} with the body it read, or a 401 whose one sentence says which
  check failed. The signature is never echoed."
  [eng req row noun]
  (when-not row
    (refuse! (str "No " noun " has this id.")))
  (let [st (some-> (:state row) name)]
    (when-not (= "live" st)
      (refuse! (str "This " noun " is " st ", so no request signed by its key is accepted."))))
  (let [raw-ts (some-> (get-in req [:headers timestamp-header]) str str/trim)
        ts (some-> raw-ts parse-long)
        sig (get-in req [:headers signature-header])
        k (relays/public-key (get-in row [:data :peer_public_key]))
        before (relays/public-key (get-in row [:data :previous_peer_key]))
        body (body-of req)]
    (when-not ts
      (refuse! "The Waymark-Relay-Timestamp header is missing or is not whole seconds since the epoch."))
    (when (> (Math/abs (- (.getEpochSecond (now-of eng)) (long ts))) (long skew-seconds))
      (refuse! "The Waymark-Relay-Timestamp is more than 60 seconds from the engine's clock."))
    (when (str/blank? (str sig))
      (refuse! "The Waymark-Relay-Signature header is missing."))
    (when-not k
      (refuse! (str "This " noun "'s public key does not decode to an Ed25519 key.")))
    (let [msg (relays/signed-string (:request-method req) (path-of req) raw-ts body)]
      (when-not (some #(relays/verifies? % msg sig) (remove nil? [k before]))
        (refuse! (str "The Waymark-Relay-Signature does not verify against this " noun
                      "'s public key over this method, path, timestamp and body."))))
    {:body body}))

(defn authenticate!
  "The check every relay route shares: the live relay `id` whose key
  signed `req`, with the body it read, as {:row :body}; or a 401 whose
  one sentence says which check failed (`verify!`)."
  [eng req id]
  (let [row (relays/relay-row eng id)
        {:keys [body]} (verify! eng req
                                (when row
                                  {:state (:state row)
                                   :data {:peer_public_key (get-in row [:data :public_key])}})
                                "relay")]
    {:row row :body body}))

(defn- hello-get
  "GET /api/-/relays/{id}/hello — the relay's name and when it was
  last seen, which this request stamps."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row]} (authenticate! eng req id)]
      (relays/seen! eng id (now-of eng))
      (let [row (or (relays/relay-row eng id) row)]
        (router/json-response 200 {:relay (get-in row [:data :name])
                                   :seen_at (get-in row [:data :seen_at])})))))

;; ── the servers it serves ───────────────────────────────────────────────

(defn- json-of
  "The body as JSON, or nil when it is not."
  [^bytes body]
  (try (wire/read-json (String. body StandardCharsets/UTF_8))
       (catch Exception _ nil)))

(defn- invalid! [why]
  (throw (p/problem :invalid 422 "Invalid body" {:detail why})))

(defn- problem-sentence [e]
  (str (or (:detail (ex-data e)) (ex-message e))))

(defn- publish-one!
  "One entry of a publish, judged against the row of its name: created,
  mirrored, unchanged or refused, as {:name :outcome} with a `why` on a
  refusal. The engine hashes the mirrored list itself, so a relay's
  `tools_hash` is read by nobody."
  [eng relay-row {:keys [name tools]}]
  (let [relay-id (str (:id relay-row))
        relay-name (get-in relay-row [:data :name])
        nm (str name)
        mirrored (->> tools (map servers/mirror-entry) (sort-by :name) vec)
        hash (servers/tools-hash mirrored)
        row (servers/row-by-name eng nm)
        d (:data row)
        refused (fn [why] {:name nm :outcome "refused" :why why})]
    (cond
      (nil? row)
      (try
        (relay-calls/publish! relay-id nm mirrored)
        (inv/create! eng :mcp_server
                     {:name nm :transport "relay" :relay relay-id :powers []
                      :note (str "Published by the relay " relay-name
                                 ". No power reaches its tools until a person maps one.")}
                     {:principal servers/engine-actor})
        {:name nm :outcome "created"}
        (catch Exception e
          (relay-calls/publish! relay-id nm nil)
          (refused (str "The engine did not create a server named " nm ": "
                        (problem-sentence e)))))

      (not (and (servers/relay? row) (= relay-id (str (:relay d)))))
      (refused (str "The name " nm " is held by another server row, which this"
                    " relay does not serve; nothing was changed."))

      (= :retired (:state row))
      (refused (str "The server " nm " is retired; a person restores it before"
                    " this relay may publish it again."))

      :else
      (do (relay-calls/publish! relay-id nm mirrored)
          (if (and (= :live (:state row)) (not= hash (:tools_hash d)))
            (do (inv/invoke! eng :mcp_server (str (:id row)) :discover
                             {:seen_hash hash} {:principal servers/engine-actor})
                {:name nm :outcome "mirrored"})
            {:name nm :outcome "unchanged"})))))

(defn- servers-put
  "PUT /api/-/relays/{id}/servers — the whole set of servers this relay
  serves, each {name, tools, tools_hash}; the answer names each one's
  outcome (`publish-one!`)."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row body]} (authenticate! eng req id)
          entries (:servers (json-of body))]
      (relays/seen! eng id (now-of eng))
      (when-not (and (sequential? entries)
                     (every? #(and (map? %) (string? (:name %))
                                   (sequential? (or (:tools %) [])))
                             entries))
        (invalid! "Send {\"servers\": [{\"name\", \"tools\", \"tools_hash\"}]}: each server's name and what it answers to tools/list."))
      (router/json-response 200 {:servers (mapv #(publish-one! eng row %) entries)}))))

;; ── the calls it carries ────────────────────────────────────────────────

(def max-wait-seconds
  "The longest a relay's long poll waits for a call."
  30)

(defn- wait-of
  "The poll's `wait`, in seconds, from 0 to `max-wait-seconds`; the
  longest when it names none."
  [req]
  (let [s (or (get-in req [:query-params "wait"])
              (second (re-find #"(?:^|&)wait=(\d+)" (str (:query-string req)))))]
    (-> (or (some-> s str str/trim parse-long) max-wait-seconds)
        (max 0)
        (min (long max-wait-seconds)))))

(defn- calls-get
  "GET /api/-/relays/{id}/calls?wait=n — the calls waiting on this
  relay, as soon as one waits, or an empty list when the wait ends.
  It stamps `seen_at` as it starts and as it answers."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (authenticate! eng req id)
    (relays/seen! eng id (now-of eng))
    (let [calls (relay-calls/take! id (* 1000 (long (wait-of req))))]
      (relays/seen! eng id (now-of eng))
      (router/json-response 200 {:calls calls}))))

(defn- call-post
  "POST /api/-/relays/{id}/calls/{call} — {result} or {error:
  {message}}, handed to the caller that waits. The first answer wins; a
  second, or one for a call nobody waits on, is a 200 that lands
  nothing."
  [eng]
  (fn [{{:keys [id call]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          doc (json-of body)
          answer (cond
                   (and (map? doc) (map? (:error doc)))
                   {:error (str (or (get-in doc [:error :message])
                                    "the server answered an error"))}
                   (and (map? doc) (contains? doc :result))
                   {:result (:result doc)})]
      (relays/seen! eng id (now-of eng))
      (when-not answer
        (invalid! "Send {\"result\": ...} or {\"error\": {\"message\": ...}}."))
      (router/json-response 200 {:id (str call)
                                 :landed (relay-calls/answer! id call answer)}))))

(defn static
  "The relay's routes, for a module's `:static` bucket."
  [eng]
  [["/api/-/relays/:id/hello" {:get (hello-get eng)}]
   ["/api/-/relays/:id/servers" {:put (servers-put eng)}]
   ["/api/-/relays/:id/calls" {:get (calls-get eng)}]
   ["/api/-/relays/:id/calls/:call" {:post (call-post eng)}]])
