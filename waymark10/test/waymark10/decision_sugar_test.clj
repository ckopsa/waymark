(ns waymark10.decision-sugar-test
  "Two spellings, one law — the batch-G invariant turned on the
  framework's own oldest verdict machine.

  approval_request was hand-written for a year before there was a
  :decision key: three states, two verdict actions, a four-eyes wall,
  a requester stamped at birth, a default leash, a decision queue with
  its own filter and sort. This suite keeps that hand-written spelling
  alive — constructed here byte-for-byte from the pre-sugar source,
  citing grants.clj's own guard and handler objects so the imperative
  residue hashes as itself — and pins the two things that make the
  sugar safe to have added at all:

  1. the sugared declaration and the split one are THE SAME MAP, and
  2. their fingerprint hashes are byte-identical, and equal to the
     literal pinned below — the hash approval_request carried before
     the :decision key existed.

  If either moves, the sugar changed the law and the generalization
  failed. The literal pin is the stronger half: it survives a future
  refactor that rewrites this file's old spelling too.

  Sharing rules, inherited from waymark10.batch-g-invariance-test and
  mealplan10.style-invariance-test:
  - code guards and handlers hash by canonical printed form, so the
    old spelling cites the very objects the new spelling reaches for;
  - g/not-the-field mints a FRESH :check fn per call (the g/require
    precedent), so the sugar's decider wall and grants.clj's own
    someone-else-decides are distinct OBJECTS with identical forms —
    map equality is asserted modulo those two closures, and the hash
    equality is what proves they are one law;
  - :on-create is not fingerprinted and the sugar MINTS it, so it is
    compared by BEHAVIOUR (the stamps it lands) rather than by object
    identity;
  - :schema and :create-schema are compared as ENTRY MAPS, because
    the sugar appends the entries it owns and a malli [:map …] form
    is an ordered vector while the fingerprint's storage facet sorts
    its columns. Order is spelling; the entries are law."
  (:require [clojure.test :refer [deftest is testing]]
            [waymark10.fingerprint :as fp]
            [waymark10.guards :as g]
            [waymark10.resource :as r]
            [waymark10.schema :as schema]
            [waymark10.server.authority-purposes :as purposes]
            [waymark10.server.grants :as grants]
            [waymark10.server.grants.peer-ask :as peer-ask]
            [waymark10.server.peering.owner :as po]
            [waymark10.server.roles :as roles]
            [waymark10.types :as t]))

;; ── the pre-sugar spelling of approval_request ──────────────────────
;; Copied from grants.clj as it stood at waymark-442.5, comments
;; stripped. :on-create is a placeholder: the real one is judged by
;; behaviour below, because the sugar mints a fresh fn and an fn is
;; not comparable by =.

