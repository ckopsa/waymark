(ns waymark10.peers-restate-test
  "A peer's url and mount after the create (docs/spec-peering.md
  R-1.18a, R-1.30d, R-10.9a): the owner restates them, a changed url on
  a paired row connects at the first signed answer and asks no second
  proof, and a create whose code carries no url says so. Engines in one
  JVM reach each other through `waymark10.client`'s :handler transport
  (`peers/handlers`)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private remote-ticket "laptop~ticket")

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
  "A fresh engine, reachable from the others at its own url, with no
  public address of its own: its codes carry no url."
  []
  (let [url (str "http://localhost:" (+ 7900 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`; its id."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- shown [res]
  (assoc (:row res) :answer (:answer res)))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (or (ex-data e) {:message (ex-message e)}))))

(defn- row-of [eng id]
  (peers/peer-row eng id))

(defn- restate! [eng id inp p]
  (inv/invoke! eng :peer id :restate inp
               {:principal p
                :if-match (inv/etag :peer id (:version (row-of eng id)))}))

(defn- link [eng id]
  (peers/link-of (row-of eng id) (Instant/now)))

(defn- through-the-door
  "The laptop (no url reaches it) makes a code; the hosted engine makes
  its peer from that code with no url, and the laptop pairs with the
  hosted engine's code. The hosted row holds the laptop's key and no
  url. → {:hosted :laptop :laptop-url :hid :lid :h}."
  []
  (let [{laptop :eng laptop-url :url} (engine-at)
        {hosted :eng hosted-url :url} (engine-at)
        l (shown (inv/create! laptop :peer {:name "hosted" :url hosted-url :serve false}
                              {:principal colton}))
        lid (str (:id l))
        h (shown (inv/create! hosted :peer {:name "laptop" :pairing_code (get-in l [:answer :pairing_code])}
                              {:principal colton}))
        hid (str (:id h))]
    (inv/invoke! laptop :peer lid :pair {:pairing_code (get-in h [:answer :pairing_code])}
                 {:principal colton})
    {:hosted hosted :laptop laptop :laptop-url laptop-url :hid hid :lid lid :h h}))

(deftest a-create-with-a-code-and-no-url-says-the-two-ways-forward
  (let [{:keys [h]} (through-the-door)]
    (is (str/includes? (str (get-in h [:answer :then])) "restate") (pr-str (:answer h)))
    (is (str/includes? (str (get-in h [:answer :then])) "pair"))
    (is (= (get-in h [:answer :then]) (get-in h [:data :refused])))
    (testing "an engine with no public url says its code carries none (R-1.30d)"
      (is (str/includes? (str (get-in h [:answer :url_note])) "must write")
          (pr-str (:answer h))))))

(deftest the-owner-writes-the-url-and-the-link-connects
  (let [{:keys [hosted laptop-url hid]} (through-the-door)]
    (is (nil? (get-in (row-of hosted hid) [:data :url])))
    (restate! hosted hid {:url laptop-url} colton)
    (let [d (:data (row-of hosted hid))]
      (is (= laptop-url (:url d)))
      (is (some? (:url_changed_at d)) "the row records when")
      (is (= "colton" (:url_changed_by d)) "and who")
      (is (some? (:peer_public_key d)) "the keys stay"))
    (is (= 200 (:status (peers/hello! hosted hid))) "no second proof: the signed hello answers")
    (is (= "connected" (link hosted hid)))
    (is (nil? (get-in (row-of hosted hid) [:data :refused])))))

(deftest a-url-where-another-engine-answers-does-not-connect
  (let [{:keys [hosted hid]} (through-the-door)
        {other-url :url} (engine-at)]
    (restate! hosted hid {:url other-url} colton)
    (is (not (peers/ok? (peers/hello! hosted hid))))
    (is (not= "connected" (link hosted hid)))
    (let [row (row-of hosted hid)
          said (str (get-in row [:data :refused]))]
      (is (str/includes? said other-url) said)
      (is (str/includes? said "has not answered with this peer's key") said)
      (testing "a dial refused there says the same, with why"
        (is (str/includes? (peers/dial-refusal row {:status 401}) other-url)))
      (testing "the page leads with it"
        (is (str/includes? (str (@#'peers/summary-line row)) "The url is now"))))))

(deftest only-the-owner-restates-the-url
  (let [{:keys [hosted laptop-url hid]} (through-the-door)]
    (inv/create! hosted :member {:display "nina" :actor_type "human"}
                 {:principal members/registrar :id "nina"})
    (is (some? (refusal #(restate! hosted hid {:url laptop-url}
                                   (t/principal {:id "nina" :display "nina"})))))
    (is (nil? (get-in (row-of hosted hid) [:data :url])))))

(deftest the-owner-turns-mount-on-and-off
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng} (engine-at)
        h (shown (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                              {:principal colton}))
        hid (str (:id h))
        scope [{:kind "ticket" :actions []}]
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    (let [gid (grant! hosted colton [{:kind remote-ticket :actions []}])
          kinds #(some-> ((engine/handler hosted) {:request-method :get
                                                   :uri "/api/.well-known/waymark"
                                                   :headers {"x-waymark-principal" "colton"
                                                             "x-waymark-grant" gid}})
                         :body wire/read-json :kinds set)]
      (is (contains? (kinds) remote-ticket))
      (testing "off removes the peer's kinds from the discovery"
        (restate! hosted hid {:mount false} colton)
        (is (false? (get-in (row-of hosted hid) [:data :mount])))
        (is (not (contains? (kinds) remote-ticket))))
      (testing "on lists them again"
        (restate! hosted hid {:mount true} colton)
        (is (contains? (kinds) remote-ticket))))))
