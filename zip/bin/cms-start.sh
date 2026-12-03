#!/usr/bin/env bash
# Starts MintJams CMS in the foreground, the way the Docker image does:
# libexec/entrypoint.sh (the image's entrypoint) places the configuration of
# the seed and assembles JAVA_TOOL_OPTIONS, then runs Felix.
#
# Extra arguments are passed to java before -jar, e.g.
#   bin/cms-start.sh -Xmx4g

set -euo pipefail

# shellcheck source=cms-env.sh
. "$(dirname "${BASH_SOURCE[0]}")/cms-env.sh"
cms_require_java

cd "${FELIX_HOME}"
exec "${CMS_HOME}/libexec/entrypoint.sh" java "$@" -jar bin/felix.jar
