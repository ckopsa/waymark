(ns waymark10.peering-seat-wakes-test
  "A seat wakes on a change to a remote kind (docs/spec-peering.md
  § 14.1, piece 8; ticket fd02f619). Two engines in one JVM, paired as
  peering_events_test pairs them, the laptop publishing `ticket`: a seat
  on the hosted engine, which Colton owns, is woken by a door
  subscription on `laptop~ticket`. Each wake is the door's mark
  (`wakes/mark-door-wake!`), caught here. In direct mode the hosted
  engine long-polls the laptop's frames; in poll mode the laptop posts
  them."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.events :as peer-events]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.seats.wakes :as wakes-text]
            [waymark10.server.wakes :as wakes]
            [waymark10.wire :as wire]
            [waymark10.test.db]
            [waymark10.test.factories :as factories]
            [waymark10.types :as t])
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
  (let [url (str "http://localhost:" (+ 8600 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired
  "The hosted engine with peer `laptop`, which Colton owns and to which
  the laptop serves and publishes `ticket`; direct when `direct?`."
  [direct?]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:hosted hosted :laptop laptop :direct? direct?
     :hid (str (:id h)) :lid lid :tid (str (:id tk))}))

(defn- seat!
  "A seat on `eng` that Colton owns, with `scope`; its id."
  [eng scope]
  (str (:id (factories/seat-with-wakes!
             eng {:principal colton}
             {:name (str "remote" (swap! counter inc))
              :charter "Decide whether a remote ticket asks something of this house."
              :scope scope :held_for [] :substitute_for []
              :standing_ttl_seconds 604800 :cadence_seconds 3600
              :budget_usd_per_week 5M :sitting_budget_tokens 60000
              :rows_per_firing 20}
             []))))

(def ^:private remote-close [{:kind "laptop~ticket" :actions ["close"]}])

(defn- subscribe! [eng seat-id]
  (factories/door-subscription! eng {:principal colton} seat-id
                                {:kind "laptop~ticket" :actions ["close"]}))

(defn- pull!
  "One round of frames: the hosted engine's long poll in direct mode, the
  laptop's post in poll mode."
  [{:keys [hosted laptop hid lid direct?]}]
  (if direct? (remote/pull-once! hosted hid 0) (remote/push-once! laptop lid true)))

(defn- start!
  "The listen set sent and the cursor set, as the first round sets them."
  [{:keys [hosted hid direct?] :as m}]
  (when direct? (remote/send-listen! hosted hid))
  (pull! m))

(defn- close! [laptop tid]
  (inv/invoke! laptop :ticket tid :close nil {:principal colton}))

(defn- marks-of
  "The door marks `f` made, as [seat-id t]."
  [f]
  (let [marks (atom [])]
    (with-redefs [wakes/mark-door-wake! (fn [_ seat-id t _] (swap! marks conj [(str seat-id) t]) nil)]
      (f))
    @marks))

(defn- wakes-on-a-remote-close [direct?]
  (let [{:keys [hosted laptop tid] :as m} (paired direct?)
        seat (seat! hosted remote-close)]
    (subscribe! hosted seat)
    (is (= [{:kind "ticket" :actions ["close"]}] (peer-events/listen-set hosted "laptop")))
    (start! m)
    (let [marks (marks-of #(do (close! laptop tid) (pull! m)))
          [[sid t] :as all] marks]
      (is (= 1 (count all)) (pr-str all))
      (is (= seat sid))
      (is (= "laptop~ticket" (:kind t)))
      (is (= "close" (:action t)))
      (is (= tid (:resource-id t))))))

(deftest a-seat-wakes-on-a-remote-close-in-direct-mode
  (wakes-on-a-remote-close true))

(deftest a-seat-wakes-on-a-remote-close-in-poll-mode
  (wakes-on-a-remote-close false))

(deftest a-seat-whose-scope-does-not-name-the-remote-kind-does-not-wake
  (let [{:keys [hosted laptop tid] :as m} (paired true)
        seat (seat! hosted [{:kind "ticket" :actions ["close"]}])]
    (subscribe! hosted seat)
    (testing "its entry is not in the listen set"
      (is (= [] (peer-events/listen-set hosted "laptop"))))
    (start! m)
    (is (= [] (marks-of #(do (close! laptop tid) (pull! m)))))))

(defn- close-through-peer!
  "Close `tid` on the laptop as the hosted engine's peer, for the sitter
  of `seat-id`: the move a forward through the mount makes (R-9.2)."
  [laptop lid tid seat-id]
  (inv/invoke! laptop :ticket tid :close nil
               {:principal (assoc (t/principal {:id (str peers/principal-prefix lid) :type :agent
                                                :display "hosted"})
                                  :peer-caller {:peer "hosted" :principal (str "seat:" seat-id)
                                                :seat seat-id})}))

(defn- own-move [direct?]
  (let [{:keys [hosted laptop lid tid] :as m} (paired direct?)
        seat (seat! hosted remote-close)
        other (str (:id (:row (inv/create! laptop :ticket {:title "Oil the hinge"}
                                           {:principal colton}))))]
    (subscribe! hosted seat)
    (start! m)
    (testing "the seat's own move through the peer wakes it not"
      (is (= [] (marks-of #(do (close-through-peer! laptop lid tid seat) (pull! m))))))
    (testing "a move of a person of the laptop wakes it"
      (is (= [other] (mapv (comp :resource-id second)
                           (marks-of #(do (close! laptop other) (pull! m)))))))))

(deftest a-seat-does-not-wake-on-its-own-move-in-direct-mode
  (own-move true))

(deftest a-seat-does-not-wake-on-its-own-move-in-poll-mode
  (own-move false))

(deftest a-frame-names-the-peer-caller-and-no-actor-of-the-laptop
  (let [{:keys [hosted laptop hid lid tid] :as m} (paired true)
        seat (seat! hosted remote-close)
        other (str (:id (:row (inv/create! laptop :ticket {:title "Oil the hinge"}
                                           {:principal colton}))))]
    (subscribe! hosted seat)
    (start! m)
    (let [row (peers/peer-row laptop lid)
          vis (peer-calls/serve-visibility laptop row)
          from (peer-events/cursor-of hosted hid)]
      (close-through-peer! laptop lid tid seat)
      (close! laptop other)
      (let [{:keys [frames]} (peer-events/frames-after laptop row vis from (Instant/now))
            by-id (into {} (map (juxt :id identity)) frames)]
        (is (= {:principal (str "seat:" seat) :seat seat} (:peer_caller (get by-id tid)))
            (pr-str frames))
        (is (nil? (:peer_caller (get by-id other))) (pr-str frames))
        (is (not (re-find #"colton" (pr-str frames))) (pr-str frames))))))

(deftest after-a-gap-the-seat-gets-one-resync-wake
  (let [{:keys [hosted laptop hid lid tid] :as m} (paired true)
        seat (seat! hosted remote-close)]
    (subscribe! hosted seat)
    (start! m)
    (close! laptop tid)
    (let [other (:row (inv/create! laptop :ticket {:title "Oil the hinge"} {:principal colton}))]
      (close! laptop (str (:id other))))
    (let [row (peers/peer-row laptop lid)
          vis (peer-calls/serve-visibility laptop row)
          later (.plusSeconds (Instant/now) (* 25 3600))
          {:keys [frames cursor]} (peer-events/frames-after laptop row vis
                                                            (peer-events/cursor-of hosted hid) later)
          marks (marks-of #(peer-events/take-frames! hosted (peers/peer-row hosted hid) frames cursor))
          [[sid t] :as all] marks]
      (is (= 1 (count frames)) (pr-str frames))
      (is (= 1 (count all)) (pr-str all))
      (is (= seat sid))
      (is (= "resync" (:action t)))
      (is (= "laptop~ticket" (:kind t))))))

(deftest after-a-gap-the-seat-wake-carries-the-caught-up-ids
  (let [{:keys [hosted laptop hid lid tid]} (paired true)
        seat (seat! hosted remote-close)]
    (subscribe! hosted seat)
    ;; the catch-up finds the kind's collection in the laptop's
    ;; publication, as the mount does
    (is (peers/ok? (remote/publish! laptop lid true)))
    (remote/send-listen! hosted hid true)
    (remote/pull-once! hosted hid 0)
    (is (some? (peer-events/cursor-time hosted hid)))
    (close! laptop tid)
    (let [row (peers/peer-row laptop lid)
          vis (peer-calls/serve-visibility laptop row)
          later (.plusSeconds (Instant/now) (* 25 3600))
          {:keys [frames cursor]} (peer-events/frames-after laptop row vis
                                                            (peer-events/cursor-of hosted hid) later)
          marks (marks-of #(peer-events/take-frames! hosted (peers/peer-row hosted hid) frames cursor))
          [[sid t] :as all] marks]
      (is (some? (:gap (first frames))) (pr-str frames))
      (testing "the seat wakes one time, with resync"
        (is (= 1 (count all)) (pr-str all))
        (is (= seat sid))
        (is (= "resync" (:action t))))
      (testing "its wake names the row that changed in the gap (R-14.9)"
        (is (= {"laptop~ticket" [tid]} (:ids t)) (pr-str t))
        (is (= [tid] (get-in (wire/read-json (wakes-text/wake-text t)) [:ids (keyword "laptop~ticket")])))))))

(defn- hidden-from-the-seat [direct?]
  (let [{:keys [hosted laptop lid tid] :as m} (paired direct?)
        seat (seat! hosted remote-close)]
    ;; Colton, who holds the seat, may read only the open tickets
    (inv/invoke! laptop :peer lid :restate
                 {:narrowings [{:caller "colton"
                                :scope [{:kind "ticket" :actions ["close"] :filter {:state "open"}}]}]}
                 {:principal colton})
    (subscribe! hosted seat)
    (start! m)
    (testing "a seat whose member's narrowing hides the row is not woken (R-14.5, R-14.32)"
      (is (= [] (marks-of #(do (close! laptop tid) (pull! m))))))))

(deftest a-seat-is-not-woken-for-a-row-its-member-may-not-read-in-direct-mode
  (hidden-from-the-seat true))

(deftest a-seat-is-not-woken-for-a-row-its-member-may-not-read-in-poll-mode
  (hidden-from-the-seat false))
