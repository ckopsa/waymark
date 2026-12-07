(ns waymark10.server.read-rule
  "A kind's row read rule (ticket 59a3ff4e). A declaration's
  `:read-rule (fn [eng principal row] bool)` says which of its rows a
  caller reads. A grant entry narrows only by ANDed filters or ids, and
  nil visibility — a person who holds no grant
  (`grants/unscoped-visibility`) — checks nothing, while `:own-surface`
  only ever ADDS sight; so a kind had no way to say \"this row is read
  only by X\". The rule is that subtraction, applied whatever the
  visibility (nil, a worn grant, a role, a requester) and ANDed with
  what the visibility admits: the row GET and its history ask
  `check!`, the collection's page, total and facets carry `id-cond`,
  built in memory as the own-surface's ids are. The engine's own store
  reads, which name no caller, never pass through it.

  The rule is handed the DECODED row and the caller's principal (nil
  when an in-process read names none); truthy shows the row."
  (:require [waymark10.server.invoke :as inv]
            [waymark10.server.problems :as p]
            [waymark10.server.store :as store]))

(defn readable?
  "Does `principal` read this decoded row of `rdef`? True for a kind
  that declares no rule."
  [eng rdef principal row]
  (if-some [rule (:read-rule rdef)]
    (boolean (rule eng principal row))
    true))

(defn check!
  "The row read's wall: a row the rule hides does not exist — the
  concealment 404, never a 403. An id the engine never held passes, so
  the caller's own load answers its own 404."
  [eng rdef principal id]
  (when (:read-rule rdef)
    (let [st (:storage eng)]
      (when-some [raw (store/with-tx st #(store/load-row st % (:kind rdef) id {}))]
        (when-not (readable? eng rdef principal (inv/decode-row rdef raw))
          (throw (p/not-found (:kind rdef) id)))))))

(defn id-cond
  "The collection's cond for a kind with a rule: the ids of every row
  `principal` reads, nil for a kind with none. Never an empty IN — an
  impossible id keeps an empty surface's total honestly zero, as
  `grants/own-ids` does. `:vis?` keeps a facet from stripping it as the
  field's own filter."
  [eng rdef principal]
  (when (:read-rule rdef)
    (let [st (:storage eng)
          rows (store/with-tx st
                 #(store/query-rows st % (:kind rdef) {} {:all true}))
          ids (into []
                    (comp (filter #(readable? eng rdef principal
                                              (inv/decode-row rdef %)))
                          (map (comp str :id)))
                    rows)]
      {:target :id :op :in :vis? true
       :values (if (seq ids) ids ["-none-"])})))

(defn hidden-ids
  "The ids, as strings, of the rows of `rdef` the rule hides from
  `principal`; nil for a kind with none."
  [eng rdef principal]
  (when (:read-rule rdef)
    (let [st (:storage eng)
          rows (store/with-tx st
                 #(store/query-rows st % (:kind rdef) {} {:all true}))]
      (into #{}
            (comp (remove #(readable? eng rdef principal
                                      (inv/decode-row rdef %)))
                  (map (comp str :id)))
            rows))))

(defn shown-fn
  "(fn [kind id] bool) for a read that judges row by row and holds no
  decoded row (ticket 84a5e76d): false for a row a kind's rule hides
  from `principal`. Each kind's rows are read once, on its first ask;
  an id the engine does not hold now is shown, as `check!` passes it."
  [eng principal]
  (let [rs (inv/resources eng)
        hidden (memoize #(hidden-ids eng (get rs %) principal))]
    (fn [kind id]
      (let [k (keyword (name kind))]
        (not (and (:read-rule (get rs k))
                  (contains? (hidden k) (str id))))))))

(defn live-shown-fn
  "`shown-fn` for a read that outlives one answer — a stream's
  predicate, a walk's recorder, a session's hook (ticket 17c700bd):
  each ask reads the kind's rows afresh, so a row the rule comes to
  hide is hidden from then on."
  [eng principal]
  (fn [kind id] ((shown-fn eng principal) kind id)))
