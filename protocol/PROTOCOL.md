# Pupu Watch wire protocol v1.8

## Envelope

Каждое WebSocket text message — JSON envelope:

```json
{
  "protocol": { "major": 1, "minor": 8 },
  "messageId": "unique-per-sender",
  "sentAtMs": 0,
  "type": "hello",
  "payload": {}
}
```

Совместимость определяется по `major`. Различающийся `major` отклоняется. `minor` предназначен для обратно совместимых расширений.

- `1.0` — foundation room/reconnect protocol;
- `1.1` — privacy, password/invite admission и ручное подтверждение;
- `1.2` — начальная матрица прав при создании комнаты и client room template support;
- `1.3` — client-carried encrypted room recovery capsule для восстановления после stateless/cold restart backend;
- `1.4` — room chat: text/image/system messages, server-side ring buffer истории и chat permissions;
- `1.5` — room playback: единый authoritative источник (прямая http(s)-ссылка на видео), очередь, предложения, claim/transfer/orphaned и feature flag `playback-v1`;
- `1.6` — локальный видеофайл как источник (master-spec §121): необязательный дескриптор `localFile` в `playback_start`/`playback_state` и feature flag `local-file-v1`;
- `1.7` — прямой канал между участниками: signaling-relay `p2p_*` по room WebSocket и feature flag `p2p-v1`. Сервер только связывает две стороны, медиатрафик через него не проходит;
- `1.8` — режим показа источника `render` (`MEDIA`/`PAGE`) и feature flag `web-source-v1`: страница как источник (master-spec §122) показывается кадрами владельца, а не воспроизводится как медиа. Туда же флаг `multi-view-v1` (master-spec §124): карта независимых playback-потоков в snapshot комнаты — без изменения minor (прецедент `screen-share-v1`).

## Installation authentication

Installation identity не является простой доверенной строкой.

При первом запуске клиент создаёт локальную пару ключей EC P-256. `installationId` вычисляется как:

`i_` + Base64URL(SHA-256(X.509 SubjectPublicKeyInfo))

Приватный ключ остаётся только на устройстве.

Handshake каждого нового WebSocket-соединения:

1. client → `hello` с `installationId`, `sessionId`, `publicKey`;
2. server сверяет `installationId` с публичным ключом и отвечает `hello_challenge` со случайным `nonce`;
3. client подписывает `pupu-watch-auth-v1\n<nonce>\n<installationId>\n<sessionId>` алгоритмом ECDSA/SHA-256;
4. client → `hello_proof` с подписью;
5. server проверяет подпись и отвечает `hello_ack`.

Знание чужого `installationId` не позволяет выдать себя за владельца комнаты. Полное удаление локальной identity/переустановка создаёт новую гостевую установку, как предусмотрено master-spec.

## Transport messages

- `hello`;
- `hello_challenge`;
- `hello_proof`;
- `hello_ack`;
- `ping`;
- `pong`;
- `error`.

Текущие feature flags backend:

- `room-core-v1`;
- `reconnect-v1`;
- `room-replication-v1`;
- `installation-proof-v1`;
- `room-privacy-v1`;
- `room-admission-v1`;
- `room-invite-v1`;
- `room-template-permissions-v1`;
- `client-carried-room-recovery-v1`;
- `chat-v1`;
- `playback-v1`;
- `screen-share-v1`;
- `local-file-v1`;
- `p2p-v1`;
- `web-source-v1`;
- `multi-view-v1`.

## Room settings

Состояние комнаты содержит:

- `name`;
- `visibility`: `VISIBLE` / `HIDDEN`;
- `accessMode`: `OPEN` / `CLOSED`;
- `passwordRequired`;
- `manualApproval`;
- default permissions и individual permission overrides.

Пароль комнаты никогда не хранится в `RoomState` и не рассылается участникам открытым текстом.

## Создание комнаты

client → `room_create`:

```json
{
  "roomId": "...",
  "participantId": "...",
  "nickname": "...",
  "settings": {
    "name": "Комната",
    "visibility": "VISIBLE",
    "accessMode": "OPEN",
    "passwordRequired": true,
    "manualApproval": false
  },
  "password": "only-on-create-if-enabled",
  "permissions": {
    "CHAT": true,
    "SERVICE_VIDEO": false
  }
}
```

Backend создаёт salted PBKDF2 verifier пароля; plaintext не входит в snapshot. После создания отвечает `room_created`, затем `room_snapshot`.

## Вход и admission pipeline

