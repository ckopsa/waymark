(ns waymark10.transcript-test
  "The transcript of a sitting (docs/spec-transcript.md).

  A SITTING RECORDS WHAT A WAKE COST; ITS TRANSCRIPT RECORDS WHAT IT
  DID. The sit answers an address and a key beside the sitting's id,
  the hook appends the run's lines to that address, chained, and the
  sweep seals the record after the sitting ends and deletes its lines
  after the seat's days. Everything here is one of the spec's
  acceptance items (§ 12), numbered where it is one.

  Memory storage, a locally-minted RSA keypair as the IdP's signing
  key, the real handler: interactive_sitting_test's shape, whose
  helpers this file re-spells because they are private there. The
  clock is an atom the tests move."
  (:require [buddy.core.keys :as bkeys]
            [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.fixtures :as fx]
            [waymark10.holds :as holds]
            [waymark10.resource :as r]
            [waymark10.server.definitions :as defs]
            [waymark10.server.delegation :as delegation]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.oidc-rp :as rp]
            [waymark10.server.routes.seats :as seat-routes]
            [waymark10.server.grants :as grants]
            [waymark10.server.seats :as seats]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.transcripts :as transcripts]
            [waymark10.server.webhooks :as webhooks]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.io ByteArrayOutputStream)
           (java.security KeyPairGenerator)
           (java.time Instant)
           (java.util.zip GZIPOutputStream)))

;; ── the connector door ──────────────────────────────────────────────

(def ^:private keypair
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA")
                      (.initialize 2048))))

(def ^:private issuer "https://idp.test/realms/home")
(def ^:private audience "transcript-test")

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

(defn- clock [] (atom (Instant/parse "2026-09-27T09:00:00Z")))

(defn- later! [at seconds] (swap! at #(.plusSeconds ^Instant % (long seconds))))

(defn- fresh-engine
  ([] (fresh-engine (clock)))
  ([at]
   (engine/engine {:storage (memory/storage)
                   :resources [fx/meal]
                   :now-fn (fn [] @at)
                   :oidc {:issuer issuer :audience audience :jwks jwks
                          :app-url "https://app.test/"
                          :delegate-clients {"connector" "Claude"}}})))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(defn- rpc [h headers method params]
  (h {:request-method :post :uri "/api/-/mcp"
      :headers (merge {"host" "work.test" "x-forwarded-proto" "https"} headers)
      :body (wire/write-json (cond-> {:jsonrpc "2.0" :id 1 :method method}
                               params (assoc :params params)))}))

(defn- tool [h headers tool-name args]
  (let [resp (rpc h headers "tools/call" {:name tool-name :arguments args})]
    (assoc (get-in (json resp) [:result]) :status (:status resp))))

(defn- text-of [result] (str (get-in result [:content 0 :text])))
(defn- doc-of [result] (wire/read-json (text-of result)))

(defn- initialize! [h]
  (get-in (rpc h (bearer colton) "initialize"
               {:protocolVersion mcp/protocol-version
                :capabilities {} :clientInfo {:name "t" :version "0"}})
          [:headers "Mcp-Session-Id"]))

(defn- with-session [sid] (assoc (bearer colton) "mcp-session-id" sid))

;; ── the office ──────────────────────────────────────────────────────

(def ^:private a-key
  "The seat's standing key: 128 bits of base64url."
  "dHJhbnNjcmlwdC1zZWF0LWtleS0wMQ")

(defn- add-model! [eng]
  (:row (inv/create! eng :model
                     {:name "t-model" :display "T 1"
                      :vendor "anthropic" :tier "strong"
                      :price_input_per_mtok 3M
                      :price_output_per_mtok 15M
                      :price_cache_read_per_mtok 0.3M
                      :price_cache_write_per_mtok 3.75M}
                     {:principal person})))

(defn- open-seat!
  ([eng model] (open-seat! eng model {}))
  ([eng model extra]
   (let [seat (:row (inv/create! eng :seat
                                 (merge {:name (str "scribe-" (or (:name extra) "one"))
                                         :charter "Decide whether a meal belongs on the list."
                                         :scope [{:kind "meal" :actions ["accept"]}]
                                         :held_for [(:id model)]
                                         :standing_ttl_seconds 604800
                                         :cadence_seconds 3600
                                         :budget_usd_per_week 5M
                                         :sitting_budget_tokens 60000}
                                        (dissoc extra :name))
                                 {:principal person}))]
     (inv/invoke! eng :seat (:id seat) :offer_key {:key a-key}
                  {:principal person})
     seat)))

(defn- row-of [eng kind id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx kind (str id) {}))))

(defn- rows-of [eng kind where]
  (store/with-tx (:storage eng)
    (fn [tx] (store/query-rows (:storage eng) tx kind where {:limit 1000}))))

(defn- sit!
  "Sit through the connector; → the sit's answer."
  [h]
  (doc-of (tool h (with-session (initialize! h)) "waymark_sit" {:key a-key})))

;; ── the lines a harness writes ──────────────────────────────────────

(defn- line [m] (wire/write-json m))

(def ^:private run-lines
  [(line {:type "user" :timestamp "2026-09-27T09:00:01Z"
          :message {:role "user" :content "Walk the meals."}})
   (line {:type "assistant" :timestamp "2026-09-27T09:00:02Z"
          :message {:role "assistant"
                    :content [{:type "tool_use" :id "tu-1"
                               :name "mcp__Waymark__waymark_query"
                               :input {:kind "meal"}}]
                    :usage {:input_tokens 1200 :output_tokens 40
                            :cache_read_input_tokens 9000
                            :cache_creation_input_tokens 300}}})
   (line {:type "user" :timestamp "2026-09-27T09:00:03Z"
          :message {:role "user"
                    :content [{:type "tool_result" :tool_use_id "tu-1"
                               :is_error true
                               :content [{:type "text" :text "404 Not found"}]}]}})
   (line {:type "assistant" :timestamp "2026-09-27T09:00:04Z"
          :message {:role "assistant"
                    :content [{:type "text" :text "The kind is absent. Stopping."}]}})])

(defn- chains
  "The hook's own arithmetic (R-5.3), from zeros."
  [lines]
  (vec (rest (reductions transcripts/chain-next transcripts/zero-chain lines))))

(defn- upload!
  ([h key body] (upload! h key body false))
  ([h key body gzip?]
   (let [text (wire/write-json body)]
     (h {:request-method :post :uri "/api/-/sittings/transcript"
         :headers (cond-> {"content-type" "application/json"}
                    key (assoc "waymark-transcript-key" key)
                    gzip? (assoc "content-encoding" "gzip"))
         :body (if gzip?
                 (let [out (ByteArrayOutputStream.)]
                   (with-open [z (GZIPOutputStream. out)]
                     (.write z (.getBytes text "UTF-8")))
                   (.toByteArray out))
                 text)}))))

(defn- body-of
  ([lines] (body-of "main" 0 transcripts/zero-chain lines))
  ([file from prior lines]
   {:file file :from from :prior prior :lines lines
    :harness_session "harness-1" :run_session "cse_run1"}))

(defn- close! [h]
  (h {:request-method :post :uri "/api/-/sittings/close"
      :headers {"waymark-seat-key" a-key}
      :body (wire/write-json {:input_tokens 1 :output_tokens 1
                              :cache_read_tokens 0 :cache_write_tokens 0
                              :turns 1})}))

;; ── the sit answers the key (R-4, R-3.7) ────────────────────────────

(deftest the-sit-answers-an-address-and-a-key-for-a-fired-sitting
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))]
    (is (= "https://work.test/api/-/sittings/transcript"
           (get-in sat [:transcript :url]))
        "absolute, from the origin the sit arrived under")
    (is (re-matches #"[A-Za-z0-9_-]{22}" (str (get-in sat [:transcript :key]))))
    (is (some? tr) "the sit gives birth to the transcript")
    (is (= :open (:state tr)))
    (is (= "fired" (get-in tr [:data :mode])))
    (is (not (str/includes? (wire/write-json (:data tr))
                            (str (get-in sat [:transcript :key]))))
        "the row keeps the hash, never the key")))

(deftest a-seat-that-keeps-none-answers-no-key
  (testing "12 · keep_transcripts none"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:keep_transcripts "none"})
          sat (sit! h)]
      (is (nil? (:transcript sat)))
      (is (empty? (rows-of eng :transcript {})))))
  (testing "13 · an interactive sitting at the default keeps none"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:mode "interactive"})
          sat (sit! h)]
      (is (= "interactive" (:mode sat)))
      (is (nil? (:transcript sat)))))
  (testing "…and keeps one when the seat says all"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:mode "interactive"
                                              :keep_transcripts "all"})
          sat (sit! h)]
      (is (string? (get-in sat [:transcript :key]))))))

;; ── the door (R-5) ──────────────────────────────────────────────────

