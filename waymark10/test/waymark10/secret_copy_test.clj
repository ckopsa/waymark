(ns waymark10.secret-copy-test
  "A secret's one copy (ticket c33f3cc1): the person who entered the
  value copies it from their own browser, and nobody else can — no
  other member, no agent, seat, grant or app act. The real handler on
  memory storage, and a session cookie signed with the engine's own
  session secret, as the browser sign-in mints it. No network.
  Ticket 4854db7a: a value a person entered before the entered-by field
  existed is read from the row's log: the newest `replace`, when a
  person made it."
  (:require [buddy.sign.jwt :as jwt]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.fixtures :as fx]
            [waymark10.server.engine :as engine]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

;; ── the world ───────────────────────────────────────────────────────

(def ^:private the-value "whsec-github-0123456789abcdef")

(def ^:private clock (Instant/parse "2026-12-25T10:00:00Z"))

(def ^:private session-secret "a-32-byte-session-secret-copy!!!")

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private mom (t/principal {:id "mom" :display "Mom"}))

(def ^:private clerk
  (t/principal {:id "copy-clerk" :type :agent :display "Clerk"
                :model "secret-copy-test-model"}))

(defn- world []
  (let [eng (engine/engine
             {:storage (memory/storage)
              :resources [fx/meal]
              :now-fn (fn [] clock)
              :oidc {:issuer "https://idp.test/realms/home"
                     :audience "copy-test"
                     :jwks-uri "https://idp.test/certs"
                     :app-url "https://app.test"
                     :delegate-clients {"connector" "Claude"}
                     :app-clients ["connector"]
                     :app-ticket-secret "a-ticket-secret-for-the-copy-test"
                     :rp {:client-id "ui" :client-secret "shh"
                          :app-url "https://app.test"
                          :cookie-name "waymark_session"
                          :session-ttl-s 28800
                          :session-secret session-secret}}})]
    {:eng eng :h (engine/handler eng)}))

(defn- cookie
  "The session cookie the browser sign-in mints for `sub`."
  [sub actor-type & [extra]]
  (let [now (quot (System/currentTimeMillis) 1000)]
    {"cookie" (str "waymark_session="
                   (jwt/sign (merge {:sub sub :roles [] :actor_type actor-type
                                     :display sub :iat now :exp (+ now 600)}
                                    extra)
                             session-secret {:alg :hs256}))}))

;; what the row's page sends beside the cookie
(def ^:private asks {"x-waymark-copy" "1"})

(defn- copy [h id headers]
  (h {:request-method :post :uri (str "/api/secrets/" id "/copy") :headers headers}))

(defn- GET [h uri headers]
  (h {:request-method :get :uri uri :headers headers}))

(defn- leaks? [x] (str/includes? (pr-str x) the-value))

(defn- absent?
  "What an unknown route answers, and no value in it."
  [resp]
  (and (= 404 (:status resp)) (not (leaks? (:body resp)))))

(defn- refused? [resp]
  (and (not= 200 (:status resp)) (not (leaks? (:body resp)))))

(defn- a-secret! [eng who]
  (str (:id (:row (inv/create! eng :secret {:name "github-webhook" :value the-value}
                               {:principal who})))))

(defn- row-of [eng id]
  (let [rdef (get (inv/resources eng) :secret)]
    (inv/decode-row rdef
                    (store/with-tx (:storage eng)
                      (fn [tx] (store/load-row (:storage eng) tx :secret (str id) {}))))))

