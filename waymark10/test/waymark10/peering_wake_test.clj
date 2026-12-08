(ns waymark10.peering-wake-test
  "A serving engine in poll mode whose machine sleeps and wakes
  (docs/spec-peering.md R-2.17): two engines in one JVM, paired as
  peering_unanswered_test pairs them. The laptop's answer path fails for
  a time — a call that throws, then a dead connection, then a clock
  that jumps 2 hours — and the next forwarded call is answered with no
  restart, while the laptop's row says why in between."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions []}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Closing is acknowledged."}
             :display {:label "Close" :order 1 :description "Close this ticket"}}}}))

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 7700 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- paired
  "The hosted engine mounts the laptop's tickets and has no url of it:
  poll mode. → {:hosted :laptop :hid :lid :tid}."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (inv/create! hosted :peer {:name "laptop" :mount true :serve false} {:principal colton})
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    {:hosted hosted :laptop laptop :hid (str (:id (:row h))) :lid lid :tid (str (:id tk))}))

(defn- forwarded
  "One call forwarded by the hosted engine and taken by one poll of the
  laptop → {:calls :status}."
  [{:keys [hosted laptop hid lid tid]}]
  (let [answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))
        poll (remote/poll-once! laptop lid 5)]
    {:calls (:calls poll) :status (:status (deref answer 10000 nil))}))

(defn- said
  "The laptop's `refused` once `ok?` holds of it, or as it is after 3 s."
  [{:keys [laptop lid]} ok?]
  (loop [n 0]
    (let [s (get-in (peers/peer-row laptop lid) [:data :refused])]
      (if (or (ok? s) (>= n 60))
        s
        (do (Thread/sleep 50) (recur (inc n)))))))

(def ^:private head "This engine took a call from hosted and could not answer it: ")

(defn- says? [cause]
  (fn [s] (and (string? s) (str/starts-with? s (str head cause)))))

(deftest a-serving-engine-answers-again-after-a-sleep-and-wake
  (let [p (paired)]
    (binding [peer-calls/*answer-ms* 1500]
      (testing "a call that throws is answered with a 502, and the row says why"
        (with-redefs [peer-calls/serve! (fn [& _] (throw (ex-info "boom" {})))]
          (let [{:keys [calls status]} (forwarded p)]
            (is (= 1 calls))
            (is (= 502 status))))
        (is ((says? "boom") (said p (says? "boom")))))
      (testing "a dead connection: each post fails, and the row says why"
        (let [send peers/send!]
          (with-redefs [peers/send! (fn [url method path k body]
                                      (if (= :post method)
                                        {:status 0 :why "Connection reset by peer"}
                                        (send url method path k body)))]
            (let [{:keys [calls status]} (forwarded p)]
              (is (= 1 calls))
              (is (= 504 status)))))
        (is ((says? "Connection reset by peer") (said p (says? "Connection reset by peer")))))
      (testing "a clock that jumps 2 hours lets the call go, and the row says why"
        (let [reads (atom 0)]
          (binding [remote/*clock-ms* (fn [] (+ (quot (System/nanoTime) 1000000)
                                                (if (> (long (swap! reads inc)) 1) 7200000 0)))]
            (let [{:keys [calls status]} (forwarded p)]
              (is (= 1 calls))
              (is (= 504 status)))))
        (is ((says? "its time ran out") (said p (says? "its time ran out")))))
      (testing "the next call is answered with no restart, and that clears the sentence"
        (let [{:keys [calls status]} (forwarded p)]
          (is (= 1 calls))
          (is (= 200 status)))
        (is (nil? (said p nil?)))))))

(deftest a-cleared-sentence-is-only-its-own
  (let [{:keys [laptop lid] :as p} (paired)
        other "hosted refused the last publication."]
    (binding [peer-calls/*answer-ms* 1500]
      (#'remote/refused! laptop lid other)
      (is (= 200 (:status (forwarded p))))
      (Thread/sleep 300)
      (is (= other (get-in (peers/peer-row laptop lid) [:data :refused]))))))
