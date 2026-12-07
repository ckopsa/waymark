(ns waymark10.server.routes.seats
  "What the house ANSWERS about a seat: the ledger route (spec-seat.md
  R-11.3, R-11.3a), the door a session's end reports its bill through
  (§ 12.1, R-12.17), and the little document `waymark_discover` shows
  a sitter under `doors.ask.seat` (R-7.4, R-12.3).

  THE SEVEN ANSWERS ARE ONE CALL. R-11.3 asks seven questions of a
  seat over a window — what did it cost, what did it do, where did it
  hit the law, what did it get wrong, what did each thing cost, which
  model did it, and which tool served the bytes — and R-11.3a says
  they must arrive together, because a person weighing a step down the
  ladder reads them together or not at all. Six of the seven are a
  read over the seat's closed sittings. The other, corrections, is the
  one question no row answers: nothing on a row records that a person
  undid an agent. It is a window over the transition log
  (`store/corrections-by-model`, LAG by (kind, resource_id)), and it
  is the one query this leg had to add.

  THE SEVENTH ANSWER IS A SUM OF MAPS (R-10.6a). Each closed sitting
  carries `served`: tool name → the calls and the bytes the MCP door
  answered. The ledger adds them tool by tool over the window and
  divides the total by the transitions, so a person can see which tool
  ate the bill before deciding which tool to make smaller. Bytes, not
  tokens — the engine does not run the model and will not estimate one.

  THE ANSWERS ARE DATA, NOT A VERDICT (R-11.4). The audit is the
  truth; these numbers point a person at the sittings to read and
  prove nothing on their own. Nothing here decides anything, and
  nothing in the engine reads this route.

  ── who may read it ────────────────────────────────────────────────

  A person, unscoped, reads any seat's ledger. A sitter reads its own
  seat's, and nobody else sees the address at all — the seat is
  named, so the refusal is the concealment 404 every other door
  serves, never a 403 that would say the row exists.

  ── the discover half ──────────────────────────────────────────────

  `seat-door` lives here rather than in `server/mcp` because it and
  the ledger read the same seat, the same rolling week of sittings
  and the same arithmetic; two copies of a budget window would be two
  answers to R-5.2's third wall, correct on the day they were written.
  The MCP namespace calls it; this namespace mounts the route.

  Recorded deviations (each a sentence):

  - THE BUDGET WINDOW IS READ, NEVER STORED, AND IT IS SAID ONCE.
    `spent` is the wall's own number (`grants/spent-this-week`, R-5.2
    step 3): one SUM over the seat's spend postings whose
    `effective_at` falls in the last seven days, at the moment
    somebody asks — no counter on the row, which would be one write
    per close and one more thing to be wrong (docs/spec-spend.md §5).
    When the wall lifts is read off the same postings
    (`grants/spend-postings`). The LEDGER's `window-conds` asks the
    sittings reader `grants/seat-window-conds` for closed alone: a
    ledger line is a finished bill, and a sitting still going has not
    made one.
  - `by_model` KEYS ON THE MODEL ROW, AND A CORRECTION KEYS ON A
    CLAIM. A sitting carries a `model` ref; a transition's actor
    carries the session's model CLAIM, an API identifier
    (invoke/actor-map, R-9.5). So a correction's model is resolved
    through the `model` collection by name, exactly as a sitting's
    birth resolves it, and a claim naming no row on this engine lands
    in the `null` bucket rather than inventing one.
  - THE WINDOW IS FILTERED IN SQL AND CAPPED IN CODE. `sitting-cap`
    bounds a single answer; a seat whose cadence and window would
    exceed it is answering about more sittings than a person is going
    to read, and the honest fix is a shorter `since`, not a longer
    page."
  (:require [clojure.string :as str]
            [waymark10.time :refer [instant-of]]
            [waymark10.server.cracks :as cracks]
            [waymark10.server.grants :as grants]
            [waymark10.server.in-flight :as in-flight]
            [waymark10.server.invoke :as inv]
            [waymark10.server.keys :as keys]
            [waymark10.server.listen :as listen]
            [waymark10.server.peering.fanout :as fanout]
            [waymark10.server.problems :as p]
            [waymark10.server.router :as router]
            [waymark10.server.routes.relays :as relay-routes]
            [waymark10.server.routes.runner-links :as runner-link-routes]
            [waymark10.server.transcripts :as transcripts]
            [waymark10.server.watches :as watches]
            [waymark10.server.schedules :as schedules]
            [waymark10.server.seats :as seats]
            [waymark10.server.seats.bill :as seat-bill]
            [waymark10.server.store :as store]
            [waymark10.server.webhooks :as webhooks]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.math RoundingMode)
           (java.time Instant)
           (java.time.temporal ChronoUnit)))

(set! *warn-on-reflection* true)

(def window-days
  "The rolling week R-5.2 spends against and R-11.3's default window.
  Seven, and the same seven in both places: a ledger whose default
  disagreed with the wall would report a spend the wall did not see."
  7)

(def sitting-cap
  "The most sittings one answer reads. A seat waking hourly fills a
  week with 168; this is room for a month of that and a floor under
  the arithmetic either way."
  5000)

;; ── reading the rows ────────────────────────────────────────────────

(defn- now-of ^Instant [eng] ((:now-fn eng)))

(defn- week-ago ^Instant [^Instant now]
  (.minus now (long window-days) ChronoUnit/DAYS))

(defn- raw-row
  "A stored row of a kind this engine may not serve at all, or nil."
  [eng kind id]
  (when (and id (contains? (inv/resources eng) kind))
    (store/with-tx (:storage eng)
      (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))))

(defn seat-row
  "The seat as STORED — the JSON document, not the decoded row.

  Deliberate, and the reason is the wire: `halt` carries an instant,
  and a decoded instant handed to `write-json` is a Java object the
  wire mapper has no writer for. The stored document is already
  exactly what an envelope would serve, decimals and all
  (`:encode/wire` is identity for a decimal, an ISO string for an
  instant), so the document IS the answer. The SITTINGS are decoded,
  because their `started_at` has to be compared and ordered, and ISO
  strings of differing precision do not sort."
  [eng seat-id]
  (raw-row eng :seat seat-id))

(defn seat-of
  "The seat this request is sitting in, or nil — read off the
  visibility, where `grants/visibility` already resolved it (R-5.2).

  `[:seat :id]` and not `((:row? vis) :seat id)`: at a wall the
  resolve empties the effective scope, and the sitter's own read of
  its seat row goes with it. The ledger is exactly what a walled
  sitter needs — it is how a firing says WHY it is stopping — so the
  door reads the seat the request cited, not the scope the wall left."
  [vis]
  (some-> (get-in vis [:seat :id]) str not-empty))

(defn- window-conds
  "The three conds that name a seat's counted sittings: closed, this
  seat's, started inside the window — the house's one window reader
  (`grants/seat-window-conds`) asked for closed alone (see the ns
  deviations)."
  [seat-id ^Instant since]
  (grants/seat-window-conds seat-id since ["closed"]))

(defn closed-sittings
  "The seat's closed sittings started at or after `since`, decoded,
  oldest first — the rows five of the six answers are summed over.
  DECODED, because `started_at` has to be compared and ordered and
  ISO strings of differing precision do not sort."
  [eng seat-id ^Instant since]
  (if-some [rdef (get (inv/resources eng) :sitting)]
    (let [st (:storage eng)]
      (mapv #(inv/decode-row rdef %)
            (store/with-tx st
              (fn [tx]
                (store/search-rows st tx :sitting
                                   (window-conds seat-id since)
                                   {:order-by :started_at
                                    :limit sitting-cap})))))
    []))

;; ── the arithmetic ──────────────────────────────────────────────────

(defn- sum-of [rows field]
  (reduce (fn [acc r] (+ acc (or (get-in r [:data field]) 0M))) 0M rows))

(defn- count-of [rows field]
  (reduce (fn [acc r] (+ acc (long (or (get-in r [:data field]) 0)))) 0 rows))

(defn per-transition
  "Cost divided by transitions — R-11.3's fifth question. Nil when
  there were no transitions: a seat that moved nothing has no price
  per thing moved, and zero would be a lie in the cheap direction."
  [^java.math.BigDecimal cost n]
  (when (pos? (long n))
    (.divide cost (bigdec n) (int seats/cost-scale) RoundingMode/HALF_UP)))

(defn served-of
  "R-11.3's seventh question: the bytes the MCP door served, by tool,
  added up over one bag of sittings. {tool → {:calls n :bytes b}}, and
  an empty map when no sitting in the window read anything.

  A sitting that never went through the MCP door carries no `served`
  at all, and it adds nothing here rather than adding a row of zeros."
  [rows]
  (reduce (fn [acc r]
            (reduce-kv (fn [a tool line]
                         (-> a
                             (update-in [tool :calls] (fnil + 0)
                                        (long (or (:calls line) 0)))
                             (update-in [tool :bytes] (fnil + 0)
                                        (long (or (:bytes line) 0)))))
                       acc
                       (or (get-in r [:data :served]) {})))
          {}
          rows))

(defn served-bytes
  "Every tool's bytes, added up — the numerator of
  `bytes-per-transition`."
  [served]
  (reduce (fn [n line] (+ (long n) (long (or (:bytes line) 0)))) 0 (vals served)))

(defn bytes-per-transition
  "Bytes served divided by transitions, rounded to a whole byte. The
  companion of `per-transition`, and nil under the same rule: a seat
  that moved nothing has no bytes per thing moved, and zero would be a
  lie in the cheap direction."
  [bytes n]
  (when (pos? (long n))
    (let [^java.math.BigDecimal total (bigdec (long bytes))]
      (.longValueExact (.divide total (bigdec (long n))
                                (int 0) RoundingMode/HALF_UP)))))

