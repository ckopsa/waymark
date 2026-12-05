# localfire

A server on a machine of the house that answers the engine's fire the
way a cloud Routine's fire endpoint does (`docs/spec-local-fire.md`).

## The image

`Dockerfile.localfire` at the repo root builds it, and
`.github/workflows/localfire.yml` builds it in CI for linux/amd64 and
linux/arm64 (one multi-arch manifest) on
every push that touches `localfire/**`, `seat/**`,
`Dockerfile.localfire` or the workflow. A pull request only builds it
and checks `claude --version` and the seat place inside it. A push to
`main` also pushes `ghcr.io/ckopsa/localfire:<short sha>` (and
`latest`) and writes `IMAGE_TAG=<short sha>` to the Nomad variable
`nomad/jobs/localfire/deploy`. CI restarts nothing.

The image holds:

- the server, run from source: `clojure -M:serve /etc/localfire/localfire.edn`
  from `/app/localfire`, on port 8112 (`http://192.168.1.231:8112` on
  the Nomad node big-colt);
- the Claude Code CLI, pinned by `CLAUDE_CODE_VERSION` in the Dockerfile;
- the seat place, copied from the repo's `seat/` to `/srv/waymark-seat`.

## Runtime

It runs as the user `localfire`, uid 1500, whose HOME is `/data`. The
job mounts a host volume there, owned by uid 1500:

- `/data/.claude*`: the Claude login, made once with `claude` inside
  the container;
- `/data/runs`: the runs directory.

The config, `/etc/localfire/localfire.edn`, comes from the Nomad job's
template (see `localfire.example.edn` for its shape), and the bearer
from `LOCALFIRE_TOKEN` in the job's environment.

## Run it on a laptop (pull)

A laptop behind a home router or a cafe's network cannot take the
engine's POST. With a pull link it opens one connection out to the
engine and asks for its fires (`docs/spec-local-fire.md` §13); a closed
lid leaves the fire waiting, not broken.

1. Make a pull link: `runner_link` `create` with `delivery: "pull"`,
   by MCP (`waymark_invoke` kind `runner_link`, action `create`) or by
   HTTP. Give it its token one of two ways:
   - type one as `fire_token` (16 characters or more), and keep your
     own copy: the engine never shows it back; or
   - name a secret row as `token_secret`, and leave `fire_token` out.
     The engine mints a random token, holds it on the link, and writes
     it into that secret, born filled or filling one that is empty; a
     secret that already holds a value refuses. Nobody types or sees
     it, and the link's `token_secret_id` names the secret, which you
     copy on by reference. A `restate` with `token_secret` rotates it.

   The answer names the link's id, never its token.
2. Sign Claude Code in on the laptop (`claude`, or
   `claude setup-token` and `CLAUDE_CODE_OAUTH_TOKEN`; or put that
   token in the file `LOCALFIRE_CLAUDE_TOKEN_FILE` names, or in
   `LOCALFIRE_CLAUDE_TOKEN`, which every run and probe reads as it
   starts, so a secret can fill it and no shell is needed), and add the
   engine's MCP door as `Waymark` (`claude mcp add`).
3. Run the one command, from `localfire/`:

        export LOCALFIRE_PULL_TOKEN=<the link's token>
        clojure -M:serve pull --engine https://work.kopsa.info --link <link id> \
          --place ~/waymark-seat

   or with the image, which holds the seat place:

        docker run --rm -it -v localfire:/data \
          -e LOCALFIRE_PULL_TOKEN -e CLAUDE_CODE_OAUTH_TOKEN \
          ghcr.io/ckopsa/localfire:latest \
          pull --engine https://work.kopsa.info --link <link id>

It needs no EDN file and runs in the foreground. It prints
`localfire pull connected to ...` when the engine answers, and
`localfire pull waiting: ...` when it stops answering; it keeps trying
and prints connected again when the engine is back.

The flags:

