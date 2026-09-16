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

## 2026-09-16 — история исходников

- каталог проекта переведён под локальный Git-контроль версий;
- текущий проверенный фундамент сохранён отдельным commit;
- последующие технические итерации должны фиксироваться commit-ами в дополнение к человекочитаемым `CHANGES.md` и `WORKLOG.md`.

## 2026-09-16 — автоматическое интернет-переподключение

- добавлен долгоживущий `InternetRoomSession` поверх отдельных WebSocket-соединений;
- при неожиданном обрыве создаётся новая session identity, повторно проходит installation challenge/proof и отправляется `room_resume` существующего участника;
- добавлена защита от событий устаревшего сокета через generation/token активного транспорта;
- после успешного resume команды продолжают работать через новый сокет без повторного пользовательского входа;
- retry использует bounded exponential backoff и уже существующие fallback backend endpoints;
- серверный reconnect timeout увеличен до 35 секунд, чтобы он не истекал раньше клиентского окна автоматического восстановления;
- интеграционный Kotlin ↔ Node тест теперь принудительно рвёт живой TCP/WebSocket и проверяет автоматический resume владельца.

## 2026-09-16 — автоматическая миграция LAN transport-host

- добавлен `LanRoomSession`, отслеживающий внезапную потерю локального transport-host;
- оставшиеся клиенты выбирают replacement-host одной детерминированной функцией по последнему authoritative room snapshot;
- identity исчезнувшего host исключается из текущего раунда выборов;
- выбранный клиент поднимает новый защищённый `LanRoomHost` и начинает заново публиковать комнату через LAN discovery;
- при переносе транспорта все старые socket-presence переводятся в `RECONNECTING`, после чего новый host сразу восстанавливает собственную membership с новым session ID;
- остальные клиенты находят ожидаемую host identity и выполняют `resume`, а не новый join;
- если выбранный кандидат не появляется, участники детерминированно переходят к следующему кандидату;
- у нового LAN-host теперь запускаются reconnect-expiry timers и для участников, уже унаследованных в состоянии `RECONNECTING`;
- multicast browser исправлен так, чтобы `SO_REUSEADDR` задавался до bind — это важно для одновременного discovery/migration на одной машине;
- добавлен трёхсторонний интеграционный тест: host A исчезает, B автоматически становится transport-host, C автоматически восстанавливается, A удаляется после reconnect timeout.

## 2026-09-16 — этап 1: privacy и admission

- добавлена модель `RoomSettings`: название, видимость, access mode, password-required и manual approval;
- добавлены закрытые комнаты с отдельными invite token;
- добавлен salted PBKDF2 password verifier на backend; plaintext password не входит в room snapshot;
- admission pipeline одинаково реализован для интернет-backend и автономного LAN-host;
- pending admission не создаёт участника и не выдаёт ему права до подтверждения;
- добавлены команды изменения названия, видимости, режима доступа, подтверждения и пароля;
- protocol поднят до 1.1.

## 2026-09-16 — этап 1: общий client controller и Windows shell

- создан `client-common` с platform-neutral `RoomClientController`;
- controller связывает UI с internet/LAN transport и authoritative room state;
- добавлен Windows development shell на Swing;
- реализованы создание/вход/выход, LAN-список, код/ссылка, заявки, приглашения, участники, права, kick/ban/unban и передача владения;
- обычный Windows режим хранит данные в AppData, portable режим — в локальной `data/` при `--portable`;
- Layero cold-start state отображается как «Запускаем сервер комнаты…», а не как мгновенная ошибка.

## 2026-09-16 — этап 1: LAN controller handoff

- пользовательский controller подключён к автоматической LAN host migration;
- обнаружена гонка сразу после успешного LAN join: controller закрывал admission-соединение и открывал второе для `resume`;
- `LanRoomSession` теперь принимает уже установленный защищённый канал и не создаёт лишнее окно недоступности;
- `LanRoomClient` хранит последний authoritative snapshot/admission material, поэтому более свежий snapshot ухода host не перезаписывается старым join snapshot;
- интеграционный controller-сценарий ухода LAN-host снова проходит.

## 2026-09-16 — этап 1: гостевой профиль и шаблон новых комнат

- добавлено постоянное хранение локального guest profile;
- добавлен шаблон «Новые комнаты»;
- шаблон содержит visibility/access/manual approval и default permissions;
- пароль комнаты сознательно не сохраняется в шаблоне;
- default permissions применяются непосредственно при создании комнаты в LAN и internet, а не постфактум;
- protocol поднят до 1.2;
- добавлены тесты persistence профиля/шаблона и применения стартовых прав.

## 2026-09-16 — этап 1: пользовательские admission-тесты

- добавлен controller-level сценарий `hidden + closed + password + invite + manual approval`;
- скрытая LAN-комната фильтруется из обычного пользовательского списка, но находится внутренним locator по коду/ссылке;
- подтверждён полный путь от запроса входа до решения владельца через тот же controller, который использует UI.

## 2026-09-16 — этап 1: Android shell

- добавлен `android-app`, использующий тот же `core` и `client-common`, что Windows;
- добавлены создание/вход, LAN list, участники, роли, admission, приглашения, профиль, шаблон новых комнат, настройки комнаты/пароля, права, ban/unban и transfer ownership;
- LAN-разрешения запрашиваются только при первом LAN-действии;
- multicast удерживается через `WifiManager.MulticastLock`;
- для target SDK 37 заложено `ACCESS_LOCAL_NETWORK`;
- текущая среда не имеет Android SDK, поэтому Android source пока не отмечается как platform-verified.

## 2026-09-16 — стабилизация тестовой инфраструктуры этапа 1

- устранён `RejectedExecutionException` при позднем LAN disconnect callback во время закрытия `LanRoomSession`;
- integration backend теперь запускается через `exec`, поэтому cleanup убивает сам Node-процесс, а не только породившую его shell-оболочку;
- удалены накопившиеся фоновые test backend processes;
- JVM/backend suite снова проходит без фоновых исключений.

## 2026-09-16 — Android identity/transport hardening

- системный Android backup текущей безаккаунтной версии отключён, чтобы переустановка не восстанавливала старую installation private key вопреки гостевой identity-модели master-spec;
- cleartext traffic запрещён в main/release manifest;
- cleartext разрешается только debug manifest для локального `ws://10.0.2.2` development backend; production endpoint должен использовать `wss://`.
