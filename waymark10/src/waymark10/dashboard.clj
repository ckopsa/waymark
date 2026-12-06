(ns waymark10.dashboard
  "Dashboards: user-configurable surfaces (waymark-ggw). A developer
  declares a surface once per deploy (waymark10.server.surface); a
  dashboard is the anchorless surface's user-authored sibling —
  composed at RUNTIME from a dashboard row and its OWNED dashboard_slot
  parts, each slot a collection query the client renders as one live
  panel. Two framework kinds an app opts into together, exactly like
  saved_view (views as resources, waymark-rla): put BOTH `dashboard`
  and `dashboard-slot` (the `resources` vector below) in the app's
  resources vector and storage, forms, grants, events, and the owns
  machinery come free; no engine magic.

  A dashboard composes ONLY declared primitives — existing kinds,
  their own filter grammar, their declared or saved views — never a
  query/layout DSL. Each slot carries:
    :dashboard_id  the owning dashboard (the owns :via ref)
    :label         the panel's human name
    :target        the watched collection — kind name or plural,
                   exactly saved_view's spelling
    :where         filter params in the collection's own wire grammar
                   (\"state=pending&owner=ana\", URL-encoded) — the
                   string the filter bar already puts in the hash
    :view          optional deep link: a view token the target kind
                   DECLARES, or \"sv-<id>\" — the wire name the
                   collection envelope mints for an active saved_view
                   row targeting the same kind
    :seat          optional ordering int; the client sorts by it
    :measure       optional {stat field at window_seconds buckets}: the
                   panel reads ONE number over a time window instead
                   of a list — count, sum, median or p90 of the target
                   rows whose :at time falls in the window
                   (waymark10.server.measure serves it at
                   /api/dashboard_slots/{id}/-/measure); or
                   {declared <kind>.<name>}, a measure the target kind
                   declares, answered from its readings
                   (docs/spec-measures.md §5); absent, the
                   panel is the list it always was

  :target, :where and :view are judged against a vocabulary only the
  RUNNING engine enumerates — the kinds it serves, one kind's filter
  grammar, its declared views — so each carries an `:x-options` recipe
  (waymark-8sg) telling any client where to fetch the options in one
  hop. Advertisement, not law: the guard below is unchanged, and the
  widget offers rather than cages precisely because a legal
  \"sv-<id>\" is minted per row and no source can list it.

  The law that holds the composition line is the write-time guard on
  slot create/revise, the same style as saved_view's
  composes-declared-primitives: the ctx :rdef-of registry consult
  resolves :target to a real kind, the shared
  waymark10.checks.views/view-where-problems battery judges :where against
  that kind's OWN filter grammar, and a :view reference must resolve —
  a declared view token, or a saved_view row that is active and aims
  at the same kind (read through ctx :read, the write's own
  transaction).

  Rendering degrades LENIENTLY, saved-view-entries' tradition: the
  guard gates writes, but a redeploy can strand a stored slot (its
  field unfiltered, its view retired). The dashboard envelope still
  serves — the slots ride as the embedded :slots link, ordinary
  envelope-summaries — and the CLIENT renders a stranded slot as a
  problem panel wearing the collection's own refusal, never a broken
  page; its owner revises or removes it from the slot's own screen.

  Lifecycle: dashboard active → retired, reversible both ways (:undo
  pairs); slots active → removed, likewise. :clone forks the dashboard
  AND deep-copies its active slots through the ctx :create door — each
  copy passes the same create gate, so a stale slot cannot propagate."
  (:require [clojure.string :as str]
            [waymark10.checks :as checks]
            [waymark10.checks.views :as views]
            [waymark10.guards :as g]
            [waymark10.measures :as measures]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.saved-view :as sv]
            [waymark10.schema :as schema]
            [waymark10.stored-query :as sq]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(def kind
  "The dashboard kind keyword — the definite marker (and the client's
  dispatch key: an envelope whose kind is \"dashboard\" with an
  embedded :slots link renders as a dashboard, not a kv table)."
  :dashboard)

(def slot-kind
  "The dashboard_slot part kind keyword."
  :dashboard_slot)

(def dashboard-fields
  "The authored surface :revise overwrites wholesale — the same fields
  the write gate judges, so what is stored is exactly what was judged."
  [:label :description :columns])

(def slot-fields
  "The slot surface :revise overwrites wholesale. :dashboard_id stays
  out — a slot never moves between dashboards; clone copies instead."
  [:label :target :where :view :seat :measure])

;; ── the write-time law (the guard both slot gates run) ─────────────

(defn- view-ref-problems
  "One slot's :view reference judged against the resolved target rdef:
  a declared view token of the target kind, or \"sv-<id>\" naming a
  saved_view row that is ACTIVE and aims at the same kind — the exact
  wire name the collection envelope's saved-view merge mints, so the
  deep link lands on a switcher chip that exists. read' is the ctx
  :read hook (nil on a render probe: the sv- resolution is skipped —
  the write path always carries it). Returns problem strings."
  [rdef-of read' trdef view]
  (let [v (str view)]
    (when-not (str/blank? v)
      (if (str/starts-with? v "sv-")
        (when read'
          (let [row (read' sv/kind (subs v 3))]
            (cond
              (nil? row)
              [(str "view " (pr-str v)
                    " names no saved view this engine serves")]

              (not= "active" (name (:state row)))
              [(str "view " (pr-str v)
                    " names a saved view that is not active")]

              (not= (:kind trdef)
                    (:kind (rdef-of (str (get-in row [:data :target])))))
              [(str "view " (pr-str v) " targets "
                    (pr-str (get-in row [:data :target])) ", not "
                    (name (:kind trdef)))])))
        (when-not (some #(= (keyword v) (:name %)) (:views trdef))
          [(str "view " (pr-str v) " is not a declared view of "
                (name (:kind trdef)))])))))

(def measure-stats
  "The statistics a measure panel may ask for — the slot's own, which a
  declared measure also speaks (waymark10.measures)."
  measures/slot-stats)

(def max-window-seconds
  "A measure's window ceiling: thirty days."
  (* 30 24 60 60))

(def max-buckets
  "A measure's bucket ceiling — the sparkline's widest."
  60)

(def parse-measure-field
  "A measure's :field as what it reads off each row (measures/parse-field,
  shared with a declared measure)."
  measures/parse-field)

(def transition-prefix
  "A measure's :at spelling that counts the history log instead of a
  time field: transition:<action> (dashboard measures 2/3)."
  measures/transition-prefix)

(def transition-action
  "The action a measure's :at names as transition:<action>, or nil when
  :at names a time field (measures/transition-action)."
  measures/transition-action)

(defn- field-head [trdef f]
  (some-> (schema/field-schema (:schema trdef) f) schema/leaf-head))

(def ^:private number-heads #{:int :double :decimal})

(defn- adhoc-problems
  "An ad-hoc :measure judged against the resolved target rdef: :at a
  time field or transition:<action> naming a declared action — which
  counts, so its stat is count and it reads no field — :field a number
  field or duration(<time>,<time>) — required by every stat but count
  — and the window and bucket ceilings. Returns problem strings."
  [trdef m]
  (let [kname (name (:kind trdef))
        stat (str (:stat m))
        time? (fn [f] (= :waymark/instant (field-head trdef f)))
        action (transition-action (:at m))
        raw (:field m)
        parsed (parse-measure-field raw)]
    (cond-> []
      (not (some #{stat} measure-stats))
      (conj (str "measure stat " (pr-str stat) " is not one of "
                 (str/join ", " measure-stats)))

      (and (nil? action) (not (time? (keyword (str (:at m))))))
      (conj (str "measure at " (pr-str (:at m))
                 " is not a time field of " kname
                 " (nor " transition-prefix "<action>)"))

      (and action (not (contains? (:actions trdef) (keyword action))))
      (conj (str "measure at " (pr-str (:at m))
                 " names no action of " kname))

      (and action (not= "count" stat))
      (conj (str "measure at " (pr-str (:at m))
                 " counts transitions: its stat must be count"))

      (and action (not (str/blank? (str raw))))
      (conj (str "measure at " (pr-str (:at m))
                 " counts transitions and reads no field"))

      (and (not (str/blank? (str raw))) (nil? parsed))
      (conj (str "measure field " (pr-str raw)
                 " is neither a field name nor duration(<time-field>,<time-field>)"))

      (and (str/blank? (str raw)) (not= "count" stat))
      (conj (str "measure stat " stat " needs a field to read"))

      (and (:field parsed)
           (not (number-heads (field-head trdef (:field parsed)))))
      (conj (str "measure field " (pr-str (name (:field parsed)))
                 " is not a number field of " kname))

      (and (:duration parsed) (not-every? time? (:duration parsed)))
      (conj (str "measure field " (pr-str raw)
                 " reads a duration between fields that are not both time fields of "
                 kname))

      (not (<= 1 (or (:window_seconds m) 0) max-window-seconds))
      (conj (str "measure window_seconds must be between 1 and "
                 max-window-seconds))

      (not (<= 1 (or (:buckets m) 0) max-buckets))
      (conj (str "measure buckets must be between 1 and " max-buckets)))))

(def ^:private adhoc-keys
  "The keys of the ad-hoc form, which a declared measure's law replaces."
  [:stat :field :at :window_seconds :buckets])

(defn- declared-problems
  "A {:declared token} :measure (docs/spec-measures.md §5): the token
  names a measure the target kind declares, and none of the ad-hoc
  keys rides beside it."
  [trdef m]
  (let [token (str (measures/spelled (:declared m)))
        extra (filter #(some? (get m %)) adhoc-keys)]
    (cond-> []
      (not (some #{token} (measures/tokens trdef)))
      (conj (str "measure declared " (pr-str token)
                 " names no measure of " (name (:kind trdef))))

      (seq extra)
      (conj (str "measure declared reads the measure's own law: leave out "
                 (str/join ", " (map name extra)))))))

(defn measure-problems
  "One slot's :measure judged against the resolved target rdef: the
  declared form by its token, the ad-hoc form by its keys. Returns
  problem strings."
  [trdef m]
  (if (some? (:declared m))
    (declared-problems trdef m)
    (adhoc-problems trdef m)))

(defn slot-problems
  "Every violation of one slot's field set against the live registry:
  rdef-of is the ctx :rdef-of consult, read' the ctx :read hook. An
  unknown target precedes all others — there is no law to judge the
  rest against. The :where battery is the SAME one saved_view and the
  declaration-time [views] check run (views/view-where-problems).

  A target on a peer, `{peer}~{kind}`, is a stored query
  (docs/spec-peering.md R-14.21): its :where is judged against the
  filters the peer publishes, read through find-rows (the ctx :find).
  This engine holds no declaration of that kind to judge a :view or a
  :measure by, and the measure on a remote kind is not served yet."
  ([rdef-of read' data] (slot-problems rdef-of read' nil data))
  ([rdef-of read' find-rows data]
   (if (sq/remote? (:target data))
     (cond-> (sq/filter-problems (str (:target data))
                                 (sq/published-filters find-rows (:target data))
                                 (sv/parse-where (:where data)))
       (some? (:measure data))
       (conj (str "a measure on remote kind " (:target data) " is not served")))
     (if-some [trdef (when-not (str/blank? (str (:target data)))
                       (rdef-of (str (:target data))))]
       (-> []
           (into (when-some [w (sv/parse-where (:where data))]
                   (views/view-where-problems trdef w)))
           (into (view-ref-problems rdef-of read' trdef (:view data)))
           (into (when-some [m (:measure data)] (measure-problems trdef m))))
       [(str "target " (pr-str (:target data))
             " names no kind this engine serves")]))))

(g/defguard slot-composes-declared-primitives
  {:judges [:target :where :view :measure]
   :reads [:storage]
   :vars [:problems]
   :open "The law is the target kind's own declaration — a known kind, its filterable fields, its declared or saved views, and for a measure its time and number fields; a refusal names each violation."
   :explain "This slot does not compose declared primitives: {problems}"}
  [_row inp ctx]
  (if-some [rdef-of (:rdef-of ctx)]
    (if-some [ps (seq (slot-problems rdef-of (:read ctx) (:find ctx) inp))]
      (t/deny {:vars {:problems (str/join "; " ps)}})
      (t/allow))
    ;; no registry in scope (a render probe): advertise optimistically —
    ;; the write path always carries the consult
    (t/allow)))

;; A panel's heading names the number; a target belongs on a goal row,
;; where it is judged (docs/spec-measures.md §8). Acknowledge the
;; warning by its name to keep the words. No :open: the label's length
;; bounds already tell the client what it wants, and there is no
;; vocabulary to enumerate — any heading without a target passes.
;; Broad on purpose: a target in ANY heading belongs on a goal row, so
;; a slot with an ad-hoc measure, or none, is warned too; a slot naming
;; a {:declared token} measure is told which measure the goal row is on.
(defn label-target-vars
  "The words label-states-no-target names, or nil when the label states
  no target: the phrase, and the slot's declared measure token when it
  names one (an empty string when it does not)."
  [inp]
  (when-some [phrase (some-> (:label inp) str checks/target-phrase)]
    {:phrase (str "\"" phrase "\"")
     :measure (if-some [d (get-in inp [:measure :declared])]
                (str " " (pr-str (str (measures/spelled d))))
                "")}))

(g/defguard label-states-no-target
  {:severity :warning
   :judges [:label]
   :vars [:phrase :measure]
   :explain "This label states a target ({phrase}); set it as a goal row on the measure{measure} so it is judged."}
  [_row inp _ctx]
  (if-some [vars (label-target-vars inp)]
    (t/deny {:vars vars})
    (t/allow)))

;; ── handlers ────────────────────────────────────────────────────────

(defhandler apply-dashboard
  [row inp _ctx]
  ;; the overwrite is wholesale over dashboard-fields: an omitted
  ;; optional clears, so what is stored is exactly what was judged
  (update row :data
          (fn [d] (into d (map (fn [k] [k (get inp k)])) dashboard-fields))))

(defhandler apply-slot
  [row inp _ctx]
  (update row :data
          (fn [d] (into d (map (fn [k] [k (get inp k)])) slot-fields))))

(defn- copy-label [l]
  (let [l' (str l " (copy)")]
    (subs l' 0 (min (count l') 60))))

(defhandler clone-dashboard
  [row _inp ctx]
  ;; the deep copy: the dashboard forks through the ctx :create door,
  ;; then each ACTIVE slot re-passes ITS create gate pointed at the
  ;; copy — a slot gone stale since it was written cannot propagate
  (let [res ((:create ctx) kind
             (-> (select-keys (:data row) dashboard-fields)
                 (update :label copy-label)))
        new-id (get-in res [:row :id])]
    (when new-id
      (doseq [s (sort-by (fn [s] [(or (get-in s [:data :seat]) Long/MAX_VALUE)
                                  (str (get-in s [:data :label]))])
                         ((:find ctx) slot-kind
                          {:dashboard_id (:id row) :state :active}
                          {:limit 200}))]
        ;; the label was warned, and kept, at its own write
        ((:create ctx) slot-kind
         (-> (select-keys (:data s) slot-fields)
             (assoc :dashboard_id new-id))
         {:acknowledged #{:label-states-no-target}})))
    row))

;; ── the kinds ───────────────────────────────────────────────────────

(def dashboard-description-example
  "The blank box's starting point (waymark-0ee's composition policy):
  offered as a placeholder, never applied as a value."
  "The Sunday page — what is unclaimed, what is overdue, what is thawing.")

(def ^:private dashboard-prose
  "The household's own words for the authored fields, spelled once
  and worn by both doors: the create form (this kind declares no
  :create-schema, so its data schema IS the create form) and :revise."
  {:label {:x-display {:label "Name"
                       :help "What this page is called in the nav and on its own header."}}
   :description {:examples [dashboard-description-example]
                 :x-display {:widget "prose"
                             :label "What this page is for"
                             :help "A sentence for whoever opens it later — which corner of the week it watches."}}
   :columns {:x-display {:label "Columns"
                         :help "How many panels sit side by side. Empty: the default grid."}}})

(def ^:private columns-schema
  "The grid's width as the author says it: 1..6 equal tracks. nil (or
  absent) is the page's own responsive grid, so a dashboard written
  before the field renders unchanged."
  [:maybe [:int {:min 1 :max 6}]])

(def ^:private dashboard-input
  [:map
   [:label (:label dashboard-prose) [:string {:min 1 :max 60}]]
   [:description (assoc (:description dashboard-prose) :optional true)
    [:maybe [:string {:max 280}]]]
   [:columns (assoc (:columns dashboard-prose) :optional true)
    columns-schema]])

(defresource dashboard
  {:kind :dashboard
   :plural "dashboards"
   :purpose {:what "A page composed at runtime from slots, each a live collection of one kind, built only from what that kind declares."
             :when "Make one to watch several queues on one page; its slots are owned parts and go with it."
             :not [{:kind :saved_view
                    :why "A saved view is one list on its kind's own page; a dashboard gathers several on its own."}
                   {:kind :dashboard_slot
                    :why "A slot is one panel; the dashboard is the page that owns them."}]}
   :nav :secondary
   :states [:active :retired]
   :initial :active
   :terminal #{}
   :summary "{data.label} · dashboard · {state}"
   :label-template "{data.label}"
   :schema [:map
            [:label (assoc (:label dashboard-prose) :sort :default)
             [:string {:min 1 :max 60}]]
            [:description (assoc (:description dashboard-prose) :optional true)
             [:maybe [:string {:max 280}]]]
            [:columns (assoc (:columns dashboard-prose) :optional true)
             columns-schema]]
   :filterable {:state #{:eq :in}}
   :owns [{:kind :dashboard_slot :via :dashboard_id}]
   ;; the embed IS the render contract: GET /api/dashboards/{id}
   ;; splices the ACTIVE slots at links.slots.embedded, each an
   ;; envelope-summary whose :fields carry label/target/where/view/seat
   :links [{:rel :slots :owns :dashboard_slot :embed {:limit 50}
            :where {:state "active"}}]
   :actions
   {:revise {:from #{:active} :to :active
             :input dashboard-input
             :edit {:prefill [:label :description :columns]}
             :record true
             :safety {:idempotent true :reversible false :confirm false}
             :handler apply-dashboard
             :display {:label "Revise" :order 1
                       :description "Rewrite this dashboard's label, description and columns — the slots are their own rows"}}
    :clone {:from #{:active} :to :active
            :touches [{:kind :dashboard :action :create}
                      {:kind :dashboard_slot :action :create :may true}]
            :safety {:idempotent false :reversible false :confirm false
                     :one-way "A clone the author thinks better of is one retire away — the original and its slots are untouched."}
            :handler clone-dashboard
            :display {:label "Clone" :order 2
                      :description "Fork a copy of this dashboard, deep-copying its active slots through the same create gate"}}
    :retire {:from #{:active} :to :retired :undo :restore
             :safety {:idempotent true :confirm false}
             :display {:label "Retire" :style :danger :order 8
                       :description "Shelve this dashboard — restore brings it back, slots intact"}}
    :restore {:from #{:retired} :to :active :undo :retire
              :safety {:idempotent true :confirm false}
              :display {:label "Restore" :order 1}}}})

(def ^:private slot-prose
  "One panel's authored surface in the household's own words, spelled
  ONCE and worn by all three of its forms — the row schema, the create
  door's narrower ask, and :revise. Three copies of the same sentence
  is three places for it to drift.

  :target, :where and :view are the fields
  `slot-composes-declared-primitives` judges against a vocabulary only
  the running engine enumerates, so each carries its `:x-options`
  recipe (waymark-8sg) beside its prose: the picker is advertised, the
  guard still decides."
  {:dashboard_id {:x-display {:label "Dashboard"
                              :help "The page this panel sits on. A slot never moves; clone it instead."}}
   :label {:x-display {:label "Panel name"
                       :help "The heading over this panel — a few words read at a glance."}}
   :target {:x-options {:from :kinds}
            :x-display {:label "Watched collection"
                        :help "The collection this panel shows — one of the kinds this engine serves."}}
   :where {:x-options {:from :filters :of :target :composes :query}
           :x-display {:label "Filter"
                       :help "The slice, in the collection's own filter grammar — state=pending&owner=ana. Every name left of an = is a filterable field of the target."
                       :raw true}}
   :view {:x-options {:from :views :of :target}
          :x-display {:label "View"
                      :help "Optional deep link: a view the target kind declares, or sv-<id> naming an active saved view aimed at the same kind."}}
   :seat {:x-display {:label "Order"
                      :help "Where the panel sits on the page; lower numbers come first."}}
   :measure {:x-display {:label "Measure"
                         :help "Optional: show one number over a time window instead of a list. Leave it empty for a list panel."}}})

(def ^:private measure-form
  "The :measure map, one shape for all three slot forms: the ad-hoc
  keys, or :declared alone. Which keys a form needs, and the window and
  bucket ceilings, are the guard's to judge, so a refusal names them."
  [:maybe
   [:map
    [:declared {:optional true
                :x-display {:raw true :label "Declared measure"
                            :help "A measure the target kind declares, <kind>.<name>: the panel shows its goal, its verdict and its sealed windows. Leave the other measure keys empty."}}
     [:maybe [:string {:min 3 :max 120}]]]
    [:stat {:optional true
            :x-display {:label "Statistic"
                        :help "count, sum, median or p90 of the rows in the window."}}
     [:maybe (into [:enum] measure-stats)]]
    [:field {:optional true
             :x-display {:label "Reads"
                         :help "A number field of the target, or duration(<time-field>,<time-field>). count needs none."}}
     [:maybe [:string {:max 120}]]]
    [:at {:optional true
          :x-display {:label "Counted at"
                      :help "The target's time field that places a row in the window — or transition:<action>, which counts that action's transitions from the history log."}}
     [:maybe [:string {:min 1 :max 60}]]]
    [:window_seconds {:optional true
                      :x-display {:label "Window, in seconds"
                                  :help "How far back the number reads; at most thirty days."}}
     [:maybe [:int {:min 1}]]]
    [:buckets {:optional true
               :x-display {:label "Buckets"
                           :help "How many equal pieces the window splits into for the sparkline; at most 60."}}
     [:maybe [:int {:min 1}]]]]])

(defn- slot-entry
  "One [:key props schema] entry of a slot form: the shared prose,
  plus whatever this surface adds of its own (an optional marker, a
  sort key, a filter grammar, a ref's target kind)."
  [k extra form]
  [k (merge (get slot-prose k) extra) form])

(def ^:private slot-input
  [:map
   (slot-entry :label {} [:string {:min 1 :max 60}])
   (slot-entry :target {} [:string {:min 1 :max 60}])
   (slot-entry :where {:optional true} [:maybe [:string {:max 500}]])
   (slot-entry :view {:optional true} [:maybe [:string {:max 80}]])
   (slot-entry :seat {:optional true} [:maybe [:int {:min 0}]])
   (slot-entry :measure {:optional true} measure-form)])

(defresource dashboard-slot
  {:kind :dashboard_slot
   :plural "dashboard_slots"
   :purpose {:what "One panel of a dashboard: a target kind, a filter in that kind's own grammar and, if named, one of its views."
             :when "Add one to a dashboard to watch one more collection; it is an owned part of its dashboard."
             :not [{:kind :dashboard
                    :why "The dashboard is the page; a slot is one panel on it."}]}
   :nav :secondary
   :states [:active :removed]
   :initial :active
   :terminal #{}
   :summary "{data.label} · {data.target} · {state}"
   ;; a panel names itself by its own heading — without this every ref
   ;; picker, card and link badge falls back to the raw id
   :label-template "{data.label}"
   :schema [:map
            (slot-entry :dashboard_id {:kind :dashboard :label :dashboard_label
                                       :filter #{:eq} :pick {:state "active"}}
                        :waymark/ref)
            [:dashboard_label {:optional true} [:maybe [:string {:max 200}]]]
            (slot-entry :label {:sort :default} [:string {:min 1 :max 60}])
            (slot-entry :target {:filter #{:eq}} [:string {:min 1 :max 60}])
            (slot-entry :where {:optional true} [:maybe [:string {:max 500}]])
            (slot-entry :view {:optional true} [:maybe [:string {:max 80}]])
            (slot-entry :seat {:optional true} [:maybe [:int {:min 0}]])
            (slot-entry :measure {:optional true} measure-form)]
   ;; the client states the ask; the dashboard label is the engine's
   ;; ref-label pass
   :create-schema [:map
                   (slot-entry :dashboard_id {:kind :dashboard
                                              :pick {:state "active"}}
                               :waymark/ref)
                   (slot-entry :label {} [:string {:min 1 :max 60}])
                   (slot-entry :target {} [:string {:min 1 :max 60}])
                   (slot-entry :where {:optional true} [:maybe [:string {:max 500}]])
                   (slot-entry :view {:optional true} [:maybe [:string {:max 80}]])
                   (slot-entry :seat {:optional true} [:maybe [:int {:min 0}]])
                   (slot-entry :measure {:optional true} measure-form)]
   :filterable {:state #{:eq :in}}
   :create-guards [slot-composes-declared-primitives label-states-no-target]
   :actions
   {:revise {:from #{:active} :to :active
             :input slot-input
             :edit {:prefill [:label :target :where :view :seat :measure]}
             :record true
             :guards [slot-composes-declared-primitives label-states-no-target]
             :safety {:idempotent true :reversible false :confirm false}
             :handler apply-slot
             :display {:label "Revise" :order 1
                       :description "Rewrite this slot's whole authored surface — the write gate re-judges it against the target's declaration"}}
    :remove {:from #{:active} :to :removed :undo :restore
             :safety {:idempotent true :confirm false}
             :display {:label "Remove" :style :danger :order 8
                       :description "Take this panel off its dashboard — restore brings it back"}}
    :restore {:from #{:removed} :to :active :undo :remove
              :safety {:idempotent true :confirm false}
              :display {:label "Restore" :order 1}}}})

(def resources
  "Both kinds, in registration order — the parent's :owns edge needs
  the child on the same engine, so an app opts into the pair."
  [dashboard dashboard-slot])
