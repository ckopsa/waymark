(ns waymark10.server.peer-surface
  "The surface another engine publishes here (docs/spec-peering.md § 4,
  piece 4), and its merge into this engine's discovery.

  THE LOCAL ENGINE HASHES (R-4.9). The canonical JSON of a publication,
  sorted keys and no spaces, without what changes with time: the
  discovery's `expires_at` and `surfaces`, each `seen_at`, `checked_at`
  and `expires_at` at any depth, each power's `state` and `available`,
  and `hash` itself. The serving engine's hash is advisory.

  ONE CHANGED SURFACE IS ONE LOGGED MOVE (R-4.10, R-4.11). The same hash
  writes nothing and logs nothing; a new one is the engine door
  `publish` on the peer row. At most one changed publication a minute
  and 60 a day for each peer (R-4.13): a faster one is a 429 with
  Retry-After, and the 61st of a day writes `refused`. A refused
  publication (R-4.3) keeps the surface the row has.

  THE MERGE (R-4.4 to R-4.7). `merged` adds each mounted peer's kinds to
  the well-known document under `{peer}~`, as the caller's grant admits
  them; router.clj calls it one time, in `well-known`. `ask-merged` adds
  their ask vocabulary to discover's `doors.ask`, and `powers-merged`
  their tools to waymark_powers' document. A dark power is kept in
  memory from `hello` (R-4.12), never in the publication."
  (:require [clojure.string :as str]
            [waymark10.server.grants :as grants]
            [waymark10.server.invoke :as inv]
            [waymark10.server.peering.asks :as asks]
            [waymark10.server.peering.owner :as owner]
            [waymark10.server.peering.rewrite :as rewrite]
            [waymark10.server.peers :as peers]
            [waymark10.server.problems :as p]
            [waymark10.server.store :as store]
            [waymark10.time :refer [instant-of]]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.time Duration Instant)))

(set! *warn-on-reflection* true)

(defn- text [k] (if (keyword? k) (subs (str k) 1) (str k)))

;; ── the hash ───────────────────────────────────────────────────────────

(defn- canonical
  "`v` with each map's keys as strings, sorted."
  [v]
  (cond
    (map? v) (into (sorted-map) (map (fn [[k x]] [(text k) (canonical x)])) v)
    (sequential? v) (mapv canonical v)
    :else v))

(def ^:private timely
  "The keys that change with time, left out at any depth."
  #{"seen_at" "checked_at" "expires_at"})

(defn- timeless [v]
  (cond
    (map? v) (into (sorted-map) (keep (fn [[k x]] (when-not (timely k) [k (timeless x)]))) v)
    (sequential? v) (mapv timeless v)
    :else v))

(defn- unlit
  "The powers document without the liveness of each power."
  [powers]
  (reduce (fn [pw sect]
            (cond-> pw
              (map? (get pw sect))
              (update sect update-vals #(if (map? %) (dissoc % "state" "available") %))))
          powers ["links" "actions"]))

(defn- sha256 ^String [^String s]
  (let [bs (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and (long %) 0xff)) bs))))

(defn hash-of
  "R-4.9: the sha256 of publication `pub`'s canonical JSON, without what
  changes with time."
  [pub]
  (let [c (canonical pub)]
    (sha256 (wire/write-json
             (timeless (cond-> (dissoc c "hash")
                         (map? (get c "discovery")) (update "discovery" dissoc "expires_at" "surfaces")
                         (map? (get c "powers")) (update "powers" unlit)))))))

;; ── the publication ───────────────────────────────────────────────────

(defn- names-of
  "Each kind, domain, power token and tool a publication names."
  [{:keys [discovery powers]}]
  (concat (map text (:kinds discovery))
          (map text (keys (:resources discovery)))
          (map text (:domains discovery))
          (for [sect [:links :actions "links" "actions"]
                [tool e] (get powers sect)
                n (cons tool (when (map? e) (cons (:token e) (map :capability (:powers e)))))
                :when (some? n)]
            (text n))))

(defn refusal
  "R-4.3: the one sentence a publication is refused with, or nil."
  [pub]
  (cond
    (not= 1 (:protocol pub))
    "This engine speaks protocol 1 with its peers, and the publication names another."

    (not= "10" (str (:waymark pub)))
    "This engine is waymark 10, and the publication names another."

    (some #(str/includes? % "~") (names-of pub))
    "A kind, domain, power token or tool of the publication contains ~, which names a peer's kinds on this engine."))

(defn- refused!
  "Write `sentence` to peer `id`'s `refused`: a maintenance write, as
  `seen_at`'s is."
  [eng id sentence]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx :peer (str id) {:for-update true})]
          (when-not (= sentence (get-in row [:data :refused]))
            (store/maintain! :stamp st tx :peer (str id)
                             (assoc (:data row) :refused sentence)
                             (:next-flip-at row))))))))

