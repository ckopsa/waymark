(ns waymark10.mayor-of-test
  "The person's mayor and the person's grants (ticket 7a544339): the
  mayor reads its person's grants, widens one by an ask anchored on it
  once the person approves, and its revoke of one is held for the
  person's tap and lands with allowed_by = the person. Another delegate
  of the person, and another member's delegate, see none of it. Over
  the ring handler on a memory engine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.dev :as dev]
            [waymark10.fixtures :as fx]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(defn- req [h method uri headers & [body]]
  (h (cond-> {:request-method method :uri uri :headers headers}
       body (assoc :body (wire/write-json body)))))

(defn- json [resp] (some-> (:body resp) wire/read-json))

(defn- id-of [resp] (last (str/split (str (:self (json resp))) #"/")))

(def ^:private pat {"x-waymark-principal" "pat"})

(defn- member! [eng id]
  (inv/create! eng :member {:display id :actor_type "human"}
               {:principal members/registrar :id id}))

(defn- seat!
  "An active seat named `nm`, opened by `owner` in person, who is then
  its owner."
  [eng nm owner]
  (:row (inv/create! eng :seat
                     {:name nm
                      :charter "Run the house for its owner."
                      :scope [{:kind "meal" :actions ["accept"]}]
                      :standing_ttl_seconds 604800
                      :cadence_seconds 3600
                      :budget_usd_per_week 5M
                      :sitting_budget_tokens 60000}
                     {:principal (t/principal {:id owner :type :human :display owner})})))

(defn- wears!
  "A grant of `body` for agent `id` acting for `person`, minted as an
  approved ask's is and accepted. → the headers the agent presents."
  [eng id person body]
  (let [g (:row (inv/create! eng :grant (assoc body :audience id)
                             {:principal grants/approvals-actor}))
        agent (assoc (t/principal {:id id :type :agent :display id})
                     :acts-for person)]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal agent})
    {"x-waymark-principal" id
     "x-waymark-actor-type" "agent"
     "x-waymark-acts-for" person
     "x-waymark-grant" (str (:id g))}))

(defn- grant-row [eng id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/load-row (:storage eng) tx :grant (str id) {}))))

(defn- log-of [eng id]
  (store/with-tx (:storage eng)
    (fn [tx] (store/transitions (:storage eng) tx
                                {:kind :grant :resource-id (str id)} {}))))

(defn- world
  "Pat's own accepted grant; pat's mayor; a sitter of pat's other seat,
  acting for pat; and olive's delegate."
  []
  (let [eng (dev/scratch! [fx/meal])]
    (roles/ensure-factory-roles! eng)
    (member! eng "pat")
    (member! eng "olive")
    (let [mayor (seat! eng "mayor" "pat")
          desk (seat! eng "desk" "pat")
          own (:row (inv/create! eng :grant
                                 {:audience "pat" :scope [{:kind "meal" :actions []}]}
                                 {:principal grants/approvals-actor}))]
      (inv/invoke! eng :grant (str (:id own)) :accept {}
                   {:principal (t/principal {:id "pat" :display "pat"})})
      {:eng eng :h (dev/handler eng)
       :own (str (:id own))
       :mayor (wears! eng "claude:pat" "pat" {:seat (str (:id mayor)) :substitute false})
       :desk (wears! eng "desk-hand" "pat" {:seat (str (:id desk)) :substitute false})
       :olives (wears! eng "olive-hand" "olive" {:scope [{:kind "meal" :actions []}]})})))

(deftest the-mayor-reads-its-persons-grants
  (let [{:keys [h own mayor desk olives]} (world)
        self (str "/api/grants/" own)
        listed (fn [hdrs]
                 (set (map :self (get-in (json (req h :get "/api/grants" hdrs))
                                         [:data :items]))))]
    (testing "the person's mayor reads it, by row and in the list"
      (is (= 200 (:status (req h :get self mayor))))
      (is (contains? (listed mayor) self)))
    (testing "another delegate of the person does not"
      (is (not= 200 (:status (req h :get self desk))))
      (is (not (contains? (listed desk) self))))
    (testing "another member's delegate does not"
      (is (not= 200 (:status (req h :get self olives))))
      (is (not (contains? (listed olives) self))))))

(deftest the-mayors-anchored-ask-widens-the-persons-grant-once-approved
  (let [{:keys [eng h own mayor desk]} (world)
        ask (fn [hdrs]
              (req h :post "/api/approval_requests" hdrs
                   {:task "Read the household's members."
                    :grant_id own
                    :scope [{:kind "member" :actions []}]}))
        kinds #(set (map (comp name :kind) (get-in (grant-row eng own) [:data :scope])))]
    (testing "another delegate of the person may not anchor on it"
      (is (not= 201 (:status (ask desk)))))
    (testing "the mayor's ask is filed, and widens nothing yet"
      (let [filed (ask mayor)]
        (is (= 201 (:status filed)) (pr-str (json filed)))
        (is (not (contains? (kinds) "member")))
        (testing "the person's approve widens the person's grant"
          (let [approved (req h :post (str "/api/approval_requests/" (id-of filed) "/-/approve") pat)]
            (is (= 200 (:status approved)) (pr-str (json approved)))
            (is (contains? (kinds) "member"))
            (is (contains? (kinds) "meal") "what it held stays")))))))

(deftest the-mayors-revoke-is-held-and-lands-with-the-persons-yes
  (let [{:keys [eng h own mayor]} (world)
        held (req h :post (str "/api/grants/" own "/-/revoke") mayor)
        hid (:held_call (json held))]
    (is (= 202 (:status held)) (pr-str (json held)))
    (is (some? hid))
    (is (= "accepted" (name (:state (grant-row eng own)))) "nothing written yet")
    (testing "the person's Allow revokes it in the mayor's hand"
      (req h :post (str "/api/held_calls/" hid "/-/allow") pat)
      (let [moved (some #(when (= "claude:pat" (str (get-in % [:actor :id]))) %)
                        (log-of eng own))]
        (is (= "revoked" (name (:state (grant-row eng own)))))
        (is (some? moved))
        (is (= "pat" (str (get-in moved [:actor :allowed_by]))) (pr-str (:actor moved)))))))
