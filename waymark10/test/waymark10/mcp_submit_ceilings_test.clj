(ns waymark10.mcp-submit-ceilings-test
  "The ceilings a code seat's sit hands it (ticket ca3d1414): the
  values beside `submit_means`, read from the policy row and the
  change's area — its lane — and the sentence's ways out of an
  over-ceiling refusal."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.mcp.notes :as notes]))

(def ^:private policy
  {:data {:max_lines 400
          :max_lines_outside 40
          :uncounted_paths ["waymark10/test"]
          :lane_max_lines {"sfs/wire" 1200}}})

(deftest no-area-is-max-lines-alone
  (testing "a change with no lane hears only max_lines, as before"
    (is (= {"max_lines" 400} (notes/submit-ceilings policy {:data {}}))))
  (testing "an area with no outside ceiling stated is max_lines alone"
    (is (= {"max_lines" 400}
           (notes/submit-ceilings {:data {:max_lines 400}}
                                  {:data {:lane "waymark10/src"}}))))
  (testing "a repository with no policy has no ceilings"
    (is (nil? (notes/submit-ceilings nil {:data {}})))))

(deftest an-area-carries-its-outside-ceiling
  (is (= {"max_lines" 400
          "max_lines_outside" 40
          "area" ["waymark10/src/a" "waymark10/src/b"]
          "uncounted_paths" ["waymark10/test"]}
         (notes/submit-ceilings policy
                                {:data {:lane ["waymark10/src/a" "waymark10/src/b/"]}}))))

(deftest a-lane-override-is-the-area-ceiling
  (testing "a one-path lane under a lane_max_lines prefix wears that ceiling"
    (is (= 1200 (get (notes/submit-ceilings policy {:data {:lane "sfs/wire/screens"}})
                     "max_lines")))
    (is (str/includes? (notes/submit-means policy {:data {:lane "sfs/wire/screens"}})
                       "not more than 1200 changed lines")))
  (testing "an area with one path outside every prefix keeps max_lines"
    (is (= 400 (get (notes/submit-ceilings policy {:data {:lane ["sfs/wire" "sfs/core"]}})
                    "max_lines")))))

(deftest the-sentence-names-the-ways-out
  (testing "with an area and an outside ceiling: too_large, or its own ticket"
    (let [s (notes/submit-means policy {:data {:lane "waymark10/src"}})]
      (is (str/includes? s "not more than 40 of them outside waymark10/src"))
      (is (str/includes? s "write too_large naming the point where the work should be cut"))
      (is (str/includes? s "say that the outside edit needs its own ticket."))
      (is (not (str/includes? s "trim the")))))
  (testing "with no area: too_large alone"
    (let [s (notes/submit-means policy {:data {}})]
      (is (str/includes? s "not more than 400 changed lines"))
      (is (str/includes? s "write too_large naming the point where the work should be cut."))
      (is (not (str/includes? s "its own ticket"))))))
