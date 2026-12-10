(ns waymark10.server.peering.asks
  "The ask of a mounting engine (docs/spec-peering.md R-1.18b to R-1.18h).

  On engine A, the owner of a peer writes `wants`: what A needs from
  engine B. A sends it as one signed message {wants, hash}, by PUT when
  its row has a url, else in the answer to B's long poll, and writes
  B's answer to `wants_state` (and `refused`).

  On engine B, the ask is recorded in `asked_scope`. B never widens by
  itself beyond the ceiling a person wrote: an ask within `serve_scope`
  applies at once (`give_back`), one within the ceiling too
  (`give_itself`, R-1.18k), and a wider one is ONE held call of
  `peer.restate` for the owner of the row. A new ask withdraws the held call of the one before; the hash of
  an ask a person refused makes no new one; 6 new asks an hour at most.
  An entry may name a power token of this engine in place of a kind,
  with no actions (R-1.18o)."
  (:require [clojure.string :as str]
            [waymark10.server.held-calls :as held]
            [waymark10.server.invoke :as inv]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.outside-principal :as op]
            [waymark10.server.peering.ceiling :as ceiling]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.secrets :as secrets]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.net URLEncoder)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Duration Instant)))

(set! *warn-on-reflection* true)

;; ── the list and its hash ─────────────────────────────────────────────────

(defn entries
  "The scope entries of `ws`, each {kind actions} only, in a fixed order
  (R-8.2), so that one list has one hash."
  [ws]
  (->> ws
       (map (fn [e] {:kind (some-> (:kind e) name str)
                     :actions (vec (sort (distinct (map name (:actions e)))))}))
       (sort-by :kind)
       vec))

(defn hash-of
  "The sha256, in hex, of the JSON of these entries."
  ^String [asked]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes ^String (wire/write-json (vec asked)) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) bs))))

(defn- line [{k :kind ds :actions}]
  (str (some-> k name) (when (seq ds) (str " " (str/join "/" (map name ds))))))

(defn- words [scope]
  (some->> (not-empty scope) (map line) (str/join "; ")))

;; ── engine B: the ask taken ───────────────────────────────────────────────

(def ask-limit
  "How many new asks of one peer this engine takes in an hour (R-1.18e)."
  6)

(def ^:private refused-sentence
  "A person on the other engine refused this ask. The same ask again makes no new held call there.")

(defonce ^:private taken
  ;; peer id → the instants of the new asks taken in the last hour
  (atom {}))

