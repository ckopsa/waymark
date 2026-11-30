(ns waymark10.server.wants-test
  "The want kind (docs/spec-wants.md, build step 1): who creates it in
  which state, who may take which door, an attempt and its one tap, and
  the consumer that finishes a want and marks an attempt unrecorded.
  Memory storage and the real engine; the consumer is drained by hand."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.consumers :as consumers]
            [waymark10.server.engine :as engine]
            [waymark10.server.invitations :as invitations]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.wants :as wants]
            [waymark10.types :as t])
  (:import (java.time Duration Instant)))

(def ^:private chore
  "The row a want's finish line is a door of."
  (r/resource
   {:kind :chore
    :plural "chores"
    :states [:open :done]
    :initial :open
    :terminal #{}
    :summary "{data.title} · {state}"
    :schema
    [:map
     [:title {:x-display {:label "Title"}} [:string {:min 1 :max 80}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:finish {:from #{:open} :to :done
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Finish" :order 1}}
     :reopen {:from #{:done} :to :open
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Reopen" :order 2}}}}))

(def ^:private value-kind
  "The value a want serves; the belief kinds are the app's."
  (r/resource
   {:kind :value
    :plural "values"
    :states [:held]
    :initial :held
    :terminal #{}
    :summary "{data.title}"
    :schema
    [:map
     [:title {:x-display {:label "Title"}} [:string {:min 1 :max 80}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:reword {:from #{:held} :to :held
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Reword" :order 1}}}}))

(def ^:private person (t/principal {:id "colton" :display "Colton"}))
(def ^:private seat (t/principal {:id "house-seat" :type :agent}))

(def ^:private seat-grant
  "A grant that sees every row and admits every door: what the walls
  refuse, they refuse with the grant in hand."
  {:id "grant-house"
   :action? (fn [_kind _action] true)
   :row? (fn [_kind _id] true)})

(defn- fresh-engine []
  (engine/engine {:storage (memory/storage)
                  :resources [chore value-kind wants/want]}))

(defn- make! [eng kind data]
  (str (:id (:row (inv/create! eng kind data {:principal person})))))

(defn- row-of [eng kind id]
  (let [st (:storage eng)
        rdef (get (inv/resources eng) kind)]
    (store/with-tx st
      (fn [tx]
        (some->> (store/load-row st tx kind (str id) {})
                 (inv/decode-row rdef))))))

(defn- data-of [eng id] (:data (row-of eng :want id)))
(defn- state-of [eng id] (some-> (:state (row-of eng :want id)) name))

(defn- opts [principal]
  (cond-> {:principal principal :idempotency-key (str (random-uuid))}
    (= :agent (:type principal)) (assoc :grant seat-grant)))

(defn- want!
  "`principal` creates a want for colton."
  ([eng principal value] (want! eng principal value {}))
  ([eng principal value extra]
   (str (:id (:row (inv/create! eng :want
                                (merge {:person "colton"
                                        :title "Finish the workbench"
                                        :value (str "value/" value)
                                        :finish_note "The bench stands in the garage."}
                                       extra)
                                (opts principal)))))))

(defn- take!
  ([eng id principal action] (take! eng id principal action {}))
  ([eng id principal action input]
   (inv/invoke! eng :want (str id) action input (opts principal))))

(defn- refusal
  "The refusal's sentence, or nil when the call went through."
  [f]
  (try (f) nil
       (catch Exception e (or (inv/problem-reason e) "refused"))))

(defn- hear! [eng]
  (consumers/drain-consumer! eng wants/consumer-name (wants/consumer-fn eng)
                             {:from-origin? true}))

(defn- tomorrow []
  (str (.plus (Instant/now) (Duration/ofDays 1))))

(defn- arrange! [eng id]
  (take! eng id seat :arrange
         {:at (tomorrow)
          :arranged "Cut the two stretchers, nothing else; the saw is already out."
          :change "smaller_step"}))

(defn- pursued-want! [eng]
  (let [v (make! eng :value {:title "Make things with my hands"})]
    (want! eng person v)))

(deftest a-person-states-a-want-and-it-is-pursued
  (let [eng (fresh-engine)
        id (pursued-want! eng)
        d (data-of eng id)]
    (is (= "pursued" (state-of eng id)))
    (is (= "asked" (:born d)) "born from the actor: the person asked")
    (is (= 1 (:taps d)))
    (is (some? (:pursued_at d)))
    (is (empty? (:attempts d)))
    (is (nil? (:offered_by d)))))

(deftest an-agent-offers-and-only-the-person-pursues
  (let [eng (fresh-engine)
        v (make! eng :value {:title "Make things with my hands"})
        id (want! eng seat v)]
    (is (= "offered" (state-of eng id)) "an agent's create is born offered")
    (is (= "offered" (:born (data-of eng id))))
    (is (= "house-seat" (:offered_by (data-of eng id))))
    (is (some? (refusal #(want! eng seat v {:born "asked"})))
        "the body names no birth: the create model has no such field")
    (testing "the agent is refused when it moves the offer to pursued"
      (is (str/includes? (str (refusal #(take! eng id seat :pursue)))
                         "Only the person this want is for"))
      (is (= "offered" (state-of eng id))))
    (testing "the person's own tap pursues it"
      (is (nil? (refusal #(take! eng id person :pursue))))
      (is (= "pursued" (state-of eng id)))
      (is (= 1 (:taps (data-of eng id))))
      (is (some? (:pursued_at (data-of eng id)))))))

(deftest a-want-serves-a-value-you-can-read
  (let [eng (fresh-engine)]
    (is (str/includes? (str (refusal #(want! eng person "nope")))
                       "is not one you can read"))
    (is (str/includes? (str (refusal #(want! eng person "nope" {:value "goal/x"})))
                       "is not one you can read")
        "an address of another kind is no value")))

(deftest the-finish-line-is-a-door-or-a-sentence
  (let [eng (fresh-engine)
        v (make! eng :value {:title "Hands"})
        c (make! eng :chore {:title "Workbench"})]
    (is (some? (refusal #(want! eng person v {:finish_note nil}))))
    (is (str/includes? (str (refusal #(want! eng person v {:finish_self (str "/api/chores/" c)})))
                       "needs its door"))
    (is (str/includes? (str (refusal #(want! eng person v {:finish_self (str "/api/chores/" c)
                                                          :finish_action "launch"})))
                       "`launch` is not a door"))
    (is (nil? (refusal #(want! eng person v {:finish_self (str "/api/chores/" c)
                                             :finish_action "finish"}))))))

(deftest an-agent-arranges-and-the-person-records-not-started
  (let [eng (fresh-engine)
        id (pursued-want! eng)]
    (is (nil? (refusal #(arrange! eng id))) "an agent records an attempt")
    (let [[a :as attempts] (:attempts (data-of eng id))
          irow (row-of eng :invitation (:invitation a))]
      (is (= 1 (count attempts)))
      (is (= 1 (:n a)))
      (is (= "smaller_step" (:change a)))
      (is (nil? (:result a)) "the attempt is open")
      (testing "the attempt hands its person one tap"
        (is (some? irow))
        (is (= "colton" (str (get-in irow [:data :subject]))))
        (is (= (str "/api/wants/" id) (get-in irow [:data :self])))
        (is (= "record" (get-in irow [:data :action])))
        (is (= "open" (some-> (:state irow) name)))))
    (is (str/includes? (str (refusal #(arrange! eng id))) "one open attempt")
        "arrange with an open attempt is refused")
    (is (str/includes? (str (refusal #(take! eng id seat :record
                                             {:result "started" :reason "as_arranged"})))
                       "Only the person this want is for")
        "an agent's record is refused")
    (is (str/includes? (str (refusal #(take! eng id person :record
                                             {:result "missed" :reason "something_else"})))
                       "needs a few words"))
    (is (some? (refusal #(take! eng id person :record
                                {:result "missed" :reason "as_arranged"}))))
    (is (nil? (refusal #(take! eng id person :record
                               {:result "missed" :reason "too_big"
                                :words "Two stretchers was still a Saturday's work."}))))
    (let [d (data-of eng id)
          a (first (:attempts d))]
      (is (= "missed" (:result a)))
      (is (= "too_big" (:reason a)) "the row shows the reason")
      (is (= "Two stretchers was still a Saturday's work." (:words a)))
      (is (= "colton" (:said_by a)))
      (is (= 1 (:misses d)))
      (is (= 2 (:taps d)))
      (is (= "pursued" (state-of eng id))))
    (testing "a started result resets the misses and moves the want"
      (arrange! eng id)
      (take! eng id person :record {:result "started" :reason "as_arranged"})
      (is (= 0 (:misses (data-of eng id))))
      (is (some? (:moved_at (data-of eng id)))))))

(deftest three-misses-leave-the-want-asking
  (let [eng (fresh-engine)
        id (pursued-want! eng)]
    (dotimes [_ 3]
      (arrange! eng id)
      (take! eng id person :record {:result "missed" :reason "no_time"}))
    (is (= 3 (:misses (data-of eng id))))
    (is (= "asking" (state-of eng id)))
    (is (some? (refusal #(arrange! eng id))) "in asking, arrange is absent")
    (is (nil? (refusal #(take! eng id person :let_go))))
    (is (= "retired" (state-of eng id)))))

(deftest no-longer-wanted-retires-the-want
  (let [eng (fresh-engine)
        id (pursued-want! eng)]
    (is (some? (refusal #(take! eng id seat :let_go))) "letting go is the person's")
    (is (nil? (refusal #(take! eng id person :let_go))))
    (is (= "retired" (state-of eng id)))
    (is (= "no_longer_wanted" (:ended_by (data-of eng id))))
    (is (some? (:ended_at (data-of eng id))))))

(deftest the-offerer-withdraws-and-the-person-declines
  (let [eng (fresh-engine)
        v (make! eng :value {:title "Hands"})
        a (want! eng seat v)
        b (want! eng seat v)]
    (is (some? (refusal #(take! eng a person :withdraw))))
    (is (nil? (refusal #(take! eng a seat :withdraw))))
    (is (= "withdrawn" (:ended_by (data-of eng a))))
    (is (nil? (refusal #(take! eng b person :decline))))
    (is (= "declined" (:ended_by (data-of eng b))))))

(deftest the-engines-doors-are-the-engines
  (let [eng (fresh-engine)
        id (pursued-want! eng)]
    (is (some? (refusal #(take! eng id person :finish))))
    (is (some? (refusal #(take! eng id seat :lapse {:invitation "x"}))))))

(deftest taking-the-finish-door-finishes-the-want
  (let [eng (fresh-engine)
        v (make! eng :value {:title "Hands"})
        c (make! eng :chore {:title "Workbench"})
        other (make! eng :chore {:title "Shelf"})
        id (want! eng person v {:finish_self (str "/api/chores/" c)
                                :finish_action "finish"})]
    (inv/invoke! eng :chore other :finish {} (opts person))
    (hear! eng)
    (is (= "pursued" (state-of eng id)) "another row's door finishes nothing")
    (inv/invoke! eng :chore c :finish {} (opts person))
    (hear! eng)
    (is (= "finished" (state-of eng id)))
    (is (= "finished" (:ended_by (data-of eng id))))))

(deftest an-expired-invitation-makes-the-attempt-unrecorded
  (let [eng (fresh-engine)
        id (pursued-want! eng)
        _ (arrange! eng id)
        iid (:invitation (first (:attempts (data-of eng id))))]
    (inv/invoke! eng :invitation (str iid) :expire {}
                 {:principal invitations/engine-actor
                  :idempotency-key (str (random-uuid))})
    (hear! eng)
    (let [d (data-of eng id)
          a (first (:attempts d))]
      (is (= "unrecorded" (:result a)))
      (is (nil? (:said_by a)) "nobody said it")
      (is (= 1 (:misses d)))
      (is (= "pursued" (state-of eng id))))))

;; ── build step 2: the nudge, the caps, the wall, not now ───────────────────

(defn- clocked-engine [clock]
  (engine/engine {:storage (memory/storage)
                  :resources [chore value-kind wants/want]
                  :now-fn #(deref clock)}))

(defn- later! [clock ^Duration d]
  (swap! clock #(.plus ^Instant % d)))

(defn- invitations-for [eng id action]
  (let [st (:storage eng)
        rdef (get (inv/resources eng) :invitation)]
    (->> (store/with-tx st
           (fn [tx] (vec (store/query-rows st tx :invitation {:state :open} {:limit 200}))))
         (map #(inv/decode-row rdef %))
         (filter #(and (= (str "/api/wants/" id) (get-in % [:data :self]))
                       (= action (get-in % [:data :action])))))))

(deftest a-third-nudge-in-a-week-is-refused-with-its-opening
  (let [clock (atom (Instant/parse "2026-12-01T09:00:00Z"))
        eng (clocked-engine clock)
        id (pursued-want! eng)]
    (is (nil? (refusal #(take! eng id seat :nudge))))
    (later! clock (Duration/ofDays 1))
    (is (nil? (refusal #(take! eng id seat :nudge))))
    (later! clock (Duration/ofDays 1))
    (let [why (str (refusal #(take! eng id seat :nudge)))]
      (is (str/includes? why "twice this week"))
      (is (str/includes? why "2026-12-08T09:00:00Z") "the refusal names when the next opens"))
    (is (= 2 (count (:nudges (data-of eng id)))))
    (later! clock (Duration/ofDays 5))
    (is (nil? (refusal #(take! eng id seat :nudge))) "the first nudge left the week")
    (is (= 2 (count (:nudges (data-of eng id)))) "the row keeps only the week")
    (hear! eng)
    (is (= "pursued" (state-of eng id)) "a nudge to a person with no notify sends nothing and moves nothing")))

(deftest a-person-is-brought-one-want-a-day
  (let [clock (atom (Instant/parse "2026-12-01T09:00:00Z"))
        eng (clocked-engine clock)
        v (make! eng :value {:title "Hands"})
        a (want! eng person v)
        b (want! eng person v)]
    (is (nil? (refusal #(take! eng a seat :nudge))))
    (let [why (str (refusal #(take! eng b seat :nudge)))]
      (is (str/includes? why "already brought a want today"))
      (is (str/includes? why "2026-12-02T09:00:00Z")))
    (later! clock (Duration/ofHours 25))
    (is (nil? (refusal #(take! eng b seat :nudge))))))

(deftest not-now-holds-every-nudge-until-the-date
  (let [clock (atom (Instant/parse "2026-12-03T09:00:00Z"))
        eng (clocked-engine clock)
        id (pursued-want! eng)]
    (is (some? (refusal #(take! eng id seat :not_now {:after "2026-12-10"})))
        "not now is the person's")
    (is (str/includes? (str (refusal #(take! eng id person :not_now {:after "2027-12-10"})))
                       "at most 180 days out"))
    (is (some? (refusal #(take! eng id person :not_now {:after "2026-12-01"}))))
    (is (nil? (refusal #(take! eng id person :not_now {:after "2026-12-10"}))))
    (is (= "2026-12-10" (:held_until (data-of eng id))))
    (is (str/includes? (str (refusal #(take! eng id seat :nudge))) "2026-12-10"))
    (is (some? (refusal #(take! eng id seat :arrange {:at "2026-12-05T18:00:00Z"
                                                       :arranged "Cut one stretcher."})))
        "no attempt is set before the date")
    (reset! clock (Instant/parse "2026-12-10T09:00:00Z"))
    (is (nil? (refusal #(take! eng id seat :nudge))))))

(deftest three-misses-ask-whether-it-is-still-wanted
  (let [eng (fresh-engine)
        id (pursued-want! eng)]
    (dotimes [_ 3]
      (arrange! eng id)
      (take! eng id person :record {:result "missed" :reason "no_time"}))
    (hear! eng)
    (is (= "asking" (state-of eng id)))
    (is (some? (refusal #(take! eng id seat :nudge))) "in asking, nudge is absent")
    (is (some? (refusal #(arrange! eng id))) "in asking, arrange is absent")
    (let [asks (invitations-for eng id "still_wanted")]
      (is (= 1 (count asks)) "the wall sends one invitation")
      (is (= "colton" (str (get-in (first asks) [:data :subject]))))
      (is (str/includes? (str (get-in (first asks) [:data :note])) "let_go")))
    (hear! eng)
    (is (= 1 (count (invitations-for eng id "still_wanted"))) "heard again, it asks once")
    (is (str/includes? (str (refusal #(take! eng id seat :still_wanted)))
                       "Only the person this want is for"))
    (is (nil? (refusal #(take! eng id person :still_wanted))))
    (is (= "pursued" (state-of eng id)))
    (is (= 0 (:misses (data-of eng id))))
    (is (nil? (refusal #(arrange! eng id))) "the answer reopens it")))
