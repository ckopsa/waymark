(ns waymark10.server.peering.link
  "A peer that waits for a person to approve a wider scope keeps its link
  and its old scope (docs/spec-peering.md R-1.18p): when the engine of
  the peer runs and has network, the link is up. Only `paused` and
  `retired`, the states a person chooses, stop it."
  (:require [clojure.string :as str]))

(defn linked?
  "Does peer `row` hold its link (R-2.11, R-1.18p): it is live, or it is
  proposed while a wider scope waits for a person and it still names the
  serve grant of the scope it had. A row never approved has no link, and
  a row a person paused or retired has none."
  [row]
  (let [d (:data row)]
    (case (some-> (:state row) name)
      "live" true
      "proposed" (boolean (and (some-> (:serve_grant d) str not-empty)
                               (seq (:widened_by d))
                               (nil? (some-> (:paused_by d) str not-empty))))
      false)))

(defn- entry-line [{k :kind ds :actions}]
  (str (some-> k name) (when (seq ds) (str " " (str/join "/" (map name ds))))))

(defn waits
  "What a proposed row that holds its link waits on, as a checklist its
  page and its waiting_on read; nil for any other row."
  [row]
  (when (and (= "proposed" (some-> (:state row) name)) (linked? row))
    [{:item "a person's approve"
      :ok false
      :says (str "the link works with the old scope, and "
                 (str/join "; " (map entry-line (get-in row [:data :widened_by])))
                 " wait for a person to approve them")}]))

(def waits-computed
  "The peer's :computed `waits`."
  {:schema [:maybe [:vector [:map [:item :string] [:ok :boolean] [:says :string]]]]
   :x-display
   {:label "Waits on"
    :widget "checklist"
    :help "While a wider scope waits for a person, the link works with the old scope; this names what waits (R-1.18p). Worked out at read time."}
   :checklist #{:proposed}
   :fn (fn [row _ctx] (waits row))})
