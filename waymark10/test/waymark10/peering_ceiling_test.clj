(ns waymark10.peering-ceiling-test
  "The ceiling a person on the serving engine gives a peer
  (docs/spec-peering.md R-1.18i to R-1.18l): two engines in one JVM,
  paired by address as peering_wants_test pairs them. An ask of the
  hosted engine (A) within the ceiling that the laptop's (B) person wrote
  applies there with no tap; any entry outside it is held whole."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.outside-principal :as op]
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

(def ^:private delegate
  (assoc (t/principal {:id "colton-claude" :type :agent :display "Claude for Colton"})
         :acts-for "colton"))

(def ^:private opened
  "This peer can give itself any access to the rows of this engine, with no tap here.")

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
  (let [url (str "http://localhost:" (+ 9460 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket note]
                            :peering {:public-url url}})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch Exception e (or (ex-data e) {:message (ex-message e)}))))

(defn- row-of [eng id] (peers/peer-row eng (str id)))

(defn- data-of [eng id] (:data (row-of eng id)))

(defn- holds [eng]
  (let [st (:storage eng)]
    (vec (store/with-tx st #(store/query-rows st % :held_call {} {:limit 50})))))

(defn- held-asks [eng]
  (filterv #(= "held" (some-> (:state %) name)) (holds eng)))

(defn- peer-rows [eng]
  (let [st (:storage eng)]
    (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 50})))))

(defn- restate! [eng id inp]
  (inv/invoke! eng :peer (str id) :restate inp {:principal colton}))

(defn- ask!
  "The owner on A writes `wants`, and A sends it to B."
  [hosted hid wants]
  (restate! hosted hid {:wants wants})
  (asks/send-wants! hosted hid))

(defn- surface-of [eng hid]
  (some-> (:surface (data-of eng hid)) str not-empty wire/read-json))

(defn- whys
  "The sentences the log of peer `id` carries beside its actors."
  [eng id]
  (let [st (:storage eng)]
    (vec (keep #(get-in % [:actor :why])
               (store/with-tx st (fn [tx] (store/transitions st tx {:kind :peer :resource-id (str id)} {})))))))

(defn- scope-of [eng id]
  (set (map (fn [e] [(name (:kind e)) (set (map name (:actions e)))]) (:serve_scope (data-of eng id)))))

(defn- pair!
  "Hosted (A) mounts the laptop; the laptop (B) serves nothing yet.
  Colton, on B, holds tickets and notes with close. → {:hosted :laptop
  :hid :lid}."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (str (:id (:row (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                                         {:principal colton}))))
        _ (grant! laptop colton [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}])
        lid (str (:id (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :mount false :serve false}
                                         {:principal colton}))))]
    (is (= 200 (:status (address/greet! laptop lid))))
    (is (some? (:peer_public_key (data-of hosted hid))) "paired")
    {:hosted hosted :laptop laptop :hid hid :lid lid}))

