# Pupu Watch

Приложение совместного просмотра для Windows и Android. Главный продуктовый контракт — `docs/MASTER-SPEC-v2.1.md`. Разработка идёт последовательно по этапам master-spec.

## Модули

- `core/` — общее Kotlin-ядро: identity, room model/rules, права, storage, WebSocket, защищённый LAN transport, reconnect и LAN host migration.
- `client-common/` — общий controller и локальные пользовательские настройки для Windows/Android UI.
- `desktop/` — Windows/JVM Stage-1 development shell.
- `android-app/` — Android Stage-1 shell, использующий тот же controller.
- `backend/` — Layero-совместимый Node.js backend `/health` + `/ws`, authoritative room engine, privacy/admission, replication и restart recovery capsules.
- `protocol/` — versioned wire contract.
- `conformance/` — общие сценарии правил Kotlin/Node.
- `docs/` — master-spec, изменения, журнал разработки, архитектура и фактический статус.

Backend не передаёт основной видеопоток YouTube/VK. Он координирует интернет-комнату; сервисное видео позже будет получаться клиентами напрямую от видеосервиса.

## Текущий этап

Stage 0 завершён. Этапы 1–6 master-spec реализованы (комнаты, чат, воспроизведение, YouTube/RuTube/VK-адаптеры, единая страница-плеер) — остаются device-тесты матриц. master-spec §119 (проигрыватель): скорость, субтитры (внешние `.srt`/`.vtt`, оформление) и viewer-настройки (громкость/mute, хоткеи, кино/полноэкранный режим) — инкремент 2026-10-17 реализован; аудиодорожки/главы не реализованы по ограничениям провайдерских API.

Уже реализованы privacy, password, closed-room invites, manual approval, права, kick/ban/unban, owner/temp owner, transfer ownership, guest profile, room template, Windows shell и Android shell.

Точный список готового/непроверенного: `docs/STATUS.md`.

## Полная JVM/backend проверка

```bash
./scripts/verify-all.sh
```

Она запускает core/conformance, LAN transport, LAN admission, client controller, profile/template, user-level admission, LAN host migration, Node backend tests, Kotlin ↔ Node reconnect, логическую Windows/Android internet matrix и полный backend-restart recovery scenario.

## Windows development build

```bash
./scripts/build-desktop-dev.sh
```

Выход по умолчанию: `dist/pupu-watch-desktop-dev.jar`.

Запуск обычного режима:

```bash
java -jar dist/pupu-watch-desktop-dev.jar
```

Portable development mode:

```bash
java -jar dist/pupu-watch-desktop-dev.jar --portable
```

Portable mode хранит постоянные данные в `data/` рядом с рабочим каталогом. `data/` содержит installation private key и **не должна попадать в Git/публичные архивы**.

Development JAR пока не является финальным self-contained portable package и требует JVM. Финальные installer + portable входят в обязательную Windows-дистрибуцию проекта.


## Layero backend

Production backend требует постоянную environment variable `PUPU_ROOM_RECOVERY_SECRET` (не короче 32 случайных символов). Она используется только backend для шифрования/проверки client-carried recovery capsules и **не должна попадать в исходники или клиентские сборки**. Подробности: `backend/README.md` и `docs/ARCHITECTURE.md`.

## Android

`android-app/` настроен на target/compile SDK 37 и общий controller. Backend URL задаётся Gradle property `PUPU_BACKEND_URL`; emulator development default — `ws://10.0.2.2:8080/ws`.

В текущем снимке Android SDK установлен в `F:\Android\Sdk` (`local.properties`), debug APK собирается (`scripts/build-android.sh debug` или `gradlew :android-app:assembleDebug`) и является build-verified; device-тесты остаются контрольным пунктом. См. `android-app/README.md` и `docs/STATUS.md`.

## История и архивирование

Каждый передаваемый ZIP содержит master-spec, исходники, тесты, документацию и `.git/`.

Пользовательские правки фиксируются только в `docs/CHANGES.md` и явно маркируются **«Изменение»**. Технический ход работы ведётся отдельно в `docs/WORKLOG.md`.
