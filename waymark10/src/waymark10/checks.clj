(ns waymark10.checks
  "The fail-fast gate: the import-time validator battery over the
  normalized resource map, ported one-for-one by name from waymark9
  core/checks.py. A declaration that fails never serves a request.

  run-all returns {:warnings [str …] :info [str …]} or throws the
  named check's definition error (ex-data carries {:check <name>}).
  Warnings are \"[check-name] …\" strings the resource gate surfaces on
  *err*. Info lines are listed beside them and never count as one.

  Phase-2 punts: check-when (conditional demand) and check-authored
  wait for their features. The assembly-time battery — check-refs,
  check-owns, check-related, cross-kind derived inputs — lives in
  waymark10.checks-assembly and runs at registry construction;
  check-touches and check-compounds remain unported."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [waymark10.declaration :as declaration]
            [waymark10.expr :as expr]
            [waymark10.guards :as g]
            [waymark10.machine :as machine]
            [waymark10.measures :as measures]
            [waymark10.schema :as schema]
            [waymark10.server.store :as store]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(defn- err [rmap check msg]
  (throw (t/definition-error
          (str (name (:kind rmap)) " [" (name check) "] " msg)
          {:check check})))

(def ^:private snake #"[a-z][a-z0-9_]*")

(def ^:private waivable #{:altitude :edit-shape :large-effort :ref-unjudged :required})

(def ^:private long-text-budget 280)

;; ── shared introspection ────────────────────────────────────────────

(defn- leaf-guards [a] (mapcat g/iter-leaves (:guards a)))

(defn- input-keys [a] (when (:input a) (set (schema/entry-keys (:input a)))))

(defn- data-keys [r] (set (schema/entry-keys (:schema r))))

(defn- item-map-form
  "The [:map …] item form of a vector-of-map field, nil otherwise."
  [form k]
  (when-some [s (schema/field-schema form k)]
    (when (and (vector? s) (= :vector (first s)))
      (let [item (last s)]
        (when (and (vector? item) (= :map (first item)))
          item)))))

(defn- nested-map-form
  "The [:map …] form of a field holding a nested map — bare, or under
  :maybe (field-schema unwraps it) — nil otherwise. The sub-form a
  client renders for a labelled nested map (waymark-au42)."
  [form k]
  (when-some [s (schema/field-schema form k)]
    (when (and (vector? s) (= :map (first s)))
      s)))

;; ── the machine ─────────────────────────────────────────────────────

(defn- check-tokens [r]
  (let [states (set (:states r))
        snake? #(boolean (re-matches snake (name %)))]
    (when-not (snake? (:kind r))
      (err r :tokens (str "kind must be a snake_case token, got " (:kind r))))
    (doseq [s (:states r)]
      (when-not (snake? s)
        (err r :tokens (str "state token " s " is not snake_case"))))
    (when-not (contains? states (:initial r))
      (err r :tokens (str "initial state " (:initial r) " is not a declared state")))
    (when-some [unknown (seq (sort (remove states (:terminal r))))]
      (err r :tokens (str "terminal states " (vec unknown) " are not declared states")))
    (when (contains? states :same)
      (err r :tokens (str "state token same is the word `:to :same` spells a "
                          "door that keeps the row's state with; name the state otherwise")))
    (doseq [a (machine/edges-seq r)]
      (when-some [bad (seq (sort (remove states (conj (:from a) (:to a)))))]
        (err r :tokens (str "action " (:name a) " references undeclared states "
                            (vec bad)))))))

(defn- check-reachability [r]
  (let [{:keys [unreachable no-exit]} (machine/dead-states r)
        unreachable (set unreachable)
        no-exit (set no-exit)]
    (doseq [s (:states r) :when (not (contains? (:allow-dead r) s))]
      (when (unreachable s)
        (err r :reachability
             (str "state " s " is unreachable from " (:initial r)
                  " — annotate :allow-dead if intentional")))
      (when (no-exit s)
        (err r :reachability
             (str "state " s " is a dead end: non-terminal with no outgoing "
                  "transitions — annotate :allow-dead if intentional"))))))

(defn- check-terminal-no-exit
  "No action departs a terminal state — because a terminal state is
  where a row's story ended, and a door out of it is a story that did
  not end.

  `:allow-undo` names the doors that may (docs/spec-undo.md). The
  exception is narrow and it is about what the door SAYS rather than
  what it does: an undo does not continue a story, it asserts that the
  last sentence was never spoken — same hand, within minutes, nobody
  else having written since. `check-allow-undo` below holds it to
  that shape; this check only stops asking those doors the question.
  A door that declares `:allow-after-end` is not asked either:
  `check-allow-after-end` holds it to a door that never leaves."
  [r]
  (let [licensed (set (:allow-undo r))]
    (doseq [a (machine/actions-seq r)
            :when (not (contains? licensed (:name a)))
            :when (not (:allow-after-end a))]
      (when-some [dead (seq (sort (set/intersection (:from a) (:terminal r))))]
        (err r :terminal-no-exit
             (str "action " (:name a) " exits terminal state(s) " (vec dead)
                  (when (seq licensed)
                    (str " and is not one of this kind's :allow-undo doors "
                         (vec (sort licensed))))))))))

(defn- check-allow-undo
  "The waiver, held to its own sentence. A door licensed to leave a
  tomb must be a real door, must LAND somewhere still open (an undo
  returns a row to life; a door from one terminal state to another is
  not an undo, it is a reclassification), and must actually need the
  licence — a waiver nobody uses is a waiver nobody can audit, and it
  would go on standing after the door it was written for moved."
  [r]
  (doseq [aname (sort (:allow-undo r))]
    (let [a (get (:actions r) aname)]
      (cond
        (nil? a)
        (err r :allow-undo
             (str ":allow-undo names " aname ", which is not an action of "
                  "this kind"))

        (some (set (:terminal r)) (map :to (machine/expand-same [a])))
        (err r :allow-undo
             (str ":allow-undo " aname " lands in "
                  (some (set (:terminal r)) (map :to (machine/expand-same [a])))
                  ", which is terminal — an undo puts a row back where it "
                  "can be acted on, and a door between two tombs is a "
                  "reclassification wearing an undo's name"))

        (empty? (set/intersection (set (:from a)) (set (:terminal r))))
        (err r :allow-undo
             (str ":allow-undo " aname " departs no terminal state "
                  (vec (sort (:from a)))
                  ", so it needs no licence — remove it, or the waiver "
                  "outlives the door it was written for"))))))

(defn- check-allow-after-end
  "The other licence (ticket 7e60b100, docs/spec-spend.md §3): a door
  that runs on a row whose story ended. It may only because it does
  not continue the story — it keeps the state (`:to :same`), so an
  ended row stays ended, and it names the data keys it writes
  (`:writes`, non-empty), which invoke holds it to."
  [r]
  (doseq [a (sort-by :name (machine/actions-seq r))
          :when (:allow-after-end a)]
    (cond
      (not (machine/same? a))
      (err r :allow-after-end
           (str "action " (:name a) " declares :allow-after-end but lands in "
                (if (machine/several? a) (vec (sort (:to a))) (:to a))
                " — the licence is for a `:to :same` door, which "
                "never moves an ended row"))

      (empty? (:writes a))
      (err r :allow-after-end
           (str "action " (:name a) " declares :allow-after-end with no "
                ":writes — a door on an ended row names the data keys it "
                "writes, and writes no other")))))

(defn- usable-reverse?
  "Unconditional-or-time-based, approximated: no leaf hidden, none
  role-token-gated."
  [action]
  (not-any? #(or (:hide %)
                 (some-> (:requires-token %) (str/starts-with? "role:")))
            (leaf-guards action)))

(defn- check-reversible [r]
  (doseq [a (machine/edges-seq r)
          :when (get-in a [:safety :reversible])
          [src reverses] (sort-by key (machine/reverse-edges r a))]
    (when-not (some usable-reverse? reverses)
      (err r :reversible
           (str "action " (:name a) " declares :reversible true but no "
                "unconditional transition " (:to a) " → " src " exists")))))

(defn- check-one-way [r]
  (doseq [a (machine/edges-seq r)]
    (let [s (:safety a)]
      (when-not (or (:reversible s) (:confirm s) (:one-way s) (:final s))
        ;; self-loops are exempt: re-doing is its own undo
        (when (some #(not= % (:to a)) (:from a))
          (err r :one-way
               (str "action " (:name a) " is irreversible, unconfirmed, and "
                    "leaves the current state — a silent one-way door; declare "
                    ":one-way (acknowledged), :confirm, or an honest reverse")))))))

(defn- check-final
  "A door declaring :final says no door leads back out of where it
  lands (waymark-9u10). One that does makes the sentence a lie — and
  a :final pasted on beside a quiet restore door would silence the
  cheap-reverse policy for nothing — so the two are refused together."
  [r]
  (doseq [a (machine/edges-seq r)
          :when (get-in a [:safety :final])]
    (let [to (:to a)
          out (->> (machine/edges-seq r)
                   (filter #(and (contains? (:from %) to) (not= (:to %) to)))
                   (map :name) sort vec)]
      (when (seq out)
        (err r :final
             (str "action " (:name a) " declares :final — an ending with no "
                  "way back — but " out " lead" (when (= 1 (count out)) "s")
                  " out of " to "; drop the sentence or the door"))))))

;; ── guards ──────────────────────────────────────────────────────────

(defn- check-guard-declarations [r]
  (doseq [a (machine/actions-seq r)
          lg (leaf-guards a)
          :when (seq (:judges lg))]
    (if-not (:input a)
      (err r :guard-declarations
           (str "guard " (:name lg) " on action " (:name a) " judges "
                (vec (:judges lg)) " but the action takes no input"))
      (when-some [missing (seq (remove (input-keys a) (:judges lg)))]
        (err r :guard-declarations
             (str "guard " (:name lg) " on action " (:name a) " judges "
                  (vec missing) ", not field(s) of its input"))))))

(def ^:private placeholder #"\{([A-Za-z0-9_.-]+)\}")

(defn- template-placeholders
  "Root keywords an explain template reads ({date} and {day.date} → :date)."
  [explain]
  (into #{}
        (map (fn [[_ p]] (keyword (first (str/split p #"\.")))))
        (re-seq placeholder (or explain ""))))

(defn- declared-vars
  "Expr guards declare {kw form} garnish; code guards a vector of the
  names their :vars-fn supplies."
  [lg]
  (let [vars (:vars lg)]
    (cond
      (map? vars) (set (keys vars))
      (sequential? vars) (into #{} (map keyword) vars)
      :else #{})))

(defn- orphan-placeholders [lg]
  (let [known (-> (declared-vars lg) (into (:judges lg)) (into (keys (:binders lg)))
                  ;; a first in :evidence binds {name.field} as a binder does
                  (into (keep (fn [[k v]] (when (map? v) k)))
                        (when (map? (:evidence lg)) (:evidence lg))))]
    (seq (sort (remove known (template-placeholders (:explain lg)))))))

(defn- check-guard-templates [r]
  (doseq [a (machine/actions-seq r)
          lg (leaf-guards a)]
    (when-some [orphans (orphan-placeholders lg)]
      (err r :guard-templates
           (str "guard " (:name lg) " on action " (:name a) ": explain references "
                (vec orphans) ", which neither :vars nor its judged fields supply")))))

(defn- check-create-guards [r]
  (let [model-keys (set (schema/entry-keys (or (:create-schema r) (:schema r))))]
    (doseq [top (:create-guards r)
            lg (g/iter-leaves top)]
      (when-some [missing (seq (remove model-keys (:judges lg)))]
        (err r :create-guards
             (str "create guard " (:name lg) " judges " (vec missing)
                  ", not field(s) of the create schema")))
      (when-some [orphans (orphan-placeholders lg)]
        (err r :create-guards
             (str "create guard " (:name lg) ": explain references " (vec orphans)
                  ", which neither :vars nor its judged fields supply"))))))

;; ── the closure rule (design §1) ────────────────────────────────────

(def ^:private constraint-keys
  [:enum :const :format :minimum :maximum :exclusiveMinimum :exclusiveMaximum
   :minLength :maxLength :pattern])

(defn- constrained?
  "Does the published JSON-Schema property give a client anything to go
  on? Enum/const/format/bounds/pattern, a boolean, a declared widget —
  or any non-null anyOf/oneOf branch that does."
  [prop]
  (boolean
   (and (map? prop)
        (or (some #(contains? prop %) constraint-keys)
            (= "boolean" (:type prop))
            (get-in prop [:x-display :widget])
            (some #(and (map? %) (not= "null" (:type %)) (constrained? %))
                  (concat (:anyOf prop) (:oneOf prop)))))))

(defn- check-closure [r]
  (doseq [a (machine/actions-seq r)
          :when (:input a)
          :let [js (delay (schema/json-schema (:input a)))]
          lg (leaf-guards a)
          :when (and (seq (:judges lg)) (nil? (:open lg)))]
    (let [covered (cond-> #{}
                    (:accepts lg) (into (if (:relation lg)
                                          (:judges lg)
                                          [(first (:judges lg))]))
                    (and (:relation lg) (:op lg)) (into (:judges lg)))]
      (doseq [f (:judges lg)
              :when (not (covered f))]
        (when-not (constrained? (get-in @js [:properties f]))
          (err r :closure
               (str "guard " (:name lg) " on action " (:name a) " judges " f
                    ", but nothing tells the client what " f " wants: no accepts, "
                    "no relation, no schema constraint — or acknowledge with :open")))))))

;; ── the surfaces ────────────────────────────────────────────────────

(defn- check-handler-signatures [r]
  (into []
        (keep (fn [a]
                (when-some [h (:handler a)]
                  (when-not (fn? h)
                    (err r :handler-signatures
                         (str "action " (:name a) " :handler is not a function")))
                  (when-not (:waymark10/form (meta h))
                    (str "[handler-signatures] action " (name (:name a))
                         " handler has no stateable identity — declare it with "
                         "defhandler")))))
        (machine/actions-seq r)))

(defn- check-opaque-residue
  "The other half of the stateable-identity sentence (waymark-j82). A
  guard's :check/:accepts is fingerprinted exactly like a handler, and
  a BARE fn has no form to hash: since j82 it hashes by its ADDRESS,
  which is stable but says nothing about the body. So the law records
  where the opacity sits and cannot see it change. Warn where it sits
  — a warning now, the refusal callable-hash promises later. The cure
  is defguard, or a hand-minted :waymark10/form the way
  guards/not-the-field does it."
  [r]
  (into []
        (mapcat (fn [a]
                  (keep (fn [g]
                          (let [h (or (:check g) (:accepts g))]
                            (when (and (fn? h)
                                       (nil? (:when g))
                                       (nil? (:waymark10/form (meta h))))
                              (str "[opaque-residue] guard " (name (:name g))
                                   " on action " (name (:name a))
                                   " has no stateable identity — its "
                                   "fingerprint is its address, so a changed "
                                   "body is invisible to the law; declare it "
                                   "with defguard"))))
                        (:guards a []))))
        (machine/actions-seq r)))

(defn- check-state-field
  "[state-field]: `state` is the row's lifecycle, a column of its own
  beside `id`, so a data field of that name would be shadowed by it in
  every filter, sort and template that names `state`."
  [r]
  (when (contains? (data-keys r) :state)
    (err r :state-field
         (str "declares a data field named state; `state` is the row's "
              "lifecycle, so name the field another way (region, us_state)"))))

(def ^:private template-root #"\{([A-Za-z0-9_]+)")

(defn- check-summary-template [r]
  (let [roots (into #{}
                    (map (comp keyword second))
                    (re-seq template-root (str (:summary r))))
        allowed #{:id :state :data :kind :version}]
    (when (empty? roots)
      (err r :summary-template "summary template reads no field"))
    (when (and (contains? r :summary-line) (not (fn? (:summary-line r))))
      (err r :summary-template
           (str ":summary-line is (fn [row ctx]) → the line, or nil for "
                "the template; the :summary template stays beside it")))
    (when-some [unknown (seq (sort (remove allowed roots)))]
      (err r :summary-template
           (str "summary template references unknown roots " (vec unknown)
                "; allowed: " (vec (sort allowed)))))))

(defn- check-waive-tokens [r]
  (doseq [a (machine/actions-seq r)]
    (when-some [unknown (seq (sort (remove waivable (:waives a))))]
      (err r :waive-tokens
           (str "action " (:name a) " waives unknown usability checks "
                (vec unknown) "; waivable: " (vec (sort waivable)))))))

(def ^:private template-data-field #"\{data\.([A-Za-z0-9_-]+)")

(defn- check-on-fact
  "A kind's :on-fact: a vector of {:fact :becomes :take :input}, each
  naming a derived fact of the kind, heard turning true, and a door of
  the kind it takes [on-fact]. A door that holds for a person's tap is
  [fact-door-held], warning: the house takes it and cannot tap, so the
  call waits on a person every time. The maintainer takes the doors
  (maintainer/take-fact-doors!)."
  [r]
  (when-some [entries (:on-fact r)]
    (when-not (and (sequential? entries) (every? map? entries))
      (err r :on-fact ":on-fact is a vector of {:fact … :becomes true :take … :input {…}}"))
    (let [doors (into {} (map (juxt (comp keyword name :name) identity))
                      (machine/actions-seq r))]
      (doseq [{fact :fact becomes :becomes door :take input :input} entries]
        (when-not (and fact (contains? (:derived r) (keyword (name fact))))
          (err r :on-fact (str ":on-fact names " (pr-str fact)
                               ", which is not a derived fact of this kind")))
        (when-not (contains? #{nil true} becomes)
          (err r :on-fact (str ":on-fact on " (name fact)
                               " hears a fact turning true only; :becomes is true")))
        (when-not (and door (contains? doors (keyword (name door))))
          (err r :on-fact (str ":on-fact on " (name fact) " takes " (pr-str door)
                               ", which is no door of this kind")))
        (when-not (or (nil? input) (map? input))
          (err r :on-fact (str ":on-fact on " (name fact)
                               ": :input is a map of the door's input"))))
      (vec (for [{fact :fact door :take} entries
                 :let [a (get doors (keyword (name door)))]
                 :when (some :hold (concat (:guards a) (leaf-guards a)))]
             (str "[fact-door-held] warning: " (name (:kind r)) " :on-fact on " (name fact)
                  " takes " (name door) ", which holds for a person's tap. The house"
                  " cannot tap, so every call it makes waits on a person."))))))

(defn- check-purge
  "A :purge true door is legal erasure (docs/spec-documents.md §5): it
  is confirm, an agent's call to it is held for a person's tap
  [purge-unheld], it ends in a terminal state [purge-terminal], and it
  waives :required when it clears a field the schema requires
  [purge-required] — no per-state requiredness, the door says it. A
  :summary that reads a field the purge clears needs :retain {:data
  true} [purge-summary]: the purge re-renders each old log line's
  summary from its redacted `after`, and only a retained document has
  one. A :summary-line fn is opaque, so it is taken to read anything:
  a purge door beside one needs :retain {:data true} too."
  [r]
  (doseq [a (machine/actions-seq r)
          :when (some? (:purge a))]
    (when-not (true? (:purge a))
      (err r :purge-unheld
           (str "action " (:name a) " says :purge " (pr-str (:purge a))
                "; a purge door says :purge true, and any other door says nothing")))
    (when-not (and (true? (get-in a [:safety :confirm]))
                   (some #(#{true :agents} (:hold %)) (:guards a)))
      (err r :purge-unheld
           (str "action " (:name a) " erases for good, so it is confirm and an "
                "agent's call to it waits for a person's tap: give it :safety "
                "{:confirm true} and a guard that holds (:hold true)")))
    (when-some [open (seq (sort (remove (set (:terminal r))
                                             (if (machine/several? a) (:to a) [(:to a)]))))]
      (err r :purge-terminal
           (str "action " (:name a) " purges into "
                (if (next open) (vec open) (first open))
                ", which is not terminal; no door leaves a purged row")))
    (when (:schema r)
      (let [em (schema/entry-map (:schema r))
            required (remove #(get-in em [% :optional])
                             (schema/personal-fields (:schema r)))]
        (when (and (seq required) (not (contains? (:waives a) :required)))
          (err r :purge-required
               (str "action " (:name a) " clears " (vec required)
                    ", which the schema requires; declare :waives #{:required}"))))
      (when-not (get-in r [:retain :data])
        (let [cleared (set (map name (schema/personal-fields (:schema r))))]
          (when-some [f (some #(cleared (second %))
                              (re-seq template-data-field (str (:summary r))))]
            (err r :purge-summary
                 (str "`" (name (:kind r)) "`'s summary reads `" f
                      "`, which its purge clears; declare :retain {:data true}"
                      " so a purge can redact its past log."))))))
    (when (and (fn? (:summary-line r)) (not (get-in r [:retain :data])))
      (err r :purge-summary
           (str "`" (name (:kind r)) "` has a purge door and a :summary-line fn;"
                " declare :retain {:data true} so a purge can redact its past log."))))
  nil)

(defn- check-keep
  "A :keep map (docs/spec-documents.md §4) ends the keeping through a
  :purge true door [purge-unheld], and counts from a field the kind
  declares :filterable, so the rows that are due can be asked for
  [keep-unfiltered]."
  [r]
  (let [k (:keep r)]
    (when (map? k)
      (let [door (some #(when (= (:then k) (:name %)) %) (machine/actions-seq r))
            from (:from k)]
        (when-not (true? (:purge door))
          (err r :purge-unheld
               (str ":keep :then " (:then k) " is not a purge door; point it "
                    "at the door that says :purge true")))
        (when (and (keyword? from)
                   (not (and (:schema r)
                             (contains? (schema/entry-map (:schema r)) from)
                             (contains? (:filterable r) from))))
          (err r :keep-unfiltered
               (str ":keep :from " from " is not a date field the kind "
                    "declares :filterable; the sweep asks for the rows that "
                    "are due by it"))))))
  nil)

(defn- check-keep-undeclared
  "[keep-undeclared], info: a kind that holds personal fields says how
  long it keeps them, or :keep :forever."
  [r]
  (when (and (nil? (:keep r)) (:schema r)
             (seq (schema/personal-fields (:schema r))))
    [(str "[keep-undeclared] info: " (name (:kind r)) " holds personal "
          "fields and declares no :keep. Declare :keep {:for :from :then}, "
          "or :keep :forever to say it is kept on purpose. How long must a "
          (str/replace (name (:kind r)) "_" " ") " be kept, and from when?")]))

(defn- check-place [r]
  (doseq [a (machine/actions-seq r)
          :when (:place a)]
    (when-not (:input a)
      (err r :place (str "action " (:name a) " declares :place " (:place a)
                         " but takes no input to bind the key into")))
    (let [scope (get-in r [:part-scopes (:place a)])]
      (when-not scope
        (err r :place (str "action " (:name a) " :place " (:place a)
                           " names no :part-scopes entry")))
      (let [{:keys [path key]} scope
            item (item-map-form (:schema r) path)]
        (when-not item
          (err r :place (str "action " (:name a) " place names data." (name path)
                             ", which is not a vector-of-map data field")))
        (when-not (contains? (set (schema/entry-keys item)) key)
          (err r :place (str "action " (:name a) " place key " key
                             " is not a field of data." (name path) " items")))
        (when-not (contains? (input-keys a) key)
          (err r :place (str "action " (:name a) " place key " key
                             " is not a field of its input")))))))

(defn- prose-widget? [props]
  (= "prose" (get-in props [:x-display :widget])))

(defn- vector-depth
  "How many :vector layers a schema form wears, :maybe layers seen
  through: [:maybe [:vector :string]] → 1, :string → 0."
  [s]
  (if (and (vector? s) (#{:maybe :vector} (first s)))
    (cond-> (vector-depth (last s)) (= :vector (first s)) inc)
    0))

(defn- base-shape
  "The comparable shape of one field's schema: [vector-depth leaf-type],
  nil when there is no leaf to name. This is the deliberately blunt
  reading the edit-shaped heuristic wants — schema/leaf-head already
  drops :maybe layers and property maps, so a tightened :max, a widened
  :max, or any other constraint tuning leaves the shape untouched, and
  schema/field-schema hands us the child form with the ENTRY properties
  (:optional, :x-display and friends) already left behind. What survives
  is 'an int is an int, a list of strings is a list of strings' — which
  is all a similarity question ever needed to ask."
  [s]
  (when-some [head (schema/leaf-head s)]
    [(vector-depth s) head]))

(defn- check-frozen-in
  "[frozen-edited], error (docs/spec-documents.md §6): a :frozen-in
  state is one no door changes the data in, so an :edit door whose
  :from includes one is refused. The handler that writes from one
  cannot be seen here; land! refuses it at runtime."
  [r]
  (let [frozen (set (:frozen-in r))]
    (when-some [bad (seq (sort (remove (set (:states r)) frozen)))]
      (err r :frozen-in (str ":frozen-in names undeclared states " (vec bad))))
    (doseq [a (machine/actions-seq r)
            :when (:edit a)
            :let [hit (seq (sort (set/intersection frozen (set (:from a)))))]
            :when hit]
      (err r :frozen-edited
           (str "edit door " (name (:name a)) " opens from frozen state(s) "
                (vec hit) ". Take the state out, or add a child kind for "
                "corrections.")))))

(defn- mirrors-data?
  "Does this input field mirror a data field of the same name? Same key
  in both, compatible base shape. NOT =: strict equality was equality
  doing a similarity job, and every ordinary drift — an added
  :x-display label, a tightened :max, a :maybe or :optional wrapper —
  made the schemas unequal, so the genuine near-mirror stopped warning
  and nobody was nudged toward :edit {:prefill …} (waymark-01f). A
  different base type (data holds a string, the input takes an int) or
  a name the data schema never declares still says no, so the heuristic
  stays a nudge and not noise."
  [dform iform f]
  (when-some [dshape (base-shape (schema/field-schema dform f))]
    (= dshape (base-shape (schema/field-schema iform f)))))

(defn- check-edit
  "Edit declarations validate hard; edit-shaped actions that never
  declared one get the heuristic warning, a :prefill that leaves out a
  property of its input warns unless it says :prefill-partial, and
  required prose without a draft gets the knowledge-floor warning
  (design §10)."
  [r]
  (let [dform (:schema r)
        dkeys (data-keys r)]
    (into []
          (mapcat
           (fn [a]
             (when-some [edit (:edit a)]
               (when (and (:draft edit) (nil? (:input a)))
                 (err r :edit (str "action " (:name a) " declares a draft but "
                                   "takes no input — there is nothing to draft")))
               (when (and (contains? edit :prefill-fn)
                          (not (fn? (:prefill-fn edit))))
                 (err r :edit (str "action " (:name a) " declares a "
                                   ":prefill-fn that is not a function of "
                                   "(row ctx)")))
               (doseq [f (:prefill edit)]
                 (when-not (and (:input a) (contains? (input-keys a) f))
                   (err r :edit (str "action " (:name a) " prefills " f
                                     ", not a field of its input")))
                 (when-not (contains? dkeys f)
                   (err r :edit (str "action " (:name a) " prefills " f
                                     ", but the data schema has no such field "
                                     "to prefill from")))))
             (when (and (:input a) (not (:bulk a)))
               (let [ikeys (schema/entry-keys (:input a))
                     entries (schema/entry-map (:input a))
                     ;; :edit-shape is the escape hatch the looser
                     ;; heuristic earns (waymark-01f): name-and-shape
                     ;; cannot see that a field is EMPTY in the only
                     ;; state its action runs from — a door that welds
                     ;; a first value onto a blank looks exactly like
                     ;; one that rewrites an existing one
                     mirrored (when-not (or (:edit a)
                                            (contains? (:waives a) :edit-shape))
                                (seq (filter
                                      (fn [f] (mirrors-data? dform (:input a) f))
                                      ikeys)))
                     prose-req (seq (filter
                                     (fn [f]
                                       (let [{:keys [optional properties]} (entries f)]
                                         (and (not optional)
                                              (prose-widget? properties))))
                                     ikeys))
                     ;; a hand-written prefill drifts from its input: a
                     ;; property it leaves out is one a patch restate
                     ;; writes at its default (repo_policy lost
                     ;; groom_floor that way). :patch is the restate's
                     ;; own switch, never a field to prefill
                     prefill (get-in a [:edit :prefill])
                     left-out (when (and prefill
                                         (not (get-in a [:edit :prefill-partial])))
                                (seq (remove (conj (set prefill) :patch)
                                             ikeys)))]
                 (cond-> []
                   left-out
                   (conj (str "[edit] action " (name (:name a)) "'s prefill leaves "
                              "out " (vec left-out) "; a patch restate writes "
                              "their defaults"))
                   mirrored
                   (conj (str "[edit] action " (name (:name a)) " is edit-shaped — "
                              "input field(s) " (vec mirrored) " mirror data fields "
                              "the document already holds; declare :edit {:prefill "
                              (vec mirrored) "}"))
                   (and prose-req
                        (not (get-in a [:edit :draft]))
                        (not (contains? (:waives a) :large-effort)))
                   (conj (str "[edit] action " (name (:name a)) " demands composition "
                              "with no draft (" (vec prose-req) ") — a mis-click "
                              "discards everything typed; declare :edit {:draft …} "
                              "or waive :large-effort")))))))
          (machine/actions-seq r))))

(defn- check-altitude
  "Wrong-altitude heuristic: an input field that keys the items of a
  data array re-asks the user to identify the item they are already
  looking at — the fix is a part scope."
  [r]
  (let [arrays (into []
                     (keep (fn [k]
                             (when-some [item (item-map-form (:schema r) k)]
                               [k item])))
                     (schema/entry-keys (:schema r)))]
    (when (seq arrays)
      (into []
            (mapcat
             (fn [a]
               (when (and (:input a) (not (:bulk a))
                          (not (contains? (:waives a) :altitude)))
                 (let [judged (into #{}
                                    (comp (filter #(empty? (:reads %)))
                                          (mapcat :judges))
                                    (leaf-guards a))
                       placed (when (:place a)
                                (get-in r [:part-scopes (:place a) :path]))]
                   (for [[dname item] arrays
                         :when (not= dname placed)
                         :let [matched (seq (filter
                                             (fn [f]
                                               (and (judged f)
                                                    (when-some [tf (schema/field-schema item f)]
                                                      (= tf (schema/field-schema (:input a) f)))))
                                             (schema/entry-keys (:input a))))]
                         :when matched]
                     (str "[altitude] action " (name (:name a)) " input field(s) "
                          (vec matched) " re-asks the user to identify an item of "
                          "data." (name dname) " — declare a part scope, or waive "
                          ":altitude"))))))
            (machine/actions-seq r)))))

(defn- long-text-warnings
  "String-typed entries (:maybe-unwrapped — optionality is not shape)
  lacking a max under the budget, a declared widget/hidden/raw, or
  ref-hood."
  [where form]
  (let [entries (schema/entry-map form)]
    (into []
          (keep (fn [k]
                  (let [{props :properties raw :schema} (entries k)
                        s (if (and (vector? raw) (= :maybe (first raw)))
                            (second raw)
                            raw)
                        text? (or (= s :string)
                                  (and (vector? s) (= :string (first s))))
                        s-max (when (and (vector? s) (map? (second s)))
                                (:max (second s)))
                        xd (:x-display props)]
                    ;; a :secret entry never renders — no projection
                    ;; carries the value, so no display shape is owed
                    (when (and text?
                               (not (and s-max (< s-max long-text-budget)))
                               (not (or (:widget xd) (:hidden xd) (:raw xd)
                                        (:secret props))))
                      (str "[long-text] " where "." (name k)
                           " is a text field with no shape: declare prose widget, "
                           "a max under " long-text-budget ", hidden, or raw")))))
          (schema/entry-keys form))))

(defn- check-long-text [r]
  (let [dform (:schema r)
        inputs (->> (machine/actions-seq r)
                    (filter :input)
                    (reduce (fn [[seen acc] a]
                              (if (contains? seen (:input a))
                                [seen acc]
                                [(conj seen (:input a))
                                 (conj acc [(str "input " (name (:name a)))
                                            (:input a)])]))
                            [#{} []])
                    second)
        surfaces (concat [["data" dform]]
                         (keep (fn [k]
                                 (when-some [item (item-map-form dform k)]
                                   [(str "data." (name k) "[]") item]))
                               (schema/entry-keys dform))
                         inputs)]
    (into [] (mapcat (fn [[where form]] (long-text-warnings where form))) surfaces)))

;; ── runtime vocabularies (waymark-8sg) ──────────────────────────────

(defn- check-options
  "The `:x-options` spelling, refused where it would publish a picker
  that fetches nothing. A typo in `:from` is silent otherwise — the
  projection simply omits the annotation and the field goes back to
  being a blank rectangle, which is exactly the failure this whole
  spelling exists to end.

  Three refusals: an unknown source, a source that is relative to a
  target kind with no `:of` naming the sibling field that carries it,
  and an `:of` naming a field the SAME form does not declare (the
  client interpolates the recipe from sibling values; a field on
  another surface is not in the form).

  Item maps are surfaces too (waymark-7rw). A grant's `:scope` is a
  vector of entries and the vocabulary belongs to the entry's parts —
  the kind it names, that kind's actions and fields — so the
  annotation lands INSIDE the item, where the fields it interpolates
  from are each other's siblings. The `:of` refusal is what makes that
  honest rather than convenient: an item field naming a sibling one
  level UP is refused here, because the client draws that list as a
  JSON box and fills a hole from the entry alone. `check-long-text`'s
  `data.{field}[]` naming is reused so a refusal points at the right
  box.

  A nested map is a surface too (waymark-z8u4): a decision's launch is
  a sub-form of the create door, and its `from` reads the row named by
  `subject` one level UP. The client resolves a hole from inside a
  sub-form by the bare name at the top of the form first, then among
  the sub-form's own siblings (ui/170-forms.js holeNode), so here `:of`
  may name a field of the nested map OR of the form that holds it —
  `data.{field}` naming, one level."
  [r]
  (doseq [[where form reach] (mapcat
                              (fn [[where form]]
                                (let [top (set (schema/entry-keys form))]
                                  ;; [where form reach]: reach is the
                                  ;; enclosing form's keys an :of may
                                  ;; name from inside a nested map —
                                  ;; nil for the form itself and for an
                                  ;; item map (its box fills a hole
                                  ;; from the entry alone)
                                  (cons [where form nil]
                                        (mapcat
                                         (fn [k]
                                           (if-some [item (item-map-form form k)]
                                             [[(str where ", " (name k) "[]") item nil]]
                                             (when-some [nested (nested-map-form form k)]
                                               [[(str where ", " (name k)) nested top]])))
                                         (schema/entry-keys form)))))
                              (cons ["the create door" (or (:create-schema r) (:schema r))]
                                    (concat [["data" (:schema r)]]
                                            (for [a (machine/actions-seq r)
                                                  :when (:input a)]
                                              [(str "action " (name (:name a)))
                                               (:input a)]))))
          :let [entries (schema/entry-map form)
                ;; the names an :of may reach: this form's own, and —
                ;; for a nested map — the enclosing form's too
                declared (into (set (keys entries)) reach)]
          [k {:keys [properties]}] entries
          :let [{:keys [from of composes]} (:x-options properties)]
          :when (some? (:x-options properties))]
    (let [src (get schema/option-sources from)]
      (when (nil? src)
        (err r :options
             (str where " field " k " declares :x-options {:from " (pr-str from)
                  "}, which names no runtime vocabulary; the sources are "
                  (vec (sort (map name (keys schema/option-sources)))))))
      (when (and (:needs-of src) (nil? of))
        (err r :options
             (str where " field " k " declares :x-options {:from " from
                  "}, whose options are relative to a target kind — name the "
                  "sibling field that carries it with :of")))
      (when (and of (not (contains? declared of)))
        (err r :options
             (str where " field " k " declares :x-options {:of " of
                  "}, which " where " does not declare — the recipe is "
                  "interpolated from SIBLING values, so :of must name a "
                  "field of the same form"
                  (when (seq reach)
                    " (or, from inside a nested map, of the form that holds it)"))))
      (when (and composes (not= :query composes))
        (err r :options
             (str where " field " k " declares :x-options {:composes "
                  (pr-str composes) "}; the only composition grammar is "
                  ":query (a field=value&… filter string)"))))))

(defn- ref-shape?
  "Is this schema form a shape a `:kind` entry may wear — a ref, a
  nilable ref, or a LIST of refs? :maybe layers are seen through."
  [form]
  (boolean
   (or (= :waymark/ref form)
       (and (vector? form)
            (case (first form)
              :waymark/ref true
              :maybe (ref-shape? (last form))
              :vector (let [item (last form)]
                        (= :waymark/ref (if (vector? item) (first item) item)))
              false)))))

(defn- declared-forms
  "[where form] for the data schema, the create door and each action's
  input — the top-level forms a kind declares."
  [r]
  (list* ["data" (:schema r)]
         ["the create door" (or (:create-schema r) (:schema r))]
         (for [a (machine/actions-seq r) :when (:input a)]
           [(str "action " (name (:name a))) (:input a)])))

(defn- kind-surfaces
  "Every declared form a `:kind` entry can sit in: the data schema, the
  create door and each action's input — and, one level down, a nested
  map or a list's item map, the two places a client draws a sub-form."
  [r]
  (mapcat
   (fn [[where form]]
     (cons [where form]
           (mapcat (fn [k]
                     (if-some [item (item-map-form form k)]
                       [[(str where ", " (name k) "[]") item]]
                       (when-some [nested (nested-map-form form k)]
                         [[(str where ", " (name k)) nested]])))
                   (schema/entry-keys form))))
   (declared-forms r)))

(defn- deep-surfaces
  "[where form nested?] for every declared form and, however deep, every
  nested map or list item map below it — held_call's `door.author`
  sits under a nested map, where `kind-surfaces` stops looking."
  [r]
  (letfn [(below [where form]
            (mapcat (fn [k]
                      (when-some [[w sub] (if-some [item (item-map-form form k)]
                                            [(str where ", " (name k) "[]") item]
                                            (when-some [nested (nested-map-form form k)]
                                              [(str where ", " (name k)) nested]))]
                        (cons [w sub true] (below w sub))))
                    (schema/entry-keys form)))]
    (mapcat (fn [[where form]] (cons [where form false] (below where form)))
            (declared-forms r))))

(defn- pair-fields
  "The KIND-AND-ID PAIRS of one input form: an `<x>_kind` entry beside an
  `<x>_id` entry, neither a typed ref (no `:kind` property). The target
  kind is a runtime value, so the dangling-ref wall cannot resolve the
  id; both fields are answered, in the order they are declared."
  [form]
  (let [em (into {} (schema/entry-map form))
        untyped? (fn [k] (and (contains? em k)
                              (nil? (get-in em [k :properties :kind]))))]
    (into []
          (mapcat (fn [k]
                    (when-some [[_ stem] (re-matches #"(.+)_kind" (name k))]
                      (let [id-k (keyword (str stem "_id"))]
                        (when (and (untyped? k) (untyped? id-k))
                          [k id-k])))))
          (schema/entry-keys form))))

(defn- check-resolvers
  "The dangling-ref wall resolves every entry that carries `:kind`,
  nested ones too; a KIND-AND-ID PAIR it cannot reach, because the kind is a
  value the caller types. Such a pair is the kind's own to resolve: each
  field of one warns unless a guard at that door (the create guards for
  the create door, the action's guards otherwise) names it in
  `:resolves` (waymark-fp62.4.1.1)."
  [r]
  (vec
   (for [[where form guards]
         (cons ["the create door" (or (:create-schema r) (:schema r))
                (:create-guards r)]
               (for [a (machine/actions-seq r) :when (:input a)]
                 [(str "action " (name (:name a))) (:input a) (:guards a)]))
         :let [resolved (into #{}
                              (comp (mapcat g/iter-leaves) (mapcat :resolves))
                              guards)]
         f (pair-fields form)
         :when (not (resolved f))]
     (str "[resolves] " where " field " f " is half of a kind-and-id "
          "pair, so the dangling-ref wall cannot resolve it: the kind is "
          "a value the caller types. Resolve the row in a guard and name "
          "the field in its :resolves."))))

(defn- check-ref-shape
  "`:kind` on an entry is the picker's declaration: it says this field
  holds the ID of a row of that kind. Every surface reads it — the
  form's select, the collection's filter param, the cell that shows
  the target's summary — so it is only true of three shapes: a ref, a
  nilable ref, and a list of refs.

  On anything else the annotation advertises a picker over a field
  that holds no id, and a client seats a value the field cannot take.
  The list shape is named here because it is the one that used to
  read as a scalar (waymark-fp62.7.8): the seat's `held_for` published
  its picker at the array level, the form drew ONE select for a list
  of ids, and the prefill it could not seat was simply lost. The
  projection now carries the advertisement onto the items, which
  rescues the list. This refuses what no projection can: a `:kind`
  on a field that was never a reference at all."
  [r]
  (doseq [[where form] (kind-surfaces r)
          [k {:keys [properties schema]}] (schema/entry-map form)
          :when (:kind properties)]
    (when-not (ref-shape? schema)
      (err r :ref-shape
           (str where " field " k " declares :kind " (:kind properties)
                ", so it holds the id of a row. Declare it :waymark/ref, "
                "[:maybe :waymark/ref] or [:vector :waymark/ref]. It "
                "declares " (pr-str schema) ", which holds no id."))))
  ;; the x-ref forms whose target the VALUE names (8ca09ba7): a
  ;; principal, a typed `<kind>:<id>` address, and a kind read off a
  ;; sibling field. None carries :kind, so the dangling-ref wall leaves
  ;; them alone and the client labels them from the value.
  (doseq [[where form] (kind-surfaces r)
          :let [entries (into {} (schema/entry-map form))]
          [k {:keys [properties]}] entries
          :let [xr (:x-ref properties)]
          :when (some? xr)]
    (when-not (or (= {:principal true} xr)
                  (= {:address true} xr)
                  (and (map? xr) (= [:kind-from] (keys xr))
                       (or (keyword? (:kind-from xr)) (string? (:kind-from xr)))))
      (err r :ref-shape
           (str where " field " k " declares :x-ref " (pr-str xr)
                "; the forms are {:principal true}, {:address true} and "
                "{:kind-from <sibling field>}")))
    (when (:kind properties)
      (err r :ref-shape
           (str where " field " k " declares both :kind and :x-ref; :kind "
                "fixes the target kind, :x-ref reads it from the value — "
                "declare one")))
    (when-some [from (:kind-from xr)]
      (let [sib (keyword (name from))]
        (when (or (= sib k) (not (contains? entries sib)))
          (err r :ref-shape
               (str where " field " k " declares :x-ref {:kind-from "
                    (name from) "}, which is not a sibling of " (name k)
                    " — the target kind is read from another field of "
                    "the same map")))))))

(defn- string-shape?
  "Is this schema form a string — bare, nilable, or a list of them?"
  [form]
  (case (if (vector? form) (first form) form)
    :string true
    (:maybe :vector) (string-shape? (last form))
    false))

(defn- named-kind
  "The kind a field's NAME says it holds: `seat` or `seat_id` → :seat."
  [k]
  (let [n (name k)]
    (if (and (str/ends-with? n "_id") (< 3 (count n)))
      (keyword (subs n 0 (- (count n) 3)))
      k)))

(defn- string-max
  "The :max of the string inside a string-shaped form, or nil when it
  declares none."
  [form]
  (case (if (vector? form) (first form) form)
    :string (when (and (vector? form) (map? (second form)))
              (:max (second form)))
    (:maybe :vector) (string-max (last form))
    nil))

(def ^:private id-max
  "The longest id this engine mints or takes, in characters."
  64)

(defn- prose-widget? [properties]
  (= "prose" (some-> (get-in properties [:x-display :widget]) name)))

(defn- plainly-no-id?
  "Does this field plainly hold no id, whatever it is called? Its widget
  is `prose`, or its string may run longer than any id (no max, or one
  past `id-max`). Judged from the field alone, so a field's verdict does
  not move when an app registers a kind of the same name (PR #542 had
  to waive eight prose `note` fields when a test declared `note`)."
  [properties schema]
  (or (prose-widget? properties)
      (let [m (string-max schema)]
        (or (nil? m) (< id-max m)))))

(def ^:private principal-names
  "Field names that hold a principal's id, whatever kinds are served.
  A name ending in `_by` is one too."
  #{"owner" "author" "caller" "member" "sitter" "person"})

(defn- reads-as-id
  "Why field k reads as a row id, or nil: it is named after a kind the
  registry serves, or after a principal, or it is a nested map's `id`
  beside a `kind` that names the row's kind."
  [k kinds sibling-keys nested?]
  (let [n (name k)]
    (cond
      (contains? kinds (named-kind k)) (str "kind " (named-kind k))
      (or (contains? principal-names n) (str/ends-with? n "_by")) "a principal"
      (and nested? (= :id k) (contains? sibling-keys :kind)) "id beside kind")))

(defn- unref'd-id-entries
  "Every field unref'd-id-hits judges a hit in one kind, as
  {:where :k :reading}, the `team` ones among them."
  [r kinds]
  (for [[where form nested?] (deep-surfaces r)
        :let [entries (schema/entry-map form)
              siblings (set (keys entries))]
        [k {:keys [properties schema]}] entries
        :let [by-kind (contains? kinds (named-kind k))
              reading (reads-as-id k kinds siblings nested?)]
        :when (and reading
                   (string-shape? schema)
                   (nil? (:kind properties))
                   ;; a principal, an address or a kind-from
                   ;; ref says what it holds (8ca09ba7)
                   (nil? (:x-ref properties))
                   (not (if by-kind
                          (plainly-no-id? properties schema)
                          (prose-widget? properties))))
        :let [why (:not-a-ref properties)]
        :when (not (and (string? why) (not (str/blank? why))))]
    {:where where :k k :reading reading}))

(defn- team-hit?
  "Is this hit's only reason a field named `team` or `team_id`? The
  `team` kind enrols in every house (PR #1830), so law already stored
  with a plain `team` string would be refused at assembly after an
  upgrade, and the assembly cannot tell stored law from new: such a hit
  is a warning (unref'd-team-hits), never an error."
  [{:keys [k]}]
  (= :team (named-kind k)))

(defn unref'd-team-hits
  "The `team`/`team_id` fields unref'd-id-hits spares in one kind, a
  warning string each, empty when there are none."
  [r kinds]
  (for [{:keys [where k] :as h} (unref'd-id-entries r kinds)
        :when (team-hit? h)]
    (str where " field " k " is a plain string, and this house has a "
         "team kind; declare it (ref :team) when it means a team, or "
         "waive it with {:not-a-ref \"why\"}")))

(defn unref'd-id-hits
  "The fields check-unref'd-ids refuses in one kind, a string each
  (`<where> field <k> (<reading>)`), empty when it refuses none: its
  own door so the assembly gate can list every kind's hits in one
  failure. A field named `team` or `team_id` is left to
  unref'd-team-hits, a warning. The rule:

  A plain string field named after a kind the registry serves, or
  `<kind>_id`, holds that kind's row id — and without `:kind` nothing
  says so: the form draws a free-text box and the dangling-ref wall
  never resolves it. member's notify.notifier was one, and a saved
  `\"Telegram\"` silently skipped every notice rule. So does a field
  named after a principal (`owner`, `author`, `caller`, `member`,
  `sitter`, `person`, or `…_by`), and a nested map's `id` beside a
  `kind`. So such a field is a ref, or it says why not with
  `{:not-a-ref \"why\"}` (a field that holds a name, not an id) — a
  waiver with no reason waives nothing. A field that plainly holds no
  id — a prose widget, or a string longer than any id — is not judged
  at all (`plainly-no-id?`); a principal-named field or an id beside a
  kind is spared only for a prose widget, since a principal id or a
  held call's `door.id` runs past `id-max`. Needs the registry's kinds, so it runs at
  assembly (waymark10.checks-assembly) over every form
  `deep-surfaces` walks, nested maps at any depth."
  [r kinds]
  (for [{:keys [where k reading] :as h} (unref'd-id-entries r kinds)
        :when (not (team-hit? h))]
    (str where " field " k " (" reading ")")))

(def unref'd-ids-remedy
  "What an [unref'd-ids] failure tells the author to do about its hits:
  said once a failure, however many fields and kinds it names."
  (str "each is named after a kind or a principal, or is an "
       "id beside a kind, and holds a string, so it reads as a "
       "row id, but nothing declares it a ref. Declare it "
       ":waymark/ref with its :kind, or give it an :x-ref form "
       "({:principal true}, {:address true}, {:kind-from f}), or, "
       "when it holds no id (a "
       "name, say), waive it with {:not-a-ref \"why\"} in its "
       "properties."))

(def ^:private summary-data-path #"\{data\.([A-Za-z0-9_.]+)\}")

(defn- summary-entry
  "The schema entry a summary's data path names, nil when it names
  none: each segment one :map down."
  [form [k & more]]
  (when (and (vector? form) (= :map (first form)))
    (when-some [e (get (schema/entry-map form) k)]
      (if more (recur (:schema e) more) e))))

(defn summary-id-hits
  "The data fields one kind's summary template prints as a bare id, a
  string each (`summary field <k> (<reading>)`), empty when it prints
  none (ticket 2f35a7b5). The renderer names the row a top-level
  `:kind`, `{:principal true}` or `{:kind-from f}` ref mentions
  (waymark10.server.render/name-summary-refs), so those pass; what it
  cannot name is a finding: a list of refs, an `{:address true}` ref,
  and a ref inside a nested map. The same waiver holds: a
  `{:not-a-ref \"why\"}` with a reason."
  [r]
  (let [listed (into #{}
                     (comp (filter :listed) (map :field))
                     (schema/ref-fields (:schema r)))]
    (for [[_ path] (re-seq summary-data-path (str (:summary r)))
          :let [ks (mapv keyword (str/split path #"\."))
                {:keys [properties]} (summary-entry (:schema r) ks)
                nested? (some? (next ks))
                reading (cond
                          (and nested? (or (:kind properties)
                                           (:x-ref properties)))
                          "a ref inside a nested map"
                          (and (not nested?) (contains? listed (first ks)))
                          "a list of refs"
                          (get-in properties [:x-ref :address])
                          "an address")
                why (:not-a-ref properties)]
          :when (and reading
                     (not (and (string? why) (not (str/blank? why)))))]
      (str "summary field " (peek ks) " (" reading
           ", which the summary prints as a bare id)"))))

(defn check-unref'd-ids
  "One kind through unref'd-id-hits and summary-id-hits: refuses naming
  every hit, then the remedy."
  [r kinds]
  (let [hits (concat (unref'd-id-hits r kinds) (summary-id-hits r))]
    (when (seq hits)
      (err r :unref'd-ids
           (str (str/join "; " hits) ": " unref'd-ids-remedy)))))

;; ── the query surface ───────────────────────────────────────────────

(defn- check-filterable [r]
  (doseq [[f ops] (sort-by key (:filterable r))
          op (sort ops)]
    (when-not (contains? declaration/filter-ops op)
      (err r :filterable (str "filterable field " f " declares op " op
                              ", which is not a filter op; ops are "
                              (vec (sort declaration/filter-ops)))))))

(defn- check-scope-default
  "A kind's :scope-default (docs/spec-teams.md §6): the scope entry an
  ask for it is offered and a member's bare grant entry is minted with.
  It speaks :team-of only, naming one unlisted field that refs a team
  or a member — the entry the scope-filters guard would accept, so a
  default never mints a grant that guard refuses."
  [r]
  (when-some [d (:scope-default r)]
    (let [tof (when (map? d) (:team-of d))
          f (when (map? tof) (some-> (:field tof) name))
          ref? (some (fn [{:keys [field kind listed]}]
                       (and (= f (name field)) (not listed)
                            (#{:team :member} (keyword (name kind)))))
                     (schema/ref-fields (:schema r)))]
      (when-not (and (map? d) (= #{:team-of} (set (keys d)))
                     (map? tof) (= #{:field} (set (keys tof))) ref?)
        (err r :scope-default
             (str ":scope-default " (pr-str d) " is not a default this kind "
                  "can hand a grant: it is {:team-of {:field f}}, and f is "
                  "one unlisted field of the kind that refs a team or a "
                  "member"))))))

(defn- check-sortable
  "The sortable surface's two refusals. A schema field NAMED
  created_at or updated_at shadows the engine column of that name:
  the declaration would promote f_created_at while every sort by
  created_at ordered by the engine's own column, so the same word
  would mean two things — a definition error, never a silent
  shadowing. And a :sortable field that is neither a data field nor
  one of those two timestamps promotes no column at all: today that
  survives the boot and fails at the first sorted page, which is the
  wrong place to learn it."
  [r]
  (let [dkeys (data-keys r)]
    (doseq [f (sort store/sortable-timestamps)]
      (when (contains? dkeys f)
        (err r :sortable
             (str "schema field " f " shadows the engine column of the same "
                  "name — every kind table carries created_at/updated_at, and "
                  "a sort by " (name f) " orders by that column; rename the "
                  "field"))))
    (doseq [f (get-in r [:sortable :fields])
            :when (not (or (contains? dkeys f)
                           (contains? store/sortable-timestamps f)))]
      (err r :sortable
           (str "sortable field " f " is neither a data field nor an engine "
                "timestamp — ordering runs over a promoted column, and "
                "nothing promotes " (name f)
                " (sortable timestamps are "
                (vec (sort (map name store/sortable-timestamps))) ")")))))

(defn- check-default-filters
  "A default filter must be a filter the door already accepts: it
  names a field the declaration filters by equality (or :state, which
  every kind filters by), and it carries a value that field's own
  schema admits. Caught here rather than at the first request, because
  a default nobody can express is a page that serves 422 to a caller
  who asked for nothing."
  [r]
  (let [states (into #{} (map name) (:states r))]
    (doseq [[f v] (sort-by key (:default-filters r))]
      (let [ops (set (get (:filterable r) f))
            array? (let [s (schema/field-schema (:schema r) f)]
                     (boolean (and (vector? s) (= :vector (first s)))))]
        (when-not (or (= :state f) (:eq ops) (:in ops) array?)
          (err r :default-filters
               (str "default filter " f " is not an :eq/:in-filterable field — "
                    "a default is an ordinary filter the caller could have "
                    "typed, so it can only name a param the grammar serves")))
        (doseq [value (if (str/includes? v ",") (str/split v #",") [v])
                :let [value (str/trim value)]]
          (if (= :state f)
            (when-not (contains? states value)
              (err r :default-filters
                   (str "default filter state=" (pr-str value)
                        " is not a state; one of " (vec (sort states)))))
            (when-some [problem (schema/filter-value-problem
                                 (schema/leaf-head (schema/field-schema
                                                    (:schema r) f))
                                 value)]
              (err r :default-filters
                   (str "default filter " (name f) "=" (pr-str value) " "
                        problem)))))))))

(defn- check-absent-as
  "An :absent-as entry changes what an equality filter matches, so it
  can only name a scalar field the declaration filters by :eq, and its
  value must be one that field's own schema admits — the
  :default-filters law, read for the value a row never stored."
  [r]
  (doseq [[f v] (sort-by key (:absent-as r))]
    (let [ops (set (get (:filterable r) f))
          s (schema/field-schema (:schema r) f)
          array? (boolean (and (vector? s) (= :vector (first s))))]
      (if (or (= :state f) array? (not (:eq ops)))
        (err r :absent-as
             (str "absent-as field " f " is not an :eq-filterable scalar "
                  "field — the declaration says what " (name f) "=<value> "
                  "matches, so the field must be filterable by :eq first"))
        (when-some [problem (schema/filter-value-problem
                             (schema/leaf-head s)
                             (if (keyword? v) (name v) (str v)))]
          (err r :absent-as
               (str "absent-as " (name f) "=" (pr-str v) " " problem)))))))

(defn- check-index
  "An :index entry says whether a promoted filterable field carries its
  btree index: :btree or :none. It can only name a field the
  declaration filters that promotes to one column — not :state, which
  has its own index, and not a vocab array, whose index is GIN. A
  vector key, [:account :effective_at], is one composite btree index
  over those fields' columns in that order: two fields or more, each
  once and each such a field, and its value :btree."
  [r]
  (let [scalar? (fn [f]
                  (let [s (schema/field-schema (:schema r) f)]
                    (and (not= :state f)
                         (not (and (vector? s) (= :vector (first s))))
                         (contains? (:filterable r) f))))]
    (doseq [[f v] (sort-by (comp str key) (:index r))]
      (cond
        (vector? f)
        (cond
          (not= :btree v)
          (err r :index (str "index " f " " (pr-str v)
                             " is a composite index, which is :btree"))
          (not (and (<= 2 (count f)) (apply distinct? f)))
          (err r :index (str "index " f " names two fields or more, each once"))
          (not-every? scalar? f)
          (err r :index (str "index " f " names a field that is not a filterable "
                             "scalar field — only promoted columns take a btree index")))

        (not (contains? #{:btree :none} v))
        (err r :index
             (str "index " (name f) " " (pr-str v)
                  " is neither :btree nor :none"))
        (not (scalar? f))
        (err r :index
             (str "index field " f " is not a filterable scalar field — "
                  "only a filterable field's promoted column takes a "
                  "btree index"))))))

(defn- check-faceted [r]
  (doseq [f (:faceted r)
          :when (not= f :state)]
    (let [ops (set (get (:filterable r) f))]
      (when-not (seq (set/intersection ops #{:eq :in}))
        (err r :faceted (str "faceted field " f " is not :eq/:in-filterable; "
                             "declare it in :filterable first"))))))

(def ^:private summary-data-root #"\{data\.([A-Za-z0-9_]+)")

(defn- check-computed
  "A :computed field is read-only and computed at read time, after the
  row leaves the store: it has no column, so it can be no stored field,
  and nothing that runs over promoted columns or the stored document —
  filtering, sorting, facets, the worksheet round-trip, the summary
  line — can name it. Each entry declares its :schema and its :fn."
  [r]
  (let [computed (:computed r)
        dkeys (data-keys r)]
    (when (and (some? computed) (not (map? computed)))
      (err r :computed ":computed is {field {:schema … :fn (fn [row ctx] …)}}"))
    (doseq [[f c] (sort-by key computed)]
      (when-not (map? c)
        (err r :computed (str "computed field " f " is not a map; declare "
                              "{:schema … :fn (fn [row ctx] …)}")))
      (when-not (contains? c :schema)
        (err r :computed (str "computed field " f " declares no :schema — "
                              "the value is encoded as a stored field of "
                              "that schema would be")))
      (when-not (fn? (:fn c))
        (err r :computed (str "computed field " f " declares no :fn — "
                              "(fn [row ctx] value) is what computes it")))
      (when (and (map? c) (contains? c :reads?) (not (boolean? (:reads? c))))
        (err r :computed (str "computed field " f " declares :reads? "
                              (pr-str (:reads? c)) " — it is true when "
                              "the :fn reads other rows through the ctx's "
                              ":read/:find, and then renders nil where "
                              "no :read is lent")))
      (when (and (map? c) (contains? c :checklist)
                 (not (and (set? (:checklist c))
                           (every? (set (:states r)) (:checklist c)))))
        (err r :computed (str "computed field " f " declares :checklist "
                              (pr-str (:checklist c)) " — it is a set of the "
                              "kind's states, in which waiting_on's verdict "
                              "names the field's first item not ok")))
      (when (contains? dkeys f)
        (err r :computed (str "computed field " f " collides with the schema "
                              "field of the same name — a field is stored "
                              "or computed, never both"))))
    (when (seq computed)
      (let [named (fn [where fs]
                    (when-some [clash (seq (sort (filter #(contains? computed %)
                                                         fs)))]
                      (err r :computed
                           (str where " names computed field(s) " (vec clash)
                                " — a computed value has no column and is "
                                "not in the stored row, so it cannot be "
                                "filtered, sorted, faceted, edited or "
                                "summarized"))))]
        (named ":filterable" (keys (:filterable r)))
        (named ":sortable" (get-in r [:sortable :fields]))
        (named ":faceted" (:faceted r))
        (named ":worksheet" (keep :field (get-in r [:worksheet :columns])))
        (named ":summary" (map (comp keyword second)
                               (re-seq summary-data-root (str (:summary r)))))))))

(defn- check-collection-doors
  "A :collection-doors entry is a route the router mounts from the
  declaration: the entry is advertised wherever the kind is, so one
  with no :handler would be a door every document names and nothing
  answers. A door and the bulk door share one address, POST
  /api/{plural}/-/{name}, and the router answers a declared door
  first: a door named as an action would hide that action's bulk
  door and put two entries under one key of the collection document."
  [r]
  (let [doors (:collection-doors r)
        taken (into #{"create" "query" "worksheet"}
                    (map name) (keys (:actions r)))]
    (when (and (some? doors) (not (map? doors)))
      (err r :collection-doors
           (str ":collection-doors is {name {:input … :summary … "
                ":handler (fn [engine body ctx] …)}}")))
    (doseq [[dname door] (sort-by key doors)]
      (when-not (map? door)
        (err r :collection-doors
             (str "collection door " dname " is not a map; declare "
                  "{:input … :summary … :handler (fn [engine body ctx] …)}")))
      (when (contains? taken (name dname))
        (err r :collection-doors
             (str "collection door " dname " shares its name with the "
                  "action " (name dname) " — both answer at POST /api/"
                  "{plural}/-/" (name dname) ", and the door would hide "
                  "the action; rename one of them")))
      (when-not (fn? (:handler door))
        (err r :collection-doors
             (str "collection door " dname " declares no :handler — "
                  "(fn [engine body ctx] answer) is what POST /api/"
                  "{plural}/-/" (name dname) " answers with"))))))

(def ^:private view-kinds #{:deck :feed})

(defn- presence-field
  "The field a `<field>_set` where key asks about, when that field
  declares the `:set` op — the presence filter the collection door
  spells field_set=true|false. nil for any other key."
  [r f]
  (let [n (name f)]
    (when (str/ends-with? n "_set")
      (let [base (keyword (subs n 0 (- (count n) 4)))]
        (when (:set (set (get (:filterable r) base)))
          base)))))

(defn where-field?
  "May a view's (or a saved_view's) `:where` name this field? `:state`
  always; an `:eq`/`:in`-filterable field, because a view's where is an
  ordinary filter the caller could have typed; an array field, whose
  containment filter is implicit in its shape; and `<field>_set` for a
  `:set`-filterable field, the presence filter the same door accepts."
  [r f]
  (boolean
   (or (= :state f)
       (let [ops (set (get (:filterable r) f))]
         (or (:eq ops) (:in ops)))
       (let [s (schema/field-schema (:schema r) f)]
         (and (vector? s) (= :vector (first s))))
       (presence-field r f))))

(defn where-fields
  "Every field name a `:where` may put on the left of an `=`, sorted —
  the same question `where-field?` answers one field at a time, asked
  of the whole kind. Published on well-known so the runtime-vocabulary
  spelling (waymark-8sg) can offer the filter grammar as options
  instead of leaving a hand-authored query string to memory: the
  refusal and the picker read one list."
  [r]
  (into []
        (comp (distinct)
              (filter #(where-field? r %))
              (map name))
        (sort (concat [:state]
                      (keys (:filterable r))
                      (for [[f ops] (:filterable r)
                            :when (:set (set ops))]
                        (keyword (str (name f) "_set")))
                      (schema/entry-keys (:schema r))))))

(defn view-where-problems
  "A view's :where is a filter the door already accepts — the
  :default-filters law read twice: each field is :state or an
  :eq/:in-filterable field (or an array), each comma value one the
  field's own schema admits. Runs on the normalized (wire-string)
  form: {field-keyword wire-string}. Returns problem strings, empty
  when clean — shared verbatim by the declaration-time battery and
  the saved_view write gate (views as resources, waymark-rla)."
  [r where]
  (let [states (into #{} (map name) (:states r))]
    (into []
          (mapcat
           (fn [[f v]]
             (cond
               (not (keyword? f))
               [(str ":where key " (pr-str f) " is not a field keyword")]

               (not (where-field? r f))
               [(str ":where names " f ", which is not an "
                     ":eq/:in-filterable field — a view's where is an ordinary "
                     "filter the caller could have typed")]

               ;; a presence filter reads no value of the field's own
               (and (presence-field r f)
                    (nil? (schema/field-schema (:schema r) f)))
               (when-not (contains? #{"true" "false"} (str/trim (str v)))
                 [(str ":where " (name f) "=" (pr-str v)
                       " is not true or false — a presence filter asks "
                       "whether the field is set")])

               :else
               (into []
                     (keep (fn [value]
                             (let [value (str/trim value)]
                               (if (= :state f)
                                 (when-not (contains? states value)
                                   (str ":where state=" (pr-str value)
                                        " is not a state; one of "
                                        (vec (sort states))))
                                 (when-some [problem (schema/filter-value-problem
                                                      (schema/leaf-head
                                                       (schema/field-schema
                                                        (:schema r) f))
                                                      value)]
                                   (str ":where " (name f) "=" (pr-str value)
                                        " " problem))))))
                     (str/split (str v) #",")))))
          (sort-by key where))))

(def ^:private max-commit-seconds 60)

(defn commit-seconds
  "A :deck view's declared countdown — {:commit {:after-seconds n}} —
  as n, or nil when the view declares none or spells it wrong."
  [v]
  (let [c (:commit v)
        s (when (map? c) (:after-seconds c))]
    (when (and (pos-int? s) (<= s max-commit-seconds)) s)))

(defn deck-gesture-problems
  "One bound gesture of a :deck view. The action exists, it is
  reversible (a swipe is a snap judgment — every gesture must have an
  honest undo) unless the view declares a countdown (:commit
  {:after-seconds n}: the swipe only commits when n seconds pass
  without an Undo, so the undo is the wait), it departs from EVERY
  state the view's :where shows (no card the gesture refuses), and it
  lands OUTSIDE them (a triaged card leaves the deck — the queue
  drains itself). Returns problem strings, empty when clean."
  [r side aname where-states commit]
  (if-not (keyword? aname)
    [(str side " must name an action, got " (pr-str aname))]
    (if-some [a (get (:actions r) aname)]
      (-> []
          (into (when-not (or (get-in a [:safety :reversible]) commit)
                  [(str side " binds " aname ", which is not "
                        "reversible — a swipe is a snap judgment; declare the "
                        "action's honest reverse (:undo), or a countdown "
                        "(:commit {:after-seconds n}) the swipe waits out")]))
          (into (let [froms (into #{} (map name) (:from a))]
                  (when-some [uncovered (seq (sort (remove froms where-states)))]
                    [(str side " binds " aname ", which does not "
                          "depart from " (vec uncovered) " — every card the deck "
                          "shows must take the gesture")])))
          (into (when-some [inside (some #(when (contains? where-states (name (:to %))) (:to %))
                                         (machine/expand-same [a]))]
                  [(str side " binds " aname ", which lands in "
                        inside " — still inside the deck's :where; a triaged card "
                        "must leave the queue")])))
      [(str side " names " aname ", which is not a declared action")])))

(defn view-problems
  "The core rules of ONE view map — {:kind (:deck|:feed) :where
  {field wire-string} :card [field-kw …] :right <action> :left
  <action>} — judged against one kind's normalized rdef. The one
  battery both gates run: the declaration-time check (check-views,
  which errs on the first) and the saved_view write gate (which
  denies with all of them) — a user-authored view obeys exactly the
  law a declared one does. Returns problem strings, empty when the
  view composes only declared primitives."
  [r v]
  (-> []
      (into (when-not (contains? view-kinds (:kind v))
              [(str ":kind is :deck or :feed, got " (pr-str (:kind v)))]))
      (into (when (contains? v :where)
              (if-not (and (map? (:where v)) (seq (:where v)))
                [":where is a non-empty {field value} map"]
                (view-where-problems r (:where v)))))
      (into (when (contains? v :card)
              (if-not (and (vector? (:card v)) (seq (:card v))
                           (every? keyword? (:card v)))
                [":card is a non-empty vector of field keywords"]
                (concat
                 (when-some [bad (seq (remove (data-keys r) (:card v)))]
                   [(str ":card names " (vec bad)
                         ", not data field(s) of the schema")])
                 ;; a prose field rides rows only when it opts in with
                 ;; :x-display {:teaser true} — a card naming one
                 ;; without the flag would render silently blank, so
                 ;; the gate says it out loud instead
                 (let [entries (schema/entry-map (:schema r))]
                   (for [f (:card v)
                         :let [props (:properties (get entries f))]
                         :when (and (= "prose" (get-in props
                                                       [:x-display :widget]))
                                    (not (get-in props
                                                 [:x-display :teaser])))]
                     (str ":card names " f ", a prose field without "
                          ":x-display {:teaser true} — flag it or the "
                          "card cell stays blank")))))))
      (into (case (:kind v)
              :feed
              (for [side [:right :left]
                    :when (contains? v side)]
                (str "is a :feed — a sequential read takes no " side
                     " gesture"))
              :deck
              (let [where (:where v)]
                (cond
                  (not (map? where))
                  [(str "is a :deck with no :where — a deck is a queue, "
                        "and a queue names what belongs in it")]

                  (not (contains? where :state))
                  [(str ":where must constrain :state — a deck drains by "
                        "moving cards out of its own states")]

                  :else
                  (let [where-states (into #{}
                                           (map str/trim)
                                           (str/split (str (get where :state))
                                                      #","))]
                    (mapcat (fn [side]
                              (if-not (contains? v side)
                                [(str "is a :deck and declares no " side
                                      " — both gestures are required")]
                                (deck-gesture-problems r side (get v side)
                                                       where-states
                                                       (commit-seconds v))))
                            [:right :left]))))
              nil))
      (into (when (contains? v :commit)
              (cond
                (not= :deck (:kind v))
                [":commit is a :deck's countdown — only a deck's gestures wait"]

                (not (commit-seconds v))
                [(str ":commit is {:after-seconds n}, n a whole number of "
                      "seconds from 1 to " max-commit-seconds
                      ", got " (pr-str (:commit v)))])))))

(defn- check-views
  "The declared :views battery: names are unique snake tokens, and
  each view passes the shared view-problems core (kind token, :where
  expressibility, :card ⊆ schema, the :deck queue rules, a :feed's
  refusal of gestures). Runs post-normalize, where :undo has already
  stamped [:safety :reversible]."
  [r]
  (when-some [views (:views r)]
    (when-not (and (vector? views) (every? map? views) (seq views))
      (err r :views ":views is a non-empty vector of view maps"))
    (when-some [dup (->> (map :name views) frequencies
                         (keep (fn [[n c]] (when (< 1 c) n))) seq)]
      (err r :views (str "view names must be unique — " (vec dup)
                         " declared more than once (view= picks by name)")))
    (doseq [v views
            :let [vname (:name v)]]
      (when-not (and (keyword? vname) (re-matches snake (name vname)))
        (err r :views (str "every view declares a snake_case keyword :name, got "
                           (pr-str vname))))
      (when (and (:display v) (not (map? (:display v))))
        (err r :views (str "view " vname " :display is a map")))
      (when-some [p (first (view-problems r v))]
        (err r :views (str "view " vname " " p))))))

(defn- check-measure-shape
  "[measure-shape] (docs/spec-measures.md §8): :measures is a map of
  snake_case names to measures, and each measure's keys are well-formed
  (measures/shape-problems) — the error names the measure and the key.
  What a measure names on the kind it reads is judged at assembly."
  [r]
  (when-some [ms (:measures r)]
    (when-not (and (map? ms) (seq ms))
      (err r :measure-shape ":measures is a non-empty map of measure name → measure"))
    (doseq [[mname m] (sort-by (comp str key) ms)]
      (when-not (and (keyword? mname) (re-matches snake (name mname)))
        (err r :measure-shape (str "every measure is named by a snake_case keyword, got "
                                   (pr-str mname))))
      (when-some [p (first (measures/shape-problems m))]
        (err r :measure-shape (str "measure " (name mname) " " p))))))

(defn- check-oneof [r]
  (doseq [[gname spec] (sort-by key (:one-of r))]
    (let [in (first (:in spec))
          [where target-keys]
          (if in
            (if-some [item (item-map-form (:schema r) in)]
              [(str "data." (name in) "[]") (set (schema/entry-keys item))]
              (err r :oneof (str "one-of group " gname " :in names data." (name in)
                                 ", which is not a vector-of-map data field")))
            ["data" (data-keys r)])]
      (doseq [[arm fields] (sort-by key (:arms spec))
              f fields]
        (when-not (contains? target-keys f)
          (err r :oneof (str "one-of group " gname " arm " arm " names " f
                             ", not a field of " where))))
      (when-some [dup (->> (mapcat val (:arms spec))
                           frequencies
                           (keep (fn [[f n]] (when (< 1 n) f)))
                           sort
                           seq)]
        (err r :oneof (str "one-of group " gname " arms overlap on " (vec dup)
                           " — arms are exclusive"))))))

(defn- check-unique [r]
  (let [dkeys (data-keys r)
        promoted (into (set (keys (:filterable r)))
                       (get-in r [:sortable :fields]))
        states (set (:states r))]
    (doseq [{group :fields live :while} (t/unique-groups (:unique r))]
      (when (empty? group)
        (err r :unique "unique declares an empty field group"))
      (when (and (some? live) (empty? live))
        (err r :unique "unique :while names no state"))
      (doseq [s live]
        (when-not (contains? states s)
          (err r :unique (str "unique :while state " s " is not a declared state"))))
      (doseq [f group]
        (when-not (contains? dkeys f)
          (err r :unique (str "unique field " f " is not a data field")))
        (let [fs (schema/field-schema (:schema r) f)]
          (when (and (vector? fs) (= :vector (first fs)))
            (err r :unique (str "unique field " f " is an array — membership "
                                "has no single-value uniqueness"))))
        (when-not (contains? promoted f)
          (err r :unique (str "unique field " f " must be filterable or sortable "
                              "— uniqueness is enforced on the promoted column")))))))

(defn- check-links [r]
  (let [dkeys (data-keys r)]
    (doseq [ld (:links r)]
      (when (contains? ld :states)
        (when-not (and (set? (:states ld)) (seq (:states ld))
                       (every? (into #{} (map name) (:states r))
                               (map name (:states ld))))
          (err r :links (str "link " (:rel ld) ": :states " (pr-str (:states ld))
                             " must be a non-empty set of this kind's states — "
                             "the link is advertised only on a row in one of them"))))
      (when (:badge ld)
        (when-not (contains? dkeys (:badge ld))
          (err r :links (str "link " (:rel ld) ": badge " (:badge ld)
                             " is not a data field — the badge renders the "
                             "instance's current value of that field"))))
      ;; :embed true takes every default; the map form only exists to
      ;; override :limit/:max-limit, so a stray non-positive or
      ;; inverted pair is refused here rather than misbehaving quietly
      ;; at request time
      (when (map? (:embed ld))
        (let [{:keys [limit max-limit]} (:embed ld)]
          (doseq [[k v] [[:limit limit] [:max-limit max-limit]]
                  :when (some? v)]
            (when-not (and (int? v) (pos? v))
              (err r :links (str "link " (:rel ld) ": :embed " k " " (pr-str v)
                                 " must be a positive int"))))
          (when (and limit max-limit (> limit max-limit))
            (err r :links (str "link " (:rel ld) ": :embed :limit " limit
                               " exceeds its own :max-limit " max-limit))))))))

;; ── derivations and history ─────────────────────────────────────────

(defn- derived-cycle
  "A dependency cycle among derived facts ([:a :b :a]), nil when the
  graph is a DAG."
  [derived]
  (let [facts (set (keys derived))]
    (letfn [(visit [f stack on-stack]
              (if (contains? on-stack f)
                (conj (vec (drop-while #(not= % f) stack)) f)
                (some #(visit % (conj stack f) (conj on-stack f))
                      (filter facts (:over (get derived f))))))]
      (some #(visit % [] #{}) (sort (keys derived))))))

(defn- schema-head
  "The head type of a field's schema form, :maybe already unwrapped by
  field-schema: [:int {:min 0}] → :int."
  [s]
  (if (vector? s) (first s) s))

(defn- check-aggregate-spec
  "One aggregate spec (batch C generalizes phase 6's count check to
  the pair): {:count|:sum {:related <edge> | :owns <child-kind>,
  :where {field #{values}}, (:sum only) :of <field>, :when-empty
  :absent}} — exactly one edge, a shaped where, no :over (an
  aggregate's inputs ARE its edge). A count fact is an :int; a sum
  fact is :int or :decimal and MUST name :of, the summed target
  field. :when-empty :absent (sum only) lands nil when the sum has no
  contributions — no information is not a zero — and requires the
  fact's schema to accept nil ([:maybe …]). The edge's (and :of's)
  existence is an assembly question (checks-assembly)."
  [r fact d agg-key]
  (let [c (get d agg-key)
        an (name agg-key)
        allowed (if (= :sum agg-key) #{:related :owns :where :of :when-empty}
                    #{:related :owns :where})]
    (when (seq (:over d))
      (err r :derived (str "derived field " fact ": a " an "'s inputs are its "
                           "declared edge; :over does not apply")))
    (when-not (and (map? c)
                   (= 1 (count (select-keys c [:related :owns])))
                   (every? allowed (keys c))
                   (every? keyword? (vals (select-keys c [:related :owns]))))
      (err r :derived (str "derived field " fact ": :" an " is {:related <edge> "
                           "| :owns <child-kind>, :where {field #{values}}"
                           (when (= :sum agg-key)
                             ", :of <field>, :when-empty :absent")
                           "} — exactly one edge")))
    (when (contains? c :where)
      (let [w (:where c)]
        (when-not (and (map? w) (seq w)
                       (every? keyword? (keys w))
                       (every? #(and (coll? %) (not (map? %)) (seq %)) (vals w)))
          (err r :derived (str "derived field " fact ": :" an " :where is a "
                               "{field #{values}} map of non-empty value sets")))))
    (if (= :sum agg-key)
      (do
        (when-not (keyword? (:of c))
          (err r :derived (str "derived field " fact ": :sum names :of, the "
                               "summed target field")))
        (when-not (contains? #{:int :decimal}
                             (schema-head (schema/field-schema (:schema r) fact)))
          (err r :derived (str "derived field " fact ": a sum fact is numeric — "
                               "declare " fact " as :int or :decimal in the "
                               "schema")))
        (when (contains? c :when-empty)
          (when-not (= :absent (:when-empty c))
            (err r :derived (str "derived field " fact ": :sum :when-empty has "
                                 "one spelling, :absent (a sum with no "
                                 "contributions lands nil); omit it for the "
                                 "0-over-empty default")))
          (let [s (:schema (get (schema/entry-map (:schema r)) fact))]
            (when-not (and (vector? s) (= :maybe (first s)))
              (err r :derived (str "derived field " fact ": :when-empty :absent "
                                   "lands nil — declare " fact " as [:maybe …] "
                                   "in the schema"))))))
      (when-not (= :int (schema-head (schema/field-schema (:schema r) fact)))
        (err r :derived (str "derived field " fact ": a count fact is an int — "
                             "declare " fact " as :int in the schema"))))))

(defn- check-derived [r]
  (let [derived (:derived r)
        dkeys (data-keys r)]
    (doseq [[fact d] (sort-by key derived)]
      (when-not (= 1 (count (filter #(contains? d %) [:expr :count :sum])))
        (err r :derived (str "derived field " fact ": declare exactly one of "
                             ":expr (an expression fact), :count, or :sum (an "
                             "aggregate over a declared edge)")))
      (doseq [agg [:count :sum]
              :when (contains? d agg)]
        (check-aggregate-spec r fact d agg))
      (doseq [o (:over d)]
        (when-not (or (contains? #{:now :today} o) (contains? dkeys o))
          (err r :derived (str "derived field " fact ": :over names " o
                               ", not a data field (or :now, the clock, or "
                               ":today, the house's day)"))))
      (when-some [e (:expr d)]
        (when-some [p (first (concat (expr/problems e)
                                     (expr/derived-scope-problems e (set (:over d)))))]
          (err r :derived (str "derived field " fact ": " p))))
      (when-not (contains? dkeys fact)
        (err r :derived (str "a derivation is a stored fact — declare " fact
                             " in the schema"))))
    (when-some [cycle (derived-cycle derived)]
      (err r :derived (str "derived facts form a cycle: "
                           (str/join " → " (map name cycle))
                           " — a fact defined in terms of itself defines nothing")))
    (when (seq derived)
      (doseq [a (machine/actions-seq r)
              :when (:input a)]
        (when-some [clash (seq (sort (filter (set (keys derived))
                                             (schema/entry-keys (:input a)))))]
          (err r :derived (str "action " (:name a) " input names derived field(s) "
                               (vec clash) " — derived values are engine-computed; "
                               "an action cannot write them")))))))

(defn- check-renames
  "The continuity map validates hard: :renames {:states {old new}
  :actions {old new}} — every key a retired snake token that is NOT
  still declared, every target reaching a declared state/action
  (directly or through the chain), no cycles. A rename that resolves
  to nothing would strand the boot check and the replay obligation."
  [r]
  (let [renames (:renames r {})]
    (when-some [unknown (seq (sort (remove #{:states :actions :fields} (keys renames))))]
      (err r :renames (str ":renames declares unknown surface(s) " (vec unknown)
                           "; renames map :states, :actions and :fields")))
    ;; :fields {old nil} retires a JSONB key: the migrate planner strips
    ;; it from the stored documents, so it must be a token no longer declared
    (doseq [[old target] (sort-by key (:fields renames))]
      (when-not (and (keyword? old) (re-matches snake (name old)))
        (err r :renames (str "field retirement " (pr-str old)
                             " is not a snake_case token")))
      (when (some? target)
        (err r :renames (str "field retirement " old " → " target
                             ": a retired field maps to nil — the planner "
                             "drops it, it does not rename it")))
      (when (contains? (data-keys r) old)
        (err r :renames (str "field retirement " old ": " old
                             " is still declared — a field cannot be both "
                             "live and retired"))))
    (doseq [[what m declared]
            [["state" (:states renames) (set (:states r))]
             ["action" (:actions renames) (set (keys (:actions r)))]]]
      (doseq [[old target] (sort-by key m)]
        (doseq [tok [old target]]
          (when-not (and (keyword? tok) (re-matches snake (name tok)))
            (err r :renames (str what " rename " old " → " target ": "
                                 (pr-str tok) " is not a snake_case token"))))
        (when (contains? declared old)
          (err r :renames (str what " rename " old " → " target ": " old
                               " is still declared — a token cannot be both "
                               "live and renamed")))
        (loop [t target seen #{old}]
          (cond
            (contains? declared t) nil
            (contains? seen t)
            (err r :renames (str what " rename chain from " old
                                 " cycles at " t " — it reaches no declared "
                                 what))
            (contains? m t) (recur (get m t) (conj seen t))
            :else
            (err r :renames (str what " rename " old " → " target
                                 " reaches no declared " what
                                 " (directly or through the chain)"))))))))

(defn- check-answered-at-a-door
  "The states in which words are not an answer (waymark-vf8) validate
  hard, because a typo here refuses NOBODY and prints no error: the
  remark wall reads this map off the SUBJECT's declaration, and a
  clause naming a state this kind does not have, or a door it does not
  serve, is a wall that quietly never fires.

  Every key is a declared state; every clause names a `:door` this
  kind declares as an action, a `:whose` field its schema declares,
  and an `:explain` sentence carrying `{door}` — the address the
  framework fills in, which is the whole reason the refusal can send
  the reader somewhere rather than to source."
  [r]
  (let [m (:answered-at-a-door r)]
    (when (some? m)
      (when-not (map? m)
        (err r :answered-at-a-door
             ":answered-at-a-door is {state {:door … :whose … :explain …}}"))
      (let [states (set (:states r))
            fields (set (keys (schema/entry-map (:schema r))))]
        (doseq [[st clause] (sort-by (comp str key) m)]
          (when-not (contains? states st)
            (err r :answered-at-a-door
                 (str "state " st " is not one this kind declares — a clause "
                      "on a state no row can be in is a wall that never "
                      "fires")))
          (when-not (map? clause)
            (err r :answered-at-a-door
                 (str st " declares " (pr-str clause)
                      "; a clause is {:door … :whose … :explain …}")))
          (when-some [unknown (seq (sort (remove #{:door :whose :explain}
                                                 (keys clause))))]
            (err r :answered-at-a-door
                 (str st " declares unknown key(s) " (vec unknown)
                      "; a clause speaks [:door :explain :whose]")))
          (let [{:keys [door whose explain]} clause]
            (when-not (contains? (:actions r) door)
              (err r :answered-at-a-door
                   (str st " names the door " (pr-str door)
                        ", which is no action of this kind — the refusal "
                        "sends the reader to an address that would 404")))
            (when-not (contains? fields whose)
              (err r :answered-at-a-door
                   (str st " names :whose " (pr-str whose)
                        ", which this kind's schema does not declare — the "
                        "wall could never tell whose row it is")))
            (when (or (not (string? explain)) (str/blank? explain))
              (err r :answered-at-a-door
                   (str st " carries no :explain — the household's own "
                        "sentence is what a refused reader hits")))
            (when-not (str/includes? (str explain) "{door}")
              (err r :answered-at-a-door
                   (str st "'s :explain does not say {door} — a refusal "
                        "that does not name the address is a refusal that "
                        "sends the reader to read source")))))))))

(def ^:private wait-keys #{:on :awaits :in :waiter :restated-by :outcomes})

(def ^:private wait-effects
  "What an awaited row's ending does to the row that waits: it goes on
  (:release), it goes back to be worked or stated again (:return), or
  it stays where it is (:nothing)."
  #{:release :return :nothing})

(defn- check-waits
  "What a row of this kind waits on (ticket d9edac4e) validates hard,
  for :answered-at-a-door's reason: the cracks audit reads this list
  off the declaration, and a wait naming a state no row is in, a door
  this kind does not serve or an effect outside the vocabulary is a
  dead wait the audit quietly never reports.

  Every entry is a map with a keyword `:on` and a non-empty `:outcomes`
  whose effects are `wait-effects`; `:in` names declared states and
  `:restated-by` declared actions. A wait on this same kind names its
  outcomes among this kind's states. What `:awaits` names on ANOTHER
  kind is read by the audit, which has every declaration."
  [r]
  (let [ws (:waits r)]
    (when (some? ws)
      (when-not (and (sequential? ws) (every? map? ws))
        (err r :waits
             ":waits is [{:on … :awaits … :in #{…} :outcomes {outcome effect}}]"))
      (let [states (set (:states r))]
        (doseq [w ws
                :let [on (pr-str (:on w))]]
          (when-not (keyword? (:on w))
            (err r :waits
                 (str "a wait names :on " on "; it is the keyword of the "
                      "field or relation the row waits on")))
          (when-some [unknown (seq (sort (remove wait-keys (keys w))))]
            (err r :waits
                 (str on " declares unknown key(s) " (vec unknown)
                      "; a wait speaks " (vec (sort wait-keys)))))
          (when-some [strange (seq (sort (remove states (:in w))))]
            (err r :waits
                 (str on " waits :in " (vec strange) ", which this kind "
                      "does not declare — a wait in a state no row can be "
                      "in is one the audit never reports")))
          (when-some [strange (seq (sort (remove #(contains? (:actions r) %)
                                                 (:restated-by w))))]
            (err r :waits
                 (str on " is :restated-by " (vec strange) ", which is no "
                      "action of this kind")))
          (when-not (and (map? (:outcomes w)) (seq (:outcomes w)))
            (err r :waits
                 (str on " declares no :outcomes — a wait says what each "
                      "ending of the awaited row does to the one waiting")))
          (doseq [[outcome does] (sort-by (comp str key) (:outcomes w))]
            (when-not (contains? wait-effects does)
              (err r :waits
                   (str on " says " (pr-str outcome) " does " (pr-str does)
                        "; an outcome does one of " (vec (sort wait-effects)))))
            (when (and (= (:kind r) (:awaits w))
                       (not (contains? states outcome)))
              (err r :waits
                   (str on " names the outcome " (pr-str outcome)
                        ", which is no state of " (name (:kind r))
                        " — the awaited row can never end there")))))))))

(def ^:private left-by-keys #{:in :by :via :to})

(def ^:private left-by-sources
  "Who moves a row out with no seat at a door: the forge's mirror, the
  engine's sweep, the ending of what the row waits on (:wait), a
  person's tap (:person) or the engine's own actor (:engine: a held
  call's landing, a sitting's hooks, a server's probe)."
  #{:mirror :sweep :wait :person :engine})

(defn- check-left-by
  "A kind's indirect exits (ticket 071c563c) validate hard, for
  check-waits' reason: the cracks audit reads this list off the
  declaration and stops reporting the states it names, so an entry
  naming a state no row is in, or a mover that is none, hides a crack.

  Every entry is a map whose `:in` names declared states, whose `:by`
  is one of `left-by-sources` or `{:kind … :action …}`, and whose `:to`
  is a declared state outside `:in`. `:via`, when said, is an action of
  this kind that leaves every `:in` state for `:to`. `:by :wait` needs
  a `:waits` entry in each state. Whether the other kind serves the
  door `:by` names is read by the audit, which has every declaration."
  [r]
  (let [ls (:left-by r)]
    (when (some? ls)
      (when-not (and (sequential? ls) (every? map? ls))
        (err r :left-by
             ":left-by is [{:in #{…} :by <source or {:kind … :action …}> :via … :to …}]"))
      (let [states (set (:states r))]
        (doseq [l ls
                :let [by (:by l)
                      in (pr-str (:in l))]]
          (when-some [unknown (seq (sort (remove left-by-keys (keys l))))]
            (err r :left-by
                 (str in " declares unknown key(s) " (vec unknown)
                      "; an indirect exit speaks " (vec (sort left-by-keys)))))
          (when-not (and (seq (:in l)) (every? states (:in l)))
            (err r :left-by
                 (str "an indirect exit leaves :in " in "; it names one or "
                      "more states this kind declares")))
          (when-not (or (contains? left-by-sources by)
                        (and (map? by) (= #{:kind :action} (set (keys by)))
                             (every? keyword? (vals by))))
            (err r :left-by
                 (str in " is left :by " (pr-str by) "; a mover is one of "
                      (vec (sort left-by-sources))
                      " or {:kind <kind> :action <its door>}")))
          (when-not (and (contains? states (:to l))
                         (not (contains? (set (:in l)) (:to l))))
            (err r :left-by
                 (str in " lands :to " (pr-str (:to l)) "; an exit lands in "
                      "a declared state it does not leave")))
          (when-some [via (:via l)]
            (let [a (get (:actions r) via)]
              ;; a door with several landings is an exit to each of them
              (when-not (and a (contains? (machine/landings a nil) (:to l))
                             (every? (set (:from a)) (:in l)))
                (err r :left-by
                     (str in " is left :via " (pr-str via) ", which is no "
                          "action of this kind from those states to "
                          (pr-str (:to l)))))))
          (when (= :wait by)
            (when-some [alone (seq (sort (remove (fn [s]
                                                   (some #(contains? (set (:in %)) s)
                                                         (:waits r)))
                                                 (:in l))))]
              (err r :left-by
                   (str in " is left :by :wait, and :waits declares no wait "
                        "in " (vec alone))))))))))

(def ^:private reached-by-keys #{:in :by})

(defn- check-reached-by
  "A kind's indirect arrivals (ticket 4b0460cc) validate hard, for
  check-left-by's reason: the cracks audit counts a wake on the door an
  entry names as a wake to the states it names, so an entry naming a
  state no row is in, or a door that is none, hides a crack.

  Every entry is a map whose `:in` names declared states and whose
  `:by` is `{:kind … :action …}` of ANOTHER kind: this kind's own doors
  into a state are read off `:actions`. Whether the other kind serves
  that door is not judged here, where one declaration is all there is."
  [r]
  (let [ls (:reached-by r)]
    (when (some? ls)
      (when-not (and (sequential? ls) (every? map? ls))
        (err r :reached-by
             ":reached-by is [{:in #{…} :by {:kind … :action …}}]"))
      (let [states (set (:states r))]
        (doseq [l ls
                :let [by (:by l)
                      in (pr-str (:in l))]]
          (when-some [unknown (seq (sort (remove reached-by-keys (keys l))))]
            (err r :reached-by
                 (str in " declares unknown key(s) " (vec unknown)
                      "; an indirect arrival speaks " (vec (sort reached-by-keys)))))
          (when-not (and (seq (:in l)) (every? states (:in l)))
            (err r :reached-by
                 (str "an indirect arrival lands :in " in "; it names one or "
                      "more states this kind declares")))
          (when-not (and (map? by) (= #{:kind :action} (set (keys by)))
                         (every? keyword? (vals by))
                         (not= (:kind r) (:kind by)))
            (err r :reached-by
                 (str in " is reached :by " (pr-str by) "; a mover is "
                      "{:kind <another kind> :action <its door>}"))))))))

(declare age-problem)

(defn- check-expected-age
  "`:expected-age` says how long a row may rest in a state with no
  write (ticket 21b49b28). The live cracks pass reads it by state name
  and falls back to a default where the name is absent, so an entry
  naming a state the kind does not have ages nothing and says so
  nowhere.

  The key is a map, each state it names is a state this kind declares,
  and each value is a positive integer of seconds, `{:business-days n}`
  or `{:until <form>}` (docs/spec-calendar-time.md §2, §3): a
  well-formed form that reads only (data …), a (follow (data :f) :g)
  one hop to a linked row, periods and the calendar."
  [r]
  (let [ages (:expected-age r)
        states (set (:states r))]
    (when (some? ages)
      (when-not (map? ages)
        (err r :expected-age ":expected-age is {<state> <seconds>}"))
      (doseq [[state age] (sort-by (comp str key) ages)]
        (when-not (contains? states state)
          (err r :expected-age
               (str ":expected-age names " (pr-str state) ", which is no state "
                    "of this kind; it names " (vec (:states r)))))
        (when-some [why (age-problem age)]
          (err r :expected-age
               (str ":expected-age gives " (pr-str state) " " (pr-str age) "; " why)))))))

(defn- age-problem
  "Why one `:expected-age` value is no age, or nil when it is one."
  [age]
  (let [shape (str "an age is a positive integer of seconds, "
                   "{:business-days <n>} or {:until <date expression>}")]
    (cond
      (pos-int? age) nil
      (not (and (map? age) (= 1 (count age)))) shape
      (contains? age :business-days)
      (when-not (pos-int? (:business-days age))
        "its business days are a positive integer")
      (contains? age :until)
      (let [form (:until age)]
        (or (some->> (seq (expr/problems form)) first (str "its :until is refused: "))
            (let [{:keys [vars inputs uses-now uses-today doors uses-me uses-self uses-teams queries]}
                  (expr/info form)
                  follows (expr/follows form)]
              (cond
                (or (seq vars) (seq inputs) uses-now uses-today (seq doors)
                    uses-me uses-self uses-teams (seq queries))
                (str "its :until reads only (data …), (follow (data :f) :g), periods "
                     "and the calendar; not the clock, an input, a var, the actor or a query")
                (some (fn [[_ ref]] (not= 'data (first ref))) follows)
                "its :until follows only a ref the row holds: (follow (data :f) :g)"
                (some (fn [[kind]] (nil? kind)) follows)
                (str "its :until follows a field that names no kind; declare the ref "
                     "field with {:kind …} so the follow knows the row it reaches")))))
      :else shape)))

(defn- check-unless [r]
  (doseq [a (machine/actions-seq r)]
    (when-some [tr (:unless a)]
      (when-not (contains? (:actions r) tr)
        (err r :unless (str "action " (:name a) " :unless " tr
                            " names no transition of this resource — the log "
                            "fact could never have an actor"))))))

(defn- check-stamp-not-by
  "docs/spec-teams.md §4: a field :stamp writes or :not-by reads is a
  (ref {:kind :member}) field of the row; a stamped field is in no
  door's input, the create's included (its :create-schema, else the
  :schema), since no one types who acted; and a :not-by field no door
  stamps or takes as input could never name anyone."
  [r]
  (let [refs (into {} (map (juxt :field identity)) (schema/ref-fields (:schema r)))
        member? (fn [f] (let [{:keys [kind listed]} (refs f)]
                          (and (not listed) (contains? #{:member "member"} kind))))
        acts (machine/actions-seq r)
        keys-of (fn [form] (if (some? form)
                             (try (set (schema/entry-keys form)) (catch Exception _ #{}))
                             #{}))
        door-inputs (into #{} (mapcat (comp keys-of :input)) acts)
        stamped (into #{} (mapcat (comp keys :stamp)) acts)
        written (into (into door-inputs stamped) (keys-of (:create-schema r)))
        create-input (keys-of (or (:create-schema r) (:schema r)))]
    (doseq [a acts
            f (concat (keys (:stamp a)) (:not-by a))
            :when (not (member? f))]
      (err r :not-by (str "action " (name (:name a)) " names " f
                          " in :stamp or :not-by; it must be a "
                          "(ref {:kind :member}) field of this row")))
    (doseq [f (sort stamped)
            :when (contains? door-inputs f)]
      (err r :stamp-typed (str "field " f " is stamped with who acted and also "
                               "taken as a door's input; no one types who acted")))
    (doseq [f (sort stamped)
            :when (contains? create-input f)]
      (err r :stamp-typed (str "field " f " is stamped with who acted and also "
                               "in the create input; no one is named as who acted "
                               "by typing it at birth — give the kind a :create-schema "
                               "without it")))
    (doseq [a acts
            f (:not-by a)
            :when (not (contains? written f))]
      (err r :not-by (str "action " (name (:name a)) " :not-by " f
                          " — no door stamps it or takes it as input, "
                          "so it never names anyone")))))

(defn- check-did-doors
  "`(did :door …)` asks the log who took a door on this row; a door
  the kind does not declare could never have an actor, so it is
  refused where it is written (docs/spec-related-row-law.md §4)."
  [r]
  (let [validate
        (fn [where lg]
          (doseq [form (cons (:when lg)
                             (when (map? (:vars lg)) (vals (:vars lg))))
                  :when (seq? form)
                  door (sort (:doors (expr/info form)))]
            ;; creation is logged as :create on every kind
            (when-not (or (= :create door) (contains? (:actions r) door))
              (err r :did-unknown-door
                   (str where ": guard " (:name lg) " asks (did " door
                        "), but " door " is no door of this kind; its "
                        "doors are " (vec (sort (keys (:actions r)))))))))]
    (doseq [a (machine/actions-seq r)
            lg (leaf-guards a)]
      (validate (str "action " (name (:name a))) lg))
    (doseq [top (:create-guards r)
            lg (g/iter-leaves top)]
      (validate "create guard" lg))))

(defn- check-require [r]
  (let [validate
        (fn [where lg]
          (when-some [fact (:require lg)]
            (when-not (contains? (:derived r) fact)
              (err r :require (str where ": require " fact " names no derived "
                                   "field — only a maintained fact can gate a "
                                   "transition")))
            (when-not (= :boolean (schema/field-schema (:schema r) fact))
              (err r :require (str where ": require " fact " gates on a non-bool "
                                   "derivation — a gate judges a truth, not a "
                                   "value; derive the predicate as its own bool "
                                   "field")))))]
    (doseq [a (machine/actions-seq r)
            lg (leaf-guards a)]
      (validate (str "action " (name (:name a))) lg))
    (doseq [top (:create-guards r)
            lg (g/iter-leaves top)]
      (validate "create guard" lg))))

(defn- check-defaults
  "A declared :default must be a value its own entry schema accepts —
  a default the door would refuse is a lie at the def site — and a
  derived field takes no default (one fact, one writer). Walks the
  data schema, the create schema, and every action input, one level
  into vector-of-map items (the same depth apply-defaults fills)."
  [r]
  (let [validate
        (fn validate [where form]
          (doseq [[k {:keys [properties schema]}] (schema/entry-map form)
                  :let [s (if (and (vector? schema) (= :maybe (first schema)))
                            (second schema)
                            schema)
                        item (when (and (vector? s) (= :vector (first s)))
                               (last s))]]
            (when (contains? properties :default)
              (when (contains? (:derived r) k)
                (err r :defaults (str where "." (name k) ": a derived field "
                                      "takes no default — one fact, one writer")))
              (when-not (schema/validate schema (:default properties))
                (err r :defaults (str where "." (name k) ": default "
                                      (pr-str (:default properties))
                                      " is not a value this field accepts"))))
            (when (and (vector? item) (= :map (first item)))
              (validate (str where "." (name k)) item))))]
    (validate "data" (:schema r))
    (when-some [cs (:create-schema r)] (validate "create" cs))
    (doseq [a (machine/actions-seq r)
            :when (:input a)]
      (validate (str "action " (name (:name a)) " input") (:input a)))
    nil))

;; check-when (conditional demand over input models) and check-authored
;; (authority-synced fields) are phase-2: their declarations are unported.

;; ── the remedies census (waymark-fp62.2.1) ──────────────────────────
;;
;; A guard refuses with an :explain sentence. Some guards also carry
;; :remedies, tokens of the form :kind/action that name the door which
;; clears the refusal. Some guards carry :open, the sentence that
;; admits no door clears the gap. A guard with an :explain and neither
;; of those two is a DEAD END: the caller reads why and has nothing to
;; do next, so a model tries the same door again or guesses. Both
;; spend fuel on law that was spoken late.
;;
;; This section counts the fences and names the dead ends. It does not
;; print. waymark10.usability prints the warning under the kind, and
;; waymark10.check prints the census line and refuses a stale waiver.
;; Nothing here runs inside `run-all`: the battery below judges ONE
;; declaration at import, and a waiver list is a fact about the whole
;; assembly.

(def waivers-resource
  "The waiver list, on the classpath. It only shrinks."
  "waymark10/remedies-waivers.edn")

(def ^:private waiver-keys #{:guard :family :kind :bead :why})

(defn denier-leaves
  "Every guard that can BE the denier of a refusal.

  This is not `g/iter-leaves`. That walk answers a SCHEMA question and
  stops at an `:any`, because an OR advertises nothing. A refusal is a
  different question: `g/evaluate` under an `:any` hands the caller
  back the first denying ARM, so the ARM is the guard whose sentence
  the caller reads, and the arm is what must carry the way out."
  [g]
  (cond
    (:all g) (mapcat denier-leaves (:all g))
    (:any g) (mapcat denier-leaves (:any g))
    :else [g]))

(defn answered?
  "Does this guard tell the caller what to do next? `:remedies` names
  the doors that change the verdict. `:open` is the sentence that
  admits no door does."
  [lg]
  (boolean (or (seq (:remedies lg)) (some? (:open lg)))))

(defn speaks?
  "Does this guard's refusal reach the caller in words? A `:hide`
  guard answers 404 and narrates nothing, so it owes no way out — a
  sentence there would leak the very law the hiding conceals. A
  `:warning` guard is acknowledgable, and the acknowledge protocol IS
  its way out."
  [lg]
  (and (not (:hide lg)) (not= :warning (:severity lg))))

(defn dead-end?
  "A guard that refuses in words and names no way out."
  [lg]
  (and (speaks? lg) (not (answered? lg))))

(defn guard-sites
  "Every place one declaration can refuse: [{:kind :door :guard} …].
  The create door counts — it refuses a caller who has no row to read
  and therefore needs the way out most."
  [r]
  (into (into []
              (comp (mapcat denier-leaves)
                    (map (fn [lg] {:kind (:kind r) :door :create :guard lg})))
              (:create-guards r))
        (for [a (machine/actions-seq r)
              lg (mapcat denier-leaves (:guards a))]
          {:kind (:kind r) :door (:name a) :guard lg})))

(defn- waiver-err [msg]
  (throw (t/definition-error (str "[remedies] " msg) {:check :remedies})))

(defn- validated-waiver [w]
  (when-not (map? w)
    (waiver-err (str "a waiver is a map, got " (pr-str w))))
  (when-some [unknown (seq (sort (remove waiver-keys (keys w))))]
    (waiver-err (str "waiver " (pr-str w) " declares unknown key(s) "
                     (vec unknown) "; a waiver speaks "
                     (vec (sort waiver-keys)))))
  (when-not (= 1 (count (filter #(contains? w %) [:guard :family])))
    (waiver-err (str "waiver " (pr-str w) " names exactly one of :guard "
                     "(the guard's own name) or :family (the name prefix a "
                     "parameterized guard builder mints)")))
  (when (and (contains? w :guard) (not (keyword? (:guard w))))
    (waiver-err (str "waiver " (pr-str w) ": :guard is the guard's name, a keyword")))
  (when (and (contains? w :family) (or (not (string? (:family w)))
                                                    (str/blank? (:family w))))
    (waiver-err (str "waiver " (pr-str w) ": :family is a non-blank name prefix")))
  (when (and (contains? w :kind) (not (keyword? (:kind w))))
    (waiver-err (str "waiver " (pr-str w) ": :kind is a kind token, a keyword")))
  (when (or (not (string? (:bead w))) (str/blank? (:bead w)))
    (waiver-err (str "waiver " (pr-str w) " names no :bead — a waiver is a "
                     "debt somebody owes, and the bead is who owes it")))
  w)

(defn- read-waivers []
  (if-some [u (io/resource waivers-resource)]
    (let [ws (edn/read-string (slurp u))]
      (when-not (vector? ws)
        (waiver-err (str waivers-resource " holds a vector of waivers")))
      (mapv validated-waiver ws))
    (waiver-err (str "the waiver list " waivers-resource
                     " is not on the classpath"))))

(def waivers
  "The waiver list, read once. A delay: nothing at import forces it,
  so a declaration still loads where the resource is absent."
  (delay (read-waivers)))

(defn waives?
  "Does this waiver cover this guard site? `:kind`, when the waiver
  spells one, must match. `:family` matches a name prefix, which is
  how one line covers a parameterized builder's whole family (every
  `require:<fact>`, every `role:<token>`)."
  [w {:keys [kind guard]}]
  (let [gname (name (or (:name guard) :guard))]
    (and (or (nil? (:kind w)) (= (:kind w) kind))
         (if-some [f (:family w)]
           (str/starts-with? gname f)
           (= (:guard w) (:name guard))))))

(defn census
  "The fence census over a set of normalized declarations — the
  registry's, when the caller has one.

      {:guards n :remedies n :open n :waived n
       :dead-ends [{:kind :door :guard} …]
       :stale [{:waiver …}] :unmatched [{:waiver …}]}

  `:guards` counts the guards that refuse IN WORDS: a hidden guard
  and an acknowledgable warning are not fences a caller can walk into
  and read. `:dead-ends` are the unwaived ones — the error list.

  A waiver is STALE when it matches at least one guard site and every
  site it matches now carries :remedies or :open. That is R-2's
  sentence — the list only shrinks — and it holds for a :family line
  too: the family waiver dies on the day its last member is answered.
  A waiver that matches NOTHING is :unmatched, which is a weaker
  finding: this assembly may simply not serve the kind that had it."
  [rdefs]
  (let [ws @waivers
        sites (into [] (mapcat guard-sites) rdefs)
        speaking (filterv (comp speaks? :guard) sites)
        dead (filterv (comp dead-end? :guard) sites)
        waived? (fn [site] (boolean (some #(waives? % site) ws)))
        matches (fn [w] (filterv #(waives? w %) speaking))]
    {:guards (count speaking)
     :remedies (count (filter (comp seq :remedies :guard) speaking))
     :open (count (filter (comp some? :open :guard) speaking))
     :waived (count (filter waived? dead))
     :dead-ends (filterv (complement waived?) dead)
     :stale (filterv (fn [w] (let [m (matches w)]
                               (and (seq m) (every? (comp answered? :guard) m))))
                     ws)
     :unmatched (filterv (fn [w] (empty? (matches w))) ws)}))

(defn census-line
  "The one line check-queue and the gate print, beside the kind
  census."
  [c]
  (str "guards " (:guards c) ", remedies " (:remedies c)
       ", open " (:open c) ", waived " (:waived c)
       ", dead ends " (count (:dead-ends c))))

(defn stale-waiver-problems
  "R-2: a waiver for a guard that is no longer a dead end. An ERROR —
  the list only shrinks, and a waiver left behind is a debt reported
  as still owed."
  [c]
  (mapv (fn [w]
          (str "[remedies] the waiver for "
               (if-some [f (:family w)] (str "the " f "… family") (:guard w))
               (when-some [k (:kind w)] (str " on " (name k)))
               " (" (:bead w) ") waives nothing any more: every guard it "
               "names now carries :remedies or :open. Delete the line."))
        (:stale c)))

(defn unmatched-waiver-warnings
  "A waiver that matches no guard here. A warning rather than an
  error: check runs over one application's kinds, so a waiver for a
  kind this application does not serve is absent, not wrong."
  [c]
  (mapv (fn [w]
          (str "[remedies] the waiver for "
               (if-some [f (:family w)] (str "the " f "… family") (:guard w))
               (when-some [k (:kind w)] (str " on " (name k)))
               " (" (:bead w) ") matches no guard here — delete it once no "
               "application serves the kind that had it."))
        (:unmatched c)))

(defn remedy-token-problems
  "R-6: a `:remedies` token names a door that exists. The token is
  `:kind/action`; `create` is a door every kind serves and no kind
  lists in `:actions`. An ERROR — a remedy pointing at an address
  that would 404 sends the caller somewhere worse than nowhere.

  `rdefs` must be every kind the deployment serves (the registry's),
  or a token across modules reads as undeclared."
  [rdefs]
  (let [doors (into {}
                    (map (fn [r] [(:kind r) (conj (set (keys (:actions r)))
                                                  :create)]))
                    rdefs)]
    (into []
          (for [{:keys [kind door guard]} (mapcat guard-sites rdefs)
                tok (map g/remedy-door (:remedies guard))
                :let [tk (when (qualified-keyword? tok)
                           (keyword (namespace tok)))
                      ta (when (qualified-keyword? tok)
                           (keyword (name tok)))
                      problem
                      (cond
                        (not (qualified-keyword? tok))
                        (str (pr-str tok) " is not a :kind/action token")

                        (not (contains? doors tk))
                        (str "names the kind " (name tk)
                             ", which no declaration here serves")

                        (not (contains? (get doors tk) ta))
                        (str "names " (name tk) "/" (name ta)
                             ", which is no door of " (name tk)))]
                :when problem]
            (str "[remedies] guard " (:name guard) " on " (name kind) "."
                 (name door) ": remedy " problem)))))

(defn remedy-error-count
  "How many of the census's findings fail the gate: every unwaived
  dead end, every stale waiver, and every remedy token that names no
  door (`tokens`, remedy-token-problems' answer). A dead end counts
  because the waiver list holds the old debt and only shrinks: a NEW
  guard that refuses with no way out is answered with :remedies or
  :open, never passed with a warning."
  [c tokens]
  (+ (count (:dead-ends c)) (count (:stale c)) (count tokens)))

;; ── the battery ─────────────────────────────────────────────────────

(defn- check-remedy-bindings
  "A remedy binding reads a field the refused call has: (input :f) a
  field of the guarded door's input (the create schema at the create
  door), (data :f) a field of the row, (evidence :f) a name the guard's
  :evidence declares. An ERROR — a binding naming no field resolves to
  nothing on every refusal, so its remedy points nowhere while
  claiming to point somewhere."
  [r]
  (doseq [{:keys [door guard]} (guard-sites r)
          rmd (:remedies guard)
          :when (map? rmd)
          :let [inputs (if (= :create door)
                         (set (schema/entry-keys (or (:create-schema r) (:schema r))))
                         (or (input-keys (some #(when (= door (:name %)) %)
                                               (machine/actions-seq r)))
                             #{}))]
          [op k] (g/remedy-bindings rmd)
          :when (not (contains? (case op
                                  input inputs
                                  evidence (g/evidence-names guard)
                                  (data-keys r))
                                k))]
    (err r :remedy-bindings
         (str "guard " (name (:name guard)) " at "
              (if (= :create door) "the create door" (str "action " (name door)))
              ": remedy " (pr-str (g/remedy-door rmd)) " binds (" op " " k
              "), but "
              (case op
                input "that door's input has no field "
                evidence "the guard returns no evidence named "
                "the row has no field ")
              (name k)))))

(defn- check-guard-writers
  "[guard-create-only], a WARNING: a guard on a door other than create
  reads a data field only create's input takes, so a refused caller is
  sent to make a new row. [guard-unwritable], an ERROR: the field is in
  no door's input, create's included, so the guard refuses with nowhere
  to send it. A field the engine writes (a :derived roll-up, a stamped
  principal) is neither, and a kind whose code writes (a :handler, an
  :on-event) is not called unwritable (ticket 7cc2315b). A field the
  guard names in :fixed-at-birth is confirmed set at create: no warning.
  A principal ref read at any door but create is [guard-unwritable] as
  well unless create sets it at birth, stamping it (its :create-schema
  leaves it out) or requiring it in its input: only create writes one,
  and who acts at a later door is a member ref that door stamps (ticket
  7f8ce8a0)."
  [r]
  (let [acts (machine/actions-seq r)
        created (g/door-accepts r :create)
        entries (schema/entry-map (:schema r))
        born (schema/entry-map (or (:create-schema r) (:schema r)))
        required-at-birth? (fn [f] (and (contains? born f)
                                        (not (get-in born [f :optional]))))]
    (doseq [{:keys [door guard]} (guard-sites r)
            :when (not= :create door)
            f (g/data-reads guard)
            :when (true? (get-in (get entries f) [:properties :x-ref :principal]))
            :when (not (g/engine-written? r f))
            :when (not (required-at-birth? f))]
      (err r :guard-unwritable
           (str "guard " (name (:name guard)) " on " (name (:kind r)) "."
                (name door) " reads " (name f) ": " (name f)
                " is a principal ref, which only create stamps; to record who acts at "
                (name door) ", make it `[:" (name f) " {:kind :member} :waymark/ref]`"
                " and stamp it with `:stamp {:" (name f) " (actor)}`")))
    (into []
          (for [{:keys [door guard]} (guard-sites r)
                :when (not= :create door)
                f (g/data-reads guard)
                :when (contains? (data-keys r) f)
                :when (not (g/engine-written? r f))
                :when (not (some #{f} (:fixed-at-birth guard)))
                :when (not (some #(contains? (g/door-accepts r (:name %)) f) acts))
                :when (or (contains? created f) (not (g/code-writes? r)))]
            (if (contains? created f)
              (str "[guard-create-only] guard " (name (:name guard)) " on "
                   (name (:kind r)) "." (name door) " reads " (name f)
                   ", which only create takes. Add " (name f) " to " (name door)
                   "'s input, or confirm it is a fact fixed at birth: name it in "
                   "the guard's :fixed-at-birth.")
              (err r :guard-unwritable
                   (str "guard " (name (:name guard)) " on " (name (:kind r)) "."
                        (name door) " reads " (name f) ", which no door's input "
                        "takes, create's included: add it to the input of "
                        (name door) " or of a door before it")))))))

(defn- check-owned-surface
  "A kind whose row carries a `:x-ref {:principal true}` field its
  `:create-schema` omits has an owner no caller names: the engine
  writes it. With no `:own-surface`, a worn grant that does not name
  the kind hides the row from that owner in silence (ticket ce9fdb99).
  `:no-own-surface` is the kind's one sentence saying why a
  grant-wearer should not reach it; a WARNING names the kind that
  declares neither. The declaration cannot say which door writes the
  field, so one a later door writes is named too, and its sentence
  says that."
  [r]
  (let [why (:no-own-surface r)]
    (when-not (or (nil? why) (and (string? why) (not (str/blank? why))))
      (err r :no-own-surface
           ":no-own-surface is one sentence: why a grant-wearer does not reach their own rows of this kind"))
    (when-some [cform (when-not (or why (:own-surface r)) (:create-schema r))]
      (let [entries (schema/entry-map (:schema r))
            asked (set (schema/entry-keys cform))
            stamped (into []
                          (filter (fn [k]
                                    (and (not (contains? asked k))
                                         (true? (get-in (entries k)
                                                        [:properties :x-ref :principal])))))
                          (schema/entry-keys (:schema r)))]
        (when (seq stamped)
          [(str "[owned-surface] data." (str/join ", data." (map name stamped))
                " names a principal the create model omits, so the engine writes it, "
                "and the kind declares no :own-surface: a worn grant that does not "
                "name the kind hides the row from that principal. Declare "
                ":own-surface {:by …}, or :no-own-surface with one sentence saying "
                "why a grant-wearer should not reach it")])))))

(defn- check-follow
  "A follow reaches a ref, and a :when guard's :reads are derived
  (docs/spec-related-row-law.md §6): [follow-not-a-ref] names a follow
  whose (data :f)/(input :f) carries no :kind, so no kind could be
  written in — a second hop, or a binder over a follow, is the
  registry's to bind and assembly's to name; [reads-handwritten] names
  a :when guard that also writes :reads."
  [r]
  (doseq [{:keys [door guard]} (guard-sites r)
          :when (:when guard)
          :let [deferred #(expr/bind-follows % (fn [ref] (when (expr/assembly-ref? ref) ::assembly)))]]
    (doseq [[kind ref _] (mapcat (comp expr/follows deferred)
                                 (cons (:when guard) (vals (:vars guard))))
            :when (nil? kind)]
      (err r :follow-not-a-ref
           (str "guard " (name (:name guard)) " on " (name door) " follows "
                (pr-str ref) ", a field with no :kind — follow starts from a "
                ":waymark/ref entry that names its kind")))
    (when (:reads-written guard)
      (err r :reads-handwritten
           (str "guard " (name (:name guard)) " on " (name door) " writes :reads "
                (pr-str (:reads guard)) "; a :when guard's reads are derived "
                "from its tree — drop :reads"))))
  [])

(defn- door-refs
  "[field kind props single?] for each `:kind` ref entry of a door's
  input form; single? is false for a list of refs."
  [form]
  (for [[k {:keys [properties schema]}] (some-> form schema/entry-map)
        :when (and (keyword? (:kind properties)) (ref-shape? schema))]
    [k (:kind properties) properties
     (not (some #(and (vector? %) (= :vector (first %)))
                (tree-seq #(and (vector? %) (= :maybe (first %))) rest schema)))]))

(defn- check-ref-unjudged
  "[ref-unjudged] (docs/spec-related-row-law.md §6): an action takes a
  `:kind` ref, and no guard at that door reads that kind, resolves the
  field, or narrows it with `:pick` — so the door accepts the id of any
  row of that kind. A warning: a ref that may name any row is sometimes
  the law, and a door that says so waives :ref-unjudged."
  [r]
  (vec
   (for [a (machine/actions-seq r)
         :when (and (:input a) (not (contains? (:waives a) :ref-unjudged)))
         :let [leaves (leaf-guards a)
               read (into #{} (mapcat :reads) leaves)
               resolved (into #{} (mapcat :resolves) leaves)]
         [f kind props _] (door-refs (:input a))
         :when (not (or (read kind) (resolved f) (:pick props)))]
     (str "[ref-unjudged] action " (name (:name a)) " field " (name f)
          " takes the id of any " (name kind) " row: no guard at the door "
          "reads " (name kind) ", and the field carries no :pick. May every "
          (name kind) " be named here? If so, waive :ref-unjudged at the "
          "door; if not, guard the door with a "
          "follow over (input " f "), or narrow the picker with :pick."))))

(defn- check-convertible-guard
  "[convertible-guard] (docs/spec-related-row-law.md §6): a code guard
  whose :reads is one kind and whose :judges is one ref field of that
  kind at its door is a `follow` candidate. Counted, not enforced. A
  guard that declares `:stays-code \"<why>\"` is listed with its reason
  instead, and one whose door already carries a declarative guard
  following the same field is covered by that tree. A :stays-code that
  is not one sentence is an error."
  [r]
  (let [forms (into {:create (or (:create-schema r) (:schema r))}
                    (for [a (machine/actions-seq r) :when (:input a)]
                      [(:name a) (:input a)]))
        sites (guard-sites r)
        follows (into #{}
                      (for [{:keys [door guard]} sites
                            :when (:when guard)
                            kind (:reads guard)
                            f (:judges guard)]
                        [door f kind]))]
    (into []
          (keep
           (fn [{:keys [door guard]}]
             (let [{gname :name :keys [judges reads check stays-code]} guard
                   [f] judges
                   [kind] reads
                   refs (into {} (for [[k kd _ single?] (door-refs (forms door))
                                       :when single?]
                                   [k kd]))]
               (when (and (contains? guard :stays-code)
                          (not (and (string? stays-code) (not (str/blank? stays-code)))))
                 (err r :stays-code
                      (str "guard " (name gname) " on " (name door) " declares "
                           ":stays-code " (pr-str stays-code) "; it is one "
                           "sentence saying why this guard stays code")))
               (when (and check (nil? (:when guard))
                          (= 1 (count judges)) (= 1 (count reads))
                          (= kind (refs f)))
                 (cond
                   stays-code
                   (str "[stays-code] info: guard " (name gname) " on " (name door)
                        " reads " (name kind) " over " (name f)
                        " and stays code: " stays-code)

                   (follows [door f kind]) nil

                   :else
                   (str "[convertible-guard] info: guard " (name gname) " on "
                        (name door) " reads one " (name kind) " row through "
                        (name f) ". Could a follow over (input " f ") say it? "
                        "If so, write it as a :when tree; if not, declare "
                        ":stays-code with one sentence saying why.")))))
           sites))))

(defn- law-read-fields
  "The data fields the kind's law reads: its guards' judged fields and
  trees, its derived facts' inputs and trees, and its ages' :until
  forms."
  [r]
  (into #{}
        (map (comp keyword name))
        (concat
         (for [{:keys [guard]} (guard-sites r)
               f (concat (:judges guard)
                         (when-some [w (:when guard)]
                           (mapcat (comp :data expr/info)
                                   (cons w (when (map? (:vars guard))
                                             (remove nil? (vals (:vars guard))))))))]
           f)
         (for [[_ d] (:derived r)
               f (concat (:over d) (some-> (:expr d) expr/info :data))]
           f)
         (for [[_ age] (let [ages (:expected-age r)] (when (map? ages) ages))
               :when (and (map? age) (contains? age :until))
               f (:data (expr/info (:until age)))]
           f))))

(defn law-follows
  "The [kind field] pairs the kind's law follows to on other rows: each
  (follow :kind <ref> :field) in its guards' trees, its derived facts'
  trees and its ages' :until forms, a follow nested in a ref included."
  [r]
  (letfn [(follows [form]
            (cond
              (seq? form)
              (concat (when (and (= 'follow (first form)) (= 4 (count form))
                                 (keyword? (second form)) (keyword? (nth form 3)))
                        [[(keyword (name (second form))) (keyword (name (nth form 3)))]])
                      (mapcat follows (rest form)))
              (map? form) (mapcat follows (vals form))
              (coll? form) (mapcat follows form)
              :else nil))]
    (into #{}
          (mapcat follows)
          (concat
           (for [{:keys [guard]} (guard-sites r)
                 :when (:when guard)
                 form (cons (:when guard)
                            (when (map? (:vars guard)) (remove nil? (vals (:vars guard)))))]
             form)
           (keep (comp :expr val) (:derived r))
           (for [[_ age] (let [ages (:expected-age r)] (when (map? ages) ages))
                 :when (and (map? age) (contains? age :until))]
             (:until age))))))

(defn date-unread
  "[date-unread], info (docs/spec-calendar-time.md §7): a date or
  instant field that no guard, fact or age reads, and that does not say
  `:record-only true` (kept, not acted on). `followed` names the fields
  another kind's law follows to (checks-assembly/followed-fields):
  read, though no law of this kind reads them."
  [r followed]
  (when (:schema r)
    (let [read (into (law-read-fields r) followed)]
      (for [[k {:keys [properties] s :schema}] (sort-by (comp str key) (schema/entry-map (:schema r)))
            :when (contains? #{:waymark/date :waymark/instant} (schema/leaf-head s))
            :when (not (:record-only properties))
            :when (not (contains? read k))]
        (str "[date-unread] info: field " (name k) " is a date no guard, fact or age"
             " reads. When " (name k) " passes, should anything happen or anyone"
             " hear? Give it a deadline (an :expected-age :until), a guard, or"
             " :record-only true to say it is kept, not acted on.")))))

(defn- check-date-unread
  "[date-unread] judged alone, where no other kind's follows are known;
  the registry judges it again against the world."
  [r]
  (date-unread r #{}))

;; ── integrations (docs/spec-integrations.md § 8) ─────────────────────

(def integration-findings
  "§ 8's nine findings: each its level, its remedy and, where a person
  can answer what the law cannot, its one plain question, whose {field},
  {power} and {door} are filled from what was found."
  {:integration-in-prose
   {:level :info
    :remedy "Declare the integration, then the event or effect that writes the field."
    :question "When your payment processor says a payment cleared, what should happen?"}
   :typed-after-the-fact
   {:level :warning
    :remedy "Give the kind an :on-event for it, or make the door an effect that writes the reference."
    :question "Who types {field} today, and where do they copy it from?"}
   :effect-no-key
   {:level :error
    :remedy "Key it on what makes it once: the row's id, plus a count if it repeats."
    :question "If this ran twice, how many {power}s should there be?"}
   :effect-no-failure-state
   {:level :error
    :remedy "Name the state a row waits in when the call fails."
    :question "When {power} fails, who should pick it up?"}
   :event-match-unfiltered
   {:level :error
    :remedy "Declare it filterable."}
   :event-door-unreachable
   {:level :error
    :remedy "Fill the input from the event, or fix the door's :from."}
   :unwinds-no-compensate
   {:level :error
    :remedy "Name its undo."
    :question "What has to be reversed when this {door} happens?"}
   :refused-event-untold
   {:level :warning
    :remedy "Name a seat to tell."
    :question "Who should hear when a payment cannot be applied?"}
   :source-unsigned
   {:level :warning
    :remedy "Use a signing source, or keep it on :via :inbox so a seat reads each event."}})

(defn- say-finding
  "One audit finding of `table` as the battery says it: `[name] level: `
  (an error's name rides its DefinitionError instead), what was found,
  its remedy and its question, each with the holes filled from `vars`."
  [table finding says vars]
  (let [{:keys [level remedy question]} (get table finding)
        fill (fn [s] (reduce-kv (fn [q k v] (str/replace q (str "{" (name k) "}") (str v)))
                                s vars))]
    (str (when-not (= :error level) (str "[" (name finding) "] " (name level) ": "))
         says ". " (fill remedy)
         (when question
           (str " Ask: " (fill question))))))

(defn integration-finding
  "One § 8 finding of docs/spec-integrations.md as the battery says it."
  [finding says vars]
  (say-finding integration-findings finding says vars))

(defn- inbox? [e] (= :inbox (:via e)))

(defn- ref-field? [k] (str/ends-with? (name k) "_ref"))

(def ^:private outside-words #"(?i)\b(processor|carrier|insurer)s?\b")

(defn- required-input [a]
  (when (:input a)
    (for [[k {:keys [properties]}] (schema/entry-map (:input a))
          :when (not (:optional properties))]
      k)))

(defn- integration-fields
  "The fields an :on-event finds a row by or fills, or an :effect writes."
  [r]
  (into #{}
        (concat (for [e (:on-event r) k (concat (keys (:match e)) (keys (:input e)))] k)
                (for [[_ a] (:actions r) k (keys (get-in a [:effect :writes]))] k))))

(defn- prose-strings [x] (filter string? (tree-seq coll? seq x)))

(defn- check-integration-in-prose
  "[integration-in-prose], info: a `*_ref` field no :on-event or :effect
  writes, or a kind whose prose names an outside system (a processor,
  carrier or insurer) and that declares no :on-event or :effect."
  [r]
  (let [fields (when (:schema r) (schema/entry-map (:schema r)))
        written (integration-fields r)
        declared? (or (seq (:on-event r)) (some (comp :effect val) (:actions r)))
        prose (concat (prose-strings (:display r))
                      (for [[_ a] (:actions r) :when (not (:engine a)) s (prose-strings (:display a))] s)
                      (for [[_ {:keys [properties]}] fields s (prose-strings properties)] s))
        word (some #(some-> (re-find outside-words %) second str/lower-case) prose)]
    (concat
     (for [f (sort (filter ref-field? (keys fields)))
           :when (not (contains? written f))]
       (integration-finding :integration-in-prose
                            (str "field " (name f) " holds an outside system's reference, and no :on-event or :effect writes it")
                            {}))
     (when (and word (not declared?))
       [(integration-finding :integration-in-prose
                             (str "the kind's prose names a " word ", and it declares no :on-event or :effect")
                             {})]))))

(defn- check-typed-after-the-fact
  "[typed-after-the-fact], warning: a door whose whole input is outside
  references — a person copying them from another system's screen —
  that no :on-event moves and that is no effect."
  [r]
  (let [moved (set (keep :door (remove inbox? (:on-event r))))]
    (for [[aname a] (:actions r)
          :when (not (or (:engine a) (:effect a) (contains? moved aname)))
          :let [ks (sort (input-keys a))]
          :when (and (seq ks) (every? ref-field? ks))]
      (integration-finding :typed-after-the-fact
                           (str "door " (name aname) " takes only " (str/join ", " (map name ks))
                                ", typed in from an outside system")
                           {:field (str/join " and " (map name ks))}))))

(defn- check-effects
  "[effect-no-key] and [effect-no-failure-state], errors: an :effect
  that does not say what makes it once, or where a row waits when its
  call fails. [unwinds-no-compensate], an error: an :unwinds entry that
  names an effect with no undo."
  [r]
  (doseq [[aname a] (:actions r)
          :when (not (:engine a))
          :let [eff (:effect a)]
          :when eff]
    (when (nil? (:idempotency-key eff))
      (err r :effect-no-key
           (integration-finding :effect-no-key
                                (str (name aname) " :effect has no :idempotency-key")
                                {:power (:power eff)})))
    (when (nil? (:fails-to eff))
      (err r :effect-no-failure-state
           (integration-finding :effect-no-failure-state
                                (str (name aname) " :effect has no :fails-to")
                                {:power (:power eff)}))))
  (doseq [[aname a] (:actions r)
          :when (not (:engine a))
          {e :effect} (:unwinds a)
          :when (nil? (get-in r [:actions e :effect :compensate]))]
    (err r :unwinds-no-compensate
         (integration-finding :unwinds-no-compensate
                              (str (name aname) " :unwinds " (name e) ", which declares no :compensate")
                              {:door (name aname)}))))

(defn- check-events
  "[event-match-unfiltered] and [event-door-unreachable], errors: an
  :on-event whose :match names a field the kind cannot find a row by,
  or whose :door no event could walk — no :from, or a required input
  the entry does not fill. [refused-event-untold], a warning: an entry
  that names no seat to :tell. The battery reads law, not rows: an
  approver seat on the integration's row is not in sight here, so the
  entry's own :tell is what answers."
  [r]
  (into []
        (mapcat
         (fn [{:keys [door] :as e}]
           (let [a (get-in r [:actions door])
                 label (str ":on-event " (name (:source e)) " " (:type e))]
             (doseq [f (sort (keys (:match e)))]
               (when-not (some #{:eq :in} (get-in r [:filterable f]))
                 (err r :event-match-unfiltered
                      (integration-finding :event-match-unfiltered
                                           (str label " :match names " (name f) ", which is not filterable by :eq")
                                           {}))))
             (when (and (not (keyword? (:from a))) (empty? (:from a)))
               (err r :event-door-unreachable
                    (integration-finding :event-door-unreachable
                                         (str label " runs " (name door) ", which no state opens")
                                         {})))
             (when-some [miss (seq (sort (remove (set (keys (:input e))) (required-input a))))]
               (err r :event-door-unreachable
                    (integration-finding :event-door-unreachable
                                         (str label " runs " (name door) " without "
                                              (str/join ", " (map name miss)) ", which its input requires")
                                         {})))
             (when (empty? (:tell e))
               [(integration-finding :refused-event-untold
                                     (str label " runs " (name door) " and names no seat to :tell when it is refused")
                                     {})]))))
        (remove inbox? (:on-event r))))

;; ── evidence (docs/spec-documents.md §8) ────────────────────────────

(def evidence-findings
  "§ 8's evidence finding: its level, its remedy and its one plain
  question, whose {door} and {document} are filled from what was found."
  {:evidence-in-prose
   {:level :warning
    :remedy "Declare the document field and name it in :evidence."
    :question "Must {door} wait for the {document}?"}})

;; §8's whole list. A receipt or a form is as often the engine's own
;; record or the UI's form as a filed paper, so the check judges only
;; kinds that hold a document field — the ones with somewhere to file it
(def ^:private document-word
  #"(?i)\b(?:photo|consent form|consent|signature|form|receipt)s?\b")

(defn- files-documents?
  "Whether `r` declares at least one :waymark/document field."
  [r]
  (boolean (some #(get-in (val %) [:properties :waymark/document])
                 (when (:schema r) (schema/entry-map (:schema r))))))

(defn- check-evidence-in-prose
  "[evidence-in-prose], warning: a door's words — its display or a
  guard's sentence — name a document (a photo, a form, a consent, a
  signature, a receipt) and the door names no :evidence. Only a kind
  that declares a :waymark/document field is judged: one with none has
  nowhere to file a paper. One finding per door, for the first document
  its words name."
  [r]
  (when (and (map? (:actions r)) (files-documents? r))
    (for [[door a] (sort-by (comp str key) (:actions r))
          :when (and (map? a) (not (:engine a)) (empty? (:evidence a)))
          :let [prose (concat (prose-strings (:display a))
                              (filter string? (keep #(when (map? %) (:explain %)) (:guards a))))
                found (some #(some-> (re-find document-word %) str/lower-case) prose)]
          :when found]
      (say-finding evidence-findings :evidence-in-prose
                   (str (name (:kind r)) "." (name door) " speaks of \"" found
                        "\" and names no :evidence")
                   {:door (name door) :document found}))))

;; ── measures (docs/spec-measures.md §8) ─────────────────────────────

(def measure-findings
  "§ 8's two audit findings: each its level, its remedy and its one
  plain question, whose {label} and {phrase} are filled from what was
  found."
  {:measure-untold
   {:level :warning
    :remedy "Name the seat that should hear a miss."
    :question "Who should hear when {label} misses its goal?"}
   :goal-in-prose
   {:level :info
    :remedy "Declare the measure and write the target as a goal row."
    :question "Is {phrase} a goal the house should track?"}})

(defn- check-measure-untold
  "[measure-untold], warning: a measure with no :tell. A blank :tell is
  [measure-shape]'s. Whether a named seat exists is a row the battery,
  reading law, does not see — [refused-event-untold]'s limit too — so
  the measure's own :tell is what answers here, and the cracks audit's
  measure-tell-unseated judges it against the active seats."
  [r]
  (when (map? (:measures r))
    (for [[mname m] (sort-by (comp str key) (:measures r))
          :when (and (map? m) (nil? (:tell m)))]
      (say-finding measure-findings :measure-untold
                   (str "measure " (name mname) " names no seat to :tell when it misses its goal")
                   {:label (:label m)}))))

(def ^:private percent-target
  #"(?i)(?:\b(?:under|over|below|above|at least|at most|less than|more than|no more than)\s+)?\d+(?:\.\d+)?\s*%")

(def ^:private within-days #"(?i)\bwithin\s+\d+\s+(?:business\s+)?days?\b")

(def ^:private share-of #"(?i)\bof\s+(?:all\s+|the\s+)?[a-z_]+s\b")

(def ^:private rate-target #"(?i)\b[a-z][\w-]*\s+rate\b")

(defn target-phrase
  "The target one prose string states in words, or nil: a percentage
  with its comparison, \"within N days\" beside a share \"of orders\", or
  a rate held to a number. A dashboard slot's label is judged by it at
  its write (waymark10.dashboard/label-states-no-target)."
  [s]
  (or (re-find percent-target s)
      (when (re-find share-of s) (re-find within-days s))
      (when (re-find #"\d" s) (re-find rate-target s))))

(defn- check-goal-in-prose
  "[goal-in-prose], info: the kind's prose — its description, a door's
  or a field's words — states a target in words, one finding per
  phrase. A dashboard slot's label is a row, which the battery, reading
  law, does not see; its own write warns it."
  [r]
  (let [fields (when (:schema r) (schema/entry-map (:schema r)))
        prose (concat (prose-strings (select-keys r [:description :display]))
                      (for [[_ a] (:actions r) :when (not (:engine a)) s (prose-strings (:display a))] s)
                      (for [[_ {:keys [properties]}] fields s (prose-strings properties)] s))]
    (for [phrase (distinct (keep target-phrase prose))]
      (say-finding measure-findings :goal-in-prose
                   (str "the kind's prose states a target in words: \"" phrase "\"")
                   {:phrase (str "\"" phrase "\"")}))))

;; ── teams (docs/spec-teams.md §9) ───────────────────────────────────

(def teams-findings
  "§ 9's three audit findings: each its level, its remedy and its one
  plain question, whose {field} is filled from what was found."
  {:actor-in-prose
   {:level :warning
    :remedy "Make it a member ref with :role or :in-team, or a team ref; an outside party is an outside member."
    :question "Who is the {field}, and what makes someone allowed to be one?"}
   :hold-unaddressed
   {:level :info
    :remedy "Address it: :by (data :{field})."
    :question "Whose tap should this wait for: yours, or the {field}'s?"}
   :approver-unroled
   {:level :warning
    :remedy "Give {field} the role an approver must hold."
    :question "Who is allowed to approve this, and what makes them allowed?"}})

(declare field-heads)

(def ^:private standings
  #{"therapist" "signer" "cosigner" "crew" "lead" "carrier" "insurer" "supplier"})

(def ^:private standing-word
  #"(?i)\b(therapist|signer|cosigner|crew|lead|carrier|insurer|supplier)s?\b")

(defn- standing-value? [v]
  (let [s (str/lower-case (if (keyword? v) (name v) (str v)))]
    (or (contains? standings s) (str/starts-with? s "crew_"))))

(defn- enum-values [s]
  (when (and (vector? s) (= :enum (first s)))
    (remove map? (rest s))))

(defn- people-refs
  "The member and team ref fields of r, in declaration order."
  [r]
  (when (:schema r)
    (filterv #(contains? #{:member "member" :team "team"} (:kind %))
             (schema/ref-fields (:schema r)))))

(defn- hold-by-field
  "The field a (hold … :by (data :f)) addresses, or nil."
  [guard]
  (let [by (:hold-by guard)]
    (when (and (seq? by) (= 'data (first by)) (keyword? (second by)))
      (second by))))

(defn- check-actor-in-prose
  "[actor-in-prose], warning: a string or enum field named for a
  standing (a signer, a crew_lead), an enum offering one (crew_b), or a
  kind note naming one — a person kept as words, whom no law checks."
  [r]
  (let [heads (field-heads r)]
    (concat
     (for [k (sort (keys heads))
           :when (#{:string :enum} (get heads k))
           :when (or (some standings (str/split (str/lower-case (name k)) #"_"))
                     (some standing-value? (enum-values (schema/field-schema (:schema r) k))))]
       (say-finding teams-findings :actor-in-prose
                    (str "field " (name k) " names a person by standing in words, and no law says who may be one")
                    {:field (name k)}))
     (when-some [w (let [note (get-in r [:display :description])]
                     (when (string? note)
                       (some-> (re-find standing-word note) second str/lower-case)))]
       [(say-finding teams-findings :actor-in-prose
                     (str "the kind's note names a " w " in words")
                     {:field w})]))))

(defn- check-hold-unaddressed
  "[hold-unaddressed], info: a hold with neither :by nor :for :role on a
  kind whose rows name a member or a team, so it waits on whoever's
  person the agent is rather than on the one the row names."
  [r]
  (when-some [f (:field (first (people-refs r)))]
    (for [{:keys [door guard]} (guard-sites r)
          :when (:hold guard)
          :when (nil? (:hold-by guard))
          :when (nil? (:hold-role guard))]
      (say-finding teams-findings :hold-unaddressed
                   (str "door " (name door) " holds with no :by or :for :role, and the row names a "
                        (name f))
                   {:field (name f)}))))

(defn- check-approver-unroled
  "[approver-unroled], warning: a hold addressed :by (data :f) where f
  declares no :role or :in-team, so anyone named may approve. A hold
  that also says :for :role already judges its addressee's role."
  [r]
  (let [refs (when (:schema r)
               (into {} (map (juxt :field identity)) (schema/ref-fields (:schema r))))]
    (for [{:keys [door guard]} (guard-sites r)
          :let [f (hold-by-field guard)]
          :when f
          :when (nil? (:hold-role guard))
          :let [ref (get refs f)]
          :when (not (or (:role ref) (contains? ref :in-team)))]
      (say-finding teams-findings :approver-unroled
                   (str "door " (name door) " holds for whoever " (name f)
                        " names, and " (name f) " declares no :role or :in-team")
                   {:field (name f)}))))

;; ── accounts (docs/spec-ledger-money.md §10) ─────────────────────────

(defn- check-account-unbounded
  "[account-unbounded], info: a :count account with no :never-below that
  does not say :may-go-negative true."
  [r]
  (for [[n a] (sort-by (comp str key) (:accounts r))
        :when (= :count (:unit a))
        :when (not (contains? a :never-below))
        :when (not (:may-go-negative a))]
    (str "[account-unbounded] info: account " (name n) " is a count with no"
         " :never-below. Add :never-below 0, or say :may-go-negative true."
         " Can there ever be fewer than none of " (name n) "?")))

(def ^:private balance-name #"(^|_)(on_hand|stock|balance|paid)(_|$)|_total$")

(def ^:private money-name #"(^|_)(price|amount|fees?|copay)(_|$)|_cents$")

(def ^:private money-balance-name #"(^|_)(balance|paid)(_|$)|_total$")

(defn- field-label [props]
  (some #(when (string? %) %)
        [(:title props) (:label props) (get-in props [:x-display :label])]))

(defn- field-heads
  "Each data field of r → the head type of its schema form."
  [r]
  (when (:schema r)
    (into {}
          (for [k (schema/entry-keys (:schema r))]
            [k (schema-head (schema/field-schema (:schema r) k))]))))

(defn- posted-accounts
  "The account names any door of r posts to on its own row's kind."
  [r]
  (set (for [a (machine/actions-seq r)
             e (:posts a)
             :let [acct (:account e)]
             :when (and (vector? acct) (= 3 (count acct)))]
         (nth acct 2))))

(defn- money-field?
  "True when data field k holds money: a :waymark/money field, or an
  :int or :decimal one named or labelled as money."
  [heads props k]
  (or (= :waymark/money (get heads k))
      (boolean (and (#{:int :decimal} (get heads k))
                    (or (re-find money-name (name k))
                        (some-> (field-label (get-in props [k :properties]))
                                (str/includes? "$")))))))

(defn- check-balance-typed
  "[balance-typed], warning: a numeric field named like a balance that a
  door writes from its input and that is no account and no :posts moves."
  [r]
  (let [heads (field-heads r)
        written (into (g/door-accepts r :create)
                      (mapcat #(g/door-accepts r (:name %)))
                      (machine/actions-seq r))
        moved (into (set (keys (:accounts r))) (posted-accounts r))]
    (for [k (sort (keys heads))
          :when (#{:int :decimal :double :number :waymark/money} (get heads k))
          :when (re-find balance-name (name k))
          :when (contains? written k)
          :when (not (contains? moved k))
          :when (not (g/engine-written? r k))]
      (str "[balance-typed] field " (name (:kind r)) "." (name k)
           " is a balance a door types in from its input, and no posting moves it."
           " Declare it an account and give the doors that change it :posts."
           " What makes " (name k) " go up or down, and should that be the only way?"))))

(defn- check-money-no-currency
  "[money-no-currency], warning: an :int or :decimal field whose name or
  label says money. A field waived with `{:not-money \"why\"}` — a rate,
  or an estimate never posted — is quiet, the way `{:not-a-ref \"why\"}`
  waives [unref'd-ids]."
  [r]
  (let [heads (field-heads r)
        props (when (:schema r) (schema/entry-map (:schema r)))]
    (for [k (sort (keys heads))
          :when (#{:int :decimal} (get heads k))
          :when (not (contains? (:accounts r) k))
          :when (money-field? heads props k)
          :let [why (get-in props [k :properties :not-money])]
          :when (not (and (string? why) (not (str/blank? why))))]
      (str "[money-no-currency] field " (name (:kind r)) "." (name k)
           " holds money as a bare " (name (get heads k)) "."
           " Make it :waymark/money; the migration fills the house's currency."
           " Which currency is " (name k) " in?"))))

(defn- check-reconcile-typed
  "[reconcile-typed], warning: a guard that compares two or more typed
  money fields of its own row, none of them a fact."
  [r]
  (let [heads (field-heads r)
        props (when (:schema r) (schema/entry-map (:schema r)))
        sites (for [{:keys [door guard]} (guard-sites r)
                    :let [fs (filter #(or (money-field? heads props %)
                                          (and (#{:int :decimal} (get heads %))
                                               (re-find money-balance-name (name %))))
                                     (g/data-reads guard))]
                    :when (>= (count fs) 2)
                    :when (not-any? #(g/engine-written? r %) fs)]
                [door guard fs])]
    (when-some [[door guard fs] (first sites)]
      [(str "[reconcile-typed] guard " (name (:name guard)) " on "
            (name (:kind r)) "." (name door) " compares "
            (str/join ", " (map name fs)) ", each typed by hand."
            " Declare :reconciles with each side as a balance."
            " Where do the numbers in " (name (:kind r))
            " come from before someone types them?")])))

(defn run-all
  "The full battery in waymark9 order, after § 8's integration findings
  (docs/spec-integrations.md); throws the first error, returns
  {:warnings [str …] :info [str …]}. [convertible-guard],
  [stays-code], [date-unread], [integration-in-prose], [goal-in-prose],
  [hold-unaddressed] and [account-unbounded] are info
  (docs/spec-related-row-law.md §6): counted, not enforced, so they
  never land among the warnings."
  [rmap]
  {:info (-> (vec (check-convertible-guard rmap))
             (into (check-date-unread rmap))
             (into (check-integration-in-prose rmap))
             (into (check-goal-in-prose rmap))
             (into (check-hold-unaddressed rmap))
             (into (check-account-unbounded rmap))
             (into (check-keep-undeclared rmap)))
   :warnings
   (into []
         (mapcat #(% rmap))
         [check-effects check-events check-typed-after-the-fact
          check-tokens check-reachability check-terminal-no-exit
          check-allow-undo check-allow-after-end
          check-reversible check-one-way check-final check-guard-declarations
          check-guard-templates check-create-guards check-closure
          check-handler-signatures check-opaque-residue
          check-state-field check-summary-template check-waive-tokens check-purge check-keep
          check-on-fact
          check-place check-edit check-frozen-in check-altitude check-long-text
          check-options check-ref-shape check-resolvers
          check-computed check-filterable check-scope-default
          check-sortable check-default-filters
          check-absent-as check-index check-collection-doors
          check-faceted check-views check-measure-shape check-measure-untold
          check-evidence-in-prose
          check-oneof check-unique check-links
          check-derived check-renames check-unless check-stamp-not-by
          check-did-doors check-require
          check-defaults check-answered-at-a-door check-waits check-left-by
          check-reached-by check-expected-age
          check-follow check-remedy-bindings check-guard-writers
          check-ref-unjudged
          check-owned-surface
          check-actor-in-prose check-approver-unroled
          check-balance-typed check-money-no-currency check-reconcile-typed])})