(def ^:private split-approval-request
  {:kind :approval_request
   :plural "approval_requests"
   :purpose purposes/approval-request
   :states [:offered :approved :denied]
   :initial :offered
   :terminal #{:approved :denied}
   :nav :system
   :holder-field {:offered :waits_on}
   :summary "Access request by {data.requested_by} · {state} · until {data.expires_at}"
   :left-by [{:in #{:offered} :by :person :via :approve :to :approved}
             {:in #{:offered} :by :person :via :deny :to :denied}]
   ;; the prose is the sugar's too, on the same argument the :note
   ;; comment below records (waymark-0ee, widened to :asks and :expires
   ;; by waymark-7rw): the hand spelling carries the very words the
   ;; sugar mints, here the ones approval_request spells for itself in
   ;; its :asks / :expires maps
   :schema [:map
            [:grant_id {:optional true :kind :grant
                        :x-display {:label "Widen this grant"
                                    :help "The grant you already hold and want more of. Leave it empty for the bootstrap ask — an approval then mints a fresh grant in your name."}}
             [:maybe :waymark/ref]]
            [:task {:not-a-ref "The question, in words: never a row id, whatever the field is called."
                    :x-display
                    {:label "What you need it for"
                     :help "The work this access is for, in one sentence. The approver is deciding about the TASK as much as the scope — 'file the week's receipts' earns a yes that 'admin' does not."}}
             [:string {:min 1 :max 240}]]
            [:scope {:optional true
                     :examples [grants/scope-example]
                     :x-display {:label "What you are asking for"
                                 :spelled-by-hand "A scope is a list of entries — a kind, its actions, the rows, fields and filter that narrow it — and a list of maps can't list another kind's field names, so each entry is typed by hand: the example above is the whole shape, and the chips beside the box offer every kind and action name."
                                 :help "The leash you want, entry by entry: a kind, the actions on it, and optionally the rows, fields and filter that narrow it. Ask for the least that does the job — an approver reads this. Leave it empty when you are asking to sit in a seat: the office's scope is the ask."}}
             grants/scope-schema]
            ;; the seat pair (spec-seat.md R-5.4) — the ask spells the
            ;; office's NAME and the mint resolves it to the ref
            [:seat {:optional true
                    :not-a-ref "The seat's NAME, spelled out loud; the mint resolves it to the row and writes the ref on the grant."
                    :x-display {:raw true
                                :label "The seat you are asking to sit in"
                                :help "The name of an office somebody already opened — \"inbox-clerk\", say. What it opens is the seat's own scope, read fresh at every request, so a restate of the seat moves your leash with it and you never ask again for the same office."}}
             [:maybe [:string {:min 1 :max 40}]]]
            [:substitute {:optional true
                          :x-display {:label "As a substitute"
                                      :help "Tick this to stand in rather than hold the seat: a substitute gets the seat's scope minus its drop list, reads the seat's memory without writing it, and is not limited to one per seat."}}
             [:maybe :boolean]]
            [:waits_on {:optional true :kind :member
                        :x-display {:label "Waits on"
                                    :help "The member who must approve this ask: the person the requesting seat or delegate acts for, or the requester themselves. The engine stamps it at birth."}}
             [:maybe :waymark/ref]]
            [:domain {:optional true
                      :not-a-ref "The domain's NAME, as the seat's domain row spells it: never a row id."
                      :x-display {:label "The requester's domain"
                                  :help "The name of the domain the requesting seat was in when it asked. The engine stamps it at birth. An ask with none filters as factory."}}
             [:string {:min 1 :max 120}]]
            [:expires_at {:optional true
                          :x-display
                          {:label "Good until"
                           :help "When the access should die on its own. Leave it empty and the engine stamps its own short default at birth, so the approver approves the leash that will actually exist."}}
             [:maybe :waymark/instant]]
            [:requested_by {:optional true :x-display {:raw true}
                            :x-ref {:principal true}}
             [:maybe [:string {:max 128}]]]
            [:approved_by {:optional true :x-display {:raw true}
                           :x-ref {:principal true}}
             [:maybe [:string {:max 128}]]]
            [:note {:optional true
                    :not-a-ref "The verdict's reason, in words: never a row id, whatever the field is called."}
             [:maybe [:string {:max 240}]]]]
   :create-schema [:map
                   [:grant_id {:optional true :kind :grant
                               :x-display {:label "Widen this grant"
                                           :help "The grant you already hold and want more of. Leave it empty for the bootstrap ask — an approval then mints a fresh grant in your name."}}
                    [:maybe :waymark/ref]]
                   [:task {:not-a-ref "The question, in words: never a row id, whatever the field is called."
                           :x-display
                           {:label "What you need it for"
                            :help "The work this access is for, in one sentence. The approver is deciding about the TASK as much as the scope — 'file the week's receipts' earns a yes that 'admin' does not."}}
                    [:string {:min 1 :max 240}]]
                   [:scope {:optional true
                            :examples [grants/scope-example]
                            :x-display {:label "What you are asking for"
                                        :spelled-by-hand "A scope is a list of entries — a kind, its actions, the rows, fields and filter that narrow it — and a list of maps can't list another kind's field names, so each entry is typed by hand: the example above is the whole shape, and the chips beside the box offer every kind and action name."
                                        :help "The leash you want, entry by entry: a kind, the actions on it, and optionally the rows, fields and filter that narrow it. Ask for the least that does the job — an approver reads this. Leave it empty when you are asking to sit in a seat: the office's scope is the ask."}}
                    grants/scope-schema]
                   [:seat {:optional true
                           :not-a-ref "The seat's NAME, spelled out loud; the mint resolves it to the row and writes the ref on the grant."
                           :x-display {:raw true
                                       :label "The seat you are asking to sit in"
                                       :help "The name of an office somebody already opened — \"inbox-clerk\", say. What it opens is the seat's own scope, read fresh at every request, so a restate of the seat moves your leash with it and you never ask again for the same office."}}
                    [:maybe [:string {:min 1 :max 40}]]]
                   [:substitute {:optional true
                                 :x-display {:label "As a substitute"
                                             :help "Tick this to stand in rather than hold the seat: a substitute gets the seat's scope minus its drop list, reads the seat's memory without writing it, and is not limited to one per seat."}}
                    [:maybe :boolean]]
                   [:expires_at {:optional true
                                 :x-display
                                 {:label "Good until"
                                  :help "When the access should die on its own. Leave it empty and the engine stamps its own short default at birth, so the approver approves the leash that will actually exist."}}
                    [:maybe :waymark/instant]]]
   :filterable {:state #{:eq :in}
                :grant_id #{:eq}
                :domain #{:eq}
                :requested_by #{:eq}}
   :absent-as {:domain "factory"}
   :sortable {:fields [:created_at] :default "-created_at"}
   :default-filters {:state "offered"}
   :links [{:rel "grant" :kind :grant
            :href "/api/grants/{data.grant_id}"
            :summary "The grant this request extends or minted"}]
   :create-guards [grants/requester-is-named
                   peer-ask/a-peer-asks-for-nothing
                   grants/requester-holds-the-grant
                   grants/an-anchorless-ask-names-its-grant
                   grants/asks-are-paced
                   grants/asks-are-few
                   grants/asks-are-short
                   grants/ask-names-one-thing
                   grants/extend-of-a-seat-holds-no-scope
                   grants/a-seated-ask-spells-no-scope
                   grants/the-seat-is-open
                   grants/model-may-sit
                   grants/scope-names-real-kinds
                   grants/scope-names-real-actions
                   po/scope-peer-kinds-are-whole
                   grants/scope-filters-are-filterable
                   grants/scope-omits-private-kinds
                   grants/scope-ends-are-stated]
   :scenarios [grants/the-asker-does-not-decide
               grants/another-principal-may-deny]
   :deviations
   ["`seat-has-one-sitter` (R-5.8) reads a PAGE of accepted grants rather than a query filtered by seat: `grant.seat` is optional, and a promoted column — the thing a filter would walk — is generated only for a non-`:maybe` entry (the sitting kind records the same wall). The door it runs at is a person's tap on an approval, not a sitter's request, so one page is the right price for a wall that must not be wrong."
    "A seat ask is a BOOTSTRAP ask (R-5.4's middle row): its approval mints rather than extends, even when it names a `grant_id` — discover tells every agent to anchor, so a connector's seat ask does, and the anchored grant is left as it was. An anchored ask on a grant that already cites the asked seat is the third row — expiry only — and `extend-of-a-seat-holds-no-scope` is what keeps it there."]
   :own-surface {:by :requested_by
                 :actions #{"create" "approve" "deny"}}
   :on-create (fn [row _ctx] row)
   :actions
   {:approve {:from #{:offered} :to :approved
              :guards [grants/someone-else-decides roles/a-manager
                       grants/grant-still-accepting grants/seat-has-one-sitter]
              :safety {:idempotent true :reversible false :confirm true
                       :consequence "The requester's grant gains exactly the scope shown, immediately."}
              :handler grants/stamp-approver
              :display {:label "Approve" :style :primary :order 1}}
    :deny {:from #{:offered} :to :denied
           ;; the note's prose is the sugar's too (waymark-0ee): a
           ;; generated field with no label and no hint is a usability
           ;; warning the declaration's author cannot clear, so the
           ;; hand spelling carries the very words the sugar mints
           :input [:map [:note {:optional true
                                :not-a-ref "The verdict's reason, in words: never a row id, whatever the field is called."
                                :x-display
                                {:label "Note"
                                 :help (str "Optional. Say why, in a sentence "
                                            "the asker will read beside the "
                                            "verdict.")}}
                         [:maybe [:string {:max 240}]]]]
           :edit {:prefill [:note] :fence false
                  :unfenced-reason "A denial's note is written once with the verdict; a frozen offered ask has nothing to clobber."}
           :guards [grants/someone-else-decides]
           :safety {:idempotent true :reversible false :confirm false
                    :one-way "A denied ask stays on record; asking differently is a new request."}
           :handler grants/record-verdict-note
           :display {:label "Deny" :style :danger :order 9}}}})

(def ^:private split (r/normalize-resource split-approval-request))
(def ^:private sugared (into {} grants/approval-request))

(defn- strip-checks
  "Both spellings' decider walls compute the same verdict from the
  same printed form; only the closure objects differ (a factory mints
  one per call). Blank them so map equality can speak about
  everything else."
  [rmap]
  (update rmap :actions
          (fn [as]
            (into (sorted-map)
                  (map (fn [[an a]]
                         [an (update a :guards
                                     #(mapv (fn [g] (dissoc g :check)) %))]))
                  as))))

(deftest the-sugar-projects-the-very-map-the-hand-spelling-declared
  (let [ks [:on-create :schema :create-schema]]
    (is (= (strip-checks (apply dissoc split ks))
           (strip-checks (apply dissoc sugared ks)))
        "one normalized map, two spellings"))
  (testing "the schema entries the sugar appends are the ones the hand wrote"
    (is (= (schema/entry-map (:schema split))
           (schema/entry-map (:schema sugared))))
    (is (= (schema/entry-map (:create-schema split))
           (schema/entry-map (:create-schema sugared))))
    (is (not (contains? (schema/entry-map (:create-schema sugared)) :waits_on))
        "an :engine-fields entry is stamped at birth, never offered at create"))
  (testing "the decider wall is one law in two objects"
    (doseq [[an a] (:actions sugared)]
      ;; both sides carry a :when tree, so the fingerprint reads the LAW
      ;; (docs/spec-related-row-law.md §6) — assert that first, or the
      ;; comparison below would pass on two guards with no tree at all
      (is (seq? (:when (first (:guards a))))
          (str (name an) "'s decider wall carries its tree"))
      (is (= (:when (first (:guards a)))
             (:when grants/someone-else-decides))
          (str (name an) "'s first guard IS someone-else-decides, by tree")))))

(deftest the-minted-on-create-stamps-what-the-hand-written-one-stamped
  (let [now (java.time.Instant/parse "2026-08-24T18:00:00Z")
        ctx (t/ctx {:principal (t/principal {:id "agent-ari" :type :agent})
                    :now now
                    :services {:grant-default-ttl-seconds 3600}})
        stamped ((:on-create sugared) {:data {:task "read the pantry"}} ctx)]
    (is (= "agent-ari" (get-in stamped [:data :requested_by]))
        "the requester is stamped from the acting principal, never supplied")
    (is (= (.plusSeconds now 3600) (get-in stamped [:data :expires_at]))
        "a blank leash gets the deployment's configured default TTL")
    (let [asked (.plusSeconds now 900)
          kept ((:on-create sugared)
                {:data {:task "read the pantry" :expires_at asked}} ctx)]
      (is (= asked (get-in kept [:data :expires_at]))
          "a leash the asker named is left exactly as asked"))))

(deftest an-unconfigured-ask-defaults-to-the-24-hour-cap
  ;; waymark-h6y: the grant copies the ask's expires_at, so a short
  ;; default made the offer window the grant's whole life
  (let [now (java.time.Instant/parse "2026-08-24T18:00:00Z")
        ctx (t/ctx {:principal (t/principal {:id "agent-ari" :type :agent})
                    :now now})
        stamped ((:on-create grants/approval-request)
                 {:data {:task "read the pantry"}} ctx)]
    (is (= (.plusSeconds now 86400) (get-in stamped [:data :expires_at]))
        "with no configured TTL, a blank leash runs 24 hours from filing")))

(deftest a-claude-connector-ask-defaults-to-thirty-days
  ;; ticket fdf054dc: a Claude connector session cannot sit in a seat,
  ;; so its blank leash runs a month; every other asker keeps a day
  (let [now (java.time.Instant/parse "2026-08-24T18:00:00Z")
        stamp (fn [pid]
                (get-in ((:on-create grants/approval-request)
                         {:data {:task "read the pantry"}}
                         (t/ctx {:principal (t/principal {:id pid :type :agent})
                                 :now now}))
                        [:data :expires_at]))]
    (is (= (.plusSeconds now 2592000) (stamp "waymark10-connector-claude:x"))
        "a connector's blank leash runs 30 days from filing")
    (is (= (.plusSeconds now 86400) (stamp "agent-ari"))
        "a plain agent's blank leash still runs 24 hours")))

(def ^:private the-canonical-hash
  ;; The hash approval_request carried BEFORE the :decision key
  ;; existed — recomputed from the pre-sugar source at waymark-442.5
  ;; and pinned as a literal so no future respelling can move this
  ;; fingerprint even if it rewrites the split spelling above too.
  ;; Re-pin only for a deliberate law change, with a note saying why.
  ;;
  ;; THE LAW MOVED, deliberately (docs/spec-seat.md § 5, § 16's own
  ;; note that this pin must be updated with the change): the ask
  ;; gained `seat` and `substitute`, its `scope` became optional
  ;; because two of the three ask shapes carry none, and `approve`
  ;; gained the one-full-sitter wall — a guard on a verdict, which is
  ;; machine-facet law. Re-pinned from the first CI run (fc587884) —
  ;; the failure prints the hash to paste. This paragraph is the note
  ;; the comment above asks for.
  ;;
  ;; A CREATE WALL JOINED (waymark-7v7v): create gained
  ;; an-anchorless-ask-names-its-grant, which refuses an anchorless ask
  ;; from a holder of several live grants. The hash did NOT move and no
  ;; re-pin was owed: create-door guards were outside the fingerprint
  ;; until waymark-442.9, below.
  ;;
  ;; THE LAW MOVED AGAIN (waymark-442.9): create-door guards joined the
  ;; fingerprint (create.guards, absent when a kind declares none), so
  ;; the ask's create walls now show in its hash — and the edit above,
  ;; which never moved it, finally does. Re-pinned from CI (PR #298).
  ;;
  ;; THE LAW MOVED AGAIN (waymark-ti0): scope-omits-private-kinds, a
  ;; create wall here and on :grant, reads :own-surface :grantable off
  ;; the registry instead of a literal naming three app kinds — same
  ;; refusals, new body, new hash. Re-pinned from CI (PR #531).
  ;;
  ;; THE LAW MOVED AGAIN (ticket de862cf9, epic aff24e84 piece 3): the
  ;; ask gained `domain`, the name of its requester's seat's domain,
  ;; filterable by :eq with :absent-as factory. Re-pinned from the
  ;; bench's run 37167345732, where this assertion alone failed.
  ;;
  ;; THE LAW MOVED AGAIN (ticket d4211f9a): scope-filters-are-filterable,
  ;; a create wall here, lets several entries filter one kind when one
  ;; of them names an action — read these, act on those — and its
  ;; sentence says so. Re-pinned from the bench's run 38260956126, where
  ;; this assertion alone failed.
  ;;
  ;; THE LAW MOVED AGAIN (ticket c823dc49): create gained
  ;; scope-ends-are-stated, the wall the seat already carried — an
  ;; ask's scope entry with `until` states `because`, parses, and ends
  ;; at most 30 days ahead. Re-pinned from the bench's run 38276641700,
  ;; where this assertion alone failed.
  ;;
  ;; THE LAW MOVED AGAIN (ticket 40d9c53b, epic 46831b3c R-3.2):
  ;; approve gained roles/a-manager — widening authority is a
  ;; manager's; deny is unchanged. Re-pinned from the bench's run
  ;; 38853987049, where this assertion alone failed.
  ;;
  ;; THE LAW MOVED AGAIN (ticket a9f4f61d, docs/spec-related-row-law.md
  ;; §9 step 9): the decider wall, g/not-the-field, emits the tree
  ;; (not= (data :requested_by) (me)) instead of a hand-built fn form.
  ;; Re-pinned from the bench's run 39458878015.
  ;;
  ;; THE STORAGE FACET MOVED (ticket 68ebaa0f): a filterable :eq field
  ;; carries a btree index by default. Re-pinned from the bench's run
  ;; 39454221923, where this assertion alone failed; re-pinned over
  ;; a9f4f61d's hash from the bench's run 39470505770 after the merge.
  ;;
  ;; THE SCOPE ENTRY GREW (ticket a0ac8694, docs/spec-teams.md §6): an
  ;; ask's scope entry may carry :team-of. Re-pinned from the bench's
  ;; run 39725113095.
  ;;
  ;; A CREATE GUARD JOINED (ticket 37c67ddb): a-seated-ask-spells-no-scope
  ;; refuses a seat sitter's anchorless scope ask. Re-pinned from the
  ;; bench's run 40558269404.
  ;;
  ;; THE LAW MOVED AGAIN (ticket fdf054dc): asks-are-short caps a
  ;; scope ask by its requester's principal (ask-ttl: a Claude
  ;; connector session runs 30 days, every other asker a day) and reads
  ;; :principal. Re-pinned from the bench's run 41225672144, where this
  ;; assertion alone failed.
  ;;
  ;; MODEL-MAY-SIT ADMITS CONNECTORS (ticket aaa8085e, R-5.7): a seat's
  ;; held_for / substitute_for may name `connector:<client>`, and the
  ;; guard passes that client's delegates. Re-pinned from the bench's
  ;; run 41930800840, where this hash alone moved.
  ;;
  ;; AN ANCHORED SEAT ASK MINTS (ticket 01df0682): the seat-ask
  ;; deviation now says a seat ask's approval mints even when it names a
  ;; `grant_id`. Re-pinned from the bench's run 41933917550.
  ;;
  ;; A REFUSAL NAMES ITS CROSS-ROW FIX (ticket 58fe4a33):
  ;; extend-of-a-seat-holds-no-scope now binds a seat/restate remedy,
  ;; prefilled. Re-pinned from the bench's run 42873119047, where this
  ;; hash alone moved.
  ;;
  ;; ONE ENTRY READS EVERY KIND (ticket 6aad331d): scope-names-real-kinds
  ;; admits `{kind: "*"}` and its explain sentence says so, beside the
  ;; nearest kinds main's refusal names. Re-pinned from the bench's run
  ;; 42880093438, where this hash alone moved.
  ;;
  ;; EACH CONNECTOR CLIENT HAS A MAYOR FLAG (ticket efccef57):
  ;; model-may-sit reads :services, so a full ask for the mayor seat
  ;; from a delegate of a client whose flag is on passes it. Re-pinned
  ;; from the bench's run 47507120581, where this hash alone moved.
  ;;
  ;; A GRANT NAMES A REMOTE KIND (ticket 2fa1ddd0): scope-names-real-kinds
  ;; reads `~` kinds against a live peer's published list, and
  ;; scope-peer-kinds-are-whole (R-8.2, R-8.6) guards the ask. Re-pinned
  ;; from the bench's run 47547406320.
  ;;
  ;; A PEER FILES NO ASK (ticket 13c46c30, R-1.25): create gained
  ;; a-peer-asks-for-nothing, which refuses a `peer:<id>` requester.
  ;; Re-pinned from the bench's run 47736081269.
  ;;
  ;; AN AWAY PEER'S KINDS STAY NAMEABLE (ticket ce40b7e3): scope-names-
  ;; real-kinds reads `~` kinds against the peer's last known surface,
  ;; not only a live one's. Re-pinned from the bench's run 48448225707.
  "3224d9649523e438a7131db6f32f32fa115ab7998c5f7fe1981f9bf4b3af47d6")

(deftest the-decision-sugar-moved-not-one-byte-of-law
  (is (= (fp/fingerprint-hash (r/fingerprint split))
         (fp/fingerprint-hash (r/fingerprint grants/approval-request)))
      "byte-identical fingerprint hashes: two spellings, one law")
  (let [actual (fp/fingerprint-hash (r/fingerprint grants/approval-request))]
    (is (= the-canonical-hash actual)
        (str "…and the hash is the one the hand-written machine always had"
             " (re-pin to " actual " only for a deliberate law change)"))))

;; ── the sugar's own refusals ────────────────────────────────────────
;; Each is a sentence the declaration surface owes an author, checked
;; where a reader can see it rather than trusted from a docstring.

(defn- refusal [rmap]
  (try (r/normalize-resource rmap) nil
       (catch Exception e (ex-message e))))

(def ^:private minimal
  {:kind :verdict_probe
   :plural "verdict_probes"
   :summary "{data.ask} · {state}"
   :decision {:asks :ask
              :by :asked_by
              :decider {:not :asked_by}
              :verdicts [{:name :yes :to :allowed}
                         {:name :no :to :refused}]}})

(deftest the-sugar-refuses-what-it-cannot-mean
  (testing "a decision projects an honest machine from the floor alone"
    (let [r (r/normalize-resource minimal)]
      (is (= [:offered :allowed :refused] (:states r)))
      (is (= :offered (:initial r)))
      (is (= #{:allowed :refused} (:terminal r)))
      (is (= #{:yes :no} (set (keys (:actions r)))))
      (is (= :system (:nav r)))
      (is (= {:state "offered"} (:default-filters r)))))
  (testing "one verdict is a task with a checkbox"
    (is (re-find #":verdicts is two or more"
                 (refusal (assoc-in minimal [:decision :verdicts]
                                    [{:name :yes :to :allowed}])))))
  (testing "a decision that lands nowhere is a queue that never drains"
    (is (re-find #"no verdict leaves"
                 (refusal (assoc-in minimal [:decision :verdicts]
                                    [{:name :yes :to :offered}
                                     {:name :no :to :offered}])))))
  (testing "one home per action"
    (is (re-find #"one home per action"
                 (refusal (assoc minimal :actions
                                 {:yes {:from #{:offered} :to :allowed}})))))
  (testing "a birth hook COMPOSES with the stamps, stamps first (waymark-42m)"
    (let [r (r/normalize-resource
             (assoc minimal :on-create
                    (fn [row _ctx]
                      ;; the author's hook reads what the sugar already
                      ;; stamped — which is the whole point of the order
                      (assoc-in row [:data :derived_from]
                                (get-in row [:data :asked_by])))))
          born ((:on-create r) {:data {:ask "may I"}}
                {:principal {:id "iris"} :now (java.time.Instant/ofEpochSecond 0)})]
      (is (= "iris" (get-in born [:data :asked_by]))
          "the decision's own stamp still lands")
      (is (= "iris" (get-in born [:data :derived_from]))
          "and the author's hook runs after it, on the stamped row")))
  (testing "a decider that says nothing"
    (is (re-find #":decider says nothing"
                 (refusal (assoc-in minimal [:decision :decider] {}))))
    (is (re-find #":decider says nothing"
                 (refusal (update-in minimal [:decision] dissoc :decider)))
        "silence still refuses — an omitted :decider is a typo far more
         often than it is a policy"))
  (testing ":anyone is a wall's absence, said out loud (waymark-iqa.4)"
    (let [r (r/normalize-resource
             (assoc-in minimal [:decision :decider] :anyone))]
      (is (= [] (:guards (get-in r [:actions :yes])))
          "no wall means no guard — a guard that refuses nobody would
           print its name into every decision record it never stopped")
      (is (= [] (:guards (get-in r [:actions :no]))))
      (is (= #{:yes :no} (set (keys (:actions r))))
          "everything else the sugar projects is untouched")))
  (testing "two walls cannot share one sentence"
    (is (re-find #"give\s+each wall its own"
                 (refusal (assoc-in minimal [:decision :decider]
                                    {:not :asked_by :role "parent"
                                     :explain "one sentence, two walls"})))))
  (testing "a typo in the decision map refuses at the def site"
    (is (re-find #"unknown key"
                 (refusal (assoc-in minimal [:decision :verdict] []))))
    (is (re-find #"unknown key"
                 (refusal (update-in minimal [:decision :verdicts 0]
                                     assoc :labell "Yes"))))))

(deftest the-own-surface-is-a-declaration-not-a-literal
  (testing "a bare field is the one-branch case"
    (is (= {:by [[:requested_by]] :all false
            :actions #{"create" "approve" "deny"}}
           (:own-surface grants/approval-request))))
  (testing "a decision spelling :own-surface true owns its verdict doors"
    (let [r (r/normalize-resource
             (assoc-in minimal [:decision :own-surface] true))]
      (is (= {:by [[:asked_by]] :all false :actions #{"create" "yes" "no"}}
             (:own-surface r)))))
  (testing "owned by nobody and owned by everybody are not one typo apart"
    (is (re-find #"names neither :by"
                 (refusal (assoc minimal :own-surface {:actions #{"create"}}))))))

;; ── the pacing sentence, per declared unit ──────────────────────────
;; waymark-iqa.19 folded the unit into :asks-are-paced's :explain. The
;; hourly bytes are pinned by the-canonical-hash above; the other two
;; units had no reader until this.

(defn- paced-refusal
  "The sentence an asker reads when `pacing` refuses a second ask made
  thirty seconds after the first."
  [pacing]
  (let [r (r/normalize-resource (assoc-in minimal [:decision :pacing] pacing))
        paced (first (filter #(= :asks-are-paced (:name %)) (:create-guards r)))
        now (java.time.Instant/parse "2026-08-24T18:00:00Z")
        ctx (t/ctx {:principal (t/principal {:id "agent-ari" :type :agent})
                    :now now
                    :find (fn [_kind _where _opts]
                            [{:id "ask-1" :created-at (.minusSeconds now 30)}])})
        verdict ((:check paced) nil {} ctx)]
    (is (= :deny (:verdict verdict))
        (str (pr-str pacing) " refuses the ask past its limit"))
    (g/render-reason paced verdict nil)))

(deftest the-pacing-sentence-names-the-declared-unit
  (testing ":per :day says a day, and the window reopens a day on"
    (is (= "Asks are paced to 1 a day; the window reopens at 2026-08-25T17:59:30Z."
           (paced-refusal {:limit 1 :per :day}))))
  (testing ":per :minute says a minute, and the window reopens a minute on"
    (is (= "Asks are paced to 1 a minute; the window reopens at 2026-08-24T18:00:30Z."
           (paced-refusal {:limit 1 :per :minute}))))
  (testing "the hourly sentence is the one a blank :per also speaks"
    (is (= "Asks are paced to 1 an hour; the window reopens at 2026-08-24T18:59:30Z."
           (paced-refusal {:limit 1 :per :hour})
           (paced-refusal {:limit 1}))))
  (testing "the declared :explain carries the unit, not a {per} hole"
    (let [explain (fn [pacing]
                    (->> (r/normalize-resource
                          (assoc-in minimal [:decision :pacing] pacing))
                         :create-guards
                         (filter #(= :asks-are-paced (:name %)))
                         first
                         :explain))]
      (is (= "Asks are paced to {limit} a day; the window reopens at {retry_at}."
             (explain {:limit 3 :per :day})))
      (is (= "Asks are paced to {limit} a minute; the window reopens at {retry_at}."
             (explain {:limit 3 :per :minute}))))))
