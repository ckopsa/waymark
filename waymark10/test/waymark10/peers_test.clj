(ns waymark10.peers-test
  "The peer and its pairing (docs/spec-peering.md § 1.1 to § 1.5, piece
  3): two engines in one JVM, each on its own memory store, each
  reaching the other through `waymark10.client`'s :handler transport
  (`peers/handlers`). They pair in the two steps of R-1.32, each row
  reads connected, and a rotate completes with no person on the other
  engine."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.server.engine :as engine]
            [waymark10.server.history :as history]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.peers :as peers]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.time Instant)))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private scope [{:kind "relay" :actions []}])

(def ^:private counter (atom 0))

(defn- engine-at
  "A fresh engine, reachable from the other at its own url."
  [_label]
  (let [url (str "http://localhost:" (+ 7100 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources []})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- holding!
  "Give `p` a live grant of `scope` on `eng`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- row-of [eng id]
  (peers/peer-row eng id))

(defn- state-of [eng id]
  (some-> (:state (row-of eng id)) name))

(defn- refusal [thunk]
  (try (thunk) nil
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- shown
  "A create's row, with the answer it gave one time beside its data."
  [res]
  (assoc (:row res) :answer (:answer res)))

(defn- body-text [resp]
  (let [b (:body resp)] (if (string? b) b (slurp b))))

(defn- paired-pair
  "The two steps of R-1.32. → {:hosted :laptop :hid :lid :code}."
  []
  (let [{hosted :eng hosted-url :url} (engine-at "hosted")
        {laptop :eng} (engine-at "laptop")
        ;; 1. the hosted engine mounts the laptop, and answers a code
        h (shown (inv/create! hosted :peer {:name "laptop" :mount true :serve false}
                              {:principal colton}))
        code (get-in h [:answer :pairing_code])
        ;; 2. the laptop serves the hosted engine, from the code, and
        ;;    its person approves it
        _ (holding! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url :pairing_code code
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))]
    {:hosted hosted :laptop laptop :hosted-url hosted-url
     :hid (str (:id h)) :lid (str (:id l)) :code code :h h :l l}))

(deftest two-engines-pair-in-two-steps
  (let [{:keys [hosted laptop hid lid code h l]} (paired-pair)]
    (testing "step 1: a peer with serve off is born live, with a key pair and a code (R-1.27, R-1.28)"
      (is (= :live (:state h)))
      (is (string? code))
      (is (= hid (:peer (peers/read-code code))))
      (is (= (get-in h [:data :own_public_key]) (:key (peers/read-code code))))
      (is (some? (get-in h [:data :own_key])) "the private key is in a secret row")
      (is (= "colton" (get-in h [:data :owner]))))
    (testing "step 2: the laptop's create pairs the two sides (R-1.29)"
      (is (= :proposed (:state l)) "its serve part waits for a person")
      (is (= (get-in h [:data :own_public_key]) (get-in l [:data :peer_public_key])))
      (is (= hid (get-in l [:data :remote_id])))
      (is (nil? (get-in l [:data :pairing_code])) "it needs no code of its own")
      (let [h' (row-of hosted hid)]
        (is (= (get-in l [:data :own_public_key]) (get-in h' [:data :peer_public_key])))
        (is (= lid (get-in h' [:data :remote_id])))
        (is (nil? (get-in h' [:data :pairing_code])) "the code is spent")))
    (testing "the person approves their own peer, within their grant (R-10.8)"
      (inv/invoke! laptop :peer lid :approve {} {:principal colton})
      (is (= "live" (state-of laptop lid)))
      (is (some? (get-in (row-of laptop lid) [:data :serve_grant]))))
    (testing "each row reads connected"
      (is (= "connected" (peers/link-of (row-of hosted hid) (Instant/now))))
      (is (= "connected" (peers/link-of (row-of laptop lid) (Instant/now)))))
    (testing "hello answers, signed by the laptop's key (R-2.2)"
      (let [{:keys [status body]} (peers/hello! laptop lid)]
        (is (= 200 status) (pr-str body))
        (is (= "laptop" (:peer body)))
        (is (= 1 (:protocol body)))
        (is (some? (:clock body)))))))

(deftest a-nonce-works-one-time
  (let [{:keys [code hosted-url]} (paired-pair)
        {third :eng} (engine-at "third")
        r (shown (inv/create! third :peer {:name "hosted" :url hosted-url :pairing_code code}
                              {:principal colton}))]
    (is (nil? (get-in r [:data :paired_at])))
    (is (some? (get-in r [:data :refused])))
    (is (string? (get-in r [:answer :pairing_code])) "it answers its own code instead (R-1.30)")
    (is (nil? (get-in (row-of third (:id r)) [:data :pairing_code])) "and does not keep it")))

(deftest an-unreachable-maker-pairs-through-the-door
  (let [{laptop :eng} (engine-at "laptop")
        {hosted :eng hosted-url :url} (engine-at "hosted")
        ;; the laptop makes the code, behind its router: no url reaches it
        l (shown (inv/create! laptop :peer {:name "hosted" :url hosted-url :serve false}
                              {:principal colton}))
        lid (str (:id l))
        h (shown (inv/create! hosted :peer {:name "laptop" :pairing_code (get-in l [:answer :pairing_code])}
                              {:principal colton}))
        hid (str (:id h))]
    (is (string? (get-in h [:data :refused])) "the hosted engine could not reach the laptop")
    (is (string? (get-in h [:answer :pairing_code])) "so it answers its own code")
    (inv/invoke! laptop :peer lid :pair {:pairing_code (get-in h [:answer :pairing_code])}
                 {:principal colton})
    (let [l' (row-of laptop lid) h' (row-of hosted hid)]
      (is (= (get-in h' [:data :own_public_key]) (get-in l' [:data :peer_public_key])))
      (is (= (get-in l' [:data :own_public_key]) (get-in h' [:data :peer_public_key])))
      (is (= hid (get-in l' [:data :remote_id])))
      (is (nil? (get-in h' [:data :pairing_code])) "the hosted engine's code is spent"))
    (is (= 200 (:status (peers/hello! laptop lid))))))

(deftest the-code-is-shown-one-time
  (let [{eng :eng} (engine-at "hosted")
        h (shown (inv/create! eng :peer {:name "laptop" :mount true :serve false}
                              {:principal colton}))
        hid (str (:id h))
        code (get-in h [:answer :pairing_code])]
    (testing "the answer of the create holds the code, and says it is shown one time (R-1.28)"
      (is (= hid (:peer (peers/read-code code))))
      (is (string? (get-in h [:answer :note]))))
    (testing "the row keeps only the nonce's hash and the expiry"
      (let [d (:data (row-of eng hid))]
        (is (not (contains? d :pairing_code)))
        (is (string? (:pairing_nonce_hash d)))
        (is (some? (:pairing_expires_at d)))
        (is (not (str/includes? (pr-str d) code)))))
    (testing "the history and the transition log do not hold it"
      (let [hist (history/row-history eng (get (inv/resources eng) :peer) hid {} nil)
            log (store/with-tx (:storage eng)
                  (fn [tx] (store/transitions (:storage eng) tx {:kind :peer :resource-id (:id h)} {})))]
        (is (not (str/includes? (pr-str hist) code)))
        (is (seq log))
        (is (not (str/includes? (pr-str log) code)))))
    (testing "a get of the row, by its owner and by a second member, does not show it"
      (doseq [who ["colton" "sam"]]
        (let [resp ((engine/handler eng) {:request-method :get :uri (str "/api/peers/" hid)
                                          :headers {"x-waymark-principal" who}})]
          (is (not (str/includes? (body-text resp) code)) who))))))

(deftest a-wrong-nonce-or-an-expired-code-is-refused
  (let [clock (atom (Instant/now))
        url (str "http://localhost:" (+ 7100 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [] :now-fn #(deref clock)})
        _ (swap! peers/handlers assoc url (engine/handler eng))
        h (shown (inv/create! eng :peer {:name "laptop" :mount true :serve false}
                              {:principal colton}))
        hid (str (:id h))
        nonce (:nonce (peers/read-code (get-in h [:answer :pairing_code])))
        kp (peers/new-key-pair)
        post! (fn [n]
                (peers/send! url :post (str "/api/-/peers/" hid "/pair") (.getPrivate kp)
                             (wire/write-json {:nonce n :public_key (peers/raw-public kp)
                                               :peer "p1"})))]
    (testing "a wrong nonce, with the sentence of today"
      (let [resp (post! "not-the-nonce")]
        (is (= 401 (:status resp)))
        (is (str/includes? (str (:body resp)) "The nonce is not the one this peer's pairing code holds."))))
    (testing "the right nonce, after its 15 minutes"
      (swap! clock #(.plusSeconds ^Instant % (* 16 60)))
      (let [resp (post! nonce)]
        (is (= 401 (:status resp)))
        (is (str/includes? (str (:body resp)) "This peer shows no pairing code that is still current"))))
    (is (nil? (get-in (row-of eng hid) [:data :peer_public_key])) "neither paired it")))

(deftest a-rotate-needs-no-person-on-the-other-engine
  (let [{:keys [hosted laptop hid lid]} (paired-pair)
        _ (inv/invoke! laptop :peer lid :approve {} {:principal colton})
        old (get-in (row-of laptop lid) [:data :own_public_key])]
    (inv/invoke! laptop :peer lid :rotate {} {:principal colton :idempotency-key (str "rotate/" lid)})
    (let [l (row-of laptop lid) h (row-of hosted hid)]
      (is (not= old (get-in l [:data :own_public_key])))
      (is (= (get-in l [:data :own_public_key]) (get-in h [:data :peer_public_key])))
      (is (= old (get-in h [:data :previous_peer_key])) "the old key is kept for 24 hours")
      (is (some? (get-in l [:data :previous_key]))))
    (testing "the new key signs"
      (is (= 200 (:status (peers/hello! laptop lid)))))))

(deftest a-bad-signature-answers-401
  (let [{:keys [laptop lid hid hosted-url]} (paired-pair)
        k (.getPrivate (peers/new-key-pair))]
    (is (= 401 (:status (peers/send! hosted-url :get (str "/api/-/peers/" hid "/hello") k nil))))
    (is (= 200 (:status (peers/hello! laptop lid))))))

(deftest a-peer-cannot-propose-a-peer
  (let [{eng :eng} (engine-at "solo")
        p (t/principal {:id "peer:x" :type :agent :display "x"})]
    (is (some? (refusal #(inv/create! eng :peer {:name "other"} {:principal p}))))))

(deftest an-expired-or-bad-code-refuses
  (let [{eng :eng} (engine-at "solo")
        stale (peers/pairing-code {:peer "p1" :key (peers/raw-public (peers/new-key-pair))
                                   :nonce "n" :expires "2020-01-01T00:00:00Z"})]
    (is (some? (refusal #(inv/create! eng :peer {:name "old" :pairing_code stale}
                                     {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "junk" :pairing_code "not a code"}
                                     {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "Not Plain"} {:principal colton}))))
    (is (some? (refusal #(inv/create! eng :peer {:name "plain" :url "http://example.com"}
                                     {:principal colton}))))))

;; ── the peer rules (R-10.7) and a manager's doors (R-1.17f) ──────────

(defn- member! [eng id data]
  (inv/create! eng :member (merge {:display id :actor_type "human"} data)
               {:principal members/registrar :id id}))

(defn- solo
  "An engine of one, `opts` beside its storage, with Colton's member
  row, whose handle is `colton`."
  ([] (solo {}))
  ([opts]
   (let [eng (engine/engine (merge {:storage (memory/storage) :resources []} opts))]
     (member! eng "colton" {:handle "colton"})
     eng)))

(defn- peer! [eng p nm]
  (:row (inv/create! eng :peer {:name nm :mount true :serve false} {:principal p})))

(defn- refused-by [r]
  (some-> (:guard r) name))

(deftest a-member-at-the-limit-is-refused
  (let [eng (solo {:peering {:per-member 2}})
        one (str (:id (peer! eng colton "one")))]
    (peer! eng colton "two")
    (testing "a member's third peer is refused under `:per-member 2`"
      (is (= "peer-limit-for-the-member"
             (refused-by (refusal #(peer! eng colton "three"))))))
    (testing "another member's peers are counted apart"
      (is (some? (peer! eng sam "four"))))
    (testing "a retired peer does not count"
      (inv/invoke! eng :peer one :retire {} {:principal colton})
      (is (= "retired" (state-of eng one)))
      (is (some? (peer! eng colton "three"))))))

(deftest a-configured-limit-reaches-the-guard
  (testing "the operator's settings are read into :peering"
    (is (= {:per-member 1 :engine-limit 3}
           (engine/peering {} {"WAYMARK10_PEERING_PER_MEMBER" "1"
                               "WAYMARK10_PEERING_ENGINE_LIMIT" " 3 "})))
    (is (nil? (engine/peering {} {})))
    (is (= {:per-member 4 :engine-limit 3}
           (engine/peering {:peering {:per-member 4}}
                           {"WAYMARK10_PEERING_PER_MEMBER" "1"
                            "WAYMARK10_PEERING_ENGINE_LIMIT" "3"}))
        "the :peering option wins over the setting")
    (is (thrown? clojure.lang.ExceptionInfo
                 (engine/peering {} {"WAYMARK10_PEERING_PER_MEMBER" "many"}))))
  (testing "a configured `peering.per_member` of 1 refuses a member's second peer"
    (let [eng (solo {:peering (engine/peering {} {"WAYMARK10_PEERING_PER_MEMBER" "1"})})]
      (peer! eng colton "one")
      (is (= "peer-limit-for-the-member"
             (refused-by (refusal #(peer! eng colton "two"))))))))

(deftest a-name-in-use-is-refused-with-a-free-one
  (let [eng (solo)]
    (peer! eng colton "laptop")
    (let [r (refusal #(peer! eng colton "laptop"))]
      (is (= "peer-name-is-free" (refused-by r)))
      (is (re-find #"colton_laptop" (pr-str r)) "it offers {handle}_{name}"))))

(defn- managed
  "An engine whose factory domain Olive owns, where Mara holds
  `manager` and Colton holds no role, with Colton's live peer `laptop`."
  []
  (let [eng (solo)
        as #(t/principal {:id % :display %})
        id (str (:id (peer! eng colton "laptop")))]
    (roles/ensure-factory-roles! eng)
    (member! eng "olive" {})
    (member! eng "mara" {:roles ["manager"]})
    (let [d (:row (inv/create! eng :domain {:name "factory"
                                            :charter "The engine's own work."
                                            :budget_usd_per_week 40M}
                               {:principal (as "olive")}))]
      (inv/invoke! eng :domain (str (:id d)) :restate {:owner "olive"}
                   {:principal (as "olive")
                    :if-match (inv/etag :domain (str (:id d)) (:version d))}))
    {:eng eng :id id}))

(deftest a-managers-pause-is-a-managers
  (let [{:keys [eng id]} (managed)
        mara (t/principal {:id "mara" :display "Mara"})
        pause! #(inv/invoke! eng :peer id :pause {} {:principal %})
        resume! #(inv/invoke! eng :peer id :resume {} {:principal %})]
    (testing "a manager who is not the owner pauses, and the pause is theirs"
      (pause! mara)
      (is (= "paused" (state-of eng id)))
      (is (= "mara" (some-> (get-in (row-of eng id) [:data :paused_by]) str))))
    (testing "the owner cannot resume a manager's pause"
      (is (= "a-managers-pause-is-a-managers" (refused-by (refusal #(resume! colton)))))
      (is (= "paused" (state-of eng id))))
    (testing "a manager can"
      (resume! mara)
      (is (= "live" (state-of eng id))))
    (testing "an owner's pause is resumed by the owner"
      (pause! colton)
      (is (= "paused" (state-of eng id)))
      (resume! colton)
      (is (= "live" (state-of eng id))))
    (testing "a manager cannot restate"
      (let [row (row-of eng id)]
        (is (= "only-the-owner-restates"
               (refused-by (refusal #(inv/invoke! eng :peer id :restate {:serve false}
                                                  {:principal mara
                                                   :if-match (inv/etag :peer id (:version row))})))))))))

(defn- guard-names [rdef]
  (into #{} (map (comp name :name))
        (concat (:create-guards rdef) (mapcat :guards (vals (:actions rdef))))))

(deftest an-integration-carries-none-of-the-managers-guards
  ;; R-1.23: the three guards are the peer's, through `:manager-doors`
  (let [rdefs (inv/resources (solo))
        three #{"the-owner-or-a-manager" "a-managers-pause-is-a-managers" "only-the-owner-restates"}]
    (is (= three (into #{} (filter three) (guard-names (:peer rdefs)))) "the peer carries all three")
    (is (some? (:integration rdefs)))
    (is (empty? (filter three (guard-names (:integration rdefs)))))))
