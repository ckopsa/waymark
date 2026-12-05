(ns waymark10.server.routes.peers
  "The routes a peer stands on (docs/spec-peering.md § 1.5, § 2, piece 3):

      POST /api/-/peers/{id}/pair     the other engine's key, for this row's code
      GET  /api/-/peers/{id}/hello    the check, proved
      PUT  /api/-/peers/{id}/key      the other engine's new key, after a rotate
      PUT  /api/-/peers/{id}/surface  the other engine's surface (§ 4)
      GET  /api/-/peers/{id}/calls?wait=n    its long poll, in poll mode (R-2.4)
      POST /api/-/peers/{id}/calls/{call}    one call's answer (R-2.5)
      POST /api/-/peers/{id}/forward         one call, in direct mode (R-2.12)
      GET  /api/-/peers/{id}/events          the reverse leg, direct mode (R-14.6)
      POST /api/-/peers/{id}/events          the reverse leg, poll mode (R-14.6)
      GET  /api/-/via/{peer}/…               the mount: a peer's kind, read (piece 5c)

  THE CREDENTIAL IS A SIGNATURE, the relay's (R-2.1): `hello` and `key`
  are judged by `relay-routes/verify!` over the row's
  `peer_public_key`, and the key a rotate replaced for 24 hours. `pair`
  is signed by a key this engine does not know yet: it is judged against
  the key its body names, and opened only by the nonce of the code this
  row shows, within its 15 minutes, one time.

  The engine writes what a request proved through the row's hidden
  doors `paired` and `rekeyed`, as the peers' engine actor, so the log
  says it. Nothing here logs a signature or echoes it.

  THE MOUNT is judged otherwise: by the caller's sight of the remote kind
  its path names (owner/sees?, R-5.1), then forwarded by the link
  (peer-calls/forward!) and its answer rewritten (peering/rewrite, § 6)."
  (:require [clojure.string :as str]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peer-surface :as peer-surface]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peering.rewrite :as rewrite]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.server.relays :as relays]
            [waymark10.server.router :as router]
            [waymark10.server.routes.relays :as relay-routes]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(defn- now-of ^Instant [eng]
  (or (instant-of ((:now-fn eng))) (Instant/now)))

(defn- refuse! [why]
  (throw (p/problem :unauthenticated 401 "Unauthenticated" {:detail why})))

(defn- invalid! [why]
  (throw (p/problem :invalid 422 "Invalid body" {:detail why})))

(defn- json-of [^bytes body]
  (try (wire/read-json (String. body StandardCharsets/UTF_8))
       (catch Exception _ nil)))

(defn- signing-row
  "The row as the signature check reads it (R-2.1): its state, its key,
  and the key a rotate replaced while it is still accepted."
  [row ^Instant now]
  (when row
    (let [d (:data row)
          until (instant-of (:previous_peer_key_until d))]
      {:state (:state row)
       :data {:peer_public_key (:peer_public_key d)
              :previous_peer_key (when (and until (.isAfter until now))
                                   (:previous_peer_key d))}})))

(defn- authenticate!
  "The peer `id` whose key signed `req`, with the body it read, as {:row
  :body}; or the 401 of the relay's sentences, with peer for relay."
  [eng req id]
  (let [row (peers/peer-row eng id)
        {:keys [body]} (relay-routes/verify! eng req (signing-row row (now-of eng)) "peer")]
    {:row row :body body}))

(defn- hello-get
  "GET /api/-/peers/{id}/hello — {peer, seen_at, protocol, clock}
  (R-2.2); the request stamps `seen_at`."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row]} (authenticate! eng req id)]
      (peers/seen! eng id (now-of eng))
      (let [row (or (peers/peer-row eng id) row)]
        (router/json-response 200 {:peer (get-in row [:data :name])
                                   :seen_at (get-in row [:data :seen_at])
                                   :protocol 1
                                   :clock (str (now-of eng))
                                   :dark (remote/dark-tools eng)})))))

(defn- same? [a b]
  (MessageDigest/isEqual (.getBytes (str a) StandardCharsets/UTF_8)
                         (.getBytes (str b) StandardCharsets/UTF_8)))

