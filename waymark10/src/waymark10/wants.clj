(ns waymark10.wants
  "The want's law as data (docs/spec-wants.md §3, §5): the limits, the
  reasons a person gives for a result, and the miss count. Pure: no
  engine, no store, no row. No seat, engine opt or org file carries
  these numbers, so no seat can restate them; changing one is a change
  to this file, which only a person merges."
  (:require [clojure.string :as str]))

(def limits
  "Every number the want's walls read (§5). Step 1 reads `:miss-wall`,
  `:record-expires` and `:attempts-max`; the nudge caps and the not-now
  bound are read by the nudge door when it lands."
  {:nudges-per-want    {:count 2 :days 7}
   :nudges-per-member  {:count 1 :hours 24}
   :miss-wall          3
   :record-expires     {:days 3}
   :not-now-max        {:days 180}
   :attempts-max       60})

(def changes
  "What the seat varied for an attempt (§3): its own note, data the
  pilot reads, not a rule."
  ["smaller_step" "lower_stakes" "company" "other_time" "first_half_hour" "same"])

(def reasons
  "The short fixed list of reasons, by the result a person records (§3)."
  (array-map
   "started" ["as_arranged" "changed_it_myself"]
   "missed"  ["no_time" "no_energy" "too_big" "wanted_company" "forgot" "something_else"]))

(def all-reasons
  "Every reason, in the list's order."
  (vec (mapcat val reasons)))

(def results
  "Every result an attempt can hold. `unrecorded` is the engine's alone:
  the attempt's invitation expired with no answer."
  ["started" "missed" "unrecorded"])

(defn open-attempt
  "The attempt that has no result yet, or nil. Only the last can be
  open: `arrange` refuses while one is."
  [attempts]
  (let [a (peek (vec attempts))]
    (when (and (map? a) (nil? (:result a)))
      a)))

(defn reason-problem
  "Why `reason` (with `words`) does not fit `result`, in one sentence; nil
  when it fits. `something_else` needs words; any reason takes them."
  [result reason words]
  (let [result (some-> result name)
        reason (some-> reason name)]
    (cond
      (not (contains? reasons result))
      (str "`" result "` is not a result a person records; say started or missed.")

      (not (some #{reason} (get reasons result)))
      (str "`" reason "` is not a reason for `" result "`; say one of "
           (str/join ", " (get reasons result)) ".")

      (and (= "something_else" reason) (str/blank? (str words)))
      "`something_else` needs a few words of what it was."

      :else nil)))

(defn misses-after
  "The miss count after one more result: `started` resets it to 0, and
  `missed` or `unrecorded` adds one. Silence counts on purpose (§5.4)."
  [misses result]
  (if (= "started" (some-> result name))
    0
    (inc (long (or misses 0)))))

(defn walled?
  "Whether `misses` reached the wall: the want then only asks whether it
  is still wanted."
  [misses]
  (>= (long (or misses 0)) (long (:miss-wall limits))))
