#!/usr/bin/env bash
set -euo pipefail

if [[ $# -eq 0 ]]; then
    echo "Usage: run-linux-ci.sh GRADLE_TASK..." >&2
    exit 2
fi

project_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
image="${WEBVIEW_KMP_LINUX_CI_IMAGE:-debian:forky}"
tasks="$*"

docker run --rm \
    -e "ORG_GRADLE_PROJECT_VERSION_NAME=${ORG_GRADLE_PROJECT_VERSION_NAME:-}" \
    -e "ORG_GRADLE_PROJECT_webviewMetadataOnly=${ORG_GRADLE_PROJECT_webviewMetadataOnly:-}" \
    -e "WEBVIEW_KMP_HOST_UID=$(id -u)" \
    -e "WEBVIEW_KMP_HOST_GID=$(id -g)" \
    -e "TARGET_TASKS=$tasks" \
    -v "$project_root:/workspace" \
    -w /workspace \
    "$image" \
    bash -lc '
        set -euo pipefail
        restore_workspace_ownership() {
            find /workspace -maxdepth 2 -type d \
                \( -name build -o -name .gradle \) \
                -exec chown -R "$WEBVIEW_KMP_HOST_UID:$WEBVIEW_KMP_HOST_GID" {} + \
                2>/dev/null || true
        }
        trap restore_workspace_ownership EXIT

        export DEBIAN_FRONTEND=noninteractive
        export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1
        export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/xdg-runtime}"
        mkdir -p "$XDG_RUNTIME_DIR"
        chmod 700 "$XDG_RUNTIME_DIR"
        apt-get update -qq
        apt-get install -y -qq --no-install-recommends \
            ca-certificates curl git unzip xz-utils \
            openjdk-21-jdk-headless \
            build-essential pkg-config \
            libwpewebkit-2.0-dev libwpe-1.0-dev \
            libsdl3-dev libegl-dev libgl-dev libxkbcommon-dev \
            libfontconfig1-dev libfreetype-dev libpng-dev
        export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")"
        export PATH="$JAVA_HOME/bin:$PATH"

        # Kotlin/Native does not run on Linux ARM64 hosts. ARM64 Linux artifacts are
        # cross-compiled from x64. A first lightweight compilation downloads the
        # ARM64 GCC/sysroot that the WPE native bridge discovers on the next Gradle
        # configuration.
        if [[ "$(uname -m)" == "x86_64" && "$TARGET_TASKS" == *LinuxArm64* ]]; then
            ./gradlew --no-daemon --stacktrace --no-configuration-cache \
                :webview-core:compileKotlinLinuxArm64
        fi

        ./gradlew --no-daemon --stacktrace --no-configuration-cache $TARGET_TASKS
    '
