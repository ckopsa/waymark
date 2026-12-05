# Spec — the seat: requirements

**Purpose.** This document gives the requirements for the seat, the
model, and the sitting in waymark10. A seat is the unit of the bill:
it groups work that needs one level of judgment, it names the
cheapest model that can hold that work, and it records what the
work cost. Waymark is the machine that lowers the bill: it speaks
the law at the door, so the model does not have to know it ahead of
time. The seat measures. Waymark lowers. This document gives the
rules that tie the two together.

This document is written in ASD-STE100 Simplified Technical English.
Technical names from the codebase keep their spelling: grant, scope,
leash, ask, anchor, door, kind, sitter, sitting. "Must" gives a
requirement. "Can" gives a permission. "Is" gives a fact.

Source: Yegge, "Seats and Sunsets", 2026-09-15. The owner's
statement of the goal, 2026-09-16: "Waymark is really about just in
time context for AI agents. The agent doesn't need to know the law
ahead of time, because waymark will tell it the law when it attempts
to do something against the law." Bead: waymark-fp62.1, leg 1 of
the epic waymark-fp62.

## 1. The bill

A model turn pays for three things.

| item | what the model must hold | who can hold it instead |
|---|---|---|
| the rules | what is allowed, what a field means, which door comes next, what the house forbids | the engine, at the door |
| the situation | what is in the queue, what this row says, what happened last time | the row, the filter, the envelope |
| the judgment | is this an action item, is this sentence in the owner's voice, is this change safe | nobody. This is the model's work. |

The first two items are the bulk of most sessions, and they are
where a frontier model is wasted. A frontier model that reads a
rules file spends frontier tokens on a lookup. Waymark's end state
is to take all of the first item and most of the second off the
model. The envelope shows only the doors that are open now. The 409
speaks the rule at the moment it matters. The filter hides what is
not relevant. The row holds the state, so no turn needs the last
turn's context. When that is done, a turn's cost is judgment alone.

That is why the seat is the right unit. A seat groups work that
needs one kind of judgment at one level, and its model is set by
that judgment alone. The question "what must be true for a cheaper
model to do this work as well" has a mechanical answer: each fact
the model now derives from context must move into law the engine
speaks at the door. Each fence the engine enforces is a piece of
intelligence the house no longer rents.

The loop between the two halves is the point. The sitting records
where a seat's tokens went. When a seat spends tokens on a refused
door, on a rule it did not know, or on a queue it could have
filtered, that is not a model problem. It is a waymark defect: a
place where the law was not spoken at the door. So the sitting's
refusal count is waymark's backlog. Success has one visible shape:
seats move down the tier list over time, and their outcomes hold.

## 2. Definitions

| term | meaning |
|---|---|
| seat | an office: a name, a charter, an authority, a budget, a model floor, and a lifecycle. A row of kind `seat`. |
| sitter | the member that holds an accepted grant that cites a seat |
| substitute | a sitter whose grant has `substitute` set. It reads the seat's memory and does not write it. |
| model | a row of kind `model`: one model identifier, its tier, and its prices |
| sitting | one wake of a seat: a row of kind `sitting` with its token counts, its cost, and its counts of transitions and refusals |
| judgment | the part of a seat's work that the engine cannot say at a door |
| the residual | the charter: the judgment, written in the person's words, and nothing else |
| the floor | the cheapest model that holds a seat with its outcomes intact |
| the ladder | the path of a seat from a frontier model down to its floor, one `restate` of `held_for` per step |
| refusal | a 409 served to a sitter. Fuel spent on law the model did not know. |
| correction | a person's transition on a row that the seat's sitter moved last |
| memory | the sitter's own-surface kinds: `self`, `journal`, `letter` |
| scope | the list of kinds, actions, rows, fields, and filters a grant admits. The scope schema in `grants.clj`. |
| the four scope guards | `scope-names-real-kinds`, `scope-names-real-actions`, `scope-filters-are-filterable`, `scope-omits-private-kinds` |
| the harness | the owner's driver script, which starts the model and speaks to the engine for it |

## 3. The problem on record

**Fuel, first.** The owner's account, 2026-09-16: with the usage
habits of the summer, a week's allowance is gone by midweek on the
newest frontier model. The house has no ledger that says which work
took it. A seat that costs more than it returns cannot be found,
because nothing records what a seat costs or what it returned.
Every lever the essay names, a cheaper model, a smaller task, an
earlier hand-off, a longer cadence, is pulled blind.

**Drift, second.** A grant's scope is a copy of an ask. Each
extend-ask copies it forward again. The copy drifted three times:

- waymark-ycp: the extend fold appended, and one grant reached 74
  entries for 20 kinds. The ask door refused the next ask. The leash
  died twice with nobody asking.
- waymark-enx: a push retired `value.restate`. The stored scope still
  named it. Every extend-ask got a 409, and the leash would have died
  in silence.
- waymark-h6y: an ask with no expiry got a 30-minute default, and the
  mint copied it onto the grant.

The essay adds two facts. A seat is fluid: a person opens one when
fuel is plentiful, and parks or merges seats when fuel runs short.
And a seat has a fixed cost, because a wake costs money with no
work.

## 4. Requirements: the seat kind

**R-4.1** The engine must serve a framework kind `seat`, in
`waymark10/src/waymark10/server/seats.clj`, with `:nav :system`.

**R-4.2** A seat must have these fields.

| field | type | meaning |
|---|---|---|
| `name` | string, 1 to 40 | the token a grant and an ask spell. One spelling per seat. |
| `charter` | string, 1 to 1200 | the residual: the seat's judgment, in the person's words. R-4.10. |
| `instructions` | string, up to 2000, optional | what one firing does, in the person's words. The engine puts it at the head of the fire text. R-12.33. |
| `scope` | scope schema | the seat's authority |
| `substitute_drop` | scope schema | the entries a substitute does not get |
| `held_for` | list of model row ids | the models that can sit as the full sitter. Empty means any. The seat's place on the ladder. Find a model's id with `waymark_query` kind `model`. |
| `substitute_for` | list of model row ids | the models that can sit as a substitute. Empty means any. |
| `standing_ttl_seconds` | int | the longest leash a grant in this seat can request |
| `cadence_seconds` | int | how often the schedule fires the seat. The fixed wake cost. |
| `mode` | enum `fired`, `interactive`, default `fired` | who opens a sitting here. A schedule, a person or a wake fires a fired seat. A person sits in an interactive seat, and nothing fires it. R-10.8. |
| `budget_usd_per_week` | decimal | the seat's fuel for seven days |
| `feed_url` | string, optional, an https URL | an outside inbox that streams this seat's subscription deliveries. The sit answers a short-lived token for it. R-16.7. |
| `inbox` | map `{only, cues}`, optional | what the engine holds for this seat's sittings to pull. `only` is a map from a kind to the actions on it that count; an empty list is every action. `cues` is a list of at most 20 entries `{kind, actions, filter, note}`: a standing note, from 1 to 280 characters, that the inbox door attaches to each event the entry matches. A cue's kind, actions and filter are judged as a door subscription's are (spec-events E-1.2), and its empty `actions` is every action. An inbox that states `cues` and no `only` keeps the default `only` of an interactive seat. R-12.38. |
| `sitting_budget_tokens` | int, 20000 or more | one sitting's ceiling, passed to the harness |
| `sitting_idle_seconds` | int, 60 to 86400, default 3600 | how long an open interactive sitting can wait with no new tally, or an open fired sitting with no call, before the sweep ends it. R-7.6. |
| `walk` | kind name, optional | the queue this seat walks, one row at a time, in the order of its default sort. R-12.9. |
| `rows_per_firing` | int, default 20 | the most rows one firing moves to a leaf. The walk's cap. |
| `stale` | list of scope entries | written by the sweep. A person never writes it. |
| `halt` | map, optional | `{reason, since, detail}`, written by the router at a wall and cleared when it lifts. R-7.7. |
| `fire_keys` | list, secret, optional | one entry for each unspent key of a firing: the hash of the key, and the moment it stops answering. The first sit removes the entry and keeps the hash on the sitting it opened, so the same session can sit again in that sitting. No door writes it. The engine never answers it. R-12.37. |
| `schedule` | schedule ref | the means by which a sitting is created for this seat. Engine-written. R-12.0. |
| `merged_into` | seat ref | the seat this one merged into |
| `wake_on` | retired | the field is retired (ticket 5e9203e2, spec-events E-3.9) and a seat no longer carries it. The transitions that fire a seat are its door subscriptions: `subscription` rows `{kinds, actions, filter}` whose receiver is `{type door, kind seat, id <seat>, action fire}`, with the settle and the count on the receiver. A walk seat's computed default is one such subscription, marked `managed_by: seat`. R-12.22. |
| `fire_interval_seconds` | int, default 300 | the gap: the engine fires the seat at most once in this many seconds. R-12.22. |
| `max_open_sittings` | int, 1 to 10, default 1 | the damper's count: the engine does not fire while the seat's open sittings plus its fires on their way have reached it. R-12.22. |
| `health_window` | int, 1 to 100, default 10 | how many of the seat's last closed sittings its `health` is counted over. |
| `health` | map, written by the engine | the rollup of those sittings, written again at each close: `sittings`, `outcomes` (a count for each outcome), `submit_rate`, `cost_usd`, `cost_per_submit`, `flags` (a count for each flag), `merged_prs` (the seat's changes merged since the window's first sitting started), `cost_per_merge`, `last_submit_at`, `last_outcome` and `computed_at`. No door writes it. The seat collection carries it, so one read of `/api/seats` answers every seat's health. |

There is no `must` list and no `never` list. The first draft had
both. Each sentence the model must pre-load is fuel, and each rule
in prose is a fence the engine is not yet speaking. One field holds
the residual, and its cap is the priming budget: 1200 characters is
near 300 tokens, and a cache read of it costs a fraction of a cent
per turn.

**R-4.3** A seat must have the states `active`, `parked`, `merged`,
and `retired`. `merged` and `retired` are terminal.

**R-4.4** A seat must have these actions.

| action | from | to | actor | effect |
|---|---|---|---|---|
| `create` | — | active | a person, not a sitter | opens the seat |
| `restate` | active | active | a person, not a sitter | changes charter, scope, drop-list, held-for lists, ttl, cadence, budgets, walk |
| `park` | active | parked | a person | the seat serves nothing. Grants stay. |
| `unpark` | parked | active | a person | the seat serves again |
| `merge` | active, parked | merged | a person, not a sitter | folds this scope into `into`. This seat closes. |
| `retire` | active, parked | retired | a person | the seat closes for good |

**R-4.5** `park` must have `:confirm false` and `:reversible true`.
It is the cheap lever, and it must cost nothing to pull.

**R-4.6** `merge` must have `:confirm true` with this consequence
sentence: "This seat closes. Its scope folds into {into}. Each
sitter of this seat loses its grant and must ask to sit in {into}."

**R-4.7** These guards must judge the seat's doors.

| guard | doors | rule |
|---|---|---|
| `one-spelling` | create | no active seat has this name. From `roles.clj`. |
| `a-person` | create, restate, park, unpark, merge, retire | the principal's type is human, or the principal is a delegate: an agent the identity gate marked `acts-for`, which is a person signed in through a tool (`spec-connector-door.md` § 3). A bare agent is refused. The precedent is the `actor_type` check on the member row in `members.clj`. |
| `not-a-sitter` | create, restate, merge | the actor holds no live grant that cites this seat, or the `into` seat. The refusal names the remedy `seat/restate`: the person who opened the seat restates it, or gives it a `delegates` ceiling so its own restates are held for their tap. |
| the four scope guards | create, restate | the scope names only kinds, actions, filter fields, and non-private kinds the registry declares |
| `drop-inside-scope` | create, restate | each `substitute_drop` entry is inside `scope` |
| `ttl-within-standing` | create, restate | `standing_ttl_seconds` is not more than `reentry-standing-ttl-seconds` |
| `held-for-active-models` | create, restate | each model in the two lists is active, and each `connector:<client>` names a delegate client the engine signs in |
| `walk-names-a-kind-in-scope` | create, restate | `walk` names a kind the scope admits, and one of three narrows it: that kind's scope entry carries a `filter`, or the kind declares a `:default-filters` over one of its own fields, or the seat names a `judgment` |
| `walk-leaves-its-filter` | create, restate | the walk can empty the collection it opens. A filter over `state` must come with a door in that same scope entry whose `from` includes the filtered state and whose `to` is another state. A filter over a data field is accepted when the walked kind declares a default filter of its own, which is what opens the collection on the work waiting; a kind that declares none is refused, because nothing in the declaration proves a row ever leaves a data filter. A seat that names a `judgment` is not judged here |
| `step-carries-a-note` | restate | a restate that changes `held_for` or `substitute_for` carries `note`, 1 to 240 characters. `note` is a transition input; the log's `inputs` column holds it, and no column is added. |
| `merge-target-is-active` | merge | `into` is active, and is not this seat |

**R-4.8** `not-a-sitter` is the human verdict the grant law requires.
A sitter must not widen its own seat. Its refusal says so in one
sentence: a sitter does not widen its own office, and an ask cannot
do it either, since an anchored ask on a seat grant carries no scope
(R-5.5) and an anchorless one mints a grant this sitting never wears
(R-5.5). It names `seat/restate` as the remedy: the person who opened
the seat restates it, or gives it a `delegates` ceiling (R-14) so its
own restates are held for their tap. `a-seated-ask-spells-no-scope`
(R-5.5) carries the same sentence and the same remedy.

**R-4.9** The seat row must be own-surface for its sitters, read-only:
a grant's audience can read the seat the grant cites, with no scope
entry. The precedent is the grant, which its audience reads.

**R-4.10** The charter is the residual. It must hold the judgment
the engine cannot say at a door, and nothing else. A sentence that
names a door the scope does not open is redundant: the door is
absent from the envelope, and absence is the rule. A sentence that
tells the model which door comes next is redundant: the envelope
offers only the open doors. A sentence that repeats a correction
the person has made more than once is a fence not yet written: the
fix is a guard, a filter, a door, or a reason string, and then the
sentence leaves the charter. The engine does not judge the charter's
words. The person does, with the sitting's counts in hand (section
11).

## 5. Requirements: the grant and the ask

**R-5.1** The `grant` kind must gain two optional fields: `seat`, a
seat ref, and `substitute`, a boolean. A grant with `seat` set must
hold no `scope`. A grant with `scope` must hold no `seat`.

**R-5.2** The router must resolve a seat grant's visibility from the
seat row at each request, in this order.

1. Load the seat. If the seat is not `active`, the grant scopes to
   nothing.
2. Read the session's model. If the grant is a full grant and
   `held_for` is not empty, the model must be in `held_for`. If the
   grant is a substitute grant and `substitute_for` is not empty, the
   model must be in `substitute_for`. Otherwise the grant scopes to
   nothing.
3. Sum `cost_usd` over the seat's closed sittings of the last seven
   days. If the sum is at or over `budget_usd_per_week`, the grant
   scopes to nothing.
4. Take the seat's `scope`.
5. If `substitute` is set, remove the `substitute_drop` entries.
6. Remove the `stale` entries.
7. Resolve as a scope grant resolves today.

Steps 1 to 3 are walls. A wall is hard: the grant scopes to nothing,
and the seat writes `halt` and raises the alert of R-7.7.

**R-5.3** The `extend` transition on a seat grant must change only
`expires_at`. There is no scope to merge.

**R-5.4** The `approval_request` kind must gain two optional fields:
`seat` and `substitute`. The three shapes of an ask:

| shape | fields | approval effect |
|---|---|---|
| bootstrap, scope | task, scope, expires_at | mints a scope grant, as today |
| bootstrap, seat | task, seat, substitute?, expires_at | mints a seat grant with `audience` = requester. The ask spells the seat's `name`; the mint resolves it to the seat ref and writes the ref on the grant. |
| extend | grant_id, task, expires_at | slides `expires_at` on the named grant |

A seated sitter (a principal `seat:<id>` whose seat the engine keeps)
may file the bootstrap seat shape and the extend shape, but not the
bootstrap scope shape: that grant would never be worn, since the
sitting wears its seat's grant and no other (R-5.5).

**R-5.5** The ask door must refuse: an ask with both `seat` and
`scope`; an extend ask with a `scope` on a seat grant; an ask that
names a seat that is not active; and, under the guard
`a-seated-ask-spells-no-scope` at create, an anchorless scope ask
(no `grant_id`, no `seat`, a `scope`) from a seated sitter. An agent
that merely holds a seat grant is not seated, and a person's own ask
and a seated sitter's seat ask stay allowed. The refusal is the
sentence of `not-a-sitter` (R-4.8) and names the remedy
`seat/restate`.

**R-5.6** `asks-are-short` must read the seat's
`standing_ttl_seconds` for a seat ask, and the 24-hour ceiling for a
scope ask.

**R-5.7** `model-may-sit` on `approval_request/create` must refuse a
seat ask whose requester's session model is not in the seat's list
for the ask's kind, full or substitute. The refusal names the list.
A seat's list may also name a connector client by the token
`connector:<client>` (e.g. `connector:waymark10-connector-claude`),
beside model refs: a delegate whose principal id starts with
`<client>:` passes for that list, here and at `resolve-seat`'s
`model_not_held` wall, without declaring a model. A session never
claims a model to pass; the seat's own list opts the connector in.

**R-5.8** `seat-has-one-sitter` on `approve` must refuse a full seat
ask while a sitting on that seat is open, naming the sitting. A
standing grant with no open sitting does not occupy the seat, and a
fresh seat grant revokes the sitter's older ones that no open sitting
wears. Substitutes are not limited.

**R-5.9** The approver's screen must show the seat's charter and
scope beside a seat ask, through the seat link. The approver
approves an office.

## 6. Requirements: merge

**R-6.1** `merge` must take `into`, a seat ref. The handler must:

1. fold `into`'s scope with this seat's scope through `merge-scope`,
   judge the fold with the four scope guards, and write it onto
   `into`;
2. fold the two `substitute_drop` lists the same way;
3. keep the larger `standing_ttl_seconds` and the larger
   `budget_usd_per_week`;
4. write `merged_into` on this seat and move it to `merged`.

**R-6.2** `merge` must not revoke grants and must not mint grants. A
grant that cites a merged seat scopes to nothing by R-5.2 and
expires on its own clock. Each moved sitter files a bootstrap ask for
`into`.

## 7. Requirements: the sweep

**R-7.1** The registry changes only at boot. `boot-revise!` must
judge each active or parked seat's `scope` with the four scope
guards after the kind fingerprints.

**R-7.2** For each seat that fails, the engine must write the failing
entries into `stale` through a concealed transition `mark_stale`,
system actor, logged, with the guard's own sentence as the note. A
seat whose recorded entries all resolve again has its `stale`
emptied through the same door: a report no longer true is removed.

**R-7.3** A stale seat must still serve the entries that are not
stale. The leash must not go dark.

**R-7.4** A stale seat must not be quiet. `waymark_discover` must
carry `doors.ask.seat` with `name`, `state`, `standing_ttl_seconds`,
`stale`, and `budget` (spent, limit, resumes_at). The seat's envelope
must carry a warning with the stale entries. A firing must say the
stale entries and the budget line first, before any other output.

**R-7.5** `restate` must clear `stale` when the new scope passes the
four guards. A `restate` whose scope still names a stale entry is
refused by the guards, with the entry named.

**R-7.6** The boot sweep must move a sitting left `open` for more
than two cadences to `abandoned`, with no tokens.

An interactive sitting has its own clock. The sweep must close an
open interactive sitting that has a tally and whose `tallied_at` is
older than the seat's `sitting_idle_seconds`, with the counts of the
last tally and the note `Closed by the sweep after {n} seconds
idle.` That sitting moves to `closed`, not to `abandoned`, because
the counts are real (R-12.25).

An open interactive sitting that has no tally, and that has waited
longer than `sitting_idle_seconds` after `started_at`, is
`abandoned`, as the rule above abandons a stale fired sitting. The
sweep records the absence of a bill, and not a bill of zero.

A FIRED sitting that served calls and then fell silent is the
exception: at expiry it is billed the served floor of spec-spend §4,
with `bill_basis` `estimated_from_calls`, a lower bound and not the
absence of a bill.

A fired sitting has a clock too. Every call the doors count against
an open sitting (a tool answered, a transition, a refusal, a tally)
stamps its `last_call_at`, and the sit stamps it at birth. The sweep
must abandon an open fired sitting whose `last_call_at` is older than
the seat's `sitting_idle_seconds`, with `closed_by` `sweep` and the
note `silent since {last_call_at}`. The two cadences above stay as
the outer bound.

A sitting's calls are the connector's (the owner's ruling,
2026-10-01). The connector is the one door that names the calling
sitting and keeps its tally, its refusals and its walls, so the stamp
above is written there. A sitter's call over plain HTTP is its
bearer's, the delegate's or the person's, and not the seat's: it
stamps no sitting, and there is no `x-waymark-sitting` header. A
delegate that presents a seat's grant as `X-Waymark-Grant` at the
HTTP door must be refused `403` with a sentence that names the
connector as the seat's door.

**R-7.7** A hard stop must raise an alert. The owner's ruling,
2026-09-17: the three walls of R-5.2 (the seat not active, the model
outside its list, the budget reached) stay hard, and each must reach
a person. The seat must carry a field `halt`, `{reason, since,
detail}`, that the router writes through a concealed transition
`mark_halted` the first time a request under the seat's grant meets
a wall, and clears through `clear_halt` the first time a request
passes again. Both are logged with the system actor. The feed must
carry a seat's `mark_halted` to the seat's approver as an item that
wants a tap, the way it carries an ask. `doors.ask.seat` must carry
`halt`. A firing must say the halt first, before any other output.
A halt is not a state: `park` and `unpark` are the person's, and a
halted seat is still `active`, so the wall lifts on its own when
the condition clears, and the alert says so when it does.

The line is a record of a wall. It is not a lock. A fired seat makes
no request of its own, so a line that only a request could lift stops
the seat until a person starts the Routine by hand. Three doors lift
the line, and each lift is logged:

- A `restate` that changes the input of a wall lifts the line of that
  wall, in the same transaction. A new `budget_usd_per_week` lifts
  `budget_reached`. A new `held_for` or `substitute_for` lifts
  `model_not_held`. The handler compares the input with the row; it
  does not sum the week. The next request judges the wall again, and
  writes the line again if the wall holds.
- `unpark` lifts `seat_not_active`. The state of the seat is the input
  of that wall, and `unpark` is the hand that moves it.
- The `fire` door judges the week's fuel again, with the sum of R-5.2
  step 3. The window rolls with no hand, and the door must see it. If
  the sum is less than the budget, the fire goes out, and the engine
  lifts the line through `clear_halt` after the commit.

The `fire` door does not judge `model_not_held` or `seat_not_active`.
The first needs the model that the session declares, and the second is
the choice of a person. The door refuses, and the sentence says which
door lifts the line.

## 8. Requirements: the substitute

**R-8.1** A substitute must not write the seat's memory. `self`,
`journal`, and `letter` are private own-surface kinds that no scope
can name, so the bar is a guard, not a scope entry.

The reason is continuity, not capability. The memory is the seat's
voice across sessions. A substitute that writes it writes in another
voice, and the next full sitter inherits it. The bar applies to every
substitute, whatever its tier. The audit is different: the transition
log records every act a substitute takes, with the model in the
actor, and no sitter can opt out of it.

**R-8.2** The visibility map must carry a `substitute` flag read
from the grant. The guard `not-a-substitute` must judge
`self/update`, `journal/create`, and `letter/create`. Its sentence:
"A substitute reads the seat's memory and does not write it. The
seat's own sitter writes here."

**R-8.3** A substitute can read all three kinds.

## 9. Requirements: the model kind

**R-9.1** The engine must serve a framework kind `model` in
`seats.clj`, `:nav :system`, with states `active` and `retired`.

**R-9.2** A model must have these fields.

