(ns waymark10.peering-ask-powers-test
  "An ask that names a power token (docs/spec-peering.md R-1.18o): two
  engines in one JVM, paired by address as peering_ceiling_test pairs
  them. The laptop (B) has a mail server whose `read` tool email.read
  admits. The hosted engine (A) asks for email.read; B holds the ask for
  its person's tap although its ceiling is open, and after the Allow A's
  waymark_powers lists laptop~mail__read and one call answers. A token B
  does not have is refused by A's `want`, with no held call."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.capabilities :as caps]
            [waymark10.server.engine :as engine]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.io ByteArrayInputStream)
           (java.nio.charset StandardCharsets)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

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

(def ^:private tools
  [{:name "read" :description "Read one message."
    :inputSchema {:type "object" :properties {:uid {:type "string"}}}}])

(def ^:private laptop-opts
  {:resources [caps/capability]
   :services {:mcp-servers {:client-fn (fn [_]
                                         (fn [method _]
                                           (case method
                                             "tools/list" {:tools tools}
                                             {:content [{:type "text" :text "one mail"}] :isError false})))}}})

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine with tickets, reachable from the other at its own url;
  `opts` adds to its config."
  ([] (engine-at {}))
  ([opts]
   (let [url (str "http://localhost:" (+ 9960 (swap! counter inc)))
         eng (engine/engine (merge-with into {:storage (memory/storage) :resources [ticket]
                                              :peering {:public-url url}}
                                        opts))]
     (swap! peers/handlers assoc url (engine/handler eng))
     {:eng eng :url url})))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- mail-server!
  "The laptop's email.read capability and one mcp_server row whose `read`
  tool it admits."
  [eng]
  (inv/create! eng :capability {:token "email.read"
                                :description "email.read through a server row."
                                :enforced_by "this engine's own power door"}
               {:principal colton})
  (inv/create! eng :mcp_server {:name "mail" :transport "http" :url "http://fake.invalid/mcp/"
                                :powers [{:power "email.read" :tools ["read"] :why false}]}
               {:principal colton}))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch Exception e (or (ex-data e) {:message (ex-message e)}))))

(defn- data-of [eng id] (:data (peers/peer-row eng (str id))))

