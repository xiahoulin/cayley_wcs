"""Prepare vector-only assets for the Figma prototype; never contacts WCS."""
import concurrent.futures
import json
import pathlib
import urllib.request

ROOT = pathlib.Path(__file__).parent
ICONS = ['layout-dashboard', 'workflow', 'sliders-horizontal', 'bell', 'chart-no-axes-combined',
         'blocks', 'triangle-alert', 'boxes', 'shield-check', 'link', 'plug', 'webhook',
         'book-open', 'chevron-right', 'chevron-down', 'plus', 'search', 'settings-2',
         'folder-open', 'file-code-2', 'upload', 'download', 'save', 'play', 'pause',
         'square', 'check', 'x', 'arrow-up', 'arrow-down', 'repeat-2', 'git-branch',
         'clock-3', 'code-2', 'variable', 'corner-down-right', 'circle-dot', 'navigation',
         'battery-medium', 'radio', 'cpu', 'truck', 'box', 'arrow-right', 'refresh-cw',
         'log-out', 'move', 'eye', 'activity', 'database', 'circle-check', 'filter', 'lock-keyhole']

def fetch(name):
    url = f'https://raw.githubusercontent.com/lucide-icons/lucide/0.468.0/icons/{name}.svg'
    try:
        return name, urllib.request.urlopen(url, timeout=25).read().decode()
    except Exception as error:
        print(f'{name}: {error}')
        return name, None

if __name__ == '__main__':
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        data = dict(pool.map(fetch, ICONS))
    (ROOT / 'icons.json').write_text(json.dumps(data, ensure_ascii=False), encoding='utf-8')
    license_url = 'https://raw.githubusercontent.com/lucide-icons/lucide/main/LICENSE'
    (ROOT / 'LUCIDE-LICENSE').write_bytes(urllib.request.urlopen(license_url, timeout=25).read())
    print(f'{len(data)} Lucide SVG icons prepared')
