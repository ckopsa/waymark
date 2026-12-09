(ns waymark10.server.peering.remote
  "The serving side of a peer's surface (docs/spec-peering.md § 4, piece
  4): what this engine publishes to an engine it serves, and when.

  THE PUBLICATION IS WHAT peer:<id> MAY READ (R-4.1, R-4.2): the
  discovery its serve grant projects — the kinds, their entries, the
  domains and the decisions, as `well-known` builds them — and the powers
  that grant admits. It is PUT to /api/-/peers/{remote_id}/surface on
  the other engine, signed by this row's key.

  IT IS SENT WHEN THE HASH CHANGES (R-4.1). `tick!` reckons the hash of
  each serving peer after boot and each minute after (the :peers
  module's hook), and sends a changed one only. A power whose server
  is dark is listed from its row as if it were live, so it stays in the
  publication — across a restart too, and when it is dark at boot; the
  dark list rides `hello` instead (R-4.12), so a door that flickers
  publishes nothing.

  THE DIALER IS HERE TOO (R-2.11): the engine with the `url` runs one
  loop for each live peer row — hello, publish when it serves, then the
  long poll, each call it takes run through `peer-calls/serve!` and
  answered. A paused or retired row stops its loop; the next minute's
  reckoning starts it again once the row is live.

  THE EVENTS ARE HERE TOO (§ 14.1, piece 8; waymark10.server.peering.events):
  the engine that mounts sends what it listens for (`send-listen!`) and,
  with the `url`, long-polls the frames (`pull-once!`); the engine that
  serves answers that poll (`serve-events!`) or, with the `url`, posts
  them (`push-once!`), and takes the listen set back on the answer.

  THE LISTEN SET IS RECKONED ON A CHANGE (R-14.2, R-14.3): a thread on
  the dispatcher (`start-listener!`) hears the kinds the contributors
  name and sends each peer this engine mounts its set — signed to the
  other engine's url in direct mode, through the link (`peer-calls/forward!`)
  in poll mode. A set held back by the 10 seconds, or a peer away, is
  sent later, not never."
  (:require [waymark10.resource :as res]
            [waymark10.server.discover :as discover]
            [waymark10.server.events :as bus]
            [waymark10.server.gate-proxy :as gate]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.address :as address]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peer-surface :as surface]
            [waymark10.server.peering.events :as events]
            [waymark10.server.peers :as peers]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.wire :as wire])
  (:import (java.time Instant)
           (java.util.concurrent Executors ScheduledExecutorService ThreadFactory TimeUnit)))

(set! *warn-on-reflection* true)

