set -eu
cd "${1:?pass the patched G2 driver source directory}"
sed -i 's/\r$//' meson.build src/panfrost/compiler/bifrost/IR_pseudo.xml src/panfrost/genxml/v15.xml src/panfrost/vulkan/meson.build src/compiler/nir/nir_intrinsics.py
sed -i "s/'linux-dmabuf-v1': mod_wl.find_protocol('linux-dmabuf', state : 'stable'/'linux-dmabuf-unstable-v1': mod_wl.find_protocol('linux-dmabuf', state : 'unstable'/" src/loader/meson.build
# 离线工具链应由构建环境提供依赖。缺包时报出包名，避免静默下载另一版子项目。
meson setup build --wrap-mode=nodownload -Dbuildtype=release -Dvulkan-drivers=panfrost -Dgallium-drivers= -Dplatforms=x11,wayland -Dllvm=enabled -Dmesa-clc=enabled -Dprecomp-compiler=enabled -Dgles1=disabled -Dgles2=disabled -Degl=disabled -Dglx=disabled -Dgbm=disabled -Dtools= -Dvideo-codecs=
ninja -C build -j 4 src/panfrost/vulkan/libvulkan_panfrost.so

