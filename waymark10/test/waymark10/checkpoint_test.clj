(ns waymark10.checkpoint-test
  "A seat can remind its sitter to write a checkpoint every so many
  calls (ticket e52f6cd8): `waymark_checkpoint` writes one on the open
  sitting, and a seat's `checkpoint_every` adds one line to each answer
  once that many calls were made since the last. Off by default; it
  never refuses a call."
  (:require [buddy.core.keys :as bkeys]
            [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.fixtures :as fx]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.seats :as seats]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.security KeyPairGenerator)
           (java.time Instant)))

;; ── the connector door ──────────────────────────────────────────────

(def ^:private keypair
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA")
                      (.initialize 2048))))

(def ^:private issuer "https://idp.test/realms/home")
(def ^:private audience "checkpoint-test")

(def ^:private jwks
  {:keys [(assoc (bkeys/public-key->jwk (.getPublic keypair))
                 :kid "t-key" :alg "RS256" :use "sig")]})

(defn- mint [claims]
  (jwt/sign (merge {:iss issuer :aud audience
                    :exp (+ (quot (System/currentTimeMillis) 1000) 600)}
                   claims)
            (.getPrivate keypair)
            {:alg :rs256 :header {:kid "t-key"}}))

(def ^:private colton {:sub "colton" :azp "connector" :name "Colton Kopsa"})

(defn- bearer [claims] {"authorization" (str "Bearer " (mint claims))})

(def ^:private person (t/principal {:id "colton" :display "Colton Kopsa"}))

(defn- fresh-engine []
  (let [at (atom (Instant/parse "2026-09-27T09:00:00Z"))]
    (engine/engine {:storage (memory/storage)
                    :resources [fx/meal]
                    :now-fn (fn [] @at)
                    :oidc {:issuer issuer :audience audience :jwks jwks
                           :app-url "https://app.test/"
                           :delegate-clients {"connector" "Claude"}}})))

(defn- rpc [h headers method params]
  (h {:request-method :post :uri "/api/-/mcp"
      :headers (merge {"host" "work.test" "x-forwarded-proto" "https"} headers)
      :body (wire/write-json (cond-> {:jsonrpc "2.0" :id 1 :method method}
                               params (assoc :params params)))}))

(defn- tool [h headers tool-name args]
  (let [resp (rpc h headers "tools/call" {:name tool-name :arguments args})]
    (get-in (some-> (:body resp) wire/read-json) [:result])))

(defn- doc-of [result] (wire/read-json (str (get-in result [:content 0 :text]))))

(defn- initialize! [h]
  (get-in (rpc h (bearer colton) "initialize"
               {:protocolVersion mcp/protocol-version
                :capabilities {} :clientInfo {:name "t" :version "0"}})
          [:headers "Mcp-Session-Id"]))

(defn- with-session [sid] (assoc (bearer colton) "mcp-session-id" sid))

;; ── the office ──────────────────────────────────────────────────────

(def ^:private a-key "Y2hlY2twb2ludC1zZWF0LWtleS0wMQ")

(defn- open-seat! [eng extra]
  (let [model (:row (inv/create! eng :model
                                 {:name "t-model" :display "T 1"
                                  :vendor "anthropic" :tier "strong"
                                  :price_input_per_mtok 3M
                                  :price_output_per_mtok 15M
                                  :price_cache_read_per_mtok 0.3M
                                  :price_cache_write_per_mtok 3.75M}
                                 {:principal person}))
        seat (:row (inv/create! eng :seat
                                (merge {:name "scribe-one"
                                        :charter "Decide whether a meal belongs on the list."
                                        :scope [{:kind "meal" :actions ["accept"]}]
                                        :held_for [(:id model)]
                                        :standing_ttl_seconds 604800
                                        :cadence_seconds 3600
                                        :budget_usd_per_week 5M
                                        :sitting_budget_tokens 60000}
                                       extra)
                                {:principal person}))]
    (inv/invoke! eng :seat (:id seat) :offer_key {:key a-key} {:principal person})
    seat))

(defn- row-of [eng kind id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx kind (str id) {}))))

(defn- sat!
  "A seat opened with `extra`, sat through the connector; → [eng h
  session-headers seat sitting-id]."
  [extra]
  (let [eng (fresh-engine)
        h (engine/handler eng)
        seat (open-seat! eng extra)
        sid (with-session (initialize! h))
        sat (doc-of (tool h sid "waymark_sit" {:key a-key}))]
    [eng h sid seat (str (:sitting sat))]))

(defn- read! [h sid] (tool h sid "waymark_query" {:kind "meal"}))