(deftest lines-append-chained-and-each-line-is-a-row
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        key (get-in sat [:transcript :key])
        resp (upload! h key (body-of run-lines) true)
        doc (json resp)
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
        entries (sort-by #(get-in % [:data :n])
                         (rows-of eng :transcript_entry {:transcript (str (:id tr))}))]
    (testing "1 · the held count and the chain are the hook's own"
      (is (= 200 (:status resp)) (pr-str doc))
      (is (= 4 (:held doc)))
      (is (= (last (chains run-lines)) (:chain doc)))
      (is (= 4 (get-in tr [:data :lines])))
      (is (= "cse_run1" (get-in tr [:data :run_session])))
      (is (= "harness-1" (get-in tr [:data :harness_session]))))
    (testing "the engine derives what a line says"
      (is (= ["user" "assistant" "user" "assistant"]
             (map #(get-in % [:data :type]) entries)))
      (is (= "mcp__Waymark__waymark_query" (get-in (nth entries 1) [:data :tool])))
      (is (= "mcp__Waymark__waymark_query" (get-in (nth entries 2) [:data :tool]))
          "a tool_result is filed under the tool it answers")
      (is (true? (get-in (nth entries 2) [:data :is_error])))
      (is (= "404 Not found" (get-in (nth entries 2) [:data :text])))
      (is (= 1200 (get-in (nth entries 1) [:data :usage :input_tokens])))
      (is (= 300 (get-in (nth entries 1) [:data :usage :cache_write_tokens]))))
    (testing "2 · a second post of the same lines changes nothing"
      (let [again (upload! h key (body-of run-lines))]
        (is (= 200 (:status again)))
        (is (= 4 (:held (json again))))
        (is (= 4 (count (rows-of eng :transcript_entry {:transcript (str (:id tr))}))))))
    (testing "a post from the held line appends"
      (let [more [(line {:type "assistant" :message {:role "assistant" :content "Done."}})]
            r (upload! h key (body-of "main" 4 (last (chains run-lines)) more))]
        (is (= 200 (:status r)))
        (is (= 5 (:held (json r))))
        (is (= (last (chains (into run-lines more))) (:chain (json r))))))))

(def ^:private opus-usage
  {:input_tokens 100 :output_tokens 10
   :cache_read_input_tokens 1000 :cache_creation_input_tokens 50})

(def ^:private spend-lines
  [(line {:type "assistant" :requestId "req_1"
          :message {:id "msg_1" :model "claude-opus-5" :role "assistant"
                    :content [{:type "text" :text "Reading."}]
                    :usage opus-usage}})
   (line {:type "assistant" :requestId "req_1"
          :message {:id "msg_1" :model "claude-opus-5" :role "assistant"
                    :content [{:type "tool_use" :id "tu-9" :name "Read" :input {}}]
                    :usage opus-usage}})
   (line {:type "assistant"
          :message {:id "msg_2" :model "claude-opus-5" :role "assistant"
                    :content "Done."
                    :usage {:input_tokens 7 :output_tokens 3
                            :cache_read_input_tokens 0
                            :cache_creation_input_tokens 0}}})
   (line {:type "user" :message {:role "user" :content "No usage here."}})
   "not json at all"])

(def ^:private agent-lines
  [(line {:type "assistant" :requestId "req_a"
          :message {:id "msg_a" :model "claude-haiku-4-5" :role "assistant"
                    :content "Found it."
                    :usage {:input_tokens 20 :output_tokens 2
                            :cache_read_input_tokens 0
                            :cache_creation_input_tokens 5}}})])

(deftest a-sittings-usage-counts-each-request-once
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        key (get-in sat [:transcript :key])
        r1 (upload! h key (body-of spend-lines))
        r2 (upload! h key (body-of "agent-a1" 0 transcripts/zero-chain agent-lines))
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
        entries (sort-by #(get-in % [:data :n])
                         (rows-of eng :transcript_entry {:transcript (str (:id tr))}))]
    (is (= 200 (:status r1)) (pr-str (json r1)))
    (is (= 200 (:status r2)) (pr-str (json r2)))
    (testing "each line keeps its request id, or its message id, and its model"
      (is (= ["req_1" "req_1" "msg_2" nil nil "req_a"]
             (map #(get-in % [:data :request_id]) entries)))
      (is (= ["claude-opus-5" "claude-opus-5" "claude-opus-5" nil nil "claude-haiku-4-5"]
             (map #(get-in % [:data :model]) entries)))
      (is (= 2 (count (rows-of eng :transcript_entry {:request_id "req_1"}))))
      (is (= 1 (count (rows-of eng :transcript_entry {:model "claude-haiku-4-5"})))))
    (testing "an unparsed line is still stored"
      (is (= "unparsed" (get-in (nth entries 4) [:data :type]))))
    (testing "one request id counts once, different ids sum, main and agent together"
      (is (= {:input_tokens 127 :output_tokens 15
              :cache_read_tokens 1000 :cache_write_tokens 55}
             (transcripts/transcript-usage eng (:sitting sat)))))))

(deftest a-line-without-a-request-id-counts-once-on-its-own
  (is (= {:input_tokens 10 :output_tokens 0 :cache_read_tokens 0 :cache_write_tokens 0}
         (transcripts/sum-usage [{:n 0 :usage {:input_tokens 5}}
                                 {:n 1 :usage {:input_tokens 5}}
                                 {:n 2 :type "user"}])))
  (is (= {:input_tokens 5 :output_tokens 9 :cache_read_tokens 0 :cache_write_tokens 0}
         (transcripts/sum-usage [{:n 0 :request_id "r" :usage {:input_tokens 5 :output_tokens 1}}
                                 {:n 1 :request_id "r" :usage {:input_tokens 5 :output_tokens 9}}]))
      "the last line of a request says its usage"))

(deftest a-post-past-the-held-line-is-told-where-to-start
  (testing "3 · 409 with held, and the resend from held lands"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          key (get-in (sit! h) [:transcript :key])
          _ (upload! h key (body-of (subvec run-lines 0 2)))
          r (upload! h key (body-of "main" 3 (nth (chains run-lines) 2)
                                    [(nth run-lines 3)]))]
      (is (= 409 (:status r)))
      (is (= 2 (:held (json r))))
      (is (= 200 (:status (upload! h key (body-of "main" 2 (nth (chains run-lines) 1)
                                                  (subvec run-lines 2 4)))))))))

(deftest a-line-that-does-not-match-breaks-the-chain-and-says-so
  (testing "4 · the gap names the file and the line; nothing held moves"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          sat (sit! h)
          key (get-in sat [:transcript :key])
          _ (upload! h key (body-of run-lines))
          forged (assoc run-lines 3 (line {:type "assistant"
                                           :message {:role "assistant"
                                                     :content "All is well."}}))
          r (upload! h key (body-of forged))
          tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))]
      (is (= 409 (:status r)))
      (is (= "File `main` diverged at line 3." (:detail (json r))))
      (is (= "File `main` diverged at line 3." (get-in tr [:data :gap])))
      (is (= 4 (get-in tr [:data :lines])))
      (is (= "The kind is absent. Stopping."
             (->> (rows-of eng :transcript_entry {:transcript (str (:id tr)) :seq 3})
                  first :data :text)))
      (testing "and the file takes no more lines"
        (is (= 409 (:status (upload! h key (body-of "main" 4 (last (chains run-lines))
                                                   [(line {:type "x"})]))))))
      (testing "another file still does"
        (is (= 200 (:status (upload! h key (body-of "agent-a1" 0 transcripts/zero-chain
                                                   [(line {:type "user"})])))))))))

(deftest one-sentence-for-every-key-that-does-not-answer
  (testing "5 · wrong, absent"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          _ (sit! h)]
      (doseq [k ["nope-nope-nope-nope-00" nil]]
        (let [r (upload! h k (body-of run-lines))]
          (is (= 404 (:status r)))
          (is (= transcripts/no-transcript (:detail (json r))))))))
  (testing "6 · a second sit mints a second key, and the first stops answering"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          first-key (get-in (sit! h) [:transcript :key])
          second-key (get-in (sit! h) [:transcript :key])]
      (is (not= first-key second-key))
      (is (= 404 (:status (upload! h first-key (body-of run-lines)))))
      (is (= 200 (:status (upload! h second-key (body-of run-lines))))))))

(deftest a-malformed-post-is-refused-before-a-row-is-read
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        key (get-in (sit! h) [:transcript :key])]
    (is (= 422 (:status (upload! h key (assoc (body-of run-lines) :file "../etc")))))
    (is (= 422 (:status (upload! h key (assoc (body-of run-lines) :prior "zz")))))
    (is (= 422 (:status (upload! h key (assoc (body-of run-lines) :extra 1)))))))

;; ── redaction (R-7.4) ───────────────────────────────────────────────

(deftest the-engine-redacts-what-the-hook-missed
  (testing "8 and 9 · a token pattern and a live standing key"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          sat (sit! h)
          key (get-in sat [:transcript :key])
          leaky (line {:type "assistant"
                       :message {:role "assistant"
                                 :content (str "key " a-key " and ghp_"
                                               "abcdefghijklmnopqrstuvwxyz0123")}})
          r (upload! h key (assoc (body-of [leaky]) :redactions {:env 2}))
          tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
          entry (first (rows-of eng :transcript_entry {:transcript (str (:id tr))}))]
      (is (= 200 (:status r)))
      (is (= (first (chains [leaky])) (:chain (json r)))
          "the chain is over what the hook sent, before the engine's pass")
      (is (not (str/includes? (get-in entry [:data :raw]) a-key)))
      (is (str/includes? (get-in entry [:data :raw]) "[redacted:seat-key]"))
      (is (str/includes? (get-in entry [:data :raw]) "[redacted:pattern]"))
      (is (= 2 (get-in tr [:data :engine_redactions])))
      (is (= 2 (get-in tr [:data :redactions :env])) "the hook's own counts are kept"))))

(deftest the-engine-redacts-the-sittings-inbox-key
  (testing "a sitting of a seat with an inbox posts a line carrying its inbox key"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox {:only {:meal ["accept"]}}})
          sat (sit! h)
          key (get-in sat [:transcript :key])
          inbox-key (str (get-in sat [:inbox :key]))
          leaky (line {:type "assistant"
                       :message {:role "assistant"
                                 :content (str "inbox " inbox-key " here")}})
          r (upload! h key (body-of [leaky]))
          tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
          entry (first (rows-of eng :transcript_entry {:transcript (str (:id tr))}))]
      (is (re-matches #"[A-Za-z0-9_-]{22}" inbox-key))
      (is (= 200 (:status r)))
      (is (not (str/includes? (get-in entry [:data :raw]) inbox-key)))
      (is (str/includes? (get-in entry [:data :raw]) "[redacted:seat-key]"))
      (is (= 1 (get-in tr [:data :engine_redactions]))))))

;; ── the transcript key closes its sitting (spec-seat.md R-12.17) ────

(defn- close-with! [h key]
  (h {:request-method :post :uri "/api/-/sittings/close"
      :headers {"waymark-transcript-key" key}
      :body (wire/write-json {:input_tokens 1200 :output_tokens 40
                              :cache_read_tokens 9000 :cache_write_tokens 300
                              :turns 2})}))

(deftest the-transcript-key-closes-its-own-sitting
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        seat (open-seat! eng (add-model! eng))
        sat (sit! h)
        key (get-in sat [:transcript :key])]
    (testing "the key names the sitting, and the door closes that one"
      (let [resp (close-with! h key)
            doc (json resp)
            sitting (row-of eng :sitting (:sitting sat))]
        (is (= 200 (:status resp)) (pr-str doc))
        (is (= (str (:sitting sat)) (:sitting doc)))
        (is (= (str (:id seat)) (:seat doc)))
        (is (= :closed (:state sitting)))
        (is (= 1200 (get-in sitting [:data :input_tokens])))
        (is (= 2 (get-in sitting [:data :turns])))))
    (testing "a second close is told the bill is in"
      (is (= 409 (:status (close-with! h key)))))
    (testing "a key that answers nothing is the seat key's sentence"
      (let [resp (close-with! h "bm9ib2R5LWhvbGRzLXRoaXM")]
        (is (= 404 (:status resp)))
        (is (= "No seat answers this key." (:detail (json resp))))))
    (testing "a key dropped at the seal answers the same"
      (later! at 900)
      (is (= 1 (:sealed (defs/sweep-seats! eng))))
      (let [resp (close-with! h key)]
        (is (= 404 (:status resp)))
        (is (= "No seat answers this key." (:detail (json resp))))))))

;; ── the transcript key reports usage (spec-spend.md §3) ─────────────

