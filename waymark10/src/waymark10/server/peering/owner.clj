(ns waymark10.server.peering.owner
  "Who sees the kinds of a peer (docs/spec-peering.md § 8, R-10.6,
  R-10.10, piece 5b).

  A REMOTE NAME is `{peer}~{kind}`, or `{peer}~{power}` when the part
  after `~` is dotted. It is real when a standing peer of that name
  (live or paused, mounted, not retired) publishes it: a kind in its
  discovery's `resources`, a power in its `doors.ask.powers` (R-8.1).
  A retired peer publishes nothing here, so the entries that name it
  stay on each grant and give nothing; restored, they give sight again
  (R-8.4). An away peer still stands (R-4.7).

  THE OWNER RULE is `admits?`: one branch for each `audience`. `owner`
  admits the owner of the peer and those who act for the owner: a
  delegate or an agent whose acts-for is the owner, and a sitter of a
  seat the owner holds. `engine` admits each caller. Any other value
  admits nobody.

  `sees?` is the one answer for a caller and a remote kind: the peer
  stands and publishes it, the caller's grant names it by name (`*`
  expands to local kinds only, R-8.3), and the owner rule admits the
  caller. A caller with no grant, a person who reads by role, is judged
  by the owner rule alone. peer-surface/merged reads it for discovery;
  the mount (piece 5c) reads it for each forward.

  THE SCOPE GUARDS. grants.clj's `scope-names-real-kinds` and
  `scope-names-real-actions` read `published` and `actions-of`; the
  guard `scope-peer-kinds-are-whole` (R-8.2) is here, and each scope
  door (grant, extend, approval_request, seat) carries it.

  This namespace requires nothing that requires grants, so grants.clj
  can read it."
  (:require [clojure.string :as str]
            [waymark10.guards :as g]
            [waymark10.server.peering.link :as link]
            [waymark10.server.store :as store]
            [waymark10.types :as t]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn- text [k] (if (keyword? k) (subs (str k) 1) (str k)))

(defn- nonblank [v] (some-> v str str/trim not-empty))

;; ── names ──────────────────────────────────────────────────────────────

(defn split
  "[peer name] of a remote name `k`, or nil when `k` names no peer."
  [k]
  (let [s (text k)
        i (str/index-of s "~")]
    (when (and i (pos? i) (< (inc i) (count s)))
      [(subs s 0 i) (subs s (inc i))])))

(defn remote?
  "Does `k` name a kind or a power of a peer?"
  [k]
  (some? (split k)))

(defn power?
  "Does remote name `k` name a power of a peer?"
  [k]
  (boolean (some-> (split k) second (str/includes? "."))))