(defn budget-of
  "R-5.2's third wall, read rather than stored: what this seat has
  spent in the rolling week, what it may spend, and when the wall
  lifts.

  `spent` is the resolve's own wall (`grants/spent-this-week`): the
  seat's spend postings whose `effective_at` falls in the window
  (docs/spec-spend.md §5), so discover cannot report a figure the wall
  disagrees with. `resumes_at` is when the OLDEST counted posting
  falls out of the window, the first moment the sum can drop, and it
  is nil unless the seat is actually at its limit: a seat with fuel
  left is not waiting for anything."
  [eng seat ^Instant now]
  (let [spent (grants/spent-this-week eng (:id seat) now)
        limit (or (get-in seat [:data :budget_usd_per_week]) 0M)
        at-wall? (not (neg? (compare spent limit)))
        oldest (when at-wall?
                 (:effective_at (first (grants/spend-postings eng (:id seat) now))))]
    {:spent spent
     :limit limit
     :resumes_at (when oldest
                   (.plusSeconds ^Instant oldest (long grants/budget-window-seconds)))}))

(defn lifts-at
  "When the week's fuel wall lifts on its own: the moment enough of the
  counted postings have rolled out of the window that what is left is
  under the limit. `budget-of`'s `resumes_at` is the first moment the
  sum CAN drop; this is the moment it drops far enough, which is what a
  halted sit tells its session. The rows are the wall's own
  (`grants/spend-postings`), oldest effective first. nil when the seat
  has fuel left, and nil when no roll frees enough — a budget of zero,
  which only a person's restate lifts."
  [eng seat ^Instant now]
  (let [limit (or (get-in seat [:data :budget_usd_per_week]) 0M)
        ps (grants/spend-postings eng (:id seat) now)
        spent (reduce + 0M (map :amount ps))]
    (when-not (neg? (compare spent limit))
      (loop [left spent
             [p & more] ps]
        (when p
          (let [left (- left (:amount p))]
            (if (neg? (compare left limit))
              (.plusSeconds ^Instant (:effective_at p) (long grants/budget-window-seconds))
              (recur left more))))))))

;; ── corrections ─────────────────────────────────────────────────────

(defn- model-id-of-claim
  "A session's model claim (an API identifier) → the `model` row that
  prices it, or nil. The sitting's own birth resolves it exactly this
  way (`seats/resolve-model`), so a correction and a sitting agree
  about which rung of the ladder they belong to."
  [eng claim]
  (when-some [claim (some-> claim str not-empty)]
    (when (contains? (inv/resources eng) :model)
      (let [st (:storage eng)]
        (some-> (first (store/with-tx st
                         (fn [tx]
                           (store/query-rows st tx :model {:name claim}
                                             {:limit 1}))))
                :id str)))))

