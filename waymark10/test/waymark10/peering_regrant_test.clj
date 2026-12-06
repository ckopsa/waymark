(ns waymark10.peering-regrant-test
  "A row that goes out of the grant (docs/spec-peering.md R-14.19, piece
  9b). The serving engine sends one regrant mark for each listened kind
  on each change of the serve scope, narrower or wider; the local engine
  reads its refs of that kind again, and the link's report that the
  peer is not served runs the same re-read one time. A ref that reads
  gone stays as text, and the row page shows \"gone from laptop\"."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.ref-wall :as ref-wall]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.events :as events]
            [waymark10.server.peering.gone :as gone]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "ticket" :actions ["close"]}])

(def ^:private ticket
  (r/resource
   {:kind :ticket
    :plural "tickets"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :filterable {:state #{:eq :in}}
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Closing is acknowledged."}
             :display {:label "Close" :order 1 :description "Close this ticket"}}}}))

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 8950 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- paired
  "The laptop, which serves the hosted engine `ticket`, and the id of its
  row for the hosted engine."
  []
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (:row (inv/create! hosted :peer {:name "laptop" :mount true :serve false :url laptop-url}
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:data :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    {:laptop laptop :lid lid}))

(deftest a-change-of-the-serve-scope-sends-one-regrant-for-each-listened-kind
  (let [{:keys [laptop lid]} (paired)
        vis-of #(peer-calls/serve-visibility laptop %)
        _ (events/listen! laptop lid [{:kind "ticket" :actions "*"}] "h1"
                          (vis-of (peers/peer-row laptop lid)))
        row (peers/peer-row laptop lid)
        frames #(:frames (events/frames-after laptop % (vis-of row) nil (Instant/now)))]
    (is (= [] (frames row)) "the first batch only notes the scope")
    (is (= [] (frames row)))
    (testing "narrower"
      (is (= [{:regrant {:kind "ticket"}}] (frames (assoc-in row [:data :serve_scope] []))))
      (is (= [] (frames (assoc-in row [:data :serve_scope] []))) "one time"))
    (testing "wider again"
      (is (= [{:regrant {:kind "ticket"}}] (frames row))))))

(deftest the-link-report-runs-the-re-read-one-time-until-a-batch-comes
  (let [heard (atom [])
        row {:id "regrant-test-peer" :data {:name "laptop"}}]
    (events/register! ::regrant {:entries (fn [_] [{:kinds ["laptop~ticket"]}])
                                 :regrant! (fn [_ peer fulls] (swap! heard conj [peer fulls]))})
    (try
      (events/regrant! nil row ["ticket"])
      (is (= [["laptop" #{"laptop~ticket"}]] @heard))
      (reset! heard [])
      (is (true? (events/unserved! nil row)))
      (is (nil? (events/unserved! nil row)) "a second report runs nothing")
      (is (= [["laptop" #{"laptop~ticket"}]] @heard))
      (events/served! (:id row))
      (is (true? (events/unserved! nil row)) "after a batch, the next report runs it again")
      (finally
        (events/served! (:id row))
        (events/register! ::regrant {})))))

(deftest a-refusal-of-the-link-says-not-served-or-paused
  (let [refusal (fn [standing]
                  {:status 403
                   :body (str "{\"type\":\"https://waymark.dev/problems/peer-not-served\",\"standing\":\""
                              standing "\"}")})]
    (is (= :refused (peer-calls/not-served (refusal "live"))))
    (is (= :paused (peer-calls/not-served (refusal "paused"))))
    (is (nil? (peer-calls/not-served {:status 404 :body "{}"})))))

(deftest a-gone-ref-stays-as-text-until-it-reads-known
  (let [st (memory/storage)
        eng (engine/engine {:storage st :resources [ticket]})
        ref "laptop~ticket:regrant-t1"
        row ["ticket" "regrant-local-1"]
        data {:blocked_by [ref]}
        shown [{:ref ref :peer "laptop" :text "gone from laptop"}]]
    (ref-wall/mark-ref! eng [row] ref {:ref :gone :peer "laptop"})
    (is (= shown (ref-wall/gone-of :ticket "regrant-local-1" data)))
    (is (some #{row} (ref-wall/gone-rows)))
    (is (= [["ticket" "regrant-local-1" ref "laptop"]] (gone/entries st)))
    (testing "a row that no longer holds the ref shows none"
      (is (= [] (ref-wall/gone-of :ticket "regrant-local-1" {}))))
    (testing "the record is stored: an engine started again on the same store still shows it"
      (reset! ref-wall/gone-refs {})
      (is (= [] (ref-wall/gone-of :ticket "regrant-local-1" data)) "the process forgot")
      (engine/engine {:storage st :resources [ticket]})
      (is (= shown (ref-wall/gone-of :ticket "regrant-local-1" data)))
      (is (some #{row} (ref-wall/gone-rows))))
    (testing "unknown, the peer paused or away, leaves it"
      (ref-wall/mark-ref! eng [row] ref {:ref :unknown :peer "laptop"})
      (is (= 1 (count (ref-wall/gone-of :ticket "regrant-local-1" data))))
      (is (= 1 (count (gone/entries st)))))
    (testing "known again lets it go, from the store too"
      (ref-wall/mark-ref! eng [row] ref {:ref :known :peer "laptop" :state "open"})
      (is (= [] (ref-wall/gone-of :ticket "regrant-local-1" data)))
      (is (not (some #{row} (ref-wall/gone-rows))))
      (is (= [] (gone/entries st))))))

(deftest the-record-lets-go-when-the-row-drops-the-ref-or-the-peer-is-retired
  (let [st (memory/storage)
        eng (engine/engine {:storage st :resources [ticket]})
        a "laptop~ticket:regrant-t2"
        b "laptop~ticket:regrant-t3"
        row ["ticket" "regrant-local-2"]]
    (ref-wall/mark-ref! eng [row] a {:ref :gone :peer "laptop"})
    (ref-wall/mark-ref! eng [(conj row "blocked_by")] b {:ref :gone :peer "laptop"})
    (is (= 2 (count (gone/entries st))))
    (testing "a write that leaves the row without a ref lets that ref go"
      (gone/after-write eng :ticket :edit {:row {:id "regrant-local-2" :state :open
                                                 :data {:blocked_by [b]}}})
      (is (= [["ticket" "regrant-local-2" b "laptop"]] (gone/entries st)))
      (is (= [b] (map :ref (ref-wall/gone-of :ticket "regrant-local-2" {:blocked_by [a b]})))))
    (testing "a retire of the peer lets each of its refs go"
      (gone/after-write eng :peer :retire {:row {:id "regrant-peer" :state :retired
                                                 :data {:name "laptop"}}})
      (is (= [] (gone/entries st)))
      (is (not (some #{row} (ref-wall/gone-rows)))))))
