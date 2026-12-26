#!/usr/bin/env bash
# Build inside a disposable offline Linux arm64 toolchain, never inside a customer space.
set -eu
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
echo '4f18ddae154e793e46eeab727c59ef1c0c0c2b744e7b94219710d76f530629ae  /qa/lua-5.4.8.tar.gz' | sha256sum -c -
cat > local.c <<'C'
#include <stdio.h>
#include <unistd.h>
int main(void) { printf("NG-C-OK uid=%u gid=%u\n",getuid(),getgid()); return 0; }
C
cat > local.cc <<'CPP'
#include <iostream>
#include <numeric>
#include <vector>
int main() {
    std::vector<int> numbers = { 3, 5, 8, 13 };
    std::cout << "NG-CPP-OK sum=" << std::accumulate(numbers.begin(), numbers.end(), 0) << '\n';
}
CPP
gcc -static -O2 -s -o /qa/ng-c local.c
g++ -static -O2 -s -o /qa/ng-cpp local.cc
tar xzf /qa/lua-5.4.8.tar.gz
make -C lua-5.4.8/src -j4 generic MYLDFLAGS='-static -s'
cp lua-5.4.8/src/lua /qa/ng-lua
sha256sum /qa/ng-c /qa/ng-cpp /qa/ng-lua
