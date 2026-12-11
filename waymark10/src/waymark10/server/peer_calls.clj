(ns waymark10.server.peer-calls
  "The link between two paired engines (docs/spec-peering.md § 2, piece
  5a): the forward, its limits and its problems on the engine that
  mounts; the run of one call through this engine's own router on the
  engine that serves.

  TWO MODES, ONE ANSWER (R-2.13). The mounting engine forwards DIRECTLY,
  signed, to the other engine's `/forward` when its row has the other's
  `url` (R-2.12). Otherwise it puts the call on the peer's queue —
  `relay_calls.clj` with no change, keyed by the peer id (R-2.8) — where
  the serving engine's long poll takes it (R-2.4) and its answer lands,
  the first one winning (R-2.5).

  NOTHING ELSE CROSSES. Headers pass by the allow lists of R-2.6, in
  each direction and on each side: a credential or a session never
  does. The serving engine runs a call AS peer:<id> WITH THE SERVE
  GRANT, at most 8 at a time (R-2.7), and refuses it for a row that is
  not live or wears no approved serve grant.

  IN MEMORY, as the relay's calls are: a forward does not outlive the
  caller that waits on it.

  POWERS (§ 7): `power!` forwards `waymark_power` on `{peer}~{tool}` to
  the peer's own power door, and gives a held answer on with its
  `held_call` named under the peer (R-7.3, R-7.4)."
  (:require [clojure.string :as str]
            [waymark10.server.grants :as grants]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peer-attempts :as attempts]
            [waymark10.server.peering.counts :as counts]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.server.secrets :as secrets]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.io InputStream)
           (java.nio.charset StandardCharsets)
           (java.time Instant)
           (java.util.concurrent ExecutionException Semaphore)
           (java.util.concurrent.atomic AtomicBoolean)))

(set! *warn-on-reflection* true)

;; ── the limits (R-2.7, R-2.9, R-2.10) ──────────────────────────────────

(def ^:dynamic *answer-ms*
  "How long the mounting engine waits for an answer."
  30000)

(def ^:dynamic *max-waiting*
  "How many forwards may wait on one peer at the same time."
  256)

(def max-request-bytes
  "The largest request body the mounting engine forwards."
  (* 1024 1024))

(def max-answer-bytes
  "The largest answer body the serving engine sends."
  (* 4 1024 1024))

(def running-at-once
  "How many calls of one peer the serving engine runs at the same time."
  8)

(def away-seconds
  "How long since the other engine was heard before it is away."
  60)

;; ── the headers (R-2.6) ────────────────────────────────────────────────

(def to-serving
  "The headers that cross to the serving engine."
  #{"content-type" "accept" "if-match" "if-none-match" "idempotency-key"
    "waymark-acknowledge" "waymark-confirm" "prefer"})

