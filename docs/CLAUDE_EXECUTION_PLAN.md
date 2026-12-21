# ScreenAR — План виконання для Claude Code (`if / elif` архітектура: Bug #2 + Feature #1)

> **Як запускати в Claude Code:** зайди в `<repo>/screen-ar-swap`, запусти `claude` і напиши:
> `Виконай docs/CLAUDE_EXECUTION_PLAN.md послідовно: Хвиля A (фікс напівпрозорості) → Хвиля B (1-кнопковий if/elif роутер) → Хвиля C (тести й APK).`

---

## Глобальні обмеження виконання (обов'язкові для Claude Code)

- **Тести після кожної хвилі:**
  - Android JVM tests: `(cd android && ../.tools/gradle-8.10.2/bin/gradle --no-daemon testDebugUnitTest)`
  - APK build: `bash android/build_apk.sh` (перевіряти, що `dist/ScreenAR.apk` збирається чисто).
- **Approval Gate:** НЕ додавати зовнішні Gradle/Maven залежності, НЕ робити `git commit`/`git push` без явного дозволу користувача.
- **Token hygiene:** читати лише перелічені файли й діапазони рядків; не сканувати `third_party/` і `.tools/`.

---

## ХВИЛЯ A (P0 — виконувати першою): Виправлення напівпрозорого екрана (`if / elif` у шейдері)

### Точна першопричина (знайдено по коду)

Накладений екран став напівпрозорим через **3 баги в `ArRenderer.kt` та `PhotometricMath.kt`**:
1. `FS_GLARE_RAW` + `FS_BLUR_V_EMA` + `FS_COMPOSITE` (`ArRenderer.kt:876–884, 935, 1060–1071`) рахують `r = c.rgb - a * s` (де `c.rgb` — фізична камера) і підмішують його назад поверх цифрового стріму аж до **`0.22` linear (= `0.50` sRGB — 50% яскравості!)**, буквально проектуючи розмитий фізичний екран на цифровий.
2. `MIN_GAIN = 0.20f` (`ArRenderer.kt:850–859`, `PhotometricMath.kt:22, 118–122`) дозволяє яскравості цифрового екрана впасти до 20–45% при темній темі, затримці стріму або кліпінгу `peak > 0.96`.
3. `relightEnabled = true` ввімкнено жорстко без перемикача на 100% чистий непрозорий режим.

### Задачі Хвилі A

- [x] **A1. Чіткий `if / elif` режим композитингу в `ArRenderer.kt` (`u_relightMode`):**
  ```glsl
  if (u_hasQuad == 0)        -> camCol                        // чиста камера
  else if (u_relightMode==0) -> screenCol                     // ДЕФОЛТ: 100% непрозорий чистий цифровий екран
  else if (u_relightMode==1) -> softRelight(screenCol)        // м'яке освітлення: gain ∈ [0.65..1.25], scalarBlackLift <= 0.02 linear, БЕЗ просторового c.rgb-a*s!
  ```
  - У `FS_GAIN_1x1` (`ArRenderer.kt:850–859`) і `PhotometricMath.kt` підняти `MIN_GAIN = 0.65f`, `MAX_GAIN = 1.25f`, `priorGainFromEv100` обмежити `[0.68f, 1.15f]`.
  - Прибрати просторовий витік `u_glareTex` (`0.22` linear) з композитингу: замінити на обмежений скалярний `blackLift <= 0.02f` linear, щоб контент фізичного дисплея **ніколи** не просвічував крізь цифровий стрім.
  - Переконатися, що `mask == 1.0` усередині всього квада екрана (тільки 1.5 px anti-aliasing по краю).
- [x] **A2. Перемикач у UI (`MainActivity.kt` / `activity_main.xml`):**
  - Додати компактний перемикач (або довгий тап по `btnToggleAr`) **`СВІТЛО: ЧИСТИЙ / М'ЯКЕ`** (за замовчуванням `ЧИСТИЙ` = `u_relightMode = 0`).
- [x] **A3. Регресійні тести (`PhotometricRelightMathTest.kt`):**
  - Перевірити, що навіть при яскравому чужорідному контенті на фізичному екрані / високому EV100: `gain >= 0.65f`, `meanGlare <= 0.025f`, а режим `0` дає 100% непрозорий `screenCol`.
  - Прогнати `testDebugUnitTest` + `bash android/build_apk.sh`.

---

## ХВИЛЯ B (P1): 1-кнопкова автоматика в жорсткому форматі `if / elif` (усі режими й додатки)

### Головна ідея архітектури

