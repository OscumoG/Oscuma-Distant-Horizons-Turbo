#!/usr/bin/env bash
# Retry only an explicit upstream dependency rate limit; never mask compiler or test errors.
set -uo pipefail
for attempt in 1 2 3; do
    log=$(mktemp)
    "$@" 2>&1 | tee "$log"
    result=${PIPESTATUS[0]}
    if ((result==0)); then rm -f "$log"; exit 0; fi
    if ((attempt==3)) || ! grep -qE 'Received status code 429|HTTP (Error )?429' "$log"; then
        rm -f "$log"; exit "$result"
    fi
    rm -f "$log"
    echo "Dependency repository rate limited the build; retry $attempt/2 after backoff."
    sleep "$((attempt*30))"
done
