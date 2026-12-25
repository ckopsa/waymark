(ns factory10.github-events-test
  "A repo_policy says whether GitHub's events ever arrived for its
  repository (ticket 004d9509): the pass's marks, the judgment, the
  summary line and the owner card. Pure — no engine, no database.

  Run: cd factory10 && clojure -M:test"
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [factory10.resources.repo-policy :as rp]
            [factory10.sources.github-events :as events])
  (:import (java.time Instant)))

(def ^:private now (Instant/parse "2026-12-25T09:00:00Z"))

(defn- at [s] (Instant/parse s))

(deftest a-receipt-names-its-repository
  (is (= "ckopsa/relay"
         (events/repository-of
          "{\"pull_request\":{\"head\":{\"repo\":{\"full_name\":\"someone/fork\"}}},\"repository\":{\"full_name\":\"ckopsa/relay\"}}")))
  (testing "a body cut short, or with no repository, names none"
    (is (nil? (events/repository-of "{\"repository\":{\"full_na")))
    (is (nil? (events/repository-of "{\"zen\":\"hi\"}")))
    (is (nil? (events/repository-of nil)))))

(deftest the-marks-move-forward-only
  (let [policy {:data {:repository "ckopsa/relay"}}]
    (testing "no integration: nothing to judge by, nothing written"
      (is (= {} (events/marks policy nil now))))
    (testing "read, and none named it"
      (is (= {:github_events_read_at now}
             (events/marks policy {"ckopsa/waymark" (at "2026-12-25T08:00:00Z")} now))))
    (testing "read, and the newest one that named it"
      (is (= {:github_events_read_at now :github_event_at (at "2026-12-25T08:00:00Z")}
             (events/marks policy {"ckopsa/relay" (at "2026-12-25T08:00:00Z")} now))))
    (testing "an event pushed out of the window stays seen"
      (is (= {:github_events_read_at now :github_event_at (at "2026-12-20T08:00:00Z")}
             (events/marks (assoc-in policy [:data :github_event_at] "2026-12-20T08:00:00Z")
                           {} now))))))

(deftest the-silence-is-judged
  (is (nil? (rp/github-silence {:repository "ckopsa/relay"})) "not read yet")
  (is (= :none (rp/github-silence {:github_events_read_at now})))
  (is (nil? (rp/github-silence {:github_events_read_at now
                                :github_event_at "2026-12-20T08:00:00Z"}))
      "a quiet repository whose pull requests do not move is not silent")
  (is (nil? (rp/github-silence {:github_events_read_at now
                                :github_event_at "2026-12-24T08:00:00Z"
                                :forge_cursor "2026-12-24T20:00:00Z"})))
  (is (= :stopped (rp/github-silence {:github_events_read_at now
                                      :github_event_at "2026-12-20T08:00:00Z"
                                      :forge_cursor "2026-12-24T20:00:00Z"}))))

(deftest the-summary-and-the-card-name-it
  (is (= "ckopsa/relay · no GitHub events · line empty · base green"
         (rp/summary-line {:repository "ckopsa/relay" :base_state "green"
                           :github_events_read_at now}
                          :active now)))
  (is (= "ckopsa/relay · GitHub events stopped 12-20 08:00Z · line empty"
         (rp/summary-line {:repository "ckopsa/relay"
                           :github_events_read_at now
                           :github_event_at "2026-12-20T08:00:00Z"
                           :forge_cursor "2026-12-24T20:00:00Z"}
                          :active now)))
  (let [policy {:state :active
                :data {:repository "ckopsa/relay" :enrolled_at now
                       :github_events_read_at now}}]
    (is (str/starts-with? (rp/owner-card policy {}) "GitHub has sent no event"))
    (is (nil? (rp/owner-card (assoc-in policy [:data :github_event_at] now) {})))
    (is (nil? (rp/owner-card (assoc policy :state :retired) {})))))
