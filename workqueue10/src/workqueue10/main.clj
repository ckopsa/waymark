(ns workqueue10.main
  "The family work queue: every task-like row from the household's
  engines — choreplan10 chore runs, mealplan10 prep tasks, home
  assistant todos, google tasks — in ONE kind, prioritized against
  each other, for humans and agents alike, beside the named lists the
  pocket authorities keep them in (:task_list).

      make dev-queue    # serve on :8014 against workqueue10_dev
      clojure -M:dev    # the same, from workqueue10/

  Agent/tool surface at /api/.well-known/waymark.

  Env knobs: WORKQUEUE10_DSN (default the local :5433
  workqueue10_dev), WORKQUEUE10_PORT (default 8014),
  WORKQUEUE10_CHOREPLAN_URL / WORKQUEUE10_MEALPLAN_URL /
  WORKQUEUE10_HA_URL (the sources the confluence drinks from — each
  falls back to its in-memory fake source when unset, offline dev's
  default), WORKQUEUE10_PRINCIPAL (the x-waymark-principal pushes
  act as — default \"workqueue10\"), WORKQUEUE10_CHOREPLAN_TOKEN /
  _MEALPLAN_TOKEN (optional bearers), WORKQUEUE10_HA_TOKEN /
  _HA_UI_URL / _HA_LISTS / _HA_ZONE (the home assistant boundary:
  long-lived token, the browser-facing base for origin links, the
  comma-separated todo entity ids, the zone naive due datetimes
  parse in), WORKQUEUE10_ZONE (the household's one clock —
  dayplan10.zone reads it once, WORKQUEUE10_HA_ZONE is its fallback
  and UTC the last resort; a day plan's windows are minted there), WORKQUEUE10_GTASKS_CLIENT_ID / _CLIENT_SECRET /
  _REFRESH_TOKEN / _LISTS / _CAPTURE (the google tasks boundary: an
  OAuth refresh token carrying the tasks scope — the calendar's token
  does NOT — the comma-separated task list ids to mirror, EVERY list
  the account has when unsaid, and the list a capture lands in when
  the birth names none), WORKQUEUE10_RECONSENT_CLIENT_ID /
  _CLIENT_SECRET / _SCOPES (the reconsent door, waymark-kyg.2: the
  Web-application OAuth client the /auth/google doors consent
  through — the mint client pairs above must name this SAME client
  for a reconsented token to spend), WORKQUEUE10_FLICKR_URL (the household's
  media engine — the :media domain's first authority; unset falls
  back to the in-memory fake, the hub's noop source always wired
  beside it), WORKQUEUE10_GATE_URL (the household's Gate — the
  :thread domain's three rigs, tgram, tgrambot and messa, share ONE
  caller against it; unset falls back to the in-memory twin, so
  offline dev and the declaration gate never reach for the LAN) and
  WORKQUEUE10_GATE_CHAT_LIMIT (how many conversations a listing asks
  for — the window, default 40), WORKQUEUE10_INBOX_TOOL / _INBOX_LIMIT
  / _INBOX_FOLDER / _INBOX_EVERY (the inbox header source, spec-seat
  § 13.8 — which Gate listing tool fills the queue (default
  emila__inbox), how many headers it asks for (40, or \"none\" for a
  rig whose listing takes no limit), an optional folder, and how many
  seconds between passes (900); it reaches the same Gate
  WORKQUEUE10_GATE_URL names, and the same twin when it is unset),
  FACTORY10=1 (fold the day job's kinds in — `factory-resources`),
  FACTORY10_ONLY=1 (the factory ALONE: it implies FACTORY10=1 and
  leaves the household out — `factory-only?`)
  with FACTORY10_GITHUB_TOKEN / _EVERY (the GitHub source behind them,
  waymark-fp62.6.4: the token it spends and how many seconds between
  passes, 300; with no token nothing starts and there is no fake.
  WHICH repositories it reads is not a variable — it is the active
  `repo_policy` rows, read at every pass, waymark-fp62.6.3.8),
  WAYMARK10_DEPLOY_MODE,
  WAYMARK10_AUTO_MIGRATE=1 (dev only — production boots REFUSE on
  schema drift and name the plan), WAYMARK10_OIDC_* (the family
  IdP — waymark10.server.oidc/from-env names them; absent = the
  dev-header resolver, unchanged), WAYMARK10_SEED (a demo engine
  only, docs/spec-demo-clones.md § 1: the name of the seed loaded
  through the doors at boot — it needs FACTORY10=1, an engine named
  demo-…, and no IdP, and the boot refuses otherwise), WAYMARK10_ORG
  (an org, docs/orgkit.md: its directory or its module namespace,
  on the classpath — its kinds are served and its seed loads on a
  fresh engine; see `with-org`), WAYMARK10_ORGS_DIR (the orgs on disk,
  default ../orgs: each one whose org.edn says `:live true` is served
  and seeded the same way, and none is a deps root; see
  `with-live-orgs`).

  Schema evolution: `make migrate-queue` prints the plan (migrate!,
  the :migrate alias); APPLY=1 executes it, DESTRUCTIVE=1
  additionally the state-rename UPDATEs."
  (:require [calendar10.oauth :as gcal-oauth]
            [calendar10.resources.event :as calendar]
            [calendar10.source :as gcal]
            [choreplan10.resources.chore :refer [chore]]
            [choreplan10.resources.chore-run :refer [chore-run]]
            [choreplan10.resources.day :refer [day day-board]]
            [dayplan10.resources.block :refer [block]]
            [dayplan10.resources.context :refer [context]]
            [dayplan10.resources.day-plan :refer [day-plan]]
            [dayplan10.resources.decision :refer [decision]]
            [dayplan10.resources.span :refer [span]]
            [dayplan10.zone :as zone]
            ;; the engine's own half of the bench: the enrolment the
            ;; policy rows drive — see `factory-enrol-pass` below
            [factory10.bench :as bench]
            ;; the day job's kinds, folded in behind FACTORY10=1 — see
            ;; `factory-resources` below
            [factory10.main :as factory]
            ;; the going_live plans the boot's orgs make live (M2e-4)
            [factory10.org-live :as org-live]
            ;; the pull_request Mirror, connected to the factory's source
            [factory10.resources.pull-request :as pull-request]
            ;; …and the source that fills them, behind the same switch
            ;; plus a token — see `factory-source` below
            [factory10.sources.forge :as forge]
            [factory10.sources.github :as github]
            [mealplan10.main :as mealplan]
            [mealplan10.scraper :as scraper]
            [workqueue10.confluence :as conf]
            [workqueue10.reconsent :as reconsent]
            [workqueue10.resources.dwelling :refer [self journal]]
            [workqueue10.resources.hypothesis :refer [hypothesis]]
            [workqueue10.resources.inbox-item :refer [inbox-item]]
            [workqueue10.resources.insight :refer [insight]]
            [workqueue10.resources.letters :refer [letter]]
            [workqueue10.resources.media :refer [media-resource]]
            [workqueue10.resources.person :refer [person]]
            [workqueue10.resources.task :refer [task-resource]]
            [workqueue10.resources.thread :refer [thread-resource]]
            [workqueue10.resources.task-list :refer [task-list-resource]]
            [workqueue10.resources.value :refer [value]]
            [workqueue10.sources.choreplan :as chores]
            [workqueue10.sources.dayplan :as dayplan]
            [workqueue10.sources.flickr :as flickr]
            [workqueue10.sources.gate-chat :as gate-chat]
            [workqueue10.sources.gtasks :as gtasks]
            [workqueue10.sources.homeassistant :as ha]
            [workqueue10.sources.hub :as hub]
            [workqueue10.sources.inbox :as inbox]
            [workqueue10.sources.mealplan :as meals]
            [workqueue10.sources.messa :as messa]
            [workqueue10.sources.tgram :as tgram]
            [workqueue10.sources.tgrambot :as tgrambot]
            [waymark10.dashboard :as dashboard]
            [waymark10.server.goals :as goals]
            [waymark10.server.readings :as readings]
            [waymark10.server.promises :as promises]
            [waymark10.server.wants :as wants]
            [waymark10.server.amendments :as amendments]
            [waymark10.server.amendment-policy :as amendment-policy]
            [workqueue10.connections :as connections :refer [connection]]
            [waymark10.dsl :refer [in-domain]]
            [waymark10.saved-view :refer [saved-view]]
            [waymark10.server.capabilities :as cap :refer [capability]]
            [waymark10.server.clock-shift :as clock-shift]
            [waymark10.server.engine :as engine]
            [waymark10.server.mcp-servers :as mcp-servers]
            [waymark10.server.mirror :as mirror]
            [waymark10.server.oidc :as oidc]
            [waymark10.server.oidc-rp :as oidc-rp]
            [waymark10.server.org :as org-boot]
            [waymark10.server.domains :as domains]
            [waymark10.server.roles :as roles]
            [waymark10.server.runner-links :as runner-links]
            [waymark10.server.schedules :as schedules]
            [waymark10.server.quiet :as quiet]
            [waymark10.server.seed :as seed]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.invoke :as inv]
            [waymark10.server.keys :as seat-keys]
            [waymark10.server.store :as store]
            [waymark10.server.store.migrate :as migrate]
            [waymark10.server.teams :as teams]
            [waymark10.types :as t]
            [waymark10.server.store.postgres :as pg]
            [jsonista.core :as json]
            [workqueue10.onboarding-trial :as onboarding-trial])
  (:gen-class))

(defonce fake-chores
  ;; module-default fake boundaries — tests script them, offline dev
  ;; and the declaration gate run over them
  (conf/fake-source))

(defonce fake-meals
  (conf/fake-source))

(defonce fake-todos
  (conf/fake-source))

(defonce fake-dayplan
  ;; the day plan's prep mirror, as the declaration gate and the
  ;; whole-registry suites see it: the real source drinks THIS engine
  ;; through engine-ref (dayplan/engine-source) and needs a booted
  ;; engine to say anything, so the gate is handed the scriptable twin
  (conf/fake-source))

(defonce fake-gtasks
  ;; google tasks gets its OWN twin rather than conf/fake-source: the
  ;; source is the queue's first cursor-bearing feed, and a fake that
  ;; stands behind the transport runs that cursor for real. It is
  ;; given a capture list because offline dev should be able to WRITE
  ;; the google half too, and "@default" is google's own spelling of
  ;; the account's own list — the fake creates it, so a birth that
  ;; names no list lands somewhere instead of 404ing into conflicted.
  (gtasks/fake-source {:capture "@default"}))

(defonce engine-ref
  ;; the stage-1 fold's late binding: in-process sources need the
  ;; engine that hosts them, and the engine's registry needs the
  ;; sources — start! delivers this between engine and serve
  (atom nil))

(defonce fake-flickr
  ;; the media authority's twin (the transport-standing kind, like
  ;; google's): the real source's cursor echo, kind filter and
  ;; translation all run; only the socket is missing. It rides the
  ;; same engine-ref audience rule the real boundary does, so
  ;; offline dev exercises the addendum's follow-the-row half too.
  (flickr/fake-source
   {:preferred-fn (flickr/engine-audience-fn {:engine-ref engine-ref})}))

(defonce fake-gate
  ;; ONE scriptable Gate behind both thread rigs — the twin stands at
  ;; the TRANSPORT (flickr's kind), so offline dev and the declaration
  ;; gate run the real listing read, the real filters and the real
  ;; translation, with only the socket missing. Empty until something
  ;; scripts it: an unlisted rig discovers nothing, which is the
  ;; honest offline shape.
  (gate-chat/fake-state))

;; both twins ride the same engine-ref birth-fn the real boundaries
;; do, so offline dev exercises the observed-birth half too
(defonce fake-tgram
  (tgram/fake-source fake-gate
                     {:birth-fn (gate-chat/roster-birth-fn
                                 {:engine-ref engine-ref})}))
(defonce fake-messa
  (messa/fake-source fake-gate
                     {:birth-fn (gate-chat/roster-birth-fn
                                 {:engine-ref engine-ref})}))
;; the bot rig's twin, over the same scriptable Gate. It names no
;; participants, so it takes no birth-fn: the account rig beside it
;; owns that half (sources/tgrambot.clj, "who owns which field")
(defonce fake-tgrambot
  (tgrambot/fake-source fake-gate))

(defn- ui-base []
  (or (System/getenv "WAYMARK10_OIDC_APP_URL") "http://localhost:8014"))

(defn- google-token-source
  "The row-first refresh-token read (waymark-kyg.2): the reconsent
  door's stored token wins at mint time, the named env var backstops
  it. Built over engine-ref so the sources — constructed before the
  engine boots — see the row the moment it exists. NOTE: a row token
  can revive a RUNNING real source at its next mint (that is the
  door's whole point); it makes a previously-fake source real only at
  next boot — no hot source swapping (recorded punt)."
  [env-var]
  (connections/google-refresh-token-fn engine-ref (System/getenv env-var)))

(defn home-assistant
  "The ONE Home Assistant boundary, or nil when WORKQUEUE10_HA_URL is
  unset. Built once at boot and handed to two consumers: the \"todo\"
  TaskSource (the queue's personal-capture half) and the engine's
  :services, where a day-plan decision's start door reaches it to fire
  a service launch (dayplan10.resources.decision) — one client, one
  token, two doors."
  []
  (when-some [url (System/getenv "WORKQUEUE10_HA_URL")]
    (ha/http-source
     {:url url
      :ui-url (System/getenv "WORKQUEUE10_HA_UI_URL")
      :token (System/getenv "WORKQUEUE10_HA_TOKEN")
      :lists (System/getenv "WORKQUEUE10_HA_LISTS")
      :zone (System/getenv "WORKQUEUE10_HA_ZONE")
      :capture-list (System/getenv "WORKQUEUE10_HA_CAPTURE")})))

(defn places
  "The passage's hook (waymark-z8u4, the chapter picker): a
  media row's data → the places it offers a passage's from and to —
  a film's chapters, a show's episodes, a book's sections — as tokens
  in the grammar the decision's guards read (1:19:00, S02E05 0:00,
  ch. 7), spelled by the row's own authority. The framework serves
  them at GET /api/media/{id}/-/places (router/places-doc reads
  (:services eng) :places), and the decision form's :places recipe
  points there from the subject in front of the person, so the chips
  come off the row and waymark10 never learns flickr's name.

  A hub row has no authority to ask and offers nothing; so does a row
  of any other kind, and so does a flickr that does not answer — the
  chips are advertisement, the box still takes a typed place, and the
  guard still judges it (sources.flickr/places throws on a dark
  socket; here that is [] and nothing else)."
  [media-srcs kind data]
  (or (when (and (= :media kind) (= "flickr" (str (:source data))))
        (when-some [src (get media-srcs "flickr")]
          (try (vec (flickr/places src data))
               (catch Exception _ nil))))
      []))

(defn services
  "The engine's :services — what a handler or a guard may read of the
  household's wiring through (:services ctx). Home Assistant rides it
  twice, on purpose: the FEATURE TOKEN \"home_assistant\" is the
  declared fact a guard judges (decision's home-assistant-is-wired
  reads :services.features, so a scenario can prove the unwired
  refusal with no database), and :home-assistant is the caller the
  start handler fires — (fn [service data]) over
  sources.homeassistant/call-service!. Both absent when no HA is
  configured, so a service launch refuses at the door rather than
  no-oping. :places is the passage picker (places above), over the
  media confluence's sources — the same map the :media kind drinks
  from, so the row and its chapters come from one flickr. (A
  :passage-link hook rode here for the feed's day screen until the
  feed was retired, 2026-09.)"
  [ha-src media-srcs]
  (cond-> {:features []
           :places (partial places media-srcs)}
    ha-src (-> (update :features conj "home_assistant")
               (assoc :home-assistant
                      (fn fire-home-assistant! [service data]
                        (ha/call-service! ha-src service data))))))

(defn sources
  "The confluence's tag → TaskSource map. The chore kinds live in
  THIS engine since the stage-1 fold (waymark-bwu.1) — their source
  is in-process unless WORKQUEUE10_CHOREPLAN_URL points at a separate
  engine (the pre-fold posture, kept for the transition). The rest go
  real when their URL is set, fake otherwise. \"day_plan\" — the day
  plan's prep, mirrored from decisions (waymark-i89n.4) — is
  in-process always: decision lives nowhere else.

  ha-src: the Home Assistant boundary (home-assistant), shared with
  the engine's :services; the zero-arg arity builds it here."
  ([] (sources (home-assistant)))
  ([ha-src]
   (let [principal (System/getenv "WORKQUEUE10_PRINCIPAL")]
    {"chore" (if-some [url (System/getenv "WORKQUEUE10_CHOREPLAN_URL")]
               (chores/http-source
                {:url url :principal principal
                 :token (System/getenv "WORKQUEUE10_CHOREPLAN_TOKEN")
                 ;; production's bearer: this engine's OWN client
                 ;; mints against the source's audience scope, fresh
                 ;; every hour (waymark-mvl); a static _TOKEN wins
                 :token-fn (oidc/outbound-token-fn "waymark-choreplan10")})
               (chores/engine-source
                {:engine-ref engine-ref :ui-base (ui-base)
                 :principal principal}))
     "meal" (if-some [url (System/getenv "WORKQUEUE10_MEALPLAN_URL")]
              (meals/http-source
               {:url url :principal principal
                :token (System/getenv "WORKQUEUE10_MEALPLAN_TOKEN")
                :token-fn (oidc/outbound-token-fn "waymark-mealplan10")})
              (meals/engine-source
               {:engine-ref engine-ref :ui-base (ui-base)
                :principal principal}))
     "todo" (or ha-src fake-todos)
     ;; the google half of pocket capture — real when the mint CLIENT
     ;; PAIR is configured; the refresh token arrives row-first from
     ;; the reconsent door (env backstops it), and it must carry the
     ;; TASKS scope — the door's default consent asks for both
     "gtasks" (or (gtasks/from-env
                   #(System/getenv ^String %)
                   {:refresh-token-fn (google-token-source
                                       "WORKQUEUE10_GTASKS_REFRESH_TOKEN")})
                  fake-gtasks)
     ;; the day plan's prep: decisions with a prep sentence, drunk from
     ;; this engine the way the thaw tasks are (spec-dayplan, fork e)
     "day_plan" (dayplan/engine-source
                 {:engine-ref engine-ref :ui-base (ui-base)
                  :principal principal})})))

(defn media-sources
  "The MEDIA confluence's tag → source map — a second confluence over
  the same protocol, spec-media.md's move. flickr goes real when
  WORKQUEUE10_FLICKR_URL names the engine (fake otherwise, the
  every-boundary rule), and the hub — the noop authority — is always
  wired, so an authority-less row (the dinner recommendation) works
  from day one."
  []
  {"flickr" (or (flickr/from-env
                 {:preferred-fn (flickr/engine-audience-fn
                                 {:engine-ref engine-ref})})
                fake-flickr)
   "hub" (hub/source)})

(defn thread-sources
  "The THREAD confluence's tag → ThreadSource map — the confluence
  instantiated a third time (docs/spec-threads.md): one :thread kind
  over the household's conversations, from Telegram and from the
  phone's texts. Every rig answers through Gate, so they all share ONE
  caller — gate-proxy's own client, built once here, which is the
  session reuse the door asks for and the reason this is not three
  transports.

  THE `tgram` TAG HOLDS TWO RIGS (waymark-fp62.18.2), in authority
  order: the house's own Telegram account first, the house's bot
  second. One chat is one row whichever rig heard it, so the tag is
  the identity and the pair is a chorus (confluence/chorus). The
  account names the people in a chat; the bot alone answers when the
  family last spoke TO the house, which is what the observe_mention
  door moves on.

  Real when WORKQUEUE10_GATE_URL names the Gate (the every-boundary
  rule; Gate publishes a deployment default, but a source that went
  real by default would have offline dev and the declaration gate
  reaching for the LAN), the shared in-memory twin otherwise. The bot
  needs NO env var of its own: `tgrambot__list_chats` resolves by its
  prefix to the mcp_server row of that name (spec-mcp-servers R-7),
  exactly as `tgram__list_chats` resolves to the gate row."
  []
  (if (some-> (System/getenv "WORKQUEUE10_GATE_URL") str not-empty)
    (let [;; the dispatcher over the engine-ref: each call resolves
          ;; its tool by prefix to an mcp_server row (the gate row,
          ;; seeded at boot from WORKQUEUE10_GATE_URL) and rides that
          ;; row's one client (spec-mcp-servers R-7)
          rpc (gate-chat/rpc {:engine-ref engine-ref})
          limit (some-> (System/getenv "WORKQUEUE10_GATE_CHAT_LIMIT")
                        parse-long)
          birth-fn (gate-chat/roster-birth-fn {:engine-ref engine-ref})
          cfg {:rpc-fn rpc :limit limit :birth-fn birth-fn}]
      {"tgram" [(tgram/source cfg) (tgrambot/source cfg)]
       "messa" (messa/source cfg)})
    {"tgram" [fake-tgram fake-tgrambot] "messa" fake-messa}))

(defn inbox-source
  "The inbox header source (docs/spec-seat.md § 13.8): one Gate
  listing per beat, one `inbox_item` row per new message id, no model
  and no tokens. Real when WORKQUEUE10_GATE_URL names the Gate — the
  every-boundary rule the thread sources state — and the SAME
  in-memory twin the thread rigs run over otherwise, so offline dev
  and the declaration gate never reach for the LAN.

  The engine is injected as two functions rather than a handle: a
  `:mint!` (one row from one document) and an `:exists?` (does the
  house already hold this message id), so the translation stays
  testable without an engine and the create door's exact spelling is
  a wiring concern rather than a source one.

  → nil when this engine does not serve :inbox_item yet. The kind is
  its own declaration; until it lands, the pass has nowhere to mint
  and simply does not start, which is a boot that says so rather than
  one that fails."
  [eng]
  (when (contains? (inv/resources eng) :inbox_item)
    (let [actor (t/principal {:id "workqueue10-inbox"
                              :type :system
                              :display "The inbox source"})
          st (:storage eng)
          url (some-> (System/getenv "WORKQUEUE10_GATE_URL") str not-empty)]
      (inbox/source
       {:rpc-fn (if url
                  (gate-chat/rpc {:engine-ref engine-ref})
                  (gate-chat/fake-rpc fake-gate))
        :tool (or (some-> (System/getenv "WORKQUEUE10_INBOX_TOOL")
                          str not-empty)
                  inbox/default-tool)
        ;; the window, or "none" for a rig whose listing takes no
        ;; limit argument at all (emila's input schema is Gate's, not
        ;; ours — the escape hatch is an env var, not a deploy)
        :limit (let [v (some-> (System/getenv "WORKQUEUE10_INBOX_LIMIT")
                               str not-empty)]
                 (cond (nil? v) inbox/default-limit
                       (= "none" v) :none
                       :else (or (parse-long v) inbox/default-limit)))
        :folder (some-> (System/getenv "WORKQUEUE10_INBOX_FOLDER")
                        str not-empty)
        :mint! (fn [doc] (:row (inv/create! eng :inbox_item doc
                                            {:principal actor})))
        ;; the durable half of the dedupe, asked per id: the rig's
        ;; window is forty headers, so this is at most forty small
        ;; reads a beat, and it is the only answer that outlives the
        ;; process (the source's own atom covers the rest)
        :exists? (fn [id]
                   (try
                     (boolean
                      (seq (store/with-tx st
                             (fn [tx]
                               (store/query-rows st tx :inbox_item
                                                 {:message_id id}
                                                 {:limit 1})))))
                     ;; a read we could not make answers HELD, never
                     ;; new: a message minted twice is a second row
                     ;; the person must dismiss, and a message minted
                     ;; one beat late is a message minted
                     (catch Exception _ true)))}))))

(defn- inbox-every-seconds []
  (or (some-> (System/getenv "WORKQUEUE10_INBOX_EVERY") parse-long)
      inbox/default-every-seconds))

(defonce fake-calendar
  ;; module-default fake boundary — tests script it, offline dev and
  ;; the declaration gate run over it
  (gcal/fake-calendar))

(defn calendar-adapter
  "The real Google Calendar when CALENDAR10_GOOGLE_* names a
  credential, the scriptable fake otherwise — the same
  real-when-configured rule every other boundary here follows."
  []
  (or (gcal/from-env
       (gcal-oauth/from-env
        #(System/getenv ^String %)
        {:refresh-token-fn (google-token-source
                            "CALENDAR10_GOOGLE_REFRESH_TOKEN")}))
      fake-calendar))

;; ── the day job, behind a switch (waymark-fp62.6.2, R-8) ────────────

(defn factory-only?
  "FACTORY10_ONLY=1: the factory without the household (epic 00680418,
  self-host). A self-hoster wants tickets, changes and seats, not
  chores, meals and the fakes standing in for their sources — so this
  boot serves `factory-only-resources` and starts no household source,
  surface, connection or inbox pass. It implies FACTORY10=1 (see
  `factory-on?`). Unset, the boot is unchanged."
  []
  (= "1" (System/getenv "FACTORY10_ONLY")))

(defn- factory-on?
  "FACTORY10=1, or FACTORY10_ONLY=1, which implies it."
  []
  (or (= "1" (System/getenv "FACTORY10")) (factory-only?)))

(defn factory-resources
  "factory10's kinds — `ticket`, `change`, `ci_run` and `repo_policy` — when FACTORY10=1,
  and nothing otherwise.

  WHY A SWITCH AND NOT A DEFAULT. factory10 is a MODULE, like
  workqueue10: the household's queue does not carry the day job's
  kinds, and a company's engine boots without the household's. The
  house has one reason to hold them anyway, and it is R-8's: the first
  proving ground for the CI failure classifier is THIS repository's
  own gate, so the household's engine must be able to serve a red run
  before a seat ever runs at work. A switch gives it that without
  moving the default boot: `make dev-queue` with FACTORY10=1 serves
  the factory beside the family, and every other boot is untouched.

  THE NAMESPACE LOADS EITHER WAY, and that is deliberate. A
  declaration runs the check battery at import, so a broken factory10
  declaration refuses `make check-queue` and every test-queue shard —
  the household's gate reads the day job's law whether or not it
  serves it."
  []
  (if (factory-on?)
    (factory/resources)
    []))

(defn factory-source
  "The GitHub source that FILLS change and ci_run (waymark-fp62.6.4), or
  nil.

  TWO SWITCHES, AND BOTH MUST BE ON. FACTORY10=1 folds the kinds in,
  and the credential the source spends is the `secret` row
  FACTORY10_GITHUB_SECRET names, else FACTORY10_GITHUB_TOKEN (R-5.4 of
  docs/spec-first-run.md). With neither set this answers nil and
  NOTHING starts. There is no
  fake here, deliberately, and that is the one place this boundary
  differs from every other one in this file: a fake GitHub would write
  rows about pull requests nobody has, into the house's own engine.
  The fake belongs to the suite, where it stands behind the transport.

  WHICH REPOSITORIES IT READS IS THE ROWS (waymark-fp62.6.3.8). The
  source is handed a function, not a list, and asks it at every pass:
  the repositories of the active `repo_policy` rows. One sentence a
  person writes says what submit means in a repository and that the
  house polls it, and a retire stops the polling with no deploy."
  [eng]
  (when (factory-on?)
    (github/from-env #(System/getenv ^String %)
                     #(bench/active-repositories eng)
                     (forge/cursor-store eng)
                     ;; an id is a uuid; a word like `github` is a name
                     #(when (parse-uuid %) (secrets/value-of eng %))
                     #(secrets/value-named eng %))))

(defn- factory-every-seconds []
  (or (some-> (System/getenv "FACTORY10_GITHUB_EVERY") parse-long)
      forge/default-every-seconds))

(defn resources
  "One domestic economics (waymark-bwu), across the household's
  domains: the queue's kind, the folded chore registry (chore,
  chore_run, day — bwu.1), the folded meal registry (bwu.2), the
  calendar (waymark-6k5.2), and the day plan's five (context,
  day_plan, block, span, decision — waymark-i89n, the :day domain).
  The evening fold (activity, evening_plan, evening_session —
  waymark-26j) was retired in 2026-09, and the house's permission
  slip (permission_slip — waymark-442.6) with it.

  The calendar's event kind comes from calendar10, NOT from
  mealplan/resources: it stopped being a meals concern when it became
  writable and got a domain of its own. mealplan/meal-resources is
  the ten kinds that are genuinely the meal plan's. prep_task is
  mealplan's NATIVE kind now; choreplan's HTTP mirror of it retired
  with bwu stage 2 — the day board joins the real rows.

  The queue's domain carries TWO kinds: the work itself, and the
  named lists some authorities keep it in. :task_list rides a second
  confluence over the SAME source map, narrowed by conf/list-sources
  to the sources that satisfy TaskListSource — google's task lists
  and home assistant's todo entities today, whatever declares the
  protocol tomorrow. The sources with no list concept (a chore run's,
  a prep task's) are simply absent from it.

  THE MEDIA DOMAIN is the confluence instantiated a second time
  (spec-media.md): one :media kind over its own tag → source map —
  flickr, the household's media engine, and the hub's noop source
  for the rows no catalog owns. Same protocol, same routing law,
  different canonical doc.

  THE THREAD DOMAIN is the confluence instantiated a THIRD time
  (docs/spec-threads.md), over a protocol of its own: :thread, the
  household's conversations as ADDRESSES — one row per chat from
  Telegram and the phone's texts, carrying titles, times and names
  and never a word anybody said. Domainless like :person, and for
  the same family reason: who this house talks to is not a domain of
  logistics beside queue/chores/meals.

  srcs: the task confluence's tag → TaskSource map; media-srcs: the
  media confluence's; thread-srcs: the thread confluence's (the
  narrower arities fill both with the offline fakes — the pre-media
  and pre-thread call sites' shapes, kept); adapter: the family
  calendar's event boundary (a MirrorAdapter AND MirrorCreateAdapter
  — this one is written to, not merely read)."
  ([srcs adapter]
   (resources srcs {"flickr" fake-flickr "hub" (hub/source)} adapter))
  ([srcs media-srcs adapter]
   (resources srcs media-srcs adapter nil))
  ([srcs media-srcs adapter report-fn]
   (resources srcs media-srcs
              {"tgram" [fake-tgram fake-tgrambot] "messa" fake-messa}
              adapter report-fn))
  ([srcs media-srcs thread-srcs adapter report-fn]
   (-> (in-domain :queue [(task-resource (conf/confluence srcs report-fn))
                          (task-list-resource
                           (conf/list-confluence (conf/list-sources srcs)
                                                 report-fn))])
       (into (in-domain :media [(media-resource
                                 (conf/confluence media-srcs report-fn))]))
       (into (in-domain :chores [chore chore-run day]))
       (into (in-domain :meals (mealplan/meal-resources)))
       ;; the day plan (waymark-i89n, docs/spec-dayplan.md): the
       ;; template, the day, its blocks, their windows, and the
       ;; decisions made into the blocks. Materialisation is day_plan's own
       ;; :on-create, so no consumer registers in start!; a decision's
       ;; prep reaches the queue through the "day_plan" source above
       (into (in-domain :day [context day-plan block span decision]))
       ;; the kind self-declares :domain :calendar; in-domain would
       ;; stamp the same token, and saying it here keeps the domains
       ;; legible in one place
       (into (in-domain :calendar (calendar/resources adapter)))
       ;; the composition kinds (waymark-rla, waymark-ggw): the two
       ;; framework kinds that let the family author what a developer
       ;; otherwise declares once per deploy — a saved_view, a dashboard
       ;; the anchorless surface's user-composed sibling. Opt-in, never
       ;; engine magic; dashboard-slot rides along because the parent's
       ;; :owns edge needs the child on the same engine. Left domainless
       ;; on purpose: composing a view isn't a domain of family life
       ;; beside queue/chores/meals/calendar, so these fold behind the
       ;; ⋯ menu rather than minting a top-level nav group of their own.
       ;; saved_view first so the collections merge (collections.clj)
       ;; has its kind hosted.
       ;; the capability registry (waymark-44h): the grantable
       ;; EXTERNAL powers this deployment names — enforcement lives
       ;; at Gate, the law lives here. Domainless like the
       ;; composition kinds, and for the same reason. The breaker
       ;; panel (waymark-kyg.1) sits beside them: infrastructure the
       ;; family reads when something is dark, not a domain of family
       ;; life.
       ;; the dwelling kinds (waymark-4zj.1): an agent's :self profile
       ;; and the shared :journal, one entry per row. Domainless like
       ;; the composition and capability kinds — an agent's continuity
       ;; and our shared history are the house's inner life, not a
       ;; domain of family logistics beside queue/chores/meals. Their
       ;; privacy is the framework's own: humans unscoped see all,
       ;; agents default-deny see nothing but their OWN (the
       ;; own-surface addition in waymark10.server.grants).
       ;; :letter rides beside them (waymark-tti.3): the doorstep
       ;; shelf — addressed notes between inhabitants, two-party
       ;; own-surface (author OR recipient), never grantable.
       ;; :insight rides last (waymark-iqa.6): a finding, its
       ;; citations, and the one physical next step, published by a
       ;; leashed agent at the MCP door and answered by a member — a
       ;; standalone record since the feed was retired (2026-09).
       ;; Domainless for the same family reason the rest are: what the
       ;; house has NOTICED about itself is not a domain of logistics
       ;; beside queue/chores/meals. The compiler is not in the tree
       ;; and must not be (docs/spec-feed.md § 'The compiler
       ;; contract'); this kind is the engine's half of its leash.
       ;; :value rides last (waymark-jfv.2): what this house actually
       ;; CARES about, written down by the person who cares about it —
       ;; "making memories with the family", "Grandpa is cared for",
       ;; "building", each beside the activities he loves. Domainless
       ;; for the same family reason the rest are, and the clearest
       ;; case of it: what a household values is not a domain of
       ;; logistics beside queue/chores/meals, it is what the
       ;; logistics are FOR. Hand-written rather than a :decision — a
       ;; value is long-lived law, not a one-shot verdict — and
       ;; :nav :secondary on purpose. Declared is law; learned is
       ;; evidence that files asks: an agent may not touch a value at
       ;; any door, and petitions it by publishing an insight whose one
       ;; next step is the value's own "these still stand"
       ;; (docs/spec-outcome-menu.md § 'The value kind').
       ;; (:tickler, :outcome, :outcome_piece and :composition_request
       ;; rode here beside it until the feed was retired, 2026-09.)
       ;; :person rides last (waymark-jfv.11): the roster — who is who
       ;; in this house, so plans stop guessing. It exists because a
       ;; composer read correct rows and invented the relationship
       ;; between them, pairing a woodworking Saturday with a caregiver
       ;; as though he were a son. Their everyday name, how they
       ;; relate in the owner's own words, who they relate THROUGH, when
       ;; they were born if the house knows, and whether they are in
       ;; this family's life now or were — current and past as STATES,
       ;; because a CNA who leaves is a transition worth a record.
       ;; Domainless for the same family reason value is: who this
       ;; household's people are is not a domain of logistics beside
       ;; queue/chores/meals, it is who the logistics are ABOUT. NOT
       ;; members: a member is a login principal and most of these
       ;; people will never log in. :nav :secondary for value's reason
       ;; — a roster is not a thing to do.
       ;; :thread rides last (waymark-36s): the household's
       ;; conversations as ADDRESSES — a row per chat, so a fact found
       ;; in a text has somewhere to point, the sitting's thread
       ;; selection reads ROWS instead of guessing, and a thread whose
       ;; last word moved is an arrival. Domainless beside :person for
       ;; the same family reason, and :nav :secondary for value's: a
       ;; conversation is not a thing to do, and a permanently-open
       ;; row on a primary kind would card in do-now forever. Mirror
       ;; the THREAD, never the messages — titles, times and names;
       ;; bodies stay behind Gate under a capability a person approved.
       ;; :hypothesis rides last (waymark-bug, docs/spec-hypotheses.md):
       ;; the belief layer, and the house's first row that carries a
       ;; NUMBER about the people in it. A claim in the household's own
       ;; words, one of five shapes, the rows it is about, where the
       ;; guess started — and a posterior no door can set, folded from
       ;; the typed findings whose citations overlap what the claim is
       ;; about. It sits beside :value and :insight for the family
       ;; reason those two do: what this house believes about itself is
       ;; not a domain of logistics beside queue/chores/meals, it is
       ;; what the logistics are ABOUT. Hand-written rather than a
       ;; :decision — a belief is long-lived and keeps moving, not a
       ;; one-shot verdict — and :nav :secondary for value's reason. Its
       ;; machine is value's, on purpose: observed → affirmed, with
       ;; `restate` for the reading that noticed it and `revise` for the
       ;; person whose house it is about. A REALLY IMPORTANT WALL RIDES
       ;; IT: the run that read the evidence can never answer what it
       ;; means (four eyes on `observed_by`, and no grant opens that
       ;; arm), because every likelihood ratio in the table assumes the
       ;; evidence was typed by somebody who did not know what it would
       ;; do.
       ;; :inbox_item rides last (docs/spec-seat.md § 13.8): the
       ;; household's unanswered mail as rows, and the decision tree
       ;; over them — queued, researched, then the action item or the
       ;; dismissal. It is here because a seat that walks a TREE costs
       ;; a fraction of one that reasons in prose: the envelope offers
       ;; one door at a time, so the walk needs no judgment the machine
       ;; does not frame, and a leaf is never offered again — which is
       ;; week one's duplicate-task refusals turned into a queue rather
       ;; than a sentence in a charter. Domainless for the family
       ;; reason the rest are: whose mail wants what is not a domain of
       ;; logistics beside queue/chores/meals, it is the doorstep in
       ;; front of all of them. :nav :secondary for value's reason — an
       ;; unread message is not a thing to DO, and the work it turns
       ;; into is born through task's own create door inside the `yes`
       ;; handler, under the sitter's own name.
       (into (into [saved-view capability connection self journal letter
                    insight value person hypothesis inbox-item goals/goal
                    readings/measure-reading promises/promise wants/want
                    amendments/amendment amendment-policy/amendment-policy
                    (thread-resource (conf/thread-confluence thread-srcs
                                                             report-fn))]
                   dashboard/resources))
       ;; …and the day job, when the switch is on (waymark-fp62.6.2,
       ;; R-8). Empty by default; see `factory-resources` above. The
       ;; kinds carry their own :factory domain, so `in-domain` is not
       ;; wanted here — factory10.main stamps it.
       (into (factory-resources)))))

(def surfaces
  "Both decision screens, one engine: the housekeeper's day board and
  the planner's week board."
  (into [day-board] mealplan/surfaces))

(defn check-resources
  "Zero-arg so the declaration gate needs no env — every kind over
  the offline fakes."
  []
  (resources {"chore" fake-chores "meal" fake-meals "todo" fake-todos
              "gtasks" fake-gtasks "day_plan" fake-dayplan}
             {"flickr" fake-flickr "hub" (hub/source)}
             {"tgram" [fake-tgram fake-tgrambot] "messa" fake-messa}
             fake-calendar
             nil))

(defn factory-only-resources
  "What FACTORY10_ONLY=1 serves: the framework's own domainless kinds
  (saved views and dashboards, the capability registry, the breaker
  panel, the dwelling kinds and letters, a person's wants and the
  values they serve) and the factory's kinds — and no household
  domain, kind or fake. `value` rides beside `want` because the :wants
  module refuses an app that serves want without it
  (checks_assembly [want-without-value]). The engine enrols its own
  (seat, member, grant …) either way."
  []
  (-> [saved-view capability connection self journal letter goals/goal
       readings/measure-reading promises/promise value wants/want
       amendments/amendment amendment-policy/amendment-policy]
      (into dashboard/resources)
      (into (factory/resources))))

(defn with-org
  "`resources` with the kinds of the org WAYMARK10_ORG names folded in
  (docs/orgkit.md, epic cafa6106 M1b), or as they are when `org` is
  nil. The engine's registry judges them with everything else, so a
  broken org kind fails the boot with the registry's own message. With
  FACTORY10_ONLY=1 the engine is framework, factory and the one org.
  An org not on the classpath is found on disk under `orgs-dir`,
  WAYMARK10_ORGS_DIR's value (ticket 8c331ba3)."
  ([resources org]
   (with-org resources org (System/getenv "WAYMARK10_ORGS_DIR")))
  ([resources org orgs-dir]
   (if org
     (into (vec resources) (org-boot/resources org orgs-dir))
     resources)))

(defn org-on-boot!
  "The org's seed, behind WAYMARK10_ORG and nothing otherwise: loaded
  through the doors as the org's owner on a fresh engine, and skipped
  on an engine that holds its marker. A refusal throws, so the boot
  ends before the server listens. `org` is the org's name, as
  `org-boot/org-name` read the variable; `opts` are `org-boot/boot!`'s."
  ([eng org] (org-on-boot! eng org {}))
  ([eng org opts]
   (when org
     (org-boot/boot! eng org opts))))

(defn with-live-orgs
  "`resources` with the kinds of the live orgs `orgs` names folded in
  (`org-boot/live-orgs` over WAYMARK10_ORGS_DIR, ticket 29f8e07a): each
  loaded from its directory, none a deps root, and judged by the
  registry beside everything before it. An org that fails it is
  skipped with a crack, and the engine boots (ticket 77ad4315). →
  `org-boot/admit`'s {:resources :orgs :cracks}; seed only its :orgs."
  [resources orgs]
  (org-boot/admit resources orgs engine/full-registry))

(defn declared
  "The kinds this engine boots with: `base` with the org `org` names
  (WAYMARK10_ORG's) and the live orgs under `orgs-dir` (WAYMARK10_ORGS_DIR's
  value), less that one, folded in — the one fold `start!` serves and
  `migrate!` plans, so the plan sees every table the boot's drift check
  judges (ticket b56bbf8e). → `with-live-orgs`' {:resources :orgs :cracks}."
  ([base org orgs-dir] (declared base org orgs-dir true))
  ([base org orgs-dir live?]
   (with-live-orgs
     (with-org base org orgs-dir)
     (if live?
       (->> (org-boot/live-orgs (org-boot/orgs-dir orgs-dir))
            (remove #(= org (:org %)))
            vec)
       []))))

(defn fold-live-orgs?
  "Whether this boot folds the live orgs under WAYMARK10_ORGS_DIR into
  `declared`. Not on a seeded factory-only clone with the variable
  unset, as an onboarding trial boots (ticket 3826d105): its house is
  its seed's alone, and the image's orgs/ holds the home house's
  products, whose seeds would make their seats (designer, producer,
  world-keeper …) in it. A clone that wants them names the directory."
  []
  (not (and (factory-only?)
            (= "1" (System/getenv "WAYMARK10_CLONE"))
            (some-> (System/getenv "WAYMARK10_SEED") .trim not-empty)
            (nil? (some-> (System/getenv "WAYMARK10_ORGS_DIR") .trim not-empty)))))

(defn planned-kinds
  "The normalized kinds `migrate!` plans against storage: `declared`'s,
  through the registry, as the boot's drift check reads them."
  ([base org orgs-dir] (planned-kinds base org orgs-dir true))
  ([base org orgs-dir live?]
   (vals (:kinds (engine/full-registry (:resources (declared base org orgs-dir live?)))))))

(defn live-resources
  "`base` as `start!` serves it: `declared`'s fold, with WAYMARK10_ORG's
  org and the live orgs under WAYMARK10_ORGS_DIR as `fold-live-orgs?`
  says. Every one-shot command over the live database builds its
  engine on this (ticket e13c3e7b): the engine's boot sweeps each
  seat's scope against its registry, and a registry without the live
  orgs' kinds marked every org seat's entries on them stale, which
  takes them out of the seat's grant (R-7.3)."
  ([base]
   (live-resources base
                   (org-boot/org-name (System/getenv "WAYMARK10_ORG"))
                   (System/getenv "WAYMARK10_ORGS_DIR")
                   (fold-live-orgs?)))
  ([base org orgs-dir live?]
   (:resources (declared base org orgs-dir live?))))

(defn live-orgs-on-boot!
  "Each live org's seed, after WAYMARK10_ORG's: loaded on a fresh
  engine and skipped on one that holds its marker. A refusal skips that
  org with a line and a draft ticket, and the house boots (ticket
  087753c1). `opts` are `org-boot/boot!`'s."
  ([eng orgs] (live-orgs-on-boot! eng orgs {}))
  ([eng orgs opts]
   (org-boot/boot-live! eng orgs opts)))

(defn- dsn
  "WORKQUEUE10_DSN, with the password in the file WORKQUEUE10_DSN_PASSWORD_FILE
  names appended when it is set (docs/spec-first-run.md R-4.3), so the
  password never rides the environment."
  []
  (let [^String base (or (System/getenv "WORKQUEUE10_DSN")
                         "jdbc:postgresql://localhost:5433/workqueue10_dev?user=ckopsa")
        ^String pw-file (some-> (System/getenv "WORKQUEUE10_DSN_PASSWORD_FILE") .trim not-empty)]
    (if pw-file
      (str base (if (.contains base "?") "&" "?") "password="
           (java.net.URLEncoder/encode (.trim ^String (slurp pw-file)) "UTF-8"))
      base)))

(defn- deploy-mode []
  (case (System/getenv "WAYMARK10_DEPLOY_MODE")
    "propose" :propose
    :promote))

(defn- ensure-capabilities!
  "The registry's boot seed (waymark-44h): the capabilities this
  deployment grants ride the code, ensured idempotently — created
  when absent, never overwritten; retire/restore stay the humans'
  doors.

  ONE ROW, NOT FOURTEEN (waymark-fp62.10.4). The twelve Gate tokens
  this seed used to carry are the `gate` mcp_server row's `powers`
  now, and the row is the vocabulary: seeding them here would
  register one word twice. They are not merely dropped from the seed
  — `mcp-servers/sweep-capabilities!` runs below and retires the rows
  a deployment already carries. What is left is the one power NO
  server enforces, held by this engine itself, which has nowhere
  else to be named (`feed.preview_as` stood beside it until the feed
  was retired, 2026-09)."
  [eng]
  (doseq [{:keys [token] :as cap}
          [;; spec-seat.md R-12.11: this engine's own
           ;; hand on the harness's scheduler, held by the engine and
           ;; never by a grant a sitter can wear. Seeded because naming
           ;; the power is what makes it auditable
           schedules/write-capability]]
    (when (empty? (store/with-tx (:storage eng)
                    (fn [tx] (store/query-rows (:storage eng) tx :capability
                                               {:token token} {:limit 1}))))
      (inv/create! eng :capability cap
                   {:principal (t/principal {:id "workqueue10-boot"
                                             :type :system
                                             :display "Boot seed"})}))))

(defn- connection-descriptors
  "The breaker panel's inventory (waymark-kyg.1): one entry per wired
  authority, real-or-fake judged by the same env gates sources/
  media-sources/calendar-adapter judge by — said HERE so the panel
  can say out loud when a boundary quietly fell back to its twin.
  chore and meal are real either way: the in-process fold is the
  authority, not a stand-in. The hub is the noop authority — a
  permanently live breaker, wired so the inventory is whole."
  []
  {"chore" {:mode "real"}
   "meal" {:mode "real"}
   ;; the day plan's prep mirror: in-process like chore and meal, so
   ;; real either way
   "day_plan" {:mode "real"}
   "todo" {:mode (if (System/getenv "WORKQUEUE10_HA_URL") "real" "fake")}
   ;; the google pair: real when the mint CLIENT PAIR is set — the
   ;; same judgment gtasks/from-env and gcal-oauth/from-env make now
   ;; that the refresh token arrives row-first at mint time; a real
   ;; source with no token anywhere reads dark with an honest error,
   ;; which is exactly the state the reconsent door fixes
   "gtasks" {:provider "google"
             :mode (if (and (System/getenv "WORKQUEUE10_GTASKS_CLIENT_ID")
                            (System/getenv "WORKQUEUE10_GTASKS_CLIENT_SECRET"))
                     "real" "fake")}
   "flickr" {:mode (if (System/getenv "WORKQUEUE10_FLICKR_URL")
                     "real" "fake")}
   "hub" {:mode "real"}
   ;; the thread rigs, all behind ONE Gate caller — so they are
   ;; real or fake together, and the panel says which by the same env
   ;; gate thread-sources judges by. NO :provider: that key advertises
   ;; a /auth/<provider>/reconsent door, and Gate's credential is
   ;; Gate's own — there is nothing here for a person to re-consent to
   ;; `tgram` is the TAG and not one rig: the house's account and the
   ;; house's bot answer for it together (thread-sources), so they
   ;; break together and one breaker says so
   "tgram" {:mode (if (System/getenv "WORKQUEUE10_GATE_URL") "real" "fake")}
   "messa" {:mode (if (System/getenv "WORKQUEUE10_GATE_URL") "real" "fake")}
   "calendar" {:provider "google"
               :mode (if (and (System/getenv "CALENDAR10_GOOGLE_CLIENT_ID")
                              (System/getenv "CALENDAR10_GOOGLE_CLIENT_SECRET"))
                       "real" "fake")}})

(defn assert-reconsent-client-pairing!
  "Refuse to boot on the household misconfig that silently breaks
  capture (waymark-kyg.2, finding #6 review): a refresh token minted
  through the reconsent door's OAuth client spends ONLY at that same
  client. If the door names a client id and a google source's MINT
  pair names a DIFFERENT one, a reconsented token could never spend
  (Google 400 invalid_grant) AND it would shadow a working env token.
  A silent break of the very capability the door exists to repair
  deserves a boot failure, not a warning."
  ([] (assert-reconsent-client-pairing! #(System/getenv ^String %)))
  ([env]
   (when-some [door (not-empty (str (env "WORKQUEUE10_RECONSENT_CLIENT_ID")))]
     (doseq [[label var] [["gtasks" "WORKQUEUE10_GTASKS_CLIENT_ID"]
                          ["calendar" "CALENDAR10_GOOGLE_CLIENT_ID"]]]
       (when-some [mint (not-empty (str (env var)))]
         (when-not (= door mint)
           (throw (ex-info
                   (str "reconsent client mismatch: "
                        "WORKQUEUE10_RECONSENT_CLIENT_ID (" door ") differs "
                        "from " var " (" mint ") — a token reconsented "
                        "through the door could never spend at the " label
                        " source's mint client (Google 400 invalid_grant), "
                        "and would shadow a working env token. Point BOTH at "
                        "the same Web-application OAuth client, or unset one.")
                   {:reconsent-client door :mint-client mint :source label}))))))))

(defonce ^:private dev (atom nil))

(defn- demo-seed?
  "Whether WAYMARK10_SEED names a demo seed: a name, and not one of a
  seed marked `:live-ok`. A live seed is a self-hosted engine's first
  boot, so it gets no demo clock and needs no FACTORY10=1 of its own:
  its steps are judged by the law, which refuses a kind not served. A
  name this commit carries no seed for counts as a demo one, and
  `seed/boot!` refuses it. `seed` is the variable's value."
  [seed]
  (boolean
   (when-some [n (some-> seed str not-empty)]
     (not (:live-ok (seed/read-seed n))))))

(defn- gate-row-on-boot!
  "The bridge of Gate's deprecation (spec-mcp-servers § 3 step 1): one
  mcp_server row named gate, passthrough, at the Gate
  WORKQUEUE10_GATE_URL names, seeded once and never overwritten. The
  sources and the power door resolve every <rig>__<tool> name through
  it until each rig has its own row. A demo engine (a demo seed,
  `demo-seed?`, docs/spec-demo-clones.md § 4) gets none, whatever the
  url says: a passthrough row answers to every unprefixed tool name, so
  the seeded held call would be forwarded at Gate's address and not
  refused with the no-server sentence. A `:live-ok` seed is a
  self-hosted engine, not a clone, so it gets the row. `gate-url` and
  `seed` are the two variables' values as `start!` read them."
  [eng gate-url seed]
  (when-not (demo-seed? seed)
    (when-some [url (some-> gate-url str not-empty)]
      (mcp-servers/ensure-gate-row! eng {:url url}))))

(defn- seed-on-boot!
  "The seed (docs/spec-demo-clones.md § 1), behind WAYMARK10_SEED
  and nothing otherwise. The demo seed's tickets are rows of a factory
  kind, so a demo engine boots with FACTORY10=1 and this refuses one
  that does not; a `:live-ok` seed is not asked (`demo-seed?`).
  `seed/boot!` refuses an engine not named `demo-…` for a seed not
  `:live-ok`, one with an IdP, and a step the law refuses. Every refusal throws,
  so the boot ends before the server listens. WAYMARK_WALL_URL is the
  clone's wall (§ 4): when it is set the seed's walled servers are
  made at it, so the seeded held call is forwarded to the wall. `seed`,
  `factory` and `wall-url` are the three variables' values as `start!`
  read them. An unclaimed engine (spec-first-run R-4.5) is not seeded
  here: its owner is not known yet, and the claim runs the seed
  (`claim-seed`)."
  [eng seed factory wall-url]
  (when-some [seed-name (when-not (:claim eng) (some-> seed str not-empty))]
    (when (and (demo-seed? seed-name) (not= "1" factory))
      (throw (ex-info "WAYMARK10_SEED is set and FACTORY10 is not 1: the seed's tickets need the factory kinds, so a demo engine boots with FACTORY10=1."
                      {:seed seed-name})))
    (seed/boot! eng seed-name
                {:wall-url (some-> wall-url str not-empty)})))

(defn- claim-seed
  "The claim's :on-claim hook (docs/spec-first-run.md R-4.6, R-5.1):
  a right claim code loads the seed WAYMARK10_SEED names, once, with
  the claimer as its `owner` param, so the seed's rows are theirs, and
  the repository the claim names as its `repo` param (ticket 307a2db7).
  `load!` writes the completion marker as the boot seed's does. The
  other params are WAYMARK10_SEED_PARAMS's, and a `pull_token_file`
  among them is read from the keys volume (`seed/read-params`), so the
  pull token never rides the environment. `:claim` tells `seed/admit!`
  this is the claim's own load, so the members the boot or the claim
  wrote do not refuse it (ticket f1ee8cfa). nil with no seed. `seed` and
  `params-text` are the two variables' values as `start!` read them."
  [seed params-text]
  (when-some [seed-name (some-> seed str not-empty)]
    (fn [eng owner repo]
      (seed/boot! eng seed-name
                  {:claim owner
                   :params (cond-> (assoc (seed/read-params params-text) :owner owner)
                             repo (assoc :repo repo))}))))

(def membership
  "Who the serving engine admits (ticket c157a094): invited members
  only. An unknown principal is refused 403 (members `not-invited`)
  and no member row is written; an existing member, a presented
  invite token and a delegate of an active member (spec-connector-door
  § 3) still pass. The IdP admits any Google account, so first sight
  is no invitation."
  :invited-only)

(defn- org-clone?
  "Whether this boot is an org clone (ticket be579386): WAYMARK10_ORG
  names an org and WAYMARK10_CLONE is 1, as clone-mcp boots one with no
  WAYMARK10_SEED. `org` and `clone` are the two variables' values as
  `start!` read them."
  [org clone]
  (boolean (and (some-> org str not-empty) (= "1" clone))))

(defn- clocked-engine
  "The engine `build` makes of `opts`, with the demo clock
  (docs/spec-agent-demo-walks.md § 7) assembled behind a demo seed
  (`demo-seed?`) or an org clone (`org-clone?`, so a filmed week moves
  day by day) and nothing otherwise: the `clock_shift` kind, the
  `:now-fn` its shifts move, and the offset read back from the rows, so
  a restarted clone keeps its time. An org clone is built `:clone? true`,
  which the kind's guard admits beside the `demo-` name. A working
  engine, and one booted with a `:live-ok` seed, is built from `opts` as
  they are: it serves no such kind and has no offset to read.
  `seed-on-boot!` then refuses a seeded engine not named `demo-…` or one
  with an IdP, and the kind's own guard asks that again at each shift.
  `seed` is the variable's value as `start!` read it."
  [seed org-clone? build opts]
  (cond
    (demo-seed? seed)
    (clock-shift/install! (build (clock-shift/with-clock opts)))

    org-clone?
    (clock-shift/install! (build (clock-shift/with-clock (assoc opts :clone? true))))

    :else (build opts)))

(defn start!
  "Boot and serve. Returns the engine."
  []
  (assert-reconsent-client-pairing!)
  (let [;; WAYMARK10_QUIET (server/quiet): the database refuses every
        ;; write, and no boot row, seed or pass below is attempted
        quiet? (quiet/env-quiet?)
        storage (pg/storage (dsn) {:read-only? quiet?})
        ;; FACTORY10_ONLY=1: no household source is built at all
        only? (factory-only?)
        ;; WAYMARK10_ORG: the one org this engine serves, or nil
        org (org-boot/org-name (System/getenv "WAYMARK10_ORG"))
        ;; the one Home Assistant, shared by the todo source and the
        ;; engine's :services (a decision's service launch fires
        ;; through it) — built once, or nil when unconfigured
        ha-src (when-not only? (home-assistant))
        ;; the media confluence's sources, built once: the :media kind
        ;; drinks them and :services :places asks the same flickr for
        ;; a row's chapters (waymark-z8u4)
        media-srcs (if only? {} (media-sources))
        ;; the kinds to serve: the live orgs fold in last, and one that
        ;; fails the registry is skipped with a crack, not fatal;
        ;; WAYMARK10_ORGS_DIR names the live orgs on disk, and migrate!
        ;; plans this same fold
        admitted (declared
                  (if only?
                    (factory-only-resources)
                    (resources
                     (sources ha-src)
                     media-srcs
                     (thread-sources)
                     (calendar-adapter)
                     (connections/fan-reporter engine-ref)))
                  org
                  (System/getenv "WAYMARK10_ORGS_DIR")
                  (fold-live-orgs?))
        ;; with-push: task declares :push-on-write, and engine boot
        ;; does not auto-wire the post-commit push pass (the recorded
        ;; seam in mirror/with-push) — the embedding wraps
        eng (clocked-engine (System/getenv "WAYMARK10_SEED")
                            (org-clone? org (System/getenv "WAYMARK10_CLONE"))
                            #(mirror/with-push (engine/engine %))
                            {:storage storage
                             :resources (:resources admitted)
                             ;; the calendar's adapter is no confluence,
                             ;; so its health arrives kind-level through
                             ;; the mirror's own pass hook
                             :report-pass (connections/pass-reporter
                                           engine-ref {:event "calendar"})
                             :surfaces (if only? [] surfaces)
                             :deploy-mode (deploy-mode)
                             ;; the render probe carries the read hooks
                             ;; (waymark-1pq): this is the boot prod
                             ;; actually runs since the fold, so the
                             ;; discovery enums must fold HERE — the
                             ;; standalone mealplan10 boot opting in
                             ;; alone left prod trial-and-409
                             :probe-reads true
                             ;; dev-only, and only when asked: production
                             ;; posture is refuse-on-drift
                             :auto-migrate (= "1" (System/getenv
                                                   "WAYMARK10_AUTO_MIGRATE"))
                             ;; the family IdP, when deployed says so
                             ;; (WAYMARK10_OIDC_*); absent env = the
                             ;; dev-header resolver, unchanged
                             :oidc (oidc/from-env)
                             ;; invited members only: see `membership`
                             :members membership
                             ;; an unclaimed engine's claim runs the
                             ;; seed for its owner: see `claim-seed`
                             :on-claim (claim-seed (System/getenv "WAYMARK10_SEED")
                                                   (System/getenv "WAYMARK10_SEED_PARAMS"))
                             ;; what handlers and guards may read of the
                             ;; wiring: the home_assistant feature token
                             ;; and the caller behind it (waymark-i89n.4),
                             ;; and the hashed disposition's salt
                             ;; (waymark-rci) — a real secret in
                             ;; production; absent = the dev constant
                             :services (assoc (services ha-src media-srcs)
                                              :field-hash-salt
                                              (System/getenv
                                               "WAYMARK10_FIELD_HASH_SALT")
                                              ;; the change row's doors
                                              ;; reach the bench with the
                                              ;; engine's OWN power
                                              ;; dispatcher, over the
                                              ;; engine-ref because the
                                              ;; services map is built
                                              ;; before the engine is
                                              ;; (waymark-fp62.6.3.2,
                                              ;; spec-mcp-servers R-7):
                                              ;; bench__<tool> resolves by
                                              ;; its prefix to the
                                              ;; mcp_server row named
                                              ;; bench and rides that
                                              ;; row's one client
                                              :bench-rpc
                                              (mcp-servers/rpc-of engine-ref))})
        ;; the in-process sources' late binding: delivered BEFORE
        ;; start! wakes the discovery runner
        _ (reset! engine-ref eng)
        _ (when quiet? (quiet/would! "the boot rows, the seeds and the elected passes"))
        _ (when-not quiet? (ensure-capabilities! eng))
        ;; one runner_provider row per provider, its cap empty
        _ (when-not quiet? (runner-links/ensure-providers! eng))
        ;; the schedule's and model's own link copies, once every one is pooled
        _ (when-not quiet? (runner-links/drop-copied-links! eng))
        ;; the factory roles, manager and contributor, once each
        _ (when-not quiet? (roles/ensure-factory-roles! eng))
        ;; the role whose holder walks the team doors, once
        _ (when-not quiet? (teams/ensure-team-roles! eng))
        ;; domain `factory`, once: every seat that names no domain is in it
        _ (when-not quiet? (domains/ensure-factory! eng))
        ;; the bridge of Gate's deprecation, and none of it on a demo
        ;; engine — see `gate-row-on-boot!`
        _ (when-not quiet? (gate-row-on-boot! eng
                             (System/getenv "WORKQUEUE10_GATE_URL")
                             (System/getenv "WAYMARK10_SEED")))
        ;; the one vocabulary (waymark-fp62.10.4), run AFTER the rows
        ;; are seeded because it is the rows it reads: a dotted token
        ;; a server's powers name is real because that row says so, so
        ;; the registry rows Gate used to stand behind are a second
        ;; copy of one word. Retired here, once, through the
        ;; capability kind's own door — and a pass over a deployment
        ;; already swept writes nothing
        _ (when-not quiet? (mcp-servers/sweep-capabilities! eng))
        ;; the factory's old `landed_at` (ticket 2d216859), cleared
        ;; once: a boot over rows already cleared writes nothing
        _ (when (and (factory-on?) (not quiet?))
            (forge/clear-landed-at! eng))
        ;; the breaker panel's inventory is the household's authorities
        _ (when-not (or only? quiet?)
            (connections/ensure-connections! eng (connection-descriptors)))
        ;; the demo seed, after every other boot row and before the
        ;; server listens: a refusal throws here, so a half-seeded
        ;; engine is never served
        _ (when-not quiet?
            (seed-on-boot! eng
                           (System/getenv "WAYMARK10_SEED")
                           (when (factory-on?) "1")
                           (System/getenv "WAYMARK_WALL_URL")))
        ;; the org's seed, after the demo seed's place: the same rule
        _ (when-not quiet? (org-on-boot! eng org))
        ;; and each live org's, after it
        _ (when-not quiet? (live-orgs-on-boot! eng (:orgs admitted)))
        ;; the factory's GitHub source, or nil (see the mirror below)
        factory-src (when-not quiet? (factory-source eng))
        ;; whether a pull request's merge is in a commit, so a change
        ;; plan reads live only once this engine's boot holds it
        ;; (ticket 3032c0a8)
        covers? (when (and factory-src (satisfies? forge/ForgeDeploy factory-src))
                  (fn [repo number sha]
                    (forge/forge-covers? factory-src repo number sha)))
        ;; a going_live org_plan whose domain the boot just loaded,
        ;; with its mayor's seat, reads live (ticket 25c1520b, M2e-4)
        _ (when (and (factory-on?) (not quiet?))
            (org-live/mark-live-plans! eng {:covers? covers?}))
        port (or (some-> (System/getenv "WORKQUEUE10_PORT") parse-long) 8014)
        ;; the reconsent door composes OUTSIDE oidc-rp's wrap — comp
        ;; applies rightmost first, so the door's routes answer before
        ;; the require-auth gate can judge them (the door carries its
        ;; own session check and 401)
        server (engine/start! eng port
                              {:wrap-handler
                               (comp (reconsent/wrap eng)
                                     (oidc-rp/wrap-handler eng))})
        ;; the inbox queue, filling with no tokens (spec-seat § 13.8):
        ;; one Gate listing per beat, one row per new message id. The
        ;; mirror discovery daemon cannot carry it — :inbox_item is a
        ;; native kind with a decision tree, not a mirror — so the
        ;; pass rides the same shape one level down: a daemon thread
        ;; under an ELECTED role, so one process per database lists
        ;; the household's inbox however many serve it
        inbox-pass (when-some [src (when-not (or only? quiet?) (inbox-source eng))]
                     (store/elect-role!
                      storage :workqueue10-inbox
                      {:retry-ms 5000
                       :start-fn #(inbox/start-passes!
                                   src {:every-seconds (inbox-every-seconds)})
                       :stop-fn inbox/stop-passes!}))
        ;; the factory mirror (waymark-fp62.6.4), on exactly that
        ;; shape one kind over: the day job's pull requests and red
        ;; check runs, read from GitHub every five minutes under an
        ;; ELECTED role, so one process per database spends the token
        ;; however many serve it. Nothing starts without FACTORY10=1
        ;; and a token — see `factory-source`.
        ;; …and the pull_request Mirror (ticket d2ceedc9) on the same
        ;; source: its pull spends this source's forge-pull, never a
        ;; second GitHub client
        _ (when factory-src (pull-request/connect! eng factory-src))
        factory-pass (when-some [src factory-src]
                       (store/elect-role!
                        storage :factory10-github
                        {:retry-ms 5000
                         :start-fn #(forge/start-passes!
                                     {:source src :engine eng}
                                     {:every-seconds
                                      (factory-every-seconds)})
                         :stop-fn forge/stop-passes!}))
        ;; …and the watch over its stamp (ticket b53f78ac), under NO
        ;; election: the mirror's own thread cannot say it stopped,
        ;; and neither can a process that never won the role
        factory-watch (when factory-pass
                        (forge/start-watch!
                         eng {:every-seconds (factory-every-seconds)}))
        ;; …and a clone's findings (ticket 90e16278): a clone behind a
        ;; wall has no GitHub source, so its plans read their findings
        ;; through the bench row, which the wall answers from the seed's
        ;; `:rehearsal :effects`
        walled-findings-pass
        (when (and (factory-on?) (not quiet?) (nil? factory-src)
                   (some-> (System/getenv "WAYMARK_WALL_URL") str not-empty))
          (store/elect-role!
           storage :factory10-walled-findings
           {:retry-ms 5000
            :start-fn #(forge/start-walled-findings!
                        {:engine eng :rpc (mcp-servers/rpc-of engine-ref)}
                        {:every-seconds (factory-every-seconds)})
            :stop-fn forge/stop-passes!}))
        ;; …and the bench's enrolment retry (waymark-fp62.6.3.8), on
        ;; the same shape and behind FACTORY10=1 ALONE: a house with a
        ;; bench and no GitHub token still owes its policy rows an
        ;; enrolment. It is ELECTED for the discover sweep's reason —
        ;; two engines offering the same row to the rig would stamp it
        ;; twice — and the pass itself is factory10's, because
        ;; server/mcp_servers is core and core reads no module's kinds.
        factory-enrol-pass
        (when (and (factory-on?) (not quiet?))
          (store/elect-role!
           storage :factory10-enroll
           {:retry-ms 5000
            :start-fn #(bench/start-enrol-sweeper! eng {})
            :stop-fn bench/stop-enrol-sweeper!}))
        ;; …and org-live's two passes, which the boot ran above, again
        ;; every five minutes (ticket 59d1cfa0): a hire the owner refuses
        ;; retires on the next tick, not at the next deploy. ELECTED, so
        ;; one process per database takes the plans' doors
        org-live-pass
        (when (and (factory-on?) (not quiet?))
          (store/elect-role!
           storage :factory10-org-live
           {:retry-ms 5000
            :start-fn #(org-live/start-passes! eng {:covers? covers?})
            :stop-fn org-live/stop-passes!}))]
    (reset! dev {:engine eng :server server :storage storage
                 :inbox-pass inbox-pass :factory-pass factory-pass
                 :factory-watch factory-watch
                 :walled-findings-pass walled-findings-pass
                 :factory-enrol-pass factory-enrol-pass
                 :org-live-pass org-live-pass})
    (println (str "workqueue10: http://localhost:" port
                  "/api/.well-known/waymark"))
    eng))

(defn stop! []
  (when-some [{:keys [engine server storage inbox-pass factory-pass
                      factory-watch factory-enrol-pass org-live-pass
                      walled-findings-pass]} @dev]
    (when inbox-pass (store/release-role! storage inbox-pass))
    (when factory-pass (store/release-role! storage factory-pass))
    (when walled-findings-pass (store/release-role! storage walled-findings-pass))
    (when factory-watch (forge/stop-passes! factory-watch))
    (when factory-enrol-pass (store/release-role! storage factory-enrol-pass))
    (when org-live-pass (store/release-role! storage org-live-pass))
    (engine/stop! engine server)
    (pg/close! storage)
    (reset! dev nil)))

;; ── the trial house's key, from inside (the factory seed's `trial`) ──

(def mint-key-actor
  "Who the admin command's offer is made by: an agent acting for the
  seat's owner, so offer_key's `a-person` admits it as it admits the
  owner's connector, and the seat's log says the admin command minted
  the key."
  "admin:mint-mayor-key")

(defn mint-trial-key!
  "Offer the seeded `mayor` seat a fresh key, as its `offer_key` door
  takes one, and answer it: the factory seed's `trial` house's way in
  with nobody present. Refuses unless the factory seed's marker records
  a load the boot gave `trial`, so an ordinary house's mayor is keyed
  by its person alone."
  [eng]
  (when-not (seed/trial-marked? eng "factory")
    (throw (ex-info "The key is refused: this engine's factory seed was not loaded with `trial`, and only a trial house's mayor key is minted from inside its container."
                    {:waymark10/mint-refused true})))
  (let [st (:storage eng)
        seat (first (store/with-tx st
                      (fn [tx] (store/query-rows st tx :seat {:name "mayor"} {:limit 1}))))
        owner (some-> (get-in seat [:data :owner]) str not-empty)]
    (when-not (and seat owner)
      (throw (ex-info "The key is refused: this engine holds no seeded `mayor` seat with an owner."
                      {:waymark10/mint-refused true})))
    (let [k (seat-keys/mint)]
      (inv/invoke! eng :seat (str (:id seat)) :offer_key {:key k}
                   {:principal (assoc (t/principal {:id mint-key-actor :type :agent
                                                    :display "The admin command mint-mayor-key"})
                                      :acts-for owner)})
      k)))

(defn mint-mayor-key!
  "The admin entry point `-m workqueue10.main mint-mayor-key`, run
  inside the image beside the serving engine: boots the factory-only
  engine on WORKQUEUE10_DSN, as `scrape!` boots one, minus the server,
  and prints the one-time key `mint-trial-key!` answers."
  [& _]
  (when-not (factory-only?)
    (throw (ex-info "The key is refused: the trial house is a factory-only engine (FACTORY10_ONLY=1)."
                    {:waymark10/mint-refused true})))
  (let [storage (pg/storage (dsn))]
    (try
      (let [eng (engine/engine {:storage storage
                                :resources (live-resources (factory-only-resources))
                                :deploy-mode (deploy-mode)
                                :services {:field-hash-salt
                                           (System/getenv "WAYMARK10_FIELD_HASH_SALT")}})]
        (println (mint-trial-key! eng)))
      (finally
        (pg/close! storage)
        (shutdown-agents)))))

(defn print-onboarding-trial!
  "The admin entry point `-m workqueue10.main onboarding-trial [owner]`,
  run inside a clone seeded `onboarding-trial` beside its engine: boots
  the factory-only engine on WORKQUEUE10_DSN, as `mint-mayor-key!`
  does, and prints the trial's count as JSON (ticket b5518453). The
  owner is the boot's `owner` param unless one is named."
  [& [owner]]
  (let [storage (pg/storage (dsn))]
    (try
      (let [eng (engine/engine {:storage storage
                                :resources (live-resources (factory-only-resources))
                                :deploy-mode (deploy-mode)
                                :services {:field-hash-salt
                                           (System/getenv "WAYMARK10_FIELD_HASH_SALT")}})]
        (println (json/write-value-as-string
                  (onboarding-trial/count-of eng (or owner (onboarding-trial/owner-of))))))
      (finally
        (pg/close! storage)
        (shutdown-agents)))))

(def ^:private drain-ms
  "How long a SIGTERM waits for in-flight requests before the process
  stops (WORKQUEUE10_DRAIN_MS). The job's kill_timeout is the real
  ceiling: past it the scheduler kills the process whatever is left."
  (or (some-> (System/getenv "WORKQUEUE10_DRAIN_MS") parse-long) 20000))

(defn -main [& args]
  ;; `mint-mayor-key` is the trial house's admin command: it prints a
  ;; key and exits, and serves nothing
  (when (= "mint-mayor-key" (first args))
    (mint-mayor-key!)
    (System/exit 0))
  ;; `onboarding-trial` prints a trial clone's count and exits
  (when (= "onboarding-trial" (first args))
    (apply print-onboarding-trial! (rest args))
    (System/exit 0))
  ;; a boot refusal (the seed's, schema drift) throws out of here
  ;; uncaught, and that ends the image non-zero: the Dockerfile's
  ;; `clojure -M:dev` is clojure.main, whose `main` catches the
  ;; Throwable, prints the sentence and calls (System/exit 1) — an exit,
  ;; so a live non-daemon thread does not keep the process up
  (start!)
  ;; SIGTERM drains: the server stops taking connections and lets the
  ;; calls already in flight answer, then everything else stops. Until
  ;; this hook a deploy's stop cut every in-flight tool call off.
  (.addShutdownHook (Runtime/getRuntime)
                    (Thread. ^Runnable
                     (fn []
                       (when-some [server (:server @dev)]
                         (engine/drain! server drain-ms))
                       (stop!))))
  ;; WAYMARK10_WATCH=1 (make dev-queue): reload-on-save — changed
  ;; sources under src/ load-file, then stop!/start!
  (when (= "1" (System/getenv "WAYMARK10_WATCH"))
    ((requiring-resolve 'waymark10.dev/watch!)
     {:restart! (fn [] (stop!) (start!))}))
  @(promise))

;; ── the migrate CLI (make migrate-queue) ────────────────────────────

(defn print-plan!
  "Print the migration plan — `lines`, each step already described —
  to stdout AND stderr between `=== plan begin ===` and
  `=== plan end ===`, so either stream the dispatcher captures carries
  it, and flush both. Answers the exit code the deploy gate judges by:
  0 on an empty plan, 1 while steps wait."
  [lines]
  (let [block (str "=== plan begin ===\n"
                   (if (empty? lines)
                     "workqueue10: storage matches the declarations — empty plan.\n"
                     (apply str
                            (str "workqueue10: " (count lines) " migration step(s):\n")
                            (map #(str "  " % "\n") lines)))
                   "=== plan end ===\n")]
    (doseq [^java.io.Writer w [*out* *err*]]
      (.write w block)
      (.flush w))
    (if (empty? lines) 0 1)))

(defn linger-seconds
  "How long a dry run waits after printing its plan, from `env`'s
  MIGRATE_LINGER_SECONDS (default 15): the dispatched allocation must
  outlive the dispatcher's poll, or the plan dies unread with it."
  [env]
  (or (when-some [s (get env "MIGRATE_LINGER_SECONDS")]
        (try (max 0 (Long/parseLong (.trim ^String s)))
             (catch NumberFormatException _ nil)))
      15))

(defn migrate!
  "Print the schema plan for this app's full registry, the orgs `start!`
  serves included (`declared`: WAYMARK10_ORG, WAYMARK10_ORGS_DIR), against
  WORKQUEUE10_DSN; APPLY=1 executes it, DESTRUCTIVE=1 additionally
  the state-rename UPDATEs (otherwise destructive steps are skipped
  and said so). Exits 0 on an empty plan or a fully applied one, 1
  while steps remain — scriptable as a deploy gate. A dry run lingers
  MIGRATE_LINGER_SECONDS after printing so a dispatcher reads the plan."
  [& _]
  (let [storage (pg/storage (dsn))]
    (try
      (let [;; the kinds start! boots with, orgs included: a plan that
            ;; skipped them answered empty while the boot found drift
            ;; (ticket b56bbf8e)
            kinds (planned-kinds (if (factory-only?)
                                   (factory-only-resources)
                                   (resources (sources)
                                              (media-sources)
                                              (thread-sources)
                                              (calendar-adapter)
                                              nil))
                                 (org-boot/org-name (System/getenv "WAYMARK10_ORG"))
                                 (System/getenv "WAYMARK10_ORGS_DIR")
                                 (fold-live-orgs?))
            steps (migrate/plan storage kinds)
            code  (print-plan! (map migrate/describe steps))
            ;; machine-readable: dispatch-migrate.sh routes the deploy on it
            class-line (str "plan-class: "
                            (if (empty? steps) "empty" (name (migrate/plan-class steps)))
                            "\n")]
        (doseq [^java.io.Writer w [*out* *err*]]
          (.write w class-line)
          (.flush w))
        (if (= "1" (System/getenv "APPLY"))
          (when (seq steps)
            (let [destructive? (= "1" (System/getenv "DESTRUCTIVE"))
                  {:keys [applied skipped]}
                  (migrate/apply! storage steps {:destructive? destructive?})]
              (println (str "applied " (count applied) " step(s)."))
              (when (seq skipped)
                (println (str "SKIPPED " (count skipped)
                              " destructive step(s) — re-run with DESTRUCTIVE=1:"))
                (doseq [s skipped] (println " " (migrate/describe s)))
                (System/exit 1))))
          (do (when (seq steps)
                (println "dry run — APPLY=1 executes (DESTRUCTIVE=1 includes state renames)."))
              (flush)
              (.flush *err*)
              (let [secs (linger-seconds (System/getenv))]
                (when (pos? secs) (Thread/sleep (* 1000 secs))))
              (when (= 1 code) (System/exit 1)))))
      (finally
        (pg/close! storage)
        (shutdown-agents)))))

;; ── the scrape CLI (the :scrape alias) ──────────────────────────────

(defn scrape!
  "One pass of the stale-price scraper (mealplan10.scraper) over THIS
  engine — the consumer product.clj promised, run as a job. Boots
  exactly as start! does, minus the server and the runtime; no
  :auto-migrate, so a drifted schema REFUSES the pass and names the
  plan (production posture — migrate! is the fix). The loop drives
  the engine's own ring handler in-process (the engine-transport
  precedent), fetches with the real HTTP client, and prints the
  honest report. SCRAPE_LIMIT / SCRAPE_DELAY_MS override politeness
  (default 40 fetches, 3000 ms apart)."
  [& _]
  (let [storage (pg/storage (dsn))]
    (try
      (let [eng (mirror/with-push
                 (engine/engine {:storage storage
                                 :resources (live-resources
                                             (resources (sources)
                                                        (media-sources)
                                                        (thread-sources)
                                                        (calendar-adapter)
                                                        nil))
                                 :surfaces surfaces
                                 :deploy-mode (deploy-mode)
                                 :oidc (oidc/from-env)
                                 :services {:field-hash-salt
                                            (System/getenv
                                             "WAYMARK10_FIELD_HASH_SALT")}}))
            _ (reset! engine-ref eng)
        _ (ensure-capabilities! eng)
            io (scraper/handler-io {:handler (engine/handler eng)
                                    :principal "scraper"})]
        (scraper/run! {:find (:find io)
                       :invoke (:invoke io)
                       :fetch scraper/fetch
                       :limit (some-> (System/getenv "SCRAPE_LIMIT")
                                      parse-long)
                       :delay-ms (some-> (System/getenv "SCRAPE_DELAY_MS")
                                         parse-long)}))
      (finally
        (pg/close! storage)
        (shutdown-agents)))))