(defn- pair-post
  "POST /api/-/peers/{id}/pair — {nonce, public_key, peer}: the other
  engine's key, for the code this row shows (R-1.29). The body's key
  signs the request; the nonce works one time, within its 15 minutes."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [row (peers/peer-row eng id)
          st (some-> (:state row) name)
          code (peers/read-code (get-in row [:data :pairing_code]))
          now (now-of eng)]
      (when-not row (refuse! "No peer has this id."))
      (when (= "retired" st)
        (refuse! "This peer is retired, so no request signed by its key is accepted."))
      (when-not (and code (peers/current-code? code now))
        (refuse! "This peer shows no pairing code that is still current; ask its engine for a new one."))
      (let [bs (relay-routes/body-of req)
            doc (json-of bs)
            _ (relay-routes/verify! eng (assoc req :body bs)
                                    {:state :live :data {:peer_public_key (:public_key doc)}}
                                    "peer")
            held (get-in row [:data :peer_public_key])]
        (when-not (same? (:nonce code) (:nonce doc))
          (refuse! "The nonce is not the one this peer's pairing code holds."))
        (when (and (some? held) (not= held (:public_key doc)))
          (refuse! "This peer is paired with another key already; pair it again from a new code."))
        (inv/invoke! eng :peer (str id) :paired
                     (cond-> {:peer_public_key (str (:public_key doc))}
                       (string? (:peer doc)) (assoc :remote_id (:peer doc)))
                     {:principal peers/engine-actor})
        (router/json-response 200 {:peer (get-in row [:data :name]) :paired true})))))

(defn- key-put
  "PUT /api/-/peers/{id}/key — {public_key, nonce, proof}: the other
  engine's new key (R-1.31), the request signed by its old key and the
  nonce by the new one. The old key is accepted 24 hours more."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          {:keys [public_key nonce proof]} (json-of body)
          k (relays/public-key public_key)]
      (when-not k
        (invalid! "Send {\"public_key\", \"nonce\", \"proof\"}: the new public key, as base64 of its 32 raw bytes."))
      (when-not (and (string? nonce) (not (str/blank? nonce)) (relays/verifies? k nonce proof))
        (invalid! "The proof does not verify against the new public key over the nonce."))
      (peers/seen! eng id (now-of eng))
      (inv/invoke! eng :peer (str id) :rekeyed {:peer_public_key public_key}
                   {:principal peers/engine-actor})
      (router/json-response 200 {:peer (get-in (peers/peer-row eng id) [:data :name]) :rotated true}))))

(defn- surface-put
  "PUT /api/-/peers/{id}/surface — the other engine's publication
  (R-4.1): {peer, outcome mirrored|unchanged}, the 422 of R-4.3 or the
  429 of R-4.13."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row body]} (authenticate! eng req id)
          doc (json-of body)]
      (when-not (map? doc)
        (invalid! "Send the publication: {\"protocol\", \"waymark\", \"discovery\", \"powers\", \"hash\"}."))
      (peers/seen! eng id (now-of eng))
      (router/json-response 200 (peer-surface/publish! eng row doc (now-of eng))))))

;; ── the link (R-2.4 to R-2.13) ──────────────────────────────────────────

(defn- query-param [req k]
  (or (get-in req [:query-params k])
      (second (re-find (re-pattern (str "(?:^|&)" k "=([^&]*)")) (str (:query-string req))))))

(defn- wait-of
  "The poll's `wait`, in seconds, from 0 to the relay's 30; the longest
  when it names none."
  [req]
  (let [most (long relay-routes/max-wait-seconds)]
    (-> (or (some-> (query-param req "wait") str str/trim parse-long) most)
        (max 0)
        (min most))))

(defn- calls-get
  "GET /api/-/peers/{id}/calls?wait=n — the calls this engine forwards to
  the peer, as soon as one waits, or an empty list when the wait ends
  (R-2.4). It stamps `seen_at` as it starts and as it answers."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (authenticate! eng req id)
    (peers/seen! eng id (now-of eng))
    (let [calls (relay-calls/take! id (* 1000 (long (wait-of req))))]
      (peers/seen! eng id (now-of eng))
      (router/json-response 200 {:calls calls}))))

(defn- call-post
  "POST /api/-/peers/{id}/calls/{call} — {status, headers, body}, handed
  to the caller that waits (R-2.5). The first answer wins; a second, or
  one for a call nobody waits on, is a 200 that lands nothing."
  [eng]
  (fn [{{:keys [id call]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          doc (json-of body)]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (integer? (:status doc)))
        (invalid! "Send the answer: {\"status\", \"headers\", \"body\"}."))
      (router/json-response 200 {:id (str call)
                                 :landed (relay-calls/answer! id call (select-keys doc [:status :headers :body]))}))))

