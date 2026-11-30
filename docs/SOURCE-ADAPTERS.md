# Подключение источников — техническое исследование

Дата: 2026-10-15.

Статус: исследование для этапов 3+ (первый сервис, дополнительные сервисы, локальные видео). Пока ничего из этого не реализовано в коде. Источник — обновление пользователя; сверено с master-spec §47 «Видеосервисы».

**Правило:** если источник отдаёт CORS → работает везде. Если нет → только нативный плеер (ExoPlayer на Android, media_kit/mpv на Windows). Если и нативный не может → ручной режим.

---

## YouTube

**Метод:** IFrame Player API

```js
new YT.Player(el, { videoId: 'abc123', playerVars: { autoplay: 0 } })
```

- **Управление:** `player.playVideo()`, `pauseVideo()`, `seekTo(sec)`, `getCurrentTime()`
- **События:** `onStateChange` → `PLAYING / PAUSED / BUFFERING / ENDED`
- **Парсинг ссылки:** `/watch?v=ID`, `youtu.be/ID`, `/shorts/ID`
- **Ограничения:** embed может не работать для возрастных/региональных/авторских роликов. На Android — через WebView. На Windows — во встроенном браузере JCEF.
- **Реализовано (Stage 6.1, 2026-10-29; уточнено 2026-11-28) — собственный плеер вместо embed:** YouTube теперь играет в нативном плеере приложения; embed-страница осталась только последним fallback'ом. Извлечение потоков выполняется **клиентом** через (GPLv3) NewPipe Extractor `com.github.TeamNewPipe:NewPipeExtractor:v0.26.5` (JitPack) — модуль `client-common`, `YouTubeStreamResolver.resolve(watchUrl)` → `ResolvedYouTubeStream` (progressive/adaptive-форматы, `hlsUrl`, VTT-субтитры), `fetchVtt(url)`. Клиентский резолв обязателен: googlevideo-URL привязаны к IP зрителя, серверный резолв невозможен — protocol/backend не меняются (сервер по-прежнему шлёт watch-URL). Прогресс: `:client-common:youtubeExtractionProbe` → `YOUTUBE_EXTRACTION_OK` (реальное видео: HLS-URL + VTT-субтитры получены). Android: ExoPlayer (media3 1.9.4 + модуль `media3-exoplayer-hls`) играет **лучший progressive MP4, а также HLS-URL** (без модуля HLS `.m3u8` не играли — `DefaultMediaSourceFactory` падает на отсутствии `HlsMediaSource`); субтитры источника — `Subtitles.parse(VTT)` в overlay (переключатель «YT-суб»), без IFrame. Desktop: JavaFX Media играет **только progressive MP4** (~720p; JavaFX на Windows не умеет DASH, HLS ненадёжен); если progressive нет, но извлечение дало `hlsUrl`, — HLS-манифест играет сам YouTube через `JcefVideoEngine.loadHls` (`hls.js` + локальный прокси `HlsProxy`, allowlist `googlevideo.com`); если и HLS нет или извлечение не удалось — только тогда включается прежний embed-плеер JCEF, о чём честно пишется в подписи источника. RuTube/VK остаются на embed (адаптеры выше). **2026-11-29 (жалобы b22.10.5, уточнение):** (а) любая watch-ссылка канонизируется до голого id перед извлечением (`YouTubeStreamResolver.videoIdOf()` — `?v=`/`youtu.be`/`shorts`/`embed`/`live`/`v`; `&list=RD…`/`&start_radio=1`/`&pp=` иначе отдавали mixlist-страницу без потоков → embed-фолбэк с ошибкой запрета встраивания); (б) master-плейлист парсит `#EXT-X-MEDIA` — YouTube демуксирован (варианты видео-only, аудио в GROUP-ID 233/234), аудио-плейлист варианта идёт вторым входом ffmpeg (`-map 0:v:0 -map 1:a:0`, входные опции повторяются на каждый вход), muxed-плейлисты остаются одновходовыми — иначе WebM выходил без opus и Chromium убивал MediaSource («Не удалось буферизовать видео: appendBuffer»).
- **Ограничения YouTube (Stage 6.1, уточнены 2026-11-28):** Windows — максимум progressive-стрим YouTube (~720p, MP4/H.264) в JavaFX; adaptive/DASH-видео выше 720p играют embed'ом, **HLS-only видео (без progressive) теперь играют через `hls.js` + локальный прокси** — embed остаётся только когда извлечение не вернуло ни progressive, ни HLS; Android — progressive/HLS через ExoPlayer (модуль `media3-exoplayer-hls` обязателен), DASH-путь не используется (audio-only/video-only потоки извлекаются, но не играются); приватные/возрастные/требующие входа ролики извлечь нельзя — ошибка выводится честно, при возможности — embed-fallback; субтитры источника в нативном режиме доступны для YouTube (VTT).