(defn- hinted? [r]
  (boolean (or (:checkpoint_hint r)
               (some #(str/starts-with? (str (:text %)) "checkpoint_hint:")
                     (:content r)))))

;; ── off ─────────────────────────────────────────────────────────────────

(deftest a-seat-with-no-number-or-zero-is-never-reminded
  (doseq [extra [{} {:checkpoint_every 0}]]
    (let [[_ h sid] (sat! extra)]
      (dotimes [_ 6]
        (let [r (read! h sid)]
          (is (false? (:isError r)))
          (is (not (hinted? r)) (pr-str extra)))))))

;; ── on ──────────────────────────────────────────────────────────────────

(deftest the-line-comes-at-the-count-and-a-checkpoint-starts-it-again
  (let [[_ h sid] (sat! {:checkpoint_every 3})]
    (testing "not before the count"
      (is (not (hinted? (read! h sid))))
      (is (not (hinted? (read! h sid)))))
    (testing "at the count the call is served, with the line"
      (let [r (read! h sid)]
        (is (false? (:isError r)))
        (is (map? (doc-of r)))
        (is (hinted? r))
        (is (str/includes? (str (:checkpoint_hint r)) "waymark_checkpoint"))))
    (testing "and on each call after, until one is written"
      (is (hinted? (read! h sid))))
    (testing "a checkpoint stops it"
      (let [r (tool h sid "waymark_checkpoint"
                    {:doing "Reading the meals" :found "Three" :next "Accept one"})]
        (is (false? (:isError r)))
        (is (= "Reading the meals" (get-in (doc-of r) [:checkpoint :doing])))
        (is (not (hinted? r))))
      (is (not (hinted? (read! h sid))))
      (is (not (hinted? (read! h sid)))))
    (testing "and it comes back at the next count"
      (is (hinted? (read! h sid))))))

(deftest setting-zero-stops-it-on-the-next-call
  (let [[eng h sid seat sitting] (sat! {:checkpoint_every 2})]
    (tool h sid "waymark_checkpoint" {:doing "Starting"})
    (read! h sid)
    (is (hinted? (read! h sid)))
    (let [row (row-of eng :seat (:id seat))]
      (inv/invoke! eng :seat (:id seat) :restate
                   {:patch true :checkpoint_every 0}
                   {:principal person
                    :if-match (inv/etag :seat (str (:id seat)) (:version row))}))
    (is (not (hinted? (read! h sid))) "the very next call")
    (is (= ["Starting"] (mapv :doing (get-in (row-of eng :sitting sitting)
                                             [:data :checkpoints])))
        "the checkpoint already written stays")))

(deftest a-polling-call-does-not-count
  (is (not (seats/checkpoint-due? {:served {:bench__status {:calls 9}
                                            :waymark_sit {:calls 1}
                                            :waymark_query {:calls 2}}}
                                  3)))
  (is (seats/checkpoint-due? {:served {:bench__status {:calls 9}
                                       :waymark_query {:calls 3}}}
                             3))
  (is (not (seats/checkpoint-due? {:served {:waymark_query {:calls 4}}
                                   :checkpoints [{:counted 2}]}
                                  3))
      "counted from the last checkpoint")
  (is (not (seats/checkpoint-due? {:served {:waymark_query {:calls 40}}} 0))
      "zero is off"))

;; ── the tool ────────────────────────────────────────────────────────────────

(deftest a-session-that-has-not-sat-is-refused
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng {})
        r (tool h (with-session (initialize! h)) "waymark_checkpoint" {:doing "Anything"})]
    (is (true? (:isError r)))
    (is (str/includes? (str (:detail (doc-of r))) "has not sat"))))

(deftest the-sitting-shows-its-checkpoints-in-order
  (let [[eng h sid _ sitting] (sat! {})]
    (read! h sid)
    (tool h sid "waymark_checkpoint" {:doing "First"})
    (read! h sid)
    (read! h sid)
    (tool h sid "waymark_checkpoint" {:doing "Second" :next "Close"})
    (let [cps (get-in (row-of eng :sitting sitting) [:data :checkpoints])]
      (is (= ["First" "Second"] (mapv :doing cps)))
      (is (= [1 3] (mapv :counted cps)) "the counted calls each was written at")
      (is (apply < (map :n cps)))
      (is (= "Close" (:next (last cps))))
      (is (every? (comp string? :at) cps)))
    (testing "an empty doing is refused, and nothing is written"
      (is (true? (:isError (tool h sid "waymark_checkpoint" {:doing "  "}))))
      (is (= 2 (count (get-in (row-of eng :sitting sitting) [:data :checkpoints])))))))
