(ns waymark10.peering-remote-test
  "The surface (docs/spec-peering.md § 4, piece 4): two engines in one
  JVM, paired as peers_test pairs them. The laptop serves its tickets
  to the hosted engine, whose discovery lists laptop~ticket; a power
  that goes dark ten times makes no publication and no log entry; a
  changed surface is one logged move; a server dark at boot changes no
  publication hash."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.peer-surface :as surface]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions []}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Closing is acknowledged."}
             :display {:label "Close" :order 1 :description "Close this ticket"}}}}))

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine with tickets, reachable from the other at its own url;
  `opts` adds to its config."
  ([] (engine-at {}))
  ([opts]
   (let [url (str "http://localhost:" (+ 7300 (swap! counter inc)))
         eng (engine/engine (merge-with into {:storage (memory/storage) :resources [ticket]} opts))]
     (swap! peers/handlers assoc url (engine/handler eng))
     {:eng eng :url url})))

(defn- holding!
  "Give `p` a live grant of `scope` on `eng`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- served-pair
  "The two steps of R-1.32, and the laptop's person approves its serve
  part. → {:hosted :laptop :hid :lid}. `laptop-opts` adds to the
  laptop's config, `ready` runs on it before the grant, and
  `serve-scope` is what it serves."
  ([] (served-pair {}))
  ([{:keys [laptop-opts ready serve-scope] :or {laptop-opts {} ready (fn [_]) serve-scope scope}}]
   (let [{hosted :eng hosted-url :url} (engine-at)
         {laptop :eng} (engine-at laptop-opts)
         _ (ready laptop)
         h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                              {:principal colton}))
         _ (holding! laptop colton serve-scope)
         l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                            :pairing_code (get-in h [:answer :pairing_code])
                                            :mount false :serve true :serve_scope serve-scope}
                              {:principal colton}))
         lid (str (:id l))]
     (inv/invoke! laptop :peer lid :approve {} {:principal colton})
     {:hosted hosted :laptop laptop :hid (str (:id h)) :lid lid})))

(defn- discovery-of [eng]
  (some-> ((engine/handler eng) {:request-method :get
                                 :uri "/api/.well-known/waymark"
                                 :headers {"x-waymark-principal" "colton"}})
          :body wire/read-json))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- publication
  "A publication whose powers are `tools`, each in `state`, with times
  that change on each call."
  [tools state]
  {:protocol 1
   :waymark "10"
   :discovery {:waymark "10"
               :kinds ["ticket"]
               :resources {:ticket {:href "/api/tickets" :actions ["close"]}}
               :expires_at (str (Instant/now))}
   :powers {:links (into {} (map (fn [tool]
                                   [tool {:token "mail.read"
                                          :state state
                                          :available (= "serving" state)
                                          :checked_at (str (Instant/now))}]))
                         tools)
            :actions {}}})

(defn- publish-moves
  "How many `publish` moves `thunk` makes."
  [thunk]
  (let [n (atom 0)
        invoke inv/invoke!]
    (with-redefs [inv/invoke! (fn [& args]
                                (when (= :publish (nth args 3 nil)) (swap! n inc))
                                (apply invoke args))]
      (thunk))
    @n))

