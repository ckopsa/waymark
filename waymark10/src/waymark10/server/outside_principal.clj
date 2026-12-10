(ns waymark10.server.outside-principal
  "The shared approval part of an outside principal
  (docs/spec-peering.md § 1.3): one declaration key,
  `:outside-principal`, gives a kind the lifecycle an integration has.
  A row is born `proposed`; a person who did not propose it approves
  it, and the approve makes the grant the row wears, in the move's own
  transaction; a wider scope sends it back to `proposed`; a person
  pauses, resumes and retires it.

  THE KEY IS A SPELLING. `expand` turns it into ordinary states, doors,
  guards, fields and a birth step before the law is read, so nothing in
  the normalized declaration says \"outside principal\" (R-1.16). The
  kind's parameters fill named slots and replace nothing (R-1.20):
  `:guards` around the expanded guards of a door (R-1.17a),
  `:before-grant` as the approve's first step (R-1.17b), `:shown` and
  `:words` as the texts (R-1.17c).

  THE DECLARATION LAYER REQUIRES NO SERVER NAMESPACE. This one
  registers its expander with `waymark10.declaration` when it loads
  (R-1.17d); a kind that names the key before it is loaded refuses.

  Built in piece 1: `:scope :author :law` and `:decider :four-eyes`,
  what `integration` needs. Built for piece 3, what `peer` needs:
  `:author :person` with its `restate` (R-1.18), `:when` (R-1.19) and
  `:decider :owner-bounded` with its guard `serve-scope-within-owner`
  (R-10.8).

  Built in piece 2: the registry of prefixes and `outside-principal?`
  (R-1.25). The guards refuse every outside principal, not only a row
  of their own kind: a peer cannot propose or approve an integration.

  Built in piece 5d: `:manager-doors` (R-1.17f), what `peer` sets. The
  owner or a manager (`roles/manager?`, judged for a person) pauses and
  retires the row; `paused_by` says who paused it, and a pause by a
  manager who is not the owner is a manager's to resume; only the owner
  restates. `integration` does not set it, and its doors stay as they
  were (R-1.23).

  Built in piece 12: `:restates` (R-14.31), what `peer` sets. The
  fields of the kind's own :schema it names ride `restate` beside the
  scope, and are written as they arrive: they never move the row to
  `proposed`, which only the scope does. `:after-restate` (R-1.18a)
  finishes each restate: `peer` records a changed url there."
  (:require [clojure.string :as str]
            [waymark10.declaration :as declaration]
            [waymark10.guards :as g]
            [waymark10.holds :as holds]
            [waymark10.resource :refer [defhandler]]
            [waymark10.server.grants :as grants]
            [waymark10.server.roles :as roles]
            [waymark10.server.scope :as wscope]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

;; ── the principal ───────────────────────────────────────────────────

(defn principal-id
  "The principal id a row of the kind with this prefix acts as:
  `<prefix><id>`."
  [prefix row]
  (str prefix (:id row)))

(defn principal
  "The principal a row acts as. An :agent, because it is neither a
  person nor the engine's own hand: a grant leashes it."
  [prefix row]
  (t/principal {:id (principal-id prefix row) :type :agent
                :display (str (or (get-in row [:data :name]) (:id row)))}))

(defn prefixed?
  "Is this principal a row of the kind with this prefix?"
  [prefix p]
  (str/starts-with? (str (:id p)) prefix))

(defonce ^:private prefixes
  ;; `peer:` is D-12's before the peer kind is declared (piece 3); each
  ;; kind's `:prefix` joins when it expands
  (atom #{"peer:"}))

(defn register-prefix!
  "Name `prefix` the id prefix of an outside principal (R-1.25).
  `expand` calls it with each kind's `:prefix`."
  [prefix]
  (swap! prefixes conj prefix)
  prefix)

(defn outside-principal?
  "Is this principal a row of an outside kind, an integration or a
  peer: any prefix of the registry (R-1.25)? Such a principal is an
  :agent with no person behind it, whatever `acts-for` it carries."
  [p]
  (boolean (some #(prefixed? % p) @prefixes)))

(defn engine-actor
  "The system actor of `:words :actor`: it accepts the grant an approve
  makes, and walks `rescope`."
  [words]
  (let [{:keys [id display]} (:actor words)]
    (t/principal {:id id :type :system :display display})))

;; ── the words ───────────────────────────────────────────────────────

(defn- a-noun [noun]
  (str (if (contains? #{\a \e \i \o \u} (first noun)) "an " "a ") noun))

(defn- capital [s]
  (str (str/upper-case (subs s 0 1)) (subs s 1)))

(defn- default-guard-words
  "The texts of the expanded guards that `:words :guards` does not give,
  made with `:noun`."
  [noun]
  (let [one (a-noun noun)
        One (capital one)]
    {:a-person-holds-it
     {:open "No door changes who the caller is: ask a person of the house."
      :explain (str One " is a person's to approve, pause, resume and retire; no agent and no "
                    noun " moves one.")}
     :a-person-or-their-agent-proposes
     {:open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
      :explain (str One " is proposed by a person, or by an agent for its person's tap; the call is held for that person.")
      :refused (str One " is a person's to propose; an agent that acts for no person, and "
                    one ", cannot propose one.")}
     :a-person-or-their-agent-approves
     {:open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
      :explain (str One " is approved by a person, or by an agent for its person's tap. {shown}")
      :refused (str One " is a person's to approve; an agent that acts for no person, and "
                    one ", cannot approve one.")}
     :the-creator-does-not-decide
     {:open (str "The wall is about WHO, not about a field of this "
                 "door: there is nothing to send that opens it. Ask "
                 "another person of the house to approve.")
      :explain (str "The person who proposed this " noun
                    " cannot be the one who approves it; another person decides.")}
     :the-engine-asks-again
     {:explain (str "The engine sends " one " back to proposed at boot, when the law asks "
                    "more of it than its grant admits; nobody does by hand.")}
     :serve-scope-within-owner
     {:explain (str "The scope of this " noun " is wider than the grants of the person who "
                    "approves it; nobody gives more than they hold.")
      :open (str "Make the scope narrower with restate, or ask an administrator to approve "
                 one " whose audience is the engine.")}
     :the-owner-or-a-manager
     {:open "No door clears it."
      :explain (str "Only the owner of this " noun " or a manager can pause or retire it.")}
     :a-managers-pause-is-a-managers
     {:open "Ask a manager to resume it."
      :explain (str "A manager paused this " noun ". Only a manager can resume it.")}
     :only-the-owner-restates
     {:open "No door clears it."
      :explain (str "Only the owner of this " noun " can change it. A manager can pause it or retire it.")}}))

(defn- default-door-words [noun]
  {:approve {:display {:label "Approve" :style :primary :order 1
                       :description (str "Let this " noun " act, as itself, with the scope a person approved")}
             :one-way (str "The approve makes the grant this " noun " wears; the way back is pause, or retire.")}
   :pause {:display {:label "Pause" :order 2}}
   :resume {:display {:label "Resume" :order 3}}
   :restate {:display {:label "Restate" :order 4}}
   :rescope {:display {:label "Ask again" :order 8}
             :one-way "What it sends is kept, not applied, until a person approves it again."}
   :retire {:display {:label "Retire" :style :danger :order 9}
            :consequence (str "This " noun " stops for good: nothing it sends is applied and nothing calls it again.")}})

(defn- default-field-words [{:keys [prefix scope grant]}]
  {grant {:label "The grant it wears"
          :help (str "Made when a person approves it, to " prefix "<id>. Engine-written.")}
   (:field scope) {:label "What the law asks of it"
                   :help "The scope its grant is made with, written from the law. Engine-written."}
   :widened_by {:label "What it asks anew"
                :help "What it asks that the grant it wears does not admit; it waits for a new approve. Engine-written."}
   :created_by {:label "Proposed by"
                :help "Who made the row, a person or the agent that proposed it; that one cannot approve it. Engine-written."}
   :allowed_by {:label "Allowed by"
                :help "The person whose tap ran an agent's held proposal. Engine-written."}
   :approved_by {:label "Approved by"
                 :help "The person whose tap made its grant. Engine-written."}
   :paused_by {:label "Paused by"
               :help "Who paused it. When a manager who is not the owner paused it, only a manager can resume it. Engine-written."}})

(defn- default-shown [noun]
  (fn [row _ctx]
    (str "Approve " noun " " (or (some-> (get-in row [:data :name]) str not-empty) (:id row)) ".")))

;; ── the guards ──────────────────────────────────────────────────────

(defn- a-person? [ctx]
  (= :human (get-in ctx [:principal :type])))

(defn- for-a-person?
  "An agent that acts for a person, and is no row of this kind nor any
  other outside principal: the one caller whose call is held for its
  person's tap."
  [prefix p]
  (and (= :agent (:type p))
       (not (prefixed? prefix p))
       (not (outside-principal? p))
       (some-> (:acts-for p) str str/trim not-empty)))

(defn- stated
  "A check with a stateable identity, its form built from the
  parameters it closes over (guards/not-the-field's way)."
  [f form]
  (with-meta f {:waymark10/form form}))

(defn- texts [w k]
  (select-keys (get w k) [:open :explain]))

(defn- named-entry
  "One scope entry with its kind, actions and ids as names."
  [e]
  (let [nm (fn [x] (if (keyword? x) (name x) (str x)))]
    (cond-> (update e :kind nm)
      (some? (:actions e)) (update :actions #(mapv nm %))
      (some? (:ids e)) (update :ids #(mapv str %)))))

(defn- covered-by
  "Is one named entry inside some scope of `held`, judged as a mint is
  against one grant's surface?"
  [held]
  (let [surfaces (map #(grants/surface-of {:data {:scope (mapv named-entry %)}}) held)]
    (fn [e] (boolean (some #(grants/entry-within-surface? e %) surfaces)))))

(defn scope-beyond
  "The entries of `scope` that no scope of `held` covers, each judged as
  a mint is against one grant's surface, or nil when `held` admits it
  all. Kinds, actions and ids are compared as names. The restate reads
  it against the grant the row wears (R-1.18), the serve bound against
  the grants of the person who approves (R-10.8), a peer's narrowing
  against its serve_scope (R-14.31)."
  [scope held]
  (not-empty (into [] (comp (map named-entry) (remove (covered-by held))) scope)))

(defn scope-within
  "The entries of `scope` that some scope of `held` covers, as
  `scope-beyond` judges them: what a peer's narrowing keeps under the
  serve grant it narrows (R-14.32), so it never widens."
  [scope held]
  (into [] (comp (map named-entry) (filter (covered-by held))) scope))

(defn- member-id
  "The id of the member row the person `p` is: the row of their id, or
  the row a binding stamped with it as `subject` — grants/member-audience's
  answer, read through the ctx's hooks. It differs from the principal id
  for a person bound by subject. nil for an agent, a system actor and
  anyone without a member row."
  [p ctx]
  (when-not (contains? #{:agent :system} (:type p))
    (when-some [pid (some-> (:id p) str not-empty)]
      (some-> (or (when-some [rd (:read ctx)] (rd :member pid))
                  (when-some [fd (:find ctx)]
                    (first (fd :member {:subject pid} {:limit 1}))))
              :id str not-empty))))

(defn- a-manager?
  "A person for whom `roles/manager?` is true (R-1.17f). An agent is no
  manager here, though bare `roles/manager?` passes one that acts for
  nobody."
  [ctx]
  (and (a-person? ctx) (roles/manager? ctx)))

(defn- the-owner?
  "Is the caller the row's `owner`, by its principal id or its member id?"
  [row ctx]
  (let [owner (some-> (get-in row [:data :owner]) str not-empty)
        p (:principal ctx)]
    (boolean (and owner (or (= owner (str (:id p))) (= owner (member-id p ctx)))))))

(defn- live-scopes
  "The scopes of the live grants addressed to any of `audiences`:
  accepted, and not past their end. nil for a probe ctx with no :find
  hook: decline to guess."
  [audiences ctx]
  (when (:find ctx)
    (let [now (:now ctx)]
      (into []
            (comp (mapcat #((:find ctx) :grant {:audience %} {:limit 100}))
                  (filter (fn [g]
                            (and (= :accepted (some-> (:state g) keyword))
                                 (let [exp (get-in g [:data :expires_at])]
                                   (or (nil? exp) (neg? (compare now exp)))))))
                  (map #(vec (get-in % [:data :scope]))))
            audiences))))

(defn- serve-bound
  "The scopes that bound `scope`, a serve scope the approver approves
  (R-10.8): those of the live grants addressed to any of `audiences`
  (their principal id and their member id), and for a PERSON, beside
  them, the one scope their roles give them (`roles/role-scope-in`), so
  a narrow grant they once accepted never caps them below their roles.
  A manager's roles reach every power as well: for one, each dotted
  entry of `scope` is within. No grant never means every kind by
  itself: a member whose role sees only tickets serves only tickets.
  Any other principal holds only its live grants, as before. nil for a
  probe ctx with no :find hook."
  [audiences scope ctx]
  (when-some [held (live-scopes audiences ctx)]
    (if (a-person? ctx)
      (let [role (roles/role-scope-in ctx (:principal ctx))
            powers (when (and role (a-manager? ctx))
                     (not-empty
                      (into [] (comp (map named-entry)
                                     (filter #(str/includes? (:kind %) "."))
                                     (map #(select-keys % [:kind :actions])))
                            scope)))]
        (cond-> held
          role (conj role)
          powers (conj powers)))
      held)))

(defn- every-kind-written-out
  "`scope` with each `*` entry written out as one read-only entry per
  kind it reads, off the ctx's registry, so a serve bound judges a `*`
  entry kind by kind (R-10.8): a read-only `*` is within an owner who
  sees every kind by role. `scope` as it was for a ctx with no registry."
  [ctx scope]
  (if-some [rdefs (:rdefs ctx)]
    (wscope/expand-every-kind (rdefs) scope)
    scope))

(defn within-the-person?
  "Is the row's scope `field` within what person `pid` holds, read as
  `serve-scope-within-owner` reads an approver (R-10.8)? A peer paired by
  address gets its grant with no approve (R-1.30c), so the person whose
  create stood for the approve is bounded here instead. true for a probe
  ctx with no :find hook."
  [row field pid ctx]
  (let [ctx (assoc ctx :principal (t/principal {:id pid :display pid}))]
    (if-some [held (serve-bound (distinct (keep identity [pid (member-id (:principal ctx) ctx)]))
                                (get-in row [:data field]) ctx)]
      (nil? (scope-beyond (every-kind-written-out ctx (get-in row [:data field]))
                          (mapv #(every-kind-written-out ctx %) held)))
      true)))

(defn manager-person?
  "Does person `pid` pass as a manager (R-1.17f), judged as a person?"
  [pid ctx]
  (a-manager? (assoc ctx :principal (t/principal {:id pid :display pid}))))

(def ^:private builders
  "Each expanded guard, by the name it has always had: a fn of the
  guard texts and {:kind :prefix :noun :shown}."
  {:a-person-holds-it
   (fn [w _]
     (g/guard (merge {:name :a-person-holds-it :reads [:principal]}
                     (texts w :a-person-holds-it)
                     {:check (stated (fn [_row _inp ctx] (if (a-person? ctx) (t/allow) (t/deny)))
                                     '(fn [_row _inp ctx] (if (a-person? ctx) (t/allow) (t/deny))))})))

   :a-person-or-their-agent-proposes
   ;; the create door's wall. A person passes; an agent that acts for a
   ;; person is HELD (the router mints the held call), and the one agent
   ;; call this admits is the engine's replay of the call its person
   ;; allowed. An agent acting for nobody, and an outside principal, are
   ;; refused outright: there is nobody to hold the call for.
   (fn [w {:keys [kind prefix]}]
     (let [refused (get-in w [:a-person-or-their-agent-proposes :refused])]
       (g/guard (merge {:name :a-person-or-their-agent-proposes :hold true
                        :reads [:principal :within]}
                       (texts w :a-person-or-their-agent-proposes)
                       {:check (stated
                                (fn [_row _inp ctx]
                                  (let [p (:principal ctx)]
                                    (cond
                                      (a-person? ctx) (t/allow)
                                      (holds/approved-hold? ctx kind nil) (t/allow)
                                      (for-a-person? prefix p) (t/deny)
                                      :else (t/deny {:evidence {:refused refused}}))))
                                (list 'a-person-or-their-agent-proposes kind prefix refused))}))))

   :a-person-or-their-agent-approves
   ;; the approve door's wall. A person passes; an agent that acts for a
   ;; person is HELD, and the Allow replays it as the person, so the
   ;; four-eyes wall reads the person who decided. An agent acting for
   ;; nobody, and an outside principal, are refused outright.
   (fn [w {:keys [prefix noun shown]}]
     (let [refused (get-in w [:a-person-or-their-agent-approves :refused])
           shown (or shown (default-shown noun))]
       (g/guard (merge {:name :a-person-or-their-agent-approves :hold :agents
                        :reads [:principal :storage] :vars [:shown]}
                       (texts w :a-person-or-their-agent-approves)
                       {:check (stated
                                (fn [row _inp ctx]
                                  (let [p (:principal ctx)]
                                    (cond
                                      (a-person? ctx) (t/allow)
                                      (for-a-person? prefix p)
                                      (let [s (shown row ctx)]
                                        (t/deny {:vars {:shown s} :evidence {:shown s}}))
                                      :else
                                      (t/deny {:vars {:shown ""}
                                               :evidence {:refused refused}}))))
                                (list 'a-person-or-their-agent-approves prefix refused))}))))

   :the-creator-does-not-decide
   ;; the four-eyes wall, the held call's `the-caller-does-not-decide`
   ;; over the field the row names its proposer in
   (fn [w _]
     (let [{:keys [open explain]} (:the-creator-does-not-decide w)]
       (assoc (g/not-the-field :created_by {:name :the-creator-does-not-decide
                                            :explain explain})
              :open open)))

   :serve-scope-within-owner
   ;; the owner-bounded wall (R-10.8): the person who approves gives no
   ;; more than the live grants they hold and their roles together let
   ;; them reach (`serve-bound`). A row whose audience is
   ;; the engine is no member's to bound: it falls back to four-eyes, and
   ;; a person who did not propose it decides.
   (fn [w {:keys [field]}]
     (g/guard (merge {:name :serve-scope-within-owner :reads [:principal :grant :member :domain]}
                     (texts w :serve-scope-within-owner)
                     {:check (stated
                              (fn [row _inp ctx]
                                (let [me (str (get-in ctx [:principal :id]))]
                                  (if (= "engine" (some-> (get-in row [:data :audience]) name))
                                    (if (= me (str (get-in row [:data :created_by])))
                                      (t/deny {:evidence {:four-eyes true}})
                                      (t/allow))
                                    ;; a person bound by subject holds their
                                    ;; standing grant on their member id
                                    (if-some [held (serve-bound (distinct (keep identity [me (member-id (:principal ctx) ctx)]))
                                                                (get-in row [:data field]) ctx)]
                                      (if-some [beyond (scope-beyond (every-kind-written-out ctx (get-in row [:data field]))
                                                                     (mapv #(every-kind-written-out ctx %) held))]
                                        (t/deny {:evidence {:beyond (mapv :kind beyond)}})
                                        (t/allow))
                                      (t/allow)))))
                              (list 'serve-scope-within-owner field))})))

   :the-engine-asks-again
   (fn [w _]
     (g/guard (merge {:name :the-engine-asks-again :reads [:principal] :hide true}
                     (texts w :the-engine-asks-again)
                     {:check (stated (fn [_row _inp ctx]
                                       (if (= :system (get-in ctx [:principal :type]))
                                         (t/allow)
                                         (t/deny)))
                                     '(fn [_row _inp ctx]
                                        (if (= :system (get-in ctx [:principal :type]))
                                          (t/allow)
                                          (t/deny))))})))

   :the-owner-or-a-manager
   ;; the manager's doors (R-1.17f): the owner of the row, or a manager,
   ;; pauses and retires it
   (fn [w _]
     (g/guard (merge {:name :the-owner-or-a-manager :reads [:principal :member :domain]}
                     (texts w :the-owner-or-a-manager)
                     {:check (stated (fn [row _inp ctx]
                                       (if (or (the-owner? row ctx) (a-manager? ctx)) (t/allow) (t/deny)))
                                     '(fn [row _inp ctx]
                                        (if (or (the-owner? row ctx) (a-manager? ctx)) (t/allow) (t/deny))))})))

   :a-managers-pause-is-a-managers
   ;; a pause written by someone who is not the owner is a manager's:
   ;; only a manager resumes it, and the owner is refused
   (fn [w _]
     (g/guard (merge {:name :a-managers-pause-is-a-managers :reads [:principal :member :domain]}
                     (texts w :a-managers-pause-is-a-managers)
                     {:check (stated (fn [row _inp ctx]
                                       (let [by (some-> (get-in row [:data :paused_by]) str not-empty)
                                             owner (some-> (get-in row [:data :owner]) str not-empty)]
                                         (if (or (nil? by) (= by owner) (a-manager? ctx)) (t/allow) (t/deny))))
                                     '(fn [row _inp ctx]
                                        (let [by (some-> (get-in row [:data :paused_by]) str not-empty)
                                              owner (some-> (get-in row [:data :owner]) str not-empty)]
                                          (if (or (nil? by) (= by owner) (a-manager? ctx)) (t/allow) (t/deny)))))})))

   :only-the-owner-restates
   ;; a manager pauses and retires; the row's content is its owner's
   (fn [w _]
     (g/guard (merge {:name :only-the-owner-restates :reads [:principal :member]}
                     (texts w :only-the-owner-restates)
                     {:check (stated (fn [row _inp ctx] (if (the-owner? row ctx) (t/allow) (t/deny)))
                                     '(fn [row _inp ctx] (if (the-owner? row ctx) (t/allow) (t/deny))))})))})

(defn- guard-words [words]
  (merge-with merge (default-guard-words (:noun words)) (:guards words)))

(defn guard
  "One expanded guard, by its name, made with a kind's `:words`: what a
  door of the kind's own names, as `rotate` of `integration` names
  `a-person-holds-it` (R-1.17d). `opts` gives `:kind`, `:prefix` and
  `:shown` to the guards that read them."
  ([words k] (guard words k nil))
  ([words k opts]
   (if-some [build (get builders k)]
     (build (guard-words words) (assoc opts :noun (:noun words)))
     (throw (t/definition-error
             (str "outside-principal: no expanded guard is named " (pr-str k)
                  "; they are " (vec (sort (keys builders)))))))))

(defn guards
  "Every expanded guard, by its name, made with a kind's `:words`."
  ([words] (guards words nil))
  ([words opts]
   (into {} (map (fn [k] [k (guard words k opts)])) (keys builders))))

;; ── the birth step and the handlers ─────────────────────────────────

(defn- birth
  "The expanded birth step (R-1.17e). The proposer is whoever made the
  row: on the replay of a held create that is the agent, and the person
  whose Allow ran it is kept beside it, so the four-eyes wall reads the
  agent. With `:when`, a row whose `:when` field is off is born `live`
  and has no grant (R-1.19)."
  [kind when-field]
  (fn [row ctx]
    (let [allowed (or (some-> (holds/allowed-hold ctx kind nil)
                              (get-in [:data :decided_by]) str not-empty)
                      (some-> (get-in ctx [:principal :allowed-by]) str not-empty))]
      (cond-> (update row :data #(cond-> (assoc % :created_by (str (get-in ctx [:principal :id])))
                                   allowed (assoc :allowed_by allowed)))
        (and when-field (not (get-in row [:data when-field]))) (assoc :state :live)))))

(defn- revoke-worn!
  "Revoke the grant the row's `grant` field names, when it is offered or
  accepted (R-1.17b step 4)."
  [grant actor row ctx]
  (let [old (some-> (get-in row [:data grant]) str not-empty)
        old-row (when (and old (:read ctx)) ((:read ctx) :grant old))]
    (when (contains? #{:offered :accepted} (some-> (:state old-row) keyword))
      ((:invoke ctx) :grant old :revoke {} {:as actor}))))

(defn- regrant!
  "Make the grant the row wears from `wanted`, accept it as `actor`, and
  revoke the one it wore (R-1.17b steps 2 to 4). → the new grant's id."
  [prefix grant actor row wanted ctx]
  (let [res ((:create ctx) :grant
             (cond-> {:audience (principal-id prefix row)}
               wanted (assoc :scope (grants/merge-scope wanted))))
        gid (str (get-in res [:row :id]))]
    ((:invoke ctx) :grant gid :accept {} {:as actor})
    (revoke-worn! grant actor row ctx)
    gid))

(defn regrant-to!
  "Make the grant the row's `grant` field names from `wanted` as
  `actor`, in the move's transaction, as a restate does (R-1.18,
  R-1.18d); nothing wanted revokes it. → the new grant's id, or nil."
  [prefix grant actor row wanted ctx]
  (if (seq wanted)
    (regrant! prefix grant actor row wanted ctx)
    (do (revoke-worn! grant actor row ctx) nil)))

(defn- worn-scope
  "The scope of the grant the row wears, when it is offered or accepted."
  [grant row ctx]
  (let [gid (some-> (get-in row [:data grant]) str not-empty)
        g (when (and gid (:read ctx)) ((:read ctx) :grant gid))]
    (when (contains? #{:offered :accepted} (some-> (:state g) keyword))
      (vec (get-in g [:data :scope])))))

(defn- grant-maker
  "The expanded `approve` handler (R-1.17b). The grant is born beside
  the verdict, in its transaction: offered by the approver to the row,
  and accepted by the engine, because the approver's tap is the
  consent. A re-approve after a rescope makes it over the grant the row
  names: the old one goes in the same transaction, so no live grant
  stays behind that nobody wears."
  [{:keys [prefix scope grant before-grant]} actor]
  (let [field (:field scope)]
    (stated
     (fn [row _inp ctx]
       (let [row (if before-grant (before-grant row ctx) row)
             gid (regrant! prefix grant actor row (not-empty (get-in row [:data field])) ctx)]
         (update row :data #(-> %
                                (dissoc :widened_by)
                                (assoc grant gid
                                       :approved_by (str (get-in ctx [:principal :id])))))))
     (list 'mint-the-grant prefix field grant (some? before-grant) (:id actor)))))

(defhandler note-the-widening [row inp _ctx]
  (update row :data assoc :widened_by (:widened_by inp)))

(defhandler note-the-pause [row _inp ctx]
  (update row :data assoc :paused_by (str (get-in ctx [:principal :id]))))

(defhandler clear-the-pause [row _inp _ctx]
  (update row :data dissoc :paused_by))

(defn- restater
  "The expanded `restate` handler of a scope a person writes (R-1.18,
  R-1.19). The input names the scope, and the `:when` field when the key
  has one. A scope the worn grant does not admit, or a `:when` turned
  on, sends the row to `proposed` with what is new in `widened_by`. A
  narrower scope applies at once and narrows the grant in the move's
  transaction; one with nothing left revokes it. A proposed row that
  wears a grant and is restated within it is `live` again (R-1.18p). A
  `:when` turned off revokes the grant, and a proposed row is `live`
  with none. The key's
  `:after-restate`, when it names one, then finishes the move: a fn of
  [the row before, the row this made, ctx] → the row (R-1.18a)."
  [{:keys [prefix scope grant restates after-restate] when-field :when} actor]
  (let [field (:field scope)
        step
        (fn [row inp ctx]
          (let [st (keyword (:state row))
                data (merge (:data row) (select-keys inp (cond-> (into [field] restates) when-field (conj when-field))))
                row' (assoc row :data data)
                wanted (vec (get data field))
                worn (worn-scope grant row ctx)]
            (cond
              (and when-field (not (get data when-field)))
              (do (revoke-worn! grant actor row ctx)
                  (-> (update row' :data dissoc grant :widened_by)
                      (assoc :state (if (= :proposed st) :live st))))

              (nil? worn)
              (cond-> (assoc row' :state :proposed)
                (not= :proposed st) (assoc-in [:data :widened_by] wanted))

              :else
              (if-some [beyond (scope-beyond wanted [worn])]
                (-> (assoc-in row' [:data :widened_by] beyond)
                    (assoc :state :proposed))
                ;; R-1.18p: a proposed row restated within the grant it
                ;; wears takes back the old scope and is live again
                (let [st (if (= :proposed st) :live st)]
                  (cond
                    (empty? wanted) (do (revoke-worn! grant actor row ctx)
                                        (-> (update row' :data dissoc grant :widened_by)
                                            (assoc :state st)))
                    ;; the same scope keeps the grant it wears
                    (nil? (scope-beyond worn [wanted])) (-> (update row' :data dissoc :widened_by)
                                                            (assoc :state st))
                    :else (-> (update row' :data #(-> %
                                                      (dissoc :widened_by)
                                                      (assoc grant (regrant! prefix grant actor row wanted ctx))))
                              (assoc :state st))))))))]
    (stated
     (fn [row inp ctx]
       (let [out (step row inp ctx)]
         (if after-restate (after-restate row out ctx) out)))
     (apply list (cond-> ['restate-the-scope prefix field grant when-field (:id actor)]
                   after-restate (conj (symbol (.getName (class after-restate)))))))))

;; ── the expansion ───────────────────────────────────────────────────

(def ^:private parameters
  #{:prefix :scope :grant :when :restates :after-restate :decider :manager-doors :guards :before-grant :shown :words})

(def ^:private door-guards
  "Each expanded door and its expanded guards, in their sequence."
  {:create [:a-person-or-their-agent-proposes]
   :approve [:a-person-or-their-agent-approves :the-creator-does-not-decide]
   :pause [:a-person-holds-it]
   :resume [:a-person-holds-it]
   :rescope [:the-engine-asks-again]
   :restate [:a-person-holds-it]
   :retire [:a-person-holds-it]})

(defn- doors-of
  "The expanded doors of this key and their expanded guards: `rescope`
  for a scope the law writes, `restate` for one a person writes
  (R-1.18), on `approve` the guards of its `:decider` (R-1.17), and with
  `:manager-doors` the guards of a manager (R-1.17f)."
  [{:keys [scope decider manager-doors]}]
  (cond-> (dissoc door-guards (if (= :person (:author scope)) :rescope :restate))
    (= :owner-bounded decider)
    (assoc :approve [:a-person-or-their-agent-approves :serve-scope-within-owner])

    manager-doors
    (as-> dg (cond-> (-> dg
                         (update :pause conj :the-owner-or-a-manager)
                         (update :retire conj :the-owner-or-a-manager)
                         (update :resume conj :a-managers-pause-is-a-managers))
               (contains? dg :restate) (update :restate conj :only-the-owner-restates)))))

(defn- field-names
  "The fields the expansion makes. A scope a person writes is the kind's
  own field (R-1.23c)."
  [{:keys [scope grant manager-doors]}]
  (cond-> [grant]
    (= :law (:author scope)) (conj (:field scope))
    true (into [:widened_by :created_by :allowed_by :approved_by])
    manager-doors (conj :paused_by)))

(defn- entry-names [schema]
  (when (vector? schema)
    (map first (filter vector? (rest schema)))))

(defn- own-props
  "The props of an expanded door's input field `k`: optional, with the
  :x-display the kind's own :schema gives `k`, so the door shows the
  same prose the field does."
  [rmap k]
  (merge {:optional true}
         (when (vector? (:schema rmap))
           (some (fn [e] (when (and (vector? e) (= k (first e)) (map? (second e)))
                           (select-keys (second e) [:x-display])))
                 (rest (:schema rmap))))))

(defn- own-schema
  "The schema the kind's own :schema gives field `k`."
  [rmap k]
  (some (fn [e] (when (and (vector? e) (= k (first e))) (peek e)))
        (rest (:schema rmap))))

(defn- refuse [kind & parts]
  (throw (t/definition-error
          (apply str (some-> kind name) " :outside-principal: " parts)
          {:check :outside-principal})))

(defn- check!
  "The key's own gate: every parameter known and well formed, and no
  part of the expansion written by hand (R-1.20)."
  [{:keys [kind] :as rmap}]
  (let [{:keys [prefix scope grant decider guards before-grant shown words] :as op}
        (:outside-principal rmap)
        no (fn [& parts] (apply refuse kind parts))]
    (when-not (map? op) (no "is a map of parameters"))
    (when-some [ks (seq (remove parameters (keys op)))]
      (no "names " (vec ks) ", which is no parameter; they are " (vec (sort parameters))))
    (when-not (and (string? prefix) (not (str/blank? prefix)))
      (no ":prefix is the id prefix of the principal, as \"integration:\""))
    (when-not (and (map? scope) (= #{:field :author} (set (keys scope))) (keyword? (:field scope)))
      (no ":scope is {:field <the scope field> :author :law or :person}"))
    (when-not (contains? #{:law :person} (:author scope))
      (no ":scope :author " (pr-str (:author scope)) " is no author; they are :law and :person"))
    (when (and (= :person (:author scope))
               (not (some #{(:field scope)} (entry-names (:schema rmap)))))
      (no ":scope :field " (:field scope) " is the kind's own with :author :person: declare it in :schema"))
    (when-not (keyword? grant) (no ":grant names the grant field"))
    (when (contains? op :when)
      (when-not (and (keyword? (:when op)) (some #{(:when op)} (entry-names (:schema rmap))))
        (no ":when names a field of the kind's own :schema")))
    (when (contains? op :restates)
      (when-not (= :person (:author scope))
        (no ":restates rides restate, which only :author :person makes"))
      (when-not (and (vector? (:restates op))
                     (every? #(some #{%} (entry-names (:schema rmap))) (:restates op))
                     (not-any? #{(:field scope) (:when op)} (:restates op)))
        (no ":restates names fields of the kind's own :schema, other than the scope and :when")))
    (when (contains? op :after-restate)
      (when-not (= :person (:author scope))
        (no ":after-restate finishes restate, which only :author :person makes"))
      (when-not (fn? (:after-restate op))
        (no ":after-restate is a function of [row-before row ctx]")))
    (when-not (contains? #{:four-eyes :owner-bounded} decider)
      (no ":decider " (pr-str decider) " is no decider; they are :four-eyes and :owner-bounded"))
    (when (and (contains? op :manager-doors) (not (boolean? (:manager-doors op))))
      (no ":manager-doors is true or false"))
    (doseq [[k f] {:before-grant before-grant :shown shown}]
      (when (and (some? f) (not (fn? f))) (no k " is a function of [row ctx]")))
    (when (some? guards)
      (when-not (map? guards) (no ":guards is {door {:before [...] :after [...]}}"))
      (doseq [[door slots] guards]
        (when-not (contains? (doors-of op) door)
          (no ":guards names " (pr-str door) ", which is no expanded door; they are "
              (vec (sort (keys (doors-of op))))))
        (when-not (and (map? slots) (every? #{:before :after} (keys slots))
                       (every? vector? (vals slots)))
          (no ":guards " door " is {:before [...] :after [...]}"))
        (doseq [gd (mapcat val slots)
                :when (contains? (set (get (doors-of op) door)) (:name gd))]
          (no ":guards " door " names " (:name gd) ", which the expansion makes already"))))
    (when-not (map? words) (no ":words is a map"))
    (when-some [ks (seq (remove #{:noun :actor :guards :doors :fields} (keys words)))]
      (no ":words names " (vec ks) "; it takes :noun, :actor, :guards, :doors and :fields"))
    (when-not (and (string? (:noun words)) (not (str/blank? (:noun words))))
      (no ":words :noun is the kind in words"))
    (when-not (and (string? (get-in words [:actor :id])) (string? (get-in words [:actor :display])))
      (no ":words :actor is {:id :display} of the system actor"))
    (doseq [[k ts] (:guards words)]
      (when-not (contains? builders k) (no ":words :guards names " k ", which is no expanded guard"))
      (when-some [x (seq (remove #{:open :explain :refused} (keys ts)))]
        (no ":words :guards " k " names " (vec x) "; a guard's texts are :open, :explain and :refused")))
    (doseq [[k d] (:doors words)]
      (when (or (= :create k) (not (contains? (doors-of op) k)))
        (no ":words :doors names " k ", which is no expanded door"))
      (when-some [x (seq (remove #{:display :one-way :consequence} (keys d)))]
        (no ":words :doors " k " names " (vec x) "; a door's texts are :display, :one-way and :consequence")))
    (doseq [[k f] (:fields words)]
      (when-not (some #{k} (field-names op)) (no ":words :fields names " k ", which is no expanded field"))
      (when-some [x (seq (remove #{:label :help} (keys f)))]
        (no ":words :fields " k " names " (vec x) "; a field's texts are :label and :help")))
    (when-not (vector? (:schema rmap)) (no "the kind declares its own :schema, as [:map ...]"))
    (doseq [k [:states :initial :terminal :create-guards]
            :when (contains? rmap k)]
      (no k " is the expansion's: the key is its one home"))
    (doseq [d (keys (doors-of op))
            :when (contains? (:actions rmap) d)]
      (no "the door " d " is the expansion's: the key is its one home"))
    (when-some [fs (seq (distinct (filter (set (field-names op))
                                          (concat (entry-names (:schema rmap))
                                                  (entry-names (:create-schema rmap))))))]
      (no "the fields " (vec fs) " are the expansion's: the key is their one home"))))

(defn- with-fields
  "`schema` with `added` after the last field that `create-schema` also
  has (R-1.17c), or at its end."
  [schema create-schema added]
  (let [[head entries] (split-with (complement vector?) schema)
        own (set (entry-names create-schema))
        at (inc (or (last (keep-indexed (fn [i [k]] (when (own k) i)) entries))
                    (dec (count entries))))]
    (into (vec head) (concat (take at entries) added (drop at entries)))))

(defn- fields [{:keys [scope grant manager-doors]} fw]
  (let [shown (fn [k] (select-keys (get fw k) [:label :help]))
        who (fn [k] [k {:optional true :x-ref {:principal true} :x-display (shown k)}
                     [:maybe [:string {:max 200}]]])]
    [[grant {:optional true :kind :grant :x-display (shown grant)}
      [:maybe :waymark/ref]]
     (when (= :law (:author scope))
       [(:field scope) {:optional true :x-display (shown (:field scope))}
        [:maybe grants/scope-schema]])
     [:widened_by {:optional true :x-display (shown :widened_by)}
      [:maybe grants/scope-schema]]
     (who :created_by)
     (who :allowed_by)
     (who :approved_by)
     (when manager-doors (who :paused_by))]))

(defn- fields-of [op fw]
  (filterv some? (fields op fw)))

(defn- door
  "An expanded door with its texts from the words: the safety flags stay
  expanded, the sentences are the kind's."
  [dw k m]
  (let [{:keys [display one-way consequence]} (get dw k)]
    (cond-> (assoc m :display display)
      one-way (assoc-in [:safety :one-way] one-way)
      consequence (assoc-in [:safety :consequence] consequence))))

(defn- leaves? [a state]
  (let [from (:from a)]
    (contains? (if (coll? from) (set from) #{from}) state)))

(defn expand
  "The `:outside-principal` key → ordinary states, doors, guards, fields
  and a birth step (R-1.17). The kind's own doors, fields and
  `:on-create` stay; the expanded birth step runs before its own."
  [rmap]
  (check! rmap)
  (register-prefix! (get-in rmap [:outside-principal :prefix]))
  (let [{:keys [kind]} rmap
        {:keys [prefix scope guards shown words manager-doors restates] when-field :when :as op} (:outside-principal rmap)
        person? (= :person (:author scope))
        noun (:noun words)
        gw (guard-words words)
        opts {:kind kind :prefix prefix :noun noun :shown (or shown (default-shown noun))
              :field (:field scope)}
        made (into {} (map (fn [[k build]] [k (build gw opts)])) builders)
        dg (doors-of op)
        slot (fn [d] (vec (concat (get-in guards [d :before])
                                  (map made (dg d))
                                  (get-in guards [d :after]))))
        dw (merge-with merge (default-door-words noun) (:doors words))
        fw (merge-with merge (default-field-words op) (:fields words))
        actor (engine-actor words)
        doors (cond-> {:approve
               (door dw :approve
                     {:from #{:proposed} :to :live
                      :guards (slot :approve)
                      :touches [{:kind :grant :action :create}
                                {:kind :grant :action :accept}
                                {:kind :grant :action :revoke}]
                      :safety {:idempotent true :reversible false :confirm false}
                      :handler (grant-maker op actor)})
               :pause
               (door dw :pause
                     (cond-> {:from #{:live} :to :paused
                              :guards (slot :pause)
                              :safety {:idempotent true :reversible true :confirm false}}
                       manager-doors (assoc :handler note-the-pause)))
               :resume
               (door dw :resume
                     (cond-> {:from #{:paused} :to :live
                              :guards (slot :resume)
                              :safety {:idempotent true :reversible true :confirm false}}
                       manager-doors (assoc :handler clear-the-pause)))
               :rescope
               (door dw :rescope
                     {:from #{:live :paused} :to :proposed
                      :input [:map [:widened_by grants/scope-schema]]
                      :waives #{:edit-shape}
                      :guards (slot :rescope)
                      :handler note-the-widening
                      :safety {:idempotent true :reversible false :confirm false}})
               :retire
               (door dw :retire
                     {:from #{:proposed :live :paused} :to :retired
                      :guards (slot :retire)
                      :safety {:idempotent true :reversible false :confirm true}})}
                person?
                (-> (dissoc :rescope)
                    (assoc :restate
                           (door dw :restate
                                 {:from #{:proposed :live :paused} :to #{:proposed :live :paused}
                                  :input (into [:map [(:field scope) (own-props rmap (:field scope))
                                                      [:maybe grants/scope-schema]]]
                                               (concat
                                                (when when-field
                                                  [[when-field (own-props rmap when-field) [:maybe :boolean]]])
                                                (for [k restates]
                                                  [k (own-props rmap k) (own-schema rmap k)])))
                                  :waives #{:edit-shape}
                                  :guards (slot :restate)
                                  :touches [{:kind :grant :action :create}
                                            {:kind :grant :action :accept}
                                            {:kind :grant :action :revoke}]
                                  :handler (restater op actor)
                                  :safety {:idempotent true :reversible true :confirm false}}))))
        born (birth kind when-field)
        own (:on-create rmap)]
    (cond-> (-> rmap
                (dissoc :outside-principal)
                (assoc :states [:proposed :live :paused :retired]
                       :initial :proposed
                       :schema (with-fields (:schema rmap) (:create-schema rmap) (fields-of op fw))
                       :create-guards (slot :create)
                       :on-create (if own
                                    (fn birth [row ctx] (own (born row ctx) ctx))
                                    born))
                (update :actions #(merge doors %)))
      (not-any? #(leaves? % :retired) (vals (:actions rmap)))
      (assoc :terminal #{:retired}))))

(declaration/register-key! :outside-principal expand)
