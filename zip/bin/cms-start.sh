#!/usr/bin/env bash
# Starts MintJams CMS the way the Docker image does: libexec/entrypoint.sh
# (the image's entrypoint) places the configuration of the seed and assembles
# JAVA_TOOL_OPTIONS, then runs Felix.
#
# By default it runs in the background and prints the Java process ID once
# Java has started; the console output goes to felix/log/console.log.
# --foreground, as the first argument, keeps it in the foreground instead
# (for systemd).
#
# Other arguments are passed to java before -jar, e.g.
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

cd "${FELIX_HOME}"

if [[ "${foreground}" == true ]]; then
	exec "${CMS_HOME}/libexec/entrypoint.sh" java "$@" -jar bin/felix.jar
fi

mkdir -p log
console_log="${FELIX_HOME}/log/console.log"
nohup "${CMS_HOME}/libexec/entrypoint.sh" java "$@" -jar bin/felix.jar >>"${console_log}" 2>&1 </dev/null &
pid=$!

# The entrypoint checks the settings first and then replaces itself with
# java, which keeps its process ID. Wait for that, or for it to give up.
for _ in $(seq 1 600); do
	if ! kill -0 "${pid}" 2>/dev/null; then
		echo "ERROR: MintJams CMS did not start. The end of ${console_log}:" >&2
		tail -n 20 "${console_log}" >&2
		exit 1
	fi
	if [[ "$(cat "/proc/${pid}/comm" 2>/dev/null)" == java ]]; then
		echo "${pid}"
		exit 0
	fi
	sleep 0.1
done

echo "ERROR: Java did not start within 60 seconds (process ${pid}); see ${console_log}." >&2
exit 1
