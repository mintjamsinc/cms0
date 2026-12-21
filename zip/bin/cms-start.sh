#!/usr/bin/env bash
# Starts MintJams CMS: runs java -jar bin/felix.jar in felix/. Every setting
# of the CMS is in felix/conf/config.properties; the arguments are JVM options.
#
# By default it runs in the background and prints the Java process ID once
# Java has started; the console output goes to felix/log/console.log.
# --foreground, as the first argument, keeps it in the foreground instead.
#
# Other arguments are passed to java before -jar, after the defaults below
# (so they win), e.g.
#   bin/cms-start.sh -Xmx4g
#   bin/cms-start.sh --foreground -Xmx4g

set -euo pipefail

# shellcheck source=cms-env.sh
. "$(dirname "${BASH_SOURCE[0]}")/cms-env.sh"
cms_require_java

foreground=false
if [[ "${1:-}" == "--foreground" ]]; then
	foreground=true
	shift
fi

# The JVM options the image uses, without -XX:+UseContainerSupport: outside a
# container MaxRAMPercentage is a share of the host's memory. Native access
# lets the bundles load native code without a warning for every first use.
jvm_options=(-XX:+UseG1GC -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED)

cd "${FELIX_HOME}"

if [[ "${foreground}" == true ]]; then
	exec java "${jvm_options[@]}" "$@" -jar bin/felix.jar
fi

mkdir -p log
console_log="${FELIX_HOME}/log/console.log"
nohup java "${jvm_options[@]}" "$@" -jar bin/felix.jar >>"${console_log}" 2>&1 </dev/null &
pid=$!

# Give Java a moment, so that a start that fails at once (a JVM option it
# does not know, a missing felix.jar) is reported here rather than only in
# the log.
for _ in $(seq 1 20); do
	if ! kill -0 "${pid}" 2>/dev/null; then
		echo "ERROR: MintJams CMS did not start. The end of ${console_log}:" >&2
		tail -n 20 "${console_log}" >&2
		exit 1
	fi
	sleep 0.1
done

echo "${pid}"
