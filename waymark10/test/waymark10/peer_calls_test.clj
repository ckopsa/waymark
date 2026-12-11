(ns waymark10.peer-calls-test
  "The link (docs/spec-peering.md R-2.4 to R-2.13, piece 5a): two engines
  in one JVM, paired as peers_test pairs them. The hosted engine mounts
  the laptop's tickets and forwards; the laptop serves them as
  peer:<id>. In poll mode only the laptop has a url, and its long poll
  carries the call; in direct mode the hosted engine has the laptop's
  url and posts to its /forward."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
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

(def ^:private note
  ;; a second kind, for a scope wider than the tickets (R-1.18p)
  (r/resource
   {:kind :note
    :plural "notes"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Closing is acknowledged."}
             :display {:label "Close" :order 1 :description "Close this note"}}}}))

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine with tickets, reachable from the other at its own url."
  []
  (let [url (str "http://localhost:" (+ 7400 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket note]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding!
  "Give `p` a live grant of `scope` on `eng`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- paired
  "The two steps of R-1.32. The hosted engine knows the laptop's url when
  `direct?`; the laptop serves when `serve?`, its person approving it.
  → {:hosted :laptop :hid :lid :tid}, `tid` a ticket on the laptop."
  [{:keys [direct? serve?]}]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer (cond-> {:name "hosted" :url hosted-url
                                                   :pairing_code (get-in h [:answer :pairing_code])
                                                   :mount false :serve (boolean serve?)}
                                            serve? (assoc :serve_scope scope))
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (when serve?
      (inv/invoke! laptop :peer lid :approve {} {:principal colton}))
    {:hosted hosted :laptop laptop :hid (str (:id h)) :lid lid :tid (str (:id tk))}))

(defn- seen
  "A ring handler around the laptop's own that keeps the requests it saw,
  and answers with two headers that must not cross back."
  [saw]
  (fn [eng]
    (let [h (engine/handler eng)]
      (fn [req]
        (swap! saw conj req)
        (-> (h req)
            (update :headers assoc "Set-Cookie" "session=1" "X-Secret" "no"))))))

(def ^:private sent-headers
  {"accept" "application/json"
   "authorization" "Bearer the-callers-own"
   "cookie" "session=2"
   "x-waymark-grant" "the-callers-grant"
   "x-other" "nope"})

(defn- body-of [answer]
  (some-> (:body answer) wire/read-json))

(defn- problem-type [answer]
  (some-> (body-of answer) :type (str/replace #".*/" "")))

(defn- check-crossing [saw answer lid tid]
  (is (= 200 (:status answer)) (pr-str answer))
  (is (str/includes? (str (:body answer)) tid) "the answer is the ticket's document")
  (let [req (last @saw)]
    (testing "the serving engine saw the request as peer:<id>"
      (is (= (str "peer:" lid) (get-in req [:waymark10/peer-call :principal :id]))))
    (testing "a header off the allow list does not cross to it (R-2.6)"
      (is (= "application/json" (get-in req [:headers "accept"])))
      (is (empty? (select-keys (:headers req) ["authorization" "cookie" "x-waymark-grant" "x-other"]))))
    (testing "nor back"
      (is (contains? (:headers answer) "content-type"))
      (is (empty? (select-keys (:headers answer) ["set-cookie" "x-secret"]))))))

(deftest poll-mode-carries-a-request-and-its-answer
  (let [{:keys [hosted laptop hid lid tid]} (paired {:serve? true})
        saw (atom [])
        make-handler (seen saw)]
    (with-redefs [peer-calls/handler-of (memoize make-handler)]
      (let [answer (future (peer-calls/forward! hosted hid {:method :get
                                                            :path (str "/api/tickets/" tid)
                                                            :headers sent-headers}))
            poll (remote/poll-once! laptop lid 5)]
        (is (= 200 (:status poll)))
        (is (= 1 (:calls poll)))
        (check-crossing saw (deref answer 10000 nil) lid tid)))))

(deftest direct-mode-carries-a-request-and-its-answer
  (let [{:keys [hosted hid lid tid]} (paired {:serve? true :direct? true})
        saw (atom [])
        make-handler (seen saw)]
    (with-redefs [peer-calls/handler-of (memoize make-handler)]
      (check-crossing saw
                      (peer-calls/forward! hosted hid {:method :get
                                                       :path (str "/api/tickets/" tid)
                                                       :headers sent-headers})
                      lid tid))))

(defn- age!
  "Peer `id` on `eng` last heard from ten minutes ago."
  [eng id]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :peer id {:for-update true})]
          (store/maintain! :stamp st tx :peer id
                           (assoc (:data row) :seen_at (str (.minusSeconds (Instant/now) 600)))
                           (:next-flip-at row)))))))

(deftest a-forward-to-an-engine-away-refuses-at-once
  (let [{:keys [hosted hid tid]} (paired {:serve? true})]
    (age! hosted hid)
    (let [answer (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)})
          body (body-of answer)]
      (is (= 503 (:status answer)))
      (is (= "peer-away" (problem-type answer)))
      (is (= "laptop" (:peer body)))
      (is (some? (:seen_at body))))))