(defn corrections-of
  "R-11.3's fourth question, by model row: {model-id-or-nil → count}.
  A correction is a person's transition on a row whose immediately
  previous transition was written by one of the members that sat this
  seat in the window — the store's LAG walk — attributed to the model
  that written transition declared."
  [eng rows ^Instant since]
  (let [members (into #{} (keep #(some-> (get-in % [:data :member]) str)) rows)
        ;; the framework's own kinds are never corrections: a person's
        ;; approve after a sitter's ask, or a close after a sitter's
        ;; sitting create, is bookkeeping, not a reversal of a verdict
        excluded (into [] (keep (fn [[k rdef]] (when (= :system (:nav rdef)) (name k))))
                       (inv/resources eng))
        st (:storage eng)]
    (if (empty? members)
      {}
      ;; the walk finishes before the claims are resolved: each
      ;; resolution is its own short read, and nesting one inside the
      ;; window function's transaction would hold a connection for the
      ;; length of the whole answer
      (let [found (store/with-tx st
                    (fn [tx]
                      (store/corrections-by-model st tx (vec members) since excluded)))]
        (reduce (fn [acc {:keys [model n]}]
                  (update acc (model-id-of-claim eng model) (fnil + 0) (long n)))
                {}
                found)))))

;; ── the ledger document ─────────────────────────────────────────────

(defn ledger-path
  "The address R-11.3a pins, and the one `doors.ask.seat` names."
  [seat-id]
  (str "/api/seats/" seat-id "/ledger"))

(defn- answers
  "The six summed answers over one bag of sittings plus its share of
  the corrections. `served` is a map rather than a number, because the
  question it answers is WHICH tool, and `bytes_per_transition` is the
  one number that ranks two windows against each other."
  [rows corrections]
  (let [cost (sum-of rows :cost_usd)
        n (count-of rows :transitions)
        served (served-of rows)]
    {:cost_usd cost
     :transitions n
     :refusals (count-of rows :refusals)
     :corrections (long corrections)
     :cost_per_transition (per-transition cost n)
     :served served
     :bytes_per_transition (bytes-per-transition (served-bytes served) n)}))

(defn ledger
  "The seven answers for one seat over one window (R-11.3, R-11.3a).
  `by_model` carries the same per model, over the union of the
  models that sat and the models that were corrected — a model that
  sat and was never corrected still has a row, and so does one that
  was corrected after its last sitting fell out of the window."
  [eng seat ^Instant since ^Instant until]
  (let [rows (closed-sittings eng (:id seat) since)
        corrections (corrections-of eng rows since)
        by-model (group-by #(some-> (get-in % [:data :model]) str) rows)
        models (sort-by str (distinct (concat (keys by-model) (keys corrections))))]
    (merge {:waymark "10"
            :kind "seat_ledger"
            :seat (str (:id seat))
            :self (str (ledger-path (:id seat)) "?since=" since)
            :window {:since (str since) :until (str until)}}
           (answers rows (reduce + 0 (vals corrections)))
           {:by_model (mapv (fn [m]
                              (assoc (answers (get by-model m []) (get corrections m 0))
                                     :model m))
                            models)})))

;; ── the route ───────────────────────────────────────────────────────

(defn- since-of
  "`?since=<instant>`, defaulting to a week back. An unreadable value
  is refused rather than quietly rounded to the default — a person
  reading a ledger must know which window they are reading."
  ^Instant [req ^Instant now]
  (if-some [raw (some-> (get (router/query-params req) "since")
                        str/trim not-empty)]
    (try (Instant/parse raw)
         (catch Exception _
           (throw (p/problem :invalid-params 422 "Invalid parameters"
                             {:detail (str "since must be an RFC 3339 instant, "
                                           "such as " (str (week-ago now))
                                           "; got " (pr-str raw) ".")}))))
    (week-ago now)))

(defn- may-read?
  "A person (unscoped) reads any seat's ledger; a sitter reads the
  seat its presented grant cites. Anybody else is told the address
  does not exist, which is what every other concealed door says."
  [req seat-id]
  ;; kept, not a scope entry (S9, R-22.5): it admits one row, the seat's own, and a scope names kinds and doors, not rows
  (if-some [vis (router/visibility-of req)]
    (= (str seat-id) (seat-of vis))
    true))

(defn- ledger-doc [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [seat (seat-row eng id)]
      (when-not (and seat (may-read? req id))
        (throw (p/not-found :seat id)))
      (let [now (now-of eng)]
        (router/json-response 200 (ledger eng seat (since-of req now) now))))))

;; ── the session-end door (spec-seat.md § 12.1, R-12.17) ─────────────
;;
;; A keyed sitter session opens a sitting when it sits (R-12.15) and
;; the router counts against it — and until this door existed nothing
;; ever closed it. The boot sweep abandoned it two cadences later and
;; its cost went unrecorded, which is the one thing a seat is for.
;;
;; What ends a run is the HARNESS, not the engine: the session stops,
;; its hook sums the transcript's usage and posts it here. So the door
;; is shaped for a hook and nothing else — one POST, one credential,
;; five counts, no bearer, no etag, no idempotency key.

(def ^:private close-path
  "The address the hook posts to — the engine's own `/api/-/…` shape
  (/api/-/mcp, /api/-/feed), one segment longer. The literal \"-\"
  second segment is what keeps it out of the plural grammar
  altogether, and the static bucket is where the engine's doors about
  itself are mounted."
  "/api/-/sittings/close")

(def ^:private tally-path
  "The close's sibling (R-12.25), one word over. An interactive
  session raises a Stop event every turn, so its hook posts HERE on
  each one and posts the close once, at the end — same credential,
  same body, same pairing rule."
  "/api/-/sittings/tally")

(def ^:private usage-path
  "The close's other sibling (docs/spec-spend.md §3): the door a
  hook that holds only its transcript key reports each turn through.
  Unlike the tally it is open to the anonymous, beside the close, and
  it reaches `report_usage` rather than `tally`."
  "/api/-/sittings/usage")

(def ^:private seat-key-header
  "MCP's Mcp-Session-Id precedent: ring lowercases what a client
  sends, so the READ is this and the contract's spelling is
  `Waymark-Seat-Key`.

  NOT an Authorization bearer, deliberately: the identity layer would
  try to parse one as a token and refuse the request before this
  handler saw it. The key is not an identity — it is the seat's, and
  the request's resolved principal is ignored."
  "waymark-seat-key")

(def ^:private transcript-key-header
  "`Waymark-Transcript-Key`, read lowercased as ring hands it over. A
  header and not a bearer, for `seat-key-header`'s reason. The
  transcript door reads it, and so do the close and the tally when no
  seat key is presented: the key names one transcript, the transcript
  names its sitting, and a fired run's hook holds nothing else."
  "waymark-transcript-key")

(def ^:private no-seat
  "UNIFORM, and `sit-no-seat`'s sentence verbatim (server/mcp): a key
  that matches nothing, a key the seat has since revoked, a key that
  is not a key at all and a seat that has been parked all answer this
  one sentence, and a missing header answers it too. Saying which
  would turn the door into an oracle over the house's offices."
  "No seat answers this key.")

(def ^:private count-fields
  "The five R-10.5 numbers a report carries. The engine never
  estimates a token: every one of these is required, and a report that
  omits one is a report the door cannot cost."
  [:input_tokens :output_tokens :cache_read_tokens :cache_write_tokens :turns])

(defn- invalid!
  "The 422 `since-of` serves, one field over — a hook reading its own
  refusal has to know WHICH number it got wrong."
  [field detail]
  (throw (p/problem :invalid-params 422 "Invalid parameters"
                    {:detail (str (name field) " " detail)})))

(defn- report-of
  "The posted body, judged before a row is read.

  The counts are judged HERE as well as by the close's own input
  schema, and the order is the reason: a malformed report must answer
  422 whether or not the seat happens to have an open sitting, and the
  409 below is decided by a read. The declaration remains the
  authority — it refuses the same values at the invoke — and this is
  the same law said early enough to be said first.

  Broken JSON is 422 here rather than `read-body`'s 400 for the same
  reason the counts are: to a hook there is one kind of mistake at
  this door, its own body, and one status for it."
  [req]
  (let [body (try (router/read-body req)
                  (catch Exception _
                    (invalid! :body "must be JSON; it did not parse.")))]
    (when-not (map? body)
      (invalid! :body (str "must be a JSON object carrying "
                           (str/join ", " (map name count-fields)) ".")))
    (doseq [f count-fields]
      (let [v (get body f)]
        (when (nil? v)
          (invalid! f "is required: the harness's exact count, a whole number."))
        (when-not (and (int? v) (not (neg? v)))
          (invalid! f (str "must be a whole number of zero or more; got "
                           (pr-str v) ".")))))
    (doseq [[f limit] [[:note 240] [:harness_session 128]]]
      (when-some [v (get body f)]
        (when-not (and (string? v) (<= (count v) limit))
          (invalid! f (str "must be a string of at most " limit
                           " characters.")))))
    ;; closed, like the action's own input: a misspelled count is a
    ;; count nobody reported, and a report that swallowed it would
    ;; cost a wake at zero and say nothing
    (when-some [extra (seq (sort (map name (keys (apply dissoc body
                                                        :note :harness_session
                                                        count-fields)))))]
      (invalid! (first extra)
                (str "is not a field of this report, which carries "
                     (str/join ", " (map name count-fields))
                     ", and optionally note and harness_session.")))
    body))

(defn- seat-of-key
  "The active seat whose sitter key this request presents, or the one
  sentence. `seats/seat-by-key` compares in constant time, so a caller
  cannot walk the key off the clock; a request with no header never
  reaches storage at all, and answers the same way."
  [eng req]
  (or (seats/seat-by-key eng (get-in req [:headers seat-key-header]))
      (throw (p/problem :not-found 404 "Not found" {:detail no-seat}))))

(defn- sitter-of
  "The principal the close is written as: the seat's sitter, exactly
  as `mcp/sit` builds it (`seats/sitter-id` + `sitter-display`).

  THE HOOK ACTS FOR THE SITTER, so the log reads the sitter. The bill
  is the office's, the transitions it froze were the office's, and a
  ledger whose closes were written by a system actor would name the
  engine as the one thing in the seat's history that was not the seat.
  Nothing refuses it: `close` declares no guards, and the kind's
  `:own-surface {:by :member}` is a projection rule rather than a
  gate — this call is `inv/invoke!` with a principal and no presented
  leash, the `seat-halt!` posture."
  [seat]
  (t/principal {:id (seats/sitter-id seat)
                :type :agent
                :display (seats/sitter-display seat)}))

(defn- hook-hand
  "The sitter, wearing `seat-bill/hook-role` — so the close handler writes
  `closed_by` \"hook\" and not \"door\". Only the close route wears it."
  [seat]
  (update (sitter-of seat) :roles conj seat-bill/hook-role))

(defn- close-doc
  "What the hook reads back: the row it closed, the counts as
  recorded, and the two numbers the engine counted and has now frozen
  (R-10.6). `cost_usd` is the close's own arithmetic over the model's
  prices at that moment (R-10.4) — the hook reports tokens and learns
  what they cost.

  `last_refusal` rides beside the count when the sitting was refused
  at least once: the problem type, the guard that refused when one
  did, and the moment. The count says how many; this says WHICH law
  the newest one was, so the close can tell whether the last invoke or
  bench write was refused. A sitting nothing refused carries no such
  key, so absence and silence read the same."
  [seat row]
  (let [d (:data row)]
    (cond-> {:waymark "10"
             :kind "sitting_close"
             :sitting (str (:id row))
             :seat (str (:id seat))
             :state (name (:state row))
             :closed_by (:closed_by d)
             :cost_usd (:cost_usd d)
             :input_tokens (:input_tokens d)
             :output_tokens (:output_tokens d)
             :cache_read_tokens (:cache_read_tokens d)
             :cache_write_tokens (:cache_write_tokens d)
             :turns (:turns d)
             :transitions (:transitions d)
             :refusals (:refusals d)}
      (:last_refusal d) (assoc :last_refusal (:last_refusal d))
      (seq (:refusal_log d)) (assoc :refusal_log (:refusal_log d)))))

(defn- tally-doc
  "What the Stop hook reads back: the row it tallied, the counts as
  recorded, the running cost at this moment (R-12.27) and the stamp
  the sweep measures idleness from. `state` is there and says `open`,
  because the one thing a hook must be able to tell from this answer
  is that the sitting is still going. `last_refusal` rides beside the
  count the same way the close's does — which law the newest refusal
  was, absent when there was none."
  [seat row]
  (let [d (:data row)]
    (cond-> {:waymark "10"
             :kind "sitting_tally"
             :sitting (str (:id row))
             :seat (str (:id seat))
             :state (name (:state row))
             :cost_usd (:cost_usd d)
             :input_tokens (:input_tokens d)
             :output_tokens (:output_tokens d)
             :cache_read_tokens (:cache_read_tokens d)
             :cache_write_tokens (:cache_write_tokens d)
             :turns (:turns d)
             :transitions (:transitions d)
             :refusals (:refusals d)
             :tallied_at (some-> (:tallied_at d) str)}
      (:last_refusal d) (assoc :last_refusal (:last_refusal d))
      (seq (:refusal_log d)) (assoc :refusal_log (:refusal_log d)))))

(defn- paired
  "The three refusals in the order of what they cost, and the row they
  land on: `[seat report sitting]`.

  The key first (a request that answers for no seat learns nothing
  else), the body next (a malformed report is wrong whatever the seat
  holds), the open sitting last, because finding it is a read. Both
  doors of § 12.1 ask exactly this and pair exactly this way
  (R-12.17), so it is asked once: a tally that found its sitting by a
  different rule than the close would tally one run and close
  another.

  `:ended true` lets the transcript key's sitting be one that has
  already ended, for `report_usage`'s `:allow-after-end`: a late hook
  still reports. A seat key still pairs with an open sitting only."
  [eng req & {:keys [ended]}]
  (let [no-open #(throw (p/problem
                         :no-open-sitting 409 "No open sitting"
                         {:detail (str "The seat `"
                                       (get-in % [:data :name])
                                       "` has no open sitting.")}))
        tkey (when-not (get-in req [:headers seat-key-header])
               (some-> (get-in req [:headers transcript-key-header])
                       str not-empty))]
    (if tkey
      ;; the transcript key: it names ONE sitting, so there is no
      ;; pairing rule to run. A key that answers no open transcript
      ;; (wrong, dropped at the seal, or none) is the same sentence
      ;; a key no seat answers is.
      (let [transcript (transcripts/transcript-by-key eng tkey)
            seat (or (some->> (get-in transcript [:data :seat]) (seat-row eng))
                     (throw (p/problem :not-found 404 "Not found"
                                       {:detail no-seat})))
            report (report-of req)
            sitting (raw-row eng :sitting (get-in transcript [:data :sitting]))]
        (when-not (or ended (= :open (:state sitting)))
          (no-open seat))
        [seat report sitting])
      (let [seat (seat-of-key eng req)
            report (report-of req)
            sitting (or (seats/open-sitting-for-seat eng (:id seat)
                                                     (:harness_session report))
                        (no-open seat))]
        [seat report sitting]))))

(defn- sitting-tally
  "POST /api/-/sittings/tally — what this sitting has spent so far
  (R-12.25, R-12.27).

  The close's twin in every way but the ending. A fired run raises one
  Stop event and its hook closes; an interactive session raises one
  per turn, and a hook that closed there would end the sitting after
  the person's first message. So it tallies: the same counts onto the
  same row, the sitting still open, and a running cost the week's wall
  can see.

  CUMULATIVE, so a replay is harmless — the hook sums the whole
  transcript every turn, and the newest numbers replace the last. The
  answer carries them back with the stamp, which is what the sweep
  reads when nobody ever posts the close."
  [eng]
  (fn [req]
    (let [[seat report sitting] (paired eng req)
          tallied (:row (inv/invoke! eng :sitting (str (:id sitting)) :tally
                                     report {:principal (sitter-of seat)}))]
      (router/json-response 200 (tally-doc seat tallied)))))

(defn- usage-doc
  "What the hook reads back from a usage report: the sitting, its
  state (an ended one stays ended), the session's line in
  `usage_by_session` as it now stands, and the sitting's cost."
  [seat row session]
  (let [d (:data row)
        by (:usage_by_session d)]
    {:waymark "10"
     :kind "sitting_usage"
     :sitting (str (:id row))
     :seat (str (:id seat))
     :state (name (:state row))
     :harness_session session
     :usage (or (get by session) (get by (keyword session)))
     :cost_usd (:cost_usd d)}))

