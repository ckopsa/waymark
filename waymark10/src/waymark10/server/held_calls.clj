(ns waymark10.server.held-calls
  "The held call (docs/spec-mcp-servers.md R-14, bead
  waymark-fp62.10.2): a tool call that waits on a person, where the
  ROW IS BOTH THE NOTICE AND THE RECORD.

  THE DECISION. A `powers` entry on an `mcp_server` row says
  `approval`: `none`, `why` or `person` (mcp-servers/approval-of).
  `none` and `why` are the door this engine always had. `person` is
  this kind: the power door does not forward the call at all. It mints
  one `held_call` row and answers the caller at once with
  {held true, held_call <id>, note \"waiting on a person's tap\"}.
  That answer is an ANSWER, not a refusal (R-2): it counts as one
  served answer of its own size on the sitting, and as no refusal.

  THE WALLS ARE A DECISION KIND'S, REUSED BY NAME (R-3). Nobody
  allows their own call. `caller` is stamped at birth, and
  `the-caller-does-not-decide` is guards/not-the-field over it. The
  second wall is a ROLE, `approver`, which is guards/role. Two
  doors stand behind them: `allow` and `refuse {reason}`.

  WHY THE FORWARD IS NOT IN THE ALLOW HANDLER. A handler cannot
  choose its door's destination (`invoke/finish!` writes `(:to
  defn)`), and an allow that reaches a server has two honest endings:
  the answer, and the wire failure. It also must not hold a row FOR
  UPDATE across a call that may take the client's whole timeout. So
  the person's tap lands `allowed`, which says that a person said yes
  and the engine has the call. Then `after-allow!`, at the wire
  boundary beside grants/approval-effects!, forwards once and walks
  `land` (to `done`, with the capped answer on the row) or `fail` (to
  `failed`, with the reason).
  That is one state more than the bead's R-1 list, and it is the one
  place this build deviates; the deviation is on the kind.

  THE FORWARD IS THE POWER DOOR'S OWN. `forward` is written at birth:
  the arguments gate-proxy/invoke-for had already prepared. The
  filter's `allow` globs are added, and the `why` is translated or
  removed for the row's server. So the allow forwards EXACTLY what would have gone
  out at call time, and no grant is re-read at a moment the call was
  not judged in.

  THE ENGINE'S OWN HAND NEVER HOLDS (R-10). `mcp-servers/call!`,
  `rpc-of` and gate-proxy/power-of reach a server without passing
  `invoke-for`, so a source, the `:power` hook and the bench helpers
  are not callers and never mint a row here.

  NOTHING RUNS LATE (R-7). `expires_at` is stamped at birth, 24 hours
  by default, and the kind's `:expires` puts every held row past it on
  the one expiry sweep (waymark10.server.expiry), which walks the
  `expire` door. The sweep also expires a row that a stopped engine
  left `allowed` past its expiry, because a call nobody finished must
  not look like one somebody is about to.

  SEVERAL DOORS ON ONE ROW (ticket 50351c4c). A door hold may carry
  `choices`, each a door of the same row with its own input, and a
  `proposed` index. The allow names one as `choice`, and the forward
  walks that door. The row's state at birth is `raised_in`; once the
  row leaves it, the expiry sweep walks `withdraw` and the call ends
  `withdrawn`."
  (:require [clojure.string :as str]
            [waymark10.time :refer [instant-of]]
            [clojure.walk :as walk]
            [waymark10.declare :refer [defguard defscenario refuse]]
            [waymark10.guards :as g]
            [waymark10.resource :refer [defresource defhandler]]
            [waymark10.schema :as schema]
            [waymark10.server.authority-purposes :as purposes]
            [waymark10.server.consumers :as consumers]
            [waymark10.server.delegation :as delegation]
            [waymark10.server.grants :as grants]
            [waymark10.server.held-calls.nobody :as nobody]
            [waymark10.server.held-calls.peer-caller :as pc]
            [waymark10.server.held-calls.prefill :as prefill]
            [waymark10.server.held-preview :as preview]
            ;; the notice_rule walls, split out for size
            [waymark10.server.held-calls.notice-rule-guards
             :refer [ref-named address-path address-names-a-member
                     at-names-a-datetime fact-names-a-derived-fact
                     hears-no-kind-of-a-peer]]
            [waymark10.server.invoke :as inv]
            [waymark10.server.listen :as listen]
            [waymark10.server.mcp-client :as mcp-client]
            [waymark10.server.mcp-servers :as servers]
            [waymark10.server.members :as members]
            [waymark10.server.patch :as patch]
            [waymark10.server.roles :as roles]
            [waymark10.server.store :as store]
            [waymark10.summary :as summary]
            [waymark10.types :as t]
            [waymark10.wire :as wire])
  (:import (java.nio.charset StandardCharsets)
           (java.time Instant LocalTime ZoneId)))

(set! *warn-on-reflection* true)

;; ── the engine's own hand ───────────────────────────────────────────

(def engine-actor
  "The system actor that mints a held call, lands its answer, records
  its wire failure and expires it. A person's hand writes `allow` and
  `refuse`, and nothing else on this kind."
  (t/principal {:id "waymark10-held-calls" :type :system
                :display "Held calls"}))

(def approver-role
  "The role a person must hold to answer a held call.

  SPELLED HERE, ONCE. The bead names it \"the approver role of the
  engine's approval_request door\"; that door carries the four-eyes
  wall and no role today, so there was no word to borrow and this
  kind writes the word the design asks for. A deployment mints one
  `role` row named `approver` and gives it to the people who may tap.
  A house with no such row has nobody who can answer, which is a
  configuration a person fixes in one create, not a law this kind
  bends."
  "approver")

(def default-ttl-seconds
  "How long a held call waits before the sweep expires it: 24 hours
  (R-7). A call nobody answered in a day is a call whose moment has
  passed, and running it late would surprise everybody."
  86400)

(def answer-cap-bytes
  "The ceiling on the answer a held call keeps, in UTF-8 bytes (R-1).
  The row is a record of what a person allowed, not a mailbox: a
  larger answer is cut here and the bytes that went are counted in
  `answer_dropped`, so a reader adding the two reads what the server
  said."
  16384)

(def ^:private door-items
  "A held bulk call's rows (ticket 2ebdd214): each id with the input it
  was sent, which the allow replays as one bulk call. As many as a bulk
  door takes by default."
  [:maybe [:vector {:max 100}
           [:map
            [:id [:string {:min 1 :max 128}]]
            [:input {:optional true} [:maybe :map]]]]])

(def ^:private sweep-cap
  "How many rows one expiry pass reads. The pass runs on a cadence, so
  an overflow is picked up by the next one."
  500)

(def ^:private shown-value-chars
  "How much of one shown value the person's line carries. A held
  call's summary is one line, and the whole budget for a summary is
  140 characters."
  40)

(defn- warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "waymark10 held-calls: " parts))))

;; ── the text the row carries ────────────────────────────────────────

(defn capped
  "`s`, cut to `limit` UTF-8 bytes → {:text :dropped}. `dropped` is
  how many bytes went.

  The cut is by BYTES and not by characters, because the ceiling is
  about storage. A cut that lands inside a multi-byte character
  leaves that one character unreadable, which is the honest cost of a
  byte ceiling and is why `dropped` says how much is missing."
  [s limit]
  (let [b (.getBytes (str s) StandardCharsets/UTF_8)
        n (alength b)]
    (if (<= n (long limit))
      {:text (str s) :dropped 0}
      {:text (String. b 0 (int limit) StandardCharsets/UTF_8)
       :dropped (- n (long limit))})))

(def why-limit
  "The most characters of a caller's why a row keeps (ticket e9f65194)."
  1000)

(defn kept-why
  "`why` as the row stores it → {:text :cut}. `cut` is true only when
  characters went.

  A why of at most `why-limit` characters is kept whole. A longer one
  is cut at the last word boundary that leaves room for the mark, and
  ends with \"…\", so a person reads whole words and sees that more was
  said. A why with no space in it has no boundary, and is cut at the
  limit."
  [why]
  (let [s (str why)
        room (dec (long why-limit))]
    (if (<= (count s) (long why-limit))
      {:text s :cut false}
      (let [head (subs s 0 room)
            ;; a word that ends exactly where the room does is whole
            whole (if (str/blank? (subs s room (inc room)))
                    head
                    (str/replace head #"\s+\S*$" ""))
            kept (str/trimr (if (str/blank? whole) head whole))]
        {:text (str kept "…") :cut true}))))

(defn- short-value
  "One shown value, as a person reads it on the line."
  [v]
  (let [s (str/trim (str/replace (str v) #"\s+" " "))]
    (if (< shown-value-chars (count s))
      (str (subs s 0 shown-value-chars) "…")
      s)))

(defn shown-text
  "The person's own line about this call (R-8): the input fields the
  entry marked as `shown`, each as `field=value`, joined.

  An entry that marks none leaves the line to the WHY, because the
  row is the notice and a notice that says only which tool would run
  tells a person nothing about what it would do."
  [entry input why]
  (let [fields (servers/shown-fields entry)
        pairs (into []
                    (keep (fn [f]
                            (when-some [v (get input (keyword f))]
                              (str f "=" (short-value v)))))
                    fields)]
    (if (seq pairs)
      (str/join " · " pairs)
      (short-value why))))

;; ── the answer the caller reads at once (R-2) ───────────────────────

(def held-note
  "The sentence the caller reads instead of the tool's answer."
  "waiting on a person's tap")

(defn held-answer
  "The CallToolResult a held call answers with. It is NOT an error
  result: nothing was refused, and a caller that read this as a
  refusal would learn the wrong lesson and stop asking. `nobody` is
  the sentence when nobody can allow it (ticket 0e1fe0d3)."
  ([row-id] (held-answer row-id nil))
  ([row-id nobody]
   (let [body (cond-> {:held true :held_call (str row-id) :note held-note}
                nobody (assoc :nobody_allows nobody))]
     {:content [{:type "text" :text (wire/write-json body)}]
      :structuredContent body
      :isError false})))

;; ── guards ──────────────────────────────────────────────────────────

(g/defguard the-power-door-mints-it
  {:reads [:principal]
   :hide true
   :explain "The power door mints a held call when a powers entry says approval person; no hand at the wire writes one."}
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(g/defguard the-engine-finishes-it
  {:reads [:principal]
   :hide true
   :explain "The engine lands the answer of a call a person allowed, and records the wire failure and the expiry; no hand at the wire does."}
  [_row _inp ctx]
  (if (= :system (:type (:principal ctx)))
    (t/allow)
    (t/deny)))

(def the-caller-does-not-decide
  "The first wall, a decision kind's own: whoever made the call
  cannot be the one who answers it. `caller` is stamped at birth by
  the power door, so there is no earlier transition to be the actor
  of and four-eyes by ACTOR could say nothing here."
  (assoc (g/not-the-field
          :caller
          {:name :the-caller-does-not-decide
           :explain "The caller of this tool call cannot be the one who allows or refuses it; another person decides."})
         :open (str "The wall is about WHO, not about a field of this "
                    "door: there is nothing to send that opens it. Ask "
                    "somebody who holds the approver role to answer.")
         :fixed-at-birth [:caller]))

(defn- the-owner?
  "Is this principal the PERSON a door call was held for? The person
  themselves, or a tool that person is signed in to — and never a
  seat's sitter, whose id is `seat:<the seat>` (seats/sitter-id) and
  who acts for the same person: the author does not approve itself."
  [p owner]
  (and (some? owner)
       (not (members/seat-id (:id p)))
       (or (and (= :human (:type p)) (= owner (str (:id p))))
           (and (= :agent (:type p)) (= owner (str (:acts-for p)))))))

(defn- addressee
  "The member or team a (hold … :by) addressed this held call to, as
  [:member id] or [:team id], or nil."
  [row]
  (let [door (get-in row [:data :door])]
    (if-some [m (some-> (:for_member door) str not-empty)]
      [:member m]
      (when-some [t (some-> (:for_team door) str not-empty)]
        [:team t]))))

(defn- the-addressee?
  "Is this principal the member the held call is addressed to, or on
  its team? Never a seat's sitter."
  [row ctx]
  (let [id (some-> (get-in ctx [:principal :id]) str not-empty)
        [k a] (addressee row)]
    (boolean
     (when (and id a (not (members/seat-id id)))
       (case k
         :member (= id a)
         :team (when-some [in? (:in-team? (g/team-reads ctx))] (in? id a)))))))

(defn- an-approver?
  "`an-approver-decides`'s reading: the addressee of an addressed hold
  ((hold \"…\" :by …)), the person a held seat call was held for, a
  holder of the role a declarative hold named ((hold \"…\" :for :role
  \"x\"), or of any of a set, kept as \"x or y\"), or a holder of the
  approver role for a held tool call."
  [row ctx]
  (let [p (:principal ctx)
        owner (some-> (get-in row [:data :owner]) str not-empty)
        role (some-> (get-in row [:data :door :for_role]) str not-empty)]
    (cond
      (addressee row) (the-addressee? row ctx)
      role (and (not (members/seat-id (:id p)))
                (boolean (some (set (str/split role #" or ")) (map str (:roles p)))))
      (some? (get-in row [:data :door])) (the-owner? p owner)
      :else (contains? (:roles p) approver-role))))

(g/defguard an-approver-decides
  {:reads [:principal]
   :open "The role is a `role` row and a member's own list, and the person a seat call waits on is the row's own owner; no field of this door confers either."
   :explain "A person who holds the approver role answers a held tool call, and a held seat call is answered by the person it was held for. Somebody else's call is waiting, and the tap is theirs to make."}
  [row _inp ctx]
  ;; The second wall, a decision kind's own, grown by one reading
  ;; (server/delegation). A call held at a SEAT OR JUDGMENT DOOR names
  ;; the person its author acts for, and that person alone answers it:
  ;; the delegation is theirs, so the approver role is not enough. A
  ;; held TOOL call is the role's, as it always was.
  (if (an-approver? row ctx)
    (t/allow)
    (t/deny)))

(defn- addressee-words
  "The addressee as the refusal names it: \"Dana Ruiz, this visit's
  therapist,\"."
  [row]
  (let [door (get-in row [:data :door])
        who (or (some-> (:for_name door) str not-empty) (second (addressee row)))
        field (some-> (:for_field door) str not-empty)]
    (str who (when field (str ", this " (str/replace (str (:kind door)) "_" " ") "'s " field ",")))))

(g/defguard the-addressee-decides
  {:reads [:principal :member]
   :open "The addressee is the member or team the hold's :by named on the row when the call was held; no field of this door names another."
   :vars [:who]
   :explain "Only {who} may allow this."}
  [row _inp ctx]
  ;; spec-teams §5: an addressed hold is opened by its addressee alone,
  ;; the caller's own person included among everyone else
  (if (or (nil? (addressee row)) (the-addressee? row ctx))
    (t/allow)
    (t/deny {:vars {:who (addressee-words row)}})))

(defn- outside-caller?
  "Is this principal an outside party — a member row of actor_type
  \"outside\" (docs/spec-teams.md §7)? Read through the ctx's :read
  hook; false where the ctx cannot look."
  [ctx]
  (let [id (some-> (get-in ctx [:principal :id]) str not-empty)
        read' (:read ctx)]
    (boolean
     (when (and id read')
       (= "outside" (some-> (read' :member id) (get-in [:data :actor_type]) str))))))

(g/defguard an-outside-party-answers-what-names-it
  {:reads [:principal :member]
   :open "An outside party answers a hold addressed to it by :by and nothing else; no field of this door addresses it."
   :explain "An outside party allows only what is addressed to it, and this call is not."}
  [row _inp ctx]
  ;; spec-teams §7: whatever role an outside party holds, it allows
  ;; only a hold its :by names
  (if (and (nil? (addressee row)) (outside-caller? ctx))
    (t/deny)
    (t/allow)))

(defn- the-persons-delegate?
  "Is this principal the sitter of a DELEGATING seat whose person is
  the one this held call waits on? A seat call names that person as
  its `owner`; a tool call names the member as its `waits_on`, read
  the way the birth stamp read it (grants/waits-on)."
  [row ctx]
  (let [p (:principal ctx)
        person (delegation/owner-of ctx)]
    (boolean
     (and (members/seat-id (:id p))
          person
          (delegation/author-seat ctx)
          (if (some? (get-in row [:data :door]))
            (= person (some-> (get-in row [:data :owner]) str not-empty))
            (when-some [w (some-> (get-in row [:data :waits_on]) str not-empty)]
              (= w (grants/waits-on ctx person))))))))

(g/defguard an-approver-or-the-persons-delegate-refuses
  {:reads [:principal :now :grant :seat :member]
   :open "The role is a `role` row and a member's own list, the person a call waits on is the row's own, and a delegate is a seat whose person wrote it a ceiling; no field of this door confers any of them."
   :explain "A person who holds the approver role refuses a held tool call, and a held seat call is refused by the person it was held for. That person's delegate seat may refuse either kind when it waits on its own person. Somebody else's call is waiting, and the no is theirs to say."}
  [row _inp ctx]
  ;; Refuse only: a no takes nothing out of the person's hands, so the
  ;; seat that keeps their house may say it. Allow stays the person's.
  (if (or (an-approver? row ctx)
          (the-persons-delegate? row ctx))
    (t/allow)
    (t/deny)))

(def ^:private decider-walls
  "The two walls, apart rather than folded. The order is the refusal
  order: `not you` is the sentence the caller most needs, and the
  role is the sentence everybody else needs."
  [the-caller-does-not-decide the-addressee-decides
   an-outside-party-answers-what-names-it an-approver-decides])

(def ^:private refuser-walls
  "The refuse door's walls: the first wall as it is, and the second
  widened to the person's delegate seat."
  [the-caller-does-not-decide an-approver-or-the-persons-delegate-refuses])

(g/defguard a-choice-is-named
  {:judges [:choice]
   :vars [:count]
   :explain "This call offers {count} doors; the allow names the one to walk as `choice`, an index from 0."
   :open "No other door changes this: allow again with `choice`, the index of one of the call's choices."}
  [row inp _ctx]
  ;; several doors on one row (ticket 50351c4c): a call of one door
  ;; needs no choice, and a call of several needs one in range
  (let [n (count (get-in row [:data :choices]))
        c (:choice inp)]
    (if (or (<= n 1) (and (int? c) (< -1 c n)))
      (t/allow)
      (t/deny {:vars {:count n}}))))

(def ^:private bench-merge-tool
  ;; gate-proxy/bench-tool :merge, spelled here: gate-proxy reads this
  ;; namespace
  "bench__merge")

(g/defguard a-manager-allows-a-merge
  {:reads [:principal :member :domain]
   :vars [:role]
   :explain "Allowing a merge is a manager's: it wants a person who holds the `{role}` role, or the factory domain's owner."
   :open "A manager gives the role on the member's `set_factory_role` door; the factory domain's owner is set by restating that domain."}
  [row _inp ctx]
  ;; The third wall, on allow alone (ticket d121729e). A person merges
  ;; by allowing the held call factory10's bench raises for its merge
  ;; tool, so that one allow is a manager's (roles/manager?). Every
  ;; other held call, and every refusal, is judged as it was.
  (if (or (not= bench-merge-tool (str (get-in row [:data :tool])))
          (roles/manager? ctx))
    (t/allow)
    (t/deny {:vars {:role roles/manager}})))

;; ── handlers ────────────────────────────────────────────────────────

(def app-key-prefix
  "The `Idempotency-Key` prefix of a person's tap in Claude. It is
  mcp's `app-origin-prefix`, spelled again so this kind does not
  require the MCP door; mcp_apps_count_test holds the two equal."
  "mcp-app")

(def mcp-key-prefix
  "The `Idempotency-Key` prefix of an invoke from the MCP door: mcp's
  `origin-prefix`, spelled again for the same reason."
  "mcp")

(defn answered-via
  "Which door a verdict came through, read off the key the transition
  carries: \"mcp-app\" for a person's tap in Claude, \"mcp\" for a key
  of `mcp/origin-key`'s three segments, and \"other\" for every other
  key and for none."
  [k]
  (let [segs (when (string? k) (str/split k #"/"))]
    (cond
      (and segs (str/starts-with? k (str app-key-prefix "/"))) "mcp-app"
      (and (= 3 (count segs)) (= mcp-key-prefix (first segs))
           (not-empty (nth segs 1)) (not-empty (nth segs 2))) "mcp"
      :else "other")))

(defn- stamp-decider [row ctx]
  (update row :data assoc
          :decided_by (get-in ctx [:principal :id])
          :decided_at (:now ctx)
          :answered_via (answered-via (:idempotency-key ctx))))

(defhandler record-allow [row inp ctx]
  ;; the door a person named on a call that offers several (ticket
  ;; 50351c4c); a call of one door keeps none
  (cond-> (stamp-decider row ctx)
    (seq (get-in row [:data :choices]))
    (assoc-in [:data :chosen] (long (or (:choice inp) 0)))))

(defhandler record-withdrawal [row _inp _ctx]
  ;; the caller reads why on its own row (ticket 50351c4c)
  (assoc-in row [:data :reason]
            (str "The row left " (get-in row [:data :raised_in])
                 " before a person answered, so no door was walked.")))

(defhandler record-refusal [row inp ctx]
  (assoc-in (stamp-decider row ctx) [:data :reason] (:reason inp)))

(defhandler record-swipe-refusal [row _inp ctx]
  ;; the deck's left swipe collects no words (ticket f442815b), so the
  ;; caller reads the engine's sentence in their place
  (assoc-in (stamp-decider row ctx) [:data :reason]
            "Refused from the deck, without a sentence. Ask again only if the person asks you to."))

(defhandler record-answer [row inp _ctx]
  (update row :data assoc
          :answer (:answer inp)
          :answer_dropped (long (or (:dropped inp) 0))))

(defhandler record-failure [row inp _ctx]
  (assoc-in row [:data :reason] (:reason inp)))

(defhandler record-expiry [row inp _ctx]
  ;; the engine's sentence on a waiting merge whose moved head did not
  ;; carry the yes (ticket abd12627); the sweep's expiry writes none
  (cond-> row
    (:reason inp) (assoc-in [:data :reason] (:reason inp))))

(defn- field-of [m k]
  (some-> (or (get m k) (get m (name k))) str not-empty))

(defn- read-row
  "The row of `kind` and `id` through ctx, or nil. An id that is not a
  row id is not read: a malformed one must not abort the create's
  transaction."
  [ctx kind id]
  (when (some-> id parse-uuid)
    ((:read ctx) kind id)))

(defn- seat-domain
  "The name of the domain a sitter's seat STORES, read through ctx, or
  nil: a seat that names no domain is the house's here, not
  seats/default-domain's derived one."
  [ctx who]
  (when-some [sid (members/seat-id who)]
    (when-some [did (field-of (:data (read-row ctx :seat sid)) :domain)]
      (field-of (:data (read-row ctx :domain did)) :name))))

(defn held-domain
  "The domain a held call is the work of (ticket afcce783), read at
  birth and never from the body: the stored domain of the row its door
  moves, else the domain of the calling seat (the caller, or the door's
  author), else nil, the house."
  [row ctx]
  (when (:read ctx)
    (let [d (:data row)
          door (:door d)
          kind (field-of door :kind)
          id (field-of door :id)]
      (or (when (and kind id)
            (field-of (:data (read-row ctx (keyword kind) id)) :domain))
          (seat-domain ctx (:caller d))
          (seat-domain ctx (field-of door :author))))))

(defn- head-key
  "The key a stored call map spells `head_sha` with."
  [m]
  (if (and (map? m) (contains? m "head_sha")) "head_sha" :head_sha))

(defhandler record-carry [row inp _ctx]
  ;; a waiting merge's yes pinned to the head the house brought up to
  ;; date from base (ticket e99ac1f5): the call a person saw, and the
  ;; one the rig receives
  (let [pin #(assoc % (head-key %) (:head_sha inp))]
    (-> row
        (update-in [:data :input] pin)
        (update-in [:data :forward] pin))))

(defn- short-sha [s]
  (let [s (str s)] (subs s 0 (min 7 (count s)))))

(defn- carry-says
  "The carry's line in the held call's history."
  [_row inp]
  (str "carried the yes from " (short-sha (:from_head inp))
       " to " (short-sha (:head_sha inp))))

(defn- born
  "The birth stamps: the leash the caller never chose, and the person
  the call waits on. `expires_at` is written AT CREATE, so the person
  who reads the row reads the moment it will actually stop waiting.
  `waits_on` is the member the `owner` names, or the one the `caller`
  is or acts for (grants/waits-on), so a notice_rule can address it.
  It is read from the member rows, never from the body. `domain` is
  `held-domain`'s, so an org reads its held calls by that field. `row`
  is the door's own row, so that row reads the calls that wait on it."
  [row ctx]
  (let [who (or (some-> (get-in row [:data :owner]) str not-empty)
                (get-in row [:data :caller]))
        m (grants/waits-on ctx who)
        dom (held-domain row ctx)
        door (get-in row [:data :door])
        at (when-some [id (some-> (:id door) str not-empty)]
             (some-> (:kind door) name not-empty (str ":" id)))
        ;; the state the row stood in when it was offered several doors
        ;; (ticket 50351c4c): the sweep withdraws the call once it leaves it
        raised (when (and at (:read ctx) (seq (get-in row [:data :choices])))
                 (some-> (read-row ctx (keyword (str (:kind door))) (str (:id door)))
                         :state name))
        ;; an engine offer's choices stand on rows of their own (ticket
        ;; d98f3f38): each keeps its row's state at birth, so the sweep
        ;; withdraws the call when ANY of them leaves it (ticket 70205cae)
        stamped (when (:read ctx)
                  (some->> (get-in row [:data :choices]) seq
                           (mapv (fn [c]
                                   (let [k (field-of c :kind)
                                         id (field-of c :id)
                                         s (when (and k id)
                                             (some-> (read-row ctx (keyword k) id)
                                                     :state name))]
                                     (if s (assoc c :raised_in s) c))))))]
    (-> row
        (update :data #(if at (assoc % :row at) (dissoc % :row)))
        (update :data #(if raised (assoc % :raised_in raised) (dissoc % :raised_in)))
        (cond-> stamped (assoc-in [:data :choices] stamped))
        (update-in [:data :expires_at]
                   #(or % (.plusSeconds ^Instant (:now ctx)
                                        (long default-ttl-seconds))))
        (update :data #(if m (assoc % :waits_on m) (dissoc % :waits_on)))
        (update :data #(if dom (assoc % :domain dom) (dissoc % :domain))))))

(defn- picks-of
  "The doors a held call offers (ticket 50351c4c), each with its input
  and its label cut to 140, or nil for a call of one door."
  [choices]
  (not-empty
   (mapv (fn [{:keys [door input label]}]
           (cond-> {:door (name door)}
             (some? input) (assoc :input input)
             (some-> label str not-empty)
             (assoc :label (:text (capped (str label) 140)))))
         choices)))

(defn- proposed-of
  "The index the caller recommends, when it names one of `picks`."
  [picks proposed]
  (when (and picks (int? proposed) (< -1 proposed (count picks)))
    (long proposed)))

;; ── the propose door (ticket 03e8ea09) ──────────────────────────────
;;
;; An agent bundles several doors of one row into ONE held call for
;; its person. Each choice is rehearsed as the caller, and must refuse
;; with a hold guard: `propose` only bundles holds that one write each
;; would already have raised, so it asks for nothing the agent could not
;; already have asked for.

(defn- choice-problem
  "Why one choice is not a hold, or nil: it is rehearsed as the caller,
  and only a hold guard's refusal with a person to wait on passes."
  [ctx kind id door input]
  (try
    ((:rehearse ctx) kind id (keyword door) (or input {}))
    "is a door this caller may walk alone; walk it rather than propose it."
    (catch clojure.lang.ExceptionInfo e
      (let [d (ex-data e)]
        (when-not (and (= :guard-refused (:waymark10/problem d))
                       (delegation/hold-guard? (:guard d))
                       (nil? (some-> (get-in d [:evidence :refused]) str not-empty)))
          (str "is refused: " (or (some-> (:detail d) str not-empty)
                                  (ex-message e))))))))

(defn- proposal-problem
  "What keeps a proposal from being a held call, or nil: nobody to wait
  on, a row the caller may not read, or a choice that is not a hold."
  [inp ctx]
  (let [kind (keyword (str (:kind inp)))
        id (str (:id inp))
        vis (:grant ctx)
        known? (if-some [rdef-of (:rdef-of ctx)] (some? (rdef-of (name kind))) true)]
    (cond
      (nil? (delegation/hold-owner ctx)) delegation/no-person

      (or (not known?)
          (and (:read ctx) (nil? (read-row ctx kind id)))
          (and vis (not ((:row? vis) kind id))))
      (str "The row " (name kind) " " id " is not one this caller may read.")

      (:rehearse ctx)
      (some (fn [[i {:keys [door input]}]]
              (when-some [why (choice-problem ctx kind id door input)]
                (str "Choice " i " (" (name door) ") " why)))
            (map-indexed vector (:choices inp))))))

(g/defguard a-proposal-bundles-holds
  {:reads [:principal :now :grant :storage]
   :vars [:problem]
   :explain "A proposal bundles doors its person decides, on one row its caller reads: {problem}"
   :open "Propose only doors a write would hold for your person, on a row you read; walk a door you may walk alone, and fix a choice the door itself refuses."}
  [_row inp ctx]
  (if-some [problem (proposal-problem inp ctx)]
    (t/deny {:vars {:problem problem}})
    (t/allow)))

(defn- proposal-born
  "The propose door's birth: the caller's proposal becomes the held call
  `hold-door!` would mint for its choices, waiting on the person the
  caller acts for, and then `born`'s stamps."
  [row ctx]
  (let [{:keys [kind id choices proposed why]} (:data row)
        kind (name kind)
        id (str id)
        picks (picks-of choices)
        proposed (proposed-of picks proposed)
        action (:door (get picks (or proposed 0)))
        owner (delegation/hold-owner ctx)
        author (some-> (delegation/author-seat ctx) :id str)
        kept (kept-why why)]
    (born
     (assoc row :data
            (cond-> {:tool (str kind "." action)
                     :why (:text kept)
                     :caller (str (:id (:principal ctx)))
                     :forward {}
                     :shown (:text (capped (str "one of " (count picks) " doors on " kind " " id) 140))
                     :door (cond-> {:kind kind :action action :id id}
                             author (assoc :author author))
                     :choices picks}
              (:cut kept) (assoc :why_cut true)
              proposed (assoc :proposed proposed)
              owner (assoc :owner (str owner))))
     ctx)))

(defn- moved-on?
  "True when a held call that offers several doors (ticket 50351c4c)
  stands on a row that has left `raised_in`, or is gone. An engine
  offer's choice that stamped its own row's `raised_in` (ticket
  70205cae) is read the same way, and any one that left it moves the
  call on. A call that stamped no `raised_in` never moves on: one
  door's hold is as it was."
  [eng row]
  (let [{:keys [kind id]} (get-in row [:data :door])
        stands (cons {:kind kind :id id :raised_in (get-in row [:data :raised_in])}
                     (get-in row [:data :choices]))
        left? (fn [{:keys [kind id raised_in]}]
                (let [was (some-> raised_in str not-empty)
                      id (some-> id str not-empty)
                      kind (some-> kind name not-empty)]
                  (when (and was id kind)
                    (try
                      (let [st (:storage eng)
                            raw (store/with-tx st
                                  (fn [tx] (store/load-row st tx (keyword kind) id {})))]
                        (or (nil? raw) (not= was (some-> (:state raw) name))))
                      (catch Exception e
                        (warn! "held call " (:id row) " could not read its row ("
                               (ex-message e) ")")
                        false)))))]
    (boolean (some left? stands))))

;; ── scenarios ───────────────────────────────────────────────────────
;;
;; The allow-refused scenario is CHECK-TIER: its wall declares :reads
;; [:principal] and needs no :given row, so `check` judges it with no
;; database at all. The two allow scenarios also meet
;; `a-manager-allows-a-merge`, which reads :member and :domain, and the
;; two refuse scenarios meet `an-approver-or-the-persons-delegate-refuses`,
;; which reads the grant, the seat and the member, so all four are
;; judged in the conformance tier.

(def ^:private a-held-send
  {:tool "emila__send"
   :caller "mail-clerk"
   :why "The household asked for the reply to go out today."
   :input {:to "otto@example.test" :text "On my way."}
   :forward {:to "otto@example.test" :text "On my way."}
   :shown "to=otto@example.test · text=On my way."})

(defscenario the-caller-does-not-allow-its-own-call
  "The agent that made the call cannot be the person who allows it.
   It is the wall the decision kinds wrote first, one kind over."
  {:kind    :held_call
   :attempt :allow
   :row     {:state :held :data a-held-send}
   :as      {:id "mail-clerk" :type :agent :roles #{"approver"}}
   :expect  {:refused :the-caller-does-not-decide
             :because "cannot be the one who allows"}})

(defscenario an-approver-allows-the-call
  "A person who holds the role, and did not make the call, taps
   allow; the engine then forwards it once."
  {:kind    :held_call
   :attempt :allow
   :row     {:state :held :data a-held-send}
   :as      {:id "colton" :type :human :roles #{"approver"}}
   :expect  {:allowed true}})

(defscenario a-person-without-the-role-does-not-decide
  "Not the caller, which gets past the first wall, and no approver
   role, which does not get past the second."
  {:kind    :held_call
   :attempt :refuse
   :row     {:state :held :data a-held-send}
   :input   {:reason "not this one"}
   :as      {:id "iris" :type :human}
   :expect  {:refused :an-approver-or-the-persons-delegate-refuses
             :because "approver role"}})

(defscenario an-agent-for-nobody-proposes-nothing
  "The propose door (ticket 03e8ea09) holds a call for the caller's
   person, so an agent nobody stands behind is refused."
  {:kind    :held_call
   :attempt :propose
   :input   {:kind "change" :id "00000000-0000-0000-0000-000000000001"
             :choices [{:door "unstick"} {:door "close_without_pr"}]
             :why "The change is stuck; pick how it ends."}
   :as      {:id "agent-nobody" :type :agent}
   :expect  {:refused :a-proposal-bundles-holds
             :because "No person stands behind"}})

(defscenario an-approver-refuses-with-a-reason
  "A no is a record too, and it carries the sentence the caller
   reads on the row."
  {:kind    :held_call
   :attempt :refuse
   :row     {:state :held :data a-held-send}
   :input   {:reason "Otto already knows."}
   :as      {:id "colton" :type :human :roles #{"approver"}}
   :expect  {:allowed true}})

;; ── the kind ────────────────────────────────────────────────────────

(def ^:private reason-input
  [:map
   [:reason {:x-display
             {:label "Why not"
              :help "One sentence the caller reads on the row. A refusal with no words is a wall the caller cannot learn from."}}
    [:string {:min 1 :max 240}]]])

(def ^:private choice-field
  "One door a held call offers on its row (ticket 50351c4c)."
  [:map
   [:door {:x-display {:raw true :label "Door"}} [:string {:min 1 :max 64}]]
   [:input {:optional true :x-display {:hidden true}}
    [:maybe [:map-of :keyword :any]]]
   [:label {:optional true :x-display {:label "Label"}}
    [:maybe [:string {:min 1 :max 140}]]]])

(def ^:private kept-choice-field
  "One choice as a held call keeps it: `choice-field`, and for the
  engine's own offer (ticket d98f3f38) the row it is a door of and that
  row's summary line. `propose` still takes `choice-field` alone."
  (into choice-field
        [[:kind {:optional true :x-display {:raw true :label "Kind"}}
          [:maybe [:string {:min 1 :max 64}]]]
         [:id {:optional true :x-ref {:kind-from :kind}
               :x-display {:raw true :label "Row"}}
          [:maybe [:string {:min 1 :max 128}]]]
         [:summary {:optional true :x-display {:label "The row"}}
          [:maybe [:string {:max 200}]]]
         [:raised_in {:optional true
                      :x-display {:raw true :label "Raised in"
                                  :help "The state this choice's row stood in when the call was raised. The engine stamps it at birth, and withdraws the call when the row leaves it."}}
          [:maybe [:string {:min 1 :max 64}]]]]))

(def ^:private choices-field
  "The doors one held call offers on its row (ticket 50351c4c), at most
  eight."
  [:maybe [:vector {:max 8} kept-choice-field]])

(def ^:private propose-input
  "The propose door's input (ticket 03e8ea09): one row, two to eight of
  its doors, the one recommended, and the caller's why."
  [:map
   [:kind {:x-display {:raw true :label "Kind"
                       :help "The kind of the row whose doors the person chooses among."}}
    [:string {:min 1 :max 64}]]
   [:id {:x-display {:raw true :label "Row"
                     :help "The id of that one row."}}
    [:string {:min 1 :max 128}]]
   [:choices {:x-display {:label "The choices"
                          :help "Two to eight doors of this row, each with its input and a label. Each must be a door your person decides, one a write of yours would hold."}}
    [:vector {:min 2 :max 8} choice-field]]
   [:proposed {:optional true
               :x-display {:label "Proposed"
                           :help "The index of the choice you recommend, from 0."}}
    [:maybe [:int {:min 0 :max 7}]]]
   [:why {:x-display {:widget "prose" :label "Why"
                      :help "One sentence your person reads beside the choices."}}
    [:string {:min 1 :max 480}]]])

(defresource held-call
  {:kind :held_call
   :plural "held_calls"
   :purpose purposes/held-call
   :nav :system
   ;; NOTHING RUNS LATE (R-7): the one expiry sweep walks `expire`
   ;; past `expires_at`. An `allowed_waiting` row is not swept: the
   ;; pass that asked for it expires it (`expire!`)
   ;; A CALL WHOSE ROW MOVED ON (ticket 50351c4c): the same sweep walks
   ;; `withdraw` over a held call whose row left `raised_in`
   :expires {:field :expires_at :door :expire :in #{:held :allowed}
             :withdraw {:door :withdraw :in #{:held} :moved? moved-on?}}
   ;; A PERSON SAID YES AND THE ENGINE HAS THE CALL is a state of its
   ;; own (`allowed`), and the deviation is recorded below.
   ;; A YES THE SERVER ONLY ANSWERED `waiting` (ticket 4180a699) is
   ;; `allowed_waiting`: the merge reached the rig and merged nothing
   ;; yet, so the person's yes and the forward stay for the next one.
   :states [:held :allowed :allowed_waiting :done :refused :failed :expired
            :withdrawn]
   :initial :held
   :terminal #{:done :refused :failed :expired :withdrawn}
   ;; THE PERSON IT WAITS ON (spec-first-run R-3.2): a held call names
   ;; the member `born` stamps as `waits_on`, so the front page's
   ;; `holder=me` reads it with no second query. A call addressed to a
   ;; member or team names that addressee instead, and a role hold the
   ;; role's holders (waiting-on/block)
   :holder-field {:held :waits_on}
   ;; THE CALLER WAITS ON THIS ROW (ticket d9edac4e). `done` carries the
   ;; answer the caller asked for. The other three endings hand the call
   ;; back: it does not happen, the caller reads why on its own row, and
   ;; asking again is a new call. Nothing else waits on it.
   :waits [{:on :held_call :awaits :held_call
            :waiter "the caller, and the row a held door would have moved"
            :outcomes {:done :release :refused :return
                       :failed :return :expired :return
                       :withdrawn :return}}]
   ;; nobody's seat leaves a held call: a person allows or refuses it,
   ;; and the engine lands, fails or expires it
   :left-by [{:in #{:held} :by :person :via :allow :to :allowed}
             {:in #{:held} :by :person :via :refuse :to :refused}
             {:in #{:held} :by :person :via :refuse_swipe :to :refused}
             {:in #{:allowed} :by :engine :via :wait :to :allowed_waiting}
             {:in #{:allowed :allowed_waiting} :by :engine :via :land :to :done}
             {:in #{:allowed :allowed_waiting} :by :engine :via :fail :to :failed}
             {:in #{:held :allowed :allowed_waiting} :by :engine :via :expire
              :to :expired}
             {:in #{:held} :by :engine :via :withdraw :to :withdrawn}]
   :summary "{data.tool} · {data.caller} · {data.shown} · {state}"
   :label-template "{data.tool}"
   ;; THE CALLER READS ITS OWN ROW WITH NO GRANT (R-6). An agent that
   ;; was told its call is waiting must be able to read the answer,
   ;; and an ask you cannot read the answer to is not an ask. It
   ;; opens no DOOR: the two verdicts are a person's, and the caller
   ;; meets the wall's honest 409 rather than a mute 404 when it
   ;; tries.
   :own-surface {:by :caller :actions #{}}
   ;; THE CALL A PERSON DECIDES ABOUT, read at render (ticket
   ;; cec5bb7a): a power hold keeps it in `input`, a door hold only in
   ;; `forward` (2fb8d70a stores the body once), so the view shows
   ;; this one field and both stored ones stay hidden
   :computed {:call {:schema :any
                     :x-display {:label "The call"
                                 :help "The call's arguments: what a person is deciding about, and what the allow replays."}
                     :fn (fn [row _]
                           (or (get-in row [:data :input])
                               (when-some [cs (not-empty (get-in row [:data :choices]))]
                                 (cond-> {:choices cs}
                                   (some? (get-in row [:data :proposed]))
                                   (assoc :proposed (get-in row [:data :proposed]))))
                               (get-in row [:data :forward])))}}
   :schema
   [:map
    [:server {:optional true
              :kind :mcp_server
              :x-display {:label "The server"
                          :help "The mcp_server row whose client would make this call."}}
     [:maybe :waymark/ref]]
    [:tool {:x-display {:raw true
                        :label "The tool"
                        :help "The prefixed tool name the caller asked for, as the power door resolved it."}}
     [:string {:min 1 :max 120}]]
    [:input {:optional true
             :x-display {:hidden true
                         :label "The call"
                         :help "The call's arguments, as the caller gave them. This is what a person is deciding about."}}
     [:maybe [:map-of :keyword :any]]]
    ;; WHAT THE SERVER WOULD RECEIVE, which is not always what the
    ;; caller typed: the power door adds the filter's `allow` globs
    ;; and translates or removes the `why` for this row's server. It
    ;; is written at birth so the allow forwards exactly what the
    ;; call-time judgment prepared, and it is hidden because nobody
    ;; edits it.
    [:forward {:optional true
               :x-display {:hidden true :label "What the server receives"}}
     [:maybe [:map-of :keyword :any]]]
    [:why {:x-display
           {:label "Why"
            :help "The caller's one sentence of reason. An approval that held a call and had nothing to show would be a notice with no words on it."}}
     [:string {:min 1 :max 1000}]]
    ;; the engine's stamp beside the why (ticket e9f65194), written
    ;; ONLY when a cut happened: absent reads as not cut, so a whole
    ;; why costs the row nothing, and a row written before it keeps
    ;; its why as it was stored
    [:why_cut {:optional true
               :x-display {:label "Why was cut"
                           :help "True when the caller's why was longer than the row keeps, and the stored one ends with … at a word boundary."}}
     [:maybe :boolean]]
    ;; the law's hold sentence, kept beside a caller's own why so the
    ;; held band shows both (ticket 0ee7ab2d); absent when `why` is it
    [:rule {:optional true
            :x-display {:label "The rule"
                        :help "The law's hold sentence, when the caller gave its own why."}}
     [:maybe [:string {:max 1000}]]]
    ;; written at birth only when nobody holds the role the allow reads
    ;; (ticket 0e1fe0d3), so the owner reads why there is no Allow
    [:nobody_allows {:optional true
                     :x-display {:label "Nobody can allow this"
                                 :help "The role allowing needs, that nobody holds it, and the doors that fix it."}}
     [:maybe [:string {:max 1000}]]]
    [:caller {:x-ref {:principal true}
              :x-display {:raw true
                          :label "Who called"
                          :help "The principal whose call this is, stamped by the power door. It is the field the first wall reads."}}
     [:string {:min 1 :max 128}]]
    pc/field
    pc/principal-field
    [:sitting {:optional true
               :kind :sitting
               :x-display {:raw true
                           :label "The sitting"
                           :help "The open sitting the call was made in, when the session sits in a seat. A person's own hand carries none."}}
     [:maybe :waymark/ref]]
    [:shown {:optional true
             :x-display {:label "What it would do"
                         :help "The fields the powers entry marks as shown, on one line. It is the person's whole reading of the call."}}
     [:maybe [:string {:max 140}]]]
    ;; the tool's preview hook, read at the mint (ticket f442815b)
    [:preview {:optional true
               :x-display {:label "Preview"
                           :help "What the tool's preview hook says the call will do, and its risk. No hook, or one that failed, reads medium with a warning."}}
     preview/field]
    ;; WHAT A HELD EDIT WOULD CHANGE (ticket 5120da15): each field the
    ;; call names, as the row held it at the hold and as the call would
    ;; leave it, a list as its added and removed entries, so the person
    ;; reads the change and not the whole row
    [:changes {:optional true
               :x-display {:label "What changes"
                           :help "Each field the call would change: a list's added and removed entries, any other field before and after, as the row stood when the call was held."}}
     [:maybe [:map-of :keyword :any]]]
    ;; SEVERAL DOORS ON ONE ROW (ticket 50351c4c): the doors a person
    ;; chooses among, the one the caller recommends, the row's state at
    ;; birth, and the one the allow named
    [:choices {:optional true
               :x-display {:label "The choices"
                           :help "The doors of this row a person chooses among, each with its input and label. The allow names one by its index, from 0."}}
     choices-field]
    [:proposed {:optional true
                :x-display {:label "Proposed"
                            :help "The index of the choice the caller recommends, from 0."}}
     [:maybe [:int {:min 0 :max 7}]]]
    [:raised_in {:optional true
                 :x-display {:raw true
                             :label "Raised in"
                             :help "The state the row stood in when the call was raised. The engine stamps it at birth, and withdraws the call when the row leaves it."}}
     [:maybe [:string {:min 1 :max 64}]]]
    [:chosen {:optional true
              :x-display {:label "Chosen"
                          :help "The index of the choice the person's allow named, from 0."}}
     [:maybe [:int {:min 0 :max 7}]]]
    ;; A SEAT OR JUDGMENT DOOR THAT WAITS ON A PERSON
    ;; (server/delegation). When this is present the call is not a
    ;; tool call: it is a write a delegating seat's sitter asked for,
    ;; and the allow replays it at this door, as that sitter, with
    ;; `forward` as its body. `author` is the seat it was written for.
    ;; `for_role` is the role a (hold "…" :for :role "x") waits on: a
    ;; member holding it answers, in place of the owner. `for_member`
    ;; or `for_team` is the addressee a (hold "…" :by …) named, with its
    ;; `for_name` and the row's `for_field` that named it. `items` are
    ;; a bulk call's held rows (ticket 2ebdd214), in place of `id`.
    [:door {:optional true
            :x-display {:label "The door"
                        :help "The kind, the action and the row a held seat call would write, and the seat that asked."}}
     [:maybe [:map
              [:kind {:x-display {:raw true :label "Kind"}} [:string {:min 1 :max 64}]]
              [:items {:optional true :x-display {:label "Rows"}} door-items]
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
               [:maybe [:map-of :keyword :string]]]]]]
    [:owner {:optional true
             :x-ref {:principal true}
             :x-display {:raw true
                         :label "Waits on"
                         :help "The person a held seat call waits on: the one its author acts for. Only they answer it."}}
     [:maybe [:string {:min 1 :max 128}]]]
    ;; the MEMBER the call waits on (docs/spec-addressed-notice.md),
    ;; beside `owner`'s principal string: `born` stamps it, so a
    ;; notice_rule can address {field waits_on}
    [:waits_on {:optional true :kind :member
                :x-display {:label "Tells"
                            :help "The member this call waits on: the person the calling seat or delegate acts for, or the caller themselves. The engine stamps it at birth, and a notice rule tells them."}}
     [:maybe :waymark/ref]]
    ;; THE ORG WHOSE WORK THIS IS (ticket afcce783): `born` stamps it,
    ;; and no input names it. Engine-written but unfenced: the
    ;; `:engine-written` mark (9e0a105b) has not landed. Not a
    ;; `:maybe`, so it promotes the column the filter walks; a row
    ;; held before it, or in the house, stores none.
    [:domain {:optional true
              :not-a-ref "The name of a domain: a word, not a row id."
              :x-display {:raw true
                          :label "Domain"
                          :help "The name of the domain this call is the work of: the domain of the row its door moves, else of the seat that called. The engine stamps it at birth; a call of the house names none."}}
     [:string {:min 1 :max 64}]]
    ;; THE ROW A HELD DOOR WOULD MOVE (ticket f6808194), as
    ;; "<kind>:<id>": `born` stamps it from `door`, so a live row reads
    ;; its pending calls by one indexed filter. Not a `:maybe`, so it
    ;; promotes the column the filter walks; a tool call, and a call
    ;; held before it, stores none.
    [:row {:optional true
           :not-a-ref "A row's address, <kind>:<id>: not a row id."
           :x-display {:raw true
                       :label "The row"
                       :help "The row a held door would move, as <kind>:<id>. The engine stamps it at birth; a tool call names none."}}
     [:string {:min 1 :max 200}]]
    [:expires_at {:optional true
                  :x-display {:label "Waits until"
                              :help "When the sweep expires this call. Stamped at birth, 24 hours out, so the person reads the moment it will actually stop waiting."}}
     [:maybe :waymark/instant]]
    [:answer {:optional true
              :x-display {:widget "prose"
                          :label "What the server answered"
                          :help "The tool's answer after the allow, cut to 16 KB. The caller reads it here."}}
     [:maybe [:string {:max 16384}]]]
    [:answer_dropped {:optional true
                      :x-display {:label "Answer bytes dropped"
                                  :help "How many bytes of the answer the ceiling cut. Add it to the answer to see what the server said."}}
     [:maybe [:int {:min 0}]]]
    [:reason {:optional true
              :x-display {:label "Why not"
                          :help "The person's sentence on a refusal, or the engine's on a wire failure."}}
     [:maybe [:string {:max 240}]]]
    [:decided_by {:optional true
                  :x-ref {:principal true}
                  :x-display {:raw true :label "Who decided"}}
     [:maybe [:string {:max 128}]]]
    [:decided_at {:optional true :x-display {:label "When"}}
     [:maybe :waymark/instant]]
    ;; WHICH DOOR THE VERDICT CAME THROUGH (docs/spec-mcp-apps.md, The
    ;; count): the engine stamps it on `allow` and `refuse` from the
    ;; transition's key, and no input names it. It is not a `:maybe`,
    ;; so it promotes a column the filter below can walk; a row
    ;; answered before this field carries none and reads null.
    [:answered_via {:optional true
                    :x-display {:raw true
                                :label "Answered through"
                                :help "The door the verdict came through: mcp-app is a person's tap in Claude, mcp is the connector's own invoke, and other is every other door. The engine stamps it with the verdict."}}
     [:enum "mcp-app" "mcp" "other"]]]
   ;; THE CREATE MODEL IS THE BIRTH AND NOTHING ELSE. What a verdict
   ;; and the engine's own endings write is not the power door's to
   ;; supply, so the model omits the five of them. It is the posture
   ;; the decision sugar takes one kind over, spelled by hand because
   ;; this kind's machine is not a decision's.
   :create-schema
   [:map
    [:server {:optional true :kind :mcp_server
              :x-display {:label "The server"
                          :help "The mcp_server row whose client would make this call."}}
     [:maybe :waymark/ref]]
    [:tool {:x-display {:raw true :label "The tool"
                        :help "The prefixed tool name the caller asked for, as the power door resolved it."}}
     [:string {:min 1 :max 120}]]
    [:input {:optional true
             :x-display {:label "The call"
                         :help "The call's arguments, as the caller gave them."}}
     [:maybe [:map-of :keyword :any]]]
    [:forward {:optional true
               :x-display {:hidden true :label "What the server receives"}}
     [:maybe [:map-of :keyword :any]]]
    [:why {:x-display {:label "Why"
                       :help "The caller's one sentence of reason, which the person who taps reads."}}
     [:string {:min 1 :max 1000}]]
    [:why_cut {:optional true
               :x-display {:label "Why was cut"
                           :help "True when the caller's why was longer than the row keeps."}}
     [:maybe :boolean]]
    [:rule {:optional true
            :x-display {:label "The rule"
                        :help "The law's hold sentence, when the caller gave its own why."}}
     [:maybe [:string {:max 1000}]]]
    [:nobody_allows {:optional true
                     :x-display {:label "Nobody can allow this"}}
     [:maybe [:string {:max 1000}]]]
    [:caller {:x-ref {:principal true}
              :x-display {:raw true :label "Who called"
                          :help "The principal whose call this is."}}
     [:string {:min 1 :max 128}]]
    pc/field
    pc/principal-field
    [:sitting {:optional true :kind :sitting
               :x-display {:raw true :label "The sitting"
                           :help "The open sitting the call was made in, when the session sits in a seat."}}
     [:maybe :waymark/ref]]
    [:shown {:optional true
             :x-display {:label "What it would do"
                         :help "The fields the powers entry marks as shown, on one line."}}
     [:maybe [:string {:max 140}]]]
    [:preview {:optional true :x-display {:label "Preview"}} preview/field]
    [:changes {:optional true
               :x-display {:label "What changes"
                           :help "Each field a held edit would change, as the row stood at the hold."}}
     [:maybe [:map-of :keyword :any]]]
    [:choices {:optional true
               :x-display {:label "The choices"
                           :help "The doors of this row a person chooses among, each with its input and label."}}
     choices-field]
    [:proposed {:optional true
                :x-display {:label "Proposed"
                            :help "The index of the choice the caller recommends, from 0."}}
     [:maybe [:int {:min 0 :max 7}]]]
    ;; A SEAT OR JUDGMENT DOOR THAT WAITS ON A PERSON
    ;; (server/delegation). When this is present the call is not a
    ;; tool call: it is a write a delegating seat's sitter asked for,
    ;; and the allow replays it at this door, as that sitter, with
    ;; `forward` as its body. `author` is the seat it was written for.
    [:door {:optional true
            :x-display {:label "The door"
                        :help "The kind, the action and the row a held seat call would write, and the seat that asked."}}
     [:maybe [:map
              [:kind {:x-display {:raw true :label "Kind"}} [:string {:min 1 :max 64}]]
              [:items {:optional true :x-display {:label "Rows"}} door-items]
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
              [:prefill_digests {:optional true :x-display {:hidden true}}
               [:maybe [:map-of :keyword :string]]]]]]
    [:owner {:optional true
             :x-ref {:principal true}
             :x-display {:raw true
                         :label "Waits on"
                         :help "The person a held seat call waits on: the one its author acts for. Only they answer it."}}
     [:maybe [:string {:min 1 :max 128}]]]
    [:expires_at {:optional true
                  :x-display {:label "Waits until"
                              :help "When the sweep expires this call. The engine stamps it at birth, 24 hours out."}}
     [:maybe :waymark/instant]]]
   ;; `caller` IS FILTERABLE BECAUSE A SEAT'S WAKE NEEDS IT (R-6): a
   ;; wake entry {held_call [allow refuse] filter {caller …}}
   ;; wakes the seat when the person decides its OWN call and not
   ;; somebody else's, and `wakes/moved-under?` compiles that filter
   ;; through the kind's own query grammar. `server` is deliberately
   ;; absent: it is a `:maybe` ref, so it promotes no column for a
   ;; filter to walk, and a filter that cannot be answered is worse
   ;; than one nobody offered.
   ;; `answered_via` is filterable so the MCP Apps experiment is one
   ;; query: {answered_via mcp-app} is every verdict tapped in Claude.
   :filterable {:state #{:eq :in}
                :caller #{:eq}
                :peer_caller_principal #{:eq}
                :tool #{:eq}
                :answered_via #{:eq}
                :domain #{:eq}
                :row #{:eq}}
   :sortable {:fields [:created_at] :default "-created_at"}
   :default-filters {:state "held"}
   ;; THE SWIPE DECK (ticket f442815b): neither verdict undoes, so a
   ;; swipe waits out the countdown, and each allow is one person's tap
   :views [{:name :deck :kind :deck :where {:state "held"}
            :right :allow :left :refuse_swipe :commit {:after-seconds 10}
            :card [:tool :shown :why :caller :expires_at :preview]
            :display {:label "Deck"}}]
   :create-guards [the-power-door-mints-it]
   :on-create born
   ;; an agent's own multi-choice hold (ticket 03e8ea09), beside the
   ;; engine's create; granted as held_call.propose, by nobody by default
   :creates [{:action :propose
              :input propose-input
              :guards [a-proposal-bundles-holds]
              :on-create proposal-born
              :display {:label "Propose a choice to your person"}}]
   :actions
   {:allow
    {:from #{:held} :to :allowed
     ;; `choice` names the door of a call that offers several (ticket
     ;; 50351c4c); a call of one door takes none. The indexes are an
     ;; :enum so a client renders a picker, not a blank box
     :input [:map
             [:choice {:optional true
                       :x-display {:label "Choice"
                                   :help "The index of the door to walk, from 0, when the call offers several."
                                   :choices {"0" "The first door the call offers"
                                             "1" "The second door the call offers"
                                             "2" "The third door the call offers"
                                             "3" "The fourth door the call offers"
                                             "4" "The fifth door the call offers"
                                             "5" "The sixth door the call offers"
                                             "6" "The seventh door the call offers"
                                             "7" "The eighth door the call offers"}}}
              [:maybe [:enum 0 1 2 3 4 5 6 7]]]]
     :guards (conj decider-walls a-manager-allows-a-merge a-choice-is-named)
     ;; no :record here: the handler stamps the one input as `choice`.
     ;; The transition itself is the record of the tap, with
     ;; the actor and the instant on it, and `refuse` records because
     ;; its reason is the thing the caller reads back.
     :handler record-allow
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The engine forwards the call once and keeps what the server answered. A held call is answered one time; a second allow is refused because the row is no longer held."}
     :display {:label "Allow" :style :primary :order 1
               :description "Let this call go out, and keep what the server answers on the row"}}
    :refuse
    {:from #{:held} :to :refused
     :input reason-input
     :guards refuser-walls
     :record true
     :handler record-refusal
     :edit {:prefill [:reason] :fence false
            :unfenced-reason "A refusal's reason is written once with the verdict; a held call has nothing here to clobber."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The call never goes out, and the reason stays on the row for the caller to read. Asking differently is a new call."}
     :display {:label "Refuse" :style :danger :order 2
               :description "Stop this call, and say why in one sentence the caller reads"}}
    ;; the deck's left swipe: a swipe collects a decision, never a form
    ;; (usability gesture-duties), so this refuse takes no input
    :refuse_swipe
    {:from #{:held} :to :refused
     :guards refuser-walls
     :handler record-swipe-refusal
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The call never goes out. Asking differently is a new call."}
     :display {:label "Refuse" :style :danger :order 3
               :description "Stop this call from the deck, with no sentence"}}
    ;; the two endings the ENGINE writes after a person's yes
    :land
    {:from #{:allowed :allowed_waiting} :to :done
     :input [:map
             [:answer {:optional true :x-display {:hidden true}}
              [:maybe [:string {:max 16384}]]]
             [:dropped {:optional true :x-display {:hidden true}}
              [:maybe [:int {:min 0}]]]]
     :guards [the-engine-finishes-it]
     :handler record-answer
     :edit {:fence false
            :unfenced-reason "The engine's own landing of what the server answered. No read preceded it to fence against."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The call has gone out and the answer is on the row."}
     :display {:label "Answered"}}
    ;; the call reached its server, which answered that it did nothing
    ;; yet (a merge whose checks still run): the yes is kept
    :wait
    {:from #{:allowed} :to :allowed_waiting
     :input [:map
             [:answer {:optional true :x-display {:hidden true}}
              [:maybe [:string {:max 16384}]]]
             [:dropped {:optional true :x-display {:hidden true}}
              [:maybe [:int {:min 0}]]]]
     :guards [the-engine-finishes-it]
     :handler record-answer
     :edit {:fence false
            :unfenced-reason "The engine's own landing of a server's 'waiting'. No read preceded it to fence against."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The server answered that it acted on nothing yet; the person's yes stays on the row and the engine forwards the call again when it can act."}
     :display {:label "Waiting"}}
    :fail
    {:from #{:allowed :allowed_waiting} :to :failed
     :input [:map
             [:reason {:optional true :x-display {:hidden true}}
              [:maybe [:string {:max 240}]]]]
     :guards [the-engine-finishes-it]
     :handler record-failure
     :edit {:fence false
            :unfenced-reason "The engine's own record of a call that did not reach its server. No read preceded it to fence against."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The call did not reach its server. Making it again is a new call."}
     :display {:label "Failed"}}
    :expire
    {:from #{:held :allowed :allowed_waiting} :to :expired
     :input [:map
             [:reason {:optional true :x-display {:hidden true}}
              [:maybe [:string {:max 240}]]]]
     :guards [the-engine-finishes-it]
     :handler record-expiry
     :edit {:fence false
            :unfenced-reason "The engine's own expiry of a call whose moment passed. No read preceded it to fence against."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "Nothing runs late: an expired call never goes out, and making it again is a new call."}
     :display {:label "Expired"}}
    ;; the row a call offered several doors on left `raised_in` before
    ;; the tap (ticket 50351c4c): the expiry sweep walks it
    :withdraw
    {:from #{:held} :to :withdrawn
     :guards [the-engine-finishes-it]
     :handler record-withdrawal
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The row moved on before a person answered: no door is walked, and raising it again is a new call."}
     :display {:label "Withdrawn"}}
    ;; a waiting merge's yes carried to a head the house brought up to
    ;; date from base (ticket e99ac1f5): its own logged move, so the
    ;; person reads in the history that their yes now covers another
    ;; head, from which, and what the rig compared
    :carry
    {:from #{:allowed_waiting} :to :allowed_waiting
     :input [:map
             [:head_sha {:x-display {:hidden true}} schema/commit-sha]
             [:from_head {:x-display {:hidden true}} schema/commit-sha]
             [:compared {:x-display {:hidden true}}
              [:map
               [:base_parent {:optional true} [:maybe [:string {:max 64}]]]
               [:same_own_diff {:optional true} [:maybe :boolean]]
               [:carries :boolean]]]]
     :guards [the-engine-finishes-it]
     :handler record-carry
     :record true
     :log-says carry-says
     :edit {:fence false
            :unfenced-reason "The engine's own re-pin of a yes the rig said carries over. No read preceded it to fence against."}
     :safety {:idempotent true :reversible false :confirm false
              :one-way "The person's yes now covers the new head; a head that moves again is compared again."}
     :display {:label "Carried"}}}
   :scenarios [the-caller-does-not-allow-its-own-call
               an-approver-allows-the-call
               a-person-without-the-role-does-not-decide
               an-approver-refuses-with-a-reason]
   :deviations
   ["R-1 lists five states and this kind has six. `allowed` stands between the person's tap and the ending, because a handler cannot choose its door's destination and an allow that reaches a server has two honest endings: the answer, and the wire failure. It also keeps a call that may take the client's whole timeout OUT of the transaction that holds the row. The person's tap lands `allowed`; `after-allow!` forwards at the wire boundary and walks `land` or `fail`."
    "R-3 names \"the approver role of the engine's approval_request door\". That door carries the four-eyes wall and no role, so there was no word to borrow: this kind spells `approver` itself (`approver-role`) and a deployment mints the `role` row."
    "R-1 names `input` as the call's arguments. The row carries a second, hidden map, `forward`: what the server would actually receive, prepared by the power door at call time (the filter's `allow` globs, the `why` translated or removed). Without it the allow would have to re-judge a grant at a moment the call was never judged in."
    "R-7 names the expiry of a HELD call. The sweep also expires a row a stopped engine left `allowed` past its moment, because a call nobody finished must not look like one somebody is about to."
    "R-1 has no state for a call that reached its server and was answered `waiting`. `allowed_waiting` keeps the person's yes for a merge whose checks still run (ticket 4180a699): the sweep leaves it, and the pass that asked for it forwards it again or expires it."]})

;; ── the mint (R-2) ──────────────────────────────────────────────────

(defn hold!
  "Mint the held call the power door refuses to forward, and answer
  the caller. → {:row :answer}.

  Every field is the door's own knowledge at call time: the row that
  would have served the call, the tool as the door resolved it, the
  arguments as the caller gave them, the arguments the server would
  have received, the why, the caller and the sitting it sat in.

  It is the ENGINE's write (`the-power-door-mints-it`), so the
  transition names the engine and the `caller` field names the
  caller. A hand at the wire cannot reach this door at all."
  [eng {:keys [server tool input forward why caller peer-caller sitting entry schema]}]
  (let [{why :text cut :cut} (kept-why why)
        ;; no secret reaches the card: not the line, not the preview
        input (or input {})
        seen (preview/without-secrets schema input)
        nobody (nobody/sentence eng approver-role)
        row (:row (inv/create!
                   eng :held_call
                   (cond-> {:tool (str tool)
                            :why why
                            :caller (str caller)
                            :input input
                            :forward (or forward {})
                            :shown (:text (capped (shown-text entry seen why)
                                                  140))
                            :preview (preview/preview tool seen)}
                     cut (assoc :why_cut true)
                     peer-caller (merge (pc/fields peer-caller))
                     nobody (assoc :nobody_allows nobody)
                     (some-> server str not-empty) (assoc :server (str server))
                     (some-> sitting str not-empty) (assoc :sitting (str sitting)))
                   {:principal engine-actor}))]
    {:row row :answer (held-answer (:id row) nobody)}))

(defn hold-door!
  "Mint the held call a delegating seat's write became
  (server/delegation): the router refused to serve it because one of
  `delegation/hold-guards` said the person must tap first, and this is
  the row that waits for that tap. → the row.

  `forward` is the body exactly as the author sent it, and `door`
  names where the allow replays it. The body is kept once: a door
  hold writes no `input`, so a patch's hold stays small, and every
  reader of a door hold's call reads `forward`. The engine writes the row
  (`the-power-door-mints-it`), `caller` names the author's sitter and
  `owner` the one person who may answer it — or, when the hold names a
  `for_role` ((hold \"…\" :for :role \"x\")), any member holding that role,
  and when it is addressed ((hold \"…\" :by …), `addressee`), that
  member or team alone, as `for_member` or `for_team`.

  A FENCED door keeps what its edit is about beside `if_match`: for a
  door whose edit declares a prefill list, one digest per field as the
  row stands now. The allow's replay reads them again when the version
  moved, so a transition that touched none of them (a seat's `fire`)
  does not spend the person's tap."
  [eng {:keys [kind action id body caller peer-caller owner role addressee author why rule if-match
               choices proposed replay items] said :shown}]
  (let [kind (name kind)
        ;; SEVERAL DOORS ON ONE ROW (ticket 50351c4c): each choice is a
        ;; door of this kind on this row with its own input, and the
        ;; person's allow names the one walked. `action` is the proposed
        ;; one's, else the first's, so the tool still names a door
        picks (picks-of choices)
        proposed (proposed-of picks proposed)
        action (name (or action (:door (get picks (or proposed 0)))))
        what (or (some-> (:name body) str not-empty) (some-> id str))
        ;; the door's own declaration, for an edit on a row: the
        ;; prefill fields are what the call is about. A patch (ticket
        ;; 5120da15, `patch: true`) names only what it changes, so the
        ;; fence and the diff read those and never an untouched field;
        ;; a whole input is about every prefill field, as ever
        edit (when (and (nil? picks) (some-> id str not-empty))
               (some-> (get-in (inv/resources eng)
                               [(keyword kind) :actions (keyword action)])
                       (assoc :name (keyword action))))
        patch? (patch/patch? body)
        named (if patch?
                (filterv #(contains? body %) (patch/prefill edit))
                (vec (patch/prefill edit)))
        now (when (seq named) (prefill/now eng kind id named))
        digests (when (some-> if-match str not-empty)
                  (not-empty (:digests now)))
        changes (when (and patch? now)
                  (not-empty (patch/changes (:data now)
                                            (patch/resolve-input edit (:data now) body)
                                            named)))
        ;; a hold guard may say what the call is, as its evidence's
        ;; `shown` (org_plan's hire offer, M4b)
        ;; a bulk call's held rows (ticket 2ebdd214): the allow replays
        ;; exactly these, each with the input it was sent
        items (not-empty (mapv (fn [{:keys [id input]}]
                                 (cond-> {:id (str id)} (map? input) (assoc :input input)))
                               items))
        shown (or (some-> said str not-empty)
                  (when items
                    (str action " " kind " on " (count items) " rows: "
                         (str/join ", " (map :id items))))
                  (when picks
                    (str "one of " (count picks) " doors on " kind
                         (when what (str " " what))))
                  (str action " " kind (when what (str " " what))
                       (when changes
                         (str " · " (str/join ", " (map name (keys changes)))))))
        kept (kept-why (or (some-> why str not-empty)
                           "Held for the person's tap."))
        ;; a role hold nobody holds the role of says so (0e1fe0d3)
        nobody (some->> role str not-empty (nobody/sentence eng))]
    (:row (inv/create!
           eng :held_call
           (cond-> {:tool (str kind "." action)
                    :why (:text kept)
                    :caller (str caller)
                    :forward (or body {})
                    ;; a restate's replay findings follow what the call is
                    :shown (:text (capped (cond-> shown
                                            (some-> replay str not-empty) (str " · " replay))
                                          140))
                    :door (cond-> {:kind kind :action action}
                            (some-> id str not-empty) (assoc :id (str id))
                            items (assoc :items items)
                            (some-> author str not-empty) (assoc :author (str author))
                            (some-> role str not-empty) (assoc :for_role (str role))
                            (some-> (:member addressee) str not-empty) (assoc :for_member (str (:member addressee)))
                            (some-> (:team addressee) str not-empty) (assoc :for_team (str (:team addressee)))
                            (and (some-> (:name addressee) str not-empty) (or (:member addressee) (:team addressee)))
                            (assoc :for_name (:text (capped (str (:name addressee)) 200)))
                            (and (some-> (:field addressee) str not-empty) (or (:member addressee) (:team addressee)))
                            (assoc :for_field (str (:field addressee)))
                            (some-> if-match str not-empty) (assoc :if_match (str if-match))
                            digests (assoc :prefill_digests digests))}
             (:cut kept) (assoc :why_cut true)
             peer-caller (merge (pc/fields peer-caller))
             (some-> rule str not-empty) (assoc :rule (:text (capped (str rule) 1000)))
             changes (assoc :changes changes)
             picks (assoc :choices picks)
             proposed (assoc :proposed proposed)
             nobody (assoc :nobody_allows nobody)
             (some-> owner str not-empty) (assoc :owner (str owner)))
           {:principal engine-actor}))))

;; ── the engine's own offer (ticket d98f3f38) ────────────────────────
;;
;; R-P.5.3: the engine proposes ONE held call to a promise's owner, with
;; choices on more than one row — the remedy door on the about row,
;; retire and watch on the promise row. It is not `propose` loosened:
;; it is the engine's create, walled to its hand
;; (`the-power-door-mints-it`) as a reading's is, and no seat reaches it.

(defn- row-line
  "The row's summary line as it stands, or nil."
  [eng kind id]
  (try
    (let [kind (keyword (name kind))
          st (:storage eng)]
      (when-some [rdef (get (inv/resources eng) kind)]
        (when-some [raw (store/with-tx st
                          (fn [tx] (store/load-row st tx kind (str id) {})))]
          (some-> (summary/line rdef (assoc raw :kind kind)) str not-empty))))
    (catch Exception _ nil)))

(defn- offer-problem
  "Why the person could not walk this choice alone, or nil: the door is
  rehearsed as that person, through the ordinary invoke and its guards."
  [eng person {:keys [kind id door input]}]
  (try
    (inv/invoke! eng (keyword (name kind)) (str id) (keyword (name door)) (or input {})
                 {:principal (t/principal {:id person :display person})
                  :dry-run true})
    nil
    (catch clojure.lang.ExceptionInfo e
      (str "is refused: " (or (some-> (:detail (ex-data e)) str not-empty)
                              (ex-message e))))))

(defn offer!
  "The engine proposes one held call to `person`, with `choices` each
  `{kind id door input? label}` on its own row. → the row, or nil when
  this `(source, key)` already proposed it.

  Every choice is rehearsed as the person at create, so a held call
  never offers a door they could not walk themselves. Allowing one
  walks that one door on its row, as the person (`door-principal`);
  refusing or expiring walks nothing."
  [eng {:keys [person choices proposed why source key]}]
  (let [person (some-> person str not-empty)
        refuse! (fn [s] (throw (ex-info s {:detail s})))]
    (when-not person (refuse! "An offer names the person it waits on."))
    (when-not (<= 2 (count choices) 8)
      (refuse! "An offer carries two to eight choices."))
    (doseq [[i c] (map-indexed vector choices)]
      (when-some [why (offer-problem eng person c)]
        (refuse! (str "Choice " i " (" (name (:door c)) " on " (name (:kind c))
                      " " (:id c) ") " why))))
    (let [picks (mapv (fn [{:keys [kind id door input label]}]
                        (let [line (row-line eng kind id)]
                          (cond-> {:kind (name kind) :id (str id) :door (name door)}
                            (some? input) (assoc :input input)
                            (some-> label str not-empty)
                            (assoc :label (:text (capped (str label) 140)))
                            line (assoc :summary (:text (capped line 200))))))
                      choices)
          proposed (proposed-of picks proposed)
          {:keys [kind id door]} (get picks (or proposed 0))
          rows (count (distinct (map (juxt :kind :id) picks)))
          kept (kept-why (or (some-> why str not-empty) "Held for the person's tap."))]
      (try
        (:row (inv/create!
               eng :held_call
               (cond-> {:tool (str kind "." door)
                        :why (:text kept)
                        :caller (str (:id engine-actor))
                        :forward {}
                        :shown (:text (capped (str "one of " (count picks) " doors on "
                                                   rows " rows")
                                              140))
                        :door {:kind kind :action door :id id :for_member person}
                        :choices picks
                        :owner person}
                 (:cut kept) (assoc :why_cut true)
                 proposed (assoc :proposed proposed))
               {:principal engine-actor
                :idempotency-key (str "held_call:offer:" source ":" key)}))
        (catch clojure.lang.ExceptionInfo e
          ;; one breach proposes once: the same key is a no-op
          (if (= :idempotency-key-reuse (:waymark10/problem (ex-data e)))
            nil
            (throw e)))))))

;; ── the forward, at the wire boundary (R-4) ─────────────────────────

(defn- finish!
  "Walk one of the engine's own endings on a held call, best effort:
  a door that refuses must not take the caller's request down with
  it, exactly as `approval-effects!` does not."
  [eng row-id action body]
  (try
    (inv/invoke! eng :held_call (str row-id) action body
                 {:principal engine-actor})
    (catch Exception e
      (warn! "held call " row-id " could not be moved by " (name action)
             " (" (ex-message e) ")")
      nil)))

(defn- door-principal
  "The author's sitter, as the replay wears it: the seat's own member
  id, an agent, acting for the person the row was held for. It is the
  hand that asked, so the write lands in history as the author's; the
  person's yes is on this row, as `decided_by`, and rides the write as
  `:allowed-by`, which the transition's actor keeps as `allowed_by`
  (invoke/actor-map). The correction count reads that mark: a write a
  person allowed is that person's word, never the seat's own."
  [row]
  (let [caller (str (get-in row [:data :caller]))
        owner (some-> (get-in row [:data :owner]) str not-empty)
        {:keys [kind action id] :as door} (get-in row [:data :door])
        decided (some-> (get-in row [:data :decided_by]) str not-empty)]
    (cond
      ;; the engine's own offer (ticket d98f3f38): nobody asked but the
      ;; engine, so the chosen door is the person's own hand
      (and owner (= caller (str (:id engine-actor))))
      (cond-> (t/principal {:id owner :display owner})
        decided (assoc :allowed-by decided))

      ;; spec-teams §5: an addressed hold held a PERSON's own call (no
      ;; agent, so no owner), and the replay is that person's hand
      (and (nil? owner)
           (or (some-> (:for_member door) str not-empty)
               (some-> (:for_team door) str not-empty)))
      (cond-> (t/principal {:id caller :display caller})
        decided (assoc :allowed-by decided))

      (and owner
             (or (and (#{"grant" "member"} (str kind)) (nil? (some-> id str not-empty)))
                 ;; HC2 (ticket bed1f2f6): an agent's member suspend or
                 ;; reinstate is the person's own, the same way
                 (and (= "member" (str kind)) (some-> id str not-empty)
                      (contains? #{"suspend" "reinstate"} (str action)))
                 ;; tickets 694bfbc8, 5b68e142: an agent's integration or peer
                 ;; approve is the person's own, so the walls read them
                 (and (#{"integration" "peer"} (str kind)) (= "approve" (str action)))))
      ;; HC1 (ticket b83e690d): an agent's grant create past its leash
      ;; is the person's own create. The hand is the person's, so the
      ;; guards judge it as they judge that person's direct create, and
      ;; the log names the agent that asked as `requested_by`. HC3
      ;; (ticket a052edca): an agent's invite is the same
      (assoc (t/principal {:id owner :display owner}) :requested-by caller)

      :else
      (cond-> (t/principal {:id caller :type :agent :display caller})
        owner (assoc :acts-for owner)
        decided (assoc :allowed-by decided)))))

(defn- invite-link
  "The sign-in link of an invite a replay just made (HC3, ticket
  a052edca), or nil. It is answered to the allowing person once and
  written nowhere: not to the held call, not to a log."
  [kind written]
  (when (and (= :member kind) (= :invited (:state written)))
    (some->> (get-in written [:data :bind_token]) str not-empty
             (str "/auth/login?invite="))))

(defn- chosen
  "The choice a person's allow named on a call that offers several
  doors (ticket 50351c4c), or nil for a call of one door."
  [row]
  (when-some [cs (not-empty (get-in row [:data :choices]))]
    (get (vec cs) (or (get-in row [:data :chosen]) 0))))

(defn- forward-door!
  "Replay one ALLOWED held seat call at its door, once (server/
  delegation). The write runs as the author, under `:within` naming
  this row, which is the one thing the delegation guards read as the
  person's yes. Keyed by this row, so a replayed forward answers the
  first one's result. A refusal lands `failed` with the door's own
  sentence: the world may have moved between the ask and the tap.

  THE FENCE IS ABOUT THE EDIT. When the version moved and the row
  keeps `prefill_digests`, the row is read again: if none of those
  fields moved, the replay runs once more at the row's current etag;
  if some did, it fails naming them. A door with no digests keeps the
  strict version fence.

  `sink`, when given, is an atom of a map that receives an invite's
  sign-in link (`invite-link`) as :invite-link, and a birth's one-time
  answer (a peer's pairing code, land/answer) as :answer."
  [eng row sink]
  (let [{:keys [kind action id if_match prefill_digests]} (get-in row [:data :door])
        picked (chosen row)
        ;; an offer's choice names its own row (ticket d98f3f38)
        kind (keyword (str (or (some-> picked (field-of :kind)) kind)))
        action (keyword (str (if picked (field-of picked :door) action)))
        id (some-> (or (some-> picked (field-of :id)) id) str not-empty)
        body (or (if picked
                   (or (:input picked) (get picked "input"))
                   (get-in row [:data :forward]))
                 {})
        opts {:principal (door-principal row)
              :within {:kind :held_call :action :allow :id (str (:id row))}
              :idempotency-key (str "held_call:" (:id row))
              :if-match (some-> if_match str not-empty)}
        attempt (fn [opts]
                  (if id
                    (inv/invoke! eng kind id action body opts)
                    (inv/create! eng kind body opts)))
        refence (fn [e]
                  (let [now (prefill/now eng kind id (keys prefill_digests))
                        moved (sort (keep (fn [[f d]]
                                            (when (not= d (get-in now [:digests (keyword f)]))
                                              (name f)))
                                          prefill_digests))]
                    (cond
                      (nil? now) (throw e)
                      (seq moved)
                      (let [s (str "The row changed in " (str/join ", " moved)
                                   " since the author read it.")]
                        (throw (ex-info s {:detail s :moved (vec moved)})))
                      :else (inv/etag kind id (:version now)))))]
    (try
      (let [res (try
                  (attempt opts)
                  (catch clojure.lang.ExceptionInfo e
                    (if (and id (seq prefill_digests)
                             (#{:version-conflict :stale} (:waymark10/problem (ex-data e))))
                      (attempt (assoc opts :if-match (refence e)))
                      (throw e))))
            written (:row res)]
        (when-some [link (when sink (invite-link kind written))]
          (swap! sink assoc :invite-link link))
        ;; a held peer create's pairing code (ticket 41162284): it
        ;; rides the allowing person's answer alone, as an invite's
        ;; link does, and `finish!` below writes none of it
        (when-some [a (when sink (:answer res))]
          (swap! sink assoc :answer a))
        (finish! eng (:id row) :land
                 {:answer (wire/write-json
                           (cond-> {:kind (name kind) :action (name action)}
                             written (assoc :id (str (:id written))
                                            :state (some-> (:state written) name))))
                  :dropped 0})
        :done)
      (catch Exception e
        ;; never a failure with no sentence (ticket 5b68e142)
        (let [{:keys [text]} (capped (or (some-> (or (:detail (ex-data e)) (ex-message e)) str str/trim not-empty)
                                         (str "The replay failed: " (.getName (class e)) "."))
                                     240)]
          (finish! eng (:id row) :fail {:reason text}))
        :failed))))

(declare forward-tool!)

(defn- forward-items!
  "Replay one ALLOWED held BULK call (ticket 2ebdd214): its door's
  items, as written, through the bulk door as one call, each its own
  transition, under `:within` naming this row, which admits each row
  it lists. A row that moved since is refused in the report while the
  others land. The call lands `done` with that report when a row
  landed, and `failed` with the first refusal's sentence when none did."
  [eng row]
  (let [{:keys [kind action items]} (get-in row [:data :door])]
    (try
      (let [{:keys [report]}
            (inv/bulk! eng (keyword (str kind)) (keyword (str action))
                       {:items (mapv (fn [it]
                                       (cond-> {:id (str (field-of it :id))}
                                         (map? (field-of it :input))
                                         (assoc :input (field-of it :input))))
                                     items)
                        :on_error "continue"}
                       {:principal (door-principal row)
                        :within {:kind :held_call :action :allow :id (str (:id row))}
                        :idempotency-key (str "held_call:" (:id row))})
            doc (wire/read-json (wire/write-json report))
            {:keys [succeeded refusals]} (:data doc)]
        (when-not (pos? (or succeeded 0))
          (let [s (or (some-> (:reason (first refusals)) str not-empty)
                      "No row of the call landed.")]
            (throw (ex-info s {:detail s}))))
        (let [{:keys [text dropped]} (capped (wire/write-json doc) answer-cap-bytes)]
          (finish! eng (:id row) :land {:answer text :dropped dropped}))
        :done)
      (catch Exception e
        (let [{:keys [text]} (capped (or (some-> (or (:detail (ex-data e)) (ex-message e)) str str/trim not-empty)
                                         (str "The replay failed: " (.getName (class e)) "."))
                                     240)]
          (finish! eng (:id row) :fail {:reason text}))
        :failed))))

(defn forward!
  "Forward one ALLOWED held call, once, and land its ending. → the
  row's new state, or nil when there was nothing to forward.

  The forward is `mcp-servers/call!` on the tool the row names with
  the arguments the row carries, which is what `invoke-for` would
  have sent at call time. A server that answers lands `done` with the
  answer cut to `answer-cap-bytes`; a failure of any kind lands
  `failed` with its sentence, and so does an answer that says
  `isError`: the tool refused, so the call did not do what the person
  allowed. Nothing here throws: the person's tap
  already committed, and a wire failure is a fact about the call, not
  about the tap.

  `sink`, when given, receives an invite's sign-in link (HC3) and a
  birth's one-time answer (forward-door!)."
  ([eng row] (forward! eng row nil))
  ([eng row sink]
   (when (= :allowed (:state row))
     (cond
       (seq (get-in row [:data :door :items])) (forward-items! eng row)
       (some? (get-in row [:data :door])) (forward-door! eng row sink)
       :else (forward-tool! eng row)))))

(defn- error-words
  "What a tool that answered `isError` said: its first text part, or the
  whole answer when it carries none."
  [payload]
  (or (some (fn [part]
              (when (= "text" (str (:type part)))
                (some-> (:text part) str not-empty)))
            (:content payload))
      (wire/write-json payload)))

(defn- answer-result
  "The map a rig tool answered: structuredContent's `result`, or the
  JSON object in a text part. nil when it answered neither."
  [payload]
  (let [result (or (get-in payload [:structuredContent :result])
                   (some (fn [part]
                           (when-some [t (:text part)]
                             (try (let [v (wire/read-json (str t))]
                                    (when (map? v) v))
                                  (catch Exception _ nil))))
                         (:content payload)))]
    (when (map? result) result)))

(defn- result-field
  "One field of a rig's answer, however its keys decoded."
  [m k]
  (if (contains? m k) (get m k) (get m (name k))))

(defn- answered-waiting?
  "Did the server answer that it acted on nothing yet? The rig's
  `bench__merge` says `state: waiting` while a change's checks run
  (ticket 4180a699): the call reached it and merged nothing."
  [row payload]
  (and (= bench-merge-tool (str (get-in row [:data :tool])))
       (let [result (answer-result payload)]
         (and (map? result)
              (= "waiting" (some-> (result-field result :state) name))))))

(defn- forward-tool!
  "The tool call's forward, as it always was: `mcp-servers/call!` on
  the tool the row names, with the arguments the row carries.

  AN ANSWER THAT SAYS `waiting` KEEPS THE YES (`answered-waiting?`):
  the row walks `wait` to `allowed_waiting`, or stays there, and the
  pass that asked forwards it again (`reforward!`).

  AN ANSWER THAT SAYS `isError` IS A FAILURE. The server answered, and
  what it answered is that it did not do the thing: the row lands
  `failed` with the server's own words, never `done`.

  A failure the server put a sentence on records that sentence FIRST
  and the engine's context after it, in brackets, so the cut at the
  field's width takes the engine's words and not the server's."
  [eng row]
  (let [tool (str (get-in row [:data :tool]))
        args (or (get-in row [:data :forward]) {})]
    (try
      (let [payload (servers/call! eng tool args)]
        (cond
          (true? (:isError payload))
          (let [{:keys [text]} (capped (error-words payload) 240)]
            (finish! eng (:id row) :fail {:reason text})
            :failed)

          (answered-waiting? row payload)
          (let [{:keys [text dropped]} (capped (wire/write-json payload)
                                               answer-cap-bytes)]
            (when (= :allowed (:state row))
              (finish! eng (:id row) :wait {:answer text :dropped dropped}))
            :allowed_waiting)

          :else
          (let [{:keys [text dropped]} (capped (wire/write-json payload)
                                               answer-cap-bytes)]
            (finish! eng (:id row) :land {:answer text :dropped dropped})
            :done)))
      (catch Exception e
        (let [{:keys [sentence context]} (mcp-client/said e)
              {:keys [text]} (capped (if sentence
                                       (str sentence " [" context "]")
                                       (str (ex-message e)))
                                     240)]
          (finish! eng (:id row) :fail {:reason text}))
        :failed))))

(defn reforward!
  "Forward an `allowed_waiting` tool call again under the person's
  same yes, with no new ask (ticket 4180a699). → the row's new state,
  or nil when the row is not waiting."
  [eng row]
  (when (and (= :allowed_waiting (:state row))
             (nil? (get-in row [:data :door])))
    (forward-tool! eng row)))

(defn expire!
  "Expire an `allowed_waiting` call whose moment has passed — the
  change it would merge closed, or its head moved and the yes did not
  carry (`carry-or-expire!`). `reason`, when given, is written on the
  row. → the moved row, or nil."
  ([eng row] (expire! eng row nil))
  ([eng row reason]
   (when (= :allowed_waiting (:state row))
     (finish! eng (:id row) :expire (if reason {:reason reason} {})))))

(def ^:private compare-heads-tool
  ;; the rig's answer to whether a moved head is the approved one
  ;; brought up to date from base (waymark-bench#131)
  "bench__compare_heads")

(defn- carry-head!
  "Pin a waiting merge's yes to `head` through the held call's own
  `carry` door (ticket e99ac1f5): the `head_sha` of the call a person
  saw and of the one the rig receives, logged with the head it carried
  from and what the rig compared. → true when the row was still
  `allowed_waiting` and is pinned now."
  [eng row approved head said]
  (some? (finish! eng (:id row) :carry
                  {:head_sha head :from_head approved
                   :compared (into {} (remove (comp nil? val))
                                   (select-keys said [:base_parent
                                                      :same_own_diff
                                                      :carries]))})))

(defn compared
  "What the rig's `compare_heads` said of `approved` and `head`:
  {:carries true}, or {:carries false :reason <why not>}. A refusal or
  a call that failed does not carry."
  [eng {:keys [repo base approved head]}]
  (try
    (let [payload (servers/call! eng compare-heads-tool
                                 {:repo repo :base base
                                  :approved approved :head head})
          result (answer-result payload)]
      (cond
        (true? (:isError payload))
        {:carries false
         :reason (str "compare_heads refused: "
                      (or (some-> result (result-field :refused) str not-empty)
                          (error-words payload)))}

        (true? (some-> result (result-field :carries)))
        {:carries true
         :same_own_diff (true? (result-field result :same_own_diff))
         :base_parent (or (some-> (result-field result :base_parent) str not-empty)
                          (some->> (result-field result :parents)
                                   (map str) (remove #{approved}) first))}

        (false? (some-> result (result-field :same_own_diff)))
        {:carries false :reason "own diff changed"}

        :else {:carries false :reason "not a base update"}))
    (catch Exception e
      {:carries false :reason (str "compare_heads failed: " (ex-message e))})))

(defn carry-or-expire!
  "A person's yes on a merge the rig answered `waiting`, whose change's
  head then moved (ticket abd12627). The yes carries over when the rig's
  `compare_heads` says the new head is the approved one brought up to
  date from base with the pull request's own diff unchanged: the row
  is pinned to the new head, stays `allowed_waiting`, and `reforward!`
  merges it with no new ask. Anything else expires it with the reason,
  so the merge ask files a fresh one. `at` is {:repo :base :head}, the
  change now. → :carried, :expired, or nil when the row is not
  waiting."
  [eng row {:keys [repo base head]}]
  (when (= :allowed_waiting (:state row))
    (let [input (get-in row [:data :input])
          approved (str (or (get input :head_sha) (get input "head_sha")))
          {:keys [carries reason] :as said}
          (if (str/blank? head)
            {:carries false :reason "the change names no head"}
            (compared eng {:repo repo :base base
                           :approved approved :head head}))]
      (if (and carries (carry-head! eng row approved head said))
        :carried
        (do (expire! eng row (:text (capped (str reason) 240)))
            :expired)))))

(defn after-allow!
  "THE WIRE-BOUNDARY EFFECT of a person's allow (R-4), called by the
  router after every committed invoke, beside
  `grants/approval-effects!`.

  An `allow` on a `held_call` moves the row to `allowed` and nothing
  else; the forward runs OUT HERE, under the engine's own hand, and
  walks `land` or `fail`. Every other write passes through
  untouched, and the caller's own result is what comes back either
  way. A person who taps allow is told that their tap landed, and
  the row is where the server's answer appears.

  A REPLAY FORWARDS NOTHING. `invoke!` answers a repeated tap with
  the first one's outcome and says so in `:replayed?`; a forward
  behind that answer would be a second call on the outside for one
  person's one yes, which is the whole thing this kind exists to
  prevent."
  [eng rdef action out]
  (if (and (= :held_call (:kind rdef))
           (= :allow action)
           (map? out)
           (:transition out)
           (nil? (:replayed? out))
           (= :allowed (:state (:row out))))
    (let [sink (atom {})]
      (try
        (forward! eng (:row out) sink)
        (catch Exception e
          (warn! "the forward of held call " (:id (:row out)) " failed ("
                 (ex-message e) ")")))
      ;; HC3 (ticket a052edca): an invite's sign-in link rides this
      ;; answer alone, the allowing person's; no row keeps it. A held
      ;; peer create's pairing code rides it the same way, as :answer
      ;; (ticket 41162284), which the router answers beside the row
      (let [{:keys [invite-link answer]} @sink]
        (cond-> out
          invite-link (assoc :invite-link invite-link)
          answer (assoc :answer answer))))
    out))

;; ── the notifier (bead waymark-fp62.10.3) ───────────────────────────
;;
;; The engine tells a person that something waits, through an
;; mcp_server power it holds itself. A `notifier` row names a server, a
;; tool on it, an input template and the transitions it hears (`on`). A
;; durable log consumer (`server/consumers`: a named cursor,
;; at-least-once, park on throw, seeded at registration so history is
;; not replayed) renders the template from the moved row and calls the
;; tool AS THE ENGINE, through `mcp-servers/call!`, which never passes
;; the power door's `invoke-for`: the notice's own send does not hold
;; (R-5, this file's R-10). The text always carries the link to the
;; row; the decision is a door on the row, never a reply in the chat
;; (R-3). A failed send is counted on the notifier row and never stops
;; the transition (R-2). The counts are written in place, not through
;; a door, so a notifier never tells about its own tally. Nothing here
;; re-throws: a throwing consumer parks its cursor for every notice.
;; It lives beside the held call, the first thing it tells.

(def notifier-consumer
  "The old single cursor's name in waymark10_cursors (consumer:notifier).
  The engine hears the log through the `tell` family now; this cursor
  seeds each of its members (E-5.6), and a test drains it directly."
  :notifier)

(g/defguard a-person-tells
  {:reads [:principal]
   :open "No door opens a notifier to an agent on its own: the person who is told creates and restates it, in person or through a tool the person is signed in to."
   :explain "A notifier is a person's row: a person creates it, restates it, pauses, resumes and retires it. An agent does not choose what a person hears."}
  [_row _inp ctx]
  (let [{:keys [type acts-for]} (:principal ctx)]
    (if (or (= :human type)
            (= :system type)
            (and (= :agent type) (not (str/blank? (str acts-for)))))
      (t/allow)
      (t/deny))))

(def ^:private notifier-on-entry
  [:map
   [:kind {:x-display {:label "Kind"
                       :help "The kind whose transitions this entry hears, e.g. held_call or seat."}}
    [:string {:min 1 :max 64}]]
   [:actions {:optional true
              :x-display {:label "Actions"
                          :help "The actions it hears on that kind, e.g. create or mark_halted. Empty or omitted hears every action."}}
    [:maybe [:vector [:string {:min 1 :max 64}]]]]])

(def ^:private notifier-person-fields
  [[:name {:x-display {:label "Name"
                       :help "What a person calls this notifier."}}
    [:string {:min 1 :max 120}]]
   [:server {:kind :mcp_server
             :x-display {:label "The server"
                         :help "The mcp_server row whose client makes the send."}}
    :waymark/ref]
   [:tool {:x-display {:label "Tool"
                       :help "The tool the engine calls, prefixed with the server's name (tgrambot__send_message) or bare (send_message)."}}
    [:string {:min 1 :max 200}]]
   [:input_template {:x-display {:label "Input"
                                 :help "The tool's arguments. A string value may carry {kind}, {id}, {action}, {summary}, {caller}, {why}, {link} and {expires_at}; the engine fills them from the moved row. The text always carries the link."
                                 :spelled-by-hand "The tool's own arguments as JSON, e.g. {\"chat_id\": \"42\", \"text\": \"{summary} {link}\"}"}}
    [:map-of :keyword :any]]
   [:on {:x-display {:label "Hears"
                     :help "The transitions that send a notice: {kind, actions}."}}
    [:vector notifier-on-entry]]
   [:audience {:x-display {:label "Who is told"
                           :help "The member's principal id. A transition this member made sends nothing."}}
    [:string {:min 1 :max 200}]]
   [:link_base {:optional true
                :x-display {:label "Address"
                            :help "The instance's address, e.g. https://work.example.org. The link is this address and the row's path; without it the link is the path alone."}}
    [:maybe [:string {:max 500}]]]])

(def ^:private notifier-engine-fields
  [[:sent {:optional true :x-display {:label "Sent" :raw true}}
    [:maybe :int]]
   [:failed {:optional true :x-display {:label "Failed" :raw true}}
    [:maybe :int]]
   [:held {:optional true :x-display {:label "Held for quiet hours" :raw true}}
    [:maybe :int]]
   [:last_error {:optional true :x-display {:label "Last error" :raw true}}
    [:maybe [:string {:max 500}]]]])

(def ^:private notifier-restate-input
  (into [:map] (map (fn [[k props schema]]
                      [k (assoc props :optional true)
                       (if (and (vector? schema) (= :maybe (first schema)))
                         schema
                         [:maybe schema])])
                    notifier-person-fields)))

(defhandler restate-notifier [row inp _ctx]
  (update row :data merge
          (into {} (remove (comp nil? val))
                (select-keys inp (map first notifier-person-fields)))))

;; THE SERVER IT NAMES STILL SERVES (ticket 5bd3ed13). A restate may move
;; the notifier to another server, and a retired one would take every
;; send with it in silence: the notifier would count failures nobody
;; reads.

(defguard the-server-is-not-retired
  (refuse "The server named is retired or gone, so nothing would be sent through it. Restore it, or name a server that is not retired.")
  '(or (not (is-set (input :server)))
       (and (is-set (follow (input :server) :id))
            (not= (follow (input :server) :state) "retired")))
  {:remedies [:mcp_server/restore]
   :errors {:server "not a server that is still serving"}})

(def ^:private a-notifier
  {:name "Colton's phone"
   :server "srv-1"
   :tool "send_message"
   :input_template {:text "{summary} {link}"}
   :on [{:kind "held_call"}]
   :audience "colton"})

(defscenario a-notifier-is-not-moved-to-a-retired-server
  "A retired server sends nothing, so a notifier restated onto one
   would go quiet. The door refuses it and names the restore."
  {:kind    :notifier
   :attempt :restate
   :given   [{:kind :mcp_server :handle :gone :state :retired
              :data {:name "oldbot_{{run}}" :transport "http"
                     :url "http://127.0.0.1:8100/mcp/"}}]
   :row     {:state :active :data a-notifier}
   :input   {:server "{given/gone}"}
   :as      {:id "colton" :type :human}
   :expect  {:refused :the-server-is-not-retired
             :because "retired or gone"
             :remedies [:mcp_server/restore]}})

(defscenario a-notifier-is-moved-to-a-live-server
  "And onto a server that serves, the restate is one tap."
  {:kind    :notifier
   :attempt :restate
   :given   [{:kind :mcp_server :handle :live :state :live
              :data {:name "newbot_{{run}}" :transport "http"
                     :url "http://127.0.0.1:8101/mcp/"}}]
   :row     {:state :active :data a-notifier}
   :input   {:server "{given/live}"}
   :as      {:id "colton" :type :human}
   :expect  {:allowed true}})

(defresource notifier
  {:kind :notifier
   :plural "notifiers"
   :purpose purposes/notifier
   :nav :system
   :states [:active :paused :retired]
   :initial :active
   :terminal #{:retired}
   :summary "{data.name} · {data.tool} · {state}"
   :label-template "{data.name}"
   :schema (into [:map] (concat notifier-person-fields notifier-engine-fields))
   :create-schema (into [:map] notifier-person-fields)
   :filterable {:state #{:eq :in}}
   :sortable {:fields [:created_at] :default "-created_at"}
   :create-guards [a-person-tells hears-no-kind-of-a-peer]
   :actions
   {:restate
    {:from #{:active :paused} :to :same
     :input notifier-restate-input
     :guards [a-person-tells the-server-is-not-retired hears-no-kind-of-a-peer]
     :edit {:prefill [:name :server :tool :input_template :on :audience :link_base]}
     :safety {:idempotent true :reversible true :confirm false}
     :handler restate-notifier
     :display {:label "Restate" :style :primary :order 1
               :description "State the server, the tool, the template, what it hears or who is told again"}}
    :pause
    {:from #{:active} :to :paused
     :guards [a-person-tells]
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Pause" :order 2
               :description "Send nothing until a person resumes it; what moves meanwhile is not told later"}}
    :resume
    {:from #{:paused} :to :active
     :guards [a-person-tells]
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Resume" :style :primary :order 1
               :description "Send again, from the next transition on"}}
    :retire
    {:from #{:active :paused} :to :retired
     :guards [a-person-tells]
     :safety {:idempotent true :reversible false :confirm true
              :consequence "This notifier sends nothing again; a person creates a new one to be told again."}
     :display {:label "Retire" :style :danger :order 9}}}
   :scenarios [a-notifier-is-not-moved-to-a-retired-server
               a-notifier-is-moved-to-a-live-server]
   :deviations
   ["R-1 names `audience` a member ref. It is the member's principal id, the grant's own spelling of an audience, because R-4 compares it with the transition's actor and the actor is a principal id."
    "R-3 names the link to the row. This engine has no absolute address of its own, so the row carries `link_base`, and the link is the UI's page for the row at that address, `<link_base>/#/api/<plural>/<id>` — never the row's raw JSON."
    "R-2 counts sent and failed on the row. The counts are written in place, not through a door: a door per send would be a transition per notice, and a notifier on its own kind would tell about its own tally."]})

