# The workspace container image: the released toolchain with this daemon compiled in as PID 1.
#
# ONE BUILD PRODUCES THE IMAGE A WORKSPACE RUNS. There is no second Dockerfile and no intermediate
# "daemon image" any more. Until 2026-08-10 there were two — `docker/Dockerfile` shipped a bare
# binary on ubi-minimal, `docker/Dockerfile.workspace` layered that image onto the toolchain — so the
# runnable image needed two builds, two coordinates and a build argument naming the first from the
# second. The layering was the only thing the second file did, and a `COPY --from` inside one build
# does it with nothing to keep matched.
#
# WHAT THIS IMAGE IS PUBLISHED AS: `<registry>/<repository>/qits-workspace-daemon`, sha-tagged on
# every push and CalVer-tagged on release. See `.config/qits/ci-post-receive.yml` and
# `.config/qits/ci-event-release.yml`. There is no `:latest` — the hand-built `qits/workspace:latest`
# this replaces had no version, no registry and no pipeline, and every platform unwrap deleted it.
#
# --- the base pin ---------------------------------------------------------------------------------
# ONE LINE, ONE VERSION TOKEN, AND A MACHINE EDITS IT. This line is a *pin* in qits-maintenance's
# inventory — it reads literal `ARG <NAME>=<image>:<tag>` defaults as docker pins, at
# `arg:WORKSPACE_BASE`, and its bump pipeline rewrites the tag in place. The registry host is dropped
# when the image is matched, so this pin's name is the internal `qits/workspace-base` that
# qits-workspace-oci releases. Keep the value LITERAL: a `$`, a `@`, a `://` or a tag with no `/`
# before it are each enough to stop maintenance seeing a pin here, and the base would then silently
# stop following the toolchain.
#
# PINNED BY VERSION, NEVER FOLLOWED BY A FLOATING TAG. images/qits-oci-workspace publishes only
# `:<version>` (its own ONE TAG PER PIPELINE rule), so there is no floating tag to follow even if we
# wanted one — and following one would make this image unreproducible: rebuilding a released tag
# would silently pick up a different toolchain.
#
# THE DEFAULT IS THE PIN, WHICH IS WHY OVERRIDING IT IS SAFE. CI passes no `--build-arg` for it
# (its only build-arg is QITS_DOMAIN below), so a release rebuilds on exactly the
# toolchain its tree was released with. A developer with a hand-built base passes one:
#
#     docker build -t qits/workspace:native -f docker/Dockerfile \
#       --build-arg WORKSPACE_BASE=qits/workspace-base:latest .
#
# That is the whole local-dev story. `DaemonApiGateIT` in qits-workspaces self-skips unless the image
# it is given entrypoints to `qits-workspace-daemon`, so this is what makes that gate runnable:
#
#     cd ../../services/qits-workspaces
#     ./mvnw test -pl service -Dtest=DaemonApiGateIT -Dsurefire.failIfNoSpecifiedTests=false \
#       -Dqits.workspace.image=qits/workspace:native
# The platform's public domain. Global (declared before the first FROM) so the WORKSPACE_BASE
# default below, and every FROM line, can read it; the release recipes pass
# `--opt build-arg:QITS_DOMAIN`.
ARG QITS_DOMAIN=wohlben.eu
ARG WORKSPACE_BASE=registry.qits.${QITS_DOMAIN}/qits/workspace-base:2026.1210.203655

# --- stage `build`: native-compile ----------------------------------------------------------------
# The builder JDK MUST be 25: native-image cannot read bytecode newer than its own JDK, and this
# project targets release 25.
#
# `mirror.qits.$QITS_DOMAIN/quay/…` is qits-mirror's pull-through mirror of quay.io: the
# first build fetches the image from upstream and caches it, every later build is served from local
# disk. The tag is upstream's, unchanged — the mirror revalidates it, so `jdk-25` still moves when
# quay moves it.
#
# All three base references here are the BUILDER's to resolve, not this file's: under the platform
# buildkitd the committed edge-vhost spellings are rewritten to the in-network registry aliases by
# the builder's own registry config (qits-containers' buildkitd.toml), and under a developer's
# `docker build` the host daemon resolves them as it always did — one committed spelling, two
# resolvers. The compile below resolves from Maven Central, plus the platform's own registry for the
# one coordinate that is not there — the shared coding-agent harness; see QITS_DOMAIN further down.
FROM mirror.qits.${QITS_DOMAIN}/quay/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25 AS build
USER root
WORKDIR /src

