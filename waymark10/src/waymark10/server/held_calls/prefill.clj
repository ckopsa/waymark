(ns waymark10.server.held-calls.prefill
  "A fenced door hold's prefill digests (held-calls/hold-door!): the
  row as it stands, one SHA-256 per named field, which the allow's
  replay reads again when the version moved."
  (:require [waymark10.server.store :as store]
            [waymark10.wire :as wire]))

(set! *warn-on-reflection* true)

(defn- digest-value
  "A stored value as canonical bytes will take it: keys as names, and
  any scalar the canonical writer refuses (a float, a decimal, an
  instant) as its string. Both digests of one field read the same
  store, so the spelling only has to be stable, not pretty."
  [v]
  (cond
    (or (nil? v) (boolean? v) (string? v) (int? v) (keyword? v)) v
    (map? v) (into {} (map (fn [[k x]] [(if (keyword? k) (name k) (str k))
                                        (digest-value x)]))
                   v)
    (sequential? v) (mapv digest-value v)
    (set? v) (mapv digest-value (sort-by str v))
    :else (str v)))

(defn now
  "The row as it stands, read for its fence: its version and one
  SHA-256 per named field, over that field's canonical JSON. → nil
  when there is no such row."
  [eng kind id fields]
  (let [st (:storage eng)]
    (when-some [raw (store/with-tx st
                      (fn [tx] (store/load-row st tx (keyword kind) (str id) {})))]
      {:version (:version raw)
       :data (:data raw)
       :digests (into {}
                      (map (fn [f]
                             (let [f (keyword f)]
                               [f (wire/digest
                                   [(digest-value (get (:data raw) f))])])))
                      fields)})))