(defn- forward-post
  "POST /api/-/peers/{id}/forward — the call of R-2.4 without its id,
  run here as peer:<id> with its serve grant → the answer of R-2.5
  (R-2.12)."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          doc (json-of body)]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (string? (:method doc)) (string? (:path doc))
                     (contains? #{nil "request"} (:type doc)))
        (invalid! "Send the call: {\"type\": \"request\", \"method\", \"path\", \"query\", \"headers\", \"body\"}."))
      (router/json-response 200 (peer-calls/serve! eng id doc)))))

(defn- events-get
  "GET /api/-/peers/{id}/events?after=<seq>&wait=n — the reverse leg of
  direct mode (R-14.6). It carries no frames yet (piece 8): it waits,
  then answers none."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (authenticate! eng req id)
    (peers/seen! eng id (now-of eng))
    (let [after (some-> (query-param req "after") str str/trim parse-long)]
      (Thread/sleep (* 1000 (long (wait-of req))))
      (router/json-response 200 {:frames [] :after after}))))

(defn- events-post
  "POST /api/-/peers/{id}/events — {frames}: the reverse leg of poll mode
  (R-14.6). It carries no frames yet (piece 8): it takes none."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (authenticate! eng req id)
    (peers/seen! eng id (now-of eng))
    (router/json-response 200 {:taken 0})))

;; ── the mount (R-5.1, R-5.2, § 6) ──────────────────────────────────────

(defn- named-in
  "The remote name `path` speaks of, read from the path alone, so the
  refusal reads the same whether the kind is there or not."
  [peer path]
  (let [[a b] (str/split (str path) #"/")]
    (str peer "~" (if (= "schemas" a) b a))))

(defn- mount
  "ANY /api/-/via/{peer}/… — a read of a peer's kind. The kind is the
  one whose published href the path is under (R-5.2). A caller who does
  not see it (owner/sees?: the peer stands and publishes it, the grant
  names it, the owner rule admits the caller) gets the not-found of a
  kind that does not exist, and nothing is forwarded. A method that is
  not a read is refused: piece 6 adds the writes. Otherwise the request
  goes, without the mount, to the peer (peer-calls/forward!), and its
  answer comes back rewritten (§ 6)."
  [eng]
  (fn [{{:keys [peer path]} :path-params :as req}]
    (let [find-rows (owner/finder eng)
          remote-path (str "/api/" path)
          row (when (rewrite/clean? path) (owner/peer-named find-rows peer))
          pub (some-> row owner/publication-of)
          k (some-> pub (rewrite/kind-of remote-path))
          vis (router/visibility-of req)
          caller (owner/caller-of eng (router/principal-of req) vis)]
      (when-not (and k (owner/sees? find-rows caller vis (str peer "~" k)))
        (throw (p/not-found "kind" (named-in peer path))))
      (when-not (= :get (:request-method req))
        (throw (p/problem :method-not-allowed 405 "Not a read"
                          {:detail "The mount forwards reads only: GET of a collection, a row, a schema or a history."
                           :waymark10/headers {"Allow" "GET"}})))
      (rewrite/answer peer (rewrite/served pub)
                      (peer-calls/forward! eng (str (:id row))
                                           {:method :get
                                            :path remote-path
                                            :query (:query-string req)
                                            :headers (:headers req)})))))

(defn routes
  "The peer's routes, for the module's `:static` bucket."
  [eng]
  {:module :peers
   :static [["/api/-/peers/:id/pair" {:post (pair-post eng)}]
            ["/api/-/peers/:id/hello" {:get (hello-get eng)}]
            ["/api/-/peers/:id/key" {:put (key-put eng)}]
            ["/api/-/peers/:id/surface" {:put (surface-put eng)}]
            ["/api/-/peers/:id/calls" {:get (calls-get eng)}]
            ["/api/-/peers/:id/calls/:call" {:post (call-post eng)}]
            ["/api/-/peers/:id/forward" {:post (forward-post eng)}]
            ["/api/-/peers/:id/events" {:get (events-get eng) :post (events-post eng)}]
            ["/api/-/via/:peer/*path" {:handler (mount eng)}]]})
