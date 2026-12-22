(ns waymark10.server.wakes.walk
  "The seat's walk as a wake reads it: the kind and filter its sit walks
  (`walk-query`), the ids under that filter (`ids-under`, `walk-ids`),
  and whether the sit hands a row a fire's text names (`handed-by-name?`,
  ticket 6858c883). Moved out of `waymark10.server.wakes`, whose size
  is held at its recorded number (scripts/ns-size-check.sh)."
  (:require [waymark10.server.collections :as collections]
            [waymark10.server.invoke :as inv]
            [waymark10.server.seats :as seats]
            [waymark10.server.seats.guards :as seat-guards]
            [waymark10.server.seats.wakes :as sw]
            [waymark10.server.store :as store]))

(set! *warn-on-reflection* true)

(defn- warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "waymark10 wakes: " parts))))

(defn- serves? [eng kind] (contains? (inv/resources eng) kind))

(defn- raw-row [eng kind id]
  (when (and id (serves? eng kind))
    (store/with-tx (:storage eng)
      (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))))

(def ^:private queue-page
  "The most walk rows one count of the unclaimed rows reads."
  200)

(defn walk-query
  "The kind the seat's sit walks and the filter it walks it under, as
  [kind filter-map], or nil when the seat walks nothing this engine
  serves: the judgment's `queue` for a seat that says one, and the
  walk's scope entry filter otherwise (`mcp/walk-of`'s own choice)."
  [eng seat-row]
  (when-some [walk (some->> (get-in seat-row [:data :walk]) str not-empty
                            keyword)]
    (when (serves? eng walk)
      [walk (if-some [judgment (raw-row eng :judgment
                                        (some-> (get-in seat-row [:data :judgment])
                                                str not-empty))]
              (get-in judgment [:data :queue])
              (seats/walk-filter seat-row))])))

(defn ids-under
  "`count-under`'s rows by id rather than by number, at most
  `queue-page` of them, as a set of strings; nil when the kind is not
  served or the filter cannot be answered. `extra` is store conds read
  under beside the filter's own (`judged-out`)."
  [eng kind filter-map extra]
  (when-some [rdef (get (inv/resources eng) kind)]
    (try
      (let [params (into {} (map (fn [[f v]] [(name f) (str v)])) filter-map)
            conds (into (vec (:conds (collections/parse-query rdef params)))
                        extra)
            st (:storage eng)]
        (into #{} (map str)
              (store/with-tx st
                (fn [tx] (store/ids-matching st tx (:kind rdef) conds
                                             queue-page)))))
      (catch Exception e
        (warn! "the walk over " (name kind) " could not be read — "
               (ex-message e))
        nil))))

(defn walk-ids
  "The ids of the seat's walk of `walk` under `f`, as `ids-under` reads
  them, or nil when they cannot be read. A walk under no one filter
  whose scope names the kind in several filtered entries
  (`seat-guards/walk-filters`) reads the union of those filters' rows, as the
  grant the sit reads under sees them (tickets 9afe8b49, 8bcefe2c): read
  as the whole kind, a row the grant conceals counted in the walk's
  count and its lifts."
  [eng seat-row walk f extra]
  (if-some [union (when (nil? f) (seat-guards/walk-filters seat-row))]
    (reduce (fn [ids g]
              (if-some [more (ids-under eng walk g extra)]
                (into ids more)
                (reduced nil)))
            #{} union)
    (ids-under eng walk f extra)))

(defn handed-by-name?
  "Would the sit hand the walk row `named` to a run whose fire's text
  names it (ticket 6858c883)? The named walk's own rules (`mcp/walk-of`,
  `mcp/claimed-walk!`): the row is in the seat's queue, read by its id
  under the walk's filter and `extra` (`judged-out`), and under its own
  state when a live change stands beside it
  (`seats/named-beside-a-live-change?`); no other sitting holds it
  (`seats/claimed-rows`); and it is not an open ticket beside a
  submitted change (`seats/named-open-beside-a-submitted-change?`). The
  tickets the plain walk leaves out as stuck or as a parent are handed
  by name, as the sit hands them."
  [eng seat-row named extra]
  (boolean
   (when-some [[kind f] (when named (walk-query eng seat-row))]
     (let [walk (name kind)
           named (str named)
           state (when (seats/named-beside-a-live-change? eng walk named)
                   (some-> (raw-row eng kind named) :state name))
           by-id (fn [g]
                   (cond-> (assoc (into {} (map (fn [[k v]] [(name k) (str v)])) g)
                                  "id" named)
                     state (assoc "state" state)))]
       (and (not (seats/named-open-beside-a-submitted-change? eng walk named))
            (not (contains? (seats/claimed-rows eng (:id seat-row) nil) named))
            (some #(contains? (ids-under eng kind (by-id %) extra) named)
                  (if (nil? f)
                    (or (seat-guards/walk-filters seat-row) [nil])
                    [f])))))))

(defn named-texts
  "Of the waiting `texts`, in order, those that name a walk row
  (`seats/fire-names`) the sit would hand by name (`handed-by-name?`).
  An event text the engine wrote (`sw/event-text?`) is never one: it
  is no fire somebody sent, and a withheld row keeps it silent."
  [eng seat-row texts extra]
  (filterv #(and (not (sw/event-text? %))
                 (handed-by-name? eng seat-row (seats/fire-names eng seat-row %)
                                  extra))
           texts))
