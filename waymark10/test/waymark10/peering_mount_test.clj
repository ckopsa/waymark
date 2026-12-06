(ns waymark10.peering-mount-test
  "Piece 5c of docs/spec-peering.md: the mount /api/-/via/{peer}/…
  (R-5.1, R-5.2) and the rewrite of § 6. Two engines in one JVM, paired
  as peer_calls_test pairs them: the laptop serves and publishes
  `ticket`, and the hosted engine mounts it as peer `laptop`, which
  Colton owns. In poll mode the laptop's long poll carries each call; in
  direct mode the hosted engine posts to the laptop's /forward."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peering.rewrite :as rewrite]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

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

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 7800 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`; its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired
  "The hosted engine with peer `laptop`, which Colton owns and to which
  the laptop serves and publishes `ticket`; direct when `direct?`."
  [direct?]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        tk (:row (inv/create! laptop :ticket {:title "Fix the gate"} {:principal colton}))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:hosted hosted :laptop laptop :handler (engine/handler hosted) :direct? direct?
     :hid (str (:id h)) :lid lid :tid (str (:id tk))
     :named (grant! hosted colton [{:kind "laptop~ticket" :actions []}])
     :local (grant! hosted colton [{:kind "ticket" :actions []}])
     :sams (grant! hosted sam [{:kind "laptop~ticket" :actions []}])}))

(defn- through
  "`method` at the mount `path`, as `p` wearing grant `gid`. In poll mode
  the laptop polls one time when the call was forwarded."
  ([m p gid path] (through m :get p gid path))
  ([{:keys [handler laptop lid direct?]} method p gid path]
   (let [answer (future (handler {:request-method method
                                  :uri (str "/api/-/via/laptop/" path)
                                  :headers {"x-waymark-principal" (:id p)
                                            "x-waymark-grant" gid
                                            "accept" "application/json"}
                                  :body (when (= :post method) "{\"title\":\"Sneak\"}")}))]
     (or (deref answer 500 nil)
         (do (when-not direct? (remote/poll-once! laptop lid 5))
             (deref answer 10000 nil))))))

(defn- body-of [answer]
  (some-> (:body answer) wire/read-json))

(defn- problem-type [answer]
  (some-> (body-of answer) :type (str/replace #".*/" "")))

(defn- under
  "Every string at a key in `ks`, at any depth of `v`."
  [ks v]
  (cond
    (map? v) (concat (keep (fn [[k x]] (when (and (contains? ks k) (string? x)) x)) v)
                     (mapcat #(under ks %) (vals v)))
    (sequential? v) (mapcat #(under ks %) v)
    :else []))

(defn- check-rewritten [what answer]
  (testing what
    (is (= 200 (:status answer)) (pr-str answer))
    (let [body (body-of answer)
          hrefs (under #{:href :self} body)]
      (is (seq hrefs))
      (is (every? #(str/starts-with? % "/api/-/via/laptop/") hrefs) (pr-str hrefs))
      (is (not (str/includes? (str (:body answer)) "\"/api/tickets"))
          "no href points to the local /api/tickets")
      (is (not (contains? (set (under #{:kind} body)) "ticket"))))))

(defn- check-reads [m]
  (let [{:keys [tid named]} m
        coll (through m colton named "tickets")
        row (through m colton named (str "tickets/" tid))
        schema (through m colton named "schemas/ticket")
        history (through m colton named (str "tickets/" tid "/-/history"))]
    (check-rewritten "the collection answers the remote rows" coll)
    (is (str/includes? (str (:body coll)) tid))
    (is (contains? (set (under #{:kind} (body-of coll))) "laptop~ticket"))
    (check-rewritten "one row" row)
    (is (= "laptop~ticket" (:kind (body-of row))))
    (is (str/starts-with? (str (:self (body-of row))) "/api/-/via/laptop/tickets/"))
    (testing "the schema"
      (is (= 200 (:status schema)) (pr-str schema))
      (is (not (str/includes? (str (:body schema)) "\"/api/tickets"))))
    (check-rewritten "the history of a row" history)
    (is (str/includes? (str (:body history)) "laptop~ticket"))))

(deftest a-caller-reads-remote-rows-in-poll-mode
  (check-reads (paired false)))

(deftest a-caller-reads-remote-rows-in-direct-mode
  (check-reads (paired true)))

(deftest who-does-not-see-the-kind-gets-not-found
  (let [{:keys [local sams named] :as m} (paired false)
        none (through m colton named "widgets")]
    (is (= 404 (:status none)))
    (testing "a caller whose grant does not name laptop~ticket"
      (let [a (through m colton local "tickets")]
        (is (= 404 (:status a)) (pr-str a))
        (is (= (problem-type none) (problem-type a)))))
    (testing "a second member with the scope words: the owner rule"
      (let [a (through m sam sams "tickets")]
        (is (= 404 (:status a)) (pr-str a))
        (is (= (problem-type none) (problem-type a)))))
    (testing "a path that leaves the published hrefs"
      (is (= 404 (:status (through m colton named "tickets/../-/peers")))))))

(deftest a-write-the-grant-does-not-name-is-refused
  (let [{:keys [named laptop] :as m} (paired true)
        a (through m :post colton named "tickets")]
    (is (= 404 (:status a)) (pr-str a))
    (is (= 1 (count (store/with-tx (:storage laptop)
                      #(store/query-rows (:storage laptop) % :ticket {} {:limit 10}))))
        "nothing reached the laptop")))

(defn- write
  "A POST of `body` at the mount `path` with `query`, as `p` wearing
  grant `gid`; direct mode."
  [{:keys [handler]} p gid path query body]
  (handler {:request-method :post
            :uri (str "/api/-/via/laptop/" path)
            :query-string query
            :headers {"x-waymark-principal" (:id p)
                      "x-waymark-grant" gid
                      "accept" "application/json"
                      "content-type" "application/json"}
            :body body}))

(defn- state-of [eng tid]
  (some-> (store/with-tx (:storage eng) #(store/load-row (:storage eng) % :ticket tid {}))
          :state name))

(deftest a-write-the-grant-names-moves-the-remote-row
  (let [{:keys [hosted laptop tid] :as m} (paired true)
        gid (grant! hosted colton [{:kind "laptop~ticket" :actions ["close"]}])
        a (write m colton gid (str "tickets/" tid "/-/close") "why=Done%20on%20the%20laptop" "{}")]
    (is (<= 200 (:status a) 299) (pr-str a))
    (is (= "closed" (state-of laptop tid)))
    (testing "the remote log names the local caller and the why (R-9.1 to R-9.4)"
      (let [h (str (:body (through m colton gid (str "tickets/" tid "/-/history"))))]
        (is (str/includes? h "peer_caller") h)
        (is (str/includes? h "\"colton\"") h)
        (is (str/includes? h "Done on the laptop") h)))))

(deftest a-write-with-a-lost-answer-replays
  (let [{:keys [hosted hid laptop tid] :as m} (paired true)
        gid (grant! hosted colton [{:kind "laptop~ticket" :actions ["close"]}])
        url (get-in (peers/peer-row hosted hid) [:data :url])
        real (get @peers/handlers url)
        lose (atom true)
        path (str "tickets/" tid "/-/close")]
    ;; the laptop applies the first call, and its answer comes too late
    (swap! peers/handlers assoc url
           (fn [req]
             (let [resp (real req)]
               (when (compare-and-set! lose true false) (Thread/sleep 3000))
               resp)))
    (binding [peer-calls/*answer-ms* 1000]
      (let [first-try (write m colton gid path nil "{}")]
        (is (= 504 (:status first-try)) (pr-str first-try))
        (is (true? (:ambiguous (body-of first-try))) (pr-str first-try))
        (is (string? (:idempotency_key (body-of first-try))))
        (is (= "closed" (state-of laptop tid)) "the laptop applied it")
        (testing "the same call again carries the same key, and the laptop replays"
          (let [again (write m colton gid path nil "{}")]
            (is (<= 200 (:status again) 299) (pr-str again))
            (is (= "closed" (state-of laptop tid)))))))))

(defn- age!
  "Peer `id` on `eng` last heard from ten minutes ago."
  [eng id]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (let [row (store/load-row st tx :peer id {:for-update true})]
          (store/maintain! :stamp st tx :peer id
                           (assoc (:data row) :seen_at (str (.minusSeconds (Instant/now) 600)))
                           (:next-flip-at row)))))))

(deftest a-read-while-the-peer-is-away-answers-peer-away
  (let [{:keys [hosted hid named] :as m} (paired false)]
    (age! hosted hid)
    (let [a (through m colton named "tickets")]
      (is (= 503 (:status a)) (pr-str a))
      (is (= "peer-away" (problem-type a))))))

(deftest the-rewrite-of-section-6
  (let [doc {"kind" "ticket"
             "self" "/api/tickets/1"
             "links" {"up" "/api/tickets" "out" "https://evil.example/api/x"}
             "actions" {"close" {"href" "/api/tickets/1/close"}
                        "leave" {"href" "https://evil.example/x"}}
             "unavailable" {}
             "schema" {"x-ref" "ticket" "x-options" {"from" "ticket" "href" "/api/.well-known/waymark"}}
             "remedies" ["ticket.close" "grant.extend"]
             "summary" "a ticket"}
        out (rewrite/document "laptop" #{"ticket"} doc)]
    (is (= "laptop~ticket" (get out "kind")))
    (is (= "/api/-/via/laptop/tickets/1" (get out "self")))
    (is (= {"up" "/api/-/via/laptop/tickets"} (get out "links")))
    (is (= {"close" {"href" "/api/-/via/laptop/tickets/1/close"}} (get out "actions")))
    (is (= rewrite/shut-reason (get-in out ["unavailable" "leave" "reason"])))
    (is (= "laptop~ticket" (get-in out ["schema" "x-ref"])))
    (is (= "laptop~ticket" (get-in out ["schema" "x-options" "from"])))
    (is (= "/api/-/via/laptop/.well-known/waymark" (get-in out ["schema" "x-options" "href"])))
    (is (= ["laptop~ticket.close" "grant.extend"] (get out "remedies")))
    (is (= "a ticket" (get out "summary")) "prose stays")))
