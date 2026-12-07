(ns waymark10.server.grants.peer-ask
  "A peer files no ask (docs/spec-peering.md R-1.18, R-1.25): the create
  guard of approval_request that refuses a `peer:<id>` principal. Its
  own namespace, because grants is at its size ceiling."
  (:require [clojure.string :as str]
            [waymark10.guards :as g]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(g/defguard a-peer-asks-for-nothing
  {:reads [:principal]
   :open "The owner of the peer changes its serve scope with restate on the peer."
   :explain "A peer cannot ask to widen what it may do here: it gets only what its owner wrote in serve_scope and a person approved."}
  [_row _inp ctx]
  ;; an ask from peer:<id> would widen its serve grant past serve_scope
  ;; when anchored, or mint it a second grant when not. The literal
  ;; prefix, because outside-principal? lives in a namespace that
  ;; requires grants. ONLY `peer:`, ON PURPOSE (R-1.25): an
  ;; integration:<id> still files an ask anchored to its own grant and
  ;; a person decides it; do not widen this to outside-principal?
  (if (str/starts-with? (str (:id (:principal ctx))) "peer:")
    (t/deny)
    (t/allow)))
