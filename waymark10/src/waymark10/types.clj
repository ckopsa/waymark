(ns waymark10.types
  "The universal base: verdicts, safety, principals, the invocation
  context. Everything is a plain map with a constructor that validates
  at declaration time — definition errors are import-time errors.

  Ported from waymark9 core/types.py."
  (:require [clojure.string :as str]))

(defn definition-error
  "A declaration refused at load time. ex-info tagged for the
  defresource boundary."
  [msg & [data]]
  (ex-info (str "definition error: " msg)
           (merge {:waymark10/definition-error true} data)))

(defn unique-groups
  "A kind's :unique declaration as [{:fields [f …] :while #{state …}} …].
  A group is a field keyword or a vector of them; a map {:while #{…}}
  after a group (or inside its vector) narrows it to the rows in those
  states: `[[:order_id] {:while #{:open :scheduled}}]` is at most one
  open-or-scheduled row per order. A group with no :while counts every
  state, as it always did."
  [u]
  (let [narrow (fn [g m] (assoc g :while (set (:while m))))]
    (reduce (fn [acc x]
              (cond
                (map? x) (if (seq acc)
                           (update acc (dec (count acc)) narrow x)
                           (conj acc (narrow {:fields []} x)))
                (keyword? x) (conj acc {:fields [x]})
                :else (let [m (first (filter map? x))]
                        (conj acc (cond-> {:fields (vec (remove map? x))}
                                    m (narrow m))))))
            []
            (if (keyword? u) [u] u))))

(defn acknowledged!
  "The written escape hatch: a non-blank sentence acknowledging a
  usability cost (one-way doors, open judged fields). Returns the
  trimmed reason."
  [reason what]
  (when-not (and (string? reason) (not (str/blank? reason)))
    (throw (definition-error
            (str what " demands a written acknowledgement — a non-blank reason sentence"))))
  reason)

;; ── verdicts ────────────────────────────────────────────────────────

(defn allow
  ([] {:verdict :allow :pending-input false})
  ([{:keys [pending-input]}] {:verdict :allow :pending-input (boolean pending-input)}))

(defn deny
  ([] {:verdict :deny})
  ([{:keys [vars errors retry-at evidence severity]}]
   (cond-> {:verdict :deny}
     vars (assoc :vars vars)
     errors (assoc :errors errors)
     retry-at (assoc :retry-at retry-at)
     evidence (assoc :evidence evidence)
     severity (assoc :severity severity))))

(defn graded
  "[verdict denier], the denier wearing the verdict's own `:severity`: a
  guard that only warns for one reason denies with `:severity :warning`
  for it — a remote ref its peer could not answer (docs/spec-peering.md
  R-14.16) — and refuses as declared for every other."
  [[v d :as judged]]
  (if (and (= :warning (:severity v)) (map? d))
    [v (assoc d :severity :warning)]
    judged))

(defn allow? [v] (= :allow (:verdict v)))
(defn deny? [v] (= :deny (:verdict v)))
(defn pending-input? [v] (boolean (:pending-input v)))

;; ── safety ──────────────────────────────────────────────────────────

(defn safety
  "Safety is declared, never inferred: :idempotent, :reversible and
  :confirm must all be present booleans. :confirm demands a
  :consequence sentence (no blind confirms); :one-way (an acknowledged
  irreversible door) excludes :reversible and :confirm.

  Batch H: :consequence may be a {from-state sentence} map — an action
  reachable from several states may cost something different from each
  (cancelling a draft discards nothing; cancelling a completed
  transaction is a different sentence). Every origin's sentence must
  be written — a state without one is a blind confirm from that state.
  The render layer selects by the row's CURRENT state; the fingerprint
  is untouched (consequence sentences are advertisement, never law).

  :final (waymark-9u10) is the sentence for an ending that is final
  ON PURPOSE — reopening would make the record lie: the world moved
  (a day closed), something was built on it (a replacement minted),
  or it holds a second sentence. It excludes :reversible, stands in
  for :one-way where the door is unconfirmed, and checks/check-final
  refuses it beside a door out of the landing state — the word cannot
  be pasted on to silence the cheap-reverse policy while a way back
  quietly exists."
  [{:keys [idempotent reversible confirm fence consequence one-way final]
    :as s}]
  (doseq [k [:idempotent :reversible :confirm]]
    (when-not (boolean? (get s k))
      (throw (definition-error
              (str "safety declares all of :idempotent/:reversible/:confirm explicitly; "
                   k " is missing or not a boolean")))))
  (when (map? consequence)
    (when (empty? consequence)
      (throw (definition-error
              "a per-origin :consequence map with no entries says nothing — write the sentences")))
    (doseq [[from sentence] consequence]
      (when-not (keyword? from)
        (throw (definition-error
                (str "per-origin :consequence keys are from-state keywords, got "
                     (pr-str from)))))
      (when (or (not (string? sentence)) (str/blank? sentence))
        (throw (definition-error
                (str "per-origin :consequence for state " from
                     " is blank — a blind confirm from that state"))))))
  (when (and confirm (or (nil? consequence)
                         (and (string? consequence) (str/blank? consequence))))
    (throw (definition-error
            "confirm=true without a :consequence is a blind confirm — say what happens")))
  (when (and one-way (or reversible confirm))
    (throw (definition-error
            ":one-way acknowledges an irreversible, unconfirmed door; it excludes :reversible and :confirm")))
  (when one-way (acknowledged! one-way ":one-way"))
  (when final (acknowledged! final ":final"))
  (when (and final reversible)
    (throw (definition-error
            ":final names an ending with no way back; it excludes :reversible")))
  (cond-> {:idempotent idempotent
           :reversible reversible
           :confirm confirm
           :fence (boolean fence)}
    consequence (assoc :consequence consequence)
    one-way (assoc :one-way one-way)
    final (assoc :final final)))

;; ── principals and context ──────────────────────────────────────────

(def actor-types #{:human :agent :system})

(defn principal
  "The actor the guards judge. :model is the session's own claim —
  which model the harness says is running this turn (spec-seat.md
  R-9.5). It is optional and absent unless a session declared one,
  and it is a CLAIM: nothing here verifies it."
  [{:keys [id type roles display locale model]
    :or {type :human roles #{} display "" locale "en"}}]
  (when-not (contains? actor-types type)
    (throw (definition-error (str "actor type " type " is not one of " actor-types))))
  (cond-> {:id id :type type :roles (set roles) :display display :locale locale}
    ;; absent, not nil: a principal that declared nothing says nothing
    (not (str/blank? (str model))) (assoc :model (str/trim (str model)))))

(def anonymous (principal {:id "anonymous"}))

(defn ctx
  "The invocation context: :principal, :now (Instant), :services,
  :locale, :mode (:probe | :invoke | :dry-run), :within (the
  {:kind :action} of the write this ctx was opened inside of by a
  ctx :invoke / :create door, nil at the wire — waymark-jfv.20), plus
  engine-injected hooks in later phases (:actor-of, :last-transition,
  :rate, :read, :find, :sum, :invoke, :follow-up, :power).

  `:power` is the engine's own hand on an external power
  (waymark-fp62.7.16): a function of a tool name and its arguments
  that answers the Gate payload, or nil. The door builds it from the
  request's own leash, so a handler reaches exactly the powers the
  hand in front of it holds. It is given to the HANDLER and not to a
  guard, and it is absent — nil — for every request that wears no
  live grant. A handler that finds no hook writes nothing and lets
  the transition commit."
  [{:keys [principal now services locale mode correlation-id]
    :or {locale "en" mode :invoke}
    :as extra}]
  (when-not (#{:probe :invoke :dry-run} mode)
    (throw (definition-error (str "ctx mode " mode " is not probe/invoke/dry-run"))))
  (merge extra
         {:principal principal :now now :services services
          :locale locale :mode mode :correlation-id correlation-id}))
