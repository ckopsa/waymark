(ns waymark10.wants-test
  "The want's law as data (docs/spec-wants.md §3, §5): the numbers, the
  reasons and the miss count. Pure: no engine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.wants :as law]))

(deftest the-numbers-are-the-specs
  (is (= {:nudges-per-want    {:count 2 :days 7}
          :nudges-per-member  {:count 1 :hours 24}
          :miss-wall          3
          :record-expires     {:days 3}
          :not-now-max        {:days 180}
          :attempts-max       60}
         law/limits)))

(deftest the-reasons-are-a-short-fixed-list
  (is (= ["as_arranged" "changed_it_myself"] (get law/reasons "started")))
  (is (= ["no_time" "no_energy" "too_big" "wanted_company" "forgot" "something_else"]
         (get law/reasons "missed")))
  (is (= 8 (count law/all-reasons)))
  (testing "a reason fits its own result only"
    (is (nil? (law/reason-problem "started" "as_arranged" nil)))
    (is (nil? (law/reason-problem "missed" "too_big" "")))
    (is (str/includes? (law/reason-problem "started" "too_big" nil) "not a reason for `started`"))
    (is (str/includes? (law/reason-problem "unrecorded" "forgot" nil) "not a result a person records")))
  (testing "something_else needs words; any reason takes them"
    (is (str/includes? (law/reason-problem "missed" "something_else" " ") "needs a few words"))
    (is (nil? (law/reason-problem "missed" "something_else" "The garage flooded.")))
    (is (nil? (law/reason-problem "started" "changed_it_myself" "Did the legs instead.")))))

(deftest silence-counts-as-a-miss-and-a-start-resets-it
  (is (= 1 (law/misses-after 0 "missed")))
  (is (= 2 (law/misses-after 1 "unrecorded")))
  (is (= 1 (law/misses-after nil "missed")))
  (is (= 0 (law/misses-after 2 "started")))
  (is (not (law/walled? 2)))
  (is (law/walled? 3)))

(deftest only-the-last-attempt-can-be-open
  (is (nil? (law/open-attempt [])))
  (is (nil? (law/open-attempt [{:n 1 :result "missed"}])))
  (is (= {:n 2} (law/open-attempt [{:n 1 :result "missed"} {:n 2}]))))