(deftest an-ask-within-the-ceiling-applies-with-no-tap
  (let [{:keys [hosted laptop hid lid]} (pair!)]
    (testing "a person on B writes the ceiling; B writes who and when"
      (restate! laptop lid {:ask_ceiling [{:kind "ticket" :actions ["close"]}]})
      (is (= "colton" (:ceiling_by (data-of laptop lid))))
      (is (some? (:ceiling_at (data-of laptop lid)))))
    (testing "an ask within it: no held call; B serves it, approved by the person of the ceiling"
      (ask! hosted hid [{:kind "ticket" :actions []}])
      (is (empty? (holds laptop)) "no held call")
      (let [d (data-of laptop lid)]
        (is (true? (:serve d)))
        (is (= #{["ticket" #{}]} (scope-of laptop lid)))
        (is (some? (:serve_grant d)))
        (is (= "colton" (:approved_by d))))
      (is (= "given" (:wants_state (data-of hosted hid))))
      (remote/publish! laptop lid)
      (is (contains? (set (get-in (surface-of hosted hid) [:discovery :kinds])) "ticket")
          "A's discovery lists it")
      (is (some #(str/includes? (str %) "hosted gave itself this scope under the ceiling that colton wrote on")
                (whys laptop lid))
          (pr-str (whys laptop lid))))
    (testing "one kind outside the ceiling: the ask is held whole, and B serves the old scope"
      (let [grant (:serve_grant (data-of laptop lid))]
        (ask! hosted hid [{:kind "ticket" :actions ["close"]} {:kind "note" :actions []}])
        (is (= "waiting" (:wants_state (data-of hosted hid))))
        (is (= 1 (count (held-asks laptop))))
        (is (= grant (:serve_grant (data-of laptop lid))))
        (is (= #{["ticket" #{}]} (scope-of laptop lid)))))
    (testing "the publication carries the ceiling, and A keeps it with the surface"
      (remote/publish! laptop lid)
      (is (= [{:kind "ticket" :actions ["close"]}] (:ceiling (surface-of hosted hid)))))
    (testing "after open_ceiling, an ask for two kinds with actions applies at once"
      (inv/invoke! laptop :peer lid :open_ceiling {} {:principal colton})
      (is (true? (:ask_ceiling_all (data-of laptop lid))))
      (ask! hosted hid [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}])
      (is (= "given" (:wants_state (data-of hosted hid))))
      (is (empty? (held-asks laptop)) "the held ask before is withdrawn, and none is new")
      (is (= #{["ticket" #{"close"}] ["note" #{"close"}]} (scope-of laptop lid)))
      ;; A takes one changed surface a minute (R-4.10): read B's own
      (is (= "all" (:ceiling (remote/publication laptop (row-of laptop lid))))))
    (testing "a `*` entry with actions is still refused, and A's refused holds the sentence"
      (ask! hosted hid [{:kind "*" :actions ["close"]}])
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (str/includes? (str (:refused (data-of hosted hid))) "`*` entry"))
      (is (empty? (held-asks laptop))))
    (testing "after close_ceiling, a wider ask is held again"
      (inv/invoke! laptop :peer lid :close_ceiling {} {:principal colton})
      (is (false? (:ask_ceiling_all (data-of laptop lid))))
      (ask! hosted hid [{:kind "ticket" :actions []}])
      (is (= "given" (:wants_state (data-of hosted hid))) "a narrower ask still applies")
      (ask! hosted hid [{:kind "note" :actions ["close"]}])
      (is (= "waiting" (:wants_state (data-of hosted hid))))
      (is (= 1 (count (held-asks laptop))))
      (is (= #{["ticket" #{}]} (scope-of laptop lid))))
    (testing "a ceiling narrower than serve_scope takes nothing back"
      (let [before (data-of laptop lid)]
        (restate! laptop lid {:ask_ceiling [{:kind "note" :actions []}]})
        (is (= #{["ticket" #{}]} (scope-of laptop lid)))
        (is (= (:serve_grant before) (:serve_grant (data-of laptop lid))))))))

(deftest no-agent-and-no-peer-writes-a-ceiling
  (let [{:keys [laptop lid]} (pair!)
        as-peer (op/principal peers/principal-prefix (row-of laptop lid))
        doors [[:restate {:ask_ceiling [{:kind "ticket" :actions ["close"]}]}]
               [:open_ceiling {}]
               [:close_ceiling {}]]]
    (testing "a peer's call writes no ceiling, with peer and those doors in its scope"
      (refusal #(grant! laptop as-peer [{:kind "peer" :actions ["restate" "open_ceiling" "close_ceiling"]}]))
      (doseq [[action inp] doors]
        (is (some? (refusal #(inv/invoke! laptop :peer lid action inp {:principal as-peer})))
            (name action)))
      (is (nil? (:ask_ceiling (data-of laptop lid))))
      (is (nil? (:ceiling_by (data-of laptop lid))))
      (is (not (true? (:ask_ceiling_all (data-of laptop lid))))))
    (testing "an agent's restate with ask_ceiling, and its open_ceiling, are refused by a-person-holds-it"
      (refusal #(grant! laptop delegate [{:kind "peer" :actions ["restate" "open_ceiling"]}]))
      (doseq [[action inp] (take 2 doors)]
        (let [r (refusal #(inv/invoke! laptop :peer lid action inp {:principal delegate}))]
          (is (= "a-person-holds-it" (some-> (:guard r) name)) (pr-str r))))
      (is (nil? (:ceiling_by (data-of laptop lid)))))
    (testing "open_ceiling is a confirm door with its sentence; close_ceiling is not"
      (let [actions (:actions (get (inv/resources laptop) :peer))]
        (is (true? (get-in actions [:open_ceiling :safety :confirm])))
        (is (= opened (get-in actions [:open_ceiling :safety :consequence])))
        (is (false? (get-in actions [:close_ceiling :safety :confirm])))))))

(deftest an-agents-create-with-a-ceiling-is-held-and-its-allow-writes-it
  (let [{laptop :eng} (engine-at)
        _ (grant! laptop colton [{:kind "ticket" :actions ["close"]}])
        body {:name "other" :mount false :serve false
              :ask_ceiling [{:kind "ticket" :actions ["close"]}]}]
    (testing "the agent's create is held for its person"
      (let [r (refusal #(inv/create! laptop :peer body {:principal delegate}))]
        (is (= "a-person-or-their-agent-proposes" (some-> (:guard r) name)) (pr-str r)))
      (is (empty? (peer-rows laptop))))
    (testing "the Allow writes the ceiling, by the person who allowed it"
      (let [h (held/hold-door! laptop {:kind :peer :action :create :body body
                                       :caller "colton-claude" :owner "colton"
                                       :why "a-person-or-their-agent-proposes"})
            out (inv/invoke! laptop :held_call (str (:id h)) :allow {} {:principal colton})]
        (held/after-allow! laptop (get (inv/resources laptop) :held_call) :allow out))
      (let [row (first (filter #(= "other" (get-in % [:data :name])) (peer-rows laptop)))]
        (is (some? row))
        (is (= [["ticket" ["close"]]]
               (mapv (fn [e] [(name (:kind e)) (mapv name (:actions e))]) (get-in row [:data :ask_ceiling]))))
        (is (= "colton" (get-in row [:data :ceiling_by])))
        (is (some? (get-in row [:data :ceiling_at])))))))
