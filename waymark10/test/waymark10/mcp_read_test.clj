(ns waymark10.mcp-read-test
  "waymark10.server.mcp.read, carved out of mcp (ticket c7c2b65a): the
  read tools' definitions. The MCP conformance pack proves the tools
  through the dispatch; this file pins the carve itself — mcp still
  lists every tool it now reads from here, under the same wire names."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.server.mcp :as mcp]
            [waymark10.server.mcp.read :as mcp-read]
            [waymark10.server.mcp.surface :as surface]
            [waymark10.wire :as wire]))

(def ^:private carved
  [mcp-read/discover-tool mcp-read/schema-tool mcp-read/query-tool
   mcp-read/get-tool mcp-read/history-tool mcp-read/resolve-tool
   mcp-read/in-flight-tool])

(deftest mcp-lists-the-carved-tools
  (doseq [t carved]
    (is (some #{t} mcp/tools) (:name t))))

(deftest the-wire-names-did-not-move
  (is (= ["waymark_discover" "waymark_schema" "waymark_query" "waymark_get"
          "waymark_history" "waymark_resolve" "waymark_in_flight"]
         (mapv :name carved))))

(deftest the-staged-reads-take-a-caption
  (is (= mcp-read/caption-arg
         (get-in mcp-read/query-tool [:input-schema :properties :caption])))
  (is (= mcp-read/caption-arg
         (get-in mcp-read/get-tool [:input-schema :properties :caption]))))

(def ^:private discover-doc
  {:waymark "10"
   :kinds ["meal" "seat" "ticket"]
   :resources {:meal {:href "/api/meals" :actions ["create" "plan" "eat"]
                      :views ["week"] :filters ["state"] :nav "primary"
                      :domain "household" :purpose {:for "what we eat"}}
               :seat {:href "/api/seats" :actions ["create"] :views []
                      :filters [] :nav "engine"}
               :ticket {:href "/api/tickets" :actions ["create" "groom"]
                        :views [] :filters ["repo"] :nav "primary"
                        :domain "work"}}
   :doors {:ask {:posture "ask" :powers ["messages.read" "email.read"]
                 :powers_note "n" :constraints {:x ["repo"]}
                 :constraints_note "n" :glob_constraints {:x ["path"]}
                 :glob_constraints_note "n"
                 :anchor {:grant_id "g1" :note "n"}}}})

(deftest discover-takes-optional-filters
  (testing "domain keeps the kinds of that domain"
    (let [d (surface/filter-discover discover-doc nil {:domain "household"})]
      (is (= ["meal"] (:kinds d)))
      (is (= [:meal] (keys (:resources d))))
      (is (= (get-in discover-doc [:resources :meal]) (get-in d [:resources :meal])))))
  (testing "nav keeps the kinds of that tier"
    (is (= ["meal" "ticket"]
           (:kinds (surface/filter-discover discover-doc nil {:nav "primary"})))))
  (testing "granted_only keeps what the grant admits, everything unscoped"
    (is (= ["ticket"]
           (:kinds (surface/filter-discover discover-doc {:kind? #{:ticket}}
                                            {:granted_only true}))))
    (is (= ["meal" "seat" "ticket"]
           (:kinds (surface/filter-discover discover-doc nil {:granted_only true})))))
  (testing "index compacts entries and the ask tables"
    (let [d (surface/filter-discover discover-doc nil {:include "index"})
          ask (get-in d [:doors :ask])]
      (is (< (count (wire/write-json d)) (count (wire/write-json discover-doc))))
      (is (= {:href "/api/meals" :nav "primary" :action_count 3 :domain "household"}
             (get-in d [:resources :meal])))
      (is (= {:href "/api/seats" :nav "engine" :action_count 1}
             (get-in d [:resources :seat])))
      (is (= 2 (:powers_count ask)))
      (is (= {:grant_id "g1" :note "n"} (:anchor ask)))
      (is (= "ask" (:posture ask)))
      (is (not-any? #(contains? ask %)
                    [:powers :powers_note :constraints :constraints_note
                     :glob_constraints :glob_constraints_note]))))
  (testing "full is the entries whole"
    (is (= (:resources discover-doc)
           (:resources (surface/filter-discover discover-doc nil {:include "full"})))))
  (testing "an include other than full or index is a 422"
    (let [e (try (surface/filter-discover discover-doc nil {:include "tiny"})
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= 422 (:status (ex-data e))))
      (is (= :invalid-argument (:waymark10/problem (ex-data e)))))))

(deftest a-narrow-delegate-reads-the-catalog-and-its-granted-kinds
  (let [doc {:kinds ["change" "seat" "ticket"]}
        vis {:vocabulary-open? true :kind? #{:ticket :seat}}
        out (surface/with-granted-kinds vis doc)]
    (is (= ["change" "seat" "ticket"] (:kinds out)))
    (is (= ["seat" "ticket"] (:granted_kinds out)))))

(deftest an-explicit-grant-reads-its-projection-unchanged
  (let [doc {:kinds ["ticket"]}]
    (is (= doc (surface/with-granted-kinds {:kind? #{:ticket}} doc)))
    (is (= doc (surface/with-granted-kinds nil doc)))))

(deftest the-discover-description-names-both-postures
  (let [d (:description mcp-read/discover-tool)]
    (is (re-find #"requestable catalog" d))
    (is (re-find #"granted_kinds" d))
    (is (re-find #"x-waymark-grant" d))))