(defn- holds [eng]
  (let [st (:storage eng)]
    (vec (store/with-tx st #(store/query-rows st % :held_call {} {:limit 50})))))

(defn- held-asks [eng]
  (filterv #(= "held" (some-> (:state %) name)) (holds eng)))

(defn- surface-of [eng hid]
  (some-> (:surface (data-of eng hid)) str not-empty wire/read-json))

(defn- pair!
  "Hosted (A) mounts the laptop; the laptop (B) serves nothing yet.
  Colton, on B, holds `scope`: tickets and email.read unless said.
  → {:hosted :laptop :hid :lid}."
  ([] (pair! [{:kind "ticket" :actions ["close"]} {:kind "email.read" :actions []}]))
  ([scope]
   (let [{hosted :eng hosted-url :url} (engine-at)
         {laptop :eng laptop-url :url} (engine-at laptop-opts)
         _ (mail-server! laptop)
         hid (str (:id (:row (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                                          {:principal colton}))))
         _ (grant! laptop colton scope)
         lid (str (:id (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :mount false :serve false}
                                          {:principal colton}))))]
     (is (= 200 (:status (address/greet! laptop lid))))
     (is (some? (:peer_public_key (data-of hosted hid))) "paired")
     {:hosted hosted :laptop laptop :hid hid :lid lid})))

(defn- door
  "`method` on `uri` of `eng` as Colton wearing grant `gid`, with `body`
  as JSON, its answer's body read."
  [eng gid method uri body]
  (let [{:keys [status] :as resp}
        (deref (future ((engine/handler eng)
                        (cond-> {:request-method method
                                 :uri uri
                                 :headers {"x-waymark-principal" (:id colton)
                                           "x-waymark-grant" gid
                                           "accept" "application/json"
                                           "content-type" "application/json"}}
                          body (assoc :body (ByteArrayInputStream.
                                             (.getBytes ^String (wire/write-json body)
                                                        StandardCharsets/UTF_8))))))
               10000 nil)]
    {:status status
     :body (try (some-> (:body resp) str wire/read-json) (catch Exception _ (:body resp)))}))

(deftest an-ask-the-owner-does-not-hold-is-refused-at-the-allow
  ;; ticket 1e1dba26: Colton, on B, holds tickets and not email.read
  (let [{:keys [hosted laptop hid lid]} (pair! [{:kind "ticket" :actions ["close"]}])]
    (inv/invoke! hosted :peer hid :restate {:wants [{:kind "email.read" :actions []}]}
                 {:principal colton})
    (asks/send-wants! hosted hid)
    (let [before (peers/peer-row laptop lid)
          hold (str (:ask_hold (:data before)))]
      (testing "step 1: the held ask says, before the tap, that the owner does not hold email.read"
        (is (= 1 (count (held-asks laptop))))
        (let [d (:data (first (held-asks laptop)))]
          (is (str/includes? (str (:shown d)) "The owner does not hold it all") (pr-str d))
          (is (str/includes? (str (:why d)) "The ask names email.read, which the owner of this peer does not hold on this engine")
              (pr-str d))))
      (testing "step 2: the owner's Allow is refused; serve_scope is not written and the row does not move"
        (try (let [out (inv/invoke! laptop :held_call hold :allow {} {:principal colton})]
               (held/forward! laptop (:row out)))
             (catch Exception _ nil))
        (let [after (peers/peer-row laptop lid)
              h (first (filter #(= hold (str (:id %))) (holds laptop)))]
          (is (= "failed" (some-> (:state h) name)) (pr-str h))
          (is (= (:state before) (:state after)))
          (is (= (:serve (:data before)) (:serve (:data after))))
          (is (= (:serve_scope (:data before)) (:serve_scope (:data after))))))
      (testing "step 3: the asking engine is told refused, with the sentence"
        (let [pub (asks/published-state laptop (peers/peer-row laptop lid))]
          (is (= "refused" (:wants_state pub)) (pr-str pub))
          (is (str/includes? (str (:refused pub)) "does not hold on this engine") (pr-str pub))
          (is (str/includes? (str (:refused pub)) "email.read") (pr-str pub)))))))

(deftest an-ask-for-a-power-is-held-and-one-allow-serves-it
  (let [{:keys [hosted laptop hid lid]} (pair!)]
    (testing "B's person opens the ceiling: it covers kinds, not a power"
      (inv/invoke! laptop :peer lid :open_ceiling {} {:principal colton})
      (is (true? (:ask_ceiling_all (data-of laptop lid)))))
    (testing "an ask that names email.read is held for the owner, with the ceiling open"
      (inv/invoke! hosted :peer hid :restate {:wants [{:kind "ticket" :actions []}
                                                     {:kind "email.read" :actions []}]}
                   {:principal colton})
      (asks/send-wants! hosted hid)
      (is (= "waiting" (:wants_state (data-of hosted hid))) (pr-str (data-of hosted hid)))
      (is (= 1 (count (held-asks laptop))))
      (is (not (true? (:serve (data-of laptop lid)))) "B serves nothing until the tap"))
    (testing "B refuses a token it does not have, with a sentence that names it"
      (let [out (asks/take-ask! laptop lid {:wants [{:kind "email.nope" :actions []}] :hash "x"}
                                (java.time.Instant/now))]
        (is (= "refused" (:wants_state out)))
        (is (str/includes? (str (:refused out)) "email.nope"))))
    (testing "one Allow: B serves the power, and its publication names it"
      (let [out (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :allow {}
                             {:principal colton})]
        (held/forward! laptop (:row out)))
      (is (true? (:serve (data-of laptop lid))))
      (is (some #(= "email.read" (name (:kind %))) (:serve_scope (data-of laptop lid))))
      (let [pub (remote/publication laptop (peers/peer-row laptop lid))]
        (is (some #{"email.read"} (:ask_powers pub)) (pr-str (:ask_powers pub)))
        (is (some #{"email.read"} (get-in pub [:discovery :doors :ask :powers])))
        (is (contains? (set (map name (keys (get-in pub [:powers :links])))) "mail__read")
            (pr-str (:powers pub))))
      (is (= "mirrored" (get-in (remote/publish! laptop lid) [:body :outcome])))
      (is (some #{"email.read"} (:ask_powers (surface-of hosted hid))) "A keeps the words"))
    (testing "a grant on A names laptop~email.read; waymark_powers lists the tool and one call answers"
      (let [gid (grant! hosted colton [{:kind "laptop~email.read" :actions []}])
            powers (door hosted gid :get "/api/-/powers" nil)]
        (is (= 200 (:status powers)) (pr-str powers))
        (is (contains? (set (map name (keys (get-in powers [:body :links])))) "laptop~mail__read")
            (pr-str (:body powers)))
        (let [call (door hosted gid :post "/api/-/powers/laptop~mail__read"
                         {:arguments {:uid "1"} :why "Read one mail."})]
          (is (= 200 (:status call)) (pr-str call))
          (is (str/includes? (pr-str (:body call)) "one mail") (pr-str call)))))
    (testing "A's want refuses a token not in B's ask list, with no held call"
      (let [before (count (holds laptop))
            e (refusal #(inv/invoke! hosted :peer hid :want
                                     {:wants [{:kind "email.nope" :actions []}]}
                                     {:principal colton}))]
        (is (some? e))
        (is (str/includes? (pr-str e) "email.nope") (pr-str e))
        (is (= before (count (holds laptop))))
        (is (empty? (held-asks laptop)))))))