- `--engine` (required): the engine's base URL;
- `--link` (required): the pull runner link's id;
- `--place`: the seat place, a clone of `seat/` with the hook
  (default `/srv/waymark-seat`, the image's own);
- `--runs-dir`: where run records live (default `~/.localfire/runs`);
- `--port`: the run pages' port (default 8112);
- `--model`: the model every fire runs (default `opus`);
- `--mcp-url`: the engine's MCP door (default `<engine>/api/-/mcp`);
- `--claude`: the Claude Code binary (default `claude`);
- `--token-file`: a file holding the link's token, read again after
  every refusal so a rotated token is taken up without a restart;
- `--solo-tokens`: a directory, and the localfire is solo
  (`docs/spec-first-run.md` R-5.5): its page `/me` keeps one Claude
  token there, sealed under `LOCALFIRE_TOKEN_KEY` (or the file
  `LOCALFIRE_TOKEN_KEY_FILE` names), with no sign-in; its fires run
  under that token, and it pulls nothing until one is stored.
  `selfhost/compose.yml` starts it this way;
- `--mcp-header` `'Name: value'`, repeatable: a header every run's
  `mcp.json` carries, the identity a run presents at a door with no
  OIDC;
- `--mcp-header-file` `'Name: path'`, repeatable: a header whose value
  the file at path holds, read as each run starts; while the file is
  missing or empty the header is left out.

With neither `--mcp-header` nor `--mcp-header-file`, the pull gets its
own door at the same URL, and a pulled run presents the link's token
in `Waymark-Runner-Token` there, as a `:pull :mcp` with no sign-in of
its own does (below). `selfhost/compose.yml` starts it this way.

The token is read from the file `--token-file` names, or the one
`LOCALFIRE_PULL_TOKEN_FILE` names, or else from
`LOCALFIRE_PULL_TOKEN`, and from nowhere else.
While an entry's token is not there yet (its file missing or empty, or
its variable unset), localfire still starts: it prints one line naming
that link and where its token is read from, that entry's loop reads the
token again on the backoff a refused token gets and starts pulling once
it is there, and every other `:pull` entry and the push door run as
usual. `/healthz` shows that entry under `pulls` with `ok` false; the
top-level `ok` is the credential's and the login's, not the pulls'.
With no top-level `:mcp` there is no top-level door: no door probe
runs, `credential` is `ok` true with a sentence saying so, and the
top-level `ok` (200, else 503) is the login's and at least one `:pull`
entry's: 200 when the login is ok and one entry's engine took its token.
Only a lone `:pull` with no token and no `LOCALFIRE_TOKEN` is refused
at start.
An EDN config with a `:pull` block (see `localfire.example.edn`) still
works as before, for anything the flags do not reach.

A `:pull` block may carry its own `:mcp` map, of the top-level
`:mcp`'s shape and checks (`:name`, `:url`, and `:oauth` or
`:headers` / `:header-files`, not both). A run started from a pulled
fire then writes that door into its `mcp.json`, and its
`--allowedTools` name that door's `:name` where they named the
top-level one; a pushed fire's run and the credential probe keep the
top-level `:mcp`. Claude's own login is probed apart, in a session with
no MCP door, and gates every fire the machine's login runs, pushed or
pulled; the door probe gates only the fires that run on the top-level
door. `/healthz` shows the login under `login` beside `credential`, and
under `pull` the checks a pulled fire waits on. So one localfire can take pushes from one engine and
pull fires for a second, each run reaching its own engine's door.
Without `:pull :mcp` nothing changes, and the flags still build one
door. A solo engine still reads `X-Waymark-Principal`,
`X-Waymark-Actor-Type` and `X-Waymark-Acts-For` under `:headers` /
`:header-files`; an engine behind an identity provider reads no such
header. At either, a `:pull :mcp` with no `:oauth`, `:headers` or `:header-files` of its
own presents the pull link's token, in `Waymark-Runner-Token`, read
from the same `:token-file` / `:token-env` the pull uses, so
`:mcp {:name "Marco"}` under `:pull` is the whole door (its `:url`
defaults to `<engine-url>/api/-/mcp`). The engine lets such a run in
as nobody: it may call `waymark_sit` and nothing else until it sits
with the key its fire text carries, and then wears the seat's grant.
The token is written into the run's own `mcp.json`, in the run's
directory beside its fire text, as a `:header-files` value is:
Claude Code's `mcp.json` reads no header from a file. `:oauth`, a
person's sign-in, still works for a door that wants one.