| field | type | meaning |
|---|---|---|
| `name` | string, 1 to 64 | the API identifier, for example `claude-fable-5-1`, `claude-opus-5`, `claude-sonnet-5`, `claude-haiku-4-5`. One spelling. |
| `display` | string | the name a person reads |
| `vendor` | string | who serves it |
| `tier` | enum frontier, strong, economy | the rung on the ladder. The ordering is frontier, then strong, then economy. |
| `price_input_per_mtok` | decimal | dollars per million input tokens |
| `price_output_per_mtok` | decimal | dollars per million output tokens |
| `price_cache_read_per_mtok` | decimal | dollars per million cache-read tokens |
| `price_cache_write_per_mtok` | decimal | dollars per million cache-write tokens |
| `notes` | string | free prose |
| `sitter_key` | string, secret, optional | the chair key a session sends to `waymark_sit` when it has no key of a firing (R-12.37). Two doors write it. The engine never answers it. R-12.34. |
| `fire_url` | string, optional | the fire endpoint of this model's Routine. A person writes it. R-12.34. |
| `fire_token` | string, secret, optional | the token a fire carries. A person writes it. The engine never answers it. R-12.34. |

**R-9.3** A model must have the actions `retire`, `reactivate`, and
`reprice`. Each reprice is a transition, so the history of prices is
on record.

**R-9.4** The harness must declare the session's model. A session
is a signed token, not a row (`oidc.clj`, HS256), so the model is a
claim in the token, beside `actor_type`. `POST /auth/agent` and
`POST /auth/agent/renew` must accept `model` and mint it into the
token. A token with no claim has model null. The MCP `initialize`
cannot rewrite a cookie, so it is not a declaration door for a
session that binds through the agent door; that harness declares
at bind and at renew only (R-12.7). A keyed session declares
nothing itself: its claim is the schedule's `model` (R-12.15).

**R-9.5** The principal must gain `model`, read from the session. The
actor on each transition then carries it, in the `actor` column that
exists. No migration is needed for the log.

**R-9.6** The model is a claim the harness makes. The engine cannot
verify it. The document says so, and the check is against the
harness, which is the failure the essay describes.

## 10. Requirements: the sitting kind

**R-10.1** The engine must serve a framework kind `sitting` in
`seats.clj`, with states `open`, `closed`, and `abandoned`. `closed`
and `abandoned` are terminal.

**R-10.2** A sitting must have these fields.

| field | type | meaning |
|---|---|---|
| `seat` | seat ref | the seat woken |
| `member` | member ref | stamped from the principal |
| `model` | model ref | stamped from the session |
| `grant` | grant ref | the grant worn |
| `started_at` | instant | when the model started |
| `ended_at` | instant | when the model stopped |
| `input_tokens`, `output_tokens`, `cache_read_tokens`, `cache_write_tokens` | int | the harness's exact counts, summed over the sitting |
| `turns` | int | the number of model turns |
| `harness_session` | string | the harness's id for the session that sat. Written at `create` from `waymark_sit`, or at `close` from the hook's report (R-12.17). |
| `transitions` | int | committed transitions under the grant while the sitting was open. The engine counts. |
| `refusals` | int | 409s served under the grant while the sitting was open. The engine counts. |
| `served` | map from tool name to a map of `calls`, `bytes` and an optional `dropped`, each an int of 0 or more | what the MCP door answered this sitting, tool by tool: `calls` is how many times the door answered that tool, and `bytes` is the UTF-8 length of the text of those answers. `dropped` is the bytes the door removed because a caller asked for a smaller answer; a tool nobody shaped carries no `dropped`. The keys are open, and the map starts empty. Engine-written on each answer, on an open sitting only; no door writes it. R-10.6a. |
| `mode` | enum `fired`, `interactive` | the seat's mode, copied at birth. Engine-written. R-10.8. |
| `person` | string, optional, up to 200 | the member the delegate acts for, when the sitter is a delegate. Engine-written. |
| `fire_key_hash` | string, secret, optional, up to 64 | the SHA-256 of the key of the firing that opened this sitting, base64url and unpadded. The engine keeps the hash and never the key. The same session can sit again in this sitting with that key, and the hash answers only while the sitting is open. Engine-written by the sit that spends the key, as a maintenance write, on an open sitting only. The engine never answers it. R-12.37. |
| `tallied_at` | instant, optional | when the harness last tallied this open sitting. Engine-written. R-12.25. |
| `walked_rows` | list of row ids, optional | the rows of the walk that the sit handed this sitting. They are this sitting's own until it closes: a second open sitting walks past them, whether it is of this seat or of another seat that walks the same kind, and a re-sit is handed them back. Engine-written at the sit, on an open sitting only. |
| `walked_nothing` | boolean, optional | `true` when the sit handed this sitting no rows and the sitting holds no `walked_rows`. It covers these causes: no queue was read, because the seat walks no kind or its grant does not admit the kind; the queue held no rows under the walk's filter and the seat's grant; every row the queue offered was left out, because another open sitting holds it, of this seat or of another seat that walks the same kind, or its change is stuck; the queue held rows and none was free to hand. It does not cover a seat at a wall: a halted sit is stamped with `halted` and not with this field. A re-sit that is handed a row takes the stamp off. Engine-written at the sit, on an open sitting only. |
| `walked_nothing_why` | string, optional, up to 480 | one sentence beside `walked_nothing`: the cause, and each row left out with its reason. Engine-written at the sit, and taken off with `walked_nothing`. |
| `halted` | map, optional | the wall the sit found its seat against: `wall` (string, up to 64), which wall; `detail` (string, optional, up to 480), the sentence that says why; `lifts_at` (string, optional, up to 64), when the wall lifts, absent when no roll of the window lifts it. A halted sit is stamped with this field in place of `walked_nothing`, because it was not let walk. A re-sit that is not halted takes the stamp off. Engine-written at the sit, on an open sitting only. |
| `cost_usd` | decimal | written at close, and again at each tally of an open sitting (R-12.27) |
| `prices` | map | the four prices used at close, or at the last tally |
| `note` | string | one sentence on what the sitting did |

**R-10.3** A sitting must be own-surface for its member, with the
actions `create`, `close`, and `abandon`. The session opens it
before it reads the queue, and the harness's hook closes it when the
session ends (R-12.5). An interactive sitting has a fourth action,
`tally`, which the harness's hook opens on each turn (R-12.25).

**R-10.4** `close` must take the four token counts and the turn count.
The handler must read the model's prices at that moment, compute
`cost_usd`, and write the prices used beside it. A reprice later
must not change a closed sitting.

**R-10.5** The engine must not estimate tokens. Counts are the
harness's, from its report or from its transcript, and a transcript
bill is marked.

**R-10.6** The engine must count transitions and refusals. The
router must find the open sitting for the request's grant, one
lookup by `grant` and state `open` under an index on `grant`, and it
must add one to `transitions` on each committed transition and one
to `refusals` on each 409 it serves. The rule holds at every door
the engine serves, the HTTP door and the MCP door alike: one 409 at
either door counts one refusal. A request with no open sitting
counts nothing. The harness does not report these. No refusal log
exists today; this counter is the first record of a refusal as
fuel.

**R-10.6a** The engine must count the bytes the MCP door serves. The
sitting carries `served`: a map from the tool name to `calls` and
`bytes`. `calls` is how many times the door answered that tool.
`bytes` is the UTF-8 length of the text of those answers. The map
starts empty.

The door adds one call and its bytes on each `tools/call` it answers.
It counts an allowance and a refusal in the same way, because the
model reads both. It finds the sitting as R-10.6 does: one lookup by
`grant` and state `open`, under the index on `grant`. A call from a
session with no open sitting counts nothing. The count is a
maintenance write, as the two counters above are: the document only,
no transition, one write for each call. The `close` freezes `served`.

The bytes of `waymark_power` count as the bytes of any other tool.
Gate's answer goes through the door word for word, so the door sees
its size.

The engine counts bytes and not tokens. It does not run the model, so
it cannot count tokens truthfully. A reader divides by four. No price
is attached to `served`: the bytes are the engine's own record, and
the cost is the harness's.

**R-10.7** The sitting collection must be filterable by `seat`,
`model`, and `started_at` after, so these are each one query: fuel
per seat per week against its budget; fuel per model; refusals per
seat per week; cost per transition; the fixed cost of a seat, as the
sittings that wrote nothing.

**R-10.8** The mode is the seat's, not the principal's. The owner's
reading of 2026-09-17: the seat says who sits in it. A seat's `mode`
is `fired` or `interactive`, and the default is `fired` (R-4.2). A
fired seat keeps the behavior of section 12: a cadence, a person's
fire, and a wake each start a sitting. An interactive seat has no
cadence, and nothing fires it. The engine mints no schedule row for
it, the wake consumer passes it by, and its `fire` door is refused
(R-12.20).

A delegate opens an interactive seat's sitting: an agent the identity
gate marked `acts-for`, which is a person signed in through a tool.
A Routine's run is a bare agent, and `waymark_sit` refuses it at an
interactive seat: ``The seat `{name}` is an interactive seat. A
person sits here.`` A fired seat admits both, as it does today.

The sitting takes its `mode` from the seat at birth, and the engine
writes it. The sitting also holds `person`, the member id the
delegate acts for. `waymark_sit` answers the mode, so the harness's
hook learns it from the sit's answer (R-12.26).

The sitter is the seat's member in both modes, so the seat's grant,
the walk, the budget and the ceiling apply the same way. The ladder's
audit chair is therefore a second seat, with the same charter and the
same scope, in the interactive mode, and the ledger compares a seat
with a seat. The ledger reports the two modes in two columns, and a
step-down judgment (R-11.4) compares a fired sitting with a fired
sitting.

## 11. Requirements: the ladder

**R-11.1** A seat opens on the model the person names. The advice
of this document: a new seat, whose judgment is not yet known,
opens on a frontier model. The first weeks find out what the
judgment is.

**R-11.2** A step is a `restate` that changes `held_for` or
`substitute_for`. `step-carries-a-note` (R-4.7) makes each step a
record: the model before, the model after, and the reason, in the
transition log.

**R-11.3** The house must answer these questions about a seat over
a window, each as one query over rows that exist.

| question | query |
|---|---|
| what did it cost | sum of `cost_usd` over closed sittings |
| what did it do | sum of `transitions` |
| where did it hit the law | sum of `refusals` |
| what did it get wrong | corrections: transitions by a person on rows whose previous transition's actor is the seat's sitter |
| what did each thing cost | cost divided by transitions |
| which model did it | group by `model` |
| which tool served the bytes | sum of `served` by tool over closed sittings |

**R-11.3a** The seven answers must be one call. `GET
/api/seats/{id}/ledger?since=` must return them for the window, and
`waymark_discover` must name the route under `doors.ask.seat`. The
corrections answer is a window over the transition log (each row's
previous transition, by `resource_id` and `id`), which no query
serves today; it is new, and it is the one query the ladder cannot
do without.

**R-11.4** The audit is the truth. The transition log holds every
act a sitter took, with the model in the actor, and the person reads
it. The counters of R-10.6 and the answers of R-11.3 are data beside
the audit, not verdicts: they point the person at the sittings to
read, and they prove nothing on their own. A step down holds when
the person, reading the audit of the sittings that followed it,
says it holds. The advice of this document is to read five. A step
down that does not hold is reversed by one `restate`, with a note.

The owner's ruling, 2026-09-17: so long as what was done is audited,
the refusal and correction counts need not mean anything by
themselves. They are kept as data, used where they show a signal,
and dropped when they do not. Nothing in this document may make a
decision from a count alone.

**R-11.5** A refusal the audit confirms is a waymark defect. A
refused door is a rule the model paid to learn, and some refusals
are the lazy-loading contract working as designed: the model hit
the law and then followed its reason. The count per seat per week
says where to read; the audit says which refusals repeated on one
door, or were not followed. Those are the backlog for the fence
census (leg 2, waymark-fp62.2) and for priming on demand (leg 3,
waymark-fp62.3). A refusal that repeats has one of three fixes: the reason string says what to do instead, a filter
hides the row the door does not apply to, or the door is absent
from the envelope in that state. A line in the charter is not a
fix.

**R-11.6** A correction that repeats, and that the audit shows was
a reversal of the sitter's verdict rather than a person's change of
mind, is a fence not yet written. The fix is law: a guard, a filter, a door, or a source that drops the
row before the model sees it. After the fix, the charter loses the
sentence that covered it (R-4.10). The frontier model's work in the
house is this: it turns a repeated correction into a rule once, and
the economy model obeys the rule at the price of a door.

**R-11.7** The floor is reached when the next step down does not
hold. The seat stays one rung above it. A seat whose floor is the
frontier is not a failure; it is a seat whose judgment is real.

## 12. Requirements: the schedule

**R-12.0** The seat is the only thing a person manages. The owner's
ruling, 2026-09-17: remove the Routine as a thing a person edits,
and give the seat a link to a resource that represents the means by
which a sitting is created. That resource is a framework kind
`schedule`, one row per seat, owned by the engine and linked to the
harness's own scheduler: a Claude Routine, a scheduled Jules
session, or a cron. The engine fires it; it does not mirror a copy
out or read one back, because the Routines API is fire-only
(R-12.18). The house does not write a loop script.

**R-12.1** A `schedule` must have these fields.

| field | type | meaning |
|---|---|---|
| `seat` | seat ref | the seat this schedule fires |
| `provider` | enum claude_routine, jules, cron | which scheduler holds the external copy |
| `model` | model ref | the model the firing starts. Defaults to the first of the seat's `held_for`; a person can restate it, for a substitute day. |
| `fire_url` | string, optional | the Routine's fire endpoint. A person writes it (R-12.18). |
| `fire_token` | string, secret, optional | the token a fire carries. A person writes it. The engine never answers it. |
| `last_fired_at` | instant, optional | when the engine last fired the Routine. Engine-written. |
| `last_run_url` | string, optional | the provider's page for the last run. Engine-written. |
| `wake_pending` | boolean, optional | a match waits for the damper to lift (R-12.22). Engine-written. |
| `wake_fired_at` | instant, optional | when the engine last fired the seat for a matching transition (R-12.22). Engine-written. |
| `wake_due_at` | instant, optional | when a waiting wake may go out, for an entry that settles (R-12.22). Engine-written. |
| `wake_first_at` | instant, optional | when the first match of the waiting settled wake came; `wake_due_at` is never asked past it plus the entry's `max_wait_seconds` (R-12.22). Engine-written. |
| `last_halted_wake` | instant, optional | when a matching transition last found the seat's week of fuel spent; that wake waits as `wake_pending` until the window rolls. Engine-written. |

States: `pending` (no copy yet), `live`, `paused`, `broken` (the
adapter could not reach the provider; the note says why). The seat
row must carry `schedule`, a schedule ref, engine-written.

**R-12.2** The engine must create the schedule row when a seat is
created, and the adapter must then create the provider's copy from
the seat and the schedule: the seat's `name` as the copy's name, the
seat's `cadence_seconds` as its cron, the schedule's `model` as its
model, and the fixed prompt of R-12.3. A `restate` of the seat's
`name` or `cadence_seconds`, or of the schedule's `model`, must push
the copy again. `park` must pause the copy; `unpark` must resume it;
`retire` and `merge` must delete it. The push is a post-commit
effect at the wire boundary, the same seam as `approval-effects!`,
and the same open question (waymark-442.14) applies to it.

**R-12.3** The copy's prompt must be a pointer and a walk rule, not
a copy of the charter. The prompt for a seat is this, with the
seat's name in it, and it never changes after the copy is made:

> You sit in the seat `{name}`. Read the seat row with `waymark_get`
> and do what its charter says. Take only the doors the envelope
> offers. When the seat says halted or parked, say why and stop.

The charter stays on the row, so a `restate` changes what the next
firing does with no push at all.

The read-back is removed. The Routines API fires a Routine and does
nothing else, so there is no copy for the engine to make and none to
read back; the schedule carries no `drift` (tickets 274a4150 and
28814005), and R-12.18 is the rule. The link is the by-hand path: a
person makes the Routine, writes this prompt into it, and gives the
row the fire URL and the token.

**R-12.4** Each firing is one sitting. A firing must read
`doors.ask.seat` first. If the seat carries `halt`, or is parked,
the session must say the reason and stop before it reads anything
else. The reason is the sitting's `note`.

**R-12.5** The session must open a sitting before it reads the
queue, and the harness must close it with the exact token counts
when the session ends. The session cannot count its own tokens, so
the close is a hook of the harness, not an act of the model. The
hook is Claude Code's Stop hook. It reads the transcript's usage and
posts it to the close door. R-12.17 gives the rule.

**R-12.6** `sitting_budget_tokens` is the copy's ceiling, through
whatever knob the provider has. If it has none, the walk rule caps
the rows per firing (`rows_per_firing`, R-12.9), and the sitting's
`note` says when the cap was hit.

**R-12.7** The leash keeper (`scripts/standing-agent-tick.sh`) stays
as it is: it renews the session, files the extend-ask as
`{grant_id, task, expires_at}` with no scope when the grant cites a
seat, and writes the cookie the firing's session uses. It must
declare the schedule's `model` at bind and at renew (R-9.4). It
starts no model, and it does not need to.

**R-12.8** The schedule's `model` is the declaration. A firing whose
session declares a model outside the seat's list meets the wall of
R-5.2 and the alert of R-7.7. That is the harness bug the essay
describes, caught at the door. A linked schedule (R-12.18) is not
pushed, so the Routine keeps the model it was made with when the
seat steps down. The seat's first `held_for` is the declaration, and
the person keeps the Routine's model equal to it by hand; the engine
cannot read it back, so the wall is the only check.

