(ns localfire.server-test
  "The routes and the fire (R-4.4, §5), from the outside, over the
  loopback.

  What this suite proves, in the spec's own order: the judgment of
  R-5.1 happens in that order and stops at the first that holds, and
  each refusal carries one sentence in `detail`; the 200 of R-5.2 has
  exactly the three fields the engine reads and is answered without
  waiting on the process; a body that is not a JSON object is 422
  (R-4.5); the argument vector is the one of R-5.4; the run directory
  is the place copied, with the hook still executable (R-5.3, R-8.4);
  and a pause is a file, so it survives a restart (R-4.4).

  No database, no network beyond the loopback, no `claude` binary: the
  spawner is the seam (R-9.1) and the fake here records the argument
  vector and the directory, writes a canned `stdout.json`, and ends
  when it is told to."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [localfire.config :as config]
            [localfire.runs :as runs]
            [localfire.server :as server]
            [localfire.spawn :as spawn])
  (:import [java.io File]
           [java.net ServerSocket URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time Duration]))

;; ── the world ───────────────────────────────────────────────────────

(def canned-stdout
  (json/write-value-as-string
   {"type" "result" "num_turns" 3 "total_cost_usd" 0.1234
    "usage" {"input_tokens" 11 "output_tokens" 22
             "cache_creation_input_tokens" 33 "cache_read_input_tokens" 44}
    "modelUsage" {"claude-sonnet-4-5" {"inputTokens" 11}}}))

(defn fake-spawner
  "The seam's fake (R-9.1). `:calls` collects one map per start;
  `:gate` is a promise the process waits on, so a test can hold a
  routine's only slot open and ask for the 429."
  [{:keys [calls gate stdout exit]}]
  (reify spawn/Spawner
    (start [_ argv dir env]
      (swap! calls conj {:argv (vec argv) :dir (str dir) :env env})
      (let [done (promise)]
        (future (when gate @gate) (deliver done (or exit 0)))
        (reify spawn/Handle
          (stdout [_] (io/input-stream (.getBytes ^String (or stdout canned-stdout) "UTF-8")))
          (stderr [_] (io/input-stream (.getBytes "fake stderr\n" "UTF-8")))
          (await-exit [_ ms] (deref done ms nil))
          (destroy [_] (deliver done 143))
          (destroy-forcibly [_] (deliver done 137)))))))

(defn fake-closer
  "The close's seam faked (R-5.6): `closes` collects one map per call,
  the hook's stdin read back as JSON, and every close succeeds."
  [closes]
  (fn [argv dir input]
    (swap! closes conj {:argv (vec argv) :dir (str dir)
                        :input (json/read-value input)})
    {:exit 0 :out "closed sitting-1"}))

(defn tmpdir ^File [prefix]
  (.toFile (Files/createTempDirectory (str prefix) (make-array FileAttribute 0))))

(defn make-place!
  "The place is four files (R-5.3, §3), and the hook is executable."
  ^File []
  (let [d (tmpdir "lf-place")]
    (spit (io/file d "CLAUDE.md") "# the seat's place\n")
    (spit (io/file d "inbox-feed.sh") "#!/bin/bash\nexit 0\n")
    (.mkdirs (io/file d ".claude" "hooks"))
    (spit (io/file d ".claude" "settings.json") "{}\n")
    (let [h (io/file d ".claude" "hooks" "sitting-close.sh")]
      (spit h "#!/bin/bash\nexit 0\n")
      (.setExecutable h true false))
    d))

(defn free-port
  "An ephemeral port, taken and given back. The public URL must be
  known BEFORE the server stands, because it goes into every 200."
  []
  (with-open [s (ServerSocket. 0)] (.getLocalPort s)))

(defn make-config [{:keys [port place runs-dir routines hook-via claude-home]}]
  (config/normalize
   (cond-> {:port       port
            :public-url (str "http://127.0.0.1:" port)
            :place      (str place)
            :runs-dir   (str runs-dir)
            :mcp        {:url "http://127.0.0.1:9/mcp"}
            :routines   (or routines {"sonnet" {:model "claude-sonnet-4-5"}})}
     hook-via    (assoc :hook-via hook-via)
     claude-home (assoc :claude-home claude-home))))

(defn world
  "A server on an ephemeral port with a fake spawner. → the state,
  with `:base`, `:calls`, `:gate` and the two temporary directories."
  ([] (world {}))
  ([{:keys [routines runs-dir token gate exit]}]
   (let [place (make-place!)
         runs  (or runs-dir (tmpdir "lf-runs"))
         port  (free-port)
         calls (atom [])
         closes (atom [])
         cfg   (make-config {:port port :place place :runs-dir runs
                             :routines routines})
         st    (server/start! {:config  cfg
                               :token   (or token "the-token")
                               :spawner (fake-spawner {:calls calls :gate gate
                                                       :exit exit})
                               :closer  (fake-closer closes)})]
     (assoc st :base (str "http://127.0.0.1:" port)
            :place place :runs runs :calls calls :closes closes))))

