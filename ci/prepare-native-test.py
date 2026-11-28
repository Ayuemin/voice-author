"""Generate synthetic speech and unpack the pinned public model in CI only."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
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
