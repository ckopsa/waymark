(ns waymark10.mcp-seat-halted-test
  "A walled seat's MCP tool call answers `seat_halted` (409), not the
  concealing 404 and its ask hint, while the map still answers
  (ticket 2a964e4a). No database: the wall rides the session."
  (:require [clojure.test :refer [deftest is testing]]
            [jsonista.core :as j]
            [waymark10.server.mcp.wire :as mcp-wire]))

(def ^:private seat-id "5eat0000-0000-0000-0000-000000000001")

(def ^:private walled
  {:visibility {:seat {:id seat-id :reason "model_not_held"
                       :detail "This session declares no model."}}})

(def ^:private open-seat
  {:visibility {:seat {:id seat-id :reason nil}}})

(defn- not-found []
  (mcp-wire/result "{\"status\":404,\"title\":\"Not found\"}" true 404))

(defn- doc [res]
  (j/read-value (:text (first (:content res))) j/keyword-keys-object-mapper))

(deftest a-walled-seat-hears-seat-halted-on-a-tool-call
  (let [res (mcp-wire/attempt walled "waymark_query" not-found)]
    (is (true? (:isError res)))
    (is (= 409 (:waymark10.server.mcp/status (meta res))))
    (is (= 1 (count (:content res))) "no not-found-hint")
    (is (= 409 (:status (doc res))))
    (is (= "seat_halted" (:error (doc res))))
    (is (= "model_not_held" (:reason (doc res))))
    (is (= seat-id (:seat (doc res))))))

(deftest a-walled-seat-still-reads-the-map
  (let [ok (mcp-wire/value-result {:kinds []})]
    (is (= ok (mcp-wire/attempt walled "waymark_discover" (constantly ok))))
    (testing "and a discover 404 is left as it was"
      (is (= 404 (:waymark10.server.mcp/status
                  (meta (mcp-wire/attempt walled "waymark_discover" not-found)))))))
  (testing "a success on another tool passes through"
    (let [ok (mcp-wire/value-result {:items []})]
      (is (= ok (mcp-wire/attempt walled "waymark_query" (constantly ok)))))))

(deftest an-unwalled-404-keeps-its-hint
  (let [res (mcp-wire/attempt open-seat "waymark_query" not-found)]
    (is (= 404 (:waymark10.server.mcp/status (meta res))))
    (is (= 2 (count (:content res)))))
  (testing "…and so does a call made without a session"
    (is (= 2 (count (:content (mcp-wire/attempt "waymark_query" not-found)))))))
