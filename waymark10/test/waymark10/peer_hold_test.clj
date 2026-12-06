(ns waymark10.peer-hold-test
  "Ticket 41162284: an agent's peer create is held for its person, and
  the person's Allow answers the pairing code to that person alone, one
  time, as HC3 answers an invite's sign-in link. The agent that proposed
  it reads no code: not in the held call, not in the peer, not in a log.
  Over the ring handler on a memory engine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.dev :as dev]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(defn- world []
  (let [eng (dev/scratch! [])]
    (roles/ensure-factory-roles! eng)
    {:eng eng :h (dev/handler eng)}))

(defn- req [h method uri {:keys [body headers]}]
  (h (cond-> {:request-method method :uri uri :headers (or headers {})}
       body (assoc :body (wire/write-json body)))))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(def ^:private person {"x-waymark-principal" "pat"})

(def ^:private helper "pat-helper")

(defn- as [id] {:principal (t/principal {:id id :display id})})

(defn- member! [eng id]
  (:row (inv/create! eng :member {:display id :actor_type "human"}
                     {:principal members/registrar :id id})))

(defn- rows-of [eng kind where]
  (store/with-tx (:storage eng)
    (fn [tx] (store/query-rows (:storage eng) tx kind where {:limit 100}))))

(defn- log-of [eng kind id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/transitions (:storage eng) tx
                                {:kind kind :resource-id (str id)} {}))))

(defn- held-row [eng id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx :held_call (str id) {}))))

(defn- leash!
  "The helper's leash, minted by its person and accepted: it may create
  peers and read held calls and peers. → the headers it presents."
  [eng]
  (let [g (:row (inv/create! eng :grant
                             {:audience helper
                              :scope [{:kind "peer" :actions ["create"]}
                                      {:kind "held_call" :actions []}]}
                             (as "pat")))
        agent (assoc (t/principal {:id helper :type :agent :display helper})
                     :acts-for "pat")]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal agent})
    {"x-waymark-principal" helper
     "x-waymark-actor-type" "agent"
     "x-waymark-acts-for" "pat"
     "x-waymark-grant" (str (:id g))}))

(deftest the-allow-of-an-agents-held-peer-create-answers-the-code-to-the-person
  (let [{:keys [eng h]} (world)
        _ (member! eng "pat")
        hdrs (leash! eng)
        asked (req h :post "/api/peers"
                   {:headers hdrs :body {:name "laptop" :mount true :serve false}})
        hid (:held_call (json asked))]
    (testing "held, not refused, and nothing written yet"
      (is (= 202 (:status asked)) (pr-str (json asked)))
      (is (some? hid))
      (is (empty? (rows-of eng :peer {:name "laptop"}))))
    (testing "the person's Allow makes the peer and answers its pairing code"
      (let [allowed (req h :post (str "/api/held_calls/" hid "/-/allow") {:headers person})
            answer (:answer (json allowed))
            code (:pairing_code answer)
            [p & more] (rows-of eng :peer {:name "laptop"})]
        (is (= 200 (:status allowed)) (pr-str (json allowed)))
        (is (= "no-store" (get-in allowed [:headers "Cache-Control"])))
        (is (some? p))
        (is (empty? more))
        (is (string? code) (pr-str (json allowed)))
        (is (<= 16 (count (str code))))
        (is (some? (:expires_at answer)))
        (testing "no agent read, held call, peer or log carries the code"
          (doseq [uri [(str "/api/peers/" (:id p))
                       (str "/api/held_calls/" hid)]]
            (is (not (str/includes? (pr-str (json (req h :get uri {:headers hdrs}))) code))
                uri))
          (is (not (str/includes? (pr-str (held-row eng hid)) code)))
          (is (not (str/includes? (pr-str p) code)))
          (is (not (contains? (:data p) :pairing_code)))
          (is (not (str/includes? (pr-str (log-of eng :peer (:id p))) code)))
          (is (not (str/includes? (pr-str (log-of eng :held_call hid)) code))))
        (testing "a second tap answers no code again"
          (let [again (req h :post (str "/api/held_calls/" hid "/-/allow") {:headers person})]
            (is (not (str/includes? (str (:body again)) code)))))))))
