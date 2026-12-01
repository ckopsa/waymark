# Spec: a want the house pursues for a person, its attempts, and when it must stop

First ticket of epic `fb92497a` (ticket `c57fd147`), started on the
owner's go of 2026-11-29: "let's proceed with the implementation and find
out". A spec only: no engine code lands with it. Its last section is the
build plan, and each step there names the ticket already filed for it,
the way `docs/spec-measures.md` and `docs/spec-ledger-money.md` end. The
decisions in §2 to §10 are the mayor's, taken from the owner's words of
2026-11-29.

> The owner wants to finish the workbench in the garage. For six weeks it
> has not moved. The house does not remind harder. After a missed
> Saturday it arranges a smaller first step for Tuesday evening: "cut the
> two stretchers, nothing else; the saw is already out". The owner taps
> "started". The house says nothing more that week. When the bench is
> done, the want ends, and the belief that the owner wants to build with
> their hands moves on one costly action, not on a feeling.

The belief layer can say what a person seems to want. Nothing in the
house can then help it happen without becoming a nag. This spec gives the
house one row that keeps a person's want, the attempts made on it, and
the walls that stop the house from pushing. The house may change the
conditions of the next attempt. It may never add pressure.

---

## 0 · Today

- **No row keeps a person's want.** A `value`
  (`workqueue10/src/workqueue10/resources/value.clj`) says what matters,
  in the person's own words. It is law: the `affirmation-wall` refuses an
  agent that wrote the row, and refuses any other agent without a grant
  admitting `value.<door>`. An agent that notices a want writes an
  `intent` hypothesis instead. Nothing says "this is being pursued, and
  here is how it went".
- **A finish line is already a row and a door.** A `quest`
  (`waymark10/src/waymark10/server/quests.clj`) keeps "one door on one
  row, and the steps that lead to it". Its create guard reuses the
  invitation's `sight-problem`: the goal is a door its owner could take.
  The engine walks `finish` when the goal door is taken. A quest has no
  attempts, no result, and no rule for when to stop.
- **One step, one tap, exists.** An `invitation`
  (`waymark10/src/waymark10/server/invitations.clj`) names a `subject`,
  a `self` and an `action`, with one to eight `fields`, a `note` and an
  `expires_at` a week out by default. The `:invitations` consumer walks
  `answer` when the subject takes that door. `expire` ends one nobody
  answered.
- **Notices go through the member's own channel, and quiet hours hold
  them.** A member's `notify {notifier, input, quiet}`
  (`server/members/notify.clj`) names a `notifier`
  (`server/held_calls.clj`). Inside `notify.quiet {from, to, zone}` a
  notice is not sent: it lands on the member's `quiet_held`, and the
  clock sweep sends one digest when the window closes (`quiet?`,
  `quiet-held-cap` 100). Nothing caps how often a member is told.
- **Evidence has nine words and a fold.** An `insight`
  (`workqueue10/src/workqueue10/resources/insight.clj`) carries one
  `evidence_type` of `unprompted_mention`, `solicited_praise`,
  `question_asked`, `specific_detail`, `costly_action`,
  `declined_invite`, `statement_against_interest`,
  `complaint_while_continuing`, `minimal_response`, with `solicited`,
  `cost` and `episode`. It joins a hypothesis through its `evidence`
  addresses against the hypothesis's `about` addresses (`belief/atom-of`).
  The ratio table is `default-evidence-lr` in `waymark10.belief`. The fold
  runs on the `:maintain` seam after every insight write. The clerk fills
  the types and never sees a posterior.
- **`experiment` and `gap` survived only as pure functions.** Both are
  `defn`s in `waymark10/src/waymark10/belief.clj`: `experiment` finds a
  belief near even odds (`:why` "thin", "contested" or "balanced"), and
  `gap` finds an `intent` against a `pattern` on a shared `about`. Only
  `belief_test.clj` calls them; the crown and the feed that read them are
  gone. `"gap"` also stands as a value of hypothesis's `shape` enum.
- **The outcome menu and the feed are retired.** `docs/spec-outcome-menu.md`
  and `docs/spec-feed.md` both carry a "Retired (2026-09)" note. `value`,
  `person`, `insight` and `hypothesis` stand; `outcome`, `outcome_piece`,
  `composition_request`, the crown and its rank are gone.