`:pull` may also be a list, one entry for each engine this localfire
pulls from (`docs/spec-local-fire.md` R-13.7). It runs one loop for
each entry, and a fire's run reaches the door of the entry it was
pulled through, presenting that entry's token in `Waymark-Runner-Token`
when the door names no sign-in of its own. No link is named twice.
With `:pull` and without `:oidc`, the top-level `:mcp` is optional,
and its `:oauth` lapses with it: each entry that names no `:mcp` gets
`<engine-url>/api/-/mcp`, a pushed fire answers 400, and the
credential probe reaches the first entry's door with that entry's
token. A localfire that pulls for the home house and for Marco, with
no top-level `:mcp`:

```clojure
{:port       8112
 :public-url "http://192.168.1.231:8112"
 :place      "/srv/waymark-seat"
 :runs-dir   "/var/lib/localfire/runs"
 :pull [{:engine-url "https://work.kopsa.info"
         :link-id    "<the home house's pull runner link id>"
         :routine    "opus"
         :token-file "/keys/home-pull-token"
         :mcp        {:name "Waymark"}}
        {:engine-url "https://marco.example"
         :link-id    "<Marco's pull runner link id>"
         :routine    "opus"
         :token-file "/keys/marco-pull-token"
         :mcp        {:name "Marco"}}]
 :routines {"opus" {:model "claude-opus-5"}}}
```

## Run it as a relay

Some MCP servers live where the engine cannot reach them: on this
laptop, behind its router. With `:relay` localfire stands beside them
as a *relay* (`docs/spec-relay.md`): it publishes their tools to the
engine, long-polls the door calls made to them, runs each against its
server and posts the answer back. The servers themselves change in
nothing. The engine knows the relay by one thing, the Ed25519 public
key on its `relay` row, and localfire signs every request with the
private key; there is no token.

1. **Name the relay.** A `:relay` section in the config. With
   `:relay` and no `:routines` nor `:pull`, localfire is a relay and
   nothing else, so it needs no port, place or routine; beside them, it
   runs as well.

   ```clojure
   {:relay {:engine-url "https://work.kopsa.info"
            :relay-id   "<the relay row's id, after step 3>"
            :key-file   "/home/me/.config/localfire/relay.key"
            :servers    []}}
   ```

2. **Make the key.** `clojure -M:serve relay-key localfire.edn` makes
   an Ed25519 key pair in `:key-file` when it is not there, readable by
   you alone (mode 0600), and prints the public key on its first line.
   Run again, it keeps the pair and prints the same key. The private
   key is never printed and never logged, and relay mode refuses to
   start while the file is readable by others.

3. **Create the `relay` row** on the engine with that `public_key` and
   a `name`, and put its id in `:relay-id`.

4. **Add a server.** Each entry of `:servers` is stdio or http, with
   the name its `mcp_server` row will carry:

   ```clojure
   :servers [{:name "notes" :command "python3" :args ["-m" "notes"]
              :env {"NOTES_DIR" "/home/me/notes"}}
             {:name "rig" :url "http://127.0.0.1:9000/mcp"
              :headers {"Authorization" "Bearer local-only"}}]
   ```

   Start localfire (`clojure -M:serve localfire.edn`). On start, and
   whenever a server's tools change, it PUTs the set: the engine
   creates an `mcp_server` row with transport `relay` for each new name
   and mirrors its tools. A name the engine refuses is logged with the
   engine's sentence. A server that does not start is left out, logged,
   and tried again on a backoff; the others publish.

5. **Map a power.** A new row has no powers, so none of its tools is
   callable yet: restate the `mcp_server` row's `powers` to map a power
   token onto its tools, and grant the power as any other.

6. **Call it.** A door call to `notes__<tool>` now goes to the engine,
   waits on the relay's queue, and runs here on a thread of its own, so
   one slow tool does not hold the rest. The answer is the server's
   result, or its error with its own message; a call naming a server
   this relay does not have answers an error that says so. An http
   server is sent the call's caller as the X-Waymark-* headers the
   engine would have sent; a stdio server is not.

The relay backs off as the pull loop does: one second doubling to a
minute, jittered, while the engine does not answer, and a minute after
a 401, when it reads the key file again.
