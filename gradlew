#!/usr/bin/env sh
# Small bootstrap script for this project. It downloads the official Gradle distribution
# on first use, then invokes it. Android SDK must already be installed and configured.
set -eu
VERSION="8.11.1"
GRADLE_HOME_BASE="${GRADLE_USER_HOME:-$HOME/.gradle}/smsbridge-bootstrap"
DIST_DIR="$GRADLE_HOME_BASE/gradle-$VERSION"
ZIP_FILE="$GRADLE_HOME_BASE/gradle-$VERSION-bin.zip"
mkdir -p "$GRADLE_HOME_BASE"
if [ ! -x "$DIST_DIR/bin/gradle" ]; then
  if [ ! -f "$ZIP_FILE" ]; then
    if command -v curl >/dev/null 2>&1; then
      curl -fL "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip" -o "$ZIP_FILE"
    elif command -v wget >/dev/null 2>&1; then
      wget -O "$ZIP_FILE" "https://services.gradle.org/distributions/gradle-$VERSION-bin.zip"
    else
      echo "Install curl or wget to download Gradle $VERSION." >&2
      exit 1
    fi
  fi
  unzip -q -o "$ZIP_FILE" -d "$GRADLE_HOME_BASE"
fi
exec "$DIST_DIR/bin/gradle" "$@"
