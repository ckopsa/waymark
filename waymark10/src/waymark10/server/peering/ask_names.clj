(ns waymark10.server.peering.ask-names
  "The names a `want` may give (docs/spec-peering.md R-1.18n): engine A
  judges each entry of the door `want` against the `ask` list that the
  other engine published to it (R-1.18g), before any held call waits on
  the owner's tap. A row with no surface or no `ask` list is not judged
  here; the other engine judges the names (R-1.18e)."
  (:require [clojure.string :as str]
            [waymark10.server.peering.owner :as owner]))

(set! *warn-on-reflection* true)

(defn ask-list
  "The `ask` list of the surface peer `row` holds (R-1.18g), as kind name
  → its action names; nil when the row holds no surface or no `ask`."
  [row]
  (let [ask (:ask (owner/publication-of row))]
    (when (and (sequential? ask) (seq ask))
      (into {}
            (keep (fn [e]
                    (when-some [k (when (map? e) (some-> (:kind e) name not-empty))]
                      [k (set (keep #(some-> % name) (:actions e)))])))
            ask))))

(defn- distance
  "The edit distance of strings `a` and `b`."
  [a b]
  (let [n (count b)]
    (peek (reduce (fn [prev ca]
                    (reduce (fn [row j]
                              (conj row (min (inc (peek row))
                                             (inc (nth prev (inc j)))
                                             (+ (nth prev j) (if (= ca (nth b j)) 0 1)))))
                            [(inc (first prev))] (range n)))
                  (vec (range (inc n))) a))))

(defn- nearest-words
  "The sentence that names at most three of `names`, the nearest to `n`
  first, or \"\" when there are none."
  [n names]
  (if-some [near (seq (take 3 (sort-by (juxt #(distance n %) identity) names)))]
    (str " The nearest names are: " (str/join ", " near) ".")
    ""))

(defn unknown
  "R-1.18n: the sentence that refuses `wants` because an entry names a
  kind that `ask` (kind name → action names) does not hold, or an action
  it does not give for that kind; nil when each entry is in it. A `*`
  entry is not judged here (R-8.3)."
  [ask wants]
  (some (fn [e]
          (let [k (some-> (:kind e) name)
                ds (set (map name (:actions e)))]
            (cond
              (or (nil? k) (= "*" k)) nil

              (not (contains? ask k))
              (str "The other engine has no kind " k " in its ask list."
                   (nearest-words k (keys ask)))

              :else
              (when-some [a (first (sort (remove (get ask k) ds)))]
                (str "The other engine gives no action " a " for the kind " k " in its ask list."
                     (nearest-words a (get ask k)))))))
        wants))

(defn refusal
  "The sentence that refuses `wants` on peer `row`, or nil."
  [row wants]
  (some-> (ask-list row) (unknown wants)))
