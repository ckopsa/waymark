(ns localfire.main
  "`clojure -M:serve [config.edn]` (R-4.1), or `clojure -M:serve pull
  --engine <url> --link <id>` with no file (§13).

  It does four things and then blocks: read the config, refuse to start
  without a token, name the runs that were in flight at the last stop,
  and stand the server up, with a pull loop beside it for each engine
  the config's `:pull` names (§13, R-13.7). The refusals are exit 2 with one sentence on the
  error stream, because a server that came up without its token and
  answered 401 to every fire would put `broken` on every schedule row
  in the house. A localfire that only pulls needs no push token.

  With `:relay` it also runs as a relay (docs/spec-relay.md), and with
  `:relay` alone it runs as nothing else: no server, no routine. It
  refuses to start while the relay's key file is missing or readable by
  others. `clojure -M:serve relay-key [config.edn]` makes that key."
  (:require [clojure.string :as str]
            [localfire.config :as config]
            [localfire.people :as people]
            [localfire.pull :as pull]
            [localfire.relay :as relay]
            [localfire.runs :as runs]
            [localfire.server :as server])
  (:gen-class))

(defn- die! [msg]
  (binding [*out* *err*] (println msg))
  (System/exit 2))

(defn- load-config
  "`localfire pull --engine <url> --link <id>` builds its config from
  the flags (§13); anything else names an EDN file."
  [args]
  (if (= "pull" (first args))
    (config/normalize (config/pull-config-map (rest args)))
    (config/load-config (config/config-path args))))

(defn- check-relay!
  "No start while the relay's key file is missing, readable by others,
  or not a key."
  [cfg]
  (when-let [why (some-> (:relay cfg) :key-file relay/key-refusal)]
    (die! (str "localfire: " why))))

(defn- start-relay!
  [cfg]
  (when-let [r (:relay cfg)]
    (relay/start! r)
    (println (str "localfire relay=" (:relay-id r) " engine=" (:engine-url r)
                  " servers=" (or (some->> (seq (:servers r)) (map :name) (str/join ","))
                                  "none")))))

(defn- relay-key!
  "`localfire relay-key [config.edn]`: the key pair at the config's
  `:relay :key-file`, made when it is not there, and its public key on
  the first line of the output, as the `relay` row takes it. The private
  key is never printed."
  [args]
  (let [cfg (try (config/load-config (config/config-path args))
                 (catch clojure.lang.ExceptionInfo e
                   (die! (str "localfire: " (ex-message e)))))
        kf  (or (get-in cfg [:relay :key-file])
                (die! "localfire: the config has no :relay, so it names no :key-file."))
        {:keys [made? public]} (try (relay/make-key! kf)
                                    (catch Exception e
                                      (die! (str "localfire: the key file " kf
                                                 " could not be made: " (ex-message e)))))]
    (println public)
    (println (str (if made? "The key pair is new, in " "The key pair in ") kf
                  (when-not made? " is kept")
                  ": create the relay row with this public_key (kind relay, action create,"
                  " input {name, public_key}) and put its id in :relay :relay-id."))))

(defn- serve!
  "The server, a pull loop beside it for each engine, and the relay
  beside them when the config names one."
  [cfg]
  (let [token      (config/token)
        ;; R-13.7: one entry for each engine this localfire pulls from
        pulls      (:pulls cfg)]
    (when (and (str/blank? token) (empty? pulls))
      (die! "localfire: LOCALFIRE_TOKEN is empty, and the server reads its bearer from nowhere else."))
    ;; R-13.2, R-13.8: an entry whose token is not there yet waits in its
    ;; own loop; only a lone entry with no push door beside it is no start
    (when-let [why (config/pull-start-refusal pulls token)]
      (die! (str "localfire: " why)))
    ;; R-12.2: a sign-in with nowhere safe to keep the token is no start
    (when (and (or (:oidc cfg) (:solo cfg)) (nil? (people/env-key)))
      (die! (str "localfire: the config has " (if (:solo cfg) ":solo" ":oidc")
                 ", and neither LOCALFIRE_TOKEN_KEY nor the file LOCALFIRE_TOKEN_KEY_FILE names"
                 " holds a base64 AES key of 32 bytes.")))
    (check-relay! cfg)
    ;; R-5.6, before the first fire of this life
    (let [lost (runs/mark-lost! (:runs-dir cfg))
          ;; first-run R-5.5: a solo localfire's runs go under its stored
          ;; token, so the machine's own login is not probed
          st   (server/start! {:config cfg :token token :check? (not (:solo cfg))
                               :sign-in {:key    (people/env-key)
                                         :secret (people/env-secret)}})]
      ;; R-13.7: a loop for each engine; each token is read again on
      ;; every 401, so a rotated token needs no restart
      (doseq [p pulls]
        (pull/start! st p #(config/pull-token p)
                     ;; first-run R-5.5: idle until a Claude token is stored
                     (if (:solo cfg) {:ready? #(people/solo-ready? (:people st))} {})))
      ;; R-12.12: a loop for each person who stored a pull link
      (when (and (:people st) (:person-pull-url cfg))
        (pull/start-people! st (:person-pull-url cfg)))
      (start-relay! cfg)
      (println (str "localfire listening on " (:port st)
                    " public-url=" (:public-url cfg)
                    " routines=" (str/join "," (sort (keys (:routines cfg))))
                    " pull=" (or (some->> (seq pulls) (map :link-id) (str/join ",")) "off")
                    " solo=" (cond (not (:solo cfg)) "off"
                                   (people/solo-ready? (:people st)) "ready"
                                   :else "idle")
                    " lost=" lost
                    " credential=" (:ok @(:credential st))
                    " login=" (:ok (:login @(:credential st)))))
      @(promise))))

(defn -main [& args]
  (if (= "relay-key" (first args))
    (relay-key! (rest args))
    (let [cfg (try (load-config args)
                   (catch clojure.lang.ExceptionInfo e
                     (die! (str "localfire: " (ex-message e)))))]
      (if (:relay-only cfg)
        (do (check-relay! cfg)
            (start-relay! cfg)
            @(promise))
        (serve! cfg)))))