client → `room_join` передаёт `roomId`, `participantId`, `nickname`, а при необходимости `password` и `inviteToken`.

Проверки выполняются сервером/локальным authoritative LAN-host в следующем порядке:

1. ban;
2. существование комнаты;
3. пароль, если включён;
4. invite token для `CLOSED` комнаты;
5. ручное подтверждение, если включено.

Если подтверждение не требуется — `room_joined` + `room_snapshot`.

Если требуется подтверждение:

- входящий клиент получает `room_join_pending`;
- владелец/временный владелец получает pending request;
- до подтверждения пользователь **не является участником комнаты** и не получает права комнаты;
- администратор отправляет решение admission;
- после принятия клиент получает полноценное участие и snapshot; после отказа — rejection.

## Закрытые комнаты и приглашения

`CLOSED` не означает «достаточно знать код». Для входа нужен отдельный invite token.

Invite token:

- генерируется только полномочным участником;
- клиент может передавать его отдельно либо получать из ссылки-приглашения;
- backend/LAN-host хранит только verifier/hash, достаточный для проверки;
- обычная ссылка/код без invite token не обходят `CLOSED`.

## Переподключение

После сетевого обрыва участник остаётся `RECONNECTING`. Новое соединение получает новый `sessionId`, повторно проходит installation challenge/proof и отправляет `room_resume` для прежнего `participantId`.

Backend/LAN-host сверяет installation identity. Успешный ответ: `room_resumed` + актуальный snapshot.

Окно, в течение которого membership считается живым, — **10 минут** (`RECONNECT_TIMEOUT_MS` в `backend/src/room-registry.mjs`, совпадает с room grace period). Устройство, ушедшее в сон и проснувшееся, просто возобновляет своё место; только по истечении окна участник считается вышедшим.

Если `room_resume` отклонён кодом, который вход через `room_join` может исправить (`PARTICIPANT_NOT_FOUND`, `ROOM_NOT_FOUND`, `ROOM_EXPIRED`, `NOT_IN_ROOM`, `NOT_RECONNECTING`), клиент повторно входит в комнату через `room_join` c новым `participantId` и сохранённой `recoveryCapsule` (плюс пароль/invite, если они есть в памяти процесса). Так пустая комната внутри grace period восстанавливается без пересоздания.

`room_join` от того же installation, чей membership ещё в окне `RECONNECTING`, **забирает его себе** (эквивалент `room_resume` на прежний `participantId`), а не отвечает `INSTALLATION_ALREADY_JOINED`: иначе удлинённое окно запирало бы пользователя в собственной комнате после перезапуска приложения. Живой (`CONNECTED`) membership той же installation по-прежнему отклоняется — два активных сокета одного устройства не должны втихую перехватывать membership друг у друга.

Живучесть соединения проверяется с обеих сторон: backend шлёт WebSocket ping каждые 15 с, клиент — прикладной `ping` каждые 20 с; отсутствие любого входящего байта (сообщения или pong) дольше 45 с означает мёртвый сокет, и клиент сбрасывает транспорт, чтобы заработал обычный resume. Кнопка «Обновить подключение» делает то же самое вручную и дополнительно перечитывает `room_snapshot`, `chat_history` и `playback_request`, не выходя из комнаты.

## Client-carried recovery capsule

Для stateless backend protocol 1.3 поддерживает opaque `recoveryCapsule`. Она создаётся только backend и содержит зашифрованный AES-256-GCM снимок подтверждённого состояния комнаты и admission verifier-данные. Ключ остаётся только на backend. Клиент может хранить и возвращать capsule, но не может прочитать или изменить её без нарушения authentication tag.

Backend обновляет capsule при room snapshot/мутациях и периодически для активной membership. Клиент сохраняет последнюю capsule локально. `room_join` и `room_resume` могут передать её в поле `recoveryCapsule`; если новый процесс backend не имеет комнаты в памяти, он проверяет capsule, room id и срок действия и только затем восстанавливает authoritative state.

`room_left` возвращает финальную capsule, чтобы пустая комната могла быть восстановлена возвращающимся участником в пределах grace period даже после cold restart. Создание нового invite также обновляет capsule, поскольку меняется admission verifier state.

Capsule не является bearer-правом администратора: после восстановления права всё равно определяются installation identity и room state, а installation identity повторно проходит cryptographic handshake.

## Выход

client → `room_leave`.

Краткий разрыв транспорта не эквивалентен `room_leave`.

## Команды комнаты

client → `room_command` содержит `roomId`, `expectedRevision` и команду. Actor не передаётся как доверенное поле: authoritative сторона берёт его из уже аутентифицированного соединения.

