# Build environment for the Scala Native build of dotc (see build-native.sh).
FROM eclipse-temurin:21-jdk-noble

RUN apt-get update && apt-get install -y --no-install-recommends \
      clang lld libunwind-dev libstdc++-13-dev zlib1g-dev \
      git curl ca-certificates rsync unzip time \
    && rm -rf /var/lib/apt/lists/*

# Node 22 for running the Scala.js build of dotc (portable/test/run.sh docker-node); copied from the official image
COPY --from=node:22-bookworm-slim /usr/local/bin/node /usr/local/bin/node

ARG SBT_VERSION=1.11.7
RUN curl -fsSL "https://github.com/sbt/sbt/releases/download/v${SBT_VERSION}/sbt-${SBT_VERSION}.tgz" \
      | tar -xz -C /opt && ln -s /opt/sbt/bin/sbt /usr/local/bin/sbt

# Caches live in named volumes (mounted over these paths).
ENV SBT_OPTS="-Dsbt.global.base=/cache/sbt-global -Dsbt.boot.directory=/cache/sbt-boot -Dsbt.ivy.home=/cache/ivy2 -Dsbt.coursier.home=/cache/coursier" \
    COURSIER_CACHE=/cache/coursier/cache \
    CC=clang CXX=clang++
WORKDIR /work
