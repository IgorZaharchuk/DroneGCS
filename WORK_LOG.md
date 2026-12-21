# DroneGCS — журнал работ

> Единая точка фиксации состояния проекта: что сделано, что проверено, что осталось и откуда продолжать. Обновлять этот файл после каждого существенного этапа, коммита, результата CI и проверки на устройстве.

## Текущее состояние

- Дата последнего обновления: 2026-12-21.
- Репозиторий: `IgorZaharchuk/DroneGCS`.
- Рабочая ветка: `feature/testlab-production-parity`.
- HEAD на момент записи: `38fda2597d951beda61b31b510904f2b6d553c57`.
- PR: #15, draft, открыт; base — `feature/production-gpu-gmc-yolo26`.
- Слияние запрещено без отдельной команды пользователя: «сливаем».
- Сборки Android выполняются GitHub Actions; локальная Android/NDK-сборка не требуется.
- Устройство для основной проверки: Samsung Galaxy Z Fold 7 (SM-F966B, Snapdragon 8 Elite / SM8750, Android 17). S21+ Exynos 2100 — вторичная совместимость.

## Последний этап: raw UVC → YUYV → Vulkan / HTP

### Сделано в коде

1. Добавлен raw callback в upstream AUSBC/libuvc через идемпотентный патч `scripts/patch_uvc_raw_callback.py`, вызываемый из `scripts/prepare_uvc.sh`.
2. Native callback вызывается на capture thread, а не preview thread. JNI передаёт DirectByteBuffer на время callback; Kotlin синхронно копирует кадр в собственный ограниченный пул. Это **не zero-copy**.
3. Поддержаны два входных случая:
   - MJPEG → native decode → YUYV → raw callback;
   - YUYV → raw callback.
4. Для Test Lab старый NV21 AI-путь отключён: нет NV21 callback, NV21 ByteArray-копии или fallback на прежний AI pipeline. Сохраняется только инфраструктура AUSBC, необходимая для USB discovery/permissions, negotiation, preview и lifecycle.
5. Production сохраняет прежний NV21 callback-путь. Разделение сделано по package name, поскольку AUSBC и `UvcCaptureActivity` используются обоими приложениями. CameraX/Production pipeline не переводился на новый путь.
6. В Test Lab добавлен ограниченный пул из трёх direct YUYV buffers; malformed frames и занятый пул обрабатываются отказом/дропом, без исключений из JNI callback.
7. Добавлена прямая обработка packed YUYV в Kotlin reader и Vulkan YUV→CHW FP32 preprocessor; далее используется существующий one-copy FastRPC → Qualcomm HTP.
8. Добавлен YUYV GMC путь: GPU извлекает luma из packed YUYV с pixelStride=2. Старый Production JNI/Kotlin API остаётся и вызывает прежний режим pixelStride=1.
9. Добавлены тесты layout/stride/ByteBuffer position, BT.601 sample и проверки некорректной ширины для YUYV.
10. В `app/build.gradle.kts` и `testlab/build.gradle.kts` добавлена прямая зависимость `:libuvc`: API raw callback не был доступен app-модулям через implementation-зависимость libausbc.
11. Cache key GitHub Actions учитывает `scripts/patch_uvc_raw_callback.py`, чтобы изменение upstream-патча инвалидировало кэш подготовленного AUSBC.

### Важные архитектурные ограничения

- В Test Lab старый NV21 AI путь **не оставлять даже как fallback**.
- Native frame memory действительна только во время callback. Kotlin обязан синхронно копировать в ограниченный собственный pool до возврата из callback.
- Не заявлять zero-copy.
- Не блокировать preview thread тяжёлым копированием; callback выполняется на capture thread.
- Не менять Production/CameraX ради экспериментов Test Lab.
- Не добавлять промежуточный NV21 или Bitmap в UVC AI pipeline.
- Не размножать модули без необходимости.

## Последние коммиты

| Commit | Содержание |
|---|---|
| `23186ae4671216e3ce44e8666041fc18639b1408` | Начальная native raw UVC callback инфраструктура |
| `235dab2378a9a359b3aae9e64bd8ed178eb34b8d` | Test Lab raw UVC path, Vulkan YUYV и интеграция |
| `8c9436dbf6af0044da8dda91aaf13521e49aa051` | Изоляция Production/Test Lab и cache key |
| `2212282724492ad923b3b2377e06690ffe77e4f5` | Валидация frame pool и GMC bounds |
| `2f03c2dfa8af46ac76156671e3ae062b96ee0583` | Перенос raw callback на capture thread |
| `38fda2597d951beda61b31b510904f2b6d553c57` | Прямая зависимость libuvc в app/testlab |

