(ns waymark10.server.relays
  "The relay (relay epic 3636bb58, piece 1; docs/spec-relay.md): a row
  with an Ed25519 public key, and the check that a request was signed
  by the key it holds.

  A relay is a machine that carries door calls between the engine and
  a server the engine cannot reach. It holds the private key; the row
  holds only the public one, which is no secret and shows raw. A
  request under `/api/-/relays/{id}/` is the relay's when its
  signature verifies against that key (routes/relays.clj); nothing
  else opens those routes.

  `seen_at` is stamped by a valid signed request, at most once in
  `seen-every` seconds, by a maintenance write, as a runner link's
  `puller_seen_at` is; the computed `relay` reads it: connected, away
  or never."
  (:require [clojure.string :as str]
            [waymark10.time :refer [instant-of]]
            [waymark10.guards :as g]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.server.store :as store]
            [waymark10.types :as t])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyFactory MessageDigest PublicKey Signature)
           (java.security.spec X509EncodedKeySpec)
           (java.time Instant)
           (java.util Base64)))

(set! *warn-on-reflection* true)

;; ── the key and the signature ──────────────────────────────────────────

(def ^:private x509-prefix
  "The DER head the JDK wants in front of an Ed25519 key's 32 raw bytes
  (RFC 8410: SubjectPublicKeyInfo, algorithm 1.3.101.112)."
  [0x30 0x2a 0x30 0x05 0x06 0x03 0x2b 0x65 0x70 0x03 0x21 0x00])

(defn public-key
  "The Ed25519 public key `s` spells, as base64 of its 32 raw bytes, or
  nil when it does not decode to one."
  ^PublicKey [s]
  (when (string? s)
    (try
      (let [raw (.decode (Base64/getDecoder) ^String s)]
        (when (= 32 (alength raw))
          (.generatePublic (KeyFactory/getInstance "Ed25519")
                           (X509EncodedKeySpec. (byte-array (concat x509-prefix raw))))))
      (catch Exception _ nil))))

