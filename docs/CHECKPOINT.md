# Контрольный снимок

Дата: 2026-09-16

Срез: `stage1-rooms-shell-checkpoint`

Статус: **этап 1 ещё не завершён**. Логика комнат и Windows development shell работают; Android shell присутствует в исходниках, но ещё не собран/не проверен на Android SDK и устройствах.

Проверенный JVM/backend контур:

- `CORE_VERIFICATION_OK`;
- `CONFORMANCE_KOTLIN_OK`;
- `LAN_NETWORK_INTEGRATION_OK`;
- `LAN_ADMISSION_INTEGRATION_OK`;
- `CLIENT_CONTROLLER_INTEGRATION_OK`;
- `CLIENT_PREFERENCES_OK`;
- `CLIENT_ADMISSION_INTEGRATION_OK`;
- `LAN_HOST_MIGRATION_OK`;
- Node backend: 9/9 tests;
- `NETWORK_INTEGRATION_OK`.

Ключевые части снимка:

- весь завершённый Stage-0 foundation;
- room privacy/admission/password/invite;
- room settings и права;
- локальный гостевой профиль;
- шаблон «Новые комнаты»;
- общий Windows/Android client controller;
- Windows Stage-1 development shell;
- Android Stage-1 source shell;
- protocol 1.2;
- тесты закрытых/скрытых комнат и admission;
- исправленный LAN session handoff и shutdown;
- исправленный cleanup integration backend;
- master-spec, CHANGES, WORKLOG, STATUS и Git-история.
