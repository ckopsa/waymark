# Spec — peering: a remote kind is a kind

**Thesis.** A remote kind is a kind. The engine can do an operation on
a kind. Thus the engine can do the same operation on a remote kind. It
uses the same mechanism when it can. When an operation is not possible,
this document gives the reason in principle. It also tells the reader
what the caller gets instead.

A person with two engines must not have two front doors. Peering lets
the local engine serve the kinds and powers of a remote engine. It
uses the same tools and routes as for its own kinds.
`waymark_discover` lists `laptop~ticket` beside `ticket`.
`waymark_invoke` on `laptop~ticket` moves the row on the remote engine.
The remote engine owns each row, each guard, each grant and each
approval on its side. The local engine copies no row.

This is the second revision of the design (peering epic 8785ee87,
piece 2; ticket e3d46ec0). The first revision is ticket 81bf4434, pull
request #2678. This document is a design. It builds nothing. The
decisions for the owner come first. The build pieces come from § 15.
Section 16 shows one example on the wire.

**Words.** This document uses these words with one meaning each.
- The *local engine* is the engine that a caller speaks to.
- The *remote engine* is the engine that owns the row.
- The two words name a role in one request. They do not tell where an
  engine runs. In Colton's case, the company engine is local, and the
  engine on his laptop is remote. When a caller on the laptop reads a
  company ticket, the roles change.
- When this document refers to a machine, it writes *laptop* or
  *hosted*. The words localhost, localfire and "a local MCP server"
  keep their usual meanings.
- A *peer* is a `peer` row. Each engine has one `peer` row for each
  other engine that it peers with.
- The *peer name* is the name that the local engine gives the remote
  engine (`laptop`). It is a word of the local engine.
- A *remote kind* is a kind that the remote engine serves, as the local
  engine lists it (`laptop~ticket`).
- *The forward* is one engine request that the local engine sends to
  the remote engine, and the answer that comes back.
- *The link* is the signed connection between two engines.
- *The mount part* and *the serve part* are the two parts of a `peer`
  row (§ 1).

## Decisions for the owner

Each decision is Colton's. Each decision has options, a recommendation
and the reason. The rest of this document applies each recommendation.
A different answer changes only the requirements that the decision
names. The numbers D-1 to D-11 are the numbers of the first revision.
The text tells when a recommendation changed, and why.

**D-1. The separator in a remote kind name** (§ 3). Not changed.
- (a) `/`: `laptop/ticket`. It breaks each route that has a kind in a
  path segment (`/api/schemas/{kind}`). Each URL must escape it.
- (b) `.`: `laptop.ticket`. A dotted scope `kind` is already a power
  token (`grants/scope-names-real-kinds`).
- (c) `:`: `laptop:ticket`. A ref string already reads `kind:id`. Thus
  `laptop:ticket:81bf…` reads as kind `laptop` with id `ticket:81bf…`.
- (d) `@`: `ticket@laptop`. It reads as an address. It puts the peer
  last, so a sorted list scatters the kinds of one peer.
- (e) `~`: `laptop~ticket`. **Recommended.** RFC 3986 calls it an
  unreserved character, so no path, query or header escapes it. No
  kind, domain, server or peer name can contain it
  (`[a-z][a-z0-9_]*`). It has no meaning in the scope grammar, the
  power token grammar or the `__` door prefix. The peer name is first,
  so the kinds of one peer sort together.

**D-2. The row on the local engine** (§ 1). **Changed.**
- (a) The `relay` row, with a second thing to publish.
- (b) A new `peer` kind that shares code with the relay.
- (c) One standalone `peer` kind on each engine. The same kind is on the
  local engine and on the remote engine. One row has a mount part and a
  serve part. **Recommended.**
- *The change.* The first revision recommended (b), with an
  `integration` row on the remote engine (D-3). Now (c) replaces the
  pair. *The reason:* one row represents the other engine, on each
  side. The relay stays a separate kind (D-15).

**D-3. The row on the remote engine** (§ 1). **Changed.**
- (a) A new kind on the remote engine.
- (b) The `integration` kind, with three new fields and one new rule.
- (c) The same `peer` kind as on the local engine, with its serve part
  on. **Recommended.**
- *The change.* The first revision recommended (b). *The reason:* an
  integration receives webhook events and makes calls that the law
  declares. A peering sends requests and answers in real time. Option
  (b) gave two meanings to `secret`: an HMAC secret and a private key.
  It gave two authors to `scope_wanted`: the law and a person. It left
  the webhook fields (`signature`, `event_id_path`, `server`,
  `on_behalf_of`) with no function on a peering row. The first revision
  argued against this in D-2: shared code is a function, not a row. The
  rules that the two kinds share become one declared part (D-13).

**D-4. A remote kind while the remote engine is away** (§ 4). Not
changed.
- (a) Absent, as an ungranted kind is.
- (b) Listed, marked `away`. Each call is refused at once with
  `peer-away`. **Recommended.** Absence means "you may not see it".
  An agent that finds a kind absent files an ask. A kind that the caller
  holds and cannot reach now is a different fact. A peer that never
  published lists nothing.

**D-5. Narrowing on a remote kind** (§ 14.5). **Changed.**
- (a) The local engine sends a filter. The remote engine applies it.
- (b) The remote engine holds a narrowing for each local principal, and
  applies it. **Recommended.**
- *The change.* The first revision recommended "no narrowing in the
  first version". The ticket asks for the full design.
- *The reason:* with (a), the local engine writes a policy and the
  remote engine enforces it. That is two policy layers. With (b), a
  person on the remote engine writes each narrowing, and the remote
  engine enforces it. That is one policy layer. The local grant on a
  remote kind stays kind and actions only (R-8.2).

**D-6. The hrefs of the remote engine** (§ 6). Not changed.
- (a) Keep them as the remote engine wrote them. A client that follows
  `self` then gets the wrong row on the wrong engine.
- (b) Rewrite each `/api/…` href into the mount of the peer. Rewrite
  each remote kind name into its `~` name. **Recommended.** The client
  (`waymark10.client`, rule 1) follows only hrefs. An href that is not
  rewritten is a wrong door.

**D-7. Who on the local engine can use a peer** (§ 10). Not changed.
One value added as a later case.
- (a) Each caller whose local grant names a remote kind.
- (b) The `owner` of the peer, and the principals that act for the
  owner, unless the `audience` field says a different thing.
  **Recommended.** The remote engine gave its grant to the engine of
  the owner. On a shared engine, (a) lets a colleague act on the laptop
  of Colton.
- `audience` has two values now: `owner` (the default) and `engine`.
  A third value, `team`, is a later case (Colton, 2026-12-05). This
  document does not design it. R-10.10 makes sure that the design does
  not prevent it.

**D-8. How the local engine learns the remote surface** (§ 4). Not
changed. One rule added.
- (a) Fetch it at each discover.
- (b) The remote engine publishes it when it connects and when its hash
  changes. The local engine keeps it on the peer row. **Recommended.**
  Discover then needs no round trip and works while the remote engine
  is away.
- *The added rule:* the hash excludes each value that changes with time
  (R-4.9). Thus a door that goes dark and comes back makes no
  publication.

**D-9. The web UI** (§ 12). **Changed.**
- (a) Remote kinds in the UI of the local engine.
- (b) MCP and the HTTP API only. The UI skips each `~` kind.
- *The change.* The first revision recommended (b) because of effort.
  Now (a) is **recommended**, as a later build piece (§ 15). *The
  reason:* a remote kind is a kind. The UI must read each kind through
  one kind source, local or remote (R-12.1).

**D-10. Mutual peering** (§ 11). **Changed in form.**
- (a) One direction for each pair of engines.
- (b) Two directions. **Recommended.**
- *The change.* The first revision used two pairs of rows. Now one
  `peer` row on each engine holds the two directions: the mount part and
  the serve part. A person sets each part on or off. Each direction has
  its own grant.

**D-11. The power door over HTTP** (§ 7). Not changed.
The code disagrees with the first ticket at one point. The power door
has no HTTP route today. The MCP tools `waymark_powers` and
`waymark_power` are its only entry. The code is correct, so this
document decides.
- (a) Send powers as MCP JSON-RPC over the forward.
- (b) Add `GET /api/-/powers` and `POST /api/-/powers/{tool}` on each
  engine, thin over the power door, and forward those.
  **Recommended.** One type of traffic crosses the link, and the HTTP
  client gets the power door.

**D-12. The principal type of a peer** (§ 1.4). New.
- (a) A new principal type, `:peer`, beside `:human`, `:agent` and
  `:system`.
- (b) Type `:agent`, with the id `peer:<id>`, as an integration is
  `:agent` with the id `integration:<id>`. One function names the
  outside principals by their id prefix. **Recommended.**
- *The reason:* a search on 2026-12-05 found more than 80 lines in 41
  files that read the type of a principal (R-1.24). Each line that reads
  `:agent` with no `acts-for` already gives the correct, narrow answer
  for a peer. Option (a) changes each of these lines. Option (b)
  changes about six lines in one file (R-1.25).

**D-13. The shared approval part** (§ 1.3). New.
- (a) Copy the rules of `integration` into `peer`.
- (b) A shared namespace of guards and handlers. Each kind declares its
  states and doors by hand.
- (c) One declaration key, `:outside-principal`. It becomes the usual
  states, doors, fields and guards, as `:decision` does. **Recommended.**
- *The reason:* with (c), the rules are a fact that the engine holds.
  With (b), they are a fact that each author must remember.

**D-14. More than two engines** (§ 11). New.
- (a) No chains. An engine publishes only its own kinds.
  **Recommended.**
- (b) Chains with path names (`a~b~ticket`). The path refuses a loop.
- *The reason:* a grant is not transitive. The remote engine gave a
  grant to its peer, not to the peers of its peer. R-11.4 to R-11.6 give
  the full argument and the test case.

**D-15. Relay and peer** (§ 13). New.
- (a) A relay is a peer that serves only doors. Merge the kinds.
- (b) Two kinds. They share the link code: the signature check, the
  queue and the long poll. **Recommended.**
- *The reason:* on a peering, the remote engine judges each call. On a
  relay, the local engine judges each call, because no engine is on
  the other side. R-13.4 gives the argument.

**D-16. Peer names on a shared engine** (§ 10). New.
- (a) A peer name is unique on the engine. **Recommended.**
- (b) A peer name is unique for each owner. Two members can each have
  `laptop`.
- *The reason:* a kind name must have one meaning in each document of
  the engine. Grants, refs, logs and the pages of an administrator store
  `laptop~ticket`. With (b), the same string names two engines.

**D-17. A guard that reads a remote row while the remote engine is
away** (§ 14.2). New.
- (a) The guard refuses. The remedy tells the caller to try again.
- (b) The guard allows.
- (c) The ref guard declares its answer to *unknown*. The default is
  (a). **Recommended.**
- *The reason:* a guard that allows without evidence is not a guard.
  Some guards protect a move that is safe in each case, for example a
  `block`. Such a guard can declare a warning in place of a refusal.

**D-18. Who approves the serve part of a member's peer** (§ 1.3,
§ 10). New.
- (a) A second person, as for an integration (four eyes).
- (b) The owner, when the serve scope is not wider than the grant of the
  owner. A second person when the audience is `engine`.
  **Recommended.**
- *The reason:* the four-eyes rule stops one person from granting
  power that the person does not hold. A grant bounded by the grant of
  the owner (R-10.8) cannot do that. Colton asked that a member add a
  peer with no administrator.

## Epistemic status

Most of this design uses parts that exist. These parts are used as they
are:

- The signed request (spec-relay.md § 2): Ed25519, four signed lines,
  the 60-second window, `routes.relays/authenticate!`.
- The long poll and the queue where the first answer wins (spec-relay.md
  R-4.3 to R-4.6; `relay_calls.clj`). `offer!`, `take!`, `answer!` and
  `forget!` use a row id as the key. They do not read the call map.
- The router with no socket: the `:handler` option of
  `waymark10.client`, and `mcp.surface`. Each MCP tool sends a request
  to the router.
- The integration as a principal with a grant that a person approved
  (spec-integrations.md § 2; `integrations.clj`).
- The caller headers (spec-mcp-servers.md § 5), the held call (R-14 of
  spec-mcp-servers.md), the replay of `Idempotency-Key` (`invoke.clj`),
  and the headers `Waymark-Acknowledge` and `Waymark-Confirm`.
- The `:decision` key (docs/spec-decision-kind.md). One declaration key
  becomes states, doors, fields and guards before the law reads them.

These parts are new: the `peer` kind; the `:outside-principal` key;
the link in its two modes; the mount `/api/-/via/{peer}/`; the rewrite
of hrefs and kind names; the merge into discovery and into
`waymark_powers`; the `~` names in the grant vocabulary; the
`peer_caller` record on the log; the HTTP power routes (D-11); the
persisted attempt key (R-9.6); the event leg (§ 14.1); the tri-state
ref read (§ 14.2); the stored queries (§ 14.3); the fan-out (§ 14.4);
the narrowings (§ 14.5); and the kind source of the UI (§ 12).

**Where the code and the ticket disagree.** The code is correct in each
case. This document decides as follows.
- The ticket says that a wider scope sends an integration back to
  `proposed`. In the code, only the door `rescope` does this. The engine
  walks it at boot when a deploy widens the law. No person can widen
  the scope of an integration. A peer has a scope that a person writes.
  Thus the shared part has two scope authors (R-1.18).
- The ticket says that the log records the local caller beside the
  peer. The log actor already has a `via` key (`invoke/rows.clj`). It
  names the integration that an outside member spoke through. To use
  `via` for a peer would change its meaning. Thus the new key is
  `peer_caller` (R-9.2).
- The ticket asks for "a principal of its own". In the code, an
  integration principal is not a type. It is an `:agent` with an id
  prefix. D-12 keeps this form.

**Why peering is not the mirror.** `workqueue10.sources.waymark` reads
a second engine today. It reads a filtered collection, makes its own
rows, and pushes moves back under `If-Match`. That is a copy: the queue
owns rows with their own states and their own staleness. Peering copies
no row. The local engine keeps the published surface, a cursor, and the
event frames that wait for a wake. Each read is the answer of the remote
engine at that time. Each write is the judgment of the remote engine.
Use a mirror when the local engine must work while the remote engine is
away. Use peering when the row must have one owner.

One point was not checked against the code. It is how the MCP door
gives `why` to the router (R-9.4). Piece 6 reads it.

## 1. The rows (A)

### 1.1 The `peer` kind

- **R-1.1** Kind `peer`, navigation tier `system`, in core beside
  `relay`. Its purpose names `relay` in `not`: a relay carries door
  calls to servers, and a peer serves a whole engine. Its purpose names
  `mcp_server` in `not`: a remote engine is not a door server. Its
  purpose names `integration` in `not`: an integration hears webhook
  events and makes calls that the law declares.
- **R-1.2** `name`: required; lowercase letters, digits and single
  underscores, at most 40 characters. It is unique among the peers that
  are not retired, on the whole engine (D-16). The engine refuses a
  name that is equal to a kind or a domain of the engine. The peer's
  side refuses: the create of a peer refuses a name that is equal to
  an active domain, with a sentence that names the domain, and its
  restate refuses one that is equal to any domain (`peer-name-is-free`).
  The other order refuses also: the create of a domain refuses a name
  that a peer that is not retired holds, with a sentence that names the
  peer (`domains/no-live-peer-holds-the-name`). Once that peer is
  retired, a domain may take the name. No restate changes a domain's
  name.
- **R-1.3** `peer_public_key`: the Ed25519 public key of the other
  engine, as base64 of its 32 bytes. The engine refuses a value that
  does not decode. The pairing (§ 1.5) writes it.
- **R-1.4** `owner`: the engine writes it at birth. It is the person
  who created the row, or the person that the creating agent acts for.
- **R-1.5** `audience`: `owner` (the default) or `engine` (D-7, § 10).
- **R-1.6** `seen_at` and the read-time field `link` (`connected`,
  `away`, `never`). The words and the thresholds are the words and the
  thresholds of the relay (relay R-1.5, R-1.6).
- **R-1.7** The engine writes these fields from the publication of the
  other engine (§ 4): `surface` (hidden from the grid, shown on the
  page), `surface_hash`, `surface_at`, `remote_name` (the `name` in the
  well-known document of the other engine, for the reader only), and
  `refused` (the sentence of the last refused publication, or empty).
- **R-1.8** `note`: optional prose, at most 500 characters.
- **R-1.9** The states and doors come from `:outside-principal`
  (§ 1.3): `proposed`, `live`, `paused`, `retired`. The `retire` door
  needs a confirm. Its consequence is *"No request signed by this peer's
  key is accepted, its kinds and powers leave each discovery on this
  engine, and each scope entry that names them confers nothing until
  it is restored."* The kind adds `restore` from `retired` to
  `proposed`.
- **R-1.10** A person creates and restates a peer. The engine holds
  the create or restate of an agent for the person that it acts for. A
  peer principal never creates or restates a peer (R-1.25).

### 1.2 The two parts of one row

- **R-1.11** *The mount part.* `mount`: on or off. When it is on, this
  engine lists the kinds and powers that the other engine publishes, and
  forwards calls to them. The mount part grants nothing on this engine.
  The local grants and the owner rule (R-10.6) decide who can use it.
- **R-1.12** *The serve part.* `serve`: on or off. When it is on, this
  engine answers the calls of the other engine as the principal
  `peer:<id>`. `serve_scope` is the scope of that principal. A person
  writes it. The `approve` door makes the grant `serve_grant` from it.
- **R-1.13** *Mutual peering* uses the two parts of one row. Each part
  is independent. Each direction has its own grant: the serve grant of
  each engine.
- **R-1.14** `url`: optional; the base URL of the other engine; `https`
  only, except `http://localhost` and `http://127.0.0.1` for tests and
  for two engines on one machine. When `url` is set, this engine dials
  the other engine (§ 2). At least one row of the pair has a `url`.
- **R-1.15** The row has no `secret` field and no webhook field. The
  private key is in a `secret` row that only the engine reads. The field
  `own_key` refers to it. The field `own_public_key` shows the public
  half, read-only.

### 1.3 The shared approval part: `:outside-principal`

An integration and a peer have the same lifecycle. Each is an outside
principal with a grant that a person approved. The rules are these. A
row starts as `proposed`. A person who did not create it approves it.
The approval makes the grant. A wider scope sends the row back to
`proposed`. A person can pause, resume and retire the row.

- **R-1.16** A declaration key, `:outside-principal`, gives these rules
  to a kind. The engine expands the key before it reads the law, as it
  expands `:decision` (docs/spec-decision-kind.md) and `:process`
  (docs/spec-process.md). After the expansion, nothing in the
  declaration says "outside principal".

  ```clojure
  :outside-principal
  {:prefix  "peer:"              ; the principal is peer:<id>, type :agent
   :scope   {:field :serve_scope ; the scope that the grant is made from
             :author :person}    ; :person or :law
   :grant   :serve_grant         ; the grant field, engine-written
   :when    :serve               ; optional: the grant exists only when this is on
   :decider :owner-bounded}      ; :four-eyes or :owner-bounded (D-18)
  ```

- **R-1.17** The key expands to:

  | Declared | Expanded |
  |---|---|
  | always | states `proposed`, `live`, `paused`, `retired`; `:initial :proposed`; `:terminal #{:retired}` |
  | always | fields `widened_by`, `created_by`, `allowed_by`, `approved_by`, all engine-written |
  | `:grant` | the grant field, and the `approve` handler that makes the grant in the transaction of the move and accepts it (as `mint-the-grant` does; its steps are in R-1.17b) |
  | `:decider` | the guards of `approve`: `a-person-or-their-agent-approves` and `the-creator-does-not-decide` for `:four-eyes`; R-10.8 for `:owner-bounded` |
  | always | `pause`, `resume`, `retire` with the guard `a-person-holds-it`; `retire` needs a confirm |
  | `:scope :author :law` | the scope field, engine-written; the engine door `rescope`, its handler `note-the-widening` and its guard `the-engine-asks-again` |
  | `:scope :author :person` | the restate rule of R-1.18 on the expanded door `restate`; the kind declares the scope field |
  | `:prefix` | the principal function, and an entry in the registry of R-1.25 |
  | always | the create guard `a-person-or-their-agent-proposes`, and the birth step that writes `created_by` and `allowed_by` (R-1.17e) |
  | `:guards` | the guards of the kind, in the slots of R-1.17a |
  | `:before-grant` | the first step of the `approve` handler (R-1.17b) |
  | `:shown`, `:words` | the texts of the expanded parts and what the approver sees (R-1.17c) |
  | `:manager-doors` | the field `paused_by`, engine-written; the guard `the-owner-or-a-manager` on `pause` and `retire`; the guard `a-managers-pause-is-a-managers` on `resume`; the guard `only-the-owner-restates` on `restate` (R-1.17f) |