Поддерживаются:

- `kick`;
- `ban`;
- `unban`;
- `transfer_ownership`;
- `set_default_permission`;
- `set_individual_permission`;
- `set_room_name`;
- `set_visibility`;
- `set_access_mode`;
- `set_manual_approval`.

Смена/отключение пароля идёт отдельной авторизованной операцией, потому что пароль не является частью открытого snapshot.

При конфликте `expectedRevision` authoritative сторона возвращает `REVISION_CONFLICT`.

После подтверждённой мутации текущая реализация рассылает `room_events` и полный `room_snapshot`. Snapshot после каждой мутации пока сознательно оставлен как страховка согласованности ранней версии.

## Snapshot

`room_snapshot_request` доступен только полноценному участнику комнаты. Ответ: `room_snapshot`.

## Чат

Чат живёт вне `RoomState`: authoritative сторона (backend или LAN-host) держит отдельный ring buffer на комнату (до 200 сообщений), поэтому snapshot/recovery capsule не растут от сообщений. Буфер теряется при cold restart backend и при смене LAN transport-host — это осознанное ограничение этапа.

client → `chat_send`:

```json
{
  "roomId": "...",
  "kind": "text",
  "text": "Привет"
}
```

Для `kind: "image"` поле `text` заменяется на `imageUrl` (http(s) URL до 2048 символов либо `data:image/...` до 180000 символов) и опциональными `width`/`height` (1..10000). Иные схемы URL отклоняются кодом `CHAT_IMAGE_INVALID`.

Проверки на authoritative стороне:

1. соединение состоит в комнате;
2. право `CHAT` для текста или `SEND_IMAGES` для изображения (владелец комнаты всегда проходит; для остальных действует default/individual permission);
3. валидация payload (`CHAT_TEXT_INVALID`, `CHAT_IMAGE_TOO_LARGE`, …).

Успех рассылает участникам `chat_message`. Ошибка возвращается штатным `error` с кодом (`CHAT_REQUIRED`, `SEND_IMAGES_REQUIRED`, …).

Формат сообщения:

```json
{
  "id": "uuid",
  "roomId": "...",
  "kind": "text | image | system",
  "authorInstallationId": "i_... или null",
  "authorNickname": "Owner или null",
  "atMs": 0,
  "text": "только для text/system",
  "imageUrl": "только для image",
  "width": 800,
  "height": 600
}
```

Системные сообщения создаёт authoritative сторона без прав: создание комнаты, вход (join и admission approval), выход, kick/ban («исключён(а)»/«заблокирован(а)»).

История:

- `chat_history_request` → `chat_history` с текущим буфером (только для полного участника);
- `chat_history` также автоматически отправляется после `room_create`, `room_join`, admission approval и `room_resume`;
- история приходит **до** системного сообщения о входе, поэтому сообщение о входе добирается из broadcast `chat_message`;
- `chat_message` broadcast следует после append в буфер.

Лимиты текста: 1..2000 символов после trim. WebSocket frame cap backend: 256 KiB.

## Воспроизведение

Этап 3: в комнате **один** authoritative источник воспроизведения с прямой http(s)-ссылкой (MP4/WebM и прочее, что умеет плеер устройства). Состояние живёт вне `RoomState` (как чат) и рассылается отдельным `playback_state`; при cold restart backend и смене LAN transport-host теряется — осознанное ограничение этапа.

Права и роли:

- `playback_start` требует право `SERVICE_VIDEO` (владелец комнаты всегда проходит);
- команды `play`/`pause`/`seek`/`rate` — любой полный участник комнаты (watch-together: любой зритель ставит на паузу или перематывает, все синхронизируются);
- `playback_stop`, операции с очередью (кроме add), действия над предложениями — только владелец источника; `playback_stop` дополнительно доступен владельцу комнаты;
- `playback_queue_add` — владелец источника либо право `ADD_TO_QUEUE`;
- `playback_suggest` — право `SUGGEST_CONTENT`;
- `playback_claim` — любой полный участник, но только для источника в состоянии `ORPHANED` (first-wins);
- `playback_transfer` — только владелец источника, цель — полный участник комнаты.

client → authoritative сторона:

