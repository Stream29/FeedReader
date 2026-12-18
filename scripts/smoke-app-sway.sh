#!/usr/bin/env bash
set -euo pipefail
set +m # Keep $! identical to the new session/group leader started by setsid.

if (( $# > 1 )); then
    echo 'Usage: bash scripts/smoke-app-sway.sh [feed.kexe]' >&2
    exit 2
fi
for command in node sway swaymsg grim jq ffmpeg setsid timeout google-chrome ps awk stat; do
    command -v "$command" >/dev/null || { echo "Missing dependency: $command" >&2; exit 1; }
done

scripts=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
desktop_entry=$scripts/../packaging/linux/io.github.stream29.FeedReader.desktop
work=$(mktemp -d /tmp/feed-sway-XXXXXX)
runtime=$work/runtime
feed_pid=
sway_pid=
socket=
chrome_pid=
chrome_profile=
chrome_descendants=()

poll() {
    local seconds=$1
    shift
    local deadline=$((SECONDS + seconds))
    until "$@"; do
        (( SECONDS < deadline )) || return 1
        sleep 0.15
    done
}

group_gone() { ! kill -0 -- "-$1" 2>/dev/null; }
process_gone() { ! kill -0 -- "$1" 2>/dev/null; }

chrome_cleaned() {
    local pid
    if [[ -s $work/chrome.pid ]]; then
        read -r chrome_pid < "$work/chrome.pid"
        group_gone "$chrome_pid" || return 1
    fi
    if [[ -s $work/chrome.profile ]]; then
        read -r chrome_profile < "$work/chrome.profile"
        [[ ! -e $chrome_profile && ! -L $chrome_profile ]] || return 1
    fi
    for pid in "${chrome_descendants[@]}"; do
        process_gone "$pid" || return 1
    done
}

stop_group() {
    local pid=$1
    kill -TERM -- "-$pid" 2>/dev/null || true
    if ! poll 3 group_gone "$pid"; then
        kill -KILL -- "-$pid" 2>/dev/null || true
    fi
    wait "$pid" 2>/dev/null || true
    poll 3 group_gone "$pid"
}

cleanup() {
    local status=$?
    trap - EXIT
    trap '' HUP INT TERM
    if [[ -n $feed_pid ]]; then
        kill -INT "$feed_pid" 2>/dev/null || true
        poll 3 group_gone "$feed_pid" || stop_group "$feed_pid" || status=1
        wait "$feed_pid" 2>/dev/null || true
    fi
    if ! poll 5 chrome_cleaned; then
        echo 'Chrome descendants, process group or owned profile remain' >&2
        status=1
    fi
    if [[ -n $sway_pid ]]; then
        if [[ -S $socket ]]; then ipc exit >/dev/null 2>&1 || true; fi
        poll 3 group_gone "$sway_pid" || stop_group "$sway_pid" || status=1
        wait "$sway_pid" 2>/dev/null || true
    fi
    if (( status != 0 )); then
        for log in "$work"/*.log; do
            if [[ -s $log ]]; then
                printf '%s:\n' "${log##*/}" >&2
                sed -E 's/ticket=[0-9a-f]{64}/ticket=[redacted]/g' "$log" >&2
            fi
        done
    fi
    rm -rf -- "$work" || status=1
    if (( status == 0 )); then
        echo 'PASS Private Sway exited and all temporary files were removed'
    fi
    exit "$status"
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

mkdir -m 0700 "$runtime" "$work/tmp"
node "$scripts/smoke-fixture.mjs" "$work" "$@"
printf '%s\n' \
    'xwayland disable' \
    'output HEADLESS-1 mode 1440x900' \
    'output HEADLESS-1 bg #000000 solid_color' > "$work/sway.conf"

# Use an empty environment and a freshly created runtime dir for every client.
# Even if the socket basename is wayland-0, it is never the desktop's socket.
isolated=(env -i "PATH=$PATH" "HOME=$work/home" "XDG_RUNTIME_DIR=$runtime"
    "XDG_DATA_HOME=$work/data" "TMPDIR=$work/tmp" LANG=C.UTF-8 DISPLAY= GSETTINGS_BACKEND=memory)
ipc() { timeout 3s "${isolated[@]}" swaymsg -s "$socket" "$@"; }
setsid "${isolated[@]}" WLR_BACKENDS=headless WLR_HEADLESS_OUTPUTS=1 \
    WLR_LIBINPUT_NO_DEVICES=1 WLR_RENDERER=pixman \
    sway -c "$work/sway.conf" > "$work/sway.log" 2>&1 &
sway_pid=$!

sway_ready() {
    socket=$runtime/sway-ipc.$UID.$sway_pid.sock
    [[ -S $socket ]] || return 1
    local path
    for path in "$runtime"/wayland-*; do
        if [[ -S $path ]]; then
            wayland=$path
            return 0
        fi
    done
    return 1
}
poll 10 sway_ready || { echo 'Private headless Sway failed to start' >&2; exit 1; }

wayland_env=("${isolated[@]}" "WAYLAND_DISPLAY=$wayland" "SWAYSOCK=$socket" GDK_BACKEND=wayland)
capture() { timeout 8s "${wayland_env[@]}" grim -o HEADLESS-1 "$work/$1.png"; }
capture baseline
echo 'PASS Private Sway ready (headless/pixman, isolated Wayland socket, Xwayland disabled)'

mapped_window() {
    ipc -t get_tree | jq -ce --argjson pid "$1" '
        first(.. | objects | select(.pid? == $pid and .visible? == true and
            .shell? == "xdg_shell" and .rect.width > 0 and .rect.height > 0))
            | {app_id, name}
    '
}

# A blank window or the Compose shell alone cannot write reader progress.
legacy=( "$work/fixture/"*-Structured-Concurrency-Looms.md )
reader_painted() {
    local state=$1/FeedReader/state.json
    if process_gone "$feed_pid"; then
        echo 'feed app exited before the first article rendered' >&2
        exit 1
    fi
    [[ -s $state ]] && jq -e --arg id "${legacy[0]##*/}" \
        '.readingProgress[$id] | type == "number"' "$state" > /dev/null
}

raw_frame() {
    local image=$1
    timeout 10s ffmpeg -nostdin -v error -threads 1 -i "$work/$image.png" \
        -threads 1 -pix_fmt rgb24 -f rawvideo "$work/$image.rgb"
}
raw_frame baseline

assert_screenshot() {
    capture "$1"
    raw_frame "$1"
    node --input-type=module - "$work" "$1" <<'JS'
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
const [work, engine] = process.argv.slice(2);
const [baseline, image] = ['baseline', engine].map((name) => readFileSync(join(work, `${name}.rgb`)));
const pixels = 1440 * 900;
assert.equal(baseline.length, pixels * 3);
assert.equal(image.length, baseline.length);
let painted = 0;
let low = 255;
let high = 0;
for (let i = 0; i < image.length; i += 3) {
  const brightness = Math.max(image[i], image[i + 1], image[i + 2]);
  if (brightness > 8 && Math.max(Math.abs(image[i] - baseline[i]),
    Math.abs(image[i + 1] - baseline[i + 1]), Math.abs(image[i + 2] - baseline[i + 2])) > 8) painted++;
  low = Math.min(low, brightness);
  high = Math.max(high, brightness);
}
assert(painted > pixels * 0.05 && high - low > 24, `${engine} screenshot is black, flat or unchanged`);
console.log(`PASS ${engine} grim 1440×900 screenshot: ${(100 * painted / pixels).toFixed(1)}% non-black pixels differ from empty output`);
JS
}

unmapped() {
    ipc -t get_tree | jq -e --argjson pid "$1" 'all(.. | objects; .pid? != $pid)' > /dev/null
}
stop_feed() {
    local engine=$1 window_pid=$2
    kill -INT "$feed_pid"
    poll 8 process_gone "$feed_pid" || { echo "$engine: feed app did not shut down" >&2; exit 1; }
    wait "$feed_pid" || { echo "$engine: feed app did not exit cleanly" >&2; exit 1; }
    poll 3 unmapped "$window_pid" || { echo "$engine: window did not close" >&2; exit 1; }
    poll 5 group_gone "$feed_pid" || { echo "$engine: feed app child process group remains" >&2; exit 1; }
    feed_pid=
}

# Default engine. The wrapper records only the process/profile owned by this
# run and supplies headless compositor rendering flags, not window identity.
cat > "$work/chrome-wrapper" <<'WRAPPER'
#!/bin/sh
set -eu
test "$XDG_SESSION_TYPE" = wayland
test -z "$DISPLAY"
case "$WAYLAND_DISPLAY" in "$SMOKE_WORK"/runtime/wayland-*) test -S "$WAYLAND_DISPLAY" ;; *) exit 125 ;; esac
case "$1" in --user-data-dir=/tmp/feed-app-chrome-??????) ;; *) exit 125 ;; esac
printf '%s\n' "${1#*=}" > "$SMOKE_WORK/chrome.profile"
printf '%s\n' "$$" > "$SMOKE_WORK/chrome.pid"
exec google-chrome --use-gl=angle --use-angle=swiftshader --enable-unsafe-swiftshader \
    --disable-background-networking --no-proxy-server "$@"
