#!/usr/bin/env bash
# Build (and optionally push) the MintJams CMS Docker image via buildx.
#
# Wraps `docker buildx build` with sensible defaults: derives OCI metadata
# from git, targets both linux/amd64 and linux/arm64 (each architecture's
# native bundle ships its own JNI library — see docker/README.md), and
# bootstraps a docker-container buildx builder so the multi-platform build
# produces a single multi-arch manifest.
#
# Expects felix-dist/ to already exist in the repo root. Build that first
# via your usual workflow (Eclipse PDE export + manual layout). The seed is
# taken from build/seed: run scripts/assemble-seed.sh first. Files this
# script writes go to build/docker.

set -euo pipefail

IMAGE_NAME="${IMAGE_NAME:-mintjams/cms}"
PLATFORMS="${PLATFORMS:-linux/amd64,linux/arm64}"
BUILDER_NAME="${BUILDER_NAME:-cms-builder}"
VERSION=""
REVISION="${IMAGE_REVISION:-}"
PUSH=false
LATEST=false

usage() {
    cat <<EOF
Usage: $0 [options]
  -v, --version VERSION    Image version tag. Defaults to git describe.
  -r, --revision SHA       Commit for the OCI revision label. Defaults to git rev-parse HEAD;
                           pass it when the build context is a copy outside the checkout.
  -n, --name NAME          Image name (default: ${IMAGE_NAME}).
  -p, --platforms LIST     Comma-separated platforms (default: ${PLATFORMS}).
      --push               Push to registry. Default loads into local daemon.
      --latest             Also tag the image as :latest.
  -h, --help               Show this help.

Examples:
  $0 -v 1.0.0 -p linux/amd64        # local smoke test (single arch, loads to daemon)
  $0 -v 1.0.0 --latest --push       # release build, both arches, tag :1.0.0 + :latest, push

Note: the default builds both linux/amd64 and linux/arm64. A multi-platform
build cannot be loaded into the local daemon, so without --push it is written
to build/docker/cms-image.tar (OCI archive). For a quick local smoke test, pass a single
platform (it loads into the local daemon automatically) as shown above.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -v|--version)   VERSION="$2"; shift 2 ;;
        -r|--revision)  REVISION="$2"; shift 2 ;;
        -n|--name)      IMAGE_NAME="$2"; shift 2 ;;
        -p|--platforms) PLATFORMS="$2"; shift 2 ;;
        --push)         PUSH=true; shift ;;
        --latest)       LATEST=true; shift ;;
        -h|--help)      usage; exit 0 ;;
        *) echo "Unknown argument: $1" >&2; usage >&2; exit 1 ;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

if [[ ! -d "felix-dist" ]]; then
    echo "ERROR: felix-dist/ not found at ${REPO_ROOT}. Build it before running this script." >&2
    exit 1
fi
# The image gets only what .dockerignore lets through from felix-dist/; without
# the launcher or the configuration it builds fine and fails at start.
for file in bin/felix.jar conf/config.properties DEPENDENCIES LICENSE NOTICE; do
    if [[ ! -f "felix-dist/${file}" ]]; then
        echo "ERROR: felix-dist/${file} not found at ${REPO_ROOT}. felix-dist/ must be a whole Felix distribution, not only bundle/." >&2
        exit 1
    fi
done
# felix-dist/ is not under version control: settings the image ships as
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
if ! compgen -G "felix-dist/bundle/*.jar" >/dev/null; then
    echo "ERROR: felix-dist/bundle/ has no bundles." >&2
    exit 1
fi
# Each platform needs its native fragment, or the image does not run there.
IFS=',' read -ra platform_list <<< "${PLATFORMS}"
for platform in "${platform_list[@]}"; do
    case "${platform// /}" in
        linux/amd64) fragment=org.mintjams.rt.cms.linux.x86_64 ;;
        linux/arm64) fragment=org.mintjams.rt.cms.linux.arm64 ;;
        *) continue ;;
    esac
    if ! compgen -G "felix-dist/bundle/${fragment}_*.jar" >/dev/null; then
        echo "ERROR: felix-dist/bundle/ has no ${fragment}_*.jar. The image would not run on ${platform// /}." >&2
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

OUTPUT_DIR="build/docker"

if [[ -z "${VERSION}" ]]; then
    VERSION="$(git describe --tags --always --dirty 2>/dev/null || echo "0.0.0-dev")"
fi

if [[ -z "${REVISION}" ]]; then
    REVISION="$(git rev-parse HEAD 2>/dev/null || echo "unknown")"
fi
CREATED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# Bootstrap a docker-container builder so we are multi-platform ready.
if ! docker buildx inspect "${BUILDER_NAME}" >/dev/null 2>&1; then
    echo "Creating buildx builder '${BUILDER_NAME}'..."
    docker buildx create --name "${BUILDER_NAME}" --driver docker-container --use >/dev/null
else
    docker buildx use "${BUILDER_NAME}" >/dev/null
fi

BUILD_ARGS=(
    --platform "${PLATFORMS}"
    --pull
    --build-arg "IMAGE_VERSION=${VERSION}"
    --build-arg "IMAGE_REVISION=${REVISION}"
    --build-arg "IMAGE_CREATED=${CREATED}"
    -f docker/Dockerfile
    --tag "${IMAGE_NAME}:${VERSION}"
)
if [[ "${LATEST}" == "true" ]]; then
    BUILD_ARGS+=(--tag "${IMAGE_NAME}:latest")
fi

if [[ "${PUSH}" == "true" ]]; then
    BUILD_ARGS+=(--push)
elif [[ "${PLATFORMS}" == *,* ]]; then
    # Multi-platform builds cannot --load; fall back to an OCI archive.
    mkdir -p "${OUTPUT_DIR}"
    BUILD_ARGS+=(--output="type=oci,dest=${OUTPUT_DIR}/cms-image.tar")
else
    BUILD_ARGS+=(--load)
fi

BUILD_ARGS+=(.)

echo
echo "Building ${IMAGE_NAME}:${VERSION}"
echo "  revision=${REVISION}"
echo "  platforms=${PLATFORMS}"
echo "  push=${PUSH}"
echo "  latest=${LATEST}"
echo

docker buildx build "${BUILD_ARGS[@]}"

echo
echo "OK: ${IMAGE_NAME}:${VERSION}"
