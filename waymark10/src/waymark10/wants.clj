(ns waymark10.wants
  "The want's law as data (docs/spec-wants.md §3, §5): the limits, the
  reasons a person gives for a result, and the miss count. Pure: no
  engine, no store, no row. No seat, engine opt or org file carries
  these numbers, so no seat can restate them; changing one is a change
  to this file, which only a person merges."
  (:require [clojure.string :as str])
  (:import (java.time Duration Instant LocalDate ZoneOffset)))

(def limits
  "Every number the want's walls read (§5): the nudge caps, the miss
  wall, how long a result waits, the not-now bound and the attempts."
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

;; ── the nudge caps and not now (§5.2, §5.5) ──────────────────────────────

(defn- instant ^Instant [x]
  (if (instance? Instant x)
    x
    (try (Instant/parse (str x)) (catch Exception _ nil))))

(defn- span ^Duration [{:keys [days hours]}]
  (if days
    (Duration/ofDays (long days))
    (Duration/ofHours (long (or hours 0)))))

(defn- date ^LocalDate [x]
  (try (LocalDate/parse (str/trim (str x))) (catch Exception _ nil)))

(defn- today ^LocalDate [^Instant now]
  (LocalDate/ofInstant now ZoneOffset/UTC))

(defn- inside [told ^Instant since]
  (filter (fn [x] (let [i (instant x)] (and i (.isAfter i since)))) told))

(defn next-nudge
  "When cap `limit` (one of `limits`' nudge entries) lets the next nudge
  through, given the instants `told` and `now`: nil when one fits now,
  else the instant the oldest counted nudge leaves the window."
  [limit told ^Instant now]
  (let [w (span limit)
        in (vec (sort (map instant (inside told (.minus now w)))))
        n (count in)
        cap (long (:count limit))]
    (when (>= n cap)
      (.plus ^Instant (nth in (- n cap)) w))))

(defn recent-nudges
  "The nudge instants still inside the per-want window, as strings: no
  count reads further back, so the row keeps no more."
  [told ^Instant now]
  (mapv str (inside told (.minus now (span (:nudges-per-want limits))))))

(defn held?
  "Whether the person's not-now date still holds every nudge at `now`:
  it does until that date (UTC) begins."
  [held-until ^Instant now]
  (boolean (when-some [d (date held-until)]
             (.isBefore (today now) d))))

(defn before-date?
  "Whether `at` falls before the person's not-now date begins (UTC)."
  [held-until ^Instant at]
  (boolean (when-some [d (date held-until)]
             (when at
               (.isBefore at (.toInstant (.atStartOfDay d) ZoneOffset/UTC))))))

(defn not-now-problem
  "Why `after` is no date a person can hold a want until, in one
  sentence; nil when it is one: after today, and within the bound."
  [after ^Instant now]
  (let [d (date after)
        t (today now)
        days (long (get-in limits [:not-now-max :days]))]
    (cond
      (nil? d) "say the date as YYYY-MM-DD."
      (not (.isAfter d t)) "the date must come after today."
      (.isAfter d (.plusDays t days)) (str "the date is at most " days " days out.")
      :else nil)))