;; ── a client ────────────────────────────────────────────────────────

(def ^:private http (HttpClient/newHttpClient))

(defn- answer [resp]
  {:status      (.statusCode resp)
   :body        (.body resp)
   :retry-after (some-> (.headers resp) (.firstValue "retry-after") (.orElse nil))
   :json        (try (json/read-value (.body resp) json/keyword-keys-object-mapper)
                     (catch Exception _ nil))})

(defn POST
  ([url token] (POST url token "{}"))
  ([url token body]
   (let [b (-> (HttpRequest/newBuilder (URI/create url))
               (.timeout (Duration/ofSeconds 10))
               (.header "content-type" "application/json")
               ;; the engine sends these two; the server ignores them (R-4.5)
               (.header "anthropic-beta" "experimental-cc-routine-2026-04-01")
               (.header "anthropic-version" "2023-06-01"))]
     (when token (.header b "authorization" (str "Bearer " token)))
     (answer (.send http (-> b (.POST (HttpRequest$BodyPublishers/ofString (str body)))
                             (.build))
                    (HttpResponse$BodyHandlers/ofString))))))

(defn GET [url]
  (answer (.send http (-> (HttpRequest/newBuilder (URI/create url))
                          (.timeout (Duration/ofSeconds 10))
                          (.GET) (.build))
                 (HttpResponse$BodyHandlers/ofString))))

(defn wait-for [pred]
  (loop [n 0]
    (cond (pred) true
          (> n 200) false
          :else (do (Thread/sleep 25) (recur (inc n))))))

;; ── the refusals, in the order of R-5.1 ─────────────────────────────

(deftest refuses-in-the-order-of-r-5-1
  (let [w (world {:routines {"sonnet" {:model "claude-sonnet-4-5"}}})]
    (try
      (testing "401 first: no bearer at all, and a wrong bearer"
        (doseq [r [(POST (str (:base w) "/fire/sonnet") nil)
                   (POST (str (:base w) "/fire/sonnet") "wrong")]]
          (is (= 401 (:status r)))
          (is (string? (get-in r [:json :detail])))
          (is (str/ends-with? (get-in r [:json :detail]) "."))))

      (testing "401 wins over 404: a wrong bearer on an unknown routine"
        (is (= 401 (:status (POST (str (:base w) "/fire/nobody") "wrong")))))

      (testing "404 next: the right bearer, no routine of that name"
        (let [r (POST (str (:base w) "/fire/nobody") "the-token")]
          (is (= 404 (:status r)))
          (is (= "No routine of that name is on this server."
                 (get-in r [:json :detail])))))

      (testing "400 next: the routine paused"
        (is (= 200 (:status (POST (str (:base w) "/routines/sonnet/pause") "the-token"))))
        (let [r (POST (str (:base w) "/fire/sonnet") "the-token")]
          (is (= 400 (:status r)))
          (is (= "The routine is paused on this server." (get-in r [:json :detail]))))

        (testing "404 still wins over 400 for an unknown routine"
          (is (= 404 (:status (POST (str (:base w) "/fire/nobody") "the-token")))))

        (testing "resume lets it fire again"
          (is (= {:routine "sonnet" :paused false}
                 (:json (POST (str (:base w) "/routines/sonnet/resume") "the-token"))))
          (is (= 200 (:status (POST (str (:base w) "/fire/sonnet") "the-token"))))))

      (testing "pause and resume refuse an unknown routine with 404, a bad token with 401"
        (is (= 404 (:status (POST (str (:base w) "/routines/nobody/pause") "the-token"))))
        (is (= 401 (:status (POST (str (:base w) "/routines/sonnet/pause") "wrong")))))
      (finally (server/stop! w)))))

