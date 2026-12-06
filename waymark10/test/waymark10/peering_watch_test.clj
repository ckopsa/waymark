(ns waymark10.peering-watch-test
  "A watch whose cue is a stored query on a remote kind
  (docs/spec-peering.md R-14.24, R-14.29). A cue on `laptop~ticket`
  shows the laptop's matching rows while the peer answers, shows the
  peer away while it is away beside the member's other watches, and a
  member who does not own the peer cannot name its kind in a cue. The
  mayor's cue is judged for the member the watch is for, and a seat's
  sitter uses the peer its seat's owner may use. Two
  engines in one JVM, in poll mode and in direct mode, paired as
  peering_mcp_test pairs them."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.watches :as watches]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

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
  (let [url (str "http://localhost:" (+ 7950 (swap! counter inc)))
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
     :lid lid :tid (str (:id tk))
     :named (grant! hosted colton [{:kind "laptop~ticket" :actions []}
                                   {:kind "ticket" :actions []}])}))

(defn- forwarded
  "Run `f`; in poll mode the laptop polls one time when the call was
  forwarded."
  [{:keys [laptop lid direct?]} f]
  (let [answer (future (f))]
    (or (deref answer 500 nil)
        (do (when-not direct? (remote/poll-once! laptop lid 5))
            (deref answer 10000 nil)))))

(defn- watch!
  "`p`'s held watch on `hosted` with the one cue `cue`, made as a person
  who reads by role; the answer of the create, the row or the refusal."
  [hosted p cue]
  (try (inv/create! hosted :watch {:name (str (:kind cue)) :cues [cue]} {:principal p})
       (catch Exception e {:refused (ex-message e)})))

(defn- held [{:keys [hosted named] :as m}]
  (forwarded m #(watches/held-read hosted (grants/visibility hosted named colton) colton)))

(defn- check-watch [m]
  (let [{:keys [hosted tid]} m
        mine (inv/create! hosted :ticket {:title "Here"} {:principal colton})
        local (watch! hosted colton {:kind "ticket" :actions [] :states ["open"]})
        laptop (watch! hosted colton {:kind "laptop~ticket" :actions [] :states ["open"]})]
    (is (some? (:row local)) (pr-str local))
    (is (some? (:row laptop)) (pr-str laptop))
    (testing "while the peer answers, the cue shows the laptop's open tickets"
      (let [doc (held m)
            remote-rows (filter #(= "laptop~ticket" (:kind %)) (:rows doc))]
        (is (= [tid] (mapv :id remote-rows)) (pr-str doc))
        (is (= "laptop" (:peer (first remote-rows))))
        (is (= "open" (:state (first remote-rows))))
        (is (some #(= (str (get-in mine [:row :id])) (:id %)) (:rows doc)))))
    (testing "while the peer is away, the cue says so and the other watch still shows"
      (with-redefs [peer-calls/forward!
                    (fn [& _]
                      {:status 503
                       :body (wire/write-json {:type "https://waymark.dev/problems/peer-away"
                                               :title "The peer is away"})})]
        (let [doc (held m)
              remote-rows (filter #(= "laptop~ticket" (:kind %)) (:rows doc))]
          (is (= 1 (count remote-rows)) (pr-str doc))
          (is (= "away" (:state (first remote-rows))))
          (is (true? (:away (first remote-rows))))
          (is (not-any? #(= tid (:id %)) (:rows doc)))
          (is (some #(= (str (get-in mine [:row :id])) (:id %)) (:rows doc))))))
    (testing "a member who does not own the peer cannot name its kind in a cue"
      (let [out (watch! hosted sam {:kind "laptop~ticket" :actions [] :states ["open"]})]
        (is (nil? (:row out)) (pr-str out))))))

(deftest a-remote-cue-runs-its-stored-query-in-poll-mode
  (check-watch (paired false)))

(deftest a-remote-cue-runs-its-stored-query-in-direct-mode
  (check-watch (paired true)))

(defn- seat!
  "A seat named `name'` on `eng`, opened by Colton, who owns it."
  [eng name']
  (:row (inv/create! eng :seat {:name name'
                                :charter "Keep the house's watches."
                                :scope [{:kind "model" :actions ["retire"]}]
                                :standing_ttl_seconds 604800
                                :cadence_seconds 3600
                                :budget_usd_per_week 5M
                                :sitting_budget_tokens 60000}
                     {:principal colton})))

(defn- sitter [seat]
  (t/principal {:id (str "seat:" (:id seat)) :type :agent :display (get-in seat [:data :name])}))

(defn- watch-for!
  "`p`'s watch on `hosted` for member `for'` with the one cue `cue`; the
  answer of the create, the row or the refusal."
  [hosted p for' cue]
  (try (inv/create! hosted :watch {:name (str (:kind cue)) :for for' :cues [cue]} {:principal p})
       (catch Exception e {:refused (ex-message e)})))

(deftest a-remote-cue-is-judged-for-its-member-and-a-seat-by-its-owner
  (let [{:keys [hosted]} (paired true)
        cue {:kind "laptop~ticket" :actions [] :states ["open"]}
        mayor (sitter (seat! hosted "mayor"))
        builder (sitter (seat! hosted "builder"))]
    (testing "the mayor's remote cue for a member who may use the peer is written"
      (let [out (watch-for! hosted mayor "colton" cue)]
        (is (some? (:row out)) (pr-str out))))
    (testing "the mayor's remote cue for a member who cannot use the peer is refused"
      (let [out (watch-for! hosted mayor "sam" cue)]
        (is (nil? (:row out)) (pr-str out))
        (is (some? (:refused out)) (pr-str out))))
    (testing "a sitter of a seat the peer's owner holds may write one"
      (let [out (watch! hosted builder cue)]
        (is (some? (:row out)) (pr-str out))))))