- **The house can fill a cart but not pay.** The `amzn` server's
  `amazon.cart` power holds one tool, `add_to_cart`, with approval
  `person`. `amazon.read` holds `orders`, `search`, `product_details`,
  `view_cart` and `reset`. There is no checkout tool.
- **Only a person merges some paths.** A `repo_policy`'s `person_paths`
  (`factory10/src/factory10/resources/repo_policy.clj`) lists globs. A
  change that touches one waits for a person's merge
  (`factory10.person-paths/person-path`), and so does one whose touched
  paths are not yet known. An agent may add an entry; removing one
  is held for a person (`only-a-person-frees-the-person-paths`).

## 1 · The decision in one paragraph

**A want is the person's; the attempts are the house's; the walls are
law.** A module `:wants` serves one kind, `want`: whom it is for, the
value it serves, its finish line as a door on a row, and its attempts.
An agent may offer a want; only its person's tap pursues it. Between
attempts the seat changes the conditions — a smaller first step, lower
stakes, company, another time, a written first half hour — and that is
charter. What is law: a `nudge` door is the only way a want reaches its
person, at most 2 per want in seven days and 1 a day per member, never
inside quiet hours; after three missed attempts the only door left asks
whether it is still wanted; "not now, after a date" holds every nudge
until then; "no longer wanted" ends the want as a good ending. The
person records each result in one tap, handed as an invitation, and the
engine turns each result into one insight in the nine words, by a fixed
table no seat can choose from. Two measures say whether this helps:
`want.moved` and `want.taps`. Leaving the module out removes all of it
and leaves the published evidence standing.

---

## 2 · The `want` kind — `:wants` module

### Decision

`want` is engine-served, in its own module, enrolled `:app-opt-in` like
`goal`:

```clojure
{:module :wants
 :enrols [{:kind :want :enroll :app-opt-in
           :kinds (fn [_resources] [wants/want])}]
 :hooks  [...]}            ; §4's invitation follow-up and §5's nudge send
```

The kind lives in `waymark10/src/waymark10/server/wants.clj`; the pure
law (the limits, the reasons, the evidence table, the miss count) in
`waymark10/src/waymark10/wants.clj`. **Nothing outside the module refs
`want`, and no existing kind gains a field.** The want points outward;
nothing points in.

**Fields.**

| Field | Written by | Shape | Says |
|---|---|---|---|
| `person` | author | ref `member`, `:filter` | Whom it is for. |
| `title` | author | string ≤ 120 | The want in the person's words, or the offer's. |
| `value` | author | address `value/<id>` | The value it serves. Required. |
| `hypothesis` | author | address `hypothesis/<id>`, optional | The belief its results feed (§6). |
| `finish_self` | author | path | The row whose door is the finish line. |
| `finish_action` | author | string | That door. |
| `finish_note` | author | prose ≤ 240 | What "done" looks like, in words. |
| `born` | engine | enum `offered`, `asked` | Whether an agent or the person created it. |
| `attempts` | engine | vector ≤ 60 of attempt | §3. |
| `nudges` | engine | vector of instants | §5's count reads it. |
| `held_until` | engine | date, optional | §5's "not now". |
| `misses` | engine | integer | Misses since the last started attempt (§5). |
| `pursued_at`, `moved_at`, `ended_at` | engine | instants, `:filter` | §7's measures read them. |
| `taps` | engine | integer | The person's own transitions on this want (§7). |
| `ended_by` | engine | enum `finished`, `no_longer_wanted`, `declined`, `withdrawn` | How it ended. |

`value` and `hypothesis` are addresses, judged at write by a guard that
reads the row under the writer's grant, not typed refs. A typed ref
would make `want` depend on the belief kinds' enrollment; an address
keeps the module standing alone (`checks/refs` has nothing to refuse).
A want whose `value` does not resolve is refused: "A want serves a value
the person declared; value/… is not one you can read."

The finish line is a quest's goal, not a second grammar: `finish_self`
and `finish_action` pass `sight-problem` for the want's `person`, so the
finish is a door that person could take. The pilot's finish line is
`task/57fbf8c7-0acf-4237-93d5-0c2e5a221026` and its `complete`.

