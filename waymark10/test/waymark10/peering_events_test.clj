(ns waymark10.peering-events-test
  "Piece 8 of docs/spec-peering.md: events between peers (§ 14.1). Two
  engines in one JVM, paired as peering_mount_test pairs them: the laptop
  serves `ticket`, and the hosted engine mounts it as peer `laptop`. A
  subscription on the hosted engine names `laptop~ticket`, and an
  in-process http-kit receiver plays its endpoint. In direct mode the
  hosted engine long-polls the laptop's frames; in poll mode the laptop
  posts them."
  (:require [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.events :as peer-events]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions ["close"]}])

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
  (let [url (str "http://localhost:" (+ 8400 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]
                            :webhook-attempts 1 :webhook-backoff-ms 5})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`; its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired
  "The hosted engine with peer `laptop`, which Colton owns and to which
  the laptop serves `ticket`; direct when `direct?`."
  [direct?]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (:row (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:data :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    {:hosted hosted :laptop laptop :hid (str (:id h)) :lid lid :tid (str (:id tk))}))

(defn- receiver! []
  (let [hits (atom [])
        server (http/run-server
                (fn [req]
                  (swap! hits conj {:body (slurp (:body req))})
                  {:status 200 :headers {} :body ""})
                {:port 0 :legacy-return-value? false})]
    {:hits hits :server server
     :url (str "http://127.0.0.1:" (http/server-port server) "/hook")}))

(defn- subscribe! [eng url]
  (:row (inv/create! eng :subscription {:url url :kinds ["laptop~ticket"] :actions ["close"]}
                     {:principal colton})))

(defn- close! [laptop tid]
  (inv/invoke! laptop :ticket tid :close nil {:principal colton}))

(defn- bodies [rcv]
  (mapv #(wire/read-json (:body %)) @(:hits rcv)))

(defn- serving
  "The laptop's row for the hosted engine, and what its serve grant reads."
  [laptop lid]
  (let [row (peers/peer-row laptop lid)]
    [row (peer-calls/serve-visibility laptop row)]))

(deftest a-local-subscription-wakes-on-a-remote-close
  (let [{:keys [hosted laptop hid lid tid]} (paired true)
        rcv (receiver!)]
    (try
      (subscribe! hosted (:url rcv))
      (testing "the listen set names the remote kind and its action, and the laptop keeps it (R-14.1 to R-14.4)"
        (is (= [{:kind "ticket" :actions ["close"]}] (peer-events/listen-set hosted "laptop")))
        (let [a (remote/send-listen! hosted hid)]
          (is (peers/ok? a) (pr-str a)))
        (is (= (peer-events/hash-of (peer-events/listen-set hosted "laptop"))
               (get-in (peers/peer-row laptop lid) [:data :listen_hash]))))
      (testing "the first poll reads no history: the cursor is the laptop's newest seq"
        (let [a (remote/pull-once! hosted hid 0)]
          (is (= 0 (:taken a)) (pr-str a))
          (is (some? (peer-events/cursor-of hosted hid)))))
      (close! laptop tid)
      (let [a (remote/pull-once! hosted hid 0)]
        (is (= 1 (:taken a)) (pr-str a)))
      (testing "the subscription woke on the remote close"
        (let [[b :as all] (bodies rcv)]
          (is (= 1 (count all)) (pr-str all))
          (is (= "laptop~ticket" (:kind b)))
          (is (= "close" (:action b)))
          (is (= "closed" (:to b)))
          (is (= tid (:id b)))
          (is (= "laptop" (:peer b)))))
      (testing "the frame is deleted once its wake ran (R-14.10), and the laptop keeps the cursor (R-14.7)"
        (is (zero? (peer-events/waiting-count (:storage hosted) hid)))
        (remote/pull-once! hosted hid 0)
        (is (= (peer-events/cursor-of hosted hid)
               (get-in (peers/peer-row laptop lid) [:data :cursor]))))
      (finally (http/server-stop! (:server rcv))))))

(deftest a-peer-with-an-empty-listen-set-gets-no-frame
  (let [{:keys [hosted laptop hid lid tid]} (paired true)]
    (is (= [] (peer-events/listen-set hosted "laptop")))
    (is (peers/ok? (remote/send-listen! hosted hid true)))
    (remote/pull-once! hosted hid 0)
    (close! laptop tid)
    (let [[row vis] (serving laptop lid)]
      (is (= [] (:frames (peer-events/frames-after laptop row vis (peer-events/cursor-of hosted hid)
                                                   (Instant/now))))))
    (let [a (remote/pull-once! hosted hid 0)]
      (is (= 0 (:taken a)) (pr-str a)))))

(deftest a-25-hour-absence-ends-in-one-gap-and-one-resync-wake
  (let [{:keys [hosted laptop hid lid tid]} (paired true)
        rcv (receiver!)]
    (try
      (subscribe! hosted (:url rcv))
      (remote/send-listen! hosted hid)
      (remote/pull-once! hosted hid 0)
      (close! laptop tid)
      (let [other (:row (inv/create! laptop :ticket {:title "Oil the hinge"} {:principal colton}))]
        (close! laptop (str (:id other))))
      (let [[row vis] (serving laptop lid)
            later (.plusSeconds (Instant/now) (* 25 3600))
            {:keys [frames cursor]} (peer-events/frames-after laptop row vis
                                                              (peer-events/cursor-of hosted hid) later)]
        (testing "the laptop replays nothing older than 24 hours: one gap mark stands for both closes (R-14.8)"
          (is (= 1 (count frames)) (pr-str frames))
          (is (= ["ticket"] (get-in (first frames) [:gap :kinds])) (pr-str frames)))
        (testing "the hosted engine wakes the subscription one time, with resync (R-14.9)"
          (let [a (peer-events/take-frames! hosted (peers/peer-row hosted hid) frames cursor)]
            (is (= 1 (:taken a)) (pr-str a)))
          (let [[b :as all] (bodies rcv)]
            (is (= 1 (count all)) (pr-str all))
            (is (true? (:resync b)))
            (is (= ["laptop~ticket"] (:kinds b)))
            (is (= "laptop" (:peer b))))))
      (finally (http/server-stop! (:server rcv))))))

(deftest in-poll-mode-the-laptop-posts-the-frames
  (let [{:keys [hosted laptop lid tid]} (paired false)
        rcv (receiver!)]
    (try
      (subscribe! hosted (:url rcv))
      (testing "the first post carries no frame, and its answer carries the listen set (R-14.3)"
        (let [a (remote/push-once! laptop lid true)]
          (is (peers/ok? a) (pr-str a)))
        (is (some? (get-in (peers/peer-row laptop lid) [:data :listen_hash]))))
      (close! laptop tid)
      (let [a (remote/push-once! laptop lid true)]
        (is (peers/ok? a) (pr-str a)))
      (is (= ["close"] (mapv :action (bodies rcv))))
      (finally (http/server-stop! (:server rcv))))))

(deftest ten-thousand-and-one-frames-behind-the-cursor-make-a-gap
  (let [{:keys [laptop lid]} (paired true)]
    (peer-events/listen! laptop lid [{:kind "ticket" :actions "*"}] nil)
    (let [[row vis] (serving laptop lid)
          start (:cursor (peer-events/frames-after laptop row vis nil (Instant/now)))]
      (dotimes [i 10001]
        (inv/create! laptop :ticket {:title (str "Row " i)} {:principal colton}))
      (let [[row vis] (serving laptop lid)
            {:keys [frames]} (peer-events/frames-after laptop row vis start (Instant/now))
            [g & more] frames]
        (testing "the oldest frame past the newest 10 000 is not replayed: one gap mark stands for it (R-14.8)"
          (is (= ["ticket"] (get-in g [:gap :kinds])) (pr-str g))
          (is (<= start (get-in g [:gap :from]) (get-in g [:gap :to])) (pr-str g)))
        (testing "the newest 10 000 are replayed, a batch at a time"
          (is (= 100 (count more)))
          (is (every? #(= "create" (:action %)) more) (pr-str (first more))))))))
