# Фактический статус

Дата: 2026-12-01

## Текущая работа и план

План ведётся по master-spec §115–§145; приоритет — закрыть device-тесты и жалобы с реальных устройств.

**Направление с 2026-11-30 по решению пользователя:** основная линия — новая функциональность master-spec §135 (локальные видео → веб-источник → screen share → несколько источников/плитка → индивидуальный звук → адаптивная нагрузка); device-тесты и жалобы — коротким контуром по мере поступления. Архитектурное ограничение: **backend только связывает участников, байты тяжёлых потоков идут между клиентами напрямую** (`docs/CHANGES.md` «Изменение 2026-11-30», `docs/ARCHITECTURE.md` §11).

Сделано 2026-12-01, тридцать первый разрез — **§66 разрез 6в: звук приложения**:

- **Android**: отдельный рекордер `SOURCE_APP` с `AudioPlaybackCaptureConfiguration.addMatchingUid` (поверх системного — независимые переключатели, микшер суммирует); выбор приложения — `queryIntentActivities` + `AlertDialog` (без спец-разрешений), UID берётся до установки флага; состояние в companion (`setAppAudioWanted(wanted, uid)`, рендер-безопасно), общий `reconcileStopSelf` — audio-only сервис гаснет, когда нечего передавать;
- **Windows**: публичного API изоляции вывода приложения нет (loopback = весь endpoint) — честный отказ §63: чекбокс «Звук приложения» снимает себя и оставляет подсказку «Windows: звук приложений входит в „Системный звук“» в статусе;
- **статусы**: «Идёт передача: …через +» собирается из реально работающих рекордеров, иначе «Ждём разрешение…»;
- **проверки**: компиляция4 модулей+тесты=0, `verify-all-local.sh` **EXIT=0**; живая запись — device-тесты. **§66 выполнен целиком** (6а/6б/6в).

Сделано 2026-12-01, тридцатый разрез — **§66 разрез 6б: системный звук (Windows WASAPI loopback + Android AudioPlaybackCapture)**:

- **`WasapiLoopback`** (desktop, JNA-COM, свой поток с COM-апартаментом): default render endpoint → `IAudioClient` shared + `AUDCLNT_STREAMFLAGS_LOOPBACK` → `IAudioCaptureClient` → downmix стерео→моно → линейный ресемпл к48 кГц → PCM16-кадры; буфер кратен периоду устройства, все интерфейсы и `CoTaskMemFree` отпускаются в finally;
- **находка**: канонический `LOOPBACK=0x1` машина отвергает (`0x88890021 INVALID_STREAM_FLAG`), флаги при этом доходят точно (`AUTOCONVERT=0x80000000` принимается) — **рабочий бит найден эмпирически (`0x20000`)**; `openLoopback` перебирает канонический бит и все остальные свежим клиентом на попытку и оставляет только тот, где `GetService(IAudioCaptureClient)` успешен («plain» → `WRONG_ENDPOINT_TYPE`) — устойчиво к любой машине;
- **микшер `AudioMixer` (core)**: источники → ограниченные очереди (дроп при переполнении) → sender-поток при открытом гейте суммирует по кадру от каждого включённого источника (clamp) → `audioFrameReady` — микрофон и системный звук уходят **одним** Opus-потоком; `MicCapture` переведён на микшер;
- **UI**: чекбокс «Системный звук» в ряду «Звук:», статусы «Идёт передача: микрофон + системный звук», взаимоблокировка чекбоксов при чужом дикторе, выключение обоих гасит share;
- **пробник `probeLoopbackCapture` → `LOOPBACK_CAPTURE_OK`**:239 кадров/5 с, baseline=187 → **tone=11003 RMS** на воспроизводимых440 Гц — слышимость доказана живьём;
- **проверки**: компиляция4 модулей+тесты=0, `verify-all-local.sh` **EXIT=0**;
- **Android**: `ScreenShareService` — audio-only режим (consent отдельным диалогом → проекция без виртуального дисплея) + пристыковка рекордера к уже живой проекции без consent (render-безопасный `setSystemAudioWanted`); `AudioRecord`+`AudioPlaybackCaptureConfiguration` (API29+, факт. частота проверяется), read-поток → микшер; процессный `VoiceSender` (gate→mix→send) вместо прямого кодирования микрофона; UI — чекбокс «Системный звук», статусы, отказ consent снимает чекбокс; живая проверка — device-тесты;

Сделано 2026-12-01, двадцать девятый разрез — **§123/§66 разрез 6а: звук — микрофон сквозняком**:

- **зависимость**: Concentus вендорен в `core/src/main/java/org/concentus/` (124 файла + `LICENSE.txt`; JitPack не публикует валидных артефактов, оригинального GIVIMad-репо нет) — Opus48 kHz моно/20 мс/~24 кбит/с работает на JDK17 (smoke + верификация);
- **backend**: `share_audio`/`stop_share_audio` → `audioShare {id, sharedByInstallationId}` в снапшоте (один на комнату, право `SCREEN_SHARE`, очистка leave/ban, `p2p_want` резолвит `audioShareId`) — зеркало screen-цепочки, независимо от показа (картинка+звук одновременно); тесты `audio-share.test.mjs` **6/6**;
- **Kotlin**: `AudioShareInfo`/команды/события/движок/кодеки (LAN+снапшот), контроллер: `startAudioShare/stopAudioShare` (идемпотентный стоп), `audioShareActive`, зритель `startAudioViewer` на канале `audio` (реконнект как у экрана), owner-гейт `audioFrameDue/ready` (без ack — темп20 мс), вход `0x03` → jitter, таймлайн20 мс → `onAudioPcm`;
- **канал `audio`** — третий в карте страницы (мульти-peer/fan-out готовы), `AudioFrameWire` (0x03+seq+Opus-пакет), `AudioJitter` (старт80 мс, потолок500 мс, PLC при пропуске);
- **платформы**: desktop `MicCapture`(TargetDataLine)+`VoiceOutput`(SourceDataLine); Android процессный `MicCapture`(AudioRecord)+`AudioTrack`, `RECORD_AUDIO` в манифесте + runtime-запрос; UI ряд «Звук: [✓ Микрофон]» на обеих платформах (чекбокс=намерение, блокируется при чужом дикторе, capture только после подтверждения снапшотом);
- **верификация**: **`AUDIO_STREAM_OK`** (гейт/идемпотентность/wire + сквозной прогон30 кадров с свипом и потерянным пакетом: форма слота ≥0,9, порядок по амплитудным рампам ≥0,9, PLC, решения по снапшоту, правила движка), сценарий аудио-канала в `PAGE_P2P_MULTIPEER_OK`, пробник **`MIC_CAPTURE_OK`** (48,7 fps,38 Б; rms=6 — вход этой машины молчит, аппаратная деталь); `verify-all-local.sh` **EXIT=0**;
- **что дальше**: **6б — системный звук** (Windows WASAPI loopback через JNA, Android `AudioPlaybackCapture` поверх существующей проекции), затем 6в (звук приложения), device-тесты `b22.10.14` — по указанию.

Сделано 2026-12-01, двадцать восьмой разрез — **§123: мульти-peer'ы в странице (переупорядоченный разрез 4)**:

- **зачем**: звук §66 — веер от микрофона ко **всем** участникам, и «много зрителей» для §121–§123 — а страница держала **по одному peer на канал**: offer второго зрителя затирал соединение первого, `channelClosed()` обнулял счётчик зрителей канала целиком;
- **страница (`window.PupuP2P`)**: канал = **карта peer'ов** (`{ mode, peers: { <id противоположной стороны>: … }, pending }`); offer/answer/candidate роутятся по `fromInstallationId` (relay уже штампует — **backend не менялся**); `frame`/`pageSend` — **fan-out** всем открытым peer'ам канала; `pageSend` без peer'ов копится в `pending` и уходит первому подключившемуся (иначе поздний зритель не получил бы `page_state`);
- **роутинг ответа окна файла**: страница → хост `need {off, len, ch, peer}` → хост → `put(off, b64, peer)` (интерфейс `P2pPageSink`, desktop `p2pPut`, Android eval) — доезжает именно до запросившего зрителя; без id — единственный открытый peer;
- **хост**: `page_on`/`page_off`/`closed` идемпотентны по installationId (`pageAttachedPeers`/`screenAttachedPeers` + насос): дубли и `closed` после `page_off` двигают счётчик один раз, **уход одного зрителя не гасит остальных**;
- **верификация**: **новый** `scripts/page-p2p.test.mjs` — реальный скрипт страницы из `PupuPlayerPage.kt` в vm на три устройства с фейком WebRTC (байты конвертируются между реалмами, как structured-clone сети): два зрителя на одном канале, байт-в-байт фан-аут, `want/put` только запросившему, изоляция реконнекта/закрытия, объявление до первого зрителя → `PAGE_P2P_MULTIPEER_OK`, включён в `verify-all.sh`/`verify-all-local.sh`; controller-проверки в `P2pPageRoutingVerification`, строковые чеки — в `CoreVerification`;
- **важная процессная находка**: `verify-all-local.sh` использует **предсобранный** `desktop-build/.../pupu-kotlin-tests-all.jar` и его **не пересобирает** — перед верификацией обязательно `gradlew -p desktop-build testFatJar` (иначе проверки идут на старых тестах; так и было до этой даты);
- **проверки**: компиляция 4 модулей + тесты = 0, `verify-all-local.sh` **EXIT=0** на свежем jar (backend 46/46 + все клиентские + `PAGE_P2P_MULTIPEER_OK`); дистрибутивы пересобраны в конце шага.

Сделано 2026-12-01, двадцать седьмой разрез — **§123: preview шарера (Discord-style)**:

- **почему «не показывалось»**: насос кадров без зрителя ничего не захватывает (`PageFramePump.mayClaim` → `viewerCount <= 0` → false) — при одном участнике показ был слепым (только текстовый статус);
- **механика**: локальный колбэк `controller.onScreenPreview` (тот же JPEG, что уходит зрителям) + `screenCaptureWanted()` = «зритель ждёт **или** preview включён» — захват идёт всегда при активном показе, отправка в канал по-прежнему под контролем насоса (viewer/ack/fps);
- **desktop**: мини-превью 176×99 справа в ряду «Показ:», видно пока мы шарер, рисуется `fitImage` вне EDT; **Android**: карточка SCREEN теперь и у шарера — угловое превью 110×196 dp поверх видео (у зрителя — прежний полноэкранный режим);
- **проверки**: компиляция 4 модулей = 0, `verify-all-local.sh` **EXIT=0**, дистрибутивы пересобраны; живая проверка — у пользователя.

Сделано 2026-12-01, двадцать шестой разрез — **§123 разрез 5: восстановление и корректное завершение**:

- **честная остановка при смерти захвата**: на Windows 10 подряд неудачных захватов → «Не удалось захватить изображение — показ остановлен.» + `stopScreenShare()` (зрители не висят на старом кадре), подсказка о неудаче — не чаще раза в 5 с; на Android `ScreenShareService.onDestroy` дополнительно шлёт стоп, если сервис убит/остановлен системой без `MediaProjection.Callback` (путь `stopService`/reclaim), с защитой от дубля с callback'ом;
- **идемпотентный `stopScreenShare()`** (контроллер): не шлёт команду, если мы не шарер или стоп уже уходил (<3 с) — кнопка «Стоп», projection callback, авто-остановки и leave просят об одном и том же, а повторный стоп при пустом `screenShare` это rule violation; `startScreenShare` сбрасывает дедуп-окно;
- **стоп на leave/shutdown**: `leaveCurrentInternal()` отправляет `stop_share_screen` **синхронно** (новый `sendRoomCommandNow` — общий с async-путём `sendRoomCommand`) до ухода из комнаты, чтобы команда не уезжала в очередь после закрытия; локальный захват гаснет по `room == null` (desktop `screenSharer.stop/shutdown`, Android `ScreenShareService.stop`);
- **«объявлен показ, а проекции нет»** (Android): снапшот говорит «мы шарим», сервиса нет → ждём 3 с (старт в полёте), затем сами стопим — зеркало desktop-правила «шарим без поверхности»;
- **уже было и подтверждено**: переподключение зрителя по §122-механике (`scheduleScreenReconnect` + свежий peer в странице), очистка зрителей при уходе/бане шарера (backend-тест «a departed sharer must not leave a ghost share») и `teardownScreenViewer` на снапшоте без показа;
- **проверки**: компиляция 4 модулей, `scripts/verify-all-local.sh` **EXIT=0** (backend 46/46 + `SCREEN_SHARE_STREAM_OK`), дистрибутивы пересобраны (APK `22.10.14`, Windows `WINDOWS_PACKAGE_OK`); живой прогон — по указанию вместе с device-тестами. **§123 готов в коде** (разрезы 1–3, 5); остаются мульти-peer'ы и звук — см. `docs/SCREEN-SHARE-PLAN.md`.

Сделано 2026-12-01, двадцать пятый разрез — **§123 разрез 3: захват Android (MediaProjection) + UI**:

- **`ScreenShareService`** — foreground service типа `mediaProjection` (манифест: разрешение + `foregroundServiceType`, требование API 34+): consent из активити → `getMediaProjection` → `VirtualDisplay` (флаг `DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`) → `ImageReader` (RGBA_8888) на своём `HandlerThread`; каждый кадр: дроп по `screenFrameDue()` **до** конверсии (дёшево), Image→Bitmap с учётом rowStride, crop области, scale ≤1280 + q55 (кадры >96 КБ → q35 — тот же конвейер, что на ПК) → `screenFrameReady`; процессный скоуп (как `NativePlayer`) — смена/поворот активити не роняет показ; `MediaProjection.Callback.onStop` (пользователь снял проекцию из плитки!) → очистка + `stopScreenShare()` + `stopSelf()`; уведомление «Идёт показ экрана» (канал IMPORTANCE_LOW);
- **область (§64)**: consent запускает проекцию с **выключенным выводом**, первый кадр уходит в активити → `RegionPickerView` (перетаскивание прямоугольника по самому кадру, затемнение вне выбора, FIT_CENTER-маппинг view→пиксели экрана) → `ScreenShareService.applyRegion(rect)` + `startScreenShare("REGION", "l,t,r,b")` — rect и есть координаты кропа; «Отмена»/диалог-вне → остановка проекции; пока идёт выбор, авто-остановка подавлена (`pickingRegion`);
- **честность §63**: кнопка «Приложение» на Android → тост «На Android доступен только показ всего экрана» (ОС не даёт захвата чужого окна — не выдумываем обходов);
- **UI**: ряд «Показ:» (Экран/Область/Приложение/Стоп + статус) под URL-рядом, виден только в комнате; карточка зрителя SCREEN (`screenFrameView` FIT_CENTER + нижняя полоса, `onScreenFrame` → декод вне UI-потока), LAN → «Screen share доступен только в интернет-комнате»; статусы «Идёт показ: …»/«Показывает <ник> · тип»; отказ команды → через 3 с проекция гасится сама, показ кончился → тоже; полная очистка в `onDestroy` (слушатель, контроллер сервиса);
- **проверки**: `:android-app` compile = 0, APK собран (штамп `22.10.14`), `scripts/verify-all-local.sh` **EXIT=0** (backend 46/46); живой прогон на устройстве/эмуляторе и замер Android-кадров — по указанию отложены вместе с device-тестами.

