# План: реакции (master-spec §126 «Этап 11» + §77 настройки, UI-SCREENS §2.21)

Дата: 2026-12-05. §125 «плавающий режим» закрыт целиком, device-тесты — `docs/TEST-CHECKLIST.md`
(по указанию). Этот план — следующая функциональная линия.

## Что требует спека

- **§126**: «Эмодзи поверх просмотра» — панель быстрых эмодзи, реакции летят **поверх
  контента снизу вверх** (UI-SCREENS 2.21).
- **§77, локальные настройки**: включение · плотность · размер · прозрачность · скорость.
- **§77, настройки владельца**: отключить полностью · ограничить частоту · запретить
  отдельному участнику.
- **Состояния**: «реакции отключены в комнате» · «ошибка частоты (антиспам)».

## Что уже есть (не заново)

- Право **`Permission.REACTIONS`** — в core (`rights/Permissions.kt`), в списке прав бэкенда
  (`room-engine.mjs`), в UI настроек обеих платформ, локализация `REACTIONS_REQUIRED`
  уже в `SERVER_ERROR_TEXTS` → «отключить полностью» и «запретить участнику» — это ВКЛЮЧЕНИЕ
  СУЩЕСТВУЮЩИХ прав (общие и индивидуальные переключатели уже на экранах).
- Общие права по умолчанию (`room-engine.mjs:564`) включают `REACTIONS: true` — включать по
  умолчанию уже решено.

## Ключевые швы (найдены)

- Диспетчер: `backend/src/hub.mjs:117` — `case 'chat_send'` → `#chatSend(connection, message)`;
  рядом встанет `case 'reaction'`.
- Шаблон `#chatSend` (hub.mjs:416–435): `requireId` → «в комнате?» →
  `requireChatPermission(state, installationId, PERMISSION)` (`chat.mjs:105`, обобщён — для
  реакции передаём `'REACTIONS'`) → создать → **broadcast без сохранения** через
  `#broadcastChatMessage`-подобный цикл (`envelope('reaction', …)` в каждое соединение комнаты).
- Отправка клиентом — тот же путь, что `chat_send` (`InternetRoomClient`/`InternetRoomSession`),
  приём — новый кадр в `handleInternetMessage` → колбэк, как `chat_message`.
- Ошибка частоты: новый код (`REACTIONS_RATE`) + строка в `SERVER_ERROR_TEXTS`
  (`RoomClientController`) + текст в бэкенд-отказе.

## Разрезы

1. **Протокол + бэкенд** — **ВЫПОЛНЕНО 2026-12-05**:
   - диспетчер `hub.mjs` += `case 'reaction'` → `#reactionSend`: «в комнате» →
     `requireChatPermission(…, 'REACTIONS')` (те же общие/индивидуальные права) → валидация
     эмодзи (непустой, ≤16 символов → `REACTIONS_INVALID`) → **rate limit 1/с на соединение**
     (`REACTIONS_RATE`, §77 v1) → broadcast `reaction {roomId, emoji, nickname,
     installationId}` всем соединениям комнаты **без сохранения** (эфемерно — в отличие от
     `chat_send`); nickname штампует сервер, позицию каждый клиент решает сам;
   - клиент: строки `REACTIONS_RATE`/`REACTIONS_INVALID` в `SERVER_ERROR_TEXTS`
     (`REACTIONS_REQUIRED` там был);
   - тест **`backend/test/reactions.test.mjs`** (6 проверок): круговой обмен с серверным
     ником/-id, второй в окне → `REACTIONS_RATE`, мусор → `REACTIONS_INVALID` до списания
     лимита, пауза → снова работает, **история чата реакций не содержит** (текст после —
     содержит), выключение права → `REACTIONS_REQUIRED`;
   - **проверки**: `npm test` → **62/62**, `verify-all-local.sh` **EXIT=0**; штампы не
     менялись (код клиентского UI — следующий разрез, пакеты пересоберутся вместе с ним);