(defn- report-with! [h key counts]
  (h {:request-method :post :uri "/api/-/sittings/usage"
      :headers {"waymark-transcript-key" key}
      :body (wire/write-json (merge {:harness_session "hook-session"
                                     :input_tokens 1200 :output_tokens 40
                                     :cache_read_tokens 9000 :cache_write_tokens 300
                                     :turns 2}
                                    counts))}))

(deftest the-transcript-key-reports-usage-each-turn
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        seat (open-seat! eng (add-model! eng))
        sat (sit! h)
        key (get-in sat [:transcript :key])]
    (testing "a report lands on the open sitting and answers 200"
      (let [resp (report-with! h key {})
            doc (json resp)]
        (is (= 200 (:status resp)) (pr-str doc))
        (is (= (str (:sitting sat)) (:sitting doc)))
        (is (= (str (:id seat)) (:seat doc)))
        (is (= "open" (:state doc)))
        (is (= 1200 (get-in doc [:usage :input_tokens])))
        (is (= :open (:state (row-of eng :sitting (:sitting sat)))))))
    (testing "the same report again is no move, and still 200"
      (let [resp (report-with! h key {})]
        (is (= 200 (:status resp)) (pr-str (json resp)))
        (is (= 1200 (get-in (json resp) [:usage :input_tokens])))))
    (testing "a report that names no session is refused"
      (is (= 422 (:status (report-with! h key {:harness_session nil})))))
    (testing "a report after the close still lands, and leaves it closed"
      (is (= 200 (:status (close-with! h key))))
      (let [resp (report-with! h key {:input_tokens 1500})
            doc (json resp)]
        (is (= 200 (:status resp)) (pr-str doc))
        (is (= "closed" (:state doc)))
        (is (= 1500 (get-in doc [:usage :input_tokens])))))))

;; ── the seal and the purge (R-9) ────────────────────────────────────

(deftest the-sweep-seals-after-the-grace-and-drops-the-key
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        key (get-in sat [:transcript :key])
        _ (upload! h key (body-of run-lines))
        _ (later! at 60)
        _ (is (= 200 (:status (close! h))))]
    (testing "inside the grace a late Stop still lands"
      (later! at 120)
      (is (= 0 (:sealed (defs/sweep-seats! eng))))
      (is (= 200 (:status (upload! h key (body-of "main" 4 (last (chains run-lines))
                                                  [(line {:type "assistant"})]))))))
    (testing "7 · past the grace the sweep seals, and the key stops answering"
      (later! at 700)
      (is (= 1 (:sealed (defs/sweep-seats! eng))))
      (let [tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))]
        (is (= :sealed (:state tr)))
        (is (nil? (get-in tr [:data :key_hash])))
        (is (some? (get-in tr [:data :sealed_at])))
        (is (nil? (get-in tr [:data :gap])) "the last post came after the end"))
      (is (= 404 (:status (upload! h key (body-of run-lines))))))))

(deftest the-clock-sweep-seals-without-a-boot
  (testing "the :seat-clock pass alone seals a transcript past its grace"
    (let [at (clock)
          eng (fresh-engine at)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          sat (sit! h)
          key (get-in sat [:transcript :key])
          _ (upload! h key (body-of run-lines))
          _ (close! h)]
      (later! at 700)
      (is (= 1 (:sealed (defs/sweep-clock! eng))))
      (is (= :sealed (:state (first (rows-of eng :transcript
                                             {:sitting (:sitting sat)})))))
      (is (= 404 (:status (upload! h key (body-of run-lines))))))))

(deftest a-sitting-that-sent-nothing-says-so-when-sealed
  (testing "10 · No transcript was received."
    (let [at (clock)
          eng (fresh-engine at)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          sat (sit! h)]
      (close! h)
      (later! at 700)
      (defs/sweep-seats! eng)
      (is (= "No transcript was received."
             (get-in (first (rows-of eng :transcript {:sitting (:sitting sat)}))
                     [:data :gap]))))))

(deftest the-sweep-deletes-the-lines-after-the-seats-days
  (testing "14 · the lines go; the counts and the chains stay"
    (let [at (clock)
          eng (fresh-engine at)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:transcript_days 1})
          sat (sit! h)
          key (get-in sat [:transcript :key])
          _ (upload! h key (body-of run-lines))
          _ (close! h)
          _ (later! at 700)
          _ (defs/sweep-seats! eng)
          _ (later! at 86400)
          out (defs/sweep-seats! eng)
          tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))]
      (is (= 1 (:purged out)))
      (is (= :purged (:state tr)))
      (is (empty? (rows-of eng :transcript_entry {:transcript (str (:id tr))})))
      (is (= 4 (get-in tr [:data :lines])))
      (is (= (last (chains run-lines)) (get-in tr [:data :files 0 :chain]))))))

(deftest a-person-deletes-the-lines-and-a-seat-cannot
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        _ (upload! h (get-in sat [:transcript :key]) (body-of run-lines))
        _ (close! h)
        _ (later! at 700)
        _ (defs/sweep-seats! eng)
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
        agent (t/principal {:id "seat:x" :type :agent :display "x (seat)"})]
    (is (thrown? clojure.lang.ExceptionInfo
                 (inv/invoke! eng :transcript (str (:id tr)) :purge {}
                              {:principal agent}))
        "no grant can hold the purge")
    (let [out (inv/invoke! eng :transcript (str (:id tr)) :purge {}
                           {:principal person})]
      (transcripts/after-purge! eng (get (inv/resources eng) :transcript) :purge out)
      (is (= :purged (:state (row-of eng :transcript (:id tr)))))
      (is (empty? (rows-of eng :transcript_entry {:transcript (str (:id tr))}))))))

(deftest a-seats-purge-is-held-for-its-person
  ;; The router's own steps, in its order: the refusal it turns into a
  ;; held call, the row it mints, the person's Allow, and the two
  ;; wire-boundary effects it chains after every committed invoke.
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng))
        sat (sit! h)
        _ (upload! h (get-in sat [:transcript :key]) (body-of run-lines))
        _ (close! h)
        _ (later! at 700)
        _ (defs/sweep-seats! eng)
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
        tid (str (:id tr))
        agent (assoc (t/principal {:id "seat:x" :type :agent :display "x (seat)"})
                     :acts-for "colton")
        lines #(rows-of eng :transcript_entry {:transcript tid})
        held-rdef (get (inv/resources eng) :held_call)]
    (testing "a bare agent's purge is a hold, not a 409"
      (let [e (try (inv/invoke! eng :transcript tid :purge {} {:principal agent})
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (= :not-an-agent (some-> (:guard (ex-data e)) name keyword))
            (pr-str (ex-data e)))
        (is (holds/hold? :not-an-agent)
            "the guard's `:hold true` registered it when the module loaded")
        (is (delegation/hold-guard? (:guard (ex-data e)))
            "so the router mints a held call in place of the refusal")
        (is (= "colton" (delegation/hold-owner {:principal agent}))
            "and the call waits on the person the seat acts for")))
    (let [held (held/hold-door! eng {:kind :transcript :action :purge :id tid
                                     :body {} :caller "seat:x" :owner "colton"
                                     :why "not-an-agent"})
          hid (str (:id held))]
      (testing "a forged :within, naming a call nobody allowed, is refused"
        (is (thrown? clojure.lang.ExceptionInfo
                     (inv/invoke! eng :transcript tid :purge {}
                                  {:principal agent
                                   :within {:kind :held_call :action :allow
                                            :id hid}})))
        (is (= :sealed (:state (row-of eng :transcript tid))))
        (is (seq (lines)) "no line was deleted"))
      (testing "the person's Allow runs the purge, and the lines go"
        (let [out (inv/invoke! eng :held_call hid :allow {} {:principal person})]
          (transcripts/after-purge! eng held-rdef :allow
                                    (held/after-allow! eng held-rdef :allow out)))
        (is (= :purged (:state (row-of eng :transcript tid))))
        (is (= :done (:state (row-of eng :held_call hid))))
        (is (empty? (lines)))
        (is (= 4 (get-in (row-of eng :transcript tid) [:data :lines]))
            "the counts stay")))))

;; ── the seat's two fields ───────────────────────────────────────────

(deftest the-seat-says-what-it-keeps-and-for-how-long
  (let [eng (fresh-engine)
        seat (open-seat! eng (add-model! eng))
        row (row-of eng :seat (:id seat))
        restate (get-in (inv/resources eng) [:seat :actions :restate])]
    (is (= "fired" (get-in row [:data :keep_transcripts])))
    (is (= 30 (get-in row [:data :transcript_days])))
    (is (contains? (set (get-in restate [:edit :prefill])) :keep_transcripts))
    (is (contains? (set (get-in restate [:edit :prefill])) :transcript_days))))

;; ── the seat's inbox, and the sit's key for it ──────────────────────

(def ^:private an-inbox {:only {:meal ["accept"]}})

(defn- restate-seat! [eng seat model extra]
  (let [row (row-of eng :seat (:id seat))]
    (inv/invoke! eng :seat (str (:id seat)) :restate
                 (merge {:charter "Decide whether a meal belongs on the list."
                         :scope [{:kind "meal" :actions ["accept"]}]
                         :held_for [(:id model)]
                         :standing_ttl_seconds 604800
                         :cadence_seconds 3600
                         :budget_usd_per_week 5M
                         :sitting_budget_tokens 60000}
                        extra)
                 {:principal person
                  :if-match (inv/etag :seat (str (:id seat)) (:version row))})))

(defn- refusal
  "The problem ex-data of a refused write, or nil when it was served."
  [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e
         (let [d (ex-data e)]
           (if (:waymark10/problem d) d (throw e))))))

(deftest a-seat-states-its-inbox-and-keeps-it
  (let [eng (fresh-engine)
        model (add-model! eng)
        seat (open-seat! eng model)]
    (is (nil? (get-in (row-of eng :seat (:id seat)) [:data :inbox]))
        "absent is no inbox")
    (restate-seat! eng seat model {:inbox an-inbox})
    (is (= an-inbox (get-in (row-of eng :seat (:id seat)) [:data :inbox])))
    (is (contains? (set (get-in (inv/resources eng)
                                [:seat :actions :restate :edit :prefill]))
                   :inbox))))

(deftest an-inbox-naming-what-is-not-served-is-refused
  (testing "a kind this engine does not serve, at create"
    (let [eng (fresh-engine)
          p (refusal #(open-seat! eng (add-model! eng)
                                  {:inbox {:only {:nosuchkind []}}}))]
      (is (= :inbox-names-real-kinds (:guard p)))
      (is (str/includes? (str (:detail p)) "nosuchkind"))))
  (testing "an action its kind does not have, at restate"
    (let [eng (fresh-engine)
          model (add-model! eng)
          seat (open-seat! eng model {:inbox an-inbox})
          p (refusal #(restate-seat! eng seat model
                                     {:inbox {:only {:meal ["explode"]}}}))]
      (is (= :inbox-names-real-actions (:guard p)))
      (is (str/includes? (str (:detail p)) "explode"))
      (is (= an-inbox (get-in (row-of eng :seat (:id seat)) [:data :inbox]))
          "the refused restate leaves the inbox as it was"))))

