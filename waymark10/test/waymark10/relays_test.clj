(ns waymark10.relays-test
  "The relay (relay epic 3636bb58, piece 1; docs/spec-relay.md): a row
  with an Ed25519 public key, and a route that answers only a request
  that key signed.

  Real Postgres. Needs the test database; WAYMARK10_TEST_DSN overrides
  the DSN."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.relays :as relays]
            [waymark10.server.routes.relays :as relay-routes]
            [waymark10.server.store :as store]
            [waymark10.server.store.postgres :as pg]
            [waymark10.test.db :as db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyPair KeyPairGenerator PrivateKey Signature)
           (java.time Instant)
           (java.util Arrays Base64)))

(def ^:dynamic *eng* nil)

(def ^:private tables
  ["relays" "waymark10_transitions" "waymark10_idempotency" "waymark10_drafts"])

(use-fixtures :once
  (fn [f]
    (let [st (pg/storage db/dsn)]
      (try
        (store/with-tx st
          (fn [tx]
            (doseq [table tables]
              (jdbc/execute! tx [(str "DROP TABLE IF EXISTS " table " CASCADE")]))))
        (binding [*eng* (engine/engine {:storage st :resources []})]
          (f))
        (finally (pg/close! st))))))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(defn- key-pair ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn- raw-public
  "Base64 of the 32 raw bytes behind a key pair's X.509 encoding."
  [^KeyPair kp]
  (let [enc (.getEncoded (.getPublic kp))]
    (.encodeToString (Base64/getEncoder)
                     (Arrays/copyOfRange enc (- (alength enc) 32) (alength enc)))))

(defn- sign [^KeyPair kp ^String msg]
  (let [s (Signature/getInstance "Ed25519")]
    (.initSign s ^PrivateKey (.getPrivate kp))
    (.update s (.getBytes msg StandardCharsets/UTF_8))
    (.encodeToString (Base64/getEncoder) (.sign s))))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- row-of [id]
  (relays/relay-row *eng* id))

(def ^:private counter (atom 0))

(defn- make-relay! [^KeyPair kp]
  (:row (inv/create! *eng* :relay
                     {:name (str "relay_" (swap! counter inc))
                      :public_key (raw-public kp)}
                     {:principal colton})))

(defn- hello-door []
  (let [[[_ {door :get}]] (relay-routes/static *eng*)]
    door))

(defn- request
  "A GET of the relay's hello, signed by `kp` over `signed` — the
  method, path, timestamp and body it claims — and sent as `sent`."
  [id kp & {:keys [ts signed-path signed-body body]
            :or {ts (.getEpochSecond (Instant/now))}}]
  (let [path (str "/api/-/relays/" id "/hello")
        body-bytes (fn [s] (.getBytes (str s) StandardCharsets/UTF_8))
        msg (relays/signed-string :get (or signed-path path) ts
                                  (body-bytes (or signed-body body "")))]
    {:request-method :get
     :uri path
     :path-params {:id (str id)}
     :headers {"waymark-relay-timestamp" (str ts)
               "waymark-relay-signature" (sign kp msg)}
     :body body}))

(defn- hello [req]
  ((hello-door) req))

(deftest a-valid-signature-is-accepted-and-stamps-seen-at
  (let [kp (key-pair)
        r (make-relay! kp)
        id (:id r)]
    (is (nil? (get-in (row-of id) [:data :seen_at])))
    (let [out (hello (request id kp))
          body (wire/read-json (:body out))]
      (is (= 200 (:status out)))
      (is (= (get-in r [:data :name]) (:relay body)))
      (is (some? (:seen_at body)))
      (is (some? (get-in (row-of id) [:data :seen_at])) "the request was recorded"))
    (testing "the owner is the person who made it"
      (is (= "colton" (get-in (row-of id) [:data :owner]))))))

(deftest every-bad-request-answers-401
  (let [kp (key-pair)
        id (:id (make-relay! kp))]
    (testing "a wrong key"
      (is (= 401 (:status (refusal #(hello (request id (key-pair))))))))
    (testing "a stale timestamp"
      (is (= 401 (:status (refusal #(hello (request id kp :ts (- (.getEpochSecond (Instant/now)) 120))))))))
    (testing "a changed body"
      (is (= 401 (:status (refusal #(hello (request id kp :signed-body "{\"a\":1}"
                                                    :body "{\"a\":2}")))))))
    (testing "a changed path"
      (is (= 401 (:status (refusal #(hello (request id kp :signed-path "/api/-/relays/other/hello")))))))
    (testing "no signature"
      (is (= 401 (:status (refusal #(hello (update (request id kp) :headers
                                                   dissoc "waymark-relay-signature")))))))
    (testing "the refusal never echoes the signature"
      (let [req (request id (key-pair))
            d (refusal #(hello req))]
        (is (not (.contains (pr-str d) (str (get-in req [:headers "waymark-relay-signature"])))))))
    (is (nil? (get-in (row-of id) [:data :seen_at])) "a refused request is not recorded")))

(deftest a-retired-relay-answers-401
  (let [kp (key-pair)
        id (:id (make-relay! kp))]
    (inv/invoke! *eng* :relay id :retire {} {:principal colton})
    (is (= 401 (:status (refusal #(hello (request id kp))))))
    (testing "and restored, it is accepted again"
      (inv/invoke! *eng* :relay id :restore {} {:principal colton})
      (is (= 200 (:status (hello (request id kp))))))))

(deftest relay-reads-never-connected-and-away
  (let [now (Instant/parse "2026-12-04T12:00:00Z")]
    (is (= "never" (relays/relay-of {:data {}} now)))
    (is (= "connected" (relays/relay-of {:data {:seen_at "2026-12-04T11:59:30Z"}} now)))
    (is (= "away" (relays/relay-of {:data {:seen_at "2026-12-04T11:58:00Z"}} now)))))

(deftest a-malformed-public-key-refuses-at-create
  (doseq [bad ["not base64 at all!"
               (.encodeToString (Base64/getEncoder) (byte-array 31))
               (.encodeToString (Base64/getEncoder) (byte-array 64))]]
    (is (some? (refusal #(inv/create! *eng* :relay
                                      {:name (str "bad_" (swap! counter inc))
                                       :public_key bad}
                                      {:principal colton})))
        bad))
  (testing "and at restate"
    (let [id (:id (make-relay! (key-pair)))
          row (row-of id)]
      (is (some? (refusal #(inv/invoke! *eng* :relay id :restate {:public_key "AAAA"}
                                        {:principal colton
                                         :if-match (inv/etag :relay id (:version row))})))))))

(deftest a-name-is-plain
  (is (some? (refusal #(inv/create! *eng* :relay
                                    {:name "Home Lab" :public_key (raw-public (key-pair))}
                                    {:principal colton})))))
