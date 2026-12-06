#!/usr/bin/env bash
# Installs the python environment used by BACMMAN's UnixEngine (Linux and macOS): TensorFlow in a virtual environment.
# No administrator rights are needed, and nothing is installed outside the environment root directory.
#  - Linux (TensorFlow >= 2.14): TensorFlow comes with its CUDA libraries (pip package tensorflow[and-cuda]): only the NVIDIA driver is
#    required to run on the GPU.
#  - macOS on Apple silicon (M1, M2...): TensorFlow and Apple's plugin tensorflow-metal, which runs on the GPU. The
#    compatible pairs are read from tensorflow-metal-versions.txt (see that file). TensorFlow versions more recent than
#    the list are installed as "untested", with the most recent tensorflow-metal.
#    In all cases the installation is kept only if TensorFlow computes the same results on the GPU as on the CPU.
#  - macOS on Intel: TensorFlow on the CPU (TensorFlow <= 2.16).
#
# Usage: install-bacmman-unixengine.sh <root directory> <tensorflow version> [--update]
#   <root>/tensorflow-<version>/venv     virtual environment
#   <root>/tensorflow-<version>/run-python.sh   launcher (sets the paths of the CUDA libraries) used by BACMMAN
#   <root>/tensorflow-<version>/VERSION  marker read by BACMMAN, written at the end of a successful installation
#   <root>/bin/uv                        uv (https://docs.astral.sh/uv), downloaded if not found on the PATH
#   <root>/python, <root>/cache          python installations and package cache of uv
# --update: the environment is re-created (latest compatible packages)
# Training environments (python environments in which BACMMAN trains models, see PythonTrainingContainer) are installed by
# the same script, with these optional environment variables:
#   BACMMAN_ENV_DIR        directory of the environment (default: <root>/tensorflow-<version>)
#   BACMMAN_REQUIREMENTS   file of pip requirements installed after TensorFlow (one per line; TensorFlow's version is kept)
#   BACMMAN_DOWNLOADS      file of scripts downloaded to the environment directory: one "<url> <file name>" per line
#   BACMMAN_ENV_VARS       file of environment variables set by run-python.sh: one "NAME=value" per line
#   BACMMAN_UPGRADE        if not empty, the packages of BACMMAN_REQUIREMENTS are upgraded (latest compatible versions)
#   BACMMAN_ENV_ID         identifier of the content of the environment, written in the marker file VERSION
# Environment variable BACMMAN_METAL_TABLE: path of tensorflow-metal-versions.txt (default: next to this script)
# The whole environment can be removed by deleting <root>.
# Compatible with bash 3.2 (default bash of macOS).
set -euo pipefail

ENV_LAYOUT_VERSION=1
ROOT="${1:?root directory}"
TF_VERSION="${2:?tensorflow version}"
UPDATE="${3:-}"
ENV_DIR="${BACMMAN_ENV_DIR:-$ROOT/tensorflow-$TF_VERSION}"
VENV="$ENV_DIR/venv"

step() { echo "--- $*"; }
fail() { echo "ERROR: $*" >&2; exit 1; }

# ---------------------------------------------------------------------------------------------------- platform
OS="$(uname -s)"
ARCH="$(uname -m)"
if [ "$OS" = "Darwin" ] && [ "$ARCH" = "x86_64" ] && [ "$(sysctl -n hw.optional.arm64 2>/dev/null || echo 0)" = "1" ]; then
  # Apple silicon, but this script runs under Rosetta (e.g. BACMMAN started with an Intel java): install natively
  if [ -z "${BACMMAN_INSTALLER_NATIVE:-}" ] && command -v arch >/dev/null 2>&1; then
    echo "running natively on Apple silicon (was started under Rosetta)"
    exec env BACMMAN_INSTALLER_NATIVE=1 arch -arm64 /bin/bash "$0" "$@"
  fi
  fail "could not run natively on Apple silicon (Rosetta)"
fi
case "$OS" in
  Linux) PLATFORM=linux ;;
  Darwin) if [ "$ARCH" = "arm64" ]; then PLATFORM=mac-arm64; else PLATFORM=mac-x86_64; fi ;;
  *) fail "unsupported system: $OS" ;;