| type | payload |
| --- | --- |
| `playback_start` | `{ roomId, url, title? }` |
| `playback_stop` | `{ roomId }` |
| `playback_command` | `{ roomId, action: "play" \| "pause" \| "seek" \| "rate", positionMs?, rate? }` |
| `playback_claim` | `{ roomId }` |
| `playback_transfer` | `{ roomId, targetInstallationId }` |
| `playback_queue_add` | `{ roomId, url, title? }` |
| `playback_queue_remove` | `{ roomId, queueItemId }` |
| `playback_queue_move` | `{ roomId, queueItemId, toIndex }` |
| `playback_queue_next` | `{ roomId }` |
| `playback_suggest` | `{ roomId, url, title? }` |
| `playback_suggestion_action` | `{ roomId, suggestionId, action: "play_now" \| "play_next" \| "enqueue" \| "reject" }` |
| `playback_request` | `{ roomId }` |

authoritative → комната: `playback_state`:

```json
{
  "roomId": "...",
  "playback": {
    "source": {
      "id": "uuid",
      "url": "https://.../video.mp4",
      "title": "необязательно",
      "ownerInstallationId": "i_...",
      "ownerNickname": "Owner",
      "state": "ACTIVE | ORPHANED",
      "playing": true,
      "positionMs": 0,
      "anchorAtMs": 0,
      "rate": 1.0,
      "startedAtMs": 0
    } | null,
    "queue": [ { "id", "url", "title", "addedByInstallationId", "addedAtMs" } ],
    "suggestions": [ { "id", "url", "title", "authorInstallationId", "authorNickname", "atMs" } ],
    "serverTimeMs": 0
  }
}
```

Синхронизация позиции: клиенты вычисляют `positionMs + (serverNow - anchorAtMs) * rate`, где офсет часов берётся из `serverTimeMs` против локального времени получения сообщения. Расхождение с реальным плеером > 1500 мс корректируется seek-ом на клиенте.

Семантика `positionMs` в `playback_command`: для `seek` и `rate` поле задаёт целевую позицию, как и раньше. Для `play` и `pause` переданное поле (обычно владельцем источника) принимается как есть — авторитетная позиция в момент нажатия (валидация `≥ 0`); сервер не экстраполирует её собственным таймером, иначе задержка сети отматывала бы плеер у всех зрителей. Если поле отсутствует (клиенты старых версий), поведение прежнее: позиция берётся по серверной экстраполяции. Расширение обратно-совместимо, версию протокола не меняет.

Жизненный цикл источника:

- владелец источника покинул комнату, отключился, кикнут или забанен → `ORPHANED` (позиция фиксируется);
- возврат владельца (join/resume) → снова `ACTIVE`;
- `playback_claim` первому успешному претенденту передаёт ownership, состояние снова `ACTIVE`;
- `playback_stop` очищает источник; очередь и предложения живут независимо от наличия источника.

Очередь: до 100 элементов (`PLAYBACK_QUEUE_FULL`); `playback_queue_next` сдвигает первый элемент в источник (playing=true, позиция 0); пустая очередь → `PLAYBACK_QUEUE_EMPTY`.

Предложения: до 50 (`PLAYBACK_SUGGESTIONS_FULL`); `play_now` заменяет текущий источник, `play_next` вставляет в начало очереди, `enqueue` — в конец, `reject` просто удаляет.

Ограничения: URL 1..2048 символов, `http(s)` (`PLAYBACK_URL_INVALID`); title ≤ 200 (`PLAYBACK_TITLE_INVALID`); rate 0.25..4.0 (`PLAYBACK_RATE_INVALID`); positionMs целое ≥ 0 (`PLAYBACK_POSITION_INVALID`); неизвестный action → `PLAYBACK_ACTION_INVALID` / `SUGGESTION_ACTION_INVALID`; без источника → `SOURCE_REQUIRED`; не владелец источника для `playback_stop`/очереди/переноса/действий над предложениями → `SOURCE_OWNER_REQUIRED` (play/pause/seek/rate этому гейту не подчиняются); claim при `ACTIVE` → `SOURCE_BUSY`; права → `SERVICE_VIDEO_REQUIRED` / `ADD_TO_QUEUE_REQUIRED` / `SUGGEST_CONTENT_REQUIRED`.

`playback_state` отправляется после `room_create`, `room_join`, admission approval, `room_resume` (personal), при `playback_request` (только запросителю) и broadcast после каждого успешного playback-действия и orphan-перехода.

Совместимость: клиент со старым backend (< 1.5) не получит feature `playback-v1`; playback-сообщения на таком backend отвечают `UNSUPPORTED_MESSAGE`. Новый backend принимает клиентов 1.x, но старые клиенты игнорируют `playback_state`.

## Локальный файл

