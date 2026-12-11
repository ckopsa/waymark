#!/usr/bin/env bash
#
# Load every waymark10 namespace a diff changes, src and test, in one
# JVM with no database, and fail on the first that does not load.
#
#   load-check.sh <base-sha> <head-sha> <output-file>
#
# WHICH NAMESPACES. The .clj/.cljc files under waymark10/src and
# waymark10/test that <base>...<head> adds or modifies. ALL of them
# when there is no diff to read (no base, the zero sha of a new branch,
# a base not in the clone), or when the diff touches what every
# namespace loads through: waymark10/deps.edn, mcpclient/, the
# definition checker (resource, declare, dsl, checks, check) or this
# job's own two scripts.
#
# WHY. A kind-definition error is raised when its namespace loads, and
# a load needs no Postgres. tests.yml's `load` job runs this so such an
# error fails in about a minute, not inside every test10 shard after
# its database is set up (ticket 5bea3dea). The JVM starts through
# scripts/jvm-retry.sh, as every other suite's does.
set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "usage: $0 <base-sha> <head-sha> <output-file>" >&2
  exit 2
fi
base="$1"
head="$2"
out="$3"
case "$out" in
  /*) ;;
  *) out="$PWD/$out" ;;
esac
cd "$(dirname "$0")/.."

CHECKER='^(waymark10/deps\.edn$|mcpclient/|scripts/load-(check\.sh|namespaces\.clj)$|waymark10/src/waymark10/(resource|declare|dsl|checks|check)\.clj$)'

all=false
changed=
if [ -z "$base" ] || [ -z "${base//0/}" ] || ! git cat-file -e "${base}^{commit}" 2>/dev/null; then
  echo "load: no base to diff against ('$base') — loading every waymark10 namespace"
  all=true
else
  changed=$(git diff --name-only --diff-filter=d "$base...$head")
  if grep -Eq "$CHECKER" <<< "$changed"; then
    echo "load: deps or the definition checker changed — loading every waymark10 namespace"
    all=true
  fi
fi

if [ "$all" = true ]; then
  files=$(cd waymark10 && git ls-files 'src/*.clj' 'src/*.cljc' 'test/*.clj' 'test/*.cljc')
else
  files=$(grep -E '^waymark10/(src|test)/.+\.cljc?$' <<< "$changed" | sed 's#^waymark10/##' || true)
fi

# src/waymark10/foo_bar.clj -> waymark10.foo-bar
mapfile -t nss < <(sed -E 's#^(src|test)/##; s#\.cljc?$##; s#/#.#g; s#_#-#g' <<< "$files" | grep -v '^$' || true)
if [ "${#nss[@]}" -eq 0 ]; then
  echo "load: PASS — this diff changes no waymark10 namespace"
  exit 0
fi
echo "load: ${#nss[@]} namespace(s)"

# CLJ_SDEPS is setup-clojure's Maven repository; '{}' off CI.
sdeps="${CLJ_SDEPS:-}"
if [ -z "$sdeps" ]; then sdeps='{}'; fi
exec bash scripts/jvm-retry.sh "load" waymark10 "$out" \
  clojure -Sthreads 1 -Sdeps "$sdeps" -M:test:load "${nss[@]}"
