# syntax=docker/dockerfile:1.6
#
# MintJams CMS - Apache Felix runtime container
#
# This image expects a pre-built Felix distribution at ./felix-dist/ relative
# to the build context (i.e. the directory you point `docker build` at).
# The "felix-dist" folder must include:
#   - bin/felix.jar
#   - conf/config.properties
#   - bundle/  (auto-deploy bundles, including this project's bundles)
#
# Three named volumes are expected at runtime:
#   /data/repository  - JCR repository, etc/*.yml, *.p12 keystores (persistent)
#   /data/secrets     - secret-key.yml (persistent, restricted permissions)
#   /data/local       - this node's own data: search indexes, temporary files
#                       (node-local, rebuildable)
#
# Two environment variables drive the SAML configuration:
#   CMS_PUBLIC_BASE_URL              - external HTTP URL (e.g. http://localhost:8080)
#   MINTJAMS_CMS_SECRET_KEY_PATH     - path to the encryption key file

# The base is pinned to the Ubuntu 24.04 (noble) variant. The floating
# "-jre" tag follows the newest Ubuntu LTS, whose image ships /usr/bin/pebble
# (see below); noble does not, so every scanner sees the same thing the
# container runs. Change UBUNTU_CODENAME together with the user handling
# below when moving to a newer Ubuntu.
ARG JAVA_VERSION=25
ARG UBUNTU_CODENAME=noble
FROM eclipse-temurin:${JAVA_VERSION}-jre-${UBUNTU_CODENAME} AS runtime

ARG FELIX_USER=felix
ARG FELIX_UID=1000
ARG FELIX_GID=1000

# Image metadata. Override from CI to stamp a release:
#   --build-arg IMAGE_VERSION=$(cat VERSION)
#   --build-arg IMAGE_REVISION=$(git rev-parse HEAD)
#   --build-arg IMAGE_CREATED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
ARG IMAGE_VERSION=0.0.0-dev
ARG IMAGE_REVISION=unknown
ARG IMAGE_CREATED=
ARG IMAGE_SOURCE=https://github.com/mintjamsinc/cms0

LABEL org.opencontainers.image.title="MintJams CMS" \
      org.opencontainers.image.description="MintJams CMS runtime on Apache Felix with zero-configuration SAML." \
      org.opencontainers.image.vendor="MintJams Inc." \
      org.opencontainers.image.licenses="MIT" \
      org.opencontainers.image.source="${IMAGE_SOURCE}" \
      org.opencontainers.image.url="${IMAGE_SOURCE}" \
      org.opencontainers.image.documentation="${IMAGE_SOURCE}/blob/main/docker/README.md" \
      org.opencontainers.image.version="${IMAGE_VERSION}" \
      org.opencontainers.image.revision="${IMAGE_REVISION}" \
      org.opencontainers.image.created="${IMAGE_CREATED}"