2. **Клиентская модель (обе платформы)** — **ВЫПОЛНЕНО 2026-12-05**:
   - `RoomClientController.sendReaction(emoji)` — fire-and-forget по всем трём
     транспортам: INTERNET → `InternetRoomSession.sendReaction` (`reaction`-envelope),
     LAN_HOST → `LanRoomHost.sendReactionLocal`, LAN_CLIENT → `LanRoomSession` (внутри —
     ветка мигрировавшего хоста/обычного клиента); клиентская валидка повторяет серверную
     (непустой ≤16) и НИЧЕГО не пишет в состояние;
   - колбэк `onReaction(nickname, emoji)` — входящие кадры `reaction` в обоих receive-хэндлах
     (internet `message.payload`, LAN `payload` внутри конверта) — эхо собственных реакций
     тоже приходит, локальный publish не нужен;
   - **LAN-хост**: `reactionSend` — `ensureRoom` → участник → `ChatRules.requirePermission(…
     , Permission.REACTIONS)` → валидка (`ChatRuleViolation("REACTIONS_INVALID", …)`) →
     `broadcastReaction` — тот же конверт клиентам И в `chatListener` (общий hook: миграция
     хоста и контроллер получают его без новой проводки); `sendReactionLocal` — путь хоста;
   - **тест**: `ChatLanIntegration` += секция реакций → `LAN_CHAT_INTEGRATION_OK`:
     broadcast к клиентам с серверным ником, эхо в локальный listener хоста, **история не
     растёт**, эхо хоста до клиента, пустой эмодзи → `REACTIONS_INVALID`, выключение
     `REACTIONS` → `REACTIONS_REQUIRED` (право независимо от уже выключенного чата);
   - **граница**: rate 1/с живёт ТОЛЬКО на бэкенде (интернет) — LAN-хост локальной сети
     лимит не ставит (сеть доверена, анти-спам там не нужен) — зафиксировано осознанно;
   - **проверки**: компиляция 4 модулей = 0, `testFatJar`, `verify-all-local.sh` **EXIT=0**
     (backend 62/62 + все mains); штампы не менялись — пакеты пересоберутся с UI-разрезами;
3. **Desktop UI** — **ВЫПОЛНЕНО 2026-12-05**:
   - **панель**: кнопка `😀` в транспорт-строке → `JPopupMenu` из `Reactions.QUICK`
     (👍 ❤ 😂 😮 😢 🔥) → `controller.sendReaction`;
   - **отрисовка там, где пиксели** (светлая Swing-панель поверх native-пира не видна — старый
     баг overlay): CEF/WebView-видео → страница сама рисует (`PupuPlayer.reaction(emoji,
     size, opacity, dur, max)` — fixed-слой, подъём снизу вверх, поворот, кап по плотности,
     самоочистка; общий JS для desktop и Android); JavaFX-видео → `fxReactionLayer` (`Pane`,
     mouse-transparent, добавляется ЛАЗИ над `MediaView`) + `Translate/FadeTransition`;
   - маршрутизация `showReaction` по `fxOwnsVideo()`, приём `controller.onReaction` → EDT,
     `onReaction = null` в shutdown; §77-настройки читаются на КАЖДЫЙ вызов — действуют сразу;
   - **§77**: строка под URL — `Реакции✓` + ползунки Размер(24–72)/Прозрачность(30–100)/
     Плотность(2–20)/Скорость(1–5) в `PlayerPreferences` (запись на отпускание ползунка);
4. **Android UI** — **ВЫПОЛНЕНО 2026-12-05**: кнопка `😀` (`PopupMenu`) в транспорт-строке;
   нативный путь (ExoPlayer) → `reactionOverlay` — последний ребёнок `videoContainer`
   (Android рисует детей по порядку, heavyweight-трюк не нужен): `TextView`-эмодзи снизу →
   `animate().translationY(-75%).alpha(0)` + `withEndAction`-удаление, кап по плотности;
   WebView-путь → тот же `PupuPlayer.reaction(...)`; приём `onReaction` → `runOnUiThread`,
   снятие в `onDestroy`; **§77**: блок «Реакции (§77)» под «Звук:» — чекбокс «Показывать
   поверх видео» + 4 ползунка (`min/max`, запись на каждый change);
5. **Проверки и сборки** — **ВЫПОЛНЕНО 2026-12-05**: компиляция 4 модулей = 0, `testFatJar`,
   `verify-all-local.sh` **EXIT=0** (page-p2p-харнесс гоняет РЕАЛЬНЫЙ скрипт страницы —
   новый JS валиден), APK `22.10.24` + `ANDROID_PREFLIGHT_OK`, пакет `b22.10.24`; живая
   проба: панель эмодзи летят поверх видео на обоих путях, ползунки §77 применяются сразу,
   свои реакции видны; **этап §126 закрыт целиком (разрезы 1–5)**.

## Открытые вопросы

- Позиция реакции (лево/право) — решает клиент, сервер эфемерен и без координат;
- плотность/размер/прозрачность/скорость — локальные, в `PlayerPreferences` (§77), не в wire;
- desktop-оверлей: поверх videoContainer как tileBoard (elevation) или отдельный слой —
  выбрать по образцу плитки (оверлей поверх видео уже работает).