esac
echo "platform: $PLATFORM"

# ---------------------------------------------------------------------------------------------------- Apple silicon
# tested TensorFlow / tensorflow-metal pairs: one line "<tensorflow version> <tensorflow-metal version>" per pair
METAL_TABLE="${BACMMAN_METAL_TABLE:-$(dirname "$0")/tensorflow-metal-versions.txt}"
table_lines() {
  [ -f "$METAL_TABLE" ] || fail "list of TensorFlow versions for Apple processors not found: $METAL_TABLE"
  awk '$0 !~ /^[[:space:]]*#/ && NF >= 2 { print $1, $2 }' "$METAL_TABLE"
}
metal_version() {  # tensorflow-metal version of a tested TensorFlow version; nothing if the version is not listed
  table_lines | awk -v v="$1" '$1 == v { print $2; exit }'
}
tested_versions() { table_lines | awk '{ printf "%s ", $1 }'; }
version_gt() {  # true if version $1 > version $2 (x.y.z)
  local a1 a2 a3 b1 b2 b3
  IFS=. read -r a1 a2 a3 <<< "$1"; IFS=. read -r b1 b2 b3 <<< "$2"
  if [ "$a1" -ne "$b1" ]; then [ "$a1" -gt "$b1" ]; return; fi
  if [ "$a2" -ne "$b2" ]; then [ "$a2" -gt "$b2" ]; return; fi
  [ "$a3" -gt "$b3" ]
}
latest_tested_version() {
  local latest="" v
  for v in $(tested_versions); do
    if [ -z "$latest" ] || version_gt "$v" "$latest"; then latest="$v"; fi
  done
  echo "$latest"
}

# ---------------------------------------------------------------------------------------------------- versions
# python version and packages compatible with the TensorFlow version and the platform
NO_TF=""
EXTRA=()
METAL_TESTED=""
if [ "$TF_VERSION" = "none" ]; then  # environment without TensorFlow (e.g. jupyter for data analysis)
  NO_TF=yes
  PY=3.12
  TF_PACKAGE=""
else
  [[ "$TF_VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail "invalid TensorFlow version: \"$TF_VERSION\" (expected 2.x.y, e.g. 2.18.0)"
  IFS=. read -r TF_MAJOR TF_MINOR _ <<< "$TF_VERSION"
  [ "$TF_MAJOR" = "2" ] || fail "only TensorFlow 2.x is supported (requested: $TF_VERSION)"
  EXTRA=()
  METAL_TESTED=""
  if [ "$TF_MINOR" -ge 16 ]; then PY=3.12
  elif [ "$TF_MINOR" -ge 12 ]; then PY=3.11
  else PY=3.9
  fi
  case "$PLATFORM" in
    linux)
      # from 2.14, the CUDA libraries are installed as python packages. Older versions would need CUDA and cuDNN installed
      # on the system in the exact versions they were built for, otherwise they silently run on the CPU: not supported
      [ "$TF_MINOR" -ge 14 ] || fail "TensorFlow $TF_VERSION is not supported on Linux (oldest version: 2.14.0, which installs the CUDA libraries needed to use the GPU). Use DockerEngine for older versions"
      TF_PACKAGE="tensorflow[and-cuda]==$TF_VERSION"
      ;;
    mac-arm64)
      METAL="$(metal_version "$TF_VERSION")"
      METAL_TESTED=yes
      if [ -z "$METAL" ]; then
        LATEST="$(latest_tested_version)"
        if version_gt "$TF_VERSION" "$LATEST"; then
          METAL_TESTED=no
          echo "WARNING: TensorFlow $TF_VERSION has not been tested with the GPU of Apple processors (most recent tested version: $LATEST)."
          echo "         The most recent tensorflow-metal plugin is installed, and kept only if it gives the same results on the GPU as on the CPU."
        else
          fail "TensorFlow $TF_VERSION cannot run on the GPU of Apple processors (no compatible tensorflow-metal plugin). Choose one of: $(tested_versions)or a version more recent than $LATEST"
        fi
      fi
      if [ "$TF_MINOR" -le 12 ]; then TF_PACKAGE="tensorflow-macos==$TF_VERSION"   # Apple's build, before arm64 wheels of tensorflow
      else TF_PACKAGE="tensorflow==$TF_VERSION"
      fi
      # python versions with wheels of both packages
      if [ "$TF_MINOR" -le 8 ]; then PY=3.9
      elif [ "$TF_MINOR" -le 12 ]; then PY=3.10
      elif [ "$TF_MINOR" -le 17 ]; then PY=3.11   # tensorflow-metal 1.1.0: python <= 3.11
      else PY=3.12                                # tensorflow-metal 1.2.0: python <= 3.12
      fi
      if [ "$METAL_TESTED" = "yes" ]; then EXTRA+=("tensorflow-metal==$METAL")
      else EXTRA+=("tensorflow-metal")   # most recent release
      fi
      ;;
    mac-x86_64)
      [ "$TF_MINOR" -le 16 ] || fail "TensorFlow > 2.16 is not available for Macs with Intel processors (requested: $TF_VERSION, most recent: 2.16.2)"
      TF_PACKAGE="tensorflow==$TF_VERSION"
      echo "WARNING: on Macs with Intel processors, TensorFlow runs on the CPU"
      ;;
  esac
  if [ "$TF_MINOR" -lt 18 ]; then EXTRA+=("numpy<2"); fi
  if [ "$TF_MINOR" -lt 10 ]; then EXTRA+=("protobuf<3.20"); fi
