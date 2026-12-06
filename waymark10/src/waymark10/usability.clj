(ns waymark10.usability
  "The usability battery: seven declaration-time policies that hold
  every kind to inputs a person can actually answer (waymark-0ee),
  to endings a person can come back from (waymark-9u10), and to
  fields a form can offer rather than a box that wants JSON
  (waymark-2hd0).

  The motivating complaint, recorded so the policies keep their
  reason: creating a saved view offered no hints for the right and
  left gestures or the card fields — a human was asked to RECALL
  tokens the engine knows exhaustively, into a blank text box. The
  fix is not a better form. The form, the MCP tool description and
  the generated docs are all PROJECTIONS of the declaration, so the
  cheapest place to make every client kinder at once is the
  declaration, and the cheapest way to make a declaration kinder is
  to say out loud, once, where it is unkind.

      1 effort honesty          no recall where selection is possible
      2 mandatory display prose labels, hints, and enum prose
      3 composition scaffolding a blank textarea has something in it
      4 gesture duties          a swipe is short, cheap and undoable
      5 card completeness       a row can name itself
      6 cheap reverses          a costless ending has a way back
      7 spelled by hand         a field a form can offer, or a sentence
                                saying why a person spells it

  An eighth finding, `remedies`, lives here for its prose and prints
  from the check CLI beside the fence census: a guard that refuses in
  words and names no way out (waymark-fp62.2.1).

  WHY THIS IS NOT waymark10.checks. The fail-fast gate in
  waymark10.checks runs inside `defresource`, at import, and prints
  every warning it finds on *err*. That is right for a battery of a
  dozen opinions and wrong for a battery of a hundred: a boot, a test
  run and a REPL load would each recite the whole fix-list, and a
  warning recited that often is a warning nobody reads. These
  policies run in the CHECK CLI instead (waymark10.check), where an
  author is asking the question on purpose. They are opinions, they
  print with a fix named, and they never change an exit code — the
  one refusal this bead names is a create guard that already exists
  (see `card-fields-guard-note` below).

  Every policy returns strings shaped like the checks battery's:
  \"[policy-name] …\", one sentence, naming the fix."
  (:require [clojure.string :as str]
            [waymark10.checks :as checks]
            [waymark10.demand :as demand]
            [waymark10.guards :as g]
            [waymark10.machine :as machine]
            [waymark10.schema :as schema]))

(set! *warn-on-reflection* true)

;; ── shared introspection ────────────────────────────────────────────

(defn- leaf-guards [a] (mapcat g/iter-leaves (:guards a)))

(defn human-invokable?
  "Can a person meet this door at all? A leaf guard declaring `:hide`
  conceals the action from every envelope — the grant's :extend is
  minted by the approval effect and never rendered — so prose owed to
  a human is not owed there. Everything else is a form somebody may
  one day open."
  [action]
  (not-any? :hide (leaf-guards action)))

(defn- create-door
  "The create door as an action-shaped map, so one set of policies
  reads both surfaces. Its guards are :create-guards, its input the
  :create-schema (the :schema when none is spelled), and it has no
  :edit — which is exactly why composition scaffolding bites hardest
  here: a create form has no document to prefill from."
  [r]
  {:name :create
   :input (or (:create-schema r) (:schema r))
   :guards (:create-guards r)})

(defn- doors
  "Every input surface a caller fills: the create door first, then the
  actions that take input, in name order."
  [r]
  (into [(create-door r)]
        (filter :input)
        (machine/actions-seq r)))

(defn- where-of [door]
  (if (= :create (:name door))
    "the create door"
    (str "action " (name (:name door)))))

