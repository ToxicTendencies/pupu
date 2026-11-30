# Разрез 3 — прямой P2P-канал для локального файла (master-spec §121, §14)

Статус: **дизайн, код не написан.** Разрезы 1–2 (протокол 1.6, дескриптор `localFile`, LAN-путь, кнопки «Файл…»/«Файл») сделаны и закоммичены (`2b8160b`).

Жёсткое правило (уточнение пользователя 2026-11-30, `docs/CHANGES.md`): **backend только связывает участников**, байты файла идут от владельца к зрителю напрямую.

## Почему это ещё не работает в интернет-комнате

В LAN зритель ходит на `http://<lan-ip>:<port>/pupu-file/<token>` владельца — прямой HTTP, сервер не участвует. В интернете этот адрес недостижим (private IP за NAT). Сейчас обе платформы честно предупреждают об этом, но функция для внешних зрителей не работает. Это и есть содержание разреза 3.

## Решение: WebRTC DataChannel, сигналинг по существующей комнате

Выбор WebRTC — единственный практичный способ пробить NAT без ретрансляции через сервер (hole punching + STUN). TURN-ретрансляция **не развёртывается**: она прямо противоречит правилу «сервер не несёт медиатрафик».

### Сигналинг (меняется протокол, не модель комнаты)

Существующий room WebSocket уже связывает участников — используем его как signaling channel. Новые типы (кандидаты на `protocol 1.7`, флаг `p2p-v1`):

| Тип | Кто шлёт | Назначение |
|---|---|---|
| `p2p_want` | зритель → сервер | «хочу файл `fileId` от владельца `ownerInstallationId`» |
| `p2p_offer` | сервер → владелец | relay offer от конкретного зрителя |
| `p2p_answer` | владелец → сервер → зритель | relay answer |
| `p2p_candidate` | оба | relay ICE candidate (bundle) |
| `p2p_closed` | оба | канал закрыт / владелец ушёл |

Сервер в этих сообщениях — **только ретранслятор SDP/ICE**: не хранит, не буферизует, не видит байтов. Каждый relay проходит по существующим правилам комнаты (только полный участник, только свой `fileId`/роль).

Один DataChannel на пару «зритель ↔ владелец»; очередь кандидатов до `setRemoteDescription`, как требует спецификация.

### Данные в канале

Протокол поверх DataChannel (JSON-оболочка + бинарные чанки, channel в порядке ordered/reliable — медиа и так терпимо к задержке, важна целостность):

- зритель → владелец: `{"t":"want","off":0,"len":1048576,"tok":"<token>"}` — то есть обычный Range;
- владелец → зритель: сначала `{"t":"head","len":…,"ct":"video/mp4"}`, затем бинарные чанки (≤16 КБ) с префиксом `offset` (4 байта BE) до `len`.

Владелец читает свой файл через уже существующий `MediaSource.openStream(offset)` — та же кодовая база, что у LAN-сервера.

### Просмотр на стороне зрителя

`LocalMediaServer` переиспользуется: зритель поднимает его на `127.0.0.1` и шарит новый `RemoteMediaSource`, который реализует `MediaSource` поверх полученного кэша (`length` из `head`, `openStream(offset)` — из кэша, при промахе — `want` владельцу с досылкой). Дальше **ничего не меняется**: существующий DIRECT-путь (JavaFX Media на ПК, ExoPlayer на Android) играет `http://127.0.0.1:<port>/pupu-file/<token>` с Range/Seek как обычно.

Так не нужны ни MSE, ни байтовый мост через JS-bridge, ни новая логика плеера.

### Кэш зрителя (§56)

- каталог `<dataDirectory>/media-cache/<roomId>/`, лимит **512 МБ Windows / 256 МБ Android**, конфигурируемо;
- при превышении удаляются самые старые уже не нужные диапазоны (не текущий буфер плеера);
- очистка при выходе из комнаты и при `close()` — вместе с `revokeLocalFileShare()`;
- кэш **не даёт** продолжить просмотр без владельца: он — производная, а не копия; при обрыве с владельцем плеер честно останавливается (§57), догнать можно только вернувшегося владельца.

