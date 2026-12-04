# Spec — relay: a row with a public key, and requests signed by it

**Thesis.** Some door servers sit on a network the engine cannot reach.
A *relay* is a machine beside them that calls the engine instead, and the
engine knows it by one thing: the Ed25519 public key it signs every
request with. The row holds the public key; the relay holds the private
one. Nothing else opens a relay's routes.

Relay epic 3636bb58. Piece 1 (this document's first revision) builds the
row and the signature check, with one route to prove it. Piece 2 puts the
door traffic behind the same check; piece 3 extends this spec again.

Code: `waymark10/src/waymark10/server/relays.clj` (the kind and the key),
`waymark10/src/waymark10/server/routes/relays.clj` (the check and the
routes), `waymark10/src/waymark10/server/relay_calls.clj` (the queue)
and `mcp_client/relay-client` (the third client). Tests:
`waymark10/test/waymark10/relays_test.clj` and
`waymark10/test/waymark10/relay_servers_test.clj` (piece 2).

## 1. The row

- **R-1.1** Kind `relay`, navigation tier `system`, core's (`:enroll
  :always`) beside `mcp_server`.
- **R-1.2** `name`: required; lowercase letters, digits and single
  underscores, at most 40. Unique among relays that are not retired (a
  partial unique index over `live` rows).
- **R-1.3** `public_key`: required. An Ed25519 public key, as base64 of
  its 32 raw bytes. Anything that does not decode to one is refused, at
  `create` and at `restate`. It is not a secret and shows raw.
- **R-1.4** `owner`: engine-written at birth — the person who made it, or
  the one the tool that made it acts for, as `runner_link.owner` is.
- **R-1.5** `seen_at`: engine-written. When the relay last made a valid
  signed request, to within thirty seconds: a request writes it only when
  it is older than that, by a maintenance write, as a runner link's
  `puller_seen_at` is.
- **R-1.6** `relay`: read-only, worked out at read time from `seen_at`:
  `connected` when seen within a minute, `away` when longer ago, `never`
  when not at all — the words of `runner_link.puller`.
- **R-1.7** `note`: optional prose, at most 500.
- **R-1.8** States `live` and `retired`. Doors: `create`; `restate`
  (name, public_key, note; the patch form); `retire`, a confirm door whose
  consequence is *"No request signed by this relay's key is accepted, and
  every door on this relay refuses until it is restored."*; `restore`.
- **R-1.9** Its purpose's `not` names `runner_link` (a runner link starts
  a seat's run; a relay carries door calls) and `mcp_server` (the server
  is the door; the relay is how the engine reaches it).

## 2. The signed request

- **R-2.1** Routes under `/api/-/relays/{id}/` authenticate by signature
  and by nothing else. The require-auth gate lets them through; the check
  (`routes.relays/authenticate!`) judges them. Every route there calls
  that one function first.
- **R-2.2** No `Authorization` header: the engine reads every bearer as
  OIDC. Two headers carry the credential:
  - `Waymark-Relay-Timestamp`: whole seconds since the epoch.
  - `Waymark-Relay-Signature`: the base64 Ed25519 signature over the
    UTF-8 bytes of the signed string.
- **R-2.3** The signed string is four lines joined by `\n`, with no
  trailing newline:

  ```
  GET
  /api/-/relays/{id}/hello?a=1
  1796428800
  e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
  ```

  the method in capitals; the path with its query string (`?` and the
  query, when there is one); the timestamp exactly as the header carries
  it; and the SHA-256 of the body in lowercase hex. An empty body hashes
  the empty string, as above.
- **R-2.4** The request is accepted when the relay row is `live`, the
  timestamp is within **60 seconds** of the engine's clock, either way,
  and the signature verifies against the row's `public_key` (the JDK's
  own Ed25519, `java.security.Signature`).
- **R-2.5** Otherwise the answer is 401 with one sentence that says which
  check failed: no such relay, retired, a missing or malformed timestamp,
  a timestamp more than 60 seconds off, a missing signature, or a
  signature that does not verify. The signature is never echoed.
- **R-2.6** An accepted request stamps `seen_at` (R-1.5).

## 3. The route that proves it

- **R-3.1** `GET /api/-/relays/{id}/hello` answers
  `{"relay": <name>, "seen_at": <instant>}` and stamps `seen_at`.

## 4. The wire (piece 2)

An `mcp_server` row with transport `relay` is reached through the relay
its `relay` field names. Every route below is behind R-2's check and
stamps `seen_at`.

- **R-4.1** The row carries `relay`, required for this transport, and no
  `url`, `command`, `args`, `auth_env` or `headers`: how the server is
  started and what credentials it holds live in the relay's own config,
  never on the engine. A create or restate that names one is refused.
  `name`, `powers`, `tools`, `tools_hash`, `note` and `send_caller` mean
  what they mean on any row.
- **R-4.2** `PUT /api/-/relays/{id}/servers` with
  `{"servers": [{"name", "tools", "tools_hash"}]}` states the whole set
  this relay serves; `tools` is what the server answers to `tools/list`.
  The engine mirrors each list as discover does and hashes the mirror
  itself, so the relay's `tools_hash` is advisory. For each entry:
  - a non-retired row of that name, with transport `relay` and this
    relay: when the hash moved, the engine walks `discover` in its own
    hand and the row mirrors the list — `mirrored`; else `unchanged`.
  - no row of that name: the engine creates one in its own hand, with
    transport `relay`, this relay, empty `powers` and a note naming the
    relay — `created`. No tool of it is callable until a person maps a
    power.
  - a row of that name that is not this relay's, or one that is
    retired: `refused`, with the sentence, and nothing changes.

  The answer is `{"servers": [{"name", "outcome", "why"?}]}`.
- **R-4.3** `GET /api/-/relays/{id}/calls?wait=<seconds>` is a long poll
  of at most 30 seconds (the longest when `wait` is absent). It answers
  `{"calls": [{"id", "server", "method", "params", "caller"}]}` as soon as
  one call waits, with every call queued behind it, or `{"calls": []}`
  when the wait ends. `caller` is the four caller headers as data
  (spec-mcp-servers.md §5), empty when the row's `send_caller` is false
  or the engine's own hand calls.
- **R-4.4** `POST /api/-/relays/{id}/calls/{call-id}` with `{"result"}`
  or `{"error": {"message"}}` hands the answer to the caller that waits
  and answers `{"id", "landed": true}`. The first answer wins. A second
  answer, or one for an id that is unknown or timed out, is a 200 with
  `landed: false` that changes nothing. An error answer reaches the
  caller as `unreachable`, carrying the relay's sentence.
- **R-4.5** The queue is in memory, one per relay. A door call does not
  outlive the caller that waits on it, unlike a pull runner link's fire,
  which outlives its caller and so is kept in Postgres. A restart fails
  the waiting callers as a server that does not answer fails them.
- **R-4.6** A call through a relay refuses at once with `unreachable`
  when the relay is retired, has never connected ("relay <name> has never
  connected") or was last seen more than a minute ago ("relay <name> is
  away, last seen <time>"). It does not queue. Otherwise it waits up to
  the call's bound (`timeout_ms`, `*call-timeout-ms*`); a bound that runs
  out is `unreachable`, and the call is taken off the queue.
- **R-4.7** On a relay row `discover`, `restate` and `mark_live` read
  nothing over the wire and do not need the relay connected: they mirror
  what the relay last published, or the mirror the row already holds
  when it has published nothing since the engine started. The discover
  sweeper skips relay rows.
- **R-4.8** A relay row never goes dark for a failure (spec-mcp-servers.md
  §5): `probe-dark!` and `revive!` leave it alone. A held call allowed
  while its relay is away fails as it does for any server that does not
  answer.
- **R-4.9** Unchanged: `resolve-tool`, the power door, grants, `approval`
  (none, why, person), held calls, effect calls and sitting calls do not
  know the transport.
