(ns waymark10.server.grants.mayor-of
  "The person's mayor and the person's grants (ticket 7a544339): the
  mayor may do what its person can, at most behind a held call.

  THE PERSON'S MAYOR is an agent acting for a person, whose live grant
  cites the ACTIVE seat named `mayor` that this person owns. Another
  delegate of the person is not its mayor, and neither is a sitter of
  that seat acting for somebody else.

  It SEES the grants whose audience is its person: the grant kind's
  own-surface says `:mayor true`, and `person-of` is what visibility
  asks. It WIDENS one by an ask anchored on it, which
  `requester-holds-the-grant` admits for the mayor and the person
  approves as any ask; grant/extend stays approval-route-only. Its
  REVOKE of one is held for the person's tap, and the Allow replays it
  in the mayor's own hand with allowed_by = the person, which
  no-self-dealing already admits.

  Split out of waymark10.server.grants, which keeps room under its
  ns-size entry; nothing here requires grants."
  (:require [clojure.string :as str]
            [waymark10.guards :as g]
            [waymark10.holds :as holds]
            [waymark10.server.delegation :as delegation]
            [waymark10.server.invoke :as inv]
            [waymark10.server.store :as store]
            [waymark10.types :as t]))

(set! *warn-on-reflection* true)

(defn- nonblank [x] (some-> x str str/trim not-empty))

(defn- mayor-seat?
  "Is `seat` the active seat named `mayor`, owned by one of `ids`?"
  [seat ids]
  (boolean
   (and seat
        (= "active" (name (:state seat)))
        (= "mayor" (str (get-in seat [:data :name])))
        (contains? ids (some-> (get-in seat [:data :owner]) str)))))

(defn- reload
  "The decoded row `id` of `kind`, as stored, or nil."
  [eng kind id]
  (when-some [rdef (get (inv/resources eng) kind)]
    (some->> (store/with-tx (:storage eng)
               (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))
             (inv/decode-row rdef))))

(defn person-of
  "The person whose mayor `principal` is, or nil, as visibility reads
  it: an agent acting for a person, wearing a live grant whose seat —
  `seat`, visibility's resolve of it, unwalled — is the person's mayor.
  `person-ids` is a delay of every id the person answers to."
  [eng principal seat person-ids]
  (when-some [person (nonblank (:acts-for principal))]
    (when (and (= :agent (:type principal)) seat (nil? (:reason seat))
               (mayor-seat? (reload eng :seat (:id seat)) @person-ids))
      person)))

(defn- person-ids
  "Every id the person a guard's principal acts for answers to, read
  through ctx: the id itself, the member row a binding stamped with it
  as `subject`, and that member's own subject."
  [ctx person]
  (let [m ((:read ctx) :member person)]
    (cond-> (into #{person}
                  (map #(str (:id %)))
                  ((:find ctx) :member {:subject person} {:limit 10}))
      (nonblank (get-in m [:data :subject]))
      (conj (nonblank (get-in m [:data :subject]))))))

(defn mayor-of?
  "Is the ctx principal the mayor of the person `who` names? An agent
  acting for a person `who` answers to, sitting in that person's mayor
  seat. false when the ctx cannot look (the render probe)."
  [ctx who]
  (let [p (:principal ctx)
        person (nonblank (:acts-for p))]
    (boolean
     (when (and (= :agent (:type p)) person (:read ctx) (:find ctx))
       (let [ids (person-ids ctx person)]
         (and (contains? ids (str who))
              (some #(mayor-seat? ((:read ctx) :seat %) ids)
                    (delegation/cited-seats ctx))))))))

(g/defguard requester-holds-the-grant
  {:reads [:principal :grant :seat :member]
   :open "The grants you hold are the grants collection, one query away; leave grant_id empty and the ask is a bootstrap that mints its own."
   :explain "An access request extends a grant its requester holds; the named grant's audience must be you, or the person whose mayor you are."}
  [_row inp ctx]
  (let [p (:principal ctx)]
    (cond
      ;; the anchorless ask holds nothing yet — its approval MINTS
      ;; the grant, so there is nothing here to judge
      (nil? (:grant_id inp)) (t/allow)
      (= :system (:type p)) (t/allow)
      ;; render's probe ctx carries no :read — cross-kind admissions
      ;; decline rather than guess (the phase-8 discipline)
      (nil? (:read ctx)) (t/allow)
      :else (let [aud (get-in ((:read ctx) :grant (:grant_id inp)) [:data :audience])]
              ;; the person's mayor anchors on its person's grant: the
              ;; person's approve is what widens it (ticket 7a544339)
              (if (and aud (or (= aud (:id p)) (mayor-of? ctx aud)))
                (t/allow) (t/deny))))))

(g/defguard a-mayors-revoke-waits-on-its-person
  {:reads [:principal :within :seat :member]
   :hold true
   :explain "Held for your person's tap. This grant is your person's, so revoking it is theirs to allow: the call is recorded as a held_call, and their Allow revokes it in your hand."
   :open "No door clears this one. The revoke waits as a held_call for the person's tap."}
  [row _inp ctx]
  ;; only the mayor's revoke of its person's grant waits; every other
  ;; hand is no-self-dealing's to judge, as before. The one such call
  ;; this admits is the engine's replay of the held call the person
  ;; allowed
  (cond
    (not= :agent (:type (:principal ctx))) (t/allow)
    (holds/approved-hold? ctx :grant (:id row)) (t/allow)
    (mayor-of? ctx (get-in row [:data :audience])) (t/deny)
    :else (t/allow)))
