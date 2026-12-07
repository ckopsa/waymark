(ns waymark10.peering-local-only-test
  "The local features that do not take a kind of a peer in this version
  (docs/spec-peering.md R-14.35): a notice rule, a notifier, a job, a
  quest, a walkthrough, a goal's measure and a dashboard slot's
  measure. Each refuses a write naming `laptop~ticket` with a sentence
  that names the kind; a refused create makes no row. No database: each
  wall judges the write's input, as the create door does."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.dashboard :as dash]
            [waymark10.guards :as g]
            [waymark10.server.goals :as goals]
            [waymark10.server.held-calls.notice-rule-guards :as nr]
            [waymark10.server.invitations :as invitations]
            [waymark10.server.jobs :as jobs]
            [waymark10.server.quests :as quests]
            [waymark10.server.walkthroughs :as walkthroughs]
            [waymark10.types :as t]))

(def ^:private said "does not take a kind of a peer in this version")

(def ^:private registry
  "A registry that serves no kind: a kind of a peer is never one of
  this engine's declarations."
  {:rdef-of (constantly nil)})

(defn- refusal
  "The sentence `guard` refuses `inp` with, or nil when it allows it."
  [guard inp ctx]
  (let [v ((:check guard) nil inp ctx)]
    (when (t/deny? v) (g/render-reason guard v nil))))

(defn- says-it? [sentence kind]
  (and (string? sentence)
       (str/includes? sentence kind)
       (str/includes? sentence said)))

(deftest a-notice-rule-on-a-kind-of-a-peer-is-refused
  (let [s (refusal nr/address-names-a-member
                   {:kind "laptop~ticket" :address {:field "requester"}} registry)]
    (is (says-it? s "laptop~ticket") s)
    (is (str/includes? s "a notice rule") s))
  (testing "a kind this engine does not serve keeps its own sentence"
    (is (str/includes? (refusal nr/address-names-a-member
                                {:kind "nowhere" :address {:field "requester"}} registry)
                       "names no kind this engine serves"))))

(deftest a-notifier-on-a-kind-of-a-peer-is-refused
  (let [s (refusal nr/hears-no-kind-of-a-peer
                   {:on [{:kind "ticket"} {:kind "laptop~ticket"}]} {})]
    (is (says-it? s "laptop~ticket") s)
    (is (str/includes? s "a notifier") s))
  (testing "a notifier on this engine's kinds is not this wall's"
    (is (nil? (refusal nr/hears-no-kind-of-a-peer {:on [{:kind "ticket"}]} {})))
    (is (nil? (refusal nr/hears-no-kind-of-a-peer {:name "renamed"} {})))))

(deftest a-job-on-a-kind-of-a-peer-is-refused
  (let [s (refusal jobs/a-job-takes-no-kind-of-a-peer
                   {:action "close" :kind "laptop~ticket" :ids ["t1"]}
                   {:principal jobs/worker-actor})]
    (is (says-it? s "laptop~ticket") s)
    (is (str/includes? s "a job") s))
  (is (nil? (refusal jobs/a-job-takes-no-kind-of-a-peer
                     {:action "close" :kind "ticket" :ids ["t1"]}
                     {:principal jobs/worker-actor}))))

(deftest a-quest-on-a-row-of-a-peer-is-refused
  (doseq [self ["/api/laptop~tickets/t1" "/api/-/via/laptop/tickets/t1"]]
    (testing self
      (let [s (refusal quests/the-owner-sees-the-goal
                       {:self self :action "close"} registry)]
        (is (says-it? s "laptop~tickets") s)
        (is (str/includes? s "a quest") s)))))

(deftest a-walkthrough-step-on-a-row-of-a-peer-is-refused
  (let [s (refusal walkthroughs/the-author-sees-every-step
                   {:steps [{:self "/api/laptop~tickets/t1" :action "close"}]}
                   registry)]
    (is (says-it? s "laptop~tickets") s)
    (is (str/includes? s "step 1") s)
    (is (str/includes? s "a walkthrough") s)))

(deftest a-row-of-this-engine-is-not-a-peer's
  (is (nil? (invitations/peer-self "/api/tickets/t1")))
  (is (= "laptop~tickets" (invitations/peer-self "/api/laptop~tickets/t1")))
  (is (= "laptop~tickets" (invitations/peer-self "/api/-/via/laptop/tickets/t1"))))

(deftest a-goal-on-a-measure-of-a-peer-is-refused
  (let [inp {:measure "laptop~ticket.open_count" :op ">=" :target 1M}
        s (refusal goals/measure-is-not-of-a-peer inp {})]
    (is (says-it? s "laptop~ticket") s)
    (is (str/includes? s "a measure") s)
    (testing "one sentence: measure-is-declared leaves a peer's kind to it"
      (is (nil? (refusal goals/measure-is-declared inp registry)))))
  (is (nil? (refusal goals/measure-is-not-of-a-peer {:measure "order.shipped_on_time"} {}))))

(deftest a-dashboard-slot-with-a-measure-on-a-kind-of-a-peer-is-refused
  (let [ps (dash/slot-problems (constantly nil) nil nil
                               {:target "laptop~ticket"
                                :measure {:stat "count" :at "created_at"}})]
    (is (some #(and (says-it? % "laptop~ticket") (str/includes? % "a measure")) ps)
        (pr-str ps))))