Сделано 2026-12-01, двадцать четвёртый разрез — **§123 разрез 2: захват Windows + UI показа**:

- **`ScreenCapture.kt`**: весь экран и область — `Robot` по виртуальным границам всех мониторов; **область = crop полнокадрового захвата** (полупрозрачный оверлей-сектор виден только шареру и в кадр не попадает); **приложение** — JNA: `EnumWindows`+`GetWindowText` для списка окон, `GetWindowRect`+`ShowWindow(SW_RESTORE)`+`SetForegroundWindow` перед захватом — перекрытое окно поднимается наверх и снимается по своим границам, свёрнутое восстанавливается;
- **`ScreenSharer.kt`**: цикл на каденции потока (`screenStreamIntervalMs` → `screenFrameDue()` → `screenFrameReady`), чёрный однородный кадр → однократное честное «Это приложение запрещает захват изображения.» (§65, без обходов); общий кодировщик `encodeScreenFrame` (scale ≤1280 + q55, кадры >96 КБ → перекодирование на q35) — его же зовёт пробник, так что замер = то, что получит зритель;
- **живой замер** `gradlew :desktop:probeScreenCapture`: **экран — 39 кадров/8 с → 4,9 fps, JPEG avg 32 КБ** (сырой q70 без масштаба: 445 КБ и 3 fps — вне коридора, отсюда и масштаб), область 400×300 → 12 КБ, приложение (окно пробника) → 29 КБ и **не чёрное** — путь «перечисление окон → подъём → захват» подтверждён на живом окне;
- **UI desktop**: ряд «Показ:» (Экран/Область/Приложение/Стоп показа + статус), выбор области перетаскиванием (Esc — отмена), диалог выбора окна, карточка зрителя **SCREEN** (`onScreenFrame` → декод вне EDT → `fitImage`), статусы «Идёт показ: …»/«Показывает <ник> · тип», липкая §65-ошибка не стирается рендером, LAN → «Screen share доступен только в интернет-комнате», восстановление прежней карточки по окончании показа; захват стартует только после подтверждения снапшотом (отказ права не запускает цикл), при «шаринге без поверхности» (рестарт) — авто-остановка командой;
- **проверки**: `:desktop` compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (backend 46/46); **следующий шаг**: разрез 3 — Android (MediaProjection + UI).

Сделано 2026-12-01, двадцать третий разрез — **§123 разрез 1: screen share — протокол и транспорт**:

- **состояние показа — в снапшоте комнаты** (`screenShare {id, sourceType, sourceId, sharedByInstallationId}`): единый источник правды для всех транспортов, приходит на join/resume/каждую мутацию — это и есть «восстановление» (§123); шарер уходит (leave/kick/ban) → поле очищается, зрители не ждут поток без владельца;
- **backend зеркалит Kotlin `RoomEngine`**: `share_screen`/`stop_share_screen` (участник → тип → право → один шарер; коды `SCREEN_SHARE_REQUIRED`/`SCREEN_SHARE_ACTIVE`/`NOT_ACTIVE_SCREEN_SHARER`/`BAD_REQUEST`), поле в снапшоте, `p2p_want` принимает `screenShareId` (резолвит по шареру); тесты `screen-share.test.mjs` — **6/6**;
- **второй канал в странице-плеере**: `P2P` → карта `{ media, screen }` с независимыми `RTCPeerConnection` — показ экрана не рвёт идущий просмотр (файл/страница) и наоборот; метка `ch` идёт через relay (whitelist += `ch`) и через все `P:`-сообщения; `P2pPageSink`/мосты получили параметр канала (дефолт `media` — прежние вызовы не менялись);
- **контроллер**: зритель — `startScreenViewer`/`teardownScreenViewer`/автопереподключение канала `screen` (та же механика backoff, что §122), свой `PageFramePump`+`PageFrameInbox`+`onScreenFrame`; шарер — `screenFrameReady/screenFrameDue/configureScreenStream`; снапшот-реакция `onRoomScreenShareChanged` (без интернет-сессии канала не открывает — честный LAN); API `startScreenShare(type)/stopScreenShare()`; мёртвые обработчики `screen_share_started/stopped` удалены (у них не было продюсера), `screenShareActive` выводится из снапшота;
- **верификация `ScreenShareStreamVerification` → `SCREEN_SHARE_STREAM_OK`**: сквозной прогон на канале `screen` (page_on → насос → кадр 150 КБ фрагментами → байт-в-байт + ack), разделение каналов (экран не утекает в media-инбокс и наоборот, teardown не трогает media), снапшот-решения, автопереподключение;
- **проверки**: 4 модуля compile = 0, `node --check` страницы = 0, `CoreVerification` += 3 проверки двухканальной страницы, `verify-all-local.sh` **EXIT=0** (backend **46/46**), `PROTOCOL.md` — раздел «Screen share» и поле `ch` в relay;
- **следующий шаг**: разрез 2 — захват Windows (`Robot`/область crop/приложение через JNA) + UI обеих сторон.

Сделано 2026-12-01, двадцать второй разрез — **§122 разрез 5 (§62): защита чувствительного ввода — §122 ЗАКРЫТ ЦЕЛИКОМ**:

- **решение пользователя (опрос)**: «замазывание полей как включаемая/переключаемая опция» — чёрные прямоугольники поверх чувствительных полей **в уходящем кадре** (владелец видит настоящую страницу), по умолчанию включено;
- **`core/playback/PageMask.kt`**: общий для обеих платформ скрипт — находит отображаемые `input[type=password]` и `autocomplete^=cc-/payment-`, пушит их прямоугольники по событиям (focus/input/scroll/resize/load + MutationObserver, debounce 50 мс) и пульсом 500 мс; пуш — через `cefQuery('M:…')` (desktop) и `JavascriptInterface PupuMask.push` (Android); плюс чистые функции `parse`/`scaled` (viewport → пиксели кадра);
- **главная гарантия — drop-правило**: кадр, снятый до прихода самой свежей маски, отбрасывается (`capturedAt < maskChangedAtMs`) — прямоугольник не может опоздать на сдвинувшееся поле; пуш с неизменным содержимым окно не открывает (живой SPA не замораживает поток);
- **оверлей**: `Graphics2D.fillRect` на снимке (desktop) / `Canvas.drawRect` на bitmap (Android) — чёрный прямоугольник ровно по полю; настройка `PlayerPreferences.pageMaskInputs` (дефолт true, `player.pageMaskInputs` в `player.properties`), чекбоксы «Маскировать ввод» (ПК) и «Маска» (Android) видны только пока девайс владеет сайтом;
- **честный охват**: маскируются только отображаемые поля — скрытые `input` в кадр и так не попадают; `contenteditable`-пароли не распознаются (зафиксированное ограничение);
- **живой тест без устройства**: локальная страница с паролем/обычным/cc-полем + `probePageCapture` → **2** прямоугольника (обычное поле не попало), `rect=43,43 314x58 inside=1 outside=136 → MASKED_OK`, поток те же **5,0 к/с**;
- **проверки**: `CoreVerification` += 6 проверок скрипта + парсинг/масштаб, `ClientPreferencesVerification` += roundtrip, `node --check` скрипта, `scripts/verify-all-local.sh` **EXIT=0** (backend 40/40), 4 модуля compile = 0; дистрибутивы пересобраны штампом **b22.10.14**;
- **§122 «веб-источник» выполнен полностью**: разрезы 1 (протокол 1.8) — 5 (§62) закрыты 2026-11-30/2026-12-01; остаются device-тесты `b22.10.14` (пункты 4–5 выше) и открытые вопросы (несколько зрителей страницы, LAN-путь) в конце `docs/WEB-SOURCE-PLAN.md`.

Сделано 2026-12-01, двадцать первый разрез — **§122 разрез 4: UI — кадры у зрителя и состояние источника**:

- **показ кадров**: `controller.onPageFrame` на обеих платформах (навешивается в init/onCreate, снимается в shutdown/onDestroy) → JPEG декодируется **вне** UI-потока, на нём только подмена картинки: desktop — `ImageIcon` с letterbox-подгонкой под карточку (`fitImage`), Android — `ImageView(FIT_CENTER)`; поздние кадры безвредны — рисуется последний пришедший;
- **состояние источника**: владельцу — полоса-адресник с живым URL (desktop `siteStatusLabel` из `onSiteState`, Android `siteStatusView` из `doUpdateVisitedHistory` — тот же URL, что уходит зрителям в `page_state`); зрителю — полоса под кадрами: «Ожидание кадров страницы владельца…» → живой URL владельца из `page_state`; метка источника получила «· сайт» на обеих платформах;
- **честное сообщение для LAN**: «Веб-источник показывается только в интернет-комнате» вместо вечного ожидания (канала `p2p_*` в LAN нет);
- **кнопка владельца**: desktop — «Открыть сайт» (дословно §58); Android оставил «Сайт» — четыре кнопки в ряду на узком экране иначе сожмут поле ввода (суть §58 — действие — выполнено);
- **мелочи**: android-сайт-WebView вставляется на дно контейнера (полоса статуса и кадры всегда сверху), при входе страницы явно гасится `playerView`, «кино» (F11) нуджит границы сайт-браузера, всё чистится в shutdown/onDestroy;
- **проверки**: `:desktop`/`:android-app` compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (backend 40/40), `ANDROID_PREFLIGHT_OK`; дистрибутивы пересобраны штампом **b22.10.14**;
- **по указанию работаем без device-тестов**: живой визуальный тест «владелец открыл сайт → зритель видит кадры» и замер Android-захвата отложены вместе с ними (наблюдаемость появилась в этом разрезе);
- **следующий и последний разрез §122 — разрез 5 (§62)**: что не показывать/не передавать (чувствительный ввод) — варианты зафиксированы в `docs/WEB-SOURCE-PLAN.md`, решение нужно до кода.

Сделано 2026-12-01, двадцатый разрез — **§122 разрез 3: захват страницы (desktop + Android), штампы b22.10.14**:

- **desktop**: сайт-браузер **второй и off-screen** (`openSite`/`closeSite` в `JcefVideoEngine`; страница-плеера остаётся живой — она держит прямой канал), `windowless_rendering_enabled = true`, навигации → `publishPageState`, самовозобновляющийся цикл захвата: тик → `pageFrameDue()` (без зрителя ни одного пикселя) → `createScreenshot(false)` (логическое разрешение) → JPEG q70 → `pageFrameReady`, размер → `configurePageStream`; `PlaybackPanel`: карточки SITE/PAGE, ветка `renderPageSource`/`closePageSource`, кнопка **«Сайт»** (§58);
- **Android**: второй WebView (`siteWebView`) + тик на главном потоке (`web.draw` → bitmap → JPEG на фоне → `pageFrameReady`), `doUpdateVisitedHistory` → `publishPageState`, заглушка зрителя, кнопка **«Сайт»**, очистка в `onDestroy`;
- **находки, закрывшие риски плана**: (1) параметр `createScreenshot(boolean)` — это **`nativeResolution`** (не `nativeOnly`); метод **отказывается работать с windowed-браузером** (`Unsupported for windowed rendering`, проверено живьём) → сайт обязателен в OSR; (2) **JOGL на JDK 16+ требует `--add-exports=java.desktop/sun.awt=ALL-UNNAMED`** — без флага любой GLCanvas падает с `Unable to determine GraphicsConfiguration` (воспроизведено минимальным тестом без CEF), флаг внедрён во все точки запуска (`package-windows.ps1` → подтверждён в `.cfg` лаунчера, `run-desktop-dev.*`, `applicationDefaultJvmArgs`, `probePageCapture`) + grep-страховка в packaging-preflight + честная ошибка в статусе при сбое рендера; (3) JPEG-энкодер JDK не пишет ARGB → композит на чёрный перед кодированием; (4) двойной teardown (`CefClient.dispose()` не идемпотентен) ронял CEF в native на выходе → `disposeClient=false` в `shutdownNow` + guard;
- **живой замер («частота/размер» из плана)** — новый пробник `gradlew :desktop:probePageCapture`: **example.com → 1266×683, 4,9 к/с при cadence 5, JPEG ~48 КБ/кадр ≈ 0,38 Мбит/с на зрителя (коридор плана 0,2–0,8), кадр не пустой, навигации в `page_state`**; youtube.com с этой машины недоступен по сети (timeout) — замер на нём не удался;
- **штампы → b22.10.14**, дистрибутивы пересобраны: Setup.exe (01.12 03:03) / Portable.zip (03:02) — `b22.10.14` во всех трёх jar (input/installed/portable), `22.10.14` в dex APK (02:59), portable-папка = свежая распаковка, `--add-exports` в `.cfg`;
- **проверки**: 4 модуля compile = 0, `node --check` = 0, `scripts/verify-all-local.sh` **EXIT=0** (backend **40/40**), `ANDROID_PREFLIGHT_OK`;
- **осталось**: живой замер Android-захвата и рендер кадров у зрителя — разрез 4 (наблюдаемость появится там же); device-тест открытия сайта кнопкой «Сайт» на обеих платформах.

Сделано 2026-12-01, девятнадцатый разрез — **§122 разрез 2: транспорт кадров** (без UI, по `docs/WEB-SOURCE-PLAN.md`):