(defn- counted!
  "Count one new ask of peer `id` at `now`, or throw the 429 of R-1.18e."
  [id ^Instant now]
  (let [since (.minus now (Duration/ofHours 1))
        recent (filterv #(.isAfter ^Instant % since) (get @taken id))]
    (when (>= (count recent) (long ask-limit))
      (let [wait (.getSeconds (Duration/between now (.plus ^Instant (first recent) (Duration/ofHours 1))))]
        (throw (p/problem :rate-limited 429 "Too many asks"
                          {:detail (str "This engine takes at most " ask-limit
                                        " new asks of one peer in an hour; send it again later.")
                           :waymark10/headers {"Retry-After" (str (max 1 wait))}}))))
    (swap! taken assoc id (conj recent now))))

(defn- shape-refusal
  "The sentence that refuses a list that is not one of scope entries,
  each with kind and actions only (R-8.2), or nil."
  [raw]
  (when-not (and (sequential? raw) (seq raw) (<= (count raw) 200)
                 (every? (fn [e]
                           (and (map? e)
                                (every? #{:kind :actions} (keys e))
                                (string? (:kind e))
                                (not (str/blank? (:kind e)))
                                (let [a (:actions e)]
                                  (or (nil? a) (and (sequential? a) (every? string? a))))))
                         raw))
    "An ask is a list of scope entries, each with kind and actions only (R-8.2)."))

(defn- judged
  "The sentence of the guard of serve_scope that refuses `asked` here, or
  nil (R-1.18e)."
  [eng asked]
  (let [kinds (into #{"*"} (map name) (keys (inv/resources eng)))
        ;; R-1.18o: a dotted name is a power token, as doors.ask.powers lists them
        tokens (delay (set (servers/nameable-tokens eng)))
        power? #(str/includes? (str (:kind %)) ".")]
    (cond
      (some peers/gives-an-ask? asked)
      "The ask names approval_request create. A peer has no use for it: it cannot ask to widen its own serve grant, and the owner of the peer changes the serve scope with restate."

      (some peers/star-with-actions? asked)
      "A `*` entry in the ask names actions. A `*` entry reads every kind and gives no action; name the kind for an action."

      (some #(and (power? %) (seq (:actions %))) asked)
      (str "The ask names the power " (:kind (first (filter #(and (power? %) (seq (:actions %))) asked)))
           " with actions. A power token takes no actions; name the token alone.")

      :else
      (when-some [e (some #(when-not (if (power? %) (@tokens (:kind %)) (kinds (:kind %))) %) asked)]
        (let [k (:kind e)]
          (if (power? e)
            (str "The ask names the power " k ", and this engine has no power " k " to serve.")
            (str "The ask names " k ", and this engine has no kind " k " to serve.")))))))

(defn- hold-state [eng hid]
  (when-some [hid (some-> hid str not-empty)]
    (let [st (:storage eng)]
      (some-> (store/with-tx st (fn [tx] (store/load-row st tx :held_call hid {})))
              :state name))))

(defn- withdraw! [eng hid]
  ;; R-1.18e: at most one held ask for each peer
  (when (= "held" (hold-state eng hid))
    (try (inv/invoke! eng :held_call (str hid) :withdraw {} {:principal held/engine-actor})
         (catch Exception _ nil))))

(defn- given?
  "Does peer `row`'s serve grant cover `asked`?"
  [row asked]
  (let [d (:data row)]
    (boolean (and (true? (:serve d))
                  (some-> (:serve_grant d) str not-empty)
                  (nil? (op/scope-beyond asked [(vec (:serve_scope d))]))))))

(defn- narrows?
  "Is `asked` given by peer `row` and narrower than its serve_scope of
  this moment (R-1.18d)?"
  [row asked]
  (and (given? row asked)
       (some? (op/scope-beyond (vec (:serve_scope (:data row))) [asked]))))

(defn- owner-lacks
  "The sentence that says what of `asked` the owner of peer `row` does not
  hold on this engine, or nil (R-10.8, ticket 1e1dba26)."
  [eng row asked]
  (ceiling/beyond-the-owner row asked
                          (t/ctx (merge {:principal held/engine-actor
                                         :now ((:now-fn eng))
                                         :services (:services eng)}
                                        (inv/render-hooks eng)))))

(defn- failed-for-the-owner
  "The sentence of an Allow of the held ask of peer `row` refused because
  its owner does not hold what it names, or nil."
  [eng row]
  (let [d (:data row)]
    (when (= "failed" (hold-state eng (:ask_hold d)))
      (owner-lacks eng row (entries (:asked_scope d))))))

(defn- state-of
  "Where the ask of hash `h`, recorded on peer `row`, is now."
  [eng row h]
  (let [d (:data row)]
    (cond
      (given? row (entries (:asked_scope d))) {:wants_state "given"}

      (or (= h (:ask_refused d)) (= "refused" (hold-state eng (:ask_hold d))))
      (do (peers/stamp! eng (:id row) {:ask_refused h})
          {:wants_state "refused" :refused refused-sentence})

      :else (if-some [why (failed-for-the-owner eng row)]
              {:wants_state "refused" :refused why}
              {:wants_state "waiting"}))))

(defn published-state
  "Where the ask recorded on peer `row` is, as this engine's publication
  tells it (R-1.18f, R-1.18g) → {wants_hash wants_state refused?}, or nil
  when it holds no ask. It writes nothing, so a publication's hash moves
  only when the state does."
  [eng row]
  (let [d (:data row)
        h (some-> (:asked_hash d) str not-empty)]
    (when (and h (seq (:asked_scope d)))
      (assoc (cond
               (given? row (entries (:asked_scope d))) {:wants_state "given"}

               (or (= h (:ask_refused d)) (= "refused" (hold-state eng (:ask_hold d))))
               {:wants_state "refused" :refused refused-sentence}

               :else (if-some [why (failed-for-the-owner eng row)]
                       {:wants_state "refused" :refused why}
                       {:wants_state "waiting"}))
             :wants_hash h))))

(defn- shown
  "What the held ask says to the owner (R-1.18d)."
  [d asked lacks]
  ;; the line is cut at 140 characters: the owner's lack goes first, and
  ;; its whole sentence rides the held call's why
  (str (when lacks "The owner does not hold it all, so an Allow is refused. ")
       (or (some-> (:name d) str not-empty) "The other engine")
       " asks to do this here: " (words asked)
       ". Now it may: " (or (when (true? (:serve d)) (words (:serve_scope d))) "nothing") "."))

(defn- hold!
  "ONE held call for the owner of peer `row`: `peer.restate` with serve
  on and serve_scope = `asked`, exactly as the Allow runs it."
  [eng row asked]
  (let [d (:data row)
        lacks (owner-lacks eng row asked)
        h (held/hold-door! eng {:kind :peer :action :restate :id (str (:id row))
                                :body {:serve true :serve_scope asked}
                                :caller (str (:id held/engine-actor))
                                :owner (some-> (:owner d) str not-empty)
                                :why (str "Peer " (:name d) " asks for more than it may do here; "
                                          "the owner of the peer decides (R-1.18d)."
                                          (when lacks (str " " lacks " An Allow is refused with this sentence.")))
                                :shown (shown d asked lacks)})]
    (peers/stamp! eng (:id row) {:ask_hold (some-> (:id h) str)})
    h))

(defn- given-itself!
  "Apply the ask `asked` of peer `id` by the engine door `give_itself`,
  under the ceiling a person wrote; its log entry says so (R-1.18k).
  → true, or nil when the door refuses, and the ask is held whole."
  [eng id asked]
  (let [d (:data (peers/peer-row eng id))
        added (if (true? (:serve d)) (op/scope-beyond asked [(vec (:serve_scope d))]) asked)
        on (let [s (str (:ceiling_at d))] (if (>= (count s) 10) (subs s 0 10) s))
        said (str (or (some-> (:name d) str not-empty) "The other engine")
                  " gave itself this scope under the ceiling that " (:ceiling_by d)
                  " wrote on " on ": " (or (words added) (words asked)) ".")]
    (try (inv/invoke! eng :peer (str id) :give_itself {:serve_scope asked}
                      {:principal (assoc peers/engine-actor :why (subs said 0 (min 1000 (count said))))})
         true
         (catch clojure.lang.ExceptionInfo _ nil))))

(defn take-ask!
  "The ask `msg` ({wants, hash}) of peer `id`'s engine at `now`
  (R-1.18d, R-1.18e) → {wants_state, wants_hash, refused?}. Throws the
  429 of R-1.18e."
  [eng id msg ^Instant now]
  (let [row (peers/peer-row eng id)
        d (:data row)
        raw (:wants msg)]
    (if-some [why (shape-refusal raw)]
      ;; the hash the ask came with, so the asking engine can write it
      {:wants_state "refused" :refused why :wants_hash (:hash msg)}
      (let [asked (entries raw)
            h (hash-of asked)]
        (assoc
         ;; R-1.18c: an equal hash stops a second held call, not a narrowing
         (if (and (= h (:asked_hash d)) (not (narrows? row asked)))
           (state-of eng row h)
           (if-some [why (judged eng asked)]
             {:wants_state "refused" :refused why}
             (do (counted! (str id) now)
                 (withdraw! eng (:ask_hold d))
                 (peers/stamp! eng id {:asked_scope asked :asked_hash h :asked_at (str now) :ask_hold nil})
                 (let [serve-scope (vec (:serve_scope d))]
                   (cond
                     (and (given? row asked) (some? (op/scope-beyond serve-scope [asked])))
                     (do (inv/invoke! eng :peer (str id) :give_back {:serve_scope asked}
                                      {:principal peers/engine-actor})
                         {:wants_state "given"})

                     (given? row asked) {:wants_state "given"}

                     (= h (:ask_refused d)) {:wants_state "refused" :refused refused-sentence}

                     ;; R-1.18k: within the ceiling a person wrote, at once
                     (and (ceiling/within-ceiling? row asked) (given-itself! eng id asked))
                     {:wants_state "given"}

                     :else (do (hold! eng (peers/peer-row eng id) asked)
                               {:wants_state "waiting"}))))))
         :wants_hash h)))))

;; ── engine A: the ask sent ────────────────────────────────────────────────

(defn wants-message
  "The ask of peer `row`, as the other engine takes it: {wants hash}, or
  nil when it mounts nothing or wants nothing."
  [row]
  (let [asked (entries (get-in row [:data :wants]))]
    (when (and (true? (get-in row [:data :mount])) (seq asked))
      {:wants asked :hash (hash-of asked)})))

(defn answered!
  "Write the other engine's answer to the ask of hash `h` on peer `id`
  (R-1.18f)."
  [eng id h {:keys [wants_state refused]}]
  (when (contains? #{"waiting" "given" "refused"} wants_state)
    (peers/stamp! eng id (cond-> {:wants_hash h :wants_state wants_state}
                           (and (= "refused" wants_state) (some-> refused str not-empty))
                           (assoc :refused (let [s (str refused)] (subs s 0 (min 1000 (count s)))))))))

(defn send-wants!
  "PUT peer `id`'s ask to the other engine, and write its answer
  (R-1.18c) → the response, or nil when there is nothing to send."
  [eng id]
  (let [row (peers/peer-row eng id)
        d (:data row)
        url (some-> (:url d) str not-empty)
        k (some->> (:own_key d) (secrets/value-of eng) :value peers/private-key)
        msg (wants-message row)]
    (when (and url k (:remote_id d) msg)
      (let [resp (peers/send! url :put (str "/api/-/peers/" (:remote_id d) "/wants") k
                              (wire/write-json msg))]
        (when (peers/ok? resp)
          (when-some [body (try (wire/read-json (str (:body resp))) (catch Exception _ nil))]
            (answered! eng id (:hash msg) body)))
        resp))))

(defn sweep!
  "Each mounting peer with a url whose ask the other engine has not
  answered, or holds for its person: its ask sent again (R-1.18c,
  R-1.18f)."
  [eng]
  (when (contains? (inv/resources eng) :peer)
    (let [st (:storage eng)]
      (doseq [row (store/with-tx st #(store/query-rows st % :peer {} {:limit 500}))
              :let [d (:data row)
                    msg (wants-message row)]
              :when (and msg
                         (some-> (:url d) str not-empty)
                         (:remote_id d)
                         (not= "retired" (some-> (:state row) name))
                         (or (not= (:hash msg) (:wants_hash d))
                             (= "waiting" (:wants_state d))))]
        (try (send-wants! eng (str (:id row))) (catch Exception _ nil))))))

;; ── the long poll (B dials A) ─────────────────────────────────────────────

(defonce ^:private answers
  ;; peer id → this engine's answer to the ask its last poll carried,
  ;; which the next poll tells (R-1.18c)
  (atom {}))

(defn poll-took!
  "Engine B: take the ask the answer to its poll of peer `id` carried."
  [eng id msg now]
  (when (map? msg)
    (when-some [ans (try (take-ask! eng id msg now) (catch Exception _ nil))]
      (swap! answers assoc (str id) ans))))

(defn- query-of [{:keys [wants_hash wants_state refused]}]
  (str "&wants_hash=" wants_hash "&wants_state=" wants_state
       (when (some-> refused str not-empty)
         (str "&wants_refused=" (URLEncoder/encode (str refused) "UTF-8")))))

(defn poll-query!
  "Engine B: the query of its next poll of peer `id` that tells the state
  of the ask it took, or nil. The answer stays until `poll-told!` drops
  it, so a poll that fails does not lose it."
  [id]
  (some-> (get @answers (str id)) query-of))

(defn poll-told!
  "Engine B: the poll of peer `id` whose query was `q` was answered 200;
  drop the answer it told, unless a newer one took its place."
  [id q]
  (when q
    (swap! answers (fn [m]
                     (if (= q (some-> (get m (str id)) query-of))
                       (dissoc m (str id))
                       m)))))

(defn poll-answered!
  "Engine A: the state of its ask that the other engine's poll of peer
  `id` told, when it names the current one. `refused` arrives decoded."
  [eng id h state refused]
  (when (and (string? h) (not (str/blank? h)))
    (when (= h (:hash (wants-message (peers/peer-row eng id))))
      (answered! eng id h {:wants_state state
                           :refused (when (string? refused) refused)}))))

(defn publication-answered!
  "Engine A: the state of its ask that the other engine's publication
  carried as `wants` (R-1.18f, R-1.18g), when it names the current one."
  [eng id {h :wants_hash :as told}]
  (when (and (string? h) (not (str/blank? h)))
    (when (= h (:hash (wants-message (peers/peer-row eng id))))
      (answered! eng id h told))))