**R-12.9** When the seat has `walk`, the firing walks. The session
reads the queue (the kind's collection under its default filter),
and for each row takes the one door the envelope offers, then the
next door, until the row is at a leaf. Then the next row. It stops
when the queue is empty or when it has moved `rows_per_firing` rows.
`rows_per_firing` is a field on the seat, default 20. One sitting
covers the firing.

A provider's firing is one session, not one turn per row, so the
rows of one firing share one context. Each turn reads the whole
context again; the twentieth row costs more than the first, and its
decision is made with nineteen other rows in view. The cap bounds
both. The one-row-per-session form comes through the fire door
(R-12.21). A fire carries the row's id as its text, and that firing
walks the one row. The engine fires the seat, so no source needs
fire code. The trial week measures cost and corrections by row
position, and that decides whether the cap is enough.

**R-12.10** The prompt must give the model nothing beyond the
pointer, the walk rule, and the engine's own answers: the seat row,
the envelope, the discover document, the schema, the refusal. No
rules file, no document from `docs/`, no law ahead of time. When a
firing fails for want of a rule, the fix is in the engine (R-11.5),
never a line in the prompt. This is the lazy-loading contract.
Without it the ladder does not descend, because the prompt grows to
cover what the engine should say.

**R-12.11** The adapter's credential is a power. A provider's token
is held the way a Gate power's reach is held: by the engine, named
in the capability registry as `schedule.write` for that provider,
never on a grant a sitter can wear. A deployment with no token for a
provider serves the schedule kind with that provider `broken` and
its note saying so, which is a boot that says so rather than one
that fails.

The fire token of R-12.18 is not this credential. A person writes it
on one schedule row, and it opens one Routine. The engine holds it
as it holds `sitter_key`: written by one door, never answered, never
filtered on, and never in a transition's recorded inputs.

### 12.1 The keyed session

The owner's ruling of 2026-09-17: the Routine that drives a seat is
a Claude Routine with the engine's own connector attached, and the
person gives it a key in its instructions. The key, with the
connector's own credential, makes that session the seat's sitter.

The problem it solves. A person signed in through the connector is
one delegate per tool and person (`spec-connector-door.md` § 3).
Every session that person's tool opens, a Routine's or a chat's,
arrives with the same bearer and resolves to the same delegate. A
credential cannot tell the clerk's firing from the person's chat.
A key the person pastes into one Routine can.

**R-12.12** A seat must have a field `sitter_key`, secret, written
only by two doors: `offer_key`, which takes the key from the person
and stores it, and `revoke_key`, which clears it. Both doors are the
person's, guarded by `a-person`. A create or restate that carries
the field is refused. The person mints the key by machine, 128 bits,
and pastes it into the Routine's instructions. The engine never
answers a key. The precedent is the member's re-entry credential.

**R-12.13** The MCP door must keep a session. `initialize` answers
an `Mcp-Session-Id`, and the client sends it on every later call. A
call that names a session the engine does not know is answered 404,
which is the transport's own word for start again. A client that
sends no session id is served as before, stateless.

**R-12.14** The MCP surface must serve a fixed tool `waymark_sit`
that takes the key. It binds the calling session to the seat when
three things hold: the call carries a known session id, the caller
is a delegate, and an active seat holds this key. The call can also
carry `session`, the harness's own id for this session. The engine
then makes the sitting with `harness_session` set to that id, and
the report of R-12.17 pairs to this sitting by it. A failure of any
one is a refusal in a sentence, and the key's refusal is uniform:
no seat answers this key. A leaked key without a person's bearer
opens nothing.

**R-12.15** A bound session is the seat's sitter, not the person's
delegate. The sitter is a member row of its own, id `seat:{seat
id}`, actor type agent, acting for the person, provisioned at the
first sit. It wears a seat grant the engine mints at the first sit,
because the person handing over the key is the approval, with the
seat's `standing_ttl_seconds` as its leash. Its model claim is the
schedule's `model` (R-12.8). The bind opens the seat's sitting, or
reuses the one already open under the grant, because no leash keeper
stands behind a Routine's firing to open one. From the bind until
the session ends, every call resolves to the sitter: the router
counts transitions and refusals against that sitting, and R-5.2's
walls apply. The first firing on production (2026-09-17) showed the
gap: the sitter moved rows as itself, on the schedule's model, and
no sitting counted them. The person's other sessions carry no key and
stay the person's delegate, with the seat's levers.

**R-12.16** The bind is held in the engine's memory for the life of
the session, at most eight hours, and dies with a restart. A session
that loses its bind is told 404 and starts again: it initializes,
sits with the key once more, and continues. Nothing about the seat,
the sitter, or the grant is lost, because those are rows.

**R-12.17** The harness must close the sitting. The repository that
the Routine clones carries a Stop hook in its `.claude/settings.json`.
The Routine attaches the seat's place and not the code: a repository
that holds that hook, its settings and a short note, mirrored from
the branch `seat` of this repository. A Routine's firing is one
prompt, so the session raises one Stop event, at its end. The hook
reads the session's transcript. It sums the usage of each API
response, in the session and in each subagent beside it. On every
event it reports those counts through the usage door, with the
transcript key the sit answered (spec-spend.md §3). At a fired run's
last Stop it then posts the four token counts and the turn count to
`POST /api/-/sittings/close`. The door also takes the seat's key in
the header `Waymark-Seat-Key`, and finds the seat by that key. The
engine then closes that seat's open sitting through the sitting's
own `close` door (R-10.4), so the handler reads the model's prices
and writes `cost_usd` at that moment.

The body carries `harness_session`, the harness's id for the
session, and the sitting keeps it as a field (R-10.2). The engine
pairs the report to the sitting by `harness_session` first. When no
open sitting of the seat carries that id, the engine closes the
seat's newest open sitting that carries no id. A sitting that
carries an id has a report of its own coming, so a report that
names a different run does not close it. When every open sitting
carries an id, the engine closes the newest.

The door also takes the transcript key (spec-transcript.md R-4.5) in
the header `Waymark-Transcript-Key`, when no seat key is presented.
That key names one sitting, so no pairing rule runs: the engine
closes that sitting through the same `close` door, as its seat's
sitter. A fired run holds no seat key, because its firing's key is
spent at the sit, so its hook closes this way, after the transcript
upload and the usage report. The hook never holds the stop: a close
that misses is one line on the error stream, and the counts are in
already through the usage door.
The door is outside the require-auth gate for a POST, as the
transcript door is.

The door gives four answers. It answers 200 with the closed sitting
and its `cost_usd`. It answers 404 with `No seat answers this key.`
when the key is wrong or absent, a seat key or a transcript key
alike; the refusal is uniform, as R-12.14 makes it. It answers 409 with ``The seat `name` has no open
sitting.`` when a second report comes in, or when nothing sat. It
answers 422 when the body is malformed.

**R-12.38** The engine must serve a seat's inbox at
`GET /api/-/sittings/inbox?after=<event>&wait=<seconds>`, beside the
transcript's door. The key is the sitting's inbox key, which the sit
answers in `inbox {url, key}`, in the header `Waymark-Inbox-Key`. The
key finds its sitting among the open sittings, by hash. The door is
outside the require-auth gate for a GET, as the transcript door is for
a POST.

An interactive seat that states no `inbox` has one by default, derived
and never stored: every action of `ticket`, `change`, `held_call`,
`approval_request`, `seat` and `sitting`. A fired seat has an inbox
only when it states one. A sit that reuses the open sitting for the
same harness `session` mints a new key and leaves the earlier keys
answering, so a stream is not cut; a new sitting gets a fresh key, and
the close of a sitting ends every key of it.

- The door reads the transition log after the event `after` names.
  With no `after`, it reads from the sitting's start. With
  `after=now` it answers at once, with no event, and
  `Waymark-Inbox-After` names the log's newest event: a tail of a
  long-open sitting begins at the present. That event, and the start
  of a sitting the log does not know, is read under every write still
  in flight, so no lower event lands behind the cursor: while a write
  is in flight it is the newest event below that write, and the tail
  then serves the events above it. When the log has no event below
  the writes in flight and does not settle, the door answers 503
  `inbox-unsettled` and names no cursor, and the caller asks again.
- It keeps only the transitions whose kind the seat's `inbox.only`
  names, with an action that kind lists; an empty list is every
  action. It keeps only the kinds the sitting's grant can read. It
  never serves this sitting's own `sitting` row, and never a
  `transcript` or a `transcript_entry`.
- It answers 200 with newline-delimited JSON, one line for each event:
  `kind`, `id`, `action`, `from`, `to`, `summary`, `at` and `event`.
  `event` is the log's own id, the value the next `after` names. The
  header `Waymark-Inbox-After` names the last event the door read,
  matched or not, so a tail whose answer was empty can go on from it.
- A line carries `cue` when a cue of the seat's `inbox.cues` matches
  the event. A cue matches by its kind and its action, and an empty
  list is every action. A cue that states a `filter` matches only when
  the row, as it stands when the door serves the line, is under that
  filter. `cue` is the notes of every cue that matches, in the cues'
  order, joined with ` · `. A line that no cue matches has no `cue`.
  Cues never change which events the door serves.
- `wait`, from 0 to 25, holds the request. The door answers as soon
  as a matching event lands, or answers empty when the wait runs out.
- It answers 401 with `No open sitting answers this inbox key.` when
  the key is absent or wrong, when a later sit replaced it, or when
  its sitting has ended. It answers 422 when `after` or `wait` is not
  a whole number in its range.

The key is a header, and not a bearer. The identity layer reads a
bearer as an OIDC token, so a key in that place is refused before
the door sees it. A header is also what an environment's stored
credential can add: the proxy writes it after the request leaves the
container, so the key never enters the session.

A connector reaches no HTTP path, so the MCP tool `waymark_inbox` reads
the same inbox for the session's open sitting (ticket 2a2efae1). It
answers the events the door would serve, oldest first, with the same
fields, under the same match: `only`, the held calls, the domain, the
seat's scope and the cues. With no argument it answers the events after
this sitting's last pull, through the tool or the door. A first pull
begins where the inbox hint's count began when the hint counted events,
and otherwise at the log's newest event, never at the sitting's start.
`after` takes the `after` of an earlier answer. An answer carries at
most 50 events, fewer with `limit`; when more wait it says
`more: true` and `remaining`. It answers at once and never waits. A pull
begins the hint's count again, and the hint on an MCP answer says to
call `waymark_inbox`.

A session bound to no sitting, with no open sitting under its grant,
whose grant cites a seat (a chat that holds a seat from a seat ask)
has that seat's inbox (ticket b17a1915). `waymark_inbox` answers it
under the same match and with the same fields, and its answers carry
the same hint under the same window. The engine opens no sitting for
it: a chat has no end, and a sitting's budget, judge and health checks
are a run's. Each connector session keeps its own cursor, so two chats
of one person each see an event. A session's first read begins where
the last chat of the same delegate under the same grant pulled
through, and otherwise 24 hours back on the engine's clock. The
cursors live in the engine's memory beside the hint's: a restart
forgets them, and past 1000 the table starts over, so the next read
begins as a first read does. A session that sits in no seat and whose
grant cites none is answered `You sit in no seat and your grant cites
none, so you have no inbox. A session has an inbox when it sits in a
seat or when its grant cites one.` and no events.

The hook reads no variable and no credential from the environment,
so an environment that takes the repository only is enough: the
transcript key the sit answered opens the usage door and the close.
Only a fired run's last Stop closes. A Stop while an agent the run
launched in the background is still out, and every `SubagentStop`,
reports and does not close. The hook never holds the stop, and it
never hands the counts to the session to close through the
connector: the bill is the hook's alone. Its stdout stays empty,
because the harness reads stdout as the hook's decision. The hook is
silent when the transcript shows no sit, and when it already shows a
`close` on the sitting.

The harness raises a second event. `SessionEnd` comes one time, when
the session ends. The repository's `.claude/settings.json` carries an
entry for it, which runs the same hook script with the argument
`end`. That event uploads the last transcript lines and reports the
counts once more; it closes nothing. A fired sitting is closed by its
last Stop, and an interactive sitting is left to the sweep (R-12.25).

A sitting that gets no report is still the sweep's. The sweep
abandons it after two cadences, with no tokens (R-7.6). The counts
of transitions and refusals stand.

**R-12.28** The sit must answer the walk. When the seat names a
`walk`, the answer to `waymark_sit` carries `walk`: the seat's
charter, and the rows. The rows are the rows of that kind, under the
seat's filter on that kind, or the kind's default when the seat names
none. The filter the seat names is the `filter` on the scope entry
that opens that kind. The seat row carries no filter of its own. The
rows come back under the kind's own default sort, and there are not
more of them than `rows_per_firing`. The engine reads them as the
sitter, under the seat's grant, through the same route
`waymark_query` uses. A row that the grant does not admit is absent;
the sit does not refuse it (R-10.6). Each row carries its summary
projection and the doors its envelope offers. Each door carries the
name of its action and the input the sitter must give. A door with
`safety.confirm` also carries the sentence to echo back. The sitter
therefore does not call `waymark_discover`, `waymark_schema`,
`waymark_query` or `waymark_get` before its first `waymark_invoke`,
and the note in the answer tells it so. A seat that walks nothing
answers no `walk`, and its note points at the seat row. A seat at a
wall scopes to nothing, so its queue is concealed and the answer
carries no `walk`. The bytes of this answer count on the sitting,
under `waymark_sit`, as the bytes of every other tool count
(R-10.6a). `rows_per_firing` and the size of one summary bound the
answer; a seat whose answer is too large is a seat the person
restates.

A seat therefore walks a kind that declares no default filter, which
it could not do before. The scope entry says which rows the seat
walks. The same entry says what the seat may do to them. So one map
says what the seat sees and what it walks, and a row that leaves the
filter leaves the seat's sight in the same commit. The guard
`walk-leaves-its-filter` asks that the seat can move a row out of
that filter (R-4.7).

**R-12.29** The sit must answer the bench for a code seat. When the
seat's walk is `change` or `ci_run`, and the first row of the walk
names a change, the answer to `waymark_sit` carries three more
things. A seat that walks `ci_run` and holds NO bench power is not a
code seat: it reads the run and writes a verdict, so its sit answers
no `change`, no `bench` and no `bench_note`, and the rig is asked for
nothing. The CI failure classifier is that seat
(docs/routines/ci-classifier.md). Its scope names the three classify
doors of `ci_run` and the change read-only, and nothing else: it
labels a red run and it changes no code. `reclassify` is the person's
correction and is not grantable, because the corrections after a
verdict are how this seat's judgment is measured. `bench` is the worktree the engine made before it answered:
the repository, the branch, the base branch, the head commit, and how
many paths are different from the head because an earlier sitting left
them. The engine makes it with one call to the bench rig's `prepare`,
with its own hand and not with the seat's — `prepare` is on no
capability token, so no scope can name it and `waymark_power` refuses
it.

`bench` must also carry `tools`: a map from each bench power the seat's
scope names to the tool name the power door resolves it to, such as
`bench.read` to `bench__read`. A power the scope does not name is
absent. A power the server maps to more than one tool is absent,
because that power names no single tool. The seat must read from this
map the name it calls the bench with, and the seat's instructions must
name no spelling.

The branch is the change's head branch, or the repository policy's
branch pattern with the change's own id in place of the `*`; there is
one branch for each change, so a second sitting finds the work the
first one left. `orientation` is the path of the document the seat
reads first, from the same policy, and `docs/orientation.md` when the
policy names no other. The engine answers that path only when the file
is in the worktree. It reads the path once with the rig's `read`, with
its own hand. A refusal, a dark rig and a worktree the rig did not
make each mean the file is not there, and the answer is then one
sentence in place of the path: "This repository has no orientation
file. Submit means: " and the `submit_means` sentence. A path to a
document that is not there costs the seat one call and a refusal to
reason about; the sentence costs it nothing.
`submit_means` is one sentence made from the
policy: whether a push opens a pull request, who merges it, how many
lines one change may have, and how many rounds this change gets. The
model chooses none of these. If the rig does not answer, the sit
answers no `bench` and a `bench_note` sentence, and the walk still
rides: a sitting that cannot reach the bench can read its rows and say
so.

A refusal is an answer. The rig refuses a `prepare` with the refuser's
name, the command it would not run, and the reason. The sit must carry
that reason in `bench_note`: "The bench refused to open the worktree:
<command> — <reason>." The seat then stalls the change with the
reason, and a person reads the cause on the row. The sentence for a
bench that said nothing is for a rig that threw and for a rig that
answered nothing at all.

A refusal whose reason is a network error is not carried at once. The
sit waits a short time and asks for the `prepare` one more time. A
good answer then gives the `bench` and no `bench_note`. A second
refusal is carried as written above.

**R-12.30** A bench grant must be able to name less than the whole
rig. The bench has five powers: `bench.find`, `bench.read`,
`bench.edit`, `bench.pull` and `bench.feedback`. A seat's scope entry
for a bench power may carry a `filter`. The filter names `repo`, or
`path`, or both. `bench.pull` and `bench.feedback` name `repo` alone.
A path cannot narrow a whole checkout, and it cannot narrow a whole
branch. A comma in a `repo` value means "any of these repositories".
A `path` value is a comma list of
globs in the rig's deny grammar, where `*` matches any characters,
slashes included, `?` matches one character, and a glob also matches
the last part of the path alone. The engine judges the filter
when a person writes the scope, and refuses a field the server's
`powers` entry does not list in `constraints`. The power door judges
the filter again on every call. A call outside every entry refuses
with a 403 and reaches no rig. A call that names no path reaches the
rig with the filter's globs as `allow`. One power may carry more than
one filtered entry, and the door admits a call that any entry admits.
A seat's scope entry is a grant entry, so a seat narrows a bench power
with no rule of its own.

The ENGINE decides `allow_protected`, and never the caller. The rig
refuses a write under `.github/` or `.claude/` unless the call carries
`allow_protected: true`. A workflow reads the repository's secrets and
a `.claude/` hook runs in every session that opens the repository, so
the power door drops any `allow_protected` a caller sends on a bench
call. It sets the flag on a `bench.edit` call only when every one of
the call's `path` and `move_to` that lies under `.github/` or
`.claude/` matches a `path` glob of a filter map that admits the call,
and that glob itself starts with `.github/` or `.claude/`. A `*` or
`**` glob never counts, and neither does a path with a `.` or `..`
part. Otherwise the rig refuses. A seat that must write
`.github/workflows/test.yml` names it in its `bench.edit` filter, for
example `{"repo": "ckopsa/waymark-doors", "path":
".github/workflows/test.yml"}`.

The engine must also name the office on each bench call. A call
through `waymark_power` from a bound session carries `seat` and
`sitting`, which are the ids the sit bound. A session with no bound
sitting carries neither. The rig holds no seat between calls, so the
engine names the office on every call. See
`docs/spec-mcp-servers.md` § 4 for the `constraints` a row must list
before a filter is legal at all.

**R-12.31** The sit must answer what the submit caused. This rule is
for a code seat, as R-12.29 is. A seat submits a change. The checks
then go red, or a reviewer asks for a change. The next sitting must
read both. The rig gathers both with its `feedback` tool.

The engine reads the change of the walk. A change has a submit behind
it when it names a `head_branch` and a `number`, or when its `rounds`
is one or more. A change the engine minted for a walk row (R-12.32)
names a head branch from its birth and has no pull request, so a head
branch alone is not a submit. The engine must then call the rig's `feedback` one time. The
engine calls with its own hand, and not with the seat's. The call
gives `repo`, `branch` and `log_bytes` 2048. The repository and the
branch are the worktree's, from the `prepare` of R-12.29. The engine
must not call `feedback` when the rig made no worktree. The engine
must not call `feedback` for a change with no head branch and no
round. A branch nobody pushed has no pull request and no pipeline.

The answer to `waymark_sit` then carries `feedback`. `feedback` has
three parts. `pull_request` is the pull request of the branch: its
number, its state and its url. `pull_request` is empty when the forge
has no pull request for the branch. `findings` is the rig's list. Each
finding carries `source`, `severity` and `message`. A finding also
carries `locations` when the rig named locations. `findings` holds not
more than 40 findings. The engine must keep the rig's own order. The
engine must add no finding of its own. `unavailable` is the rig's list
of the parts of the forge it could not read. A forge that is half dark
is a sentence the seat reads, and not a refusal.

A refusal, a dark rig and a rig that faults each mean no `feedback`
key at all. The sit still answers, as R-12.29 says for the bench.

The rig opens the pull request only when its entry for the repository
carries a land block. The engine sends that block at the enrolment,
from the repository policy row. The block names the policy's base as
the target. The block asks for a pull request when the policy's
`opens_pr` is true. The block asks for no rebase, because a seat may
work on a person's own pull request branch. The pull request block
carries `auto_merge` from the policy. The rig must turn auto-merge on
for the pull request when `auto_merge` is true. The forge then merges
the change when the checks are green. No person taps merge. A forge
that refuses auto-merge gives a finding in `feedback`. The pull
request stands.

The policy's `merge_by` says who merges a green change. `github`, the
default, is the paragraph above: the forge's own auto-merge. `house`
is for a repository where the forge cannot: GitHub's auto-merge needs
a public repository or a paid plan, so a private repository on a free
plan never arms it, and every change would wait for a person. With
`merge_by: house` the pull request block carries `merge_by`, and the
rig arms no auto-merge. The engine asks instead. Every five minutes
it calls the rig's `merge` for each `submitted` change with a number
and a head, in a repository whose policy says `auto_merge: true` and
`merge_by: house`, with the policy's `required_checks` and
`merge_method`. A `merged` answer needs nothing more: the mirror moves
the change to `merged`. `waiting` is asked again at the next pass.
`red` is left alone, because the seat's feedback already carries the
red checks. A refusal (a moved head, a conflict, a draft) is logged
once for that head and not asked again until the head moves. A policy
that says `merge_by: house` and `auto_merge: true` must name at least
one required check: the house never merges what nothing tested.

The policy's `queued_check_minutes` says how long a required check may
stay queued on a `submitted` change (ticket bc3ff12c). It is a whole
number from 1 to 1440, and an empty one reads as 30
(`queued-check-minutes-of`). A check whose workflow asks for a runner
that no runner serves stays `queued` and never concludes, so the
change would wait at `submitted` with no end. The forge pass therefore
reads the wait itself as a red (`queued-verdict`). When the newest
runs of a required check are all `queued`, and not `in_progress`, for
more minutes than the policy gives, the pass moves the change to
`failing`. `failing_checks` carries one finding for each such check:
"check <name> has been queued <n> minutes; no runner took it (check
its runs-on)". A check that does not say when it was queued is not
judged. The seat reads the finding in its `feedback` as it reads any
red check.

This red counts as a round like any other. The pass reads the
change's `rounds` against the policy's ceiling at the red, so a check
that is queued too long on the last round moves the change to `stuck`
and not to `failing`.

A check that starts afterwards recovers the change. When a change is
`failing` only for queued findings, and none of its required checks
is queued any more, the next pass moves it back to `submitted` and
clears `failing_checks` (`queue-left?`). The seat submits nothing for
this.

**R-12.32** The sit must give a bench to a seat that walks a queue of
asks. This rule is for a code seat, as R-12.29 and R-12.31 are. A
person says what the house must build in a row of a queue: a `task` in
a task list. That row is the ask. An ask names no repository, and it
has no change. `submit` is a door on `change`. So the engine does
three things before it answers, and the source does one thing after.

A seat must be able to walk a queue whose lifecycle is data. The guard
`walk-names-a-kind-in-scope` asks that the walked kind declares a
default filter. It asked for a default filter over `state` before this
rule. A kind that mirrors an outside authority keeps its machine for
freshness, and it keeps its lifecycle in a field of its own. The guard
therefore accepts a default filter over any field. The `task` kind
declares a default filter `status=open`. Its collection opens on the
tasks that are open, and its default sort is the priority, which puts
the highest rank first.

First, the engine reads the repository from the seat. A seat's scope
carries one entry for each bench power, and each entry carries a
filter with a `repo` (R-12.30). The entries that WRITE — `bench.edit`,
and `bench.pull` and `bench.feedback` where the scope names them —
choose the repository: when every one of them names the same one
repository, that repository is the seat's. A scope that names no
writing entry chooses it from its reading entries by the same rule.
The `bench.find` and `bench.read` entries may name that repository
and others after a comma. They take no part in choosing, but each one
must include the seat's repository, so a seat always reads what it
edits. The seat has no repository when an entry carries no filter,
when two writing entries name two repositories, when a writing entry's
value names more than one repository, or when a reading entry leaves
the seat's repository out. The sit then gives no `bench`. It gives a
`bench_note` that says which entries must agree, and the rows still
ride.

The other repositories the reading entries name are the seat's
reference repositories. The sit lists them beside the bench as
`reference_repos`, with a `reference_note`: they are for reading only,
and a call names one with `repo` and `branch`, the branch being the
base of that repository's `repo_policy`. A reference repository with
no active `repo_policy` is read on the seat's own `read/<seat name>`,
the one branch the gate lets a grant without `bench.edit` prepare
there, and the note says to prepare it once. The bench still fills `repo` and `branch` only into a call that
leaves them out, so a call that names a reference repository keeps
its own values, and the grant's filter judges them.
A seat whose scope names no bench power at all is not a code seat.
Its sit answers no `change`, no `bench` and no `bench_note`. This
holds whatever the seat walks, the `ci_run` walk of R-12.29
included.

Second, the engine finds or mints one change row for the FIRST row of
the walk. The `change_id` is the walk kind, a colon, and the walk
row's own id. The engine writes the row with its own hand, because the
birth door of `change` is the mirror's. The row carries the seat's
repository, the walk row's title, the policy's branch pattern with the
walk row's id in place of the `*`, the policy's base, and the seat's
name as the author. The title is the walk row's own title, or its
summary line when that row carries no title. The row carries no number, because no pull request
is open yet. `change_id` is unique, so a second sitting on the same
ask finds the first sitting's row and mints no other. The bench of
R-12.29 then opens on that row, and the branch is that row's head
branch.

Third, the sit answers `change` beside `walk`. `change` is that change
row, read as the sitter through the route `waymark_get` takes. The
doors on it are therefore the doors the seat's scope opens, which are
`submit`, `stall` and `discard`. The walk rows stay the asks. A seat
that walks `change` or `ci_run` answers no `change` key, because its
walk rows are already the changes. The seat's scope must name `change`
with those three doors, and the walk kind with the doors its charter
uses.

A change the engine minted has a head branch from its birth, and it
has no pull request. The engine therefore asks the rig for no feedback
until that change has a round or a number (R-12.31).

A seat-born change writes its branch at birth, so a person who
restates the branch pattern does not reach it. The sit must mint that
branch again. It does this for a change whose `change_id` is not the
forge's, which has no number, which has spent no round, and which
stands at `open` or at `stuck`. The sit makes the branch from the
policy's pattern with the walk row's own id, as the mint does. When
that branch is not the branch on the row, the sit writes it through
the door `rebranch`, which is the mirror's and is hidden, and the
change stands at `open`. A change that has spent a round keeps its
branch, because the forge holds it. The sit does this before it opens
the bench, so the worktree of R-12.29 is made on the new branch.

A groom answers a stall. A seat that cannot build a ticket stalls the
ticket's change, which moves it to `stuck`, and the stall itself
shelves the ticket to `draft`, so the seat does not ungroom it.
A stuck change offers no `submit`, `stall` or `discard`. The door
`unstick` puts a change with no pull request back to `open` with its
rounds at zero, and `unstick_submitted` puts a change that has one
(a `number`) back to `submitted`; plain `unstick` refuses a change
with a number. A person
takes that door, or a delegate that acts for a person (an agent whose
`acts-for` is set), the same way a delegate grooms a ticket. A model
alone, with no `acts-for`, must not unstick a change. When a person
or a delegate grooms the ticket again, the next sit must unstick the
change. It does this for a `stuck` change whose `born_from` is
`ticket:<id>`, when that ticket's newest `groom` transition is later
than the change's newest `stall` transition. The sit takes `unstick`
with the engine's own hand, and logs who groomed the ticket and when.
It does this before it mints the branch again. A change with no stall
after the last groom stays `stuck`, the change at the round ceiling
included: its ticket stays `in_review`, where `groom` does not serve,
and only `unstick` or `unstick_submitted` puts it back to work. When the change is still `stuck`, or the unstick refuses,
the sit answers as it did before, with a note that says the change is
stuck.

The branch pattern must not shadow a branch. Git holds
`refs/heads/seat` and `refs/heads/seat/<id>` never at the same time.
So the text before the `*` must not be the name of a branch the
repository already has, or every `prepare` refuses. The help of the
`branch_pattern` field says this, because the enrolment cannot read
the branches.

Last, the source must adopt that row, and it must mint no second one.
The source reads a pull request. It asks for a change row by the pull
request's own id. When no row answers, the source looks for a row of
the same repository, on the same head branch, whose `change_id` is not
the forge's. A `change_id` the forge owns starts with the forge's name
and a colon: `github:` or `bitbucket:`. When
such a row is there, the source writes the pull request's identity
onto it: the `change_id`, the number and the url. The write goes
through the door `adopt`, which is the mirror's and is hidden. It is
one `:to :same` door, so a row at `open`, at `submitted`, at `failing`
or at `stuck` is written by the same `adopt`. A row at `merged` or at
`closed` is not adopted. `change_id` is unique, so that write lands whole or it
does not land at all. The facts and the state then follow through
`observe` and the state doors, as they do for every other row.

The change must keep the walk row it was born from. The mint writes
the field `born_from`. `born_from` has the same value as `change_id`
at the mint: the walk kind, a colon and the walk row's own id. The
adoption writes GitHub's identity over `change_id`, and it does not
touch `born_from`. So the row says which walk row it was built for
after the pull request is open.

The task is done when its pull request merges. The engine must
complete the task when a seat-born change moves to `merged`. The
engine reads `born_from`. The engine does this only when `born_from`
names a `task`. The engine invokes the `complete` door on that task,
with its own hand. The engine does this in the merge of the change.

The completion is best-effort. A task that is already done is not an
error. A task that is gone is not an error. A door that refuses is not
an error. The engine writes the refusal in its log, and the change
moves to `merged` all the same. GitHub merged the pull request, and
the row follows GitHub.

The seat must complete the task too. The instructions of the code seat
say: after the submit, invoke `complete` on the task row, then stop.
The two are one answer: the seat closes the task on the day, and the
merge closes a task the seat left open.

**R-12.32a** A walk row may name its own home. A seat may be built to
work several repositories: every one of its writing entries names the
same two or more after a comma. No one repository can be read off such
a seat, so the row it walks says which one the work is in, in a field
`repo` or `repository`, and it may say the branch, in a field `branch`.

When the row names a repository, the engine mints the change there,
but only when every bench entry of the seat names that repository. The
engine prepares the worktree with its own hand, so a row never widens
what the seat may touch. A row that names a repository the seat does
not reach gets no change and no worktree, and the sit says which
repository the row asked for. When the row names a branch other than
that repository's base, the change is worked on the row's branch, and
a later sit does not mint it again from the pattern. Otherwise the
branch is the pattern with the row's id, as above.

A row that names no repository leaves the choice to the seat, by the
rules above. A seat of several repositories walking such a row gets no
change and no worktree, and the sit says the row named none: the seat
prepares the repository its work is in with its own bench call.

### 12.2 The fire door

