(ns waymark10.server.grants.owner-mayor
  "The owner's Claude is the mayor from its first call (ticket a4f42818):
  on a house whose seed names an owner, the owner's delegate through a
  connector client whose mayor flag is on (`oidc/mayor-clients` — the
  Claude client always, another when its entry says `mayor`, ticket
  efccef57) wears the seeded `mayor` seat's grant with no key, no ask
  and no approval. Each client's delegate has its own grant.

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
  through a client whose flag is off. A grant the owner revoked is never
  minted again for that client; one that expired is, also beside another
  grant that stands.

  A house whose mayor seat names no owner links nothing: its mayor is
  reached by an approved seat ask, and `after-approve!` holds the seat
  for the asking client when the person its delegate acts for approved.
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
  added to its `held_for` by a restate in the name of `as` — the seat's
  owner, or the person who approved the seat ask — unless it is there.
  Without `as`, the seat's owner. → true when the list holds it after."
  ([eng seat client]
   (hold-for-client! eng seat client (get-in seat [:data :owner])))
  ([eng seat client as]
   (let [token (str "connector:" client)
         held (mapv str (get-in seat [:data :held_for]))
         as (str as)]
     (or (some #{token} held)
         (try
           (inv/invoke! eng :seat (str (:id seat)) :restate
                        {:patch true
                         :held_for (conj held token)
                         :note (str "The owner's connector " client
                                    " sits here (tickets a4f42818, efccef57).")}
                        {:principal (t/principal {:id as :type :human
                                                  :roles (set (members/held-roles eng as))})
                         :if-match (inv/etag :seat (str (:id seat)) (:version seat))})
           true
           (catch clojure.lang.ExceptionInfo e
             (binding [*out* *err*]
               (println (str "waymark10 owner-mayor: the mayor seat could not be held for "
                             token " — " (ex-message e) " " (pr-str (ex-data e)))))
             false))))))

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
  the owner's delegate through a connector client whose mayor flag is
  on (`oidc/mayor-clients`): the one of its that stands, accepted before
  offered, or else one minted when none was revoked, the seat held for
  that client first. A seat grant that expired does not stand, so it is
  minted again, also when another grant of the delegate stands (ticket
  327e6937). The delegate's own grants are the only ones read, so a
  revoke on one platform leaves the others' grants as they were. A
  standing grant is answered only after the seat is held for the
  client again — a no-op when it is, and when a restate dropped it,
  the self-heal that lifts the stale `model_not_held` wall. →
  that row, or nil."
  [eng principal]
  (when-some [person (some-> (:acts-for principal) str str/trim not-empty)]
    (when-some [client (some #(when (= (str (:id principal)) (oidc/delegate-id % person)) %)
                             (some-> (:oidc eng) oidc/mayor-clients))]
      (when-some [seat (owners-mayor eng person)]
        (let [seat-id (str (:id seat))
              mine (filter #(= seat-id (some-> (get-in % [:data :seat]) str))
                           (rows eng :grant {:audience (str (:id principal))}))
              live (filter #(standing? eng %) mine)]
          (if-some [standing (or (first (filter #(= "accepted" (name (:state %))) live))
                                 (first live))]
            (do (hold-for-client! eng seat client)
                standing)
            (when (and (not-any? #(= "revoked" (name (:state %))) mine)
                       (hold-for-client! eng seat client))
              (mint! eng principal seat))))))))

(defn after-approve!
  "Post-commit, beside grants/approval-effects! (the router calls both):
  a fresh approve of a full seat ask for the active seat named `mayor`,
  filed by a delegate through a connector client whose mayor flag is on
  and approved by the person that delegate acts for, holds the seat for
  that client (ticket efccef57). A seat grant is dark to a session
  outside the seat's `held_for` (R-5.7), so the grant the approval mints
  would otherwise scope to nothing. This is how a house whose mayor
  seat names no owner, where `link!` mints nothing, reaches its mayor
  from a second platform. Every other write passes through. → result."
  [eng rdef action-name result]
  (when (and (= "approval_request" (some-> (:kind rdef) name))
             (= "approve" (some-> action-name name))
             (:transition result)
             (nil? (:replayed? result)))
    (let [ask (:row result)
          asker (str (get-in ask [:data :requested_by]))
          approver (some-> (get-in ask [:data :approved_by]) str not-empty)
          client (some #(when (str/starts-with? asker (str % ":")) %)
                       (some-> (:oidc eng) oidc/mayor-clients))
          seat (when (= "mayor" (some-> (get-in ask [:data :seat]) str str/trim))
                 (first (filter #(= "active" (name (:state %)))
                                (rows eng :seat {:name "mayor"}))))]
      (when (and client approver seat
                 (not (true? (get-in ask [:data :substitute])))
                 (contains? (person-ids eng (subs asker (inc (count client)))) approver))
        (hold-for-client! eng seat client approver))))
  result)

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
