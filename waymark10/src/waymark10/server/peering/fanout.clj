(ns waymark10.server.peering.fanout
  "in_flight between peers (docs/spec-peering.md § 14.4, piece 11).

  `in-flight` takes the local in-flight document and adds a FAN-OUT
  (R-14.26): the forwarded GET /api/-/in-flight, sent through the link
  (peer-calls/forward!) to each peer the caller can use — standing,
  admitting the caller under the owner rule, and named by the grant in
  at least one remote name — with the caller's filters, `domain` and
  `holder` without the peer's prefix. A filter that names another
  peer's prefix is not sent to this one.

  THE LIMITS (R-14.27): each peer gets 3 seconds and 100 rows, and at
  most 8 peers are asked at the same time.

  THE ANSWER (R-14.28): each remote row has `peer`, each remote holder
  the prefix (`laptop~seat:code-seat`), grouped as the local rows are;
  the counts and facets add up; and `peers` names each peer asked:
  `answered`, `away` (away, paused, busy, or any other refusal),
  `timed_out`, and `truncated` (more than its 100 rows). The local rows
  are answered whatever the peers do.

  THE HELD READ (R-14.29): `held` sends GET /api/-/watches/held to the
  same peers under the same limits. It sends no filter: the forward
  names the caller, and the peer answers only the held calls it made
  for that caller (watches/peer-held-read). Each remote row has
  `peer`, and `peers` is named as above."
  (:require [clojure.string :as str]
            [waymark10.server.in-flight :as in-flight]
            [waymark10.server.peer-calls :as peer-calls]
            [waymark10.server.peering.owner :as owner]
            [waymark10.wire :as wire])
  (:import (java.net URLEncoder)))

(set! *warn-on-reflection* true)

(def limit-ms
  "How long one peer's in-flight read waits on it (R-14.27)."
  3000)

(def row-limit
  "How many rows one peer adds to the answer (R-14.27)."
  100)

(def at-once
  "How many peers are asked at the same time (R-14.27)."
  8)

(defn- json-of [s]
  (if (map? s) s (try (wire/read-json (str s)) (catch Exception _ nil))))

