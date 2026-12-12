#!/usr/bin/env bash
# Builds the package that is handed to partners who integrate with the Supplier API.
# macOS / Linux twin of scripts/build-api-package.ps1. Keep the two in step: the same
# input must give the same files. See docs/sharing-the-api.md.
#
#   ./scripts/build-api-package.sh
#   ./scripts/build-api-package.sh --html --server-url https://api.example.com/supplier-api/v1 \
#       --contact-name 'Supplier API team' --contact-email api@example.com
#
# Options:
#   --server-url URL      base address partners call (default: the placeholder of the contract)
#   --token-url URL       OAuth token address for partners
#   --contact-name TEXT   support contact shown in the contract
#   --contact-email TEXT
#   --out-dir DIR         default: dist/supplier-api
#   --html                lint the packaged contract and add index.html (Redocly CLI through npx;
#                         needs Node.js and access to npm)
#   --redocly-version V   default: latest
#
# Output: supplier-api.openapi.yaml (the contract as ONE self-contained OpenAPI 3.0 file),
# README.md (docs/api-guide.md without its internal blocks), examples/, and a zip next
# to the folder when the zip command is available.
set -euo pipefail

server_url=''
token_url=''
contact_name=''
contact_email=''
out_dir=''
html=0
redocly_version='latest'

while [ $# -gt 0 ]; do
    case "$1" in
        --server-url) server_url="${2:?--server-url needs a value}"; shift 2 ;;
        --token-url) token_url="${2:?--token-url needs a value}"; shift 2 ;;
        --contact-name) contact_name="${2:?--contact-name needs a value}"; shift 2 ;;
        --contact-email) contact_email="${2:?--contact-email needs a value}"; shift 2 ;;
        --out-dir) out_dir="${2:?--out-dir needs a value}"; shift 2 ;;
        --html) html=1; shift ;;
        --redocly-version) redocly_version="${2:?--redocly-version needs a value}"; shift 2 ;;
        -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
        *) echo "Unknown option: $1 (see --help)" >&2; exit 64 ;;
    esac
done

die() { echo "build-api-package: $*" >&2; exit 1; }

root="$(cd "$(dirname "$0")/.." && pwd)"
[ -n "$out_dir" ] || out_dir="$root/dist/supplier-api"

if [ -n "$server_url" ]; then
    case "$server_url" in
        https://?*) ;;
        *) die '--server-url must be an https address without a trailing slash.' ;;
    esac
    case "$server_url" in
        */|*[[:space:]]*) die '--server-url must be an https address without a trailing slash.' ;;
    esac
fi
if [ -n "$token_url" ]; then
    case "$token_url" in
        https://?*) ;;
        *) die '--token-url must be an https address.' ;;
    esac
    case "$token_url" in
        *[[:space:]]*) die '--token-url must be an https address.' ;;
    esac
fi

contract="$root/api/openapi/supplier-api.yaml"
guide="$root/docs/api-guide.md"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# ---------------------------------------------------------------- contract
version="$(tr -d '\r' < "$contract" | sed -n 's/^  version:[[:space:]]*\([^[:space:]]*\)[[:space:]]*$/\1/p' | head -n 1)"
[ -n "$version" ] || die 'No info.version in the contract.'

