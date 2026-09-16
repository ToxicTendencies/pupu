# Контрольный снимок

Дата: 2026-09-16

Срез: `stage0-complete-reconnect-migration`

Последняя полная автоматическая проверка перед упаковкой:

- `CORE_VERIFICATION_OK`;
- `CONFORMANCE_KOTLIN_OK`;
- `LAN_NETWORK_INTEGRATION_OK`;
- `LAN_HOST_MIGRATION_OK`;
- Node backend: 8/8 tests passed;
- `NETWORK_INTEGRATION_OK`.

Ключевые готовые части этого снимка:

- криптографическая guest installation identity;
- server-authoritative интернет-комнаты;
- Layero-совместимый Node backend;
- WebSocket Kotlin client;
- автоматический internet reconnect с новой session identity и `room_resume`;
- fallback backend endpoints;
- LAN multicast discovery;
- защищённый LAN TCP transport без центрального сервера;
- локальный authoritative LAN room host;
- автоматическая LAN transport-host migration;
- room lifecycle/roles/permissions/reconnect/grace period;
- постоянное локальное хранение identity и room snapshot;
- общий Kotlin/Node conformance fixture;
- документация изменений, процесса и статуса;
- Git-история проекта.

По критерию готовности master-spec этап 0 завершён. Следующая разработка начинается с этапа 1 — пользовательские комнаты на Windows и Android.
