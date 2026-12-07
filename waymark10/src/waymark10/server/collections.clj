(ns waymark10.server.collections
  "The collection surface (phase 7): GET /api/{plural} filtered by the
  declared :filterable grammar — field= (:eq), field=a,b (:in comma
  list), field_ne= (:ne, comma list negates as NOT IN), field_gte=/
  field_lte= (:range), field_after=/field_before= (:after/:before,
  strict bounds), field_set=true|false (:set, presence), field_contains=
  (:contains, case-insensitive substring), field_has= (:has, every
  whitespace-split word a case-insensitive substring, in any order —
  one :contains cond per word), state= always, id= always
  (one row's id, or a comma list of ids; ticket ba123a99),
  updated_after= always (an RFC 3339 time: the rows with a transition
  logged after it, read off the transition log — R-14.9 of
  docs/spec-peering.md; a kind that declares a param of that name keeps
  its own; the grant's sight applies as to every filter), vocab-array
  membership via JSONB containment — ordered by
  the declared :sortable fields over their promoted columns, paged
  1-based (size cap 100, default 25). The envelope carries the items
  as envelope-minus-data summaries, the REAL filtered total, the
  create/query/bulk affordances (the query input schema is generated
  from the filterable/sortable declarations, with x-facets counts on
  :faceted fields and x-ref on ref fields — a filter by reference is
  a pick from the target's rows, not an id typed from memory), and
  next/prev links (omitted at the edges).

  fields=a,b (waymark-pywy.2) is the caller's own projection: each
  item's \"fields\" becomes exactly the named fields, picked out of
  the envelope's ALREADY projected data — after the grant's field
  modes, the secret disposition and the hashed tokens have done their
  work in render/envelope — so what a caller names can only narrow
  what the grant shows, never widen it (the subset law holds by
  construction, not by a second check). The vocabulary a name is
  judged against is the published schema view's own properties
  (grants/project-json-schema, what /api/schemas/{kind} serves this
  caller): a never-declared, a grant-redacted and a secret field draw
  ONE 400 naming that vocabulary, so a probe learns nothing. The pick
  rides the self/next/prev hrefs (the page a person copies is the
  view they saw) and stays off the worksheet href, whose grammar does
  not carry it. rows=none stubs stay field-free either way.

  Recorded choices and punts:
  - unknown or malformed query parameters are one 422 naming every
    bad parameter (waymark9 parse_query).
  - filter enforcement runs the phase-6 cond grammar (data->> + cast),
    not the generated columns — same semantics, one grammar; only
    sort leans on the promoted columns. GIN indexes for vocab arrays
    are unbuilt (named punt): containment filters scan.
  - facet counts are best-effort and read in their own transaction
    (a failed facet query must not poison the page's transaction):
    an error drops the counts with a *err* warning, never the page.
  - x-facets counts splice into the wired query schema AFTER the
    kebab→snake boundary, so a hyphenated vocab token survives as a
    count key.
  - the create entry advertises the raw create schema — create-guard
    acceptance folding (waymark9 §10) is unported here.
  - waymark9's rows=none, depth= and the recomputing un-advertising
    have no v10 counterpart yet — deferred with their machinery."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [waymark10.checks.views :as views]
            [waymark10.confirm :as confirm]
            [waymark10.machine :as machine]
            [waymark10.saved-view :as sv]
            [waymark10.schema :as schema]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.problems :as p]
            [waymark10.server.read-rule :as read-rule]
            [waymark10.server.render :as render]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.time Duration Instant)
           (java.time.format DateTimeParseException)))

(set! *warn-on-reflection* true)

(def page-size-default 25)
(def page-size-max 100)

;; ── field typing ────────────────────────────────────────────────────

(defn- field-info [rdef f]
  (let [s (schema/field-schema (:schema rdef) f)]
    {:head (schema/leaf-head s)
     :array? (boolean (and (vector? s) (= :vector (first s))))}))

(defn- cast-of [head]
  (case head
    :waymark/date "date"
    :waymark/instant "timestamptz"
    :int "bigint"
    :boolean "boolean"
    (:double :decimal) "numeric"
    "text"))

(defn- absent-text
  "The kind's :absent-as value for f as the wire spells it, or nil."
  [rdef f]
  (when-some [v (get (:absent-as rdef) f)]
    (if (keyword? v) (name v) (str v))))

;; ── the filter grammar ──────────────────────────────────────────────

(defn grammar
  "param name → {:field :mode :in? :array? :head (:states)} for one
  declared kind. state= always filters, enum-checked against the
  machine. id= always filters too, on the row's own id, unless the
  kind declares a filterable field of that name, which keeps the
  param; everything else comes from :filterable."
  [rdef]
  (let [entries
        (into {}
              (mapcat
               (fn [[f ops]]
                 (when-not (= :state f)
                   (let [{:keys [head array?]} (field-info rdef f)
                         fname (name f)
                         absent (absent-text rdef f)
                         e (cond-> {:field f :head head :array? array?}
                             (some? absent) (assoc :absent-as absent))]
                     (concat
                      (when (or (:eq ops) (:in ops) array?)
                        [[fname (assoc e :mode :eq
                                       :in? (boolean (or (:in ops) array?)))]])
                      (when (:ne ops)
                        [[(str fname "_ne") (assoc e :mode :ne :in? true)]])
                      (when (:range ops)
                        [[(str fname "_gte") (assoc e :mode :gte)]
                         [(str fname "_lte") (assoc e :mode :lte)]])
                      (when (:after ops)
                        [[(str fname "_after") (assoc e :mode :after)]])
                      (when (:before ops)
                        [[(str fname "_before") (assoc e :mode :before)]])
                      (when (:set ops)
                        [[(str fname "_set") (assoc e :mode :set)]])
                      (when (:contains ops)
                        [[(str fname "_contains")
                          (assoc e :mode :contains)]])
                      (when (:has ops)
                        [[(str fname "_has")
                          (assoc e :mode :has)]]))))))
              (:filterable rdef))]
    (cond-> (assoc entries "state" {:field :state :state? true :mode :eq :in? true
                                    :states (into #{} (map name) (:states rdef))})
      (not (contains? entries "id"))
      (assoc "id" {:field :id :id? true :mode :eq :in? true}))))

(defn- cond-of
  "One validated param → one storage cond (the phase-6 grammar,
  widened with :in-any for vocab arrays)."
  [e values]
  (let [f (:field e)
        multi? (< 1 (count values))
        v (first values)]
    (cond
      (:state? e) (if multi?
                    {:target :state :op :in :values values}
                    {:target :state :op := :value v})
      ;; the row's own id: the cond an id-scoped grant already adds
      (:id? e) (if multi?
                 {:target :id :op :in :values values}
                 {:target :id :op := :value v})
      (and (:array? e) (= :eq (:mode e)))
      {:target :data :field f :op :in-any :values values}
      :else
      (let [cast (cast-of (:head e))
            base {:target :data :field f :cast cast}
            ;; :absent-as — a row that stores nothing filters as the
            ;; declared value: the cond carries :absent? when an absent
            ;; row belongs in the answer, and each store reads that mark
            absent (:absent-as e)
            named? (and (some? absent)
                        (boolean (some #(= absent (str %)) values)))]
        (case (:mode e)
          :eq (cond-> (if multi?
                        (assoc base :op :in :values values)
                        (assoc base :op := :value v))
                named? (assoc :absent? true))
          :ne (cond-> (if multi?
                        (assoc base :op :not-in :values values)
                        (assoc base :op :not= :value v))
                (and (some? absent) (not named?)) (assoc :absent? true))
          :gte (assoc base :op :>= :value v)
          :lte (assoc base :op :<= :value v)
          :after (assoc base :op :> :value v
                        :cast (if (= "date" cast) "date" "timestamptz"))
          :before (assoc base :op :< :value v
                         :cast (if (= "date" cast) "date" "timestamptz"))
          ;; presence and substring read the raw text, never the cast
          :set (assoc base :op :set? :value (= "true" v) :cast "text")
          :contains (assoc base :op :contains :value v :cast "text"))))))

(defn- conds-of
  "One validated param → its storage conds: :has is one :contains cond
  per word of its value (all must hold, ticket 377b0598), any other
  mode the one cond-of answers."
  [e values]
  (if (= :has (:mode e))
    (mapv #(cond-of (assoc e :mode :contains) [%])
          (str/split (str/trim (first values)) #"\s+"))
    [(cond-of e values)]))

(defn default-filter-params
  "The declared :default-filters as wire params — {param value} for
  every default whose FIELD the caller named no filter on. Explicit
  beats default always: what suppresses the substitution is the
  caller MENTIONING the field, not the value they gave it, so
  ?state= (empty) clears the default instead of re-substituting it,
  and a filter on another field leaves it standing. g is the kind's
  grammar, which is what maps a param name (state, party_gte) back to
  the field it filters."
  [rdef g params]
  (let [named (into #{} (keep (fn [[pname _]] (:field (get g pname)))) params)]
    (into {}
          (keep (fn [[f v]] (when-not (contains? named f) [(name f) (str v)])))
          (:default-filters rdef))))

(defn sort-terms
  "One sort spelling — a, -a,b or a vector of those — → the keys it
  names, in order: [{:field kw :desc bool} …]. A declared :sortable
  :default and the sort= param read through this one door."
  [spec]
  (into []
        (comp (mapcat #(str/split % #","))
              (map str/trim)
              (remove str/blank?)
              (map (fn [t]
                     (let [desc? (str/starts-with? t "-")]
                       {:field (keyword (if desc? (subs t 1) t)) :desc desc?}))))
        (if (string? spec) [spec] spec)))

(defn- sort-of
  "Sort keys → the :sort shape: the first key as {:field :desc}, any
  later ones under :then, so a one-field reader keeps reading one map."
  [terms]
  (when-some [[t & more] (seq terms)]
    (cond-> t (seq more) (assoc :then (vec more)))))

(defn- relative-instant
  "A negative ISO-8601 duration (-PT72H, -P3D) on an instant field's
  _after/_before/_gte/_lte param → the instant that long before now,
  which validation and the cond then read as any absolute bound; every
  other value unchanged. A stored query (a judgment's queue) can so say
  `ended_at_after=-PT72H` and mean the last three days on every read."
  [e ^String v]
  (if (and (= :waymark/instant (:head e))
           (#{:after :before :gte :lte} (:mode e))
           (str/starts-with? v "-P"))
    (try (str (.minus (Instant/now) (Duration/parse (subs v 1))))
         ;; not a duration after all: validation names the bad value
         (catch DateTimeParseException _ v))
    v))

(defn parse-query
  "Query params ({string string}) → {:conds […] :sort {:field :desc :then}
  :page {:size :number} :filters sorted-map :applied sorted-map}, or
  one 422 problem naming every unknown/malformed parameter.

  A declared :default-filters value lands as if the caller had sent
  it — in the conds, in :filters (so the envelope's summary echoes it)
  and in :applied (so the self href a person copies is the view they
  saw); the conds it contributes carry :default? true, the one mark
  that separates the kind's own choice from the client's. Opts
  {:defaults? false} turns that off for the two callers that parse a
  query without serving a view: the embedded-collection splice (whose
  href is the parent's, and cannot carry a default the parent never
  advertised — the spec's named punt) and the pilot population
  grammar (where one param must compile to exactly one cond).

  An explicitly empty value on a filter param (?state=) filters
  nothing rather than answering 422 — it is how a client says 'this
  field, deliberately unfiltered', which is the only way to clear a
  default. A blank sort= is still a 422: sort hides no rows, so there
  is nothing to clear.

  sort= (and :sortable :default) may name several keys, comma
  separated (a vector for the default): rows order by the first, then
  by the next among its ties, and id breaks the last tie. :then
  carries the keys after the first."
  ([rdef params] (parse-query rdef params nil))
  ([rdef params {:keys [defaults?] :or {defaults? true}}]
   (let [g (grammar rdef)
         sortable (mapv name (get-in rdef [:sortable :fields]))
         default-sort (get-in rdef [:sortable :default])
         defaults (if defaults? (default-filter-params rdef g params) {})
         params (merge params defaults)
         acc
         (reduce-kv
          (fn [acc pname raw]
            (cond
              (= "sort" pname)
              (let [terms (sort-terms raw)
                    bad (into [] (comp (map (comp name :field))
                                       (remove (set sortable)))
                              terms)
                    one-of (vec (mapcat (fn [f] [f (str "-" f)]) sortable))]
                (if (and (seq terms) (empty? bad))
                  (assoc acc :sort (sort-of terms))
                  (update acc :errors assoc pname
                          [(cond
                             (empty? sortable)
                             "this kind declares no sortable fields"
                             (< 1 (count terms))
                             (str (str/join ", " bad) " cannot sort; each key "
                                  "must be one of " one-of)
                             :else (str "must be one of " one-of))])))

              (= "page[size]" pname)
              (let [n (parse-long raw)]
                (if (and n (<= 1 n page-size-max))
                  (assoc-in acc [:page :size] n)
                  (update acc :errors assoc pname
                          [(str "must be an integer 1.." page-size-max)])))

              (= "page[number]" pname)
              (let [n (parse-long raw)]
                (if (and n (<= 1 n))
                  (assoc-in acc [:page :number] n)
                  (update acc :errors assoc pname ["must be a positive integer"])))

              ;; built in on every kind (R-14.9 of docs/spec-peering.md):
              ;; the rows with a transition after the time, read off the
              ;; log by the store. :target :id, so the grant's oracle
              ;; judges no field for it — it narrows a read the caller
              ;; already has
              (and (= "updated_after" pname) (not (contains? g pname)))
              (cond
                (str/blank? raw) acc

                (schema/filter-value-problem :waymark/instant raw)
                (update acc :errors assoc pname
                        [(schema/filter-value-problem :waymark/instant raw)])

                :else (-> acc
                          (update :conds conj {:target :id :op :changed-after
                                               :kind (:kind rdef) :value raw})
                          (update :filters assoc pname raw)))

              :else
              (if-some [e (get g pname)]
                (if (str/blank? raw)
                  acc                  ; the explicit clear: no cond, no echo
                  (let [values (if (and (:in? e) (str/includes? raw ","))
                                 (into [] (comp (map str/trim) (remove str/blank?))
                                       (str/split raw #","))
                                 [raw])
                        values (mapv #(relative-instant e %) values)
                        errs (into []
                                   (comp
                                    (keep (fn [v]
                                            (cond
                                              (:state? e)
                                              (when-not (contains? (:states e) v)
                                                (str (pr-str v) " is not a state; one of "
                                                     (vec (sort (:states e)))))
                                              ;; an id is text: one no row
                                              ;; carries matches nothing
                                              (:id? e) nil
                                              (= :set (:mode e))
                                              (when-not (contains? #{"true" "false"} v)
                                                "must be true or false")
                                              ;; substring search takes any text,
                                              ;; whatever the field's own type
                                              (#{:contains :has} (:mode e)) nil
                                              (and (#{:after :before} (:mode e))
                                                   (not= :waymark/date (:head e)))
                                              (schema/filter-value-problem
                                               :waymark/instant v)
                                              :else (schema/filter-value-problem
                                                     (:head e) v))))
                                    (distinct))
                                   values)]
                    (cond
                      (empty? values)
                      (update acc :errors assoc pname ["must carry at least one value"])

                      (seq errs) (update acc :errors assoc pname errs)

                      :else (-> acc
                                (update :conds into
                                        (map #(cond-> %
                                                (contains? defaults pname)
                                                (assoc :default? true)))
                                        (conds-of e values))
                                (update :filters assoc pname raw)))))
                (update acc :errors assoc pname ["unknown query parameter"]))))
          {:conds [] :errors {} :filters (sorted-map) :sort nil
           :page {:size page-size-default :number 1}}
          params)]
     (when (seq (:errors acc))
       (throw (p/schema-invalid :query (:errors acc))))
     (-> acc
         (dissoc :errors)
         (assoc :applied (into (sorted-map) params))
         (update :sort #(or % (some-> default-sort sort-terms sort-of)))))))

(defn filter-params
  "One filter map ({field value}, keyword or text keys) → the query
  params `parse-query` reads: a keyword value reads as its name, a list
  as its values comma-joined (any of, on a field that admits it)."
  [fm]
  (let [text #(if (keyword? %) (name %) (str %))]
    (into {}
          (map (fn [[f v]]
                 [(name f) (if (coll? v) (str/join "," (map text v)) (text v))]))
          fm)))

(defn row-matches?
  "Does one row, held in memory, sit inside one of `filter-maps` as this
  collection's query reads them? Each map compiles through
  `parse-query` (the kind's default filters off) to the very conds a
  list page sends to SQL — :absent-as, the _ne/_gte/_lte/_after/
  _before/_contains/_set suffixes, the comma :in split and an array
  field's :in-any — and the memory store judges those conds by their
  Postgres meaning (`memory/row-satisfies?`), so the row judge and the
  query cannot drift. A map parse-query refuses, or a stored value its
  cast cannot read, matches nothing."
  [rdef row filter-maps]
  (let [row (update row :id #(some-> % str))]
    (boolean
     (some (fn [fm]
             (try
               (memory/row-satisfies?
                row (:conds (parse-query rdef (filter-params fm) {:defaults? false})))
               (catch Exception _ false)))
           filter-maps))))

(defn filter-problems
  "Does `rdef` declare every field of `filter-maps` filterable? nil when
  it does; otherwise the query's own refusal, field to sentences, as
  `parse-query` writes it for a list page, so a listener's write door
  refuses a filter `row-matches?` could never judge (docs/spec-events.md
  E-1.5). The kind's default filters are not read."
  [rdef filter-maps]
  (reduce (fn [acc fm]
            (try
              (parse-query rdef (filter-params fm) {:defaults? false})
              acc
              (catch clojure.lang.ExceptionInfo e
                (merge acc (or (:errors (ex-data e))
                               {"filter" [(ex-message e)]})))))
          nil
          filter-maps))

;; ── the query affordance's input schema ─────────────────────────────

(defn- bound-of
  "The typed bound for a range parameter — temporal fields advertise
  honest ISO strings, numeric stay numeric (waymark9 design 6.0 §3)."
  [base]
  (cond
    (#{"date" "date-time"} (:format base)) {:type "string"
                                            :format (:format base)}
    (#{"integer" "number"} (:type base)) {:type (:type base)}
    :else {:type "number"}))

(defn query-input-schema
  "The collection query action's advertised input, generated from the
  filterable/sortable declarations. Keys are wire param names.

  A :default-filters entry rides its param's :default exactly as the
  sort default already rides sort's — the advertisement is half of
  what keeps a hiding filter from being invisible (the other halves
  are the self href and the rendered chip), and it is what tells a
  client that clearing this field means sending it empty rather than
  dropping it."
  [rdef]
  (let [state-prop {:type "string" :enum (mapv name (:states rdef))
                    :x-in true}
        entries (schema/entry-map (:schema rdef))
        props
        (reduce
         (fn [props [f ops]]
           (let [fname (name f)]
             (if (= :state f)
               (assoc props "state" state-prop)
               (let [{:keys [array?]} (field-info rdef f)
                     js (schema/json-schema (schema/field-schema (:schema rdef) f))
                     ;; a ref FILTERS the way it edits: the param carries
                     ;; the field's own x-ref, so the filter offers the
                     ;; target's rows by label instead of asking a human
                     ;; to type an id (the picker's declaration, read
                     ;; twice — form and filter)
                     xref (schema/ref-props (get-in entries [f :properties]))
                     base (cond-> (if (= "array" (:type js))
                                    (or (:items js) {:type "string"})
                                    (select-keys js [:type :format :enum]))
                            xref (assoc :x-ref xref))]
                 (cond-> props
                   (or (:eq ops) (:in ops) array?)
                   (assoc fname (cond-> base
                                  (or (:in ops) array?) (assoc :x-in true)))
                   (:ne ops)
                   (assoc (str fname "_ne") (assoc base :x-in true))
                   (:range ops)
                   (assoc (str fname "_gte") (bound-of base)
                          (str fname "_lte") (bound-of base))
                   (:after ops)
                   (assoc (str fname "_after")
                          {:type "string"
                           :format (or (:format base) "date-time")})
                   (:before ops)
                   (assoc (str fname "_before")
                          {:type "string"
                           :format (or (:format base) "date-time")})
                   (:set ops)
                   (assoc (str fname "_set") {:type "boolean"})
                   (:contains ops)
                   (assoc (str fname "_contains") {:type "string"})
                   (:has ops)
                   (assoc (str fname "_has") {:type "string"}))))))
         {} (sort-by (comp name key) (:filterable rdef)))
        props (cond-> props
                (not (contains? props "state")) (assoc "state" state-prop)
                ;; the row's own id, one or a comma list (`grammar`)
                (not (contains? props "id")) (assoc "id" {:type "string"
                                                          :x-in true}))
        ;; a :narrows param is one value, read through the store
        props (reduce #(assoc %1 %2 {:type "string"}) props (keys (:narrows rdef)))
        sortable (get-in rdef [:sortable :fields])
        props (cond-> props
                (seq sortable)
                (assoc "sort"
                       (cond-> {:type "string"
                                :enum (vec (mapcat (fn [f] [(name f)
                                                            (str "-" (name f))])
                                                   sortable))}
                         (get-in rdef [:sortable :default])
                         (assoc :default (let [d (get-in rdef [:sortable :default])]
                                           (if (string? d) d (str/join "," d)))))))
        props (reduce-kv (fn [props f v]
                           (let [pname (name f)]
                             (cond-> props
                               (contains? props pname)
                               (assoc-in [pname :default] (str v)))))
                         props
                         (:default-filters rdef))]
    {:type "object"
     :properties (assoc props
                        "page[size]" {:type "integer" :minimum 1
                                      :maximum page-size-max
                                      :default page-size-default}
                        "page[number]" {:type "integer" :minimum 1 :default 1})
     :additionalProperties false}))

(defn drop-filter-defaults
  "The advertised query schema with its default-filter advertisement
  removed — what an EMBED publishes as its columns. The embedded
  splice parses with {:defaults? false}, so advertising a default it
  will not apply would be a client-visible lie; sort's default and the
  page defaults stay, because those DO apply there."
  [rdef qs]
  (update qs :properties
          (fn [props]
            (reduce (fn [props f]
                      (cond-> props
                        (contains? props (name f))
                        (update (name f) dissoc :default)))
                    props
                    (keys (:default-filters rdef))))))

;; ── the collection affordances ──────────────────────────────────────

(defn- bulk-input-schema
  "The declared action input, gaining the ids array — one input, N
  resources."
  [a max-items]
  (let [base (if (:input a)
               (schema/json-schema (:input a))
               {:type "object" :properties {}})]
    (-> base
        (update :properties assoc :ids {:type "array"
                                        :items {:type "string"}
                                        :minItems 1
                                        :maxItems max-items})
        (update :properties assoc :where {:type "object"
                                          :additionalProperties {:type "string"}
                                          :description
                                          (str "In place of ids: this collection's own "
                                               "query parameters (sort included); the "
                                               "call moves every row they match, at most "
                                               max-items ".")})
        (update :required (fnil conj []) "ids"))))

(defn where-ids
  "The bulk door's third body shape (rain day C): a `{:where {param
  value}}` map → the ids of the rows it matches, in the collection's
  order, read under `vis` as the collection reads them. The params are
  the collection's own (sort included), parsed with no default filter
  (the call names its rows; the kind's default view is not its choice)
  and judged by `grants/check-query!`. More than `limit` matches is a
  422 on `where`, and nothing runs."
  [eng rdef action-name where vis principal limit]
  (let [params (into {} (map (fn [[k v]] [(name k) v])) where)
        _ (when-some [bad (seq (remove (comp string? val) params))]
            (throw (p/schema-invalid
                    action-name
                    {:where (mapv #(str (key %) " must be a string") bad)})))
        {:keys [conds sort]} (parse-query rdef params {:defaults? false})
        _ (grants/check-query! vis rdef conds
                               (when (contains? params "sort") (:field sort)))
        sort (if (and vis (:field sort)
                      (not (#{:id :state} (:field sort)))
                      (not (grants/plain-field? vis (:kind rdef) (:field sort))))
               (assoc sort :field nil)
               sort)
        conds (if-some [ids (when vis ((:ids-of vis) (:kind rdef)))]
                (conj conds {:target :id :op :in :values (vec ids)})
                conds)
        conds (if-some [fconds (when (and vis (:conds-of vis))
                                 ((:conds-of vis) (:kind rdef)))]
                (into conds fconds)
                conds)
        ;; the kind's read rule, as the collection carries it
        conds (if-some [c (read-rule/id-cond eng rdef principal)]
                (conj conds c)
                conds)
        st (:storage eng)
        rows (store/with-tx st
               (fn [tx]
                 (store/search-rows st tx (:kind rdef) conds
                                    {:order-by (:field sort)
                                     :desc (:desc sort)
                                     :then-by (:then sort)
                                     :limit (inc limit)
                                     :offset 0})))]
    (when (< limit (count rows))
      (throw (p/schema-invalid
              action-name
              {:where [(str "matches more than " limit " rows; at most "
                            limit " per call")]})))
    (mapv #(str (:id %)) rows)))

(defn collection-doors
  "The kind's safe collection doors (:collection-doors) as the
  collection document advertises them: name → method, href, input
  schema and safety. `safe` says the door reads and writes nothing, so
  whoever may read the kind may call it."
  [rdef]
  (let [base (str "/api/" (:plural rdef))]
    (into {}
          (map (fn [[dname door]]
                 [dname
                  (cond-> {:method "POST"
                           :href (str base "/-/" (name dname))
                           :input (if (:input door)
                                    (schema/json-schema (:input door))
                                    {:type "object" :properties {}})
                           :safety {:safe true :idempotent true
                                    :reversible true :confirm false}}
                    (:summary door) (assoc :summary (:summary door)))]))
          (:collection-doors rdef))))

(defn door-errors
  "A safe collection door's input contract: `body` held to the `:input`
  the kind declares for the door `dname` under :collection-doors,
  closed, so a misspelled field is refused and not passed over. A
  `:double` is read as any number, because that is what the advertised
  JSON Schema says and a JSON 1080 is not a float. A door that declares
  no `:input` takes an empty map, as it advertises. Field-keyed errors,
  or nil when the body is valid."
  [rdef dname body]
  (schema/closed-errors
   (walk/postwalk-replace {:double 'number?}
                          (or (get-in rdef [:collection-doors dname :input])
                              [:map]))
   body))

(defn- collection-actions [rdef]
  (let [base (str "/api/" (:plural rdef))
        model (or (:create-schema rdef) (:schema rdef))
        bulk-entries
        (into {}
              (keep (fn [a]
                      (when (:bulk a)
                        (let [spec (if (map? (:bulk a)) (:bulk a) {})
                              max-items (:max-items spec 100)]
                          [(:name a)
                           (cond-> {:method "POST"
                                    :href (str base "/-/" (name (:name a)))
                                    :input (bulk-input-schema a max-items)
                                    :effect (cond-> {:to (if (machine/several? a)
                                                           (mapv name (sort (:to a)))
                                                           (name (:to a)))
                                                     :bulk true}
                                              (if (machine/several? a)
                                                (every? (:terminal rdef) (:to a))
                                                (contains? (:terminal rdef) (:to a)))
                                              (assoc :terminal true))
                                    :safety {:idempotent (boolean (get-in a [:safety :idempotent]))
                                             :reversible (boolean (get-in a [:safety :reversible]))
                                             :confirm (boolean (get-in a [:safety :confirm]))}}
                             (seq (:display a)) (assoc :display (:display a)))]))))
              (machine/actions-seq rdef))]
    (merge
     {:create {:method "POST"
               :href base
               ;; the secret disposition (waymark-kyg): the door
               ;; accepts a secret field; the ADVERTISED create input
               ;; never names it — union over both spellings, since a
               ;; separate :create-schema may carry the mark itself.
               ;; An engine-written field (ticket 9e0a105b) is never
               ;; offered either: the door refuses it from a hand
               :input (schema/conceal (schema/json-schema model)
                                      (-> (schema/secret-fields (:schema rdef))
                                          (into (schema/secret-fields model))
                                          (into (schema/engine-written-fields
                                                 (:schema rdef)))))
               :effect {:to (name (:initial rdef))}
               ;; a confirm create advertises its sentence as the
               ;; template its input fills; a fn's sentence is only
               ;; known once the input is, and the refusal names it
               :safety (let [c (get-in rdef [:create-safety :consequence])]
                         (cond-> {:idempotent false :reversible false
                                  :confirm (confirm/create-confirm? rdef)}
                           (and (confirm/create-confirm? rdef) (string? c))
                           (assoc :consequence c)))}
      :query {:method "GET"
              :href base
              :input (query-input-schema rdef)}}
     bulk-entries
     (collection-doors rdef))))

(defn create-affordance
  "One kind's create door as its collection advertises it —
  `{:method :href :input :effect :safety}` — projected through the
  caller's visibility: nil for a scoped reader whose grant does not
  confer the create, exactly as the collection document drops it. The
  feed's `day` key hands it to the screen that offers 'plan today'
  (waymark-i89n.5), read from here so the one place a collection
  spells its create stays the one place."
  [rdef vis]
  (when (and rdef (or (nil? vis) ((:action? vis) (:kind rdef) :create)))
    (:create (collection-actions rdef))))

(defn- action-label
  "The human label a gesture wears: the bound action's declared
  display label, else the name humanized (the render layer's own
  fallback, read twice)."
  [rdef aname]
  (or (get-in rdef [:actions aname :display :label])
      (str/replace (name aname) "_" " ")))

(defn- view-entries
  "The declared :views, advertised: name/kind as wire tokens, :where
  as the query params a client appends (already normalized to wire
  strings, the :default-filters discipline), :card as the field
  subset, and — for a :deck — the two gestures, each naming its bound
  action and that action's human label. The view is presentation: a
  client still finds the actual affordance per-item in item.actions,
  so grants and state keep gating."
  [rdef]
  (mapv (fn [v]
          (cond-> {:name (:name v) :kind (:kind v)}
            (seq (:where v)) (assoc :where (:where v))
            (seq (:card v)) (assoc :card (mapv name (:card v)))
            (= :deck (:kind v))
            (assoc :gestures
                   {:right {:action (:right v)
                            :label (action-label rdef (:right v))}
                    :left {:action (:left v)
                           :label (action-label rdef (:left v))}})
            ;; the countdown an irreversible gesture waits out before
            ;; the client invokes it (views/deck-gesture-problems)
            (views/commit-seconds v)
            (assoc :commit {:after_seconds (views/commit-seconds v)})
            (seq (:display v)) (assoc :display (:display v))))
        (:views rdef)))

(defn- saved-view-entry
  "One ACTIVE saved_view row as a wire view entry on rdef's own
  envelope — the declared entries' exact shape plus {:source \"saved\"}
  and the row's self href (the client's edit-this-view affordance);
  the wire :name is minted from the row id (\"sv-<id>\"), so it never
  collides with a declared snake token and survives a relabel. nil
  (with a *err* warning) when the row no longer validates against the
  CURRENT declaration — a redeploy can strand a saved gesture or
  field, and a stale view must not break the collection page; the row
  stays visible in the saved_views collection itself, where its owner
  can fix or retire it."
  [rdef self-href row]
  (let [data (:data row)
        view (sv/view-of data)]
    (if-some [ps (seq (views/view-problems rdef view))]
      (do (binding [*out* *err*]
            (println "waymark10 saved view" (:id row) "skipped for"
                     (name (:kind rdef)) "-" (first ps)))
          nil)
      (cond-> {:name (str "sv-" (:id row))
               :kind (:kind view)
               :source "saved"
               :href self-href
               :display {:label (:label data)}}
        (seq (:where view)) (assoc :where (:where view))
        (seq (:card view)) (assoc :card (mapv name (:card view)))
        (= :deck (:kind view))
        (assoc :gestures
               {:right {:action (:right view)
                        :label (action-label rdef (:right view))}
                :left {:action (:left view)
                       :label (action-label rdef (:left view))}})))))

(defn- saved-view-entries
  "The ACTIVE saved_view rows targeting this kind (by kind name or
  plural), advertised beside the declared views. Costs one store
  query, and only when the registry hosts the saved_view kind —
  membership checked against sv/kind, the definite marker, never a
  name string. Best-effort like facet-map: a failed read drops the
  merge with a *err* warning, never the page."
  [eng rdef]
  (when-some [sv-rdef (get (inv/resources eng) sv/kind)]
    (try
      (let [st (:storage eng)
            rows (store/with-tx st
                   (fn [tx]
                     (store/search-rows
                      st tx sv/kind
                      [{:target :state :op := :value "active"}
                       {:target :data :field :target :cast "text" :op :in
                        :values [(name (:kind rdef)) (:plural rdef)]}]
                      {:limit 50 :offset 0})))]
        (into []
              (keep (fn [row]
                      (let [row (inv/decode-row sv-rdef row)]
                        (saved-view-entry
                         rdef
                         (str "/api/" (:plural sv-rdef) "/" (:id row))
                         row))))
              rows))
      (catch Exception e
        (binding [*out* *err*]
          (println "waymark10 saved views merge failed for"
                   (name (:kind rdef)) "-" (ex-message e)))
        nil))))

;; ── facets ──────────────────────────────────────────────────────────

(defn- facet-map
  "value→count per :faceted field under the applied conds MINUS the
  field's own (standard faceting: picking a value must not collapse
  the field's other options to zero — the showcase select and the
  facet chips both need the road back) — its own transaction,
  best-effort: a failed facet drops with a warning, never the page."
  [eng rdef conds]
  (let [st (:storage eng)]
    (not-empty
     (into {}
           (keep (fn [f]
                   (try
                     (let [array? (and (not= :state f)
                                       (:array? (field-info rdef f)))
                           ;; the leash cond (:vis?, grants/conds-of) is
                           ;; never "the field's own filter" — stripping
                           ;; it counted the whole kind past the grant
                           own? (fn [c] (and (not (:vis? c))
                                             (if (= :state f)
                                               (= :state (:target c))
                                               (= f (:field c)))))
                           counts (store/with-tx st
                                    #(store/facet-counts st % (:kind rdef)
                                                         f (remove own? conds)
                                                         array?
                                                         (absent-text rdef f)))]
                       (when (seq counts) [f counts]))
                     (catch Exception e
                       (binding [*out* *err*]
                         (println "waymark10 facet count failed for"
                                  (name (:kind rdef)) (name f) "-"
                                  (ex-message e)))
                       nil))))
           (:faceted rdef)))))

(defn- splice-facets
  "x-facets (and a dynamic enum when the property declares none) into
  the WIRED query schema — after the kebab→snake boundary, so facet
  value keys survive verbatim."
  [doc facets]
  (reduce-kv
   (fn [doc f counts]
     (let [path ["actions" "query" "input" "properties" (name f)]]
       (if (get-in doc path)
         (-> doc
             (assoc-in (conj path "x-facets") counts)
             (update-in path (fn [prop]
                               (if (contains? prop "enum")
                                 prop
                                 (assoc prop "enum" (vec (keys counts)))))))
         doc)))
   doc facets))

;; ── the envelope ────────────────────────────────────────────────────

(defn- enc ^String [s]
  (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(defn- page-href [plural applied size number]
  (str "/api/" plural "?"
       (str/join "&"
                 (map (fn [[k v]] (str (enc k) "=" (enc v)))
                      (assoc applied
                             "page[size]" size
                             "page[number]" number)))))

(defn- decode-row [rdef row]
  ;; inv/decode-row: coercion AND the shape fold (phase 8 upcasts)
  (inv/decode-row rdef row))

;; ── the caller's field projection (waymark-pywy.2) ──────────────────

(defn field-vocabulary
  "The wire names of the fields THIS caller may read on rdef: the
  published schema view's own properties — grants/project-json-schema
  over the secret-concealed json schema, exactly the document
  /api/schemas/{kind} serves — so a grant-redacted field and a secret
  one are not in the vocabulary at all. nil vis is the unscoped
  reader's whole declaration. Sorted, because it is what the 400
  prints."
  [vis rdef]
  (->> (grants/project-json-schema
        vis (:kind rdef)
        (schema/conceal (schema/json-schema (:schema rdef))
                        (schema/secret-fields (:schema rdef))))
       :properties
       keys
       (map p/wire-key)
       sort
       vec))

(defn- computed-asked
  "The names in `unknown` that are rdef's :computed fields this caller
  may read (ticket e2019ef0): every row's data carries them, so fields=
  need not name them. A field the grant hides is not said to be one."
  [vis rdef unknown]
  (let [field? (or (:field? vis) (constantly true))
        computed (into #{} (comp (filter #(field? (:kind rdef) %)) (map p/wire-key))
                       (keys (:computed rdef)))]
    (filterv computed unknown)))

(defn parse-fields
  "fields=a,b → the vector of distinct wire names, in the caller's
  order, or the one 400 problem naming the caller's vocabulary
  (p/unknown-fields). A name outside the published vocabulary refuses
  whether it was never declared, redacted by the grant or secret —
  the same answer check-query! gives a filter on a hidden field, and
  for the same reason. A blank value refuses too: a projection that
  names nothing hides nothing, so there is nothing to clear."
  [vis rdef raw]
  (let [vocab (field-vocabulary vis rdef)
        names (into [] (comp (map str/trim) (remove str/blank?) (distinct))
                    (str/split (str raw) #","))
        unknown (remove (set vocab) names)]
    (when (or (empty? names) (seq unknown))
      (throw (p/unknown-fields unknown vocab (computed-asked vis rdef unknown))))
    names))

(defn- item-of
  "One collection item. Without a pick: the envelope-minus-data
  summary, whose \"fields\" is render's bounded grid projection. With
  one: the same summary, its \"fields\" REPLACED by the pick out of
  the full envelope's data — data render/envelope has already put
  through the grant's field modes, the secret disposition and the
  hashed tokens, so select-keys over it is what makes the subset law
  hold: a concealed field is not there to select. A picked prose or
  vector field rides whole (the grid rule bounds what nobody asked
  for; an explicit ask is bounded by the asker). rows=none stubs stay
  field-free — they cost nothing on purpose."
  [rdef row ctx-opts picked]
  (if (or (nil? picked) (= :none (:rows ctx-opts)))
    (render/envelope-summary rdef row ctx-opts)
    (let [env (render/envelope rdef row ctx-opts)]
      (-> env
          (assoc "fields" (select-keys (get env "data") picked))
          (dissoc "data" "parts")))))

(defn envelope
  "The collection envelope for one parsed GET: parse the params (422
  on unknowns), page the rows, count the filtered total, fold the
  facets, and render items as envelope-minus-data summaries. A
  :visibility in ctx-opts (phase 9a, the per-request grant projection)
  narrows an id-scoped grant's page to its granted rows (a real cond,
  so the total stays honest) and drops non-granted create/bulk
  affordances; items project through render's own visibility filter.
  fields= (ns docstring) is split off BEFORE the grammar parses —
  the grammar refuses what it does not declare — judged against the
  caller's published vocabulary (400), and applied per item AFTER
  render's projection."
  [eng rdef params ctx-opts]
  (let [plural (:plural rdef)
        kname (name (:kind rdef))
        vis (:visibility ctx-opts)
        ;; a kind's :narrows (member's ?role=) split off like fields=:
        ;; the grammar declares no column for them, so each is read
        ;; through the store below and echoed like any filter
        narrows (:narrows rdef)
        asked (into (sorted-map)
                    (remove (comp str/blank? val))
                    (select-keys params (keys narrows)))
        {:keys [conds sort page filters applied]}
        (parse-query rdef (apply dissoc params "fields" (keys narrows)))
        filters (into filters asked)
        applied (into applied asked)
        picked (when (contains? params "fields")
                 (parse-fields vis rdef (get params "fields")))
        ;; the pick rides the page hrefs: the self a person copies and
        ;; the next/prev a pager follows are THIS view, projection
        ;; included (rows=none stays off them — the recorded choice)
        applied (cond-> applied
                  picked (assoc "fields" (str/join "," picked)))
        ;; the collection oracle, closed (waymark-rci): REQUESTED
        ;; filters and sorts naming non-plain fields answer the
        ;; unknown-param 422; the kind's own default sort softly
        ;; falls back to id order instead — the client asked nothing.
        ;; A default FILTER is the kind's own choice the same way, so
        ;; its cond is exempt too: the oracle exists to refuse a
        ;; client's probe, and the declaration is not a probe.
        _ (grants/check-query! vis rdef
                               (into (vec (remove :default? conds))
                                     (for [[p _] asked
                                           f (get-in narrows [p :reads])]
                                       {:target :data :field f}))
                               (when (contains? params "sort")
                                 (:field sort)))
        sort (if (and vis (:field sort)
                      (not (#{:id :state} (:field sort)))
                      (not (grants/plain-field? vis (:kind rdef)
                                                (:field sort))))
               ;; natural order — never the promoted column a scoped
               ;; reader may not see plain
               (assoc sort :field nil)
               sort)
        conds (if-some [ids (when vis ((:ids-of vis) (:kind rdef)))]
                (conj conds {:target :id :op :in :values (vec ids)})
                conds)
        ;; a filter-scoped grant narrows the query the same way it
        ;; narrows row? — page, total and facets stay one story
        conds (if-some [fconds (when (and vis (:conds-of vis))
                                 ((:conds-of vis) (:kind rdef)))]
                (into conds fconds)
                conds)
        ;; the kind's own read rule (ticket 59a3ff4e) narrows whatever
        ;; the visibility, nil included — page, total and facets alike
        conds (if-some [c (read-rule/id-cond eng rdef (:principal ctx-opts))]
                (conj conds c)
                conds)
        conds (if (seq asked)
                (let [st (:storage eng)]
                  (into conds
                        (store/with-tx st
                          (fn [tx]
                            ;; a narrow turns a value into id conds, so it
                            ;; reads every match unless it names a :limit
                            (let [find (fn [k where opts]
                                         (store/query-rows st tx k where
                                                           (cond-> opts (nil? (:limit opts)) (assoc :all true))))]
                              (into []
                                    (mapcat (fn [[p v]]
                                              ((get-in narrows [p :conds]) find v)))
                                    asked))))))
                conds)
        ;; conds the engine itself adds for this one read: a judging
        ;; walk's anti-join (ticket 279366ee). No query parameter
        ;; spells them, so neither the hrefs nor the filter echo do
        ;; The same read counts the collection WITHOUT them, as the list
        ;; page shows it, so that caller makes no second read for the
        ;; count (ticket 7b308e02)
        own (seq (:extra-conds ctx-opts))
        listed conds
        conds (into conds own)
        st (:storage eng)
        {:keys [rows total listed-total]}
        (store/with-tx st
          (fn [tx]
            (cond-> {:rows (store/search-rows st tx (:kind rdef) conds
                                              {:order-by (:field sort)
                                               :desc (:desc sort)
                                               :then-by (:then sort)
                                               :limit (:size page)
                                               :offset (* (:size page)
                                                          (dec (:number page)))})
                     :total (store/count-matching st tx (:kind rdef) conds)}
              own (assoc :listed-total
                         (store/count-matching st tx (:kind rdef) listed)))))
        facets (facet-map eng rdef conds)
        items (mapv #(item-of rdef (decode-row rdef %) ctx-opts picked)
                    rows)
        {size :size number :number} page
        last-page (max 1 (long (Math/ceil (/ (double total) (double size)))))
        self (if (and (empty? applied) (= 1 number))
               (str "/api/" plural)
               (page-href plural applied size number))
        summary (cond-> (str (str/capitalize kname) " · "
                             (count items) " of " total " shown")
                  (seq filters)
                  (str " · filtered: "
                       (str/join ", " (map (fn [[k v]] (str k "=" v)) filters))))
        page-link (fn [n] {:href (page-href plural applied size n)
                           :kind (str kname "_collection")
                           :summary (str "Page " n " of " last-page)})
        links (cond-> {}
                (< number last-page) (assoc :next (page-link (inc number)))
                (< 1 number) (assoc :prev (page-link (dec number)))
                ;; the offline round-trip, carrying THIS view's filters
                ;; — the downloaded workbook holds exactly what the
                ;; page's query shows (unpaged; the worksheet route
                ;; ignores pagination). The export PROJECTS under a
                ;; grant (waymark-ecq closed), so a scoped reader gets
                ;; the button back — but the upload half still refuses
                ;; scoped requests (staging lands rows the uploader
                ;; cannot see), so the scoped summary promises only
                ;; the download
                (:worksheet rdef)
                (assoc :worksheet
                       ;; the worksheet grammar carries no fields= —
                       ;; a workbook's columns are the declared ones
                       (let [q (dissoc applied "page[size]" "page[number]"
                                       "fields")]
                         {:href (str "/api/" plural "/-/worksheet"
                                     (when (seq q)
                                       (str "?" (str/join "&"
                                                          (map (fn [[k v]]
                                                                 (str (enc k) "=" (enc v)))
                                                               q)))))
                          :kind "worksheet"
                          :summary (if vis
                                     "This view as a workbook download"
                                     "This view as an editable workbook — download, edit offline, upload the edits")})))
        acts (collection-actions rdef)
        ;; a scoped request's collection affordances: query stays (the
        ;; kind itself is granted or this envelope never rendered),
        ;; create and bulk entries survive only when granted, and a
        ;; safe collection door stays as query does
        acts (if vis
               (into {} (filter (fn [[aname _]]
                                  (or (= :query aname)
                                      (contains? (:collection-doors rdef) aname)
                                      ((:action? vis) (:kind rdef) aname))))
                     acts)
               acts)
        ;; the alternate views: the declared entries plus the ACTIVE
        ;; saved_view rows targeting this kind (views as resources,
        ;; waymark-rla) — one wire shape, saved entries marked
        ;; {:source "saved"} and carrying their own href
        views (into (view-entries rdef) (saved-view-entries eng rdef))
        doc (p/wire-value
             (cond-> {:waymark "10"
                      :kind (str kname "_collection")
                      :self self
                      :state "ok"
                      :summary summary
                      :data (cond-> {:items items
                                     :total total
                                     :page {:size size :number number}}
                              ;; only beside the engine's own conds:
                              ;; no wire request is answered this key
                              listed-total (assoc :listed_total listed-total))
                      :actions acts
                      :links links}
               ;; the declared+saved alternate views, advertised beside
               ;; the actions/links — absent when neither exists
               (seq views) (assoc :views views)))]
    (splice-facets doc facets)))
