(ns waymark10.server.transcripts
  "The transcript of a sitting: what the model read, said and called
  while it sat (docs/spec-transcript.md).

  THE SITTING RECORDS WHAT A WAKE COST; THIS RECORDS WHAT IT DID. The
  owner's ruling of 2026-09-27: a seat that audits other seats needs
  to read their runs, and the provider gives a cloud session no way to
  read another run's events. So the harness's own transcript comes
  here, line by line, and each line is a row a grant can query.

  ── the two kinds ───────────────────────────────────────────────────

  `transcript` is one row per sitting. The sit gives birth to it and
  mints its key (R-3.6, R-4.1); the upload door appends to it; the
  sweep seals it and, after the seat's `transcript_days`, purges its
  lines (R-9). `transcript_entry` is one row per line of one file of
  the harness's transcript, written by the door with the engine's own
  hand and no transition of its own (R-5.7, `inv/insert-quiet!`).

  ── the key, and why it is in the model's hands ─────────────────────

  The hook has no credential in the cloud: the environment must hold
  none, because every Routine's run uses it. The hook already reads
  the sitting's id out of the sit's answer in the transcript, so the
  sit answers a second thing beside it: an address and a key that can
  add lines to THIS transcript and do nothing else (R-4.2). The row
  keeps the key's hash alone.

  The key is therefore in the model's context too. The design does
  not stop a model posting lines of its own; it makes that visible.
  Every line is chained (R-5.3), the door only appends (R-5.4), and a
  line that does not match what the engine holds breaks the chain and
  writes the `gap` (R-5.5). The proxy-held credential that would keep
  the key from the model is a recorded punt (§ 10, § 13).

  Recorded deviations (each a sentence):

  - THE KINDS LIVE HERE, NOT IN seats.clj. R-3.1 names seats.clj.
    That file already holds three kinds and one law about money; the
    transcript is a second law, about bytes, with its own door, its
    own redaction and its own sweep, and held_calls.clj is the
    precedent for a core kind in a namespace of its own.
  - THE TRANSCRIPT IS BORN AT THE SIT, NOT WITH THE SITTING. R-3.6
    asks for the birth in the sitting's own commit. A sitting is also
    born by the leash keeper and by hand, and neither has a hook that
    could ever send a line, so a transcript born there would be a row
    that can only ever say `No transcript was received.` The sit is
    where a key is answered, and the key is the only way a line
    arrives; the transcript is born there, in the call that opens or
    reuses the sitting, and R-3.6's point (an absent record reads
    differently from a lost one) holds for every sitting that could
    have had one.
  - THE KEY IS FOUND BY READING THE OPEN TRANSCRIPTS. `key_hash` is
    :secret, and a :secret field may never be :filterable
    (resource/check-secret!). `seats/seat-by-key` reads every active
    seat for the same reason; the open transcripts are the open
    sittings plus the ones inside their grace, which is a handful.
  - `tool` AND `tool_use_id` ARE EMPTY STRINGS, NOT NULLS, on a line
    that has none. A `:maybe` field promotes no column, and an audit
    that cannot filter by tool is the audit this kind exists for.
  - `n`, the line's place among ALL the transcript's lines, is a field
    R-3.3 does not name. The default sort is by `n`, because a
    collection sorts by one field and `file` then `seq` is two; `n`
    is the order the lines arrived in, which is the order they were
    written in within each file."
  (:require [clojure.string :as str]
            [waymark10.guards :as g]
            [waymark10.holds :as holds]
            [waymark10.resource :refer [defresource]]
            [waymark10.server.invoke :as inv]
            [waymark10.server.keys :as keys]
            [waymark10.server.problems :as p]
            [waymark10.server.seats :as seats]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)))

(set! *warn-on-reflection* true)

;; ── the numbers of the spec ─────────────────────────────────────────

(def text-cap
  "R-3.3: the readable text of one line, the cap spec-seat.md holds
  for a message."
  4000)

(def summary-cap
  "R-3.5: the text the summary projection carries."
  300)

(def default-line-max-bytes
  "R-3.3: `transcript_line_max_bytes`, the most of one line kept in
  `raw`."
  65536)

(def post-max-bytes
  "R-5.2: the most lines one post may carry, before compression."
  (* 4 1024 1024))

(def default-max-bytes
  "R-5.6: `transcript_max_bytes`. Past it, lines keep their derived
  fields and no `raw`."
  (* 32 1024 1024))

(def default-grace-seconds
  "R-9.1: `transcript_grace_seconds`, how long after its sitting ends
  a transcript still takes lines — the last Stop of a fired run comes
  after the close."
  600)

(def default-days
  "R-9.4: the seat's `transcript_days` when the row predates it."
  30)

(defn- opt
  "An engine option under :services :transcripts, or the default."
  [eng k default]
  (get-in eng [:services :transcripts k] default))

(def zero-chain
  "R-5.3: the chain before the first line."
  (apply str (repeat 64 "0")))