Feature flag `local-file-v1` (protocol `1.6`). Владелец публикует в комнату **ссылку на свой собственный файл**, а не на центральный сервер: байты идут от владельца к зрителям напрямую (`docs/ARCHITECTURE.md` §11, master-spec §14/§121).

`playback_start` дополнительно принимает необязательный дескриптор:

```json
{
  "roomId": "…",
  "url": "http://192.168.1.5:49152/pupu-file/7f3c…",
  "title": "Отпуск.mp4",
  "localFile": {
    "fileId": "7f3c…",
    "name": "Отпуск.mp4",
    "sizeBytes": 734003200,
    "mime": "video/mp4"
  }
}
```

Тот же объект `localFile` повторяется в `source` внутри `playback_state`, чтобы каждый зритель видел имя/размер/тип, даже если подключился позже.

Правила:

- `url` — обычный `http(s)` (`PLAYBACK_URL_INVALID`), в LAN это адрес `LocalMediaServer` владельца с путём `/pupu-file/<token>`; зритель читает файл Range-запросами (`206 Partial Content` + `Content-Range`), поэтому перемотка не качает файл целиком (§54/§55);
- `fileId` 1..200, `name` 1..200, `sizeBytes` целое ≥ 0, `mime` — `type/subtype`; нарушение → `PLAYBACK_LOCAL_FILE_INVALID`;
- **URL локального файла без дескриптора отклоняется** → `PLAYBACK_LOCAL_FILE_REQUIRED`: без `localFile` §57 не знает настоящего владельца и не закроет источник вовремя;
- **такой URL нельзя поставить в очередь и предложить** → `PLAYBACK_LOCAL_FILE_QUEUE`: `playback_queue_next` пересобирает источник из элемента очереди, а дескриптора в очереди/предложении нет — иначе файл пережил бы уход своего владельца;
- **владелец покинул комнату → источник закрывается** (state уходит в `null`), а не переходит в `ORPHANED`: байты живут на устройстве владельца и после его ухода недостижимы (§57). Соответственно `playback_claim`/`ownerReturned` для локального файла бессмысленны и игнорируются;
- кэш зрителя, лимиты и очистка после выхода из комнаты — §56; это локальное поведение клиента, в wire не попадает;
- совместимость: старый клиент (< 1.6) проигнорирует `localFile` и попытается открыть `url` как обычный поток — в LAN он заработает, потому что URL достижим; клиент без `local-file-v1`, получающий локальный файл в **интернет**-комнате, получит недостижимый URL и должен показать честную ошибку источника.

## Прямой канал P2P

Feature flag `p2p-v1` (protocol `1.7`). Существующий room WebSocket используется **только как signaling**: сервер адресует SDP/ICE нужной стороне, не хранит их и не видит ни байта медиа (`docs/ARCHITECTURE.md` §11, master-spec §14).

| Тип | Кто шлёт | Payload |
|---|---|---|
| `p2p_want` | зритель → сервер | `{ roomId, fileId }` |
| `p2p_want` | сервер → владелец источника | `{ roomId, fileId, fromInstallationId }` |
| `p2p_offer` | инициатор → сервер → адресат | `{ roomId, toInstallationId, sdp, ch }` → `{ roomId, sdp, ch, fromInstallationId }` |
| `p2p_answer` | ответный → сервер → адресат | как `p2p_offer` |
| `p2p_candidate` | обе стороны | `{ roomId, toInstallationId, candidate, ch }` → `{ roomId, candidate, ch, fromInstallationId }` |
| `p2p_closed` | обе стороны | `{ roomId, toInstallationId, reason? }` → `{ roomId, reason?, fromInstallationId }` |

Правила relay:

- отправитель обязан быть участником комнаты (`NOT_IN_ROOM`);
- `p2p_want` **не содержит адресата**: сервер сам находит владельца по актуальному состоянию. Файла/страницы нет в текущем источнике и активного показа нет → `SOURCE_REQUIRED`; так зритель не может попросить чужой/устаревший поток. Идентификатор потока — `source.localFile.fileId` для локального файла, `source.id` для страницы (`render: PAGE`) и `screenShare.id` для screen share (§123); все три принимаются, потому что все три потока отдаёт напрямую владелец, а не сервер;
- для остальных типов `toInstallationId` обязателен (`BAD_REQUEST`), должен быть участником комнаты (`PARTICIPANT_NOT_FOUND`) и не совпадать с отправителем (`BAD_REQUEST`); адресат офлайн → `PARTICIPANT_NOT_FOUND`;
- через relay проходит **whitelist полей** `fileId`, `sdp`, `candidate`, `reason`, `ch` — лишние поля отбрасываются, relay не может подделать произвольное сообщение;
- **`ch`** — именованный канал страницы-плеера (`media` | `screen`, см. «Screen share»): метку ставит отправляющая страница, принимающая страница применяет SDP/ICE к нужному peer; отсутствие `ch` читается как `media` (совместимость со старыми клиентами);
- SDP/ICE не буферизуются и не сохраняются: доставка одноразовая, при отсутствии адресата — ошибка отправителю.

