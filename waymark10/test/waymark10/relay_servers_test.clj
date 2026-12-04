(ns waymark10.relay-servers-test
  "An mcp_server row reached through a relay (relay epic 3636bb58,
  piece 2; docs/spec-relay.md §4): the relay publishes its servers,
  takes their calls by long poll and answers them.

  The relay here is a fake that signs: it calls the routes' own
  handlers with requests its Ed25519 key signed, as a relay on another
  network would over HTTP. Memory storage, no network. Power calls go
  through the whole message layer, as held_call_test's do, and the
  sitting's record through the real handler, as mcp_served_test's do."
  (:require [buddy.core.keys :as bkeys]
            [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.engine :as engine]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.relays :as relays]
            [waymark10.server.routes.relays :as relay-routes]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyPair KeyPairGenerator PrivateKey Signature)
           (java.time Instant)
           (java.util Arrays Base64)))

;; ── the people ────────────────────────────────────────────────────────────

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private approver
  (t/principal {:id "mom" :display "Mom" :roles #{"approver"}}))

(def ^:private clerk
  (t/principal {:id "lab-clerk" :type :agent :display "Clerk"
                :model "relay-servers-test-model"}))

;; ── the fake relay's key ───────────────────────────────────────────────

(defn- key-pair ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn- raw-public [^KeyPair kp]
  (let [enc (.getEncoded (.getPublic kp))]
    (.encodeToString (Base64/getEncoder)
                     (Arrays/copyOfRange enc (- (alength enc) 32) (alength enc)))))

(defn- sign [^KeyPair kp ^String msg]
  (let [s (Signature/getInstance "Ed25519")]
    (.initSign s ^PrivateKey (.getPrivate kp))
    (.update s (.getBytes msg StandardCharsets/UTF_8))
    (.encodeToString (Base64/getEncoder) (.sign s))))

;; ── the world ────────────────────────────────────────────────────────────

(def ^:private lab-tools
  "What the server beside the relay answers to tools/list."
  [{:name "read" :description "Read one note."
    :inputSchema {:type "object" :properties {:path {:type "string"}}}}
   {:name "write" :description "Write one note."
    :inputSchema {:type "object"
                  :properties {:path {:type "string"} :text {:type "string"}}}}])

(def ^:private lab-powers
  [{:power "lab.read" :tools ["read"] :approval "none"}
   {:power "lab.write" :tools ["write"] :approval "person"}])

(defn- fake-http
  "An http server as the `:client-fn` seam registers it, so the row
  beside the relay's is judged as it always was."
  [log]
  (fn [method params]
    (swap! log conj {:method method :params params})
    (case method
      "tools/list" {:tools [{:name "ping" :description "Ping."
                             :inputSchema {:type "object" :properties {}}}]}
      "tools/call" {:content [{:type "text" :text "pong"}] :isError false})))

(defn- world
  "One engine, its clock, one relay and the key it signs with. → {:eng
  :clock :kp :relay :log}."
  []
  (let [log (atom [])
        clock (atom (Instant/now))
        eng (engine/engine
             {:storage (memory/storage)
              :resources []
              :now-fn (fn [] @clock)
              :services {:mcp-servers
                         {:call-timeout-ms 5000
                          :client-fn (fn [row]
                                       (when (= "plain" (get-in row [:data :name]))
                                         (fake-http log)))}}})
        kp (key-pair)
        relay (:row (inv/create! eng :relay {:name "home_lab" :public_key (raw-public kp)}
                                 {:principal colton}))]
    {:eng eng :clock clock :kp kp :relay (str (:id relay)) :log log}))

;; ── the fake relay's requests ───────────────────────────────────────────

(defn- door [{:keys [eng]} path method]
  (some (fn [[p m]] (when (= p path) (get m method)))
        (relay-routes/static eng)))

(defn- signed
  "A request under the relay's own path, signed by its key."
  [{:keys [kp relay]} method suffix query body path-params]
  (let [uri (str "/api/-/relays/" relay suffix)
        ts (.getEpochSecond (Instant/now))
        body (str (or body ""))
        msg (relays/signed-string method (str uri (when query (str "?" query))) ts
                                  (.getBytes body StandardCharsets/UTF_8))]
    {:request-method method
     :uri uri
     :query-string query
     :path-params (assoc path-params :id relay)
     :headers {"waymark-relay-timestamp" (str ts)
               "waymark-relay-signature" (sign kp msg)}
     :body body}))

(defn- publish! [w servers]
  (-> ((door w "/api/-/relays/:id/servers" :put)
       (signed w :put "/servers" nil (wire/write-json {:servers servers}) {}))
      :body wire/read-json :servers))

(defn- poll! [w wait]
  (-> ((door w "/api/-/relays/:id/calls" :get)
       (signed w :get "/calls" (str "wait=" wait) nil {}))
      :body wire/read-json :calls))

(defn- answer! [w call-id doc]
  (-> ((door w "/api/-/relays/:id/calls/:call" :post)
       (signed w :post (str "/calls/" call-id) nil (wire/write-json doc)
               {:call (str call-id)}))
      :body wire/read-json))

(defn- relay-serves!
  "The fake relay's next long poll, on its own thread: each call it
  takes is answered with `answer-fn`'s body. → a future of the calls."
  [w answer-fn]
  (future
    (let [calls (poll! w 5)]
      (doseq [c calls] (answer! w (:id c) (answer-fn c)))
      calls)))

(defn- answered [text]
  {:result {:content [{:type "text" :text text}] :isError false}})

;; ── the caller ───────────────────────────────────────────────────────────

(defn- restate!
  "A person's restate of the server named `nm`, with the etag an honest
  client reads off the row."
  [eng nm inp]
  (let [row (servers/row-by-name eng nm)]
    (inv/invoke! eng :mcp_server (str (:id row)) :restate inp
                 {:principal colton
                  :if-match (inv/etag :mcp_server (:id row) (:version row))})))

(defn- mapped-world
  "The world, with `lab` published by the relay, its powers mapped by a
  person, and the clerk wearing both. → the world with :session."
  []
  (let [{:keys [eng] :as w} (world)
        _ (publish! w [{:name "lab" :tools lab-tools}])
        _ (restate! eng "lab" {:powers lab-powers})
        g (:row (inv/create! eng :grant
                             {:audience (:id clerk)
                              :scope [{:kind "lab.read" :actions []}
                                      {:kind "lab.write" :actions []}]}
                             {:principal colton}))
        gid (str (:id g))]
    (inv/invoke! eng :grant gid :accept {} {:principal clerk})
    (assoc w :session {:principal clerk
                       :visibility (grants/visibility eng gid clerk)})))

(defn- tool! [{:keys [eng session]} tool-name args]
  (get-in (mcp/message eng (mcp/door eng) (gate/rpc-of eng) session
                       {:jsonrpc "2.0" :id 1 :method "tools/call"
                        :params {:name tool-name :arguments args}})
          [:result]))

(defn- text-of [result] (str (get-in result [:content 0 :text])))

(defn- doc-of [result] (wire/read-json (text-of result)))

(defn- header [caller nm]
  (some (fn [[k v]] (when (= nm (name k)) v)) caller))

;; ── the publish ──────────────────────────────────────────────────────────

(deftest a-publish-creates-a-row-with-no-powers
  (let [{:keys [eng] :as w} (world)
        out (publish! w [{:name "lab" :tools lab-tools :tools_hash "theirs"}])
        row (servers/row-by-name eng "lab")]
    (is (= [{:name "lab" :outcome "created"}] out))
    (is (= :live (:state row)))
    (is (= "relay" (get-in row [:data :transport])))
    (is (= (:relay w) (str (get-in row [:data :relay]))))
    (is (empty? (get-in row [:data :powers])))
    (is (= ["read" "write"] (mapv :name (get-in row [:data :tools]))))
    (is (str/includes? (str (get-in row [:data :note])) "home_lab"))

    (testing "no tool of it is callable: no powers entry names one"
      (is (nil? (:entry (servers/resolve-tool eng "lab__read"))))
      (is (nil? (:entry (servers/resolve-tool eng "lab__write")))))

    (testing "the same list again changes nothing, and a moved one is mirrored"
      (is (= [{:name "lab" :outcome "unchanged"}]
             (publish! w [{:name "lab" :tools lab-tools}])))
      (is (= [{:name "lab" :outcome "mirrored"}]
             (publish! w [{:name "lab" :tools (take 1 lab-tools)}])))
      (is (= ["read"] (mapv :name (get-in (servers/row-by-name eng "lab")
                                          [:data :tools])))))

    (testing "the publish stamped seen_at"
      (is (some? (get-in (relays/relay-row eng (:relay w)) [:data :seen_at]))))))

(deftest a-published-name-another-row-holds-is-refused
  (let [{:keys [eng log] :as w} (world)
        _ (inv/create! eng :mcp_server
                       {:name "plain" :transport "http" :url "http://fake.invalid/mcp/"}
                       {:principal colton})
        before (servers/row-by-name eng "plain")
        [out] (publish! w [{:name "plain" :tools lab-tools}])
        after (servers/row-by-name eng "plain")]
    (is (= "refused" (:outcome out)))
    (is (str/includes? (str (:why out)) "another server row"))
    (is (= before after) "the row was not touched")
    (is (= ["tools/list"] (mapv :method @log)) "and its server heard only its own create")))

;; ── the call ─────────────────────────────────────────────────────────────

(deftest a-mapped-power-reaches-the-relay-and-its-answer-comes-back-verbatim
  (let [w (mapped-world)
        answer {:content [{:type "text" :text "the note"}]
                :structuredContent {:lines 3}
                :isError false}
        fut (relay-serves! w (fn [_] {:result answer}))
        out (tool! w "waymark_power" {:tool "lab__read" :arguments {:path "a.md"}})
        [taken :as calls] (deref fut 10000 ::none)]
    (is (false? (:isError out)) (text-of out))
    (is (= "the note" (text-of out)))
    (is (= {:lines 3} (:structuredContent out)))
    (testing "the relay took one call: the server, the method, the params and the caller"
      (is (= 1 (count calls)))
      (is (= {:server "lab" :method "tools/call"
              :params {:name "read" :arguments {:path "a.md"}}}
             (select-keys taken [:server :method :params])))
      (is (str/includes? (str (header (:caller taken) "X-Waymark-Principal")) "lab-clerk")))))

(deftest a-person-power-holds-then-forwards-on-allow
  (let [{:keys [eng] :as w} (mapped-world)
        out (tool! w "waymark_power" {:tool "lab__write"
                                      :arguments {:path "a.md" :text "hi"
                                                  :why "The household asked."}})
        doc (doc-of out)
        id (str (:held_call doc))]
    (is (true? (:held doc)) (text-of out))
    (testing "the relay hears nothing while the call is held"
      (is (= [] (poll! w 0))))
    (let [fut (relay-serves! w (fn [_] (answered "written")))
          rdef (get (inv/resources eng) :held_call)
          moved (inv/invoke! eng :held_call id :allow {} {:principal approver})]
      (held/after-allow! eng rdef :allow moved)
      (is (= [{:name "write" :arguments {:path "a.md" :text "hi"}}]
             (mapv :params (deref fut 10000 ::none))))
      (is (= :done (:state (inv/decode-row
                            rdef (store/with-tx (:storage eng)
                                   (fn [tx] (store/load-row (:storage eng) tx
                                                            :held_call id {}))))))))))

(deftest a-second-answer-changes-nothing
  (let [w (mapped-world)
        fut (future
              (let [[c] (poll! w 5)]
                [(answer! w (:id c) (answered "first"))
                 (answer! w (:id c) (answered "second"))]))
        out (tool! w "waymark_power" {:tool "lab__read" :arguments {:path "a.md"}})
        [first' second'] (deref fut 10000 ::none)]
    (is (= "first" (text-of out)))
    (is (true? (:landed first')))
    (is (false? (:landed second')))
    (testing "an answer for a call nobody waits on is a 200 that lands nothing"
      (is (false? (:landed (answer! w "no-such-call" (answered "late"))))))))

(deftest an-away-relay-refuses-at-once-and-the-row-stays-live
  (let [{:keys [eng clock] :as w} (mapped-world)]
    (swap! clock #(.plusSeconds ^Instant % 120))
    (let [t0 (System/currentTimeMillis)
          out (tool! w "waymark_power" {:tool "lab__read" :arguments {:path "a.md"}})
          took (- (System/currentTimeMillis) t0)]
      (is (true? (:isError out)))
      (is (str/includes? (text-of out) "relay home_lab is away, last seen") (text-of out))
      (is (< took 3000) "it refused at once and did not wait out the call's bound"))
    (testing "the row stays live, and neither the sweep nor the probe moves it"
      (servers/sweep-discover! eng)
      (is (= [] (servers/probe-dark! eng)))
      (is (= :live (:state (servers/row-by-name eng "lab")))))
    (testing "nothing was queued for the relay to find later"
      (reset! clock (Instant/now))
      (is (= [] (poll! w 0))))))

(deftest a-relay-that-never-connected-refuses-in-those-words
  (let [{:keys [eng]} (world)
        far (:row (inv/create! eng :relay {:name "far_away" :public_key (raw-public (key-pair))}
                               {:principal colton}))]
    (inv/create! eng :mcp_server
                 {:name "far" :transport "relay" :relay (str (:id far))
                  :powers [{:power "far.read" :tools ["read"] :approval "none"}]}
                 {:principal colton})
    (let [e (try (servers/call! eng "far__read" {}) nil (catch Exception e e))]
      (is (some? e))
      (is (str/includes? (str (:detail (ex-data e))) "relay far_away has never connected")))
    (is (= :live (:state (servers/row-by-name eng "far"))))))

;; ── the row ──────────────────────────────────────────────────────────────

(deftest a-relay-row-carries-its-relay-and-no-address
  (let [{:keys [eng relay]} (world)
        refused? (fn [inp]
                   (try (inv/create! eng :mcp_server inp {:principal colton}) false
                        (catch Exception _ true)))]
    (is (refused? {:name "a" :transport "relay" :relay relay :url "http://x.invalid/"}))
    (is (refused? {:name "b" :transport "relay" :relay relay :command "python3"}))
    (is (refused? {:name "c" :transport "relay" :relay relay :auth_env "LAB_TOKEN"}))
    (is (refused? {:name "d" :transport "relay"}))
    (is (not (refused? {:name "e" :transport "relay" :relay relay})))
    (testing "a restate does not give it an address either"
      (let [e (try (restate! eng "e" {:url "http://x.invalid/"}) nil
                   (catch Exception e e))]
        (is (some? e))
        (is (not= :version-conflict (:waymark10/problem (ex-data e))) (ex-message e))))))

(deftest http-and-stdio-rows-behave-as-before
  (let [{:keys [eng log]} (world)]
    (inv/create! eng :mcp_server
                 {:name "plain" :transport "http" :url "http://fake.invalid/mcp/"
                  :powers [{:power "plain.ping" :tools ["ping"] :approval "none"}]}
                 {:principal colton})
    (is (= "pong" (text-of (servers/call! eng "plain__ping" {}))))
    (is (= ["tools/list" "tools/call"] (mapv :method @log)))
    (inv/create! eng :mcp_server
                 {:name "gone" :transport "stdio" :command "/nonexistent/waymark-relay-test"}
                 {:principal colton})
    (is (= :dark (:state (servers/row-by-name eng "gone")))
        "a stdio server that does not start is born dark, as it always was")))

;; ── the sitting's record ─────────────────────────────────────────────────

(def ^:private rsa
  (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA")
                      (.initialize 2048))))

(def ^:private issuer "https://idp.test/realms/home")
(def ^:private audience "relay-servers-test")

(def ^:private jwks
  {:keys [(assoc (bkeys/public-key->jwk (.getPublic ^KeyPair rsa))
                 :kid "relay-key" :alg "RS256" :use "sig")]})

(defn- bearer []
  {"authorization"
   (str "Bearer "
        (jwt/sign {:iss issuer :aud audience
                   :exp (+ (quot (System/currentTimeMillis) 1000) 600)
                   :sub "colton" :azp "connector" :name "Colton"}
                  (.getPrivate ^KeyPair rsa)
                  {:alg :rs256 :header {:kid "relay-key"}}))})

(def ^:private seat-key "cmVsYXktc2VydmVycy10ZXN0LWtleS0wMDAx")

(defn- rpc [h headers method params]
  (h {:request-method :post :uri "/api/-/mcp" :headers headers
      :body (wire/write-json (cond-> {:jsonrpc "2.0" :id 1 :method method}
                               params (assoc :params params)))}))

(defn- door-tool [h headers tool-name args]
  (get-in (some-> (rpc h headers "tools/call" {:name tool-name :arguments args})
                  :body wire/read-json)
          [:result]))

(deftest a-relayed-call-in-a-sitting-is-written-on-its-record
  (let [kp (key-pair)
        eng (engine/engine {:storage (memory/storage)
                            :resources []
                            :services {:mcp-servers {:call-timeout-ms 5000}}
                            :oidc {:issuer issuer :audience audience :jwks jwks
                                   :app-url "https://app.test/"
                                   :delegate-clients {"connector" "Claude"}}})
        relay (:row (inv/create! eng :relay {:name "home_lab" :public_key (raw-public kp)}
                                 {:principal colton}))
        w {:eng eng :kp kp :relay (str (:id relay))}
        _ (publish! w [{:name "lab" :tools lab-tools}])
        _ (restate! eng "lab" {:powers lab-powers})
        model (:row (inv/create! eng :model
                                 {:name "relay-test-model" :display "Relay 1"
                                  :vendor "anthropic" :tier "strong"
                                  :price_input_per_mtok 3M
                                  :price_output_per_mtok 15M
                                  :price_cache_read_per_mtok 0.3M
                                  :price_cache_write_per_mtok 3.75M}
                                 {:principal colton}))
        seat (:row (inv/create! eng :seat
                                {:name "relay-one"
                                 :charter "Read the lab's notes."
                                 :scope [{:kind "lab.read" :actions []}]
                                 :held_for [(:id model)]
                                 :standing_ttl_seconds 604800
                                 :cadence_seconds 3600
                                 :budget_usd_per_week 5M
                                 :sitting_budget_tokens 1000000}
                                {:principal colton}))
        _ (inv/invoke! eng :seat (:id seat) :offer_key {:key seat-key} {:principal colton})
        h (engine/handler eng)
        sid (get-in (rpc h (bearer) "initialize"
                         {:protocolVersion mcp/protocol-version
                          :capabilities {} :clientInfo {:name "relay" :version "0"}})
                    [:headers "Mcp-Session-Id"])
        session (assoc (bearer) "mcp-session-id" sid)
        sat (doc-of (door-tool h session "waymark_sit" {:key seat-key}))
        sitting (str (:sitting sat))
        fut (relay-serves! w (fn [_] (answered "the note")))
        out (door-tool h session "waymark_power" {:tool "lab__read" :arguments {:path "a.md"}})]
    (is (not (str/blank? sitting)) (str sat))
    (is (= "the note" (text-of out)) (str out))
    (is (= 1 (count (deref fut 10000 ::none))))
    (let [calls (->> (store/with-tx (:storage eng)
                       #(store/query-rows (:storage eng) % :sitting_call
                                          {:sitting sitting} {:all true}))
                     (map :data))]
      (is (some #(contains? #{"waymark_power" "lab__read"} (:tool %)) calls)
          (str "the sitting's record names the call: " (vec (map :tool calls)))))))