- **новый `core/playback/PageFrames.kt`** — формат и политика потока целиком в Kotlin: `PageFrameWire` (заголовок кадра 8 байт: тип/флаги/seq BE u16/длина BE + JPEG-нагрузка; `encode`/`decode`/`isNewer` с обёрткой; фрагменты ≤128 КБ под лимит DataChannel), `PageFramePump` (владелец: без зрителя — нет кадра, не чаще `fps`=5, не чаще, пока предыдущий не ack-нут; таймаут ack 1.5 с страхует от мёртвого канала), `PageFrameInbox` (зритель: сборка фрагментов, отброс опоздавших с обязательным ack, `reset`);
- **страница-плеер**: режим `pageMode(file|page)` (какой бинарный парсер применять — кадр или файловое окно не пересекаются), очередь `outbox` для контрольных строк до открытия канала (`page_on` не теряется), входящие `page_on/off/ack/meta/state` форвардятся хосту как есть, входящий кадр отдаётся хосту целиком (`page_frame`); новые методы `pageMode`/`pageSend`/`frame`; `connect()` пересоздаёт закрытый peer (переподключение);
- **`RoomClientController`**: `P2pPageSink` += `frame`/`pageSend`/`pageMode` (мосты `JcefVideoEngine` и Android `evalP2p`); зритель — `startPageViewer`/`teardownPageViewer` на `render: PAGE` чужого владельца в интернет-комнате (`connect(owner, source.id)` → `p2p_want` по `source.id` → `page_on`), владелец — `page_on`→`page_meta`, `page_ack`→насос, вход для захвата `pageFrameReady(jpeg)` (false = кадр никому не нужен), `publishPageState(url)`→`page_state` с nav-счётчиком, `pageStreamActive()` — захват только при зрителях; обрыв канала гасит захват владельца и переподключает зрителя (backoff 1→15 с, без предела, сброс по `open`);
- **новая верификация `PageFrameStreamVerification`** → `PAGE_FRAME_STREAM_OK`: формат/политика/сборка + сквозной прогон «подделанный владелец отдаёт байты, зритель их складывает» на двух реальных controller (page_on→page_meta, кадр 300 КБ = 3 сообщения байт-в-байт + ack, глушение ack → таймаут, повтор кадра → stale+ack, page_state/nav, переанонсация метаданных, обрыв → автопереподключение → поток возобновляется, teardown → page_off → владелец отказывается слать);
- **проверки**: 4 модуля compile = 0, `node --check` JS-блока = 0, `CoreVerification` += 8 проверок контракта страницы, `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + `PAGE_FRAME_STREAM_OK` + backend **40/40** + network/recovery);
- **зафиксированные ограничения**: один канал на устройство (несколько зрителей страницы — после разреза 4), LAN-комната пока без страницы (честное сообщение в UI разреза 4), JPEG-сжатие и захват — разрез 3;
- **следующий блок — §122 разрез 3 (захват)**: desktop `CefBrowser.createScreenshot`, Android `WebView.draw`, подключение `pageFrameReady`/`configurePageStream`/`publishPageState`, замер частоты/размера.

Сделано 2026-12-01, восемнадцатый разрез — **§119: скорость и громкость, штампы b22.10.13**:

- ПК, громкость: слайдер применял **старое** значение до отпускания → теперь пишет своё текущее значение перед применением;
- ПК, скорость: смена скорости вызывала seek (расхождение экстраполяции >1.5 с) → `commands(..., seek)` + `applyRate(seek = false)`;
- Android, громкость: запись `player.properties` на **каждом** тике перетаскивания → живое значение в `liveVolume`, сохранение при отпускании; плюс кэш `lastAppliedLevel`/`lastAppliedMuted` вместо binder-вызовов на каждый тик;
- проверки: compile 0, `node --check` для страницы, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-12-01, семнадцатый разрез — **§121: «слайдшоу» при воспроизведении файла, штампы b22.10.12**:

- причина №1: `MediaCache` обходил каталог (~2000 файлов при полном кэше) на **каждой** записи → бегущий счётчик `totalBytes`, обход только при превышении лимита;
- причина №2: запрос окна не чаще1 раза в100 мс и окно64 КБ → потолок640 КБ/с → запрос повторяется сразу после ответа, пол50 мс только когда владелец молчит; окна 64 →128 КБ;
- причина №3: `tcpNoDelay` на `LocalMediaServer` (Nagle дрожал на первых кадрах loopback-пути);
- проверки: compile0, `REMOTE_MEDIA_OK`, `CLIENT_P2P_PAGE_ROUTING_OK`, `scripts/verify-all-local.sh` — зелёный; дистрибутивы пересобраны.

Сделано 2026-12-01, шестнадцатый разрез — **§121: снятие предупреждения + деплой backend 1.8, штампы b22.10.11**:

- **диагноз жалобы «файл только для владельца / сначала висит кадр»**: production-бэкенд был 1.5, а `localFile` появился в 1.6 → дескриптор не доходил ни до кого: владелец играл свой LAN-адрес (буферизация → «висит кадр»), зритель получал недостижимый LAN-адрес (→ не играл). P2P-канал не запускался вовсе;
- **backend задеплоен**: deploy `ce44a14d`, `/health` → **`protocol {1,8}`** — на проде `local-file-v1`, `p2p-v1`, `web-source-v1`, relay `p2p_*`, режим `render`;
- **предупреждение «файл пока открывает только владелец» снято** и на ПК, и на Android — открытие файла больше ничего не блокирует (п.7 закрыт);
- штампы → **b22.10.11**, собраны APK (00:03) и Windows-пакет (00:05), маркеры подтверждены в dex и jar;
- проверки: `scripts/verify-all-local.sh` **EXIT=0** (backend 40/40), compile 0;
- **осталось проверить**: воспроизведение файла зрителем в интернет-комнате и первый кадр без задержки.

Сделано 2026-11-30, пятнадцатый разрез — **§122 разрез 1: режим показа `render` (protocol 1.8)**:

- protocol **1.8** + флаг **`web-source-v1`**; модель `PlaybackRender { MEDIA, PAGE }` + поле `PlaybackSource.render` (отсутствие на проводе = `MEDIA` — совместимо со старыми клиентами), валидация `PLAYBACK_RENDER_INVALID`;
- проведено через все транспорты (internet + LAN + controller); relay `p2p_want` принимает и `source.localFile.fileId`, и `source.id` — страница поток идёт под id источника;
- новый `backend/test/web-source.test.mjs` (4 теста) + проверки кодека в `CoreVerification` (round-trip, отсутствие поля, отказ);
- проверки: 4 модуля compile = 0, backend **40/40**, `CORE_VERIFICATION_OK`, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, четырнадцатый разрез — **§121: остаток тестов §143**:

- §143 «плохой интернет»: обрезанный первый ответ владельца → читатель замечает короткое окно, спрашивает повторно и заканчивает чтение (проверен и сам факт повторного запроса);
- §143 «переподключение»: канал мёртв на середине чтения и оживает через 400 мс → пока мёртв, ничего не доставляется, после восстановления читатель собирает весь файл;
- `REMOTE_MEDIA_OK` — теперь 9 групп проверок (было 7), `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, тринадцатый разрез — **§121 разрез 3, п.6: сквозной тест интернет-комнаты**:

- новый `ClientInternetLocalFileIntegration` (два реальных controller против backend): шаринг файла с диска владельца → дескриптор гостю → обе стороны играют со своего loopback → **loopback-URL владельца отдаёт файл байт-в-байт** → чтение через viewer открывает peer ровно один раз и шлёт `p2p_want` в сеть → выход снимает viewer;
- **закрыта дыра порядка событий**: `playback_state` приходит внутри `beginEntry`, раньше выставления `activeTransport = INTERNET` — если файл уже играл, viewer не строился вовсе и зритель оставался с недостижимым LAN-URL; после join/admission `onPlaybackState` вызывается повторно;
- тест переставлен: владелец публикует **до** входа гостя — тот самый порядок, который ломался;
- проверки: `scripts/verify-all-local.sh` **EXIT=0**, backend 36/36, `CLIENT_INTERNET_LOCAL_FILE_OK` и `INTERNET_P2P_SIGNAL_INTEGRATION_OK` зелёные.

Сделано 2026-11-30, двенадцатый разрез — **§121 разрез 3, п.5 шаг 4: петля зрителя (интернет важнее LAN)**:

- вся петля активна **только в интернет-комнате**; в LAN зритель по-прежнему читает файл владельца напрямую по HTTP — туннель там не нужен;
- `P2pPageSink` → 5 методов (`signal/put/want/connect/closeChannel`), реализации на обеих платформах + `p2pWant`/`p2pConnect` в движках;
- `playableUrl(source)`: обычный URL → как опубликован; локальный файл в LAN → URL владельца; локальный файл в интернете → `http://127.0.0.1:<port>/pupu-file/<token>` (владелец — свой файл, зритель — `RemoteMediaSource` за вторым токеном того же `LocalMediaServer`); оба плеера зовут её вместо `source.url`;
- зритель поднимается из `onPlaybackState`: кэш `<dataDirectory>/media-cache` (512/256 МБ по §56) + `RemoteMediaSource` + `share()` на loopback; повторный state с тем же `fileId` ничего не пересоздаёт; teardown при смене источника/выходе/`stopPlayback` (revoke + `closeChannel` + очистка кэша);
- `connect` ленивый — из первого `requestRange`, гард по `fileId` даёт ровно один `connect` на источник, дальше только `want`;
- `P2pPageRoutingVerification` расширен: `playableUrlFor` (3 случая), сквозная петля «чтение → connect один раз → want → deliver → байты файла», уход из комнаты;
- проверки: 4 модуля compile = 0, `CLIENT_P2P_PAGE_ROUTING_OK`, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, одиннадцатый разрез — **§121 разрез 3, п.5 шаг 3: мосты страницы на обеих платформах**:

- desktop: `JcefVideoEngine` получил `onP2p`, ветку `P:` в `onQuery` и методы `p2pSignal`/`p2pPut`/`p2pClose` через существующий `eval()` (с его очередью до загрузки страницы); `PlaybackPanel` ставит `controller.p2pPageSink` в `init` и снимает его в `shutdown()`;
- Android: `@JavascriptInterface onP2pJson` в `PlayerBridge`, sink сразу после `addJavascriptInterface`, новый `evalP2p()` на UI-потоке с экранированием через `JSONObject.quote`, снятие sink в `onDestroy()` до уничтожения WebView;
- проверки: `:desktop` и `:android-app` compile = 0, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, десятый разрез — **§121 разрез 3, п.5 шаг 2: маршрутизация `P:` в controller**:

- новый `P2pPageSink` (`signal`/`put`) — тонкая труба host→page; страница по-прежнему ничего не знает про транспорт;
- `RoomClientController.onP2pPageMessage(json)`: `offer/answer/candidate` → `sendP2p*` (в LAN/без сессии — честная «Прямой канал доступен только в интернет-комнате»), `deliver` → `RemoteMediaSource.deliver`, `need` → чтение окна из файла владельца в worker и `put` обратно (окно ≤64 КБ под предел SCTP Chromium), остальное игнорируется;
- состояние канала: `p2pPageSink`, `p2pViewer`, `p2pOwner` (ставится в `startLocalFilePlayback`, сбрасывается при выходе из комнаты); `p2pSignalHandler` назначен по умолчанию и пробрасывает ретранслят в sink;
- новый `P2pPageRoutingVerification` — 7 групп проверок (кэш зрителя, байты файла по смещению, чтение за концом, честная ошибка без интернет-сессии, доставка кандидата, игнор мусора, отключение после выхода);
- проверки: compile 0, `CLIENT_P2P_PAGE_ROUTING_OK`, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, девятый разрез — **§121 разрез 3, п.5 шаг 1: `window.PupuP2P` в странице-плеере**:

- `send()` получил третий префикс `P:` (Android — `AndroidBridge.onP2pJson`, desktop — `cefQuery`);
- модуль `window.PupuP2P`: `supported/connect/signal/want/put/close/state`; зритель создаёт `RTCPeerConnection` + `createDataChannel('pupu')` и шлёт оффер, владелец отвечает, кандидаты идут в обе стороны;
- кадр данных = 4 байта BE offset + payload; строка в канале — JSON-команда (`want` → `need`), `ArrayBuffer` → `deliver(off, b64)`;
- `CoreVerification` += 12 проверок содержимого страницы; JS-блок проходит `node --check`;
- проверки: `:core` compile = 0, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, восьмой разрез — **§121: защита от потери владельца у локального файла**:

- закрыта дыра: `queueNext` пересобирает источник из очереди без `localFile` → чужой `/pupu-file/`-URL в очереди давал источник, который §57 не закрыл бы при уходе настоящего владельца;
- правило на обеих сторонах (`PlaybackRules` + `backend/src/playback.mjs`): публикация локального URL **без дескриптора** → `PLAYBACK_LOCAL_FILE_REQUIRED`; такой URL в **очереди/предложении** → `PLAYBACK_LOCAL_FILE_QUEUE`;
- новый `backend/test/local-file.test.mjs` — 3 теста; в `LocalFileLanIntegration` добавлены проверки обоих отказов; предикатный `waitForState` вместо «первого попавшегося» `playback_state` в тестовой обвязке;
- проверки: `scripts/verify-all-local.sh` **EXIT=0**, backend 36/36.

Сделано 2026-11-30, седьмой разрез — **§121 разрез 3, п.3: клиентская сторона `p2p_*`**:

- `InternetRoomClient` (5 методов отправки) + `InternetRoomSession` (passthrough) — только для интернет-комнат;
- `RoomClientController`: `sendP2pWant/Offer/Answer/Candidate/Closed` — fire-and-forget и молча (ICE-кандидаты не мигают в статусе), честная ошибка «Прямой канал доступен только в интернет-комнате» на LAN; входящие `p2p_*` → новый `P2pSignalHandler` (то, к чему подключится движок WebRTC);
- новый `P2pSignalIntegration` в `verify-network-integration.sh`: сквозной Kotlin → backend → Kotlin — резолв владельца по `p2p_want`, offer/answer/кандидаты в обе стороны, `p2p_closed`, отказ `PARTICIPANT_NOT_FOUND`, отсутствие эха `toInstallationId`;
- проверки: 4 модуля compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (backend 33/33).

Сделано 2026-11-30, шестой разрез — **§121 разрез 3, п.4: кэш зрителя §56 и `RemoteMediaSource`**:

- новый `core/playback/RemoteMedia.kt`: **`MediaCache`** (поканальный кэш на диске, лимит §56 — 512/256 МБ, вытеснение самых старых частей, `clear()` при выходе из комнаты; метки времени монотонные, чтобы LRU не удалял окно, которое читается сейчас) и **`RemoteMediaSource`** (реализует тот же `MediaSource`, что и файл владельца: обслуживает кэш, недостающее запрашивает у владельца и ждёт прихода, таймаут 15 с → честный `IOException`);
- **плееры не меняются**: зритель шарит `RemoteMediaSource` через свой `LocalMediaServer` на `127.0.0.1` и дальше играют прежние DIRECT-пути JavaFX/ExoPlayer с обычным Range/Seek;
- пойман и исправлен зависший прогон: несовпадение `missingRange`/`read` при рваном чанке крутилось в `continue` до дедлайна — теперь дедлайн первым делом в итерации, а расхождение трактуется как промах с повторным запросом;
- новый `RemoteMediaVerification` — 7 проверок (чтение 3 МБ при кэше 512 КБ с вытеснением, seek, конец потока, `missingRange`, поздний ответ владельца, молчащий владелец → `IOException`, `clear()`);
- проверки: `:core` compile = 0, `REMOTE_MEDIA_OK`, `scripts/verify-all-local.sh` — зелёный.

