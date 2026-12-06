(ns waymark10.peering-narrowings-test
  "The narrowings (docs/spec-peering.md R-14.30 to R-14.34, piece 12): two
  engines in one JVM, paired as peer_calls_test pairs them. The laptop
  serves its tickets; a person there narrows what one caller of the
  hosted engine sees, and the laptop judges that caller's calls under the
  serve grant narrowed by it."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]))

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
  (let [url (str "http://localhost:" (+ 7600 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- serving
  "The laptop serving `ticket` to the hosted engine under `scope`, with
  one open and one closed ticket → {:laptop :lid :open :closed}."
  ([] (serving scope))
  ([scope]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false} {:principal colton}))
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        new! #(str (:id (:row (inv/create! laptop :ticket {:title %} {:principal colton}))))
        open (new! "Fix the gate")
        closed (new! "Mend the fence")]
    (inv/invoke! laptop :ticket closed :close {} {:principal colton})
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    {:laptop laptop :lid lid :open open :closed closed})))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- status [laptop lid tid caller]
  (:status (peer-calls/serve! laptop lid {:method "GET"
                                          :path (str "/api/tickets/" tid)
                                          :caller caller})))

(deftest a-narrowing-on-one-caller-hides-rows-from-that-caller-only
  (let [{:keys [laptop lid open closed]} (serving)]
    (inv/invoke! laptop :peer lid :restate
                 {:narrowings [{:caller "ana"
                                :scope [{:kind "ticket" :actions [] :filter {:state "closed"}}]}]}
                 {:principal colton})
    (testing "a change of narrowings leaves the row live (R-14.31)"
      (is (= "live" (some-> (:state (peers/peer-row laptop lid)) name))))
    (testing "the caller it names sees only what it admits (R-14.32)"
      (is (= 200 (status laptop lid closed {:principal "ana"})))
      (is (= 404 (status laptop lid open {:principal "ana"}))))
    (testing "a caller acting for the one it names is narrowed too"
      (is (= 404 (status laptop lid open {:principal "agent-x" :acts_for "ana"}))))
    (testing "another caller, and a call that names none, get the serve grant whole"
      (is (= 200 (status laptop lid open {:principal "ben"})))
      (is (= 200 (status laptop lid open nil))))))

(deftest a-narrowing-under-a-star-serve-scope-is-accepted
  (let [{:keys [laptop lid open closed]} (serving [{:kind "*" :actions []}])]
    (inv/invoke! laptop :peer lid :restate
                 {:narrowings [{:caller "ana"
                                :scope [{:kind "ticket" :actions [] :filter {:state "closed"}}]}]}
                 {:principal colton})
    (is (= 1 (count (get-in (peers/peer-row laptop lid) [:data :narrowings]))))
    (testing "the caller it names sees only what it admits under the `*`"
      (is (= 200 (status laptop lid closed {:principal "ana"})))
      (is (= 404 (status laptop lid open {:principal "ana"}))))
    (testing "another caller gets the serve grant whole"
      (is (= 200 (status laptop lid open {:principal "ben"}))))))

(deftest a-narrowing-wider-than-serve-scope-is-refused
  (let [{:keys [laptop lid]} (serving)
        r (refusal #(inv/invoke! laptop :peer lid :restate
                                 {:narrowings [{:caller "ana"
                                                :scope [{:kind "member" :actions ["read"]}]}]}
                                 {:principal colton}))]
    (is (= "narrowings-within-serve-scope" (some-> (:guard r) name)) (pr-str r))
    (is (nil? (get-in (peers/peer-row laptop lid) [:data :narrowings])))
    (testing "a serve_scope narrowed under a narrowing is refused as well"
      (inv/invoke! laptop :peer lid :restate
                   {:narrowings [{:caller "ana" :scope [{:kind "ticket" :actions []}]}]}
                   {:principal colton})
      (is (= "narrowings-within-serve-scope"
             (some-> (:guard (refusal #(inv/invoke! laptop :peer lid :restate {:serve_scope []}
                                                     {:principal colton})))
                     name))))))
