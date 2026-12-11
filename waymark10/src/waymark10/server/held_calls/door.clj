(ns waymark10.server.held-calls.door
  "A held call's `door`: the write a person's Allow replays (server/
  delegation), split out of held_calls for size (scripts/ns-size-
  check.sh). Its field, as both of held_calls' schemas declare it, and
  its BULK form (ticket 2ebdd214).

  A bulk call an agent's guard holds is ONE held call: its door
  carries the action and `items`, each row with the input it was sent,
  in place of `id`. The allow replays exactly those items as one bulk
  call, each its own transition, under `:within` naming the held row,
  which holds/replayed-hold reads as the person's yes for each row it
  lists. A row that moved since is refused in the report while the
  others land."
  (:require [clojure.string :as str]
            [waymark10.server.invoke :as inv]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(def ^:private items-field
  "A held bulk call's rows: each id with the input it was sent. As many
  as a bulk door takes by default. The input is the door's own, so its
  map is OPEN: held_call create closes a bare :map (mu/closed-schema),
  which would refuse every key an item's input carries (ticket
  b0d92650)."
  [:maybe [:vector {:max 100}
           [:map
            [:id [:string {:min 1 :max 128}]]
            [:input {:optional true} [:maybe [:map {:closed false}]]]]]])

(def field
  "The `door` field of a held call. `items` are a bulk call's held
  rows, in place of `id`."
  [:maybe [:map
           [:kind {:x-display {:raw true :label "Kind"}} [:string {:min 1 :max 64}]]
           [:items {:optional true :x-display {:label "Rows"}} items-field]
           [:for_role {:optional true :x-display {:raw true :label "Waits on the role"}}
            [:maybe [:string {:min 1 :max 64}]]]
           [:for_member {:optional true :x-display {:raw true :label "Waits on the member"}}
            [:maybe [:string {:min 1 :max 128}]]]
           [:for_team {:optional true :x-display {:raw true :label "Waits on the team"}}
            [:maybe [:string {:min 1 :max 128}]]]
           [:for_name {:optional true :x-display {:label "Waits on"}}
            [:maybe [:string {:min 1 :max 200}]]]
           [:for_field {:optional true :x-display {:raw true :label "Named by the field"}}
            [:maybe [:string {:min 1 :max 64}]]]
           [:action {:x-display {:raw true :label "Action"}} [:string {:min 1 :max 64}]]
           [:id {:optional true :x-ref {:kind-from :kind}
                 :x-display {:raw true :label "Row"}}
            [:maybe [:string {:min 1 :max 128}]]]
           [:author {:optional true :x-ref {:principal true}
                     :x-display {:raw true :label "Asked by the seat"}}
            [:maybe [:string {:min 1 :max 128}]]]
           ;; the version the author read, for a fenced door: the
           ;; replay presents it, so a row that moved between the ask
           ;; and the tap refuses rather than being written over
           [:if_match {:optional true :x-display {:raw true :label "Read at"}}
            [:maybe [:string {:min 1 :max 256}]]]
           ;; what the edit is ABOUT, beside the version: one digest
           ;; per prefill field of the door, read at the hold. A row
           ;; that moved in none of them is replayed at its new etag
           [:prefill_digests {:optional true :x-display {:hidden true}}
            [:maybe [:map-of :keyword :string]]]]])

(defn- input-of [it]
  (let [v (or (get it :input) (get it "input"))]
    (when (map? v) v)))

(defn items-of
  "A bulk call's held rows as the door keeps them, each {:id :input},
  or nil."
  [items]
  (not-empty (mapv #(cond-> {:id (str (or (:id %) (get % "id")))}
                      (input-of %) (assoc :input (input-of %)))
                   items)))

(defn shown
  "What a held bulk call would do, on one line."
  [kind action items]
  (str action " " kind " on " (count items) " rows: "
       (str/join ", " (map :id items))))

(defn replay!
  "Replay a held bulk call's `door` through its bulk door, once, with
  the replay's `opts` (:principal, :within, :idempotency-key) → the
  bulk report, as JSON. on_error is continue, so a row that moved
  since is refused in the report while the others land; when no row
  landed, throws the first refusal's sentence."
  [eng {:keys [kind action items]} opts]
  (let [{:keys [report]}
        (inv/bulk! eng (keyword (str kind)) (keyword (str action))
                   {:items (items-of items) :on_error "continue"}
                   (select-keys opts [:principal :within :idempotency-key]))
        doc (wire/read-json (wire/write-json report))
        {:keys [succeeded refusals]} (:data doc)]
    (when-not (pos? (or succeeded 0))
      (let [s (or (some-> (:reason (first refusals)) str not-empty)
                  "No row of the call landed.")]
        (throw (ex-info s {:detail s}))))
    (wire/write-json doc)))
