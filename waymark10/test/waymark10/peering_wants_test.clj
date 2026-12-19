(ns waymark10.peering-wants-test
  "The ask of a mounting engine (docs/spec-peering.md R-1.18b to
  R-1.18h): two engines in one JVM, paired by address. The owner on the
  hosted engine (A) writes `wants`; the laptop (B) holds a wider ask for
  its person's tap, and applies a narrower one at once."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peer-surface :as surface]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.test.db]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(defn- kind [k plural]
  (r/resource
   {:kind k
    :plural plural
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
             :display {:label "Close" :order 1 :description "Close this one"}}}}))

(def ^:private ticket (kind :ticket "tickets"))

(def ^:private note (kind :note "notes"))

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 8760 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket note]
                            :peering {:public-url url}})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant!
  "A live grant of `scope` on `eng` for `p`: the owner's bound (R-10.8)."
  [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})))

(defn- row-of [eng id] (peers/peer-row eng (str id)))

(defn- data-of [eng id] (:data (row-of eng id)))

(defn- state-of [eng id] (some-> (:state (row-of eng id)) name))

(defn- holds [eng]
  (let [st (:storage eng)]
    (vec (store/with-tx st #(store/query-rows st % :held_call {} {:limit 50})))))

(defn- held-asks [eng]
  (filterv #(= "held" (some-> (:state %) name)) (holds eng)))

(defn- restate! [eng id inp]
  (inv/invoke! eng :peer (str id) :restate inp {:principal colton}))

(def ^:private mayor
  (assoc (t/principal {:id "seat:mayor" :type :agent :display "mayor (seat)"})
         :acts-for "colton"))

(defn- want! [eng id wants p]
  (inv/invoke! eng :peer (str id) :want {:wants wants} {:principal p}))

(defn- live! [eng id]
  (when (= "proposed" (state-of eng id))
    (inv/invoke! eng :peer (str id) :approve {} {:principal colton})))

(defn- kinds-of
  "The kinds of the other engine that hosted's row `hid` lists."
  [eng hid]
  (some-> (:surface (data-of eng hid)) str not-empty wire/read-json :discovery :kinds set))

(defn- served-kinds
  "The kinds the laptop's row `lid` publishes now."
  [eng lid]
  (set (get-in (remote/publication eng (row-of eng lid)) [:discovery :kinds])))

(defn- pair!
  "Hosted (A) mounts the laptop; the laptop (B) is `more` (serve off and
  no scope unless it says). → {:hosted :laptop :hid :lid}."
  [more]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        hid (str (:id (:row (inv/create! hosted :peer {:name "laptop" :url laptop-url :mount true :serve false}
                                         {:principal colton}))))
        _ (grant! laptop colton [{:kind "ticket" :actions ["close"]} {:kind "note" :actions ["close"]}])
        lid (str (:id (:row (inv/create! laptop :peer (merge {:name "hosted" :url hosted-url
                                                             :mount false :serve false}
                                                            more)
                                         {:principal colton}))))]
    (is (= 200 (:status (address/greet! laptop lid))))
    (is (some? (:peer_public_key (data-of hosted hid))) "paired")
    {:hosted hosted :laptop laptop :hid hid :lid lid}))

(defn- through
  "A GET of the mount `path` on hosted `eng`, as Colton wearing `gid`."
  [eng gid path]
  (deref (future ((engine/handler eng) {:request-method :get
                                       :uri (str "/api/-/via/laptop/" path)
                                       :headers {"x-waymark-principal" (:id colton)
                                                 "x-waymark-grant" gid
                                                 "accept" "application/json"}}))
         10000 nil))

(deftest an-ask-is-held-for-the-owner-and-one-allow-gives-it
  (let [{:keys [hosted laptop hid lid]} (pair! {})
        gid (atom nil)]
    (testing "the owner on A writes wants; it reads sent"
      (restate! hosted hid {:wants [{:kind "ticket" :actions []} {:kind "note" :actions []}]})
      (is (= "sent" (:wants_state (data-of hosted hid)))))
    (testing "B, serve off, holds ONE call for its owner and serves nothing"
      (is (= 200 (:status (asks/send-wants! hosted hid))))
      (is (= "waiting" (:wants_state (data-of hosted hid))))
      (let [d (data-of laptop lid)]
        (is (not (true? (:serve d))))
        (is (nil? (:serve_grant d)))
        (is (= #{"ticket" "note"} (set (map :kind (:asked_scope d)))))
        (is (some? (:ask_hold d))))
      (let [[h :as hs] (held-asks laptop)]
        (is (= 1 (count hs)))
        (is (= "peer.restate" (get-in h [:data :tool])))
        (is (str/includes? (str (get-in h [:data :shown])) "Now it may: nothing"))))
    (testing "the same ask again makes no second held call"
      (asks/send-wants! hosted hid)
      (is (= 1 (count (holds laptop)))))
    (testing "one Allow: B serves it with no second approve, and A's discovery lists it"
      (let [out (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :allow {}
                             {:principal colton})]
        (held/forward! laptop (:row out)))
      (is (= "live" (state-of laptop lid)))
      (is (true? (:serve (data-of laptop lid))))
      (is (some? (:serve_grant (data-of laptop lid))))
      (is (= "colton" (:approved_by (data-of laptop lid))))
      (remote/publish! laptop lid)
      ;; the engine's own kinds every principal reads are listed too
      (is (every? (kinds-of hosted hid) ["ticket" "note"]))
      (let [g (:row (inv/create! hosted :grant {:audience (:id colton)
                                                :scope [{:kind "laptop~ticket" :actions []}
                                                        {:kind "laptop~note" :actions []}]}
                                 {:principal sam}))]
        (inv/invoke! hosted :grant (str (:id g)) :accept {} {:principal colton})
        (reset! gid (str (:id g))))
      (is (= 200 (:status (through hosted @gid "notes"))) "while given, A's router answers the kind")
      (asks/send-wants! hosted hid)
      (is (= "given" (:wants_state (data-of hosted hid)))))
    (testing "a narrower ask applies with no tap, and the kind given back leaves"
      (let [grant-before (:serve_grant (data-of laptop lid))]
        (restate! hosted hid {:wants [{:kind "ticket" :actions []}]})
        (asks/send-wants! hosted hid)
        (is (= "given" (:wants_state (data-of hosted hid))))
        (is (= ["ticket"] (mapv :kind (:serve_scope (data-of laptop lid)))))
        (is (not= grant-before (:serve_grant (data-of laptop lid))) "the serve grant is narrowed")
        (is (empty? (held-asks laptop)) "no held call")
        (is (contains? (served-kinds laptop lid) "ticket"))
        (is (not (contains? (served-kinds laptop lid) "note")))))
    (testing "B publishes only what the serve grant names, and A takes the narrower surface at once"
      (is (= #{"ticket"} (served-kinds laptop lid)))
      (is (= "mirrored" (get-in (remote/publish! laptop lid) [:body :outcome])))
      (is (contains? (kinds-of hosted hid) "ticket"))
      (is (not (contains? (kinds-of hosted hid) "note")) "the kind given back leaves A's discovery"))
    (testing "on B, peer:<id> reads no kind its serve grant does not name; a local principal still reads its own"
      (let [vis (grants/visibility laptop (str (:serve_grant (data-of laptop lid)))
                                   (t/principal {:id (str peers/principal-prefix lid) :type :agent}))]
        (is ((:kind? vis) "ticket"))
        (is (not ((:kind? vis) "note")))
        (is (not ((:kind? vis) "held_call")) "an own-surface kind is not a peer's own"))
      (is ((:kind? (grants/visibility laptop nil colton)) "held_call")))
    (testing "a query of the kind given back, through A's router, answers not-found end to end"
      (let [notes (through hosted @gid "notes")]
        (is (= 404 (:status notes)) (pr-str notes)))
      (is (= 200 (:status (through hosted @gid "tickets"))) "the kind still given answers"))))

(deftest allowing-a-wider-ask-keeps-a-live-peer-live
  ;; ticket 87eff1a9: the Allow of a held peer.restate on a row that
  ;; serves is its owner's approve, so the row stays live and its poll
  ;; and its publication go on (R-1.18d)
  (let [{:keys [hosted laptop hid lid]} (pair! {:serve true :serve_scope [{:kind "ticket" :actions []}]})
        grant (:serve_grant (data-of laptop lid))]
    (is (= "live" (state-of laptop lid)))
    (restate! hosted hid {:wants [{:kind "ticket" :actions []} {:kind "note" :actions []}]})
    (asks/send-wants! hosted hid)
    (is (= 1 (count (held-asks laptop))))
    (let [out (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :allow {}
                           {:principal colton})]
      (held/forward! laptop (:row out)))
    (let [d (data-of laptop lid)]
      (is (= "live" (state-of laptop lid)) (pr-str (select-keys d [:widened_by :serve_scope :asked_scope])))
      (is (nil? (:widened_by d)))
      (is (= "colton" (:approved_by d)))
      (is (some? (:serve_grant d)))
      (is (not= grant (:serve_grant d)) "the serve grant is widened"))
    (is (= #{"ticket" "note"} (served-kinds laptop lid)))
    (asks/send-wants! hosted hid)
    (is (= "given" (:wants_state (data-of hosted hid))))))

(deftest allowing-an-ask-beyond-the-owner-keeps-a-live-peer-live
  ;; ticket 87eff1a9: the owner holds ticket close only, so the Allow
  ;; cannot give reopen; the row keeps what it served and stays live
  (let [{:keys [hosted laptop hid lid]} (pair! {:serve true :serve_scope [{:kind "ticket" :actions []}]})
        grant (:serve_grant (data-of laptop lid))]
    (restate! hosted hid {:wants [{:kind "ticket" :actions ["reopen"]}]})
    (asks/send-wants! hosted hid)
    (is (= 1 (count (held-asks laptop))))
    (let [out (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :allow {}
                           {:principal colton})]
      (held/forward! laptop (:row out)))
    (let [d (data-of laptop lid)]
      (is (= "live" (state-of laptop lid)))
      (is (= grant (:serve_grant d)) "it wears the grant it had")
      (is (= [{:kind "ticket" :actions []}] (mapv #(update % :actions vec) (:serve_scope d))))
      (is (nil? (:widened_by d))))
    (is (= #{"ticket"} (served-kinds laptop lid)))
    (asks/send-wants! hosted hid)
    (is (= "waiting" (:wants_state (data-of hosted hid))))))

(deftest a-peer-serving-an-empty-scope-publishes-no-kinds
  (let [{:keys [laptop lid]} (pair! {:serve true :serve_scope []})]
    (is (empty? (served-kinds laptop lid)))))

(deftest a-scope-the-owner-widens-reaches-the-other-engine-after-the-minute
  ;; The pairing publishes B's first surface at once (R-1.30c), so a
  ;; wider one sent the same minute is A's 429 (R-4.13): it is not lost,
  ;; B's tick sends it again, and A then lists the kind it was given.
  (let [{:keys [hosted laptop hid lid]} (pair! {:serve true :serve_scope [{:kind "ticket" :actions []}]})]
    (testing "the pairing's own publication lands first"
      (is (loop [n 0]
            (cond (contains? (kinds-of hosted hid) "ticket") true
                  (< n 40) (do (Thread/sleep 125) (recur (inc n)))
                  :else false)))
      (is (not (contains? (kinds-of hosted hid) "note"))))
    (testing "B's owner widens serve_scope; B now publishes the note kind"
      (restate! laptop lid {:serve_scope [{:kind "ticket" :actions []} {:kind "note" :actions []}]})
      (when (= "proposed" (state-of laptop lid))
        (inv/invoke! laptop :peer lid :approve {} {:principal colton}))
      (is (= "live" (state-of laptop lid)))
      (is (contains? (served-kinds laptop lid) "note")))
    (testing "within the minute A answers 429 and keeps the surface it holds"
      (is (= 429 (:status (remote/publish! laptop lid))))
      (is (not (contains? (kinds-of hosted hid) "note"))))
    (testing "after the minute the same publication is taken, and A lists note"
      (swap! @#'surface/taken dissoc hid)
      (is (= "mirrored" (get-in (remote/publish! laptop lid) [:body :outcome])))
      (is (every? (kinds-of hosted hid) ["ticket" "note"])))))

(deftest a-wider-ask-waits-and-a-refuse-leaves-the-scope
  (let [{:keys [hosted laptop hid lid]} (pair! {:serve true :serve_scope [{:kind "ticket" :actions []}]})
        grant (:serve_grant (data-of laptop lid))]
    (is (some? grant) "B serves tickets to read")
    (testing "a wider ask on a live row: B serves the old scope until the tap"
      (restate! hosted hid {:wants [{:kind "ticket" :actions ["close"]}]})
      (asks/send-wants! hosted hid)
      (is (= "waiting" (:wants_state (data-of hosted hid))))
      (is (= grant (:serve_grant (data-of laptop lid))))
      (is (= 1 (count (held-asks laptop))))
      (is (str/includes? (str (get-in (first (held-asks laptop)) [:data :shown])) "Now it may: ticket")))
    (testing "Refuse leaves it; the same ask again makes no second held call"
      (inv/invoke! laptop :held_call (str (:ask_hold (data-of laptop lid))) :refuse
                   {:reason "Not now."} {:principal colton})
      (asks/send-wants! hosted hid)
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (= grant (:serve_grant (data-of laptop lid))))
      (is (= [{:kind "ticket" :actions []}]
             (mapv #(update % :actions vec) (:serve_scope (data-of laptop lid)))))
      (is (= 1 (count (holds laptop)))))
    (testing "the owner's want of the same wider list again makes no new held call (R-1.18e)"
      (want! hosted hid [{:kind "ticket" :actions ["close"]}] colton)
      (asks/send-wants! hosted hid)
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (= grant (:serve_grant (data-of laptop lid))))
      (is (= 1 (count (holds laptop)))))
    (testing "an ask for approval_request create is not held; A's refused holds B's sentence"
      (restate! hosted hid {:wants [{:kind "approval_request" :actions ["create"]}]})
      (asks/send-wants! hosted hid)
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (str/includes? (str (:refused (data-of hosted hid))) "approval_request create"))
      (is (= 1 (count (holds laptop)))))
    (testing "a `*` entry with actions is not held"
      (restate! hosted hid {:wants [{:kind "*" :actions ["close"]}]})
      (asks/send-wants! hosted hid)
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (str/includes? (str (:refused (data-of hosted hid))) "`*` entry"))
      (is (= 1 (count (holds laptop)))))))

(defn- asked-again-narrows
  "A wants tickets and B gives them; B's person serves notes too; `p`
  wants tickets again, and B narrows with no tap (R-1.18c, R-1.18d)."
  [p]
  (let [tickets [{:kind "ticket" :actions []}]
        {:keys [hosted laptop hid lid]} (pair! {:serve true :serve_scope tickets})]
    (live! laptop lid)
    (testing "A wants tickets; B gives them"
      (want! hosted hid tickets colton)
      (asks/send-wants! hosted hid)
      (is (= "given" (:wants_state (data-of hosted hid)))))
    (testing "B's person serves notes too, by their own restate"
      (restate! laptop lid {:serve true :serve_scope [{:kind "ticket" :actions []} {:kind "note" :actions []}]})
      (live! laptop lid)
      (is (= #{"ticket" "note"} (set (map :kind (:serve_scope (data-of laptop lid))))))
      (is (= "live" (state-of laptop lid)))
      (is (contains? (served-kinds laptop lid) "note") "B publishes notes to A"))
    (testing "A asks again for exactly what it wants; B narrows with no tap"
      (let [held-before (count (held-asks laptop))]
        (want! hosted hid tickets p)
        (is (empty? (held-asks hosted)) "no held call on A")
        (is (= "sent" (:wants_state (data-of hosted hid))))
        (asks/send-wants! hosted hid)
        (is (= "given" (:wants_state (data-of hosted hid))))
        (is (= ["ticket"] (mapv :kind (:serve_scope (data-of laptop lid)))))
        (is (= held-before (count (held-asks laptop))) "no tap on B")
        (is (not (contains? (served-kinds laptop lid) "note")) "B publishes no notes to A")
        (remote/publish! laptop lid)
        (is (not (contains? (kinds-of hosted hid) "note")) "notes leave A's discovery")))))

(deftest the-owner-asks-again-and-b-narrows
  (asked-again-narrows colton))

(deftest an-agent-for-the-owner-asks-again-and-b-narrows
  (asked-again-narrows mayor))

(deftest wants-needs-mount
  (let [{laptop :eng} (engine-at)]
    (is (thrown? Exception
                 (inv/create! laptop :peer {:name "other" :mount false :serve false
                                            :wants [{:kind "ticket" :actions []}]}
                              {:principal colton})))))

(deftest the-long-poll-carries-the-ask
  (let [{:keys [hosted laptop hid lid]} (pair! {})]
    (restate! hosted hid {:url nil :wants [{:kind "ticket" :actions []}]})
    (is (nil? (:url (data-of hosted hid))) "A does not dial; B polls it")
    (is (nil? (asks/send-wants! hosted hid)) "no PUT without a url")
    (testing "the answer to B's poll carries the ask, and B holds it"
      (remote/poll-once! laptop lid 0)
      (is (= 1 (count (held-asks laptop))))
      (is (= ["ticket"] (mapv :kind (:asked_scope (data-of laptop lid))))))
    (testing "B's next poll tells A where it is"
      (remote/poll-once! laptop lid 0)
      (is (= "waiting" (:wants_state (data-of hosted hid))))
      (is (= 1 (count (holds laptop))) "the same ask makes no second held call"))))

(deftest an-empty-poll-is-answered-and-heard
  (let [{:keys [hosted laptop hid lid]} (pair! {})]
    (restate! hosted hid {:url nil :wants [{:kind "ticket" :actions []}]})
    (testing "the poll waits longer for its answer than the wait it asks for"
      (is (< (* 1000 remote/poll-seconds) (remote/poll-send-ms remote/poll-seconds)))
      (let [limit (atom nil)
            send peers/send!
            resp (with-redefs [peers/send! (fn [& args] (reset! limit peers/*send-ms*) (apply send args))]
                   (remote/poll-once! laptop lid 0))]
        (is (= (remote/poll-send-ms 0) @limit))
        (testing "an empty poll is answered 200, and B takes its ask"
          (is (= 200 (:status resp)))
          (is (= 0 (:calls resp)))
          (is (= 1 (count (held-asks laptop)))))))
    (testing "an answered poll clears the sentence of a failed one"
      (peers/refused! laptop lid (str peers/dial-refused-stem "request timed out)."))
      (is (= 200 (:status (remote/poll-once! laptop lid 0))))
      (is (nil? (:refused (data-of laptop lid)))))
    (testing "dial! polls again with no hello and no back-off"
      (let [hellos (atom 0) polls (atom 0)
            hello peers/hello! poll remote/poll-once!
            t0 (System/nanoTime)]
        (with-redefs [peers/hello! (fn [& a] (swap! hellos inc) (apply hello a))
                      remote/poll-once! (fn [& a] (swap! polls inc) (apply poll a))]
          (is (= :stopped (remote/dial! laptop lid #(>= @polls 3) 0))))
        (is (= 1 @hellos))
        (is (= 3 @polls))
        (is (< (- (System/nanoTime) t0) 4000000000) "no back-off")
        (is (nil? (:refused (data-of laptop lid))) "B writes no refused")))))

(deftest a-refusal-the-poll-tells-survives-a-failed-poll
  (let [{:keys [hosted laptop hid lid]} (pair! {})]
    (restate! hosted hid {:url nil :wants [{:kind "approval_request" :actions ["create"]}]})
    (testing "B takes the ask and refuses it"
      (remote/poll-once! laptop lid 0)
      (is (not= "refused" (:wants_state (data-of hosted hid)))))
    (testing "a poll that fails keeps the answer for the next one"
      (with-redefs [peers/send! (fn [& _] {:status 0 :why "dropped"})]
        (remote/poll-once! laptop lid 0))
      (is (some? (asks/poll-query! lid))))
    (testing "the next poll that is answered tells A the refusal, sentence whole"
      (remote/poll-once! laptop lid 0)
      (is (= "refused" (:wants_state (data-of hosted hid))))
      (is (str/includes? (str (:refused (data-of hosted hid))) "approval_request create")))))

(deftest a-refusal-holding-plus-and-percent-is-decoded-once
  (let [{:keys [hosted laptop hid lid]} (pair! {})
        sentence "Not a + b, nor 100% of it; %zz stays."]
    (restate! hosted hid {:url nil :wants [{:kind "ticket" :actions []}]})
    (with-redefs [asks/take-ask! (fn [_ _ msg _]
                                   {:wants_hash (:hash msg) :wants_state "refused"
                                    :refused sentence})]
      (remote/poll-once! laptop lid 0))
    (remote/poll-once! laptop lid 0)
    (is (= "refused" (:wants_state (data-of hosted hid))))
    (is (= sentence (:refused (data-of hosted hid))))))