(deftest refuses-429-at-the-run-cap
  (let [gate (promise)
        w    (world {:routines {"sonnet" {:model "claude-sonnet-4-5" :max-concurrent 1}}
                     :gate gate})]
    (try
      (is (= 200 (:status (POST (str (:base w) "/fire/sonnet") "the-token"))))
      (is (wait-for #(= 1 (count @(:calls w)))))
      (let [r (POST (str (:base w) "/fire/sonnet") "the-token")]
        (is (= 429 (:status r)))
        (is (= "60" (:retry-after r)))
        (is (= "The routine has no free run. Try again after 60 seconds."
               (get-in r [:json :detail]))))
      (testing "the slot comes back when the run ends"
        (deliver gate true)
        (is (wait-for #(zero? (server/running-count w "sonnet"))))
        (is (= 200 (:status (POST (str (:base w) "/fire/sonnet") "the-token")))))
      (finally (deliver gate true) (server/stop! w)))))

(deftest refuses-422-for-a-body-that-is-not-an-object
  (let [w (world)]
    (try
      (doseq [body ["[1,2,3]" "\"hello\"" "17" "not json at all"]]
        (let [r (POST (str (:base w) "/fire/sonnet") "the-token" body)]
          (is (= 422 (:status r)) body)
          (is (= "The fire body must be a JSON object." (get-in r [:json :detail])))))
      (testing "and the refused fire took no slot"
        (is (zero? (server/running-count w "sonnet"))))
      (testing "an empty body is a fire with no text, not a refusal"
        (is (= 200 (:status (POST (str (:base w) "/fire/sonnet") "the-token" "")))))
      (finally (server/stop! w)))))

;; ── the 200 and the run ─────────────────────────────────────────────

(deftest fire-answers-the-wire-and-starts-the-run
  (let [w    (world)
        text "instructions\nSeat: ci-classifier\nKey: sk-secret-abc\n"
        r    (POST (str (:base w) "/fire/sonnet") "the-token"
                   (json/write-value-as-string {"text" text}))]
    (try
      (testing "R-5.2: exactly the three fields the engine reads"
        (is (= 200 (:status r)))
        (is (= #{:type :claude_code_session_id :claude_code_session_url}
               (set (keys (:json r)))))
        (is (= "routine_fire" (get-in r [:json :type])))
        (let [id (get-in r [:json :claude_code_session_id])]
          (is (= id (str (java.util.UUID/fromString id))))
          (is (= (str (:base w) "/runs/" id)
                 (get-in r [:json :claude_code_session_url])))

          (is (wait-for #(= 1 (count @(:calls w)))))
          (let [{:keys [argv dir env]} (first @(:calls w))]
            (testing "R-5.4: the argument vector, prompt FIRST"
              ;; `--mcp-config` and `--allowedTools` are variadic, so
              ;; every argument behind them is swallowed. The prompt
              ;; sits ahead of both or the session is started with no
              ;; prompt at all.
              (is (= ["claude" "-p"]
                     (vec (take 2 argv))))
              (is (= ["--session-id" id
                      "--model" "claude-sonnet-4-5"
                      "--output-format" "json"
                      "--strict-mcp-config"
                      "--mcp-config" (.getPath (runs/mcp-file (:runs w) id))
                      "--tools" ""
                      "--allowedTools" "mcp__Waymark__*"]
                     (vec (drop 3 argv))))
              (is (str/includes? (nth argv 2) "<routine-fire-payload>"))
              (is (str/includes? (nth argv 2) "    Key: sk-secret-abc"))
              (is (str/starts-with? (nth argv 2) (str "Your session id is " id "."))))

            (testing "R-5.4: the Waymark tools load up front, no ToolSearch"
              (is (= {"ENABLE_TOOL_SEARCH" "false"} env)))

            (testing "R-5.3: the run runs in its own copy of the place"
              (is (= (.getPath (runs/place-dir (:runs w) id)) dir))
              (is (.isFile (io/file dir "CLAUDE.md")))
              (is (.isFile (io/file dir ".claude" "settings.json")))
              (is (.canExecute (io/file dir ".claude" "hooks" "sitting-close.sh")))
              (is (= {"mcpServers" {"Waymark" {"type" "http"
                                               "url" "http://127.0.0.1:9/mcp"}}}
                     (json/read-value (slurp (runs/mcp-file (:runs w) id)))))))

          (testing "R-7.1: the record, with the key withheld in fire.txt"
            (is (wait-for #(= :done (:status (runs/read-run-edn (:runs w) id)))))
            (let [rec (runs/read-run-edn (:runs w) id)]
              (is (= "sonnet" (:routine rec)))
              (is (= "claude-sonnet-4-5" (:model rec)))
              (is (= 0 (:exit rec)))
              (is (string? (:started-at rec)))
              (is (string? (:ended-at rec))))
            (let [fire (slurp (runs/fire-file (:runs w) id))]
              (is (str/includes? fire "Seat: ci-classifier"))
              (is (str/includes? fire "Key: <withheld>"))
              (is (not (str/includes? fire "sk-secret-abc"))))
            (is (= 3 (get (json/read-value (slurp (runs/stdout-file (:runs w) id)))
                          "num_turns")))
            (is (str/includes? (slurp (runs/stderr-file (:runs w) id)) "fake stderr")))

          (testing "R-7.2: the run page, and R-4.4's list"
            (let [p (GET (str (:base w) "/runs/" id))]
              (is (= 200 (:status p)))
              (is (str/includes? (:body p) "<title>run "))
              (is (str/includes? (:body p) "claude-sonnet-4-5"))
              (is (str/includes? (:body p) "num_turns"))
              (is (str/includes? (:body p) "total_cost_usd"))
              (is (str/includes? (:body p) "cache_read_input_tokens"))
              (is (str/includes? (:body p) "modelUsage"))
              (is (str/includes? (:body p) "Key: &lt;withheld&gt;"))
              (is (not (str/includes? (:body p) "<script"))))
            (let [l (GET (str (:base w) "/runs"))]
              (is (= 200 (:status l)))
              (is (str/includes? (:body l) (str "/runs/" id)))))

          (testing "an unknown run is 404, not a stack trace"
            (is (= 404 (:status (GET (str (:base w) "/runs/no-such-run"))))))))
      (finally (server/stop! w)))))

(deftest healthz-names-the-routines
  (let [w (world {:routines {"sonnet" {:model "s"} "haiku" {:model "h"}}})]
    (try
      (let [r (GET (str (:base w) "/healthz"))]
        (is (= 200 (:status r)))
        (is (= {:ok true :routines ["haiku" "sonnet"]}
               (select-keys (:json r) [:ok :routines])))
        (is (true? (get-in r [:json :credential :ok]))))
      (testing "a path no route answers is 404 with a sentence"
        (is (= 404 (:status (GET (str (:base w) "/nothing"))))))
      (finally (server/stop! w)))))

;; ── the pause is a file (R-4.4) ─────────────────────────────────────

(deftest a-pause-survives-a-restart
  (let [runs (tmpdir "lf-runs-shared")
        w1   (world {:runs-dir runs})]
    (is (= {:routine "sonnet" :paused true}
           (:json (POST (str (:base w1) "/routines/sonnet/pause") "the-token"))))
    (is (.isFile (runs/paused-file runs "sonnet")))
    (server/stop! w1)
    (let [w2 (world {:runs-dir runs})]
      (try
        (testing "the second server reads the file and still refuses"
          (is (= 400 (:status (POST (str (:base w2) "/fire/sonnet") "the-token")))))
        (testing "resume removes the file"
          (is (= 200 (:status (POST (str (:base w2) "/routines/sonnet/resume") "the-token"))))
          (is (not (.isFile (runs/paused-file runs "sonnet"))))
          (is (= 200 (:status (POST (str (:base w2) "/fire/sonnet") "the-token")))))
        (finally (server/stop! w2))))))

;; ── the restart names what it did not see end (R-5.6) ───────────────

(deftest a-restart-names-the-runs-in-flight-lost
  (let [runs (tmpdir "lf-runs-lost")
        gate (promise)
        w    (world {:runs-dir runs :gate gate})
        id   (get-in (POST (str (:base w) "/fire/sonnet") "the-token")
                     [:json :claude_code_session_id])]
    (is (wait-for #(= :running (:status (runs/read-run-edn runs id)))))
    (server/stop! w)
    (testing "R-5.6: `running` with no end becomes `lost`, and nothing restarts"
      (is (= 1 (runs/mark-lost! runs)))
      (let [rec (runs/read-run-edn runs id)]
        (is (= :lost (:status rec)))
        (is (string? (:ended-at rec))))
      (is (zero? (runs/mark-lost! runs))))
    (deliver gate true)))

;; ── the sitting's close from outside the run (R-5.6) ──────────────────

(deftest a-restart-closes-the-sitting-of-a-lost-run
  (let [runs   (tmpdir "lf-runs-close")
        place  (make-place!)
        id     (str (java.util.UUID/randomUUID))
        closes (atom [])
        start  #(server/start! {:config  (make-config {:port (free-port) :place place
                                                       :runs-dir runs})
                                :token   "the-token"
                                :spawner (fake-spawner {:calls (atom [])})
                                :closer  (fake-closer closes)})]
    (runs/copy-tree! place (runs/place-dir runs id))
    (runs/write-run-edn! runs id {:id id :routine "sonnet" :status :running
                                  :started-at (runs/now-iso) :ended-at nil :exit nil})
    (is (= 1 (runs/mark-lost! runs)))
    (let [st (start)]
      (try
        (testing "the lost run's sitting is closed once, by its session id"
          (is (= 1 (deref (:closing st) 5000 nil)))
          (is (= 1 (count @closes)))
          (let [{:keys [argv input]} (first @closes)]
            (is (= [(.getPath (runs/hook-file runs id)) "close-run"] (subvec argv 0 2)))
            (is (str/starts-with? (nth argv 2) "localfire lost this run at "))
            (is (str/ends-with? (nth argv 2) "(restart)"))
            (is (= id (get input "session_id")))
            (is (str/ends-with? (get input "transcript_path") (str id ".jsonl"))))
          (is (true? (:sitting-closed (runs/read-run-edn runs id)))))
        (finally (server/stop! st))))
    (testing "a second start does not close it again"
      (let [st (start)]
        (try
          (is (= 0 (deref (:closing st) 5000 nil)))
          (is (= 1 (count @closes)))
          (finally (server/stop! st)))))))

(deftest a-close-is-closed-only-on-the-hooks-word
  (testing "exit 0 with a closed or already-closed line is closed"
    (is (true? (server/closed-line? 0 "closed 75f0d1e3")))
    (is (true? (server/closed-line? 0 "already-closed 75f0d1e3\n"))))
  (testing "exit 0 with nothing said is not: a hook older than close-run"
    (is (false? (server/closed-line? 0 "")))
    (is (false? (server/closed-line? 0 "   "))))
  (testing "a failed line, or a non-zero exit, is not"
    (is (false? (server/closed-line? 0 "failed 75f0d1e3: the door answered 500")))
    (is (false? (server/closed-line? 1 "closed 75f0d1e3")))
    (is (false? (server/closed-line? nil "closed 75f0d1e3")))))

(deftest a-silent-hook-leaves-the-lost-run-to-the-next-start
  (let [runs   (tmpdir "lf-runs-silent")
        place  (make-place!)
        id     (str (java.util.UUID/randomUUID))
        closes (atom [])
        silent (fn [argv _dir _input] (swap! closes conj (vec argv)) {:exit 0 :out ""})
        start  #(server/start! {:config  (make-config {:port (free-port) :place place
                                                       :runs-dir runs})
                                :token   "the-token"
                                :spawner (fake-spawner {:calls (atom [])})
                                :closer  silent})]
    (runs/copy-tree! place (runs/place-dir runs id))
    (runs/write-run-edn! runs id {:id id :routine "sonnet" :status :running
                                  :started-at (runs/now-iso) :ended-at nil :exit nil})
    (runs/mark-lost! runs)
    (doseq [n [1 2]]
      (let [st (start)]
        (try
          (is (= 1 (deref (:closing st) 5000 nil)) "tried again, since nothing closed it")
          (is (= n (count @closes)))
          (let [rec (runs/read-run-edn runs id)]
            (is (false? (:sitting-closed rec)))
            (is (str/includes? (:sitting-close rec) "the hook answered nothing, exit 0")))
          (finally (server/stop! st)))))))

(deftest a-process-exit-closes-the-runs-sitting
  (let [w  (world)
        id (get-in (POST (str (:base w) "/fire/sonnet") "the-token")
                   [:json :claude_code_session_id])]
    (try
      (is (wait-for #(true? (:sitting-closed (runs/read-run-edn (:runs w) id)))))
      (is (= 1 (count @(:closes w))))
      (let [{:keys [argv dir input]} (first @(:closes w))]
        (is (= [(.getPath (runs/hook-file (:runs w) id)) "close-run"
                "localfire saw the run exit"]
               argv))
        (is (= (.getPath (runs/place-dir (:runs w) id)) dir))
        (is (= id (get input "session_id"))))
      (is (= :done (:status (runs/read-run-edn (:runs w) id))))
      (finally (server/stop! w)))))

(deftest a-close-runs-the-hook-where-the-runs-run
  (let [runs   (tmpdir "lf-runs-via")
        place  (make-place!)
        id     (str (java.util.UUID/randomUUID))
        closes (atom [])
        st     (server/start! {:config  (make-config {:port (free-port) :place place
                                                      :runs-dir runs
                                                      :hook-via ["/opt/hook-in-cage" "--quiet"]
                                                      :claude-home "/home/agent"})
                               :token   "the-token"
                               :spawner (fake-spawner {:calls (atom [])})
                               :closer  (fake-closer closes)})]
    (runs/copy-tree! place (runs/place-dir runs id))
    (runs/write-run-edn! runs id {:id id :routine "sonnet" :status :done
                                  :started-at (runs/now-iso) :ended-at (runs/now-iso) :exit 0})
    (try
      (server/close-sitting! st id "a note")
      (let [{:keys [argv input]} (first @closes)]
        (testing ":hook-via goes ahead of the hook, as :claude goes ahead of a run"
          (is (= ["/opt/hook-in-cage" "--quiet" (.getPath (runs/hook-file runs id))
                  "close-run" "a note"]
                 argv)))
        (testing ":claude-home is where the hook is told the transcript is"
          (is (str/starts-with? (get input "transcript_path") "/home/agent/.claude/projects/"))
          (is (str/ends-with? (get input "transcript_path") (str id ".jsonl")))))
      (finally (server/stop! st)))))

(deftest the-config-takes-an-optional-hook-door
  (let [base {:port 8112 :public-url "http://127.0.0.1:8112"
              :place (str (tmpdir "lf-via-place")) :runs-dir (str (tmpdir "lf-via-runs"))
              :mcp {:url "http://127.0.0.1:8090/api/-/mcp"}
              :routines {"sonnet" {:model "claude-sonnet-4-5"}}}]
    (testing "absent means the hook runs here, under this process's HOME"
      (let [c (config/normalize base)]
        (is (= [] (:hook-via c)))
        (is (nil? (:claude-home c)))))
    (testing "present, both are kept as given"
      (let [c (config/normalize (assoc base :hook-via ["/x/in-cage"] :claude-home "/home/agent"))]
        (is (= ["/x/in-cage"] (:hook-via c)))
        (is (= "/home/agent" (:claude-home c)))))
    (testing "a malformed value is refused with a sentence"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":hook-via"
                            (config/normalize (assoc base :hook-via "/x/in-cage"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":claude-home"
                            (config/normalize (assoc base :claude-home "")))))))

;; ── a fixed OAuth client at the door (R-8.2) ─────────────────────────

(def ^:private door "https://work.kopsa.info/api/-/mcp")

(defn- oauth-config [oauth]
  (cond-> {:port       8112
           :public-url "http://127.0.0.1:8112"
           :place      (str (tmpdir "lf-oauth-place"))
           :runs-dir   (str (tmpdir "lf-oauth-runs"))
           :mcp        {:url door}
           :routines   {"sonnet" {:model "claude-sonnet-4-5"}}}
    (some? oauth) (assoc-in [:mcp :oauth] oauth)))

(deftest the-config-takes-an-optional-oauth-client
  (testing "absent means no :oauth, today's behaviour"
    (is (= {:name "Waymark" :url door}
           (:mcp (config/normalize (oauth-config nil))))))
  (testing "a client id and a callback port are kept"
    (is (= {:name "Waymark" :url door
            :oauth {:client-id "localfire-claude" :callback-port 8765}}
           (:mcp (config/normalize
                  (oauth-config {:client-id "localfire-claude"
                                 :callback-port 8765}))))))
  (testing "each bad shape is refused with one sentence"
    (doseq [o ["localfire-claude"
               {:callback-port 8765}
               {:client-id "" :callback-port 8765}
               {:client-id :localfire :callback-port 8765}
               {:client-id "localfire-claude"}
               {:client-id "localfire-claude" :callback-port 0}
               {:client-id "localfire-claude" :callback-port "8765"}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":oauth"
                            (config/normalize (oauth-config o)))
          (pr-str o)))))

(deftest write-mcp-carries-the-oauth-client
  (let [f (io/file (tmpdir "lf-oauth-mcp") "mcp.json")]
    (testing "with :oauth, the shape `claude mcp add --client-id` writes"
      (runs/write-mcp! f {:name "Waymark" :url door
                          :oauth {:client-id "localfire-claude" :callback-port 8765}})
      (is (= {"mcpServers"
              {"Waymark" {"type" "http" "url" door
                          "oauth" {"clientId" "localfire-claude"
                                   "callbackPort" 8765}}}}
             (json/read-value (slurp f)))))
    (testing "without :oauth, no oauth block"
      (runs/write-mcp! f {:name "Waymark" :url door})
      (is (= {"mcpServers" {"Waymark" {"type" "http" "url" door}}}
             (json/read-value (slurp f)))))))

;; ── a header identity at a door with no OIDC ─────────────────────────

(def ^:private identity-headers
  {"X-Waymark-Principal"  "agent:localfire"
   "X-Waymark-Actor-Type" "agent"
   "X-Waymark-Acts-For"   "owner"})

(deftest the-config-takes-optional-identity-headers
  (testing "the headers are kept"
    (is (= {:name "Waymark" :url door :headers identity-headers}
           (:mcp (config/normalize
                  (assoc-in (oauth-config nil) [:mcp :headers] identity-headers))))))
  (testing ":headers with :oauth is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not both"
                          (config/normalize
                           (assoc-in (oauth-config {:client-id "localfire-claude"
                                                    :callback-port 8765})
                                     [:mcp :headers] identity-headers)))))
  (testing "each bad shape is refused with one sentence"
    (doseq [h ["X-Waymark-Principal" {} {"X-Waymark-Principal" ""}
               {"X-Waymark-Principal" 7}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":headers"
                            (config/normalize
                             (assoc-in (oauth-config nil) [:mcp :headers] h)))
          (pr-str h)))))

(deftest write-mcp-carries-the-identity-headers
  (let [f (io/file (tmpdir "lf-headers-mcp") "mcp.json")]
    (runs/write-mcp! f {:name "Waymark" :url door :headers identity-headers})
    (is (= {"mcpServers"
            {"Waymark" {"type" "http" "url" door "headers" identity-headers}}}
           (json/read-value (slurp f))))))

(deftest pull-flags-name-the-identity-headers
  (let [dir   (tmpdir "lf-header-files")
        owner (io/file dir "owner")
        mcp   (:mcp (config/normalize
                     (assoc (config/pull-config-map
                             ["--engine" "http://engine:8014" "--link" "l"
                              "--mcp-header" "X-Waymark-Principal: claude"
                              "--mcp-header" "X-Waymark-Actor-Type: agent"
                              "--mcp-header-file" (str "X-Waymark-Acts-For: " owner)])
                            :place (str (make-place!)))))
        f     (io/file dir "mcp.json")
        wrote #(do (runs/write-mcp! f mcp)
                   (get-in (json/read-value (slurp f)) ["mcpServers" "Waymark" "headers"]))]
    (testing "the repeated flags are all kept"
      (is (= {"X-Waymark-Principal" "claude" "X-Waymark-Actor-Type" "agent"}
             (:headers mcp)))
      (is (= {"X-Waymark-Acts-For" (str owner)} (:header-files mcp))))
    (testing "a header file not there yet gives no header"
      (is (= {"X-Waymark-Principal" "claude" "X-Waymark-Actor-Type" "agent"}
             (wrote))))
    (testing "the file is read at each write, so a later claim is taken up"
      (spit owner "person-1\n")
      (is (= "person-1" (get (wrote) "X-Waymark-Acts-For"))))
    (testing "a flag that is not 'Name: value' is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Name: value"
                            (config/pull-config-map
                             ["--engine" "e" "--link" "l" "--mcp-header" "nocolon"]))))))

