#!/bin/bash

# Build and run the katalyst-example backend with the embedded Katalyst TUI inspector.
#
# Run this from a real terminal (Terminal.app, iTerm, the IntelliJ Terminal tab, or ssh): once the
# app is ready, the inspector takes over the screen as the developer view. /exit closes only the
# inspector (the backend keeps serving); double Ctrl+C or /shutdown stops the backend. Without a
# TTY (piped output, IDE Run window) the app falls back to plain logs and prints a one-time notice.
#
#   ./run-tui.sh                     build, then run the backend with the embedded inspector
#   ./run-tui.sh --attach            attach the inspector to a backend that is already running
#   ./run-tui.sh --doctor            validate discovery/attach without a TTY (CI, IDE, pipes)
#   KATALYST_TUI_ENABLED=false ./run-tui.sh   run the backend with plain logs, no inspector
#
# Requires JDK 25 (JAVA_HOME or java on PATH). Other arguments are passed to the application.

SCRIPT_DIR="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
SAMPLES_DIR="$( cd "$SCRIPT_DIR/.." && pwd )"
GRADLEW="$SAMPLES_DIR/gradlew"
INSTALL_DIR="$SCRIPT_DIR/build/install/katalyst-example"
BIN_FILE="$INSTALL_DIR/bin/katalyst-example"

if [ -n "$JAVA_HOME" ]; then JAVA="$JAVA_HOME/bin/java"; else JAVA="java"; fi

is_tty() { [ -t 0 ] && [ -t 1 ]; }

# After a successful build, wipe the screen and its scrollback so the inspector starts on a clean
# terminal: Gradle's output does not linger above it, and the first frame never scrolls mid-draw.
# A failed build never reaches this, so its errors stay readable.
clear_screen() { is_tty && printf '\033[H\033[2J\033[3J'; }

build() {
    echo "Building katalyst-example..."
    (cd "$SAMPLES_DIR" && "$GRADLEW" :katalyst-example:installDist --warning-mode all) || {
        echo "Build failed"
        exit 1
    }
    if [ ! -f "$BIN_FILE" ]; then
        echo "Error: binary not found after build: $BIN_FILE"
        exit 1
    fi
}

case "$1" in
    --attach|--doctor)
        mode="$1"; shift
        [ -d "$INSTALL_DIR/lib" ] || build
        [ "$mode" = "--attach" ] && clear_screen
        if [ "$mode" = "--doctor" ]; then
            exec "$JAVA" -cp "$INSTALL_DIR/lib/*" io.github.darkryh.katalyst.tui.AttachDoctorKt "$@"
        fi
        if ! is_tty; then
            echo "The inspector needs a real interactive terminal (TTY)."
            echo "Run ./run-tui.sh --attach from a real terminal, or check the attach chain with ./run-tui.sh --doctor"
            exit 64
        fi
        exec "$JAVA" -cp "$INSTALL_DIR/lib/*" io.github.darkryh.katalyst.tui.MainKt "$@"
        ;;
esac

build
if is_tty; then
    clear_screen
else
    echo "No interactive terminal detected: running with plain logs (no TUI)."
fi
exec "$BIN_FILE" "$@"
