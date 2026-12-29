(ns waymark10.kaocha-hooks
  "Hooks tests.edn hands kaocha. Not a test namespace: its name does not
  end in -test, so kaocha loads it only as a hook."
  (:require [waymark10.server.peers :as peers]))

(defn release-peers
  "After each namespace, empty `peers/handlers`. The peering tests
  register every engine they build there, by url, and none removes its
  own; the atom outlives the test, so each handler (its assembled UI
  page, its engine, the engine's storage) stayed reachable for the rest
  of the shard, and test10 shards 1 and 4 ran out of heap at main
  84266de. No namespace registers a handler at load or in a :once
  fixture that a later namespace reads, so a namespace's end is safe."
  [testable _test-plan]
  (when (= :kaocha.type/ns (:kaocha.testable/type testable))
    (reset! peers/handlers {}))
  testable)
