# Sourced by the commands in bin/: where the installation is and which Java
# runs it. The settings of the CMS are not here: they are the lines of
# felix/conf/config.properties, which the server and the tools read.

CMS_HOME="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export CMS_HOME
export FELIX_HOME="${CMS_HOME}/felix"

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

# The class path of the command-line tools: the CMS API bundle and the YAML
# library it reads the configuration files with.
cms_tool_classpath() {
	local classpath="" jar
	for jar in "${FELIX_HOME}"/bundle/org.mintjams.cms_*.jar "${FELIX_HOME}"/bundle/snakeyaml-engine-*.jar; do
		if [[ ! -f "${jar}" ]]; then
			echo "ERROR: ${jar} not found." >&2
			exit 1
		fi
		classpath="${classpath:+${classpath}:}${jar}"
	done
	printf '%s' "${classpath}"
}
