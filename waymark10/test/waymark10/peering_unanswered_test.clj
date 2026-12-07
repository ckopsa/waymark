(ns waymark10.peering-unanswered-test
  "A peer that polls and does not answer (docs/spec-peering.md R-2.14 to
  R-2.16): two engines in one JVM, in poll mode, paired as
  peer_calls_test pairs them. The laptop polls the hosted engine; a
  test double of its loop keeps polling and drops each call it is
  given, or drops the ask its poll carries, as an older engine might."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t])
  (:import (java.time Instant)))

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
  (let [url (str "http://localhost:" (+ 7600 (swap! counter inc)))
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

(defn- write!
  "Merge `m` into peer `id`'s data on `eng`, as the engine stamps it."
  [eng id m]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :peer id {:for-update true})]
          (store/maintain! :stamp st tx :peer id (merge (:data row) m) (:next-flip-at row)))))))

(defn- data-of [eng id]
  (:data (peers/peer-row eng id)))

(def ^:private wants [{:kind "ticket" :actions []}])

(deftest a-peer-that-polls-and-answers-no-call-says-so
  (let [{:keys [hosted laptop hid lid tid]} (paired)
        call {:method :get :path (str "/api/tickets/" tid)}
        stop (atom false)]
    (binding [peer-calls/*answer-ms* 1500]
      (with-redefs [remote/answer-call! (fn [& _] nil)]
        (let [polls (future (while (not @stop) (remote/poll-once! laptop lid 1)))]
          (try
            (dotimes [_ 2]
              (is (= 504 (:status (peer-calls/forward! hosted hid call)))))
            (testing "two timeouts say nothing yet"
              (is (nil? (:unanswered_since (data-of hosted hid))))
              (is (= "connected" (peers/link-of (peers/peer-row hosted hid) (Instant/now)))))
            (is (= 504 (:status (peer-calls/forward! hosted hid call))))
            (finally
              (reset! stop true)
              (deref polls 5000 nil))))))
    (testing "the third timeout in a row, its polls arriving, writes the sentence and the link word (R-2.14)"
      (let [row (peers/peer-row hosted hid)]
        (is (= "laptop polls this engine but does not answer the calls it is given; it may run an older version."
               (get-in row [:data :refused])))
        (is (some? (get-in row [:data :unanswered_since])))
        (is (= "unanswering" (peers/link-of row (Instant/now))))))
    (testing "one answered call clears both"
      (let [answer (future (peer-calls/forward! hosted hid call))
            poll (remote/poll-once! laptop lid 5)]
        (is (= 1 (:calls poll)))
        (is (= 200 (:status (deref answer 10000 nil))))
        (let [row (peers/peer-row hosted hid)]
          (is (nil? (get-in row [:data :refused])))
          (is (nil? (get-in row [:data :unanswered_since])))
          (is (= "connected" (peers/link-of row (Instant/now)))))))))

(deftest an-ask-unanswered-for-ten-minutes-says-so
  (let [{:keys [hosted laptop hid lid]} (paired)
        said "laptop has not answered what this engine asked of it; it may run an older version."]
    ;; the laptop takes the ask and never tells its state, as an older
    ;; engine would not
    (with-redefs [asks/poll-query! (fn [_] nil)]
      (testing "an ask sent a minute ago says nothing"
        (write! hosted hid {:wants wants :wants_state "sent"
                            :wants_at (str (.minusSeconds (Instant/now) 60))})
        (is (= 200 (:status (remote/poll-once! laptop lid 0))))
        (is (not= said (:refused (data-of hosted hid)))))
      (testing "one sent eleven minutes ago writes its sentence on the next poll (R-2.15)"
        (write! hosted hid {:wants_state "sent" :wants_at (str (.minusSeconds (Instant/now) 660))})
        (is (= 200 (:status (remote/poll-once! laptop lid 0))))
        (is (= said (:refused (data-of hosted hid))))
        (is (= "connected" (peers/link-of (peers/peer-row hosted hid) (Instant/now)))))
      (testing "an ask no longer sent takes it away"
        (write! hosted hid {:wants_state "given"})
        (is (= 200 (:status (remote/poll-once! laptop lid 0))))
        (is (nil? (:refused (data-of hosted hid))))))))

(deftest an-older-poller-that-reads-only-calls-still-answers
  ;; R-2.16: the poll's answer only gained keys. A loop that takes no
  ;; ask and no rotate, and tells no state, reads `calls` alone and
  ;; answers each one while the row holds a `wants`.
  (let [{:keys [hosted laptop hid lid tid]} (paired)]
    (write! hosted hid {:wants wants :wants_state "sent" :wants_at (str (Instant/now))})
    (with-redefs [asks/poll-took! (fn [& _] nil)
                  asks/poll-query! (fn [_] nil)
                  peers/take-rotate! (fn [& _] nil)]
      (let [answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))
            poll (remote/poll-once! laptop lid 5)]
        (is (= 200 (:status poll)))
        (is (= 1 (:calls poll)))
        (is (= 200 (:status (deref answer 10000 nil))))))))
