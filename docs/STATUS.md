# Фактический статус

Дата: 2026-09-16

## Этап 0 — фундамент

**Статус: завершён по критерию master-spec.**

Работают и автоматически проверяются: installation/session identity, server-authoritative комнаты, права, lifecycle/grace period, WebSocket backend, автоматический internet resume, защищённый LAN transport, LAN discovery, автоматическая LAN host migration, постоянное локальное хранение и Kotlin/Node conformance.

## Этап 1 — комнаты

**Статус: в работе; основная логика и Windows shell реализованы, Android shell реализован в исходниках, но ещё не подтверждён реальной Android-сборкой/устройством.**

### Готово и автоматически проверено в общем коде/сетевом контуре

- создание интернет- и LAN-комнат;
- вход/выход;
- вход по коду и ссылке;
- видимая/скрытая комната;
- открытая/закрытая комната;
- отдельный invite token закрытой комнаты;
- пароль;
- ручное подтверждение входа;
- композиция `hidden + closed + password + approval`;
- pending admission не создаёт полноценного участника до принятия;
- kick;
- ban/unban;
- основной и временный владелец;
- постоянная передача владения;
- общие и индивидуальные права;
- настройка названия/видимости/access mode/manual approval;
- смена и отключение пароля;
- локальный гостевой профиль;
- шаблон «Новые комнаты» с приватностью, admission и default permissions;
- пароль намеренно не сохраняется в шаблоне;
- скрытая LAN-комната не показывается в обычном списке, но разрешается по коду/ссылке;
- автоматический LAN host migration работает через реальный пользовательский controller;
- отдельное UX-состояние `STARTING_BACKEND` / «Запускаем сервер комнаты…»;
- protocol `1.2`.

### Windows shell

Реализован запускаемый development-клиент на Swing поверх общего controller:

- главная;
- LAN-список;
- создание и вход;
- комната и участники;
- отображение основного/временного владельца;
- заявки на вход;
- приглашения и копирование ссылки;
- настройки комнаты и пароль;
- общие/индивидуальные права;
- kick/ban/unban;
- передача владения;
- профиль;
- шаблон «Новые комнаты»;
- обычное AppData-хранилище;
- portable-хранилище `data/` рядом с приложением при `--portable`.

Development JAR собирается скриптом `scripts/build-desktop-dev.sh`. Это **не финальный installer/portable package** и пока требует JVM.

### Android shell

Добавлен модуль `android-app` на том же `core` + `client-common` controller. В исходниках реализованы:

- создание/вход интернет- и LAN-комнат;
- список LAN-комнат;
- runtime-запрос доступа к локальной сети только при LAN-действии;
- `WifiManager.MulticastLock`;
- профиль;
- шаблон «Новые комнаты»;
- комната, роли и участники;
- pending admission;
- приглашения;
- настройки комнаты и пароля;
- общие/индивидуальные права;
- kick/ban/unban;
- передача владения.

Текущая рабочая среда не содержит Android SDK/Gradle executable, поэтому **APK здесь ещё не собран и Android shell нельзя считать platform-verified**. Это следующий обязательный контроль до завершения этапа 1.

Для target SDK 37 предусмотрено runtime-разрешение `ACCESS_LOCAL_NETWORK`; multicast lock остаётся отдельным системным требованием Android.

## Исправленные пограничные дефекты этапа 1

- убран второй скрытый LAN reconnect сразу после успешного join: рабочий защищённый канал передаётся долгоживущей session;
- устранено перезаписывание нового authoritative snapshot устаревшим snapshot во время этой передачи;
- устранён shutdown race, при котором LAN reader мог попытаться запустить миграцию после остановки executor;
- исправлен integration-test cleanup: Node backend теперь гарантированно завершается и не остаётся фоновым процессом.

## Автоматическая проверка текущего JVM/backend среза

Команда:

```bash
./scripts/verify-all.sh
```

Проверяет:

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

## Что ещё нужно для завершения этапа 1

- реально собрать Android app с Android SDK 37 и устранить возможные platform/build issues;
- прогнать Windows ↔ Android, Android ↔ Windows и Android ↔ Android на устройствах/эмуляторах;
- проверить Android LAN discovery/permission/multicast на реальных версиях ОС;
- подключить фактический Layero endpoint вместо локального development backend и проверить cold start;
- упаковать Windows в настоящий installer и self-contained portable distribution;
- зарегистрировать/проверить открытие room links на платформах;
- финальная UX-полировка Stage-1 экранов после функциональной проверки.

Этап 2 (чат) не следует считать начатым до завершения этих контрольных пунктов этапа 1.
