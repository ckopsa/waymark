(ns waymark10.peering-mcp-test
  "Piece 5e of docs/spec-peering.md: the MCP door (R-5.9). The tools
  waymark_schema, waymark_query, waymark_get and waymark_history on
  `laptop~ticket` reach the mount /api/-/via/laptop/… and answer the
  remote rows, in poll mode and in direct mode. Two engines in one JVM,
  paired as peering_mount_test pairs them."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp.surface :as surface]
            [waymark10.server.members :as members]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.roles :as roles]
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

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 7900 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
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
  the laptop serves and publishes `ticket`; direct when `direct?`. The
  laptop serves `served`, read-only `ticket` unless given. With
  `person-only?` Colton holds no grant on the hosted engine, so he reads
  there as a person, by the owner rule alone."
  [direct? & [{:keys [served person-only?]}]]
  (let [served (or served scope)
        {hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton served)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope served}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:hosted hosted :laptop laptop :handler (engine/handler hosted) :direct? direct?
     :hid (str (:id h)) :lid lid :tid (str (:id tk))
     :named (when-not person-only? (grant! hosted colton [{:kind "laptop~ticket" :actions []}]))
     :local (when-not person-only? (grant! hosted colton [{:kind "ticket" :actions []}]))
     :sams (grant! hosted sam [{:kind "laptop~ticket" :actions []}])}))

(defn- forwarded
  "Run `f`; in poll mode the laptop polls one time when the call was
  forwarded."
  [{:keys [laptop lid direct?]} f]
  (let [answer (future (f))]
    (or (deref answer 500 nil)
        (do (when-not direct? (remote/poll-once! laptop lid 5))
            (deref answer 10000 nil)))))

