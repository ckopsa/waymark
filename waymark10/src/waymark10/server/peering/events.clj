(ns waymark10.server.peering.events
  "Events between peers (docs/spec-peering.md § 14.1, piece 8): what
  crosses from the engine that serves to the engine that mounts, and what
  wakes there.

  THE LISTEN SET (R-14.1 to R-14.4). Each local feature that can wake on
  a remote kind registers a contributor (`register!`): the listener
  entries it holds (waymark10.server.listen), and what it does with a
  frame. `listen-set` reads each entry that names `<peer>~<kind>` and
  answers, for that peer, the `{kind, actions, fields}` this engine
  listens for. The serving engine keeps the set on its peer row
  (`listen!`) and reads its own log through it (`frames-after`): a
  transition crosses only when its kind and action are in the set and
  the serve grant reads its row. It never sends the full stream.

  THE FRAME (R-14.5) is one transition, at most 512 bytes; its `wake`
  holds only the fields a contributor named, at most 8 and 256 bytes.

  THE CURSOR AND THE GAP (R-14.7 to R-14.9). The mounting engine keeps
  one cursor for each peer, the last log seq of the other engine that it
  read, and acknowledges it in its next request. A transition that
  crosses but is older than 24 hours, or older than the newest 10 000
  that cross, is not replayed: one gap mark stands for all of them, and
  each contributor on a kind in it wakes one time, with `resync`. The
  time of the cursor is kept beside its seq, and a gap mark is stored
  with it as `since`: a contributor that asks for the catch-up wakes
  with the ids of the rows that changed after it (`catch-up`).

  WHAT THE MOUNTING ENGINE STORES (R-14.10, R-14.11) is the frame, in
  `peer_event`, until its wakes ran; a frame no contributor hears is not
  stored. With more than 5 000 waiting for one peer it takes no more
  (`take-frames!` answers busy) until they ran.

  The table is ensured on first use per storage, as peer_attempt's is.
  The in-memory twin keeps its frames in this process."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [waymark10.server.listen :as listen]
            [waymark10.server.members :as members]
            [waymark10.server.peer-attempts :as attempts]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.store :as store]
            [waymark10.server.store.postgres]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util.concurrent Semaphore)))

(set! *warn-on-reflection* true)

;; ── the limits (R-14.3 to R-14.12) ─────────────────────────────────────

(def max-entries "The most entries a listen set has (R-14.3)." 500)

(def listen-every-ms "The least time between two sends of a listen set (R-14.3)." 10000)

(def batch-frames "The most frames in one batch (R-14.6)." 100)

(def frame-bytes "The most bytes of one frame (R-14.5)." 512)

(def wake-fields "The most fields of one frame's `wake` (R-14.5)." 8)

(def wake-bytes "The most bytes of one frame's `wake` (R-14.5)." 256)

(def replay-hours "How far back a replay reaches; past it, a gap (R-14.8)." 24)

(def replay-frames "The most frames a replay carries; past them, a gap (R-14.8)." 10000)

(def max-waiting "The most frames waiting for one peer here (R-14.11)." 5000)

(def catch-up-pages "The most pages of 100 rows one kind's catch-up reads (R-14.9)." 10)

(def batch-ms "The least time between two batches for one peer: 60 each minute (R-14.12)." 1000)

(def batches-at-once "The most batches read at the same time over all peers (R-14.12)." 8)

(defn- warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "waymark10 peer events: " parts))))

(defn- text [x]
  (when (some? x) (if (keyword? x) (name x) (str x))))

(defn- listed
  "`v` as a list of texts: nil is none, a lone value a list of one."
  [v]
  (cond (nil? v) []
        (coll? v) (vec (keep text v))
        :else [(text v)]))

(defn seq-of
  "`x`, a log seq as a number or its digits, as a long; else nil."
  [x]
  (cond (integer? x) (long x)
        (string? x) (parse-long x)
        :else nil))

;; ── the contributors (R-14.1, R-14.2) ──────────────────────────────────

(defonce ^:private contributors
  ;; name → {:entries (fn [eng]) :wake! (fn [eng heard]) :kinds #{…}
  ;;         :catch-up true}
  (atom {}))

