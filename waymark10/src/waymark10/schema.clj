(ns waymark10.schema
  "Schemas are data: the malli registry, the JSON-Schema projection,
  and the boundary transformers. One schema per surface, three
  consumers — validation, the published wire schema, and the
  fingerprint — all reading the same value.

  Waymark types:
    :waymark/date    — a LocalDate; ISO string on the wire
    :waymark/instant — a java.time.Instant; RFC 3339 string on the
                       wire (phase 8: prep_task.due_at demanded a
                       real point-in-time the clock can compare)
    :waymark/ref     — a cross-resource reference id; properties carry
                       {:kind … :label … :pick …} for the engine
    :waymark/vocab   — a vocabulary token; properties carry
                       {:open … :facet …}
    :decimal         — an exact BigDecimal (batch H: the capital
                       activity's money/percent amounts demanded it —
                       the E.lit(\"0.02\") lesson: never floats). The
                       storage projection, the checks, and the
                       collection grammar already spoke the :decimal
                       head; this registers the type they anticipated.
                       Properties honor {:min … :max …} exactly.
    :waymark/money   — a decimal amount and an ISO currency, one value
                       (docs/spec-ledger-money.md §2); the wire's
                       amount is a string, and a JSON number is
                       refused. {:currency …} admits that one only;
                       {:min … :max …} compare amounts. An amount
                       past its currency's minor unit is refused,
                       [money-unrounded], the rounded value named."
  (:require [clojure.string :as str]
            [clojure.walk]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as json-schema]
            [malli.registry :as mr]
            [malli.transform :as mt]
            [malli.util :as mu]
            [waymark10.money :as money])
  (:import (java.time Instant LocalDate OffsetDateTime)))

(set! *warn-on-reflection* true)

;; ── the registry ────────────────────────────────────────────────────

(def ^:private waymark-date
  (m/-simple-schema
   {:type :waymark/date
    :pred #(instance? LocalDate %)
    :type-properties
    {:error/message "must be an ISO date (YYYY-MM-DD)"
     :decode/wire (fn [x] (if (string? x)
                            (try (LocalDate/parse ^String x)
                                 (catch Exception _ x))
                            x))
     :encode/wire (fn [x] (if (instance? LocalDate x) (str x) x))
     ;; generation (data-only, no test.check dep here): recent past
     ;; dates, so clock-gated guards hold by default under the walker
     :gen/schema [:int {:min 10957 :max 20088}]   ; 2000-01-01 … 2024-12-31
     :gen/fmap (fn [d] (LocalDate/ofEpochDay (long d)))
     :json-schema {:type "string" :format "date"}}}))

(def ^:private waymark-instant
  (m/-simple-schema
   {:type :waymark/instant
    :pred #(instance? Instant %)
    :type-properties
    {:error/message "must be an RFC 3339 date-time"
     :decode/wire (fn [x]
                    (if (string? x)
                      (try (Instant/parse ^String x)
                           (catch Exception _
                             (try (.toInstant (OffsetDateTime/parse ^String x))
                                  (catch Exception _ x))))
                      x))
     :encode/wire (fn [x] (if (instance? Instant x) (str x) x))
     ;; generation mirrors :waymark/date — recent past, so clock-gated
     ;; facts ("overdue") land in their default truth under the walker
     :gen/schema [:int {:min 946684800 :max 1735689600}] ; 2000…2024, epoch s
     :gen/fmap (fn [s] (Instant/ofEpochSecond (long s)))
     :json-schema {:type "string" :format "date-time"}}}))

(def ^:private waymark-ref
  (m/-simple-schema
   {:type :waymark/ref
    :pred string?
    :type-properties
    {:error/message "must be a resource id"
     :gen/schema [:int {:min 0 :max 999}]
     :gen/fmap (fn [n] (str "ref-" n))
     :json-schema {:type "string" :format "waymark-ref"}}}))

(def ^:private waymark-vocab
  (m/-simple-schema
   {:type :waymark/vocab
    :pred string?
    :type-properties
    {:error/message "must be a vocabulary token"
     :json-schema {:type "string" :format "waymark-vocab"}}}))

(def ^:private waymark-decimal
  ;; exact decimals only — a JSON float decodes to BigDecimal (the
  ;; wire mapper already parses {:bigdecimals true}), an integer or
  ;; string coerces exactly, and validation never accepts a double
  (m/-simple-schema
   {:type :decimal
    :compile
    (fn [{:keys [min max gt lt]} _children _opts]
      {:pred (fn [x]
               (and (decimal? x)
                    (or (nil? min)
                        (>= (.compareTo ^java.math.BigDecimal x (bigdec min)) 0))
                    (or (nil? max)
                        (<= (.compareTo ^java.math.BigDecimal x (bigdec max)) 0))
                    ;; exclusive bounds (design §24): a ratio is > 0,
                    ;; not ≥ some arbitrary floor
                    (or (nil? gt)
                        (pos? (.compareTo ^java.math.BigDecimal x (bigdec gt))))
                    (or (nil? lt)
                        (neg? (.compareTo ^java.math.BigDecimal x (bigdec lt))))))
       :type-properties
       {:error/message "must be an exact decimal number"
        :decode/wire (fn [x]
                       (cond
                         (decimal? x) x
                         (number? x) (bigdec x)
                         (string? x) (try (bigdec x)
                                          (catch Exception _ x))
                         :else x))
        :encode/wire identity
        ;; generation mirrors the small-positive posture of the other
        ;; waymark types: amounts the walker writes validate everywhere
        ;; (an exclusive bound floors/ceils one whole step inside)
        :gen/schema [:int {:min (long (or min (some-> gt long inc) 0))
                           :max (long (or max (some-> lt long) 100))}]
        :gen/fmap (fn [n] (bigdec n))
        :json-schema (cond-> {:type "number" :format "decimal"}
                       min (assoc :minimum min)
                       max (assoc :maximum max)
                       gt (assoc :exclusiveMinimum gt)
                       lt (assoc :exclusiveMaximum lt))}})}))

(def ^:private waymark-money
  ;; one value, so `+` can refuse dollars to euros; a bare amount
  ;; string takes the field's declared currency, and a number amount
  ;; is left undecoded for the pred to refuse
  (m/-simple-schema
   {:type :waymark/money
    :compile
    (fn [{:keys [currency min max]} _children _opts]
      (let [lo (some-> min bigdec)
            hi (some-> max bigdec)
            shape (str "must be money: {\"amount\": \"18.00\", \"currency\": \""
                       (or currency "USD") "\"}, the amount a string"
                       (when currency (str ", in " currency)))]
        {:pred (fn [x]
                 (and (money/money? x)
                      (money/rounded? x)
                      (or (nil? currency) (= currency (:currency x)))
                      (or (nil? lo)
                          (>= (.compareTo ^java.math.BigDecimal (:amount x) lo) 0))
                      (or (nil? hi)
                          (<= (.compareTo ^java.math.BigDecimal (:amount x) hi) 0))))
         :type-properties
         {:error/fn (fn [{:keys [value]} _] (or (money/unrounded value) shape))
          :decode/wire (fn [x] (money/from-wire x currency))
          :encode/wire (fn [x] (if (money/money? x) (money/->wire x) x))
          :gen/schema [:int {:min (if lo
                                    (.longValue (.setScale ^java.math.BigDecimal lo 0
                                                           java.math.RoundingMode/CEILING))
                                    0)
                             :max (if hi
                                    (.longValue (.setScale ^java.math.BigDecimal hi 0
                                                           java.math.RoundingMode/FLOOR))
                                    100)}]
          :gen/fmap (fn [n] (money/->Money (bigdec n) (or currency "USD")))
          :json-schema
          {:type "object"
           :format "waymark-money"
           :required ["amount" "currency"]
           :additionalProperties false
           :properties
           {:amount {:type "string" :pattern "^-?[0-9]+(\\.[0-9]+)?$"}
            :currency (cond-> {:type "string" :pattern "^[A-Z]{3}$"}
                        currency (assoc :enum [currency]))}}}}))}))

(def registry
  (mr/composite-registry
   (m/default-schemas)
   (mu/schemas)
   {:waymark/date waymark-date
    :waymark/instant waymark-instant
    :waymark/ref waymark-ref
    :waymark/vocab waymark-vocab
    :waymark/money waymark-money
    :decimal waymark-decimal}))

(def options {:registry registry})

(def commit-sha
  "A commit sha, as every door that takes a head spells one (ticket
  9c8711ac): lower-case hex, 7 to 64 characters — a short sha up to a
  SHA-256 object name. One spelling, so a head is judged the same at
  every door, and the projection publishes it as `pattern`."
  [:re {:error/message "should be a commit sha: 7 to 64 lower-case hex characters"}
   "^[0-9a-f]{7,64}$"])

