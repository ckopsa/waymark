(ns waymark10.peer-calls-slots-test
  "A peer call stuck where an interrupt does not reach gives its slot of
  `peer-calls/serve!` back at its limit: nine hung calls, then one that
  is answered. No engine and no database: the peer row, its serve grant
  and the local run are test doubles."
  (:require [clojure.test :refer [deftest is]]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peers :as peers])
  (:import (java.util.concurrent CountDownLatch)))

(defn- stuck!
  "Wait on `gate`, deaf to every interrupt, as a socket read with no
  limit is."
  [^CountDownLatch gate]
  (loop []
    (when-not (try (.await gate) true (catch InterruptedException _ false))
      (recur))))

(deftest nine-hung-calls-then-an-answered-one
  (let [id (str (random-uuid))
        gate (CountDownLatch. 1)
        row {:id id :state :live :data {:name "laptop" :serve true}}]
    (try
      (with-redefs [peers/peer-row (fn [_ _] row)
                    peer-calls/serve-visibility (fn [& _] {:kinds #{}})
                    peer-calls/run-locally (fn [_ _ _ call]
                                             (when (:hang call) (stuck! gate))
                                             {:status 200 :headers {} :body "{}"})]
        (binding [peer-calls/*answer-ms* 200]
          (let [hung (doall (for [_ (range 9)]
                              (future (peer-calls/serve! nil id {:method "GET" :path "/api/tickets" :hang true}))))]
            (is (= (repeat 9 502) (map #(:status (deref % 10000 nil)) hung))))
          (let [answer (deref (future (peer-calls/serve! nil id {:method "GET" :path "/api/tickets"})) 10000 nil)]
            (is (= 200 (:status answer))))))
      (finally (.countDown gate)))))
