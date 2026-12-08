(ns waymark10.server.render
  "The envelope projection: one decoded row + one declaration + one
  probe ctx → the v10 wire document. Pure in (rdef, row, ctx) — no
  storage reads of its own; guards probe with inp nil, mode :probe.
  ctx-opts MAY carry the engine's :read/:find hooks (an engine booted
  with :probe-reads true — invoke/render-hooks): with them, a
  cross-resource acceptance set enumerates as its field's folded enum
  and a cross-row code guard tells its real verdict; without them,
  such sets decline and their guards advertise optimistically, as
  ever.

  Envelope partition per action:
  - state ∈ :from, probe allows (or pends)     → actions entry
    (a :warning deny does not block — the invoke-side 409
    acknowledge protocol owns it)
  - state ∈ :from, :refuse deny                → unavailable entry
  - state ∈ :from, deny with :hide             → omitted (concealed)
  - state ∉ :from                              → unavailable with the
    in-states narration — unless a hide guard denies (concealed).

  ── batch A: the shape decisions the ancestors left open ────────────

  PARTS ARE A REFINEMENT, NOT A REPLACEMENT (waymark9 render.py:389,
  verified and kept): a placed action renders top-level in `actions`
  (the complete truth) AND re-renders per data item under `parts`,
  with the scope key const-bound. The exclusive shape (moving placed
  actions OUT of actions) was considered and rejected: depth=summary
  drops parts, so exclusivity would conceal live affordances from
  summary readers — advertisement would no longer equal enforcement —
  and v10's client contract (act! reads `actions`) plus the walker
  both depend on the top-level map staying complete. parts renders
  only when non-empty and only for actions that survived into
  `actions` (visibility rides along for free).

  Per-item honesty inside a group: the key acceptance set (each
  single-field :accepts leaf judging the key, guard order) is
  computed ONCE and intersected per item. An item whose key the set
  admits carries the const-bound entry; an item it excludes carries a
  per-item `unavailable` narration rendered from the SAME leaf and
  deny vars enforcement would use — reasons that differ per item
  narrate per item; a row-level deny (out of state, guard refusal,
  empty required admission) narrates ONCE top-level, as before.
  Two-field relation acceptance sets fold per item: the tuples
  matching the item's key become the other judged field's enum; a
  key no tuple admits drops the action from that item WITHOUT
  narration (the relation's explain speaks both fields — rendering it
  with one would put words in the law's mouth). Part entries drop the
  :draft advert: v10 drafts key on (resource, action) with no
  part-key sub-resource — a placed draftable action is a recorded
  punt.

  LINKS render only when DECLARED — no engine defaults (waymark9
  injected collection/events rels on every envelope; v10 keeps the
  phase-3 pin that an undeclaring kind's links stay {}). A link is
  {:rel …} plus exactly one of :edge (a :related entry — href
  compiled onto the public filter grammar, := \"\" / :<= \"_gte\" /
  :>= \"_lte\", waymark9 compile_edge_links), :owns (a child kind —
  href = the child collection filtered by its :via ref to this row's
  id), or :href (a template over {id} and {data.field}, the escape
  hatch). A nil join/template value omits the link — a row with no
  boundary relates to nothing. :badge names a data field whose
  CURRENT MATERIALIZED value rides the link (nil is absence, never a
  zero); :summary is the declared sentence, verbatim; :embed true
  rides as an invitation — the ROUTER splices :embedded (target
  envelope-minus-data items, capped) so this namespace stays
  storage-free. Target plurals resolve through ctx-opts :resources
  (the engine's kind map); absent, the default plural — a custom
  :plural target needs the map.

  EFFORT (waymark10.demand) stamps every action entry — top-level,
  part-bound (recomputed: the const key demands nothing), and the
  engine-injected adopt (assent). Envelope-only, never fingerprinted.
  The collection create/query/bulk entries live in
  server/collections.clj and are not stamped here (recorded seam).

  DEPTH: envelope-summary is the envelope minus data AND parts —
  actions stay complete (the refinement shape is what makes this
  honest). :rows :none in ctx-opts is the cheap stub: no probe runs,
  and actions AND unavailable are null — explicitly unknown, not
  empty.

  ── batch B: the field/argument projection ──────────────────────────

  A visibility with :field?/:arg? closures (grant field/arg modes)
  projects the envelope AFTER the action filter:
  - a redacted field is ABSENT from data, from part item documents
    (a redacted part path drops its whole parts group), and from
    links — the link pass renders from the redacted view, so an edge
    param, badge or href template drawing on a hidden field omits its
    link exactly as a nil value would;
  - a denied argument is absent from every advertised input schema,
    its folded enum with it; required shrinks to match; effort is
    computed over the PROJECTED schema, so the demand class tells the
    scoped principal's truth; a placed action whose scope KEY is
    denied drops its parts group (the per-item const would re-name
    the argument);
  - THE HONESTY TRAP, closed: a summary template that reads a
    redacted field falls back to the honest generic line
    ('Kind · State') — recorded choice over re-rendering with a
    redaction mark, because a template with a hole leaks the shape of
    what it hides and reads as a broken sentence besides. Guards
    still probe over the FULL row (advertisement equals enforcement;
    the projection is what leaves the building, not what the law
    judges) — recorded seam: an unavailable narration's deny vars may
    still name a redacted value (the grants ns records the punt).

  ── waymark-kyg: the secret disposition ─────────────────────────────

  A schema entry declaring {:secret true} conceals its VALUE with NO
  visibility required — the third always-on set beside batch B's
  redacted and waymark-rci's hashed, computed from the law rather
  than the grant. It folds into the redacted set (data, fields,
  links, the summary/display honesty trap, part groups) and subtracts
  from the hashed set (concealment outranks tokenization); guards and
  handlers still judge the full row, and the 409/dry-run and
  unavailable narrations render over the concealed row (the reason is
  a projection too). The declaration gate (resource/check-secret!)
  refuses every surface that would materialize or print the value —
  filterable/sortable/faceted columns, summary and label templates,
  worksheet columns, own-kind derivations, and :edit :prefill — the
  publish sites drop the entry from the schema views, the fingerprint
  carries it as shape-class law, and the mirror export drops it.

  RECORDED seams (not fully gated — a future secret field on these
  paths would leak): a cross-kind :sum {:of <secret>} reads a field
  of the summed kind, unreachable from either kind's gate; a part
  reason's :vars-fn still renders over the hashed part row, not the
  concealed one, so a secret field OTHER than the part-scope key
  could surface in a per-item denial narration; and an EXPRESSION
  guard's own :vars are evaluated at judgment over the full row and
  baked into the deny before render sees it — public-row conceals only
  the render-time :vars-fn garnish, so a guard whose :explain prints
  {secret_field} via expr :vars still leaks (the gate does not yet
  refuse a guard that names a secret field)."
  (:require [clojure.string :as str]
            [waymark10.confirm :as confirm]
            [waymark10.demand :as demand]
            [waymark10.guards :as g]
            [waymark10.machine :as machine]
            [waymark10.ref-wall :as ref-wall]
            [waymark10.retention :as retention]
            [waymark10.schema :as schema]
            [waymark10.server.invoke :as inv]
            [waymark10.server.judgment :as judgment]
            [waymark10.server.patch :as patch]
            [waymark10.server.problems :as p]
            [waymark10.server.seams :as seams]
            [waymark10.summary :as summary]
            [waymark10.types :as t])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.time LocalDate)))

(set! *warn-on-reflection* true)

;; ── the probe ───────────────────────────────────────────────────────