fi
if [ -n "${BACMMAN_INSTALLER_DRY_RUN:-}" ]; then  # for tests: prints the choices and exits
  echo "PLATFORM=$PLATFORM PYTHON=$PY PACKAGES=$TF_PACKAGE ${EXTRA[*]+${EXTRA[*]}} TESTED=$METAL_TESTED"
  exit 0
fi

mkdir -p "$ROOT"
export UV_PYTHON_INSTALL_DIR="$ROOT/python"
export UV_CACHE_DIR="$ROOT/cache"
export UV_NO_PROGRESS=1

# ---------------------------------------------------------------------------------------------------- uv
UV=""
if [ -x "$ROOT/bin/uv" ]; then UV="$ROOT/bin/uv"
elif command -v uv >/dev/null 2>&1; then UV="$(command -v uv)"
else
  step "downloading uv (python package manager) to $ROOT/bin"
  mkdir -p "$ROOT/bin"
  if command -v curl >/dev/null 2>&1; then
    curl -LsSf https://astral.sh/uv/install.sh | env UV_INSTALL_DIR="$ROOT/bin" UV_NO_MODIFY_PATH=1 INSTALLER_NO_MODIFY_PATH=1 sh
  elif command -v wget >/dev/null 2>&1; then
    wget -qO- https://astral.sh/uv/install.sh | env UV_INSTALL_DIR="$ROOT/bin" UV_NO_MODIFY_PATH=1 INSTALLER_NO_MODIFY_PATH=1 sh
  else
    fail "curl or wget is required to download uv"
  fi
  UV="$ROOT/bin/uv"
  [ -x "$UV" ] || fail "uv could not be installed"
fi
echo "uv: $UV ($("$UV" --version))"

# ---------------------------------------------------------------------------------------------------- environment
if [ "$UPDATE" = "--update" ] && [ -d "$ENV_DIR" ]; then
  step "removing the existing environment $ENV_DIR"
  rm -rf "$ENV_DIR"
fi
rm -f "$ENV_DIR/VERSION"  # written again at the end of a successful installation
mkdir -p "$ENV_DIR"
if [ ! -x "$VENV/bin/python" ]; then
  step "creating the python $PY environment $VENV"
  "$UV" venv --python "$PY" --python-preference only-managed "$VENV"
fi
[ -n "$NO_TF" ] || step "installing TensorFlow $TF_VERSION (several hundred MB to 3 GB downloaded the first time, this can take several minutes)"
PIP_OPTIONS=()
if [ "$PLATFORM" = "linux" ]; then
  # TensorFlow 2.14.x and 2.15.0 require TensorRT with their CUDA libraries. TensorRT is not on PyPI (only on NVIDIA's
  # index), and is not used by BACMMAN: it is excluded (an override with a marker that is never true removes a package)
  printf '%s; sys_platform == "never"\n' tensorrt tensorrt-libs tensorrt-bindings > "$ENV_DIR/exclude-tensorrt.txt"
  PIP_OPTIONS+=(--override "$ENV_DIR/exclude-tensorrt.txt")