Замість розрізнених сценаріїв реалізувати **єдиний детермінований роутер `ScreenArPolicyRouter.kt`** (чистий Kotlin без Android-залежностей → 100% покриття JVM unit-тестами), який активується **однією кнопкою** («АВТО-AR» у додатку або в Quick Settings Tile шторки Android) і маршрутизує кожну подію по ланцюжку `if / elif / else`:

```kotlin
// 1. Глобальний if / elif роутер стану камери (ScreenArPolicyRouter.evaluate)
if (!state.autoArArmed) {
    Action.Idle                                      // Вимкнено: 0 фонових оверлеїв, 0 втручання
} else if (state.ownCameraActive) {
    Action.IgnoreSelf                                // ScreenAR сам тримає камеру -> не реагувати на себе
} else if (state.externalCameraOpened && state.virtualCamBridgeReady) {
    Action.StreamToVirtualCam(state.foregroundApp)   // Root/VCAM доступний -> пряма ін'єкція в віртуальну камеру
} else if (state.externalCameraOpened && state.foregroundApp in MEET_CALL_PACKAGES) {
    // Google Meet, Zoom, Discord, Teams
    Action.ShowFloatingPill(primary = LaunchMode.CLEAN_SHARE_SCREEN, secondary = LaunchMode.INSTANT_RECORD)
} else if (state.externalCameraOpened && state.foregroundApp in TELEGRAM_PACKAGES) {
    // Telegram, Telegram X, WhatsApp, Viber
    Action.ShowFloatingPill(primary = LaunchMode.INSTANT_RECORD, secondary = LaunchMode.CLEAN_SHARE_SCREEN)
} else if (state.externalCameraOpened && state.foregroundApp in CAMERA_PACKAGES) {
    // Системна камера (AOSP, Google, Xiaomi, Samsung, OnePlus)
    Action.ShowFloatingPill(primary = LaunchMode.INSTANT_RECORD, secondary = LaunchMode.CAPTURE_PHOTO)
} else if (state.externalCameraOpened) {
    // Будь-який інший додаток або Usage Access не надано -> універсальний 1-тап фолбек
    Action.ShowFloatingPill(primary = LaunchMode.CLEAN_SHARE_SCREEN, secondary = LaunchMode.INSTANT_RECORD)
} else if (state.externalCameraJustReleased) {
    Action.HideFloatingPillDelayed(delayMs = 5000L)  // Камера закрилась -> прибрати плаваючу кнопку
} else {
    Action.StandbyKeepLanWarm                        // Очікування: камера вільна, LAN-пошук Mac тримається теплим
}
```

```kotlin
// 2. Вхідний if / elif роутер запуску MainActivity (resolveLaunchMode)
if (intent.action == MediaStore.ACTION_IMAGE_CAPTURE)      -> LaunchMode.CAPTURE_PHOTO_FOR_RESULT
else if (intent.action == MediaStore.ACTION_VIDEO_CAPTURE) -> LaunchMode.CAPTURE_VIDEO_FOR_RESULT
else if (intent.extra == EXTRA_LAUNCH_CLEAN)               -> LaunchMode.CLEAN_SHARE_SCREEN
else if (intent.extra == EXTRA_LAUNCH_RECORD)              -> LaunchMode.INSTANT_RECORD
else                                                       -> LaunchMode.STANDARD_PREVIEW
```

> **Чесність щодо Android 14–16:** Без root система фізично блокує перехоплення `Camera2` HAL всередині Telegram/Meet, тому без root спрацьовують гілки `else if (foregroundApp in ...)` з миттєвою 1-тап плаваючою кнопкою (Clean Share Screen для Meet / миттєвий AR-запис або фото для Telegram) + системний Camera Intent. Якщо ж на телефоні є root/VCAM-міст, перша гілка `virtualCamBridgeReady` підхоплюється автоматично без переписування архітектури.

### Задачі Хвилі B

- [x] **B1. Чистий `if / elif` роутер (`com.screenar.app.auto.ScreenArPolicyRouter.kt`):**
  - Описати `AutoArInputState`, `AppCategory` (`MEET_CALL`, `TELEGRAM`, `CAMERA`, `UNKNOWN`), `LaunchMode`, `RouterAction` і функцію `evaluate(state): RouterAction` суворо за `if / else if / else` ланцюжком вище + `resolveLaunchMode(action, extras)`.
  - Класифікатор пакетів:
    - `MEET_CALL`: `com.google.android.apps.tachyon`, `com.google.android.apps.meetings`, `us.zoom.videomeetings`, `com.discord`, `com.microsoft.teams`
    - `TELEGRAM`: `org.telegram.messenger`, `org.telegram.messenger.web`, `org.thunderdog.challegram`, `com.whatsapp`, `com.viber.voip`
    - `CAMERA`: будь-який пакет, що містить `.camera` або входить у відомий список (`com.android.camera`, `com.android.camera2`, `com.google.android.GoogleCamera`, `com.sec.android.app.camera`, `com.oplus.camera`).
