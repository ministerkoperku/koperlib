#!/usr/bin/env python3
"""Fail when a release jar lacks an engine for one of the shipped platforms, or carries a stray one."""
import io
from pathlib import Path
import sys
import zipfile

PLATFORMS = {'linux-x86_64': 'lib{}.so', 'windows-x86_64': '{}.dll', 'macos-aarch64': 'lib{}.dylib',
             'macos-x86_64': 'lib{}.dylib', 'android-aarch64': 'lib{}.so'}
MAGIC = {'linux-x86_64': b'\x7fELF', 'windows-x86_64': b'MZ', 'macos-aarch64': b'\xcf\xfa\xed\xfe',
         'macos-x86_64': b'\xcf\xfa\xed\xfe', 'android-aarch64': b'\x7fELF'}
# where the header names the cpu, and what it says there
CPU = {'linux-x86_64': (18, b'\x3e\x00'), 'android-aarch64': (18, b'\xb7\x00'),
       'macos-aarch64': (4, b'\x0c\x00\x00\x01'), 'macos-x86_64': (4, b'\x07\x00\x00\x01')}
# khysics carries elpe too, its ElpeKoperer loads it from there
ENGINES = {'koperlib-kender': ['koperlib_engine'], 'koperlib-fullpack': ['koperlib_fullpack_engine'],
           'koperlib-khysics': ['koperlib_khysics_engine', 'koperlib_elpe_engine'],
           'koperlib-elpe': ['koperlib_elpe_engine'], 'koperlib-kodel': ['koperlib_kodel_engine']}

seen, bad = set(), []
for path in sorted(Path(sys.argv[1]).glob('*.jar')):
    with zipfile.ZipFile(path) as release:
        for nested in (n for n in release.namelist() if n.startswith('META-INF/jars/') and n.endswith('.jar')):
            module = next((m for m in ENGINES if Path(nested).name.startswith(m + '-')), None)
            with zipfile.ZipFile(io.BytesIO(release.read(nested))) as jar:
                found = {n for n in jar.namelist() if n.startswith('native/') and not n.endswith('/')}
                wanted = {f'native/{p}/{pattern.format(engine)}': p
                          for engine in ENGINES.get(module, []) for p, pattern in PLATFORMS.items()}
                bad += [f'{path.name}: {nested} has no {n}' for n in wanted if n not in found]
                bad += [f'{path.name}: {nested} has a stray {n}' for n in found if n not in wanted]
                for name in found & set(wanted):
                    data, platform = jar.read(name), wanted[name]
                    at, cpu = CPU.get(platform, (0, b''))
                    if not data.startswith(MAGIC[platform]) or data[at:at + len(cpu)] != cpu:
                        bad.append(f'{path.name}: {name} is not a {platform} library')
                if module: seen.add(module)
bad += [f'no jar carries {m}' for m in ENGINES if m not in seen]
print('\n'.join(bad) or f'{len(seen)} engines on {len(PLATFORMS)} platforms, all there')
sys.exit(bool(bad))
