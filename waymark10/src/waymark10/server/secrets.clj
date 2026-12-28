(ns waymark10.server.secrets
  "The secret (ticket 8cd850fa): a credential the owner enters once,
  that no grant ever reads, and that a power call names by reference.

  THE VALUE IS WRITE-ONLY. `value` is a `:secret` field, so no
  projection carries it — no get, query, history, export or event
  frame — and no door records, so it is in no transition's inputs. A
  person writes it at create or through `replace`, and nobody else: a
  seat may create a row WITHOUT a value, as a request the owner fills.

  A CALL NAMES IT BY ITS ID. An argument whose tool input schema says
  `x-secret-ref: true` takes a secret row's id. `resolve-refs!` puts
  the value in its place at the one point the engine hands a call to a
  server (mcp-servers/call!), so the held call's `forward`, the
  caller's own transcript and every log keep the id. Each forward
  stamps `used_at` through the engine's hidden `used` door. What the
  server answers is `scrub`bed of every value it was given, and the
  transcript's second pass learns every value (`values`), so an echo
  is scrubbed too. Scrubbing reads every spelling of a value (`forms`),
  a forward's error is scrubbed as its answer is (`scrub-error`), and
  an argument no secret can fill refuses by its name and type before
  any value is read (`shape-problem`, ticket 7daae831).

  ONE PERSON COPIES IT (ticket c33f3cc1). The person who entered the
  value (`copy_by`) copies it to their clipboard from the row's own page
  in Waymark, in their own browser: `copy!` is read by one route,
  routes.secret-copy, which answers only a signed session cookie with
  no bearer, grant or peer behind it. No door reads the value, so no
  agent, seat, grant, app act or peer reaches it, whatever its scope.
  Each copy is recorded through the engine's hidden `copied` door: who
  and when, never the value. A value the engine minted has no copier,
  and `not_copyable` says why.

  THE SAME PERSON SHOWS IT (ticket 84de092e). `show!` is the copy's
  twin, read by the same route's /show for the same person: the page
  draws the value for a short time instead of handing it to a
  clipboard. Each show is recorded through the hidden `shown` door,
  apart from the copies: who and when, never the value."
  (:require [clojure.string :as str]
            [clojure.walk :as walk]
            [waymark10.guards :as g]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.server.invoke :as inv]
            [waymark10.server.problems :as p]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(def engine-actor
  "The system actor a forward stamps `used_at` as."
  (t/principal {:id "waymark10-secrets" :type :system
                :display "Secrets"}))

;; ── guards ──────────────────────────────────────────────────────────

(defn- a-person? [ctx]
  (= :human (get-in ctx [:principal :type])))

;; the engine's own hand writes a value it minted itself, as a pull runner
;; link's token (ticket b36f13bb): no agent ever holds it, and the log
;; names the engine actor
(defn- the-engine? [ctx]
  (= :system (get-in ctx [:principal :type])))

(g/defguard a-person-enters-the-value
  {:judges [:value]
   :reads [:principal]
   :explain "A secret's value is the owner's to enter, by hand, unless the engine minted it. Make the row without a value, and the owner fills it through replace."
   :remedies [:secret/create]}
  [_row inp ctx]
  (if (or (nil? (:value inp)) (a-person? ctx) (the-engine? ctx))
    (t/allow)
    (t/deny)))

(g/defguard the-owner-fills-the-value
  {:reads [:principal]
   :open "No door changes who the caller is: ask the owner to enter the value."
   :explain "A secret's value is entered by a person, or minted by the engine, and no agent sees it or writes it."}
  [_row _inp ctx]
  (if (or (a-person? ctx) (the-engine? ctx)) (t/allow) (t/deny)))

(g/defguard the-engine-stamps-the-use
  {:reads [:principal]
   :hide true
   :explain "The engine stamps a secret's use when it forwards a call that names it."}
  [_row _inp ctx]
  (if (= :system (get-in ctx [:principal :type]))
    (t/allow)
    (t/deny)))

(g/defguard the-engine-records-the-copy
  {:reads [:principal]
   :hide true
   :explain "The engine records a copy when the person who entered the value copies it from the row's own page."}
  [_row _inp ctx]
  (if (the-engine? ctx) (t/allow) (t/deny)))

(g/defguard the-engine-records-the-show
  {:reads [:principal]
   :hide true
   :explain "The engine records a show when the person who entered the value shows it on the row's own page."}
  [_row _inp ctx]
  (if (the-engine? ctx) (t/allow) (t/deny)))

(g/defguard the-engine-retires-it
  {:reads [:principal]
   :hide true
   :explain "The engine retires a secret it minted once the row that named it lets go of it, as a peer's dropped or replaced key."}
  [_row _inp ctx]
  (if (the-engine? ctx) (t/allow) (t/deny)))

;; ── handlers ────────────────────────────────────────────────────────

(def ^:private minted-why
  "The engine minted this value for its own use and no person entered it, so nobody copies it.")

(defn- entered-by
  "What entering a value writes beside it: the person who may copy it,
  or, when the engine minted it, why nobody may."
  [ctx]
  (if (a-person? ctx)
    {:copy_by (str (get-in ctx [:principal :id])) :not_copyable nil}
    {:copy_by nil :not_copyable minted-why}))

(defn- born [row ctx]
  (let [filled? (some? (get-in row [:data :value]))]
    (update row :data
            (fn [data]
              (cond-> (assoc data
                             :created_by (str (get-in ctx [:principal :id]))
                             :value_set_at (when filled? (:now ctx)))
                filled? (merge (entered-by ctx)))))))

(defhandler replace-value [row inp ctx]
  (update row :data
          (fn [data]
            (cond-> (merge (assoc data :value (:value inp) :value_set_at (:now ctx))
                           (entered-by ctx))
              (contains? inp :note) (assoc :note (:note inp))))))

(defhandler stamp-used [row _inp ctx]
  (assoc-in row [:data :used_at] (:now ctx)))

(defhandler stamp-copied [row inp ctx]
  (update row :data assoc :copied_at (:now ctx) :copied_by (str (:by inp))))

(defhandler stamp-shown [row inp ctx]
  (update row :data assoc :shown_at (:now ctx) :shown_by (str (:by inp))))

(defhandler clear-value [row _inp _ctx]
  (assoc-in row [:data :value] nil))

;; ── the kind ────────────────────────────────────────────────────────

(def ^:private name-field
  [:name {:x-display
          {:raw true
           :label "The name"
           :help "What the secret is called where it is used, as TS_OAUTH_SECRET."}}
   [:string {:min 1 :max 120}]])

(def ^:private note-field
  [:note {:optional true
          :examples ["The Tailscale OAuth client secret the tofu workflow reads; it is under Settings, OAuth clients."]
          :x-display
          {:widget "prose"
           :label "What it opens"
           :help "One sentence for the owner: what this credential is for and where to find it."}}
   [:maybe [:string {:max 480}]]])

(def ^:private value-help
  "The credential itself. The engine holds it and never shows it again.")

(defn- empty-card
  "A secret's setup card (docs/spec-first-run.md R-5.2): while no value
  is entered, the token to paste, with the permissions the kit's pull
  request needs (R-8.3), workflows included."
  [row _]
  (let [d (:data row)]
    (when (and (nil? (:value d)) (nil? (:value_set_at d)))
      (str "Paste your GitHub token: a fine-grained token on the repository, "
           "with contents, pull requests, actions and workflows read and write. "
           "It is never shown back."))))

(defresource secret
  {:kind :secret
   :plural "secrets"
   :purpose {:what "A write-only value, named by its id, that the engine substitutes when it forwards a call and scrubs from the answer."
             :when "Use it to hold a token or a password a server needs, so that no row, log or answer ever shows it."}
   :states [:active :retired]
   :initial :active
   :terminal #{:retired}
   :nav :system
   :summary "{data.name} · {state}"
   :label-template "{data.name}"
   :schema
   [:map
    name-field
    note-field
    ;; never rendered, never filterable, and never in a transition's
    ;; recorded inputs — which is why no door here records
    [:value {:optional true
             :secret true
             :at-rest :encrypted
             :x-display
             {:hidden true
              :label "The value"
              :spelled-by-hand "Written by the owner at create or through replace; never shown again."}}
     [:maybe [:string {:min 1 :max 4000}]]]
    [:created_by {:optional true
                  :x-ref {:principal true}
                  :x-display
                  {:label "Asked for by"
                   :help "Who made the row. Engine-written."}}
     [:maybe [:string {:max 200}]]]
    ;; not `updated_at`: every kind table carries that column already
    [:value_set_at {:optional true
                    :x-display
                    {:label "Value entered"
                     :help "When the owner last entered the value. Engine-written."}}
     [:maybe :waymark/instant]]
    [:used_at {:optional true
               :x-display
               {:label "Last used"
                :help "When the engine last put the value into a call. Engine-written."}}
     [:maybe :waymark/instant]]
    [:copy_by {:optional true
               :x-ref {:principal true}
               :x-display
               {:label "May copy it"
                :help "The person who entered the value: the one person who may copy it, from this row's own page in Waymark. Engine-written."}}
     [:maybe [:string {:max 200}]]]
    [:not_copyable {:optional true
                    :x-display
                    {:widget "prose"
                     :label "Why nobody copies it"
                     :help "Said when the value cannot be copied by design. Engine-written."}}
     [:maybe [:string {:max 480}]]]
    [:copied_at {:optional true
                 :x-display
                 {:label "Last copied"
                  :help "When the value was last copied to a clipboard. Engine-written."}}
     [:maybe :waymark/instant]]
    [:copied_by {:optional true
                 :x-ref {:principal true}
                 :x-display
                 {:label "Last copied by"
                  :help "Who copied it then; the value itself is never written down. Engine-written."}}
     [:maybe [:string {:max 200}]]]
    [:shown_at {:optional true
                :x-display
                {:label "Last shown"
                 :help "When the value was last shown on this row's own page. Engine-written."}}
     [:maybe :waymark/instant]]
    [:shown_by {:optional true
                :x-ref {:principal true}
                :x-display
                {:label "Last shown to"
                 :help "Who it was shown to then; the value itself is never written down. Engine-written."}}
     [:maybe [:string {:max 200}]]]]
   :create-schema
   [:map
    name-field
    note-field
    [:value {:optional true
             :secret true
             :x-display
             {:raw true
              :label "The value"
              :help "The credential itself. The engine holds it and never shows it again. Leave it empty to ask the owner for it."}}
     [:maybe [:string {:min 1 :max 4000}]]]]
   :filterable {:state #{:eq :in}
                :name #{:eq}}
   :sortable {:fields [:name] :default "name"}
   :unique [[:name]]
   :no-own-surface "A secret is a value of the house; only a grant that names the kind shows that one exists."
   ;; a credential is the house's: only a manager makes or fills one
   ;; (R-3.2), and a person still enters the value
   :create-guards [a-person-enters-the-value roles/a-manager]
   ;; a secret with no value waits on the solo owner (R-5.2)
   :owner-card empty-card
   :on-create born
   :actions
   {:replace
    {:from #{:active} :to :active
     :input [:map
             [:value {:x-display
                      {:raw true
                       :label "The value"
                       :help value-help}}
              [:string {:min 1 :max 4000}]]
             note-field]
     ;; NOT :record: this input carries the credential, and a recorded
     ;; action persists its raw inputs into the log.
     :guards [the-owner-fills-the-value roles/a-manager]
     :edit {:prefill [:note] :fence true}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The secret holds the value this replace enters; the old one is not kept."}
     :handler replace-value
     :display {:label "Enter the value" :style :primary :order 1
               :description "Enter or replace the credential; it is never shown again"}}
    :used
    {:from #{:active} :to :active
     :guards [the-engine-stamps-the-use]
     ;; an in-state door with no input would replay its last outcome
     :replay false
     :safety {:idempotent true :reversible false :confirm false
              :one-way "Bookkeeping the engine writes as it forwards a call; the next forward moves it again."}
     :handler stamp-used
     :display {:label "Used"}}
    ;; ticket c33f3cc1: routes.secret-copy records a person's copy here,
    ;; as the engine; the value is in no input and no answer of it
    :copied
    {:from #{:active} :to :active
     :input [:map [:by [:string {:min 1 :max 200}]]]
     :guards [the-engine-records-the-copy]
     :replay false
     :safety {:idempotent true :reversible false :confirm false
              :one-way "Bookkeeping the engine writes when the person copies the value; the next copy moves it again."}
     :handler stamp-copied
     :display {:label "Copied"}}
    ;; ticket 84de092e: the same route's /show records a show here, as
    ;; the engine; the value is in no input and no answer of it
    :shown
    {:from #{:active} :to :active
     :input [:map [:by [:string {:min 1 :max 200}]]]
     :guards [the-engine-records-the-show]
     :replay false
     :safety {:idempotent true :reversible false :confirm false
              :one-way "Bookkeeping the engine writes when the person shows the value; the next show moves it again."}
     :handler stamp-shown
     :display {:label "Shown"}}
    ;; ticket a1a5a520: a secret the engine minted for a row that no
    ;; longer names it (a peer's lapsed or replaced key) is retired by
    ;; the engine's hand, and its value goes with it
    :retire
    {:from #{:active} :to :retired
     :guards [the-engine-retires-it]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The value is cleared and the secret is no longer used; nothing names it any more."}
     :handler clear-value
     :display {:label "Retired"}}}})

;; ── by reference ────────────────────────────────────────────────────

(defn- rdef-of [eng] (get (inv/resources eng) :secret))

(defn- row-of [eng id]
  (when-some [rd (rdef-of eng)]
    (let [st (:storage eng)]
      (some->> (store/with-tx st
                 (fn [tx] (store/load-row st tx :secret (str id) {})))
               (inv/decode-row rd)))))

(defn copier
  "Who may copy this row's value: the person who entered it, or, on a
  row filled before `copy_by` was kept, the one who made it. nil when
  nobody may: no value yet, the row retired, or a value the engine
  minted (`not_copyable` says so). `row` is a decoded row or an
  envelope, its state a keyword or a string."
  [row]
  (let [d (:data row)]
    (when (and (= "active" (some-> (:state row) name))
               (some? (:value_set_at d))
               (str/blank? (str (:not_copyable d))))
      (let [who (or (:copy_by d) (:created_by d))]
        (some-> (if (map? who) (:id who) who) str not-empty)))))

(defn- entered-in-log
  "Who entered the value of a row filled before `copy_by` was kept
  (ticket 4854db7a): the actor of the newest `replace` in the row's
  log, when that actor is a person. :none when the log has no
  replace, nil when its newest one is no person's."
  [eng id]
  (let [st (:storage eng)
        ts (store/with-tx st
             #(store/transitions st % {:kind :secret :resource-id (str id)} {}))
        r (last (filter #(= "replace" (some-> (:action %) name)) ts))]
    (cond
      (nil? r) :none
      (= "human" (some-> (get-in r [:actor :type]) name))
      (some-> (get-in r [:actor :id]) str not-empty))))

(defn- copier-of
  "`copier`, with the row's log read for a value entered before
  `copy_by` was kept: the person whose replace entered it, or, with no
  replace, the one who made the row."
  [eng id row]
  (when-some [who (copier row)]
    (if (some? (get-in row [:data :copy_by]))
      who
      (let [e (entered-in-log eng id)]
        (if (= :none e) who e)))))

(defn refusal
  "Why `pid`, signed in in their own browser, does not copy secret
  `id`: the one cause that applied, said to them. nil when they may,
  or when there is no such row. `verb` (\"copy\", the default, or
  \"show\") is the control they pressed: the rule is the copy's, the
  sentence says their word (ticket 20c7c7d8)."
  ([eng id pid] (refusal eng id pid "copy"))
  ([eng id pid verb]
   (when-some [row (row-of eng id)]
     (let [d (:data row)]
       (cond
         (not= "active" (some-> (:state row) name))
         (str "This secret is retired, and its value went with it, so there is nothing to " verb ".")
         (or (nil? (:value_set_at d)) (str/blank? (str (:value d))))
         (str "No value is entered, so there is nothing to " verb ".")
         (not (str/blank? (str (:not_copyable d))))
         (str (:not_copyable d))
         (not= (str pid) (copier-of eng id row))
         (str "You did not enter this value, so you do not " verb
              " it: only the person who entered it does."))))))

(defn- hand-out!
  "→ the value of secret `id` when `pid` is its copier (`copier`, with
  the log read for a row filled before `copy_by` was kept), after the
  engine walks `door` to record it on the row (who and when, never the
  value); nil otherwise."
  [eng id pid door]
  (when-some [row (row-of eng id)]
    (let [v (some-> (get-in row [:data :value]) str not-empty)]
      (when (and v (some? pid) (= (str pid) (copier-of eng id row)))
        (inv/invoke! eng :secret (str id) door {:by (str pid)}
                     {:principal engine-actor})
        v))))

(defn copy!
  "→ the value of secret `id` for its copier `pid`, the copy recorded
  on the row; nil otherwise (`hand-out!`). One of the two reads of a
  value that leave the engine, and only routes.secret-copy makes it,
  for a person's own browser."
  [eng id pid]
  (hand-out! eng id pid :copied))

(defn show!
  "→ the value of secret `id` for its copier `pid`, the show recorded
  on the row; nil otherwise (`hand-out!`). The other read of a value
  that leaves the engine (ticket 84de092e), made by the same route for
  the same person."
  [eng id pid]
  (hand-out! eng id pid :shown))

(declare forms)

(defn values
  "Every value a secret row holds, in each of its `forms`: what the
  transcript's second pass scrubs."
  [eng]
  (if-some [rd (rdef-of eng)]
    (let [st (:storage eng)]
      (into #{}
            (comp (keep #(some-> (get-in (inv/decode-row rd %) [:data :value])
                                 str not-empty))
                  (mapcat forms))
            (store/with-tx st
              (fn [tx] (store/query-rows st tx :secret {} {:limit 1000})))))
    #{}))

(defn value-of
  "→ nil when `id` names no secret row; otherwise {:value v}, where v is
  nil while the owner has not filled the row. Reads only, with no
  `used_at` stamp: the webhook deliverer asks at every delivery, and a
  stamp is a transition the deliverer would then deliver."
  [eng id]
  (when-some [row (row-of eng id)]
    {:value (some-> (get-in row [:data :value]) str not-empty)}))

(defn value-named
  "`value-of` for the secret row whose `name` is `nm` (names are unique):
  → nil when no row has that name, otherwise {:value v}. Reads only.
  A seed-made row keeps its name across a reset while its id is new,
  so a configuration that names a row by name survives the reset."
  [eng nm]
  (when-some [rd (rdef-of eng)]
    (let [st (:storage eng)]
      (when-some [row (some->> (store/with-tx st
                                 (fn [tx] (first (store/query-rows st tx :secret {:name (str nm)}
                                                                   {:limit 1}))))
                               (inv/decode-row rd))]
        {:value (some-> (get-in row [:data :value]) str not-empty)}))))

(defn ref-fields
  "The argument names a tool's input schema marks `x-secret-ref: true`."
  [input-schema]
  (into #{}
        (keep (fn [[k prop]]
                (when (true? (or (get prop :x-secret-ref)
                                 (get prop "x-secret-ref")))
                  (name k))))
        (or (get input-schema :properties)
            (get input-schema "properties"))))

(def ref-form
  "What an `x-secret-ref` argument takes, in the words a caller reads."
  "the id of a secret row (waymark_query kind secret), bare: no prefix, and not its name")

(defn describe-refs
  "`input-schema` with the accepted form said in the description of
  each `x-secret-ref` property, so a caller reads it where it reads the
  tool and does not guess."
  [input-schema]
  (let [pk (some #(when (contains? input-schema %) %) [:properties "properties"])
        dk (if (string? pk) "description" :description)
        form (str "Takes " ref-form ". The engine puts the secret's value in its place.")]
    (reduce
     (fn [schema field]
       (let [k (some #(when (contains? (get schema pk) %) %)
                     [(keyword field) field])]
         (update-in schema [pk k dk]
                    #(if (str/blank? (str %)) form (str % " " form)))))
     input-schema
     (sort (ref-fields input-schema)))))

(defn- no-such [field id]
  (str "No secret " (pr-str id) ". The argument `" field
       "` takes " ref-form "."))

(defn- no-such-secret [field id]
  (p/problem :not-found 404 "Not found" {:detail (no-such field id)}))

(defn ref-problem
  "The sentence for the first ref argument of `args` that names no
  secret row, saying the form a ref takes, or nil. `known?` answers
  whether an id names a row: the reader is the caller's, so a guard
  judges inside its own transaction."
  [input-schema args known?]
  (some (fn [field]
          (when-some [k (some #(when (contains? args %) %) [(keyword field) field])]
            (let [id (str (get args k))]
              (when-not (known? id)
                (no-such field id)))))
        (sort (ref-fields input-schema))))

(defn- prop-of [input-schema field]
  (let [props (or (get input-schema :properties)
                  (get input-schema "properties"))]
    (or (get props (keyword field)) (get props field))))

(defn- declared-types
  "The JSON types a property declares, as a set of strings, or nil."
  [prop]
  (let [ty (or (get prop :type) (get prop "type"))]
    (cond (nil? ty) nil
          (sequential? ty) (into #{} (map name) ty)
          :else #{(name ty)})))

(defn shape-problem
  "[field sentence] for the first ref argument of `args` no secret can
  fill, or nil. A ref is a row id, a string, and the value the engine
  puts in its place is a string: an argument the caller sent as
  anything else, or a property declaring a type a string is not,
  refuses here, BEFORE any value is read — so the refusal names the
  argument and the type and can quote no value (ticket 7daae831)."
  [input-schema args]
  (some (fn [field]
          (when-some [k (some #(when (contains? args %) %) [(keyword field) field])]
            (let [types (declared-types (prop-of input-schema field))]
              (cond
                (not (string? (get args k)))
                [field (str "The argument `" field "` takes " ref-form
                            ", a string.")]

                (and types (not (contains? types "string")))
                [field (str "The argument `" field "` is declared "
                            (str/join " or " (sort types))
                            ", but a secret's value is a string: no secret fills it.")]))))
        (sort (ref-fields input-schema))))

(defn- check-shape! [input-schema args]
  (when-some [[field sentence] (shape-problem input-schema args)]
    (throw (p/schema-invalid :call {(keyword field) [sentence]}))))

(defn check-refs!
  "Refuses when a ref argument of `args` has a shape no secret fills
  (`shape-problem`) or names no secret row, saying the form a ref
  takes. Reads only: it is what a call is judged by BEFORE it is held,
  so a person's tap is never spent on a reference that could not
  resolve. A row the owner has not filled yet passes; the owner may
  fill it before the tap."
  [eng input-schema args]
  (check-shape! input-schema args)
  (when-some [problem (ref-problem input-schema args #(some? (row-of eng %)))]
    (throw (p/problem :not-found 404 "Not found" {:detail problem}))))

(defn- empty-problem
  "The refusal for a secret row that holds no value yet. It names the
  row by its name and its note, not only its id, and says who fills it,
  so the reader knows WHICH secret to enter and what it is for (ticket
  867f68bf)."
  [id row]
  (let [nm (some-> (get-in row [:data :name]) str not-empty)
        note (some-> (get-in row [:data :note]) str str/trim not-empty)]
    (p/problem :secret-empty 409 "Secret has no value"
               {:detail (str "The secret "
                             (if nm (str "`" nm "` (" id ")") (pr-str id))
                             " holds no value yet"
                             (when note (str " — " (str/replace note #"\.$" "")))
                             ". Its owner enters the value through the secret's replace door.")
                :secret (or nm id)})))

(defn empty-ref?
  "True when the secret row `id` names is there and holds no value yet;
  nil for an id that names no row, which `resolve-refs!` refuses."
  [eng id]
  (when-some [row (row-of eng (str id))]
    (str/blank? (str (get-in row [:data :value])))))

(defn resolve-refs!
  "→ {:args :values}: `args` with each ref argument's secret row id
  replaced by the value that row holds, and the set of values put in.
  Stamps `used_at` on each row. An argument of the wrong shape
  (`shape-problem`), a ref naming no row, or a row the owner has not
  filled yet, refuses."
  [eng input-schema args]
  (check-shape! input-schema args)
  (reduce
   (fn [acc field]
     (let [k (some #(when (contains? args %) %) [(keyword field) field])]
       (if (nil? k)
         acc
         (let [id (str (get args k))
               row (row-of eng id)
               v (get-in row [:data :value])]
           (when (nil? row)
             (throw (no-such-secret field id)))
           (when (str/blank? (str v))
             (throw (empty-problem id row)))
           (inv/invoke! eng :secret id :used {} {:principal engine-actor})
           (-> acc
               (assoc-in [:args k] v)
               (update :values conj v))))))
   {:args (or args {}) :values #{}}
   (sort (ref-fields input-schema))))

(def ^:private leaf-min
  "The shortest string inside a JSON value that is scrubbed on its own:
  a shorter one is too common a word to hide everywhere."
  4)

(defn- json-strings
  "Every string `s` holds when it is the JSON text of an object or an
  array; otherwise nil."
  [^String s]
  (when (re-find #"^\s*[\{\[]" s)
    (try
      (let [acc (volatile! [])]
        (walk/postwalk #(do (when (string? %) (vswap! acc conj %)) %)
                       (wire/read-json s))
        @acc)
      (catch Exception _ nil))))

(defn- json-escaped
  "`s` as it sits inside a JSON string: quotes and backslashes escaped."
  [^String s]
  (let [j (wire/write-json s)]
    (subs j 1 (dec (count j)))))

(defn forms
  "Every spelling of the value `v` an answer or an error may carry: the
  value, the value escaped inside a JSON string, and, when the value is
  JSON text, each string it holds, alone and escaped. A JSON
  {username, password} quoted back inside a server's JSON error never
  matched the raw value (ticket 7daae831)."
  [v]
  (let [s (str v)]
    (if (str/blank? s)
      #{}
      (into #{}
            (comp (mapcat (juxt identity json-escaped))
                  (remove str/blank?))
            (cons s (filter #(>= (count %) leaf-min) (json-strings s)))))))

(defn scrub
  "`x` with every one of `vals`, in each of its `forms`, replaced in
  every string it holds — the longest spelling first, so a whole value
  is redacted before any string inside it."
  [x vals]
  (let [vs (sort-by (comp - count) (into #{} (mapcat forms) vals))]
    (if (empty? vs)
      x
      (walk/postwalk
       (fn [v]
         (if (string? v)
           (reduce (fn [^String s ^String secret]
                     (str/replace s secret "[redacted:secret]"))
                   v vs)
           v))
       x))))

(defn scrub-error
  "`e` with every one of `vals` scrubbed from its message and its data:
  what a forward rethrows, so a server's refusal that quotes an
  argument back carries no value. A problem keeps its data, scrubbed,
  and loses its cause, whose message may quote the value too; any other
  failure is rethrown as it is unless its message holds a value, and
  then becomes an ex-info with the scrubbed message."
  [^Throwable e vals]
  (let [msg (str (ex-message e))
        msg' (scrub msg vals)]
    (cond
      (instance? clojure.lang.ExceptionInfo e)
      (let [data (ex-data e)
            data' (scrub data vals)]
        (if (and (= msg msg') (= data data'))
          e
          (ex-info msg' data')))

      (not= msg msg') (ex-info msg' {})
      :else e)))
