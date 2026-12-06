(ns waymark10.peering-refs-test
  "Refs between engines (docs/spec-peering.md § 14.2, piece 9a): a local
  row names a row of a peer, `laptop~ticket:<id>`. Two engines in one
  JVM, paired direct as peering_seat_wakes_test pairs them, the laptop
  publishing `ticket`. The wall reads the ref through the link as the
  caller (R-14.14, R-14.15); a field that declares `:ref-on-unknown
  :warn` warns while the peer is away, and each other refuses with the
  retry sentence (R-14.16)."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.ref-wall :as ref-wall]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.invoke.adopt :as adopt]
            [waymark10.server.invoke.reads :as reads]
            [waymark10.server.invoke.rows :as rows]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.refs :as refs]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private engine-actor
  (t/principal {:id "waymark10-test-engine" :type :system :display "Engine"}))

(def ^:private scope [{:kind "ticket" :actions ["close"]}])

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

(def ^:private errand
  (r/resource
   {:kind :errand
    :plural "errands"
    :states [:open :done]
    :initial :open
    :terminal #{:done}
    :summary "{data.title} · {state}"
    :schema [:map
             [:title [:string {:min 1 :max 60}]]
             [:waits_on {:optional true :kind :ticket :ref-on-unknown :warn}
              [:vector {:max 10} :waymark/ref]]
             [:after {:optional true :kind :ticket} :waymark/ref]]
    :actions
    {:finish {:from #{:open} :to :done
              :safety {:idempotent true :reversible false :confirm false
                       :one-way "Finishing is acknowledged."}
              :display {:label "Finish" :order 1 :description "Finish this job"}}
     :finish_after {:from #{:open} :to :done
                    :input [:map [:after {:kind :ticket} :waymark/ref]]
                    :safety {:idempotent true :reversible false :confirm false
                             :one-way "Finishing is acknowledged."}
                    :display {:label "Finish after" :order 2
                              :description "Finish this job after a ticket"}}}}))

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 8800 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket errand]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired
  "The hosted engine with peer `laptop`, direct, which Colton owns and to
  which the laptop serves and publishes `ticket`; one laptop ticket."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false :url laptop-url}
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
    {:hosted hosted :laptop laptop :tid (str (:id tk))}))

(defn- job! [eng p inp & [opts]]
  (inv/create! eng :errand (merge {:title "Wait"} inp) (merge {:principal p} opts)))

(defn- refusal
  "What `f` was refused with, as text; nil when it was not."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (pr-str (ex-message e) (ex-data e)))))

(defn- away [& _] {:status 503 :headers {} :body ""})

(deftest a-remote-ref-is-read-apart-from-a-local-id
  (is (= {:peer "laptop" :kind "ticket" :id "7d1e" :full "laptop~ticket"}
         (ref-wall/remote-ref "laptop~ticket:7d1e")))
  (is (nil? (ref-wall/remote-ref "01HZQ7Y7F2R3W4V5X6Y7Z8A9B1")))
  (is (nil? (ref-wall/remote-ref "laptop~ticket"))))

(deftest ref-state-answers-known-gone-and-unknown
  (let [{:keys [hosted laptop tid]} (paired)
        ref (str "laptop~ticket:" tid)]
    (is (= {:ref :known :peer "laptop" :state "open"}
           (select-keys (refs/ref-state hosted {:principal colton} ref) [:ref :peer :state])))
    (testing "a row the other engine does not hold"
      (is (= :gone (:ref (refs/ref-state hosted {:principal colton} "laptop~ticket:no-such-row")))))
    (testing "a caller the owner rule does not admit"
      (is (= :gone (:ref (refs/ref-state hosted {:principal sam} ref)))))
    (testing "a peer that does not stand"
      (is (= :gone (:ref (refs/ref-state hosted {:principal colton} (str "desk~ticket:" tid))))))
    (testing "the peer away"
      (with-redefs [peer-calls/forward! away]
        (is (= {:ref :unknown :peer "laptop"} (refs/ref-state hosted {:principal colton} ref)))))
    (testing "the engine's own read, after the remote row moved"
      (inv/invoke! laptop :ticket tid :close nil {:principal colton})
      (is (= "closed" (:state (refs/ref-state hosted nil ref)))))
    (is (nil? (refs/ref-state hosted nil tid)) "a local id names no peer")))

