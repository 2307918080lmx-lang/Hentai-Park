#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd)
cd "$repo"
arch=$(dpkg --print-architecture)
version=$(sed -n 's/^version = "\([^"]*\)"$/\1/p' clients/linux/Cargo.toml)
version="${version}-1"
out="$repo/test/distribution"
mkdir -p "$out"
stage=$(mktemp -d)
trap 'rm -rf -- "$stage"' EXIT
app_id=io.github.twobirdsfly.HentaiPark
shared="$stage/usr/share/hentai-park"

cargo build --locked --profile desktop -p hentai-park
target=$(cargo metadata --locked --no-deps --format-version 1 | python3 -c 'import json,sys;print(json.load(sys.stdin)["target_directory"])')
install -Dm755 "$target/desktop/hentai-park" "$stage/usr/bin/hentai-park"
install -Dm644 clients/linux/"$app_id.desktop" "$stage/usr/share/applications/$app_id.desktop"
icon_size=$(python3 -c 'import struct; print(struct.unpack(">I",open("assets/branding/app_icon.png","rb").read(20)[16:])[0])')
install -Dm644 assets/branding/app_icon.png "$stage/usr/share/icons/hicolor/${icon_size}x${icon_size}/apps/$app_id.png"
install -Dm644 LICENSE "$stage/usr/share/doc/hentai-park/copyright"
install -d "$shared/runtime" "$stage/DEBIAN"
install -d "$shared/sources" "$shared/i18n"
install -m644 assets/sources/{*.js,index.json} "$shared/sources/"
install -m644 assets/i18n/*.json "$shared/i18n/"
install -m644 assets/public-contract.json "$shared/"
install -m644 assets/runtime/park_runtime.js "$shared/runtime/"
node clients/web/scripts/build-polyfills.mjs "$shared/runtime/park_polyfills.js"
desktop-file-validate "$stage/usr/share/applications/$app_id.desktop"

cat > "$stage/DEBIAN/control" <<EOF
Package: hentai-park
Version: $version
Architecture: $arch
Maintainer: HentaiPark contributors
Section: graphics
Priority: optional
Depends: libc6 (>= 2.43), libgtk-4-1 (>= 4.12), libwebkitgtk-6.0-4, libgstreamer1.0-0, gstreamer1.0-gtk4, gstreamer1.0-plugins-good, gstreamer1.0-plugins-bad, gstreamer1.0-libav, gstreamer1.0-pulseaudio, ca-certificates
Description: Native GTK client for HentaiPark
 Browse source plugins and manage a local library.
EOF
deb="$out/hentai-park_${version}_${arch}.deb"
dpkg-deb --root-owner-group --build "$stage" "$deb"
(cd "$out" && sha256sum "$(basename "$deb")" > "$(basename "$deb").sha256")
