set -eu
cd files
root="ubuntu-root-${1:?provide a prepared NG space number}"
src="$PWD/$root/tmp/ng-vkqa"
mkdir -p drivers
dest="$PWD/drivers/g2-fifo-v1"
if [ ! -d "$dest" ]; then
    stage=$(mktemp -d "$PWD/drivers/.install-XXXXXX")
    mkdir -p "$stage/lib/dri" "$stage/lib/gbm"
    mesa="$src/mesa/usr/lib/aarch64-linux-gnu"
    for f in "$src"/lib*.so.* "$mesa"/lib*.so.*; do cp -L "$f" "$stage/lib/"; done
    cp -L "$mesa"/libgallium-*.so "$stage/lib/"
    cp -L "$mesa/dri/zink_dri.so" "$stage/lib/dri/"
    cp -L "$mesa/gbm/dri_gbm.so" "$stage/lib/gbm/"
    cp "$src/libvulkan_panvk_g2_fifo.so" "$stage/lib/libvulkan_g2.so"
    sed "s|$src/libvulkan_panvk_g2_fifo.so|$dest/lib/libvulkan_g2.so|" "$src/panvk_g2_fifo.json" > "$stage/g2.json"
    cp "$src/eglwsi.json" "$stage/egl.json"
    mv "$stage" "$dest"
fi
cat "$dest/g2.json"
du -sh "$dest"
cd "$root"
mkdir -p opt/ng-wayland/bin usr/local/share/applications
for app in weston-simple-egl vkcube; do
    if [ ! -f "opt/ng-wayland/bin/$app" ]; then cp "$src/$app" "opt/ng-wayland/bin/$app"; fi
    title="Weston EGL"
    args="-o"
    if [ "$app" = vkcube ]; then title="Vulkan Cube"; args="--wsi wayland"; fi
    entry="usr/local/share/applications/ng-$app.desktop"
    if [ ! -e "$entry" ]; then
       printf '[Desktop Entry]\nType=Application\nName=%s\nExec=/opt/ng-wayland/bin/%s %s\nTerminal=false\n' "$title" "$app" "$args" > "$entry"
    fi
done
