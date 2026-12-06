(ns waymark10.promise-remote-check-test
  "A promise check on a remote kind (docs/spec-peering.md R-14.24): a
  query on `laptop~ticket` is counted through the stored query, as the
  promise's owner. Its answer is recorded while the peer answers; while
  the peer is away the check is unknown, an :error, which breaks
  nothing; and a promise whose owner does not own the peer cannot name
  its kind. The peer row is a value, with no database."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.stored :as stored]
            [waymark10.server.promises :as promises]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def peer-row
  {:id "peer-1" :kind :peer :state :live
   :data {:name "laptop" :mount true :owner "ana" :audience "owner"
          :seen_at "2026-01-01T00:00:00Z"
          :surface (wire/write-json
                    {:discovery {:resources {:ticket {:href "/api/tickets"
                                                      :filters ["priority" "state"]}}}})}})

(defn- find-rows [kind _where _opts]
  (when (= :peer kind) [peer-row]))

(def holds {:query {:kind "laptop~ticket" :filter {:state "open"} :expect "count_lte" :count_lte 2}})

(defn- check-with [answer]
  (let [asked (atom [])]
    (with-redefs [stored/run (fn [_eng principal _vis q]
                               (swap! asked conj [(:id principal) q])
                               answer)
                  promises/owner-visibility (constantly nil)]
      [(#'promises/check {} holds {:id "r1"} nil nil "ana") @asked])))

(deftest a-check-on-a-remote-kind-records-the-peer's-answer
  (testing "the count is asked of the peer as the owner, rows=none"
    (let [[v asked] (check-with {:state "ok" :peer "laptop" :total 1})]
      (is (= [:pass nil] v))
      (is (= [["ana" {:kind "laptop~ticket" :where "state=open" :count? true}]] asked))))
  (testing "a count past the promise is a failure, as a local one is"
    (let [[[verdict cause]] (check-with {:state "ok" :peer "laptop" :total 3})]
      (is (= :fail verdict))
      (is (= "laptop~ticket expected at most 2 and read 3" cause)))))

(deftest a-check-while-the-peer-is-away-is-unknown-and-breaks-nothing
  (let [[[verdict cause]] (check-with {:state "away" :peer "laptop" :seen_at "2026-01-01T00:00:00Z"})]
    (is (= :error verdict) "an :error is recorded, never a breach")
    (is (str/starts-with? cause "unknown: peer laptop is away"))))

(deftest a-refused-or-gone-check-says-so
  (is (= [:error "refused: filter owner is not published"]
         (first (check-with {:state "refused" :peer "laptop" :problems ["filter owner is not published"]}))))
  (is (str/starts-with? (second (first (check-with {:state "gone" :peer "laptop"}))) "gone:")))

(deftest one-evaluation-asks-an-away-peer-once
  (let [n (atom 0)]
    (with-redefs [stored/run (fn [& _] (swap! n inc) {:state "away" :peer "laptop"})
                  promises/owner-visibility (constantly nil)]
      (binding [promises/*answers* (atom {})]
        (doseq [id ["r1" "r2" "r3"]]
          (#'promises/check {} {:query {:kind "laptop~ticket" :filter {:id "{id}"} :expect "some"}}
                            {:id id} nil nil "ana"))))
    (is (= 1 @n))))

(defn- judge [owner-id principal]
  ((:check promises/a-remote-check-is-the-owners)
   nil
   (cond-> {:holds holds} owner-id (assoc :owner owner-id))
   {:principal principal :find find-rows}))

(deftest a-member-who-does-not-own-the-peer-cannot-name-its-kind
  (is (t/allow? (judge nil {:type :human :id "ana"})))
  (is (t/deny? (judge nil {:type :human :id "bo"})))
  (is (t/deny? (judge "bo" {:type :human :id "ana"})))
  (testing "a local kind is not this guard's"
    (is (t/allow? ((:check promises/a-remote-check-is-the-owners)
                   nil {:holds {:query {:kind "ticket" :expect "none"}}}
                   {:principal {:type :human :id "bo"} :find find-rows}))))
  (testing "the owner rule is the mount's"
    (is (owner/sees? find-rows {:principal {:id "ana"}} nil "laptop~ticket"))))