- **R-1.17a** *A kind adds its own guards.* `:guards` is a map from an
  expanded door to `{:before [...] :after [...]}`. The doors are
  `:create`, `:approve`, `:pause`, `:resume`, `:rescope`, `:restate`
  and `:retire`. The sequence of the guards of a door is: the guards in
  `:before`, then the expanded guards (on `approve`, the guards of
  `:decider`), then the guards in `:after`. The sequence in each vector
  stays. Example: `integration` puts `speaks-for-an-outside-member` in
  `:before` of `:create` and in `:after` of `:approve` (R-1.23b). The
  engine refuses a key of `:guards` that is not an expanded door of this
  kind, and a guard that is also an expanded guard of that door.
- **R-1.17b** *A kind adds a step before the grant.* `:before-grant` is
  a function `(fn [row ctx] row)`. It changes only the data of the row;
  it does not make, accept or revoke a grant. Example: `integration`
  reads `scope_wanted` again from the law (`law-wants`). The steps of
  the expanded `approve` handler are, in this sequence:
  1. `:before-grant`, when the kind gives it. Without it, the row stays
     as it is.
  2. Make the grant: audience `<prefix><id>`, scope from the `:scope
     :field` of the row that step 1 gave.
  3. Accept the grant as the engine actor of `:words :actor`.
  4. Revoke the grant that the `:grant` field names before, when its
     state is `offered` or `accepted`.
  5. Remove `widened_by`. Write the `:grant` field and `approved_by`.
- **R-1.17c** *A kind gives its own words.* `:shown` is a function
  `(fn [row ctx] string)`. Its sentence is what the approver sees on a
  held `approve`: the var `{shown}` of the approve guard, and its
  evidence. Without `:shown`, the sentence is "Approve <noun> <name>.".
  `:words` is a map with these keys:
  - `:noun`: the kind in words, for the default texts.
  - `:actor`: `{:id :display}` of the system actor that accepts the
    grant (step 3 of R-1.17b) and that walks `rescope`.
  - `:guards`: for each expanded guard, by its name, the texts `:open`,
    `:explain` and `:refused` (the `:refused` evidence of a deny).
  - `:doors`: for each expanded door, `:display` (label, style, order,
    description), `:one-way` and `:consequence`. The safety flags stay
    expanded; only the texts come from `:words`. The engine refuses a
    door with a confirm and no `:consequence`.
  - `:fields`: for each expanded field, `:label` and `:help`.

  A text that `:words` does not give is the default text of
  `waymark10.server.outside-principal`, made with `:noun`. The expanded
  fields go into `:schema` after the last field that `:create-schema`
  also has, in this sequence: the `:grant` field, the scope field (for
  `:author :law`), `widened_by`, `created_by`, `allowed_by`,
  `approved_by`.
- **R-1.17d** *Where the parts are.* The guards, the birth step, the
  `approve` handler, `note-the-widening`, the principal functions and
  the expansion function are in the namespace
  `waymark10.server.outside-principal`
  (`server/outside_principal.clj`). That namespace can require
  `waymark10.holds`, `waymark10.server.grants` and the other server
  namespaces. `resource.clj` does not require them. It has only a
  registry of key expanders: `(register-key! :outside-principal
  expand)`. The server namespace calls it when it loads. `defresource`
  reads the registry at the step where it expands `:decision`. The
  engine refuses a declaration with `:outside-principal` when no
  expander is in the registry; the refusal says "require
  waymark10.server.outside-principal before this kind". The expansion
  makes the guards of each kind from its `:words` with `(op/guards
  words)`. Each guard keeps the name that it has today. A door of the
  kind's own, as `rotate` of `integration`, names an expanded guard
  with `(op/guard words :a-person-holds-it)`.
- **R-1.17e** *Birth and the end.* The expanded birth step writes
  `created_by` and `allowed_by` (as `born` does, with the held call of
  this kind). When the kind declares its own `:on-create`, the two
  compose as with `:decision`: the expanded step first, then the step
  of the kind. The expansion sets `:terminal #{:retired}`, except when
  a door of the kind's own leaves `retired` (the `restore` of `peer`,
  R-1.9). The guards refuse an outside principal: in piece 1, a
  principal with the `:prefix` of this kind, as today; from piece 2,
  each prefix of the registry of R-1.25.
- **R-1.17f** *The doors of a manager: `:manager-doors`.* An option of
  the key. `peer` sets it to `true` (R-1.23c). `integration` does not
  set it, so its fields, guards and doors stay equal to today's
  (R-1.23): no `paused_by`, and none of the three guards below. The
  option is in `waymark10.server.outside-principal`, because `pause`,
  `resume`, `restate`, `retire` and their fields are the expansion's
  own (R-1.20): a kind cannot declare them by hand.
  - *Who a manager is.* A manager is a person for whom
    `roles/manager?` is true: the factory domain has no owner, the
    person is that owner, or the person's member row holds the role
    `manager`. It is the role that can suspend a member
    (`server/members/suspend.clj`). There is no new role. The sentences
    that a person reads say "manager". For an agent, the rule is the
    rule of `roles/manager?` and of `server/members/suspend.clj` today:
    a delegate (an agent with `:acts-for`) is judged as its person, and
    an agent that acts for no person is not a manager here (bare
    `roles/manager?` passes such an agent, so the guards below do not
    call it bare for one). On these four doors the expanded guard
    `a-person-holds-it` comes first and refuses each agent, so the
    guards below judge only a person.
  - *`paused_by`.* Each `pause` writes `paused_by`: the id of the
    principal that paused, written as `approved_by` is written. Each
    `resume` clears it. Its label is "Paused by".
  - *`the-owner-or-a-manager`* (on `pause` and `retire`). It admits the
    `owner` of the row and a manager. Thus a manager who is not the
    owner can `pause` and `retire` the row. It refuses each other
    caller: *"Only the owner of this peer or a manager can pause or
    retire it."* No door clears it.
  - *`a-managers-pause-is-a-managers`* (on `resume`). When `paused_by`
    is set and is not the `owner`, a manager paused the row, and only a
    manager can resume it. It refuses each other caller, the owner too:
    *"A manager paused this peer. Only a manager can resume it."* Its
    remedy: *"Ask a manager to resume it."* When `paused_by` is the
    owner, the owner or a manager can resume it.
  - *`only-the-owner-restates`* (on `restate`). It admits the `owner`
    and refuses each other caller, a manager too: *"Only the owner of
    this peer can change it. A manager can pause it or retire it."*
    Thus a manager who is not the owner cannot restate the row and
    cannot change its `audience`. A manager who is not the owner also
    cannot use the peer: the owner rule (R-10.6,
    `peering.owner/admits?`) does not admit a manager.
  - *Who reads the row.* The `peer` kind declares a `:read-rule`
    (`reads-row?` in `server/peers.clj`). It shows the row to its
    owner, to a caller that acts for the owner (a delegate, a sitter
    of a seat the owner holds, an agent whose `X-Waymark-Acts-For` is
    the owner), and to a manager; it judges the first two with the
    owner rule (R-10.6, `peering.owner/admits?` and `caller-of`), so
    each member reads a peer whose `audience` is `engine`. A manager
    is judged as above: a person, or a delegate as its person, and
    never an agent that acts for no person. For each other caller the
    row is absent: not in a query, its total or its facets, and
    not-found on a get or a history. A grant that names `peer` does
    not change this. The engine's own reads (the dialer, the publish
    and pair routes, the sweep) name no caller and read each row.
  - *What a manager reads.* A manager reads each field of the row: `name`, `url`, `mount`,
    `serve`, `serve_scope`, `serve_grant`, `audience`, `owner`, `note`,
    `peer_public_key`, `own_public_key`, `own_key`, `seen_at`, `link`,
    `surface`, `surface_hash`, `surface_at`, `remote_name`, `refused`,
    `paused_by` and the fields of R-1.17. No field holds the secret:
    the private key is in a `secret` row that only the engine reads
    (R-1.15), so `own_key` shows a manager the reference and never the
    key.

- **R-1.18** With `:author :person`, a `restate` that makes the scope
  wider moves the row to `proposed`. The engine writes the difference
  to `widened_by`. A `restate` that makes the scope narrower applies at
  once and narrows the grant. A `restate` that turns `serve` on from
  off is a wider scope. The scope of a peer changes only this way: a
  peer cannot file an `approval_request` that widens its serve grant
  (R-1.25), and the guard `a-serve-scope-gives-no-ask` refuses a
  `create` or a `restate` whose `serve_scope` names `approval_request`
  with the action `create`. A peer has no use for it.
  A `*` entry in `serve_scope` or in a narrowing gives read only, as
  the help of a scope entry says: the guard `a-star-entry-reads-only`
  refuses a `create` or a `restate` whose `serve_scope` holds, and
  `a-star-narrowing-reads-only` a `restate` whose narrowing holds, an
  entry with `kind: "*"` and actions that are not empty, and
  says to name the kind for an action. A serve grant made before this
  rule from such an entry is read as read only for the `*` entry; at
  start the engine writes that sentence in `refused` of the peer row.
  `a-peer-asks-for-nothing` stays as the second wall. The other engine
  can ask for a serve scope (R-1.18b to R-1.18h), but its ask is a
  message of the peer wire and not an `approval_request`: it changes
  the serve scope at once only when it is narrower, and else only when
  a person on this engine allows it. The same wall
  for an `integration:<id>` principal is not part of this rule.
- **R-1.18p** *A peer that waits for an approve keeps its link.* A peer
  can be away. When the engine of the peer runs and has network, the
  link is up. A row that was live and goes to `proposed` because a
  wider scope waits (a wider `restate`, or the start sweep that asks
  again) keeps its serve grant. While `widened_by` is not empty and the
  row names its serve grant, the row keeps its link: the dialer polls
  it, it says `hello`, it publishes, and it answers the calls of the
  other engine. It serves only the scope of the old serve grant. The
  entries in `widened_by` are not served and are not in the
  publication until a person approves them. `approve` makes the wider
  grant and moves the row to `live`. A `restate` back within the old
  grant is the refusal: it moves the row to `live` with that scope. The
  page of the row and its `waiting_on` say in one sentence that the
  link works with the old scope and which entries wait. A row in
  `proposed` that has no serve grant (it was never approved) has no
  link. Only `paused` and `retired`, the states a person chooses, stop
  a link.
- **R-1.18a** *A peer's `url` and `mount` after the create.* A mistake
  at the create does not cost a retire and a new pairing: `restate` of
  a peer also takes `url` and `mount` (`:restates`), and is a person's
  door as before (the owner; R-10.9). The url is judged as the create
  judges it (`a-peer-url-is-https`).
  - A changed `mount` takes effect at the next discovery: on lists the
    kinds and powers the peer published, off removes them, and a scope
    entry that names them confers nothing while it is off.
  - A changed `url` on a row that holds the other engine's key keeps
    both keys, and asks for NO second proof of the address, and the
    proof route does not change. Each request and each answer between
    the two is signed, so an engine at the new address that does not
    hold the peer's key cannot answer as the peer: the signature is
    the proof. The engine dials the new url from then on. `seen_at` is
    cleared, so the link reads never until the first signed answer
    there connects it; until then `refused` says that the engine at the
    new url has not answered with the peer's key, and why when a dial
    was refused.
  - The row records when the url was changed (`url_changed_at`) and
    who changed it (`url_changed_by`).
  - A restate that sets `url` on a row that holds no key of the other
    engine, on an engine with a public address, starts the pairing by
    address of R-1.30a, as a create with `url` does.
  - A row that is `live` or `proposed`, whose link reads never and that
    holds a `refused` sentence, leads its page with that sentence: its
    summary line carries it, cut at 140 characters.
- **R-1.18b** *What this engine wants from the other engine* (decided
  2026-12-07). The owner of a peer says on the MOUNTING engine what
  access that engine needs. The peer row has the field `wants`, label
  "What this engine wants from it". The owner writes it on `create` and
  on `restate` (`:restates`). It is a list of scope entries, each with
  `kind` and `actions` only (the rule of R-8.2: no `ids`, `filter`,
  `fields` or `in_domain`). A `kind` is a kind name of the other
  engine, without the `peer~` prefix. The guard `wants-needs-mount`
  refuses a `wants` that is not empty when `mount` is off. An empty or
  absent `wants` sends no ask, and all works as before.