Сообщения relay не меняют состояние комнаты и не участвуют в `room_snapshot`.

Совместимость: клиент со старым backend (< 1.7) получит `UNSUPPORTED_MESSAGE` на `p2p_*`; новый backend принимает клиентов 1.x, но старые клиенты `p2p-*` не шлют. Feature-флаг — единственный надёжный признак готовности обеих сторон.

### Мульти-peer (§123)

Страница-плеер держит **карту peer'ов на каждый канал** вместо одного соединения: ключ — `installationId` противоположной стороны (зритель ключует владельца, к которому подключился; владелец — каждого зрителя, приславшего offer). Relay не меняется: `fromInstallationId` штампуется на всех `p2p_*` и выбирает нужный peer карты.

- **broadcast**: `frame` (кадры `PageFrameWire`) и `pageSend` (`page_on`/`page_off`/`page_ack`/`page_meta`/`page_state`) уходят **каждому открытому peer'у** канала — один поток обслуживает несколько зрителей одновременно («много зрителей» §121–§123, веер звука §66);
- **point-to-point**: ответ на запрос окна файла — `put(off, b64, peer)` — адресуется **peer'у, который спросил**: страница шлёт хосту `need { off, len, ch, peer }`, хост возвращает байты с этим `peer`; без id адресуется единственный открытый peer (комната с одним зрителем — классический случай);
- **`peer` в сообщениях страница → хост** (`need`/`open`/`closed`/`page_on`/`page_off`/`page_ack`): штампует его **принимающая** страница по соединению, с которого пришло сообщение — для владельца это installationId зрителя; поле не проходит через relay (это локальная доставка страница↔хост);
- **идемпотентность на хосте**: контроллер считает зрителя один раз на `installationId` — повторный `page_on`, повторный `page_off` или `closed` после уже отправленного `page_off` двигают насос потока ровно один раз, уход одного зрителя не останавливает остальных;
- объявление, написанное **до первого зрителя** (например, `page_state` владельца сайта), живёт в списке канала и доставляется первому подключившемуся peer'у.

## Режим показа источника

Feature flag `web-source-v1` (protocol `1.8`). `playback_start` принимает необязательное поле `render`, а `playback_state.source` отдаёт его обратно:

```json
{ "roomId": "…", "url": "https://example.org/", "title": "Сайт", "render": "PAGE" }
```

- `render` ∈ `MEDIA` | `PAGE`, по умолчанию `MEDIA`; неизвестное значение → `PLAYBACK_RENDER_INVALID`;
- **`MEDIA`** — источник воспроизводится как медиа (прямая ссылка, YouTube, RuTube, VK — как раньше);
- **`PAGE`** — источник показывается **кадрами страницы владельца** (master-spec §122): зритель не загружает сайт сам и не пытается открыть `url` как видео; поток идёт по прямому каналу, для которого `p2p_want` использует `source.id` как идентификатор потока;
- поле присутствует в каждом `playback_state`, но его **отсутствие означает `MEDIA`** — клиенты до 1.8 продолжают играть всё как медиа;
- `render` не меняет прав: запуск по-прежнему требует `SERVICE_VIDEO`, очередь/предложения/останов — те же правила.

## Screen share

Feature flag `screen-share-v1` (protocol `1.8`). Состояние показа живёт **в snapshot комнаты** — начать/остановить может только участник с правом `SCREEN_SHARE`, одновременно действует не более одного шаринга.

Команды (`room_command`):

```json
{ "type": "share_screen", "screenShareId": "ss_…", "sourceType": "FULL_SCREEN|APPLICATION|REGION", "sourceId": null }
{ "type": "stop_share_screen" }
```

- `screenShareId` генерирует отправитель и используется как идентификатор потока в `p2p_want`;
- `sourceId` — необязательный идентификатор конкретного окна/области на стороне шарера;
- ошибки: `SCREEN_SHARE_REQUIRED` (нет права), `SCREEN_SHARE_ACTIVE` (уже кто-то показывает), `NOT_ACTIVE_SCREEN_SHARER` (стоп не от активного шарера), `BAD_REQUEST` (неизвестный `sourceType`);
- после подтверждённой мутации (как любая комната) рассылается `room_events` + `room_snapshot`.

