#!/bin/sh
set -eu

cd "$(dirname "$0")"
cc -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
    $(pkg-config --cflags gtk+-3.0 gmodule-2.0) \
    -o assets/libng-gtk-session-theme.so gtk-session-theme.c \
    $(pkg-config --libs gtk+-3.0 gmodule-2.0)
