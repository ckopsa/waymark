(ns waymark10.server.routes.peers
  "The routes a peer stands on (docs/spec-peering.md § 1.5, § 2, piece 3):

      POST /api/-/peers/greet         a hello, pairing by address (R-1.30a)
      POST /api/-/peers/proof         the proof a greeted engine asks for (R-1.30a)
      POST /api/-/peers/{id}/pair     the other engine's key, for this row's code
      GET  /api/-/peers/{id}/hello    the check, proved
      PUT  /api/-/peers/{id}/key      the other engine's new key, after a rotate
      PUT  /api/-/peers/{id}/surface  the other engine's surface (§ 4)
      PUT  /api/-/peers/{id}/listen   what the other engine listens for here (R-14.3)
      GET  /api/-/peers/{id}/calls?wait=n    its long poll, in poll mode (R-2.4)
      POST /api/-/peers/{id}/calls/{call}    one call's answer (R-2.5)
      POST /api/-/peers/{id}/forward         one call, in direct mode (R-2.12)
      GET  /api/-/peers/{id}/events          the reverse leg, direct mode (R-14.6)
      POST /api/-/peers/{id}/events          the reverse leg, poll mode (R-14.6)
      ANY  /api/-/via/{peer}/…               the mount: a peer's kind, read and moved (pieces 5c, 6)

  THE CREDENTIAL IS A SIGNATURE, the relay's (R-2.1): `hello` and `key`
  are judged by `relay-routes/verify!` over the row's
  `peer_public_key`, and the key a rotate replaced for 24 hours. `pair`
  is signed by a key this engine does not know yet: it is judged against
  the key its body names, and opened only by the nonce of the code this
  row's create answered, within its 15 minutes, one time: the row keeps
  that nonce's hash and its expiry, never the code.

  The engine writes what a request proved through the row's hidden
  doors `paired` and `rekeyed`, as the peers' engine actor, so the log
  says it. Nothing here logs a signature or echoes it.

  THE MOUNT is judged otherwise: by the caller's sight of the remote kind
  its path names (owner/sees?, R-5.1), then forwarded by the link
  (peer-calls/forward!) and its answer rewritten (peering/rewrite, § 6)."
  (:require [clojure.string :as str]
            [org.httpkit.server :as http]
            [waymark10.server.invoke :as inv]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peer-surface :as peer-surface]
            [waymark10.server.peering.address :as address]
            [waymark10.server.events :as server-events]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.counts :as counts]
            [waymark10.server.peering.events :as peer-events]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.remote :as remote]
            [waymark10.server.peering.rewrite :as rewrite]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.relay-calls :as relay-calls]
            [waymark10.server.relays :as relays]
            [waymark10.server.router :as router]
            [waymark10.server.routes.relays :as relay-routes]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Instant)))

(set! *warn-on-reflection* true)

(defn- now-of ^Instant [eng]
  (or (instant-of ((:now-fn eng))) (Instant/now)))

(defn- refuse! [why]
  (throw (p/problem :unauthenticated 401 "Unauthenticated" {:detail why})))

(defn- invalid! [why]
  (throw (p/problem :invalid 422 "Invalid body" {:detail why})))

(defn- json-of [^bytes body]
  (try (wire/read-json (String. body StandardCharsets/UTF_8))
       (catch Exception _ nil)))

(defn- signing-row
  "The row as the signature check reads it (R-2.1): its state, its key,
  and the key a rotate replaced while it is still accepted."
  [row ^Instant now]
  (when row
    (let [d (:data row)
          until (instant-of (:previous_peer_key_until d))]
      ;; R-1.18p: a row that waits for a wider scope keeps its link
      {:state (if (peers/linked? row) :live (:state row))
       :data {:peer_public_key (:peer_public_key d)
              :previous_peer_key (when (and until (.isAfter until now))
                                   (:previous_peer_key d))}})))

(defn- authenticate!
  "The peer `id` whose key signed `req`, with the body it read, as {:row
  :body}; or the 401 of the relay's sentences, with peer for relay."
  [eng req id]
  (let [row (peers/peer-row eng id)
        {:keys [body]} (relay-routes/verify! eng req (signing-row row (now-of eng)) "peer")]
    {:row row :body body}))

