# Update only the ASL Plasma pins, keeping unrelated entries and their order.
set -eu
layout="${XDG_CONFIG_HOME:-$HOME/.config}/plasma-org.kde.plasma.desktop-appletsrc"
[ -f "$layout" ] || exit 0
settings=/usr/share/applications/systemsettings.desktop
discover=/usr/share/applications/org.kde.discover.desktop
temporary=$(mktemp "${layout%/*}/.asl-plasma-launchers.XXXXXXXX")
trap 'rm -f -- "$temporary"' EXIT
changed=false
while IFS= read -r line || [ -n "$line" ]; do
    if [[ "$line" == launchers=* ]]; then
        IFS=, read -ra entries <<< "${line#launchers=}"
        kept=()
        for entry in "${entries[@]}"; do
            if [[ "$entry" == applications:org.kde.discover.desktop && ! -f "$discover" ]]; then
                changed=true
                continue
            fi
            if [[ "$entry" == applications:systemsettings.desktop && -f "$settings" ]]; then
                entry="file://$settings"
                changed=true
            fi
            kept+=("$entry")
        done
        printf 'launchers=%s\n' "$(IFS=,; printf '%s' "${kept[*]}")"
    else
        printf '%s\n' "$line"
    fi
done < "$layout" > "$temporary"
if "$changed"; then
    chmod --reference="$layout" "$temporary"
    mv -f -- "$temporary" "$layout"
fi
