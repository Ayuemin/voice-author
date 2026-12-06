"""Final APK ABI, ELF alignment and digest verification (stdlib only)."""
import hashlib
import json
import os
from pathlib import Path
import struct
import zipfile

apk = Path(os.environ.get('APK_FILE', 'app/build/outputs/apk/debug/app-debug.apk'))
report = Path('app/build/apk-verification')
report.mkdir(parents=True, exist_ok=True)
sha = os.environ['GITHUB_SHA']
abis = set()
native = []
with zipfile.ZipFile(apk) as z:
    assert 'AndroidManifest.xml' in z.namelist() and 'classes.dex' in z.namelist()
    for name in z.namelist():
        if not name.startswith('lib/') or not name.endswith('.so'):
            continue
        abi = name.split('/')[1]
        assert abi in {'arm64-v8a', 'x86_64'}, name
        abis.add(abi)
        data = z.read(name)
        assert data[:6] == b'\x7fELF\x02\x01', name
        machine = struct.unpack_from('<H', data, 18)[0]
        assert machine == {'arm64-v8a': 183, 'x86_64': 62}[abi]
        offset = struct.unpack_from('<Q', data, 32)[0]
        entry_size, count = struct.unpack_from('<HH', data, 54)
        alignments = []
        for i in range(count):
            entry = offset + i * entry_size
            kind = struct.unpack_from('<I', data, entry)[0]
            if kind == 1:
                align = struct.unpack_from('<Q', data, entry + 48)[0]
                assert align >= 16384, (name, align)
                alignments.append(align)
        assert alignments
        native.append({'path': name, 'sha256': hashlib.sha256(data).hexdigest(), 'loadAlignments': alignments})
    assert abis == {'arm64-v8a', 'x86_64'}, abis
    native_paths = {entry['path'] for entry in native}
    for abi in abis:
        for library in ('libsherpa-onnx-jni.so', 'libvosk.so'):
            path = f'lib/{abi}/{library}'
            assert path in native_paths, f'Missing {path}'
    assert not any(name.endswith(('.onnx', '.gguf', '.wav', '.pcm')) for name in z.namelist())
digest = hashlib.sha256(apk.read_bytes()).hexdigest()
artifact = report / os.environ.get('APK_ARTIFACT_NAME', f'voice-author-{sha[:12]}.apk')
artifact.write_bytes(apk.read_bytes())
(report / 'SHA256SUMS').write_text(f'{digest}  {artifact.name}\n')
(report / 'apk-info.json').write_text(json.dumps({'sourceSha': sha, 'package': 'io.github.ayuemin.voiceauthor', 'bytes': apk.stat().st_size, 'sha256': digest, 'abis': sorted(abis), 'native': native}, indent=2) + '\n')
print(json.dumps({'sourceSha': sha, 'bytes': apk.stat().st_size, 'sha256': digest, 'abis': sorted(abis)}, indent=2))