(defn- probe-transition
  "→ {:status :available|:unavailable|:hidden (:deny :denier)}.

  Through `g/walled-guards`, so the probe meets the framework's own
  walls (the ending wall, the dangling-ref wall) exactly where the
  write will meet them — waymark-fp62.4.1's whole point: a door the
  envelope advertises either runs or refuses with a NAMED guard."
  [rdef defn' row ctx]
  (loop [gs (g/walled-guards rdef defn' row)]
    (if-some [guard (first gs)]
      (let [[v d] (g/evaluate guard row nil ctx)]
        (if (and (t/deny? v) (not= :warning (:severity d)))
          (if (:hide d)
            {:status :hidden}
            {:status :unavailable :deny v :denier d})
          (recur (rest gs))))
      {:status :available})))

(defn- probe-hidden-only?
  "Concealment holds out-of-state too: a hide-flagged deny on probe
  means the action is omitted, never narrated."
  [defn' row ctx]
  (boolean
   (some (fn [guard]
           (let [[v d] (g/evaluate guard row nil ctx)]
             (and (t/deny? v) (:hide d))))
         (:guards defn'))))

;; ── acceptance-set folding ──────────────────────────────────────────

(defn- encode-enum [v]
  (if (instance? LocalDate v) (str v) v))

(defn- fold-acceptance
  "Each leaf guard's single-field acceptance set becomes that field's
  enum in the advertised input schema — the form never offers a value
  the server already knows it will refuse. Sets sharing a field
  intersect. Relations: folded per part item only (see the parts
  section) — the unscoped rendering cannot pick a tuple."
  [js defn' row ctx]
  (reduce
   (fn [js leaf]
     (if (or (:relation leaf)
             (nil? (:accepts leaf))
             (not= 1 (count (:judges leaf))))
       js
       (if-some [values (g/admitted leaf row ctx)]
         (let [field (first (:judges leaf))
               values (mapv encode-enum values)]
           (if (get-in js [:properties field])
             (update-in js [:properties field]
                        (fn [prop]
                          (assoc prop :enum
                                 (if-some [prev (:enum prop)]
                                   (filterv (set values) prev)
                                   values))))
             js))
         js)))
   js
   (mapcat g/iter-leaves (:guards defn'))))

;; ── the empty-admission narration (phase 8, waymark9 render.py) ─────

(defn- member-str? [v allowed]
  (let [s (str v)]
    (boolean (some #(= s (str %)) allowed))))

(defn- empty-required-admission
  "The first required input field whose guard-declared acceptance set
  came back EMPTY — no value on this document currently qualifies, so
  the action has nothing valid to offer no matter what the client
  submits: it narrates as unavailable instead of advertising an empty
  enum. Fields with no accepts guard are unaffected."
  [defn' row ctx]
  (when (:input defn')
    (let [required (into #{}
                         (keep (fn [[k e]] (when-not (:optional e) k)))
                         (schema/entry-map (:input defn')))
          singles (reduce
                   (fn [m leaf]
                     (if (and (:accepts leaf)
                              (not (:relation leaf))
                              (= 1 (count (:judges leaf))))
                       (let [f (first (:judges leaf))]
                         (if-some [vals (g/admitted leaf row ctx)]
                           (assoc m f
                                  (if-some [prior (get m f)]
                                    (filterv #(member-str? % vals) prior)
                                    (vec vals)))
                           m))
                       m))
                   {}
                   (mapcat g/iter-leaves (:guards defn')))]
      (some (fn [f] (when (and (contains? singles f)
                               (empty? (get singles f)))
                      f))
            (sort required)))))

(defn- no-admissible-entry [defn' field]
  (let [label (or (get-in defn' [:display :label])
                  (str/replace (name (:name defn')) "_" " "))]
    {:reason (str "No " (str/replace (name field) "_" " ")
                  " currently qualifies for '" label "'.")}))

;; ── entries ─────────────────────────────────────────────────────────

(defn project-input-js
  "The batch-B argument projection of one advertised input schema:
  denied properties drop (their folded enums with them), required
  shrinks to match. arg-ok? nil = no projection.

  Public since waymark-4mk: `waymark_schema` advertises a kind's
  action inputs with no row in hand, and an argument a grant denies
  must be absent there for the same reason it is absent from an
  envelope's entry. Two projections of one rule is a leak waiting to
  happen."
  [js arg-ok?]
  (if (nil? arg-ok?)
    js
    (let [dropped (into #{} (remove arg-ok?) (keys (:properties js)))]
      (if (empty? dropped)
        js
        (let [names (into #{} (map name) dropped)]
          (-> js
              (update :properties #(apply dissoc % dropped))
              (update :required
                      (fn [r]
                        (some->> r (filterv #(not (contains? names (name %)))))))))))))

(defn prefill-values
  "An action's computed prefill (waymark ticket 7152184d): the row's
  own values for its declared :edit :prefill fields, with its :edit
  :prefill-fn's answer — a fn of (row ctx) → {field value} — merged
  over them. The fn reads through the probe ctx's :read, or through
  the evidence reads every engine lends when the probe carries none,
  so a door that prefills from ANOTHER row still does on an engine
  booted without probe reads. A nil value prefills nothing."
  [defn' row ctx]
  (let [edit (:edit defn')
        ctx (if (and (nil? (:read ctx)) (:evidence-reads ctx))
              (assoc ctx :read (:read (:evidence-reads ctx)))
              ctx)]
    (into {}
          (remove (comp nil? val))
          (merge (select-keys (:data row) (:prefill edit))
                 (when-some [f (:prefill-fn edit)] (f row ctx))))))

(defn edit-input-js
  "An edit door's advertised input (ticket 5120da15): an optional
  `patch` flag and prose saying that, with it, an omitted field keeps
  its value. Public beside project-input-js, and for the same reason: the
  envelope's entry and waymark_schema wear one rule, not two."
  [js defn']
  (patch/door-js js defn'))

(defn engine-written-js
  "An edit door's advertised input without the kind's engine-written
  fields (ticket 9e0a105b): the door refuses them from every hand but
  :system's, so no projection offers them. Public beside
  edit-input-js, and for the same reason."
  [js defn' rdef]
  (if (:edit defn')
    (schema/conceal js (schema/engine-written-fields (:schema rdef)))
    js))

(defn- purge-word
  "A personal field as a purge's sentence names it: its label, read as
  prose (lower-cased, unless it reads as an acronym), else its name
  with the underscores spaced."
  [k props]
  (let [^String l (or (some #(when (and (string? %) (not (str/blank? %))) %)
                            [(:title props) (:label props)
                             (get-in props [:x-display :label])])
                      (str/replace (name k) "_" " "))]
    (if (and (> (count l) 1) (Character/isUpperCase (.charAt l 1)))
      l
      (str (str/lower-case (subs l 0 1)) (subs l 1)))))

(defn purge-consequence
  "A :purge door's confirm sentence, derived from the declaration and
  this row (docs/spec-documents.md §5): the row named by its summary
  line, the personal fields the purge clears by label and the documents
  they hold by count. No pronoun — a declaration does not say one."
  [rdef row]
  (let [form (:schema rdef)
        em (when form (schema/entry-map form))
        words (into []
                    (comp (remove #(get-in em [% :properties :waymark/document]))
                          (map #(purge-word % (get-in em [% :properties]))))
                    (schema/personal-fields form))
        n (count (schema/document-ids form (:data row)))
        parts (cond-> words
                (pos? n) (conj (str n (if (= 1 n) " document" " documents"))))]
    (str (summary/line rdef (assoc row :kind (:kind rdef))) "'s "
         (case (count parts)
           0 "personal fields"
           1 (first parts)
           (str (str/join ", " (pop parts)) " and " (peek parts)))
         (if (and (= 1 (count parts)) (<= n 1)) " is" " are")
         " erased for good; the record stays.")))

(defn- action-entry [defn' rdef self row ctx arg?]
  (let [{:keys [safety display]} defn'
        ;; a `:to :same` door lands this row where it stands; where the
        ;; row is out of its states (or no row is at hand) it says "same"
        to (if (and row (machine/same? defn') (contains? (:from defn') (:state row)))
             (:state row)
             (:to defn'))
        ;; per-origin consequence (batch H): a {from-state sentence}
        ;; map resolves by the row's CURRENT state at render time —
        ;; the one moment the origin is known. A string consequence
        ;; already landed in :display :description at normalize.
        display (cond
                  ;; a purge says what it erases, read off this row
                  ;; (docs/spec-documents.md §5), unless it wrote its own
                  (and (:purge defn') row (nil? (:description display)))
                  (assoc display :description (purge-consequence rdef row))

                  (and (map? (:consequence safety))
                       (nil? (:description display)))
                  (if-some [sentence (get (:consequence safety) (:state row))]
                    (assoc display :description sentence)
                    display)

                  :else display)
        href (str self "/-/" (name (:name defn')))
        input-js (when (:input defn')
                   (-> (fold-acceptance (schema/json-schema (:input defn'))
                                        defn' row ctx)
                       (project-input-js
                        (when arg?
                          #(arg? (:kind rdef) (:name defn') %)))
                       (edit-input-js defn')
                       (engine-written-js defn' rdef)))
        key-field (when-some [place (:place defn')]
                    (get-in rdef [:part-scopes place :key]))]
    (cond-> {:method "POST"
             :href href}
      input-js
      (assoc :input input-js)
      true
      ;; a door with several landings advertises each of them
      (assoc :effect (if (set? to)
                       (cond-> {:to (vec (sort (map name to)))}
                         (every? #(contains? (:terminal rdef) %) to) (assoc :terminal true))
                       (cond-> {:to (name to)}
                         (contains? (:terminal rdef) to) (assoc :terminal true))))
      true
      (assoc :safety (cond-> {:idempotent (boolean (:idempotent safety))
                              :reversible (boolean (:reversible safety))
                              :confirm (boolean (:confirm safety))}
                       (:fence safety) (assoc :fence true)
                       (:final safety) (assoc :final (:final safety))
                       ;; the sentence waymark_invoke's acknowledge echoes,
                       ;; stated where the confirm flag is
                       (:confirm safety)
                       (assoc :consequence (confirm/consequence-of {:display display}))))
      ;; the demand class (batch A): derived from the folded schema,
      ;; envelope-only — never fingerprinted
      true
      (assoc :effort (demand/effort defn' input-js key-field))
      (seq display)
      (assoc :display display)
      ;; the declared cross-write set (waymark9 touches=): what OTHER
      ;; rows this action advances — an agent reads the blast radius
      ;; before it confirms
      (seq (:touches defn'))
      (assoc :touches (mapv (fn [t]
                              (cond-> {:kind (name (:kind t))
                                       :action (name (:action t))}
                                (:may t) (assoc :may true)))
                            (:touches defn')))
      ;; the declared prefill: which input fields the row already
      ;; answers. The draft view carried this and nothing else did, so
      ;; an :edit without a draft policy opened blank and an overwrite
      ;; nulled whatever went un-retyped. checks.clj holds every named
      ;; field to being BOTH an input field and a data field, so the
      ;; client's projection from data is sound by construction.
      (seq (get-in defn' [:edit :prefill]))
      (assoc :prefill (mapv name (get-in defn' [:edit :prefill])))
      ;; the computed prefill: a door whose right answer is NOT the
      ;; row's own value says so with :prefill-fn. The values ride the
      ;; entry for a plain :prefill too (ticket 14fcb46c): a deck swipe
      ;; has no form, so it sends exactly these — what a person would
      ;; see filled in. Doors that declare neither render as before.
      (or (seq (get-in defn' [:edit :prefill]))
          (get-in defn' [:edit :prefill-fn]))
      (assoc :prefill_values (prefill-values defn' row ctx))
      ;; the composition surface (phase 7): an :edit action with a
      ;; declared draft policy affords its draft sub-resource
      (get-in defn' [:edit :draft])
      (assoc :draft {:href (str href "/draft")
                     :shared (boolean (get-in defn' [:edit :draft :shared]))}))))

(defn- unavailable-entry [denier deny row]
  (into {}
        (filter (comp some? val))
        {:reason (g/render-reason denier deny row)
         :remedies (not-empty (g/remedy-doors denier))
         :resolved-remedies (not-empty (g/resolve-remedies denier row nil
                                                           (:evidence deny)))
         :evidence (not-empty (:evidence deny))
         :no-remedy (when (:no-remedy denier) true)
         :becomes-available (g/becomes-available denier deny row)}))

(defn- shut-display
  "A shut door's entry wears the door's declared :display, as its open
  entry does (ticket 90540599): the label, the order and any other mark
  its law declares ride the row, so a client labels and orders a shut
  door without a second document. The per-origin description stays with
  the open entry — a shut door has no consequence to confirm."
  [entry defn']
  (cond-> entry
    (seq (:display defn')) (assoc :display (:display defn'))))

(defn- out-of-state-entry [rdef defn' state]
  (let [states (sort (:from defn'))
        ;; the way there, shared with the invoke's wrong-state refusal
        roads (machine/roads rdef defn' state)]
    ;; humanized state labels: reasons are prose, not tokens; the
    ;; machine-readable states ride becomes_available
    (cond-> {:reason (str "Available in state(s) "
                          (str/join ", " (map summary/state-label states))
                          "; the resource is " (summary/state-label state) ".")
             :becomes-available {:in-states (mapv name states)}}
      (seq roads) (assoc :remedies roads))))

(defn action-availability
  "Is one named action OPEN on this row right now, for the principal
  this ctx carries — the same question the envelope's
  actions/unavailable partition answers, asked about one door, and
  answered by the very same helpers in the very same order: the row's
  own law resolves the action's guards (`judgment/resolve-action`),
  the state has to be one the door leaves from, every guard probes in
  declaration order, and an action whose required input has no
  admissible value narrates as shut rather than advertising an empty
  picker.

  → `{:status :available}`, `{:status :unavailable :reason \"…\"
  :denier <the guard that said so, or nil>}`, `{:status :hidden}`, or
  nil when this kind declares no such non-bulk action. An unavailable
  answer carries `:remedies` when the refusal names a way out: the
  denier's own, or, out of state, the row's doors that lead to a state
  where this one opens.

  THE DENIER RIDES ALONG because a caller may need to know WHAT KIND
  of shut it is, and a guard's own `:reads` is the honest way to ask:
  a denier reading `:principal` refused THIS HAND, and a caller asking
  on somebody else's behalf (a staged piece another person will tap)
  has no business treating that as a shut door. Out-of-state and
  no-admissible-input carry no denier — nothing judged, the machine
  and the acceptance set answered.

  PUBLIC SINCE waymark-euj, and the reason is a rule about second
  opinions: `outcome`'s `the-door-is-open-now` stages a piece against
  ANOTHER kind's door and has to judge that door exactly as the
  household's own screen will, or a staged button and a rendered one
  would disagree about the same row on the same morning. A wall that
  re-derived availability would be that second opinion, and it would
  be wrong first — so it calls this instead.

  ONE SEAM, RECORDED: the reason renders over the row as handed in,
  where the envelope renders it over the redacted/hashed projection.
  A caller holding a full row (a guard inside a write) has already
  read it; a caller that must not print a concealed field hands in the
  projection it may print."
  [rdef action row ctx]
  (let [aname (keyword (name action))
        declared (get-in rdef [:actions aname])]
    (when (and declared (not (:bulk declared)))
      (let [defn' (judgment/resolve-action rdef (assoc declared :name aname)
                                           (:law-revision row))
            state (keyword (name (:state row)))]
        (if (contains? (:from defn') state)
          (let [{:keys [status deny denier]} (probe-transition rdef defn' row ctx)]
            (case status
              :available (if-some [field (empty-required-admission
                                          defn' row ctx)]
                           {:status :unavailable
                            :reason (:reason (no-admissible-entry defn' field))}
                           {:status :available})
              :unavailable (cond-> {:status :unavailable
                                    :reason (g/render-reason denier deny row)
                                    :denier denier}
                             (seq (g/remedy-doors denier))
                             (assoc :remedies (g/remedy-doors denier)))
              :hidden {:status :hidden}))
          (if (probe-hidden-only? defn' row ctx)
            {:status :hidden}
            (let [entry (out-of-state-entry rdef defn' state)]
              (cond-> {:status :unavailable :reason (:reason entry)}
                (:remedies entry) (assoc :remedies (:remedies entry))))))))))

;; ── parts: placed actions re-rendered per data item ─────────────────

(defn- key-acceptance-leaves
  "[[leaf #{stringified admitted}] …] for the single-field acceptance
  leaves judging the part key, in guard order: per item, the FIRST
  leaf whose set excludes the key is exactly the denier enforcement
  would name. A leaf that declines to constrain (nil) drops out."
  [defn' field row ctx]
  (into []
        (keep (fn [leaf]
                (when (and (:accepts leaf) (not (:relation leaf))
                           (= [field] (:judges leaf)))
                  (when-some [vals (g/admitted leaf row ctx)]
                    [leaf (into #{} (map str) vals)]))))
        (mapcat g/iter-leaves (:guards defn'))))

(defn- relation-tuple-sets
  "The relation leaves judging the part key, with their admitted
  tuples — computed once per action, filtered per item."
  [defn' field row ctx]
  (into []
        (keep (fn [leaf]
                (when (and (:relation leaf) (:accepts leaf)
                           (some #{field} (:judges leaf)))
                  (when-some [tuples (g/admitted leaf row ctx)]
                    {:judges (:judges leaf) :tuples tuples}))))
        (mapcat g/iter-leaves (:guards defn'))))

(defn- item-relation-enums
  "The per-item relation fold: tuples matching the item's key value
  become the other judged field's enum (2-field relations; wider ones
  only gate admissibility). → {field [values]}, or :inadmissible when
  some relation admits nothing for this key."
  [rels field kv]
  (reduce
   (fn [enums {:keys [judges tuples]}]
     (let [ki (long (.indexOf ^java.util.List judges field))
           matching (filterv (fn [tup]
                               (and (= (count tup) (count judges))
                                    (let [v (nth tup ki)]
                                      (or (= v kv) (= (str v) (str kv))))))
                             tuples)]
       (cond
         (empty? matching) (reduced :inadmissible)
         (not= 2 (count judges)) enums
         :else
         (let [oi (- 1 ki)
               other (nth judges oi)
               vals (into [] (comp (map #(nth % oi)) (distinct)
                                   (map encode-enum))
                          matching)]
           (update enums other
                   (fn [prev] (if prev (filterv (set vals) prev) vals)))))))
   {}
   rels))

(defn- bind-part-entry
  "The per-item projection of an action entry: the scope key becomes
  a const (the user never re-picks the row they clicked — its folded
  enum drops), relation-admitted values for this key fold as the
  other judged field's enum, and effort recomputes with the key
  pre-bound. The :draft advert drops (ns docstring: recorded punt)."
  [entry defn' key-field kv rel-enums]
  (let [entry (dissoc entry :draft)
        entry (if (:input entry)
                (update entry :input
                        (fn [js]
                          (reduce-kv
                           (fn [j f vs]
                             (if (get-in j [:properties f])
                               (update-in j [:properties f]
                                          (fn [prop]
                                            (assoc prop :enum
                                                   (if-some [prev (:enum prop)]
                                                     (filterv (set vs) prev)
                                                     vs))))
                               j))
                           (update-in js [:properties key-field]
                                      #(-> % (dissoc :enum)
                                           (assoc :const (encode-enum kv))))
                           rel-enums)))
                entry)]
    (assoc entry :effort (demand/effort defn' (:input entry) key-field))))

(defn- parts-of
  "The parts namespace over the FINAL actions map (visibility rides
  for free): {scope-path {:key kw :items [{:key … :item enc-data
  (:actions {}) (:unavailable {})} …]}}. Every data item appears —
  the group mirrors the array, so a client renders rows for the whole
  scope; items the acceptance set excludes narrate per item, items a
  relation empties stay silent (ns docstring). Batch B: a redacted
  part path — or a denied scope key — drops the group whole (the item
  documents, or the const-bound key, would re-name what the grant
  hides)."
  [rdef row ctx by-name actions enc-data field? arg?]
  (reduce-kv
   (fn [parts aname entry]
     (let [defn' (get by-name aname)
           scope (when defn' (get-in rdef [:part-scopes (:place defn')]))]
       (if-not (and scope
                    (or (nil? field?) (field? (:kind rdef) (:path scope)))
                    (or (nil? arg?) (arg? (:kind rdef) aname (:key scope))))
         parts
         (let [{:keys [path key]} scope
               items (vec (get-in row [:data path]))
               enc-items (vec (get enc-data path))]
           (if (empty? items)
             parts
             (let [leaves (key-acceptance-leaves defn' key row ctx)
                   rels (relation-tuple-sets defn' key row ctx)]
               (update parts path
                 (fn [group]
                   (let [group (or group
                                   {:key key
                                    :items (mapv (fn [it enc]
                                                   {:key (encode-enum (get it key))
                                                    :item enc
                                                    :actions {}})
                                                 items enc-items)})]
                     (update group :items
                       (fn [ivec]
                         (mapv
                          (fn [it ientry]
                            (let [kv (get it key)
                                  denier (some (fn [[leaf allowed]]
                                                 (when-not (contains? allowed (str kv))
                                                   leaf))
                                               leaves)
                                  enums (when-not denier
                                          (item-relation-enums rels key kv))]
                              (cond
                                denier
                                (update ientry :unavailable assoc aname
                                        {:reason (g/render-reason
                                                  denier
                                                  (t/deny {:vars {key kv}})
                                                  row)})

                                (= :inadmissible enums) ientry

                                :else
                                (update ientry :actions assoc aname
                                        (bind-part-entry entry defn' key kv
                                                         enums)))))
                          items ivec))))))))))))
   {}
   actions))

;; ── links: the declared relations, compiled ─────────────────────────

(def ^:private forward-suffix
  "The public filter grammar a forward join compiles onto: target
  rows where theirs OP ours-value (waymark9 _FORWARD_SUFFIX, minus
  the strict ops the checks already refuse on links)."
  {:= "" :<= "_gte" :>= "_lte"})

(defn- enc-param ^String [v]
  (URLEncoder/encode (str v) StandardCharsets/UTF_8))

(defn- plural-of [resources kind]
  (or (:plural (get resources kind)) (str (name kind) "s")))

(defn- edge-link [rdef row resources {:keys [edge kind]}]
  (when-some [e (get (:related rdef) edge)]
    (let [params (mapv (fn [[ours op theirs]]
                         (when-some [v (get-in row [:data ours])]
                           (str (name theirs) (forward-suffix op)
                                "=" (enc-param (encode-enum v)))))
                       (:on e))]
      (when (every? some? params)
        {:href (str "/api/" (plural-of resources (:kind e))
                    "?" (str/join "&" params))
         :kind (name (or kind (str (name (:kind e)) "_collection")))}))))

(defn- owns-link [rdef row resources {:keys [owns kind where]}]
  ;; a declared :where narrows the compiled href (state=on_recipe) —
  ;; splice-embeds parses it through the collection grammar and LOCKS
  ;; it exactly like the :via join key
  (when-some [e (some #(when (= owns (:kind %)) %) (:owns rdef))]
    (let [wire-val #(if (keyword? %) (name %) (encode-enum %))]
      {:href (str "/api/" (plural-of resources (:kind e))
                  "?" (name (:via e)) "=" (enc-param (:id row))
                  (apply str
                         (map (fn [[f v]]
                                (str "&" (name f) "="
                                     (enc-param
                                      (if (coll? v)
                                        (str/join "," (map wire-val v))
                                        (wire-val v)))))
                              (sort-by key where))))
       :kind (name (or kind (str (name (:kind e)) "_collection")))})))

(def ^:private href-placeholder #"\{(id|data\.[A-Za-z0-9_]+)\}")

(defn- template-link [row {:keys [href kind] :as ld}]
  (let [missing (volatile! false)
        out (str/replace href href-placeholder
                         (fn [[_ token]]
                           (let [v (if (= "id" token)
                                     (:id row)
                                     (get-in row [:data (keyword (subs token 5))]))]
                             (if (some? v)
                               (str (encode-enum v))
                               (do (vreset! missing true) "")))))]
    (when-not @missing
      (cond-> {:href out}
        kind (assoc :kind (name kind))
        ;; a byte route: the client opens it in the browser, not
        ;; through an in-app router (the redirect must reach the
        ;; user agent)
        (:download ld) (assoc :download true)
        ;; a hop that leaves this engine: same browser navigation,
        ;; honest name — never advertised as bytes
        (:external ld) (assoc :external true)))))

;; mirrors waymark10.server.collections/page-size-default and
;; page-size-max — duplicated, not required, because collections.clj
;; already requires this namespace (splice-embeds reads the same
;; rendered links back); a shared def would need a third namespace
;; neither wants
(def ^:private embed-limit-default 25)
(def ^:private embed-limit-max 100)

(defn- render-links
  "The declared :links of one row. resources is the engine's kind
  map (ctx-opts :resources) for target plurals. A truthy :embed
  advertises its EFFECTIVE :limit/:max-limit (declared, else the
  framework defaults) rather than a bare true, so a client can read
  the grid affordance's bounds straight off the envelope. A link that
  declares :states is left out of a row in any other state."
  [rdef row resources link-doors]
  (into (seams/lent-links link-doors (:kind rdef) row)
        (keep (fn [{:keys [rel summary badge embed states] :as ld}]
                (when-some [entry (when (or (nil? states)
                                            (contains? states (some-> (:state row) name keyword)))
                                    (cond
                                      (:edge ld) (edge-link rdef row resources ld)
                                      (:owns ld) (owns-link rdef row resources ld)
                                      (:href ld) (template-link row ld)))]
                  [rel (cond-> entry
                         summary (assoc :summary summary)
                         embed (assoc :embed
                                      {:limit (or (:limit (when (map? embed) embed))
                                                  embed-limit-default)
                                       :max-limit (or (:max-limit (when (map? embed) embed))
                                                      embed-limit-max)})
                         (some? (get-in row [:data badge]))
                         (assoc :badge (encode-enum
                                        (get-in row [:data badge]))))])))
        (:links rdef)))

;; ── the field projection (batch B) ──────────────────────────────────

(defn- redacted-fields
  "The declared data fields — stored and :computed — this visibility
  hides for the kind — nil when the request is unscoped or hides
  nothing."
  [rdef visibility]
  (when-some [field? (:field? visibility)]
    (let [hashed? (or (:hashed? visibility) (constantly false))]
      (not-empty
       (-> (into #{} (remove #(field? (:kind rdef) %))
                 (schema/entry-keys (:schema rdef)))
           ;; a :computed field the grant admits only as a token is
           ;; concealed whole: there is no stored value to tokenize
           (into (remove #(and (field? (:kind rdef) %)
                               (not (hashed? (:kind rdef) %))))
                 (keys (:computed rdef))))))))

(defn- hashed-fields
  "The declared data fields this visibility admits ONLY as tokens
  (waymark-rci's third disposition) — nil when unscoped or none."
  [rdef visibility]
  (when-some [hashed? (:hashed? visibility)]
    (not-empty
     (into #{} (filter #(hashed? (:kind rdef) %))
           (schema/entry-keys (:schema rdef))))))

(defn- hash-view
  "The row with hashed fields' raw values replaced by their tokens —
  the one view summaries, links, displays and parts read after the
  guards have probed the FULL row, so nothing downstream can leak
  what the disposition concealed."
  [rdef row visibility hashed]
  (cond-> row
    (seq hashed)
    (update :data
            #(reduce (fn [d f]
                       (if (contains? d f)
                         (assoc d f ((:hash visibility)
                                     (:kind rdef) f (get d f)))
                         d))
                     % hashed))))

(defn- unwrap-maybe
  [s] (if (and (vector? s) (= :maybe (first s))) (second s) s))

(defn grid-fields
  "The bounded column set a summary/embedded item's :fields projects
  from :data — every schema-declared field EXCEPT a :vector (a
  part-scoped sub-item or array doesn't fit a flat cell; a vocab
  array already surfaces via facetChips/x-facets, nothing lost). A
  prose-widget field stays off the rows (up to 8000 chars — too
  large to ship on every row of a paginated page) UNLESS its
  declaration opts in with :x-display {:teaser true} — then it rides
  as a bounded TEASER: the projection site truncates it
  (prose-teaser), the saved-view card finds it on the wire, and the
  table shows it as a second line, never a column. entry-map's
  :schema is the raw child form, [:maybe …] for an optional field,
  so the vector check unwraps it first the same way
  schema/field-schema does — otherwise an optional vector field
  would wrongly read as a column. Public: the same rule envelope's
  :fields uses is what waymark10.test.conformance checks
  summary items against, so there is one rule, never two that could
  drift."
  [rdef]
  (into #{}
        (keep (fn [[f {:keys [properties schema]}]]
                (let [s (unwrap-maybe schema)]
                  (when-not (or (and (vector? s) (= :vector (first s)))
                                (and (= "prose" (get-in properties
                                                        [:x-display :widget]))
                                     (not (get-in properties
                                                  [:x-display :teaser]))))
                    f))))
        (concat (schema/entry-map (:schema rdef))
                ;; a :computed field rides the same rule, its
                ;; :x-display standing where an entry's properties do
                (map (fn [[f {:keys [x-display] s :schema}]]
                       [f {:properties {:x-display x-display} :schema s}])
                     (:computed rdef)))))

(defn teaser-fields
  "The teaser-flagged prose fields of a kind — the ones :fields
  carries truncated, and the ones a table renders as a quiet second
  line instead of a column."
  [rdef]
  (into #{}
        (keep (fn [[f {:keys [properties]}]]
                (when (and (= "prose" (get-in properties [:x-display :widget]))
                           (get-in properties [:x-display :teaser]))
                  f)))
        (schema/entry-map (:schema rdef))))

(def ^:private teaser-length 240)

(defn- prose-teaser
  "Truncate prose values in a projected :fields map — the teaser ends
  in an ellipsis so a cut is never mistaken for the whole."
  [fields rdef]
  (reduce (fn [m f]
            (let [v (get m f)]
              (if (and (string? v) (> (count v) teaser-length))
                (assoc m f (str (subs v 0 (dec teaser-length)) "…"))
                m)))
          fields
          (teaser-fields rdef)))

(def ^:private summary-data-token #"\{data\.([A-Za-z0-9_]+)")

(def ^:private uuid-shaped
  #"[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

(defn- summary-ref-target
  "[kind id] of the row one summary field's value names, nil when it
  names none: a plain `:kind` ref, a `{:kind-from f}` ref whose sibling
  f holds the kind, or a `{:principal true}` ref spelled `kind:id`."
  [props data v]
  (let [xr (:x-ref props)]
    (cond
      (:kind props) [(:kind props) v]
      (:kind-from xr) (when-some [k (get data (:kind-from xr))]
                        [(keyword (name k)) v])
      (:principal xr) (let [[k id] (str/split v #":" 2)]
                        (when (and id (not (str/blank? k)))
                          [(keyword k) id])))))

(defn- name-summary-refs
  "The row with each ref field its summary template reads holding the
  NAME of the row it mentions instead of its id (ticket 2f35a7b5): the
  head of the target's own summary line, as the ctx-opts hook
  (fn [kind id]) → {:summary …} answers it — one instance a request,
  so a page of N rows naming one seat reads that seat once. A ref the
  hook does not answer (deleted, outside the reader's grant) reads
  `<kind> 1a2b3c4d`, never the whole uuid. A hashed field is a token,
  not an id, and is left alone; no hook, no change."
  [rdef row hashed ref-summary]
  (if-not ref-summary
    row
    (let [entries (schema/entry-map (:schema rdef))
          data (:data row)]
      (reduce
       (fn [row [_ f]]
         (let [f (keyword f)
               v (get data f)
               v (if (uuid? v) (str v) v)
               [kind id] (when (and (string? v)
                                    (not (contains? (or hashed #{}) f)))
                           (summary-ref-target
                            (:properties (get entries f)) data v))]
           (if-not kind
             row
             (let [line (:summary (ref-summary kind id))
                   label (if (string? line)
                           (first (str/split line #" · " 2))
                           (when (re-matches uuid-shaped id)
                             (str (name kind) " " (subs id 0 8))))]
               (cond-> row
                 (not (str/blank? label)) (assoc-in [:data f] label))))))
       row
       (re-seq summary-data-token (str (:summary rdef)))))))

(defn- project-summary
  "The honesty trap, closed (ns docstring): a summary template that
  reads a redacted field renders as the honest generic line, never as
  the template over hidden values. A ref field the template reads is
  named, not printed as an id (name-summary-refs)."
  ([rdef row redacted hashed ref-summary]
   (let [named #(assoc (name-summary-refs rdef row hashed ref-summary)
                       :kind (:kind rdef))]
     (cond
       (and (seq redacted)
            (some #(contains? redacted (keyword (second %)))
                  (re-seq summary-data-token (str (:summary rdef)))))
       (str (summary/state-label (:kind rdef)) " · "
            (summary/state-label (:state row)))

       ;; a :summary-fn reads fields its template does not name, so under
       ;; ANY redaction the template answers and the composer does not
       (seq redacted)
       (summary/render (:summary rdef) (named))

       :else
       (summary/line rdef (named)))))
  ;; THE LINE A TEMPLATE CANNOT SAY (ticket ea061a48). A kind's
  ;; :summary-line is `(fn [row ctx])` → the line, or nil for the
  ;; template. It is asked only where a render lends its ctx-opts — the
  ;; envelope — and reads the clock (:now) and other rows (:read), which
  ;; the template grammar has neither of. It is handed the row WITHOUT
  ;; its redacted fields, so it can say nothing the projection hides; a
  ;; blank answer or a throw falls back to the template, and a read
  ;; never fails because of it.
  ([rdef row redacted hashed ref-summary ctx-opts]
   (or (when-some [line (:summary-line rdef)]
         (try
           (some-> (line (cond-> row
                           (seq redacted)
                           (update :data #(apply dissoc % redacted)))
                         {:now (:now ctx-opts)
                          :read (or (:read ctx-opts)
                                    (:read (:evidence-reads ctx-opts)))})
                   str not-empty)
           (catch Exception e
             (binding [*out* *err*]
               (println (str "waymark10 summary line [" (name (:kind rdef))
                             "] failed on " (:id row) ": " (ex-message e))))
             nil)))
       ;; a :summary-fn reads the clock this render was lent, not the
       ;; wall clock (ticket d10e6c45)
       (binding [summary/*now* (or (:now ctx-opts) summary/*now*)]
         (project-summary rdef row redacted hashed ref-summary)))))

(defn target-summary
  "One row's summary line as THIS visibility may read it — the
  envelope's own :summary without the probe, for the reader that only
  wants the label of a row another row names (ticket 6ef1473c). The
  same honesty holds: a template over a redacted or secret field
  answers the generic line, over a hashed one its token."
  [rdef row visibility]
  (let [secret (not-empty (schema/secret-fields (:schema rdef)))
        redacted (not-empty (into (set (redacted-fields rdef visibility))
                                  secret))
        hashed (not-empty (reduce disj (set (hashed-fields rdef visibility))
                                  (or secret #{})))]
    ;; a ref this row's own summary reads is not followed a second row
    ;; deep: it reads `<kind> 1a2b3c4d`
    (project-summary rdef (hash-view rdef row visibility hashed) redacted
                     hashed (constantly nil))))

(defn- ref-labels
  "The envelope's `refs` block: for each plain `:kind` ref field this
  reader holds a value in, the target's {:href :summary} as the
  ctx-opts :ref-summary hook answers it. The hook answers nil for a
  row the reader's grant does not admit, and that field is then ABSENT
  — its id stays bare, exactly as a failed read would leave it. A
  listed ref and a hashed one (a token, not an id) are left alone; no
  hook, no block."
  [rdef enc-data hashed ref-summary]
  (when ref-summary
    (into {}
          (keep (fn [{:keys [field kind listed]}]
                  (let [v (get enc-data field)]
                    (when (and (not listed)
                               (or (string? v) (uuid? v))
                               (not (contains? hashed field)))
                      (when-some [entry (ref-summary kind (str v))]
                        [field entry])))))
          (schema/ref-fields (:schema rdef)))))

(defn- documents-block
  "The envelope's `documents` block (docs/spec-documents.md §2): for each
  :waymark/document field this reader holds a value in, each file's
  {:id :added_by :added_at} as the ctx-opts :document-log hook reads
  them off the attachment's own log — the row stores nothing but the
  ref. A scalar field answers one entry, a list one per file; a file
  the hook answers nil for is left out. No hook, no block."
  [rdef enc-data hashed document-log]
  (when document-log
    (into {}
          (keep (fn [[f {:keys [properties]}]]
                  (let [v (get enc-data f)
                        one #(some-> (document-log (str %)) (assoc :id (str %)))]
                    (when (and (:waymark/document properties)
                               (some? v)
                               (not (contains? hashed f)))
                      (if (sequential? v)
                        (when-some [es (seq (keep one v))] [f (vec es)])
                        (when-some [e (one v)] [f e]))))))
          (schema/entry-map (:schema rdef)))))

(defn- project-display
  "Top-level :display, resolved per row (the recorded demand, landed:
  authored in three mealplan10 kinds, consumed nowhere until now).
  :title is a summary-grammar template; the honesty trap holds — a
  title reading a redacted field renders the generic label instead.
  Reserved-but-optional on the wire, the :parts precedent: only kinds
  that declare :display carry it."
  [rdef row redacted]
  (when-some [d (:display rdef)]
    (let [title (:title d)
          hidden? (and (seq redacted) (string? title)
                       (some #(contains? redacted (keyword (second %)))
                             (re-seq summary-data-token (str title))))]
      (cond-> d
        (string? title)
        (assoc :title (if hidden?
                        (summary/state-label (:kind rdef))
                        (summary/render title (assoc row :kind (:kind rdef)))))))))

(defn- redact-row
  "The public view of the row: redacted data fields removed — the one
  value the summary/link passes read, so a hidden field omits its
  link exactly as a nil value would."
  [row redacted]
  (cond-> row
    (seq redacted) (update :data #(apply dissoc % redacted))))

;; ── the envelope ────────────────────────────────────────────────────

;; ── computed fields ─────────────────────────────────────────────────

(defn- computed-data
  "The kind's :computed fields for one DECODED row, encoded as a
  stored field of the same schema would be; the ones this request
  conceals (redacted) are never computed. Each fn reads the row and a
  read-only ctx (:read/:find — no writes, no invoke — and :rdef-of,
  the registry consult a write's ctx carries, where the render lends
  its :resources). A field that
  declares `:reads? true` renders nil when this render lends no :read:
  a wrong answer is worse than none (ticket 82589f6e). A throw prints
  one warning and the field renders nil: a read never fails because
  of it."
  [rdef row ctx-opts redacted]
  (when-some [computed (not-empty (apply dissoc (:computed rdef) redacted))]
    (let [hooks (:evidence-reads ctx-opts)
          cctx {:read (or (:read ctx-opts) (:read hooks))
                :find (or (:find ctx-opts) (:find hooks))
                ;; the request's own clock, for a field that reads time
                :now (:now ctx-opts)
                ;; the engine's services, for a field that reads a
                ;; feature (the seat's held_reason reads "clone")
                :services (:services ctx-opts)
                ;; a close's :reconciles sides, summed over the period
                ;; (docs/spec-ledger-money.md §7)
                :balance-over (or (:balance-over ctx-opts) (:balance-over hooks))
                ;; a consumer's cursor by name (docs/spec-events.md E-4.4)
                :cursor (or (:cursor ctx-opts) (:cursor hooks))
                :rdef-of (when-some [rs (:resources ctx-opts)]
                           (fn [token]
                             (let [t (name token)]
                               (or (get rs (keyword t))
                                   (some (fn [[_ r]] (when (= t (:plural r)) r))
                                         rs)))))}]
      (into {}
            (map (fn [[f {s :schema compute :fn reads? :reads?}]]
                   [f (when-some [v (when (or (not reads?) (:read cctx))
                                      (try (compute row cctx)
                                         (catch Exception e
                                           (binding [*out* *err*]
                                             (println (str "waymark10 computed field ["
                                                           (name (:kind rdef)) "." (name f)
                                                           "] failed on " (:id row) ": "
                                                           (ex-message e))))
                                           nil)))]
                        (get (schema/encode [:map [f s]] {f v}) f))]))
            computed))))

(defn envelope
  "The v10 wire document (snake string keys, JSON-ready values) for a
  DECODED row. ctx-opts: :principal (default anonymous), :now
  (Instant, required for time-reading guards), :services,
  :visibility (phase 9a) — the per-request grant projection, resolved
  once at the identity boundary: when present, only granted actions
  survive, absent from actions AND unavailable alike (concealment,
  never narration) — :resources (batch A), the engine's kind map for
  link target plurals — and optionally :read/:find (ns docstring),
  the probe-reads hooks the probe ctx carries verbatim (:sum rides
  beside them). :ref-summary (ticket 6ef1473c) is NOT one of those: it
  is `(fn [kind id])` → {:href :summary} or nil, scoped to the
  reader's grant, and when present the envelope carries a `refs` block
  of {field {href, summary}} for its plain `:kind` refs (ref-labels)."
  [rdef row {:keys [principal now services visibility resources]
             :as ctx-opts}]
  (let [ctx (t/ctx {:principal (or principal t/anonymous)
                    :now now :services services :mode :probe
                    ;; the presented leash rides the probe too
                    ;; (waymark-sfe): a wall that opens for a granted
                    ;; agent must ADVERTISE the door it will open, or
                    ;; the envelope narrates a refusal the invoke will
                    ;; not make — advertisement equals enforcement is
                    ;; this file's whole posture
                    :grant (:grant visibility)
                    :read (:read ctx-opts) :find (:find ctx-opts)
                    ;; …and the aggregate one beside them
                    ;; (waymark-fp62.7.13): the seat's fire door judges
                    ;; the week's fuel with a SUM, and an envelope that
                    ;; could not ask for the number would narrate a
                    ;; wall that has already lifted
                    :sum (:sum ctx-opts)
                    ;; …and the reads a refusing guard's :evidence
                    ;; fns alone may use, so an unavailable entry
                    ;; names what the POST's refusal would
                    :evidence-reads (:evidence-reads ctx-opts)
                    ;; …and the log's own hook (docs/spec-undo.md): an
                    ;; undo door's availability is a fact about the
                    ;; clock and about whose hand is asking, so a probe
                    ;; that could not read the last transition would
                    ;; advertise a way back that had already expired
                    :last-transition (:last-transition ctx-opts)
                    ;; …and the day a row entered a state, which a
                    ;; :keep counting from {:state s} reads
                    :entered-at (:entered-at ctx-opts)
                    ;; …and the house's calendar (docs/spec-calendar-time.md
                    ;; §6): a guard that reads today — retention-has-passed
                    ;; among them — must read it in the zone the invoke
                    ;; and the sweep read it in, not in UTC
                    :calendar (:calendar ctx-opts)})
        self (str "/api/" (:plural rdef) "/" (:id row))
        state (:state row)
        ;; the field/argument projection closures (batch B) — guards
        ;; still probe over the FULL row below; only what leaves the
        ;; building projects
        field? (:field? visibility)
        arg? (:arg? visibility)
        ;; the secret disposition (waymark-kyg): declared on the
        ;; schema entry, computed from the LAW, never from a
        ;; visibility — the third always-on set beside redacted and
        ;; hashed. A secret field folds into redacted here, so every
        ;; downstream pass (data, links, the summary/display honesty
        ;; trap) conceals it on unscoped requests too.
        secret (not-empty (schema/secret-fields (:schema rdef)))
        redacted (not-empty (into (set (redacted-fields rdef visibility))
                                  secret))
        ;; the hashed/concealed row is built BEFORE the probe so the
        ;; unavailable narration can render its reasons over public-row
        ;; (the already-concealed row) — a guard's :vars-fn garnish must
        ;; never surface a secret or redacted value the projection
        ;; hides, though the probe below still judges the FULL row. A
        ;; secret field never tokenizes: concealment outranks the
        ;; grant's hashed disposition.
        hashed (not-empty (reduce disj (set (hashed-fields rdef visibility))
                                  (or secret #{})))
        hrow (hash-view rdef row visibility hashed)
        public-row (redact-row hrow redacted)
        ;; the row's law resolves the probe's guards too (phase 5):
        ;; advertisement equals enforcement, per row
        resolved (map #(judgment/resolve-action rdef % (:law-revision row))
                      (remove :bulk (machine/actions-seq rdef)))
        by-name (into {} (map (juxt :name identity)) resolved)
        {:keys [actions unavailable]}
        (reduce
         (fn [acc defn']
           (if (contains? (:from defn') state)
             (let [{:keys [status deny denier]} (probe-transition rdef defn' row ctx)]
               (case status
                 :available
                 (if-some [field (empty-required-admission defn' row ctx)]
                   (assoc-in acc [:unavailable (:name defn')]
                             (shut-display (no-admissible-entry defn' field)
                                           defn'))
                   (assoc-in acc [:actions (:name defn')]
                             (action-entry defn' rdef self row ctx arg?)))
                 :unavailable (assoc-in acc [:unavailable (:name defn')]
                                        (shut-display
                                         (unavailable-entry denier deny public-row)
                                         defn'))
                 :hidden acc))
             (if (probe-hidden-only? defn' row ctx)
               acc
               (assoc-in acc [:unavailable (:name defn')]
                         (shut-display (out-of-state-entry rdef defn' state)
                                       defn')))))
         {:actions {} :unavailable {}}
         resolved)
        ;; the engine-injected adopt (phase 5): a row living under an
        ;; older law than the kind's current one affords stepping
        ;; forward — unless the machine declares its own :adopt
        actions (if (and (:current-law rdef)
                         (:law-revision row)
                         (< (:law-revision row) (:current-law rdef))
                         (not (contains? (:terminal rdef) state))
                         (not (contains? (:actions rdef) :adopt)))
                  (assoc actions :adopt
                         {:method "POST"
                          :href (str self "/-/adopt")
                          :effect {:to (name state)}
                          :safety {:idempotent true :reversible false
                                   :confirm false}
                          :effort "assent"
                          :display {:label "Adopt the current law"}})
                  actions)
        ;; the visibility projection (phase 9a): a scoped request's
        ;; non-granted actions do not exist — dropped from both maps,
        ;; the engine-injected adopt included
        granted? (when visibility
                   (let [on? (:action-on? visibility)]
                     (fn [[aname _]]
                       (and ((:action? visibility) (:kind rdef) aname)
                            ;; an owner's door is drawn on the
                            ;; owner's row alone
                            (or (nil? on?)
                                (on? (:kind rdef) aname (:id row)))))))
        actions (cond->> actions granted? (into {} (filter granted?)))
        unavailable (cond->> unavailable granted? (into {} (filter granted?)))
        ;; hashed/hrow/public-row are built above the probe (the reasons
        ;; render over public-row); the tokens land over the ORIGINAL
        ;; data — a token is not a date — in enc-data below. The
        ;; redacted view (batch B): absent from data and from the link
        ;; pass; guards above judged the full row
        ;; the :computed fields join the stored ones here — after
        ;; decode, before the projection — so redaction and the grid
        ;; treat them by name like any data field
        ;; a map-of / :any value's keys are a person's, not field
        ;; names: marked here, they cross the wire as written
        enc-data (cond-> (merge (schema/mark-free-form
                                 (:schema rdef)
                                 (schema/encode (:schema rdef) (:data row))
                                 p/verbatim)
                                (computed-data rdef row ctx-opts redacted))
                   (seq redacted) (as-> d (apply dissoc d redacted))
                   (seq hashed)
                   (as-> d (reduce (fn [m f]
                                     (if (contains? m f)
                                       (assoc m f (get-in hrow [:data f]))
                                       m))
                                   d hashed)))
        ;; the grid projection: a bounded, purpose-built column set,
        ;; distinct from :data — envelope-summary dissocs "data" but
        ;; not "fields", so a summary/embedded item keeps just enough
        ;; to render real DataGrid-style columns without carrying the
        ;; whole document (prose text, sub-item vectors) on every row
        ;; of a paginated page
        fields (prose-teaser (select-keys enc-data (grid-fields rdef)) rdef)
        ;; a hashed parts path collapses to one opaque token, a secret
        ;; one conceals whole — the parts group drops rather than
        ;; iterate what the projection hides
        pfield? (if (or (seq hashed) (seq secret))
                  (fn [k f]
                    (let [f (keyword (name f))]
                      (and (or (nil? field?) (field? k f))
                           (not (contains? (or hashed #{}) f))
                           (not (contains? (or secret #{}) f)))))
                  field?)
        ;; parts render over the SURVIVING actions — a concealed placed
        ;; action never re-renders per item
        parts (parts-of rdef hrow ctx by-name actions enc-data pfield? arg?)
        ;; the ref labels read over enc-data — what LEFT the building —
        ;; so a redacted ref field names no target here either
        refs (ref-labels rdef enc-data hashed (:ref-summary ctx-opts))
        documents (documents-block rdef enc-data hashed (:document-log ctx-opts))
        ;; a remote ref that went out of the grant: "gone from laptop"
        ;; (docs/spec-peering.md R-14.19)
        gone (ref-wall/gone-of (:kind rdef) (:id row) enc-data)]
    (p/wire-value
     (cond-> {:waymark "10"
              :kind (name (:kind rdef))
              :self self
              :state (name state)
              :summary (project-summary rdef hrow redacted hashed
                                        (or (:summary-refs ctx-opts)
                                            (:ref-summary ctx-opts))
                                        ctx-opts)
              :data enc-data
              :fields fields
              :actions actions
              :unavailable unavailable
              :links (render-links rdef public-row resources
                                   (:link-doors ctx-opts))
              :meta (cond-> {:version (:version row)
                             :etag (inv/etag (:kind rdef) (:id row) (:version row))}
                      (:updated-at row) (assoc :updated-at (str (:updated-at row)))
                      (:law-revision row) (assoc :law-revision (:law-revision row))
                      ;; the day the kind's :keep lets the row go
                      ;; (docs/spec-documents.md §4), once it has one
                      (map? (:keep rdef))
                      (as-> m (if-some [d (retention/due-on
                                           (:keep rdef) row (:entered-at ctx-opts)
                                           (retention/zone-of (:calendar ctx-opts)))]
                                (assoc m :retained-until (str d))
                                m)))}
       (seq parts) (assoc :parts parts)
       (seq refs) (assoc :refs refs)
       (seq documents) (assoc :documents documents)
       (seq gone) (assoc :gone gone)
       (:display rdef) (assoc :display (project-display rdef hrow redacted))))))

(defn envelope-stub
  "The rows=none item (batch A): no probe runs — actions and
  unavailable are null, EXPLICITLY UNKNOWN (the spec's answer for a
  page that declined to pay per-row probes; a follow-up GET tells).
  State, summary, links and meta stay — they cost nothing (and they
  project like the full envelope's: batch B's redaction holds at
  every depth)."
  [rdef row {:keys [resources visibility link-doors summary-refs now]}]
  (let [secret (not-empty (schema/secret-fields (:schema rdef)))
        redacted (not-empty (into (set (redacted-fields rdef visibility))
                                  secret))
        hashed (not-empty (reduce disj (set (hashed-fields rdef visibility))
                                  (or secret #{})))
        hrow (hash-view rdef row visibility hashed)
        public-row (redact-row hrow redacted)]
    (p/wire-value
     {:waymark "10"
      :kind (name (:kind rdef))
      :self (str "/api/" (:plural rdef) "/" (:id row))
      :state (name (:state row))
      :summary (binding [summary/*now* (or now summary/*now*)]
                 (project-summary rdef hrow redacted hashed summary-refs))
      :actions nil
      :unavailable nil
      :links (render-links rdef public-row resources link-doors)
      :meta (cond-> {:version (:version row)
                     :etag (inv/etag (:kind rdef) (:id row) (:version row))}
              (:updated-at row) (assoc :updated-at (str (:updated-at row)))
              (:law-revision row) (assoc :law-revision (:law-revision row)))})))

(defn envelope-summary
  "Depth summary: the full envelope minus data, parts AND refs (a ref
  label names a data field, so it leaves with data) — state,
  summary, fields (the bounded grid-column projection — envelope
  only ever dissocs \"data\"/\"parts\" here, so fields rides through
  unchanged), the COMPLETE actions/unavailable partition, links and
  meta stay (collection items; ?depth=summary). ctx-opts :rows :none
  is the cheap stub instead (see envelope-stub), which stays
  fields-free too — it costs nothing on purpose."
  [rdef row ctx-opts]
  (if (= :none (:rows ctx-opts))
    (envelope-stub rdef row ctx-opts)
    (dissoc (envelope rdef row ctx-opts) "data" "parts" "refs")))
