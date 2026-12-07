(ns waymark10.server.peering.address
  "Pairing by address (docs/spec-peering.md R-1.30a to R-1.30c): two
  engines that each have a public address, and on each a peer row with
  the other's url and no code, pair with no code and, for most rows, no
  approve.

      POST /api/-/peers/greet   a hello: {address, peer, public_key, nonce, signature}
      POST /api/-/peers/proof   the proof a greeted engine asks for: {peer, nonce, address}

  THE HELLO OPENS NOTHING BY ITSELF. It carries no credential. The
  engine it reaches looks for ONE peer row of its own that is not
  retired, not paired, still within its 24 hours, and whose url is the
  hello's address (scheme, host and port). None, or more than one,
  answers one fixed refusal and stores nothing. With one, the engine asks
  for proof at THAT ROW'S url, an address its own person wrote and never
  one from the hello, and pairs only when the key proved there is the
  hello's key. Its answer, signed, rides back on the connection the
  greeter opened to the url its own person wrote, so the certificate
  proves it.

  Each call goes to a row's url: https with its certificate checked (http
  only for localhost and 127.0.0.1, as `a-peer-url-is-https` permits), no
  redirect, 5 seconds for the whole call (headers and body), an answer of
  at most 64 KB. The two routes take 10 calls a minute from one source
  address and 60 a minute in all. The source is `:remote-addr`, unless
  that is a proxy WAYMARK10_TRUSTED_PROXIES names: then it is the last
  address of X-Forwarded-For that the setting does not name."
  (:require [clojure.string :as str]
            [waymark10.client :as client]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.relays :as relays]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.io InputStream)
           (java.net InetAddress URI)
           (java.net.http HttpClient HttpClient$Redirect HttpRequest HttpRequest$BodyPublishers
                          HttpResponse$BodyHandlers)
           (java.nio.charset StandardCharsets)
           (java.security SecureRandom)
           (java.time Duration Instant)
           (java.util Base64)
           (java.util.concurrent ExecutionException)))

(set! *warn-on-reflection* true)

(def call-seconds
  "How long one call of the exchange may take."
  5)

(def answer-bytes
  "The longest answer the exchange reads."
  65536)

(def per-source
  "The calls to `greet` and `proof` one source address may make in a minute."
  10)

(def per-engine
  "The calls to `greet` and `proof` this engine takes in a minute, from all sources."
  60)

(def not-expected
  "The one refusal of a hello that no row, or more than one, expects. It
  does not say which."
  "This engine expects no pairing from that address.")

;; ── the words signed ────────────────────────────────────────────────────

(defn hello-text
  "What a hello's key signs."
  [address peer public-key nonce]
  (str/join "\n" ["waymark-peer-hello" (peers/address-of address) peer public-key nonce]))

(defn proof-text
  "What the proved row's key signs: the asker's nonce, the prover's
  address and the asker's."
  [nonce prover asker]
  (str/join "\n" ["waymark-peer-proof" nonce (peers/address-of prover) (peers/address-of asker)]))

(defn welcome-text
  "What the greeted row's key signs in its answer: the hello's nonce, the
  greeter's address, its own, and its row's id."
  [nonce greeter greeted peer]
  (str/join "\n" ["waymark-peer-welcome" nonce (peers/address-of greeter) (peers/address-of greeted) peer]))

(defn- fresh-nonce []
  (let [bs (byte-array 24)]
    (.nextBytes (SecureRandom.) bs)
    (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs)))

(defn- signed-by?
  "Does `signature` verify over `text` against `public-key`, base64 of
  its 32 raw bytes?"
  [public-key text signature]
  (boolean (when-some [k (relays/public-key public-key)]
             (and (string? signature) (relays/verifies? k text signature)))))

(defn- key-of
  "The private key peer `row` signs with, or nil."
  [eng row]
  (some->> (get-in row [:data :own_key]) (secrets/value-of eng) :value peers/private-key))

;; ── the call ────────────────────────────────────────────────────────────