(defn- sitting-usage
  "POST /api/-/sittings/usage — a session's cumulative counts, reported
  through `report_usage` (docs/spec-spend.md §3).

  The close's body and credential, plus the `harness_session` the
  report is the whole total of — required here, since the delta is
  that session's own. ANONYMOUS like the close, so a cloud hook that
  holds only its transcript key can report every turn. CUMULATIVE, so
  an unchanged report is no move and still answers 200. The
  transcript key's sitting may have ended: the action runs after the
  end, and leaves the sitting as it was."
  [eng]
  (fn [req]
    (let [[seat report sitting] (paired eng req :ended true)
          session (or (:harness_session report)
                      (invalid! :harness_session
                                "is required: the session these counts are the whole total of."))
          reported (:row (inv/invoke! eng :sitting (str (:id sitting)) :report_usage
                                      (select-keys report (conj count-fields :harness_session))
                                      {:principal (sitter-of seat)}))]
      (router/json-response 200 (usage-doc seat (or reported sitting) session)))))

(defn- sitting-close
  "POST /api/-/sittings/close — the end of a wake, reported (R-12.17).

  ANONYMOUS ON PURPOSE, and nothing in the chain has to bend for it: a
  request with no bearer resolves to `t/anonymous` (router's
  `dev-principal`), `members/gate!` passes an anonymous principal
  untouched because a system or unnamed actor is not a member, and
  `grants/unscoped-visibility` answers nil for anybody who is not an
  agent — so `router/visibility-of` is nil, none of the concealment
  checks bite, and the static bucket wraps no auth of its own around
  what it mounts. The key in the header is the whole credential, and
  it is the seat's rather than a person's, which is exactly what a
  hook running after its session has ended can still present.

  The order of the three refusals is the order of what they cost: the
  key first (a request that answers for no seat learns nothing else),
  the body next (a malformed report is wrong whatever the seat holds),
  the open sitting last, because finding it is a read. A second report
  after a close lands on that last one — 409, by design: the ending is
  written once and the hook that retries is told the bill is in.

  A WALLED SEAT STILL CLOSES. R-5.2's three walls scope a seat grant
  to nothing; this door presents no grant, so a seat that reached its
  budget mid-wake can still record what that wake cost — which is the
  number the wall was about."
  [eng]
  (fn [req]
    (let [[seat report sitting] (paired eng req)
          closed (:row (inv/invoke! eng :sitting (str (:id sitting)) :close
                                    report {:principal (hook-hand seat)}))]
      (router/json-response 200 (close-doc seat closed)))))

;; ── the transcript door (docs/spec-transcript.md § 5) ──────────────

(def ^:private transcript-path
  "The close's and the tally's sibling, one word over (R-5.1)."
  "/api/-/sittings/transcript")

(defn- transcript-body
  "The posted body, gunzipped when the hook says so (R-5.2), as JSON.
  Broken JSON is 422 here, `report-of`'s reason: to a hook there is
  one kind of mistake at this door, its own body."
  [req]
  (let [gzip? (some-> (get-in req [:headers "content-encoding"]) str/lower-case
                      (str/includes? "gzip"))
        b (:body req)
        text (try
               (cond
                 (nil? b) nil
                 (and gzip? (bytes? b))
                 (slurp (java.util.zip.GZIPInputStream.
                         (java.io.ByteArrayInputStream. ^bytes b)) :encoding "UTF-8")
                 (and gzip? (instance? java.io.InputStream b))
                 (slurp (java.util.zip.GZIPInputStream. ^java.io.InputStream b)
                        :encoding "UTF-8")
                 (string? b) b
                 :else (slurp b :encoding "UTF-8"))
               (catch Exception _
                 (invalid! :body "did not decompress; send gzip or plain JSON.")))]
    (try (router/read-body (assoc req :body text))
         (catch Exception _
           (invalid! :body "must be JSON; it did not parse.")))))

(defn- sitting-transcript
  "POST /api/-/sittings/transcript — lines of a sitting's transcript,
  appended (docs/spec-transcript.md R-5).

  ANONYMOUS ON PURPOSE, `sitting-close`'s reasoning verbatim: the key
  in the header is the whole credential, and it answers for one
  transcript and nothing else. The order of the refusals is the order
  of what they cost: the key, the body, then the row
  (`transcripts/upload!`)."
  [eng]
  (fn [req]
    (let [key (get-in req [:headers transcript-key-header])
          _ (when-not (transcripts/transcript-by-key eng key)
              (throw (p/problem :not-found 404 "Not found"
                                {:detail transcripts/no-transcript})))
          body (transcript-body req)]
      (router/json-response 200 (transcripts/upload! eng key body)))))

;; ── the inbox door (docs/spec-seat.md R-12.38) ──────────────────────

(def ^:private inbox-path
  "Where `seats/inbox-url` points: the transcript door's sibling."
  "/api/-/sittings/inbox")

(def ^:private inbox-key-header
  "`seats/inbox-key-header`, read lowercased as ring hands it over."
  (str/lower-case seats/inbox-key-header))

(def ^:private no-inbox
  "The one sentence every refused key is answered with: a wrong key, a
  key a later sit replaced and a key whose sitting ended look alike."
  "No open sitting answers this inbox key.")

(def ^:private inbox-wait-max
  "`seats/inbox-wait-max`: the longest `wait`, in seconds."
  seats/inbox-wait-max)

(def ^:private inbox-page
  "The log rows one read takes."
  200)

(def ^:private inbox-pages
  "The most pages one answer reads. A tail far behind the log catches
  up across answers, through `Waymark-Inbox-After`, and never holds
  one request for the whole log."
  25)

(def ^:private inbox-tick-ms
  "How often a waiting request reads the log again."
  250)

(def ^:private transcript-kinds
  "The kinds that hold a sitting's own words. The door never serves
  them: a session tailing its inbox must not be fed its transcript."
  #{"transcript" "transcript_entry"})

(defn- whole-param
  "A whole-number query parameter from `lo` to `hi` (nil `hi` for no
  top), nil when absent. Anything else is 422, `since-of`'s reason."
  [req param lo hi]
  (when-some [raw (some-> (get (router/query-params req) param) str str/trim not-empty)]
    (let [n (try (Long/parseLong raw) (catch NumberFormatException _ nil))]
      (when-not (and n (<= (long lo) (long n)) (or (nil? hi) (<= (long n) (long hi))))
        (invalid! param (str "must be a whole number "
                             (if hi (str "from " lo " to " hi) (str "of at least " lo))
                             "; got " (pr-str raw) ".")))
      n)))

(defn- log-after
  "One page of the log after event `after`, oldest first. The caller
  keeps `after` from one request to the next, so the page is a SETTLED
  read: it never passes an id still in flight. A read whose wait ran
  out answers no rows. The scan then keeps its cursor, and the next
  tick of a waiting request, or the caller's next request, asks again."
  [eng after]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx] (store/transitions st tx {:since after}
                                  {:limit inbox-page :settled true})))))

(def ^:private inbox-seed-tries
  "How many times a starting cursor asks for the settled log before the
  door answers that it is not ready."
  4)

(defn- log-newest
  "Where a tail that asks for `after=now` begins: the log's newest
  event, 0 when the log is empty. The caller keeps the answer as its
  cursor, so the read is SETTLED: seeded at the newest COMMITTED id
  alone, a lower id still in flight would commit behind the cursor and
  never be served. With a writer in flight it is the newest event
  under that writer. → nil when the log has no event under the writers
  in flight and they outlasted `inbox-seed-tries`: that is not an
  empty log, and never 0."
  [eng]
  (when-some [rows (store/settled-transitions (:storage eng) {}
                                              {:newest-first true :limit 1}
                                              inbox-seed-tries)]
    (if-some [newest (first rows)] (long (:id newest)) 0)))

(defn- sitting-start
  "Where a tail with no `after` begins: just before the sitting's first
  event, so it reads from the sitting's start. A sitting the log does
  not know begins at the log's newest event, never at its first; that
  is `log-newest`'s settled read, and its nil when the log did not
  settle."
  [eng sitting]
  (let [st (:storage eng)
        own (store/with-tx st
              (fn [tx]
                (first (store/transitions st tx {:kind :sitting
                                                 :resource-id (str (:id sitting))}
                                          {:limit 1}))))]
    (if own
      (dec (long (:id own)))
      (log-newest eng))))

(defn- inbox-unsettled!
  "503 for a tail whose starting cursor could not be read: the log did
  not settle, so the door names no cursor and the caller asks again."
  []
  (throw (p/problem :inbox-unsettled 503 "Inbox not ready"
                    {:detail (str "The log did not settle, so this tail has no "
                                  "place to begin yet. Ask again.")})))

