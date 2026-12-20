#!/usr/bin/env bash
# Build the ZIP distribution of MintJams CMS: the contents of the Docker image
# without the container and without Java (see zip/README.md).
#
# Like scripts/docker-build.sh, it expects felix-dist/ to exist and the seed to
# be assembled in build/seed by scripts/assemble-seed.sh first:
#
#   scripts/assemble-seed.sh
#   scripts/zip-build.sh -v 1.0.0
#
# One ZIP serves Linux x86_64 and arm64 alike: both native fragments
# (org.mintjams.rt.cms.linux.*) go into felix/bundle/, and the runtime loads
# the libraries for the JVM's os.arch (docker/README.md, "Platform support").

set -euo pipefail

DIST_NAME="${DIST_NAME:-mintjams-cms}"
OUTPUT_DIR="build/zip"
VERSION=""
REVISION="${IMAGE_REVISION:-}"

# Architectures the ZIP must cover: one native fragment each.
REQUIRED_NATIVE_FRAGMENTS=(org.mintjams.rt.cms.linux.x86_64 org.mintjams.rt.cms.linux.arm64)

usage() {
    cat <<EOF
Usage: $0 [options]
  -v, --version VERSION    Version. Defaults to git describe.
  -r, --revision SHA       Commit recorded in BUILD-INFO. Defaults to git rev-parse HEAD;
                           pass it when the build tree is a copy outside the checkout.
  -n, --name NAME          Base name of the ZIP and its top folder (default: ${DIST_NAME}).
  -o, --output DIR         Where to write the ZIP (default: ${OUTPUT_DIR}).
  -h, --help               Show this help.

Writes <output>/<name>-<version>.zip and its .sha256.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -v|--version)   VERSION="$2"; shift 2 ;;
        -r|--revision)  REVISION="$2"; shift 2 ;;
        -n|--name)      DIST_NAME="$2"; shift 2 ;;
        -o|--output)    OUTPUT_DIR="$2"; shift 2 ;;
        -h|--help)      usage; exit 0 ;;
        *) echo "Unknown argument: $1" >&2; usage >&2; exit 1 ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

# --- Checks: the same the Docker build makes, plus the native fragments ---

if [[ ! -f "felix-dist/bin/felix.jar" ]]; then
    echo "ERROR: felix-dist/bin/felix.jar not found at ${REPO_ROOT}. Build felix-dist/ before running this script." >&2
    exit 1
fi
if [[ ! -f "felix-dist/conf/config.properties" ]]; then
    echo "ERROR: felix-dist/conf/config.properties not found at ${REPO_ROOT}." >&2
    exit 1
fi
# felix-dist/ is not under version control: settings the ZIP ships as
# defaults are checked here, so that a copy without them is not built.
for setting in \
    org.apache.felix.proxy.load.balancer.connection.enable=true \
    org.apache.felix.jetty.relativeredirectallowed=false \
    org.eclipse.jetty.UriComplianceMode=LEGACY; do
    if ! tr -d '\r' < felix-dist/conf/config.properties | grep -qxF "${setting}"; then
        echo "ERROR: felix-dist/conf/config.properties lacks ${setting}." >&2
        exit 1
    fi
done
for fragment in "${REQUIRED_NATIVE_FRAGMENTS[@]}"; do
    if ! compgen -G "felix-dist/bundle/${fragment}_*.jar" >/dev/null; then
        echo "ERROR: felix-dist/bundle/ has no ${fragment}_*.jar. The ZIP would not run on that architecture." >&2
        exit 1
    fi
done
for assets in system workspace; do
    if [[ ! -f "build/seed/assets/${assets}/deploy/usr/share/webtop/webtop.js" ]]; then
        echo "ERROR: build/seed/assets/${assets} has no Webtop. Run scripts/assemble-seed.sh first." >&2
        exit 1
    fi
done
if [[ ! -f "build/seed/packages/PACKAGES" ]]; then
    echo "ERROR: build/seed has no bundled packages (packages/PACKAGES). Run scripts/assemble-seed.sh first." >&2
    exit 1
fi
if command -v zip >/dev/null 2>&1; then
    ZIP_TOOL=zip
elif command -v python3 >/dev/null 2>&1; then
    ZIP_TOOL=python3