(defn- hello-get
  "GET /api/-/peers/{id}/hello — {peer, seen_at, protocol, clock}
  (R-2.2); the request stamps `seen_at`."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row]} (authenticate! eng req id)]
      (peers/seen! eng id (now-of eng))
      (let [row (or (peers/peer-row eng id) row)]
        (router/json-response 200 {:peer (get-in row [:data :name])
                                   :seen_at (get-in row [:data :seen_at])
                                   :protocol 1
                                   :clock (str (now-of eng))
                                   :dark (remote/dark-tools eng)})))))

(defn- pair-post
  "POST /api/-/peers/{id}/pair — {nonce, public_key, peer}: the other
  engine's key, for the code this row shows (R-1.29). The body's key
  signs the request; the nonce works one time, within its 15 minutes."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [row (peers/peer-row eng id)
          st (some-> (:state row) name)
          now (now-of eng)]
      (when-not row (refuse! "No peer has this id."))
      (when (= "retired" st)
        (refuse! "This peer is retired, so no request signed by its key is accepted."))
      (when-not (peers/code-open? row now)
        (refuse! "This peer shows no pairing code that is still current; ask its engine for a new one."))
      (let [bs (relay-routes/body-of req)
            doc (json-of bs)
            _ (relay-routes/verify! eng (assoc req :body bs)
                                    {:state :live :data {:peer_public_key (:public_key doc)}}
                                    "peer")
            held (get-in row [:data :peer_public_key])]
        (when-not (peers/nonce-fits? row (:nonce doc))
          (refuse! "The nonce is not the one this peer's pairing code holds."))
        (when (and (some? held) (not= held (:public_key doc)))
          (refuse! "This peer is paired with another key already; pair it again from a new code."))
        (inv/invoke! eng :peer (str id) :paired
                     (cond-> {:peer_public_key (str (:public_key doc))}
                       (string? (:peer doc)) (assoc :remote_id (:peer doc)))
                     {:principal peers/engine-actor})
        (router/json-response 200 {:peer (get-in row [:data :name]) :paired true})))))

;; ── pairing by address (R-1.30a, R-1.30b) ───────────────────────────────

(defn- counted!
  "Count one call to `greet` or `proof`; above the limits, the 429."
  [eng req]
  (when-not (address/take-call? eng (address/source-of eng req) (now-of eng))
    (throw (p/problem :too-many-calls 429 "Too many calls"
                      {:detail (str "This engine takes " address/per-source
                                    " pairing calls a minute from one address and " address/per-engine
                                    " in all; try again in a minute.")}))))

(defn- greet-post
  "POST /api/-/peers/greet — a hello, with no credential (R-1.30a): the
  signed answer of the one row that expected it, or the one refusal."
  [eng]
  (fn [req]
    (counted! eng req)
    (router/json-response 200 (address/greeted eng (json-of (relay-routes/body-of req)) (now-of eng)))))

(defn- proof-post
  "POST /api/-/peers/proof — the proof a greeted engine asks this one
  for, at the url its own person wrote (R-1.30a step 3)."
  [eng]
  (fn [req]
    (counted! eng req)
    (router/json-response 200 (address/proved eng (json-of (relay-routes/body-of req)) (now-of eng)))))

(defn- key-put
  "PUT /api/-/peers/{id}/key — {public_key, nonce, proof}: the other
  engine's new key (R-1.31), the request signed by its old key and the
  nonce by the new one. The old key is accepted 24 hours more."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          {:keys [public_key nonce proof]} (json-of body)
          k (relays/public-key public_key)]
      (when-not k
        (invalid! "Send {\"public_key\", \"nonce\", \"proof\"}: the new public key, as base64 of its 32 raw bytes."))
      (when-not (and (string? nonce) (not (str/blank? nonce)) (relays/verifies? k nonce proof))
        (invalid! "The proof does not verify against the new public key over the nonce."))
      (peers/seen! eng id (now-of eng))
      (inv/invoke! eng :peer (str id) :rekeyed {:peer_public_key public_key}
                   {:principal peers/engine-actor})
      (router/json-response 200 {:peer (get-in (peers/peer-row eng id) [:data :name]) :rotated true}))))

