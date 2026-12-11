(ns waymark10.bulk-hold-test
  "A held bulk call, end to end (ticket 2ebdd214): an agent's bulk call
  at a door its guard holds becomes ONE held_call carrying its items;
  the person's Allow replays them all, each its own transition; a row
  that moved since is reported refused while the others land; and a
  single held call is held and replayed as it always was. Over the ring
  handler on a memory engine."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.declare :refer [defguard hold]]
            [waymark10.dev :as dev]
            [waymark10.resource :as r]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(defguard pat-ships
  (hold "A parcel ships only on Pat's tap."))

(r/defhandler stamp-handler [row inp _ctx]
  (assoc-in row [:data :label] (:label inp)))

(def ^:private parcel
  (r/resource
   {:kind :parcel
    :plural "parcels"
    :states [:packed :shipped :loose :sealed]
    :initial :packed
    :terminal #{}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 40}]]
             [:label {:optional true} [:maybe [:string {:max 20}]]]]
    :actions
    {:ship {:from #{:packed} :to :shipped
            :guards [pat-ships]
            :bulk {:max-items 5}
            :safety {:idempotent true :reversible true :confirm false}
            :display {:label "Ship" :order 1}}
     ;; a held bulk door whose items each carry their own input
     :stamp {:from #{:packed} :to :shipped
             :guards [pat-ships]
             :bulk {:max-items 5}
             :input [:map [:label [:string {:min 1 :max 20}]]]
             :safety {:idempotent true :reversible true :confirm false}
             :display {:label "Stamp" :order 5}
             :handler stamp-handler}
     :seal {:from #{:packed} :to :sealed
            :guards [pat-ships]
            :safety {:idempotent true :reversible true :confirm false}
            :display {:label "Seal" :order 2}}
     :unpack {:from #{:packed} :to :loose
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Unpack" :order 3}}
     :repack {:from #{:shipped :loose :sealed} :to :packed
              :safety {:idempotent true :reversible true :confirm false}
              :display {:label "Repack" :order 4}}}}))

(defn- world []
  (let [eng (dev/scratch! [parcel])]
    {:eng eng :h (dev/handler eng)}))

(defn- req [h method uri {:keys [body headers]}]
  (h (cond-> {:request-method method :uri uri :headers (or headers {})}
       body (assoc :body (wire/write-json body)))))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(def ^:private helper "pat-helper")

(defn- as [id] {:principal (t/principal {:id id :display id})})

(defn- row-of [eng kind id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx kind (str id) {}))))

(defn- state-of [eng id] (name (:state (row-of eng :parcel id))))

(defn- leash!
  "The helper's leash, minted by Pat and accepted. → its headers."
  [eng]
  (let [g (:row (inv/create! eng :grant
                             {:audience helper
                              :scope [{:kind "parcel" :actions ["ship" "seal" "stamp"]}]}
                             (as "pat")))
        agent (assoc (t/principal {:id helper :type :agent :display helper})
                     :acts-for "pat")]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal agent})
    {"x-waymark-principal" helper
     "x-waymark-actor-type" "agent"
     "x-waymark-acts-for" "pat"
     "x-waymark-grant" (str (:id g))}))

(defn- parcels! [eng n]
  (vec (for [i (range n)]
         (str (:id (:row (inv/create! eng :parcel {:title (str "parcel " i)}
                                      (as "pat"))))))))