Также ранее в ветке были YUYV reader/layout тесты (`568782c`) и Kotlin fallback-подготовка (`1882c42`); актуальная архитектура Test Lab использует raw YUYV, а не NV21 fallback.

## CI / сборки

- Workflow run #1034 (`50888158976`) — успешно прошёл для базовой native raw callback инфраструктуры.
- Workflow run #1035 (`50889876484`) — упал на Kotlin compile: `IRawFrameCallback` не был виден через транзитивную зависимость. Причина исправлена прямой зависимостью `:libuvc` в app и testlab.
- Runs #1036–#1039 отменялись при постановке более новых коммитов.
- Последний run #1040 (`50891203432`), HEAD `38fda259...`: на последней проверке **in progress**. Шаги экспорта моделей 1–9 завершились успешно; шаг 10 `Export and verify YOLO26n W8A8 960/1280 P3 models` выполнялся. APK ещё не подтверждены.
- Проверять итог #1040 через GitHub Actions jobs; при ошибке получить job logs и исправить причину. Не считать сборку успешной, пока conclusion не станет `success`.

## Что сделать дальше — актуальный TODO

### P0 — завершить проверку сборки
- [ ] Дождаться завершения CI #1040 и проверить итог всех jobs/steps.
- [ ] Если CI упадёт — изучить точный job log, исправить и дождаться нового полного успешного workflow.
- [ ] Убедиться, что оба APK (DroneGCS и Test Lab) опубликованы как artifacts.
- [ ] Проверить, что в Test Lab APK новый raw UVC путь действительно собран, а Production APK сохраняет старое поведение.

### P1 — физическая проверка на Z Fold 7
- [ ] Установить Test Lab APK на Galaxy Z Fold 7.
- [ ] Проверить USB attach/detach/reconnect, permissions и lifecycle.
- [ ] Проверить MJPEG input: native decode → YUYV raw callback → pool → Vulkan → HTP.
- [ ] Проверить native YUYV input: raw callback → pool → Vulkan → HTP.
- [ ] Подтвердить, что Test Lab не регистрирует legacy NV21 callback и не создаёт NV21/Bitmap промежуточные кадры.
- [ ] Проверить FPS, dropped frames, frame age, capture-thread callback duration, pool exhaustion и стабильность preview.
- [ ] Проверить GMC YUYV: 400 corners, valid LK pairs, identityFallback, RANSAC/camera-motion accuracy.
- [ ] Проверить отсутствие регрессии Production на отдельной установке/сборке.

### P2 — последующая оптимизация
- [ ] Снять повторяемые замеры на контролируемой температуре устройства; отдельно учитывать thermal throttling.
- [ ] Разобрать end-to-end frame age и capture FPS, не делать вывод только по AI inference latency.
- [ ] Продолжить GMC GPU profiling: LK (сейчас известный крупный bottleneck), corner selection/sorting (сравнить hierarchical/local top-K и radix с текущим bitonic), corner distribution, valid flow и RANSAC.
- [ ] Проверить возможность реального overlap GPU/HTP и Vulkan queues измерениями, а не предположениями.
- [ ] Исследовать GPU-параллелизм шире GMC: preprocessing, NMS/postprocessing, P3/tracker и другие совместимые стадии.
- [ ] Все эксперименты выполнять только в Test Lab; production detector/guidance и CameraX не менять.

## Известные ориентиры производительности (предыдущий замер)

Один из последних замеров на Z Fold 7:
- Capture / AI: 11.4 FPS; frame age: 181.7 ms.
- Sensor→analyzer: 91.6 ms.
- YOLO26n W8A8 1280 / HTP: 90.0 ms по внешнему измерению; внутренние стадии HTP: prep 3.12, write 4.01, run 13.88, read 1.40 ms.
- GPU GMC: 61.96 ms; LK: 52.10 ms; sort/select: 4.39 ms; corner: 2.79 ms.
- E2E: 90.31 ms; cpuFallback=false.
- Thermal status был SEVERE — сравнивать следующие бенчмарки только с фиксацией термального состояния.
- Эти цифры — исторический ориентир, не результат текущего raw UVC пути.

## Правила ведения журнала

- После каждого существенного изменения добавлять запись с датой, кратким описанием, commit SHA и результатом CI.
- Отдельно помечать: сделано в коде, подтверждено CI, проверено на физическом устройстве. Не смешивать эти статусы.
- При обнаружении ошибки фиксировать причину, исправление и ссылку/номер workflow.
- После завершения задачи переносить её из TODO в журнал завершённых работ; не удалять историю.
- Перед началом следующего этапа сверять этот файл с фактическим HEAD, PR и Actions, чтобы не повторять работу и не выдавать предположение за проверенный факт.
- Не сливать PR #15 без явной команды пользователя «сливаем».
