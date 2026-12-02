(ns waymark10.checks-test
  "One deliberately-broken declaration per check, refused by name, plus
  the green acceptance of the real fixtures. Every break is minimal:
  one thing changed from a valid base."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.checks :as checks]
            [waymark10.checks.views :as views]
            [waymark10.declare :as d]
            [waymark10.fixtures :as fx]
            [waymark10.guards :as g]
            [waymark10.resource :as r]
            [waymark10.schema :as schema]
            [waymark10.types :as t]))

;; ── the valid base and helpers ──────────────────────────────────────

(def base
  {:kind :thing
   :states [:open :closed]
   :initial :open
   :terminal #{:closed}
   :summary "{data.name} · {state}"
   :schema [:map [:name [:string {:max 100}]]]
   :actions {:close {:from #{:open} :to :closed
                     :safety {:idempotent true :reversible false :confirm false
                              :one-way "Closing is cheap."}}}})

(def close-action (get-in base [:actions :close]))

(defn- with-action [m aname a] (assoc-in m [:actions aname] a))

(defn- load-quietly
  "resource, with usability warnings kept off the test output."
  [m]
  (binding [*err* (java.io.StringWriter.)]
    (r/resource m)))

(defn- warnings-of [m] (:waymark10/warnings (meta (load-quietly m))))

(defn- breaks
  "Assert the declaration is refused by the named check."
  [check m]
  (try
    (load-quietly m)
    (is false (str "expected [" (name check) "] to refuse this declaration"))
    (catch clojure.lang.ExceptionInfo e
      (is (= check (:check (ex-data e))) (ex-message e)))))