(defn- surface-put
  "PUT /api/-/peers/{id}/surface — the other engine's publication
  (R-4.1): {peer, outcome mirrored|unchanged}, the 422 of R-4.3 or the
  429 of R-4.13."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row body]} (authenticate! eng req id)
          doc (json-of body)]
      (when-not (map? doc)
        (invalid! "Send the publication: {\"protocol\", \"waymark\", \"discovery\", \"powers\", \"hash\"}."))
      (peers/seen! eng id (now-of eng))
      (router/json-response 200 (peer-surface/publish! eng row doc (now-of eng))))))

(defn- wants-put
  "PUT /api/-/peers/{id}/wants — {wants, hash}: what the other engine
  asks this one to serve it (R-1.18c, R-1.18d) → {peer, wants_state,
  wants_hash, refused?}, or the 429 of R-1.18e."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          msg (json-of body)]
      (when-not (map? msg)
        (invalid! "Send {\"wants\", \"hash\"}: the scope entries this engine is asked to serve, and their hash."))
      (peers/seen! eng id (now-of eng))
      (router/json-response 200 (assoc (asks/take-ask! eng id msg (now-of eng))
                                       :peer (get-in (peers/peer-row eng id) [:data :name]))))))

;; ── the link (R-2.4 to R-2.13) ──────────────────────────────────────────

(defn- query-param
  "The value of `k` in the query, decoded once: as the middleware decoded
  it, or decoded here from the raw query string."
  [req k]
  (or (get-in req [:query-params k])
      (when-some [raw (second (re-find (re-pattern (str "(?:^|&)" k "=([^&]*)"))
                                       (str (:query-string req))))]
        (try (java.net.URLDecoder/decode ^String raw "UTF-8")
             (catch Exception _ raw)))))

(defn- wait-of
  "The poll's `wait`, in seconds, from 0 to the relay's 30; the longest
  when it names none."
  [req]
  (let [most (long relay-routes/max-wait-seconds)]
    (-> (or (some-> (query-param req "wait") str str/trim parse-long) most)
        (max 0)
        (min most))))

(defn- client-alive?
  "Is the client of poll `req` still there? http-kit's channel knows; a
  request without one, made in process, is."
  [req]
  (if-some [ch (:async-channel req)]
    (server-events/channel-alive? ch)
    true))

(defn- give-back!
  "Put `calls` back at the head of peer `id`'s queue, counted (R-2.4)."
  [eng id calls]
  (when (seq calls)
    (counts/count! eng id :calls_returned (relay-calls/give-back! id calls))))

