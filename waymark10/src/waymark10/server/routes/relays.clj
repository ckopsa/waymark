(ns waymark10.server.routes.relays
  "The routes a relay stands on (relay epic 3636bb58, piece 1;
  docs/spec-relay.md). Piece 1 has one, to prove the check:

      GET /api/-/relays/{id}/hello

  THE CREDENTIAL IS A SIGNATURE, and nothing else. Two headers,
  `Waymark-Relay-Timestamp` and `Waymark-Relay-Signature`, never an
  Authorization bearer: wrap-identity reads every bearer as OIDC and
  refuses the rest, so the require-auth gate (oidc-rp/wrap) lets these
  paths through and `authenticate!` judges them. Every route under
  `/api/-/relays/{id}/` calls it first.

  Nothing here logs the signature or echoes it."
  (:require [clojure.string :as str]
            [waymark10.server.problems :as p]
            [waymark10.server.relays :as relays]
            [waymark10.server.router :as router]
            [waymark10.time :refer [instant-of]])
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

(defn- body-bytes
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

(defn authenticate!
  "The check every relay route shares: the live relay `id` whose key
  signed `req`, with the body it read, as {:row :body}; or a 401 whose
  one sentence says which check failed. The signature is never echoed."
  [eng req id]
  (let [row (relays/relay-row eng id)]
    (when-not row
      (refuse! "No relay has this id."))
    (when-not (= "live" (some-> (:state row) name))
      (refuse! "This relay is retired, so no request signed by its key is accepted."))
    (let [raw-ts (some-> (get-in req [:headers timestamp-header]) str str/trim)
          ts (some-> raw-ts parse-long)
          sig (get-in req [:headers signature-header])
          k (relays/public-key (get-in row [:data :public_key]))
          body (body-bytes req)]
      (when-not ts
        (refuse! "The Waymark-Relay-Timestamp header is missing or is not whole seconds since the epoch."))
      (when (> (Math/abs (- (.getEpochSecond (now-of eng)) (long ts))) (long skew-seconds))
        (refuse! "The Waymark-Relay-Timestamp is more than 60 seconds from the engine's clock."))
      (when (str/blank? (str sig))
        (refuse! "The Waymark-Relay-Signature header is missing."))
      (when-not k
        (refuse! "This relay's public key does not decode to an Ed25519 key."))
      (when-not (relays/verifies? k (relays/signed-string (:request-method req) (path-of req)
                                                          raw-ts body)
                                  sig)
        (refuse! "The Waymark-Relay-Signature does not verify against this relay's public key over this method, path, timestamp and body."))
      {:row row :body body})))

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

(defn static
  "The relay's routes, for a module's `:static` bucket."
  [eng]
  [["/api/-/relays/:id/hello" {:get (hello-get eng)}]])