(deftest the-sit-answers-an-inbox-key-for-a-seat-with-an-inbox
  (testing "a seat with an inbox"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox an-inbox})
          sat (sit! h)
          key (get-in sat [:inbox :key])]
      (is (= "https://work.test/api/-/sittings/inbox" (get-in sat [:inbox :url])))
      (is (re-matches #"[A-Za-z0-9_-]{22}" (str key)))
      (is (= "Waymark-Inbox-Key" (get-in sat [:inbox :header])))
      (is (= seats/inbox-how (get-in sat [:inbox :how])))
      (is (str/includes? (str (get-in sat [:inbox :how])) "wait="))
      (is (= "seat/inbox-feed.sh in ckopsa/waymark" (get-in sat [:inbox :client])))
      (is (= 200 (:status (h {:request-method :get :uri "/api/-/sittings/inbox"
                              :query-string "after=now"
                              :headers {(str/lower-case (get-in sat [:inbox :header])) key}})))
          "the header the sit names, with the key it answered, opens the inbox")
      (is (not (str/includes? (wire/write-json (:data (row-of eng :sitting (:sitting sat))))
                              (str key)))
          "the sitting keeps the hash, never the key")))
  (testing "a seat with none answers none"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng))
          sat (sit! h)]
      (is (nil? (:inbox sat))))))

(deftest the-inbox-key-finds-its-open-sitting-and-nothing-else
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox an-inbox})
        first-sat (sit! h)
        first-key (get-in first-sat [:inbox :key])
        second-sat (sit! h)
        second-key (get-in second-sat [:inbox :key])]
    (testing "a re-sit mints a different key"
      (is (string? first-key))
      (is (not= first-key second-key)))
    (testing "the live key finds the sitting"
      (is (= (str (:sitting second-sat))
             (str (:id (seats/inbox-sitting-by-key eng second-key))))))
    (testing "an old key, a wrong key and no key find nothing"
      (is (nil? (seats/inbox-sitting-by-key eng first-key)))
      (is (nil? (seats/inbox-sitting-by-key eng "bm9ib2R5LWhvbGRzLXRoaXM")))
      (is (nil? (seats/inbox-sitting-by-key eng nil))))
    (testing "the key dies when the sitting ends"
      (is (= 200 (:status (close! h))))
      (is (nil? (seats/inbox-sitting-by-key eng second-key))))))

(deftest reading-the-inbox-keeps-the-sittings-lease-alive
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox an-inbox})
        sat (sit! h)
        key (get-in sat [:inbox :key])
        read! #(:status (h {:request-method :get :uri "/api/-/sittings/inbox"
                            :query-string "after=now"
                            :headers {"waymark-inbox-key" key}}))]
    (testing "a reader every 1200 s outlives 1.5x the 3600 s lease"
      (dotimes [_ 6]
        (is (= 200 (read!)))
        (later! at 1200))
      (is (= "open" (name (:state (row-of eng :sitting (:sitting sat))))))
      (is (= (str (:sitting sat))
             (str (:id (seats/inbox-sitting-by-key eng key))))))
    (testing "a reader that stops lets the lease lapse"
      (later! at 3600)
      (is (= 401 (read!))))))

;; ── the outside feed, and the sit's token for it (spec-seat.md R-16.7) ─

(def ^:private a-feed "https://inbox.test/feed/scribe-one")

(def ^:private a-secret "feed-signing-secret-01")

(defn- subscribe!
  "The outside inbox's subscription, with the secret it proves itself by."
  [eng]
  (:row (inv/create! eng :subscription
                     {:url "https://inbox.test/events" :secret a-secret}
                     {:principal person})))

(defn- verify!
  "The outside inbox's ask at the key check door; → the parsed answer."
  [h key]
  (json (h {:request-method :post :uri "/api/-/seats/verify"
            :headers {"waymark-subscription-secret" a-secret}
            :body (wire/write-json {:key key})})))

(deftest the-sit-answers-a-feed-only-for-a-seat-with-a-feed-url
  (testing "a seat with a feed and an inbox"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox an-inbox :feed_url a-feed})
          sat (sit! h)
          token (get-in sat [:feed :token])]
      (is (= a-feed (get-in sat [:feed :url])))
      (is (re-matches #"[A-Za-z0-9_-]{22}" (str token)))
      (is (= "2026-09-27T09:35:00Z" (get-in sat [:feed :expires_at]))
          "35 minutes after the sit")
      (is (str/includes? (str (get-in sat [:feed :note])) a-feed))
      (is (not (str/includes? (wire/write-json (:data (row-of eng :sitting (:sitting sat))))
                              (str token)))
          "the sitting keeps the hash, never the token")
      (testing "and the inbox answer is what it was"
        (is (= "https://work.test/api/-/sittings/inbox" (get-in sat [:inbox :url])))
        (is (re-matches #"[A-Za-z0-9_-]{22}" (str (get-in sat [:inbox :key]))))
        (is (not= token (get-in sat [:inbox :key]))))))
  (testing "a seat with none answers none"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox an-inbox})
          sat (sit! h)]
      (is (nil? (:feed sat)))
      (is (string? (get-in sat [:inbox :key]))))))

(deftest the-key-check-door-admits-a-feed-token-and-no-other-door-does
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox an-inbox :feed_url a-feed})
        _ (subscribe! eng)
        first-token (get-in (sit! h) [:feed :token])
        second-token (get-in (sit! h) [:feed :token])]
    (testing "a re-sit mints a different token, and the one in use still answers"
      (is (string? first-token))
      (is (not= first-token second-token))
      (is (= {:live true :seat "scribe-one"} (verify! h first-token))))
    (testing "the live token answers the seat's name, as its key does"
      (is (= {:live true :seat "scribe-one"} (verify! h second-token)))
      (is (= {:live true :seat "scribe-one"} (verify! h a-key))))
    (testing "every other door refuses it"
      (is (nil? (seats/seat-by-key eng second-token)))
      (is (nil? (seats/inbox-sitting-by-key eng second-token)))
      (is (not= 200 (:status (h {:request-method :post
                                 :uri "/api/-/sittings/close"
                                 :headers {"waymark-seat-key" second-token}
                                 :body (wire/write-json
                                        {:input_tokens 1 :output_tokens 1
                                         :cache_read_tokens 0
                                         :cache_write_tokens 0
                                         :turns 1})}))))
      (is (= {:live true :seat "scribe-one"} (verify! h second-token))
          "and the refused close ended nothing"))
    (testing "it stops at its end, with the sitting still open"
      (later! at 2101)
      (is (= {:live false :seat nil} (verify! h second-token))))))

(deftest the-feed-token-dies-when-the-sitting-ends
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:feed_url a-feed})
        _ (subscribe! eng)
        token (get-in (sit! h) [:feed :token])]
    (is (= {:live true :seat "scribe-one"} (verify! h token)))
    (is (= 200 (:status (close! h))))
    (is (= {:live false :seat nil} (verify! h token)))))

(deftest a-feed-token-past-half-its-life-is-answered-the-next-one
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:feed_url a-feed})
        _ (subscribe! eng)
        sat (sit! h)
        token (get-in sat [:feed :token])]
    (testing "with more than half its life left it is answered no next one"
      (later! at 1000)
      (is (= {:live true :seat "scribe-one"} (verify! h token)))
      (is (= {:live true :seat "scribe-one"} (verify! h a-key))))
    (later! at 100)
    (let [answer (verify! h token)
          next-token (:next_token answer)]
      (testing "past the half the answer carries the next token and its end"
        (is (true? (:live answer)))
        (is (= "scribe-one" (:seat answer)))
        (is (re-matches #"[A-Za-z0-9_-]{22}" (str next-token)))
        (is (not= token next-token))
        (is (= "2026-09-27T09:53:20Z" (:next_expires_at answer))
            "35 minutes after the ask")
        (is (not (str/includes? (wire/write-json (:data (row-of eng :sitting (:sitting sat))))
                                (str next-token)))
            "the sitting keeps the hash, never the token"))
      (testing "the seat's key renews nothing"
        (is (= {:live true :seat "scribe-one"} (verify! h a-key))))
      (testing "both answer until the old one's end, so there is no gap"
        (later! at 900)
        (is (true? (:live (verify! h token))))
        (is (= {:live true :seat "scribe-one"} (verify! h next-token))))
      (testing "the old one stops at its own end, and the next one goes on"
        (later! at 101)
        (is (= {:live false :seat nil} (verify! h token)))
        (is (= {:live true :seat "scribe-one"} (verify! h next-token))))
      (testing "a closed sitting ends every token it minted"
        (is (= 200 (:status (close! h))))
        (is (= {:live false :seat nil} (verify! h next-token)))))))

(deftest a-same-session-re-sit-leaves-a-streaming-token-valid
  (let [at (clock)
        eng (fresh-engine at)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:feed_url a-feed})
        _ (subscribe! eng)
        streaming (get-in (sit! h) [:feed :token])
        _ (later! at 60)
        resat (get-in (sit! h) [:feed :token])]
    (is (not= streaming resat))
    (testing "the token in use answers after the re-sit, beside the new one"
      (is (= {:live true :seat "scribe-one"} (verify! h streaming)))
      (is (= {:live true :seat "scribe-one"} (verify! h resat))))
    (testing "each stops at its own end"
      (later! at 2041)
      (is (= {:live false :seat nil} (verify! h streaming)))
      (is (true? (:live (verify! h resat))))
      (later! at 60)
      (is (= {:live false :seat nil} (verify! h resat))))))

