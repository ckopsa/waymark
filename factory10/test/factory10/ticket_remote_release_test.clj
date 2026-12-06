(ns factory10.ticket-remote-release-test
  "A local ticket released by a remote ticket (docs/spec-peering.md
  § 14.2, piece 9a; ticket 623f950e). Two engines in one JVM serve
  factory10's `ticket`, paired as waymark10.peering-seat-wakes-test pairs
  them: the laptop serves and publishes `ticket`, and a hosted ticket is
  blocked by `laptop~ticket:<id>`. `factorykit.ask/listen-for-remote-
  blockers!` puts the remote kind in the listen set, and the frame of the
  remote ending runs `release-remote!`. In direct mode the hosted engine
  long-polls the laptop's frames and reads its rows through /forward; in
  poll mode the laptop posts the frames and answers each read through its
  own long poll."
  (:require [clojure.test :refer [deftest is testing]]
            [factory10.resources.ticket :refer [ticket]]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.refs :as refs]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions ["groom" "complete"]}])

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 9100 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- new-ticket!
  "A draft Colton wrote on `eng`. → its id."
  [eng title]
  (str (:id (:row (inv/create! eng :ticket {:title title :type "task" :priority 2
                                            :repo "ckopsa/waymark"}
                               {:principal colton})))))

(defn- paired
  "The hosted engine with peer `laptop`, which Colton owns and to which
  the laptop serves and publishes `ticket`; direct when `direct?`. Two
  laptop tickets: `tid`, the blocker, and `other`."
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
        tid (new-ticket! laptop "Fix the gate")
        other (new-ticket! laptop "Oil the hinge")]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:hosted hosted :laptop laptop :direct? direct?
     :hid (str (:id h)) :lid lid :tid tid :other other
     :ref (str "laptop~ticket:" tid)}))

(defn- answered
  "What `f` answers on the hosted engine. In poll mode each read of the
  laptop waits on the laptop's long poll, and one write may read it more
  than once, so while `f` has not answered the laptop polls again."
  [{:keys [laptop lid direct?]} f]
  (let [answer (future (try {:ok (f)} (catch Throwable e {:thrown e})))
        out (loop [n 0]
              (or (deref answer 200 nil)
                  (if (< n 50)
                    (do (when-not direct? (remote/poll-once! laptop lid 1))
                        (recur (inc n)))
                    {:thrown (ex-info "no answer in 10 s" {})})))]
    (if-some [e (:thrown out)] (throw e) (:ok out))))