# Fetch the Maven distribution first, keyed only on the wrapper files, so a source-only change does
# not re-download it.
COPY mvnw .
COPY .mvn/ .mvn/
RUN ./mvnw --version

# The whole reactor, not a module list. `-am` builds workspace-daemon's dependencies from source —
# they are 1.0.0-SNAPSHOTs this repo never publishes (no distributionManagement, no <repositories>),
# so a builder container with an empty ~/.m2 has nowhere else to get them. Copying module by module
# would mean editing this file every time one is added, and forgetting to would fail the build with
# an unresolved dependency rather than anything that names the real cause. `.dockerignore` is what
# keeps this cheap — without it this line drags in every target/ dir.
COPY . .

# Both platform hosts are code plus one input, the public domain (qits-731):
#
#   https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven   hosted Maven (qits-artifacts) — the
#     coding-agent harness (eu.wohlben.qits:qits-coding-agents) lives only here; every other
#     dependency is on Maven Central. `.qits-maven-settings.xml` mirrors the `qits-maven` repository
#     id onto this address — an exact id match, which is what gets past Maven's external:http:*
#     blocker without permitting arbitrary HTTP repositories. Unlike Central below, this one is NOT
#     optional: there is nowhere else to get the library, so the build fails on resolution rather
#     than silently producing an image without it.
#   https://mirror.qits.$QITS_DOMAIN/mirror/maven/central      Maven Central cache (qits-mirror)
#
# `QITS_DOMAIN` is an ENV, not left as a bare ARG, because it has to reach the `runnable` stage's RUN
# below too, and that stage is built `FROM build` rather than redeclaring the ARG. The two RUNs
# derive the full URLs themselves; `wohlben.eu` is the developer-host default, so a plain host-side
# `docker build` still works.
ARG QITS_DOMAIN=wohlben.eu
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL
ENV QITS_DOMAIN=$QITS_DOMAIN

# -Dnative flips quarkus.native.enabled (this project carries its own `native` profile). Cap
# native-image RAM so the build is deterministic on small machines.
#
# The two secret mounts put the CI run's commissioned client into THIS `RUN`'s environment and
# nowhere else — not a layer, not the image history. FILE form (`/run/secrets/<id>`, read into the
# command's own environment), not the `env=` mount form: env= needs a dockerfile frontend the
# builder chooses, while the bare file mount is served identically by every frontend version — and
# under the platform builder the frontend is the builder's, not this file's, to pick.
# `.qits-maven-settings.xml` reads the two variables as the `qits-central-proxy` server; Maven
# sends them only if the mirror route ever answers 401 (edge reads are anonymous today). Absent
# secrets leave both empty (`|| true` is every hand build's state), which the settings read exactly
# as they read unset.
#
# Tests are skipped because they are not skippable HERE: CommandRegistryTest spawns real PTYs and
# the git suites fork real git, both of which want a workspace this stage does not have. `./mvnw
# verify` on a clone is the gate for those, and the CI pipeline runs it before this build so a broken
# test never costs a GraalVM compile.
#
# --- the Maven cache (qits-3025) ------------------------------------------------------------------
# Downloads are kept between builds in a cache mount, so a build fetches only what is new. The local
# repository is SPLIT: downloads go to `repository/cached/` (the mount, shared by every build on the
# node) and anything this build installs goes to `repository/installed/`, which is not mounted and
# is thrown away with the layer. So nothing a build installs can reach the shared cache.
# Builds on one node use the mount at the same time, so the resolver takes file locks, kept inside
# the mount so that all builds see the same lock files. Timeouts are in `.mvn/maven.config`.
# Temporary: the shared cache goes when the node Maven mirror lands (qits-3004); qits-3027 removes it.
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven}"; \
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$QITS_DOMAIN/mirror/maven/central}"; \
    for url in "$QITS_MAVEN_REPOSITORY_URL" "$QITS_MAVEN_CENTRAL_URL"; do \
      host=; \
      case "$url" in https://*) host=${url#https://}; host=${host%%/*}; host=${host%:[0-9]*} ;; esac; \
      case "$host" in \
        *[!A-Za-z0-9.-]* | "") QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
        *.qits."$QITS_DOMAIN") ;; \
        *) QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
      esac; \
    done; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl workspace-daemon -am package -Dnative -DskipTests \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dquarkus.native.native-image-xmx=4g \
      org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeBom \
      -DoutputFormat=json -DoutputName=sbom -DschemaVersion=1.6 \
      -Dcyclonedx.skipNotDeployed=false
