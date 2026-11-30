#!/bin/bash

set -euo pipefail

DIR=app/src/main/assets/sing-box
rm -rf $DIR
mkdir -p $DIR
cd $DIR

get_latest_release() {
  local repo="$1"
  local tag=""
  # Prefer gh (authenticated in Actions) to avoid anonymous API rate limits / empty tags.
  if command -v gh >/dev/null 2>&1; then
    tag=$(gh api "repos/${repo}/releases/latest" --jq .tag_name 2>/dev/null || true)
  fi
  if [ -z "$tag" ]; then
    local auth=()
    if [ -n "${GITHUB_TOKEN:-}" ]; then
      auth=(-H "Authorization: Bearer ${GITHUB_TOKEN}")
    elif [ -n "${GH_TOKEN:-}" ]; then
      auth=(-H "Authorization: Bearer ${GH_TOKEN}")
    fi
    tag=$(curl --silent --fail "${auth[@]}" "https://api.github.com/repos/${repo}/releases/latest" |
      grep '"tag_name":' |
      sed -E 's/.*"([^"]+)".*/\1/' || true)
  fi
  if [ -z "$tag" ]; then
    echo "failed to resolve latest release for ${repo}" >&2
    exit 1
  fi
  echo "$tag"
}

####
VERSION_GEOIP=$(get_latest_release "SagerNet/sing-geoip")
echo VERSION_GEOIP=$VERSION_GEOIP
echo -n $VERSION_GEOIP > geoip.version.txt
curl -fLSsO https://github.com/SagerNet/sing-geoip/releases/download/$VERSION_GEOIP/geoip.db
xz -9 geoip.db

####
VERSION_GEOSITE=$(get_latest_release "SagerNet/sing-geosite")
echo VERSION_GEOSITE=$VERSION_GEOSITE
echo -n $VERSION_GEOSITE > geosite.version.txt
curl -fLSsO https://github.com/SagerNet/sing-geosite/releases/download/$VERSION_GEOSITE/geosite.db
xz -9 geosite.db
