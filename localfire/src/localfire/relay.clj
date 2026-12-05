(ns localfire.relay
  "Relay mode (docs/spec-relay.md; relay epic 3636bb58, piece 3):
  localfire stands beside MCP servers the engine cannot reach, publishes
  their tools to the engine and carries the engine's door calls to them.

  The engine knows this relay by one thing, the Ed25519 public key on
  its `relay` row (R-1.3); localfire holds the private key in the
  config's `:key-file` and signs every request with it (R-2).
  `localfire relay-key` makes the pair with the JDK's own Ed25519. Relay
  mode does not start while the key file is readable by others, and
  nothing here prints or logs the private key.

  The loop is the pull loop's (localfire.pull): the same backoff, jitter
  and 401 handling. Each turn asks every local server whose list is due
  for `tools/list`, PUTs the set when a hash moved (R-4.2), then
  long-polls for calls (R-4.3) and runs each on a thread of its own, so
  one slow tool does not hold the rest, posting the result or the
  server's own error (R-4.4). A server that does not start is left out
  and asked again on its own backoff; it does not stop the others.

  The servers are reached through mcpclient, the engine's own two
  clients: stdio (`:command`, `:args`, `:env`) or http (`:url`,
  `:headers`). An http server is sent the call's `caller` as the
  X-Waymark-* headers the engine would have sent; a stdio one is not."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [jsonista.core :as json]
            [localfire.pull :as pull]
            [mcpclient.core :as mcp])
  (:import [java.net URI URLEncoder]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute PosixFilePermission
            PosixFilePermissions]
           [java.security KeyFactory KeyPairGenerator MessageDigest PrivateKey
            Signature]
           [java.security.spec PKCS8EncodedKeySpec]
           [java.time Duration]
           [java.util Arrays Base64]))

(def timestamp-header "Waymark-Relay-Timestamp")
(def signature-header "Waymark-Relay-Signature")

(defn- log! [& parts]
  (binding [*out* *err*] (println (apply str parts))))

(defn- b64 ^String [^bytes bs] (.encodeToString (Base64/getEncoder) bs))

(defn- enc [s] (URLEncoder/encode (str s) StandardCharsets/UTF_8))

;; ── the key (R-1.3, R-2) ────────────────────────────────────────────

(def ^:private x509-head-length
  "The DER head the JDK puts in front of an Ed25519 public key's 32 raw
  bytes (RFC 8410). The row takes the raw bytes alone."
  12)

(defn generate-key
  "A fresh Ed25519 pair. → {:private :public}: the private key as base64
  PKCS#8, the public key as base64 of its 32 raw bytes, the form the
  `relay` row's `public_key` takes."
  []
  (let [kp  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519"))
        pub (.getEncoded (.getPublic kp))]
    {:private (b64 (.getEncoded (.getPrivate kp)))
     :public  (b64 (Arrays/copyOfRange pub (int x509-head-length) (alength pub)))}))

