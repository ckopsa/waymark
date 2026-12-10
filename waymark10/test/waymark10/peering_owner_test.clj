(ns waymark10.peering-owner-test
  "Piece 5b of docs/spec-peering.md: a grant names a remote kind (§ 8),
  and only the owner of a peer and those who act for the owner see its
  kinds (R-10.6). The laptop publishes `ticket` to the hosted engine,
  whose peer `laptop` Colton owns."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private delegate
  (assoc (t/principal {:id "colton-claude" :type :agent :display "Claude for Colton"})
         :acts-for "colton"))

(def ^:private remote-ticket "laptop~ticket")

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
  (let [url (str "http://localhost:" (+ 7600 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`; its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- published-pair
  "The hosted engine with a peer `laptop` Colton owns, to which the
  laptop has published `ticket`."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                             {:principal colton}))
        scope [{:kind "ticket" :actions []}]
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    hosted))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (or (ex-data e) {:message (ex-message e)}))))

(defn- discovered [eng p gid]
  (some-> ((engine/handler eng) {:request-method :get
                                 :uri "/api/.well-known/waymark"
                                 :headers (cond-> {"x-waymark-principal" (:id p)}
                                            gid (assoc "x-waymark-grant" gid))})
          :body wire/read-json :kinds set))

(defn- sees? [eng p gid]
  (let [vis (when gid (grants/visibility eng gid p))]
    (owner/sees? (owner/finder eng) (owner/caller-of eng p vis) vis remote-ticket)))

(deftest a-grant-names-a-remote-kind-a-peer-publishes
  (let [hosted (published-pair)]
    (testing "laptop~ticket is real while the live peer laptop publishes it (R-8.1)"
      (is (some? (grant! hosted colton [{:kind remote-ticket :actions ["close"]}]))))
    (testing "a remote kind no peer publishes is refused"
      (is (some? (refusal #(grant! hosted colton [{:kind "laptop~widget" :actions []}]))))
      (is (some? (refusal #(grant! hosted colton [{:kind "desk~ticket" :actions []}])))))
    (testing "an action the peer does not publish is refused"
      (is (some? (refusal #(grant! hosted colton [{:kind remote-ticket :actions ["reopen"]}])))))
    (testing "an entry that narrows a remote kind is refused with R-8.2's sentence"
      (doseq [narrow [{:ids ["t-1"]}
                      {:filter {:state "open"}}
                      {:fields {:mode "allow" :names ["title"]}}
                      {:in_domain "work"}]]
        (let [r (refusal #(grant! hosted colton [(merge {:kind remote-ticket :actions []} narrow)]))]
          (is (some? r) (pr-str narrow))
          (is (str/includes? (pr-str r) "Narrow a remote kind on the remote engine")
              (pr-str r)))))))

(deftest only-the-owner-with-the-scope-sees-the-kind
  (let [hosted (published-pair)
        named (grant! hosted colton [{:kind remote-ticket :actions []}])
        local (grant! hosted colton [{:kind "ticket" :actions []}])
        every (grant! hosted colton [{:kind "*" :actions []}])]
    (testing "the owner, with the scope, sees it in discovery and in the function"
      (is (contains? (discovered hosted colton named) remote-ticket))
      (is (true? (sees? hosted colton named))))
    (testing "the owner without the scope does not"
      (is (not (contains? (discovered hosted colton local) remote-ticket)))
      (is (false? (sees? hosted colton local))))
    (testing "the kind * reads local kinds only (R-8.3)"
      (is (contains? (discovered hosted colton every) "ticket"))
      (is (not (contains? (discovered hosted colton every) remote-ticket)))
      (is (false? (sees? hosted colton every))))
    (testing "a second member with the same scope words does not see it"
      (let [sams (grant! hosted sam [{:kind remote-ticket :actions []}])]
        (is (not (contains? (discovered hosted sam sams) remote-ticket)))
        (is (false? (sees? hosted sam sams)))
        (is (not (contains? (discovered hosted sam nil) remote-ticket)))))
    (testing "a delegate that acts for the owner sees it when its grant names it"
      (let [g (grant! hosted delegate [{:kind remote-ticket :actions []}])]
        (is (true? (sees? hosted delegate g)))))))

(deftest the-owner-rule
  (let [peer {:state :live :data {:name "laptop" :owner "colton" :audience "owner"}}
        sitter (t/principal {:id "seat-sitter" :type :agent})]
    (testing "the owner, and those who act for the owner"
      (is (true? (owner/admits? peer {:principal colton})))
      (is (true? (owner/admits? peer {:principal delegate})))
      (is (true? (owner/admits? peer {:principal sitter :seat-person "colton"})))
      (is (true? (owner/admits? peer {:principal sitter :seat-person (delay "colton")}))))
    (testing "nobody else"
      (is (false? (owner/admits? peer {:principal sam})))
      (is (false? (owner/admits? peer {:principal sitter})))
      (is (false? (owner/admits? peer {:principal sitter :seat-person "sam"})))
      (is (false? (owner/admits? (assoc-in peer [:data :owner] nil) {:principal colton}))))
    (testing "the audience engine admits each caller"
      (is (true? (owner/admits? (assoc-in peer [:data :audience] "engine") {:principal sam}))))))

(deftest a-retired-peer-gives-nothing-and-a-restored-one-gives-sight
  (let [hosted (published-pair)
        row (first ((owner/finder hosted) :peer {:name "laptop"} {:limit 1}))
        as (fn [state] (fn [_ _ _] [(assoc row :state state)]))
        colton {:principal colton}]
    (is (some? row))
    (testing "live, and away or paused, it gives sight (R-4.7)"
      (is (true? (owner/sees? (as :live) colton nil remote-ticket)))
      (is (true? (owner/sees? (as :paused) colton nil remote-ticket))))
    (testing "retired, its entries give nothing (R-8.4)"
      (is (false? (owner/sees? (as :retired) colton nil remote-ticket)))
      (is (nil? (owner/published (as :retired) remote-ticket))))
    (testing "restored and live again, they give sight again"
      (is (true? (owner/sees? (as :live) colton nil remote-ticket))))))

(deftest a-scope-is-judged-against-an-away-peers-last-surface
  ;; ticket ce40b7e3: a peer back in proposed while it is away still
  ;; holds the surface it last sent; the scope guards read that one
  (let [hosted (published-pair)
        row (first ((owner/finder hosted) :peer {:name "laptop"} {:limit 1}))
        as (fn [state] (fn [_ _ _] [(assoc row :state state)]))]
    (testing "proposed, it gives no sight but its last surface still names its kinds"
      (is (nil? (owner/published (as :proposed) remote-ticket)))
      (is (some? (owner/last-known (as :proposed) remote-ticket)))
      (is (contains? (owner/actions-of (constantly nil) (as :proposed) remote-ticket) "close")))
    (testing "a kind that surface lacks is still unknown"
      (is (nil? (owner/last-known (as :proposed) "laptop~widget"))))
    (testing "retired, its surface names nothing (R-8.4)"
      (is (nil? (owner/last-known (as :retired) remote-ticket))))))

(deftest a-seat-keeps-a-peer-kind-the-sweep-wrote-stale
  ;; ticket 47f784b7: the boot sweep ran while the peer was away and
  ;; wrote laptop~ticket into the seat's stale list. The entry stays in
  ;; the grant the seat wears, and gives sight when the peer is back.
  (let [hosted (published-pair)
        row (first ((owner/finder hosted) :peer {:name "laptop"} {:limit 1}))
        as (fn [state] (fn [_ _ _] [(assoc row :state state)]))
        entry {:kind remote-ticket :actions []}
        worn (grants/worn-scope [entry {:kind "ticket" :actions []}]
                                [entry {:kind "ticket" :actions []}])
        ;; the visibility a grant of `scope` resolves to, as `named?` reads it
        vis-of (fn [scope] {:surface (into {} (map (fn [e] [(:kind e) {:actions (set (:actions e))}])) scope)})]
    (testing "the stale list takes the local entry and leaves the remote one (R-8.4a)"
      (is (= [entry] worn)))
    (testing "while the peer is away it still stands, and the entry gives sight (R-4.7)"
      (is (true? (owner/sees? (as :live) {:principal colton} nil remote-ticket))))
    (testing "when the peer is back the grant gives sight with no restate"
      (is (true? (owner/sees? (owner/finder hosted) {:principal colton} (vis-of worn) remote-ticket))))
    (testing "retired, the entry stays and gives nothing (R-8.4)"
      (is (= [entry] (grants/worn-scope [entry] [entry])))
      (is (false? (owner/sees? (as :retired) {:principal colton} nil remote-ticket))))))

(deftest a-seat-keeps-a-peer-power-the-sweep-wrote-stale
  ;; ticket 47f784b7: the same rule for an entry on a `~` power
  (let [power {:kind "laptop~email.read" :actions []}
        local {:kind "ticket" :actions ["close"]}]
    (testing "a stale remote power stays; a stale local entry goes"
      (is (= [power] (grants/worn-scope [power local] [power local]))))
    (testing "with no stale list the scope is whole"
      (is (= [power local] (grants/worn-scope [power local] nil))))))

(deftest an-approval-cannot-go-past-the-serve-grant
  (let [hosted (published-pair)
        ask (fn [scope]
              (inv/create! hosted :approval_request
                           {:task "Read the laptop's tickets." :scope scope}
                           {:principal delegate}))]
    (testing "an ask can name a remote kind the peer serves (R-8.6)"
      (is (nil? (refusal #(ask [{:kind remote-ticket :actions ["close"]}])))))
    (testing "a kind past the serve grant is refused"
      (is (some? (refusal #(ask [{:kind "laptop~widget" :actions []}])))))
    (testing "an action past the serve grant is refused"
      (is (some? (refusal #(ask [{:kind remote-ticket :actions ["reopen"]}])))))))