# makeBom RIDES ON THE INVOCATION ABOVE rather than getting a second one: a second `./mvnw` would be
# a second layer on top of a native compile, and a re-resolve of the same reactor to produce a
# document the first run already had the model for. One RUN, one layer, one truth.
#
# cyclonedx.skipNotDeployed=false is LOAD-BEARING, measured in qits-artifacts-service on its first
# release: `workspace-daemon` is <packaging>quarkus</packaging> and ships as this image rather than
# as a jar, so it skips maven-deploy — and the plugin SKIPS deploy-skipping modules by default, with
# a green build and one INFO line. The sbom stage's COPY then fails on a file nothing wrote. The
# spelling matters too: a bare -DskipNotDeployed=false is silently ignored, and only the
# cyclonedx.-prefixed property reaches the plugin.
#
# WHAT THIS DOCUMENT COVERS, AND WHAT IT CANNOT. It is the daemon's resolved Maven closure — the
# reactor modules and the jars they pull. The toolchain underneath is a released image with its own
# release and its own document, published by qits-workspace-oci under its own coordinate; this file
# names it in one `FROM` and does not restate its contents.

# --- sbom -----------------------------------------------------------------------------------------
# The daemon module's CycloneDX document, exported so the release step can PUT it to the platform's
# SBOM store. A stage rather than a layer of the runtime image, and BEFORE the runtime stage on
# purpose: the last stage is what a plain `docker build` builds, and that must stay the image.
# `.config/qits/ci-event-release.yml` reaches this one with `--target sbom --output type=local`
# using the SAME secrets as the image build, so every layer above is a cache hit and the export
# costs seconds rather than a second native compile. It also never touches `${WORKSPACE_BASE}` —
# `--target sbom` stops here, so the export does not pull the ~3.4 GB toolchain a second time.
FROM scratch AS sbom
COPY --from=build /src/workspace-daemon/target/sbom.json /sbom.json

# --- runnable ------------------------------------------------------------------------------------
# The daemon as a RUNNABLE JAR, for qits-workspaces' pin test to download and execute.
#
# WHAT IT IS FOR. qits-workspaces pins the workspace image through this repository's released
# `qits-workspace-daemon-protocol` jar, and `WorkspaceDaemonPinIT` starts THIS daemon — at exactly
# the version that dependency names — against localhost and round-trips the real control-socket
# protocol before any workspace uses the pair. A container is out: CI step containers have no docker
# (`--cap-drop=ALL`, no privilege), and what the service talks to is the daemon inside the image, not
# the image.
#
# WHY A JAR AND NOT THE BARE NATIVE BINARY, which is what the ticket first decided. The binary is
# compiled here on `ubi9-quarkus-mandrel-builder-image` and is dynamically linked against **glibc**;
# every one of this platform's CI step images is Alpine (`maven-base` is
# maven:3.9-eclipse-temurin-25-alpine, `ci-base` is docker:cli), so **musl**. A native bare binary is
# therefore an artifact the gate could never execute — it would `assumeTrue`-skip in CI for ever,
# which is the one outcome worse than not having the test. The ticket's own note allowed either
# spelling ("native, or a runnable jar"); this is the one that runs where the gate runs.
#
# WHAT THE PIN TEST THEREFORE PROVES, AND WHAT IT DOES NOT. Same source, same reactor, same version,
# so the wire contract it exercises is exactly the one the image's daemon speaks — and the protocol
# is what a daemon bump breaks. It does not prove the native image's own linkage or its reflection
# registration; that is this repository's `docker/Dockerfile` run and its extended ITs, which is
# where it belongs.
#
# A SECOND `./mvnw`, AND THE ONLY ONE IN THIS FILE. It cannot ride the native RUN above — one Maven
# invocation produces one packaging — but it is a JVM package of a reactor already resolved into this
# layer's cache, so it costs seconds against a native compile's minutes. `--target runnable` stops
# before `${WORKSPACE_BASE}`, so the ~3.4 GB toolchain is not pulled for a 13 MB jar.
FROM build AS runnable
ARG QITS_MAVEN_REPOSITORY_URL
ARG QITS_MAVEN_CENTRAL_URL
RUN --mount=type=secret,id=qits-client-id \
    --mount=type=secret,id=qits-client-secret \
    --mount=type=cache,id=qits-maven-cached,target=/root/.m2/repository/cached \
    export QITS_MAVEN_AUTH_USR="$(cat /run/secrets/qits-client-id 2>/dev/null || true)"; \
    export QITS_MAVEN_AUTH_PSW="$(cat /run/secrets/qits-client-secret 2>/dev/null || true)"; \
    export QITS_MAVEN_REPOSITORY_URL="${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven}"; \
    export QITS_MAVEN_CENTRAL_URL="${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$QITS_DOMAIN/mirror/maven/central}"; \
    for url in "$QITS_MAVEN_REPOSITORY_URL" "$QITS_MAVEN_CENTRAL_URL"; do \
      host=; \
      case "$url" in https://*) host=${url#https://}; host=${host%%/*}; host=${host%:[0-9]*} ;; esac; \
      case "$host" in \
        *[!A-Za-z0-9.-]* | "") QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
        *.qits."$QITS_DOMAIN") ;; \
        *) QITS_MAVEN_AUTH_USR=; QITS_MAVEN_AUTH_PSW= ;; \
      esac; \
    done; \
    ./mvnw -B -ntp -s .qits-maven-settings.xml -pl workspace-daemon -am package -DskipTests \
      -Dqits.maven.repository.url="$QITS_MAVEN_REPOSITORY_URL" \
      -Daether.enhancedLocalRepository.split=true \
      -Daether.enhancedLocalRepository.splitRemoteRepository=true \
      -Daether.syncContext.named.factory=file-lock \
      -Daether.syncContext.named.nameMapper=file-gav \
      -Daether.syncContext.named.basedir.locksDir=/root/.m2/repository/cached/.locks \
      -Dquarkus.package.jar.enabled=true \
      -Dquarkus.package.jar.type=uber-jar