;; ── the :pull map's own door ────────────────────────────────────────

(def ^:private pull-door "https://marco.example/api/-/mcp")

(defn- pull-config [pull-mcp]
  (cond-> (assoc (oauth-config nil)
                 :pull {:engine-url "https://marco.example" :link-id "l" :routine "sonnet"})
    (some? pull-mcp) (assoc-in [:pull :mcp] pull-mcp)))

(deftest the-pull-map-takes-its-own-mcp
  (testing "absent, the config renders exactly as before"
    (is (= {:engine-url "https://marco.example" :link-id "l" :routine "sonnet"
            :token-env config/default-pull-token-env}
           (:pull (config/normalize (pull-config nil)))))
    (is (= {:name "Waymark" :url door} (:mcp (config/normalize (pull-config nil))))))
  (testing "present, it is kept in the top-level door's shape"
    (is (= {:name "Marco" :url pull-door :headers identity-headers}
           (get-in (config/normalize
                    (pull-config {:name "Marco" :url pull-door :headers identity-headers}))
                   [:pull :mcp])))
    (is (= {:name "Waymark" :url pull-door}
           (get-in (config/normalize (pull-config {:url pull-door})) [:pull :mcp])))
    (is (= {:name "Waymark" :url door}
           (:mcp (config/normalize (pull-config {:name "Marco" :url pull-door}))))))
  (testing ":oauth with :headers is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":pull :mcp takes :oauth or :headers, not both"
                          (config/normalize
                           (pull-config {:url pull-door :headers identity-headers
                                         :oauth {:client-id "c" :callback-port 8765}})))))
  (testing "without a :url it is the pull engine's own door"
    (is (= {:name "Marco" :url "https://marco.example/api/-/mcp"}
           (get-in (config/normalize (pull-config {:name "Marco"})) [:pull :mcp]))))
  (testing "one that is not a map is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":pull :mcp"
                          (config/normalize (pull-config "Marco"))))))

