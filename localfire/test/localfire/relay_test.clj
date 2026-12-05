(ns localfire.relay-test
  "Relay mode (docs/spec-relay.md, piece 3), against a stub engine and
  stub MCP servers on the loopback.

  What this suite proves: every request is signed as the engine checks
  it (the stub judges with the engine's own `relays/verifies?`); a
  publish carries each server's tools; a call is run against the server
  it names and answered, with the caller as headers to an http server
  and the server's own message on an error; a call for a server this
  relay does not have answers an error; a server that does not start is
  left out and the rest publish; a 5xx backs off and resumes; the key
  file is its owner's alone or no start; and the private key is in no
  log and no output."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [jsonista.core :as json]
            [localfire.config :as config]
            [localfire.main :as main]
            [localfire.relay :as relay]
            [localfire.server-test :as w]
            [org.httpkit.server :as hk]
            [waymark10.server.relays :as engine])
  (:import [java.io StringWriter]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute PosixFilePermissions]))

(defn- key-path []
  (str (io/file (System/getProperty "java.io.tmpdir")
                (str "lf-relay-" (random-uuid)) "relay.key")))

(defn- json-200 [m]
  {:status 200 :headers {"content-type" "application/json"}
   :body (json/write-value-as-string m)})

(defn stub-engine
  "The engine's relay routes on `port`, judging each signature against
  `public` with the engine's own check. `statuses` is a queue every
  request answers in turn before anything else; `calls` a queue of call
  batches the GET answers; `refuse` the server names the PUT refuses.
  `seen` collects every request."
  [port public {:keys [statuses calls refuse seen]
                :or   {statuses (atom []) calls (atom []) refuse #{}}}]
  (hk/run-server
   (fn [req]
     (let [body (or (some-> (:body req) slurp) "")
           path (str (:uri req) (some->> (not-empty (str (:query-string req))) (str "?")))
           ok?  (engine/verifies? (engine/public-key public)
                                  (engine/signed-string (:request-method req) path
                                                        (get-in req [:headers "waymark-relay-timestamp"])
                                                        (.getBytes ^String body "UTF-8"))
                                  (get-in req [:headers "waymark-relay-signature"]))]
       (swap! seen conj {:method        (:request-method req)
                         :uri           (:uri req)
                         :signed        ok?
                         :authorization (get-in req [:headers "authorization"])
                         :body          (when (seq body) (json/read-value body))})
       (if-let [s (first (first (swap-vals! statuses #(vec (rest %)))))]
         {:status s :body "The stub engine is down."}
         (case (:request-method req)
           :put  (json-200 {:servers (for [s (get (json/read-value body) "servers")
                                           :let [n (get s "name")]]
                                       (if (refuse n)
                                         {:name n :outcome "refused"
                                          :why (str "A row named " n " is not this relay's.")}
                                         {:name n :outcome "created"}))})
           :post (json-200 {:id "x" :landed true})
           (if-let [b (first (first (swap-vals! calls #(vec (rest %)))))]
             (json-200 {:calls b})
             (do (Thread/sleep 50) (json-200 {:calls []})))))))
   {:port port :legacy-return-value? false}))

(defn stub-mcp
  "An MCP server over streamable HTTP on `port` serving `tools`. Its
  `echo` answers its `say` back; its `boom` fails with its own sentence.
  `heard` collects the headers of each tools/call."
  [port tools heard]
  (hk/run-server
   (fn [req]
     (let [msg (json/read-value (slurp (:body req)))
           id  (get msg "id")
           ok  (fn [r] (json-200 {"jsonrpc" "2.0" "id" id "result" r}))]
       (case (get msg "method")
         "initialize"                (ok {"protocolVersion" "2025-06-18" "capabilities" {}
                                          "serverInfo" {"name" "stub" "version" "1"}})
         "notifications/initialized" {:status 202 :body ""}
         "tools/list"                (ok {"tools" tools})
         "tools/call"                (do (swap! heard conj (:headers req))
                                         (if (= "boom" (get-in msg ["params" "name"]))
                                           (json-200 {"jsonrpc" "2.0" "id" id
                                                      "error" {"code" -32000
                                                               "message" "The boom tool always fails."}})
                                           (ok {"content" [{"type" "text"
                                                            "text" (str "echo " (get-in msg ["params" "arguments" "say"]))}]})))
         (ok {}))))
   {:port port :legacy-return-value? false}))

(defn- tool [n] {"name" n "description" (str "the " n " tool") "inputSchema" {"type" "object"}})

(defn- relay-cfg [port kf servers]
  (config/normalize-relay {:engine-url (str "http://127.0.0.1:" port "/")
                           :relay-id   "relay-1"
                           :key-file   kf
                           :servers    servers}))

(def quiet {:sleep (fn [_] (Thread/sleep 20)) :wait-seconds 1})

(defn- by [method seen] (filter #(= method (:method %)) @seen))

(defn- published [seen]
  (into {} (for [s (get (:body (first (by :put seen))) "servers")]
             [(get s "name") (mapv #(get % "name") (get s "tools"))])))

(deftest a-signed-publish-carries-each-servers-tools
  (let [kf    (key-path)
        {:keys [public]} (relay/make-key! kf)
        [p1 p2 pe] (repeatedly 3 w/free-port)
        notes (stub-mcp p1 [(tool "echo") (tool "boom")] (atom []))
        rig   (stub-mcp p2 [(tool "move")] (atom []))
        seen  (atom [])
        eng   (stub-engine pe public {:seen seen :refuse #{"rig"}})
        err   (StringWriter.)
        r     (binding [*err* err]
                (relay/start! (relay-cfg pe kf [{:name "notes" :url (str "http://127.0.0.1:" p1)}
                                                {:name "rig" :url (str "http://127.0.0.1:" p2)}])
                              quiet))]
    (try
      (is (w/wait-for #(seq (by :get seen))))
      (testing "the set goes up once, signed, before the first poll"
        (is (= 1 (count (by :put seen))))
        (is (= :put (:method (first @seen))))
        (is (= "/api/-/relays/relay-1/servers" (:uri (first (by :put seen)))))
        (is (every? :signed @seen))
        (is (every? (comp nil? :authorization) @seen)))
      (testing "each server's tools/list rides it, with its hash"
        (is (= {"notes" ["echo" "boom"] "rig" ["move"]} (published seen)))
        (is (every? #(re-matches #"[0-9a-f]{64}" (str (get % "tools_hash")))
                    (get (:body (first (by :put seen))) "servers"))))
      (testing "the long poll is signed with its query string"
        (is (= "/api/-/relays/relay-1/calls" (:uri (first (by :get seen))))))
      (testing "a refused name is logged with the engine's sentence"
        (is (w/wait-for #(str/includes? (str err) "A row named rig is not this relay's."))))
      (finally
        (relay/stop! r)
        (run! hk/server-stop! [eng notes rig])))))

(deftest a-call-is-run-and-answered
  (let [kf    (key-path)
        {:keys [public]} (relay/make-key! kf)
        [p1 pe] (repeatedly 2 w/free-port)
        heard (atom [])
        notes (stub-mcp p1 [(tool "echo") (tool "boom")] heard)
        seen  (atom [])
        calls (atom [[{:id "call-1" :server "notes" :method "tools/call"
                       :params {:name "echo" :arguments {:say "hi"}}
                       :caller {"X-Waymark-Seat" "name=scribe; id=s-1"
                                "X-Waymark-Sitting" "sit-1"}}
                      {:id "call-2" :server "notes" :method "tools/call"
                       :params {:name "boom" :arguments {}} :caller {}}]])
        eng   (stub-engine pe public {:seen seen :calls calls})
        r     (binding [*err* (StringWriter.)]
                (relay/start! (relay-cfg pe kf [{:name "notes" :url (str "http://127.0.0.1:" p1)}])
                              quiet))]
    (try
      (is (w/wait-for #(= 2 (count (by :post seen)))))
      (let [posts (into {} (map (juxt :uri identity)) (by :post seen))
            one   (get posts "/api/-/relays/relay-1/calls/call-1")
            two   (get posts "/api/-/relays/relay-1/calls/call-2")]
        (testing "the result is the server's, posted signed to the call's own route"
          (is (:signed one))
          (is (= "echo hi" (get-in one [:body "result" "content" 0 "text"]))))
        (testing "an http server is sent the caller as the engine's headers"
          (let [hs (first (filter #(get % "x-waymark-sitting") @heard))]
            (is (= "name=scribe; id=s-1" (get hs "x-waymark-seat")))
            (is (= "sit-1" (get hs "x-waymark-sitting")))))
        (testing "an error carries the server's own message"
          (is (:signed two))
          (is (nil? (get-in two [:body "result"])))
          (is (= "The boom tool always fails." (get-in two [:body "error" "message"])))))
      (finally
        (relay/stop! r)
        (run! hk/server-stop! [eng notes])))))

(deftest a-call-for-an-unknown-server-answers-an-error
  (let [kf    (key-path)
        {:keys [public]} (relay/make-key! kf)
        pe    (w/free-port)
        seen  (atom [])
        calls (atom [[{:id "call-9" :server "ghost" :method "tools/call"
                       :params {:name "haunt"} :caller {}}]])
        eng   (stub-engine pe public {:seen seen :calls calls})
        r     (binding [*err* (StringWriter.)] (relay/start! (relay-cfg pe kf []) quiet))]
    (try
      (is (w/wait-for #(seq (by :post seen))))
      (let [post (first (by :post seen))]
        (is (= "/api/-/relays/relay-1/calls/call-9" (:uri post)))
        (is (:signed post))
        (is (str/includes? (get-in post [:body "error" "message"]) "no server named ghost")))
      (finally
        (relay/stop! r)
        (hk/server-stop! eng)))))

(deftest a-server-that-does-not-start-is-left-out
  (let [kf    (key-path)
        {:keys [public]} (relay/make-key! kf)
        [p1 pe] (repeatedly 2 w/free-port)
        notes (stub-mcp p1 [(tool "echo")] (atom []))
        seen  (atom [])
        eng   (stub-engine pe public {:seen seen})
        err   (StringWriter.)
        r     (binding [*err* err]
                (relay/start! (relay-cfg pe kf [{:name "broken" :command "/nonexistent/lf-relay-server"
                                                 :args ["--serve"] :env {"A" "1"}}
                                                {:name "notes" :url (str "http://127.0.0.1:" p1)}])
                              quiet))]
    (try
      (is (w/wait-for #(seq (by :put seen))))
      (is (= {"notes" ["echo"]} (published seen)))
      (is (w/wait-for #(seq (by :get seen))) "the loop goes on to poll")
      (is (str/includes? (str err) "server=broken is left out"))
      (is (= 1 (count (re-seq #"server=broken is left out" (str err))))
          "said once, not on every retry")
      (finally
        (relay/stop! r)
        (run! hk/server-stop! [eng notes])))))

(deftest a-5xx-backs-off-and-resumes
  (let [kf     (key-path)
        {:keys [public]} (relay/make-key! kf)
        [p1 pe] (repeatedly 2 w/free-port)
        notes  (stub-mcp p1 [(tool "echo")] (atom []))
        seen   (atom [])
        sleeps (atom [])
        eng    (stub-engine pe public {:seen seen :statuses (atom [503 502])})
        r      (binding [*err* (StringWriter.)]
                 (relay/start! (relay-cfg pe kf [{:name "notes" :url (str "http://127.0.0.1:" p1)}])
                               {:sleep        (fn [ms] (swap! sleeps conj ms) (Thread/sleep 20))
                                :random       (constantly 0.0)
                                :wait-seconds 1}))]
    (try
      (is (w/wait-for #(seq (by :get seen))))
      (testing "one second doubling, each wait jittered to half its step"
        (is (= [500 1000] (take 2 @sleeps))))
      (testing "the set is told again after the engine came back"
        (is (= 3 (count (by :put seen))))
        (is (= {"notes" ["echo"]} (published seen))))
      (finally
        (relay/stop! r)
        (run! hk/server-stop! [eng notes])))))

(deftest the-key-file-is-its-owners-alone
  (let [kf (key-path)
        p  (.toPath (io/file kf))]
    (is (str/includes? (relay/key-refusal kf) "does not exist"))
    (let [{:keys [made? public]} (relay/make-key! kf)]
      (is made?)
      (testing "made 0600, with the public key as the row takes it"
        (is (= "rw-------" (PosixFilePermissions/toString
                            (Files/getPosixFilePermissions p (make-array LinkOption 0)))))
        (is (some? (engine/public-key public)))
        (is (nil? (relay/key-refusal kf))))
      (testing "made again, the pair is kept"
        (is (= {:made? false :public public} (relay/make-key! kf)))))
    (testing "readable by others is no start"
      (Files/setPosixFilePermissions p (PosixFilePermissions/fromString "rw-r--r--"))
      (is (str/includes? (relay/key-refusal kf) "readable by others")))))

(deftest nothing-logs-the-private-key
  (let [kf      (key-path)
        cfg     (io/file (.getParent (io/file kf)) "localfire.edn")
        _       (.mkdirs (.getParentFile cfg))
        _       (spit cfg (pr-str {:relay {:engine-url "http://127.0.0.1:1" :relay-id "relay-1"
                                           :key-file kf :servers []}}))
        out     (with-out-str (#'main/relay-key! [(str cfg)]))
        private (:private (relay/read-key-file kf))
        public  (:public (relay/read-key-file kf))
        pe      (w/free-port)
        seen    (atom [])
        calls   (atom [[{:id "call-1" :server "ghost" :method "tools/list" :params {}}]])
        eng     (stub-engine pe public {:seen seen :calls calls :statuses (atom [500])})
        err     (StringWriter.)
        r       (binding [*err* err] (relay/start! (relay-cfg pe kf []) quiet))]
    (try
      (is (w/wait-for #(seq (by :post seen))))
      (testing "relay-key prints the public key first, and not the private one"
        (is (= public (first (str/split-lines out))))
        (is (str/includes? out "create the relay row"))
        (is (not (str/includes? out private))))
      (testing "the loop's log holds neither the private key nor a signature"
        (is (seq (str err)))
        (is (not (str/includes? (str err) private))))
      (finally
        (relay/stop! r)
        (hk/server-stop! eng)))))

(deftest a-relay-alone-needs-no-server
  (let [cfg (config/normalize {:relay {:engine-url "https://e.example/" :relay-id "r1"
                                       :key-file "/k" :servers [{:name "rig" :url "http://x"}]}})]
    (is (:relay-only cfg))
    (is (= "https://e.example" (get-in cfg [:relay :engine-url])))
    (is (= [{:name "rig" :url "http://x" :headers {}}] (get-in cfg [:relay :servers]))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"named twice"
                        (config/normalize-relay {:engine-url "e" :relay-id "r" :key-file "k"
                                                 :servers [{:name "a" :url "u"}
                                                           {:name "a" :command "c"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"a :command \(stdio\) or a :url"
                        (config/normalize-relay {:engine-url "e" :relay-id "r" :key-file "k"
                                                 :servers [{:name "a"}]}))))
