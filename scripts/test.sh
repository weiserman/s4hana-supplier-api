#!/usr/bin/env bash
# Runs the project checks: Groovy unit tests, then the Bruno API tests against the tenant.
# macOS / Linux twin of scripts/test.ps1.
#
#   ./scripts/test.sh                                # unit tests + read-only API tests
#   ./scripts/test.sh --unit                         # unit tests only (no tenant needed)
#   ./scripts/test.sh --write                        # also the create and change tests (writes ZTEST suppliers to S/4)
#   ./scripts/test.sh --folder supplier-api/examples # create examples (writes 5 ZTEST suppliers to S/4)
set -euo pipefail

unit=0
write=0
folder='supplier-api/read'
environment='integration-suite'

while [ $# -gt 0 ]; do
    case "$1" in
        --unit) unit=1; shift ;;
        --write) write=1; shift ;;
        --folder) folder="${2:?--folder needs a value}"; shift 2 ;;
        --environment) environment="${2:?--environment needs a value}"; shift 2 ;;
        -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
        *) echo "Unknown option: $1 (see --help)" >&2; exit 64 ;;
    esac
done

root="$(cd "$(dirname "$0")/.." && pwd)"

echo '== Groovy unit tests =='
(cd "$root/tests/groovy" && sh ./gradlew test --console=plain)
[ "$unit" -eq 1 ] && exit 0

env_file="$root/bruno-api-tests/environments/$environment.bru"
if [ ! -f "$env_file" ]; then
    echo "Missing $env_file - copy integration-suite.bru.sample and fill in tenant URL and credentials." >&2
    exit 2
fi

cd "$root/bruno-api-tests"
echo "== Bruno: $folder =="
bru run "$folder" -r --env "$environment"
if [ "$write" -eq 1 ]; then
    echo '== Bruno: supplier-api/write (creates and changes test suppliers) =='
    bru run supplier-api/write -r --env "$environment"
fi