(defn sweepable
  "The entries of a seat's `stale` list that leave the grant the seat
  wears (grants/worn-scope): each but an entry on a peer's `~` kind or
  power (docs/spec-peering.md R-8.4a, ticket 47f784b7). Such an entry
  stays in the grant whatever a sweep wrote about it, and `sees?` judges
  it on each read against the peer's state then. So a peer that was
  away when the engine started gives sight again when it is back, with
  no restate, and a retired peer's entries give nothing."
  [stale]
  (into [] (remove #(remote? (:kind %))) stale))

;; ── the peers that stand ─────────────────────────────────────────────

(def ^:private standing #{"live" "paused"})

(defn finder
  "A find-rows hook over `eng`'s storage, as a guard's ctx spells :find."
  [eng]
  (let [st (:storage eng)]
    (fn [kind where opts]
      (vec (store/with-tx st #(store/query-rows st % kind (or where {}) (or opts {})))))))

(defn stands?
  "Is peer `row` live or paused, or proposed while it keeps its link
  (R-1.18p), and mounted here?"
  [row]
  (and (or (contains? standing (some-> (:state row) text))
           (link/linked? row))
       (true? (get-in row [:data :mount]))))

(defn publication-of
  "The publication peer `row` holds, read, or nil."
  [row]
  (let [s (some-> (get-in row [:data :surface]) str not-empty)
        pub (when s (try (wire/read-json s) (catch Exception _ nil)))]
    (when (map? pub) pub)))

(defn peer-named
  "The standing peer named `pn`, through `find-rows`, or nil."
  [find-rows pn]
  (when (and find-rows (nonblank pn))
    (some #(when (and (stands? %) (= (str pn) (str (get-in % [:data :name])))) %)
          (try (find-rows :peer {:name (str pn)} {:limit 10})
               (catch Exception _ nil)))))

(defn- entry-in
  "The published entry of remote name `k` in publication `pub`: a
  kind's resources entry, or {} for a power in doors.ask.powers."
  [pub k]
  (when-some [[_ n] (split k)]
    (let [disc (:discovery pub)]
      (if (power? k)
        (when (some #(= n (text %)) (get-in disc [:doors :ask :powers])) {})
        (let [e (get-in disc [:resources (keyword n)])]
          (when (map? e) e))))))

(defn published
  "R-8.1: the entry a standing peer publishes for remote name `k`, or
  nil when none does."
  [find-rows k]
  (when-some [[pn _] (split k)]
    (some-> (peer-named find-rows pn) publication-of (entry-in k))))

(defn published-actions
  "R-8.1: the actions of remote kind `k` as its peer publishes them, as
  a set of strings; nil for a power, or when nothing publishes `k`."
  [find-rows k]
  (when-not (power? k)
    (when-some [e (published find-rows k)]
      (into #{} (map text) (:actions e)))))

(defn last-known
  "The entry the last surface a mounted, unretired peer holds names for
  remote name `k`, or nil. A scope guard reads this, not `published`:
  a peer that is away, or back in proposed while an ask waits, still
  holds the surface it last sent, and a scope naming one of its kinds
  is judged against that surface (ticket ce40b7e3)."
  [find-rows k]
  (or (published find-rows k)
      (when-some [[pn _] (split k)]
        (when (and find-rows (nonblank pn))
          (some #(when (and (not= "retired" (some-> (:state %) text))
                            (true? (get-in % [:data :mount]))
                            (= (str pn) (str (get-in % [:data :name]))))
                   (some-> (publication-of %) (entry-in k)))
                (try (find-rows :peer {:name (str pn)} {:limit 10})
                     (catch Exception _ nil)))))))

(defn last-known-actions
  "The actions of remote kind `k` in its peer's last known surface, as a
  set of strings; nil for a power, or when that surface lacks `k`."
  [find-rows k]
  (when-not (power? k)
    (when-some [e (last-known find-rows k)]
      (into #{} (map text) (:actions e)))))

(defn create-verbs
  "R-5.9: the doors a POST to a remote kind's collection may be, read
  off its published `entry`: the kind's create verb, `create` unless
  the entry names another."
  [entry]
  (or (seq (keep #(some-> % text not-empty) (:create entry))) ["create"]))

(defn door-named?
  "R-5.1: visibility `vis` names `door` on remote kind `full`. A caller
  with no grant is judged by the owner rule alone."
  [vis full door]
  (or (nil? vis) (contains? (get-in (:surface vis) [full :actions]) door)))

(defn actions-of
  "The action names a scope entry on kind `k` may name: a remote kind's
  as its peer's last known surface holds them (R-8.1), a local kind's
  from `names-of`."
  [names-of find-rows k]
  (if (remote? k)
    (last-known-actions find-rows (text k))
    (names-of k)))

(g/defguard scope-peer-kinds-are-whole
  {:judges [:scope]
   :open "A remote kind's rows are on the remote engine, so its narrowing is the serve grant there (docs/spec-peering.md R-8.2, § 14.5); this engine names the kind and its actions only."
   :explain "Narrow a remote kind on the remote engine: this engine does not hold its rows."}
  [_row inp _ctx]
  (if (some (fn [e]
              (let [k (str (:kind e))]
                (when (remote? k)
                  (if (power? k)
                    (some? (:filter e))
                    (some #(some? (get e %)) [:ids :filter :fields :in_domain])))))
            (:scope inp))
    (t/deny)
    (t/allow)))

;; ── the owner rule ───────────────────────────────────────────────────

(defn people-of
  "The people `caller` answers for as an owner. `caller` is
  {:principal :seat-person}: a person answers for themself; an agent
  for the person it acts for (a delegate, a fired seat's sitter); a
  sitter of a seat for the seat's owner, `:seat-person`."
  [{:keys [principal seat-person]}]
  (let [{:keys [type id acts-for]} principal
        seat-person (if (instance? clojure.lang.IDeref seat-person) @seat-person seat-person)]
    (cond-> #{}
      (= :human (or type :human)) (into (keep nonblank) [id])
      (= :agent type) (into (keep nonblank) [acts-for])
      (nonblank seat-person) (conj (nonblank seat-person)))))

(defn admits?
  "R-10.6, R-10.10: may `caller` use the kinds of `peer`? One branch for
  each value of its audience."
  [peer caller]
  (case (or (nonblank (get-in peer [:data :audience])) "owner")
    "engine" true
    "owner" (boolean (when-some [owner (nonblank (get-in peer [:data :owner]))]
                       (contains? (people-of caller) owner)))
    false))

(defn named?
  "R-8.3: does visibility `vis` name remote name `k` by name? A nil
  `vis`, a person who reads by role, holds no grant to name it with."
  [vis k]
  (or (nil? vis) (contains? (:surface vis) (text k))))

(defn caller-of
  "The caller the owner rule judges: `principal`, and the owner of the
  seat `vis` sat in when no wall stopped it, read from `eng` on first
  use."
  [eng principal vis]
  (let [seat (:seat vis)
        st (:storage eng)]
    {:principal principal
     :seat-person (delay
                    (when (and seat (nil? (:reason seat)) st)
                      (some-> (store/with-tx st #(store/load-row st % :seat (str (:id seat)) {}))
                              (get-in [:data :owner]) nonblank)))}))

(defn sees?
  "R-8.1, R-8.3, R-10.6: does `caller` (`caller-of`), whose visibility
  is `vis`, see remote kind `k`? `find-rows` reads the peers."
  [find-rows caller vis k]
  (boolean
   (when-some [[pn _] (split k)]
     (when-some [row (peer-named find-rows pn)]
       (and (some? (some-> (publication-of row) (entry-in k)))
            (named? vis k)
            (admits? row caller))))))
