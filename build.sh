#!/usr/bin/env bash
# WeDeep: build from source (JDK 21 + Android SDK 37 required).
set -euo pipefail
cd "$(dirname "$0")/ZeroUI"
exec ./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease "$@"
