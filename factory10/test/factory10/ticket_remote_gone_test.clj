(ns factory10.ticket-remote-gone-test
  "A factory ticket whose remote blocker goes out of the grant
  (docs/spec-peering.md R-14.19, piece 9b; ticket 9777da40), end to end.
  Two engines in one JVM serve factory10's `ticket`, paired as
  factory10.ticket-remote-release-test pairs them, and a hosted ticket
  Colton filed is blocked by `laptop~ticket:<id>`. When the laptop's
  serve scope loses `ticket`, the regrant mark reads the ref again: it
  reads gone, the ticket stays blocked, its envelope says \"gone from
  laptop\" and Colton's held carries the cue while Sam's does not. The
  scope given back lets the cue go; a revoked serve grant brings it back
  after the next exchange; a paused peer reads unknown and makes none.
  In direct mode and in poll mode."
  (:require [clojure.test :refer [deftest is testing]]
            [factory10.resources.ticket :refer [ticket]]
            [waymark10.resource :as r]
            [waymark10.server.engine :as engine]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.refs :as refs]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peers :as peers]
            [waymark10.server.store :as store]
            [waymark10.server.store.memory :as memory]
            [waymark10.server.watches :as watches]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(def ^:private colton (t/principal {:id "colton" :display "Colton"}))

(def ^:private sam (t/principal {:id "sam" :display "Sam"}))

(def ^:private note
  "A second kind, so the serve scope can lose `ticket` and keep a grant."
  (r/resource
   {:kind :note
    :plural "notes"
    :states [:open :closed]
    :initial :open
    :terminal #{:closed}
    :summary "{data.title} · {state}"
    :schema [:map [:title [:string {:min 1 :max 60}]]]
    :actions
    {:close {:from #{:open} :to :closed
             :safety {:idempotent true :reversible false :confirm false
                      :one-way "Closing is acknowledged."}
             :display {:label "Close" :order 1 :description "Close this note"}}}}))

(def ^:private ticket-entry {:kind "ticket" :actions ["groom" "complete"]})

(def ^:private note-entry {:kind "note" :actions ["close"]})

(def ^:private scope [ticket-entry note-entry])

(def ^:private counter (atom 0))

(defn- engine-at []
  (let [url (str "http://localhost:" (+ 9200 (swap! counter inc)))
        eng (engine/engine {:storage (memory/storage) :resources [ticket note]})]
    (swap! peers/handlers assoc url (engine/handler eng))
    {:eng eng :url url}))

(defn- grant! [eng p scope]
  (let [g (:row (inv/create! eng :grant {:audience (:id p) :scope scope} {:principal sam}))]
    (inv/invoke! eng :grant (str (:id g)) :accept {} {:principal p})
    (str (:id g))))

(defn- member! [eng id]
  (inv/create! eng :member {:display id :actor_type "human"}
               {:principal members/registrar :id id}))

(defn- new-ticket!
  "A draft Colton wrote on `eng`. → its id."
  [eng title]
  (str (:id (:row (inv/create! eng :ticket {:title title :type "task" :priority 2
                                            :repo "ckopsa/waymark"}
                               {:principal colton})))))

(defn- paired
  "The hosted engine, where Colton and Sam are members, with peer
  `laptop`, which Colton owns and to which the laptop serves and
  publishes `ticket` and `note`; direct when `direct?`. `tid` is the
  laptop ticket that blocks."
  [direct?]
  (let [{hosted :eng hosted-url :url} (engine-at)
        {laptop :eng laptop-url :url} (engine-at)
        h (#(assoc (:row %) :answer (:answer %)) (inv/create! hosted :peer (cond-> {:name "laptop" :mount true :serve false}
                                            direct? (assoc :url laptop-url))
                             {:principal colton}))
        _ (grant! laptop colton scope)
        l (:row (inv/create! laptop :peer {:name "hosted" :url hosted-url
                                           :pairing_code (get-in h [:answer :pairing_code])
                                           :mount false :serve true :serve_scope scope}
                             {:principal colton}))
        lid (str (:id l))
        tid (new-ticket! laptop "Fix the gate")]
    (inv/invoke! laptop :peer lid :approve {} {:principal colton})
    (remote/publish! laptop lid)
    (member! hosted "colton")
    (member! hosted "sam")
    {:hosted hosted :laptop laptop :direct? direct?
     :hid (str (:id h)) :lid lid :tid tid
     :ref (str "laptop~ticket:" tid)}))

