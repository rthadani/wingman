#!/usr/bin/env bash
# Installs this package for the current user and links the launcher into PATH.
# PREFIX (default ~/.local/opt/wingman) and BIN_DIR (default ~/.local/bin) override
# the locations. A shared install such as PREFIX=/opt/wingman needs root, and
# every user then runs `wingman setup` once.
set -euo pipefail

src="$(cd "$(dirname "$0")" && pwd)"
PREFIX="${PREFIX:-$HOME/.local/opt/wingman}"
BIN_DIR="${BIN_DIR:-$HOME/.local/bin}"

command -v java >/dev/null || { echo "error: java not found on PATH" >&2; exit 1; }

mkdir -p "$PREFIX" "$BIN_DIR"
rm -rf "$PREFIX/native" "$PREFIX/lib" "$PREFIX/resources" "$PREFIX/scripts" "$PREFIX/bin"
cp -r "$src/lib" "$src/resources" "$src/scripts" "$src/bin" "$src/AGENT.md" "$src/README.md" "$PREFIX/"
[ -d "$src/native" ] && cp -r "$src/native" "$PREFIX/"
chmod +x "$PREFIX/bin/wingman" "$PREFIX/scripts/setup-user.sh"
ln -sf "$PREFIX/bin/wingman" "$BIN_DIR/wingman"

echo "installed to $PREFIX"
case ":$PATH:" in *":$BIN_DIR:"*) ;; *) echo "add $BIN_DIR to PATH to run 'wingman' directly" ;; esac

if [ "${NO_SETUP:-}" != "1" ]; then
  "$PREFIX/scripts/setup-user.sh" || echo "audio setup incomplete. Fix the error above and run: wingman setup" >&2
fi

echo
echo "next: wingman fetch-model base.en && wingman start"
