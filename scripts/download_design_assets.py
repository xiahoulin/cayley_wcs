"""Download the exact static files supplied by Figma design context."""
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import json
import subprocess

root = Path(__file__).resolve().parents[1]
manifest = json.loads((root / 'docs/design/industrial-prototype-20261115/implementation-assets.json').read_text(encoding='utf-8'))
target = root / 'frontend/src/assets/design'
target.mkdir(parents=True, exist_ok=True)
items = [asset for assets in manifest.values() for asset in assets]

def download(asset):
    output = target / asset['file']
    if not output.exists() or not output.stat().st_size:
        subprocess.run(['curl.exe', '-fL', '--retry', '2', '--silent', '--show-error', asset['url'], '-o', str(output)], check=True)
    if not output.stat().st_size:
        raise RuntimeError(f"Empty Figma asset: {output.name}")
    return output.stat().st_size

with ThreadPoolExecutor(max_workers=8) as pool:
    sizes = list(pool.map(download, items))
print(json.dumps({'files': len(sizes), 'bytes': sum(sizes)}))