Сделано 2026-11-30, пятый разрез — **§121 разрез 3, п.2: протокол 1.7 + signaling-relay**:

- protocol **1.7** + флаг **`p2p-v1`** (`Protocol.kt`, `protocol.mjs`, features в `hello_ack`, `PROTOCOL.md` — раздел «Прямой канал P2P»);
- relay `p2p_want/offer/answer/candidate/closed` в `hub.mjs`: сервер адресует SDP/ICE нужной стороне, не хранит их и не видит медиа; `p2p_want` резолвится сервером по актуальному `playback_state.source.localFile.fileId` (зритель не может запросить чужой файл); whitelist полей `fileId/sdp/candidate/reason`;
- ошибки relay: `NOT_IN_ROOM`, `SOURCE_REQUIRED`, `BAD_REQUEST`, `PARTICIPANT_NOT_FOUND`;
- новый `backend/test/p2p.test.mjs` — 5 тестов (флаги, резолв владельца, круговой обмен, отказы, посторонний вне комнаты);
- проверки: `scripts/verify-all-local.sh` **EXIT=0**, backend **33/33** (было 28), JVM-верификации и network/recovery зелёные.

Сделано 2026-11-30, четвёртый разрез — **§121 разрез 2: выбор файла в UI (ПК и Android)**, штампы **b22.10.10**:

- общий API `RoomClientController.startLocalFilePlayback(source, name, mime)`: один `LocalMediaServer` на приложение, одна живая шара за раз, `stopPlayback()`/выход из комнаты/`close()` отзывают шару и гасят сервер (§57);
- desktop — кнопка **«Файл…»** рядом с «Играть» (`JFileChooser`, фильтр видео) → `FileMediaSource`; Android — кнопка **«Файл»** (`ACTION_GET_CONTENT video/*`) → новый `ContentUriMediaSource` (чтение из `content://` без копии, `OpenableColumns.SIZE`/`AssetFileDescriptor`, неизвестный размер → честная ошибка вместо висящего плеера);
- честное поведение в интернет-комнате до P2P: предупреждение на обеих платформах «файл пока открывает только владелец — прямой канал в работе»;
- ошибки прав плеера теперь несут свой код (`userFacingError(Throwable)` читает `PlaybackRuleViolation.code`);
- проверки: 4 модуля compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + `LAN_LOCAL_FILE_INTEGRATION_OK`, backend **28/28** + network/recovery);
- **дистрибутивы пересобраны 2026-11-30**: `PupuWatch-0.1.0-Setup.exe` (18:12:09, 60 269 442), `PupuWatch-0.1.0-Portable.zip` (18:11:48, 72 153 685) — `b22.10.10` в `PupuWindow.class`, старого `b22.10.9` нет; `android-app-debug.apk` (18:11:32, 8 267 683, production URL) — `22.10.10` в dex, рядом маркеры `ContentUriMediaSource`, `startLocalFilePlayback`, `pupu-file`.

Сделано 2026-11-30, третий разрез — **master-spec §121 «локальные видео», разрез 1** (протокол + модель + LAN-путь; UI и WebRTC — следующие):

- **находка**: `core/playback/LocalMedia.kt` уже содержал готовый локальный HTTP-сервер `LocalMediaServer` (Range/Seek, `206`/`Content-Range`, `FileMediaSource`, `pickLanAddress()`), но не был подключён нигде и **не работал** — `localFileToken()` требовал полного URL, а сервер отдавал ему путь запроса → всегда 404. Исправлено;
- **protocol 1.6 + флаг `local-file-v1`**: `Protocol.kt`, `backend/src/protocol.mjs`, features в `hello_ack`, `protocol/PROTOCOL.md` (changelog, флаги, новый раздел «Локальный файл»);
- **модель**: `LocalFileShare(fileId, name, sizeBytes, mime)` → необязательное `PlaybackSource.localFile`, валидация `PLAYBACK_LOCAL_FILE_INVALID`, wire encode/decode + `PlaybackWireCodec.decodeLocalFile`;
- **§57**: владелец покинул комнату с локальным файлом → источник **закрывается** (`source = null`), а не становится `ORPHANED` — в Kotlin `PlaybackRoom.ownerLeft` и в JS-зеркале `backend/src/playback.mjs`; claim/`ownerReturned` для локального файла игнорируются;
- **проводка**: `playback_start` несёт `localFile` через `InternetRoomClient`/`InternetRoomSession`/`LanRoomClient`/`LanRoomSession`/`LanRoomHost`/`RoomClientController`;
- **новый тест `LocalFileLanIntegration`** (зарегистрирован в `desktop-build/build.gradle.kts`, `verify-all.sh`, `verify-all-local.sh`): владелец шарит файл 512 КБ+7 → зритель получает дескриптор → полный GET байт-в-байт → `Range` даёт `206` + верный `Content-Range` → открытый диапазон → неизвестный токен `404` → после `revokeAll()` файл не отдаётся → §57: уход владельца закрывает источник;
- проверки: `:core/:client-common` compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (все прежние верификации + `LAN_LOCAL_FILE_INTEGRATION_OK`, backend **28/28**);
- **остаётся в §121**: UI выбора файла (desktop `JFileChooser`, Android `ACTION_GET_CONTENT` + адаптер `content://` → `MediaSource`), P2P-канал для интернет-комнат (WebRTC DataChannel, сигналинг по room WebSocket), кэш зрителя §56 (512 МБ Windows / 256 МБ Android) и очистка при выходе, честное поведение для внешних зрителей, тесты §143.

Сделано 2026-11-30, второй раунд (штампы **b22.10.9**):

- **онлайн-проба YouTube (пункт плана №6) закрыта**: `youtubeExtractionProbe` с share-ссылкой `watch?v=…&list=RD…&start_radio=1` → `YOUTUBE_EXTRACTION_OK best=320x240 progressive=1 subtitles=2`; раньше падал `connection reset` на любом YouTube URL (сетевая блокировка, не регрессия);
- **первый прогон device-тестов на Android-эмуляторе** (AVD `Medium_Phone`): реальные интернет-комнаты через production backend, сценарии плана №4 — обрыв сети 90 с, кнопка «Обновить подключение», сон экрана;
- **найден и исправлен дефект**: при пропаже сети статус показывал **сырую английскую ошибку сервера** `Installation already has a participant in this room` вместо «Переподключение…» (кадр `error` handshake'а из `reenter()` публиковался в `statusText` как есть, а при `CONNECTED` застрявший `error` не очищался). Фикс в `client-common`: кадры `error` игнорируются в `RECONNECTING`, при `CONNECTED` очищается `error` и сбрасывается статус, серверные ошибки локализуются по `code` (`userFacingError` + `SERVER_ERROR_TEXTS`, ~100 кодов) — сырые английские строки больше не доходят до UI ни на одном пути. Protocol/backend не менялись;
- **повторный прогон на b22.10.9**: сеть выкл. 90 с → «Переподключение…», шапка комнаты на месте; сеть вкл. → «Готово», комната и чат живы; «Обновить подключение» → «Соединение проверено · состояние обновлено»; сон экрана 45 с → комната переживает. Пункты плана №4(б)/(д)/(г) подтверждены на эмуляторе;
- проверки: `:core/:client-common/:desktop/:android-app` compile = 0, `testFatJar` пересобран, `scripts/verify-all-local.sh` **EXIT=0** (baseline и после фикса, backend **28/28**);
- штампы → **b22.10.9** (окно ПК, заголовок APK);
- **дистрибутивы пересобраны 2026-11-30**: `PupuWatch-0.1.0-Setup.exe` (13:45:38, 60 262 417) и `PupuWatch-0.1.0-Portable.zip` (13:45:01, 72 145 052) — `b22.10.9` в `PupuWindow.class` упакованного jar, `b22.10.8` нет; `android-app-debug.apk` (13:34:22, 8 265 072, production URL) — `22.10.9` в `classes12.dex`, рядом русские строки новой локализации ошибок.

Сделано 2026-11-30 (штампы **b22.10.8**):

- **устойчивое переподключение — «сон устройства → пересоздание комнаты» закрыт** (запрос пользователя; решение: автоматика + кнопка): три независимые причины, каждая из которых по отдельности рушила комнату после сна — (A) клиент сдавался через 30 с по часам (`ConnectionSupervisor.reconnectFailureAfterMs = 30_000` → первый же `update()` после сна возвращал `FAILED`, цикл выходил, все команды бросали `not connected: FAILED`); (B) сервер отпускал membership через 35 с (`RECONNECT_TIMEOUT_MS`) → `room_resume` навсегда отвечал `PARTICIPANT_NOT_FOUND`; (C) мёртвый сокет не детектировался — сокет утверждал `CONNECTED`, чат/видео просто переставали обновляться. Фикс: восстановление больше не сдаётся (окно `null` = неограниченно, backoff 250 мс → 4 с → 15 с), `reenter()` при отказе resume входит через `room_join` c recovery-capsule и паролем/invite из памяти процесса (participant id берётся из снапшота — backend может вернуть исходную membership), keepalive раз в 10 с (тишина ≥45 с → `abortTransport()` + resume, прикладной `ping` каждые 20 с), серверное окно 35 с → **10 минут** (= grace period), `RoomRegistry.join` забирает свою membership в окне `RECONNECTING` вместо `INSTALLATION_ALREADY_JOINED` (живой сокет той же installation по-прежнему отклоняется), терминальные отказы дают явную причину в статусе («Комната устарела…», «Комната под паролем…») вместо безмолвного `FAILED`;
- **кнопка «Обновить подключение»** (общий `RoomClientController.refreshConnection()`): доказывает живость ping/pong и перечитывает `room_snapshot` + `chat_history` + `playback_request` (+ заявки для админа) **без выхода из комнаты** — это ответ на вторую часть запроса «не хочу перезаходить из-за рассинхрона чата/видео». ПК — в статус-строке (активна, только когда есть комната), Android — кнопка «Обновить» в строке статуса + пункт в меню «Действия»; LAN — `LanRoomSession.refresh()` с тем же ping/pong. Liveness решается по счётчику сообщений, а не по времени: сравнение «≤» по метке времени давало ложный «связь мертва», когда ответ приходил в ту же миллисекунду (поймано интеграционным тестом); после автоматического восстановления статус возвращается на «Готово» («Переподключение…» больше не залипает);
- документация: `protocol/PROTOCOL.md` (раздел «Переподключение»: окно 10 минут, фолбэк-вход по capsule, забирание membership, живучесть, кнопка) и `docs/ARCHITECTURE.md` (окна grace/reconnect совпадают намеренно); `docs/CHANGES.md` — «Изменение 2026-11-30»;
- проверки: `:core/:client-common/:desktop/:android-app` compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + backend **28/28** + network/recovery), `testFatJar` пересобран; `CoreVerification` += (окно восстановления не истекает ни через 30 с, ни через час; конечное окно доступно тесту; backoff 250/4000/15000 мс), `NetworkIntegration` += (проверка `refresh()` на живом соединении + второй внезапный обрыв возобновляет ту же membership), новый backend-тест забирания membership в `room-websocket.test.mjs`;
- штампы → **b22.10.8** (окно ПК, заголовок APK);
- **дистрибутивы пересобраны 2026-11-30**: `PupuWatch-0.1.0-Setup.exe` (12:16:00, 56 672 068) и `PupuWatch-0.1.0-Portable.zip` (12:15:38, 73 156 175) — штамп `b22.10.8` подтверждён по байтам в `PupuWindow.class` (input-jar и jar внутри portable), старого `b22.10.7` нет, portable-папка `dist/windows/PupuWatch-0.1.0-Portable/` заменена свежей распаковкой (jar 12:15:20); `android-app-debug.apk` (12:15:04, 8 265 072, production URL) — `22.10.8` в `classes12.dex`, рядом подтверждены маркеры новой кнопки (`refreshButton`, строка «Обновить подключение») и статуса «Соединение проверено»; в jar подтверждено, что метод `refresh` на месте, а отладочного вывода из этой итерации не осталось;
- **production backend redeployed**: Layero deploy `73569aba-521f-4f84-8f88-a5ff60537c13` (`edge_ready: true`), `https://pupu-watch.layero.app/health` → `{"ok":true, "protocol":{"major":1,"minor":5}}` — серверная половина фикса (10-минутное окно reconnect + забирание membership) на проде.

Сделано 2026-11-29 (второй раунд, штампы **b22.10.7**):

- **тёмная тема по умолчанию**: ПК — FlatLaf Dark 3.8 (`com.formdev:flatlaf`, автобандлится fatJar) ставится до построения всех компонентов → тёмные виджеты, диалоги, файловый выбор, списки без точечной покраски; центральная палитра `desktop/Theme.kt` (`Ui`), статус-цвета/подсказки перекрашены под тёмный фон. Android — манифест `Theme.Material.Light.NoActionBar → Theme.Material.NoActionBar` (тема в APK подтверждена через aapt2: `@0x0103022e` = `Theme_Material_NoActionBar`), палитра `android-app/Theme.kt`, выровнены 7 светлых литералов (в т.ч. `#DDEEFF` → тёмное выделение строк); master-spec §82 выполнен, светлый режим (§83) — следующий шаг;
- **фикс «иногда при включении звук есть, а видео не двигается, пока не передвинешь время»** — 4 уровня: страница плеера всегда пишет `currentTime` на старте (без этого Chromium не планировал первый кадр), самовосстановление при отсутствии кадров >4 с (до 3 мягких пересинков), GOP транскода закреплён на 2 с (был неопределён, замерен 4.267 с), перемотка внутри буфера больше не перезапускает транскод (мгновенный `currentTime` вместо чёрного экрана); плюс усиленные нуджи поверхностей JFXPanel/CEF/PlayerView при смене карточки;
- **плеер отзывчивее**: слайдер в миллисекундах (был шаг до 3.6 с), живой предпросмотр при перетаскивании на обеих платформах, тики 400/500 → 250/300 мс, экстраполяция веб-позиции между push'ами, время/субтитры по цели во время драга, синхрон-команды не дёргают видео во время скраба, публикации состояния схлопываются в один рендер на 60 мс;
- проверки: `:core/:desktop/:android-app` compile = 0, `verify-all-local.sh` **EXIT=0** (backend 27/27, `CoreVerification` += `-g 60`), E2E на репро-стойке: воспроизведение 0→20.041 с без ошибок, seek внутри буфера без рестарта транскода, ключевые кадры ровно каждые 2.000 с; смоук-запуск с FlatLaf + скриншот тёмного UI;
- **дистрибутивы пересобраны**: Setup.exe (10:45:28) / Portable.zip (10:45:04) — `b22.10.7` в обоих jar, старого `b22.10.6` нет, portable-папка = свежая распаковка; APK (10:46:56, production URL) — `22.10.7` в `classes12.dex`; попутно: упаковка сперва упала из-за двух запущенных PupuWatch.exe из устанавливаемой папки (убиты, каталог очищен, повтор успешен).