(deftest a-pulled-run-names-the-pull-door
  (let [cfg  (config/normalize
              (pull-config {:name "Marco" :url pull-door :headers identity-headers}))
        file (fn [pulled?]
               (let [id (str (random-uuid))]
                 (runs/begin! cfg {:id id :routine "sonnet" :model "m" :fire-text "go"
                                   :mcp (config/run-mcp cfg pulled?)})
                 (get (json/read-value (slurp (runs/mcp-file (:runs-dir cfg) id)))
                      "mcpServers")))]
    (testing "a pulled fire's run file names the pull door"
      (is (= {"Marco" {"type" "http" "url" pull-door "headers" identity-headers}}
             (file true))))
    (testing "a pushed fire's names the top-level door"
      (is (= {"Waymark" {"type" "http" "url" door}} (file false))))
    (testing "each run may reach its own door's tools"
      (is (= ["mcp__Marco__*"] (config/run-allowed-tools cfg (config/run-mcp cfg true))))
      (is (= ["mcp__Waymark__*"] (config/run-allowed-tools cfg (config/run-mcp cfg false)))))
    (testing "without :pull :mcp a pulled run keeps the top-level door"
      (let [plain (config/normalize (pull-config nil))]
        (is (= (:mcp plain) (config/run-mcp plain true)))))))

