(ns waymark10.peering-fanout-test
  "in_flight between peers (docs/spec-peering.md § 14.4, piece 11). The
  local rows are answered whatever the peers do; an away peer is named
  under `peers.away` (R-14.28); an answering peer's rows carry `peer`
  and its holders the prefix, cut at 100 (R-14.27). The peer row is a
  value, and the link is the engine's own, with no database."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.fanout :as fanout]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peers :as peers]
            [waymark10.wire :as wire]))

(def peer-row
  {:id "peer-1" :kind :peer :state :live
   :data {:name "laptop" :mount true :owner "ana" :audience "owner"
          :seen_at "2026-01-01T00:00:00Z"
          :surface (wire/write-json
                    {:discovery {:resources {:ticket {:href "/api/tickets"}}}})}})

(defn- find-rows [kind _where _opts]
  (when (= :peer kind) [peer-row]))

(def ana {:type :human :id "ana"})

(def local-doc
  {:waymark "in_flight"
   :filters {}
   :facets {:holder ["person"]}
   :counts {:waiting_on_person 1 :held_by_nobody 0 :overdue 0 :lease_stale 0 :total 1}
   :groups [{:holder "person" :total 1 :overdue 0 :lease_stale 0
             :rows [{:kind "ticket" :id "t1" :holder "person"}]}]})

(defmacro ^:private with-peer [& body]
  `(with-redefs [owner/finder (constantly find-rows)
                 peers/peer-row (fn [_# _#] peer-row)]
     ~@body))

(defn- remote-doc [n]
  {:waymark "in_flight"
   :groups [{:holder "seat:code-seat"
             :rows (vec (for [i (range n)]
                          {:kind "ticket" :id (str "r" i) :holder "seat:code-seat"}))}]})

(deftest an-away-peer-is-named-and-the-local-rows-still-answer
  (with-peer
    (let [doc (fanout/in-flight {} ana nil {} local-doc)]
      (is (= ["laptop"] (get-in doc [:peers :away])))
      (is (= [] (get-in doc [:peers :answered])))
      (is (= (:groups local-doc) (:groups doc)))
      (is (= 1 (get-in doc [:counts :total]))))))

(deftest a-caller-the-owner-rule-does-not-admit-asks-no-peer
  (with-peer
    (is (= local-doc (fanout/in-flight {} {:type :human :id "bo"} nil {} local-doc)))))

(deftest an-answering-peer's-rows-carry-the-peer-and-the-prefix
  (with-peer
    (let [sent (atom nil)]
      (with-redefs [peer-calls/forward! (fn [_ _ req]
                                          (reset! sent req)
                                          {:status 200 :body (wire/write-json (remote-doc 2))})]
        (let [doc (fanout/in-flight {} ana nil {:holder "laptop~seat:code-seat"} local-doc)
              remote (last (:groups doc))]
          (testing "the holder crosses without its prefix"
            (is (= "/api/-/in-flight" (:path @sent)))
            (is (= "holder=seat%3Acode-seat" (:query @sent)))
            (is (= {:principal "ana"} (:caller @sent))))
          (is (= ["laptop"] (get-in doc [:peers :answered])))
          (is (= "laptop~seat:code-seat" (:holder remote)))
          (is (every? #(= "laptop" (:peer %)) (:rows remote)))
          (is (= 3 (get-in doc [:counts :total]))))))))

(deftest a-filter-naming-another-peer-is-not-sent
  (is (nil? (fanout/query-of "laptop" {:holder "desk~person"})))
  (is (= "" (fanout/query-of "laptop" {})))
  (is (= "domain=work" (fanout/query-of "laptop" {:domain "laptop~work"}))))

(deftest a-peer-gets-100-rows
  (with-peer
    (with-redefs [peer-calls/forward! (fn [_ _ _]
                                        {:status 200 :body (wire/write-json (remote-doc 120))})]
      (let [doc (fanout/in-flight {} ana nil {} local-doc)]
        (is (= ["laptop"] (get-in doc [:peers :truncated])))
        (is (= 100 (count (:rows (last (:groups doc))))))))))

(deftest a-peer-that-does-not-answer-in-time-is-timed-out
  (with-peer
    (with-redefs [peer-calls/forward! (fn [_ _ _]
                                        {:status 504
                                         :body (wire/write-json
                                                {:type "https://waymark.dev/problems/peer-timeout"})})]
      (let [doc (fanout/in-flight {} ana nil {} local-doc)]
        (is (= ["laptop"] (get-in doc [:peers :timed_out])))
        (is (= (:groups local-doc) (:groups doc)))))))

;; ── the held read (R-14.29) ─────────────────────────────────────────────

(def local-held
  {:waymark "held" :for "ana" :total 1
   :rows [{:kind "held_call" :id "h-local" :state "held"}]
   :dismissed {:count 0 :rows []}})

(deftest an-away-peer-is-named-and-the-local-held-calls-still-answer
  (with-peer
    (let [doc (fanout/held {} ana nil local-held)]
      (is (= ["laptop"] (get-in doc [:peers :away])))
      (is (= (:rows local-held) (:rows doc)))
      (is (= 1 (:total doc))))))

(deftest a-peer's-held-calls-for-the-caller-are-shown
  (with-peer
    (let [sent (atom nil)]
      (with-redefs [peer-calls/forward! (fn [_ _ req]
                                          (reset! sent req)
                                          {:status 200
                                           :body (wire/write-json
                                                  {:waymark "held" :for "ana" :total 1
                                                   :rows [{:kind "held_call" :id "h-remote"
                                                           :state "held"}]})})]
        (let [doc (fanout/held {} ana nil local-held)]
          (testing "the forward names the caller and sends no filter"
            (is (= "/api/-/watches/held" (:path @sent)))
            (is (nil? (:query @sent)))
            (is (= {:principal "ana"} (:caller @sent))))
          (is (= ["laptop"] (get-in doc [:peers :answered])))
          (is (= ["h-local" "h-remote"] (mapv :id (:rows doc))))
          (is (= "laptop" (:peer (last (:rows doc)))))
          (is (= 2 (:total doc))))))))

(deftest a-caller-the-owner-rule-does-not-admit-asks-no-peer-for-held
  (with-peer
    (is (= local-held (fanout/held {} {:type :human :id "bo"} nil local-held)))))
