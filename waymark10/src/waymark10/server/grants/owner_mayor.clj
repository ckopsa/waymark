(ns waymark10.server.grants.owner-mayor
  "The owner's Claude is the mayor from its first call (ticket a4f42818):
  on a house whose seed names an owner, the owner's delegate through the
  house's Claude connector client (`oidc/connector-client`) wears the
  seeded `mayor` seat's grant with no key, no ask and no approval.

  The link is made at the delegate's FIRST SIGN-IN, not by the seed:
  the delegate's id is `<client id>:<sub>`, and the client id lives in
  the engine's :delegate-clients config, which a seed cannot know. So
  a request of that delegate whose grant cites no seat — nothing
  stands, or only a grant of its own that cites none (ticket 327e6937)
  — asks `link!`, which mints one citing the seat when none stands, the
  way `seats.grant/mint-seat-grant!` mints a sitter's, and
  `worn-visibility` accepts it on the same request.

  THE SEAT GRANT IS WORN FIRST: when the mayor grant and another grant
  of the delegate stand at once, the delegate wears the mayor grant,
  whichever is newer (`worn`), as it did on 2026-12-04.

  A seat grant is dark to a session outside the seat's `held_for`
  (R-5.7, resolve-seat's model wall), and the seed holds the mayor for
  its model alone. So the link first adds `connector:<client>` to that
  list, through the seat's own `restate` as the seat's owner — the
  person the owner decided this for, recorded in the seat's log.

  Nobody else's delegate is linked, and neither is the owner's delegate
  through any other client. A grant the owner revoked is never minted
  again; one that expired is, also beside another grant that stands.
  One left offered, unexpired and not accepted blocks a second mint,
  so a refused accept cannot mint on every request.
  Split out of waymark10.server.grants, which keeps room under its
  ns-size entry; nothing here requires grants."
  (:require [clojure.string :as str]
            [waymark10.server.invoke :as inv]
            [waymark10.server.members :as members]
            [waymark10.server.oidc :as oidc]
            [waymark10.server.store :as store]
            [waymark10.types :as t])
  (:import (java.time Instant)))

(set! *warn-on-reflection* true)

(def ^:private actor
  "The approvals actor `grants/approvals-actor` names, spelled here
  because this namespace cannot require grants: the link is minted as
  an approved seat ask's grant is."
  (t/principal {:id "waymark10-grants" :type :system
                :display "Grant approvals"}))

(defn- rows
  "The decoded rows of `kind` matching `where`, or nil on an engine
  that serves no such kind."
  [eng kind where]
  (when-some [rdef (get (inv/resources eng) kind)]
    (mapv #(inv/decode-row rdef %)
          (store/with-tx (:storage eng)
            (fn [tx]
              (store/query-rows (:storage eng) tx kind where
                                {:limit 100 :newest-first true}))))))

(defn- reload
  "The decoded row `id` of `kind`, as stored, or nil."
  [eng kind id]
  (when-some [rdef (get (inv/resources eng) kind)]
    (some->> (store/with-tx (:storage eng)
               (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))
             (inv/decode-row rdef))))

(defn- standing?
  "Whether grant `g` still confers or could: accepted or offered, its
  end not passed on the engine's clock, as `standing-grant-for` judges."
  [eng g]
  (let [exp (get-in g [:data :expires_at])]
    (and (contains? #{"offered" "accepted"} (name (:state g)))
         (or (nil? exp) (neg? (compare ((:now-fn eng)) exp))))))

(defn- person-ids
  "The ids the person a delegate acts for answers to: the sign-in
  subject, and the member row a binding stamped with it."
  [eng person]
  (into #{person} (map #(str (:id %))) (rows eng :member {:subject person})))

(defn- owners-mayor
  "The active seat named `mayor` that this person owns, or nil."
  [eng person]
  (let [ids (person-ids eng person)]
    (first (filter #(and (= "active" (name (:state %)))
                         (contains? ids (some-> (get-in % [:data :owner]) str)))
                   (rows eng :seat {:name "mayor"})))))

(defn- hold-for-client!
  "The mayor seat held for the connector client too: `connector:<client>`
  added to its `held_for` by its owner's restate, unless it is there.
  → true when the list holds it after."
  [eng seat client]
  (let [token (str "connector:" client)
        held (mapv str (get-in seat [:data :held_for]))
        owner (str (get-in seat [:data :owner]))]
    (or (some #{token} held)
        (try
          (inv/invoke! eng :seat (str (:id seat)) :restate
                       {:patch true
                        :held_for (conj held token)
                        :note "The owner's Claude connector sits here from its first call (ticket a4f42818)."}
                       {:principal (t/principal {:id owner :type :human
                                                 :roles (set (members/held-roles eng owner))})
                        :if-match (inv/etag :seat (str (:id seat)) (:version seat))})
          true
          (catch clojure.lang.ExceptionInfo e
            (binding [*out* *err*]
              (println (str "waymark10 owner-mayor: the mayor seat could not be held for "
                            token " — " (ex-message e) " " (pr-str (ex-data e)))))
            false)))))

(defn- mint!
  "A grant citing `seat` for `principal`, minted as an approved seat
  ask's is, ending after the seat's standing_ttl_seconds on the
  engine's clock. → the row as stored, or nil when the create refuses."
  [eng principal seat]
  (let [ttl (long (or (get-in seat [:data :standing_ttl_seconds]) 0))
        ^Instant now ((:now-fn eng))]
    (try
      (some->> (inv/create! eng :grant
                            (cond-> {:audience (str (:id principal))
                                     :seat (str (:id seat))
                                     :substitute false}
                              (pos? ttl)
                              (assoc :expires_at (str (.plusSeconds now ttl))))
                            {:principal actor})
               :row :id (reload eng :grant))
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn link!
  "The grant citing the owner's mayor seat for `principal`, when it is
  the owner's delegate through the house's Claude connector client: the
  one of its that stands, accepted before offered, or else one minted
  when none was revoked, the seat held for that client first. A seat
  grant that expired does not stand, so it is minted again, also when
  another grant of the delegate stands (ticket 327e6937). → that row,
  or nil."
  [eng principal]
  (when-some [person (some-> (:acts-for principal) str str/trim not-empty)]
    (when-some [client (some-> (:oidc eng) oidc/connector-client)]
      (when (= (str (:id principal)) (oidc/delegate-id client person))
        (when-some [seat (owners-mayor eng person)]
          (let [seat-id (str (:id seat))
                mine (filter #(= seat-id (some-> (get-in % [:data :seat]) str))
                             (rows eng :grant {:audience (str (:id principal))}))
                live (filter #(standing? eng %) mine)]
            (or (first (filter #(= "accepted" (name (:state %))) live))
                (first live)
                (when (and (not-any? #(= "revoked" (name (:state %))) mine)
                           (hold-for-client! eng seat client))
                  (mint! eng principal seat)))))))))

(defn worn
  "The grant a delegate acting for a person wears, given `standing`, the
  newest grant of its own that stands (or nil): that one when it cites
  a seat, and otherwise the owner's mayor grant `link!` answers, or
  `standing` when it answers none. So when the mayor grant and a
  personal grant stand at once, the owner's delegate wears the mayor
  grant, whichever is newer. `link!` runs only here: for a delegate
  that acts for a person, whose grant cites no seat."
  [eng principal standing]
  (if (some-> (get-in standing [:data :seat]) str not-empty)
    standing
    (or (link! eng principal) standing)))
