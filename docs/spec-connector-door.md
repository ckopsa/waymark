# Spec — the connector door: a person's tool at the MCP surface (waymark-kkx)

**Thesis.** The MCP surface already makes any waymark engine drivable by
an agent that can present a bearer and a grant header. The claude.ai
custom connector is an agent that can present a bearer and *nothing
else*: it learns where to log in by OAuth discovery, it logs the
**person** in, and it cannot set `X-Waymark-Grant`. Three small things
make that client a first-class caller without loosening one law: the
engine says where its authorization server is; every 401 points at that
document; and a token minted through a connector client resolves to a
**delegate** — an agent acting for the person, wearing a grant the
engine reads off its member row because no header will ever carry it.

## Why this door, in the owner's own words

The three most product-shaped specs in this tree diagnose the same
thing. The feed opens with *"a person who opens the app, reads a table,
and closes it"*; the addressed notice says *"one place nobody looks at is
not obviously better than three"*; the outcome menu says time follows the
friction gradient, not the values. Every answer so far built another
surface **inside** waymark that the person has to go to. The one surface
the owner goes to without being asked is the conversation with Claude.
This spec puts the reading where the reader already is, and it does so
as a *client* of the engine, not a new mechanism inside it: waymark stays
the policy engine over the household's data; Claude becomes one more
principal at its door.

## Epistemic status

Low novelty, one real decision. The protected-resource document and the
challenge header are RFC 9728 plumbing. The delegate is the guest door's
own shape — a principal whose worn grant rides the principal rather than
a header (`oidc-rp/resolve-session` and `:session-grant`, the
`standing-grant-for` courtesy at `/auth/agent`) — applied to a bearer
that arrives with no session. What is genuinely decided here is **who
Claude is at the door**, and the answer is written down in § 3 so it is
chosen rather than tripped over.

Two facts checked against the current docs before writing, because they
bound the claim:

- Custom connectors accept a **static bearer header** in beta, so the
  door could be wired today with a long-lived token. The house has no
  long-lived credential by law (`spec-standing-agent.md`: *every
  credential still expires*), so OAuth stays the shape.
- Custom connectors reach the claude.ai apps (web, desktop, mobile).
  They reportedly do **not** yet reach Claude Code on the web, where
  only first-party connectors are attached. This door lands in the chat
  app, which is the side-by-side picture, not in a remote coding session.

One thing could not be verified: whether claude.ai's client tolerates a
server that answers **405 to the stream GET**. The spec allows it; if the
client does not, the streaming half is `spec-mcp-surface.md`'s own
recorded punt and becomes the first fix.

## What exists

- `routes/mcp.clj` — `POST /api/-/mcp`, stateless, JSON-RPC 2.0, the
  2025-06-18 revision negotiated; the GET is the deliberate 405.
- `oidc.clj` — the bearer resolver: RS256 against the issuer's JWKS,
  audience checked, claims → `Principal`. Every refusal is one 401
  carrying `WWW-Authenticate`.
- `oidc_rp.clj` — the browser flow, the agent doors, and `wrap`, which
  under `:require-auth?` closes the surface to anonymous requests except
  a named list of doors that exist precisely for the caller holding
  nothing yet.
- `router.clj` `wrap-identity` — principal, members gate, and visibility
  resolve once. A named **agent** presenting no grant gets the bootstrap
  surface (waymark-rci): the asking door and the vocabulary to ask with,
  never full sight. A human presenting no grant runs unscoped.
- `members.clj` `gate!` — first sight provisions a durable (`idp`) row
  through the registrar; `provision!` stamps `:subject`.
- `grants.clj` — `standing-grant-for` (newest accepted-or-offered grant
  for an audience) and `accept-as-audience!` (the first-arrival
  courtesy), both already public for the guest door.
- Keycloak (`domestic-realm`) is the authorization server. It serves
  `/.well-known/openid-configuration` and
  `/.well-known/oauth-authorization-server` per realm, PKCE S256, refresh
  tokens; the engine's audience arrives on a token through a client
  scope with an audience mapper (`scripts/agent-client.sh` attaches it).

## The design

