(ns waymark10.peers-address-test
  "Pairing by address (docs/spec-peering.md R-1.30a to R-1.30c): engines
  in one JVM, each with its own public address (the :peering option's
  :public-url) and reachable there through `peers/handlers`. A person on
  each writes the url of the other, and no code is used."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (com.sun.net.httpserver HttpHandler HttpServer HttpExchange)
           (java.net InetSocketAddress)
           (java.nio.charset StandardCharsets)
           (java.security KeyPair)
           (java.time Instant)
           (java.util.concurrent Executors)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions ["close"]}])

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
  "A fresh engine, reachable at its own url; that url is its public
  address unless `addressed?` is false."
  ([] (engine-at true))
  ([addressed?]
   (let [url (str "http://localhost:" (+ 8460 (swap! counter inc)))
         eng (engine/engine (cond-> {:storage (memory/storage) :resources [ticket]}
                              addressed? (assoc :peering {:public-url url})))
         h (engine/handler eng)]
     (swap! peers/handlers assoc url h)
     {:eng eng :url url :handler h})))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- member! [eng id data]
  (inv/create! eng :member (merge {:display id :actor_type "human"} data)
               {:principal members/registrar :id id}))

(defn- row-of [eng id]
  (peers/peer-row eng (str id)))

(defn- state-of [eng id]
  (some-> (:state (row-of eng id)) name))

(defn- refused-of [eng id]
  (str (get-in (row-of eng id) [:data :refused])))

(defn- peer-rows [eng]
  (let [st (:storage eng)]
    (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 50})))))

(defn- hosted-peer!
  "Colton's peer `name` at `url` on `eng`: it mounts and does not serve. → its id."
  ([eng url] (hosted-peer! eng url "laptop"))
  ([eng url nm]
   (str (:id (:row (inv/create! eng :peer {:name nm :url url :mount true :serve false}
                                {:principal colton}))))))

(defn- laptop-peer!
  "Colton's peer `hosted` at `url` on `eng`, serving `scope` → the create's answer."
  ([eng url] (laptop-peer! eng url {}))
  ([eng url more]
   (inv/create! eng :peer (merge {:name "hosted" :url url :mount false :serve true :serve_scope scope} more)
                {:principal colton})))

(defn- calls-to!
  "Record the path of each call that reaches the engine at `url`."
  [url]
  (let [seen (atom [])
        h (get @peers/handlers url)]
    (swap! peers/handlers assoc url (fn [req] (swap! seen conj (:uri req)) (h req)))
    seen))

(defn- greet-raw
  "POST `doc` to `handler`'s greet, from `source` → {:status :body}."
  ([handler doc] (greet-raw handler doc "198.51.100.7"))
  ([handler doc source] (greet-raw handler doc source nil))
  ([handler doc source forwarded]
   (let [resp (handler {:request-method :post :uri "/api/-/peers/greet"
                        :headers (cond-> {"content-type" "application/json" "accept" "application/json"}
                                   forwarded (assoc "x-forwarded-for" forwarded))
                        :remote-addr source
                        :body (wire/write-json doc)})
         b (:body resp)]
     {:status (:status resp)
      :body (try (wire/read-json (if (string? b) b (slurp b))) (catch Exception _ nil))})))

(defn- forged-hello
  "A hello signed by a key of its own, that claims `address` and row `peer`."
  [address peer]
  (let [^KeyPair kp (peers/new-key-pair)
        pub (peers/raw-public kp)
        n "a-nonce-of-the-test"]
    {:address address :peer peer :public_key pub :nonce n
     :signature (peers/sign (.getPrivate kp) (address/hello-text address peer pub n))}))

(defn- stamp! [eng id k v]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :peer (str id) {:for-update true})]
          (store/maintain! :stamp st tx :peer (str id) (assoc (:data row) k v) (:next-flip-at row)))))))

(defn- eventually
  "`f`'s first truthy answer, asked each 100 ms for up to 5 seconds, or nil."
  [f]
  (loop [n 0]
    (or (f)
        (when (< n 50)
          (Thread/sleep 100)
          (recur (inc n))))))

