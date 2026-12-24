# Sourced by the scripts that start a container: the build image, the one-at-a-time guard and `docker run`.
IMAGE=dotc-native-build
DOCKER_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# the host side of -v gets a Windows-style path in Git Bash
host_path() { if command -v cygpath >/dev/null 2>&1; then cygpath -m "$1"; else echo "$1"; fi; }

# Refuses to start while another container of this project runs on the (shared) Docker host, so that only one
# sbt/linker JVM at a time uses its memory (FORCE_PARALLEL=1 skips the check), then builds the image.
prepare_docker() {
  if [[ -z "${FORCE_PARALLEL:-}" ]] && [[ -n "$(docker ps -q --filter ancestor=$IMAGE 2>/dev/null)" ]]; then
    echo "another $IMAGE container is running on the Docker host; wait for it (or FORCE_PARALLEL=1)" >&2
    exit 3
  fi
  # MSYS would rewrite /out etc. in docker arguments
  export MSYS_NO_PATHCONV=1
  docker build -q -t $IMAGE "$(host_path "$DOCKER_DIR")" >/dev/null
}

# docker_run <host dir mounted at /out> <volume mounted at /work> [docker options...] <command...>
# The command follows $IMAGE among the arguments. The sbt and coursier caches are a shared volume.
docker_run() {
  local out="$1" work="$2"; shift 2
  docker run --rm -i --memory "${DOCKER_MEMORY:-10g}" -v "$(host_path "$out"):/out" -v dotc-native-cache:/cache -v "$work:/work" "$@"
}
