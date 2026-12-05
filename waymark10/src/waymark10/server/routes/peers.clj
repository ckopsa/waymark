(ns waymark10.server.routes.peers
  "The routes a peer stands on (docs/spec-peering.md § 1.5, § 2, piece 3):

      POST /api/-/peers/{id}/pair     the other engine's key, for this row's code
      GET  /api/-/peers/{id}/hello    the check, proved
      PUT  /api/-/peers/{id}/key      the other engine's new key, after a rotate
      PUT  /api/-/peers/{id}/surface  the other engine's surface (§ 4)

  THE CREDENTIAL IS A SIGNATURE, the relay's (R-2.1): `hello` and `key`
  are judged by `relay-routes/verify!` over the row's
  `peer_public_key`, and the key a rotate replaced for 24 hours. `pair`
  is signed by a key this engine does not know yet: it is judged against
  the key its body names, and opened only by the nonce of the code this
  row shows, within its 15 minutes, one time.

  The engine writes what a request proved through the row's hidden
  doors `paired` and `rekeyed`, as the peers' engine actor, so the log
  says it. Nothing here logs a signature or echoes it."
  (:require [clojure.string :as str]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-surface :as peer-surface]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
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

(defn routes
  "The peer's routes, for the module's `:static` bucket."
  [eng]
  {:module :peers
   :static [["/api/-/peers/:id/pair" {:post (pair-post eng)}]
            ["/api/-/peers/:id/hello" {:get (hello-get eng)}]
            ["/api/-/peers/:id/key" {:put (key-put eng)}]
            ["/api/-/peers/:id/surface" {:put (surface-put eng)}]]})
