#!/usr/bin/env sh
# Lightweight Gradle 8.7 bootstrapper (wrapper JAR is not required).
set -eu
APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
GRADLE_VERSION=8.7
GRADLE_USER_HOME=${GRADLE_USER_HOME:-"$HOME/.gradle"}
DIST_DIR="$GRADLE_USER_HOME/wrapper/dists/gradle-$GRADLE_VERSION-bin/local"
GRADLE_BIN="$DIST_DIR/gradle-$GRADLE_VERSION/bin/gradle"

if [ ! -x "$GRADLE_BIN" ]; then
  if command -v gradle >/dev/null 2>&1; then
    GRADLE_BIN=$(command -v gradle)
  else
    mkdir -p "$DIST_DIR"
    ZIP="$DIST_DIR/gradle-$GRADLE_VERSION-bin.zip"
    URL="https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip"
    echo "Downloading Gradle $GRADLE_VERSION..."
    if command -v curl >/dev/null 2>&1; then
      curl -fL "$URL" -o "$ZIP"
    elif command -v wget >/dev/null 2>&1; then
      wget -O "$ZIP" "$URL"
    else
      echo "Install curl or wget to download Gradle." >&2
      exit 1
    fi
    if ! command -v unzip >/dev/null 2>&1; then
      echo "Install unzip to extract Gradle." >&2
      exit 1
    fi
    unzip -q -o "$ZIP" -d "$DIST_DIR"
    rm -f "$ZIP"
  fi
fi
exec "$GRADLE_BIN" -p "$APP_HOME" "$@"
