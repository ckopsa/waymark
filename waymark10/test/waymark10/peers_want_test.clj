(ns waymark10.peers-want-test
  "The door `want` of a peer (docs/spec-peering.md R-1.18m): the owner,
  or an agent that acts for the owner, changes what this engine wants.
  A narrower list runs at once; a wider one from the agent is held for
  the owner's tap. Two engines in one JVM for the last part."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.delegation :as delegation]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private mayor
  (assoc (t/principal {:id "seat:mayor" :type :agent :display "mayor (seat)"})
         :acts-for "colton"))

(def ^:private sams-agent
  (assoc (t/principal {:id "seat:sams" :type :agent :display "sam's (seat)"})
         :acts-for "sam"))

(defn- kind [k plural]
  (r/resource
   {:kind k
    :plural plural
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
             :display {:label "Close" :order 1 :description "Close this one"}}}}))

(def ^:private ticket (kind :ticket "tickets"))

(def ^:private note (kind :note "notes"))

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 8960 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket note]
                            :peering {:public-url url}})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- row-of [eng id] (peers/peer-row eng (str id)))

(defn- data-of [eng id] (:data (row-of eng id)))

(defn- held-asks [eng]
  (let [st (:storage eng)]
    (filterv #(= "held" (some-> (:state %) name))
             (store/with-tx st #(store/query-rows st % :held_call {} {:limit 50})))))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- want! [eng id wants p]
  (inv/invoke! eng :peer (str id) :want {:wants wants} {:principal p}))

(defn- entries [ws]
  (mapv (fn [e] {:kind (:kind e) :actions (vec (:actions e))}) ws))

(defn- one-peer
  "An engine with Colton's peer `laptop`, mounting, with `wants`."
  [wants]
  (let [{eng :eng} (engine-at)
        id (str (:id (:row (inv/create! eng :peer (cond-> {:name "laptop" :mount true :serve false}
                                                    wants (assoc :wants wants))
                                         {:principal colton}))))]
    {:eng eng :id id}))

(deftest wants-beyond-judges-against-the-stored-list
  (let [stored [{:kind "ticket" :actions ["close"]} {:kind "note"}]]
    (is (empty? (peers/wants-beyond stored [{:kind "ticket" :actions []}])))
    (is (empty? (peers/wants-beyond stored stored)))
    (is (empty? (peers/wants-beyond stored [])))
    (is (= [{:kind "note" :actions ["close"]}]
           (peers/wants-beyond stored [{:kind "note" :actions ["close"]}])))
    (is (= [{:kind "memo" :actions []}] (peers/wants-beyond stored [{:kind "memo"}])))
    (is (= [{:kind "ticket" :actions []}] (peers/wants-beyond [] [{:kind "ticket"}])))))

(deftest the-owner-and-their-agent-want
  (let [{:keys [eng id]} (one-peer [{:kind "ticket" :actions ["close"]} {:kind "note" :actions []}])]
    (testing "the owner's want runs"
      (want! eng id [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}] colton)
      (is (= [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}]
             (entries (:wants (data-of eng id)))))
      (is (= "sent" (:wants_state (data-of eng id)))))
    (testing "the agent's narrower want runs at once, with no held call, and the ask is sent again"
      (want! eng id [{:kind "ticket" :actions []}] mayor)
      (is (= [{:kind "ticket" :actions []}] (entries (:wants (data-of eng id)))))
      (is (= "sent" (:wants_state (data-of eng id))))
      (is (nil? (:wants_hash (data-of eng id))))
      (is (empty? (held-asks eng))))
    (testing "the agent's wider want is held, and the row does not change"
      (let [wider [{:kind "ticket" :actions ["close"]} {:kind "note" :actions []}]
            r (refusal #(want! eng id wider mayor))]
        (is (= "a-wider-want-is-the-owners" (some-> (:guard r) name)) (pr-str r))
        (is (delegation/hold-guard? (:guard r)) "so the router mints a held call")
        (is (nil? (get-in r [:evidence :refused])) "and does not let the refusal stand")
        (is (= "Ask laptop for more: ticket (close), note." (get-in r [:evidence :shown])))
        (is (= [{:kind "ticket" :actions []}] (entries (:wants (data-of eng id)))))
        (testing "the owner's Allow runs it exactly as written"
          (let [h (held/hold-door! eng {:kind :peer :action :want :id id
                                        :body {:wants wider}
                                        :caller "seat:mayor" :owner "colton"
                                        :why "a-wider-want-is-the-owners"
                                        :shown (get-in r [:evidence :shown])})
                out (inv/invoke! eng :held_call (str (:id h)) :allow {} {:principal colton})]
            (held/forward! eng (:row out)))
          (is (= wider (entries (:wants (data-of eng id)))))
          (is (= "sent" (:wants_state (data-of eng id)))))))
    (testing "restate with wants by an agent is still refused"
      (is (= "a-person-holds-it"
             (some-> (:guard (refusal #(inv/invoke! eng :peer id :restate {:wants []} {:principal mayor})))
                     name))))))

(deftest an-agents-first-want-is-held
  (let [{:keys [eng id]} (one-peer nil)
        r (refusal #(want! eng id [{:kind "ticket" :actions []}] mayor))]
    (is (= "a-wider-want-is-the-owners" (some-> (:guard r) name)))
    (is (nil? (get-in r [:evidence :refused])))
    (is (= "Ask laptop for more: ticket." (get-in r [:evidence :shown])))
    (is (empty? (:wants (data-of eng id))))))

(deftest each-other-caller-is-refused
  (let [{:keys [eng id]} (one-peer [{:kind "ticket" :actions ["close"]}])
        refused? (fn [p]
                   (let [r (refusal #(want! eng id [] p))]
                     (and (= "a-wider-want-is-the-owners" (some-> (:guard r) name))
                          (str/includes? (str (get-in r [:evidence :refused])) "cannot change them"))))]
    (testing "a person who is not the owner"
      (is (refused? sam)))
    (testing "an agent that acts for another person"
      (is (refused? sams-agent)))
    (testing "a peer, even one that names the owner"
      (is (refused? (assoc (t/principal {:id (str "peer:" id) :type :agent :display "peer"})
                           :acts-for "colton"))))
    (is (= [{:kind "ticket" :actions ["close"]}] (entries (:wants (data-of eng id)))))))

(defn- kinds-of [eng hid]
  (some-> (:surface (data-of eng hid)) str not-empty wire/read-json :discovery :kinds set))

(defn- served-kinds [eng lid]
  (set (get-in (remote/publication eng (row-of eng lid)) [:discovery :kinds])))

(deftest two-engines-an-agents-narrower-want-gives-back
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (str (:id (:row (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                                         {:principal colton}))))
        _ (grant! laptop colton [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}])
        lid (str (:id (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :mount false :serve false}
                                         {:principal colton}))))]
    (is (= 200 (:status (address/greet! laptop lid))))
    (testing "the owner asks for tickets and notes; B's owner allows it"
      (want! hosted hid [{:kind "ticket" :actions []} {:kind "note" :actions []}] colton)
      (asks/send-wants! hosted hid)
      (let [out (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :allow {}
                             {:principal colton})]
        (held/forward! laptop (:row out)))
      (remote/publish! laptop lid)
      (is (every? (kinds-of hosted hid) ["ticket" "note"])))
    (testing "the agent's narrower want: B narrows with no tap, and notes leave A's discovery"
      (let [held-before (count (held-asks laptop))]
        (want! hosted hid [{:kind "ticket" :actions []}] mayor)
        (is (empty? (held-asks hosted)) "no held call on A")
        (asks/send-wants! hosted hid)
        (is (= "given" (:wants_state (data-of hosted hid))))
        (is (= ["ticket"] (mapv :kind (:serve_scope (data-of laptop lid)))))
        (is (= held-before (count (held-asks laptop))) "no tap on B")
        (is (contains? (served-kinds laptop lid) "ticket"))
        (is (not (contains? (served-kinds laptop lid) "note")) "B publishes no notes to A")))))
