(ns waymark10.peering-stored-test
  "Stored queries on remote kinds (docs/spec-peering.md § 14.3, piece
  10). A saved view and a dashboard slot on `laptop~ticket` are judged
  by the filters the peer publishes (R-14.21, R-14.25), and a dashboard
  with a local tile and a remote tile shows the remote tile as `away`,
  with its `seen_at`, while the peer is away (R-14.23). The peer row is
  a value; the owner rule and the link judge it as they do in the
  engine, with no database."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.dashboard :as dash]
            [waymark10.saved-view :as sv]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.stored :as stored]
            [waymark10.server.peers :as peers]
            [waymark10.stored-query :as sq]
            [waymark10.wire :as wire]))

(def seen "2026-01-01T00:00:00Z")

(def peer-row
  {:id "peer-1" :kind :peer :state :live
   :data {:name "laptop" :mount true :owner "ana" :audience "owner"
          :seen_at seen
          :surface (wire/write-json
                    {:discovery {:resources {:ticket {:href "/api/tickets"
                                                      :filters ["priority" "state"]}}}})}})

(defn- find-rows [kind _where _opts]
  (when (= :peer kind) [peer-row]))

(def ana {:type :human :id "ana"})

(defmacro ^:private with-peer [& body]
  `(with-redefs [owner/finder (constantly find-rows)
                 peers/peer-row (fn [_# _#] peer-row)]
     ~@body))

(deftest a-remote-name-is-a-peer-kind-and-not-a-power
  (is (sq/remote? "laptop~ticket"))
  (is (not (sq/remote? "ticket")))
  (is (not (sq/remote? "laptop~emila.read")))
  (is (not (sq/remote? "~ticket"))))

(deftest a-slot-on-a-remote-kind-is-judged-by-its-published-filters
  (testing "a published filter is clean"
    (is (= [] (dash/slot-problems (constantly nil) nil find-rows
                                  {:target "laptop~ticket" :where "state=open&priority=1"}))))
  (testing "R-14.21: a filter the peer does not publish is named"
    (let [ps (dash/slot-problems (constantly nil) nil find-rows
                                 {:target "laptop~ticket" :where "owner=ana"})]
      (is (= 1 (count ps)))
      (is (str/includes? (first ps) "filter owner"))))
  (testing "a kind no peer publishes"
    (is (str/includes? (first (dash/slot-problems (constantly nil) nil find-rows
                                                  {:target "desk~ticket"}))
                       "names no kind a peer publishes")))
  (testing "a measure on a remote kind is refused, not guessed"
    (is (some #(str/includes? % "measure")
              (dash/slot-problems (constantly nil) nil find-rows
                                  {:target "laptop~ticket" :measure {:stat "count"}})))))

(deftest a-saved-view-on-a-remote-kind-is-judged-by-its-published-filters
  (is (= [] (sv/problems (constantly nil) find-rows
                         {:target "laptop~ticket" :view_kind "list" :where "state=open"})))
  (is (str/includes? (first (sv/problems (constantly nil) find-rows
                                         {:target "laptop~ticket" :view_kind "list"
                                          :where "owner=ana"}))
                     "filter owner")))

(deftest the-query-string-is-the-collection-door's
  (is (= "state=open&sort=-priority&fields=title,state&rows=none"
         (stored/query-string {:where "state=open" :sort "-priority"
                               :fields [:title :state] :count? true})))
  (is (nil? (stored/query-string {}))))

(deftest a-stored-query-whose-filter-is-gone-answers-a-refusal-naming-it
  (with-peer
    (let [t (stored/run {} ana nil {:kind "laptop~ticket" :where "owner=ana"})]
      (is (= "refused" (:state t)))
      (is (str/includes? (first (:problems t)) "owner")))))

(deftest a-viewer-the-owner-rule-does-not-admit-finds-the-tile-gone
  (with-peer
    (is (= "gone" (:state (stored/run {} {:type :human :id "bo"} nil
                                      {:kind "laptop~ticket"}))))))

(deftest a-dashboard-shows-its-remote-tile-away-while-the-peer-is-away
  (with-peer
    (let [slots [{:id "s1" :data {:label "Mine" :target "ticket" :where "state=open"}}
                 {:id "s2" :data {:label "Laptop" :target "laptop~ticket"
                                  :where "state=open"}}]
          [local remote] (stored/tiles {} ana nil slots)]
      (is (= {:slot "s1" :label "Mine" :target "ticket" :state "local"} local))
      (is (= "away" (:state remote)))
      (is (= seen (:seen_at remote)))
      (is (= "laptop" (:peer remote)))
      (is (= "s2" (:slot remote))))))
