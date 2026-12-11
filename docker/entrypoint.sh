#!/bin/sh
# Fused-image entrypoint: starts the Java jadx backend bound to
# 127.0.0.1:8650 (never reachable from outside the container), waits for it
# to become healthy, then runs the Python gateway in the foreground on
# 0.0.0.0:8651 (the only port EXPOSEd/published).
#
# Sidecar / backend-only mode (DELAMAIN_BACKEND_ONLY=true):
#   Launches ONLY the Java Javalin REST backend (skipping the Python FastMCP
#   gateway) and defaults JADX_BIND_HOST to 0.0.0.0 so external callers (e.g.
#   a multi-instance sidecar pool router) can talk directly to :8650 with zero
#   MCP-over-MCP overhead and lower container RAM.
#
# In fused mode this script stays PID 1 (no exec into the gateway) so it can
# trap SIGTERM/SIGINT and forward them to both children for a clean shutdown --
# otherwise `docker stop` would only reach whichever process happened to be
# PID 1 and the other would be left running/orphaned.
#
# Java <-> gateway auth uses an internal-only token (JADX_INTERNAL_TOKEN env,
# falling back to DELAMAIN_AUTH_TOKEN, or a random one generated here) that is
# never exposed to MCP clients. The MCP client whitelist is a separate,
# unrelated env: DELAMAIN_AUTH_TOKENS.
set -eu

case "${DELAMAIN_BACKEND_ONLY:-false}" in
    true|TRUE|True|1|yes|YES)
        BACKEND_ONLY=true
        ;;
    *)
        BACKEND_ONLY=false
        ;;
esac

JAVA_PORT="${DELAMAIN_PORT:-8650}"
if [ -n "${JADX_BIND_HOST:-}" ]; then
    JAVA_BIND_HOST="${JADX_BIND_HOST}"
elif [ "${BACKEND_ONLY}" = "true" ]; then
    JAVA_BIND_HOST="0.0.0.0"
else
    JAVA_BIND_HOST="127.0.0.1"
fi

if [ "${JAVA_BIND_HOST}" = "0.0.0.0" ] || [ "${JAVA_BIND_HOST}" = "::" ]; then
    JAVA_HEALTH_HOST="127.0.0.1"
else
    JAVA_HEALTH_HOST="${JAVA_BIND_HOST}"
fi
JAVA_HEALTH_URL="http://${JAVA_HEALTH_HOST}:${JAVA_PORT}/health"
JAVA_HEALTH_TIMEOUT_SECS="${JADX_JAVA_STARTUP_TIMEOUT:-120}"

JAVA_PID=""
GATEWAY_PID=""

# --- internal token: reuse JADX_INTERNAL_TOKEN (or DELAMAIN_AUTH_TOKEN) if
# provided, else generate a random one shared only between the two processes
# inside this container. ---
if [ -z "${JADX_INTERNAL_TOKEN:-}" ] && [ -n "${DELAMAIN_AUTH_TOKEN:-}" ]; then
    JADX_INTERNAL_TOKEN="${DELAMAIN_AUTH_TOKEN}"
fi
if [ -z "${JADX_INTERNAL_TOKEN:-}" ]; then
    JADX_INTERNAL_TOKEN=$(python3 -c 'import secrets; print(secrets.token_hex(32))')
fi
export JADX_INTERNAL_TOKEN

shutdown() {
    # Forward the signal to whichever children are still running, then
    # wait for them so we don't return (and let the container exit) before
    # they've actually terminated.
    if [ -n "${GATEWAY_PID}" ] && kill -0 "${GATEWAY_PID}" 2>/dev/null; then
        kill -TERM "${GATEWAY_PID}" 2>/dev/null || true
    fi
    if [ -n "${JAVA_PID}" ] && kill -0 "${JAVA_PID}" 2>/dev/null; then
        kill -TERM "${JAVA_PID}" 2>/dev/null || true
    fi
    [ -n "${GATEWAY_PID}" ] && wait "${GATEWAY_PID}" 2>/dev/null || true
    [ -n "${JAVA_PID}" ] && wait "${JAVA_PID}" 2>/dev/null || true
    exit 0
}
trap shutdown TERM INT

# --- start Java backend in the background, internal-only bind ---
# Resolve the fused jadx-all jar by glob so this script doesn't need to track
# the pinned jadx version (see docker/Dockerfile) and silently break on bump.
JADX_JAR="$(ls /app/lib/jadx-all-*.jar 2>/dev/null | head -1)"
if [ -z "${JADX_JAR}" ]; then
    echo "ERROR: no /app/lib/jadx-all-*.jar found in image" >&2
    exit 1
