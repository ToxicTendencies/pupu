# Журнал разработки

Этот файл описывает ход технической работы. Изменения продуктовых требований сюда не подменяются: они отдельно фиксируются в `CHANGES.md` как **«Изменение»**.

## 2026-09-16 — старт этапа 0

- создан Kotlin-модуль общего ядра для Windows/Android;
- создан отдельный Node.js backend, совместимый с Layero runtime;
- заложены комнаты, роли, права, reconnect, grace period и versioned protocol;
- реализованы базовые автоматические тесты.

## 2026-09-16 — идентичность и server-authoritative комнаты

- простая строковая installation identity заменена криптографической P-256 identity;
- installation ID связан с публичным ключом;
- приватный ключ остаётся только на устройстве;
- backend проверяет challenge/proof и не доверяет клиентскому заявлению о роли;
- добавлено постоянное файловое хранение identity и snapshot комнаты;
- исправлены сценарии временного владельца и нескольких участников в `RECONNECTING`.

## 2026-09-16 — интернет-транспорт и LAN discovery

- реализован Kotlin WebSocket-клиент без внешней runtime-зависимости;
- добавлены ws/wss, TLS hostname verification, masking, ping/pong и лимиты кадров;
- реализован сквозной Kotlin ↔ Node интеграционный тест;
- добавлено UDP multicast обнаружение LAN-комнат;
- Android-specific MulticastLock оставлен платформенному модулю.

## 2026-09-16 — текущая итерация

Цель: завершить сетевой фундамент LAN-комнаты без центрального сервера.

В работе:

- защищённый локальный TCP transport;
- взаимная проверка installation identity;
- ephemeral ECDH + шифрование сообщений;
- локальный authoritative room host;
- интеграционные тесты LAN;
- подготовка основы для последующей миграции LAN-host при уходе устройства-хоста.

## 2026-09-16 — защищённый LAN transport

- discovery beacon привязан к `hostInstallationId`;
- реализовано взаимное доказательство installation identity;
- для каждого LAN-соединения создаются ephemeral P-256 ECDH-ключи;
- после handshake сообщения шифруются AES-256-GCM;
- направления client→host и host→client используют разные ключи и nonce-prefix;
- введены монотонные sequence numbers для защиты от повторов/перестановки кадров;
- реализован локальный authoritative room host без центрального сервера;
- локальный host сам проверяет права команд по аутентифицированной identity;
- реализованы join/resume/leave/room-command/snapshot и reconnect timeout;
- добавлен сквозной LAN-тест с реальным TCP-соединением и проверкой несовпадения host identity.

## 2026-09-16 — failover и conformance

- `BackendEndpoints` подключён к реальному автоматическому failover: сначала primary, затем fallbacks;
- каждая новая попытка соединения получает новый session ID;
- добавлен общий machine-readable fixture `conformance/room-core-v1.json`;
- один и тот же сценарий теперь прогоняется через Kotlin RoomEngine и Node RoomEngine;
- conformance-тест обнаружил пограничный дефект передачи постоянного владения участнику в `RECONNECTING`;
- дефект исправлен в обоих движках: если новый основной владелец не подключён, временный владелец назначается сразу из подключённых участников.