(defn- check-paired [hosted laptop hid lid]
  (let [h (row-of hosted hid)
        l (row-of laptop lid)]
    (testing "each row holds the other's key and row, proved by address"
      (is (= (get-in l [:data :own_public_key]) (get-in h [:data :peer_public_key])))
      (is (= (get-in h [:data :own_public_key]) (get-in l [:data :peer_public_key])))
      (is (= lid (get-in h [:data :remote_id])))
      (is (= hid (get-in l [:data :remote_id])))
      (is (= "address" (get-in h [:data :paired_by])))
      (is (= "address" (get-in l [:data :paired_by])))
      (is (some? (get-in l [:data :paired_at])))
      (is (nil? (get-in l [:data :refused])))
      (is (nil? (get-in h [:data :refused]))))
    (testing "the link is connected"
      (is (= "connected" (peers/link-of h (Instant/now))))
      (is (= "connected" (peers/link-of l (Instant/now)))))
    (testing "the serve grant is made with no approve, as the person who made the row (R-1.30c)"
      (is (= "live" (state-of laptop lid)) (refused-of laptop lid))
      (is (some? (get-in l [:data :serve_grant])))
      (is (= "colton" (get-in l [:data :approved_by]))))
    (testing "the mount lists the kinds"
      ;; the pairing's publish-soon! may hold the PUT in flight, so the
      ;; hosted engine answers this one 429: wait for the publication
      (remote/publish! laptop lid)
      (is (eventually #(str/includes? (str (get-in (row-of hosted hid) [:data :surface])) "ticket"))))))

(deftest two-engines-pair-by-address-in-either-order
  (testing "the hosted engine writes first, and the laptop's hello pairs the two"
    (let [{hosted :eng hosted-url :url} (engine-at)
          {laptop :eng laptop-url :url} (engine-at)
          hid (hosted-peer! hosted laptop-url)
          _ (grant! laptop colton scope)
          res (laptop-peer! laptop hosted-url)
          lid (str (:id (:row res)))]
      (is (nil? (get-in res [:answer :pairing_code])) "no code is shown")
      (is (= :proposed (:state (:row res))) "its serve part waits for the pairing")
      (is (some? (get-in res [:row :data :greet_until])))
      (is (= 200 (:status (address/greet! laptop lid))))
      (check-paired hosted laptop hid lid)))
  (testing "the laptop writes first; its hello waits, and the hosted engine's pairs the two"
    (let [{hosted :eng hosted-url :url} (engine-at)
          {laptop :eng laptop-url :url} (engine-at)
          _ (grant! laptop colton scope)
          lid (str (:id (:row (laptop-peer! laptop hosted-url))))]
      (is (= 403 (:status (address/greet! laptop lid))))
      (is (str/includes? (refused-of laptop lid) "does not expect this engine yet"))
      (is (str/includes? (refused-of laptop lid) laptop-url) "it names the url to write there")
      (let [hid (hosted-peer! hosted laptop-url)]
        (is (= 200 (:status (address/greet! hosted hid))))
        (check-paired hosted laptop hid lid)))))

(def ^:private read-only [{:kind "ticket" :actions []}])

(defn- grant-id!
  "A live grant of `scope` on `eng` for `p` → its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- as-colton [handler gid method uri]
  (handler {:request-method method
            :uri uri
            :headers {"x-waymark-principal" "colton"
                      "x-waymark-grant" gid
                      "accept" "application/json"}
            :body (when (= :post method) "{}")}))

(defn- body-of [answer]
  (try (some-> (:body answer) str wire/read-json) (catch Exception _ nil)))

(defn- surface-of [eng id]
  (some-> (get-in (row-of eng id) [:data :surface]) str not-empty))

(defn- check-mounted
  "Within 5 seconds of the pairing, `hosted` mounts the laptop's tickets
  with no further step, reads them, and writes none (the scope reads only)."
  [hosted hh laptop hid lid tid]
  (testing "the publication is taken within 5 seconds, with no further step"
    (is (eventually #(surface-of hosted hid)) (refused-of laptop lid))
    (is (nil? (peers/unpublished (row-of hosted hid)))))
  (let [gid (grant-id! hosted colton [{:kind "laptop~ticket" :actions []}])]
    (testing "the discovery lists the remote kind"
      (is (str/includes? (str (:body (as-colton hh gid :get "/api/.well-known/waymark"))) "laptop~ticket")))
    (testing "a query at the mount answers the laptop's tickets"
      (let [a (as-colton hh gid :get "/api/-/via/laptop/tickets")]
        (is (= 200 (:status a)) (pr-str a))
        (is (str/includes? (str (:body a)) "Fix the gate"))))
    (testing "a write through the mount is refused: the scope reads only"
      (let [a (as-colton hh gid :post (str "/api/-/via/laptop/tickets/" tid "/close"))]
        (is (not= 200 (:status a)) (pr-str a))
        (is (= "open" (some-> (store/with-tx (:storage laptop)
                                #(store/load-row (:storage laptop) % :ticket tid {}))
                              :state name)))))))

(deftest a-pairing-by-address-mounts-the-kinds-with-no-further-step
  (testing "the hosted engine writes first"
    (let [{hosted :eng hh :handler hosted-url :url} (engine-at)
          {laptop :eng laptop-url :url} (engine-at)
          _ (grant! laptop colton scope)
          tid (str (:id (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))))
          hid (hosted-peer! hosted laptop-url)
          lid (str (:id (:row (laptop-peer! laptop hosted-url {:serve_scope read-only}))))]
      (is (= 200 (:status (address/greet! laptop lid))))
      (check-mounted hosted hh laptop hid lid tid)))
  (testing "the laptop writes first"
    (let [{hosted :eng hh :handler hosted-url :url} (engine-at)
          {laptop :eng laptop-url :url} (engine-at)
          _ (grant! laptop colton scope)
          tid (str (:id (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))))
          lid (str (:id (:row (laptop-peer! laptop hosted-url {:serve_scope read-only}))))
          _ (address/greet! laptop lid)
          hid (hosted-peer! hosted laptop-url)]
      (is (= 200 (:status (address/greet! hosted hid))))
      (check-mounted hosted hh laptop hid lid tid))))

(deftest a-peer-that-serves-nothing-says-so-at-the-mount
  (let [{hosted :eng hh :handler hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (hosted-peer! hosted laptop-url)
        lid (hosted-peer! laptop hosted-url "hosted")
        gid (grant-id! hosted colton read-only)]
    (is (= 200 (:status (address/greet! laptop lid))))
    (Thread/sleep 300)
    (testing "a row that mounts and does not serve is live with no approve"
      (is (= "live" (state-of hosted hid)))
      (is (= "live" (state-of laptop lid))))
    (testing "no kind of the laptop is listed, and the row's page says why"
      (is (nil? (surface-of hosted hid)))
      (is (str/includes? (str (peers/unpublished (row-of hosted hid))) "laptop has published nothing"))
      (is (not (str/includes? (str (:body (as-colton hh gid :get "/api/.well-known/waymark"))) "laptop~"))))
    (testing "the mount answers the sentence, not No kind"
      (let [a (as-colton hh gid :get "/api/-/via/laptop/tickets")
            detail (str (:detail (body-of a)))]
        (is (= 404 (:status a)))
        (is (str/includes? detail "laptop has published nothing to this engine yet") (pr-str a))
        (is (not (str/includes? detail "No kind")))))))

(defn- pairing-of
  "A peer row's data without the fields :publish writes: the pairing's
  publish-soon! may land the laptop's surface on the hosted row at any
  moment, and that write is not the greet's."
  [row]
  (dissoc (:data row) :surface :surface_hash :surface_at :refused))

(deftest a-lost-answer-is-given-again
  (let [{hosted :eng hosted-url :url hh :handler} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (hosted-peer! hosted laptop-url)
        _ (grant! laptop colton scope)
        lid (str (:id (:row (laptop-peer! laptop hosted-url))))
        dropped (atom 0)]
    (swap! peers/handlers assoc hosted-url
           (fn [req]
             (let [resp (hh req)]
               (if (and (= "/api/-/peers/greet" (:uri req)) (zero? (long @dropped)))
                 (do (swap! dropped inc) {:status 504 :headers {} :body "lost"})
                 resp))))
    (testing "the first answer is lost: the hosted row is paired, the laptop's is not"
      (is (not= 200 (:status (address/greet! laptop lid))))
      (is (= 1 @dropped))
      (is (= lid (get-in (row-of hosted hid) [:data :remote_id])))
      (is (nil? (get-in (row-of laptop lid) [:data :peer_public_key]))))
    (let [seen (calls-to! laptop-url)
          before (row-of hosted hid)]
      (testing "the next hello pairs the laptop, with no proof call and no write on the hosted row"
        (is (= 200 (:status (address/greet! laptop lid))))
        (is (empty? @seen) "no proof call goes out")
        (is (= (pairing-of before) (pairing-of (row-of hosted hid)))))
      (testing "a hello with the paired key and row id and a bad signature gets the one refusal"
        (let [pub (get-in (row-of laptop lid) [:data :own_public_key])
              ^KeyPair other (peers/new-key-pair)
              n "a-nonce-of-the-test"
              resp (greet-raw hh {:address laptop-url :peer lid :public_key pub :nonce n
                                  :signature (peers/sign (.getPrivate other) (address/hello-text laptop-url lid pub n))})]
          (is (= 403 (:status resp)))
          (is (= address/not-expected (get-in resp [:body :detail])))))
      (testing "a hello from another key for the paired row gets the one refusal"
        (let [resp (greet-raw hh (forged-hello laptop-url lid))]
          (is (= 403 (:status resp)))
          (is (= address/not-expected (get-in resp [:body :detail])))
          (is (empty? @seen) "no proof call goes out")))
      (is (= (pairing-of before) (pairing-of (row-of hosted hid))) "the hosted row's pairing has no new write"))
    (swap! peers/handlers assoc hosted-url hh)
    (check-paired hosted laptop hid lid)))

(deftest a-hello-no-row-expects-gets-the-one-refusal
  (let [{b :eng b-url :url} (engine-at)
        {a :eng a-url :url} (engine-at)
        seen (calls-to! a-url)
        aid (hosted-peer! a b-url)
        first-answer (address/greet! a aid)]
    (testing "no row expects it: the refusal, no row made, nothing stored, no call out"
      (is (= 403 (:status first-answer)))
      (is (= address/not-expected (get-in first-answer [:body :detail])))
      (is (empty? (peer-rows b)))
      (is (empty? @seen)))
    (testing "two rows expect it: the same refusal, word for word"
      (let [one (hosted-peer! b a-url "one")
            two (hosted-peer! b a-url "two")
            before (refused-of b one)
            second-answer (address/greet! a aid)]
        (is (= 403 (:status second-answer)))
        (is (= (:body first-answer) (:body second-answer)))
        (is (empty? @seen) "no proof call goes out")
        (is (= before (refused-of b one)) "nothing is stored")
        (is (nil? (get-in (row-of b one) [:data :peer_public_key])))
        (is (nil? (get-in (row-of b two) [:data :peer_public_key])))))))

(deftest a-hello-that-claims-a-third-engine-is-proved-there
  (let [{b :eng bh :handler} (engine-at)
        {c-url :url} (engine-at)
        seen (calls-to! c-url)
        rid (hosted-peer! b c-url "third")
        resp (greet-raw bh (forged-hello (str c-url "/elsewhere") "a-row-of-another"))]
    (is (= 409 (:status resp)))
    (is (= ["/api/-/peers/proof"] @seen)
        "the proof call goes to the url the row names, never the hello's address")
    (is (nil? (get-in (row-of b rid) [:data :peer_public_key])) "no row is paired")
    (is (nil? (get-in (row-of b rid) [:data :paired_at])))))

(deftest a-proof-of-another-key-is-refused
  (let [{a :eng a-url :url} (engine-at)
        {b :eng b-url :url bh :handler} (engine-at)
        aid (hosted-peer! a b-url)
        bid (hosted-peer! b a-url "hosted")
        resp (greet-raw bh (forged-hello a-url aid))]
    (is (= 409 (:status resp)))
    (is (str/includes? (refused-of b bid) "proved a key other than the one its hello gave"))
    (is (nil? (get-in (row-of b bid) [:data :peer_public_key])))
    (is (nil? (get-in (row-of a aid) [:data :peer_public_key])))))

(deftest an-engine-with-no-public-address-pairs-by-code
  (testing "a create there answers a code, and the pairing by code still passes"
    (let [{hosted :eng hosted-url :url} (engine-at false)
          {laptop :eng laptop-url :url} (engine-at false)
          h (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                         {:principal colton})
          code (get-in h [:answer :pairing_code])
          hid (str (:id (:row h)))]
      (is (string? code))
      (is (nil? (get-in h [:row :data :greet_until])))
      (let [l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :pairing_code code
                                               :mount false :serve false}
                                 {:principal colton}))]
        (is (= (get-in h [:row :data :own_public_key]) (get-in l [:data :peer_public_key])))
        (is (= (get-in l [:data :own_public_key]) (get-in (row-of hosted hid) [:data :peer_public_key])))
        (is (nil? (get-in l [:data :paired_by]))))))
  (testing "an engine with an address answers a code for a create with no url"
    (let [{eng :eng} (engine-at)
          res (inv/create! eng :peer {:name "laptop" :mount true :serve false} {:principal colton})]
      (is (string? (get-in res [:answer :pairing_code])))
      (is (nil? (get-in res [:row :data :greet_until]))))))

(deftest an-engine-wide-peer-a-non-manager-made-waits-for-the-approve
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        as #(t/principal {:id % :display %})]
    (member! laptop "colton" {:handle "colton"})
    (roles/ensure-factory-roles! laptop)
    (member! laptop "olive" {})
    (let [d (:row (inv/create! laptop :domain {:name "factory"
                                               :charter "The engine's own work."
                                               :budget_usd_per_week 40M}
                               {:principal (as "olive")}))]
      (inv/invoke! laptop :domain (str (:id d)) :restate {:owner "olive"}
                   {:principal (as "olive")
                    :if-match (inv/etag :domain (str (:id d)) (:version d))}))
    (let [hid (hosted-peer! hosted laptop-url)
          lid (str (:id (:row (laptop-peer! laptop hosted-url {:audience "engine"}))))]
      (is (= 200 (:status (address/greet! laptop lid))))
      (let [l (row-of laptop lid)]
        (is (= "address" (get-in l [:data :paired_by])) "the pairing completes")
        (is (= hid (get-in l [:data :remote_id])))
        (is (= "proposed" (state-of laptop lid)) "its serve part waits for the approve (R-10.9)")
        (is (nil? (get-in l [:data :serve_grant])))
        (is (nil? (get-in l [:data :approved_by]))))
      (let [hh (engine/handler hosted)
            gid (grant-id! hosted colton read-only)]
        (testing "until the approve, the mount says the laptop has published nothing yet"
          (Thread/sleep 300)
          (let [a (as-colton hh gid :get "/api/-/via/laptop/tickets")]
            (is (= 404 (:status a)))
            (is (str/includes? (str (:detail (body-of a))) "laptop has published nothing") (pr-str a))))
        (testing "after the approve, the sweep sends the publication and the kinds are mounted"
          (grant! laptop (as "olive") scope)
          (inv/invoke! laptop :peer lid :approve {} {:principal (as "olive")})
          (is (= "live" (state-of laptop lid)))
          (remote/tick! laptop)
          (is (eventually #(surface-of hosted hid)))
          (is (nil? (peers/unpublished (row-of hosted hid)))))))))

(deftest a-row-not-paired-in-24-hours-says-so-and-says-hello-no-more
  (let [{hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        seen (calls-to! hosted-url)
        lid (hosted-peer! laptop hosted-url)]
    (stamp! laptop lid :greet_until (str (.minusSeconds (Instant/now) 60)))
    (address/greet-each! laptop)
    (is (str/includes? (refused-of laptop lid) "24 hours ended"))
    (is (zero? (:status (address/greet! laptop lid))))
    (is (empty? @seen) "no hello goes out")))

(deftest the-rate-limit-refuses-the-hellos-above-it
  (let [{bh :handler} (engine-at)
        statuses (mapv (fn [_] (:status (greet-raw bh {} "203.0.113.9")))
                       (range (inc address/per-source)))]
    (is (every? #{403} (butlast statuses)) "each hello within the limit gets the one refusal")
    (is (= 429 (peek statuses)) "the one above it is refused")
    (is (= 403 (:status (greet-raw bh {} "203.0.113.10"))) "another address is counted apart")))

(defn- handler-behind
  "A fresh engine's handler, with a public address, that trusts `proxies`."
  [proxies]
  (let [url (str "http://localhost:" (+ 8460 (swap! counter inc)))]
    (engine/handler (engine/engine {:storage (memory/storage) :resources [ticket]
                                    :peering {:public-url url :trusted-proxies proxies}}))))

(defn- spend!
  "Greet `handler` once more than the limit from `source` via `forwarded`
  → the statuses."
  [handler source forwarded]
  (mapv (fn [_] (:status (greet-raw handler {} source forwarded)))
        (range (inc address/per-source))))

(deftest behind-a-trusted-proxy-each-source-has-its-own-budget
  (let [h (handler-behind ["10.0.0.0/8"])]
    (is (= 429 (peek (spend! h "10.0.0.2" "198.51.100.1, 203.0.113.20"))))
    (is (= 403 (:status (greet-raw h {} "10.0.0.2" "203.0.113.21")))
        "another source behind the same proxy is counted apart")
    (is (= 429 (:status (greet-raw h {} "10.0.0.3" "203.0.113.20, 10.0.0.9")))
        "the last address the setting does not name is the source")))

(deftest with-no-trusted-proxy-the-header-gives-no-new-budget
  (let [h (handler-behind [])]
    (is (= 429 (peek (spend! h "10.0.0.2" "203.0.113.20"))))
    (is (= 429 (:status (greet-raw h {} "10.0.0.2" "203.0.113.21")))
        "a new X-Forwarded-For is the same caller")))

(deftest a-caller-that-is-not-a-trusted-proxy-is-counted-by-its-own-address
  (let [h (handler-behind ["10.0.0.0/8"])]
    (is (= 429 (peek (spend! h "198.51.100.50" "203.0.113.20"))))
    (is (= 429 (:status (greet-raw h {} "198.51.100.50" "203.0.113.21")))
        "its X-Forwarded-For is not read")))

(deftest a-body-that-arrives-too-slowly-ends-the-call-at-the-limit
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))]
    (.setExecutor server (Executors/newCachedThreadPool))
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (let [^HttpExchange ex exchange]
                          (try
                            (.sendResponseHeaders ex 200 0)
                            (let [out (.getResponseBody ex)]
                              ;; 300 × 200 ms: a body that ends a minute on,
                              ;; far past the limit and the margin below
                              (dotimes [_ 300]
                                (.write out (.getBytes " " StandardCharsets/UTF_8))
                                (.flush out)
                                (Thread/sleep 200)))
                            (catch Exception _ nil)
                            (finally (.close ex)))))))
    (.start server)
    (try
      (let [t0 (System/nanoTime)
            r (address/post! (str "http://127.0.0.1:" port) "/api/-/peers/greet" {})
            secs (/ (- (System/nanoTime) t0) 1e9)]
        (is (zero? (:status r)) "the call ends unanswered")
        ;; a wide margin: a loaded runner may run well past the limit,
        ;; but never near the body's end a minute on
        (is (< secs (+ address/call-seconds 15)) "at the limit, not when the body ends"))
      (finally (.stop server 0)))))

;; ── a code that did not complete (R-1.30) ─────────────────────────────────

(defn- restate-url! [eng id url]
  (inv/invoke! eng :peer (str id) :restate {:url url}
               {:principal colton
                :if-match (inv/etag :peer (str id) (:version (row-of eng id)))}))

(defn- code-with-no-url
  "Colton's peer `laptop` on `eng`, made with no url: its id and its
  code, with the url taken out of the code. → [id code]."
  [eng]
  (let [res (inv/create! eng :peer {:name "laptop" :mount true :serve false} {:principal colton})
        code (peers/read-code (get-in res [:answer :pairing_code]))]
    [(str (:id (:row res))) (peers/pairing-code (dissoc code :url))]))

(deftest a-code-that-did-not-complete-pairs-when-the-owners-write-the-urls
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        [hid code] (code-with-no-url hosted)
        lid (str (:id (:row (inv/create! laptop :peer {:name "hosted" :pairing_code code :mount false :serve false}
                                          {:principal colton}))))]
    (testing "neither the code nor the form names a url: the link does not connect"
      (is (some? (get-in (row-of laptop lid) [:data :peer_public_key])))
      (is (nil? (get-in (row-of laptop lid) [:data :paired_at])))
      (is (not= "connected" (peers/link-of (row-of laptop lid) (Instant/now))))
      (is (str/includes? (refused-of laptop lid) laptop-url) "it names the address to write there"))
    (restate-url! laptop lid hosted-url)
    (restate-url! hosted hid laptop-url)
    (is (= 200 (:status (address/greet! laptop lid))) (refused-of laptop lid))
    (let [h (row-of hosted hid)
          l (row-of laptop lid)]
      (testing "the two rows read paired by address, with no code"
        (is (= "address" (get-in h [:data :paired_by])))
        (is (= "address" (get-in l [:data :paired_by])))
        (is (some? (get-in h [:data :paired_at])))
        (is (some? (get-in l [:data :paired_at])))
        (is (= lid (get-in h [:data :remote_id])))
        (is (= hid (get-in l [:data :remote_id])))
        (is (= (get-in l [:data :own_public_key]) (get-in h [:data :peer_public_key])))
        (is (= (get-in h [:data :own_public_key]) (get-in l [:data :peer_public_key])))
        (is (nil? (get-in l [:data :pairing_nonce_hash])))
        (is (nil? (get-in h [:data :pairing_nonce_hash]))))
      (testing "and connected"
        (is (= "connected" (peers/link-of h (Instant/now))))
        (is (= "connected" (peers/link-of l (Instant/now))))))))

