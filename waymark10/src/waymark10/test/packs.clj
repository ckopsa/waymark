(ns waymark10.test.packs
  "The conformance packs: what each module owes the suite, as data.

  waymark10.test.conformance is a LIBRARY — pure fns over one parsed
  wire document, each returning a seq of violation strings. Until
  waymark-db9.5 nothing selected from it: four application suites
  hand-wrote the same eight deftests and the framework's own promise
  ('an advertised surface the suite does not invoke should be
  impossible') held for resources and stopped at the module line.
  This namespace closes that. A pack is

      {:module :attachments
       :obligations
       [{:name  :attachments/byte-round-trip
         :needs #{[:kind :attachment] [:route :attachments]}
         :run   (fn [ctx] → seq of violation strings)}]}

  and it rides the module inventory as the `:pack` column
  (waymark10.modules), beside `:enrols` and `:routes`. The driver
  (waymark10.test.suite) runs core's pack plus the packs of every
  ENROLLED module, so disabling a module REMOVES its obligations
  rather than failing them.

  ── :needs, and why the label is not enough ──

  A module can contribute routes without kinds and kinds without
  routes: seasons/realtime/mirror/openapi/ui are routes-only,
  capabilities/dashboard are app-opt-in kinds with no routes at all.
  So an obligation keys off what the module ACTUALLY CONTRIBUTED to
  THIS engine, never off the label:

    [:kind  k] — the assembled registry serves kind k. For an
                 :app-opt-in kind this is the honest test of whether
                 the application's own resources vector opted in.
    [:route m] — module m handed this engine at least one route.
    [:surface h] — hook h is TURNING on this engine right now.

  An obligation whose needs are unmet does not run and is not a
  failure; the driver reports it as skipped, with the unmet need
  named, so a thin report is legible rather than mysterious.

  ── the running surfaces (waymark-db9.8) ──

  The third verb is the one that arrived last, and the obligations
  that use it are claims about a PROCESS: a delivery arrives at a
  third party, a queued job is leased and driven to its report,
  deleted bytes leave the disk on a schedule, a presence entry
  expires when its heartbeats stop, a drawn curtain is honored inside
  its declared bound. None of them starts anything — a pack that
  started its own worker would be the lifecycle seam wearing a test's
  clothes — and none of them sleeps a fixed span either. Each waits
  on the outcome, with a deadline derived from the ENGINE'S OWN
  cadence opt, so an engine started with production intervals waits
  production-long and an engine started for a test finishes in
  milliseconds. Who starts the engine is
  waymark10.test.suite's § 'who starts the engine'.

  Two obligations here are DELIBERATELY not surface-gated, and that
  is the same distinction waymark10.server.seams draws: the jobs
  deferral door is a property of a DECLARATION, not of a process —
  every deferred-bulk call in the tree 202s through an engine nobody
  started — so it is [:kind :job]-gated and runs in the app suites,
  where the wire it proves actually lives.

  ── what is NOT here ──

  The elected jobs ORPHAN sweeper, and live collab's OT. Both are
  recorded at their packs below, and neither is a gap in the seam:
  one is a race the worker in the same process owns, the other has
  no running surface to name.

  ── the shape of an obligation body ──

  `:run` receives the driver's ctx (waymark10.test.suite/context) and
  returns violation strings, or {:violations […] :covered n} when the
  obligation also wants to report HOW MUCH it exercised — the folded
  enums are the case: an app with no acceptance-set guard has nothing
  to check, and zero-checked is honest there and suspicious in
  mealplan10, which is the app's claim to make, not the framework's.

  Nothing here requires waymark10.test.factories, and that is
  deliberate: waymark10.modules requires this namespace (the column
  is a literal, not a lookup), so anything loaded here is loaded by
  every boot. The walking, the staging, the HTTP sugar and the
  throwaway receiver a delivery obligation needs all arrive through
  ctx from the driver, which lives in test scope where
  malli.generator, test.check and an http-kit server belong.

  The module namespaces required below (attachments, belief, curtain,
  jobs, presence) add nothing to that load: waymark10.modules already
  requires every one of them for its own columns. What a pack asks
  of its module is only ever its module's own vocabulary — the
  worker's actor id, the curtain's verdict — never another's."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [waymark10.machine :as machine]
            [waymark10.scenario :as scenario]
            [waymark10.schema :as schema]
            [waymark10.server.attachments :as attachments]
            [waymark10.server.belief :as belief-pass]
            [waymark10.server.curtain :as curtain]
            [waymark10.server.invoke :as inv]
            [waymark10.server.jobs :as jobs]
            [waymark10.server.members :as members]
            [waymark10.server.presence :as presence]
            [waymark10.server.router :as router]
            [waymark10.server.seams :as seams]
            [waymark10.server.store :as store]
            [waymark10.test.conformance :as conf]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

;; ── ctx accessors ───────────────────────────────────────────────────
;; The driver builds these; a pack only reads them. Spelled out here
;; so the ctx contract is visible where the obligations are written.

(defn- rdef [ctx kind] ((:rdef ctx) kind))
(defn- json [ctx resp] ((:json ctx) resp))
(defn- req [ctx method uri & [body headers]]
  ((:req ctx) method uri body headers))
(defn- get-env [ctx kind id] ((:get-env ctx) kind id))
(defn- self-of [ctx kind id] ((:self-of ctx) kind id))
(defn- states-with-rows [ctx kind] ((:states-with-rows ctx) kind))
(defn- row-in-state [ctx kind state] ((:row-in-state ctx) kind state))
(defn- invoke-http [ctx kind id aname body & [opts]]
  ((:invoke ctx) kind id aname body opts))
(defn- declared-name [ctx kind wire-kw] ((:declared-name ctx) kind wire-kw))
(defn- input-for
  "A synthesized body for one action on one walked row, with the
  walker's honest skip beside it: {:body … :skip reason-or-nil}. The
  seeds are the ones the four suites used, kept so a staged walk lands
  on the same documents it always did."
  ([ctx kind action-def row] (input-for ctx kind action-def row 3))
  ([ctx kind action-def row seed]
   ((:input-for ctx) kind action-def row seed)))

(defn- create-body
  "The body the walk itself would send at one kind's create door —
  the driver's own generator, as data (waymark-jfv.4)."
  [ctx kind seed]
  ((:create-body ctx) kind seed))

(defn- action-def [ctx kind aname]
  (some-> (get-in (rdef ctx kind) [:actions aname]) (assoc :name aname)))

(defn- app-kinds [ctx] (:kinds ctx))
(defn- fresh-row [ctx kind state] ((:fresh-row ctx) kind state))
(defn- surface [ctx hook-key] ((:surface ctx) hook-key))
(defn- transitions [ctx kind id] ((:transitions ctx) kind id))
(defn- receiver! [ctx] ((:receiver! ctx)))

(defn- opt
  "One engine opt with its default — a running surface's declared
  cadence, which is what every deadline below is derived from. The
  engine's opts map is the engine's whole public tuning surface
  (server/engine's docstring enumerates it), so reading one is not
  reaching into an internal."
  [ctx k default]
  (get (:engine ctx) k default))

;; ── bounded waiting ─────────────────────────────────────────────────

(defn- await-value
  "Poll `f` every 25ms until it answers something other than nil or
  false, or `timeout-ms` passes; → that value, or nil.

  Every runtime obligation waits this way and none of them sleeps a
  fixed span. A sleep long enough to be reliable on a loaded machine
  is a sleep every green run pays; a sleep short enough to be quick
  is the flake. Waiting on the OUTCOME costs the fast run nothing and
  gives the slow one room, and the deadline it is given is always the
  surface's own declared cadence times a small factor — so a
  timeout's violation string can name the interval that was supposed
  to have fired."
  [timeout-ms f]
  (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))]
    (loop []
      (or (f)
          (when (< (System/currentTimeMillis) deadline)
            (Thread/sleep 25)
            (recur))))))

(defn- await-gone?
  "The other half: poll until `f` answers falsey — an entry evicted, a
  file purged. True when it went, false when the deadline passed."
  [timeout-ms f]
  (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))]
    (loop []
      (cond
        (not (f)) true
        (< deadline (System/currentTimeMillis)) false
        :else (do (Thread/sleep 25) (recur))))))

;; ── the shared collection obligation ────────────────────────────────

(defn- collection-violations
  "One kind's plural door: 200, and a conformant collection envelope.
  The obligation every enrolled kind owes the moment it is enrolled —
  a kind in the registry whose table was never migrated answers 500
  here, and a kind whose plural is shadowed by a module route answers
  the wrong document."
  [ctx kind]
  (let [resp (req ctx :get (str "/api/" (:plural (rdef ctx kind))))
        b (json ctx resp)]
    (if (not= 200 (:status resp))
      [(str (name kind) " collection: GET answered " (:status resp))]
      (conf/collection-envelope-violations b {:kind kind}))))

(defn- kind-collection
  "The enrolled-kind obligation, per module and kind. `:needs` is the
  kind itself, which is exactly right for the three enrollment modes
  at once: :always enrols it, :when-declared may not have, and
  :app-opt-in leaves it to the application's own vector — all three
  reduce to 'is it in the assembled registry'."
  [module kind]
  {:name (keyword (name module) (str (name kind) "-collection"))
   :needs #{[:kind kind]}
   :run (fn [ctx] (collection-violations ctx kind))})

;; ── the shared route obligation ─────────────────────────────────────

(defn- fill-params
  "A route template with every :param filled by a placeholder, so the
  assembled router can be asked what it would match. The values are
  deliberately boring — routing is what is under test, not the
  handlers behind it."
  [template]
  (str/replace template #":([A-Za-z0-9_-]+)"
               (fn [[_ p]] (case p "id" "1" "plural" "xs" "action" "a"
                                 "kind" "k" "name" "n" "x"))))

(defn- routes-mounted-violations
  "Every route this module handed the engine still ANSWERS AT ITS OWN
  ADDRESS in the assembled vector.

  This is db9.3's ordering hazard made checkable per module. The
  router runs {:conflicts nil} and matches linearly, so position IS
  the routing rule: `/api/{plural}/-/worksheet` mounted after
  `/api/{plural}/-/{action}` is not an error, it is a surface that
  silently stopped existing. A module that contributes a route and
  cannot be reached at it has been shadowed, and nothing else in the
  suite would say so."
  [ctx module]
  (let [{:keys [static plural]} (some #(when (= module (:module %)) %)
                                      (:route-sets ctx))
        templates (map first (concat static plural))
        matched (:match-template ctx)]
    (into []
          (keep (fn [template]
                  (let [path (fill-params template)
                        hit (matched path)]
                    (when (not= template hit)
                      (str (name module) ": " template " is mounted but "
                           path " matches " (pr-str hit)
                           " — the route is shadowed by position, which is"
                           " the router's only ordering rule")))))
          templates)))

(defn- routes-mounted [module]
  {:name (keyword (name module) "routes-mounted")
   :needs #{[:route module]}
   :run (fn [ctx] (routes-mounted-violations ctx module))})

;; ── core: the eight the applications used to hand-copy ──────────────

(defn- staging-violations
  "Every reachable state of every application kind has a walked row.
  Not a promise about the framework so much as the PRECONDITION of
  every promise below it: an unreachable state is an unchecked state,
  and the walker's skip reason names the action and the registration
  that fixes it."
  [ctx]
  (into []
        (mapcat
         (fn [kind]
           (for [state (sort (machine/reachable-states (rdef ctx kind)))
                 :when (nil? (row-in-state ctx kind state))]
             (str (name kind) " → " (name state) " skipped: "
                  ((:skip-of ctx) kind state)))))
        (app-kinds ctx)))

(defn- envelope-shape-violations
  "The envelope on the wire: 200, the waymark media type, the reserved
  keys, an ETag that agrees with the body, and a version that does not
  move across an idle round-trip."
  [ctx]
  (into []
        (mapcat
         (fn [kind]
           (mapcat
            (fn [[state row]]
              (let [resp (get-env ctx kind (:id row))
                    env (json ctx resp)
                    where (str (name kind) "@" (name state))]
                (concat
                 (when (not= 200 (:status resp))
                   [(str where ": GET returned " (:status resp))])
                 (when (not= router/media-type ((:ctype ctx) resp))
                   [(str where ": Content-Type " ((:ctype ctx) resp))])
                 (conf/envelope-violations
                  env {:kind kind :state state
                       :etag-header (get-in resp [:headers "ETag"])
                       :law? true})
                 (let [again (json ctx (req ctx :get (:self env)))]
                   (when (not= (get-in env [:meta :version])
                               (get-in again [:meta :version]))
                     [(str where ": version changed across an idle "
                           "round-trip")])))))
            (states-with-rows ctx kind))))
        (app-kinds ctx)))

(defn- affordance-violations
  "Affordance completeness for two principals, plus the concealment
  half on the wire: an action render CONCEALED (a hide-flagged deny)
  must 404 when invoked by hand, or concealment was decoration."
  [ctx]
  (into []
        (mapcat
         (fn [kind]
           (mapcat
            (fn [[state row]]
              (mapcat
               (fn [[pname headers]]
                 (let [env (json ctx (req ctx :get (self-of ctx kind (:id row))
                                          nil headers))
                       where (str (name kind) "@" (name state)
                                  " as " (name pname))]
                   (concat
                    (conf/affordance-violations (rdef ctx kind) env)
                    (for [aname (conf/hidden-actions (rdef ctx kind) env)
                          :let [resp (req ctx :post
                                          (str (self-of ctx kind (:id row))
                                               "/-/" (name aname))
                                          nil headers)]
                          :when (not= 404 (:status resp))]
                      (str where ": hidden " (name aname) " answered "
                           (:status resp) ", expected 404")))))
               {:anonymous {} :walker (:walker-headers ctx)}))
            (states-with-rows ctx kind))))
        (app-kinds ctx)))

