#!/usr/bin/env bash
# Assemble the seed the Docker image and the ZIP are built from, in build/seed.
#
# The seed's sources in docker/seed are never changed: the script copies them
# to build/seed and adds the parts that are build output rather than sources,
# from one built Webtop:
#   assets/system/deploy/usr/share/webtop/     the Webtop, without its apps:
#                                              every app is a bundled package
#   assets/workspace/deploy/usr/share/webtop/  the same for the other workspaces
#   assets/workspace/deploy/etc/i18n/          the global message bundles, copied
#                                              from assets/system
#   packages/                                  the bundled packages, one ZIP each,
#                                              and their list PACKAGES, built by
#                                              scripts/build-bundled-packages.mjs
#                                              from the same Webtop
# and the rest of assets/workspace/, copied from assets/system (see below).
# The assets/ tree is applied to every workspace on every start of the
# container, and the packages are installed or upgraded right after it (see
# docker/README.md, "Bundled assets and configuration").
#
# Build the Webtop first (cd webtop && npm run build:prod); Node.js runs the
# package build. build/seed is assembled anew on every run: what an earlier
# run left there is removed.

set -euo pipefail

WEBTOP_DIST="webtop/dist/webtop"

usage() {
    cat <<EOF
Usage: $0 [options]
  -w, --webtop-dist DIR    Built Webtop (default: ${WEBTOP_DIST}).
  -h, --help               Show this help.

Writes build/seed.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -w|--webtop-dist) WEBTOP_DIST="$2"; shift 2 ;;
        -h|--help)        usage; exit 0 ;;
        *) echo "Unknown argument: $1" >&2; usage >&2; exit 1 ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

SEED_SOURCE="docker/seed"
SEED_DIR="build/seed"
SEED_ASSETS="${SEED_DIR}/assets"

# Earlier versions of this script laid the Webtop down in docker/seed itself.
# What they left there would be copied into build/seed with the sources and
# shipped, so it is refused: remove it by hand, then run the script again.
LEFTOVERS=()
for dir in "${SEED_SOURCE}/assets/system/deploy/usr/share/webtop" "${SEED_SOURCE}/assets/workspace"; do
    if [[ -e "${dir}" ]]; then
        LEFTOVERS+=("${dir}")
    fi
