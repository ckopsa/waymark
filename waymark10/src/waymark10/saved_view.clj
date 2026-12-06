(ns waymark10.saved-view
  "Saved views: the :views declaration promoted to a first-class kind
  (views as resources, waymark-rla). A developer declares a view once
  per deploy; a saved_view row is the same shape authored at RUNTIME —
  by a person or an agent — and everything a kind gets for free
  (storage, collection UI, forms, grants, events) comes with it. An
  app opts in by putting `saved-view` in its resources vector, exactly
  like any app kind; no engine magic.

  A saved view composes ONLY declared primitives — the target kind's
  filterable fields, its schema fields, its reversible actions — never
  new logic. The law that holds that line is the SAME battery the
  declaration-time check runs (waymark10.checks.views/view-problems), called
  here at write time through the ctx :rdef-of registry consult: create
  and revise refuse a view the target's own declaration would refuse.
  The collection surface (waymark10.server.collections) merges ACTIVE
  rows targeting a kind into that kind's envelope `views`
  advertisement, marked {:source \"saved\"} and carrying the row's own
  href, re-validating leniently — a view stranded by a redeploy is
  skipped with a warning there, and stays visible here for its owner
  to fix or retire.

  Field shape (all wire strings — the same tokens the collection
  grammar already speaks):
    :label      the human name the switcher chip wears
    :target     the viewed collection — kind name or plural
    :view_kind  \"deck\" | \"feed\"
    :where      filter params in the collection's own wire grammar
                (\"state=pending&owner=ana\", URL-encoded) — the exact
                string the filter bar already puts in the hash
    :card       the data-field subset a card shows
    :right/:left  deck gestures, naming declared reversible actions
    :description  why this slice exists

  Five of those are judged against a vocabulary only the RUNNING
  engine enumerates — the kinds it serves, one kind's fields, its
  actions, its filter grammar — and for as long as the schema kept
  quiet about it, every client drew a blank rectangle where a picker
  belonged and the human typed from memory. They now carry
  `:x-options` (waymark-8sg): the recipe a client follows to fetch the
  options, one hop, out of documents it already holds. The annotation
  ADVERTISES; `composes-declared-primitives` below is still the whole
  of the law, unchanged — which is why the widget offers rather than
  cages, and a token the source cannot list stays typeable.

  Lifecycle: active → retired, reversible both ways (:undo pairs).
  :clone forks a copy through the ctx :create door — the copy passes
  the same create gate, so a stale view cannot propagate."
  (:require [clojure.string :as str]
            [waymark10.checks.views :as views]
            [waymark10.guards :as g]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.stored-query :as sq]
            [waymark10.types :as t])
  (:import (java.net URLDecoder)
           (java.nio.charset StandardCharsets)))

(set! *warn-on-reflection* true)

(def kind
  "The saved_view kind keyword — the definite marker the collection
  surface checks registry membership against (never name-string
  matching)."
  :saved_view)

(def view-fields
  "The authored surface :revise overwrites wholesale — the same fields
  the write gate judges, so what is stored is exactly what was judged."
  [:label :target :view_kind :where :card :right :left :description])

(defn- decode ^String [^String s]
  (URLDecoder/decode s StandardCharsets/UTF_8))

(defn parse-where
  "The stored :where wire string (\"state=pending&owner=ana\",
  URL-encoded) as the {field-keyword wire-string} map the shared view
  validator and the envelope advertisement read. nil when blank; a
  malformed pair (no key) is dropped rather than crashed on — the
  validator judges what remains."
  [s]
  (when-not (str/blank? (str s))
    (not-empty
     (into {}
           (keep (fn [pair]
                   (let [[k v] (str/split pair #"=" 2)]
                     (when-not (str/blank? k)
                       [(keyword (decode k)) (decode (or v ""))]))))
           (str/split (str s) #"&")))))

(defn view-of
  "One saved_view row's data as the declared-view shape
  waymark10.checks.views/view-problems judges: {:kind :where :card :right
  :left}, keys absent when the row leaves them blank."
  [data]
  (let [blank->nil #(when-not (str/blank? (str %)) %)]
    (cond-> {:kind (keyword (str (:view_kind data)))}
      (parse-where (:where data)) (assoc :where (parse-where (:where data)))
      (seq (:card data)) (assoc :card (mapv keyword (:card data)))
      (blank->nil (:right data)) (assoc :right (keyword (:right data)))
      (blank->nil (:left data)) (assoc :left (keyword (:left data))))))

(defn problems
  "Every violation of one saved view's field set against the live
  registry: rdef-of is the ctx :rdef-of consult (kind token or plural
  → rdef). An unknown target is the one problem that precedes all
  others — there is no law to judge the rest against.

  A target on a peer, `{peer}~{kind}`, is a stored query
  (docs/spec-peering.md R-14.21): its :where is judged against the
  filters the peer publishes, read through find-rows (the ctx :find)."
  ([rdef-of data] (problems rdef-of nil data))
  ([rdef-of find-rows data]
   (if (sq/remote? (:target data))
     (sq/filter-problems (str (:target data))
                         (sq/published-filters find-rows (:target data))
                         (parse-where (:where data)))
     (if-some [trdef (when-not (str/blank? (str (:target data)))
                       (rdef-of (str (:target data))))]
       (views/view-problems trdef (view-of data))
       [(str "target " (pr-str (:target data))
             " names no kind this engine serves")]))))

(g/defguard composes-declared-primitives
  {:judges [:target :view_kind :where :card :right :left]
   :reads [:storage]
   :vars [:problems]
   :open "The law is the target kind's own declaration — filterable fields, schema fields, reversible actions; a refusal names each violation."
   :explain "This view does not compose the target's declared primitives: {problems}"}
  [_row inp ctx]
  (if-some [rdef-of (:rdef-of ctx)]
    (if-some [ps (seq (problems rdef-of (:find ctx) inp))]
      (t/deny {:vars {:problems (str/join "; " ps)}})
      (t/allow))
    ;; no registry in scope (a render probe): advertise optimistically —
    ;; the write path always carries the consult
    (t/allow)))

(defhandler apply-view
  [row inp _ctx]
  ;; the overwrite is wholesale over view-fields: an omitted optional
  ;; clears, so the stored fields are exactly the set the guard judged
  (update row :data
          (fn [d] (into d (map (fn [k] [k (get inp k)])) view-fields))))

(defhandler clone-view
  [row _inp ctx]
  ((:create ctx) kind
   (-> (select-keys (:data row) view-fields)
       (update :label (fn [l]
                        (let [l' (str l " (copy)")]
                          (subs l' 0 (min (count l') 60)))))))
  row)

(def description-example
  "Something to start from in the blank box (waymark-0ee's composition
  policy). An example is offered, never applied — the create door has
  no document to prefill from, so the placeholder is all a first-time
  author gets."
  "The chores nobody has claimed yet, so Sunday planning has one page.")

(def ^:private view-input
  ;; the authored surface, wearing the same prose the data schema wears
  ;; — one door's spelling is not a place the other may drift from
  [:map
   [:label {:x-display {:label "Name"
                        :help "The word the switcher chip wears — short enough to read on a phone."}}
    [:string {:min 1 :max 60}]]
   [:target {:x-options {:from :kinds}
             :x-display {:label "Target collection"
                         :help "The collection this view slices — one of the kinds this engine serves."}}
    [:string {:min 1 :max 60}]]
   [:view_kind {:x-display {:label "How it reads"
                            :choices {"deck" "Deck — one card at a time, swiped left or right"
                                      "feed" "Feed — a list read top to bottom"}}}
    [:enum "deck" "feed"]]
   [:where {:optional true
            :x-options {:from :filters :of :target :composes :query}
            :x-display {:label "Filter"
                        :help "The slice, in the collection's own filter grammar — state=pending&owner=ana. Every name left of an = is a filterable field of the target."
                        :raw true}}
    [:maybe [:string {:max 500}]]]
   [:card {:optional true
           :x-options {:from :fields :of :target :each true}
           :x-display {:label "Card fields"
                       :help "Which of the target's own data fields a card shows, in the order given."}}
    [:maybe [:vector [:string {:min 1 :max 60}]]]]
   [:right {:optional true
            :x-options {:from :actions :of :target}
            :x-display {:label "Right gesture"
                        :help "What a right swipe does to a deck card — one of the target's REVERSIBLE actions; a swipe is a snap judgment and owes a way back."}}
    [:maybe [:string {:min 1 :max 60}]]]
   [:left {:optional true
           :x-options {:from :actions :of :target}
           :x-display {:label "Left gesture"
                       :help "What a left swipe does — the right gesture's twin, and reversible for the same reason."}}
    [:maybe [:string {:min 1 :max 60}]]]
   [:description {:optional true
                  :examples [description-example]
                  :x-display {:widget "prose"
                              :label "Why this slice exists"
                              :help "A sentence for whoever finds this view later and wonders what it was for."}}
    [:maybe [:string {:max 280}]]]])

(defresource saved-view
  {:kind :saved_view
   :plural "saved_views"
   :purpose {:what "A collection view authored at runtime, composed only from what the target kind declares: its filters, fields and reversible doors."
             :when "Save one to give a filtered list of a kind a name; it shows beside the kind's declared views."
             :not [{:kind :dashboard
                    :why "A dashboard gathers several live collections on one page; a saved view is one list."}]}
   :nav :secondary
   :states [:active :retired]
   :initial :active
   :terminal #{}
   :summary "{data.label} · {data.view_kind} of {data.target} · {state}"
   :label-template "{data.label}"
   ;; no :create-schema, so THIS is the create form as well as the row
   ;; — which is why every entry carries its own prose and, where the
   ;; guard judges it against a vocabulary only the running engine
   ;; enumerates, its :x-options recipe (waymark-8sg)
   :schema [:map
            [:label {:sort :default
                     :x-display {:label "Name"
                                 :help "The word the switcher chip wears — short enough to read on a phone."}}
             [:string {:min 1 :max 60}]]
            [:target {:filter #{:eq}
                      :x-options {:from :kinds}
                      :x-display {:label "Target collection"
                                  :help "The collection this view slices — one of the kinds this engine serves."}}
             [:string {:min 1 :max 60}]]
            [:view_kind {:filter #{:eq}
                         :x-display {:label "How it reads"
                                     :choices {"deck" "Deck — one card at a time, swiped left or right"
                                               "feed" "Feed — a list read top to bottom"}}}
             [:enum "deck" "feed"]]
            [:where {:optional true
                     :x-options {:from :filters :of :target :composes :query}
                     :x-display {:label "Filter"
                                 :help "The slice, in the collection's own filter grammar — state=pending&owner=ana. Every name left of an = is a filterable field of the target."
                                 :raw true}}
             [:maybe [:string {:max 500}]]]
            [:card {:optional true
                    :x-options {:from :fields :of :target :each true}
                    :x-display {:label "Card fields"
                                :help "Which of the target's own data fields a card shows, in the order given."}}
             [:maybe [:vector [:string {:min 1 :max 60}]]]]
            [:right {:optional true
                     :x-options {:from :actions :of :target}
                     :x-display {:label "Right gesture"
                                 :help "What a right swipe does to a deck card — one of the target's REVERSIBLE actions; a swipe is a snap judgment and owes a way back."}}
             [:maybe [:string {:min 1 :max 60}]]]
            [:left {:optional true
                    :x-options {:from :actions :of :target}
                    :x-display {:label "Left gesture"
                                :help "What a left swipe does — the right gesture's twin, and reversible for the same reason."}}
             [:maybe [:string {:min 1 :max 60}]]]
            [:description {:optional true
                           :examples [description-example]
                           :x-display {:widget "prose"
                                       :label "Why this slice exists"
                                       :help "A sentence for whoever finds this view later and wonders what it was for."}}
             [:maybe [:string {:max 280}]]]]
   :filterable {:state #{:eq :in}}
   :create-guards [composes-declared-primitives]
   :actions
   {:revise {:from #{:active} :to :active
             :input view-input
             :edit {:prefill [:label :target :view_kind :where :card
                              :right :left :description]}
             ;; the overwrite writes the whole authored surface and is
             ;; non-reversible, so the log carries what was written
             :record true
             :guards [composes-declared-primitives]
             :safety {:idempotent true :reversible false :confirm false}
             :handler apply-view
             :display {:label "Revise" :order 1
                       :description "Rewrite this view's whole authored surface — the write gate re-judges it against the target's declaration"}}
    :clone {:from #{:active} :to :active
            :touches [{:kind :saved_view :action :create}]
            :safety {:idempotent false :reversible false :confirm false
                     :one-way "A clone the author thinks better of is one retire away — the original is untouched."}
            :handler clone-view
            :display {:label "Clone" :order 2
                      :description "Fork a copy of this view to revise independently"}}
    :retire {:from #{:active} :to :retired :undo :restore
             :safety {:idempotent true :confirm false}
             :display {:label "Retire" :style :danger :order 8
                       :description "Take this view off its collection's switcher — restore brings it back"}}
    :restore {:from #{:retired} :to :active :undo :retire
              :safety {:idempotent true :confirm false}
              :display {:label "Restore" :order 1}}}})