(deftest a-local-row-names-a-remote-row-the-caller-sees
  (let [{:keys [hosted tid]} (paired)
        ref (str "laptop~ticket:" tid)]
    (testing "a remote row that stands"
      (is (= [ref] (get-in (job! hosted colton {:waits_on [ref] :after ref}) [:row :data :waits_on]))))
    (testing "a remote row that is gone"
      (is (re-find #"waits_on\[0\] names no laptop~ticket.*is gone from laptop"
                   (str (refusal #(job! hosted colton {:waits_on ["laptop~ticket:no-such-row"]}))))))
    (testing "a caller who does not see the kind"
      (is (re-find #"is gone from laptop" (str (refusal #(job! hosted sam {:after ref}))))))
    (testing "a local ref resolves as before"
      (let [local (str (:id (:row (inv/create! hosted :ticket {:title "Here"} {:principal colton}))))]
        (is (some? (:row (job! hosted colton {:waits_on [local ref]}))))
        (is (re-find #"after names no ticket: .{0,4}nope.{0,4} is not a row this house holds"
                     (str (refusal #(job! hosted colton {:after "nope"})))))))))

(deftest while-the-peer-is-away-a-warning-ref-warns-and-each-other-refuses
  (let [{:keys [hosted tid]} (paired)
        ref (str "laptop~ticket:" tid)
        ack {:acknowledged #{:names-a-row-that-stands}}]
    (with-redefs [peer-calls/forward! away]
      (testing "`:ref-on-unknown :warn` warns, and the warning acknowledged lets it go on"
        (is (re-find #"Try again when laptop is connected\."
                     (str (refusal #(job! hosted colton {:waits_on [ref]})))))
        (is (= [ref] (get-in (job! hosted colton {:waits_on [ref]} ack) [:row :data :waits_on]))))
      (testing "a ref field that declares nothing refuses, acknowledged or not"
        (is (re-find #"Try again when laptop is connected\."
                     (str (refusal #(job! hosted colton {:after ref} ack)))))))))

;; ── a write inside another write (R-14.15) ─────────────────────────────

(defn- counting-reads
  "[what `f` answered or was refused with, each remote ref read it made
  as true when the read ran inside a transaction]."
  [f]
  (let [orig @ref-wall/reader
        seen (atom [])]
    (reset! ref-wall/reader (fn [& args]
                              (swap! seen conj (boolean store/*in-tx*))
                              (apply orig args)))
    (try [(try (f) (catch clojure.lang.ExceptionInfo e e)) @seen]
         (finally (reset! ref-wall/reader orig)))))

(defn- stored [eng kind id]
  (store/with-tx (:storage eng) (fn [tx] (store/load-row (:storage eng) tx kind id {}))))

(defn- errands [eng]
  (count (store/with-tx (:storage eng)
           (fn [tx] (store/query-rows (:storage eng) tx :errand {} {:limit 100})))))

(defn- refused-unread?
  "Was `x` a refusal, not a 500, with the sentence of a ref not read?"
  [x]
  (and (instance? clojure.lang.ExceptionInfo x)
       (< (long (:status (ex-data x) 500)) 500)
       (some? (re-find #"after names .*laptop~ticket:.*this door cannot judge a ref to a row of a peer"
                       (pr-str (ex-message x) (ex-data x))))))

(deftest a-write-inside-a-callers-transaction-refuses-a-ref-it-did-not-read
  (let [{:keys [hosted tid]} (paired)
        ref (str "laptop~ticket:" tid)
        opts {:principal engine-actor :sink (atom [])}
        eid (str (get-in (job! hosted colton {}) [:row :id]))
        in-tx (fn [f] #(store/with-tx (:storage hosted) f))]
    (testing "create-in! refuses with the sentence, and nothing is written"
      (let [n (errands hosted)
            [x reads] (counting-reads
                       (in-tx #(inv/create-in! hosted % :errand {:title "In" :after ref} opts)))]
        (is (refused-unread? x) (pr-str x))
        (is (= [] reads))
        (is (= n (errands hosted)))))
    (testing "invoke-in! refuses with the sentence, and nothing is written"
      (let [before (stored hosted :errand eid)
            [x reads] (counting-reads
                       (in-tx #(inv/invoke-in! hosted % :errand eid :finish_after {:after ref} opts)))]
        (is (refused-unread? x) (pr-str x))
        (is (= [] reads))
        (is (= before (stored hosted :errand eid)))))))

(deftest a-rehearsal-inside-a-write-judges-the-refs-the-outer-write-read
  (let [{:keys [hosted tid]} (paired)
        body {:title "Later" :after (str "laptop~ticket:" tid)}
        rehearse (fn [tx]
                   ((:rehearse (#'inv/make-ctx hosted tx :invoke colton)) :errand nil nil body))]
    (testing "a ref the outer input holds is read before its transaction, and stands"
      (let [[x reads] (counting-reads
                       #(reads/reading-refs hosted :errand {:principal colton} nil {:target body}
                                            (fn [] (store/with-tx (:storage hosted) rehearse))))]
        (is (true? (:valid? x)) (pr-str x))
        (is (= [false] reads) "one read, before the transaction opened")))
    (testing "a ref the outer write did not read refuses with the sentence"
      (let [[x reads] (counting-reads #(store/with-tx (:storage hosted) rehearse))]
        (is (refused-unread? x) (pr-str x))
        (is (= [] reads))))))

(deftest a-mint-and-an-adopt-judge-no-ref-and-read-none
  (let [{:keys [hosted tid]} (paired)
        ref (str "laptop~ticket:" tid)
        eid (str (get-in (job! hosted colton {:after ref}) [:row :id]))]
    (with-redefs [peer-calls/forward! away]
      (testing "create-mints! runs no create guard: the row is minted, and nothing is read"
        (let [n (errands hosted)
              [x reads] (counting-reads
                         #(inv/create-mints! hosted :errand [{:title "Minted" :after ref}]
                                             {:principal engine-actor}))]
          (is (= 1 x) (pr-str x))
          (is (= [] reads))
          (is (= (inc n) (errands hosted)))))
      (testing "adopt! runs no guard: the row that holds the ref is restamped, and nothing is read"
        (let [[x reads] (counting-reads
                         #(adopt/adopt! hosted (rows/rdef-of hosted :errand) :errand eid
                                        {:principal colton}))]
          (is (map? x) (pr-str x))
          (is (= [] reads)))))))
