(ns waymark10.usability-test
  "The usability battery (waymark-0ee; waymark-9u10's sixth; waymark-2hd0's
  seventh): seven policies, each proved twice — a declaration that earns the warning and reads the fix in
  it, and a compliant declaration the battery has nothing to say
  about. The silent case is the load-bearing one: a policy that
  cannot be satisfied is a policy nobody can act on."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.checks :as checks]
            [waymark10.dashboard :as dash]
            [waymark10.demand :as demand]
            [waymark10.guards :as g]
            [waymark10.saved-view :as sv]
            [waymark10.resource :as r]
            [waymark10.server.grants :as grants]
            [waymark10.server.members :as members]
            [waymark10.server.roles :as roles]
            [waymark10.schema :as schema]
            [waymark10.types :as t]
            [waymark10.usability :as u]))

(defn- warns
  "The battery's sentences for one declaration, filtered to a policy."
  [rmap policy]
  (filterv #(str/starts-with? % (str "[" policy "]"))
           (u/warnings (r/resource rmap))))

;; ── a compliant kind: the silence case, and the base every other
;;    fixture bends out of shape ──────────────────────────────────────

(def compliant
  {:kind :errand
   :nav :primary
   :states [:pending :done :dropped]
   :initial :pending
   :terminal #{}
   :summary "{data.title} · {state}"
   :label-template "{data.title}"
   :schema [:map
            [:title {:x-display {:label "What needs doing"
                                 :help "A few words the whole house reads."}}
             [:string {:min 1 :max 60}]]
            [:size {:x-display {:label "How big"
                                :choices {"small" "A few minutes"
                                          "big" "Half an afternoon"}}}
             [:enum "small" "big"]]]
   :views [{:name :triage :kind :deck :where {:state "pending"}
            :card [:title] :right :finish :left :drop}]
   :filterable {:state #{:eq :in}}
   :actions
   {:finish {:from #{:pending} :to :done :undo :reopen
             :safety {:idempotent true :confirm false}
             :display {:label "Done"}}
    :reopen {:from #{:done} :to :pending :undo :finish
             :safety {:idempotent true :confirm false}
             :display {:label "Reopen"}}
    :drop {:from #{:pending} :to :dropped :undo :reopen_dropped
           :safety {:idempotent true :confirm false}
           :display {:label "Not today"}}
    :reopen_dropped {:from #{:dropped} :to :pending :undo :drop
                     :safety {:idempotent true :confirm false}
                     :display {:label "Back on"}}}})

(deftest a-compliant-declaration-passes-silently
  (is (= [] (u/warnings (r/resource compliant)))))

(deftest the-composition-kinds-owe-nothing
  ;; waymark-8sg: the three kinds a family authors at RUNTIME were the
  ;; battery's own fix-list — 27 warnings, 16 of them effort-honesty
  ;; waiting on a spelling that did not exist. Pinned here so the
  ;; framework's own forms cannot quietly go back to blank rectangles.
  (doseq [rdef [sv/saved-view dash/dashboard dash/dashboard-slot]]
    (is (= [] (u/warnings rdef))
        (str (name (:kind rdef)) " must have nothing owing"))))

;; ── 1 · effort honesty ──────────────────────────────────────────────

(g/defguard machinery-only
  {:reads [:principal]
   :hide true
   :explain "The sync writes this; a person never does."}
  [_row _inp ctx]
  (if (= :system (get-in ctx [:principal :type])) (t/allow) (t/deny)))

(g/defguard names-a-declared-thing
  {:judges [:token]
   :vars []
   :open "The legal tokens are the registry's, one GET away."
   :explain "That is not a token this engine serves."}
  [_row _inp _ctx]
  (t/allow))

(deftest effort-honesty-warns-where-the-engine-could-have-offered-a-picker
  (let [ws (warns (assoc-in compliant [:actions :retitle]
                            {:from #{:pending} :to :pending
                             :input [:map [:token [:string {:max 60}]]]
                             :guards [names-a-declared-thing]
                             :safety {:idempotent true :reversible false :confirm false
                                      :one-way "A retitle is a retitle."}
                             :display {:label "Retitle"}})
                  "effort-honesty")]
    (is (= 1 (count ws)))
    (is (str/includes? (first ws) "action retitle field :token is free text"))
    (is (str/includes? (first ws) "names-a-declared-thing"))
    (is (str/includes? (first ws) ":enum")))

  (testing "the same field, offered as a choice, is silent"
    (is (= [] (warns (assoc-in compliant [:actions :retitle]
                               {:from #{:pending} :to :pending
                                :input [:map [:token [:enum "a" "b"]]]
                                :guards [names-a-declared-thing]
                                :safety {:idempotent true :reversible false :confirm false
                                          :one-way "A retitle is a retitle."}
                                :display {:label "Retitle"}})
                     "effort-honesty")))))

;; ── the runtime vocabulary the policy waited for (waymark-8sg) ──────
;; The warning always offered three fixes — an :enum, a :kind ref, or
;; "a vocabulary the schema can publish" — and the third one did not
;; exist, which is why the policy's first run produced a fix-list
;; nobody could clear. :x-options is that third fix: the field's legal
;; tokens named as a place, fetched at runtime, published as a recipe.

(deftest a-runtime-vocabulary-is-selection-not-recall
  (let [with-options
        (assoc-in compliant [:actions :retitle]
                  {:from #{:pending} :to :pending
                   :input [:map
                           [:target {:x-options {:from :kinds}
                                     :x-display {:label "Which collection"
                                                 :help "One this engine serves."}}
                            [:string {:max 60}]]
                           [:token {:x-options {:from :fields :of :target}
                                    :x-display {:label "Which field"
                                                :help "One of the target's own."}}
                            [:string {:max 60}]]]
                   :guards [names-a-declared-thing]
                   :safety {:idempotent true :reversible false :confirm false
                            :one-way "A retitle is a retitle."}
                   :display {:label "Retitle"}})]
    (is (= [] (warns with-options "effort-honesty")))

    (testing "and the recipe reaches the wire, one hop, resolved"
      (let [props (:properties
                   (schema/json-schema
                    (get-in (r/resource with-options)
                            [:actions :retitle :input])))]
        (is (= {:from "kinds"
                :href "/api/.well-known/waymark"
                :at ["kinds"]
                :note "every kind name this engine serves"}
               (get-in props [:target :x-options])))
        ;; the hole is RENAMED, never filled, at projection time: the
        ;; client resolves {target} against the form in front of the
        ;; person, so a recipe that arrived pre-filled would be a lie
        (is (= {:from "fields"
                :href "/api/schemas/{target}"
                :at ["properties"]
                :note "the data field names of the kind named in target"
                :of "target"}
               (get-in props [:token :x-options])))))

    (testing "the demand class stays honest — a typed field is still typing"
      (is (= "recall"
             (demand/field-class
              :token
              (get-in (schema/json-schema
                       (get-in (r/resource with-options)
                               [:actions :retitle :input]))
                      [:properties :token])
              #{}))))))

;; ── the vocabulary inside a list of entries (waymark-7rw) ────────────
;; A grant's scope is a LIST of entries, and the vocabulary belongs to
;; the entry's parts. The spelling needed nothing new — an item's
;; fields are each other's siblings — but the POLICY had to learn to
;; look one level in, or every annotated list stayed a warning.

(g/defguard names-declared-things-in-entries
  {:judges [:entries]
   :vars []
   :open "The legal tokens are the registry's, one GET away."
   :explain "One of those entries names something this engine does not serve."}
  [_row _inp _ctx]
  (t/allow))

(defn- with-entries [item-map]
  (assoc-in compliant [:actions :retitle]
            {:from #{:pending} :to :pending
             :input [:map
                     [:entries {:x-display {:label "Entries"
                                            :help "One per collection."}}
                      [:vector item-map]]]
             :guards [names-declared-things-in-entries]
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "A retitle is a retitle."}
             :display {:label "Retitle"}}))

(deftest a-list-whose-ITEMS-advertise-has-advertised
  (let [bare (with-entries [:map
                            [:target [:string {:max 60}]]
                            [:verbs [:vector [:string {:max 60}]]]])
        annotated (with-entries
                    [:map
                     [:target {:x-options {:from :kinds}} [:string {:max 60}]]
                     ;; :of resolves INSIDE the entry — target is this
                     ;; field's sibling, in the item a person is filling
                     [:verbs {:x-options {:from :actions :of :target :each true}}
                      [:vector [:string {:max 60}]]]])]
    (is (= 1 (count (warns bare "effort-honesty")))
        "a list of blank entries is still a blank rectangle")
    (is (= [] (warns annotated "effort-honesty"))
        "and the same list, with its item fields named, owes nothing")

    (testing "the recipe rides items.properties, where a client meets it"
      (let [items (get-in (schema/json-schema
                           (get-in (r/resource annotated)
                                   [:actions :retitle :input]))
                          [:properties :entries :items :properties])]
        (is (= {:from "kinds"
                :href "/api/.well-known/waymark"
                :at ["kinds"]
                :note "every kind name this engine serves"}
               (get-in items [:target :x-options])))
        (is (= ["resources" "{target}" "actions"]
               (get-in items [:verbs :x-options :at])))))))

;; …and a MAP that holds such a list is the same question one level out:
;; a member invite's `grant` is an object whose `scope` is the list.

(g/defguard names-declared-things-in-a-grant
  {:judges [:grant]
   :vars []
   :open "The legal tokens are the registry's, one GET away."
   :explain "That grant names something this engine does not serve."}
  [_row _inp _ctx]
  (t/allow))

(defn- with-grant [item-map]
  (assoc-in compliant [:actions :retitle]
            {:from #{:pending} :to :pending
             :input [:map
                     [:grant {:x-display {:label "Their grant"
                                          :help "Its scope, entry by entry."}}
                      [:maybe [:map
                               [:scope {:x-display {:label "What it opens"
                                                    :help "One entry per collection."}}
                                [:vector item-map]]]]]]
             :guards [names-declared-things-in-a-grant]
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "A retitle is a retitle."}
             :display {:label "Retitle"}}))

(deftest a-map-whose-PROPERTIES-advertise-has-advertised
  (is (seq (warns (with-grant [:map [:target [:string {:max 60}]]])
                  "effort-honesty"))
      "a map holding a list of blank entries is still a blank rectangle")
  (is (= [] (warns (with-grant [:map [:target {:x-options {:from :kinds}}
                                      [:string {:max 60}]]])
                   "effort-honesty"))
      "and the same map, with its list's item fields named, owes nothing"))

;; ── the narrowing: a guard that reads ROWS (waymark-7rw) ─────────────

(g/defguard the-name-is-not-taken
  {:judges [:token]
   :reads [:errand]                    ; its OWN kind: a collision test
   :open "The taken spellings are the collection, one query away."
   :explain "Something is already called that."}
  [_row _inp _ctx]
  (t/allow))

(deftest a-guard-that-judges-against-rows-is-not-withholding-a-schema
  ;; role's one-spelling and member's roles-registered, in miniature.
  ;; The rows behind such a guard are either the ILLEGAL answers (a
  ;; collision test) or answers no published schema can enumerate; in
  ;; neither case is there a picker to ask for, so the policy asks for
  ;; prose instead — which policy 2 already does.
  (is (= [] (warns (assoc-in compliant [:actions :retitle]
                             {:from #{:pending} :to :pending
                              :input [:map
                                      [:token {:x-display {:label "Name"
                                                           :help "A fresh one."}}
                                       [:string {:max 60}]]]
                              :guards [the-name-is-not-taken]
                              :safety {:idempotent true :reversible false
                                       :confirm false
                                       :one-way "A retitle is a retitle."}
                              :display {:label "Retitle"}})
                   "effort-honesty")))

  (testing "…while a guard reading only the world still owes a picker"
    (is (= 1 (count (warns (assoc-in compliant [:actions :retitle]
                                     {:from #{:pending} :to :pending
                                      :input [:map [:token [:string {:max 60}]]]
                                      :guards [names-a-declared-thing]
                                      :safety {:idempotent true :reversible false
                                               :confirm false
                                               :one-way "A retitle is a retitle."}
                                      :display {:label "Retitle"}})
                           "effort-honesty"))))))

(deftest the-access-kinds-owe-nothing
  ;; waymark-7rw's own pin, the composition kinds' precedent above: the
  ;; four kinds carrying the access story were 13 warnings on forms no
  ;; application author wrote, and the scope form is the one a person
  ;; meets while deciding whether to trust an agent.
  (doseq [rdef [grants/grant grants/approval-request
                roles/role members/member]]
    (is (= [] (u/warnings rdef))
        (str (name (:kind rdef)) " must have nothing owing"))))

;; ── 2 · mandatory display prose ─────────────────────────────────────

(deftest display-prose-warns-about-labels-hints-and-bare-enum-tokens
  (let [ws (warns (assoc-in compliant [:actions :note]
                            {:from #{:pending} :to :pending
                             :input [:map
                                     [:body [:string {:max 200}]]
                                     [:mood [:enum "glad" "grim"]]]
                             :safety {:idempotent true :reversible false :confirm false
                                      :one-way "A note is a note."}
                             :display {:label "Note"}})
                  "display-prose")]
    (is (= 2 (count ws)))
    (is (some #(and (str/includes? % "no :x-display :label on [:body :mood]")
                    (str/includes? % "no :help sentence on the typed demand(s) [:body]"))
              ws))
    (is (some #(str/includes? % "offers the enum(s) [:mood] as bare wire tokens")
              ws)))

  (testing "a hidden field is nobody's form"
    (is (= [] (warns (assoc-in compliant [:actions :note]
                               {:from #{:pending} :to :pending
                                :input [:map [:body {:x-display {:hidden true}}
                                              [:string {:max 200}]]]
                                :safety {:idempotent true :reversible false :confirm false
                                          :one-way "A note is a note."}
                                :display {:label "Note"}})
                     "display-prose"))))

  (testing "a concealed action owes a human nothing"
    (is (= [] (warns (assoc-in compliant [:actions :note]
                               {:from #{:pending} :to :pending
                                :input [:map [:body [:string {:max 200}]]]
                                :guards [machinery-only]
                                :safety {:idempotent true :reversible false :confirm false
                                          :one-way "A note is a note."}
                                :display {:label "Note"}})
                     "display-prose")))))

;; ── 3 · composition scaffolding ─────────────────────────────────────

(def ^:private prose-field
  [:map [:story {:x-display {:widget "prose"
                             :label "The story"
                             :help "As long as it needs to be."}}
         [:string {:max 4000}]]])

(deftest composition-scaffolding-warns-at-a-standing-start
  (let [ws (warns (assoc-in compliant [:actions :tell]
                            {:from #{:pending} :to :pending
                             :input prose-field
                             :record true
                             :safety {:idempotent true :reversible false :confirm false
                                      :one-way "Told is told."}
                             :display {:label "Tell it"}})
                  "composition-scaffolding")]
    (is (= 1 (count ws)))
    (is (str/includes? (first ws) "action tell demands composition in [:story]"))
    (is (str/includes? (first ws) ":examples")))

  (testing "an examples value is enough to start from"
    (is (= [] (warns (assoc-in compliant [:actions :tell]
                               {:from #{:pending} :to :pending
                                :input [:map
                                        [:story {:x-display
                                                 {:widget "prose"
                                                  :label "The story"
                                                  :help "As long as it needs."}
                                                 :examples ["We ran out of milk again."]}
                                         [:string {:max 4000}]]]
                                :record true
                                :safety {:idempotent true :reversible false :confirm false
                                         :one-way "Told is told."}
                                :display {:label "Tell it"}})
                     "composition-scaffolding")))))

;; ── 4 · gesture duties ──────────────────────────────────────────────

(deftest gesture-duties-warns-about-long-chips-and-heavy-swipes
  (testing "a chip that will not fit under a thumb"
    (let [ws (warns (assoc-in compliant [:actions :finish :display :label]
                              "Finish it and log the minutes")
                    "gesture-duties")]
      (is (= 1 (count ws)))
      (is (str/includes? (first ws) "view :triage binds :right to finish"))
      (is (str/includes? (first ws) "a word or two"))))

  (testing "a swipe that would collect a form"
    (let [ws (warns (-> compliant
                        (assoc-in [:actions :finish :input]
                                  [:map [:minutes [:int {:min 0}]]])
                        ;; prefilled, so the views check lets the swipe
                        ;; send it; the form still asks it, so it is recall
                        (assoc-in [:actions :finish :edit]
                                  {:prefill-fn (fn [_row _ctx] {:minutes 0})}))
                    "gesture-duties")]
      (is (= 1 (count ws)))
      (is (str/includes? (first ws) "whose demand is recall"))
      (is (str/includes? (first ws) "effort selection or less")))))

;; ── 5 · card completeness ───────────────────────────────────────────

(deftest card-completeness-warns-when-a-row-cannot-name-itself
  (let [ws (warns (dissoc compliant :label-template) "card-completeness")]
    (is (= 1 (count ws)))
    (is (str/includes? (first ws) ":primary-nav kind with no :label-template"))
    (is (str/includes? (first ws) "raw id")))

  (testing "a :name field is the label the engine defaults to"
    (is (= [] (warns (-> compliant
                         (dissoc :label-template)
                         (assoc :summary "{data.name} · {state}")
                         (assoc :schema [:map [:name [:string {:max 60}]]])
                         (dissoc :views))
                     "card-completeness"))))

  (testing "a :system kind is on nobody's nav"
    (is (= [] (warns (-> compliant (dissoc :label-template) (assoc :nav :system))
                     "card-completeness")))))

;; ── 6 · cheap reverses ──────────────────────────────────────────────

(g/defguard past-the-hour
  {:reads [:now]
   :explain "The hour has not struck."}
  [_row _inp _ctx]
  (t/allow))

(def ^:private tomb
  "compliant with finish's way back torn out: reopen gone, the :undo
  gone, and a :one-way sentence about meaning in its place — exactly
  decision.finish as it stood on the first planned Sunday. The deck
  view goes too, because a gesture bound to a one-way door is refused
  at declaration, not warned about."
  (-> compliant
      (dissoc :views)
      ;; done is now a non-terminal dead end, which check-reachability
      ;; refuses without this — the fail-fast gate is not the battery,
      ;; and the battery is what is under test here
      (assoc :allow-dead #{:done})
      (update :actions dissoc :reopen)
      (update-in [:actions :finish] dissoc :undo)
      (assoc-in [:actions :finish :safety]
                {:idempotent true :reversible false :confirm false
                 :one-way "Done is the record; a finished errand stays finished."})))

(deftest cheap-reverse-warns-when-a-costless-door-leads-nowhere
  ;; waymark-9u10: "if it costs nothing to undo, we should be able to
  ;; undo" — read off the declaration alone, the sentence notwithstanding
  (let [ws (warns tomb "cheap-reverse")]
    (is (= 1 (count ws)))
    (is (str/includes? (first ws) "action finish ends a row in done"))
    (is (str/includes? (first ws) "no door leads out of done"))
    (is (str/includes? (first ws) "Declare the honest reverse")))

  (testing "a declared tomb is the claim being questioned, not a reason"
    (let [ws (warns (assoc tomb :terminal #{:done}) "cheap-reverse")]
      (is (= 1 (count ws)))
      (is (str/includes? (first ws) "done, a declared tomb,"))))

  (testing "a handler makes the cost visible"
    (is (= [] (warns (assoc-in tomb [:actions :finish :handler]
                               (fn [row _inp _ctx] row))
                     "cheap-reverse"))))

  (testing "a door out — to anywhere the row can still be acted on — is a way back"
    (is (= [] (warns (assoc-in tomb [:actions :shelve]
                               {:from #{:done} :to :dropped
                                :safety {:idempotent true :reversible false
                                         :confirm false
                                         :one-way "Shelved; Back on returns it."}
                                :display {:label "Shelve"}})
                     "cheap-reverse"))))

  (testing "a :final sentence is the author's visible cost — an ending
            final on purpose, held honest by checks/check-final"
    (is (= [] (warns (assoc-in tomb [:actions :finish :safety :final]
                               "The errand's day is over; reopening would claim it never ran.")
                     "cheap-reverse"))))

  (testing "the clock's door is exempt — nobody undoes the time"
    (is (= [] (warns (assoc-in tomb [:actions :finish :guards] [past-the-hour])
                     "cheap-reverse"))))

  (testing "the compliant kind, with its pairs, has nothing owing"
    (is (= [] (warns compliant "cheap-reverse")))))

;; ── 7 · spelled by hand ─────────────────────────────────────────────

(defn- annotate-door
  "The compliant kind with one more self-loop that takes `input` — the
  door every case below bends."
  [input & [more]]
  (assoc-in compliant [:actions :annotate]
            (merge {:from #{:pending} :to :pending
                    :input input
                    :safety {:idempotent true :reversible false :confirm false
                             :one-way "A note is a note."}
                    :display {:label "Annotate"}}
                   more)))

(deftest spelled-by-hand-warns-where-only-a-json-box-could-ask
  (let [ws (warns (annotate-door
                   [:map
                    [:extras {:x-display {:label "Extras" :help "Anything else."}}
                     [:map-of :keyword :any]]
                    [:blob {:x-display {:label "Blob" :help "Whatever it is."}}
                     :any]
                    ;; a list of maps whose item carries an option recipe
                    ;; is ROWS since waymark-fp62.7.9: a row is a sub-form,
                    ;; so the recipe's hole answers from the row's own
                    ;; siblings and every row wears its own chips
                    [:rows {:x-display {:label "Rows" :help "Some rows."}}
                     [:vector [:map [:kind {:x-options {:from :kinds}
                                            :x-display {:label "Kind"}}
                                     :string]]]]
                    [:windows {:x-display {:label "Windows" :help "Start and end."}}
                     [:vector [:map
                               [:from {:x-display {:label "From"}} [:string {:min 5 :max 5}]]
                               [:to {:x-display {:label "To"}} [:string {:min 5 :max 5}]]]]]
                    [:tags {:x-display {:label "Tags" :help "A few words."}}
                     [:vector :string]]
                    [:when {:optional true :x-display {:label "When" :help "The day."}}
                     [:maybe :waymark/date]]])
                  "spelled-by-hand")]
    (is (= 1 (count ws)) "one sentence per door, every box listed")
    (is (str/includes? (first ws) "action annotate asks for [:extras :blob]")
        "the list of scalars, the date and both lists of labelled maps are forms; the two boxes are named")
    (is (str/includes? (first ws) "declare the keys as a nested :map")))

  (testing "a list of entries is rows of a sub-form, recipes and all
            (waymark-fp62.7.9) — the seat's scope is the case"
    (is (= [] (warns (annotate-door
                      [:map
                       [:scope {:x-display {:label "Scope" :help "The leash."}}
                        [:vector
                         [:map
                          [:kind {:x-options {:from :kinds}
                                  :x-display {:label "Kind"}}
                           [:string {:min 1 :max 64}]]
                          [:actions {:x-options {:from :actions :of :kind
                                                 :each true}
                                     :x-display {:label "Actions"}}
                           [:vector [:string {:min 1 :max 64}]]]
                          [:at_least {:optional true
                                      :x-display {:label "How many"}}
                           [:maybe [:int {:min 1}]]]]]]])
                     "spelled-by-hand"))
        "each item field is a widget of its own, the recipe's chips included"))

  (testing "one unformable item field is still a box, and the sentence
            on that field is still the waiver"
    (is (= 1 (count (warns (annotate-door
                            [:map
                             [:scope {:x-display {:label "Scope"
                                                  :help "The leash."}}
                              [:vector
                               [:map
                                [:kind {:x-display {:label "Kind"}} :string]
                                [:filter {:x-display {:label "Only rows"}}
                                 [:map-of :keyword :string]]]]]])
                           "spelled-by-hand")))
        "a map-of inside a row makes the whole list a box, as it does one level down")
    (is (= [] (warns (annotate-door
                      [:map
                       [:scope {:x-display {:label "Scope" :help "The leash."}}
                        [:vector
                         [:map
                          [:kind {:x-display {:label "Kind"}} :string]
                          [:filter {:x-display
                                    {:label "Only rows"
                                     :spelled-by-hand "The keys are the named kind's own field names."}}
                           [:map-of :keyword :string]]]]]])
                     "spelled-by-hand"))))

  (testing "a nested map with declared fields is a sub-form, not a box"
    (is (= [] (warns (annotate-door
                      [:map
                       [:launch {:x-display {:label "Launch" :help "What Go does."}}
                        [:map
                         [:type {:x-display {:label "What Go does"
                                             :choices {"href" "Opens a link"
                                                       "text" "Shows a note"}}}
                          [:enum "href" "text"]]
                         [:href {:optional true
                                 :x-display {:label "Link" :help "The address."}}
                          [:maybe [:string {:max 500}]]]]]])
                     "spelled-by-hand"))))

  (testing "the sentence that says why a person spells it is the waiver, at either level"
    (is (= [] (warns (annotate-door
                      [:map
                       [:data {:x-display {:label "Service data"
                                           :help "What the call takes."
                                           :spelled-by-hand "Whatever the Home Assistant service takes — only its documentation can spell the keys."}}
                        [:map-of :keyword :any]]
                       [:launch {:x-display {:label "Launch" :help "What Go does."}}
                        [:map
                         [:type {:x-display {:label "What Go does"
                                             :choices {"service" "Fires a service"}}}
                          [:enum "service"]]
                         [:data {:optional true
                                 :x-display {:label "Service data"
                                             :spelled-by-hand "Whatever the service takes."}}
                          [:maybe [:map-of :keyword :any]]]]]])
                     "spelled-by-hand")))
    (is (= 1 (count (warns (annotate-door
                            [:map
                             [:launch {:x-display {:label "Launch" :help "What Go does."}}
                              [:map
                               [:type {:x-display {:label "What Go does"
                                                   :choices {"service" "Fires a service"}}}
                                [:enum "service"]]
                               [:data {:optional true
                                       :x-display {:label "Service data"}}
                                [:maybe [:map-of :keyword :any]]]]]])
                           "spelled-by-hand")))
        "a nested box with no sentence makes the whole map a box"))

  (testing "a hidden field is nobody's form, and a concealed door owes a human nothing"
    (is (= [] (warns (annotate-door
                      [:map [:blob {:x-display {:label "Blob" :hidden true}} :any]])
                     "spelled-by-hand")))
    (is (= [] (warns (annotate-door
                      [:map [:blob {:x-display {:label "Blob"}} :any]]
                      {:guards [machinery-only]})
                     "spelled-by-hand")))))

(deftest display-prose-reaches-into-a-nested-map
  ;; waymark-2hd0: the sub-form renders each nested field under its
  ;; own label, so an unlabelled sub-field is the same bare token one
  ;; level down
  (let [ws (warns (annotate-door
                   [:map
                    [:launch {:x-display {:label "Launch" :help "What Go does."}}
                     [:map
                      [:type {:x-display {:label "What Go does"
                                          :choices {"href" "Opens a link"}}}
                       [:enum "href"]]
                      [:href {:optional true} [:maybe [:string {:max 500}]]]]]])
                  "display-prose")]
    (is (= 1 (count ws)))
    (is (str/includes? (first ws) "no :x-display :label on [:launch.href]"))))

;; ── 8 · remedies ────────────────────────────────────────────────────
;;
;; The eighth finding (waymark-fp62.2.1) is not in `policies`: whether
;; a dead end is still owed depends on the waiver list, which is one
;; file for every kind at once, so the check CLI prints it beside the
;; fence census. The prose is the battery's, and this is where it is
;; held to its sentence.

(def ^:private a-dead-end
  (g/guard {:name :nothing-to-be-done
            :explain "This errand cannot be finished today."
            :check (fn [_ _ _] (t/deny))}))

(def ^:private with-a-remedy
  (g/guard {:name :needs-a-list
            :explain "This errand cannot be finished today."
            :remedies [:errand/reopen]
            :check (fn [_ _ _] (t/deny))}))

(def ^:private with-an-open-sentence
  (g/guard {:name :nothing-opens-it
            :explain "This errand cannot be finished today."
            :open "No door opens it; the day has to turn over first."
            :check (fn [_ _ _] (t/deny))}))

(defn- errand-guarded [& gs]
  (r/resource (assoc-in compliant [:actions :finish :guards] (vec gs))))

(deftest remedies-warns-on-a-refusal-with-no-way-out
  ;; acceptance 1: the warning names the kind, the door and the guard
  (with-redefs [checks/waivers (delay [])]
    (let [ws (u/remedies (errand-guarded a-dead-end))]
      (is (= 1 (count ws)))
      (is (str/starts-with? (first ws) "[remedies] "))
      (is (str/includes? (first ws) "nothing-to-be-done") "the guard")
      (is (str/includes? (first ws) "errand") "the kind")
      (is (str/includes? (first ws) "action finish") "the door")
      (is (str/includes? (first ws) "This errand cannot be finished today.")
          "and the sentence the caller actually reads")
      (is (str/includes? (first ws) ":remedies"))
      (is (str/includes? (first ws) ":open")))))

(deftest remedies-is-silent-where-a-way-out-is-declared
  (with-redefs [checks/waivers (delay [])]
    (is (= [] (u/remedies (errand-guarded with-a-remedy))))
    (is (= [] (u/remedies (errand-guarded with-an-open-sentence))))
    (is (= [] (u/remedies (r/resource compliant)))
        "a kind with no guards owes nothing")))

(deftest a-waiver-silences-the-finding
  ;; acceptance 2, first half
  (with-redefs [checks/waivers
                (delay [{:guard :nothing-to-be-done :kind :errand
                         :bead "waymark-fp62.2"}])]
    (is (= [] (u/remedies (errand-guarded a-dead-end))))))

(deftest the-create-door-owes-the-way-out-too
  (with-redefs [checks/waivers (delay [])]
    (let [ws (u/remedies (r/resource (assoc compliant
                                            :create-guards [a-dead-end])))]
      (is (= 1 (count ws)))
      (is (str/includes? (first ws) "errand's create door")))))

(deftest the-finding-stays-out-of-the-battery
  ;; the seven are opinions about one declaration; this one is a fact
  ;; about the assembly, and the tally the check CLI reports must not
  ;; move under it.
  (with-redefs [checks/waivers (delay [])]
    (is (= [] (filterv #(str/starts-with? % "[remedies]")
                       (u/warnings (errand-guarded a-dead-end)))))))
