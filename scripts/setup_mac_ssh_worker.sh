#!/usr/bin/env bash
# Sets up a permanent PocketCraft Studio SSH render worker (SAM 2.1 + MatAnyone)
# on macOS (Apple Silicon MPS) or Linux (CUDA / CPU).
#
# Layout created under ~/.pocketcraft/:
#   ~/.pocketcraft/bin/pocketcraft                        Headless CLI launcher
#   ~/.pocketcraft/lib/pocketcraft-desktop.jar            Desktop/CLI uber-JAR
#   ~/.pocketcraft/scripts/pocketcraft_matanyone_worker.py Studio matting worker
#   ~/.pocketcraft/matanyone_venv/                        Isolated Python venv
#   ~/.pocketcraft/models/                                Persistent SAM/YOLO weights

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PC_HOME="$HOME/.pocketcraft"
BIN_DIR="$PC_HOME/bin"
LIB_DIR="$PC_HOME/lib"
SCRIPTS_DIR="$PC_HOME/scripts"
MODELS_DIR="$PC_HOME/models"
VENV_DIR="$PC_HOME/matanyone_venv"

JAR_ARG="${1:-}"
JAVA_BIN="${JAVA_BIN:-$(command -v java || true)}"

mkdir -p "$BIN_DIR" "$LIB_DIR" "$SCRIPTS_DIR" "$MODELS_DIR"

echo "==> Installing Studio MatAnyone worker script..."
cp "$REPO_ROOT/scripts/pocketcraft_matanyone_worker.py" "$SCRIPTS_DIR/pocketcraft_matanyone_worker.py"
chmod +x "$SCRIPTS_DIR/pocketcraft_matanyone_worker.py"

echo "==> Setting up Python venv at $VENV_DIR..."
if [ ! -x "$VENV_DIR/bin/python" ]; then
  if command -v uv >/dev/null 2>&1; then
    PYTHON_CANDIDATE="$(command -v python3.11 || command -v python3)"
    uv venv --python "$PYTHON_CANDIDATE" "$VENV_DIR"
  else
    python3 -m venv "$VENV_DIR"
  fi
fi

echo "==> Installing PyTorch, Ultralytics SAM 2.1, and MatAnyone..."
PKGS=(
  torch torchvision opencv-python-headless pillow numpy
  imageio imageio-ffmpeg tqdm huggingface_hub omegaconf
  hydra-core ultralytics "git+https://github.com/pq-yang/MatAnyone.git"
)
if command -v uv >/dev/null 2>&1; then
  uv pip install --python "$VENV_DIR/bin/python" "${PKGS[@]}"
else
  "$VENV_DIR/bin/python" -m pip install --upgrade pip
  "$VENV_DIR/bin/python" -m pip install "${PKGS[@]}"
fi

echo "==> Installing PocketCraft CLI launcher..."
if [ -n "$JAR_ARG" ] && [ -f "$JAR_ARG" ]; then
  cp "$JAR_ARG" "$LIB_DIR/pocketcraft-desktop.jar"
elif [ ! -f "$LIB_DIR/pocketcraft-desktop.jar" ]; then
  echo "    Building :desktop:packageUberJarForCurrentOS..."
  (cd "$REPO_ROOT" && ./gradlew :desktop:packageUberJarForCurrentOS)
  BUILT_JAR="$(find "$REPO_ROOT/desktop/build/compose/jars" -maxdepth 1 -name '*.jar' | head -n 1 || true)"
  if [ -z "$BUILT_JAR" ] || [ ! -f "$BUILT_JAR" ]; then
    echo "ERROR: Built uber-JAR not found under desktop/build/compose/jars" >&2
    exit 1
  fi
  cp "$BUILT_JAR" "$LIB_DIR/pocketcraft-desktop.jar"
fi

cat > "$BIN_DIR/pocketcraft" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
export PYTORCH_ENABLE_MPS_FALLBACK=1
export POCKETCRAFT_MATANYONE_PYTHON="${POCKETCRAFT_MATANYONE_PYTHON:-$HOME/.pocketcraft/matanyone_venv/bin/python}"
export POCKETCRAFT_MODELS_DIR="${POCKETCRAFT_MODELS_DIR:-$HOME/.pocketcraft/models}"
JAVA_CMD="${JAVA_CMD:-java}"
exec "$JAVA_CMD" --enable-native-access=ALL-UNNAMED -jar "$HOME/.pocketcraft/lib/pocketcraft-desktop.jar" "$@"
EOF
chmod +x "$BIN_DIR/pocketcraft"

echo "==> Checking SSH key setup..."
mkdir -p "$HOME/.ssh"
chmod 700 "$HOME/.ssh"
touch "$HOME/.ssh/authorized_keys"
chmod 600 "$HOME/.ssh/authorized_keys"

if [ ! -f "$HOME/.ssh/pocketcraft_ed25519" ]; then
  ssh-keygen -t ed25519 -N "" -C "pocketcraft-ssh-worker" -f "$HOME/.ssh/pocketcraft_ed25519" >/dev/null
  echo "    Generated ~/.ssh/pocketcraft_ed25519"
fi
PUBKEY="$(cat "$HOME/.ssh/pocketcraft_ed25519.pub")"
if ! grep -qxF "$PUBKEY" "$HOME/.ssh/authorized_keys"; then
  echo "$PUBKEY" >> "$HOME/.ssh/authorized_keys"
  echo "    Added ~/.ssh/pocketcraft_ed25519.pub to ~/.ssh/authorized_keys"
fi

LAN_IP="$(ipconfig getifaddr en0 2>/dev/null || hostname -I 2>/dev/null | awk '{print $1}' || echo '<IP>')"
LOCAL_HOST="$(scutil --get LocalHostName 2>/dev/null && true || hostname)"
SSH_PORT_STATUS="AUS"
if lsof -nP -iTCP:22 -sTCP:LISTEN >/dev/null 2>&1; then
  SSH_PORT_STATUS="AKTIV (Port 22 offen)"
fi

echo ""
echo "=========================================================="
echo "PocketCraft Mac/PC Studio-Worker ist bereit!"
echo "  User:        $USER"
echo "  LAN-IP:      $LAN_IP"
echo "  Hostname:    ${LOCAL_HOST}.local"
echo "  Remote Cmd:  ~/.pocketcraft/bin/pocketcraft"
echo "  Private Key: ~/.ssh/pocketcraft_ed25519"
echo "  SSH Port 22: $SSH_PORT_STATUS"
if [ "$SSH_PORT_STATUS" = "AUS" ]; then
  echo "  -> Auf macOS aktivieren: Systemeinstellungen -> Allgemein"
  echo "     -> Teilen -> Entfernte Anmeldung (SSH) einschalten."
fi
echo "=========================================================="
