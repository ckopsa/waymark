(ns waymark10.server.events
  "Events (phase 6): the transactional outbox on the wire. The
  transition log IS the outbox — append-transition! pg_notifies
  waymark10_transitions inside the write's transaction, so an event
  exists iff its commit does. This namespace builds the dispatcher
  over it and the SSE surface the router exposes.

  The dispatcher: one dedicated LISTEN connection (raw pgjdbc, never
  from the Hikari pool — getNotifications parks it) plus a poll
  backstop; every wake-up (notification OR the poll interval, default
  2s) reads the log since the last-seen id and delivers, so
  notifications carry liveness only and the log carries truth.
  Delivery is exactly-once per connection in id order by
  construction: the single dispatcher thread is the only live
  enqueuer and it only ever advances past ids it has delivered —
  dedupe across notify/poll is the since-last-seen read itself, and a
  per-subscription delivered-id floor keeps a replay horizon honest
  when the dispatcher's poll lags the subscribe.

  Replay: a subscription with :since (SSE Last-Event-ID) is born
  paused — live deliveries buffer in :pending while the backlog
  enqueues from the log, then pending events beyond the replayed
  horizon flush and the stream goes live. No gaps, no duplicates;
  at-least-once across reconnects (the client replays from its last
  id).

  Recorded limits, each a sentence:
  - Commit-order vs id-order: two interleaved writes can commit out
    of id order, and a since-id poll that has advanced past a
    not-yet-visible lower id skips it — waymark9's dispatcher had the
    identical property; the row lock serializes per-resource, so a
    single resource's stream never gapes.
  - A slow consumer's full queue (1024) drops with a warning —
    truth is replayable from the log by Last-Event-ID; only liveness
    is lost. A dropped event costs a counter bump, the warning is told
    once per subscription per `overflow-warn-ms` with its count, and a
    queue that stays full past `:reap-ms` (default 60s) is dropped as
    dead: nobody drains it.
  - Event frames carry the stored summary bytes, written under the
    law law_revision names — log prose is never re-rendered.

  DERIVATION-CLASS EVENTS (batch C — waymark9's second channel comes
  home). Maintenance changes — cross-row count/sum recomputes, clock
  flips, bulk law restamps — are not transitions (no version, no log
  row), so they get their own outbox: waymark10_observations (id
  bigserial, kind, resource_id NULLABLE — a bulk restamp is
  kind-wide, class, changed jsonb, at), appended INSIDE the
  maintenance write's transaction with pg_notify on its own channel
  (waymark10_observations), so an observation exists iff its commit
  does. The dispatcher LISTENs both channels and drains both tables;
  a subscription opts into classes ({:classes #{:transition
  :derivation}}, default transitions-only so the coherence consumer
  and the webhook deliverer — which ride subscriptions as transition
  feeds — never see a shape they predate). SSE frames derivations as
  `event: derivation` with NO id line: Last-Event-ID replay covers
  transitions only (recorded scope — the observations table is the
  record; a consumer that missed a flip re-derives from the
  envelope). Derivations bypass a replaying subscription's pause
  (their ids are a different sequence; ordering across classes is not
  promised — recorded). Observations are a Postgres surface: on any
  other backend record-observation! is a warned no-op (recorded
  scope; the store protocol is another batch's file, so the DDL and
  reads live here).

  SSE: http-kit channels, one writer thread per connection; a
  heartbeat comment frame every :sse-heartbeat-ms (default 15s)
  doubles as the disconnect probe — send! returns false on a closed
  channel and the writer unsubscribes, so a silent disconnect cleans
  up within one heartbeat. Engines built without engine/start! have
  no dispatcher; the router answers 503 (documented pick — lazy-start
  would hide a lifecycle the operator should own)."
  (:require [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [org.httpkit.server :as http]
            [waymark10.server.invoke :as inv]
            [waymark10.server.listen :as listen]
            [waymark10.server.problems :as p]
            [waymark10.server.store :as store]
            [waymark10.server.store.postgres :as pg]
            [waymark10.wire :as wire])
  (:import (java.lang.reflect Field)
           (java.nio.channels SelectionKey)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)
           (org.httpkit.server AsyncChannel)
           (org.postgresql PGConnection)
           (org.postgresql.util PGobject)))

(set! *warn-on-reflection* true)

(defn- warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "waymark10 events: " parts))))

