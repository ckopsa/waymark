(ns waymark10.peering-promise-test
  "A promise check on a remote kind (docs/spec-peering.md R-14.24),
  walked through `promises/evaluate!` with two engines in one JVM,
  paired as peering_mount_test pairs them: the laptop serves and
  publishes `ticket`, and the hosted engine mounts it as peer `laptop`,
  which Colton owns. Colton's promise on the hosted engine counts the
  laptop's open tickets. While the peer answers, its answer is recorded;
  while it is away the check is unknown, recorded in `last_error`, and
  the promise is neither broken nor moved; once it is back, the true
  answer is recorded. In poll mode the laptop's long poll carries each
  call and its absence is a `seen_at` gone stale; in direct mode the
  hosted engine posts to the laptop's /forward, and its absence is a
  post that reaches nothing."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.promises :as promises]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t])
  (:import (java.time Instant)))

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
  (let [url (str "http://localhost:" (+ 7900 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket promises/promise]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- paired
  "The hosted engine with peer `laptop`, which Colton owns and to which
  the laptop serves and publishes `ticket`, one ticket open there;
  direct when `direct?`."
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
        lid (str (:id l))]
    (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton})
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    (grant! hosted colton [{:kind "laptop~ticket" :actions []}])
    {:hosted hosted :laptop laptop :direct? direct?
     :hid (str (:id h)) :lid lid}))

(defn- promise!
  "Colton's promise on the hosted engine, about one local ticket: at most
  one ticket is open on the laptop. Its id."
  [{:keys [hosted]}]
  (let [about (:row (inv/create! hosted :ticket {:title "Watch the laptop"} {:principal colton}))]
    (str (:id (:row (inv/create! hosted :promise
                                 {:name "the laptop keeps one ticket open"
                                  :about {:kind "ticket" :id (str (:id about))}
                                  :holds {:query {:kind "laptop~ticket" :filter {:state "open"}
                                                  :expect "count_lte" :count_lte 1}}
                                  :by {:window 900}
                                  :remedy {:kind "ticket" :door "close"}}
                                 {:principal colton}))))))

(defn- evaluate!
  "One evaluation of promise `pid` on the hosted engine. In poll mode the
  laptop polls one time when the check was forwarded."
  [{:keys [hosted laptop lid direct?]} pid]
  (let [done (future (promises/evaluate! hosted pid) :done)]
    (or (deref done 500 nil)
        (do (when-not direct? (remote/poll-once! laptop lid 5))
            (deref done 10000 nil)))))

(defn- age!
  "Peer `id` on `eng` last heard from ten minutes ago."
  [eng id]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :peer id {:for-update true})]
          (store/maintain! :stamp st tx :peer id
                           (assoc (:data row) :seen_at (str (.minusSeconds (Instant/now) 600)))
                           (:next-flip-at row)))))))

(defn- while-away
  "Run `f` while the laptop is away: in poll mode the hosted engine has
  not heard its poll in ten minutes; in direct mode a post to it
  reaches nothing."
  [{:keys [hosted hid direct?]} f]
  (if direct?
    (with-redefs [peers/send! (fn [& _] {:status 0 :why "Connection refused"})]
      (f))
    (do (age! hosted hid) (f))))

(defn- back!
  "The laptop reconnects: in poll mode its next poll is heard; in direct
  mode its /forward answers again, as it does outside `while-away`."
  [{:keys [laptop lid direct?]}]
  (when-not direct? (remote/poll-once! laptop lid 1)))

(defn- promise-of [{:keys [hosted]} pid] (promises/row-of hosted pid))

(defn- breached-ids [p]
  (into #{} (map #(str (or (:id %) (get % "id")))) (get-in p [:data :breaches])))

(defn- mode [direct?] (if direct? "direct mode" "poll mode"))

(deftest a-promise-on-a-peer's-kind-is-checked-through-evaluate!
  (doseq [direct? [false true]]
    (testing (mode direct?)
      (let [pair (paired direct?)
            pid (promise! pair)]
        (testing "while the peer answers, its count is recorded"
          (is (= :done (evaluate! pair pid)))
          (let [p (promise-of pair pid)]
            (is (= "kept" (name (:state p))))
            (is (nil? (get-in p [:data :last_error])) (pr-str (:data p)))
            (is (some? (get-in p [:data :last_checked])))
            (is (empty? (breached-ids p)))))
        (inv/create! (:laptop pair) :ticket {:title "Mind the hedge"} {:principal colton})
        (testing "while it is away the check is unknown, and nothing breaks or moves"
          (let [checked (get-in (promise-of pair pid) [:data :last_checked])]
            (while-away pair #(is (= :done (evaluate! pair pid))))
            (let [p (promise-of pair pid)]
              (is (str/starts-with? (str (get-in p [:data :last_error]))
                                    "unknown: peer laptop is away")
                  (pr-str (:data p)))
              (is (= "kept" (name (:state p))) "neither broken nor moved")
              (is (empty? (breached-ids p)))
              (is (not= checked (get-in p [:data :last_checked])) "the check was still recorded"))))
        (testing "once it is back, the true answer comes back with it"
          (back! pair)
          (is (= :done (evaluate! pair pid)))
          (let [p (promise-of pair pid)]
            (is (nil? (get-in p [:data :last_error])) (pr-str (:data p)))
            (is (= "broken" (name (:state p))) "two open tickets break at most one")
            (is (= 1 (count (breached-ids p))))))))))