(defn- warns [substr m]
  (let [ws (warnings-of m)]
    (is (some #(str/includes? % substr) ws)
        (str "expected a warning containing " (pr-str substr) " in " (pr-str ws)))))

;; guards the breaks lean on
(def judge-x
  (g/guard {:name :judge-x :judges [:x]
            :explain "{x} is not right."
            :check (fn [_ _ _] (t/allow))}))

(def judge-name
  (g/guard {:name :judge-name :judges [:name]
            :explain "{name} is not allowed."
            :check (fn [_ _ _] (t/allow))}))

(def mystery
  (g/guard {:name :mystery :judges [:name]
            :explain "{mystery} happened."
            :check (fn [_ _ _] (t/allow))}))

(def key-listed
  (g/guard {:name :key-listed :judges [:key]
            :accepts (fn [row] (mapv :key (get-in row [:data :parts])))
            :explain "{key} is not a part."}))

;; ── the base is green ───────────────────────────────────────────────

(deftest the-base-declaration-is-green
  (is (= [] (warnings-of base))))

;; ── one break per check, refused by name ────────────────────────────

(deftest tokens
  (breaks :tokens (assoc base :initial :nope)))

(deftest reachability
  (breaks :reachability (update base :states conj :limbo)))

(deftest terminal-no-exit
  (breaks :terminal-no-exit
          (with-action base :reopen
            {:from #{:closed} :to :open
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Reopening is cheap."}})))

(deftest reversible
  (breaks :reversible
          (with-action base :close
            (assoc close-action
                   :safety {:idempotent true :reversible true :confirm false}))))

(deftest one-way
  ;; the door must open from a non-initial state: leaving the initial
  ;; state closes on nothing, and self-loops re-do themselves
  (breaks :one-way
          (-> base
              (assoc :states [:open :mid :closed])
              (assoc :actions
                     {:advance {:from #{:open} :to :mid
                                :safety {:idempotent true :reversible false
                                         :confirm false
                                         :one-way "Advancing is cheap."}}
                      :finish {:from #{:mid} :to :closed
                               :safety {:idempotent true :reversible false
                                        :confirm false}}}))))

(deftest guard-declarations
  (breaks :guard-declarations
          (with-action base :close (assoc close-action :guards [judge-x]))))

(deftest guard-templates
  (breaks :guard-templates
          (with-action base :close
            (assoc close-action
                   :input [:map [:name [:string {:max 100}]]]
                   :guards [mystery]))))

(deftest create-guards
  (breaks :create-guards (assoc base :create-guards [judge-x])))

(deftest closure
  (breaks :closure
          (with-action base :close
            (assoc close-action
                   :input [:map [:name :string]]
                   :guards [judge-name]))))

(deftest handler-signatures
  (breaks :handler-signatures
          (with-action base :close (assoc close-action :handler "not-a-fn"))))

(deftest summary-template
  (breaks :summary-template (assoc base :summary "{bogus} thing")))

(deftest state-field
  (let [m (assoc base :schema [:map [:name [:string {:max 100}]]
                                    [:state [:string {:max 2}]]])]
    (breaks :state-field m)
    (try (load-quietly m)
         (catch clojure.lang.ExceptionInfo e
           (is (str/includes? (ex-message e)
                              "`state` is the row's lifecycle, so name the field another way (region, us_state)"))))))

(deftest waive-tokens
  (breaks :waive-tokens
          (with-action base :close (assoc close-action :waives #{:speed}))))

(deftest place
  (breaks :place
          (with-action base :close
            (assoc close-action
                   :place :parts
                   :input [:map [:key [:string {:max 20}]]]))))

(deftest edit
  (breaks :edit
          (with-action base :close
            (assoc close-action
                   :edit {:prefill [:nope]}
                   :input [:map [:name [:string {:max 100}]]]))))

(def pair-input
  [:map
   [:subject_kind [:string {:max 20}]]
   [:subject_id [:string {:max 40}]]])

(def pair-resolves
  (g/guard {:name :pair-resolves :judges [:subject_kind :subject_id]
            :resolves [:subject_kind :subject_id]
            :explain "{subject_id} is not a row."
            :check (fn [_ _ _] (t/allow))}))

(deftest resolvers
  ;; waymark-fp62.4.1.1: a kind-and-id pair is out of the dangling-ref
  ;; wall's reach, so the kind names the guard that resolves it.
  (let [point (fn [input guards]
                (with-action base :point
                  {:from #{:open} :to :open
                   :input input
                   :guards guards
                   :safety {:idempotent true :reversible false :confirm false}}))
        quiet? (fn [m] (not-any? #(str/includes? % "[resolves]") (warnings-of m)))]
    (testing "an unguarded pair warns, naming each field"
      (warns "action point field :subject_kind is half of a kind-and-id pair"
             (point pair-input []))
      (warns "action point field :subject_id is half of a kind-and-id pair"
             (point pair-input [])))
    (testing "a guard naming both in :resolves quiets it"
      (is (quiet? (point pair-input [pair-resolves]))))
    (testing "…on the create door too"
      (warns "the create door field :subject_kind"
             (assoc base :schema (into [:map [:name [:string {:max 100}]]]
                                       (rest pair-input)))))
    (testing "a typed ref is the wall's, not a pair"
      (is (quiet? (point [:map
                          [:subject_kind [:string {:max 20}]]
                          [:subject_id {:kind :thing} :waymark/ref]]
                         []))))))

(deftest ref-shape
  ;; waymark-fp62.7.8: :kind says the field holds the id of a row, and
  ;; every surface draws a picker from it. Three shapes can hold one.
  (testing "a ref, a nilable ref and a LIST of refs are all fine"
    (doseq [form [:waymark/ref
                  [:maybe :waymark/ref]
                  [:vector :waymark/ref]
                  [:maybe [:vector :waymark/ref]]]]
      (is (= [] (warnings-of
                 (assoc base :schema [:map
                                      [:name [:string {:max 100}]]
                                      [:held_for {:kind :thing} form]])))
          (pr-str form))))
  (testing "a field that holds no id is refused"
    (breaks :ref-shape
            (assoc base :schema [:map
                                 [:name [:string {:max 100}]]
                                 [:held_for {:kind :thing}
                                  [:vector [:string {:max 40}]]]])))
  (testing "…on an action's input too"
    (breaks :ref-shape
            (with-action base :close
              (assoc close-action
                     :input [:map [:into {:kind :thing} [:int {:min 0}]]])))))

(deftest ref-forms
  ;; 8ca09ba7: three x-ref forms read the target from the VALUE — a
  ;; principal, a typed address, and a kind named by a sibling field
  (let [with-field (fn [& entries]
                     (assoc base :schema (into [:map [:name [:string {:max 100}]]]
                                               entries)))]
    (testing "each form is accepted"
      (doseq [m [(with-field [:by {:x-ref {:principal true}} [:string {:max 100}]])
                 (with-field [:about {:x-ref {:address true}} [:string {:max 100}]])
                 (with-field [:target_kind [:string {:max 40}]]
                             [:target {:x-ref {:kind-from :target_kind}}
                              [:string {:max 100}]])]]
        (is (= [] (warnings-of m)) (pr-str (:schema m)))))
    (testing "the published x-ref carries the form, kind-from by name"
      (is (= {:kind-from "target_kind"}
             (get-in (schema/json-schema
                      [:map [:target_kind :string]
                       [:target {:x-ref {:kind-from :target_kind}} :string]])
                     [:properties :target :x-ref])))
      (is (= {:principal true}
             (get-in (schema/json-schema
                      [:map [:by {:x-ref {:principal true}} :string]])
                     [:properties :by :x-ref]))))
    (testing "kind-from must name a sibling of the same map"
      (breaks :ref-shape
              (with-field [:target {:x-ref {:kind-from :nowhere}} [:string {:max 100}]]))
      (breaks :ref-shape
              (with-field [:target {:x-ref {:kind-from :target}} [:string {:max 100}]])))
    (testing "an unknown form, and :kind beside :x-ref, are refused"
      (breaks :ref-shape
              (with-field [:by {:x-ref {:principal "yes"}} [:string {:max 100}]]))
      (breaks :ref-shape
              (with-field [:by {:kind :thing :x-ref {:principal true}} :waymark/ref])))))

(deftest faceted
  (breaks :faceted (assoc base :faceted [:name])))

(deftest computed
  (let [score {:schema :int :fn (fn [_row _ctx] 1)}
        with-score (assoc base :computed {:score score})]
    (testing "a well-formed computed field is green"
      (is (some? (load-quietly with-score))))
    (testing "a computed field names no schema field"
      (breaks :computed (assoc base :computed {:name score})))
    (testing "a computed field declares :fn and :schema"
      (breaks :computed (assoc base :computed {:score (dissoc score :fn)}))
      (breaks :computed (assoc base :computed {:score (dissoc score :schema)})))
    (testing ":reads? is an optional boolean"
      (is (some? (load-quietly (assoc base :computed {:score (assoc score :reads? true)}))))
      (breaks :computed (assoc base :computed {:score (assoc score :reads? "yes")})))
    (testing "a computed field is on no stored-row surface"
      (breaks :computed (assoc with-score :filterable {:score #{:eq}}))
      (breaks :computed (assoc with-score :sortable {:fields [:score]}))
      (breaks :computed (assoc with-score :faceted [:score]))
      (breaks :computed (assoc with-score :summary "{data.score} · {state}")))))

(deftest collection-doors
  (let [door {:summary "Count the things." :input [:map]
              :handler (fn [_eng _body _ctx] {:count 0})}]
    (testing "a door that declares its handler is green"
      (is (some? (load-quietly (assoc base :collection-doors {:tally door})))))
    (testing "a door with no handler is refused"
      (breaks :collection-doors
              (assoc base :collection-doors {:tally (dissoc door :handler)}))
      (breaks :collection-doors
              (assoc base :collection-doors {:tally (assoc door :handler :tally)})))
    (testing "the key is a map of maps"
      (breaks :collection-doors (assoc base :collection-doors [:tally]))
      (breaks :collection-doors (assoc base :collection-doors {:tally "count"})))
    (testing "a door named as an action of the kind is refused, naming both"
      (breaks :collection-doors (assoc base :collection-doors {:close door}))
      (doseq [taken [:create :query :worksheet]]
        (breaks :collection-doors (assoc base :collection-doors {taken door})))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"collection door :close shares its name with the action close"
           (load-quietly (assoc base :collection-doors {:close door})))))))

(deftest expected-age
  (testing "an age on a declared state is green"
    (is (some? (load-quietly (assoc base :expected-age {:open 3600})))))
  (testing "a state the kind does not declare is refused, by name"
    (breaks :expected-age (assoc base :expected-age {:opne 3600}))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #":expected-age names :opne, which is no state of this kind"
         (load-quietly (assoc base :expected-age {:opne 3600})))))
  (testing "an age is a positive integer of seconds"
    (doseq [seconds [0 -60 1.5 "3600" nil]]
      (breaks :expected-age (assoc base :expected-age {:open seconds}))))
  (testing "the key is a map"
    (breaks :expected-age (assoc base :expected-age [:open 3600]))))

(deftest oneof
  (breaks :oneof (assoc base :one-of {:naming {:arms {:a [:name] :b [:name]}}})))

;; ── :views — the deck-rule battery ──────────────────────────────────
;; A valid triage world: pending cards, each gesture reversible via
;; its :undo pair, each gesture draining the deck. Every refusal below
;; is this base with exactly one thing broken.

(def deck-base
  {:kind :ticket
   :states [:pending :approved :flagged]
   :initial :pending
   :terminal #{}
   :summary "{data.title} · {state}"
   :schema [:map [:title [:string {:min 1 :max 100}]]]
   :filterable {:state #{:eq :in}}
   :flow [[:pending :approve :approved {:undo :unapprove
                                        :display {:label "Approve"}}]
          [:approved :unapprove :pending {:undo :approve}]
          [:pending :flag :flagged {:undo :unflag
                                    :display {:label "Flag"}}]
          [:flagged :unflag :pending {:undo :flag}]]
   :views [{:name :triage :kind :deck :where {:state "pending"}
            :right :approve :left :flag
            :card [:title] :display {:label "Triage"}}
           {:name :review :kind :feed :where {:state "pending"}
            :display {:label "Review"}}]})

(defn- with-views [views] (assoc deck-base :views views))

(def triage-view (first (:views deck-base)))

(deftest a-deck-and-feed-declaration-is-green
  (is (= [] (warnings-of deck-base))))

(deftest views-refuse-a-duplicate-name
  (breaks :views (with-views [triage-view (assoc triage-view :kind :feed
                                                 :right nil :left nil)]))
  ;; and the honest spelling of the same collision
  (breaks :views (with-views [(assoc triage-view :name :same)
                              {:name :same :kind :feed}])))

(deftest views-refuse-a-nameless-view
  (breaks :views (with-views [(dissoc triage-view :name)])))

(deftest a-deck-gesture-must-name-a-declared-action
  (breaks :views (with-views [(assoc triage-view :right :bless)])))

(deftest a-deck-gesture-must-be-reversible
  ;; :discard has no :undo — a swipe with no honest reverse refuses
  (breaks :views
          (-> deck-base
              (assoc-in [:actions :discard]
                        {:from #{:pending} :to :flagged
                         :safety {:idempotent true :reversible false
                                  :confirm false
                                  :one-way "Discarding is acknowledged."}})
              (assoc :views [(assoc triage-view :left :discard)]))))

(def ^:private with-discard
  (assoc-in deck-base [:actions :discard]
            {:from #{:pending} :to :flagged
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Discarding is acknowledged."}}))

(deftest an-irreversible-deck-gesture-passes-with-a-countdown
  (testing "irreversible plus a countdown loads, and the view keeps it"
    (let [r (load-quietly
             (assoc with-discard :views
                    [(assoc triage-view :left :discard
                            :commit {:after-seconds 10})]))]
      (is (= {:after-seconds 10} (:commit (first (:views r)))))
      (is (= 10 (views/commit-seconds (first (:views r)))))))
  (testing "irreversible with no countdown is still refused"
    (breaks :views (assoc with-discard :views
                          [(assoc triage-view :left :discard)])))
  (testing "reversible gestures are unchanged, countdown or not"
    (is (some? (load-quietly deck-base)))
    (is (some? (load-quietly
                (with-views [(assoc triage-view
                                    :commit {:after-seconds 5})]))))))

(deftest a-deck-countdown-must-be-spelled-right
  (doseq [bad [{:after-seconds 0} {:after-seconds 61}
               {:after-seconds "10"} {:seconds 10} 10]]
    (testing (pr-str bad)
      (breaks :views (assoc with-discard :views
                            [(assoc triage-view :left :discard
                                    :commit bad)]))))
  (testing "a feed takes no countdown"
    (breaks :views (with-views [triage-view
                                {:name :review :kind :feed
                                 :where {:state "pending"}
                                 :commit {:after-seconds 10}}]))))

(deftest a-deck-requires-a-where
  (breaks :views (with-views [(dissoc triage-view :where)])))

(deftest a-deck-where-must-constrain-state
  (breaks :views
          (-> deck-base
              (assoc :schema [:map [:title [:string {:min 1 :max 100}]]
                              [:owner {:filter #{:eq}} [:string {:max 60}]]])
              (assoc :views [(assoc triage-view :where {:owner "ana"})]))))

(deftest a-deck-gesture-must-depart-from-every-where-state
  ;; the deck shows pending AND flagged, but :approve only departs
  ;; from pending — a card the gesture refuses
  (breaks :views
          (with-views [(assoc triage-view
                              :where {:state #{:pending :flagged}}
                              :left :unflag)])))

(deftest a-deck-gesture-must-leave-the-where-states
  ;; :touch is honestly reversible (its own undo) but lands back in
  ;; pending — the queue would never drain
  (breaks :views
          (-> deck-base
              (assoc-in [:actions :touch]
                        {:from #{:pending} :to :pending :undo :touch
                         :safety {:idempotent true :reversible true
                                  :confirm false}})
              (assoc :views [(assoc triage-view :right :touch)]))))

(deftest a-deck-gesture-must-have-its-required-input-prefilled
  ;; a swipe has no form: it sends the door's declared prefill and
  ;; nothing else (ticket 14fcb46c)
  (let [with-sign (fn [edit]
                    (-> deck-base
                        (assoc :schema [:map [:title [:string {:min 1 :max 100}]]
                                        [:note {:optional true} [:maybe [:string {:max 100}]]]])
                        (assoc-in [:actions :sign]
                                  (cond-> {:from #{:pending} :to :flagged
                                           :input [:map [:title [:string {:min 1 :max 100}]]
                                                   [:note [:string {:max 100}]]]
                                           :safety {:idempotent true :reversible false
                                                    :confirm false
                                                    :one-way "Signing is final."}}
                                    edit (assoc :edit edit)))
                        (assoc :views [(assoc triage-view :left :sign
                                              :commit {:after-seconds 10})])))]
    (testing "required input the prefill does not cover is refused, named"
      (try
        (load-quietly (with-sign {:prefill [:title]}))
        (is false "expected [views] to refuse an uncovered gesture input")
        (catch clojure.lang.ExceptionInfo e
          (is (= :views (:check (ex-data e))) (ex-message e))
          (is (str/includes? (ex-message e) "[:note]") (ex-message e))
          (is (not (str/includes? (ex-message e) ":title")) (ex-message e)))))
    (testing "no prefill at all names every required field"
      (breaks :views (with-sign nil)))
    (testing "a prefill that covers the input passes"
      (is (some? (load-quietly (with-sign {:prefill [:title :note]})))))
    (testing "an optional input field needs no prefill"
      ;; held_call's allow: `choice` is optional, its deck swipe sends none
      (is (some? (load-quietly
                  (assoc-in (with-sign {:prefill [:title]})
                            [:actions :sign :input]
                            [:map [:title [:string {:min 1 :max 100}]]
                             [:note {:optional true} [:string {:max 100}]]])))))))

(deftest a-view-card-names-schema-fields
  (breaks :views (with-views [(assoc triage-view :card [:title :priority])])))

(deftest a-view-where-is-an-expressible-filter
  ;; :title declares no filter ops — a view's where is an ordinary
  ;; filter the caller could have typed
  (breaks :views (with-views [{:name :mine :kind :feed
                               :where {:title "x"}}]))
  ;; and a state value that is not a state
  (breaks :views (with-views [(assoc triage-view
                                     :where {:state "nonexistent"})])))

(deftest a-deck-requires-both-gestures
  (breaks :views (with-views [(dissoc triage-view :left)])))

(deftest unique
  (breaks :unique (assoc base :unique [:name])))

(deftest links
  (breaks :links (assoc base :links [{:rel :self :badge :nope}])))

(deftest derived
  (breaks :derived
          (assoc base :derived {:score {:over [:nope] :expr '(var :nope)}})))

(deftest unless
  (breaks :unless
          (with-action base :close (assoc close-action :unless :nonexistent))))

(deftest renames
  (testing "a rename whose target reaches no declared state"
    (breaks :renames (assoc base :renames {:states {:draft :nowhere}})))
  (testing "a still-declared token cannot be renamed"
    (breaks :renames (assoc base :renames {:states {:open :closed}})))
  (testing "a chain that cycles reaches nothing"
    (breaks :renames (assoc base :renames {:states {:a :b, :b :a}})))
  (testing "an action rename to no declared action"
    (breaks :renames (assoc base :renames {:actions {:shut :nothing}})))
  (testing "an unknown rename surface"
    (breaks :renames (assoc base :renames {:columns {:a :b}})))
  (testing "a field retirement whose key is not a snake token"
    (breaks :renames (assoc base :renames {:fields {:LegacyKey nil}})))
  (testing "a retired field maps to nil, not to a new name"
    (breaks :renames (assoc base :renames {:fields {:legacy :name}})))
  (testing "a still-declared field cannot be retired"
    (breaks :renames (assoc base :renames {:fields {:name nil}})))
  (testing "a field retirement of an undeclared snake key passes"
    (is (some? (load-quietly (assoc base :renames {:fields {:legacy nil}})))))
  (testing "the chain resolves through retired intermediates"
    (is (some? (load-quietly
                (assoc base :renames {:states {:begun :started
                                               :started :open}
                                      :actions {:shut :close}}))))))

(deftest require-check
  (testing "a fact nobody derives"
    (breaks :require
            (with-action base :close
              (assoc close-action :guards [(g/require :blessed)]))))
  (testing "a non-bool derivation is not a gate"
    (breaks :require
            (-> base
                (assoc :schema [:map [:name [:string {:max 100}]] [:score :int]]
                       :derived {:score {:over [:name]
                                         :expr '(is-set (var :name))}})
                (with-action :close
                  (assoc close-action :guards [(g/require :score)]))))))

;; ── the warnings ────────────────────────────────────────────────────

(deftest handler-without-form-metadata-warns
  (warns "no stateable identity — declare it with defhandler"
         (with-action base :close
           (assoc close-action :handler (fn [row _ _] row)))))

(deftest edit-shaped-warns
  (warns "edit-shaped"
         (with-action base :touch
           {:from #{:open} :to :open
            :input [:map [:name [:string {:max 100}]]]
            :safety {:idempotent true :reversible false :confirm false}})))

(defn- touching
  "base with a touch action whose only input is the given field form —
  the minimal edit-shaped candidate."
  [field]
  (with-action base :touch
    {:from #{:open} :to :open
     :input (into [:map] [field])
     :safety {:idempotent true :reversible false :confirm false}}))

(defn- does-not-warn [substr m]
  (let [ws (warnings-of m)]
    (is (not-any? #(str/includes? % substr) ws)
        (str "expected NO warning containing " (pr-str substr)
             " in " (pr-str ws)))))

(deftest edit-shaped-warns-on-near-mirrors
  ;; data.name is [:string {:max 100}]. Each of these is the same field
  ;; wearing one ordinary bit of drift; strict = called them all
  ;; strangers and the nudge went silent (waymark-01f).
  (testing "an added :x-display label is presentation, not a new field"
    (warns "edit-shaped"
           (touching [:name {:x-display {:label "Name"}} [:string {:max 100}]])))
  (testing "a tightened constraint is the same field, narrower"
    (warns "edit-shaped" (touching [:name [:string {:max 20}]])))
  (testing "a :maybe wrapper is the same field, nullable"
    (warns "edit-shaped" (touching [:name [:maybe [:string {:max 100}]]])))
  (testing "an :optional wrapper is the same field, skippable"
    (warns "edit-shaped" (touching [:name {:optional true} [:string {:max 100}]])))
  (testing "all of it at once"
    (warns "edit-shaped"
           (touching [:name {:optional true :x-display {:label "Name"}}
                      [:maybe [:string {:max 20}]]]))))

(deftest edit-shaped-stays-quiet-on-strangers
  (testing "a field name the data schema never declares"
    (does-not-warn "edit-shaped" (touching [:note [:string {:max 100}]])))
  (testing "the same name over a different base type"
    (does-not-warn "edit-shaped" (touching [:name :int])))
  (testing "the same name and leaf, but a list where the document holds one"
    (does-not-warn "edit-shaped" (touching [:name [:vector [:string {:max 100}]]]))))

(deftest edit-shape-is-waivable
  ;; the looser rule sees name and shape, never emptiness: a door that
  ;; welds a FIRST value onto a blank field reads identically to one
  ;; rewriting an existing one (members/bind is the live case). The
  ;; waiver is how a declaration says which it is.
  (let [mirror [:name {:x-display {:label "Name"}} [:string {:max 100}]]]
    (testing "the near-mirror warns on its own"
      (warns "edit-shaped" (touching mirror)))
    (testing "and goes quiet when the action waives :edit-shape"
      (does-not-warn "edit-shaped"
                     (with-action base :touch
                       {:from #{:open} :to :open
                        :input (into [:map] [mirror])
                        :waives #{:edit-shape}
                        :safety {:idempotent true :reversible false
                                 :confirm false}})))
    (testing "and :edit-shape is a known token, not a typo the gate rejects"
      (does-not-warn "waives unknown"
                     (with-action base :touch
                       {:from #{:open} :to :open
                        :input (into [:map] [mirror])
                        :waives #{:edit-shape}
                        :safety {:idempotent true :reversible false
                                 :confirm false}})))))

(defn- restating
  "base holding name and note, with a restate action over the given
  input fields and :edit declaration."
  [fields edit]
  (with-action (assoc base :schema [:map
                                    [:name [:string {:max 100}]]
                                    [:note [:string {:max 100}]]])
    :restate
    {:from #{:open} :to :open
     :input (into [:map] fields)
     :edit edit
     :safety {:idempotent true :reversible false :confirm false}}))

(deftest prefill-covers-its-input
  (let [fields [[:name [:string {:max 100}]]
                [:note [:string {:max 100}]]]]
    (testing "a partial prefill warns, naming the fields it leaves out"
      (warns "[edit] action restate's prefill leaves out [:note]; a patch restate writes their defaults"
             (restating fields {:prefill [:name]})))
    (testing "a full prefill does not"
      (does-not-warn "prefill leaves out"
                     (restating fields {:prefill [:name :note]})))
    (testing ":prefill-partial true says the gap is meant"
      (does-not-warn "prefill leaves out"
                     (restating fields {:prefill [:name]
                                        :prefill-partial true})))
    (testing "patch is the restate's switch, never a field to prefill"
      (does-not-warn "prefill leaves out"
                     (restating (conj fields [:patch {:optional true} :boolean])
                                {:prefill [:name :note]})))))

(deftest prose-required-warns
  (warns "demands composition with no draft"
         (with-action base :annotate
           {:from #{:open} :to :open
            :input [:map [:body {:x-display {:widget "prose"}}
                          [:string {:max 8000}]]]
            :safety {:idempotent true :reversible false :confirm false}})))

(deftest altitude-warns
  (warns "re-asks the user to identify an item of data.parts"
         (-> base
             (assoc :schema [:map
                             [:name [:string {:max 100}]]
                             [:parts [:vector [:map [:key [:string {:max 20}]]]]]])
             (with-action :tag
               {:from #{:open} :to :open
                :input [:map [:key [:string {:max 20}]]]
                :guards [key-listed]
                :safety {:idempotent true :reversible false :confirm false}}))))

(deftest long-text-warns
  (warns "data.bio is a text field with no shape"
         (assoc base :schema [:map
                              [:name [:string {:max 100}]]
                              [:bio :string]])))

;; ── the runtime-vocabulary spelling (waymark-8sg) ───────────────────
;; A typo in :x-options is otherwise SILENT — the projection omits the
;; annotation, the picker never appears, and the field goes back to
;; being the blank rectangle the whole spelling exists to end. So the
;; check refuses all three ways of misspelling it.

(deftest options-refuse-a-source-this-engine-cannot-fetch
  (testing "an unknown :from"
    (breaks :options
            (assoc base :schema [:map
                                 [:name {:x-options {:from :everything}}
                                  [:string {:max 100}]]])))

  (testing "a relative source with nothing to be relative to"
    (breaks :options
            (assoc base :schema [:map
                                 [:name {:x-options {:from :fields}}
                                  [:string {:max 100}]]])))

  (testing ":of naming a field this form does not declare"
    (breaks :options
            (assoc base :schema [:map
                                 [:name {:x-options {:from :fields :of :nowhere}}
                                  [:string {:max 100}]]])))

  (testing "a composition grammar nobody speaks"
    (breaks :options
            (assoc base :schema [:map
                                 [:target [:string {:max 60}]]
                                 [:name {:x-options {:from :filters :of :target
                                                     :composes :sql}}
                                  [:string {:max 100}]]])))

  (testing "the spelling as it is meant to be written loads clean"
    (is (= [] (warnings-of
               (assoc base :schema
                      [:map
                       [:target {:x-options {:from :kinds}
                                 :x-display {:label "Target"
                                             :help "One of this engine's kinds."}}
                        [:string {:max 60}]]
                       [:name {:x-options {:from :fields :of :target :each true}
                               :x-display {:label "Fields"
                                           :help "Which of the target's fields."}}
                        [:string {:max 100}]]]))))))

;; ── item maps are surfaces of their own (waymark-7rw) ────────────────
;; A grant's scope is a vector of entries and the vocabulary belongs to
;; the entry's parts, so the recipe rides INSIDE the item map — where
;; the fields it interpolates from are each other's siblings. The :of
;; refusal is what keeps that honest: a hole naming a field one level
;; UP is one no client could fill from the entry in front of the
;; person, and it is refused exactly like any other stray :of.

(deftest options-inside-a-list-of-entries
  (testing "an item field may name a sibling of its own map"
    (is (= [] (warnings-of
               (assoc base :schema
                      [:map
                       [:name [:string {:max 100}]]
                       [:entries
                        [:vector
                         [:map
                          [:kind {:x-options {:from :kinds}
                                  :x-display {:label "Kind" :help "One kind."}}
                           [:string {:max 60}]]
                          [:actions {:x-options {:from :actions :of :kind
                                                 :each true}
                                     :x-display {:label "Actions"
                                                 :help "Its actions."}}
                           [:vector [:string {:max 60}]]]]]]])))))

  (testing "…and may not reach out of it"
    (breaks :options
            (assoc base :schema
                   [:map
                    [:kind [:string {:max 60}]]
                    [:entries
                     [:vector
                      [:map
                       [:names {:x-options {:from :fields :of :kind}}
                        [:vector [:string {:max 60}]]]]]]])))

  (testing "a misspelled source inside an item is refused like any other"
    (breaks :options
            (assoc base :schema
                   [:map
                    [:name [:string {:max 100}]]
                    [:entries
                     [:vector
                      [:map [:kind {:x-options {:from :everything}}
                             [:string {:max 60}]]]]]]))))

;; ── the acceptance: the real fixtures are green ─────────────────────

(deftest the-fixtures-load-with-zero-warnings
  (is (= :meal (:kind fx/meal)))
  (is (= [] (:waymark10/warnings (meta fx/meal))))
  (is (= :plan (:kind fx/plan)))
  (is (= [] (:waymark10/warnings (meta fx/plan)))))

(deftest final-excludes-a-way-back
  ;; waymark-9u10: :final says no door leads back out; a door that does
  ;; makes the sentence a lie, and a :final pasted on beside a quiet
  ;; restore door would silence the cheap-reverse policy for nothing
  (breaks :final
          (-> base
              (assoc :states [:open :closed])
              ;; closed is no tomb here, so terminal-no-exit stays quiet
              ;; and the refusal under test is :final's own
              (assoc :terminal #{})
              (assoc :actions
                     {:finish {:from #{:open} :to :closed
                               :safety {:idempotent true :reversible false
                                        :confirm false
                                        :final "Closing is final."}}
                      :reopen {:from #{:closed} :to :open
                               :safety {:idempotent true :reversible false
                                        :confirm false
                                        :one-way "Reopening is cheap."}}}))))

;; ── a nested map is a surface too (waymark-z8u4) ─────────────────────
;; A decision's launch is a sub-form of the create door, and its `from`
;; reads the row named by `subject` one level UP. The client resolves a
;; hole from inside a sub-form by the bare name at the top of the form
;; first, then among the sub-form's own siblings, so the check walks
;; nested maps as surfaces and lets an :of reach either level — and a
;; misspelling inside one is refused like any other.

(deftest options-inside-a-nested-map
  (let [prose (fn [label] {:label label :help (str label ", in a sentence.")})]
    (testing "a nested map's field may name a field of the form that holds it"
      (is (= [] (warnings-of
                 (assoc base :schema
                        [:map
                         [:name {:x-display (prose "Name")} [:string {:max 100}]]
                         [:subject {:x-display (prose "Subject")} [:string {:max 200}]]
                         [:launch {:optional true :x-display (prose "Launch")}
                          [:maybe [:map
                                   [:from {:x-options {:from :places :of :subject}
                                           :x-display (prose "From")}
                                    [:string {:max 80}]]]]]])))))
    (testing "…or its own sibling"
      (is (= [] (warnings-of
                 (assoc base :schema
                        [:map
                         [:name {:x-display (prose "Name")} [:string {:max 100}]]
                         [:launch {:x-display (prose "Launch")}
                          [:map
                           [:kind {:x-options {:from :kinds}
                                   :x-display (prose "Kind")}
                            [:string {:max 60}]]
                           [:verbs {:x-options {:from :actions :of :kind :each true}
                                    :x-display (prose "Verbs")}
                            [:vector [:string {:max 60}]]]]]])))))
    (testing "a misspelled source inside a nested map is refused like any other"
      (breaks :options
              (assoc base :schema
                     [:map
                      [:name [:string {:max 100}]]
                      [:launch [:map [:kind {:x-options {:from :everything}}
                                      [:string {:max 60}]]]]])))
    (testing "and an :of neither level declares is refused"
      (breaks :options
              (assoc base :schema
                     [:map
                      [:name [:string {:max 100}]]
                      [:launch [:map [:from {:x-options {:from :places :of :nowhere}}
                                      [:string {:max 80}]]]]])))))

(deftest the-places-source-projects-the-rows-own-address
  ;; the one source that answers out of a row: {of} stands at the head
  ;; of the href, renamed to the sibling holding the address, and the
  ;; row document /-/places behind it
  (is (= {:from "places"
          :of "subject"
          :href "{subject}/-/places"
          :at ["places"]
          :note "the places inside the row named in subject — its chapters, episodes or sections, spelled the way this field reads a place"}
         (schema/option-props {:x-options {:from :places :of :subject}}))))

;; ── the remedies census (waymark-fp62.2.1) ──────────────────────────
;;
;; A guard that refuses in words and names no way out is a dead end.
;; The census counts the fences, the waiver list carries the dead ends
;; that already existed, and the list only shrinks.

(def ^:private no-way-out
  (g/guard {:name :no-way-out
            :explain "This door is shut."
            :check (fn [_ _ _] (t/deny))}))

(def ^:private one-remedy
  (g/guard {:name :one-remedy
            :explain "This door is shut."
            :remedies [:thing/close]
            :check (fn [_ _ _] (t/deny))}))

(def ^:private says-open
  (g/guard {:name :says-open
            :explain "This door is shut."
            :open "No door opens it; the row ends here."
            :check (fn [_ _ _] (t/deny))}))

(def ^:private hidden-wall
  (g/guard {:name :hidden-wall
            :explain "This door is shut."
            :hide true
            :check (fn [_ _ _] (t/deny))}))

(def ^:private warns-only
  (g/guard {:name :warns-only
            :explain "This is unusual."
            :severity :warning
            :check (fn [_ _ _] (t/deny))}))

(defn- guarded
  "The valid base with these guards on its one door, normalized."
  [& gs]
  (load-quietly (with-action base :close (assoc close-action :guards (vec gs)))))

(defn- site
  "One guard site, spelled by hand for the predicates that take one."
  [guard]
  {:kind :thing :door :close :guard guard})

(deftest a-dead-end-is-a-refusal-with-no-way-out
  (testing "the two ways out"
    (is (checks/answered? one-remedy))
    (is (checks/answered? says-open))
    (is (not (checks/answered? no-way-out))))
  (testing "a refusal nobody reads owes nothing"
    (is (not (checks/speaks? hidden-wall)) "a hidden guard answers 404")
    (is (not (checks/speaks? warns-only)) "acknowledging IS the way out")
    (is (not (checks/dead-end? hidden-wall)))
    (is (not (checks/dead-end? warns-only))))
  (testing "explain and nothing else"
    (is (checks/dead-end? no-way-out))
    (is (not (checks/dead-end? one-remedy)))
    (is (not (checks/dead-end? says-open)))))

(deftest the-census-walks-both-arms-of-an-or
  ;; g/iter-leaves stops at an :any because an OR advertises nothing.
  ;; A refusal is the other question: evaluate hands back the denying
  ;; ARM, so the arm is what must carry the way out.
  (let [r (guarded (g/or no-way-out one-remedy))
        sites (checks/guard-sites r)]
    (is (= [:no-way-out :one-remedy] (mapv (comp :name :guard) sites)))
    (is (= [:thing] (distinct (map :kind sites))))
    (is (= [:close] (distinct (map :door sites))))))

(deftest the-create-door-is-a-guard-site
  (let [r (load-quietly (assoc base :create-guards [no-way-out]))
        sites (checks/guard-sites r)]
    (is (= [{:kind :thing :door :create :guard :no-way-out}]
           (mapv #(update % :guard :name) sites)))))

(deftest the-census-counts-the-fences
  (with-redefs [checks/waivers (delay [])]
    (let [c (checks/census [(guarded no-way-out one-remedy says-open
                                     hidden-wall warns-only)])]
      (is (= 3 (:guards c)) "the hidden guard and the warning are not fences")
      (is (= 1 (:remedies c)))
      (is (= 1 (:open c)))
      (is (= 0 (:waived c)))
      (is (= [:no-way-out] (mapv (comp :name :guard) (:dead-ends c))))
      (is (= "guards 3, remedies 1, open 1, waived 0, dead ends 1"
             (checks/census-line c))))))

(deftest a-waiver-silences-one-dead-end
  (let [ws [{:guard :no-way-out :kind :thing :bead "waymark-fp62.2"}]]
    (with-redefs [checks/waivers (delay ws)]
      (let [c (checks/census [(guarded no-way-out)])]
        (is (= 1 (:waived c)))
        (is (= [] (:dead-ends c)))
        (is (= [] (:stale c)))
        (is (= [] (:unmatched c))))))
  (testing "a waiver on another kind waives nothing here"
    (with-redefs [checks/waivers
                  (delay [{:guard :no-way-out :kind :other
                           :bead "waymark-fp62.2"}])]
      (let [c (checks/census [(guarded no-way-out)])]
        (is (= 0 (:waived c)))
        (is (= [:no-way-out] (mapv (comp :name :guard) (:dead-ends c))))
        (is (= 1 (count (:unmatched c))))))))

(deftest an-unwaived-dead-end-is-a-remedy-error
  ;; a dead end that was only printed passed the gate, so a new one
  ;; landed unanswered; counted, it fails check-queue.
  (with-redefs [checks/waivers (delay [])]
    (let [c (checks/census [(guarded no-way-out)])]
      (is (= 1 (checks/remedy-error-count c [])))))
  (testing "a waived one is the old debt, and passes"
    (with-redefs [checks/waivers
                  (delay [{:guard :no-way-out :kind :thing
                           :bead "waymark-fp62.2"}])]
      (let [c (checks/census [(guarded no-way-out)])]
        (is (= 0 (checks/remedy-error-count c [])))))))

(deftest the-waiver-list-only-shrinks
  ;; acceptance 2: adding :remedies to a waived guard and keeping the
  ;; waiver fails check-queue.
  (let [ws [{:guard :one-remedy :kind :thing :bead "waymark-fp62.2"}]]
    (with-redefs [checks/waivers (delay ws)]
      (let [c (checks/census [(guarded one-remedy)])
            problems (checks/stale-waiver-problems c)]
        (is (= 1 (count (:stale c))))
        (is (= 1 (count problems)))
        (is (str/includes? (first problems) ":one-remedy"))
        (is (str/includes? (first problems) "waymark-fp62.2"))
        (is (str/includes? (first problems) "waives nothing any more"))))))

(deftest a-family-waiver-covers-a-builders-whole-family
  ;; g/require names itself require:<fact>, one guard per call site and
  ;; no declaration a list could enumerate. `site` is spelled by hand
  ;; here because a real g/require guard needs the derived fact this
  ;; base does not declare (check-require would refuse it first).
  (let [w {:family "require:" :bead "waymark-fp62.2"}]
    (is (checks/waives? w (site (g/require :all_days_covered))))
    (is (not (checks/waives? w (site no-way-out))))
    (testing "and it dies when its last member is answered"
      (with-redefs [checks/waivers (delay [w])]
        (let [answered (g/guard {:name (keyword "require:handled")
                                 :explain "The handled fact does not hold."
                                 :remedies [:thing/close]
                                 :check (fn [_ _ _] (t/deny))})
              c (checks/census [(guarded answered)])]
          (is (= 1 (count (:stale c))))
          (is (= 0 (:waived c))))))))

(deftest a-remedy-token-names-a-door-that-exists
  ;; acceptance 3
  (let [token (fn [tok]
                (g/guard {:name :points-somewhere
                          :explain "This door is shut."
                          :remedies [tok]
                          :check (fn [_ _ _] (t/deny))}))
        problems (fn [tok] (checks/remedy-token-problems [(guarded (token tok))]))]
    (testing "a declared door is silent"
      (is (= [] (problems :thing/close))))
    (testing "create is a door every kind serves and no kind lists"
      (is (= [] (problems :thing/create))))
    (testing "an action this kind does not declare"
      (let [[p :as ps] (problems :thing/vanish)]
        (is (= 1 (count ps)))
        (is (str/includes? p "thing/vanish"))
        (is (str/includes? p "no door of thing"))))
    (testing "a kind no declaration serves"
      (let [[p :as ps] (problems :ghost/close)]
        (is (= 1 (count ps)))
        (is (str/includes? p "the kind ghost"))))
    (testing "a token that is not :kind/action at all"
      (let [[p :as ps] (problems :close)]
        (is (= 1 (count ps)))
        (is (str/includes? p "is not a :kind/action token"))))))

(deftest the-shipped-waiver-list-reads
  ;; the file is data and the reader is the only gate it has: a typo
  ;; here would break every check-queue run at once.
  (let [ws @checks/waivers]
    (is (vector? ws))
    (is (seq ws))
    (is (every? #(or (keyword? (:guard %)) (string? (:family %))) ws))
    (is (every? #(and (string? (:bead %)) (not (str/blank? (:bead %)))) ws))
    (is (= (count ws) (count (distinct (map (juxt :guard :family :kind) ws))))
        "a waiver written twice is a waiver half-deleted")))

;; ── unref'd ids: principals and nested ids ──────────────────────────

(defn- unrefd
  "check-unref'd-ids over base with these fields added to its data,
  serving no kinds: only a principal name or an id beside a kind can
  flag."
  [& fields]
  (checks/check-unref'd-ids
   (load-quietly (update base :schema into fields)) #{}))

(defn- unrefd-refuses [& fields]
  (try
    (apply unrefd fields)
    (is false "expected [unref'd-ids] to refuse this declaration")
    (catch clojure.lang.ExceptionInfo e
      (is (= :unref'd-ids (:check (ex-data e))) (ex-message e))
      (ex-message e))))

(deftest unrefd-ids-a-principal-named-field
  (is (str/includes? (unrefd-refuses [:author [:string {:max 64}]])
                     "field :author (a principal)")))

(deftest unrefd-ids-a-by-field
  (is (str/includes? (unrefd-refuses [:approved_by [:maybe [:string {:max 64}]]])
                     "field :approved_by (a principal)")))

(deftest unrefd-ids-a-nested-door-author
  ;; two maps down: below where kind-surfaces stops
  (is (str/includes? (unrefd-refuses
                      [:call [:map [:door [:map [:author [:string {:max 64}]]]]]])
                     "data, call, door field :author")))

(deftest unrefd-ids-a-nested-id-beside-kind
  (is (str/includes? (unrefd-refuses
                      [:door [:map
                              [:kind [:string {:max 64}]]
                              [:id [:string {:max 64}]]]])
                     "data, door field :id (id beside kind)"))
  (testing "an id with no kind beside it is not judged"
    (is (nil? (unrefd [:door [:map [:id [:string {:max 64}]]]])))))

(deftest unrefd-ids-a-waiver-with-a-reason-passes
  (is (nil? (unrefd [:owner {:not-a-ref "The owner's display name."}
                     [:string {:max 64}]]))))

(deftest unrefd-ids-a-waiver-without-a-reason-is-refused
  (unrefd-refuses [:owner {:not-a-ref ""} [:string {:max 64}]])
  (unrefd-refuses [:owner {:not-a-ref true} [:string {:max 64}]]))

(deftest unrefd-ids-a-summary-that-prints-a-bare-id
  (let [over (fn [template & fields]
               (checks/summary-id-hits
                (load-quietly (-> base
                                  (update :schema into fields)
                                  (assoc :summary template)))))]
    (is (= ["summary field :place (an address, which the summary prints as a bare id)"]
           (over "{data.place} · {state}"
                 [:place {:x-ref {:address true}} [:string {:max 64}]])))
    (testing "a principal ref is one the renderer names"
      (is (empty? (over "{data.caller} · {state}"
                        [:caller {:x-ref {:principal true}} [:string {:max 64}]]))))
    (testing "a field that holds no ref is not judged"
      (is (empty? (checks/summary-id-hits (load-quietly base)))))))

;; ── measures' audit (docs/spec-measures.md §8) ──────────────────────

(def closed-on-time
  {:label "Things closed on time"
   :stat :rate
   :among "state=open,closed"
   :where '(<= (data :name) (data :name))
   :at :name
   :over '(weeks 4)})

(deftest measure-untold-asks-who-hears-a-miss
  (let [m (assoc base :measures {:closed_on_time closed-on-time})]
    (warns "[measure-untold] warning: measure closed_on_time names no seat to :tell" m)
    (warns "Name the seat that should hear a miss. Ask: Who should hear when Things closed on time misses its goal?" m))
  (testing "a measure that names its seat is told"
    (does-not-warn "[measure-untold]"
                   (assoc base :measures {:closed_on_time (assoc closed-on-time :tell :owner)}))))

(defn- goals-in-prose [description]
  (filter #(str/starts-with? % "[goal-in-prose]")
          (:waymark10/info
           (meta (load-quietly
                  (assoc-in base [:actions :close :display]
                            {:label "Close" :description description}))))))

(deftest goal-in-prose-asks-whether-a-stated-target-is-a-goal
  (is (= [(str "[goal-in-prose] info: the kind's prose states a target in words: \"under 8%\"."
               " Declare the measure and write the target as a goal row."
               " Ask: Is \"under 8%\" a goal the house should track?")]
         (goals-in-prose "Keep the no-show rate under 8%.")))
  (testing "within N days beside a share of rows"
    (is (= 1 (count (goals-in-prose "Most of orders ship within 3 days."))))
    (is (empty? (goals-in-prose "Close it within 3 days."))))
  (testing "a rate held to a number"
    (is (some #(str/includes? % "\"return rate\"")
              (goals-in-prose "Hold the return rate to 1 in 50."))))
  (testing "prose that states no target"
    (is (empty? (goals-in-prose "Closing is cheap.")))))

;; ── teams' audit (docs/spec-teams.md §9) ────────────────────────────

(defn- with-fields [& entries]
  (assoc base :schema (into [:map [:name [:string {:max 100}]]] entries)))

(defn- info-of [m] (:waymark10/info (meta (load-quietly m))))

(defn- held-close
  "m with its close door held by a (hold …) clause."
  [m clause]
  (assoc-in m [:actions :close :guards] [(d/sentence-guard :a-tap clause nil)]))

(def ^:private roled-therapist
  [:therapist {:optional true :kind :member :role "pt"} [:maybe :waymark/ref]])

(def ^:private bare-therapist
  [:therapist {:optional true :kind :member} [:maybe :waymark/ref]])

(deftest actor-in-prose-asks-who-the-person-is
  (let [m (with-fields [:signer {:optional true} [:maybe :string]])]
    (warns "[actor-in-prose] warning: field signer names a person by standing in words" m)
    (warns "Ask: Who is the signer, and what makes someone allowed to be one?" m))
  (testing "an enum that offers a crew"
    (warns "[actor-in-prose] warning: field assigned"
           (with-fields [:assigned {:optional true} [:maybe [:enum "crew_a" "crew_b"]]])))
  (testing "a kind note that names a standing"
    (warns "[actor-in-prose] warning: the kind's note names a carrier in words"
           (assoc base :display {:description "The carrier picks it up."})))
  (testing "a member ref that says who may be named"
    (does-not-warn "[actor-in-prose]" (with-fields roled-therapist))))

(deftest hold-unaddressed-asks-whose-tap
  (let [m (held-close (with-fields roled-therapist) (d/hold "A person allows it."))]
    (is (some #(str/includes? % (str "[hold-unaddressed] info: door close holds with no :by or :for :role,"
                                     " and the row names a therapist. Address it: :by (data :therapist)."
                                     " Ask: Whose tap should this wait for: yours, or the therapist's?"))
              (info-of m))
        (pr-str (info-of m))))
  (testing "an addressed hold"
    (is (not-any? #(str/starts-with? % "[hold-unaddressed]")
                  (info-of (held-close (with-fields roled-therapist)
                                       (d/hold "The therapist allows it." :by '(data :therapist)))))))
  (testing "a kind that names no one"
    (is (not-any? #(str/starts-with? % "[hold-unaddressed]")
                  (info-of (held-close base (d/hold "A person allows it.")))))))

(deftest approver-unroled-asks-who-may-approve
  (let [m (held-close (with-fields bare-therapist)
                      (d/hold "The therapist allows it." :by '(data :therapist)))]
    (warns "[approver-unroled] warning: door close holds for whoever therapist names, and therapist declares no :role or :in-team" m)
    (warns "Give therapist the role an approver must hold. Ask: Who is allowed to approve this, and what makes them allowed?" m))
  (testing "a roled addressee"
    (does-not-warn "[approver-unroled]"
                   (held-close (with-fields roled-therapist)
                               (d/hold "The therapist allows it." :by '(data :therapist)))))
  (testing "a hold that names the role itself"
    (does-not-warn "[approver-unroled]"
                   (held-close (with-fields bare-therapist)
                               (d/hold "The therapist allows it." :for :role "pt" :by '(data :therapist))))))

(deftest a-kind-that-says-who-its-people-are-has-no-teams-findings
  (let [m (held-close (with-fields roled-therapist)
                      (d/hold "The therapist allows it." :by '(data :therapist)))
        said (concat (warnings-of m) (info-of m))]
    (is (not-any? #(re-find #"^\[(actor-in-prose|hold-unaddressed|approver-unroled)\]" %) said)
        (pr-str said))))

;; ── a kind's :scope-default (docs/spec-teams.md §6) ─────────────────
;; the default an ask is offered and a bare entry is minted with must be
;; one the scope-filters guard accepts: :team-of over ONE unlisted ref
;; to a team or a member — never a plain field, never a list of refs

(deftest scope-default-names-one-unlisted-team-or-member-ref
  (testing "a plain field"
    (breaks :scope-default
            (assoc (with-fields [:crew [:string {:max 64}]])
                   :scope-default {:team-of {:field "crew"}})))
  (testing "a listed ref"
    (breaks :scope-default
            (assoc (with-fields [:crews {:kind :team} [:vector :waymark/ref]])
                   :scope-default {:team-of {:field "crews"}})))
  (testing "one unlisted team ref loads clean"
    (is (some? (load-quietly
                (assoc (with-fields [:crew {:kind :team} :waymark/ref])
                       :scope-default {:team-of {:field "crew"}}))))))
