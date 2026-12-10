(ns waymark10.server.peers
  "The peer (docs/spec-peering.md § 1.1 to § 1.5, piece 3): another
  waymark engine, paired by a code, known by the Ed25519 key it signs
  with, and acting on this engine as the principal `peer:<id>` once a
  person approves its serve part.

  ONE KEY PAIR PER ROW, MADE HERE (R-1.27). The create makes it: the
  private half goes into a `secret` row only the engine reads (`own_key`
  names it), the public half shows raw in `own_public_key`. No person
  copies a key by hand.

  TWO STEPS PAIR TWO ENGINES (R-1.28, R-1.29, R-1.32). A create with no
  `pairing_code` answers this engine's own code: the url of this engine
  (WAYMARK10_PUBLIC_URL), the row's id, its public key, a nonce and an
  expiry of 15 minutes, one base64url string. The code is shown ONE
  TIME, in the create's answer (land/answer, members' :offer_reentry
  posture): the row keeps only the nonce's hash and the expiry
  (`pairing_nonce_hash`, `pairing_expires_at`), so no get, query,
  history, log or frame shows it again. A code that is lost is not
  shown again: the person retires the row and makes a new peer. The
  other engine creates its own row with that code; its create writes
  the key and the row the code names, and POSTs its own public key to
  `/api/-/peers/{id}/pair` there, signed by its new key; that route
  checks the nonce against the hash and the expiry. When that engine
  cannot be reached, the create answers its own code instead, and a
  person gives it to the first engine through `pair` (R-1.30).

  `rotate` (R-1.31) makes a new pair and keeps it on the row as pending;
  the old key signs until the other engine takes the new one. A row with
  a `url` PUTs it to `/api/-/peers/{id}/key` there, signed by the old
  key, with the nonce signed by the new one; a row with none puts it in
  its answer to the other engine's next long poll, which confirms it on
  the poll after. `sweep-rotates!` sends a pending one again each 5
  minutes, and lapses it after 7 days with the sentence in `refused`.
  The other engine keeps the old key 24 hours. No person on the other
  engine takes a step.

  PAIRING BY ADDRESS (R-1.28, R-1.30a to R-1.30c). When this engine has
  a public address and the create names `url` and no code, no code is
  shown: the row says hello to that url each minute for 24 hours
  (`greet_until`, peering/address.clj), and the two engines prove their
  keys to each other there. The hidden door `admitted` then makes the
  serve grant with no approve, for the person whose create stood for it.

  The routes are routes/peers.clj; their signature check is the relay's
  made general (routes/relays.clj `verify!`, R-2.1). A door that dials
  dials only with a write ctx: a rehearsal sends nothing."
  (:require [clojure.string :as str]
            [waymark10.client :as client]
            [waymark10.guards :as g]
            [waymark10.holds :as holds]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.invoke.land :as land]
            [waymark10.server.keys :as keys]
            [waymark10.server.members :as members]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peering.ask-names :as ask-names]
            [waymark10.server.peering.ceiling :as ceiling]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.problems :as p]
            [waymark10.server.relays :as relays]
            [waymark10.server.roles :as roles]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.summary :as summary]
            [waymark10.time :refer [instant-of]]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.net URI)
           (java.nio.charset StandardCharsets)
           (java.security KeyFactory KeyPair KeyPairGenerator PrivateKey SecureRandom Signature)
           (java.security.spec PKCS8EncodedKeySpec)
           (java.time Duration Instant)
           (java.util Arrays Base64)))

(set! *warn-on-reflection* true)

;; ── the key pair ───────────────────────────────────────────────────────

(defn- b64 ^String [^bytes bs]
  (.encodeToString (Base64/getEncoder) bs))

(defn- b64url ^String [^bytes bs]
  (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bs))

(defn new-key-pair
  "A fresh Ed25519 key pair."
  ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn raw-public
  "The public half of `kp` as base64 of its 32 raw bytes, the spelling
  `relays/public-key` reads."
  [^KeyPair kp]
  (let [enc (.getEncoded (.getPublic kp))]
    (b64 (Arrays/copyOfRange enc (- (alength enc) 32) (alength enc)))))

(defn- private-text
  "The private half of `kp`, as base64 of its PKCS#8 encoding: what the
  secret row holds."
  [^KeyPair kp]
  (b64 (.getEncoded (.getPrivate kp))))

(defn private-key
  "The Ed25519 private key `s` spells (`private-text`), or nil."
  ^PrivateKey [s]
  (when (string? s)
    (try
      (.generatePrivate (KeyFactory/getInstance "Ed25519")
                        (PKCS8EncodedKeySpec. (.decode (Base64/getDecoder) ^String s)))
      (catch Exception _ nil))))

(defn sign
  "Base64 of the Ed25519 signature of `k` over the UTF-8 bytes of `msg`."
  ^String [^PrivateKey k ^String msg]
  (let [s (Signature/getInstance "Ed25519")]
    (.initSign s k)
    (.update s (.getBytes msg StandardCharsets/UTF_8))
    (b64 (.sign s))))

(defn- nonce []
  (let [bs (byte-array 24)]
    (.nextBytes (SecureRandom.) bs)
    (b64url bs)))

;; ── the pairing code (R-1.28) ──────────────────────────────────────────

(def code-minutes
  "How long a pairing code works."
  15)

(def own-url
  "The url this engine answers at, which its pairing codes carry: the
  WAYMARK10_PUBLIC_URL setting. Without it a code carries no url, and the
  other engine's person writes `url` beside it."
  (delay (some-> (System/getenv "WAYMARK10_PUBLIC_URL") str/trim not-empty)))

(defn public-url-of
  "This engine's own address, for `m` an engine or a ctx: the :peering
  option's :public-url (two engines in one JVM, the tests), else
  WAYMARK10_PUBLIC_URL. nil when it has none: it pairs by code only."
  [m]
  (or (some-> (get-in m [:peering :public-url]) str str/trim not-empty)
      @own-url))

(defn address-of
  "The scheme, host and port of url `u` as one string, the port spelled
  out: what two addresses are compared by (R-1.30a). nil when `u` is not
  one."
  [u]
  (try
    (let [uri (URI. (str/trim (str u)))
          scheme (some-> (.getScheme uri) str/lower-case)
          host (some-> (.getHost uri) str/lower-case)
          port (let [p (.getPort uri)]
                 (if (neg? p) (case scheme "https" 443 "http" 80 -1) p))]
      (when (and scheme host (pos? (long port)))
        (str scheme "://" host ":" port)))
    (catch Exception _ nil)))

(defn same-address?
  "Do urls `a` and `b` name one address: scheme, host and port?"
  [a b]
  (let [x (address-of a)]
    (boolean (and x (= x (address-of b))))))

(def greet-hours
  "How long a row that pairs by address says hello before it stops."
  24)

(defn pairing-code
  "One base64url string: {v, url, peer, key, nonce, expires}."
  [{:keys [url peer key nonce expires]}]
  (b64url (.getBytes ^String (wire/write-json (cond-> {:v 1 :peer peer :key key
                                                       :nonce nonce :expires expires}
                                                url (assoc :url url)))
                     StandardCharsets/UTF_8)))

(defn read-code
  "What a pairing code holds, as {:url :peer :key :nonce :expires}, or
  nil when it is not one."
  [s]
  (when (string? s)
    (try
      (let [m (wire/read-json (String. (.decode (Base64/getUrlDecoder) (str/trim s))
                                       StandardCharsets/UTF_8))]
        (when (and (map? m)
                   (string? (:peer m)) (not (str/blank? (:peer m)))
                   (some? (relays/public-key (:key m)))
                   (string? (:nonce m))
                   (some? (instant-of (:expires m))))
          m))
      (catch Exception _ nil))))

(defn- now-of ^Instant [ctx]
  (or (instant-of (:now ctx)) (Instant/now)))

(defn current-code?
  "Is `code` (read) still before its expiry at `now`?"
  [code ^Instant now]
  (boolean (some-> (instant-of (:expires code)) (.isAfter now))))

(defn code-open?
  "Does peer `row` wait on a pairing code still before its expiry at
  `now`? The row keeps the code's nonce hash and its expiry, never the
  code (R-1.28)."
  [row ^Instant now]
  (let [d (:data row)]
    (boolean (and (some? (:pairing_nonce_hash d))
                  (some-> (instant-of (:pairing_expires_at d)) (.isAfter now))))))

(defn nonce-fits?
  "Is `nonce` the one whose hash peer `row` keeps? Constant time."
  [row nonce]
  (keys/equal? (keys/hash-b64 nonce) (get-in row [:data :pairing_nonce_hash])))

;; ── the dial ───────────────────────────────────────────────────────────

(defonce ^{:doc "Base url → ring handler: two engines in one JVM (the
  tests) reach each other through `waymark10.client`'s :handler
  transport instead of a socket."}
  handlers
  (atom {}))

