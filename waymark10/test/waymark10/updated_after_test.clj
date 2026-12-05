(ns waymark10.updated-after-test
  "updated_after (docs/spec-peering.md R-14.9): the built-in param of
  every collection query names the rows with a transition logged after
  a time, read off the transition log — on the memory store and on
  Postgres — under the caller's sight, and it gives no kind a new
  fingerprint. The Postgres half needs the waymark10_test database;
  WAYMARK10_TEST_DSN overrides."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [waymark10.fingerprint :as fp]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.store.postgres :as pg]
            [waymark10.test.db :as db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(defn- kind-of [k plural door]
  (r/resource
   {:kind k
    :plural plural
    :states [:packed :sent]
    :initial :packed
    :terminal #{:sent}
    :summary "{data.label} · {state}"
    :schema [:map [:label [:string {:min 1 :max 60}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {door {:from #{:packed} :to :sent
           :safety {:idempotent true :reversible false :confirm false
                    :one-way "Sending is acknowledged."}
           :display {:label "Send" :order 1 :description "Send it"}}}}))

(def ^:private parcel (kind-of :parcel "parcels" :send))

(def ^:private crate (kind-of :crate "crates" :ship))

(defn- on-postgres [f]
  (let [st (pg/storage db/dsn)]
    (try
      (store/with-tx st
        (fn [tx]
          (doseq [table ["parcels" "crates" "waymark10_transitions"
                         "waymark10_idempotency" "waymark10_drafts"]]
            (jdbc/execute! tx [(str "DROP TABLE IF EXISTS " table " CASCADE")]))))
      (f (engine/engine {:storage st :resources [parcel crate]}))
      (finally (pg/close! st)))))

(defn- on-each-store [f]
  (testing "on the memory store"
    (f (engine/engine {:storage (memory/storage) :resources [parcel crate]})))
  (testing "on Postgres"
    (on-postgres f)))

(defn- get-parcels [h query headers]
  (h {:request-method :get :uri "/api/parcels" :query-string query
      :headers (merge {"x-waymark-principal" "colton"} headers)}))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(defn- ids-in [resp]
  (into #{}
        (map #(or (some-> (:id %) str) (last (str/split (str (:self %)) #"/"))))
        (get-in (json resp) [:data :items])))

(defn- make! [eng kind label]
  (str (:id (:row (inv/create! eng kind {:label label} {:principal colton})))))

(deftest updated-after-names-the-rows-that-changed-after-the-time
  (on-each-store
   (fn [eng]
     (let [h (engine/handler eng)
           still (make! eng :parcel "Made before, never moved")
           moved (make! eng :parcel "Made before, sent after")
           _ (Thread/sleep 50)
           t (Instant/now)
           _ (Thread/sleep 50)
           _ (inv/invoke! eng :parcel moved :send nil {:principal colton})
           fresh (make! eng :parcel "Made after")
           _ (make! eng :crate "Another kind, made after")]
       (testing "without the param, every row"
         (is (= #{still moved fresh} (ids-in (get-parcels h nil nil)))))
       (testing "with it, the rows with a transition after the time and no other: a row made before and moved after is in"
         (let [resp (get-parcels h (str "updated_after=" t) nil)]
           (is (= 200 (:status resp)) (pr-str (json resp)))
           (is (= #{moved fresh} (ids-in resp)))
           (is (= 2 (get-in (json resp) [:data :total])))))
       (testing "the other filters apply as before"
         (is (= #{moved} (ids-in (get-parcels h (str "updated_after=" t "&state=sent") nil)))))
       (testing "a time after every move names no row"
         (is (= #{} (ids-in (get-parcels h (str "updated_after=" (Instant/now)) nil)))))
       (testing "a value that is not a time is refused"
         (is (= 422 (:status (get-parcels h "updated_after=last-tuesday" nil)))))))))

(deftest a-caller-with-no-sight-of-the-kind-gets-the-same-answer
  (let [eng (engine/engine {:storage (memory/storage) :resources [parcel crate]})
        h (engine/handler eng)
        offered (h {:request-method :post :uri "/api/grants"
                    :headers {"x-waymark-principal" "colton"}
                    :body (wire/write-json {:audience "agent-7"
                                            :scope [{:kind "crate" :actions ["ship"]}]})})
        gid (last (str/split (str (:self (json offered))) #"/"))
        agent {"x-waymark-principal" "agent-7" "x-waymark-actor-type" "agent"}
        _ (h {:request-method :post :uri (str "/api/grants/" gid "/-/accept") :headers agent})
        scoped (assoc agent "x-waymark-grant" gid)]
    (is (= 201 (:status offered)) (pr-str (json offered)))
    (make! eng :parcel "Out of the grant's sight")
    (let [without (get-parcels h nil scoped)
          with (get-parcels h (str "updated_after=" (.minusSeconds (Instant/now) 3600)) scoped)]
      (is (= 404 (:status without)) (pr-str (json without)))
      (is (= (:status without) (:status with)))
      (is (= (select-keys (json without) [:type :title :status])
             (select-keys (json with) [:type :title :status]))))))

(deftest updated-after-gives-no-kind-a-new-fingerprint
  (let [eng (engine/engine {:storage (memory/storage) :resources [parcel crate]})
        h (engine/handler eng)
        laws #(into (sorted-map)
                    (map (fn [[k rd]] [k (fp/fingerprint-hash (r/fingerprint rd))]))
                    (inv/resources eng))
        before (laws)]
    (make! eng :parcel "One row")
    (is (= 200 (:status (get-parcels h (str "updated_after=" (.minusSeconds (Instant/now) 60)) nil))))
    (testing "the law of each kind is the same after the param is served"
      (is (= before (laws))))
    (testing "the fingerprint of a declared kind is the one its declaration gives"
      (is (= (fp/fingerprint-hash (r/fingerprint parcel))
             (get before :parcel))))
    (testing "neither kind's storage names an index on its update time"
      (is (not-any? #(re-find #"(?i)ix_\w*updated_at" (pr-str (get (r/fingerprint %) "storage")))
                    (vals (select-keys (inv/resources eng) [:parcel :crate])))))))
