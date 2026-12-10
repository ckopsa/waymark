(ns waymark10.server.peering.ceiling
  "The ceiling a person on this engine wrote for a peer (docs/spec-peering.md
  R-1.18i to R-1.18l), and the power tokens it may name (R-1.18o).
  `ask_ceiling_all` covers kinds only: a power token is within the
  ceiling only when `ask_ceiling` names it."
  (:require [clojure.string :as str]
            [waymark10.guards :as g]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.outside-principal :as op]
            [waymark10.types :as t]))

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

(defn beyond-the-owner
  "The sentence that says what of `scope` the owner of peer `row` does
  not hold on this engine, or nil (R-10.8): nil for a row whose audience
  is the engine, a row with no owner, and an owner who holds it all. The
  held ask shows it before the tap, the Allow is refused with it, and the
  asking engine reads it as `refused` (ticket 1e1dba26)."
  [row scope ctx]
  (let [owner (some-> (get-in row [:data :owner]) str not-empty)]
    (when (and owner (not= "engine" (some-> (get-in row [:data :audience]) name)))
      (when-some [beyond (op/beyond-the-person (assoc-in row [:data :serve_scope] (vec scope))
                                               :serve_scope owner ctx)]
        (str "The ask names "
             (str/join "; " (map (fn [{k :kind ds :actions}]
                                   (str (some-> k name)
                                        (when (seq ds) (str " " (str/join "/" (map name ds))))))
                                 beyond))
             ", which the owner of this peer does not hold on this engine;"
             " the owner cannot give more than the owner holds.")))))

(g/defguard an-allowed-ask-within-the-owner
  {:judges [:serve_scope]
   :vars [:why]
   :explain "{why}"
   :open "The owner first comes to hold on this engine what the ask names, and the other engine asks again; or the other engine asks for less."}
  [row inp ctx]
  ;; the Allow of the held ask (R-1.18d) gives no more than its owner
  ;; holds (R-10.8): refused here, before serve_scope is written or the
  ;; row moves, and not at approve once the link is stopped
  (let [hid (some-> (get-in row [:data :ask_hold]) str not-empty)
        within (:within ctx)
        wanted (if (contains? inp :serve_scope) (:serve_scope inp) (get-in row [:data :serve_scope]))]
    (if-some [why (when (and hid (= :held_call (:kind within)) (= hid (str (:id within))))
                    (beyond-the-owner row wanted ctx))]
      (t/deny {:vars {:why why}})
      (t/allow))))