**States.** `offered` (initial for an agent's create), `pursued`
(initial for the person's own create), `asking`, `finished`, `retired`.

| Door | From → to | Who | Does |
|---|---|---|---|
| `create` | → `offered` / `pursued` | agent / person | `born` is stamped from the actor, never from input. |
| `pursue` | `offered` → `pursued` | the want's `person` | The tap that makes the house act. |
| `decline` | `offered` → `retired` | the want's `person` | `ended_by` `declined`. |
| `withdraw` | `offered` → `retired` | the agent that offered it | `ended_by` `withdrawn`. |
| `arrange` | `pursued` → `pursued` | seat | Appends an attempt (§3). |
| `record` | `pursued` → `pursued` / `asking` | the want's `person` | Sets the open attempt's result (§3, §4). |
| `nudge` | `pursued` → `pursued` | seat | §5. |
| `not_now` | `pursued` → `pursued` | the want's `person` | Sets `held_until` (§5). |
| `still_wanted` | `asking` → `pursued` | the want's `person` | Resets `misses` (§5). |
| `let_go` | `offered`, `pursued`, `asking` → `retired` | the want's `person` | `ended_by` `no_longer_wanted`. |
| `finish` | `pursued`, `asking` → `finished` | engine | The finish door was taken. |

`pursue`, `decline`, `record`, `not_now`, `still_wanted` and `let_go`
are the person's doors: the guard `only-its-person` refuses every other
principal, grant or no grant, the way the `affirmation-wall` refuses an
agent on a value. "No longer wanted" is a good ending: it is not a
failure state, the measures do not count it against the house, and its
refusal-free path from every live state is the point.

The `finish` door is walked by a durable consumer, the way
`:invitations` walks `answer`: when anyone takes `finish_action` on
`finish_self`, the engine walks `finish` on every live want naming it.

**No agent edits a value**, and nothing here changes that: a want reads
its value and never writes it. The value's own doors and the
`affirmation-wall` are untouched.

### Option kept: attempts as a kind of their own

An `attempt` kind would give each attempt its own history and doors. It
would also be a second kind that refs `want`, inside the module, and a
second enrollment for the removal proof to cover. Attempts are small,
bounded (60) and only ever written through the want's doors, so they
live on the row. If the pilot shows a want needs more than 60 attempts,
the vector is the wrong shape and this option comes back.

---

## 3 · An attempt

An attempt is engine-written, appended by `arrange` and completed by
`record`:

| Key | Set by | Shape |
|---|---|---|
| `n` | `arrange` | 1, 2, … |
| `at` | `arrange` | instant: when the attempt is meant to happen |
| `arranged` | `arrange` | prose ≤ 240: what was set up |
| `change` | `arrange` | enum `smaller_step`, `lower_stakes`, `company`, `other_time`, `first_half_hour`, `same` |
| `result` | `record` / engine | enum `started`, `missed`, `unrecorded` |
| `reason` | `record` | enum, below |
| `words` | `record` | prose ≤ 240, optional |
| `said_by` | `record` | the principal who took `record` |
| `said_at` | `record` | instant |
| `invitation` | `arrange` | the invitation that asked for the result (§4) |

**The reasons are a short fixed list**, by result:

- `started`: `as_arranged`, `changed_it_myself`.
- `missed`: `no_time`, `no_energy`, `too_big`, `wanted_company`,
  `forgot`, `something_else`.

`something_else` requires `words`. Any reason takes `words`. The list
lives with the limits in `waymark10.wants` and changes only by a change
on a person path (§5).

`arrange` refuses while an attempt is open (no `result`): one attempt at
a time. `change` is the seat's own note of what it varied; it is data
the pilot reads, not a rule. Which change to try is charter.

**Who said it.** `said_by` is the actor of the `record` transition, and
only the want's `person` may take `record`, so every result is the
person's own. An attempt whose invitation expires unanswered is set
`unrecorded` by the engine, with no `said_by`.

---

## 4 · A result is one tap

`arrange` creates one invitation in the same transaction: `subject` the
want's `person`, `self` the want, `action` `record`,
`fields ["result" "reason" "words"]`, `note` the attempt's `arranged`,
`suggest {"result" "started"}` (shown, never submitted), and
`expires_at` three days after the attempt's `at`. The module authors it
through the invitation kind's own create; nothing in `invitations.clj`
changes.

The person answers by taking `record`, from the invitation or the want.
The `:invitations` consumer walks `answer`. If the invitation expires,
the module's hook on `expire` sets the attempt `unrecorded`.

`record` and the expiry each advance the miss count (§5). A `started`
result sets `moved_at` and resets `misses` to 0.

---

## 5 · The house changes conditions, never pressure

### Decision

**Charter, not law: what the seat arranges.** The seat that pursues a
want varies the next attempt after a miss: a smaller first step, lower
stakes, company, another time, a written first half hour. It reads the
attempts and their reasons to choose. That is judgment and lives in the
seat's charter.

**Law: how a want reaches its person.**

1. **`nudge` is the only door that tells.** The module declares no
   `notice_rule` and no notifier of its own. `nudge` sends one notice
   through the person's `notify`, on the same path a notice rule's
   addressee takes, so `notify.quiet` holds it on `quiet_held` and the
   digest sends it. `arrange` and the invitation it creates are not
   sent: an invitation shows where the person already looks, and the
   nudge is the only push. A seat that tells the person by any other
   tool is outside the law; §8's `[want-told-around]` finds it.
2. **The cap.** `nudge` is refused when the want's `nudges` hold 2 in the
   last seven days, or when any want of the same `person` was nudged in
   the last 24 hours ("1 a day per member"). The member count reads the
   person's other wants by `:find`, so `person` is `:filter`. Refusal:
   "This want was already brought to {person} twice this week; the next
   nudge opens {instant}."
3. **Quiet hours.** A nudge inside `notify.quiet` is held, not refused,
   and still counts against the cap: the house asked once.
4. **The three-miss wall.** A `missed` or `unrecorded` result adds 1 to
   `misses`. At 3, `record` (or the expiry) moves the want to `asking`.
   In `asking`, `arrange` and `nudge` are absent; the engine creates one
   invitation for `still_wanted` with `let_go` named in its note, and
   that invitation is the only thing the want sends. `still_wanted`
   returns it to `pursued` with `misses` 0. Silence counts as a miss on
   purpose: a house that asks and is not answered three times must stop
   asking for that thing.
5. **"Not now, after <date>".** `not_now {after}` sets `held_until`.
   Until that date `nudge` is refused and `arrange` may not set an
   attempt `at` before it. The date is at most 180 days out.

**Where the numbers live.** In one map in `waymark10.wants`:

```clojure
(def limits
  {:nudges-per-want    {:count 2 :days 7}
   :nudges-per-member  {:count 1 :hours 24}
   :miss-wall          3
   :record-expires     {:days 3}
   :not-now-max        {:days 180}
   :attempts-max       60})
```

No row, seat, engine opt or org file carries them, so no seat can
restate them: a seat's grant can reach rows, and these are not rows.
They are part of the module's law fingerprint (§8). Changing one is a
change to `waymark10/src/waymark10/wants.clj`, which only a person
merges.

**`person_paths`.** The repo policy for `ckopsa/waymark` adds:

- `waymark10/src/waymark10/wants.clj` — the limits, the reasons, the
  evidence table.
- `waymark10/src/waymark10/server/wants.clj` — the doors and guards.
- `waymark10/test/waymark10/wants_test.clj` and
  `waymark10/test/waymark10/server/wants_test.clj` — the tests that hold
  the walls, so no seat loosens a wall and its test together.
- `docs/spec-wants.md` — this law in words.

Adding entries passes the policy's guard, so step 1's ticket adds them
when it lands.

### Option kept: limits as a member preference

A person might want more nudges, or fewer. A per-member field would let
them say so, and would let any seat with a grant on the member row say
so for them. The cap protects the person from the house, so for now it
is the same for everyone and only a person's merge changes it. A lower
limit chosen by the person is a later field on the want, never a higher
one.

---

## 6 · Results are evidence

### Decision

Each result publishes one insight, created by the engine on the
`:maintain` seam after the write, never by a seat. Its fields:

- `finding`: one sentence: "{person} {started|missed} attempt {n} of
  “{title}”: {reason}{, words}."
- `evidence`: `want/<id>`, and when the want names a `hypothesis`, that
  hypothesis's `about` addresses, so `belief/atom-of` joins it. With no
  `hypothesis`, the insight still publishes and feeds nothing.
- `offer_kind` / `offer_id` / `offer_action`: the want and `record`. The
  offer is not evidence (the ruling on waymark-dl1); the want is cited in
  `evidence` because the engine read it.
- `episode`: `want/<id> attempt <n>`, so one attempt is one episode.
- `evidence_type`, `solicited`, `cost` from the table below.

**The mapping.** The house asked for every result, so every one is
`solicited: true` and takes the `solicited_discount`.

| Event | Reason | `evidence_type` | `cost` |
|---|---|---|---|
| `record` started | `as_arranged` | `costly_action` | `low` |
| `record` started | `changed_it_myself` | `costly_action` | `high` |
| `finish` | — | `costly_action` | `high` |
| `record` missed | `no_time`, `no_energy`, `too_big`, `wanted_company` | `complaint_while_continuing` | — |
| `record` missed | `something_else` (words required) | `specific_detail` | — |
| `record` missed | `forgot` | `minimal_response` | — |
| `still_wanted` | — | `solicited_praise` | — |
| `decline`, `let_go` | — | `declined_invite` | — |
| `unrecorded`, `not_now`, `withdraw` | — | none: nothing publishes | — |

A miss with a reason, on a want the person keeps, is a complaint while
continuing: friction named, want kept. Silence publishes nothing: an
untyped finding is LR 1, and an unanswered ask is not a statement.
"Not now" is a schedule, not a verdict. No new word, and no change to
`default-evidence-lr`.

**The extraction-blind rule holds by construction.** The type is a
lookup on (event, reason), fixed in `waymark10.wants`. No reader types
the atom, so no reader can type it toward a posterior.

**What of `experiment` and `gap` this uses.** None of the code. The
asymmetry table of `docs/spec-hypotheses.md` lets a belief with no atoms
propose an experiment; an agent's offered want is that proposal, and the
person's `pursue` is what makes it run. A want never appears in a gap
and lifts no card. `experiment` and `gap` stay pure functions with no
caller in src; whether to keep them is not this spec's question.

---

## 7 · Two measures

Declared on `want` in the grammar of `docs/spec-measures.md`. The goal
rows are the owner's; neither measure carries a `:default-target`.

```clojure
:measures
{:moved
 {:label "Pursued wants that moved: an attempt started, or finished"
  :stat  :rate
  :among "state=pursued,asking,finished"
  :where '<moved-in-window>                  ; step 4 names it, below
  :at    :pursued_at
  :over  '(weeks 4)
  :tell  :mayor}
 :taps
 {:label "Taps by the person per want that ended"
  :stat  :median
  :field :taps
  :among "state=finished,retired"
  :at    :ended_at
  :over  '(weeks 4)
  :tell  :mayor}}
```

- **`want.moved`** is the share of pursued wants with a started attempt
  or a finish in the window. The grammar places a row in one window by
  one time field; "pursued at any time during the window" is not one
  field. Concept 1's expressions cannot read the window bounds, so step
  4 ships the narrower reading, stated in `:label`: a want is placed by
  `pursued_at`, and `:where` is `(or (is-set (data :moved_at)) (= (state)
  :finished))`, whether it has moved by the time of the reading. The
  grammar gap is under "Not yet filed".
- **`want.taps`** is the median of `taps` over wants that ended. `taps`
  counts the person's own transitions on the want: `pursue`, `record`,
  `not_now`, `still_wanted`, `let_go`, `decline`, and an own `create`.
  Fewer taps per ending is less friction, if `want.moved` holds.

---

## 8 · Fingerprint and audit

**Fingerprint.** The `want` kind hashes as any kind. The `limits` map,
the reason lists and the evidence table hash into the module's law
facet: a change to any of them changes the fingerprint and shows in the
law sweep. `:label`, `finish_note` and the refusal sentences are prose.

**Audit findings.** They join `checks.clj` (`make check-queue`):

| Finding | Level | Says | Remedy | Question |
|---|---|---|---|---|
| `[want-told-around]` | warning | A seat whose scope admits `want.nudge` also holds a messaging power (a notifier's tool, mail, chat). | Take the power out of the seat's scope; the nudge is the only way. | "Should {seat} reach {person} other than by a nudge?" |
| `[want-limit-restated]` | warning | A seat's charter states a number beside "nudge", "remind", "attempt" or "miss". | Delete the number; the law holds it. | — |
| `[want-without-value]` | error | An app opts into `:wants` without serving `value`. | Serve the belief kinds, or leave the module out. | — |
| `[want-person-unfiltered]` | error | `person`, `pursued_at`, `moved_at` or `ended_at` is not `:filter`. | The module declares them so; a local override broke it. | — |

---

## 9 · What it keeps from the outcome menu and the feed

**Kept.** The value as the anchor: a want serves a value the person
declared. The outcome menu's claim that time follows friction, not
values: the seat's whole job between attempts is to lower the friction
of the next one. One tap to accept and one tap to say how it went. The
house offers and the person decides.

**Done differently.**

- **One want, not a menu.** There is no composer staging plans of
  pieces, and no `outcome`, `outcome_piece` or `composition_request`.
  A want is one row the person tapped, with a finish line that is a door.
- **No rank.** Nothing orders wants against each other, and no crown
  shows "This week could hold". A want reaches its person only by a
  nudge, under a cap.
- **No feed.** Nothing projects history beside the next action. The
  invitation shows where the person already looks; the nudge is the
  only push.
- **Stopping is law.** The feed's daily cap left with it. Here the caps,
  the three-miss wall and "not now" are law in one map a person merges.
- **Results are counted, not inferred.** The feed measured actions taken
  from the feed. A want measures whether wants moved and how many taps
  they cost, and its results feed the belief layer as typed atoms.

---

## 10 · Designed here, built only on the owner's go

### A spending limit on a value (step 5, `831894f0`)

A want may need money: wood, a blade. The limit is a bounded ledger
account on the want, in `docs/spec-ledger-money.md`'s grammar:

```clojure
:accounts {:limit     {:unit [:money "USD"]}
           :committed {:unit [:money "USD"] :never-above :limit}}
```

`limit` moves only by the person's door `set_limit` (a posting, never
an edit). `committed` moves when the house fills a cart: the seat's
`add_to_cart` call posts the line's price to `committed`, and the guard
`(<= (+ (balance committed) delta) (balance limit))` refuses past the
limit, naming the gap. It is a limit on the want, so on the value only
as far as the want serves it; a limit across all of a value's wants is a
house account and is not in this design.

**Is filling a cart enough?** Yes, for this house. `add_to_cart` is
approval `person`, so every line is already the person's tap, and there
is no checkout tool, so the purchase is always the person's own act on
the retailer's site. Filling the cart is the friction the house can
lower; paying stays with the person. What the cart cannot say is what
was bought: the seat reads `orders` (`amazon.read`) after the fact and
posts a correction to `committed` when an order differs from the cart.
A cart line nobody bought within 14 days posts back.

### A ticket filed from a blocked want (step 6, `0fcf9dde`)

When a want is blocked by the house itself (a door that refuses, a
missing kind), the seat files a ticket. No kind gains a field, so the
ticket names the want in words: its `detail` opens with
"Blocks want/<id>, pursued by {person}, serving value/<id>." The draft
judge's charter admits a ticket that "blocks a goal the owner set"; step
6 adds `want` read to the draft judge's scope and one sentence to
`factorykit/resources/seats/draft-judge.edn`: a ticket that names a
`pursued` want whose `person` is the owner blocks a goal the owner set;
one naming an `offered` want does not, because nobody tapped it.

---

## 11 · Removal — leaving `:wants` out

Leaving the module out of the selection (`modules/selected` without
`:wants`) removes:

- the `want` kind, its routes and its doors;
- the `finish` consumer and the invitation-expiry hook;
- every nudge: nothing else in the engine sends for a want;
- the two measures, which are declared on `want`: their sweep stops.

It leaves behind, by design:

- **Published insights.** They are `insight` rows. Their `evidence`
  still names `want/<id>`, an address that no longer resolves; the fold
  reads atoms by address strings and keeps every belief they moved.
- **`measure_reading` rows** already sealed for `want.moved` and
  `want.taps`, and the owner's `goal` rows, which become unjudged.
- **Invitations** already open for `record` or `still_wanted`: nobody
  can answer them, and they expire on their own `expires_at`.
- **Ledger history** (after step 5): postings stay in the store; the
  accounts are not served.
- **Want rows** stay in the store, unserved, so putting the module back
  restores them.

**How it is proved.** Step 1 adds to `modules_test.clj` a case in the
shape of `a-module-left-out-takes-its-routes-with-it`: with `:wants`
left out, `want` is absent from discover, its routes answer 404, a
published insight citing `want/<id>` still folds, and the engine boots.
`scripts/core-tier-check.sh` already fails a src file outside the
module that names a module kind in a store call; the test adds a scan
that no declaration outside `server/wants.clj` carries a typed ref to
`want`.

---

## 12 · The pilot

Seat `want-pilot` runs one want by configuration from 2026-11-30 to
2026-12-28: the woodworking build, task
`57fbf8c7-0acf-4237-93d5-0c2e5a221026`, with that task's `complete` as
its finish line. Until steps 1 and 2 merge, the walls of §5 are the
pilot seat's charter, not law, and the attempts live in the seat's
sitting notes; from the day each step merges, the pilot moves onto the
built doors. The pilot's sittings and the owner's own words are what
§13 reads.

## 13 · What the pilot showed

Unwritten until 2026-12-28.

---

## 14 · Not in this spec

- Wants for more than one person, or a household want.
- A person choosing a higher cap. §5 says why.
- Ranking wants, or choosing which want to pursue next. The person
  pursues; the house does not pick.
- Reading a posterior to choose an attempt's conditions.
- Any change to `value`, `insight`, `hypothesis`, `invitation`,
  `quest` or the notifier.

---

## 15 · Build plan

Each step is one ticket and one pull request, in order, each under the
800-line ceiling. Step 1 enters the queue when this spec merges. Steps 5
and 6 are designed here and built only on the owner's go.

1. **The kind and its attempts — `a36179c0-8fc2-4185-ada9-21574592531a`.**
   The `:wants` module entry; `server/wants.clj` and `wants.clj` with
   §2's fields, states and doors except `nudge`, `not_now` and
   `still_wanted`; §3's attempt and reasons; `born` from the actor;
   `only-its-person`; the `value` and `hypothesis` address guards; the
   finish line through `sight-problem` and the `finish` consumer; §4's
   invitation on `arrange` and the expiry hook; `taps`, `pursued_at`,
   `moved_at`, `ended_at`; the removal test of §11; the `person_paths`
   entries of §5. Tests: an agent's create is `offered`; an agent's
   `pursue` or `record` is refused; `arrange` with an open attempt is
   refused; taking the finish door finishes the want; an expired
   invitation makes the attempt `unrecorded`.
2. **The nudge door, the cap, the three-miss wall —
   `ad6fbaea-1b69-4f0b-8046-ec602f921e3c`.** `limits`; `nudge` through
   the person's `notify` with `notify.quiet` holding it; the per-want
   and per-member caps and their refusals; `misses`, the move to
   `asking`, the `still_wanted` invitation, `still_wanted` and its
   reset; `not_now` and `held_until`; `[want-told-around]`,
   `[want-limit-restated]`. Tests: a third nudge in seven days is
   refused with its opening instant; a second want of the same person
   cannot be nudged the same day; a nudge in quiet hours lands on
   `quiet_held` and counts; three misses leave only `still_wanted` and
   `let_go`; a nudge before `held_until` is refused.
3. **Results as evidence — `b0dd5d28-4a4e-49d6-acd3-6a852b180478`.**
   §6's table in `wants.clj`; the engine-authored insight on `record`,
   `finish`, `still_wanted`, `decline` and `let_go`; `evidence` with the
   hypothesis's `about`; the episode. Tests: one row of the table each;
   `unrecorded` publishes nothing; a published result moves the named
   hypothesis's belief through the existing fold; no type outside the
   nine words.
4. **The measures — `225f7ebb-3e50-401c-b273-0f1cf340f030`.** §7's two
   declarations, `:filter` on the fields they read,
   `[want-person-unfiltered]`, `[want-without-value]`. Tests: the
   measures pass `make check-queue`; a reading over a fixture of
   pursued, moved and ended wants answers the expected rate and median.
5. **Spending limit — `831894f0-ea9a-407c-b0c4-7aba453b2dc9`.** Not to
   be built yet. §10's accounts, `set_limit`, the `add_to_cart` posting
   and its refusal, the `orders` correction and the 14-day post-back.
6. **Tickets from a blocked want — `0fcf9dde-cf19-4d89-a64b-5e974568a987`.**
   Not to be built yet. §10's ticket wording, the draft judge's scope
   and charter sentence, and its test in
   `factorykit/test/factorykit/seats_test.clj`.

### Not yet filed

- **A measure over rows live during a window.** If step 4 finds that
  `:where` cannot read the window's bounds, `want.moved` cannot say
  "pursued at any time in the window" in the measure grammar. That is a
  change to `docs/spec-measures.md`'s grammar, not to this module, and
  needs its own ticket.
- **The pilot write-up.** §13 is written after 2026-12-28 from the
  pilot's sittings. No ticket covers it yet.
