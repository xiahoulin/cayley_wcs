#!/usr/bin/env bash
set -euo pipefail
# The isolated Docker/Maven runner uses PowerShell 7 on both Windows and Linux.
exec pwsh -NoProfile -File "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/test_motion_idle.ps1" "$@"