# Write every referenced example into the file. JSON is valid YAML, so the example is
# placed as it is, indented below its key.
cat > "$work/bundle.awk" <<'AWK'
function fail(msg) { print "build-api-package: " msg > "/dev/stderr"; failed = 1; exit 1 }
function quoted(s) { gsub(/'/, "''", s); return s }
{
    line = $0
    if (server != "") {
        if (line ~ /^servers:/) { print "servers:"; print "  - url: " server; skipping = 1; serverDone = 1; next }
        if (skipping) { if (line ~ /^security:/) skipping = 0; else next }
    }
    if (token != "" && match(line, /^[ \t]*tokenUrl:/)) { line = substr(line, 1, RLENGTH) " " token; tokenDone = 1 }
    if (line ~ /^ *(example|value): [{] [$]ref: '[.][.]\/examples\/[^']+' [}][ \t]*$/) {
        indent = line; sub(/[^ ].*$/, "", indent)
        rest = substr(line, length(indent) + 1)
        key = rest; sub(/:.*$/, "", key)
        path = rest; sub(/^[^']*'/, "", path); sub(/'.*$/, "", path)
        file = dir "/" path
        n = 0
        while ((getline l < file) > 0) { sub(/\r$/, "", l); sub(/[ \t]+$/, "", l); lines[++n] = l }
        close(file)
        first = 1; while (first <= n && lines[first] == "") first++
        last = n; while (last >= first && lines[last] == "") last--
        if (last < first) fail("cannot read example " file)
        print indent key ":"
        for (i = first; i <= last; i++) print indent "  " lines[i]
        inlined++
        next
    }
    print line
    if (!contactDone && (cname != "" || cemail != "") && line ~ /^  version:/) {
        print "  contact:"
        if (cname != "") print "    name: '" quoted(cname) "'"
        if (cemail != "") print "    email: '" quoted(cemail) "'"
        contactDone = 1
    }
}
END {
    if (failed) exit 1
    if (server != "" && !serverDone) fail("could not find the servers block of the contract.")
    if (token != "" && !tokenDone) fail("could not find tokenUrl in the contract.")
    print inlined + 0 > countfile
}
AWK

tr -d '\r' < "$contract" | awk -v dir="$(dirname "$contract")" -v server="$server_url" -v token="$token_url" \
    -v cname="$contact_name" -v cemail="$contact_email" -v countfile="$work/count" -f "$work/bundle.awk" > "$work/spec.yaml"
inlined="$(cat "$work/count")"

if leftover="$(grep -n "\$ref:[[:space:]]*'[^#]" "$work/spec.yaml")"; then
    die "A reference to another file is left in the contract: $leftover. Only \"{ \$ref: '../examples/...' }\" on an example or value line is handled."
fi

# ---------------------------------------------------------------- guide -> README
tr -d '\r' < "$guide" | awk '/<!-- internal:start -->/ { skip = 1 } !skip { print } /<!-- internal:end -->/ { skip = 0 }' > "$work/README.md"

for link in '(../api/openapi/supplier-api.yaml)' '(../api/examples/errors)' '(../api/examples)'; do
    grep -qF "$link" "$work/README.md" || die "docs/api-guide.md: expected to find '$link'. The source changed; adjust build-api-package.sh."
done
sed -e 's|(\.\./api/openapi/supplier-api\.yaml)|(supplier-api.openapi.yaml)|g' \
    -e 's|(\.\./api/examples/errors)|(examples/errors)|g' \
    -e 's|(\.\./api/examples)|(examples)|g' "$work/README.md" > "$work/README.tmp"
mv "$work/README.tmp" "$work/README.md"

if [ -n "$server_url" ]; then
    grep -qF 'https://<tenant>/http/supplier-api/v1' "$work/README.md" || die "docs/api-guide.md: expected to find 'https://<tenant>/http/supplier-api/v1'."
    escaped="$(printf '%s' "$server_url" | sed 's/[&|\\]/\\&/g')"
    sed "s|https://<tenant>/http/supplier-api/v1|$escaped|g" "$work/README.md" > "$work/README.tmp"
    mv "$work/README.tmp" "$work/README.md"
fi

if outside="$(grep -oE '\]\([^)]*\)' "$work/README.md" | grep -vE '^\]\((https?://|#|examples|supplier-api\.openapi\.yaml)')"; then
    die "The guide links to something that is not in the package: $outside. Put it in an internal block."
fi
if grep -q 'internal:' "$work/README.md"; then die 'Unbalanced internal block markers in docs/api-guide.md.'; fi

# ---------------------------------------------------------------- write
case "$out_dir" in
    ''|/|"$root") die "Refusing to use '$out_dir' as output folder." ;;
esac
rm -rf "$out_dir"
mkdir -p "$out_dir/examples/errors"
cp "$work/spec.yaml" "$out_dir/supplier-api.openapi.yaml"
cp "$work/README.md" "$out_dir/README.md"
cp "$root"/api/examples/*.json "$out_dir/examples/"
cp "$root"/api/examples/errors/*.json "$out_dir/examples/errors/"

if [ "$html" -eq 1 ]; then
    npx --yes "@redocly/cli@$redocly_version" lint "$out_dir/supplier-api.openapi.yaml" || die 'The packaged contract did not pass the OpenAPI linter.'
    npx --yes "@redocly/cli@$redocly_version" build-docs "$out_dir/supplier-api.openapi.yaml" --output "$out_dir/index.html" || die 'Could not render index.html.'
fi

out_dir="$(cd "$out_dir" && pwd)"
zip_file="$(dirname "$out_dir")/supplier-api-v$version.zip"
rm -f "$zip_file"
echo "Supplier API $version partner package"
echo "  folder   $out_dir"
if command -v zip > /dev/null 2>&1; then
    (cd "$out_dir" && zip -qr "$zip_file" .)
    echo "  zip      $zip_file"
else
    echo "  zip      not created: the zip command is not installed"
fi
echo "  contract supplier-api.openapi.yaml ($inlined examples written into the file)"
[ -n "$server_url" ] || echo '  note     the contract still has the placeholder address; pass --server-url for a real package.'