Сделано 2026-11-29:

- **fix YouTube «playback on other websites has been disabled» (продолжение жалобы b22.10.5, ПК)**: корень — share-ссылки вида `watch?v=…&list=RD…&start_radio=1` (типично для «Поделиться» из плейлиста/радио) ломали извлечение: YouTube отдаёт mixlist-страницу, NewPipe не находит потоков → нет ни mediaUrl, ни hls → embed-фолбэк с ошибкой запрета встраивания. Фикс: `YouTubeStreamResolver.videoIdOf()` канонизирует любой watch-формат (`?v=`, `youtu.be`, `/shorts/`, `/embed/`, `/live/`, `/v/`) до голого id перед извлечением; protocol/backend не меняются;
- **fix «Не удалось буферизовать видео: failed to execute appendBuffer on SourceBuffer» (ПК, транскод)**: master YouTube демуксирован — варианты `#EXT-X-STREAM-INF` видео-only, аудио в `#EXT-X-MEDIA` (GROUP-ID 233/234); `HlsPlaylist.parseVariants` игнорировал аудио-группы → ffmpeg получал видео-only URL → WebM без opus → Chromium отвергал инициализацию (`CHUNK_DEMUXER_ERROR_APPEND_FAILED: Initialization segment misses expected opus track`), MediaSource умирал, следующий `appendBuffer` кидал «SourceBuffer has been removed». Фикс: `Variant.audioUrl` (парсинг master в два прохода), `WebmTranscoder` с двумя входами ffmpeg (`-i video -i audio -map 0:v:0 -map 1:a:0`, входные опции повторяются на каждый вход), `HlsRelay.serve` пробрасывает аудио-URL; muxed-плейлисты (RuTube/VK) остались одновходовыми;
- воспроизведение проверено на репро-стойке (реальная страница из jar + форсированная транскод-ветка CEF) с локальным демуксированным фикстуром: 20.041с из 20.041 целиком, буфер одним диапазоном, ноль `video:error`, opus декодируется; ffmpeg на выходе даёт vp8+opus (ffprobe);
- проверки: `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + backend **27/27** + network/recovery), `CoreVerification` дополнен (демуксированный master, двухвходовые аргументы ffmpeg), новый `YouTubeUrlVerification` (11 проверок канонизации) включён в `verify-all.sh`/`verify-all-local.sh`/`runVerification`;
- онлайн-проба YouTube (`youtubeExtractionProbe` с `&list=`-URL) сейчас падает с `connection reset` на **любом** YouTube URL — сетевая блокировка на время сборки; офлайн-проверки прошли, онлайн-повтор при восстановлении сети;
- штампы → **b22.10.6** (окно ПК, заголовок APK);
- **дистрибутивы пересобраны 2026-11-29**: `PupuWatch-0.1.0-Setup.exe` (02:13:40) и `PupuWatch-0.1.0-Portable.zip` (02:13:08) — штамп `b22.10.6` подтверждён в обоих jar (input + portable), старого `b22.10.5` нет, portable-папка = свежая распаковка; `android-app-debug.apk` (02:16:21, production URL) — `22.10.6` в `classes12.dex`.

Сделано 2026-11-28:

- **fix «кино на ПК сломало просмотр»**: корень — режим «кино» переносил видеокарточку (с нативными peers JavaFX/CEF) в другую панель и подменял `contentPane`; цикл `removeNotify`/`addNotify` убивал нативные поверхности → серый экран и в «кино», и после выхода. Фикс: «кино» ничего не переносит, а только прячет окружение плеера (`nav`, `status`, заголовок комнаты, участники, чат, контролы) и разворачивает окно; видеокарточка остаётся на месте, нативные peers не трогаются. Безопасность прятания проверена лейаут-тестом на JDK 17 (`BorderLayout.getChild` и `BasicSplitPaneUI.layoutContainer` пропускают невидимые компоненты);
- **fix YouTube «playback on other websites has been disabled»**: ошибка жила в embed-фолбэке. (а) desktop: добавлен `JcefVideoEngine.loadHls` — если извлечение не дало progressive-стрима (но дало `hlsUrl`) либо JavaFX не смог открыть MP4, видео играет через HLS-адаптер страницы (`hls.js` + локальный прокси) вместо embed; allowlist `StreamResolver` дополнен `googlevideo.com` (манифесты и сегменты CDN YouTube), `refererFor` для него возвращает `null`; (б) Android: добавлен модуль `media3-exoplayer-hls` — без него `media3-exoplayer` не умеет `.m3u8` (`HlsMediaSource` грузится через `Class.forName` и отсутствует в ярнике), поэтому YouTube без progressive и прямые HLS-ссылки падали в нативном плеере и уходили в embed; плюс `handleNativePlaybackError` ретраит извлечённый `hlsUrl` (один раз) до embed-фолбэка;
- проверки: `:desktop/:core/:android-app` compile = 0, `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + backend **27/27** + network/recovery), `CoreVerification` дополнен проверками allowlist/referer для googlevideo;
- штампы → **b22.10.5** (окно ПК, заголовок APK);
- попутно: `desktop-build/build.gradle.kts` (проект верификационного fat-jar) получил `jitpack.io` — без него `testFatJar` не собирался из-за NewPipeExtractor;
- **дистрибутивы пересобраны 2026-11-28**: `PupuWatch-0.1.0-Setup.exe` (5:16:43) и `PupuWatch-0.1.0-Portable.zip` (5:16:19) — штамп `b22.10.5` подтверждён в обоих jar (input + portable), portable-папка = свежая распаковка; `android-app-debug.apk` (8:18:23, production URL) — `22.10.5` в `classes12.dex`; `youtubeExtractionProbe` → `YOUTUBE_EXTRACTION_OK`; первая попытка упаковки упала на залокированном старом app-image (`jpackage … already exists`) — остатки удалены вручную, повтор успешен.

Сделано 2026-11-27:

- **fix 2026-11-27 «просмотр ломается при отправке сообщений»** — первопричина найдена и исправлена на обеих платформах: разность часов клиент↔сервер пересчитывалась на каждом рендере (`PlaybackPanel.render`, `MainActivity.renderPlayback`), из-за чего `elapsed` в экстраполяции сворачивался в константу `serverTimeMs - anchorAtMs` и позиция замирала на последнем `playback_state`; через 1.5 с реального воспроизведения расхождение превышало порог, и любое обновление UI (отправка/приём сообщения в чат → `publish` → `render` → `syncMedia`/`syncNative`) делало seek назад. Фикс: сдвиг часов считается один раз — в момент прихода нового состояния воспроизведения (идентичность `PlaybackState`), а не на рендере;
- проверки: `:desktop:compileKotlin` = 0, `:android-app:compileDebugKotlin` = 0, `scripts/verify-all-local.sh` **EXIT=0** (все JVM-верификации + backend **27/27** + network/recovery);
- штампы → **b22.10.4** (окно ПК, заголовок APK);
- дистрибутивы пересобраны 2026-11-27: `PupuWatch-0.1.0-Setup.exe` (19:01) и `PupuWatch-0.1.0-Portable.zip` (19:00) — в jar подтверждён `b22.10.4`, portable-папка заменена свежей распаковкой; `android-app-debug.apk` (20:06, production URL) — в dex подтверждён `22.10.4`; повторный `verify-all-local.sh` — EXIT=0;
- попутно исправлен `scripts/package-windows.ps1` (диапазон `1..0` в PowerShell передавал gradle-у его же путь как задачу — сборка падала на первом же шаге).

Следующие шаги:

1. ~~пересобрать дистрибутивы Windows (`Setup.exe`/`Portable.zip`) и Android APK со штампом `b22.10.4`~~ — **ВЫПОЛНЕНО 2026-11-27**;
2. ~~починить «кино» на ПК (серый экран) и YouTube «playback on other websites has been disabled»~~ — **ВЫПОЛНЕНО 2026-11-28**; дистрибутивы пересобраны со штампом **b22.10.5** (факты в блоке «Сделано 2026-11-28»);
3. ~~две жалобы b22.10.5: embed-ошибка на share-ссылках с `&list=` и «Не удалось буферизовать видео: appendBuffer»~~ — **ВЫПОЛНЕНО 2026-11-29**; дистрибутивы пересобраны со штампом **b22.10.6** (факты в блоке «Сделано 2026-11-29»);
4. device-тест сборки **b22.10.14** — приоритет на то, что чинили последним (обновлена 2026-12-01: разрезы 2–3 §122 — транспорт кадров и захват):
   - **скорость/громкость**: на ПК смена скорости больше не дёргает видео, слайдер громкости реагирует сразу при перетаскивании (а не при отпускании); на Android громкость не подвисает и не прыгает ступенями;
   - **локальный файл в интернет-комнате**: владелец **и зритель** играют файл, первый кадр идёт сразу, без «слайдшоу» и без предупреждения «только для владельца»;
   - **переподключение** (закрыто на эмуляторе, остаётся на реальных устройствах): обрыв сети 1–2 минуты → «Переподключение…» → «Готово», комната и чат живы; кнопка «Обновить подключение» → «Соединение проверено · состояние обновлено»; сон устройства 1–5 минут; комната с паролем/закрытая;
   - **старые пункты**: тёмная тема на обеих платформах, «кино» F11/Esc не сереет, share-ссылка `&list=` играет, чат не отматывает видео назад.
   - **веб-источник (новое в b22.10.14, §122 выполнен целиком)**: кнопка **«Открыть сайт»** (ПК) / **«Сайт»** (Android) открывает страницу у владельца (второй браузер/WebView, страница-плеера не умирает), зритель **видит кадры** с полосой живого URL (разрез 4), в LAN — честное «Веб-источник показывается только в интернет-комнате»; чекбокс **«Маскировать ввод»/«Маска»** закрашивает пароли и платёжные поля в уходящем кадре (§62, живой тест `MASKED_OK`); статусы без ошибок рендера;
   Свежесть сборки — штамп `b22.10.14` в заголовке окна ПК и `22.10.14` в APK; production-бэкенд уже на протоколе **1.8** (деплой `ce44a14d`), redeploy не нужен;
5. device-ретест **b22.10.7** (сборка теперь `b22.10.14`): (а) тёмная тема — ПК (окно, диалоги, файловый выбор) и Android (интерфейс, диалоги); (б) плеер — живая перемотка слайдером, время без «шагов»; (в) баг «звук есть, видео стоит» не воспроизводится — старт видео, перемотка, смена качества; (г) «кино» не сереет (F11/Esc), share-ссылка `&list=` играет без embed-ошибки, переключение видео — без «Не удалось буферизовать видео», чат не отматывает видео назад;
6. ~~онлайн-проба `youtubeExtractionProbe` с `&list=`-URL~~ — **ВЫПОЛНЕНО 2026-11-30**: `YOUTUBE_EXTRACTION_OK best=320x240 progressive=1 subtitles=2`;
7. закрыть накопленные device-контрольные пункты: матрицы чата (§117), общий просмотр (§118), §119-инкремент (субтитры/громкость/F11), этап 6.1 (нативный YouTube + фоновая работа Android);
8. после device-подтверждений — зафиксировать итоги в этом файле и в `docs/CHECKPOINT.md`;
9. **основная линия — master-spec §135 «Второй крупный рубеж»** (решение пользователя 2026-11-30): локальные видео (§121) → веб-источник (§122) → screen share (§123) → несколько источников и плитка (§124) → индивидуальный звук → адаптивная нагрузка. Строгое ограничение: **backend только связывает участников**, байты файлов идут напрямую между клиентами (LAN — по своему TCP, интернет — прямым P2P-каналом, сигналинг по существующему room WebSocket), см. `docs/CHANGES.md` и `docs/ARCHITECTURE.md` §11.
   - **§121 локальные видео — код и автотесты ГОТОВЫ** (разрезы 1–3 + п.5 целиком + п.6 + §143 «плохой интернет»/«переподключение»); протокол `1.7`/`1.8` с флагами `local-file-v1`, `p2p-v1`; production-бэкенд задеплоен на **1.8** — дескриптор доезжает; предупреждение «только для владельца» снято (п.7 закрыт). Остаётся **живой смоук на двух клиентах**: зрителю в интернет-комнате должно играть, без «слайдшоу». Детали — `docs/LOCAL-FILE-P2P.md`;
   - **следующий блок — §122 «Этап 7 — веб-источник»** (§58–§62), план в **`docs/WEB-SOURCE-PLAN.md`**, **разрез 1 ВЫПОЛНЕН** (protocol 1.8, `render: MEDIA|PAGE`, флаг `web-source-v1`, relay по `source.id`) и **разрез 2 «транспорт кадров» ВЫПОЛНЕН 2026-12-01** (`PageFrames.kt`: формат кадра с фрагментацией, `PageFramePump` fps/ack, `PageFrameInbox`; страница — режим/очередь/`pageMode`/`pageSend`/`frame`; контроллер — зритель `startPageViewer` и владелец `pageFrameReady`/`configurePageStream`/`publishPageState`; верификация `PAGE_FRAME_STREAM_OK` со сквозным прогоном «владелец → байты → зритель»; `verify-all-local.sh` EXIT=0, backend 40/40) и **разрез 3 «захват» ВЫПОЛНЕН 2026-12-01, штампы b22.10.14** (второй off-screen браузер сайта на обеих платформах, цикл захвата с гейтом `pageFrameDue`, живой замер: 1266×683, 4,9 к/с, JPEG ~48 КБ ≈ 0,38 Мбит/с; ключевые факты: `createScreenshot` работает только в OSR и принимает `nativeResolution`, JOGL на JDK 16+ требует `--add-exports=java.desktop/sun.awt=ALL-UNNAMED` — флаг во всех точках запуска) и **разрез 4 «UI» ВЫПОЛНЕН 2026-12-01** (кадры рисуются у зрителя на обеих платформах, полосы состояния с живым URL у владельца и зрителя, честное сообщение для LAN, кнопка «Открыть сайт») и **разрез 5 «§62» ВЫПОЛНЕН 2026-12-01** (маскирование чувствительных полей в уходящем кадре как переключаемая опция по умолчанию — решение пользователя; живой тест `MASKED_OK`, 2 прямоугольника, поток 5,0 к/с) — **§122 «веб-источник» выполнен полностью**. **Решение принято 2026-11-30: зритель видит страницу кадрами по прямому P2P-каналу** (а не синхронизацией URL) — так выполняется требование §59 о «визуальных изменениях», канал уже построен в §121, и тот же транспорт пойдёт в §135 screen share. Главный риск снят: JCEF 146 имеет `CefBrowser.createScreenshot → CompletableFuture<BufferedImage>` (скриншот страницы, не экрана — §59 соблюдается по построению). Живой визуальный тест двух клиентов и замер Android-захвата отложены вместе с device-тестами; открытые вопросы (несколько зрителей страницы, LAN-путь) — в конце `docs/WEB-SOURCE-PLAN.md`. **Следующий код — §123/§66: разрезы 1–3 и 5 + мульти-peer'ы + **звук 6а и 6б-Windows ВЫПОЛНЕНЫ 2026-12-01**, **§66 звук выполнен целиком (6а/6б/6в)**; «много зрителей» замкнуто и на Kotlin-стороне (секция `twoViewers` → `SCREEN_SHARE_STREAM_OK`). **Следующий код — §124 «multi-view» (основная линия §135)**: план создан — **`docs/MULTI-VIEW-PLAN.md`** (7 разрезов: модель/протокол → динамические каналы → мульти-памп → плитка desktop → плитка Android → индивидуальный звук §38–40 → приоритет/деградация §41–43; решения по совместимости `playback_state` и видео-плиткам зафиксированы); начинать с разреза 1. device-тесты `b22.10.14` — по указанию; порядок и оценки в `docs/SCREEN-SHARE-PLAN.md`; device-тесты `b22.10.14` (пункты 4–5 выше);
   - **открытые вопросы §122**: (а) ~~как зритель получает «визуальные изменения»~~ — **ЗАКРЫТО 2026-11-30**: кадры по прямому P2P-каналу (решение пользователя); (б) что считать «чувствительным вводом» и как это фильтровать (§62) — **открыто, выбрать до разреза 5**, но не блокирует 2–4; (в) права: `WEB_SOURCE` уже есть в перечислении прав;