## Порядок работ

1. ~~**Спайк (снять риск первым делом)**~~ — **ВЫПОЛНЕН 2026-11-30, результат ниже**: `RTCPeerConnection` + `createDataChannel` работают и в JCEF, и в Android System WebView → **нативные библиотеки не нужны**, остаёмся на странице/WebView.
2. Протокол `1.7` / флаг `p2p-v1`: Kotlin `Protocol.kt` + `protocol.mjs` + features в `hello_ack` + `PROTOCOL.md` (по образцу `local-file-v1`).
3. Backend: relay `p2p_*` в `hub.mjs` (только forwarding между участниками комнаты) + тест в стиле `backend/test/playback.test.mjs`.
4. Core: `P2pChannel`-абстракция + `RemoteMediaSource` + кэш §56 (`core/playback/` рядом с `LocalMedia.kt`).
5. Desktop и Android: создание/приём peer, STUN (`stun.l.google.com:19302` — address discovery, медиатрафик через него не идёт), интеграция с `startLocalFilePlayback`.
6. Тесты §143: маленький/большой файл, перемотка вперёд/назад, пауза, плохой интернет, переподключение, нехватка кэша, уход владельца.
7. Убрать честное предупреждение «файл пока открывает только владелец» из обоих UI (оно останется только на сетях, где ICE не прошёл).

## Результат спайка (2026-11-30)

Один и тот же пробник — два `RTCPeerConnection` в одном контексте, loopback ICE без внешнего STUN, `createDataChannel` → 64 КБ в одну сторону и ответ в другую — прогнан в настоящих движках обеих платформ:

| Платформа | Движок | Результат |
|---|---|---|
| Android | System WebView **Chromium 145** (`145.0.7632.218`) | `hasRTCPeerConnection:true`, `channelOpen:true`, `bOpen:true`, `aBytes:11`, `result:"ok"` |
| Windows | JCEF **Chromium 146** (`146.0.7680.179`) | `hasRTCPeerConnection:true`, `channelOpen:true`, `bOpen:true`, `aBytes:11`, `result:"ok"` |

Вывод: **WebRTC DataChannel доступен на обеих платформах без дополнительных зависимостей** — запасной вариант с `webrtc-java`/`webrtc-sdk` отпадает, разрез 3 остаётся на странице/WebView.

Как прогнано (чтобы повторить):

- пробник — `build/webrtc-probe.mjs` (вне git, каталог `build/` игнорируется); аргумент — base URL DevTools, по умолчанию `http://127.0.0.1:9333`;
- **Android**: в debug-сборку добавлен `WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)` (оставлен в проекте — он и дальше нужен для диагностики на устройствах), затем `adb forward tcp:9333 localabstract:webview_devtools_remote_<pid>` и `node build/webrtc-probe.mjs`;
- **Windows**: временно выставлялся `settings.remote_debugging_port = 9334` в `JcefVideoEngine` (строка после прогона удалена), `node build/webrtc-probe.mjs http://127.0.0.1:9334`; если страницы ещё нет, пробник сам создаёт её через `Target.createTarget`;
- попутно пойманы две собственные ошибки пробника, а не движка: `await` внутри не-async колбэка `new Promise(executor)` и обработчик `ondatachannel`, повешенный на отправляющую сторону.

## Точки касания для п.5 (интеграция)

Сделано: п.1 (спайк), п.2 (протокол 1.7 + relay), п.3 (клиентские `p2p_*` + `P2pSignalHandler`), п.4 (`RemoteMediaSource` + `MediaCache`), **п.5 целиком — шаги 1–4** (страница `window.PupuP2P`, маршрутизация в `RoomClientController`, мосты `JcefVideoEngine`/`PlayerBridge`, петля зрителя), **п.6 — сквозной тест** (`ClientInternetLocalFileIntegration` против реального backend), **§143 — «плохой интернет» и «переподключение»** добавлены в `RemoteMediaVerification` (плюс уже закрытые «нехватка кэша», «уход владельца», «маленький/большой файл», «перемотка»). Остаётся **живой смоук на двух клиентах** и п.7 (снять предупреждение).