(defn- tool
  "MCP tool `tname` on the hosted engine, as `p` wearing grant `gid`."
  [{:keys [hosted] :as m} p gid tname args]
  (let [session {:principal p :visibility (grants/visibility hosted gid p)}]
    (forwarded m #(mcp/call-tool hosted (mcp/door hosted) session tname args))))

(defn- through
  "GET at the mount `path` over HTTP, as `p` wearing grant `gid`."
  [{:keys [handler] :as m} p gid path]
  (forwarded m #(handler {:request-method :get
                          :uri (str "/api/-/via/laptop/" path)
                          :headers {"x-waymark-principal" (:id p)
                                    "x-waymark-grant" gid
                                    "accept" "application/json"}})))

(defn- text [out] (get-in out [:content 0 :text]))

(defn- doc [out] (some-> (text out) wire/read-json))

(defn- body-of [answer] (some-> (:body answer) wire/read-json))

(defn- problem-type [d] (some-> d :type str (str/replace #".*/" "")))

(defn- check-reads [m]
  (let [{:keys [tid named]} m
        kind "laptop~ticket"]
    (testing "waymark_query"
      (let [d (doc (tool m colton named "waymark_query" {:kind kind}))
            h (body-of (through m colton named "tickets"))]
        (is (str/includes? (wire/write-json d) tid) (pr-str d))
        (is (= (:self h) (:self d)))
        (is (= (map :id (:items h)) (map :id (:items d))))))
    (testing "waymark_get"
      (let [d (doc (tool m colton named "waymark_get" {:kind kind :id tid}))
            h (body-of (through m colton named (str "tickets/" tid)))]
        (is (= kind (:kind d)) (pr-str d))
        (is (= (str "/api/-/via/laptop/tickets/" tid) (:self d)))
        (is (= (select-keys h [:id :kind :state :self :data])
               (select-keys d [:id :kind :state :self :data])))))
    (testing "waymark_schema"
      (let [d (doc (tool m colton named "waymark_schema" {:kind kind}))
            h (body-of (through m colton named "schemas/ticket"))]
        (is (= kind (:kind d)) (pr-str d))
        (is (= "/api/-/via/laptop/tickets" (:href d)))
        (is (= h (:schema d)))))
    (testing "waymark_history"
      (let [out (tool m colton named "waymark_history" {:kind kind :id tid})
            h (through m colton named (str "tickets/" tid "/-/history"))]
        (is (str/includes? (str (text out)) kind) (pr-str out))
        (is (= (body-of h) (doc out)))))))

(deftest the-tools-read-remote-rows-in-poll-mode
  (check-reads (paired false)))

(deftest the-tools-read-remote-rows-in-direct-mode
  (check-reads (paired true)))

(deftest who-does-not-see-the-kind-finds-it-absent
  (let [{:keys [local sams tid] :as m} (paired false)
        none (problem-type (doc (tool m colton local "waymark_get"
                                      {:kind "laptop~widget" :id tid})))]
    (is (some? none))
    (testing "a caller whose grant does not name laptop~ticket"
      (is (= none (problem-type (doc (tool m colton local "waymark_query"
                                           {:kind "laptop~ticket"})))))
      (is (= none (problem-type (doc (tool m colton local "waymark_schema"
                                           {:kind "laptop~ticket"}))))))
    (testing "a second member is refused the peer of the first"
      (is (= none (problem-type (doc (tool m sam sams "waymark_get"
                                           {:kind "laptop~ticket" :id tid}))))))))

(defn- owned!
  "Give `eng` a factory domain Olive owns, so a person with no role is
  no manager (`roles/manager?` passes everyone while it has no owner)."
  [eng]
  (let [olive (t/principal {:id "olive" :display "Olive"})]
    (roles/ensure-factory-roles! eng)
    (inv/create! eng :member {:display "olive" :actor_type "human"}
                 {:principal members/registrar :id "olive"})
    (let [d (:row (inv/create! eng :domain {:name "factory"
                                            :charter "The engine's own work."
                                            :budget_usd_per_week 40M}
                               {:principal olive}))]
      (inv/invoke! eng :domain (str (:id d)) :restate {:owner "olive"}
                   {:principal olive
                    :if-match (inv/etag :domain (str (:id d)) (:version d))}))))

(deftest the-read-rule-leaves-a-second-members-surface-as-it-was
  ;; ticket 41c3a815: the peer's :read-rule (`reads-row?`) hides the
  ;; row; the owner rule of pieces 5b and 21b12881 already hides the
  ;; kinds and powers, so a second member's discover and powers carry
  ;; nothing of `laptop`, and the MCP get and query of `peer` miss it.
  (let [{:keys [hosted hid named] :as m} (paired true)
        _ (owned! hosted)
        owners (grant! hosted colton [{:kind "laptop~ticket" :actions []}
                                      {:kind "peer" :actions []}])
        sams (grant! hosted sam [{:kind "laptop~ticket" :actions []}
                                 {:kind "peer" :actions []}])
        absent (problem-type (doc (tool m sam sams "waymark_get"
                                        {:kind "peer" :id (str (random-uuid))})))]
    (testing "the owner's discover carries the published kind"
      (is (str/includes? (str (text (tool m colton named "waymark_discover" {})))
                         "laptop~ticket")))
    (testing "the second member's discover and powers carry nothing of it"
      (let [d (str (text (tool m sam sams "waymark_discover" {})))
            p (str (text (tool m sam sams "waymark_powers" {})))]
        (is (not (str/blank? d)))
        (is (not (str/includes? d "laptop~")) d)
        (is (not (str/includes? p "laptop~")) p)))
    (testing "the owner's MCP get and query of `peer` find the row"
      (is (= "peer" (:kind (doc (tool m colton owners "waymark_get" {:kind "peer" :id hid})))))
      (is (str/includes? (str (text (tool m colton owners "waymark_query" {:kind "peer"}))) hid)))
    (testing "the second member's MCP get and query of `peer` miss it"
      (is (some? absent))
      (is (= absent (problem-type (doc (tool m sam sams "waymark_get" {:kind "peer" :id hid})))))
      (let [q (str (text (tool m sam sams "waymark_query" {:kind "peer"})))]
        (is (not (str/blank? q)))
        (is (not (str/includes? q hid)) q)))))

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

(deftest a-read-while-the-peer-is-away-answers-peer-away
  (let [{:keys [hosted hid named] :as m} (paired false)]
    (age! hosted hid)
    (is (= "peer-away" (problem-type (doc (tool m colton named "waymark_query"
                                                {:kind "laptop~ticket"})))))))

(deftest an-invoke-on-a-remote-kind-is-refused
  (let [{:keys [named laptop tid] :as m} (paired true)
        out (tool m colton named "waymark_invoke"
                  {:kind "laptop~ticket" :id tid :action "close"})]
    (is (str/includes? (str (text out)) "not built yet") (pr-str out))
    (is (= "open" (some-> (store/with-tx (:storage laptop)
                            #(store/load-row (:storage laptop) % :ticket tid {}))
                          :state name))
        "nothing reached the laptop")))

(deftest the-tools-on-a-local-kind-answer-as-before
  (let [{:keys [hosted local] :as m} (paired true)
        id (str (:id (:row (inv/create! hosted :ticket {:title "Here"} {:principal colton}))))
        d (doc (tool m colton local "waymark_get" {:kind "ticket" :id id}))]
    (is (= "ticket" (:kind d)) (pr-str d))
    (is (= (str "/api/tickets/" id) (:self d)))
    (is (= "/api/tickets" (:href (doc (tool m colton local "waymark_schema"
                                            {:kind "ticket"})))))))

(defn- app
  "The MCP App's own tool `tname` (waymark_show's page) on the hosted
  engine, as Colton's delegate in one app session."
  [{:keys [hosted] :as m} tname args]
  (let [eng (assoc hosted :oidc {:app-ticket-secret "a-ticket-secret-for-the-test"})
        session {:bearer {:id "connector:colton" :acts-for "colton"}
                 :mcp-session-id "apps-session"}]
    (forwarded m #((get surface/app-bodies tname) eng (mcp/door hosted) session args))))

(deftest the-page-shows-a-remote-row-with-its-peer-and-its-doors
  (let [{:keys [laptop tid] :as m} (paired true {:served [{:kind "ticket" :actions ["close"]}]
                                                    :person-only? true})
        out (app m "waymark_app_read" {:kind "laptop~ticket" :id tid})
        view (:structuredContent out)]
    (testing "the row as the UI reads it, with the peer's name and its doors"
      (is (= ["laptop" "open" "Fix the gate · Open"]
             [(:peer view) (:state view) (:summary view)])
          (pr-str out))
      (is (= ["close"] (mapv :action (:doors view)))))
    (testing "the person's tap closes it on the laptop"
      (let [r (app m "waymark_app_act" {:kind "laptop~ticket" :id tid :action "close"
                                        :ticket (:ticket view)})]
        (is (not (:isError r)) (pr-str r))
        (is (= "closed" (some-> (store/with-tx (:storage laptop)
                                  #(store/load-row (:storage laptop) % :ticket tid {}))
                                :state name)))))))

(deftest the-page-of-an-away-peer-is-its-banner
  (let [{:keys [hosted hid tid] :as m} (paired false {:person-only? true})]
    (age! hosted hid)
    (let [out (app m "waymark_app_read" {:kind "laptop~ticket" :id tid})
          view (:structuredContent out)]
      (is (not (:isError out)) (pr-str out))
      (is (= ["laptop" []] [(:peer view) (:doors view)]))
      (is (some? (get-in view [:away :seen_at]))))))
