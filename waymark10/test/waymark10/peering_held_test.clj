(ns waymark10.peering-held-test
  "waymark_held between peers (docs/spec-peering.md R-7.6, R-14.29),
  end to end: two engines in one JVM, paired as peering_powers_test
  pairs them, in poll mode and in direct mode. The hosted engine's
  peer `laptop` is shared (audience engine); the laptop serves its
  `emila` server, whose `send` waits on a person. A member's
  waymark_power on laptop~emila__send is held on the laptop, and
  waymark_held on the hosted engine shows it with `peer` — each member
  only their own, and the local held calls whatever the peer does."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp.gate :as mcp-gate]
            [waymark10.server.peer-surface :as surface]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.watches :as watches]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private ana (t/principal {:id "ana" :display "Ana"}))

(def ^:private serve-scope
  [{:kind "ticket" :actions []}
   {:kind "email.send" :actions []}])

(def ^:private member-scope
  "What a member of the hosted engine wears: the laptop's power, and the
  local held calls their held read shows."
  [{:kind "laptop~email.send" :actions []}
   {:kind "held_call" :actions []}])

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

(def ^:private send-tool
  {:name "send" :description "Send a message."
   :inputSchema {:type "object"
                 :properties {:to {:type "string"}}}})

(defn- fake-server
  "An in-process MCP server; every call lands on `log`."
  [log]
  (fn [method params]
    (swap! log conj {:method method :params params})
    (case method
      "tools/list" {:tools [send-tool]}
      "tools/call" {:content [{:type "text" :text "sent"}] :isError false})))

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine reachable from the other at its own url; `client`, when
  given, answers for its `emila` server."
  [client]
  (let [url (str "http://localhost:" (+ 8200 (swap! counter inc)))
        eng (engine/engine (cond-> {:storage (memory/storage) :resources [ticket caps/capability]}
                             client (assoc :services
                                           {:mcp-servers
                                            {:client-fn (fn [row]
                                                          (when (= "emila" (get-in row [:data :name]))
                                                            client))}})))]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`; its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal colton}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- powers-asked!
  "Mirror on `hosted` the laptop's own publication for peer `lid`, with
  its powers' tokens under discovery's doors.ask.powers, where a grant
  naming laptop~<token> looks for them (R-8.1). The publication leaves
  them out today; a follow-up ticket names that gap."
  [hosted hid laptop lid]
  (let [pub (dissoc (remote/publication laptop (peers/peer-row laptop lid)) :hash)
        tokens (->> [:links :actions]
                    (mapcat #(vals (get-in pub [:powers %])))
                    (keep #(when (map? %) (some-> (:capability %) str not-empty)))
                    distinct sort vec)]
    (surface/publish! hosted (peers/peer-row hosted hid)
                      (assoc-in pub [:discovery :doors :ask :powers] tokens)
                      ;; past the minute the laptop's own publish started
                      (.plusSeconds (Instant/now) 120))))

(defn- paired
  "The hosted engine with the shared peer `laptop`, which Colton owns and
  every member may use; the laptop serves `emila` and `ticket` to it;
  direct when `direct?`. Colton and Sam each wear laptop~email.send."
  [direct?]
  (let [log (atom [])
        {hosted :eng hosted-url :url} (engine-at nil)
        {laptop :eng laptop-url :url} (engine-at (fake-server log))
        _ (inv/create! laptop :capability
                       {:token "email.send"
                        :description "email.send through a server row."
                        :enforced_by "this engine's own power door"}
                       {:principal colton})
        _ (inv/create! laptop :mcp_server
                       {:name "emila" :transport "http"
                        :url "http://fake.invalid/mcp/"
                        :powers [{:power "email.send" :tools ["send"] :approval "person"}]}
                       {:principal colton})
        h (:row (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false
                                                   :audience "engine"}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton serve-scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:data :pairing_code])
                                           :mount false :serve true :serve_scope serve-scope}
                             {:principal colton}))
        lid (str (:id l))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    (powers-asked! hosted (str (:id h)) laptop lid)
    {:hosted hosted :laptop laptop :direct? direct? :log log
     :hid (str (:id h)) :lid lid
     :coltons (grant! hosted colton member-scope)
     :sams (grant! hosted sam member-scope)}))

(defn- forwarded
  "Run `f`; in poll mode the laptop polls one time when the call was
  forwarded."
  [{:keys [laptop lid direct?]} f]
  (let [answer (future (f))]
    (or (deref answer 500 nil)
        (do (when-not direct? (remote/poll-once! laptop lid 5))
            (deref answer 10000 nil)))))

(defn- session [{:keys [hosted]} p gid]
  {:principal p :visibility (grants/visibility hosted gid p)})

(defn- send!
  "`p`'s waymark_power on laptop~emila__send, wearing grant `gid`."
  [{:keys [hosted] :as m} p gid]
  (let [{:keys [visibility principal]} (session m p gid)]
    (forwarded m #(try (mcp-gate/invoke hosted visibility "laptop~emila__send"
                                        {:to "otto@example.test" :why "The household asked."}
                                        {:caller (:id principal) :principal principal})
                       (catch clojure.lang.ExceptionInfo e (ex-data e))))))

(defn- held!
  "waymark_held on the hosted engine, as `p` wearing grant `gid` → its
  document."
  [{:keys [hosted] :as m} p gid]
  (let [s (session m p gid)
        out (forwarded m #(mcp/call-tool hosted (mcp/door hosted) s "waymark_held" {}))]
    (some-> (get-in out [:content 0 :text]) wire/read-json)))

(defn- held-on-laptop
  "The laptop's held calls, by the principal of the caller its peer
  named."
  [{:keys [laptop]}]
  (let [st (:storage laptop)
        rdef (get (inv/resources laptop) :held_call)]
    (into {}
          (for [raw (store/with-tx st #(vec (store/query-rows st % :held_call {:state :held} {:limit 50})))
                :let [row (inv/decode-row rdef raw)]]
            [(str (get-in row [:data :peer_caller_principal])) (str (:id row))]))))

(defn- local-held!
  "One held call on the hosted engine that waits on Colton; its id."
  [{:keys [hosted]}]
  (let [st (:storage hosted)]
    (store/with-tx st
      (fn [tx] (store/insert-row! st tx :held_call
                                  {:id "call-local" :state :held :version 1
                                   :data {:waits_on "colton" :caller "agent"
                                          :tool "emila__send"}})))
    (watches/seed! hosted "colton")
    (watches/seed! hosted "sam")
    "call-local"))

(defn- remote-ids [doc]
  (set (keep #(when (= "laptop" (:peer %)) (:id %)) (:rows doc))))

(defn- local-ids [doc]
  (set (keep #(when (nil? (:peer %)) (:id %)) (:rows doc))))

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

(defn- while-away
  "Run `f` while the laptop is away: in poll mode the hosted engine has
  not heard its poll in ten minutes; in direct mode a post to it
  reaches nothing."
  [{:keys [hosted hid direct?]} f]
  (if direct?
    (with-redefs [peers/send! (fn [& _] {:status 0 :why "Connection refused"})]
      (f))
    (do (age! hosted hid) (f))))

(defn- mode [direct?] (if direct? "direct mode" "poll mode"))

(deftest waymark-held-shows-each-member-their-own-held-calls-on-a-shared-peer
  (doseq [direct? [false true]]
    (testing (mode direct?)
      (let [{:keys [coltons sams log] :as m} (paired direct?)
            local (local-held! m)]
        (send! m colton coltons)
        (send! m sam sams)
        (let [on-laptop (held-on-laptop m)]
          (testing "each member's power call is held on the laptop, for that member, and not sent"
            (is (= #{"colton" "sam"} (set (keys on-laptop))) (pr-str on-laptop))
            (is (empty? (filter #(= "tools/call" (:method %)) @log))))
          (testing "waymark_held on the hosted engine shows the held call with `peer`"
            (let [doc (held! m colton coltons)]
              (is (= #{(get on-laptop "colton")} (remote-ids doc)) (pr-str doc))
              (is (contains? (local-ids doc) local) (pr-str doc))
              (is (= ["laptop"] (get-in doc [:peers :answered])) (pr-str (:peers doc)))))
          (testing "two members of the same peer each see only their own"
            (let [doc (held! m sam sams)]
              (is (= #{(get on-laptop "sam")} (remote-ids doc)) (pr-str doc))
              (is (not (contains? (local-ids doc) local)) (pr-str doc))))
          (testing "a member who made no call through the peer sees none of its held calls"
            (let [anas (grant! (:hosted m) ana member-scope)]
              (is (= #{} (remote-ids (held! m ana anas)))))))
        (testing "an away peer is named under peers.away and the local held calls are still shown"
          (let [doc (while-away m #(held! m colton coltons))]
            (is (= ["laptop"] (get-in doc [:peers :away])) (pr-str (:peers doc)))
            (is (= #{} (remote-ids doc)) (pr-str doc))
            (is (contains? (local-ids doc) local) (pr-str doc))))))))