(deftest the-key-check-answers-the-inbox-through-the-gate
  ;; production's shape, end to end: the engine requires auth, the
  ;; subscription names a secret row by its bare id, the owner entered
  ;; the row's value, and the inbox holds that value and no bearer
  (let [at (clock)
        eng (engine/engine {:storage (memory/storage)
                            :resources [fx/meal]
                            :now-fn (fn [] @at)
                            :oidc {:issuer issuer :audience audience :jwks jwks
                                   :app-url "https://app.test/"
                                   :delegate-clients {"connector" "Claude"}
                                   :rp {:client-id "transcript-test"
                                        :client-secret "shh"
                                        :app-url "https://app.test"
                                        :session-secret "a-32-byte-session-secret-for-test!!"
                                        :token-endpoint "https://idp.test/token"
                                        :require-auth? true}}})
        h ((rp/wrap-handler eng) (engine/handler eng))
        _ (open-seat! eng (add-model! eng) {:feed_url a-feed})
        {sec :row} (inv/create! eng :secret {:name "WAYMARK_INBOX_TEST_SECRET"}
                                {:principal person})
        ref (str (:id sec))
        value "inbox-row-value-02"
        _ (inv/invoke! eng :secret ref :replace {:value value}
                       {:principal person
                        :if-match (inv/etag :secret ref (:version sec))})
        _ (inv/create! eng :subscription
                       {:url "https://inbox.test/events" :secret ref}
                       {:principal person})
        token (get-in (sit! h) [:feed :token])
        ask (fn [headers key]
              (h {:request-method :post :uri "/api/-/seats/verify"
                  :headers headers
                  :body (wire/write-json {:key key})}))
        inbox {"waymark-subscription-secret" value}]
    (testing "the subscription keeps the reference, and the deliverer's
              signing key for it is the row's value: the key the door
              compares"
      (let [[sub :as subs] (rows-of eng :subscription {:state :active})]
        (is (= 1 (count subs)))
        (is (= ref (get-in sub [:data :secret])))
        (is (= value (webhooks/signing-key eng sub)))))
    (testing "the inbox's secret opens the door with no bearer"
      (let [resp (ask inbox a-key)]
        (is (= 200 (:status resp)))
        (is (= {:live true :seat "scribe-one"} (json resp)))))
    (testing "and the feed token answers as the seat's key does"
      (is (string? token))
      (let [resp (ask inbox token)]
        (is (= 200 (:status resp)))
        (is (= {:live true :seat "scribe-one"} (json resp)))))
    (testing "a caller with no secret is refused by the door, in its sentence"
      (doseq [headers [{} {"waymark-subscription-secret" ref}]]
        (let [resp (ask headers a-key)]
          (is (= 401 (:status resp)))
          (is (= "No active subscription answers this secret."
                 (:detail (json resp)))))))))

(deftest the-engine-redacts-the-sittings-feed-token
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:feed_url a-feed})
        sat (sit! h)
        key (get-in sat [:transcript :key])
        token (str (get-in sat [:feed :token]))
        leaky (line {:type "assistant"
                     :message {:role "assistant"
                               :content (str "feed " token " here")}})
        r (upload! h key (body-of [leaky]))
        tr (first (rows-of eng :transcript {:sitting (:sitting sat)}))
        entry (first (rows-of eng :transcript_entry {:transcript (str (:id tr))}))]
    (is (= 200 (:status r)))
    (is (not (str/includes? (get-in entry [:data :raw]) token)))
    (is (= 1 (get-in tr [:data :engine_redactions])))))

;; ── the inbox door (spec-seat.md R-12.38) ───────────────────────────

(def ^:private a-tail
  "Meals accepted, and every move of a model, which the seat's grant
  (meal only) cannot read."
  {:only {:meal ["accept"] :model []}})

(defn- tail!
  ([h key] (tail! h key {}))
  ([h key params]
   (h {:request-method :get :uri "/api/-/sittings/inbox"
       :query-string (str/join "&" (map (fn [[k v]] (str (name k) "=" v)) params))
       :headers (cond-> {} key (assoc "waymark-inbox-key" key))})))

(defn- lines-of [resp]
  (mapv wire/read-json (remove str/blank? (str/split-lines (str (:body resp))))))

(defn- meal! [eng name']
  (:row (inv/create! eng :meal {:name name' :themes []} {:principal person})))

(defn- move! [eng meal action]
  (inv/invoke! eng :meal (str (:id meal)) action {} {:principal person}))

(defn- tailing! []
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox a-tail})]
    [eng h (get-in (sit! h) [:inbox :key])]))

(deftest the-inbox-door-serves-what-the-inbox-names
  (let [[eng h key] (tailing!)
        soup (meal! eng "Soup")
        _ (move! eng soup :accept)
        _ (move! eng soup :retire)
        _ (inv/create! eng :model
                       {:name "t-model-2" :display "T 2"
                        :vendor "anthropic" :tier "strong"
                        :price_input_per_mtok 3M :price_output_per_mtok 15M
                        :price_cache_read_per_mtok 0.3M :price_cache_write_per_mtok 3.75M}
                       {:principal person})
        resp (tail! h key)
        lines (lines-of resp)]
    (testing "exactly the accepted meal: no create, no retire, no model"
      (is (= 200 (:status resp)))
      (is (= [{:kind "meal" :id (str (:id soup)) :action "accept"
               :from "suggested" :to "on_list"}]
             (mapv #(select-keys % [:kind :id :action :from :to]) lines)))
      (is (integer? (:event (first lines))))
      (is (string? (:at (first lines)))))
    (testing "`after` resumes past the events already read"
      (let [after (:event (first lines))]
        (is (empty? (lines-of (tail! h key {:after after}))))
        (let [stew (meal! eng "Stew")
              _ (move! eng stew :accept)
              more (lines-of (tail! h key {:after after}))]
          (is (= [(str (:id stew))] (mapv :id more))))))
    (testing "an unreadable `after` or `wait` is refused"
      (is (= 422 (:status (tail! h key {:after "soon"}))))
      (is (= 422 (:status (tail! h key {:wait 26})))))))

(deftest after-now-begins-a-tail-at-the-present
  (let [[eng h key] (tailing!)
        soup (meal! eng "Soup")
        _ (move! eng soup :accept)
        resp (tail! h key {:after "now" :wait 25})
        newest (some (fn [[k v]] (when (= "waymark-inbox-after" (str/lower-case (name k))) v))
                     (:headers resp))]
    (testing "an empty body at once, and the newest event's id"
      (is (= 200 (:status resp)))
      (is (= "" (str (:body resp))))
      (is (re-matches #"\d+" (str newest)))
      (is (<= (:event (first (lines-of (tail! h key)))) (parse-long (str newest)))
          "the accepted meal is behind it"))
    (testing "a tail from there reads only what lands later"
      (is (empty? (lines-of (tail! h key {:after newest}))))
      (let [stew (meal! eng "Stew")
            _ (move! eng stew :accept)]
        (is (= [(str (:id stew))] (mapv :id (lines-of (tail! h key {:after newest})))))))
    (testing "no `after` still reads from the sitting's start"
      (is (= (str (:id soup)) (:id (first (lines-of (tail! h key)))))))
    (testing "a log that does not settle is 503 and names no cursor, never 0"
      (with-redefs [store/settled-transitions (fn [& _] nil)]
        (let [resp (tail! h key {:after "now"})]
          (is (= 503 (:status resp)))
          (is (not-any? #(= "waymark-inbox-after" (str/lower-case (name %)))
                        (keys (:headers resp)))))
        (is (= 200 (:status (tail! h key)))
            "the sitting's own start needs no settled read")))))

(deftest the-inbox-door-hears-what-a-narrowed-scope-reads
  (testing "a filtered entry admits a matching row's event and refuses
            one that does not match"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng)
                        {:scope [{:kind "meal" :actions ["accept"]
                                  :filter {:state "on_list"}}]
                         :inbox a-tail})
          key (get-in (sit! h) [:inbox :key])
          soup (meal! eng "Soup")
          stew (meal! eng "Stew")
          _ (move! eng soup :accept)
          _ (move! eng stew :accept)
          _ (move! eng stew :retire)]
      (is (= [(str (:id soup))] (mapv :id (lines-of (tail! h key))))
          "the retired stew has left the filter, so its accept is dropped")))
  (testing "an ids entry admits only those ids"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          soup (meal! eng "Soup")
          stew (meal! eng "Stew")
          _ (open-seat! eng (add-model! eng)
                        {:scope [{:kind "meal" :actions ["accept"]
                                  :ids [(str (:id soup))]}]
                         :inbox a-tail})
          key (get-in (sit! h) [:inbox :key])
          _ (move! eng soup :accept)
          _ (move! eng stew :accept)]
      (is (= [(str (:id soup))] (mapv :id (lines-of (tail! h key)))))))
  (testing "an unfiltered entry beside a narrowed one admits every row"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng)
                        {:scope [{:kind "meal" :actions ["accept"]
                                  :filter {:state "retired"}}
                                 {:kind "meal" :actions ["accept"]}]
                         :inbox a-tail})
          key (get-in (sit! h) [:inbox :key])
          soup (meal! eng "Soup")
          stew (meal! eng "Stew")
          _ (move! eng soup :accept)
          _ (move! eng stew :accept)]
      (is (= [(str (:id soup)) (str (:id stew))]
             (mapv :id (lines-of (tail! h key))))))))

(deftest the-inbox-door-waits-for-an-event
  (let [[eng h key] (tailing!)
        soup (meal! eng "Soup")
        started (System/nanoTime)
        _ (future (Thread/sleep 300) (move! eng soup :accept))
        lines (lines-of (tail! h key {:wait 10}))]
    (testing "an event ends the wait early"
      (is (= ["accept"] (mapv :action lines)))
      (is (< (- (System/nanoTime) started) 8000000000)))
    (testing "the wait runs out empty"
      (let [started (System/nanoTime)
            resp (tail! h key {:after (:event (first lines)) :wait 1})]
        (is (= 200 (:status resp)))
        (is (empty? (lines-of resp)))
        (is (>= (- (System/nanoTime) started) 900000000))))))

(deftest the-inbox-door-refuses-a-key-it-cannot-place
  (let [[_ h key] (tailing!)]
    (is (= 401 (:status (tail! h nil))))
    (is (= 401 (:status (tail! h "bm9ib2R5LWhvbGRzLXRoaXM"))))
    (is (= 200 (:status (tail! h key))))
    (is (= 200 (:status (close! h))))
    (let [resp (tail! h key)]
      (is (= 401 (:status resp)))
      (is (str/includes? (str (:body resp)) "No open sitting answers this inbox key.")))))

;; ── the door keeps to the seat's domain, and names who moved ────────