### 1. The engine names its authorization server (RFC 9728)

`GET /.well-known/oauth-protected-resource` and the path-inserted
spelling `GET /.well-known/oauth-protected-resource/api/-/mcp` answer the
same document:

```json
{"resource": "https://work.kopsa.info/api/-/mcp",
 "authorization_servers": ["https://keycloak.kopsa.info/realms/domestic-realm"],
 "bearer_methods_supported": ["header"],
 "resource_name": "waymark",
 "scopes_supported": ["waymark-workqueue10"]}
```

Both live in the **mcp module's static routes**: the document is the
MCP door's own metadata, so a deployment assembled without `:mcp` has no
resource to advertise and the address is nobody's. The resource is
`:app-url` + `/api/-/mcp`; the authorization server is the browser-facing
issuer when the deployment splits issuers, because the client that reads
this lives outside the LAN; `scopes_supported` is
`WAYMARK10_OIDC_RESOURCE_SCOPES` and is omitted when unset. **Without
`:app-url` the route answers 404**: an engine that cannot name itself
advertises nothing.

`oidc-rp/wrap` adds the well-known prefix to its open list. Under
`:require-auth?` discovery must stay reachable by the anonymous, because
discovery is how the anonymous stop being anonymous.

### 2. Every 401 says where to start

`oidc/challenge` is now the one spelling of `WWW-Authenticate`:

```
Bearer realm="waymark", error="invalid_token", resource_metadata="https://work.kopsa.info/.well-known/oauth-protected-resource/api/-/mcp"
```

`error` rides only when a credential was presented and refused. The
three 401s that used to disagree — the bearer resolver's, the MCP
route's anonymous refusal (which carried no challenge at all), and
`require-auth`'s — all read it. Without `:app-url` the parameter is
absent and the header is what it was.

### 3. Who Claude is at the door: the delegate

The connector logs the **person** in. The token's `sub` is the owner,
its `actor_type` is human, and today's resolver would hand Claude the
owner's unscoped sight while the router's own sentence — *a named agent
NEVER runs unscoped* — is bypassed by a claim on a token. The fork:

- **(a) Claude is the person.** Zero engine change. Every law about
  leashes, grants and audit is silent for this caller, and the transition
  log records the owner tapping things the owner never saw. Rejected.
- **(b) The connector client is one agent for everybody.** A single
  member row shared by every household member who connects. Sight cannot
  be per person, and the roster cannot say who Claude was acting for.
  Rejected.
- **(c) One delegate per (tool, person).** Chosen. A token whose `azp`
  names a client in `:delegate-clients` resolves to an **agent**
  principal with id `<client>:<sub>`, display `<Tool> for <Person>`, no
  roles from the credential, and `:acts-for` = the person's subject. The
  members gate provisions it at first sight like any durable identity
  (`provenance` "idp", `acts_for` stamped by the registrar and by nobody
  else — the `:subject` write fence, made real for one more field). In
  `:invited-only` mode the delegate is admitted exactly when its person
  is an active member: the person's membership is the invitation.

Then `wrap-identity`, finding no header and no session grant on a
principal that **has** an `:acts-for`, reads `standing-grant-for` on the
delegate's own id, accepts a still-offered one as the audience (the
guest door's courtesy), and wears it. Nothing standing means the
bootstrap surface, exactly as for any agent. So the loop is the house's
own: Claude connects, sees the asking door, files an `approval_request`;
the owner approves it in the feed; the next call wears the grant. Scope
still only widens through a human verdict, the roles stay with the
person, and an agent holding `recovery-admin` — the one thing
`members.clj` says must never be minted — cannot arrive through a
credential.

The worn grant narrows the rows, never the names (waymark-kkx.6).
A presented grant narrows well-known to its own kinds, on the
argument that the agent wanting the vocabulary back drops its header
for one read; a delegate never presented one and cannot drop it, so
`worn-visibility` keeps the bootstrap flag that leaves the full
kind/action vocabulary at well-known. Without it the asking loop
closed after the first grant: Claude could not name a kind it had
not been granted.

