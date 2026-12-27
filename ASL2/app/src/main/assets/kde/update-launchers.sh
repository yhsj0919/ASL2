# Update only the ASL Plasma pins, keeping unrelated entries and their order.
set -eu
layout="${XDG_CONFIG_HOME:-$HOME/.config}/plasma-org.kde.plasma.desktop-appletsrc"
# For a new profile, override just the default template in ASL's local data dir.
if [[ ! -f "$layout" ]]; then
    template=plasma/layout-templates/org.kde.plasma.desktop.defaultPanel
    source_dir=/usr/share/$template
    target=$HOME/.local/share/asl-kde/$template
    [[ -f "$source_dir/contents/layout.js" ]] || exit 0
    mkdir -p "$target/contents"
    for file in metadata.json metadata.desktop; do
        if [[ -f "$source_dir/$file" ]]; then cp "$source_dir/$file" "$target/"; fi
    done
    pins=()
    for app in systemsettings org.kde.dolphin org.kde.konsole; do
        if [[ -f /usr/share/applications/$app.desktop ]]; then
            pins+=("file:///usr/share/applications/$app.desktop")
        fi
    done
    list=$(IFS=,; echo "${pins[*]}")
    sed "s|^panel.addWidget(\"org.kde.plasma.icontasks\")$|var tasks = panel.addWidget(\"org.kde.plasma.icontasks\"); tasks.currentConfigGroup = [\"General\"]; tasks.writeConfig(\"launchers\", \"$list\");|"         "$source_dir/contents/layout.js" > "$target/contents/layout.js"
    exit 0
fi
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
            case "$entry" in
                preferred://browser|applications:google-chrome.desktop|applications:com.google.Chrome.desktop)
                    if [[ ! -x /usr/bin/google-chrome-stable && ! -x /usr/bin/firefox && ! -x /usr/bin/chromium ]]; then
                        changed=true
                        continue
                    fi ;;
                applications:org.kde.konsole.desktop|applications:org.kde.dolphin.desktop|applications:systemsettings.desktop)
                    if [[ ! -f /usr/share/applications/${entry#applications:} ]]; then
                        changed=true
                        continue
                    fi ;;
            esac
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
