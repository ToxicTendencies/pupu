# Фактический статус

Дата: 2026-09-16

## Этап 0 — фундамент

### Готово

- базовая структура проекта;
- installation identity с локальной парой ключей P-256;
- `installationId`, криптографически связанный с публичным ключом;
- отдельная session identity на каждое подключение;
- challenge/proof-аутентификация установки при WebSocket-подключении;
- приватный ключ установки никогда не отправляется backend;
- модель комнаты и жизненный цикл;
- основной и временный владелец;
- детерминированный выбор временного владельца;
- восстановление основного владельца после reconnect;
- корректная работа, когда несколько участников одновременно находятся в `RECONNECTING`;
- постоянная передача владения;
- kick как выход без бана;
- room-local ban/unban по installation identity;
- общие и индивидуальные права;
- reconnect как состояние, не мгновенный выход;
- 10-минутный empty grace period;
- модель универсального источника и его состояний;
- versioned JSON envelope;
- конфигурируемые backend endpoints;
- connection state machine с отдельным `STARTING_BACKEND` для Layero;
- in-memory и постоянные файловые хранилища identity/room snapshot;
- файловое хранилище подходит для app-private каталога Android, AppData Windows и отдельной portable-папки;
- dependency-free JSON codec;
- dependency-free WebSocket-клиент на Kotlin/JVM APIs с `ws`/`wss`, TLS-проверкой, masking, ping/pong и frame limits;
- Kotlin internet client: handshake, create/join/resume/leave, команды комнаты, snapshot request;
- Layero-совместимый Node backend `/health` + `/ws`;
- server-authoritative room engine;
- сервер не доверяет заявленному клиентом actor/owner для критических действий;
- room command/event replication через backend;
- authoritative snapshot после каждой мутации как страховка этапа 0;
- heartbeat и лимит сообщения;
- UDP multicast discovery для видимых LAN-комнат;
- version check в LAN beacon;
- discovery beacon содержит identity текущего LAN transport host;
- защищённый LAN TCP transport без центрального сервера;
- mutual installation-identity proof в LAN;
- ephemeral ECDH + AES-256-GCM для LAN сообщений;
- локальный authoritative room host с проверкой прав;
- LAN join/resume/leave/commands/snapshot и reconnect timeout;
- базовый детерминированный выбор кандидата на LAN host migration;
- автоматические тесты Kotlin-ядра и Node backend;
- сквозной тест настоящего Kotlin WebSocket-клиента против Node backend;
- сквозной тест защищённого LAN client ↔ local host;
- автоматический failover primary backend → fallback endpoints;
- общий machine-readable conformance fixture для Kotlin и Node room engine.

### Частично

- LAN host migration: выбор кандидата определён, но автоматический перенос transport-host после внезапного ухода текущего host ещё не завершён;
- Android LAN: общий discovery-код есть, но Android-клиент должен держать `WifiManager.MulticastLock` во время поиска/объявления;
- источники: модель есть, бизнес-логика запуска/ownership добавляется на соответствующих этапах;
- conformance Kotlin ↔ Node: общий fixture уже введён; покрытие будет расширяться по мере добавления новых команд;
- Gradle-конфигурация существует, но полноценные Android/Windows application targets ещё не созданы.

### Ещё не завершено в фундаменте

- автоматическая миграция LAN transport-host после внезапного ухода устройства-хоста;
- автоматический reconnect internet-session после уже установленного соединения с resume комнаты;
- полноценные Android/Windows application modules;
- расширение conformance fixtures новыми командами по мере разработки;
- CI должен быть проверен на чистом runner после добавления application targets.

## Проверено автоматически

Текущая команда:

```bash
./scripts/verify-all.sh
```

Ожидаемый результат:

- `CORE_VERIFICATION_OK`;
- `CONFORMANCE_KOTLIN_OK`;
- `LAN_NETWORK_INTEGRATION_OK`;
- 8/8 Node tests;
- `NETWORK_INTEGRATION_OK`.
