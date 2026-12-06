(ns waymark10.server.held-calls.peer-caller
  "Whom a peer's held call is for (docs/spec-peering.md R-14.29). A call
  peer:<id> made for one of its own callers (peer-calls/peer-caller)
  keeps that caller as `peer_caller`, and its principal beside it as
  `peer_caller_principal`: the column the held read a peer sends is
  narrowed by (watches/peer-held-read), so one caller of a shared peer
  never reads another caller's held calls."
  (:require [clojure.string :as str]))

(set! *warn-on-reflection* true)

(def ^:private kept-keys [:peer :principal :seat :acts_for :sitting])

(defn fields
  "The held_call fields for `pc`, the local caller a peer's forward
  named → {:peer_caller {...} :peer_caller_principal \"...\"}, or nil
  when it names none."
  [pc]
  (when (map? pc)
    (let [kept (into {}
                     (keep (fn [k]
                             (when-some [s (some-> (or (get pc k) (get pc (name k)))
                                                   str str/trim not-empty)]
                               [k (subs s 0 (min 128 (count s)))])))
                     kept-keys)]
      (when (seq kept)
        (cond-> {:peer_caller kept}
          (:principal kept) (assoc :peer_caller_principal (:principal kept)))))))

(def field
  "The held_call field that keeps the caller a peer acted for."
  [:peer_caller {:optional true
                 :x-display {:label "For whom, at the peer"
                             :help "The caller the peer that called acted for, as that peer named it: its principal, seat, acts-for and sitting. The engine stamps it at birth; a call of this engine's own names none."}}
   [:maybe [:map-of :keyword :string]]])

(def principal-field
  "The held_call field a peer's held read is narrowed by. Not a
  `:maybe`, so it promotes the column the filter walks."
  [:peer_caller_principal {:optional true
                           :not-a-ref "A principal of the engine that called through the peer: not a row here."
                           :x-display {:raw true
                                       :label "For whom (principal)"
                                       :help "The principal of `peer_caller`. A peer's held read answers only the held calls of the caller it names."}}
   [:string {:min 1 :max 128}]])