(defn- transitions [eng id]
  (store/with-tx (:storage eng)
    #(store/transitions (:storage eng) % {:kind :secret :resource-id (str id)} {})))

(defn- tool! [eng session tool-name args]
  (get-in (mcp/message eng (mcp/door eng) (gate/rpc-of eng) session
                       {:jsonrpc "2.0" :id 1 :method "tools/call"
                        :params {:name tool-name :arguments args}})
          [:result]))

;; ── the owner copies ────────────────────────────────────────────────

(deftest the-person-who-entered-the-value-copies-it
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        answer (atom nil)
        logged (with-out-str
                 (binding [*err* *out*]
                   (reset! answer (copy h id (merge asks (cookie "colton" "human"))))))
        resp @answer]
    (testing "their own web session gets the value, never cached"
      (is (= 200 (:status resp)))
      (is (= the-value (:value (wire/read-json (:body resp)))))
      (is (= "no-store" (get-in resp [:headers "Cache-Control"]))))
    (testing "the copy is written on the row: who and when"
      (let [row (row-of eng id)]
        (is (= "colton" (get-in row [:data :copied_by])))
        (is (= clock (get-in row [:data :copied_at])))
        (is (= "colton" (get-in row [:data :copy_by])))))
    (testing "the value is in no log line"
      (is (not (str/includes? logged the-value))))
    (testing "and in no history entry, no row document and no query"
      (let [dev {"x-waymark-principal" "colton"}]
        (is (not (leaks? (transitions eng id))))
        (is (some #(= :copied (:action %)) (transitions eng id)))
        (is (not (leaks? (:body (GET h (str "/api/secrets/" id "/-/history") dev)))))
        (is (not (leaks? (:body (GET h (str "/api/secrets/" id) dev)))))
        (is (not (leaks? (:body (GET h "/api/secrets" dev)))))))))

(deftest a-person-who-replaces-the-value-is-the-one-who-copies-it
  (let [{:keys [eng h]} (world)
        id (str (:id (:row (inv/create! eng :secret {:name "asked-for"}
                                        {:principal clerk}))))]
    (testing "a row with no value yet has nobody to copy it"
      (is (nil? (secrets/copier (row-of eng id))))
      (is (absent? (copy h id (merge asks (cookie "colton" "human"))))))
    (inv/invoke! eng :secret id :replace {:value the-value}
                 {:principal mom
                  :if-match (inv/etag :secret id (:version (row-of eng id)))})
    (testing "the person who filled it may copy it, and the one who did not may not"
      (is (= "mom" (secrets/copier (row-of eng id))))
      (is (absent? (copy h id (merge asks (cookie "colton" "human")))))
      (is (= 200 (:status (copy h id (merge asks (cookie "mom" "human")))))))))

;; ── nobody else does ────────────────────────────────────────────────

(deftest every-other-caller-gets-an-absent-door
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        own (cookie "colton" "human")]
    (testing "a member who did not enter it"
      (is (absent? (copy h id (merge asks (cookie "mom" "human"))))))
    (testing "an agent's session, as the agent door mints it"
      (is (absent? (copy h id (merge asks (cookie "copy-clerk" "agent"))))))
    (testing "the owner named by dev headers, with no signed session"
      (is (absent? (copy h id (merge asks {"x-waymark-principal" "colton"})))))
    (testing "the owner's own session without the page's header, or from another site"
      (is (absent? (copy h id own)))
      (is (absent? (copy h id (merge asks own {"sec-fetch-site" "cross-site"})))))
    (testing "the owner's own session wearing a grant, by header or as a guest"
      (is (refused? (copy h id (merge asks own {"x-waymark-grant" "grant-copy-1"}))))
      (is (refused? (copy h id (merge asks (cookie "colton" "human" {:grant "grant-copy-1"}))))))
    (testing "the owner's own session beside a bearer"
      (is (refused? (copy h id (merge asks own {"authorization" "Bearer not-a-token"})))))
    (testing "no refusal stamped a copy"
      (is (nil? (get-in (row-of eng id) [:data :copied_at]))))))

(deftest no-grant-reads-the-value-through-the-mcp-door
  (let [{:keys [eng]} (world)
        id (a-secret! eng colton)
        gid (str (:id (:row (inv/create! eng :grant
                                         {:audience (:id clerk)
                                          :scope [{:kind "secret"
                                                   :actions ["copied" "replace" "used" "retire"]}]}
                                         {:principal colton}))))
        _ (inv/invoke! eng :grant gid :accept {} {:principal clerk})
        session {:principal clerk :visibility (grants/visibility eng gid clerk)}]
    (testing "a get answers the row without its value"
      (is (not (leaks? (tool! eng session "waymark_get" {:kind "secret" :id id})))))
    (testing "the engine's copy door is not the grant's to walk"
      (let [r (tool! eng session "waymark_invoke"
                     {:kind "secret" :id id :action "copied" :input {:by "copy-clerk"}})]
        (is (:isError r))
        (is (not (leaks? r)))
        (is (nil? (get-in (row-of eng id) [:data :copied_at])))))))