10. опционально (master-spec §83): светлый режим и настройка темы — палитры `Ui` на обеих платформах уже к этому готовы.

## Этап 0 — фундамент

**Статус: завершён по критерию master-spec.**

Работают и автоматически проверяются: installation/session identity, server-authoritative комнаты, права, lifecycle/grace period, WebSocket backend, автоматический internet resume, защищённый LAN transport, LAN discovery, автоматическая LAN host migration, постоянное локальное хранение и Kotlin/Node conformance.

## Этап 1 — комнаты

**Статус: в работе; основная логика, Windows shell и Android shell (APK собран) реализованы и platform-verified на исходниках. Остаются device/emulator-тесты и production Layero deploy.**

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
- protocol `1.3`;
- encrypted client-carried room recovery после полного backend restart/cold start;
- локальное хранение recovery capsule и автоматическая передача в join/resume.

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

Debug APK собран и platform-verified: `android-app/build/outputs/apk/debug/android-app-debug.apk` (~1.2 МБ) на Android SDK platform-37.2 + build-tools 37.0.0, Gradle 9.6.1, AGP 9.4.0. Исправлен manifest-merge конфликт `usesCleartextTraffic` (`tools:replace` в debug manifest).

Сборочная среда Android обновлена 2026-10-15: Android Studio (`F:\Android\Android Studio`) и Android SDK (`F:\Android\Sdk`) доступны в среде; `local.properties` указывает `sdk.dir=F:\Android\Sdk`; `gradlew :android-app:assembleDebug` проходит локально с `ANDROID_HOME=F:\Android\Sdk`.

**Live device-тест 2026-10-15:** телефон (Android APK) и ПК (Windows) одновременно вошли в одну интернет-комнату через production backend — сценарий готовности этапа 1 «Windows и Android устойчиво создают комнаты и подключаются друг к другу» подтверждён на реальных устройствах (пока матрица Windows↔Windows и Android↔Android на устройствах не прогонялась).

**Android UX-полировка 2026-10-15:** по жалобе с device-теста (кнопки действий занимали почти весь экран, инфо о комнате — мелкое поле) layout переработан: заметная карточка комнаты сверху, контекстные primary-кнопки (Создать/Войти/Меню или Приглашение/Ссылка/Меню), остальные действия в overflow-диалоге «Действия», действия над участником — в диалоге «⋯». Пересборка APK выполнена; повторная device-проверка ожидается от пользователя.

Для target SDK 37 предусмотрено runtime-разрешение `ACCESS_LOCAL_NETWORK`; multicast lock остаётся отдельным системным требованием Android.

## Этап 2 — чат

**Статус: реализован в общем коде (internet + LAN), UI обеих платформ закрыт, автоматические тесты зелёные; остаются device-тесты матриц.**

Реализовано и проверено:

- текстовые сообщения с автором и временем (§72);
- системные сообщения: создание комнаты, вход, выход, kick/ban;
- изображения по http(s)-URL и `data:image/...` (ограничения master-spec §75 — только изображения);
- server-side история: ring buffer 200 сообщений, `chat_history` автоматически после create/join/admission/resume и по запросу — переподключение сохраняет ленту (§117 «переподключение»);
- права `CHAT` / `SEND_IMAGES` (владелец bypass), ошибки `CHAT_REQUIRED`, `SEND_IMAGES_REQUIRED`, `CHAT_IMAGE_INVALID`;
- protocol `1.4`, feature flag `chat-v1`;
- UI: лента чата + ввод в Windows shell (третья колонка) и Android shell (секция «Чат»);
- отправка изображений из файлов (§73): Windows — файловый диалог с множественным выбором + вставка из буфера `Ctrl+V`; Android — системный пикер `ACTION_GET_CONTENT` с множественным выбором (галерея/файлы); слишком большие картинки масштабируются/пережимаются до лимита 180000 символов;
- показ изображений в ленте на обеих платформах (data-URI декодируется локально с уменьшением, http(s) на Windows грузится в фоне);
- тесты: `backend/test/chat.test.mjs` 6/6, `ChatLanIntegration`, `ChatInternetIntegration` — плюс полный прогон backend и всех verification mains (см. ниже).

Остаются для завершения этапа 2:

- device-тесты чата: Windows ↔ Windows, Windows ↔ Android, Android ↔ Android (§117 «Готовность»);
- проверка отправки/показа изображений на реальных устройствах.

Известные ограничения (зафиксированы в `protocol/PROTOCOL.md`): история чата хранится вне `RoomState` и теряется при cold restart backend / смене LAN transport-host; на LAN нет системного сообщения о создании комнаты.

## Этап 3 — воспроизведение и синхронизация

**Статус: реализован в общем коде (internet + LAN) для первого сервиса — прямые MP4/WebM-ссылки; UI обеих платформ закрыт; автоматические тесты зелёные; остаются device-тесты готовности (§118).**

Реализовано и проверено (2026-10-15):

- единый authoritative источник на комнату (упрощение этапа против §47 multi-view, снимается в этапе 5): `playback/Playback.kt` в Kotlin core и зеркало `playback.mjs` на backend;
- protocol `1.5`, feature flag `playback-v1`; wire-типы `playback_start/stop/command/claim/transfer/queue_add/queue_remove/queue_move/queue_next/suggest/suggestion_action/request` и `playback_state` (подробно — `protocol/PROTOCOL.md`, раздел «Воспроизведение»);
- права: `SERVICE_VIDEO` на старт (владелец комнаты bypass), управление — владелец источника, `ADD_TO_QUEUE`/`SUGGEST_CONTENT` на очередь/предложения; orphaned при уходе/отключении/кике владельца, claim first-wins, возврат владельца → ACTIVE;
- синхронизация позиции: authoritative `positionMs + anchorAtMs + rate`, клиенты экстраполируют от `serverTimeMs` и корректируют дрейф >1500 мс seek-ом (фикс 2026-11-27: разность часов считается один раз — в момент прихода `playback_state`, а не на каждом рендере, иначе экстраполяция замирала и любое обновление UI, включая отправку сообщения в чат, уводило видео назад);
- очередь (до 100) с next/remove/move и предложения (до 50) с play_now/play_next/enqueue/reject;
- UI Windows: `PlaybackPanel` (OpenJFX `javafx-media`) — плеер, play/pause/seek/скорость, очередь, предложения, claim; UI Android: `VideoView` + свои контролы, списки очереди/предложений с выбором тапом;
- тесты: `backend/test/playback.test.mjs` 8/8, `PlaybackLanIntegration`, `PlaybackInternetIntegration` — плюс полный прогон (см. ниже); попутно исправлены два race persist recovery-capsule (`publish` до listener, двойной save в `leave()`), из-за которых recovery-тест падал нестабильно.

Остаются для завершения этапа 3 (§118 «Готовность»):

- device-тесты: Windows ↔ Windows, Windows ↔ Android, Android ↔ Android — общий просмотр прямой ссылки с синхронизацией play/pause/seek;
- восстановление источника после cold restart backend / смене LAN host (осознанно вне Stage 3: playback-state вне RoomState).

Известные ограничения: только прямые http(s)-ссылки (YouTube/RuTube/локальные файлы — этап 4+); backend не тикает очередь автоматически — инициатива `queue_next` на клиенте-владельце.

## Этап 4 — YouTube и веб-источники

**Статус: реализован (2026-10-16) для YouTube на обеих платформах и для RuTube/VK на desktop; UI перекомпонован так, что плеер стал главным элементом экрана.**

Реализовано и проверено:

- клиентский детект провайдера по host URL: `PlaybackProviders.detect` в Kotlin core (DIRECT/YOUTUBE/RUTUBE/VK), проверки в `CORE_VERIFICATION_OK`; protocol/backend не менялись (этап 4 — только плеерная сторона);
- desktop: встроенный браузерный движок JCEF (embedded Chromium, `me.friwi:jcefmaven:146.0.10`) — страница источника и видео воспроизводятся прямо внутри окна приложения (как в Rave), без привязки к установленному Edge; нативы JCEF скачиваются один раз при первом запуске в `~/.pupu-watch/jcef-bundle`, управление реальным `<video>` страницы (play/pause/seek/rate/state) через CEF message router (`window.cefQuery`) с ожиданием появления элемента (до 90 с); JavaFX WebView отклонён (нет MSE, IFrame API ошибка 153), yt-dlp отклонён (нет progressive-форматов), внешний Edge-мост через CDP заменён по запросу (2026-10-16);
- desktop UI: `PlaybackPanel` с абстракцией движков (JavaFX Media для прямых ссылок, встроенный JCEF-браузер для веб-провайдеров — компонент страницы размещается в том же окне), CardLayout с пустым состоянием «Ссылка не задана…»; RoomPanel перекомпонован — видео сверху во всю ширину (JSplitPane), участники/заявки справа, чат снизу;
- Android: YouTube во встроенном WebView через IFrame Player API (JavascriptInterface bridge, синхронизация play/pause/seek/rate по таймеру); RuTube/VK — ручной режим (страница во WebView без синхронизации; с 2026-10-16 заменено синхронными embed-адаптерами этапа 5 — см. ниже); прямые ссылки — прежний `VideoView`;
- валидация на реальном видео подтвердила все команды движка (JCEF: MSE подтверждён, play/pause/seek/rate на «Me at the zoo» — `JCEF_ENGINE_PROBE_OK`); `scripts/verify-all-local.sh` зелёный (EXIT=0), fatJar и debug APK (production URL) собраны.

Ограничения: первый запуск веб-видео на desktop скачивает нативы JCEF (~100 МБ, один раз); VK desktop может не отдавать `<video>` в DOM; device-тесты этапа 4 ещё не выполнялись.

## Этап 5 — дополнительные сервисы (RuTube/VK адаптеры)

**Статус: реализован (2026-10-16) синхронный embed-плеер RuTube и VK на обеих платформах; protocol/backend не менялись; остаются device-тесты и проверка на сетях без ограничений CDN.**

Реализовано:

- Kotlin core `PlaybackProviders`: `videoRef(url)` (извлечение ID ролика YouTube/RuTube/VK) и `embedUrl(url)` (каноническая embed-страница: RuTube `https://rutube.ru/play/embed/{id}`, VK `https://vk.com/video_ext.php?oid={oid}&id={id}`, знак VK-oid сохраняется); проверки в `CoreVerification` (`CORE_VERIFICATION_OK`);
- desktop: RUTUBE/VK открываются embed-страницей во встроенном JCEF с прежним DOM-управлением `<video>` (play/pause/seek/rate/state); если embed-страница за 90 с не отдала `<video>` — один fallback на исходную страницу видео, затем «ручной режим» (`JcefVideoEngine.load(fallbackUrl=…)`); `PlaybackPanel` для embed открывает canonical embed URL;
- Android: RUTUBE/VK — embed-страница в том же WebView, синхронизация play/pause/seek/rate через `document.querySelector('video')` (`syncEmbedPlayer`), позиция/длительность — poll `EMBED_STATE_JS` через `YoutubeBridge`, seek слайдером работает для embed; если `<video>` не появился за 12 с — `ensureEmbedVideoFound` открывает исходную страницу (ручной режим); метки провайдера `· rutube` / `· vk`;
- прогоны: `verify-all-local.sh` EXIT=0 (все JVM-верификации + backend 26/26), fatJar и debug APK (production URL) собраны.

Известные ограничения: live-проба embed RuTube с машины разработки получила стаб CDN «Видео временно недоступно… INTEXCP_PRMCDN_RB_WEB» (`<video>` не создаётся) — отсюда fallback на страницу видео; VK embed (`video_ext.php`) в live-пробе на этой машине не проверялся (нет доступного публичного ролика); device-тесты матриц RuTube/VK не выполнялись.

## Этап 6 — единый плеер («по-рave-ному»), починки C, Google Drive, UX входа

**Статус: реализован (2026-10-16) по фидбеку device-тестов этапа 5; protocol/backend не менялись; остаются device-тесты плеера и UX входа.**

Реализовано:

