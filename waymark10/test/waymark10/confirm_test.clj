(ns waymark10.confirm-test
  "The confirm sentence has one reading (waymark10.confirm), and the
  client and the MCP gate both read through it."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.client]
            [waymark10.confirm :as confirm]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.store.memory :as memory]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(deftest consequence-of-reads-the-description-then-the-label
  (testing "the declaration's :consequence rides display.description"
    (is (= "The link goes dead immediately and for good."
           (confirm/consequence-of
            {:display {:description "The link goes dead immediately and for good."
                       :label "Revoke"}}))))
  (testing "an entry with no description says its label"
    (is (= "Revoke" (confirm/consequence-of {:display {:label "Revoke"}}))))
  (testing "an entry with neither says the fallback"
    (is (= confirm/fallback (confirm/consequence-of {})))
    (is (= "This action requires confirmation." confirm/fallback)))
  (testing "the client and the MCP gate hold this accessor, not a copy"
    (is (identical? confirm/consequence-of
                    @#'waymark10.client/consequence-of))
    (is (identical? confirm/consequence-of
                    @#'waymark10.server.mcp/consequence-of))))

(deftest consequence-of-reads-safety-consequence-first
  (testing "an entry's safety.consequence outranks its description and label"
    (is (= "The suggestion is discarded."
           (confirm/consequence-of
            {:safety {:confirm true :consequence "The suggestion is discarded."}
             :display {:description "Something else." :label "Decline"}}))))
  (testing "without it, the description still speaks"
    (is (= "Something else."
           (confirm/consequence-of
            {:safety {:confirm true}
             :display {:description "Something else." :label "Decline"}})))))

(def ^:private dish
  (r/resource
   {:kind :cf_dish
    :plural "cf_dishes"
    :states [:suggested :retired]
    :initial :suggested
    :terminal #{:retired}
    :summary "{data.name} · {state}"
    :schema [:map [:name [:string {:min 1 :max 120}]]]
    :actions
    {:decline {:from #{:suggested} :to :retired
               :safety {:idempotent true :reversible false :confirm true
                        :consequence "The suggestion is discarded."}}
     :keep {:from #{:suggested} :to :suggested
            :safety {:idempotent true :reversible true :confirm false}}}}))

(deftest waymark-get-states-safety-consequence-on-a-confirm-door
  (let [elena (t/principal {:id "elena" :display "Elena"})
        eng (engine/engine {:storage (memory/storage) :resources [dish]})
        id (:id (:row (inv/create! eng :cf_dish {:name "tacos"} {:principal elena})))
        out (mcp/call-tool eng (mcp/door eng) {:principal elena}
                           "waymark_get" {:kind "cf_dish" :id id})
        actions (:actions (wire/read-json (get-in out [:content 0 :text])))
        decline (:decline actions)]
    (is (not (:isError out)))
    (testing "the confirm door states its sentence on safety"
      (is (= "The suggestion is discarded." (get-in decline [:safety :consequence])))
      (is (= (confirm/consequence-of decline)
             (get-in decline [:safety :consequence]))))
    (testing "a door without confirm states none"
      (is (not (contains? (:safety (:keep actions)) :consequence))))))
