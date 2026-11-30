# Архитектура проекта

## 1. Границы модулей

### `core`

Общее Kotlin-ядро без UI. Оно содержит installation/session identity, правила комнаты, роли, права, lifecycle, storage, protocol model, internet WebSocket client и автономный защищённый LAN transport.

UI не решает самостоятельно, кто владелец, кому разрешено действие или когда уничтожать комнату. Он отображает authoritative state и вызывает controller/core.

### `client-common`

Platform-neutral прикладной слой Stage 1:

- `RoomClientController`;
- переключение internet/LAN transport;
- reconnect/migration wiring;
- guest profile;
- шаблон «Новые комнаты»;
- UI state и status messages.

Windows и Android должны использовать этот слой, чтобы продуктовые правила не расходились.

### `desktop`

Windows/JVM Stage-1 shell. Сейчас это функциональный Swing UI для проверки комнат. Медиаплеер: OpenJFX `javafx-media` для прямых ссылок и YouTube (прогрессивный MP4, извлечение потоков — клиентское, NewPipe Extractor в `client-common`; см. `docs/SOURCE-ADAPTERS.md`) + встроенный браузер JCEF как fallback и для RuTube/VK; installer/self-contained portable — отдельный packaging шаг.

### `android-app`

Android Stage-1 shell поверх тех же `core` + `client-common`. Android-specific обязанности: runtime permissions, `WifiManager.MulticastLock`, foreground/background service (`PlaybackService : MediaSessionService`, §95 — фоновое воспроизведение с media-уведомлением, MediaSession, wake/wifi-lock), capture/media APIs и PiP/overlay.

### `backend`

Node.js, потому что первая интернет-версия разворачивается на Layero Free. Backend authoritative для интернет-комнаты, но не является архитектурной зависимостью продуктовой модели: endpoint конфигурируемый, protocol versioned, LAN работает без него.

Backend не проксирует основной видеопоток YouTube/VK.

## 2. Identity

Installation identity — локальная P-256 keypair. `installationId` детерминированно выводится из public key; private key остаётся на устройстве. Каждое соединение получает новый session ID.

Это позволяет восстановить права после reconnect, не доверяя строке «я владелец».

Portable Windows identity живёт в portable `data/`; AppData-версия — в стандартном app-data каталоге. Удаление identity означает новую гостевую установку.

## 3. Room state

`CREATING -> ACTIVE -> EMPTY_GRACE_PERIOD -> DESTROYED`.

Grace period — 10 минут. Краткий разрыв сначала даёт presence `RECONNECTING`; только reconnect timeout (10 минут, окно `RECONNECT_TIMEOUT_MS`) превращает его в фактический уход. Окна совпадают намеренно: устройство, ушедшее в сон, успевает вернуться либо через `room_resume`, либо — если membership уже отпущен — через повторный `room_join` с recovery capsule.

`RoomState` содержит room settings, permissions, participants, primary/temporary owner, bans, sources model и revision.

## 4. Privacy/admission

Независимые измерения:

- `VISIBLE/HIDDEN`;
- `OPEN/CLOSED`;
- optional password;
- optional manual approval.

`CLOSED` требует invite token. Password и invite проверяются до admission. Pending admission не получает membership/rights.

Password plaintext не хранится в state. Internet backend хранит salted PBKDF2 verifier. LAN authoritative host получает verifier; при host migration служебный verifier/invite material передаётся следующему host только через уже защищённый LAN transport.

Скрытая LAN-комната не отображается в обычном LAN-каталоге, но internal discovery может использовать beacon для разрешения известного room code/link. Следовательно `HIDDEN` — скрытие из UI-каталога, не сетевой stealth-механизм.

## 5. Owner и права

Primary owner определяется по installation identity, не по socket. Temporary owner выбирается детерминированно из подключённых участников. Возврат primary owner автоматически возвращает полномочия.

Permissions состоят из room defaults и individual overrides; override имеет приоритет. Critical commands проверяет authoritative engine.

## 6. Internet transport

Versioned JSON protocol, current `1.3`.

Состояния UI:

- `CONNECTING`;
- `STARTING_BACKEND`;
- `CONNECTED`;
- `RECONNECTING`;
- `FAILED`.

`InternetRoomSession` переживает обрыв: создаёт новый session ID, повторно доказывает installation private key и выполняет `room_resume` прежнего participant ID. Stale callbacks старого socket отбрасываются generation token.

Primary + fallback endpoints конфигурируются без изменения room model.

## 7. Layero

