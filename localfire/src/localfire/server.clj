(ns localfire.server
  "The routes (R-4.4) and the fire (§5).

  The server impersonates a Routine's fire endpoint and answers that
  wire and no other (§2). Two consequences shape everything here.
  First, the engine reads FOUR failures and puts each on the schedule
  row as a state and a sentence, so a condition the table names must
  never come back 5xx — the judgment of R-5.1 is a `cond` in one
  place, in one order. Second, the engine's fire times out in twenty
  seconds and a run takes minutes, so the 200 is answered and the
  process is started on a thread of its own (R-5.2).

  Seven routes is not enough to earn a router, so the dispatch is a
  `cond` on the path's own segments and the method."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jsonista.core :as json]
            [localfire.config :as config]
            [localfire.page :as page]
            [localfire.people :as people]
            [localfire.prompt :as prompt]
            [localfire.runs :as runs]
            [localfire.spawn :as spawn]
            [org.httpkit.server :as hk])
  (:import [java.nio.charset StandardCharsets]
           [java.security MessageDigest]
           [java.util UUID]
           [java.util.concurrent Executors ExecutorService
            RejectedExecutionException ScheduledExecutorService
            ThreadFactory TimeUnit]))

;; ── answers ─────────────────────────────────────────────────────────

(defn- json-resp
  ([status body] (json-resp status body nil))
  ([status body headers]
   {:status  status
    :headers (merge {"content-type" "application/json"} headers)
    :body    (json/write-value-as-string body)}))

(defn- refusal
  "Every refusal carries one sentence in `detail` (R-5.1). The engine
  has its own sentence for 400, 401, 404 and 429 (`provider-note`);
  this one is what a person sees with curl, and what the engine puts
  on the row for a status it has no sentence for."
  ([status detail] (refusal status detail nil))
  ([status detail headers] (json-resp status {:detail detail} headers)))

(defn- html-resp
  ([body] (html-resp 200 body))
  ([status body]
   {:status status :headers {"content-type" "text/html; charset=utf-8"} :body body}))

;; ── the bearer (R-4.3) ──────────────────────────────────────────────