The owner's ruling of 2026-09-17: a seat must be fired on demand and
on events, and not on a cadence alone. The Routines API is fire-only.
It has one endpoint, which starts a run. It has no endpoint that
makes a Routine, changes one, lists them, or reads one back. The
engine therefore cannot hold the copy of R-12.2 for this provider.
The person makes the Routine by hand, one time, and links it to the
schedule row. The engine fires it from then on. The fire URL holds
the Routine's id, which is not a secret. The token is a secret.

**R-12.18** The schedule row must hold the link. R-12.1 gives the
fields: `fire_url` and `fire_token`, which a person writes, and
`last_fired_at` and `last_run_url`, which the engine writes. The
engine shows `fire_url`. The engine never shows `fire_token`. It
holds that token as it holds the seat's `sitter_key`. The link may
stand on the model row instead (R-12.34), and a schedule with no link
of its own fires through the model's link (R-12.36).

The schedule must have a door `link`, with the input `{fire_url,
token}`. Only a person or a delegate opens it. A `link` moves the row
to `live` and clears the note. A second `link` replaces the first.
The schedule must have a door `unlink`. It clears both fields, moves
the row to `broken`, and writes the note `No link: the Routine's
fire URL and token are not on this schedule.` The engine does not
make, change or read a Routine.

A linked row is a row a person manages. The adapter of R-12.2 must
therefore leave it alone. A push, a pause and a resume of a linked
row call no adapter and change no field. A delete still ends the row.

**R-12.19** The seat must have a door `fire`. The input has one
optional field, `text`, of at most 2000 characters. A person, a
delegate or the engine opens the door. The engine records the text
with the transition.

The fire goes out after the commit. A consumer of the transition log
hears the fire, reads the seat's schedule, and sends a POST to
`fire_url` with the token and the beta header. The push of R-12.2 is
the same seam. The consumer then writes `last_fired_at` and
`last_run_url` on the schedule row, through a door of the engine's
own hand. A fire is a real transition from active to active, and the
ledger counts it.

**R-12.20** The engine must refuse a fire with one sentence in these
cases. The seat is parked: `The seat is parked. Unpark it first.`
The seat is halted: the halt's own sentence. The schedule has no
link: `Link the Routine's fire URL and token to the schedule
first.` The seat is an interactive seat: `The seat is an interactive
seat. A person sits here; nothing fires it.` The caller is a bare agent, with no person behind it: the
refusal of R-4.7.

The provider's own answer comes after the commit, so it is a note on
the schedule row and not a refusal at the door. When the provider
answers 429, the engine moves the row to `broken`, with the note
`The Routine has no free run. Try again after {retry_after}.` The
next fire that goes out clears it. When the provider answers 400
paused, the engine moves the row to `paused`. When the provider
answers 401, the engine moves the row to `broken`, with the note
`The Routine refused the token.` When the provider answers 404, the
engine moves the row to `broken`, with the note `No Routine answers
the fire URL.`

A fire is fuel. The engine never fires a seat behind a wall. A halt
line whose wall no longer holds is not a wall: the door sums the
week's fuel again before it refuses, and lifts the line when the fire
goes out (R-7.7).