(defn- problem-type
  "The last segment of a problem document's `type`."
  [doc]
  (some-> (:type doc) str (str/split #"/") last (str/replace #"^:" "")))

(defn- peer-name [row] (str (get-in row [:data :name])))

(defn usable
  "R-14.26: the peers the caller (owner/caller-of) whose visibility is
  `vis` can use, by name: standing, admitting the caller, and named by
  the grant in at least one remote name. A nil `vis`, a person who reads
  by role, is judged by the owner rule alone."
  [find-rows caller vis]
  (->> (try (find-rows :peer {} {:limit 200}) (catch Exception _ nil))
       (filter owner/stands?)
       (filter #(owner/admits? % caller))
       (filter (fn [row]
                 (or (nil? vis)
                     (let [pre (str (peer-name row) "~")]
                       (some #(str/starts-with? (str %) pre) (keys (:surface vis)))))))
       (sort-by peer-name)
       vec))

(defn- aimed
  "Filter value `v` as peer `pn` reads it: without its `pn~` prefix, or
  ::skip when it names another peer."
  [pn v]
  (if-some [[p n] (owner/split v)]
    (if (= p pn) n ::skip)
    v))

(defn query-of
  "The query string the forwarded read carries to peer `pn` for
  `filters`, \"\" for none, or nil when a filter names another peer."
  [pn filters]
  (let [sent (into (sorted-map) (map (fn [[k v]] [k (aimed pn v)])) filters)]
    (when-not (some #{::skip} (vals sent))
      (str/join "&" (for [[k v] sent]
                      (str (name k) "=" (URLEncoder/encode (str v) "UTF-8")))))))

(defn- caller-sent
  "Who the forward is for (R-9.2), as the other engine's log keeps it."
  [principal vis]
  (into {}
        (keep (fn [[k v]] (when-some [s (some-> v str str/trim not-empty)] [k s])))
        {:principal (:id principal)
         :seat (get-in vis [:seat :id])
         :acts_for (:acts-for principal)}))

(defn- in-flight-rows
  "The rows of peer `pn`'s in-flight document, each with `peer` and its
  holder prefixed."
  [pn doc]
  (for [g (:groups doc)
        r (:rows g)
        :let [h (or (:holder r) (:holder g))]]
    (cond-> (assoc r :peer pn)
      (some? h) (assoc :holder (str pn "~" h)))))

(defn- held-rows
  "The rows of peer `pn`'s held document, each with `peer`."
  [pn doc]
  (map #(assoc % :peer pn) (:rows doc)))

(defn- ask
  "Peer `row`'s read of `path` for `query` → {:peer :state} with, when it
  answered, its rows (`rows-of` its name and its document, at most
  `row-limit`) and `:truncated`."
  [eng row path query caller rows-of]
  (let [pn (peer-name row)
        resp (binding [peer-calls/*answer-ms* limit-ms]
               (peer-calls/forward!
                eng (str (:id row))
                (cond-> {:method :get
                         :path path
                         :query (not-empty query)
                         :headers {"accept" "application/json"}}
                  (seq caller) (assoc :caller caller))))
        status (long (or (:status resp) 0))
        doc (json-of (:body resp))]
    (cond
      (= 200 status)
      (let [cut (vec (take (inc row-limit) (rows-of pn doc)))]
        {:peer pn :state :answered
         :rows (vec (take row-limit cut))
         :truncated (or (> (count cut) row-limit) (true? (:truncated doc)))})

      (= "peer-timeout" (problem-type doc)) {:peer pn :state :timed_out}

      :else {:peer pn :state :away})))

(defn- ask-all
  "Each of `asks`, [row query] pairs, at most `at-once` at the same time;
  one with no answer in its 3 seconds is timed out."
  [eng caller path rows-of asks]
  (into []
        (mapcat (fn [batch]
                  (let [running (mapv (fn [[row query]]
                                        [row (future (ask eng row path query caller rows-of))])
                                      batch)]
                    (mapv (fn [[row f]]
                            (let [a (deref f (+ (long limit-ms) 1000) ::late)]
                              (if (= ::late a)
                                (do (future-cancel f)
                                    {:peer (peer-name row) :state :timed_out})
                                a)))
                          running))))
        (partition-all at-once asks)))

(defn- peers-of
  "Each peer asked, by how it answered (R-14.28)."
  [answers]
  (let [named (fn [pred] (vec (keep #(when (pred %) (:peer %)) answers)))]
    {:answered (named #(= :answered (:state %)))
     :away (named #(= :away (:state %)))
     :timed_out (named #(= :timed_out (:state %)))
     :truncated (named :truncated)}))

(defn merged
  "The local in-flight document `doc` with the peers' `answers` added
  (R-14.28)."
  [doc answers]
  (let [remote (in-flight/answer (into [] (mapcat :rows) answers) {})
        union (fn [a b] (vec (sort (into (set a) b))))]
    (assoc doc
           :groups (into (vec (:groups doc)) (:groups remote))
           :counts (merge-with + (:counts doc) (:counts remote))
           :facets (merge-with union (:facets doc) (:facets remote))
           :peers (peers-of answers))))

(defn in-flight
  "R-14.26: the local in-flight document `doc`, read with `filters` for
  `principal` whose visibility is `vis`, and the fan-out over the peers
  the caller can use. With no such peer `doc` is answered as it is."
  [eng principal vis filters doc]
  (let [peers (usable (owner/finder eng) (owner/caller-of eng principal vis) vis)
        asks (into [] (keep (fn [row]
                              (when-some [q (query-of (peer-name row) filters)]
                                [row q])))
                   peers)]
    (if (empty? peers)
      doc
      (merged doc (ask-all eng (caller-sent principal vis) "/api/-/in-flight"
                           in-flight-rows asks)))))

(defn held
  "R-14.29: the local held document `doc` for `principal` whose
  visibility is `vis`, with the held calls each peer the caller can use
  made for that caller. With no such peer `doc` is answered as it is."
  [eng principal vis doc]
  (let [peers (usable (owner/finder eng) (owner/caller-of eng principal vis) vis)]
    (if (empty? peers)
      doc
      (let [answers (ask-all eng (caller-sent principal vis) "/api/-/watches/held"
                             held-rows (mapv (fn [row] [row ""]) peers))
            remote (into [] (mapcat :rows) answers)]
        (assoc doc
               :rows (into (vec (:rows doc)) remote)
               :total (+ (long (or (:total doc) 0)) (count remote))
               :peers (peers-of answers))))))