(defn register!
  "Register contributor `k` (R-14.2). `entries`, (fn [eng]), answers the
  listener entries it holds now; an entry may also carry `fields`, the
  row fields its wake reads. `wake!`, (fn [eng heard]), runs one frame:
  `heard` is {:peer :t}, `t` a transition whose kind is the remote
  kind's full name, or {:peer :gap} for a gap mark, whose `kinds` are
  full names. `kinds` is the set of local kinds whose rows hold its
  entries: a change on one of them reckons the listen set again
  (peering.remote/start-listener!). With `catch-up` true, the wake of
  a gap runs the catch-up first (R-14.9, `catch-up`), and the gap it
  hears carries `found`, {full kind [id …]}. A name registered again
  replaces the one before."
  [k spec]
  (swap! contributors assoc k spec)
  k)

(defn kinds
  "The local kinds the contributors name (R-14.2): a change on one of
  them may change a listen set."
  []
  (into #{} (mapcat (comp seq :kinds)) (vals @contributors)))

(defn- entries-of [eng]
  (vec (for [[k {:keys [entries]}] @contributors
             e (try (when entries (entries eng))
                    (catch Exception e
                      (warn! "contributor " k " gave no entries: " (ex-message e))
                      nil))
             :when (map? e)]
         e)))

(defn listen-set
  "What this engine listens for on peer `peer` (R-14.1): one {kind
  actions fields} for each of its kinds that a contributor's entry names
  as `<peer>~<kind>`, sorted by kind. `actions` is \"*\" when an entry
  names no action; `fields` is left out when none is named. At most 500
  entries."
  [eng peer]
  (let [prefix (str peer "~")
        merged (reduce
                (fn [m e]
                  (let [acts (listed (:actions e))
                        fields (listed (:fields e))]
                    (reduce (fn [m full]
                              (if (and (str/starts-with? full prefix) (< (count prefix) (count full)))
                                (update m (subs full (count prefix))
                                        (fn [{a :actions f :fields}]
                                          {:actions (if (or (= :all a) (empty? acts))
                                                      :all
                                                      (into (or a (sorted-set)) acts))
                                           :fields (into (or f (sorted-set)) fields)}))
                                m))
                            m (listed (:kinds e)))))
                (sorted-map) (entries-of eng))]
    (->> merged
         (map (fn [[k {a :actions f :fields}]]
                (cond-> {:kind k :actions (if (= :all a) "*" (vec a))}
                  (seq f) (assoc :fields (vec (take wake-fields f))))))
         (take max-entries)
         vec)))

(defn hash-of
  "The hash a listen set is sent with (R-14.3)."
  [entries]
  (attempts/sha256 (wire/write-json entries)))

(defn caller-addresses
  "The addresses the caller of remote transition `t` answers to: the
  principal of its `peer_caller`, and `seat:<id>` of its seat. Empty
  when the move did not come through this peer (ticket 444b3564)."
  [t]
  (let [{:keys [principal seat]} (:peer-caller t)
        seat (some-> seat text not-empty)]
    (cond-> #{}
      (some-> principal text not-empty) (conj (text principal))
      seat (conj (if (members/seat-id seat) seat (str "seat:" seat))))))

(defn hears?
  "Does listener `entry` hear the remote transition `t`? It must name
  `t`'s kind; then its kinds, actions, from, to and ids are judged, and
  its skipped actors on the frame's `peer_caller` (ticket 444b3564): a
  caller of this engine who moved the row through the peer. Its filter
  and domains are not judged here: they read a row this engine does not
  hold."
  [entry t]
  (boolean
   (and (some #(= (:kind t) %) (listed (:kinds entry)))
        (listen/matches? nil (select-keys entry [:kinds :actions :from :to :ids]) t)
        (not (some (set (listed (:skip_actors entry))) (caller-addresses t))))))

(defn hears-any?
  "Does listener `entry` hear `heard`: the transition of {:t}, or a kind
  of the gap of {:gap}?"
  [entry {:keys [t gap]}]
  (if gap
    (boolean (some (set (:kinds gap)) (listed (:kinds entry))))
    (hears? entry t)))

;; ── the serving engine (R-14.4 to R-14.8, R-14.12) ─────────────────────

(defn- clean-entry
  "One entry of a listen set the other engine sent, as this engine reads
  it; nil when it names no kind."
  [e]
  (when (map? e)
    (when-some [k (some-> (:kind e) text str/trim not-empty)]
      (let [a (:actions e)
            acts (vec (distinct (listed a)))]
        {:kind k
         :actions (if (or (= "*" a) (empty? acts)) "*" acts)
         :fields (vec (take wake-fields (distinct (listed (:fields e)))))}))))

(defn listen!
  "Keep the listen set `entries`, sent with `hash`, on peer `id` (R-14.4):
  engine-written, not logged, and only when the hash changed → {:entries
  :hash}."
  [eng id entries hash]
  (let [entries (vec (keep clean-entry entries))
        h (or (some-> hash text str/trim not-empty) (hash-of entries))
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (when-not (= h (get-in row [:data :listen_hash]))
            (store/maintain! :cache st tx :peer (str id)
                             (assoc (:data row) :listen (wire/write-json entries) :listen_hash h)
                             (:next-flip-at row))))))
    {:entries (count entries) :hash h}))