**Решение по маршрутизации (принято при шаге 1, реализовано на шаге 2)**: страница **не знает про транспорт**. Все page→host сообщения приходят одним типом `P:` (`cefQuery` на desktop, `AndroidBridge.onP2pJson` на Android), и **`RoomClientController.onP2pPageMessage` разбирает их сам** — движок остаётся тонкой трубой:

- `offer`/`answer`/`candidate` → уже готовые `controller.sendP2p*`;
- `deliver(off, b64)` → `RemoteMediaSource.deliver` у активного зрителя;
- `need(off, len)` → чтение окна из `MediaSource` владельца → `PupuP2P.put(off, b64)` обратно в страницу;
- `open`/`closed`/`failed` → жизненный цикл канала и статус.

Обратно (host→page) — одна функция у движка: `signal(type, payloadJson)` / `want(off,len)` / `put(off,b64)` через `evaluateJavascript`. Состояние, какое окно кому принадлежит, держит controller, а не страница.

**Состояние, которое нужно завести в `RoomClientController`**: `p2pPageSink` (колбэк в движок), `p2pViewer: RemoteMediaSource?` (зритель), `p2pOwnerSource: MediaSource?` (владелец, тот объект, что уже лежит в `LocalMediaServer`), плюс выставление `p2pViewer` при получении `playback_state` с `localFile` в **интернет**-комнате.

**Страница-плеер `core/playback/PupuPlayerPage.kt`** — **ГОТОВО** (шаг 1):

- новое `window.PupuP2P` рядом с `window.PupuPlayer` (портоблок ~1179): `accept(spec)` / `createOffer()` / `answer(sdp)` / `addCandidate(c)` / `close()`; колбэк наружу — тот же механизм `send('S', …)`, что уже толкает состояние плеера;
- **роль**: инициатор — зритель (создаёт `RTCPeerConnection`, `createDataChannel('pupu')`, оффер); владелец только отвечает (`setRemoteDescription` → answer). Кандидаты — через `onicecandidate` в обе стороны;
- **протокол в канале**: управляющие кадры JSON (`{t:'want',off,len,tok}` / `{t:'head',len,ct}`), данные — бинарным сообщением `4 байта BE offset + payload` (≤16 КБ). Ordered/reliable — медиа терпит задержку, важна целостность;
- зритель шлёт в Java (`cefQuery` / `@JavascriptInterface`) `deliver(offset, base64)` → `RemoteMediaSource.deliver`; владелец получает `want` и просит Java прочитать файл через `MediaSource.openStream(offset)`.

**Desktop `desktop/JcefVideoEngine.kt`**: обработчик нового типа сообщения от страницы (по образцу обработки `S:`/`E:`), вызовы `controller.sendP2p*`, подписка на `controller.p2pSignalHandler` → `PupuP2P.accept/answer/addCandidate`.

**Android `MainActivity.kt`**: то же в `PlayerBridge` (обратный `evaluateJavascript`), подписка на `p2pSignalHandler`.

**`RoomClientController`**: `sendP2pWant(fileId)` вызывается при выборе файла в **интернет**-комнате (сейчас там стоит предупреждение — снимается в п.7); приход `p2p_want` у владельца → поднять `RTCPeerConnection` и ответить.

**Сторона владельца (общая)**: держать `LocalMediaSource`-хендл (уже открыт через `share()`), на `want` читать окно и отдавать в канал; на уходе из комнаты/`stopPlayback()` — `close()` канала и `revokeLocalFileShare()` (уже сделано).

**Тесты §143 (п.6)**: маленький/большой файл, перемотка вперёд/назад, пауза, плохой интернет, переподключение, нехватка кэша, уход владельца — из них уже закрыты «нехватка кэша» (`MediaCache` + `RemoteMediaVerification`) и «уход владельца» (`LocalFileLanIntegration` §57); остальным нужен работающий канал.

