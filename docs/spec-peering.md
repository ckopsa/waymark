# Spec — peering: one discovery shows two engines' kinds and powers

**Thesis.** A person with two engines — a hosted one and one on the
laptop — should not have two front doors. Peering lets one engine,
*near*, serve the kinds and powers of another, *far*, through the same
tools and routes as its own: `waymark_discover` lists `laptop~ticket`
beside `ticket`, and `waymark_invoke` on it moves far's row. Near copies
nothing and judges nothing but sight. Far owns every row, every guard,
every grant on its side and every approval; near forwards a request and
hands back far's answer as far gave it. Far dials out, so a laptop
behind a home router can peer with a hosted engine that cannot reach it.

Peering epic 8785ee87, piece 1. This document is a design; it builds
nothing. The build pieces are filed from § 15; § 16 walks one example
on the wire.

**Words.** *Near* is the engine a caller talks to. *Far* is the engine
that owns the remote row. A *peer* is near's row for far. *The peering*
is the pair: near's `peer` row and far's `integration` row for near.
The *peer name* is the name near gives far (`laptop`); it is near's
word, not far's. A *far kind* is a kind far serves, as near lists it
(`laptop~ticket`). *The forward* is one engine request near queues for
far and far answers.

## Decisions for the owner

Each is Colton's. Each has the options, a recommendation and the reason.
The rest of the spec is written as if every recommendation is taken; a
different answer changes only the requirements the decision names.

**D-1. The separator in a far kind's name** (§ 3).
- (a) `/`, as proposed: `laptop/ticket`. It breaks every route that
  carries a kind in a path segment (`/api/schemas/{kind}`), needs
  escaping in every URL, and a saved view's `?where` reads it as a path.
- (b) `.`: `laptop.ticket`. A dotted scope `kind` already means a power
  (`grants/scope-names-real-kinds`), so `laptop.ticket` would be judged
  as a power token.
- (c) `:`: `laptop:ticket`. Ref strings already read `kind:id`
  (`born_from: "ticket:81bf…"`, `integration:<id>`), so
  `laptop:ticket:81bf…` reads as kind `laptop` with id `ticket:81bf…`.
- (d) `@`: `ticket@laptop`. Legal in paths and queries, but it reads as
  an address and puts the peer last, so sorted lists scatter a peer's
  kinds among near's.
- (e) `~`: `laptop~ticket`. **Recommended.** It is an RFC 3986
  unreserved character, so no path, query or header ever escapes it; no
  kind, domain, server or peer name may contain it (they are all
  `[a-z][a-z0-9_]*`); it means nothing in the scope grammar, the power
  token grammar or the `__` door prefix; and the peer name in front
  sorts a peer's kinds together.

**D-2. Near's row for far** (§ 1).
- (a) The `relay` row, with a second thing to publish. A relay carries
  door calls to `mcp_server` rows; its purpose's `not` already names
  what it is not, and a relay that is also a peer would answer two
  questions with one `retire`.
- (b) A new `peer` kind that shares the relay's key, signature check and
  call queue. **Recommended**: one row, one purpose, and the code the two
  share is a function, not a row.

**D-3. Far's row for near** (§ 1).
- (a) A new kind on far.
- (b) The `integration` kind, widened by three fields and one rule.
  **Recommended**: it already is a principal (`integration:<id>`) with
  its own grant, its moves in the log under its own name, a person's
  approval with the four-eyes wall, `pause`, `resume` and `retire`.
  What is missing is listed in § 1.2.

**D-4. A far kind while far is away** (§ 5).
- (a) Absent, as an ungranted kind is.
- (b) Listed, marked `away`, every call refused at once with
  `peer-away`. **Recommended**: absence means *you may not see it*, and
  an agent that finds a kind absent is told to file an ask. A kind the
  caller holds and cannot reach right now is a different fact, and the
  ask would be wrong. A peer that has never published is absent, since
  near knows nothing of it.

**D-5. Narrowing on a far kind in a near grant** (§ 8).
- (a) Forward the near entry's `filter`, `ids` and `fields` to far as an
  extra narrowing far applies.
- (b) The first version admits kind and actions only, and the scope door
  refuses an entry on a far kind that carries `ids`, `filter`, `fields`
  or `in_domain`. **Recommended**: near cannot filter rows it does not
  hold, and (a) asks far to enforce a policy near wrote, which is the
  second policy layer the epic rules out. Far's own grant for near is
  where narrowing lives; § 14 says what (a) would take.

**D-6. Far's hrefs** (§ 6).
- (a) Leave them as far wrote them. A HTTP client that follows `self`
  then lands on near's own `/api/tickets/…`: the wrong row on the wrong
  engine.
- (b) Rewrite every `/api/…` href in a forwarded document into near's
  mount for that peer, and every far kind name into its `~` name.
  **Recommended**: the affordance-following client (`waymark10.client`,
  rule 1) only follows hrefs, so an href that is not rewritten is a
  wrong door, not a cosmetic slip.

**D-7. Who on near may use a peer** (§ 10).
- (a) Anyone whose near grant names a far kind.
- (b) The peer's `owner`, and the principals that act for the owner
  (their seats, delegates and agents), unless the peer row says
  otherwise in `audience`. **Recommended**: far granted *its owner's*
  engine; on a company engine with many people, (a) lets any colleague
  whom an admin grants `laptop~ticket` act on Colton's laptop. This is
  the owner rule the relay epic deferred; peering does not ship to a
  shared engine without it.

**D-8. How near learns far's surface** (§ 4).
- (a) Fetched on demand, at each discover.
- (b) Published by far when it connects and whenever its hash moves, and
  mirrored on the peer row, as relay R-4.2 does for tools.
  **Recommended**: discover then costs no round trip, works while far is
  away (D-4), and the mirror is the one thing of far's near keeps.

**D-9. The web UI** (§ 12).
- (a) Remote kinds in near's UI in the first version.
- (b) MCP and the HTTP API only; the UI skips every `~` kind.
  **Recommended**: the UI's nav, queues and forms read the kind's
  declaration in-process in places, not only the wire; the API is
  where the forward is proved.