**R-12.21** When the fire's text names a row id of a kind in the
seat's scope, the session must walk that one row. The provider puts
the text into the session in a `routine-fire-payload` block. A
session reads that block only when its instructions tell it to, so
the Routine's instructions must get this line: `If a
routine-fire-payload block names a row id, walk that row and stop.`
A fire with no text walks the queue, as a cadence firing does.

**R-12.22** A seat is woken by its door subscriptions (spec-events
E-3.9). The seat's old field `wake_on` is retired (ticket 5e9203e2, spec-events E-3.9).
Each door subscription is a `subscription` row whose `kinds`,
`actions` and `filter` are in the shape of a scope entry. A walk seat
has one computed entry: the walk's kind, with the action `create`. The
engine computes that default from the walk, and the seat's write door
makes it as a subscription.

The default follows the walk's filter. When the walk's scope entry
carries a `filter` (R-12.28), the computed entry is the walk's kind,
every action of that kind, under that filter. Every action includes
`create`, the birth door every kind serves. A row reaches such a
queue two ways: a person creates it there, or a person moves it
there. The engine judges the row that moved after the transition
commits, so a row moved into the filter wakes the seat and a row
moved out of it does not. The seat's write door restates the computed
subscription when the walk or its filter changes.

Each entry is a subscription over the transition log
(docs/spec-events.md, E-5.4 and E-5.8), with its own cursor,
at-least-once delivery, and a fail or skip policy. The subscription
for a walk seat's computed default is marked `managed_by: seat`, and
the seat's write door restates it when the walk changes. The receiver
of a door subscription is not a URL. The receiver is the seat's `fire` door: `receiver {type door, kind seat,
id <seat>, action fire}`. When a committed transition matches an
entry, the engine fires the seat, with the transition as the text: the kind, the
row id, the action, the from state and the to state. Example: the
entry `{task, ["complete"]}` fires the seat when a task moves from
open to complete. An entry's `filter` (R-12.24) applies to the row
that moved on a transition wake, and to the counted rows on a count
wake.

The damper has three parts. The first part is a count. The seat has
a field `max_open_sittings`, a whole number from 1 to 10, with the
default 1. The seat is busy by its open sittings plus its fires still
on their way to a sit. A fire counts as on its way for 600 seconds,
the missed-fire sweep's deadline, until a sitting born after it takes
it. The engine does not fire while the busy count has reached
`max_open_sittings`. With the default 1 this is the old law: the
engine does not fire while the seat has an open sitting or a fire on
its way. The second part is the gap: the engine fires at most once in
`fire_interval_seconds`, a seat field with the default 300. A seat of
several slots is held by the gap only when no row is free for a new
sitting. A row is free when it is in the walk, no open sitting holds
it, no stuck change stands beside it, and no fire on its way will take
it. A fire that fills a free slot for a free row goes out inside the
gap. When no row is free, an open sitting or the gap holds the fire,
as with one slot. The third part: a match the damper stops sets
`wake_pending` on the schedule row. The next fire after the damper
lifts names no row, so the session walks the queue. When a sitting of
a seat of several slots closes, the engine may fire it with nothing
pending, if a slot and a row for it are free. A replay after a
restart is harmless, because the busy count stops the second fire.

The sit claims its rows. It writes the rows it hands onto its sitting
in the same transaction that finds them free, so two sits of one seat
at the same instant never hand the same row. A sit that loses the
race reads its walk again past the rows the other took; after three
tries it hands no rows. The row a fire's text names is kept on the
fire's key, and the sit reads it from there. The sit hands the named
row alone while no other open sitting holds it. When another open
sitting holds it, the sit hands the next free rows of the queue
instead, and its answer says that the named row is held by another
open sitting and that the session walks the row it was handed. When
every open row of the walk is held by another open sitting, the sit
hands no rows, and its answer tells the session there is nothing to
walk: say so and stop.

An entry may settle. The entry gains an optional field,
`settle_seconds`, a whole number from 1 to 604800. The entries above
fire on the first match, which is the leading edge. An entry with
`settle_seconds` fires on the trailing edge. A match on such an entry
does not fire the seat. It sets `wake_pending` on the schedule row,
and it writes `wake_due_at`, which is the match's own instant plus
`settle_seconds`. A later match moves `wake_due_at` forward. The
engine fires the seat after `wake_due_at` has passed and after the
damper has lifted. That fire names no row, so the session walks the
queue. The fire clears `wake_pending` and `wake_due_at` together. The
engine asks on a clock, so a settle of 60 seconds lands within 90. A
count entry may settle too, because a count is a level, and a settled
level is a level that held for that long. A seat's computed default
entry carries no settle. An entry with no `settle_seconds` fires on
the match, as it always did. The engine must refuse a
`settle_seconds` below 1, at `create` and at `restate`.

A settle has a cap. The first match of a waiting settled wake writes
`wake_first_at`, and a later match must not move `wake_due_at` past
`wake_first_at` plus the entry's `max_wait_seconds`, a whole number
from 1 to 604800, optional, which is three times `settle_seconds`
when the entry names none. So matches that arrive faster than the
settle batch into one fire and cannot hold the seat back for ever.
The seat's `cadence_seconds` is the backstop: while a settled wake
waits, the engine fires the seat when a whole cadence has passed
since its last fire, or since `wake_first_at` for a seat that never
fired, whatever `wake_due_at` says. The fire clears `wake_first_at`
with the other two marks.

A conversation is what the settle is for. The house mirrors a family
chat as one row, and each reply moves that row. The first reply is
the middle of the conversation and not the end of it, so a seat woken
by it reads a chat that is half answered. A settle of 900 seconds
wakes the seat when the replies stop.

The inbox source has no fire code. The cadence stays for a seat with
no door subscription. Three things begin a sitting: the cadence, a person's
fire, and a transition the seat asked to be woken by.

**R-12.23** The provider's answer to a fire names a session id and a
run URL. That id is the run page's id. It is not the sitting's
`harness_session`, which the session reads in its own container
(R-12.14). The engine writes the run URL on the schedule row, so a
person can open the run. The exact pairing of a fire to its sitting
is a punt (section 18).

**R-12.24** A door subscription must be able to count. Its receiver
gains `at_least` and `at_most` (spec-events E-3.6), and the entry
reads as `{kind, actions, filter, at_least}`. `filter` is a map in the shape of a query's where clause
for that kind, which is the shape a scope entry's filter already has.
`at_least` is a whole number, 1 or more. An entry with no size is a
transition wake (R-12.22). An entry with `at_least` is a count
wake.

A count wake does not poll. The engine counts only when a committed
transition of that kind matches the entry's actions, and an entry
with no actions matches every action of the kind. The count is one
query over the kind's collection under the entry's `filter`. When the
entry carries no `filter`, the kind's default filter applies, which
is the walk's queue. When the count is at or above `at_least`, the
engine fires the seat.

A count fire's text names the kind and the count, and it names no
row: `{"kind": "inbox_item", "count": 23, "at_least": 20}`. The
session therefore walks the queue, as a cadence firing does.

The damper of R-12.22 applies with no change. The engine does not
fire while the seat's busy count has reached `max_open_sittings`, and
it fires at most once in `fire_interval_seconds`. A match the damper stops sets
`wake_pending`, and one fire goes out when the damper lifts.

The close of a seat's sitting is a further evaluation point. When a
sitting closes (door, hook or sweep) and nothing is pending, the
engine counts each of that seat's `at_least` entries once, under the
same filter, and fires the seat under the same damper when one holds:
a close inside `fire_interval_seconds` sets `wake_pending`. When none
holds, nothing fires. The close is not a transition of the counted
kind, and a count wake still has no clock. A transition wake is not
replayed on close.

The cadence stays. A seat with a count wake and a cadence fires when
the queue reaches the size, or when the interval passes, whichever
comes first. Example: the entry `{inbox_item, at_least: 20}` on a
seat with `rows_per_firing` 20 fires one full batch. Example: the
entry `{approval_request, filter: {state: "pending", kind_of:
"extend"}, at_least: 5}`.

The engine must refuse an `at_least` below 1, at `create` and at
`restate`: `at_least must be 1 or more.` A `filter` that names a
field the kind does not have is refused with the query's own
sentence.

A count wake must also be able to count DOWN. The entry gains a third
optional field, `at_most`, a whole number, 0 or more. An entry with
`at_most` is a count wake. The engine counts the same rows, under the
entry's `filter`, when a committed transition of that kind matches
the entry's actions. It fires the seat when the count is at or below
`at_most`. The count is the engine's own, and not the seat's leash:
a seat whose scope hides the rows it counts still counts them. An
`at_most` of 0 fires when the last matching row leaves the filter,
which is the one wake a seat could not have before. A planner that
must make the next plan when none is waiting is woken by it. A count
fire's text carries `at_most` where an `at_least` entry's text
carries `at_least`: `{"kind": "plan", "count": 0, "at_most": 0}`. The
fire names no row. The session walks the queue, and the charter says
what to make when the queue is empty. An entry names `at_least` or
`at_most`. The schema must refuse an entry that names both, at
`create` and at `restate`: `An entry names at_least or at_most, not
both.` The trigger stays a transition, and the engine adds no clock.
The seat's cadence stays the floor for a house where nobody walks the
door that empties the queue. A count wake is level and not edge: it
fires each time it is evaluated and its condition holds, `at_least`
and `at_most` alike, and `fire_interval_seconds` is the damper.

A count entry over another kind counts every row of that kind the
entry's `filter` matches, whatever the seat's grant: the count is the
engine's, and it counts the whole house. The sitting it wakes still
sees only its own scope. (Owner's ruling, 2026-09-28.)

One Routine for each model. Today each seat has its own Routine, and
a person pastes the seat's instructions and the seat's key into that
Routine by hand. The engine does not hold the instructions, so a seat
can run on stale ones and nobody sees it. A step down to a cheaper
model is then a new Routine. The rules below move the instructions to
the seat row, the key and the link to the model row, and the fire text
to the engine. One Routine serves each model, and its prompt says one
thing: read the fire text, and do what it says.

**R-12.33** The seat must have a field `instructions`, a string of at
most 2000 characters, with a prose widget. A person writes it at
`create` and at `restate`. The engine shows the field. R-12.10 holds
for what the field says: the instructions carry the pointer and the
walk rule, and nothing else. The instructions must name the
`routine-fire-payload` block, as R-12.21 says. A seat with no
instructions fires as before.

**R-12.34** The model row is the chair. A model must have a field
`sitter_key`, secret, written only by two doors: `offer_key`, with the
input `{key}`, and `revoke_key`, which clears the field. Both doors
are the person's, guarded by `a-person-at-the-chair`. A `create` that
carries the field is refused by `key-not-written-by-hand`, because the
key is not written by hand. The engine never answers a key. The doors
are the seat's own (R-12.12).

A model must also have the fields `fire_url` and `fire_token`.
`fire_token` is a secret. Two doors write them: `link`, with the input
`{fire_url, token}`, and `unlink`, which clears both fields. A second
`link` replaces the first. The doors are the schedule's own (R-12.18).
The engine shows `fire_url`. The engine never shows `fire_token`. It
holds that token as it holds the seat's `sitter_key`. A person links
the model's Routine one time. The link can name the local fire server
(docs/spec-local-fire.md) instead of a Routine in the cloud. The wire is
the same, and the engine does not know which one answers.

The chair of a seat is the FIRST model in the seat's `held_for`. A
step down to a cheaper model is therefore one `restate` of `held_for`,
and not a new Routine.

**R-12.35** The schedules consumer must compose the fire text when the
seat has instructions. The text has three parts, in this order: the
seat's instructions; then one line `Seat: {seat id} ({seat name}).`;
then the person's prose inside a `routine-fire-payload` block. The
block is there only when the fire carried a text. The shape is this:

```
{the seat's instructions}

Seat: {seat id} ({seat name}).

<routine-fire-payload>
{the person's prose}
</routine-fire-payload>
```

R-12.37 adds one line under the `Seat:` line. It is the key of this
firing, and the text carries it when the engine mints one.

The transition log keeps the prose only, as it does today (R-12.19).
The composed text is the wire's, and not the record's. A seat with no
instructions fires with the person's prose alone, as today. The engine
never cuts the composed text.

**R-12.36** `waymark_sit` must take `seat` beside `key`. `seat` is
optional. Its value is the seat's name or the seat's id. When the call
names a seat, the key must be one of three: that seat's `sitter_key`,
the `sitter_key` of that seat's chair, or a key of that seat's own
firing (R-12.37). When the call names no seat, the sit works as today
(R-12.14), and a firing's key is not one of the keys it answers. That
key names its seat on the line above it in the fire text. An interactive seat refuses a Routine's
run, as today (R-10.8). A key that matches nothing is refused with the
sentence of R-12.14, which is uniform: no seat answers this key.

A seat's schedule with no link of its own must fire through the chair's
link. The engine reads `fire_url` and `fire_token` from the seat's
chair when the schedule carries neither. `linked?` and the guard
`linked-for-fire` read the chair's link in that case, and the refusal
of R-12.20 stands only when the chair has no link too. A schedule with
its own link keeps it, so a seat with its own Routine works as before.

### 12.2a A key for each firing

The meal planner's first firing (2026-09-21) ran on a Routine whose
prompt had no key. The session read the seat's id and the seat's name
from the fire text. It had nothing to sit with. It guessed, it was
refused, and it stopped. The design put a secret in a prompt that a
person writes by hand, and a missed step stays silent until the first
firing. The rule below takes the secret out of the prompt. The engine
mints a key for each firing, and the fire text carries it.

**R-12.37** The engine must mint the key of each firing. The seat must
have a field `fire_keys`. The field is secret. It holds one entry for
each key that no sit has spent. An entry holds two things: the SHA-256
of the key, and the moment the key stops answering. The engine keeps
the hash alone. The engine stores no key and answers no key.

The engine mints the key when it composes the fire text, and only for
a seat that has `instructions`. The key is 128 bits of machine
randomness, base64url, as `waymark_sit`'s own session id is. The
engine writes the hash on the seat row before the fire goes out. A
seat with no instructions gets no key, and it fires as R-12.35 says.

The fire text carries the key on one line, under the line that names
the seat:

```
{the seat's instructions}

Seat: {seat id} ({seat name}).
Key: {the key of this firing}

<routine-fire-payload>
{the person's prose}
</routine-fire-payload>
```

One `waymark_sit` spends the key. The call must carry the key and the
seat, as R-12.36 says. The engine takes the hash off the seat row at
that sit. A second sit with the same key is refused, with the one
exception this rule gives below: the same harness session sits again in
the sitting that key opened, while that sitting is open. The refusal is
the uniform sentence of R-12.14: no seat answers this key. An unknown
key, an expired key and a spent key all read the same.

A key that no sit spends stops answering after the seat's
`sitting_idle_seconds`. That limit is the seat's own, and it is the
limit the sweep measures an idle sitting by. The engine drops the
expired entries at the next fire of that seat.

The engine must never render a key. It must never write a key in a
transition's recorded inputs. It must never write a key in a log line.
The fire transition keeps the person's prose alone, as R-12.19 says.
The composed text is the wire's, and the key is part of it. R-12.11
gives the posture for a credential the engine holds.

No door writes `fire_keys`. The fire writes the list, and the sit
writes it again. Both are maintenance writes, as the sitting's
counters are. Neither the `create` door nor the `restate` declares the
field. A body that carries `fire_keys` is refused as an unknown key,
the way the schedule refuses a link written by hand.

The standing keys keep their work. A person may still offer a key to a
seat (R-12.12) or to a chair (R-12.34). A Routine whose prompt carries
such a key still sits. The key of a firing is one more key that
`waymark_sit` accepts for the seat the call names.

The Routine's prompt must hold no key. The prompt says one thing: read
the fire text, and do what it says. The prompt tells the session to
read the `Key:` line and the `Seat:` line together, and to sit with
the two. A person makes the Routine one time and links it to the model
row (R-12.34). A person mints no key for a Routine, and invokes no
`offer_key` for it.

One consequence is named here, because it is a trade and not an
oversight. The key of a firing opens one sitting and no other. A
session that loses its bind (R-12.16) may sit again with the key of its
firing, but only in the sitting that key opened, only while that
sitting is open, and only when the call names the same harness session
that sitting was stamped with at birth. The sit that spends the key
keeps its hash on the sitting it opened, in a secret field
`fire_key_hash`, as a maintenance write; the seat's `fire_keys` entry
still goes. The re-sit binds the new MCP session to that sitting and
its grant, and answers the same shape with a fresh transcript key. A
re-sit that names no session, or another session, is refused with the
uniform sentence. Once the sitting is closed, tallied closed, abandoned
or swept, the key answers nothing.

Two firings of one seat in one hour each carry a key of their own.
Each key opens the run that reads it. The pairing of a run with its
sitting stays R-12.15's: the harness names its own session at the sit,
and the sitting keeps that name.

**Deviation.** R-3 of the bead asked for the hash to live on the
sitting. The fire would give birth to the sitting, and the sit would
find it by the key. The sitting's `grant` is a required ref at its
create door, and it is a promoted column the router reads on every
write (`open-sitting-for-grant`). The fire knows no grant and no
sitter, so a sitting born there would need an optional grant, a birth
state of its own, and a second door to stamp the member and the grant
at the sit. The hash lives on the seat row instead. The seat is what
the sit names, so one read answers the key, and no kind changes its
shape.

### 12.3 The interactive sitting

The owner's reading of 2026-09-17: the sitting does not change.
Instead of a close at the end of the run, the session waits for the
next instruction, and the person says when to close.

An interactive sitting is a person's own session in the seat. The
person's connector sits with `waymark_sit`, the model walks the
queue, the person corrects it, and the session waits between the
turns. The sitting runs across many turns and many hours. It is the
audit chair of the ladder (section 11): a correction the person makes
in the chair is the record a step-down judgment reads. A fired
sitting is the seat's work day. An interactive sitting is the seat's
training day.

**R-12.25** The harness must tally an interactive sitting on each
turn. A Routine's run raises one Stop event, at the end of its one
prompt. An interactive session raises one Stop event for each turn.
So the hook must not close the sitting on Stop, and it must not hold
the stop: a hold on each turn tells the model to close after the
person's first message.

The hook reports the counts instead. It sums the transcript's usage
as R-12.17 says, and on each Stop it posts the four token counts and
the turn count to the usage door, with the transcript key the sit
answered in the header `Waymark-Transcript-Key` (spec-spend.md §3).
The engine also serves `POST /api/-/sittings/tally`, which takes the
seat's key in the header `Waymark-Seat-Key`. Its body, its pairing
rule and its four answers are the close door's (R-12.17). It writes
the counts on the open sitting through the sitting's `tally` door,
from `open` to `open`, and it writes `tallied_at` beside them.

The counts are cumulative. Each tally carries the sum over the
sitting to that moment, so a second tally replaces the first, and a
replay of one tally changes nothing.

The hook never closes an interactive sitting, on Stop or on
`SessionEnd`, because the person may still be working. The sweep ends
the sitting after the seat's `sitting_idle_seconds`: it closes a
sitting that has a tally, with that tally as its counts, and it
abandons one that never tallied (R-7.6).

**R-12.26** Withdrawn by R-22.7. The hook no longer reads a door or a
seat key from the environment. It reads the mode from the sit's own
answer (`waymark_sit` answers `mode` beside the sitting, R-10.8). On
every event it reports the counts through the usage door with the
transcript key. A fired sitting's last Stop closes it with that key;
an interactive sitting is never closed by the hook, and the sweep
closes it after the seat's `sitting_idle_seconds`.

**R-12.27** The engine must price each tally. The router judges the
week's wall on every request, and the sum it reads counts closed
sittings only. A fired sitting is bounded by its run, so the sum is
near the truth. An interactive sitting is not bounded, so it can
spend for hours against a wall that cannot see it.

The tally is the fix. The engine writes a running `cost_usd` on the
open sitting at the prices of that moment, with the pricing the close
door uses (R-10.4). The week's sum is then the closed sittings of the
window plus the running cost of the open ones. The wall therefore
drops inside a sitting, and the next request meets `budget_reached`.
The wall lags by one turn at most. An open sitting with no tally yet
has no running cost, and it adds nothing.

The same tally lets the router judge `sitting_budget_tokens` on the
open sitting. When the sitting's tallied counts add up to the seat's
ceiling, the router walls the request with a reason of its own,
`sitting_budget_reached`: `This sitting's fuel is spent: {n} of
{ceiling} tokens. Close the sitting; a new one opens fresh.` The sum
is the four counts together: input, output, cache read and cache
write.

The honest limit: the wall stops the seat's work, and it does not
stop the provider's meter. A session with every door refused has
nothing to do, and the refusal says so.

## 13. The email clerk: the descent

The seat surfaces action items from the owner's inbox. Its name is
`inbox-clerk`. This section follows it down the ladder over five
weeks, from a frontier model with a prose charter to an economy
model walking a tree. Each week is one section.

### 13.1 Week one: the person opens the seat

One POST to `/api/seats`, by a person who will not sit in it.

```json
{
  "name": "inbox-clerk",
  "charter": "You read Colton's inbox and turn each request in it into a task in the queue. Make one task for each request that names Colton, with the due date the sender named. Do not make a task for a newsletter or a receipt. You do not answer mail. Write one journal entry at the end of each sitting.",
  "scope": [
    {"kind": "email.read", "actions": []},
    {"kind": "task", "actions": ["create", "prioritize"], "filter": {"source": "todo"}},
    {"kind": "insight", "actions": ["create"]}
  ],
  "substitute_drop": [
    {"kind": "insight", "actions": ["create"]}
  ],
  "held_for": ["<model row id for Opus 5>"],
  "substitute_for": ["<model row id for Sonnet 5>"],
  "standing_ttl_seconds": 604800,
  "cadence_seconds": 3600,
  "budget_usd_per_week": 12.00,
  "sitting_budget_tokens": 40000
}
```

The four scope guards judge it at the door. `email.read` is a Gate
power, and a scope entry names a power in its `kind` field.
`task.create` and `task.prioritize` exist. The filter `source =
todo` is legal because `source` is declared filterable with eq, so
the seat sees the todo tasks and not the chores or the meals.
`insight.create` exists. The drop entry is inside the scope. Both
model row ids name active model rows; each placeholder stands for
an id, which `waymark_query` kind `model` lists. Seven days is at
the cap.

The first draft of this charter had a sixth sentence: "Do not move
or send mail. The scope does not open those doors." It is cut. The
doors are absent from `waymark_powers`, and absence is the rule
(R-4.10). The charter starts on the strong tier, not the frontier,
because the person already knows the judgment is small.

### 13.2 The models exist as rows

Four rows of kind `model`, created once by the person and repriced
when the vendor moves. The prices are the first-party rates on the
day of writing.

| name | tier | input $/M | output $/M |
|---|---|---|---|
| `claude-fable-5-1` | frontier | 10.00 | 50.00 |
| `claude-opus-5` | strong | 5.00 | 25.00 |
| `claude-sonnet-5` | economy | 2.00 | 10.00 |
| `claude-haiku-4-5` | economy | 1.00 | 5.00 |

### 13.3 The sitter is a member

This exists today. The person mints an invite link. The agent opens
the welcome document and binds. The result is a member row with
`actor_type` agent and a re-entry credential. Its `self`, `journal`,
and letters are its memory.

### 13.4 The agent asks to sit

The leash keeper binds and declares `claude-opus-5`, the schedule's
model. The agent files one ask, with no scope.

```json
{
  "seat": "inbox-clerk",
  "task": "Sit in the inbox clerk seat for one week.",
  "expires_at": "2026-09-23T12:00:00Z"
}
```

`model-may-sit` passes, because the session's model is in
`held_for`. The approver sees the ask, and beside it the seat's
charter and scope. The approver taps approve. The effect mints:

```json
{
  "audience": "<member id>",
  "seat": "inbox-clerk",
  "substitute": false,
  "expires_at": "2026-09-23T12:00:00Z"
}
```

There is no scope on this grant.

### 13.5 One sitting

The leash keeper has renewed the session on its own cron and
declared `claude-opus-5`. At the cadence, the schedule's copy, a
Routine named `inbox-clerk` that the adapter made, fires a fresh
session on `claude-opus-5`. Its prompt is the pointer of R-12.3.
Nothing else (R-12.10).

1. The session calls `waymark_discover`. `doors.ask.seat` says:
   active, stale empty, budget spent 3.10 of 12.00, resumes null.
2. It opens a sitting: seat, grant, started_at.
3. It reads the seat row with `waymark_get`, for the charter.
4. `waymark_powers` lists the emila read tools. Move and send are
   absent.
5. The model reads the inbox through `waymark_power`.
6. For each request it finds, it invokes `task.create` with the
   title, the due date, and source todo. Each create is a transition
   with the member as actor and `claude-opus-5` as model. The router
   adds one to the sitting's `transitions`.
7. It tries `task.update` on a task it made, to add a note. The
   door is absent. It tries `task.create` with a due date in the
   past. The guard refuses, 409. The router adds one to
   `refusals`.
8. It invokes `insight.create` for a finding that cites a task it
    made, and writes one journal entry.
9. The session ends. The harness's Stop hook closes the
    sitting with the usage from the transcript: input 31200, output
    2900, cache read 18000, cache write 0, turns 6. The handler
    writes `cost_usd` 0.23 and the prices used. The row already
    holds transitions 4 and refusals 1.

### 13.6 What the record holds

| row | points at | holds |
|---|---|---|
| seat `inbox-clerk` | two models | charter, scope, budgets, stale |
| grant | seat, member | expires_at, substitute |
| member | — | display, roles, the re-entry credential |
| self, journal, letter | member | the sitter's memory |
| sitting | seat, member, model, grant | tokens, cost, prices used, transitions, refusals |
| transitions on task and insight | member as actor, with model | the history |

"Who sits in the inbox clerk seat" is one query: accepted grants that
cite the seat. "What did the seat cost this week" is one query:
closed sittings that cite the seat, started in the last seven days.

### 13.7 Week one's ledger

At the end of the week the person reads the six questions of R-11.3
for the seat.

| question | week one, Opus, prose charter |
|---|---|
| cost | 9.80 |
| transitions | 61 tasks, 12 insights, 7 journal entries |
| refusals | 23 |
| corrections | 9: the person deleted 9 tasks |
| cost per transition | 0.12 |

The refusals are of two shapes. Fourteen are a due date in the past,
from mail that named a date already gone. Nine are a second task for
a message the seat had already handled in an earlier sitting. The
corrections are of one shape: receipts and newsletters that named
Colton in the body.

None of these is a judgment problem. Each is the law spoken late.
The past-date refusal is fuel spent on a rule the guard could have
put in its reason string, with the fix named. The duplicate is a
queue the seat rebuilt from the inbox on every wake, because nothing
held which messages it had seen. The receipts are a filter, not a
sentence in the charter.

### 13.8 Week two: the frontier model writes the law

The person spends frontier fuel once. A session on
`claude-fable-5-1`, in code, turns the three repeated failures into
law.

**The decision tree is a kind.** The owner's design, 2026-09-16: an
economy model comes online, its first prompt is the charter, and
then it walks a decision tree until it reaches a leaf. For email: a
queue of messages, and for each one three moves. Research opens the
message and enables the other two. Yes states the action item. No
dismisses it.

A tree with branches is a state machine with two doors from one
state. That is an ordinary `defresource`, not a `:process` (which
has no branches by design). The tree lives in code, because it is
law. The seat lives in a row, because it is fluid.

```clojure
(defresource inbox_item
  {:kind :inbox_item
   :states [:queued :opened :researched :action_item :dismissed]
   :initial :queued
   :terminal #{:action_item}                   ; dismissed keeps the person's door open
   :over {:accomplished #{:action_item} :let-go #{:dismissed}}
   :default-filters {:state "queued,opened"}   ; the queue is the collection
   :sortable {:fields [:received_at] :default "received_at"}
   :schema [:map
            [:message_id  [:string]]           ; the address in the inbox
            [:subject     [:string]]
            [:sender      [:string]]
            [:received_at :waymark/instant]
            [:summary     {:optional true} [:maybe [:string {:max 480}]]] ; written by research
            [:body_excerpt {:optional true} [:maybe [:string {:max 4000}]]] ; read by open, for the model
            [:body_cut    {:optional true} [:maybe [:int {:min 0}]]]        ; what the cap removed
            [:body_read   {:optional true} [:maybe :boolean]]               ; false when open read nothing
            [:task        {:optional true :kind :task} [:maybe :waymark/ref]] ; stamped by yes
            [:reason      {:optional true} [:maybe [:string {:max 240}]]]]  ; written by no
   :actions
   {:open     {:from #{:queued} :to :opened               ; no input: the engine reads
               :handler open-the-message
               :display {:label "Open" :order 1}}
    :research {:from #{:opened} :to :researched
               :input [:map [:summary [:string {:min 1 :max 480}]]]
               :display {:label "Research" :order 2}}
    :yes      {:from #{:researched} :to :action_item
               :input [:map [:action_item [:string {:min 1 :max 200}]]
                             [:due_at {:optional true} [:maybe :waymark/instant]]]
               :touches [{:kind :task :action :create}]   ; the task is born here
               :handler yes->task                         ; ctx :create, outer principal
               :display {:label "Yes, action item" :order 3}}
    :no       {:from #{:researched} :to :dismissed
               :input [:map [:reason {:optional true} [:maybe [:string {:max 240}]]]]
               :display {:label "No" :order 4}}
    :reopen   {:from #{:dismissed} :to :researched         ; the person's correction
               :display {:label "Reopen" :order 5}}}})
```

As built (commit 4d9b05f): the framework refuses a door out of a
terminal state, and its one waiver is for an undo within minutes,
not a person's correction days later. So `dismissed` is not
terminal; `:over` carries the ending, and every reader that asks
whether the work is over gets the same answer. The deviation is
recorded on the kind in `:deviations`.

The tree is enforced by the machine, not by the prompt. At `queued`,
the envelope offers one door: open. It takes no input, the engine
reads the message, and the answer is the row with the excerpt on it.
At `opened`, the envelope offers one door: research. At `researched`,
it offers two: yes and no. At a leaf, it offers none to the sitter.
The model cannot write a summary before the message is read, because
the research door is absent until open is done. It cannot skip
research, because the yes door is absent until it is done. It cannot make a task except through yes, which demands the
action item in one sentence. `:touches` advertises the task birth,
and the conformance library checks that it fired. `reopen` is the
person's door: a reopen after a `no` is a correction, and the query
of R-11.3 finds it.

**Three repeated failures, three pieces of law.**

| week one failure | the law |
|---|---|
| a due date in the past, 14 refusals | the `yes` door accepts `due_at` in the past and the task guard's reason string says: "The due date has passed. Omit it, or set today." One refusal becomes zero. |
| a second task for a handled message, 9 refusals | the queue. `inbox_item` holds `message_id`, and a leaf is never offered again. Zero refusals. |
| a receipt or a newsletter, 9 corrections | the source. A message with a list-unsubscribe header is not minted. The sentence leaves the charter. |

**The queue fills with no tokens.** A source in
`workqueue10/sources/`, on the pattern of `gtasks.clj`, lists the
inbox headers through the `email.read` power at the cadence and
mints one `inbox_item` per new message id, and none for a message
with a list-unsubscribe header. Headers only.

The WHOLE body is still never stored. The open door reads the
message itself, through the sitter's own `email.read` power, and
keeps the first 4,000 characters of the plain text in `body_excerpt`
with `body_cut` beside it (section 17, "Research is an engine
step"). The model therefore decides from the row it already has, and
`waymark_power` is for the rare message the excerpt cannot answer.

This is one deploy, and it is the last deploy in this section.

### 13.9 Week three: the seat steps down to the walk

The person restates the seat. No deploy.

```json
{
  "charter": "You triage Colton's inbox. For each message the queue offers, take the one door the envelope shows. Open first, then research. Then say yes with the action item in one sentence, or no. A request that names Colton and asks for something is a yes.",
  "scope": [
    {"kind": "email.read", "actions": []},
    {"kind": "inbox_item", "actions": ["open", "research", "yes", "no"]}
  ],
  "held_for": ["<model row id for Sonnet 5>"],
  "walk": "inbox_item",
  "cadence_seconds": 3600,
  "budget_usd_per_week": 4.00,
  "sitting_budget_tokens": 20000,
  "rows_per_firing": 20,
  "note": "Week one's refusals and corrections are law now. The walk needs no judgment the envelope does not frame. Step from opus to sonnet."
}
```

The scope no longer names `task.create`. The task is born inside
the yes handler through the cross-write door, under the outer
principal, and `:touches` says so. The charter lost the receipts
sentence and the journal sentence. It is 234 characters. The seat is
held for an economy model's row id as its full sitter, and
`step-carries-a-note` records why.

**The schedule.** The person touched only the seat. The engine
restated the schedule row's `model` to the new first entry of
`held_for`, and the adapter pushed the Routine. The prompt did not
change.

| the copy holds | value | from |
|---|---|---|
| name | `inbox-clerk` | the seat's `name` |
| cron | `0 * * * *`, hourly | the seat's `cadence_seconds` 3600 |
| model | `claude-sonnet-5` | the schedule's `model`, defaulted from `held_for` |
| prompt | the pointer of R-12.3 | fixed at creation |

**One firing, row by row.** The session opens one sitting, reads the
seat row, then reads the queue:

1. The envelope of the first row offers one door, open. The model
   invokes it with no input. The engine reads the message, and the
   answer carries the excerpt.
2. The envelope now offers one door, research. The model reads the
   excerpt, then invokes research with a summary. When `body_read`
   is false, it reads the message through `waymark_power` first.
3. The envelope now carries the summary and offers yes and no. The
   model takes one.
4. The row is at a leaf. The model moves to the next row.
5. After twenty rows, or an empty queue, the session says so and
   ends. The hook closes the sitting.

The envelope holds one row at a time, never the queue. The rows
share one session's context, capped at twenty; the one-row-per-
session form comes when the source fires the schedule with a row id
(R-12.9). Each transition carries the member and `claude-sonnet-5`
in the actor.

**Week three's ledger, beside week one's.**

| question | week one, Opus, prose | week three, Sonnet, walk |
|---|---|---|
| cost | 9.80 | 1.90 |
| transitions | 80 | 148: 74 research, 58 yes, 16 no |
| refusals | 23 | 0 |
| corrections | 9 | 2 reopens |
| cost per transition | 0.12 | 0.013 |

The step holds: corrections per transition fell. The seat has not
lost an outcome. It gained the count of what it declined, which the
prose seat never recorded.

### 13.10 Week five: the floor

The person tries one more rung. `restate` with `held_for`
`["<model row id for Haiku 4.5>"]` and the note "Try the last rung." Two weeks
later:

| question | week three, Sonnet | week five, Haiku |
|---|---|---|
| cost | 1.90 | 0.95 |
| transitions | 148 | 151 |
| refusals | 0 | 0 |
| corrections | 2 | 11: 8 reopens, 3 tasks deleted |
| cost per transition | 0.013 | 0.006 |

Corrections per transition rose five times over. The step does not
hold (R-11.4). The person restates `held_for` back to
`["<model row id for Sonnet 5>"]` with the note "Haiku says yes to requests that
are not for Colton. The judgment is real at this rung." The floor is
Sonnet. Both steps are in the transition log with their reasons.

The dollar saved on Haiku was not the point. The point is that the
house can now say, with numbers, which rung this seat's judgment
needs. The next question is not "which model" but "is there one more
rule that would make Haiku hold", and that is a frontier session's
question for another week.

### 13.11 A lean week: the levers

The person has four levers on the seat row, and none needs a deploy.

- `park`. The grant stays. The adapter pauses the copy, so no
  firing starts. `unpark` resumes it.
- `restate` cadence from one hour to six hours. The fixed wake cost
  falls six times.
- `restate` `held_for` down one rung, with a note. The schedule's
  `model` follows, the adapter pushes, and the next firing starts the
  cheaper model.
- Lower `budget_usd_per_week`. At the limit, the wall closes, the
  seat writes `halt`, the approver's feed says so, and discover says
  when it resumes.

### 13.12 A substitute

Sonnet is unavailable for a day. The person restates the schedule
row's `model` to `claude-haiku-4-5`, the adapter pushes it, and the
agent asks with `substitute: true`, because the person set
`substitute_for` to `["<model row id for Haiku 4.5>"]` in week five.
`model-may-sit` passes on `substitute_for`. The substitute walks the
same tree. It reads the journal and cannot write it, by
`not-a-substitute`. Every transition it makes carries
`claude-haiku-4-5` in the actor, so the corrections of that day are
on record against the substitute, not the seat's floor.

### 13.13 A leaner month

The person merges `inbox-clerk` into `composer`. The composer's
scope becomes the fold of both. The inbox clerk seat closes. The
clerk's sitter leaves a letter for the composer's sitter, with the
sender rules it learned, and asks to sit in `composer`. One tap.

### 13.14 The law moves

A push retires `inbox_item.no` in favor of a `dismiss` with a
reason. At the next boot, the sweep writes
`[{"kind": "inbox_item", "actions": ["no"]}]` into `stale`. The seat
still serves research and yes. Discover says stale. The firing
says it first. The person restates the scope with `dismiss`, and
the stale list clears.

**What the person tunes, and where.** The tree is a deploy: a new
branch is a new door, and it is law. The seat is a row: which model
walks, how often, with what budget, and the charter's words, all
with no deploy. That is the right split: law in code, fluid things
in rows.

## 14. The composer: a frontier seat

The clerk walks a tree. The composer holds an objective. That is the
difference between an economy seat and a frontier seat, and the
house already has the composer's history to draw on: the standing
agent (waymark-53u), the loop redesign of 2026-08-27 (bd memory
`no-floor-advance-one-arrival`), the iterate loop (waymark-9j2), and
the 74-entry grant that drifted (waymark-ycp). Its runs were retired
in 2026-09. This seat is how they come back.

**Why its floor is the frontier.** Four reasons, each one a thing a
tree cannot hold.

1. The objective is a specification with a bright line, not a set of
   doors: "advance a specific arrival as far as the evidence honestly
   supports, no further". Enrich, then link, then compose. Compose an
   outcome only when the goal is larger than any single evidence row.
   Where an arrival stops on that spectrum is a judgment.
2. A quiet sitting is lawful. The floor was retracted because a
   vague floor was gamed. Knowing when not to act is the caution the
   essay calls wisdom, and it is the one thing an economy model in a
   walk never has to decide.
3. It writes the house's knowledge and its own memory: insights,
   hypotheses, its journal, and letters. This is the seat where the
   voice matters, and where the substitute bar earns its keep.
4. It converses. The iterate loop is a thread with a person: the
   person says "the plan is wrong, the outcome is right", and the
   composer reworks the pieces in place over turns.

**The seat.**

```json
{
  "name": "composer",
  "charter": "You read what arrived in the house since your last sitting and advance each arrival as far as the evidence honestly supports. Enrich a bare task with an insight that cites its source and names the concrete next step; do not change the task. Link it to what it belongs with. Compose an outcome only when the goal is larger than any single row, and never one that wraps a single task. When a person iterates an outcome, rework its pieces in place; do not stage a twin. Only people mark things done. A quiet sitting is lawful; do not pad. Write one journal entry per sitting that did work, and leave a letter when you learn a rule the next sitter needs.",
  "scope": [
    {"kind": "feed", "actions": [], "filter": {"preview_as": "composer"}},
    {"kind": "task", "actions": []},
    {"kind": "remark", "actions": []},
    {"kind": "person", "actions": ["restate", "still_with_us"]},
    {"kind": "thread", "actions": []},
    {"kind": "outcome", "actions": ["create", "rework"]},
    {"kind": "insight", "actions": ["create"]},
    {"kind": "hypothesis", "actions": ["create", "restate", "still_stands", "dismiss"]},
    {"kind": "email.read", "actions": []},
    {"kind": "telegram.read", "actions": []},
    {"kind": "messages.read", "actions": []}
  ],
  "substitute_drop": [
    {"kind": "outcome", "actions": ["create", "rework"]},
    {"kind": "hypothesis", "actions": ["create", "restate", "still_stands", "dismiss"]}
  ],
  "held_for": ["<model row id for Fable 5.1>"],
  "substitute_for": ["<model row id for Opus 5>"],
  "standing_ttl_seconds": 604800,
  "cadence_seconds": 3600,
  "budget_usd_per_week": 40.00,
  "sitting_budget_tokens": 200000
}
```

The charter is 650 characters. Two sentences from the first draft
are gone, by the residual test: "only people decide" on tasks is the
scope, which gives `task` no actions; "do not offer a piece that
marks something done" is a guard on the outcome kind that already
refuses it, and its reason string says so. The rest is judgment.

Eleven scope entries, one per kind, where the drifted grant had 74.
The scope is the ruling of 2026-08-27 written as law: reads on the
evidence kinds, writes only on the knowledge kinds and the outcome.
The substitute, on Opus, keeps enrichment and loses composition and
the belief doors: it can annotate, and it cannot judge in the seat's
name.

**The fuel story is already on record.** At a cadence of one wake
every fifteen minutes with a floor of one outcome per sitting, the
fleet padded: wrapper outcomes, twins, the banned piece. That was a
damper problem. On this seat the cadence is a field, the floor is
gone by charter, the budget is a wall, and the sitting ceiling is
passed to the harness. All four are on the row, and none is a
deploy.

**The ladder for a frontier seat.** The composer's first step down
is the substitute: Opus on enrichment only, when Fable's fuel is
short. Its second is a walk that does not exist yet: if the ledger
shows that most of the composer's transitions are enrichments of the
same shape, the enrichment is a tree, and a second seat on Sonnet
can walk it. The composer keeps composition. The ledger tells the
person whether that split is worth a deploy.

**What to measure in a trial week.**

| number | what it says |
|---|---|
| outcomes accepted, declined, iterated, expired | is the composition worth its cost |
| enrichments written, and whether the task was actionable after | is the floor of the spectrum working |
| refusals per sitting | is the law spoken late anywhere on this seat |
| quiet sittings as a share of all sittings | is the seat padding, or is it waiting well |
| dollars per accepted outcome | the price of one thing you wanted |
| letters left, and whether the next sitter read them | is the memory a memory |

**Economy and frontier, side by side.**

| | the clerk | the composer |
|---|---|---|
| what holds the decision | the kind's machine | the charter and the model |
| a turn | one row, one door | the arrivals since the last snapshot |
| memory writes | none | insight, hypothesis, journal, letter |
| substitute | Haiku, same walk | Opus, enrichment only |
| a quiet sitting | impossible; the queue is empty or it is not | lawful, and the point |
| budget | four dollars | forty dollars |
| the floor | Sonnet, found in week five | the frontier, by the four reasons |
| what a person tunes | which model, how often | the charter's words, and the outcomes it iterates |

## 15. The case against data, and its answers

The owner's ruling, 2026-09-17: the seat, the model, the sitting,
and the schedule are all data in waymark. This section records the
reasons not to, so that each is answered rather than forgotten.

| the case against | what answers it |
|---|---|
| The engine cannot verify any of it. A model row is a claim, and its prices are the vendor's; a stored price drifts the day the vendor moves, and a copy that drifts is the failure this document was written to end. | A source, not a form. A price source that restates the model row on a cadence, on the pattern of the stale-price scraper. Until it exists a reprice is a person's tap, and a wrong price is a wrong cost on every sitting after it. |
| Rows are not law. The registry is fingerprinted at boot and gated by a declaration check; a seat row is not. A seat's scope can name a door that no longer exists, and nothing refuses the push that retired it. | The sweep (section 7). It is a runtime check, not a gate, and the document says so. |
| The request path gets heavier. The router loads the seat row, sums a week of sittings, and writes a counter on each request under a seat grant. | One indexed lookup, one cached sum refreshed at each sitting close, and one counter write. Bounded, and measured in the trial week. |
| Every deployment carries it. A framework kind lands in every house that runs waymark, whether or not it seats agents: a table, a migration, a surface. | The kinds are `:nav :system` and empty in a house with no seats. The cost is a table nobody fills. |
| Secrets move into the house. A schedule adapter needs a provider's token, and the engine holds it. | The Gate power pattern (R-12.11): named in the registry, held by the engine, never on a grant. |
| Knobs invite tuning. Each seat field is a lever a person can pull with no deploy, and the essay's caution is that fences arrive before crashes. | The residual rule (R-4.10) and the ruling that counts are data, not verdicts (R-11.4). A field that no ledger ever justified is cut, as `must` and `never` were. |

## 16. Acceptance

A test namespace `waymark10.seat-test` must prove each requirement
above. The cases:

1. A seat whose scope names a missing action is refused at `create`
   and at `restate`, with the entry named. (R-4.7)
2. A sitter's `restate` on its own seat is refused. (R-4.8)
3. A seat ask mints a grant with `seat` set and no scope. An ask with
   both `seat` and `scope` is refused. (R-5.1, R-5.5)
4. A request under a seat grant sees exactly the seat's scope. After
   a `restate`, the next request sees the new scope with no new
   grant. (R-5.2)
5. A substitute grant does not see the drop entries. A substitute's
   write to `self`, `journal`, or `letter` is refused; its read is
   served. (R-5.2, R-8)
6. `park` makes the sitter's request see nothing. `unpark` restores
   it. No grant moved. (R-4.4)
7. `merge` writes the fold onto `into`, closes the source, and the
   source's sitter sees nothing. The fold has one entry per kind.
   (R-6)
8. A boot with a retired action marks the seat stale with the entry
   named. The sitter sees the surviving entries. Discover carries
   `stale`. A `restate` that drops the entry clears it. (R-7)
9. A second full sitter on one seat is refused at `approve`. A
   substitute is not. (R-5.8)
10. A seat ask can request up to the seat's ceiling. A scope ask is
    capped at 24 hours. (R-5.6)
11. A seat held for one model refuses a seat ask from a session that
    declares another, and names the list. A renew that changes the
    model to one not in the list makes the next request see
    nothing. (R-5.7, R-5.2)
12. A transition written under a seat grant carries the session's
    model in its actor. (R-9.5)
13. A `restate` whose `held_for` names a retired model is refused.
    (R-4.7)
14. A `close` computes `cost_usd` from the model's prices and writes
    the prices used. A `reprice` afterwards does not change it.
    (R-10.4)
15. A seat whose closed sittings of the last seven days reach its
    budget serves nothing. Discover carries spent, limit, and
    resumes_at. A sitting closed eight days ago does not count.
    (R-5.2, R-7.4)
16. A sitting left open past two cadences is marked abandoned by the
    boot sweep. (R-7.6)
17. On a walk seat, a `queued` row's envelope offers only open, an
    `opened` row's offers only research,
    a `researched` row's offers only yes and no, and a leaf offers
    none to the sitter. A `yes` births exactly one task and stamps
    it. (R-12.9, section 13.8)
18. While a sitting is open, a committed transition under its grant
    adds one to `transitions`, and a 409 under its grant adds one to
    `refusals`. A transition under another grant adds nothing. The
    counts are frozen at `close`. (R-10.6)
19. A `restate` that changes `held_for` with no `note` is refused. One
    with a note is served, and the transition log holds the note.
    (R-4.7, R-11.2)
20. A `create` or `restate` whose charter is longer than 1200
    characters is refused. (R-4.2)
21. The corrections query returns a person's `reopen` on a row whose
    last transition was the seat's sitter's `no`, and does not return
    a person's transition on a row the sitter never moved. (R-11.3)
22. A sitter's `create`, `park`, or `retire` on a seat is refused by
    `a-person`. A person's is served, and so is a delegate's: an
    agent principal that carries `acts-for`. A bare agent's is
    refused. (R-4.7)
23. The ledger route returns the six answers for a window, and
    discover names the route. (R-11.3a)
24. The first request that meets a wall writes `halt` with the
    reason and raises one feed item to the approver; a second request
    at the same wall writes nothing more; the first request that
    passes clears `halt`. (R-7.7)
25. Creating a seat creates its schedule row and, through a fake
    adapter, one provider copy with the seat's name, its cadence as
    cron, `held_for`'s first model, and the fixed prompt. A `restate`
    of cadence pushes again; `park` pauses; `retire` deletes. The
    prompt never changes. (R-12.2, R-12.3)
26. Retired: the read-back and its `drift` are removed (R-12.3). A
    provider with no token serves the schedule `broken` with a note.
    (R-12.11)
27. `offer_key` by a person stores the key, and no projection of the
    row shows it. A bare agent's `offer_key` is refused. A create or
    restate that carries `sitter_key` is refused. `revoke_key` clears
    it. (R-12.12)
28. `initialize` answers an `Mcp-Session-Id`. A call naming an
    unknown session is answered 404. A call with no session id is
    served as before. (R-12.13)
29. `waymark_sit` with the seat's key on a known session binds it: a
    following discover on that session names the sitter `seat:{id}`
    and carries `doors.ask.seat` for the seat. The same discover
    without the session id names the delegate. A wrong key, a caller
    that is not a delegate, and a client that keeps no session are
    each refused in a sentence. (R-12.14)
30. A transition made through a bound session carries the sitter as
    its actor, and the seat's open sitting counts it. (R-12.15)
31. A Stop hook report that carries the seat's key closes the seat's
    open sitting. The sitting holds the four token counts, the turn
    count, and a `cost_usd` from the model's prices. A report with a
    wrong key is answered 404. A second report is answered 409.
    A seat session whose environment carries no URL is held at its
    stop one time and closes its own sitting through the connector.
    (R-12.17, R-10.4)
32. After the close, the next `waymark_sit` opens a fresh sitting.
    Two sessions that sit with different session ids hold two open
    sittings, and a report closes the one its `harness_session`
    names. (R-12.14, R-12.17)
33. `link` by a person moves the schedule row from `broken` to
    `live`, and no projection of the row shows `fire_token`. `unlink`
    moves the row back to `broken`, with the note that says no link.
    (R-12.18)
34. `fire` on a linked seat that is active sends the POST through a
    fake provider, writes `last_fired_at` and `last_run_url` on the
    schedule row, and counts one transition. A 429 from the provider
    leaves the row `broken` with the retry sentence, and the next
    fire that goes out clears it. A 400 paused answer moves the row
    to `paused`. A 401 and a 404 each leave the row `broken` with
    their own sentence. (R-12.19, R-12.20)
35. `fire` on a parked seat, on a halted seat, and on a seat whose
    schedule has no link is refused with the sentence, and the fake
    provider gets nothing. A bare agent's `fire` is refused the same
    way. (R-12.20)
36. A committed transition that matches a door subscription fires the
    seat one time, and the text names the row. A second match inside
    `fire_interval_seconds` does not fire, and it sets
    `wake_pending`. (R-12.22)
37. A match while the seat has an open sitting does not fire.
    (R-12.22)
38. A queue of 19 rows does not fire a seat whose entry asks for 20.
    The twentieth `create` fires the seat one time, and the text
    names the kind, the count and `at_least`, and names no row.
    (R-12.24)
39. A damped count wake sets `wake_pending` and releases one fire
    when the sitting closes. An entry's `filter` narrows the count,
    so rows outside the filter do not reach the size. An `at_least`
    of 0 is refused at `create` with the sentence. (R-12.24)
40. A seat created with no `mode` is `fired`. An interactive seat
    refuses a bare agent's `waymark_sit` with the sentence, and
    admits a delegate's. The sitting carries the seat's `mode` and
    the delegate's `person`. `fire` on an interactive seat is
    refused with the sentence. The engine mints no schedule row for
    it, and the wake consumer passes it by. (R-10.8, R-12.20)
41. A `tally` writes the four counts, `tallied_at` and a running
    `cost_usd` on the open sitting, and the sitting stays `open`. A
    second tally replaces the counts of the first. (R-12.25)
42. The week's sum counts an open sitting's running cost, so the
    budget wall drops in the middle of a sitting. A sitting whose
    tallied counts reach `sitting_budget_tokens` meets
    `sitting_budget_reached` with its own sentence. (R-12.27)
43. `POST /api/-/sittings/tally` answers 200 with the open sitting
    and its running cost, 404 with `No seat answers this key.`, 409
    when the seat has no open sitting, and 422 on a malformed body.
    (R-12.25, R-12.17)
44. The sweep closes an open interactive sitting whose `tallied_at`
    is older than `sitting_idle_seconds`, with the last tally's
    counts and the note that names the seconds. It abandons one that
    waited as long with no tally at all, with no tokens. It leaves a
    fresh sitting open. The hook reports on Stop and on `SessionEnd`,
    never closes an interactive sitting, and never holds the stop.
    (R-7.6, R-12.25, R-12.26)
45. A tool answer of N bytes under a bound session adds one call and
    N bytes to `served`, under that tool's name. A second answer adds
    to both counts. A 404 or a 409 answer counts its bytes too. A
    call from a session with no open sitting counts nothing, and a
    call under the same grant after the `close` does not move the
    closed row. The ledger answers `served` by tool over the window,
    and `bytes_per_transition`. (R-10.6a, R-11.3)
46. A `waymark_sit` on a seat that walks a queue answers `walk` with
    the charter and the rows, oldest first, not more than
    `rows_per_firing` of them, each with its summary projection and
    its doors, and each door with its input. A row outside the
    sitter's grant is absent. A seat that walks nothing answers no
    `walk`. A door with `safety.confirm` carries the sentence to echo
    back. The sit's own answer counts under `waymark_sit` on the
    sitting it opened. (R-12.28, R-10.6a)
47. A seat scope entry that filters a bench power by `repo` or by
    `path` narrows what the sitter may touch. A call inside the filter
    forwards. A call outside every entry refuses and reaches no rig. A
    call that names no path reaches the rig with `allow`. A bench call
    from a bound sitting carries `seat` and `sitting`. (R-12.30)
48. A sit on a change that names a head branch carries `feedback`: the
    pull request the rig answered, the rig's findings in the rig's own
    order, and the rig's `unavailable` list. A sit on a change with no
    head branch and no round makes no `feedback` call. A refusal and a
    dark rig each answer no `feedback` key, and the sit answers all the
    same. (R-12.31)
49. A seat that walks a queue of asks is created with no refusal. Its
    sit answers the ask rows, one change row with the `submit` door, a
    bench on the branch the policy's pattern made from the ask's own
    id, and the orientation. A second sitting on the same ask finds
    the first sitting's change and mints no other. A scope that does
    not name one repository answers no bench and a `bench_note`: a
    `bench.edit` with a comma, and a `bench.read` that leaves out the
    edit repository, each open none. A `bench.read` that names the
    edit repository and another opens the bench on the edit
    repository and lists the other in `reference_repos`; a read that
    names it passes the grant, and an edit that names it does not. The
    next source pass adopts the row the seat built, and mints no
    second one. (R-12.32)
50. The change the sit mints carries `born_from`: the walk kind, a
    colon and the walk row's own id. The adoption writes GitHub's id
    over `change_id` and leaves `born_from` as it is. A merged pull
    request on such a row completes the task it was born from, with
    the engine's own hand. A task that is already done, a task that is
    gone, and a door that refuses each leave the change at `merged`
    and raise no error. A change GitHub gave us carries no
    `born_from`, and its merge completes nothing. (R-12.32)
51. A `prepare` the rig refuses answers a `bench_note` that names the
    command and the reason, and not the sentence for a bench that said
    nothing. A seat-born change with no number and no round, at `open`
    or at `stuck`, whose branch is not the policy's pattern with its
    walk row's id, gets the new branch through `rebranch` at the next
    sit and stands at `open`. A change that has spent a round keeps
    its branch. A delegate agent with `acts-for` unsticks a change,
    and a bare agent is refused. A ticket's change that was stalled,
    then ungroomed and groomed again, is `open` at the next sit with
    its rounds at zero, and the sit offers `submit`; a stall with no
    groom after it, the round ceiling's included, stays `stuck`.
    (R-12.29, R-12.32)

52. A fire on a seat with `instructions` sends the composed text: the
    instructions, then the `Seat:` line with the seat's id and name,
    then the person's prose in a `routine-fire-payload` block. A fire
    with no text sends the first two parts only. The transition holds
    the prose alone. A seat with no instructions sends the prose
    alone, as before. Nothing is cut. A `restate` writes
    `instructions`; a `create` on a model that carries `sitter_key` is
    refused. A `waymark_sit` with a seat and that seat's own key
    binds it, and so does the `sitter_key` of the seat's chair. A key
    that answers no seat is refused with the uniform sentence. A sit
    with a seat on an interactive seat is refused as before. A seat
    whose schedule has no link fires through the chair's link, and a
    schedule with its own link fires through that link.
    (R-12.33, R-12.34, R-12.35, R-12.36)

53. A person opens a judge on a kind the engine never judged before,
    with one `judgment` row and one seat, and with no deployment. A
    `promote` refuses a judgment whose subject kind is absent, whose
    verdict names repeat, whose queue key is not filterable, or whose
    consequence is not a door of the subject kind, and it names the
    check. A seat with the judgment walks the subject rows under the
    judgment's queue, minus the subjects with a standing verdict, and
    the sit answers the verdict names, their sentences and
    `remedy_max`. A `judge` with a name outside the vocabulary, with no
    remedy, with a remedy past the ceiling, or on a subject that
    already carries a standing verdict under that judgment is refused.
    A verdict is a row about a row: it holds the judgment, the subject
    kind, the subject id, the verdict, the remedy and `said_by`. An
    agent's `judge` that carries `corrects` is refused; a person's is
    served, it moves the first row to `overruled`, the first row
    stays, and it fires no consequence. A judgment with a consequence
    walks that door on the subject after a verdict, and a refused door
    leaves the verdict as it is. Two judgments on one kind each take
    one verdict on one subject. The ledger answers the correction
    count for each seat and for each judgment. (R-13.1 to R-13.9)

54. A fire on a seat with `instructions` carries a key. The key is on
    the line under the `Seat:` line. The seat row holds the hash of
    that key and holds no key. A `waymark_sit` with that key and that
    seat binds the session. A second sit with the same key is refused
    with the uniform sentence. A key that no sit spends stops
    answering after the seat's `sitting_idle_seconds`, and it is then
    refused with the same sentence. The fire transition holds the
    person's prose alone, and it holds no key. A seat with no
    instructions fires with no key. A Routine whose prompt carries a
    chair key still sits. A `create` or a `restate` that carries
    `fire_keys` is refused. (R-12.37)

The conformance suite must invoke every new door. `make check-queue`
must pass. The `approval_request` and `grant` fingerprints move,
because both schemas gain fields; the pinned hash in
`waymark10.decision-sugar-test` must be updated with the change.

## 17. Decisions on record

Each decision, its alternative, and the reason. The reversed drafts
stay here, because a record that is rewritten is a record nobody
trusts.

- **The seat is the bill, and waymark lowers it.** The first three
  drafts (2026-09-16) were written from the essay's seat downward:
  an office, then its fields. The owner's statement the same evening
  put cost first: seats exist because fuel is finite, and waymark
  exists to make a cheaper model adequate by speaking the law at the
  door. Section 1 is the result, and each field in section 4 was
  kept only if it lowers the bill or measures it.
- **The charter is the residual.** The first drafts had `must` and
  `never` lists beside the charter. Each sentence a model pre-loads
  is fuel, and a rule in prose is a fence not yet written. One field,
  capped, holds the judgment and nothing else.
- **Refusals are waymark's backlog.** A 409 served to a sitter is
  fuel spent on law the model did not know. The engine counts them
  on the sitting, because the harness cannot see them and the person
  cannot fix what nobody counts.
- **A key in the instructions makes the Routine the sitter.** The
  first design of the driver had the sitter bind as its own member
  through the agent door, with a leash keeper renewing a cookie in
  the Routine's MCP config. The owner ruled on 2026-09-17 that the
  driver is a Claude Routine with the engine's connector attached,
  and that a key in its instructions, with the connector's own
  credential, must be enough. The connector's credential is one per
  person and tool, so the key is what tells one session from the
  rest, and the MCP door keeps a session so the key is shown once.
  The alternatives were a second connector per seat, which the owner
  declined, and a key on every call, which a model forgets. Section
  12.1 is the result. The recorded punt that the MCP handshake is
  not a declaration door is retired for a keyed session: its
  declaration is the schedule's model, as R-12.8 always said.
- **A person's delegate opens a seat.** The first build of
  `a-person` admitted the human type only, and refused the owner's
  own connector, because the connector resolves to an agent
  (`spec-connector-door.md` § 3). The owner ruled on 2026-09-17 that
  the law changes, not the grant: a delegate is a person signed in
  through a tool, the identity gate marks it `acts-for` from a
  verified token and nothing else can, and the members gate admits
  it only while that person is an active member. The delegate still
  wears a grant, so the seat's doors open only when the person
  approved a scope that names them, and `not-a-sitter` still refuses
  a delegate whose grant cites the seat. The rule the wall protects
  is unchanged: an agent does not widen its own authority. A bare
  agent, with no person behind it, is refused as before.
- **A seat is a resource, not a declaration in code.** The first
  draft (2026-09-16, morning) chose a declaration, because the
  declaration gate fails on the push that retires an action. The
  owner ruled the same day that a seat must change with no deploy,
  because the essay's seats are fluid. The gate's job moved to the
  boot sweep (section 7).
- **Fuel is a ledger in the house.** The second draft punted tokens
  as "outside the house". The owner ruled the same day that the cost
  of models goes up and fuel is a high priority. The sitting kind,
  the prices on the model, and the enforced budget are the result.
- **The grant is a pointer, not a snapshot.** A snapshot is a copy,
  and the copy is the failure on record. The human verdict for a
  widening is the person's `restate` or `merge`, judged by
  `not-a-sitter`. The approver of a seat ask approves an office.
- **A stale seat degrades. It does not die.** A dead leash was the
  disaster twice.
- **Park does not revoke.** Revoke is one-way, and an unpark would
  cost a tap.
- **Merge does not mint.** The person who merges is present, and each
  moved sitter costs one tap in the same sitting. A mint from the
  merge handler would be a second post-commit effect at the wire
  boundary while waymark-442.14 is open on the first.
- **One full sitter per seat.** "Who sits here" must be a one-row
  answer. Substitutes are the named exception.
- **The `role` kind stays.** A role is a name a member holds. A seat
  is an office with authority.
- **The model is a claim.** The engine cannot see the model. The
  harness declares it, and the check catches the harness bug the
  essay describes.
- **The budget window is seven days from now,** not a calendar week.
  A declared window is a follow-up if the fixed one is wrong.
- **Counts are data, not verdicts.** The fourth draft let refusals
  per week and corrections per transition decide whether a step
  down held. The owner ruled (2026-09-17) that so long as what was
  done is audited, the counts need not mean anything by themselves:
  keep them as data, use them where they show a signal, drop them
  when they do not. The audit is the truth.
- **A wall is hard, and it alerts.** The three walls of R-5.2 stay
  hard. The owner ruled (2026-09-17) that each raises an alert a
  person sees, so action can follow. `halt` and its feed item are
  the result.
- **The seat is the only thing a person manages.** The fifth draft
  left the Routine's name, cadence, and model as copies a person
  kept in step by hand. The owner ruled (2026-09-17) to remove the
  Routine as a thing a person edits and give the seat a link to the
  means by which a sitting is created. The `schedule` kind, mirrored
  out through an adapter on the calendar's pattern, is the result.
- **All of it is data in waymark.** The owner ruled (2026-09-17) that
  the seat, the model, the sitting, and the schedule are rows. The
  case against, and what answers each part of it, is section 15.
- **One full sitter per seat stays.** Confirmed 2026-09-17. If a
  queue ever outruns one firing, this is the first rule to bend.
- **The numbers stand until measured.** The charter cap, the rows
  per firing, the seven-day window, the two-cadence abandon rule,
  and the five-sitting read are guesses with reasons. The owner
  ruled (2026-09-17) they are fine for now and change when a ledger
  says so.
- **The driver is the harness's scheduler, not a script of ours.**
  The fourth draft had a shell loop that started one model turn per
  row. The owner ruled (2026-09-16, late) to use the native things: a
  Claude Routine, a scheduled Jules session. The seat row holds what
  a schedule needs, the prompt is a pointer to the seat so the
  charter is never copied, and the one-row-per-session form comes
  through the scheduler's API later. The cost is a shared context
  across the rows of one firing, capped by `rows_per_firing`.
- **The Stop hook is the session's end.** A Routine run is one
  prompt, so its one Stop event is where the bill is known. The
  engine does not poll the harness: the run's fire token cannot read
  anything, and no session API exists. The transcript on the
  container's disk is the exact record of every API response, and
  the hook is the one path that exists today. The session copies its
  own id into the sit, but the bill is the hook's, so a wrong id
  costs a pairing and never the truth. The hook once held the stop
  and gave the counts to the session, to close its own sitting
  through the connector, in an environment that carried no variable.
  The transcript key the sit answers made that hold needless: it
  opens the usage door and the close from any environment, so the
  hook never holds the stop.
- **The Routine is made by hand and linked; the engine fires it.**
  Section 12 mirrored the Routine out through the adapter of R-12.2.
  The API answers one endpoint, which fires a run, so there is
  nothing to push and nothing to read back. The alternative was to
  wait for a create endpoint, which leaves the seat on its cadence
  alone. The owner ruled (2026-09-17) that a seat must be fired on
  demand and on events. The person makes the Routine one time, copies
  the fire URL and the token, and links them to the schedule row.
  One row, not two kinds: the cadence and the fire link are fields of
  the schedule row, and the events are rows of the transition log.
  The fire itself is a consumer's act, because the log is the record:
  the transition is committed before anything leaves the house, the
  ledger counts it, and a refusal from the provider is a note on the
  row. A door that waited for the provider's answer would make the
  provider's health the seat's health, and a person's fire would fail
  for a reason the person did not cause. Section 12.2 is the result.
- **A step down is judged by corrections, not by cost.** Cost always
  falls on a step down. The only question is whether the outcomes
  held, and a correction is the one record of an outcome that did
  not.
- **The mode is the seat's.** An earlier draft read the mode from the
  principal: a delegate's sit was interactive, and a Routine's run
  was fired. The owner ruled (2026-09-17) that the seat defines the
  mode. A seat is a charter and a bill, and the two modes bill in
  different ways, so one seat in two modes hides which sittings the
  ledger is reading. The audit chair is therefore a second seat, with
  the same charter and the same scope, and the ledger compares a seat
  with a seat (R-10.8).
- **Research is an engine step, because the mail was the bill.** The
  seventh counter measured the clerk's first sitting on the cheaper
  model (2026-09-18): one `waymark_power` call answered 179,483 bytes
  for three messages, which was 80 percent of the 223 KB the model
  read; the query page was 4 percent. Each turn after that read the
  same bytes again — 1.79M cache-read tokens over 25 turns, 62
  percent of the 0.58 USD. The bill is the sum, over the turns, of
  everything read before, so the largest early answer is the lever.
  The open handler therefore reads the message itself, through
  the Gate proxy under the sitter's own `email.read` grant (the ctx
  `:power` hook), and writes `body_excerpt` — 4,000 characters of
  plain text — with `body_cut` beside it. One fetch for each row
  replaces a re-read on each turn, and the model never holds the
  power to do it. The engine's own reach never refuses the door: no
  hook, a dark Gate or a rig that says no writes no excerpt, and the
  transition commits. `waymark_power` stays for the rare full read,
  and it now takes `text_only` and `max_chars` so a caller can ask
  for the words instead of the markup; what the shape removed is
  recorded on the sitting's `served` line as `dropped`.
- **The tally is the safety net under the wait.** The owner's reading
  (2026-09-17) is that the sitting does not change: the session waits
  for the next instruction, and the person says when to close. The
  wait is then the whole difference between the two modes, and an
  interactive sitting nobody closes costs a day of usage that nothing
  records. The alternative was to close on each Stop event and to
  open a fresh sitting on the next turn, which makes one afternoon
  into forty sittings and loses the chair as one record. The tally
  writes the counts on the open sitting on each turn, so the ledger,
  the week's wall and the sitting's own ceiling all read a sitting
  that is still open (R-12.25, R-12.27).
- **The walk's filter lives on the scope entry, not on the seat
  row.** A seat could walk only a kind that filtered its own queue,
  so a kind that declares no default filter could not be walked at
  all. `plan` in mealplan10 is one of those kinds. The first fix
  considered was a `walk_filter` field beside `walk` on the seat row.
  A scope entry already carries a filter in the grant's own grammar,
  and a second field would have been a second place to say the same
  thing. Two places disagree the first time somebody edits one of
  them. So the walk reads the filter on the scope entry that opens
  the walked kind. Then one map says what the seat sees and what it
  walks. A row that leaves the filter leaves the seat's sight in the
  same commit, which is the behaviour a queue wants: work that is
  done is out of the collection and out of the leash together. The
  price is the guard `walk-leaves-its-filter`. A filter the seat
  cannot get a row out of is a queue that never drains, and the seat
  bills for the same rows every wake. Over `state` the engine can
  prove the way out, because the machine is declared: one door in
  that entry must leave the filtered state. Over a data field the
  engine can prove nothing, because a handler writes that field and
  no reading of the declaration says which one. A filter over a data
  field is therefore accepted only when the walked kind declares a
  default filter of its own. That default is the kind's own word
  about which rows are the work waiting, and the entry's data filter
  narrows the leash beside it. A kind that declares no default filter
  is refused a data filter, because there the entry is the whole of
  what narrows the walk. The filter grammar stays equality only. A
  seat cannot walk two states in one filter, and widening that
  grammar is a change to the grant (waymark-fp62.12).

## 18. Recorded punts

- A cross-check of the model claim against the MCP client name. It
  verifies the client, not the model.
- A hook that runs when the container is reclaimed in the middle of
  a turn. No Stop event comes, so that sitting stays the sweep's.
- The hook posts one time for each Stop. A person who continues a
  run's session by hand makes turns that no sitting counts.
- The closing call's own tokens. The hook sums before the close, so
  the last call is not on the bill.
- A composed seat page that answers the six questions of R-11.3 on
  one screen, with the ladder's steps and the audit beside them. The
  queries exist; the page is a surface declaration away, as the
  member page was.
- Trust that accrues by rule, such as a longer leash after N clean
  sittings. The person sets the ceiling by hand.
- A step down the engine proposes on its own, when refusals are zero
  and corrections are flat for N sittings. The numbers are there.
  The person pulls the lever, because the essay's caution is that a
  fence nobody signed is a fence nobody trusts.
- A seat that a person creates from a declared template. The
  substitute drop-list is already a narrowing of a scope, so the path
  is open.
- The 30-minute default on an anchorless scope ask (waymark-h6y) is
  unchanged. A seat ask defaults its leash to the seat's ceiling.
- A summary of a message instead of a cap on it. It would spend
  tokens to save tokens, and the first 4,000 characters are what the
  verdict needs.
- Gate answering plain text by policy. That is the right place for
  it, and it is outside this repository; the cap here is what this
  engine can enforce on its own.
- A cap for each seat. 4,000 characters is the default the engine
  holds; a seat may carry its own later.
- The exact pairing of a fire to its sitting. The provider's answer
  names the run page's session id, and the sitting carries the
  harness's own id. The run URL on the schedule row is enough to find
  the run by hand (R-12.23).
- A queue of the fires the provider's run cap refused. A 429 breaks
  the schedule row, and the next fire that goes out clears it. The
  fires inside the cap are lost, and a person fires again.
- The fire on a GitHub event. It belongs to the factory, which hears
  those events. This engine hears its own transition log.
- A rename of `schedule` to `routine`. The row now holds a link to a
  Routine, and no copy of one. The name can follow later, with a
  migration.
- The read-back of R-12.3 is no longer a punt: the provider mirror is
  removed. The Routines API is fire-only, so there is no copy to read
  back. Ticket 274a4150 disconnected the mirror, and ticket 28814005
  dropped the schedule's `external_id`, `pushed_at`, `seen_at` and
  `drift`, with a migration that takes them off every stored row.
- A price source that restates model rows on a cadence (section 15).
- Adapters for providers beyond the Claude Routine. Jules and cron
  are named in the enum; the first adapter built is the Routine's,
  because the trial runs on it. The local fire server
  (docs/spec-local-fire.md, waymark-fp62.19) takes the other path and
  answers the Routine wire itself, so no adapter is necessary for a
  machine of the house.
- A refusal log with the door, the guard, and the sentence, beyond
  the count. The count is enough to find the seat. The log is what
  the fence census (leg 2) reads to find the guard.
- Turn-level cost inside an interactive sitting. The tally is one sum
  over the sitting, so the record does not say which correction cost
  what. Keeping the turns is a later leg.

## 19. Effort

**Medium, leaning large.** One new file, `seats.clj`, with four
kinds: the seat (six actions, eight guards, two concealed
transitions for `halt`), the model (three actions, one guard), the
sitting (three actions, one handler, two counters), and the schedule
(engine-owned, one adapter protocol on the calendar mirror's
pattern, with the Claude Routine adapter first). One
guard on three own-surface doors. Two optional fields on `grant` and
two on `approval_request`. One field on the session and one on the
principal, accepted at two auth doors and the MCP initialize. The
router's seat resolve gains one row load and one sum, and the
router's commit and refusal paths each gain one counter update on
the open sitting. `boot-revise!` gains two steps. The migration adds
three tables and four nullable columns. The scope schema, the four
scope guards, `merge-scope`, `no-self-dealing`, and `one-spelling`
are reused as they are. The delta from the third draft is two
counters at close, one guard on one door, and the cut of two fields.
Two things the earlier drafts did not count: the ledger route with
its corrections window is a new query; and the sitting's close is a
harness hook, not engine code. There is no driver script: the
scheduler is the harness's, the schedule kind mirrors to it, and the
tick script stays as it is. The adapter and its credential are the
part of this leg that reaches outside the house. The fire door of
section 12.2 adds two doors to the schedule, one door and two fields
to the seat, and one more adapter with its fake. The wake consumer
is one namespace over the transition log, with a cache of the active
seats and a tick for the damper. The count wake of R-12.24 adds two
fields to the wake entry schema and one count query to that
consumer, which reuses the collection count the list page already
runs. The interactive sitting of section 12.3 adds two fields to the
seat and three to the sitting, one door with a handler that prices an
open sitting, one route beside the close route, one wall reason, one
sum in the week's total, one branch in the sweep, and two events in
the harness's hook.

## 20. Requirements: the judgment and the verdict

This section is the thirteenth group of requirements, and its numbers
are R-13.1 to R-13.9. The section number 13 belongs to the email
clerk's story, which holds no requirements. Bead: waymark-fp62.11.

A judgment is data. One row names the subject, the queue, the
verdicts and the correction. A verdict is a row about a row. A person
opens a judge on a new kind with one row and one seat. The person
writes no code, and the house makes no deployment.

Today a judged kind writes its own verdict doors in code. The
`ci_run` kind has three classify doors, a stamp door, a person's
reclassify door and three scenarios. That is 437 lines for one kind.
A judge on a second kind is a second file and a second deployment.
Waymark holds its declarations as data, and a judgment must be data
too.

**R-13.1** The engine must serve a framework kind `judgment`. One row
must declare one judgment. The row must name the subject kind. The
row must name the queue, which is a filter on the subject kind. The
row must name the verdicts. Each verdict must have a name and one
sentence. The row must name the remedy ceiling. The default ceiling
is 240 characters. The row can name a consequence door on the subject
kind. A judgment must have the states of a definition: `draft`,
`promoted` and `superseded`. `superseded` is terminal.

A judgment must have these fields.

| field | type | meaning |
|---|---|---|
| `name` | string | the token a seat and a verdict spell. One spelling for each promoted judgment. |
| `subject_kind` | kind name | the kind this judgment judges |
| `queue` | map of field to value, can be empty | the filter that makes the queue. Each entry is a plain equality. An empty map is the whole kind. |
| `verdicts` | list of `{name, sentence}`, 1 to 12 | the vocabulary. The name is what the seat says. The sentence says when to say it. |
| `remedy_max` | int, default 240 | the longest remedy one verdict can carry, in characters |
| `consequence` | action name on the subject kind, optional | the door the engine walks on the subject after a verdict. R-13.5. |
| `notes` | string, optional | why this judgment exists, in the person's words |

A judgment must have these actions.

| action | from | to | actor | effect |
|---|---|---|---|---|
| `create` | — | draft | the principal the grant admits | opens the judgment |
| `revise` | draft | draft | the principal the grant admits | changes the fields |
| `promote` | draft | promoted | a person | the checks run here. The judgment projects its queue. |
| `supersede` | promoted | superseded | a person | the judgment stops. `successor` names the judgment that follows it, when there is one. |

The declaration checks must run at `promote`. The checks are four.
The subject kind must be a kind the engine serves. The verdict names
must be distinct. Each key of the queue must be a filterable field of
the subject kind. The consequence, when the row names one, must be a
door of the subject kind. `promote` must refuse a judgment that fails
one check, and the refusal must name the check. A judgment that fails
a check must not project.

**R-13.2** The engine must serve a framework kind `verdict`. A
verdict is a row about a row. A verdict must have these fields.

| field | type | meaning |
|---|---|---|
| `judgment` | judgment ref | the judgment this verdict is said under |
| `subject_kind` | kind name | the kind of the row this verdict is about |
| `subject_id` | row id | the row this verdict is about |
| `verdict` | string | one name from the judgment's vocabulary |
| `remedy` | string, 1 to the judgment's `remedy_max` | what somebody must do next, in one sentence |
| `said_by` | member ref | who said it. Engine-written. |
| `corrects` | verdict ref, optional | the verdict this one overrules. R-13.3. |

A verdict must have the states `said` and `overruled`. `overruled` is
terminal. The create door of the verdict kind must have the name
`judge`. A seat writes a verdict through `judge` and through no other
door. The door must take the verdict name and the remedy. The name
must be one name of the judgment's vocabulary. The remedy is
necessary. A door that gets no remedy must refuse.

These guards must judge `judge`.

| guard | rule |
|---|---|
| `judgment-is-promoted` | the judgment stands at `promoted` |
| `verdict-is-in-the-vocabulary` | the verdict name is one of the judgment's names |
| `remedy-within-the-ceiling` | the remedy is 1 to `remedy_max` characters |
| `subject-is-a-row` | `subject_id` names a row of the judgment's subject kind |
| `one-standing-verdict` | no verdict of this judgment stands at `said` on this subject |

A seat must write one verdict for one subject under one judgment. A
second `judge` on the same subject under the same judgment must be
refused.

**R-13.3** A person corrects. The correction is a second `judge` that
carries `corrects`, and `corrects` names the verdict the person
overrules. An agent must not carry `corrects`. The engine must refuse
a `judge` with `corrects` from a bare agent.

The correction is a second verdict row. The row cites the first row.
The first row stays on the record. The engine must move the first row
from `said` to `overruled` through the hidden door `overrule`. The
engine walks that door with its own hand. No seat sees it.

The ledger must count the corrections for each seat and for each
judgment. A correction counts when three things are true: the verdict
row carries `corrects`, a person said it, and the overruled verdict's
`said_by` is the seat's sitter. That count is the measurement of the
seat, as the reclassification count is today (R-11.3).

**R-13.4** The queue is a query. The `seat` kind must gain one
optional field, `judgment`, which is a judgment ref. When the seat
names a judgment, the seat's `walk` must be that judgment's subject
kind. The scope must name the `verdict` kind with the action `judge`.
The scope must name the subject kind with no action. The engine must
refuse a `create` or a `restate` that breaks one of these three
rules. The scope must not name `correct`, because a correction is a
person's work.

The judgment changes the walk and the answer of the sit. The seat
walks the subject kind under the judgment's queue, and it walks no
other rows. The engine subtracts the subjects that carry a standing
verdict under that judgment, so a subject leaves the queue at the
moment the seat judges it. The sit answers the subject rows as
R-12.28 gives them: each row with its summary projection and its
doors, oldest first, and not more of them than `rows_per_firing`. The
sit also answers a block `judgment`. That block holds the verdict
names, the sentence of each name, and `remedy_max`. The sitter
therefore reads its vocabulary from the sit, and the charter does not
repeat it.

**R-13.5** The consequence is the engine's, and not the seat's. When
the judgment names a consequence, a consumer must hear each `judge`
and walk that door on the subject. The consumer walks it under the
engine's own hand, and it is best-effort: a door that refuses leaves
the verdict as it is and raises no error. The seat must not see the
consequence door. A correction must fire no consequence. A judgment
that names no consequence must have no effect on the subject. The
verdict is the product.

**R-13.6** Two judgment rows can name one subject kind. Each judgment
has its own verdicts, its own queue and its own count. One subject
can carry one standing verdict under each judgment. The guard
`one-standing-verdict` counts under one judgment alone.

**R-13.7** The subject can be the engine's own row. A judgment can
name `sitting`, `grant` or `seat` as its subject kind. The audit
brief of waymark-fp62.8 is a judgment on `sitting`.

**R-13.8** The `ci_run` kind keeps its inline doors. Its verdict
moves the subject's own state, and the label push of the GitHub
source hangs on that state. That is the one special case. A judgment
on `ci_run` is the worked example of the routine, and it does not
replace those doors.

**R-13.9** The documents must show the judgment. This section gives
the requirements. `docs/routines/judge.md` gives one routine that
opens a judge on any kind in three steps: make the judgment row,
promote it, and open the seat with the judgment in its scope.
`README.md` names the two kinds in a kind table.

## 21. Requirements: delegated authorship (waymark-aj52)

A seat can author other seats. The person writes it a ceiling, and
its sitter may then do at a seat's doors what the person may do.
Some of that goes straight through. The rest waits for the person's
tap. `server/delegation.clj` holds the law.

**R-14.1** `delegates` on a seat is the ceiling. It holds a `scope`
in the shape of `scope`, and caps for `budget_usd_per_week`,
`sitting_budget_tokens` and `held_for`. A seat that carries it is a
delegating seat. The ceiling is not the author's own scope, so a mayor
can give bench.write on repo `bench` without holding it.

**R-14.2** A seat never restates itself or any seat whose grant it
holds. Its own scope, charter, budgets and ceiling stay the person's.

**R-14.3** A child must fit under the ceiling. Each child scope entry
must fit one ceiling entry: the same kind, only the actions that entry
lists, only its ids when it names ids, and every filter pair it
carries. The child's budget, token ceiling and models must fit under
the caps. A child cannot carry `delegates` of its own, and it cannot
set `ignore_sitting_budget`.

**R-14.4** Every authored seat records `authored_by` and `owner`.
They are written at birth, or by the person's `hand_to`, which names
a delegating seat the live seat fits under (R-14.3); the person's
`take_back` clears `authored_by` and the approval. An author never
writes them alone: from an author, both doors are held. The seat
appears in the owner's feed (the `delegated` population) until the
owner approves it.

**R-14.5** An authored seat is born `parked`. The owner's first
unpark is the approval, and it writes `approved_by` and
`approved_at`; a seat handed by `hand_to` is approved by that same
tap. Both doors run from `active` alone: a parked seat is unparked
first. After that, the author may restate the child within
the ceiling with no new tap, and each restate is a normal transition.
Park is not fenced, because it only takes authority away. Unpark,
merge and retire are the owner's.

**R-14.6** A delegating seat may create a judgment. It may promote
one only when a seat it authored cites the judgment and is still
parked. An authored seat may be born citing a draft judgment, and the
unpark is refused until that judgment is promoted.

**R-14.7** Nothing the author asks for is refused outright. A call
that breaks R-14.2 to R-14.6 becomes a `held_call` with a `door` and
an `owner`, and the router answers `202` with the held row and the
sentence. The sentence names the invariant, and for a ceiling miss
it names the ceiling entry that would have admitted the call. Only
the owner can answer a held seat call. The owner's Allow replays the
call as the author. The replay presents the author's If-Match, and
it lands in the target's history. A sitter of a seat with no ceiling
is still refused by `not-a-sitter`.

**R-14.8** `ignore_sitting_budget` on a seat lifts the per-sitting
token ceiling. The `sitting_budget_reached` wall then never stands.
The weekly dollar budget still applies.

**R-14.9** A person's lever is approval-required, never person-only.
R-14.5's levers and R-14.7's held call are one case of a rule that
holds for every kind: a guard that refuses an agent because it is an
agent either opens under a person's approval (a delegate acting for
the person, or a grant the person approved) or is a hold (`:hold
true`, with `holds/approved-hold?` before it denies), so the agent's
call waits for the person's tap instead of dying as a `409`. A wall
that stays a flat refusal does not guard a lever: it decides whose
room a row is born in. CI enforces this:
`workqueue10/test/workqueue10/agent_walls_test.clj` judges every guard
every module declares as a bare agent and as a bare person, and fails
on a wall only the agent's type closes unless it holds or is named,
with its reason, in that test's `flat-walls`.

## 15. The house merge line

This section gives the requirements for the house merge line in
factory10: how the house's merge pass orders the submitted changes of
one repository, which change it brings up to date, which change it
merges, and what it writes on the rows so that a person can see the
line without a log. Before this section the line was described only
in `factory10/src/factory10/bench.clj`,
`factory10/src/factory10/resources/repo_policy.clj` and the tests
(`merge_line_test`, `deploy_line_test`, `ticket_hold_test`,
`ticket_release_test`). The merge train (ticket ddbfc405, slice d)
grows from this section.

### 15.1 The problem on record

*Every behind change was brought forward at once.* Main's protection
wants a branch up to date before it merges (ticket a95c3d63). When the
pass brought every behind change up to date in one pass, each update
started one CI run, and the first merge made all the other changes
stale again (ticket d82d649a).

*The line lived only in memory.* The pass rebuilds the line each time.
Without a record on the rows, only a log line said which pull request
was at the front, or why a green change did not merge (ticket
b85aded5).

*Merges outran deploys.* A repository that deploys each merge could
get a second merge before the first one was deployed (ticket
47217098).

*Some work must land in order.* A ticket can need other tickets done
before its change merges (ticket d069bc3b).

### 15.2 Which repositories have a line

**R-15.1** The house merges a repository's changes only when its
active `repo_policy` says all three of these (`house-pass-merges?`):

- `auto_merge` is not `false`;
- `merge_by` is `house` (an absent `merge_by` means GitHub merges);
- `required_checks` names at least one check. The guard
  `the-house-merges-only-what-a-check-tested` refuses a policy that
  says `merge_by: house` with no check.

Every other policy leaves the merge to somebody else, and a green
change there waits on its person (the person's merge, ticket
4d59b22d). Such a repository has no line.

### 15.3 Who stands in the line, and in which order

**R-15.2** A change is in its repository's line (`merge-lines`) when
it is `submitted`, has a pull request `number` and a `head_sha`, its
repository passes R-15.1, the rig did not park its current head
(R-15.5), and its ticket is not held by `merge_after` (R-15.7).

**R-15.3** The line is sorted by `line-key`, in this order:

1. the priority of the ticket the change was born from (`born_from`
   `ticket:<id>`). A lower number is first. A change with no ticket,
   or a ticket with no priority, is last;
2. the change's `created_at`. The older change is first;
3. the change's id, so the order is total.

The pass rebuilds the line from the rows each time. A restart loses
only the memory of which heads were already updated or parked.

### 15.4 One pass over a line

**R-15.4** Each pass (`merge-green!`, then `work-lines!`) must do
these steps for each repository:

1. **Offer every change one merge.** A merge call costs no CI, so each
   change in the line gets ONE `merge` call with the engine's own
   hand, whatever its place. The call carries the pull request, the
   head it may merge, the policy's `required_checks` and its
   `merge_method` (default `merge`) (`merge-args`). A change that is
   green and up to date merges at once.
2. **Stop after one merge when the policy names a `deploy_check`.**
   The next change then waits on the deploy (R-15.6).
3. **Choose the front after the answers.** The front is the first
   change of the line that still stands in it (`front-of`,
   `out-of-line`). A change steps out of the line for one of these
   reasons:
   - `conflicted`: its `mergeable` is `conflicted`. The failing path
     has it (ticket 5f12e772);
   - `draft`: a draft is not brought forward;
   - `red`: the rig said `red`. The seat's feedback already carries
     the red checks;
   - `parked`: the rig refused this head for good (R-15.5);
   - `merged`: the rig merged it this pass.
4. **Bring only the front up to date.** When the rig's answer for the
   front says it is behind (`behind?`: state `behind`, or a
   `merge_refused` whose reason says out of date or a status is
   expected), the pass asks the rig's `update_branch` for that head.
   The pass must ask one time per head (`seen` keeps `[:updated id]`),
   so a busy main cannot make the pass loop. A behind change that is
   not the front must stay as it is until it is the front.

The front leaves the line when it merges, when it goes red (in both
cases it is no longer `submitted`), or when its head is parked.

**R-15.5** The pass must answer the rig's merge answers so:

| Answer | What the pass does |
|---|---|
| no answer, or an exception | log it; the next pass asks again |
| a missing power | log it; the next pass asks again |
| behind | nothing now; step 4 updates it if it is the front |
| `draft`, `no_required_checks`, `not_mergeable` (`parked-refusals`) | park the head: remember it in `seen` with its reason; that head is not offered again |
| any other refusal (`head_moved` too) | log it; the next pass asks again |
| `merged` | nothing; the mirror moves the row |
| `waiting` | nothing; the next pass asks again |
| `red` | nothing; the seat's feedback carries it |

A new head is a new offer: parking holds only the head that was
refused.

### 15.5 One deploy at a time

**R-15.6** A policy can name a `deploy_check`: the check on the base
whose success means that a commit is deployed. When it names none, a
merge counts as deployed. When a policy names a `deploy_check`:

- The merge pass must write each house merge on the policy's
  `deploy_waits_on`, as `"<change> <ticket or -> <number or ->"`, and
  set `deploy_waiting_since` when it is empty (`note-merges!`).
- While `deploy_waits_on` is not empty, the pass must offer the
  repository nothing (`deploy-held`). It writes on `deploy_note` the
  sentence "The line waits on the deploy of #N, since T."
- The forge pass reads the base (`note-deploy!`). When the
  `deploy_check` is `success` on the base head, it records
  `deployed_head`, `deploy_state` `green`, `deployed_at` (when the
  head moved), and takes off every wait whose pull request that head
  holds. When no wait is left, it clears `deploy_waiting_since` and
  `deploy_note`.
- When the check finishes `failure`, `timed_out`, `cancelled`,
  `action_required` or `startup_failure`, the forge pass writes
  `deploy_state` `red` and a `deploy_note`. A red deploy holds the
  line until the check is green again.
- A check that is still running writes nothing.
- A deploy that does not report holds the line for
  `deploy_wait_seconds` at most (default 1800). After that, and only
  when the deploy is not red, the pass clears the waits and writes on
  `deploy_note` that the line went on.

### 15.6 A merge that waits on other tickets

**R-15.7** A ticket's `merge_after` names the tickets that must be
done before its change merges. The pass must HOLD such a change
(`merge-holds`): no merge call, no update, and no place in the line.
The change behind it becomes the front.

- `done` releases a hold, and so does `dropped`, as a dropped blocker
  releases what it blocks: the work it waited on will never land, and
  the ticket declares that outcome in its `:waits`.
- A `done` ticket whose merge is still in a policy's `deploy_waits_on`
  does not release a hold yet. Its state reads
  "done, not deployed in <repo>".
- A dependency that is gone reads `missing`.
- The hold is written on the change (`line_why` `held`, with
  `line_reason` from `held-reason`) and on its ticket (`merge_waits`).
  When nothing holds the ticket, the next pass clears `merge_waits`.

### 15.7 The line, written on the rows

**R-15.8** Each pass must write the line on the rows (`line-marks`,
`mark-lines!`). It is a MAINTENANCE write (`store/update-data!`): the
document moves, the version does not, and no transition is logged,
because a place in a line is not a thing that happened to the row. A
value that did not move is not written, so a quiet line writes
nothing.

On the active `repo_policy` of each repository with a line:

| Field | Value |
|---|---|
| `line_front` | the id of the front change |
| `line_front_pr` | the front's pull request number |
| `line_front_waiting` | `update` (it was brought up to date and CI runs; also a head the rig calls `waiting` that the mirror read green and behind its base, `head-answer`), `checks` (its checks run; the rig's `waiting` with `waits_on: checks`, or with no `waits_on`), `github` (the rig's `waiting` with `waits_on: github`: its checks are green and GitHub has not judged it mergeable yet), `merge` (it was offered and GitHub has not merged it yet), or `train` (it rides a standing train, R-15.11); see `front-waits-on` |
| `line_waiting` | how many other changes stand in the line |
| `line_at` | when the pass last wrote the line; it rides a write and never causes one |

When no change stands in the line, all five fields are cleared.

On each change:

| Field | Value |
|---|---|
| `line_place` | its place: 1 for the front, then in order; empty out of the line |
| `line_why` | one of `front`, `behind`, `red`, `conflicted`, `draft`, `parked`, `held` (`line-whys`) |
| `line_reason` | for `parked`, the rig's refusal; for `held`, what it waits on; at most 500 characters |

A change the rig merged this pass has its marks cleared. A change that
left `submitted` but still carries a `line_why` has its marks cleared
on the next pass. When the write fails, the pass logs it and the next
pass writes the line again.

### 15.8 Merge strategies

The merge train is the epic 3deb06ed, in four slices: 394d0602 (the
strategy fields, merged), 47519515 (the house builds a train and runs
its checks, merged), 6033c287 (a green train lands, a red train
bisects, PLANNED), and ddbfc405 (this section). Where this section
says "planned", slice 3 is not merged yet and the code does not do
it.

**R-15.9** The active `repo_policy` must choose how its repository
merges (`merge-strategy-of`, `train-size-of`).

| Field | Value |
|---|---|
| `merge_strategy` | `line` or `train`. Empty reads as `line`. |
| `train_size` | 2 to 10. Empty reads as 4. The pass reads it only when the strategy is `train`. |
| `line_train` | the train that stands now: `branch`, `changes`, `prs`, `heads` (the head each change had when the train was built), `head`, `base_head`, `started_at`, `run_id`. Empty when no train stands. The pass writes it; a person does not. |
| `lane_trains` | the trains that stand now in lanes other than `engine` (ticket 55d584f2), each shaped as `line_train` with its `lane`; `line_train` is the engine lane's. A train never mixes lanes, the trains of different lanes ride and land at once, and a change's `line_place` counts within its lane. Empty when none stands. The pass writes it; a person does not. |

- `line` is the default and the line of R-15.4 to R-15.8: one change at
  a time. The pass brings the front up to date, its checks run again,
  and it merges.
- `train` tests the front and the green changes behind it together,
  in one check run.
- A restate of `merge_strategy` does not stop a standing train. The
  train finishes first, and then the pass uses the new strategy. So a
  restate from `train` to `line` waits for the train.

**R-15.10** With `train`, when no train stands, the pass must choose
the riders (`train-riders`): the front, and up to `train_size` - 1
changes behind it, in line order. Each rider must:

- stand in the line: not `red`, `conflicted`, `draft`, `parked` or
  `held` (`out-of-line`), so its ticket's `merge_after` is met
  (R-15.7);
- be green on its own head and only behind its base.

When the front is not green on its own head, there are no riders.
When the riders are only the front, the pass works the line as `line`
does.

**R-15.11** With two or more riders, the pass must build one train
(`build-train!`) and run its checks one time.

1. `train_build` on the branch `train/<repo>/<front's number>`
   (`train-branch`), with the riders' pull request numbers in line
   order. The rig resets the branch at the base's head, merges each
   pull request's head with a merge commit, and pushes.
2. A pull request that does not merge cleanly is skipped. Its change
   stays in the line and the pass does not touch it. When no pull
   request merges, the pass deletes the branch (`train_delete`) and
   the line goes one at a time for that pass.
3. `train_checks` dispatches the check workflow on the branch, with no
   narrowing but its `lane`: a train of a lane other than `engine`
   names it (ticket 929ada09), and the workflow runs the jobs the
   policy's `checks` gives that lane. The pass writes `line_train` with the changes that rode
   and the `run_id`. When no run showed yet, `run_id` is empty and
   `train_status` reads the run by branch and head.
4. While a train stands, the front's `line_front_waiting` is `train`.
   Each pass reads the run once (`advance-train!`); `pending` waits.

A refused `train_build` or a build with no answer is not an error:
the line goes one at a time for that pass.

**R-15.12** A finished train goes to one function
(`train-finished!`), with its verdict: `success`, `failure` or
`cancelled`. A refused `train_status` counts as `cancelled`.

Today (slice 2), that function deletes the train branch, clears
`line_train`, and the repository goes one at a time until the process
restarts. Nothing lands from a train yet.

PLANNED (slice 3, 6033c287):

- **Green.** `train_land` fast-forwards the base to the train's `head`
  when the base is still at `line_train.base_head`. Every change in the
  train then merges as a house merge does today: its ticket completes,
  and the deploy wait of R-15.6 uses the train's head as the merged
  commit. Then `train_delete`, and `line_train` is cleared.
- **Base moved.** When something merged outside the house, `train_land`
  refuses `base_moved` and changes nothing. The pass deletes the train,
  and the next pass builds it again on the new base.
- **Red.** The pass bisects. It builds a train of the front half of the
  pull requests (at least one) and runs the checks again, and halves
  the failing half again, until one change fails alone. That change
  goes `red` as a red front does today, and its ticket returns to its
  seat. The others go back to the line, and the next train takes them.
  A train gets at most log2(N)+1 runs. A `cancelled` or timed-out run
  is retried one time; after that the line goes one at a time.

**R-15.13** A train must keep R-15.4 to R-15.8.

- One update per head: the pass does not bring a rider up to date. The
  train branch holds the merge onto the base, and the rider's own head
  does not move.
- One deploy at a time: a train lands as one push to the base, so it is
  one deploy for R-15.6.
- `merge_after` holds: a held change is not in the line, so it never
  rides (R-15.10).
- The line is written on the rows (R-15.8) as for `line`; only
  `line_front_waiting` says `train`.

**R-15.14** The rig serves the train's tools: `train_build`,
`train_checks`, `train_status`, `train_land` and `train_delete`
(repository `ckopsa/waymark-bench`, README section "The merge train").
Each names `repo` and a branch that starts with `train/`; another
branch is refused `not_train`. None force-pushes a base. The house
calls them as it calls `merge` and `update_branch`, and a missing
power leaves the train standing for the next pass. The fake rig in
`factory10/test/factory10/bench_test.clj` serves the same answers.

## 16. The key check door

A service outside the engine admits a caller by a seat's key and holds
no copy of it. It asks the engine on each connection, so `revoke_key`
and `offer_key` on the seat cut that service's callers too. Before this
door every route that read a seat key acted on a sitting (close, tally)
or opened one (`waymark_sit`).

**R-16.1** `POST /api/-/seats/verify` with the JSON body
`{"key": "<seat key>"}` answers 200 and exactly
`{"live": true|false, "seat": "<name>"|null}`. `live` is true when an
active seat's `sitter_key` is exactly that key; `seat` is that seat's
`name`. Nothing else of the seat row is answered, and the key is never
echoed.

**R-16.2** The door opens no sitting, mints no grant and writes no row,
except the renewal of R-16.8, which writes the sitting's feed token
outside the log.

**R-16.3** A key that matches nothing, a key the seat revoked and the
key of a parked seat answer the same body, `{"live": false, "seat":
null}`, off the same constant-time read of every active seat
(`seats/seat-by-key`). A one-time fire key is not a seat key and
answers the same.

**R-16.4** The caller proves itself as a service: the header
`Waymark-Subscription-Secret` carries the signing secret of an active
`subscription`. No header, a secret no subscription holds and a
subscription that is paused, failed or revoked answer 401 with one
sentence, before any seat is read. A subscription with no secret is not
a caller.

**R-16.5** Each subscription may ask about 120 keys in one clock
minute. Past that the door answers 429 with `Retry-After`, in seconds.
The count is kept by each engine process.

**R-16.6** A revoke is read on the next ask: the door reads the seat
rows each time and caches nothing.

**R-16.7** A seat may state `feed_url`, the https address of an outside
inbox. It is not the seat's `inbox`, which the engine holds itself, and
the sit's `inbox` answer is unchanged by it. When the seat has a
`feed_url`, `waymark_sit` answers a top-level `feed`:
`{"url", "token", "expires_at", "note"}`. A sit that reuses an open
sitting answers a fresh token, and the earlier ones answer until their
own ends, so a stream that is using one is not cut. The sitting keeps
hashes alone, so a sit cannot answer an earlier token again.

- `token` is 128 random bits. The sitting keeps its SHA-256 alone
  (`feed_token_hash`, and `feed_tokens_earlier` for the tokens before
  the newest), written outside the log, and the transcript door redacts
  each token from an uploaded line.
- `expires_at` is 35 minutes after the sit. The token also stops when
  its sitting's lease runs out (docs/spec-leases.md §3) or the sitting
  leaves `open`, by the close door, the sweep or an abandon, whichever
  is first.
- This door answers `{"live": true, "seat": "<name>"}` for a token that
  has not stopped, as it does for the seat's key, under the same limit
  (R-16.5). A stopped token answers `{"live": false, "seat": null}`,
  and the outside inbox turns that into its own 401.
- No other door reads the token: it sits in no seat, closes no sitting,
  pulls no inbox and is no bearer for the API or the connector.

The session sends `Authorization: Bearer <token>` to `feed_url` and to
no other address.

**R-16.8** A feed token renews itself through this door. When the door
judges a feed token that is live and has less than half its life left,
the answer also carries `next_token` and `next_expires_at`, 35 minutes
after the ask. The token that was asked about is not stopped: it
answers until its own end, so there is no gap. A sitting holds at most
12 live tokens; past that the door renews nothing and a sit drops the
oldest. A closed sitting ends every token it minted.

A service checks `Authorization: Bearer <seat key>` from its own caller
this way:

```bash
curl -s https://work.kopsa.info/api/-/seats/verify \
  -H "Waymark-Subscription-Secret: $SUBSCRIPTION_SECRET" \
  -H 'Content-Type: application/json' \
  -d "{\"key\": \"$SEAT_KEY\"}"
```

## 22. Amendment: a seat is a member, a grant, a subscription, a lease and a runner link

**Purpose.** This section gives the seat's next design. It builds on
three specs that merged before it: docs/spec-events.md (one predicate,
one consumer, the `door` receiver), docs/spec-leases.md (holding is a
`lease`, the sitting is a lease) and docs/spec-spend.md (spend is a
ledger, `report_usage`, the floor). It does not restate them. It
decides what is left: the fire credential, the wake ledger, what stays
special, which fields go, which session obligations become law, and the
build tickets in order.

Ticket: 4b7640ca, under the epic 215e28f4. Design: this pass,
2026-10-23. It merges as a document. Its build tickets (22.9) are
filed from it, under the same epic.

This section is written in ASD-STE100 Simplified Technical English.
"Must" gives a requirement. "Can" gives a permission. "Is" gives a
fact. Requirement ids are R-22.n. Line numbers drift; find each
function by name.

### 22.1 The survey (traces of 2026-10-23)

- Seat-specific code is about 15k lines: `seats.clj` 8.4k, `wakes.clj`
  2.3k, `schedules.clj` 2.9k, about 1.5k of `mcp.clj`, `routes/seats`
  1.3k, and the 682-line Stop hook.
- **Reused, and kept as they are:** the grant (a live pointer through
  `resolve-seat`), the member (`seat:<id>`), `held_call` and the
  transcript.
- **Duplicated:**
  - The fire credential is on three rows. `schedule` and `model` each
    hold `fire_url`, `fire_token` (encrypted at rest), a `runners` list
    and a `runner_order`; `runner_link` holds its own URL and token.
    `schedules/pool-of` and `link-of` choose between them in a fixed
    order (the schedule's list, the schedule's own link, the chair's
    list, the chair's link), and `fires-through` and `whole-link`
    repeat that order for display. The schedule and model link doors
    (`link`, `unlink`, `link_like`, `relink_model`, `set_runners`,
    `seed_runners*`) are near copies, and the mend after a model's
    `link` or `set_runners` walks every schedule back through
    `relink_model` because each schedule kept a copy.
  - The schedule row is the wake ledger, and four files write it
    without a transition. The leases spec (§4, its tickets 5a and 5b)
    turns those writes into `schedule` doors.
  - Two budget levels: `budget_usd_per_week` and
    `sitting_budget_tokens` (with `ignore_sitting_budget`), each summed
    by its own code.
- **Special cases:** the `"seat:"` prefix is read by hand in thirteen
  places (`declare.clj`, `grants.clj`, `held_calls.clj` five times,
  `in_flight.clj`, `mcp.clj`, `mcp_servers.clj`, `scenes.clj`,
  `verdict.clj`, `webhooks.clj`), and the router has seat walls of its
  own.
- **Fields no template sets** (each declared three times in
  `seats.clj`: the schema, the create input, the edit input):
  `substitute_drop`, `substitute_for`, `ignore_sitting_budget`,
  `serves`, `release_grace_seconds`, `claim_silence_seconds`,
  `health_window`, `health_alerts`, `health_breaker`, `feed_url`,
  `delegates`.
- **About 14 session obligations outside the law:** sit first, re-sit
  after a reconnect, the Monitor, the hooks, `WAYMARK_SEAT_URL`, the
  manual close fallback, the localfire close-run, the journal, and the
  close at the stop with the hook's numbers.

### 22.2 The five parts

After this design a seat row holds its name, its owner, its domain, its
walk (charter, queue, model or chair), its cadence, its budgets and its
keys. Everything else that a seat does is one of five rows the engine
already has:

| Part | Row | What it answers | Spec |
|---|---|---|---|
| who acts | `member` `seat:<id>` | the actor on every log line | this spec, §13.3 |
| what it may do | `grant` (a live pointer, `resolve-seat`) | every refusal | this spec, §5 |
| what wakes it | `subscription` with a `door` or `pull` receiver | wake, inbox, cues | spec-events E-3.3, E-5.4, E-5.5 |
| what it holds, and until when | `lease` (the sitting, and each walked row) | the audit's holder of each row | spec-leases §1, §3 |
| how a run is started | `runner_link` | the fire URL and token | R-22.2 below |

What it spent is not a sixth part: it is the seat's `spend` account
(spec-spend §2), which the seat declares.

### 22.3 Wake is a subscription

**R-22.1** A seat's wakes, its `inbox.only` and its cues are
`subscription` rows, as spec-events E-5.4 and E-5.5 make them. This
spec adds nothing to that migration. The seat's `wake_on` field is retired (ticket 5e9203e2, spec-events E-3.9). The seat keeps the damper
(R-12.22's three parts, spec-events §7) and its cadence. The schedule's
cadence fire is not a transition, so it is not a subscription: it stays
on the schedule (R-22.3).

### 22.4 The fire credential is a runner link only

**R-22.2** `runner_link` is the one row that holds a fire URL and a
fire token. The `schedule` and the `model` hold none.

- A link names the pools it is in: a new field `pools`, a list of
  `{kind, id, rank}` where `kind` is `schedule` or `model`. It is
  written by the link's own edit door, and by no door of the schedule
  or the model. `rank` keeps the order a `runners` list gave.
- `runner_order` stays on the `schedule` and the `model` as a plain
  field of their edit doors. It is a property of a pool, not a
  credential. Its default stays `least_used`.
- `schedules/pool-of` becomes: the active links whose `pools` names
  this schedule, by rank; else the active links whose `pools` names the
  seat's chair model, by rank; else none. There is no "own link" leg:
  a schedule that a person linked by hand is a schedule with one link
  in its pool.
- A fire reads the links at fire time. There is no copy, so a new or
  changed link takes effect on the next fire, and the `relink_model`
  mend has nothing to mend.
- These go from `schedule` and `model`: the fields `fire_url`,
  `fire_token` and `runners`; the doors `link`, `unlink`, `link_like`,
  `relink_model`, `set_runners` and `seed_runners`,
  `seed_runners_paused`, `seed_runners_pending`, `seed_runners_broken`;
  the helpers `whole-link`, `chair-link-read`, `own-link-of` and the
  mend in `schedules.clj` that answers a model's `link` and
  `set_runners`.
- The schedule's `broken` state stays. A fire that finds an empty pool
  enters it, as today. A link's create, its `activate` and a change of
  its `pools` run the `rearm` door (spec-leases 5b) on each schedule
  that the change gives a live link, so a fixed link leaves `broken`
  at once and not at the next cadence.

**Migration.** One engine task, idempotent. For each `schedule` and
`model` with both `fire_url` and `fire_token`: when an active link has
the same URL and token, add the row to that link's `pools`; else
create one link with that URL and token (provider `routine`, owner the
row's owner) whose `pools` names the row. For each `runners` list, add
the row to each named link's `pools` with its list position as `rank`.
The task records each move on the row's history. A check must then show
that `pool-of` answers the same link ids, in the same order, for every
schedule, before and after. Only then do the old fields become read
only; a later ticket removes them.

**R-22.3** The wake ledger stays on the schedule. It does not move to
the subscription. The reasons:

1. The damper is judged per seat, not per entry: `wakes/damped?`,
   `wakes/slots` and `wakes/free-slot?` count one seat's live sittings
   and one seat's pending wake. A ledger on each subscription would
   split one pending wake across N rows and need a seat-wide lock to
   join them.
2. The cadence fire is not a subscription (R-22.1), and it writes the
   same ledger.
3. spec-leases 5a already makes every ledger write a `schedule` door,
   so the ledger is in the audit once that ticket lands. Nothing else
   is needed for "silent writes the audit cannot see".

The subscription keeps only its cursor and its pending mark
(spec-events E-3.5). A match on it sets the schedule's due time through
the schedule's door, so one row says when the seat fires next.

### 22.5 The sitting is a lease, the bill is the ledger

**R-22.4** The sitting is the lease of spec-leases §3, and a walked row
is held by a lease of spec-leases §1. The bill is the postings of
spec-spend §1. This spec adds two seat-level facts:

- `walked_rows` is derived from the sitting's live leases (spec-leases
  ticket 2). No seat code may write it.
- The two budget levels read one source. `budget_usd_per_week` is the
  wall over the seat's `spend` postings (spec-spend §5).
  `sitting_budget_tokens` stays as the stop for one runaway run, and it
  reads the sum of the sitting's `usage_by_session` (spec-spend §6),
  not counters of its own. `ignore_sitting_budget` goes (R-22.6): a
  seat that wants no stop sets no `sitting_budget_tokens`.

### 22.6 What stays special, and why

**R-22.5** Four things stay outside the five parts. Each has a reason
that a general row does not answer:

- **The one-use fire key.** It is a runner credential: it crosses the
  network to a harness that holds no grant yet. It is the window before
  the lease (spec-leases §3, *Credentials follow the lease*), it is
  kept as a hash, and the sit spends it. A grant cannot do this,
  because a grant needs a principal and the run has none until it
  sits.
- **The standing keys, now hashed.** Two keys stand: the seat's
  `sitter_key` and its chair model's `sitter_key` (`standing-key?`).
  Each must be kept as its SHA-256 alone (`sitter_key_hash`), as the
  fire key and the feed token are. The person mints the key and hands
  it to `offer_key` that one time; no door and no read answers it
  again. `seats/seat-by-key` and `standing-key?` compare hashes in
  constant time, so R-16.3 holds. A raw key a transcript carries is
  still found by its hash: `transcripts/secrets-of` names both hashes
  among its `:hashes`. The migration hashes every existing key of a
  seat or a model in place; the keys in the Routines keep working.
- **Harness usage reporting.** The harness, not the engine, counts the
  model's tokens, so `report_usage` takes counts from outside
  (spec-spend §3, §7). The floor (spec-spend §4) is the engine's
  answer when that report never comes.
- **Cross-row claim locks.** A sit that claims several walk rows must
  take them all or none, in id order (`claim-rows-atomically!`, the
  lock order of spec-leases §1). That is many `acquire` doors inside
  one transaction (`inv/invoke-in!`), not one transition, so the claim
  stays a seat function that calls the lease doors.

The `"seat:"` prefix is not special. One function, `members/seat-id`,
must answer the seat id of a principal, or nil, and the thirteen sites
of 22.1 must call it. The router's seat walls are judged one by one: a
wall that expresses a kind or a door the seat may not reach becomes a
scope entry of the seat's grant; a wall that does not is kept, and its
build ticket names why beside it.

### 22.7 Which unused fields go

**R-22.6** Before any field goes, its build ticket must count the
production seat rows that set it to a value other than its default. A
field that an active seat sets is not dropped in that ticket: it is
kept, and a follow-up ticket names the seat and the use.

| Field | Decision | Reason |
|---|---|---|
| `claim_silence_seconds` | goes | spec-leases §3: read by nothing once `take-over-silent!` goes. It goes one release after spec-leases 3b. |
| `release_grace_seconds` | stays | the grace of a lease's `release` (spec-leases §3, *One ending*). |
| `feed_url` | stays | R-16.7; its token follows the lease (spec-leases §3). |
| `delegates` | stays | §21, delegated authorship. |
| `ignore_sitting_budget` | goes | R-22.4. |
| `substitute_drop`, `substitute_for` | go | §8's substitute is not built on any template; a substitute is a second seat with its own grant. |
| `serves` | goes | no reader decides on it; the name would also be confused with a link's `pools`. |
| `health_window`, `health_alerts`, `health_breaker` | go | the defaults in `health-thresholds` become the only values. |

Each field leaves all three declarations in `seats.clj` (schema, create
input, edit input) in the same change.

### 22.8 Session obligations: law, gone, or the seat's CLAUDE.md

**R-22.7** Each obligation below is either law (a door refuses or does
it), gone (nothing needs it), or kept in the seat's CLAUDE.md. Only the
kept ones may stay in `seat/CLAUDE.md` and the Routine prompts.

| Obligation | Becomes | Why |
|---|---|---|
| sit first | law, and one line kept | every Waymark tool but `waymark_sit` refuses a connector with no sitting, with the remedy `waymark_sit`. The line stays because the key is in the fire text, which only the session reads. |
| re-sit after a reconnect | law, and one line kept | the resit reuses the live lease (spec-leases §3). The engine cannot wake a harness that dropped its connector, so the session must still call. |
| close at the stop with the hook's numbers | kept, smaller | the Stop hook stays (spec-spend §7). A close that never comes loses nothing: the lease expires and the floor bills. |
| the manual close fallback | gone | `expire` and the floor (spec-leases 3b, spec-spend 6). |
| the localfire close-run | gone | the same. |
| hooks that retry, tally through a wait, carry a session id | gone | spec-spend §7, ticket 7. |
| `WAYMARK_SEAT_URL` | gone | `waymark_sit` answers every URL the session needs (the transcript, the feed, the bench). |
| the journal | gone | the transcript is uploaded by the hook and is the record. |
| the Monitor (the inbox feed) | kept, interactive seats only | a `pull` subscription (spec-events E-5.5) holds the cues, but only the session can watch a stream. A fired seat does not watch. |
| "do not call discover, schema, query or powers" | kept | it is a cost rule for the model, not a permission. The grant still admits those reads. |

### 22.9 Build tickets, in order

Each is under 800 changed lines, tests included; the estimate is after
each title. None changes a test to make it pass. Each leaves `main`
green and the engine as before until the ticket that switches it.

**Order with the other specs.** S1 waits on spec-leases 5b (the
`runner_link` writes as doors). S5 waits on spec-leases 3b. S6 waits on
spec-spend 3 and 5. S8 waits on spec-events 9, spec-leases 3b and
spec-spend 7. Every other ticket waits only on the ones before it here.

1. **S1. Links name their pools** (about 550). `pools` on
   `runner_link` and its edit door; `pool-of`, `pool-order-of` and
   `fires-through` read it; the `rearm` on a link change; the
   migration and its agreement check of 22.4; `fire_url`, `fire_token`
   and `runners` on `schedule` and `model` read only. Tests: the
   existing pool and fire tests pass unchanged against migrated rows; a
   new link fires on the next fire with no relink; a link's `activate`
   takes a schedule out of `broken`. (R-22.2)
2. **S2. The copies go** (about 700, mostly deletion). The fields and
   doors of R-22.2 leave `schedule` and `model`, with `whole-link`,
   `chair-link-read`, `own-link-of` and the relink mend; the
   `remedy_unheld relink_model` lines of the factory seed point to the
   link's edit door. Tests: the tests that call the removed doors move
   to the link's door in the same change, and say so in the commit;
   no other test changes. (R-22.2)
3. **S3. One seat reader** (about 250). `members/seat-id` and its
   eight callers. Tests: one table of principals (`seat:<id>`, a
   person, `subscription:<id>`, nil) against the function. (R-22.5)
4. **S4. The standing key is hashed** (about 400). `sitter_key_hash`,
   `offer_key` answering the key once, `seat-by-key` over hashes, the
   in-place migration. Tests: a key verifies after the migration; no
   read answers it again; R-16.3's three refusals answer the same
   body. (R-22.5)
5. **S5. Unused fields go** (about 450). The production count, then the
   drops of R-22.6 in all three declarations. Tests: a seat create
   with a dropped field is refused with the field named; a seat row
   that still carries one reads without it. (R-22.6)
6. **S6. One budget source** (about 250). `sitting_budget_tokens` reads
   `usage_by_session`; `ignore_sitting_budget`'s reader goes. Tests: a
   sitting stops at its token budget from reported usage alone.
   (R-22.4)
7. **S7. Sit first is law** (about 300). The connector's refusal before
   a sit, with its remedy; the sit answers the URLs that
   `WAYMARK_SEAT_URL` gave. Tests: a tool call before a sit is refused
   with the remedy; a sit answers the transcript and feed URLs.
   (R-22.7)
8. **S8. The seat's CLAUDE.md shrinks** (about 150, documents). The
   `seat/` copy first, then the Routine prompts under
   `docs/routines/`: only the obligations R-22.7 keeps. No tests.
   (R-22.7)
9. **S9. The router walls** (about 300). Each seat wall of 22.6 either
   becomes a grant scope entry or is kept with its reason beside it.
   Tests: the existing route tests pass unchanged. (R-22.5)

S2 needs S1. S5 needs spec-leases 3b for `claim_silence_seconds` only;
the other drops can go first. S3, S4, S6, S7 and S9 can run in any
order beside S1 and S2. S8 is last.
