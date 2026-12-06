(ns waymark10.server.store.memory
  "The in-memory Storage twin (batch F): the full Storage protocol
  over one atom — kind tables, the transition log with assigned ids,
  idempotency, drafts, cursors, job leases — faithful to the Postgres
  MEANINGS so an engine built over it runs the same invoke algorithm
  and answers the same envelopes. Its uses: tests that want engine
  semantics without a database, and a REPL that wants a whole engine
  in one form.

  Fidelity decisions, each a sentence:
  - Documents ROUND-TRIP THROUGH WIRE JSON on every write
    (write-json → read-json), so what a caller reads back is exactly
    what Postgres's JSONB would have handed it — keyword keys, exact
    decimals, keywords collapsed to strings — never an in-heap value
    JSONB could not have stored.
  - The COND GRAMMAR interprets casts as value coercions: both sides
    of a Postgres cond cross as strings and cast server-side, so the
    twin parses both sides to the cast's type (date → LocalDate,
    timestamptz → Instant, bigint → long, numeric → BigDecimal,
    boolean, text) and compares with compare — numeric 1.0 = 1 holds,
    exactly as SQL numeric does; an unparseable value throws, exactly
    as the SQL cast would.
  - A nil left value fails every comparison (SQL NULL semantics) —
    :not=/:not-in included, exactly as Postgres's <> and NOT IN
    exclude NULL rows; :set? alone answers presence itself;
    :in-any matches when any given token is a string element of the
    field's array (jsonb ?|'s reading — non-string elements never
    match a text token).
  - TRANSACTIONS are a global monitor plus snapshot-rollback: with-tx*
    serializes every transaction (the row lock's serialization,
    coarsened to the whole store) and an exception restores the
    pre-transaction snapshot, so an atomic bulk/batch refusal rolls
    everything back exactly as Postgres does. Reentrant: a nested
    with-tx (the maintainer's own transactions) snapshots and rolls
    back independently, like the separate connections they are on
    Postgres.
  - NOTIFY is a seam, not a LISTEN wire: append-transition! queues the
    id and the OUTERMOST successful with-tx* flushes it to every
    registered on-notify callback (subscribe-notify!) — in-process
    only, fired at commit like pg_notify, and a rolled-back write
    never notifies. The events dispatcher's LISTEN connection does not
    exist here; an engine over this storage runs without a dispatcher
    (or polls the log), recorded.
  - search-rows orders by the field's JSON value with numbers
    compared numerically (the generated column's typed ordering),
    ASC nulls-last / DESC nulls-first (Postgres's defaults), id
    tiebreak always; ids-matching orders ids as text, as the id
    column does."
  (:require [clojure.string :as str]
            [waymark10.money :as money]
            [waymark10.server.store :as store]
            [waymark10.wire :as wire])
  (:import (java.math BigDecimal)
           (java.time Instant LocalDate OffsetDateTime)))

(set! *warn-on-reflection* true)

;; ── values ──────────────────────────────────────────────────────────

(defn- jsonish
  "The JSONB round-trip: what Postgres would store and hand back."
  [v]
  (some-> v wire/write-json wire/read-json))

(defn- remigrate
  "The kind's :data-migrate over its table, as the Postgres store runs
  it at boot: a row it changes takes the moved document, and keeps its
  version."
  [migrate table]
  (if migrate
    (reduce-kv (fn [t id row]
                 (let [after (jsonish (migrate (:data row)))]
                   (cond-> t (not= after (:data row)) (assoc-in [id :data] after))))
               table table)
    table))

(defn- json-text
  "data->>'f': the field's value as Postgres text, nil stays nil."
  [v]
  (cond
    (nil? v) nil
    (string? v) v
    (keyword? v) (name v)
    (instance? BigDecimal v) (.toPlainString ^BigDecimal v)
    (coll? v) (wire/write-json v)
    :else (str v)))

(defn- parse-instant ^Instant [^String s]
  (try (Instant/parse s)
       (catch Exception _
         (.toInstant (OffsetDateTime/parse s)))))

(defn- coerce
  "One side of a cond through its cast — the value coercion reading of
  Postgres's server-side cast; an unparseable value throws, as the
  cast would."
  [cast ^String s]
  (case (or cast "text")
    "date" (LocalDate/parse s)
    "timestamptz" (parse-instant s)
    "bigint" (Long/parseLong s)
    "numeric" (BigDecimal. s)
    "boolean" (case s "true" true "false" false
                    (throw (ex-info (str "invalid boolean " (pr-str s)) {})))
    s))

(defn- cmp ^long [a b]
  (compare a b))

(defn- cond-matches?
  "One cond against one stored row — the grammar's Postgres meaning."
  [row {:keys [target field cast op value values absent? held of]}]
  (cond
    ;; the OR of conjunctions: a grant's sight over several filtered
    ;; entries of one kind (grants/conds-of)
    (= :any-of op)
    (boolean (some (fn [conds] (every? #(cond-matches? row %) conds)) of))

    ;; the anti-join, its other side already read (`bind-conds`)
    (= :no-row op)
    (not (contains? held (if (= :id target)
                           (some-> (:id row) str)
                           (json-text (get-in row [:data (keyword field)])))))

    ;; the log's semi-join, its other side already read (`bind-conds`)
    (= :changed-after op)
    (contains? held (some-> (:id row) str))

    (= :in-any op)
    (let [arr (get-in row [:data (keyword field)])]
      (boolean (and (sequential? arr)
                    (some (set values) (filter string? arr)))))

    :else
    (let [text (case target
                 :state (name (:state row))
                 :id (:id row)
                 (json-text (get-in row [:data (keyword field)])))]
      (if (= :set? op)
        ;; presence is the one op a SQL NULL answers instead of failing
        (= (boolean value) (some? text))
        ;; SQL NULL: a nil left side fails every comparison — unless the
        ;; cond carries :absent? (the kind's :absent-as), which says the
        ;; absent row belongs in this answer
        (if (nil? text)
          (boolean absent?)
          (let [cast (if (contains? #{:state :id} target) "text" cast)
                lval (coerce cast text)]
            (case op
              :in (boolean (some #(zero? (cmp lval (coerce cast (str %))))
                                 values))
              :not-in (not-any? #(zero? (cmp lval (coerce cast (str %))))
                                values)
              :contains (str/includes? (str/lower-case (str lval))
                                       (str/lower-case (str value)))
              (let [c (cmp lval (coerce cast (str value)))]
                (case op
                  := (zero? c) :not= (not (zero? c))
                  :< (neg? c) :<= (<= c 0)
                  :>= (>= c 0) :> (pos? c)
                  (throw (ex-info (str "unknown cond op " op)
                                  {:op op})))))))))))

(defn- matches-all? [row conds]
  (every? #(cond-matches? row %) conds))

(defn row-satisfies?
  "Do all of `conds` hold for one row held in memory, by the grammar's
  Postgres meaning as this store reads it? A :no-row cond needs another
  kind's table, and one row alone cannot answer it."
  [row conds]
  (matches-all? row conds))

(defn- changed-after
  "The ids, as text, of the rows of a :changed-after cond's kind with a
  transition after its time, read off the log `st` holds — the subquery
  of the Postgres spelling (updated_after, R-14.9)."
  [st {:keys [kind value]}]
  (let [t (parse-instant (str value))]
    (into #{}
          (comp (filter #(= (name kind) (name (:kind %))))
                (filter #(.isAfter ^Instant (:at %) t))
                (map #(str (:resource-id %))))
          (:transitions st []))))

(defn- bind-conds
  "The conds, each :no-row one carrying as :held what the other kind's
  rows under its own conds hold in the named place — the subquery of
  the Postgres spelling, read one time for the whole filter — and each
  :changed-after one carrying as :held the ids `changed-after` reads.
  `st` is the store's state: its tables and its log."
  [st conds]
  (if (some #(#{:no-row :changed-after} (:op %)) conds)
    (mapv (fn [{:keys [op from] :as c}]
            (case op
              :no-row
              (assoc c :held
                     (into #{}
                           (comp (filter #(matches-all? % (:conds from)))
                                 (keep #(if (= :id (:target from))
                                          (some-> (:id %) str)
                                          (json-text
                                           (get-in % [:data (keyword (:field from))])))))
                           (vals (get (:tables st) (:kind from)))))
              :changed-after (assoc c :held (changed-after st c))
              c))
          conds)
    conds))

(defn- sort-value
  "The ordering key one row contributes for a field — numbers compare
  numerically (the generated column's type), everything else as text."
  [v]
  (cond
    (nil? v) nil
    (number? v) (bigdec v)
    :else (json-text v)))

(defn- order-rows
  "search-rows's ordering: the promoted field's value (or state, or
  either engine timestamp, or created_at), ASC nulls last / DESC nulls
  first, then each then-by key among the ties, id tiebreak. The row
  map spells the timestamps in kebab (:created-at/:updated-at) where
  the declaration names the column. A :magnitude key reads the field
  as money and orders by its amount's absolute value, -1 for no money."
  [rows order-by desc magnitude then-by]
  (let [keyfn (fn [f magnitude]
                (if magnitude
                  #(let [m (money/from-wire (get-in % [:data f]) nil)]
                     (if (money/money? m) (money/magnitude m) -1M))
                  (case f
                    nil #(:created-at %)
                    :state #(name (:state %))
                    :created_at #(:created-at %)
                    :updated_at #(:updated-at %)
                    #(sort-value (get-in % [:data f])))))
        ks (mapv (fn [{:keys [field desc magnitude]}] [(keyfn field magnitude) desc])
                 (cons {:field order-by :desc desc :magnitude magnitude} then-by))
        cmp1 (fn [[k desc] a b]
               (let [ka (k a) kb (k b)
                     c (cond
                         (= ka kb) 0
                         ;; nulls last ASC / first DESC = "nil is largest"
                         (nil? ka) 1
                         (nil? kb) -1
                         :else (compare ka kb))]
                 (if desc (- c) c)))
        cmp2 (fn [a b]
               (or (some #(let [c (cmp1 % a b)] (when-not (zero? c) c)) ks)
                   (compare (:id a) (:id b))))]
    (sort cmp2 rows)))

;; ── the storage ─────────────────────────────────────────────────────

(defrecord MemoryStorage [state lock depth listeners]
  store/Storage

  (with-tx* [this f]
    (locking lock
      (let [snapshot @state]
        (swap! depth inc)
        (try
          (let [out (f this)]
            (when (zero? (swap! depth dec))
              ;; the outermost commit flushes the notify queue — an
              ;; event exists iff its transaction completed
              (let [pending (:pending-notify @state)]
                (when (seq pending)
                  (swap! state assoc :pending-notify [])
                  (doseq [id pending, cb @listeners]
                    (try (cb id) (catch Exception _ nil))))))
            out)
          (catch Throwable e
            (swap! depth dec)
            (reset! state snapshot)
            (throw e))))))

  (ensure-kind! [_ rmap]
    (swap! state
           (fn [s]
             (-> s
                 (assoc-in [:kinds (:kind rmap)]
                           (store/definition-checked-name (:plural rmap)))
                 (update-in [:tables (:kind rmap)] #(or % (sorted-map)))
                 (update-in [:tables (:kind rmap)]
                            (partial remigrate (:data-migrate rmap))))))
    nil)

  (load-row [_ _tx kind id _opts]
    (get-in @state [:tables kind id]))

  (insert-row! [this _tx kind row]
    (let [now (or (store/stamp-of this) (Instant/now))
          stored {:id (:id row)
                  :state (keyword (:state row))
                  :version (:version row 1)
                  :data (jsonish (:data row))
                  :shape (:shape row 1)
                  :owner (:owner row)
                  :law-revision (:law-revision row)
                  :next-flip-at (:next-flip-at row)
                  :created-at now
                  :updated-at now}]
      (when (get-in @state [:tables kind (:id row)])
        (throw (ex-info (str "duplicate id " (:id row)) {:kind kind})))
      (swap! state assoc-in [:tables kind (:id row)] stored)
      row))

  (save-row! [this _tx kind row expected-version]
    (let [current (get-in @state [:tables kind (:id row)])]
      (when (or (nil? current) (not= (:version current) expected-version))
        (throw (store/version-conflict kind (:id row) expected-version)))
      (let [now (or (store/stamp-of this) (Instant/now))
            stored (merge current
                          {:state (keyword (:state row))
                           :version (:version row)
                           :data (jsonish (:data row))
                           :shape (:shape row 1)
                           :owner (:owner row)
                           :law-revision (:law-revision row)
                           :next-flip-at (:next-flip-at row)
                           :updated-at now})]
        (swap! state assoc-in [:tables kind (:id row)] stored)
        (assoc row :updated-at now))))

  (query-rows [_ _tx kind where opts]
    (let [rows (vals (get-in @state [:tables kind]))
          match? (fn [row]
                   (every? (fn [[f v]]
                             (cond
                               (= :state f)
                               (= (name (:state row))
                                  (if (keyword? v) (name v) (str v)))
                               ;; {:absent true}: the row carries no value
                               (and (map? v) (:absent v))
                               (nil? (get-in row [:data f]))
                               ;; {:has v}: a string element of the array
                               (and (map? v) (contains? v :has))
                               (let [arr (get-in row [:data f])]
                                 (boolean (and (sequential? arr)
                                               (some #{(str (:has v))}
                                                     (filter string? arr)))))
                               :else
                               (= (json-text (get-in row [:data f])) (str v))))
                           where))
          keyfn (case (some-> (:order-by opts) name)
                  nil :created-at
                  "created_at" :created-at
                  "updated_at" :updated-at
                  "id" :id
                  (fn [row] (json-text (get-in row [:data (:order-by opts)]))))
          ;; :newest-first flips the comparator, not the sorted seq:
          ;; the LIMIT must bite the fresh end (the own-surface
          ;; window's whole point), so the order has to be right
          ;; before `take` runs
          cmp (if (:newest-first opts)
                #(compare %2 %1)
                #(compare %1 %2))]
      (into []
            (comp (drop (long (:offset opts 0)))
                  (if-some [n (store/page-limit opts)] (take n) identity))
            (sort-by keyfn cmp (filter match? rows)))))

  (external-ids [_ _tx kind]
    (into []
          (keep #(some-> (get-in % [:data :external_id]) str))
          (vals (get-in @state [:tables kind]))))

  (append-transition! [this _tx record]
    (let [id (:next-transition-id (swap! state update :next-transition-id
                                         (fnil inc 0)))
          rec (-> record
                  (assoc :id id :at (or (store/stamp-of this) (Instant/now)))
                  (update :actor jsonish)
                  (update :inputs jsonish)
                  (update :acknowledged jsonish)
                  ;; the decision record (spec-decision-record). The
                  ;; twin is the WEAKER witness here — it conjes the
                  ;; record verbatim, so a field Postgres silently
                  ;; drops would pass against memory. The round-trip
                  ;; is the most this store can prove; the obligation
                  ;; runs against both for the rest
                  (update :judgment jsonish)
                  (update :after jsonish))]
      (swap! state #(-> %
                        (update :transitions (fnil conj []) rec)
                        (update :pending-notify (fnil conj []) id)))
      rec))

  (transitions [_ _tx where opts]
    (let [rows (cond->> (:transitions @state [])
                 (:kind where) (filter #(= (:kind where) (:kind %)))
                 (:resource-id where) (filter #(= (:resource-id where)
                                                  (:resource-id %)))
                 (:since where) (filter #(> (:id %) (:since where))))
          rows (if (:newest-first opts) (reverse rows) rows)]
      (into [] (take (:limit opts 500)) rows)))

  (transitions-under-grant [_ _tx grant-id since until opts]
    (into []
          (comp (filter #(= (str grant-id)
                            (some-> (get-in % [:actor :grant]) str)))
                (filter #(or (nil? since)
                             (not (.isBefore ^Instant (:at %) ^Instant since))))
                (filter #(or (nil? until)
                             (not (.isAfter ^Instant (:at %) ^Instant until))))
                (take (:limit opts 500)))
          (:transitions @state [])))

  (transition-stats [_ _tx since include-system?]
    ;; the same buckets Postgres's date_trunc-at-UTC answers: the one
    ;; truncation lives in store/utc-week-start
    (->> (:transitions @state [])
         (filter #(not (.isBefore ^Instant (:at %) ^Instant since)))
         (map (fn [rec]
                {:week-start (store/utc-week-start (:at rec))
                 :kind (name (:kind rec))
                 :action (name (:action rec))
                 :actor-type (get-in rec [:actor :type])}))
         (remove #(and (not include-system?) (= "system" (:actor-type %))))
         frequencies
         (map (fn [[k n]] (assoc k :n n)))
         (sort-by (juxt :week-start :kind :action :actor-type))
         vec))

  (transition-times [_ _tx kind action since until conds limit]
    (let [rows (get-in @state [:tables kind])]
      (into []
            (comp (filter #(= (name kind) (name (:kind %))))
                  (filter #(= (name action) (name (:action %))))
                  (filter #(let [^Instant t (:at %)]
                             (and (not (.isBefore t ^Instant since))
                                  (.isBefore t ^Instant until))))
                  (filter #(some-> (get rows (:resource-id %))
                                   (matches-all? conds)))
                  (map :at)
                  (take limit))
            (:transitions @state []))))

  (transition-marks [_ _tx kind action since until conds limit]
    (let [rows (get-in @state [:tables kind])]
      (into []
            (comp (filter #(= (name kind) (name (:kind %))))
                  (filter #(= (name action) (name (:action %))))
                  (filter #(let [^Instant t (:at %)]
                             (and (not (.isBefore t ^Instant since))
                                  (.isBefore t ^Instant until))))
                  (filter #(some-> (get rows (:resource-id %))
                                   (matches-all? conds)))
                  (map #(cond-> (select-keys % [:at :resource-id])
                          (some? (:after %)) (assoc :after (:after %))))
                  (take limit))
            (:transitions @state []))))

  (corrections-by-model [_ _tx actor-ids since excluded-kinds]
    ;; the same walk Postgres does with lag(): partition the log by
    ;; (kind, resource_id), order by id, and read each row beside the
    ;; one before it. The window bites the CORRECTION, never the
    ;; transition being corrected — which is usually older than it
    (let [sat? (set (map str actor-ids))
          excluded? (set (map str excluded-kinds))]
      (if (empty? sat?)
        []
        (->> (:transitions @state [])
             (sort-by :id)
             (group-by (juxt #(name (:kind %)) :resource-id))
             (mapcat (fn [[_ ts]] (partition 2 1 ts)))
             (keep (fn [[before after]]
                     ;; a write a person ALLOWED (a held call's replay,
                     ;; `allowed_by` on its actor) is that person's: it
                     ;; counts as a correction, and is never one corrected
                     (when (and (or (= "human" (get-in after [:actor :type]))
                                    (some? (get-in after [:actor :allowed_by])))
                                (not (excluded? (name (:kind after))))
                                (not (.isBefore ^Instant (:at after) ^Instant since))
                                (nil? (get-in before [:actor :allowed_by]))
                                (contains? sat? (str (get-in before [:actor :id]))))
                       {:model (get-in before [:actor :model])})))
             frequencies
             (map (fn [[k n]] (assoc k :n (long n))))
             (sort-by (comp str :model))
             vec))))

  (idempotency-lookup [_ _tx key kind]
    (get-in @state [:idempotency [key kind]]))

  (idempotency-store! [_ _tx key kind action digest status response media-type]
    ;; ON CONFLICT DO NOTHING: the first record wins
    (swap! state update-in [:idempotency [key kind]]
           #(or % {:status status :response response :media-type media-type
                   :request-digest digest :action action}))
    nil)

  (law-count [_ _tx kind revision]
    (count (filter #(= revision (:law-revision %))
                   (vals (get-in @state [:tables kind])))))

  (restamp-law! [this _tx kind where to-revision]
    (let [match? (fn [row]
                   (every? (fn [[f v]]
                             (case f
                               :state (= (:state row) (keyword v))
                               :law-revision (= (:law-revision row) v)
                               (= (json-text (get-in row [:data f])) (str v))))
                           where))
          ids (into [] (comp (filter match?) (map :id))
                    (vals (get-in @state [:tables kind])))
          now (or (store/stamp-of this) (Instant/now))]
      (doseq [id ids]
        (swap! state update-in [:tables kind id]
               #(assoc % :law-revision to-revision :updated-at now)))
      (count ids)))

  ;; ── phase 6 ─────────────────────────────────────────────────────────

  (count-matching [_ _tx kind conds]
    (let [conds (bind-conds @state conds)]
      (count (filter #(matches-all? % conds)
                     (vals (get-in @state [:tables kind]))))))

  (sum-matching [_ _tx kind of conds]
    ;; SQL SUM skips NULLs; the twin skips non-numbers. And SUM over
    ;; NO contributions is NULL — the twin answers nil exactly as the
    ;; un-coalesced ::numeric SUM does; the maintainer owns the empty
    ;; default. Otherwise always a BigDecimal.
    (let [vs (into []
                   (comp (filter #(matches-all? % conds))
                         (keep #(get-in % [:data of]))
                         (filter number?)
                         (map bigdec))
                   (vals (get-in @state [:tables kind])))]
      (when (seq vs) (reduce + 0M vs))))

  (sum-amounts [_ _tx kind of conds]
    ;; every matching row, no page: money per currency, a bare number
    ;; under :number, anything else adds nothing — as the SQL twin
    (let [conds (bind-conds @state conds)]
      (reduce (fn [acc row]
                (let [v (money/from-wire (get-in row [:data of]) nil)]
                  (cond (money/money? v) (update acc (:currency v) (fnil + 0M) (:amount v))
                        (number? v) (update acc :number (fnil + 0M) (bigdec v))
                        :else acc)))
              {}
              (filter #(matches-all? % conds)
                      (vals (get-in @state [:tables kind]))))))

  (ids-matching [_ _tx kind conds limit]
    (let [conds (bind-conds @state conds)]
      (into []
            (take limit)
            (sort (map :id (filter #(matches-all? % conds)
                                   (vals (get-in @state [:tables kind]))))))))

  (update-data! [this _tx kind id data next-flip-at]
    (swap! state update-in [:tables kind id]
           #(when % (assoc % :data (jsonish data)
                           :next-flip-at next-flip-at
                           :updated-at (or (store/stamp-of this) (Instant/now)))))
    nil)

  (delete-rows! [_ _tx kind ids]
    (let [ids (set (map str ids))
          held (count (filter ids (keys (get-in @state [:tables kind]))))]
      (swap! state update-in [:tables kind] #(apply dissoc % ids))
      held))

  (redact-log! [_ _tx kind id fields summarize]
    (let [mine? #(and (= (name kind) (name (:kind %)))
                      (= (str id) (str (:resource-id %))))
          before (:transitions @state [])
          after (mapv #(if (mine? %) (store/redact-transition % fields summarize) %)
                      before)]
      (swap! state assoc :transitions after)
      (count (filter true? (map not= before after)))))

  (due-flips [_ _tx kind now limit]
    (into []
          (take limit)
          (sort-by :next-flip-at
                   (filter #(and (some? (:next-flip-at %))
                                 (not (.isAfter ^Instant (:next-flip-at %)
                                                ^Instant now)))
                           (vals (get-in @state [:tables kind]))))))

  ;; ── phase 7 ─────────────────────────────────────────────────────────

  (search-rows [_ _tx kind conds {:keys [order-by desc magnitude then-by offset] :as opts}]
    (let [conds (bind-conds @state conds)
          rows (filter #(matches-all? % conds)
                       (vals (get-in @state [:tables kind])))]
      (into []
            (comp (drop (long (or offset 0)))
                  (if-some [n (store/page-limit opts)] (take n) identity))
            (order-rows rows order-by desc magnitude then-by))))

  (facet-counts [_ _tx kind field conds array? absent-as]
    (let [conds (bind-conds @state conds)
          rows (filter #(matches-all? % conds)
                       (vals (get-in @state [:tables kind])))
          vals* (if (= :state field)
                  (map #(name (:state %)) rows)
                  (mapcat (fn [row]
                            (let [v (get-in row [:data field])]
                              (if array?
                                (map json-text (when (sequential? v) v))
                                [(or (json-text v) absent-as)])))
                          rows))]
      (into (sorted-map) (frequencies (remove nil? vals*)))))

  (load-draft [_ _tx kind id action audience]
    (get-in @state [:drafts [kind id (name action) audience]]))

  (save-draft! [_ _tx kind id action audience values base-version]
    (swap! state assoc-in [:drafts [kind id (name action) audience]]
           {:values (jsonish values)
            :base-version base-version
            :updated-at (Instant/now)})
    nil)

  (delete-draft! [_ _tx kind id action audience]
    (swap! state update :drafts dissoc [kind id (name action) audience])
    nil)

  ;; ── phase 9b ────────────────────────────────────────────────────────

  (cursor-get [_ _tx consumer]
    (get-in @state [:cursors consumer]))

  (cursor-set! [_ _tx consumer position]
    (swap! state assoc-in [:cursors consumer] (long position))
    nil)

  (cursor-delete! [_ _tx consumer]
    (swap! state update :cursors dissoc consumer)
    nil)

  (cursor-delete-prefix! [_ _tx prefix]
    (swap! state update :cursors
           (fn [cs] (into {} (remove #(str/starts-with? (str (key %)) prefix)) cs)))
    nil)

  (claim-job-lease! [_ _tx job-id holder ttl-seconds]
    (let [now (Instant/now)
          lease (get-in @state [:leases job-id])]
      (if (or (nil? lease)
              (= holder (:holder lease))
              (not (.isAfter ^Instant (:expires-at lease) now)))
        (do (swap! state assoc-in [:leases job-id]
                   {:holder holder
                    :expires-at (.plusMillis now (long (* 1000 ttl-seconds)))})
            true)
        false)))

  (release-job-lease! [_ _tx job-id holder]
    (swap! state update :leases
           (fn [ls]
             (if (= holder (:holder (get ls job-id)))
               (dissoc ls job-id)
               ls)))
    nil)

  (job-lease [_ _tx job-id]
    (get-in @state [:leases job-id]))

  ;; The twin's election (waymark-db9.4): there are no peers to
  ;; contend with — one process, one heap — so the role is won at
  ;; once and a lifecycle hook's `:elected` degrades to a plain
  ;; start. That degradation is the whole reason the method lives on
  ;; the protocol: the engine asks the storage to elect and never
  ;; learns which backend it has, and the twin keeps running every
  ;; surface a Postgres engine runs rather than quietly serving one
  ;; fewer.
  (elect-role! [_ role-name {:keys [start-fn stop-fn]}]
    {:role role-name
     :held? (atom true)
     :starts (atom 1)
     :handle (start-fn)
     :stop-fn stop-fn})

  (release-role! [_ {:keys [held? handle stop-fn]}]
    (when (compare-and-set! held? true false)
      (when stop-fn (stop-fn handle)))
    nil))

(defn subscribe-notify!
  "Register an in-process callback for committed transition ids — the
  twin's pg_notify seam. Fired after the outermost with-tx* completes,
  one call per appended transition, in id order."
  [^MemoryStorage st f]
  (swap! (:listeners st) conj f)
  nil)

(defn storage
  "A fresh in-memory storage — the full Storage protocol over atoms.
  Build an engine over it with waymark10.server.invoke/engine
  {:storage (memory/storage) :resources […]}."
  []
  (->MemoryStorage (atom {:tables {} :kinds {} :transitions []
                          :next-transition-id 0 :idempotency {}
                          :drafts {} :cursors {} :leases {}
                          :pending-notify []})
                   (Object.)
                   (atom 0)
                   (atom [])))