Why the lookup is limited to delegates and not every grantless agent: an
agent that *can* present a header must. The engine looks for a grant only
on behalf of a caller that has no way to say which one it holds, so
waymark-rci's meaning for every other agent is untouched.

### 4. What does not change

The six tools, the grant projection of discovery, the Gate projection,
the confirm gate, the refusals. A delegate is an ordinary agent principal
by the time a tool runs; `mcp.clj` never learns the word.

## Recorded costs and punts

- **One grant query per delegate request.** `standing-grant-for` is a
  filtered read on `grant` by audience, limit 100, decoded. The guest
  door pays it once per session; the connector pays it per call because
  the transport is stateless. Acceptable for a household engine; a
  short-lived per-principal cache is the fix if it ever shows in a trace,
  and it must key on the grant's own revision so a revoke lands on the
  next call.
- **`acts_for` is a schema field, not a filterable one.** A filterable
  field becomes a generated, indexed column in the Postgres store, so
  promoting it would be a schema migration on every deployment for a
  question nothing asks over the wire yet. The row carries the fact; the
  roster's "which agents act for me" filter is one line and one
  migration away when somebody asks it.
- **No dynamic client registration.** Keycloak's anonymous registration
  needs trusted hosts or an initial access token, and claude.ai accepts a
  pre-registered client id and secret. One confidential client, minted
  once, is the whole registration.
- **The resource indicator is not enforced.** The client sends
  `resource=` on its token request (RFC 8707); Keycloak ignores it; the
  engine's audience check is the wall it was always. The document's
  `resource` is therefore descriptive. Enforcing it would mean teaching
  Keycloak to mint per-resource audiences, which is a realm decision, not
  an engine one.
- **Streaming stays punted.** See epistemic status.

## The engine answers Claude's registration (ticket 1d1f952a)

Given only the address, Claude registers itself (RFC 7591) at the
authorization server the protected-resource document names. Keycloak
refuses an anonymous registration, so a house that named its realm there
left a new owner at "Couldn't register with … sign-in service". The
engine therefore names ITSELF: RFC 9728 lists authorization servers by
issuer, and RFC 8414 § 3.3 says the metadata read at an issuer's
well-known address must carry that same `issuer` — so the only metadata
that can point at a registration endpoint on the engine is metadata
whose issuer is the engine. When the engine knows its external base URL
and a delegate client displayed `Claude`:

- the protected-resource document names the engine's base URL as its
  one authorization server;
- `/.well-known/oauth-authorization-server` (and
  `/.well-known/openid-configuration`) answers metadata with the engine
  as `issuer`, `registration_endpoint` the engine's
  `/api/-/oauth/register`, and `authorization_endpoint` and
  `token_endpoint` the realm's own (browser-facing issuer), PKCE S256,
  `token_endpoint_auth_methods_supported` `none`;
- the registration creates nothing: it answers the house's one
  pre-made Claude client id as a public client with the redirect URIs
  that client holds (`WAYMARK10_OIDC_CONNECTOR_REDIRECT_URIS`, default
  `https://claude.ai/api/mcp/auth_callback`), ignores what else it was
  asked, and refuses with a sentence a request whose redirect URIs are
  not among them. Each answer is one `waymark10 oauth: registration`
  line on the server's log.

The token the realm then mints carries the realm's `iss` and the
connector's `azp`, and is admitted as the person's delegate exactly as
before. This only works when the connector client is **public, PKCE
S256, exact redirect URI, consent on**: a confidential client would
need the secret nobody hands Claude. Without a Claude delegate the
realm stays the authorization server, as it always was.

**Solo engines** (no `:oidc`) serve none of this: there is no
protected-resource document, the new addresses answer 404, and the
MCP door's 401 names no metadata, so Claude cannot sign in to a solo
engine as a connector today, exactly as before this change.

## More than one connector client (ticket 77dff7fb)

