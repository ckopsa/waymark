(ns waymark10.peering-powers-test
  "Powers through a peer (docs/spec-peering.md § 7, piece 7): two
  engines in one JVM, paired as peering_remote_test pairs them. The
  hosted engine's waymark_power on laptop~mail__read forwards to the
  laptop's power door and answers its answer; a power that needs a
  person answers held, its held_call under laptop~."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.mcp.gate :as mcp-gate]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peer-surface :as surface]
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
  "A fresh engine with tickets, reachable from the other at its own url."
  []
  (let [url (str "http://localhost:" (+ 7700 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding!
  "Give `p` a live grant of `scope` on `eng`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- served-pair
  "The two steps of R-1.32, and the laptop's person approves its serve
  part. → {:hosted :laptop :hid :lid}."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                             {:principal colton}))
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    {:hosted hosted :laptop laptop :hid (str (:id h)) :lid lid}))

(defn- publication
  "A publication whose one power tool is mail__read, of mail.read."
  []
  {:protocol 1
   :waymark "10"
   :discovery {:waymark "10"
               :kinds ["ticket"]
               :resources {:ticket {:href "/api/tickets" :actions ["close"]}}
               :doors {:ask {:powers ["mail.read"]}}
               :expires_at (str (Instant/now))}
   :powers {:links {"mail__read" {:capability "mail.read"
                                  :href "/api/-/gate/mail__read"
                                  :state "serving"
                                  :available true
                                  :checked_at (str (Instant/now))}}
            :actions {}}})

(defn- forwarding
  "`thunk` with the forward answering `answer` → [what `thunk` gave, or
  its refusal's data; the request forwarded, or nil]."
  [answer thunk]
  (let [sent (atom nil)]
    (with-redefs [peer-calls/forward! (fn [_ id request]
                                        (reset! sent (assoc request :peer id))
                                        answer)]
      [(try (thunk) (catch clojure.lang.ExceptionInfo e (ex-data e)))
       @sent])))

(defn- answering [status body]
  {:status status :headers {"content-type" "application/json"} :body (wire/write-json body)})

(deftest waymark-power-on-a-remote-tool-answers-the-remote-tool
  (let [{:keys [hosted hid]} (served-pair)
        vis {:surface {"laptop~mail.read" {}}}
        call (fn [{:keys [visibility principal]}]
               (mcp-gate/invoke hosted visibility "laptop~mail__read"
                                {:folder "inbox" :why "Read the mail."}
                                {:caller (:id principal) :principal principal}))
        session {:visibility vis :principal colton}]
    (is (= "mirrored" (:outcome (surface/publish! hosted (peers/peer-row hosted hid)
                                                  (publication) (Instant/now)))))
    (testing "the ~ decides first: the name is a peer's, never a server row's (R-3.3)"
      (is (mcp-gate/remote-tool? "laptop~mail__read"))
      (is (not (mcp-gate/remote-tool? "mail__read")))
      (is (nil? (servers/resolve-tool hosted "laptop~mail__read"))))
    (testing "the call forwards to the laptop's power door and answers its answer (R-7.3)"
      (let [[out sent] (forwarding (answering 200 {:content [{:type "text" :text "two mails"}]})
                                   #(call session))]
        (is (= {:content [{:type "text" :text "two mails"}]} out))
        (is (= hid (:peer sent)))
        (is (= :post (:method sent)))
        (is (= "/api/-/powers/mail__read" (:path sent)))
        (is (= {:arguments {:folder "inbox" :why "Read the mail."} :why "Read the mail."}
               (wire/read-json (:body sent))))
        (is (= "colton" (get-in sent [:caller :principal])))))
    (testing "a power that needs a person answers held, its held_call under laptop~ (R-7.4)"
      (let [[out] (forwarding (answering 200 {:held true :held_call "abc" :note "A person allows it."})
                              #(call session))]
        (is (= {:held true :held_call "laptop~held_call:abc" :note "A person allows it." :peer "laptop"}
               out))))
    (testing "the laptop's refusal comes back a refusal, naming the peer"
      (let [[out] (forwarding (answering 403 {:type "https://waymark.dev/problems/gate-not-granted"
                                              :status 403 :title "Not granted" :detail "No."})
                              #(call session))]
        (is (= 403 (:status out)))
        (is (= :gate-not-granted (:waymark10/problem out)))
        (is (= "laptop" (:peer out)))))
    (testing "nothing is forwarded without the power, for another member, or for a tool not published"
      (let [[out sent] (forwarding nil #(call {:visibility {:surface {}} :principal colton}))]
        (is (= 403 (:status out)))
        (is (nil? sent)))
      (let [[out sent] (forwarding nil #(call {:visibility vis :principal sam}))]
        (is (= 404 (:status out)))
        (is (nil? sent)))
      (let [[out sent] (forwarding nil #(peer-calls/power! hosted vis colton "laptop~mail__send" {}))]
        (is (= 404 (:status out)))
        (is (nil? sent))))))
