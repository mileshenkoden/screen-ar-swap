# Хвиля 1 — Дослідження готових рішень і фінальний технічний стек (`screen-ar-swap`)

Зведена специфікація за результатами 4 паралельних досліджень (macOS capture + WebRTC, LAN HTTPS + overlay, Browser WASM tracking + Homography, WebGL2 perspective shader).

---

## 1. Архітектура цільового стеку (End-to-End)

```text
┌────────────────────────────────────────────────────────────────────────────┐
│                           НОУТБУК (Apple Silicon macOS)                    │
│                                                                            │
│  [1] Єдиний Swift CLI (`bin/sck-capture`, ~180 рядків, `swiftc -O`)        │
│      • NSPanel overlay у 4 кутах (прозорий, click-through, `.screenSaver`, │
│        4 мікро-маркери AprilTag `tag25h9`/`tag16h5` + тиха зона `#EEEEEE`) │
│      • ScreenCaptureKit (`SCStream`) із `SCContentFilter`                  │
│        `excludingApplications: [self]` — ПОВНІСТЮ виключає маркери зі      │
│        стріму (бо `NSWindow.sharingType = .none` ігнорується SCK!)         │
│      • VideoToolbox (`VTCompressionSession`) → Annex-B H.264 на `stdout`   │
│        (Baseline/Constrained, no B-frames, RealTime, inline SPS/PPS,       │
│         6 Mbps, idle-heartbeat таймер кожні 150 ms для статичного екрана)  │
│                                      │ (stdout pipe)                       │
│                                      ▼                                     │
│  [2] `AlexxIT/go2rtc` (`bin/go2rtc`, ~10 MB, 100% offline LAN)             │
│      • `exec:` ingest із `sck-capture`                                     │
│      • `webrtc.ice_servers: []` + `filters.networks: [udp4, tcp4]`         │
│        (нуль зовнішніх STUN, ~25–60 ms glass-to-glass по Wi-Fi/Hotspot)    │
│      • `api.tls_listen: ":8443"` + `api.static_dir: "./web"`               │
│        (один origin для HTML/JS + WHEP `/api/webrtc?src=screen`, без CORS) │
│                                                                            │
│  [3] Launcher (`start.py`)                                                 │
│      • Автовизначення LAN IP (`bridge100` Hotspot / `en0` Wi-Fi) + `.local`│
│      • Сертифікат (`mkcert` або HTTP dev-режим для Android Chrome flag)    │
│      • Terminal QR-код (`segno`) + `/ca.crt` для швидкої установки на тел. │
└──────────────────────────────────────┬─────────────────────────────────────┘
                                       │ LAN Wi-Fi / Hotspot (HTTPS + WebRTC)
                                       ▼
