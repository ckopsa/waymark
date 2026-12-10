(ns waymark10.server.peering.ceiling
  "The ceiling a person on this engine wrote for a peer (docs/spec-peering.md
  R-1.18i to R-1.18l), and the power tokens it may name (R-1.18o).
  `ask_ceiling_all` covers kinds only: a power token is within the
  ceiling only when `ask_ceiling` names it."
  (:require [clojure.string :as str]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.outside-principal :as op]))

(set! *warn-on-reflection* true)

(defn- power-entry?
  "Does scope entry `e` name a power token (a dotted name)?"
  [e]
  (str/includes? (str (some-> (:kind e) name)) "."))

(defn within-ceiling?
  "Is each entry of `asked` within the ceiling that a person on this
  engine wrote on peer `row` (R-1.18i)? Each kind, with each of its
  actions, while `ask_ceiling_all` is on; nothing without the person who
  wrote it. A power token is within it only when `ask_ceiling` names
  it: `ask_ceiling_all` covers kinds, never a power (R-1.18o)."
  [row asked]
  (let [d (:data row)
        listed (vec (:ask_ceiling d))
        need (if (true? (:ask_ceiling_all d)) (filterv power-entry? asked) (vec asked))]
    (boolean
     (and (seq asked)
          (some-> (:ceiling_by d) str not-empty)
          (or (empty? need)
              (and (seq listed)
                   (nil? (op/scope-beyond need [listed]))))))))

(defn allowed-within?
  "Is the asked serve_scope of peer `row` within what `person` may give
  with the Allow (R-1.18d)? Kinds within what they hold (R-10.8); a
  power token by a manager's tap as well, since roles give a person no
  dotted power to be bounded by (`roles/role-scope-in`) and the ask
  named a power of this engine (R-1.18o). Without it the Allow of a
  power ask left a live peer in `proposed`, where nobody moves it."
  [row person ctx]
  (or (op/within-the-person? row :serve_scope person ctx)
      (and (op/manager-person? person ctx)
           (op/within-the-person? (update-in row [:data :serve_scope] #(filterv (complement power-entry?) %))
                                  :serve_scope person ctx))))

(defn- same-scope? [a b]
  (let [norm (fn [s] (set (map (fn [{k :kind ds :actions}] [(some-> k name) (set (map name ds))]) s)))]
    (= (norm a) (norm b))))

(defn owner-allows?
  "Is this `person`'s restate of peer `row` the owner's, to exactly what
  the other engine asked (the Allow of its held ask, or the owner's own
  restate) (R-1.18d)?"
  [row person]
  (let [d (:data row)]
    (boolean (and (true? (:serve d))
                  (seq (:asked_scope d))
                  (same-scope? (:serve_scope d) (:asked_scope d))
                  (some? person)
                  (= (str person) (some-> (:owner d) str))))))

(defn live-kept
  "A live row its owner's Allow widened stays live (R-1.18d): when the
  asked scope could not be re-approved within `person`'s bound, the row
  keeps the serve scope and the grant it wore, so its poll and its
  publication go on, and the ask reads waiting."
  [before row person]
  (if (and (= "live" (some-> (:state before) name))
           (= "proposed" (some-> (:state row) name))
           (owner-allows? row person))
    (-> (update row :data assoc
                :serve (get-in before [:data :serve])
                :serve_scope (get-in before [:data :serve_scope])
                :widened_by nil)
        (assoc :state :live))
    row))

(defn- power-known?
  "Is `k` a power token of this engine, as the guard's ctx `:find` reads
  it: a non-retired server's power, or an active capability row?"
  [ctx k]
  (boolean
   (when-some [find-rows (:find ctx)]
     (or (contains? (set (servers/tokens-of-rows
                          (remove #(= :retired (:state %))
                                  (find-rows :mcp_server {} {:limit 1000}))))
                    k)
         (some #(= :active (:state %)) (find-rows :capability {:token k} {:limit 1}))))))

(defn power-refused
  "What `a-ceiling-names-real-kinds` names for the power entry `e` of a
  ceiling, or nil: a power token of this engine, with no actions, is a
  ceiling entry (R-1.18o)."
  [ctx e]
  (let [k (some-> (:kind e) name)]
    (if (seq (:actions e))
      (str k " " (name (first (:actions e))))
      (when-not (power-known? ctx k) k))))