- **`core/playback/PupuPlayerPage.kt`** — одна HTML-страница-плеер для обеих платформ с единым JS-API `window.PupuPlayer` (`load(spec)` / `commands(playing,posSec,rate)` / `seek(sec)` / `clear()`), состояние пушится в хост каждые 500 мс (`{hasVideo,paused,pos,dur,rate,error,loading}`); адаптеры: YouTube — официальный IFrame API; RuTube — официальный постMessage-протокол [RutubePlayerJSAPI](https://github.com/rutube/RutubePlayerJSAPI) (`player:play/pause/setCurrentTime{time}` → iframe, входящие `player:ready/changeState/currentTime/durationChange/error`, старт через `?bmstart=`); VK — официальный `VK.VideoPlayer(iframeElement)` (`vk.com/js/api/videoplayer.js`), embed с `&js_api=1` обязателел (проверено по исходнику их API), события `inited/started/resumed/paused/timeupdate/seeked/ended/error`; без VK API — control-less режим с локальной экстраполяцией;
- desktop `JcefVideoEngine` переписан: браузер создаётся **один раз** и живёт поверх всех переключений (переключение = `PupuPlayer.load`, без пересоздания страницы), state приходит push'ем через message router (`S:`/`E:`), блокирующие 90 с и fallback-на-страницу удалены — фикс «иногда не переключается / само возвращает предыдущее»; страница отдаётся loopback HTTP-сервером JDK `HttpServer` (JCEF 146 не имеет `loadHTML`);
- Android: один WebView под страницу-плеер, переключения через `PupuPlayer.load`; **блокировка ухода в приложение VK**: `shouldOverrideUrlLoading` не пропускает главный фрейм и любые не-http/https схемы (`intent://`, `vkvideo://`, App Links) — фикс «переносит в приложение VK»; старые ветки (`loadEmbedPlayback`/`ensureEmbedVideoFound`/`EMBED_STATE_JS`/DOM-мост) удалены;
- Google Drive: `PlaybackProviders.directUrl` — `/file/d/{id}/view`, `/open?id=` и `drive.usercontent.google.com/download` → `https://drive.usercontent.google.com/download?id={id}&export=download&confirm=t` (fix 16.10: `confirm=t` минует HTML-интерстишл Drive для файлов >100 МБ), воспроизводится нативным плеером на обеих платформах;
- UX входа: desktop — крупный кликабельный «Код: XXXXX-XXXXX» (клик = копирование), диалог «Код (AAAAA-BBBBB) или ссылка»; Android — кликабельная строка кода в карточке комнаты (тап = копирование с Toast), уточнённые hint'ы;
- проверки: `CoreVerification` — directUrl/Drive и содержимое страницы плеера; `scripts/verify-all-local.sh` EXIT=0 (все JVM-верификации + backend 26/26); собраны fatJar, debug APK (production URL) и Windows-пакет `dist/windows` (16.10, 19:36);
- **fix 17.10 — «вечно Загрузка видео…» (два корня, оба закрыты)**: (1) JCEF молча игнорировал `loadURL()`, вызванный после создания браузера на `about:blank`, пока нативное окно не отрисовано — `ensureStarted()` теперь создаёт браузер сразу на URL страницы-плеера (`createBrowser(ensurePageUrl(), false, false)`), навигация происходит при создании, когда CEF всегда её выполняет (диагностика доказала root cause: `onLoadEnd code=200`, `pageLoaded=true`, `pending=0`, затем удалена); поздние перезагрузки переиздаются с EDT после показа карточки BROWSER (`onCardShown` + retry `navRetryTimer`); (2) существующий процесс PupuWatch.exe держал общий `~/.pupu-watch/jcef-cache` («Opening in existing browser session» → новый клиент молча присоединялся к чужому процессу, message router не видел запросов) — кэш изолируется per-PID (`jcef-cache-{pid}` + `sweepStaleCaches`);
- пересобраны после fix: fatJar (BUILD_OK), Windows-пакет (`dist/windows/…`, 17.10) и `android-app-debug.apk` (17.10); `verify-all-local.sh` EXIT=0 (все JVM-верификации + backend 26/26).
- **fix 20.10 — пауза/отмотка и размер/положение плеера (device-фидбек, 4 жалобы)**: (1) `play`/`pause` на сервере теперь принимают присланную клиентом `positionMs` как авторитетную позицию (`Playback.kt` + `playback.mjs`, wire-поле уже существовало — протокол не менялся; новый backend-тест, всего 27/27); (2) оба клиента применяют паузу/play оптимистически сразу после отправки (со своей позицией) и держат 2-секундный sync-guard, пока команда в полёте — «не всегда ставит паузу» и двойные нажатия закрыты; (3) страница-плеера больше не отматывает после локального seek (`localSeekQuietUntil`), YouTube ставит паузу и из buffering, RuTube добивает устаревшую паузу; (4) layout: Android-плеер вынесен из скролла и закреплён над списками с высотой 16:9 (letterbox `VideoView` по `onPrepared` — фикс «видео в левом верхнем углу»), desktop — видео занимает весь остаток `PlaybackPanel` (`BorderLayout.CENTER`), контролы/очередь в ограниченном `JScrollPane` (42% высоты, сжимаются первыми), CEF получает resize-nudge при показе карточки BROWSER, окно по умолчанию 1280×820; `verify-all-local.sh` EXIT=0; дистрибутивы пересобраны (APK 20.10 21:27, Setup/Portable 20.10 21:48); device-проверка всех четырёх пунктов остаётся.
- **fix 20.10 №2 — скорость, «съезжает» видео, «Оформление», субтитры из источника (device-фидбек, 4 жалобы)**: (1) скорость на desktop не уходила с клиента — guard `rateCombo` сравнивал комбо с самим собой (`currentRate()` читал `selectedItem` того же виджета, разница всегда 0 → команда `rate` не отправлялась никогда); новый `applyRate()` оптимистично применяет локально (JavaFX `player.rate` / `browserEngine.applyState`) и шлёт в комнату, только если `source.rate` отличается; в Android UI скорости нет; (2) HLS-видео рендерилось мелким прямоугольником в левом верхнем углу чёрного поля — CSS страницы задавал `100%` только для `#host iframe, #host > div`, но не для `#host video` (hls.js создаёт `<video>`); добавлено `#host video { position: absolute; left/top: 0; width/height: 100%; object-fit: contain; background: #000 }` — работает и в CEF, и в Android WebView; (3) «Оформление» → метка «Оформление субтитров:» с расширенным тултипом, комбо сереет при выключенных субтитрах (`refreshSubtitleStyleEnabled()` — вызов методом, т.к. перекрёстная ссылка полей в инициализаторах гоняла Kotlin type checker в рекурсию), Android — тултип к кнопке; (4) субтитры из источника: `StreamResolver` разбирает `captions[]` из RuTube `play/options` (прямые `.srt` на `pic.rtbcdn.ru`, allowlist уже покрывает `rtbcdn.ru`), новый `captionTracks()` скачивает их через `httpGet` и парсит существующим `Subtitles.parse`; desktop — `JcefVideoEngine` грузит дорожки в отдельном потоке после resolve (gen-guard на load/unload + ref-guard на EDT), `onSourceSubtitleTracks` → комбо «Дорожка» (id `source::…`), автовыбор+включение; Android — в `loadWebPlayback` c token-guard, `replaceSourceSubtitleTracks`/`clearSourceSubtitleTracks`; локальные файлы-дорожки не затираются; master-плейлист HLS без `EXT-X-MEDIA` и VK API без субтитров (проверено — брать неоткуда), YouTube остаётся на `YT-суб`; jshell-прогон: реальный RuTube-SRT → 1 дорожка, 2317 cues; `verify-all-local.sh` EXIT=0 (backend 27/27), `:core/:desktop/:android-app` compile — 0; дистрибутивы пересобраны (Setup/Portable 20.10 22:41, APK 20.10 22:41:58) с маркерами фиксов по байтам; device-проверка всех четырёх пунктов остаётся.

- **fix 21.10 №3 — ресайз видео, качество HLS, оверлей контролов (device-фидбек, 3 замечания)**: (1) окно увеличивалось без видео — `JSplitPane` RoomPanel стоял `resizeWeight = 0.0`, и весь прирост высоты забирал нижний чат (`BasicSplitPaneUI.distributeSpace`), видео не росло обратно, а при ужатии сжималось после чата (асимметрия); стало `resizeWeight = 1.0` — видео получает весь прирост, чат держит `~240px`; (2) качество HLS: страница `S.q`/`S.levels` + `fetchQualityList()` (`&levels=1`) + `setQuality()`/`PupuPlayer.quality` (hls.js → `currentLevel`, транскод → рестарт с `&q=`), релей `HlsRelay` — `levels`/`q` параметры, `levelsJson()`, `variantsOf()`, `HlsPlaylist.parseVariants`/`pickVariant` (дефолт max BANDWIDTH — ffmpeg больше не выбирает 256×144 сам), desktop `JcefVideoEngine` — `WebVideoQuality`/`parseQualities()`/`setQuality()`, Android — Spinner «Качество» в `playerRow1` с парсингом `levels`/`q` в `PlayerBridge.onStateJson`; (3) плеер «как в Rave»: транспорт (play/pause, слайдер, время, качество, скорость, mute, громкость, кино) перенесён поверх видео в `videoOverlay` (POPUP_LAYER, 48px, полупрозрачный фон), автоскрытие 4 с только при играющем видео, показ по движению мыши, dbl-click → кино; нижняя панель оставлена для URL/субтитров/очереди; `verify-all-local.sh` EXIT=0 (backend 27/27), `:core/:desktop/:android-app` compile — 0, `node --check` — 0; дистрибутивы пересобраны (Setup/Portable 21.10 03:12, APK 03:26) и маркеры подтверждены по байтам (в т.ч. javap `dconst_1 setResizeWeight`).

- **fix 21.10 №4 — парный тест Android+PC: seek, контролы PC, Android-экран/чат (device-фидбек, 4 жалобы)**: (1) перемотка с Android не двигала PC — серверное правило «только владелец источника» для play/pause/seek/rate (`SOURCE_OWNER_REQUIRED`), Android применял seek локально и сервер его отклонял; теперь команды принимаются от любого полного участника (watch-together), в обеих реализациях (`backend/src/playback.mjs`, core `PlaybackRoom.command`), `PROTOCOL.md` обновлён, stop/очередь/перенос/предложения остались у владельца; **production backend redeployed на Layero (deploy `07052fea`, `/health` → protocol 1.5)**; `deploy-layero.bat` чинил от указания на старый checkout; (2) PC потерял контролы — Rave-оверлей автоскрывался через 4 с, но CEF/JavaFX съедают события мыши → вернуть панель было невозможно; автоскрытие удалено, транспорт виден всегда; (3)+(4) Android: чат перенесён под плеер (список 140dp + ввод, автоскролл `fullScroll`), настройки плеера — в скролл; видимая часть = видео, транспорт, URL, чат; `chat_message` автору отправляется всегда (покрыто `chat.test.mjs`) — «не видно в чате» закрывается переносом блока; `verify-all-local.sh` EXIT=0 (LAN/INTERNET playback-интеграции с новыми guest-правами, backend 27/27), playback-тесты 9/9; дистрибутивы пересобраны (Setup/Portable 21.10 15:36, APK 15:19); выровнен `CoreVerification` под «out-of-range → лучший вариант» (иначе транскод падал на нечитаемый оригинал).

- **fix 22.10 №5 — транспорт под видео (heavyweight-корень), Android-экран/чат, единый chromeless-плеер (device-фидбек №5)**: (1) из волны №4 у пользователя подтвердился только серверный фикс «гости управляют временем» — на ПК контролы по-прежнему не работали: корень в том, что `videoOverlay` был lightweight-JPanel поверх видео, а CEF (native HWND) и JavaFX (JFXPanel) — heavyweight-поверхности, поверх которых Swing-панель не видна и не кликабельна независимо от `JLayeredPane`-слоя (та же физика ломала субтитры поверх видео); **фикс**: транспорт вынесен в сплошную полосу ПОД видео — `videoColumn` = `videoStack` + схлопываемая полоса субтитров `subtitleStrip` + `transportPanel` (48px), F11/кино переносит `videoColumn` целиком (транспорт и в кино), `showVideoOverlay`/`armOverlay` удалены; (2) Android-«плеер не видно / чат не работает»: карточка комнаты и кнопки действий уехали в скролл (компактная строка `roomHeader` наверху — тап = копия кода), список чата 140→120dp, видео ≤35% экрана, `windowSoftInputMode="adjustResize"` (клавиатура не выталкивает ввод чата за непрокручиваемый root), WebView в `videoContainer` вставляется под `subtitleView` (перекрывал субтитры); (3) build-stamp «b22.10» в заголовке окна ПК и в заголовке APK — по нему видно, что установлены свежие сборки; (4) единый плеер: YouTube-embed chromeless (`controls: 0`, `modestbranding: 1`, `disablekb: 1`, `iv_load_policy: 3`) — транспорт-полоса становится единственным интерфейсом управления для всех провайдеров; RuTube/VK свои контролы прятать не умеют (в официальных API нет такой опции), страница вокруг них идентична; desktop DIRECT остаётся JavaFX (CEF без H.264); `CoreVerification` получил checks `controls: 0`/`modestbranding`; пути `run-package*.ps1`/`finalize-portable.ps1` чинились от старого checkout; `verify-all-local.sh` EXIT=0 (27/27), дистрибутивы пересобраны (Setup/Portable 22.10 01:41, APK 01:44).

- **fix 22.10.2 — Android-ретест: главный баг «плеер не видно» + LAN-чат хоста + отправка с клавиатуры (device-фидбек №5, повтор)**: (1) `videoContainer` (VideoView+WebView+субтитры) создавался, но `root.addView(videoContainer)` отсутствовал — subtree оставался detached, видео НИКОГДА не рендерилось на всех предыдущих сборках («плеера нет» и «много кнопок» = заголовок «Видео» + транспорт/URL без картинки); контейнер добавлен в root; (2) `renderPlayback` ставил `videoView` VISIBLE на каждом state-push (возвращал SurfaceView у web-источников) и никогда не прятал контейнер/транспорт/URL вне комнаты (чёрная коробка в лобби) — теперь видимость привязана к `directVisible` (комната+playback+DIRECT), остальное скрывается вместе с секцией; (3) `chatInput` без `inputType` = multiline → IME игнорируют `IME_ACTION_SEND` (клавиатура не отправляла) — задан `TYPE_CLASS_TEXT`; (4) core: у `LanRoomHost.broadcastChatMessage` не было локальной доставки — создатель LAN-комнаты не видел сообщения других участников, а мигрировавший хост (`isTransportHost` при `LAN_CLIENT`) не видел даже свои (и `requestChatHistory` был no-op) — добавлен `LanRoomChatListener { onChat(envelope) }` с тем же wire-конвертом: контроллер шлёт его в `handleLanMessage` (дедуп по id), сессия при миграции — в `wireListener`; (5) утечка `addListener` при повороте — listener полем + `removeListener` в `onDestroy`; штампы → **b22.10.2** (окно ПК и заголовок APK); `:core/:client-common/:desktop/:android-app` compile 0, `testFatJar`, `verify-all-local.sh` EXIT=0 (LAN_CHAT_INTEGRATION с новым check, backend 27/27); дистрибутивы пересобраны (Setup/Portable 22.10 02:33 — в jar `b22.10.2`/`LanRoomChatListener`, APK — в dex `22.10.2`/`stateListener`/`playbackControlRow`), portable-папка заменена свежей распаковкой (jar 02:33:42); **ретест 22.10.2**: причина «ошибок не исправлено» — на телефоне стояла старая сборка APK (свежесть = штамп `b22.10.2` в заголовке; версия в «О приложении» статична `0.1.0-dev` у всех сборок); диагностика расследования (versionName `0.1.0-dev+b…`, versionCode 22102, `BuildConfig.BUILD_STAMP`, строка «Сервер: …» в лобби, `copy-apk-stamped.ps1`) откачена — versionName/versionCode снова `0.1.0-dev`/1; ставить APK после удаления приложения (откат versionCode даёт downgrade).

Известные ограничения: живой прогон RuTube/VK адаптеров (официальные протоколы реализованы, но не проверены на устройствах); RuTube CDN может не отдавать ролик с отдельных сетей (ошибка выводится честно); VK-ролики с авторизацией/возрастом не играют анонимно; rate-синхронизация для RuTube не поддерживается их API; Google Drive: интерстишл >100 МБ минуется `confirm=t`, но экзотичные контейнеры (AVI/XviD) нативные плееры не декодируют — рекомендуется MP4/H.264; фикс 16.10 — YouTube: `iframe_api` прекачивается при открытии страницы-плеера, переключение между YouTube-видеями переиспользует живой `YT.Player` (`loadVideoById` вместо пересоздания iframe), первый `load()` больше не теряется на desktop (очередь eval до `onLoadEnd`); fix 17.10 — веб-плеер (RuTube/YouTube) больше не зависает в «Загрузка видео…» (два корня закрыты, см. выше), остаётся device-повторная проверка.

## Этап 6.1 — собственный плеер YouTube (ExoPlayer / JavaFX Media) и фоновая работа Android (§95)

**Статус: реализован (2026-10-29) по решению пользователя; protocol/backend не менялись; остаются device-тесты обоих платформ.**

Что сделано:

- **клиентское извлечение потоков YouTube** — `client-common/youtube/YouTubeStreamResolver.kt` на (GPLv3) NewPipe Extractor `com.github.TeamNewPipe:NewPipeExtractor:v0.26.5` (JitPack подключён в root-репозиторий): `resolve(watch/youtu.be/shorts/id)` → `ResolvedYouTubeStream` (progressive/adaptive-форматы itag/разрешение/fps/mimeType, `hlsUrl`, VTT-субтитры, честные русские сообщения об ошибках «требует входа / приватное / недоступно»), `fetchVtt(url)` — загрузка дорожки; probe `:client-common:youtubeExtractionProbe` → `YOUTUBE_EXTRACTION_OK` на реальном видео; извлечение **только клиентское** (googlevideo-URL привязаны к IP зрителя), сервер шлёт watch-URL как раньше;
- **Android (media3 1.9.4, ExoPlayer + PlayerView)**: `MainActivity.renderPlayback` — DIRECT и YOUTUBE идут в нативный плеер (`loadDirectNative`/`loadYoutubeNative`, токен-гард на смену источника во время извлечения), остальные провайдеры — прежний WebView; `setNativeMedia` применяет position/play/rate/`MediaMetadata.title` (уведомление), позиция через `extrapolatedPlaybackPositionMs`; «YT-суб» теперь управляет субтитрами источника в нативном режиме (`Subtitles.parse` VTT → overlay, префикс `source::`); ошибка нативного YouTube → fallback в embed с честной подписью; DIRECT/HLS играет нативно, VideoView и ручной letterbox удалены; `desugar_jdk_libs_nio 2.1.4` включён (NewPipe требует `java.time`/NIO на minSdk 26);
- **desktop (JavaFX Media)**: `PlaybackPanel` — YOUTUBE, как и DIRECT, идёт в FX-плеер (`fxOwnsVideo()`/`webOwnsVideo()` разделяют владение картинкой), извлечение — в `youtubeResolverExecutor` (фон), токен-гард + повторное чтение state комнаты после извлечения (позиция/playing/rate могли уехать); играется **только progressive MP4** — без progressive (adaptive/HLS-only) или при сбое извлечения/воспроизведения — автоматически включается прежний JCEF-embed (`startWebVideo`) с честной подписью; «Субтитры YouTube» в нативном режиме грузит VTT-дорожки в комбо «Дорожка» (тот же механизм `source::`), транспорт/скорость/перемотка/громкость/кино работают одинаково для обоих движков;
- **фоновая работа Android (§95)**: процессный плеер `NativePlayer` (ExoPlayer с аудиофокусом `handleAudioFocus=true` и `setHandleAudioBecomingNoisy`) — переживает уничтожение Activity (поворот, сворачивание, убийство активити в фоне), к нему привязываются и PlayerView, и сервис; `PlaybackService : MediaSessionService` — foreground `mediaPlayback`, media-уведомление (play/pause/stop, тап → приложение, заголовок из `MediaMetadata`), MediaSession (медиа-кнопки/гарнитура), `PARTIAL_WAKE_LOCK` + `WifiManager.WifiLock` на время реального play (экран выкл. не роняет сеть/CPU), `onTaskRemoved` не гасит играющий видео; сервис стартует при появлении источника и останавливается при `source == null`; манифест: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS` (runtime-запрос на Android 13+), `WAKE_LOCK`; onDestroy Activity больше **не** освобождает плеер (освобождение за сервисом/процессом — иначе MediaSession падает на выпущенном плеере);
- штампы → **b22.10.3** (окно ПК, заголовок APK).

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

Проверяет (все пройдены на Windows 2026-10-17):

- `CORE_VERIFICATION_OK`;
- `CONFORMANCE_KOTLIN_OK`;
- `LAN_NETWORK_INTEGRATION_OK`;
- `LAN_ADMISSION_INTEGRATION_OK`;
- `LAN_CHAT_INTEGRATION_OK`;
- `LAN_PLAYBACK_INTEGRATION_OK`;
- `CLIENT_CONTROLLER_INTEGRATION_OK`;
- `CLIENT_PREFERENCES_OK`;
- `CLIENT_ADMISSION_INTEGRATION_OK`;
- `LAN_HOST_MIGRATION_OK`;
- Node backend: 26/26 tests (включая `chat.test.mjs` 6/6 и `playback.test.mjs` 8/8);
- `NETWORK_INTEGRATION_OK`;
- `INTERNET_CHAT_INTEGRATION_OK`;
- `INTERNET_PLAYBACK_INTEGRATION_OK`;
- `CLIENT_INTERNET_PLATFORM_MATRIX_OK`;
- `INTERNET_RECOVERY_PHASE_ONE_OK`;
- `INTERNET_RECOVERY_RESTART_OK`;
- `ANDROID_PREFLIGHT_OK`;
- `LAYERO_BACKEND_SMOKE_OK` при постоянном recovery secret.

## Layero production

Production backend задеплоен на Layero (2026-09-23):

- проект `pupu-watch`, canonical address `https://pupu-watch.layero.app`;
- runtime-приложение `node_web`, Node 22, `npm start`;
- `PUPU_ROOM_RECOVERY_SECRET` задан как environment variable проекта и применён при deploy;
- `/health` отвечает `{"ok":true,"service":"pupu-watch-backend","protocol":{"major":1,"minor":5},"roomRecoveryPersistent":true}` (после redeploy 2026-10-15 с протоколом 1.5/playback);
- production WebSocket endpoint: `wss://pupu-watch.layero.app/ws`;
- Windows installer + portable и Android debug APK пересобраны с этим production URL.

## Layero Free recovery

Реализован fallback для stateless/cold restart без платной базы: возвращающийся клиент хранит opaque серверно-подписанную/зашифрованную recovery capsule и может восстановить подтверждённое состояние комнаты после запуска нового backend-процесса. Полный restart проверяется автоматически отдельным Kotlin↔Node тестом.

Для production Layero обязательно задать `PUPU_ROOM_RECOVERY_SECRET`. Без него backend продолжит работать, но `/health` покажет `roomRecoveryPersistent: false`, и старые capsule не переживут перезапуск процесса.

Ограничение Free-инфраструктуры: если backend уже потерял in-memory состояние пустой комнаты и приходит совершенно новое устройство без ранее выданной capsule, один room code не содержит достаточно данных для восстановления. Это зафиксированное инфраструктурное ограничение, а не скрытая гарантия.

## Что ещё нужно для завершения этапа 1

- ~~прогнать Windows ↔ Android на устройствах~~ — **ВЫПОЛНЕНО частично 2026-10-15**: живой device-тест Windows ↔ Android (интернет-комната через production backend) прошёл успешно; остаются Android ↔ Windows (та же матрица с другой стороны — формально тот же сценарий) и Android ↔ Android на двух устройствах/эмуляторах;
- повторно проверить обновлённый Android UX (карточка комнаты + overflow-меню) на реальном устройстве после установки свежего debug APK;
- проверить Android LAN discovery/permission/multicast на реальных версиях ОС;
- ~~выполнить фактический deploy на пользовательский Layero-проект, задать `PUPU_ROOM_RECOVERY_SECRET`, получить production `wss://.../ws` endpoint и проверить реальный cold start~~ — **ВЫПОЛНЕНО 2026-09-23**: проект `pupu-watch` на Layero, backend задеплоен (`https://pupu-watch.layero.app`, `/health` → `roomRecoveryPersistent: true`), secret задан, Windows+Android пересобраны с `wss://pupu-watch.layero.app/ws`;
- Windows installer + portable собраны (`dist/windows/PupuWatch-0.1.0-Setup.exe` через Inno Setup 6, `dist/windows/PupuWatch-0.1.0-Portable.zip` через jpackage); installer регистрирует `pupuwatch://` в HKCU;
- проверить зарегистрированные `pupuwatch://room/...` links на реальных установленных сборках — **ВЫПОЛНЕНО 2026-09-23**: installer установлен в `{localappdata}\Programs\PupuWatch`, протокол `pupuwatch://` зарегистрирован в HKCU (`...\pupuwatch\shell\open\command` → `PupuWatch.exe "%1"`); запуск `pupuwatch://room/TESTCODE` открыл Pupu Watch;
- финальная UX-полировка Stage-1 экранов после функциональной проверки — **продолжается 2026-10-15**: Windows shell (Л&Ф, цветной индикатор, empty-states) готов; Android shell переработан после device-теста (карточка комнаты + overflow-меню), ожидается повторная device-проверка;

Подготовка к этапам 3+ (не блокирует завершение этапа 1): сохранено техническое исследование адаптеров видеосервисов и файловых хостингов в `docs/SOURCE-ADAPTERS.md` (YouTube/RuTube/VK/Drive/Яндекс/ Dropbox/прямые ссылки/локальные файлы; CORS-матрица, нативный плеер vs WebView, fallback-цепочки).

Этап 2 (чат) начат 2026-10-15 параллельно с оставшимися device-проверками этапа 1: общая логика, UI и тесты готовы, закрытие этапа 2 (device-тесты матриц чата) остаётся отдельным контрольным пунктом.

Этап 3 (воспроизведение, прямая ссылка) реализован 2026-10-15: общая логика, UI и автоматические тесты готовы; готовность этапа по master-spec §118 требует device-тестов обобщённого просмотра на трёх матрицах устройств.

Этап 4 (YouTube и веб-источники) реализован 2026-10-16: desktop — встроенный JCEF-браузер (embedded Chromium внутри окна приложения, управление `<video>` через CEF message router; внешний Edge-мост отклонён), Android — YouTube IFrame API во WebView; плеер в desktop UI вынесен на первый план; device-тесты этапа 4 (общий просмотр YouTube-ссылки) остаются отдельным контрольным пунктом.

Этап 5 master-spec §120 (дополнительные сервисы: RuTube/VK адаптеры) реализован 2026-10-16: embed-страницы RuTube/VK синхронно управляются на обеих платформах (desktop JCEF + Android WebView, DOM-мост `<video>`), с fallback на исходную страницу и ручной режим; device-тесты и проверка embed на сетях без ограничений CDN RuTube остаются отдельным контрольным пунктом. ~~Дом-мост и fallback~~ — заменены этапом 6 (единая страница-плеер, официальные протоколы).

Этап 6 (единый плеер «по-рave-ному», починки C, Google Drive, UX входа) реализован 2026-10-16 по фидбеку device-тестов этапа 5: единая страница-плеер `PupuPlayerPage` с одним API на все веб-провайдеры (YouTube IFrame API / RuTube RutubePlayerJSAPI / VK VideoPlayer+`js_api=1`), переключение без пересоздания движка (фикс «возврата предыдущего видео»), блокировка `intent://` в Android WebView (фикс ухода в приложение VK), Google Drive → нативный плеер, кликабельный код комнаты на обеих платформах; device-тесты плеера и входа остаются отдельным контрольным пунктом. Fix 17.10 — «вечно Загрузка видео…» на desktop-веб-видео (два корня: CEF игнорировал `loadURL` после `about:blank` → браузер создаётся сразу на URL страницы-плеера; общий `~/.pupu-watch/jcef-cache` между процессами → per-PID изоляция кэша) — плеер RuTube/YouTube больше не зависает; остаётся device-повторная проверка.

master-spec §119 (проигрыватель) — инкремент 2026-10-17: скорость была закрыта ранее; теперь закрыты субтитры (внешние `.srt`/`.vtt`, несколько дорожек, сдвиг ±30 с, локальное оформление §70, сервисные субтитры YouTube через `cc_load_policy` с мягкой перезагрузкой видео) и часть настроек (viewer-local громкость/mute, хоткеи Space/M/↑/↓/←/→/N/F11/Esc, кино-режим на desktop — максимизация со снятием хрома, immersive fullscreen на Android); всё — viewer-local, в wire не попадает. **Зафиксированные ограничения §119:** аудиодорожки и главы не реализованы (провайдерские API и нативные движки их не имеют), качество — провайдерский UI; загруженные файлы субтитров не переживают перезапуск приложения. Device-проверка инкремента (субтитры поверх видео, громкость, F11/Esc, immersive) остаётся отдельным контрольным пунктом.