(defn- answered
  "What `f` answers on the hosted engine. In poll mode each read of the
  laptop waits on the laptop's long poll, so while `f` has not answered
  the laptop polls again."
  [{:keys [laptop lid direct?]} f]
  (let [answer (future (try {:ok (f)} (catch Throwable e {:thrown e})))
        out (loop [n 0]
              (or (deref answer 200 nil)
                  (if (< n 50)
                    (do (when-not direct? (remote/poll-once! laptop lid 1))
                        (recur (inc n)))
                    {:thrown (ex-info "no answer in 10 s" {})})))]
    (if-some [e (:thrown out)] (throw e) (:ok out))))

(defn- eventually
  "`f`'s answer once it is truthy, for at most 10 s; in poll mode the
  laptop polls meanwhile, for a re-read the link's report runs on its
  own thread."
  [{:keys [laptop lid direct?]} f]
  (loop [n 0]
    (or (f)
        (when (< n 50)
          (if direct? (Thread/sleep 200) (remote/poll-once! laptop lid 1))
          (recur (inc n))))))

(defn- row-of [eng id]
  (let [st (:storage eng)]
    (store/with-tx st #(store/load-row st % :ticket (str id) {}))))

(defn- state-of [eng id]
  (some-> (:state (row-of eng id)) name))

(defn- move!
  "Colton takes one door on one ticket of `eng`, naming its version."
  [eng id action inp & [opts]]
  (let [r (row-of eng id)]
    (inv/invoke! eng :ticket (str id) action inp
                 (merge {:principal colton :if-match (inv/etag :ticket (:id r) (:version r))}
                        opts))))

(defn- away [& _] {:status 503 :headers {} :body ""})

(def ^:private away-warnings
  "What `block` warns while the remote blocker cannot be read."
  #{:names-a-row-that-stands :the-blockers-are-open-and-not-itself})

(defn- block!
  "Block hosted ticket `id` by the remote ref, as Colton; in poll mode
  taken as the peer away, as factory10.ticket-remote-release-test does."
  [{:keys [hosted ref direct?] :as m} id]
  (let [block #(move! hosted id :block {:blocked_by [ref]})]
    (if direct?
      (answered m block)
      (with-redefs [peer-calls/forward! away]
        (move! hosted id :block {:blocked_by [ref]} {:acknowledged away-warnings})))))

(defn- pull!
  "One round of frames: the hosted engine's long poll in direct mode, the
  laptop's post in poll mode."
  [{:keys [hosted laptop hid lid direct?] :as m}]
  (if direct?
    (remote/pull-once! hosted hid 0)
    (answered m #(remote/push-once! laptop lid true))))

(defn- start!
  "The listen set sent, the cursor set and the serve scope noted, as the
  first rounds leave them."
  [{:keys [hosted hid direct?] :as m}]
  (when direct? (remote/send-listen! hosted hid))
  (pull! m)
  (pull! m))

(defn- restate!
  "Colton restates the laptop's serve scope, approves it when it went
  wider, and the laptop publishes its surface again."
  [{:keys [laptop lid]} serve-scope]
  (inv/invoke! laptop :peer lid :restate {:serve_scope serve-scope} {:principal colton})
  (when (= "proposed" (some-> (:state (peers/peer-row laptop lid)) name))
    (inv/invoke! laptop :peer lid :approve {} {:principal colton}))
  (remote/publish! laptop lid))

(defn- read-ref [{:keys [hosted ref] :as m}]
  (:ref (answered m #(refs/ref-state hosted nil ref))))

(defn- gone-cues
  "The rows of `p`'s held that carry the cue of a ref gone from a peer."
  [hosted p]
  (filterv #(= "refs-gone" (get-in % [:watch :id]))
           (:rows (watches/held-read hosted nil p))))

(defn- cued? [hosted p id]
  (boolean (some #(= id (:id %)) (gone-cues hosted p))))

(defn- envelope
  "Hosted ticket `id`'s envelope, read by Colton through the router."
  [{:keys [hosted] :as m} id]
  (answered m #(some-> ((engine/handler hosted)
                        {:request-method :get :uri (str "/api/tickets/" id)
                         :headers {"x-waymark-principal" "colton"}})
                       :body str wire/read-json)))

(defn- gone-and-back [direct?]
  (let [{:keys [hosted laptop lid ref] :as m} (paired direct?)
        waiter (new-ticket! hosted "Ship the gate")]
    (is (= "colton" (get-in (row-of hosted waiter) [:data :filed_by])))
    (move! hosted waiter :groom nil)
    (block! m waiter)
    (start! m)
    (is (= :known (read-ref m)))
    (is (not (cued? hosted colton waiter)))
    (testing "the serve scope loses `ticket`"
      (restate! m [note-entry])
      (pull! m)
      (is (= :gone (read-ref m)) "the ref reads gone")
      (is (= "blocked" (state-of hosted waiter)) "the row stays blocked")
      (is (= [ref] (get-in (row-of hosted waiter) [:data :blocked_by])))
      (is (= [{:ref ref :peer "laptop" :text "gone from laptop"}]
             (:gone (envelope m waiter)))
          "the envelope shows it gone from laptop")
      (is (cued? hosted colton waiter) "the filer's held has the cue")
      (is (re-find #"gone from laptop"
                   (str (:note (first (gone-cues hosted colton))))))
      (is (not (cued? hosted sam waiter)) "another member's does not"))
    (testing "the scope gets `ticket` back"
      (restate! m scope)
      (pull! m)
      (is (= :known (read-ref m)))
      (is (not (cued? hosted colton waiter)) "the cue goes")
      (is (nil? (:gone (envelope m waiter)))))
    (testing "the serve grant is revoked"
      (inv/invoke! laptop :grant (str (get-in (peers/peer-row laptop lid) [:data :serve_grant]))
                   :revoke {} {:principal grants/approvals-actor})
      (is (= :gone (read-ref m)) "the next exchange is refused")
      (is (eventually m #(cued? hosted colton waiter)) "after it the cue is there")
      (is (= "blocked" (state-of hosted waiter))))))

(deftest a-remote-blocker-gone-from-the-grant-is-cued-and-lets-go-in-direct-mode
  (gone-and-back true))

(deftest a-remote-blocker-gone-from-the-grant-is-cued-and-lets-go-in-poll-mode
  (gone-and-back false))

(defn- paused-reads-unknown [direct?]
  (let [{:keys [hosted laptop lid] :as m} (paired direct?)
        waiter (new-ticket! hosted "Ship the gate")]
    (move! hosted waiter :groom nil)
    (block! m waiter)
    (start! m)
    (inv/invoke! laptop :peer lid :pause {} {:principal colton})
    (is (= :unknown (read-ref m)) "the ref reads unknown")
    (pull! m)
    (is (= "blocked" (state-of hosted waiter)))
    (is (not (cued? hosted colton waiter)) "no cue is made")
    (is (nil? (:gone (envelope m waiter))))))

(deftest a-paused-peer-reads-unknown-and-makes-no-cue-in-direct-mode
  (paused-reads-unknown true))

(deftest a-paused-peer-reads-unknown-and-makes-no-cue-in-poll-mode
  (paused-reads-unknown false))
