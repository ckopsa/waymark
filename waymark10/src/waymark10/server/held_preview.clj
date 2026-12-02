(ns waymark10.server.held-preview
  "What a held call will do, as a deck card reads it (ticket f442815b).
  An app registers a preview hook per tool name; the mint calls it once,
  when the hold is minted, and stores its answer on the held call as
  `preview`. A hook that throws, answers no map, or was never
  registered stores the fallback, so a card never reads as safe
  because nobody said. Secret-marked arguments never reach a hook.
  Its own namespace so held_calls stays under its ns-size entry
  (ci/ns-size-grandfather.edn)."
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

(defonce ^:private hooks (atom {}))

(defn register!
  "Register `f` as the preview of the tool named `tool`, the prefixed
  name the power door resolves (`emila__send`). `f` is (fn [input] →
  {:target str :change str :counts {:before n :after n} :warnings [str]
  :risk \"low\"|\"medium\"|\"high\"}). A second registration replaces
  the first."
  [tool f]
  (swap! hooks assoc (str tool) f)
  (str tool))

(defn unregister!
  "Forget the preview of `tool`."
  [tool]
  (swap! hooks dissoc (str tool))
  nil)

(def fallback
  "What a held call stores when its tool has no preview it can trust."
  {:risk "medium" :warnings ["No preview: check the arguments"]})

(def field
  "The `preview` field of held_call, in both its schemas."
  [:maybe
   [:map
    [:target {:optional true :x-display {:label "Target"}}
     [:maybe [:string {:max 200}]]]
    [:change {:optional true :x-display {:label "Change"}}
     [:maybe [:string {:max 500}]]]
    [:counts {:optional true :x-display {:label "Counts"}}
     [:maybe [:map
              [:before {:optional true :x-display {:label "Before"}} [:maybe :int]]
              [:after {:optional true :x-display {:label "After"}} [:maybe :int]]]]]
    [:warnings {:optional true :x-display {:label "Warnings"}}
     [:maybe [:vector [:string {:max 200}]]]]
    [:risk {:x-display {:label "Risk"}} [:enum "low" "medium" "high"]]]])

(defn- secret-prop?
  "A tool argument marked secret: writeOnly, x-secret, x-secret-ref, or
  a password format, in either key spelling a tool schema arrives in."
  [prop]
  (and (map? prop)
       (boolean
        (some (fn [k] (let [v (or (get prop k) (get prop (name k)))]
                        (if (= k :format) (= "password" (some-> v name)) (true? v))))
              [:writeOnly :x-secret :x-secret-ref :secret :format]))))

(defn secret-arguments
  "The argument names `input-schema` marks secret → a set of keywords."
  [input-schema]
  (into #{}
        (keep (fn [[k prop]] (when (secret-prop? prop) (keyword (name k)))))
        (or (get input-schema :properties) (get input-schema "properties"))))

(defn without-secrets
  "`input` with every argument `input-schema` marks secret removed."
  [input-schema input]
  (apply dissoc (or input {}) (secret-arguments input-schema)))

(defn- text [v limit]
  (when (some? v)
    (let [s (str/trim (str v))]
      (when-not (str/blank? s)
        (if (< (long limit) (count s)) (str (subs s 0 (dec (long limit))) "…") s)))))

(defn- whole [v] (when (integer? v) (long v)))

(defn- kept
  "A hook's answer as the row stores it, or nil when it is not a map.
  A risk outside the three words reads as medium."
  [p]
  (when (map? p)
    (let [g (fn [k] (or (get p k) (get p (name k))))
          counts (g :counts)
          counts (when (map? counts)
                   (not-empty
                    (into {} (keep (fn [k] (when-some [n (whole (or (get counts k)
                                                                     (get counts (name k))))]
                                             [k n])))
                          [:before :after])))
          warnings (when (sequential? (g :warnings))
                     (not-empty (into [] (comp (keep #(text % 200)) (take 8))
                                      (g :warnings))))
          risk (str (some-> (g :risk) name))]
      (cond-> {:risk (if (#{"low" "medium" "high"} risk) risk "medium")}
        (text (g :target) 200) (assoc :target (text (g :target) 200))
        (text (g :change) 500) (assoc :change (text (g :change) 500))
        counts (assoc :counts counts)
        warnings (assoc :warnings warnings)))))

(defn preview
  "The preview of a call to `tool` with `input`, secrets already
  removed: the registered hook's answer, or the fallback."
  [tool input]
  (or (when-some [f (get @hooks (str tool))]
        (try (kept (f input))
             (catch Exception _ nil)))
      fallback))
