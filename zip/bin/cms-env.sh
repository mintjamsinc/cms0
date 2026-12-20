# Sourced by the commands in bin/: the paths and settings the Docker image
# sets in its Dockerfile, here relative to the installation directory.
#
# Every variable can be set beforehand (environment, systemd unit) or in
# ${CMS_HOME}/cms.env, which this file reads first; what is set already wins.

CMS_HOME="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export CMS_HOME

if [[ -f "${CMS_HOME}/cms.env" ]]; then
	set -a
	# shellcheck disable=SC1091
	. "${CMS_HOME}/cms.env"
	set +a
fi

# Data lives under data/ by default. Point CMS_DATA_DIR elsewhere (e.g.
# /var/lib/mintjams-cms) so that a new version can be unpacked beside the old
# one and use the same data.
export CMS_DATA_DIR="${CMS_DATA_DIR:-${CMS_HOME}/data}"

export FELIX_HOME="${CMS_HOME}/felix"
export CMS_REPOSITORY_PATH="${CMS_REPOSITORY_PATH:-${CMS_DATA_DIR}/repository}"
export CMS_NODE_LOCAL_PATH="${CMS_NODE_LOCAL_PATH:-${CMS_DATA_DIR}/local}"
export CMS_SEARCH_INDEX_PATH="${CMS_SEARCH_INDEX_PATH:-${CMS_DATA_DIR}/index}"
export MINTJAMS_CMS_SECRET_KEY_PATH="${MINTJAMS_CMS_SECRET_KEY_PATH:-${CMS_DATA_DIR}/secrets/secret-key.yml}"
export MINTJAMS_CMS_SEED_PATH="${MINTJAMS_CMS_SEED_PATH:-${CMS_HOME}/seed}"
# The image's defaults, without -XX:+UseContainerSupport: outside a container
# MaxRAMPercentage is a share of the host's memory, not of a container limit.
export CMS_JVM_DEFAULT_OPTS="${CMS_JVM_DEFAULT_OPTS:--XX:+UseG1GC -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED}"

# The Java runtime: JAVA_HOME when set, otherwise java on the PATH.
if [[ -n "${JAVA_HOME:-}" ]]; then
	export PATH="${JAVA_HOME}/bin:${PATH}"
fi

# Fails unless java is a Java 25 or later runtime.
cms_require_java() {
	if ! command -v java >/dev/null 2>&1; then
		echo "ERROR: java not found. Install a Java 25 (or later) runtime, or set JAVA_HOME." >&2
		exit 1
	fi
	local version major
	version="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java\.specification\.version = //p')"
	major="${version#1.}"
	major="${major%%.*}"
	if [[ -z "${major}" || "${major}" -lt 25 ]]; then
		echo "ERROR: Java 25 or later is required ($(command -v java) is ${version:-unknown})." >&2
		exit 1
	fi
}