;; tr_ask keeps a domain's NAME as a ticket does: absent counts as
;; factory.
(def ^:private tr-ask
  (r/resource
   {:kind :tr_ask
    :plural "tr_asks"
    :states [:draft :open]
    :initial :draft
    :terminal #{:open}
    :summary "{data.name} · {state}"
    :schema [:map
             [:name [:string {:min 1 :max 40}]]
             [:domain {:optional true
                       :not-a-ref "A domain's name, not a row id."}
              [:maybe [:string {:max 40}]]]]
    :filterable {:state #{:eq :in} :domain #{:eq}}
    :actions {:groom {:from #{:draft} :to :open
                      :safety {:idempotent true :reversible false
                               :confirm false
                               :one-way "Groomed is history."}}}
    :absent-as {:domain "factory"}}))

(def ^:private hears-asks
  "A seat that reads asks whole and hears each groom."
  {:scope [{:kind "tr_ask" :actions ["groom"]}]
   :inbox {:only {:tr_ask ["groom"]}}})

(defn- asks-engine []
  (let [at (clock)]
    (engine/engine {:storage (memory/storage)
                    :resources [fx/meal tr-ask]
                    :now-fn (fn [] @at)
                    :oidc {:issuer issuer :audience audience :jwks jwks
                           :app-url "https://app.test/"
                           :delegate-clients {"connector" "Claude"}}})))

(defn- groomed!
  "An ask born with `data` and groomed by `who`; → its id."
  [eng data who]
  (let [ask (:row (inv/create! eng :tr_ask data {:principal person}))]
    (inv/invoke! eng :tr_ask (str (:id ask)) :groom {} {:principal who})
    (str (:id ask))))

(defn- as-seat [seat]
  (t/principal {:id (str "seat:" (:id seat)) :type :agent :display "a seat"}))

(deftest the-inbox-door-keeps-to-the-seats-domain
  (testing "a household seat hears a household ask and not a factory one"
    (let [eng (asks-engine)
          h (engine/handler eng)
          house (:row (inv/create! eng :domain
                                   {:name "household"
                                    :charter "Keep the house running."
                                    :budget_usd_per_week 40M}
                                   {:principal person}))
          _ (open-seat! eng (add-model! eng) (assoc hears-asks :domain (:id house)))
          key (get-in (sit! h) [:inbox :key])
          ours (groomed! eng {:name "ours" :domain "household"} person)
          _ (groomed! eng {:name "theirs" :domain "factory"} person)
          _ (groomed! eng {:name "unstamped"} person)]
      (is (= [ours] (mapv :id (lines-of (tail! h key)))))))
  (testing "a seat with no domain is in factory, and hears an unstamped ask"
    (let [eng (asks-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) hears-asks)
          key (get-in (sit! h) [:inbox :key])
          _ (groomed! eng {:name "theirs" :domain "household"} person)
          stamped (groomed! eng {:name "stamped" :domain "factory"} person)
          unstamped (groomed! eng {:name "unstamped"} person)]
      (is (= [stamped unstamped] (mapv :id (lines-of (tail! h key))))))))

(deftest the-inbox-door-leaves-out-the-seats-own-moves-and-names-who-moved
  (let [eng (asks-engine)
        h (engine/handler eng)
        model (add-model! eng)
        seat (open-seat! eng model hears-asks)
        other (:row (inv/create! eng :seat
                                 {:name "scribe-two"
                                  :charter "Groom what the house asks for."
                                  :scope (:scope hears-asks)
                                  :held_for [(:id model)]
                                  :standing_ttl_seconds 604800
                                  :cadence_seconds 3600
                                  :budget_usd_per_week 5M
                                  :sitting_budget_tokens 60000}
                                 {:principal person}))
        key (get-in (sit! h) [:inbox :key])
        _ (groomed! eng {:name "mine"} (as-seat seat))
        theirs (groomed! eng {:name "theirs"} (as-seat other))
        hers (groomed! eng {:name "hers"} person)
        lines (lines-of (tail! h key))]
    (testing "the seat's own groom is left out; another seat's and a person's are not"
      (is (= [theirs hers] (mapv :id lines))))
    (testing "each line names who moved"
      (is (= (str "seat:" (:id other)) (:actor (first lines))))
      (is (= "scribe-two" (:actor_name (first lines))))
      (is (= "colton" (:actor (second lines))))
      (is (= "Colton Kopsa" (:actor_name (second lines)))))))

;; ── the held calls a seat filed itself (ticket bc8bc367) ───────────

(deftest an-inbox-hears-the-held-calls-its-seat-filed-and-no-other
  (let [eng (asks-engine)
        h (engine/handler eng)
        model (add-model! eng)
        reads-calls [{:kind "held_call" :actions []}]
        seat (open-seat! eng model {:scope reads-calls
                                    :inbox {:held_call "own"}})
        other (:row (inv/create! eng :seat
                                 {:name "scribe-two"
                                  :charter "Groom what the house asks for."
                                  :scope reads-calls
                                  :inbox {:held_call "own"}
                                  :held_for [(:id model)]
                                  :standing_ttl_seconds 604800
                                  :cadence_seconds 3600
                                  :budget_usd_per_week 5M
                                  :sitting_budget_tokens 60000}
                                 {:principal person}))
        key (get-in (sit! h) [:inbox :key])
        held! (fn [s]
                (str (:id (held/hold-door! eng {:kind "meal" :action "create"
                                                :body {:name "Ramen" :themes []}
                                                :caller (seats/sitter-id s)
                                                :owner (str (:id person))
                                                :why "The seat wants a meal on the list."}))))
        mine (held! seat)
        theirs (held! other)
        _ (inv/invoke! eng :held_call mine :refuse {:reason "Not this one."}
                       {:principal person})
        _ (inv/invoke! eng :held_call theirs :refuse {:reason "Not this one."}
                       {:principal person})
        lines (lines-of (tail! h key))]
    (testing "the seat hears its own call born and refused, and nothing of the other seat's"
      (is (= [[mine "create"] [mine "refuse"]]
             (mapv (juxt :id :action) lines))))
    (testing "its pull hears every action of held_call, narrowed by its sitter"
      (is (= [{:kinds ["held_call"] :actions nil
               :filter {:caller (seats/sitter-id seat)}}]
             (mapv #(select-keys % [:kinds :actions :filter])
                   (seats/inbox-subscriptions seat)))))))

(deftest an-inbox-hears-the-allow-and-the-land-of-its-seats-own-held-call
  (let [eng (asks-engine)
        h (engine/handler eng)
        model (add-model! eng)
        reads-calls [{:kind "held_call" :actions []}]
        seat (open-seat! eng model {:scope reads-calls
                                    :inbox {:held_call "own"}})
        other (:row (inv/create! eng :seat
                                 {:name "scribe-two"
                                  :charter "Groom what the house asks for."
                                  :scope reads-calls
                                  :inbox {:held_call "own"}
                                  :held_for [(:id model)]
                                  :standing_ttl_seconds 604800
                                  :cadence_seconds 3600
                                  :budget_usd_per_week 5M
                                  :sitting_budget_tokens 60000}
                                 {:principal person}))
        key (get-in (sit! h) [:inbox :key])
        held-rdef (get (inv/resources eng) :held_call)
        held! (fn [s]
                (str (:id (held/hold-door! eng {:kind "meal" :action "create"
                                                :body {:name "Ramen" :themes []}
                                                :caller (seats/sitter-id s)
                                                :owner (str (:id person))
                                                :why "The seat wants a meal on the list."}))))
        allow! (fn [hid]
                 (held/after-allow! eng held-rdef :allow
                                    (inv/invoke! eng :held_call hid :allow {}
                                                 {:principal person})))
        mine (held! seat)
        theirs (held! other)
        _ (allow! mine)
        _ (allow! theirs)
        lines (lines-of (tail! h key))]
    (testing "the allow's replay lands the seat's own call"
      (is (= :done (:state (row-of eng :held_call mine)))))
    (testing "the seat hears its own call born, allowed and landed, and nothing of the other seat's"
      (is (= [[mine "create"] [mine "allow"] [mine "land"]]
             (mapv (juxt :id :action) lines))))))

;; ── the inbox's cues (ticket ab77e635) ──────────────────────────────

(defn- cue [note & [more]]
  (merge {:kind "tr_ask" :actions ["groom"] :note note} more))

(deftest a-cue-naming-what-the-kind-does-not-have-is-refused
  (let [eng (asks-engine)
        model (add-model! eng)
        refused (fn [c] (refusal #(open-seat! eng model {:inbox {:cues [c]}})))]
    (testing "a kind this engine does not serve"
      (let [p (refused (cue "n" {:kind "nosuchkind"}))]
        (is (= :inbox-names-real-kinds (:guard p)))
        (is (str/includes? (str (:detail p)) "nosuchkind"))))
    (testing "an action its kind does not have"
      (let [p (refused (cue "n" {:actions ["explode"]}))]
        (is (= :inbox-names-real-actions (:guard p)))
        (is (str/includes? (str (:detail p)) "explode"))))
    (testing "a filter on a field the kind does not declare filterable"
      (let [p (refused (cue "n" {:filter {:name "ours"}}))]
        (is (= :inbox-cues-filter-declared-fields (:guard p)))
        (is (str/includes? (str (:detail p)) "name"))))
    (testing "a note past 280 characters"
      (is (some? (refused (cue (apply str (repeat 281 "n")))))))
    (testing "more than 20 cues"
      (is (some? (refusal #(open-seat! eng model
                                       {:inbox {:cues (vec (repeat 21 (cue "n")))}})))))))

(deftest the-inbox-door-attaches-the-cues-that-match
  (testing "the notes of every matching cue, in the cues' order"
    (let [eng (asks-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng)
                        (assoc-in hears-asks [:inbox :cues]
                                  [(cue "A factory ask: groom it." {:filter {:domain "factory"}})
                                   (cue "A household ask." {:filter {:domain "household"}})
                                   (cue "Every move of an ask." {:actions []})
                                   {:kind "meal" :actions [] :note "A meal moved."}]))
          key (get-in (sit! h) [:inbox :key])
          stamped (groomed! eng {:name "stamped" :domain "factory"} person)
          unstamped (groomed! eng {:name "unstamped"} person)
          lines (lines-of (tail! h key))]
      (is (= [stamped unstamped] (mapv :id lines))
          "the cues do not change what the door serves")
      (is (= "A factory ask: groom it. · Every move of an ask." (:cue (first lines))))
      (is (= "Every move of an ask." (:cue (second lines)))
          "a row that stores no domain is under no domain filter")))
  (testing "a line that no cue matches has no cue"
    (let [eng (asks-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng)
                        (assoc-in hears-asks [:inbox :cues]
                                  [(cue "A factory ask: groom it." {:filter {:domain "factory"}})]))
          key (get-in (sit! h) [:inbox :key])
          unstamped (groomed! eng {:name "unstamped"} person)
          lines (lines-of (tail! h key))]
      (is (= [unstamped] (mapv :id lines)))
      (is (not (contains? (first lines) :cue))))))

(deftest a-cue-with-no-note-shows-the-default-sentence
  (let [eng (asks-engine)
        h (engine/handler eng)
        seat (open-seat! eng (add-model! eng)
                         (assoc-in hears-asks [:inbox :cues]
                                   [{:kind "tr_ask" :actions ["groom"]}
                                    {:kind "tr_ask" :actions []}]))
        key (get-in (sit! h) [:inbox :key])
        plain (groomed! eng {:name "plain"} person)
        lines (lines-of (tail! h key))]
    (is (some? (:id seat)) "a cue with no note passes the schema")
    (is (= [plain] (mapv :id lines)))
    (is (= (str "A tr_ask arrived by groom: it may wait on your tap."
                " · A tr_ask moved: it may wait on your tap.")
           (:cue (first lines))))))