(deftest a-row-made-with-a-code-waits-for-the-approve-when-it-pairs-by-address
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        _ (grant! laptop colton scope)
        [hid code] (code-with-no-url hosted)
        lid (str (:id (:row (inv/create! laptop :peer {:name "hosted" :pairing_code code :mount false
                                                       :serve true :serve_scope scope}
                                          {:principal colton}))))]
    (restate-url! laptop lid hosted-url)
    (restate-url! hosted hid laptop-url)
    (is (= 200 (:status (address/greet! laptop lid))) (refused-of laptop lid))
    (let [l (row-of laptop lid)]
      (is (= "address" (get-in l [:data :paired_by])) "the pairing completes")
      (is (= "proposed" (state-of laptop lid)) "its serve part waits for the approve (R-1.30c)")
      (is (nil? (get-in l [:data :serve_grant])))
      (is (nil? (get-in l [:data :approved_by])))
      (is (str/includes? (refused-of laptop lid) "approve")))))

(deftest a-paired-row-says-no-hello-and-keeps-its-key
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        {other-url :url} (engine-at)
        hid (hosted-peer! hosted laptop-url)
        lid (hosted-peer! laptop hosted-url "hosted")]
    (is (= 200 (:status (address/greet! laptop lid))))
    (let [k (get-in (row-of laptop lid) [:data :peer_public_key])
          hk (get-in (row-of hosted hid) [:data :peer_public_key])
          seen (calls-to! hosted-url)]
      (address/greet-each! laptop)
      (is (zero? (:status (address/greet! laptop lid))))
      (is (empty? @seen) "no hello goes out")
      (testing "a hello with another key changes nothing"
        (is (= 403 (:status (greet-raw (get @peers/handlers hosted-url) (forged-hello laptop-url lid)))))
        (is (= hk (get-in (row-of hosted hid) [:data :peer_public_key]))))
      (testing "a restate of its url asks no new pairing"
        (restate-url! laptop lid other-url)
        (is (str/includes? (refused-of laptop lid) "has not answered with this peer's key"))
        (is (= k (get-in (row-of laptop lid) [:data :peer_public_key])))
        (is (zero? (:status (address/greet! laptop lid))))))))

(deftest a-person-with-no-grant-serves-read-only-every-kind-by-address
  ;; the form's first offer, read only on `*`, by a person judged by role:
  ;; the bound reads the `*` kind by kind, so no approve waits (R-1.30c)
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (hosted-peer! hosted laptop-url)
        lid (str (:id (:row (laptop-peer! laptop hosted-url {:serve_scope [{:kind "*" :actions []}]}))))]
    (is (= 200 (:status (address/greet! laptop lid))) (refused-of laptop lid))
    (let [l (row-of laptop lid)]
      (is (= "address" (get-in l [:data :paired_by])))
      (is (= "live" (state-of laptop lid)) (refused-of laptop lid))
      (is (some? (get-in l [:data :serve_grant])))
      (is (= "colton" (get-in l [:data :approved_by]))))
    (remote/publish! laptop lid)
    (is (eventually #(str/includes? (str (get-in (row-of hosted hid) [:data :surface])) "ticket")))))
