(ns waymark10.seat-sweep-peer-test
  "The boot sweep and a peer's `~` entries, end to end (docs/spec-peering.md
  R-8.4a, ticket 6ac8d3c1; the unit half is peering_owner_test's).

  A seat on the hosted engine holds `laptop~ticket` and a `~` power.
  The laptop goes away; a second engine boots over the same database,
  as seat_sweep_test's push does, and its sweep runs while nobody
  answers at the laptop's address. The laptop comes back, and a read by
  the seat's sitter of `laptop~ticket` answers through the mount with no
  restate of the seat.

  The hosted engine is real Postgres, so the reboot is real; the laptop
  is in memory and only leaves `peers/handlers` while it is away. Needs
  the test database; WAYMARK10_TEST_DSN overrides the DSN."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [next.jdbc :as jdbc]
            [waymark10.resource :as r]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.definitions :as defs]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.store.postgres :as pg]
            [waymark10.test.db :as db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

;; ── the kind and the power the laptop publishes ─────────────────────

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

(def ^:private laptop-opts
  {:resources [ticket caps/capability]
   :services {:mcp-servers {:client-fn (fn [_]
                                         (fn [method _]
                                           (case method
                                             "tools/list" {:tools [{:name "read" :description "Read one message."
                                                                    :inputSchema {:type "object"}}]}
                                             {:content [{:type "text" :text "one mail"}] :isError false})))}}})

(def ^:private serve-scope
  [{:kind "ticket" :actions ["close"]} {:kind "email.read" :actions []}])

(def ^:private remote-scope
  [{:kind "laptop~ticket" :actions []} {:kind "laptop~email.read" :actions []}])

;; ── the world ───────────────────────────────────────────────────────

(def ^:private tables
  ["tickets" "peers" "seats" "models" "sittings" "grants" "schedules"
   "approval_requests" "members" "roles" "definitions" "capabilities"
   "waymark10_transitions" "waymark10_idempotency" "waymark10_drafts"])

(def ^:private storage (atom nil))

(use-fixtures :once
  (fn [f]
    (let [st (pg/storage db/dsn)]
      (try
        (store/with-tx st
          (fn [tx]
            (doseq [table tables]
              (jdbc/execute! tx [(str "DROP TABLE IF EXISTS " table " CASCADE")]))))
        (reset! storage st)
        (f)
        (finally (reset! storage nil) (pg/close! st))))))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))
(def ^:private sam (t/principal {:id "sam" :display "Sam"}))
(def ^:private clerk (t/principal {:id "clerk" :type :agent :display "Clerk"}))

(def ^:private hosted-url "http://localhost:9431")
(def ^:private laptop-url "http://localhost:9432")

(defn- boot
  "A deploy of the hosted engine: one engine over the shared database,
  whose construction runs the sweep, and the one its address answers."
  []
  (let [eng (engine/engine {:storage @storage :resources [ticket]})]
    (swap! peers/handlers assoc hosted-url (engine/handler eng))
    eng))

(defn- row-of [eng kind id]
  (let [rdef (get (inv/resources eng) kind)]
    (some->> (store/with-tx (:storage eng)
               (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))
             (inv/decode-row rdef))))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired!
  "The hosted engine mounts `laptop`, which Colton owns, directly at its
  address; the laptop serves and publishes `ticket` and email.read.
  → {:laptop :lid :tid}."
  [hosted]
  (let [laptop (engine/engine (merge {:storage (memory/storage)} laptop-opts))
        _ (swap! peers/handlers assoc laptop-url (engine/handler laptop))
        _ (inv/create! laptop :capability {:token "email.read"
                                           :description "email.read through a server row."
                                           :enforced_by "this engine's own power door"}
                       {:principal colton})
        _ (inv/create! laptop :mcp_server {:name "mail" :transport "http" :url "http://fake.invalid/mcp/"
                                           :powers [{:power "email.read" :tools ["read"] :why false}]}
                       {:principal colton})
        h (#(assoc (:row %) :answer (:answer %))
           (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                        {:principal colton}))
        _ (grant! laptop colton serve-scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope serve-scope}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:laptop laptop :lid lid :tid (str (:id tk))}))

(defn- open-seat! [eng]
  (:row (inv/create! eng :seat
                     {:name "laptop-clerk"
                      :charter "Decide what a laptop ticket asks of the house."
                      :scope remote-scope
                      :standing_ttl_seconds 604800
                      :cadence_seconds 3600
                      :budget_usd_per_week 5M
                      :sitting_budget_tokens 60000}
                     {:principal colton})))

(defn- sit!
  "The agent asks to sit in the seat by name, Colton approves, and the
  minted grant cites the seat. → the grant's id."
  [eng seat-name who]
  (let [ask (:row (inv/create! eng :approval_request
                               {:task "Walk the queue this seat owns."
                                :seat seat-name}
                               {:principal who}))]
    (grants/approval-effects!
     eng (get (inv/resources eng) :approval_request) :approve
     (inv/invoke! eng :approval_request (:id ask) :approve nil
                  {:principal colton}))
    (get-in (row-of eng :approval_request (:id ask)) [:data :grant_id])))

(defn- read-through
  "GET `path` at the mount as the seat's sitter wearing `gid`."
  [eng gid path]
  (let [answer (future ((engine/handler eng)
                        {:request-method :get
                         :uri (str "/api/-/via/laptop/" path)
                         :headers {"x-waymark-principal" (:id clerk)
                                   "x-waymark-actor-type" "agent"
                                   "x-waymark-grant" (str gid)
                                   "accept" "application/json"}}))]
    (deref answer 10000 nil)))

(defn- kinds-of [scope] (set (map :kind scope)))

(deftest a-seats-peer-read-answers-after-a-boot-sweep-while-the-peer-was-away
  (let [before (boot)
        {:keys [laptop lid tid]} (paired! before)
        seat (open-seat! before)
        gid (sit! before "laptop-clerk" clerk)]
    (is (some? gid) "the sitter wears a grant that cites the seat")
    (testing "before the laptop goes away the sitter reads through the mount"
      (let [answer (read-through before gid (str "tickets/" tid))]
        (is (= 200 (:status answer)) (pr-str answer))))

    (testing "the laptop goes away and the hosted engine boots again"
      (swap! peers/handlers dissoc laptop-url)
      (let [after (boot)]
        (defs/sweep-seats! after)
        (let [row (row-of after :seat (:id seat))]
          (is (= :active (:state row)))
          (is (= remote-scope (get-in row [:data :scope]))
              "the sweep does not touch the scope itself")
          (is (= (kinds-of remote-scope)
                 (kinds-of (:scope (grants/seat-of-grant after (row-of after :grant gid)))))
              "whatever the sweep wrote into stale, the `~` entries stay worn (R-8.4a)"))

        (testing "the laptop comes back, and the sitter's read answers through the mount"
          (swap! peers/handlers assoc laptop-url (engine/handler laptop))
          (remote/publish! laptop lid)
          (let [answer (read-through after gid (str "tickets/" tid))
                body (some-> (:body answer) wire/read-json)]
            (is (= 200 (:status answer)) (pr-str answer))
            (is (= "laptop~ticket" (:kind body)))
            (is (= (str "/api/-/via/laptop/tickets/" tid) (:self body)))))))))
