(ns waymark10.peering-unanswered-test
  "A peer that polls and does not answer (docs/spec-peering.md R-2.14 to
  R-2.16): two engines in one JVM, in poll mode, paired as
  peer_calls_test pairs them. The laptop polls the hosted engine; a
  test double of its loop keeps polling and drops each call it is
  given, or drops the ask its poll carries, as an older engine might."
  (:require [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.counts :as counts]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.server.routes.peers :as peer-routes]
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
        (is (= (str "laptop polls this engine but does not answer the calls it is given: "
                    "the last 3 calls were handed to its poll and not answered; it may run an older version.")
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

(deftest a-sentence-an-older-version-wrote-goes-with-the-next-answer
  ;; A run told in an older version's words, its `unanswered_since`
  ;; already gone: the next answered call once left the sentence standing
  ;; beside a connected link.
  (let [{:keys [hosted laptop hid lid tid]} (paired)
        call {:method :get :path (str "/api/tickets/" tid)}
        stop (atom false)]
    (binding [peer-calls/*answer-ms* 1500]
      (with-redefs [remote/answer-call! (fn [& _] nil)]
        (let [polls (future (while (not @stop) (remote/poll-once! laptop lid 1)))]
          (try
            (dotimes [_ 3]
              (is (= 504 (:status (peer-calls/forward! hosted hid call)))))
            (finally
              (reset! stop true)
              (deref polls 5000 nil))))))
    (write! hosted hid {:unanswered_since nil
                        :refused "laptop polls this engine but does not answer the calls it is given; it may run an older version."})
    (is (= "connected" (peers/link-of (peers/peer-row hosted hid) (Instant/now))))
    (testing "one answered call clears the sentence (R-2.14)"
      (let [answer (future (peer-calls/forward! hosted hid call))]
        (is (= 1 (:calls (remote/poll-once! laptop lid 5))))
        (is (= 200 (:status (deref answer 10000 nil))))
        (is (nil? (:refused (data-of hosted hid))))))))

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

(defn- eventually
  "`f`'s answer once it is truthy, asking for up to 5 seconds."
  [f]
  (loop [n 50]
    (let [v (f)]
      (if (or v (zero? n)) v (do (Thread/sleep 100) (recur (dec n)))))))

(deftest calls-no-poll-took-say-so
  (let [{:keys [hosted laptop hid lid tid]} (paired)
        call {:method :get :path (str "/api/tickets/" tid)}]
    ;; one poll, so the peer is heard; then none while the calls wait
    (is (= 200 (:status (remote/poll-once! laptop lid 0))))
    (binding [peer-calls/*answer-ms* 300]
      (dotimes [_ 3]
        (is (= 504 (:status (peer-calls/forward! hosted hid call))))))
    (testing "the sentence says the calls sat on the queue (R-2.14)"
      (is (= (str "laptop polls this engine but does not answer the calls it is given: "
                  "the last 3 calls were put on the queue and no poll took them.")
             (:refused (data-of hosted hid))))
      (is (= "unanswering" (peers/link-of (peers/peer-row hosted hid) (Instant/now)))))))

(deftest the-row-counts-the-calls-its-poll-carries
  (with-redefs [counts/flush-ms 0]
    (let [{:keys [hosted laptop hid lid tid]} (paired)
          answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))
          poll (remote/poll-once! laptop lid 5)]
      (is (= 1 (:calls poll)))
      (is (= 200 (:status (deref answer 10000 nil))))
      (testing "the mounting row counts what was offered, handed and answered, and names its process (R-2.4)"
        (is (eventually #(= 1 (:calls_answered (data-of hosted hid)))))
        (let [d (data-of hosted hid)]
          (is (= 1 (:calls_offered d)))
          (is (= 1 (:calls_handed d)))
          (is (some? (:calls_handed_at d)))
          (is (some? (:calls_answered_at d)))
          (is (nil? (:calls_returned d)))
          (is (= 0 (:polls_open d)))
          (is (= counts/served-by (:served_by d)))
          (is (= counts/served-since (:served_since d)))))
      (testing "the serving row names the process its poll landed on"
        (is (= counts/served-by (:polled (data-of laptop lid))))))))

(deftest the-row-counts-the-polls-it-receives
  (with-redefs [counts/flush-ms 0]
    (testing "a poll with a bad signature is received and failed, with its sentence (R-2.4)"
      (let [{:keys [hosted hid]} (paired)
            resp ((engine/handler hosted)
                  {:request-method :get
                   :uri (str "/api/-/peers/" hid "/calls")
                   :query-string "wait=0"
                   :headers {"waymark-relay-timestamp" (str (.getEpochSecond (Instant/now)))
                             "waymark-relay-signature" "not-a-signature"}})]
        (is (= 401 (:status resp)))
        (is (eventually #(= 1 (:polls_failed (data-of hosted hid)))))
        (let [d (data-of hosted hid)]
          (is (= 1 (:polls_received d)))
          (is (some? (:polls_received_at d)))
          (is (some? (:polls_failed_at d)))
          (is (re-find #"^401 Unauthenticated: The Waymark-Relay-Signature does not verify" (str (:poll_failure d))))
          (is (not (re-find #"not-a-signature" (str (:poll_failure d))))))))
    (testing "a good poll is received and not failed"
      (let [{:keys [hosted laptop hid lid]} (paired)]
        (remote/poll-once! laptop lid 1)
        (is (eventually #(= 1 (:polls_received (data-of hosted hid)))))
        (is (nil? (:polls_failed (data-of hosted hid))))
        (is (nil? (:poll_failure (data-of hosted hid))))))))

(deftest a-call-taken-by-a-poll-whose-client-is-gone-goes-to-the-next-poll
  ;; A sync handler's take! once waited out its whole wait whoever was
  ;; still listening: a call offered after its client left was drained
  ;; and written to a closed socket. Now the poll hands it back.
  (with-redefs [counts/flush-ms 0
                relay-calls/poll-slice-ms 60000]
    (let [{:keys [hosted laptop hid lid tid]} (paired)
          gone (atom false)]
      (with-redefs-fn {#'peer-routes/client-alive? (fn [_] (not @gone))}
        (fn []
          (let [first-poll (future (remote/poll-once! laptop lid 5))]
            (is (eventually #(= 1 (counts/polls-open hid))))
            (reset! gone true)
            (let [answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))]
              (testing "the poll whose client is gone hands nothing"
                (is (= 0 (:calls (deref first-poll 10000 nil)))))
              (reset! gone false)
              (testing "the next poll takes the call, and it is answered"
                (is (= 1 (:calls (remote/poll-once! laptop lid 5))))
                (is (= 200 (:status (deref answer 10000 nil)))))
              (testing "the row counts it as put back (R-2.4)"
                (is (eventually #(= 1 (:calls_returned (data-of hosted hid)))))
                (is (= 1 (:calls_handed (data-of hosted hid))))))))))))

(defn- lost-poll!
  "Run `eng`'s poll of peer `id` through a stand-in http-kit channel
  whose answer is lost: `lose` is :send (send! fails) or :close (the
  client closes before the answer is written); or, :server-close, not
  lost: written, and closed by http-kit as it closes each plain answer."
  [eng id lose]
  (with-redefs [http/as-channel
                (fn [_req {:keys [on-open on-close]}]
                  (with-redefs [http/send! (fn [ch & _]
                                             (case lose
                                               :send false
                                               :close (do (on-close ch :client-close) true)
                                               :server-close (do (on-close ch :server-close) true)))]
                    (on-open ::channel))
                  {:body ::channel})]
    (#'peer-routes/answer-through eng id {:query-string "wait=5"})))

(deftest a-poll-answer-lost-in-the-write-goes-to-the-next-poll
  ;; A sync handler could not see its write fail: the calls of an answer
  ;; lost in the write were gone. Now the poll answers through its
  ;; channel and hands them back.
  (with-redefs [counts/flush-ms 0]
    (doseq [lose [:send :close]]
      (let [{:keys [hosted laptop hid lid tid]} (paired)
            answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))]
        (is (eventually #(= 1 (:calls_offered (data-of hosted hid)))))
        (lost-poll! hosted hid lose)
        (testing (str lose ": the next poll takes the call, and it is answered")
          (is (= 1 (:calls (remote/poll-once! laptop lid 5))))
          (is (= 200 (:status (deref answer 10000 nil)))))
        (testing (str lose ": the row counts it as put back, and handed once (R-2.4)")
          (is (eventually #(= 1 (:calls_returned (data-of hosted hid)))))
          (is (= 1 (:calls_handed (data-of hosted hid)))))))))

(deftest a-call-handed-through-the-channel-counts-as-handed
  ;; http-kit closes a plain answer's channel itself inside send!, with
  ;; :server-close: that close once put the handed calls back, so the row
  ;; counted none handed while it counted them answered.
  (with-redefs [counts/flush-ms 0]
    (let [{:keys [hosted hid tid]} (paired)
          taken (atom nil)
          take-calls! @#'peer-routes/take-calls!
          answer (future (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)}))]
      (is (eventually #(= 1 (:calls_offered (data-of hosted hid)))))
      (with-redefs-fn {#'peer-routes/take-calls! (fn [& args] (reset! taken (apply take-calls! args)))}
        #(lost-poll! hosted hid :server-close))
      (is (= 1 (count @taken)))
      (with-redefs-fn {#'peer-routes/authenticate! (fn [_ req _] {:body (:body req)})}
        #((#'peer-routes/call-post hosted)
          {:path-params {:id hid :call (str (:id (first @taken)))}
           :body (.getBytes "{\"status\":200,\"headers\":{},\"body\":\"{}\"}" "UTF-8")}))
      (is (= 200 (:status (deref answer 10000 nil))))
      (testing "the row counts it handed once and answered once, and never put back (R-2.4)"
        (is (eventually #(= 1 (:calls_answered (data-of hosted hid)))))
        (is (= 1 (:calls_handed (data-of hosted hid))))
        (is (nil? (:calls_returned (data-of hosted hid))))))))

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