(def ^:private file-pattern
  "R-3.3: `main`, or `agent-{id}` for a subagent."
  #"main|agent-[A-Za-z0-9_-]{1,64}")

;; ── the chain (R-5.3) ───────────────────────────────────────────────

(defn- hex ^String [^bytes b]
  (let [sb (StringBuilder.)]
    (doseq [x b] (.append sb (format "%02x" (bit-and (int x) 0xff))))
    (.toString sb)))

(defn chain-next
  "The chain to a line: SHA-256 over the chain before it, one newline,
  and the line, as UTF-8, in lower-case hex. The hook computes the
  same thing, which is the whole point of it."
  ^String [^String prior ^String line]
  (hex (.digest (MessageDigest/getInstance "SHA-256")
                (.getBytes (str prior "\n" line) StandardCharsets/UTF_8))))

(defn- utf8-length ^long [^String s]
  (alength (.getBytes s StandardCharsets/UTF_8)))

;; ── the key (R-4) ───────────────────────────────────────────────────

;; A key is minted by `keys/mint`, kept as `seats/key-hash`, and
;; compared by `keys/matches?`, constant time.

;; ── redaction (R-7.4) ───────────────────────────────────────────────

(def patterns
  "The `pattern` class of R-7.1, which the engine applies a second
  time. Each is plain ASCII with no JSON-special character in what it
  matches, so a replacement inside a JSON line keeps the line valid."
  [#"gh[pos]_[A-Za-z0-9]{20,}"
   #"github_pat_[A-Za-z0-9_]{20,}"
   #"sk-ant-[A-Za-z0-9_-]{16,}"
   #"xox[bp]-[A-Za-z0-9-]{10,}"
   #"AKIA[0-9A-Z]{16}"
   #"Bearer [A-Za-z0-9._~+/=-]{16,}"
   #"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----"])

(def ^:private key-shape
  "A base64url string of 22 to 128 characters, standing alone: the
  shape of every key this engine mints (22), and of a standing key a
  person mints for `offer_key` (22 to 128), whose hash alone the row
  keeps (R-22.6)."
  #"(?<![A-Za-z0-9_-])[A-Za-z0-9_-]{22,128}(?![A-Za-z0-9_-])")

(defn- replace-counting
  "Replace every match of `re` in `s` with `with`; → [s' n]."
  [^String s re ^String with]
  (let [n (count (re-seq re s))]
    (if (zero? n)
      [s 0]
      [(str/replace s re (str/re-quote-replacement with)) n])))

(defn redact-line
  "The engine's own pass over one line the hook already redacted.
  `secrets` is {:hashes #{…} :raw #{…}}: the hashes of the keys that
  still answer (the seat's live fire keys, this transcript's key, the
  seat's and its chair's standing keys) and the secret values held
  raw. → [line n],
  n the redactions this pass made. A count above zero is a hook that
  missed something, and `engine_redactions` shows it (R-7.4)."
  [^String line {:keys [hashes raw]}]
  (let [[line n1] (reduce (fn [[s n] re]
                            (let [[s' k] (replace-counting s re "[redacted:pattern]")]
                              [s' (+ (long n) (long k))]))
                          [line 0] patterns)
        [line n2] (reduce (fn [[^String s n] ^String k]
                            (if (and (not (str/blank? k)) (str/includes? s k))
                              [(str/replace s k "[redacted:seat-key]") (inc (long n))]
                              [s n]))
                          [line 0] raw)
        n3 (volatile! 0)
        line (if (seq hashes)
               (str/replace line key-shape
                            (fn [token]
                              (if (contains? hashes (seats/key-hash token))
                                (do (vswap! n3 inc) "[redacted:seat-key]")
                                token)))
               line)]
    [line (+ (long n1) (long n2) (long @n3))]))

;; ── what one line says (R-3.4) ──────────────────────────────────────

(defn- cap [^String s n]
  (if (> (count s) (long n)) (subs s 0 (long n)) s))

(defn- block-text
  "A tool result's content, which is a string or a list of blocks."
  [content]
  (cond
    (string? content) content
    (sequential? content) (str/join "\n" (keep #(when (map? %) (:text %)) content))
    :else ""))

(def ^:private usage-keys
  {:input_tokens :input_tokens
   :output_tokens :output_tokens
   :cache_read_input_tokens :cache_read_tokens
   :cache_creation_input_tokens :cache_write_tokens})

(defn derive-line
  "The fields the ENGINE reads off a line (R-3.4): the type, the tool
  and its pairing id, the error mark, the usage and the readable text,
  and the request id (the line's `requestId`, or its message's id when
  it has none) and the model, so a sitting's usage counts each request
  once and prices it at its own model (spec-spend §4).
  The hook sends lines only, and nothing here trusts a field it could
  have written. A line that is not JSON is still a line: its type is
  `unparsed` and its text is the line itself."
  [^String line]
  (let [doc (try (wire/read-json line) (catch Exception _ ::unparsed))]
    (if-not (map? doc)
      {:type "unparsed" :tool "" :tool_use_id "" :is_error false
       :text (cap line text-cap)}
      (let [msg (when (map? (:message doc)) (:message doc))
            content (:content msg)
            blocks (if (sequential? content) (filter map? content) [])
            use (first (filter #(= "tool_use" (:type %)) blocks))
            result (first (filter #(= "tool_result" (:type %)) blocks))
            texts (keep #(when (= "text" (:type %)) (:text %)) blocks)
            usage (when (map? (:usage msg))
                    (not-empty
                     (into {} (keep (fn [[from to]]
                                      (let [v (get (:usage msg) from)]
                                        (when (integer? v) [to (long v)]))))
                           usage-keys)))
            request-id (some-> (or (some-> (:requestId doc) str not-empty)
                                   (some-> (:id msg) str not-empty))
                               (cap 200))
            model (some-> (:model msg) str not-empty (cap 200))
            text (cond
                   (string? content) content
                   use (str (:name use) " " (wire/write-json (or (:input use) {})))
                   result (block-text (:content result))
                   (seq texts) (str/join "\n" texts)
                   (string? (:summary doc)) (:summary doc)
                   (string? (:content doc)) (:content doc)
                   :else "")]
        (cond-> {:type (or (some-> (:type doc) str not-empty) "unknown")
                 :tool (or (some-> (:name use) str) "")
                 :tool_use_id (or (some-> (or (:id use) (:tool_use_id result)) str) "")
                 :is_error (true? (:is_error result))
                 :text (cap (str text) text-cap)
                 ::result? (some? result)}
          usage (assoc :usage usage)
          request-id (assoc :request_id request-id)
          model (assoc :model model)
          (string? (:timestamp doc)) (assoc ::at (:timestamp doc)))))))

;; ── guards ──────────────────────────────────────────────────────────

(g/defguard the-engine-writes-it
  {:reads [:principal]
   :hide true
   :explain "The sit gives birth to a transcript, the upload door writes its lines and the sweep seals it; no hand at the wire does."}
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(g/defguard not-an-agent
  {:reads [:principal :within]
   :hold true
   :explain "A transcript's lines are deleted by a person or by the sweep, so an agent's purge is held for the person's tap: the call, which already echoed the consequence sentence, is recorded as a held_call, and the person's Allow runs it exactly as written. No grant can hold this door, so a seat cannot erase the record of its own sittings alone."
   :open "No door clears this one. The call waits as a held_call for the person's tap, and a grant that opened it would let a seat erase its own record."}
  [row _inp ctx]
  ;; ticket's `only-a-person-reopens`, one kind over: every hand but an
  ;; agent's passes, the sweep's own actor included. An agent's purge
  ;; is HELD (waymark10.holds), and the one agent call this admits is
  ;; the engine's replay of the held call its person allowed. The
  ;; confirm is the MCP door's and is judged before the call is held,
  ;; so a held purge already carried the consequence sentence.
  (cond
    (not= :agent (:type (:principal ctx))) (t/allow)
    (holds/approved-hold? ctx :transcript :purge (:id row)) (t/allow)
    :else (t/deny)))

(def purge-consequence
  "R-9.5's sentence, which the confirm echoes."
  "Every line of this transcript is deleted. The counts and the chain stay.")

;; ── :transcript ─────────────────────────────────────────────────────

(def ^:private file-entry
  [:map
   [:name {:x-display {:raw true :label "File"
                       :help "`main`, or `agent-{id}` for a subagent."}}
    [:string {:min 1 :max 80}]]
   [:lines {:x-display {:label "Lines held"}} [:int {:min 0}]]
   [:bytes {:x-display {:label "Bytes held"}} [:int {:min 0}]]
   [:chain {:x-display {:raw true :label "Chain to the last line"
                        :help "The SHA-256 chain to this file's last held line. The hook computes the same value; a different one is a different history."}}
    [:string {:min 64 :max 64}]]
   [:diverged {:optional true
               :x-display {:label "Diverged"
                           :help "True when a post did not match the lines this file already held. The file takes no more lines."}}
    [:maybe :boolean]]])

(def ^:private mode-values ["fired" "interactive"])

(defresource transcript
  {:kind :transcript
   :plural "transcripts"
   :purpose {:what "What one sitting did — what its model read, said and called — posted line by line by the harness, then sealed."
             :when "Read it to audit what a wake did; it is a record a grant can query, not an authority over any row."
             :not [{:kind :sitting
                    :why "A sitting records what a wake cost; its transcript records what the wake did."}]}
   :states [:open :sealed :purged]
   :initial :open
   :terminal #{:purged}
   :nav :system
   :summary "Transcript of {data.sitting} · {data.lines} lines · {state}"
   :schema
   [:map
    [:sitting {:kind :sitting
               :x-display {:label "The sitting"
                           :help "The sitting this transcript records. One transcript for each sitting that sat with a key."}}
     :waymark/ref]
    [:seat {:kind :seat
            :x-display {:label "The seat"
                        :help "Copied from the sitting at birth, so a grant can filter by it."}}
     :waymark/ref]
    [:model {:kind :model
             :x-display {:label "The model"
                         :help "Copied from the sitting at birth."}}
     :waymark/ref]
    [:mode {:x-display {:label "How it was sat"
                        :help "Copied from the sitting at birth: a fired run, or a person's own sitting."}}
     (into [:enum] mode-values)]
    [:harness_session {:optional true
                       :x-display {:raw true :label "The harness session"
                                   :help "The harness's own id for the session, from the first upload."}}
     [:maybe [:string {:max 128}]]]
    [:run_session {:optional true
                   :x-display {:raw true :label "The provider's run"
                               :help "The provider's id for the run, from the first upload: the id the Routines surface lists for each firing."}}
     [:maybe [:string {:max 128}]]]
    [:files {:default []
             :x-display {:label "Files"
                         :help "One entry for each file of the harness's transcript: its line count, its bytes and the chain to its last line."}}
     [:vector file-entry]]
    [:lines {:default 0
             :x-display {:label "Lines held" :help "Over all files."}}
     [:int {:min 0}]]
    [:bytes {:default 0
             :x-display {:label "Bytes held" :help "Over all files, as the hook sent them."}}
     [:int {:min 0}]]
    [:uploads {:default 0
               :x-display {:label "Accepted posts"}}
     [:int {:min 0}]]
    [:redactions {:default {}
                  :x-display {:raw true :label "Redactions by the hook"
                              :help "How many secrets the hook replaced, by class, before it sent the lines."}}
     [:map-of :keyword [:int {:min 0}]]]
    [:engine_redactions {:default 0
                         :x-display {:label "Redactions the hook missed"
                                     :help "Secrets the engine found and replaced after the hook. Above zero is a defect in the hook."}}
     [:int {:min 0}]]
    [:first_at {:optional true :x-display {:label "First post"}}
     [:maybe :waymark/instant]]
    [:last_at {:optional true :x-display {:label "Last post"}}
     [:maybe :waymark/instant]]
    [:sealed_at {:optional true
                 :x-display {:label "Sealed"
                             :help "When the sweep sealed it. A sealed transcript takes no line."}}
     [:maybe :waymark/instant]]
    [:gap {:optional true
           :x-display {:label "What is missing"
                       :help "One sentence when the record is not whole: nothing received, a file that diverged, raw lines not kept past the cap, or no post after the sitting ended."}}
     [:maybe [:string {:max 240}]]]
    [:key_hash {:optional true :secret true
                :x-display {:hidden true
                            :label "The key's hash"
                            :spelled-by-hand "The SHA-256 of the live upload key. The sit writes it and the seal drops it; the engine never shows a key."}}
     [:maybe [:string {:max 64}]]]]
   :create-schema
   [:map
    [:sitting {:kind :sitting :x-display {:label "The sitting"}} :waymark/ref]
    [:seat {:kind :seat :x-display {:label "The seat"}} :waymark/ref]
    [:model {:kind :model :x-display {:label "The model"}} :waymark/ref]
    [:mode {:x-display {:label "How it was sat"}} (into [:enum] mode-values)]]
   :create-guards [the-engine-writes-it]
   :on-create
   (fn [row _ctx]
     (update row :data merge {:files [] :lines 0 :bytes 0 :uploads 0
                              :redactions {} :engine_redactions 0}))
   :filterable {:state #{:eq :in}
                :sitting #{:eq}
                :seat #{:eq}
                :model #{:eq}
                :mode #{:eq}}
   :sortable {:fields [:created_at] :default "-created_at"}
   :links [{:rel "sitting" :kind :sitting
            :href "/api/sittings/{data.sitting}"
            :summary "The sitting this transcript records"}
           {:rel "seat" :kind :seat
            :href "/api/seats/{data.seat}"
            :summary "The seat that sat"}]
   :actions
   {:seal
    {:from #{:open} :to :sealed
     :guards [the-engine-writes-it]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The transcript takes no more lines and its key stops answering. What it holds stays until the purge."}
     :display {:label "Seal" :order 9}}
    :purge
    {:from #{:sealed} :to :purged
     :guards [not-an-agent]
     :safety {:idempotent true :reversible false :confirm true
              :consequence purge-consequence}
     :display {:label "Delete the lines" :style :danger :order 1
               :description "Delete every line of this transcript now, before its seat's days are up"}}}
   :deviations
   ["R-3.1 names seats.clj; the kinds live in server/transcripts.clj, held_calls.clj's precedent for a core kind with its own door and sweep."
    "R-3.6 asks for the birth in the sitting's commit; the transcript is born at the sit, because a key is the only way a line arrives and the sit is where the key is answered. A sitting born by the leash keeper or by hand has no hook that could send a line."
    "The purge deletes the entries with `store/delete-rows!`, a maintenance delete with no transition per line; the `purge` transition on this row is the record of it."]})

;; ── :transcript_entry ───────────────────────────────────────────────

(defresource transcript-entry
  {:kind :transcript_entry
   :plural "transcript_entries"
   :purpose {:what "One line of one file of a sitting's transcript, chained to the line before it."
             :when "Query it to find one step inside a wake; it is a record a grant can query, not an authority."
             :not [{:kind :transcript
                    :why "A transcript is the whole record of one sitting; an entry is one line of it."}
                   {:kind :sitting_call
                    :why "A sitting call is one call the MCP door answered; an entry is a line the harness posted."}]}
   :states [:held]
   :initial :held
   :terminal #{:held}
   :nav :system
   :summary "{data.file}:{data.seq} · {data.type} {data.tool}"
   :schema
   [:map
    [:transcript {:kind :transcript
                  :x-display {:raw true :label "The transcript"}}
     :waymark/ref]
    [:sitting {:kind :sitting
               :x-display {:raw true :label "The sitting"
                           :help "Copied, so an audit filters one sitting's lines in one query."}}
     :waymark/ref]
    [:seat {:kind :seat
            :x-display {:raw true :label "The seat"
                        :help "Copied, so a grant can be narrowed to one seat's lines."}}
     :waymark/ref]
    [:file {:x-display {:raw true :label "File"
                        :help "`main`, or `agent-{id}` for a subagent."}}
     [:string {:min 1 :max 80}]]
    [:seq {:x-display {:label "Line in its file" :help "From 0."}}
     [:int {:min 0}]]
    [:n {:x-display {:label "Line in the transcript"
                     :help "The order the line arrived in, over every file. The default sort."}}
     [:int {:min 0}]]
    [:at {:x-display {:label "When"
                      :help "The line's own timestamp, or the moment it arrived when it carries none."}}
     :waymark/instant]
    [:type {:x-display {:raw true :label "Type"
                        :help "The line's own type: user, assistant, system, and others."}}
     [:string {:min 1 :max 60}]]
    [:tool {:x-display {:raw true :label "Tool"
                        :help "The tool a tool_use called, and the tool a tool_result answers. Empty on a line with no tool."}}
     [:string {:max 200}]]
    [:tool_use_id {:x-display {:raw true :label "Pairing id"
                               :help "The id that pairs a tool_use with its tool_result. Empty on a line with no tool."}}
     [:string {:max 200}]]
    [:is_error {:x-display {:label "An error"
                            :help "True for a tool_result the harness marked as an error."}}
     :boolean]
    [:usage {:optional true
             :x-display {:raw true :label "Tokens"
                         :help "The four token counts of an assistant line, as the harness reported them."}}
     [:maybe [:map-of :keyword [:int {:min 0}]]]]
    [:request_id {:optional true
                  :x-display {:raw true :label "Request"
                              :help "The request this line belongs to: the line's requestId, or its message id. Several lines of one request share it and its usage. Absent on a line written before lines kept it."}}
     [:maybe [:string {:max 200}]]]
    [:model {:optional true
             :x-display {:raw true :label "Model"
                         :help "The model that answered this line's request. Absent on a line with no message model."}}
     [:maybe [:string {:max 200}]]]
    [:text {:x-display {:widget "prose" :label "What it says"
                        :help "The message, the tool's input or the tool's answer, cut to 4,000 characters."}}
     [:string {:max 4000}]]
    [:raw {:optional true
           :x-display {:raw true :label "The line"
                       :help "The whole line after redaction. Absent past the transcript's byte cap."}}
     [:maybe [:string {:max 65536}]]]
    [:raw_truncated {:optional true
                     :x-display {:label "Bytes cut from the line"}}
     [:maybe [:int {:min 0}]]]
    [:chain {:x-display {:raw true :label "Chain"
                         :help "The SHA-256 chain to this line."}}
     [:string {:min 64 :max 64}]]]
   :create-guards [the-engine-writes-it]
   :filterable {:transcript #{:eq}
                :sitting #{:eq}
                :seat #{:eq}
                :file #{:eq}
                :type #{:eq :in}
                :tool #{:eq :in}
                :tool_use_id #{:eq}
                :request_id #{:eq}
                :model #{:eq}
                :is_error #{:eq}
                :at #{:after :before :range}}
   :sortable {:fields [:n :seq :at] :default "n"}
   :links [{:rel "transcript" :kind :transcript
            :href "/api/transcripts/{data.transcript}"
            :summary "The transcript this line belongs to"}
           {:rel "sitting" :kind :sitting
            :href "/api/sittings/{data.sitting}"
            :summary "The sitting that wrote it"}]
   :deviations
   ["R-5.7: each line is inserted by the engine's quiet birth door (`inv/insert-quiet!`) with no transition of its own; the post that carried it is the write, and a transition per line would put the transcript in the log a second time."
    "`tool` and `tool_use_id` are empty strings rather than null on a line with no tool, because a `:maybe` field promotes no column and an audit must be able to filter by tool."
    "`n` is not in R-3.3. It is the line's place among all the transcript's lines and the default sort, because a collection sorts by one field."]})

;; ── :sitting_call ────────────────────────────────────────────────────
;;
;; The sitting's `served` keeps per-tool counts and bytes, so no page
;; could say "Read Acme Robotics", then "Qualified Acme Robotics", in
;; order (ticket dc9e5b96). This is that order: one row per call the
;; MCP door answered on an open sitting — what it named, the row's
;; summary line at that moment, and what it came to. Nothing else of
;; the call's payload is kept, and it goes with the transcript's lines.

(def call-outcomes
  "What one call came to. A read is `read`; a call that is neither a
  read nor a move (the sit, a power, a pursue) is `answered`."
  ["read" "moved" "held" "refused" "rehearsed" "scheduled" "answered"])

(def ^:private read-tools
  #{"waymark_get" "waymark_query" "waymark_history" "waymark_resolve"
    "waymark_in_flight" "waymark_held" "waymark_inbox" "waymark_schema"
    "waymark_discover"})

(defresource sitting-call
  {:kind :sitting_call
   :plural "sitting_calls"
   :purpose {:what "One call the MCP door answered on an open sitting: what it named, the row's summary then, and what it came to."
             :when "Query it to read a wake's calls in order; it is a record a grant can query, not an authority."
             :not [{:kind :transcript_entry
                    :why "A transcript entry is a line the harness posted; a sitting call is what the engine itself heard and answered."}
                   {:kind :sitting
                    :why "A sitting is the whole wake and its cost; a sitting call is one call inside it."}]}
   :states [:held]
   :initial :held
   :terminal #{:held}
   :nav :system
   :summary "{data.n} · {data.tool} {data.outcome} {data.row_summary}"
   :schema
   [:map
    [:sitting {:kind :sitting
               :x-display {:raw true :label "The sitting"}}
     :waymark/ref]
    [:n {:x-display {:label "Call in the sitting"
                     :help "From 1, in the order the door answered. The default sort."}}
     [:int {:min 1}]]
    [:at {:x-display {:label "When" :help "The moment the door answered."}}
     :waymark/instant]
    [:tool {:x-display {:raw true :label "Tool"}}
     [:string {:min 1 :max 200}]]
    [:row_kind {:x-display {:raw true :label "Kind"
                            :help "The kind the call named. Empty when it named none."}}
     [:string {:max 120}]]
    [:row_id {:x-display {:raw true :label "Row"
                          :help "The row the call named or made. Empty for a collection read or a bulk call."}}
     [:string {:max 200}]]
    [:row_summary {:x-display {:raw true :label "Summary line"
                               :help "The row's summary line as the answer gave it at that moment."}}
     [:string {:max 400}]]
    [:action {:x-display {:raw true :label "Action"
                          :help "The action an invoke named. Empty on every other call."}}
     [:string {:max 120}]]
    [:outcome {:x-display {:raw true :label "Outcome"}}
     (into [:enum] call-outcomes)]
    [:count {:x-display {:label "Rows"
                         :help "The rows a collection read answered, or the rows a bulk call named; 0 otherwise."}}
     [:int {:min 0}]]
    [:log_id {:x-display {:raw true :label "Log entry"
                          :help "The transition a move wrote. Empty for every other outcome."}}
     [:string {:max 64}]]
    [:why {:optional true
           :x-display {:raw true :label "Why"
                       :help "The caller's one sentence of why, when the call carried one: what the sitting's page says beside a move or a held call."}}
     [:string {:max 1000}]]]
   :create-guards [the-engine-writes-it]
   :filterable {:sitting #{:eq}
                :tool #{:eq :in}
                :row_kind #{:eq}
                :row_id #{:eq}
                :outcome #{:eq :in}
                :at #{:after :before :range}}
   :sortable {:fields [:n :at] :default "n"}
   :links [{:rel "sitting" :kind :sitting
            :href "/api/sittings/{data.sitting}"
            :summary "The sitting that made the call"}]
   :deviations
   ["Each call is inserted by the engine's quiet birth door (`inv/insert-quiet!`) with no transition of its own, transcript_entry's precedent: a log line per call would cost more than the thing it records."
    "The record is purged with the sitting's transcript lines (`purge-lines!`), so it is kept exactly as long as the words beside it."]})

(defn call-entry
  "One call's record, from the tool's name, its arguments, the document
  it answered (nil when the answer was no JSON) and whether that answer
  was an error. Pure: `record-call!` adds the sitting, the place and
  the time."
  [tool args doc error?]
  (let [arg (fn [k] (some-> (get args k) str not-empty))
        field (fn [k] (when (map? doc) (get doc k)))
        invoke? (= "waymark_invoke" tool)
        bulk (some (fn [k] (when (sequential? (get args k)) (count (get args k))))
                   [:ids :items])
        items (field :items)
        row-id (or (arg :id)
                   (when (and invoke? (not bulk) (not error?))
                     (some-> (field :id) str not-empty))
                   "")]
    {:tool tool
     :row_kind (cap (or (arg :kind) "") 120)
     :row_id (cap row-id 200)
     :row_summary (cap (if error? "" (str (or (field :summary) ""))) 400)
     :action (cap (or (when invoke? (arg :action)) "") 120)
     :why (cap (or (arg :why) "") 1000)
     :outcome (cond error? "refused"
                    (true? (field :held)) "held"
                    invoke? (cond (true? (get args :dry_run)) "rehearsed"
                                  (some? (get args :at)) "scheduled"
                                  :else "moved")
                    (contains? read-tools tool) "read"
                    :else "answered")
     :count (long (cond bulk bulk
                        (sequential? items) (count items)
                        (number? (field :total)) (field :total)
                        :else 0))}))

(defn record-call!
  "Append one call to an OPEN sitting's record of calls (ticket
  dc9e5b96). `n` is the call's place in the sitting, and a move names
  the transition it wrote. → the row, or nil when there is no record to
  keep: no sitting, a sitting no longer open, or an engine that does
  not serve the kind."
  [eng sitting-id tool args doc error?]
  (when (and sitting-id (some-> tool str not-empty)
             (contains? (inv/resources eng) :sitting_call))
    (let [st (:storage eng)
          entry (call-entry (str tool) (or args {}) doc error?)]
      (store/with-tx st
        (fn [tx]
          (when (= :open (:state (store/load-row st tx :sitting (str sitting-id) {})))
            (let [n (inc (long (store/count-matching
                                st tx :sitting_call
                                [{:target :data :field :sitting :cast "text"
                                  :op := :value (str sitting-id)}])))
                  log-id (when (and (= "moved" (:outcome entry))
                                    (seq (:row_kind entry)) (seq (:row_id entry)))
                           (some-> (first (store/transitions
                                           st tx {:kind (keyword (:row_kind entry))
                                                  :resource-id (:row_id entry)}
                                           {:newest-first true :limit 1}))
                                   :id str))]
              (inv/insert-quiet! eng tx :sitting_call
                                 (assoc entry
                                        :sitting (str sitting-id)
                                        :n n
                                        :at ((:now-fn eng))
                                        :log_id (or log-id ""))
                                 {:principal seats/seats-actor}))))))))

;; ── reads ───────────────────────────────────────────────────────────

(defn- serves? [eng] (contains? (inv/resources eng) :transcript))

(defn- load-raw [eng kind id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx kind (str id) {}))))

(defn transcript-for-sitting
  "The transcript of this sitting, raw, or nil."
  [eng sitting-id]
  (when (and sitting-id (serves? eng))
    (store/with-tx (:storage eng)
      (fn [tx]
        (first (store/query-rows (:storage eng) tx :transcript
                                 {:sitting (str sitting-id)} {:limit 1}))))))

(def ^:private zero-usage
  (zipmap (vals usage-keys) (repeat 0)))

(defn sum-usage
  "The four token counts of these transcript_entry datas, each request
  counted once (spec-spend §4, \"Count each request once\"). The
  harness writes one line per content block of a reply, and every line
  of one request carries that request's whole usage: lines sharing a
  `request_id` count once, as the last of them (by `n`) says. A line
  written before lines kept their request id has none, so it counts
  once on its own. A line with no usage adds nothing."
  [entries]
  (let [lines (sort-by #(long (or (:n %) 0)) (filter #(map? (:usage %)) entries))
        rid #(some-> (:request_id %) str not-empty)
        once (vals (reduce (fn [m d] (if-let [r (rid d)] (assoc m r (:usage d)) m))
                           {} lines))
        alone (keep #(when-not (rid %) (:usage %)) lines)]
    (reduce (fn [sum u]
              (reduce (fn [s k] (update s k + (long (or (get u k) 0)))) sum (keys sum)))
            zero-usage
            (concat once alone))))

(defn transcript-usage
  "The tokens a sitting spent, as its transcript says: `sum-usage` over
  every line of the sitting, the main file and every agent-* file
  together. → {:input_tokens :output_tokens :cache_read_tokens
  :cache_write_tokens}, zeros when it kept no lines."
  [eng sitting-id]
  (if-not (and sitting-id (serves? eng))
    zero-usage
    (sum-usage
     (map :data (store/with-tx (:storage eng)
                  (fn [tx]
                    (store/query-rows (:storage eng) tx :transcript_entry
                                      {:sitting (str sitting-id)} {:all true})))))))

(defn- keeps?
  "R-3.7: does this seat keep this sitting's transcript?"
  [seat-row mode]
  (case (str (or (get-in seat-row [:data :keep_transcripts]) "fired"))
    "none" false
    "all" true
    (= "fired" (str mode))))

;; ── the sit's half (R-3.6, R-4) ─────────────────────────────────────

(defn issue-key!
  "Give birth to the sitting's transcript when it has none, mint a
  fresh key, keep its hash, and answer the key. → the key, or nil when
  the seat keeps no transcript of this sitting, the transcript is no
  longer open, or this engine serves no transcripts.

  EACH SIT MINTS A NEW KEY AND THE OLD ONE STOPS ANSWERING (R-4.1).
  The hook reads the LAST sit's answer, so the key it holds is always
  the live one. The hash is a maintenance write, the fire key's own
  spelling (seats/hold-fire-key!): a transition for each key would put
  the record of a credential in the log."
  [eng seat-row sitting-row]
  (when (and (serves? eng) seat-row sitting-row)
    (let [mode (str (or (get-in sitting-row [:data :mode]) "fired"))]
      (when (keeps? seat-row mode)
        (let [existing (transcript-for-sitting eng (:id sitting-row))
              row (or existing
                      (:row (inv/create!
                             eng :transcript
                             {:sitting (str (:id sitting-row))
                              :seat (str (:id seat-row))
                              :model (str (get-in sitting-row [:data :model]))
                              :mode (if (= "interactive" mode) "interactive" "fired")}
                             {:principal seats/seats-actor})))
              key (keys/mint)]
          (store/with-tx (:storage eng)
            (fn [tx]
              (when-some [held (store/load-row (:storage eng) tx :transcript
                                               (str (:id row)) {:for-update true})]
                (when (= :open (:state held))
                  (store/maintain! :credential (:storage eng) tx :transcript (str (:id held))
                                      (assoc (:data held) :key_hash (seats/key-hash key))
                                      (:next-flip-at held))
                  key)))))))))

(defn upload-url
  "R-4.2: the absolute address of the door, from the origin the sit
  arrived under."
  [origin]
  (str (str/replace (str origin) #"/+$" "") "/api/-/sittings/transcript"))

;; ── the door (R-5) ──────────────────────────────────────────────────

(def no-transcript
  "UNIFORM (R-5.5), for R-12.14's reason: a wrong key, an absent key
  and a dropped key all read the same."
  "No transcript answers this key.")

(defn transcript-by-key
  "The open transcript this key answers, raw, or nil."
  [eng key]
  (when-some [key (some-> key str not-empty)]
    (when (serves? eng)
      (store/with-tx (:storage eng)
        (fn [tx]
          (->> (store/query-rows (:storage eng) tx :transcript {:state :open}
                                 {:limit 500})
               (filter #(keys/matches? (get-in % [:data :key_hash]) key))
               first))))))

(defn- invalid! [field detail]
  (throw (p/problem :invalid-params 422 "Invalid parameters"
                    {:detail (str (name field) " " detail)})))

(defn judge-body
  "R-5.2, judged before a row is read, in the close door's order: a
  malformed body is wrong whatever the key holds."
  [body]
  (when-not (map? body)
    (invalid! :body "must be a JSON object carrying file, from, prior and lines."))
  (let [{:keys [file from prior lines redactions harness_session run_session]} body]
    (when-not (and (string? file) (re-matches file-pattern file))
      (invalid! :file "must be `main` or `agent-{id}`."))
    (when-not (and (int? from) (not (neg? (long from))))
      (invalid! :from "must be a whole number of zero or more: the seq of the first line in this post."))
    (when-not (and (string? prior) (re-matches #"[0-9a-f]{64}" prior))
      (invalid! :prior "must be 64 lower-case hex characters: the chain before `from`."))
    (when-not (and (sequential? lines) (every? string? lines))
      (invalid! :lines "must be a list of strings, one for each line."))
    (when (> (reduce + 0 (map #(utf8-length %) lines)) (long post-max-bytes))
      (throw (p/problem :too-large 413 "Too large"
                        {:detail (str "One post carries at most " post-max-bytes
                                      " bytes of lines. Send the file in more than one post.")})))
    (when (some? redactions)
      (when-not (and (map? redactions)
                     (every? #(and (int? %) (not (neg? (long %)))) (vals redactions)))
        (invalid! :redactions "must map each class to a whole number.")))
    (doseq [[f v] [[:harness_session harness_session] [:run_session run_session]]]
      (when (some? v)
        (when-not (and (string? v) (<= (count v) 128))
          (invalid! f "must be a string of at most 128 characters."))))
    (when-some [extra (seq (sort (map name (keys (dissoc body :file :from :prior :lines
                                                         :redactions :harness_session
                                                         :run_session)))))]
      (invalid! (first extra) "is not a field of this post."))
    body))

(defn- secrets-of
  "What the engine's second pass looks for in this transcript's lines
  (R-7.4): the hashes of the keys that answer now, the standing keys
  of the seat and its chair among them (R-22.6), and every secret
  row's value held raw."
  [eng transcript-raw]
  (let [seat (load-raw eng :seat (get-in transcript-raw [:data :seat]))
        chair (when-some [c (some-> seat seats/chair-of)]
                (when (contains? (inv/resources eng) :model)
                  (load-raw eng :model c)))
        sitting (when-some [s (get-in transcript-raw [:data :sitting])]
                  (when (contains? (inv/resources eng) :sitting)
                    (load-raw eng :sitting s)))]
    {:hashes (into #{}
                   (remove nil?)
                   (concat [(get-in transcript-raw [:data :key_hash])
                            (get-in sitting [:data :inbox_key_hash])
                            (get-in sitting [:data :feed_token_hash])]
                           (get-in sitting [:data :inbox_keys_earlier])
                           (map :hash (get-in sitting [:data :feed_tokens_earlier]))
                           (map :hash (get-in seat [:data :fire_keys]))
                           (keep #(get-in % [:data :sitter_key_hash]) [seat chair])))
     :raw (into #{} (secrets/values eng))}))

(defn- find-entry [st tx transcript-id file seq']
  (first (store/query-rows st tx :transcript_entry
                           {:transcript (str transcript-id) :file file :seq seq'}
                           {:limit 1})))

(defn- tool-of-use
  "The tool a tool_result answers, from an earlier post's tool_use."
  [st tx transcript-id use-id]
  (when-not (str/blank? use-id)
    (some-> (first (store/query-rows st tx :transcript_entry
                                     {:transcript (str transcript-id)
                                      :tool_use_id use-id}
                                     {:limit 5}))
            (get-in [:data :tool])
            str not-empty)))

(defn- at-of [s ^Instant now]
  (or (when s (try (Instant/parse (str s)) (catch Exception _ nil))) now))

(defn- diverged-sentence [file n]
  (str "File `" file "` diverged at line " n "."))

(defn- write-gap
  "The first gap stays: it is the one that says where the record broke."
  [data sentence]
  (if (some-> (:gap data) str not-empty) data (assoc data :gap sentence)))

(defn append!
  "The door's work, after the key and the body (R-5.4 to R-5.7). →
  {:outcome :ok|:behind|:diverged|:sealed, …}. The caller turns the
  outcome into the answer; a divergence is WRITTEN (the gap, the
  file's mark) in its own commit before the caller refuses, which is
  why this returns rather than throws."
  [eng transcript-id body]
  (let [st (:storage eng)
        ^Instant now ((:now-fn eng))
        line-max (long (opt eng :line-max-bytes default-line-max-bytes))
        max-bytes (long (opt eng :max-bytes default-max-bytes))
        {:keys [file from prior lines redactions harness_session run_session]} body
        from (long from)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :transcript (str transcript-id) {:for-update true})
              data (:data row)
              files (vec (:files data))
              idx (first (keep-indexed (fn [i f] (when (= file (:name f)) i)) files))
              fentry (if idx (nth files idx) {:name file :lines 0 :bytes 0 :chain zero-chain})
              held (long (:lines fentry))
              held-chain (str (:chain fentry))
              mark-diverged!
              (fn [n]
                (let [fentry' (assoc fentry :diverged true)
                      files' (if idx (assoc files idx fentry') (conj files fentry'))]
                  (store/maintain! :append st tx :transcript (str transcript-id)
                                      (-> data
                                          (assoc :files files')
                                          (write-gap (diverged-sentence file n)))
                                      (:next-flip-at row))
                  {:outcome :diverged :file file :line n :held held :chain held-chain}))]
          (cond
            (not= :open (:state row)) {:outcome :sealed}
            (true? (:diverged fentry)) {:outcome :diverged :file file :line held
                                        :held held :chain held-chain}
            (> from held) {:outcome :behind :file file :held held :chain held-chain}
            :else
            (let [prior-held (cond
                               (zero? from) zero-chain
                               (= from held) held-chain
                               :else (some-> (find-entry st tx transcript-id file (dec from))
                                             (get-in [:data :chain]) str))]
              (if (not= prior prior-held)
                (mark-diverged! from)
                ;; walk the post: the overlap must reproduce the held
                ;; chain, and what follows it is new
                (let [chains (vec (rest (reductions chain-next prior lines)))
                      overlap (min (count lines) (- held from))]
                  (if (and (pos? overlap)
                           (not= (nth chains (dec overlap))
                                 (if (= (+ from overlap) held)
                                   held-chain
                                   (some-> (find-entry st tx transcript-id file
                                                       (+ from (dec overlap)))
                                           (get-in [:data :chain]) str))))
                    ;; the overlap's last line does not reproduce the
                    ;; chain the engine holds at that line, so some
                    ;; line in between is different. A rare path, so
                    ;; it reads line by line to name the FIRST one.
                    (mark-diverged!
                     (or (first (keep (fn [i]
                                        (let [held-at (some-> (find-entry st tx transcript-id file
                                                                          (+ from i))
                                                              (get-in [:data :chain]) str)]
                                          (when (not= held-at (nth chains i))
                                            (+ from i))))
                                      (range overlap)))
                         (+ from (dec overlap))))
                    (let [fresh (drop overlap (map vector lines chains))
                          secrets (secrets-of eng row)
                          seat-id (str (get-in data [:seat]))
                          sitting-id (str (get-in data [:sitting]))
                          base-n (long (:lines data))
                          uses (volatile! {})
                          total (volatile! (long (:bytes data)))
                          engine-n (volatile! 0)
                          over? (volatile! false)
                          written
                          (doall
                           (map-indexed
                            (fn [i [^String line chain]]
                              (let [seq' (+ held i)
                                    bytes (utf8-length line)
                                    [clean k] (redact-line line secrets)
                                    _ (vswap! engine-n + (long k))
                                    d (derive-line clean)
                                    _ (when-not (str/blank? (:tool d))
                                        (vswap! uses assoc (:tool_use_id d) (:tool d)))
                                    tool (if (and (::result? d) (str/blank? (:tool d)))
                                           (or (get @uses (:tool_use_id d))
                                               (tool-of-use st tx transcript-id (:tool_use_id d))
                                               "")
                                           (:tool d))
                                    keep-raw? (<= (+ (long @total) bytes) max-bytes)
                                    _ (when-not keep-raw? (vreset! over? true))
                                    _ (vswap! total + bytes)
                                    ^bytes raw-bytes (.getBytes ^String clean StandardCharsets/UTF_8)
                                    cut (max 0 (- (alength raw-bytes) line-max))
                                    raw (when keep-raw?
                                          (if (pos? cut)
                                            (String. raw-bytes 0 (int line-max) StandardCharsets/UTF_8)
                                            clean))]
                                (inv/insert-quiet!
                                 eng tx :transcript_entry
                                 (cond-> {:transcript (str transcript-id)
                                          :sitting sitting-id
                                          :seat seat-id
                                          :file file
                                          :seq seq'
                                          :n (+ base-n i)
                                          :at (at-of (::at d) now)
                                          :type (:type d)
                                          :tool tool
                                          :tool_use_id (:tool_use_id d)
                                          :is_error (:is_error d)
                                          :text (:text d)
                                          :chain chain}
                                   (:usage d) (assoc :usage (:usage d))
                                   (:request_id d) (assoc :request_id (:request_id d))
                                   (:model d) (assoc :model (:model d))
                                   raw (assoc :raw raw)
                                   (and raw (pos? cut)) (assoc :raw_truncated cut))
                                 {:principal seats/seats-actor})
                                bytes))
                            fresh))
                          added (count written)
                          added-bytes (reduce + 0 written)
                          new-chain (if (pos? added) (second (last fresh)) held-chain)
                          fentry' (assoc fentry
                                         :lines (+ held added)
                                         :bytes (+ (long (:bytes fentry)) (long added-bytes))
                                         :chain new-chain)
                          files' (if idx (assoc files idx fentry') (conj files fentry'))
                          data' (cond-> (assoc data
                                               :files files'
                                               :lines (+ base-n added)
                                               :bytes (+ (long (:bytes data)) (long added-bytes))
                                               :uploads (inc (long (or (:uploads data) 0)))
                                               :engine_redactions (+ (long (or (:engine_redactions data) 0))
                                                                     (long @engine-n))
                                               :redactions (if (= from held)
                                                             ;; a resend that overlaps what is held
                                                             ;; carries counts for lines already
                                                             ;; counted, so only a post that starts
                                                             ;; at the held line adds its own
                                                             (merge-with + (or (:redactions data) {})
                                                                         (into {} (map (fn [[k v]] [(keyword (name k)) (long v)]))
                                                                               redactions))
                                                             (or (:redactions data) {}))
                                               :last_at (str now))
                                  (nil? (:first_at data)) (assoc :first_at (str now))
                                  (and harness_session (nil? (:harness_session data)))
                                  (assoc :harness_session harness_session)
                                  (and run_session (nil? (:run_session data)))
                                  (assoc :run_session run_session)
                                  @over? (write-gap (str "Raw lines were not kept past "
                                                         (quot max-bytes (* 1024 1024)) " MiB.")))]
                      (store/maintain! :append st tx :transcript (str transcript-id) data'
                                          (:next-flip-at row))
                      {:outcome :ok
                       :file file
                       :held (:lines fentry')
                       :chain new-chain
                       :lines (:lines data')
                       :bytes (:bytes data')})))))))))))

(defn- refloor!
  "Lines stored on a sitting the engine expired re-price its floor
  through its own `refloor` door (spec-spend §4). The lines are
  already stored, so a refusal must not fail the upload."
  [eng sitting-id]
  (when (contains? (inv/resources eng) :sitting)
    (when-some [s (load-raw eng :sitting sitting-id)]
      (when (and (= :closed (:state s))
                 (= "expiry" (str (get-in s [:data :closed_by]))))
        (try (inv/invoke! eng :sitting sitting-id :refloor nil
                          {:principal seats/seats-actor})
             (catch Exception _ nil))))))

(defn upload!
  "The whole door: key, body, row. → the 200 document, or throws the
  refusal (R-5.5)."
  [eng key body]
  (let [row (or (transcript-by-key eng key)
                (throw (p/problem :not-found 404 "Not found" {:detail no-transcript})))
        body (judge-body body)
        out (append! eng (:id row) body)
        tid (str (:id row))
        sitting (str (get-in row [:data :sitting]))]
    (case (:outcome out)
      :ok (do (refloor! eng sitting)
              {:waymark "10"
               :kind "transcript_upload"
               :transcript tid
               :sitting sitting
               :file (:file out)
               :held (:held out)
               :chain (:chain out)
               :lines (:lines out)
               :bytes (:bytes out)})
      :sealed (throw (p/problem :sealed 409 "Sealed"
                                {:detail (str "The transcript of sitting `" sitting
                                              "` is sealed.")}))
      :behind (throw (p/problem :not-held 409 "Lines missing"
                                {:detail (str "File `" (:file out) "` holds " (:held out)
                                              " lines. Send again from line " (:held out) ".")
                                 :held (:held out)
                                 :chain (:chain out)}))
      :diverged (throw (p/problem :diverged 409 "Diverged"
                                  {:detail (diverged-sentence (:file out) (:line out))
                                   :held (:held out)
                                   :chain (:chain out)})))))

;; ── the sweep (R-9) ─────────────────────────────────────────────────

(def ^:private sweep-page 500)

(defn- rows-in [eng kind where]
  (store/with-tx (:storage eng)
    (fn [tx] (store/query-rows (:storage eng) tx kind where {:limit sweep-page}))))

(defn- older-than? [v ^Instant now ^long seconds]
  (when-some [^Instant at (at-of v nil)]
    (not (.isAfter (.plusSeconds at seconds) now))))

(defn- ended-at
  "When this transcript's sitting ended, or nil while it is open."
  [eng transcript-raw]
  (let [s (load-raw eng :sitting (get-in transcript-raw [:data :sitting]))]
    (cond
      (nil? s) (get-in transcript-raw [:data :last_at])
      (= :open (:state s)) nil
      :else (or (get-in s [:data :ended_at]) (:updated-at s)))))

(defn seal-after
  "How long after its sitting ends a transcript still takes lines
  (R-9.1): the grace, or for a sitting the engine expired at least its
  seat's `sitting_idle_seconds`, so the fired run it outlived has one
  Stop upload's window to land and re-price the floor (spec-spend §4)."
  [^long grace sitting seat]
  (if (= "expiry" (str (get-in sitting [:data :closed_by])))
    (max grace (long (or (get-in seat [:data :sitting_idle_seconds])
                         seats/default-idle-seconds)))
    grace))

(defn seal!
  "Seal one transcript (R-9.1, R-9.3): drop the key, stamp the moment,
  write the gap when the record is not whole, then walk `seal` as the
  engine."
  [eng transcript-raw ended]
  (let [st (:storage eng)
        ^Instant now ((:now-fn eng))
        id (str (:id transcript-raw))]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :transcript id {:for-update true})]
          (let [d (:data row)
                last-at (at-of (:last_at d) nil)
                ended (at-of ended nil)
                gap (cond
                      (zero? (long (or (:lines d) 0))) "No transcript was received."
                      (and last-at ended (.isBefore ^Instant last-at ^Instant ended))
                      "The last post came before the sitting ended.")]
            (store/maintain! :credential st tx :transcript id
                                (cond-> (-> d (dissoc :key_hash) (assoc :sealed_at (str now)))
                                  gap (write-gap gap))
                                (:next-flip-at row))))))
    (inv/invoke! eng :transcript id :seal {} {:principal seats/seats-actor})))

(defn- purge-rows!
  "Delete every row of `kind` whose `field` is `value`. → how many."
  [st kind field value]
  (loop [n 0]
    (let [ids (store/with-tx st
                (fn [tx]
                  (store/ids-matching st tx kind
                                      [{:target :data :field field
                                        :cast "text" :op :=
                                        :value (str value)}]
                                      5000)))]
      (if (empty? ids)
        n
        (recur (+ n (long (store/with-tx st
                            (fn [tx] (store/delete-rows! st tx kind ids))))))))))

(defn purge-lines!
  "Delete every line of one transcript, and its sitting's record of
  calls with them (ticket dc9e5b96). → how many lines."
  [eng transcript-id]
  (let [st (:storage eng)]
    (when (contains? (inv/resources eng) :sitting_call)
      (when-some [sitting (some-> (load-raw eng :transcript transcript-id)
                                  (get-in [:data :sitting]) str not-empty)]
        (purge-rows! st :sitting_call :sitting sitting)))
    (purge-rows! st :transcript_entry :transcript transcript-id)))

(defn sweep!
  "The transcripts' half of the seat pass. → {:sealed n :purged n}."
  [eng]
  (if-not (and (serves? eng) (contains? (inv/resources eng) :sitting))
    {:sealed 0 :purged 0}
    (let [^Instant now ((:now-fn eng))
          grace (long (opt eng :grace-seconds default-grace-seconds))
          sealed (reduce
                  (fn [n row]
                    (let [ended (ended-at eng row)
                          wait (when ended
                                 (seal-after grace
                                             (load-raw eng :sitting (get-in row [:data :sitting]))
                                             (load-raw eng :seat (get-in row [:data :seat]))))]
                      (if (and ended (older-than? ended now wait))
                        (do (seal! eng row ended) (inc (long n)))
                        n)))
                  0 (rows-in eng :transcript {:state :open}))
          purged (reduce
                  (fn [n row]
                    (let [seat (load-raw eng :seat (get-in row [:data :seat]))
                          days (long (or (get-in seat [:data :transcript_days]) default-days))]
                      (if (older-than? (get-in row [:data :sealed_at]) now (* days 86400))
                        (do (purge-lines! eng (:id row))
                            (inv/invoke! eng :transcript (str (:id row)) :purge {}
                                         {:principal seats/seats-actor})
                            (inc (long n)))
                        n)))
                  0 (rows-in eng :transcript {:state :sealed}))]
      {:sealed sealed :purged purged})))

(defn after-purge!
  "THE WIRE-BOUNDARY EFFECT of a person's `purge` (R-9.5), called by
  the router after every committed invoke, beside
  `held/after-allow!`: the row moved to `purged`, and the lines go
  now, outside the transition's own transaction, because a purge of a
  long transcript is thousands of deletes. The sweep calls
  `purge-lines!` itself before its own purge. Every other write passes
  through untouched, and a replay deletes nothing twice.

  A HELD PURGE LANDS HERE TOO. An agent's purge waits as a held call,
  and the person's Allow replays it inside `held/after-allow!`, which
  calls the door directly and never comes back through the router. So
  the Allow's own write is read here as well: when it allowed a
  transcript's purge and that transcript now stands `purged`, its lines
  go. A forward that failed left the transcript sealed, and nothing is
  deleted."
  [eng rdef action out]
  (when (and (= :transcript (:kind rdef))
             (= :purge action)
             (map? out)
             (:transition out)
             (nil? (:replayed? out)))
    (purge-lines! eng (:id (:row out))))
  (when (and (= :held_call (:kind rdef))
             (= :allow action)
             (map? out)
             (:transition out)
             (nil? (:replayed? out))
             (serves? eng))
    (let [{:keys [kind action id]} (get-in out [:row :data :door])]
      (when (and (= "transcript" (some-> kind name))
                 (= "purge" (some-> action name))
                 (some-> id str not-empty)
                 (= :purged (some-> (:state (load-raw eng :transcript id))
                                    name keyword)))
        (purge-lines! eng id))))
  out)
