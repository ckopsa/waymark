(ns waymark10.server.peering.allow-bound
  "The owner's bound at the Allow of a held peer ask (docs/spec-peering.md
  R-1.18d, R-10.8): `ask-allowed` goes live only within it, and
  `serve-scope-within-owner` refuses the approve past it, so an Allow
  past it is refused at restate and the peer is never left proposed with
  an approve nobody may give (ticket 5b0fc79c). Its own namespace keeps
  peers.clj under the ns-size ceiling."
  (:require [waymark10.guards :as g]
            [waymark10.server.peering.ceiling :as ceiling]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(defn- maker
  "The person whose hand makes a row: a person, or the one an agent acts
  for (R-1.4). nil for the engine."
  [ctx]
  (let [{:keys [type id acts-for]} (:principal ctx)]
    (cond
      (= :human type) (some-> id str not-empty)
      (= :agent type) (some-> acts-for str not-empty))))

(defn- same-scope? [a b]
  (let [norm (fn [s] (set (map (fn [{k :kind ds :actions}] [(some-> k name) (set (map name ds))]) s)))]
    (= (norm a) (norm b))))

(g/defguard an-allowed-ask-within-the-owner
  {:judges [:serve_scope]
   :reads [:principal :within]
   :explain "The serve scope of this peer is wider than the grant of its owner; the owner cannot give more than the owner holds."
   :open "Make serve_scope narrower with restate, or ask an administrator to approve a peer with the audience engine."}
  [row inp ctx]
  (let [d (:data row)
        wanted (vec (if (contains? inp :serve_scope) (:serve_scope inp) (:serve_scope d)))
        person (maker ctx)]
    (if (and (= "held_call" (some-> (get-in ctx [:within :kind]) name))
             (seq (:asked_scope d))
             (same-scope? wanted (:asked_scope d))
             (some? person)
             (= person (some-> (:owner d) str))
             (not= "engine" (some-> (:audience d) name))
             (not (ceiling/allowed-within? (assoc-in row [:data :serve_scope] wanted) person ctx)))
      (t/deny)
      (t/allow))))
