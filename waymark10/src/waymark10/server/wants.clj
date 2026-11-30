(ns waymark10.server.wants
  "The want (docs/spec-wants.md §2-§5, build steps 1 and 2): whom it is for,
  the value it serves, its finish line, and each attempt made on it.

  A WANT IS THE PERSON'S. An agent may offer one (born `offered`); only
  its person's own tap pursues it. `pursue`, `decline`, `record`,
  `not_now`, `still_wanted` and `let_go` are the person's doors:
  `only-its-person` refuses every other
  principal, grant or no grant.

  THE ATTEMPTS ARE THE HOUSE'S. `arrange` appends one attempt and, in
  the same transaction, hands the person one invitation to `record` its
  result. The person records `started` or `missed` with a reason from a
  short fixed list (waymark10.wants). An invitation that expires
  unanswered makes the attempt `unrecorded`. Three misses in a row move
  the want to `asking`, where only `still_wanted` and `let_go` are open.

  THE NUDGE IS THE ONLY TELLING. `nudge` is a seat's door and the only
  way a want reaches its person: the consumer sends it through that
  member's own `notify`, so `notify.quiet` holds it for the digest. The
  caps (waymark10.wants/limits) refuse a third nudge on one want in a
  week and a second for one person in a day, naming when the next
  opens; the person's `not_now` holds every nudge until their date.

  ONE CONSUMER. It walks `finish` on every live want when anyone takes
  its finish door, and `lapse` when an attempt's invitation expires. It
  sends each nudge, and hands the person one `still_wanted` invitation
  when a want reaches the wall.

  NOTHING POINTS IN. The value and the hypothesis are addresses judged
  at write under the writer's grant, not typed refs, so the module
  stands alone: leaving it out moves no other kind (§11)."
  (:require [clojure.string :as str]
            [waymark10.declare :refer [defscenario]]
            [waymark10.guards :as g]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.server.consumers :as consumers]
            [waymark10.server.held-calls :as held-calls]
            [waymark10.server.invitations :as invitations]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store :as store]
            [waymark10.time :refer [instant-of]]
            [waymark10.types :as t]
            [waymark10.wants :as law])
  (:import (java.time Duration Instant)))

(set! *warn-on-reflection* true)

(def kind :want)

(def engine-actor
  "The system actor that finishes a want, marks an attempt unrecorded,
  and authors the invitation that asks for an attempt's result."
  (t/principal {:id "waymark10-wants" :type :system
                :display "Wants"}))

;; ── guards ──────────────────────────────────────────────────────────────────

(defn- principal-id [ctx]
  (str (get-in ctx [:principal :id])))

(defn- engine? [ctx]
  (= :system (:type (:principal ctx))))

(defn- its-person? [row ctx]
  (and (not= :agent (:type (:principal ctx)))
       (= (str (get-in row [:data :person])) (principal-id ctx))))

(g/defguard only-its-person
  {:reads [:principal]
   :open "The wall is about who: the person this want is for takes this door, and no grant or field of this door makes anyone else that person."
   :explain "Only the person this want is for takes this door. An agent never takes it for them, grant or no grant."}
  [row _inp ctx]
  (if (its-person? row ctx) (t/allow) (t/deny)))

(g/defguard the-offerer-withdraws
  {:reads [:principal]
   :open "The wall is about who: the agent that offered the want withdraws it, and its person declines it."
   :explain "Only the one that offered this want withdraws it; the person it is for declines it instead."}
  [row _inp ctx]
  (if (= (str (get-in row [:data :offered_by])) (principal-id ctx))
    (t/allow)
    (t/deny)))

(g/defguard the-engine-moves-it
  {:reads [:principal]
   :hide true
   :explain "The engine finishes a want when its finish door is taken, and marks an attempt unrecorded when its invitation expires; no hand at the wire does."}
  [_row _inp ctx]
  (if (engine? ctx) (t/allow) (t/deny)))

(g/defguard one-attempt-at-a-time
  {:vars [:cap]
   :open "Wait for the person to record how the open attempt went, or for its invitation to expire; then arrange the next."
   :explain "A want holds one open attempt at a time, and at most {cap} in all."}
  [row _inp _ctx]
  (let [attempts (get-in row [:data :attempts])
        cap (:attempts-max law/limits)]
    (if (or (law/open-attempt attempts) (>= (count attempts) (long cap)))
      (t/deny {:vars {:cap cap}})
      (t/allow))))

;; It judges the result, not the row alone: an invitation for `record` is
;; authored while `arrange` is still writing the attempt it asks about.
(g/defguard an-attempt-is-open
  {:judges [:result]
   :open "Arrange an attempt first; a result is recorded on the open one."
   :explain "A result is recorded on the attempt that is open, and this want has none open."}
  [row _inp _ctx]
  (if (law/open-attempt (get-in row [:data :attempts])) (t/allow) (t/deny)))

(g/defguard the-reason-fits-the-result
  {:judges [:result :reason :words]
   :vars [:problem]
   :open "Pick the reason from the list for that result; something_else takes a few words."
   :explain "A result carries one reason from its own short list: {problem}"}
  [_row inp _ctx]
  (if-some [problem (law/reason-problem (:result inp) (:reason inp) (:words inp))]
    (t/deny {:vars {:problem problem}})
    (t/allow)))