else
    echo "ERROR: neither zip nor python3 is installed (e.g. apt-get install zip)." >&2
    exit 1
fi

if [[ -z "${VERSION}" ]]; then
    VERSION="$(git describe --tags --always --dirty 2>/dev/null || echo "0.0.0-dev")"
fi
if [[ -z "${REVISION}" ]]; then
    REVISION="$(git rev-parse HEAD 2>/dev/null || echo "unknown")"
fi
CREATED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

TOP="${DIST_NAME}-${VERSION}"
mkdir -p "${OUTPUT_DIR}"
OUTPUT_DIR="$(cd "${OUTPUT_DIR}" && pwd)"
ZIP_PATH="${OUTPUT_DIR}/${TOP}.zip"

STAGING="$(mktemp -d)"
trap 'rm -rf "${STAGING}"' EXIT
ROOT="${STAGING}/${TOP}"
mkdir -p "${ROOT}"

# --- Felix runtime: only the distribution (as .dockerignore lets in) ---
# A felix-dist/ that has been run locally also holds felix-cache/, repository/
# (initial passwords, keystore passwords, content), log/ and test output.

mkdir -p "${ROOT}/felix"
cp -R felix-dist/bin felix-dist/bundle felix-dist/conf "${ROOT}/felix/"
# Test bundles run the test suites in a local felix-dist/; not distributed.
rm -f "${ROOT}"/felix/bundle/*.test_*.jar
for f in felix-dist/DEPENDENCIES felix-dist/LICENSE* felix-dist/NOTICE; do
    if [[ -e "${f}" ]]; then
        cp "${f}" "${ROOT}/felix/"
    fi
done
cp docker/THIRD_PARTY_LICENSES.md "${ROOT}/felix/THIRD_PARTY_LICENSES.md"

# --- Seed, with VERSION and MANIFEST generated as the Dockerfile does ---

cp -R build/seed "${ROOT}/seed"

# What .dockerignore keeps out of the image is kept out of the ZIP as well, so
# the seed's MANIFEST lists the same assets the image's does.
find "${ROOT}" \( -name .git -o -name .gitignore -o -name .DS_Store -o -name Thumbs.db \
    -o -name .vscode -o -name .idea -o -name node_modules -o -name '*.log' \) -prune -exec rm -rf {} +

(
    cd "${ROOT}/seed"
    printf '%s\n' "${VERSION}" > VERSION
    find assets -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > MANIFEST
)

# --- Launchers: the image's entrypoint and tools, driven by bin/ ---

mkdir -p "${ROOT}/libexec"
cp docker/entrypoint.sh "${ROOT}/libexec/entrypoint.sh"
cp docker/cms-encrypt.sh "${ROOT}/libexec/cms-encrypt.sh"
cp docker/cms-migrate-db.sh "${ROOT}/libexec/cms-migrate-db.sh"
cp -R zip/bin "${ROOT}/bin"
cp zip/README.md zip/cms.env.example "${ROOT}/"
cp LICENSE "${ROOT}/LICENSE"

cat > "${ROOT}/BUILD-INFO" <<EOF
version=${VERSION}
revision=${REVISION}
created=${CREATED}
EOF

chmod -R a+rX,go-w "${ROOT}"
chmod 0755 "${ROOT}"/bin/* "${ROOT}"/libexec/*

# --- Archive ---

rm -f "${ZIP_PATH}" "${ZIP_PATH}.sha256"
if [[ "${ZIP_TOOL}" == "zip" ]]; then
    (cd "${STAGING}" && zip -qrX "${ZIP_PATH}" "${TOP}")
else
    # Python's zipfile keeps the Unix permission bits, so bin/ stays executable.
    (cd "${STAGING}" && python3 -m zipfile -c "${ZIP_PATH}" "${TOP}")
fi
(cd "${OUTPUT_DIR}" && sha256sum "${TOP}.zip" > "${TOP}.zip.sha256")

echo
echo "OK: ${ZIP_PATH}"
echo "  version=${VERSION}"
echo "  revision=${REVISION}"
echo "  size=$(du -h "${ZIP_PATH}" | cut -f1)"
echo "  sha256=$(cut -d' ' -f1 "${ZIP_PATH}.sha256")"