;; ── a value the engine minted ───────────────────────────────────────

(deftest a-value-the-engine-minted-is-copied-by-nobody
  (let [{:keys [eng h]} (world)
        id (str (:id (:row (inv/create! eng :secret {:name "peer_key" :value the-value}
                                        {:principal secrets/engine-actor}))))
        row (row-of eng id)]
    (testing "the row says why"
      (is (seq (get-in row [:data :not_copyable])))
      (is (nil? (secrets/copier row))))
    (testing "and no session copies it"
      (is (absent? (copy h id (merge asks (cookie "colton" "human"))))))))

;; ── a value entered under the old law (ticket 4854db7a) ─────────────

(defn- as-under-the-old-law!
  "Strip `copy_by` off the row, as a value entered before the copy
  control existed was stored: only its history says who entered it."
  [eng id]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [raw (store/load-row st tx :secret (str id) {:for-update true})]
          (store/save-row! st tx :secret
                           (update raw :data dissoc :copy_by "copy_by")
                           (:version raw)))))))

(deftest a-value-entered-before-copy-by-was-kept-is-copied-by-who-entered-it
  (let [{:keys [eng h]} (world)
        id (str (:id (:row (inv/create! eng :secret {:name "github-webhook"}
                                        {:principal clerk}))))]
    (inv/invoke! eng :secret id :replace {:value the-value}
                 {:principal colton
                  :if-match (inv/etag :secret id (:version (row-of eng id)))})
    (as-under-the-old-law! eng id)
    (testing "the row names nobody who entered it, as an old row does"
      (is (nil? (get-in (row-of eng id) [:data :copy_by]))))
    (testing "a member who did not enter it, and the one who made the row, do not copy it"
      (is (absent? (copy h id (merge asks (cookie "mom" "human")))))
      (is (absent? (copy h id (merge asks (cookie "copy-clerk" "human")))))
      (is (nil? (get-in (row-of eng id) [:data :copied_at]))))
    (testing "the person whose replace is in the history copies it"
      (let [resp (copy h id (merge asks (cookie "colton" "human")))]
        (is (= 200 (:status resp)))
        (is (= the-value (:value (wire/read-json (:body resp)))))
        (is (= "colton" (get-in (row-of eng id) [:data :copied_by])))))))

;; ── each refusal says its own cause ─────────────────────────────────

(defn- said [resp]
  (:copy_refused (wire/read-json (:body resp))))