(defn- base-path [url]
  (str/replace (str (.getPath (URI. (str url)))) #"/+$" ""))

(def ^:dynamic *send-ms*
  "How long one request to another engine waits for its answer."
  30000)

(defn send!
  "One request to the engine at `url`, signed by `k` as spec-relay.md § 2
  signs one → {:status :headers :body}, or {:status 0 :why} when it
  cannot be reached or gives no answer within `*send-ms*`. Each send
  opens its own client, so no pooled connection outlives a sleep, and
  closes it when the send ends, so no selector thread outlives the send."
  [url method path ^PrivateKey k body]
  (try
    (let [ts (str (.getEpochSecond (Instant/now)))
          msg (relays/signed-string method (str (base-path url) path) ts
                                    (.getBytes (str (or body "")) StandardCharsets/UTF_8))
          h (get @handlers url)
          session (client/connect url (cond-> {:timeout-ms *send-ms*} h (assoc :handler h)))]
      (try
        ((:request-fn session) {:method method :path path
                                :headers {"content-type" "application/json"
                                          "waymark-relay-timestamp" ts
                                          "waymark-relay-signature" (sign k msg)}
                                :body body})
        (finally (client/close! session))))
    (catch Exception e
      {:status 0 :why (or (ex-message e) (str e))})))

(defn ok? [resp]
  (<= 200 (long (or (:status resp) 0)) 299))

(defn why
  "What a refused dial says, in one clause."
  [resp]
  (or (:why resp)
      (some-> (try (wire/read-json (str (:body resp))) (catch Exception _ nil)) :detail str not-empty)
      (str "it answered " (:status resp))))

;; ── the guards ─────────────────────────────────────────────────────────

(def ^:private words
  "The texts of the parts `:outside-principal` expands (R-1.23c)."
  {:noun "peer"
   :actor {:id "waymark10-peers" :display "Peers"}
   :guards
   {:a-person-holds-it
    {:open "No door changes who the caller is: ask a person of the house."
     :explain "A peer is a person's to approve, pause, resume, restate, rotate, retire and restore; no agent and no peer moves one."}
    :a-person-or-their-agent-proposes
    {:open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
     :explain "A peer is proposed by a person, or by an agent for its person's tap; the call is held for that person."
     :refused "A peer is a person's to propose; an agent that acts for no person, and a peer, cannot propose one."}
    :a-person-or-their-agent-approves
    {:open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
     :explain "A peer is approved by a person, or by an agent for its person's tap. {shown}"
     :refused "A peer is a person's to approve; an agent that acts for no person, and a peer, cannot approve one."}
    :serve-scope-within-owner
    {:explain "The serve scope of this peer is wider than the grant of its owner; the owner cannot give more than the owner holds."
     :open "Make serve_scope narrower with restate, or ask an administrator to approve a peer with the audience engine."}}
   :doors
   {:approve {:display {:label "Approve" :style :primary :order 1
                        :description "Let the other engine act on this engine as this peer, with its serve scope"}
              :one-way "The approve makes the serve grant this peer wears; the way back is pause, or retire."}
    :pause   {:display {:label "Pause" :order 2
                        :description "Refuse its requests and stop the calls to it, until resume"}}
    :resume  {:display {:label "Resume" :order 3}}
    :restate {:display {:label "Restate" :order 4}}
    :retire  {:display {:label "Retire" :style :danger :order 9}
              :consequence "No request signed by this peer's key is accepted, its kinds and powers leave each discovery on this engine, and each scope entry that names them confers nothing until it is restored."}}
   :fields
   {:serve_grant  {:label "The serve grant"
                   :help "Made when a person approves it, to peer:<id>, from serve_scope. Engine-written."}
    :widened_by   {:label "What it asks anew"
                   :help "What a restate added to serve_scope that the serve grant does not admit; it waits for a new approve. Engine-written."}
    :created_by   {:label "Proposed by"
                   :help "Who made the row, a person or the agent that proposed it. Engine-written."}
    :allowed_by   {:label "Allowed by"
                   :help "The person whose tap ran an agent's held proposal. Engine-written."}
    :approved_by  {:label "Approved by"
                   :help "The person whose tap made its serve grant. Engine-written."}
    :paused_by    {:label "Paused by"
                   :help "Who paused it. When a manager who is not the owner paused it, only a manager can resume it. Engine-written."}}})

(def engine-actor
  "The system actor the engine writes a peer as: the pairing, a new key
  from the other engine, and the serve grant's accept."
  (op/engine-actor words))

(def principal-prefix "peer:")

(def ^:private a-person-holds-it
  (op/guard words :a-person-holds-it))

(def ^:private only-the-owner-restates
  ;; the owner rule of restate, for the doors of the ceiling (R-1.18j)
  (op/guard words :only-the-owner-restates))

(def ^:private plain-name #"[a-z0-9]+(?:_[a-z0-9]+)*")

(g/defguard a-peer-name-is-plain
  {:judges [:name]
   :reads [:domain]
   :vars [:detail]
   :explain "A peer's name is lowercase letters, digits and single underscores, at most 40, such as laptop, and no kind or active domain of this engine is named so: {detail}."
   :remedies [:peer/create]}
  [_row inp ctx]
  (let [nm (:name inp)
        kinds (when-some [rdefs (:rdefs ctx)]
                (into #{} (keep #(some-> (:kind %) name))
                      (try (rdefs) (catch Exception _ nil))))]
    (cond
      (nil? nm) (t/allow)

      (not (and (string? nm) (re-matches plain-name nm)))
      (t/deny {:vars {:detail (str "`" nm "` is not plain")}})

      (contains? kinds nm)
      (t/deny {:vars {:detail (str "`" nm "` is a kind of this engine")}})

      ;; R-1.2: the peer's side refuses; a domain's create reads no peer
      (when-some [fd (:find ctx)] (seq (fd :domain {:name nm :state "active"} {:limit 1})))
      (t/deny {:vars {:detail (str "`" nm "` is the name of the domain " nm " of this engine")}})

      :else (t/allow))))

(defn- url-fits? [u]
  (or (nil? u)
      (and (string? u)
           (or (some? (re-matches #"https://[^\s/]+(/[^\s]*)?" u))
               (some? (re-matches #"http://(localhost|127\.0\.0\.1)(:\d+)?(/[^\s]*)?" u))))))

(g/defguard a-peer-url-is-https
  {:judges [:url]
   :explain "A peer's url is https, or http://localhost or http://127.0.0.1 for two engines on one machine."
   :remedies [:peer/create]}
  [_row inp _ctx]
  (if (url-fits? (:url inp)) (t/allow) (t/deny)))

(defn- code-fits? [inp ctx]
  (let [s (:pairing_code inp)]
    (or (nil? s)
        (some-> (read-code s) (current-code? (now-of ctx))))))

(def ^:private code-explain
  "A pairing code is the one string the other engine showed, within 15 minutes of its making; this one does not read as one, or it has expired. Ask the other engine for a new one.")

(g/defguard a-pairing-code-is-current
  {:judges [:pairing_code]
   :explain code-explain
   :remedies [:peer/create]}
  [_row inp ctx]
  (if (code-fits? inp ctx) (t/allow) (t/deny)))

(g/defguard a-paired-code-is-current
  {:judges [:pairing_code]
   :explain code-explain
   :remedies [:peer/pair]}
  [_row inp ctx]
  (if (and (some? (:pairing_code inp)) (code-fits? inp ctx)) (t/allow) (t/deny)))

(g/defguard the-engine-writes-the-pairing
  {:reads [:principal]
   :hide true
   :explain "The engine writes what the other engine proved by its signature; nobody does by hand."}
  [_row _inp ctx]
  (if (= :system (get-in ctx [:principal :type])) (t/allow) (t/deny)))

;; ── the row's hand ─────────────────────────────────────────────────────

(defn- maker
  "The person whose hand makes a row: a person, or the one an agent acts
  for (R-1.4). nil for the engine."
  [ctx]
  (let [{:keys [type id acts-for]} (:principal ctx)]
    (cond
      (= :human type) (some-> id str not-empty)
      (= :agent type) (some-> acts-for str not-empty))))

(defn- keep-key!
  "The private half of `kp` into a new secret row, written as the
  secrets' engine actor → its id."
  [ctx row ^KeyPair kp]
  (let [sid (str (random-uuid))
        res ((:create ctx) :secret
             {:name (str "peer_" (:id row) "_" (subs sid 0 8))
              :value (private-text kp)
              :note (str "The private key this engine signs with for the peer "
                         (get-in row [:data :name]) ". The engine made it; it never leaves this row.")}
             {:as secrets/engine-actor :id sid})]
    (or (some-> (get-in res [:row :id]) str) sid)))

(defn- let-go!
  "Retire, as the secrets' engine actor, the secret row `sid` names once
  this row no longer refers to it (ticket a1a5a520): its value is
  cleared. Nothing when `sid` is empty, the row is gone or already
  retired, or the ctx has no write doors (a rehearsal)."
  [ctx sid]
  (when-some [sid (some-> sid str not-empty)]
    (when-some [invoke' (:invoke ctx)]
      (when (some-> ((:read ctx) :secret sid) :state name (= "active"))
        (invoke' :secret sid :retire {} {:as secrets/engine-actor})))))

(defn- own-private
  "The private key the row's `own_key` secret holds, or nil."
  [ctx row]
  (some-> (get-in row [:data :own_key]) str not-empty
          (as-> sid ((:read ctx) :secret sid))
          (get-in [:data :value])
          private-key))

(def ^:private shown-once
  "Shown one time: this engine keeps only its hash. It stays good for 15 minutes; a code that is lost is not shown again, so retire this peer and make a new one.")

(def ^:private no-own-url
  "This engine has no public url (WAYMARK10_PUBLIC_URL), so this code carries none: the person on the other engine must write this engine's url in the peer's url beside the code.")

(defn- with-code
  "The row with this engine's own pairing code, fresh (R-1.28): the row
  keeps the nonce's hash and the expiry, and the code rides the
  create's answer, one time. A code that carries no url says so in
  `url_note` (R-1.30d); `then` is one more sentence for the caller."
  ([row ctx] (with-code row ctx nil))
  ([row ctx then]
   (let [expires (str (.plus (now-of ctx) (Duration/ofMinutes code-minutes)))
         n (nonce)
         code (pairing-code {:url (public-url-of ctx) :peer (str (:id row))
                             :key (get-in row [:data :own_public_key])
                             :nonce n :expires expires})]
     (-> (update row :data assoc
                 :pairing_nonce_hash (keys/hash-b64 n)
                 :pairing_expires_at expires)
         (land/answer (cond-> {:pairing_code code :expires_at expires :note shown-once}
                        (nil? (public-url-of ctx)) (assoc :url_note no-own-url)
                        then (assoc :then then)))))))

(defn- take-code
  "What the other engine's code says, written: its key, its row, and its
  url when this row names none."
  [row code]
  (update row :data
          #(cond-> (assoc % :peer_public_key (:key code) :remote_id (str (:peer code)))
             (and (str/blank? (str (:url %))) (some? (:url code))) (assoc :url (:url code)))))

(defn- pair-path [row]
  (str "/api/-/peers/" (get-in row [:data :remote_id]) "/pair"))

(defn- tell-the-key!
  "POST this row's public key to the other engine's /pair, with the
  nonce of the code it showed, signed by `k` → the answer."
  [row code ^PrivateKey k]
  (if-some [url (some-> (get-in row [:data :url]) str not-empty)]
    (send! url :post (pair-path row) k
           (wire/write-json {:nonce (:nonce code)
                             :public_key (get-in row [:data :own_public_key])
                             :peer (str (:id row))}))
    {:status 0 :why "this row has no url"}))

(defn- paired [row ctx]
  (let [at (str (now-of ctx))]
    (update row :data #(-> (dissoc % :pairing_code :pairing_nonce_hash :pairing_expires_at)
                           (assoc :paired_at at :seen_at at :refused nil)))))

(defn- drop-standing-code
  "The peer kind's :data-migrate: a row made before the code was shown
  one time holds `pairing_code` raw, and loses it at start. Its pairing,
  if it had not completed, is made again from a new peer. Idempotent."
  [data]
  (dissoc data :pairing_code))

(defn star-with-actions?
  "Is this a `*` scope entry that names actions? A `*` entry reads every
  kind and gives no action (R-1.18)."
  [e]
  (and (= "*" (some-> (:kind e) name))
       (boolean (seq (:actions e)))))

(defn- acts-on-every-kind?
  "Does this serve scope, or one of these narrowings, hold a `*` entry
  with actions?"
  [serve-scope narrowings]
  (boolean (or (some star-with-actions? serve-scope)
               (some #(some star-with-actions? (:scope %)) narrowings))))

(def ^:private star-reads-only
  "A `*` entry in serve_scope or in a narrowing names actions, and it gives read only: it reads every kind and gives no action. Name the kind for an action, with restate.")

(defn- migrate-data
  "The peer kind's :data-migrate: drop a standing code, and a row whose
  serve scope or narrowing holds a `*` entry with actions, made before
  R-1.18 refused it, says in `refused` that it gives read only. The
  grant reads a `*` entry as read only at judgment. Idempotent."
  [data]
  (cond-> (drop-standing-code data)
    (acts-on-every-kind? (:serve_scope data) (:narrowings data))
    (assoc :refused star-reads-only)))

(defn- url-of
  "The row's url, trimmed, or nil."
  [row]
  (some-> (get-in row [:data :url]) str str/trim not-empty))

(defn- greet-until
  "When a row that starts to pair by address now stops saying hello."
  [ctx]
  (str (.plus (now-of ctx) (Duration/ofHours greet-hours))))

(defn- greeting
  "Row `row` set to pair by address (R-1.30a): it says hello to its url
  each minute for `greet-hours`, and `refused` says so."
  [row ctx]
  (update row :data assoc
          :own_url (public-url-of ctx)
          :greet_until (greet-until ctx)
          :refused (str "This engine says hello to " (url-of row)
                        " within a minute, and each minute for " greet-hours
                        " hours, until that engine answers; a person there makes a peer with the url "
                        (public-url-of ctx) ".")))

(defn mend-pairing
  "The two ways to mend the pairing of a row that is not paired and holds
  a code of its own (R-1.30), for an engine whose address is `me`: that
  address written on the row of the other engine, or this row's code
  given there with pair."
  [me]
  (if me
    (str "Write the address of this engine (" me ") on the row of the other engine, or give this row's pairing code to the other engine with pair.")
    "Give this row's pairing code to the other engine with pair."))

(defn- code-without-url
  "What a create whose code and form name no url says (R-1.30d)."
  [ctx]
  (str "The code carries no url and this row names none, so this engine could not tell the other engine its key. Write the other engine's url on this row with restate"
       (if-some [me (public-url-of ctx)]
         (str ", and the address of this engine (" me ") on the row of the other engine; or give this row's pairing code to the other engine with pair.")
         ", or give this row's pairing code to the other engine with pair.")))

(defn- born
  "The peer's own birth step, after the expansion's: the owner, its key
  pair, and the pairing — the code it was given told to the engine that
  made it, or a code of its own to show (R-1.27 to R-1.30)."
  [row ctx]
  (let [code (read-code (get-in row [:data :pairing_code]))
        row (cond-> (update row :data #(-> (dissoc % :pairing_code)
                                           (update :audience (fnil identity "owner"))))
              (maker ctx) (assoc-in [:data :owner] (maker ctx))
              ;; R-1.18i: the ceiling a create carries is its person's; on
              ;; the replay of a held create, the person whose Allow ran it
              (seq (get-in row [:data :ask_ceiling]))
              (update :data assoc
                      :ceiling_by (or (some-> (get-in row [:data :allowed_by]) str not-empty)
                                      (maker ctx))
                      :ceiling_at (str (now-of ctx))))]
    (if-not (:create ctx)
      row
      (let [kp (new-key-pair)
            row (update row :data assoc
                        :own_key (keep-key! ctx row kp)
                        :own_public_key (raw-public kp))]
        (cond
          ;; R-1.30a: both engines have an address, and the person wrote
          ;; the other's; the hellos of peering/address pair the two
          (and (nil? code) (url-of row) (public-url-of ctx))
          ;; the create with that url on it is the approve (R-1.30c)
          (assoc-in (greeting row ctx) [:data :create_approves] true)

          (nil? code)
          (with-code row ctx)

          ;; R-1.30d: neither the code nor the form names the url
          (nil? (url-of (take-code row code)))
          (let [said (code-without-url ctx)]
            (-> (with-code (take-code row code) ctx said)
                (assoc-in [:data :refused] said)))

          :else
          (let [row (take-code row code)
                resp (tell-the-key! row code (.getPrivate kp))]
            (if (ok? resp)
              (paired row ctx)
              ;; a code that did not complete: the row pairs by address
              ;; when this engine has one (R-1.30)
              (let [me (public-url-of ctx)]
                (cond-> (-> (with-code row ctx)
                            (assoc-in [:data :refused]
                                      (str "The engine that made the code did not take this one's key ("
                                           (why resp) "). " (mend-pairing me))))
                  me (assoc-in [:data :greet_until] (greet-until ctx)))))))))))

;; ── a changed url (R-1.18a) ────────────────────────────────────────────

(def ^:private url-said
  "How the sentence of a changed url opens, so a signed answer knows to
  clear it."
  "The url is now ")

(defn- url-unanswered
  "What `refused` says while the engine at a changed url has not
  answered with this peer's key (R-1.18a)."
  ([url] (url-unanswered url nil))
  ([url why]
   (str url-said url ", and the engine there has not answered with this peer's key"
        (when why (str " (" why ")"))
        "; this engine dials it, and the link reads connected at its first signed answer.")))

(defn url-unproven?
  "Does peer `row` wait for the first signed answer at a url a restate
  changed? True while `refused` holds that sentence."
  [row]
  (let [d (:data row)]
    (boolean (and (some? (:url_changed_at d))
                  (str/starts-with? (str (:refused d)) url-said)))))

(def dial-refused-stem
  "How the `refused` sentence of a failed dial (R-2.11) begins."
  "The other engine did not take this one's call (")

(defn dial-refusal
  "What `refused` says when a dial of peer `row` was refused (R-2.11):
  at a changed url not yet proven, that the engine there did not answer
  with this peer's key (R-1.18a)."
  [row resp]
  (cond
    (url-unproven? row) (url-unanswered (url-of row) (why resp))
    ;; not paired: what it waits for stays (R-1.30)
    (and (nil? (get-in row [:data :paired_at])) (some-> (get-in row [:data :refused]) str not-empty))
    (str (get-in row [:data :refused]))
    :else (str dial-refused-stem (why resp) ").")))

(defn- url-restated
  "The peer's step after its `restate` (R-1.18a), given the row before
  and the row the restate made. A changed url is recorded with when and
  who. On a paired row the keys stay, so no second proof is asked: the
  link reads never until the engine at the new url answers signed, and
  `refused` says so until then. On a row not paired, on an engine with
  a public address, the new url starts the pairing by address
  (R-1.30a), as a create with a url does, also when it holds a key from
  a code that did not complete (R-1.30)."
  [before row ctx]
  (let [url (url-of row)]
    (if (= url (url-of before))
      row
      (let [row (update row :data assoc
                        :url_changed_at (str (now-of ctx))
                        :url_changed_by (maker ctx)
                        ;; a url written later is no approve (R-1.30c)
                        :create_approves nil)]
        (cond
          (nil? url) row

          (some? (get-in row [:data :paired_at]))
          (update row :data assoc :seen_at nil :refused (url-unanswered url))

          ;; not paired, also after a code that did not complete (R-1.30)
          (public-url-of ctx) (greeting row ctx)

          (some? (get-in row [:data :peer_public_key]))
          (update row :data assoc :seen_at nil :refused (url-unanswered url))

          :else row)))))

(defhandler pair-with [row inp ctx]
  ;; R-1.30: the code the other engine showed, given here by a person
  (let [code (read-code (:pairing_code inp))
        row (take-code row code)
        k (when (:create ctx) (own-private ctx row))
        resp (when k (tell-the-key! row code k))]
    (cond-> (paired row ctx)
      (and resp (not (ok? resp)))
      (update :data assoc :seen_at nil
              :refused (str "The other engine's key is written, and it did not hear this one's ("
                            (why resp) "); it learns it from this engine's first signed request.")))))

(defhandler take-the-pairing [row inp ctx]
  (-> (update row :data merge (select-keys inp [:peer_public_key :remote_id :paired_by]))
      (paired ctx)))

(defn approver-of
  "The person whose create stands for the approve of a row paired by
  address (R-1.30c): who allowed an agent's proposal, else its owner."
  [row]
  (let [d (:data row)]
    (or (some-> (:allowed_by d) str not-empty)
        (some-> (:owner d) str not-empty))))

(g/defguard an-address-pairing-is-its-approve
  {:reads [:principal :grant :member :domain]
   :hide true
   :explain "The engine makes the serve grant of a peer paired by address with serve on, for the person whose create stood for the approve and within what that person holds (R-1.30c). A peer with the audience engine that a person who is not a manager made, a restate that widened serve_scope, and a row made with a code or with no url, wait for an approve."}
  [row _inp ctx]
  (let [d (:data row)
        person (approver-of row)]
    (if (and (= :system (get-in ctx [:principal :type]))
             (= "address" (some-> (:paired_by d) str))
             (true? (:create_approves d))
             (true? (:serve d))
             (empty? (:widened_by d))
             (some? person)
             (if (= "engine" (some-> (:audience d) name))
               (op/manager-person? person ctx)
               (op/within-the-person? row :serve_scope person ctx)))
      (t/allow)
      (t/deny))))

(defhandler admit-by-address [row _inp ctx]
  ;; R-1.30c: the grant approve would make, offered and accepted by the
  ;; engine (a handler never writes as a person), and stamped with the
  ;; person whose create stood for the approve
  (if-not (:create ctx)
    row
    (let [d (:data row)
          person (approver-of row)
          wanted (not-empty (:serve_scope d))
          res ((:create ctx) :grant
               (cond-> {:audience (op/principal-id principal-prefix row)}
                 wanted (assoc :scope (grants/merge-scope wanted)))
               {:as engine-actor})
          gid (str (get-in res [:row :id]))]
      ((:invoke ctx) :grant gid :accept {} {:as engine-actor})
      (update row :data assoc :serve_grant gid :approved_by person :widened_by nil))))

;; ── the ask of the other engine (R-1.18b to R-1.18h) ────────────────────

(defn- wants-restated
  "A changed `wants` is sent again: it reads `sent` until the other
  engine answers (R-1.18c), and `wants_at` says since when (R-2.15)."
  [before row ctx]
  (if (= (get-in before [:data :wants]) (get-in row [:data :wants]))
    row
    (let [sent? (seq (get-in row [:data :wants]))]
      (update row :data assoc
              :wants_state (when sent? "sent")
              :wants_at (when sent? (str (now-of ctx)))
              :wants_hash nil))))

(defn- same-scope? [a b]
  (let [norm (fn [s] (set (map (fn [{k :kind ds :actions}] [(some-> k name) (set (map name ds))]) s)))]
    (= (norm a) (norm b))))

(defn- ask-allowed
  "The owner's restate to exactly what the other engine asked (the Allow
  of its held ask, or the owner's own restate): the person who taps is
  the approver, within what they hold, so the serve grant is made at
  once and the row stays live, for kinds and power tokens alike (R-1.18d)."
  [row ctx]
  (let [d (:data row)
        person (maker ctx)]
    (if (and (:create ctx)
             (= "proposed" (some-> (:state row) name))
             (true? (:serve d))
             (seq (:asked_scope d))
             (same-scope? (:serve_scope d) (:asked_scope d))
             (some? person)
             (= (str person) (some-> (:owner d) str))
             (not= "engine" (some-> (:audience d) name))
             (some? (:peer_public_key d))
             (ceiling/allowed-within? row person ctx))
      (let [gid (op/regrant-to! principal-prefix :serve_grant engine-actor row (vec (:serve_scope d)) ctx)]
        (-> (update row :data assoc :serve_grant gid :approved_by (str person) :widened_by nil)
            (assoc :state :live)))
      row)))

(defn- ceiling-written
  "Who wrote the ceiling, and when (R-1.18i): the person whose hand
  makes this move."
  [row ctx]
  (update row :data assoc :ceiling_by (maker ctx) :ceiling_at (str (now-of ctx))))

(defn- ceiling-restated
  "A restate that changes `ask_ceiling` writes `ceiling_by` and
  `ceiling_at` (R-1.18i). It leaves serve_scope and the serve grant as
  they are: the ceiling limits the next ask only (R-1.18l)."
  [before row ctx]
  (if (= (get-in before [:data :ask_ceiling]) (get-in row [:data :ask_ceiling]))
    row
    (ceiling-written row ctx)))

(defn- after-restate
  "The peer's step after its `restate`: the url (R-1.18a), then the
  wants it sends (R-1.18c), then the ceiling (R-1.18i), then the ask its
  owner allowed (R-1.18d)."
  [before row ctx]
  (ask-allowed (ceiling-restated before (wants-restated before (url-restated before row ctx) ctx) ctx)
               ctx))

(defhandler ceiling-opened [row _inp ctx]
  ;; R-1.18j: each kind of this engine, with each of its actions
  (ceiling-written (assoc-in row [:data :ask_ceiling_all] true) ctx))

(defhandler ceiling-closed [row _inp ctx]
  ;; R-1.18j, R-1.18l: back to the list; what was given stays
  (ceiling-written (assoc-in row [:data :ask_ceiling_all] false) ctx))

(defhandler give-itself [row inp ctx]
  ;; R-1.18k: an ask within the ceiling a person wrote applies with no
  ;; tap, and that person is its approver
  (let [wanted (vec (:serve_scope inp))]
    (cond-> (update row :data assoc :serve true :serve_scope wanted :widened_by nil
                    :approved_by (some-> (get-in row [:data :ceiling_by]) str not-empty))
      (:create ctx)
      (assoc-in [:data :serve_grant]
                (op/regrant-to! principal-prefix :serve_grant engine-actor row wanted ctx)))))

(defhandler want-these [row inp ctx]
  ;; R-1.18m: `wants` alone, and the ask goes on the wire each time the
  ;; door runs, also when the list is equal to the stored one (R-1.18c);
  ;; `wants_at` says when it went (R-2.15)
  (let [wants (vec (:wants inp))]
    (update row :data assoc :wants wants
            :wants_state (when (seq wants) "sent")
            :wants_at (when (seq wants) (str (now-of ctx)))
            :wants_hash nil)))

(defhandler give-back [row inp ctx]
  ;; R-1.18d: the other engine asked for less; the grant narrows with no tap
  (let [wanted (vec (:serve_scope inp))]
    (cond-> (update row :data assoc :serve_scope wanted :widened_by nil)
      (:create ctx)
      (assoc-in [:data :serve_grant]
                (op/regrant-to! principal-prefix :serve_grant engine-actor row wanted ctx)))))

(def previous-key-hours
  "How long the key a rotate replaced is still accepted."
  24)

(def rotate-retry-seconds
  "How often a pending rotate is sent again while the other engine is away."
  300)

(def rotate-days
  "How long a pending rotate waits for the other engine before it lapses."
  7)

(defn rotate-signed
  "The string the old key signs in a rotate message: the new public key
  and its nonce."
  [public-key n]
  (str "waymark-rotate\n" public-key "\n" n))

(defn- lapsed?
  "Has the rotate pending on `d` waited `rotate-days` at `now`?"
  [d ^Instant now]
  (let [since (instant-of (:pending_since d))]
    (boolean (and since (not (.isAfter (.plus ^Instant since (Duration/ofDays rotate-days)) now))))))

(def ^:private no-pending
  {:pending_key nil :pending_public_key nil :pending_nonce nil :pending_since nil})

(defhandler take-the-new-key [row inp ctx]
  (update row :data assoc
          :previous_peer_key (get-in row [:data :peer_public_key])
          :previous_peer_key_until (str (.plus (now-of ctx) (Duration/ofHours previous-key-hours)))
          :peer_public_key (:peer_public_key inp)))

(defhandler take-the-surface [row inp ctx]
  ;; R-4.11: a changed surface, judged by peer-surface/publish!
  (update row :data assoc
          :surface (:surface inp)
          :surface_hash (:surface_hash inp)
          :surface_at (str (now-of ctx))
          :refused nil))

(defn- refuse! [sentence]
  (throw (p/problem :invalid 422 "Not rotated" {:detail sentence})))

(defn- promote
  "The pending key becomes `own_key`, and the one it replaces
  `previous_key`: the other engine took it at `at`. The key that was
  `previous_key` until now is named by nothing, so its secret retires."
  [ctx row at]
  (let [d (:data row)]
    (when-not (= (str (:previous_key d)) (str (:own_key d)))
      (let-go! ctx (:previous_key d)))
    (update row :data #(-> (merge % no-pending)
                           (assoc :previous_key (:own_key d)
                                  :own_key (:pending_key d)
                                  :own_public_key (:pending_public_key d)
                                  :rotated_at at :seen_at at :refused nil)))))

(defhandler rotate-key [row _inp ctx]
  ;; R-1.31: the new key waits on the row as pending, and the old key
  ;; signs, until the other engine takes it: a PUT now when the row has
  ;; a url, else the answer to that engine's next long poll; the sweep
  ;; sends it again, and lapses it after 7 days
  (if-not (:create ctx)
    row
    (let [d (:data row)
          url (some-> (:url d) str not-empty)
          old (own-private ctx row)]
      (when (some-> (:pending_key d) str not-empty)
        (refuse! (str "A rotate already waits for the other engine; it completes when that engine takes the new key, or lapses "
                      rotate-days " days after it was made.")))
      (when-not (and old (some-> (:remote_id d) str not-empty))
        (refuse! "This peer is not paired yet, so the other engine knows no key to replace; pair it first."))
      (let [kp (new-key-pair)
            n (nonce)
            at (str (now-of ctx))
            row (update row :data assoc
                        :pending_key (keep-key! ctx row kp)
                        :pending_public_key (raw-public kp)
                        :pending_nonce n
                        :pending_since at)]
        (if-not url
          row
          (let [resp (send! url :put (str "/api/-/peers/" (:remote_id d) "/key") old
                            (wire/write-json {:public_key (raw-public kp) :nonce n
                                              :proof (sign (.getPrivate kp) n)}))]
            (if (ok? resp) (promote ctx row at) row)))))))

(defhandler take-the-rotate [row inp ctx]
  ;; the other engine took the pending key: its PUT answered, or its
  ;; long poll confirmed the nonce
  (if (and (some? (:nonce inp)) (= (:nonce inp) (get-in row [:data :pending_nonce])))
    (promote ctx row (str (now-of ctx)))
    row))

(defhandler lapse-the-rotate [row _inp ctx]
  (if-not (lapsed? (:data row) (now-of ctx))
    row
    (do
     (let-go! ctx (get-in row [:data :pending_key]))
     (update row :data #(assoc (merge % no-pending)
                              :refused (str "The other engine did not take the new key in " rotate-days
                                            " days, so this engine dropped it; the old key still signs. Pair again, or rotate again."))))))

;; ── the kind ───────────────────────────────────────────────────────────

(def unanswered-calls
  "How many calls forwarded through the long poll time out in a row,
  the peer's polls still arriving, before its row says so (R-2.14)."
  3)

(def wants-unanswered-minutes
  "How long an ask may read `sent`, the peer's polls arriving, before
  its row says so (R-2.15)."
  10)

(defn- older-said
  "Why a peer may not answer (R-2.16): the long poll, its `wants` and the
  ask all run at protocol 1, the only protocol a publication is taken at
  (R-4.1), so no peer published a protocol older than they need, and
  the sentence names the version alone."
  [_d]
  "it may run an older version.")

(defn- unanswering-stem
  "The words every R-2.14 sentence opens with, whatever the version that
  wrote it put after them."
  [d]
  (str (:name d) " polls this engine but does not answer the calls it is given"))

(defn- unanswering-lead [d]
  (str (unanswering-stem d) ": "))

(defn unanswering-told?
  "R-2.14: does peer data `d` still tell a run of timeouts, in its
  `unanswered_since` or in its sentence?"
  [d]
  (boolean (or (:unanswered_since d)
               (str/starts-with? (str (:refused d)) (unanswering-stem d)))))

(defn unanswering-sentence
  "R-2.14: what the row of a peer that polls and answers no call says,
  when the last `n` calls timed out and a poll was handed `handed` of
  them: put on the queue and taken by no poll, or handed to its poll
  and not answered."
  [d n handed]
  (let [n (long n) handed (long handed)]
    (str (unanswering-lead d)
         (cond
           (zero? handed) (str "the last " n " calls were put on the queue and no poll took them.")
           (= n handed) (str "the last " n " calls were handed to its poll and not answered; " (older-said d))
           :else (str "of the last " n " calls, " handed " were handed to its poll and not answered, "
                      "and the rest were put on the queue and no poll took them.")))))

(defn wants-unanswered-sentence
  "R-2.15: what the row of a peer that left this engine's ask unanswered says."
  [d]
  (str (:name d) " has not answered what this engine asked of it; " (older-said d)))

(defn wants-unanswered?
  "R-2.15: has peer `row`'s ask read `sent` for more than
  `wants-unanswered-minutes` at `now`?"
  [row now]
  (let [d (:data row)
        at (instant-of (:wants_at d))
        now (or (instant-of now) (Instant/now))]
    (boolean (and (= "sent" (:wants_state d)) at
                  (.isBefore ^Instant at (.minusSeconds ^Instant now (* 60 (long wants-unanswered-minutes))))))))

(defn link-of
  "Whether peer `row` is on at `at`: connected, away or never, in the
  words and thresholds of the relay (R-1.6); unanswering while it polls
  and the calls it is given time out (R-2.14)."
  [row at]
  (let [l (relays/relay-of row at)]
    (if (and (= "connected" l) (some? (get-in row [:data :unanswered_since])))
      "unanswering"
      l)))

(defn- link-field [row ctx]
  (link-of row (:now ctx)))

(defn unpublished
  "R-4.7: what a peer that mounts here and has published nothing yet
  says, on its page and at its mount in place of a kind that does not
  exist; nil when it holds a publication or does not mount."
  [row]
  (let [d (:data row)]
    (when (and (true? (:mount d))
               (contains? #{"live" "paused"} (some-> (:state row) name))
               (nil? (some-> (:surface d) str not-empty)))
      (str "The peer " (:name d) " has published nothing to this engine yet: "
           "its engine does not serve this one, or its serve part waits for an approve there."))))

(defn- unpublished-field [row _ctx]
  (unpublished row))

(defn- scope-line [{k :kind ds :actions}]
  (str (some-> k name) (when (seq ds) (str " " (str/join "/" (map name ds))))))

(defn- approve-shown
  "What a held approve says: \"Approve peer <name> (<url>, or no url): it
  acts on this engine as peer:<id>, with <serve_scope>.\""
  [row _ctx]
  (let [d (:data row)]
    (str "Approve peer " (or (some-> (:name d) str not-empty) (:id row))
         " (" (or (some-> (:url d) str not-empty) "no url") ")"
         ": it acts on this engine as " principal-prefix (:id row)
         (if (:serve d)
           (str ", with " (or (some->> (not-empty (:serve_scope d)) (map scope-line) (str/join "; "))
                              "no scope"))
           ", with no serve part")
         ".")))

;; ── the peer rules (R-10.7) ────────────────────────────────────────────

(defn- retired? [row]
  (= "retired" (some-> (:state row) name)))

(defn- standing
  "The peers whose data holds `where` and that are not retired, the row
  `except` aside. Empty for a ctx with no :find hook."
  [ctx where except]
  (if-some [fd (:find ctx)]
    (into [] (remove #(or (retired? %) (= (str except) (str (:id %)))))
          (fd :peer where {:limit 10000}))
    []))

(defn- limit-of
  "An engine opt under `:peering`, as `:members` is read: a person reads
  them as `peering.per_member` and `peering.engine_limit`."
  [ctx k default]
  (let [v (get-in ctx [:peering k])]
    (if (nat-int? v) v default)))

(defn- owner-of
  "The owner of the row this move brings in: its own, or the hand that
  makes it (R-1.4)."
  [row ctx]
  (or (some-> (get-in row [:data :owner]) str not-empty) (maker ctx)))

(defn- arriving
  "The value of `k` the row has when this move brings it into a count:
  the input's, or the row's own on a create and a restore. nil for a
  restate whose input does not name `k`."
  [row inp k]
  (cond
    (contains? inp k) (get inp k)
    (or (nil? (:state row)) (retired? row)) (get-in row [:data k])))

(defn- kind-names [ctx]
  (when-some [rdefs (:rdefs ctx)]
    (into #{} (keep #(some-> (:kind %) name))
          (try (rdefs) (catch Exception _ nil)))))

(defn- name-in-use?
  "Is `nm` the name of a kind or a domain of this engine (R-3.4, R-1.2),
  or of a peer of any member that is not retired, the row `except`
  aside (D-16)?"
  [ctx kinds nm except]
  (boolean
   (or (contains? kinds nm)
       (when-some [fd (:find ctx)] (seq (fd :domain {:name nm} {:limit 1})))
       (seq (standing ctx {:name nm} except)))))

(defn- free-name
  "The name a refusal offers: `{handle}_{name}`, the owner's handle in
  lowercase; or, when that cannot be, `{name}_{k}` with the smallest k
  from 2 that is free."
  [ctx kinds nm owner except]
  (let [free? #(not (name-in-use? ctx kinds % except))
        member (when owner
                 (or (when-some [rd (:read ctx)] (rd :member owner))
                     (when-some [fd (:find ctx)] (first (fd :member {:subject owner} {:limit 1})))))
        handle (some-> (get-in member [:data :handle]) str str/lower-case)
        mine (when (and handle (re-matches plain-name handle)) (str handle "_" nm))]
    (if (and mine (<= (count mine) 40) (free? mine))
      mine
      (first (filter free? (map #(str nm "_" %) (range 2 1000)))))))

(g/defguard peer-name-is-free
  {:reads [:principal :storage]
   :vars [:name :suggestion]
   :explain "The name `{name}` is in use on this engine. Try `{suggestion}`."
   :remedies [:peer/create]}
  [row inp ctx]
  (let [nm (some-> (arriving row inp :name) str not-empty)
        kinds (kind-names ctx)]
    (if (and nm (name-in-use? ctx kinds nm (:id row)))
      (t/deny {:vars {:name nm
                      :suggestion (free-name ctx kinds nm (owner-of row ctx) (:id row))}})
      (t/allow))))

(g/defguard peer-limit-for-the-member
  {:reads [:principal :storage]
   :vars [:n :limit]
   :explain "You have {n} peers that are not retired. This engine permits {limit} for each member. Retire one, or ask the operator of this engine to change `peering.per_member`."
   :remedies [:peer/retire]}
  [row inp ctx]
  (let [owner (owner-of row ctx)
        limit (limit-of ctx :per-member 5)
        n (when (and owner (= "owner" (or (some-> (arriving row inp :audience) name) "owner")))
            (count (standing ctx {:owner owner :audience "owner"} (:id row))))]
    (if (and n (>= n limit))
      (t/deny {:vars {:n n :limit limit}})
      (t/allow))))

(g/defguard peer-limit-for-the-engine
  {:reads [:principal :storage]
   :vars [:n :limit]
   :explain "This engine has {n} peers with `audience: engine`. It permits {limit}. Retire one, or ask the operator of this engine to change `peering.engine_limit`."
   :remedies [:peer/retire]}
  [row inp ctx]
  (let [limit (limit-of ctx :engine-limit 20)
        n (when (= "engine" (some-> (arriving row inp :audience) name))
            (count (standing ctx {:audience "engine"} (:id row))))]
    (if (and n (>= n limit))
      (t/deny {:vars {:n n :limit limit}})
      (t/allow))))

(defn- restated
  "The value of `k` the row has after this restate: the input's, when it
  names `k`, or the row's own."
  [row inp k]
  (if (contains? inp k) (get inp k) (get-in row [:data k])))

(g/defguard narrowings-within-serve-scope
  {:judges [:narrowings :serve_scope]
   :vars [:caller]
   :explain "The narrowing on `{caller}` is wider than serve_scope. A narrowing never widens what this peer may do here."
   :open "Make that narrowing's scope narrower, or serve_scope wider with restate."}
  [row inp ctx]
  ;; R-14.31: each scope within serve_scope, so a change of narrowings
  ;; never asks for a new approve; a `*` entry is judged as the kinds it
  ;; reads, so a narrowing may name one of them
  (let [held (grants/expand-every-kind (some-> (:rdefs ctx) (apply []))
                                       (vec (restated row inp :serve_scope)))]
    (if-some [wide (some #(when (op/scope-beyond (vec (:scope %)) [held]) %)
                         (restated row inp :narrowings))]
      (t/deny {:vars {:caller (str (:caller wide))}})
      (t/allow))))

(g/defguard wants-needs-mount
  ;; it grades mount against wants: `wants` is the other engine's names,
  ;; which no schema here can publish (R-1.18g), so mount is the field
  ;; it judges
  {:judges [:mount]
   :explain "wants names what this engine asks of the other engine, and it needs mount on."
   :open "Turn mount on, or leave wants empty."}
  [row inp _ctx]
  ;; R-1.18b: the mounting engine is the one that asks
  (if (and (seq (restated row inp :wants)) (not (true? (restated row inp :mount))))
    (t/deny)
    (t/allow)))

(g/defguard a-want-needs-mount
  ;; wants-needs-mount for the door `want` (R-1.18m), whose input holds
  ;; no mount: it reads the row's
  {:needs-input true
   :explain "wants names what this engine asks of the other engine, and it needs mount on."
   :open "Turn mount on with restate, or leave wants empty."}
  [row inp _ctx]
  (if (and (seq (:wants inp)) (not (true? (get-in row [:data :mount]))))
    (t/deny)
    (t/allow)))

(defn gives-an-ask?
  "Does this scope entry give approval_request create?"
  [{k :kind ds :actions}]
  (and (= "approval_request" (some-> k name))
       (boolean (some #(= "create" (some-> % name)) ds))))

(g/defguard a-serve-scope-gives-no-ask
  {:judges [:serve_scope]
   :explain "serve_scope names approval_request create. A peer has no use for it: it cannot ask to widen its own serve grant, and the owner of the peer changes the serve scope with restate."
   :open "Take approval_request create out of serve_scope."}
  [row inp _ctx]
  ;; R-1.18: the serve scope changes only by a person's restate, so a
  ;; peer is never given the door that asks for more
  (if (some gives-an-ask? (restated row inp :serve_scope))
    (t/deny)
    (t/allow)))

(defn- want-entry [e]
  [(some-> (:kind e) name) (set (map name (:actions e)))])

(defn wants-beyond
  "The parts of `wants` that ask for more than `stored` (R-1.18m): each
  entry whose kind no stored entry names, and each action no stored
  entry of its kind holds, as {:kind :actions}. Empty when `wants` is
  narrower than or equal to `stored`."
  [stored wants]
  (let [held (reduce (fn [m e] (let [[k ds] (want-entry e)] (update m k (fnil into #{}) ds)))
                     {} stored)]
    (into []
          (keep (fn [e]
                  (let [[k ds] (want-entry e)]
                    (if-some [have (get held k)]
                      (when-some [more (not-empty (remove have ds))]
                        {:kind k :actions (vec (sort more))})
                      {:kind k :actions (vec (sort ds))}))))
          wants)))

(defn- want-shown
  "The held call's sentence: what a wider `want` asks anew."
  [row inp]
  (str "Ask " (get-in row [:data :name]) " for more: "
       (str/join ", " (map (fn [{:keys [kind actions]}]
                             (if (seq actions) (str kind " (" (str/join ", " actions) ")") kind))
                           (wants-beyond (get-in row [:data :wants]) (:wants inp))))
       "."))

(g/defguard a-want-names-what-it-asks-with
  {:needs-input true
   :vars [:why]
   :explain "{why}"
   :open "Name only the kinds, the actions and the power tokens of the ask list of the other engine, as the surface on this row shows them (R-1.18g, R-1.18o)."}
  [row inp _ctx]
  ;; R-1.18n: before any held call waits on the owner's tap
  (if-some [why (ask-names/refusal row (:wants inp))]
    (t/deny {:vars {:why why} :evidence {:refused why}})
    (t/allow)))

(def ^:private want-refused
  "A peer's wants are changed by its owner, or by an agent that acts for its owner; a manager who is not the owner, an agent that acts for another person, and a peer or an integration cannot change them.")

(g/defguard a-wider-want-is-the-owners
  {:hold true
   :reads [:principal :within]
   :needs-input true
   :vars [:shown]
   :explain "A wider want is a wider ask of the other engine, and it is the owner's to make; the call is held for the owner's tap. {shown}"
   :open "No door clears this one. An agent's wider want waits as a held_call for the owner's tap, and the owner's Allow runs it exactly as written. A narrower want runs at once."
   :refused want-refused}
  [row inp ctx]
  ;; R-1.18m: the owner, or an agent that acts for the owner; a
  ;; narrower or equal list runs at once, a wider one waits on the owner
  (let [p (:principal ctx)
        owner' (some-> (get-in row [:data :owner]) str not-empty)
        refuse #(t/deny {:vars {:shown ""} :evidence {:refused want-refused}})]
    (cond
      (nil? owner') (refuse)
      (op/outside-principal? p) (refuse)
      (= :human (:type p)) (if (= owner' (some-> (:id p) str)) (t/allow) (refuse))
      (not= :agent (:type p)) (refuse)
      (holds/approved-hold? ctx :peer :want (:id row)) (t/allow)
      (not (contains? (owner/people-of {:principal p}) owner')) (refuse)
      (empty? (wants-beyond (get-in row [:data :wants]) (:wants inp))) (t/allow)
      :else (let [s (want-shown row inp)]
              (t/deny {:vars {:shown s} :evidence {:shown s}})))))

(g/defguard a-star-entry-reads-only
  {:judges [:serve_scope]
   :explain "A `*` entry in serve_scope names actions. A `*` entry reads every kind and gives no action."
   :open "Name the kind for an action, or leave the actions of the `*` entry empty."}
  [row inp _ctx]
  ;; R-1.18: strict, as the help of a scope entry says
  (if (acts-on-every-kind? (restated row inp :serve_scope) nil)
    (t/deny)
    (t/allow)))

(g/defguard a-star-narrowing-reads-only
  {:judges [:narrowings]
   :explain "A `*` entry in a narrowing names actions. A `*` entry reads every kind and gives no action."
   :open "Name the kind for an action, or leave the actions of the `*` entry empty."}
  [row inp _ctx]
  ;; R-1.18: a narrowing is written only by restate
  (if (acts-on-every-kind? nil (restated row inp :narrowings))
    (t/deny)
    (t/allow)))

(g/defguard a-ceiling-reads-only
  {:judges [:ask_ceiling]
   :explain "A `*` entry in ask_ceiling names actions. A `*` entry reads every kind and gives no action."
   :open "Name the kind for an action, or leave the actions of the `*` entry empty."}
  [row inp _ctx]
  ;; R-1.18i: the ceiling is judged as serve_scope is
  (if (some star-with-actions? (restated row inp :ask_ceiling))
    (t/deny)
    (t/allow)))

(g/defguard a-ceiling-gives-no-ask
  {:judges [:ask_ceiling]
   :explain "ask_ceiling names approval_request create. A peer cannot ask to widen its own serve grant, so no ceiling gives it that door."
   :open "Take approval_request create out of ask_ceiling."}
  [row inp _ctx]
  (if (some gives-an-ask? (restated row inp :ask_ceiling))
    (t/deny)
    (t/allow)))

(g/defguard a-ceiling-names-real-kinds
  {:judges [:ask_ceiling]
   :reads [:services]
   :vars [:kind]
   :explain "ask_ceiling names {kind}, and this engine has no such kind or action to serve."
   :open "Name a kind of this engine, with actions it has."}
  [row inp ctx]
  (if-some [names-of (:action-names ctx)]
    (if-some [bad (some (fn [e]
                          (let [k (some-> (:kind e) name)]
                            (cond
                              (= "*" k) nil

                              (str/includes? (str k) ".") (ceiling/power-refused ctx e)

                              :else
                              (if-some [known (names-of k)]
                                (let [known (set (map name known))]
                                  (some #(when-not (known (name %)) (str k " " (name %))) (:actions e)))
                                k))))
                        (restated row inp :ask_ceiling))]
      (t/deny {:vars {:kind bad}})
      (t/allow))
    (t/allow)))


(g/defguard an-ask-within-the-ceiling
  {:judges [:serve_scope]
   :explain "The other engine's ask is not within the ceiling a person on this engine wrote for this peer, or that person does not hold it; it waits for the owner's tap."
   :open "A person on this engine widens ask_ceiling with restate, or opens the ceiling; else the owner allows the held ask."}
  [row inp ctx]
  ;; R-1.18k: the ceiling is the person's approve, given before, and
  ;; bounded as that person's own approve is (R-10.8)
  (let [wanted (vec (:serve_scope inp))
        by (some-> (get-in row [:data :ceiling_by]) str not-empty)]
    (if (and by
             (ceiling/within-ceiling? row wanted)
             (not-any? star-with-actions? wanted)
             (not-any? gives-an-ask? wanted)
             (if (= "engine" (some-> (get-in row [:data :audience]) name))
               (op/manager-person? by ctx)
               (op/within-the-person? (assoc-in row [:data :serve_scope] wanted) :serve_scope by ctx)))
      (t/allow)
      (t/deny))))

(g/defguard an-allowed-ask-within-the-owner
  {:judges [:serve_scope]
   :reads [:principal :within]
   :explain "The serve scope of this peer is wider than the grant of its owner; the owner cannot give more than the owner holds."
   :open "Make serve_scope narrower with restate, or ask an administrator to approve a peer with the audience engine."}
  [row inp ctx]
  ;; R-10.8 at the Allow of a held ask (R-1.18d): `ask-allowed` goes live
  ;; only within the owner's bound, and `serve-scope-within-owner` refuses
  ;; the approve past it, so an Allow past it is refused here and the
  ;; peer is never left proposed with an approve nobody may give
  (let [d (:data row)
        wanted (vec (restated row inp :serve_scope))
        person (maker ctx)]
    (if (and (= "held_call" (some-> (get-in ctx [:within :kind]) name))
             (seq (:asked_scope d))
             (same-scope? wanted (:asked_scope d))
             (some? person)
             (= person (some-> (:owner d) str))
             (not= "engine" (some-> (:audience d) name))
             (not (ceiling/allowed-within? (assoc-in row [:data :serve_scope] wanted) person ctx)))
      (t/deny)
      (t/allow))))

(defn narrowing-for
  "The narrowing of peer `row` that names the local caller `pc` (R-14.32):
  the one whose `caller` is its principal, else the one whose `caller`
  is the principal it acts for. nil when none does, and the serve grant
  applies whole."
  [row pc]
  (let [narrowings (get-in row [:data :narrowings])
        on (fn [v] (when-some [v (some-> v str not-empty)]
                     (some #(when (= v (some-> (:caller %) str)) %) narrowings)))]
    (or (on (:principal pc)) (on (:acts_for pc)))))

(defn- engine-written [k label help schema]
  [k {:optional true :x-display {:label label :help (str help " Engine-written.")}} schema])

(def ^:private wants-schema
  "What this engine asks of the other engine (R-1.18b): `wants` on the
  row, and the input of `want` (R-1.18m)."
  [:maybe [:vector [:map {:closed true}
                    [:kind [:string {:min 1 :max 100}]]
                    [:actions {:optional true} [:maybe [:vector [:string {:min 1 :max 100}]]]]]]])

(def ^:private own-fields
  "What a person writes, at the create."
  [[:name {:examples ["laptop"]
           :x-display {:raw true
                       :label "Peer name"
                       :help "Lowercase letters, digits and single underscores, at most 40. No other peer that is not retired may carry it."}}
    [:string {:min 1 :max 40}]]
   [:url {:optional true
          :examples ["https://kopsa.example"]
          :x-display {:raw true
                      :label "Its url"
                      :help "The base url of the other engine: https, or http://localhost for two engines on one machine. Set, this engine dials it."}}
    [:maybe [:string {:max 400}]]]
   [:mount {:optional true
            :x-display {:label "Mount it"
                        :help "On: this engine lists the kinds and powers the other engine publishes, and forwards calls to them."}}
    [:maybe :boolean]]
   [:serve {:optional true
            :x-display {:label "Serve it"
                        :help "On: this engine answers the other engine's calls as peer:<id>, with serve_scope, once a person approves it."}}
    [:maybe :boolean]]
   [:serve_scope {:optional true
                  :x-display {:label "What it may do here"
                              :help "The scope of the serve grant the approve makes. A person writes it."}}
    [:maybe grants/scope-schema]]
   [:wants {:optional true
            :x-display {:label "What this engine wants from it"
                        :help "The kinds and actions of the other engine this engine asks it to serve, without the peer~ prefix. The other engine's person allows a wider ask; a narrower one applies there at once (R-1.18b). Needs mount on."}}
    wants-schema]
   [:ask_ceiling {:optional true
                  :x-display {:label "What it may give itself"
                              :help "An ask from this engine within this list applies with no tap here. A narrower list does not take back what it holds."}}
    [:maybe grants/scope-schema]]
   [:audience {:optional true
               :x-display {:label "Who uses it"
                           :help "owner: its owner and those acting for them. engine: every member, as an administrator approves."
                           :choices {"owner" "Its owner, and those acting for them"
                                     "engine" "Every member of this engine, once an administrator approves"}}}
    [:maybe [:enum "owner" "engine"]]]
   [:note {:optional true
           :examples ["The laptop's engine, which mounts this one's tickets."]
           :x-display {:widget "prose" :label "Note" :help "What this peer is, or where it runs."}}
    [:maybe [:string {:max 500}]]]])

(def ^:private narrowings-field
  "What one local caller of the other engine may do here, within
  serve_scope (R-14.30). A person writes it with restate, never at the
  create."
  [:narrowings {:optional true
                :x-display {:label "Narrowings"
                            :help "For one caller on the other engine, named by its principal or by the principal it acts for: a scope within serve_scope that its calls are judged under. A caller no narrowing names gets the serve grant whole."}}
   [:maybe [:vector [:map
                     [:caller {:not-a-ref "A principal id on the other engine, as its peer_caller names it; no row here resolves it."}
                      [:string {:min 1 :max 200}]]
                     [:scope grants/scope-schema]]]]])

(def ^:private code-field
  [:pairing_code {:optional true
                  :x-display {:raw true
                              :label "Pairing code"
                              :help "The code the other engine showed. Leave it empty with a url, and an engine with a public address pairs by address with no code; else this engine shows its own code for the other engine."}}
   [:maybe [:string {:max 2000}]]])

(def ^:private engine-fields
  [[:owner {:optional true
            :x-ref {:principal true}
            :x-display {:raw true
                        :label "Whose it is"
                        :spelled-by-hand "The person who made this, or the one the agent that made it acts for, written at birth; never typed."}}
    [:maybe [:string {:max 128}]]]
   [:pairing_nonce_hash {:optional true :secret true
                         :x-display {:raw true
                                     :label "Its pairing code's nonce, hashed"
                                     :help "The SHA-256 of the nonce in the code the create answered one time; the pairing checks the other engine's nonce against it. Gone once the pairing completes. Engine-written."}}
    [:maybe [:string {:max 100}]]]
   (engine-written :pairing_expires_at "Its pairing code expires" "When the code the create answered one time stops working, 15 minutes after its making. Gone once the pairing completes."
                   [:maybe :waymark/instant])
   (engine-written :own_public_key "This engine's public key" "The public half of the key this engine signs with for this peer."
                   [:maybe [:string {:max 200}]])
   [:own_url {:optional true
              :x-display {:raw true
                          :label "This engine's address"
                          :help "The public address of this engine, for a person on the other engine to write there, when this row pairs by address (R-12.9). Engine-written."}}
    [:maybe [:string {:max 400}]]]
   [:own_key {:optional true :kind :secret
              :x-display {:hidden true
                          :label "This engine's private key" :help "The secret row that holds it, a reference no person can use, so no page shows it (R-12.7). Engine-written."}}
    [:maybe :waymark/ref]]
   [:previous_key {:optional true :kind :secret
                   :x-display {:hidden true
                               :label "The key before" :help "The secret row a rotate replaced, a reference no person can use, so no page shows it (R-12.7). Engine-written."}}
    [:maybe :waymark/ref]]
   [:pending_key {:optional true :kind :secret
                  :x-display {:hidden true
                              :label "The key next" :help "The secret row of the key a rotate made, while the other engine has not taken it, a reference no person can use, so no page shows it (R-12.7). Engine-written."}}
    [:maybe :waymark/ref]]
   (engine-written :pending_public_key "This engine's next public key" "The public half of the key a rotate made, while the other engine has not taken it; the old key signs until it does."
                   [:maybe [:string {:max 200}]])
   [:pending_nonce {:optional true :secret true
                    :x-display {:raw true
                                :label "The next key's nonce"
                                :help "The nonce the pending rotate carries; the other engine's confirm names it. Engine-written."}}
    [:maybe [:string {:max 100}]]]
   (engine-written :pending_since "Rotate waiting since" "When the pending rotate was made; it lapses 7 days after, with the sentence in refused."
                   [:maybe :waymark/instant])
   (engine-written :peer_public_key "Its public key" "The other engine's Ed25519 public key, as base64 of its 32 bytes; the pairing writes it."
                   [:maybe [:string {:max 200}]])
   (engine-written :previous_peer_key "Its key before" "The key its last rotate replaced, accepted until previous_peer_key_until."
                   [:maybe [:string {:max 200}]])
   (engine-written :previous_peer_key_until "Its key before, until" "When its key before stops being accepted."
                   [:maybe :waymark/instant])
   (engine-written :remote_id "Its row there" "The id of the row the other engine holds for this one."
                   [:maybe [:string {:max 200}]])
   (engine-written :paired_at "Paired" "When the pairing completed." [:maybe :waymark/instant])
   (engine-written :paired_by "Paired by" "address when the two engines proved their keys at the urls their persons wrote (R-1.30a); empty for a pairing by code."
                   [:maybe [:enum "address"]])
   (engine-written :greet_until "Says hello until" "When a row that pairs by address stops saying hello, 24 hours after its create, or after the restate that wrote its url."
                   [:maybe :waymark/instant])
   (engine-written :create_approves "Its create approves" "True when a person made or allowed this row with its url on it and no code: its pairing by address then stands for the approve of its serve part (R-1.30c). A code, or a url written later, leaves it empty."
                   [:maybe :boolean])
   (engine-written :rotated_at "Rotated" "When this engine's key was last rotated." [:maybe :waymark/instant])
   (engine-written :seen_at "Last seen" "When the other engine last made a valid signed request here, or answered one of this engine's."
                   [:maybe :waymark/instant])
   (engine-written :url_changed_at "Url changed" "When a restate last changed the url (R-1.18a)."
                   [:maybe :waymark/instant])
   [:url_changed_by {:optional true
                     :x-ref {:principal true}
                     :x-display {:raw true
                                 :label "Url changed by"
                                 :spelled-by-hand "The person whose restate last changed the url, written by that restate; never typed."}}
    [:maybe [:string {:max 128}]]]
   [:surface {:optional true
              :x-display {:raw true
                          :label "Its surface"
                          :help "The discovery and powers the other engine last published here, as JSON (R-4.1). Engine-written."}}
    [:maybe [:string {:max 4000000}]]]
   (engine-written :surface_hash "Its surface's hash" "The sha256 this engine reckoned over that surface, without its times and liveness (R-4.9)."
                   [:maybe [:string {:max 100}]])
   (engine-written :surface_at "Published" "When its surface last changed." [:maybe :waymark/instant])
   [:listen {:optional true
             :x-display {:raw true
                         :label "What it listens for"
                         :help "The kinds and actions whose moves here cross to the other engine, as the listen set it last sent, in JSON (R-14.4). Engine-written."}}
    [:maybe [:string {:max 400000}]]]
   (engine-written :listen_hash "Its listen set's hash" "The hash the other engine sent with that listen set."
                   [:maybe [:string {:max 100}]])
   (engine-written :cursor "Its cursor" "The last seq of this engine's log the other engine acknowledged it read (R-14.7)."
                   [:maybe :int])
   [:listen_refused {:optional true
                     :x-display {:raw true
                                 :label "Its refused listen entries"
                                 :help "The entries of that listen set whose filter this engine cannot judge for the other engine, in JSON: a field the kind does not make filterable, or one the serve grant hides (R-14.4a). Engine-written."}}
    [:maybe [:string {:max 100000}]]]
   (engine-written :wants_state "Where its ask is" "sent; waiting, while the other engine holds it for its person; given, once its serve scope covers it; or refused, with its sentence in refused (R-1.18f)."
                   [:maybe [:enum "sent" "waiting" "given" "refused"]])
   (engine-written :wants_hash "Its answered ask" "The hash of the wants the other engine last answered."
                   [:maybe [:string {:max 100}]])
   (engine-written :wants_at "Ask sent" "When `want`, or a restate that changed wants, last sent the ask; read sent for more than 10 minutes, the row says so (R-2.15)."
                   [:maybe :waymark/instant])
   (engine-written :unanswered_since "Unanswered since" "When the first of the last 3 calls forwarded through the long poll, all timed out, was sent; cleared by the next answered call (R-2.14)."
                   [:maybe :waymark/instant])
   (engine-written :calls_offered "Calls put on its queue" "How many calls the process named in Served by forwarded onto this peer's long-poll queue since it started; poll mode only (R-2.4)."
                   [:maybe :int])
   (engine-written :calls_offered_at "Last put on its queue" "When the last of them was." [:maybe :waymark/instant])
   (engine-written :calls_handed "Calls handed to its poll" "How many of them a poll's answer carried." [:maybe :int])
   (engine-written :calls_handed_at "Last handed" "When the last of them was." [:maybe :waymark/instant])
   (engine-written :calls_answered "Calls it answered" "How many answers to them landed (R-2.5)." [:maybe :int])
   (engine-written :calls_answered_at "Last answered" "When the last of them did." [:maybe :waymark/instant])
   (engine-written :calls_returned "Calls put back" "How many calls a poll whose client was gone took and put back at the head of the queue for the next poll." [:maybe :int])
   (engine-written :calls_returned_at "Last put back" "When the last of them was." [:maybe :waymark/instant])
   (engine-written :polls_open "Its polls waiting" "How many long polls of this peer waited in that process when it last wrote these counts." [:maybe :int])
   (engine-written :polls_received "Its polls received" "How many long polls of this peer came to that process, counted before their signature is checked (R-2.4)." [:maybe :int])
   (engine-written :polls_received_at "Last poll received" "When the last of them came." [:maybe :waymark/instant])
   (engine-written :polls_failed "Its polls refused" "How many of them that process answered with a status other than 200." [:maybe :int])
   (engine-written :polls_failed_at "Last poll refused" "When the last of them was." [:maybe :waymark/instant])
   (assoc-in (engine-written :poll_failure "Why its last poll failed" "One sentence: the status and the reason of that answer. It never holds a header, a signature, a key or a body."
                             [:maybe [:string {:max 1000}]])
             [1 :x-display :widget] "prose")
   (assoc-in (engine-written :served_by "Served by" "A short random id of the process of this engine that wrote these counts, at most each 10 seconds; two processes that answer for one address show as two ids (R-2.4)."
                             [:maybe [:string {:max 40}]])
             [1 :not-a-ref] "It names a process of this engine by a random id of its own: never a row id or a principal.")
   (engine-written :served_since "Process started" "When that process started; its counts start from zero then." [:maybe :waymark/instant])
   (engine-written :polled "Its polls answered by" "On the serving side: the Served by of the other engine's process that answered this engine's last poll, so polls that land on more than one process show (R-2.4)."
                   [:maybe [:string {:max 40}]])
   (engine-written :asked_scope "What it asks for here" "The scope entries the other engine last asked this one to serve it (R-1.18d)."
                   [:maybe grants/scope-schema])
   (engine-written :asked_at "Asked" "When the other engine last asked." [:maybe :waymark/instant])
   (engine-written :asked_hash "Its ask's hash" "The hash of that list." [:maybe [:string {:max 100}]])
   (engine-written :ask_hold "Its held ask" "The held call that waits for the owner's tap on that ask."
                   [:maybe [:string {:max 100}]])
   (engine-written :ask_refused "Its refused ask" "The hash of the last ask a person refused: the same ask again makes no new held call (R-1.18e)."
                   [:maybe [:string {:max 100}]])
   (engine-written :ask_ceiling_all "It may give itself anything" "On after open_ceiling: an ask from this engine for any kind of this one, with any of its actions, applies with no tap here, until close_ceiling (R-1.18j)."
                   [:maybe :boolean])
   [:ceiling_by {:optional true
                 :x-ref {:principal true}
                 :x-display {:raw true
                             :label "Ceiling written by"
                             :spelled-by-hand "The person who last wrote the ceiling, by create, restate, open_ceiling or close_ceiling; never typed."}}
    [:maybe [:string {:max 128}]]]
   (engine-written :ceiling_at "Ceiling written" "When the ceiling was last written (R-1.18i)."
                   [:maybe :waymark/instant])
   [:refused {:optional true
              :x-display {:widget "prose"
                          :label "What was refused"
                          :help "The sentence of the last pairing or rotate the other engine did not take, of a changed url whose engine has not answered with this peer's key, or of the last publication this engine refused; that the peer polls and does not answer the calls it is given (R-2.14), or has not answered what this engine asked of it (R-2.15); that this engine took a call from the peer and could not answer it, with why and when (R-2.17); or empty. Engine-written."}}
    [:maybe [:string {:max 1000}]]]])

(defn- reads-row?
  "The peer's read rule (R-1.17f, R-10.9): who reads this row. The
  owner and those who act for the owner, as the owner rule judges them
  (`owner/admits?`, so each member reads a peer whose audience is
  `engine`); and a manager — a person, or a delegate judged as its
  person, never a bare agent, which `roles/manager?` would pass. Each
  other caller misses the row, whatever grant it wears. An in-process
  read that names no principal, and the engine's own actors, read it."
  [eng principal row]
  (let [t (:type principal)
        delegate (when (= :agent t) (some-> (:acts-for principal) str str/trim not-empty))
        vis (when-some [sid (members/seat-id (:id principal))] {:seat {:id sid}})]
    (or (nil? principal)
        (= :system t)
        (owner/admits? row (owner/caller-of eng principal vis))
        (and (or (not= :agent t) (some? delegate))
             (roles/manager? (assoc (inv/render-hooks eng) :principal principal))))))

(defn- summary-line
  "The peer's line: a live or proposed row whose link reads never or
  unanswering and that holds a `refused` sentence, or that holds the
  sentence of an unanswered ask, leads its page with that sentence, cut
  to the line's 140 characters (R-1.18a, R-12.14)."
  [row]
  (let [d (:data row)
        r (some-> (:refused d) str str/trim not-empty)]
    (when (and r
               (contains? #{"live" "proposed"} (some-> (:state row) name))
               (or (contains? #{"never" "unanswering"} (link-of row (summary/now)))
                   (= r (wants-unanswered-sentence d))))
      (let [line (str (:name d) " · " (summary/state-label (:state row)) " · " r)]
        (if (<= (count line) 140) line (str (subs line 0 139) "…"))))))

(defresource peer
  {:kind :peer
   :plural "peers"
   :purpose {:what "Another waymark engine, paired by a code and known by the key it signs with, acting here as peer:<id> once a person approves it."
             :when "Use it to mount the kinds another engine publishes, or to serve this engine's kinds to it."
             :not [{:kind :relay
                    :why "A relay carries door calls to servers; a peer serves a whole engine."}
                   {:kind :mcp_server
                    :why "A remote engine is not a door server."}
                   {:kind :integration
                    :why "An integration hears webhook events and makes the calls the law declares."}]}
   :nav :system
   :summary "{data.name} · {state}"
   :summary-fn summary-line
   :label-template "{data.name}"
   :computed {:link
              {:schema :string
               :x-display
               {:label "Its link"
                :help "connected when the other engine was heard within a minute, away when longer ago, never when it has not been; unanswering while it polls and the last 3 calls it was given timed out (R-2.14). Worked out at read time from Last seen and Unanswered since."}
               :fn link-field}
              :unpublished
              {:schema :string
               :x-display
               {:label "Its publication"
                :help "Says so while a peer this engine mounts has published nothing here yet (R-4.7). Worked out at read time."}
               :fn unpublished-field}}
   :unique [[:name {:while #{:proposed :live :paused}}]]
   :schema (into [:map] (concat own-fields [narrowings-field] engine-fields))
   :create-schema (into [:map] (conj own-fields code-field))
   :filterable {:state #{:eq :in}
                :name #{:eq}
                :seen_at #{:after :before :range}}
   :sortable {:fields [:name] :default "name"}
   :no-own-surface "A peer is read by its owner, those who act for the owner and a manager (its :read-rule); no grant widens that."
   :read-rule reads-row?
   :on-create born
   ;; a code kept raw from before it was shown one time is dropped at start
   ;; and a `*` entry with actions says in `refused` that it reads only
   :data-migrate migrate-data
   ;; the states, approve, pause, resume, restate, retire, the five
   ;; engine-written fields, the create walls and the birth step
   ;; (docs/spec-peering.md R-1.23c)
   :outside-principal
   {:prefix principal-prefix
    :scope {:field :serve_scope :author :person}
    :restates [:narrowings :url :mount :wants :ask_ceiling]
    :after-restate after-restate
    :grant :serve_grant
    :when :serve
    :decider :owner-bounded
    :manager-doors true
    :guards {:create {:before [a-peer-name-is-plain a-peer-url-is-https a-pairing-code-is-current
                               a-star-entry-reads-only wants-needs-mount
                               a-ceiling-reads-only a-ceiling-gives-no-ask a-ceiling-names-real-kinds]
                      :after [peer-name-is-free peer-limit-for-the-member peer-limit-for-the-engine
                              a-serve-scope-gives-no-ask]}
             :restate {:before [a-peer-url-is-https a-star-entry-reads-only a-star-narrowing-reads-only
                                wants-needs-mount a-ceiling-reads-only a-ceiling-gives-no-ask
                                a-ceiling-names-real-kinds]
                       :after [peer-name-is-free peer-limit-for-the-engine narrowings-within-serve-scope
                               a-serve-scope-gives-no-ask an-allowed-ask-within-the-owner]}}
    :shown approve-shown
    :words words}
   :actions
   {:pair
    {:from #{:proposed :live :paused} :to :same
     :input [:map [:pairing_code {:x-display {:raw true
                                              :label "Its pairing code"
                                              :help "The code the other engine showed when it could not reach this one."}}
                   [:string {:min 1 :max 2000}]]]
     ;; NOT :record: the code is a secret until it expires; and the
     ;; code given is the other engine's, never this row's own restated
     :waives #{:edit-shape}
     :guards [a-person-holds-it a-paired-code-is-current]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The row takes the other engine's key from its code; a new pairing replaces it."}
     :handler pair-with
     :display {:label "Pair" :order 5
               :description "Give it the code the other engine showed"}}

    :want
    {:from #{:proposed :live :paused} :to :same
     :input [:map [:wants {:x-display {:label "What this engine wants from it"
                                       :help "The kinds and actions of the other engine this engine asks it to serve. A narrower list applies at once; a wider one from an agent waits for the owner's tap (R-1.18m)."}}
                   wants-schema]]
     ;; NOT restate: an agent that acts for the owner passes here
     :waives #{:edit-shape}
     :guards [a-want-names-what-it-asks-with a-wider-want-is-the-owners a-want-needs-mount]
     :safety {:idempotent true :reversible true :confirm false}
     :handler want-these
     :display {:label "Change what it wants" :order 8
               :description "Say which kinds and actions this engine asks the other engine to serve"}}

    :rotate
    {:from #{:live :paused} :to :same
     :guards [a-person-holds-it]
     :replay false
     :safety {:idempotent false :reversible false :confirm false
              :one-way "A new key signs once the other engine takes it; that engine accepts the old one for 24 hours more."}
     :handler rotate-key
     :display {:label "Rotate the key" :order 6
               :description "Make a new key pair and give the other engine its public half"}}

    :restore
    {:from #{:retired} :to :proposed
     :guards [a-person-holds-it peer-name-is-free peer-limit-for-the-member peer-limit-for-the-engine]
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Restore" :order 7}}

    :paired
    {:from #{:proposed :live :paused} :to :same
     :input [:map
             [:peer_public_key [:string {:min 1 :max 200}]]
             [:remote_id {:optional true} [:maybe [:string {:max 200}]]]
             [:paired_by {:optional true} [:maybe [:enum "address"]]]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine proved its key; a new pairing replaces it."}
     :handler take-the-pairing
     :display {:label "Paired"}}

    :admitted
    {:from #{:proposed} :to :live
     :guards [the-engine-writes-the-pairing an-address-pairing-is-its-approve]
     ;; idempotent: it leaves `proposed` only, so a retry lands once
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The engine made the serve grant the person's create stood for; the way back is pause, or retire."}
     :handler admit-by-address
     :display {:label "Admitted"}}

    :rekeyed
    {:from #{:live :paused} :to :same
     :input [:map [:peer_public_key [:string {:min 1 :max 200}]]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine's new key signs from now on; its old one is accepted for 24 hours."}
     :handler take-the-new-key
     :display {:label "Rekeyed"}}

    :publish
    {:from #{:live :paused} :to :same
     :input [:map
             [:surface {:x-display {:raw true :label "Its surface"}} [:string {:min 1 :max 4000000}]]
             [:surface_hash [:string {:min 1 :max 100}]]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine's new surface replaces the one before; its next publication replaces it again."}
     :handler take-the-surface
     :display {:label "Published"}}

    :rotated
    {:from #{:live :paused} :to :same
     :input [:map [:nonce [:string {:min 1 :max 100}]]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine took the new key; it signs from now on."}
     :handler take-the-rotate
     :display {:label "Rotated"}}

    :rotate_lapsed
    {:from #{:live :paused} :to :same
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The pending key is dropped; the old key still signs."}
     :handler lapse-the-rotate
     :display {:label "Rotate lapsed"}}

    :open_ceiling
    {:from #{:proposed :live :paused} :to :same
     :guards [a-person-holds-it only-the-owner-restates]
     :safety {:idempotent true :reversible true :confirm true
              :consequence "This peer can give itself any access to the rows of this engine, with no tap here."}
     :handler ceiling-opened
     :display {:label "Open the ceiling" :order 10
               :description "An ask from the other engine for any kind of this one applies with no tap here"}}

    :close_ceiling
    {:from #{:proposed :live :paused} :to :same
     :guards [a-person-holds-it only-the-owner-restates]
     :safety {:idempotent true :reversible true :confirm false}
     :handler ceiling-closed
     :display {:label "Close the ceiling" :order 11
               :description "Only an ask within What it may give itself applies with no tap; what it holds stays"}}

    :give_itself
    {:from #{:live :paused} :to :same
     :input [:map [:serve_scope grants/scope-schema]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing an-ask-within-the-ceiling]
     :touches [{:kind :grant :action :create}
               {:kind :grant :action :accept}
               {:kind :grant :action :revoke}]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine gave itself this scope under the ceiling a person here wrote; the owner restates serve_scope to take it back."}
     :handler give-itself
     :display {:label "Gave itself"}}

    :give_back
    {:from #{:live :paused} :to :same
     :input [:map [:serve_scope grants/scope-schema]]
     :waives #{:edit-shape}
     :guards [the-engine-writes-the-pairing]
     :touches [{:kind :grant :action :create}
               {:kind :grant :action :accept}
               {:kind :grant :action :revoke}]
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The other engine asked for less; it may do only that here until the owner restates serve_scope."}
     :handler give-back
     :display {:label "Given back"}}}
   :deviations
   ["R-1.30a says the first hello goes when the row is made. It goes on the engine's next minute tick, within 60 seconds, because the create's row is not written until the create returns."]})

;; ── reading and stamping ───────────────────────────────────────────────

(defn peer-row
  "Peer `id`, as stored, or nil."
  [eng id]
  (when id
    (store/with-tx (:storage eng)
      (fn [tx] (store/load-row (:storage eng) tx :peer (str id) {})))))

(defn seen!
  "Stamp `seen_at` on peer `id` at `now`, only when it is unset or more
  than `relays/seen-every` seconds old: a maintenance write, as a
  relay's is. → true when it wrote."
  [eng id now]
  (let [^Instant now (or (instant-of now) (Instant/now))
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (let [seen (instant-of (get-in row [:data :seen_at]))]
            (when (or (nil? seen) (.isBefore seen (.minusSeconds now (long relays/seen-every))))
              (store/maintain! :stamp st tx :peer (str id)
                               (assoc (:data row) :seen_at (str now))
                               (:next-flip-at row))
              true)))))))

(defn refused!
  "Write `sentence` in peer `id`'s `refused` when it says something new:
  a stamp, as `seen_at` is. → true when it wrote."
  [eng id sentence]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (when-not (= sentence (get-in row [:data :refused]))
            (store/maintain! :stamp st tx :peer (str id)
                             (assoc (:data row) :refused sentence)
                             (:next-flip-at row))
            true))))))

(defn- restamp!
  "Write `(f data)` on peer `id` when it differs: a stamp, as `seen_at`
  is. → true when it wrote."
  [eng id f]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (let [d (f (:data row))]
            (when-not (= d (:data row))
              (store/maintain! :stamp st tx :peer (str id) d (:next-flip-at row))
              true)))))))

(defn unanswered!
  "R-2.14: the last `unanswered-calls` calls forwarded to peer `id`
  through the long poll all timed out, the first sent at `since`: its
  row says so, and its link reads unanswering. A run already told keeps
  its first time. `handed` of the `n` were handed to a poll."
  [eng id since n handed]
  (restamp! eng id (fn [d]
                     (if (:unanswered_since d)
                       d
                       (assoc d :unanswered_since (str since)
                              :refused (unanswering-sentence d n handed))))))

(defn answered!
  "R-2.14: a call forwarded to peer `id` was answered: the sentence and
  the link word of a run of timeouts go, the sentence in whatever words
  the version that wrote it chose."
  [eng id]
  (restamp! eng id (fn [d]
                     (if-not (unanswering-told? d)
                       d
                       (cond-> (assoc d :unanswered_since nil)
                         (str/starts-with? (str (:refused d)) (unanswering-stem d)) (assoc :refused nil))))))

(defn dial-heard!
  "R-2.11: a dial of peer `id` was answered: the sentence a failed dial
  wrote in `refused` goes. Another sentence stays."
  [eng id]
  (restamp! eng id (fn [d]
                     (cond-> d
                       (str/starts-with? (str (:refused d)) dial-refused-stem) (assoc :refused nil)))))

(defn counted!
  "R-2.4: write what `counts` answers, the counts this process keeps of
  peer `id`'s long poll (peering.counts), on its row."
  [eng id counts]
  (restamp! eng id #(merge % (counts))))

(defn polled!
  "R-2.4: the serving engine writes on peer `id`'s row the process of the
  other engine that answered its last poll."
  [eng id served-by]
  (when-some [s (some-> served-by str not-empty)]
    (restamp! eng id #(assoc % :polled s))))

(defn wants-heard!
  "R-2.15, on each poll of peer `id`: an ask that read `sent` for more
  than `wants-unanswered-minutes` writes its sentence in `refused`, and
  one no longer `sent` takes that sentence away. The sentence of
  R-2.14 stands over it."
  [eng id now]
  (when-some [row (peer-row eng id)]
    (let [d (:data row)
          s (wants-unanswered-sentence d)]
      (cond
        (:unanswered_since d) nil
        (wants-unanswered? row now) (refused! eng id s)
        (= s (:refused d)) (refused! eng id nil)))))

(defonce dark
  ;; peer id → #{tool …}: the dark doors its last hello named (R-4.12),
  ;; kept in memory and never in its surface
  (atom {}))

(defn hello!
  "GET the other engine's hello for peer `id`, signed by this engine's
  key (R-2.2) → {:status :body}, the body read; a 2xx stamps `seen_at`
  and keeps the dark doors it names."
  [eng id]
  (let [row (peer-row eng id)
        d (:data row)
        k (some->> (:own_key d) (secrets/value-of eng) :value private-key)
        url (some-> (:url d) str not-empty)]
    (if-not (and url k (:remote_id d))
      {:status 0 :why "This peer has no url, key or row there to dial."}
      (let [resp (send! url :get (str "/api/-/peers/" (:remote_id d) "/hello") k nil)
            body (try (wire/read-json (str (:body resp))) (catch Exception _ (:body resp)))]
        (when (ok? resp)
          (seen! eng id (Instant/now))
          ;; R-1.18a: the engine at a changed url answered signed
          (when (url-unproven? row) (refused! eng id nil))
          (when (map? body) (swap! dark assoc (str id) (set (map str (:dark body))))))
        (assoc resp :body body)))))

;; ── the rotate that waits (R-1.31) ──────────────────────────────────────

(defn stamp!
  "Merge `m` into peer `id`'s data when it says something new: a stamp,
  as `refused!` is (R-1.18c to R-1.18f). → true when it wrote."
  [eng id m]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (let [data (merge (:data row) m)]
            (when-not (= data (:data row))
              (store/maintain! :stamp st tx :peer (str id) data (:next-flip-at row))
              true)))))))

(defn- clock ^Instant [eng]
  (or (when-some [f (:now-fn eng)] (instant-of (f))) (Instant/now)))

(defn- key-of [eng sid]
  (some->> sid str not-empty (secrets/value-of eng) :value private-key))

(defn rotate-message
  "The rotate pending on peer `row`, as the other engine takes it:
  {public_key nonce proof signature}, the nonce signed by the new key and
  `rotate-signed` by the old one. nil when none is pending."
  [eng row]
  (let [d (:data row)
        old (key-of eng (:own_key d))
        new (key-of eng (:pending_key d))
        pk (:pending_public_key d)
        n (:pending_nonce d)]
    (when (and old new pk n)
      {:public_key pk :nonce n :proof (sign new n)
       :signature (sign old (rotate-signed pk n))})))

(defn rotate-confirmed!
  "The other engine's confirm `n` on its long poll of peer `id`: when it
  names the pending rotate, the row takes its new key."
  [eng id n]
  (when (and (string? n) (not (str/blank? n))
             (= n (get-in (peer-row eng id) [:data :pending_nonce])))
    (try (inv/invoke! eng :peer (str id) :rotated {:nonce n} {:principal engine-actor})
         (catch Exception _ nil))))

(defn take-rotate!
  "A rotate message from the answer to this engine's long poll of peer
  `id`: its signature checked by the other engine's key (or the key
  before, while it is accepted), its proof by the new key, and the new
  key written through `rekeyed`. → the nonce to confirm, or nil when it
  does not verify, and nothing changes."
  [eng id msg]
  (let [{:keys [public_key nonce proof signature]} (when (map? msg) msg)
        d (:data (peer-row eng id))
        until (instant-of (:previous_peer_key_until d))
        olds (cond-> [(:peer_public_key d)]
               (and until (.isAfter ^Instant until (clock eng))) (conj (:previous_peer_key d)))
        newk (when (string? public_key) (relays/public-key public_key))]
    (when (and newk (string? nonce) (not (str/blank? nonce))
               (string? proof) (string? signature)
               (relays/verifies? newk nonce proof)
               (some #(some-> % relays/public-key
                              (relays/verifies? (rotate-signed public_key nonce) signature))
                     (filter string? olds)))
      (when-not (= public_key (:peer_public_key d))
        (inv/invoke! eng :peer (str id) :rekeyed {:peer_public_key public_key}
                     {:principal engine-actor}))
      nonce)))

(defn sweep-rotates!
  "Each peer with a pending rotate: lapsed after `rotate-days`, with the
  sentence in `refused`; else, when it has a url, its new key PUT to the
  other engine again, and taken when that engine takes it. A row with no
  url waits for the other engine's long poll."
  [eng]
  (when (contains? (inv/resources eng) :peer)
    (let [st (:storage eng)
          now (clock eng)]
      (doseq [row (store/with-tx st #(store/query-rows st % :peer {} {:limit 500}))
              :let [d (:data row) id (str (:id row))]
              :when (and (some-> (:pending_key d) str not-empty) (not (retired? row)))]
        (try
          (if (lapsed? d now)
            (inv/invoke! eng :peer id :rotate_lapsed {} {:principal engine-actor})
            (when-some [url (some-> (:url d) str not-empty)]
              (when-some [msg (rotate-message eng row)]
                (when (ok? (send! url :put (str "/api/-/peers/" (:remote_id d) "/key")
                                  (key-of eng (:own_key d))
                                  (wire/write-json (dissoc msg :signature))))
                  (inv/invoke! eng :peer id :rotated {:nonce (:pending_nonce d)}
                               {:principal engine-actor})))))
          (catch Exception _ nil))))))
