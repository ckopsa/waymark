(ns waymark10.server.peering.rewrite
  "A remote document as the local engine gives it (docs/spec-peering.md
  R-5.2, § 6, piece 5c).

  THE KIND OF A PATH (R-5.2) is read from the publication alone: the
  kind whose published `href` the path is, or is under, or whose schema
  href (`/api/schemas/{kind}`, § 3) it is. The local engine needs no
  declaration of a remote kind.

  THE REWRITE (§ 6), at any depth of the JSON of an answer or a problem:
  an href — the string of a key `href`, `self` or `of`, or a `links`
  entry — under `/api/` goes through the mount, `/api/-/via/{peer}/`;
  any other href is removed (R-6.2), and an action left without its href
  moves to `unavailable`. A `kind`, an `x-ref` target, an
  `x-options.from` and a remedy's `kind.action` that name a kind the
  peer serves take the `{peer}~` prefix (R-6.1). Prose stays as written
  (R-6.3). The headers `Location` and `Link` go by the same rule
  (R-6.4)."
  (:require [clojure.string :as str]
            [jsonista.core :as j]))

(set! *warn-on-reflection* true)

(defn- text [k] (if (keyword? k) (subs (str k) 1) (str k)))

;; ── the kind of a path (R-5.2) ─────────────────────────────────────────

(defn clean?
  "Is `path`, the part after `/api/-/via/{peer}/`, segments with no
  empty, `.` or `..` one among them?"
  [path]
  (let [segs (str/split (str path) #"/" -1)]
    (and (seq segs) (every? #(not (contains? #{"" "." ".."} %)) segs))))

(defn kind-of
  "R-5.2: the name of the kind whose published href serves `path`, the
  remote engine's own (`/api/…`), by publication `pub`; nil when none
  does."
  [pub path]
  (let [path (str path)]
    (some (fn [[k e]]
            (let [k (text k)
                  h (some-> (:href e) str not-empty)]
              (when (or (= path (str "/api/schemas/" k))
                        (and h (or (= path h) (str/starts-with? path (str h "/")))))
                k)))
          (get-in pub [:discovery :resources]))))

(defn served
  "The names of the kinds publication `pub` serves."
  [pub]
  (let [disc (:discovery pub)]
    (into #{} (map text) (concat (keys (:resources disc)) (:kinds disc)))))

;; ── the rewrite (§ 6) ──────────────────────────────────────────────────

(def shut-reason
  "R-6.2: why an action whose href was removed is unavailable."
  "The remote href leaves its api.")

(defn via
  "R-6.1, R-6.2: `href` through the mount of `peer` when it is under
  /api/; nil for any other."
  [peer href]
  (when (and (string? href) (str/starts-with? href "/api/"))
    (str "/api/-/via/" peer "/" (subs href 5))))

(defn- kind-name
  "`v` with the prefix when it names a served kind, alone or as a ref
  `kind:<id>`."
  [{:keys [peer served]} v]
  (if-some [[_ k more] (when (string? v) (re-matches #"([a-z][a-z0-9_]*)(:.*)?" v))]
    (if (contains? served k) (str peer "~" k more) v)
    v))

(defn- door
  "A remedy `kind.action`, with the prefix when its kind is served."
  [{:keys [peer served]} v]
  (if-some [[_ k a] (when (string? v) (re-matches #"([a-z][a-z0-9_]*)\.(.+)" v))]
    (if (contains? served k) (str peer "~" k "." a) v)
    v))

(declare walk)

(defn- links
  "A `links` value: its string entries through the mount, or gone."
  [{:keys [peer] :as ctx} v]
  (cond
    (map? v) (into {} (keep (fn [[k x]]
                              (if (string? x)
                                (when-some [h (via peer x)] [k h])
                                [k (walk ctx x)])))
                   v)
    (sequential? v) (into [] (keep #(if (string? %) (via peer %) (walk ctx %))) v)
    :else (walk ctx v)))

(defn- remedies [ctx v]
  (if (sequential? v)
    (mapv #(if (string? %) (door ctx %) (walk ctx %)) v)
    (walk ctx v)))

(defn- options
  "An `x-options` map: its `from` named, the rest walked."
  [ctx v]
  (if (map? v)
    (cond-> (walk ctx v)
      (contains? v "from") (assoc "from" (kind-name ctx (get v "from"))))
    (walk ctx v)))

(defn- entry [{:keys [peer] :as ctx} [k x]]
  (case (text k)
    ("href" "self") (if (string? x)
                      (when-some [h (via peer x)] [k h])
                      [k (walk ctx x)])
    "of" [k (or (via peer x) (walk ctx x))]
    "links" [k (links ctx x)]
    "kind" [k (if (string? x) (kind-name ctx x) (walk ctx x))]
    "x-ref" [k (if (string? x) (kind-name ctx x) (walk ctx x))]
    "x-options" [k (options ctx x)]
    "door" [k (if (string? x) (door ctx x) (walk ctx x))]
    ("remedies" "resolved_remedies") [k (remedies ctx x)]
    [k (walk ctx x)]))

(defn- shut
  "R-6.2: map `m` with each action left without an href moved to
  `unavailable`."
  [m]
  (let [acts (get m "actions")
        gone (when (map? acts)
               (keep (fn [[n a]] (when (and (map? a) (not (contains? a "href"))) n)) acts))]
    (if (empty? gone)
      m
      (-> m
          (update "actions" #(apply dissoc % gone))
          (update "unavailable" #(into (if (map? %) % {})
                                       (map (fn [n] [n {"reason" shut-reason}]))
                                       gone))))))

(defn- walk [ctx v]
  (cond
    (map? v) (shut (into {} (keep #(entry ctx %)) v))
    (sequential? v) (mapv #(walk ctx %) v)
    :else v))

(defn document
  "§ 6: JSON value `v`, its keys strings, as a document of `peer`, whose
  publication serves the kinds `served`."
  [peer served v]
  (walk {:peer (str peer) :served (set served)} v))

(def ^:private mapper
  ;; keys stay strings, so a key is written back as it was read
  (j/object-mapper {:bigdecimals true}))

(defn- body
  [peer served b]
  (let [s (some-> b str)
        v (when (and s (re-find #"^\s*[\[{]" s))
            (try (j/read-value s mapper) (catch Exception _ ::opaque)))]
    (if (or (nil? v) (= ::opaque v))
      b
      (j/write-value-as-string (document peer served v) mapper))))

(defn- link-header
  "R-6.4: a Link header with each target through the mount, the others
  gone; nil when none is left."
  [peer v]
  (some->> (str/split (str v) #",\s*(?=<)")
           (keep (fn [part]
                   (when-some [[_ target more] (re-matches #"(?s)\s*<([^>]*)>(.*)" part)]
                     (when-some [h (via peer target)] (str "<" h ">" more)))))
           seq
           (str/join ", ")))

(defn- headers [peer hs]
  (into {}
        (keep (fn [[n v]]
                (case (str/lower-case (text n))
                  "location" (when-some [h (via peer v)] [n h])
                  "link" (when-some [l (link-header peer v)] [n l])
                  [n v])))
        hs))

(defn answer
  "A forwarded answer {:status :headers :body} of `peer`, rewritten (§ 6)."
  [peer served {:keys [status] :as a}]
  {:status status
   :headers (headers peer (:headers a))
   :body (body peer served (:body a))})