(deftest the-limits-of-waiting
  (let [{:keys [hosted hid tid]} (paired {:serve? true})
        call {:method :get :path (str "/api/tickets/" tid)}]
    (binding [peer-calls/*answer-ms* 1500
              peer-calls/*max-waiting* 1]
      (let [first-call (future (peer-calls/forward! hosted hid call))]
        (Thread/sleep 300)
        (testing "a call past the limit of the queue answers peer-busy (R-2.9)"
          (let [answer (peer-calls/forward! hosted hid call)]
            (is (= 503 (:status answer)))
            (is (= "peer-busy" (problem-type answer)))
            (is (= "5" (get-in answer [:headers "retry-after"])))))
        (testing "a call with no answer ends with peer-timeout"
          (let [answer (deref first-call 10000 nil)]
            (is (= 504 (:status answer)))
            (is (= "peer-timeout" (problem-type answer)))))))))

(deftest a-ninth-call-at-the-same-time-waits
  (let [{:keys [hosted hid tid]} (paired {:serve? true :direct? true})
        now (atom 0)
        most (atom 0)
        gate (promise)]
    (with-redefs [peer-calls/run-locally (fn [& _]
                                           (swap! most max (swap! now inc))
                                           @gate
                                           (swap! now dec)
                                           {:status 200 :headers {} :body "{}"})]
      (let [calls (doall (for [_ (range 9)]
                           (future (peer-calls/forward! hosted hid {:method :get
                                                                    :path (str "/api/tickets/" tid)}))))]
        (loop [n 0]
          (when (and (< @now 8) (< n 50))
            (Thread/sleep 100)
            (recur (inc n))))
        (Thread/sleep 300)
        (is (= 8 @now) "eight run, the ninth waits (R-2.7)")
        (deliver gate true)
        (is (every? #(= 200 (:status (deref % 10000 nil))) calls))
        (is (= 8 @most))))))

(deftest a-paused-row-stops-its-loop-and-refuses
  (testing "the laptop's loop ends when its row is paused (R-2.11)"
    (let [{:keys [laptop lid]} (paired {:serve? true})
          loop-run (future (remote/dial! laptop lid (constantly false) 1))]
      (Thread/sleep 500)
      (inv/invoke! laptop :peer lid :pause {} {:principal colton})
      (is (= :stopped (deref loop-run 10000 :still-running)))))
  (testing "a forward from a paused row refuses"
    (let [{:keys [hosted hid tid]} (paired {:serve? true})]
      (inv/invoke! hosted :peer hid :pause {} {:principal colton})
      (let [answer (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)})]
        (is (= 409 (:status answer)))
        (is (= "peer-not-live" (problem-type answer))))))
  (testing "a forward to a paused row refuses there"
    (let [{:keys [hosted laptop hid lid tid]} (paired {:serve? true :direct? true})]
      (inv/invoke! laptop :peer lid :pause {} {:principal colton})
      (let [answer (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)})]
        (is (= 401 (:status answer)))))))

(defn- polled-get
  "The hosted engine's GET of `path` on the laptop, carried by one poll
  of the laptop's row."
  [hosted laptop hid lid path]
  (let [answer (future (peer-calls/forward! hosted hid {:method :get :path path}))]
    (remote/poll-once! laptop lid 5)
    (deref answer 10000 nil)))

(deftest a-row-that-waits-for-a-wider-scope-keeps-its-link
  (let [{:keys [hosted laptop hid lid tid]} (paired {:serve? true})
        wider (conj scope {:kind "note" :actions []})
        _ (holding! laptop colton wider)
        nid (str (:id (:row (inv/create! laptop :note {:title "A note"} {:principal colton}))))]
    (inv/invoke! laptop :peer lid :restate {:serve_scope wider} {:principal colton})
    (let [row (peers/peer-row laptop lid)]
      (testing "a wider restate moves the row to proposed and keeps its link (R-1.18p)"
        (is (= :proposed (keyword (name (:state row)))))
        (is (= ["note"] (mapv :kind (get-in row [:data :widened_by]))))
        (is (peers/linked? row))))
    (testing "the next poll still arrives and a read of an old kind answers"
      (is (= 200 (:status (polled-get hosted laptop hid lid (str "/api/tickets/" tid))))))
    (testing "a read of the new entry is refused while it waits"
      (is (not= 200 (:status (polled-get hosted laptop hid lid (str "/api/notes/" nid))))))
    (testing "after approve the new entry answers"
      (inv/invoke! laptop :peer lid :approve {} {:principal colton})
      (is (= :live (keyword (name (:state (peers/peer-row laptop lid))))))
      (is (= 200 (:status (polled-get hosted laptop hid lid (str "/api/notes/" nid))))))))

(deftest a-waiting-row-polls-after-the-engine-starts
  (let [{:keys [hosted laptop hid lid tid]} (paired {:serve? true})
        wider (conj scope {:kind "note" :actions []})
        stop (atom false)]
    (holding! laptop colton wider)
    (inv/invoke! laptop :peer lid :restate {:serve_scope wider} {:principal colton})
    (is (= :proposed (keyword (name (:state (peers/peer-row laptop lid))))))
    (testing "the start's dialer polls the row with no hand on it (R-2.11)"
      (remote/dial-each! laptop #(deref stop))
      (try
        (let [answer (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)})]
          (is (= 200 (:status answer)) (pr-str answer)))
        (finally (reset! stop true))))))

(deftest a-peer-with-no-serve-grant-is-refused
  (let [{:keys [hosted laptop hid lid tid]} (paired {:serve? false :direct? true})]
    (is (= :live (:state (peers/peer-row laptop lid))))
    (let [answer (peer-calls/forward! hosted hid {:method :get :path (str "/api/tickets/" tid)})]
      (is (= 403 (:status answer)))
      (is (= "peer-not-served" (problem-type answer))))))
