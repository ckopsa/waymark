(ns waymark10.query-rows-promoted-test
  "Ticket 38248c89: query-rows compares a promoted field's generated
  column, not the JSON expression it derives by, so the column's index
  serves the engine's internal lookups. The hot lookups it serves:
  integration_event by integration + event_id
  (ux_integration_events_integration_event_id); lease by holder_kind,
  holder_id, subject_kind, subject_id, seat (ix_leases_f_*); sitting by
  seat and grant (ix_sittings_f_seat, ix_sittings_f_grant); change by
  change_id, repository, head_branch, born_from, author, line_why
  (ix_changes_f_*). Every one was declared filterable already. The
  probe kind here has the integration_event's shape under its own
  table, so the suites sharing the test database keep theirs. The
  database tests need WAYMARK10_TEST_DSN."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [waymark10.resource :as r]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.store.postgres :as pg]
            [waymark10.test.db :as db]
            [waymark10.types :as t]))

;; ── the probe: an integration event, with typed fields beside ────────

(def ^:private probe
  (r/resource
   {:kind :qr_event
    :plural "qr_events"
    :states [:received :applied]
    :initial :received
    :terminal #{:applied}
    :summary "{data.event_id} · {state}"
    :schema [:map
             [:integration [:string {:min 1 :max 40}]]
             [:event_id [:string {:min 1 :max 80}]]
             [:n {:optional true} [:maybe :int]]
             [:flag {:optional true} [:maybe :boolean]]
             [:at {:optional true} [:maybe :waymark/instant]]
             [:note {:optional true} [:maybe [:string {:max 80}]]]]
    :filterable {:state #{:eq :in}
                 :integration #{:eq}
                 :event_id #{:eq}
                 :n #{:eq}
                 :flag #{:eq}
                 :at #{:after :before}}
    :unique [[:integration :event_id]]
    :actions
    {:apply {:from #{:received} :to :applied
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Applied is applied."}}}}))

(def ^:private cols (#'pg/promoted-types probe))

(defn- sql-of [where & [opts]]
  (first (#'pg/query-rows-sql "qr_events" cols where (or opts {:limit 2}))))

;; ── the statement ───────────────────────────────────────────────────────────────

(deftest the-probe-promotes-what-it-filters
  (is (= {:integration "text" :event_id "text" :n "bigint"
          :flag "boolean" :at "timestamptz"}
         cols)))

(deftest a-promoted-text-field-reads-its-column
  (let [sql (sql-of {:integration "gh" :event_id "e1"})]
    (is (str/includes? sql "f_integration = ?") sql)
    (is (str/includes? sql "f_event_id = ?") sql)
    (is (not (str/includes? sql "data->>")) sql)))

(deftest a-promoted-typed-field-reads-its-column-at-its-type
  (is (str/includes? (sql-of {:n 5}) "f_n = (?)::bigint"))
  (is (str/includes? (sql-of {:flag true}) "f_flag = (?)::boolean"))
  (is (str/includes? (sql-of {:at "2026-12-05T10:00:00Z"})
                     "f_at = waymark10_ts(?)"))
  (testing "{:absent true} is the column's NULL"
    (let [sql (sql-of {:n {:absent true}})]
      (is (str/includes? sql "f_n IS NULL") sql)
      (is (not (str/includes? sql "data->>")) sql)))
  (testing "a promoted :order-by sorts by the column"
    (is (str/includes? (sql-of {} {:order-by :n :limit 2}) "ORDER BY f_n")))
  (testing "an engine column sorts as itself"
    (is (str/includes? (sql-of {} {:order-by :updated_at :limit 2}) "ORDER BY updated_at"))))

(deftest a-field-the-kind-does-not-promote-keeps-the-expression
  (is (str/includes? (sql-of {:note "x"}) "data->>'note' = ?"))
  (is (str/includes? (sql-of {:note {:absent true}}) "data->>'note' IS NULL")))

;; ── the same rows, on both stores ───────────────────────────────────────────

(def ^:private elena (t/principal {:id "elena" :display "Elena"}))

(def ^:private seeds
  [{:integration "gh" :event_id "e1" :n 5 :flag true
    :at "2026-12-05T10:00:00Z" :note "one"}
   {:integration "gh" :event_id "e2" :n 7 :flag false}
   {:integration "gh" :event_id "e3"}
   {:integration "st" :event_id "e1" :n 5 :note "one"}
   {:integration "st" :event_id "e4" :flag true
    :at "2026-12-05T10:00:00Z"}])

(def ^:private cases
  [[{:integration "gh" :event_id "e1"} ["gh/e1"]]
   [{:integration "st"} ["st/e1" "st/e4"]]
   [{:n 5} ["gh/e1" "st/e1"]]
   [{:flag true} ["gh/e1" "st/e4"]]
   [{:at "2026-12-05T10:00:00Z"} ["gh/e1" "st/e4"]]
   [{:n {:absent true}} ["gh/e3" "st/e4"]]
   [{:note "one"} ["gh/e1" "st/e1"]]
   [{:note {:absent true} :state :received} ["gh/e2" "gh/e3" "st/e4"]]])

(defn- answer [st where]
  (mapv #(str (get-in % [:data :integration]) "/" (get-in % [:data :event_id]))
        (store/with-tx st #(store/query-rows st % :qr_event where {:limit 20}))))

(defn- seeded! [st]
  (let [eng (inv/engine {:storage st :resources [probe]})]
    (doseq [s seeds]
      (inv/create! eng :qr_event s {:principal elena}))))

(defn- with-pg [f]
  (let [st (pg/storage db/dsn)]
    (try (f st) (finally (pg/close! st)))))

(defn- fresh! []
  (with-pg
    (fn [st]
      (store/with-tx st
        (fn [tx]
          (doseq [table ["qr_events" "waymark10_transitions"
                         "waymark10_idempotency" "waymark10_drafts"]]
            (jdbc/execute! tx [(str "DROP TABLE IF EXISTS " table " CASCADE")])))))))

(deftest query-rows-answers-the-same-rows-on-both-stores
  (fresh!)
  (let [mem (memory/storage)]
    (seeded! mem)
    (with-pg
      (fn [st]
        (seeded! st)
        (doseq [[where expected] cases]
          (testing (pr-str where)
            ;; the memory store's rows may share a creation instant,
            ;; so its ties fall in no set order
            (is (= (sort expected) (sort (answer mem where))) "memory")
            (is (= expected (answer st where)) "postgres")))))))

(deftest the-event-lookup-walks-the-unique-index
  (fresh!)
  (with-pg
    (fn [st]
      (seeded! st)
      (let [[sql & params] (#'pg/query-rows-sql
                            "qr_events" (get @(:promoted st) :qr_event)
                            {:integration "gh" :event_id "e3"} {:limit 2})
            plan (store/with-tx st
                   (fn [tx]
                     ;; a five-row table seq-scans by cost; forcing the
                     ;; planner's hand proves the index is USABLE by the
                     ;; lookup as query-rows spells it
                     (jdbc/execute! tx ["SET LOCAL enable_seqscan = off"])
                     (->> (jdbc/execute! tx (into [(str "EXPLAIN " sql)] params)
                                         {:builder-fn rs/as-unqualified-maps})
                          (map (comp str vals))
                          (str/join "\n"))))]
        (is (str/includes? plan "ux_qr_events_integration_event_id")
            (str "expected the unique index in the plan:\n" plan))))))
