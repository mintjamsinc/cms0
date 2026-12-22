#!/usr/bin/env bash
# Container entrypoint for the MintJams CMS Felix runtime.
#
# Responsibilities:
#  1. Ensure the persistent state directories exist and that this container's
#     user can write to them: a host directory or an NFS export mounted there
#     must belong to that user (the image's felix, UID 1000).
#  2. Fail fast if CMS_PUBLIC_BASE_URL is missing — without it the SP/IdP
#     would bind to http://localhost:8080 which is rarely what you want in a
#     container.
#  3. Lock down the secret-key file so the AES key is not world-readable.
#  4. Assemble JAVA_TOOL_OPTIONS: the image's variables become the properties
#     the runtime reads (the lines of config.properties in the ZIP
#     distribution), and a deployment can add JVM flags (CMS_JAVA_OPTS)
#     without restating the image's own.
#  5. Hand off to the supplied command (typically `java -jar bin/felix.jar`).
#
# The runtime itself places the seed's configuration files into the
# repository on start, only those that do not exist yet: files written there
# before the first start (etc/secrets.yml, a jcr.yml of one's own) are kept.

set -euo pipefail

REPOSITORY_DIR="${CMS_REPOSITORY_PATH:-/data/repository}"
SECRET_KEY_PATH="${MINTJAMS_CMS_SECRET_KEY_PATH:-/data/secrets/secret.key}"
SECRETS_DIR="$(dirname "${SECRET_KEY_PATH}")"
SEED_DIR="${MINTJAMS_CMS_SEED_PATH:-/opt/cms/seed}"
LOCAL_DIR="${CMS_NODE_LOCAL_PATH:-/data/local}"

for dir in "${REPOSITORY_DIR}" "${SECRETS_DIR}" "${LOCAL_DIR}"; do
	if ! mkdir -p "${dir}" 2>/dev/null || [[ ! -w "${dir}" ]]; then
		echo "ERROR: ${dir} is not writable by this container's user (UID $(id -u), GID $(id -g))." >&2
		echo "       A host directory or an NFS export mounted there must belong to that user:" >&2
		echo "       chown -R $(id -u):$(id -g) <the directory on the host or the export>" >&2
		exit 1
	fi
done

if [[ -z "${CMS_PUBLIC_BASE_URL:-}" ]]; then
	echo "ERROR: CMS_PUBLIC_BASE_URL is not set." >&2
	echo "       Set it to the external URL of this CMS instance" >&2
	echo "       (e.g. http://localhost:8080) before starting the container." >&2
	exit 1
fi

case "${CMS_CLUSTER_ENABLED:-}" in
	""|true|false)
		;;
	*)
		echo "ERROR: CMS_CLUSTER_ENABLED must be \"true\" or \"false\" (got \"${CMS_CLUSTER_ENABLED}\")." >&2
		exit 1
		;;
esac

# The paths are passed to the runtime from the same variables this script
# used above, so the runtime never reads a directory other than the one
# prepared here. Everything the image needs comes first; CMS_JAVA_OPTS is
# appended last so a deployment can override an earlier flag.
#
# Never put a secret here: the JVM echoes JAVA_TOOL_OPTIONS to stderr on every
# start, so it would land in the container log. A password is passed on as a
# reference to its variable (see org.mintjams.db.password below), or reaches
# the configuration through ${secrets....} (etc/secrets.yml) or an ENC[...]
# value.
JAVA_TOOL_OPTIONS="-Dorg.mintjams.jcr.repository.rootdir=${REPOSITORY_DIR}"
JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dmintjams.cms.secret-key.path=${SECRET_KEY_PATH}"
JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.mintjams.jcr.repository.localdir=${LOCAL_DIR}"
JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dmintjams.cms.seed.path=${SEED_DIR}"
JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.mintjams.cms.publicBaseUrl=${CMS_PUBLIC_BASE_URL}"

# The runtime reads its settings as framework properties only (the lines of
# config.properties in the ZIP distribution); the image's variables are
# passed on as the properties they stand for. Only values that are no secret
# go here, and none of them may contain a space.
add_property() {
	local property="$1" variable="$2"
	if [[ -n "${!variable:-}" ]]; then
		JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -D${property}=${!variable}"
	fi
}
add_property org.mintjams.jcr.cluster.nodeId CMS_CLUSTER_NODE_ID
add_property org.mintjams.jcr.cluster.port CMS_CLUSTER_PORT
add_property org.mintjams.jcr.cluster.bindAddress CMS_CLUSTER_BIND_ADDRESS
add_property org.mintjams.jcr.cluster.advertiseAddress CMS_CLUSTER_ADVERTISE_ADDRESS
add_property org.mintjams.jcr.cluster.secretKeyPath CMS_CLUSTER_SECRET_KEY_PATH
add_property org.mintjams.cms.localServices.memory CMS_LOCAL_SERVICES_MEMORY
add_property org.mintjams.idp.allowPassword CMS_IDP_ALLOW_PASSWORD
# The shared database of a cluster, as the clustered jcr.yml / bpm.yml name it.
add_property org.mintjams.db.host CMS_DB_HOST
add_property org.mintjams.db.port CMS_DB_PORT
add_property org.mintjams.db.user CMS_DB_USER
# The password as a reference, not its value: the runtime reads the variable
# (or the file CMS_DB_PASSWORD_FILE names) when it resolves the property.
if [[ -n "${CMS_DB_PASSWORD:-}" || -n "${CMS_DB_PASSWORD_FILE:-}" ]]; then
	JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.mintjams.db.password=\${env.CMS_DB_PASSWORD}"
fi
if [[ -n "${CMS_CLUSTER_ENABLED:-}" ]]; then
	JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.mintjams.jcr.cluster.enabled=${CMS_CLUSTER_ENABLED}"
	# A clustered node keeps its HTTP sessions in the cluster's replicated
	# table; Jetty waits for that store instead of starting with its own.
	JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.apache.felix.http.session.store.require=${CMS_CLUSTER_ENABLED}"
fi
# The proxies whose forwarding headers count. Set but empty: none. Unset: the
# loopback and private networks. Spaces are dropped, so the list stays one flag.
if [[ -n "${CMS_TRUSTED_PROXIES+x}" ]]; then
	JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} -Dorg.mintjams.http.proxy.trusted=${CMS_TRUSTED_PROXIES// /}"
fi
JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS} ${CMS_JVM_DEFAULT_OPTS:-} ${CMS_JAVA_OPTS:-}"
export JAVA_TOOL_OPTIONS

# The secret key file is created on first start by FileSecretKeyProvider.
# We pre-create the directory and tighten permissions defensively so it never
# lives even briefly with a permissive umask. An installation made before the
# key file was renamed has secret-key.yml beside it, which the runtime still
# reads while there is no secret.key.
chmod 0700 "${SECRETS_DIR}" || true
for key_file in "${SECRET_KEY_PATH}" "${SECRETS_DIR}/secret-key.yml"; do
	if [[ -f "${key_file}" ]]; then
		chmod 0600 "${key_file}" || true
	fi
done

exec "$@"