**П.7**: снять предупреждение «файл пока открывает только владелец» из `PlaybackPanel.pickLocalFile` и `MainActivity.pickLocalFile` — оно остаётся только там, где ICE не прошёл (состояние «сеть не позволяет прямое соединение»).

**Статус п.7**: предупреждение **пока оставлено**. Всё вокруг него проверено автоматически (спайк WebRTC на обоих движках, петля офлайн, сквозной тест двух controller против backend), но **мосты `P:` и сам WebRTC между двумя живыми клиентами в рантайме не гонялись** — их накрывает только живой смоук. Порядок: поднять двух клиентов (два экземпляра с разными `PUPU_PORTABLE_HOME`, либо ПК + телефон), убедиться, что зритель играет файл, которого нет на его диске, — и только после этого снимать предупреждение.

## Шаг 4 — петля зрителя (последний кусок п.5)

**ВЫПОЛНЕН 2026-11-30** (приоритет пользователя: интернет важнее LAN — вся петля активна только при `activeTransport == INTERNET`, в LAN остаётся прямой HTTP от владельца). Ниже — исходный план для истории.

Чтобы канал заработал, нужно соединить три уже готовые части. Правило **только для интернет-комнаты** — в LAN всё по-прежнему идёт прямым HTTP от владельца (проверено `LocalFileLanIntegration`), туннель не нужен.

1. **Какой URL играть** — новая функция в `RoomClientController`, например `playableUrl(source)`:
   - `source.localFile == null` → `source.url` как есть;
   - **мы владелец** → `http://127.0.0.1:<port>/pupu-file/<sharedFileToken>` (свой же файл, но по loopback — не зависит от того, пускает ли ОС на собственный LAN-адрес);
   - **мы зритель** → `http://127.0.0.1:<port>/pupu-file/<viewerToken>` — токен второго шаринга на **том же** `LocalMediaServer` (он один на приложение), позади которого лежит `RemoteMediaSource`.
   Оба плеера (`PlaybackPanel.renderSource`, `MainActivity.renderPlayback`) вызывают её вместо прямого `source.url`, **только когда `activeTransport == INTERNET`**.
2. **Поднять зрительскую сторону** при `playback_state` с `localFile` в интернет-комнате: `MediaCache(<dataDirectory>/media-cache/<roomId>, 512/256 МБ)` → `RemoteMediaSource(sizeBytes, mime, cache, requestRange = { off, len -> страница.want(off, len) })` → `attachP2pViewer(...)` → `share()` на loopback → запомнить токен. Повторный `playback_state` — не пересоздавать, а переиспользовать (иначе каждое обновление позиции роняет канал).
3. **Запустить инициатора**: расширить `P2pPageSink` ещё двумя методами — `connect(toInstallationId, fileId)` и `close()` — и дернуть `connect(source.ownerInstallationId, fileId)` + `controller.sendP2pWant(fileId)` ровно один раз на источник (гард по `fileId`, иначе каждый state-push переустанавливает peer).
4. **Жизненный цикл**: `attachP2pViewer(null)` + `sink.close()` при смене источника, выходе из комнаты (уже частично сделано в `shutdownLocalMedia`), `stopPlayback()`; кэш чистится вместе с ними (§56).
5. **Проверка**: смоук в интернет-комнате двух клиентов — зритель играет файл, которого нет на его диске; `RemoteMediaVerification` и `P2pPageRoutingVerification` уже покрывают обе половины по отдельности, нужен сквозной.

## Открытые вопросы

- **WebView WebRTC** — проверить спайком до всего остального (см. п.1).
- STUN: публичный Google STUN не несёт медиатрафик, но это третье лицо; альтернатива — свой STUN на Layero (UDP 3478), если Free-тариф пускает UDP. Решение — на этапе п.5.
- Сети с симметричным NAT без TURN не работают: ожидаемое и честное поведение — состояние «сеть не позволяет прямое соединение», а не деградация через сервер.
- Сколько зрителей одновременно тянут один файл с владельца: для старта — все желающие (LAN так уже работает); при росте — думать про отдачу «ближайшему» и перераздачу (вне текущего разреза).