- **R-1.18c** *The ask on the wire.* A changed `wants`, and each run
  of the door `want` (R-1.18m) also when its list is equal to the
  stored `wants`, makes `wants_state` read `sent` and clears
  `wants_hash`. A `restate` with an unchanged `wants` sends nothing. Engine A sends the ask to engine B as one
  signed message `{wants, hash}`: the whole list, its entries in a
  fixed order, and the sha256 of its JSON. When A's row has a `url`, A
  sends it as `PUT /api/-/peers/{id}/wants`, on its minute tick, while
  B has not answered that hash or holds it for its person. When B dials
  A (A's row has no `url`), A puts it in the answer to B's long poll, as
  `wants`, the same way `rotate` travels (R-1.31), and B tells its state
  on its next long poll with `wants_hash`, `wants_state` and
  `wants_refused`. Each answer to B's long poll of A (`GET
  /api/-/peers/{id}/calls`, R-2.4) carries A's ask while A mounts and
  wants something, also when B answered its hash before, so B takes A's
  ask again at the end of each poll: within `poll-seconds` (30 seconds),
  or sooner when a call is handed over. A's minute tick sends it again
  only while it is not answered or is held. The same hash two times
  makes no second held call on B, but it does not stop a narrowing: B
  judges each ask against the `serve_scope` of that moment (R-1.18d).
- **R-1.18d** *Engine B records the ask, and never widens by itself beyond the ceiling that a person wrote.*
  B writes the list to the engine-written field `asked_scope` of its
  peer row, with `asked_at` and `asked_hash`. Then B compares the list
  with the `serve_scope` of that moment, also when its hash is equal to
  `asked_hash`:
  - *Equal:* nothing more. The state is `given`.
  - *Narrower* (each asked entry is within `serve_scope`, and `serve` is
    on with a serve grant): B applies it at once with the engine door
    `give_back`, by the engine actor, and narrows the serve grant as a
    narrower restate does (R-1.18). A peer can give back access with no
    tap. The log names the door and the engine actor. The state is
    `given`. While engine A holds a `wants`, B serves no more than A
    asks for. When B's person makes `serve_scope` wider than the ask by
    their own restate after B took it, B serves the wider scope only
    until A's ask reaches B again: A's next ask (the answer to B's next
    long poll of A, within 30 seconds, R-1.18c; or a run of A's `want`
    door) gives the extra part back with `give_back`, with no tap.
  - *Wider in any part, or `serve` is off, and not within the ceiling
    (R-1.18k):* B changes nothing. B makes
    ONE `held_call` for the owner of its peer row, and writes its id to
    `ask_hold`. Its call is `peer.restate` of that row with
    `serve: true` and `serve_scope` = the asked list. Its `shown`
    sentence says: "<peer name> asks to do this here: <the scope in
    words>. Now it may: <the current scope in words, or nothing>." The
    state is `waiting`. The person's Allow runs it exactly as written.
    A restate by the owner of the row whose `serve_scope` is exactly
    `asked_scope` is its approve, within what that person holds: the
    person is the approver, so no second `approve` is asked, and the
    row is `live` with the new serve grant. When the row was `live`
    and that person does not hold all of it, the row stays `live`
    with the `serve_scope` and the serve grant it had, so its poll and
    its publication go on, and the state is `waiting`; an Allow never
    sends a `live` row to `proposed`. Refuse leaves `serve_scope`
    as it is, and the state is `refused`.
- **R-1.18e** *A peer cannot nag, and cannot ask for an ask.* B holds at
  most one ask for each peer: a new ask withdraws the held call of the
  one before. An ask with the hash of an ask that a person refused
  (`ask_refused`) makes no new held call; `asked_scope` shows it, and
  the person can apply it with their own restate. Before B holds an
  ask, it judges the list as the guards of `serve_scope` judge it
  (`a-serve-scope-gives-no-ask`, `a-star-entry-reads-only`,
  `scope-names-real-kinds`). B does not record or hold a list that
  fails: it answers the sentence, and A writes it to `refused` on its
  row, with the state `refused`. B takes at most 6 new asks of each peer
  in an hour; it answers 429 with `Retry-After` to the seventh.
- **R-1.18f** *Engine A shows where the ask is.* A's row has the
  engine-written fields `wants_state` and `wants_hash`: `sent`,
  `waiting` (B holds it for its person), `given` (B's `serve_scope` now
  covers it), or `refused` (with B's sentence in `refused`). B tells A
  the state in its answer to the `PUT`, on its next long poll, and in
  its publication's `wants` ({wants_hash, wants_state, refused}); A
  writes it when `wants_hash` names its current ask. While
  the state is `waiting`, A sends the same ask again each minute, and
  B answers its state again.
- **R-1.18g** *The words to ask with.* To write `wants`, the owner on A
  must know B's kind names. When B's row has `serve` on, OR holds an
  `asked_scope`, B's publication carries `ask`: each kind name of B
  with its action names, and nothing else (no rows and no fields), as
  `doors.ask` does for a local principal. A's schema for `wants` reads
  the `x-options` of its `kind` from there, and B also tells the state
  of the ask in its publication (R-1.18f). With `serve` off, that
  publication is `ask` and `wants` alone, with no discovery and no
  powers. No `x-options` source reads a peer's publication, so the
  schema of `wants` takes names as typed, and B judges them (R-1.18e);
  the web UI reads `ask` from the surface that A keeps, and offers a
  picker (R-12.10).
- **R-1.18h** *What it does not change.* The approval is on engine B, by
  B's person; a ceiling is that approval, given before (R-1.18i). Engine
  A cannot approve its own access, and a tap on A
  never changes B. A local grant on a remote kind (R-8.1 to R-8.3) is a
  different thing and stays: `wants` says what B serves to A; a grant
  on A says which callers of A may use it.
- **R-1.18n** *Engine A checks the names before the tap.* When A's row
  holds a surface with an `ask` list (R-1.18g), the door `want` refuses
  an entry that names a kind that is not in that list, or an action
  that the list does not give for that kind. It refuses at once, with
  no held call, for the owner and for an agent, and a dry run gives the
  same refusal. The sentence names the kind or the action, and the
  nearest names in the list. The door does not check a `*` entry
  (R-8.3). When the row has no surface or no `ask` list, the door does
  not check, and B judges the names (R-1.18e).
- **R-1.18o** *An ask can name a power token.* An entry of `wants` can
  name a power token of B (a dotted name, such as `email.read`) in
  place of a kind. That entry has no actions.
  - *The words.* Beside `ask`, B's publication carries `ask_powers`:
    each power token of B that an ask can name, as `doors.ask.powers`
    lists them (the words of GET /api/capabilities and of the server
    rows). B leaves it out when B has no power token.
  - *Engine A.* The door `want` judges a dotted entry against
    `ask_powers` (R-1.18n). It refuses a token that is not in that
    list, and a token entry with actions. It refuses at once, with no
    held call. The sentence names the token and the nearest tokens in
    the list.
  - *Engine B.* B judges the ask first (R-1.18e). B refuses an entry
    that names a token that is not a power token of B, with a sentence
    that names the token. B also refuses a token entry with actions.
  - *The ceiling.* `ask_ceiling_all` covers kinds only. B gives a
    power with no tap only when `ask_ceiling` names its token.
    `ask_ceiling` can name a power token of B with no actions
    (`a-ceiling-names-real-kinds`). In each other case B holds the ask
    whole for the owner, as R-1.18d says. This is the strict reading: a
    ceiling of "all" that a person wrote before an ask could name a
    power does not give a power.
  - *After the tap.* When `serve_scope` names the token, the serve
    grant names it. Then B's publication lists the tools of that power
    and the token in `doors.ask.powers` (R-4.1). A grant on A can name
    `<peer>~<token>` (R-8.1), and `waymark_power` on `<peer>~<tool>`
    runs (R-7.3). A power whose approval is `person` still holds each
    call on B (R-7.4).
- **R-1.18i** *A person on B gives A a ceiling.* The peer row has
  `ask_ceiling`, "What it may give itself": a list of scope entries,
  each `kind` and `actions`, judged as `serve_scope` is
  (`a-ceiling-reads-only`, `a-ceiling-gives-no-ask`,
  `a-ceiling-names-real-kinds`). It rides the create and `restate`.
  Absent or empty, there is no ceiling. The engine-written
  `ask_ceiling_all` is on while a person has opened the ceiling whole
  (R-1.18j). The engine-written `ceiling_by` and `ceiling_at` say who
  wrote the ceiling and when: each create or `restate` that changes
  `ask_ceiling`, and each `open_ceiling` or `close_ceiling`, writes
  them. An agent's create is held for its person's tap, and the person
  whose Allow ran it wrote its ceiling. `restate` holds
  `a-person-holds-it`, so no agent writes a ceiling by restate, and no
  peer moves a peer row, whatever its serve scope names (R-1.17e).
- **R-1.18j** *Open and close.* `open_ceiling` (from `proposed`,
  `live` or `paused`, to the same state) turns `ask_ceiling_all` on: the
  ceiling is then each kind of B with each of its actions, and each kind
  B gets later. A `*` entry in an ask still reads only. Its guards are
  `a-person-holds-it` and `only-the-owner-restates`, and it is a confirm
  door: "This peer can give itself any access to the rows of this
  engine, with no tap here." `close_ceiling`, with the same states and
  guards and no confirm, turns it off.
- **R-1.18k** *An ask within the ceiling applies at once.* When the
  asked list is wider than `serve_scope`, or `serve` is off, and each
  asked entry is within the ceiling, B makes no held call. The engine
  actor moves the row by the engine door `give_itself`: `serve` on,
  `serve_scope` = the asked list, and the serve grant made by the steps
  of R-1.17b. `approved_by` is the person of `ceiling_by`. The door's
  guard `an-ask-within-the-ceiling` judges the list again, and bounds it
  by what that person holds, as their own approve is bounded (R-10.8).
  The log entry of the move says "<peer name> gave itself this scope
  under the ceiling that <person> wrote on <date>: <the entries it
  added>." `asked_scope` and the answer to A read `given`. If ANY asked
  entry is outside the ceiling, or the door refuses, the ask is held
  whole as R-1.18d says, and B serves the old scope until the tap. The
  guards and the limits of R-1.18e judge the list first. A power token
  is within the ceiling only when `ask_ceiling` names it; an open
  ceiling does not cover it (R-1.18o).
- **R-1.18l** *A narrower ceiling takes nothing back.* A `restate` that
  makes `ask_ceiling` narrower than `serve_scope`, and `close_ceiling`,
  leave `serve_scope` and the serve grant as they are: the ceiling
  limits the next ask only. To take access back, a person on B restates
  `serve_scope` (R-1.18), or A asks for less. Beside `ask`, B's
  publication carries `ceiling`: `"none"`, `"all"`, or the list, and A
  keeps it with the surface.
- **R-1.18m** *Who changes `wants`: the door `want`.* `restate` keeps
  `a-person-holds-it`, so no agent restates `wants`. The door `want`
  (from `proposed`, `live`, `paused`; to the same state) takes `wants`
  alone, with the schema of the field and its judge of mount
  (`a-want-needs-mount`, as `wants-needs-mount`, R-1.18b), and sends the ask each time it runs, also when the list is equal to the stored `wants`: it reads
  `sent`, its hash is cleared and the ask is sent again (R-1.18c). It
  changes no other field but `wants_at`, the time it sent (R-2.15). Its guard is `a-wider-want-is-the-owners`. The
  owner, a person, passes. An agent that acts for the owner (R-10.6)
  passes at once when the new list is NARROWER than or EQUAL to the
  stored `wants`: each new entry is within a stored entry of the same
  kind, its actions a subset. When any part is wider, or the stored
  `wants` is empty and the new list is not, the call is HELD for the
  owner's tap, with the sentence "Ask <peer name> for more: <what is
  new>.", and the Allow runs it exactly as written. Narrower is judged
  against the stored `wants`, not against what the other engine serves
  now. Each other caller is refused: a manager who is not the owner, an
  agent that acts for another person, and each outside principal
  (`peer:`, `integration:`).
- **R-1.19** With `:when`, a row whose `:when` field is off is born
  `live` and has no grant. Example: a peer with only the mount part.
- **R-1.20** *One home for each action.* This rule of `:flow` and
  `:decision` stays. The author does not write by hand a door, a field,
  a state or a guard that the expansion makes. The engine refuses that
  declaration. The expansion does not merge two declarations of one
  door. The parameters `:guards`, `:before-grant`, `:shown` and
  `:words` are not a second declaration of a door. They are parts of
  the key, and the key is the one home of each expanded door. Each
  parameter fills a slot that the expansion names: a guard slot
  (R-1.17a), the first step of the handler (R-1.17b), or a text
  (R-1.17c). No parameter replaces an expanded guard, step, safety
  flag, state or schema. The engine refuses a parameter that names an
  unknown door, slot, guard or field. Two parts compose and are not
  refused: the kind's own `:on-create` (R-1.17e), as with `:decision`;
  and a door of the kind's own that names an expanded guard (R-1.17d),
  because that is a use of the guard and not a second home.
- **R-1.21** **Is this pattern correct?** Yes. The `:decision` key
  shows that a lifecycle with a fixed set of states, doors and guards
  can be one key. The outside-principal lifecycle is also fixed. The
  parts that differ (the scope author and the decider) are parameters.
  The kinds keep their own parts: `rotate` with an HMAC secret, the
  receipts and the webhook fields stay with `integration`; the two
  parts, the link and the surface stay with `peer`.
- **R-1.22** **What changes in `integration`.** Its declaration
  replaces the states, the doors `approve`, `pause`, `resume`,
  `rescope` and `retire`, the fields `grant`, `scope_wanted`,
  `widened_by`, `created_by`, `allowed_by` and `approved_by`, and the
  create guards with one key:

  ```clojure
  :outside-principal
  {:prefix "integration:" :scope {:field :scope_wanted :author :law}
   :grant :grant :decider :four-eyes
   :guards {:create  {:before [speaks-for-an-outside-member]}
            :approve {:after  [speaks-for-an-outside-member]}}
   :before-grant law-wants-now
   :shown approve-shown
   :words integration-words}
  ```

  It keeps `rotate`, its fields and its receipts. It gets no peering
  field. R-1.23b gives the full entry.
- **R-1.23** **Proof that `integration` does not change.** Piece 1 adds
  a test. The test compares the normalized declaration of `integration`
  before and after the change: states, doors, guards in order, safety,
  consequences, display and schema. They must be equal. The
  integration tests run with no change. The `:deviations` of
  `integration` stay as they are.
- **R-1.23a** *The parts of `integration` in the code today*
  (`server/integrations.clj`), and the home of each after piece 1:

  | Door | Part in the code | Home after piece 1 |
  |---|---|---|
  | all | states `proposed`, `live`, `paused`, `retired`; initial `proposed`; terminal `retired` | expanded, always (R-1.17e) |
  | `create` | guard 1: `speaks-for-an-outside-member` | `:guards :create :before` |
  | `create` | guard 2: `a-person-or-their-agent-proposes`, `:hold true`; it reads the held call of kind `:integration` and refuses a principal `integration:` | expanded, always; the kind from `:kind`, the prefix from `:prefix` |
  | `create` | the `:open`, `:explain` and `:refused` texts of guard 2 | `:words :guards` |
  | `create` | birth step `born`: `created_by`, `allowed_by` | expanded birth step (R-1.17e) |
  | `create` | birth step `law-wants` (`integration-for`) | the kind's own `:on-create`, after the expanded step (R-1.17e) |
  | `create` | `:data-migrate` `law-wants` (`integration-for`) | the kind's own; the key does not touch it |
  | `create` | the create schema `person-fields` | the kind's own |
  | `approve` | from `proposed` to `live` | expanded, always |
  | `approve` | guard 1: `a-person-or-their-agent-approves`, `:hold :agents`, var `shown` | `:decider :four-eyes`; texts from `:words :guards` |
  | `approve` | what the approver sees (`approve-shown`): `name`, `system`, the name of the `server` row, `scope_wanted` | `:shown` |
  | `approve` | guard 2: `the-creator-does-not-decide` (`not-the-field :created_by`) | `:decider :four-eyes`; `:explain` from `:words :guards`, `:open` the default |
  | `approve` | guard 3: `speaks-for-an-outside-member` | `:guards :approve :after` |
  | `approve` | `:touches` grant `create`, `accept`, `revoke` | `:grant` |
  | `approve` | safety: idempotent, not reversible, no confirm | expanded, always |
  | `approve` | `:one-way` "The approve mints the grant this integration wears; ..." | `:words :doors :approve :one-way` |
  | `approve` | display: "Approve", `:primary`, order 1, description | `:words :doors :approve :display` |
  | `approve` | handler step 1: `law-wants` when `ctx` has `:rdefs` | `:before-grant` (R-1.17b step 1) |
  | `approve` | handler step 2: make the grant, audience `integration:<id>`, scope `merge-scope` of `scope_wanted` | `:prefix`, `:scope :field` (step 2) |
  | `approve` | handler step 3: accept as `engine-actor` (`waymark10-integrations`, "Integrations") | expanded (step 3); the actor from `:words :actor` |
  | `approve` | handler step 4: revoke the old grant when `offered` or `accepted` | `:grant` (step 4) |
  | `approve` | handler step 5: remove `widened_by`; write `grant` and `approved_by` | `:grant` (step 5) |
  | `pause` | from `live` to `paused`; guard `a-person-holds-it`; safety idempotent, reversible, no confirm | expanded, always |
  | `pause` | display: "Pause", order 2, description | `:words :doors :pause :display` |
  | `resume` | from `paused` to `live`; guard `a-person-holds-it`; safety idempotent, reversible, no confirm | expanded, always |
  | `resume` | display: "Resume", order 3 | `:words :doors :resume :display` |
  | all | the texts of `a-person-holds-it` | `:words :guards` |
  | `rescope` | from `live`, `paused` to `proposed`; input `widened_by`; waives `:edit-shape`; guard `the-engine-asks-again` (hidden); handler `note-the-widening`; safety idempotent, not reversible, no confirm | `:scope :author :law` |
  | `rescope` | the `:explain` of `the-engine-asks-again`; `:one-way`; display "Ask again", order 8 | `:words` |
  | `rescope` | the walk at boot (`widened`, `rescope!`) | the kind's own, because it reads the law; it acts as the actor of `:words :actor` |
  | `retire` | from `proposed`, `live`, `paused` to `retired`; guard `a-person-holds-it`; safety idempotent, not reversible, confirm | expanded, always |
  | `retire` | `:consequence` "This integration stops for good: ..."; display "Retire", `:danger`, order 9 | `:words :doors :retire` |
  | `rotate` | the whole door, with the guard `a-person-holds-it` | the kind's own; the guard from `(op/guard integration-words :a-person-holds-it)` (R-1.17d) |
  | fields | `grant`, `scope_wanted`, `widened_by`, `created_by`, `allowed_by`, `approved_by`: schema and place | expanded (R-1.17c) |
  | fields | the label and help of each of these six fields | `:words :fields` |
  | principal | `principal-prefix`, `principal-id`, `principal`, `integration-principal?` | `:prefix`; the functions are in `waymark10.server.outside-principal`, and `integrations.clj` keeps its public names as calls to them |

  No line stays without a home.
- **R-1.23b** *The full entry of `integration`.* The texts are the
  texts of the code today, word for word, so the normalized declaration
  is equal (R-1.23).

  ```clojure
  (def ^:private integration-words
    {:noun "integration"
     :actor {:id "waymark10-integrations" :display "Integrations"}
     :guards
     {:a-person-holds-it
      {:open "No door changes who the caller is: ask a person of the house."
       :explain "An integration is a person's to approve, pause, resume, rotate and retire; no agent and no integration moves one."}
      :a-person-or-their-agent-proposes
      {:open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
       :explain "An integration is proposed by a person, or by an agent for its person's tap; the call is held for that person."
       :refused "An integration is a person's to propose; an agent that acts for no person, and an integration, cannot propose one."}
      :a-person-or-their-agent-approves
      {:open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
       :explain "An integration is approved by a person, or by an agent for its person's tap. {shown}"
       :refused "An integration is a person's to approve; an agent that acts for no person, and an integration, cannot approve one."}
      :the-creator-does-not-decide
      {:explain "The person who proposed this integration cannot be the one who approves it; another person decides."}
      :the-engine-asks-again
      {:explain "The engine sends an integration back to proposed at boot, when the law asks more of it than its grant admits; nobody does by hand."}}
     :doors
     {:approve {:display {:label "Approve" :style :primary :order 1
                          :description "Let this integration act, as itself, with the scope the law asks of it"}
                :one-way "The approve mints the grant this integration wears; the way back is pause, or retire."}
      :pause   {:display {:label "Pause" :order 2
                          :description "Stop applying what it sends, and stop its calls, until resume"}}
      :resume  {:display {:label "Resume" :order 3}}
      :rescope {:display {:label "Ask again" :order 8}
                :one-way "What it sends is kept, not applied, until a person approves it again."}
      :retire  {:display {:label "Retire" :style :danger :order 9}
                :consequence "This integration stops for good: nothing it sends is applied and nothing calls it again."}}
     :fields
     {:grant        {:label "The grant it wears"
                     :help "Minted when a person approves it, to integration:<id>. Engine-written."}
      :scope_wanted {:label "What the law asks of it"
                     :help "Every door the law has it run and every power its effects call; the scope its grant is minted with. Engine-written."}
      :widened_by   {:label "What it asks anew"
                     :help "What the law asks of it that the grant it wears does not admit: a deploy widened its scope and sent it back to proposed, until a person approves it again. Engine-written."}
      :created_by   {:label "Proposed by"
                     :help "Who made the row, a person or the agent that proposed it; that one cannot approve it. Engine-written."}
      :allowed_by   {:label "Allowed by"
                     :help "The person whose tap ran an agent's held proposal. Engine-written."}
      :approved_by  {:label "Approved by"
                     :help "The person whose tap minted its grant. Engine-written."}}})

  (defn- law-wants-now [row ctx]
    (if-some [rdefs (:rdefs ctx)]
      (update row :data #(law-wants (rdefs) % ctx))
      row))

  ;; in (defresource integration {...}), in place of the states, the
  ;; doors approve, pause, resume, rescope and retire, the six fields,
  ;; :create-guards and :on-create:
  :outside-principal
  {:prefix "integration:"
   :scope {:field :scope_wanted :author :law}
   :grant :grant
   :decider :four-eyes
   :guards {:create  {:before [speaks-for-an-outside-member]}
            :approve {:after  [speaks-for-an-outside-member]}}
   :before-grant law-wants-now
   :shown approve-shown
   :words integration-words}
  ```

  `integration-for` composes `law-wants` after the expanded birth
  step: `(fn [row ctx] (update ((:on-create integration) row ctx)
  :data #(law-wants rdefs % ctx)))`. Its `:data-migrate` does not
  change. `engine-actor` is made from `(:actor integration-words)`.
- **R-1.23c** *The entry of `peer`.* It has no `:before-grant`: a
  person writes `serve_scope`, so there is nothing to read again before
  the grant. Its `:guards` hold the name rule and the limits of R-10.7.
  It sets `:manager-doors` (R-1.17f, R-10.9). The guard
  `serve-scope-within-owner` is part of `:decider :owner-bounded`
  (R-10.8), so it is expanded and is not in `:guards`. The kind declares `serve` and `serve_scope` in its
  own schema and create schema. Its own doors are `restore` (R-1.9),
  the pairing and `rotate` (§ 1.5).

  ```clojure
  (def ^:private peer-words
    {:noun "peer"
     :actor {:id "waymark10-peers" :display "Peers"}
     :guards
     {:a-person-holds-it
      {:open "No door changes who the caller is: ask a person of the house."
       :explain "A peer is a person's to approve, pause, resume, restate, rotate, retire and restore; no agent and no peer moves one."}
      :a-person-or-their-agent-proposes
      {:open "No door clears this one. An agent's proposal waits as a held_call for its person's tap, and the person's Allow runs it exactly as written."
       :explain "A peer is proposed by a person, or by an agent for its person's tap; the call is held for that person."
       :refused "A peer is a person's to propose; an agent that acts for no person, and a peer, cannot propose one."}
      :a-person-or-their-agent-approves
      {:open "No door clears this one. An agent's approve waits as a held_call for its person's tap, and the person's Allow runs it as the person, judged as that person's own approve."
       :explain "A peer is approved by a person, or by an agent for its person's tap. {shown}"
       :refused "A peer is a person's to approve; an agent that acts for no person, and a peer, cannot approve one."}
      :serve-scope-within-owner
      {:explain "The serve scope of this peer is wider than the grant of its owner; the owner cannot give more than the owner holds."
       :open "Make serve_scope narrower with restate, or ask an administrator to approve a peer with the audience engine."}}
     :doors
     {:approve {:display {:label "Approve" :style :primary :order 1
                          :description "Let the other engine act on this engine as this peer, with its serve scope"}
                :one-way "The approve makes the serve grant this peer wears; the way back is pause, or retire."}
      :pause   {:display {:label "Pause" :order 2
                          :description "Refuse its requests and stop the calls to it, until resume"}}
      :resume  {:display {:label "Resume" :order 3}}
      :restate {:display {:label "Restate" :order 4}}
      :retire  {:display {:label "Retire" :style :danger :order 9}
                :consequence "No request signed by this peer's key is accepted, its kinds and powers leave each discovery on this engine, and each scope entry that names them confers nothing until it is restored."}}
     :fields
     {:serve_grant  {:label "The serve grant"
                     :help "Made when a person approves it, to peer:<id>, from serve_scope. Engine-written."}
      :widened_by   {:label "What it asks anew"
                     :help "What a restate added to serve_scope that the serve grant does not admit; it waits for a new approve. Engine-written."}
      :created_by   {:label "Proposed by"
                     :help "Who made the row, a person or the agent that proposed it. Engine-written."}
      :allowed_by   {:label "Allowed by"
                     :help "The person whose tap ran an agent's held proposal. Engine-written."}
      :approved_by  {:label "Approved by"
                     :help "The person whose tap made its serve grant. Engine-written."}
      :paused_by    {:label "Paused by"
                     :help "Who paused it. When a manager who is not the owner paused it, only a manager can resume it. Engine-written."}}})

  (defn- peer-approve-shown [row _ctx]
    ;; "Approve peer <name> (<url>, or no url): it acts on this engine
    ;;  as peer:<id>, with <serve_scope>." One `serve` off: "with no
    ;;  serve part".
    ...)

  :outside-principal
  {:prefix "peer:"
   :scope {:field :serve_scope :author :person}
   :grant :serve_grant
   :when :serve
   :decider :owner-bounded
   :manager-doors true
   :guards {:create  {:after [:peer-name-is-free
                              :peer-limit-for-the-member
                              :peer-limit-for-the-engine]}
            :restate {:after [:peer-name-is-free
                              :peer-limit-for-the-engine]}}
   :shown peer-approve-shown
   :words peer-words}
  ```
- **R-1.23d** *One key holds these parts.* Each line of R-1.23a has a
  home in the key, in its parameters or in the kind's own parts. The
  entry of `peer` uses the same parameters. Thus the answer to D-13
  stays (c), and this section does not send D-13 back.

### 1.4 The principal `peer:<id>`

- **R-1.24** The principal of a peer is `peer:<id>`, type `:agent`,
  with no `acts-for` (D-12). The peer does not act as a person. A search
  on 2026-12-05 found the places that read the type of a principal.
  They are in these 41 files under `waymark10/src/waymark10/`:
  `client`, `effect`, `guards`, `usability`, `verdict`, `test/packs`,
  and under `server/`: `amendment_policy`, `amendment_revert`,
  `amendments`, `attachments`, `definitions`, `delegation`, `goals`,
  `grants`, `held_calls`, `integrations`, `invitations`,
  `invoke/births`, `invoke/rows`, `jobs`, `mcp_servers`, `members`,
  `members/notify`, `members/suspend`, `mirror`, `oidc_rp`, `patch`,
  `promises`, `quests`, `remedy_takers`, `roles`, `router`,
  `runner_links`, `scheduled`, `schedules`, `seats/guards`, `secrets`,
  `teams`, `walks`, `wants`, `webhooks`. Each of these lines branches on
  `:system`, `:agent` or `:human`. An `:agent` with no `acts-for` gets
  the narrow branch in each. Thus none of them changes. The search was
  a pattern search. Piece 2 checks each line again. *Checked* on
  2026-12-07, line by line: each gives `peer:<id>` the narrow branch or
  leaves it to its grant, as a seat's own principal. The test
  `a-bare-peer-gets-the-narrow-branch` pins the answer.
- **R-1.25** These lines read the id prefix of an outside principal:
  - `server/integrations.clj`: `principal-prefix`, `principal-id`,
    `principal` and `integration-principal?`. They move to the expansion
    of R-1.17. A new function, `outside-principal?`, reads the registry
    of prefixes. *Changes.*
  - `server/integrations.clj`: the guards
    `a-person-or-their-agent-proposes` and
    `a-person-or-their-agent-approves` use `outside-principal?`. Thus a
    peer cannot propose or approve an integration or a peer. *Changes.*
  - `server/grants/peer_ask.clj`: the create guard of
    `approval_request`, `a-peer-asks-for-nothing`, refuses an `approval_request` from a `peer:<id>` principal, with a
    `grant_id` (its serve grant) and with none (which would mint it a
    new grant). The owner of the peer changes the serve scope with
    `restate` (R-1.18). It reads the literal `"peer:"`, because
    `outside-principal?` lives in a namespace that requires `grants`.
    An agent of a member still files an anchored ask.
    The ask of R-1.18c is not an `approval_request`: it is a message
    of the peer wire, for the serve scope of the peer's own row only,
    and only a person's tap on the serving engine makes it law. Thus
    `a-peer-asks-for-nothing` and R-1.18c do not contradict.
  - *Two rules side by side, on purpose* (decided 2026-12-06). An
    `integration:<id>` principal files an `approval_request` that the
    engine anchors to its own grant, as before, and a person decides
    each time. A `peer:<id>` principal files none. The reason: the
    scope of a peer changes only by a `restate` of its owner (R-1.18),
    while an integration keeps the ask door, and its owner has
    `rescope` also. Thus `a-peer-asks-for-nothing` reads only the
    `peer:` prefix, and the test
    `an-integration-files-an-ask-for-its-own-grant` keeps the
    integration's door open.
  - `server/integrations.clj`: the guard `not-the-integration` keeps
    `integration-principal?`. Receipts are for integrations only.
  - `server/mirror.clj`, `stale-caller?`: it keeps the literal
    `"integration:"`. A peer does not report outside events.
  - `scenario.clj`: it keeps `"integration:"` for scenario events.
  - *The size:* about six lines change, all in one file. Two files stay
    as they are and get a test each. `mcp/act.clj` has a
    `:principal-prefix` option with another meaning (the prefix of the
    connector). It does not change.
- **R-1.26** The log records the peer as the actor. It records the
  local caller that the peer acted for in `peer_caller` (R-9.2).

### 1.5 Keys and the pairing

- **R-1.27** Each engine makes its own Ed25519 key pair for each peer
  row, at `create`. The private key goes into a new `secret` row. It
  never leaves that row. Each engine gives its public key to the other
  engine. No person copies a key by hand.
- **R-1.28** *Two ways to pair* (decided 2026-12-06). When each engine
  has a public address (`WAYMARK10_PUBLIC_URL`), a person on each writes
  the address of the other, and the engines pair BY ADDRESS (R-1.30a to
  R-1.30c): no code, and for most rows no approve. A code that a person
  copies by hand stays only for an engine with no public address, and
  for a create with no `url`: there, the `create` of a peer with no
  `pairing_code` answers a pairing code. The code holds the URL of
  this engine, the peer id, `own_public_key`, a nonce and an expiry of
  15 minutes. The code is one string, base64url. The code is a secret
  until it expires: the engine shows it one time.
- **R-1.29** *Pairing by code.* The other engine creates its own peer row with the code in
  the input `pairing_code`. It then sends `POST /api/-/peers/{id}/pair`
  to the URL in the code. The body holds the nonce and its own public
  key. Its own key signs the request. The first engine checks the
  nonce and the expiry, then writes `peer_public_key`. The pairing is
  then complete on the two sides. A nonce works one time.
- **R-1.30** When the engine that made the code cannot be reached (the
  laptop behind a home router), the other engine shows its own code. The
  person gives that code to the first engine with the door `pair`.
  *A pairing that stopped.* The nonce of a code is not kept to mend a
  code that did not complete. One rule in its place: a row that is not
  paired (no `paired_at`), not retired, and has a `url` pairs by address
  (R-1.30a), whatever it holds from that code (`peer_public_key`,
  `remote_id`). It says hello and matches a hello as each row that pairs
  by address does, and when that pairing completes, the key and row id
  it proved replace what the code gave. So a pairing that stopped is
  mended the same way on each engine: the owner writes the address of
  the other engine on the row with `restate` (R-1.18a), and the 24 hours
  of R-1.30b count from that restate. A create whose code did not
  complete and that names a url, on an engine with an address, says
  hello from its create. While such a row waits, `refused` names the
  two ways forward: write the address of this engine (its own url) on
  the row of the other engine, or give the code of this row to the
  other engine with `pair`. A row that is paired sends no hello and
  keeps its key; a restate of its url asks no new proof (R-1.18a).
- **R-1.30a** *Pairing by address: the exchange.* A person on each
  engine creates one peer with `url` (the address of the other engine)
  and no `pairing_code`, in either order. The row keeps `greet_until`,
  24 hours after its create, and `own_url`, the address of this engine
  for the person on the other engine to write there (R-12.9), and
  `refused` says what it waits for.
  1. While the row is not paired, not retired and within its 24 hours,
     the engine POSTs a hello to `{url}/api/-/peers/greet` each minute,
     the first on the minute tick after the create:
     `{address, peer, public_key, nonce, signature}` — its own address,
     the row's id, the row's public key and a fresh nonce, signed by the
     row's key over
     `waymark-peer-hello\n{address}\n{peer}\n{public_key}\n{nonce}`.
  2. The engine that gets it looks for ONE peer row of its own that is
     not retired, not paired, within its 24 hours, and whose `url` is
     the hello's address, compared by scheme, host and port. No such
     row, more than one, a hello its own key does not sign, or an engine
     with no public address: one fixed refusal, 403 "This engine
     expects no pairing from that address.", which does not say which.
     It makes no row and stores nothing.
  3. With one row, it POSTs `{peer, nonce, address}` (the hello's row
     id, a fresh nonce, its own address) to `{url}/api/-/peers/proof`,
     where `url` is THAT ROW'S, never an address from the hello. The
     engine there answers, for its row `peer` that waits for a hello
     from `address`, `{public_key, signature}`, signed over
     `waymark-peer-proof\n{nonce}\n{its address}\n{the asker's address}`;
     for any other, 404. The key must be the key in the hello.
  4. When the proof holds, it writes the key and the other row's id
     through the hidden door `paired`, with `paired_by: address` (and
     `paired_at`, when), and answers the hello with
     `{peer, public_key, signature}` for its own row, signed over
     `waymark-peer-welcome\n{hello nonce}\n{greeter's address}\n{its address}\n{peer}`.
     The engine that said hello checks that signature and writes the
     same. That answer came on the connection to the url its own person
     wrote, so the certificate proves it.
     When that answer is lost (a timeout, a dropped connection), the
     engine that said hello is not paired and says hello again. The
     engine that gets it also matches ONE row, not retired, with
     `paired_by: address`, whose `peer_public_key` and `remote_id` are
     the hello's key and row id and whose `url` is the hello's address.
     It checks the hello's signature with the key that row holds: when
     it is good, it answers again as above, signed, with only its row's
     public key and id, and makes no proof call and no write; when it is
     not, the one fixed refusal. These hellos count against the rate
     limit of R-1.30b as each other hello does.
  5. Each call goes to a row's url: https with the certificate checked,
     or http only for localhost and 127.0.0.1 (`a-peer-url-is-https`);
     no redirect; 5 seconds; an answer of at most 64 KB.
- **R-1.30b** *Pairing by address: the rules.*
  - `greet` and `proof` take calls with no credential. `greet` writes
    nothing unless one row expects that address. The two routes take 10
    calls a minute from one source address and 60 a minute in all, on
    each engine; a call above either limit is refused with 429.
  - The source address is the call's own address, unless that address
    is a proxy the setting `WAYMARK10_TRUSTED_PROXIES` names (addresses
    or CIDR ranges, split by commas; empty by default). Then the source
    is the last address in `X-Forwarded-For` that the setting does not
    name. When the call's own address is not named, `X-Forwarded-For`
    is not read. With the setting empty nothing reads the header.
  - The 5 seconds of a call in the exchange cover the whole call, the
    headers and the body; a body that arrives later ends the call at the
    limit. The answer is still read to at most 64 KB.
  - The proof call goes only to a url that a person of this engine wrote
    on a row. A hello cannot make this engine call an address that no
    person chose.
  - An engine with no public address cannot pair by address. A create
    there answers a code as R-1.28 says, and the code path does not
    change. A create with no `url` and no code answers a code too.
  - While a row waits, `refused` says what it waits for, in a sentence:
    the other engine does not expect this engine yet (and the url to
    write there); the other engine did not answer; the proof gave a
    different key, or none; the 24 hours ended. After the 24 hours the
    row sends no more hellos: a person retires it and makes a new one.
- **R-1.30c** *Pairing by address: the serve grant.* A peer row is made
  by a person, or by the proposal of an agent that a person allowed. For
  a row paired by address, that create is the approval: the person
  agreed that the engine at that url gets `serve_scope`. When the
  pairing completes and `serve` is on, the engine moves the row through
  the hidden door `admitted`: it makes the serve grant with no approve
  step, offered and accepted by the engine (a handler never writes as a
  person), and writes
  `approved_by` as the person who allowed the row, else its owner. The
  owner-bounded wall (R-10.8) bounds it as it bounds that person's own
  approve. These keep the approve step: a peer with audience `engine`
  that a person who is not a manager made (R-10.9); a row paired by
  code; a row made with a code, or with no `url`, and paired by address
  later (R-1.30); a restate that adds to `serve_scope` (`widened_by`).
  The create is the approval only for a row that a person made or
  allowed with that `url` on it: the engine marks it `create_approves`,
  and a restate that writes a new url clears the mark. When the pairing
  completes, each engine does at once what it does after an approve: the
  engine that serves, its serve grant made, sends its publication to the
  other (R-4.7), and sends it again each quarter second for up to 5
  seconds while the other does not take it, since the two engines pair
  one after the other; what is still not taken, the minute's sweep sends.
  The order of the two creates does not matter. A row with `mount` on
  and `serve` off needs no approve: it is `live` when it is paired.
- **R-1.30d** *A code with no url.* An engine with no public address
  (no `WAYMARK10_PUBLIC_URL`) makes a code that carries no url, and its
  answer says so in `url_note`: the person on the other engine must
  write this engine's url. A create whose code carries no url and whose
  form has no `url` cannot tell the key; its answer says so in `then`,
  and `refused` holds the same sentence, with the two ways forward:
  write the other engine's url with `restate` (R-1.18a), or give this
  row's own code to the other engine with `pair`.
- **R-1.31** *`rotate`.* The door makes a new key pair on this engine.
  The sequence:
  1. Engine A makes the new pair. It keeps the old private key as
     `previous_key`.
  2. Engine A sends `PUT /api/-/peers/{id}/key`. The old key signs the
     request. The body holds the new public key and a signature of the
     nonce by the new key.
  3. Engine B checks the two signatures. It writes the new key as
     `peer_public_key` and keeps the old key as `previous_peer_key`.
  4. Engine A signs with the new key from then on.
  5. Engine B accepts the old key for 24 hours, then deletes it.

  The new key waits on the row as pending (its private half in a secret
  row, as `own_key`'s), and the old key signs until engine B takes it.
  The rotate message is the same in the two cases; only the way it
  travels differs:
  - A row with `url`: engine A sends the `PUT` of step 2. If engine B is
    away, a sweep sends it again each 5 minutes.
  - A row with no `url` (engine A cannot dial engine B): the message
    waits on the row. Engine A puts it in its answer to engine B's next
    long poll (`GET /api/-/peers/{id}/calls`), as `rotate`:
    {public_key, nonce, proof, signature}, where `signature` is the old
    key's over `waymark-rotate\n{public_key}\n{nonce}`. Engine B checks it
    with the old key, writes the new key as in step 3, and confirms in
    its next long poll with `rotated={nonce}`.

  When engine B takes the key (the `PUT` answers 2xx, or the confirm
  arrives), the new key becomes `own_key` and the old one `previous_key`.
  In the two cases engine B accepts the old key and the new key until
  then, and for the 24 hours of `previous_peer_key_until` after. After 7
  days with no answer, the row drops the pending key, keeps the old key,
  and records the sentence in `refused`; a person pairs again or rotates
  again. A second `rotate` while one is pending is refused with a
  sentence. `rotate` needs no step by a person on engine B.

### 1.6 The setup

- **R-1.32** *One direction* (the hosted engine mounts the laptop), when
  each engine has a public address:
  1. On the hosted engine, the member creates
     `peer {name: "laptop", url, mount: on, serve: off}`.
  2. On the laptop, the person creates
     `peer {name: "hosted", url, mount: off, serve: on, serve_scope}`.
     Within a minute the two engines pair by address (R-1.30a), the
     laptop makes the serve grant (R-1.30c), and the laptop dials. The
     kinds of the laptop appear on the hosted engine.

  When the laptop has no public address, step 1 names no `url` and
  answers a pairing code; step 2 carries it in `pairing_code`, the
  person approves the serve part, and the pairing completes by code
  (R-1.29).

  The short way, with an ask (R-1.18b): on the laptop the person
  creates `peer {name: "hosted", url, mount: off, serve: off}`, with no
  scope; on the hosted engine the member writes `wants` on its row. The
  laptop holds the ask for its person, and one Allow there makes the
  serve grant (R-1.18d).

  The owner and the principals that act for the owner can then use the
  remote kinds. A scoped agent of the owner asks for the remote kinds in
  its grant (§ 8), as for any kind.
- **R-1.33** *Two directions.* The same two steps, with `mount: on` and
  `serve: on` on the two rows. Each person approves the serve part on
  their own engine. On a one-person laptop, the agent of the person
  proposes and the person approves.
- **R-1.34** The first revision had five steps (its R-1.16). Two steps
  now do the same work, because the pairing code carries the keys and
  the ids.

## 2. The wire (B)

The link has two modes. Each mode uses the signed request of
spec-relay.md § 2 with the key of the peer row.

- **R-2.1** `authenticate!` becomes general. It is not copied. The
  signature check takes the row (`{:state :data {:peer_public_key
  :previous_peer_key}}`) and the request. `routes.relays` and
  `routes.peers` each find their row and call it. The sentences of relay
  R-2.5 stay, with *peer* for *relay*. Each signed request writes
  `seen_at`.
- **R-2.2** `GET /api/-/peers/{id}/hello` answers `{"peer": <name>,
  "seen_at": <instant>, "protocol": 1, "clock": <instant>}`.
- **R-2.3** `PUT /api/-/peers/{id}/surface` publishes the surface of
  the serving engine (§ 4).
- **R-2.4** *Poll mode.* The serving engine dials, and the mounting
  engine has no `url` for it. The serving engine long-polls
  `GET /api/-/peers/{id}/calls?wait=<seconds>`, at most 30 seconds, as
  relay R-4.3. The serving engine waits 10 seconds more for the answer
  than the wait it asks for. Thus a poll with no call gets its empty
  answer, and the request does not time out. When a poll gets an
  answer, the sentence of an earlier failed poll goes from `refused`.
  Each call is one engine request:

  ```json
  {"id": "<call id>",
   "type": "request",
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

  `path` is the path of the serving engine. The local engine removed
  its mount (§ 6). `body` is the request body as a UTF-8 string, or
  null. `headers` has only the names in R-2.6. `type` is always
  `request` in protocol 1. Each other value is reserved (R-13.6).
  Each call the serving engine takes is answered, or answered with an
  error, within its own limit; what it could not answer it says on its
  own row (R-2.17).

  The mounting engine counts, in memory and per process, what the long
  poll of each peer carries, and writes it on the peer's row at most
  each 10 seconds: `calls_offered` (calls forwarded onto the queue),
  `calls_handed` (calls a poll's answer carried), `calls_answered`
  (answers that landed, R-2.5) and `calls_returned` (below), each with
  the time of its last one in `<count>_at`, and `polls_open`, the polls
  of the peer that wait in that process. Beside them `served_by` is a
  short random id of the process and `served_since` its start: a
  restart starts the counts at zero, and two processes that answer for
  one address show as two ids in turn. The poll's answer carries
  `served_by` too, and the serving engine writes the last one it read
  in `polled` on its own row, so its person sees whether its polls land
  on one process or more.

  The mounting engine also counts each request to
  `GET /api/-/peers/{id}/calls` whose id names a peer row, in the same
  memory, and writes the counts on the row in the same way:
  `polls_received` when the request comes, before the engine checks its
  signature, and `polls_failed` when the answer has a status other than
  200. Each has the time of its last one in `<count>_at`. `poll_failure`
  is one sentence: the status and the reason of the last refused poll.
  It does not hold a header, a signature, a key or a body. Thus the
  person sees if the polls do not come, or if they come and fail. A
  request whose id names no peer row is not counted. A peer does not
  read these fields (R-4.2).

  A poll whose client is gone hands nothing. It stops waiting within a
  second of the client leaving, and calls it took once the client was
  gone go back to the head of the queue, in their order, while their
  callers still wait, for the next poll; each is counted in
  `calls_returned`. The answer is written through the poll's channel,
  and its calls are held until the write takes it: when the client
  closes before the answer is written, or the write fails, they go back
  the same way, counted in `calls_returned` and not in `calls_handed`.
- **R-2.5** `POST /api/-/peers/{id}/calls/{call}` with `{"status",
  "headers", "body"}` gives the answer to the caller that waits. It
  answers `{"id", "landed"}`. The first answer wins (relay R-4.4).
- **R-2.6** Headers cross by an allow list, in the two directions. To
  the serving engine: `content-type`, `accept`, `if-match`,
  `if-none-match`, `idempotency-key`, `waymark-acknowledge`,
  `waymark-confirm`, `prefer`. Back: `content-type`, `etag`,
  `location`, `link`, `retry-after`, `waymark-*`. Never
  `authorization`, `cookie`, `set-cookie`, `x-waymark-grant` or
  `x-waymark-as`. Credentials and sessions do not cross.
- **R-2.7** The serving engine runs each call through its own router,
  in memory, as `peer:<id>` with the serve grant. It runs at most 8
  calls at the same time. The other calls wait in its memory.
- **R-2.8** The queue is `relay_calls.clj` with no change, with the
  peer id as the key. `published-tools` stays the relay's. A new
  namespace, `peer_calls.clj`, holds the forward, the limits, the
  rewrite and the problems of § 9.
- **R-2.9** Limits:
  - The local engine waits at most **30 seconds** for an answer. Then
    it calls `forget!` and answers `peer-timeout` (§ 9).
  - The local engine refuses a request body over **1 MiB** with 413.
  - The serving engine does not send an answer body over **4 MiB**. It
    sends a 502 problem, `peer-answer-too-large`, with the size.
  - At most **256** calls wait for each peer. The local engine refuses
    the next call at once with 503 `peer-busy` and `Retry-After: 5`.
- **R-2.10** When the other engine is away (not seen in one minute) or
  never connected, the local engine refuses a forward at once with 503
  `peer-away`. The problem names the peer and `seen_at`.
- **R-2.11** *The dialer.* The engine with the `url` runs one loop for
  each live peer row. It calls `hello`, publishes when its serve part
  is on, then polls. On a 401 it records the sentence in `refused` and
  waits 5, 10, 30, then 60 seconds. On a network failure it does the
  same. A paused or retired row stops its loop. A row in `proposed`
  that keeps its link (R-1.18p) has a loop too, and it has one again
  after the engine starts.
- **R-2.12** *Direct mode.* The mounting engine has the `url` of the
  serving engine. It sends each request directly, signed, to
  `POST /api/-/peers/{id}/forward` on the serving engine. The body is
  the call of R-2.4 without `id`. The answer is the answer of R-2.5.
  The limits of R-2.9 apply.
- **R-2.13** The mode follows from the `url` fields. The local engine
  forwards in direct mode when it has the `url`. It forwards in poll
  mode when only the serving engine has a `url`. The two modes give the
  same answer to the caller.
- **R-2.14** *A peer that polls and does not answer.* In poll mode,
  when the last 3 calls forwarded to a peer all timed out (the 30
  seconds of R-2.9) while its polls still arrive (a peer not heard from
  is refused as away, R-2.10), the mounting engine writes
  `unanswered_since`, the time the first of the three was sent, and in
  `refused`: "<name> polls this engine but does not answer the calls it
  is given: " and which case it is: "the last 3 calls were put on the
  queue and no poll took them.", "the last 3 calls were handed to its
  poll and not answered; it may run an older version.", or "of the last
  3 calls, <h> were handed to its poll and not answered, and the rest
  were put on the queue and no poll took them." Its `link` reads
  `unanswering` while `unanswered_since` is set. One answered call
  clears both. Calls are still forwarded: only an answered call can
  clear it. The count is kept in memory; a restart starts it again, and
  the row keeps what it says until a call is answered.
- **R-2.15** *An ask that is not answered.* `want`, and a `restate`
  that changes `wants`, write `wants_at`. On each poll of the peer, a
  `wants` that has read `sent` for more than 10 minutes writes in
  `refused`: "<name> has not answered what this engine asked of it; it
  may run an older version." It does not replace the sentence of
  R-2.14. When `wants_state` leaves `sent`, the sentence goes.
- **R-2.16** *Versions.* When the poll or the ask needs a newer
  protocol than the peer published (R-4.1), the sentences of R-2.14 and
  R-2.15 say so in place of "it may run an older version". Today the
  long poll, its `rotate` and `wants` keys, and the ask all run at
  protocol 1, the only protocol a publication is taken at, so the
  sentences name the version alone. A peer's polls are never refused
  for its version. An engine that does not know `rotate` or `wants`
  ignores them: its poll reads `calls` alone and answers each call
  (found on 2026-12-07; the answer of `GET /api/-/peers/{id}/calls`
  only gained keys, and the answer of a call kept its shape).
- **R-2.17** *A call the serving engine took and could not answer.* In
  poll mode, each call the serving engine takes from its poll is run,
  and its answer posted, within the 30 seconds of R-2.9, reckoned on a
  monotonic clock: a machine that sleeps and wakes moves no deadline.
  A call that fails, or runs past its share of them, is answered with a
  502 `peer-call-failed` in its place; a post that hangs is let go at
  the limit, and each try opens a new connection. One call that fails
  does not stop the next, and no restart is needed. When it cannot run
  the call or cannot post its answer, the serving engine writes in
  `refused` on its own row for the other engine: "This engine took a
  call from <name> and could not answer it: <the cause, cut at 200
  characters>", then the time in parentheses. The next answered call
  clears it, and no other sentence. This is the other side of R-2.14,
  where the cause is known (found on 2026-12-07: a laptop that slept
  and woke answered no call until it was restarted).

## 3. Names (C)

D-1 chooses `~`, with the peer name first. This table shows each place
where a kind name goes:

| Where | Today | A remote kind |
|---|---|---|
| Kind name | `[a-z][a-z0-9_]*` (`declaration.clj`) | `laptop~ticket` |
| Collection href | `/api/{plural}` | `/api/-/via/laptop/tickets` (§ 6) |
| Schema href | `/api/schemas/{kind}` | `/api/-/via/laptop/schemas/ticket` |
| Scope entry `kind` | a kind, `*`, or a dotted power | `laptop~ticket` |
| Scope entry `actions` | the action names of the remote engine | `["complete"]` |
| `x-ref` / ref string | `ticket:<id>` | `laptop~ticket:<id>` (§ 14.2) |
| Filter keys | field names | the field names of the remote engine |
| Saved views | `?view=` tokens | stored queries on the local engine (§ 14.3) |
| Power token | `email.read` | `laptop~email.read` |
| Power tool | `emila__read` (split at the first `__`) | `laptop~emila__read` |
| Domain | `[a-z][a-z0-9_]*` | `laptop~household` |

- **R-3.1** A remote kind name is `<peer>~<remote kind>`. A remote
  power token is `<peer>~<token>`. A remote power tool is
  `<peer>~<tool>`. A remote domain is `<peer>~<domain>`. A remote
  decision kind uses its remote kind name.
- **R-3.2** A remote row keeps its remote id. The local engine finds it
  by the pair (remote kind name, id). A ref string reads
  `laptop~ticket:<uuid>`. The split is at the first `~`, then at the
  first `:`.
- **R-3.3** The power door splits a tool name at `~` **before**
  `resolve-tool` runs. If it does not, `laptop~emila__read` splits at
  `__` and falls through to the `gate` row. A `~` name never gets to
  `resolve-tool`.
- **R-3.4** A peer name cannot be equal to a kind or a domain of the
  local engine (R-1.2). It cannot be equal to an `mcp_server` name in a
  tool, because the `~` decides first (R-3.3). Two peers cannot have
  the same name (D-16).
- **R-3.5** Each door refuses a name with more than one `~` in protocol
  1. The grammar keeps such names for chains (D-14, R-11.7).

## 4. Discovery (D)

- **R-4.1** The serving engine publishes with
  `PUT /api/-/peers/{id}/surface`:

  ```json
  {"protocol": 1,
   "waymark": "10",
   "discovery": { … /api/.well-known/waymark, as peer:<id> reads it,
                  with doors.ask as waymark_discover adds it … },
   "powers": { … GET /api/-/powers, as peer:<id> reads it … },
   "hash": "<sha256, advisory>"}
  ```

  It publishes when the link starts, and when the hash changes. It
  calculates the hash one time each minute and after its boot. The local
  engine calculates the hash itself (R-4.9). The hash of the serving
  engine is advisory. The answer is `{"peer": <name>, "outcome":
  "mirrored" | "unchanged"}`, or the refusal of R-4.3.
- **R-4.2** The first projection belongs to the serving engine. Its
  router serves `peer:<id>` what the serve grant permits. The local
  engine does not see a wider surface. A `peer:<id>` reads, and its
  publication lists, only the kinds and powers its serve grant names: a
  kind each local principal reads as its own (an own-surface kind, such
  as `grant`, `approval_request` or `held_call`) is not read by a peer
  unless `serve_scope` names it. With `serve` on and an empty
  `serve_scope`, the publication lists no kinds.
- **R-4.3** The local engine refuses a publication, and keeps the
  surface that it has, in these cases: it does not speak `protocol`;
  `waymark` is not `"10"`; a kind, domain, power token or tool contains
  `~` (§ 11). The refusal is a 422 with one sentence. The engine writes
  the sentence to `refused`.
- **R-4.4** The second projection is the grant of the local caller.
  The local engine lists a remote kind when the grant of the caller
  names it, or the caller has no scope and the owner rule admits the
  caller (R-10.6). The rule is the rule for a local kind. It includes
  the bootstrap state (`:vocabulary-open?`), which lists each remote
  kind name with no rows.
- **R-4.5** The merge into the well-known document:
  - `kinds`: the `~` name of each remote kind, sorted with the rest.
  - `resources`: the entry of the serving engine for each kind. The
    `href` is rewritten (§ 6). The `domain` gets the prefix. `actions`,
    `views`, `filters`, `nav`, `purpose` and `scope_default` stay as
    written; the kind names in `purpose` and `scope_default` get the
    prefix. One key is added:
    `peer: {"name": "laptop", "state": "connected" | "away", "seen_at": …}`.
    A peer whose `link` reads `unanswering` (R-2.14) reads `away` here.
  - `domains` and `decisions`: those of the serving engine, with the
    prefix.
  - `doors.ask.powers`, `doors.ask.constraints` and
    `glob_constraints`: those of the serving engine, with the prefix.
    `doors.ask.anchor` and `doors.ask.seat` stay those of the local
    engine.
  - The other `doors` of the serving engine are not merged.
  - `surfaces` and `expires_at` are not merged.
- **R-4.6** The `peer` key tells a reader that a kind is remote. No
  other key changes shape. A client that ignores the key still works.
- **R-4.7** Away (D-4): a remote kind stays in the list with
  `peer.state` `away`. Each call to it is refused at once (R-2.10). A
  peer that never published, or that is retired, lists nothing. A peer
  that mounts and has published nothing yet (its engine waits for an
  approve, or does not serve this one) does not answer "No kind" at its
  mount: to a caller its audience admits, the mount answers 404
  `not-published` with a sentence that names the peer and says it has
  published nothing to this engine yet, and the peer row's computed
  field `unpublished` says the same. A pairing by address publishes at
  once (R-1.30c).
  Absence answers "may I see it". `away` answers "can it be reached
  now". Only a caller who may see the kind gets the second answer.
- **R-4.8** A new namespace, `peer_surface.clj`, makes the merge.
  `router.clj` calls it one time in `well-known`. `router.clj` must not
  get larger (`ci/ns-size-grandfather.edn`).
- **R-4.9** *The hash.* The local engine hashes the canonical JSON of
  the publication (sorted keys, no spaces). Before it hashes, it removes
  each value that changes with time:
  - `discovery.expires_at`, `discovery.surfaces`, and each `seen_at`,
    `checked_at` and `expires_at` key at any depth;
  - the liveness of each power: `state` (`serving`, `dark`) and
    `available` on a power entry;
  - `hash` itself.

  The hash keeps each name, href, action, filter, schema, approval and
  description. Thus it changes only when the surface changes.
- **R-4.10** A publication with the same hash as the stored hash writes
  nothing and logs nothing. The answer is `unchanged`.
- **R-4.11** A publication with a new hash is one logged move on the
  peer row: the engine door `publish` (`:to :same`). The move writes
  `surface`, `surface_hash`, `surface_at`, and clears `refused`.
- **R-4.12** *Dark doors.* The liveness of each power goes on the
  `hello` answer and on each poll as `dark: [<tool>, …]`. It does not
  go in the publication. The local engine keeps it in memory. It lists
  a dark power with `available: false` and the reason *"The server of
  this power on laptop is dark."* A door that goes dark and comes back
  many times thus makes no publication and no log entry.
- **R-4.13** *The rate.* The local engine accepts at most one changed
  publication each minute for each peer, and at most 60 each day. It
  answers a faster publication with 429 and `Retry-After`. The serving
  engine sends only its latest surface when it tries again. After 60 in
  one day, the local engine writes the sentence to `refused`. It keeps
  the last good surface. A publication that drops a kind or a power and
  names none the stored surface does not is not counted: the local
  engine takes it at once and replaces the stored surface whole, so a
  kind given back leaves its discovery with no wait (R-1.18d).

## 5. Reading and acting (E)

The forward is at the HTTP layer. Thus each MCP tool that drives the
router of the local engine gets to the remote engine with no new tool.
It does not get there with no change: today the MCP tools find a kind
by its local declaration, and the router of the MCP door has core
routes only. R-5.9 names the change.

- **R-5.1** The local engine mounts `/api/-/via/{peer}/…`. It judges a
  request there for sight only: the grant of the caller names the remote
  kind in the path, and the action for a write (R-8.2), and the owner
  rule admits the caller (R-10.6). It then forwards the request without
  the mount. It gives back the status, the allowed headers and the
  rewritten body (§ 6).
- **R-5.2** The local engine finds the kind of a path from the `href`
  in the published `resources`. It needs no remote declaration. A path
  that matches no published href gets a 404 on the local engine. The
  local engine does not forward it.
- **R-5.3** `waymark_schema` on a remote kind is forwarded
  (`GET /api/schemas/{kind}`). The doors and `cracks` are those of the
  remote engine, rewritten.
- **R-5.4** `waymark_query`, `waymark_resolve` and `waymark_get`
  (envelope, summary, export) are forwarded. The href of an export file
  is rewritten. The file is read through the mount.
- **R-5.5** `waymark_invoke` is forwarded, with all its parts:
  - `dry_run` goes as the query that the remote router reads.
  - **confirm**: the header `Waymark-Confirm` goes to the remote
    engine. The remote router compares the sentence of the remote
    engine. The MCP confirm gate of the local engine reads the sentence
    from the remote envelope.
  - **confirm is judged where the row lives.** The serving engine checks
    every forwarded call to a row door with `safety.confirm`, as it
    checks a forwarded create: the header `Waymark-Confirm` must carry
    the consequence sentence that door states on that row now. When the
    header is absent or different, the serving engine refuses with
    `confirm-required` (409); the answer carries the sentence and the
    name of the header, and nothing is written. So a raw HTTP call at
    the mount (`/api/-/via/{peer}/…`) with no header is refused by the
    serving engine. A rehearsal (`dry_run`) needs no sentence, as a
    local one does not. A direct HTTP call to a local row is not
    changed by this rule.
  - **warnings**: the remote warning 409 comes back whole. The
    `Waymark-Acknowledge` of the next try goes to the remote engine.
  - **fences**: `If-Match` goes to the remote engine. The etags are
    those of the remote engine.
  - **bulk** (`ids`, `items`, `where`): one forwarded request to the
    remote bulk route. The per-item report comes back.
  - **`at`**: forwarded. The `scheduled_action` row is on the remote
    engine, made by `peer:<id>`. The remote engine runs, skips or
    cancels it.
  - **`as`** (a cast member on a clone): refused on a remote kind. The
    header does not cross (R-2.6).
- **R-5.6** `waymark_pursue`: the local engine walks it. Each step is a
  forwarded invoke. The remedies of the remote engine name its kinds,
  rewritten to `~` names. A remedy that the local grant does not permit
  stops the walk at that door.
- **R-5.7** `waymark_history` is forwarded. The `basis` uses the law
  revision of the remote engine. The entry shows `peer_caller` (§ 9).
- **R-5.8** `waymark_in_flight` with `kind` set to a remote kind is
  forwarded with `kind` without the prefix. Without `kind`, the local
  engine fans out (§ 14.4).
- **R-5.9** *The MCP door.* The MCP tools add no tool, but four files
  change so that a `~` kind reaches the mount:
  - `server/mcp/wire.clj`: `rdef-of` reads `inv/resources` and throws
    not-found for a kind with no local declaration. For a `~` kind it
    answers the published entry instead (R-5.2): the collection `href`
    and the schema href of § 3. It needs no remote declaration.
  - `server/mcp/act.clj` (`waymark_invoke`, `waymark_query`,
    `waymark_resolve`, `waymark_history`, `waymark_pursue`) and
    `server/mcp/surface.clj` (`waymark_get`, `waymark_schema`) build
    each path from `(:plural rdef)` or as `/api/schemas/{kind}`. They
    take the collection href and the schema href of the entry instead,
    so the path of a remote kind starts `/api/-/via/{peer}/`.
  - `server/mcp/read.clj` (`waymark_in_flight`, `waymark_held`) sends
    `kind` to `/api/-/in-flight` as it is. R-5.8 and § 14.4 decide it.
  - `server/mcp/wire.clj` `door` builds its router as
    `(router/assemble-routes eng nil)`: core routes and no module route
    set. `router.clj` names no module, so the mount cannot be a core
    route. The mount is a `:static` route of the peering route set
    (`server/routes/peers.clj`), and `door` assembles with the route
    sets that `engine/handler` gives the HTTP router. Then the MCP
    tools and the HTTP API reach the same `/api/-/via/{peer}/…`.
  - A write. `waymark_invoke` on a `~` kind goes through the mount as
    the HTTP route does, with the attempt key, `peer_caller` and `why`.
    The owner rule and the local grant judge first: a door the grant
    does not name on the remote kind is refused locally, and no call
    goes out. A confirm door is refused until `acknowledge` equals the
    consequence sentence of the rewritten remote envelope; the sentence
    then rides as `Waymark-Confirm`, on a row invoke and on a create.
    A create posts to the collection under the create verb the remote
    kind publishes (`create` in its discovery entry, when the verb is
    not `create`), and the mount judges that verb against the grant.
    `dry_run` crosses as a rehearsal and writes nothing on the other
    engine. An answer held there passes through as `held`, with `peer`
    naming the peer. `waymark_pursue` starts at the mount and walks the
    rewritten remedies; it stops at a remedy the local grant does not
    name (the mount refuses it) and at a confirm door, with the remote
    sentence (R-5.6). `ids`, `items`, `where` and `at` on a `~` kind
    are refused with a sentence: not in this version.

## 6. Hrefs and kind names in remote documents (E, D-6)

- **R-6.1** In each forwarded answer, the local engine rewrites, in
  JSON at any depth: an href (a string value of a key `href`, `self`,
  `x-options.href`, or a `links` entry) that starts with `/api/`. It
  becomes `/api/-/via/{peer}/` and the rest. A `kind` value, an `x-ref`
  target, a remedy `kind.action` and an `x-options.from` that names a
  remote kind get the `{peer}~` prefix.
- **R-6.2** The local engine removes an href that is an absolute URL or
  that does not start with `/api/`. It moves an action without its href
  to `unavailable`, with the reason *"The remote href leaves its
  api."* Thus a remote engine cannot point a client at a local route.
- **R-6.3** The local engine does not rewrite prose. A summary that
  says `ticket` still says `ticket`. The `peer` key tells the reader
  whose prose it is.
- **R-6.4** The local engine rewrites the headers `Location` and `Link`
  by the rule of R-6.1.

## 7. Powers (F)

- **R-7.1** Each engine serves `GET /api/-/powers` (its
  `waymark_powers` document) and `POST /api/-/powers/{tool}`
  (`{arguments, why}` gives its `waymark_power` answer). The routes are
  thin over the power door. They judge as the MCP door judges (D-11).
  They are on each engine, not only for peering.
- **R-7.2** `waymark_powers` on the local engine merges the published
  powers, with `~` names, filtered by the grant of the local caller on
  `laptop~<token>`. Each entry keeps its input schema and `approval`.
  Each entry gets `peer`.
- **R-7.3** `waymark_power` on `laptop~emila__read`: the local engine
  checks that the grant of the caller permits a token whose published
  tools include `emila__read` (R-3.3). It then forwards
  `POST /api/-/powers/emila__read`. The remote engine judges the rest.
- **R-7.4** The remote engine holds a power with approval `person`. It
  answers `{"held": true, "held_call": "<id>", "note": …}`. The local
  engine gives it on, with `held_call` rewritten to
  `laptop~held_call:<id>` and `peer` added. It is an answer, not a
  refusal.
- **R-7.5** A person on the remote engine taps it, under the walls of
  the remote engine. The remote engine sees `peer:<id>` as the caller.
  `the-caller-does-not-decide` holds, because no person is the peer.
- **R-7.6** `waymark_held` on the local engine shows the held call
  through the fan-out (R-14.29). The caller can also read it with
  `waymark_get kind "laptop~held_call"` when the serve scope names
  `held_call`. The pairing offers that entry by default when the serve
  scope names a power with approval `person`.

## 8. Grants (G)

- **R-8.1** `grants/scope-names-real-kinds` learns `~`. A scope `kind`
  `laptop~ticket` is real when a live peer `laptop` has `ticket` in its
  published `resources`. `laptop~email.read` is real when it is in the
  published `doors.ask.powers`. `scope-names-real-actions` reads the
  `actions` of the published entry.
- **R-8.2** A new guard on grant scope, `scope-peer-kinds-are-whole`
  (D-5): the guard refuses an entry on a `~` kind with `ids`, `filter`,
  `fields` or `in_domain`. The sentence is *"Narrow a remote kind on
  the remote engine: this engine does not hold its rows."* It refuses an
  entry on a `~` power with a `filter` in the same way.
- **R-8.3** The kind `*` reads local kinds only. A grant names a remote
  kind by name. Thus a grant that read each kind yesterday does not read
  a laptop today.
- **R-8.4** When a peer is retired, its entries stay on each grant and
  give nothing. The boot sweep of seats reports them as refused entries.
  When the peer is restored, they give sight again. When the peer is
  away, they stay and give sight of the away kinds (R-4.7).
- **R-8.4a** A seat's entry on a `~` kind or a `~` power stays in the
  grant of the seat. The stale list of the boot sweep does not remove
  it. Each read judges the entry against the state of the peer at that
  time. When the peer is live and away, or paused, the entry gives
  the away answer (R-4.7). When the peer comes back, the entry gives
  sight again. A restate is not necessary, and a tap is not necessary.
  When the peer is retired, the entry gives nothing (R-8.4). The
  subtraction is `grants/worn-scope`. Before this rule, a sweep that
  ran while the peer was away wrote the entries as stale. The grant
  then lost them until the next boot or a restate (ticket 47f784b7).
- **R-8.5** A seat on the local engine can hold remote scope, as any
  grant can. The fire of a seat does not change (§ 13).
- **R-8.6** An `approval_request` on the local engine can name remote
  kinds and powers. A person on the local engine approves it. It widens
  the local grant only. It cannot go past the serve grant: a kind that
  the remote engine did not grant is not in the surface, so the guard
  refuses the ask. To widen the serve grant, a person on the remote
  engine restates `serve_scope` (R-1.18).

## 9. Who acted, the record, and failure (H, I)

- **R-9.1** The log of the remote engine names the actor `peer:<id>`.
- **R-9.2** Beside the actor, the log entry has `peer_caller`:
  `{"peer": <the name of the local engine>, "principal", "seat",
  "acts_for", "sitting"}`, from the `caller` of the call (R-2.4). These
  are the four caller headers of spec-mcp-servers.md § 5 as data.
  `waymark_history` shows it. It is the word of the local engine, not a
  proof (§ 10). The key is not `via`: `via` already names the
  integration that an outside member spoke through.
- **R-9.3** The local engine records the call on the served line of
  the sitting (tool, bytes, dropped bytes) with the peer name. No row
  moved on the local engine, so it writes no row log.
- **R-9.4** `why` goes in `caller.why`. The remote engine stores it on
  the log entry as it stores a local `why` (`router/move-why`).
- **R-9.5** **Away**: R-2.10. **Timeout of a read**: 504
  `peer-timeout`.
- **R-9.6** **The ambiguous write.** The local engine timed out, and
  the remote engine possibly applied the write. The rule is rule 3 of
  `waymark10.client`: persist the key before the first try, and use it
  again on each retry.
  - The local engine sends each forwarded write with an
    `Idempotency-Key`: the key of the caller, or a key that it makes.
  - It persists the key with (principal, peer, method, path, sha256 of
    the body) for 24 hours, in a table (`peer_attempt`), before it
    sends the call.
  - A write that timed out answers 504 `peer-timeout` with
    `ambiguous: true`, the key, and the sentence *"The remote engine
    possibly applied this. Send the same call again: it carries the
    same key, and the remote engine replays the first answer."*
  - The same call from the same principal in 24 hours finds the key and
    sends it. The remote engine then replays (`invoke.clj`). This is
    also true for the MCP door: the table, not the caller, keeps the
    key.
- **R-9.7** When the serving engine cannot post an answer, it tries two
  more times in the 30-second limit, then stops. R-9.6 covers the call.
- **R-9.8** **Two revisions.** The remote engine judges under its own
  law and code. The local engine reads only hrefs, kind names, problem
  shapes and `protocol`. The local engine refuses a protocol that it
  does not speak (R-4.3) and keeps the last good surface.
- **R-9.9** **The clock.** Each signed request must be in 60 seconds
  of the clock of the receiving engine (relay R-2.4). A drift gets a
  401 that says so. The dialer records it (R-2.11). `hello` returns
  `clock`, and the setup shows the drift.

## 10. Safety and the shared engine (J)

- **R-10.1** **What the local engine can do to the remote engine**: the
  serve grant permits it, and the remote engine judges it. The remote
  owner sees each move in the log under `peer:<id>`, with
  `peer_caller`. `pause` stops each forward at once. `retire` revokes
  the grant.
- **R-10.2** The operator of the local engine controls what
  `peer_caller` says. A remote owner must grant a peer only what the
  owner gives the operator of the local engine.
- **R-10.3** **What the remote engine can do to the local engine**:
  publish a document and answer requests. Its text (summaries, prose,
  refusals, consequences, remedies, tool descriptions) is data that
  local agents read. A compromised remote engine can write instructions
  into it. These limits apply:
  - The remote engine never widens a local grant. Local guards and local
    persons decide each local grant (R-8.6).
  - The remote engine adds no tool. The MCP tool list is fixed.
  - A remote href goes only under its mount (R-6.2).
  - Each remote kind and power has `peer`. The MCP instructions of the
    local engine say that the text of a `peer` entry is the peer's.
  - A seat holds only the remote scope that its grant names (R-8.3).
- **R-10.4** **Secrets do not cross**: no credential header (R-2.6), no
  secret value, and no private key.
- **R-10.5** **What the local engine stores**: the surface on the peer
  row, the attempt keys (R-9.6), the cursor (R-14.7), the event frames
  until their wake runs (R-14.10), and the stored queries of § 14.3. It
  stores no remote row and no remote answer.
- **R-10.6** **The owner rule** (D-7). The local engine admits a forward
  when the grant of the caller names the remote kind, *and* one of these
  is true: the caller is the `owner`; the caller acts for the owner (a
  seat whose grant was made for the owner, a delegate of the owner, an
  agent whose `X-Waymark-Acts-For` is the owner); `audience` is
  `engine`. If none is true, the local engine answers as if the kind is
  absent. To set `audience: engine` needs a confirm. The consequence is
  *"Each caller that this engine grants these kinds can act on the peer
  as you."*
- **R-10.7** **Who can add a peer.** On a shared engine, each member
  can create a peer. No manager is necessary. The member is the
  `owner`. A member can have at most **5** peers that are not retired.
  `peering.per_member` changes the number. Peers with
  `audience: engine` count against `peering.engine_limit` (default
  **20**), not against the member. A retired peer does not count. A
  peer in `proposed`, `live` or `paused` counts.
  - *The two numbers.* Main has no setting row. The two numbers are
    engine opts in the engine map, read as `:members` is read
    (`(:members eng)` in `server/members.clj`):
    `(get-in eng [:peering :per-member] 5)` and
    `(get-in eng [:peering :engine-limit] 20)`. A sentence that a
    person reads names them `peering.per_member` and
    `peering.engine_limit`. The operator of the engine sets them.
  - *`peer-limit-for-the-member`* (on `create` and `restore`). It
    counts the peers whose `owner` is the owner of the new row (the
    caller, or the person that the agent acts for, R-1.4), whose
    `audience` is `owner`, and that are not retired. It refuses when
    the count is at the limit and the new row has `audience: owner`:
    *"You have {n} peers that are not retired. This engine permits
    {limit} for each member. Retire one, or ask the operator of this
    engine to change `peering.per_member`."*
  - *`peer-limit-for-the-engine`* (on `create`, `restore`, and a
    `restate` that sets `audience: engine`). It counts the peers of the
    engine with `audience: engine` that are not retired. It refuses
    when the count is at the limit and the row will have
    `audience: engine`: *"This engine has {n} peers with `audience:
    engine`. It permits {limit}. Retire one, or ask the operator of
    this engine to change `peering.engine_limit`."*
  - *`peer-name-is-free`* (on `create`, `restore`, and a `restate`
    that changes `name`). The name rule is D-16. A name is in use when
    it is the `name` of a peer of any member that is not retired (the
    row itself excepted), or a name that R-3.4 and R-1.2 reserve: the
    name of a kind or of a domain of the engine. It refuses: *"The
    name `{name}` is in use on this engine. Try `{suggestion}`."*
    `{suggestion}` is `{handle}_{name}`. `{handle}` is the `handle` of
    the owner's member row (`:handle` in `server/members.clj`), in
    lowercase. When the member has no `handle`, when it is not in the
    grammar of R-1.2, or when `{handle}_{name}` is in use or longer
    than 40 characters, `{suggestion}` is `{name}_{k}`, with the
    smallest `k` from 2 that makes a free name.
- **R-10.8** **The serve part of a member's peer.** The hosted engine
  can serve the laptop of a member. The serve grant must not be wider
  than the grant of the owner:
  - At `approve`, the guard `serve-scope-within-owner` refuses a
    `serve_scope` that the grant of the owner does not permit. The owner
    approves it (D-18). An agent of the owner proposes it, held for the
    owner's tap. The bound is on kinds, actions and powers. For a
    person it is the live grants that person holds *together with*
    what the role of that person lets them reach, judged as the engine
    judges that person on a read (`roles/role-scope-in`). A narrow
    grant a person once accepted never caps them below their role.
    No grant never means each kind by itself. A member whose role sees
    only their own tickets (`requester`) can serve only those tickets,
    and what their grants add. The role of a manager (the owner
    among them) reaches every power; no other role gives a power, so
    any other person serves only the powers their grants hold.
    Example: the owner of a house sees each ticket by the owner role,
    and holds a grant for `ticket` alone. The owner approves "this
    laptop can read `invoice` and call `messages.read`", and it is
    approved. A delegate, a seat, an integration
    and a peer are not persons: with no live grant they hold nothing,
    and each serve scope is refused. The refusal names the kinds past
    the bound.
  - At each request, the serving engine judges the call as `peer:<id>`
    under the serve grant, *and* under the current grant of the owner.
    The call must pass the two. Thus a member who loses a permission
    takes it away from the peer at once. The two judgments are on one
    engine, so they are one policy layer.
  - A peer with `audience: engine` has the decider `:four-eyes`. An
    administrator who did not create it approves it.
- **R-10.9** **What a manager can do to a member's peer.** The
  administrator of this work is a manager: a person for whom
  `roles/manager?` is true (R-1.17f). A manager can read the row (not
  the secret); only the owner, those who act for the owner and a
  manager read it, and each member reads a peer whose `audience` is
  `engine` (R-1.17f, *Who reads the row*). A manager can `pause` it and `retire` it. A manager who
  is not the owner cannot restate it, use it, or change its
  `audience`. A pause by a manager who is not the owner stays until a
  manager resumes it; the owner cannot resume it. The row records who
  paused it in `paused_by`. The owner, or an agent that acts for the
  owner, changes `wants` with `want` (R-1.18m); a manager who is not the
  owner cannot. These rules are the option `:manager-doors`
  of `:outside-principal`, and its guards `the-owner-or-a-manager`,
  `a-managers-pause-is-a-managers` and `only-the-owner-restates`
  (R-1.17f). `peer` sets the option; `integration` does not, so its
  doors stay equal to today's (R-1.23).
- **R-10.9a** **Changing a peer's address.** The owner changes `url`,
  `mount` and `serve` with `restate` (R-1.18a); a manager who is not
  the owner cannot, and a member who is neither cannot. A changed url
  needs no second proof of the address: the keys do not change, every
  request and every answer is signed with them, and an engine at the
  new address that does not hold the peer's key cannot answer as the
  peer. Until the engine at the new url answers signed, the link reads
  never and `refused` says why.
- **R-10.10** **The later case: a team peer.** A third value of
  `audience`, `team`, is a later case. These rules keep it possible:
  the owner rule is one function, `admits?(peer, caller)`, with one
  branch for each value; `owner` stays one principal; the serve bound
  of R-10.8 is a function of the peer, so a team value can bound by the
  grant of the team; the listen set (§ 14.1) is for each peer, not for
  each caller. The value `team` will add one field, `audience_team`.

## 11. Two directions and more than two engines (K)

- **R-11.1** Two engines can peer with each other (D-10). Each engine
  has one `peer` row for the other, with the mount part and the serve
  part on.
- **R-11.2** **No chain** (D-14). An engine publishes only its own kinds
  and powers. It never publishes the kinds that it mounts. Two rules
  enforce this:
  - The serving engine makes its publication from its own registry and
    power rows, never from the surfaces of its peers.
  - The local engine refuses a publication that names a `~` kind,
    domain, token or tool (R-4.3).
- **R-11.3** The serving engine refuses with 404 a forwarded request
  whose path is under `/api/-/via/`. A peer principal never gets to the
  peers of the serving engine. Thus the hosted engine never reads
  itself through the laptop.
- **R-11.4** *The principle.* A remote kind is a kind. Thus an engine
  can, in principle, serve a remote kind to its peers. This is a chain.
  The principle permits it. Trust does not.
- **R-11.5** *Trust.* Engine C gave a grant to its peer B. The grant
  is for B and the owner of B. Engine C gave no grant to the peers of
  B. A chain from A through B to C makes the grant of C transitive. No
  grant in Waymark is transitive. A delegate cannot delegate further
  unless the grant says so.
- **R-11.6** *The test case* (Colton's future case). Many members
  connect personal peers to one hosted engine. Member 1 has laptop L1.
  Member 2 has laptop L2. The hosted engine mounts L2. L1 mounts the
  hosted engine. With chains, the hosted engine publishes `l2~ticket`
  to L1. The owner rule of the hosted engine refuses the forward,
  because `peer:L1` acts for member 1, not for member 2. But a peer
  with `audience: engine`, for example a build server, is then open to
  L1 through the hosted engine. The build server granted the hosted
  engine, not the laptops of its members. With no chains, L1 never sees
  the peers of the hosted engine.
- **R-11.7** *The seam for option (b).* If the owner chooses chains
  later, these parts make them possible with no new build: the grammar
  keeps names with more than one `~` (R-3.5); a serve part gets a flag
  `republish` that is off by default and needs a confirm; the path
  `a~b~ticket` refuses a name that is twice in the path, so a loop
  cannot occur; the forward adds the path to `peer_caller`.

## 12. The web UI (L)

- **R-12.1** *The kind source.* The UI reads each kind through one
  interface with two implementations. The local source reads the
  declaration in the process, as now. The remote source reads the
  published `resources` and the forwarded schema. Each page, form,
  queue and nav entry uses the interface, not the declaration.
- **R-12.2** *Nav.* Each peer that the person can use has one section,
  under its peer name, with its domains. The section shows `connected`
  or `away` and `seen_at`.
- **R-12.3** *Lists and rows.* A list page of a remote kind is a
  forwarded query. A row page is a forwarded envelope. The forms come
  from the input schemas in the envelope. A confirm door shows the
  consequence of the remote engine.
- **R-12.4** *Away.* A page of an away peer shows a banner with
  `seen_at` and no stale data. The local engine keeps no copy to show.
- **R-12.5** *Text.* Each remote page shows the peer name next to the
  title. Remote prose shows as text, never as HTML that the local
  engine runs.
- **R-12.6** *The MCP App* (`waymark_show`) renders for a remote kind
  each page that it renders for a local kind, with the peer name
  (R-12.5) and the away banner (R-12.4). It shows one row and has no
  list page; a list page in the MCP App is a separate feature, for
  local and remote kinds alike, and not a part of peering.
- **R-12.7** The page of the `peer` row shows the surface, the two
  parts, the link state, `refused`, and the pairing code at creation.
  It shows the two public keys, `own_public_key` and
  `peer_public_key`: they are public, and the two people can compare
  them to make sure that the pairing is with the correct engine. It
  does not show `own_key` or `previous_key`, the ids of secret rows
  (the current key and the one the last rotate replaced): each is a
  reference no person can use. The private key stays in its secret
  row and no page and no `waymark_show` ever shows it.
- **R-12.8** *Connect to another engine.* The UI makes a `peer` with
  one form in place of the generic create form. Its first field is
  the address of the other engine (`url`), and it asks for no code.
  Two choices follow in plain words, each off or on: "Use its kinds
  and powers here" (`mount`, on at first) and "Let it use kinds of
  this engine" (`serve`, off at first). With `serve` on, the form asks
  what it gets (`serve_scope`): read only (`[{kind: "*"}]`) is the
  first offer, and the scope form is the other. The form does not
  submit with the two choices off. `audience` starts at `owner`. A
  link "The other engine has no public address" opens the code path
  of R-1.28: an empty code shows the code of this engine one time,
  and a code given is the code of the other engine.
- **R-12.9** *Where the pairing is.* The page of a peer says where
  its pairing is in one sentence, from `refused` and the link: it
  waits for the other engine to name this one, the other engine did
  not answer, or paired and connected. While it waits, the page shows
  `own_url`, the address to write on the other engine, with a copy
  button. It says that the address was proven (`paired_by: address`)
  and when, and shows the two public keys. A held call that proposes
  a peer (`peer.create`) shows the same summary as the form: the
  address, `mount`, `serve` and what it gets.
- **R-12.10** *What this engine wants from it.* With `mount` on, the
  form of R-12.8 has the part "What this engine wants from it"
  (`wants`). At creation the other engine has published nothing, so
  the owner types kind names, each with its actions; a kind with no
  action is read only, and an empty part sends no ask. The page of the
  peer shows `wants` and `wants_state` in words: sent; waiting for a
  person on <peer name>; given; or refused, with the sentence in
  `refused`. It offers "Change what this engine wants", the `restate`
  door with `wants`. Once the surface that A keeps carries `ask`
  (R-1.18g), that form is a picker of the other engine's kinds, each
  with its actions, and a picked kind is read only until an action is
  ticked. Beside each picked entry the form says what will happen,
  from the `ceiling` of that surface (R-1.18l): "applies at once" when
  the entry is within it, and "waits for a person on <peer name>" when
  it is not, or when the other engine published no ceiling.
- **R-12.11** *It serves more.* When the surface serves a kind that a
  non-empty `wants` does not name, the page says so in one line and
  offers one tap, "Ask it to serve only these": the `want` door
  (R-1.18m) with `wants` as it stands. The door sends the ask also when
  the list is unchanged, and B narrows to it at once (R-1.18c,
  R-1.18d), also when B took that list before and its person made the
  scope wider since. The line shows in the time before A's next ask
  reaches B, and while the link is away: once A's ask reaches B, B
  gives the extra part back by itself (R-1.18d).
- **R-12.12** *What it may give itself.* The form of R-12.8 and the
  page of the peer have the part "What it may give itself": off (the
  default), a list of kinds with actions (`ask_ceiling`, by the create
  or `restate`), or "Everything on this engine" (`open_ceiling`,
  R-1.18j). Everything shows the consequence sentence of `open_ceiling`
  and needs the confirm: the form asks for a tick and calls the door
  after the create, and the page calls it through its confirm. The
  page shows `ceiling_by` and `ceiling_at`. When a person wrote a
  ceiling and `serve_scope` holds an entry outside it, the page says in
  one line that the peer may do more than its ceiling gives, that a
  narrower ceiling takes nothing back (R-1.18l), and that a restate of
  `serve_scope` takes access back.
- **R-12.13** *The held ask.* While `ask_hold` names a held call, the
  page of the peer shows its `shown` sentence (R-1.18d), what the peer
  asks to do here and what it may do now, with its two doors, Allow
  and Refuse; the held call's own page shows the same sentence. While
  `asked_scope` and `serve_scope` differ, the page shows the two side
  by side. A scope that the peer gave itself under the ceiling
  (R-1.18k) shows in the history of the row with the sentence of its
  log entry.
- **R-12.14** *A link that is not what it seems.* `link` reads
  `connected`, `away`, `never` or `unanswering` (R-2.14). While it reads
  `unanswering`, or while `refused` holds the sentence of an unanswered
  ask (R-2.15), the page of the peer leads with its `refused` sentence,
  as a pairing that did not complete does (R-1.18a), and does not say
  "Paired and connected."

## 13. The relay, localfire, and the tables (M)

- **R-13.1** With an engine on the laptop, the door servers of a person
  are `mcp_server` rows on the laptop. They get to the hosted engine as
  remote powers. The `relay` kind is still for a door server on a
  network that the engine cannot reach, where no engine runs. Localfire's
  relay mode (1eda6396) is for a laptop with door servers and no engine.
  Peering retires neither of them.
- **R-13.2** Fires do not change. A local seat fires through a pull
  runner link. Peering carries requests, not fires. A remote seat is of
  the remote engine and fires there.
- **R-13.3** A relay and a peer use the same signed outbound link: the
  same signature check (R-2.1), the same queue (R-2.8) and the same long
  poll.
- **R-13.4** *Is a relay a peer that serves only doors?* In form, yes:
  its other end publishes only tools. In principle, no. On a peering,
  the remote engine judges each call: its grant, its guards and its
  held calls. On a relay, nothing judges at the other end. The local
  engine judges each call through its own power door and its own
  `mcp_server` rows. The two kinds put the judgment in different places.
- **R-13.5** Thus `relay` and `peer` stay two kinds (D-15). They share
  functions, not rows.
- **R-13.6** *Can one link carry the two types of traffic?* On the
  wire, yes. The call has `type` (R-2.4). Protocol 1 sends `request`
  only. A later protocol can add `door` for relay calls. In principle,
  it is not necessary: an engine on the laptop already makes its door
  servers into remote powers (R-13.1). The type field is the seam.

**The MCP tools on a remote kind:**

| Tool | Remote kind | Why |
|---|---|---|
| `waymark_discover` | the local engine answers | the merged surface (§ 4); no round trip |
| `waymark_schema` | forwarded | the remote schema and doors, rewritten (R-5.3) |
| `waymark_query` | forwarded | remote rows, remote filters (R-5.4) |
| `waymark_get` | forwarded | envelope, summary and export (R-5.4) |
| `waymark_invoke` | forwarded | the remote engine judges; dry_run, confirm, warnings, bulk and `at` cross (R-5.5); `as` refused |
| `waymark_pursue` | the local engine walks; each step forwarded | (R-5.6) |
| `waymark_history` | forwarded | the remote log, with `peer_caller` (R-5.7) |
| `waymark_in_flight` | forwarded with `kind`; fan-out without | (R-5.8, § 14.4) |
| `waymark_held` | local cues, and a fan-out | (§ 14.4) |
| `waymark_show` | the UI with its kind source | (R-12.6) |
| `waymark_resolve` | forwarded | a query with an `:in` filter (R-5.4) |
| `waymark_powers` | the local engine answers | published powers, merged (R-7.2) |
| `waymark_power` | forwarded | the remote power door judges and holds (R-7.3) |
| `waymark_sit` | refused | a seat is of one engine; sit a remote seat on the remote engine |

**The engine features on a remote kind.** Each row gives one of four
answers: *forward* (the forward does it without a change), a section
(a mechanism in this document does it), *not in this version* (refused
with a sentence, R-14.35), or *not possible* (with the reason).

| Feature | Answer |
|---|---|
| Subscriptions | § 14.1: the listen set and the event leg. A subscription on `laptop~ticket` adds its kind and actions to the listen set; a frame wakes it. |
| Seat wakes | § 14.1: a seat `woken_by` a remote action adds it to the listen set. |
| Watches | § 14.3 and § 14.4: the cue of a watch is a stored query, answered live. |
| Notice rules | not in this version (R-14.35): a rule tells the member the moved row names, and a remote row names a member of the other engine. |
| Notifiers | not in this version (R-14.35). |
| Saved views | § 14.3: a stored query on the local engine. |
| Dashboards | § 14.3: each tile is a stored query; tiles of an away peer show `away`. |
| Refs: `blocked_by`, `parent`, each `x-ref` | § 14.2: tri-state read; `unknown` while away. |
| Judgments and verdicts | forward: the remote engine judges; `basis`, `judgment` and `waiting_on` come back. A local guard over a remote row: § 14.2. |
| Promises and their query checks | § 14.3: a check on a remote kind is a stored query. A promise on remote transitions: § 14.1. |
| Measures | not in this version (R-14.35): no kind stores measure samples for a remote kind, so a goal and a dashboard slot with a `:measure` on one are refused. |
| Scheduled actions | forward for `at` on a remote invoke (R-5.5). A local scheduled action that targets a remote kind: § 14.2 (its validity reads the row; `unknown` skips it after its grace). |
| Jobs | not in this version (R-14.35). |
| Quests | not in this version (R-14.35). |
| Walkthroughs | not in this version (R-14.35). |
| Invitations | forward when the serve scope names `invitation`: the invitation is a row of the remote engine, and its guards judge `peer:<id>`. A person-only wall refuses the peer. To invite a person to a remote engine through a peer is thus not possible in principle: membership is the decision of a remote person. |
| in_flight | § 14.4: fan-out. |
| held | § 14.4: fan-out. |
| history | forward (R-5.7). |
| Grant narrowing | § 14.5: on the remote engine. On the local engine, not possible in principle: the local engine holds no remote row to filter (R-8.2). |
| Web UI | § 12. |

## 14. The parts that the first revision did not design (N)

Each part is designed here as requirements. No part stays out because
of effort.

### 14.1 Events between peers

Waymark makes many events. A peer must not get each event of the other
engine. The design filters at the source.

- **R-14.1** *The listen set.* The local engine calculates, for each
  peer, the set of `{kind, actions, fields}` that it listens for. Each
  local feature that can wake on a remote kind adds to it: live
  subscriptions, seat `woken_by`, promises, and the refs of § 14.2.
  R-14.35 names the features that do not take a remote kind in this
  version. `actions` is a list of action names, or `*`.
- **R-14.35** *What takes a remote kind in this version* (decided
  2026-12-06). A local feature that has no clear meaning for a row of a
  different engine stays off until a person needs it. It refuses with a
  sentence; it never does nothing in silence.
  - **Taken:** url subscriptions (piece 8), seat wakes, saved views and
    dashboard tiles as stored queries (piece 10), promise checks, and
    watch cues.
  - **Refused in this version:** notice rules and notifiers (a notice
    rule tells the member the moved row names; a remote row names a
    member of the other engine, and this engine does not hold that
    member); jobs, quests and walkthroughs; measures, and dashboard
    slots with a `:measure` (no kind stores measure samples for a
    remote kind).
  - A create or a restate of one of the refused features that names
    `{peer}~{kind}` is refused with a sentence that names the kind and
    says that the feature does not take a kind of a peer in this
    version. None of them registers a contributor with
    `peer-events/register!`, so none adds to the listen set.
- **R-14.2** One function, `listen-set`, calculates it. Each feature
  registers a contributor, with the local kinds whose rows hold its
  entries (`kinds`; `subscription` for webhooks). A thread on the
  dispatcher hears those kinds: when a contributing row changes it
  calculates the set for each live peer the engine mounts and sends it
  (R-14.3). It calculates it again each minute, and before each long
  poll of the frames.
- **R-14.3** The local engine sends the listen set with
  `PUT /api/-/peers/{id}/listen` `{"set": […], "hash"}`. It sends it
  only when the hash changes, at most one time each 10 seconds; a set
  held back by the 10 seconds is sent when they end, not dropped. The
  set has at most 500 entries; the remote engine refuses a larger set
  with 413. *The channel.* In direct mode the PUT goes signed to the
  remote engine's url. In poll mode it goes through the link of § 2: the
  same PUT, forwarded (R-2.4), so the remote engine's long poll takes it
  and runs it as `peer:<id>`. The remote engine takes that request only
  for the listen set of that same `<id>`, and refuses any other with
  403. It is a protocol request, not a read of a kind: the serve scope
  does not name it, and a serve scope with no kinds permits it. While the
  remote engine is away (R-2.10) nothing is sent; the set is sent when it
  polls again. The answer to the remote engine's `POST …/events` still
  carries the set when its `listen_hash` is not current, as a second
  way.
- **R-14.4** The serving engine stores the listen set on its peer row
  (`listen`, engine-written, not logged). It sends a transition only
  when its kind and action are in the set *and* the serve grant permits
  `peer:<id>` to read the row, after the narrowings of § 14.5. It never
  sends the full stream (`/api/-/events`).
- **R-14.4a** *A filter is judged where the change happens.* An entry
  of the listen set carries the `filter` of its subscription, in the
  filter grammar of the collection query, as an entry of its own:
  `{kind, actions, filter, fields}`. The serving engine judges it with
  its own declaration of the kind, on the row as it stands, before it
  makes the frame. A row that does not match makes no frame. A frame
  names in `filters` each filtered entry it matched, by the first 16
  hex digits of the sha256 of the filter. The serving engine checks
  each entry when it takes the listen set: a field that the kind does
  not declare filterable, or that the serve grant does not let the peer
  read plain, refuses that entry, and the other entries are kept. The
  refusal, `{kind, key, why}`, goes back in the answer to
  `PUT …/listen` (`refused`), or in poll mode on the next
  `POST …/events` (`listen_refused`). The local engine shows `why` on
  the subscription, in its `listen_refused` field. The local engine
  builds no filter from the published `filters`, and it forwards no
  read for a frame.
- **R-14.4b** *Domains.* A domain is a row of the local engine. For a
  remote kind the `domains` of a subscription pass, as they pass for a
  local kind that keeps no domain (`audience/in-domains?`, which the
  inbox of a seat reads as well). The local engine does not ask the
  serving engine for `domain` or `requested_by`.
- **R-14.4c** *Skipped actors.* A frame carries `peer_caller`
  `{principal, seat}` when the move came through this peer (R-9.1 to
  R-9.4): a principal of the local engine, which it already knows.
  `skip_actors` is judged on it, so a seat that moves a remote row
  through the peer does not wake on its own move. A frame carries no
  actor of the serving engine for a move that did not come through this
  peer: the local engine has no need of the names of the principals of
  the other engine.
- **R-14.5** *The frame.* One transition is one frame:

  ```json
  {"seq": 88121, "kind": "ticket", "id": "7d1e…", "action": "complete",
   "from": "open", "to": "done", "at": "2026-12-05T09:01:02Z",
   "version": "v13", "wake": {"priority": 1}}
  ```

  `seq` is the log sequence of the serving engine. `wake` has only the
  fields that a local contributor named in `fields`, at most 8 fields
  and 256 bytes. A frame is at most 512 bytes.

  `hidden_from`, a list, names the callers of the local engine who must
  not hear the frame: each caller that a narrowing of the peer row names
  (`narrowings[].caller`, written as the narrowing writes it) whose
  narrowing does not read the row (R-14.32). A frame that no narrowing
  hides has no `hidden_from`. It holds no actor id of the serving
  engine, and it is not counted in the 512 bytes. A frame is sent one
  time for each peer, and the listen set does not change: a listen
  entry carries no caller. The local engine gives the frame to no
  listener whose caller `hidden_from` names, matched as a narrowing
  matches: the principal, or the principal it acts for. The caller of a
  listener is the one `owner/caller-of` builds:

  - a url subscription: the principal that owns it, which is the member
    who made it, or the member that the agent who made it acts for;
  - a seat wake: the seat, with the member that its grant is held for
    when it has one;
  - a listener of the engine itself (the ref wall, the stored record of
    gone refs): no caller. It gets each frame. What it reads after that,
    it reads as the caller of the local row that it serves.
- **R-14.6** *Batches.* The serving engine sends frames in batches of
  at most 100 frames, or after 1 second, whichever is first. In poll
  mode it sends `POST /api/-/peers/{id}/events`. In direct mode the
  local engine long-polls
  `GET /api/-/peers/{id}/events?after=<seq>&wait=30`. This is the
  reverse leg that protocol 1 reserves.
- **R-14.7** *The cursor.* The local engine keeps one cursor for each
  peer: the last `seq` that it stored. It acknowledges the cursor in
  the next request. The serving engine keeps the acknowledged cursor on
  its peer row (`cursor`, engine-written, not logged).
- **R-14.8** *After an absence.* When the link comes back, the serving
  engine replays from the cursor. The replay limit is **10 000** frames
  or **24 hours**, whichever is first. After the limit, it sends one gap
  mark: `{"gap": {"from": <seq>, "to": <seq>, "kinds": […]}}`.
- **R-14.9** *After a gap.* The local engine reads the rows again. For
  each contributor on a kind in the gap, it runs the catch-up of that
  contributor: a forwarded query with `updated_after` the time of the
  cursor. A subscription then wakes one time with `resync: true`, not
  one time for each lost transition; its body carries `ids`, the ids
  the catch-up found for each kind (at most 1 000 for one kind). The
  catch-up is read one time for each different caller among the
  listeners of that kind (R-14.5), with that caller as `peer_caller`,
  at most 8 reads at one time, and the serving engine narrows each read
  (R-14.32). Each listener gets only the ids of the read of its own
  caller; the listeners of the engine itself keep the one read with no
  caller. The local engine keeps the time of the cursor beside its seq: the `at` of
  the newest frame it took, or the time of its first take. A gap mark
  is stored with the time before the batch that brought it.
  `updated_after` (an RFC 3339 time) is a built-in param of the
  collection query of every kind: it names the rows with a transition
  logged after that time, and the other filters and the sight of the
  caller apply as to any filter. The serving engine reads it off its
  transition log (`waymark10_transitions`, index `ix_wm10_t_at`), so no
  kind's table carries a new column or index for it, and no kind gets a
  new fingerprint. The log is not pruned, so every time has an answer.
  A write that changes a row without a transition (the maintainer's
  derived facts, `update-data!`) is not in the answer; no frame is sent
  for it either.
- **R-14.10** *What the local engine stores.* It stores a frame in
  `peer_event` until the wake runs, then deletes it. It stores no other
  data of the frame. A frame with no contributor is not stored.
- **R-14.11** *Back-pressure, remote to local.* When `peer_event` has
  more than **5 000** frames for one peer, the local engine answers 429
  with `Retry-After`. The serving engine then stops sending and keeps
  its cursor. No frame is lost. A lag over the replay limit becomes a
  gap (R-14.8).
- **R-14.12** *Back-pressure, local to remote.* The serving engine
  sends at most **60** batches each minute for each peer. It sends at
  most **8** batches at the same time over all peers. A peer that is
  behind gets the next batch after the others.
- **R-14.13** *The cost.* The remote engine makes N transitions each
  minute. A frame is at most 512 bytes. A batch adds about 600 bytes
  of signed headers.
  - The local engine listens for nothing: no frame. Direct mode costs
    two empty long polls each minute, about 1.2 KB, for each value of N.
    Poll mode costs nothing more than the call poll.
  - The local engine listens for one kind with share f of the
    transitions: f·N frames, at most f·N·512 bytes, in at most 60
    batches. Example: N = 1 000, f = 0.05: 50 frames, at most 26 KB
    each minute.
  - The local engine listens for all permitted kinds with share p:
    p·N frames. Example: N = 1 000, p = 1: at most 512 KB each minute,
    about 8.5 KB each second, in at most 60 batches.
  - R-14.12 limits each case to at most 6 000 frames each minute for
    each peer. Above that, the lag grows, and R-14.8 applies.

### 14.2 Refs between engines

- **R-14.14** A local field with an `x-ref` can name a remote kind:
  `blocked_by: ["laptop~ticket:7d1e…"]`. The guard
  `names-a-row-that-stands` reads the remote row through the forward,
  as the caller, at write time. The ref must be visible to the caller.
- **R-14.15** *The read.* A guard reads a remote ref through one
  function, `ref-state`, with a limit of **5 seconds**. It answers one
  of three values:
  - `known`, with the state and the version;
  - `gone`: the remote engine answered 404, or the row is out of the
    grant (the remote engine answers the two in the same way);
  - `unknown`: the peer is away, or the read timed out.

  The read is made BEFORE the write opens its transaction. The engine
  reads each remote ref the input holds, and each one the kind's
  `:remote-refs` names (on an ask: its own blockers, and those of the
  asks that wait on it), one time each, in parallel when there is more
  than one, with the same limit. Inside the transaction a guard gets
  the value that was read. No guard and no handler calls another engine
  inside a transaction, and `ref-state` refuses to run in one; a guard
  that asks for a ref that was not read before is a defect. The value is
  as old as the start of the write, at most the limit of the read: a ref
  is still judged at write time (R-14.14). The release of R-14.17 and
  the re-read of R-14.19 follow the same rule: read first, then open
  the transaction.

  A write that runs inside another write's transaction reads nothing:
  it gets what the outer write read. The outer write reads, with its
  own refs, each remote ref it can know before its transaction opens:
  those its input holds, at any depth, and those its `:remote-refs`
  names. A guard of the inner write that asks for a ref that was not
  read does not throw. It refuses with a sentence that names the ref
  and says that this door cannot judge a ref to a row of a peer, and
  the outer transaction rolls back as it does for each other refusal.
  The paths:
  - `invoke-in!` and `create-in!` (the claim, the cascade of expire, a
    close that releases its leases, work-over running finish) run in a
    transaction their caller has opened: a remote ref refuses.
  - A ctx `:rehearse` of a door inside a write: a ref that the rehearsed
    input holds rides the input of the outer write, so it was read with
    it and is judged; a ref that only the target's stored row names
    refuses.
  - `create-mints!` runs no create guard and `adopt!` runs no guard, so
    neither judges a ref and neither reads one.

  On each other path, a ref that was not read still throws, so a new
  path is found by a test.
- **R-14.16** *A guard and `unknown`* (D-17). A guard that reads a ref
  declares `:on-unknown`: `:refuse` (the default) or `:warn`. A refusal
  names the remedy *"Try again when laptop is connected."* A warning is
  advisory; `acknowledge_warnings` lets the caller go on. Example:
  `the-blockers-are-open-and-not-itself` declares `:warn`, because to
  block is safe. On a ticket, `complete` reads no ref: the doors that
  read the blockers are `block`, `unblock`, and the release the engine
  makes when the last blocker ends. The guards on main that read a ref:
  - `names-a-row-that-stands`, the wall on each door with a ref field.
    It keeps `:refuse`, unless the field declares
    `:ref-on-unknown :warn`; the ticket's `blocked_by` on `block` does.
  - `the-blockers-are-open-and-not-itself` on `block`: `:warn`.
  - `the-remote-blockers-are-read` on `unblock`: `:refuse`. A ticket
    that waits on a remote ticket its peer cannot answer stays blocked.
  - The release reads with no caller, and it does not release on
    `unknown` (R-14.17).
  `the-merge-order-makes-no-cycle` and `the-parent-is-not-waited-on`
  read local rows only.
- **R-14.17** *Changes to the remote row.* The ref adds its kind and
  its actions to the listen set (R-14.1). A frame on the row wakes the
  local subscriptions on it. Example: a subscription hears `complete`
  on `laptop~ticket` and unblocks the local ticket. A frame that says a
  remote blocker moved runs the release a local blocker's ending runs.
  The release reads the ref first: on `unknown` it does not release,
  and it runs again on the next frame from the peer, or on a gap, when
  the catch-up stands for the frames that were lost.
- **R-14.18** *A deleted row.* This engine deletes no row: a purge
  keeps the row, and its transition crosses as a frame like each other
  transition. Protocol 1 sends no delete frame, and the action name
  `-delete` is reserved (R-13.6). A ref reads `gone` only from
  `ref-state`: a 404 of the remote engine, or a row out of the grant.
- **R-14.19** *A row that goes out of the grant.* Three rules:
  1. *Who is told.* The cue goes to the owner of the local row when the
     row has one; if it has none, to the member who made the row (for a
     ticket, `filed_by`); if that is not a member of this engine, to
     nobody, and the row page still shows the text.
  2. *When the frame is sent.* The serving engine sends one `regrant`
     frame, `{"regrant": {"kind"}}`, for each listened kind on each
     change of the serve scope of a live peer, narrower or wider.
  3. *When no frame can be sent.* After a revoke of the serve grant, a
     pause or a retire, the serving engine sends no frame (`frames-after`
     has no serve visibility), and no frame is necessary: the local
     engine learns it from the link. The next call or the next events
     exchange is refused with a 403 `peer-not-served`. On that report
     the local engine runs the same re-read of its refs, one time for
     each kind, as for a `regrant` frame, and again only after a batch
     came from the peer. A peer that is paused or away makes a ref read
     `unknown` (R-14.15). A peer row that is retired on the local engine
     makes its refs read `gone`.

  For a `regrant` frame, and for the report of rule 3, the local engine
  reads its refs of that kind again with `ref-state`. A ref that reads
  `gone` stays in the field as text: the engine does not remove it, and
  does not release the row because of it. The row page shows *"gone
  from laptop"* for that ref, with the name of the peer (the envelope's
  `gone` block), and the member of rule 1 has a cue in `held`. When the
  ref reads `known` again, the cue goes. Protocol 1 has no delete frame
  (R-14.18).

  The record of the refs that read `gone` is stored: a table of the
  store beside `peer_event` keeps the peer, the local kind and row id,
  the field, the ref and the time it read `gone`. It is not a kind and
  adds no law revision. So the text and the cue stay through a restart
  of the engine, with no frame and no link report in between; the
  engine does not read the remote refs again at start, since the peer
  can be away then. A row leaves the record when the ref reads `known`
  again, when the local row drops the ref, and when the peer is
  retired.
- **R-14.20** `parent` on a remote kind follows the same rules. A
  local child of a remote parent is permitted, by the write rule of
  R-14.14. A remote child of a local parent is a row of the remote
  engine, and its rules apply. A guard that reads the children of a row
  reads local rows only.

### 14.3 Views, dashboards, and stored queries

- **R-14.21** A saved view on a remote kind is a *stored query*: a
  local row with `{kind, filter, sort, fields}`. The local engine checks
  the filter keys and sort keys against the published `filters` at
  save time.
- **R-14.22** The remote engine answers each stored query live, through
  the forward, as the viewer. The local engine keeps no result.
- **R-14.23** A dashboard tile on a remote kind is a stored query. The
  local engine runs the tiles of each peer in parallel, each with a
  limit of 5 seconds. A count tile uses `rows=none`. A tile of an away
  peer shows `away` and `seen_at`.
- **R-14.24** A promise check and a watch cue on a remote kind are
  stored queries. A measure does not take a remote kind in this
  version (R-14.35). A check that gets `unknown` records `unknown`, not
  a failure.
- **R-14.25** When the published `filters` of a kind change and a
  stored query names a filter that is gone, the stored query answers a
  refusal that names the filter. The local engine shows it on the
  view.

### 14.4 in_flight and held between peers

- **R-14.26** `waymark_in_flight` without `kind` answers the local rows
  and a fan-out. The local engine sends the forwarded in-flight request
  to each connected peer that the caller can use, in parallel, with the
  filters of the caller (`domain` and `holder` with the prefix
  removed).
- **R-14.27** *Limits.* Each peer gets **3 seconds** and **100 rows**.
  At most **8** peers are asked at the same time.
- **R-14.28** *The answer.* Each remote row has `peer`. Each remote
  holder has the prefix (`laptop~code-seat`). The answer has `peers`:
  `{"answered": […], "away": […], "timed_out": […], "truncated":
  […]}`. It names each peer that did not answer.
- **R-14.29** `waymark_held` answers the local cues and a fan-out with
  the same limits. For each peer, the local engine asks for the held
  calls of `peer:<id>` whose `peer_caller.principal` is the caller. A
  watch whose cue is a stored query on a remote kind runs that query.

### 14.5 Narrowing (D-5)

- **R-14.30** The serving engine holds the narrowings, on the serve part
  of its peer row: `narrowings`, a list of `{caller, scope}`. `caller`
  matches `peer_caller.principal` or `peer_caller.acts_for`. `scope` is
  a scope with `ids`, `filter`, `fields` and `in_domain`, as on a
  local grant.
- **R-14.31** A person on the serving engine writes them with
  `restate`. Each `scope` must be within `serve_scope`. A narrowing
  never widens. Thus a change of narrowings never moves the row to
  `proposed`.
- **R-14.32** At each request, the serving engine finds the narrowing
  that matches the caller and judges the call under the serve grant
  narrowed by it. With no match, the serve grant applies whole. When it
  makes a frame, it judges the row one time for each narrowing, under
  the serve grant narrowed by it, and names in the frame's `hidden_from`
  each caller whose narrowing does not read the row (R-14.5). The
  serving engine trusts the local engine to apply that list, as it
  trusts it to name `peer_caller` (R-14.34).
- **R-14.33** *One policy layer.* The serving engine writes each
  narrowing and enforces it. The local engine writes no narrowing on a
  remote kind (R-8.2).
- **R-14.34** *The limit of trust.* `peer_caller` is the word of the
  local engine (R-10.2). A dishonest local engine can name a caller
  with a wider narrowing. It cannot go past the serve grant. Thus a
  narrowing protects against mistakes of an honest local engine, not
  against a hostile one. The serve grant protects against a hostile
  one.

## 15. The build plan (O)

Each piece is one pull request with its own done-when. The pieces are
in the sequence of their dependencies. The harness from piece 3 on is
two engines in one test JVM, each driving the other through the
`:handler` option of `waymark10.client`.

1. **The shared approval part.** The `:outside-principal` key and its
   expansion (§ 1.3). `integration` declared through it (R-1.22,
   R-1.23b). Files: `resource.clj` (the registry of key expanders,
   R-1.17d), `server/outside_principal.clj` (new: the guards, the birth
   step, the `approve` handler and the expansion),
   `server/integrations.clj`,
   `test/waymark10/outside_principal_test.clj` (new).
   *Done when* the normalized declaration of `integration` is equal
   before and after (R-1.23), each line of R-1.23a has the home that
   it names, `resource.clj` requires no `waymark10.server` namespace,
   and the integration tests pass with no change.
2. **The outside principal registry.** `outside-principal?` and the
   registry of prefixes; the guards of R-1.25; a check of each line of
   R-1.24. Files: `server/integrations.clj`,
   `server/outside_principal.clj` (made in piece 1; this piece adds
   the registry).
   *Done when* a principal `peer:x` cannot propose or approve an
   integration, and `stale-caller?` still refuses it.
3. **The `peer` kind and the pairing.** The kind (§ 1.1, § 1.2) with
   its key pair, the pairing code and `pair` (R-1.27 to R-1.30), the
   general signature check (R-2.1), `hello` (R-2.2), and `rotate`
   (R-1.31). Files: `server/peers.clj` (new),
   `server/routes/peers.clj` (new), `server/routes/relays.clj`,
   `modules.clj`, `test/waymark10/peers_test.clj` (new).
   *Done when* two engines pair in the two steps of R-1.32, each row
   reads `connected`, and a rotate completes with no person on the
   other engine.
4. **The surface.** The publication, the hash and its exclusions, the
   `publish` move, the rate limit and the dark doors (R-4.1 to R-4.13);
   the merge into discovery. Files: `server/peer_surface.clj` (new),
   `server/router.clj` (one call), `server/peering/remote.clj` (new;
   the serving side, which the first revision named `far.clj`),
   `test/waymark10/peering_remote_test.clj` (new; the first revision
   named it `peering_far_test.clj`).
   *Done when* the local discovery lists `laptop~ticket`, a power that
   goes dark ten times makes no publication and no log entry, and a
   changed surface is one logged move.
5. **Reads.** The mount (R-5.1, R-5.2); the two modes of the link
   (R-2.4 to R-2.13); the rewrite (§ 6); sight by the local grant (§ 8);
   the owner rule, the member limits, the name rule and the admin
   doors (R-10.6 to R-10.9); the serve bound (R-10.8).
   The MCP door (R-5.9): the kind lookup, the paths of the tools, and
   the route sets of its router.
   Files: `server/peer_calls.clj` (new), `server/routes/peers.clj`
   (the mount, in its `:static` bucket), `server/outside_principal.clj`
   (the option `:manager-doors`, R-1.17f), `server/peering/remote.clj`,
   `server/grants.clj`, `server/discover.clj`, `server/engine.clj`,
   `server/mcp/wire.clj`, `server/mcp/read.clj`, `server/mcp/act.clj`,
   `server/mcp/surface.clj`.
   *Done when* `waymark_schema`, `waymark_query`, `waymark_get` and
   `waymark_history` on `laptop~ticket` answer remote rows in each
   mode; a caller without the scope finds the kind absent; a second
   member is refused the peer of the first.
6. **Writes.** Invoke with dry_run, confirm, warnings, fences, bulk and
   `at` (R-5.5); pursue (R-5.6); `peer_caller` and `why` on the remote
   log (R-9.1 to R-9.4); the ambiguous write and `peer_attempt` (R-9.6,
   R-9.7). Files: `server/peer_calls.clj`, `server/peering/remote.clj`,
   `server/invoke/rows.clj`, a migration for `peer_attempt`.
   *Done when* a remote refusal with a remedy gets to the local caller
   rewritten, a confirm door refuses without the remote sentence and
   runs with it, and a write with a lost answer replays.
7. **Powers.** The HTTP power routes (R-7.1); the merge into
   `waymark_powers` (R-7.2); the `~` split (R-3.3); the forward (R-7.3);
   the held answer (R-7.4, R-7.5). Files: `server/routes/powers.clj`
   (new), `server/mcp/gate.clj`, `server/mcp_servers.clj`,
   `server/peer_calls.clj`. *Done when* `waymark_power` on
   `laptop~emila__read` answers the remote tool, and a `person` power
   answers `held`.
8. **Events.** The listen set and its contributors, the frame, the
   batches, the cursor, the replay and the gap, the back-pressure
   (R-14.1 to R-14.13); subscriptions, seat wakes and promises on
   remote kinds. Notice rules, notifiers, jobs, quests and walkthroughs
   refuse a remote kind in this version (R-14.35).
   Files: `server/peering/events.clj` (new), `server/peering/remote.clj`,
   a migration for `peer_event`, the contributor registration in each
   feature. *Done when* a local subscription on `laptop~ticket` wakes on
   a remote `complete`, a peer with an empty listen set gets no frame,
   and a 25-hour absence ends in one gap and one `resync` wake.
9. **Refs.** Two pieces.
   - **9a.** `ref-state` and the three answers, `:on-unknown` on ref
     guards, the write rule, `parent`, and the release (R-14.14 to
     R-14.18, R-14.20). Files: `waymark10/ref_wall.clj` (new),
     `server/peering/refs.clj` (new), `factorykit/ask.clj`, the
     ticket's guards. *Done when* a local ticket blocked by a remote
     ticket is released when the remote ticket completes, `block` with
     a remote ref warns while the peer is away, and `unblock` refuses
     with the retry remedy while the peer is away.
   - **9b.** The regrant frame, the text *"gone from laptop"* on the
     row page, and the cue in `held` (R-14.19).
10. **Stored queries.** Views, tiles, checks and watch cues on remote
    kinds (R-14.21 to R-14.25); a measure refuses one (R-14.35). *Done when* a dashboard with a
    local and a remote tile shows the remote tile as `away` while the
    peer is away.
11. **The fan-out.** in_flight and held across peers (R-14.26 to
    R-14.29), and the held call of R-7.6. *Done when* in_flight names
    an away peer under `peers.away` and answers the local rows.
12. **Narrowings.** R-14.30 to R-14.34 on the serving engine.
    *Done when* a narrowing on one caller hides rows from that caller
    only, and a narrowing wider than `serve_scope` is refused.
13. **The UI.** The kind source (R-12.1), then the nav, lists, rows,
    forms and the away banner (R-12.2 to R-12.7). This piece can split
    into two pull requests: the kind source with the local source only,
    then the remote source. *Done when* a person completes a remote
    ticket from the UI of the local engine.
14. **Notes.** The MCP instructions on peer text (R-10.3),
    `docs/agent-notes.md` and the vocabulary.

**The seams.** A seam lets a later piece land without a new build of an
earlier piece.
- Protocol 1 reserves the reverse leg of the long poll for events
  (R-14.6). Piece 5 builds the leg with no frames. Piece 8 adds frames.
- The call has `type` (R-2.4). A later protocol can carry relay calls
  on the same link (R-13.6).
- The grammar keeps names with more than one `~` (R-3.5, R-11.7). Chains
  can land with no change to names.
- `ref-state` answers three values from piece 9 on. A later guard uses
  it with no change to the read.
- The kind source of the UI has one interface (R-12.1). The remote
  source lands with no change to the pages.
- `listen-set` takes contributors (R-14.2). A new feature registers one
  with no change to the event leg.
- `admits?(peer, caller)` has one branch for each `audience` value
  (R-10.10). The value `team` lands as one branch and one field.
- `:outside-principal` takes its decider and its scope author as
  parameters (R-1.16). A third outside kind uses the key with no change
  to the expansion.

## 16. A worked example, on the wire

The local engine is the hosted engine (`name: "kopsa"`). The remote
engine is the laptop, which the hosted engine calls `laptop`. The
laptop serves `ticket`, and a door server `emila` whose `mail.send`
power has approval `person`. The serve scope of the laptop for the
hosted engine grants `ticket` (read, `complete`, `unblock`),
`held_call` (read) and `mail.send`. On the hosted engine, the grant of
a seat names `laptop~ticket` with `["complete"]` and
`laptop~mail.send`. The owner of the peer is the person that the seat
acts for. The laptop dials (poll mode). The bodies are short; `…`
marks a cut.

**1. The laptop publishes** (laptop to hosted, signed):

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

**2. The seat discovers** (`waymark_discover` reads the well-known
document of the hosted engine):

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

`laptop~held_call` is absent. The laptop granted it, but the grant of
the seat does not name it.

**3. A query** (`waymark_query kind "laptop~ticket" filter {state:
"open"}`). The hosted engine judges sight, then queues the call. The
long poll of the laptop takes it:

```http
GET /api/-/peers/5c0a…/calls?wait=30          (laptop to hosted, signed)

→ 200 {"calls": [{"id": "c-41", "type": "request", "method": "GET",
                  "path": "/api/tickets", "query": "state=open",
                  "headers": {"accept": "application/json"}, "body": null,
                  "caller": {"principal": "type=seat; id=02ee…",
                             "seat": "name=code-seat; id=02ee…",
                             "acts_for": "coljamkop", "sitting": "4bef…"}}]}
```

The laptop runs `GET /api/tickets?state=open` through its router as
`peer:77b2…`. It judges the call under its serve grant, then posts:

```http
POST /api/-/peers/5c0a…/calls/c-41             (laptop to hosted, signed)

{"status": 200, "headers": {"content-type": "application/json"},
 "body": "{\"items\": [{\"id\": \"7d1e…\", \"kind\": \"ticket\", \"state\": \"blocked\",
          \"links\": {\"self\": \"/api/tickets/7d1e…\"}, …}], …}"}

→ 200 {"id": "c-41", "landed": true}
```

The seat reads the page rewritten: `"kind": "laptop~ticket"`,
`"self": "/api/-/via/laptop/tickets/7d1e…"`.

**4. An invoke that the laptop refuses with a remedy**
(`waymark_invoke kind "laptop~ticket" id "7d1e…" action "complete"`):

```http
(queued)  POST /api/tickets/7d1e…/-/complete
          idempotency-key: peer/kopsa/0f3c…
          body {"close_reason": "Merged as PR #812."}

(laptop posts) {"status": 422, "headers": {"content-type": "application/problem+json"},
                "body": "{\"title\": \"Refused\", \"guard\": \"not-blocked\",
                         \"detail\": \"A blocked ticket cannot complete.\",
                         \"remedies\": [{\"door\": \"ticket.unblock\",
                                        \"href\": \"/api/tickets/7d1e…/-/unblock\"}]}"}
```

The seat gets the refusal as the laptop wrote it. The remedy is
rewritten to `laptop~ticket.unblock` at
`/api/-/via/laptop/tickets/7d1e…/-/unblock`. The grant of the seat
names only `complete`. Thus `waymark_pursue` stops at that door: the
local grant of the seat blocks it, not the serve grant. The log of the
laptop records nothing, because nothing moved. A move that lands reads
actor `peer:77b2…` and `peer_caller {peer: "kopsa", principal:
"type=seat; id=02ee…", …}`.

**5. A power that the laptop holds for a person**
(`waymark_power tool "laptop~emila__send" arguments {to, text, why}`).
The hosted engine splits at `~` (R-3.3). It finds `emila__send` under
`laptop~mail.send` in the surface. The grant of the seat permits it.
The hosted engine queues `POST /api/-/powers/emila__send`. The power
door of the laptop holds the call and posts `{"status": 200, "body":
"{\"held\": true, \"held_call\": \"a9e4…\", \"note\": \"waiting on a
person's tap\"}"}`. The seat reads:

```json
{"held": true, "held_call": "laptop~held_call:a9e4…",
 "note": "waiting on a person's tap", "peer": "laptop"}
```

The person taps Allow on the laptop. The seat sees the held call in
`waymark_held` through the fan-out (R-14.29).

**6. An event** (the hosted engine listens for `complete` on
`laptop~ticket`, because a local ticket is blocked by `7d1e…`):

```http
POST /api/-/peers/5c0a…/events                (laptop to hosted, signed)

{"after": 88120,
 "frames": [{"seq": 88121, "kind": "ticket", "id": "7d1e…",
             "action": "complete", "from": "open", "to": "done",
             "at": "2026-12-05T09:01:02Z", "version": "v13", "wake": {}}]}

→ 200 {"cursor": 88121}
```

The local subscription hears `complete` on `laptop~ticket` and unblocks
the local ticket. The hosted engine then deletes the frame.

## Requirements whose meaning changed

The new language changed the text of each requirement. These
requirements also changed their meaning:

- **R-1.1** adds `integration` to `not`.
- **R-1.2** makes the name unique on the whole engine (D-16).
- **R-1.3** was the public key that a person typed. Now the pairing
  writes it, and the field is `peer_public_key`.
- **R-1.4** adds the person of the creating agent.
- **R-1.6** renames the read-time field from `peer` to `link`.
- **R-1.7** renames `far_name` to `remote_name`.
- **R-1.9** takes its states from `:outside-principal`. The first
  revision had only `live` and `retired`.
- **R-1.10** adds that a peer principal never creates a peer.
- **R-1.11** to **R-1.15** were the changes to `integration`. Now they
  are the two parts, `url` and the keys of the `peer` row.
- **R-1.16** was the setup in five steps. Now it is the
  `:outside-principal` key. The setup is R-1.32 to R-1.34.
- **R-1.17** to **R-1.34** are new.
- **R-2.1** reads `peer_public_key` and `previous_peer_key`.
- **R-2.2** adds `clock`.
- **R-2.4** adds `type`, and is the poll mode only.
- **R-2.7** runs the call as `peer:<id>`, not `integration:<id>`.
- **R-2.11** was the poller of the remote engine. Now it is the loop of
  the engine that has the `url`.
- **R-2.12** and **R-2.13** are new.
- **R-3.5** is new.
- **R-4.1** and **R-4.2** read as `peer:<id>`.
- **R-4.9** to **R-4.13** are new.
- **R-5.8** fans out without `kind`.
- **R-7.5** sees `peer:<id>`.
- **R-7.6** shows the held call in `waymark_held`.
- **R-8.6** widens the serve grant with a restate of `serve_scope`.
- **R-9.1** names `peer:<id>`.
- **R-9.2** names the record `peer_caller`, not `via`.
- **R-9.4** names `router/move-why`.
- **R-10.5** adds the cursor, the frames and the stored queries.
- **R-10.7** to **R-10.10** are new.
- **R-11.1** uses one row on each engine.
- **R-11.3** names `peer:<id>`.
- **R-11.4** to **R-11.7** are new.
- **R-12.1** was "the UI skips remote kinds". Now it is the kind
  source. **R-12.2** to **R-12.7** are new.
- **R-13.3** to **R-13.6** are new.
- **R-14.1** to **R-14.35** are new. Section 14 was a list of parts
  that the first version left out.
