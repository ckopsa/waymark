(ns localfire.config
  "The one EDN file the server reads (R-4.2), and the one variable it
  reads the bearer token from (R-4.3).

  The split is the point. The file holds the port, the public URL, the
  place, the runs directory and the routines — all of it dull enough
  to commit or to hand a person — and the token is never in it,
  because a config file is the thing that gets copied into a ticket. A
  bad file is a refusal to start with one sentence, not a server that
  answers half the routes."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [localfire.prompt :as prompt]))

(def default-mcp-name
  "The MCP server's name, the cloud connector's own, so a run's tools
  are `mcp__Waymark__…` as the seats' instructions spell them."
  "Waymark")

(def default-allowed-tools
  "What a run may reach when the config names nothing: the engine's own
  MCP door and nothing else. The built-in tools are off (R-5.4)."
  ["mcp__Waymark__*"])

(defn- fail! [msg]
  (throw (ex-info msg {:localfire/config true})))

(defn config-path
  "The path of the config file (R-4.2): the first argument, or
  LOCALFIRE_CONFIG, or `localfire.edn` beside the working directory."
  [args]
  (or (some-> (first args) str not-empty)
      (some-> (System/getenv "LOCALFIRE_CONFIG") not-empty)
      "localfire.edn"))

(defn token
  "The bearer, from LOCALFIRE_TOKEN and from nowhere else (R-4.3)."
  []
  (some-> (System/getenv "LOCALFIRE_TOKEN") not-empty))

(defn- routine-name
  "Routine names are strings on the wire, whatever EDN spelled them."
  [k]
  (if (keyword? k) (name k) (str k)))

(def default-pull-token-env
  "The variable the pull link's token is read from when `:pull` names
  none (R-13.2)."
  "LOCALFIRE_PULL_TOKEN")

(defn pull-token
  "The pull link's token (R-13.2): from the file `:pull :token-file`
  names when it names one, read again on each call so a rotated token is
  taken up, and otherwise from the variable `:token-env` names; from
  nowhere else. nil when there is none."
  [pull]
  (if-let [f (:token-file pull)]
    (try (some-> (slurp f) str/trim not-empty)
         (catch java.io.IOException _ nil))
    (some-> (System/getenv (:token-env pull)) not-empty)))

(defn pull-token-source
  "Where `pull-token` reads the token, for a message. Never the token."
  [pull]
  (if-let [f (:token-file pull)] (str "the file " f) (:token-env pull)))

(defn pull-start-refusal
  "Why a localfire with these `pulls` and the push door's bearer `token`
  may not start (R-13.2, R-13.8), or nil. A `:pull` entry whose token
  cannot be read yet does not stop the server when another route is
  there, another entry or the push door: its loop waits for the token.
  A lone entry with no token and no push door is no start, as before."
  [pulls token]
  (let [[p & more] pulls]
    (when (and p (empty? more) (str/blank? token) (str/blank? (pull-token p)))
      (str "the config has :pull, and " (pull-token-source p)
           " is empty; the link's token is read from nowhere else."))))

(declare ^:private normalize-mcp)

(defn- normalize-pull
  "One `:pull` map (§13): the engine and the runner link this
  localfire asks for its fires, and the routine they run as. The
  link's token is not in it; only the name of its variable is. With no
  top-level `:mcp` (`home?` false) a map without its own `:mcp` gets
  the pull engine's door, so its runs present the link's token
  (R-13.7)."
  [p routine-names home?]
  (when-not (map? p)
    (fail! "the config's :pull must be a map."))
  (when (contains? p :token)
    (fail! "the config's :pull must not hold the link's token; name its variable in :token-env or its file in :token-file."))
  (let [url     (some-> (:engine-url p) str not-empty (str/replace #"/+$" ""))
        file    (some-> (:token-file p) str not-empty)
        link    (some-> (:link-id p) str not-empty)
        routine (some-> (:routine p) routine-name not-empty)]
    (when-not url
      (fail! "the config's :pull needs an :engine-url, the engine's base URL."))
    (when-not link
      (fail! "the config's :pull needs a :link-id, the pull runner link's id."))
    (when-not routine
      (fail! "the config's :pull needs a :routine, the routine its fires run as."))
    (when-not (contains? routine-names routine)
      (fail! (str "the config's :pull :routine " routine " is not under :routines.")))
    (when (and (some? (:mcp p)) (not (map? (:mcp p))))
      (fail! "the config's :pull :mcp must be a map, the pull engine's MCP door."))
    (cond-> {:engine-url url
             :link-id    link
             :routine    routine
             :token-env  (or (some-> (:token-env p) str not-empty) default-pull-token-env)}
      ;; the file wins over the variable when both are named
      file (assoc :token-file file)
      ;; the door a pulled fire's run reaches; absent, the top-level :mcp
      ;; its :url defaults to the pull engine's own door; with no
      ;; top-level :mcp every pull has a door of its own (R-13.7)
      (or (some? (:mcp p)) (not home?))
      (assoc :mcp (normalize-mcp
                   (update (or (:mcp p) {}) :url
                           #(or (some-> % str not-empty) (str url "/api/-/mcp")))
                   ":pull :mcp"))
      ;; LP3: where the pull journal lives; the state dir's file without it
      (some-> (:journal p) str not-empty) (assoc :journal (str (:journal p))))))

(defn- normalize-pulls
  "`:pull` as one map, or as a list of maps, one for each engine this
  localfire pulls from (R-13.7) → a vector of normalized pull maps.
  Each entry names its own link, so no link is named twice."
  [p routine-names home?]
  (when (and (sequential? p) (empty? p))
    (fail! "the config's :pull list must name at least one engine."))
  (let [ps  (mapv #(normalize-pull % routine-names home?)
                  (if (sequential? p) p [p]))
        dup (some (fn [[l n]] (when (> n 1) l)) (frequencies (map :link-id ps)))]
    (when dup
      (fail! (str "the config's :pull names the link " dup
                  " more than once; each engine's entry has its own link.")))
    ps))

(defn- first-pull
  "The first entry of a raw `:pull`, a map or a list of maps."
  [p]
  (if (sequential? p) (first p) p))

(defn- normalize-routine [nm r]
  (when-not (map? r)
    (fail! (str "the routine " nm " must be a map in the config.")))
  (let [model (some-> (:model r) str not-empty)]
    (when-not model
      (fail! (str "the routine " nm " needs a :model in the config.")))
    {:name             nm
     :model            model
     :max-concurrent   (long (or (:max-concurrent r) 1))
     :max-run-seconds  (long (or (:max-run-seconds r) 3600))
     :prompt           (or (some-> (:prompt r) str not-empty)
                           prompt/routine-prompt)}))

(defn- normalize-oauth
  "The `:mcp` map's optional `:oauth` (R-8.2): the fixed client a
  person signed in with, for a door that refuses dynamic registration.
  `where` names the `:mcp` map, for the message."
  [where o]
  (when-not (map? o)
    (fail! (str "the config's " where " :oauth must be a map.")))
  (let [client-id (:client-id o)
        port      (:callback-port o)]
    (when-not (and (string? client-id) (not (str/blank? client-id)))
      (fail! (str "the config's " where " :oauth needs a :client-id, as a non-empty string.")))
    (when-not (pos-int? port)
      (fail! (str "the config's " where " :oauth needs a :callback-port, as a positive integer.")))
    {:client-id client-id :callback-port (long port)}))

(defn- normalize-headers
  "The `:mcp` map's optional `:headers`: the identity a run presents at
  a door with no OIDC — X-Waymark-Principal, X-Waymark-Actor-Type,
  X-Waymark-Acts-For — written as they are into each run's mcp.json."
  [where h]
  (when-not (and (map? h) (seq h))
    (fail! (str "the config's " where " :headers must be a non-empty map.")))
  (when-not (every? (fn [[k v]]
                      (and (or (string? k) (keyword? k))
                           (not (str/blank? (name k)))
                           (string? v) (not (str/blank? v))))
                    h)
    (fail! (str "the config's " where " :headers must map each header name to a non-empty string.")))
  (into {} (map (fn [[k v]] [(name k) v])) h))

(defn- normalize-header-files
  "The `:mcp` map's optional `:header-files`: each header name to the
  file that holds its value, read every time a run's mcp.json is
  written, so a value written later — the owner a claim keeps — is
  taken up with no restart."
  [where h]
  (when-not (and (map? h) (seq h)
                 (every? (fn [[k v]]
                           (and (or (string? k) (keyword? k))
                                (not (str/blank? (name k)))
                                (string? v) (not (str/blank? v))))
                         h))
    (fail! (str "the config's " where " :header-files must map each header name to a file path.")))
  (into {} (map (fn [[k v]] [(name k) v])) h))

(defn- normalize-mcp
  "One `:mcp` map — the top-level door, or the `:pull` map's own —
  with its name filled in. `:oauth` absent means no oauth block in the
  run's MCP entry; `:headers` absent means no headers block. The two are
  one or the other: a door signs a run in one way."
  [mcp where]
  (when (and (some? (:oauth mcp))
             (or (some? (:headers mcp)) (some? (:header-files mcp))))
    (fail! (str "the config's " where " takes :oauth or :headers, not both.")))
  (cond-> {:name (or (some-> (:name mcp) str not-empty) default-mcp-name)
           :url  (str (:url mcp))}
    (some? (:oauth mcp))   (assoc :oauth (normalize-oauth where (:oauth mcp)))
    (some? (:headers mcp)) (assoc :headers (normalize-headers where (:headers mcp)))
    (some? (:header-files mcp))
    (assoc :header-files (normalize-header-files where (:header-files mcp)))))

(defn- normalize-oidc
  "The optional `:oidc` map (§12): the Keycloak realm a person signs in
  through, and where the sealed tokens live. No secret is in it."
  [o]
  (when-not (map? o)
    (fail! "the config's :oidc must be a map."))
  (let [issuer (some-> (:issuer o) str not-empty (str/replace #"/+$" ""))
        tokens (some-> (:tokens-dir o) str not-empty)
        engine (some-> (:engine-url o) str not-empty (str/replace #"/+$" ""))]
    (when-not issuer
      (fail! "the config's :oidc needs an :issuer, the realm's URL."))
    (when-not tokens
      (fail! "the config's :oidc needs a :tokens-dir, where the sealed tokens live."))
    (cond-> {:issuer        issuer
             :client-id     (or (some-> (:client-id o) str not-empty) "localfire-claude")
             :authorize-url (or (some-> (:authorize-url o) str not-empty)
                                (str issuer "/protocol/openid-connect/auth"))
             :token-url     (or (some-> (:token-url o) str not-empty)
                                (str issuer "/protocol/openid-connect/token"))
             :tokens-dir    tokens}
      ;; where /me registers the person's runner link (ticket eae4b907)
      engine (assoc :engine-url engine))))

(defn- normalize-solo
  "The optional `:solo` map (first-run R-5.5): R-12.2's token page for
  the one person at this machine, with no sign-in, and where its sealed
  token lives. The config's routines run under that token."
  [s]
  (when-not (map? s)
    (fail! "the config's :solo must be a map."))
  (let [tokens (some-> (:tokens-dir s) str not-empty)]
    (when-not tokens
      (fail! "the config's :solo needs a :tokens-dir, where the sealed token lives."))
    {:tokens-dir tokens}))

(defn- string-map
  "`m`, names to strings, as `what` must hold one."
  [m what]
  (when-not (or (nil? m) (map? m))
    (fail! (str what " must be a map of names to strings.")))
  (into {} (map (fn [[k v]] [(routine-name k) (str v)])) m))

(defn- normalize-relay-server
  "One local server of `:relay :servers`: stdio (`:command`, `:args`,
  `:env`) or http (`:url`, `:headers`)."
  [s]
  (when-not (map? s)
    (fail! "each entry of :relay :servers must be a map."))
  (let [nm  (some-> (:name s) routine-name not-empty)
        url (some-> (:url s) str not-empty)
        cmd (some-> (:command s) str not-empty)]
    (when-not nm
      (fail! "each server under :relay :servers needs a :name."))
    (when (and url cmd)
      (fail! (str "the relay server " nm " takes a :command or a :url, not both.")))
    (when-not (or url cmd)
      (fail! (str "the relay server " nm " needs a :command (stdio) or a :url (http).")))
    (when-not (or (nil? (:args s)) (sequential? (:args s)))
      (fail! (str "the relay server " nm "'s :args must be a list.")))
    (if url
      {:name nm :url url
       :headers (string-map (:headers s) (str "the relay server " nm "'s :headers"))}
      {:name nm :command cmd :args (mapv str (:args s))
       :env (string-map (:env s) (str "the relay server " nm "'s :env"))})))

(defn normalize-relay
  "The `:relay` section (docs/spec-relay.md, piece 3): the engine, the
  relay row's id, the key file and the local servers. The key file is
  judged when relay mode starts (`localfire.relay/key-refusal`)."
  [r]
  (when-not (map? r)
    (fail! "the config's :relay must be a map."))
  (let [engine (some-> (:engine-url r) str not-empty)
        id     (some-> (:relay-id r) str not-empty)
        kf     (some-> (:key-file r) str not-empty)
        ss     (:servers r)]
    (when-not engine
      (fail! "the :relay needs an :engine-url, the engine it publishes to."))
    (when-not id
      (fail! "the :relay needs a :relay-id, the id of its relay row."))
    (when-not kf
      (fail! "the :relay needs a :key-file, where its private key is kept."))
    (when-not (or (nil? ss) (sequential? ss))
      (fail! "the :relay's :servers must be a list."))
    (let [servers (mapv normalize-relay-server ss)]
      (when-let [twice (some (fn [[n c]] (when (> c 1) n)) (frequencies (map :name servers)))]
        (fail! (str "the relay server " twice " is named twice under :relay :servers.")))
      {:engine-url (str/replace engine #"/+$" "")
       :relay-id   id
       :key-file   kf
       :servers    servers})))

(defn- normalize-serving
  "The config of a localfire that takes fires, pushed or pulled."
  [m]
  (let [port    (:port m)
        public  (some-> (:public-url m) str not-empty)
        place   (some-> (:place m) str not-empty)
        runs    (some-> (:runs-dir m) str not-empty)
        mcp     (:mcp m)
        rs      (:routines m)]
    (when-not (integer? port)
      (fail! "the config needs a :port, as an integer."))
    (when-not public
      (fail! "the config needs a :public-url, the URL a person reaches this server at."))
    (when-not place
      (fail! "the config needs a :place, the directory each run's place is copied from."))
    (when-not (.isDirectory (io/file place))
      (fail! (str "the :place " place " is not a directory on this machine.")))
    (when-not runs
      (fail! "the config needs a :runs-dir, where run records live."))
    ;; R-13.7: the top-level door may be left out when every fire is
    ;; pulled, so each run reaches its pull engine by the link's token
    (when-not (or (and (map? mcp) (some-> (:url mcp) str not-empty))
                  (and (nil? mcp) (some? (:pull m)) (nil? (:oidc m))))
      (fail! (str "the config needs an :mcp map with a :url, the engine's MCP door."
                  " It may be left out only when every fire is pulled: with :pull, and without :oidc.")))
    (when-not (and (map? rs) (seq rs))
      (fail! "the config needs at least one routine under :routines."))
    (when-not (or (nil? (:check-seconds m)) (pos-int? (:check-seconds m)))
      (fail! "the config's :check-seconds must be a positive integer."))
    (when-not (or (nil? (:hook-via m))
                  (and (sequential? (:hook-via m))
                       (every? #(and (string? %) (not (str/blank? %))) (:hook-via m))))
      (fail! "the config's :hook-via must be a list of non-empty strings."))
    (when-not (or (nil? (:claude-home m))
                  (and (string? (:claude-home m)) (not (str/blank? (:claude-home m)))))
      (fail! "the config's :claude-home must be a non-empty string."))
    (when (and (some? (:oidc m)) (some? (:solo m)))
      (fail! "the config takes :oidc or :solo, not both: a solo localfire signs nobody in."))
    {:port          (long port)
     ;; a trailing slash on the public URL would double in every run
     ;; page link, and the engine writes that link onto the row
     :public-url    (str/replace public #"/+$" "")
     :place         place
     :runs-dir      runs
     :claude        (or (some-> (:claude m) str not-empty) "claude")
     ;; nil when every fire is pulled (R-13.7)
     :mcp           (some-> mcp (normalize-mcp ":mcp"))
     :allowed-tools (vec (or (seq (map str (:allowed-tools m)))
                             default-allowed-tools))
     ;; R-4.6: how often the credential is probed
     :check-seconds (long (or (:check-seconds m) 600))
     ;; R-5.6: the close runs the hook where the runs run. A :claude
     ;; wrapper that moves a run into a container moves its transcript
     ;; there too, so the hook goes through the same door (:hook-via)
     ;; and looks under that side's HOME (:claude-home). Absent, the
     ;; hook runs here, under this process's HOME.
     :hook-via      (vec (:hook-via m))
     :claude-home   (:claude-home m)
     ;; §12: nil without :oidc, and then no sign-in, as before
     :oidc          (some-> (:oidc m) normalize-oidc)
     ;; first-run R-5.5: nil without :solo; with it, one person's token
     ;; page, no sign-in, and the routines run under that token
     :solo          (some-> (:solo m) normalize-solo)
     ;; §12: what a person's routine runs as, with :oidc only
     :person-routine (when (:oidc m)
                       (normalize-routine "person" (or (:person-routine m) {:model "opus"})))
     ;; R-12.12: the engine a person's pull link is polled at, with
     ;; :oidc only; the :pull map's engine when the config names none
     :person-pull-url (when (:oidc m)
                        (some-> (or (some-> (:person-pull-url m) str not-empty)
                                    (some-> (first-pull (:pull m)) :engine-url str not-empty))
                                (str/replace #"/+$" "")))
     ;; §13: nil without :pull, and then localfire only takes pushes.
     ;; R-13.7: :pulls holds every engine's entry, one loop each; :pull
     ;; is the first, the one a pulled fire of no entry of its own uses
     :pulls         (if (some? (:pull m))
                      (normalize-pulls (:pull m) (set (map routine-name (keys rs)))
                                       (some? mcp))
                      [])
     :pull          (some-> (:pull m)
                            (normalize-pulls (set (map routine-name (keys rs)))
                                             (some? mcp))
                            first)
     :routines      (into {}
                          (map (fn [[k v]]
                                 (let [nm (routine-name k)]
                                   [nm (normalize-routine nm v)])))
                          rs)}))

(defn normalize
  "The config as the server uses it: every default filled in, every
  name a string, every routine complete. It throws ex-info with one
  sentence for anything it cannot make sense of. A config with `:relay`
  and neither `:routines` nor `:pull` is a relay alone
  (docs/spec-relay.md): it takes no fire, so it needs no port, place or
  routine, and it is `:relay-only`."
  [m]
  (when-not (map? m)
    (fail! "the config file must hold one EDN map."))
  (if (and (some? (:relay m)) (nil? (:routines m)) (nil? (:pull m)))
    {:relay (normalize-relay (:relay m)) :relay-only true :pulls [] :routines {}}
    (cond-> (normalize-serving m)
      (some? (:relay m)) (assoc :relay (normalize-relay (:relay m))))))

(defn load-config
  "Read and validate the config at `path`. Throws ex-info with one
  sentence, which `main` puts on the error stream before exit 2."
  [path]
  (let [f (io/file path)]
    (when-not (.isFile f)
      (fail! (str "no config file at " (.getPath f) ".")))
    (normalize
     (try (edn/read-string (slurp f))
          (catch Exception e
            (fail! (str "the config at " (.getPath f) " is not readable EDN: "
                        (ex-message e))))))))

;; ── `localfire pull` (§13): a config built from flags ────────────────

(def pull-flags
  "The flags `localfire pull` takes, each to the key it fills. Only
  --engine and --link are required."
  {"--engine"   :engine-url
   "--link"     :link-id
   "--place"    :place
   "--runs-dir" :runs-dir
   "--port"     :port
   "--model"    :model
   "--mcp-url"  :mcp-url
   "--claude"   :claude
   "--token-file" :token-file
   "--solo-tokens" :solo-tokens
   "--mcp-header" :mcp-header
   "--mcp-header-file" :mcp-header-file})

(def ^:private repeated-pull-flags
  "The pull flags that may be given more than once, each kept in order."
  #{:mcp-header :mcp-header-file})

(def default-pull-place
  "The seat place `localfire pull` copies when --place names none: the
  one the image bakes in (Dockerfile.localfire)."
  "/srv/waymark-seat")

(def pull-routine
  "The one routine `localfire pull` serves, and its fires run as."
  "pull")

(defn- parse-pull-flags [args]
  (loop [m {} [f v & more :as as] (seq args)]
    (cond
      (empty? as) m
      (not (contains? pull-flags f))
      (fail! (str "localfire pull does not take " f "; it takes "
                  (str/join ", " (sort (keys pull-flags))) "."))
      (or (nil? v) (str/starts-with? v "--"))
      (fail! (str "localfire pull's " f " needs a value."))
      :else (let [k (pull-flags f)]
              (recur (if (repeated-pull-flags k)
                       (update m k (fnil conj []) v)
                       (assoc m k v))
                     more)))))

(defn- header-flag
  "One --mcp-header or --mcp-header-file value, `Name: value`, as its
  [name value] pair."
  [flag s]
  (let [[_ k v] (re-matches #"(?s)([^:]*):(.*)" s)
        k       (some-> k str/trim)
        v       (some-> v str/trim)]
    (when (or (str/blank? k) (str/blank? v))
      (fail! (str "localfire pull's " flag " takes 'Name: value', not " s ".")))
    [k v]))

(defn- header-flags [flag vs]
  (into {} (map #(header-flag flag %)) vs))

(defn pull-config-map
  "The config map `localfire pull --engine <url> --link <id>` stands for:
  the EDN a localfire.edn with a `:pull` block would hold, built from
  the flags and the defaults, so `normalize` judges both alike. The
  link's token is read from the file --token-file names, or the one
  LOCALFIRE_PULL_TOKEN_FILE names (first-run R-4.3), or else from
  LOCALFIRE_PULL_TOKEN, as the EDN path's is. --solo-tokens makes it
  solo (first-run R-5.5): its fires run under the one Claude token its
  page keeps there, and it pulls nothing until there is one. Each
  --mcp-header `Name: value` is a header every run's mcp.json carries;
  each --mcp-header-file `Name: path` is one whose value the file at
  path holds, read as each run starts. With neither, the pull gets its
  own door at the same URL, which presents the link's token as
  `run-mcp` has it (ticket 5dacde8e)."
  [args]
  (let [f      (parse-pull-flags args)
        engine (some-> (:engine-url f) (str/replace #"/+$" "") not-empty)
        port   (if-let [p (:port f)]
                 (or (parse-long p)
                     (fail! (str "localfire pull's --port must be an integer, not " p ".")))
                 8112)
        token-file (or (:token-file f)
                       (some-> (System/getenv "LOCALFIRE_PULL_TOKEN_FILE") not-empty))
        door       {:name default-mcp-name
                    :url  (or (:mcp-url f) (str engine "/api/-/mcp"))}
        signed-in? (or (:mcp-header f) (:mcp-header-file f))]
    (when-not engine
      (fail! "localfire pull needs --engine, the engine's base URL."))
    (when-not (:link-id f)
      (fail! "localfire pull needs --link, the pull runner link's id."))
    (cond->
     {:port       port
     :public-url (str "http://127.0.0.1:" port)
     :place      (or (:place f) default-pull-place)
     :runs-dir   (or (:runs-dir f)
                     (str (System/getProperty "user.home") "/.localfire/runs"))
     :claude     (or (:claude f) "claude")
     :mcp        (cond-> door
                   (:mcp-header f)
                   (assoc :headers (header-flags "--mcp-header" (:mcp-header f)))
                   (:mcp-header-file f)
                   (assoc :header-files (header-flags "--mcp-header-file" (:mcp-header-file f))))
     :routines   {pull-routine {:model (or (:model f) "opus")}}
     :pull       (cond-> {:engine-url engine
                          :link-id    (:link-id f)
                          :routine    pull-routine}
                   token-file (assoc :token-file token-file)
                   (not signed-in?) (assoc :mcp door))}
      (:solo-tokens f) (assoc :solo {:tokens-dir (:solo-tokens f)}))))

(defn routine
  "The routine of that name, or nil — the 404 of R-5.1."
  [cfg nm]
  (get-in cfg [:routines (str nm)]))

(def runner-token-header
  "The header a pulled run presents its pull link's token in: the one
  the engine's pull doors read."
  "Waymark-Runner-Token")

(defn run-mcp
  "The door a run writes into its mcp.json: a pulled fire's is the
  `:pull` map's own `:mcp` when it names one, and every other run's is
  the top-level `:mcp`. The credential probe stays on the top-level.
  A pull door with no `:oauth`, `:headers` or `:header-files` of its
  own presents the pull link's token in `runner-token-header`, read
  now from where the pull reads it (ticket 9ef6e515). `via` is the pull
  map the fire came through (R-13.7): its own `:mcp` and token when it
  has a door, and otherwise the first `:pull` entry's. nil when there
  is no door at all: a pushed fire on a localfire with no top-level
  `:mcp`."
  ([cfg pulled?] (run-mcp cfg pulled? nil))
  ([cfg pulled? via]
   (let [pull  (when pulled? (if (:mcp via) via (:pull cfg)))
         door  (:mcp pull)
         token (when (and door (not-any? door [:oauth :headers :header-files]))
                 (pull-token pull))]
     (cond
       (nil? door) (:mcp cfg)
       token (assoc door :headers {runner-token-header token})
       :else door))))

(defn probe-mcp
  "The door the credential probe reaches (R-4.6): the top-level `:mcp`,
  or, when every fire is pulled, the first pull's door with its link's
  token, as that pull's runs reach it (R-13.7)."
  [cfg]
  (or (:mcp cfg) (run-mcp cfg true)))

(defn run-allowed-tools
  "What a run on `door` may reach: the config's `:allowed-tools`, each
  one that names the top-level door by its `mcp__<name>__` prefix named
  for `door` instead, so a pull door of another `:name` is the one the
  run reaches. On the top-level door it is `:allowed-tools` as it is."
  [cfg door]
  (let [from (str "mcp__" (or (get-in cfg [:mcp :name]) default-mcp-name) "__")
        to   (str "mcp__" (:name door) "__")]
    (mapv (fn [t]
            (let [t (str t)]
              (if (str/starts-with? t from) (str to (subs t (count from))) t)))
          (:allowed-tools cfg))))

(defn run-url
  "The run page's URL, which is what the engine writes onto the
  schedule row as `last_run_url` (R-5.2)."
  [cfg id]
  (str (:public-url cfg) "/runs/" id))