(deftest a-pull-door-with-no-sign-in-presents-the-pull-token
  (let [f   (io/file (tmpdir "lf-runner-token") "token")
        _   (spit f "pull-token-0123\n")
        cfg (fn [pull-mcp]
              (config/normalize
               (assoc-in (pull-config pull-mcp) [:pull :token-file] (str f))))]
    (testing "a pulled run presents the pull token in Waymark-Runner-Token"
      (is (= {"Waymark-Runner-Token" "pull-token-0123"}
             (:headers (config/run-mcp (cfg {:name "Marco"}) true)))))
    (testing "a pushed run's door is untouched"
      (is (= (:mcp (cfg {:name "Marco"})) (config/run-mcp (cfg {:name "Marco"}) false))))
    (testing "a door with its own sign-in presents no token"
      (is (= identity-headers
             (:headers (config/run-mcp (cfg {:url pull-door :headers identity-headers}) true)))))
    (testing "with no token to read, the door is as written"
      (.delete f)
      (is (nil? (:headers (config/run-mcp (cfg {:name "Marco"}) true)))))))

;; ── :pull as a list, with no top-level door (R-13.7) ──────────────────

(deftest pull-takes-a-list-and-the-top-level-door-is-optional
  (let [home  (io/file (tmpdir "lf-home-token") "token")
        marco (io/file (tmpdir "lf-marco-token") "token")
        _     (spit home "home-token\n")
        _     (spit marco "marco-token\n")
        raw   (assoc (dissoc (oauth-config nil) :mcp)
                     :pull [{:engine-url "https://home.example" :link-id "h"
                             :routine "sonnet" :token-file (str home)}
                            {:engine-url "https://marco.example" :link-id "m"
                             :routine "sonnet" :token-file (str marco)
                             :mcp {:name "Marco"}}])
        cfg   (config/normalize raw)
        [h m] (:pulls cfg)]
    (testing "each engine's entry is kept, and :pull is the first"
      (is (= ["h" "m"] (mapv :link-id (:pulls cfg))))
      (is (= h (:pull cfg)))
      (is (nil? (:mcp cfg))))
    (testing "an entry with no :mcp gets its engine's door"
      (is (= {:name "Waymark" :url "https://home.example/api/-/mcp"} (:mcp h)))
      (is (= {:name "Marco" :url "https://marco.example/api/-/mcp"} (:mcp m))))
    (testing "a fire's run reaches the door of the entry it came through, by its token"
      (is (= {:name "Waymark" :url "https://home.example/api/-/mcp"
              :headers {"Waymark-Runner-Token" "home-token"}}
             (config/run-mcp cfg true h)))
      (is (= {:name "Marco" :url "https://marco.example/api/-/mcp"
              :headers {"Waymark-Runner-Token" "marco-token"}}
             (config/run-mcp cfg true m))))
    (testing "a pushed fire has no door, and the probe reaches the first entry's"
      (is (nil? (config/run-mcp cfg false)))
      (is (= (config/run-mcp cfg true h) (config/probe-mcp cfg)))
      (is (= "mcp__Waymark__waymark_discover" (server/probe-tool cfg))))
    (testing "one map is a list of one"
      (is (= [(:pull (config/normalize (pull-config nil)))]
             (:pulls (config/normalize (pull-config nil))))))
    (testing "a link named twice is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names the link h more than once"
                            (config/normalize
                             (assoc raw :pull [(first (:pull raw)) (first (:pull raw))])))))
    (testing "an empty list is refused"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"at least one engine"
                            (config/normalize (assoc raw :pull [])))))
    (testing "the top-level door is still needed without :pull, or with :oidc"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs an :mcp map"
                            (config/normalize (dissoc raw :pull)))))))
