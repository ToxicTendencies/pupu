# Фактический статус

Дата: 2026-09-16

## Этап 0 — фундамент

**Статус: готов по критерию master-spec этапа 0.**

Ядро комнаты, права, идентичность и сетевые сценарии можно автоматически проверять без полноценного UI. Дальнейшая платформенная интеграция Windows/Android относится к переходу к пользовательскому этапу 1 и последующим медиэтапам.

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
- dependency-free WebSocket-клиент на Kotlin/JVM APIs с `ws`/`wss`, TLS hostname verification, masking, ping/pong и frame limits;
- Kotlin internet client: handshake, create/join/resume/leave, команды комнаты, snapshot request;
- долгоживущий `InternetRoomSession` с автоматическим transport reconnect и `room_resume`;
- защита от stale callbacks старого WebSocket после замены транспорта;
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
- автоматическая миграция LAN transport-host после внезапного ухода текущего host;
- детерминированные election rounds с переходом к следующему кандидату, если предыдущий не появился;
- новый LAN-host восстанавливает room snapshot и переводит потерянные transport memberships через `RECONNECTING`/`resume`;
- автоматические reconnect-expiry timers для унаследованных reconnecting LAN-участников;
- автоматические тесты Kotlin-ядра и Node backend;
- сквозной тест настоящего Kotlin WebSocket-клиента против Node backend, включая принудительный обрыв и автоматический resume;
- сквозной тест защищённого LAN client ↔ local host;
- трёхсторонний тест автоматической LAN host migration;
- автоматический failover primary backend → fallback endpoints;
- общий machine-readable conformance fixture для Kotlin и Node room engine.

### Осознанно остаётся платформенным/следующим этапам

- Android должен держать `WifiManager.MulticastLock` во время multicast discovery/advertising;
- полноценные Windows и Android application modules и пользовательский UI создаются на этапе 1;
- источники пока представлены архитектурной моделью; их запуск/ownership/медиа реализуются на соответствующих этапах;
- conformance fixtures будут расширяться вместе с новыми командами;
- CI на чистом runner будет добавлен после появления application targets.

## Следующий этап

**Этап 1 — комнаты.**

Ближайшая разработка:

- application shell для Windows и Android поверх общего `core`;
- создание/вход/выход комнаты;
- LAN список без ручного IP;
- ссылка/код интернет-комнаты;
- модель видимости и доступа;
- пароль и ручное подтверждение;
- пользовательское управление правами;
- kick/ban/unban;
- передача основного владения;
- UI состояний подключения, включая «Запускаем сервер комнаты…».

## Проверено автоматически

Текущая команда:

```bash
./scripts/verify-all.sh
```

Ожидаемый результат:

- `CORE_VERIFICATION_OK`;
- `CONFORMANCE_KOTLIN_OK`;
- `LAN_NETWORK_INTEGRATION_OK`;
- `LAN_HOST_MIGRATION_OK`;
- 8/8 Node tests;
- `NETWORK_INTEGRATION_OK`.