(events/set-forwarder! #'peer-calls/forward!)

;; a forward the other engine refused because it serves this one no more
;; runs the re-read of R-14.19, rule 3
(reset! peer-calls/not-served-hook
        (fn [eng id] (events/unserved! eng (peers/peer-row eng id))))

(defn dark-tools
  "Each mirrored tool whose server is dark now: `dark` on the hello
  answer (R-4.12)."
  [eng]
  (vec (sort (for [row (servers/rows eng)
                   :when (= :dark (:state row))
                   tool (get-in row [:data :tools])]
               (servers/prefixed-name row (str (:name tool)))))))

(defn- serving? [row]
  (and (= "live" (some-> (:state row) name)) (true? (get-in row [:data :serve]))))

(defn- visibility
  "What peer `row` may read here: its serve grant's visibility, or nil
  while that grant is not active."
  [eng row]
  (when-some [gid (some-> (get-in row [:data :serve_grant]) str not-empty)]
    (when (= :active (:standing (grants/grant-standing eng gid)))
      (grants/visibility eng gid (op/principal peers/principal-prefix row)))))

(defn discovery
  "The well-known document's kinds, their entries, its domains and its
  decisions, as `vis` reads them (R-4.2)."
  [eng vis]
  (let [rs (cond->> (inv/resources eng)
             (not (:vocabulary-open? vis)) (filter (fn [[k _]] ((:kind? vis) k))))
        served (set (map key rs))]
    (cond-> {:waymark "10"
             :name (or (:name eng) "waymark")
             :kinds (vec (sort (map (comp name key) rs)))
             :resources (into (sorted-map)
                              (map (fn [[k r]] [(name k) (discover/entry r served)]))
                              rs)}
      (some (comp :domain val) rs)
      (assoc :domains (->> rs (keep (comp :domain val)) (map name) distinct sort vec))

      (some (comp res/decision val) rs)
      (assoc :decisions (->> rs (filter (comp res/decision val)) (map (comp name key)) sort vec)))))

(defonce ^:private sent
  ;; peer id → {:hash} of the last publication the other engine took
  (atom {}))

(defn ask-vocabulary
  "Each kind name of this engine with its action names, and nothing else
  (no rows and no fields), as `doors.ask` names them (R-1.18g)."
  [eng]
  (->> (inv/resources eng)
       (map (fn [[k r]] {:kind (name k)
                         :actions (vec (sort (distinct (map name (inv/action-names r)))))}))
       (sort-by :kind)
       vec))

(defn ask-powers
  "Each power token of this engine that an ask may name, as
  `doors.ask.powers` lists them (R-1.18o)."
  [eng]
  (servers/nameable-tokens eng))

(defn- asked?
  "Does peer `row` hold an ask of the other engine (R-1.18d)?"
  [row]
  (boolean (seq (get-in row [:data :asked_scope]))))

(defn- served
  "What peer `row` may read here, as R-4.1 shapes it, or nil."
  [eng row]
  (when (serving? row)
    (when-some [vis (visibility eng row)]
      (let [;; the dark rows' tools too, read from their rows and
            ;; not from memory, so a restart changes no hash (R-4.12)
            powers (gate/affordances-for eng vis #{:live :dark})
            ;; the tokens a grant naming peer~<token> looks for (R-8.1)
            tokens (->> [:links :actions]
                        (mapcat #(vals (get powers %)))
                        (keep #(when (map? %) (some-> (:capability %) str not-empty)))
                        distinct sort vec)]
        {:protocol 1
         :waymark "10"
         :discovery (cond-> (discovery eng vis)
                      (seq tokens) (assoc-in [:doors :ask :powers] tokens))
         :powers powers}))))

(defn- ceiling-of
  "The ceiling of peer `row`, as its publication carries it (R-1.18l):
  \"all\", \"none\", or the list."
  [row]
  (let [d (:data row)]
    (cond
      (true? (:ask_ceiling_all d)) "all"
      (seq (:ask_ceiling d)) (asks/entries (:ask_ceiling d))
      :else "none")))

(defn publication
  "What peer `row` may read here, as R-4.1 shapes it; nil when it serves
  nothing and holds no ask. When the row has `serve` on, or holds an
  `asked_scope`, it carries `ask`, the words the other engine asks with,
  and with an ask held, `wants`, where that ask is (R-1.18f, R-1.18g)."
  [eng row]
  ;; `serve` counts only once the row is live: a proposed row's serve part
  ;; waits for the approve and publishes nothing (R-10.9)
  (let [asking (when (or (serving? row) (asked? row))
                 (cond-> {:ask (ask-vocabulary eng)
                          ;; the ceiling a person here wrote (R-1.18l)
                          :ceiling (ceiling-of row)}
                   ;; the power tokens, apart from the kinds (R-1.18o)
                   (seq (ask-powers eng)) (assoc :ask_powers (ask-powers eng))
                   (asked? row) (merge (some->> (asks/published-state eng row)
                                                (hash-map :wants)))))
        pub (or (served eng row)
                (when asking {:protocol 1 :waymark "10"}))]
    (when pub
      (let [pub (merge pub asking)]
        (assoc pub :hash (surface/hash-of pub))))))

(defn publish!
  "Send peer `id` this engine's surface when its hash changed since the
  last one the other engine took, or always with `force?` → the answer
  {:status :body}, {:status 0 :why}, or nil when nothing was sent."
  ([eng id] (publish! eng id false))
  ([eng id force?]
   (let [row (peers/peer-row eng id)
         d (:data row)
         pub (when row (publication eng row))]
     (when (and pub (or force? (not= (:hash pub) (:hash (get @sent (str id))))))
       (let [k (some->> (:own_key d) (secrets/value-of eng) :value peers/private-key)
             url (some-> (:url d) str not-empty)]
         (if-not (and k url (:remote_id d))
           {:status 0 :why "This peer has no url, key or row there to publish to."}
           (let [resp (peers/send! url :put (str "/api/-/peers/" (:remote_id d) "/surface")
                                   k (wire/write-json pub))
                 body (try (wire/read-json (str (:body resp))) (catch Exception _ (:body resp)))]
             (when (peers/ok? resp)
               (swap! sent assoc (str id) (select-keys pub [:hash]))
               (peers/seen! eng id (Instant/now)))
             (assoc resp :body body))))))))

(defn- peer-rows [eng]
  (when (contains? (inv/resources eng) :peer)
    (let [st (:storage eng)]
      (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 500}))))))

(defn tick!
  "Reckon the surface of each peer this engine serves, and send each one
  that changed."
  [eng]
  (doseq [row (peer-rows eng)
          ;; a row that holds an ask publishes its words and its state
          ;; while it serves nothing (R-1.18g)
          :when (or (serving? row)
                    (and (asked? row)
                         (not (#{"paused" "retired"} (some-> (:state row) name)))))]
    (try (publish! eng (:id row)) (catch Exception _ nil))))

(defn publish-soon!
  "Send peer `id` this engine's publication now, and again each quarter
  second for up to 5 seconds while the other engine does not take it:
  after a pairing by address the other engine may not hold this one's
  key yet, as the two pair one after the other (R-1.30c). A row that
  serves nothing sends nothing; what is still not taken, `tick!` sends.
  → a future."
  [eng id]
  (future
    (loop [n 0]
      (let [resp (try (publish! eng id true) (catch Exception _ nil))]
        (when (and resp (not (peers/ok? resp)) (< n 20))
          (Thread/sleep 250)
          (recur (inc n)))))))

;; a pairing by address publishes at once, as an approve's grant does at
;; the next tick (R-4.7)
(reset! address/paired-hook (fn [eng id] (publish-soon! eng id)))

;; ── the dialer (R-2.11) ────────────────────────────────────────────────

(def backoff-seconds
  "How long the dialer waits after its first, second, third and later
  refusal or failure in a row."
  [5 10 30 60])

(def poll-seconds
  "How long one long poll waits for a call: the most the other engine
  holds it (R-2.4)."
  30)

(def poll-margin-seconds
  "How much longer than the wait it asks for a long poll waits for its
  answer (R-2.4), so an empty poll is answered before its request gives
  up."
  10)

(defn poll-send-ms
  "The request limit of a long poll that asks for `wait-seconds`: the
  wait plus `poll-margin-seconds`. The one place the two numbers meet,
  so the limit is never the wait."
  [wait-seconds]
  (* 1000 (+ (long wait-seconds) (long poll-margin-seconds))))

(defn- refused!
  "Write `sentence` in peer `id`'s `refused`, when it says something new:
  a stamp, as `seen_at` is."
  [eng id sentence]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (when-not (= sentence (get-in row [:data :refused]))
            (store/maintain! :stamp st tx :peer (str id)
                             (assoc (:data row) :refused sentence)
                             (:next-flip-at row))))))))

;; What a sleep and a wake broke here (found on 2026-12-07, R-2.17): a
;; call that threw, or hung, was swallowed by the poll's future, so no
;; answer was posted and nothing said why; neither the call nor its post
;; had a limit of its own (java.net.http with a connect timeout only), so
;; a socket the sleep killed held its worker for good, and eight such
;; workers held each slot of `peer-calls/serve!`, where every later call
;; waited without end; and the deadline was read on the wall clock,
;; which jumps on a wake. Each send opens a new HttpClient, so no pooled
;; connection outlives a sleep.

(def ^:dynamic *clock-ms*
  "The clock a call's own limit is reckoned on, in milliseconds:
  monotonic, so a wall clock that jumps when a machine wakes moves no
  deadline (R-2.17). A test binds one that jumps."
  (fn [] (quot (System/nanoTime) 1000000)))

(def ^:private took
  "The head of the sentence of R-2.17, which the next answered call takes
  away."
  "This engine took a call from ")

(defn- within
  "`f` on its own thread for at most `ms` → its value, or what it threw.
  Past `ms` the thread is interrupted and an ex-info thrown, so a socket
  that died in a sleep holds nothing past the call's limit."
  [ms f]
  (if-not (pos? (long ms))
    (throw (ex-info "its time ran out before it ran" {:late true}))
    (let [fut (future (f))
          v (try (deref fut (long ms) ::late)
                 (catch java.util.concurrent.ExecutionException e
                   (throw (or (.getCause e) e))))]
      (when (= ::late v)
        (future-cancel fut)
        (throw (ex-info (str "it ran past its limit of " ms " ms") {:late true})))
      v)))

(defn- took!
  "R-2.17: say on peer `id`'s row why a call it sent could not be
  answered, `cause` cut at 200 characters, with the time; with a nil
  `cause`, take that sentence away and leave each other one."
  [eng id cause]
  (try
    (let [d (:data (peers/peer-row eng id))
          said (:refused d)]
      (if cause
        (let [c (str cause)]
          (refused! eng id (str took (:name d) " and could not answer it: "
                                (subs c 0 (min 200 (count c)))
                                " (" (Instant/now) ")")))
        (when (and (string? said) (.startsWith ^String said ^String took))
          (refused! eng id nil))))
    (catch Exception _ nil)))

(defn- answer-call!
  "Run `call` here and post its answer to the other engine, two more
  times when the post fails, all within the 30 seconds the other engine
  waits (R-9.7), reckoned on `*clock-ms*`. A call that fails or runs
  past its share of them is answered with a 502 in its place; a post
  that hangs is let go at the limit, and the next try opens a new
  connection. What could not be answered is said on this row, and the
  next answered call takes it away (R-2.17). An answer that never lands
  leaves the call ambiguous there, and its attempt key replays it
  (R-9.6)."
  [eng id url k remote call]
  (let [limit (long peer-calls/*answer-ms*)
        until (+ (long (*clock-ms*)) limit)
        left #(- until (long (*clock-ms*)))
        path (str "/api/-/peers/" remote "/calls/" (:id call))
        [answer failed] (try [(within (- (long (left)) (min 5000 (quot limit 4)))
                                      #(peer-calls/serve! eng id call))
                              nil]
                             (catch Throwable e
                               (let [why (or (ex-message e) (str e))]
                                 [(peer-calls/problem :peer-call-failed 502 "The call failed here"
                                                      {:detail (str "The call failed on this engine: " why)})
                                  why])))
        _ (when failed (took! eng id failed))
        body (wire/write-json answer)
        resp (loop [n 0]
               (let [resp (try (within (left) #(peers/send! url :post path k body))
                               (catch Throwable e {:status 0 :why (or (ex-message e) (str e))}))]
                 (if (and (not (peers/ok? resp)) (< n 2) (pos? (long (left))))
                   (recur (inc n))
                   resp)))]
    (cond
      failed nil
      (peers/ok? resp) (took! eng id nil)
      :else (took! eng id (or (:why resp)
                              (str "the other engine answered its post with " (:status resp)))))))

(defonce ^:private confirms
  ;; peer id → the nonce of the rotate its last poll took, which the next
  ;; poll confirms (R-1.31)
  (atom {}))

(defn poll-once!
  "One long poll of peer `id`'s engine, waiting at most `wait-seconds`:
  each call it hands this engine is run and answered on its own thread
  → the poll's answer, with :calls the count it took, or {:status 0
  :why}."
  [eng id wait-seconds]
  (let [d (:data (peers/peer-row eng id))
        k (some->> (:own_key d) (secrets/value-of eng) :value peers/private-key)
        url (some-> (:url d) str not-empty)
        remote (:remote_id d)]
    (if-not (and k url remote)
      {:status 0 :why "This peer has no url, key or row there to poll."}
      (let [n (get @confirms (str id))
            told (asks/poll-query! id)
            resp (binding [peers/*send-ms* (poll-send-ms wait-seconds)]
                   (peers/send! url :get (str "/api/-/peers/" remote "/calls?wait=" wait-seconds
                                              (when n (str "&rotated=" n))
                                              told)
                                k nil))
            body (when (peers/ok? resp)
                   (try (wire/read-json (str (:body resp))) (catch Exception _ nil)))
            calls (vec (:calls body))]
        (when (peers/ok? resp)
          (peers/seen! eng id (Instant/now))
          ;; R-2.11: the sentence an earlier failed poll wrote goes
          (peers/dial-heard! eng id)
          ;; R-2.4: which process of the other engine answered this poll
          (try (peers/polled! eng id (:served_by body)) (catch Exception _ nil))
          (when n (swap! confirms dissoc (str id)))
          ;; R-1.31: a rotate the other engine could not send, confirmed
          ;; on the next poll
          (when-some [taken (try (some->> (:rotate body) (peers/take-rotate! eng id))
                                 (catch Exception _ nil))]
            (swap! confirms assoc (str id) taken))
          ;; R-1.18c: the answer this poll told is heard; the other
          ;; engine's ask, its state told on the next poll
          (asks/poll-told! id told)
          (asks/poll-took! eng id (:wants body) (Instant/now))
          (doseq [c calls]
            (future (try (answer-call! eng id url k remote c) (catch Throwable _ nil)))))
        (assoc resp :calls (count calls))))))

(defn- live? [eng id]
  (= "live" (some-> (peers/peer-row eng id) :state name)))

(defn- wait-out!
  "Sleep `seconds`, waking early when the loop is to stop."
  [eng id stop? seconds]
  (loop [left (* 1000 (long seconds))]
    (when (and (pos? left) (not (stop?)) (live? eng id))
      (Thread/sleep (long (min left 250)))
      (recur (- left 250)))))

(defn dial!
  "The loop of peer `id` (R-2.11): hello, publish when this engine
  serves it, then the long poll, again and again, until the row is not
  live or `stop?` answers true. A 401 or a network failure records its
  sentence in `refused` and waits 5, 10, 30, then 60 seconds before it
  says hello again. → :stopped."
  ([eng id stop?] (dial! eng id stop? poll-seconds))
  ([eng id stop? wait-seconds]
   (loop [fails 0 greeted? false]
     (if (or (stop?) (not (live? eng id)))
       :stopped
       (let [resp (if greeted?
                    (poll-once! eng id wait-seconds)
                    (let [h (peers/hello! eng id)]
                      (when (peers/ok? h)
                        (try (publish! eng id) (catch Exception _ nil)))
                      h))]
         (if (peers/ok? resp)
           (recur 0 true)
           (do (refused! eng id (peers/dial-refusal (peers/peer-row eng id) resp))
               (wait-out! eng id stop? (nth backoff-seconds (min fails (dec (count backoff-seconds)))))
               (recur (inc fails) false))))))))

(defonce ^:private dialers
  ;; peer id → the future of its loop
  (atom {}))

(defn dial-each!
  "Start a loop for each live peer with a url that runs none now."
  [eng stop?]
  (doseq [row (peer-rows eng)
          :when (and (= "live" (some-> (:state row) name))
                     (some-> (get-in row [:data :url]) str not-empty))]
    (let [k (str (:id row))
          f (get @dialers k)]
      (when (or (nil? f) (realized? f))
        (swap! dialers assoc k (future (try (dial! eng k stop?) (catch Throwable _ :failed))))))))

;; ── events (§ 14.1, piece 8) ────────────────────────────────────────────

(defn- key-of [eng d]
  (some->> (:own_key d) (secrets/value-of eng) :value peers/private-key))

(defn- read-body [resp]
  (try (wire/read-json (str (:body resp))) (catch Exception _ nil)))

(defonce ^:private listened
  ;; peer id → {:hash :at} of the last listen set sent, and whether it was taken
  (atom {}))

(defn send-listen!
  "Send peer `id` what this engine listens for there (R-14.3): when its
  hash is not the last one the other engine took and 10 seconds passed
  since the last send, or always with `force?` → the answer, or nil when
  nothing was sent. Only to a peer this engine mounts. With its url the
  PUT goes signed to the other engine; without it, in poll mode, the same
  PUT goes through the link (`peer-calls/forward!`), and only while the
  other engine is not away (R-2.10): an away peer is sent nothing and
  waits for no 10 seconds. The answer to the other engine's posts
  (`take-events!`) still carries the set as a second way."
  ([eng id] (send-listen! eng id false))
  ([eng id force?]
   (let [row (peers/peer-row eng id)
         d (:data row)
         k (key-of eng d)
         url (some-> (:url d) str not-empty)]
     (when (and row (true? (:mount d)) (:remote_id d)
                (if url k (not (peer-calls/away? row (Instant/now)))))
       (let [ls (events/listen-set eng (:name d))
             h (events/hash-of ls)
             was (get @listened (str id))
             now (System/currentTimeMillis)]
         (when (or force?
                   (and (not= h (:taken was))
                        (<= (+ (long (:at was 0)) (long events/listen-every-ms)) now)))
           (swap! listened assoc-in [(str id) :at] now)
           (let [path (str "/api/-/peers/" (:remote_id d) "/listen")
                 body (wire/write-json {:set ls :hash h})
                 resp (if url
                        (peers/send! url :put path k body)
                        (peer-calls/forward! eng (str id) {:method :put :path path
                                                           :headers {"content-type" "application/json"}
                                                           :body body}))]
             (when (peers/ok? resp)
               (swap! listened assoc-in [(str id) :taken] h)
               (peers/seen! eng id (Instant/now))
               (events/refused! eng row (vec (:refused (read-body resp)))))
             resp)))))))

(defn serve-events!
  "The answer to peer `id`'s long poll of its frames after log seq
  `after` (R-14.6, direct mode): `after` is acknowledged (R-14.7), then
  the next batch is read each second until it carries a frame or
  `wait-seconds` ran out → {:frames :cursor}. `now-fn` is the clock."
  [eng id after wait-seconds now-fn]
  (events/acknowledge! eng id after)
  (let [until (+ (System/currentTimeMillis) (* 1000 (long wait-seconds)))]
    (loop []
      (let [row (peers/peer-row eng id)
            vis (peer-calls/serve-visibility eng row)
            out (events/batch! id #(events/frames-after eng row vis after (now-fn)))]
        (if (or (seq (:frames out)) (<= until (System/currentTimeMillis)))
          out
          (recur))))))

(defn take-events!
  "The batch peer `row` posted (R-14.6, poll mode), {frames cursor
  listen_hash} → {:taken :cursor}, with `listen` {set hash} when the hash
  it holds is not the one of what this engine listens for there
  (R-14.3); or {:busy seconds} (R-14.11)."
  [eng row doc]
  ;; the entries of the listen set the other engine refused (§ 14.1)
  (when (sequential? (:listen_refused doc))
    (events/refused! eng row (:listen_refused doc)))
  (let [out (events/take-frames! eng row (vec (:frames doc)) (:cursor doc))]
    (if (:busy out)
      out
      (let [ls (events/listen-set eng (get-in row [:data :name]))
            h (events/hash-of ls)]
        (cond-> out
          (not= h (:listen_hash doc)) (assoc :listen {:set ls :hash h}))))))

(defn pull-once!
  "One long poll of peer `id`'s frames, waiting at most `wait-seconds`
  (R-14.6, direct mode), acknowledging this engine's cursor (R-14.7):
  the frames are taken (events/take-frames!) → {:status :taken :cursor},
  or {:status 0 :why}. While more than 5 000 frames wait here it does
  not poll → {:status 429} (R-14.11)."
  [eng id wait-seconds]
  (let [row (peers/peer-row eng id)
        d (:data row)
        k (key-of eng d)
        url (some-> (:url d) str not-empty)
        remote (:remote_id d)]
    (cond
      (not (and row k url remote))
      {:status 0 :why "This peer has no url, key or row there to poll."}

      (events/busy? eng id)
      {:status 429 :why "More than 5 000 frames from this peer wait for their wakes here."}

      :else
      (let [after (events/cursor-of eng id)
            resp (peers/send! url :get (str "/api/-/peers/" remote "/events?wait=" wait-seconds
                                            (when after (str "&after=" after)))
                              k nil)
            doc (when (peers/ok? resp) (read-body resp))]
        (if-not (map? doc)
          (do (when (= :refused (peer-calls/not-served resp))
                (events/unserved! eng row))
              (assoc resp :taken 0))
          (do (peers/seen! eng id (Instant/now))
              (merge {:status (:status resp)}
                     (events/take-frames! eng row (vec (:frames doc)) (:cursor doc)))))))))

(defonce ^:private pushed
  ;; peer id → when this engine last posted it a batch, in ms
  (atom {}))

(defn push-once!
  "Post peer `id` the next batch of its frames (R-14.6, poll mode): when
  it carries a frame, when a minute passed since the last post, or
  always with `force?`; the answer acknowledges the cursor (R-14.7) and
  may carry the listen set (R-14.3). A batch with no frame and no post
  moves the cursor past what it read. → the answer, or nil when nothing
  was posted. A 429 leaves the cursor where it was (R-14.11)."
  ([eng id] (push-once! eng id false))
  ([eng id force?]
   (let [row (peers/peer-row eng id)
         d (:data row)
         vis (peer-calls/serve-visibility eng row)
         k (key-of eng d)
         url (some-> (:url d) str not-empty)
         remote (:remote_id d)]
     (when (and vis k url remote)
       (let [{:keys [frames cursor]} (events/batch! id #(events/frames-after eng row vis nil (Instant/now)))
             quiet? (< (System/currentTimeMillis) (+ (long (get @pushed (str id) 0)) 60000))]
         (if (and (empty? frames) quiet? (not force?))
           (do (events/acknowledge! eng id cursor) nil)
           (let [resp (peers/send! url :post (str "/api/-/peers/" remote "/events") k
                                   (wire/write-json {:frames frames :cursor cursor
                                                     :listen_hash (:listen_hash d)
                                                     :listen_refused (events/refused-of row)}))
                 doc (when (peers/ok? resp) (read-body resp))]
             (swap! pushed assoc (str id) (System/currentTimeMillis))
             (when (map? doc)
               (peers/seen! eng id (Instant/now))
               (events/acknowledge! eng id (:cursor doc))
               (when (map? (:listen doc))
                 (events/listen! eng id (:set (:listen doc)) (:hash (:listen doc)) vis)))
             resp)))))))

(defn- pull!
  "The events loop of a peer this engine mounts, in direct mode: send
  the listen set when it changed, then the long poll, again and again."
  [eng id stop?]
  (loop [fails 0]
    (if (or (stop?) (not (live? eng id)))
      :stopped
      (let [_ (try (send-listen! eng id) (catch Exception _ nil))
            resp (try (pull-once! eng id poll-seconds)
                      (catch Exception e {:status 0 :why (ex-message e)}))]
        (cond
          (peers/ok? resp) (recur 0)
          (= 429 (:status resp)) (do (wait-out! eng id stop? 5) (recur fails))
          :else (do (wait-out! eng id stop? (nth backoff-seconds (min fails (dec (count backoff-seconds)))))
                    (recur (inc fails))))))))

(defn- push!
  "The events loop of a peer this engine serves, in poll mode: post its
  batch, at most one each second."
  [eng id stop?]
  (loop [fails 0]
    (if (or (stop?) (not (live? eng id)))
      :stopped
      (let [resp (try (push-once! eng id)
                      (catch Exception e {:status 0 :why (ex-message e)}))]
        (cond
          (nil? resp) (do (wait-out! eng id stop? 1) (recur 0))
          (peers/ok? resp) (recur 0)
          (= 429 (:status resp)) (do (wait-out! eng id stop? 5) (recur fails))
          :else (do (wait-out! eng id stop? (nth backoff-seconds (min fails (dec (count backoff-seconds)))))
                    (recur (inc fails))))))))

(defonce ^:private event-loops
  ;; [peer id :pull|:push] → the future of its loop
  (atom {}))

(defn events-each!
  "Start the events loop of each live peer with a url that runs none now:
  the long poll of its frames when this engine mounts it, the posting of
  its frames when this engine serves it."
  [eng stop?]
  (doseq [row (peer-rows eng)
          :when (and (= "live" (some-> (:state row) name))
                     (some-> (get-in row [:data :url]) str not-empty))
          [side run want?] [[:pull pull! (true? (get-in row [:data :mount]))]
                            [:push push! (true? (get-in row [:data :serve]))]]
          :when want?]
    (let [id (str (:id row))
          k [id side]
          f (get @event-loops k)]
      (when (or (nil? f) (realized? f))
        (swap! event-loops assoc k (future (try (run eng id stop?) (catch Throwable _ :failed))))))))

;; ── the listen set, reckoned on a change (R-14.2, R-14.3) ──────────────

(defn listen-due?
  "Does peer `id` wait for its listen set: a live row this engine mounts,
  whose set's hash is not the last one the other engine took?"
  [eng id]
  (let [row (peers/peer-row eng id)
        d (:data row)]
    (boolean
     (and row (= "live" (some-> (:state row) name)) (true? (:mount d))
          (not= (events/hash-of (events/listen-set eng (:name d)))
                (get-in @listened [(str id) :taken]))))))

(defn- mounted
  "The id of each live peer this engine mounts."
  [eng]
  (set (for [row (peer-rows eng)
             :when (and (= "live" (some-> (:state row) name)) (true? (get-in row [:data :mount])))]
         (str (:id row)))))

(defn reckon-listen!
  "One turn of the reckoner: send each peer of `pending` its listen set
  (`send-listen!`) → the ones still due. A set the 10 seconds held back,
  or a peer away, stays for a later turn: later, not never."
  [eng pending]
  (into #{}
        (filter (fn [id]
                  (try (send-listen! eng id) (catch Exception _ nil))
                  (try (listen-due? eng id) (catch Exception _ true))))
        pending))

(defn start-listener!
  "The thread that reckons the listen set when a contributing row changes
  (R-14.2): it hears the kinds the contributors name (events/kinds) on
  `dispatcher`, and on a change sends each live peer this engine mounts
  its set, in direct mode and in poll mode (R-14.3). What is still due is
  tried again each second, and each minute every mounted peer is
  reckoned again. → {:sub :thread :running :dispatcher}; stop-listener!
  ends it."
  [eng dispatcher]
  (let [kinds (events/kinds)
        sub (when (and dispatcher (seq kinds)) (bus/subscribe dispatcher {:kinds kinds}))
        running (atom true)
        t (Thread.
           ^Runnable
           (fn []
             (try
               (loop [pending #{} every (+ (System/currentTimeMillis) 60000)]
                 (when @running
                   (let [evt (if sub (bus/take-wake sub 1000) (do (Thread/sleep 1000) nil))]
                     (when-not (= ::bus/closed evt)
                       (let [now (System/currentTimeMillis)
                             minute? (<= every now)
                             due (cond-> pending
                                   (or (some? evt) minute?) (into (try (mounted eng) (catch Exception _ nil))))
                             left (try (reckon-listen! eng due) (catch Exception _ due))]
                         (recur left (if minute? (+ now 60000) every)))))))
               (catch InterruptedException _ nil)))
           "peer-listen")]
    (doto t (.setDaemon true) (.start))
    {:sub sub :thread t :running running :dispatcher dispatcher}))

(defn stop-listener! [l]
  (when l
    (reset! (:running l) false)
    (when-some [sub (:sub l)]
      (bus/unsubscribe (:dispatcher l) sub))
    (some-> ^Thread (:thread l) .interrupt)
    nil))

(defn start!
  "The reckoning, the hellos of the rows that pair by address
  (peering/address), and the dialers, at boot and each minute after, and the
  listen set's reckoner on `dispatcher` → {:executor :listener} (the
  :peers module's hook). stop! ends them."
  [eng dispatcher]
  (let [ex (Executors/newSingleThreadScheduledExecutor
            (reify ThreadFactory
              (newThread [_ r] (doto (Thread. ^Runnable r "peer-surface") (.setDaemon true)))))]
    (.scheduleWithFixedDelay ex ^Runnable (fn []
                                            (try (tick! eng) (catch Throwable _ nil))
                                            (try (address/greet-each! eng) (catch Throwable _ nil))
                                            (try (dial-each! eng #(.isShutdown ex)) (catch Throwable _ nil))
                                            (try (events-each! eng #(.isShutdown ex)) (catch Throwable _ nil))
                                            (try (asks/sweep! eng) (catch Throwable _ nil)))
                             0 60 TimeUnit/SECONDS)
    (.scheduleWithFixedDelay ex ^Runnable (fn [] (try (peers/sweep-rotates! eng) (catch Throwable _ nil)))
                             0 (long peers/rotate-retry-seconds) TimeUnit/SECONDS)
    {:executor ex :listener (start-listener! eng dispatcher)}))

(defn stop! [{:keys [executor listener]}]
  (stop-listener! listener)
  (when executor (.shutdownNow ^ScheduledExecutorService executor)))