Поле в snapshot комнаты:

```json
"screenShare": { "id": "ss_…", "sourceType": "FULL_SCREEN", "sourceId": null, "sharedByInstallationId": "i_…" }
```

- отсутствие поля или `null` — показа нет (старые снапшоты без поля читаются как `null`);
- шарер покинул комнату (leave/kick/ban) → поле очищается — зрители не ждут поток без владельца;
- **кадры идут по прямому каналу** (секция «Прямой канал P2P»): зритель шлёт `p2p_want` c `fileId = screenShareId` (сервер резолвит адресата по `screenShare.sharedByInstallationId`), открывает канал **`screen`** и шлёт `page_on`/`page_ack` на этом канале; формат кадров — тот же, что у веб-источника (`PageFrameWire`);
- канал `screen` независим от канала `media` (файл/страница): показ экрана не рвёт идущий просмотр и наоборот.

## Audio share

Feature flag — тот же `screen-share-v1` (protocol `1.8`): master-spec §66 называется «Аудио screen share» и повторяет контракт показа экрана.

Команды (`room_command`):

```json
{ "type": "share_audio", "audioShareId": "as_…" }
{ "type": "stop_share_audio" }
```

- право `SCREEN_SHARE` (звук — часть показа); **один** audio-share на комнату, **независимый** от screen-share — картинка и звук идут одновременно;
- ошибки: `SCREEN_SHARE_REQUIRED` (нет права), `AUDIO_SHARE_ACTIVE` (уже кто-то говорит), `NOT_ACTIVE_AUDIO_SHARER` (стоп не от активного говорящего);
- шарер покинул комнату (leave/ban) → поле очищается, зрители не ждут поток без владельца;
- поле в snapshot: `"audioShare": { "id": "as_…", "sharedByInstallationId": "i_…" }` (отсутствие/`null` — тишина; старые снапшоты без поля читаются как `null`).

Транспорт:

- **канал `audio`** — третий канал карты каналов страницы-плеера (мульти-peer + fan-out §123: один поток уходит всем зрителям сразу); зритель шлёт `p2p_want` c `fileId = audioShareId` (сервер резолвит адресата по `audioShare.sharedByInstallationId`), открывает канал и шлёт `page_on`/`page_off` на нём;
- **кадр** (`AudioFrameWire`): `byte0 = 0x03`, flags, seq u16 (wrap), payload = **один Opus-пакет** —48 kHz моно, кадр20 мс (960 сэмплов), ~24 кбит/с ≈ 60–100 Б; фрагментация не нужна. Хост маршрутизирует по типу байта: `0x01` → кадры §122/§123, `0x03` → звук;
- **темп вместо ack**: подтверждений нет — поздний звук бесполезен, а потерянный ack остановил бы поток (в отличие от кадров `PageFramePump`). Владелец шлёт не чаще чем раз в20 мс, пока `page_on` держит зрителя (гейт `AudioStreamGate`); зритель ведёт **jitter-буфер** (`AudioJitter`): старт после4 пакетов (80 мс), потолок25 (500 мс → прыжок к новейшему), каждый слот ровно20 мс: пакет есть → декод, нет → **PLC** (сокрытие пропуска у Opus) — таймлайн не рвётся;
- **смешивание источников**: микрофон/системный звук/звук приложения владелец включает **локально** (переключатели UI), активные источники **суммируются в один PCM-поток** и уходят одним Opus-потоком — управление раздельное, доставка одна (индивидуальная громкость — §79, по пользователю);
- **LAN**: как у экрана — без сигналинга `p2p_*` честное «только интернет-комната».

## Multi-view

Feature flag `multi-view-v1` (без bump minor — как `screen-share-v1`). Рядом с основным `playback_state`, который остаётся источником **общего** просмотра (очередь, предложения, синхронная позиция — §3.5), комната ведёт **карту независимых потоков**: каждый участник может держать несколько собственных источников (master-spec §124).

Команды (`room_command`):

```json
{ "type": "playback_stream_start", "url": "https://…/video.mp4", "title": "…", "render": "MEDIA|PAGE", "localFile": null, "positionMs": 0 }
{ "type": "playback_stream_stop", "sourceId": "…" }
```

