(ns waymark10.server.patch
  "An edit door takes a patch (ticket 5120da15). An action that declares
  `:edit {:prefill [fields]}` already says which of its input fields the
  row answers; this namespace makes that declaration the caller's
  saving too, once, in the invoke path and not per kind.

  A PATCH IS ASKED FOR. The rules below hold only when the input
  carries the top-level key `\"patch\": true`, which the framework
  strips before validation. Without it the input is wholesale exactly
  as ever: an omitted field is omitted, and a door whose law clears an
  omitted optional still clears it.

  - OMITTED MEANS UNCHANGED. A prefill field the input leaves out takes
    the row's stored value before validation, so the guards and the
    handler read a whole input, and a whole input works as ever. A
    field the row never stored stays absent, so its schema default (or
    its requiredness) judges it, as at any door.
  - LIST DELTAS. A prefill field whose schema is a list may arrive as
    {\"add\": [...], \"remove\": [...]}: remove first, by whole value,
    then add appended. A remove naming an entry the list does not hold
    refuses `patch-miss`, so a delta computed against a stale read
    never silently does nothing. One rule for every kind: no keyed or
    partial match of map entries.
  - MAPS MERGE. A prefill field whose schema is a map takes the given
    keys over the stored ones, nested maps the same way, to any depth.
    A nested {\"add\", \"remove\"} over a stored list is a list delta
    and resolves as a top-level one does, `patch-miss` and all.
  - A MAP DROPS A KEY BY NAME (ticket 1567104d). A given map, at any
    depth, may carry the entry `\"$remove\": [keys]`: each named key
    leaves the stored map at that level, matched by name, before the
    map's other given keys merge over what is left. A key the stored
    map does not hold refuses `patch-miss`, as a list delta does.
    Not `null`: a map field may store `null` (a seat's `inbox` is
    `[:maybe [:map ...]]`, its `held_call` `[:maybe [:enum ...]]`),
    so `null` must stay a value. And not a marker value under the key
    itself: a key's value may be any map. `$` begins no kind, field or
    action name, so no declared key reads as the form; a map whose keys
    are free text cannot set a key spelled `$remove` by a patch, and
    sets it whole, without `patch`.
  - THE FENCE NAMES THE FIELDS. A caller that presents the version it
    read (If-Match, `if_version`) and is stale refuses `stale`, naming
    the prefill fields that moved since, read from the retained
    document of the write that left that version where the kind
    retains one (:retain {:data true}).

  Pure over (action, stored data, body): no storage of its own."
  (:require [clojure.string :as str]
            [waymark10.schema :as schema]
            [waymark10.server.problems :as p]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn prefill
  "The fields an edit door's input is about, or nil for a door that
  declares none."
  [defn']
  (seq (get-in defn' [:edit :prefill])))

(defn patch?
  "Whether a body asks for patch semantics: `\"patch\": true` at its top."
  [body]
  (and (map? body)
       (true? (if (contains? body :patch) (get body :patch) (get body "patch")))))

(defn strip
  "The body without its `patch` flag, which no door's input declares."
  [body]
  (if (map? body) (dissoc body :patch "patch") body))

(defn- canon
  "A value as a comparison reads it: keys and keyword values as names,
  so a stored entry and a typed one agree whichever reader spelled
  them."
  [v]
  (cond
    (keyword? v) (name v)
    (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (name k) (str k))
                                        (canon x)]))
                   v)
    (sequential? v) (mapv canon v)
    (set? v) (into #{} (map canon) v)
    :else v))

(defn- shape
  ":list, :map or nil: how a patch may name this input field."
  [form k]
  (let [s (schema/field-schema form k)
        head (when (vector? s) (first s))]
    (cond
      (#{:vector :sequential :set} head) :list
      (#{:map :map-of} head) :map
      :else nil)))

(defn- delta?
  [v]
  (and (map? v)
       (seq v)
       (every? #{"add" "remove"} (map name (keys v)))))

(defn- patch-miss [action field entry]
  (p/problem :patch-miss 409 "Patch miss"
             {:detail (str "remove names " (wire/write-json (canon entry))
                           ", which " (name field) " does not hold. Re-read "
                           "the row and patch against what it holds.")
              :action-attempted action
              :field (name field)
              :entry entry}))

(defn- listed [action field v]
  (cond
    (nil? v) []
    (sequential? v) (vec v)
    :else (throw (p/schema-invalid action
                                   {field ["add and remove take lists"]}))))

(defn- resolve-list
  "The stored list with a delta applied: every remove first, each by
  whole value and each refusing when absent, then the adds appended."
  [action field stored d]
  (let [pick #(or (get d %) (get d (name %)))
        kept (reduce (fn [xs entry]
                       (let [c (canon entry)]
                         (if (some #(= c (canon %)) xs)
                           (filterv #(not= c (canon %)) xs)
                           (throw (patch-miss action field entry)))))
                     (vec (or stored []))
                     (listed action field (pick :remove)))]
    (into kept (listed action field (pick :add)))))

(defn- removal?
  "Whether a given map's key is the `$remove` form, however spelled."
  [k]
  (= "$remove" (if (keyword? k) (name k) (str k))))

(defn- unkeyed
  "The stored map without each key `names` lists, matched by name; a key
  it does not hold refuses `patch-miss`."
  [action path stored names]
  (reduce (fn [m entry]
            (let [c (canon entry)]
              (if-some [k (first (filter #(= c (canon %)) (keys m)))]
                (dissoc m k)
                (throw (patch-miss action (str/join "." (map name path)) entry)))))
          stored
          names))

(defn- merged
  "The stored value with the given one over it: maps key by key, to any
  depth, less the keys a `$remove` names, and a delta over a stored list
  resolved in place. `path` names the field down to here, for a miss to
  say where."
  [action path stored given]
  (cond
    (and (sequential? stored) (delta? given))
    (resolve-list action (str/join "." (map name path)) stored given)

    (map? given)
    (let [gone (some (fn [[k v]] (when (removal? k) [v])) given)
          base (cond-> (if (map? stored) stored {})
                 gone (as-> m (unkeyed action path m
                                       (listed action (str/join "." (map name path))
                                               (first gone)))))]
      (reduce-kv (fn [m k v]
                   (if (removal? k)
                     m
                     (assoc m k (merged action (conj path k) (get base k) v))))
                 base
                 given))

    :else given))

(defn resolve-input
  "The whole input an edit door's patch means, against the row's stored
  (wire-shaped) data. A door with no prefill, or a body that names
  every field whole, comes back as given."
  [defn' stored body]
  (if-not (map? body)
    body
    (let [form (:input defn')
          action (:name defn')
          stored (or stored {})]
      (reduce (fn [b f]
                (let [s (get stored f)]
                  (if-not (contains? b f)
                    (cond-> b (some? s) (assoc f s))
                    (let [v (get b f)]
                      (case (shape form f)
                        :list (cond-> b
                                (delta? v) (assoc f (resolve-list action f s v)))
                        :map (cond-> b
                               (map? v) (assoc f (merged action [f] s v)))
                        b)))))
              body
              (prefill defn')))))

(defn changes
  "What an edit would change, for the person who decides a held call:
  of the `named` fields, each whose resolved value differs from the
  stored one, a list as {:added :removed} and anything else as
  {:before :after}. A field named at its stored value is no change."
  [stored resolved named]
  (into {}
        (keep (fn [f]
                (let [before (get stored f)
                      after (get resolved f)]
                  (when (not= (canon before) (canon after))
                    [f (if (and (sequential? after)
                                (or (nil? before) (sequential? before)))
                         (let [b (into #{} (map canon) before)
                               a (into #{} (map canon) after)]
                           {:added (filterv #(not (b (canon %))) after)
                            :removed (filterv #(not (a (canon %))) before)})
                         {:before before :after after})]))))
        named))

(def ^:private few-entries
  "How far a list sent whole may stray from the stored one and still
  read as a delta in disguise: fewer changed entries than half the
  stored list."
  2)

(defn whole-lists
  "The advisory a patch earns when it sends a list field WHOLE that
  differs from the stored list by a few entries (ticket 226b8f1a): the
  person who taps a held call then reads the whole list with the
  change buried in it, where {add, remove} reads as the change. → one
  warning naming each such field, its changed entries and the delta
  body to send instead, or nil."
  [defn' stored body]
  (when (map? body)
    (let [form (:input defn')
          near (keep (fn [f]
                       (let [v (get body f)
                             s (get stored f)]
                         (when (and (= :list (shape form f))
                                    (sequential? v) (sequential? s)
                                    (seq s))
                           (let [{:keys [added removed]} (get (changes stored {f v} [f]) f)
                                 n (+ (count added) (count removed))]
                             (when (and (pos? n) (< (* few-entries n) (count s)))
                               {:field f :added added :removed removed})))))
                     (prefill defn'))]
      (when (seq near)
        {:name :list-sent-whole
         :reason (str (str/join
                       "; "
                       (map (fn [{:keys [field added removed]}]
                              (str (name field) " is sent whole but changes "
                                   (+ (count added) (count removed))
                                   " of its " (count (get stored field))
                                   " stored entries. Send "
                                   (wire/write-json
                                    {"patch" true
                                     (name field) (cond-> {}
                                                    (seq added) (assoc "add" (canon added))
                                                    (seq removed) (assoc "remove" (canon removed)))})
                                   " instead"))
                            near))
                      ", so the call reads as its change. Acknowledge "
                      "list-sent-whole to send it whole.")
         :remedies []
         :fields (mapv (fn [{:keys [field added removed]}]
                         {:field (name field) :added added :removed removed})
                       near)}))))

(defn whole-refusal
  "The schema-invalid refusal of an edit door. When the input was sent
  without `patch` and lacks a prefill field the door requires (ticket
  226b8f1a), it names `\"patch\": true` as the remedy, so a caller that
  meant to change one field is told how, and not only what is missing."
  [defn' patch? body errors]
  (let [missing (when (and (prefill defn') (not patch?) (map? errors))
                  (filterv #(and (contains? errors %)
                                 (not (contains? (or body {}) %)))
                           (prefill defn')))]
    (if (empty? missing)
      (p/schema-invalid (:name defn') errors)
      (p/problem :schema-invalid 422 "Input failed validation"
                 {:detail (str "Without \"patch\": true this door's input is "
                               "whole, and it lacks "
                               (str/join ", " (map name missing))
                               ". To change only some fields, send "
                               "\"patch\": true and name only what changes: a "
                               "field you leave out keeps its stored value, "
                               "and a list takes {\"add\": [...], \"remove\": [...]}.")
                  :action-attempted (:name defn')
                  :errors errors
                  :remedy {:patch true}}))))

(defn read-version
  "The version an If-Match names, `W/\"kind-id-vN\"` or a bare N, or
  nil."
  [if-match]
  (some->> (some-> if-match str str/trim)
           (re-find #"^(?:.*-v)?(\d+)\"?$")
           second
           parse-long))

(defn moved
  "The prefill fields that moved between the version a caller read and
  the row as it stands (`current`, wire-shaped), or nil when that
  cannot be said. The log is newest-last and each transition advanced
  the version by one, so the write that left `read-v` is the one
  `row-v - read-v` from the end, and its retained document is what the
  caller read. A kind that retains none names no fields."
  [defn' transitions read-v row-v current]
  (let [ts (vec transitions)
        i (when (and read-v row-v (< read-v row-v))
            (- (count ts) (- row-v read-v) 1))]
    (when (and i (< -1 i (count ts)))
      (when-some [before (:after (nth ts i))]
        (vec (sort (keep (fn [f]
                           (when (not= (canon (get before f))
                                       (canon (get current f)))
                             (name f)))
                         (prefill defn'))))))))

(defn stale
  "The refusal of an edit whose caller read an older version."
  [action resource moved]
  (p/problem :stale 412 "Stale"
             {:detail (str "The row changed"
                           (when (seq moved)
                             (str " in " (str/join ", " moved)))
                           " since the version you read. Re-read it and "
                           "patch against what it holds.")
              :action-attempted action
              :resource resource
              :moved (vec moved)}))

(defn door-js
  "An edit door's advertised input: an optional boolean `patch`, and
  prose that says what it asks for, so an agent learns the patch from
  the envelope and from waymark_schema alike. Without `patch` the input
  is the door's whole input, so what it requires stays required."
  [js defn']
  (let [props (:properties js)
        prop (fn [f] (get props f (get props (name f))))
        fields (filter prop (prefill defn'))
        ;; a nullable list is ["array" "null"] or an anyOf with an array
        ;; in it: still a list a delta may name
        array? (fn array? [p]
                 (let [t (:type p)]
                   (or (= "array" t)
                       (and (sequential? t) (some #{"array"} t))
                       (some array? (concat (:anyOf p) (:oneOf p))))))]
    (if (empty? fields)
      js
      (let [lists (filter #(array? (prop %)) fields)
            object? (fn object? [p]
                      (let [t (:type p)]
                        (or (= "object" t)
                            (and (sequential? t) (some #{"object"} t))
                            (some object? (concat (:anyOf p) (:oneOf p))))))
            maps (filter #(object? (prop %)) fields)
            prose (str "An edit. Send \"patch\": true and a field you leave out "
                       "keeps its stored value, so name only what changes ("
                       (str/join ", " (map name fields)) ")."
                       (when (seq lists)
                         (str " A list field (" (str/join ", " (map name lists))
                              ") then also takes {\"add\": [...], \"remove\": [...]}: "
                              "remove matches whole entries and runs first, and "
                              "an entry the list does not hold refuses patch-miss. "
                              "To change one entry, send {\"patch\": true, \""
                              (name (first lists))
                              "\": {\"remove\": [the old entry], \"add\": [the new one]}}"
                              " and not the whole list: a list sent whole that "
                              "changes a few entries refuses advisorily "
                              "(list-sent-whole), naming the delta to send."))
                       (when (seq maps)
                         (str " A map field (" (str/join ", " (map name maps))
                              ") merges key by key, to any depth. To remove a key, "
                              "name it in \"$remove\" at its level: {\"patch\": true, \""
                              (name (first maps))
                              "\": {\"$remove\": [\"a key\"]}}; a key the map does "
                              "not hold refuses patch-miss."))
                       " Without patch the input is whole, as stated."
                       " With it, pass the version you read as if_version "
                       "(If-Match over HTTP) and a stale write refuses, naming "
                       "what moved.")]
        (-> js
            (assoc :description (if-some [d (:description js)]
                                  (str d "\n\n" prose)
                                  prose))
            (assoc-in [:properties :patch]
                      {:type "boolean"
                       :description (str "true: a field you leave out keeps its "
                                         "stored value, a list takes "
                                         "{add, remove}, and a map drops "
                                         "the keys a \"$remove\" names.")}))))))
