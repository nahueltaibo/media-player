#!/usr/bin/env bash
# Installs the demo-video tools into ~/.cache/media-player-demo/venv and fetches the Kokoro model (~350 MB).
set -euo pipefail
VENV="${DEMO_VENV:-$HOME/.cache/media-player-demo/venv}"
command -v ffmpeg >/dev/null || { echo "Install ffmpeg first (apt install ffmpeg / winget install Gyan.FFmpeg)"; exit 1; }
[ -x "$VENV/bin/python" ] || [ -x "$VENV/Scripts/python.exe" ] || python3 -m venv "$VENV"
PY="$VENV/bin/python"; [ -x "$PY" ] || PY="$VENV/Scripts/python.exe"
"$PY" -m pip install -q -r "$(dirname "$0")/requirements.txt"
"$PY" -c "import sys; sys.path.insert(0, '$(dirname "$0")'); import make_demo; print('Kokoro model in', make_demo.model_dir())"
echo "Run: $PY $(dirname "$0")/make_demo.py <storyboard.json>"