- [x] **B2. Адаптер віртуальної камери (`VirtualCameraSink.kt` — готовий інтерфейс під гілку Root/VCAM):**
  - Тонкий інтерфейс `VirtualCameraSink { fun isAvailable(): Boolean; fun acquireSurface(): Surface?; fun release() }` + безпечна дефолтна реалізація `NoOpVirtualCameraSink` (повертає `false` на non-root пристроях, без жодного ризику крешу) + додатковий `attachVirtualCamSurface`/`detachVirtualCamSurface` у `ArRenderer.kt` (аналог `recordEglSurface`), щоб за наявності root/VCAM підключати його в 1 файлі.
- [x] **B3. Фоновий сервіс `ScreenArAutoService.kt` + `CameraManager.AvailabilityCallback` + `UsageStatsManager`:**
  - Запускається однією кнопкою **«АВТО-AR»** (`ForegroundService` із постійним сповіщенням та дією «Вимкнути»).
  - У `StandbyKeepLanWarm` **НЕ відкриває апаратну камеру** (щоб Telegram/Meet/Камера працювали без конфлікту за камеру!).
  - Підписується на `CameraManager.AvailabilityCallback`; при `onCameraUnavailable(cameraId)` перевіряє foreground-пакет через `UsageStatsManager` (якщо дозвіл `PACKAGE_USAGE_STATS` надано, інакше `null` → падає в універсальний `else if (externalCameraOpened)`) і виконує дію з `ScreenArPolicyRouter.evaluate(...)`.
  - Для `Action.ShowFloatingPill`: показує легку плаваючу 1-тап панель (якщо надано `SYSTEM_ALERT_WINDOW`, інакше — компактне action-сповіщення з кнопками `MEET` і `● ВІДЕО`), яка перетягується пальцем і зникає через 5 с після `onCameraAvailable`.
- [x] **B4. 1 кнопка в UI + Quick Settings Tile + System Camera Intents:**
  - `MainActivity.kt` / `activity_main.xml`: головна кнопка **«АВТО-AR»** (вмикає/вимикає `ScreenArAutoService`, зберігає стан у `SharedPreferences`, за потреби м'яко підказує надати дозвіл «Поверх інших вікон» / «Доступ до використання»).
  - `ScreenArTileService.kt` (`TileService` у `AndroidManifest.xml`): 1 тап у шторці Android перемикає «АВТО-AR».
  - `AndroidManifest.xml` + `MainActivity.kt`: обробка `ACTION_IMAGE_CAPTURE` (1-тап AR-фото з `ArRenderer` у `EXTRA_OUTPUT` `Uri` або `MediaStore`) та `ACTION_VIDEO_CAPTURE` (AR-відео в `EXTRA_OUTPUT` `Uri`), а також запуск із `EXTRA_LAUNCH_CLEAN` / `EXTRA_LAUNCH_RECORD` (авто-вхід у Clean Fullscreen або авто-старт запису після готовності поверхні).
  - Коректно повідомляти `ScreenArAutoService` про `ownCameraActive = true/false` при відкритті/закритті камери самим `MainActivity`, щоб сервіс ніколи не спрацьовував сам на себе!
- [x] **B5. Unit-тести `ScreenArPolicyRouterTest.kt` + повна перевірка:**
  - Покрити **кожну гілку `if / else if / else`** у `ScreenArPolicyRouterTest.kt`: вимкнено, власна камера, Root/VCAM готовий, Meet/Zoom, Telegram, системна Камера, невідомий додаток (без Usage Access), звільнення камери, очікування, а також усі 5 гілок `resolveLaunchMode`.
  - Прогнати `testDebugUnitTest` і `bash android/build_apk.sh`.

---

## ХВИЛЯ C: Фінальна верифікація та Handoff

- [x] Прогнати всі Android JVM unit-тести (`testDebugUnitTest`) — 0 помилок.
- [x] Перезібрати `dist/ScreenAR.apk` (`bash android/build_apk.sh`) і перевірити його розмір/наявність.
- [x] Оновити `docs/HANDOFF.md` і `CLAUDE.md` (стан, як перевірити обидва фікси на телефоні). Не робити `git commit` без підтвердження користувача.