(defn- row-of [eng id]
  (let [st (:storage eng)]
    (store/with-tx st #(store/load-row st % :ticket (str id) {}))))

(defn- state-of [eng id]
  (some-> (:state (row-of eng id)) name))

(defn- move!
  "Colton takes one door on one ticket of `eng`, naming its version."
  [eng id action inp & [opts]]
  (let [r (row-of eng id)]
    (inv/invoke! eng :ticket (str id) action inp
                 (merge {:principal colton :if-match (inv/etag :ticket (:id r) (:version r))}
                        opts))))

(defn- away [& _] {:status 503 :headers {} :body ""})

(def ^:private away-warnings
  "What `block` warns while the remote blocker cannot be read."
  #{:names-a-row-that-stands :the-blockers-are-open-and-not-itself})

(defn- block!
  "Block hosted ticket `id` by the remote ref, as Colton. The write reads
  the ref before it opens its transaction (R-14.15), so in poll mode the
  laptop's long poll answers it."
  [{:keys [hosted ref] :as m} id inp]
  (answered m #(move! hosted id :block (merge {:blocked_by [ref]} inp))))

(defn- complete! [laptop id]
  (move! laptop id :complete {:close_reason "Merged: github:ckopsa/waymark#41."}))

(defn- pull!
  "One round of frames: the hosted engine's long poll in direct mode, the
  laptop's post in poll mode."
  [{:keys [hosted laptop hid lid direct?] :as m}]
  (if direct?
    (remote/pull-once! hosted hid 0)
    (answered m #(remote/push-once! laptop lid true))))

(defn- start!
  "The listen set sent and the cursor set, as the first round sets them."
  [{:keys [hosted hid direct?] :as m}]
  (when direct? (remote/send-listen! hosted hid))
  (pull! m))

(defn- refusal
  "What `f` was refused with, as text; nil when it was not."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (pr-str (ex-message e) (ex-data e)))))

(defn- ref-state-is-known [direct?]
  (let [{:keys [hosted ref] :as m} (paired direct?)]
    (is (= {:ref :known :peer "laptop" :state "draft"}
           (select-keys (answered m #(refs/ref-state hosted {:principal colton} ref))
                        [:ref :peer :state])))))

(deftest ref-state-reads-the-remote-ticket-in-direct-mode
  (ref-state-is-known true))

(deftest ref-state-reads-the-remote-ticket-in-poll-mode
  (ref-state-is-known false))

(defn- released-when-the-remote-ticket-completes [direct?]
  (let [{:keys [hosted laptop tid] :as m} (paired direct?)
        queued (new-ticket! hosted "Ship the gate")
        ahead (new-ticket! hosted "Paint the gate")
        drafted (new-ticket! hosted "Hang the sign")]
    (move! hosted queued :groom nil)
    (block! m queued {})
    (block! m ahead {:then "open"})
    (block! m drafted {})
    (is (= ["blocked" "blocked" "blocked"] (mapv #(state-of hosted %) [queued ahead drafted])))
    (start! m)
    (complete! laptop tid)
    (pull! m)
    (testing "a ticket blocked from the queue goes back to the queue"
      (is (= "open" (state-of hosted queued)))
      (is (= [] (get-in (row-of hosted queued) [:data :blocked_by]))))
    (testing "a draft blocked with `then: open` reaches the queue"
      (is (= "open" (state-of hosted ahead))))
    (testing "a draft blocked with no `then` returns to draft"
      (is (= "draft" (state-of hosted drafted))))))

(deftest a-remote-ending-releases-a-local-ticket-in-direct-mode
  (released-when-the-remote-ticket-completes true))

(deftest a-remote-ending-releases-a-local-ticket-in-poll-mode
  (released-when-the-remote-ticket-completes false))

(defn- released-when-the-peer-is-back [direct?]
  (let [{:keys [hosted laptop tid other ref] :as m} (paired direct?)
        waiter (new-ticket! hosted "Ship the gate")
        late (new-ticket! hosted "Paint the gate")]
    (move! hosted waiter :groom nil)
    (move! hosted late :groom nil)
    (block! m waiter {})
    (start! m)
    (with-redefs [peer-calls/forward! away]
      (complete! laptop tid)
      (pull! m)
      (testing "the ending heard while the peer is away reads unknown and releases nothing"
        (is (= "blocked" (state-of hosted waiter))))
      (testing "`block` with a remote ref warns, and the warnings acknowledged let it go on"
        (is (re-find #"Try again when laptop is connected\."
                     (str (refusal #(move! hosted late :block {:blocked_by [ref]})))))
        (move! hosted late :block {:blocked_by [ref]} {:acknowledged away-warnings})
        (is (= "blocked" (state-of hosted late))))
      (testing "`unblock` refuses with the retry sentence"
        (is (re-find #"Try again when laptop is connected\."
                     (str (refusal #(move! hosted waiter :unblock nil)))))
        (is (= "blocked" (state-of hosted waiter)))))
    (testing "the peer connected again, its next frame reads the ending again and releases"
      (complete! laptop other)
      (pull! m)
      (is (= "open" (state-of hosted waiter)))
      (is (= "open" (state-of hosted late))))))

(deftest a-remote-ending-heard-while-away-releases-when-the-peer-is-back-in-direct-mode
  (released-when-the-peer-is-back true))

(deftest a-remote-ending-heard-while-away-releases-when-the-peer-is-back-in-poll-mode
  (released-when-the-peer-is-back false))

(deftest block-reads-the-remote-ref-before-its-transaction-in-poll-mode
  (let [{:keys [hosted ref] :as m} (paired false)
        id (new-ticket! hosted "Ship the gate")
        read refs/ref-state
        reads (atom [])]
    (move! hosted id :groom nil)
    (with-redefs [refs/ref-state (fn [& args] (let [r (apply read args)] (swap! reads conj r) r))]
      (answered m #(move! hosted id :block {:blocked_by [ref]})))
    (testing "the block is taken with no warning to acknowledge"
      (is (= "blocked" (state-of hosted id))))
    (testing "the ref read known"
      (is (= [:known] (mapv :ref @reads))))))

(deftest ref-state-refuses-inside-a-store-transaction
  (let [{:keys [hosted ref]} (paired true)
        st (:storage hosted)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"inside a store transaction"
                          (store/with-tx st (fn [_] (refs/ref-state hosted {:principal colton} ref)))))))

(deftest a-write-with-two-remote-refs-waits-one-read-not-two
  (let [{:keys [hosted tid other]} (paired true)
        id (new-ticket! hosted "Ship the gate")
        slow (fn [& _] (Thread/sleep 1000) {:status 503 :headers {} :body ""})]
    (move! hosted id :groom nil)
    (with-redefs [peer-calls/forward! slow]
      (let [t0 (System/nanoTime)]
        (move! hosted id :block {:blocked_by [(str "laptop~ticket:" tid) (str "laptop~ticket:" other)]}
               {:acknowledged away-warnings})
        (is (< (/ (- (System/nanoTime) t0) 1e6) 1800.0) "the two reads ran side by side")))
    (is (= "blocked" (state-of hosted id)))))
