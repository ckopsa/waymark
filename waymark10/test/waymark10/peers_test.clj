(ns waymark10.peers-test
  "The peer and its pairing (docs/spec-peering.md § 1.1 to § 1.5, piece
  3): two engines in one JVM, each on its own memory store, each
  reaching the other through `waymark10.client`'s :handler transport
  (`peers/handlers`). They pair in the two steps of R-1.32, each row
  reads connected, and a rotate completes with no person on the other
  engine."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "relay" :actions []}])

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine, reachable from the other at its own url."
  [_label]
  (let [url (str "http://localhost:" (+ 7100 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources []})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding!
  "Give `p` a live grant of `scope` on `eng`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- row-of [eng id]
  (peers/peer-row eng id))

(defn- state-of [eng id]
  (some-> (:state (row-of eng id)) name))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- paired-pair
  "The two steps of R-1.32. → {:hosted :laptop :hid :lid :code}."
  []
  (let [{hosted :eng hosted-url :url} (engine-at "hosted")
        {laptop :eng} (engine-at "laptop")
        ;; 1. the hosted engine mounts the laptop, and answers a code
        h (:row (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                             {:principal colton}))
        code (get-in h [:data :pairing_code])
        ;; 2. the laptop serves the hosted engine, from the code, and
        ;;    its person approves it
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :pairing_code code
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))]
    {:hosted hosted :laptop laptop :hosted-url hosted-url
     :hid (str (:id h)) :lid (str (:id l)) :code code :h h :l l}))

(deftest two-engines-pair-in-two-steps
  (let [{:keys [hosted laptop hid lid code h l]} (paired-pair)]
    (testing "step 1: a peer with serve off is born live, with a key pair and a code (R-1.27, R-1.28)"
      (is (= :live (:state h)))
      (is (string? code))
      (is (= hid (:peer (peers/read-code code))))
      (is (= (get-in h [:data :own_public_key]) (:key (peers/read-code code))))
      (is (some? (get-in h [:data :own_key])) "the private key is in a secret row")
      (is (= "colton" (get-in h [:data :owner]))))
    (testing "step 2: the laptop's create pairs the two sides (R-1.29)"
      (is (= :proposed (:state l)) "its serve part waits for a person")
      (is (= (get-in h [:data :own_public_key]) (get-in l [:data :peer_public_key])))
      (is (= hid (get-in l [:data :remote_id])))
      (is (nil? (get-in l [:data :pairing_code])) "it needs no code of its own")
      (let [h' (row-of hosted hid)]
        (is (= (get-in l [:data :own_public_key]) (get-in h' [:data :peer_public_key])))
        (is (= lid (get-in h' [:data :remote_id])))
        (is (nil? (get-in h' [:data :pairing_code])) "the code is spent")))
    (testing "the person approves their own peer, within their grant (R-10.8)"
      (inv/invoke! laptop :peer lid :approve {} {:principal colton})
      (is (= "live" (state-of laptop lid)))
      (is (some? (get-in (row-of laptop lid) [:data :serve_grant]))))
    (testing "each row reads connected"
      (is (= "connected" (peers/link-of (row-of hosted hid) (Instant/now))))
      (is (= "connected" (peers/link-of (row-of laptop lid) (Instant/now)))))
    (testing "hello answers, signed by the laptop's key (R-2.2)"
      (let [{:keys [status body]} (peers/hello! laptop lid)]
        (is (= 200 status) (pr-str body))
        (is (= "laptop" (:peer body)))
        (is (= 1 (:protocol body)))
        (is (some? (:clock body)))))))

(deftest a-nonce-works-one-time
  (let [{:keys [code hosted-url]} (paired-pair)
        {third :eng} (engine-at "third")
        r (:row (inv/create! third :peer {:name "hosted" :url hosted-url :pairing_code code}
                             {:principal colton}))]
    (is (nil? (get-in r [:data :paired_at])))
    (is (some? (get-in r [:data :refused])))
    (is (string? (get-in r [:data :pairing_code])) "it shows its own code instead (R-1.30)")))

(deftest an-unreachable-maker-pairs-through-the-door
  (let [{laptop :eng} (engine-at "laptop")
        {hosted :eng hosted-url :url} (engine-at "hosted")
        ;; the laptop makes the code, behind its router: no url reaches it
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :serve false}
                             {:principal colton}))
        lid (str (:id l))
        h (:row (inv/create! hosted :peer {:name "laptop" :pairing_code (get-in l [:data :pairing_code])}
                             {:principal colton}))
        hid (str (:id h))]
    (is (string? (get-in h [:data :refused])) "the hosted engine could not reach the laptop")
    (is (string? (get-in h [:data :pairing_code])) "so it shows its own code")
    (inv/invoke! laptop :peer lid :pair {:pairing_code (get-in h [:data :pairing_code])}
                 {:principal colton})
    (let [l' (row-of laptop lid) h' (row-of hosted hid)]
      (is (= (get-in h' [:data :own_public_key]) (get-in l' [:data :peer_public_key])))
      (is (= (get-in l' [:data :own_public_key]) (get-in h' [:data :peer_public_key])))
      (is (= hid (get-in l' [:data :remote_id])))
      (is (nil? (get-in h' [:data :pairing_code])) "the hosted engine's code is spent"))
    (is (= 200 (:status (peers/hello! laptop lid))))))

(deftest a-rotate-needs-no-person-on-the-other-engine
  (let [{:keys [hosted laptop hid lid]} (paired-pair)
        _ (inv/invoke! laptop :peer lid :approve {} {:principal colton})
        old (get-in (row-of laptop lid) [:data :own_public_key])]
    (inv/invoke! laptop :peer lid :rotate {} {:principal colton :idempotency-key (str "rotate/" lid)})
    (let [l (row-of laptop lid) h (row-of hosted hid)]
      (is (not= old (get-in l [:data :own_public_key])))
      (is (= (get-in l [:data :own_public_key]) (get-in h [:data :peer_public_key])))
      (is (= old (get-in h [:data :previous_peer_key])) "the old key is kept for 24 hours")
      (is (some? (get-in l [:data :previous_key]))))
    (testing "the new key signs"
      (is (= 200 (:status (peers/hello! laptop lid)))))))

(deftest a-bad-signature-answers-401
  (let [{:keys [laptop lid hid hosted-url]} (paired-pair)
        k (.getPrivate (peers/new-key-pair))]
    (is (= 401 (:status (peers/send! hosted-url :get (str "/api/-/peers/" hid "/hello") k nil))))
    (is (= 200 (:status (peers/hello! laptop lid))))))

(deftest a-peer-cannot-propose-a-peer
  (let [{eng :eng} (engine-at "solo")
        p (t/principal {:id "peer:x" :type :agent :display "x"})]
    (is (some? (refusal #(inv/create! eng :peer {:name "other"} {:principal p}))))))

(deftest an-expired-or-bad-code-refuses
  (let [{eng :eng} (engine-at "solo")
        stale (peers/pairing-code {:peer "p1" :key (peers/raw-public (peers/new-key-pair))
                                   :nonce "n" :expires "2020-01-01T00:00:00Z"})]
    (is (some? (refusal #(inv/create! eng :peer {:name "old" :pairing_code stale}
                                     {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "junk" :pairing_code "not a code"}
                                     {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "Not Plain"} {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "plain" :url "http://example.com"}
                                     {:principal colton}))))))