(defn schema
  "Compile a schema form against the waymark registry."
  [form]
  (m/schema form options))

;; ── validation ──────────────────────────────────────────────────────

(def wire-transformer
  "Decode wire JSON into schema types (ISO strings → LocalDate, …);
  encode back for the wire. Unknown keys pass through untouched —
  refusal, not silent stripping, is the input contract's job
  (closed-errors)."
  (mt/transformer {:name :wire}))

(defn decode
  "Decode a wire value (parsed JSON, keyword keys) against a schema
  form. Decode before validating: validation speaks schema types."
  [form value]
  (m/decode (schema form) value wire-transformer))

(defn encode [form value]
  (m/encode (schema form) value wire-transformer))

(defn validate [form value]
  (m/validate (schema form) value))

(def ^:private string-error
  "malli's own :string message, except that a string over its :max
  also says how long it WAS (ticket e527f233): \"should be at most 480
  characters; this one is 512\". A caller that reads the refusal then
  knows how much to cut, and the retry is right the first time."
  (let [default (get-in me/default-errors [:string :error/fn :en])]
    {:error/fn
     {:en (fn [{:keys [schema value negate] :as error} opts]
            (let [{:keys [max]} (m/properties schema)]
              (if (and (not negate) (string? value) (number? max)
                       (> (count value) max))
                (str "should be at most " max " characters; this one is "
                     (count value))
                (default error opts))))}}))