┌────────────────────────────────────────────────────────────────────────────┐
│                     ТЕЛЕФОН (Android Chrome / iOS Safari)                  │
│                                                                            │
│  [1] Два `<video autoplay playsinline muted>` (`2px×2px`, `opacity:0.001`) │
│      • `#cam`: задня камера (`getUserMedia`, 1280×720 @ 30–60 fps)         │
│      • `#screen`: WebRTC-стрім ноутбука (WHEP `POST /api/webrtc?src=screen`)│
│                                                                            │
│  [2] Web Worker (20–30 Hz, strict 1-in-flight `workerBusy`, zero lag)      │
│      • `requestVideoFrameCallback` → 640×360 canvas → zero-copy transfer   │
│      • `apriltag_wasm` (`-O3 -msimd128`, 1 сімейство)                      │
│      • Whitelist 4 ID (`hamming === 0`, `decision_margin >= 40`)           │
│      • Hartley-Normalized DLT (9×9 Jacobi, 4..16 точок, < 0.03 ms)         │
│        + deterministic leave-one-marker-out outlier rejection              │
│      • Проєкція 4 канонічних кутів екрана → повернення в main thread       │
│                                                                            │
│  [3] Main Thread (60 FPS WebGL2)                                           │
│      • 8× One-Euro Filter на 4 кутах екрана (НЕ на елементах матриці H!)   │
│        (адаптивний `minCutoff`: 1.2 Hz для 2–4 маркерів, 0.5 Hz для 1)     │
│      • Розрахунок UV-нормованої `u_invH` (`mat3`, знакова нормалізація z)  │
│      • 1 draw call (fullscreen triangle, `UNPACK_FLIP_Y_WEBGL = false`)    │
│      • Fragment shader: `p = u_invH * vec3(v_camUv, 1.0)` → 4-tap RGSS     │
│        (чіткий текст під 60° без діагонального зламу!) + 1.5 px feather    │
│        + м'який ambient brightness/tint match + LCD black-lift             │
└────────────────────────────────────────────────────────────────────────────┘
```

---

## 2. Блок 1: Захоплення екрана macOS + WebRTC (< 80 ms)

### Перевірене оточення цього Mac
- `macOS 27.0` (`arm64` Apple Silicon), **Apple Swift 6.4** уже встановлений (`/Library/Developer/CommandLineTools/usr/bin/swiftc`, `MacOSX27.0.sdk`).
- `ffmpeg` встановлений у `/opt/homebrew/bin/ffmpeg`.
- `mkcert`, `adb`, `pyobjc` наразі не встановлені.

### Порівняння готових рішень
| Варіант | Затримка | CPU/GPU | Виключення overlay | Вердикт |
|---|---|---|---|---|
| **Swift CLI (`SCStream` + `VideoToolbox`) → `AlexxIT/go2rtc`** | **25–60 ms** | Мінімальне (апаратний H.264) | **Нативне і точне** (`SCContentFilter` по PID) | **Обрано** |
| `FFmpeg avfoundation` → `go2rtc` | 50–100 ms | Низьке | **Не вміє** виключити вікно overlay | Відхилено |
| `Python aiortc` | 120–250 ms | Високе (CPU `libx264`) | Потребує PyObjC-обгортки | Відхилено |
| `pion/webrtc` на Go | 25–60 ms | Низьке | Потребує CGo + ObjC | Складніше за `go2rtc` |

### Критичні інженерні нюанси (знайдені в Хвилі 1)
1. **`NSWindow.sharingType = .none` ігнорується `ScreenCaptureKit` на macOS 15+!** Єдиний надійний спосіб прибрати 4 кутові маркери зі стріму — тримати `NSPanel` overlay і `SCStream` в **одному Swift-процесі** й передати `SCContentFilter(display: display, excludingApplications: [selfApp], exceptingWindows: [])`.
2. **Пауза кадрів на статичному екрані (`SCFrameStatus.idle`):** `SCStream` не шле кадри, коли на екрані нічого не змінюється, через що `go2rtc` може закрити `exec:` по таймауту або новий телефон довго чекатиме перший кадр. **Рішення:** кешувати останній `.complete` `CVPixelBuffer` + `DispatchSourceTimer` heartbeat кожні ~150 ms при простої + `kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration = 1.0`.
3. **Параметри `VTCompressionSession` для сумісності Android Chrome + iOS Safari:**
   - `RealTime = true`, `AllowFrameReordering = false` (без B-frames), `ProfileLevel = kVTProfileLevel_H264_Baseline_AutoLevel`, `AverageBitrate = 6_000_000`.
   - Конвертація AVCC length-prefix → Annex-B (`00 00 00 01`) і вставлення SPS/PPS перед кожним IDR keyframe.

---

## 3. Блок 2: Локальний HTTPS, міні-мережа та macOS Overlay

### Два режими підключення телефону (від 0-секундного до «ідеального»)
1. **Швидкий старт на Android (Хвиля 2, 0 сертифікатів):**
   - HTTP-сервер на `http://<mac>.local:8080` (Android 12+ підтримує `.local` Bonjour mDNS із коробки) + одноразове додавання адреси в `chrome://flags/#unsafely-treat-insecure-origin-as-secure` (або `adb reverse` по USB).