# Apply the security updates Ubuntu published after the base image was
# built, and drop wget, curl and gnupg: the base needed them to fetch and
# verify the JDK while it was being built, nothing in this image uses them.
# Removing them takes the libraries only they pulled in out of the image as
# well (krb5, sqlite3, rtmpdump, cyrus-sasl2, openldap, libssh, ...), and
# with them their findings in a vulnerability scan, fixed by Ubuntu or not.
# apt keeps what it needs itself (gpgv, gnutls); openssl stays as a
# dependency of ca-certificates. What remains after this step are packages
# Ubuntu has not fixed yet; rebuilding the image picks their fixes up when
# they are published.
#
# This step must run on every build, never come from the build cache: a
# cached layer keeps the package versions of the build that produced it, and
# a scan of the new image then reports fixes Ubuntu has published since.
# scripts/docker-build.* stamp IMAGE_CREATED fresh on every build, and naming
# it in the command ties the layer's cache key to it. A plain `docker build`
# that leaves IMAGE_CREATED empty may reuse the cached layer: pass --no-cache.
RUN set -e; \
    echo "Ubuntu security updates as of ${IMAGE_CREATED:-the build cache}"; \
    export DEBIAN_FRONTEND=noninteractive; \
    apt-get update; \
    apt-get -y --no-install-recommends upgrade; \
    apt-get -y purge wget curl gnupg; \
    apt-get -y install --no-install-recommends tini; \
    apt-get -y autoremove --purge; \
    rm -rf /var/lib/apt/lists/*
# tini is the container's PID 1 (see ENTRYPOINT): the JVM starts child
# processes (local services, see documents/local-services.md), and a process
# whose parent ends is handed to PID 1, which must reap it when it exits. The
# JVM does not, so without tini such processes would stay as zombies.

# Ubuntu images from 26.04 on ship /usr/bin/pebble, a Go-built service
# manager meant to be the container's PID 1. This image never runs it:
# entrypoint.sh starts the JVM directly. Keeping it only adds the Go standard
# library it was built with to the image's vulnerability scans. The binary is
# not a package, so it and its state directory are removed by path; on noble
# this is a no-op. Note that scanners which index every layer still see a
# file deleted here, so this does not replace pinning the base above.
RUN rm -rf /usr/bin/pebble /var/lib/pebble

# eclipse-temurin:25-jre-noble ships with a default user at UID/GID 1000
# (currently named "ubuntu"). Remove anyone occupying our target UID/GID
# before creating felix, so file ownership matches typical host filesystems
# on bind mounts.
RUN set -e; \
    if getent passwd ${FELIX_UID} > /dev/null; then \
        userdel -r "$(getent passwd ${FELIX_UID} | cut -d: -f1)" 2>/dev/null || true; \
    fi; \
    if getent group ${FELIX_GID} > /dev/null; then \
        groupdel "$(getent group ${FELIX_GID} | cut -d: -f1)" 2>/dev/null || true; \
    fi; \
    groupadd --gid ${FELIX_GID} ${FELIX_USER}; \
    useradd --uid ${FELIX_UID} --gid ${FELIX_GID} --create-home --shell /bin/bash ${FELIX_USER}

# JAVA_TOOL_OPTIONS is deliberately NOT set here: setting it in the image
# means a compose file that wants one extra JVM flag has to restate the
# repository path and the GC settings, and silently breaks the container when
# it does not. entrypoint.sh assembles it instead, from CMS_REPOSITORY_PATH,
# MINTJAMS_CMS_SECRET_KEY_PATH, CMS_JVM_DEFAULT_OPTS and CMS_JAVA_OPTS.
#
# The JVM's heap may grow to half of the container's memory. The other half
# is for what the JVM takes beside its heap, the file cache the search index
# and the database live on, and the local services a package may run in this
# container (the document editor): the runtime works out their share from
# what the heap leaves (documents/local-services.md, "Memory").
#
# --enable-native-access lets the bundles load native code (the JavaScript
# engine's library, the search index's memory mapping) without the warning
# Java prints for every first use of such a method.
ENV FELIX_HOME=/opt/felix \
    CMS_REPOSITORY_PATH=/data/repository \
    CMS_NODE_LOCAL_PATH=/data/local \
    CMS_SEARCH_INDEX_PATH=/data/index \
    MINTJAMS_CMS_SECRET_KEY_PATH=/data/secrets/secret-key.yml \
    MINTJAMS_CMS_SEED_PATH=/opt/cms/seed \
    CMS_JVM_DEFAULT_OPTS="-XX:+UseG1GC -XX:+UseContainerSupport -XX:MaxRAMPercentage=50.0 --enable-native-access=ALL-UNNAMED"

# All three volumes are empty in the image: entrypoint.sh places the
# configuration files from the seed, and secret-key.yml is created on first run
# by FileSecretKeyProvider. Only the directories need to exist with felix
# ownership. /data/local holds this node's own data (search indexes, temporary
# files), which is node-local even in a cluster and must never be put on the
# shared storage. /data/index is where earlier images kept the search index:
# a jcr.yml placed by them still names it through CMS_SEARCH_INDEX_PATH.
RUN mkdir -p /data/repository /data/secrets /data/local /data/index \
 && chown ${FELIX_USER}:${FELIX_USER} /data /data/repository /data/secrets /data/local /data/index

# The seed, read-only at runtime (see docker/README.md, "Bundled assets and
# configuration"):
#   assets/    bundled content, applied to every workspace on every start
#   packages/  bundled packages and their list PACKAGES, installed or
#              upgraded in every workspace on every start
#   config/    configuration files, placed into /data/repository when missing
# The seed is assembled by scripts/assemble-seed.* into build/seed: the
# sources in docker/seed plus the Webtop and the bundled packages, which are
# build output. An image without the Webtop would start without a desktop,
# and one without the packages without their apps, so the build fails
# instead; so it does when a package does not match its SHA-256 in PACKAGES. MANIFEST lists every asset with its SHA-256 digest: comparing it
# with the manifest applied last is how a start decides what to update and
# remove.
COPY build/seed/ /opt/cms/seed/
RUN set -e; \
    cd /opt/cms/seed; \
    for assets in system workspace; do \
        if [ ! -f "assets/${assets}/deploy/usr/share/webtop/webtop.js" ]; then \
            echo "ERROR: build/seed/assets/${assets} has no Webtop. Run scripts/assemble-seed.sh first." >&2; \
            exit 1; \
        fi; \
    done; \
    if [ ! -f packages/PACKAGES ]; then \
        echo "ERROR: build/seed has no bundled packages (packages/PACKAGES). Run scripts/assemble-seed.sh first." >&2; \
        exit 1; \
    fi; \
    while read -r id version sha256 workspaces; do \
        case "${id}" in ""|"#"*) continue ;; esac; \
        echo "${sha256}  packages/${id}-${version}.zip" | sha256sum -c --quiet - || exit 1; \
    done < packages/PACKAGES; \
    printf '%s\n' "${IMAGE_VERSION}" > VERSION; \
    find assets -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum > MANIFEST; \
    chmod -R a+rX /opt/cms/seed

# WORKDIR creates ${FELIX_HOME} as root if it doesn't exist; chown so the
# felix user can later create runtime dirs (felix-cache, log, ...) here.
RUN mkdir -p ${FELIX_HOME} && chown ${FELIX_USER}:${FELIX_USER} ${FELIX_HOME}
WORKDIR ${FELIX_HOME}

# Pre-built Felix distribution is laid down by the build context.
COPY --chown=${FELIX_USER}:${FELIX_USER} felix-dist/ ${FELIX_HOME}/

# Third-party license inventory for the JARs shipped under ${FELIX_HOME}/bundle/.
COPY --chown=${FELIX_USER}:${FELIX_USER} docker/THIRD_PARTY_LICENSES.md ${FELIX_HOME}/THIRD_PARTY_LICENSES.md

COPY --chown=root:root docker/entrypoint.sh /usr/local/bin/entrypoint.sh
COPY --chown=root:root docker/cms-encrypt.sh /usr/local/bin/cms-encrypt
COPY --chown=root:root docker/cms-migrate-db.sh /usr/local/bin/cms-migrate-db
RUN chmod 0755 /usr/local/bin/entrypoint.sh /usr/local/bin/cms-encrypt /usr/local/bin/cms-migrate-db

# Volumes for state that must survive container recreation. /data/repository
# and /data/secrets are shared by every node of a cluster; /data/local is this
# node's own.
VOLUME ["/data/repository", "/data/secrets", "/data/local"]

EXPOSE 8080

USER ${FELIX_USER}

ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/entrypoint.sh"]
CMD ["java", "-jar", "bin/felix.jar"]
