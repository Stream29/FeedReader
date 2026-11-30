#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
id=io.github.stream29.FeedReader
assets=$root/packaging/linux
binary=$root/app/desktop/build/bin/linuxX64/releaseExecutable/feed.kexe
launcher=${HOME:?HOME is not set}/.local/bin/feed
applications=$HOME/.local/share/applications
icons=$HOME/.local/share/icons/hicolor
icon_sizes=(512x512 256x256 128x128 64x64 48x48)

if [[ ! -f $binary || ! -x $binary ]]; then
    printf 'Release binary not found: %s\nBuild it with ./gradlew :app:desktop:linkReleaseExecutableLinuxX64\n' "$binary" >&2
    exit 1
fi
if [[ -e $launcher && ! -L $launcher ]]; then
    printf 'Refusing to replace a non-symlink: %s\n' "$launcher" >&2
    exit 1
fi

# Exec has its own quoting layer on top of the desktop entry string escapes.
escape_value() {
    local value=$1
    value=${value//\\/\\\\}
    value=${value//$'\n'/\\n}
    value=${value//$'\r'/\\r}
    value=${value//$'\t'/\\t}
    printf '%s' "$value"
}
exec_path=$launcher
if [[ ! $launcher =~ ^/[a-zA-Z0-9_./-]+$ ]]; then
    exec_path=${exec_path//\\/\\\\}
    exec_path=${exec_path//\"/\\\"}
    exec_path=${exec_path//\`/\\\`}
    exec_path=${exec_path//\$/\\\$}
    exec_path=${exec_path//%/%%}
    exec_path="\"$exec_path\""
fi
exec_value=$(escape_value "$exec_path")
try_exec_value=$(escape_value "$launcher")

staging=$(mktemp -d)
trap 'rm -rf -- "$staging"' EXIT
desktop=$staging/$id.desktop
while IFS= read -r line; do
    case $line in
        Exec=*) printf 'Exec=%s app\n' "$exec_value" ;;
        TryExec=*) printf 'TryExec=%s\n' "$try_exec_value" ;;
        *) printf '%s\n' "$line" ;;
    esac
done < "$assets/$id.desktop" > "$desktop"

if command -v desktop-file-validate >/dev/null; then
    desktop-file-validate "$desktop"
fi

install -d -- "$(dirname -- "$launcher")" "$applications"
ln -sfnT -- "$binary" "$launcher"
for size in "${icon_sizes[@]}"; do
    icon=$size/apps/$id.png
    install -D -m 0644 -- "$assets/hicolor/$icon" "$icons/$icon"
done
rm -f -- "$icons/scalable/apps/$id.svg"
touch -c -- "$icons"
if [[ -f $icons/index.theme ]] && command -v gtk-update-icon-cache >/dev/null; then
    gtk-update-icon-cache -f "$icons"
fi
install -m 0644 -- "$desktop" "$applications/$id.desktop"
if command -v update-desktop-database >/dev/null; then
    update-desktop-database "$applications"
fi

printf 'Installed MyFeed Reader desktop entry, icons and launcher:\n  %s\n  %s\n  %s\n' \
    "$applications/$id.desktop" "$icons" "$launcher"