fi
# ${EXTRA[@]+...}: an empty array is "unbound" for bash < 4.4 with set -u
if [ -z "$NO_TF" ]; then
  "$UV" pip install --python "$VENV/bin/python" ${PIP_OPTIONS[@]+"${PIP_OPTIONS[@]}"} "$TF_PACKAGE" ${EXTRA[@]+"${EXTRA[@]}"}
fi

# training environments: packages and scripts of the dockerfile of the environment
if [ -n "${BACMMAN_REQUIREMENTS:-}" ] && [ -s "$BACMMAN_REQUIREMENTS" ]; then
  step "installing the packages of the environment: $(tr '\n' ' ' < "$BACMMAN_REQUIREMENTS")"
  # the version of TensorFlow (and of numpy, for TensorFlow < 2.18) must not be changed by the packages
  if [ -n "$NO_TF" ]; then : > "$ENV_DIR/constraints.txt"
  else { echo "tensorflow==$TF_VERSION"; if [ "$TF_MINOR" -lt 18 ]; then echo "numpy<2"; fi; } > "$ENV_DIR/constraints.txt"
  fi
  "$UV" pip install --python "$VENV/bin/python" ${PIP_OPTIONS[@]+"${PIP_OPTIONS[@]}"} ${BACMMAN_UPGRADE:+--upgrade} --constraint "$ENV_DIR/constraints.txt" -r "$BACMMAN_REQUIREMENTS"
fi
if [ -n "${BACMMAN_DOWNLOADS:-}" ] && [ -s "$BACMMAN_DOWNLOADS" ]; then
  while read -r URL NAME; do
    [ -n "$URL" ] || continue
    step "downloading $NAME"
    if command -v curl >/dev/null 2>&1; then curl -fLsS "$URL" -o "$ENV_DIR/$NAME" || fail "could not download $URL"
    else wget -q "$URL" -O "$ENV_DIR/$NAME" || fail "could not download $URL"
    fi
  done < "$BACMMAN_DOWNLOADS"
fi
ENV_EXPORTS=""
if [ -n "${BACMMAN_ENV_VARS:-}" ] && [ -s "$BACMMAN_ENV_VARS" ]; then
  while IFS= read -r KV; do
    case "$KV" in *=*) ENV_EXPORTS="${ENV_EXPORTS}export ${KV%%=*}=\"${KV#*=}\"
";; esac
  done < "$BACMMAN_ENV_VARS"
fi