(def per-day
  "How many changed publications one peer makes in a day (R-4.13)."
  60)

(def every-seconds
  "How many seconds apart two changed publications of one peer are."
  60)

(defonce ^:private taken
  ;; peer id → the instants of its changed publications taken, oldest first
  (atom {}))

(defn- slow! [secs why]
  (throw (p/problem :rate-limited 429 "Too many publications"
                    {:detail why
                     :waymark10/headers {"Retry-After" (str (max 1 (long secs)))}})))

(defn- take-one!
  "Take one changed publication of peer `id` at `now`, or throw the 429
  of R-4.13."
  [eng id ^Instant now]
  (let [day-ago (.minusSeconds now 86400)
        recent (filterv #(.isAfter ^Instant % day-ago) (get @taken (str id)))
        ^Instant last (peek recent)]
    (cond
      (and last (.isAfter last (.minusSeconds now (long every-seconds))))
      (slow! (- (long every-seconds) (.getSeconds (Duration/between last now)))
             "This peer published a changed surface less than a minute ago; send the latest one after Retry-After.")

      (>= (count recent) (long per-day))
      (let [why "This peer published 60 changed surfaces within a day; the last good one is kept."]
        (refused! eng id why)
        (slow! (.getSeconds (Duration/between now (.plusSeconds ^Instant (first recent) 86400))) why))

      :else
      (swap! taken assoc (str id) (conj recent now)))))

(defonce ^:private counted
  ;; peer id → the hash of its last publication take-one! counted
  (atom {}))

(defn- narrower?
  "Does publication `pub` drop a kind or a power of the surface peer `row`
  holds, and name none it does not hold (R-4.13)? A narrower one is taken
  at once: a kind given back leaves this engine's discovery with no wait."
  [row pub]
  (when-some [old (some-> (get-in row [:data :surface]) str not-empty
                          (#(try (wire/read-json %) (catch Exception _ nil))))]
    (let [old (canonical old)
          new (canonical pub)
          kinds #(set (get-in % ["discovery" "kinds"]))
          tools #(set (mapcat (fn [s] (keys (get-in % ["powers" s]))) ["links" "actions"]))]
      (and (map? old)
           (every? (kinds old) (kinds new))
           (every? (tools old) (tools new))
           (or (not= (kinds old) (kinds new)) (not= (tools old) (tools new)))))))

(defn publish!
  "The judgment of PUT /api/-/peers/{id}/surface (R-4.1, R-4.3, R-4.10,
  R-4.11, R-4.13): publication `pub` from peer `row` at `now` → {:peer
  :outcome}. Throws the 422 or the 429."
  [eng row pub now]
  (let [id (str (:id row))
        now (or (instant-of now) (Instant/now))
        answer (fn [outcome] {:peer (get-in row [:data :name]) :outcome outcome})]
    (when-some [why (refusal pub)]
      (refused! eng id why)
      (throw (p/problem :invalid 422 "Publication refused" {:detail why})))
    ;; where this engine's ask is, as the other engine tells it (R-1.18f)
    (when (map? (:wants pub))
      (asks/publication-answered! eng id (:wants pub)))
    (let [h (hash-of pub)]
      (if (= h (get-in row [:data :surface_hash]))
        (answer "unchanged")
        ;; a narrower one, and one that restores the surface last
        ;; counted, is no new change: neither waits (R-4.13)
        (do (when-not (or (narrower? row pub) (= h (get @counted id)))
              (take-one! eng id now)
              (swap! counted assoc id h))
            (inv/invoke! eng :peer id :publish
                         {:surface (wire/write-json pub) :surface_hash h}
                         {:principal peers/engine-actor})
            (answer "mirrored"))))))

;; ── dark doors ────────────────────────────────────────────────────────

(defn dark-of
  "The tools peer `id` last said are dark (R-4.12), from memory."
  [id]
  (get @peers/dark (str id) #{}))

(defn lit
  "Power `entry` of `tool` from peer `row`, as this engine lists it: a
  dark one with available false and its reason (R-4.12)."
  [row tool entry]
  (if (contains? (dark-of (:id row)) (text tool))
    (assoc entry :available false
           :reason (str "The server of this power on " (get-in row [:data :name]) " is dark."))
    entry))

;; ── the merge ─────────────────────────────────────────────────────────

(defn- now-of ^Instant [eng]
  (or (some-> (:now-fn eng) (#(%)) instant-of) (Instant/now)))

(defn- mounted
  "Each peer that mounts here and holds a surface, as [row publication].
  A peer that never published, or is retired, lists nothing (R-4.7)."
  [eng]
  (if-not (contains? (inv/resources eng) :peer)
    []
    (let [st (:storage eng)]
      (vec (for [row (vec (store/with-tx st #(store/query-rows st % :peer {} {:limit 500})))
                 :when (contains? #{"live" "paused"} (some-> (:state row) name))
                 :when (true? (get-in row [:data :mount]))
                 :let [s (some-> (get-in row [:data :surface]) str not-empty)
                       pub (when s (try (wire/read-json s) (catch Exception _ nil)))]
                 :when (map? pub)]
             [row pub])))))

(defn- strung
  "JSON value `v` with its keys strings, as rewrite/document reads it."
  [v]
  (cond
    (map? v) (into {} (map (fn [[k x]] [(text k) (strung x)])) v)
    (sequential? v) (mapv strung v)
    :else v))

(defn- keyed
  "JSON value `v` with its keys keywords again, as wire/read-json gave it."
  [v]
  (cond
    (map? v) (into {} (map (fn [[k x]] [(keyword k) (keyed x)])) v)
    (sequential? v) (mapv keyed v)
    :else v))

(defn- with-peer
  "`doc` with the kinds of one peer that `caller` sees (R-4.4, R-4.5):
  the ones its grant names by name, when the owner rule admits it
  (R-8.3, R-10.6). The open vocabulary names no remote kind."
  [doc vis caller now [row pub]]
  (let [pn (str (get-in row [:data :name]))
        pre #(str pn "~" (text %))
        disc (:discovery pub)
        served (set (map text (:kinds disc)))
        ks (if (owner/admits? row caller)
             (filterv #(owner/named? vis (pre %)) (sort served))
             [])
        own (set ks)
        link {:name pn
              :state (if (= "connected" (peers/link-of row now)) "connected" "away")
              :seen_at (get-in row [:data :seen_at])}
        entry (fn [k]
                (let [e (keyed (rewrite/document pn served
                                                 (strung (get-in disc [:resources (keyword k)]))))]
                  (cond-> (assoc e :peer link)
                    (:domain e) (update :domain pre))))]
    (if (empty? ks)
      doc
      (cond-> (-> doc
                  (update :kinds #(vec (sort (into (vec %) (map pre) ks))))
                  (update :resources #(into (or % (sorted-map)) (map (juxt pre entry)) ks)))
        (seq (:domains disc))
        (update :domains #(vec (sort (distinct (into (vec %) (map pre) (:domains disc))))))

        (some own (map text (:decisions disc)))
        (update :decisions #(vec (sort (into (vec %) (comp (map text) (filter own) (map pre))
                                             (:decisions disc)))))))))

(defn merged
  "R-4.5: the well-known document `doc`, as `principal` with `vis` reads
  it, with the kinds of each peer that publishes here that the caller
  sees (owner/sees?'s rule, R-10.6). router.clj's one call."
  [eng vis principal doc]
  (let [now (now-of eng)
        caller (owner/caller-of eng principal vis)]
    (reduce #(with-peer %1 vis caller now %2) doc (mounted eng))))

;; ── the ask vocabulary and the powers ─────────────────────────────────

(defn- prefixed
  "Map `m` with each key under `{pn}~`."
  [pn m]
  (into {} (map (fn [[k v]] [(str pn "~" (text k)) v])) m))

(defn ask-merged
  "R-4.5: discover's ask vocabulary {:powers :constraints :globs} with
  each mounted peer's `doors.ask` powers, constraints and
  glob_constraints under `{peer}~`. The anchor and the seat stay this
  engine's; mcp/surface.clj's `ask-door` is the one call."
  [eng {:keys [powers constraints globs]}]
  (reduce (fn [acc [row pub]]
            (let [pn (str (get-in row [:data :name]))
                  ask (get-in pub [:discovery :doors :ask])]
              (-> acc
                  (update :powers #(vec (sort (distinct (into % (map (fn [tk] (str pn "~" (text tk))))
                                                              (:powers ask))))))
                  (update :constraints into (prefixed pn (:constraints ask)))
                  (update :globs into (prefixed pn (:glob_constraints ask))))))
          {:powers (vec powers)
           :constraints (into (sorted-map) constraints)
           :globs (into (sorted-map) globs)}
          (mounted eng)))

(defn- remote-power
  "Power entry `e` of peer `pn` as this engine lists it: its href through
  the peer, and each power token it names under `{pn}~`."
  [pn e]
  (let [pre #(some->> % text (str pn "~"))]
    (cond-> (keyed (rewrite/document pn #{} (strung e)))
      (some? (:capability e)) (update :capability pre)
      (some? (:token e)) (update :token pre)
      (sequential? (:powers e))
      (update :powers (partial mapv #(cond-> % (some? (:capability %)) (update :capability pre)))))))

(defn powers-merged
  "R-4.12: waymark_powers' document `doc`, as `principal` with `vis`
  reads it, with each tool of each mounted peer whose `{peer}~` power
  `vis` holds and whose owner rule admits the caller (R-10.6), named
  `{peer}~tool`; a dark one is listed with available false and its
  reason (`lit`). mcp/surface.clj's `powers` and routes/gate.clj's
  GET /api/-/gate are its two calls, so the two surfaces agree."
  [eng vis principal doc]
  (let [caller (owner/caller-of eng principal vis)]
    (reduce (fn [doc [row pub]]
              (let [pn (str (get-in row [:data :name]))]
                (if-not (owner/admits? row caller)
                  doc
                  (reduce (fn [doc [sect tool e]]
                            (let [e' (remote-power pn e)
                                  tokens (remove nil? (list* (:capability e') (:token e')
                                                             (map :capability (:powers e'))))]
                              (if (some #(grants/capability-entry vis %) tokens)
                                (assoc-in doc [sect (str pn "~" (text tool))] (lit row tool e'))
                                doc)))
                          doc
                          (for [sect [:links :actions]
                                [tool e] (get-in pub [:powers sect])
                                :when (map? e)]
                            [sect tool e])))))
            doc (mounted eng))))

(defn- first-sentence
  "The words of `s` up to and with its first full stop."
  [s]
  (let [s (str s)]
    (or (re-find #"(?s)^.*?[.!?](?=\s|$)" s) s)))

(defn powers-narrowed
  "waymark_powers' document `doc`, already the grant's, narrowed by the
  tool's two optional arguments (ticket 8af6d816): `tools` keeps the
  named entries of :links and :actions, each whole, and lists every
  other name under :absent — one word for a tool the grant does not
  admit and for one no live server serves; `include \"index\"` answers
  each entry as its capability and its description's first sentence,
  with no input and no href. With neither, `doc` itself. A `tools` that
  is not 1 to 20 names, or an `include` other than full or index, is a
  422. mcp/surface.clj's `powers` and the two GET routes call it after
  `powers-merged`, so an argument only narrows what the caller reads."
  [doc {:keys [tools include]}]
  (when (and (some? include) (not (#{"full" "index"} (str include))))
    (throw (p/problem :invalid-argument 422 "Invalid argument"
                      {:detail (str "include must be \"full\" or \"index\", not "
                                    (pr-str include) ".")
                       :argument "include"
                       :given include
                       :enum ["full" "index"]})))
  (when (and (some? tools)
             (not (and (sequential? tools) (<= 1 (count tools) 20)
                       (every? string? tools))))
    (throw (p/problem :invalid-argument 422 "Invalid argument"
                      {:detail "tools must be an array of 1 to 20 tool names."
                       :argument "tools"
                       :given tools})))
  (let [index? (= "index" (some-> include str))]
    (if (and (nil? tools) (not index?))
      doc
      (let [wanted (some->> tools (map str) distinct vec)
            shape (fn [e]
                    (if (and index? (map? e))
                      (cond-> {:capability (:capability e)
                               :description (first-sentence (:description e))}
                        (contains? e :available) (assoc :available (:available e)))
                      e))
            section (fn [m]
                      (into {}
                            (keep (fn [[k e]]
                                    (when (or (nil? wanted) (some #{(name k)} wanted))
                                      [k (shape e)])))
                            m))
            served (set (map name (concat (keys (:links doc)) (keys (:actions doc)))))]
        (cond-> (assoc doc
                       :links (section (:links doc))
                       :actions (section (:actions doc)))
          wanted (assoc :absent (vec (remove served wanted))))))))