- `sourceId` генерирует **сервер** (`randomUUID`) — команда идентификатора не несёт, клиент не может занять чужой id (как у `playback_start`);
- право `SERVICE_VIDEO` с обходом владельца комнаты (как `playback_start`); валидации url/title/render/localFile/position — те же, что у `playback_start` (`PLAYBACK_URL_INVALID`, `PLAYBACK_RENDER_INVALID`, `PLAYBACK_LOCAL_FILE_REQUIRED`, …); `positionMs` опционален (по умолчанию 0) и в v1 write-once — per-stream управление появится вместе с плиткой;
- лимит: **16** потоков на комнату → `PLAYBACK_STREAMS_FULL`;
- стоп: только **владелец потока или владелец комнаты** → `SOURCE_OWNER_REQUIRED`; неизвестный `sourceId` → `STREAM_REQUIRED`;
- участник уходит/забанен → **его** потоки удаляются из карты (как `screenShare`/`audioShare`); временный disconnect потоки не трогает.

Поле в snapshot комнаты:

```json
"playbackStreams": { "<sourceId>": { "source": { "url": "https://…", "title": "…", "render": "MEDIA", "localFile": null }, "playing": true, "positionMs": 0, "ownerInstallationId": "i_…" } }
```

- отсутствие поля (снапшот старого backend) читается как пустая карта; старые клиенты поле игнорируют и видят `playback_state`/`screenShare`/`audioShare` без изменений;
- `p2p_want` резолвит поток по `sourceId` (канал страницы `src:<sourceId>` открывается на него) или по `fileId` его `localFile` → адресат `ownerInstallationId` — **байты идут напрямую между клиентами**, сервер только связывает (ARCHITECTURE §11);
- канал `src:<sourceId>` — **динамический**: страница создаёт его запись при открытии (viewer `connect` / owner `offer`) и удаляет при `close`; неизвестное имя канала в сигналинге и на странице **отклоняется**, а не резолвится в `media`;
- фокус и режим (один источник/плитка) — **локальное состояние зрителя**, в snapshot не входят.

## Ограничения WebSocket transport

- клиентские WebSocket frames masked;
- максимальный client text payload backend: 256 KiB;
- malformed JSON отклоняется;
- несовместимый protocol major отклоняется до входа в комнату;
- heartbeat закрывает stale connection;
- TLS hostname verification в Kotlin `wss`-клиенте не отключается.

## LAN discovery

LAN discovery использует multicast beacon `pupu-room-v1` с:

- protocol major/minor;
- `roomId`;
- названием;
- TCP port room transport;
- `hostInstallationId`;
- visibility/access mode;
- признаками password/approval.

`VISIBLE` комнаты выводятся пользователю в разделе локальной сети. `HIDDEN` beacon может оставаться доступным внутреннему locator-механизму, чтобы вход по коду/ссылке работал без центрального сервера, но такая комната не попадает в обычный LAN-список. Поэтому `HIDDEN` — продуктовая скрытость из каталога, а не обещание сетевой невидимости от анализатора трафика в той же LAN.

Beacon не является авторизацией.

## LAN secure transport v1

После TCP connect выполняется `pupu-lan-secure-v1` handshake:

1. client сообщает installation/session identity, identity public key, ephemeral P-256 key и nonce;
2. host отвечает собственной identity, ephemeral key, nonce и ECDSA-подписью transcript;
3. client проверяет host identity против discovery beacon и подпись, затем подписывает transcript;
4. host проверяет client proof;
5. стороны выводят directional keys через ECDH + HKDF-SHA256;
6. дальнейшие JSON messages передаются в AES-256-GCM frames.

Каждое направление имеет независимые key/nonce-prefix и монотонный 64-bit sequence number. Неожиданный sequence number отклоняется.

LAN-host является authoritative: права проверяются по аутентифицированной installation identity.

Для автоматической host migration по уже защищённому каналу передаётся только служебный admission material, необходимый следующему authoritative host: password verifier и verifier/hash приглашений, а не plaintext password. Это позволяет LAN-комнате продолжить работу после смены transport-host без центрального сервера.

## LAN host migration

При потере transport-host клиенты используют последний authoritative snapshot и одну детерминированную election-функцию. Новый host восстанавливает комнату, переводит старые socket memberships в `RECONNECTING`, восстанавливает собственную membership и публикует новую advertisement. Остальные находят ожидаемую host identity и выполняют `resume`.

Передача уже установленного защищённого LAN-канала из admission-клиента в долгоживущую room session выполняется без второго скрытого connect/resume; это исключает окно потери комнаты сразу после успешного входа.