(defn- event-row
  "The row a log row moved, AS IT STANDS NOW: one read by its
  `resource-id`, under `rdef`. nil when the row is gone."
  [eng rdef t]
  (let [st (:storage eng)]
    (store/with-tx st
      #(store/load-row st % (:kind rdef) (str (:resource-id t)) {}))))

(defn- narrowed-admits?
  "Does one of `entries`, a kind's scope entries narrowed by ids or a
  filter, admit the row the log row `t` moved? An `ids` entry names
  its `resource-id`; a `filter` entry is judged on the row as it
  stands now (`event-row`), as a grant judges a filter
  (`grants/row-matches?`). The row is read once, and only when an
  entry's filter needs it."
  [eng entries t]
  (let [id (str (:resource-id t))
        rdef (get (inv/resources eng) (keyword (name (:kind t))))
        row (delay (when rdef (event-row eng rdef t)))]
    (boolean
     (some (fn [e]
             (and (or (nil? (:ids e)) (some #(= id (str %)) (:ids e)))
                  (or (empty? (:filter e))
                      (and @row (grants/row-matches? @row [(:filter e)] rdef)))))
           entries))))

(defn- inbox-subscriptions
  "The active pull subscriptions on this seat's inbox (E-3.9, E-5.5):
  its `inbox.only` (stated, or the default of an interactive seat:
  `seats/inbox-of`), one for each kind, and the cues of each."
  [eng seat]
  (if (get (inv/resources eng) :subscription)
    (filterv #(seats/pull-of-seat? seat %)
             (store/with-tx (:storage eng)
               (fn [tx] (vec (store/query-rows (:storage eng) tx :subscription
                                               {:state :active} {:limit 500})))))
    []))

(defn- inbox-match
  "A predicate on a log row. One of the seat's pull subscriptions
  (`inbox-subscriptions`) names its kind and its action (an empty list
  is every action), the seat's scope reads the row, and it is neither
  a transcript nor this sitting's own row. A row two of them match is
  one row, listed once.

  A subscription's `filter` is judged on the row as it stands at the
  read, not as it was committed (E-3.9).

  IT KEEPS TO THE SEAT'S DOMAIN AND LEAVES OUT THE SEAT'S OWN MOVES,
  judged with the kind and the action by `listen/matches?`, as a
  subscription judges them: a row of a kind that keeps a domain's name
  passes when it answers to the seat's domain, a kind that keeps none
  passes, and a move whose actor is this seat (`seat:<seat id>`) is
  left out, whatever sitting made it. A chat (`chat-inbox-pull`) passes
  its chat map as `sitting`, and a move its delegate made is left out
  as well (ticket 94e32fb8): the chat acts as its delegate under the
  seat grant, not as `seat:<seat id>`. The pull of the held calls the
  seat filed itself (`seats/hears-own-calls?`) keeps them: its filter
  already says whose calls they are.

  THE SCOPE IS READ OFF THE SEAT, not off a visibility resolved for
  the sitting's grant: a seat's grant reads exactly its seat's scope
  (R-5.2), and the door holds no principal whose grant that is. A
  kind with an unnarrowed entry admits every event of the kind with
  no read. A kind whose entries are all narrowed by ids or a filter
  admits an event when its row matches one of them
  (`narrowed-admits?`): a filter is judged on the row as it stands
  now, so a row that has since left the filter, or been deleted,
  drops its event, as a filtered cue does (`cue-match`)."
  [eng seat sitting subs]
  (let [own (cond-> #{(str "seat:" (:id seat))}
              (:delegate sitting) (conj (str (:delegate sitting))))
        domains (some-> (webhooks/seat-domain-name eng seat) hash-set)
        hears (mapv #(merge (listen/from-subscription (:data %))
                            {:domains domains}
                            (when-not (seats/hears-own-calls? seat %)
                              {:skip_actors own}))
                    subs)
        scope (get-in seat [:data :scope])
        narrowed? (fn [e] (or (some? (:ids e)) (some? (:filter e))))
        readable (into #{}
                       (keep (fn [e]
                               (when-not (narrowed? e)
                                 (some-> (:kind e) name))))
                       scope)
        narrowed (group-by #(name (:kind %))
                           (filter #(and (:kind %) (narrowed? %)
                                         (not (contains? readable (name (:kind %)))))
                                   scope))
        sitting-id (str (:id sitting))]
    (fn [t]
      (let [k (name (:kind t))]
        (boolean
         (and (or (contains? readable k) (contains? narrowed k))
              (not (contains? transcript-kinds k))
              (not (and (= "sitting" k) (= sitting-id (str (:resource-id t)))))
              (some #(listen/matches? eng % t) hears)
              (or (contains? readable k)
                  (narrowed-admits? eng (get narrowed k) t))))))))

(defn- cue-match
  "A function of a log row: the seat's cue for it, or nil (R-12.38).
  The cue is the notes of every cue its pull subscriptions carry
  (E-3.11) that matches, in the cues' order, joined with ` · `: the
  cues of a kind ride that kind's subscription, so they keep the
  order the seat wrote them in. A cue with no note says
  `seats/cue-note`'s default sentence.

  A cue matches by its kind and its action (an empty list is every
  action) and, when it states a `filter`, by the row AS IT STANDS NOW:
  one read by `resource-id`, made only for an event whose kind and
  action a filtered cue names. The kind and the action are judged by
  `listen/matches?`; the filter is judged on that row as a grant judges
  a filter (`grants/row-matches?`), so a row that stores no domain is
  under no domain filter, whatever the kind's :absent-as says (E-5.1).
  A row that is gone matches no filter.

  A note with {data.field} holes reads the row too, and fills them
  from it (`seats/cue-note`, ticket 79b29c3e)."
  [eng subs]
  (let [cues (into [] (comp (mapcat #(get-in % [:data :receiver :cues])) (distinct)) subs)]
    (fn [t]
      (let [k (name (:kind t))
            a (name (:action t))
            named (filterv #(listen/matches?
                             eng (dissoc (listen/from-cue %) :filter) t nil)
                           cues)]
        (when (seq named)
          (let [rdef (get (inv/resources eng) (keyword k))
                row (when (and rdef (some #(or (seq (:filter %))
                                               (seats/cue-note-holes? %))
                                          named))
                      (event-row eng rdef t))
                notes (keep (fn [c]
                              (when (or (empty? (:filter c))
                                        (and row (grants/row-matches? row [(:filter c)] rdef)))
                                (seats/cue-note c a row)))
                            named)]
            (when (seq notes)
              (str/join " · " notes))))))))

(defn- inbox-line
  "One event as the door answers it (R-12.38). `actor` is the address
  of who made the move, and `actor_name` what a person calls them, as
  a subscription's delivery names them. `cue` is there when a cue of
  the seat's inbox matches the event (`cue-match`)."
  [eng cue-of t]
  (let [who (webhooks/actor-name eng t)
        cue (cue-of t)]
    (cond-> {:kind (name (:kind t))
             :id (str (:resource-id t))
             :action (name (:action t))
             :from (some-> (:from-state t) name)
             :to (some-> (:to-state t) name)
             :summary (:summary t)
             :actor (webhooks/actor-address t)
             :at (str (:at t))
             :event (:id t)}
      who (assoc :actor_name who)
      cue (assoc :cue cue))))

(defn- inbox-scan
  "The matching events after `cursor`, read a page at a time until the
  log ends, a page matched, or `inbox-pages` ran out. → [events, the
  last event read]."
  [eng match? cursor]
  (loop [cursor cursor pages 1]
    (let [rows (log-after eng cursor)
          hits (filterv match? rows)
          cursor (if-some [r (last rows)] (:id r) cursor)]
      (if (or (seq hits) (< (count rows) inbox-page) (>= pages inbox-pages))
        [hits cursor]
        (recur cursor (inc pages))))))

;; ── the inbox hint (ticket ca540029) ────────────────────────────────

(def inbox-hint-window-ms
  "How long a sitting's hint stands before its log is read again: a run
  of calls inside the window reads the log once, and an event that
  lands inside it is hinted on the first call after."
  5000)

(def ^:private hint-tail
  "How many of the newest new events a hint weighs for its `top`."
  20)

(def ^:private hint-text-max
  "The longest `summary` or `cue` a hint carries, so its size is fixed."
  200)

(def ^:private hint-sittings-max
  "How many readers' cursors this process keeps. Past it the stalest
  tenth of them are dropped (`hint-put!`), never the whole table, so
  the readers still in use keep their count (ticket 3698602a)."
  1000)

(defonce ^:private
  ^{:doc "Sitting id → {:seen the last log event read, :new the inbox
  events since the last pull, :from where that count began, :hinted
  the count last hinted, :top the event a hint names, :at when the log
  was read, :put when the entry was written}. This process's memory: a
  restart forgets it, and a sitting then begins again from the cursor
  it last pulled through, kept in the store (`sitting-cursor`)."}
  hint-cursors
  (atom {}))

(defn- hint-stale-first
  "`m`'s ids, the stalest first: by when the log was last read for it,
  else by when its entry was written."
  [m]
  (map key (sort-by (fn [[_ e]] (long (or (:at e) (:put e) 0))) m)))

(defn- hint-put! [id entry]
  (let [entry (assoc entry :put (System/currentTimeMillis))]
    (swap! hint-cursors
           (fn [m]
             (assoc (if (and (>= (count m) hint-sittings-max) (not (contains? m id)))
                      (apply dissoc m (take (max 1 (quot hint-sittings-max 10))
                                            (hint-stale-first m)))
                      m)
                    id entry)))))

(defn- hint-pulled-at!
  "The inbox held under `id` was pulled through `cursor`: what its hint
  counts begins there."
  [id cursor]
  (when (and id cursor)
    (hint-put! id {:seen (long cursor) :from (long cursor) :new 0 :hinted 0})))

(defn- sitting-cursor
  "The store cursor (`store/cursor-get`, `store/cursor-set!`) under which
  the event a sitting last pulled its inbox through is kept, as a chat's
  is (`chat-cursor`), so a restart or a full `hint-cursors` does not
  lose it (ticket 3698602a). One row per sitting that pulled; it is
  dropped when the sitting ends (seats.inbox `drop-sitting-cursor!`,
  which spells this same name)."
  [sitting-id]
  (str "sitting-inbox:" sitting-id))

(defn- sitting-pulled-cursor
  "The event the sitting `sitting-id` last pulled its inbox through, as
  the store keeps it, or nil when it never pulled."
  [eng sitting-id]
  (let [st (:storage eng)]
    (store/with-tx st #(store/cursor-get st % (sitting-cursor sitting-id)))))

(defn- hint-pulled!
  "The sitting pulled its inbox through `cursor`: what its hint counts
  begins there, in this process and in the store (`sitting-cursor`)."
  [eng sitting cursor]
  (when (and sitting cursor)
    (let [id (str (:id sitting))
          st (:storage eng)]
      (hint-pulled-at! id cursor)
      (store/with-tx st #(store/cursor-set! st % (sitting-cursor id) (long cursor))))))

(defn- hint-scan
  "Every matching event after `cursor`, to the log's end or
  `inbox-pages` pages. → [how many, the newest `hint-tail` of them, the
  last event read, whether the log's end was read]."
  [eng match? cursor]
  (loop [cursor cursor pages 1 n 0 tail []]
    (let [rows (log-after eng cursor)
          hits (filterv match? rows)
          n (+ n (count hits))
          tail (vec (take-last hint-tail (into tail hits)))
          cursor (if-some [r (last rows)] (:id r) cursor)
          end? (< (count rows) inbox-page)]
      (if (or end? (>= pages inbox-pages))
        [n tail cursor end?]
        (recur cursor (inc pages) n tail)))))

(defn- hint-clip [s]
  (when (some? s)
    (let [s (str s)]
      (if (> (count s) hint-text-max) (str (subs s 0 (dec hint-text-max)) "…") s))))

(defn- hint-top [t cue]
  (cond-> {:kind (name (:kind t))
           :id (str (:resource-id t))
           :summary (hint-clip (:summary t))}
    cue (assoc :cue (hint-clip cue))))

(defn- hint-due?
  "Has `inbox-hint-window-ms` passed since this inbox's log was read?"
  [prior now]
  (or (nil? (:at prior))
      (>= (- (long now) (long (:at prior))) (long inbox-hint-window-ms))))

(defn- hint-read
  "The hint of the inbox held under `id`, a sitting's id or a chat's
  (`chat-id`): `seat`'s inbox as `sitting` matches it (the chat map for a chat),
  counted from the last read, else from `(start)`. nil for a seat with
  no inbox, and when nothing is new."
  [eng id prior seat sitting start now]
  (let [subs (when seat (inbox-subscriptions eng seat))
        from (when (seq subs) (or (:seen prior) (start)))]
    (when from
      (let [[n tail seen end?] (hint-scan eng (inbox-match eng seat sitting subs) from)
            cue-of (cue-match eng subs)
            cued (some (fn [t] (when-some [c (cue-of t)] [t c])) (rseq tail))
            top (cond
                  cued (hint-top (first cued) (second cued))
                  (seq tail) (hint-top (peek tail) nil)
                  :else (:top prior))
            total (+ (long (or (:new prior) 0)) (long n))
            hinted (long (or (:hinted prior) 0))
            grown? (boolean (and top (> total hinted)))]
        (hint-put! id {:seen seen :new total :top top :at (long now)
                       ;; a count that was nothing begins at this read
                       :from (if (pos? (long (or (:new prior) 0))) (:from prior) from)
                       :hinted (if grown? total hinted)})
        (when grown?
          (cond-> {:new total :top top :pull inbox-path}
            (not end?) (assoc :at_least true)))))))

(defn inbox-hint
  "The hint a sitter's answers carry of what piled up in its seat's
  inbox since it last pulled it (ticket ca540029), or nil. It is
  {new, top, pull}: how many events the inbox names since the last
  pull, the newest of them a cue matches (else the newest) with its
  kind, id, summary and cue, and the door that pulls the rest. Never
  the list, so its size is fixed.

  `new` is the count from the last pull through what the hint has read.
  A read stops at `inbox-pages` pages, so when the last one did not
  reach the log's end the hint carries `at_least: true`: more may wait
  than `new` says. Each read adds to the count it kept, so between two
  pulls `new` only grows (ticket 869cb8bb).

  It answers only when `new` has grown past what this sitting was last
  hinted: nothing new is no hint. The inbox is the door's own
  (`inbox-match`, `cue-match`), so `only`, `held_call: own` and the
  cues hold here as there, and a pull of the door begins the count
  again (`hint-pulled!`). A sitting that is not open, a seat with no
  inbox, and a call inside `inbox-hint-window-ms` of the last read
  answer nil."
  ([eng sitting-id] (inbox-hint eng sitting-id (System/currentTimeMillis)))
  ([eng sitting-id now]
   (let [id (some-> sitting-id str not-empty)
         prior (when id (get @hint-cursors id))]
     (when (and id (hint-due? prior now))
       (let [sitting (raw-row eng :sitting id)
             seat (when (= "open" (some-> (:state sitting) name))
                    (some->> (get-in sitting [:data :seat]) (seat-row eng)))]
         (hint-read eng id prior seat sitting
                    #(or (sitting-pulled-cursor eng id) (sitting-start eng sitting)) now))))))

;; ── the inbox through the connector (ticket 2a2efae1) ───────────────

(def inbox-pull-max
  "The most events one `waymark_inbox` answer carries."
  50)

(def ^:private pull-pages-max
  "The most pages one `waymark_inbox` answer reads while it has found
  no event (ticket 869cb8bb): a pull far behind the log reads on past
  `inbox-pages` to its first event or the log's end, and stops here so
  one call never holds the whole log. 250 pages is 50,000 events."
  250)

(defn- pull-scan
  "Every matching event after `cursor`, to the log's end, or to
  `inbox-pages` pages once one matched, or to `pull-pages-max` pages
  while none did. → [events, the last event read, whether the log's end
  was read]."
  [eng match? cursor]
  (loop [cursor cursor pages 1 hits []]
    (let [rows (log-after eng cursor)
          hits (into hits (filter match?) rows)
          cursor (if-some [r (last rows)] (:id r) cursor)
          end? (< (count rows) inbox-page)]
      (if (or end? (>= pages (if (seq hits) inbox-pages pull-pages-max)))
        [hits cursor end?]
        (recur cursor (inc pages) hits)))))

(def ^:private pull-read-limit
  "What `read_limit` says: the pull found no event before its limit of
  work, and the log goes on."
  (str "This read reached its limit of work before an event of this inbox "
       "or the log's end. The next call goes on from `after`."))

(defn- pull-start
  "Where a pull with no `after` begins: where the hint's count began
  when it counted events, else the last event the hint or the last
  pull read. A reader this process holds no cursor for begins at
  `(fallback)`: for a sitting the event it last pulled through as the
  store keeps it (`sitting-cursor`), else the log's newest event, never
  the sitting's start (ticket 57de090d); for a chat, `chat-start`."
  [id fallback]
  (let [prior (get @hint-cursors id)]
    (or (if (pos? (long (or (:new prior) 0))) (:from prior) (:seen prior))
        (fallback))))

(defn- pull-read
  "One pull of `seat`'s inbox for the reader held under `id`, as
  `inbox-pull` answers it, matched as `sitting` matches it (the chat
  map for a chat)."
  [eng id seat sitting fallback after limit]
  (let [subs (inbox-subscriptions eng seat)
        cue-of (cue-match eng subs)
        limit (min (long (or limit inbox-pull-max)) (long inbox-pull-max))
        [hits read end?] (pull-scan eng (inbox-match eng seat sitting subs)
                                    (or after (pull-start id fallback)))
        shown (vec (take limit hits))
        left (- (count hits) (count shown))
        cursor (if (pos? left) (:id (peek shown)) read)
        more? (or (pos? left) (not end?))]
    (hint-pulled-at! id cursor)
    (cond-> {:events (mapv #(inbox-line eng cue-of %) shown)
             :after (long cursor)
             :more (boolean more?)}
      ;; the count is known only when the read reached the log's end
      (and end? (pos? left)) (assoc :remaining left)
      (and (not end?) (pos? left)) (assoc :remaining_at_least left)
      (and (not end?) (empty? hits)) (assoc :read_limit pull-read-limit))))

(defn inbox-pull
  "What `waymark_inbox` answers for an open sitting (ticket 2a2efae1),
  or nil when the sitting is not open or sits in no seat. The events
  the seat's inbox names, oldest first, as the inbox door's lines
  (`inbox-match`, `cue-match`, `inbox-line`): after `after`, or after
  the last pull (`pull-start`). At most `limit`, never past
  `inbox-pull-max`; `after` is the cursor the next call goes on from.
  `more` false means the read reached the log's end: no event waits.
  `remaining` is how many wait past this answer, there only when the
  read reached the end and so knows; `remaining_at_least` is a floor
  when it did not. A read that finds no event reads on to
  `pull-pages-max` pages; stopping there it carries `read_limit`, so
  `events: []` with `more: true` never stands alone (ticket 869cb8bb).
  It never waits, and the pull begins the hint's count again
  (`hint-pulled!`)."
  [eng sitting-id {:keys [after limit]}]
  (let [sitting (some->> sitting-id str not-empty (raw-row eng :sitting))
        seat (when (= "open" (some-> (:state sitting) name))
               (some->> (get-in sitting [:data :seat]) (seat-row eng)))]
    (when seat
      (let [id (str (:id sitting))
            out (pull-read eng id seat sitting
                           #(or (sitting-pulled-cursor eng id) (log-newest eng) (inbox-unsettled!))
                           after limit)]
        (hint-pulled! eng sitting (:after out))
        out))))

;; ── a chat's inbox: a seat grant and no sitting (ticket b17a1915) ────

(def chat-lookback-ms
  "How far back a chat's first read begins when no chat of its
  delegate under its grant has pulled before."
  (* 24 60 60 1000))

(defn- chat-cursor
  "The store cursor (`store/cursor-get`, `store/cursor-set!`, the table
  the webhook deliverer keeps its place in) under which the event a
  chat of `delegate` under `grant` last pulled through is kept, so a
  restart does not lose it (ticket 869cb8bb). One row per grant and
  delegate; the grant's rows are dropped when it is revoked or expires
  (seats.inbox `drop-grant-chat-cursors!`, ticket 0f2f9136)."
  [grant delegate]
  (str "chat-inbox:" grant " " delegate))

(defn- chat-id
  "Where a chat's cursor lives in `hint-cursors`: one per connector
  session, so two chats of one person each see an event."
  [session-id]
  (str "chat:" session-id))

(defn- at-ms [x]
  (cond (inst? x) (inst-ms x)
        (instance? java.time.temporal.TemporalAccessor x)
        (try (.toEpochMilli (java.time.Instant/from x)) (catch Exception _ nil))))

(defn- log-since
  "The cursor just before the log's first event at or after `since-ms`,
  found by halving over the event ids: the log's newest event when none
  is that recent, nil when the log did not settle."
  [eng since-ms]
  (when-some [newest (log-newest eng)]
    (let [st (:storage eng)
          at-after (fn [c]
                     (some-> (store/with-tx st
                               (fn [tx] (first (store/transitions st tx {:since c} {:limit 1}))))
                             :at at-ms))]
      (loop [lo 0 hi (long newest)]
        (if (>= lo hi)
          lo
          (let [mid (quot (+ lo hi) 2)
                at (at-after mid)]
            (if (or (nil? at) (>= (long at) (long since-ms)))
              (recur lo mid)
              (recur (inc mid) hi))))))))

(defn- chat-start
  "Where a chat's first read begins: where the last chat of the same
  delegate under the same grant pulled through, else `chat-lookback-ms`
  back on the engine's clock."
  [eng {:keys [grant delegate]}]
  (or (let [st (:storage eng)]
        (store/with-tx st #(store/cursor-get st % (chat-cursor grant delegate))))
      (let [now (or (some-> (:now-fn eng) (#(%)) at-ms) (System/currentTimeMillis))]
        (log-since eng (- (long now) (long chat-lookback-ms))))
      (inbox-unsettled!)))

(defn chat-inbox-hint
  "`inbox-hint` for a chat (ticket b17a1915): a connector session bound
  to no sitting, with none open under its grant, whose grant cites a
  seat. `chat` is {:seat-id :session :grant :delegate}. The engine opens
  no sitting for it: a chat has no end, and a sitting's budget, judge
  and health checks are a run's."
  ([eng chat] (chat-inbox-hint eng chat (System/currentTimeMillis)))
  ([eng {:keys [seat-id session] :as chat} now]
   (let [id (chat-id session)
         prior (get @hint-cursors id)]
     (when (hint-due? prior now)
       (when-some [seat (some->> seat-id str not-empty (seat-row eng))]
         (hint-read eng id prior seat chat #(chat-start eng chat) now))))))

(defn chat-inbox-pull
  "`inbox-pull` for a chat (`chat-inbox-hint`): the seat's inbox after
  `after`, or after this session's last read, or from `chat-start`. The
  cursor it read through is kept for its delegate and grant, so the
  delegate's next new chat begins there."
  [eng {:keys [seat-id session grant delegate] :as chat} {:keys [after limit]}]
  (when-some [seat (some->> seat-id str not-empty (seat-row eng))]
    (let [out (pull-read eng (chat-id session) seat chat #(chat-start eng chat) after limit)
          st (:storage eng)]
      (store/with-tx st #(store/cursor-set! st % (chat-cursor grant delegate) (:after out)))
      out)))

(defn- sitting-inbox
  "GET /api/-/sittings/inbox — the events a seat's inbox names, after
  `after` or from the sitting's start, as newline-delimited JSON
  (docs/spec-seat.md R-12.38). `after=now` answers no event and names
  the log's newest one, so a tail of a long-open sitting can begin at
  the present. A starting cursor the door has to find in a log that
  does not settle is 503, never a cursor of 0.

  ANONYMOUS ON PURPOSE, the transcript door's reasoning: the key in the
  header is the whole credential, it answers for one open sitting, and
  it reads only what that sitting's grant reads. `wait` holds the
  request until an event lands or the seconds run out, reading the log
  again each quarter second: a handful of open sittings can afford it,
  and it needs no dispatcher, so it answers the same on every engine."
  [eng]
  (fn [req]
    (let [sitting (seats/inbox-sitting-by-key eng (get-in req [:headers inbox-key-header]))
          seat (some->> (get-in sitting [:data :seat]) (seat-row eng))
          ;; renewed once, before the wait, so a long poll cannot
          ;; outlive a lease that had less than `wait` left
          _ (when-not (and sitting seat (seats/keep-inbox-lease! eng sitting seat))
              (throw (p/problem :unauthorized 401 "Unauthorized" {:detail no-inbox})))
          now? (= "now" (some-> (get (router/query-params req) "after") str str/trim))
          after (when-not now? (whole-param req "after" 0 nil))
          wait (or (whole-param req "wait" 0 inbox-wait-max) 0)
          subs (inbox-subscriptions eng seat)
          match? (inbox-match eng seat sitting subs)
          cue-of (cue-match eng subs)
          deadline (+ (System/nanoTime) (* (long wait) 1000000000))]
      (if now?
        (let [newest (or (log-newest eng) (inbox-unsettled!))]
          (hint-pulled! eng sitting newest)
          {:status 200
           :headers {"Content-Type" "application/x-ndjson"
                     "Waymark-Inbox-After" (str newest)}
           :body ""})
        (loop [cursor (or after (sitting-start eng sitting) (inbox-unsettled!))]
          (let [[hits cursor] (inbox-scan eng match? cursor)]
            (if (and (empty? hits) (< (System/nanoTime) (long deadline)))
              (do (Thread/sleep (long inbox-tick-ms))
                  (recur cursor))
              (do (hint-pulled! eng sitting cursor)
                  {:status 200
                   :headers {"Content-Type" "application/x-ndjson"
                             "Waymark-Inbox-After" (str cursor)}
                   :body (apply str (map #(str (wire/write-json (inbox-line eng cue-of %)) "\n") hits))}))))))))

;; ── the key check door (docs/spec-seat.md § 16) ─────────────────────

(def ^:private verify-path
  "A question about a seat's key, asked by a service. It is under the
  seats' own word and not the sittings': it opens no sitting."
  "/api/-/seats/verify")

(def ^:private service-secret-header
  "`Waymark-Subscription-Secret`, read lowercased as ring hands it
  over. A header and not a bearer, for `seat-key-header`'s reason."
  "waymark-subscription-secret")

(def ^:private no-service
  "The one sentence every refused caller is answered with: no header,
  a secret no subscription holds and a subscription that is paused,
  failed or revoked look alike."
  "No active subscription answers this secret.")

(def verify-per-minute
  "How many keys one subscription may ask about in one clock minute. A
  feed checks a key once per connection, so this is far above an
  honest caller and far below what walking 128 bits would take."
  120)

(def ^:private verify-key-max
  "The longest key the door reads. A seat key is 22 characters."
  200)

(defonce ^:private
  ^{:doc "Subscription id → [clock minute, asks in it]. One entry per
  caller, written over each minute, so it is bounded by the
  subscriptions. It is this process's count: two engines each allow
  the limit."}
  verify-counts
  (atom {}))

(defn- service-of
  "The ACTIVE subscription whose signing secret is exactly the one this
  request presents, or nil. `seats/seat-by-key`'s read and its reason:
  every active subscription is read and compared in constant time, and
  a request with no header never reaches storage. A subscription that
  declares no secret matches nothing. The secret is the key the
  deliverer signs with (`webhooks/signing-key`): for a subscription
  whose `secret` is the id of a secret row, that is the row's value
  now and never the id, and a row that holds no value matches nothing."
  [eng req]
  (when-some [secret (some-> (get-in req [:headers service-secret-header])
                             str not-empty)]
    (when (get (inv/resources eng) :subscription)
      (let [wanted (str secret)
            ;; the rows leave the transaction whole: a referenced
            ;; secret is read by its own
            active (store/with-tx (:storage eng)
                     (fn [tx]
                       (vec (store/query-rows (:storage eng) tx :subscription
                                              {:state :active} {:limit 500}))))]
        (->> active
             (filter (fn [row]
                       ;; a waiting reference answers a keyword, and an
                       ;; unsigned subscription nil: neither is a key
                       (let [held (webhooks/signing-key eng row)]
                         (when (and (string? held) (seq held))
                           (keys/equal? wanted held)))))
             first)))))

(defn- verify-asks
  "This caller's asks in the clock minute `minute`, this one counted."
  [sub minute]
  (let [id (str (:id sub))
        counts (swap! verify-counts update id
                      (fn [[m n]]
                        (if (= m minute) [m (inc (long n))] [minute 1])))]
    (long (second (get counts id)))))

(defn- seat-verify
  "POST /api/-/seats/verify — is this seat key live, and which seat
  does it name (docs/spec-seat.md § 16).

  THE CALLER IS A SERVICE, AND IT PROVES ITSELF FIRST. The secret of
  an active subscription rides `Waymark-Subscription-Secret`; without
  one the door answers 401 and reads no seat, so it is not a key
  oracle for the public. Each subscription has `verify-per-minute`
  asks a minute and is answered 429 past them.

  THE ANSWER IS TWO FIELDS. `live` and the seat's `name`, and nothing
  else of the row. A key that matches nothing, a key the seat revoked
  and a parked seat's key all answer `{live: false, seat: null}` off
  the same read: `seats/seat-by-key` compares every active seat in
  constant time whichever it is.

  A FEED TOKEN ANSWERS AS THE SEAT'S KEY DOES (R-16.7). The token a sit
  answered for the seat's `feed_url` is live while its sitting is open
  and its end has not come (`seats/feed-seat-by-token`); after that it
  answers the same `{live: false, seat: null}`. No other door reads it.

  A FEED TOKEN PAST HALF ITS LIFE IS ANSWERED THE NEXT ONE (R-16.8).
  The answer then also carries `next_token` and `next_expires_at`
  (`seats/renew-feed-token!`), and the token that was asked about
  answers until its own end, so the feed has no gap.

  IT OPENS NOTHING. No sitting is born and no grant is minted. The
  door is two reads, and the one write is that renewal, on the
  sitting and outside the log."
  [eng]
  (fn [req]
    (let [sub (or (service-of eng req)
                  (throw (p/problem :unauthorized 401 "Unauthorized"
                                    {:detail no-service})))
          epoch (.getEpochSecond (now-of eng))]
      (if (> (long (verify-asks sub (quot epoch 60)))
             (long verify-per-minute))
        (router/json-response
         429
         {:detail (str "This subscription asked about more than "
                       verify-per-minute " keys in one minute.")}
         "application/json"
         {"Retry-After" (str (- 60 (mod epoch 60)))})
        (let [body (try (router/read-body req)
                        (catch Exception _
                          (invalid! :body "must be JSON; it did not parse.")))
              key (when (map? body) (:key body))
              _ (when-not (and (string? key)
                               (<= 1 (count key) (long verify-key-max)))
                  (invalid! :key (str "is required: the seat key to check, a "
                                      "string of at most " verify-key-max
                                      " characters.")))
              seat (or (seats/seat-by-key eng key)
                       (seats/feed-seat-by-token eng key))
              ;; a seat key is no feed token, so it renews nothing
              renewed (when seat (seats/renew-feed-token! eng key))]
          (router/json-response
           200 (cond-> {:live (some? seat)
                        :seat (some-> seat (get-in [:data :name]))}
                 renewed (assoc :next_token (:token renewed)
                                :next_expires_at (:expires_at renewed)))))))))

(defn cracks-for
  "The cracks document as ONE caller reads it, or nil for a caller who
  reads none. A person reads every kind; a scoped caller reads the
  kinds its grant sees whole, as the seasons door projects; anonymous
  reads nothing. The route below and waymark_schema's `cracks` both
  answer with this, so the two cannot project differently."
  [eng principal vis opts]
  (when-not (or (nil? principal)
                (= (:id principal) (:id t/anonymous)))
    (let [whole-kind? (:whole-kind? vis)]
      (cracks/report eng
                     (cond
                       (nil? vis) (constantly true)
                       whole-kind? (comp boolean whole-kind?)
                       :else (constantly false))
                     opts))))

(defn- cracks-doc
  "GET /api/-/cracks?kind=ticket — the states no active seat can
  leave, the ones no seat is woken to, the remedies no seat holds, the
  ones only a person can leave with nothing telling them, and the row
  values no seat's walk admits (waymark10.server.cracks), projected by
  `cracks-for`; anonymous gets the concealment 404."
  [eng]
  (fn [req]
    (if-let [doc (cracks-for eng (router/principal-of req)
                             (router/visibility-of req)
                             {:kind (some-> (get (router/query-params req) "kind")
                                            str not-empty)})]
      (router/json-response 200 doc)
      (throw (p/problem :not-found 404 "Not found"
                        {:detail "No such route."})))))

(defn- cracks-seats-doc
  "GET /api/-/cracks/seats — the active seats as the cracks audit reads
  them (ticket 42259e4b): name, mode, walk, cadence_seconds, scope and
  wake entries. It writes nothing. A person reads it, and a scoped caller
  whose grant sees the `seat` kind whole; every other caller gets the
  concealment 404, since a scope says what a seat may do."
  [eng]
  (fn [req]
    (let [principal (router/principal-of req)
          vis (router/visibility-of req)
          whole-kind? (:whole-kind? vis)]
      (if (and (some? principal)
               (not= (:id principal) (:id t/anonymous))
               (or (nil? vis)
                   (and whole-kind? (boolean (whole-kind? :seat)))))
        (router/json-response 200 (cracks/seats-report eng))
        (throw (p/problem :not-found 404 "Not found"
                          {:detail "No such route."}))))))

(defn- in-flight-doc
  "GET /api/-/in-flight?domain=&repo=&kind=&holder= — every open row
  the caller's grant admits, with its waiting_on, grouped by who holds
  it (ticket d0407b84, waymark10.server.in-flight). `holder=me` is the
  caller's own group, the front page's one read (spec-first-run
  R-3.1). Anonymous gets the concealment 404, as the cracks audit does.
  Without `kind`, and when no peer asks, the peers the caller can use
  answer too (docs/spec-peering.md R-14.26, peering.fanout)."
  [eng]
  (fn [req]
    (let [principal (router/principal-of req)]
      (when (or (nil? principal) (= (:id principal) (:id t/anonymous)))
        (throw (p/problem :not-found 404 "Not found"
                          {:detail "No such route."})))
      (let [params (router/query-params req)
            filters (into {}
                          (keep (fn [k]
                                  (when-some [v (some-> (get params (name k))
                                                        str str/trim not-empty)]
                                    [k v])))
                          in-flight/filter-keys)
            vis (router/visibility-of req)
            doc (in-flight/read-all eng vis (in-flight/with-me eng principal filters)
                                    principal)]
        (router/json-response 200
                              (if (or (:kind filters)
                                      (:waymark10/peer-call req)
                                      (str/starts-with? (str (:id principal)) "peer:"))
                                doc
                                (fanout/in-flight eng principal vis filters doc)))))))

(defn- held-doc
  "GET /api/-/watches/held — every row the caller's held watches match
  now, the dismissed ones apart (docs/spec-watch.md § 3). Anonymous gets
  the concealment 404, as in-flight does. A peer asking is answered the
  calls held here for the caller it names (watches/peer-held-read); any
  other caller is answered the peers' held calls for them too
  (docs/spec-peering.md R-14.29, peering.fanout)."
  [eng]
  (fn [req]
    (let [principal (router/principal-of req)]
      (when (or (nil? principal) (= (:id principal) (:id t/anonymous)))
        (throw (p/problem :not-found 404 "Not found"
                          {:detail "No such route."})))
      (let [vis (router/visibility-of req)]
        (router/json-response 200
                              (if (or (:waymark10/peer-call req)
                                      (str/starts-with? (str (:id principal)) "peer:"))
                                (watches/peer-held-read eng principal)
                                (fanout/held eng principal vis
                                             (watches/held-read eng vis principal))))))))

;; ── the seat's place (docs/spec-first-run.md R-5.6) ─────────────────

(defn- place-doc
  "GET /api/seats/{id}/-/place: a fresh key, offered on the seat by the
  caller — offer_key's own guard, `a-person`, judges it — and answered
  as a tar of CLAUDE.md, which holds the key, .mcp.json, which names
  the engine to Claude Code as an agent acting for the solo owner (else
  the caller), and inbox-feed.sh. The
  key is in that body alone: offer_key records no input, and the row
  keeps its hash. Anonymous gets the concealment 404. The script is
  read BEFORE the key is offered, so an engine that cannot serve the
  place replaces no key."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [principal (router/principal-of req)
          seat (seat-row eng id)]
      (when (or (nil? seat) (nil? principal)
                (= (:id principal) (:id t/anonymous)))
        (throw (p/not-found :seat id)))
      (let [feed (or (seats/place-feed)
                     (throw (p/problem :place-unavailable 503 "Place unavailable"
                                       {:detail (str "This engine finds no inbox-feed.sh at "
                                                     (str/join " or " seats/place-feed-paths)
                                                     ", so it offers no key.")})))
            k (keys/mint)]
        (inv/invoke! eng :seat (str id) :offer_key {:key k} {:principal principal})
        {:status 200
         :headers {"Content-Type" "application/x-tar"
                   "Content-Disposition" "attachment; filename=\"place.tar\""
                   "Cache-Control" "no-store"}
         :body (seats/place-tar (get-in seat [:data :name]) id k
                                (or (some-> (:solo-owner eng) str not-empty)
                                    (:id principal))
                                feed (now-of eng))}))))

(defn routes [eng]
  {:module :seats
   :static (into [["/api/seats/:id/ledger" {:get (ledger-doc eng)}]
                  ["/api/seats/:id/-/place" {:get (place-doc eng)}]
                  ["/api/-/cracks" {:get (cracks-doc eng)}]
                  ["/api/-/cracks/seats" {:get (cracks-seats-doc eng)}]
                  ["/api/-/in-flight" {:get (in-flight-doc eng)}]
                  ["/api/-/watches/held" {:get (held-doc eng)}]
                  [close-path {:post (sitting-close eng)}]
                  [tally-path {:post (sitting-tally eng)}]
                  [usage-path {:post (sitting-usage eng)}]
                  [transcript-path {:post (sitting-transcript eng)}]
                  [inbox-path {:get (sitting-inbox eng)}]
                  [verify-path {:post (seat-verify eng)}]]
                 ;; a pull runner link's two doors (pull-mode epic
                 ;; 54360702, piece 1b), keyed by their own header as
                 ;; the sittings doors above are
                 (concat
                  (runner-link-routes/static eng)
                  ;; a relay's routes (docs/spec-relay.md), keyed by its
                  ;; signature alone
                  (relay-routes/static eng)))})

;; ── what discover shows a sitter (R-7.4, R-12.3) ────────────────────

(defn seat-door
  "`doors.ask.seat` for a principal whose request resolved a seat, or
  nil for every other caller (R-7.4).

  A firing reads this FIRST (R-12.4), so the two things that stop a
  session — the halt and a parked state — are in it, beside the fuel
  it has left, the scope entries the boot sweep refused, and the address of the ledger that says what the seat has
  been costing. Every key is present whatever its value: a sitter
  reading `halt` must be able to tell 'not halted' from 'this
  document does not say'."
  [eng vis]
  (when-some [seat-id (seat-of vis)]
    (when-some [seat (seat-row eng seat-id)]
      (let [b (budget-of eng seat (now-of eng))]
        {:name (get-in seat [:data :name])
         :state (name (:state seat))
         :standing_ttl_seconds (get-in seat [:data :standing_ttl_seconds])
         :stale (get-in seat [:data :stale])
         :halt (get-in seat [:data :halt])
         :budget {:spent (:spent b)
                  :limit (:limit b)
                  :resumes_at (some-> (:resumes_at b) str)}
         :ledger (ledger-path seat-id)}))))