(defn- address-id
  "`value/<id>` → the id, when the address names kind `k`; nil else."
  [s k]
  (let [[_ named id] (re-matches #"([a-z_]+)/([^/?#\s]+)" (str/trim (str s)))]
    (when (= named (name k)) id)))

(defn- unreadable?
  "Whether the writer's own grant cannot read row `id` of kind `k`. A
  kind this engine does not serve reads as nothing."
  [k id ctx]
  (let [p (:principal ctx)
        gr (:grant ctx)]
    (or (nil? id)
        (and (some? gr) (not ((:row? gr) k id)))
        (and (nil? gr) (= :agent (:type p)))
        (nil? (try ((:read ctx) k id) (catch Exception _ nil))))))

(g/defguard the-value-is-readable
  {:judges [:value]
   :reads [:principal :grant :storage]
   :vars [:value]
   :open "Name a value you can read, as value/<id>. A want reads its value and never writes it."
   :explain "A want serves a value the person declared; {value} is not one you can read."}
  [_row inp ctx]
  (if (and (some? (:read ctx))
           (unreadable? :value (address-id (:value inp) :value) ctx))
    (t/deny {:vars {:value (str (:value inp))}})
    (t/allow)))

(g/defguard the-hypothesis-is-readable
  {:judges [:hypothesis]
   :reads [:principal :grant :storage]
   :vars [:hypothesis]
   :open "Name a hypothesis you can read, as hypothesis/<id>, or leave it empty."
   :explain "A want's results feed a belief you can read; {hypothesis} is not one."}
  [_row inp ctx]
  (let [h (some-> (:hypothesis inp) str str/trim not-empty)]
    (if (and h (some? (:read ctx))
             (unreadable? :hypothesis (address-id h :hypothesis) ctx))
      (t/deny {:vars {:hypothesis h}})
      (t/allow))))

(defn- text [x]
  (some-> x str str/trim not-empty))

(g/defguard the-finish-is-a-door
  {:judges [:finish_self :finish_action :finish_note]
   :reads [:principal :grant :storage]
   :vars [:problem]
   :open "Name the finish as a row you can see, /api/<plural>/<id>, and a door of it, or say it in finish_note when no row can."
   :explain "A want's finish line is a door on a row, the way a quest names its goal, or one sentence: {problem}"}
  [_row inp ctx]
  (let [self (text (:finish_self inp))
        action (text (:finish_action inp))
        problem (cond
                  (and (nil? self) (nil? action))
                  (when (nil? (text (:finish_note inp)))
                    "name a row and its door, or say it in finish_note.")

                  (or (nil? self) (nil? action))
                  "a finish row needs its door, and a door needs its row."

                  ;; no registry in scope (a render probe): the write path carries it
                  (nil? (:rdef-of ctx)) nil

                  :else
                  (invitations/sight-problem {:self self :action action} ctx))]
    (if problem
      (t/deny {:vars {:problem problem}})
      (t/allow))))

;; ── handlers ────────────────────────────────────────────────────────────────────

(defn- now-of ^Instant [ctx]
  (or (:now ctx) (Instant/now)))

(defn- born
  "The birth stamps, from the actor and never from the body: the
  person's own create is born `asked` and pursued, anyone else's is
  `offered` and waits for the person's tap."
  [row ctx]
  (let [p (:principal ctx)
        own? (its-person? row ctx)]
    (cond-> (-> row
                (assoc :state (if own? :pursued :offered))
                (update :data assoc
                        :born (if own? "asked" "offered")
                        :attempts []
                        :misses 0
                        :taps (if own? 1 0)))
      own? (assoc-in [:data :pursued_at] (now-of ctx))
      (not own?) (assoc-in [:data :offered_by] (str (:id p))))))

(defn- tapped
  "One more of the person's own transitions on this want (§7)."
  [row]
  (update-in row [:data :taps] #(inc (long (or % 0)))))

(defn- ended [row how ctx]
  (update row :data assoc :ended_by how :ended_at (now-of ctx)))

(defhandler pursue-it [row _inp ctx]
  (-> (tapped row)
      (assoc-in [:data :pursued_at] (now-of ctx))))

(defhandler decline-it [row _inp ctx]
  (-> (tapped row) (ended "declined" ctx)))

(defhandler withdraw-it [row _inp ctx]
  (ended row "withdrawn" ctx))

(defhandler let-go [row _inp ctx]
  (-> (tapped row) (ended "no_longer_wanted" ctx)))

(defhandler finish-it [row _inp ctx]
  (ended row "finished" ctx))

(defn- self-of [row]
  (str "/api/wants/" (:id row)))

(defn- invitation-for!
  "The one tap that asks for this attempt's result (§4), authored by the
  engine through the invitation kind's own create, in this transaction.
  → its id, or nil where no create door is in scope."
  [row ^Instant at arranged ctx]
  (when-some [create (:create ctx)]
    (let [days (long (get-in law/limits [:record-expires :days]))]
      (some-> (create invitations/kind
                      {:subject (str (get-in row [:data :person]))
                       :self (self-of row)
                       :action "record"
                       :fields ["result" "reason" "words"]
                       :note arranged
                       :suggest {:result "started"}
                       :expires_at (str (.plus at (Duration/ofDays days)))}
                      {:as engine-actor})
              (get-in [:row :id])
              str))))

(defhandler arrange-it [row inp ctx]
  (let [attempts (vec (get-in row [:data :attempts]))
        at (or (instant-of (:at inp)) (now-of ctx))
        arranged (str (:arranged inp))
        invitation (invitation-for! row at arranged ctx)]
    (assoc-in row [:data :attempts]
              (conj attempts
                    (cond-> {:n (inc (count attempts))
                             :at (str at)
                             :arranged arranged
                             :change (or (some-> (:change inp) name) "same")}
                      invitation (assoc :invitation invitation))))))

(defn- settled
  "The open attempt given `result` and `entry`, the misses after it, and
  the state the want lands in: `asking` at the wall, else `pursued`."
  [row result entry ctx]
  (let [attempts (vec (get-in row [:data :attempts]))
        i (dec (count attempts))
        misses (law/misses-after (get-in row [:data :misses]) result)]
    (cond-> (-> row
                (assoc-in [:data :attempts i]
                          (merge (nth attempts i) entry {:result result}))
                (assoc-in [:data :misses] misses)
                (assoc :state (if (law/walled? misses) :asking :pursued)))
      (= "started" result) (assoc-in [:data :moved_at] (now-of ctx)))))

(defhandler record-it [row inp ctx]
  (let [words (text (:words inp))]
    (-> row
        (settled (name (:result inp))
                 (cond-> {:reason (name (:reason inp))
                          :said_by (principal-id ctx)
                          :said_at (str (now-of ctx))}
                   words (assoc :words words))
                 ctx)
        tapped)))

(defhandler lapse-it [row inp ctx]
  (let [open (law/open-attempt (get-in row [:data :attempts]))]
    (if (and open (= (str (:invitation open)) (str (:invitation inp))))
      (settled row "unrecorded" {} ctx)
      (assoc row :state :pursued))))

;; ── the nudge, the caps, not now (§5) ────────────────────────────────────────

(def ^:private person-wants-cap
  "How many of one person's wants the per-person count reads."
  2000)

(defn- person-name [row ctx]
  (invitations/subject-name (get-in row [:data :person]) ctx))

(g/defguard a-nudge-waits-for-the-date
  {:reads [:storage]
   :vars [:person :date]
   :open "Wait for the date the person named; from then on the want may be brought to them again."
   :explain "{person} said not now: nothing is brought to them before {date}."}
  [row _inp ctx]
  (let [d (get-in row [:data :held_until])]
    (if (law/held? d (now-of ctx))
      (t/deny {:vars {:person (person-name row ctx) :date (str d)}})
      (t/allow))))

(g/defguard twice-a-week-for-a-want
  {:reads [:storage]
   :vars [:person :instant]
   :open "Wait until the next nudge opens. The cap is law: no row, seat or charter restates it."
   :explain "This want was already brought to {person} twice this week; the next nudge opens {instant}."}
  [row _inp ctx]
  (if-some [at (law/next-nudge (:nudges-per-want law/limits)
                               (get-in row [:data :nudges]) (now-of ctx))]
    (t/deny {:vars {:person (person-name row ctx) :instant (str at)}})
    (t/allow)))

(defn- the-persons-nudges
  "Every nudge on any want of this row's person, this row's own included."
  [row ctx]
  (let [p (str (get-in row [:data :person]))
        others (when-some [find-rows (:find ctx)]
                 (try (find-rows kind {:person p} {:limit person-wants-cap})
                      (catch Exception _ nil)))]
    (into (vec (get-in row [:data :nudges]))
          (comp (remove #(= (str (:id %)) (str (:id row))))
                (mapcat #(get-in % [:data :nudges])))
          others)))

(g/defguard once-a-day-for-a-person
  {:reads [:storage]
   :vars [:person :instant]
   :open "Wait until the next nudge opens: a person is brought one want a day. The cap is law: no row, seat or charter restates it."
   :explain "{person} was already brought a want today; the next nudge opens {instant}."}
  [row _inp ctx]
  (if-some [at (law/next-nudge (:nudges-per-member law/limits)
                               (the-persons-nudges row ctx) (now-of ctx))]
    (t/deny {:vars {:person (person-name row ctx) :instant (str at)}})
    (t/allow)))

(g/defguard a-date-within-reach
  {:judges [:after]
   :vars [:problem]
   :open "Name a date after today and within the bound the law sets, as YYYY-MM-DD."
   :explain "Not now holds a want until a date: {problem}"}
  [_row inp ctx]
  (if-some [problem (law/not-now-problem (:after inp) (now-of ctx))]
    (t/deny {:vars {:problem problem}})
    (t/allow)))

(g/defguard the-attempt-waits-for-the-date
  {:judges [:at]
   :vars [:date]
   :open "Arrange the attempt on or after the date the person named."
   :explain "The person said not now: no attempt is set before {date}."}
  [row inp ctx]
  (let [d (get-in row [:data :held_until])]
    (if (law/before-date? d (or (instant-of (:at inp)) (now-of ctx)))
      (t/deny {:vars {:date (str d)}})
      (t/allow))))

(defhandler nudge-it [row _inp ctx]
  (let [now (now-of ctx)]
    (assoc-in row [:data :nudges]
              (conj (law/recent-nudges (get-in row [:data :nudges]) now) (str now)))))

(defhandler hold-it [row inp _ctx]
  (-> (tapped row)
      (assoc-in [:data :held_until] (str/trim (str (:after inp))))))

(defhandler still-wanted [row _inp _ctx]
  (-> (tapped row)
      (assoc-in [:data :misses] 0)))

;; ── the kind ────────────────────────────────────────────────────────────────────

(def ^:private attempt-schema
  [:map
   [:n {:x-display {:label "Attempt" :help "1 for the first attempt, 2 for the next."}}
    [:int {:min 1}]]
   [:at {:x-display {:label "When" :help "When the attempt is meant to happen."}}
    [:string {:min 1 :max 64}]]
   [:arranged {:x-display {:label "What was set up" :help "What the house arranged for this attempt."}}
    [:string {:min 1 :max 240}]]
   [:change {:x-display {:label "What changed" :help "What the house varied from the attempt before."}}
    (into [:enum] law/changes)]
   [:result {:optional true
             :x-display {:label "Result" :help "`started`, `missed`, or `unrecorded` when the invitation expired unanswered."}}
    [:maybe (into [:enum] law/results)]]
   [:reason {:optional true
             :x-display {:label "Reason" :help "The person's reason, from the short list for the result."}}
    [:maybe (into [:enum] law/all-reasons)]]
   [:words {:optional true
            :x-display {:label "In their words" :help "What the person added, if anything."}}
    [:maybe [:string {:max 240}]]]
   [:said_by {:optional true
              :not-a-ref "It records who said the result, and must still say so after that principal is gone."
              :x-display {:raw true :label "Said by" :help "The principal who recorded the result. Empty when the engine marked it unrecorded."}}
    [:maybe [:string {:max 128}]]]
   [:said_at {:optional true
              :x-display {:label "Said at" :help "When the result was recorded."}}
    [:maybe [:string {:max 64}]]]
   [:invitation {:optional true
                 :not-a-ref "It names the invitation the engine minted for this attempt, and must still name it after that invitation has ended."
                 :x-display {:raw true :label "Asked by" :help "The invitation that asked the person for this result."}}
    [:maybe [:string {:max 128}]]]])

(def ^:private want-fields
  "What the author writes: the create model."
  [[:person {:x-ref {:principal true}
             :x-display {:raw true
                         :label "For"
                         :help "The person this want is for: their principal id. Only their own tap pursues it."}}
    [:string {:min 1 :max 128}]]
   [:title {:examples ["Finish the workbench in the garage"]
            :x-display {:label "The want"
                        :help "The want in the person's words, or the offer's."}}
    [:string {:min 1 :max 120}]]
   [:value {:not-a-ref "An address read under the writer's grant, so the want never depends on the belief kinds being served."
            :x-display {:raw true
                        :label "The value it serves"
                        :help "The value the person declared, as value/<id>."}}
    [:string {:min 1 :max 160}]]
   [:hypothesis {:optional true
                 :not-a-ref "An address read under the writer's grant, so the want never depends on the belief kinds being served."
                 :x-display {:raw true
                             :label "The belief it feeds"
                             :help "The hypothesis its results feed, as hypothesis/<id>. Optional."}}
    [:maybe [:string {:max 160}]]]
   [:finish_self {:optional true
                  :x-display {:raw true
                              :label "The finish row"
                              :help "The row whose door is the finish line, as its path: /api/<plural>/<id>."}}
    [:maybe [:string {:max 300}]]]
   [:finish_action {:optional true
                    :x-display {:raw true
                                :label "The finish door"
                                :help "The door on that row that finishes the want when anyone takes it."}}
    [:maybe [:string {:max 60}]]]
   [:finish_note {:optional true
                  :examples ["The bench stands in the garage and holds a vise."]
                  :x-display {:widget "prose"
                              :label "Done looks like"
                              :help "What done looks like, in words; the finish line itself when no row can say it."}}
    [:maybe [:string {:max 240}]]]])

(def ^:private engine-fields
  "What the engine writes."
  [[:born {:optional true
           :x-display {:label "Born"
                       :help "`asked`: the person created it. `offered`: someone else did, and it waits for the person's tap."}}
    [:maybe [:enum "offered" "asked"]]]
   [:offered_by {:optional true
                 :x-ref {:principal true}
                 :x-display {:raw true
                             :label "Offered by"
                             :help "The principal that offered the want. Empty when the person created it."}}
    [:maybe [:string {:max 128}]]]
   [:attempts {:optional true
               :x-display {:label "Attempts"
                           :help "Each attempt the house arranged, and the result the person recorded."}}
    [:maybe [:vector {:max (:attempts-max law/limits)} attempt-schema]]]
   [:misses {:optional true
             :x-display {:label "Misses"
                         :help "Results since the last started one that were missed or unrecorded."}}
    [:maybe [:int {:min 0}]]]
   [:taps {:optional true
           :x-display {:label "Taps"
                       :help "How many of this want's transitions were the person's own."}}
    [:maybe [:int {:min 0}]]]
   [:pursued_at {:optional true
                 :x-display {:label "Pursued" :help "When the person said yes to it."}}
    [:maybe :waymark/instant]]
   [:moved_at {:optional true
               :x-display {:label "Last moved" :help "When an attempt last started."}}
    [:maybe :waymark/instant]]
   [:ended_at {:optional true
               :x-display {:label "Ended" :help "When the want was finished or let go."}}
    [:maybe :waymark/instant]]
   [:ended_by {:optional true
               :x-display {:label "How it ended"
                           :help "`finished`, `no_longer_wanted` (a good ending), `declined` or `withdrawn`."}}
    [:maybe [:enum "finished" "no_longer_wanted" "declined" "withdrawn"]]]
   [:nudges {:optional true
             :x-display {:label "Nudges"
                         :help "When the want was brought to its person, inside the last week."}}
    [:maybe [:vector {:max 16} [:string {:min 1 :max 64}]]]]
   [:held_until {:optional true
                 :x-display {:label "Not before"
                             :help "The person said not now: nothing is brought to them, and no attempt set, before this date."}}
    [:maybe [:string {:min 10 :max 10}]]]])

(def ^:private arrange-input
  [:map
   [:at {:x-display {:label "When"
                     :help "When the attempt is meant to happen. Its invitation waits three days past it."}}
    :waymark/instant]
   [:arranged {:examples ["Cut the two stretchers, nothing else; the saw is already out."]
               :x-display {:widget "prose"
                           :label "What is set up"
                           :help "What the house arranged, in one or two sentences. The person reads it on the invitation."}}
    [:string {:min 1 :max 240}]]
   [:change {:optional true
             :x-display {:label "What changed"
                         :help "What you varied from the attempt before. Left empty, `same`."}}
    [:maybe (into [:enum] law/changes)]]])

(def ^:private record-input
  [:map
   [:result {:x-display {:label "Did it start?"
                         :help "`started` or `missed`."}}
    [:enum "started" "missed"]]
   [:reason {:x-display {:label "Why"
                         :help "started: as_arranged, changed_it_myself. missed: no_time, no_energy, too_big, wanted_company, forgot, something_else."}}
    (into [:enum] law/all-reasons)]
   [:words {:optional true
            :x-display {:widget "prose"
                        :label "Anything to add"
                        :help "A few words, if you like. something_else needs them."}}
    [:maybe [:string {:max 240}]]]])

(def ^:private not-now-input
  [:map
   [:after {:examples ["2027-01-15"]
            :x-display {:label "Ask me after"
                        :help "A date, YYYY-MM-DD. Nothing about this want is brought to you before it."}}
    [:string {:min 10 :max 10}]]])

(def ^:private a-want-offered
  {:person "colton" :title "Finish the workbench in the garage"
   :value "value/hands" :finish_note "The bench stands in the garage."
   :born "offered" :offered_by "house-seat" :attempts [] :misses 0 :taps 0})

(def ^:private a-want-with-an-open-attempt
  (-> a-want-offered
      (dissoc :offered_by)
      (assoc :born "asked" :taps 1
             :attempts [{:n 1 :at "2026-12-01T18:00:00Z"
                         :arranged "Cut the two stretchers, nothing else; the saw is already out."
                         :change "smaller_step"}])))

(defscenario an-agent-does-not-pursue-a-want-for-its-person
  "An agent may offer a want; only the person's own tap makes the house
   act on it, and no grant changes that."
  {:kind    :want
   :attempt :pursue
   :row     {:state :offered :data a-want-offered}
   :as      {:id "house-seat" :type :agent}
   :expect  {:refused :only-its-person}})

(defscenario the-person-pursues-their-want
  "The tap is the person's, and it is one tap."
  {:kind    :want
   :attempt :pursue
   :row     {:state :offered :data a-want-offered}
   :as      {:id "colton" :type :human}
   :expect  {:allowed true}})

(defscenario the-person-says-it-did-not-start
  "A result is the person's own: not started, with a reason from the
   short list and words of their own."
  {:kind    :want
   :attempt :record
   :row     {:state :pursued :data a-want-with-an-open-attempt}
   :input   {:result "missed" :reason "too_big"
             :words "Two stretchers was still a Saturday's work."}
   :as      {:id "colton" :type :human}
   :expect  {:allowed true}})

(defscenario an-agent-does-not-record-a-result-for-its-person
  "The house arranges attempts; it never says how one went."
  {:kind    :want
   :attempt :record
   :row     {:state :pursued :data a-want-with-an-open-attempt}
   :input   {:result "started" :reason "as_arranged"}
   :as      {:id "house-seat" :type :agent}
   :expect  {:refused :only-its-person}})

(defscenario no-longer-wanted-is-a-good-ending
  "Letting a want go is open from every live state, with no refusal in
   the way."
  {:kind    :want
   :attempt :let_go
   :row     {:state :pursued :data a-want-with-an-open-attempt}
   :as      {:id "colton" :type :human}
   :expect  {:allowed true}})

;; instants past any clock a scenario runs at, so both count inside the week
(def ^:private a-want-brought-twice
  (assoc a-want-with-an-open-attempt
         :nudges ["2099-01-01T09:00:00Z" "2099-01-03T09:00:00Z"]))

(def ^:private a-want-at-the-wall
  (-> a-want-with-an-open-attempt
      (assoc :misses 3)
      (update-in [:attempts 0] assoc :result "missed" :reason "no_time")))

(defscenario a-third-nudge-in-a-week-is-refused
  "Two nudges inside seven days are all one want gets; the refusal names
   when the next opens, and no grant changes it."
  {:kind    :want
   :attempt :nudge
   :row     {:state :pursued :data a-want-brought-twice}
   :as      {:id "house-seat" :type :agent}
   :expect  {:refused :twice-a-week-for-a-want}})

(defscenario not-now-holds-every-nudge
  "The person said not now, after a date: nothing is brought to them
   before it."
  {:kind    :want
   :attempt :nudge
   :row     {:state :pursued :data (assoc a-want-with-an-open-attempt :held_until "2099-12-31")}
   :as      {:id "house-seat" :type :agent}
   :expect  {:refused :a-nudge-waits-for-the-date}})

(defscenario the-person-says-it-is-still-wanted
  "After the wall, the person's answer reopens the want."
  {:kind    :want
   :attempt :still_wanted
   :row     {:state :asking :data a-want-at-the-wall}
   :as      {:id "colton" :type :human}
   :expect  {:allowed true}})

(defscenario an-agent-does-not-say-it-is-still-wanted
  "Only the person answers whether they still want it."
  {:kind    :want
   :attempt :still_wanted
   :row     {:state :asking :data a-want-at-the-wall}
   :as      {:id "house-seat" :type :agent}
   :expect  {:refused :only-its-person}})

(defn- a-want-that [state data]
  {:kind :want :state state :data (merge a-want-with-an-open-attempt data)})

(defscenario the-house-reads-which-wants-moved
  "Of two wants pursued this window, one moved and one did not, so half
   moved; of three that ended, the middle one took four of the person's
   taps."
  {:kind     :want
   :attempt  :arrange
   :at       "2026-10-07T12:00:00Z"
   :calendar {:zone "UTC" :workdays #{:mon :tue :wed :thu :fri}}
   :row      {:state :pursued
              :data (assoc a-want-with-an-open-attempt
                           :attempts [] :pursued_at "2026-10-05T09:00:00Z")}
   :input    {:at "2026-10-09T18:00:00Z"
              :arranged "Cut the two stretchers, nothing else; the saw is already out."}
   :as       {:id "house-seat" :type :agent}
   :given    [(a-want-that :pursued {:pursued_at "2026-10-05T10:00:00Z"
                                     :moved_at "2026-10-06T18:30:00Z"})
              (a-want-that :finished {:taps 2 :ended_by "finished"
                                      :ended_at "2026-10-05T20:00:00Z"})
              (a-want-that :retired {:taps 4 :ended_by "no_longer_wanted"
                                     :ended_at "2026-10-06T08:00:00Z"})
              (a-want-that :retired {:taps 7 :ended_by "declined"
                                     :ended_at "2026-10-06T09:00:00Z"})]
   :expect   {:allowed true
              :readings {"want.moved" {:value 0.5 :among 2 :met 1}
                         "want.taps" {:value 4 :among 3}}}})

(defresource want
  {:kind :want
   :plural "wants"
   :purpose {:what "Something a person wants, the value it serves, its finish line, and each attempt the house arranged toward it with the result the person recorded."
             :when "Use it when the house helps a person do a thing they said they want, by changing the conditions of the next attempt and never by adding pressure."
             :not [{:kind :quest
                    :why "A quest walks one row to one door; a want keeps the attempts and why each did or did not happen."}
                   {:kind :invitation
                    :why "An invitation hands over one step; a want hands one to its person for each attempt's result."}]}
   :nav :secondary
   :states [:offered :pursued :asking :finished :retired]
   :initial :offered
   :terminal #{:finished :retired}
   :summary "{data.title} · {state}"
   :label-template "{data.title}"
   :schema (-> [:map]
               (into want-fields)
               (into engine-fields))
   ;; everything past the want itself is the engine's to write
   :create-schema (into [:map] want-fields)
   :filterable {:state #{:eq :in}
                :person #{:eq}
                :pursued_at #{:after :before :range}
                :moved_at #{:after :before :range}
                :ended_at #{:after :before :range}}
   :sortable {:fields [:created_at] :default ["-created_at"]}
   :default-filters {:state "offered,pursued,asking"}
   ;; §7: the owner's goal rows judge these; neither has a default target.
   ;; A :where cannot read its window's bounds, so want.moved places a
   ;; want by when it was pursued and asks whether it has moved since
   :measures {:moved {:label "Wants pursued in the window that have moved since: an attempt started, or the want finished"
                      :stat :rate
                      :among "state=pursued,asking,finished"
                      :where '(or (is-set (data :moved_at)) (= (state) :finished))
                      :at :pursued_at
                      :over '(weeks 4)
                      :tell :mayor}
              :taps {:label "Taps by the person per want that ended"
                     :stat :median
                     :field :taps
                     :among "state=finished,retired"
                     :at :ended_at
                     :over '(weeks 4)
                     :tell :mayor}}
   ;; the person reaches their own want, and the offerer its offer, under
   ;; any worn grant; each door's guard still judges the hand
   :own-surface {:by [:person :offered_by]
                 :actions #{:pursue :decline :withdraw :record :not_now :still_wanted :let_go}}
   :create-guards [the-value-is-readable the-hypothesis-is-readable the-finish-is-a-door]
   :on-create born
   :scenarios [an-agent-does-not-pursue-a-want-for-its-person
               the-person-pursues-their-want
               the-person-says-it-did-not-start
               an-agent-does-not-record-a-result-for-its-person
               no-longer-wanted-is-a-good-ending
               a-third-nudge-in-a-week-is-refused
               not-now-holds-every-nudge
               the-person-says-it-is-still-wanted
               an-agent-does-not-say-it-is-still-wanted
               the-house-reads-which-wants-moved]
   :actions
   {:pursue
    {:from #{:offered} :to :pursued
     :guards [only-its-person]
     :handler pursue-it
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The house starts arranging attempts; letting the want go is the way out."}
     :display {:label "Pursue" :order 1
               :description "Yes, I want this; let the house help it happen"}}
    :decline
    {:from #{:offered} :to :retired
     :guards [only-its-person]
     :handler decline-it
     :safety {:idempotent true :reversible false :confirm false
              :final "The offer was declined; offering it again is a new want."}
     :display {:label "Decline" :order 2
               :description "Not something I want"}}
    :withdraw
    {:from #{:offered} :to :retired
     :guards [the-offerer-withdraws]
     :handler withdraw-it
     :safety {:idempotent true :reversible false :confirm false
              :final "The offer was taken back; offering it again is a new want."}
     :display {:label "Withdraw" :order 3
               :description "Take back this offer"}}
    :arrange
    {:from #{:pursued} :to :pursued
     :input arrange-input
     :guards [one-attempt-at-a-time the-attempt-waits-for-the-date]
     :handler arrange-it
     :touches [{:kind :invitation :action :create}]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The attempt stays in the record, and its person is handed one tap to say how it went."}
     :display {:label "Arrange an attempt" :order 4
               :description "Set up the next attempt, changed from the last"}}
    :record
    {:from #{:pursued} :to #{:pursued :asking}
     :input record-input
     :guards [only-its-person an-attempt-is-open the-reason-fits-the-result]
     :handler record-it
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The result is the person's word on that attempt, and it stays as said."}
     :display {:label "Say how it went" :order 5
               :description "Did the attempt start?"}}
    :let_go
    {:from #{:offered :pursued :asking} :to :retired
     :guards [only-its-person]
     :handler let-go
     :safety {:idempotent true :reversible false :confirm false
              :final "No longer wanted is a good ending; wanting it again is a new want."}
     :display {:label "No longer wanted" :order 6
               :description "Let this want go; that is a good ending"}}
    :nudge
    {:from #{:pursued} :to :pursued
     :guards [a-nudge-waits-for-the-date twice-a-week-for-a-want once-a-day-for-a-person]
     :handler nudge-it
     ;; not idempotent: two nudges are two tellings, never one replayed
     :safety {:idempotent false :reversible false :confirm false
              :one-way "The want is brought to its person once, through their own notifier; the nudge counts against the cap even when quiet hours hold it."}
     :display {:label "Bring it to them" :order 7
               :description "Tell the person about this want, through their own notifier"}}
    :not_now
    {:from #{:pursued} :to :pursued
     :input not-now-input
     :guards [only-its-person a-date-within-reach]
     :handler hold-it
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The date holds every nudge until it comes, or until the person names another."}
     :display {:label "Not now" :order 8
               :description "Ask me again after a date"}}
    :still_wanted
    {:from #{:asking} :to :pursued
     :guards [only-its-person]
     :handler still-wanted
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The misses start again from none, and the house may arrange the next attempt."}
     :display {:label "Still wanted" :order 9
               :description "Yes, I still want this"}}
    ;; the two moves the ENGINE writes
    :lapse
    {:from #{:pursued} :to #{:pursued :asking}
     :input [:map
             [:invitation {:not-a-ref "It names the invitation that expired, and must still name it after that invitation has ended."
                           :x-display {:hidden true :raw true
                                       :label "The invitation"
                                       :help "The invitation that expired unanswered."}}
              [:string {:min 1 :max 128}]]]
     :guards [the-engine-moves-it]
     :handler lapse-it
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The attempt is marked unrecorded and counts as a miss."}
     :display {:label "Unrecorded"}}
    :finish
    {:from #{:pursued :asking} :to :finished
     :guards [the-engine-moves-it]
     :handler finish-it
     :safety {:idempotent true :reversible false :confirm false
              :final "The finish door was taken; reopening would make the record lie. Wanting it again is a new want."}
     :display {:label "Finished"}}}
   :deviations
   ["`finish` and `lapse` are the engine's: the consumer walks them when a finish door is taken or an attempt's invitation expires."
    "`nudge` sends from the consumer once its transaction commits: the notice takes the notice rules' addressee path (held-calls) with a rule the module declares in code, so the member's own notifier and `notify.quiet` carry it and no notice_rule row is needed."
    "The `still_wanted` invitation is authored by the consumer once the want has moved to `asking`, not inside `record` or `lapse`: an invitation's create judges whether the row can take its door now, and inside that transaction the row is still `pursued`."]})

;; ── the consumer ───────────────────────────────────────────────────────────────────

(def consumer-name
  "The durable cursor's name in waymark10_cursors (consumer:wants)."
  :wants)

(def ^:private live-cap 2000)

(defn serves-wants?
  "Does this engine serve the want kind? The module's `:when` gate: an
  app that does not opt in starts no consumer and pays nothing."
  [eng]
  (some? (get (inv/resources eng) kind)))

(defn- warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "waymark10 wants: " parts))))

(defn- row-of
  "One row of kind `k`, decoded; nil when it is gone."
  [eng k id]
  (let [st (:storage eng)]
    (when-some [rdef (get (inv/resources eng) k)]
      (some->> (store/with-tx st
                 (fn [tx] (store/load-row st tx k (str id) {})))
               (inv/decode-row rdef)))))

(defn- live-rows [eng]
  (let [st (:storage eng)
        rdef (get (inv/resources eng) kind)]
    (into []
          (comp cat (map #(inv/decode-row rdef %)))
          (store/with-tx st
            (fn [tx]
              (mapv #(vec (store/query-rows st tx kind {:state %} {:limit live-cap}))
                    [:pursued :asking]))))))

(defn- state-of [row]
  (some-> (:state row) name))

(defn- live? [row]
  (contains? #{"pursued" "asking"} (state-of row)))

(defn- older?
  "Whether transition `t` was committed before want `row` was born. Such
  a transition does not finish it."
  [t row]
  (let [at (instant-of (:at t))
        birth (instant-of (:created-at row))]
    (boolean (and at birth (.isBefore ^Instant at ^Instant birth)))))

(defn- index-of
  "finish_self → the ids of the live wants naming it. Read once, and
  read again after any want moves."
  [eng index]
  (or @index
      (reset! index
              (reduce (fn [m row]
                        (if-some [self (text (get-in row [:data :finish_self]))]
                          (update m self (fnil conj #{}) (str (:id row)))
                          m))
                      {}
                      (live-rows eng)))))

(defn- finish-every!
  "Walk `finish` on every live want whose finish door `t` took."
  [eng t self action index]
  (doseq [wid (get (index-of eng index) self)]
    (when-some [row (row-of eng kind wid)]
      (when (and (live? row)
                 (= action (text (get-in row [:data :finish_action])))
                 (not (older? t row)))
        (inv/invoke! eng kind wid :finish {}
                     {:principal engine-actor
                      :idempotency-key (str "want-finish:" wid ":" (:id t))})))))

(defn- lapse!
  "An invitation for `record` expired: its attempt is unrecorded."
  [eng t]
  (when-some [irow (row-of eng invitations/kind (:resource-id t))]
    (let [{:keys [plural id]} (invitations/parse-self (get-in irow [:data :self]))]
      (when (and (= "wants" plural) id
                 (= "record" (text (get-in irow [:data :action]))))
        (when-some [row (row-of eng kind id)]
          (when (= "pursued" (state-of row))
            (inv/invoke! eng kind (str id) :lapse {:invitation (str (:id irow))}
                         {:principal engine-actor
                          :idempotency-key (str "want-lapse:" (:id irow))})))))))

(def ^:private nudge-rule
  "The nudge's one notice, in a notice rule's shape and with no id, the
  way the engine's own rules are (held-calls/engine-rules): it addresses
  the want's person, whose own notifier makes the text and carries it,
  so `notify.quiet` holds it on `quiet_held` for the digest."
  {:data {:name "A want was brought to its person"
          :kind "want"
          :when {:action "nudge"}
          :address {:field "person"}}})

(defn- tell-person!
  "Send one nudge on the notice rules' addressee path. Never throws."
  [eng t]
  (#'held-calls/tell! eng nudge-rule t))

(def ^:private still-wanted-note
  (str "The last " (:miss-wall law/limits) " attempts did not start. "
       "Do you still want this? If not, let_go: no longer wanted is a good ending."))

(defn- ask-still-wanted!
  "The want reached the wall: hand its person the one invitation it now
  sends, for `still_wanted`, with `let_go` named in its note."
  [eng row t]
  (inv/create! eng invitations/kind
               {:subject (str (get-in row [:data :person]))
                :self (self-of row)
                :action "still_wanted"
                :note still-wanted-note}
               {:principal engine-actor
                :idempotency-key (str "want-ask:" (:id row) ":" (:id t))}))

(defn- want-moved!
  "A want's own transition: a nudge is sent, and a result that moved it
  to `asking` hands its person the still-wanted question."
  [eng t id action]
  (cond
    (= "nudge" action)
    (tell-person! eng t)

    (and (#{"record" "lapse"} action)
         (= "asking" (some-> (:to-state t) name)))
    (when-some [row (row-of eng kind id)]
      (when (= "asking" (state-of row))
        (ask-still-wanted! eng row t)))

    :else nil))

(defn handle-transition!
  "One committed transition. An invitation's `expire` marks its
  attempt unrecorded; a transition on a row a live want names as its
  finish finishes that want when it is the finish door. A want's own
  transition refreshes the index, sends a nudge, and asks whether a
  want at the wall is still wanted. Never throws: a parked cursor
  would stop every later want from finishing."
  ([eng t] (handle-transition! eng t (atom nil)))
  ([eng t index]
   (try
     (let [rs (inv/resources eng)
           k (some-> (:kind t) keyword)
           id (some-> (:resource-id t) str)
           action (some-> (:action t) name)]
       (when (and (contains? rs kind) k id action)
         (if (= kind k)
           (do (reset! index nil)
               (want-moved! eng t id action))
           (do (when (and (= invitations/kind k) (= "expire" action))
                 (lapse! eng t))
               (when-some [rdef (get rs k)]
                 (finish-every! eng t (str "/api/" (:plural rdef) "/" id)
                                action index))))))
     (catch Exception e
       (warn! "transition " (:id t) " could not be handled — " (ex-message e))
       nil))
   nil))

(defn consumer-fn
  "The consumer's function of one transition, with its own index of the
  rows the live wants name. Public because a test drains it directly."
  [eng]
  (let [index (atom nil)]
    (fn [t] (handle-transition! eng t index))))

(defn start!
  "Register the durable log consumer that finishes wants and marks
  attempts unrecorded. opts: :dispatcher, :poll-ms, :from-origin?."
  ([eng] (start! eng {}))
  ([eng opts]
   (consumers/register-consumer!
    eng consumer-name (consumer-fn eng)
    (select-keys opts [:dispatcher :poll-ms :from-origin?]))))

(defn stop! [consumer]
  (some-> consumer consumers/stop-consumer!))
