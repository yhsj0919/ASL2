# Source after selecting the NG Wayland socket and patched ICD.
# Only a broker in the same private session directory may opt this session in.
unset NG_WAYLAND_GRALLOC_DIR
case "${WAYLAND_DISPLAY:-wayland-0}" in
    /*) ng_display_dir=${WAYLAND_DISPLAY%/*} ;;
    *)  ng_display_dir=${XDG_RUNTIME_DIR:-} ;;
esac
if [ -n "$ng_display_dir" ] && [ -S "$ng_display_dir/droiddeck-display-buffers" ]; then
    export NG_WAYLAND_GRALLOC_DIR="$ng_display_dir"
    # Allow memory-sensitive sessions to retain the original depth with 4.
    export NG_WSI_FIFO_IMAGES="${NG_WSI_FIFO_IMAGES:-5}"
fi
unset ng_display_dir