WRAPPER
chmod 0700 "$work/chrome-wrapper"
mkdir -m 0700 "$work/chrome-data"
(
    cd -- "$work/bin"
    exec setsid "${wayland_env[@]}" "XDG_DATA_HOME=$work/chrome-data" \
        "FEEDREADER_CHROME=$work/chrome-wrapper" "SMOKE_WORK=$work" \
        ./feed app --feed-dir "$work/fixture"
) > "$work/feed-chrome.log" 2>&1 &
feed_pid=$!

chrome_mapped() {
    [[ -s $work/chrome.pid ]] && read -r chrome_pid < "$work/chrome.pid" && mapped_window "$chrome_pid" > /dev/null
}
poll 25 chrome_mapped || { echo 'Chrome Wayland window did not map' >&2; exit 1; }
read -r chrome_profile < "$work/chrome.profile"
[[ $(stat -c %a -- "$chrome_profile") == 700 ]]
poll 25 reader_painted "$work/chrome-data" || { echo 'Chrome reader did not complete the first article render' >&2; exit 1; }
window=$(mapped_window "$chrome_pid")
# Chrome 158 on Wayland derives the --app identity from the URL and profile,
# even when the browser was launched with --class=io.github.stream29.FeedReader.
expected_id=chrome-127.0.0.1__myfeed-reader-launch-Default
desktop_id=$(sed -n 's/^StartupWMClass=//p' "$desktop_entry")
[[ $desktop_id == "$expected_id" ]] \
    || { printf 'Unexpected packaged StartupWMClass: %s\n' "$desktop_id" >&2; exit 1; }
