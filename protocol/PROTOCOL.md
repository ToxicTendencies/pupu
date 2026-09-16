# Pupu Watch wire protocol v1

## Envelope

Каждое WebSocket text message — JSON envelope:

```json
{
  "protocol": { "major": 1, "minor": 0 },
  "messageId": "unique-per-sender",
  "sentAtMs": 0,
  "type": "hello",
  "payload": {}
}
```

Совместимость определяется по `major`. Различающийся `major` отклоняется. `minor` предназначен для обратно совместимых расширений.

## Installation authentication

Installation identity не является простой доверенной строкой.

При первом запуске клиент создаёт локальную пару ключей EC P-256. `installationId` вычисляется как:

`i_` + Base64URL(SHA-256(X.509 SubjectPublicKeyInfo))

Приватный ключ остаётся только на устройстве.

Handshake каждого нового WebSocket-соединения:

1. client → `hello`

```json
{
  "installationId": "i_...",
  "sessionId": "...",
  "publicKey": "Base64URL X.509 SPKI"
}
```

2. server проверяет, что `installationId` соответствует публичному ключу, и отвечает `hello_challenge` с криптографически случайным `nonce`;
3. client подписывает материал:

```text
pupu-watch-auth-v1\n<nonce>\n<installationId>\n<sessionId>
```

алгоритмом ECDSA/SHA-256;
4. client → `hello_proof` с Base64URL signature;
5. server проверяет подпись и только после этого отвечает `hello_ack`.

Это не делает гостевой бан неустранимым: удаление локальной identity/переустановка создаёт новую установку, что соответствует master-spec. Но знание чужого `installationId` само по себе не позволяет выдать себя за владельца комнаты.

## Transport messages

- `hello`
- `hello_challenge`
- `hello_proof`
- `hello_ack`
- `ping`
- `pong`
- `error`

Текущие feature flags:

- `room-core-v1`
- `reconnect-v1`
- `room-replication-v1`
- `installation-proof-v1`

## Room messages

### Создание

client → `room_create`

```json
{
  "roomId": "...",
  "participantId": "...",
  "nickname": "..."
}
```

server → `room_created`, затем `room_snapshot`.

### Вход

client → `room_join`

server → `room_joined`.

После мутации всем текущим участникам отправляются:

1. `room_events`;
2. `room_snapshot`.

Полный snapshot после каждой мутации — намеренная страховка этапа 0. Позже snapshots можно сделать периодическими, сохранив event replication.

### Переподключение

После сетевого обрыва участник остаётся `RECONNECTING`. Новое соединение проходит обычный криптографический handshake, после чего клиент отправляет:

client → `room_resume`

```json
{
  "roomId": "...",
  "participantId": "..."
}
```

Backend проверяет совпадение installation identity. Успешный ответ: `room_resumed`.

### Выход

client → `room_leave`.

### Административные команды

client → `room_command`

```json
{
  "roomId": "...",
  "expectedRevision": 12,
  "command": {
    "type": "ban",
    "targetParticipantId": "..."
  }
}
```

`actorInstallationId` клиент не передаёт как доверенное поле. Backend берёт actor из уже аутентифицированного WebSocket-соединения.

Поддерживаемые сейчас команды:

- `kick`;
- `ban`;
- `unban`;
- `transfer_ownership`;
- `set_default_permission`;
- `set_individual_permission`.

При конфликте `expectedRevision` backend отвечает `REVISION_CONFLICT`.

### Snapshot

client → `room_snapshot_request` доступен только участнику комнаты.

server → `room_snapshot`.

## Ограничения транспорта

- клиентские WebSocket frames обязаны быть masked;
- максимальный client text payload на backend: 256 KiB;
- несовместимая версия протокола отклоняется;
- malformed JSON отклоняется;
- heartbeat закрывает stale connection;
- TLS-проверка в Kotlin `wss`-клиенте не отключается.

## LAN discovery

Видимая LAN-комната периодически публикует небольшой multicast beacon `pupu-room-v1` с:

- версией протокола;
- `roomId`;
- названием;
- TCP port будущего локального room transport;
- признаками password/approval.

Beacon не является авторизацией и не даёт права на вход. Защищённый LAN room transport проектируется отдельно поверх уже общей room model.

## LAN secure transport v1

LAN-room не зависит от internet backend.

Discovery beacon `pupu-room-v1` содержит:

- protocol major/minor;
- room ID;
- отображаемое имя;
- TCP port;
- `hostInstallationId`;
- password/approval flags.

После TCP connect выполняется `pupu-lan-secure-v1` handshake:

1. client сообщает installation/session identity, public identity key, ephemeral P-256 public key и nonce;
2. host отвечает собственной identity, ephemeral key, nonce и ECDSA-подписью transcript;
3. client проверяет, что host identity совпадает с discovery beacon, проверяет подпись и подписывает тот же transcript;
4. host проверяет client proof;
5. стороны выводят directional keys через ECDH + HKDF-SHA256;
6. дальнейшие JSON messages передаются только в AES-256-GCM frames.

Каждое направление имеет независимые key/nonce-prefix и монотонный 64-bit sequence number. Кадр с неожиданным sequence number отклоняется.

Room host является authoritative: actor критической команды берётся из аутентифицированной peer identity, а не из произвольного поля клиента.
