;; Require each namespace named on the command line, in order, in one
;; JVM and with no database, and stop at the first that does not load.
;;
;;   cd waymark10 && clojure -M:test:load waymark10.foo waymark10.foo-test
;;
;; WHY. A kind-definition error — a dead-end state, a :reversible action
;; with no way back — is raised when its namespace loads, so it needs
;; no Postgres to be found. Without this it surfaced inside every test10
;; shard after the database was set up, and each round cost the whole
;; gate. scripts/load-check.sh picks the namespaces; this only loads.
;;
;; The failing namespace is printed first, then the whole cause chain:
;; a definition error is usually an ex-info wrapped in a
;; CompilerException, and the reader needs the inner message.
(defn- report! [n ^Throwable t]
  (println (str "::error title=load " n "::" n " failed to load: "
                (ex-message (or (ex-cause t) t))))
  (println (str "load: FAIL " n))
  (loop [e t]
    (when e
      (println (str "  " (.getName (class e)) ": " (ex-message e)))
      (when-let [d (ex-data e)]
        (let [s (pr-str d)]
          (println (str "    " (subs s 0 (min 500 (count s)))))))
      (recur (ex-cause e)))))

(let [nss *command-line-args*]
  (doseq [n nss]
    (try
      (require (symbol n))
      (println (str "load: ok " n))
      (catch Throwable t
        (report! n t)
        (System/exit 1))))
  (println (str "load: PASS — " (count nss) " namespace(s) loaded"))
  (shutdown-agents)
  (System/exit 0))
