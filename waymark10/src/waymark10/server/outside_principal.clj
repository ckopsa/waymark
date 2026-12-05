(ns waymark10.server.outside-principal
  "The shared approval part of an outside principal
  (docs/spec-peering.md § 1.3): one declaration key,
  `:outside-principal`, gives a kind the lifecycle an integration has.
  A row is born `proposed`; a person who did not propose it approves
  it, and the approve makes the grant the row wears, in the move's own
  transaction; a wider scope sends it back to `proposed`; a person
  pauses, resumes and retires it.

  THE KEY IS A SPELLING. `expand` turns it into ordinary states, doors,
  guards, fields and a birth step before the law is read, so nothing in
  the normalized declaration says \"outside principal\" (R-1.16). The
  kind's parameters fill named slots and replace nothing (R-1.20):
  `:guards` around the expanded guards of a door (R-1.17a),
  `:before-grant` as the approve's first step (R-1.17b), `:shown` and
  `:words` as the texts (R-1.17c).

  THE DECLARATION LAYER REQUIRES NO SERVER NAMESPACE. This one
  registers its expander with `waymark10.declaration` when it loads
  (R-1.17d); a kind that names the key before it is loaded refuses.

  Built in piece 1: `:scope :author :law` and `:decider :four-eyes`,
  what `integration` needs. `:author :person` with its `restate`
  (R-1.18), `:when` (R-1.19) and `:decider :owner-bounded` (R-10.8)
  refuse until the pieces that need them build them.

  Built in piece 2: the registry of prefixes and `outside-principal?`
  (R-1.25). The guards refuse every outside principal, not only a row
  of their own kind: a peer cannot propose or approve an integration."
  (:require [clojure.string :as str]
            [waymark10.declaration :as declaration]
            [waymark10.guards :as g]
            [waymark10.holds :as holds]
            [waymark10.resource :refer [defhandler]]
            [waymark10.server.grants :as grants]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

;; ── the principal ───────────────────────────────────────────────────

(defn principal-id
  "The principal id a row of the kind with this prefix acts as:
  `<prefix><id>`."
  [prefix row]
  (str prefix (:id row)))

(defn principal
  "The principal a row acts as. An :agent, because it is neither a
  person nor the engine's own hand: a grant leashes it."
  [prefix row]
  (t/principal {:id (principal-id prefix row) :type :agent
                :display (str (or (get-in row [:data :name]) (:id row)))}))

(defn prefixed?
  "Is this principal a row of the kind with this prefix?"
  [prefix p]
  (str/starts-with? (str (:id p)) prefix))

(defonce ^:private prefixes
  ;; `peer:` is D-12's before the peer kind is declared (piece 3); each
  ;; kind's `:prefix` joins when it expands
  (atom #{"peer:"}))

(defn register-prefix!
  "Name `prefix` the id prefix of an outside principal (R-1.25).
  `expand` calls it with each kind's `:prefix`."
  [prefix]
  (swap! prefixes conj prefix)
  prefix)

(defn outside-principal?
  "Is this principal a row of an outside kind, an integration or a
  peer: any prefix of the registry (R-1.25)? Such a principal is an
  :agent with no person behind it, whatever `acts-for` it carries."
  [p]
  (boolean (some #(prefixed? % p) @prefixes)))

(defn engine-actor
  "The system actor of `:words :actor`: it accepts the grant an approve
  makes, and walks `rescope`."
  [words]
  (let [{:keys [id display]} (:actor words)]
    (t/principal {:id id :type :system :display display})))

;; ── the words ───────────────────────────────────────────────────────

(defn- a-noun [noun]
  (str (if (contains? #{\a \e \i \o \u} (first noun)) "an " "a ") noun))

(defn- capital [s]
  (str (str/upper-case (subs s 0 1)) (subs s 1)))

(defn- default-guard-words
  "The texts of the expanded guards that `:words :guards` does not give,
  made with `:noun`."
  [noun]
  (let [one (a-noun noun)
        One (capital one)]
    {:a-person-holds-it
     {:open "No door changes who the caller is: ask a person of the house."
      :explain (str One " is a person's to approve, pause, resume and retire; no agent and no "
                    noun " moves one.")}
     :a-person-or-their-agent-proposes
     {:open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
      :explain (str One " is proposed by a person, or by an agent for its person's tap; the call is held for that person.")
      :refused (str One " is a person's to propose; an agent that acts for no person, and "
                    one ", cannot propose one.")}
     :a-person-or-their-agent-approves
     {:open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
      :explain (str One " is approved by a person, or by an agent for its person's tap. {shown}")
      :refused (str One " is a person's to approve; an agent that acts for no person, and "
                    one ", cannot approve one.")}
     :the-creator-does-not-decide
     {:open (str "The wall is about WHO, not about a field of this "
                 "door: there is nothing to send that opens it. Ask "
                 "another person of the house to approve.")
      :explain (str "The person who proposed this " noun
                    " cannot be the one who approves it; another person decides.")}
     :the-engine-asks-again
     {:explain (str "The engine sends " one " back to proposed at boot, when the law asks "
                    "more of it than its grant admits; nobody does by hand.")}}))

(defn- default-door-words [noun]
  {:approve {:display {:label "Approve" :style :primary :order 1
                       :description (str "Let this " noun " act, as itself, with the scope a person approved")}
             :one-way (str "The approve makes the grant this " noun " wears; the way back is pause, or retire.")}
   :pause {:display {:label "Pause" :order 2}}
   :resume {:display {:label "Resume" :order 3}}
   :rescope {:display {:label "Ask again" :order 8}
             :one-way "What it sends is kept, not applied, until a person approves it again."}
   :retire {:display {:label "Retire" :style :danger :order 9}
            :consequence (str "This " noun " stops for good: nothing it sends is applied and nothing calls it again.")}})

(defn- default-field-words [{:keys [prefix scope grant]}]
  {grant {:label "The grant it wears"
          :help (str "Made when a person approves it, to " prefix "<id>. Engine-written.")}
   (:field scope) {:label "What the law asks of it"
                   :help "The scope its grant is made with, written from the law. Engine-written."}
   :widened_by {:label "What it asks anew"
                :help "What it asks that the grant it wears does not admit; it waits for a new approve. Engine-written."}
   :created_by {:label "Proposed by"
                :help "Who made the row, a person or the agent that proposed it; that one cannot approve it. Engine-written."}
   :allowed_by {:label "Allowed by"
                :help "The person whose tap ran an agent's held proposal. Engine-written."}
   :approved_by {:label "Approved by"
                 :help "The person whose tap made its grant. Engine-written."}})

(defn- default-shown [noun]
  (fn [row _ctx]
    (str "Approve " noun " " (or (some-> (get-in row [:data :name]) str not-empty) (:id row)) ".")))

;; ── the guards ──────────────────────────────────────────────────────

(defn- a-person? [ctx]
  (= :human (get-in ctx [:principal :type])))

(defn- for-a-person?
  "An agent that acts for a person, and is no row of this kind nor any
  other outside principal: the one caller whose call is held for its
  person's tap."
  [prefix p]
  (and (= :agent (:type p))
       (not (prefixed? prefix p))
       (not (outside-principal? p))
       (some-> (:acts-for p) str str/trim not-empty)))

(defn- stated
  "A check with a stateable identity, its form built from the
  parameters it closes over (guards/not-the-field's way)."
  [f form]
  (with-meta f {:waymark10/form form}))

(defn- texts [w k]
  (select-keys (get w k) [:open :explain]))

(def ^:private builders
  "Each expanded guard, by the name it has always had: a fn of the
  guard texts and {:kind :prefix :noun :shown}."
  {:a-person-holds-it
   (fn [w _]
     (g/guard (merge {:name :a-person-holds-it :reads [:principal]}
                     (texts w :a-person-holds-it)
                     {:check (stated (fn [_row _inp ctx] (if (a-person? ctx) (t/allow) (t/deny)))
                                     '(fn [_row _inp ctx] (if (a-person? ctx) (t/allow) (t/deny))))})))

   :a-person-or-their-agent-proposes
   ;; the create door's wall. A person passes; an agent that acts for a
   ;; person is HELD (the router mints the held call), and the one agent
   ;; call this admits is the engine's replay of the call its person
   ;; allowed. An agent acting for nobody, and an outside principal, are
   ;; refused outright: there is nobody to hold the call for.
   (fn [w {:keys [kind prefix]}]
     (let [refused (get-in w [:a-person-or-their-agent-proposes :refused])]
       (g/guard (merge {:name :a-person-or-their-agent-proposes :hold true
                        :reads [:principal :within]}
                       (texts w :a-person-or-their-agent-proposes)
                       {:check (stated
                                (fn [_row _inp ctx]
                                  (let [p (:principal ctx)]
                                    (cond
                                      (a-person? ctx) (t/allow)
                                      (holds/approved-hold? ctx kind nil) (t/allow)
                                      (for-a-person? prefix p) (t/deny)
                                      :else (t/deny {:evidence {:refused refused}}))))
                                (list 'a-person-or-their-agent-proposes kind prefix refused))}))))

   :a-person-or-their-agent-approves
   ;; the approve door's wall. A person passes; an agent that acts for a
   ;; person is HELD, and the Allow replays it as the person, so the
   ;; four-eyes wall reads the person who decided. An agent acting for
   ;; nobody, and an outside principal, are refused outright.
   (fn [w {:keys [prefix noun shown]}]
     (let [refused (get-in w [:a-person-or-their-agent-approves :refused])
           shown (or shown (default-shown noun))]
       (g/guard (merge {:name :a-person-or-their-agent-approves :hold :agents
                        :reads [:principal :storage] :vars [:shown]}
                       (texts w :a-person-or-their-agent-approves)
                       {:check (stated
                                (fn [row _inp ctx]
                                  (let [p (:principal ctx)]
                                    (cond
                                      (a-person? ctx) (t/allow)
                                      (for-a-person? prefix p)
                                      (let [s (shown row ctx)]
                                        (t/deny {:vars {:shown s} :evidence {:shown s}}))
                                      :else
                                      (t/deny {:vars {:shown ""}
                                               :evidence {:refused refused}}))))
                                (list 'a-person-or-their-agent-approves prefix refused))}))))

   :the-creator-does-not-decide
   ;; the four-eyes wall, the held call's `the-caller-does-not-decide`
   ;; over the field the row names its proposer in
   (fn [w _]
     (let [{:keys [open explain]} (:the-creator-does-not-decide w)]
       (assoc (g/not-the-field :created_by {:name :the-creator-does-not-decide
                                            :explain explain})
              :open open)))

   :the-engine-asks-again
   (fn [w _]
     (g/guard (merge {:name :the-engine-asks-again :reads [:principal] :hide true}
                     (texts w :the-engine-asks-again)
                     {:check (stated (fn [_row _inp ctx]
                                       (if (= :system (get-in ctx [:principal :type]))
                                         (t/allow)
                                         (t/deny)))
                                     '(fn [_row _inp ctx]
                                        (if (= :system (get-in ctx [:principal :type]))
                                          (t/allow)
                                          (t/deny))))})))})

(defn- guard-words [words]
  (merge-with merge (default-guard-words (:noun words)) (:guards words)))

(defn guard
  "One expanded guard, by its name, made with a kind's `:words`: what a
  door of the kind's own names, as `rotate` of `integration` names
  `a-person-holds-it` (R-1.17d). `opts` gives `:kind`, `:prefix` and
  `:shown` to the guards that read them."
  ([words k] (guard words k nil))
  ([words k opts]
   (if-some [build (get builders k)]
     (build (guard-words words) (assoc opts :noun (:noun words)))
     (throw (t/definition-error
             (str "outside-principal: no expanded guard is named " (pr-str k)
                  "; they are " (vec (sort (keys builders)))))))))

(defn guards
  "Every expanded guard, by its name, made with a kind's `:words`."
  ([words] (guards words nil))
  ([words opts]
   (into {} (map (fn [k] [k (guard words k opts)])) (keys builders))))

;; ── the birth step and the handlers ─────────────────────────────────

(defn- birth
  "The expanded birth step (R-1.17e). The proposer is whoever made the
  row: on the replay of a held create that is the agent, and the person
  whose Allow ran it is kept beside it, so the four-eyes wall reads the
  agent."
  [kind]
  (fn [row ctx]
    (let [allowed (or (some-> (holds/allowed-hold ctx kind nil)
                              (get-in [:data :decided_by]) str not-empty)
                      (some-> (get-in ctx [:principal :allowed-by]) str not-empty))]
      (update row :data #(cond-> (assoc % :created_by (str (get-in ctx [:principal :id])))
                           allowed (assoc :allowed_by allowed))))))

(defn- grant-maker
  "The expanded `approve` handler (R-1.17b). The grant is born beside
  the verdict, in its transaction: offered by the approver to the row,
  and accepted by the engine, because the approver's tap is the
  consent. A re-approve after a rescope makes it over the grant the row
  names: the old one goes in the same transaction, so no live grant
  stays behind that nobody wears."
  [{:keys [prefix scope grant before-grant]} actor]
  (let [field (:field scope)]
    (stated
     (fn [row _inp ctx]
       (let [row (if before-grant (before-grant row ctx) row)
             wanted (not-empty (get-in row [:data field]))
             res ((:create ctx) :grant
                  (cond-> {:audience (principal-id prefix row)}
                    wanted (assoc :scope (grants/merge-scope wanted))))
             gid (str (get-in res [:row :id]))
             old (some-> (get-in row [:data grant]) str not-empty)
             old-row (when (and old (:read ctx)) ((:read ctx) :grant old))]
         ((:invoke ctx) :grant gid :accept {} {:as actor})
         (when (contains? #{:offered :accepted} (some-> (:state old-row) keyword))
           ((:invoke ctx) :grant old :revoke {} {:as actor}))
         (update row :data #(-> %
                                (dissoc :widened_by)
                                (assoc grant gid
                                       :approved_by (str (get-in ctx [:principal :id])))))))
     (list 'mint-the-grant prefix field grant (some? before-grant) (:id actor)))))

(defhandler note-the-widening [row inp _ctx]
  (update row :data assoc :widened_by (:widened_by inp)))

;; ── the expansion ───────────────────────────────────────────────────

(def ^:private parameters
  #{:prefix :scope :grant :when :decider :guards :before-grant :shown :words})

(def ^:private door-guards
  "Each expanded door and its expanded guards, in their sequence."
  {:create [:a-person-or-their-agent-proposes]
   :approve [:a-person-or-their-agent-approves :the-creator-does-not-decide]
   :pause [:a-person-holds-it]
   :resume [:a-person-holds-it]
   :rescope [:the-engine-asks-again]
   :retire [:a-person-holds-it]})

(defn- field-names [{:keys [scope grant]}]
  [grant (:field scope) :widened_by :created_by :allowed_by :approved_by])

(defn- entry-names [schema]
  (when (vector? schema)
    (map first (filter vector? (rest schema)))))

(defn- refuse [kind & parts]
  (throw (t/definition-error
          (apply str (some-> kind name) " :outside-principal: " parts)
          {:check :outside-principal})))

(defn- check!
  "The key's own gate: every parameter known and well formed, and no
  part of the expansion written by hand (R-1.20)."
  [{:keys [kind] :as rmap}]
  (let [{:keys [prefix scope grant decider guards before-grant shown words] :as op}
        (:outside-principal rmap)
        no (fn [& parts] (apply refuse kind parts))]
    (when-not (map? op) (no "is a map of parameters"))
    (when-some [ks (seq (remove parameters (keys op)))]
      (no "names " (vec ks) ", which is no parameter; they are " (vec (sort parameters))))
    (when-not (and (string? prefix) (not (str/blank? prefix)))
      (no ":prefix is the id prefix of the principal, as \"integration:\""))
    (when-not (and (map? scope) (= #{:field :author} (set (keys scope))) (keyword? (:field scope)))
      (no ":scope is {:field <the scope field> :author :law}"))
    (when-not (= :law (:author scope))
      (no ":scope :author " (pr-str (:author scope)) " is not built: only :law expands; "
          ":person and its restate (R-1.18) come with the peer kind"))
    (when-not (keyword? grant) (no ":grant names the grant field"))
    (when (contains? op :when)
      (no ":when is not built: it comes with the peer kind (R-1.19)"))
    (when-not (= :four-eyes decider)
      (no ":decider " (pr-str decider) " is not built: only :four-eyes expands; "
          ":owner-bounded comes with the serve bound (R-10.8)"))
    (doseq [[k f] {:before-grant before-grant :shown shown}]
      (when (and (some? f) (not (fn? f))) (no k " is a function of [row ctx]")))
    (when (some? guards)
      (when-not (map? guards) (no ":guards is {door {:before [...] :after [...]}}"))
      (doseq [[door slots] guards]
        (when-not (contains? door-guards door)
          (no ":guards names " (pr-str door) ", which is no expanded door; they are "
              (vec (sort (keys door-guards)))))
        (when-not (and (map? slots) (every? #{:before :after} (keys slots))
                       (every? vector? (vals slots)))
          (no ":guards " door " is {:before [...] :after [...]}"))
        (doseq [gd (mapcat val slots)
                :when (contains? (set (door-guards door)) (:name gd))]
          (no ":guards " door " names " (:name gd) ", which the expansion makes already"))))
    (when-not (map? words) (no ":words is a map"))
    (when-some [ks (seq (remove #{:noun :actor :guards :doors :fields} (keys words)))]
      (no ":words names " (vec ks) "; it takes :noun, :actor, :guards, :doors and :fields"))
    (when-not (and (string? (:noun words)) (not (str/blank? (:noun words))))
      (no ":words :noun is the kind in words"))
    (when-not (and (string? (get-in words [:actor :id])) (string? (get-in words [:actor :display])))
      (no ":words :actor is {:id :display} of the system actor"))
    (doseq [[k ts] (:guards words)]
      (when-not (contains? builders k) (no ":words :guards names " k ", which is no expanded guard"))
      (when-some [x (seq (remove #{:open :explain :refused} (keys ts)))]
        (no ":words :guards " k " names " (vec x) "; a guard's texts are :open, :explain and :refused")))
    (doseq [[k d] (:doors words)]
      (when (or (= :create k) (not (contains? door-guards k)))
        (no ":words :doors names " k ", which is no expanded door"))
      (when-some [x (seq (remove #{:display :one-way :consequence} (keys d)))]
        (no ":words :doors " k " names " (vec x) "; a door's texts are :display, :one-way and :consequence")))
    (doseq [[k f] (:fields words)]
      (when-not (some #{k} (field-names op)) (no ":words :fields names " k ", which is no expanded field"))
      (when-some [x (seq (remove #{:label :help} (keys f)))]
        (no ":words :fields " k " names " (vec x) "; a field's texts are :label and :help")))
    (when-not (vector? (:schema rmap)) (no "the kind declares its own :schema, as [:map ...]"))
    (doseq [k [:states :initial :terminal :create-guards]
            :when (contains? rmap k)]
      (no k " is the expansion's: the key is its one home"))
    (doseq [d (keys door-guards)
            :when (contains? (:actions rmap) d)]
      (no "the door " d " is the expansion's: the key is its one home"))
    (when-some [fs (seq (distinct (filter (set (field-names op))
                                          (concat (entry-names (:schema rmap))
                                                  (entry-names (:create-schema rmap))))))]
      (no "the fields " (vec fs) " are the expansion's: the key is their one home"))))

(defn- with-fields
  "`schema` with `added` after the last field that `create-schema` also
  has (R-1.17c), or at its end."
  [schema create-schema added]
  (let [[head entries] (split-with (complement vector?) schema)
        own (set (entry-names create-schema))
        at (inc (or (last (keep-indexed (fn [i [k]] (when (own k) i)) entries))
                    (dec (count entries))))]
    (into (vec head) (concat (take at entries) added (drop at entries)))))

(defn- fields [{:keys [scope grant]} fw]
  (let [shown (fn [k] (select-keys (get fw k) [:label :help]))
        who (fn [k] [k {:optional true :x-ref {:principal true} :x-display (shown k)}
                     [:maybe [:string {:max 200}]]])]
    [[grant {:optional true :kind :grant :x-display (shown grant)}
      [:maybe :waymark/ref]]
     [(:field scope) {:optional true :x-display (shown (:field scope))}
      [:maybe grants/scope-schema]]
     [:widened_by {:optional true :x-display (shown :widened_by)}
      [:maybe grants/scope-schema]]
     (who :created_by)
     (who :allowed_by)
     (who :approved_by)]))

(defn- door
  "An expanded door with its texts from the words: the safety flags stay
  expanded, the sentences are the kind's."
  [dw k m]
  (let [{:keys [display one-way consequence]} (get dw k)]
    (cond-> (assoc m :display display)
      one-way (assoc-in [:safety :one-way] one-way)
      consequence (assoc-in [:safety :consequence] consequence))))

(defn- leaves? [a state]
  (let [from (:from a)]
    (contains? (if (coll? from) (set from) #{from}) state)))

(defn expand
  "The `:outside-principal` key → ordinary states, doors, guards, fields
  and a birth step (R-1.17). The kind's own doors, fields and
  `:on-create` stay; the expanded birth step runs before its own."
  [rmap]
  (check! rmap)
  (register-prefix! (get-in rmap [:outside-principal :prefix]))
  (let [{:keys [kind]} rmap
        {:keys [prefix guards shown words] :as op} (:outside-principal rmap)
        noun (:noun words)
        gw (guard-words words)
        opts {:kind kind :prefix prefix :noun noun :shown (or shown (default-shown noun))}
        made (into {} (map (fn [[k build]] [k (build gw opts)])) builders)
        slot (fn [d] (vec (concat (get-in guards [d :before])
                                  (map made (door-guards d))
                                  (get-in guards [d :after]))))
        dw (merge-with merge (default-door-words noun) (:doors words))
        fw (merge-with merge (default-field-words op) (:fields words))
        actor (engine-actor words)
        doors {:approve
               (door dw :approve
                     {:from #{:proposed} :to :live
                      :guards (slot :approve)
                      :touches [{:kind :grant :action :create}
                                {:kind :grant :action :accept}
                                {:kind :grant :action :revoke}]
                      :safety {:idempotent true :reversible false :confirm false}
                      :handler (grant-maker op actor)})
               :pause
               (door dw :pause
                     {:from #{:live} :to :paused
                      :guards (slot :pause)
                      :safety {:idempotent true :reversible true :confirm false}})
               :resume
               (door dw :resume
                     {:from #{:paused} :to :live
                      :guards (slot :resume)
                      :safety {:idempotent true :reversible true :confirm false}})
               :rescope
               (door dw :rescope
                     {:from #{:live :paused} :to :proposed
                      :input [:map [:widened_by grants/scope-schema]]
                      :waives #{:edit-shape}
                      :guards (slot :rescope)
                      :handler note-the-widening
                      :safety {:idempotent true :reversible false :confirm false}})
               :retire
               (door dw :retire
                     {:from #{:proposed :live :paused} :to :retired
                      :guards (slot :retire)
                      :safety {:idempotent true :reversible false :confirm true}})}
        born (birth kind)
        own (:on-create rmap)]
    (cond-> (-> rmap
                (dissoc :outside-principal)
                (assoc :states [:proposed :live :paused :retired]
                       :initial :proposed
                       :schema (with-fields (:schema rmap) (:create-schema rmap) (fields op fw))
                       :create-guards (slot :create)
                       :on-create (if own
                                    (fn birth [row ctx] (own (born row ctx) ctx))
                                    born))
                (update :actions #(merge doors %)))
      (not-any? #(leaves? % :retired) (vals (:actions rmap)))
      (assoc :terminal #{:retired}))))

(declaration/register-key! :outside-principal expand)
