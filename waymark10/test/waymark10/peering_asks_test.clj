(ns waymark10.peering-asks-test
  "A peer cannot file an ask that widens its own serve grant
  (docs/spec-peering.md R-1.18, R-1.25): two engines in one JVM, paired
  as peering_narrowings_test pairs them. The laptop serves its tickets
  to the hosted engine; the peer's asks there are refused, and so is a
  serve_scope that gives it approval_request create."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private delegate
  (assoc (t/principal {:id "colton-claude" :type :agent :display "Claude for Colton"})
         :acts-for "colton"))

(def ^:private scope [{:kind "ticket" :actions []}])

(def ^:private an-ask [{:kind "approval_request" :actions ["create"]}])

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
  (let [url (str "http://localhost:" (+ 7700 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (or (ex-data e) {:message (ex-message e)}))))

(defn- pairing
  "A laptop, and the input of a peer create there that pairs it with a
  fresh hosted engine and serves `serve-scope` → {:laptop :input}."
  [serve-scope]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (inv/create! hosted :peer {:name "laptop" :mount true :serve false} {:principal colton})]
    (holding! laptop colton [{:kind "ticket" :actions []} {:kind "approval_request" :actions ["create"]}])
    {:laptop laptop
     :input {:name "hosted" :url hosted-url
             :pairing_code (get-in h [:answer :pairing_code])
             :mount false :serve true :serve_scope serve-scope}}))

(defn- serving
  "The laptop serving `ticket` to the hosted engine → {:laptop :lid}."
  []
  (let [{:keys [laptop input]} (pairing scope)
        lid (str (:id (:row (inv/create! laptop :peer input {:principal colton}))))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    {:laptop laptop :lid lid}))

(defn- asks [eng]
  (store/with-tx (:storage eng)
    (fn [tx] (store/query-rows (:storage eng) tx :approval_request {} {:limit 10}))))

(deftest a-peer-files-no-ask
  (let [{:keys [laptop lid]} (serving)
        peer (t/principal {:id (str "peer:" lid) :type :agent :display "hosted"})
        serve-grant (get-in (peers/peer-row laptop lid) [:data :serve_grant])
        ask! (fn [inp] (inv/create! laptop :approval_request
                                    (merge {:task "Close the laptop's tickets."
                                            :scope [{:kind "ticket" :actions ["close"]}]}
                                           inp)
                                    {:principal peer}))]
    (is (some? serve-grant))
    (testing "an ask that names its serve grant is refused (R-1.25)"
      (let [r (refusal #(ask! {:grant_id serve-grant}))]
        (is (= "a-peer-asks-for-nothing" (some-> (:guard r) name)) (pr-str r))))
    (testing "an ask that names no grant is refused, and mints none"
      (let [r (refusal #(ask! {}))]
        (is (= "a-peer-asks-for-nothing" (some-> (:guard r) name)) (pr-str r))))
    (testing "no row is made"
      (is (empty? (asks laptop))))))

(deftest a-serve-scope-that-gives-an-ask-is-refused
  (testing "at the create of the peer"
    (let [{:keys [laptop input]} (pairing (into scope an-ask))
          r (refusal #(inv/create! laptop :peer input {:principal colton}))]
      (is (= "a-serve-scope-gives-no-ask" (some-> (:guard r) name)) (pr-str r))))
  (testing "at the restate of the peer"
    (let [{:keys [laptop lid]} (serving)
          r (refusal #(inv/invoke! laptop :peer lid :restate
                                   {:serve_scope (into scope an-ask)}
                                   {:principal colton}))]
      (is (= "a-serve-scope-gives-no-ask" (some-> (:guard r) name)) (pr-str r))
      (is (= scope (get-in (peers/peer-row laptop lid) [:data :serve_scope]))))))

(def ^:private every-kind-acting [{:kind "*" :actions ["create"]}])

(deftest a-star-entry-that-acts-is-refused
  (testing "at the create of the peer"
    (let [{:keys [laptop input]} (pairing every-kind-acting)
          r (refusal #(inv/create! laptop :peer input {:principal colton}))]
      (is (= "a-star-entry-reads-only" (some-> (:guard r) name)) (pr-str r))))
  (testing "at the restate of the peer"
    (let [{:keys [laptop lid]} (serving)
          r (refusal #(inv/invoke! laptop :peer lid :restate
                                   {:serve_scope every-kind-acting}
                                   {:principal colton}))]
      (is (= "a-star-entry-reads-only" (some-> (:guard r) name)) (pr-str r))
      (is (= scope (get-in (peers/peer-row laptop lid) [:data :serve_scope]))))))

(deftest a-star-entry-with-no-actions-reads-only
  (let [{:keys [laptop input]} (pairing [{:kind "*" :actions []}])
        _ (holding! laptop colton [{:kind "*" :actions []}])
        lid (str (:id (:row (inv/create! laptop :peer input {:principal colton}))))
        _ (inv/invoke! laptop :peer lid :approve {} {:principal colton})
        gid (get-in (peers/peer-row laptop lid) [:data :serve_grant])
        st (:storage laptop)
        g (store/with-tx st (fn [tx] (store/load-row st tx :grant (str gid) {})))]
    (is (some? gid))
    (is (seq (get-in g [:data :scope])))
    (is (every? (comp empty? :actions) (get-in g [:data :scope])))))

(deftest a-star-entry-made-before-says-it-reads-only-at-start
  (let [migrate @#'peers/migrate-data
        d (migrate {:serve_scope every-kind-acting :pairing_code "x"})]
    (is (string? (:refused d)))
    (is (not (contains? d :pairing_code)))
    (is (= d (migrate d)))
    (is (string? (:refused (migrate {:serve_scope scope
                                     :narrowings [{:caller "c" :scope every-kind-acting}]}))))
    (is (nil? (:refused (migrate {:serve_scope [{:kind "*" :actions []}]}))))))

(deftest an-agent-of-a-member-still-files-an-anchored-ask
  (let [{laptop :eng} (engine-at)
        gid (holding! laptop delegate [{:kind "ticket" :actions []}])
        ask! (fn [inp] (:row (inv/create! laptop :approval_request
                                          (merge {:task "Close the tickets."
                                                  :scope [{:kind "ticket" :actions ["close"]}]}
                                                 inp)
                                          {:principal delegate})))]
    (testing "naming its grant"
      (is (= gid (str (get-in (ask! {:grant_id gid}) [:data :grant_id])))))
    (testing "naming none, anchored to its one live grant"
      (is (= gid (str (get-in (ask! {}) [:data :grant_id])))))))

(def ^:private integration
  (t/principal {:id "integration:mail" :type :agent :display "Mail"}))

(deftest an-integration-files-an-ask-for-its-own-grant
  ;; R-1.25: a-peer-asks-for-nothing reads only `peer:` on purpose; an
  ;; integration keeps the ask door, and a person decides each ask
  (let [{laptop :eng} (engine-at)
        gid (holding! laptop integration [{:kind "ticket" :actions []}])
        row (:row (inv/create! laptop :approval_request
                               {:task "Close the tickets."
                                :scope [{:kind "ticket" :actions ["close"]}]
                                :grant_id gid}
                               {:principal integration}))]
    (testing "the ask is accepted, anchored to its own grant"
      (is (= gid (str (get-in row [:data :grant_id])))))
    (testing "and it waits for a person"
      (is (= "offered" (some-> (:state row) name))))))