**D-10. Mutual peering** (§ 11).
- (a) One direction per pair of engines.
- (b) Both directions, each its own pair of rows, and no chains.
  **Recommended**: the hosted engine's seats reading the laptop and the
  laptop's agent reading the hosted tickets are both wanted, and § 11's
  rule makes a loop impossible.

**D-11. Far's power door over HTTP** (§ 7). The ticket says the traffic
is an engine request, not a JSON-RPC call. The code disagrees in one
place: the power door has no HTTP route today; it is reached only from
the MCP surface (`waymark_powers`, `waymark_power`). The code is right
that it is missing, so this spec decides:
- (a) Carry powers as MCP JSON-RPC over the forward.
- (b) Add two HTTP routes on every engine, `GET /api/-/powers` and
  `POST /api/-/powers/{tool}`, thin over the existing power door, and
  forward those. **Recommended**: one kind of traffic on the wire, and
  the HTTP client gains the power door it lacks.

## Epistemic status

Mostly assembly. What exists, and is reused as it stands:

- The signed request (spec-relay.md § 2): Ed25519, four signed lines,
  the 60-second window, `routes.relays/authenticate!`.
- The long poll and the first-answer-wins queue (spec-relay.md R-4.3 to
  R-4.6; `relay_calls.clj`). `offer!`, `take!`, `answer!` and `forget!`
  key on a row id and treat the call map as opaque, so a peer's id works
  as a relay's does.
- The router driven without a socket: `waymark10.client`'s `:handler`
  opt, and `mcp.surface`, whose every tool is a `request` handed to the
  router (`discover` is a GET of `/api/.well-known/waymark`).
- The integration as a principal with a person-approved grant
  (spec-integrations.md § 2; `integrations.clj`).
- The caller headers (spec-mcp-servers.md § 5), the held call (R-14),
  `Idempotency-Key` replay (`invoke.clj`: a present key replays
  byte-identical, a reused key with a different body is a 409), the
  `Waymark-Acknowledge` and `Waymark-Confirm` headers the router reads.

What is new: the `peer` kind; three fields on `integration`; far's
poller; near's mount `/api/-/via/{peer}/`; the rewrite of hrefs and kind
names; the merge into discovery and into `waymark_powers`; the `~` names
in the grant vocabulary; the `via` record on far's log; the HTTP power
routes of D-11; and the persisted attempt key of § 9.

**Why peering is not the mirror.** `workqueue10.sources.waymark` is the
one place an engine reads another today: it GETs a filtered collection,
mints rows of its own from the envelopes, and pushes moves back under
`If-Match`. That is a *copy*: the queue owns rows that stand for far's,
with its own states, its own conflicts and its own staleness. Peering
copies no row. Near holds far's discovery document and nothing else;
every read is far's answer at the moment it is asked, and every write is
far's judgment. A mirror is right when near must work while far is
away; peering is right when the row must have one owner.

One thing was not checked against code and is named where it matters:
how the MCP door hands `why` to the router (§ 9, R-9.4). Piece 4 reads
it and keeps it.

## 1. The rows (A)

### 1.1 Near: `peer`

- **R-1.1** Kind `peer`, navigation tier `system`, core's beside `relay`.
  Its purpose's `not` names `relay` (a relay carries door calls to
  servers; a peer serves a whole engine's kinds) and `mcp_server` (a
  remote engine is not a door server; that design was turned down).
- **R-1.2** `name`: required; lowercase letters, digits and single
  underscores, at most 40, as a relay's. Unique among peers that are not
  retired. It is refused when it equals a kind or a domain near serves,
  so `laptop~ticket` can never be read as anything but peer and kind.
- **R-1.3** `public_key`: required; far's Ed25519 public key, as base64
  of its 32 raw bytes, refused at `create` and `restate` when it does not
  decode (relay R-1.3).
- **R-1.4** `owner`: engine-written at birth, as a relay's (R-1.4).
- **R-1.5** `audience`: `owner` (default) or `engine` (D-7, § 10).
- **R-1.6** `seen_at` and the read-time `peer` (`connected`, `away`,
  `never`), with the relay's words and thresholds (R-1.5, R-1.6).
- **R-1.7** Engine-written from far's publication (§ 4): `surface` (the
  mirrored document, hidden from the row's grid, shown on its page),
  `surface_hash`, `surface_at`, `far_name` (far's own `name` from its
  well-known, for the reader; never used to route), and `refused`, the
  sentence of the last publication near refused, or empty.
- **R-1.8** `note`: optional prose, at most 500.
- **R-1.9** States `live` and `retired`. Doors: `create`; `restate`
  (name, public_key, audience, note; the patch form); `retire`, a confirm
  door whose consequence is *"No request signed by this peer's key is
  accepted, its kinds and powers leave every discovery on this engine,
  and every scope entry that names them confers nothing until it is
  restored."*; `restore`.
- **R-1.10** `create` and `restate` are a person's. An agent's is held
  for the person it acts for, as an integration's create is.

### 1.2 Far: `integration`, widened

The integration serves as near's principal on far. What it lacks:

- `scope_wanted` is engine-written from the law (the `:on-event` and
  `:effect` entries that name it). A peering's scope is no law's; a
  person chooses it.
- It has no way to dial out: no URL and no key.
- Its `secret` is an HMAC secret for inbound events; a peering needs a
  private key.

- **R-1.11** `integration` gains `peer_url` (near's base URL, `https`
  only, except `http://localhost` and `http://127.0.0.1` for tests and
  for two engines on one machine) and `peer_id` (the id of far's `peer`
  row on near). Both set: the row is a *peering integration*.
- **R-1.12** On a peering integration, `scope_wanted` is the person's,
  written at `create` and `restate`, and the law does not write it. Every
  rule that reads it stands: `approve` mints the grant with exactly that
  scope; a restate that widens it moves the row to `proposed` again; a
  narrowing applies at once.