Backend слушает `PORT`, предоставляет `/health` и `/ws`. Cold start Layero отражается отдельным пользовательским состоянием «Запускаем сервер комнаты…». Технические термины пользователю не показываются.

Layero Free runtime рассматривается как stateless: локальный диск backend не является постоянным хранилищем. Для Stage 1 используется client-carried recovery capsule:

- backend шифрует и аутентифицирует подтверждённый snapshot комнаты AES-256-GCM;
- постоянный server-side ключ задаётся только через `PUPU_ROOM_RECOVERY_SECRET`;
- клиент хранит opaque capsule локально, но не является источником истины и не может незаметно изменить её содержимое;
- после fresh/cold process start `room_resume` или `room_join` может предъявить capsule, после чего backend проверяет authenticity, room id и grace/age before restore;
- password plaintext в capsule не хранится — только уже существующий password verifier; invite tokens представлены только hash/verifier material;
- `/health.roomRecoveryPersistent=true` означает, что backend запущен с постоянным recovery secret.

Это fallback для бесплатной stateless инфраструктуры, а не эквивалент серверной БД. Если backend полностью потерял память пустой комнаты и приходит новое устройство, у которого никогда не было recovery capsule, восстановить комнату только по её коду невозможно. Возвращающийся участник с последним локальным capsule может восстановить подтверждённое состояние в допустимом grace window.

## 8. LAN

Multicast discovery находит комнаты без ручного IP. После discovery подключается локальный authoritative TCP host.

Secure handshake:

- mutual installation proof;
- ephemeral P-256 ECDH;
- HKDF-SHA256;
- раздельные directional AES-256-GCM keys;
- monotonic sequence numbers.

Actor critical command берётся из аутентифицированной peer identity.

### LAN host migration

При потере transport-host оставшиеся клиенты используют последний authoritative snapshot и детерминированно выбирают нового transport-host. Новый host восстанавливает snapshot, переводит старые socket memberships в `RECONNECTING`, публикует себя и принимает `resume`.

Admission connection после успешного join теперь передаётся `LanRoomSession` напрямую; второго скрытого connect/resume нет. Последний authoritative snapshot хранится клиентом и не может быть перезаписан старым snapshot во время handoff.

Полный network partition теоретически может породить временный split-brain; без центрального арбитра полностью исключить это в автономной LAN невозможно.

### Android LAN

Платформенный слой удерживает `WifiManager.MulticastLock`. Для Android 17 / target SDK 37 прямой local-network access запрашивается runtime только при LAN-действии, а не на старте приложения.

## 9. Storage

Файловые store предназначены для app-private Android directory, Windows AppData и portable `data/`.

Profile/template и identity разделены логически. Room password не сохраняется в шаблоне новых комнат.

Интернет-клиент также хранит opaque recovery capsule отдельно от installation private key. Capsule можно считать временным room recovery material: она не раскрывает room password и проверяется backend перед использованием.

## 10. Защита от расхождения Kotlin и Node

Критические room rules проверяются общими machine-readable conformance fixtures. Новое правило должно сопровождаться тестом и реализацией в Kotlin room engine и Node authoritative engine.

## 11. Тяжёлые потоки — только напрямую

Правило (уточнение пользователя 2026-11-30, `docs/CHANGES.md`): **backend только связывает участников**. Он маршрутизирует команды комнаты, чат, состояние воспроизведения и служит сигналингом, но **не несёт байты тяжёлых потоков** — локального файла, screen share, веб-источника.

Как устроено:

- **LAN-комната**: поток идёт напрямую по уже существующему защищённому TCP-каналу между host и клиентом; центральный сервер не участвует вовсе;
- **интернет-комната**: прямой канал между устройствами (P2P, по примеру пользователя — WebRTC DataChannel); существующий room WebSocket используется только как сигналинг для обмена SDP/ICE и для команд комнаты — модель комнаты и протокол комнаты при этом не меняются;
- **сети без прямого соединения**: по master-spec §14 предусмотрена резервная инфраструктура. Сейчас она не разворачивается — вместо неё показывается честное состояние «сеть не позволяет прямое соединение». Любая ретрансляция (TURN) требует отдельного решения, потому что прямо противоречит правилу «сервер не несёт медиатрафик»;
- **кэш зрителя** (§56: до 512 МБ на Windows, 256 МБ на Android, конфигурируемо) — локальный, по комнате; после выхода из комнаты очищается. Уже полученные части не дают продолжить просмотр без владельца источника (§57).
