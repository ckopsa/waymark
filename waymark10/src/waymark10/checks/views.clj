(ns waymark10.checks.views
  "The view battery: the rules of one :deck or :feed view map, judged
  against one kind's normalized rdef — :where expressibility, :card ⊆
  schema, the :deck queue rules and its countdown, a :feed's refusal
  of gestures. Moved out of waymark10.checks so that namespace stays
  under its ns-size entry (ci/ns-size-grandfather.edn); checks
  re-exports the public names and its check-views runs view-problems."
  (:require [clojure.string :as str]
            [waymark10.machine :as machine]
            [waymark10.schema :as schema]))

(set! *warn-on-reflection* true)

(defn- data-keys [r] (set (schema/entry-keys (:schema r))))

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

(defn- uncovered-input
  "The required input fields of action `a` that its :edit :prefill does
  not name — what a swipe, which sends only the prefill, could never
  fill (ticket 14fcb46c). A :prefill-fn's answer is the row's to give,
  so a door that declares one is judged when the swipe lands, not here."
  [a]
  (when (and (:input a) (not (get-in a [:edit :prefill-fn])))
    (let [covered (set (get-in a [:edit :prefill]))]
      (sort (for [[k {:keys [properties]}] (schema/entry-map (:input a))
                  :when (and (not (:optional properties))
                             (not (contains? covered k)))]
              k)))))

(defn deck-gesture-problems
  "One bound gesture of a :deck view. The action exists, it is
  reversible (a swipe is a snap judgment — every gesture must have an
  honest undo) unless the view declares a countdown (:commit
  {:after-seconds n}: the swipe only commits when n seconds pass
  without an Undo, so the undo is the wait), it departs from EVERY
  state the view's :where shows (no card the gesture refuses), and it
  lands OUTSIDE them (a triaged card leaves the deck — the queue
  drains itself), and its :edit :prefill covers every required input
  (a swipe has no form). Returns problem strings, empty when clean."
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
                        "must leave the queue")]))
          (into (when-some [uncovered (seq (uncovered-input a))]
                  [(str side " binds " aname ", whose required input "
                        (vec uncovered) " its :edit :prefill does not cover — "
                        "a swipe sends only the declared prefill; prefill "
                        "those fields or bind another action")])))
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