(defn- unavailable-honesty-violations
  "Advertisement equals enforcement: every narrated unavailable
  action, invoked for real, refuses 409 with the NARRATED SENTENCE as
  its detail. Reports :covered so the driver can say a suite whose
  staging never produced a single advertised refusal proved nothing
  here — which is a violation, not a shrug: all four application
  suites asserted it by hand."
  [ctx]
  (let [checked (volatile! 0)
        vs (into []
                 (mapcat
                  (fn [kind]
                    (mapcat
                     (fn [[state row]]
                       (let [env (json ctx (get-env ctx kind (:id row)))
                             where (str (name kind) "@" (name state))]
                         (concat
                          (conf/unavailable-violations env)
                          (mapcat
                           (fn [[wname entry]]
                             (let [aname (declared-name ctx kind wname)
                                   a (action-def ctx kind aname)
                                   {:keys [body skip]} (input-for ctx kind a row)]
                               (when-not skip
                                 (let [resp (invoke-http ctx kind (:id row)
                                                         aname body)
                                       b (json ctx resp)]
                                   (cond
                                     (= 200 (:status resp))
                                     (when-not (contains? (set (map name (machine/landings a (:state row))))
                                                           (:state b))
                                       [(str where "." (name aname)
                                             ": advertised unavailable but "
                                             "invoked 200 into " (:state b))])

                                     (not= 409 (:status resp))
                                     [(str where "." (name aname)
                                           ": advertised unavailable but "
                                           "invoking answered " (:status resp))]

                                     :else
                                     (do
                                       (vswap! checked inc)
                                       (concat
                                        (when (not= (:reason entry) (:detail b))
                                          [(str where "." (name aname)
                                                ": advertisement "
                                                (pr-str (:reason entry))
                                                " ≠ enforcement "
                                                (pr-str (:detail b)))])
                                        (when (str/includes? (str (:detail b)) "{")
                                          [(str where "." (name aname)
                                                ": problem detail holds an "
                                                "unresolved {placeholder}")]))))))))
                           (:unavailable env)))))
                     (states-with-rows ctx kind))))
                 (app-kinds ctx))]
    {:covered @checked
     :violations (cond-> vs
                   (and (seq (app-kinds ctx)) (zero? @checked))
                   (conj (str "no advertised refusal was enforced over the "
                              "wire — the staging never reached a narrated "
                              "unavailable, so advertisement=enforcement went "
                              "unproven")))}))

(defn- prose-violations [ctx]
  (into []
        (mapcat
         (fn [kind]
           (mapcat (fn [[_state row]]
                     (conf/prose-violations
                      (rdef ctx kind) (json ctx (get-env ctx kind (:id row)))))
                   (states-with-rows ctx kind))))
        (app-kinds ctx)))

(defn- input-schema-violations [ctx]
  (into []
        (mapcat
         (fn [kind]
           (mapcat (fn [[_state row]]
                     (conf/input-schema-violations
                      (json ctx (get-env ctx kind (:id row)))))
                   (states-with-rows ctx kind))))
        (app-kinds ctx)))

(defn- folded-enum-violations
  "Every acceptance-folded enum member the envelope advertises passes
  a dry run. An app with no acceptance-set guard advertises no enum
  and legitimately checks nothing, so this reports :covered and lets
  the application assert on it — mealplan10 does, the other three
  said in a comment that they had nothing to assert."
  [ctx]
  (let [checked (volatile! 0)
        vs (into []
                 (mapcat
                  (fn [kind]
                    (mapcat
                     (fn [[state row]]
                       (let [env (json ctx (get-env ctx kind (:id row)))
                             where (str (name kind) "@" (name state))]
                         (mapcat
                          (fn [{:keys [action field enum]}]
                            (let [aname (declared-name ctx kind action)
                                  a (action-def ctx kind aname)
                                  {:keys [body]} (input-for ctx kind a row 5)]
                              (when body
                                (for [member (take 5 enum)
                                      :let [_ (vswap! checked inc)
                                            resp (invoke-http
                                                  ctx kind (:id row) aname
                                                  (assoc body field member)
                                                  {:query "dry_run=1"})]
                                      :when (= 422 (:status resp))]
                                  (str where "." (name aname)
                                       ": advertised enum member "
                                       (pr-str member) " for " (name field)
                                       " was refused 422: " (:body resp))))))
                          (conf/folded-enums env))))
                     (states-with-rows ctx kind))))
                 (app-kinds ctx))]
    {:covered @checked :violations vs}))