(deftest a-cue-note-names-the-row-that-moved
  (let [eng (asks-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng)
                      (assoc-in hears-asks [:inbox :cues]
                                [(cue "The ask {data.name} is {state}; {data.nosuch} stays a dash.")]))
        key (get-in (sit! h) [:inbox :key])
        plain (groomed! eng {:name "plain"} person)
        lines (lines-of (tail! h key))]
    (is (= [plain] (mapv :id lines)))
    (is (re-matches #"The ask plain is [A-Z][a-z ]+; — stays a dash\." (str (:cue (first lines))))
        "a note's holes fill from the row as a :summary template's do (ticket 79b29c3e)")))

;; ── the default inbox, and the keys a re-sit keeps (epic 3ad250ef) ──

(def ^:private reads-seats
  "A scope that reads the `seat` kind whole: this engine serves no
  `ticket`, so `seat` is the kind of the default inbox it can show."
  [{:kind "meal" :actions ["accept"]}
   {:kind "seat" :actions ["restate"]}])

(defn- sit-as!
  "Sit through a fresh connector session, as the harness session
  `session`; → the sit's answer."
  [h session]
  (doc-of (tool h (with-session (initialize! h)) "waymark_sit"
                {:key a-key :session session})))

(deftest an-interactive-seat-has-an-inbox-by-default
  (testing "an interactive seat with no inbox is answered a key, and its door serves the default kinds"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          seat (open-seat! eng (add-model! eng) {:mode "interactive" :scope reads-seats})
          sat (sit! h)
          key (get-in sat [:inbox :key])
          soup (meal! eng "Soup")
          _ (move! eng soup :accept)
          resp (tail! h key {:after 0})
          lines (lines-of resp)]
      (is (nil? (get-in (row-of eng :seat (:id seat)) [:data :inbox]))
          "the default is derived, nothing is stored")
      (is (= "https://work.test/api/-/sittings/inbox" (get-in sat [:inbox :url])))
      (is (re-matches #"[A-Za-z0-9_-]{22}" (str key)))
      (is (= 200 (:status resp)))
      (is (some #(and (= "seat" (:kind %)) (= (str (:id seat)) (:id %))) lines)
          "the seat's own moves are in the default inbox")
      (is (not-any? #(= "meal" (:kind %)) lines)
          "a kind the default does not name is not served")))
  (testing "a fired seat with no inbox is answered none"
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:scope reads-seats})
          sat (sit! h)]
      (is (= "fired" (:mode sat)))
      (is (nil? (:inbox sat))))))

(deftest cues-alone-keep-the-default-inbox
  (let [eng (fresh-engine)
        h (engine/handler eng)
        cues [{:kind "seat" :actions [] :note "A seat moved."}]
        seat (open-seat! eng (add-model! eng) {:mode "interactive" :scope reads-seats
                                               :inbox {:cues cues}})
        key (get-in (sit! h) [:inbox :key])
        lines (lines-of (tail! h key {:after 0}))
        ours (filter #(and (= "seat" (:kind %)) (= (str (:id seat)) (:id %))) lines)]
    (is (= {:cues cues} (get-in (row-of eng :seat (:id seat)) [:data :inbox]))
        "the default `only` is derived, nothing is stored")
    (is (seq ours) "the default kinds are still served")
    (is (every? #(= "A seat moved." (:cue %)) ours))))

(deftest a-same-session-re-sit-keeps-the-earlier-inbox-key
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox an-inbox})
        first-sat (sit-as! h "harness-1")
        first-key (get-in first-sat [:inbox :key])
        second-sat (sit-as! h "harness-1")
        second-key (get-in second-sat [:inbox :key])]
    (testing "the re-sit reuses the sitting and mints a different key"
      (is (= (:sitting first-sat) (:sitting second-sat)))
      (is (string? first-key))
      (is (not= first-key second-key)))
    (testing "both keys find the sitting"
      (is (= (str (:sitting first-sat))
             (str (:id (seats/inbox-sitting-by-key eng first-key)))))
      (is (= (str (:sitting first-sat))
             (str (:id (seats/inbox-sitting-by-key eng second-key))))))
    (testing "the sitting keeps the hashes, never a key"
      (let [data (wire/write-json (:data (row-of eng :sitting (:sitting second-sat))))]
        (is (not (str/includes? data (str first-key))))
        (is (not (str/includes? data (str second-key))))))
    (testing "every key dies when the sitting ends"
      (is (= 200 (:status (close! h))))
      (is (nil? (seats/inbox-sitting-by-key eng first-key)))
      (is (nil? (seats/inbox-sitting-by-key eng second-key))))))

;; ── the inbox hint (ticket ca540029) ────────────────────────────────

(def ^:private hinted-inbox
  {:only {:meal ["accept"]}
   :cues [{:kind "meal" :actions ["accept"] :note "A meal is on the list."}]})

(defn- hint-of [result] (:inbox_hint result))

(defn- hint-part? [part] (str/starts-with? (str (:text part)) "inbox_hint: "))

(defn- hinting!
  "A seat whose inbox hears accepted meals, sat through the connector;
  → [eng h session-headers sit-answer]."
  []
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox hinted-inbox})
        sid (with-session (initialize! h))]
    [eng h sid (doc-of (tool h sid "waymark_sit" {:key a-key}))]))

(defn- ask! [h sid] (tool h sid "waymark_query" {:kind "meal" :rows "none"}))

(deftest a-sitter-hears-its-inbox-grow
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (hinting!)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (move! eng soup :accept)
      (testing "one new event, with its cue and the door to pull the rest"
        (let [r (ask! h sid)
              hint (hint-of r)]
          (is (= {:new 1
                  :top {:kind "meal" :id (str (:id soup)) :cue "A meal is on the list."}
                  :pull "Call waymark_inbox to read what is new."}
                 (update hint :top dissoc :summary))
              "an MCP answer names no HTTP path a connector cannot reach")
          (is (not (str/includes? (str (:pull hint)) "/api/")))
          (is (hint-part? (last (:content r))) "the model reads it as a last part")
          (is (not (hint-part? (first (:content r)))) "the answer itself comes first")))
      (testing "nothing new, no hint"
        (let [r (ask! h sid)]
          (is (nil? (hint-of r)))
          (is (not-any? hint-part? (:content r)))))
      (testing "the count grows, and the hint names the newest"
        (move! eng tea :accept)
        (let [hint (hint-of (ask! h sid))]
          (is (= 2 (:new hint)))
          (is (= (str (:id tea)) (get-in hint [:top :id]))))))))

(deftest a-hint-is-fixed-in-size
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (hinting!)]
      (doseq [n (range 5)]
        (move! eng (meal! eng (str "Dish " n)) :accept))
      (let [hint (hint-of (ask! h sid))]
        (is (= 5 (:new hint)))
        (is (= #{:new :top :pull} (set (keys hint))) "never the list")
        (is (every? #{:kind :id :summary :cue} (keys (:top hint))))
        (is (every? #(<= (count (str %)) 200) (vals (:top hint))))))))

(deftest pulling-the-inbox-quiets-the-hint
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid sat] (hinting!)
          key (get-in sat [:inbox :key])
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (move! eng soup :accept)
      (is (= 200 (:status (tail! h key))))
      (testing "after the pull, no hint"
        (is (nil? (hint-of (ask! h sid)))))
      (testing "until something new arrives, counted from the pull"
        (move! eng tea :accept)
        (let [hint (hint-of (ask! h sid))]
          (is (= 1 (:new hint)))
          (is (= (str (:id tea)) (get-in hint [:top :id]))))))))

(deftest a-hint-stands-for-its-window
  (with-redefs [seat-routes/inbox-hint-window-ms 60000]
    (let [[eng _ _ sat] (hinting!)
          sitting (str (:sitting sat))
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")
          ;; past the window the sit's own answer opened
          t0 (+ (System/currentTimeMillis) 120000)]
      (move! eng soup :accept)
      (is (= 1 (:new (seat-routes/inbox-hint eng sitting t0))))
      (move! eng tea :accept)
      (is (nil? (seat-routes/inbox-hint eng sitting (+ t0 1000)))
          "inside the window the log is not read")
      (is (= 2 (:new (seat-routes/inbox-hint eng sitting (+ t0 60000))))
          "past it, what landed inside is hinted"))))

(deftest a-principal-in-no-seat-gets-no-hint
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox hinted-inbox})
          sid (with-session (initialize! h))
          soup (meal! eng "Soup")]
      (move! eng soup :accept)
      (let [r (ask! h sid)]
        (is (nil? (hint-of r)))
        (is (not-any? hint-part? (:content r))))
      (is (nil? (seat-routes/inbox-hint eng nil))))))

;; ── waymark_inbox (ticket 2a2efae1) ─────────────────────────────────

(defn- pull! [h sid args] (doc-of (tool h sid "waymark_inbox" args)))

(defn- inboxing!
  "A seat whose inbox hears accepted meals, sat through the connector;
  → [eng h session-headers seat]."
  []
  (let [eng (fresh-engine)
        h (engine/handler eng)
        seat (open-seat! eng (add-model! eng) {:inbox hinted-inbox})
        sid (with-session (initialize! h))]
    (tool h sid "waymark_sit" {:key a-key})
    [eng h sid seat]))

(deftest a-sitter-reads-its-new-events-with-one-call
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (inboxing!)
          meals (mapv #(meal! eng %) ["Soup" "Tea" "Pie"])]
      (doseq [m meals] (move! eng m :accept))
      (let [doc (pull! h sid {})]
        (is (= (mapv #(str (:id %)) meals) (mapv :id (:events doc)))
            "the three, oldest first")
        (is (every? #(= "accept" (:action %)) (:events doc)))
        (is (every? #(= "A meal is on the list." (:cue %)) (:events doc)))
        (is (false? (:more doc))))
      (is (empty? (:events (pull! h sid {}))) "a second call reads none"))))

(deftest a-pull-leaves-out-what-the-inbox-does-not-name
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid seat] (inboxing!)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (move! eng soup :accept)
      (inv/invoke! eng :meal (str (:id tea)) :accept {} {:principal (as-seat seat)})
      (is (= [(str (:id soup))] (mapv :id (:events (pull! h sid {}))))
          "the creates are not named, and the seat's own accept is left out"))))

(deftest a-pull-carries-at-most-fifty
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (inboxing!)]
      (doseq [n (range 60)]
        (move! eng (meal! eng (str "Dish " n)) :accept))
      (let [first-doc (pull! h sid {})
            second-doc (pull! h sid {})]
        (is (= 50 (count (:events first-doc))))
        (is (true? (:more first-doc)))
        (is (= 10 (:remaining first-doc)))
        (is (= 10 (count (:events second-doc))))
        (is (false? (:more second-doc)))
        (is (= (mapv :id (:events second-doc))
               (mapv :id (:events (pull! h sid {:after (:after first-doc)}))))
            "an earlier answer's cursor reads again from there")
        (is (= 5 (count (:events (pull! h sid {:after (:after first-doc) :limit 5})))))))))

