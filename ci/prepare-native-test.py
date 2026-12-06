"""Generate synthetic speech and unpack the pinned public model in CI only."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
import tarfile
import urllib.request
import zipfile

assets = Path('app/src/androidTest/assets')
assets.mkdir(parents=True, exist_ok=True)
archive = Path(os.environ['RUNNER_TEMP']) / 'vosk-ru.zip'
url = 'https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip'
with urllib.request.urlopen(url, timeout=90) as response, archive.open('wb') as output:
    shutil.copyfileobj(response, output)
shutil.copyfile(archive, assets / 'catalogue.zip')
assert archive.stat().st_size == 46236750
assert hashlib.sha256(archive.read_bytes()).hexdigest() == '961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4'
with zipfile.ZipFile(archive) as z:
    for entry in z.infolist():
        parts = Path(entry.filename).parts
        assert parts[0] == 'vosk-model-small-ru-0.22' and '..' not in parts
        if entry.is_dir():
            continue
        target = assets / 'test-model' / Path(*parts[1:])
        target.parent.mkdir(parents=True, exist_ok=True)
        with z.open(entry) as source, target.open('wb') as output:
            shutil.copyfileobj(source, output)
wav = str(Path(os.environ['RUNNER_TEMP']) / 'synthetic.wav')
subprocess.run(['espeak-ng', '-v', 'ru', '-s', '125', '-w', wav, 'Привет мир. Сегодня я проверяю запись русского текста. Программа работает на телефоне.'], check=True)
subprocess.run(['ffmpeg', '-y', '-i', wav, '-ac', '1', '-ar', '16000', '-f', 's16le', str(assets / 'sample.pcm')], check=True)

# GigaAM fixtures are present only in the instrumentation APK, not the app APK.
model = 'sherpa-onnx-nemo-transducer-punct-giga-am-v3-russian-2025-12-16'
giga_archive = Path(os.environ['RUNNER_TEMP']) / f'{model}.tar.bz2'
subprocess.run(['curl', '--fail', '--location', '--retry', '3', '--max-time', '180',
                f'https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/{model}.tar.bz2',
                '-o', str(giga_archive)], check=True)
assert giga_archive.stat().st_size == 170197019
with giga_archive.open('rb') as stream:
    assert hashlib.file_digest(stream, 'sha256').hexdigest() == 'f9620a0099019c6afcee26525ef9ed3297fa50dd5691c1902af0c948fc1a470b'
model_dir = assets / 'gigaam-model'
model_dir.mkdir(exist_ok=True)
giga_wav = Path(os.environ['RUNNER_TEMP']) / 'gigaam-example.wav'
files = {name: model_dir / name for name in ('encoder.int8.onnx', 'decoder.onnx', 'joiner.onnx', 'tokens.txt')}
files['test_wavs/example.wav'] = giga_wav
with tarfile.open(giga_archive, 'r|bz2') as archive:
    for member in archive:
        prefix, _, inner = member.name.partition('/')
        if prefix == model and inner in files:
            assert member.isfile()
            with archive.extractfile(member) as source, files.pop(inner).open('wb') as output:
                shutil.copyfileobj(source, output)
assert not files, files
subprocess.run(['ffmpeg', '-y', '-i', str(giga_wav), '-ac', '1', '-ar', '16000', '-f', 's16le',
                str(assets / 'gigaam-example.pcm')], check=True)
