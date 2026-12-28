(ns waymark10.modules-test
  "The module inventory: the two literals `full-registry` and
  `router/handler` used to carry, now one value. These tests hold the
  five things that made it worth moving — the enrolled set is
  unchanged, the worksheet still appears only when an application
  asks for it, a resources vector that fights the table is told so by
  name, the assembled route vector still puts the worksheet ahead of
  the bulk grammar it would otherwise vanish behind, and an engine
  assembled WITHOUT a module 404s that module's routes — and, since
  waymark-db9.5, that an engine assembled without a module owes NO
  OBLIGATIONS for it either. All of it with no database anywhere in
  sight.

  waymark-db9.7 adds the sixth: the router reaches no module by name
  at all, and each of the four doors it used to reach through
  degrades — rather than crashing — on an engine assembled without
  the module behind it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.fingerprint :as fp]
            [waymark10.modules :as modules]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mirror :as mirror]
            [waymark10.server.quiet :as quiet]
            [waymark10.server.router :as router]
            [waymark10.server.runtime :as runtime]
            [waymark10.server.seams :as seams]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.wants :as wants]
            [waymark10.test.suite :as suite]
            [waymark10.wire :as wire]))

(defn- waymark-threads
  "Every live thread this framework named — the honest reading of
  'an engine that never starts pays nothing'."
  []
  (into #{}
        (comp (map #(.getName ^Thread %))
              (filter #(str/starts-with? % "waymark10-")))
        (keys (Thread/getAllStackTraces))))

(def ^:private asks-for-a-worksheet
  "The shape worksheet/kinds reads: a kind carrying :worksheet. Only
  :kind and :worksheet matter to the table, so this stays a map."
  {:kind :note
   :worksheet {:columns [{:field :title}]}})

(defn- enrolled-kinds [resources modules]
  (into #{} (map :kind) (modules/enrolled resources modules)))

(deftest the-table-enrols-exactly-what-the-literal-did
  ;; (The :feed module's seven — :feed_recipe, :recipe_proposal,
  ;; :feed_view, :feed_view_consent, :verdict_reason, :ranking_note and
  ;; :remark — enrolled here :always until the feed was retired,
  ;; 2026-09.)
  ;; …and the seats module's three (spec-seat.md, waymark-fp62): the
  ;; office, the price list and the record of one wake. :always — a
  ;; seat's scope names whatever
  ;; kinds the house serves, a model is an identifier and four prices,
  ;; a sitting is four token counts, and none of it is any
  ;; application's vocabulary. What they are is the engine's own answer
  ;; to what an agent's work cost.
  ;; …and :judgment with :verdict (waymark-fp62.11): the judge
  ;; declared as a row, and the row about a row that answers it.
  ;; :always, and both together or neither — a judgment with no
  ;; verdict kind is a question nothing may answer. They name no
  ;; application vocabulary either: a judgment names its subject as a
  ;; kind TOKEN, which is what lets one pair serve every judge in the
  ;; house, the engine's own rows included.
  (is (= #{:definition :member :role :grant :approval_request
           :attachment :subscription :job
           :judgment :verdict :seat :model :sitting
           ;; …and the lease (docs/spec-leases.md §1): a sitting's
           ;; claim acquires it, so it stands beside the sitting
           :lease
           ;; …and the schedule (spec-seat.md §12), for the same
           ;; reason a seat is always here: a cron, a model and a
           ;; provider are nobody's application vocabulary, and the
           ;; seat's own `schedule` field is dead weight in a house
           ;; that cannot serve the kind it points at.
           :schedule
           ;; …and the MCP server as a row (spec-mcp-servers): the
           ;; policy behind a dotted scope entry, which the grant —
           ;; core's own, names. The held call beside it (R-14) is
           ;; core's for the same reason: a `powers` entry that says
           ;; `approval person` is policy on a core kind, and the row
           ;; it waits in cannot be a module an engine leaves out.
           :mcp_server :held_call :notifier :notice_rule
           ;; …and the transcript of a sitting and its lines
           ;; (docs/spec-transcript.md): the sit answers the key the
           ;; hook uploads with, and the seat carries the policy
           :transcript :transcript_entry :sitting_call
           ;; …and the runner link (runner-pool work, piece 1a): a
           ;; provider, a fire URL and a held token, which no
           ;; application's vocabulary names either
           :runner_link :runner_provider
           ;; …and the relay (relay epic 3636bb58, piece 1), beside
           ;; the mcp_server it carries door calls to
           :relay
           ;; …and the peer (peering epic 8785ee87, piece 3): another
           ;; engine, paired by a code and known by its key
           :peer
           ;; …and the domain (epic aff24e84, piece 1), which the seat
           ;; carries a typed ref to
           :domain
           ;; …and the invitation (docs/spec-guided-follow.md § 3),
           ;; the held call's sibling hand-off, which a grant names
           :invitation
           ;; …and the recorded walk and its frames (§ 4), core's
           ;; beside the invitation
           :walk :walk_frame
           ;; …and the scheduled action
           ;; (docs/spec-scheduled-actions.md R-1), core's beside the
           ;; held call it carries a ref to
           :scheduled_action
           ;; …and the walkthrough (docs/spec-walkthrough.md § 1): an
           ;; ordered run of invitation-shaped steps, core's beside
           ;; the invitation each step is judged as
           :walkthrough
           ;; …and the quest (docs/spec-quests.md), core's beside the
           ;; walkthrough: its goal is judged as an invitation's step is
           :quest
           ;; …and the integration (docs/spec-integrations.md § 2): an
           ;; outside system as a row and a principal, :always
           :integration
           ;; …and its receipt (§ 3, build step 2): one row per event
           ;; its receiver kept
           :integration_event
           ;; …and its outbox (§ 4, build step 5): one row per call an
           ;; effect door asked for
           :effect_call
           ;; …and the secret: a value the owner enters once, which a
           ;; power call on core's own mcp_server names by reference
           :secret
           ;; …and the work calendar (docs/spec-calendar-time.md §3),
           ;; core's because the :calendar hook rides every invoke ctx
           :work_calendar
           ;; …and the team (docs/spec-teams.md §2): a crew or a
           ;; role-conferring group as a row, :always like the role
           :team
           ;; …and the posting (spend step 3c): the seat's and the
           ;; domain's spend accounts every usage report posts to
           :posting
           ;; …and the watch (docs/spec-watch.md): what a member
           ;; wants shown, seeded for every member, so :always
           :watch}
         (enrolled-kinds [] nil))))

(deftest app-opt-in-kinds-are-named-but-never-enrolled
  (testing "the table knows capability, saved_view, the dashboard pair, goal, measure_reading, promise, want, amendment and amendment_policy"
    (is (= #{:capability :saved_view :dashboard :dashboard_slot :goal :measure_reading :promise :want :amendment :amendment_policy}
           (into #{} (comp (filter (comp #{:app-opt-in} :enroll)) (map :kind))
                 modules/enrollment))))
  (testing "and hands the registry none of them — the app's vector does"
    (is (empty? (filter #{:capability :saved_view :dashboard :dashboard_slot :goal :measure_reading :promise :want :amendment :amendment_policy}
                        (enrolled-kinds [] nil)))))
  (testing "so an app naming one is opting in, not colliding"
    (is (empty? (modules/warnings [{:kind :capability}] nil)))))

(deftest the-worksheet-appears-only-when-a-kind-asks-for-it
  (is (not (contains? (enrolled-kinds [] nil) :worksheet)))
  (is (contains? (enrolled-kinds [asks-for-a-worksheet] nil) :worksheet)))

(deftest a-selection-never-drops-core
  (testing "naming one module keeps the law's own vocabulary"
    ;; …and the seat, the model, the sitting and the schedule, which
    ;; are core's since the grant carries a typed ref to the seat —
    ;; and the judgment and the verdict (waymark-fp62.11), core's
    ;; since the seat carries a typed ref to the judgment it walks
    (is (= #{:definition :member :role :grant :approval_request :job
             :seat :model :sitting :lease :schedule :mcp_server :held_call :notifier
             :notice_rule :transcript :transcript_entry :sitting_call
             :runner_link :runner_provider :relay
             :domain
             :judgment :verdict :invitation :walk :walk_frame :scheduled_action
             :walkthrough :quest :secret
             :work_calendar :watch}
           (enrolled-kinds [] [:jobs]))))
  (testing "an unknown label refuses rather than serving less"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown module"
                          (modules/selected [:webhooks :telepathy])))))

(deftest every-assembly-enrols-the-seat
  ;; waiting_on and in_flight read :seat with no guard, so no selection
  ;; may assemble an engine without it
  (doseq [selection (into [nil []] (map vector) (sort modules/known))]
    (is (contains? (enrolled-kinds [] selection) :seat)
        (str "selection " (pr-str selection)))))

(deftest a-redundant-hand-enroll-names-the-module-that-owns-the-kind
  (let [[w :as ws] (modules/warnings [{:kind :member}] nil)]
    (is (= 1 (count ws)))
    (is (re-find #":member is declared by the application" w))
    (is (re-find #":core module already enrols it" w)))
  (testing "the same for a when-declared kind the app also declares"
    (is (seq (modules/warnings [asks-for-a-worksheet {:kind :worksheet}] nil))))
  (testing "and the registry still refuses it, one law per kind"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one law per kind"
                          (engine/full-registry [{:kind :member}])))))

(deftest an-unassembled-module-makes-a-declaration-inert-and-says-so
  (let [[w :as ws] (modules/warnings [asks-for-a-worksheet] [:jobs])]
    (is (= 1 (count ws)))
    (is (re-find #"asks for :worksheet" w))
    (is (re-find #":worksheet module is not assembled" w)))
  (testing "silent while everything is assembled, which is today"
    (is (empty? (modules/warnings [asks-for-a-worksheet] nil)))))

(deftest the-table-stays-a-plain-readable-value
  (doseq [{:keys [module kind enroll kinds]} modules/enrollment]
    (is (keyword? module))
    (is (keyword? kind))
    (is (contains? #{:always :when-declared :app-opt-in} enroll))
    (is (if (= :app-opt-in enroll) (nil? kinds) (fn? kinds))
        (str kind ": :kinds is a fn of resources unless the app carries it")))
  (testing "and one entry per module, each contribution a fn or absent"
    (is (= (count modules/known) (count modules/inventory))
        "a module is named once; its contributions ride that one entry")
    (doseq [{:keys [module enrols routes hooks pack]} modules/inventory]
      (is (keyword? module))
      (is (or (nil? enrols) (vector? enrols)))
      (is (or (nil? routes) (fn? routes))
          (str module ": :routes is (fn [eng]) → route set, or absent"))
      (doseq [{:keys [hook after elected start stop] pred :when} hooks]
        (is (simple-keyword? hook)
            (str module ": a hook is named by the runtime key it publishes"))
        (is (or (nil? after) (vector? after)))
        (is (or (nil? elected) (keyword? elected))
            (str hook ": :elected is the ROLE NAME — the advisory-lock"
                 " keyspace, not a bare true"))
        (is (or (nil? pred) (fn? pred)))
        (is (fn? start) (str hook ": :start is (fn [eng running]) → handle"))
        (is (fn? stop) (str hook ": :stop is (fn [handle])")))
      (is (or (nil? pack)
              (and (map? pack)
                   (= module (:module pack))
                   (vector? (:obligations pack))))
          (str module ": :pack is a plain {:module :obligations} value,"
               " or absent"))
      (doseq [{:keys [name needs run]} (:obligations pack)]
        (is (qualified-keyword? name)
            (str module ": an obligation is named <module>/<promise>"))
        (is (fn? run) (str name ": :run is a fn of the driver ctx"))
        (doseq [[what _ :as need] needs]
          (is (contains? #{:kind :route :surface} what)
              (str name ": " (pr-str need)
                   " — a need asks for [:kind k], [:route module]"
                   " or [:surface hook]")))))))

;; ── the mounting seam (waymark-db9.3) ───────────────────────────────

(def ^:private eng
  "A booted engine over the in-memory twin — the routes are functions
  of an engine, and this is the cheapest true one."
  (delay (engine/engine {:storage (memory/storage) :resources []})))

(defn- core-only []
  (engine/engine {:storage (memory/storage) :resources [] :modules []}))

(defn- paths [route-sets]
  (mapv first (router/assemble-routes @eng route-sets)))

(deftest the-assembled-vector-serves-what-the-literal-served
  (let [ps (paths (modules/route-sets @eng nil))]
    (testing "every address the hand-written vector carried, still here"
      (is (= #{"/" "/api/.well-known/waymark" "/api/openapi.json"
               "/api/schemas/:kind" "/api/-/events" "/api/-/seasons"
               ;; the realtime bundle's combined stream (waymark-p5tg):
               ;; one socket carrying all three live surfaces, beside
               ;; the three it does not replace
               "/api/-/live"
               "/api/-/presence" "/api/-/intents" "/api/-/intents/abandon"
               "/api/-/intents/answer" "/api/-/collab-ticket"
               "/api/-/mirrors/:plural/:action" "/api/-/welcome" "/api/-/mcp"
               ;; an integration's receiver (docs/spec-integrations.md § 3)
               "/api/-/events/:name"
               ;; the MCP door's OAuth discovery (waymark-kkx): RFC
               ;; 9728's root document and the path-inserted spelling
               "/.well-known/oauth-protected-resource"
               "/.well-known/oauth-protected-resource/api/-/mcp"
               ;; the engine as the connector's authorization server
               ;; (ticket 1d1f952a): its metadata, twice, and the
               ;; registration it answers
               "/.well-known/oauth-authorization-server"
               "/.well-known/openid-configuration"
               "/api/-/oauth/register"
               ;; …and the sign-in it carries through to the provider
               ;; (ticket f7e1722d)
               "/api/-/oauth/authorize" "/api/-/oauth/callback"
               "/api/-/oauth/token"
               ;; the Gate proxy's two doors (waymark-q95): the
               ;; affordance document and the grant-checked forward
               "/api/-/gate" "/api/-/gate/:tool"
               "/api/-/grant-check" "/agentInvite" "/api/-/agent-invite"
               "/api/-/ui" "/api/-/ui-lite" "/api/attachments/:id/bytes"
               ;; the names a scene addresses the page by, beside the
               ;; page that carries them
               "/api/-/ui/surfaces"
               ;; the prose fields' render door, beside the page that
               ;; calls it
               "/api/-/render/markdown"
               ;; the seat's ledger (spec-seat.md R-11.3a): four
               ;; segments, static, and mounted before the plural
               ;; grammar for the definitions sweep's exact reason
               "/api/seats/:id/ledger"
               ;; …and the seat's place (spec-first-run R-5.6): a tar
               ;; with a fresh key, beside the ledger
               "/api/seats/:id/-/place"
               ;; …and the cracks audit (ticket 8b52a6e6), which reads
               ;; the seat rows the ledger sits beside
               "/api/-/cracks"
               ;; …and the seats that audit read (ticket 42259e4b)
               "/api/-/cracks/seats"
               ;; …and every open row with who holds it (ticket
               ;; d0407b84), read from the same seats
               "/api/-/in-flight"
               ;; …and the held read of a member's watches
               ;; (docs/spec-watch.md)
               "/api/-/watches/held"
               ;; …and an outside party's link page: the rows that
               ;; name the member (docs/spec-teams.md §7)
               "/api/-/named"
               ;; …and the door a session's end reports its bill
               ;; through (spec-seat.md R-12.17), beside the ledger:
               ;; the engine's own /api/-/… shape, one segment longer
               "/api/-/sittings/close"
               ;; …and its sibling, which an interactive session's Stop
               ;; hook posts to every turn (R-12.25): the same body and
               ;; the same credential, onto a sitting that stays open
               "/api/-/sittings/tally"
               ;; …and the usage report, which a hook holding only its
               ;; transcript key posts every turn (spec-spend.md §3)
               "/api/-/sittings/usage"
               ;; …and the third, which takes a sitting's transcript
               ;; (docs/spec-transcript.md R-5.1): its own key, one
               ;; transcript's lines
               "/api/-/sittings/transcript"
               ;; …and the fourth, a seat's inbox (spec-seat.md
               ;; R-12.38): its own key, one sitting's events
               "/api/-/sittings/inbox"
               ;; …and the question a service asks about a seat's key:
               ;; under the seats' own word, since it opens no sitting
               "/api/-/seats/verify"
               ;; …and a pull runner link's two doors (pull-mode epic
               ;; 54360702, piece 1b): its fires, and one fire's answer
               "/api/-/runner-links/:id/fires"
               "/api/-/runner-links/:id/fires/:fire"
               ;; …and a relay's signed hello (relay epic 3636bb58,
               ;; piece 1): the check its later routes share
               "/api/-/relays/:id/hello"
               ;; …and its wire (piece 2): the servers it publishes,
               ;; its long poll, and one call's answer
               "/api/-/relays/:id/servers"
               "/api/-/relays/:id/calls"
               "/api/-/relays/:id/calls/:call"
               ;; …and a peer's signed doors (peering epic 8785ee87,
               ;; piece 3): its pairing, its hello and its new key
               "/api/-/peers/:id/pair"
               "/api/-/peers/:id/hello"
               "/api/-/peers/:id/key"
               ;; …and piece 4: the surface a serving engine publishes
               "/api/-/peers/:id/surface"
               ;; …and piece 8: the listen set a subscribing engine
               ;; publishes to the peer that serves it
               "/api/-/peers/:id/listen"
               ;; …and the ask a mounting engine sends (R-1.18c)
               "/api/-/peers/:id/wants"
               ;; …and piece 5a: the link's poll, one call's answer,
               ;; the direct forward and the events both ways
               "/api/-/peers/:id/calls"
               "/api/-/peers/:id/calls/:call"
               "/api/-/peers/:id/forward"
               "/api/-/peers/:id/events"
               ;; …and piece 5c: the mount, a caller's read of a
               ;; peer's rows (spec-peering.md R-5.1)
               "/api/-/via/:peer/*path"
               ;; …and pairing by address (R-1.30a): the greet a
               ;; peer sends with no code, and the proof it asks for
               "/api/-/peers/greet"
               "/api/-/peers/proof"
               ;; …and piece 7: the merged powers read and one
               ;; power's call, local and remote (R-7.1)
               "/api/-/powers"
               "/api/-/powers/:tool"
               ;; the dashboard slot's measure (dashboard measures
               ;; 1/3): one slot's number over its time window
               "/api/dashboard_slots/:id/-/measure"
               ;; a dashboard's tiles (peering R-14.23): one per active
               ;; slot, a remote kind's tile `away` while its peer is
               "/api/dashboards/:id/-/tiles"
               ;; a sealed walk's export (spec-guided-follow § 4): core's
               ;; one non-envelope answer, static and ahead of the
               ;; plural grammar
               "/api/walks/:id/export"
               ;; a secret's value copied by the person who entered it
               ;; (ticket c33f3cc1), static and ahead of the plural grammar
               "/api/secrets/:id/copy"
               ;; …and its twin, the value shown on the row's page
               ;; (ticket 84de092e)
               "/api/secrets/:id/show"
               "/api/definitions/:id/sweep"
               "/api/surfaces/:name" "/api/surfaces/:name/:id"
               "/api/:plural" "/api/:plural/-/worksheet"
               "/api/:plural/-/:action" "/api/:plural/:id"
               "/api/:plural/:id/-/events" "/api/:plural/:id/-/history"
               "/api/:plural/:id/-/places"
               "/api/:plural/:id/-/:action"
               "/api/:plural/:id/-/:action/batch"
               "/api/:plural/:id/-/:action/draft"
               "/api/:plural/:id/-/:action/draft/collab"}
             (set ps))))
    (testing "and no address twice — one mount per route"
      (is (= (count ps) (count (set ps)))))))

(deftest position-is-the-routing-rule-so-the-buckets-are-load-bearing
  (let [ps (paths (modules/route-sets @eng nil))
        at (fn [p] (.indexOf ^java.util.List ps p))]
    (testing "the worksheet precedes the bulk grammar that would eat it"
      (is (< (at "/api/:plural/-/worksheet") (at "/api/:plural/-/:action"))))
    (testing "every static module route precedes the plural grammar"
      (doseq [p ["/api/-/seasons" "/api/-/presence" "/api/openapi.json"
                 "/api/attachments/:id/bytes"
                 ;; three segments under /api is /api/{plural}/{id}'s
                 ;; own shape: mounted later, the gate would be read
                 ;; as row "gate" of a collection named "-" (waymark-q95)
                 "/api/-/gate"
                 ;; four segments, and still static: /api/:plural/:id
                 ;; would not match it, but /api/definitions/{id} is a
                 ;; row address and the sweep is not a field of it
                 "/api/definitions/:id/sweep"
                 ;; and the seat's ledger, which /api/{plural}/{id}
                 ;; would not match either — but /api/seats/{id} IS a
                 ;; row address, and the ledger is not a field of it
                 "/api/seats/:id/ledger"
                 ;; and the seat's place: /api/{plural}/{id}/-/{action}
                 ;; would read it as an action named "place"
                 "/api/seats/:id/-/place"
                 ;; and the session-end door beside it (R-12.17):
                 ;; four segments whose second is the literal "-",
                 ;; so no plural route can reach it — it is in the
                 ;; static bucket because that is where the engine's
                 ;; own /api/-/… doors live, not because it has to be
                 "/api/-/sittings/close"
                 ;; and the tally, its sibling (R-12.25)
                 "/api/-/sittings/tally"
                 ;; and the transcript door (spec-transcript R-5.1)
                 "/api/-/sittings/transcript"
                 ;; and the inbox door (R-12.38)
                 "/api/-/sittings/inbox"
                 ;; and the seat key's verify door, static beside them
                 "/api/-/seats/verify"
                 ;; and the slot's measure: /api/{plural}/{id}/-/{action}
                 ;; would read it as an action named "measure"
                 "/api/dashboard_slots/:id/-/measure"
                 ;; and the dashboard's tiles, for the same reason
                 "/api/dashboards/:id/-/tiles"
                 "/api/-/mirrors/:plural/:action"]]
        (is (< (at p) (at "/api/:plural"))
            (str p " would be read as a collection if it came later"))))
    (testing "and the plural bucket sits inside the grammar, not before it"
      (is (< (at "/api/:plural") (at "/api/:plural/-/worksheet"))))
    (testing "the history read precedes the invoke grammar that would
              shadow it (waymark-442.4)"
      (is (< (at "/api/:plural/:id/-/history")
             (at "/api/:plural/:id/-/:action"))))
    (testing "and the places read too (waymark-z8u4), for the same reason"
      (is (< (at "/api/:plural/:id/-/places")
             (at "/api/:plural/:id/-/:action"))))))

(deftest a-module-left-out-takes-its-routes-with-it
  (let [full (engine/handler @eng)
        core (engine/handler (core-only))
        get! (fn [h uri]
               (:status (h {:request-method :get :uri uri
                            :headers {"x-waymark-principal" "someone"}})))]
    (testing "assembled, the module doors answer"
      (is (= 200 (get! full "/api/-/seasons")))
      (is (= 200 (get! full "/api/openapi.json")))
      (is (= 200 (get! full "/"))))
    (testing "left out, they are addresses nobody mounted — 404, not 405"
      (is (= 404 (get! core "/api/-/seasons")))
      (is (= 404 (get! core "/api/openapi.json")))
      (is (= 404 (get! core "/"))))
    ;; the MCP door answers POST; its GET is the deliberate 405 that
    ;; says this server pushes nothing (the streaming punt, on the
    ;; wire). So it is asked the way it is meant to be asked — and
    ;; core-only, the address is nobody's, which is what a deployment
    ;; that does not want to be agent-drivable should look like.
    (let [post! (fn [h]
                  (:status (h {:request-method :post :uri "/api/-/mcp"
                               :headers {"x-waymark-principal" "someone"}
                               :body (wire/write-json
                                      {:jsonrpc "2.0" :id 1
                                       :method "tools/list"})})))]
      (testing "assembled, the MCP door answers JSON-RPC"
        (is (= 200 (post! full)))
        (is (= 405 (get! full "/api/-/mcp"))))
      (testing "left out, it is an address nobody mounted"
        (is (= 404 (post! core)))
        (is (= 404 (get! core "/api/-/mcp")))))
    (testing "and core answers the same either way"
      (is (= 200 (get! full "/api/.well-known/waymark")))
      (is (= 200 (get! core "/api/.well-known/waymark"))))))

(deftest a-selection-mounts-exactly-what-it-named
  (let [ps (set (paths (modules/route-sets @eng [:seasons])))]
    (is (contains? ps "/api/-/seasons"))
    (is (not (contains? ps "/api/-/presence")))
    (is (contains? ps "/api/:plural") "core's grammar is never optional")))

;; ── the lifecycle seam (waymark-db9.4) ──────────────────────────────

(defn- hook-order [modules]
  (mapv :hook (runtime/order (modules/hooks modules))))

(def ^:private a-value-kind
  "The value a want serves. The belief kinds are the app's, so this test
  declares its own."
  (r/resource
   {:kind :value
    :plural "values"
    :states [:held]
    :initial :held
    :terminal #{}
    :summary "{data.title}"
    :schema [:map [:title {:x-display {:label "Title"}} [:string {:min 1 :max 80}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:reword {:from #{:held} :to :held
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Reword" :order 1}}}}))

(deftest leaving-wants-out-takes-the-want-and-moves-no-other-kind
  ;; docs/spec-wants.md §11: the want is app-opt-in, so an app that
  ;; leaves the module out serves no want and starts no consumer
  (let [with (engine/engine {:storage (memory/storage)
                             :resources [a-value-kind wants/want]})
        without (engine/engine {:storage (memory/storage)
                                :resources [a-value-kind]
                                :modules (vec (remove #{:wants} modules/known))})
        get! (fn [eng uri]
               (:status ((engine/handler eng)
                         {:request-method :get :uri uri
                          :headers {"x-waymark-principal" "someone"}})))
        fps (fn [eng]
              (into {} (map (fn [[k rdef]] [k (fp/fingerprint-of rdef)]))
                    (dissoc (inv/resources eng) :want)))]
    (testing "served, the want answers; left out, its address is nobody's"
      (is (= 200 (get! with "/api/wants")))
      (is (= 404 (get! without "/api/wants")))
      (is (nil? (get (inv/resources without) :want))))
    (testing "and core answers the same either way: the engine boots"
      (is (= 200 (get! without "/api/.well-known/waymark"))))
    (testing "no other kind's fingerprint moves when it is left out"
      (is (= (fps without) (fps with))))
    (testing "no declaration but the want's own carries a typed ref to it"
      (is (empty? (for [[k rdef] (inv/resources with)
                        :when (not= :want k)
                        node (tree-seq coll? seq (:schema rdef))
                        :when (and (map? node)
                                   (some #{:want "want" "wants"}
                                         (tree-seq coll? seq (:x-ref node))))]
                    k))))))

(deftest the-hook-seq-is-the-literal-start-used-to-build
  (testing "every surface engine/start! hand-wired, in start order"
    (is (= [:dispatcher :law-refresh :clock-sweeper
            ;; the MCP servers' cadence (spec-mcp-servers R-4): core's
            ;; fourth hook, elected, waiting on nothing. Its fifth
            ;; sits beside it: every expiring kind's sweep (R-14, R-7)
            :mcp-discover :expiry :notifier
            ;; the invitations' resolution (spec-guided-follow § 3;
            ;; their expiry rides :expiry), the walkthroughs' consumer
            ;; (spec-walkthrough § 3), the quests' consumer
            ;; (spec-quests), the watches' seed (docs/spec-watch.md),
            ;; and the walks' retention (§ 4)
            :invitations :walkthroughs :quests :watches :walk-retention
            ;; core's sixth: the seat's clock (spec-seat.md R-7.6,
            ;; R-12.25; spec-transcript.md R-9)
            :seat-clock
            ;; and its seventh: the scheduled actions' clock
            ;; (spec-scheduled-actions R-5)
            :scheduled-actions
            :attachments-purge :retention :webhooks-deliverer
            :jobs-worker :jobs-orphan-sweeper
            ;; the wants' consumer (docs/spec-wants.md §2, §4): after
            ;; the promises in the inventory, `:when`-gated on the kind
            :wants
            ;; the schedules module (spec-seat.md § 12) sits between
            ;; jobs and realtime in the inventory, and its four hooks
            ;; take that place in the stable order: the mirror waits
            ;; on :dispatcher only, the drift sweep on nothing, and
            ;; the wake consumer (R-12.22) on :dispatcher again
            ;; …and the fourth (waymark-fp62.11): the consequence
            ;; consumer, on :dispatcher like the wake's
            ;; …and the fifth (ticket 26e51658): the live cracks pass
            ;; (the drift sweep is no longer started: ticket 274a4150)
            :schedules-mirror :wakes :judgments :live-cracks
            :curtain :presence :intents
            :discovery
            ;; the integrations' applier (docs/spec-integrations.md
            ;; § 3, build step 3): elected, waiting on :dispatcher
            :integration-applier
            ;; the peers' published surface (peering epic 8785ee87,
            ;; piece 4): elected, reckoned at boot and each minute
            :peer-surface
            ;; the belief module's one surface: :belief-sweeper
            ;; (waymark-bug) refolds every hypothesis's posterior
            ;; nightly, gated on a hypothesis kind being served. It is
            ;; :elected — one holder per storage — and starts LAST
            ;; because nothing waits on it. (The :tickler-sweeper
            ;; stood beside it until the feed was retired, 2026-09.)
            :belief-sweeper]
           (hook-order nil))))
  (testing "and no runtime key twice — a key names one surface"
    (let [ks (hook-order nil)]
      (is (= (count ks) (count (set ks)))))))

(deftest stop-order-is-derived-not-written
  (let [stop (vec (reverse (hook-order nil)))
        at (fn [k] (.indexOf ^java.util.List stop k))]
    (testing "the comment stop! used to carry by hand: the curtain
              stops after its readers, before the dispatcher it
              subscribes to"
      (is (< (at :presence) (at :curtain)))
      (is (< (at :intents) (at :curtain)))
      (is (< (at :curtain) (at :dispatcher))))
    (testing "and everything that rides the dispatcher lets go first"
      (is (< (at :webhooks-deliverer) (at :dispatcher)))
      (is (< (at :law-refresh) (at :dispatcher))))
    (testing "the dispatcher is last down, as it was first up"
      (is (= :dispatcher (peek stop))))))

(deftest hooks-read-the-same-selection-everything-else-reads
  (testing "a named selection starts what it assembled, and core"
    (is (= [:dispatcher :law-refresh :clock-sweeper
            ;; core's fourth and fifth (spec-mcp-servers R-4 and
            ;; R-14), so a selection that names :jobs still carries
            ;; both
            :mcp-discover :expiry :notifier
            :invitations :walkthroughs :quests :watches :walk-retention
            :seat-clock
            :scheduled-actions
            :jobs-worker :jobs-orphan-sweeper]
           (hook-order [:jobs])))
    (is (empty? (filter #{:curtain :presence :intents} (hook-order [:jobs])))))
  (testing "an unknown label refuses here as everywhere"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown module"
                          (modules/hooks [:telepathy])))))

(deftest an-after-that-cycles-refuses-to-boot
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"cannot be ordered"
       (runtime/order [{:hook :a :after [:b]} {:hook :b :after [:a]}])))
  (testing "an :after naming a hook this assembly left out is vacuous"
    (is (= [:b] (mapv :hook (runtime/order [{:hook :b :after [:gone]}]))))))

(deftest the-walker-hands-each-hook-what-started-before-it
  (let [log (atom [])
        hook (fn [k after & [extra]]
               (merge {:hook k :after after
                       :start (fn [_ started]
                                (swap! log conj [:start k (set (keys started))])
                                {:handle k})
                       :stop (fn [h] (swap! log conj [:stop (:handle h)]))}
                      extra))
        eng {:storage (memory/storage) :runtime (atom nil)}
        ;; declared out of order on purpose: :after is the order,
        ;; table position is only the tiebreak
        hooks [(hook :c [:a :b]) (hook :a []) (hook :b [:a])
               (hook :skipped [] {:when (constantly false)})
               (hook :elect [] {:elected :a-role})]
        started (runtime/start-hooks! eng hooks)]
    (testing "a hook sees exactly the surfaces it declared it comes after"
      (is (= [[:start :a #{}]
              [:start :b #{:a}]
              [:start :c #{:a :b}]
              [:start :elect #{:a :b :c}]]
             @log)))
    (testing "a :when that says no contributes no key at all"
      (is (not (contains? started :skipped))))
    (testing "on the in-memory twin an elected hook is a plain start —
              nobody to contend with, so the surface still runs"
      (is (true? @(:held? (:elect started))))
      (is (= {:handle :elect} (:handle (:elect started)))))
    (reset! log [])
    (runtime/stop-hooks! eng hooks started)
    (testing "and stop is the start walk backwards, election included"
      (is (= [[:stop :elect] [:stop :c] [:stop :b] [:stop :a]] @log)))))

(deftest a-quiet-engine-starts-only-the-surfaces-that-serve
  (let [log (atom [])
        hook (fn [k & [extra]]
               (merge {:hook k :after []
                       :start (fn [_ _] (swap! log conj k) {:handle k})
                       :stop (fn [_])}
                      extra))
        hooks [(hook :serves {:quiet :serves})
               (hook :pass)
               (hook :elect {:elected :a-role})]
        eng (fn [q] {:storage (memory/storage) :runtime (atom nil) :quiet? q})]
    (testing "quiet: only a hook that declares :quiet :serves starts"
      (let [started (runtime/start-hooks! (eng true) hooks)]
        (is (= [:serves] @log))
        (is (= #{:serves} (set (keys started))))))
    (reset! log [])
    (testing "unset, every hook starts as before"
      (runtime/start-hooks! (eng false) hooks)
      (is (= [:serves :pass :elect] @log)))
    (testing "the environment spells it WAYMARK10_QUIET"
      (is (true? (quiet/env-quiet? {"WAYMARK10_QUIET" "1"})))
      (is (true? (quiet/env-quiet? {"WAYMARK10_QUIET" " True "})))
      (is (false? (quiet/env-quiet? {"WAYMARK10_QUIET" "0"})))
      (is (false? (quiet/env-quiet? {}))))))

(deftest a-hook-that-throws-on-the-way-up-takes-the-runtime-with-it
  (let [stopped (atom [])
        hook (fn [k & [extra]]
               (merge {:hook k :after []
                       :start (fn [_ _] {:handle k})
                       :stop (fn [h] (swap! stopped conj (:handle h)))}
                      extra))
        eng {:storage (memory/storage) :runtime (atom nil)}
        hooks [(hook :a) (hook :b)
               (hook :boom {:start (fn [_ _] (throw (ex-info "no" {})))})]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"hook :boom failed to start"
                          (runtime/start-hooks! eng hooks)))
    (is (= [:b :a] @stopped) "half a runtime is not a posture we offer")))

(deftest an-engine-that-never-starts-pays-nothing
  (let [before (waymark-threads)
        e (engine/engine {:storage (memory/storage) :resources []})]
    (testing "the hooks are data until someone walks them"
      (is (nil? @(:runtime e)))
      (is (false? (runtime/started? e)))
      (is (nil? (runtime/surface e :dispatcher)))
      (is (empty? (runtime/surfaces e)))
      (is (empty? (remove before (waymark-threads)))
          "no surface thread was spawned for a handler-only engine"))
    (testing "and its SSE route still answers 503, not a crash"
      (is (= 503 (:status ((engine/handler e)
                           {:request-method :get :uri "/api/-/events"
                            :headers {"x-waymark-principal" "someone"}})))))))

;; ── the conformance packs (waymark-db9.5) ───────────────────────────

(defn- report-of
  "The driver's report for an engine over the in-memory twin and no
  application kinds at all: the module obligations are the whole
  story, which is exactly what these tests want to read."
  [eng]
  (suite/run (suite/context {:engine eng
                             :handler (engine/handler eng)
                             :kinds []})))

(defn- names-of [report] (into #{} (map :name) report))

(deftest packs-read-the-same-selection-everything-else-reads
  (testing "every module that owes obligations offers a pack"
    (is (= [:core :attachments :webhooks :jobs :worksheet :capabilities
            :dashboard :seasons :realtime :mirror :openapi :ui :mcp
            :law-sweep :belief]
           (mapv :module (modules/packs nil)))))
  (testing "a named selection keeps core and nothing it did not name"
    (is (= [:core :jobs] (mapv :module (modules/packs [:jobs])))))
  (testing "and an unknown label refuses here as everywhere"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown module"
                          (modules/packs [:telepathy])))))

(deftest a-module-left-out-takes-its-obligations-with-it
  (let [full (report-of @eng)
        without (report-of (engine/engine {:storage (memory/storage)
                                           :resources []
                                           :modules [:jobs]}))]
    (testing "assembled, the module's obligations are proved"
      (is (contains? (names-of (suite/ran full)) :attachments/byte-round-trip))
      (is (contains? (names-of (suite/ran full)) :seasons/routes-mounted)))
    (testing "left out, they are not FAILED — they are not there at all"
      (is (not (contains? (names-of without) :attachments/byte-round-trip)))
      (is (not (contains? (names-of without) :seasons/routes-mounted)))
      (is (contains? (names-of without) :jobs/job-collection)
          "the module it DID name still owes what it owes"))
    (testing "and the thinned suite is green, not silent"
      (is (seq (suite/ran without)))
      (is (empty? (suite/violations without))))))

(deftest an-obligation-whose-surface-is-absent-is-skipped-not-failed
  (let [report (report-of @eng)
        skipped (into {} (map (juxt :name :skipped)) (suite/skipped report))]
    (testing "capability rides the APP's resources vector, and this
              engine's is empty — so the module is assembled and its
              obligation still has nothing to address"
      (is (= [[:kind :capability]] (get skipped :capabilities/capability-collection))))
    (testing "same for the worksheet, whose kind is when-declared"
      (is (= [[:kind :worksheet]] (get skipped :worksheet/worksheet-collection))))
    (testing "and every RUNTIME obligation (waymark-db9.8) skips on an
              engine nobody started, naming the surface that would
              have had to be turning — this is the posture the four
              application suites are in, and the whole reason a
              [:surface k] need judges the process rather than the
              assembly"
      (is (= [[:surface :jobs-worker]] (get skipped :jobs/worker-progress)))
      (is (= [[:surface :webhooks-deliverer]]
             (get skipped :webhooks/delivery-receipt)))
      (is (= [[:surface :attachments-purge]]
             (get skipped :attachments/purge-sweep)))
      (is (= [[:surface :presence]] (get skipped :realtime/presence-ttl)))
      (is (= [[:surface :curtain]]
             (get skipped :realtime/curtain-verdict-bound))))
    (testing "while the two that ride the DECLARATION run anyway — the
              deferral door is a fact about what this engine enrolled,
              never about what it started (waymark-db9.7)"
      (is (nil? (get skipped :jobs/deferral-door)))
      (is (nil? (get skipped :jobs/deferral-seam))))
    (testing "a skip is never a violation"
      (is (empty? (suite/violations report))))))

;; ── the reach-in seam (waymark-db9.7) ───────────────────────────────

(def ^:private module-namespaces
  "The extension namespaces the spec's inventory names. oidc and
  oidc-rp are deliberately absent: wrap-identity IS the identity
  boundary, and the spec files it under core."
  '#{waymark10.server.presence waymark10.server.intents
     waymark10.server.curtain waymark10.server.collab
     waymark10.server.mirror waymark10.server.jobs
     waymark10.server.webhooks waymark10.server.attachments
     waymark10.server.worksheet waymark10.server.seasons
     waymark10.server.openapi waymark10.server.ui-assembly})

(deftest the-router-reaches-no-module-by-name
  (require 'waymark10.server.router)
  (let [required (into #{}
                       (map ns-name)
                       (vals (ns-aliases 'waymark10.server.router)))]
    (is (empty? (filter module-namespaces required))
        (str "a core handler naming a module namespace is what keeps "
             "that namespace on the classpath of an engine assembled "
             "without it"))))

(def ^:private errand
  "One app kind with a bulk door that DEFERS — the smallest
  declaration that reaches past core into a module."
  (r/resource
   {:kind :errand
    :states [:open :done]
    :initial :open
    :terminal #{:done}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :actions
    ;; :finish is bulk-ONLY (a bulk action has no per-row form), so
    ;; the single-invoke rehearsal the intents card hangs off needs a
    ;; door of its own.
    {:finish {:from #{:open} :to :done
              :bulk {:defer-over 1 :max-items 10}
              :safety {:idempotent true :reversible false :confirm false
                       :one-way "Done is done."}}
     :shelve {:from #{:open} :to :done
              :safety {:idempotent true :reversible false :confirm false
                       :one-way "Shelved is shelved."}}}}))

(defn- errand-engine [modules]
  (engine/engine (cond-> {:storage (memory/storage) :resources [errand]}
                   (some? modules) (assoc :modules modules))))

(defn- call!
  "One request through the ring handler, the parsed envelope on :doc
  (wire/read-json keywordizes, so every lookup below is a keyword)."
  [h method uri & {:keys [body query]}]
  (let [resp (h (cond-> {:request-method method :uri uri
                         :headers {"x-waymark-principal" "someone"
                                   "content-type" "application/json"}}
                  query (assoc :query-string query)
                  body (assoc :body (wire/write-json body))))]
    (assoc resp :doc (some-> (:body resp) wire/read-json))))

(defn- id-of
  "The row id an envelope's own self href ends in."
  [env]
  (some-> (:self env) (str/split #"/") last))

(deftest the-bulk-door-defers-through-the-kind-the-module-enrolled
  (testing "assembled, an over-threshold call still 202s with the job"
    (let [eng (errand-engine nil)
          resp (call! (engine/handler eng) :post "/api/errands/-/finish"
                      :body {:ids ["a" "b"]})]
      (is (= 202 (:status resp)) (str "wanted a 202: " (:body resp)))
      (is (= "job" (get-in resp [:doc :kind])))
      (is (str/starts-with? (get-in resp [:headers "Location"]) "/api/jobs/"))
      (testing "on an engine that never started — the deferral is a
                property of what was ENROLLED, never of a process"
        (is (false? (runtime/started? eng))))))
  (testing "left out, the call is told so rather than dying inside a
            create! for a kind nobody registered"
    (let [resp (call! (engine/handler (errand-engine [])) :post
                      "/api/errands/-/finish" :body {:ids ["a" "b"]})]
      (is (= 503 (:status resp)))
      (is (str/includes? (str (get-in resp [:doc :detail])) "jobs module")))))

(deftest the-live-surfaces-are-absent-not-fatal
  (doseq [[label eng] [["assembled but never started" (errand-engine nil)]
                       ["not assembled at all" (errand-engine [])]]]
    (testing label
      (let [h (engine/handler eng)]
        (is (nil? (runtime/surface eng :presence)))
        (is (nil? (runtime/surface eng :intents)))
        (testing "the read that would have marked a gaze answers plainly"
          (is (= 200 (:status (call! h :get "/api/errands")))))
        (let [created (call! h :post "/api/errands" :body {:title "sweep"})
              id (id-of (:doc created))]
          (is (= 201 (:status created)) (str "wanted a 201: " (:body created)))
          (is (= 200 (:status (call! h :get (str "/api/errands/" id)))))
          (testing "and the dry-run rehearses without a considering card"
            (let [resp (call! h :post (str "/api/errands/" id "/-/shelve")
                              :query "dry_run=1")]
              (is (= 200 (:status resp)))
              (is (true? (get-in resp [:doc :valid]))))))
        (testing "the per-resource stream still refuses for the ONE
                  reason it always did — no dispatcher, not no presence"
          (is (= 503 (:status (call! h :get "/api/errands/x/-/events")))))))))

;; The mirror's pull-through is the one door of the four that is
;; neither a route nor a running surface: it is a property of the
;; DECLARATION, and it fires on an engine that never started — which
;; is every mirror fixture in the tree, and the whole reason it could
;; not be a runtime lookup. The end-to-end GET is proved against real
;; storage in phase8_test (mirror-discovery-and-pull-through); what
;; belongs HERE, with no database in sight, is that the declaration
;; carries the door and that core dispatches on it.
(defrecord ^:private Feed [state]
  mirror/MirrorAdapter
  (discover [_] (keys @state))
  (pull [_ xid] (get @state xid))
  (pull-many [_ xids] (select-keys @state xids))
  (push [_ _ _] (throw (UnsupportedOperationException. "pull-only"))))

(defn- feed-kind [feed]
  (r/resource
   (mirror/declaration
    {:kind :feed_item
     :summary "{data.title}"
     :schema [:map [:title [:string {:min 1 :max 80}]]]}
    {:adapter feed :ttl-seconds 0})))

(deftest the-pull-through-is-the-declarations-own-door
  (let [eng (engine/engine
             {:storage (memory/storage)
              :resources [(feed-kind (->Feed (atom {})))]})
        spec (:mirror (get (inv/resources eng) :feed_item))]
    (testing "the value the declaration carries IS the read-through"
      (is (satisfies? seams/ReadThrough spec)))
    (testing "and core reaches the module's own refresh through it —
              a conflicted row serves as stored (leaving conflicted is
              a person's move, not the clock's), which is refresh!'s
              first branch and touches nothing"
      (let [row {:id "r1" :state :conflicted :data {:external_id "x1"}}]
        (is (= row (seams/pull-through spec eng
                                       (get (inv/resources eng) :feed_item)
                                       row)))))
    (testing "a kind that declares no mirror carries no door at all"
      (is (nil? (:mirror (get (inv/resources (errand-engine nil)) :errand)))))))

(deftest a-need-the-driver-does-not-understand-refuses
  (let [ctx (suite/context {:engine @eng :handler (engine/handler @eng)
                            :kinds []})]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"unknown conformance need"
         (#'suite/run-obligation ctx :core {:name :core/invented
                                            :needs #{[:vibes :good]}
                                            :run (constantly [])})))))
