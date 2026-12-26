set -eu
qa=/tmp/ng-distro-x11
printf 'Paste: '
IFS= read -r text
printf '%s\n' "$text" > "$qa/paste.txt"
printf '\033[2J\033[HLinux-%s-回传\n' "$1"
sleep 55