(defn- take-calls!
  "The calls poll `req` of peer `id` takes, waiting at most its `wait`;
  none when its client left, the ones it took given back."
  [eng id req]
  (counts/poll-opened! eng id)
  (let [took (try (relay-calls/take! id (* 1000 (long (wait-of req))) #(client-alive? req))
                  (finally (counts/poll-closed! eng id)))]
    (if (or (empty? took) (client-alive? req))
      took
      (do (give-back! eng id took) []))))

(defn- poll-answer
  "The answer to peer `id`'s poll carrying `calls`, with the rotate and
  the ask its row holds; it stamps `seen_at`."
  [eng id calls]
  (let [row (peers/peer-row eng id)
        rotate (peers/rotate-message eng row)
        wants (asks/wants-message row)]
    (peers/seen! eng id (now-of eng))
    (router/json-response 200 (cond-> {:calls calls :served_by counts/served-by}
                                rotate (assoc :rotate rotate)
                                wants (assoc :wants wants)))))

(defn- answer-through
  "Answer poll `req` of peer `id` on its http-kit channel (R-2.4). The
  calls it takes are held until `send!` takes the answer: when the
  client closes first, or `send!` fails, they go back to the head of the
  queue and are not counted as handed. http-kit closes the channel of a
  plain answer itself once `send!` wrote it (:server-close): those calls
  were handed, and are counted so."
  [eng id req]
  (let [held (atom nil)
        closed (atom false)
        back! #(give-back! eng id (first (swap-vals! held (constantly nil))))]
    (http/as-channel
     req
     {:on-open
      (fn [ch]
        (let [answer (try (let [calls (take-calls! eng id req)]
                            (reset! held calls)
                            (when @closed (back!))
                            (poll-answer eng id calls))
                          (catch Throwable e (back!) (throw e)))]
          (if (http/send! ch answer)
            (counts/count! eng id :calls_handed (count (first (swap-vals! held (constantly nil)))))
            (back!))))
      :on-close
      (fn [_ch status]
        (when-not (= :server-close status)
          (reset! closed true)
          (back!)))})))

(defn- poll-failure
  "One sentence for a poll refused by `e`: its status and its reason, never
  a header, a signature, a key or a body."
  [e]
  (let [{:keys [status title detail]} (ex-data e)
        s (if (integer? status)
            (str status " " title (when detail (str ": " detail)))
            "500: the engine failed before it answered the poll.")]
    (subs s 0 (min 1000 (count s)))))

(defn- calls-get
  "GET /api/-/peers/{id}/calls?wait=n — the calls this engine forwards to
  the peer, as soon as one waits, or an empty list when the wait ends
  (R-2.4). It stamps `seen_at` as it starts and as it answers. A poll
  whose client is gone stops waiting, and the calls it took go back to
  the head of the queue for the next poll, as do the calls of an answer
  whose write fails (`answer-through`); they are counted, with the calls
  handed, and the answer names this process (`served_by`). A request
  without an http-kit channel, made in process, is answered in turn.
  Each poll whose id names a peer row is counted as it arrives, before
  `authenticate!`, and again when it is answered other than 200, with
  the sentence of `poll-failure` (R-2.4)."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [known? (some? (try (peers/peer-row eng id) (catch Exception _ nil)))]
      (when known? (counts/poll-received! eng id))
      (try
        (authenticate! eng req id)
        (peers/seen! eng id (now-of eng))
        ;; R-1.31: the confirm of a rotate this row's answer carried
        (peers/rotate-confirmed! eng id (query-param req "rotated"))
        ;; R-1.18c: the state of this row's ask, as the other engine took it
        (asks/poll-answered! eng id (query-param req "wants_hash") (query-param req "wants_state")
                             (query-param req "wants_refused"))
        ;; R-2.15: an ask the other engine leaves unanswered says so
        (peers/wants-heard! eng id (now-of eng))
        (let [resp (if (:async-channel req)
                     (answer-through eng id req)
                     (let [calls (take-calls! eng id req)]
                       (counts/count! eng id :calls_handed (count calls))
                       (poll-answer eng id calls)))
              status (:status resp)]
          (when (and known? (integer? status) (not= 200 status))
            (counts/poll-failed! eng id (str status ": the poll was answered without its calls.")))
          resp)
        (catch Throwable e
          (when known? (counts/poll-failed! eng id (poll-failure e)))
          (throw e))))))

(defn- call-post
  "POST /api/-/peers/{id}/calls/{call} — {status, headers, body}, handed
  to the caller that waits (R-2.5). The first answer wins; a second, or
  one for a call nobody waits on, is a 200 that lands nothing."
  [eng]
  (fn [{{:keys [id call]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          doc (json-of body)]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (integer? (:status doc)))
        (invalid! "Send the answer: {\"status\", \"headers\", \"body\"}."))
      (let [landed (relay-calls/answer! id call (select-keys doc [:status :headers :body]))]
        (when landed (counts/count! eng id :calls_answered 1))
        (router/json-response 200 {:id (str call) :landed landed})))))

(defn- forward-post
  "POST /api/-/peers/{id}/forward — the call of R-2.4 without its id,
  run here as peer:<id> with its serve grant → the answer of R-2.5
  (R-2.12)."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [body]} (authenticate! eng req id)
          doc (json-of body)]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (string? (:method doc)) (string? (:path doc))
                     (contains? #{nil "request"} (:type doc)))
        (invalid! "Send the call: {\"type\": \"request\", \"method\", \"path\", \"query\", \"headers\", \"body\"}."))
      (router/json-response 200 (peer-calls/serve! eng id doc)))))