(deftest each-refusal-says-its-own-cause
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        empty-id (str (:id (:row (inv/create! eng :secret {:name "asked-for"}
                                              {:principal clerk}))))
        mint! #(str (:id (:row (inv/create! eng :secret {:name % :value the-value}
                                            {:principal secrets/engine-actor}))))
        minted (mint! "peer_key")
        retired (mint! "old_peer_key")
        _ (inv/invoke! eng :secret retired :retire {}
                       {:principal secrets/engine-actor
                        :if-match (inv/etag :secret retired (:version (row-of eng retired)))})
        own (merge asks (cookie "colton" "human"))]
    (testing "a member who did not enter it is told that"
      (let [resp (copy h id (merge asks (cookie "mom" "human")))]
        (is (absent? resp))
        (is (re-find #"You did not enter this value" (str (said resp))))))
    (testing "a row with no value says there is nothing to copy"
      (is (re-find #"No value is entered" (str (said (copy h empty-id own))))))
    (testing "a minted value says the row's own sentence"
      (is (= (get-in (row-of eng minted) [:data :not_copyable])
             (said (copy h minted own)))))
    (testing "a retired row says it is retired"
      (is (re-find #"retired" (str (said (copy h retired own))))))
    (testing "a call that is not a person's own browser is told no cause"
      (is (nil? (said (copy h id (merge asks (cookie "copy-clerk" "agent"))))))
      (is (nil? (said (copy h id (cookie "colton" "human"))))))))

;; ── the chat card ───────────────────────────────────────────────────

(defn- delegate [sub]
  {"x-waymark-principal" (str "connector:" sub)
   "x-waymark-actor-type" "agent"
   "x-waymark-acts-for" sub})

(defn- rpc [h headers method params]
  (some-> (h {:request-method :post :uri "/api/-/mcp" :headers headers
              :body (wire/write-json (cond-> {:jsonrpc "2.0" :id 1 :method method}
                                       params (assoc :params params)))})
          :body wire/read-json))

(defn- app-session! [h sub]
  (let [headers (delegate sub)
        resp (h {:request-method :post :uri "/api/-/mcp" :headers headers
                 :body (wire/write-json
                        {:jsonrpc "2.0" :id 1 :method "initialize"
                         :params {:protocolVersion mcp/protocol-version
                                  :capabilities {:extensions {"io.modelcontextprotocol/ui"
                                                              {:mimeTypes [mcp/app-mime]}}}
                                  :clientInfo {:name "claude-ai" :version "1"}}})})]
    (assoc headers "mcp-session-id" (get-in resp [:headers "Mcp-Session-Id"]))))

(defn- app-tool [h as tool-name args]
  (:result (rpc h as "tools/call" {:name tool-name :arguments args})))

(deftest the-card-links-the-owner-to-the-page-and-never-copies
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        as (app-session! h "colton")
        read (app-tool h as "waymark_app_read" {:kind "secret" :id id})]
    (testing "the owner's card has the one link, to the row's own page"
      (is (= (str "https://app.test/#/api/secrets/" id)
             (get-in read [:structuredContent :copy_link]))))
    (testing "the card's data holds no value"
      (is (not (leaks? read))))
    (testing "an app act cannot walk the engine's copy door"
      (let [r (app-tool h as "waymark_app_act"
                        {:kind "secret" :id id :action "copied" :input {:by "colton"}
                         :ticket (get-in read [:structuredContent :ticket])})]
        (is (:isError r))
        (is (not (leaks? r)))
        (is (nil? (get-in (row-of eng id) [:data :copied_at])))))
    (testing "waymark_show's answer holds no value"
      (is (not (leaks? (app-tool h as "waymark_show" {:kind "secret" :id id})))))
    (testing "a member who did not enter it gets no link"
      (let [r (app-tool h (app-session! h "mom") "waymark_app_read" {:kind "secret" :id id})]
        (is (nil? (get-in r [:structuredContent :copy_link])))
        (is (not (leaks? r)))))))

;; ── the same person shows it (ticket 84de092e) ──────────────────────

;; what the row's page sends beside the cookie to show the value
(def ^:private shows {"x-waymark-show" "1"})

(defn- show [h id headers]
  (h {:request-method :post :uri (str "/api/secrets/" id "/show") :headers headers}))

(deftest the-person-who-may-copy-the-value-shows-it
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        answer (atom nil)
        logged (with-out-str
                 (binding [*err* *out*]
                   (reset! answer (show h id (merge shows (cookie "colton" "human"))))))
        resp @answer]
    (testing "their own web session gets the value, never cached"
      (is (= 200 (:status resp)))
      (is (= the-value (:value (wire/read-json (:body resp)))))
      (is (= "no-store" (get-in resp [:headers "Cache-Control"]))))
    (testing "the show is written on the row, who and when, and is no copy"
      (let [row (row-of eng id)]
        (is (= "colton" (get-in row [:data :shown_by])))
        (is (= clock (get-in row [:data :shown_at])))
        (is (nil? (get-in row [:data :copied_at])))))
    (testing "the value is in no log line"
      (is (not (str/includes? logged the-value))))
    (testing "and in no history entry, no row document and no query"
      (let [dev {"x-waymark-principal" "colton"}]
        (is (not (leaks? (transitions eng id))))
        (is (some #(= :shown (:action %)) (transitions eng id)))
        (is (not (leaks? (:body (GET h (str "/api/secrets/" id "/-/history") dev)))))
        (is (not (leaks? (:body (GET h (str "/api/secrets/" id) dev)))))
        (is (not (leaks? (:body (GET h "/api/secrets" dev)))))))))

(deftest every-other-caller-gets-an-absent-show
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        own (cookie "colton" "human")]
    (testing "a member who did not enter it"
      (is (absent? (show h id (merge shows (cookie "mom" "human"))))))
    (testing "an agent's session, as the agent door mints it"
      (is (absent? (show h id (merge shows (cookie "copy-clerk" "agent"))))))
    (testing "the owner named by dev headers, with no signed session"
      (is (absent? (show h id (merge shows {"x-waymark-principal" "colton"})))))
    (testing "the owner's own session without the page's header, with the copy's, or from another site"
      (is (absent? (show h id own)))
      (is (absent? (show h id (merge asks own))))
      (is (absent? (show h id (merge shows own {"sec-fetch-site" "cross-site"})))))
    (testing "the owner's own session wearing a grant, by header or as a guest"
      (is (refused? (show h id (merge shows own {"x-waymark-grant" "grant-copy-1"}))))
      (is (refused? (show h id (merge shows (cookie "colton" "human" {:grant "grant-copy-1"}))))))
    (testing "the owner's own session beside a bearer"
      (is (refused? (show h id (merge shows own {"authorization" "Bearer not-a-token"})))))
    (testing "no refusal stamped a show"
      (is (nil? (get-in (row-of eng id) [:data :shown_at]))))))

(deftest a-refused-show-says-show
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        empty-id (str (:id (:row (inv/create! eng :secret {:name "asked-for"}
                                              {:principal clerk}))))
        own (merge shows (cookie "colton" "human"))]
    (testing "a member who did not enter it is told they do not show it"
      (let [why (str (said (show h id (merge shows (cookie "mom" "human")))))]
        (is (re-find #"so you do not show it" why))
        (is (not (re-find #"copy" why)))))
    (testing "a row with no value says there is nothing to show"
      (is (re-find #"nothing to show\." (str (said (show h empty-id own))))))
    (testing "the copy keeps its own word"
      (is (re-find #"nothing to copy\." (str (said (copy h empty-id (merge asks (cookie "colton" "human"))))))))))

(deftest a-value-the-engine-minted-is-shown-to-nobody
  (let [{:keys [eng h]} (world)
        id (str (:id (:row (inv/create! eng :secret {:name "peer_key" :value the-value}
                                        {:principal secrets/engine-actor}))))]
    (is (absent? (show h id (merge shows (cookie "colton" "human")))))
    (is (nil? (get-in (row-of eng id) [:data :shown_at])))))

(deftest no-grant-and-no-app-act-walks-the-engine-show-door
  (let [{:keys [eng h]} (world)
        id (a-secret! eng colton)
        gid (str (:id (:row (inv/create! eng :grant
                                         {:audience (:id clerk)
                                          :scope [{:kind "secret"
                                                   :actions ["shown" "copied"]}]}
                                         {:principal colton}))))
        _ (inv/invoke! eng :grant gid :accept {} {:principal clerk})
        session {:principal clerk :visibility (grants/visibility eng gid clerk)}]
    (testing "through MCP"
      (let [r (tool! eng session "waymark_invoke"
                     {:kind "secret" :id id :action "shown" :input {:by "copy-clerk"}})]
        (is (:isError r))
        (is (not (leaks? r)))))
    (testing "through an app act"
      (let [as (app-session! h "colton")
            read (app-tool h as "waymark_app_read" {:kind "secret" :id id})
            r (app-tool h as "waymark_app_act"
                        {:kind "secret" :id id :action "shown" :input {:by "colton"}
                         :ticket (get-in read [:structuredContent :ticket])})]
        (is (:isError r))
        (is (not (leaks? r)))))
    (testing "no show was written"
      (is (nil? (get-in (row-of eng id) [:data :shown_at]))))))