- **R-1.13** `secret` names a `secret` row whose value is far's Ed25519
  private key (the 32-byte seed, base64). The `create` of a peering
  integration with no `secret` generates the pair: it writes a new
  secret row with the private key and the read-only `public_key` field
  of the integration with the public one. The value never leaves the
  secret row, as every secret's does not. `rotate` generates a new pair;
  the old key is not accepted by near after the person restates near's
  `peer` row, so a rotate is a two-engine step and its sentence says so.
- **R-1.14** `on_behalf_of` stays empty on a peering integration: it acts
  as itself, and the near caller it served is recorded beside it (§ 9),
  not impersonated.
- **R-1.15** `name`, `system`, `pause`, `resume`, `retire` and the
  four-eyes `approve` mean what they mean on any integration. On a
  one-person engine the wall is met as it is today: the person's agent
  proposes (held for the person's tap), and the person approves.

### 1.3 Setting one up, end to end

- **R-1.16** The order, which a guided walk follows:
  1. On far, the person's agent proposes a peering integration with
     `peer_url` and the scope far will grant near; the person taps it.
     Far generates the key pair and shows `public_key`.
  2. On near, the person creates `peer {name: "laptop", public_key}` and
     reads its id.
  3. On far, the person restates the integration with `peer_id`, and
     approves it (four eyes: the agent proposed, the person decides).
  4. Far's poller starts (§ 2): `hello`, then the publication, then the
     long poll. Near's `peer` reads `connected` and its kinds appear.
  5. On near, a person grants a principal the far kinds and powers it
     needs (§ 8), or an agent asks for them.

## 2. The wire (B)

Far dials out; near never opens a connection to far. Every route below
is on near, under `/api/-/peers/{id}/`, behind the signed-request check
of spec-relay.md § 2 with the `peer` row's `public_key`, and stamps
`seen_at`.

- **R-2.1** `authenticate!` is generalized, not copied: the signature
  check takes the row (`{:state :data {:public_key}}`) and the request,
  and `routes.relays` and `routes.peers` each look their row up and call
  it. The sentences of relay R-2.5 stand, with *peer* for *relay*.
- **R-2.2** `GET /api/-/peers/{id}/hello` answers `{"peer": <name>,
  "seen_at": <instant>, "protocol": 1}`.
- **R-2.3** `PUT /api/-/peers/{id}/surface` publishes far's surface
  (§ 4).
- **R-2.4** `GET /api/-/peers/{id}/calls?wait=<seconds>` is the long
  poll, at most 30 seconds, as relay R-4.3. Each call is one engine
  request:

  ```json
  {"id": "<call id>",
   "method": "POST",
   "path": "/api/tickets/7d1e…/-/complete",
   "query": "dry_run=1",
   "headers": {"content-type": "application/json",
               "if-match": "\"v12\"",
               "idempotency-key": "peer/kopsa/…",
               "waymark-acknowledge": "stale_estimate",
               "waymark-confirm": "<the consequence sentence>"},
   "body": "{\"close_reason\": \"…\"}",
   "caller": {"principal": "type=seat; id=02ee…",
              "seat": "name=code-seat; id=02ee…",
              "acts_for": "coljamkop",
              "sitting": "4bef…",
              "why": "…"}}
  ```

  `path` is far's own path, with near's mount stripped (§ 6). `body` is
  the request body as a UTF-8 string, or null. `headers` carries only
  the names in R-2.6.
- **R-2.5** `POST /api/-/peers/{id}/calls/{call}` with `{"status",
  "headers", "body"}` hands far's answer to the caller that waits, and
  answers `{"id", "landed"}`. The first answer wins; a second, or one for
  a call nobody waits on, lands nothing (relay R-4.4).
- **R-2.6** Headers cross by an allow list, both ways. Near to far:
  `content-type`, `accept`, `if-match`, `if-none-match`,
  `idempotency-key`, `waymark-acknowledge`, `waymark-confirm`, `prefer`.
  Far to near: `content-type`, `etag`, `location`, `link`,
  `retry-after`, `waymark-*`. Never `authorization`, `cookie`,
  `set-cookie`, `x-waymark-grant` or `x-waymark-as`: near's credentials
  and far's sessions do not cross.
- **R-2.7** Far runs each call through its own router, in memory, as
  `integration:<id>` wearing the integration's grant — the shape
  `waymark10.client`'s `:handler` and `mcp.surface`'s `request` already
  have — and posts the answer. It runs at most 8 calls at once; the rest
  wait in its own memory.
- **R-2.8** The queue is `relay_calls.clj` as it stands, keyed by the
  peer's id: no change to it. `published-tools` is the relay's alone;
  the peer's surface lives on its row (R-1.7). A sibling namespace,
  `peer_calls.clj`, holds what is a peer's own: the forward, the bound,
  the rewrite and the problems of § 9.
- **R-2.9** Bounds:
  - Near waits at most **30 seconds** for an answer, then `forget!`s the
    call and answers `peer-timeout` (§ 9).
  - A request body over **1 MiB** is refused by near with 413 before it
    is queued.
  - An answer body over **4 MiB** is not posted: far posts a 502 problem,
    `peer-answer-too-large`, with the size, instead.
  - At most **256** calls wait per peer; the next is refused at once with
    503 `peer-busy` and `Retry-After: 5`.
- **R-2.10** While far is away (not seen within a minute) or has never
  connected, a forward is refused at once with 503 `peer-away`, naming
  the peer and `seen_at`, and is not queued (relay R-4.6).
- **R-2.11** Far's poller: one loop per live peering integration. It
  calls `hello` at start, publishes, then polls; on a 401 it records the
  sentence on the integration (`last_error`) and backs off 5, 10, 30, 60
  seconds; on a network failure the same. A paused or retired
  integration stops its loop.

## 3. Names (C)

D-1 chooses `~`, peer name in front. Every place a kind name travels was
checked:

| Where | Today | A far kind |
|---|---|---|
| Kind name | `[a-z][a-z0-9_]*` (`declaration.clj`) | `laptop~ticket` |
| Collection href | `/api/{plural}` | `/api/-/via/laptop/tickets` (§ 6) |
| Schema href | `/api/schemas/{kind}` | `/api/-/via/laptop/schemas/ticket` |
| Scope entry `kind` | a kind, `*`, or a dotted power | `laptop~ticket` |
| Scope entry `actions` | far's action names, unchanged | `["complete"]` |
| `x-ref` / ref string | `ticket:<id>` | `laptop~ticket:<id>` |
| Filter keys | field names | far's field names, unchanged |
| Saved views | `?view=` tokens | far's tokens, under far's kind (none on near: § 14) |
| Power token | `email.read` | `laptop~email.read` |
| Power tool | `emila__read` (split at the first `__`) | `laptop~emila__read` |
| Domain | `[a-z][a-z0-9_]*` | `laptop~household` |

- **R-3.1** A far kind's name is `<peer>~<far kind>`. A far power token
  is `<peer>~<far token>`; a far power tool is `<peer>~<far tool>`; a
  far domain is `<peer>~<far domain>`; a far decision kind is listed by
  its far kind name.
- **R-3.2** A remote row keeps far's id. Near addresses it by the pair
  (far kind name, id), and a ref string reads `laptop~ticket:<uuid>`.
  The split is always at the first `~`, then (for a ref) at the first
  `:`; no part can contain the other's separator.
- **R-3.3** The power door splits a tool name at `~` **before**
  `resolve-tool` runs. Without that, `laptop~emila__read` would split at
  `__`, find no row named `laptop~emila`, and fall through to the `gate`
  passthrough row. A `~` name never reaches `resolve-tool`.
- **R-3.4** A peer name cannot collide with a near kind or domain
  (R-1.2). It cannot collide with an `mcp_server` name in a tool, since
  the `~` decides first (R-3.3). Two peers cannot share a name (R-1.2).

## 4. Discovery (D)

- **R-4.1** Far publishes with `PUT /api/-/peers/{id}/surface`:

  ```json
  {"protocol": 1,
   "waymark": "10",
   "discovery": { … far's /api/.well-known/waymark, as integration:<id> reads it,
                  with doors.ask as far's waymark_discover adds it … },
   "powers": { … far's GET /api/-/powers, as integration:<id> reads it … },
   "hash": "<sha256, advisory>"}
  ```

  It publishes when its poller starts, and again when the hash of that
  pair moves; it checks the hash once a minute and after its own boot.
  Near hashes the document itself; far's hash is advisory (relay R-4.2).
  The answer is `{"peer": <name>, "outcome": "mirrored" | "unchanged"}`,
  or R-4.3's refusal.
- **R-4.2** The first projection is far's: what far serves its
  integration principal is what far's grant for near admits, by far's own
  router. Near does not see, and does not ask, what far would show a
  wider caller.
- **R-4.3** Near refuses a publication — and keeps the mirror it has —
  when `protocol` is not one near speaks, when `waymark` is not `"10"`,
  or when any kind, domain, power token or tool in it contains `~`
  (§ 11). The refusal is a 422 with one sentence, and the sentence is
  written to the peer row's `refused`.
- **R-4.4** The second projection is the near caller's grant, applied
  when near serves its well-known: a far kind is listed when the caller's
  grant names it (or the caller is unscoped and D-7 admits them), by the
  same rule a near kind is — including the bootstrap posture that keeps
  the vocabulary open (`:vocabulary-open?`), which lists every far kind
  name far admitted near, with no rows.
- **R-4.5** The merge, into near's well-known document:
  - `kinds`: each far kind's `~` name, sorted with the rest.
  - `resources`: far's entry for each, with `href` rewritten (§ 6),
    `domain` prefixed, `actions`, `views`, `filters`, `nav`, `purpose`
    and `scope_default` as far wrote them (kind names in `purpose` and
    `scope_default` prefixed), and one added key:
    `peer: {"name": "laptop", "state": "connected" | "away", "seen_at": …}`.
  - `domains` and `decisions`: far's, prefixed.
  - `doors.ask.powers` and `doors.ask.constraints` (and
    `glob_constraints`): far's, prefixed. `doors.ask.anchor` and
    `doors.ask.seat` stay near's alone: far's describe the integration.
  - Far's other `doors` (welcome, knock, events, in_flight …) are not
    merged: they are far's own doors for far's own callers.
  - `surfaces` and `expires_at`: not merged.
- **R-4.6** The `peer` key is how a reader tells a far kind from a near
  one; no other key changes shape, so a client that ignores it still
  works.
- **R-4.7** Away (D-4): a far kind stays listed with `peer.state`
  `away`, and every call to it is refused at once (R-2.10). A peer that
  has never published, or is retired, lists nothing. This squares with
  the absence rule: absence answers *may I see it*; `away` answers *can
  it be reached now*, and only a caller who may see it is told.
- **R-4.8** The merge is built in a new namespace (`peers.clj` or
  `peer_surface.clj`), and `router.clj`'s `well-known` calls it once:
  `router.clj` may not grow (`ci/ns-size-grandfather.edn`).

## 5. Reading and acting (E)

The forward is at the HTTP layer, so every MCP tool that drives near's
router (§ 13's table) reaches far without a tool of its own.

- **R-5.1** Near mounts `/api/-/via/{peer}/…`. A request there is
  judged by near for sight only — the caller's grant names the far kind
  the path addresses, and the action when it is a write (R-8.2), and
  D-7's owner rule — then forwarded with the mount stripped, and far's
  answer is returned with its status, the allowed headers and the body
  rewritten (§ 6).
- **R-5.2** The kind a path addresses is read from far's mirrored
  `resources` by its `href` (plural), so near needs no far declaration.
  A path that matches no mirrored href (`/api/-/…` system routes of far
  other than those named in this spec) is a 404 on near and is never
  forwarded.
- **R-5.3** `waymark_schema` on a far kind: forwarded (`GET
  /api/schemas/{kind}`); the doors half and `cracks` are far's, rewritten.
- **R-5.4** `waymark_query`, `waymark_resolve`, `waymark_get` (envelope,
  summary, export): forwarded. An export file's href is rewritten; the
  file is read through the mount.
- **R-5.5** `waymark_invoke`: forwarded, with everything that rides it:
  - `dry_run` crosses as the query far's router reads.
  - **confirm**: the router's create and action gates compare
    `Waymark-Confirm` with the consequence sentence (`router.clj`); the
    header crosses, so far's router compares far's sentence. Near's MCP
    confirm gate reads the sentence from far's envelope, as it reads a
    near row's.
  - **warnings**: far's warning 409 crosses whole; the retry's
    `Waymark-Acknowledge` crosses.
  - **fences**: `If-Match` crosses, and far's etags are far's.
  - **bulk** (`ids`, `items`, `where`): one forwarded request to far's
    bulk route; far's per-item report crosses. `where` is far's filter
    grammar over far's fields, judged by far.
  - **`at`**: forwarded; the `scheduled_action` row is far's, created by
    the integration principal, and is far's to run, skip or cancel. The
    caller reads it as `laptop~scheduled_action` when far granted that.
  - **`as`** (a clone's cast member): refused on a far kind; the header
    does not cross (R-2.6).
- **R-5.6** `waymark_pursue`: near walks it, and each step is an
  ordinary forwarded invoke. Far's remedies name far's kinds, rewritten
  to `~` names, so a remedy on another far kind is pursued through the
  same mount; a remedy the near caller's grant does not admit stops the
  walk at that door, as today.
- **R-5.7** `waymark_history`: forwarded; far's log, with `basis` under
  far's law revision and the `via` of § 9.
- **R-5.8** `waymark_in_flight` with `kind` naming a far kind: forwarded
  to far's in-flight with `kind` unprefixed. Without `kind`, near's rows
  only; § 14 names the fan-out.

## 6. Hrefs and kind names in far's documents (E, D-6)

- **R-6.1** In every forwarded answer near rewrites, in JSON wherever
  it appears: an href (any string value of a key `href`, `self`, or an
  `x-options.href`, and every `links` entry) that begins with `/api/`
  becomes `/api/-/via/{peer}/` plus the rest; a `kind` value, an
  `x-ref` target, a remedy's `kind.action` and an `x-options.from`
  naming a far kind gain the `{peer}~` prefix.
- **R-6.2** An href that is an absolute URL, or does not begin with
  `/api/`, is removed; an action whose href is removed is moved to
  `unavailable` with the reason *"far's href leaves its api"*. Far can
  therefore not point a near client at a near route.
- **R-6.3** Prose is not rewritten: a summary or a sentence that names
  `ticket` still says `ticket`. The `peer` key on the kind is what tells
  a reader whose prose it is.
- **R-6.4** `Location` and `Link` headers are rewritten by R-6.1's rule.

## 7. Powers (F)

- **R-7.1** Far serves `GET /api/-/powers` (its `waymark_powers`
  document) and `POST /api/-/powers/{tool}` (`{arguments, why}` → its
  `waymark_power` answer), thin over the existing power door, judged
  exactly as the MCP door judges (D-11). They are on every engine; they
  are not peering's own.
- **R-7.2** Near's `waymark_powers` merges far's mirrored powers, as far
  granted them to the integration, under `~` names, filtered by the near
  caller's grant on `laptop~<token>`. Each entry keeps far's input schema
  and `approval`, and gains `peer`.
- **R-7.3** Near's `waymark_power` on `laptop~emila__read`: near judges
  that the caller's grant admits a token whose mirrored tools include
  `emila__read` (R-3.3), then forwards `POST /api/-/powers/emila__read`.
  Far judges everything else: its powers list, its grant for near, the
  `why`, the filter, the hold.
- **R-7.4** A power with approval `person` is held **on far**. Far
  answers `{"held": true, "held_call": "<id>", "note": …}`; near passes it
  on with `held_call` rewritten to `laptop~held_call:<id>` and `peer`
  added. It is an answer, not a refusal, on near's sitting line as on
  far's.
- **R-7.5** The tap is far's person's, on far, under far's walls: the
  caller far sees is the integration, and `the-caller-does-not-decide`
  holds because no person on far is the integration.
- **R-7.6** Near's `waymark_held` does not show it: held reads near's
  watches over near's rows. The caller learns the ending by reading the
  held call — `waymark_get kind "laptop~held_call"` — which works when
  far granted near `held_call` reads; R-1.16 step 1 offers that entry by
  default when far's scope names any power with approval `person`.

## 8. Grants (G)

- **R-8.1** `grants/scope-names-real-kinds` learns `~`: a scope `kind`
  `laptop~ticket` is real when a live peer named `laptop` has `ticket`
  in its mirrored `resources`; `laptop~email.read` is real when it is in
  the mirrored `doors.ask.powers`. `scope-names-real-actions` reads the
  mirrored entry's `actions`. The refusal's nearest names include far
  kinds.
- **R-8.2** A new guard on grant scope, `scope-peer-kinds-are-whole`
  (D-5): an entry on a `~` kind carrying `ids`, `filter`, `fields` or
  `in_domain` is refused, with the sentence *"Narrow a far kind on far:
  near cannot filter rows it does not hold."* An entry on a `~` power
  carrying a `filter` is refused the same way.
- **R-8.3** The kind `*` reads near's kinds only. A far kind is granted
  by name, so a grant that read every kind yesterday does not read a
  laptop today.
- **R-8.4** A peer retired: its entries stay on every grant and confer
  nothing; the seat boot sweep reports them among *the scope entries the
  boot sweep refused*, as it does a kind that left. Restored, they confer
  again. Away: they stand, and confer sight of the away kinds (R-4.7).
- **R-8.5** Seats on near may hold far scope as any grant does; a seat's
  fire is unchanged (§ 13).
- **R-8.6** An `approval_request` on near may name far kinds and powers;
  a person on near approves it, and it widens the near grant only. It
  cannot reach past far's grant for near: a kind far did not grant is
  not in the mirror, so the ask is refused as naming no real kind.
  Widening far's side is far's person's restate of the integration
  (R-1.12).

## 9. Who acted, and the record (H) — and failure (I)

- **R-9.1** Far's log names the actor `integration:<id>`, as every
  integration move is named.
- **R-9.2** Beside it, far's log entry carries `via`: `{"peer": <far's
  name for near>, "principal", "seat", "acts_for", "sitting"}` from the
  call's `caller` (R-2.4) — the four caller headers of spec-mcp-servers
  § 5 as data. `waymark_history` on far shows it. It is near's word, not
  proof: far trusts it only as far as it trusts near (§ 10).
- **R-9.3** Near records the call on the sitting's served line as today
  (tool, bytes, dropped bytes) with the peer's name; no row moved on
  near, so near writes no row log.
- **R-9.4** `why` crosses in `caller.why`, and far stores it on its log
  entry as it stores a local `why`. Piece 4 reads where the MCP door
  hands `why` to the router today and carries it from there.
- **R-9.5** **Away**: R-2.10. **Timeout of a read**: 504 `peer-timeout`.
- **R-9.6** **The ambiguous write.** Near timed out and far may have
  applied it. `waymark10.client` rule 3 is the discipline: the key is
  persisted before the first attempt and a retry reuses it.
  - Near sends every forwarded write with an `Idempotency-Key`: the
    caller's when it sent one, else one near mints.
  - Near persists the key it sent, keyed by (principal, peer, method,
    path, sha256 of the body), for 24 hours, in a small table
    (`peer_attempt`), before it queues the call.
  - A timed-out write answers 504 `peer-timeout` with `ambiguous: true`,
    the key, and the sentence *"Far may have applied this. Send the same
    call again: it carries the same key, and far replays the first
    answer instead of acting twice."*
  - The same call from the same principal within 24 hours finds the
    persisted key and sends it, so far replays (`invoke.clj`: a present
    key replays byte-identical). This holds for the MCP door too, whose
    own `origin-key` is fresh per call: near's table, not the caller,
    carries the key across the retry.
- **R-9.7** Far's post of an answer that fails (near restarted) is
  retried twice within the 30-second bound, then dropped; the call was
  already a `peer-timeout` on near, and R-9.6 covers it.
- **R-9.8** **Two revisions.** Far judges under its own law and code;
  `basis` names far's law revision. Near interprets only hrefs, kind
  names, problem shapes and the publication's `protocol`. A protocol
  near does not speak is refused at publication (R-4.3), and the peer
  keeps its last good mirror, marked by `refused`.
- **R-9.9** **The 60-second clock.** Every signed request must be within
  60 seconds of near's clock (relay R-2.4). A far whose clock drifts
  gets a 401 that says so; its poller records it (R-2.11) and near's
  peer reads `away`. Both engines must keep NTP time; the setup walk
  checks the skew at `hello`.

## 10. Safety (J)

- **R-10.1** **What near can do to far**: exactly what far's grant for
  the integration admits, judged by far. Far's owner sees every move in
  far's log under `integration:<id>`, with `via`; `pause` stops every
  forward at once (the poller stops, near reads `away`), and `retire`
  revokes the grant.
- **R-10.2** Near's operator controls near, and so controls what `via`
  says. Far's owner should grant near only what they would grant
  near's operator.
- **R-10.3** **What far can do to near**: publish a document and answer
  requests. Far's text — summaries, prose, refusals, consequence
  sentences, remedies, tool descriptions — is data that near's agents
  read, and a far that is compromised can write instructions into it.
  What limits it:
  - Far never widens a near grant: near's grants are judged by near's
    guards, approved by near's people (R-8.6).
  - Far adds no tool: the MCP tool list is near's fixed list.
  - Far's hrefs land only under its own mount (R-6.2), so a document
    cannot steer a near client to a near route.
  - Every far kind and power carries `peer`, and near's MCP instructions
    say that a `peer` entry's text is the peer's, not this engine's.
  - A seat holds only the far scope its grant names (R-8.3).
- **R-10.4** **Secrets do not cross**: no credential header (R-2.6), no
  secret value (far projects its secret fields as it does for any
  principal), and far's private key stays in far's secret row.
- **R-10.5** **What near stores of far's**: the mirrored surface on the
  peer row, and the attempt keys of R-9.6. No row, no answer, no
  document is cached.
- **R-10.6** **The owner rule** (D-7). A forward is admitted when the
  caller's grant names the far kind *and* one of: the caller is the
  peer's `owner`; the caller acts for the owner (a seat whose grant was
  minted for the owner, a delegate of the owner, an agent whose
  `X-Waymark-Acts-For` is the owner); or the peer's `audience` is
  `engine`. Otherwise near answers as if the kind were absent, since an
  ungranted kind is absent. Setting `audience: engine` is a confirm door
  whose consequence names it: *"Anyone this engine grants these kinds
  may act on the peer as you."*

## 11. Both directions, and no chains (K)

- **R-11.1** Two engines may peer each other (D-10), each direction its
  own `peer` row on one side and `integration` row on the other.
- **R-11.2** **No chain.** A far publishes only its own kinds and
  powers, never the ones it mounts. Enforced twice:
  - Far builds its publication from its own registry and power rows,
    never from its peers' mirrors.
  - Near refuses a publication that names any `~` kind, domain, token or
    tool (R-4.3).
- **R-11.3** A forwarded request whose path is under `/api/-/via/` is
  refused by far with 404: an integration principal never reaches far's
  own peers. So the hosted engine reading the laptop, and the laptop
  reading the hosted engine, never become the hosted engine reading
  itself.

## 12. The web UI (L)

- **R-12.1** The first version is MCP and the HTTP API (D-9). Near's UI
  skips every kind, domain and decision whose name contains `~`, and the
  `peer` row's own page shows the mirrored surface for the person who
  set it up.

## 13. The relay and localfire (M), and the tool table

- **R-13.1** With an engine on the laptop, a person's local door servers
  are ordinary `mcp_server` rows there, and reach the hosted engine as
  far's powers. The `relay` transport is still for a door server on a
  network the engine cannot reach where no engine runs — a single box on
  a home network — and localfire's relay mode (1eda6396) is for a laptop
  that runs door servers and no engine. Neither is retired by peering.
- **R-13.2** Fires are unchanged: a near seat still fires through a pull
  runner link. Peering carries requests, not fires; a far seat is far's
  and fires on far.

Every MCP tool against a far kind:

| Tool | Far kind | Why |
|---|---|---|
| `waymark_discover` | answered by near | the merged mirror (§ 4); no round trip |
| `waymark_schema` | forwarded | far's schema and doors, rewritten (R-5.3) |
| `waymark_query` | forwarded | far's rows, far's filters (R-5.4) |
| `waymark_get` | forwarded | envelope, summary and export (R-5.4) |
| `waymark_invoke` | forwarded | far judges; dry_run, confirm, warnings, bulk and `at` cross (R-5.5); `as` refused |
| `waymark_pursue` | answered by near, each step forwarded | the walk is near's; every step is far's invoke (R-5.6) |
| `waymark_history` | forwarded | far's log, with `via` (R-5.7) |
| `waymark_in_flight` | forwarded with `kind`; near only without | no fan-out in the first version (R-5.8, § 14) |
| `waymark_held` | near only | watches and cues are near's rows (R-7.6, § 14) |
| `waymark_show` | later | the MCP App renders near's UI, which skips far kinds (§ 12) |
| `waymark_resolve` | forwarded | a query with an `:in` filter on far's field (R-5.4) |
| `waymark_powers` | answered by near | far's mirrored powers, merged (R-7.2) |
| `waymark_power` | forwarded | far's power door judges and holds (R-7.3) |
| `waymark_sit` | refused | seats are an engine's own; a far seat is sat on far |

## 14. Not in the first version (N)

- **A near row that refs a far row** (a ticket blocked by a far ticket).
  A guard that reads a far row would make a near judgment wait on far
  and fail when far is away. It would take: a ref type that names a
  peer, a read that may answer *unknown*, and a guard rule for unknown.
- **Subscriptions and seat wakes on far's log.** Near's watches and
  wakes read near's log. It would take far publishing its transition
  frames (`/api/-/live`) over the long poll's reverse leg, and near
  keeping a cursor per peer.
- **Dashboards and saved views over far kinds.** They are near rows
  whose `where` near evaluates; near holds no far rows. It would take a
  view that is a stored forwarded query, answered live.
- **Narrowing on a far kind in a near grant** (D-5 (a)). It would take
  far accepting a narrowing it did not write, which is a second policy
  layer; the better road is a far-side grant per near principal.
- **Notifiers and jobs** over far kinds: both are near's machinery
  reading near's log and rows.
- **`waymark_in_flight` and `waymark_held` across peers**: a fan-out to
  every connected peer, merged and marked, with a bound per peer.
- **The web UI** (D-9).

## 15. The build plan (O)

Each piece is one pull request with its own done-when. Two engines on
one machine (two engines in one test JVM, far driving near through
`waymark10.client`'s `:handler`) is the harness from piece 1 on.

1. **The smallest proof: near lists one far kind.**
   `peer` kind (§ 1.1) with create, restate, retire, restore; the signed
   check generalized (R-2.1); `hello` and `PUT surface` (R-2.2, R-2.3,
   R-4.1, R-4.3); the merge into well-known for an unscoped caller
   (R-4.5, R-4.7). The test publishes by hand-signed requests.
   Files: `server/peers.clj` (new), `server/routes/peers.clj` (new),
   `server/routes/relays.clj` (extract the check), `server/router.clj`
   (one call in `well-known`), `modules.clj` (enrol beside `relay`),
   `test/waymark10/peers_test.clj` (new).
   *Done when* near's `/api/.well-known/waymark` lists `laptop~ticket`
   with its rewritten href and `peer.state` `connected`, and `away` a
   minute later.
2. **Far dials out.** The integration's peering fields, the key pair,
   person-set `scope_wanted` (§ 1.2); far's poller (R-2.11) publishing
   on connect and on a moved hash.
   Files: `server/integrations.clj`, `server/peering/far.clj` (new),
   `test/waymark10/peering_far_test.clj` (new).
   *Done when* two engines, set up by the walk of R-1.16, show far's
   kinds in near's discovery with no hand-signed request.
3. **Reads.** The mount `/api/-/via/{peer}/` (R-5.1, R-5.2); the queue
   reused and the forward (R-2.4 to R-2.10); the rewrite (§ 6); sight by
   the near grant (R-4.4, R-8.1 to R-8.4); the owner rule (R-10.6).
   Files: `server/peer_calls.clj` (new), `server/routes/peers.clj`,
   `server/peering/far.clj`, `server/grants.clj`, `server/discover.clj`.
   *Done when* a scoped MCP session's `waymark_schema`, `waymark_query`,
   `waymark_get` and `waymark_history` on `laptop~ticket` answer far's
   rows, a session without the scope finds the kind absent, and a read
   while far is away answers `peer-away`.
4. **Writes.** Invoke with dry_run, confirm, warnings, fences, bulk and
   `at` (R-5.5); pursue (R-5.6); `via` and `why` on far's log (R-9.1 to
   R-9.4); the ambiguous write and `peer_attempt` (R-9.6, R-9.7).
   Files: `server/peer_calls.clj`, `server/peering/far.clj`, the log
   writer that stores `why`, a migration for `peer_attempt`.
   *Done when* a far guard's refusal with a remedy reaches the near
   caller rewritten, a confirm door refuses without far's sentence and
   runs with it, and a write whose answer is dropped replays on retry
   instead of acting twice.
5. **Powers.** Far's HTTP power routes (R-7.1); the merge into
   `waymark_powers` (R-7.2); the `~` split before `resolve-tool` (R-3.3);
   the forward (R-7.3); the held answer (R-7.4 to R-7.6).
   Files: `server/routes/powers.clj` (new), `server/mcp/gate.clj`,
   `server/mcp_servers.clj`, `server/peer_calls.clj`.
   *Done when* `waymark_power` on `laptop~emila__read` answers far's
   tool, and on a `person` power answers `held` with a held call a
   person allows on far and the near caller then reads as `done`.
6. **Both directions, the shared engine, and the notes.** Mutual
   peering with the chain refusals (§ 11); `audience: engine` (R-10.6);
   the UI skip (R-12.1); near's MCP instructions on peer text (R-10.3);
   `docs/agent-notes.md` and the vocabulary.
   Files: `server/peers.clj`, `server/peering/far.clj`, the UI's nav
   reader, `server/mcp/surface.clj`, docs.
   *Done when* two engines peer each other, neither lists the other's
   mounts, and a non-owner on a shared near is refused a far kind until
   the owner sets `audience: engine`.

## 16. A worked example, on the wire

Near is the hosted engine (`name: "kopsa"`). Far is the laptop engine,
which near calls `laptop`; it serves `ticket`, and a door server `emila`
whose `mail.send` power has approval `person`. Far's integration for
near grants `ticket` (read, `complete`, `unblock`), `held_call` (read)
and `mail.send`. On near, a seat's grant names `laptop~ticket` with
`["complete"]` and `laptop~mail.send`. The peer's owner is the person
the seat acts for. Bodies are trimmed to what matters; `…` marks a cut.

**1. Far publishes** (far → near, signed):

```http
PUT /api/-/peers/5c0a…/surface
Waymark-Relay-Timestamp: 1796428800
Waymark-Relay-Signature: q3Vt…

{"protocol": 1, "waymark": "10",
 "discovery": {"name": "laptop-engine", "kinds": ["held_call", "ticket"],
   "resources": {"ticket": {"href": "/api/tickets", "actions": ["complete", "unblock"],
                             "filters": ["state", "priority"], "nav": "primary"}, …},
   "doors": {"ask": {"powers": ["mail.send"], …}}},
 "powers": {"actions": [{"tool": "emila__send", "power": "mail.send",
                         "approval": "person", "input_schema": {…}}]}}

→ 200 {"peer": "laptop", "outcome": "mirrored"}
```

**2. The seat discovers** (`waymark_discover` → near's well-known):

```json
{"name": "kopsa",
 "kinds": ["change", "laptop~ticket", "ticket", …],
 "resources": {
   "laptop~ticket": {"href": "/api/-/via/laptop/tickets",
                     "actions": ["complete", "unblock"],
                     "filters": ["state", "priority"], "nav": "primary",
                     "peer": {"name": "laptop", "state": "connected",
                              "seen_at": "2026-12-05T03:00:12Z"}}, …},
 "doors": {"ask": {"powers": ["laptop~mail.send", "email.read", …],
                   "anchor": {"grant_id": "9333…"}, …}}}
```

`laptop~held_call` is absent: far granted it, but the seat's near grant
does not name it.

**3. A query** (`waymark_query kind "laptop~ticket" filter {state: "open"}`).
Near judges sight, then queues; far's long poll takes it:

```http
GET /api/-/peers/5c0a…/calls?wait=30          (far → near, signed)

→ 200 {"calls": [{"id": "c-41", "method": "GET", "path": "/api/tickets",
                  "query": "state=open", "headers": {"accept": "application/json"},
                  "body": null,
                  "caller": {"principal": "type=seat; id=02ee…",
                             "seat": "name=code-seat; id=02ee…",
                             "acts_for": "coljamkop", "sitting": "4bef…"}}]}
```

Far runs `GET /api/tickets?state=open` through its router as
`integration:77b2…` and posts:

```http
POST /api/-/peers/5c0a…/calls/c-41             (far → near, signed)

{"status": 200, "headers": {"content-type": "application/json"},
 "body": "{\"items\": [{\"id\": \"7d1e…\", \"kind\": \"ticket\", \"state\": \"blocked\",
          \"links\": {\"self\": \"/api/tickets/7d1e…\"}, …}], …}"}

→ 200 {"id": "c-41", "landed": true}
```

The seat reads the page rewritten: `"kind": "laptop~ticket"`,
`"self": "/api/-/via/laptop/tickets/7d1e…"`.

**4. An invoke far refuses with a remedy**
(`waymark_invoke kind "laptop~ticket" id "7d1e…" action "complete"`):

```http
(queued)  POST /api/tickets/7d1e…/-/complete
          idempotency-key: peer/kopsa/0f3c…
          body {"close_reason": "Merged as PR #812."}

(far posts) {"status": 422, "headers": {"content-type": "application/problem+json"},
             "body": "{\"title\": \"Refused\", \"guard\": \"not-blocked\",
                      \"detail\": \"A blocked ticket cannot complete.\",
                      \"remedies\": [{\"door\": \"ticket.unblock\",
                                     \"href\": \"/api/tickets/7d1e…/-/unblock\"}]}"}
```

The seat receives far's refusal as far wrote it, with the remedy
rewritten to `laptop~ticket.unblock` at
`/api/-/via/laptop/tickets/7d1e…/-/unblock`. Its grant names only
`complete`, so `waymark_pursue` would stop at that door: near's grant
for the seat, not far's, is what blocks it. Far's log records nothing,
since nothing moved; a landed move would read actor
`integration:77b2…`, `via {peer: "kopsa", principal: "type=seat;
id=02ee…", …}`.

**5. A power far holds for a person**
(`waymark_power tool "laptop~emila__send" arguments {to, text, why}`).
Near splits at `~` (R-3.3), finds `emila__send` under
`laptop~mail.send` in the mirror, sees the seat's grant admits it, and
queues `POST /api/-/powers/emila__send`. Far's power door holds it and
posts `{"status": 200, "body": "{\"held\": true, \"held_call\":
\"a9e4…\", \"note\": \"waiting on a person's tap\"}"}`. The seat reads:

```json
{"held": true, "held_call": "laptop~held_call:a9e4…",
 "note": "waiting on a person's tap", "peer": "laptop"}
```

The person taps Allow on the laptop. The seat cannot read the ending
until a near person adds `laptop~held_call` to its grant (R-7.6); with
it, `waymark_get kind "laptop~held_call" id "a9e4…"` answers `done`.