;; ── the derivation outbox (batch C) ─────────────────────────────────

(def observations-channel "waymark10_observations")

(def ^:private jdbc-opts {:builder-fn rs/as-unqualified-lower-maps})

(def ^:private observations-ddl
  ["CREATE TABLE IF NOT EXISTS waymark10_observations (
      id bigserial PRIMARY KEY,
      kind text NOT NULL,
      resource_id text,
      class text NOT NULL,
      changed jsonb,
      at timestamptz NOT NULL DEFAULT now())"
   "CREATE INDEX IF NOT EXISTS ix_wm10_obs_kind
      ON waymark10_observations (kind, id)"])

(defn- pg-storage? [st]
  (instance? waymark10.server.store.postgres.PostgresStorage st))

(defonce ^:private obs-ensured (atom #{}))

(defn- ensure-observations! [storage tx]
  (when-not (contains? @obs-ensured storage)
    ;; a read-only storage (quiet mode, server/quiet) reads the table
    ;; the live engine made, and makes none
    (when-not (.isReadOnly ^com.zaxxer.hikari.HikariDataSource (:ds storage))
      (doseq [sql observations-ddl]
        (jdbc/execute! tx [sql])))
    (swap! obs-ensured conj storage)))

(defn record-observation!
  "Append one derivation-class observation INSIDE the caller's
  transaction — the maintenance write's outbox half. class is
  \"recompute\" | \"flip\" | \"restamp\"; resource-id nil means the
  whole kind (a bulk restamp). changed is a JSON-able value (fact
  names, or the restamp's revision map)."
  [storage tx {:keys [kind resource-id class changed]}]
  (if-not (pg-storage? storage)
    (warn! "derivation observations are a Postgres surface; dropping "
           class " on " (name kind) " (recorded scope)")
    (do
      (ensure-observations! storage tx)
      (let [res (jdbc/execute-one!
                 tx
                 ["INSERT INTO waymark10_observations
                     (kind, resource_id, class, changed)
                   VALUES (?, ?, ?, ?) RETURNING id"
                  (name kind) resource-id (str class)
                  (when (some? changed)
                    (doto (PGobject.)
                      (.setType "jsonb")
                      (.setValue (wire/write-json changed))))]
                 jdbc-opts)]
        (jdbc/execute-one! tx ["SELECT pg_notify(?, ?)"
                               observations-channel (str (:id res))])
        (:id res)))))

(defn- obs->event [r]
  {::class :derivation
   :id (:id r)
   :kind (keyword (:kind r))
   :resource-id (:resource_id r)
   :class (:class r)
   :changed (when-some [c (:changed r)]
              (wire/read-json (.getValue ^PGobject c)))
   :at (when-some [t (:at r)]
         (if (instance? java.sql.Timestamp t)
           (.toInstant ^java.sql.Timestamp t)
           t))})

(defn- observations-since [storage after limit]
  (if-not (pg-storage? storage)
    []
    (store/with-tx storage
      (fn [tx]
        (ensure-observations! storage tx)
        (mapv obs->event
              (jdbc/execute! tx
                             [(str "SELECT * FROM waymark10_observations"
                                   " WHERE id > ? ORDER BY id LIMIT " (long limit))
                              (long after)]
                             jdbc-opts))))))

(defn- last-observation-id [storage]
  (if-not (pg-storage? storage)
    0
    (store/with-tx storage
      (fn [tx]
        (ensure-observations! storage tx)
        (or (:id (jdbc/execute-one!
                  tx ["SELECT max(id) AS id FROM waymark10_observations"]
                  jdbc-opts))
            0)))))

;; ── subscriptions ───────────────────────────────────────────────────

(defn- entry
  "The subscription as a listener entry for `t` (E-4.5): a watched row
  is `{kinds [k], ids [id]}`, a kind list is `{kinds ...}`, and no
  narrowing is the empty entry that hears every transition."
  [sub t]
  (if-some [[k id] (:resource sub)]
    ;; a kind-wide observation (bulk restamp, resource_id nil) reaches
    ;; every watcher of the kind's rows
    (cond-> {:kinds [k]} (some? (:resource-id t)) (assoc :ids [id]))
    {:kinds (:kinds sub)}))

(defn- wants?
  "The event class is the SSE's own check, run before the listener
  predicate (E-1.7)."
  [sub t]
  (and (contains? (:classes sub) (::class t :transition))
       (listen/matches? nil (entry sub t) t)))

(def ^:private overflow-warn-ms
  "How often one subscription's overflow is told: one line per
  interval, with the count it dropped, never one line per event."
  10000)

(def ^:private reap-ms
  "How long a subscription's queue may stay full before the dispatcher
  drops it as dead."
  60000)

(defn- enqueue!
  "Offer t to sub's queue; the caller holds (:state sub). A full queue
  costs a counter bump and no string per dropped event: the overflow
  is told once per `overflow-warn-ms` per subscription, with its
  count, and `:full-since` marks when the queue last stopped taking."
  [sub t]
  (let [state (:state sub)]
    (if (.offer ^LinkedBlockingQueue (:queue sub) t)
      (when (:full-since @state)
        (swap! state assoc :full-since nil))
      (let [now (System/currentTimeMillis)
            {:keys [full-since dropped warned-at]} @state
            dropped (inc (or dropped 0))]
        (if (< (- now (or warned-at 0)) overflow-warn-ms)
          (swap! state assoc :dropped dropped :full-since (or full-since now))
          (do (swap! state assoc :dropped 0 :warned-at now
                     :full-since (or full-since now))
              (warn! "subscriber " (:id sub) " queue full; dropped " dropped
                     " event(s) — replay by Last-Event-ID recovers"
                     " transitions, a refetch re-derives derivations")))))))

(defn- deliver-event! [sub t]
  (locking (:state sub)
    (let [{:keys [paused delivered]} @(:state sub)]
      (cond
        ;; derivations ride a separate id sequence and promise no
        ;; replay: they bypass the transition floor and the replay
        ;; pause (recorded — ordering across classes is not promised)
        (= :derivation (::class t))
        (enqueue! sub t)

        paused
        (swap! (:state sub) update :pending conj t)

        ;; the per-subscription floor: exactly-once even when the
        ;; dispatcher's poll lags a replay horizon
        (<= (:id t) delivered) nil

        :else
        (do (swap! (:state sub) assoc :delivered (:id t))
            (enqueue! sub t))))))

(defn- log-since [storage after limit]
  (store/with-tx storage
    (fn [tx] (store/transitions storage tx {:since after} {:limit limit}))))

(def ^:private replay-tries
  "How many times a replay asks for the settled log before it reads the
  log as it stands."
  6)

(defn- backlog
  "Every log row after after-id, for a replay. A replay has one pass,
  and the floor it leaves (`:delivered`) drops every lower id that
  comes later, so each page is a SETTLED read: no id still in flight
  is passed. When the writers outlast `replay-tries` the page is read
  as it stands, the read this was before, and the log says so: a
  stream that opens and may miss an event in flight is asked for again
  by Last-Event-ID, and one that never opens is not."
  [storage after-id]
  (loop [acc [] after after-id]
    (let [batch (or (store/settled-transitions storage {:since after}
                                               {:limit 500} replay-tries)
                    (do (warn! "replay after " after ": the log did not"
                               " settle; reading it as it stands")
                        (log-since storage after 500)))]
      (if (= 500 (count batch))
        (recur (into acc batch) (:id (last batch)))
        (into acc batch)))))

(defn- replay!
  "Enqueue the backlog after after-id, then flush live events buffered
  past the replayed horizon, in order — then go live."
  [d sub after-id]
  (let [rows (backlog (:storage d) after-id)]
    (locking (:state sub)
      (let [delivered
            (reduce (fn [last-id t]
                      (when (wants? sub t)
                        (.offer ^LinkedBlockingQueue (:queue sub) t))
                      (max last-id (:id t)))
                    after-id rows)
            delivered
            (reduce (fn [last-id t]
                      (if (> (:id t) last-id)
                        (do (.offer ^LinkedBlockingQueue (:queue sub) t)
                            (:id t))
                        last-id))
                    delivered
                    (:pending @(:state sub)))]
        (swap! (:state sub) assoc
               :paused false :pending [] :delivered delivered)))))

(defn subscribe
  "→ a subscription. opts: :kinds (set, nil = all), :resource
  [kind id], :since (log id — replay everything after it before going
  live), :classes (set of :transition/:derivation; default
  #{:transition}, so consumers that predate the derivation class —
  coherence, the webhook deliverer — never see a shape they did not
  ask for)."
  [d {:keys [kinds resource since classes]}]
  (let [sub {:id (str (random-uuid))
             :kinds (not-empty (set (or kinds #{})))
             :resource resource
             :classes (or (not-empty (set classes)) #{:transition})
             :queue (LinkedBlockingQueue. 1024)
             :state (atom {:paused (some? since)
                           :pending []
                           :delivered (or since 0)})}]
    (swap! (:subs d) conj sub)
    (when since (replay! d sub since))
    sub))

(defn unsubscribe [d sub]
  (swap! (:subs d) disj sub)
  ;; wake a parked writer immediately rather than at its next heartbeat
  (.offer ^LinkedBlockingQueue (:queue sub) ::closed)
  nil)

(defn take-event
  "The subscription's next transition; nil on timeout, ::closed after
  unsubscribe."
  [sub timeout-ms]
  (.poll ^LinkedBlockingQueue (:queue sub)
         (long timeout-ms) TimeUnit/MILLISECONDS))

(defn take-wake
  "For a consumer that reads an event as a wake signal only: the next
  event as take-event answers it, with every event queued behind it
  drained in the same call. A burst is one wake and one pass, not one
  pass per transition — a consumer that re-read the log per queued
  event fell behind its own queue and filled it. ::closed when
  unsubscribe is among them. The first wait is take-event's own, so a
  subscription without a queue (a stub, no dispatcher) waits as
  take-event does and drains nothing."
  [sub timeout-ms]
  (let [evt (take-event sub timeout-ms)]
    (if-some [^LinkedBlockingQueue q (:queue sub)]
      (let [behind (java.util.ArrayList.)]
        (.drainTo q behind)
        (if (or (= ::closed evt) (.contains behind ::closed)) ::closed evt))
      evt)))

;; ── the dispatcher ──────────────────────────────────────────────────

(defn- drain!
  "Deliver the log after `:last-seen`, then the observations. The log
  is a SETTLED read: `:last-seen` and each subscription's `:delivered`
  floor drop every lower id that comes later, so no id still in flight
  is passed. A read that answers nil keeps `:last-seen`, and the next
  wake (the lower id's own NOTIFY, or the poll) asks again. The cost:
  the read takes the log's order lock exclusively on every wake, and
  while a writer is in flight appends queue behind it for up to the
  store's settle wait, as they do behind the consumers' drain."
  [d]
  (loop []
    (when-some [rows (store/with-tx (:storage d)
                       (fn [tx]
                         (store/transitions (:storage d) tx
                                            {:since @(:last-seen d)}
                                            {:limit 500 :settled true})))]
      (doseq [t rows]
        (doseq [sub @(:subs d)]
          (when (wants? sub t) (deliver-event! sub t)))
        (swap! (:last-seen d) max (:id t)))
      (when (= 500 (count rows)) (recur))))
  ;; the second class: observations drain on the same wake-ups, their
  ;; own id horizon (a different sequence, deliberately uncompared)
  (loop []
    (let [rows (observations-since (:storage d) @(:last-obs d) 500)]
      (doseq [t rows]
        (doseq [sub @(:subs d)]
          (when (wants? sub t) (deliver-event! sub t)))
        (swap! (:last-obs d) max (:id t)))
      (when (= 500 (count rows)) (recur)))))

(defn- reap!
  "Drop every subscription whose queue has stayed full past `:reap-ms`:
  nobody drains it, so it is dead, and each event it is offered is
  work for nothing. Its queue is cleared and handed ::closed, so a
  writer still parked on it ends and cleans up."
  [d]
  (let [now (System/currentTimeMillis)
        limit (:reap-ms d reap-ms)]
    (doseq [sub @(:subs d)
            :let [since (:full-since @(:state sub))]
            :when (and since (> (- now since) limit))]
      (warn! "subscriber " (:id sub) " queue full for "
             (quot (- now since) 1000) "s; dropped as dead")
      (swap! (:subs d) disj sub)
      (.clear ^LinkedBlockingQueue (:queue sub))
      (.offer ^LinkedBlockingQueue (:queue sub) ::closed))))

(defn dispatcher
  "Start the transition dispatcher for an engine: LISTEN + poll
  backstop feeding subscribers. opts {:poll-ms 2000}. Returns the
  running dispatcher; stop! ends it."
  [eng {:keys [poll-ms reap-ms] :or {poll-ms 2000 reap-ms reap-ms}}]
  (let [storage (:storage eng)
        ;; one parked connection LISTENs both channels; the listener
        ;; reopens it when it dies, and the poll carries the beat until
        ;; it is back
        listener (or (pg/listener storage
                                  [pg/notify-channel observations-channel]
                                  warn!)
                     (warn! "no LISTEN connection (not a Postgres storage);"
                            " running on the poll backstop alone"))
        d {:eng eng
           :storage storage
           ;; a SETTLED read, as the consumers' seed is: drain! reads
           ;; after this id, so a lower id still in flight here would
           ;; commit under it and reach no live subscriber. When the
           ;; writers outlast `replay-tries` the log is read as it
           ;; stands, as `backlog` reads it, and the log says so; that
           ;; read never answers nil, so 0 here is an empty log.
           :last-seen (atom (or (:id (first
                                      (or (store/settled-transitions
                                           storage {}
                                           {:newest-first true :limit 1}
                                           replay-tries)
                                          (do (warn! "dispatcher seed: the log did"
                                                     " not settle; reading it as"
                                                     " it stands")
                                              (store/with-tx storage
                                                (fn [tx]
                                                  (store/transitions
                                                   storage tx {}
                                                   {:newest-first true :limit 1})))))))
                                0))
           :last-obs (atom (last-observation-id storage))
           :subs (atom #{})
           :reap-ms reap-ms
           :running (atom true)
           :listener listener}
        t (Thread.
           ^Runnable
           (fn []
             (while @(:running d)
               (try
                 ;; the wait IS the backstop: a notification wakes it
                 ;; early, the timeout polls regardless
                 (if listener
                   (pg/await-notifications! listener poll-ms)
                   (Thread/sleep (long poll-ms)))
                 (drain! d)
                 (reap! d)
                 (catch InterruptedException _ nil)
                 (catch Exception e
                   (when @(:running d)
                     (warn! "dispatcher loop: " (ex-message e))
                     (try (Thread/sleep (long poll-ms))
                          (catch InterruptedException _ nil)))))))
           "waymark10-dispatcher")]
    (doto ^Thread t (.setDaemon true) (.start))
    (assoc d :thread t)))

(defn stop! [d]
  (reset! (:running d) false)
  (pg/close-listener! (:listener d))
  (some-> ^Thread (:thread d) .interrupt)
  nil)

;; ── the wire shape ──────────────────────────────────────────────────

(defn transition-payload
  "One transition as wire JSON — the SSE frame's data (and, later, the
  webhook delivery's)."
  [eng t]
  (let [rdef (get (inv/resources eng) (:kind t))]
    (p/wire-value
     {:kind (:kind t)
      :self (str "/api/" (:plural rdef) "/" (:resource-id t))
      :action (:action t)
      :from (:from-state t)
      :to (:to-state t)
      :actor (:actor t)
      :at (str (:at t))
      :law-revision (:law-revision t)
      :summary (:summary t)})))

(defn visible-transition
  "One transition payload as a viewer may see it: the payload when
  `vis` admits the row its `self` names, nil otherwise. The rule is
  :row? on that row, the one router/check-row! holds the per-resource
  stream to. nil `vis` is an unscoped viewer and sees it whole. The
  payload is `transition-payload`'s, read by wire key or by keyword.
  `shown?`, when given, is the kind read rule's (fn [kind id] bool)
  for the viewer (read-rule/shown-fn, ticket 17c700bd): ANDed with
  :row?, and asked with nil `vis` as well."
  ([vis payload] (visible-transition vis payload nil))
  ([vis payload shown?]
   (let [field (fn [k] (or (get payload k) (get payload (keyword k))))
         kind (some-> (field "kind") name keyword)
         [_ id] (re-matches #"/api/[^/?#]+/([^/?#]+)" (str (field "self")))]
     (cond
       (and shown? kind id (not (shown? kind id))) nil
       (nil? vis) payload
       (and kind id ((:row? vis) kind id)) payload
       :else nil))))

(defn shown-event?
  "Does `shown?` — the kind read rule for the stream's caller
  (read-rule/live-shown-fn, ticket 17c700bd) — show the row this
  dispatcher event names? No `shown?`, or an event naming no row, is
  shown."
  [shown? evt]
  (or (nil? shown?) (not (map? evt)) (nil? (:resource-id evt))
      (boolean (shown? (:kind evt) (:resource-id evt)))))

(defn derivation-payload
  "One observation as wire JSON — the derivation frame's data. self is
  nil for a kind-wide observation (a bulk restamp names no row)."
  [eng t]
  (let [rdef (get (inv/resources eng) (:kind t))]
    (p/wire-value
     {:kind (:kind t)
      :self (when (:resource-id t)
              (str "/api/" (:plural rdef) "/" (:resource-id t)))
      :class (:class t)
      :changed (:changed t)
      :at (str (:at t))})))

(defn frame ^String [eng t]
  (if (= :derivation (::class t))
    ;; no id line: Last-Event-ID resumes transitions only — a
    ;; derivation's replay is recomputation from the envelope
    (str "event: derivation\n"
         "data: " (wire/write-json (derivation-payload eng t)) "\n\n")
    (str "event: transition\n"
         "id: " (:id t) "\n"
         "data: " (wire/write-json (transition-payload eng t)) "\n\n")))

;; ── SSE over http-kit ───────────────────────────────────────────────

(def ^:private sse-headers
  {"Content-Type" "text/event-stream"
   "Cache-Control" "no-cache"
   "X-Accel-Buffering" "no"})

(def ^:private channel-key-field
  (delay (doto (.getDeclaredField AsyncChannel "key")
           (.setAccessible true))))

(defn channel-alive?
  "Is this http-kit channel's socket still open? Verified quirk of
  http-kit 2.8.0 plain-HTTP streaming (the #375 per-request
  AsyncChannel): closeKey notifies the KEY ATTACHMENT's stale
  channel, so a streaming response's on-close never fires and send!
  keeps answering true into a closed socket — the docstring's
  'heartbeat doubles as the disconnect probe' held only for
  websockets. The underlying SelectionKey knows the truth (a FIN
  read or a failed selector write invalidates it), so the writer
  threads probe it each heartbeat tick. Reflection, guarded: an
  unreadable field degrades to 'alive' — the old behavior, a leak
  but never a wrong disconnect."
  [ch]
  (try
    (let [^SelectionKey k (.get ^Field @channel-key-field ch)]
      (.isValid k))
    (catch Throwable _ true)))

(defn sse-handler
  "The streaming response for one subscription: replay from :since,
  then live frames; heartbeat comments every hb-ms. The SSE surface
  speaks both event classes — `event: transition` (with ids) and
  `event: derivation` (without; batch C).

  The subscription hook (the presence seam): :on-subscribe fires once
  beside the subscribe, :on-unsubscribe exactly once with the
  unsubscribe (writer-detected disconnects and :on-close race; the
  cleanup gate keeps the hook single-shot) — the router uses the pair
  to register a per-resource stream AS presence. Hook failures warn
  and never touch the stream. :shown? drops the events of a row the
  kind read rule hides from the caller (`shown-event?`)."
  [eng d {:keys [kinds resource since on-subscribe on-unsubscribe shown?]} req]
  (let [hb-ms (:sse-heartbeat-ms eng 15000)
        sub (subscribe d {:kinds kinds :resource resource :since since
                          :classes #{:transition :derivation}})
        _ (when on-subscribe
            (try (on-subscribe)
                 (catch Exception e
                   (warn! "subscribe hook: " (ex-message e)))))
        done (atom false)
        cleanup! (fn []
                   (when (compare-and-set! done false true)
                     (unsubscribe d sub)
                     (when on-unsubscribe
                       (try (on-unsubscribe)
                            (catch Exception e
                              (warn! "unsubscribe hook: " (ex-message e)))))))]
    (http/as-channel
     req
     {:on-open
      (fn [ch]
        (http/send! ch {:status 200 :headers sse-headers
                        :body ": stream open\n\n"}
                    false)
        (let [t (Thread.
                 ^Runnable
                 (fn []
                   (try
                     (loop []
                       (let [evt (take-event sub hb-ms)]
                         (cond
                           (= ::closed evt) nil
                           (nil? evt) (when (and (http/send! ch ": hb\n\n" false)
                                                 (channel-alive? ch))
                                        (recur))
                           :else (when (or (not (shown-event? shown? evt))
                                           (and (http/send! ch (frame eng evt) false)
                                                (channel-alive? ch)))
                                   (recur)))))
                     (finally (cleanup!))))
                 (str "waymark10-sse-" (:id sub)))]
          (doto ^Thread t (.setDaemon true) (.start))))
      :on-close
      (fn [_ch _status]
        (cleanup!))})))
