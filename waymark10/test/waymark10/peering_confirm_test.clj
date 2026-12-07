(ns waymark10.peering-confirm-test
  "docs/spec-peering.md R-5.5: the engine that owns a row checks the
  confirm sentence when a peer forwards a confirm row door (ticket
  5c0e7e65). Two engines in one JVM, paired as peering_mount_test pairs
  them: the laptop serves `ticket`, and the hosted engine mounts it as
  peer `laptop`. Every call goes over HTTP at the mount, in poll mode
  and in direct mode."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private sentence "The ticket is dropped for good.")

(def ^:private scope [{:kind "ticket" :actions ["drop"]}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :dropped]
    :initial :open
    :terminal #{:dropped}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:drop {:from #{:open} :to :dropped
            :safety {:idempotent true :reversible false :confirm true
                     :consequence sentence}
            :display {:label "Drop" :order 1}}}}))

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
  "The hosted engine with peer `laptop`, which serves and publishes
  `ticket` with its confirm door; direct when `direct?`."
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
    {:hosted hosted :laptop laptop :handler (engine/handler hosted) :direct? direct?
     :lid lid :tid (str (:id tk))
     :gid (grant! hosted colton [{:kind "laptop~ticket" :actions ["drop"]}])}))

(defn- drop-at-mount
  "POST the drop door of the laptop's ticket at the mount, with `query`
  and the `waymark-confirm` header `said` (none when nil). In poll mode
  the laptop polls one time when the call was forwarded."
  [{:keys [handler laptop lid direct? gid tid]} query said]
  (let [answer (future (handler {:request-method :post
                                 :uri (str "/api/-/via/laptop/tickets/" tid "/-/drop")
                                 :query-string query
                                 :headers (cond-> {"x-waymark-principal" (:id colton)
                                                   "x-waymark-grant" gid
                                                   "accept" "application/json"
                                                   "content-type" "application/json"}
                                            said (assoc "waymark-confirm" said))
                                 :body "{}"}))]
    (or (deref answer 500 nil)
        (do (when-not direct? (remote/poll-once! laptop lid 5))
            (deref answer 10000 nil)))))

(defn- body-of [answer]
  (some-> (:body answer) wire/read-json))

(defn- problem-type [answer]
  (some-> (body-of answer) :type (str/replace #".*/" "")))

(defn- state-of [eng tid]
  (some-> (store/with-tx (:storage eng) #(store/load-row (:storage eng) % :ticket tid {}))
          :state name))

(defn- check-refused [what answer {:keys [laptop tid]}]
  (testing what
    (is (= 409 (:status answer)) (pr-str answer))
    (is (= "confirm-required" (problem-type answer)) (pr-str answer))
    (is (= sentence (:consequence (body-of answer))) (pr-str answer))
    (is (= "waymark-confirm" (get-in (body-of answer) [:acknowledge :header])) (pr-str answer))
    (is (= "open" (state-of laptop tid)) "the row did not move")))

(defn- check-confirm [direct?]
  (testing "no header: refused with the sentence, and nothing is written"
    (let [m (paired direct?)]
      (check-refused "no header" (drop-at-mount m nil nil) m)))
  (testing "a wrong sentence: refused"
    (let [m (paired direct?)]
      (check-refused "wrong sentence" (drop-at-mount m nil "Drop it.") m)))
  (testing "a rehearsal with no header answers its verdict and writes nothing"
    (let [{:keys [laptop tid] :as m} (paired direct?)
          a (drop-at-mount m "dry_run=1" nil)]
      (is (= 200 (:status a)) (pr-str a))
      (is (= "open" (state-of laptop tid)))))
  (testing "the correct sentence: the door runs"
    (let [{:keys [laptop tid] :as m} (paired direct?)
          a (drop-at-mount m nil sentence)]
      (is (<= 200 (:status a) 299) (pr-str a))
      (is (= "dropped" (state-of laptop tid))))))

(deftest a-forwarded-confirm-door-owes-its-sentence-in-poll-mode
  (check-confirm false))

(deftest a-forwarded-confirm-door-owes-its-sentence-in-direct-mode
  (check-confirm true))

(deftest a-direct-call-to-a-local-confirm-door-answers-as-before
  (let [{laptop :eng} (engine-at)
        gid (grant! laptop colton scope)
        tid (str (:id (:row (inv/create! laptop :ticket {:title "Local"} {:principal colton}))))
        a ((engine/handler laptop) {:request-method :post
                                    :uri (str "/api/tickets/" tid "/-/drop")
                                    :headers {"x-waymark-principal" (:id colton)
                                              "x-waymark-grant" gid
                                              "accept" "application/json"
                                              "content-type" "application/json"}
                                    :body "{}"})]
    (is (<= 200 (:status a) 299) (pr-str a))
    (is (= "dropped" (state-of laptop tid)))))
