(ns waymark10.gate-proxy-test
  "The Gate hypermedia proxy (waymark-q95): the door that holds the
  leash and stores nothing.

  The acceptance, proven here against a STUBBED Gate — a fake rpc
  standing where the streamable-HTTP MCP client would speak, so no
  test depends on a live Gate on the household LAN:

  • the affordance document shows ONLY what the presented grant
    admits — a grant with email.read sees the read links and neither
    the send form nor the move form;
  • an ungranted invoke is refused (403/404) IN-PROCESS and never
    reaches Gate — the fake's call log is the proof;
  • a FILTERED grant naming a Gate power is refused where it is asked
    for (waymark-fp62.6.3.5): the gate row's entries name no
    `constraints`, and the narrow power's own cases live in
    waymark10/test/waymark10/narrow_power_test.clj;
  • a granted read returns Gate's payload, and a granted send
    forwards (with `why` translated to Gate's `__why`) and returns
    Gate's payload verbatim;
  • no rows are written — nothing is mirrored or stored.

  The in-memory twin hosts it, feed_test's own arrangement: the
  capability registry rides the app's resources (:app-opt-in), the
  tokens are minted as ROWS, and the grant/accept/wear loop is the
  ordinary machinery, un-special-cased."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.engine :as engine]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.seats :as seats]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

;; ── the stubbed Gate ────────────────────────────────────────────────

(def ^:private fake-tools
  "What the fake Gate's tools/list serves: the emila reads with an
  OPTIONAL __why (Gate's allow policy on the wire), the mutations
  with a REQUIRED one (its require_approval policy on the wire), a
  ynab pair — one read, one write — standing for the other rigs, and
  one gsd tool the map deliberately does not carry — proof that a
  tool outside the map does not exist through the door whatever Gate
  serves."
  [{:name "emila__inbox"
    :description "List recent inbox messages."
    :inputSchema {:type "object"
                  :properties {:folder {:type "string"}
                               :__why {:type "string"
                                       :description "Optional rationale."}}}}
   {:name "emila__search"
    :description "Search messages."
    :inputSchema {:type "object"
                  :properties {:query {:type "string"}
                               :__why {:type "string"}}
                  :required ["query"]}}
   {:name "emila__send"
    :description "Send an email."
    :inputSchema {:type "object"
                  :properties {:to {:type "string"}
                               :subject {:type "string"}
                               :body {:type "string"}
                               :__why {:type "string"
                                       :description "Required rationale."}}
                  :required ["to" "subject" "__why"]}}
   {:name "emila__move"
    :description "Move messages to a folder."
    :inputSchema {:type "object"
                  :properties {:uids {:type "array"}
                               :destination {:type "string"}
                               :__why {:type "string"}}
                  :required ["uids" "destination" "__why"]}}
   {:name "ynab__transactions"
    :description "List budget transactions."
    :inputSchema {:type "object"
                  :properties {:budget_id {:type "string"}
                               :__why {:type "string"}}}}
   {:name "ynab__update_transaction"
    :description "Update one transaction."
    :inputSchema {:type "object"
                  :properties {:transaction_id {:type "string"}
                               :category_id {:type "string"}
                               :__why {:type "string"
                                       :description "Required rationale."}}
                  :required ["transaction_id" "__why"]}}
   {:name "gsd__agenda"
    :description "Not in the map — never projected."
    :inputSchema {:type "object" :properties {}}}])

(defn- fake-gate
  "An rpc caller shaped exactly as gate-proxy/http-rpc's answer —
  (fn [method params]) → the JSON-RPC :result — that records every
  call it is asked to make. The log IS the wire: an entry here is a
  request that reached Gate, and the never-reaches-Gate half of the
  acceptance is its absence."
  [log]
  (fn [method params]
    (swap! log conj {:method method :params params})
    (case method
      "tools/list" {:tools fake-tools}
      "tools/call" {:content [{:type "text"
                               :text (str "gate answered " (:name params))}]
                    :isError false})))

;; ── the world ───────────────────────────────────────────────────────

(defn- call!
  "One request through the real handler — wrap-identity, the router,
  the problem boundary, everything. Headers are the caller's WHOLE
  identity: none passed is the anonymous knock."
  [eng method uri & {:keys [body query headers]}]
  (let [resp ((engine/handler eng)
              (cond-> {:request-method method :uri uri
                       :headers (merge {"content-type" "application/json"}
                                       headers)}
                query (assoc :query-string query)
                body (assoc :body (wire/write-json body))))]
    (assoc resp :doc (some-> (:body resp) wire/read-json))))

(def ^:private as-mom {"x-waymark-principal" "mom"})
(def ^:private as-claude {"x-waymark-principal" "claude"
                          "x-waymark-actor-type" "agent"})

(defn- boot
  "An engine over the fake, with the bridge row (spec-mcp-servers
  R-13) seeded: the row named gate, passthrough, whose client is the
  fake handed in through the services seam — no URL, no socket, no
  live Gate anywhere in this namespace. The seed's create discovers
  the fake's tools onto the row, which is the one tools/list the log
  carries before any test reads."
  [log]
  (doto (engine/engine {:storage (memory/storage)
                        ;; the capability registry rides the app's own
                        ;; resources (:app-opt-in), exactly as workqueue10
                        ;; declares it
                        :resources [caps/capability]
                        :services {:mcp-servers {:gate-rpc (fake-gate log)}}})
    (gate/ensure-gate-row!)))

(defn- mint-capabilities!
  "The email tokens plus the ynab pair as ROWS — a scope entry
  wearing a dot is judged against the registry, so the vocabulary
  must exist before a grant can name it (workqueue10's boot seed
  does this in deployment). ynab stands in for the other rigs: one
  read token, one write, so a non-email row of the map is proven
  end-to-end too."
  [eng]
  (doseq [[token description] [["email.read" "Read email through Gate."]
                               ["email.send" "Send email through Gate."]
                               ["email.move" "File email through Gate."]
                               ["ynab.read" "Read the budget through Gate."]
                               ["ynab.write" "Write the budget through Gate."]]]
    (let [r (call! eng :post "/api/capabilities"
                   :headers as-mom
                   :body {:token token :description description
                          :enforced_by "this engine's own gate door"})]
      (is (= 201 (:status r)) (pr-str (:doc r))))))

(defn- wear!
  "Mint a grant for claude over `scope`, accept it as claude, and
  answer the headers claude wears presenting it."
  [eng scope]
  (let [minted (call! eng :post "/api/grants"
                      :headers as-mom
                      :body {:audience "claude" :scope scope})
        _ (is (= 201 (:status minted)) (pr-str (:doc minted)))
        gid (last (str/split (str (get-in minted [:doc :self])) #"/"))
        accepted (call! eng :post (str "/api/grants/" gid "/-/accept")
                        :headers as-claude)]
    (is (= 200 (:status accepted)) (pr-str (:doc accepted)))
    (assoc as-claude "x-waymark-grant" gid)))

(defn- row-census
  "Every kind's row count, over the storage protocol — the
  nothing-is-stored half of the acceptance is this map not moving."
  [eng]
  (into (sorted-map)
        (map (fn [k]
               [k (count (store/with-tx (:storage eng)
                           (fn [tx] (store/query-rows (:storage eng) tx k
                                                      {} {:limit 1000}))))]))
        (keys (inv/resources eng))))

(defn- gate-calls [log] (filterv #(= "tools/call" (:method %)) @log))

;; ── the gate row's powers are the policy ────────────────────────────

(defn- flattened
  "A powers list as the old map's shape: tool name → token."
  [powers]
  (into {} (for [{:keys [power tools]} powers, tool tools] [tool power])))

(deftest the-gate-rows-powers-carry-the-old-map-exactly
  (is (= {;; emila — email
          "emila__inbox" "email.read"
          "emila__list_messages" "email.read"
          "emila__search" "email.read"
          "emila__read" "email.read"
          "emila__read_batch" "email.read"
          "emila__download_attachment" "email.read"
          "emila__summary" "email.read"
          "emila__folders" "email.read"
          "emila__move" "email.move"
          "emila__move_from_sender" "email.move"
          "emila__send" "email.send"
          ;; tgram — telegram
          "tgram__get_messages" "telegram.read"
          "tgram__list_chats" "telegram.read"
          "tgram__search_messages" "telegram.read"
          "tgram__search_all_chats" "telegram.read"
          "tgram__send_message" "telegram.send"
          ;; messa — the phone's texts
          "messa__threads" "messages.read"
          "messa__read_messages" "messages.read"
          "messa__reset" "messages.read"
          ;; keep — the household's notes (read-only rig)
          "keep__list_notes" "notes.read"
          "keep__search" "notes.read"
          "keep__read" "notes.read"
          ;; ynab — the budget
          "ynab__accounts" "ynab.read"
          "ynab__transactions" "ynab.read"
          "ynab__budget_month" "ynab.read"
          "ynab__categories" "ynab.read"
          "ynab__update_transaction" "ynab.write"
          "ynab__split_transaction" "ynab.write"
          "ynab__bulk_approve" "ynab.write"
          "ynab__create_transaction" "ynab.write"
          ;; amzn — amazon
          "amzn__orders" "amazon.read"
          "amzn__search" "amazon.read"
          "amzn__product_details" "amazon.read"
          "amzn__view_cart" "amazon.read"
          "amzn__reset" "amazon.read"
          "amzn__add_to_cart" "amazon.cart"
          ;; costco — warehouse receipts (read-only rig)
          "costco__receipts" "costco.read"
          "costco__receipt" "costco.read"
          "costco__captured" "costco.read"
          "costco__login" "costco.read"
          "costco__reset" "costco.read"}
         (flattened servers/gate-seed-powers))
      "the seed of the gate row's powers IS the old map, entry for
       entry — a changed row is a changed law, and this test is the
       diff a reviewer reads")
  (is (not-any? #(str/starts-with? % "gsd__")
                (keys (flattened servers/gate-seed-powers)))
      "gsd__* is deliberately absent: waymark owns tasks and calendar
       natively (workqueue10/calendar10), per the bead's decision")
  (testing "acceptance 8: the static map is gone from gate_proxy.clj,
            and the seeded row carries the policy instead"
    (is (nil? (ns-resolve 'waymark10.server.gate-proxy 'tool-capability)))
    (let [eng (boot (atom []))
          row (servers/row-by-name eng "gate")]
      (is (true? (get-in row [:data :passthrough])))
      (is (= servers/gate-seed-powers (get-in row [:data :powers])))
      (is (= "email.read" (servers/capability-of eng "emila__read"))
          "emila__read resolves through the passthrough row to the
           token the map used to bind it to")
      (is (true? (servers/why-required? eng "emila__send")))
      (is (false? (servers/why-required? eng "emila__read"))))))

;; ── acceptance 1: the affordance document is the grant's shadow ─────

(deftest the-affordance-document-shows-only-what-the-grant-admits
  (let [log (atom [])
        eng (boot log)]
    (mint-capabilities! eng)

    (testing "email.read alone: the read links, and neither mutation form"
      (let [worn (wear! eng [{:kind "email.read" :actions []}])
            r (call! eng :get "/api/-/gate" :headers worn)
            doc (:doc r)]
        (is (= 200 (:status r)) (pr-str doc))
        (is (= #{:emila__inbox :emila__search} (set (keys (:links doc))))
            "Gate's live reads ∩ the grant — and gsd__agenda, live at
             Gate but absent from the map, does not exist here")
        (is (= {} (:actions doc))
            "no email.send and no email.move means no forms at all")
        (is (not (str/includes? (str (:body r)) "emila__send"))
            "the send tool's NAME is not in the document either")
        (testing "…and a read affordance is Gate's own schema, why-surfaced"
          (let [inbox (get-in doc [:links :emila__inbox])]
            (is (= "/api/-/gate/emila__inbox" (:href inbox)))
            (is (= "POST" (:method inbox)))
            (is (= "email.read" (:capability inbox)))
            (is (contains? (get-in inbox [:input :properties]) :folder)
                "the input schema is Gate's own")
            (is (contains? (get-in inbox [:input :properties]) :why))
            (is (not (contains? (get-in inbox [:input :properties]) :__why))
                "Gate's __why convention crosses this surface as `why`")))))

    (testing "email.read + email.send: the send form appears, move stays out"
      (let [worn (wear! eng [{:kind "email.read" :actions []}
                             {:kind "email.send" :actions []}])
            doc (:doc (call! eng :get "/api/-/gate" :headers worn))
            send (get-in doc [:actions :emila__send])]
        (is (= #{:emila__inbox :emila__search} (set (keys (:links doc)))))
        (is (= #{:emila__send} (set (keys (:actions doc))))
            "email.move is not worn, so emila__move is not offered")
        (is (= "email.send" (:capability send)))
        (is (true? (get-in send [:why :required]))
            "a mutation says out loud that a human will read the why")
        (is (= ["to" "subject" "why"] (get-in send [:input :required]))
            "…and the form's required list speaks `why`, not `__why`")))

    (testing "a grant admitting nothing reads an empty document — and
              Gate is never contacted for it"
      (let [before (count @log)
            bare (:doc (call! eng :get "/api/-/gate" :headers as-claude))
            human (:doc (call! eng :get "/api/-/gate" :headers as-mom))]
        (is (= {} (:links bare)))
        (is (= {} (:actions bare)))
        (is (some? (:ask bare))
            "empty is not silent: the way to ask rides the document")
        (is (= {} (:links human)))
        (is (= {} (:actions human))
            "an unscoped human is not excused either — a capability is
             worn, never inherited from being trusted")
        (is (= before (count @log))
            "no admitted token, no wire: the fake heard nothing")))

    (testing "a FILTERED grant on a Gate power never mints at all
              (waymark-fp62.6.3.5): the gate row's entries name no
              `constraints`, so there is no field this door was taught
              to hold itself to, and the refusal lands at the ASK
              rather than at the door — earlier, and where a person
              can respell it"
      (let [minted (call! eng :post "/api/grants"
                          :headers as-mom
                          :body {:audience "claude"
                                 :scope [{:kind "email.read" :actions []
                                          :filter {:folder "Receipts"}}]})]
        (is (= 409 (:status minted)) (pr-str (:doc minted)))
        (is (= "scope-filters-are-filterable" (str (get-in minted [:doc :guard]))))
        (is (str/includes? (str (get-in minted [:doc :detail])) "folder")
            "the refusal spells the field that failed")))

    (testing "the anonymous get the feed door's own 404"
      (is (= 404 (:status (call! eng :get "/api/-/gate")))))))

;; ── acceptance 2: an ungranted invoke never reaches Gate ────────────

(deftest an-ungranted-invoke-is-refused-in-process
  (let [log (atom [])
        eng (boot log)]
    (mint-capabilities! eng)
    (let [read-only (wear! eng [{:kind "email.read" :actions []}])]

      (testing "email.read does not admit emila__send — 403, the ask
                named, and the fake's call log stays empty"
        (let [r (call! eng :post "/api/-/gate/emila__send"
                       :headers read-only
                       :body {:to "x@y.z" :subject "hi" :body "…"
                              :why "because"})]
          (is (= 403 (:status r)) (pr-str (:doc r)))
          (is (str/includes? (str (get-in r [:doc :detail])) "email.send")
              "capabilities are words: the refusal says what to ask for")
          (is (seq (get-in r [:doc :remedies])))
          (is (= [] (gate-calls log)) "nothing was forwarded")))

      (testing "no grant at all is the same in-process refusal"
        (let [r (call! eng :post "/api/-/gate/emila__inbox"
                       :headers as-claude :body {})]
          (is (= 403 (:status r)))
          (is (= [] (gate-calls log)))))

      (testing "a tool outside the map does not exist — 404, even
                though the fake Gate serves gsd__agenda live"
        (let [r (call! eng :post "/api/-/gate/gsd__agenda"
                       :headers read-only :body {})]
          (is (= 404 (:status r)))
          (is (= [] (gate-calls log)))))

      (testing "a filtered grant on a Gate power cannot be worn here at
                all (waymark-fp62.6.3.5): it is refused where it is
                asked for, so no filtered call ever reaches this door
                and the fake hears nothing"
        (let [minted (call! eng :post "/api/grants"
                            :headers as-mom
                            :body {:audience "claude"
                                   :scope [{:kind "email.move" :actions []
                                            :filter {:folder "Receipts"}}]})]
          (is (= 409 (:status minted)) (pr-str (:doc minted)))
          (is (= "scope-filters-are-filterable"
                 (str (get-in minted [:doc :guard]))))
          (is (= [] (gate-calls log)))))

      (testing "the anonymous 404 before any judgment at all"
        (is (= 404 (:status (call! eng :post "/api/-/gate/emila__inbox"
                                   :body {}))))
        (is (= [] (gate-calls log)))))))

;; ── acceptance 3: a granted call forwards, verbatim, storing nothing ─

(deftest a-granted-read-and-a-granted-send-reach-the-forward-path
  (let [log (atom [])
        eng (boot log)]
    (mint-capabilities! eng)
    (let [worn (wear! eng [{:kind "email.read" :actions []}
                           {:kind "email.send" :actions []}])
          before (row-census eng)]

      (testing "a granted read forwards and answers Gate's payload"
        (let [r (call! eng :post "/api/-/gate/emila__inbox"
                       :headers worn :body {:folder "INBOX"})]
          (is (= 200 (:status r)) (pr-str (:doc r)))
          (is (= "gate answered emila__inbox"
                 (get-in r [:doc :content 0 :text]))
              "Gate's CallToolResult, verbatim — content, isError, all")
          (is (false? (get-in r [:doc :isError])))
          (let [call (last (gate-calls log))]
            (is (= "emila__inbox" (get-in call [:params :name])))
            (is (= {:folder "INBOX"} (get-in call [:params :arguments]))))))

      (testing "a granted send forwards with `why` translated to
                Gate's own `__why`"
        (let [r (call! eng :post "/api/-/gate/emila__send"
                       :headers worn
                       :body {:to "x@y.z" :subject "hi" :body "…"
                              :why "the household asked"})]
          (is (= 200 (:status r)) (pr-str (:doc r)))
          (is (= "gate answered emila__send"
                 (get-in r [:doc :content 0 :text])))
          (let [args (get-in (last (gate-calls log)) [:params :arguments])]
            (is (= "the household asked" (:__why args))
                "Gate's approver reads the sentence the caller wrote")
            (is (not (contains? args :why))
                "…and the translation left no second spelling behind")
            (is (= {:to "x@y.z" :subject "hi" :body "…"}
                   (dissoc args :__why))))))

      (testing "an empty body forwards as empty arguments, not a 500"
        (let [r (call! eng :post "/api/-/gate/emila__inbox" :headers worn)]
          (is (= 200 (:status r)))
          (is (= {} (get-in (last (gate-calls log)) [:params :arguments])))))

      (testing "and NOTHING was stored: no kind in this engine grew a
                row — the payload passed through, mirrored nowhere"
        (is (= before (row-census eng)))
        (is (not (contains? (inv/resources eng) :gate))
            "the proxy is not a resource kind and never becomes one")))))

;; ── acceptance 4: the MCP surface is the SAME core, projected ───────

(def ^:private the-fixed
  ["waymark_discover" "waymark_schema" "waymark_query"
   "waymark_get" "waymark_invoke"
   ;; the pursuit tool (GRAIL 3/3), beside waymark_invoke
   "waymark_pursue"
   "waymark_history"
   ;; the seventh fixed tool (waymark-pywy.3)
   "waymark_resolve"
   ;; the in-flight read (ticket 524a4705)
   "waymark_in_flight"
   ;; the held read (ticket 14cbd2f4)
   "waymark_held"
   ;; the seat's inbox read (ticket 2a2efae1)
   "waymark_inbox"
   ;; the sitter's checkpoint (ticket e52f6cd8)
   "waymark_checkpoint"
   ;; the eighth (spec-seat.md R-12.14): the keyed sitter session's
   ;; door, present for every caller and called only by a session that
   ;; was handed a key
   "waymark_sit"
   ;; the two power tools (waymark-912p): the Gate door's MCP surface,
   ;; present for every caller from the first connect
   "waymark_powers" "waymark_power"])

(defn- mcp!
  "One JSON-RPC message at /api/-/mcp through the real handler —
  wrap-identity, the router, the mcp message layer, everything —
  answering {:status … :result … :error …}."
  [eng headers method params]
  (let [r (call! eng :post "/api/-/mcp"
                 :headers headers
                 :body (cond-> {:jsonrpc "2.0" :id 1 :method method}
                         params (assoc :params params)))]
    (assoc r :result (get-in r [:doc :result])
           :rpc-error (get-in r [:doc :error]))))

(defn- powers!
  "waymark_powers through the real handler: the affordance document
  as the tool answered it (the text block parsed back), plus the raw
  result for isError checks."
  [eng headers]
  (let [r (mcp! eng headers "tools/call" {:name "waymark_powers" :arguments {}})
        out (:result r)]
    (assoc r :powers (some-> (get-in out [:content 0 :text]) wire/read-json))))

(deftest the-mcp-surface-projects-the-same-core
  (let [log (atom [])
        eng (boot log)]
    (mint-capabilities! eng)

    (testing "no gate grant: tools/list is EXACTLY the fixed tools —
              the power tools included — and Gate is never contacted;
              waymark_powers reads an empty document carrying the ask"
      (let [r (mcp! eng as-claude "tools/list" nil)
            names (mapv :name (:tools (:result r)))]
        (is (= 200 (:status r)) (pr-str (:doc r)))
        (is (= the-fixed names) "the list is static: nothing appended, ever")
        (is (= [] (gate-calls log)) "no admitted token, no wire"))
      (let [{:keys [status result powers]} (powers! eng as-claude)]
        (is (= 200 status))
        (is (false? (:isError result)))
        (is (= {} (:links powers)))
        (is (= {} (:actions powers)))
        (is (= "/api/approval_requests" (get-in powers [:ask :href])))
        (is (= [] (gate-calls log)) "an empty document costs no wire either")))

    (testing "a grant does NOT change tools/list; waymark_powers shows
              the admitted Gate tools, each wearing Gate's own schema,
              why-translated"
      (let [worn (wear! eng [{:kind "email.read" :actions []}
                             {:kind "ynab.read" :actions []}])
            names (mapv :name (:tools (:result (mcp! eng worn "tools/list" nil))))
            {:keys [powers]} (powers! eng worn)]
        (is (= the-fixed names)
            "the same list the ungranted caller saw — a grant is read
             through waymark_powers, not off the tool list")
        (is (= #{:emila__inbox :emila__search :ynab__transactions}
               (set (keys (:links powers))))
            "Gate's live tools ∩ the grant — no email.send means no
             emila__send, no ynab.write means no ynab__update_transaction,
             and gsd__agenda (outside the map) does not exist here")
        (is (= {} (:actions powers)) "no mutation token, no forms")
        (let [ynab (get-in powers [:links :ynab__transactions])]
          (is (= "List budget transactions." (:description ynab)))
          (is (= "ynab.read" (:capability ynab)))
          (is (contains? (get-in ynab [:input :properties]) :budget_id)
              "the input schema is Gate's own")
          (is (contains? (get-in ynab [:input :properties]) :why))
          (is (not (contains? (get-in ynab [:input :properties]) :__why))
              "Gate's __why convention crosses this surface as `why`,
               exactly as it does the hypermedia door"))))

    (testing "waymark_power on a granted gate tool answers Gate's
              CallToolResult VERBATIM"
      (let [worn (wear! eng [{:kind "ynab.read" :actions []}])
            r (mcp! eng worn "tools/call"
                    {:name "waymark_power"
                     :arguments {:tool "ynab__transactions"
                                 :arguments {:budget_id "b1"}}})
            out (:result r)]
        (is (= 200 (:status r)) (pr-str (:doc r)))
        (is (= "gate answered ynab__transactions"
               (get-in out [:content 0 :text])))
        (is (false? (:isError out)))
        (let [call (last (gate-calls log))]
          (is (= "ynab__transactions" (get-in call [:params :name])))
          (is (= {:budget_id "b1"} (get-in call [:params :arguments]))))))

    (testing "waymark_power on an UNGRANTED gate tool refuses as isError
              TOOL OUTPUT — the surface's standing posture, never a
              thrown HTTP problem — and never reaches Gate"
      (let [worn (wear! eng [{:kind "ynab.read" :actions []}])
            before (count (gate-calls log))
            r (mcp! eng worn "tools/call"
                    {:name "waymark_power"
                     :arguments {:tool "ynab__update_transaction"
                                 :arguments {:transaction_id "t1"
                                             :why "fix the category"}}})
            out (:result r)]
        (is (= 200 (:status r))
            "the transport answered a tool RESULT, not a problem status")
        (is (nil? (:rpc-error r)) "…and not a JSON-RPC error either")
        (is (true? (:isError out)))
        (is (str/includes? (str (get-in out [:content 0 :text])) "ynab.write")
            "capabilities are words: the refusal names the ask")
        (is (= before (count (gate-calls log))) "nothing was forwarded")))

    (testing "a granted MUTATION forwards with `why` translated to
              Gate's own `__why`, verbatim answer back"
      (let [worn (wear! eng [{:kind "ynab.write" :actions []}])
            r (mcp! eng worn "tools/call"
                    {:name "waymark_power"
                     :arguments {:tool "ynab__update_transaction"
                                 :arguments {:transaction_id "t1"
                                             :why "the household asked"}}})
            out (:result r)]
        (is (= 200 (:status r)) (pr-str (:doc r)))
        (is (false? (:isError out)))
        (is (= "gate answered ynab__update_transaction"
               (get-in out [:content 0 :text])))
        (let [args (get-in (last (gate-calls log)) [:params :arguments])]
          (is (= "the household asked" (:__why args)))
          (is (not (contains? args :why))))))

    (testing "a gate tool OUTSIDE the map does not exist through
              waymark_power — a not-found refusal as tool output,
              whatever Gate serves — and a Gate tool NAME is no longer
              a tool of this surface at all: the spec's protocol error"
      (let [worn (wear! eng [{:kind "ynab.read" :actions []}])
            r (mcp! eng worn "tools/call"
                    {:name "waymark_power"
                     :arguments {:tool "gsd__agenda" :arguments {}}})
            bare (mcp! eng worn "tools/call"
                       {:name "ynab__transactions" :arguments {:budget_id "b1"}})]
        (is (= 200 (:status r)))
        (is (true? (get-in r [:result :isError])))
        (is (some? (:rpc-error bare)) "the appended spelling is gone")
        (is (nil? (:result bare)))
        (is (= [] (filterv #(= "gsd__agenda" (get-in % [:params :name]))
                           (gate-calls log))))))))

;; ── acceptance 5: a non-email row walks BOTH surfaces ───────────────

(deftest a-ynab-token-works-through-both-surfaces
  (let [log (atom [])
        eng (boot log)]
    (mint-capabilities! eng)
    (let [worn (wear! eng [{:kind "ynab.read" :actions []}])]

      (testing "the hypermedia door: ynab.read sees the ynab read link
                and neither mutation form"
        (let [doc (:doc (call! eng :get "/api/-/gate" :headers worn))]
          (is (= #{:ynab__transactions} (set (keys (:links doc)))))
          (is (= {} (:actions doc)))
          (is (= "ynab.read"
                 (get-in doc [:links :ynab__transactions :capability])))))

      (testing "the MCP surface: the same tool, in waymark_powers —
                and the tool list untouched"
        (let [names (mapv :name (:tools (:result (mcp! eng worn
                                                       "tools/list" nil))))
              {:keys [powers]} (powers! eng worn)]
          (is (= the-fixed names))
          (is (= [:ynab__transactions] (vec (keys (:links powers)))))
          (is (= {} (:actions powers)))))

      (testing "a granted read forwards through the hypermedia door"
        (let [r (call! eng :post "/api/-/gate/ynab__transactions"
                       :headers worn :body {:budget_id "b1"})]
          (is (= 200 (:status r)) (pr-str (:doc r)))
          (is (= "gate answered ynab__transactions"
                 (get-in r [:doc :content 0 :text])))))

      (testing "the ungranted ynab write is refused on BOTH surfaces,
                in-process, and never reaches Gate"
        (let [before (count (gate-calls log))
              http (call! eng :post "/api/-/gate/ynab__update_transaction"
                          :headers worn
                          :body {:transaction_id "t1" :why "because"})
              mcp (mcp! eng worn "tools/call"
                        {:name "waymark_power"
                         :arguments {:tool "ynab__update_transaction"
                                     :arguments {:transaction_id "t1"
                                                 :why "because"}}})]
          (is (= 403 (:status http))
              "the hypermedia door's posture: a thrown 403 problem")
          (is (str/includes? (str (get-in http [:doc :detail])) "ynab.write"))
          (is (true? (get-in mcp [:result :isError]))
              "the MCP surface's posture: the same refusal as isError
               tool output")
          (is (= before (count (gate-calls log)))
              "identical enforcement underneath — neither surface let
               the call touch the wire"))))))

;; ── a server whose own tool asks for the why (ticket ad0847ec) ──────

(def ^:private home-tools
  "A server that is not Gate. `label_set` and `helper_put` name `why`
  as their own REQUIRED input, because the server writes the sentence
  to its logbook; `scene_run` names none."
  [{:name "label_set" :description "Set one label."
    :inputSchema {:type "object"
                  :properties {:label {:type "string"}
                               :why {:type "string"}}
                  :required ["label" "why"]}}
   {:name "helper_put" :description "Write one helper."
    :inputSchema {:type "object"
                  :properties {:name {:type "string"}
                               :why {:type "string"}}
                  :required ["name" "why"]}}
   {:name "scene_run" :description "Run one scene."
    :inputSchema {:type "object"
                  :properties {:name {:type "string"}}}}
   {:name "dial_set" :description "Set one dial."
    :inputSchema {:type "object"
                  :properties {:level {:type "integer"}
                               :gain {:type "number"}
                               :on {:type "boolean"}
                               :label {:type "string"}}}}])

(def ^:private home-owner (t/principal {:id "colton" :display "Colton"}))

(def ^:private home-approver
  (t/principal {:id "mom" :display "Mom" :roles #{"approver"}}))

(def ^:private home-clerk
  (t/principal {:id "home-clerk" :type :agent :display "Clerk"
                :model "gate-proxy-test-model"}))

(defn- home-world
  "One engine whose one server row is `home`, not passthrough, and
  the clerk wearing its three powers. → {:eng :log :session}."
  []
  (let [log (atom [])
        client (fn [method params]
                 (swap! log conj {:method method :params params})
                 (case method
                   "tools/list" {:tools home-tools}
                   "tools/call" {:content [{:type "text" :text "home answered"}]
                                 :isError false}))
        eng (engine/engine {:storage (memory/storage)
                            :resources [caps/capability]
                            :services {:mcp-servers
                                       {:client-fn
                                        (fn [row]
                                          (when (= "home"
                                                   (get-in row [:data :name]))
                                            client))}}})
        tokens ["home.label" "home.helper" "home.scene"]]
    (doseq [token tokens]
      (inv/create! eng :capability
                   {:token token
                    :description (str token " through a server row.")
                    :enforced_by "this engine's own power door"}
                   {:principal home-owner}))
    (inv/create! eng :mcp_server
                 {:name "home" :transport "http"
                  :url "http://fake.invalid/mcp/"
                  :powers [{:power "home.label" :tools ["label_set"]
                            :approval "why"}
                           {:power "home.helper" :tools ["helper_put"]
                            :approval "person"}
                           {:power "home.scene" :tools ["scene_run" "dial_set"]
                            :approval "why"}]}
                 {:principal home-owner})
    (let [gid (str (:id (:row (inv/create!
                               eng :grant
                               {:audience (:id home-clerk)
                                :scope (mapv #(hash-map :kind % :actions [])
                                             tokens)}
                               {:principal home-owner}))))]
      (inv/invoke! eng :grant gid :accept {} {:principal home-clerk})
      {:eng eng :log log
       :session {:principal home-clerk
                 :visibility (grants/visibility eng gid home-clerk)}})))

(defn- home-power!
  "One waymark_power call through the whole message layer → the result."
  [{:keys [eng session]} tool args]
  (get-in (mcp/message eng (mcp/door eng) (gate/rpc-of eng) session
                       {:jsonrpc "2.0" :id 1 :method "tools/call"
                        :params {:name "waymark_power"
                                 :arguments {:tool tool :arguments args}}})
          [:result]))

(deftest a-servers-own-why-reaches-it-and-a-server-that-names-none-gets-none
  ;; the passthrough half — Gate's row still receives `__why` — is
  ;; a-granted-read-and-a-granted-send-reach-the-forward-path above
  (let [{:keys [eng log] :as w} (home-world)
        sentence "The owner asked for it."
        sent #(get-in (last (gate-calls log)) [:params :arguments])]

    (testing "a tool whose schema names `why` receives it, called directly"
      (let [out (home-power! w "home__label_set"
                             {:label "porch" :why sentence})]
        (is (false? (:isError out)) (pr-str out))
        (is (= {:label "porch" :why sentence} (sent))
            "the server asked for the sentence, so it is forwarded")))

    (testing "a tool whose schema names none does not, though the entry
              demands a why of the caller"
      (let [out (home-power! w "home__scene_run"
                             {:name "dusk" :why sentence})]
        (is (false? (:isError out)) (pr-str out))
        (is (= {:name "dusk"} (sent))
            "this door's own why is not the server's argument")))

    (testing "a held call keeps the server's `why` through the allow"
      (let [before (count (gate-calls log))
            out (home-power! w "home__helper_put"
                             {:name "away" :why sentence})
            id (str (:held_call (wire/read-json
                                 (str (get-in out [:content 0 :text])))))
            row #(inv/decode-row
                  (get (inv/resources eng) :held_call)
                  (store/with-tx (:storage eng)
                    (fn [tx] (store/load-row (:storage eng) tx :held_call
                                             id {}))))]
        (is (false? (:isError out)) (pr-str out))
        (is (= before (count (gate-calls log)))
            "held: the server heard nothing before the tap")
        (is (= {:name "away" :why sentence} (get-in (row) [:data :forward]))
            "the forward written at birth carries the why")
        (held/after-allow!
         eng (get (inv/resources eng) :held_call) :allow
         (inv/invoke! eng :held_call id :allow {} {:principal home-approver}))
        (is (= (inc before) (count (gate-calls log))) "once, after the tap")
        (is (= "helper_put" (get-in (last (gate-calls log)) [:params :name])))
        (is (= {:name "away" :why sentence} (sent))
            "and the allow forwards what the server requires")))))

;; ── a scalar sent as a string (ticket 5a887d35) ─────────────────────

(deftest a-scalar-sent-as-a-string-is-made-the-type-it-names
  (let [{:keys [eng log session] :as w} (home-world)
        sentence "The owner asked for it."
        sent #(get-in (last (gate-calls log)) [:params :arguments])
        call! #(home-power! w "home__dial_set" (assoc % :why sentence))
        refused (fn [args]
                  (try (gate/invoke-for (gate/rpc-of eng) (:visibility session)
                                        "home__dial_set" (assoc args :why sentence))
                       nil
                       (catch clojure.lang.ExceptionInfo e
                         (str (ex-message e) (pr-str (ex-data e))))))]

    (testing "\"20\" for the integer forwards 20, and the answer comes back"
      (let [out (call! {:level "20"})]
        (is (false? (:isError out)) (pr-str out))
        (is (= "home answered" (get-in out [:content 0 :text])))
        (is (= {:level 20} (sent)))))

    (testing "20.0 for the integer forwards 20"
      (call! {:level 20.0})
      (is (= {:level 20} (sent)))
      (is (integer? (:level (sent)))))

    (testing "\"true\" for the boolean and \"1.5\" for the number"
      (call! {:on "true" :gain "1.5"})
      (is (= {:on true :gain 1.5} (sent))))

    (testing "what would lose something is refused as before, unforwarded"
      (doseq [[args field] [[{:level "abc"} "level"]
                            [{:level true} "level"]
                            [{:on "yes"} "on"]]]
        (let [before (count (gate-calls log))
              said (refused args)]
          (is (some? said) (pr-str args))
          (is (str/includes? (str said) "invalid-arguments") said)
          (is (str/includes? (str said) (str "`" field "` takes")) said)
          (is (= before (count (gate-calls log))) (pr-str args)))))

    (testing "a string property keeps \"20\" a string"
      (call! {:label "20"})
      (is (= {:label "20"} (sent))))))

;; ── pacing (ticket c785073c) ─────────────────────────────────────────

(defn- fake-clock
  "A clock whose sleep moves it, so a hold takes no wall time."
  []
  (let [t (atom 1000000)]
    {:now #(deref t) :sleep #(swap! t + (long %)) :t t}))

(defn- answer-of [text] {:content [{:type "text" :text text}]})

(deftest a-sitting-polling-a-read-is-held-until-the-answer-changes
  (let [clock (fake-clock)
        elapsed (let [t0 (atom 0)] {:start #(reset! t0 @(:t clock))
                                    :ms #(- @(:t clock) @t0)})
        sitting (str "pace-" (random-uuid))
        k [sitting (gate/call-hash "bench__status" {:repo "r"})]
        calls (atom 0)
        pending #(do (swap! calls inc) (answer-of "pending"))]
    (testing "the first call answers at once"
      ((:start elapsed))
      (is (= 1 (second (gate/paced-call k true pending clock))))
      (is (= 1 @calls))
      (is (zero? ((:ms elapsed)))))
    (testing "a repeat whose answer did not change is held, run again, to the hold's end"
      ((:start elapsed))
      (let [[a n] (gate/paced-call k true pending clock)]
        (is (= "pending" (get-in a [:content 0 :text])))
        (is (= 2 n))
        (is (< 2 @calls) "run again while it was held")
        (is (pos? ((:ms elapsed))))
        (is (<= ((:ms elapsed)) (* 1000 gate/read-hold-seconds)))))
    (testing "a held read answers as soon as its answer changes"
      ((:start elapsed))
      (let [runs (atom 0)
            changing #(if (< (swap! runs inc) 3) (answer-of "pending") (answer-of "passed"))
            [a] (gate/paced-call k true changing clock)]
        (is (= "passed" (get-in a [:content 0 :text])))
        (is (= 3 @runs))
        (is (< ((:ms elapsed)) (* 1000 gate/read-hold-seconds)))))
    (testing "an answer unlike the one last read is answered at once"
      ((:start elapsed))
      (gate/paced-call k true pending clock)
      (is (zero? ((:ms elapsed)))))
    (testing "a changed argument is answered at once"
      ((:start elapsed))
      (gate/paced-call [sitting (gate/call-hash "bench__status" {:repo "other"})]
                       true pending clock)
      (is (zero? ((:ms elapsed)))))
    (testing "a write is never run again, only answered"
      ((:start elapsed))
      (let [kw [sitting (gate/call-hash "bench__edit" {:path "a"})]
            writes (atom 0)
            w #(do (swap! writes inc) {:ok true})]
        (dotimes [_ 3] (gate/paced-call kw false w clock))
        (is (= 3 @writes))
        (is (zero? ((:ms elapsed))))))
    (testing "a call no sitting makes is never paced"
      ((:start elapsed))
      (dotimes [_ 3] (gate/paced-call nil true pending clock))
      (is (zero? ((:ms elapsed)))))))

(deftest the-call-hash-and-the-read-marks
  (testing "key order, key spelling and the why do not change a call"
    (is (= (gate/call-hash "t" {:a 1 :b {:c 2 :d 3} :why "one"})
           (gate/call-hash "t" {"b" {"d" 3 "c" 2} "a" 1 :__why "two"})))
    (is (not= (gate/call-hash "t" {:a 1}) (gate/call-hash "t" {:a 2}))))
  (testing "a read is named by the entry's reads, or marked by its server"
    (is (gate/read-tool? {:data {:tools []}} {:reads ["bench__status"]}
                         "bench__status" "status"))
    (is (gate/read-tool? {:data {:tools [{:name "status" :read_only true}]}} {}
                         "bench__status" "status"))
    (is (not (gate/read-tool? {:data {:tools [{:name "prepare"}]}}
                              {:reads ["bench__status"]}
                              "bench__prepare" "prepare"))
        "a tool nothing marks is a write"))
  (testing "the mirror keeps MCP's readOnlyHint"
    (is (true? (:read_only (#'servers/mirror-entry
                            {:name "status" :annotations {:readOnlyHint true}}))))
    (is (not (contains? (#'servers/mirror-entry {:name "prepare"}) :read_only)))))

(deftest an-unknown-argument-teaches-the-pacing
  (let [e (try (#'gate/refuse-shape
                "bench__status"
                {:type "object" :properties {:repo {:type "string"}}
                 :additionalProperties false}
                false
                [{:field "wait" :reason "is not an argument of this tool"}])
               nil
               (catch clojure.lang.ExceptionInfo e e))
        said (str (ex-message e) (pr-str (ex-data e)))]
    (is (some? e))
    (is (str/includes? said "paced by the engine") said)
    (is (str/includes? said "without `wait`") said)))

(deftest ten-identical-calls-flag-poll-loop-and-a-run-breaks-the-alert
  (let [flags #(:flags (seats/sitting-health {:repeat_calls % :turns 20} [] []))]
    (is (some #{"poll_loop"} (flags 10)))
    (is (not (some #{"poll_loop"} (flags 9)))))
  (is (= "flag_run:poll_loop"
         (seats/health-breach {} {} (repeat 3 {:outcome "submitted"
                                               :flags ["poll_loop"]})))))
