(ns waymark10.outside-principal-test
  "The shared approval part (docs/spec-peering.md § 1.3, piece 1): the
  `:outside-principal` key expands to the very parts `integration`
  declared by hand before it (R-1.23), and refuses a declaration that
  writes one of them again (R-1.20). No storage: declarations only."
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [waymark10.declaration :as declaration]
            [waymark10.server.delegation :as delegation]
            [waymark10.server.integrations :as integrations]
            [waymark10.server.mirror :as mirror]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.seats.owners :as owners]
            [waymark10.server.webhooks :as webhooks]
            [waymark10.types :as t]))

(defn- form-of [s]
  (if (m/schema? s) (m/form s) s))

(defn- entries [schema]
  (filter vector? (rest (form-of schema))))

(defn- face
  "What a guard shows: its name, its texts and how it holds."
  [g]
  (select-keys g [:name :explain :open :hide :hold :vars]))

;; ── what integration declared by hand before piece 1 ──────────────────

(def ^:private holds-it
  {:name :a-person-holds-it
   :open "No door changes who the caller is: ask a person of the house."
   :explain "An integration is a person's to approve, pause, resume, rotate and retire; no agent and no integration moves one."})

(def ^:private proposes
  {:name :a-person-or-their-agent-proposes
   :hold true
   :open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
   :explain "An integration is proposed by a person, or by an agent for its person's tap; the call is held for that person."})

(def ^:private approves
  {:name :a-person-or-their-agent-approves
   :hold :agents
   :vars [:shown]
   :open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
   :explain "An integration is approved by a person, or by an agent for its person's tap. {shown}"})

(def ^:private creator
  ;; g/not-the-field's expression guard names no vars
  {:name :the-creator-does-not-decide
   :vars {}
   :explain "The person who proposed this integration cannot be the one who approves it; another person decides."
   :open (str "The wall is about WHO, not about a field of this "
              "door: there is nothing to send that opens it. Ask "
              "another person of the house to approve.")})

(def ^:private speaks
  {:name :speaks-for-an-outside-member
   :vars [:problem]
   :explain "{problem}"
   :open "Name an outside member in `on_behalf_of`, or leave it empty for an integration that acts as itself."})

(def ^:private asks-again
  {:name :the-engine-asks-again
   :hide true
   :explain "The engine sends an integration back to proposed at boot, when the law asks more of it than its grant admits; nobody does by hand."})

(def ^:private doors-before
  {:approve {:from #{:proposed} :to :live
             :guards [approves creator speaks]
             :touches [{:kind :grant :action :create}
                       {:kind :grant :action :accept}
                       {:kind :grant :action :revoke}]
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "The approve mints the grant this integration wears; the way back is pause, or retire."}
             :display {:label "Approve" :style :primary :order 1
                       :description "Let this integration act, as itself, with the scope the law asks of it"}}
   :pause {:from #{:live} :to :paused
           :guards [holds-it]
           :safety {:idempotent true :reversible true :confirm false}
           :display {:label "Pause" :order 2
                     :description "Stop applying what it sends, and stop its calls, until resume"}}
   :resume {:from #{:paused} :to :live
            :guards [holds-it]
            :safety {:idempotent true :reversible true :confirm false}
            :display {:label "Resume" :order 3}}
   :rotate {:from #{:live :paused}
            :guards [holds-it]
            :safety {:idempotent true :reversible false :confirm false
                     :one-way "The new secret signs from now on; the old one is accepted for 24 hours and then not again."}
            :display {:label "Rotate the secret" :order 4}}
   :rescope {:from #{:live :paused} :to :proposed
             :guards [asks-again]
             :waives #{:edit-shape}
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "What it sends is kept, not applied, until a person approves it again."}
             :display {:label "Ask again" :order 8}}
   :retire {:from #{:proposed :live :paused} :to :retired
            :guards [holds-it]
            :safety {:idempotent true :reversible false :confirm true
                     :consequence "This integration stops for good: nothing it sends is applied and nothing calls it again."}
            :display {:label "Retire" :style :danger :order 9}}})