(defn- listen-put
  "PUT /api/-/peers/{id}/listen — {set, hash}: what the other engine
  listens for here (R-14.3, R-14.4) → {entries, hash}, or the 413 of a
  set of more than 500 entries. Signed in direct mode; in poll mode it
  comes through the link (peer-calls/serve!), as peer:<id>, and is taken
  only for that id's own row — a 403 for any other. It is a protocol
  request, not a read of a kind: the serve scope need not name it."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [inside (:waymark10/peer-call req)
          doc (if inside
                (let [row (peers/peer-row eng id)]
                  (when-not (and row (= (get-in inside [:principal :id])
                                        (:id (op/principal peers/principal-prefix row))))
                    (throw (p/problem :forbidden 403 "Not this peer's listen set"
                                      {:detail "A peer sets its own listen set here, and no other peer's."})))
                  (router/read-body req))
                (json-of (:body (authenticate! eng req id))))]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (sequential? (:set doc)))
        (invalid! "Send the listen set: {\"set\": [{\"kind\", \"actions\", \"fields\"}], \"hash\"}."))
      (when (< (long peer-events/max-entries) (count (:set doc)))
        (throw (p/problem :listen-too-large 413 "The listen set is too large"
                          {:detail (str "A listen set has at most " peer-events/max-entries " entries.")})))
      (router/json-response 200 (peer-events/listen! eng id (:set doc) (:hash doc)
                                                     (peer-calls/serve-visibility eng (peers/peer-row eng id)))))))