---

## RuTube

**Метод:** IFrame + postMessage

```html
<iframe src="https://rutube.ru/play/embed/VIDEO_ID"></iframe>
```

```js
// управление
iframe.contentWindow.postMessage(JSON.stringify({type:'player:play'}), '*');
iframe.contentWindow.postMessage(JSON.stringify({type:'player:pause'}), '*');
iframe.contentWindow.postMessage(JSON.stringify({type:'player:setCurrentTime', data:{time: 120}}), '*');

// получение времени
window.addEventListener('message', e => {
  const m = JSON.parse(e.data);
  if (m.type === 'player:currentTime') time = m.data.time;
  if (m.type === 'player:play') /* ... */
});
```

- **Парсинг:** `rutube.ru/video/ID/`, `rutube.ru/play/embed/ID`
- **Ограничения:** API может не отдавать события для всех роликов. Fallback — ручной режим (показываем таймкод ведущего + кнопка «Синхронизироваться»).
- **Реализовано (Stage 6, 2026-10-16):** адаптер внутри единой страницы-плеера `PupuPlayerPage` — официальный протокол [RutubePlayerJSAPI](https://github.com/rutube/RutubePlayerJSAPI): команды `player:play/pause/setCurrentTime{time}` в iframe, события `player:ready/changeState/currentTime/durationChange/error/playComplete`, старт позиции через параметр `?bmstart=`; rate их API не поддерживает.

---

## VK Видео

**Метод:** IFrame + VK Video Player JS (embed-путь, запасной) и прямой HLS из `video_ext.php` — **основной с 2026-10-20, см. ниже**

```html
<iframe id="vk" src="https://vk.com/video_ext.php?oid=-12345&id=4567890&hd=2"></iframe>
<script src="https://vk.com/js/api/videoplayer.js"></script>
```

```js
// по исходнику vk.com/js/api/videoplayer.js аргумент — сам iframe-элемент,
// а не id: VK.VideoPlayer(iframeElement); iframe обязан нести &js_api=1
const p = VK.VideoPlayer(document.getElementById('vk'));
p.on('timeupdate', d => { time = d.time; duration = d.duration; });
p.on('started', () => send({t:'play', time: p.getCurrentTime()}));
p.on('paused',  () => send({t:'pause', time: p.getCurrentTime()}));
p.on('seeked',  () => send({t:'seek', time: p.getCurrentTime()}));

// управление
p.play(); p.pause(); p.seek(120);
```

- **Парсинг:** `vk.com/video-21886133_4562390` → `oid=-21886133`, `id=4562390`. Домен `vkvideo.ru` парсится аналогично.
- **Ограничения:** API может меняться. Для приватных/возрастных роликов нужен авторизованный аккаунт. Fallback — ручной режим.
- **Реализовано (Stage 6, 2026-10-16):** адаптер в `PupuPlayerPage`: iframe `video_ext.php?...&js_api=1` + `VK.VideoPlayer(iframeElement)`, события `inited/started/resumed/paused/timeupdate/seeked/ended/error`; если `videoplayer.js` не загрузился — control-less режим (локальная экстраполяция позиции, без управления), главное — видео не уходит из приложения (в Android WebView перекрыто блокировкой не-http схем).
- **Прямой путь вместо embed (2026-10-20, проверен на реальном ролике):** официальный API (`api.vkvideo.ru/method/*`, анонимный `login.vk.com/?act=get_anonym_token`) **без логина неработоспособен** — все методы отвечают `error_code 15/5 "token required"`. Рабочий путь без токена — та же анонимная страница `video_ext.php`, но забираем из неё готовый манифест, а не гоним iframe:

```http
GET https://vk.com/video_ext.php?oid=-86858691&id=456239157
Referer: https://vk.com/
User-Agent: <desktop Chrome>
```

```text
… "hls":"https:\/\/vkvd463.okcdn.ru\/video.m3u8?cmd=videoPlayerCdn&expires=…&srcIp=…&sig=…"
   "hls_fmp4":"…same, type=4…"     ← запасной, fMP4
```

  - `hls` (TS) предпочтительнее — его проще всего проигрывает нативный `<video>` Android;
  - CDN `vkvd*.okcdn.ru` отвечает **без** cookie и **без** `Referer`, но `Access-Control-Allow-Origin` не отдаёт → нужен same-origin прокси (`HlsProxy`), как у RuTube;
  - master → относительный вариант `/expires/…/video/` → медиа-плейлист VOD из `.ts` (13 сегментов, `#EXT-X-ENDLIST`), сегмент ~2,3 МБ `video/MP2T`, `Range` поддержан;
  - **URL привязан к IP запроса (`srcIp=…`) и истекает (`expires`, ~2 суток)** — резолвить надо на том же устройстве, которое играет;
  - `Access-Control-Allow-Origin` у VK-CDN отсутствует, поэтому и здесь работает связка `StreamResolver.resolve` + `HlsProxy` (desktop) или нативный `<video>` (Android);
  - реализация: `StreamResolver.resolveVk` + `jsonStringValue`; allowlist дополнена `okcdn.ru`; `refererFor` отдаёт `https://vk.com/` для VK-хостов и `https://rutube.ru/` для RuTube-хостов.

---

## Google Drive

**Метод:** Прямая ссылка → `<video src>`

```js
// из https://drive.google.com/file/d/FILE_ID/view
// confirm=t обязателен для файлов >100 МБ — минует HTML-интерстишл «can't scan for viruses»
const direct = `https://drive.usercontent.google.com/download?id=${FILE_ID}&export=download&confirm=t`;
video.src = direct;
```

- **Условия:** файл должен быть «доступен всем по ссылке», формат — `.mp4` / `.webm`.
- **Файлы > 100 МБ:** без `confirm=t` Google отдаёт HTML-страницу с кнопкой скачивания; с `confirm=t` на `drive.usercontent.google.com/download` отдаётся сам поток (`Accept-Ranges: bytes`).
- **CORS:** Google Drive **не отдаёт CORS-заголовки** для download-URL. На Windows/Android через нативный плеер (не `<video>`) это работает, через WebView/браузер — может не работать.
- **Практическое решение:** на Android/Windows использовать нативный плеер (ExoPlayer / media_kit) с прямой ссылкой. В WebView — не работает.
- **Fallback:** если не открылось → «Используйте локальный файл или прямую MP4-ссылку».
- **Реализовано (Stage 6 + fix 2026-10-16):** `PlaybackProviders.directUrl(url)` — `/file/d/{id}/view`, `/open?id=` и `drive.usercontent.google.com/download` приводятся к `https://drive.usercontent.google.com/download?id={id}&export=download&confirm=t` (интерстишл минуется), дальше нативный плеер обеих платформ (JavaFX Media / VideoView); провайдер остаётся DIRECT; экзотичные контейнеры (AVI/XviD и т.п.) нативные плееры всё равно не декодируют — для Drive удобнее MP4/H.264.

---

## Яндекс Диск

**Метод:** Прямая ссылка → нативный плеер

```js
// из https://disk.yandex.ru/d/ABC123
// или https://cloud.mail.ru/public/ABC123/FILE.mp4
// прямая ссылка вида:
// https://getfile.dokpub.com/yandex/get/...
// https://cs1-...yastatic.net/files/...
```

- **Условия:** публичная ссылка, файл `.mp4` / `.mkv`.
- **CORS:** обычно не отдаёт. Работает только через нативный плеер.
- **Практическое решение:** пользователь вставляет ссылку → приложение пытается открыть в нативном плеере. Не открылось → предложить локальный файл.

---

## Dropbox

**Метод:** Прямая ссылка с `?dl=1`

```js
// https://www.dropbox.com/s/FILE_ID/movie.mp4?dl=1
video.src = url + (url.includes('dl=1') ? '' : '?dl=1');
```

- **Условия:** публичная ссылка, файл до 100 МБ для бесплатного аккаунта.
- **CORS:** Dropbox отдаёт CORS для `?dl=1`. Работает и в `<video>`, и в нативном плеере.
- **Практическое решение:** самый предсказуемый файловый хостинг из списка.

---

## Прямые MP4 / WebM / HLS

**Метод:** Нативный плеер или `hls.js`

```html
<!-- MP4 / WebM -->
<video src="https://example.com/movie.mp4"></video>

<!-- HLS -->
<script src="hls.min.js"></script>
<script>
  if (Hls.isSupported()) {
    const hls = new Hls();
    hls.loadSource('https://example.com/stream.m3u8');
    hls.attachMedia(video);
  }
</script>
```

- **Условия:** CORS + Range-запросы на стороне сервера.
- **Практическое решение:** самый надёжный источник. Полная синхронизация гарантирована.

---

## Локальный файл

**Метод:** Системный файловый менеджер → нативный плеер

```dart
// Flutter
final file = await FilePicker.platform.pickFiles();
final uri = Uri.file(file.files.single.path);
player.open(Media(uri));
```

- **Файл не загружается в интернет.**
- Каждый участник выбирает свой файл.
- Приложение сверяет: размер + длительность + хеш первых 1 МБ.
- Если не совпадает → предупреждение о возможном рассинхроне.

---

## Сводка по приоритету реализации (для этапов 3+)

| Источник | Метод | CORS | Нативный плеер | Fallback |
|---|---|---|---|---|
| Прямой MP4/WebM/HLS | `<video>` / hls.js / media_kit | нужен | да | — |
| Dropbox `?dl=1` | `<video>` / нативный | да | да | — |
| YouTube | IFrame API | n/a (embed) | — | ручной режим |
| RuTube | IFrame + postMessage | n/a (embed) | — | ручной режим |
| VK Видео | IFrame + VK JS | n/a (embed) | — | ручной режим |
| Google Drive | прямая ссылка | нет | ExoPlayer/media_kit | локальный файл |
| Яндекс Диск | прямая ссылка | нет | ExoPlayer/media_kit | локальный файл |
| Локальный файл | FilePicker → плеер | — | да | сверка хеша |

---

## Статус реализации (2026-10-16, Stage 4 + Stage 5)

- **Прямые MP4/WebM** — прямая ссылка из этапа 3: JavaFX `Media` (desktop), `VideoView` (Android), без изменений.
- **YouTube** — встроенная реализация:
  - desktop: встроенный JCEF-браузер (embedded Chromium внутри окна приложения, как в Rave) — страница watch и `<video>` управляются напрямую (play/pause/seek/rate/state через CEF message router `window.cefQuery`). JavaFX WebView отклонён (нет MSE > ошибка IFrame API 153), внешний Edge-мост через CDP заменён на JCEF.
  - Android: встроенный WebView + YouTube IFrame Player API (JavascriptInterface bridge, полная синхронизация).
- **RuTube / VK (2026-10-16, Stage 5)** — синхронные embed-адаптеры вместо ручного режима:
  - парсинг: `PlaybackProviders.videoRef` (RuTube: `/video/`, `/embed/`, `/play/embed/`; VK: `video{oid}_{id}` в пути, включая vkvideo.ru, и `oid`+`id` из query `video_ext.php`; знак VK-oid сохраняется) и канонический `embedUrl` — RuTube `https://rutube.ru/play/embed/{id}`, VK `https://vk.com/video_ext.php?oid={oid}&id={id}` (проверки в `CoreVerification`);
  - desktop: embed-страница открывается во встроенном JCEF, управление — DOM-мост `<video>` (play/pause/seek/rate/state); если `<video>` не появился за 90 с — один fallback на исходную страницу видео, затем ручной режим;
  - Android: embed-страница в WebView, синхронизация play/pause/seek/rate через `document.querySelector('video')`, позиция/длительность poll-ом через bridge; если `<video>` не появился за 12 с — fallback на исходную страницу (ручной режим);
  - live-проба embed RuTube с машины разработки (2026-10-16): SPA `raichu-embed` грузится, но CDN отдаёт стаб «Видео временно недоступно… INTEXCP_PRMCDN_RB_WEB» и `<video>` не создаётся — отсюда обязательный fallback; VK embed (`video_ext.php`) live на этой машине не проверялся; полная проверка адаптеров — device-тестами на сетях без ограничений CDN.
- **Детект** выполняется автоматически по host URL (`PlaybackProviders.detect` в Kotlin core): protocol/backend не меняются.
- Список: `youtube.com`/`youtu.be` > YOUTUBE, `rutube.ru` > RUTUBE, `vk.com`/`vkvideo.ru` > VK, остальные http(s) > DIRECT.
