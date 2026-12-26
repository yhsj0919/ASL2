# Run with sh, passing the prepared G2 WSI build directory and output archive.
set -eu
src=${1:?provide the driver build directory}
output=${2:?provide the output archive path}
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
mkdir -p "$stage/lib/dri" "$stage/lib/gbm"
mesa="$src/mesa/usr/lib/aarch64-linux-gnu"
for f in "$src"/lib*.so.* "$mesa"/lib*.so.*; do cp -L "$f" "$stage/lib/"; done
cp -L "$mesa"/libgallium-*.so "$stage/lib/"
cp -L "$mesa/dri/zink_dri.so" "$stage/lib/dri/"
cp -L "$mesa/gbm/dri_gbm.so" "$stage/lib/gbm/"
cp "$src/libvulkan_panvk_g2_fifo.so" "$stage/lib/libvulkan_g2.so"
# The Vulkan loader resolves relative paths containing a slash beside the manifest.
sed 's|"library_path"[[:space:]]*:[[:space:]]*"[^"]*"|"library_path": "./lib/libvulkan_g2.so"|' \
    "$src/panvk_g2_fifo.json" > "$stage/g2.json"
cp "$src/eglwsi.json" "$stage/egl.json"
tar -cf "$output" -C "$stage" .