jq -e --arg id "$expected_id" '.app_id == $id' <<< "$window" > /dev/null \
    || { printf 'Unexpected Chrome Wayland window identity: %s\n' "$window" >&2; exit 1; }
printf 'PASS Chrome mapped a visible Wayland xdg_shell window matching StartupWMClass: %s (0700 profile)\n' "$window"
echo 'PASS Chrome rendered the first article and persisted reader progress through kRPC'
assert_screenshot Chrome

# Include detached descendants (e.g. crash handlers), not just the Chrome
# process group. The guard must reap all of them before feed reports success.
descendants=$(ps -eo pid=,ppid= | awk -v root="$feed_pid" '
    { children[$2] = children[$2] " " $1 }
    function walk(pid, count, ids, i) {
        count = split(children[pid], ids, " ");
        for (i = 1; i <= count; i++) { print ids[i]; walk(ids[i]); }
    }
    END { walk(root) }
')
[[ -n $descendants ]]
mapfile -t chrome_descendants <<< "$descendants"
[[ ${#chrome_descendants[@]} -gt 1 ]]
stop_feed Chrome "$chrome_pid"
poll 5 chrome_cleaned || { echo 'Chrome descendants or its profile remain after shutdown' >&2; exit 1; }
printf 'PASS Chrome SIGINT → window closed, feed exit 0, %d descendant PIDs gone, no process group or owned profile remains\n' \
    "${#chrome_descendants[@]}"

# Explicit system engine, with a separately seeded state directory.
(
    cd -- "$work/bin"
    exec setsid "${wayland_env[@]}" WEBKIT_DISABLE_DMABUF_RENDERER=1 LIBGL_ALWAYS_SOFTWARE=1 GALLIUM_DRIVER=llvmpipe \
        ./feed app --engine=system --feed-dir "$work/fixture"
) > "$work/feed-system.log" 2>&1 &
feed_pid=$!

poll 20 mapped_window "$feed_pid" > /dev/null || { echo 'WebKitGTK Wayland window did not map' >&2; exit 1; }
window=$(mapped_window "$feed_pid")
jq -e '.app_id == "io.github.stream29.FeedReader" and .name == "MyFeed Reader"' <<< "$window" > /dev/null \
    || { printf 'Unexpected WebKitGTK Wayland window identity: %s\n' "$window" >&2; exit 1; }
printf 'PASS WebKitGTK mapped a visible Wayland xdg_shell window: %s\n' "$window"
poll 20 reader_painted "$work/data" || { echo 'WebKitGTK reader did not complete the first article render' >&2; exit 1; }
echo 'PASS WebKitGTK rendered the first article and persisted reader progress through kRPC'
assert_screenshot WebKitGTK
stop_feed WebKitGTK "$feed_pid"
echo 'PASS WebKitGTK SIGINT → window closed, feed exit 0, no remaining app process group'