(defn- serves-kind? [eng kind] (contains? (inv/resources eng) kind))

(defn- stored-row [eng kind id]
  (when (and id (serves-kind? eng kind))
    (store/with-tx (:storage eng)
      (fn [tx] (store/load-row (:storage eng) tx kind (str id) {})))))

(defn- actor-id [actor]
  (str (if (map? actor) (:id actor) actor)))

(defn notice-link
  "The UI's page for the moved row at the notifier's `link_base`,
  `<link_base>/#/api/<plural>/<id>`: the same hash route `ui-link`
  builds, so a notice never links to the row's raw JSON."
  [eng notifier-row t]
  (let [plural (:plural (get (inv/resources eng) (:kind t)))
        base (str/replace (str (get-in notifier-row [:data :link_base])) #"/+$" "")]
    (str base "/#/api/" plural "/" (:resource-id t))))

(defn ui-link
  "The UI's page for one row, `<public origin>/#/api/<plural>/<id>`
  (the hash route the approve handoff already hands a person), from
  the engine's configured public origin, [:services :transcripts
  :public-origin]. nil when none is configured or the kind is not
  served, and the notice falls back to `notice-link`."
  [eng kind id]
  (let [origin (some-> (get-in eng [:services :transcripts :public-origin])
                       str (str/replace #"/+$" "") not-empty)
        plural (:plural (get (inv/resources eng) (keyword (name kind))))]
    (when (and origin plural (some? id))
      (str origin "/#/api/" plural "/" id))))

(defn- fill-notice [s values]
  (str/replace (str s) #"\{(kind|id|action|summary|caller|why|link|expires_at)\}"
               (fn [[_ k]] (str (get values (keyword k) "")))))

(defn render-notice
  "The notifier's input template, filled from the transition and the
  moved row. R-3: when no string value carries the link, the link is
  appended to `text`."
  [template values]
  (let [out (walk/postwalk #(if (string? %) (fill-notice % values) %) (or template {}))
        link (str (:link values))
        carries? (some #(and (string? %) (str/includes? % link)) (vals out))]
    (if carries?
      out
      (update out :text #(str/trim (str % "\n" link))))))

(defn- notice-values [eng notifier-row t]
  (let [row (stored-row eng (:kind t) (:resource-id t))
        data (:data row)]
    {:kind (name (:kind t))
     :id (str (:resource-id t))
     :action (some-> (:action t) name)
     :summary (or (:summary t) (:summary row) "")
     :caller (or (some-> (:caller data) str not-empty) (actor-id (:actor t)))
     :why (or (:why data) "")
     :expires_at (or (:expires_at data) "")
     :link (or (ui-link eng (:kind t) (:resource-id t))
               (notice-link eng notifier-row t))}))

(defn- active-rows [eng kind]
  (if-some [rd (get (inv/resources eng) kind)]
    (let [st (:storage eng)]
      (->> (store/with-tx st
             (fn [tx] (store/query-rows st tx kind {} {:limit 1000})))
           (map #(inv/decode-row rd %))
           (filter #(= :active (:state %)))
           vec))
    []))

(defn- active-notifiers [eng] (active-rows eng :notifier))

(defn hears?
  "Does this notifier's `on` name the transition (`listen/matches?`)?"
  [notifier-row t]
  (boolean
   (some #(listen/matches? nil (listen/from-notifier-on %) t nil)
         (get-in notifier-row [:data :on]))))

(defn- notifier-tool [eng notifier-row]
  (let [tool (str (get-in notifier-row [:data :tool]))]
    (if (str/includes? tool "__")
      tool
      (str (get-in (stored-row eng :mcp_server (get-in notifier-row [:data :server]))
                   [:data :name])
           "__" tool))))

(defn- tally-row!
  "Count one outcome on a notifier or a notice rule row, in place."
  [eng kind id outcome error]
  (let [st (:storage eng)]
    (store/with-tx st
      (fn [tx]
        (when-some [row (store/load-row st tx kind (str id)
                                        {:for-update true})]
          (store/maintain! :counter
           st tx kind (str id)
           (cond-> (update (:data row) outcome (fnil inc 0))
             error (assoc :last_error (let [s (str error)]
                                        (subs s 0 (min 500 (count s))))))
           (:next-flip-at row)))))))

(defn- tally!
  "Count one send on the notifier row, in place."
  [eng notifier-id outcome error]
  (tally-row! eng :notifier notifier-id outcome error))

;; ── quiet hours (docs/spec-addressed-notice.md :quiet) ──────────────
;;
;; A member's `notify.quiet {from, to, zone}` is a daily window of local
;; times. A notice addressed to that member inside it — a notifier's
;; audience, or a notice rule's addressee — is not sent: its summary and
;; link land on the member row's `quiet_held`, in place, and the notice
;; is counted `held`. The clock sweep sends one digest through the
;; member's own `notify` once the window has closed; the held lines are
;; taken off the row under its lock first, so a digest goes out once.
;; A digest that does not go out puts its lines back and is counted on
;; the member row (`quiet_digest_failed`, `quiet_digest_error`), so the
;; next sweep sends them again.

(def ^:private quiet-held-cap
  "How many held lines one member keeps; the oldest are dropped first."
  100)

(defn- local-time [s]
  (try (LocalTime/parse (str/trim (str s))) (catch Exception _ nil)))

(defn quiet?
  "Is `now` inside the window this `notify` map's `quiet` names? `from`
  and `to` are local times (HH:mm) in `zone`, UTC when empty; a window
  whose `from` comes after its `to` spans midnight. A window that does
  not parse is never quiet."
  [notify ^Instant now]
  (let [{:keys [from to zone]} (:quiet notify)
        ^LocalTime from (local-time from)
        ^LocalTime to (local-time to)
        ^ZoneId zone (try (ZoneId/of (or (some-> zone str str/trim not-empty) "UTC"))
                          (catch Exception _ nil))]
    (boolean
     (when (and from to zone now (not= from to))
       (let [t (.toLocalTime (.atZone now zone))
             after-from? (not (.isBefore t from))
             before-to? (.isBefore t to)]
         (if (.isBefore from to)
           (and after-from? before-to?)
           (or after-from? before-to?)))))))

(defn- now-of ^Instant [eng] ((:now-fn eng)))

(defn- hold-quiet!
  "Keep one notice's summary and link on the member row, in place, for
  the digest."
  [eng member-id {:keys [summary link]}]
  (let [st (:storage eng)
        id (str member-id)]
    (store/with-tx st
      (fn [tx]
        (when-some [raw (store/load-row st tx :member id {:for-update true})]
          (store/maintain! :append
           st tx :member id
           (update (:data raw) :quiet_held
                   #(vec (take-last quiet-held-cap
                                    (conj (vec %) {:summary (str summary)
                                                   :link (str link)}))))
           (:next-flip-at raw)))))))

(defn- quiet-member
  "The member a notifier's audience names — bound by `subject`, or by
  row id — when that member's quiet hours hold now; nil otherwise."
  [eng audience]
  (let [a (some-> audience str not-empty)
        rd (get (inv/resources eng) :member)
        st (:storage eng)]
    (when (and a rd)
      (let [raw (or (first (store/with-tx st
                             (fn [tx] (store/query-rows st tx :member
                                                        {:subject a} {:limit 1}))))
                    (try (stored-row eng :member a) (catch Exception _ nil)))
            m (some->> raw (inv/decode-row rd))]
        (when (quiet? (get-in m [:data :notify]) (now-of eng))
          m)))))

(defn- notify!
  "One notice: the rendered input, through the server's tool, as the
  engine; held instead while the audience's quiet hours hold.
  → :sent, :held or :failed; never throws."
  [eng notifier-row t]
  (try
    (let [values (notice-values eng notifier-row t)]
      (if-some [member (quiet-member eng (get-in notifier-row [:data :audience]))]
        (do (hold-quiet! eng (:id member) values)
            (tally! eng (:id notifier-row) :held nil)
            :held)
        (let [args (render-notice (get-in notifier-row [:data :input_template]) values)
              answer (servers/call! eng (notifier-tool eng notifier-row) args)]
          (if (:isError answer)
            (let [msg (or (some-> answer :content first :text) "the tool answered an error")]
              (tally! eng (:id notifier-row) :failed msg)
              :failed)
            (do (tally! eng (:id notifier-row) :sent nil)
                :sent)))))
    (catch Exception e
      (warn! "notifier " (get-in notifier-row [:data :name]) " could not send for "
             "transition " (:id t) " — " (ex-message e))
      (try (tally! eng (:id notifier-row) :failed (or (ex-message e) (str e)))
           (catch Exception _ nil))
      :failed)))

(defn- notice-one!
  "One notifier's notice of `t`, unless the audience moved it (R-4)."
  [eng n t]
  (when (not= (actor-id (:actor t)) (str (get-in n [:data :audience])))
    (notify! eng n t)))

(defn notice-transition!
  "One transition → one notice per active notifier that hears it, or
  nothing. A transition whose actor is the notifier's audience sends
  nothing (R-4). Never throws."
  [eng t]
  (try
    (doseq [n (active-notifiers eng)
            :when (hears? n t)]
      (notice-one! eng n t))
    (catch Exception e
      (warn! "transition " (:id t) " could not be noticed — " (ex-message e))
      nil))
  nil)

;; ── the addressed notice (docs/spec-addressed-notice.md) ───────────
;;
;; A notifier tells the one person its own row names. A `notice_rule`
;; tells whoever a ref field on the MOVED row names: the rule says who
;; (`address.field`, a ref to member on the kind it hears), the member
;; says how (`member.notify`: the notifier that carries the send and
;; the tool's own input for that person, e.g. a chat_id). The rule's
;; own `notifier` renders the text and gives the link. It rides the
;; notifier's consumer, so its delivery is the notifier's: one cursor,
;; at-least-once, never throws. An empty ref, a member with no
;; `notify` and a failed send are counted on the rule, in place; the
;; actor who caused the transition is told nothing.
;;
;; The address may walk one more hop: `{field: "plan_id", then:
;; "member"}` reads the moved row's `plan_id`, loads the row it names
;; and reads that row's `member`. The wall judges every hop; the send
;; resolves the chain at send time, and an empty hop is unaddressed.
;;
;; The engine declares rules of its own (`engine-rules`): the same
;; `when` and `address`, with no row and no notifier. The addressed
;; member's own notifier makes the text and carries the send, and sent,
;; failed and held are counted on that notifier, since there is no rule
;; row to count on. `says` names the field on the moved row whose
;; sentence is the notice's line.
;;
;; The rule's create and restate walls (address-names-a-member,
;; at-names-a-datetime, fact-names-a-derived-fact) live in
;; waymark10.server.held-calls.notice-rule-guards.

(def ^:private notice-rule-when
  [:map
   [:action {:optional true
             :x-display {:label "Action"
                         :help "The action that moved the row, e.g. queue. Empty matches every action."}}
    [:maybe [:string {:min 1 :max 64}]]]
   [:from_state {:optional true
                 :x-display {:label "From state"
                             :help "The state the row left. Empty matches every state."}}
    [:maybe [:string {:min 1 :max 64}]]]
   [:to_state {:optional true
               :x-display {:label "To state"
                           :help "The state the row entered, e.g. active. Empty matches every state."}}
    [:maybe [:string {:min 1 :max 64}]]]
   [:fact {:optional true
           :x-display {:label "Fact"
                       :help "A derived fact of the kind, e.g. over_quote. When set, the rule hears no transition: it tells once each time the maintainer stores that fact turning true."}}
    [:maybe [:string {:min 1 :max 64}]]]
   [:becomes {:optional true
              :x-display {:label "Becomes"
                          :help "The value the fact turns to. Only true is heard; empty means true."}}
    [:maybe :boolean]]])

(def ^:private notice-rule-person-fields
  [[:name {:x-display {:label "Name"
                       :help "What a person calls this rule."}}
    [:string {:min 1 :max 120}]]
   [:kind {:x-display {:label "Kind"
                       :help "The kind whose transitions this rule hears, e.g. chore."}}
    [:string {:min 1 :max 64}]]
   [:when {:optional true
           :x-display {:label "When"
                       :help "The transition that sends a notice: equality on action, from_state and to_state. Or a derived fact turning true: {\"fact\": \"over_quote\", \"becomes\": true}. Omitted hears every transition of the kind."}}
    [:maybe notice-rule-when]]
   [:at {:optional true
         :x-display {:label "At"
                     :help "A datetime field on the row, e.g. {\"field\": \"starts_at\"}. When set, the rule hears no transition: it tells once when that instant arrives, while the row stands in the `when` to_state."}}
    [:maybe
     [:map
      [:field {:x-display {:label "Field"
                           :help "A datetime field of the kind."}}
       [:string {:min 1 :max 64}]]]]]
   [:address {:x-display {:label "Who is told"
                          :help "The ref field on the moved row that names the member, e.g. {\"field\": \"assignee\"}, or a ref and the field on its row that does, e.g. {\"field\": \"plan_id\", \"then\": \"member\"}."}}
    [:map
     [:field {:x-display {:label "Field"
                          :help "A ref field of the kind whose target is member, or, with then, whose target carries the member."}}
      [:string {:min 1 :max 64}]]
     [:then {:optional true
             :x-display {:label "Then"
                         :help "A ref field, on the row field names, whose target is member. Empty: field itself names the member."}}
      [:maybe [:string {:min 1 :max 64}]]]]]
   [:notifier {:kind :notifier
               :x-display {:label "Notifier"
                           :help "The notifier whose input template and address make the text and the link. The member's own notifier carries the send when the member names one."}}
    :waymark/ref]])

(def ^:private notice-rule-engine-fields
  [[:sent {:optional true :x-display {:label "Sent" :raw true}}
    [:maybe :int]]
   [:failed {:optional true :x-display {:label "Failed" :raw true}}
    [:maybe :int]]
   [:skipped {:optional true :x-display {:label "Skipped: no way to reach them" :raw true}}
    [:maybe :int]]
   [:unaddressed {:optional true :x-display {:label "Unaddressed" :raw true}}
    [:maybe :int]]
   [:held {:optional true :x-display {:label "Held for quiet hours" :raw true}}
    [:maybe :int]]
   [:last_error {:optional true :x-display {:label "Last error" :raw true}}
    [:maybe [:string {:max 500}]]]
   [:told {:optional true :x-display {:label "Told at their instants" :raw true}}
    [:maybe [:vector :string]]]])

(def ^:private notice-rule-restate-input
  (into [:map] (map (fn [[k props s]]
                      [k (assoc props :optional true)
                       (if (and (vector? s) (= :maybe (first s)))
                         s
                         [:maybe s])])
                    notice-rule-person-fields)))

(defhandler restate-notice-rule [row inp _ctx]
  (update row :data merge
          (into {} (remove (comp nil? val))
                (select-keys inp (map first notice-rule-person-fields)))))

;; THE NOTIFIER IT NAMES STILL SENDS (ticket 5bd3ed13). A retired
;; notifier sends nothing again, so a rule restated onto one would tell
;; nobody and say nothing about it.

(defguard the-notifier-is-not-retired
  (refuse "The notifier named is retired or gone, and a retired notifier sends nothing again. Name a notifier that is not retired.")
  '(or (not (is-set (input :notifier)))
       (and (is-set (follow (input :notifier) :id))
            (not= (follow (input :notifier) :state) "retired")))
  {:open "A retired notifier stays retired; a person creates a new one, and the rule names that."
   :errors {:notifier "not a notifier that still sends"}})

(defscenario a-rule-is-not-moved-to-a-retired-notifier
  "A rule restated onto a retired notifier would tell nobody. The door
   refuses it."
  {:kind    :notice_rule
   :attempt :restate
   :given   [{:kind :mcp_server :handle :srv :state :live
              :data {:name "tellbot_{{run}}" :transport "http"
                     :url "http://127.0.0.1:8102/mcp/"}}
             {:kind :notifier :handle :tired :state :retired
              :data (assoc a-notifier :server "{given/srv}")}]
   :row     {:state :active
             :data {:name "Tell the asker"
                    :kind "scheduled_action"
                    :when {:to_state "done"}
                    :address {:field "tell_done"}
                    :notifier "{given/tired}"}}
   :input   {:notifier "{given/tired}"}
   :as      {:id "colton" :type :human}
   :expect  {:refused :the-notifier-is-not-retired
             :because "retired or gone"}})

(defresource notice-rule
  {:kind :notice_rule
   :plural "notice_rules"
   :purpose purposes/notice-rule
   :nav :system
   :states [:active :paused :retired]
   :initial :active
   :terminal #{:retired}
   :summary "{data.name} · {data.kind} · {state}"
   :label-template "{data.name}"
   :schema (into [:map] (concat notice-rule-person-fields notice-rule-engine-fields))
   :create-schema (into [:map] notice-rule-person-fields)
   :filterable {:state #{:eq :in}}
   :sortable {:fields [:created_at] :default "-created_at"}
   :create-guards [a-person-tells address-names-a-member at-names-a-datetime
                   fact-names-a-derived-fact]
   :actions
   {:restate
    {:from #{:active :paused} :to :same
     :input notice-rule-restate-input
     :guards [a-person-tells address-names-a-member at-names-a-datetime
              fact-names-a-derived-fact the-notifier-is-not-retired]
     :edit {:prefill [:name :kind :when :at :address :notifier]}
     :safety {:idempotent true :reversible true :confirm false}
     :handler restate-notice-rule
     :display {:label "Restate" :style :primary :order 1
               :description "State the kind, the transition, the field that names who is told or the notifier again"}}
    :pause
    {:from #{:active} :to :paused
     :guards [a-person-tells]
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Pause" :order 2
               :description "Tell nobody until a person resumes it; what moves meanwhile is not told later"}}
    :resume
    {:from #{:paused} :to :active
     :guards [a-person-tells]
     :safety {:idempotent true :reversible true :confirm false}
     :display {:label "Resume" :style :primary :order 1
               :description "Tell again, from the next transition on"}}
    :retire
    {:from #{:active :paused} :to :retired
     :guards [a-person-tells]
     :safety {:idempotent true :reversible false :confirm true
              :consequence "This rule tells nobody again; a person creates a new one to tell again."}
     :display {:label "Retire" :style :danger :order 9}}}
   :scenarios [a-rule-is-not-moved-to-a-retired-notifier]
   :deviations
   ["R-1 says a rule naming a non-ref or non-member field fails assembly. A rule is a row a person writes, not a declaration, so the check is the create and restate wall `address-names-a-member`, which refuses with the sentence."
    "R-2 names `member.notify.notifier` a ref. It is the notifier row's id as a string: a ref inside a nested map is not a ref the framework resolves, so an id that names no notifier falls back to the rule's own notifier at send time."]})

(defn- decoded-row [eng kind id]
  (when-some [rd (get (inv/resources eng) kind)]
    (some->> (stored-row eng kind id) (inv/decode-row rd))))

(defn- addressee-of
  "The member id an address path names from the moved row, read hop by
  hop at send time; nil where a hop is empty or names no row."
  [eng kind row hops]
  (loop [kind kind, row row, [h & more] hops]
    (let [v (some-> (get-in row [:data (keyword h)]) str not-empty)]
      (if (or (nil? v) (empty? more))
        v
        (let [next-kind (some-> (get (inv/resources eng) kind)
                                (ref-named h) :kind keyword)]
          (recur next-kind (when next-kind (decoded-row eng next-kind v)) more))))))

(defn rule-matches?
  "Does this notice rule's kind and `when` name the transition?
  Equality only; an empty entry matches anything (`listen/matches?`)."
  [rule t]
  (listen/matches? nil (listen/from-notice-rule (:data rule)) t nil))

(defn- address!
  "One addressed notice: the member the rule's field names, reached the
  way the member's `notify` says, with the rule's notifier's text.
  → [outcome error carrier], the outcome :sent, :held, :failed,
  :skipped, :unaddressed or :self, and the carrier the id of the
  notifier a send went through. Counts nothing; never throws."
  [eng rule t]
  (let [count! (fn [outcome error] [outcome error])]
    (try
      (let [row (decoded-row eng (:kind t) (:resource-id t))
            addressee (addressee-of eng (keyword (name (:kind t))) row
                                    (address-path (get-in rule [:data :address])))
            member (when addressee (decoded-row eng :member addressee))
            notify (get-in member [:data :notify])
            own (some->> (:notifier notify) str not-empty
                         (decoded-row eng :notifier))
            ;; a rule the engine declares names no notifier: the
            ;; member's own makes the text
            texter (if-some [named (some-> (get-in rule [:data :notifier])
                                           str not-empty)]
                     (decoded-row eng :notifier named)
                     own)
            carrier (or own texter)
            ;; `says`: the moved row's own sentence is the line
            said (some->> (get-in rule [:data :says]) str not-empty keyword
                          (conj [:data]) (get-in row) str not-empty)
            values (fn []
                     (cond-> (notice-values eng texter t)
                       said (assoc :summary said)))
            ;; a held call's birth is the engine's hand: the person
            ;; who caused it is the row's `caller`
            causers (cond-> #{(actor-id (:actor t))}
                      (some-> (get-in row [:data :caller]) str not-empty)
                      (conj (str (get-in row [:data :caller]))))
            subject (some-> (get-in member [:data :subject]) str)]
        (cond
          (nil? addressee) (count! :unaddressed nil)
          (or (contains? causers addressee)
              (contains? causers subject)) [:self nil]
          (or (nil? member) (empty? notify)) (count! :skipped nil)
          (nil? texter) (count! :failed "the rule's notifier is gone")
          (quiet? notify (now-of eng))
          (do (hold-quiet! eng (:id member) (values))
              [:held nil (:id carrier)])
          :else
          (let [args (merge (render-notice (get-in texter [:data :input_template])
                                           (values))
                            (:input notify))
                answer (servers/call! eng (notifier-tool eng carrier) args)]
            (if (:isError answer)
              [:failed (or (some-> answer :content first :text)
                           "the tool answered an error")
               (:id carrier)]
              [:sent nil (:id carrier)]))))
      (catch Exception e
        (warn! "notice rule " (get-in rule [:data :name]) " could not tell for "
               "transition " (:id t) " — " (ex-message e))
        (count! :failed (or (ex-message e) (str e)))))))

(defn- tell!
  "One addressed notice, counted on the rule in place. A rule the
  engine declares has no row, and the notifier that carried it counts.
  → :sent, :held, :failed, :skipped, :unaddressed or :self; never throws."
  [eng rule t]
  (let [[outcome error carrier] (address! eng rule t)]
    (cond
      (= :self outcome) :self

      (nil? (:id rule))
      (do (when (and carrier (#{:sent :failed :held} outcome))
            (try (tally! eng carrier outcome error)
                 (catch Exception _ nil)))
          outcome)

      :else
      (try (tally-row! eng :notice_rule (:id rule) outcome error)
           outcome
           (catch Exception _ :failed)))))

(defn- at-field [rule]
  (some-> (get-in rule [:data :at :field]) str not-empty keyword))

(defn- fact-field [rule]
  (some-> (get-in rule [:data :when :fact]) str not-empty keyword))

(def engine-rules
  "The notice rules the engine declares itself, by the kind they hear.
  A scheduled action's three endings (docs/spec-scheduled-actions.md
  R-6.1): each addresses the ref the birth stamped, as `tell` allowed,
  and says the sentence the run kept. `cancelled` has no rule: the
  person did it. A measure reading's `missed` (docs/spec-measures.md
  §4) addresses the person seat's person the sweep stamped, and says
  the miss sentence; a model seat is woken on it instead (wakes)."
  {:scheduled_action
   [{:name "A scheduled action ran"
     :when {:to_state "done"}
     :address {:field "tell_done"}
     :says "outcome_why"}
    {:name "A scheduled action was skipped"
     :when {:to_state "skipped"}
     :address {:field "tell_problem"}
     :says "outcome_why"}
    {:name "A scheduled action failed"
     :when {:to_state "failed"}
     :address {:field "tell_problem"}
     :says "outcome_why"}]
   :measure_reading
   [{:name "A measure missed its goal"
     :when {:action "missed"}
     :address {:field "tell_member"}
     :says "told"}]
   ;; a live runner link whose runner is first found signed out of its
   ;; door (ticket d4764218): its owner is pushed the note, once
   :runner_link
   [{:name "A runner link's runner is signed out"
     :when {:action "sign_out"}
     :address {:field "owner"}
     :says "note"}]})

(defn- declared-rules
  "The engine's own rules for the moved kind, in a rule row's shape and
  with no id."
  [t]
  (let [k (keyword (name (:kind t)))]
    (mapv (fn [r] {:data (assoc r :kind (name k))})
          (get engine-rules k))))

(defn- transition-rule?
  "Does the rule hear transitions? A rule with `at` hears a time, and
  one with `when.fact` a fact."
  [r]
  (and (nil? (at-field r)) (nil? (fact-field r))))

(defn notice-rules-transition!
  "One transition → one addressed notice per active notice rule that
  matches it, the rows and then the rules the engine declares. A rule
  with `at` hears no transition; the sweep below tells it. A rule with
  `when.fact` hears none either; `notice-rules-facts!` tells it. Never
  throws."
  [eng t]
  (try
    (doseq [r (concat (active-rows eng :notice_rule) (declared-rules t))
            :when (transition-rule? r)
            :when (rule-matches? r t)]
      (tell! eng r t))
    (catch Exception e
      (warn! "transition " (:id t) " could not be addressed — " (ex-message e))
      nil))
  nil)

(defn notice-rules-facts!
  "A row's derived facts, as the maintainer stored them → one addressed
  notice per active rule of the kind whose `when.fact` turned true: not
  true in `before`, true in `after`. A fact turning false, or staying
  as it was, tells nobody. The maintainer calls it once its write has
  committed (docs/spec-measures.md §6). → how many rules it told;
  never throws."
  [eng kind id before after]
  (try
    (let [k (keyword (name kind))
          turned? (fn [f] (and (true? (get after f)) (not (true? (get before f)))))]
      (if-not (some turned? (keys after))
        0
        (let [t {:id (str "fact " (name k) " " id)
                 :kind k :resource-id (str id) :actor "maintainer"}
              rules (filterv (fn [r]
                               (let [f (fact-field r)]
                                 (and f
                                      (= (name k) (str (get-in r [:data :kind])))
                                      (not (false? (get-in r [:data :when :becomes])))
                                      (turned? f))))
                             (active-rows eng :notice_rule))]
          (doseq [r rules] (tell! eng r t))
          (count rules))))
    (catch Exception e
      (warn! "the derived facts of " (name kind) " " id
             " could not be addressed — " (ex-message e))
      0)))

;; ── the timed notice ────────────────────────────────────────────────
;;
;; A rule with `at {field}` tells once when the instant its row's field
;; names arrives, while the row stands in the rule's `when.to_state`.
;; The maintainer's clock sweep runs the pass (late by up to one sweep
;; interval). Each mark, keyed (rule, row, instant), is claimed under
;; the rule row's lock in one short transaction before its send, and
;; the send and its count follow outside that lock, so a slow tool call
;; never holds the rule's tallies and a restart between sweeps neither
;; loses a notice nor doubles one (a crash mid-send loses at most the
;; claims in flight, never tells twice). Editing the field
;; makes a new instant, and a new instant tells; a row that leaves the
;; state before its instant never matches.

(def ^:private told-cap
  "How many marks one rule keeps for rows no longer due, the oldest
  dropped first. A mark that still names a due row is always kept, so
  a due set past this cap is never told twice."
  1000)

(defn- told-mark [row-id at]
  (str row-id " " at))

(defn- due-rows
  "[row instant] for each row of the rule's kind in its `when.to_state`
  whose `at` instant is at or before now — filtered on that field and
  read a page of sweep-cap at a time, so no due row waits on the cap."
  [eng rule ^Instant now]
  (let [kind (keyword (str (get-in rule [:data :kind])))
        field (at-field rule)
        state (some-> (get-in rule [:data :when :to_state]) str not-empty)]
    (if-some [rd (get (inv/resources eng) kind)]
      (let [st (:storage eng)
            conds (cond-> [{:target :data :field field :cast "timestamptz"
                            :op :<= :value (str now)}]
                    state (conj {:target :state :op := :value state}))
            page (fn [offset]
                   (store/with-tx st
                     (fn [tx] (store/search-rows st tx kind conds
                                                 {:limit sweep-cap :offset offset}))))]
        (->> (loop [offset 0 acc []]
               (let [rows (page offset)
                     acc (into acc rows)]
                 (if (< (count rows) sweep-cap)
                   acc
                   (recur (+ offset sweep-cap) acc))))
             (map #(inv/decode-row rd %))
             (keep (fn [row]
                     (when-some [^Instant at (instant-of (get-in row [:data field]))]
                       (when (and (or (nil? state) (= state (name (:state row))))
                                  (not (.isAfter at now)))
                         [row at]))))
             vec))
      [])))

(defn- at-fault
  "Why the rule's `at` can never tell, judged as at-names-a-datetime
  judges it — or nil. A rule stored before that wall stood is judged
  here, on every sweep, and so is one whose kind is no longer served."
  [eng rule]
  (let [kind (str (get-in rule [:data :kind]))
        field (at-field rule)]
    (if-some [rd (get (inv/resources eng) (keyword kind))]
      (let [s (schema/field-schema (:schema rd) field)
            head (if (vector? s) (first s) s)
            why (cond (nil? s) "is not a field of that kind"
                      (not= :waymark/instant head) "is not a datetime, so it never tells")]
        (when why
          (str "at: " kind "." (name field) " " why)))
      (str "kind: " kind " is not a kind this engine serves, so it never tells"))))

(defn- note-at-fault!
  "Counts the fault once as failed and names it in last_error, under
  the rule's lock; the same fault on the next sweep changes nothing."
  [eng rule why]
  (let [st (:storage eng)
        id (str (:id rule))]
    (store/with-tx st
      (fn [tx]
        (when-some [raw (store/load-row st tx :notice_rule id {:for-update true})]
          (when (not= why (get-in raw [:data :last_error]))
            (store/maintain! :stamp
             st tx :notice_rule id
             (-> (:data raw)
                 (assoc :last_error why)
                 (update :failed (fnil inc 0)))
             (:next-flip-at raw))))))))

(defn- kept-marks
  "The marks a rule keeps: every one that names a row still due, and
  the last told-cap of the rest."
  [marks due]
  (let [live (set (map (fn [[row at]] (told-mark (:id row) at)) due))
        gone (remove live marks)]
    (into (vec (take-last told-cap gone)) (filter live marks))))

(defn- tell-due!
  "One rule's pass: each due row not yet told for its instant is claimed
  — its mark lands under the rule's lock, and the lock lets go — then
  told outside it; the counts land after in a second short lock.
  → how many were told."
  [eng rule now]
  (let [due (due-rows eng rule now)
        st (:storage eng)
        id (str (:id rule))
        kind (keyword (str (get-in rule [:data :kind])))]
    (if (empty? due)
      0
      (let [claimed
            (store/with-tx st
              (fn [tx]
                (when-some [raw (store/load-row st tx :notice_rule id {:for-update true})]
                  (let [told (set (get-in raw [:data :told]))
                        fresh (vec (remove (fn [[row at]] (told (told-mark (:id row) at))) due))]
                    (when (seq fresh)
                      (store/maintain! :stamp
                       st tx :notice_rule id
                       (update (:data raw) :told
                               #(kept-marks (into (vec %) (map (fn [[row at]] (told-mark (:id row) at)))
                                                  fresh)
                                            due))
                       (:next-flip-at raw)))
                    fresh))))
            outcomes (mapv (fn [[row at]]
                             (address! eng rule {:id (told-mark (:id row) at)
                                                 :kind kind
                                                 :resource-id (:id row)
                                                 :actor engine-actor}))
                           claimed)
            tally (fn [data [outcome error]]
                    (cond-> data
                      (not= :self outcome) (update outcome (fnil inc 0))
                      error (assoc :last_error (let [s (str error)]
                                                 (subs s 0 (min 500 (count s)))))))]
        (when (seq outcomes)
          (store/with-tx st
            (fn [tx]
              (when-some [raw (store/load-row st tx :notice_rule id {:for-update true})]
                (store/maintain! :counter st tx :notice_rule id
                                    (reduce tally (:data raw) outcomes)
                                    (:next-flip-at raw))))))
        (count claimed)))))

(defn- tell-at!
  "The pass, unless the rule's `at` can never tell: then the fault is
  reported on the rule instead. → how many were told."
  [eng rule now]
  (if-some [why (at-fault eng rule)]
    (do (note-at-fault! eng rule why) 0)
    (tell-due! eng rule now)))

(defn sweep-notice-instants!
  "One pass of the timed notice: every active rule with `at`, told for
  the rows whose instant has come. The maintainer's clock sweep runs
  it; tests call it directly. → how many were told; never throws."
  [eng]
  (try
    (let [now ((:now-fn eng))]
      (reduce (fn [n rule]
                (+ n (try (tell-at! eng rule now)
                          (catch Exception e
                            (warn! "notice rule " (get-in rule [:data :name])
                                   " could not tell at its instant — " (ex-message e))
                            0))))
              0
              (filter at-field (active-rows eng :notice_rule))))
    (catch Exception e
      (warn! "the timed notice sweep failed — " (ex-message e))
      0)))

(defn digest-text
  "The one message a closed window sends: a count, then each held
  notice on its own line with its link."
  [lines]
  (let [n (count lines)]
    (str/join "\n" (cons (str n (if (= 1 n) " notice" " notices") " while you were quiet:")
                         (map (fn [{:keys [summary link]}]
                                (str/trim (str "- " summary " " link)))
                              lines)))))

(defn- digest-failed!
  "A digest that did not go out: its lines go back on the member row
  ahead of any held since, and the failure is counted there, so the
  next sweep sends them again and a person can read why. → 0."
  [eng id held error]
  (warn! "member " id "'s digest did not go out — " error)
  (let [st (:storage eng)
        error (str error)]
    (store/with-tx st
      (fn [tx]
        (when-some [raw (store/load-row st tx :member id {:for-update true})]
          (store/maintain! :append
           st tx :member id
           (-> (:data raw)
               (update :quiet_held #(vec (take-last quiet-held-cap
                                                    (into (vec held) %))))
               (update :quiet_digest_failed (fnil inc 0))
               (assoc :quiet_digest_error (subs error 0 (min 500 (count error)))))
           (:next-flip-at raw))))))
  0)

(defn- no-carrier!
  "A member holding quiet-hours notices whose `notify` names no
  notifier, or one that is gone: that is not a failed send. The lines
  stay queued, nothing is counted and nothing is warned; the row is
  marked once, so the roster says \"no carrier\". → 0."
  [eng member]
  (let [st (:storage eng)
        id (str (:id member))]
    (when-not (= "no carrier" (get-in member [:data :quiet_digest_carrier]))
      (store/with-tx st
        (fn [tx]
          (when-some [raw (store/load-row st tx :member id {:for-update true})]
            (store/maintain! :stamp st tx :member id
                                (assoc (:data raw) :quiet_digest_carrier "no carrier")
                                (:next-flip-at raw))))))
    0))

(defn- digest!
  "One member's digest, once their window has closed: with a carrier
  in hand, the held lines are taken off the row under its lock, then
  sent outside it through the member's own `notify`, over the
  carrier's template. No carrier is not a failure: the lines stay
  (no-carrier!). A send that fails puts them back (digest-failed!).
  → 1 when a digest went out, else 0; never throws."
  [eng member now]
  (let [st (:storage eng)
        id (str (:id member))
        notify (get-in member [:data :notify])]
    (if (quiet? notify now)
      0
      (let [carrier (some->> (:notifier notify) str not-empty (decoded-row eng :notifier))
            held (when carrier
                   (store/with-tx st
                     (fn [tx]
                       (when-some [raw (store/load-row st tx :member id {:for-update true})]
                         (let [held (vec (get-in raw [:data :quiet_held]))]
                           (when (seq held)
                             (store/maintain! :append st tx :member id
                                                 (dissoc (:data raw) :quiet_held
                                                         :quiet_digest_carrier)
                                                 (:next-flip-at raw))
                             held))))))]
        (cond
          (nil? carrier) (no-carrier! eng member)
          (empty? held) 0
          :else
          (try
            (let [args (merge (render-notice (get-in carrier [:data :input_template]) {})
                              {:text (digest-text held)}
                              (:input notify))
                  answer (servers/call! eng (notifier-tool eng carrier) args)]
              (if (:isError answer)
                (digest-failed! eng id held
                                (str "the notifier answered an error: "
                                     (some-> answer :content first :text)))
                1))
            (catch Exception e
              (try (digest-failed! eng id held
                                   (str "could not send: " (ex-message e)))
                   (catch Exception e2
                     (warn! "member " id "'s digest lines could not be put back — "
                            (ex-message e2))
                     0)))))))))

(defn sweep-quiet-digests!
  "One pass of quiet hours: each member holding notices whose window
  has closed is sent one digest. The maintainer's clock sweep runs it;
  tests call it directly. → how many digests went out; never throws."
  [eng]
  (try
    (let [now (now-of eng)]
      (reduce (fn [n m] (+ n (digest! eng m now)))
              0
              (filter #(seq (get-in % [:data :quiet_held]))
                      (active-rows eng :member))))
    (catch Exception e
      (warn! "the quiet hours digest sweep failed — " (ex-message e))
      0)))

(defn notifier-consumer-fn
  "The consumer's function of one transition: the notifiers, then the
  notice rules. Public because a test drains it directly
  (`consumers/drain-consumer!`)."
  [eng]
  (fn [t]
    (notice-transition! eng t)
    (notice-rules-transition! eng t)))

(defn notifying?
  "Does this engine serve the notifier at all?"
  [eng]
  (serves-kind? eng :notifier))

;; ── the tell family (docs/spec-events.md E-3.12, E-5.6) ─────────────
;;
;; The notifiers and the notice rules stay kinds, and hear the log as
;; members of the family `tell`: one for each active notifier, one for
;; each active notice rule that hears a transition, and one for the
;; rules the engine declares, which have no row. Each member has its own
;; cursor `tell:<id>`, so a notifier whose server fails or hangs holds
;; no other back. A new member starts at the old single cursor or at
;; its own create, whichever is later: the switch from one cursor to
;; many sends nothing twice and drops nothing.

(def tell-family
  "The family's name; each member's cursor is `tell:<row id>`."
  :tell)

(def ^:private declared-member
  "The id of the member that carries `engine-rules`."
  "engine-rules")

(defn- tell-members [eng]
  (concat (map #(assoc % ::member :notifier) (active-notifiers eng))
          (->> (active-rows eng :notice_rule)
               (filter transition-rule?)
               (map #(assoc % ::member :notice_rule)))
          [{:id declared-member ::member :engine}]))

(defn- tell-entry [row]
  (case (::member row)
    :notifier (mapv listen/from-notifier-on (get-in row [:data :on]))
    :notice_rule (listen/from-notice-rule (:data row))
    :engine {:kinds (mapv name (keys engine-rules))}))

(defn- tell-deliver [eng row t]
  (case (::member row)
    :notifier (notice-one! eng row t)
    :notice_rule (tell! eng row t)
    :engine (doseq [r (declared-rules t)
                    :when (rule-matches? r t)]
              (tell! eng r t)))
  nil)

(defn- tell-seed
  "Where a member with no cursor starts (E-5.6): the old single cursor,
  or the member's own create when that is later. A log that did not
  settle seeds nobody; the next pass tries again."
  [eng from-origin? row]
  (let [base (or (consumers/consumer-position eng notifier-consumer
                                              {:from-origin? from-origin?})
                 (throw (ex-info "the log did not settle; the next pass seeds this member"
                                 {:member (:id row)})))]
    (if (= :engine (::member row))
      base
      (max base (consumers/created-at eng (::member row) (str (:id row)))))))

(defn tell-spec
  "The `tell` family's spec (consumers/register-family!). A failed send
  is counted on its row and never retried, as it always was, so the
  policy is :skip. Public because a test drains it directly
  (`consumers/drain-family!`). opts: :from-origin?."
  ([eng] (tell-spec eng {}))
  ([eng {:keys [from-origin?]}]
   {:members #(tell-members eng)
    :entry tell-entry
    :deliver #(tell-deliver eng %1 %2)
    :policy (constantly :skip)
    :seed #(tell-seed eng from-origin? %)
    :on-skip (fn [row t e]
               (warn! (name (::member row)) " " (:id row)
                      " could not tell for transition " (:id t) " — "
                      (ex-message e)))}))

(defn start-notifiers!
  "Register the `tell` family that sends the notices. Returns the
  handle `stop-notifiers!` takes. opts: :dispatcher, :poll-ms,
  :drainers, :from-origin?."
  ([eng] (start-notifiers! eng {}))
  ([eng opts]
   (consumers/register-family!
    eng tell-family (tell-spec eng (select-keys opts [:from-origin?]))
    (select-keys opts [:dispatcher :poll-ms :drainers]))))

(defn stop-notifiers! [family]
  (some-> family consumers/stop-family!)
  nil)
