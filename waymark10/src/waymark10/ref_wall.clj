(ns waymark10.ref-wall
  "What the dangling-ref wall reads (`guards/names-a-row-that-stands`),
  and the remote ref of docs/spec-peering.md § 14.2 (piece 9a).

  A REMOTE REF is `{peer}~{kind}:{id}` in a field whose x-ref names
  `kind` (R-14.14): `laptop~ticket:7d1e…` in a ticket's `blocked_by`.
  The wall does not read it in this house. It asks the ctx hook
  `:ref-state` (invoke/make-ctx, served by
  `waymark10.server.peering.refs/ref-state` as the caller, limited to 5
  seconds), which answers `:known`, `:gone` or `:unknown` (R-14.15).
  `:known` stands. `:gone` refuses, as a row that is not there does.
  `:unknown`, the peer away, refuses with \"Try again when laptop is
  connected.\" — or WARNS when the field declares `:ref-on-unknown
  :warn` (R-14.16): the verdict carries `:severity :warning`, and
  `acknowledge_warnings` lets the caller go on. A ctx with no hook reads
  each remote ref as unknown."
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

(defonce ^{:doc "What serves the `:ref-state` hook, (fn [engine caller ref]), or
  nil. waymark10.server.peering.refs fills it when it loads: invoke
  does not require that namespace, which reaches up the server layers
  (docs/server-layers.md)."}
  reader (atom nil))

(defn remote-ref
  "`v` as a remote ref, {:peer :kind :id :full}, or nil: a local id
  holds no `~`."
  [v]
  (when-some [[_ p k id] (re-matches #"([^~:/\s]+)~([^~:/\s]+):([^/\s]+)" (str v))]
    {:peer p :kind k :id id :full (str p "~" k)}))

(defn away
  "What a ref of peer `p` says while `p` is away (R-14.16)."
  [p]
  (str p " is away. Try again when " p " is connected."))

;; ── the refs a write reads before its transaction (R-14.15) ─────────

(def ^:dynamic *read*
  "The remote refs the write on this thread read before its transaction
  opened, ref → ref-state's answer (waymark10.server.invoke.reads/
  reading-refs), or nil. Inside the transaction a guard gets these, and
  nothing reaches another engine."
  nil)

(def ^:dynamic *nested*
  "True while a write runs inside a transaction it did not open, on a
  path that reads no ref of its own (R-14.15): `invoke-in!`,
  `create-in!` and a ctx `:rehearse`. There a ref that was not read
  refuses with a sentence (`:unread`) rather than throwing."
  false)

(defn refs-in
  "Each remote ref `v` holds at any depth, as a set of strings."
  [v]
  (into #{} (filter #(and (string? %) (remote-ref %))) (tree-seq coll? seq v)))

(defn read-all
  "Each of `refs` read one time by `read1` → {ref answer}, in parallel
  when there is more than one, so a slow peer costs one limit and not
  one for each ref. A read that throws answers unknown."
  [read1 refs]
  (let [one (fn [r]
              (try (read1 r)
                   (catch Exception _ {:ref :unknown :peer (:peer (remote-ref r))})))
        refs (vec (set refs))]
    (if (< (count refs) 2)
      (into {} (map (juxt identity one)) refs)
      (into {} (map (fn [[r f]] [r @f])) (mapv (fn [r] [r (future (one r))]) refs)))))

(defn prefetched
  "What remote ref `v` read before the write's transaction opened
  (`*read*`). A ref that was not read then answers `:unread` on a path
  of `*nested*`, which the wall refuses with a sentence; on any other
  path it is a defect, and it throws: nothing reads another engine
  inside a transaction."
  [v]
  (let [v (str v)]
    (if-some [[_ r] (find *read* v)]
      r
      (if *nested*
        {:ref :unread :peer (:peer (remote-ref v))}
        (throw (ex-info (str "Remote ref " (pr-str v) " was not read before the"
                             " write's transaction opened (R-14.15).")
                        {:ref v}))))))

;; ── a ref that went out of the grant (R-14.19, piece 9b) ──────────────

(defonce ^{:doc "Local row [kind id] → {remote ref → peer} for each remote ref the
  row holds that read `gone` at its last re-read (R-14.19). It is the
  process's cache of the record in the store (`keeper`,
  waymark10.server.peering.gone), filled from it at boot, so a restart
  keeps it."}
  gone-refs (atom {}))

(defonce ^{:doc "What keeps the record of `gone-refs` in the store, or nil:
  {:put! (fn [eng rows ref peer]) :drop! (fn [eng rows ref])}, each row
  [kind id field]. waymark10.server.peering.gone fills it when it loads,
  as peering.refs fills `reader`."}
  keeper (atom nil))

(defn gone-text
  "What the row page shows for a ref of peer `p` that went out of the
  grant (R-14.19)."
  [p]
  (str "gone from " p))

(defn forget!
  "Let the cache go of remote ref `ref` for each local row [kind id] of
  `rows`."
  [rows ref]
  (swap! gone-refs
         (fn [m] (reduce (fn [m row]
                           (let [left (dissoc (get m row) ref)]
                             (if (seq left) (assoc m row left) (dissoc m row))))
                         m rows)))
  nil)

(defn forget-peer!
  "Let the cache go of every ref of peer `p`."
  [p]
  (swap! gone-refs
         (fn [m] (into {} (keep (fn [[row refs]]
                                  (when-some [left (not-empty (into {} (remove #(= p (val %))) refs))]
                                    [row left])))
                       m)))
  nil)

(defn fill!
  "Fill the cache from the store's record, [kind id ref peer] entries."
  [entries]
  (swap! gone-refs
         (fn [m] (reduce (fn [m [k id ref p]] (assoc-in m [[(str k) (str id)] (str ref)] (str p)))
                         m entries)))
  nil)

(defn mark-ref!
  "R-14.19: remote ref `ref` read `r`, ref-state's answer, at its
  re-read on `eng`, for each local row [kind id] or [kind id field] of
  `rows` that holds it. `gone` is kept; `known` lets it go; `unknown` —
  the peer paused or away — leaves it as it was. The store's record
  (`keeper`) is written in the same step as the cache."
  [eng rows ref r]
  (let [ref (str ref)
        keyed (mapv (fn [[k id f]] [(name k) (str id) (some-> f name)]) rows)
        rows (mapv #(subvec % 0 2) keyed)
        {:keys [put! drop!]} (when eng @keeper)]
    (case (:ref r)
      :gone (let [p (str (:peer r))]
              (when put! (put! eng keyed ref p))
              (swap! gone-refs (fn [m] (reduce #(assoc-in %1 [%2 ref] p) m rows))))
      :known (do (when drop! (drop! eng rows ref))
                 (forget! rows ref))
      nil)
    nil))

(defn gone-of
  "The refs of local row `kind` `id` that read gone and that its data
  `data` still holds → [{:ref :peer :text}], sorted by ref."
  [kind id data]
  (let [held (pr-str data)]
    (vec (for [[ref p] (sort (get @gone-refs [(name kind) (str id)]))
               :when (str/includes? held ref)]
           {:ref ref :peer p :text (gone-text p)}))))

(defn gone-rows
  "The local rows [kind id] that hold a ref that read gone."
  []
  (vec (keys @gone-refs)))

(defn ref-holders
  "`[label map]` for every map of `inp` a ref's `:path` reaches: `inp`
  itself under an empty label for a ref at the top level, and for a
  nested one (`schema/nested-ref-fields`) each map the steps lead to. A
  step into a list reaches every item map and the label carries its
  position (`days[1].`); a part the caller left out reaches nothing."
  [inp path]
  (reduce
   (fn [holders {:keys [key each]}]
     (mapcat
      (fn [[label m]]
        (let [v (some (fn [k] (when (contains? m k) (get m k)))
                      [key (name key)])
              label' (str label (name key))]
          (if each
            (when (sequential? v)
              (keep-indexed
               (fn [i item]
                 (when (map? item)
                   [(str label' "[" i "].") item]))
               v))
            (when (map? v)
              [[(str label' ".") v]]))))
      holders))
   [["" inp]]
   path))

(defn- judged
  "One id of ref field `ref` at `at`, judged: nil when it names a row
  that stands, else {:problem sentence}, with `:unknown` and `:warn` for
  a remote ref its peer could not answer."
  [{:keys [kind also-prefix on-unknown]} at id read' ref-state]
  (let [id (str id)
        remote (remote-ref id)]
    (cond
      (and also-prefix (str/starts-with? id also-prefix)) nil

      (and remote (= (:kind remote) (name kind)))
      (let [r (if ref-state (ref-state id) {:ref :unknown})]
        (case (:ref r)
          :known nil
          :gone {:problem (str at " names no " (:full remote) ": " (pr-str id)
                               " is gone from " (:peer remote) ", or is not yours to see.")}
          :unread {:problem (str at " names " (pr-str id) ", a row of " (:peer remote)
                                 ", and this door cannot judge a ref to a row of a peer:"
                                 " it runs inside another write, which did not read it.")}
          {:problem (str at " names " (pr-str id) ", and " (away (:peer remote)))
           :unknown true
           :warn (= :warn on-unknown)}))

      (nil? (read' kind id))
      {:problem (str at " names no " (name kind) ": " (pr-str id)
                     " is not a row this house holds.")})))

(defn judgments
  "Each ref of `inp` that names no row, judged, in field order. `read'`
  is the ctx's cross-kind read, `rdef-of` resolves the target kind, and
  `ref-state` reads a remote ref. A ref whose target kind this engine
  does not serve is not judged here — the declaration gate is where a
  kind that names nothing belongs."
  [refs inp read' rdef-of ref-state]
  (for [{:keys [field kind listed path] :as ref} refs
        :when (rdef-of kind)
        [label held] (ref-holders inp path)
        :when (and (contains? held field) (some? (get held field)))
        :let [v (get held field)
              at (str label (name field))]
        [i id] (map-indexed vector (if listed (vec v) [v]))
        :let [j (judged ref (if listed (str at "[" i "]") at) id read' ref-state)]
        :when j]
    j))

(defn ref-problem
  "The first ref in `inp` that names no row, as a sentence, or nil."
  [refs inp read' rdef-of]
  (:problem (first (judgments refs inp read' rdef-of nil))))

(defn verdict
  "The wall's judgment of `inp` under `ctx`: nil when each ref stands,
  else {:problem :warn}. A problem that refuses comes before one that
  only warns."
  [refs inp ctx]
  (let [js (judgments refs inp (:read ctx) (:rdef-of ctx) (:ref-state ctx))]
    (or (first (remove :warn js)) (first js))))
