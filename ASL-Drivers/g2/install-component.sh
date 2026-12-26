# Run inside the ASL2 app data directory with a trusted component archive on stdin.
set -eu
mkdir -p files/drivers
driver=files/drivers/g2-fifo-v1
stage=$(mktemp -d files/drivers/.g2-XXXXXX)
trap 'rm -rf -- "$stage"' EXIT
mkdir "$stage/component"
cat > "$stage/component.tar"
tar -xf "$stage/component.tar" -C "$stage/component"
for file in g2.json egl.json lib/libvulkan_g2.so lib/dri/zink_dri.so lib/gbm/dri_gbm.so; do
    test -s "$stage/component/$file"
done
# Atomic publication. An already installed version is reused.
mv -T -n "$stage/component" "$driver"