(defn- collection-honesty-violations
  "The collection door for every application kind, plus the row
  affordances it advertises: an action offered on a list row that
  404s on that row's own address is a lie the grid would tell. The
  door's `id` filter is owed too (ticket ba123a99): it is advertised,
  and a row the page shows is the one row its own id answers."
  [ctx]
  (into []
        (mapcat
         (fn [kind]
           (row-in-state ctx kind (:initial (rdef ctx kind)))
           (let [resp (req ctx :get (str "/api/" (:plural (rdef ctx kind))))
                 b (json ctx resp)]
             (concat
              (when (not= 200 (:status resp))
                [(str (name kind) " collection: GET " (:status resp))])
              (conf/collection-envelope-violations b {:kind kind})
              (when (and (= 200 (:status resp))
                         (nil? (get-in b [:actions :query :input :properties :id])))
                [(str (name kind) " collection: the query input names no id filter")])
              ;; an id the query string spells as it stands: a comma
              ;; would read as a list of two
              (when-some [item (first (filter #(re-matches #".*/[A-Za-z0-9._~-]+"
                                                           (str (:self %)))
                                              (get-in b [:data :items])))]
                (let [id (last (str/split (:self item) #"/"))
                      one (req ctx :get (str "/api/" (:plural (rdef ctx kind))
                                             "?id=" id))
                      ob (json ctx one)]
                  (when-not (and (= 200 (:status one))
                                 (= 1 (get-in ob [:data :total]))
                                 (= [(:self item)]
                                    (mapv :self (get-in ob [:data :items]))))
                    [(str (name kind) " collection: ?id=" id " answered "
                          (:status one) " with "
                          (pr-str (mapv :self (get-in ob [:data :items])))
                          ", not that one row")])))
              (mapcat
               (fn [item]
                 (for [wname (keys (:actions item))
                       :let [aname (declared-name ctx kind wname)
                             id (last (str/split (:self item) #"/"))
                             r (invoke-http ctx kind id aname nil
                                            {:query "dry_run=1"})]
                       :when (= 404 (:status r))]
                   (str (:self item) ": advertised " (name wname)
                        " answered 404 on its own row")))
               (take 3 (get-in b [:data :items])))))))
        (app-kinds ctx)))

(defn- replay-history-violations
  "Every logged edge is an edge ITS OWN stored revision declares."
  [ctx]
  (doseq [kind (app-kinds ctx)]
    (row-in-state ctx kind (:initial (rdef ctx kind))))
  (mapv pr-str (conf/replay-violations (:engine ctx))))

(defn- decision-record-violations
  "Why it was ALLOWED, on the record (spec-decision-record): a
  retained kind's committed transitions name the guards that judged
  them and the verdict each returned, a kind that declares no
  retention records nothing, and the stored names agree with the
  basis DERIVED from the row's law revision.

  Runs over the whole log the walk just wrote, like replay and
  touches — the two halves of the same audit, and the reason this one
  needs no staging of its own: whatever the driver drove, it drove
  through the write path under judgment."
  [ctx]
  (let [{:keys [violations covered]}
        (conf/decision-record-violations (:engine ctx))]
    {:violations (mapv pr-str violations) :covered covered}))

(defn- history-doc-violations
  "One row's /-/history, graded against its own promises
  (waymark-442.4, docs/spec-time-travel.md tiers 1-2): the log is
  served newest first, every transition says which of the two answers
  it is giving, and the basis says how the law of the day reached it.

  The retention agreement is the load-bearing line. `evidence` may say
  `recorded` only for a kind that declared `:retain {:judgment true}`,
  and a kind that declared none may never say anything but
  `not_retained` — the default-off posture proved from the wire rather
  than from the column."
  [ctx kind]
  (let [rd (rdef ctx kind)
        row (row-in-state ctx kind (:initial rd))]
    (when row
      (let [retains? (boolean (get-in rd [:retain :judgment]))
            self (self-of ctx kind (:id row))
            resp (req ctx :get (str self "/-/history"))
            d (:data (json ctx resp))
            ts (vec (:transitions d))
            ats (mapv #(str (:at %)) ts)]
        (if (not= 200 (:status resp))
          [(str "history: GET " self "/-/history answered " (:status resp)
                ", not 200")]
          (into []
                (remove nil?)
                (concat
                 [(when-not (seq ts)
                    (str "history: " self " has been written to and its log"
                         " is empty — every write in this engine is logged"))
                  (when-not (seq (:notes d))
                    (str "history: " self " reported no notes — the derived"
                         " basis, the retention posture and the tier-3 punt"
                         " are what keep this document from being read as"
                         " the whole past"))
                  (when (not= (count ts) (:scanned d))
                    (str "history: " self " scanned " (pr-str (:scanned d))
                         " but served " (count ts) " transitions"))
                  (when (not= ats (vec (reverse (sort ats))))
                    (str "history: " self " served its transitions out of"
                         " order — the log reads newest first"))]
                 (map (fn [t]
                        (let [ev (str (:evidence t))
                              law (str (get-in t [:basis :law]))]
                          (cond
                            (not (contains? #{"recorded" "before_the_record"
                                              "not_retained"} ev))
                            (str "history: a transition of " self " reports"
                                 " evidence " (pr-str ev) " — the tiers are"
                                 " recorded, before_the_record and"
                                 " not_retained")

                            (and (= "recorded" ev) (not retains?))
                            (str "history: " self " reports recorded evidence"
                                 " for " (pr-str (:action t)) " on a kind that"
                                 " declares no :retain {:judgment true} —"
                                 " retention is off by default and paid for"
                                 " by declaration")

                            (and (not retains?) (not= "not_retained" ev))
                            (str "history: " self " reports evidence "
                                 (pr-str ev) " on a kind that retains nothing")

                            (and (= "recorded" ev) (nil? (:judgment t)))
                            (str "history: " self " reports recorded evidence"
                                 " for " (pr-str (:action t)) " and carries no"
                                 " judgment object")

                            (and (some? (:basis t))
                                 (not (contains? #{"stored" "resident" "engine"
                                                   "unrecoverable"} law)))
                            (str "history: a transition of " self " reports"
                                 " law " (pr-str law) " — the tiers are"
                                 " stored, resident, engine and unrecoverable")

                            (and (some? (:basis t))
                                 (not= (:law_revision t)
                                       (get-in t [:basis :revision])))
                            (str "history: a transition of " self " is stamped"
                                 " revision " (pr-str (:law_revision t))
                                 " and its basis answers for "
                                 (pr-str (get-in t [:basis :revision]))))))
                      ts))))))))

(defn- history-violations
  "The transition log, read as history on every kind this engine
  serves. Core, not a module: the log is core storage, and tier 1's
  other half is a query parameter on the core row read that no module
  could have contributed."
  [ctx]
  (into [] (mapcat #(history-doc-violations ctx %)) (app-kinds ctx)))

(defn- touches-violations
  "The blast radius declared is the blast radius logged. No
  application suite ever called this one — it had no driver to be
  selected by, which is precisely the drift this bead exists to make
  impossible."
  [ctx]
  (mapv pr-str (conf/touches-violations (:engine ctx))))

;; ── the declared policy tests (waymark-442.2) ───────────────────────

(defn- scenario-headers
  "The scenario's declared principal, as the wire spells it. Roles
  ride the CSV header the router already reads, so a scenario about a
  role-gated door needs no member row staged for it."
  [s]
  (let [p (:as s)]
    (cond-> {"x-waymark-principal" (str (:id p))
             "x-waymark-actor-type" (name (:type p))}
      (seq (:roles p))
      (assoc "x-waymark-roles" (str/join "," (sort (:roles p)))))))

(defn- token->keyword
  "One affordance token back off the wire: \"approval_request.create\"
  → :approval_request/create (problems/wire-value renders a
  namespaced keyword with a dot)."
  [tok]
  (let [s (str tok)
        i (.indexOf s ".")]
    (if (neg? i) (keyword s) (keyword (subs s 0 i) (subs s (inc i))))))

(defn- stage-declared-row
  "One row a scenario WROTE DOWN, made real: created through its own
  plural door as the walker, then driven along the machine's shortest
  path to the state the scenario named. → {:id …} or {:error …}.

  The walker stages; the scenario's own principal only ever ATTEMPTS.
  Staging as the declared principal would prove a different sentence
  (that this person may create the setup), and a scenario that wants
  to say that says it as its own attempt.

  `history` (the subject row's declared log, oldest first) is walked
  BEFORE the walk to `state`: each entry's door is knocked on as the
  principal it names, with the entry's :input (its handles already
  filled) as the body, so the log a `did` guard reads is the real one.
  An :acted-by entry is not staged here: an acted-as move needs a
  clone and a seeded cast, so the check tier judges it.
  The walker's own steps fill any gap — to an entry's :from, then to
  `state` — and log as the walker, which no entry names. An entry that
  cannot be staged answers {:error …} naming it."
  ([ctx kind state data] (stage-declared-row ctx kind state data nil))
  ([ctx kind state data history]
   (if-some [rd (rdef ctx kind)]
     (let [made (req ctx :post (str "/api/" (:plural rd)) (or data {}))]
       (if-not (#{200 201} (:status made))
         {:error (str "the " (name kind) " it names could not be created ("
                      (:status made) ": " (pr-str ((:text ctx) made)) ")")}
         (let [id (last (str/split (str (:self (json ctx made))) #"/"))
               walk (fn [from to]
                      (if-some [path (machine/path-to (assoc rd :initial from) to)]
                        (loop [steps path]
                          (if-some [step (first steps)]
                            (let [r (invoke-http ctx kind id (:name step) nil)]
                              (if-not (= 200 (:status r))
                                {:error (str "walking that " (name kind) " to " (name to)
                                             " stopped at " (name (:name step)) " ("
                                             (:status r) ": " (pr-str ((:text ctx) r)) ")")}
                                (recur (rest steps))))
                            {:state to}))
                        {:error (str (name to) " is unreachable from "
                                     (name from) " by declared transitions")}))
               unstageable (fn [i h why]
                             {:error (str "its :history entry " (inc i) ", " (pr-str h)
                                          ", cannot be staged by the conformance tier: " why)})
               at (reduce
                   (fn [here [i h]]
                     (let [ad (action-def ctx kind (:action h))
                           from (when ad
                                  (first (sort-by #(or (some-> (machine/path-to (assoc rd :initial here) %) count)
                                                       Long/MAX_VALUE)
                                                  (sort (:from ad)))))
                           there (when from (walk here from))]
                       (cond
                         (nil? ad)
                         (reduced (unstageable i h (str "this engine's " (name kind)
                                                        " declares no " (name (:action h)) " door")))
                         (some? (:acted-by h))
                         (reduced (unstageable i h (str "An acted-as history entry is judged in the check"
                                                        " tier; mark the scenario :check-tier :given or"
                                                        " move it there.")))
                         (:error there)
                         (reduced (unstageable i h (:error there)))
                         :else
                         (let [r (invoke-http ctx kind id (:action h) (:input h)
                                              {:headers {"x-waymark-principal" (str (:as h))
                                                         "x-waymark-actor-type" "person"}})]
                           (if-not (= 200 (:status r))
                             (reduced (unstageable i h (str "its door answered " (:status r) " ("
                                                            (pr-str ((:text ctx) r)) ")")))
                             (or (some-> (:state (json ctx r)) keyword) (:to ad) here))))))
                   (:initial rd)
                   (map-indexed vector history))]
           (if (:error at)
             at
             (let [done (walk at state)]
               (if (:error done) done {:id id}))))))
     {:error (str "this engine serves no kind " kind)})))

(defn- wire-verdict
  "The verdict a CLIENT sees, read off the envelope — which is the
  whole reason this tier exists. 2xx is the allowance; a 409
  guard-refused names its guard, its reason and its remedies; a 409
  wrong-state is the reserved :out-of-state denier. Anything else is
  unreadable as a verdict and says so, concealment included: a
  hide-flagged guard answers 404 and never names itself, so no
  scenario can pin one through the door."
  [ctx resp]
  (let [b (json ctx resp)
        status (:status resp)
        type' (str (:type b))]
    (cond
      (<= 200 status 299) {:warned []}

      (str/ends-with? type' "guard-refused")
      {:refused (keyword (:guard b))
       :reason (:detail b)
       :remedies (mapv token->keyword (:remedies b))}

      (str/ends-with? type' "wrong-state")
      {:refused scenario/out-of-state
       :reason (:detail b)
       :remedies []}

      (= 404 status)
      {:unreadable (str "the door answered 404 — a hide-flagged guard conceals"
                        " rather than narrates, so no scenario can name it here")}

      :else
      {:unreadable (str "the door answered " status " ("
                        (or (:title b) "no problem document") "), which is"
                        " neither an allowance nor a refusal")})))

(declare leash!)

(defn- attachment-state
  "One attachment's state as the door reads it, or nil."
  [ctx aid]
  (some-> (json ctx (get-env ctx :attachment aid)) :state name))

(defn- purge-documents
  "The files the staged subject holds before a purge scenario's attempt
  that are not deleted yet — nil when the scenario states no purge
  skeleton, so no other scenario pays for the reads."
  [ctx rdef' s id]
  (when (seq (select-keys (:expect s) scenario/purge-expect-keys))
    (let [data (:data (json ctx (get-env ctx (:kind s) id)))]
      (filterv #(not= "deleted" (attachment-state ctx %))
               (schema/document-ids (:schema rdef') data)))))

(defn- purge-off
  "Where the skeleton the scenario expects differs from the one the real
  purge left — the row's state, the personal fields now empty, the
  count of `docs` (the files it held before) now deleted — or nil when
  each holds what was said. The check tier's purge-clause, read off the
  wire: a file another row still holds is let go of, not deleted, so it
  does not count."
  [ctx rdef' s id docs]
  (let [want (select-keys (:expect s) scenario/purge-expect-keys)]
    (when (seq want)
      (let [env (json ctx (get-env ctx (:kind s) id))
            data (:data env)
            empty-v? #(or (nil? %) (and (or (string? %) (coll? %)) (empty? %)))
            seen {:state (some-> (:state env) name)
                  :cleared (filterv #(empty-v? (get data %))
                                    (schema/personal-fields (:schema rdef')))
                  :deleted-attachments (count (filter #(= "deleted" (attachment-state ctx %)) docs))}
            said (cond-> want (contains? want :state) (update :state name))
            off (for [k scenario/purge-expect-keys
                      :when (and (contains? said k)
                                 (not (if (= :cleared k)
                                        (= (set (get said k)) (set (get seen k)))
                                        (= (get said k) (get seen k)))))]
                  (str (name k) " " (pr-str (get seen k)) ", not " (pr-str (get want k))))]
        (when (seq off)
          (str "the purge leaves " (str/join "; " off)))))))

(defn- unique-groups
  "A kind's :unique groups, each a vector of field keywords."
  [rd]
  (let [u (:unique rd)]
    ;; a {:while …} map narrows the group before it; it names no field
    (keep #(cond (keyword? %) [%]
                 (map? %) nil
                 :else (vec (remove map? %)))
          (if (keyword? u) [u] u))))

(defn- adopt-unique-row
  "A `:reuse true` given: the id of the row already on record with
  `data`'s values for one of `kind`'s :unique groups, or nil when
  there is none. The adopted row is taken as it stands, not walked."
  [ctx kind data]
  (when-some [rd (rdef ctx kind)]
    (some (fn [group]
            (when (every? #(some? (get data %)) group)
              (let [q (str/join "&" (map #(str (name %) "="
                                               (java.net.URLEncoder/encode (str (get data %)) "UTF-8"))
                                         group))
                    resp (req ctx :get (str "/api/" (:plural rd) "?" q))
                    item (when (= 200 (:status resp))
                           (first (get-in (json ctx resp) [:data :items])))]
                (some-> (:self item) str (str/split #"/") last))))
          (unique-groups rd))))

(defn- fixed-unique-givens
  "The lint: a :given row whose kind declares a :unique group and whose
  values for it carry no `{{run}}` and say no `:reuse true`. The first
  run on a fresh engine stages it; the second run on the same engine
  is refused 409. A warning, never a violation."
  [ctx s]
  (distinct
   (for [gv (:given s)
         :when (and (not (:reuse gv)) (contains? (:registry-kinds ctx) (:kind gv)))
         group (unique-groups (rdef ctx (:kind gv)))
         :when (every? #(some? (get (:data gv) %)) group)
         :when (not-any? #(str/includes? (str (get (:data gv) %)) scenario/run-sigil) group)]
     (str "[given-unique-fixed] " (name (:name s)) ": its :given " (name (:kind gv))
          " names " (str/join ", " (map name group)) " without " scenario/run-sigil
          ", so a second suite run on this engine is refused 409; write "
          scenario/run-sigil " into the value, or say :reuse true"))))

(defn- cast-names
  "Each :cast member's id as the check tier spells it (its :id, else
  its key's name) → the run-unique id this attempt enrols it under."
  [s token]
  (into {} (map (fn [[who m]]
                  (let [id (str (or (:id m) (name who)))]
                    [id (str id "-" token)])))
        (:cast s)))

(defn- fill-cast
  "`s` with every string that is a cast member's id — in its :given
  data, :row, :input, :history and its :as — replaced by the id
  `cast-names` enrolled them under."
  [s ids]
  (if (empty? ids)
    s
    (let [f #(walk/postwalk (fn [v] (if (string? v) (get ids v v) v)) %)]
      (cond-> s
        (:given s) (update :given (fn [gs] (mapv #(cond-> % (:data %) (update :data f)) gs)))
        (:row s) (update :row f)
        (:input s) (update :input f)
        (:history s) (update :history f)
        (contains? ids (str (get-in s [:as :id]))) (update-in [:as :id] #(get ids (str %)))))))

(defn- registered-role? [eng role]
  (let [st (:storage eng)]
    (some? (first (store/with-tx st
                    (fn [tx] (store/query-rows st tx :role {:name (str role)} {:limit 1})))))))

(defn- stage-cast!
  "A scenario's :cast and :teams made rows, as the seed loader makes
  them (seed.clj `enrol!`, `write-teams!`): every role they hold
  registered first, then one member per cast member under its
  run-unique id (`cast-names`), then one team per team, named with
  `token` so a second run on one engine writes its own. The registrar
  writes each. → {:teams {check-tier spelling → staged spelling}} — each
  team's `team:<name>` id → the id the engine minted, and its name →
  the name it was written under, for `fill-cast` — or {:error sentence}
  of the first write refused."
  [ctx s ids token]
  (let [eng (:engine ctx)
        mid #(get ids (str (or (get-in s [:cast % :id]) (name %))))
        write! (fn [kind data id]
                 (try
                   (if-let [row (:row (inv/create! eng kind data
                                                   (cond-> {:principal members/registrar}
                                                     id (assoc :id id))))]
                     {:id (:id row)}
                     {:error (str "its " (name kind) " was not written")})
                   (catch Exception e
                     {:error (str "its " (name kind) " was refused: " (ex-message e))})))]
    (if-let [err (or (some (fn [role] (when-not (registered-role? eng role)
                                        (:error (write! :role {:name role} nil))))
                           (sort (distinct (map str (mapcat :roles (concat (vals (:cast s)) (vals (:teams s))))))))
                     (some (fn [[who {:keys [display type roles]}]]
                             (:error (write! :member
                                             (cond-> {:display (str (or display (name who)))
                                                      :actor_type (case type :agent "agent" :outside "outside" "human")
                                                      :subject (mid who)}
                                               (seq roles) (assoc :roles (mapv str roles)))
                                             (mid who))))
                           (sort-by (comp str key) (:cast s))))]
      {:error err}
      (reduce (fn [acc [team {:keys [members roles] :as m}]]
                (let [named (str (or (:name m) (name team)))
                      staged (str named "-" token)
                      out (write! :team
                                  (cond-> {:name staged
                                           :members (mapv mid members)}
                                    (seq roles) (assoc :roles (mapv str roles)))
                                  nil)]
                  (if (:error out)
                    (reduced out)
                    (update acc :teams assoc
                            (str "team:" (name team)) (str (:id out))
                            named staged))))
              {:teams {}}
              (sort-by (comp str key) (:teams s))))))

(defn- run-scenario
  "One conformance-tier scenario, staged and attempted through the
  real HTTP door.

  `:cast` and `:teams` stage first (`stage-cast!`): a member row per
  cast member and a team row per team, under names fresh to this
  attempt, and every cast id the scenario writes — its :as included —
  reads as the id enrolled, so `:as :parcelco` knocks as a member
  that exists. A team cited by its check-tier id (`team:<name>`) or by
  its name reads, the same way, as the team row staged for it.

  `:given` rows stage in order, and each one that carries a `:handle`
  puts the id the walker minted under that name. Every
  `{given/<handle>}` in the rows that follow, in the subject `:row`
  and in the `:input` is then replaced by that id
  (`scenario/fill-handles`) — which is how a scenario cites a row that
  will EXIST, and therefore how a door that resolves what a body cites
  can be proved by a declared scenario at all (waymark-fp62.4.1).

  An :agent principal is attempted ON A LEASH (waymark-zs9): after the
  staging and before the attempt, the walker mints one grant scoped to
  exactly the {kind, action} the scenario attempts, the agent accepts
  it, and the attempt presents it — `leash!`, the same thing the suites
  write by hand. Without it the router's default deny answers 404
  before any wall speaks. `:as {:leashed false}` opts out, so the
  unleashed agent's 404 is still a scenario of its own.

  `:history` is the subject row's log, staged before the attempt
  (`stage-declared-row`), so a deferred `did` guard reads a real log
  and never an empty one. An entry that cannot be staged refuses the
  scenario with a sentence naming it; `:history-mode :refuse` opts out
  of staging and refuses the scenario outright.

  Every `{{run}}` is first replaced by the suite run's token (`:run-token`,
  minted by `suite/run`; a fresh one when the caller minted none), so a
  given with a :unique name stages once per run. A `:reuse true` given
  adopts the row already on record under its :unique values and stages
  one only when there is none."
  [ctx rdef' s]
  (let [cast-token (scenario/run-token)
        ids (cast-names s cast-token)
        cast-out (when (or (seq (:cast s)) (seq (:teams s)))
                   (stage-cast! ctx s ids cast-token))
        cast-error (:error cast-out)
        s (-> (scenario/fill-run s (or (:run-token ctx) (scenario/run-token)))
              (fill-cast (merge ids (:teams cast-out))))
        staged (if cast-error
                 {:error cast-error}
                 (reduce
                (fn [ids gv]
                  (let [data (scenario/fill-handles (:data gv) ids)
                        out (or (when (:reuse gv)
                                  (some->> (adopt-unique-row ctx (:kind gv) data) (hash-map :id)))
                                (stage-declared-row ctx (:kind gv) (:state gv) data))]
                    (if (:error out)
                      (reduced out)
                      (cond-> ids
                        (:handle gv) (assoc (name (:handle gv)) (:id out))))))
                {} (:given s)))]
    (cond
      (:error staged)
      (scenario/violation s {:unreadable (str "could not be staged: " (:error staged))})

      (and (seq (:history s)) (= :refuse (:history-mode s)))
      (scenario/violation s {:unreadable (str "it declares :history-mode :refuse, so the"
                                              " conformance tier does not stage its :history"
                                              " and will not judge it over an empty log")})

      (or (some? (:postings s)) (some? (:rates s)) (some? (get-in s [:expect :balances])))
      (scenario/violation s {:unreadable (str "it states :postings, :rates or :balances, which the"
                                              " conformance tier does not seed yet, and will not"
                                              " judge ledger law over an empty ledger")})

      (and (seq (:history s)) (or (scenario/create-door? rdef' (:attempt s))
                                  (scenario/extra-create rdef' (:attempt s))))
      (scenario/violation s {:unreadable (str "its :history cannot be staged by the conformance"
                                              " tier: a create has no row for it to be the log of")})

      :else
      (let [p (:as s)
            leashed? (and (= :agent (:type p)) (not (false? (:leashed p))))
            leash (when leashed?
                    (leash! ctx (str (:id p))
                            [{:kind (name (:kind s))
                              :actions [(name (:attempt s))]}]))
            hs (cond-> (scenario-headers s)
                 leash (assoc "x-waymark-grant" (get leash "x-waymark-grant")))
            input (scenario/fill-handles (:input s) staged)
            resp (cond
                   (and leashed? (nil? leash))
                   ::unleashed

                   (scenario/create-door? rdef' (:attempt s))
                   (req ctx :post (str "/api/" (:plural rdef')) (or input {}) hs)
                   ;; an extra create door is served beside the collection
                   (scenario/extra-create rdef' (:attempt s))
                   (req ctx :post (str "/api/" (:plural rdef') "/-/" (name (:attempt s)))
                        (or input {}) hs)
                   :else
                   (let [subject (stage-declared-row
                                  ctx (:kind s)
                                  (get-in s [:row :state])
                                  (scenario/fill-handles (get-in s [:row :data])
                                                         staged)
                                  (mapv #(cond-> % (:input %) (update :input scenario/fill-handles staged))
                                        (:history s)))]
                     (if (:error subject)
                       [::unstaged (:error subject)]
                       (let [docs (purge-documents ctx rdef' s (:id subject))]
                         [::walked
                          (invoke-http ctx (:kind s) (:id subject) (:attempt s)
                                       input {:headers hs})
                          (:id subject) docs]))))]
        (case (if (vector? resp) (first resp) resp)
          ::unleashed
          (scenario/violation
           s {:unreadable (str "the walker could not leash the agent to "
                               (name (:kind s)) "/" (name (:attempt s))
                               " — the grant's mint or its acceptance refused")})
          ::unstaged
          (scenario/violation
           s {:unreadable (str "the row it describes could not be staged through its own door: "
                               (second resp))})
          ::walked
          (let [[_ r id docs] resp]
            (or (scenario/violation s (wire-verdict ctx r))
                ;; the verdict is only half of a purge scenario: the
                ;; skeleton the real purge left is judged too
                (when (<= 200 (:status r) 299)
                  (some->> (purge-off ctx rdef' s id docs)
                           (hash-map :unreadable)
                           (scenario/violation s)))))
          (scenario/violation s (wire-verdict ctx resp)))))))

(defn- law-scenario-violations
  "The declared policy, proved through the door: every scenario the
  registry's kinds declare that the check tier could NOT judge for
  free — one that stages :given rows, or one whose law reaches for
  storage. The check tier already paid for the rest (waymark10.check),
  and re-running them here would be the same evaluator answering the
  same question twice.

  Reports :covered, so an application can tell zero-scenarios-declared
  from zero-scenarios-run: which of those is honest is the app's claim
  to make, not the framework's."
  [ctx]
  (let [work (for [kind (sort (:registry-kinds ctx))
                   :let [rd (rdef ctx kind)]
                   s (:scenarios rd)
                   :when (not (scenario/check-tier? rd s))]
               [rd s])]
    {:violations (into [] (keep (fn [[rd s]] (run-scenario ctx rd s))) work)
     :warnings (into [] (mapcat (fn [[_ s]] (fixed-unique-givens ctx s))) work)
     :covered (count work)}))

(def core
  "Core's pack: the obligations every waymark engine owes for its own
  resources, whatever modules ride along. These are the eight deftests
  the four application suites hand-copied — now written once, named,
  and selected by the same mechanism as every module's."
  {:module :core
   :obligations
   [{:name :core/staging :run staging-violations}
    {:name :core/envelope-shape :run envelope-shape-violations}
    {:name :core/affordances :run affordance-violations}
    {:name :core/unavailable-honesty :run unavailable-honesty-violations}
    {:name :core/token-prose :run prose-violations}
    {:name :core/input-schemas :run input-schema-violations}
    {:name :core/folded-enums :run folded-enum-violations}
    {:name :core/collections :run collection-honesty-violations}
    {:name :core/replay-history :run replay-history-violations}
    {:name :core/touches :run touches-violations}
    ;; the audit's other half: replay proves the edge was legal, this
    ;; one proves WHY it was allowed — and proves that a kind which
    ;; declared no retention paid no bytes for the privilege
    {:name :core/decision-record :run decision-record-violations}
    ;; …and the audit's third face: the log READ, as the wire serves
    ;; it. Replay proves the edge was legal and the record proves why
    ;; it was allowed; this one proves a client can ask, and that what
    ;; comes back says which of the two answers it is giving
    {:name :core/history :run history-violations}
    ;; the POLICY's own obligation: the packs above prove the
    ;; machinery, this one proves what the household actually
    ;; declared. Core, not a module — a scenario judges core's law
    ;; with core's evaluator, and there is no fifth column on the
    ;; inventory for it
    {:name :core/law-scenarios :run law-scenario-violations}
    ;; the law's own vocabulary answers its own doors: member, role,
    ;; grant and approval_request are core kinds because core guards
    ;; mint tokens naming them (guards/role, guards/owner), so an
    ;; engine that serves them badly has broken authorization, not a
    ;; module.
    (kind-collection :core :definition)
    (kind-collection :core :member)
    (kind-collection :core :role)
    (kind-collection :core :grant)
    (kind-collection :core :approval_request)]})

;; ── the module packs ────────────────────────────────────────────────

(defn- attachment-round-trip
  "The bytes obligation: mint an attachment through the plural door,
  PUT bytes at the module's own address, GET them back. The module
  owns a kind AND a route and this is the one obligation that needs
  both, which is why its :needs names both."
  [ctx]
  (let [made (req ctx :post "/api/attachments"
                  {:name "conformance.txt" :media_type "text/plain"})]
    (if (not= 201 (:status made))
      [(str "attachments: POST /api/attachments answered "
            (:status made) ", not 201")]
      (let [aid (last (str/split (:self (json ctx made)) #"/"))
            sent "the bytes that came back are the bytes sent"
            put (req ctx :put (str "/api/attachments/" aid "/bytes") sent)
            got (req ctx :get (str "/api/attachments/" aid "/bytes"))]
        (conf/attachment-roundtrip-violations
         {:sent (.getBytes sent "UTF-8")
          :put-status (:status put)
          :put-env (json ctx put)
          :get-status (:status got)
          :get-ctype ((:ctype ctx) got)
          :got (.getBytes (str ((:text ctx) got)) "UTF-8")
          :media-type "text/plain"})))))

(defn- purge-sweep-violations
  "The purge sweeper, watched rather than called: bytes that landed
  through the module's own door leave the disk after the row is
  deleted, on the schedule the engine declared.

  The disk is the ONLY observable here and that is the point — the
  metadata row survives the purge (it is the audited record) and a
  deleted attachment's bytes 404 whether the file is there or not, so
  a wire-only obligation would pass against a sweeper that never ran.
  attachments/stored-bytes? exists for this sentence."
  [ctx]
  (let [made (req ctx :post "/api/attachments"
                  {:name "conformance-purge.txt" :media_type "text/plain"})]
    (if (not= 201 (:status made))
      [(str "attachments: POST /api/attachments answered "
            (:status made) ", not 201")]
      (let [aid (last (str/split (:self (json ctx made)) #"/"))
            eng (:engine ctx)
            interval (long (opt ctx :purge-sweep-ms 60000))
            bound (+ 15000 (* 4 interval))]
        (req ctx :put (str "/api/attachments/" aid "/bytes")
             "the bytes a purge is owed")
        (if-not (attachments/stored-bytes? eng aid)
          [(str "attachments: " aid " has no bytes on disk after its PUT —"
                " the purge obligation has nothing to watch vanish")]
          (let [del (invoke-http ctx :attachment aid :delete nil)]
            (concat
             (when (not= 200 (:status del))
               [(str "attachments: delete answered " (:status del)
                     ", not 200: " (:body del))])
             (when-not (await-gone? bound #(attachments/stored-bytes? eng aid))
               [(str "attachments: the deleted attachment's bytes were still"
                     " on disk " bound "ms later — the purge sweeper is"
                     " running and its interval is " interval "ms")]))))))))

(def attachments
  {:module :attachments
   :obligations
   [(routes-mounted :attachments)
    (kind-collection :attachments :attachment)
    {:name :attachments/byte-round-trip
     :needs #{[:kind :attachment] [:route :attachments]}
     :run attachment-round-trip}
    ;; the running half (waymark-db9.8): deleted bytes vanish on a
    ;; SCHEDULE, so the obligation needs the elected sweeper to be
    ;; turning — and needs the kind and the route too, because it
    ;; puts real bytes through the module's own door first.
    {:name :attachments/purge-sweep
     :needs #{[:kind :attachment] [:route :attachments]
              [:surface :attachments-purge]}
     :run purge-sweep-violations}]})

;; ── webhooks ────────────────────────────────────────────────────────

(defn- eventful-kind
  "An application kind the walker can actually create — the event
  source a delivery obligation needs. Reads the STAGED row (memoized
  by the driver, and core's pack has already walked it), so choosing
  the kind costs nothing and choosing a kind whose create is refused
  is impossible."
  [ctx]
  (first (filter #(row-in-state ctx % (:initial (rdef ctx %)))
                 (app-kinds ctx))))

(defn- delivery-receipt-violations
  "The deliverer's whole promise in one obligation: a subscription
  created over the wire hears a NEW event at a real endpoint, and a
  revoked one never hears another.

  Both halves need a third party, which is why the driver hands a
  throwaway receiver through ctx (waymark10.test.suite): a webhook
  that is not delivered over HTTP to somebody else's socket is not a
  webhook. The wait is bounded by the deliverer's own poll interval
  — it wakes on the dispatcher and polls as a backstop — and the
  revoked half waits the same span for a delivery that must NOT
  arrive."
  [ctx]
  (if-some [kind (eventful-kind ctx)]
    (let [rcv (receiver! ctx)]
      (try
        (let [made (req ctx :post "/api/subscriptions"
                        {:url (:url rcv)
                         :kinds [(name kind)]
                         :description "waymark10 conformance"})
              sub (json ctx made)
              sub-id (last (str/split (str (:self sub)) #"/"))
              poll-ms (long (opt ctx :webhooks-poll-ms 2000))
              bound (+ 15000 (* 5 poll-ms))]
          (if (not= 201 (:status made))
            {:covered 0
             :violations [(str "webhooks: POST /api/subscriptions answered "
                               (:status made) ", not 201: " (:body made))]}
            (let [_ (fresh-row ctx kind (:initial (rdef ctx kind)))
                  hit (await-value bound #(first @(:hits rcv)))
                  body (some-> hit :body wire/read-json)
                  revoked (invoke-http ctx :subscription sub-id :revoke nil)
                  heard (count @(:hits rcv))]
              {:covered 1
               :violations
               (vec
                (concat
                 (if (nil? hit)
                   [(str "webhooks: a fresh " (name kind) " reached no"
                         " subscribed endpoint within " bound "ms — the"
                         " deliverer is running and polls every "
                         poll-ms "ms")]
                   (concat
                    (when (not= (name kind) (str (:kind body)))
                      [(str "webhooks: the delivered body names kind "
                            (pr-str (:kind body)) ", not the subscribed "
                            (name kind))])
                    (when (nil? (:action body))
                      [(str "webhooks: the delivered body carries no :action"
                            " — it is not a transition frame: "
                            (pr-str body))])
                    (when (nil? (:self body))
                      [(str "webhooks: the delivered body names no :self —"
                            " the receiver cannot follow it back")])))
                 (if (not= 200 (:status revoked))
                   [(str "webhooks: revoke by the subscription's own owner"
                         " answered " (:status revoked) ", not 200: "
                         (:body revoked))]
                   (when (not= "revoked" (str (:state (json ctx revoked))))
                     [(str "webhooks: revoke left the subscription in "
                           (pr-str (:state (json ctx revoked))))]))
                 (let [_ (fresh-row ctx kind (:initial (rdef ctx kind)))]
                   (when (await-value (+ 2000 (* 2 poll-ms))
                                      #(when (< heard (count @(:hits rcv)))
                                         true))
                     [(str "webhooks: a REVOKED subscription heard another"
                           " event — revoked is terminal, and the endpoint"
                           " was promised silence")]))))})))
        (finally ((:stop! rcv)))))
    {:covered 0 :violations []}))

(def webhooks
  {:module :webhooks
   :obligations
   [(kind-collection :webhooks :subscription)
    {:name :webhooks/delivery-receipt
     :needs #{[:kind :subscription] [:surface :webhooks-deliverer]}
     :run delivery-receipt-violations}]})

;; ── jobs ────────────────────────────────────────────────────────────

(defn- deferring-doors
  "Every [kind action threshold] an application kind declares a
  deferring bulk door on (`:bulk {:defer-over n}`). A pack has no
  resources vector of its own, so what it can prove about deferral is
  exactly what the application declared — and an application that
  declares none is told so by :covered rather than by a green run."
  [ctx]
  (into []
        (mapcat (fn [kind]
                  (keep (fn [a]
                          (let [b (:bulk a)]
                            (when (and (map? b) (:defer-over b))
                              [kind (:name a) (long (:defer-over b))])))
                        (machine/actions-seq (rdef ctx kind)))))
        (app-kinds ctx)))

(defn- defer!
  "Push one bulk call past its threshold. The ids name rows that do
  not exist, deliberately: `invoke/bulk!` answers the deferral marker
  the moment the count clears the threshold and looks at no id at
  all, so the door costs no staging — and the worker obligation gets
  a job whose every item refuses honestly, which still exercises the
  claim, the batches and the report."
  [ctx kind aname threshold]
  (req ctx :post (str "/api/" (:plural (rdef ctx kind)) "/-/" (name aname))
       {:ids (mapv #(str "waymark10-conformance-absent-" %)
                   (range (inc threshold)))}
       (merge (:walker-headers ctx)
              {"idempotency-key" (str (random-uuid))})))

(defn- deferral-door-violations
  "The 202 path, with no worker anywhere: a bulk call over its
  declared `:defer-over` answers 202 with the job envelope and a
  Location to watch it at.

  NOT surface-gated, and that is the point (waymark-db9.7): deferral
  is a property of what this engine ENROLLED, never of what it
  started. Every deferred-bulk call in this tree 202s through a bare
  handler nobody called start! on, so an obligation that waited for a
  running worker would have proved the door in exactly none of the
  suites that use it."
  [ctx]
  (let [doors (deferring-doors ctx)]
    {:covered (count doors)
     :violations
     (into []
           (mapcat
            (fn [[kind aname threshold]]
              (let [resp (defer! ctx kind aname threshold)
                    b (json ctx resp)
                    where (str (name kind) "." (name aname))]
                (if (not= 202 (:status resp))
                  [(str where ": a bulk call of " (inc threshold) " ids over"
                        " its declared :defer-over " threshold " answered "
                        (:status resp) ", not the 202 the deferral door"
                        " owes it: " (:body resp))]
                  (concat
                   (when (not= "job" (str (:kind b)))
                     [(str where ": the 202 envelope names kind "
                           (pr-str (:kind b)) ", not the job kind the"
                           " module enrolled")])
                   (when-not (str/starts-with?
                              (str (get-in resp [:headers "Location"]))
                              (str "/api/" (:plural (rdef ctx :job)) "/"))
                     [(str where ": the 202 carries Location "
                           (pr-str (get-in resp [:headers "Location"]))
                           " — there is nowhere to watch the job")]))))))
           doors)}))

(defn- deferral-seam-violations
  "The `:job` rdef still CARRIES the mint core knocks on.

  A scar, not a formality (waymark-db9.7). The door lives in the
  rdef's METADATA — `declaration/top-level-keys` is closed, so the
  jobs module stamps `seams/with-deferral` on its own declaration —
  and metadata is exactly what a rebuild drops silently. A future
  law-refresh path that reassembled rdefs without re-running the
  module's `:kinds` fn would leave a registry that looks complete,
  serves the job kind, renders the 202's envelope, and answers 503
  to every deferral. This obligation is one deref, and it is the only
  thing in the suite that would notice."
  [ctx]
  (when (nil? (seams/deferral (rdef ctx :job)))
    [(str "the assembled :job rdef carries no seams/deferral door —"
          " the kind is enrolled but core's bulk grammar has nothing"
          " to defer to, and every over-threshold call would 503")]))

(defn- worker-progress-violations
  "The worker, watched: a job it never was told about goes from
  :queued to :completed on its own, its progress accounts for every
  item, and the edge that started it was walked by the WORKER'S
  actor.

  That last check is the lease made visible. `:start` is worker-only
  and hidden — invoked by hand over the wire it 404s — so a queued
  job that reached :running did so through a claimed lease and
  nothing else in this process could have moved it. The batches are
  the progress: `:jobs-batch-size` items at a time, the lease renewed
  between them, and `done` = `total` at the end whatever each item
  answered."
  [ctx]
  (if-some [[kind aname threshold] (first (deferring-doors ctx))]
    (let [resp (defer! ctx kind aname threshold)
          env (json ctx resp)
          total (inc threshold)
          poll-ms (long (opt ctx :jobs-poll-ms 1000))
          bound (+ 20000 (* 20 poll-ms))]
      (if (not= 202 (:status resp))
        {:covered 0
         :violations [(str "jobs: the deferred call answered "
                           (:status resp) ", not 202 — there is no job"
                           " to watch: " (:body resp))]}
        (let [job-self (str (:self env))
              job-id (last (str/split job-self #"/"))
              done (await-value
                    bound
                    (fn []
                      (let [e (json ctx (req ctx :get job-self))]
                        (when (= "completed" (str (:state e))) e))))
              report (get-in done [:data :report])
              started (first (filter #(= :start (:action %))
                                     (transitions ctx :job job-id)))]
          {:covered 1
           :violations
           (vec
            (if (nil? done)
              [(str "jobs: " job-self " never reached :completed within "
                    bound "ms — the worker is running and polls every "
                    poll-ms "ms; it is at "
                    (pr-str (:state (json ctx (req ctx :get job-self)))))]
              (concat
               (when (not= total (get-in done [:data :progress :done]))
                 [(str "jobs: the completed job's progress is "
                       (pr-str (get-in done [:data :progress]))
                       " — every one of its " total " items should be"
                       " accounted for")])
               (when (nil? report)
                 [(str "jobs: the completed job persisted no :report —"
                       " the artifact is the worker's last act before"
                       " :complete fires")])
               (when (and report (not= total (:total report)))
                 [(str "jobs: the report totals " (pr-str (:total report))
                       " of " total " items")])
               (when (and report
                          (not= total (+ (long (:succeeded report 0))
                                         (long (:refused report 0))
                                         (long (:failed report 0)))))
                 [(str "jobs: the report's outcomes do not add up to its"
                       " own total: " (pr-str report))])
               (when (nil? started)
                 [(str "jobs: the completed job logged no :start edge —"
                       " nothing claimed a lease on it")])
               (when (and started
                          (not= (:id jobs/worker-actor)
                                (get-in started [:actor :id])))
                 [(str "jobs: the :start edge was walked by "
                       (pr-str (get-in started [:actor :id]))
                       ", not the worker actor "
                       (pr-str (:id jobs/worker-actor)))]))))})))
    {:covered 0 :violations []}))

(def jobs
  {:module :jobs
   :obligations
   [(kind-collection :jobs :job)
    {:name :jobs/deferral-door
     :needs #{[:kind :job]}
     :run deferral-door-violations}
    {:name :jobs/deferral-seam
     :needs #{[:kind :job]}
     :run deferral-seam-violations}
    {:name :jobs/worker-progress
     :needs #{[:kind :job] [:surface :jobs-worker]}
     :run worker-progress-violations}]
   ;; NOT here, and recorded rather than pending: the elected ORPHAN
   ;; sweeper. Its promise — a dead claimant's :running job returns to
   ;; the queue — is only observable on a job no live worker will
   ;; steal first, and `run-once!` claims every queued AND running job
   ;; it can see. In production the two live in different processes
   ;; (the sweeper is elected, the worker deliberately is not); in one
   ;; started engine they race, and an obligation that owned the race
   ;; would be tuning dressed as a proof. batch_f_jobs_test drives the
   ;; sweep directly and under real election, in a process with no
   ;; worker in it — see waymark-db9.9.
   })

(def worksheet
  {:module :worksheet
   :obligations [(routes-mounted :worksheet)
                 (kind-collection :worksheet :worksheet)]})

(def capabilities
  {:module :capabilities
   :obligations [(kind-collection :capabilities :capability)]})

(def dashboard
  {:module :dashboard
   :obligations [(kind-collection :dashboard :saved_view)
                 (kind-collection :dashboard :dashboard)
                 (kind-collection :dashboard :dashboard_slot)]})

(def seasons  {:module :seasons  :obligations [(routes-mounted :seasons)]})
(def mirror   {:module :mirror   :obligations [(routes-mounted :mirror)]})
(def openapi  {:module :openapi  :obligations [(routes-mounted :openapi)]})
(def ui       {:module :ui       :obligations [(routes-mounted :ui)]})

;; ── mcp ─────────────────────────────────────────────────────────────
;;
;; The MCP surface owes four promises beyond its routes being mounted,
;; and every one of them is proved END TO END: a JSON-RPC message goes
;; in at /api/-/mcp and a tool result comes out, because a unit test of
;; the tool layer would prove the half that was never in doubt. The
;; grant this pack mints, accepts and revokes is core's own kind, so
;; these obligations hold on an engine with no application kinds at all
;; — which is exactly the engine an integrator assembles first.

(def ^:private mcp-tool-names
  #{"waymark_discover" "waymark_schema" "waymark_query"
    "waymark_get" "waymark_invoke" "waymark_history"
    ;; the seventh fixed tool (waymark-pywy.3): generic, still no
    ;; route of its own
    "waymark_resolve"
    ;; the in-flight and held reads (tickets 524a4705, 14cbd2f4)
    "waymark_in_flight" "waymark_held" "waymark_inbox"
    ;; the sitter's checkpoint (ticket e52f6cd8)
    "waymark_checkpoint"
    ;; the eighth fixed tool (spec-seat.md R-12.14): how ONE session of
    ;; a person's connector becomes a seat's sitter, by the key in its
    ;; instructions — fixed for every caller, because a list that only
    ;; showed it to a keyed session would leak which seats exist
    "waymark_sit"
    ;; the two power tools (waymark-912p): the Gate door's MCP
    ;; surface, fixed for every caller — what a grant admits is read
    ;; through waymark_powers, never appended to this list
    "waymark_powers" "waymark_power"
    ;; the pursuit tool (GRAIL 3/3): a goal reached through ordinary
    ;; invokes under the caller's own grant — fixed for every caller
    "waymark_pursue"})

(defn- mcp-rpc
  "One JSON-RPC message at the MCP door, as whichever principal the
  headers name. → the parsed body."
  [ctx headers method params]
  (json ctx (req ctx :post "/api/-/mcp"
                 (cond-> {:jsonrpc "2.0" :id 1 :method method}
                   params (assoc :params params))
                 headers)))

(defn- mcp-call
  "One tools/call, unwrapped to what the MODEL would see: whether the
  tool refused, and the JSON it handed back."
  [ctx headers tool args]
  (let [body (mcp-rpc ctx headers "tools/call"
                      {:name tool :arguments (or args {})})
        out (:result body)
        text (get-in out [:content 0 :text])]
    {:refused? (boolean (:isError out))
     :rpc-error (:error body)
     :text text
     :value (when text (try (wire/read-json text) (catch Exception _ nil)))}))

(defn- id-of [self] (last (str/split (str self) #"/")))

(defn- mint-grant!
  "A grant over one kind, offered to one audience — core's own door,
  used as a fixture. → its id, or nil when the mint refused (which is
  itself reported by the obligation that asked)."
  [ctx audience kind]
  (let [made (req ctx :post "/api/grants"
                  {:audience audience
                   :scope [{:kind (name kind) :actions []}]})]
    (when (= 201 (:status made))
      (id-of (:self (json ctx made))))))

(defn- mcp-handshake-violations
  "initialize answers a protocol version, declares the tools
  capability, and hands over instructions that say the untrusted-input
  sentence out loud — the spec's prompt-injection punt is a punt about
  MITIGATION, never about saying so."
  [ctx]
  (let [r (:result (mcp-rpc ctx nil "initialize"
                            {:protocolVersion "2025-06-18"
                             :capabilities {}
                             :clientInfo {:name "conformance" :version "1"}}))
        instructions (str (:instructions r))]
    (cond-> []
      (not= "2025-06-18" (:protocolVersion r))
      (conj (str "initialize: a version this server supports must be echoed, got "
                 (pr-str (:protocolVersion r))))
      (nil? (:tools (:capabilities r)))
      (conj "initialize: the tools capability is not declared")
      (nil? (:serverInfo r))
      (conj "initialize: no serverInfo — a client cannot name what it connected to")
      (not (str/includes? (str/lower-case instructions) "untrusted"))
      (conj (str "initialize: the instructions never call row data untrusted "
                 "input — the one sentence the spec asks this surface to carry"))
      ;; an unknown revision must not be a refusal: MCP's next release
      ;; would otherwise be a waymark outage
      (nil? (:protocolVersion
             (:result (mcp-rpc ctx nil "initialize"
                               {:protocolVersion "2099-01-01"}))))
      (conj "initialize: an unknown protocol version was refused rather than negotiated"))))

(defn- mcp-six-tools-violations
  "tools/list is EXACTLY the fixed tools — the spec's six,
  waymark_pursue, waymark_resolve, waymark_sit, and the two power
  tools — for every
  caller. The
  design decision stands and has hardened: the list does NOT grow
  with the law, so an engine with fifty kinds advertises exactly what
  an engine with one does, and since waymark-912p it does not grow
  with the leash either — what a grant admits is read live through
  waymark_powers, never appended here (the appended tail was the
  reason a mid-conversation approval waited on the client honouring
  tools/list_changed). Any extra name is a leak; a Gate tool name
  among them is the old projection come back."
  [ctx]
  (let [tools (:tools (:result (mcp-rpc ctx nil "tools/list" nil)))
        names (into #{} (map :name) tools)
        extras (vec (sort (remove mcp-tool-names names)))]
    (cond-> []
      (not (every? names mcp-tool-names))
      (conj (str "tools/list: the fixed tools must all be advertised "
                 (vec (sort mcp-tool-names)) ", got " (vec (sort names))))
      (seq extras)
      (conj (str "tools/list: the list is static — nothing is appended "
                 "for any caller (waymark-912p) — got " extras
                 (if (every? #(str/includes? % "__") extras)
                   " (server tools projected onto the list: the retired tail)"
                   " (names outside the fixed set)")))
      (some #(not= "object" (get-in % [:inputSchema :type])) tools)
      (conj "tools/list: every tool needs an object inputSchema a client can fill")
      (not= (count tools) (count names))
      (conj "tools/list: a tool name is advertised twice"))))

(defn- mcp-concealment-violations
  "The product thesis, checked: the surface an agent discovers is its
  GRANT'S PROJECTION. A leash over one kind is minted, accepted by its
  audience, and worn — and the kinds that leash never named are not
  refused to the agent, they are ABSENT from discover, which is
  router.clj's posture inherited rather than re-implemented."
  [ctx]
  ;; `own` is READ OFF THE REGISTRY (spec-decision-kind seam 2), never
  ;; enumerated here: a kind whose own-surface rides every named
  ;; principal's request is not concealed by a narrow leash and would
  ;; make this probe test nothing.
  (let [own (:own-surface-kinds ctx #{})
        granted (or (first (app-kinds ctx)) :role)
        hidden (first (sort (remove #(or (= granted %) (own %))
                                    (:registry-kinds ctx))))
        audience "mcp-scope-probe"]
    (if (nil? hidden)
      []
      (if-some [gid (mint-grant! ctx audience granted)]
        (let [as-audience {"x-waymark-principal" audience
                           "x-waymark-actor-type" "agent"}
              accepted ((:invoke ctx) :grant gid :accept {} {:headers as-audience})
              scoped (assoc as-audience "x-waymark-grant" gid)]
          (if (not= 200 (:status accepted))
            [(str "mcp: the audience could not accept its own grant ("
                  (:status accepted) ") — the concealment probe never got a leash")]
            (let [{:keys [refused? value]} (mcp-call ctx scoped "waymark_discover" {})
                  kinds (set (:kinds value))]
              (cond-> []
                refused?
                (conj (str "waymark_discover refused a scoped agent: " (:text value)))
                (not (contains? kinds (name granted)))
                (conj (str "waymark_discover: the granted kind " (name granted)
                           " is missing from a leash that names it — got "
                           (vec (sort kinds))))
                (contains? kinds (name hidden))
                (conj (str "waymark_discover: " (name hidden)
                           " is not in this grant and must be ABSENT, not"
                           " refused — concealment is the router's posture"
                           " and MCP inherits it"))))))
        [(str "mcp: minting a grant over " (name granted)
              " refused — the concealment probe has no leash to wear")]))))

(defn- mcp-confirm-violations
  "The dangerous verb's price. `grant.revoke` declares safety.confirm
  with a consequence sentence, so the sentence is read off the row's
  own envelope — through waymark_get, as an agent would — and echoing
  it is what makes the call run. Echoing something else does not, and
  neither does echoing nothing: the gate compares exactly, because a
  gate that accepts a paraphrase is a gate a model talks its way
  through."
  [ctx]
  (if-some [gid (mint-grant! ctx "mcp-confirm-probe"
                             (or (first (app-kinds ctx)) :role))]
    (let [env (:value (mcp-call ctx nil "waymark_get" {:kind "grant" :id gid}))
          sentence (get-in env [:actions :revoke :display :description])
          invoke (fn [args] (mcp-call ctx nil "waymark_invoke"
                                      (merge {:kind "grant" :id gid
                                              :action "revoke"} args)))]
      (if (str/blank? (str sentence))
        [(str "mcp: grant " gid " advertises no consequence sentence for revoke"
              " — there is no confirm gate to prove")]
        (let [bare (invoke {})
              wrong (invoke {:acknowledge "yes, do it"})
              echoed (invoke {:acknowledge sentence})]
          (cond-> []
            (not (:refused? bare))
            (conj "waymark_invoke ran a safety.confirm action with no acknowledge")
            (not (str/includes? (str (:text bare)) sentence))
            (conj (str "waymark_invoke's confirm refusal does not carry the "
                       "sentence it is asking for — an agent cannot echo what "
                       "it was not told: " (:text bare)))
            (not (:refused? wrong))
            (conj (str "waymark_invoke accepted " (pr-str "yes, do it")
                       " for a consequence sentence — the gate must compare"
                       " exactly, or it is decoration"))
            (:refused? echoed)
            (conj (str "waymark_invoke refused the exact consequence sentence: "
                       (:text echoed)))
            (and (not (:refused? echoed))
                 (not= "revoked" (:state (:value echoed))))
            (conj (str "waymark_invoke echoed the sentence but the row is "
                       (pr-str (:state (:value echoed))) ", not revoked"))))))
    ["mcp: minting a grant refused — the confirm gate has nothing to prove on"]))

(defn- mcp-refusal-violations
  "A refusal is TOOL OUTPUT, and it is the ENGINE'S refusal. The guard
  narrated on the envelope as unavailable must be the guard's sentence
  the tool hands the model — same words, not a re-narration, and never
  a bare protocol error, because an agent learns from the first and
  nothing from the second."
  [ctx]
  (if-some [gid (mint-grant! ctx "mcp-refusal-probe"
                             (or (first (app-kinds ctx)) :role))]
    (let [env (:value (mcp-call ctx nil "waymark_get" {:kind "grant" :id gid}))
          narrated (get-in env [:unavailable :expire :reason])
          {:keys [refused? value rpc-error]}
          (mcp-call ctx nil "waymark_invoke"
                    {:kind "grant" :id gid :action "expire"})]
      (cond-> []
        (str/blank? (str narrated))
        (conj (str "grant " gid " narrates no unavailable expire — the "
                   "refusal obligation has nothing to compare against"))
        rpc-error
        (conj (str "waymark_invoke answered a JSON-RPC error where a refusal "
                   "belonged: " (pr-str rpc-error)))
        (not refused?)
        (conj "waymark_invoke ran a guard-refused action and called it success")
        (and (seq (str narrated)) (not= narrated (:detail value)))
        (conj (str "the tool's refusal " (pr-str (:detail value))
                   " is not the guard's own sentence " (pr-str narrated)))
        (nil? (:status value))
        (conj "the tool's refusal is not a problem document — no status")))
    ["mcp: minting a grant refused — the refusal obligation has no row"]))

(defn- mcp-obligation [name' run]
  {:name name' :needs #{[:route :mcp]} :run run})

(def mcp
  {:module :mcp
   :obligations
   [(routes-mounted :mcp)
    (mcp-obligation :mcp/handshake mcp-handshake-violations)
    (mcp-obligation :mcp/six-tools mcp-six-tools-violations)
    (mcp-obligation :mcp/grant-projected-discovery mcp-concealment-violations)
    (mcp-obligation :mcp/confirm-gate mcp-confirm-violations)
    (mcp-obligation :mcp/refusals-are-the-engines mcp-refusal-violations)]})

;; ── realtime ────────────────────────────────────────────────────────

(defn- presence-ttl-violations
  "Presence is EPHEMERAL, and this is the sentence that means it: a
  heartbeat reaches the board, and then — with nobody beating again —
  three missed intervals take it off, on the registry's own clock.

  The board is read from the running registry's own snapshot rather
  than from the SSE stream: what is under test is the sweep, not the
  wire format, and a stream would need a reader thread to hold the
  connection open for the whole eviction window. The reporter is a
  principal of this obligation's own, never the walker, because the
  walker is GETting rows all through this suite and every one of
  those reads is itself a heartbeat (presence/read!) — an entry that
  keeps re-reporting can never be watched to expire."
  [ctx]
  (let [reg (surface ctx :presence)
        pid "waymark10-conformance-gazer"
        headers {"x-waymark-principal" pid "x-waymark-actor-type" "human"}
        hb (long (opt ctx :presence-heartbeat-ms 15000))
        on-board? (fn []
                    (some #(= pid (get-in % [:principal :id]))
                          (presence/snapshot reg (constantly true))))
        beat (req ctx :post "/api/-/presence" {:self "/api/members"} headers)]
    (if (not= 204 (:status beat))
      [(str "realtime: POST /api/-/presence answered " (:status beat)
            ", not the 204 the door owes any named principal: "
            (:body beat))]
      (concat
       (when-not (await-value (+ 5000 hb) on-board?)
         [(str "realtime: a heartbeat for " pid " never reached the"
               " presence board — the registry is running and the beat"
               " was accepted")])
       (when-not (await-gone? (+ 5000 (* 6 hb)) on-board?)
         [(str "realtime: " pid " was still on the board " (* 6 hb)
               "ms after its last heartbeat — three missed beats at "
               hb "ms evict, and the sweep runs on the same clock")])))))

(defn- curtain-verdict-violations
  "The curtain's verdict is BOUND: a draw committed over the wire is
  honored by the shared cache within its declared TTL, and so is the
  reopening.

  Two things ride on this one wait. The invalidation wire (the
  curtain's consumer on the events dispatcher) should make it
  immediate; the TTL is the backstop that holds when the wire is
  lost. Waiting the TTL out proves the BOUND — the promise the
  engine's :curtain-ttl-ms actually makes — without pretending to
  know which of the two delivered it, which is the honest claim for
  a suite that cannot cut a wire.

  The member is minted here and curtained by its own hand: the
  own-hand guard refuses system actors first, whatever roles they
  carry, so the walker cannot draw this curtain and no shortcut
  around the real door exists."
  [ctx]
  (let [cur (surface ctx :curtain)
        made (req ctx :post "/api/members"
                  {:display "Conformance Curtain" :actor_type "human"})]
    (if (not= 201 (:status made))
      [(str "realtime: POST /api/members answered " (:status made)
            ", not 201 — the curtain obligation has nobody to draw: "
            (:body made))]
      (let [mid (last (str/split (str (:self (json ctx made))) #"/"))
            headers {"x-waymark-principal" mid "x-waymark-actor-type" "human"}
            ttl (long (opt ctx :curtain-ttl-ms 2000))
            bound (+ 5000 (* 3 ttl))
            warm (curtain/curtained? cur mid)
            drew (invoke-http ctx :member mid :draw_curtain nil
                              {:headers headers})]
        (concat
         (when warm
           [(str "realtime: a member born with no curtain reads as"
                 " curtained — the lookup fails closed and every board"
                 " in this engine is silent")])
         (if (not= 200 (:status drew))
           [(str "realtime: draw_curtain by the member's own hand answered "
                 (:status drew) ", not 200: " (:body drew))]
           (concat
            (when-not (await-value bound #(curtain/curtained? cur mid))
              [(str "realtime: a committed draw was not honored within "
                    bound "ms — the invalidation wire should be immediate"
                    " and the " ttl "ms cache is the backstop")])
            (let [opened (invoke-http ctx :member mid :open_curtain nil
                                      {:headers headers})]
              (concat
               (when (not= 200 (:status opened))
                 [(str "realtime: open_curtain answered "
                       (:status opened) ", not 200: " (:body opened))])
               (when-not (await-gone? bound #(curtain/curtained? cur mid))
                 [(str "realtime: a committed OPEN was not honored within "
                       bound "ms — a curtain that cannot be reopened is a"
                       " one-way door, and the same bound governs both"
                       " directions")]))))))))))

(def realtime
  {:module :realtime
   :obligations
   [(routes-mounted :realtime)
    {:name :realtime/presence-ttl
     :needs #{[:surface :presence]}
     :run presence-ttl-violations}
    {:name :realtime/curtain-verdict-bound
     :needs #{[:kind :member] [:surface :curtain]}
     :run curtain-verdict-violations}]
   ;; NOT here, and it is not a pending: live collab's OT. Collab has
   ;; no lifecycle hook at all — its rooms are an atom on the engine
   ;; and its door is a websocket over a DRAFT row, which is core —
   ;; so there is no [:surface k] to gate an obligation on, and a
   ;; conformance driver that spoke websockets would be a second
   ;; client library. batch_d_ot_test and batch_d_collab_test hold it,
   ;; and the seam says why they must: a running surface is a fact
   ;; about a process, and collab is not one.
   })

;; ── law sweep (waymark-442.3) ───────────────────────────────────────
;;
;; What this obligation can prove and what it cannot, said plainly. It
;; cannot stage a HOLD: a hold is two boots of two different codebases
;; against one database, and a conformance driver has one process and
;; one classpath. So the availability-drift proof — a guard tree that
;; moved, a row that flips — lives in waymark10.law-sweep-test, which
;; boots twice on purpose (the batch-C overlay suite's own shape).
;;
;; What lives HERE is the door's contract, which is exactly the half
;; that must hold on every engine that assembles the module: a row
;; that is not a proposal REFUSES rather than reporting nonsense, a
;; row that is one reports a well-formed sweep, and a definition that
;; does not exist is a 404 like any other row. Every app suite runs in
;; :promote mode, so the refusal branch is the one they exercise —
;; and that branch is the one a proposer hits by mistake.

(defn- sweep-report-violations
  "One sweep document, graded against its own promises: the header
  agrees with the row it swept, the totals agree with the findings,
  every finding names one of the four classes, and an availability
  finding names an action the kind actually declares."
  [ctx self b]
  (let [d (:data b)
        findings (:findings d)
        by-class (frequencies (map :class findings))
        kind (keyword (:target_kind d))
        declared (into #{} (map (comp name key))
                       (:actions (rdef ctx kind)))]
    (into []
          (remove nil?)
          (concat
           [(when (not= "law_sweep" (:kind b))
              (str "law-sweep: " self "/sweep answered kind "
                   (pr-str (:kind b)) ", not law_sweep"))
            (when-not (seq (:notes d))
              (str "law-sweep: " self "/sweep reported no notes — the"
                   " snapshot, the principal and the adoption posture are"
                   " what keep the findings from being read as totality"))
            (when (< (:of d 0) (:scanned d 0))
              (str "law-sweep: " self "/sweep scanned " (:scanned d)
                   " of " (:of d) " rows, which is more than there are"))
            (when-not (= (boolean (:truncated d))
                         (< (:scanned d 0) (:of d 0)))
              (str "law-sweep: " self "/sweep says truncated="
                   (pr-str (:truncated d)) " over " (:scanned d) " of "
                   (:of d) " rows"))
            (when (not= (count findings)
                        (reduce + 0 (vals (:totals d))))
              (str "law-sweep: " self "/sweep totals " (pr-str (:totals d))
                   " do not add up to " (count findings) " findings"))]
           (map (fn [[c n]]
                  (when (not= n (get-in d [:totals (keyword c)]))
                    (str "law-sweep: " self "/sweep counted " n " "
                         c " findings but totalled "
                         (pr-str (get-in d [:totals (keyword c)])))))
                by-class)
           (map (fn [f]
                  (cond
                    (not (contains? #{"schema" "availability" "state" "derivation"
                                      "document_type_drift"}
                                    (str (:class f))))
                    (str "law-sweep: a finding of class " (pr-str (:class f))
                         " — the report's classes are schema, availability,"
                         " state, derivation and document_type_drift")

                    (and (= "availability" (str (:class f)))
                         (not (contains? declared
                                         (str (get-in f [:detail :action])))))
                    (str "law-sweep: an availability finding names action "
                         (pr-str (get-in f [:detail :action])) " on "
                         (:target_kind d) ", which declares "
                         (pr-str (vec (sort declared))))))
                findings)))))

(defn- law-sweep-violations
  "Every definition row this engine holds, asked what promoting it
  would do."
  [ctx]
  ;; the first page, and deliberately no query string: the driver's
  ;; `req` puts the uri where reitit reads a PATH, so a `?` here would
  ;; not narrow the page — it would stop matching the route. One page
  ;; of definition rows is enough for a door contract; every row on it
  ;; owes the same answer.
  (let [coll (json ctx (req ctx :get "/api/definitions"))
        items (get-in coll [:data :items])
        missing (req ctx :get "/api/definitions/no-such-definition/sweep")]
    (into (if (= 404 (:status missing))
            []
            [(str "law-sweep: the sweep door answered " (:status missing)
                  " for a definition that does not exist, not 404")])
          (mapcat
           (fn [item]
             (let [self (:self item)
                   row (json ctx (req ctx :get self))
                   proposal? (contains? #{"proposed" "piloted"} (str (:state row)))
                   resp (req ctx :get (str self "/sweep"))
                   b (json ctx resp)]
               (cond
                 (and (not proposal?) (not= 409 (:status resp)))
                 [(str "law-sweep: " self " is in state " (pr-str (:state row))
                       " and its sweep door answered " (:status resp)
                       ", not 409 — a sweep compares a PROPOSAL to the served"
                       " law, and there is no proposal here")]

                 (not proposal?) []

                 (not= 200 (:status resp))
                 [(str "law-sweep: " self " is a proposal and its sweep door"
                       " answered " (:status resp) ": " (pr-str ((:text ctx) resp)))]

                 :else (sweep-report-violations ctx self b))))
           items))))

(def law-sweep
  {:module :law-sweep
   :obligations
   [(routes-mounted :law-sweep)
    {:name :law-sweep/proposal-or-refusal
     :needs #{[:route :law-sweep] [:kind :definition]}
     :run law-sweep-violations}]})

;; ── the belief layer ────────────────────────────────────────────────
;;
;; The hypothesis obligation rode the feed's pack until the feed was
;; retired (2026-09). It never read the feed: a hypothesis is a claim
;; with a number on it, folded from typed findings, and the pack below
;; proves the number from the wire.

(defn- finder-headers []
  {"x-waymark-principal" (str "conformance-finder-"
                              (subs (str (random-uuid)) 0 8))
   "x-waymark-actor-type" "agent"})

(defn- make-insight!
  "One finding, through its own create door, as the finder."
  [ctx hs body]
  (let [resp (req ctx :post (str "/api/" (:plural (rdef ctx :insight)))
                  body hs)]
    {:status (:status resp) :doc (json ctx resp)}))

(defn- refused-guard
  "The guard a 409 named, or nil for anything that is not a guard
  refusal — the same read `wire-verdict` makes, at one claim's scale.
  Takes the {:status :doc} shape the makers here answer."
  [{:keys [status doc]}]
  (when (and (= 409 status)
             (str/ends-with? (str (:type doc)) "guard-refused"))
    (keyword (str (:guard doc)))))

(defn- leash!
  "One grant over one kind's named doors, offered to an agent and
  accepted by it → the headers that present it, or nil when the mint
  or the acceptance refused.

  Every claim below about what an agent may not do is made by an agent
  HOLDING a leash, because an unleashed agent is already answered 404
  by the router's default deny and that proves nothing about any wall."
  ([ctx audience kind actions]
   (leash! ctx audience [{:kind (name kind) :actions actions}]))
  ;; …and the whole SCOPE, for a leash that has to cover more than one
  ;; kind: a request presents exactly one X-Waymark-Grant.
  ([ctx audience scope]
   (let [hs {"x-waymark-principal" audience "x-waymark-actor-type" "agent"}
         made (req ctx :post "/api/grants"
                   {:audience audience :scope scope})
         gid (when (= 201 (:status made)) (id-of (:self (json ctx made))))
         took (when gid ((:invoke ctx) :grant gid :accept {} {:headers hs}))]
     (when (= 200 (:status took)) (assoc hs "x-waymark-grant" gid)))))

;; ── the belief layer (waymark-bug, docs/spec-hypotheses.md) ─────────
;;
;; THE LAST OBLIGATION IN THE PACK, and the ordering rule that put
;; every writer below the readers puts this one below all of them: it
;; mints a hypothesis, a second hypothesis the door refuses, and a
;; typed finding, and then it RUNS THE NIGHTLY FOLD — a pass over
;; every hypothesis and every finding in the store. Run higher, its
;; rows would be in the decks the counting obligations size and its
;; fold would be rewriting rows the crown obligations are reading.
;;
;; It ends with its belief AFFIRMED rather than left standing, which
;; is this pack's usual closing courtesy read one kind over: an
;; affirmed hypothesis is answered, so `not-a-second-belief` stops
;; counting it and the next run of this obligation asks a clean
;; question.
;;
;; NO CARD CLAIM. A hypothesis is `:nav :secondary` (`value`'s own
;; reason: a belief is permanently open, so a primary one would card
;; in do-now forever), so nothing here reads the feed at all. What
;; the reading does with a posterior is the driver's brief, which is
;; a shell script and not a projection this suite can judge.

(defn- hypo!
  "One belief, through its own create door, as the reader handed in."
  [ctx hs body]
  (let [resp (req ctx :post (str "/api/" (:plural (rdef ctx :hypothesis)))
                  body hs)]
    {:status (:status resp) :doc (json ctx resp)}))

(defn- posterior-of
  "The number on a hypothesis document, as a double — the wire carries
  an exact decimal and every comparison below is an inequality."
  [doc]
  (some-> (get-in doc [:data :posterior]) double))

(defn- hypothesis-violations
  "A belief is born a guess and says so, carries a number NO DOOR CAN
  SET, folds that number from the typed findings that cite what it is
  about, refuses a second belief of the same shape about the same
  thing, KEEPS WHAT ITS WORDING DOOR WAS NOT TOLD, and is answered by
  somebody other than whoever noticed it — from the wire, in that
  order.

  THE WORDING DOOR'S HALF IS AN INCIDENT WRITTEN DOWN (waymark-ilf,
  journal 3d37ddeb): a reading restated a live belief with a corrected
  `claim` alone, the door nulled the `about` it was not sent, and the
  refold that runs on that door cut the row's only atom loose in the
  same breath — 0.5522 back to the prior, and nothing in the answer
  said an atom had gone. Three claims stand here now: a restate that
  omits a field keeps it, a restate that EMPTIES `about` is refused by
  name, and a restate that narrows it warns with the numbers before it
  runs. The warning is deliberately not acknowledged, so this
  obligation hands the row on exactly as it found it.

  THE ATOM CITES THE HYPOTHESIS ITSELF, which is the direct link a
  reading writes when it wants a finding on the belief rather than on
  its subject. It is used here rather than the subject-overlap arm for
  one mechanical reason and one honest one: a fresh hypothesis's own
  address is an offer triple nothing else in this pack has ever
  written, so `one-live-finding-per-offer` cannot refuse it off
  any other finding's rows — and it is the arm the backfill re-pass
  will lean on hardest, so it is the one worth watching work.

  It reports `:covered`, because an engine with no hypothesis kind has
  nothing to find and should say so rather than pass quietly."
  [ctx]
  (let [hs (finder-headers)
        who (get hs "x-waymark-principal")
        plural (:plural (rdef ctx :hypothesis))
        subject (str "/api/hypotheses/" (subs (str (random-uuid)) 0 8))
        claim (str "Somebody in this house means to do the thing "
                   (subs (str (random-uuid)) 0 8))
        ;; 0. THE STRUCTURAL WALL, AND IT IS NOT A GUARD. The derived
        ;; fields and the four-eyes stamp are absent from
        ;; `:create-schema`, so a body naming them does not get judged
        ;; and ignored — it is REFUSED at the schema, by name, before
        ;; any guard runs. That is what "there is no door to refuse
        ;; at" means when you knock on it (fork (g)).
        ;; `evidence_weight` rides this body since waymark-4t9: slice 3
        ;; added two more engine-written numbers, and the claim being
        ;; proved is about the WHOLE derived set rather than about the
        ;; posterior in particular — a field added to that set without
        ;; being kept out of `:create-schema` is exactly the mistake
        ;; this assertion exists to catch.
        strays (hypo! ctx hs {:claim claim :shape "intent"
                              :about [subject] :prior 0.1M
                              :posterior 0.99M
                              :evidence_weight 9.0M
                              :observed_by "somebody-else"})
        stray-errors (set (keys (:errors (:doc strays))))
        born (hypo! ctx hs {:claim claim :shape "intent"
                            :about [subject] :prior 0.1M})
        id (some-> (:doc born) :self id-of)
        self (str "/api/" plural "/" id)
        v (cond-> []
            (not= 422 (:status strays))
            (conj (str "belief: a create body naming posterior and"
                       " observed_by was answered " (:status strays)
                       " — those fields are the engine's, and the create"
                       " schema is closed so that saying otherwise is a"
                       " refusal rather than a silent overwrite"))

            (not= #{:posterior :evidence_weight :observed_by} stray-errors)
            (conj (str "belief: the refusal named " (pr-str stray-errors)
                       " — it must name EVERY one of them: the posterior a"
                       " door may not set, the weight of the evidence behind"
                       " it (waymark-4t9), and the four-eyes stamp a body may"
                       " not claim"))

            (not= 201 (:status born))
            (conj (str "belief: a reading could not write down what it noticed ("
                       (:status born) " " (pr-str (:doc born)) ")")))]
    (if (nil? id)
      {:covered 0 :violations v}
      (let [d (:doc born)
            p0 (posterior-of d)
            v (cond-> v
                (not= "observed" (str (:state d)))
                (conj (str "belief: a belief nobody's hand is on was born "
                           (pr-str (str (:state d)))
                           " — a birth reads as a guess or the state cannot"
                           " speak its own standing"))

                (not (str/includes? (str (:summary d)) "Observed"))
                (conj (str "belief: the hypothesis summary does not say its"
                           " standing (" (pr-str (str (:summary d))) ")"))

                (not= who (str (get-in d [:data :observed_by])))
                (conj (str "belief: observed_by is "
                           (pr-str (str (get-in d [:data :observed_by])))
                           " and the reading was " (pr-str who)
                           " — the four-eyes field is the engine's stamp,"
                           " never a body's"))

                ;; …AND THE ROW CARRIES THE FOLD INSTEAD. A belief with
                ;; no atoms stands exactly at its prior, which is the
                ;; whole of what the arithmetic can honestly say about
                ;; a claim nothing has fed.
                (or (nil? p0) (> (Math/abs (- p0 0.1)) 0.001))
                (conj (str "belief: a fresh belief with a prior of 0.1 stands at "
                           (pr-str p0)
                           " — the posterior is a cache of an arithmetic, and"
                           " a belief with no atoms stands at its prior"))

                (not= 0 (get-in d [:data :atom_count]))
                (conj (str "belief: a fresh belief reports "
                           (pr-str (get-in d [:data :atom_count]))
                           " atom(s) and nothing has been published about"
                           " it yet")))
            twin (hypo! ctx hs {:claim (str claim ", said again")
                                :shape "intent" :about [subject] :prior 0.1M})
            v (cond-> v
                (not= :not-a-second-belief (refused-guard twin))
                (conj (str "belief: a second intent belief about the same row"
                           " was not refused by name ("
                           (:status twin) " "
                           (pr-str (refused-guard twin))
                           ") — two beliefs about one thing split their"
                           " evidence and neither moves"))

                (not (str/includes? (str (:detail (:doc twin))) (str id)))
                (conj (str "belief: not-a-second-belief did not name the"
                           " standing row it refused for ("
                           (pr-str (str (:detail (:doc twin)))) ")")))
            atom' (make-insight!
                   ctx hs {:finding (str "He brought up " claim
                                         " with nobody asking")
                           :evidence [self]
                           :offer_kind "hypothesis"
                           :offer_id id
                           :offer_action "still_stands"
                           :evidence_type "unprompted_mention"
                           :solicited false})
            v (cond-> v
                (not= 201 (:status atom'))
                (conj (str "belief: a typed finding could not cite a belief"
                           " directly (" (:status atom') " "
                           (pr-str (:doc atom')) ") — the address IS the"
                           " link, and a reading has no other way to hang"
                           " an atom on a claim")))
            ;; …AND THE BELIEF ALREADY KNOWS, BEFORE ANY CLOCK RUNS
            ;; (waymark-2ozr). The nightly pass answers for DECAY; a
            ;; new atom is not a clock. A reading publishes a finding
            ;; and reads the belief back in the same breath, and the
            ;; miss this assertion exists for was invisible precisely
            ;; because a belief somebody had restated a minute later
            ;; showed the atom while one folded an hour earlier did
            ;; not — same finding, same address, two rows, and the
            ;; difference was WHEN each was last written.
            landed (json ctx (get-env ctx :hypothesis id))
            v (cond-> v
                (not= 1 (get-in landed [:data :atom_count]))
                (conj (str "belief: a belief reports "
                           (pr-str (get-in landed [:data :atom_count]))
                           " atom(s) immediately after a typed finding cited"
                           " it — the finding's own write must refold the"
                           " beliefs it feeds, or the cached fold answers for"
                           " the last time somebody happened to touch the row"
                           " instead of for the evidence"))

                (and (some? (posterior-of landed)) (some? p0)
                     (<= (posterior-of landed) p0))
                (conj (str "belief: the posterior did not move when the atom"
                           " landed (" (pr-str p0) " to "
                           (pr-str (posterior-of landed)) ")")))
            ;; THE NIGHTLY FOLD, DRIVEN BY NAME. The loop is only its
            ;; clock — `sweep-dropped!`'s own posture one surface over,
            ;; and the reason both passes are plain functions. It is
            ;; also the IDEMPOTENCE check now: the pass that already
            ;; ran when the atom landed must find nothing to say.
            swept (try (belief-pass/sweep-beliefs! (:engine ctx))
                       (catch Exception e {:failed 1 :why (ex-message e)}))
            after (json ctx (get-env ctx :hypothesis id))
            p1 (posterior-of after)
            v (cond-> v
                (pos? (long (:failed swept 0)))
                (conj (str "belief: the belief fold failed ("
                           (pr-str swept) ")"))

                (or (nil? p1) (nil? p0) (<= p1 p0))
                (conj (str "belief: an unprompted mention did not lift the"
                           " belief it cites — " (pr-str p0) " to "
                           (pr-str p1)
                           ". An LR above 1 adds in log-odds; if this did"
                           " not move, the atom never reached the fold"))

                (not= 1 (get-in after [:data :atom_count]))
                (conj (str "belief: the belief reports "
                           (pr-str (get-in after [:data :atom_count]))
                           " atom(s) after one typed finding cited it"))

                ;; the cached atom names the FINDING it came from, not
                ;; the belief it feeds — `self` above is the
                ;; hypothesis's own address, which is what the finding
                ;; cited to reach it
                (not= (str (:self (:doc atom')))
                      (str (get-in after [:data :atoms 0 :insight_href])))
                (conj (str "belief: the cached atom does not name the finding"
                           " it came from ("
                           (pr-str (get-in after [:data :atoms 0])) ")"
                           " — the row's whole promise is that the"
                           " arithmetic can be redone from what it shows"))

                (not= "unprompted_mention"
                      (str (get-in after [:data :atoms 0 :evidence_type])))
                (conj (str "belief: the cached atom does not say which of the"
                           " nine words it was ("
                           (pr-str (get-in after [:data :atoms 0])) ")"))

                (not= 8.0M
                      (some-> (get-in after [:data :atoms 0 :lr_applied])
                              bigdec (.setScale 1)))
                (conj (str "belief: the cached atom is priced at "
                           (pr-str (get-in after [:data :atoms 0 :lr_applied]))
                           " — an unprompted mention is 8 in the table, and"
                           " lr_applied is the price the table put on the"
                           " word, before the discount and before any decay"))

                (nil? (get-in after [:data :last_moved]))
                (conj (str "belief: the belief moved and says nothing about"
                           " when the fact behind it was said")))
            ;; THE WORDING DOOR KEEPS WHAT IT WAS NOT TOLD
            ;; (waymark-ilf, journal 3d37ddeb). The reading corrects
            ;; its own words and sends the CLAIM ALONE — which is the
            ;; ordinary shape of a restate, and the shape that used to
            ;; null `about` and cut every atom loose in the same breath
            ;; as the refold. Proved from the wire because the wire is
            ;; where it happened: the answer must come back still about
            ;; the same row, still standing on its atom, still holding
            ;; the number the fold gave it.
            reworded (invoke-http ctx :hypothesis id :restate
                                  {:claim (str claim " — said plainly")}
                                  {:headers hs})
            rdoc (json ctx reworded)
            p1' (posterior-of rdoc)
            v (cond-> v
                (not= 200 (:status reworded))
                (conj (str "belief: a reading could not correct its own"
                           " wording (" (:status reworded) " "
                           (pr-str rdoc) ")"))

                (not= [subject] (mapv str (get-in rdoc [:data :about])))
                (conj (str "belief: restating with the claim alone left the"
                           " belief about "
                           (pr-str (get-in rdoc [:data :about]))
                           " — a wording door writes the fields it was"
                           " SENT; an omitted field is not an erase, and"
                           " `about` is the link every fact arrives"
                           " through"))

                (not= 1 (get-in rdoc [:data :atom_count]))
                (conj (str "belief: restating with the claim alone left "
                           (pr-str (get-in rdoc [:data :atom_count]))
                           " atom(s) where there was 1 — the refold runs"
                           " on this door, so a dropped address orphans"
                           " the evidence instantly and invisibly"))

                ;; the number is compared against the PRIOR rather
                ;; than against p1: the restate refolds by the
                ;; deployment's table where the pass folded by the
                ;; household's, and the two agree only where nobody
                ;; edited the recipe row. What must not have happened
                ;; is the incident — a belief falling back to where it
                ;; started because its atom was cut loose.
                (or (nil? p1') (nil? p0) (<= p1' p0))
                (conj (str "belief: correcting the words dropped the belief"
                           " to " (pr-str p1') " with its prior at "
                           (pr-str p0)
                           " — a rewording that changed no address may"
                           " not lose the fact behind the claim")))
            ;; …AND THE TWO WALLS THAT SAY WHY KEEPING IS NOT A LOSS.
            ;; Emptying the set is refused by name: a claim about
            ;; nothing is a mood, at a wording door as much as at
            ;; birth. Narrowing it is allowed but never quiet — the E1
            ;; warning says how many addresses go and how many facts
            ;; stand on them, and it is NOT acknowledged here, so this
            ;; obligation leaves the row exactly as it found it.
            emptied (let [r (invoke-http ctx :hypothesis id :restate
                                         {:claim claim :about []}
                                         {:headers hs})]
                      {:status (:status r) :doc (json ctx r)})
            narrowed (invoke-http ctx :hypothesis id :restate
                                  {:claim claim
                                   :about [(str "/api/people/"
                                                (subs (str (random-uuid)) 0 8))]}
                                  {:headers hs})
            ndoc (json ctx narrowed)
            warned (set (map (comp str :name) (:warnings ndoc)))
            v (cond-> v
                (not= :a-belief-stays-about-something (refused-guard emptied))
                (conj (str "belief: a restate that empties `about` was not"
                           " refused by name (" (:status emptied) " "
                           (pr-str (refused-guard emptied))
                           ") — the belief would be about nothing and"
                           " every fact behind it orphaned at once"))

                (not= 409 (:status narrowed))
                (conj (str "belief: a restate that drops the only address a"
                           " belief's evidence arrives through was"
                           " answered " (:status narrowed)
                           " — narrowing is allowed, but not without the"
                           " answer saying what goes with it"))

                (not (contains? warned "the-facts-behind-it-survive-a-rewording"))
                (conj (str "belief: the narrowing restate warned "
                           (pr-str warned)
                           " — the door that refolds owes the caller the"
                           " effect in numbers before it has it"))

                (not= 1 (get-in (json ctx (get-env ctx :hypothesis id))
                                [:data :atom_count]))
                (conj (str "belief: an unacknowledged warning changed the"
                           " row — a refusal does not commit")))
            ;; FOUR EYES, AND THE LEASH IS WHAT MAKES IT A CLAIM. An
            ;; unleashed agent is already answered 404 by the router's
            ;; default deny, which proves nothing about any wall — so
            ;; the reading that wrote this row is handed a grant NAMING
            ;; `hypothesis.still_stands` and knocks with it. The wall
            ;; refuses anyway, because it wrote the row, and that is
            ;; the arm no grant opens.
            leashed (leash! ctx who [{:kind "hypothesis"
                                      :actions ["still_stands"]}])
            itself (when leashed
                     (invoke-http ctx :hypothesis id :still_stands nil
                                  {:headers leashed}))
            v (cond-> v
                (nil? leashed)
                (conj (str "belief: could not leash the reading over"
                           " hypothesis.still_stands — the four-eyes claim"
                           " below is only a claim when the agent making"
                           " it holds a grant that names the door"))

                (and leashed (not= 409 (:status itself)))
                (conj (str "belief: the reading that noticed a belief"
                           " answered it (" (:status itself)
                           ") under a grant that names the door — the run"
                           " that read the evidence is never the run that"
                           " says what it means, and no grant opens that"
                           " arm"))

                (and leashed
                     (not= "the-answer-is-a-persons"
                           (str (:guard (json ctx itself)))))
                (conj (str "belief: the four-eyes refusal named "
                           (pr-str (str (:guard (json ctx itself))))
                           " rather than the wall it is")))
            answered (invoke-http ctx :hypothesis id :still_stands nil {})
            adoc (json ctx answered)
            p2 (posterior-of adoc)
            v (cond-> v
                (not= 200 (:status answered))
                (conj (str "belief: a second hand could not affirm the belief ("
                           (:status answered) " " (pr-str adoc) ")"))

                (not= "affirmed" (str (:state adoc)))
                (conj (str "belief: an affirmed belief rests in "
                           (pr-str (str (:state adoc)))))

                ;; NOTHING ABOUT THE POSTERIOR CHANGES WITH THE STATE.
                ;; Against p1' — the number standing after the
                ;; rewording above, which is the last fold this row
                ;; took — because `still_stands` refolds nothing and
                ;; must therefore leave whatever was there.
                (or (nil? p2) (> (Math/abs (- p2 (double (or p1' p1 0.0))))
                                 0.001))
                (conj (str "belief: affirming moved the number ("
                           (pr-str (or p1' p1)) " to " (pr-str p2)
                           ") — an affirmation says this house agrees the"
                           " claim is worth holding, never stop reading"
                           " evidence")))]
        {:covered 1 :violations v}))))

;; ── the day (waymark-i89n.5) ────────────────────────────────────────

(def belief
  {:module :belief
   :obligations
   [{:name :belief/hypotheses
     :needs #{[:kind :hypothesis] [:kind :insight]}
     :run hypothesis-violations}]})