(def back
  "The headers that cross back, beside every `waymark-*` one."
  #{"content-type" "etag" "location" "link" "retry-after"})

(def never
  "The headers that never cross: credentials and sessions."
  #{"authorization" "cookie" "set-cookie" "x-waymark-grant" "x-waymark-as"})

(defn- crossing [allowed? headers]
  (into {}
        (keep (fn [[k v]]
                (let [n (str/lower-case (if (keyword? k) (name k) (str k)))]
                  (when (and (some? v) (not (never n)) (allowed? n))
                    [n (str v)]))))
        headers))

(defn headers-to-serving
  "`headers` as they may cross to the serving engine, names in lower case."
  [headers]
  (crossing to-serving headers))

(defn headers-back
  "`headers` as they may cross back to the mounting engine."
  [headers]
  (crossing #(or (contains? back %) (str/starts-with? % "waymark-")) headers))

;; ── the pieces ─────────────────────────────────────────────────────────

(defn- text-of ^String [b]
  (cond
    (nil? b) nil
    (string? b) b
    (bytes? b) (String. ^bytes b StandardCharsets/UTF_8)
    (instance? InputStream b) (slurp b :encoding "UTF-8")
    :else (str b)))

(defn- size-of ^long [^String s]
  (if s (alength (.getBytes s StandardCharsets/UTF_8)) 0))

(defn- now-of ^Instant [eng]
  (or (some-> (:now-fn eng) (apply []) instant-of) (Instant/now)))

(defn- peer-name [row]
  (get-in row [:data :name]))

(defn- answer-of
  "A problem as the answer a forward gives."
  [e]
  (let [{:keys [status headers body]} (p/->response e)]
    {:status status :headers (headers-back headers) :body body}))

(defn problem
  "A problem of `type` as the answer a forward gives."
  [type status title data]
  (answer-of (p/problem type status title data)))

(defonce ^{:doc "(fn [eng peer-id]), run on its own thread when a forward to that
  peer is refused because its engine does not serve this one (R-14.19,
  rule 3). peering.remote fills it: this namespace may not require the
  events."}
  not-served-hook (atom nil))

(defn not-served
  "What answer `resp` says when the other engine does not serve this one,
  its 403 `peer-not-served`: :paused for a pause there, which reads as
  away (R-14.19), else :refused; nil for each other answer."
  [resp]
  (when (= 403 (:status resp))
    (let [doc (try (wire/read-json (str (:body resp))) (catch Exception _ nil))]
      (when (and (map? doc) (str/includes? (str (:type doc)) "peer-not-served"))
        (if (= "paused" (some-> (:standing doc) str)) :paused :refused)))))

(defn- away [row]
  (problem :peer-away 503 "The peer is away"
           {:detail (str "The engine of peer " (peer-name row)
                         " was not heard from in the last minute, so the call was not sent.")
            :peer (peer-name row)
            :seen_at (get-in row [:data :seen_at])}))

(defn- timed-out [row]
  (assoc (problem :peer-timeout 504 "The peer did not answer"
                  {:detail (str "The engine of peer " (peer-name row) " gave no answer in "
                                (quot (long *answer-ms*) 1000) " seconds, and the call is forgotten.")
                   :peer (peer-name row)})
         ::timed-out true))

(def ambiguous-sentence
  "What a write whose answer was lost tells its caller (R-9.6)."
  (str "The remote engine possibly applied this. Send the same call again: it carries the"
       " same key, and the remote engine replays the first answer."))

(defn- ambiguous [row k]
  (problem :peer-timeout 504 "The peer did not answer"
           {:detail ambiguous-sentence
            :peer (peer-name row)
            :ambiguous true
            :idempotency_key k}))

(defn- busy [row]
  (problem :peer-busy 503 "The peer is busy"
           {:detail (str *max-waiting* " calls wait on peer " (peer-name row)
                         " already; send this one again in 5 seconds.")
            :peer (peer-name row)
            :waymark10/headers {"Retry-After" "5"}}))

(defn away?
  "Was the other engine of `row` not heard from in the last minute, or
  never (R-2.10)?"
  [row ^Instant now]
  (let [seen (instant-of (get-in row [:data :seen_at]))]
    (or (nil? seen) (.isBefore ^Instant seen (.minusSeconds now (long away-seconds))))))

(defn- direct? [row]
  (not (str/blank? (str (get-in row [:data :url])))))

(defn- own-key [eng row]
  (some->> (get-in row [:data :own_key]) str not-empty (secrets/value-of eng) :value peers/private-key))

;; ── the mounting engine ────────────────────────────────────────────────

(defonce ^:private waiting
  ;; peer id → how many forwards wait on it now (R-2.9)
  (atom {}))

(defn- take-place! [id]
  (let [k (str id)
        most (long *max-waiting*)
        [before _] (swap-vals! waiting
                               (fn [m]
                                 (if (< (long (get m k 0)) most)
                                   (update m k (fnil inc 0))
                                   m)))]
    (< (long (get before k 0)) most)))

(defn- leave-place! [id]
  (swap! waiting update (str id) (fnil dec 1))
  nil)

(defn call-of
  "`request` as the call of R-2.4, without its id: the headers that may
  cross, the body as a string or nil."
  [{:keys [method path query headers body caller]}]
  (cond-> {:type "request"
           :method (str/upper-case (name method))
           :path (str path)
           :query (some-> query str not-empty)
           :headers (headers-to-serving headers)
           :body (text-of body)}
    caller (assoc :caller caller)))

(defn- landed
  "The answer of R-2.5, read: the headers that may cross back."
  [answer]
  (if (and (map? answer) (integer? (:status answer)))
    {:status (long (:status answer))
     :headers (headers-back (:headers answer))
     :body (text-of (:body answer))}
    (problem :peer-bad-answer 502 "The peer's answer does not read"
             {:detail "The other engine's answer is not {status, headers, body}."})))

(defn- json-of [s]
  (try (wire/read-json (str s)) (catch Exception _ nil)))

(defn- direct!
  "The call, signed, to the other engine's /forward (R-2.12)."
  [eng row call]
  (let [d (:data row)
        k (own-key eng row)]
    (if-not (and k (:remote_id d))
      (away row)
      (let [f (future (peers/send! (str (:url d)) :post
                                   (str "/api/-/peers/" (:remote_id d) "/forward")
                                   k (wire/write-json call)))
            resp (deref f *answer-ms* ::late)]
        (cond
          (= ::late resp) (do (future-cancel f) (timed-out row))
          (zero? (long (or (:status resp) 0))) (away row)
          (peers/ok? resp) (do (peers/seen! eng (:id row) (now-of eng))
                               (landed (json-of (:body resp))))
          ;; the serving engine refused the request itself: its 401 or
          ;; its 422, as it said it
          :else {:status (:status resp)
                 :headers (headers-back (:headers resp))
                 :body (text-of (:body resp))})))))

(defn- poll!
  "The call on the peer's queue, for the serving engine's long poll
  (R-2.4); its first answer, or the timeout, saying whether a poll was
  handed the call (R-2.14)."
  [eng row call]
  (let [{cid :id answer :answer} (relay-calls/offer! (:id row) call)
        _ (counts/count! eng (:id row) :calls_offered 1)
        got (deref answer *answer-ms* ::late)]
    (if (= ::late got)
      (let [handed (relay-calls/handed? cid)]
        (relay-calls/forget! cid)
        (assoc (timed-out row) ::handed handed))
      (landed got))))

(defonce ^:private unanswered
  ;; peer id → {:n how many calls forwarded through the long poll timed
  ;; out in a row, :since when the first of them was sent, :handed how
  ;; many of them a poll was handed} (R-2.14)
  (atom {}))

(defn- heard!
  "R-2.14: count `answer`, of a call sent at `at` to peer `id` (`row` as
  the forward read it) through the long poll. The third timeout in a
  row tells the row; an answer ends the run and clears what it told."
  [eng id row at answer]
  (let [k (str id)]
    (if (::timed-out answer)
      (let [{:keys [n since handed]} (get (swap! unanswered update k
                                                 (fn [{:keys [n since handed]}]
                                                   {:n (inc (long (or n 0))) :since (or since at)
                                                    :handed (cond-> (long (or handed 0))
                                                              (::handed answer) inc)}))
                                          k)]
        (when (>= (long n) (long peers/unanswered-calls))
          (peers/unanswered! eng id since n handed)))
      (do (swap! unanswered dissoc k)
          (when (peers/unanswering-told? (:data row))
            (peers/answered! eng id))))))

(defn- write?
  "Is `call` a write that may land twice: not a read, and not a dry run?"
  [call]
  (and (not (#{"GET" "HEAD" "OPTIONS"} (:method call)))
       (not (re-find #"(?:^|&)dry_run=(?:1|true)(?:&|$)" (str (:query call))))))

(defn- caller-value [call k]
  (let [c (:caller call)]
    (when (map? c) (or (get c k) (get c (name k))))))

(defn- attempt-of
  "The attempt `call` to peer `id` is, as peer-attempts finds it again."
  [id call]
  {:principal (caller-value call :principal)
   :peer (str id)
   :method (:method call)
   :path (:path call)
   :body (:body call)})

(defn forward!
  "Forward `request` — {:method :path :query :headers :body :caller}, the
  path the serving engine's own — to peer `id`, and give its answer:
  {:status :headers :body}, the body a string or nil. Direct when the
  row has the other engine's url, through the long poll when it does not
  (R-2.13); the two answer alike.

  IT JUDGES THE LINK, AND ONLY THE LINK: that the row is live, the size
  of the body (413 over 1 MiB), whether the other engine is away (503
  `peer-away`), how many calls wait (503 `peer-busy`), the 30 seconds
  (504 `peer-timeout`), and which headers cross. It does NOT judge the
  caller — who may forward, or what they may read or do there: the
  mount and the local grant judge that before this is called, and the
  serving engine judges the call under its own law, as peer:<id> with
  the serve grant. Every answer it gives is a value; it throws nothing.

  A WRITE carries an `Idempotency-Key`, written to `peer_attempt` before
  it is sent (R-9.6): the caller's own, or the one the same call had in
  the last 24 hours, or a new one. A write whose answer did not come in
  the 30 seconds answers 504 `peer-timeout` with `ambiguous: true` and
  that key; one whose answer came forgets it."
  [eng id request]
  (let [row (peers/peer-row eng id)
        st (some-> (:state row) name)
        call (call-of request)
        size (size-of (:body call))]
    (cond
      (nil? row) (answer-of (p/not-found :peer (str id)))

      (not (peers/linked? row))
      (problem :peer-not-live 409 "The peer is not live"
               {:detail (str "Peer " (peer-name row) " is " st ", so no call is forwarded to it.")
                :peer (peer-name row)})

      (> size (long max-request-bytes))
      (problem :peer-request-too-large 413 "The request is too large"
               {:detail "A request forwarded to a peer carries at most 1 MiB of body."
                :size size :limit max-request-bytes})

      (and (not (direct? row)) (away? row (now-of eng))) (away row)

      (not (take-place! id)) (busy row)

      :else
      (try
        (let [attempt (when (write? call) (attempt-of id call))
              k (when attempt
                  (attempts/key-of! (:storage eng) attempt
                                    (get-in call [:headers "idempotency-key"]) (now-of eng)))
              sent (cond-> call k (assoc-in [:headers "idempotency-key"] k))
              at (now-of eng)
              answer (if (direct? row) (direct! eng row sent) (poll! eng row sent))
              ;; R-2.14: a peer that polls and answers no call says so
              _ (when-not (direct? row)
                  (try (heard! eng id row at answer) (catch Exception _ nil)))
              ;; R-14.19, rule 3: the other engine serves this one no more
              _ (when (= :refused (not-served answer))
                  (when-some [f @not-served-hook] (future (f eng id))))]
          (cond
            (not (::timed-out answer)) (do (when attempt (attempts/forget! (:storage eng) attempt))
                                           answer)
            k (ambiguous row k)
            :else (dissoc answer ::timed-out ::handed)))
        (finally (leave-place! id))))))

;; ── powers (R-7.3, R-7.4) ──────────────────────────────────────────────

(defn- tool-entry
  "The entry publication `pub` lists `tool` under, in its powers' links
  or actions, or nil."
  [pub tool]
  (some (fn [sect]
          (some (fn [[k e]]
                  (when (and (map? e) (= tool (if (keyword? k) (name k) (str k)))) e))
                (get-in pub [:powers sect])))
        [:links :actions]))

(defn- tokens-of
  "Each power token entry `e` names, under `{pn}~`, as a grant names it."
  [pn e]
  (->> (list* (:capability e) (:token e) (map :capability (:powers e)))
       (keep #(some-> % str not-empty))
       (map #(str pn "~" %))))

(defn held
  "R-7.4: the peer `pn`'s answer as this engine gives it on. A held call
  is an answer, not a refusal: it keeps its shape, its `held_call` reads
  `{pn}~held_call:<id>`, and it gains `peer`. Any other answer is the
  peer's, verbatim."
  [pn answer]
  (if (and (map? answer) (true? (:held answer)))
    (cond-> (assoc answer :peer pn)
      (some? (:held_call answer)) (update :held_call #(str pn "~held_call:" %)))
    answer))

(defn- refused
  "The refusal `body` the peer `pn` answered with `status`, as this
  engine's problem, naming the peer."
  [pn status body]
  (let [body (if (map? body) body {})
        type (or (some-> (:type body) str (str/split #"/") last not-empty) "peer-refused")]
    (p/problem (keyword type) status (or (some-> (:title body) str not-empty) "Refused")
               (-> body (dissoc :type :status :title) (assoc :peer pn)))))

(defn power!
  "R-7.3: `waymark_power` on `tool`, `{peer}~{tool}`, for `principal`
  with `vis`, and `args` its arguments. This engine judges what is its
  own to judge: a standing peer publishes the tool, the owner rule
  admits the caller (R-10.6), and the grant holds a token whose
  published tools include it — a 404 or a 403 otherwise, and nothing is
  forwarded. It then forwards `POST /api/-/powers/{tool}` with
  `{arguments, why}` (`forward!`), and the peer judges the rest under
  its own law, as peer:<id>. Its answer comes back as the answer
  (`held`); its refusal as a refusal (`refused`)."
  [eng vis principal tool args]
  (let [tool (str tool)
        [pn bare] (owner/split tool)
        row (when (and pn (not (str/includes? bare "~")))
              (owner/peer-named (owner/finder eng) pn))
        e (some-> row owner/publication-of (tool-entry bare))
        tokens (when e (tokens-of pn e))]
    (when-not (and e (owner/admits? row (owner/caller-of eng principal vis)))
      (throw (p/problem :not-found 404 "Not found"
                        {:detail (str "No power tool " (pr-str tool) ".")})))
    (when-not (and vis (some #(grants/capability-entry vis %) tokens))
      (throw (p/problem :gate-not-granted 403 "Not granted"
                        {:detail (str "Invoking " tool " is the " (first tokens)
                                      " capability, and this request wears no live grant that names it.")
                         :remedies [(str "POST /api/approval_requests with scope "
                                         "[{\"kind\": \"" (first tokens) "\", \"actions\": []}]")]})))
    (let [args (if (map? args) args {})
          why (some-> (:why args) str str/trim not-empty)
          caller (into {}
                       (keep (fn [[k v]] (when-some [s (some-> v str str/trim not-empty)] [k s])))
                       {:principal (:id principal)
                        :seat (get-in vis [:seat :id])
                        :acts_for (:acts-for principal)
                        :why why})
          answer (forward! eng (str (:id row))
                           {:method :post
                            :path (str "/api/-/powers/" bare)
                            :headers {"content-type" "application/json"}
                            :body (wire/write-json (cond-> {:arguments args} why (assoc :why why)))
                            :caller caller})
          status (long (or (:status answer) 502))
          body (some-> (:body answer) json-of)]
      (if (<= 200 status 299)
        (held pn body)
        (throw (refused pn status body))))))

;; ── the serving engine ─────────────────────────────────────────────────

(defonce ^:private slots
  ;; peer id → the Semaphore of the calls this engine runs for it (R-2.7)
  (atom {}))

(defn- slots-of ^Semaphore [id]
  (let [k (str id)]
    (or (get @slots k)
        (get (swap! slots (fn [m] (if (contains? m k) m (assoc m k (Semaphore. (int running-at-once) true)))))
             k))))

(defn serve-visibility
  "What peer `row` may do here: its serve grant's visibility, or nil when
  it may do nothing — the row is not live, its serve part is off, or its
  serve grant is not active. With `pc`, the local caller a call names,
  the serve grant is narrowed by the narrowing that names that caller
  (R-14.32): its entries the serve grant covers, so it never widens
  (R-14.34), a `*` entry of the serve grant judged as the kinds it
  reads. With no narrowing, the serve grant applies whole. With no `pc`
  it also carries `narrowed`, a delay of [caller visibility] for each
  caller a narrowing names, as the narrowing writes it: the frames read
  it to name who must not hear them (R-14.5, R-14.32)."
  ([eng row]
   (some-> (serve-visibility eng row nil)
           (assoc :narrowed
                  (delay (into []
                               (comp (keep #(some-> (:caller %) str not-empty))
                                     (distinct)
                                     (map (fn [c] [c (serve-visibility eng row {:principal c})])))
                               (get-in row [:data :narrowings]))))))
  ([eng row pc]
   ;; R-1.18p: while a wider scope waits, the old grant still serves
   (when (and (peers/linked? row) (true? (get-in row [:data :serve])))
     (when-some [gid (some-> (get-in row [:data :serve_grant]) str not-empty)]
       (let [{:keys [standing grant]} (grants/grant-standing eng gid)
             who (op/principal peers/principal-prefix row)]
         (when (= :active standing)
           (if-some [n (when pc (peers/narrowing-for row pc))]
             (grants/visibility eng
                                (assoc-in grant [:data :scope]
                                          (op/scope-within (vec (:scope n))
                                                           [(grants/expand-every-kind
                                                             (grants/engine-rdefs eng)
                                                             (vec (get-in grant [:data :scope])))]))
                                who)
             (grants/visibility eng gid who))))))))

(defonce ^:private handlers
  ;; identity hash of an engine → [the engine, its ring handler]
  (atom {}))

(defn- handler-of
  "The engine's own ring handler, made once. Resolved at run time: the
  engine namespace reaches this one through its modules."
  [eng]
  (let [k (System/identityHashCode eng)
        [e h] (get @handlers k)]
    (if (identical? e eng)
      h
      (let [h ((requiring-resolve 'waymark10.server.engine/handler) eng)]
        (swap! handlers assoc k [eng h])
        h))))

(defn peer-caller
  "R-9.2: the local caller `call` names, as this engine's log keeps it
  beside peer:<id> — {peer principal seat acts_for sitting}, where `peer`
  is this engine's own name for the other engine, not a word the other
  engine sends. It is the other engine's word, not a proof. nil when the
  call names no one."
  [row call]
  (let [said (into {}
                   (keep (fn [k] (when-some [v (some-> (caller-value call k) str not-empty)] [k v])))
                   [:principal :seat :acts_for :sitting])]
    (when (seq said) (assoc said :peer (peer-name row)))))

(defn- run-locally
  "`call` through this engine's router, in memory, as peer:<id> with
  `vis` → the answer of R-2.5. The caller it names rides the principal
  to the log as `peer_caller` (R-9.2), and its `why` is the move's
  (R-9.4), as a local invoke's is (router/move-why)."
  [eng row vis call]
  (let [[uri q] (str/split (str (:path call)) #"\?" 2)
        query (or (some-> (:query call) str not-empty) q)
        pc (peer-caller row call)
        why (some-> (caller-value call :why) str str/trim not-empty)
        resp ((handler-of eng)
              (cond-> {:request-method (keyword (str/lower-case (str (:method call))))
                       :uri uri
                       :headers (headers-to-serving (:headers call))
                       :waymark10/peer-call {:principal (cond-> (op/principal peers/principal-prefix row)
                                                          pc (assoc :peer-caller pc))
                                             :visibility vis}}
                query (assoc :query-string query)
                why (assoc :waymark10/why why)
                (some? (:body call)) (assoc :body (text-of (:body call)))))]
    {:status (:status resp)
     :headers (headers-back (:headers resp))
     :body (text-of (:body resp))}))

(defn serve!
  "Run `call`, which peer `id` sent, through this engine's own router as
  peer:<id> with its serve grant (R-2.7) → the answer of R-2.5. A row
  that is not live, or wears no approved serve grant, gets a 403 and
  nothing runs. At most 8 calls of one peer run at the same time; the
  others wait here. A call runs on its own thread and gives its slot
  back when it returns, when it runs past `*answer-ms*`, or when the
  thread that waits on it is interrupted: a call stuck where an
  interrupt does not reach (a socket read with no limit) holds no slot
  for good. One past its limit is answered with a 502
  `peer-call-failed`. An answer body over 4 MiB is not sent: a 502
  `peer-answer-too-large` with its size is."
  [eng id call]
  (let [row (peers/peer-row eng id)
        vis (when row (serve-visibility eng row (peer-caller row call)))
        st (some-> (:state row) name)]
    (if-not vis
      (problem :peer-not-served 403 "This engine does not serve the peer"
               {:detail (cond
                          (nil? row) "No peer has this id."
                          (not (peers/linked? row)) (str "This peer is " st ", so this engine runs no call for it.")
                          :else "This peer has no approved serve grant, so this engine runs no call for it.")
                :peer (peer-name row)
                :standing st})
      (let [sem (slots-of id)
            _ (.acquire sem)
            freed (AtomicBoolean.)
            free! #(when (.compareAndSet freed false true) (.release sem))
            limit (long *answer-ms*)
            fut (future (try (run-locally eng row vis call) (finally (free!))))]
        (try
          (let [answer (deref fut limit ::late)]
            (if (= ::late answer)
              (problem :peer-call-failed 502 "The call failed here"
                       {:detail (str "The call failed on this engine: it ran past its limit of " limit " ms")})
              (let [size (size-of (:body answer))]
                (if (> size (long max-answer-bytes))
                  (problem :peer-answer-too-large 502 "The answer is too large"
                           {:detail "An answer sent to a peer carries at most 4 MiB of body."
                            :size size :limit max-answer-bytes})
                  answer))))
          (catch Exception e
            (let [^Throwable e (if (instance? ExecutionException e) (or (.getCause ^ExecutionException e) e) e)]
              (if (p/problem? e)
                (answer-of e)
                (problem :peer-call-failed 502 "The call failed here"
                         {:detail (str "The call failed on this engine: " (or (ex-message e) (str e)))}))))
          (finally
            (when-not (future-done? fut) (future-cancel fut))
            (free!)))))))
