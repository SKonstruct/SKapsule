#!/usr/bin/env bash

# Builds cacio-shared and cacio-tta from the caciocavallo17 submodule (java-25 branch) into out/cacio/: a non-X11 AWT toolkit so SK's
# cursors, dialogs and clipboard work headless on Android. Pure-JVM jars (bytecode 17), staged onto the bootclasspath by
# stage-launcher-assets.sh.
#
# The java-25 branch resolves JDK-internal APIs against the building JDK (-XDignore.symbol.file=true), so build with JDK 25 to match
# the shipped JRE 25. CACIO_JAVA_HOME overrides the JDK.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
CACIO_SRC="${CACIO_SRC:-$REPO_ROOT/external/caciocavallo17}"
OUT_DIR="${OUT_DIR:-$REPO_ROOT/out/cacio}"
CACIO_VERSION="1.18-SNAPSHOT"

[[ -f "$CACIO_SRC/pom.xml" ]] || {
    echo "ERROR: caciocavallo17 source not found at $CACIO_SRC" >&2
    echo "       Did you 'git submodule update --init caciocavallo17'?" >&2
    exit 1
}

if [[ -z "${JAVA_HOME:-}" ]]; then
    export JAVA_HOME="$(jenv prefix zulu64-25.0.3 2>/dev/null || jenv prefix 25 2>/dev/null || echo "")"
fi
if [[ -n "${CACIO_JAVA_HOME:-}" ]]; then
    export JAVA_HOME="$CACIO_JAVA_HOME"
fi
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}java"
command -v mvn >/dev/null 2>&1 || { echo "ERROR: 'mvn' (Maven) not on PATH" >&2; exit 1; }

# The java-25 branch adapts to JDK 25 internals (removed SurfaceManager) and fails on older JDKs.
JAVA_MAJOR="$("$JAVA_BIN" -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/')"
if [[ -z "$JAVA_MAJOR" || "$JAVA_MAJOR" -lt 25 ]]; then
    echo "ERROR: cacio java-25 branch needs JDK 25 to build (found '${JAVA_MAJOR:-?}')." >&2
    echo "       Point CACIO_JAVA_HOME at a JDK 25 (the running JRE we ship is 25)." >&2
    exit 1
fi
echo "Building cacio with JDK $JAVA_MAJOR (${JAVA_HOME:-system default})"

# Tests (they spin up the toolkit and Robot) and source/javadoc jars (slow and brittle over sun.* APIs) are skipped.
( cd "$CACIO_SRC" && mvn -B -DskipTests \
    -Dmaven.javadoc.skip=true -Dmaven.source.skip=true \
    package )

mkdir -p "$OUT_DIR"
for mod in cacio-shared cacio-tta; do
    jar="$CACIO_SRC/$mod/target/$mod-$CACIO_VERSION.jar"
    [[ -f "$jar" ]] || { echo "ERROR: expected build output missing: $jar" >&2; exit 1; }
    cp -v "$jar" "$OUT_DIR/$mod.jar"
done

echo
echo "=== done ==="
echo "Outputs:"
ls -lh "$OUT_DIR/cacio-shared.jar" "$OUT_DIR/cacio-tta.jar"