(defn- http-post
  "POST `body` to `path` at `url`: no redirect, 5 seconds for the whole
  call, headers and body, the answer read to one byte past its limit →
  {:status :bytes}."
  [url path ^String body]
  (let [client (-> (HttpClient/newBuilder)
                   (.connectTimeout (Duration/ofSeconds call-seconds))
                   (.followRedirects HttpClient$Redirect/NEVER)
                   (.build))
        req (-> (HttpRequest/newBuilder (URI/create (str (str/replace (str url) #"/+$" "") path)))
                (.timeout (Duration/ofSeconds call-seconds))
                (.header "content-type" "application/json")
                (.POST (HttpRequest$BodyPublishers/ofString body))
                (.build))
        held (atom nil)
        call (future
               (let [resp (.send client req (HttpResponse$BodyHandlers/ofInputStream))
                     ^InputStream in (.body resp)]
                 (reset! held in)
                 (with-open [in in]
                   {:status (.statusCode resp)
                    :bytes (.readNBytes in (int (inc answer-bytes)))})))
        r (try (deref call (* 1000 (long call-seconds)) ::late)
               (catch ExecutionException e (throw (or (.getCause e) e))))]
    (when (= ::late r)
      (future-cancel call)
      (when-let [^InputStream in @held] (.close in))
      (throw (ex-info (str "it did not answer within " call-seconds " seconds") {})))
    r))

(defn post!
  "POST `doc` to `path` at `url` → {:status :body}, the body read as
  JSON; or {:status 0 :why} when it cannot be reached or answers more
  than 64 KB. Two engines in one JVM reach each other through
  `peers/handlers`."
  [url path doc]
  (try
    (let [body (wire/write-json doc)
          r (if-some [h (get @peers/handlers url)]
              (let [resp ((:request-fn (client/connect url {:handler h}))
                          {:method :post :path path
                           :headers {"content-type" "application/json"}
                           :body body})]
                {:status (:status resp)
                 :bytes (.getBytes (str (or (:body resp) "")) StandardCharsets/UTF_8)})
              (http-post url path body))
          ^bytes bs (:bytes r)]
      (if (> (alength bs) (long answer-bytes))
        {:status 0 :why (str "its answer was longer than " answer-bytes " bytes")}
        {:status (:status r)
         :body (let [s (String. bs StandardCharsets/UTF_8)]
                 (try (wire/read-json s) (catch Exception _ s)))}))
    (catch Exception e
      {:status 0 :why (or (ex-message e) (str e))})))

(defn- why
  "What a refused call says, in one clause."
  [resp]
  (let [b (:body resp)]
    (or (:why resp)
        (when (map? b) (some-> (:detail b) str not-empty))
        (str "it answered " (:status resp)))))

;; ── the rate limit (R-1.30b) ──────────────────────────────────────────────

(def own-proxies
  "The proxies this engine trusts: WAYMARK10_TRUSTED_PROXIES, addresses
  or CIDR ranges split by commas or spaces. Empty by default."
  (delay (vec (some->> (System/getenv "WAYMARK10_TRUSTED_PROXIES") (re-seq #"[^,\s]+")))))

(defn trusted-proxies
  "The proxies `eng` trusts: the :peering option's :trusted-proxies (the
  tests), else WAYMARK10_TRUSTED_PROXIES."
  [eng]
  (let [v (get-in eng [:peering :trusted-proxies])]
    (if (some? v) v @own-proxies)))

(defn- literal
  "`s` as an InetAddress when it is an IP literal, else nil; never a
  name lookup."
  ^InetAddress [s]
  (let [s (str/replace (str/trim (str s)) #"^\[|\]$" "")]
    (when (or (re-matches #"\d{1,3}(\.\d{1,3}){3}" s)
              (and (str/includes? s ":") (re-matches #"[0-9a-fA-F:.]+" s)))
      (try (InetAddress/getByName s) (catch Exception _ nil)))))

(defn- in-range?
  "Whether `a` is the address, or within the CIDR range, `entry` names."
  [entry ^InetAddress a]
  (let [[host bits] (str/split (str/trim (str entry)) #"/" 2)
        net (literal host)]
    (boolean
     (when (and net a)
       (let [nb (.getAddress net)
             ab (.getAddress a)
             width (* 8 (alength nb))
             n (if bits (parse-long (str/trim bits)) width)]
         (and (= (alength nb) (alength ab)) n (<= 0 n width)
              (every? (fn [i]
                        (= (bit-test (aget nb (quot i 8)) (- 7 (rem i 8)))
                           (bit-test (aget ab (quot i 8)) (- 7 (rem i 8)))))
                      (range n))))))))

(defn- trusted? [proxies addr]
  (let [a (literal addr)]
    (boolean (and a (some #(in-range? % a) proxies)))))

(defn source-of
  "The source a call to `greet` or `proof` is counted by (R-1.30b): its
  `:remote-addr`, unless that is a proxy `eng` trusts; then the last
  address of X-Forwarded-For that is not one, or `:remote-addr` when
  there is none. With no trusted proxy the header is never read."
  [eng req]
  (let [remote (:remote-addr req)
        proxies (trusted-proxies eng)]
    (or (when (and (seq proxies) (trusted? proxies remote))
          (->> (str/split (str (get-in req [:headers "x-forwarded-for"])) #",")
               (map str/trim)
               (remove str/blank?)
               reverse
               (remove #(trusted? proxies %))
               first))
        remote)))

(defonce ^:private counted
  ;; engine → {:minute :all :by {source n}}: this minute's calls
  (atom {}))

(defn take-call?
  "Count one call to `greet` or `proof` on `eng` from `source` → true
  when this minute's calls are within `per-source` and `per-engine`."
  [eng source ^Instant now]
  (let [m (quot (.getEpochSecond now) 60)
        k (System/identityHashCode (:storage eng))
        src (or (some-> source str not-empty) "unknown")
        c (get (swap! counted update k
                      (fn [c]
                        (-> (if (= m (:minute c)) c {:minute m :all 0 :by {}})
                            (update :all inc)
                            (update-in [:by src] (fnil inc 0)))))
               k)]
    (and (<= (long (:all c)) (long per-engine))
         (<= (long (get-in c [:by src])) (long per-source)))))

;; ── the rows ────────────────────────────────────────────────────────────

(defn- peer-rows [eng]
  (when (contains? (inv/resources eng) :peer)
    (let [st (:storage eng)]
      (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 500}))))))

(defn- open? [row]
  (let [d (:data row)]
    (boolean (and row
                  (not= "retired" (some-> (:state row) name))
                  ;; a key from a code that did not complete is no pairing (R-1.30)
                  (nil? (:paired_at d))
                  (some-> (:url d) str not-empty)))))

(defn waiting?
  "Does peer `row` still wait to pair by address at `now`: not retired,
  not paired, with a url, and within its 24 hours?"
  [row ^Instant now]
  (let [^Instant until (instant-of (get-in row [:data :greet_until]))]
    (boolean (and (open? row) until (.isAfter until now)))))

(defn- ended?
  [row ^Instant now]
  (let [^Instant until (instant-of (get-in row [:data :greet_until]))]
    (boolean (and (open? row) until (not (.isAfter until now))))))

(defn- waits!
  "Write what peer `id` waits for, when it still waits."
  [eng id sentence]
  (when (waiting? (peers/peer-row eng id) (Instant/now))
    (peers/refused! eng id sentence)))

(defonce paired-hook
  ;; (fn [eng id]) run after each pairing by address: peering/remote sets
  ;; it to send this engine's publication at once (R-1.30c, R-4.7), as
  ;; this namespace cannot require that one
  (atom nil))

(defn- pair!
  "Write the other engine's key and row on peer `id`, paired by address;
  then, when it waits with serve on, the serve grant its create stood
  for (R-1.30c). The guard of `admitted` judges that; a row it refuses
  waits for its approve. Last, `paired-hook` sends the publication of a
  row that now serves."
  [eng id public-key remote]
  (inv/invoke! eng :peer (str id) :paired
               {:peer_public_key public-key :remote_id (str remote) :paired_by "address"}
               {:principal peers/engine-actor})
  (let [row (peers/peer-row eng id)]
    (when (and (= "proposed" (some-> (:state row) name))
               (true? (get-in row [:data :serve])))
      (try (inv/invoke! eng :peer (str id) :admitted {} {:principal peers/engine-actor})
           (catch clojure.lang.ExceptionInfo e
             (peers/refused! eng id (str "The pairing completed; its serve part waits for a person's approve ("
                                         (or (some-> (ex-data e) :detail str not-empty) (ex-message e))
                                         ")."))))))
  (when-some [f @paired-hook]
    (try (f eng id) (catch Throwable _ nil))))

;; ── the engine that says hello (R-1.30a steps 1 and 4) ──────────────────────

(defn greet!
  "Say hello for peer `id` to the url its person wrote, and pair on an
  answer its key signs → {:status :body}, or {:status 0 :why}. A refusal
  writes in `refused` what the row waits for."
  [eng id]
  (let [now (Instant/now)
        row (peers/peer-row eng id)
        d (:data row)
        url (some-> (:url d) str not-empty)
        me (peers/public-url-of eng)
        k (when row (key-of eng row))]
    (cond
      (not (waiting? row now)) {:status 0 :why "This peer does not wait to pair by address."}
      (not (and me k)) {:status 0 :why "This engine has no public address, or no key for this peer."}
      :else
      (let [n (fresh-nonce)
            pub (str (:own_public_key d))
            resp (post! url "/api/-/peers/greet"
                        {:address me :peer (str id) :public_key pub :nonce n
                         :signature (peers/sign k (hello-text me (str id) pub n))})
            body (:body resp)
            status (long (or (:status resp) 0))]
        (cond
          (and (peers/ok? resp) (map? body) (string? (:peer body))
               (signed-by? (:public_key body) (welcome-text n me url (:peer body)) (:signature body)))
          (pair! eng id (:public_key body) (:peer body))

          (peers/ok? resp)
          (waits! eng id (str "The engine at " url " answered this engine's hello with no signature its key proves; this engine did not pair."))

          (= 403 status)
          (waits! eng id (if (:pairing_nonce_hash d)
                           ;; a row that holds a code: the two ways to mend it (R-1.30)
                           (str "The engine at " url " does not expect this engine yet. " (peers/mend-pairing me)
                                " This engine says hello again each minute.")
                           (str "The engine at " url " does not expect this engine yet: a person there makes a peer with the url "
                                me ". This engine says hello again each minute.")))

          (zero? status)
          (waits! eng id (str "The engine at " url " did not answer (" (why resp) "). This engine says hello again each minute."))

          :else
          (waits! eng id (str "The engine at " url " refused this engine's hello: " (why resp))))
        resp))))

(defn greet-each!
  "Say hello for each row that waits to pair by address, and write the
  end of the 24 hours on each that waited them out (R-1.30b). The
  minute tick calls it."
  [eng]
  (let [now (Instant/now)]
    (doseq [row (peer-rows eng)]
      (cond
        (waiting? row now)
        (try (greet! eng (:id row)) (catch Exception _ nil))

        (ended? row now)
        (peers/refused! eng (:id row)
                        (str "The " peers/greet-hours " hours ended and the engine at " (get-in row [:data :url])
                             " did not pair; this engine says hello no more. Retire this peer and make a new one to try again."))))))

;; ── the engine that is greeted (R-1.30a steps 2 to 4) ──────────────────────

(defn- refuse! [type status title detail]
  (throw (p/problem type status title {:detail detail})))

(defn- not-expected! []
  (refuse! :not-expected 403 "Not expected" not-expected))

(defn- expecting
  "This engine's rows that wait for a hello from `address`."
  [eng address now]
  (filterv #(and (waiting? % now) (peers/same-address? (get-in % [:data :url]) address))
           (peer-rows eng)))

(defn- no-pairing! [eng id status type sentence]
  (waits! eng id sentence)
  (refuse! type status "Not paired" sentence))

(defn- answered-before
  "This engine's ONE row already paired by address with the hello's key,
  row and address, whose answer the greeter may have lost; else nil."
  [eng address peer public-key]
  (let [rows (filterv #(let [d (:data %)]
                         (and (not= "retired" (some-> (:state %) name))
                              (= "address" (:paired_by d))
                              (= public-key (:peer_public_key d))
                              (= peer (some-> (:remote_id d) str))
                              (peers/same-address? (:url d) address)))
                      (peer-rows eng))]
    (when (= 1 (count rows)) (first rows))))

(defn- welcome
  "The signed answer of `row` to a hello: its key and its id, no more."
  [row k nonce address me]
  (let [id (str (:id row))]
    {:peer id
     :public_key (str (get-in row [:data :own_public_key]))
     :signature (peers/sign k (welcome-text nonce address me id))}))

(defn greeted
  "A hello, judged: the signed answer of the one row that expected it,
  once the url that row names proved the hello's key; the same answer
  again, with no proof call and no write, from the one row already
  paired by address with that key, row and address (its first answer was
  lost); or the one refusal, which writes nothing."
  [eng doc now]
  (let [{:keys [address peer public_key nonce signature]} (when (map? doc) doc)
        me (peers/public-url-of eng)]
    (when-not (and me
                   (every? #(and (string? %) (not (str/blank? %))) [address peer public_key nonce])
                   (signed-by? public_key (hello-text address peer public_key nonce) signature))
      (not-expected!))
    (if-some [row (answered-before eng address peer public_key)]
      ;; the first answer was lost: answer again with the key the row holds
      (let [k (key-of eng row)]
        (when-not (and k (signed-by? (get-in row [:data :peer_public_key])
                                     (hello-text address peer public_key nonce) signature))
          (not-expected!))
        (welcome row k nonce address me))
    (let [rows (expecting eng address now)
          row (first rows)
          k (when row (key-of eng row))]
      (when-not (and (= 1 (count rows)) k)
        (not-expected!))
      (let [id (str (:id row))
            url (str (get-in row [:data :url]))
            n (fresh-nonce)
            ;; THE ROW'S url, never the hello's address (R-1.30b)
            resp (post! url "/api/-/peers/proof" {:peer peer :nonce n :address me})
            body (:body resp)]
        (cond
          (not (and (peers/ok? resp) (map? body)))
          (no-pairing! eng id 409 :no-proof
                       (str "The engine at " url " gave no proof for the hello that named it (" (why resp)
                            "); this engine did not pair."))

          (not= public_key (:public_key body))
          (no-pairing! eng id 409 :another-key
                       (str "The engine at " url " proved a key other than the one its hello gave; this engine did not pair. A person there retires that peer and makes a new one."))

          (not (signed-by? public_key (proof-text n url me) (:signature body)))
          (no-pairing! eng id 409 :no-proof
                       (str "The engine at " url " gave a proof its key does not sign; this engine did not pair."))

          :else
          (do (pair! eng id public_key peer)
              (welcome row k nonce address me))))))))

(defn proved
  "The proof a greeted engine asks for: for this engine's row `peer`, when
  it waits for a hello from `address`, its public key and its signature
  over the asker's nonce and the two addresses; else 404."
  [eng doc now]
  (let [{:keys [peer nonce address]} (when (map? doc) doc)
        me (peers/public-url-of eng)
        row (when (and (string? peer) (not (str/blank? peer)))
              (try (peers/peer-row eng peer) (catch Exception _ nil)))
        k (when row (key-of eng row))]
    (when-not (and me k (string? nonce) (not (str/blank? nonce))
                   (waiting? row now)
                   (peers/same-address? (get-in row [:data :url]) address))
      (refuse! :no-such-pairing 404 "No such pairing" "No peer here waits to pair with that address."))
    {:public_key (str (get-in row [:data :own_public_key]))
     :signature (peers/sign k (proof-text nonce me address))}))
