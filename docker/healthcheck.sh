#!/usr/bin/env bash
#
# Kidsnote Auto-Backup healthcheck probe (SPEC.md section 2, AGENTS.md 1.3).
#
# MEMORY NOTE (1GB RAM VM): this probe is PURE BASH using the built-in
# /dev/tcp pseudo-device — measured peak RSS is ~2 MB (the bash process
# itself). We deliberately do NOT install curl/wget and do NOT spawn a second
# JVM: a fresh java process peaks at 50-100+ MB, far above the container's
# mem_limit. The noble base image already ships bash, so the Dockerfile needs
# no extra packages.
#
# STRICTNESS (M-6): a bare TCP connect is not enough — the probe requires an
# HTTP/1.x 200 status line AND the actuator health body marker "status":"UP",
# so a 200 that serves some other content (e.g. HTML) is reported unhealthy.
# All reads have a 4s timeout and the FD is closed explicitly afterwards.
#
set -euo pipefail

exec 3<>/dev/tcp/127.0.0.1/8080
printf 'GET /actuator/health HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3

# Status line with a hard read timeout.
if ! IFS= read -r -t 4 status <&3; then
    exec 3<&- 3>&-
    exit 1
fi

# Rest of the response (headers + body), each read bounded by the timeout.
# "|| [ -n "$line" ]" also processes a final body line that has no trailing
# newline (read returns non-zero at EOF even when it delivered data).
response="$status"$'\n'
while IFS= read -r -t 4 line <&3 || [ -n "$line" ]; do
    response+="$line"$'\n'
done
exec 3<&- 3>&-

# 1) Status line must be exactly "HTTP/1.x 200[ ...]".
[[ "$status" =~ ^HTTP/1\.[01][[:space:]]+200([[:space:]]|$) ]] || exit 1

# 2) Body must carry the actuator UP marker (accept optional whitespace).
[[ "$response" == *'"status":"UP"'* || "$response" == *'"status": "UP"'* ]] || exit 1
