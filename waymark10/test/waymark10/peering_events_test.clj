(ns waymark10.peering-events-test
  "Piece 8 of docs/spec-peering.md: events between peers (§ 14.1). Two
  engines in one JVM, paired as peering_mount_test pairs them: the laptop
  serves `ticket`, and the hosted engine mounts it as peer `laptop`. A
  subscription on the hosted engine names `laptop~ticket`, and an
  in-process http-kit receiver plays its endpoint. In direct mode the
  hosted engine long-polls the laptop's frames; in poll mode the laptop
  posts them."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.httpkit.server :as http]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.events :as bus]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.events :as peer-events]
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

(def ^:private scope [{:kind "ticket" :actions ["close"]}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]
             [:team {:optional true} [:maybe [:string {:max 20}]]]
             [:shade {:optional true} [:maybe [:string {:max 20}]]]]
    :filterable {:state #{:eq :in} :team #{:eq} :shade #{:eq}}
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
  the laptop serves `ticket` under `serve-scope` (`scope` when none is
  given); direct when `direct?`."
  [direct? & [serve-scope audience]]
  (let [serve-scope (or serve-scope scope)
        {hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url)
                                            audience (assoc :audience audience))
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope serve-scope}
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

;; ── filter, domains and skip_actors on a remote kind (§ 14.1) ─────────

(defn- subscribe-with! [eng url extra]
  (:row (inv/create! eng :subscription (merge {:url url :kinds ["laptop~ticket"] :actions ["close"]} extra)
                     {:principal colton})))

(defn- ticket! [laptop data]
  (str (:id (:row (inv/create! laptop :ticket data {:principal colton})))))

(defn- link!
  "Carry the listen set to the laptop and its refusals back, and read
  past the laptop's log as it stands, in either mode."
  [{:keys [hosted laptop hid lid]} direct?]
  (if direct?
    (do (remote/send-listen! hosted hid true)
        (remote/pull-once! hosted hid 0))
    (do (remote/push-once! laptop lid true)
        (remote/push-once! laptop lid true))))

(defn- pending
  "The frames the laptop would send the hosted engine now."
  [{:keys [hosted laptop hid lid]} direct?]
  (let [[row vis] (serving laptop lid)]
    (:frames (peer-events/frames-after laptop row vis
                                       (when direct? (peer-events/cursor-of hosted hid))
                                       (Instant/now)))))

(defn- carry!
  "Move the frames waiting on the laptop to the hosted engine."
  [{:keys [hosted laptop hid lid]} direct?]
  (if direct?
    (remote/pull-once! hosted hid 0)
    (remote/push-once! laptop lid true)))

(defn- subscription-of [eng sub]
  (store/with-tx (:storage eng) #(store/load-row (:storage eng) % :subscription (str (:id sub)) {})))

(defn- mode [direct?] (if direct? "direct mode" "poll mode"))

(deftest a-filter-is-judged-where-the-change-happens
  (doseq [direct? [true false]]
    (testing (mode direct?)
      (let [{:keys [hosted laptop] :as m} (paired direct?)
            rcv (receiver!)]
        (try
          (subscribe-with! hosted (:url rcv) {:filter {:team "red"}})
          (testing "the filter rides the listen set, in an entry of its own (R-14.4a)"
            (is (= [{:kind "ticket" :actions ["close"] :filter [{"team" "red"}]}]
                   (peer-events/listen-set hosted "laptop"))))
          (link! m direct?)
          (let [blue (ticket! laptop {:title "Blue" :team "blue"})
                red (ticket! laptop {:title "Red" :team "red"})]
            (close! laptop blue)
            (close! laptop red)
            (testing "no frame crosses for a row the filter does not match"
              (is (= [red] (mapv :id (pending m direct?)))))
            (carry! m direct?)
            (testing "the subscription wakes on the row that matches, and on no other"
              (is (= [red] (mapv :id (bodies rcv))))))
          (finally (http/server-stop! (:server rcv))))))))

(deftest a-filter-on-a-field-the-serve-grant-hides-is-refused
  (doseq [direct? [true false]]
    (testing (mode direct?)
      (let [hides [{:kind "ticket" :actions ["close"] :fields {:mode "deny" :names ["shade"]}}]
            {:keys [hosted laptop lid] :as m} (paired direct? hides)
            rcv (receiver!)]
        (try
          (let [peek (subscribe-with! hosted (:url rcv) {:filter {:shade "x"}})
                red (subscribe-with! hosted (:url rcv) {:filter {:team "red"}})]
            (link! m direct?)
            (testing "the laptop refuses the entry that names a hidden field, and keeps the other"
              (let [kept (str (get-in (peers/peer-row laptop lid) [:data :listen]))]
                (is (str/includes? kept "team") kept)
                (is (not (str/includes? kept "shade")) kept)))
            (testing "the hosted engine shows the refusal on that subscription, and on no other"
              (is (some? (get-in (subscription-of hosted peek) [:data :listen_refused])))
              (is (nil? (get-in (subscription-of hosted red) [:data :listen_refused]))))
            (let [tid (ticket! laptop {:title "Red" :team "red" :shade "x"})]
              (close! laptop tid)
              (carry! m direct?)
              (testing "the other entry of the set still works"
                (is (= [tid] (mapv :id (bodies rcv)))))))
          (finally (http/server-stop! (:server rcv))))))))

(deftest a-subscription-with-domains-wakes-on-a-remote-kind
  (doseq [direct? [true false]]
    (testing (mode direct?)
      (let [{:keys [hosted laptop tid] :as m} (paired direct?)
            rcv (receiver!)]
        (try
          (subscribe-with! hosted (:url rcv) {:domains ["household"]})
          (link! m direct?)
          (close! laptop tid)
          (carry! m direct?)
          (is (= [tid] (mapv :id (bodies rcv))))
          (finally (http/server-stop! (:server rcv))))))))

(deftest skip-actors-is-judged-on-the-peer-caller
  (doseq [direct? [true false]]
    (testing (mode direct?)
      (let [{:keys [hosted laptop lid] :as m} (paired direct?)
            rcv (receiver!)
            seat "a7006f1e-175b-4b82-9d78-afc71af2d55b"]
        (try
          (subscribe-with! hosted (:url rcv) {:skip_actors [(str "seat:" seat)]})
          (link! m direct?)
          (let [mine (ticket! laptop {:title "Mine"})
                theirs (ticket! laptop {:title "Theirs"})
                a (peer-calls/serve! laptop lid {:type "request" :method "POST"
                                                 :path (str "/api/tickets/" mine "/-/close")
                                                 :headers {"content-type" "application/json"}
                                                 :body "{}"
                                                 :caller {:principal "claude" :seat seat}})]
            (is (<= 200 (long (:status a)) 299) (pr-str a))
            (close! laptop theirs)
            (let [frames (pending m direct?)
                  json (wire/write-json frames)]
              (testing "the move through the peer carries its local caller (R-14.4c)"
                (is (= [mine theirs] (mapv :id frames)) (pr-str frames))
                (is (= {:principal "claude" :seat seat} (:peer_caller (first frames))) (pr-str frames))
                (is (nil? (:peer_caller (second frames))) (pr-str frames)))
              (testing "no frame names an actor of the laptop"
                (is (not-any? :actor frames))
                (is (not (str/includes? json "colton")) json)
                (is (not (str/includes? json (str "peer:" lid))) json)))
            (carry! m direct?)
            (testing "the seat does not wake on its own move, and wakes on the laptop person's"
              (is (= [theirs] (mapv :id (bodies rcv))))))
          (finally (http/server-stop! (:server rcv))))))))

;; ── the listen set, reckoned on a change (R-14.2, R-14.3) ──────────────

(defn- listen-hash [laptop lid]
  (get-in (peers/peer-row laptop lid) [:data :listen_hash]))

(defn- arrives?
  "Does the laptop keep `h` as the listen_hash of `lid` in less than 5
  seconds?"
  [laptop lid h]
  (let [until (+ (System/currentTimeMillis) 5000)]
    (loop []
      (cond
        (= h (listen-hash laptop lid)) true
        (<= until (System/currentTimeMillis)) false
        :else (do (Thread/sleep 100) (recur))))))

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

(defn- reckoning
  "`f` while the hosted engine's dispatcher and its listen reckoner run,
  and the laptop long-polls its calls whenever `polling` holds true."
  [{:keys [hosted laptop lid]} polling f]
  (let [d (bus/dispatcher hosted {:poll-ms 200})
        l (remote/start-listener! hosted d)
        stop (atom false)
        poller (future (while (not @stop)
                         (if @polling
                           (try (remote/poll-once! laptop lid 1) (catch Exception _ nil))
                           (Thread/sleep 100))))]
    (try (f)
         (finally (reset! stop true)
                  (deref poller 5000 nil)
                  (remote/stop-listener! l)
                  (bus/stop! d)))))

(defn- the-set-crosses-on-a-change [direct?]
  (let [{:keys [hosted laptop lid] :as p} (paired direct?)
        rcv (receiver!)]
    (try
      (reckoning p (atom (not direct?))
        (fn []
          (let [sub (subscribe! hosted (:url rcv))
                want (peer-events/hash-of (peer-events/listen-set hosted "laptop"))]
            (testing "a new subscription on laptop~ticket changes the laptop's listen_hash in less than 5 seconds"
              (is (seq (peer-events/listen-set hosted "laptop")))
              (is (arrives? laptop lid want)))
            ;; the least time between two sends (R-14.3)
            (Thread/sleep peer-events/listen-every-ms)
            (inv/invoke! hosted :subscription (str (:id sub)) :pause {} {:principal colton})
            (testing "the pause of the last subscription on the kind takes it out in the same time"
              (is (= [] (peer-events/listen-set hosted "laptop")))
              (is (arrives? laptop lid (peer-events/hash-of [])))))))
      (finally (http/server-stop! (:server rcv))))))

(deftest in-direct-mode-a-new-subscription-sends-the-listen-set
  (the-set-crosses-on-a-change true))

(deftest in-poll-mode-a-new-subscription-sends-the-listen-set-through-the-link
  (the-set-crosses-on-a-change false))

(deftest while-the-laptop-is-away-the-set-waits-and-crosses-when-it-polls-again
  (let [{:keys [hosted laptop hid lid] :as p} (paired false)
        rcv (receiver!)
        polling (atom false)]
    (try
      (age! hosted hid)
      (reckoning p polling
        (fn []
          (subscribe! hosted (:url rcv))
          (let [want (peer-events/hash-of (peer-events/listen-set hosted "laptop"))]
            (Thread/sleep 1500)
            (testing "nothing crosses while the laptop is away"
              (is (not= want (listen-hash laptop lid))))
            (reset! polling true)
            (testing "the set crosses once it polls again"
              (is (arrives? laptop lid want))))))
      (finally (http/server-stop! (:server rcv))))))

(deftest a-peer-sets-its-own-listen-set-and-no-other
  (let [{:keys [laptop lid]} (paired false)
        other (str (:id (:row (inv/create! laptop :peer {:name "other" :mount true :serve false}
                                            {:principal colton}))))
        put! (fn [id]
               (peer-calls/serve! laptop lid {:type "request" :method "PUT"
                                              :path (str "/api/-/peers/" id "/listen")
                                              :headers {"content-type" "application/json"}
                                              :body (wire/write-json {:set [{:kind "ticket" :actions "*"}]
                                                                      :hash "h1"})}))]
    (testing "a PUT through the link, as peer:<id>, sets the listen set of that id"
      (let [a (put! lid)]
        (is (= 200 (:status a)) (pr-str a)))
      (is (= "h1" (listen-hash laptop lid))))
    (testing "and not the listen set of a different peer"
      (let [a (put! other)]
        (is (= 403 (:status a)) (pr-str a)))
      (is (nil? (listen-hash laptop other))))))

(defn- a-gap-catches-up [direct?]
  (let [{:keys [hosted laptop hid lid tid] :as p} (paired direct?)
        rcv (receiver!)]
    (try
      (subscribe! hosted (:url rcv))
      ;; the catch-up finds the kind's collection in the laptop's
      ;; publication, as the mount does
      (is (peers/ok? (remote/publish! laptop lid true)))
      (reckoning p (atom (not direct?))
        (fn []
          (if direct?
            (do (remote/send-listen! hosted hid true)
                (remote/pull-once! hosted hid 0))
            (remote/push-once! laptop lid true))
          (testing "the first take keeps a time beside the cursor (R-14.9)"
            (is (some? (peer-events/cursor-of hosted hid)))
            (is (some? (peer-events/cursor-time hosted hid))))
          (close! laptop tid)
          (let [[row vis] (serving laptop lid)
                later (.plusSeconds (Instant/now) (* 25 3600))
                {:keys [frames cursor]} (peer-events/frames-after laptop row vis
                                                                  (peer-events/cursor-of hosted hid) later)]
            (is (some? (:gap (first frames))) (pr-str frames))
            (let [a (peer-events/take-frames! hosted (peers/peer-row hosted hid) frames cursor)]
              (is (= 1 (:taken a)) (pr-str a)))
            (let [[b :as all] (bodies rcv)]
              (testing "the subscription wakes one time, with resync"
                (is (= 1 (count all)) (pr-str all))
                (is (true? (:resync b))))
              (testing "its catch-up, a forwarded query with updated_after, found the row that changed in the gap"
                (is (= [tid] (get-in b [:ids (keyword "laptop~ticket")])) (pr-str b)))))))
      (finally (http/server-stop! (:server rcv))))))

(deftest in-direct-mode-a-gap-catches-up-the-rows-that-changed
  (a-gap-catches-up true))

(deftest in-poll-mode-a-gap-catches-up-the-rows-that-changed-through-the-link
  (a-gap-catches-up false))

;; ── a narrowed caller hears no row its narrowing hides (R-14.5, R-14.32) ─

(def ^:private ana (t/principal {:id "ana" :display "Ana"}))

(defn- narrow-ana!
  "Narrow what Ana, a caller of the hosted engine, reads of the laptop's
  tickets to the red team's."
  [laptop lid]
  (inv/invoke! laptop :peer lid :restate
               {:narrowings [{:caller "ana"
                              :scope [{:kind "ticket" :actions ["close"] :filter {:team "red"}}]}]}
               {:principal colton}))

(defn- subscribe-as! [eng p url]
  (:row (inv/create! eng :subscription {:url url :kinds ["laptop~ticket"] :actions ["close"]}
                     {:principal p})))

(defn- frame-for [frames id]
  (some #(when (= id (:id %)) %) frames))

(deftest a-narrowed-caller-does-not-hear-a-row-its-narrowing-hides
  (doseq [direct? [true false]]
    (testing (mode direct?)
      (let [{:keys [hosted laptop lid] :as m} (paired direct? scope "engine")
            hers (receiver!)
            his (receiver!)]
        (try
          (narrow-ana! laptop lid)
          (subscribe-as! hosted ana (:url hers))
          (subscribe-as! hosted colton (:url his))
          (link! m direct?)
          (let [blue (ticket! laptop {:title "Blue" :team "blue"})]
            (close! laptop blue)
            (let [f (frame-for (pending m direct?) blue)]
              (testing "the frame names the narrowed caller in hidden_from, and no actor of the laptop"
                (is (= ["ana"] (:hidden_from f)) (pr-str f))
                (is (not (str/includes? (wire/write-json f) "colton")) (pr-str f))))
            (carry! m direct?)
            (testing "the narrowed caller's subscription is not delivered; the other's is, from the same frame"
              (is (= [] (bodies hers)))
              (is (= [blue] (mapv :id (bodies his))))))
          (let [red (ticket! laptop {:title "Red" :team "red"})]
            (close! laptop red)
            (testing "a frame that no narrowing hides has no hidden_from"
              (let [f (frame-for (pending m direct?) red)]
                (is (some? f))
                (is (not (contains? f :hidden_from)) (pr-str f))))
            (carry! m direct?)
            (testing "a row inside the narrowing wakes the narrowed caller"
              (is (= [red] (mapv :id (bodies hers))))))
          (finally (http/server-stop! (:server hers))
                   (http/server-stop! (:server his))))))))

(defn- a-narrowed-catch-up [direct?]
  (let [{:keys [hosted laptop hid lid] :as p} (paired direct? scope "engine")
        hers (receiver!)
        his (receiver!)]
    (try
      (narrow-ana! laptop lid)
      (subscribe-as! hosted ana (:url hers))
      (subscribe-as! hosted colton (:url his))
      (is (peers/ok? (remote/publish! laptop lid true)))
      (reckoning p (atom (not direct?))
        (fn []
          (if direct?
            (do (remote/send-listen! hosted hid true)
                (remote/pull-once! hosted hid 0))
            (remote/push-once! laptop lid true))
          (let [blue (ticket! laptop {:title "Blue" :team "blue"})]
            (close! laptop blue)
            (let [[row vis] (serving laptop lid)
                  later (.plusSeconds (Instant/now) (* 25 3600))
                  {:keys [frames cursor]} (peer-events/frames-after laptop row vis
                                                                    (peer-events/cursor-of hosted hid) later)]
              (is (some? (:gap (first frames))) (pr-str frames))
              (peer-events/take-frames! hosted (peers/peer-row hosted hid) frames cursor)
              (let [[b :as all] (bodies hers)]
                (testing "the narrowed caller's resync does not hold the hidden row"
                  (is (= 1 (count all)) (pr-str all))
                  (is (true? (:resync b)))
                  (is (not-any? #{blue} (get-in b [:ids (keyword "laptop~ticket")])) (pr-str b))))
              (let [[b :as all] (bodies his)]
                (testing "the resync of a caller with no narrowing holds it"
                  (is (= 1 (count all)) (pr-str all))
                  (is (= [blue] (get-in b [:ids (keyword "laptop~ticket")])) (pr-str b))))))))
      (finally (http/server-stop! (:server hers))
               (http/server-stop! (:server his))))))

(deftest in-direct-mode-a-narrowed-caller-catches-up-only-what-it-reads
  (a-narrowed-catch-up true))

(deftest in-poll-mode-a-narrowed-caller-catches-up-only-what-it-reads
  (a-narrowed-catch-up false))