(deftest a-held-bulk-call-is-one-held-call-and-its-allow-replays-every-item
  (let [{:keys [eng h]} (world)
        _ (inv/create! eng :member {:display "pat" :actor_type "human"}
                       {:principal members/registrar :id "pat"})
        [a b c] (parcels! eng 3)
        asked (req h :post "/api/parcels/-/ship"
                   {:headers (leash! eng)
                    :body {:items [{:id a} {:id b} {:id c}]}})
        doc (json asked)
        hid (str (get-in doc [:data :held :held_call]))
        held (row-of eng :held_call hid)]
    (testing "the agent's three items are ONE held call carrying them all"
      (is (= 200 (:status asked)) (pr-str doc))
      (is (= 3 (get-in doc [:data :held :count])) (pr-str doc))
      (is (= {:succeeded 0 :refused 0 :failed 0}
             (select-keys (:data doc) [:succeeded :refused :failed])))
      (is (= 1 (store/with-tx (:storage eng)
                 #(store/count-matching (:storage eng) % :held_call [])))
          "one held call, not three")
      (is (= [a b c] (mapv #(str (:id %)) (get-in held [:data :door :items])))
          (pr-str (get-in held [:data :door])))
      (is (= "ship" (str (get-in held [:data :door :action]))))
      (is (every? #(= "packed" (state-of eng %)) [a b c]) "nothing written yet"))
    (testing "a row that moved since the ask is refused while the others land"
      (inv/invoke! eng :parcel c :unpack {} (as "pat"))
      (let [ok (req h :post (str "/api/held_calls/" hid "/-/allow")
                    {:headers {"x-waymark-principal" "pat"}})
            after (row-of eng :held_call hid)
            answer (some-> (get-in after [:data :answer]) str wire/read-json)]
        (is (= 200 (:status ok)) (pr-str (json ok)))
        (is (= "shipped" (state-of eng a)))
        (is (= "shipped" (state-of eng b)))
        (is (= "loose" (state-of eng c)))
        (is (= "done" (name (:state after)))
            (pr-str [(:state after) (get-in after [:data :reason])]))
        (is (= 2 (get-in answer [:data :succeeded])) (pr-str answer))
        (is (= 1 (get-in answer [:data :refused])) (pr-str answer))
        (is (= [(str "/api/parcels/" c)]
               (mapv :self (get-in answer [:data :refusals]))))))))

(deftest a-held-bulk-call-lands-all-three-on-the-allow
  (let [{:keys [eng h]} (world)
        _ (inv/create! eng :member {:display "pat" :actor_type "human"}
                       {:principal members/registrar :id "pat"})
        ids (parcels! eng 3)
        doc (json (req h :post "/api/parcels/-/ship"
                       {:headers (leash! eng) :body {:items (mapv #(hash-map :id %) ids)}}))
        hid (str (get-in doc [:data :held :held_call]))
        ok (req h :post (str "/api/held_calls/" hid "/-/allow")
                {:headers {"x-waymark-principal" "pat"}})]
    (is (= 200 (:status ok)) (pr-str (json ok)))
    (is (every? #(= "shipped" (state-of eng %)) ids))
    (is (= "done" (name (:state (row-of eng :held_call hid)))))))

(deftest a-held-bulk-call-whose-items-carry-input-replays-each-its-own
  (let [{:keys [eng h]} (world)
        _ (inv/create! eng :member {:display "pat" :actor_type "human"}
                       {:principal members/registrar :id "pat"})
        [a b] (parcels! eng 2)
        asked (req h :post "/api/parcels/-/stamp"
                   {:headers (leash! eng)
                    :body {:items [{:id a :input {:label "fragile"}}
                                   {:id b :input {:label "urgent"}}]}})
        doc (json asked)
        hid (str (get-in doc [:data :held :held_call]))
        held (row-of eng :held_call hid)]
    (testing "items with input mint ONE held call keeping each input"
      (is (= 200 (:status asked)) (pr-str doc))
      (is (= 2 (get-in doc [:data :held :count])) (pr-str doc))
      (is (= ["fragile" "urgent"]
             (mapv #(str (get-in % [:input :label])) (get-in held [:data :door :items])))
          (pr-str (get-in held [:data :door]))))
    (testing "the allow replays each item with its own input"
      (let [ok (req h :post (str "/api/held_calls/" hid "/-/allow")
                    {:headers {"x-waymark-principal" "pat"}})]
        (is (= 200 (:status ok)) (pr-str (json ok)))
        (is (= "done" (name (:state (row-of eng :held_call hid)))))
        (is (= ["shipped" "shipped"] (mapv #(state-of eng %) [a b])))
        (is (= "fragile" (get-in (row-of eng :parcel a) [:data :label])))
        (is (= "urgent" (get-in (row-of eng :parcel b) [:data :label])))))))

(deftest a-single-held-call-is-held-and-replayed-as-ever
  (let [{:keys [eng h]} (world)
        _ (inv/create! eng :member {:display "pat" :actor_type "human"}
                       {:principal members/registrar :id "pat"})
        [a] (parcels! eng 1)
        asked (req h :post (str "/api/parcels/" a "/-/seal") {:headers (leash! eng)})
        hid (str (:held_call (json asked)))
        door (get-in (row-of eng :held_call hid) [:data :door])]
    (is (= 202 (:status asked)) (pr-str (json asked)))
    (is (= a (str (:id door))))
    (is (nil? (:items door)))
    (is (= "packed" (state-of eng a)))
    (let [ok (req h :post (str "/api/held_calls/" hid "/-/allow")
                  {:headers {"x-waymark-principal" "pat"}})]
      (is (= 200 (:status ok)) (pr-str (json ok))))
    (is (= "sealed" (state-of eng a)))))
