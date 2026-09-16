# Pupu Watch wire protocol v1.2

## Envelope

Каждое WebSocket text message — JSON envelope:

```json
{
  "protocol": { "major": 1, "minor": 2 },
  "messageId": "unique-per-sender",
  "sentAtMs": 0,
  "type": "hello",
  "payload": {}
}
```

Совместимость определяется по `major`. Различающийся `major` отклоняется. `minor` предназначен для обратно совместимых расширений.

- `1.0` — foundation room/reconnect protocol;
- `1.1` — privacy, password/invite admission и ручное подтверждение;
- `1.2` — начальная матрица прав при создании комнаты и client room template support.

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
- `room-template-permissions-v1`.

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