# launcher: on Linux, the CUDA libraries installed as python packages (nvidia-*) are put on the library path, and their
# binaries (e.g. ptxas, used by XLA) on the PATH
cat > "$ENV_DIR/run-python.sh" <<'LAUNCHER'
#!/usr/bin/env bash
ENV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
for d in "$ENV_DIR"/venv/lib/python3*/site-packages/nvidia/*/lib; do
  [ -d "$d" ] && LD_LIBRARY_PATH="$d${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
done
for d in "$ENV_DIR"/venv/lib/python3*/site-packages/nvidia/*/bin; do
  [ -d "$d" ] && PATH="$d:$PATH"
done
export LD_LIBRARY_PATH PATH
LAUNCHER
printf '%s' "$ENV_EXPORTS" >> "$ENV_DIR/run-python.sh"
echo 'exec "$ENV_DIR/venv/bin/python" "$@"' >> "$ENV_DIR/run-python.sh"
chmod +x "$ENV_DIR/run-python.sh"

# ---------------------------------------------------------------------------------------------------- check
step "checking the installation"
# On Apple silicon, a small computation using the operations of segmentation networks (convolution, pooling, resize,
# matrix product) runs on the GPU and on the CPU, and the results are compared: this detects an incompatible
# tensorflow-metal plugin (not loaded, or wrong results), including for untested TensorFlow versions.
CHECK_OK=yes
if [ -n "$NO_TF" ]; then "$ENV_DIR/run-python.sh" -c "import sys; print(sys.version)" || CHECK_OK=no; fi
[ -n "$NO_TF" ] || BACMMAN_PLATFORM="$PLATFORM" "$ENV_DIR/run-python.sh" - <<'CHECK' || CHECK_OK=no
import os, sys
os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import numpy as np
import tensorflow as tf
gpus = tf.config.list_physical_devices("GPU")
print(f"TENSORFLOW={tf.__version__}")
def gpu_name(g):
    try:
        name = tf.config.experimental.get_device_details(g).get("device_name")
    except Exception:
        name = None
    return name or ("Apple GPU (Metal)" if sys.platform == "darwin" else g.name)
print(f"GPUS={len(gpus)} {', '.join(gpu_name(g) for g in gpus)}")
if os.environ.get("BACMMAN_PLATFORM") == "mac-arm64":
    if not gpus:
        print("ERROR: the tensorflow-metal plugin could not be loaded: TensorFlow does not see the GPU of the Apple processor (see the messages above)")
        sys.exit(1)
    rng = np.random.RandomState(0)
    x = rng.uniform(size=(2, 64, 64, 8)).astype(np.float32)
    k1 = rng.normal(size=(3, 3, 8, 16)).astype(np.float32)
    k2 = rng.normal(size=(3, 3, 16, 4)).astype(np.float32)
    w = rng.normal(size=(4, 4)).astype(np.float32)
    def compute():
        y = tf.nn.relu(tf.nn.conv2d(tf.constant(x), k1, 1, "SAME"))
        y = tf.nn.max_pool2d(y, 2, 2, "VALID")
        y = tf.nn.conv2d(y, k2, 1, "SAME")
        y = tf.image.resize(y, (64, 64), method="bilinear")
        return tf.reshape(tf.matmul(tf.reshape(y, (-1, 4)), w), (2, 64, 64, 4))
    with tf.device("/CPU:0"):
        ref = compute().numpy()
    with tf.device("/GPU:0"):
        out = compute()
        device = out.device
        out = out.numpy()
    error = float(np.max(np.abs(out - ref)) / (np.max(np.abs(ref)) + 1e-6))
    print(f"GPU_CHECK device={device} relative_difference={error:.2e}")
    if "GPU" not in device.upper():
        print("ERROR: the computation did not run on the GPU")
        sys.exit(1)
    if not np.isfinite(error) or error > 1e-3:
        print("ERROR: the GPU gives different results from the CPU")
        sys.exit(1)
    print("GPU check passed: same results on the GPU as on the CPU")
elif not gpus:
    if sys.platform == "darwin":
        print("WARNING: no GPU visible to TensorFlow: predictions will run on the CPU")
    else:
        print("WARNING: no GPU visible to TensorFlow: predictions will run on the CPU (is the NVIDIA driver installed? see nvidia-smi)")
CHECK
if [ "$CHECK_OK" = "no" ]; then
  if [ "$PLATFORM" = "mac-arm64" ]; then
    if [ "$METAL_TESTED" = "no" ]; then
      fail "TensorFlow $TF_VERSION does not work with the GPU of Apple processors (untested version, the tensorflow-metal plugin is not compatible). Choose a tested version, e.g. $(latest_tested_version)."
    fi
    fail "TensorFlow $TF_VERSION does not work with the GPU of this Mac. Try another TensorFlow version, or update macOS."
  fi
  fail "TensorFlow could not be loaded (see the messages above). Try \"Update Python Environment\"."
fi

MARKER="env=$ENV_LAYOUT_VERSION tensorflow=$TF_VERSION python=$PY platform=$PLATFORM"
if [ "$PLATFORM" = "mac-arm64" ]; then
  METAL_INSTALLED="$("$VENV/bin/python" -c 'from importlib.metadata import version; print(version("tensorflow-metal"))' 2>/dev/null || echo "?")"
  MARKER="$MARKER tensorflow-metal=$METAL_INSTALLED tested=$METAL_TESTED"
fi
if [ -n "${BACMMAN_ENV_ID:-}" ]; then MARKER="$MARKER content=$BACMMAN_ENV_ID"; fi
echo "$MARKER" > "$ENV_DIR/VERSION"
step "environment installed in $ENV_DIR (TensorFlow: $TF_VERSION)"