(defn- demanding-entries
  "The entries of one door's input that actually ASK the caller for
  something. A :const is pre-bound; a hidden or :secret field never
  renders; a place-scope key is bound by the part the caller is
  already looking at; a derived fact is the engine's own and no
  caller may write it. Everything else is a demand.

  :x-display {:raw true} is deliberately NOT an exemption, though it
  was tried: the long-text check reads :raw as \"a display shape IS
  declared — raw text\", and saved_view's :where wears it for exactly
  that reason while being the most hand-authored field in the
  framework. A marker that means two things cannot carry an
  exemption. Returns [[k entry json-schema-prop] …] in declaration
  order."
  [r door]
  (let [form (:input door)
        props (:properties (schema/json-schema form))
        place-key (get-in r [:part-scopes (:place door) :key])
        derived (set (keys (:derived r)))]
    (into []
          (keep (fn [[k {:keys [properties] :as entry}]]
                  (when-not (or (contains? properties :const)
                                (:secret properties)
                                (get-in properties [:x-display :hidden])
                                (contains? derived k)
                                (= k place-key))
                    [k entry (get props k)])))
          (schema/entry-map form))))

(defn- listing [ks] (str "[" (str/join " " (map (comp str keyword name) ks)) "]"))

(defn- unwrap-maybe
  "The non-null arm of a projected property: `[:maybe X]` reaches the
  wire as oneOf/anyOf beside a null, and a form judges by X."
  [prop]
  (if-some [alts (and (map? prop) (or (:oneOf prop) (:anyOf prop)))]
    (or (first (remove #(= "null" (:type %)) alts)) prop)
    prop))

(defn- object-with-fields
  "The projected property when it is a map with declared keys — the
  shape the generic form renders as a sub-form — else nil."
  [prop]
  (let [p (unwrap-maybe prop)]
    (when (and (map? p) (= "object" (:type p)) (seq (:properties p)))
      p)))

;; ── 1 · effort honesty ──────────────────────────────────────────────

(def declaration-reads
  "The `:reads` a guard may declare that are answered by the WORLD —
  the clock, the caller, the wiring — rather than by rows. Everything
  else a guard reads is `:storage` or a kind keyword (guards.clj's own
  vocabulary), which means the judgment is against DATA.

  scenario/offline-reads draws a nearby line for a nearby reason (what
  a storage-free judgment can honestly supply); this one is about what
  a published SCHEMA could honestly enumerate, and `:services` sits on
  the near side of it here — the registry a service hook answers from
  is a projection of declarations, which is exactly what well-known
  publishes.

  `:within` (waymark-jfv.20) sits on this side too: which write opened
  the door is a fact about the CALL, like the principal, and a guard
  reading it judges no row."
  #{:now :principal :services :services.features :transitions :within})

(defn- reads-rows?
  "Does this guard judge against rows rather than against the
  declaration? See `effort-honesty`'s docstring for why the answer
  decides whether policy 1 asks its question."
  [lg]
  (boolean (some (complement declaration-reads) (:reads lg))))

(defn- options-advertised?
  "Does this projected property name where its tokens come from?

  Two places to look, because a field is not always a token. `:scope`
  is a LIST OF ENTRIES — a kind, its actions, the fields and filter
  that narrow them — and the vocabulary belongs to the entry's parts,
  not to the list. `:x-options` needed no new capability to say so
  (waymark-7rw): an item's fields are each other's siblings, so `:of`
  resolves inside the entry a person is filling in, and the annotation
  lands in the item schema where a client meets it. A list whose ITEMS
  advertise has advertised.

  And a map that HOLDS such a list is the same question one level
  out: a member invite's `grant` is an object whose `scope` is that
  list, and a map any of whose properties advertises has advertised."
  [prop]
  ;; an OPTIONAL list is the same list: `[:maybe …]` reaches the wire
  ;; as a null arm beside the array, and the vocabulary sits on the
  ;; array's items exactly as before, so the question is asked of that
  ;; arm (the seat's old wake field is the case that found this)
  ;; …and an OPTIONAL SCALAR is the same scalar: the entry's recipe
  ;; rides the projection's outer node, which for `[:maybe :string]`
  ;; is the oneOf wrapper and not the string arm, so the question is
  ;; asked of the wrapper first (the seat's `walk` is the case that
  ;; found this — a walk-judging guard's :open bought a picker warning
  ;; nobody could clear, bead waymark-fp62.12)
  ;; …and an item map is a map like any other: a peer's narrowings are a
  ;; list of {caller, scope}, whose scope is that list of entries, so an
  ;; item property is asked the whole question, not only its own recipe
  (let [p (unwrap-maybe prop)]
    (boolean (or (:x-options prop)
                 (:x-options p)
                 (some options-advertised? (vals (get-in p [:items :properties])))
                 (some options-advertised? (vals (:properties p)))))))

(defn effort-honesty
  "No recall where selection is possible.

  The check's proxy for \"legal values enumerable from the
  declaration\" is the closure rule's own escape hatch. A guard that
  judges an input field must tell the client what the field wants —
  an acceptance set, a relation, a schema constraint — or acknowledge
  the gap with `:open` (waymark10.checks/check-closure, which is a
  definition ERROR without one). Every `:open` in this codebase says
  the same thing in different words: the legal tokens are the
  registry's, one GET away, and enumerating them into the form would
  duplicate the registry. That acknowledgment is exactly the
  admission this policy re-raises as an opinion — the engine knows
  the answers exhaustively and the human is typing them from memory.

  So: a guard-judged field whose demand class is recall or
  composition, on a door whose guard escaped closure with `:open`,
  warns. A field that already carries an enum, a const or an x-ref
  (demand class selection) is silent, which is the whole point — the
  fix clears the warning.

  Silent too, since waymark-8sg: a field carrying `:x-options`, the
  RUNTIME vocabulary. The warning's own sentence always offered three
  fixes — \"an :enum, a :kind ref, or a vocabulary the schema can
  publish\" — and for a whole year the third one did not exist, which
  is why this policy's first run was a fix-list nobody could clear.
  It is read straight off the projected property rather than through
  `demand/field-class`, deliberately: the class on the wire stays
  honest (a `:where` a person still composes by hand is composition,
  picker or no picker), while the OPINION is satisfied, because what
  the opinion objects to is the engine hiding a vocabulary it holds.

  NARROWED by waymark-7rw: the policy asks its question of guards that
  judge against the DECLARATION, and stays quiet about guards that
  judge against ROWS (`reads-rows?` — a `:storage` or kind keyword in
  the guard's own `:reads`). Every one of `:x-options`' sources is a
  projection of declarations answering out of a document a client
  already holds; rows are the collection's business and no published
  schema can enumerate them. The two shapes the access kinds put in
  front of this policy are the argument:

  - the COLLISION test (`role`'s one-spelling). The rows it could list
    are the names already TAKEN — a chip row of them would offer
    exactly the tokens the guard is about to refuse, which is a worse
    form than a blank box, not a better one.
  - the REGISTRY test (`member`'s roles-registered). The rows ARE the
    legal answers, but they live behind a scoped, paged collection GET
    that a one-hop recipe cannot honestly promise; the guard already
    names the door where a missing one is MADE (`:remedies`), and that
    door plus a sentence is the affordance, not a fake picker.

  What those fields still owe is prose — which policy 2 demands and,
  since waymark-7rw, gets. A row-backed source is filed, not faked."
  [r]
  (let [seen (volatile! #{})]
    (into []
          (mapcat
           (fn [door]
             (when (human-invokable? door)
               (let [props (:properties (schema/json-schema (:input door)))
                     entries (schema/entry-map (:input door))]
                 (for [lg (leaf-guards door)
                       :when (and (:open lg) (seq (:judges lg))
                                  (not (reads-rows? lg)))
                       f (:judges lg)
                       :when (contains? entries f)
                       :let [prop (get props f)
                             cls (demand/field-class f prop #{})
                             token [(:name door) f]]
                       :when (and (#{"recall" "composition"} cls)
                                  (not (options-advertised? prop))
                                  (not (contains? @seen token)))]
                   (do (vswap! seen conj token)
                       (str "[effort-honesty] " (where-of door) " field " f
                            " is free text, but guard " (name (:name lg))
                            " judges it against tokens the engine enumerates"
                            " exhaustively (its :open acknowledges the gap) —"
                            " every client renders a blank box where a picker"
                            " belongs; give " f " an :enum, a :kind ref, or a"
                            " vocabulary the schema can publish")))))))
          (doors r))))

;; ── 2 · mandatory display prose ─────────────────────────────────────

(def ^:private typed-demands #{"recall" "composition"})

(defn- value-leaf
  "The branch of a property that carries a value. An optional entry
  publishes as anyOf/oneOf with a null branch; every widget question
  — blank box, bare enum tokens — is about the other branch."
  [prop]
  (or (first (remove #(= "null" (:type %))
                     (concat (:anyOf prop) (:oneOf prop))))
      prop))

(defn- blank-box?
  "Would this property render as an empty box with nothing in it? A
  boolean, a number, an instant or a date arrives at a real control —
  a checkbox, a spinner, a calendar — and a label is enough to answer
  it. A bare string, array or object arrives as a rectangle, and a
  rectangle is where the hint sentence earns its keep."
  [prop]
  (let [leaf (value-leaf prop)
        t (:type leaf)]
    (and (not (contains? leaf :format))
         (not (contains? #{"boolean" "integer" "number"} t)))))

(defn display-prose
  "Labels, hint sentences, and prose for enum values.

  At most TWO sentences per door — the prose one and the enum one —
  because a fix-list reads as a to-do per FORM and a per-field
  spelling of the same two facts is a wall nobody works through:

  - fields with no `:x-display :label`. The generic client titles the
    field name when nothing else is offered (`prep_minutes` → \"Prep
    Minutes\"), which is a courtesy and not a label; and an MCP tool
    description shows the agent the bare token either way.
  - fields whose demand is recall or composition and carry no
    `:x-display :help` sentence. A selection is self-explaining once
    labeled; a free box is a memory test until somebody says what
    belongs in it. `:help` is the key the generic form already
    renders beneath the field.
  - enum fields whose values carry no prose. `:x-display {:choices
    {\"local\" \"…\"}}` is the spelling; without it a select offers
    wire tokens and the human guesses.

  The create door counts as a human-invokable door, deliberately —
  the complaint that filed this bead was about a CREATE form."
  [r]
  (into []
        (mapcat
         (fn [door]
           (when (human-invokable? door)
             (let [es (demanding-entries r door)
                   unlabelled (for [[k {:keys [properties]} _] es
                                    :when (nil? (get-in properties
                                                        [:x-display :label]))]
                                k)
                   unhinted (for [[k {:keys [properties]} prop] es
                                  :when (and (nil? (get-in properties
                                                           [:x-display :help]))
                                             (typed-demands
                                              (demand/field-class k prop #{}))
                                             (blank-box? prop))]
                              k)
                   ;; a nested map's own fields (waymark-2hd0): the
                   ;; sub-form renders each under its label, so an
                   ;; unlabelled sub-field is the same bare token one
                   ;; level down — read off the projection, where the
                   ;; nested entry's :x-display already rode
                   unlabelled-sub (for [[k _ prop] es
                                        :let [o (object-with-fields prop)]
                                        :when o
                                        [sk sp] (:properties o)
                                        :when (nil? (get-in sp [:x-display :label]))]
                                    (keyword (str (name k) "." (name sk))))
                   unlabelled (concat unlabelled unlabelled-sub)
                   tokenised (for [[k {:keys [properties]} prop] es
                                   :when (and (seq (:enum (value-leaf prop)))
                                              (empty? (get-in properties
                                                              [:x-display
                                                               :choices])))]
                               k)]
               (cond-> []
                 (or (seq unlabelled) (seq unhinted))
                 (conj (str "[display-prose] " (where-of door) " renders"
                            " without prose"
                            (when (seq unlabelled)
                              (str " — no :x-display :label on "
                                   (listing unlabelled)))
                            (when (seq unhinted)
                              (str (if (seq unlabelled) ", and" " —")
                                   " no :help sentence on the typed demand(s) "
                                   (listing unhinted)))
                            ": a field with neither is a bare wire token in"
                            " the form and an unexplained argument in the MCP"
                            " tool; give each an :x-display {:label … :help …}"))
                 (seq tokenised)
                 (conj (str "[display-prose] " (where-of door) " offers the"
                            " enum(s) " (listing tokenised) " as bare wire"
                            " tokens — declare :x-display {:choices {\"token\""
                            " \"the sentence a person reads\"}} so every"
                            " client shows prose, not spelling")))))))
        (doors r)))

;; ── 3 · composition scaffolding ─────────────────────────────────────

(defn- scaffolded?
  "Does this door hand the caller something to start from? Three
  spellings, and the bead names all three: a declared `:default`
  (the form prefills it), an `:examples` value (standard JSON Schema,
  read by agents and offered as the field's placeholder), or a
  template — which on an ACTION means `:edit` prefilling the very
  field that demands composition, the document's current prose as the
  starting text. The create door has no document, so only the first
  two can save it, which is why this policy bites there."
  [door composing]
  (let [entries (schema/entry-map (:input door))
        prefilled (set (get-in door [:edit :prefill]))]
    (or (some (fn [k] (let [p (:properties (get entries k))]
                        (or (contains? p :default) (contains? p :examples))))
              composing)
        (boolean (seq (filter prefilled composing))))))

(defn composition-scaffolding
  "An action or create door whose demand class is composition must
  hand the caller something to start from. A composition input with
  nothing is a blank textarea in every client — the highest-effort
  demand the vocabulary has, made from a standing start."
  [r]
  (into []
        (keep
         (fn [door]
           (when (human-invokable? door)
             (let [es (demanding-entries r door)
                   composing (for [[k _ prop] es
                                   :when (= "composition"
                                            (demand/field-class k prop #{}))]
                               k)]
               (when (and (seq composing) (not (scaffolded? door composing)))
                 (str "[composition-scaffolding] " (where-of door)
                      " demands composition in " (listing composing)
                      " with nothing to start from — a blank textarea in"
                      " every client; declare a :default, an :examples"
                      " value, or an :edit template that prefills it"))))))
        (doors r)))

;; ── 4 · gesture duties ──────────────────────────────────────────────

(def ^:private gesture-label-budget
  "A deck chip sits under a thumb, beside its twin. Two words."
  16)

(defn gesture-duties
  "An action bound to a deck gesture owes three things the same swipe
  cannot ask twice: a SHORT label (the chip is a thumb wide), a
  demand of at most selection (a swipe collects a decision, never a
  form), and a way back — reversible, idempotent, or confirm-gated.

  Reversibility is already law here, not opinion:
  waymark10.checks.views/deck-gesture-problems refuses a declared view
  whose gesture binds a non-reversible action. This policy states the
  duty in full anyway, because the same three questions are asked of
  a saved_view row at WRITE time by the same shared battery, and a
  duty split across two documents is a duty nobody can read."
  [r]
  (into []
        (comp
         (filter #(= :deck (:kind %)))
         (mapcat
          (fn [v]
            (mapcat
             (fn [side]
               (let [aname (get v side)
                     a (get (:actions r) aname)]
                 (when a
                   (let [label (get-in a [:display :label])
                         effort (if (:input a)
                                  (demand/effort a
                                                 (schema/json-schema (:input a))
                                                 (get-in r [:part-scopes
                                                            (:place a) :key]))
                                  "assent")
                         safety (:safety a)
                         lead (str "[gesture-duties] view " (:name v)
                                   " binds " side " to " (name aname) ", ")]
                     (cond-> []
                       (or (str/blank? (str label))
                           (< gesture-label-budget (count (str label))))
                       (conj (str lead "whose chip reads "
                                  (pr-str (str label)) " — a gesture sits"
                                  " under a thumb beside its twin; give it a"
                                  " :display :label of a word or two"))

                       (demand/heavier? effort "selection")
                       (conj (str lead "whose demand is " effort
                                  " — a swipe collects a decision, never a"
                                  " form; bind a gesture to an action of"
                                  " effort selection or less, and leave the"
                                  " typing to the row's own screen"))

                       (not (or (:reversible safety) (:idempotent safety)
                                (:confirm safety)))
                       (conj (str lead "which is neither reversible nor"
                                  " idempotent nor confirm-gated — a swipe is"
                                  " a snap judgment and owes a way back;"
                                  " declare :undo, :idempotent, or :confirm")))))))
             [:right :left]))))
        (:views r)))

;; ── 5 · card completeness ───────────────────────────────────────────

(def card-fields-guard-note
  "The bead's one REFUSAL, and the reconciliation it wanted recorded:
  a saved_view's chosen :card fields validated against the target
  kind's schema, refusing by name. That guard already exists and
  already refuses — waymark10.saved-view/composes-declared-primitives
  runs waymark10.checks.views/view-problems at create AND revise, whose
  :card branch answers \":card names [:nope], not data field(s) of
  the schema\" and, for a prose field with no teaser flag, names that
  too. Nothing was added here; a test now pins it
  (waymark10.usability-test), because an unwitnessed law is a law
  waiting to be deleted."
  :waymark10.saved-view/composes-declared-primitives)

(defn card-completeness
  "A nav-visible kind must be able to name one of its rows.

  :summary is already mandatory — waymark10.checks/check-summary-template
  refuses a declaration without one — so what is left is the LABEL:
  the short name a ref picker, a card and a link badge show. The
  engine defaults it to \"{data.name}\" when the schema declares a
  :name field (waymark10.server.invoke/label-of); a nav-visible kind
  with neither a :label-template nor a :name field labels its rows
  with a raw id everywhere it is referenced."
  [r]
  (if (and (contains? #{:primary :secondary} (:nav r))
           (nil? (:label-template r))
           (not (contains? (set (schema/entry-keys (:schema r))) :name)))
    [(str "[card-completeness] a :" (name (:nav r)) "-nav kind with no"
          " :label-template and no :name field to default from — every ref"
          " picker, card and link badge falls back to the raw id; declare"
          " :label-template")]
    []))

(defn purpose-missing
  "A CORE kind — one the framework enrols, which no application names
  in its resources vector — that declares no :purpose (ticket
  a1f19281). Discover lists it beside ninety others with no sentence
  on when to reach for it, so an agent reads specs to tell it from its
  neighbours. Not in `policies`: an application's own kind is not held
  to it, and `waymark10.check` asks it of the enrolled kinds only."
  [r]
  (if (:purpose r)
    []
    [(str "[purpose] a core kind with no :purpose — discover shows no"
          " sentence on what it is for or when to use it; declare"
          " {:what :when :not}")]))

;; ── 6 · cheap reverses ──────────────────────────────────────────────
;;
;; waymark-9u10, the owner's rule after the first planned Sunday: "if
;; it costs nothing to undo, we should be able to undo." The fail-fast
;; battery already demands a :one-way sentence on every non-reversible
;; door (checks/check-one-way), and a sentence about MEANING passes
;; it: decision.finish said "Done is the record; a finished decision
;; stays finished" while the declaration showed no cost at all — no
;; handler, no input, no cascade, no push — and no door out of done.
;; So this policy reads what the declaration can SEE, and the sentence
;; is not a silencer: the one-way check requires it everywhere, so it
;; carries no signal about cost. Two things silence it — a visible
;; cost (a handler, an input, a confirm gate, a cascade, a push, or a
;; :final sentence, which check-final holds honest), or a door out of
;; the landing state — and one thing exempts a door: the clock opened
;; it.

(defn- visible-costs
  "What the declaration itself shows a door doing beyond moving the
  row — the things a reverse would have to unpick, as words. Empty
  when it shows nothing."
  [r a]
  (cond-> []
    (:handler a) (conj "a handler")
    (:input a) (conj "an input")
    (get-in a [:safety :confirm]) (conj "a confirm gate")
    ;; :final (types/safety): the author's sentence for an ending
    ;; that is final on purpose — the world moved, something was
    ;; built on it, or it holds a second sentence — held honest by
    ;; checks/check-final, which refuses it beside a door out
    (get-in a [:safety :final]) (conj "a declared finality")
    ;; :owns is normalized to a VECTOR of edge maps (resource.clj's
    ;; aggregate sugar), each carrying its :on {owner-action child-action}
    (some (fn [edge] (and (map? edge) (contains? (:on edge) (:name a))))
          (:owns r))
    (conj "a cascade through :owns")
    (let [m (:mirror r)] (and m (or (:push-on-write m) (:create-push m))))
    (conj "a push to its source")))

(defn- clocks-door?
  "A door the clock opens — a leaf guard reading :now — is the world
  moving, not a person's snap judgment; nobody undoes the time."
  [a]
  (boolean (some #(some #{:now} (:reads %)) (leaf-guards a))))

(defn- leaves-state?
  "Is there a door out of `state` that lands somewhere else? A
  self-loop restates the row where it stands and frees nothing."
  [r state]
  (boolean (some (fn [b] (and (contains? (set (:from b)) state)
                              (not= (:to b) state)))
                 (machine/edges-seq r))))

(defn cheap-reverse
  "A one-way door whose cost the declaration cannot see, into a state
  no door leaves, is a checkbox wearing a tomb's name. Declared
  terminal is not a reason — it is the claim being questioned."
  [r]
  (into []
        (keep (fn [a]
                (let [to (:to a) aname (name (:name a))]
                  (when (and (some #(not= % to) (:from a))
                             (not (get-in a [:safety :reversible]))
                             (human-invokable? a)
                             (not (clocks-door? a))
                             (empty? (visible-costs r a))
                             (not (leaves-state? r to)))
                    (str "[cheap-reverse] action " aname " ends a row in "
                         (name to)
                         (when (contains? (set (:terminal r)) to) ", a declared tomb,")
                         " and nothing the declaration can see makes coming"
                         " back costly — no handler, no input, no cascade, no"
                         " push, no confirm gate — yet no door leads out of "
                         (name to) "; a tomb with no cost is a checkbox wearing"
                         " a tomb's name. Declare the honest reverse (an :undo"
                         " pair when " aname " leaves from one state, an"
                         " ordinary door when it leaves from several), or give"
                         " the door the handler that makes its cost visible")))))
        (machine/edges-seq r)))

;; ── the battery ─────────────────────────────────────────────────────

;; ── 7 · spelled by hand ─────────────────────────────────────────────

(def ^:private scalar-types #{"string" "integer" "number" "boolean"})

(defn- formable?
  "Can a generic form OFFER this projected property — a widget a person
  fills without spelling structure? A scalar, an enum, a const, a list
  of scalars, a nested map whose every field is itself formable, or a
  list of such maps. A map with no declared keys, a bare :any: no —
  the one widget left is a box that wants JSON. A sub-field carrying
  its own :spelled-by-hand sentence has answered for itself."
  [prop]
  (let [p (unwrap-maybe prop)
        t (:type p)]
    (boolean
     (and (map? p)
          (or (contains? p :enum)
              (contains? p :const)
              (contains? scalar-types t)
              (and (= "array" t)
                   (let [it (unwrap-maybe (:items p))]
                     (and (map? it)
                          (or (contains? it :enum)
                              ;; a list of refs is a list of scalars
                              ;; here and rows of PICKERS at the client
                              ;; (waymark-fp62.7.8): the projection
                              ;; carries the entry's x-ref onto the
                              ;; items, so there is no list of refs
                              ;; left that a form cannot seat, and no
                              ;; policy sentence is owed for one
                              (contains? scalar-types (:type it))
                              ;; a list of maps renders as rows
                              ;; (waymark-jtd7) when every item field is
                              ;; formable — the client's own rule,
                              ;; mirrored. An item field's OPTION RECIPE
                              ;; is no longer a reason to keep the box
                              ;; (waymark-fp62.7.9): a row is a sub-form,
                              ;; so the recipe's {of} hole answers from
                              ;; the row's own siblings (waymark-z8u4)
                              ;; and every row wears its own chips
                              (and (seq (:properties it))
                                   (every? (fn [[_ sp]]
                                             (or (get-in sp [:x-display :spelled-by-hand])
                                                 (formable? sp)))
                                           (:properties it)))))))
              (and (= "object" t)
                   (seq (:properties p))
                   (every? (fn [[_ sp]]
                             (or (get-in sp [:x-display :spelled-by-hand])
                                 (formable? sp)))
                           (:properties p))))))))

(defn spelled-by-hand
  "A field no form can offer except as a box that wants JSON — a map
  with no declared keys, a bare :any, a list of maps whose items have
  none — is a person being asked to spell structure. The renderer that
  once did this to a labelled nested map was a bug (waymark-au42); the fields this policy
  names are the ones the declaration itself left that way. The fix is
  the field's own: declare the keys as a nested :map, so every client
  renders a sub-form, or say why a person spells it — :x-display
  {:spelled-by-hand \"…\"} — and the box wears the sentence as its
  placeholder. The waiver is a sentence rather than a flag for the
  same reason :one-way is: a reason written down is a reason read."
  [r]
  (into []
        (keep (fn [door]
                (when (human-invokable? door)
                  (let [boxes (for [[k {:keys [properties]} prop]
                                    (demanding-entries r door)
                                    :when (and prop
                                               (nil? (get-in properties
                                                             [:x-display :spelled-by-hand]))
                                               (not (formable? prop)))]
                                k)]
                    (when (seq boxes)
                      (str "[spelled-by-hand] " (where-of door) " asks for "
                           (listing boxes) " in a shape no form can offer"
                           " except as a box that wants JSON — a map with no"
                           " declared keys, a bare :any, a list of maps whose"
                           " items have none;"
                           " declare the keys as a nested :map so every client"
                           " renders a sub-form, or say why a person spells it"
                           " in :x-display {:spelled-by-hand \"…\"} and the box"
                           " wears the sentence"))))))
        (doors r)))

;; ── 8 · remedies ────────────────────────────────────────────────────
;;
;; NOT IN `policies`, and that is deliberate. The other seven are
;; opinions about ONE declaration, printed under its kind. This one is
;; a fact about the whole assembly: whether a dead end is still owed
;; depends on the waiver list, which is one file for every kind at
;; once. `waymark10.check` reads the census over the registry and
;; prints these sentences under the census line, which is also where
;; the bead asks for them — one line per dead end, then the counts.
;; The prose lives here so every battery sentence is written in one
;; place and read in one voice.

(defn remedy-warning
  "The sentence for one dead end — a guard site {:kind :door :guard}
  the census found unwaived (waymark-fp62.2.1).

  `:remedies` carries the tokens — `:kind/action` — of the doors that
  change the verdict. `:open` carries the sentence that admits no door
  does. A guard with an `:explain` and neither leaves the caller told
  why and not told what to do, so a model tries the same door again,
  or guesses. Both spend fuel on law that was spoken late."
  [{:keys [kind door guard]}]
  (str "[remedies] guard " (name (or (:name guard) :guard)) " on " (name kind)
       (if (= :create door)
         "'s create door"
         (str "'s action " (name door)))
       " refuses with a sentence and no way out — \""
       (str/trim (str (:explain guard)))
       "\" — declare :remedies, the :kind/action tokens of the doors "
       "that change this verdict, or :open, the sentence that says no "
       "door does"))

(defn remedies
  "Every dead end this ONE declaration still owes, waivers applied.

  A warning HERE, and an error in `waymark10.check`, which counts
  every one of these: the debt older than the check is on the waiver
  list (`checks/waivers-resource`), which carries the guards that
  were dead ends on the day the check landed. Clear a waiver by
  giving its guard the remedy or the open sentence, not by editing
  the list — `waymark10.check` refuses a waiver that waives nothing."
  [r]
  (let [ws @checks/waivers]
    (into []
          (keep (fn [{:keys [guard] :as site}]
                  (when (and (checks/dead-end? guard)
                             (not (some #(checks/waives? % site) ws)))
                    (remedy-warning site))))
          (checks/guard-sites r))))

(def policies
  "The seven, in the beads' order — a vector so the report reads the
  same way twice and an eighth policy arrives visibly. `remedies`
  above is a census finding rather than a per-declaration opinion; it
  prints from the check CLI, beside its own counts."
  [#'effort-honesty #'display-prose #'composition-scaffolding
   #'gesture-duties #'card-completeness #'cheap-reverse #'spelled-by-hand])

(defn warnings
  "Every usability opinion this battery holds about one normalized
  declaration, in policy order. Opinions only: nothing here throws,
  and the check CLI's exit code does not read them."
  [r]
  (into [] (mapcat (fn [p] (p r))) policies))