(defn read-key-file
  "The key file's two lines, `private <base64>` and `public <base64>`.
  → {:private :public}."
  [path]
  (into {}
        (keep (fn [line]
                (let [[k v] (str/split (str/trim line) #"\s+" 2)]
                  (when (#{"private" "public"} k) [(keyword k) v]))))
        (str/split-lines (slurp (io/file path)))))

(defn private-key
  "The private key the key file at `path` holds."
  ^PrivateKey [path]
  (.generatePrivate (KeyFactory/getInstance "Ed25519")
                    (PKCS8EncodedKeySpec.
                     (.decode (Base64/getDecoder) (str (:private (read-key-file path)))))))

(defn make-key!
  "`localfire relay-key`: the key pair at `path`, made when the file does
  not exist — created readable and writable by its owner alone (0600) —
  and kept when it does. → {:made? :public}; the private key is never
  answered."
  [path]
  (let [p (.toPath (io/file (str path)))]
    (if (Files/exists p (make-array LinkOption 0))
      {:made? false :public (:public (read-key-file path))}
      (let [k (generate-key)]
        (some-> (.getParent p) (Files/createDirectories (make-array FileAttribute 0)))
        (Files/createFile p (into-array FileAttribute
                                        [(PosixFilePermissions/asFileAttribute
                                          (PosixFilePermissions/fromString "rw-------"))]))
        (spit (io/file (str path)) (str "private " (:private k) "\npublic " (:public k) "\n"))
        {:made? true :public (:public k)}))))

(defn key-refusal
  "Why relay mode may not start with the key file at `path`, in one
  sentence, or nil: it is not there, others may read it, or it holds no
  Ed25519 private key."
  [path]
  (let [f (io/file (str path))]
    (cond
      (not (.isFile f))
      (str "the relay's :key-file " path " does not exist; make it with `localfire relay-key`.")

      (some #{PosixFilePermission/GROUP_READ PosixFilePermission/OTHERS_READ}
            (try (Files/getPosixFilePermissions (.toPath f) (make-array LinkOption 0))
                 (catch UnsupportedOperationException _ #{})))
      (str "the relay's :key-file " path " is readable by others; make it its owner's"
           " alone (chmod 600 " path ").")

      (not (try (some? (private-key path)) (catch Exception _ false)))
      (str "the relay's :key-file " path " holds no Ed25519 private key; move it away"
           " and run `localfire relay-key` again."))))

(defn sha256-hex
  "The SHA-256 of `bs`, in lowercase hex."
  [^bytes bs]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") bs)]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) d))))

(defn signed-string
  "What the relay signs (R-2.3): the method in capitals, the path with its
  query string, the timestamp and the SHA-256 of the body, joined by a
  newline."
  [method path timestamp ^bytes body]
  (str/join "\n" [(str/upper-case (name method))
                  (str path)
                  (str timestamp)
                  (sha256-hex (or body (byte-array 0)))]))

(defn sign
  "The base64 Ed25519 signature of `msg`'s UTF-8 bytes."
  ^String [^PrivateKey k ^String msg]
  (let [s (Signature/getInstance "Ed25519")]
    (.initSign s k)
    (.update s (.getBytes msg StandardCharsets/UTF_8))
    (b64 (.sign s))))

(defn- path-of
  "The path with its query string, as the engine reads it back."
  [^String url]
  (let [u (URI/create url)]
    (str (.getRawPath u) (some->> (.getRawQuery u) (str "?")))))

(defn relay-url [{:keys [engine-url relay-id]} & tail]
  (apply str engine-url "/api/-/relays/" (enc relay-id) tail))

(defn- send!
  "A GET, or a PUT or POST of `body` as JSON, signed (R-2.2): no
  Authorization header, the timestamp and the signature in their own."
  ^HttpResponse [^HttpClient c ^PrivateKey k method ^String url body]
  (let [bs  (if (some? body) (json/write-value-as-bytes body) (byte-array 0))
        ts  (quot (System/currentTimeMillis) 1000)
        b   (-> (HttpRequest/newBuilder (URI/create url))
                ;; the engine holds a poll at most 30 seconds
                (.timeout (Duration/ofSeconds 60))
                (.header timestamp-header (str ts))
                (.header signature-header (sign k (signed-string method (path-of url) ts bs))))
        b   (case method
              :get  (.GET b)
              :put  (-> b (.header "content-type" "application/json")
                        (.PUT (HttpRequest$BodyPublishers/ofByteArray bs)))
              :post (-> b (.header "content-type" "application/json")
                        (.POST (HttpRequest$BodyPublishers/ofByteArray bs))))]
    (.send c (.build b) (HttpResponse$BodyHandlers/ofString))))

;; ── the local servers ───────────────────────────────────────────────

(def ^:dynamic *caller*
  "The X-Waymark-* headers of the call an http server is answering, read
  by its client's `headers-fn` on the calling thread."
  nil)

(defn client-of
  "The mcpclient client for one configured server."
  [{:keys [url headers command args env]}]
  (if url
    (mcp/http-client url {:headers-fn #(merge *caller* headers)})
    (mcp/stdio-client {:command command :args args :env env})))

(defn caller-headers
  "A call's `caller` (R-4.3) as the headers the engine would have sent:
  the X-Waymark-* entries, and nothing else."
  [caller]
  (into {}
        (keep (fn [[h v]]
                (let [h (if (keyword? h) (name h) (str h))]
                  (when (and (some? v) (str/starts-with? (str/lower-case h) "x-waymark-"))
                    [h (str v)]))))
        caller))

(defn- error-sentence
  "What a failed call says: the server's own sentence when it gave one."
  [e]
  (or (:sentence (mcp/said e)) (mcp/unreachable-detail e) (ex-message e)
      (.getSimpleName (class e))))

(defn tools-of
  "Every tool `client` answers to tools/list, page after page."
  [client]
  (loop [cursor nil acc []]
    (let [r   (client "tools/list" (if cursor {:cursor cursor} {}))
          acc (into acc (:tools r))]
      (if-let [nc (:nextCursor r)] (recur nc acc) acc))))

(defn- list-one!
  "Ask server `nm` for its tools, and keep them; a failure keeps the last
  list it gave (none, when it never started) and is asked again on its
  own backoff. Logged once when it goes and once when it is back."
  [{:keys [servers list-ms first-ms max-ms]} nm now]
  (let [{:keys [client backoff down]} (get @servers nm)]
    (try
      (let [tools (tools-of client)]
        (when down (log! "localfire relay server=" nm " answers again."))
        (swap! servers update nm assoc :tools tools
               :hash (sha256-hex (json/write-value-as-bytes tools))
               :due (+ now (long list-ms)) :backoff nil :down false))
      (catch Exception e
        (let [ms (pull/next-backoff backoff first-ms max-ms)]
          (when-not down
            (log! "localfire relay server=" nm " is left out: " (error-sentence e)
                  "; it is tried again."))
          (swap! servers update nm assoc :due (+ now ms) :backoff ms :down true))))))

(defn- refresh!
  "Each server whose list is due, side by side: never listed, listed
  `list-ms` ago, or a failure whose backoff ran out."
  [{:keys [servers] :as ctx}]
  (let [now (System/currentTimeMillis)]
    (->> @servers
         (keep (fn [[nm {:keys [due]}]]
                 (when (<= (long (or due 0)) now)
                   (future (list-one! ctx nm now)))))
         doall
         (run! deref))))

;; ── the engine's three routes (R-4.2 … R-4.4) ───────────────────────

(defn- refused!
  "A 401: the engine's sentence, said once until something else is said."
  [{:keys [say!]} ^HttpResponse resp]
  (let [s (str/trim (str (.body resp)))]
    (say! [:refused s] "localfire relay: the engine refused this relay's signature: "
          (subs s 0 (min 300 (count s))) " It asks again in a minute."))
  :unauthorized)

(defn- publish!
  "PUT the set when a hash moved since the engine last took it (R-4.2),
  and log each name the engine refused, with its sentence. → nil when it
  was taken or there was nothing to tell, else :unauthorized or :error."
  [{:keys [c relay servers published] :as ctx} k]
  (let [up     (into (sorted-map) (filter (comp :tools val)) @servers)
        hashes (update-vals up :hash)]
    (when (not= hashes @published)
      (let [resp (send! c k :put (relay-url relay "/servers")
                        {:servers (mapv (fn [[nm s]]
                                          {:name nm :tools (:tools s) :tools_hash (:hash s)})
                                        up)})
            st   (.statusCode resp)]
        (cond
          (= 200 st)
          (let [out (json/read-value (str (.body resp)) json/keyword-keys-object-mapper)]
            (doseq [{:keys [name outcome why]} (:servers out)]
              (if (= "refused" outcome)
                (log! "localfire relay: the engine refused server=" name ": " why)
                (log! "localfire relay published server=" name " " outcome)))
            (reset! published hashes)
            nil)
          (= 401 st) (refused! ctx resp)
          :else (do (log! "localfire relay publish answered " st) :error))))))

(defn answer-of
  "What one call answers (R-4.4): {:result r}, or {:error {:message s}}
  with the server's own message, or the sentence that this relay has no
  such server. An http server is sent the call's caller; a stdio one
  is not."
  [servers call]
  (let [nm (get call "server")
        {:keys [spec client]} (get @servers nm)]
    (if-not client
      {:error {:message (str "This relay serves no server named " nm ".")}}
      (try
        {:result (binding [*caller* (when (:url spec) (caller-headers (get call "caller")))]
                   (client (str (get call "method")) (or (get call "params") {})))}
        (catch Exception e
          {:error {:message (error-sentence e)}})))))

(defn- run-call!
  "Run one call and post its answer. Neither its params nor its answer
  is logged."
  [{:keys [c relay servers]} k call]
  (let [id  (str (get call "id"))
        ans (answer-of servers call)]
    (try
      (let [resp (send! c k :post (relay-url relay "/calls/" (enc id)) ans)]
        (log! "localfire relay call=" id " server=" (get call "server")
              " method=" (get call "method") (if (:error ans) " error" " ok")
              " answered " (.statusCode resp)))
      (catch Exception e
        (log! "localfire relay call=" id ": its answer did not reach the engine: "
              (ex-message e))))))

(defn- poll!
  "One long poll (R-4.3); each call it brings runs on its own thread.
  → :calls, :empty, :unauthorized or :error."
  [{:keys [c relay servers wait-seconds] :as ctx} k]
  (let [resp (send! c k :get (relay-url relay "/calls?wait=" wait-seconds) nil)
        st   (.statusCode resp)]
    (cond
      (= 200 st) (let [calls (get (json/read-value (str (.body resp))) "calls")]
                   (doseq [call calls]
                     (future (run-call! ctx k call)))
                   (if (seq calls) :calls :empty))
      (= 401 st) (refused! ctx resp)
      :else (do (log! "localfire relay poll answered " st) :error))))

;; ── the loop ────────────────────────────────────────────────────────

(defn start!
  "Stand relay mode up on a thread of its own. `relay` is the config's
  `:relay`, and its key file passed `key-refusal`. A network error or a
  5xx backs off, jittered; a 401 waits at the longest step and reads the
  key file again. After either, the set is published again, so an
  engine that restarted is told it. `:sleep`, `:random`, `:first-ms`,
  `:max-ms`, `:wait-seconds` and `:list-ms` are the tests' seam. →
  {:run :stop :servers}: `:run` ends `:stopped` after `stop!`."
  ([relay] (start! relay {}))
  ([relay {:keys [sleep random first-ms max-ms wait-seconds list-ms]
           :or   {sleep        #(Thread/sleep (long %))
                  random       #(Math/random)
                  first-ms     pull/first-backoff-ms
                  max-ms       pull/max-backoff-ms
                  wait-seconds 25
                  list-ms      60000}}]
   (let [stop    (atom false)
         ;; one line when the engine answers, one when it stops
         ;; answering, not one per poll
         seen    (atom nil)
         say!    (fn [now & parts]
                   (when (not= now @seen)
                     (reset! seen now)
                     (apply log! parts)))
         servers (atom (into {} (map (fn [s] [(:name s) {:spec s :client (client-of s)}]))
                             (:servers relay)))
         ctx     {:c            (-> (HttpClient/newBuilder)
                                    (.connectTimeout (Duration/ofSeconds 10))
                                    (.build))
                  :relay        relay
                  :servers      servers
                  ;; name → hash, as the engine last took them
                  :published    (atom nil)
                  :say!         say!
                  :list-ms      list-ms
                  :first-ms     first-ms
                  :max-ms       max-ms
                  :wait-seconds wait-seconds}
         fresh   #(try (private-key (:key-file relay)) (catch Exception _ nil))
         wait!   #(sleep (pull/jittered % (random)))
         run     (future
                   (loop [k (fresh) backoff nil]
                     (if @stop
                       :stopped
                       (let [step (try (refresh! ctx)
                                       (or (publish! ctx k) (poll! ctx k))
                                       (catch Exception e
                                         (if @stop
                                           :stopped
                                           (do (log! "localfire relay request failed: "
                                                     (.getSimpleName (class e)) " "
                                                     (ex-message e))
                                               :error))))]
                         (case step
                           :stopped      :stopped
                           :unauthorized (do (reset! (:published ctx) nil)
                                             (wait! max-ms)
                                             (recur (or (fresh) k) nil))
                           :error        (let [ms (pull/next-backoff backoff first-ms max-ms)]
                                           (reset! (:published ctx) nil)
                                           (say! :waiting "localfire relay waiting: "
                                                 (:engine-url relay) " is not answering for relay="
                                                 (:relay-id relay) "; it keeps trying.")
                                           (wait! ms)
                                           (recur k ms))
                           (do (say! :connected "localfire relay connected to " (:engine-url relay)
                                     " relay=" (:relay-id relay))
                               (recur k nil)))))))]
     {:run run :stop stop :servers servers})))

(defn stop!
  "Stop the loop and every local server it started."
  [{:keys [run stop servers]}]
  (reset! stop true)
  (future-cancel run)
  (doseq [[_ {:keys [client]}] @servers]
    (mcp/close! client)))