(deftest a-session-in-no-seat-has-no-inbox
  (let [eng (fresh-engine)
        h (engine/handler eng)
        _ (open-seat! eng (add-model! eng) {:inbox hinted-inbox})
        sid (with-session (initialize! h))]
    (move! eng (meal! eng "Soup") :accept)
    (let [doc (pull! h sid {})]
      (is (= [] (:events doc)))
      (is (= (str "You sit in no seat and your grant cites none, so you have no inbox. "
                  "A session has an inbox when it sits in a seat or when its grant cites one.")
             (:note doc))))))

(deftest pulling-through-the-tool-quiets-the-hint
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (inboxing!)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (move! eng soup :accept)
      (is (= 1 (:new (hint-of (ask! h sid)))))
      (let [r (tool h sid "waymark_inbox" {})]
        (is (= [(str (:id soup))] (mapv :id (:events (doc-of r))))
            "the hinted event, though the hint counted it before the pull")
        (is (nil? (hint-of r)) "the pull's own answer carries no hint"))
      (is (nil? (hint-of (ask! h sid))) "no hint after the pull")
      (move! eng tea :accept)
      (let [hint (hint-of (ask! h sid))]
        (is (= 1 (:new hint)))
        (is (str/includes? (str (:pull hint)) "waymark_inbox") "the hint names the tool")))))

;; ── a chat's inbox: a seat grant and no sitting (ticket b17a1915) ────

(defn- chatting!
  "A seat whose inbox hears accepted meals, and Colton's connector made
  its holder by an approved seat ask; the connector never sits.
  → [h seat]."
  ([eng] (chatting! eng {}))
  ([eng extra]
   (let [h (engine/handler eng)
         seat (:row (inv/create! eng :seat
                                 (merge {:name "chat-clerk"
                                         :charter "Decide whether a meal belongs on the list."
                                         :scope [{:kind "meal" :actions ["accept"]}]
                                         :inbox hinted-inbox
                                         :standing_ttl_seconds 604800
                                         :cadence_seconds 3600
                                         :budget_usd_per_week 5M
                                         :sitting_budget_tokens 60000}
                                        extra)
                                 {:principal person}))
         connector (t/principal {:id "connector:colton" :type :agent :display "Claude"})]
     (initialize! h)
     (let [ask (:row (inv/create! eng :approval_request
                                  {:task "Keep the meal list in this chat."
                                   :seat "chat-clerk"}
                                  {:principal connector}))]
       (grants/approval-effects!
        eng (get (inv/resources eng) :approval_request) :approve
        (inv/invoke! eng :approval_request (:id ask) :approve nil {:principal person})))
     [h seat])))

(defn- chat! [h] (with-session (initialize! h)))

(deftest a-chat-whose-grant-cites-a-seat-hears-and-reads-its-inbox
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          [h _] (chatting! eng)
          one (chat! h)
          two (chat! h)]
      (ask! h one)
      (ask! h two)
      (let [soup (meal! eng "Soup")]
        (move! eng soup :accept)
        (testing "the next answer carries the hint"
          (let [hint (hint-of (ask! h one))]
            (is (= 1 (:new hint)))
            (is (= (str (:id soup)) (get-in hint [:top :id])))))
        (testing "waymark_inbox answers the event one time"
          (let [doc (pull! h one {})]
            (is (= [(str (:id soup))] (mapv :id (:events doc))))
            (is (nil? (:note doc))))
          (is (empty? (:events (pull! h one {})))))
        (testing "a second session of the same delegate reads the same event"
          (is (= [(str (:id soup))] (mapv :id (:events (pull! h two {}))))))
        (testing "a new chat begins where the delegate's last chat read"
          (is (empty? (:events (pull! h (chat! h) {}))))))
      (testing "the engine opened no sitting"
        (is (empty? (rows-of eng :sitting {})))))))

(deftest a-chats-own-move-is-not-in-its-next-pull
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          [h _] (chatting! eng)
          one (chat! h)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (ask! h one)
      (is (not (:isError (tool h one "waymark_invoke"
                               {:kind "meal" :id (str (:id soup)) :action "accept"}))))
      (move! eng tea :accept)
      (testing "the chat's accept is left out, a person's is not"
        (is (= [(str (:id tea))] (mapv :id (:events (pull! h one {})))))))))

(deftest a-chat-reads-a-day-back-the-first-time
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          [h _] (chatting! eng)
          soup (meal! eng "Soup")]
      (move! eng soup :accept)
      (is (= [(str (:id soup))] (mapv :id (:events (pull! h (chat! h) {})))))
      (is (empty? (rows-of eng :sitting {}))))))

(deftest a-chat-reads-no-event-of-a-row-its-grant-does-not-admit
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")
          [h _] (chatting! eng {:scope [{:kind "meal" :actions ["accept"]
                                          :ids [(str (:id soup))]}]})
          sid (chat! h)]
      (ask! h sid)
      (move! eng soup :accept)
      (move! eng tea :accept)
      (is (= [(str (:id soup))] (mapv :id (:events (pull! h sid {}))))))))

(deftest a-sitter-still-reads-its-sittings-inbox
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          h (engine/handler eng)
          _ (open-seat! eng (add-model! eng) {:inbox hinted-inbox})
          _ (move! eng (meal! eng "Soup") :accept)
          sid (with-session (initialize! h))]
      (tool h sid "waymark_sit" {:key a-key})
      (let [doc (pull! h sid {})]
        (is (empty? (:events doc))
            "a sitting begins at the log's newest event, not a day back")
        (is (nil? (:note doc)))))))

;; ── an inbox far behind the log, and a restart (ticket 869cb8bb) ─────

(defn- restart!
  "What a restart forgets: the cursors this process holds in memory.
  The store stays, as a new process on the same database finds it."
  []
  (reset! @#'seat-routes/hint-cursors {}))

(deftest a-pull-reads-past-a-long-run-of-events-it-does-not-name
  (with-redefs [seat-routes/inbox-hint-window-ms 0
                seat-routes/inbox-pages 2]
    (let [[eng h sid _] (inboxing!)]
      (pull! h sid {})
      (dotimes [n 2000] (meal! eng (str "Plain " n)))
      (let [meals (mapv #(meal! eng %) ["Soup" "Tea" "Pie"])]
        (doseq [m meals] (move! eng m :accept))
        (let [doc (pull! h sid {})]
          (is (= (mapv #(str (:id %)) meals) (mapv :id (:events doc)))
              "the three, past 2,000 events the inbox does not name")
          (is (false? (:more doc)))))
      (testing "a reader at the end of the log reads an empty page that says so"
        (let [doc (pull! h sid {})]
          (is (= [] (:events doc)))
          (is (false? (:more doc)))
          (is (nil? (:read_limit doc)))
          (is (nil? (:remaining doc))))))))

(deftest a-pull-that-reaches-its-limit-of-work-says-so
  (with-redefs [seat-routes/inbox-hint-window-ms 0
                seat-routes/inbox-pages 1
                seat-routes/pull-pages-max 2]
    (let [[eng h sid _] (inboxing!)]
      (pull! h sid {})
      (dotimes [n 2000] (meal! eng (str "Plain " n)))
      (let [soup (meal! eng "Soup")]
        (move! eng soup :accept)
        (let [docs (loop [docs []]
                     (let [doc (pull! h sid {})
                           docs (conj docs doc)]
                       (if (or (seq (:events doc)) (> (count docs) 20))
                         docs
                         (recur docs))))]
          (is (= [(str (:id soup))] (mapv :id (:events (peek docs)))))
          (is (< 1 (count docs)) "2,000 events are more than one read's work")
          (doseq [doc (pop docs)]
            (is (true? (:more doc)))
            (is (string? (:read_limit doc))
                "an empty page before the end names the limit it reached")
            (is (nil? (:remaining doc)))))))))

(deftest remaining-is-what-the-next-pulls-give
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (inboxing!)]
      (doseq [n (range 60)]
        (move! eng (meal! eng (str "Dish " n)) :accept))
      (let [first-doc (pull! h sid {:limit 20})
            later (loop [docs []]
                    (let [doc (pull! h sid {})
                          docs (conj docs doc)]
                      (if (and (:more doc) (< (count docs) 10)) (recur docs) docs)))]
        (is (= 40 (:remaining first-doc)))
        (is (= (:remaining first-doc) (reduce + (map (comp count :events) later))))))))

(deftest a-chats-hint-only-grows-between-pulls-across-a-restart
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          [h _] (chatting! eng)
          one (chat! h)]
      (pull! h one {})
      (move! eng (meal! eng "Soup") :accept)
      (is (= 1 (:new (hint-of (ask! h one)))))
      (move! eng (meal! eng "Tea") :accept)
      (is (= 2 (:new (hint-of (ask! h one)))))
      (restart!)
      (move! eng (meal! eng "Pie") :accept)
      (is (= 3 (:new (hint-of (ask! h one))))
          "the count begins at the last pull, which the store kept"))))

(deftest a-chats-cursor-survives-a-restart
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [eng (fresh-engine)
          [h _] (chatting! eng)
          one (chat! h)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")]
      (move! eng soup :accept)
      (is (= [(str (:id soup))] (mapv :id (:events (pull! h one {})))))
      (restart!)
      (move! eng tea :accept)
      (is (= [(str (:id tea))] (mapv :id (:events (pull! h one {}))))
          "the same delegate under the same grant begins after the last event it read"))))

;; ── a sitting's cursor in the store, and a full hint table (ticket 3698602a) ──

(deftest a-sittings-cursor-survives-a-restart
  (with-redefs [seat-routes/inbox-hint-window-ms 0]
    (let [[eng h sid _] (inboxing!)
          soup (meal! eng "Soup")
          tea (meal! eng "Tea")
          pie (meal! eng "Pie")]
      (pull! h sid {})
      (move! eng soup :accept)
      (is (= [(str (:id soup))] (mapv :id (:events (pull! h sid {})))))
      (move! eng tea :accept)
      (restart!)
      (move! eng pie :accept)
      (is (= [(str (:id tea)) (str (:id pie))] (mapv :id (:events (pull! h sid {}))))
          "the sitting begins after the last event it pulled, not at the log's newest"))))

(deftest a-full-hint-table-drops-only-its-stalest
  (restart!)
  (with-redefs [seat-routes/hint-sittings-max 10]
    (let [put! @#'seat-routes/hint-put!]
      (doseq [n (range 10)]
        (put! (str "r" n) {:seen n :new 1 :at n}))
      (put! "fresh" {:seen 99 :new 1 :at 99})
      (let [m @@#'seat-routes/hint-cursors]
        (is (not (contains? m "r0")) "the stalest entry is dropped")
        (is (every? #(contains? m (str "r" %)) (range 1 10))
            "the others keep their count")
        (is (= 1 (:new (get m "fresh"))))))
    (restart!)))