(defn sha256-hex
  "The SHA-256 of `bs`, in lowercase hex."
  [^bytes bs]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") bs)]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) d))))

(defn signed-string
  "What a relay signs: four lines joined by a newline — the method in
  capitals, the path with its query string, the timestamp, and the
  SHA-256 of the body in lowercase hex. An empty body hashes the empty
  string."
  [method path timestamp ^bytes body]
  (str/join "\n" [(str/upper-case (name method))
                  (str path)
                  (str timestamp)
                  (sha256-hex (or body (byte-array 0)))]))

(defn verifies?
  "Does `sig`, base64, verify over the UTF-8 bytes of `msg` against
  `k`? A signature that does not decode is false, never a throw."
  [^PublicKey k ^String msg sig]
  (try
    (let [sig (.decode (Base64/getDecoder) ^String (str sig))
          v (Signature/getInstance "Ed25519")]
      (.initVerify v k)
      (.update v (.getBytes msg StandardCharsets/UTF_8))
      (.verify v sig))
    (catch Exception _ false)))

;; ── the guards ─────────────────────────────────────────────────────────

(def ^:private plain-name #"[a-z0-9]+(?:_[a-z0-9]+)*")

(defn- plain-name? [inp]
  (let [nm (:name inp)]
    (or (nil? nm) (and (string? nm) (some? (re-matches plain-name nm))))))

(defn- ed25519-key? [inp]
  (or (nil? (:public_key inp)) (some? (public-key (:public_key inp)))))

(def ^:private plain-name-explain
  "A relay's name is lowercase letters, digits and single underscores, at most 40, such as home_lab.")

(def ^:private ed25519-explain
  "A relay's public key is an Ed25519 public key, as base64 of its 32 raw bytes; this one does not decode to one.")

;; Each law twice, as runner_link writes its own: once on create and
;; once on restate, so the remedy names the door the caller is at.
(g/defguard a-relay-name-is-plain
  {:judges [:name]
   :explain plain-name-explain
   :remedies [:relay/create]}
  [_row inp _ctx]
  (if (plain-name? inp) (t/allow) (t/deny)))

(g/defguard a-restated-relay-name-is-plain
  {:name :a-relay-name-is-plain
   :judges [:name]
   :explain plain-name-explain
   :remedies [:relay/restate]}
  [_row inp _ctx]
  (if (plain-name? inp) (t/allow) (t/deny)))

(g/defguard a-relay-key-is-ed25519
  {:judges [:public_key]
   :explain ed25519-explain
   :remedies [:relay/create]}
  [_row inp _ctx]
  (if (ed25519-key? inp) (t/allow) (t/deny)))

(g/defguard a-restated-relay-key-is-ed25519
  {:name :a-relay-key-is-ed25519
   :judges [:public_key]
   :explain ed25519-explain
   :remedies [:relay/restate]}
  [_row inp _ctx]
  (if (ed25519-key? inp) (t/allow) (t/deny)))

;; ── the row ────────────────────────────────────────────────────────────

(defn- maker
  "The person whose hand makes a row: a person, or the one a tool acts
  for, as a runner link's owner is written. nil for the engine."
  [ctx]
  (let [{:keys [type id acts-for]} (:principal ctx)]
    (cond
      (= :human type) (some-> id str not-empty)
      (= :agent type) (some-> acts-for str not-empty))))

(defn- owned-at-birth [row ctx]
  (if-some [person (maker ctx)]
    (assoc-in row [:data :owner] person)
    row))

(defhandler restate-relay
  [row inp _ctx]
  (update row :data merge (select-keys inp [:name :public_key :note])))

(def seen-every
  "How stale `seen_at` grows before a signed request writes it again."
  30)

(def connected-seconds
  "How recently a relay must have been seen to read connected."
  60)

(defn- seen-at ^Instant [row]
  (instant-of (get-in row [:data :seen_at])))

(defn relay-of
  "Whether relay `row` is on at `at`: \"connected\" when seen within
  `connected-seconds`, \"away\" when longer ago, \"never\" when not at
  all — the words of a runner link's `puller`."
  [row at]
  (let [^Instant at (or (instant-of at) (Instant/now))]
    (if-some [seen (seen-at row)]
      (if (.isBefore seen (.minusSeconds at (long connected-seconds))) "away" "connected")
      "never")))

(defn- relay-field [row ctx]
  (relay-of row (:now ctx)))

(def ^:private name-field
  [:name {:examples ["home_lab"]
          :x-display
          {:raw true
           :label "Relay name"
           :help "Lowercase letters, digits and single underscores, at most 40. No other relay that is not retired may carry it."}}
   [:string {:min 1 :max 40}]])

(def ^:private public-key-field
  [:public_key {:x-display
                {:raw true
                 :label "Its public key"
                 :help "The relay's Ed25519 public key, as base64 of its 32 raw bytes. It is not a secret. The relay holds the private key and signs every request with it."}}
   [:string {:min 1 :max 200}]])

(def ^:private note-field
  [:note {:optional true
          :examples ["Runs on the home lab's server, beside its Gitea."]
          :x-display
          {:widget "prose"
           :label "Note"
           :help "What this relay is for, or where it runs."}}
   [:maybe [:string {:max 500}]]])

(defn- optional [[k props schema]]
  [k (assoc props :optional true) schema])

(defresource relay
  {:kind :relay
   :plural "relays"
   :purpose {:what "A machine the engine reaches a server through, known by the public key it signs its requests with."
             :when "Use it when a door's server is on a network the engine cannot reach: the relay calls the engine, signed by its key, and carries the door calls."
             :not [{:kind :runner_link
                    :why "A runner link starts a seat's run; a relay carries door calls."}
                   {:kind :mcp_server
                    :why "The server is the door; the relay is how the engine reaches it."}]}
   :states [:live :retired]
   :initial :live
   :terminal #{}                       ; retirement is reversible
   :nav :system
   :summary "{data.name} · {state}"
   :label-template "{data.name}"
   :computed {:relay
              {:schema :string
               :x-display
               {:label "Its connection"
                :help "connected when the relay made a valid signed request within a minute, away when longer ago, never when it has not. Worked out at read time from Last seen."}
               :fn relay-field}}
   :unique [[:name {:while #{:live}}]]
   :schema
   [:map
    name-field
    public-key-field
    note-field
    [:seen_at {:optional true
               :x-display
               {:label "Last seen"
                :help "When the relay last made a valid signed request, to within thirty seconds: a request writes it only when it is older than that. Engine-written."}}
     [:maybe :waymark/instant]]
    [:owner {:optional true
             :x-ref {:principal true}
             :x-display
             {:raw true
              :label "Whose it is"
              :spelled-by-hand "The person who made this, or the one the tool that made it acts for, written at birth; never typed."}}
     [:maybe [:string {:max 128}]]]]
   :create-schema
   [:map
    name-field
    public-key-field
    note-field]
   :filterable {:state #{:eq :in}
                :name #{:eq}
                :seen_at #{:after :before :range}}
   :sortable {:fields [:created_at :updated_at] :default "-created_at"}
   :create-guards [a-relay-name-is-plain a-relay-key-is-ed25519]
   :on-create owned-at-birth
   :own-surface {:by :owner :delegates true
                 :actions #{:restate :retire :restore}}
   :actions
   {:restate
    {:from #{:live} :to :live
     :input [:map
             (optional name-field)
             (optional public-key-field)
             note-field]
     :record true
     :guards [a-restated-relay-name-is-plain a-restated-relay-key-is-ed25519]
     :edit {:prefill [:name :public_key :note] :fence true}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The relay holds what this restate says; a new public key replaces the old one, and a request signed by the old key is refused."}
     :handler restate-relay
     :display {:label "Restate the relay" :order 1
               :description "Change the name, the public key or the note"}}

    :retire
    {:from #{:live} :to :retired
     :safety {:idempotent true :reversible true :confirm true
              :consequence "No request signed by this relay's key is accepted, and every door on this relay refuses until it is restored."}
     :display {:label "Retire" :style :danger :order 9
               :description "No request signed by this relay's key is accepted until it is restored"}}

    :restore
    {:from #{:retired} :to :live
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Restore" :order 2}}}})

;; ── reading and stamping ───────────────────────────────────────────────

(defn relay-row
  "Relay `id`, as stored, or nil."
  [eng id]
  (when id
    (store/with-tx (:storage eng)
      (fn [tx] (store/load-row (:storage eng) tx :relay (str id) {})))))

(defn seen!
  "Stamp `seen_at` on relay `id` at `now`, only when it is unset or more
  than `seen-every` seconds old: a maintenance write, as a runner link's
  `puller_seen_at` is — no version, no transition, the row read FOR
  UPDATE. → true when it wrote."
  [eng id now]
  (let [^Instant now (or (instant-of now) (Instant/now))
        st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :relay (str id) {:for-update true})]
          (let [seen (seen-at row)]
            (when (or (nil? seen) (.isBefore seen (.minusSeconds now (long seen-every))))
              (store/maintain! :stamp st tx :relay (str id)
                               (assoc (:data row) :seen_at (str now))
                               (:next-flip-at row))
              true)))))))