fi
# Heap sizing: derived from the CONTAINER's own memory limit (cgroup), never hardcoded and
# never left to the JVM default -- see gateway/src/heap_config.py for why both of those are
# wrong here. JAVA_OPTS stays the operator override: an explicit -Xmx / -XX:MaxRAMPercentage
# in it wins and no heap flag is derived (e.g. -e JAVA_OPTS="-XX:MaxRAMPercentage=75" on a
# container dedicated to delamain). A low heap degrades gracefully rather than failing --
# code-content search / precise xref may be skipped, see /warmup-status.
# Detection failure must never block startup, so fall back to JAVA_OPTS as-is.
# In backend-only sidecar mode there is no Python FastMCP gateway sharing container RAM,
# so let the JVM claim a larger default slice of the container memory limit (75% vs 60%).
if [ "${BACKEND_ONLY}" = "true" ]; then
    DELAMAIN_HEAP_PERCENT="${DELAMAIN_HEAP_PERCENT:-75}"
    export DELAMAIN_HEAP_PERCENT
fi
JAVA_OPTS_RESOLVED="$(cd /app/gateway && JAVA_OPTS="${JAVA_OPTS:-}" python3 -m src.heap_config)" \
    || JAVA_OPTS_RESOLVED="${JAVA_OPTS:-}"
# Pin the SLF4J provider explicitly: jadx-all bundles logback alongside our slf4j-simple, so
# without this SLF4J prints a four-line "multiple providers" warning at every startup and picks
# one non-deterministically -- meaning the log format and default level of the backend would
# depend on classpath scan order. (The api/binding version mismatch that made the backend log
# NOTHING at all is fixed in pom.xml; see PackagedLoggingBindingTest.)
# Pass -XX:+ExitOnOutOfMemoryError so a heap-exhausted JVM exits immediately instead of staying
# alive as an OOM zombie; Docker `restart: unless-stopped` then auto-recovers in <5s.
if [ "${BACKEND_ONLY}" = "true" ]; then
    echo "Starting delamain in backend-only sidecar mode on ${JAVA_BIND_HOST}:${JAVA_PORT} (Python FastMCP gateway disabled)"
    # shellcheck disable=SC2086  # intentional word-splitting so multiple flags pass through
    exec java ${JAVA_OPTS_RESOLVED} -XX:+ExitOnOutOfMemoryError -Dslf4j.provider=org.slf4j.simple.SimpleServiceProvider \
        -cp "/app/delamain.jar:${JADX_JAR}" \
        com.zin.delamain.Main \
        --port "${JAVA_PORT}" \
        --bind "${JAVA_BIND_HOST}" \
        --auth-token "${JADX_INTERNAL_TOKEN}" \
        --index-dir /data/indices \
        --output-dir /data/output
fi

# shellcheck disable=SC2086  # intentional word-splitting so multiple flags pass through
java ${JAVA_OPTS_RESOLVED} -XX:+ExitOnOutOfMemoryError -Dslf4j.provider=org.slf4j.simple.SimpleServiceProvider \
    -cp "/app/delamain.jar:${JADX_JAR}" \
    com.zin.delamain.Main \
    --port "${JAVA_PORT}" \
    --bind "${JAVA_BIND_HOST}" \
    --auth-token "${JADX_INTERNAL_TOKEN}" \
    --index-dir /data/indices \
    --output-dir /data/output &
JAVA_PID=$!

# --- wait for Java's /health to come up ---
elapsed=0
until python3 -c "
import sys, urllib.request
try:
    urllib.request.urlopen('${JAVA_HEALTH_URL}', timeout=2)
except Exception:
    sys.exit(1)
" >/dev/null 2>&1; do
    if ! kill -0 "${JAVA_PID}" 2>/dev/null; then
        echo "ERROR: Java backend exited before becoming healthy" >&2
        exit 1
    fi
    if [ "${elapsed}" -ge "${JAVA_HEALTH_TIMEOUT_SECS}" ]; then
        echo "ERROR: Java backend did not become healthy within ${JAVA_HEALTH_TIMEOUT_SECS}s" >&2
        kill -TERM "${JAVA_PID}" 2>/dev/null || true
        exit 1
    fi
    sleep 1
    elapsed=$((elapsed + 1))
done

# --- optional mounted gateway config (see docker-compose.yml JADX_CONFIG_DIR) ---
GATEWAY_CONFIG_ARGS=""
if [ -f "/data/config/config.toml" ]; then
    GATEWAY_CONFIG_ARGS="--config /data/config/config.toml"
fi

# --- start gateway in the background too (not exec) so this script keeps
# PID 1 and can still trap/forward signals), then wait on it. ---
cd /app/gateway
# shellcheck disable=SC2086
python3 main.py \
    --host 0.0.0.0 \
    --port 8651 \
    --jadx "${JAVA_HEALTH_HOST}:${JAVA_PORT}" \
    --auth-token "${JADX_INTERNAL_TOKEN}" \
    ${GATEWAY_CONFIG_ARGS} &
GATEWAY_PID=$!

# If the gateway exits on its own (crash or clean shutdown), bring Java down
# too and propagate the gateway's exit code.
set +e
wait "${GATEWAY_PID}"
GATEWAY_EXIT=$?
set -e

if kill -0 "${JAVA_PID}" 2>/dev/null; then
    kill -TERM "${JAVA_PID}" 2>/dev/null || true
    wait "${JAVA_PID}" 2>/dev/null || true
fi

exit "${GATEWAY_EXIT}"