(deftest the-local-discovery-lists-the-remote-kinds
  (let [{:keys [hosted laptop lid]} (served-pair)]
    (testing "the laptop publishes what peer:<id> may read (R-4.1, R-4.2)"
      (let [{:keys [status body]} (remote/publish! laptop lid)]
        (is (= 200 status) (pr-str body))
        (is (= "mirrored" (:outcome body)))
        (is (= "laptop" (:peer body)))))
    (testing "an unchanged surface is not sent again"
      (is (nil? (remote/publish! laptop lid))))
    (testing "sent again, the same surface is unchanged (R-4.10)"
      (is (= "unchanged" (get-in (remote/publish! laptop lid true) [:body :outcome]))))
    (testing "the hosted engine's discovery lists laptop~ticket (R-4.5)"
      (let [doc (discovery-of hosted)
            e (get-in doc [:resources (keyword "laptop~ticket")])]
        (is (some #{"laptop~ticket"} (:kinds doc)) (pr-str (:kinds doc)))
        (is (some #{"ticket"} (:kinds doc)) "its own kinds stay")
        (is (= "/api/-/via/laptop/tickets" (:href e)))
        (is (= "laptop" (get-in e [:peer :name])))
        (is (= "connected" (get-in e [:peer :state])))))
    (testing "hello names the dark doors, kept in memory (R-4.12)"
      (let [{:keys [status body]} (peers/hello! laptop lid)]
        (is (= 200 status) (pr-str body))
        (is (= [] (:dark body)))
        (is (= #{} (surface/dark-of lid)))))))

(deftest a-power-that-goes-dark-ten-times-makes-no-publication
  (let [{:keys [hosted hid]} (served-pair)
        row #(peers/peer-row hosted hid)
        t0 (Instant/now)
        first-answer (surface/publish! hosted (row) (publication ["mail__read"] "serving") t0)
        hash0 (get-in (row) [:data :surface_hash])
        moves (publish-moves
               #(doseq [i (range 10)]
                  (is (= "unchanged"
                         (:outcome (surface/publish! hosted (row)
                                                     (publication ["mail__read"] (if (even? i) "dark" "serving"))
                                                     (.plusSeconds t0 (* 61 (inc i)))))))))]
    (is (= "mirrored" (:outcome first-answer)))
    (is (string? hash0))
    (is (zero? moves) "no publication, so no log entry")
    (is (= hash0 (get-in (row) [:data :surface_hash])))))

(defn- mail-server
  "The laptop's email.read capability and one live mcp_server row whose
  `read` tool it admits."
  [eng]
  (inv/create! eng :capability {:token "email.read"
                                :description "email.read through a server row."
                                :enforced_by "this engine's own power door"}
               {:principal colton})
  (inv/create! eng :mcp_server {:name "mail" :transport "http" :url "http://fake.invalid/mcp/"
                                :powers [{:power "email.read" :tools ["read"] :why false}]}
               {:principal colton}))

(deftest a-server-dark-at-boot-changes-no-publication-hash
  (let [tools [{:name "read" :description "Read one message."
                :inputSchema {:type "object" :properties {:uid {:type "string"}}}}]
        {:keys [laptop lid]}
        (served-pair {:laptop-opts {:resources [caps/capability]
                                    :services {:mcp-servers
                                               {:client-fn (fn [_]
                                                             (fn [method _]
                                                               (case method
                                                                 "tools/list" {:tools tools}
                                                                 {:content [] :isError false})))}}}
                      :ready mail-server
                      :serve-scope (conj scope {:kind "email.read" :actions []})})
        pub #(remote/publication laptop (peers/peer-row laptop lid))
        live (pub)]
    (is (= :live (:state (servers/row-by-name laptop "mail"))))
    (is (some #{"mail__read"} (map name (keys (get-in live [:powers :links]))))
        (pr-str (:powers live)))
    (is (= "mirrored" (get-in (remote/publish! laptop lid) [:body :outcome])))
    ;; a restart: the memory of what was sent is gone, and the server
    ;; does not answer before the first publication
    (reset! @#'remote/sent {})
    (#'servers/darken! laptop (servers/row-by-name laptop "mail") "dark at boot")
    (is (= :dark (:state (servers/row-by-name laptop "mail"))))
    (testing "the publication answers the same hash (R-4.12)"
      (is (= (:hash live) (:hash (pub)))))
    (testing "publish! makes no publication"
      (let [answer (atom nil)
            moves (publish-moves #(reset! answer (remote/publish! laptop lid)))]
        (is (= "unchanged" (get-in @answer [:body :outcome])) (pr-str @answer))
        (is (zero? moves) "no publication, so no log entry"))
      (is (nil? (remote/publish! laptop lid)) "and the next one sends nothing"))))

(deftest a-remote-power-reaches-the-ask-and-the-powers
  (let [{:keys [hosted hid]} (served-pair)
        row #(peers/peer-row hosted hid)
        pub (-> (publication ["mail__read"] "serving")
                (assoc-in [:discovery :doors :ask] {:powers ["mail.read"]
                                                    :constraints {"mail.read" ["folder"]}
                                                    :glob_constraints {"mail.read" ["folder"]}})
                (update-in [:powers :links "mail__read"] assoc
                           :capability "mail.read" :href "/api/-/gate/mail__read"))
        doc {:links {} :actions {}}
        vis {:surface {"laptop~mail.read" {}}}
        listed #(get-in (surface/powers-merged hosted vis colton doc) [:links "laptop~mail__read"])]
    (is (= "mirrored" (:outcome (surface/publish! hosted (row) pub (Instant/now)))))
    (testing "doors.ask names the laptop's vocabulary under laptop~ (R-4.5)"
      (let [ask (surface/ask-merged hosted {:powers ["email.read"] :constraints {} :globs {}})]
        (is (= ["email.read" "laptop~mail.read"] (:powers ask)))
        (is (= ["folder"] (get (:constraints ask) "laptop~mail.read")))
        (is (= ["folder"] (get (:globs ask) "laptop~mail.read")))))
    (testing "a held laptop power is listed under laptop~, through the peer"
      (let [e (listed)]
        (is (= "laptop~mail.read" (:capability e)) (pr-str e))
        (is (= "/api/-/via/laptop/-/gate/mail__read" (:href e)))
        (is (true? (:available e)))))
    (testing "a caller who holds no laptop power sees none of its tools"
      (is (= doc (surface/powers-merged hosted {:surface {}} colton doc))))
    (testing "a second member with the same grant does not see the owner's laptop power (R-10.6)"
      (is (= doc (surface/powers-merged hosted vis sam doc))))
    (testing "a dark laptop power reads available false, with its reason (R-4.12)"
      (swap! peers/dark assoc hid #{"mail__read"})
      (try
        (let [e (listed)]
          (is (false? (:available e)))
          (is (= "The server of this power on laptop is dark." (:reason e))))
        (finally (swap! peers/dark dissoc hid))))))

(defn- door-of
  "GET `uri` on `eng` as Colton wearing grant `gid`, its body read."
  [eng gid uri]
  (let [{:keys [status body]} ((engine/handler eng) {:request-method :get
                                                     :uri uri
                                                     :headers {"x-waymark-principal" "colton"
                                                               "x-waymark-grant" gid
                                                               "accept" "application/json"}})]
    {:status status :body (some-> body wire/read-json)}))

(deftest get-gate-lists-the-laptop-tools-waymark-powers-lists
  (let [{:keys [hosted hid]} (served-pair)
        row #(peers/peer-row hosted hid)
        pub (-> (publication ["mail__read"] "serving")
                (assoc-in [:discovery :doors :ask] {:powers ["mail.read"]})
                (update-in [:powers :links "mail__read"] assoc
                           :capability "mail.read" :href "/api/-/gate/mail__read"))
        laptop-tools #(into {} (filter (fn [[k _]] (.startsWith (name k) "laptop~"))) %)]
    (is (= "mirrored" (:outcome (surface/publish! hosted (row) pub (Instant/now)))))
    (let [g (:row (inv/create! hosted :grant {:audience "colton"
                                              :scope [{:kind "laptop~mail.read" :actions []}]}
                               {:principal sam}))
          gid (str (:id g))
          _ (inv/invoke! hosted :grant gid :accept {} {:principal colton})
          gate (door-of hosted gid "/api/-/gate")
          powers (door-of hosted gid "/api/-/powers")]
      (is (= 200 (:status gate)) (pr-str gate))
      (is (= 200 (:status powers)) (pr-str powers))
      (testing "GET /api/-/gate lists the held laptop power under laptop~"
        (let [e (get-in gate [:body :links (keyword "laptop~mail__read")])]
          (is (= "laptop~mail.read" (:capability e)) (pr-str (:body gate)))
          (is (= "/api/-/via/laptop/-/gate/mail__read" (:href e)))))
      (testing "the same laptop~ tools waymark_powers lists for that grant"
        (is (seq (laptop-tools (get-in powers [:body :links]))))
        (is (= (laptop-tools (get-in powers [:body :links]))
               (laptop-tools (get-in gate [:body :links]))))
        (is (= (laptop-tools (get-in powers [:body :actions]))
               (laptop-tools (get-in gate [:body :actions]))))))))

(deftest a-changed-surface-is-one-logged-move
  (let [{:keys [hosted hid]} (served-pair)
        row #(peers/peer-row hosted hid)
        t0 (Instant/now)
        two (publication ["mail__read" "mail__send"] "serving")]
    (surface/publish! hosted (row) (publication ["mail__read"] "serving") t0)
    (testing "a new surface within the minute is a 429 with Retry-After (R-4.13)"
      (let [e (refusal #(surface/publish! hosted (row) two (.plusSeconds t0 10)))]
        (is (= 429 (:status e)) (pr-str e))
        (is (some? (get-in e [:waymark10/headers "Retry-After"])))))
    (testing "after the minute it is one logged move (R-4.11)"
      (let [moves (publish-moves
                   #(is (= "mirrored" (:outcome (surface/publish! hosted (row) two (.plusSeconds t0 61))))))]
        (is (= 1 moves))
        (is (some? (get-in (row) [:data :surface_at])))))
    (testing "a publication that names ~ is refused, and the surface stays (R-4.3)"
      (let [before (get-in (row) [:data :surface_hash])
            e (refusal #(surface/publish! hosted (row) (publication ["far~mail"] "serving")
                                          (.plusSeconds t0 200)))]
        (is (= 422 (:status e)) (pr-str e))
        (is (= before (get-in (row) [:data :surface_hash])))
        (is (some? (get-in (row) [:data :refused])))))))
