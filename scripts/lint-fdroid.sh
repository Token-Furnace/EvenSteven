#!/usr/bin/env bash
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir "$work"/{config,metadata,repo,srclibs,tmp}
cp .github/fdroid/config.yml "$work/"
cp fdroid/org.evensteven.phone.yml "$work/metadata/"
(cd "$work" && fdroid lint org.evensteven.phone)