(def ^:private humane
  {:errors (assoc me/default-errors :string string-error)})

(defn errors
  "Humanized, field-keyed errors for the 422 surface; nil when valid.
  Validates DECODED values."
  [form value]
  (some-> (m/explain (schema form) value)
          (me/humanize humane)))

(defn closed-errors
  "The input contract: maps are closed — an undeclared key is a
  field-keyed refusal, never silently dropped. Validates DECODED
  values."
  [form value]
  (some-> (m/explain (mu/closed-schema (schema form) options) value)
          (me/humanize humane)))

(defn partial-closed-errors
  "The draft contract (phase 7): closed like an input, but nothing is
  required — a draft is allowed to be incomplete, never to smuggle
  unknown fields or broken values. Validates DECODED values."
  [form value]
  (some-> (m/explain (mu/optional-keys (mu/closed-schema (schema form) options)
                                       nil options)
                     value)
          (me/humanize humane)))

;; ── defaults (design §24) ───────────────────────────────────────────

(declare entry-map)

(defn apply-defaults
  "Fill ABSENT keys of a decoded map with the entries' declared
  :default values — an explicit null stays (the author said blank),
  and a present value is never touched. An entry that also declares
  :default-on-null true says null is not a blank it keeps: an
  explicit null fills with the default too. Recurses into vector-of-map
  items so an embedded item fills its own item defaults (a birthing
  sighting's quantity). Applied at the write doors (create + action
  input) BEFORE validation; stored documents leave the doors complete,
  so reads never default."
  [form value]
  (if-not (map? value)
    value
    (reduce-kv
     (fn [v k {:keys [properties schema]}]
       (let [s (if (and (vector? schema) (= :maybe (first schema)))
                 (second schema)
                 schema)
             item-form (when (and (vector? s) (= :vector (first s)))
                         (last s))
             v (if (and (contains? properties :default)
                        (or (not (contains? v k))
                            (and (:default-on-null properties)
                                 (nil? (get v k)))))
                 (assoc v k (:default properties))
                 v)]
         (if (and (vector? item-form)
                  (= :map (first item-form))
                  (vector? (get v k)))
           (assoc v k (mapv #(apply-defaults item-form %) (get v k)))
           v)))
     value
     (entry-map form))))

;; ── introspection (what the checks read) ────────────────────────────

(defn map-schema?
  [form]
  (= :map (m/type (schema form))))

(defn entry-keys
  "The declared keys of a :map schema, in declaration order."
  [form]
  (mapv key (m/entries (schema form) options)))

(defn entry-map
  "key → {:optional bool :properties … :schema <child form>} for a
  :map schema — the introspection surface the checks and the
  fingerprint read instead of Pydantic model fields."
  [form]
  (into {}
        (map (fn [[k props child]]
               [k {:optional (boolean (:optional props))
                   :properties (dissoc props :optional)
                   :schema (m/form child options)}]))
        (m/children (schema form) options)))

(defn map-form
  "The :map form a field's schema holds: the form itself, or the map arm
  of a :maybe or an :or (the published schema's oneOf); nil when the
  field is no map."
  [form]
  (when (vector? form)
    (case (first form)
      :map form
      (:maybe :or) (some map-form (filter vector? (rest form)))
      nil)))

(defn field-schema
  "The child schema form for one key of a :map schema, nil when the
  key is not declared. Unwraps :maybe."
  [form k]
  (when-some [entry (get (entry-map form) k)]
    (let [s (:schema entry)]
      (if (and (vector? s) (= :maybe (first s)))
        (second s)
        s))))

(defn mark-free-form
  "Apply `mark` to every free-form map in `value`, read off the schema
  `form`: a value whose schema is a :map-of, and every map under an
  :any. Their keys are data a person wrote, not field names, so the
  wire carries them as written; a declared :map's keys stay field
  names and are not marked."
  [form value mark]
  (letfn [(deep [v]
            (cond (map? v) (mark (update-vals v deep))
                  (vector? v) (mapv deep v)
                  :else v))
          (walk [s v]
            (let [s (m/deref-all s)
                  [c1 c2] (m/children s)]
              (case (m/type s)
                :maybe (walk c1 v)
                :map (if (map? v)
                       (reduce (fn [acc [k _ child]]
                                 (if (contains? acc k)
                                   (update acc k #(walk child %))
                                   acc))
                               v (m/children s))
                       v)
                :map-of (if (map? v) (mark (update-vals v #(walk c2 %))) v)
                (:vector :sequential) (if (vector? v) (mapv #(walk c1 %) v) v)
                :any (deep v)
                v)))]
    (walk (schema form) value)))

(defn secret-fields
  "The {:secret true} entries of a :map schema — the fields whose
  VALUES never leave the engine in any projection, scoped or not.
  :x-display {:hidden true} hides browser pixels and grant
  dispositions hide per-visibility; :secret is law without a
  visibility: the render/export/publish sites drop these fields
  always. Guards, handlers and the system door still read the full
  row — concealment is projection-time, never judgment-time."
  [form]
  (into #{}
        (keep (fn [[k {:keys [properties]}]]
                (when (:secret properties) k)))
        (entry-map form)))

(defn engine-written-fields
  "The {:engine-written true} entries of a :map schema — fields only
  the engine writes (a seed load, a pass, a birth hook). The create and
  edit doors drop them from every advertised input, and refuse an
  input that carries one from any principal but :system as
  schema-invalid, before any guard runs (ticket 9e0a105b). A schema
  mark rather than a guard: no free-text :open judgment to answer for."
  [form]
  (into #{}
        (keep (fn [[k {:keys [properties]}]]
                (when (:engine-written properties) k)))
        (entry-map form)))

(defn personal-fields
  "The entries a purge clears (docs/spec-documents.md §5), in
  declaration order: every one marked {:personal true}, and every
  :waymark/document entry whose own map does not say :personal false
  (§2 — a document is personal unless it says otherwise)."
  [form]
  (when form
    (let [em (entry-map form)]
      (filterv (fn [k]
                 (let [props (get-in em [k :properties])]
                   (if-some [doc (:waymark/document props)]
                     (:personal (if (map? doc) doc {}) true)
                     (true? (:personal props)))))
               (entry-keys form)))))

(defn document-ids
  "The attachment ids `data` holds in the personal document entries of
  a :map schema — the files a purge deletes or lets go of — each once,
  as strings."
  [form data]
  (let [em (when form (entry-map form))]
    (into []
          (comp (filter #(get-in em [% :properties :waymark/document]))
                (mapcat #(let [v (get data %)] (if (sequential? v) v [v])))
                (remove nil?)
                (map str)
                (distinct))
          (personal-fields form))))

(defn sealed-fields
  "The {:at-rest :encrypted} entries of a :map schema (ticket
  dbeb2f25): credentials that open something outside the engine, which
  the Postgres store seals on write and opens on read
  (waymark10.server.at-rest). Every one is :secret as well —
  resource/check-secret! refuses the mark alone."
  [form]
  (into #{}
        (keep (fn [[k {:keys [properties]}]]
                (when (= :encrypted (:at-rest properties)) k)))
        (entry-map form)))

(defn- listed-form?
  "Does this entry form put its leaf inside a list? `[:vector …]`, and
  the `[:maybe [:vector …]]` the optional spelling wraps it in."
  [form]
  (boolean
   (and (vector? form)
        (or (= :vector (first form))
            (and (= :maybe (first form)) (listed-form? (last form)))))))

(defn ref-fields
  "Every entry of a :map schema that NAMES A ROW OF ANOTHER KIND —
  `[{:field :kind :listed bool} …]` in declaration order, or an empty
  vector.

  A ref is an entry whose properties carry `:kind` (the same mark
  `ref-props` publishes as the picker's x-ref), so the door that
  resolves the id and the form that offers the picker read one
  spelling. `:listed` says the value is a LIST of ids rather than one:
  the framework's dangling-ref wall resolves each item and names the
  position of the first that stands for nothing (waymark-fp62.4.1,
  R-4)."
  [form]
  (into []
        (keep (fn [[k {:keys [properties schema]}]]
                (when (:kind properties)
                  (cond-> {:field k
                           :kind (:kind properties)
                           :listed (listed-form? schema)}
                    ;; a value with this prefix is a token, not a row id:
                    ;; the dangling-ref wall lets it pass unread
                    (:ref-also-prefix properties) (assoc :also-prefix (:ref-also-prefix properties))
                    ;; a remote ref nobody could read refuses, or warns
                    ;; with :warn (docs/spec-peering.md R-14.16)
                    (:ref-on-unknown properties) (assoc :on-unknown (:ref-on-unknown properties))
                    ;; who may be named (spec-teams §3): waymark10.qualifies
                    (:role properties) (assoc :role (:role properties))
                    (contains? properties :in-team) (assoc :in-team (:in-team properties))))))
        (entry-map form)))

(defn- held-map-form
  "`[map-form each?]` for an entry form that holds a map of its own: the
  `[:map …]` itself, the one under `:maybe`, or the item of a `:vector`
  (`each?` true). nil for every other form."
  [form]
  (when (vector? form)
    (case (first form)
      :map [form false]
      :maybe (held-map-form (last form))
      :vector (let [item (last form)]
                (when (and (vector? item) (= :map (first item)))
                  [item true]))
      nil)))

(defn nested-ref-fields
  "The refs `ref-fields` does not reach: every `:kind` entry BELOW the
  top level of a :map schema, inside a nested map or a list's item map,
  however deep — the shape of a part a door takes whole (a plan's
  `days`, each item carrying `meal_id`).

  Each is a `ref-fields` entry plus `:path`, the steps down to the map
  that holds the field — `[{:key :days :each true}]`, `:each` saying the
  step enters a list and reaches every item — and `:optional`, whether
  that map may leave the field out. The dangling-ref wall walks the path
  and its sentence names it, with the position (`days[1].meal_id`).
  `ref-fields` keeps its top-level answer, because the picker, the
  filter and the cell read a field of the row itself."
  [form]
  (letfn [(below [path form]
            (let [em (entry-map form)]
              (mapcat
               (fn [k]
                 (when-some [[sub each] (held-map-form (:schema (get em k)))]
                   (let [path' (conj path {:key k :each each})
                         sub-em (entry-map sub)]
                     (concat
                      (map (fn [r]
                             (assoc r
                                    :optional (boolean
                                               (:optional (get sub-em (:field r))))
                                    :path path'))
                           (ref-fields sub))
                      (below path' sub)))))
               (entry-keys form))))]
    (vec (below [] form))))

(defn conceal
  "A published JSON Schema minus the named fields — absent from
  properties and required alike, so a reader can neither see the
  entry nor infer it from the required list. The publication sites
  (/api/schemas/{kind}, the openapi/collection create bodies) pass
  the row schema's secret set; an empty set is the identity."
  [js fields]
  (if (empty? fields)
    js
    (let [names (into #{} (map name) fields)]
      (-> js
          (update :properties #(apply dissoc % fields))
          (update :required
                  (fn [r]
                    (some->> r
                             (filterv #(not (contains? names (name %)))))))))))

;; ── filter values (one home, two readers) ───────────────────────────
;; A filter value crosses the wire as text and casts server-side, so
;; "does this string decode into that field's type" is a question the
;; REQUEST asks (waymark10.server.collections' query grammar) and the
;; DECLARATION gate asks (waymark10.checks' :default-filters battery,
;; which must refuse a default the door would reject). Both readings
;; live here so the two answers can never drift apart.

(defn leaf-head
  "The leaf type of a schema form, :maybe/:vector layers and property
  maps unwrapped: [:vector [:waymark/vocab {:open true}]] →
  :waymark/vocab."
  [s]
  (cond
    (keyword? s) s
    (vector? s) (if (#{:maybe :vector} (first s))
                  (leaf-head (last s))
                  (first s))
    :else nil))

(defn- instant-problem [^String raw]
  (when-not (or (try (OffsetDateTime/parse raw) true (catch Exception _ false))
                (try (Instant/parse raw) true (catch Exception _ false)))
    "must be an RFC 3339 date-time"))

(defn filter-value-problem
  "Decode-check one filter value against a field's schema head → nil
  when fine, else the per-field error sentence. Values cross to
  storage as strings and cast server-side, so this refuses only what
  the cast would choke on — a text field takes any text.
  head :waymark/instant is also the answer for the strict temporal
  bounds (_after/_before) over a non-date field."
  [head ^String raw]
  (case head
    :waymark/date (when-not (try (LocalDate/parse raw) true
                                 (catch Exception _ false))
                    "must be an ISO date (YYYY-MM-DD)")
    :waymark/instant (instant-problem raw)
    :int (when (nil? (parse-long raw)) "must be an integer")
    (:double :decimal) (when (nil? (parse-double raw)) "must be a number")
    :boolean (when-not (contains? #{"true" "false"} raw)
               "must be true or false")
    nil))

;; ── the JSON-Schema projection ──────────────────────────────────────

(defn ref-props
  "The x-ref advertisement of one schema entry's properties — the
  target kind and the picker's own hints — or nil when the entry
  names no target. Public because two surfaces publish it from one
  spelling: the JSON-Schema projection below (the field's own
  entry) and the collection query schema (the filter param that
  filters BY that field), so a ref filters through the same labeled
  picker the form offers."
  [props]
  (when (:kind props)
    (into {} (filter (comp some? val))
          (-> (select-keys props [:kind :label :carry :pick :predecessor :role])
              ;; a set of roles crosses as a sorted list
              (update :role #(if (set? %) (vec (sort %)) %))
              ;; who may be named (spec-teams §3), advertised: the
              ;; expression as it is written, the write is the law
              (cond-> (contains? props :in-team)
                (assoc :in_team (let [t (:in-team props)] (if (string? t) t (pr-str t)))))
              ;; :pick crosses the wire as the picker's literal
              ;; query params — keyword values land as their names
              (update :pick
                      (fn [p]
                        (when p
                          (into {}
                                (map (fn [[f v]]
                                       [f (if (coll? v)
                                            (mapv #(if (keyword? %) (name %) %) v)
                                            (if (keyword? v) (name v) v))]))
                                p))))))))

;; ── runtime vocabularies (waymark-8sg) ──────────────────────────────
;; An :enum publishes a vocabulary the DECLARATION knows. Some fields
;; are judged against a vocabulary only the running ENGINE knows — the
;; kinds it serves, one kind's data fields, its actions, its views. The
;; guard for such a field escapes the closure rule with :open ("the
;; legal tokens are the registry's, one GET away") and every client
;; then draws a blank rectangle where a picker belongs. `:x-options`
;; ends that: the declaration says out loud WHERE the options come
;; from, and the published schema carries a fetch recipe any client can
;; follow — the browser form and an MCP agent alike.
;;
;; It is ADVERTISEMENT, never law. The guard stays the enforcement,
;; unchanged and unmoved in the fingerprint; the annotation only stops
;; the engine from hiding what it already knows. So a widget built from
;; it offers and never cages: a token the source cannot list (a slot's
;; "sv-<id>", minted per row) must stay typeable, and the refusal that
;; names it is the same refusal as before.

(def option-sources
  "The closed set of places a runtime vocabulary comes from, and the
  ONE-hop recipe each becomes on the wire.

  Every source answers out of a document the engine already serves and
  every client already holds: the discovery root
  (`/api/.well-known/waymark`, cached by the browser client, and the
  `waymark_discover` tool's whole answer) or one kind's published
  schema (`/api/schemas/{kind}`, which is `waymark_schema`'s answer).
  No new route was minted for this, on purpose — a picker that costs a
  second endpoint is a picker somebody turns off.

  One source answers out of a ROW instead (waymark-z8u4, :places):
  the places a row offers a passage — a film's chapters, a show's
  episodes, a book's sections — are the row's own, so the recipe's
  href is the sibling's value itself, an ADDRESS, with the row
  document `/-/places` behind it (router/places-doc serves it for
  every plural; the application's `:services :places` hook fills it,
  and a kind nobody wired answers []). The hole stands at the head of
  the href and a client fills an address unescaped — it IS the path.

  :href and each :at segment may carry `{of}`, replaced at PROJECTION
  time by the name of the sibling field that names the target kind
  (`{target}`), and at FETCH time by that field's current value. :at
  walks the fetched document; an array's elements are the tokens, an
  object's keys are."
  {:kinds   {:href "/api/.well-known/waymark"
             :at ["kinds"]
             :note "every kind name this engine serves"}
   :fields  {:href "/api/schemas/{of}"
             :at ["properties"]
             :needs-of true
             :note "the data field names of the kind named in {of}"}
   :actions {:href "/api/.well-known/waymark"
             :at ["resources" "{of}" "actions"]
             :needs-of true
             :note "the action names of the kind named in {of}"}
   :views   {:href "/api/.well-known/waymark"
             :at ["resources" "{of}" "views"]
             :needs-of true
             :note "the view names the kind named in {of} declares"}
   :filters {:href "/api/.well-known/waymark"
             :at ["resources" "{of}" "filters"]
             :needs-of true
             :note "the field names a filter over the kind named in {of} may name"}
   ;; docs/spec-teams.md §6: the entry fields the kind's :scope-default
   ;; fills, each key's value the default an ask is offered
   :scope-default {:href "/api/.well-known/waymark"
                   :at ["resources" "{of}" "scope_default"]
                   :needs-of true
                   :note "the scope entry the kind named in {of} offers an ask by default, and a member's bare grant entry is minted with"}
   :places  {:href "{of}/-/places"
             :at ["places"]
             :needs-of true
             :note "the places inside the row named in {of} — its chapters, episodes or sections, spelled the way this field reads a place"}})

(defn option-props
  "The x-options advertisement of one schema entry's properties, or nil
  when the entry declares none (or names a source this engine has no
  recipe for — checks/check-options refuses that at declaration time,
  so nil here is the un-annotated case).

  The declaration spelling is small on purpose:

      {:from :fields :of :target :each true}

  :from  which source (a key of `option-sources`)
  :of    the sibling field naming the target kind, when the source is
         relative to one
  :each  the field is a LIST and every item comes from the vocabulary
  :composes  the field's value is BUILT from the tokens rather than
         equal to one — `:query` is a `field=value&…` filter string,
         whose vocabulary is the legal names on the left of each `=`.

  Public for the same reason `ref-props` is: the JSON-Schema
  projection below and the check that validates the spelling read one
  encoding, so the picker a client draws and the spelling an author
  writes can never drift apart."
  [props]
  (when-some [{:keys [from of each composes]} (:x-options props)]
    (when-some [src (get option-sources from)]
      ;; two substitutions, because the recipe and the sentence want
      ;; different things from {of}: the RECIPE keeps a hole, renamed
      ;; to the sibling the client fills it from ({of} → {target}), so
      ;; a client resolves it against the form in front of the person;
      ;; the NOTE is prose a human reads and wears the bare name
      (let [tmpl (fn [s] (if of
                           (str/replace (str s) "{of}" (str "{" (name of) "}"))
                           (str s)))
            prose (fn [s] (if of
                            (str/replace (str s) "{of}" (name of))
                            (str s)))]
        (cond-> {:from (name from)
                 :href (tmpl (:href src))
                 :at (mapv tmpl (:at src))
                 :note (prose (:note src))}
          of       (assoc :of (name of))
          each     (assoc :each true)
          composes (assoc :composes (name composes)))))))

(defn- entry-x-props
  "Waymark declaration properties ride the JSON Schema as x-* keys —
  presentation and engine hints the generic client reads and agents
  ignore. Encoded as :json-schema/* properties, malli's sanctioned
  merge point."
  [props]
  (cond-> {}
    ;; the runtime vocabulary (waymark-8sg): where this field's legal
    ;; tokens are enumerable from, as a recipe a client can follow
    (option-props props)
    (assoc :json-schema/x-options (option-props props))
    (:x-display props)
    (assoc :json-schema/x-display (:x-display props))
    ;; a prose field holds markdown, said once here for every kind: the
    ;; standard keyword a client renders by, the value itself stored
    ;; and served untouched (maxLength still counts its raw characters)
    (= "prose" (some-> props :x-display :widget name))
    (assoc :json-schema/contentMediaType "text/markdown")
    (:kind props)
    (assoc :json-schema/x-ref (ref-props props))
    ;; the forms whose target the VALUE names (8ca09ba7): a principal,
    ;; a typed `<kind>:<id>` address, a kind read off a sibling field
    (and (:x-ref props) (not (:kind props)))
    (assoc :json-schema/x-ref
           (cond-> (:x-ref props)
             (:kind-from (:x-ref props)) (update :kind-from name)))
    ;; a document field's media types and complete count (spec-documents
    ;; §2): the picker filters by :accept, the upload sets its type —
    ;; seen before the write, not learnt from its refusal. :personal is
    ;; the engine's, not the form's, and stays off the wire
    (:waymark/document props)
    (assoc :json-schema/x-document
           (let [doc (:waymark/document props)
                 doc (if (map? doc) doc {})]
             (cond-> {:min (:min doc 1)}
               (:accept doc) (assoc :accept (vec (:accept doc))))))
    (contains? props :open)
    (assoc :json-schema/x-vocab
           (into {} (filter (comp some? val))
                 (select-keys props [:open :facet :placeholder])))
    ;; the declared default rides as the standard JSON-Schema keyword —
    ;; the form prefills it, the engine applies it to absent keys
    (contains? props :default)
    (assoc :json-schema/default (:default props))
    ;; :examples is scaffolding, not law (waymark-0ee's composition
    ;; policy): a standard JSON-Schema keyword, so an agent reading
    ;; the MCP tool schema and the generic form's placeholder read the
    ;; one spelling. Unlike :default nothing is ever APPLIED from it —
    ;; an example is a starting point offered, never a value assumed
    (contains? props :examples)
    (assoc :json-schema/examples (:examples props))))

(defn- carry-ref-to-items
  "One projected property with its x-ref carried down onto the ITEMS of
  a list (waymark-fp62.7.8).

  `:kind` sits on the ENTRY, so a `[:vector :waymark/ref]` field
  published its picker at the array level — and a client reading it
  there draws ONE picker for the whole list. The seat's `held_for`
  opened as a single model chooser that could not seat its own
  prefill: the seed is a list of ids and no option equals a list. A
  list of refs is one picker PER ITEM, so the advertisement belongs on
  the items, where the thing one widget edits lives.

  The array level KEEPS it: a collection's filter param filters BY
  this field and reads the entry's own declaration there
  (server/collections query-input-schema), and a cell renderer asks
  the same question of the field. Carrying down adds a reading; it
  removes none.

  A `[:maybe [:vector …]]` lands as the `X | null` oneOf, so the carry
  walks that too — the array branch is the one that holds items."
  [prop xref]
  (cond
    (not (map? prop)) prop

    ;; `items` IS the list — a projection that spells its nullability
    ;; as a type array rather than a oneOf is a list all the same
    (map? (:items prop))
    (update prop :items #(merge {:x-ref xref} %))

    (or (:oneOf prop) (:anyOf prop))
    (let [k (if (:oneOf prop) :oneOf :anyOf)]
      (update prop k (fn [alts] (mapv #(carry-ref-to-items % xref) alts))))

    :else prop))

(defn- ref-items
  "The projection with every x-ref carried down onto the items of the
  list it annotates. One pass over the finished document, because the
  shape it answers — array, or an array inside a `X | null` — is a
  question about the PROJECTION, not about the declaration."
  [js]
  (clojure.walk/postwalk
   (fn [x] (if (and (map? x) (map? (:x-ref x))) (carry-ref-to-items x (:x-ref x)) x))
   js))

(defn- annotate
  "Walk a schema form, promoting waymark entry properties to
  :json-schema/x-* so they surface in the projection."
  [form]
  (if-not (vector? form)
    form
    (let [[t & more] form
          [props children] (if (map? (first more))
                             [(first more) (rest more)]
                             [nil more])]
      (if (= :map t)
        (into (cond-> [t] props (conj props))
              (map (fn [entry]
                     (if (vector? entry)
                       (let [[k & emore] entry
                             [eprops [child]] (if (map? (first emore))
                                                [(first emore) (rest emore)]
                                                [{} emore])
                             eprops (merge eprops (entry-x-props eprops))]
                         (if (seq eprops)
                           [k eprops (annotate child)]
                           [k (annotate child)]))
                       entry)))
              children)
        (into (cond-> [t] props (conj props))
              (map annotate)
              children)))))

(defn- inline-definitions
  "Registry-named leaf types come back as $ref + definitions; the
  published schema inlines them (spec: small schemas inline)."
  [js]
  (let [defs (:definitions js)]
    (if (empty? defs)
      js
      (clojure.walk/postwalk
       (fn [x]
         (if-some [r (and (map? x) (:$ref x))]
           (let [n (str/replace-first (str r) "#/definitions/" "")]
             (if-some [d (or (get defs n) (get defs (keyword n)))]
               (merge d (dissoc x :$ref))
               x))
           x))
       (dissoc js :definitions)))))

(defn- patterns-as-strings
  "A malli `:re` projects its regex as `pattern`. Declared as a literal
  (#\"…\") that is a java Pattern, which JSON has no spelling for; the
  published pattern is its source, however it was declared (ticket
  9c8711ac)."
  [js]
  (clojure.walk/postwalk
   (fn [x]
     (if (and (map? x) (instance? java.util.regex.Pattern (:pattern x)))
       (update x :pattern str)
       x))
   js))

(defn json-schema
  "The published JSON Schema of a schema form. Waymark types carry
  their formats inline; declaration properties surface as x-* keys."
  [form]
  (-> (annotate form)
      (m/schema options)
      (json-schema/transform options)
      inline-definitions
      patterns-as-strings
      ref-items))

(defn with-computed
  "The published schema with a kind's :computed fields beside the
  stored ones: each field's own JSON Schema marked `readOnly: true`
  and never required — the server computes it at read time, so no
  body names it and it is no create or action input."
  [js computed]
  (reduce (fn [js [f {:keys [x-display] s :schema}]]
            (assoc-in js [:properties f]
                      (-> (json-schema [:map [f (cond-> {:optional true}
                                                  x-display (assoc :x-display x-display))
                                              s]])
                          (get-in [:properties f])
                          (assoc :readOnly true))))
          js computed))