(defn- events-get
  "GET /api/-/peers/{id}/events?after=<seq>&wait=n — the reverse leg of
  direct mode (R-14.6): `after` acknowledged (R-14.7), then {frames,
  cursor}, the next batch of what the peer listens for, as soon as one
  carries a frame or the wait ends."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (authenticate! eng req id)
    (peers/seen! eng id (now-of eng))
    (when-not (peer-calls/serve-visibility eng (peers/peer-row eng id))
      ;; R-14.19, rule 3: no frame crosses, and this refusal is how the
      ;; other engine learns it
      (throw (p/problem :peer-not-served 403 "This engine does not serve the peer"
                        {:detail "This peer has no live row with an approved serve grant here, so no frame crosses to it."
                         :standing (some-> (peers/peer-row eng id) :state name)})))
    (let [after (some-> (query-param req "after") str str/trim parse-long)]
      (router/json-response 200 (remote/serve-events! eng id after (wait-of req) #(now-of eng))))))

(defn- events-post
  "POST /api/-/peers/{id}/events — {frames, cursor, listen_hash}: the
  reverse leg of poll mode (R-14.6) → {taken, cursor}, with `listen`
  when what this engine listens for changed (R-14.3); or the 429 of
  R-14.11."
  [eng]
  (fn [{{:keys [id]} :path-params :as req}]
    (let [{:keys [row body]} (authenticate! eng req id)
          doc (json-of body)]
      (peers/seen! eng id (now-of eng))
      (when-not (and (map? doc) (or (nil? (:frames doc)) (sequential? (:frames doc))))
        (invalid! "Send the batch: {\"frames\": […], \"cursor\", \"listen_hash\"}."))
      (let [out (remote/take-events! eng row doc)]
        (if-some [s (:busy out)]
          (throw (p/problem :peer-busy 429 "Too many frames wait here"
                            {:detail (str "More than " peer-events/max-waiting
                                          " frames from this peer wait for their wakes here; send again in "
                                          s " seconds.")
                             :waymark10/headers {"Retry-After" (str s)}}))
          (router/json-response 200 out))))))

;; ── the mount (R-5.1, R-5.2, § 6) ──────────────────────────────────────

(defn- named-in
  "The remote name `path` speaks of, read from the path alone, so the
  refusal reads the same whether the kind is there or not."
  [peer path]
  (let [[a b] (str/split (str path) #"/")]
    (str peer "~" (if (= "schemas" a) b a))))

(defn- door-in
  "The door a write at `path`, under /api/, names: the segment after a
  `-`, or `create` for a POST to a collection; nil for any other."
  [method path]
  (let [[_ b c d] (str/split (str path) #"/")]
    (cond
      (= "-" b) c
      (= "-" c) d
      (and (nil? b) (= :post method)) "create")))

(defn- caller-sent
  "Who a forward is for (R-9.2) and why (R-9.4), as the other engine's
  log keeps them: the four caller headers of spec-mcp-servers.md § 5 as
  data, and the move's one sentence — the in-process one waymark_invoke
  sets, or the wire's `?why=`."
  [req principal vis]
  (into {}
        (keep (fn [[k v]] (when-some [s (some-> v str str/trim not-empty)] [k s])))
        {:principal (:id principal)
         :seat (get-in vis [:seat :id])
         :acts_for (:acts-for principal)
         :sitting (:waymark10/sitting req)
         :why (or (:waymark10/why req) (get (router/query-params req) "why"))}))

(def ^:private forwarded #{:get :post :put :patch :delete})

(defn- mount
  "ANY /api/-/via/{peer}/… — a read or a write of a peer's kind. The
  kind is the one whose published href the path is under (R-5.2). A
  caller who does not see it (owner/sees?: the peer stands and publishes
  it, the grant names it, the owner rule admits the caller) gets the
  not-found of a kind that does not exist, and nothing is forwarded. A
  write is judged for its door as well (R-5.1): a door the grant does
  not name on the remote kind does not exist, as a local one does not
  (router/check-action!), and `as` does not cross (R-5.5). Otherwise the
  request goes, without the mount, to the peer (peer-calls/forward!),
  with who it is for and why, and its answer comes back rewritten (§ 6):
  dry_run, the confirm and acknowledge headers, If-Match, a bulk report
  and `at` cross as they are, and the other engine judges them."
  [eng]
  (fn [{{:keys [peer path]} :path-params :as req}]
    (let [find-rows (owner/finder eng)
          remote-path (str "/api/" path)
          row (when (rewrite/clean? path) (owner/peer-named find-rows peer))
          pub (some-> row owner/publication-of)
          k (some-> pub (rewrite/kind-of remote-path))
          method (:request-method req)
          principal (router/principal-of req)
          vis (router/visibility-of req)
          caller (owner/caller-of eng principal vis)
          full (str peer "~" k)]
      ;; R-4.7: a peer that mounts and has published nothing yet says so
      ;; to whom its audience admits, in place of a kind that does not exist
      (when-some [s (when (and row (nil? pub) (owner/admits? row caller)) (peers/unpublished row))]
        (throw (p/problem :not-published 404 "Nothing published yet" {:detail s})))
      (when-not (and k (owner/sees? find-rows caller vis full))
        (throw (p/not-found "kind" (named-in peer path))))
      (when-not (forwarded method)
        (throw (p/problem :method-not-allowed 405 "Not a method the mount forwards"
                          {:detail "The mount forwards GET, POST, PUT, PATCH and DELETE."
                           :waymark10/headers {"Allow" "GET, POST, PUT, PATCH, DELETE"}})))
      (when-not (= :get method)
        (when (some? (get-in req [:headers "x-waymark-as"]))
          (throw (p/problem :as-not-remote 422 "No cast member on a remote kind"
                            {:detail "`as` acts as a cast member of a clone on this engine; a remote kind's rows are on the other engine, so it does not cross (R-5.5)."})))
        (let [named (door-in method path)
              ;; a POST to the collection is the kind's create verb, as
              ;; its peer publishes it (R-5.9): `create` or its own name
              door (if (= "create" named)
                     (some #(when (owner/door-named? vis full %) %)
                           (owner/create-verbs (owner/published find-rows full)))
                     named)]
          (when-not (and door (owner/door-named? vis full door))
            (throw (p/no-such-action full (or named method))))))
      (rewrite/answer peer (rewrite/served pub)
                      (peer-calls/forward! eng (str (:id row))
                                           {:method method
                                            :path remote-path
                                            :query (:query-string req)
                                            :headers (:headers req)
                                            :body (when-not (= :get method) (:body req))
                                            :caller (caller-sent req principal vis)})))))

(defn routes
  "The peer's routes, for the module's `:static` bucket."
  [eng]
  {:module :peers
   :static [["/api/-/peers/greet" {:post (greet-post eng)}]
            ["/api/-/peers/proof" {:post (proof-post eng)}]
            ["/api/-/peers/:id/pair" {:post (pair-post eng)}]
            ["/api/-/peers/:id/hello" {:get (hello-get eng)}]
            ["/api/-/peers/:id/key" {:put (key-put eng)}]
            ["/api/-/peers/:id/surface" {:put (surface-put eng)}]
            ["/api/-/peers/:id/wants" {:put (wants-put eng)}]
            ["/api/-/peers/:id/listen" {:put (listen-put eng)}]
            ["/api/-/peers/:id/calls" {:get (calls-get eng)}]
            ["/api/-/peers/:id/calls/:call" {:post (call-post eng)}]
            ["/api/-/peers/:id/forward" {:post (forward-post eng)}]
            ["/api/-/peers/:id/events" {:get (events-get eng) :post (events-post eng)}]
            ["/api/-/via/:peer/*path" {:handler (mount eng)}]]})
