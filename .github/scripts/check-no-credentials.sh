#!/usr/bin/env bash
# Fails if any file under the given paths contains credential-like content.
# Used in CI before test reports and logs are uploaded as artifacts.
#
# It reports only file names and match counts, never the matching text, so the
# check itself cannot leak what it finds. Missing paths are ignored (nothing to upload).
# Test databases use random per-run passwords that no pattern can recognize; the tests
# keep those out of reports themselves (see docs/TESTING.md). This scan is the second line
# of defence against structured leaks: key=value secrets, credentials in URLs, keys, tokens.
set -euo pipefail

if [[ $# -eq 0 ]]; then
  echo "usage: $0 <path>..." >&2
  exit 2
fi

patterns=(
  # key = value / key: value, unless the value is masked or a placeholder like ${...}, [REDACTED], ***
  # In $'...' quoting, \' stands for a single quote.
  $'(password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token)["\']?[[:space:]]*[:=][[:space:]]*["\']?[^][:space:]"\'<>,;&*$[]{4,}'
  # credentials embedded in a URL: scheme://user:password@host, unless the password is asterisks only (a mask)
  '[a-z][a-z0-9+.-]*://[^/[:space:]:@]+:[*]*[^/[:space:]@*][^/[:space:]@]*@'
  '-----BEGIN [A-Z ]*PRIVATE KEY-----'
  'gh[pousr]_[A-Za-z0-9]{36}'
  'github_pat_[A-Za-z0-9_]{20,}'
  'PGPASSWORD='
)

existing=()
for path in "$@"; do
  [[ -e "$path" ]] && existing+=("$path")
done
if [[ ${#existing[@]} -eq 0 ]]; then
  echo "No files to check."
  exit 0
fi

pattern_args=()
for pattern in "${patterns[@]}"; do
  pattern_args+=(-e "$pattern")
done

# -c: counts per file only; -H: always name the file; -I: skip binary files; -i: case-insensitive.
# Exit status 1 means "no match"; anything above 1 is an error and must not pass silently.
status=0
counts=$(grep -rHIicE "${pattern_args[@]}" -- "${existing[@]}") || status=$?
if [[ $status -gt 1 ]]; then
  echo "Credential scan failed (grep exit status $status)" >&2
  exit 2
fi
findings=$(printf '%s\n' "$counts" | grep -v ':0$' || true)
if [[ -n "$findings" ]]; then
  echo "Credential-like content found; artifacts will not be uploaded:" >&2
  while IFS= read -r line; do
    echo "  ${line%:*} (${line##*:} matching line(s))" >&2
  done <<< "$findings"
  exit 1
fi
echo "No credential-like content found in: ${existing[*]}"