# The export stage proper: `FROM scratch` holding the one file, so `--output type=local` writes a
# directory with the jar in it and nothing else.
FROM scratch AS binary
COPY --from=runnable /src/workspace-daemon/target/qits-workspace-daemon.jar /qits-workspace-daemon.jar

# --- runtime: the toolchain, with the daemon as its entrypoint ------------------------------------
# The toolchain is not built here and could not be: reproducing it would put node, maven, a JDK, a
# Chromium and a native toolchain in a repo whose first rule is that a clone alone builds green with
# no monorepo and no docker. It lives in images/qits-oci-workspace and arrives as a released image.
FROM ${WORKSPACE_BASE}

# `quarkus.package.output-name` names the binary `qits-workspace-daemon` (no -runner suffix), so the
# process is identifiable in `ps`/`docker top` — which matters here more than elsewhere, since this
# is PID 1 of a container a user is working inside.
COPY --from=build /src/workspace-daemon/target/qits-workspace-daemon /usr/local/bin/qits-workspace-daemon
RUN chmod +x /usr/local/bin/qits-workspace-daemon

# NO `USER`, NO `WORKDIR`, NO `EXPOSE`, and each absence is deliberate. The base already sets
# `WORKDIR /workspace` and runs as root, which is what the user's checkout and its build tools need;
# a `USER 1001` here — which the retired bare-binary image did carry — would break every workspace.
# And nothing is exposed because WorkspaceApi binds 127.0.0.1 and is reached over the reverse tunnel
# the daemon dials out for: a peer container on qits-net gets a connection refused from the network
# stack rather than from a token check. See README.md, "The two channels".
#
# No CMD and no `sleep infinity` fallback: a container whose daemon cannot start is not a usable
# workspace, and should fail visibly rather than idle looking healthy.
# PLATFORM TRUST ANCHORS (epic qits-2524): start through qits-trust-init, which writes the anchors
# the creator put in QITS_TRUST_ANCHORS into every trust store under /etc/ssl/qits and then execs the
# daemon. It never stops the start. The base must carry it (workspace-base from 2026.1125.92124 on),
# or this entrypoint would name a missing file: the RUN fails the build instead of every container.
RUN test -x /usr/local/bin/qits-trust-init \
    || { echo "the base image has no /usr/local/bin/qits-trust-init: its workspace-base predates qits-2524" >&2; exit 1; }
ENTRYPOINT ["/usr/local/bin/qits-trust-init", "/usr/local/bin/qits-workspace-daemon"]
