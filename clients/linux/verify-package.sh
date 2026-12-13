#!/usr/bin/env bash
# Check the complete artifact before installation or inclusion in a release.
set -euo pipefail
cd "${1:?artifact directory required}"
version=${2:?application version required}
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
shopt -s nullglob dotglob
files=(*)
test "${#files[@]}" -eq 2
packages=(hentai-park_"${version}"-*_amd64.deb)
test "${#packages[@]}" -eq 1
deb=${packages[0]}
[[ $deb =~ _([0-9]+\.[0-9]+\.[0-9]+-[1-9][0-9]*)_amd64\.deb$ ]]
revision=${BASH_REMATCH[1]}
test -f "$deb" && test ! -L "$deb" || exit 1
test -f "$deb.sha256" && test ! -L "$deb.sha256" || exit 1
sha256sum "$deb" | cmp - "$deb.sha256"
test "$(dpkg-deb -f "$deb" Package)" = hentai-park
test "$(dpkg-deb -f "$deb" Version)" = "$revision"
test "$(dpkg-deb -f "$deb" Architecture)" = amd64
