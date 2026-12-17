(ns waymark10.server.engine
  "Wiring: resources + storage → ring handler; http-kit lifecycle.
  The engine holds the registry in an atom — the definitions boot and
  the law lifecycle swap slots into it, and every invocation/request
  reads a fresh snapshot through inv/resources — plus the :render-fn
  seam: invoke's idempotency store keeps the rendered envelope, so a
  replayed key answers with the first execution's exact bytes.

  Boot order (phase 5): assemble the registry with the definition
  resource enrolled beside the application kinds, ensure every
  kind's storage, then boot-revise! — definition rows exist before
  anything anchors to them. opts gain :deploy-mode (:promote, the
  default single-breath revise, or :propose — a data-law diff holds
  at proposed while the overlay serves the current law).

  Phase 6: the engine carries the :maintain hook (the derivation
  maintainer rides invoke's after-write! seam on every engine), and
  start!/stop! own the running surfaces, which live in the engine's
  :runtime atom — so an engine that never starts (a test handler)
  pays nothing and its SSE routes answer 503.

  THE RUNNING SURFACES ARE NO LONGER ENUMERATED HERE. This docstring
  used to list them in prose while start! listed them again in a map
  literal and stop! a third time in a teardown; three enumerations
  drift, and the prose one drifted first. They are now the `:hooks`
  column of waymark10.modules/inventory — one entry per surface,
  saying which module owns it, what it starts after, whether it is an
  elected singleton, and how it stops — walked by
  waymark10.server.runtime (waymark-db9.4). Read the table.

  What stays here is the OPTS, because they are the engine's and
  every hook reads them off it: :sweep-interval-ms (clock sweep,
  default 30s), :events-poll-ms (dispatcher backstop, 2s),
  :sse-heartbeat-ms (15s), :maintainer-fan-out (200),
  :presence-heartbeat-ms (15s — paces the registry's heartbeats and
  TTL), :curtain-ttl-ms (2s — the honest bound on a stale verdict
  when the invalidation wire is lost), :webhook-attempts (3),
  :webhook-backoff-ms (250), :webhook-timeout-ms (10s),
  :webhooks-poll-ms (deliverer backstop, 2s), :jobs-poll-ms (worker
  cadence, 1s), :jobs-batch-size (progress granularity, 10),
  :orphan-sweep-ms (30s), :purge-sweep-ms (60s), :retention-sweep-ms
  (the :keep sweep, 1h), :role-retry-ms (the
  election's contention/liveness cadence, 5s) and
  :law-refresh-debounce-ms (the refresh burst collapse, 1s).

  Phase 9a: every engine enrolls the identity-and-access kinds beside
  the definition — member, role, grant, attachment — so well-known
  lists them and the law lifecycle governs them like any kind. opts
  gain :oidc (the relying-party config, validated at boot; absent =
  dev-header auth unchanged), :attachment-dir (default
  target/attachments) and :attachment-max-bytes (default 10 MiB).

  Phase 9b: the engine also enrolls :subscription (webhooks) and :job
  (deferred bulk), assembles declared :surfaces against the registry,
  and carries the collab rooms atom. opts gain :surfaces (surface
  declarations)."
  (:require [clojure.string :as str]
            [org.httpkit.server :as http]
            [waymark10.checks-assembly :as checks-assembly]
            [waymark10.modules :as modules]
            [waymark10.server.quiet :as quiet]
            [waymark10.money :as money]
            [waymark10.registry :as registry]
            [waymark10.server.at-rest :as at-rest]
            [waymark10.server.belief :as server-belief]
            [waymark10.server.claim :as claim]
            [waymark10.server.definitions :as defs]
            [waymark10.server.invoke :as inv]
            [waymark10.server.maintainer :as maintainer]
            [waymark10.server.members.first-owners :as first-owners]
            [waymark10.server.modules-off :as modules-off]
            [waymark10.server.oidc :as oidc]
            [waymark10.server.peering.gone :as gone]
            [waymark10.server.peering.refs]
            [waymark10.server.peering.stored]
            [waymark10.server.render :as render]
            [waymark10.server.router :as router]
            [waymark10.server.runtime :as runtime]
            [waymark10.server.scheduled :as scheduled]
            [waymark10.server.seats :as seats]
            [waymark10.server.store :as store]
            [waymark10.server.store.migrate :as migrate]
            [waymark10.server.store.postgres :as pg]
            [waymark10.server.surface :as surface]
            [waymark10.server.work-calendar :as work-calendar]
            [waymark10.server.worksheet :as worksheet]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn full-registry
  "The application's resources plus every kind the engine itself
  enrolls — the one list, shared with the declaration-time check and
  the migrate CLI so a plan covers exactly the kinds a boot would
  serve.

  The list is no longer a literal here: it is
  waymark10.modules/inventory, a plain readable table saying which
  module owns each kind and whether the engine enrols it always, only
  when some application kind asks for it (the worksheet's rule), or
  never — the app naming the rdef in its own resources vector. Pass
  `modules` to assemble a named subset; nil, the spelling every
  caller uses today, means the whole table."
  ([resources] (full-registry resources nil))
  ([resources modules] (full-registry resources modules #{}))
  ([resources modules off]
   ;; `off`: the kinds the :modules-off setting switched off at boot
   ;; (waymark10.server.modules-off), left out of the registry whole
   (registry/registry (into []
                            (remove #(contains? off (:kind %)))
                            (into (vec resources)
                                  (modules/enrolled resources modules))))))

(defn- migrate-gate!
  "The boot's schema gate (migrate): plan the drift; a non-empty plan
  refuses to serve — the production posture — unless :auto-migrate,
  which applies the NON-destructive steps. State renames are never
  auto-applied: a destructive remainder refuses the boot too, naming
  the explicit opt-in (the migrate CLI's DESTRUCTIVE=1). The
  state-token check runs after either way: rows in state tokens no
  declaration names or maps refuse the boot with the fix named
  (waymark9's check_state_tokens)."
  [storage reg opts]
  ;; a storage with no SQL schema to snapshot (the in-memory twin)
  ;; cannot drift — the gate is vacuous there, and the planner's
  ;; Postgres reads would crash it (store/migratable?)
  (when (store/migratable? storage)
    (let [rdefs (vals (:kinds reg))
          steps (migrate/plan storage rdefs)
          refuse (fn [steps remedy]
                   (throw (t/definition-error
                           (str "storage drift: " (count steps)
                                " migration step(s) pending — " remedy "\n"
                                (str/join "\n" (map migrate/describe steps)))
                           {:check :migrate :steps (vec steps)})))]
      (when (seq steps)
        (if (:auto-migrate opts)
          (let [{:keys [skipped]}
                (migrate/apply! storage steps {:destructive? false})]
            (when (seq skipped)
              (refuse skipped
                      (str "these rewrite state tokens, which :auto-migrate "
                           "never does; apply them deliberately "
                           "(make migrate10 APPLY=1 DESTRUCTIVE=1)"))))
          (refuse steps
                  "apply the plan (make migrate10 APPLY=1) or boot with :auto-migrate")))
      (migrate/assert-known-states! storage rdefs))))

(defn peering
  "The peer limits (docs/spec-peering.md R-10.7) peers.clj's guards read
  through the ctx: {:per-member n :engine-limit n}. Each is the
  :peering option's, else WAYMARK10_PEERING_PER_MEMBER and
  WAYMARK10_PEERING_ENGINE_LIMIT — `peering.per_member` and
  `peering.engine_limit` as the refusals name them — read once at
  boot. A value that is not a whole number refuses the boot. `env` is
  any (fn [name] value); tests pass a map."
  ([opts] (peering opts #(System/getenv ^String %)))
  ([opts env]
   (let [read (fn [var]
                (when-some [v (some-> (env var) str/trim not-empty)]
                  (let [n (parse-long v)]
                    (if (nat-int? n)
                      n
                      (throw (ex-info (str var " is not a whole number: " v)
                                      {:var var :value v}))))))
         from-env (cond-> {}
                    (some? (read "WAYMARK10_PEERING_PER_MEMBER"))
                    (assoc :per-member (read "WAYMARK10_PEERING_PER_MEMBER"))
                    (some? (read "WAYMARK10_PEERING_ENGINE_LIMIT"))
                    (assoc :engine-limit (read "WAYMARK10_PEERING_ENGINE_LIMIT")))]
     (not-empty (merge from-env (:peering opts))))))

(defn engine
  "The booted engine. render-fn runs inside the invoke transaction,
  so it stays pure: no storage reads, and the probe runs for the
  ANONYMOUS principal (threading the acting principal through
  finish! remains a recorded punt) — principal-sensitive guards may
  render differently in a replay than they did live.

  :probe-reads true (opt-in, never a default: dev's why-not premise
  and every envelope pin rest on the pure probe) hands the ROUTER's
  render path the enforcement :read/:find hooks
  (invoke/render-hooks), so cross-resource acceptance sets enumerate
  as picker enums on GET envelopes and cross-row guards tell their
  real verdict. The invoke-transaction render-fn above stays hookless
  either way — recorded punt: an action response's envelope still
  advertises optimistically; the follow-up GET tells the folded
  truth.

  :modules names the inventory's subset this engine assembles
  (waymark10.modules); absent — every caller today — means the whole
  table, and the engine serves exactly the kinds and the routes it
  always has. Core is never droppable. The selection rides ON the
  engine, because it governs two seams now: the kinds `full-registry`
  enrols above, and the routes `handler` mounts below — an engine
  assembled without :seasons has no /api/-/seasons to answer with.
  It governs the THIRD seam too, since db9.4: the running surfaces
  start! walks are the selection's `:hooks`, so an engine assembled
  without :realtime runs no curtain and no presence registry.

  Migrate (the schema gate): after every kind's storage is ensured,
  the boot plans declared-vs-live drift and REFUSES to serve on a
  non-empty plan — unless opts carry :auto-migrate true (dev
  posture, passed explicitly; never a default), which applies the
  non-destructive steps in place. Rows in state tokens no declaration
  maps refuse the boot either way (waymark9's check_state_tokens)."
  [{:keys [storage resources services now-fn deploy-mode modules] :as opts}]
  (let [;; the :modules-off setting (waymark10.server.modules-off): a
        ;; named kind with no rows is left out of the registry; one
        ;; with rows stays on, and the boot says so
        named-off (modules-off/setting opts #(System/getenv ^String %))
        off (if (seq named-off)
              (modules-off/off! storage (full-registry resources modules) named-off)
              #{})
        reg (full-registry resources modules off)
        ;; a clone (docs/spec-demo-clones.md): the :clone? option, else
        ;; WAYMARK10_CLONE=1, read once at boot and never a name
        ;; prefix. It rides :services as the "clone" feature, so a
        ;; guard reads it the way it reads any feature
        ;; (:services.features) — the seat's acts_as_cast is the first.
        cloned (if (contains? opts :clone?)
                 (true? (:clone? opts))
                 (= "1" (System/getenv "WAYMARK10_CLONE")))
        eng (merge (select-keys opts [:sweep-interval-ms :events-poll-ms
                                      :sse-heartbeat-ms :maintainer-fan-out
                                      :suppress-mirror-refresh :probe-reads
                                      :attachment-dir :attachment-max-bytes
                                      :webhook-attempts :webhook-backoff-ms
                                      :webhook-timeout-ms :webhooks-poll-ms
                                      :jobs-poll-ms :jobs-batch-size
                                      :orphan-sweep-ms :purge-sweep-ms
                                      :retention-sweep-ms
                                      :role-retry-ms :law-refresh-debounce-ms
                                      :report-pass
                                      :members :collab-heartbeat-ms
                                      :presence-heartbeat-ms
                                      :collab-ticket-ttl-ms
                                      :intents-heartbeat-ms
                                      :intent-ttl-ms :intent-ask-ttl-ms
                                      :curtain-ttl-ms
                                      ;; the belief layer's evidence table
                                      ;; (waymark-2m2): a map over
                                      ;; belief/default-evidence-lr, read
                                      ;; by the posterior fold. It rode
                                      ;; the feed's recipe until the feed
                                      ;; was retired (2026-09).
                                      :evidence-lr
                                      ;; the schedule's fire seam
                                      ;; (spec-seat.md R-12.18): the one
                                      ;; adapter that starts a linked
                                      ;; Routine's run, handed in by
                                      ;; value so no suite touches the
                                      ;; network. `:wake-tick-ms` is the
                                      ;; damper's own tick, so a suite
                                      ;; can drive the wake sweep
                                      ;; without waiting thirty seconds.
                                      :fire-adapter :wake-tick-ms
                                      ;; quiet mode, said by the embedding
                                      ;; rather than the environment
                                      ;; (server/quiet)
                                      :quiet?])
                   (when-some [o (:oidc opts)] {:oidc (oidc/config o)})
                   {:storage storage
                    ;; the house's :rounding (docs/spec-ledger-money.md
                    ;; §2): how (round m) breaks a half — :half-even
                    ;; unless the house says :half-up; another word
                    ;; refuses the boot
                    :rounding (or (money/rounding-mode (:rounding opts))
                                  (throw (t/definition-error
                                          (str ":rounding is :half-even or :half-up; got "
                                               (pr-str (:rounding opts)))
                                          {:check :rounding})))
                    ;; the house's accounts (docs/spec-ledger-money.md
                    ;; §3): money no product or order owns, addressed
                    ;; [:house name], the :house-accounts option merged
                    ;; with each org's in-domain ones; a malformed one,
                    ;; one name in two units, or a :posts naming one
                    ;; nothing declares refuses the boot
                    :house-accounts (let [ha (checks-assembly/house-accounts
                                              reg (or (:house-accounts opts) {}))]
                                      (checks-assembly/check-house-addresses reg ha)
                                      ;; …and a :reconciles side reading one is
                                      ;; judged here, the first place the house's
                                      ;; units are known (step 9d)
                                      (checks-assembly/check-reconciles-units reg ha)
                                      ha)
                    ;; the engine's own name: the :name option, else
                    ;; WAYMARK_ENGINE_NAME, else "waymark". The
                    ;; well-known document answers it and a walk's
                    ;; export header carries it (spec-guided-follow
                    ;; § 4), so a demo engine's walk says it is one.
                    :name (or (not-empty (some-> (:name opts) str))
                              (not-empty (System/getenv "WAYMARK_ENGINE_NAME"))
                              "waymark")
                    ;; the solo owner (self-host, no IdP): the :solo-owner
                    ;; option, else WAYMARK10_SOLO_OWNER, and never beside
                    ;; :oidc. Set, the dev headers resolve only for this
                    ;; principal and its delegates (router/solo-admits),
                    ;; it is born manager and recovery-admin
                    ;; (members/provision!), and start! binds loopback.
                    ;; …else the `owner` a claim kept in the keys
                    ;; volume (docs/spec-first-run.md R-4.6)
                    :solo-owner (when-not (:oidc opts)
                                  (or (not-empty (some-> (:solo-owner opts) str))
                                      (not-empty (System/getenv "WAYMARK10_SOLO_OWNER"))
                                      (claim/read-owner
                                       (claim/keys-dir opts #(System/getenv ^String %)))))
                    ;; the MCP Apps settings of an engine with no
                    ;; :oidc (docs/spec-mcp-apps.md section 1): the
                    ;; :mcp-apps option, else oidc/apps-from-env. A
                    ;; dev-header delegate is an app session by them
                    ;; without the engine turning on token checks;
                    ;; beside :oidc, its own four keys say it
                    :mcp-apps (when-not (:oidc opts)
                                (or (not-empty (:mcp-apps opts))
                                    (oidc/apps-from-env)))
                    ;; when this engine ends: the :expires-at option, else
                    ;; WAYMARK_ENGINE_EXPIRES_AT, read once at boot. Only
                    ;; a demo clone carries one (docs/spec-demo-clones.md
                    ;; § 3); the well-known document answers it beside
                    ;; the name and the UI warns on it. A value that is
                    ;; not an instant refuses the boot: a clone that
                    ;; ends unannounced takes a walk with it.
                    :expires-at (when-some [at (or (not-empty (some-> (:expires-at opts) str))
                                                   (not-empty (System/getenv "WAYMARK_ENGINE_EXPIRES_AT")))]
                                  (try (java.time.Instant/parse at)
                                       (catch java.time.format.DateTimeParseException _
                                         (throw (ex-info (str "WAYMARK_ENGINE_EXPIRES_AT is not an instant: " at)
                                                         {:expires-at at})))))
                    ;; the peer limits: the :peering option, else the
                    ;; operator's settings (see `peering`)
                    :peering (peering opts)
                    :registry (atom reg)
                    ;; the assembled selection, kept because the
                    ;; router seam asks for it again at handler time
                    ;; (nil = the whole inventory, every caller today)
                    :modules modules
                    ;; the kinds the :modules-off setting switched off
                    ;; (empty unless it named a kind with no rows)
                    :modules-off off
                    ;; what that selection lends core kinds' envelopes
                    ;; (seams/Linking) — render asks these per row
                    :link-doors (modules/link-doors modules)
                    :clone? cloned
                    :services (cond-> services
                                cloned (update :features (fnil conj []) "clone")
                                ;; each off kind's name to the sentence
                                ;; scope-names-real-kinds refuses it with
                                (seq off) (assoc :modules-off
                                                 (into {} (map (fn [k] [(name k) (str " " (modules-off/sentence k))]))
                                                       off))
                                ;; the delegate clients a seat's held_for may
                                ;; name as `connector:<client>` (R-5.7), so
                                ;; held-for-active-models refuses a typo
                                (:oidc opts)
                                (assoc :connector-clients
                                       (vec (distinct
                                             (concat (keys (:delegate-clients (:oidc opts)))
                                                     (map :id (:connector-clients (:oidc opts)))))))
                                ;; and the ones whose delegate may ask
                                ;; for the mayor seat (model-may-sit,
                                ;; ticket efccef57)
                                (:oidc opts)
                                (assoc :mayor-clients (oidc/mayor-clients (:oidc opts))))
                    :now-fn (or now-fn (fn [] (java.time.Instant/now)))
                    :deploy-mode (or deploy-mode :promote)
                    :lifecycle defs/lifecycle
                    ;; the worksheet pass composes over the derivation
                    ;; maintainer — the engine's own kind, so the boot
                    ;; wires it (an app-level with-push wraps outside)
                    ;;
                    ;; …and the belief refold rides the same seam
                    ;; (waymark-2ozr): a committed finding refreshes
                    ;; the beliefs its citations feed, because the
                    ;; nightly sweep is the CLOCK's pass and a new
                    ;; atom is not a clock. It answers nil for every
                    ;; kind but the finding and for every engine that
                    ;; serves no hypothesis, so the composition below
                    ;; keeps whatever the two passes above decided
                    ;; about the response's row.
                    :maintain (fn [engine kind action-name res]
                                (let [res' (worksheet/after-write!
                                            engine kind action-name
                                            (or (maintainer/after-write
                                                 engine kind action-name res)
                                                res))]
                                  (server-belief/after-write
                                   engine kind action-name res')
                                  ;; seat health 2: a sitting that
                                  ;; closed rolls its seat's `health`
                                  (seats/after-write
                                   engine kind action-name res')
                                  ;; a :recurs source keeps its next
                                  ;; occurrence armed (calendar step 8b)
                                  (scheduled/recurs-after-write!
                                   engine kind action-name res')
                                  ;; a retired peer, or a row that
                                  ;; dropped a ref, leaves the record
                                  ;; of refs gone (R-14.19)
                                  (gone/after-write
                                   engine kind action-name res')
                                  res'))
                    ;; the declared surfaces, validated where every
                    ;; kind is known (phase 9b)
                    :surfaces (surface/assemble reg (:surfaces opts))
                    ;; live collab's per-draft rooms (phase 9b)
                    :collab-rooms (atom {})
                    ;; the socket's one-time identity vouchers —
                    ;; ephemeral, never law (collab/mint-ticket!)
                    :collab-tickets (atom {})
                    ;; the MCP transport's sessions (spec-seat.md
                    ;; R-12.14): {<Mcp-Session-Id> {:created :touched
                    ;; :bound}}, where :bound is the seat a
                    ;; waymark_sit welded this session to. Never law.
                    ;; Over Postgres the atom only says this engine
                    ;; keeps sessions: they live in the table both
                    ;; allocations of a deploy share
                    ;; (waymark10.server.mcp-sessions), so a deploy
                    ;; drops none. Over the in-memory twin they live
                    ;; here and a restart drops them.
                    :mcp-sessions (atom {})
                    :runtime (atom nil)})
        eng (assoc eng :render-fn
                   ;; `reads` is the write's own ctx :read/:find, lent
                   ;; as the live answer lends render-hooks, so a
                   ;; :computed field reads what the write left
                   ;; (ticket 82589f6e); none, and a :reads? field
                   ;; renders nil
                   (fn render-fn
                     ([rdef row] (render-fn rdef row nil))
                     ([rdef row reads]
                      (wire/write-json
                       (render/envelope rdef row
                                        (cond-> {:principal t/anonymous
                                                 :now ((:now-fn eng))
                                                 :services (:services eng)
                                                 ;; the kind map, as the router's
                                                 ;; render-opts lend it: a :computed
                                                 ;; field's :rdef-of and a link's
                                                 ;; target plural read it (ticket
                                                 ;; 92ba2f71)
                                                 :resources (:kinds @(:registry eng))}
                                          reads (assoc :evidence-reads reads
                                                       :calendar (:calendar reads))))))))]
    (at-rest/warn-once!)
    ;; a quiet engine's database is a replica the live engine owns: on
    ;; a read-only storage ensure-kind! only learns each kind's table,
    ;; nothing is migrated, and the gate still plans, so a drifted
    ;; replica refuses the boot (server/quiet)
    (doseq [[_ rdef] (:kinds reg)]
      (store/ensure-kind! storage rdef))
    (migrate-gate! storage reg (cond-> opts (quiet/quiet? eng) (dissoc :auto-migrate)))
    (defs/boot-revise! eng)
    ;; the refs that read gone from a peer, as the store recorded them
    ;; (R-14.19): the text and the held cue stay through a restart
    (gone/load! eng)
    ;; no owner, no IdP, no member and a keys volume to keep the
    ;; owner in: the engine boots unclaimed (spec-first-run R-4.5)
    (claim/arm eng opts #(System/getenv ^String %))))

(defn clone?
  "Did this engine boot as a clone (:clone?, else WAYMARK10_CLONE=1)?"
  [eng]
  (true? (:clone? eng)))

(defn route-sets
  "The assembled modules' route sets, as `handler` hands them to the
  router. mcp/wire's `door` assembles with the same ones, so the MCP
  tools and the HTTP API reach the same routes (spec-peering R-5.9)."
  [eng]
  (modules/route-sets eng (:modules eng)))

(defn handler
  "The ring handler for an engine: core's routes plus the assembled
  modules'. THIS is where the two halves of the module table meet —
  the router knows no module by name and the modules know no router
  by name; this line hands one to the other."
  [eng]
  (if (:claim eng)
    ;; unclaimed: the claim page and the well-known door, 503 for the
    ;; rest, and this handler again once the owner is known
    (claim/handler eng handler)
    (router/handler eng (route-sets eng))))

(defn ensure-default-calendar!
  "[business-days-no-calendar] (docs/spec-calendar-time.md §3, §7), at
  boot: when a law reads the house's calendar — (today), business-days,
  working? or another calendar reader, or :today in a fact's :over —
  and the engine has no default work_calendar, make the house's default
  (Monday to Friday, the house zone, no holidays) and say so, naming the
  laws. A default the org's seed made is kept, and a second boot makes
  none. The finding never stops a boot: the check does not fail on it
  either."
  [eng]
  (when-some [readers (seq (checks-assembly/calendar-readers
                            {:kinds (inv/resources eng)}))]
    (when-some [calendar-of (:calendar (inv/render-hooks eng))]
      (when (nil? (calendar-of))
        (binding [*out* *err*]
          (try
            (inv/create! eng work-calendar/kind (work-calendar/house-default)
                         {:principal work-calendar/seed-actor})
            (println (str "[business-days-no-calendar] " (str/join ", " readers)
                          " read the house's calendar, and this engine had no default "
                          "work_calendar — made one, Monday to Friday in "
                          (work-calendar/house-zone) " with no holidays: restate it, "
                          "or add the house's holidays"))
            (catch Exception e
              (println (str "waymark10 work calendar: seed of the default failed — "
                            (ex-message e))))))))))

(defn start-runtime!
  "Start the engine's running surfaces into its :runtime atom, and
  return the {hook-key handle} map that landed there.

  There is no literal here any more. The surfaces are the `:hooks` of
  the modules this engine assembled (waymark10.modules/hooks reads the
  same `selected` the kinds and the routes read), and
  runtime/start-hooks! walks them in the order their `:after` implies,
  electing the ones that declared themselves singletons. Adding a
  running surface is a row in a table a reviewer can read; it is no
  longer an edit to this function and a second edit to stop!.

  Idempotent in the only way that matters: an engine with no :runtime
  atom — nothing builds one, but the shape allows it — starts
  nothing."
  [eng]
  (when-some [rt (:runtime eng)]
    ;; a quiet engine writes nothing, its seeds included (server/quiet)
    (when-not (quiet/quiet? eng)
      ;; a law that reads the house's calendar gets the default (calendar spec §3)
      (ensure-default-calendar! eng)
      ;; an IdP-backed engine born empty gets its named first owners
      ;; (WAYMARK10_FIRST_OWNERS, spec-first-run R-4.8)
      (first-owners/ensure! eng))
    (reset! rt (runtime/start-hooks! eng (modules/hooks (:modules eng) (:modules-off eng))))))

(defn stop-runtime!
  "Stop every surface start-runtime! started, in the reverse of the
  order it started them, and empty the :runtime atom. The hook seq is
  recomputed from the same table rather than remembered, so the two
  walks cannot disagree about what is running."
  [eng]
  (when-some [rt (:runtime eng)]
    (when-some [started @rt]
      (runtime/stop-hooks! eng (modules/hooks (:modules eng) (:modules-off eng)) started))
    (reset! rt nil))
  nil)

(defn bind-host
  "The interface start! serves on: the :host option, else
  WAYMARK10_HOST, else 127.0.0.1 for a solo engine (:solo-owner) —
  its dev headers are its only identity, so only this machine may
  present them — and nil otherwise, http-kit's own 0.0.0.0. `env` is
  any (fn [name] value); tests pass a map."
  ([eng opts] (bind-host eng opts #(System/getenv ^String %)))
  ([eng {:keys [host]} env]
   (or (not-empty (some-> host str))
       (not-empty (env "WAYMARK10_HOST"))
       ;; an unclaimed engine too (spec-first-run R-4.7)
       (when (or (:solo-owner eng) (:claim eng)) "127.0.0.1"))))

(defn start!
  "Serve the engine on port via http-kit and start its running
  surfaces (start-runtime!). Returns the server; pass BOTH engine and
  server to stop!.

  opts: :wrap-handler — a ring middleware the embedding composes
  around the engine's handler (an app-level route that needs the
  engine alive, e.g. a byte-store redirect, mounts here without
  forking the boot). :host — the interface to bind (bind-host)."
  [eng port & [{:keys [wrap-handler] :as opts}]]
  (start-runtime! eng)
  (let [host (bind-host eng opts)]
    (http/run-server ((or wrap-handler identity) (handler eng))
                     (cond-> {:port port :legacy-return-value? false}
                       host (assoc :ip host)))))

(defn stop!
  "Stop the server; the two-arity form also stops the engine's
  runtime (stop-runtime!)."
  ([server]
   (when server (http/server-stop! server)))
  ([eng server]
   (when server (http/server-stop! server))
   (stop-runtime! eng)))

(defn drain!
  "Stop taking connections and wait up to timeout-ms for the requests
  already in flight to finish — the graceful half of a SIGTERM. A
  deploy stops the old allocation after the new one serves, and a tool
  call the old one is still answering should end with its answer, not
  a reset socket. The runtime is left running; stop! after this stops
  it. Answers once the server has stopped or the wait is spent."
  [server timeout-ms]
  (when server
    (when-some [stopped (http/server-stop! server {:timeout timeout-ms})]
      (deref stopped (+ (long timeout-ms) 1000) nil))))

;; ── the dev server (scripts/smoke10.sh) ─────────────────────────────

(defonce ^:private dev (atom nil))

(defn start-dev!
  "The fixture kinds (meal, plan) on port 8010 against the dev
  database — separate from the test DSN so `clojure -M:test` and a
  running dev server never fight over tables. The fixtures live on
  the test path, so run with it, e.g.:

    clojure -Sdeps '{:aliases {:fx {:extra-paths [\"test\"]}}}' -M:fx \\
      -e \"((requiring-resolve 'waymark10.server.engine/start-dev!)) @(promise)\""
  []
  (let [dsn (or (System/getenv "WAYMARK10_DEV_DSN")
                "jdbc:postgresql://localhost:5433/mealplan10_dev?user=ckopsa")
        storage (pg/storage dsn)
        eng (engine {:storage storage
                     ;; the dev fixture server reconciles its own drift;
                     ;; production engines refuse and name the plan
                     :auto-migrate true
                     :resources [@(requiring-resolve 'waymark10.fixtures/meal)
                                 @(requiring-resolve 'waymark10.fixtures/plan)]})
        server (start! eng 8010)]
    (reset! dev {:server server :storage storage :engine eng})
    (println "waymark10 dev server: http://localhost:8010/api/.well-known/waymark")
    eng))

(defn stop-dev! []
  (when-some [{:keys [server storage engine]} @dev]
    (stop! engine server)
    (pg/close! storage)
    (reset! dev nil)))