2. **Чистий бездротовий режим (Android Chrome + iOS Safari):**
   - `mkcert` генерує локальний CA + сертифікат одразу на `localhost`, `127.0.0.1`, `<LAN_IP>` і `<hostname>.local`.
   - Маленький HTTP-ендпоінт `/ca.crt` (саме розширення `.crt` обов'язкове для Android) для встановлення root CA за 10 секунд; на iOS додатково: *Параметри → Профіль → Довіра до сертифікатів → Увімкнути*.
   - Звичайні self-signed сертифікати без CA **не підходять** (ламають `getUserMedia` та `wss://` на iOS Safari).

### Вимоги до macOS `NSPanel` overlay
- `.borderless`, `.nonactivatingPanel`, `isOpaque = false`, `backgroundColor = .clear`, `ignoresMouseEvents = true`, `level = .screenSaver`.
- `collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary, .ignoresCycle]` (маркери лишаються у кутах навіть поверх повноекранних вікон).
- `CALayer.magnificationFilter = .nearest` (піксельно-чіткі краї без розмиття на Retina) + тиха рамка `1–1.5` модуля кольору `#EEEEEE` (трохи нижче `#FFFFFF`, щоб прибрати засвіт/halation на яскравому дисплеї).

### Автопошук IP та QR у терміналі
- Пріоритет мережевих інтерфейсів: `bridge100` (Hotspot) → `en0` (Wi-Fi), ігноруючи `utun*`, `awdl0`, `llw0`.
- QR-код у терміналі через `segno` (`segno.make_qr(url).terminal(compact=True)` — чистий Python, 0 зовнішніх залежностей).

---

## 4. Блок 3: WASM-детектор маркерів, гомографія та стабілізація

### Порівняння браузерних детекторів
| Бібліотека | Технологія | Розмір | Швидкість (моб. 480p/360p) | Точність під 60° (1–4 маркери) |
|---|---|---|---|---|
| **`arenaxr/apriltag-js-standalone`** (C `AprilRobotics/apriltag` → WASM) | C + Emscripten WASM | ~150–250 KB gzip (1 сімейство) | 15–30+ FPS | **Найкраща** (аналітичне субпіксельне перетинання ліній градієнтів) |
| **`@ar-js-org/aruco-rs`** | Rust + WASM SIMD | ~140 KB WASM | 30–60 FPS | Добра, але контурні кути більше тремтять при екстраполяції з 1 маркера |
| **`kalwalt/ARuco-ts`** | Pure TypeScript | < 150 KB | 25–35 FPS | Середня (резерв без WASM) |
| **`@techstark/opencv-js`** | C++ WASM | 8–30 MB raw | 15–25 FPS | Занадто важка, гальмує iOS Safari |

### Вибір сімейства маркерів
- **Основне:** **`tag25h9`** (9×9 клітинок із тихою зоною, Hamming $h = 9$, ~50–60 px у куті екрана — оптимум між розміром і відсутністю хибних спрацювань).
- **Компактне (якщо треба ще менші маркери < 1.2 см під 60°):** **`tag16h5`** (8×8 клітинок) із жорстким фільтром: **тільки 4 whitelisted ID**, `hamming === 0`, `decision_margin >= 40`.
- **Параметри детектора:** `quad_decimate = 1.0` (не ставити `2.0`, інакше маленькі маркери під 60° зникають), `refine_edges = true`.

### Гомографія + One-Euro Filter + Web Worker
1. **Гомографія (zero-dep TypeScript, ~90 рядків, < 0.03 ms):**
   - **Hartley Isotropic Normalization** для координат обох площин.
   - **Overdetermined DLT ($2N \times 9$, $N \in [4..16]$)** через 9×9 Jacobi eigendecomposition $A^T A$.
   - **Deterministic Leave-One-Marker-Out:** якщо видно 2–4 маркери й похибка репроєкції > 2.5 px (відблиск/перекриття), відкидаємо проблемний маркер за 3–4 миттєві перевірки.
2. **Стабілізація (One-Euro Filter):**
   - **Критичне правило:** фільтрувати **4 спроєктовані кути екрана** `(x, y)` (8 скалярів), а **НЕ 9 чисел матриці $H$** (фільтрація елементів $H$ ламає проєктивну інваріантність і дає «перекіс»).
   - Стартові параметри (для нормованих координат `[0..1]`): `minCutoff = 1.2 Hz` (динамічно знижується до `0.5 Hz`, якщо видно лише 1 маркер), `beta = 0.04`, `dCutoff = 1.0 Hz`.
3. **Потоки (без лагів на 60 FPS):**
   - Main thread тримає 60 FPS WebGL2 і ніколи не чекає Worker.
   - `video.requestVideoFrameCallback()` + `if (workerBusy) return;` + hidden `640×360` 2D canvas (`willReadFrequently: true`) + ping-pong `ArrayBuffer` transfer (уникаємо `createImageBitmap(video)` через баг WebKit `#234920` на iOS Safari).

---

## 5. Блок 4: WebGL2 Perspective-Correct Шейдер (60 FPS)

### Ключові архітектурні рішення
1. **1 fullscreen triangle (`gl_VertexID`, без VBO)** + попіксельна `u_invH` у **fragment shader** (`GLSL ES 3.00`) — повністю прибирає «діагональний злам» наївного 2-трикутного квада під крутими кутами.
2. **Єдина система координат Top-Left `[0,1]×[0,1]`:**
   - `gl.pixelStorei(gl.UNPACK_FLIP_Y_WEBGL, false)` (зберігає zero-copy GPU fast-path у Chrome ANGLE та Safari WebKit).
   - Інверсія Y робиться один раз у vertex shader (`canvasUv.y = 0.5 - ndc.y * 0.5`).
   - Єдиний `v_camUv` (із корекцією `cover`/`contain` за живими `videoWidth`/`videoHeight`) подається і в `texture(u_cam, v_camUv)`, і в `u_invH * vec3(v_camUv, 1.0)` → нульовий роз'їзд при повороті портрет ↔ альбом і зміні DPR (обмежено `Math.min(dpr, 2)`).
3. **Чіткий текст під 60° без mipmap-фризів:**
   - **4-tap RGSS** (Rotated Grid Supersampling) усередині fragment shader із `dFdx(suv)` / `dFdy(suv)`, обчисленими **безумовно до `if`-гілок**!
   - `u_screen` використовує `LINEAR` + `CLAMP_TO_EDGE` і `gl.texImage2D` (коректно переживає динамічну зміну роздільної здатності WebRTC, на відміну від `texStorage2D`).
4. **Візуальна інтеграція в реальну кімнату:**
   - Аналітичний ізотропний feathering краю (`u_featherPx = 1.5`) через `sqrt(dx*dx + dy*dy)` і безпечний `smoothstep(0.0, fw, ...)` + відсікання за горизонтом (`p.z > 1e-5`).
   - Легкий ambient brightness/tint match (8–12 семплів по периметру рамки з існуючого CV canvas, EMA `alpha = 0.08`, підмішування 20–25%) + легкий `blackLift = 0.015` під матовість LCD.
5. **Обов'язковий захист від багів iOS Safari / Android Chrome:**
   - `<video autoplay playsinline webkit-playsinline muted>` тримати в DOM з `width: 2px; height: 2px; opacity: 0.001` (ніколи не `display: none` і не `opacity: 0`!).
   - Обробники `webglcontextlost` / `webglcontextrestored`, `visibilitychange` recovery та watchdog для `requestVideoFrameCallback` (якщо тиша > 150 ms на iOS Safari → фолбек на `rAF`).
   - `getUserMedia` завжди через `ideal` (ніколи `exact`), `1280×720 @ 60fps`, на Android Chrome спроба `advanced: [{ focusMode: 'continuous' }]`.