done
if [[ ${#LEFTOVERS[@]} -gt 0 ]]; then
    echo "ERROR: docker/seed holds build output left by an earlier version of this script. Remove it, then run this script again:" >&2
    for dir in "${LEFTOVERS[@]}"; do
        echo "  ${dir}" >&2
    done
    exit 1
fi

if [[ ! -f "${WEBTOP_DIST}/webtop.js" ]]; then
    echo "ERROR: no built Webtop at ${WEBTOP_DIST}. Build it first (cd webtop && npm run build:prod)." >&2
    exit 1
fi

rm -rf "${SEED_DIR}"
mkdir -p "${SEED_DIR}"
cp -R "${SEED_SOURCE}/." "${SEED_DIR}/"

# The bundled packages (see documents/packages.md, "Bundled packages"): their
# ZIPs and PACKAGES go into the seed, and their apps are left out of the
# Webtop the assets carry, so that each app has one owner, its package.
node scripts/build-bundled-packages.mjs --webtop-dist "${WEBTOP_DIST}" --out "${SEED_DIR}/packages"
if [[ ! -f "${SEED_DIR}/packages/PACKAGES" ]]; then
    echo "ERROR: the bundled packages were not all built; ${SEED_DIR}/packages has no PACKAGES." >&2
    exit 1
fi
PACKAGED_APPS=()
while IFS= read -r app; do
    PACKAGED_APPS+=("${app%$'\r'}")
done < <(node -e "for (const p of JSON.parse(require('fs').readFileSync('packages/bundled.json', 'utf8')).packages) for (const a of p.webtopApps) console.log(a)")

# Replaces the destination directory with a copy of the source directory.
copy_tree() {
    rm -rf "$2"

    if [ -d "$1" ]; then
        mkdir -p "$2"
        cp -R "$1/." "$2/"
    else
        mkdir -p "$(dirname "$2")"
        cp "$1" "$2"
    fi
}

copy_tree "${WEBTOP_DIST}" "${SEED_ASSETS}/system/deploy/usr/share/webtop"
copy_tree "${WEBTOP_DIST}" "${SEED_ASSETS}/workspace/deploy/usr/share/webtop"
for app in "${PACKAGED_APPS[@]}"; do
    for assets in system workspace; do
        rm -rf "${SEED_ASSETS}/${assets}/deploy/usr/share/webtop/apps/${app}"
    done
done
# Every app comes as a package: an app the Webtop build made that no bundled
# package carries would be shipped in the assets, with no package to own it.
UNPACKAGED=()
for dir in "${SEED_ASSETS}/system/deploy/usr/share/webtop/apps"/*; do
    [[ -e "${dir}" ]] && UNPACKAGED+=("$(basename "${dir}")")
done
if [[ ${#UNPACKAGED[@]} -gt 0 ]]; then
    echo "ERROR: the Webtop build has apps that no bundled package carries (add them to packages/bundled.json): ${UNPACKAGED[*]}" >&2
    exit 1
fi
for assets in system workspace; do
    rm -rf "${SEED_ASSETS}/${assets}/deploy/usr/share/webtop/apps"
done
copy_tree "${SEED_ASSETS}/system/deploy/etc/i18n" "${SEED_ASSETS}/workspace/deploy/etc/i18n"
# webtop
copy_tree "${SEED_ASSETS}/system/deploy/content/WEB-INF/web.yml" "${SEED_ASSETS}/workspace/deploy/content/WEB-INF/web.yml"
copy_tree "${SEED_ASSETS}/system/provisioning/webtop.yml" "${SEED_ASSETS}/workspace/provisioning/webtop.yml"
# content browser app: Server-side assets
copy_tree "${SEED_ASSETS}/system/deploy/etc/eip/routes/webtop/media-metadata.xml" "${SEED_ASSETS}/workspace/deploy/etc/eip/routes/webtop/media-metadata.xml"
copy_tree "${SEED_ASSETS}/system/deploy/usr/local/classes/webtop/media" "${SEED_ASSETS}/workspace/deploy/usr/local/classes/webtop/media"
# dashboard app: the providers of its own cards
copy_tree "${SEED_ASSETS}/system/deploy/usr/local/classes/webtop/dashboard" "${SEED_ASSETS}/workspace/deploy/usr/local/classes/webtop/dashboard"
# notification center: Server-side assets
copy_tree "${SEED_ASSETS}/system/deploy/etc/eip/routes/webtop/notices.xml" "${SEED_ASSETS}/workspace/deploy/etc/eip/routes/webtop/notices.xml"
copy_tree "${SEED_ASSETS}/system/deploy/etc/graphql/webtop/notices" "${SEED_ASSETS}/workspace/deploy/etc/graphql/webtop/notices"
copy_tree "${SEED_ASSETS}/system/deploy/usr/local/classes/webtop/notices" "${SEED_ASSETS}/workspace/deploy/usr/local/classes/webtop/notices"
copy_tree "${SEED_ASSETS}/system/provisioning/notices.yml" "${SEED_ASSETS}/workspace/provisioning/notices.yml"
# chat app: Server-side assets
copy_tree "${SEED_ASSETS}/system/deploy/etc/eip/routes/webtop/chat.xml" "${SEED_ASSETS}/workspace/deploy/etc/eip/routes/webtop/chat.xml"
copy_tree "${SEED_ASSETS}/system/deploy/etc/graphql/webtop/chat" "${SEED_ASSETS}/workspace/deploy/etc/graphql/webtop/chat"
copy_tree "${SEED_ASSETS}/system/deploy/usr/local/classes/webtop/chat" "${SEED_ASSETS}/workspace/deploy/usr/local/classes/webtop/chat"
copy_tree "${SEED_ASSETS}/system/provisioning/chat.yml" "${SEED_ASSETS}/workspace/provisioning/chat.yml"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/processes/webtop/chat" "${SEED_ASSETS}/workspace/deploy/etc/bpm/processes/webtop/chat"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/scripts/webtop/chat" "${SEED_ASSETS}/workspace/deploy/etc/bpm/scripts/webtop/chat"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/forms/webtop/chat" "${SEED_ASSETS}/workspace/deploy/etc/bpm/forms/webtop/chat"
copy_tree "${SEED_ASSETS}/system/deploy/etc/chat/cards" "${SEED_ASSETS}/workspace/deploy/etc/chat/cards"
# package installation (Tasks app): every workspace installs its own packages
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/processes/system/packages" "${SEED_ASSETS}/workspace/deploy/etc/bpm/processes/system/packages"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/scripts/system/packages" "${SEED_ASSETS}/workspace/deploy/etc/bpm/scripts/system/packages"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/forms/system/packages" "${SEED_ASSETS}/workspace/deploy/etc/bpm/forms/system/packages"
copy_tree "${SEED_ASSETS}/system/provisioning/packages.yml" "${SEED_ASSETS}/workspace/provisioning/packages.yml"
# search index rebuild (Tasks app): every workspace rebuilds its own index
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/processes/system/searchindex" "${SEED_ASSETS}/workspace/deploy/etc/bpm/processes/system/searchindex"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/scripts/system/searchindex" "${SEED_ASSETS}/workspace/deploy/etc/bpm/scripts/system/searchindex"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/forms/system/searchindex" "${SEED_ASSETS}/workspace/deploy/etc/bpm/forms/system/searchindex"
copy_tree "${SEED_ASSETS}/system/provisioning/searchindex.yml" "${SEED_ASSETS}/workspace/provisioning/searchindex.yml"
# provisioning from Tasks: every workspace applies its own descriptors
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/processes/system/provisioning" "${SEED_ASSETS}/workspace/deploy/etc/bpm/processes/system/provisioning"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/scripts/system/provisioning" "${SEED_ASSETS}/workspace/deploy/etc/bpm/scripts/system/provisioning"
copy_tree "${SEED_ASSETS}/system/deploy/etc/bpm/forms/system/provisioning" "${SEED_ASSETS}/workspace/deploy/etc/bpm/forms/system/provisioning"
copy_tree "${SEED_ASSETS}/system/provisioning/provisioning.yml" "${SEED_ASSETS}/workspace/provisioning/provisioning.yml"
# workspace secrets: every workspace closes its own /etc/security
copy_tree "${SEED_ASSETS}/system/provisioning/security.yml" "${SEED_ASSETS}/workspace/provisioning/security.yml"
# job records and exchange history: every workspace closes its own
copy_tree "${SEED_ASSETS}/system/provisioning/records.yml" "${SEED_ASSETS}/workspace/provisioning/records.yml"
echo "OK: ${SEED_DIR} assembled from ${SEED_SOURCE} and ${WEBTOP_DIST}"
echo "  system:    $(find "${SEED_ASSETS}/system" -type f | wc -l) files"
echo "  workspace: $(find "${SEED_ASSETS}/workspace" -type f | wc -l) files"
echo "  packages:  $(grep -c . "${SEED_DIR}/packages/PACKAGES")"