The door serves a SET of connector clients, each with its own id,
display name, redirect URIs and confidential flag
(`oidc/connector-clients`). The Claude client of the settings above is
the first, unchanged: `WAYMARK10_OIDC_DELEGATE_CLIENTS`,
`WAYMARK10_OIDC_CONNECTOR_REDIRECT_URIS` and
`WAYMARK10_OIDC_CONNECTOR_CLIENT_SECRET_REQUIRED` keep their meaning.
`WAYMARK10_OIDC_CONNECTOR_CLIENTS` adds the others: entries split by
`;`, each `client-id|Display|uri,uri|words`. The fourth field is a list
of words with commas between them: `secret` when the client is
confidential, and exactly one of `mayor` or `no-mayor`, the client's
mayor flag (ticket efccef57) — `…|mayor`, `…|no-mayor`,
`…|secret,mayor`. An entry with neither flag word, with both, or with
a word the engine does not know stops the boot with a sentence that
names the entry. The Claude client of the old settings keeps its flag
on. An engine without the setting behaves as before.

- **Registration** answers the one client that holds every redirect URI
  the request names. When no client holds them all (one of each
  client's, say) it refuses with a sentence naming the URIs the request
  asked for.
- **Authorize and token** take any client of the set; the `redirect_uri`
  must be one that client holds, and a refusal names only its list. The
  wrapped state carries the client, so the callback checks the same
  list.
- **Exact match only.** A redirect URI is compared whole, never as a
  prefix or a pattern: Gemini's address carries the id of one person's
  connector, and a pattern would let another person's connector finish
  a sign-in. Two clients holding the same redirect URI stop the boot.
- **Identity.** The delegate is `<client id>:<sub>` as ever, displayed
  from the set: "Gemini for Colton". Which delegates are linked to the
  owner's mayor seat is the mayor flag's (below).
- **Metadata** answers when the set has one client or more.
  `token_endpoint_auth_methods_supported` is `none` when every client
  is public, `client_secret_basic` and `client_secret_post` when every
  client is confidential, and all three, `none` first, when the house
  has both.

### The mayor flag (ticket efccef57)

- `oidc/mayor-clients` names every client whose flag is on: the Claude
  client of the old settings always, and each entry that says `mayor`.
- On a house whose mayor seat names an `owner`, the owner's delegate
  through any of them is linked to that seat (`owner-mayor/link!`), as
  the Claude delegate alone was before: the owner's restate adds
  `connector:<client>` to the seat's `held_for`, and the engine mints a
  grant citing the seat for that delegate.
- Only the delegate that acts for the seat's owner is linked. A
  delegate of a different person gets no mayor grant, through any
  client.
- Each platform has its own grant, because each delegate
  (`<client id>:<sub>`) is its own audience. When the owner revokes one
  platform's mayor grant, the engine mints no new one for that platform
  (ticket 327e6937); the other platforms keep theirs.
- A delegate through a client whose flag is off starts on the bootstrap
  surface and asks for its scope.
- **One budget.** The mayor seat has one budget
  (`budget_usd_per_week`). Each platform that sits in it spends from
  that same budget: a second platform adds no money, and the seat's
  ledger counts every platform's sittings together.

### A house whose mayor seat has no owner

The main house's mayor seat carries no `owner`, so `link!` mints
nothing there, for any client. Its Claude delegate wears the mayor
through an approved seat ask (`approval_request` with `seat: "mayor"`),
and the seat's `held_for` names a model and
`connector:waymark10-connector-claude`. A seat ask needs the seat's
`held_for` twice: `model-may-sit` refuses an ask from a session the list
does not admit, and a seat grant is dark to a session outside it
(R-5.7). So a second platform works this way:

- `model-may-sit` lets through a full seat ask for the seat named
  `mayor` from a delegate of a client whose flag is on.
- When the person that delegate acts for approves the ask, the approval
  is enough: `owner-mayor/after-approve!`, which the router runs after
  the commit beside `grants/approval-effects!`, adds
  `connector:<client>` to `held_for` if it is not there, by a restate in
  the approver's name. The seat's log records it.
- An approval by anyone else mints the grant as before and leaves
  `held_for` alone, so that grant stays dark until a person restates
  the seat.

### Adding a second connector client (the mayor's steps)

1. **Keycloak.** The Keycloak door does not reach `domestic-realm`, so
   the owner makes the client:
   `scripts/connector-client.sh new gemini <tool-redirect-uri> Gemini mayor`,
   or the same by hand in the admin console. It is one PUBLIC client for
   the tool, e.g. `waymark10-connector-gemini`, shaped like the Claude
   client (PKCE S256, consent on, no secret), with the engine's
   audience scope as a default scope. Its valid redirect URIs hold ONLY
   the engine's callback, `https://work.kopsa.info/api/-/oauth/callback`:
   the engine carries the sign-in, so the tool's own address never meets
   the realm.
2. **The engine's environment.** In the env template of the workqueue10
   job in ckopsa/home-infrastructure (*Where the engine's environment is
   set*, below; it is not a Nomad variable), set
   `WAYMARK10_OIDC_CONNECTOR_CLIENTS` to name the client, the tool's
   redirect URI and the words, e.g.
   `waymark10-connector-gemini|Gemini|https://oauth-redirect.googleusercontent.com/r/user_bound_custom-mcp-<id>|mayor`,
   the exact address the engine's log names on a refused sign-in
   (`waymark10 oauth: authorize refused: redirect …`). The script
   prints this entry. Leave the Claude settings as they are.
3. **Redeploy**, then add the engine in the tool as a custom MCP
   connector. With the flag on and a mayor seat that names its owner,
   the owner's delegate is the mayor from its first call. With the flag
   on and a mayor seat with no owner, its delegate files a seat ask for
   `mayor` and the owner approves it in the feed. With the flag off, its
   delegate files its first `approval_request` for its scope.

## The ceremony (Keycloak and claude.ai — the owner's half)

1. **One PUBLIC client per tool**, e.g. `waymark10-connector-claude`
   (`scripts/connector-client.sh new claude` mints exactly this shape,
   and files no secret: the client is public). A second tool is a
   second client, made as *Adding a second connector client* says;
   sharing one client would make
   two tools one delegate wearing one grant (2026-09-02, when Gemini
   was pointed at Claude's client and Keycloak refused the redirect):
   public (client authentication off: no secret), standard flow on,
   client credentials off, PKCE S256, refresh tokens
   on, consent required (the login page then states what Claude is being
   given, which is the house's own posture), redirect URI exactly
   `https://claude.ai/api/mcp/auth_callback`. Attach the engine's
   audience scope (`waymark-workqueue10`) as a **default** scope, not an
   optional one: the connector cannot be relied on to request it, and a
   token without the audience is refused at the door.
2. **Session lifetime.** The engine's `authorize` always adds
   `offline_access` to the scope it sends Keycloak for a connector
   (`waymark10.server.oidc/offline-scope`), so Claude holds an offline
   refresh token. Its life is the realm's **Offline Session Idle**
   (30 days by default, renewed by each refresh) and, when enabled,
   Offline Session Max, not SSO Session Idle/Max (30 minutes and
   10 hours), which still govern the web UI's browser sign-in. A house
   that wants Claude to sign in again sooner shortens Offline Session
   Idle on the realm (or on the connector client's advanced settings).
   This needs `offline_access` among the client's optional client
   scopes and the person to hold the `offline_access` realm role; both
   are Keycloak's defaults. `spec-standing-agent` already says expiry
   is fine.
3. **Engine environment.**
   `WAYMARK10_OIDC_APP_URL=https://work.kopsa.info` (already set for the
   RP flow; now also read at the top level),
   `WAYMARK10_OIDC_DELEGATE_CLIENTS=waymark10-connector-claude=Claude`,
   `WAYMARK10_OIDC_RESOURCE_SCOPES=waymark-workqueue10`.

   For MCP Apps (`spec-mcp-apps.md` § 1), two more:
   - `WAYMARK10_MCP_APP_CLIENTS=<client-id>,...` lists the delegate
     clients whose host the owner trusts to keep its model away from
     app-only tools. For claude.ai that is `waymark10-connector-claude`,
     the id `scripts/connector-client.sh new claude` makes. It must be a
     subset of the delegate clients. Empty by default.
   - `WAYMARK10_MCP_APP_TICKET_SECRET` is the engine's own HMAC key for
     the per-render ticket (e.g. `openssl rand -base64 32`). Unset or
     empty, the three app tools are listed for nobody and the server
     logs one line at boot.

   Both are read in `waymark10.server.oidc/from-env`, so both need
   `WAYMARK10_OIDC_ISSUER` set.

   **Where the engine's environment is set:** the workqueue10 job's env
   in the home-infrastructure repo (rendered by terraform), and the two
   MCP Apps variables go beside `WAYMARK10_OIDC_DELEGATE_CLIENTS`
   there; secrets come from `terraform/secrets.local.json`. It is not a
   Nomad variable: `nomad/jobs/workqueue10/deploy` holds only
   `image_tag` (see `.github/scripts/dispatch-roll.sh`).
4. **claude.ai → Settings → Connectors → Add custom connector**: URL
   `https://work.kopsa.info/api/-/mcp` and nothing else — no client id,
   no secret (ticket 1d1f952a). Log in through Keycloak. The six tools appear, plus
   whatever Gate tools the grant admits.
5. **The first grant.** Claude, seeing only the asking door, files an
   `approval_request` naming read on the kinds it would consult (task,
   outcome and its pieces, insight, tickler, value, calendar events) and
   the light doors it would offer (start and done on a task, the
   tickler's three answers, accept and decline on an outcome piece). The
   owner approves it in the feed. Read-only first is the recommended
   posture. The planning chat's doors (`spec-dayplan.md` § *The
   planning chat*: `day_plan`, `block`, `span`, `decision` and their
   reads) are a second, anchored ask once the day-plan module stands —
   never `start`, `finish` or `skip` on a decision.

## Verification

- `oidc_claims_test` — a delegate token resolves to `<client>:<sub>`,
  type agent, no roles, display `<Tool> for <Person>`, `:acts-for` set;
  an `azp` nobody named is the person unchanged; a refused token's
  challenge carries `resource_metadata` when `:app-url` is known.
- `oidc_rp_test` — `from-env` reads the three new variables.
- `connector_door_test` (memory storage, no database) — both discovery
  addresses answer the document and 404 without `:app-url`; an anonymous
  MCP POST is a 401 pointing at discovery; a delegate's first sight
  provisions the bound row; the delegate is concealed until a grant is
  offered and wears it on the next request with no header; `acts_for` by
  hand is refused; `require-auth` leaves discovery open.
- The `mcp` conformance pack's `routes-mounted` obligation covers the
  two new static routes by construction.

## The experiment this door exists for

The feed spec defined the success metric before any of this: **actions
taken**, counted by prefix on the idempotency key, and it recorded that
the convention is still unplanted. The connector's first two weeks are
that experiment. Every invoke Claude makes from the conversation carries
a `claude/` prefix. A nonzero count says build the surface further; zero
says the problem is upstream, in what the composer stages, and no door
fixes that.

**Planted (waymark-kkx.5, 2026-09-02), with one respelling.** The
prefix is the *door's*, not the tool's: `mcp.clj` stamps
`mcp/<principal-id>/<nonce>` on every invoke and create it forwards,
idempotent or not (`mcp/origin-key`; the feed's `feed/<day>/<card>/
<nonce>` is the precedent, and `invoke/finish!` already stamps a
present key on the transition whatever the action's safety says). A
bare `claude/` could not tell the connector's delegates from Claude
Code presenting a bearer at the same door, and the count must; the
principal segment does — every delegate the connector minted is
`waymark10-connector-claude:<sub>`. The read is `mcp/actions-from-mcp`,
`actions-from-feed`'s sibling with the same bounded window and the
same `:reached-cap` honesty:

```clojure
(mcp/actions-from-mcp eng {:principal-prefix "waymark10-connector-claude:"})
;; → {:total … :by-principal … :by-kind … :by-action … :scanned … :reached-cap …}
```

A bulk `waymark_invoke` (`ids` or `items`) counts one action per row:
every item transition carries the call's key as a stamp while the
idempotency store keeps the one whole-call record (waymark-pywy.5;
docs/spec-mcp-surface.md § Many rows). A batch of fourteen sightings is
fourteen, not zero.

Two weeks from the day the connector goes live, that number is the
verdict.