(def ^:private fields-before
  {:grant {:optional true :kind :grant
           :x-display {:label "The grant it wears"
                       :help "Minted when a person approves it, to integration:<id>. Engine-written."}}
   :scope_wanted {:optional true
                  :x-display {:label "What the law asks of it"
                              :help "Every door the law has it run and every power its effects call; the scope its grant is minted with. Engine-written."}}
   :widened_by {:optional true
                :x-display {:label "What it asks anew"
                            :help "What the law asks of it that the grant it wears does not admit: a deploy widened its scope and sent it back to proposed, until a person approves it again. Engine-written."}}
   :created_by {:optional true :x-ref {:principal true}
                :x-display {:label "Proposed by"
                            :help "Who made the row, a person or the agent that proposed it; that one cannot approve it. Engine-written."}}
   :allowed_by {:optional true :x-ref {:principal true}
                :x-display {:label "Allowed by"
                            :help "The person whose tap ran an agent's held proposal. Engine-written."}}
   :approved_by {:optional true :x-ref {:principal true}
                 :x-display {:label "Approved by"
                             :help "The person whose tap minted its grant. Engine-written."}}})

(defn- seen
  "The parts of a normalized door that `want` names."
  [a want]
  (cond-> (select-keys a (keys want))
    (:from want) (update :from set)
    (:guards want) (update :guards #(mapv face %))
    (:safety want) (update :safety select-keys (keys (:safety want)))
    (:display want) (update :display select-keys (keys (:display want)))))

(deftest integration-is-the-same-after-the-key
  (let [r integrations/integration]
    (testing "the machine"
      (is (= [:proposed :live :paused :retired] (vec (:states r))))
      (is (= :proposed (:initial r)))
      (is (= #{:retired} (set (:terminal r)))))
    (testing "the doors, their guards in order, safety, consequences and display"
      (is (= (set (keys doors-before)) (set (keys (:actions r)))))
      (doseq [[k want] doors-before]
        (is (= want (seen (get-in r [:actions k]) want)) (str "door " k))))
    (testing "the create walls, in order"
      (is (= [speaks proposes] (mapv face (:create-guards r)))))
    (testing "the schema: the six fields after the create fields, then the kind's own"
      (let [own (mapv first (entries (:create-schema r)))
            es (entries (:schema r))]
        (is (= (into own [:grant :scope_wanted :widened_by :created_by :allowed_by
                          :approved_by :previous_secret :rotated_at])
               (mapv first es)))
        (doseq [[k props] fields-before
                :let [e (some #(when (= k (first %)) %) es)]]
          (is (= props (select-keys (second e) (keys props))) (str "field " k)))))
    (testing "nothing says outside principal after the expansion (R-1.16)"
      (is (not (contains? r :outside-principal))))))

;; ── the key on a kind of its own ──────────────────────────────────────

(def ^:private words {:noun "thing" :actor {:id "things" :display "Things"}})

(def ^:private thing
  {:kind :thing
   :schema [:map [:name :string]]
   :create-schema [:map [:name :string]]
   :outside-principal {:prefix "thing:"
                       :scope {:field :wanted :author :law}
                       :grant :grant
                       :decider :four-eyes
                       :words words}})

(deftest the-key-expands-with-its-defaults
  (let [x (op/expand thing)]
    (is (= #{:approve :pause :resume :rescope :retire} (set (keys (:actions x)))))
    (is (= [:name :grant :wanted :widened_by :created_by :allowed_by :approved_by]
           (mapv first (entries (:schema x)))))
    (is (= #{:retired} (:terminal x)))
    (is (= "This thing stops for good: nothing it sends is applied and nothing calls it again."
           (get-in x [:actions :retire :safety :consequence])))
    (is (= [:a-person-or-their-agent-approves :the-creator-does-not-decide]
           (mapv :name (get-in x [:actions :approve :guards]))))
    (is (not (contains? x :outside-principal))))
  (testing "a door of the kind's own that leaves retired keeps it from terminal (R-1.17e)"
    (is (nil? (:terminal (op/expand (assoc thing :actions {:restore {:from #{:retired} :to :live}})))))))

(deftest a-kind-adds-guards-in-their-slots
  (let [own (op/guard words :a-person-holds-it)
        x (op/expand (assoc-in thing [:outside-principal :guards]
                               {:approve {:before [(assoc own :name :first)]
                                          :after [(assoc own :name :last)]}}))]
    (is (= [:first :a-person-or-their-agent-approves :the-creator-does-not-decide :last]
           (mapv :name (get-in x [:actions :approve :guards]))))))

(deftest one-home-for-each-part
  (testing "a door, a state or a field the expansion makes, written by hand, refuses (R-1.20)"
    (is (thrown-with-msg? Exception #"door :approve is the expansion's"
                          (op/expand (assoc thing :actions {:approve {:from #{:live} :to :live}}))))
    (is (thrown-with-msg? Exception #":states is the expansion's"
                          (op/expand (assoc thing :states [:proposed]))))
    (is (thrown-with-msg? Exception #"are the expansion's"
                          (op/expand (assoc thing :schema [:map [:name :string] [:grant :string]])))))
  (testing "a parameter that names an unknown door, or an expanded guard again, refuses"
    (is (thrown-with-msg? Exception #"no expanded door"
                          (op/expand (assoc-in thing [:outside-principal :guards]
                                               {:frobnicate {:before []}}))))
    (is (thrown-with-msg? Exception #"makes already"
                          (op/expand (assoc-in thing [:outside-principal :guards]
                                               {:approve {:after [(op/guard words :the-creator-does-not-decide)]}})))))
  (testing "a decider or an author the key does not know refuses rather than expanding wrong"
    (is (thrown-with-msg? Exception #"no decider"
                          (op/expand (assoc-in thing [:outside-principal :decider] :whoever))))
    (is (thrown-with-msg? Exception #"no author"
                          (op/expand (assoc-in thing [:outside-principal :scope :author] :whoever))))))

(deftest the-registry-leaves-other-kinds-alone
  (is (= {:kind :other} (declaration/expand-keys {:kind :other}))))

(deftest the-principal-of-a-row
  (is (= "integration:i1" (integrations/principal-id {:id "i1"})))
  (is (integrations/integration-principal? (integrations/principal {:id "i1"})))
  (is (not (op/prefixed? "peer:" (integrations/principal {:id "i1"})))))

;; ── the registry of prefixes (piece 2, R-1.25) ─────────────────────────

(def ^:private a-peer
  ;; it names a person, so only the registry keeps it from being held
  {:id "peer:x" :type :agent :acts-for "colton" :display "x"})

(def ^:private an-agent {:id "seat:mayor" :type :agent :acts-for "colton"})

(defn- named [guards k]
  (some #(when (= (name k) (name (:name %))) %) guards))

(defn- judged [g row p]
  ((:check g) row {} {:principal p}))

(deftest the-registry-names-the-outside-principals
  (is (op/outside-principal? a-peer))
  (is (op/outside-principal? (integrations/principal {:id "i1"})))
  (is (not (op/outside-principal? an-agent))))

(deftest a-peer-cannot-propose-or-approve-an-integration
  (let [r integrations/integration
        proposes (named (:create-guards r) :a-person-or-their-agent-proposes)
        approves (named (get-in r [:actions :approve :guards]) :a-person-or-their-agent-approves)
        row {:id "i1" :data {:name "vcs"}}]
    (doseq [g [proposes approves]]
      (testing (name (:name g))
        (let [v (judged g row a-peer)]
          (is (t/deny? v))
          (is (some? (get-in v [:evidence :refused])) "refused outright, not held"))))
    (testing "an agent that acts for a person is still held"
      (let [v (judged proposes nil an-agent)]
        (is (t/deny? v))
        (is (nil? (get-in v [:evidence :refused])))))))

(deftest a-bare-peer-gets-the-narrow-branch
  ;; R-1.24: the principal of a peer is an :agent with no acts-for, and
  ;; each line that reads a principal's type gives it the narrow answer
  (let [peer {:id "peer:x" :type :agent :display "x"}]
    (testing "no person stands behind it, so nobody holds its call"
      (is (nil? (delegation/hold-owner {:principal peer :find (fn [& _] [])}))))
    (testing "its hand opens no seat as a person's"
      (is (nil? (owners/opening-person {:principal peer}))))
    (testing "with no grant it holds no door and fires no seat"
      (is (false? (webhooks/holds-door? peer nil :ticket :create)))
      (is (false? (webhooks/holds-seat-fire? peer nil "s1"))))))

;; ── a scope a person writes, :when and the owner's bound (piece 3) ─────

(def ^:private served-fields
  [[:name :string]
   [:serve {:optional true} [:maybe :boolean]]
   [:serve_scope {:optional true} [:maybe :any]]])

(def ^:private served
  {:kind :served
   :schema (into [:map] served-fields)
   :create-schema (into [:map] served-fields)
   :outside-principal {:prefix "served:"
                       :scope {:field :serve_scope :author :person}
                       :grant :serve_grant
                       :when :serve
                       :decider :owner-bounded
                       :words words}})

(def ^:private colton {:id "colton" :type :human :display "Colton"})

(defn- holding
  "A ctx whose caller is `p`, holding one live grant of `scope`."
  [p scope]
  {:principal p
   :find (fn [kind q _]
           (when (and (= :grant kind) (= (:id p) (:audience q)))
             [{:id "g-own" :state :accepted :data {:scope scope}}]))})

(def ^:private tickets [{:kind "ticket" :actions ["read" "edit"]}])

(deftest a-person-scoped-kind-expands
  (let [x (op/expand served)]
    (is (= #{:approve :pause :resume :restate :retire} (set (keys (:actions x)))))
    (is (= [:a-person-or-their-agent-approves :serve-scope-within-owner]
           (mapv :name (get-in x [:actions :approve :guards]))))
    (is (= [:name :serve :serve_scope :serve_grant :widened_by :created_by :allowed_by :approved_by]
           (mapv first (entries (:schema x)))))
    (testing "a row whose :when is off is born live; one with it on is proposed (R-1.19)"
      (is (= :live (:state ((:on-create x) {:state :proposed :data {:name "laptop"}} {:principal colton}))))
      (is (= :proposed (:state ((:on-create x) {:state :proposed :data {:name "laptop" :serve true}}
                                               {:principal colton})))))
    (testing "the scope field is the kind's own: a kind that leaves it out refuses"
      (is (thrown-with-msg? Exception #"declare it in :schema"
                            (op/expand (assoc served :schema [:map [:name :string] [:serve :boolean]])))))))

(deftest the-owner-approves-within-their-grant
  (let [x (op/expand served)
        [approves within] (get-in x [:actions :approve :guards])
        row (fn [scope] {:id "s1" :state :proposed
                         :data {:name "laptop" :serve true :serve_scope scope :created_by "colton"}})
        ctx (holding colton tickets)]
    (testing "the creator approves their own peer, within their grant (R-10.8)"
      (is (t/allow? (judged approves (row [{:kind "ticket" :actions ["read"]}]) colton)))
      (is (t/allow? ((:check within) (row [{:kind "ticket" :actions ["read"]}]) {} ctx))))
    (testing "a serve scope wider than the approver's grant is refused at approve"
      (is (t/deny? ((:check within) (row [{:kind "ticket" :actions ["read" "delete"]}]) {} ctx)))
      (is (t/deny? ((:check within) (row [{:kind "member" :actions ["read"]}]) {} ctx))))
    (testing "audience engine falls back to four-eyes"
      (let [r (assoc-in (row [{:kind "member" :actions ["read"]}]) [:data :audience] "engine")]
        (is (t/deny? ((:check within) r {} ctx)))
        (is (t/allow? ((:check within) r {} (holding {:id "sam" :type :human} []))))))))

(deftest a-person-bound-by-subject-is-bounded-by-their-member-grant
  (let [x (op/expand served)
        [_ within] (get-in x [:actions :approve :guards])
        sub {:id "google|42" :type :human}
        ctx {:principal sub
             :read (fn [_ _] nil)
             :find (fn [kind q _]
                     (case kind
                       :member (when (= "google|42" (:subject q)) [{:id "m-42" :data {:subject "google|42"}}])
                       :grant (when (= "m-42" (:audience q))
                                [{:id "g-m" :state :accepted :data {:scope tickets}}])
                       nil))}
        row (fn [scope] {:id "s1" :state :proposed
                         :data {:name "laptop" :serve true :serve_scope scope :created_by "google|42"}})]
    (testing "the grant on their member id admits `ticket`"
      (is (t/allow? ((:check within) (row [{:kind "ticket" :actions ["read"]}]) {} ctx))))
    (testing "`invoice` is past that grant: refused, naming it"
      (let [v ((:check within) (row [{:kind "ticket" :actions ["read"]}
                                     {:kind "invoice" :actions ["read"]}]) {} ctx)]
        (is (t/deny? v))
        (is (= ["invoice"] (get-in v [:evidence :beyond])))))))

(defn- by-role
  "A ctx whose caller is `p`: `member` is their member row, colton owns
  the factory domain, the engine serves `ticket` and `invoice`, and `p`
  holds one live grant of `scope` when one is given."
  ([p member] (by-role p member nil))
  ([p member scope]
   {:principal p
    :rdefs (fn [] [{:kind :ticket :actions {:edit {}} :create-action-names [:create]}
                   {:kind :invoice :actions {:pay {}} :create-action-names [:create]}])
    :read (fn [kind id] (when (and (= :member kind) (= (:id member) id)) member))
    :find (fn [kind q _]
            (case kind
              :domain [{:id "factory" :data {:owner "colton"}}]
              :grant (when (and scope (= (:id p) (:audience q)))
                       [{:id "g-own" :state :accepted :data {:scope scope}}])
              nil))}))

(deftest a-person-with-no-grant-serves-what-their-role-sees
  (let [x (op/expand served)
        [_ within] (get-in x [:actions :approve :guards])
        judge (fn [scope ctx]
                ((:check within) {:id "s1" :state :proposed
                                  :data {:name "laptop" :serve true :serve_scope scope
                                         :created_by (str (get-in ctx [:principal :id]))}}
                 {} ctx))
        sam {:id "sam" :type :human :display "Sam"}
        own-tickets [{:kind "ticket" :filter {:filed_by "sam"}}]
        invoices [{:kind "invoice" :actions ["pay"]}]]
    (testing "the owner, who holds no grant, serves what the owner role sees (R-10.8)"
      (is (t/allow? (judge [{:kind "ticket" :actions ["edit"]}]
                           (by-role colton {:id "colton" :data {:roles []}})))))
    (testing "a member whose role sees only tickets serves those, and no invoice"
      (let [ctx (by-role sam {:id "sam" :data {:roles ["requester"]}})]
        (is (t/allow? (judge own-tickets ctx)))
        (let [v (judge (into own-tickets invoices) ctx)]
          (is (t/deny? v))
          (is (= ["invoice"] (get-in v [:evidence :beyond]))))))
    (testing "a requester with a grant for ticket is bounded by the two together"
      (let [v (judge (into [{:kind "ticket" :actions ["read"]}] invoices)
                     (by-role sam {:id "sam" :data {:roles ["requester"]}} tickets))]
        (is (t/deny? v))
        (is (= ["invoice"] (get-in v [:evidence :beyond])))))
    (testing "a grant narrower than the owner's roles never caps the owner (R-10.8)"
      (is (t/allow? (judge invoices (by-role colton {:id "colton" :data {:roles []}} tickets)))))
    (testing "the owner's roles reach every power, held grant or none"
      (is (t/allow? (judge [{:kind "messages.read" :actions ["read"]}]
                           (by-role colton {:id "colton" :data {:roles []}} tickets))))
      (is (t/allow? (judge [{:kind "messages.read"}]
                           (by-role colton {:id "colton" :data {:roles []}})))))
    (testing "a member who is no manager serves no power their grants do not hold"
      (let [v (judge [{:kind "messages.read" :actions ["read"]}]
                     (by-role sam {:id "sam" :data {:roles ["requester"]}} tickets))]
        (is (t/deny? v))
        (is (= ["messages.read"] (get-in v [:evidence :beyond])))))
    (testing "a principal that is not a person, with no grant, is refused as before"
      (is (t/deny? (judge [{:kind "ticket" :actions ["edit"]}]
                          (by-role an-agent {:id "seat:mayor" :data {:roles []}})))))))

(deftest restate-widens-to-proposed-and-narrows-at-once
  (let [x (op/expand served)
        restate (get-in x [:actions :restate :handler])
        moves (atom [])
        ctx {:principal colton
             :create (fn [_ _] (swap! moves conj :create) {:row {:id "g2"}})
             :invoke (fn [_ id action _ _] (swap! moves conj [action id]) nil)
             :read (fn [_ id] (when (= "g1" id) {:id "g1" :state :accepted :data {:scope tickets}}))}
        live {:id "s1" :state :live
              :data {:name "laptop" :serve true :serve_grant "g1" :serve_scope tickets}}]
    (testing "a wider scope moves to proposed and writes what is new to widened_by (R-1.18)"
      (let [r (restate live {:serve_scope (conj tickets {:kind "member" :actions ["read"]})} ctx)]
        (is (= :proposed (:state r)))
        (is (= ["member"] (mapv :kind (get-in r [:data :widened_by]))))
        (is (= "g1" (get-in r [:data :serve_grant])))
        (is (empty? @moves))))
    (testing "a narrower scope applies at once and narrows the grant"
      (let [r (restate live {:serve_scope [{:kind "ticket" :actions ["read"]}]} ctx)]
        (is (= :live (:state r)))
        (is (= "g2" (get-in r [:data :serve_grant])))
        (is (= [:create [:accept "g2"] [:revoke "g1"]] @moves))))
    (testing "the same scope keeps the grant the row wears"
      (reset! moves [])
      (let [r (restate live {:serve_scope tickets} ctx)]
        (is (= :live (:state r)))
        (is (= "g1" (get-in r [:data :serve_grant])))
        (is (empty? @moves))))
    (testing "a proposed row restated within the grant it wears is live again with it (R-1.18p)"
      (reset! moves [])
      (let [waits (-> (assoc live :state :proposed)
                      (assoc-in [:data :widened_by] [{:kind "member" :actions ["read"]}]))
            r (restate waits {:serve_scope tickets} ctx)]
        (is (= :live (:state r)))
        (is (= "g1" (get-in r [:data :serve_grant])))
        (is (nil? (get-in r [:data :widened_by])))
        (is (empty? @moves))))
    (testing "serve turned on from off is wider; turned off revokes the grant"
      (reset! moves [])
      (let [off (assoc live :data {:name "laptop" :serve false})
            r (restate off {:serve true :serve_scope tickets} ctx)]
        (is (= :proposed (:state r)))
        (is (= tickets (get-in r [:data :widened_by]))))
      (let [r (restate live {:serve false} ctx)]
        (is (= :live (:state r)))
        (is (nil? (get-in r [:data :serve_grant])))
        (is (= [[:revoke "g1"]] @moves))))))

(deftest stale-caller-still-refuses-a-peer
  (is (not (mirror/stale-caller? {:principal a-peer})))
  (is (mirror/stale-caller? {:principal (integrations/principal {:id "i1"})})))
