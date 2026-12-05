# Бандлим ffmpeg внутрь пакета

Чтобы программа работала сразу после запуска — без `winget install ffmpeg` и прочего —
сторонний транскодер кладётся внутрь пакета (в `app/` рядом с `pupu-watch.jar`), а
`WebmTranscoder` ищет его рядом с программой ДО поиска в `PATH`.

Зачем он нужен: у собранного Chromium (CEF) нет проприетарных кодеков, поэтому RuTube/VK/YouTube
(H.264/AAC) транскодируются в WebM/VP8+Opus локальным ffmpeg; без него реле отвечает `501`.

## Файл

`ffmpeg.exe` (~133 МБ) — официальная LGPL-сборка BtbN (минимальный состав лицензий,
`libvpx` + `libopus` есть — проверяется при сборке):

    https://github.com/BtbN/FFmpeg-Builds/releases/latest/download/ffmpeg-master-latest-win64-lgpl.zip
    (распаковать `.../bin/ffmpeg.exe` в эту папку)

В git не коммитится (см. `.gitignore`): при сборке скрипт `scripts/package-windows.ps1`
берёт файл в таком порядке:

1. `-FfmpegPath <путь>` (параметр скрипта);
2. `$env:PUPU_FFMPEG`;
3. `packaging\windows\ffmpeg\ffmpeg.exe` (эта папка);
4. `ffmpeg.exe` из `PATH`.

Если ни один не найден — сборка падает с подсказкой, а не молча отдаёт пакет без транскодера.

`LICENSE.txt` рядом — лицензия самой сборки, она едет в папку с бинарём.
