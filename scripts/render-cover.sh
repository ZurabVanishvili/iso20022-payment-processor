#!/usr/bin/env bash
# Renders the portfolio images from docs/architecture.mmd:
#
#   docs/architecture.png  the diagram on its own (mermaid-cli)
#   docs/cover.png         exactly 1600x1200: title, the same diagram, the stack line
#
#   ./scripts/render-cover.sh
#
# Needs Node (for npx @mermaid-js/mermaid-cli) and a Chromium-based browser for the final screenshot.
# Set CHROME to its path if it is not found below. The last step reads the PNG header and fails unless
# the cover is exactly 1600x1200.

set -euo pipefail
cd "$(dirname "$0")/.."

OUT=target/cover
mkdir -p "$OUT"

npx -y @mermaid-js/mermaid-cli -i docs/architecture.mmd -o docs/architecture.png -b white -s 2
npx -y @mermaid-js/mermaid-cli -i docs/architecture.mmd -o "$OUT/architecture.svg" -b white

if [[ -z "${CHROME:-}" ]]; then
    for candidate in \
        "/c/Program Files/Google/Chrome/Application/chrome.exe" \
        "/c/Program Files (x86)/Microsoft/Edge/Application/msedge.exe" \
        "$(command -v google-chrome || true)" \
        "$(command -v chromium || true)" \
        "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"; do
        if [[ -n "$candidate" && -x "$candidate" ]]; then CHROME="$candidate"; break; fi
    done
fi
[[ -n "${CHROME:-}" ]] || { echo "No Chromium-based browser found; set CHROME" >&2; exit 1; }

cat > "$OUT/cover.html" <<'HTML'
<!DOCTYPE html>
<html><head><meta charset="utf-8"><style>
  html, body { margin: 0; width: 1600px; height: 1200px; background: #ffffff; overflow: hidden; }
  body { font-family: "Segoe UI", "Helvetica Neue", Arial, sans-serif; color: #1a1a1a;
         display: flex; flex-direction: column; box-sizing: border-box; padding: 70px 70px 56px; }
  h1 { margin: 0; font-size: 58px; font-weight: 650; letter-spacing: -0.5px; color: #1f4e79; }
  p.sub { margin: 16px 0 0; font-size: 27px; color: #3d4a57; line-height: 1.35; }
  .diagram { flex: 1; display: flex; align-items: center; justify-content: center; margin: 36px 0 28px; }
  .diagram img { max-width: 100%; max-height: 100%; }
  p.stack { margin: 0; padding-top: 22px; border-top: 2px solid #e1e8f0; font-size: 24px; color: #3d4a57; }
</style></head><body>
  <h1>ISO 20022 Payment Processor</h1>
  <p class="sub">Signed pain.001 in, pacs.008 events out. Validated, stored exactly once,
     published through a transactional outbox that survives broker outages and crashes.</p>
  <div class="diagram"><img src="architecture.svg" alt="architecture"></div>
  <p class="stack">Java 21 &middot; Spring Boot 3.5 &middot; PostgreSQL 16 &middot; Kafka 4.0 &middot;
     Testcontainers &middot; Docker Compose</p>
</body></html>
HTML

# A path the browser can open on any OS: Git Bash hands Windows programs a converted path.
html_path="$(cd "$OUT" && pwd -W 2>/dev/null || (cd "$OUT" && pwd))/cover.html"
cover_path="$(pwd -W 2>/dev/null || pwd)/docs/cover.png"

"$CHROME" --headless=new --disable-gpu --hide-scrollbars --force-device-scale-factor=1 \
    --window-size=1600,1200 --screenshot="$cover_path" "file:///${html_path#/}" >/dev/null 2>&1

# Bytes 16-23 of a PNG are the IHDR width and height, big-endian.
read -r width height < <(od -An -tu1 -j16 -N8 docs/cover.png \
    | awk '{ printf "%d %d\n", $1*16777216 + $2*65536 + $3*256 + $4, $5*16777216 + $6*65536 + $7*256 + $8 }')
echo "docs/cover.png: ${width}x${height}"
[[ "$width" == 1600 && "$height" == 1200 ]] || { echo "cover is not 1600x1200" >&2; exit 1; }
