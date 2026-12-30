#!/bin/bash
set -e

source "buildScript/init/env.sh"
ENV_NB4A=1
source "buildScript/lib/core/get_source_env.sh"

NB4A_ROOT="$(pwd)"
pushd ..

####

if [ ! -d "sing-box" ]; then
  git clone --no-checkout https://github.com/MatsuriDayo/sing-box.git
fi
pushd sing-box
git checkout -f "$COMMIT_SING_BOX"
# Matsuri 1.14.0-neko-1 boxapi lacks ConnectionTracker.RoutedFlow; required to compile.
git apply "$NB4A_ROOT/buildScript/lib/core/patches/boxapi-routedflow.patch"
popd

####

if [ ! -d "libneko" ]; then
  git clone --no-checkout https://github.com/MatsuriDayo/libneko.git
fi
pushd libneko
git checkout -f "$COMMIT_LIBNEKO"
popd

####

popd