(defn- listening
  "The listen set peer `row` keeps, as kind → {:actions #{…} or :all,
  :fields […]}."
  [row]
  (let [doc (some-> (get-in row [:data :listen]) str not-empty
                    (#(try (wire/read-json %) (catch Exception _ nil))))]
    (into {}
          (keep (fn [e]
                  (when-some [c (clean-entry e)]
                    [(:kind c) {:actions (if (= "*" (:actions c)) :all (set (:actions c)))
                                :fields (:fields c)}])))
          (when (sequential? doc) doc))))

(defn acknowledge!
  "Keep `cursor` as the last seq peer `id` acknowledged (R-14.7):
  engine-written, not logged, and only when it moved on."
  [eng id cursor]
  (when-some [c (seq-of cursor)]
    (let [st (:storage eng)]
      (store/with-tx st
        (fn [tx]
          (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
            (let [was (seq-of (get-in row [:data :cursor]))]
              (when (or (nil? was) (< (long was) (long c)))
                (store/maintain! :stamp st tx :peer (str id)
                                 (assoc (:data row) :cursor c)
                                 (:next-flip-at row))))))))))

(defn- head
  "The seq of the newest transition of this engine's log, or 0."
  [eng]
  (let [st (:storage eng)]
    (or (:id (first (store/with-tx st #(store/transitions st % {} {:newest-first true :limit 1}))))
        0)))

(defn- bytes-of ^long [x]
  (alength (.getBytes ^String (wire/write-json x) StandardCharsets/UTF_8)))

(defn- wake-of
  "The fields `names` of the moved row, as `vis` reads them, when they
  fit in 256 bytes; else nil."
  [eng vis kind id names]
  (when (seq names)
    (let [st (:storage eng)
          row (store/with-tx st #(store/load-row st % (keyword kind) (str id) {}))
          w (into {}
                  (keep (fn [f]
                          (let [v (get-in row [:data (keyword f)])]
                            (when (and (some? v) (or (nil? (:field? vis)) ((:field? vis) kind f)))
                              [f v]))))
                  (take wake-fields names))]
      (when (and (seq w) (<= (bytes-of w) (long wake-bytes)))
        w))))

(defn- caller-of
  "R-9.2: the caller `t` was moved for when it came through peer `row`
  (its actor is peer:<id>), as the log keeps `peer_caller`, without this
  engine's own name for the other engine; else nil. A move that did not
  come through this peer names no actor of this engine (ticket 444b3564)."
  [row t]
  (let [a (:actor t)
        at (fn [m k] (or (get m k) (get m (name k))))
        pc (when (map? a) (at a :peer_caller))]
    (when (and (map? pc) (= (str "peer:" (:id row)) (str (at a :id))))
      (not-empty (into {}
                       (keep (fn [k] (when-some [v (some-> (at pc k) text not-empty)] [k v])))
                       [:principal :seat :acts_for :sitting])))))

(defn- frame-of
  "Transition `t` as the frame of R-14.5 when the listen set `idx` names
  its kind and action and `vis`, the serve grant, reads its row; else
  nil. With `wake?` its wake fields are read. A move that came through
  peer `row` carries its `peer_caller`."
  [eng row vis idx t wake?]
  (let [kind (text (:kind t))
        id (text (:resource-id t))
        want (get idx kind)]
    (when (and want id vis
               (or (= :all (:actions want)) (contains? (:actions want) (text (:action t))))
               ((:kind? vis) (keyword kind))
               ((:row? vis) (keyword kind) id))
      (let [f (cond-> {:seq (:id t) :kind kind :id id :action (text (:action t))
                       :from (text (:from-state t)) :to (text (:to-state t))
                       :at (some-> (instant-of (:at t)) str)}
                (some? (:version t)) (assoc :version (text (:version t)))
                (some? (caller-of row t)) (assoc :peer_caller (caller-of row t)))
            w (when wake? (wake-of eng vis kind id (:fields want)))
            f (cond-> f w (assoc :wake w))]
        (if (<= (bytes-of f) (long frame-bytes)) f (dissoc f :wake))))))

(defn- replay-floor
  "The newest seq after `start` whose transition crosses, as `vis` reads
  it through the listen set `idx`, but lies past the newest 10 000 that
  cross (R-14.8); nil when no more than 10 000 cross. The log is read
  only when it holds more than 10 000 transitions after `start`."
  [eng vis idx start]
  (when (< (long replay-frames) (- (long (head eng)) (long start)))
    (let [st (:storage eng)
          kept (java.util.ArrayDeque.)]
      (loop [c start]
        (let [batch (store/with-tx st #(store/transitions st % {:since c} {:limit 200 :settled true}))]
          (doseq [t batch :when (frame-of eng nil vis idx t false)]
            (.addLast kept (:id t))
            (when (< (inc (long replay-frames)) (.size kept))
              (.removeFirst kept)))
          (if (= 200 (count batch))
            (recur (:id (last batch)))
            (when (< (long replay-frames) (.size kept))
              (.peekFirst kept))))))))

(defn frames-after
  "The next batch for peer `row` after log seq `after`, or after the
  cursor it keeps (R-14.5 to R-14.8), as `vis`, its serve grant, reads
  this engine's log at `now` → {:frames […] :cursor seq}: at most 100
  frames, and `cursor` the last seq read, which the other engine
  acknowledges next. A transition that crosses but is older than 24
  hours, or older than the newest 10 000 that cross, is not sent: one
  gap mark, {\"gap\": {from, to, kinds}}, comes first in its place. With
  no cursor, an empty listen set or no serve grant, nothing crosses and
  the cursor is the newest seq."
  [eng row vis after ^Instant now]
  (let [st (:storage eng)
        idx (listening row)
        cutoff (.minusSeconds now (* 3600 (long replay-hours)))
        start (or (seq-of after) (seq-of (get-in row [:data :cursor])))
        floor (when (and start vis (seq idx)) (replay-floor eng vis idx start))]
    (if (or (nil? start) (nil? vis) (empty? idx))
      {:frames [] :cursor (head eng)}
      (loop [cursor start out [] gap nil]
        (let [batch (store/with-tx st #(store/transitions st % {:since cursor} {:limit 200 :settled true}))
              [cursor out gap full?]
              (reduce (fn [[c out gap _] t]
                        (if (<= (long batch-frames) (count out))
                          (reduced [c out gap true])
                          (let [at (instant-of (:at t))]
                            (if (or (and at (.isBefore at cutoff))
                                    (and floor (<= (long (:id t)) (long floor))))
                              [(:id t) out
                               (if-some [f (frame-of eng row vis idx t false)]
                                 (-> (or gap {:from c :kinds (sorted-set)})
                                     (assoc :to (:id t))
                                     (update :kinds conj (:kind f)))
                                 gap)
                               false]
                              (if-some [f (frame-of eng row vis idx t true)]
                                [(:id t) (conj out f) gap false]
                                [(:id t) out gap false])))))
                      [cursor out gap false] batch)]
          (if (and (not full?) (= 200 (count batch)))
            (recur cursor out gap)
            {:frames (cond->> out gap (into [{:gap (update gap :kinds vec)}]))
             :cursor cursor}))))))

(defonce ^:private slots
  ;; the batches read now, over all peers (R-14.12)
  (Semaphore. (int batches-at-once) true))

(defonce ^:private paced
  ;; peer id → when its last batch was read, in ms
  (atom {}))

(defn batch!
  "Run `f`, the reading of one batch for peer `id`, within R-14.12: at
  most one each second for each peer, at most 8 at the same time over
  all peers, the one that waited longest first."
  [id f]
  (let [k (str id)
        wait (- (+ (long (get @paced k 0)) (long batch-ms)) (System/currentTimeMillis))]
    (when (pos? wait) (Thread/sleep wait))
    (.acquire ^Semaphore slots)
    (try (f)
         (finally
           (swap! paced assoc k (System/currentTimeMillis))
           (.release ^Semaphore slots)))))

;; ── peer_event, on the mounting engine (R-14.10) ───────────────────────

(def ^:private jdbc-opts {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private ddl
  ["CREATE TABLE IF NOT EXISTS waymark10_peer_event (
      peer text NOT NULL,
      seq bigint NOT NULL,
      frame text NOT NULL,
      created_at timestamptz NOT NULL DEFAULT now(),
      PRIMARY KEY (peer, seq))"])

(defn- postgres? [storage]
  (instance? waymark10.server.store.postgres.PostgresStorage storage))

(defonce ^:private ensured (atom #{}))

(defn- ensure! [storage tx]
  (when-not (contains? @ensured storage)
    (doseq [sql ddl]
      (jdbc/execute! tx [sql]))
    (swap! ensured conj storage)))

(defonce ^:private in-memory
  ;; identity hash of a storage with no table → peer id → seq → frame
  (atom {}))

(defn- put-frames!
  "Store `frames`, [seq frame] pairs, for peer `id`; a seq stored already
  is kept as it was."
  [storage id frames]
  (when (seq frames)
    (if (postgres? storage)
      (store/with-tx storage
        (fn [tx]
          (ensure! storage tx)
          (doseq [[s f] frames]
            (jdbc/execute! tx ["INSERT INTO waymark10_peer_event (peer, seq, frame) VALUES (?, ?, ?)
                                ON CONFLICT (peer, seq) DO NOTHING"
                               (str id) s (wire/write-json f)]))))
      (swap! in-memory update-in [(System/identityHashCode storage) (str id)]
             (fn [m] (merge (into (sorted-map) frames) m))))))

(defn- waiting
  "The first `limit` frames waiting for peer `id`, oldest first, as
  [seq frame] pairs."
  [storage id limit]
  (if (postgres? storage)
    (store/with-tx storage
      (fn [tx]
        (ensure! storage tx)
        (mapv (fn [r] [(:seq r) (wire/read-json (str (:frame r)))])
              (jdbc/execute! tx ["SELECT seq, frame FROM waymark10_peer_event
                                  WHERE peer = ? ORDER BY seq LIMIT ?" (str id) (int limit)]
                             jdbc-opts))))
    (vec (take limit (get-in @in-memory [(System/identityHashCode storage) (str id)])))))

(defn- drop-frame! [storage id s]
  (if (postgres? storage)
    (store/with-tx storage
      (fn [tx]
        (ensure! storage tx)
        (jdbc/execute! tx ["DELETE FROM waymark10_peer_event WHERE peer = ? AND seq = ?" (str id) s])))
    (swap! in-memory update-in [(System/identityHashCode storage) (str id)] dissoc s))
  nil)

(defn waiting-count
  "How many frames wait for peer `id` in `storage`."
  [storage id]
  (if (postgres? storage)
    (store/with-tx storage
      (fn [tx]
        (ensure! storage tx)
        (long (:n (jdbc/execute-one! tx ["SELECT count(*) AS n FROM waymark10_peer_event WHERE peer = ?" (str id)]
                                     jdbc-opts)))))
    (count (get-in @in-memory [(System/identityHashCode storage) (str id)]))))

(defn busy?
  "Do more than 5 000 frames wait for peer `id` here (R-14.11)?"
  [eng id]
  (< (long max-waiting) (long (waiting-count (:storage eng) id))))

;; ── the mounting engine (R-14.7, R-14.9 to R-14.11) ────────────────────

(defn- cursor-name [id] (str "peer:" id))

(defn cursor-of
  "The last seq of peer `id`'s log this engine read (R-14.7), or nil."
  [eng id]
  (let [st (:storage eng)]
    (seq-of (store/with-tx st #(store/cursor-get st % (cursor-name id))))))

(defn- at-name [id] (str "peer-at:" id))

(defn cursor-time
  "The time of peer `id`'s cursor (R-14.9), kept beside its seq: the
  `at` of the newest frame this engine took from it, or the time of its
  first take when no frame had come yet. An Instant, or nil."
  [eng id]
  (let [st (:storage eng)]
    (when-some [ms (seq-of (store/with-tx st #(store/cursor-get st % (at-name id))))]
      (Instant/ofEpochMilli (long ms)))))

(defn- newest-at
  "The latest `at` among `frames`, an Instant, or nil."
  [frames]
  (reduce (fn [a f]
            (let [t (try (some-> (:at f) str Instant/parse) (catch Exception _ nil))]
              (if (and t (or (nil? a) (.isAfter ^Instant t ^Instant a))) t a)))
          nil (filter map? frames)))

(defn- seq-in [f]
  (seq-of (if (:gap f) (get-in f [:gap :to]) (:seq f))))

(defn- heard-of
  "Frame `f` of peer `peer` as a contributor hears it."
  [peer f]
  (if-some [g (:gap f)]
    {:peer peer
     :gap (cond-> {:from (seq-of (:from g)) :to (seq-of (:to g))
                   :kinds (mapv #(str peer "~" %) (listed (:kinds g)))}
            (:since g) (assoc :since (text (:since g))))}
    {:peer peer
     :t (cond-> {:id (seq-of (:seq f)) :kind (str peer "~" (:kind f)) :resource-id (text (:id f))
                 :action (text (:action f)) :from-state (text (:from f)) :to-state (text (:to f))
                 :at (text (:at f))}
          (:version f) (assoc :version (text (:version f)))
          (map? (:wake f)) (assoc :wake (:wake f))
          (map? (:peer_caller f)) (assoc :peer-caller (:peer_caller f)))}))

(defonce ^:private locks
  ;; peer id → the lock its wakes run under
  (atom {}))

(defn- lock-of [id]
  (let [k (str id)]
    (or (get @locks k)
        (get (swap! locks (fn [m] (if (contains? m k) m (assoc m k (Object.))))) k))))

(defn- href-of
  "The collection href publication `pub` gives remote kind `k`, or nil."
  [pub k]
  (some (fn [[n e]] (when (= k (text n)) (some-> (:href e) str not-empty)))
        (get-in pub [:discovery :resources])))

(defn- enc ^String [s]
  (java.net.URLEncoder/encode (str s) "UTF-8"))

(defn catch-up
  "R-14.9: the rows of each kind of gap `g` that changed after its
  `since`, read on peer `row`'s engine through the link — a forwarded
  GET of the kind's collection with `updated_after`, which that engine
  reads off its transition log → {full kind [id …]}. At most
  `catch-up-pages` pages of 100 are read for one kind. A gap with no
  `since`, a kind the publication gives no href, or an answer that is
  not 200 gives no more ids, with a warning, and the wake runs on."
  [eng row g]
  ;; resolved at the call: peer-calls reaches the grants, and through
  ;; them more of the engine than this namespace should load
  (let [forward! (requiring-resolve 'waymark10.server.peer-calls/forward!)
        peer (str (get-in row [:data :name]))
        pub (owner/publication-of row)
        since (text (:since g))]
    (into (sorted-map)
          (for [full (:kinds g)
                :let [k (if (str/starts-with? full (str peer "~"))
                          (subs full (inc (count peer)))
                          full)
                      href (href-of pub k)]]
            [full
             (if-not (and since href)
               (do (warn! "no catch-up of " full " from peer " peer ": "
                          (if since "its collection has no published href" "the cursor has no time"))
                   [])
               (loop [n 1 ids []]
                 (let [resp (forward! eng (str (:id row))
                                      {:method :get :path href
                                       :query (str "updated_after=" (enc since)
                                                   "&page%5Bsize%5D=100&page%5Bnumber%5D=" n)
                                       :headers {"accept" "application/json"}})
                       ok? (= 200 (:status resp))
                       items (when ok?
                               (get-in (wire/read-json (str (:body resp))) [:data :items]))
                       ids (into ids
                                 (keep #(or (text (:id %))
                                            (some-> (:self %) str (str/split #"/") last)))
                                 items)]
                   (cond
                     (not ok?)
                     (do (warn! "the catch-up of " full " from peer " peer
                                " answered " (:status resp))
                         ids)
                     (and (= 100 (count items)) (< n (long catch-up-pages))) (recur (inc n) ids)
                     :else ids))))]))))

(defn wake!
  "Run the wakes of the frames waiting for peer `row`, oldest first, and
  delete each one when every contributor ran it (R-14.10). A contributor
  that throws leaves its frame, and the frames after it, for the next
  pass. → how many ran."
  [eng row]
  (let [st (:storage eng)
        id (str (:id row))
        peer (str (get-in row [:data :name]))]
    (locking (lock-of id)
      (loop [n 0]
        (let [batch (waiting st id 100)
              ran (reduce (fn [ran [s f]]
                            (if (try (let [heard (heard-of peer f)
                                           found (delay (catch-up eng row (:gap heard)))]
                                       (doseq [[_ {w :wake! c :catch-up}] @contributors :when w]
                                         (w eng (cond-> heard
                                                  (and c (:gap heard))
                                                  (assoc-in [:gap :found] @found)))))
                                     true
                                     (catch Exception e
                                       (warn! "the wake of frame " s " from peer " id
                                              " failed; the next pass runs it again: " (ex-message e))
                                       false))
                              (do (drop-frame! st id s) (inc ran))
                              (reduced ran)))
                          0 batch)]
          (if (and (= 100 (count batch)) (= 100 ran))
            (recur (+ n ran))
            (+ n ran)))))))

(defn take-frames!
  "The batch `frames` from peer `row`, read on its engine up to log seq
  `cursor` (R-14.7, R-14.10, R-14.11): each frame past this engine's
  cursor that a contributor hears is stored in peer_event, the cursor
  moves on, and the wakes run → {:taken n :cursor c}. The time of the
  cursor moves with it (`cursor-time`), and a gap mark is stored with
  the time before this batch as its `since` (R-14.9). While more than
  5 000 frames wait for this peer it takes nothing → {:busy seconds}."
  [eng row frames cursor]
  (let [st (:storage eng)
        id (str (:id row))
        peer (str (get-in row [:data :name]))]
    (if (busy? eng id)
      {:busy 5}
      (let [mine (cursor-of eng id)
            since (cursor-time eng id)
            entries (entries-of eng)
            kept (vec (for [f frames
                            :when (map? f)
                            :let [s (seq-in f)]
                            :when (and s (or (nil? mine) (< (long mine) (long s)))
                                       (let [heard (heard-of peer f)]
                                         (some #(hears-any? % heard) entries)))]
                        [s (cond-> f
                             (and (map? (:gap f)) since) (assoc-in [:gap :since] (str since)))]))
            top (reduce max (or mine 0) (keep identity (cons (seq-of cursor) (map seq-in (filter map? frames)))))
            at (or (newest-at frames) since (Instant/now))]
        (put-frames! st id kept)
        (when (or (some? mine) (some? (seq-of cursor)) (seq kept))
          (store/with-tx st #(store/cursor-set! st % (cursor-name id) top))
          (store/with-tx st #(store/cursor-set! st % (at-name id) (.toEpochMilli ^Instant at))))
        (wake! eng row)
        {:taken (count kept) :cursor top}))))