(defn presented-bearer
  "The token the caller presented, or nil."
  [req]
  (some-> (get-in req [:headers "authorization"])
          str
          (str/replace-first #"(?i)^bearer\s+" "")
          not-empty))

(defn token-ok?
  "Constant time (R-4.3). A comparison that returns early on the first
  wrong byte tells a caller how much of the token it guessed."
  [state req]
  (let [p (presented-bearer req)
        t (:token state)]
    (boolean
     (and p t
          (MessageDigest/isEqual (.getBytes ^String p StandardCharsets/UTF_8)
                                 (.getBytes ^String t StandardCharsets/UTF_8))))))

(defn- fire-token-ok?
  "A person's routine takes its own bearer and no other, the server's
  included; every other routine takes the server's (R-12.7)."
  [state nm req]
  (if (people/person-routine? nm)
    (token-ok? (assoc state :token (some-> (:people state) (people/fire-token nm))) req)
    (token-ok? state req)))

;; ── the run cap (R-5.1) ─────────────────────────────────────────────

(defn- claim!
  "Take one of the routine's slots for `id`, or answer false. It is one
  `swap!` because two fires arriving together must not both read a
  free slot."
  [running routine id cap]
  (let [after (swap! running
                     (fn [m]
                       (let [s (get m routine #{})]
                         (if (< (count s) (long cap))
                           (assoc m routine (conj s id))
                           m))))]
    (contains? (get after routine #{}) id)))

(defn- release! [running routine id]
  (swap! running update routine (fnil disj #{}) id))

(defn running-count [state routine]
  (count (get @(:running state) (str routine) #{})))

;; ── the run ─────────────────────────────────────────────────────────

(defn fire-argv
  "The argument vector of R-5.4, with the config's values in it.

  `--session-id` makes the session's id the one the engine already
  holds, the id the Routine prompt states and the session passes to
  the sit. `--tools \"\"` turns every built-in tool off, so the run
  sees the Waymark tools and nothing else. The prompt is the FIRST
  argument, whole and unquoted — it is the run's entire payload and
  the server never cuts it."
  ([cfg routine id prompt-text]
   (fire-argv cfg routine id prompt-text (:mcp cfg)))
  ([cfg routine id prompt-text door]
  ;; THE PROMPT COMES FIRST, right behind `-p`, and not last. Both
  ;; `--mcp-config` and `--allowedTools` are VARIADIC in Claude Code —
  ;; `<configs...>` and `<tools...>` — so each one eats every argument
  ;; that follows it. A prompt appended at the end is read as one more
  ;; allowed tool, the session is left with no prompt at all, and it
  ;; waits three seconds on a stdin nobody writes before it exits:
  ;;   Error: Input must be provided either through stdin or as a
  ;;   prompt argument when using --print
  ;; Ahead of both flags it is the positional the parser expects.
  (-> [(:claude cfg) "-p" (str prompt-text)
       "--session-id" (str id)
       "--model" (:model routine)
       "--output-format" "json"
       "--strict-mcp-config"
       "--mcp-config" (.getPath (runs/mcp-file (:runs-dir cfg) id))
       "--tools" ""
       "--allowedTools"]
      ;; the tools of the door this run's mcp.json names
      (into (config/run-allowed-tools cfg door)))))

(def run-env
  "What the server adds to a run's environment (R-5.4): tool search off,
  so the Waymark tools load up front and no ToolSearch is needed."
  {"ENABLE_TOOL_SEARCH" "false"})

(defn machine-claude-token
  "The machine's own Claude login, from a secret and not a shell (ticket
  9e817a98): a long-lived token from `claude setup-token`, read from the
  file LOCALFIRE_CLAUDE_TOKEN_FILE names, or else from
  LOCALFIRE_CLAUDE_TOKEN, as each run and each probe starts, so a
  rotated secret is taken up without a restart. nil when neither holds
  one, and the run keeps whatever login its environment has."
  []
  (or (when-let [f (some-> (System/getenv "LOCALFIRE_CLAUDE_TOKEN_FILE") not-empty)]
        (let [file (io/file f)]
          (when (.isFile file)
            (some-> (slurp file) str/trim not-empty))))
      (some-> (System/getenv "LOCALFIRE_CLAUDE_TOKEN") str/trim not-empty)))

(defn machine-token-env
  "What a machine run's environment adds for the machine's token: its
  CLAUDE_CODE_OAUTH_TOKEN, or nothing when there is no token."
  [token]
  (if token {"CLAUDE_CODE_OAUTH_TOKEN" token} {}))

(defn person-env
  "A person's run (R-12.8): run-env, their own token, and a config
  directory of the run's own, so two persons' runs share no login and
  no config. A nil drops the variable from the inherited environment,
  so the machine's own login never stands in."
  [runs-dir id claude-token]
  (assoc run-env
         "CLAUDE_CODE_OAUTH_TOKEN" claude-token
         "CLAUDE_CONFIG_DIR"       (.getPath (runs/claude-config-dir runs-dir id))
         "ANTHROPIC_API_KEY"       nil
         "ANTHROPIC_AUTH_TOKEN"    nil))

(defn usage-exhausted
  "R-12.9: whether a failed run's output says the person's Claude usage
  ran out → the seconds until it resets, where the CLI names the time
  (`…limit reached|<epoch seconds>`), an hour where it does not, or nil
  for a run that failed for another reason."
  [out now-ms]
  (let [s (str out)]
    (when (re-find #"(?i)usage limit|limit reached" s)
      (if-let [[_ epoch] (re-find #"\|(\d{10})\b" s)]
        (max 1 (- (Long/parseLong epoch) (quot (long now-ms) 1000)))
        3600))))

(defn- log-run!
  "One line per fire (R-7.3): the routine, the run, the status. Not the
  token, not the argument vector, not the text."
  [routine id status]
  (println (str "localfire run routine=" routine " id=" id
                " status=" (name status))))

;; ── the sitting's close (R-5.6) ───────────────────────────────────────
;;
;; A run's own Stop hook closes its sitting. A run the server marks lost
;; never reached that Stop, and a run whose process ended may not have —
;; killed, crashed, out of turns. So for both the server runs the copied
;; place's hook in its `close-run` mode, from outside the run. The hook
;; finds the sitting in the transcript and takes a sitting already closed
;; as success, so a second close is harmless.

(defn claude-home
  "Where Claude Code keeps its transcripts, as the hook sees them: the
  config's `:claude-home` when a `:claude` wrapper runs the sessions
  somewhere else, or else the HOME the runs inherit from this process."
  ([] (claude-home nil))
  ([cfg]
   (or (:claude-home cfg)
       (System/getenv "HOME") (System/getProperty "user.home"))))

(defn closed-line?
  "Whether a close's exit and output say the sitting is closed: exit 0
  and a status line of `closed <sitting>` or `already-closed <sitting>`."
  [exit out]
  (and (= 0 exit)
       (some? (re-find #"^(already-)?closed \S" (str/trim (str out))))))

(defn close-sitting!
  "Run the place's `sitting-close.sh close-run` for run `id` with `note`,
  record its answer in `run.edn`, and log one line. → the hook's status
  line."
  [state id note]
  (let [cfg      (:config state)
        runs-dir (:runs-dir cfg)
        hook     (runs/hook-file runs-dir id)
        ;; a person's run kept its transcript under its own config (§12)
        own      (runs/claude-config-dir runs-dir id)
        home     (if (.isDirectory own) (.getParentFile own) (claude-home cfg))
        input    (json/write-value-as-string
                  {:session_id      (str id)
                   :transcript_path (.getPath (runs/transcript-file home runs-dir id))})
        {:keys [exit out]}
        (if-not (.isFile hook)
          {:exit nil :out "failed (none): the run's place has no sitting-close.sh"}
          ;; :hook-via prefixes the argv, as :claude does for a run, so
          ;; the hook runs on the side of the wrapper the run ran on
          (try ((:closer state) (into (vec (:hook-via cfg))
                                      [(.getPath hook) "close-run" note])
                                (runs/place-dir runs-dir id) input)
               (catch Exception e
                 {:exit nil :out (str "failed (none): " (ex-message e))})))
        line     (if (str/blank? out)
                   (str "failed (none): the hook answered nothing, exit " exit)
                   out)]
    ;; closed only on the hook's word for it. close-run prints "closed
    ;; <sitting>" or "already-closed <sitting>" and exits 0 only then; a
    ;; hook older than close-run falls through to another mode, prints
    ;; nothing and exits 0 too, having closed nothing (R-5.6)
    (runs/note-close! runs-dir id line (closed-line? exit out))
    (println (str "localfire close id=" id " " line))
    line))

(defn close-lost!
  "At startup: close the sitting of every `lost` run whose close has not
  succeeded yet. → the number of closes it tried."
  [state]
  (count (mapv (fn [rec]
                 (close-sitting! state (:id rec)
                                 (str "localfire lost this run at " (:ended-at rec)
                                      " (restart)")))
               (runs/lost-unclosed (:runs-dir (:config state))))))

(defn execute-run!
  "Start the process, drain it, wait for it, record it.

  The two drains are threads of their own because a process whose pipe
  fills and is not read stops, and `claude -p` writes its whole result
  JSON at the end. R-5.5 is the `nil` from `await-exit`: signal, wait ten
  seconds, then destroy, and the record says `killed`.

  → the final record."
  [state {:keys [id argv dir env max-run-seconds]}]
  (let [cfg      (:config state)
        runs-dir (:runs-dir cfg)
        handle   (spawn/start (:spawner state) argv dir (or env {}))
        drain    (fn [in f] (future (try (io/copy in f) (catch Exception _ nil))))
        d-out    (drain (spawn/stdout handle) (runs/stdout-file runs-dir id))
        d-err    (drain (spawn/stderr handle) (runs/stderr-file runs-dir id))
        first-wait (spawn/await-exit handle (* 1000 (long max-run-seconds)))
        [status exit]
        (if (some? first-wait)
          [(if (zero? (long first-wait)) :done :failed) first-wait]
          (do (spawn/destroy handle)
              (if-let [e (spawn/await-exit handle 10000)]
                [:killed e]
                (do (spawn/destroy-forcibly handle)
                    [:killed (spawn/await-exit handle 10000)]))))]
    (deref d-out 5000 nil)
    (deref d-err 5000 nil)
    (runs/finish! cfg id status exit)))

(defn- start-run!
  "R-5.2: the run goes on a thread of its own, after the answer is
  decided. Whatever happens to it, the routine's slot comes back. A
  person's run carries their token in its environment only (R-12.8),
  and one that ran out of usage holds the routine's fires off until it
  resets (R-12.9)."
  [state {:keys [id routine text claude-token door]}]
  (let [cfg      (:config state)
        runs-dir (:runs-dir cfg)
        nm       (:name routine)]
    (future
      (try
        (let [argv (fire-argv cfg routine id
                              (prompt/compose (:prompt routine) text id)
                              (or door (:mcp cfg)))
              env  (if claude-token
                     (do (.mkdirs (runs/claude-config-dir runs-dir id))
                         (person-env runs-dir id claude-token))
                     (merge run-env (machine-token-env (machine-claude-token))))
              rec  (execute-run! state
                                 {:id id
                                  :argv argv
                                  :env env
                                  :dir (runs/place-dir runs-dir id)
                                  :max-run-seconds (:max-run-seconds routine)})]
          (log-run! nm id (:status rec))
          (when (and claude-token (not= :done (:status rec)))
            (when-let [s (usage-exhausted
                          (str (runs/slurp-file (runs/stdout-file runs-dir id))
                               (runs/tail (runs/stderr-file runs-dir id) 4000))
                          (System/currentTimeMillis))]
              (swap! (:exhausted state) assoc nm
                     (+ (System/currentTimeMillis) (* 1000 (long s))))))
          (try (close-sitting! state id "localfire saw the run exit")
               (catch Exception e
                 (binding [*out* *err*]
                   (println (str "localfire close id=" id " failed: " (ex-message e)))))))
        (catch Throwable t
          (runs/finish! cfg id :failed nil)
          (binding [*out* *err*]
            (println (str "localfire run routine=" nm " id=" id
                          " status=failed: " (ex-message t))))
          (log-run! nm id :failed))
        (finally
          (release! (:running state) nm id))))))

;; ── the credential (R-4.6) ────────────────────────────────────────────────
;;
;; A run reaches the engine with the person's stored OAuth credential
;; for the MCP door (R-8.2), and runs claude on the machine's own login.
;; When either expires, every run fails before its sit: the fire is
;; answered 200, a run is spent, and no sitting opens. So the server
;; probes both on a timer — one headless session that calls one cheap
;; Waymark read and exits — and while the probe fails, a fire answers
;; 429 with `Retry-After` the seconds until the next probe. The engine
;; reads 429 as throttled: its pool skips this link until then and
;; fires the next one, a cloud Routine.

(def probe-pass-word
  "What the probe answers first when the read answered, followed by
  the answer's `principal` as JSON."
  "CREDENTIAL-OK")

(def probe-not-delegate
  "The detail when the door answered, but not to a delegate's token."
  (str "The door answered, but not as a person's tool: "
       "add this client to WAYMARK10_OIDC_DELEGATE_CLIENTS, or, behind "
       "a proxy that states the principal, send X-Waymark-Acts-For."))

(def ^:private probe-timeout-ms 120000)

(defn probe-dir ^java.io.File [runs-dir] (io/file (str runs-dir) "check"))
(defn probe-mcp-file ^java.io.File [runs-dir] (io/file (probe-dir runs-dir) "mcp.json"))

(defn probe-tool
  "The one tool the probe may call: the engine's cheapest read."
  [cfg]
  (str "mcp__" (:name (config/probe-mcp cfg)) "__waymark_discover"))

(defn probe-argv
  "The probe's argument vector. The prompt comes first for the reason
  `fire-argv` gives, and the mcp.json has a run's shape, so the probe
  reaches the door exactly as a run does."
  [cfg]
  (let [tool (probe-tool cfg)]
    [(:claude cfg) "-p"
     (str "Call the tool " tool " once. If it answers, reply with the "
          "word " probe-pass-word ", one space, and then the value of "
          "its `principal` field as compact JSON (null when it has "
          "none), and nothing else. If it fails or is not available, "
          "reply with one sentence that says why.")
     "--output-format" "json"
     "--strict-mcp-config"
     "--mcp-config" (.getPath (probe-mcp-file (:runs-dir cfg)))
     "--allowedTools" tool]))

(defn- clip [s]
  (let [s (str/trim (str s))]
    (if (> (count s) 300) (str (subs s 0 300) "…") s)))

(defn delegate-principal?
  "Whether discover's `principal` is a delegate's: an agent acting for a
  person, which is what `waymark_sit` asks of a seat key's session. An
  engine that shows `acts_for` answers it outright — the token a tool
  mints for a person (waymark10.server.oidc, THE DELEGATE) and the
  `X-Waymark-Acts-For` a proxy in front of a local engine states alike.
  An engine older than that field shows no acts-for, so for it this
  reads what the OIDC delegate's id shows: `delegate-id`'s
  `<client>:<sub>`."
  [p]
  (and (map? p)
       (= "agent" (:type p))
       (or (not (str/blank? (str (:acts_for p ""))))
           (str/includes? (str (:id p)) ":"))))

(defn- said-principal
  "The principal after the pass word → a value, or ::none when the
  result does not start with the pass word."
  [result]
  (let [s (str/trim (str result))]
    (if (str/starts-with? s probe-pass-word)
      (try (json/read-value (subs s (count probe-pass-word))
                            json/keyword-keys-object-mapper)
           (catch Exception _ nil))
      ::none)))

(defn judge-probe
  "One probe's exit and output → `{:ok :detail}`. It passes only when
  the process exited 0, its result is not an error, it said the pass
  word, and the principal after it is a delegate's: a door that
  answers a non-delegate token lets no seat sit."
  [exit stdout stderr]
  (let [r    (try (json/read-value (str stdout) json/keyword-keys-object-mapper)
                  (catch Exception _ nil))
        res  (when (map? r) (:result r))
        said (some-> res clip not-empty)
        p    (said-principal res)]
    (cond
      (nil? exit)
      {:ok false :detail "The probe did not end within two minutes."}

      (and (zero? (long exit)) (not (:is_error r)) (not= ::none p))
      (if (delegate-principal? p)
        {:ok true :detail "The probe called the MCP door, and it answered as a person's tool."}
        {:ok false :detail probe-not-delegate})

      :else
      {:ok false :detail (or said
                             (not-empty (clip stderr))
                             (str "The probe exited " exit "."))})))

;; Claude's own login (ticket 454ca031). The door probe above runs claude
;; too, so when it fails it cannot say which of the two lapsed, and a
;; pulled fire on the `:pull` map's own door never goes near the
;; top-level door at all. So the login is probed apart, in a session
;; with no MCP door, and every fire the machine's login runs is gated on
;; it; the door probe gates only the fires that run on the top-level door.

(def login-pass-word
  "What the login probe answers when claude itself answered."
  "LOGIN-OK")

(defn login-mcp-file
  "The login probe's mcp.json: no server at all."
  ^java.io.File [runs-dir]
  (io/file (probe-dir runs-dir) "login-mcp.json"))

(defn login-argv
  "The login probe's argument vector: one prompt, no MCP door and no
  tool, so only Claude's own login can fail it."
  [cfg]
  [(:claude cfg) "-p"
   (str "Reply with the word " login-pass-word " and nothing else.")
   "--output-format" "json"
   "--strict-mcp-config"
   "--mcp-config" (.getPath (login-mcp-file (:runs-dir cfg)))])

(defn judge-login
  "One login probe's exit and output → `{:ok :detail}`. It passes only
  when the process exited 0, its result is not an error, and it said
  the pass word."
  [exit stdout stderr]
  (let [r    (try (json/read-value (str stdout) json/keyword-keys-object-mapper)
                  (catch Exception _ nil))
        res  (when (map? r) (:result r))
        said (some-> res clip not-empty)]
    (cond
      (nil? exit)
      {:ok false :detail "The login probe did not end within two minutes."}

      (and (zero? (long exit)) (not (:is_error r))
           (str/starts-with? (str/trim (str res)) login-pass-word))
      {:ok true :detail "Claude answered on this machine's login."}

      :else
      {:ok false :detail (or said
                             (not-empty (clip stderr))
                             (str "The login probe exited " exit "."))})))

(defn- spawn-probe!
  "Run one probe's `argv` through the spawner and `judge` its exit and
  output → `{:ok :detail}`. It never throws."
  [cfg spawner argv judge]
  (try
    (let [h   (spawn/start spawner argv (probe-dir (:runs-dir cfg))
                           (machine-token-env (machine-claude-token)))
          out (future (try (slurp (spawn/stdout h)) (catch Exception _ "")))
          err (future (try (slurp (spawn/stderr h)) (catch Exception _ "")))
          ex  (spawn/await-exit h probe-timeout-ms)]
      (when (nil? ex)
        (spawn/destroy-forcibly h)
        (spawn/await-exit h 10000))
      (judge ex (deref out 5000 "") (deref err 5000 "")))
    (catch Throwable t
      {:ok false :detail (str "The probe could not start: " (ex-message t))})))

(defn- probe!
  "Run one door probe through the spawner → `{:ok :detail}`. It never throws."
  [cfg spawner]
  (try
    (.mkdirs (probe-dir (:runs-dir cfg)))
    (runs/write-mcp! (probe-mcp-file (:runs-dir cfg)) (config/probe-mcp cfg))
    (spawn-probe! cfg spawner (probe-argv cfg) judge-probe)
    (catch Throwable t
      {:ok false :detail (str "The probe could not start: " (ex-message t))})))

(defn- login-probe!
  "Run one login probe through the spawner → `{:ok :detail}`. It never throws."
  [cfg spawner]
  (try
    (.mkdirs (probe-dir (:runs-dir cfg)))
    (spit (login-mcp-file (:runs-dir cfg)) "{\"mcpServers\":{}}")
    (spawn-probe! cfg spawner (login-argv cfg) judge-login)
    (catch Throwable t
      {:ok false :detail (str "The probe could not start: " (ex-message t))})))

(defn- credential-initial
  "Before any check. A server that does not check calls its credential
  good, so the fire judges as it always did."
  []
  (atom {:ok true :checked-at nil :next-at nil
         :detail "The credential has not been checked."
         :login {:ok true :checked-at nil
                 :detail "Claude's login has not been checked."}}))

(def backoff-first-seconds
  "The wait before the check after a first failed one. A failure is most
  often a blip — the engine mid-deploy — so the check comes back soon,
  and the fire's 429 says so, rather than throttling for `:check-seconds`."
  30)

(defn next-check-seconds
  "The seconds to the next scheduled check after `failures` failed
  checks in a row: `check-seconds` after a pass, else 30, 60, 120, 240
  … doubled per failure and capped at `check-seconds`."
  [check-seconds failures]
  (let [cs (long check-seconds)
        n  (long failures)]
    (if (zero? n)
      cs
      (min cs (* (long backoff-first-seconds) (bit-shift-left 1 (min 20 (dec n))))))))

(defn failure-kind
  "A failed probe's detail → \"transient\" when the door was unreachable,
  timed out or answered 5xx, else \"refused\" (the credential itself was
  turned away). Both back off alike; the log line says which."
  [detail]
  (if (re-find #"(?i)did not end|could not start|unreachable|no available server|connection (refused|reset)|could not connect|timed? ?out|\b5\d\d\b"
               (str detail))
    "transient"
    "refused"))

(def no-door-detail
  "The credential's sentence on a localfire with no top-level `:mcp`
  (ticket 36bc6a76): there is no door to probe, and each pull entry's
  door is judged by that entry's own check under `pulls`."
  "This localfire has no top-level :mcp, so there is no top-level door to probe; each :pull entry's door is judged under pulls.")

(defn check-credential!
  "Probe the door and Claude's login now and record the door's
  `{ok, checked_at, detail}` on the state's `:credential`, the login's
  under its `:login`, with `:failures` the checks in a row either failed.
  `:scheduled?` says the timer ran it, so it records `:next-in`, the
  seconds to the next check (`next-check-seconds`), and `:next-at`.
  With no top-level `:mcp` no door probe is spawned: the credential is
  ok with `no-door-detail` (ticket 36bc6a76).
  → the credential's state."
  [{:keys [config spawner credential]} {:keys [scheduled?]}]
  (locking credential
    (let [r   (if (some? (:mcp config))
                (probe! config spawner)
                {:ok true :detail no-door-detail})
          l   (login-probe! config spawner)
          ok? (and (:ok r) (:ok l))
          now (runs/now-iso)
          c (swap! credential
                   (fn [c]
                     (let [fails (if ok? 0 (inc (long (or (:failures c) 0))))
                           secs  (next-check-seconds (:check-seconds config) fails)]
                       (cond-> (merge c r {:checked-at now :failures fails
                                           :login (assoc l :checked-at now)})
                         scheduled?
                         (assoc :next-in secs
                                :next-at (+ (System/currentTimeMillis) (* 1000 secs)))))))]
      (println (str "localfire check ok=" (:ok r) " login=" (:ok l)
                    (when-not ok?
                      (str " (" (failure-kind (:detail (if (:ok l) r l))) ")"))
                    (when scheduled? (str " next in " (:next-in c) "s"))))
      c)))

(defn- retry-after-seconds
  "The seconds until the next check, at least one; 60 when no check is
  scheduled."
  [c]
  (if-let [n (:next-at c)]
    (max 1 (long (Math/ceil (/ (- (long n) (System/currentTimeMillis)) 1000.0))))
    60))

(defn- credential-view
  "The credential as `/healthz` and `/check` answer it."
  [c]
  {:ok (boolean (:ok c)) :checked_at (:checked-at c) :detail (:detail c)})

(defn- login-view
  "Claude's login as `/healthz` and `/check` answer it."
  [c]
  (let [l (:login c)]
    {:ok (boolean (:ok l)) :checked_at (:checked-at l) :detail (:detail l)}))

(defn- pull-view
  "The pull link as `/healthz` answers it: its door, and the checks its
  fires are gated on — the login alone when it runs on a door of its own."
  [cfg]
  (when-let [p (:pull cfg)]
    (let [own? (some? (:mcp p))]
      {:link_id  (:link-id p)
       :door     (get-in (if own? p cfg) [:mcp :name])
       :gated_on (if own? ["login"] ["login" "credential"])})))

(defn- pulls-view
  "Each pull link's credential as `/healthz` answers it, apart from the
  top-level door's (ticket 83469a25): what the pull loop last heard from
  its engine about the link's token."
  [state]
  (vec (for [[id p] (sort-by key (some-> (:pulls state) deref))]
         {:link_id id :engine_url (:engine-url p) :ok (boolean (:ok p))
          :checked_at (:checked-at p) :detail (:detail p)})))

(defn- healthy?
  "The top-level `ok` of `/healthz` and `/check`, from the routes that
  exist (ticket 36bc6a76): with a top-level `:mcp`, its door's
  credential and the login; with none, the login and at least one
  `:pull` entry whose engine took its link's token."
  [state c l]
  (boolean
   (and (:ok l)
        (if (some? (get-in state [:config :mcp]))
          (:ok c)
          (some :ok (pulls-view state))))))

(defn- start-check-timer!
  "Check on a daemon thread of its own, `first-seconds` from now; each
  check schedules the next `:next-in` seconds out, so a failure is
  re-checked on the backoff and a pass waits `:check-seconds`."
  ^ScheduledExecutorService [state first-seconds]
  (let [secs (long (get-in state [:config :check-seconds]))
        ^ScheduledExecutorService ex
        (Executors/newSingleThreadScheduledExecutor
         (reify ThreadFactory
           (newThread [_ r]
             (doto (Thread. ^Runnable r "localfire-check")
               (.setDaemon true)))))]
    (letfn [(tick []
              (let [c (try (check-credential! state {:scheduled? true})
                           (catch Throwable _ nil))]
                (schedule (or (:next-in c) secs))))
            (schedule [s]
              (try (.schedule ex ^Runnable tick (long s) TimeUnit/SECONDS)
                   (catch RejectedExecutionException _ nil)))]
      (schedule first-seconds))
    ex))

;; ── the body (R-4.5) ────────────────────────────────────────────────

(defn- read-json-object
  "The fire's body. The engine sends `{\"text\": …}` or `{}`. Anything
  that is not a JSON object is `::bad`, which R-4.5 answers 422 with
  one sentence; a body with no bytes at all is read as `{}`, because a
  fire with no text is a fire."
  [req]
  (let [s (some-> (:body req) slurp)]
    (if (str/blank? s)
      {}
      (let [v (try (json/read-value s json/keyword-keys-object-mapper)
                   (catch Exception _ ::bad))]
        (if (map? v) v ::bad)))))

;; ── the routes (R-4.4) ──────────────────────────────────────────────

(defn- routine-of
  "The routine `nm` names: one in the config, or a person's (§12) when
  sign-in is on, run as the config's `:person-routine`."
  [state nm]
  (or (config/routine (:config state) nm)
      (when (and (:people state) (people/person-routine? nm))
        (assoc (get-in state [:config :person-routine]) :name (str nm) :person? true))))

(defn- exhausted-seconds
  "The seconds until a person's routine's usage resets, or nil."
  [state nm]
  (when-let [until (get @(:exhausted state) (str nm))]
    (let [s (quot (- (long until) (System/currentTimeMillis)) 1000)]
      (when (pos? s) s))))

(defn- own-door?
  "Whether a fire's run reaches a door other than the top-level one: a
  pulled fire, when the `:pull` map names its own `:mcp`. That run
  presents the pull link's credential, not the top-level door's sign-in
  the probe checks (ticket 83469a25)."
  [cfg pulled?]
  (boolean (and pulled? (get-in cfg [:pull :mcp]))))

(defn fire!
  "One fire's judgment after the bearer (R-5.1) and its start (R-5.2),
  whichever way it came: pushed to `/fire` or pulled from the engine
  (§13). `text-fn` gives the fire's text, or `::bad` for a body that is
  not a JSON object; it is called only once a slot is held. `:pulled?`
  in `opts` says the fire was pulled, so its run reaches the `:pull`
  map's own door when the config names one; `:pull` names the pull map
  it came through, so it reaches that engine's door (R-13.7).
  → {:status 200 :id :url}, or {:status :detail} with `:retry-after`
  on a 429."
  ([state nm text-fn] (fire! state nm text-fn {}))
  ([state nm text-fn {:keys [pulled? pull]}]
  (let [cfg      (:config state)
        runs-dir (:runs-dir cfg)
        door     (config/run-mcp cfg pulled? pull)
        routine  (routine-of state nm)
        ;; first-run R-5.5: a solo localfire's routines run under its one
        ;; stored token, as a person's routine runs under theirs
        solo?    (and (some? routine) (some? (:solo (:people state))))
        person?  (or (:person? routine) solo?)
        claude   (cond (:person? routine) (people/routine-token (:people state) nm)
                       solo?              (people/solo-token (:people state)))]
    ;; R-5.1: this order, and stop at the first that holds
    (cond
      (nil? routine)
      {:status 404 :detail "No routine of that name is on this server."}

      ;; R-13.7: a localfire with no top-level :mcp runs pulled fires only
      (nil? door)
      {:status 400 :detail "This server has no :mcp door for a pushed fire; it runs only the fires it pulls."}

      ;; R-12.8: no stored token, or a revoked one, is no live routine
      (and person? (nil? claude))
      {:status 401 :detail "No Claude token is stored for this person's routine."}

      (runs/paused? runs-dir nm)
      {:status 400 :detail "The routine is paused on this server."}

      ;; R-12.9: the person's own usage ran out; it resets on its own
      (and person? (exhausted-seconds state nm))
      (let [s (exhausted-seconds state nm)]
        {:status 429 :retry-after s
         :detail (str "This person's Claude usage is exhausted. Try again after " s " seconds.")})

      ;; R-4.6: throttled, so the engine's pool falls back until then.
      ;; The machine's credential is not a person's routine's (R-12.8),
      ;; and the top-level door's sign-in is not the one a pulled run on
      ;; the pull's own door uses (ticket 83469a25).
      (and (not person?) (not (own-door? cfg pulled?))
           (not (:ok @(:credential state))))
      (let [c @(:credential state)
            s (retry-after-seconds c)]
        ;; `:signed-out` names the door, so the engine's row can say the
        ;; runner is signed out rather than busy (ticket c56021e7)
        {:status 429 :retry-after s
         :signed-out (or (get-in cfg [:mcp :name]) (:name door))
         :detail (str "The credential check failed: " (:detail c)
                      " Try again after " s " seconds.")})

      ;; ticket 454ca031: every fire the machine's login runs, pushed or
      ;; pulled, on whichever door, waits on Claude's own login
      (and (not person?) (not (:ok (:login @(:credential state)))))
      (let [c @(:credential state)
            s (retry-after-seconds c)]
        {:status 429 :retry-after s
         :signed-out "Claude"
         :detail (str "Claude's login check failed: " (:detail (:login c))
                      " Try again after " s " seconds.")})

      :else
      (let [id (str (UUID/randomUUID))]
        (if-not (claim! (:running state) nm id (:max-concurrent routine))
          {:status 429 :retry-after 60
           :detail "The routine has no free run. Try again after 60 seconds."}
          (let [text (text-fn)]
            (if (= ::bad text)
              (do (release! (:running state) nm id)
                  {:status 422 :detail "The fire body must be a JSON object."})
              (try
                ;; the record exists before the answer, so the URL the
                ;; engine is about to write onto the row already opens
                (runs/begin! cfg {:id id :routine nm :model (:model routine)
                                  :fire-text (prompt/redact-key text)
                                  :mcp door})
                (start-run! state {:id id :routine routine :text text
                                   :claude-token claude :door door})
                {:status 200 :id id :url (config/run-url cfg id)}
                (catch Throwable t
                  (release! (:running state) nm id)
                  {:status 500 :detail (str "The run could not be prepared: "
                                            (ex-message t))}))))))))))

(defn- handle-fire [state nm req]
  (if-not (fire-token-ok? state nm req)
    (refusal 401 "The bearer token is not this server's token.")
    (let [{:keys [status id url detail retry-after signed-out]}
          (fire! state nm #(let [body (read-json-object req)]
                             (if (= ::bad body)
                               ::bad
                               (some-> (:text body) str not-empty))))]
      (cond
        (= 200 status) (json-resp 200 {:type "routine_fire"
                                       :claude_code_session_id id
                                       :claude_code_session_url url})
        signed-out     (json-resp status {:detail detail :signed_out signed-out}
                                  {"Retry-After" (str retry-after)})
        retry-after    (refusal status detail {"Retry-After" (str retry-after)})
        :else          (refusal status detail)))))

(defn- handle-pause [state nm req pause?]
  (let [cfg (:config state)]
    (cond
      (not (token-ok? state req))
      (refusal 401 "The bearer token is not this server's token.")

      (nil? (config/routine cfg nm))
      (refusal 404 "No routine of that name is on this server.")

      :else
      (do (if pause?
            (runs/pause! (:runs-dir cfg) nm)
            (runs/resume! (:runs-dir cfg) nm))
          (json-resp 200 {:routine nm :paused (boolean pause?)})))))

(defn- handle-run-page [state id]
  (let [runs-dir (get-in state [:config :runs-dir])]
    (if-let [rec (runs/read-run-edn runs-dir id)]
      (html-resp
       (page/run-page {:id id
                       :run rec
                       :fire-text   (runs/slurp-file (runs/fire-file runs-dir id))
                       :stdout-text (runs/slurp-file (runs/stdout-file runs-dir id))
                       :stderr-tail (runs/tail (runs/stderr-file runs-dir id) 4000)}))
      (html-resp 404 (page/not-found-page id)))))

(defn handler [state]
  (fn [req]
    (let [parts  (vec (remove str/blank? (str/split (str (:uri req)) #"/")))
          method (:request-method req)]
      (cond
        (and (= :post method) (= 2 (count parts)) (= "fire" (first parts)))
        (handle-fire state (second parts) req)

        (and (= :post method) (= 3 (count parts))
             (= "routines" (first parts)) (= "pause" (nth parts 2)))
        (handle-pause state (second parts) req true)

        (and (= :post method) (= 3 (count parts))
             (= "routines" (first parts)) (= "resume" (nth parts 2)))
        (handle-pause state (second parts) req false)

        ;; the run pages carry no bearer check: they hold no secret
        ;; (R-7.3) and the engine's row links to them for a browser
        (and (= :get method) (= 2 (count parts)) (= "runs" (first parts)))
        (handle-run-page state (second parts))

        (and (= :get method) (= 1 (count parts)) (= "runs" (first parts)))
        (html-resp (page/runs-page (runs/list-runs (get-in state [:config :runs-dir]))))

        (and (= :get method) (= ["healthz"] parts))
        (let [cs @(:credential state)
              c  (credential-view cs)
              l  (login-view cs)
              ok (healthy? state c l)]
          (json-resp (if ok 200 503)
                     (cond-> {:ok ok
                              :routines (vec (sort (keys (get-in state [:config :routines]))))
                              :credential c
                              :login l
                              :pulls (pulls-view state)}
                       (:pull (:config state)) (assoc :pull (pull-view (:config state))))))

        (and (= :post method) (= ["check"] parts))
        (if-not (token-ok? state req)
          (refusal 401 "The bearer token is not this server's token.")
          (let [cs (check-credential! state {})
                c  (credential-view cs)
                l  (login-view cs)
                ok (healthy? state c l)]
            (json-resp (if ok 200 503) (assoc c :ok ok :login l))))

        :else
        ;; the sign-in routes (§12) exist only with :oidc in the config
        (or (some-> (:people state) (people/handle (get-in state [:config :public-url]) req))
            (refusal 404 "No route of this server answers that path."))))))

;; ── standing and stopping ───────────────────────────────────────────

(defn start!
  "Stand the server up. `:spawner` is the seam (R-9.1): the tests give
  a fake, and `main` gives the real one. `:check?` runs the credential
  check (R-4.6) once now and then on its timer. → the state, with
  `:port`, which is the bound port even when the config asked for 0.
  `:closer` is the sitting's close seam, `spawn/run-to-end` by default;
  the lost runs' sittings are closed on a thread of their own, and
  `:closing` is that thread's future → the number it tried (R-5.6).
  `:sign-in` is {:key :secret :exchange} for `people/init` (§12)."
  [{:keys [config token spawner closer check? sign-in]}]
  (let [state {:people     (people/init config sign-in)
               :config     config
               :token      token
               :spawner    (or spawner (spawn/process-spawner))
               :closer     (or closer spawn/run-to-end)
               :running    (atom {})
               :exhausted  (atom {})
               :credential (credential-initial)
               ;; link id → what its pull loop last heard of its token
               :pulls      (atom {})}
        closing (future
                  (try (close-lost! state)
                       (catch Throwable t
                         (binding [*out* *err*]
                           (println (str "localfire close of the lost runs failed: "
                                         (ex-message t))))
                         0)))
        timer (when check?
                (start-check-timer! state
                                    (:next-in (check-credential! state {:scheduled? true}))))
        srv   (hk/run-server (handler state)
                             {:port (:port config)
                              :legacy-return-value? false})]
    (assoc state :http srv :port (hk/server-port srv) :check-timer timer
                 :closing closing)))

(defn stop!
  "Stop the server. The runs in flight are not waited on; the next
  start records them `lost` (R-5.6)."
  [state]
  (when-let [^ExecutorService t (:check-timer state)]
    (.shutdownNow t))
  (when-let [srv (:http state)]
    (hk/server-stop! srv {:timeout 100})))
