## 2027-01-01 — Camera viewing orientation and object-control hit area

### Implemented
- CameraAiTestActivity now requests fixed `SCREEN_ORIENTATION_LANDSCAPE` instead of `SCREEN_ORIENTATION_SENSOR_LANDSCAPE`; the Test Lab manifest also declares `screenOrientation="landscape"`. This disables sensor-driven switching between landscape directions and prevents portrait sensor rotation while viewing CameraX/UVC/file video.
- Expanded the invisible tap hit area around each tracked detection independently of its visible bounding box. The minimum hit target is adaptive: max(72 dp, 12% of the shorter viewport side), capped at 20% of that side. The selected candidate is the hit target whose object centre is nearest the tap, reducing ambiguity when targets are close.
- Existing visible detection boxes, selected-object highlight, video SurfaceControl output, AI input/cadence, GMC/LK and tracker are unchanged.
- Changes are Test Lab-only; Production and `main` remain untouched.

### Verification
- Implemented: source changes on `feature/testlab-buffer-output-experimental`.
- CI-passed: pending.
- Physical-device-verified: pending on Galaxy Z Fold 7, both cover and inner displays. Need verify fixed landscape posture behavior and practical tap selection with small/nearby objects.
- Camera rendering glitches are not diagnosed from this report alone; archive/log evidence is still needed to identify whether any remaining issue is source capture, SurfaceControl presentation, or overlay geometry.

## 2027-01-01 — Automatic rooted SurfaceFlinger capture for HWC diagnostics

### CI follow-up
- Android CI #1825 failed at `:testlab:compileDebugKotlin` because the prior Test Lab cleanup had emptied `CameraAiTestActivity.companion object` while the activity still referenced its video-viewing timeout and saved-state constants. Restored only the three still-required constants; obsolete A/B cadence constants were not restored.
- This compile fix and the automatic SurfaceFlinger capture implementation are awaiting the next CI run.

### Implemented
- Removed the manual SurfaceFlinger/Perfetto paste field from Test Lab.
- The SurfaceControl probe now exposes its exact generated layer name while the layer is still attached and visible.
- Test Lab uses the existing RootCore/KernelSU privileged session to run the fixed, read-only `dumpsys SurfaceFlinger` command. It does not invoke a shell with user-provided input and does not write sysfs, change clocks, or alter display settings.
- Root capture has an 18-second process timeout and a 768 KiB output cap of 300 KiB for Binder safety. The raw output is saved as `surfaceflinger-dump.txt` and included in the Test Lab ZIP.
- The analyzer checks only the exact generated probe layer. It reports explicit DEVICE evidence only when the dump contains a matching composition token; missing or ambiguous output remains inconclusive.
- Root unavailable/permission denied, command timeout, non-zero exit, truncated output, missing layer, and DEVICE-not-proven remain distinguishable in the log/capture metadata.

### Verification
- Implemented: source changes on `feature/testlab-buffer-output-experimental`.
- CI-passed: pending.
- Physical-device-verified: pending; KernelSU authorization, SurfaceFlinger output format, and DEVICE visibility must be checked on the Fold 7.
- This remains Test Lab-only. Production does not depend on root.

## 2026-12-31 — Permanent signing-key bootstrap and APK version patch

### Implemented
- Added manual-only workflow `.github/workflows/create-keystore.yml` on `feature/adaptive-tracking-lk-quarantine`.
- The workflow uses GitHub-hosted JDK 17; no Java installation on the VDS is required.
- It generates one permanent RSA-4096 PKCS12 keystore with alias `dronegcs-release`, random independent store/key passwords, and packages the keystore plus a `GITHUB_SECRETS.txt` handoff file into a private GitHub Actions artifact with 1-day retention. The artifact contains private signing material and must not be shared or committed.
- Production and Test Lab `versionName` now derive from the GitHub Actions run number as `0.1.x`; each new workflow run increments x by one. Existing `versionCode` remains monotonic using run number and run attempt.
- Stable release signing remains gated on the four GitHub Actions secrets. No secret values have been configured by this change.

### Verification
- Implemented: workflow and Gradle source changes committed.
- CI-passed: pending; the one-time key-generation workflow has not yet been dispatched, and Android release build has not been run with the new key.
- Physical-device-verified: not verified.
- This change is included in PR #25; merge is pending review and CI.
- Next: manually run `Create permanent Android signing key` on this branch, download the one-day artifact securely, add its four values as Actions secrets, then run Android CI. Preserve an offline backup of the keystore and credentials before artifact expiry.

## 2026-12-31 — Fix Vulkan GMC candidate overflow

### Implemented
- Candidate compaction remains bounded to the allocated 32768-record buffer: atomic counter records the raw number of thresholded local maxima, while writes occur only for slots below 32768.
- Candidate sort continues to operate on the full fixed 32768-record array; the command buffer zero-fills that array before compaction, so unused entries remain deterministic and cannot expose stale frame data.
- Candidate-select now computes `clampedCount = min(rawCount, 32768)`. It selects from the bounded sorted list even when the raw counter exceeds capacity; NaN padding is emitted only for indices beyond the clamped count.
- Host LK point count is derived from the exact select contract, `min(clampedCount, 128)`, rather than treating overflow as zero. The 128 × 5-float Rust flow ABI and existing GPU LK stage are unchanged.
- GMC trace now reports `rawCandidateCount`, `clampedCandidateCount`, and `finiteSelectedPoints` separately.

### Verification
- Implemented: candidate-select shader, native host count/trace.
- Static source review: candidate buffer is zero-filled before compact, fixed 32768 sort remains safe, select clamps before indexing, and only the selected 128 XY slots feed existing LK.
- CI-passed: pending.
- Physical-device-verified: not yet verified on Galaxy Z Fold 7.
- `main` untouched; no PR or merge created.

---

## 2026-12-30 — Adaptive tracking / LK quarantine: source audit

### CI baseline
- Android CI run #1776 (`52787904986`) completed successfully on the ADPF branch. Job `Build Production and Test Lab release APKs` concluded `success`; unit tests, Production/Test Lab Release APK builds, native compile checks, and APK uploads all completed. This confirms the validated source at the run's head commit; it does not constitute Fold 7 runtime verification.

### New work branch
- Created `feature/adaptive-tracking-lk-quarantine` from `feature/adpf-gpu-workload-hints` at commit `b72b484a448124495e4aeb0350f18c937ff4346f`.
- `main` is untouched; no PR or merge created.

### Findings that constrain implementation
- The existing GMC path already runs one GPU Lucas–Kanade stage over up to 128 globally selected corner points. Native output rows are `prevX,prevY,currentX,currentY,valid`; coordinates are converted to the nominal half-resolution source coordinate system before returning to Kotlin.
- The existing output buffer passed by `VisDroneDetector` is 400×5 floats, while the actual LK dispatch is capped at 128 selected points. No second LK module or per-candidate LK dispatch is necessary or allowed.
- Current LK export does not expose a per-point forward/backward error. Candidate evidence must use fields actually exported (validity, point displacement/coherence and spatial support) plus repeated YOLO observations/class history; do not claim FB-error filtering unless the native contract is explicitly extended and measured.
- Existing `AdaptiveCvCadenceController` defaults to 50 ms tracker interval in search and 66.67 ms when stable (nominally 20→15 Hz), and still contains an optional fixed-rate A/B mode. That is not the desired final adaptive-only policy.
- Existing cadence boost is triggered by aggregate GMC motion magnitude, while raw unmatched YOLO candidate classes are diagnostic-only. The next design must ensure candidate count/quality never drives tracking cadence; cadence inputs should be confirmed-track state and LK evidence associated with those tracks, not raw detector clutter.
- `SharedAiPipeline.shouldAcceptFrame()` gates the complete CV frame path, so raising tracker/GMC cadence to source-frame rate means accepting every source frame during confirmed-track urgency. Detector scheduling remains a separate decision.
- Current Rust tracker can create internal track IDs from raw YOLO candidates and has its own visibility/reporting logic. Quarantine must be applied before unconfirmed candidates are admitted as births to the confirmed tracker/overlay path; hiding only the final UI rectangle would still let clutter consume tracker work and influence lifecycle.
- Candidate quarantine should be a bounded, serial state machine on the existing inference/postprocess path. It must not create per-candidate executors, jobs, or additional LK work. First-seen candidates remain completely absent from overlay and target selection until confirmed.

### Status
- Implemented: branch created; source audit completed. No runtime behavior changed in this audit.
- CI passed: #1776 passed for its validated source head; this new branch has not yet been built.
- Physical-device verified: not verified.
- Next implementation slice: add a bounded candidate-quarantine component with deterministic unit tests, consuming existing GMC LK rows and repeated detector observations; wire it before Rust tracker births. Then revise adaptive cadence to use confirmed-track motion/LK quality only, permit per-source-frame processing under urgency, and remove fixed-rate reference mode from the active product controller. Update diagnostics and WORK_LOG with exact implemented/CI/device status.
- Preserve fail-closed target architecture and dedicated GMC/YOLO/Present queue routing. Do not introduce compatibility or fallback paths.

---

## Следующий этап — адаптивный cadence и LK-based quarantine для новых детекций (2026-12-30)

### Архитектурные требования пользователя — зафиксировано, реализация не заявляется

- Разделить систему на два независимых адаптивных контура:
  - **Сопровождение:** GMC + существующий LK + Tracker. Частота определяется только состоянием подтверждённых треков, их скоростью/движением и качеством LK. При необходимости обновление допускается на каждом доступном кадре; при стабильном сопровождении частота автоматически снижается.
  - **Обнаружение:** YOLO работает по собственной адаптивной логике. Новые детекции не должны сами по себе повышать cadence трекера или форсировать дополнительные запуски YOLO.
- Количество новых детекций, в том числе сотни ложных срабатываний, не должно влиять на частоту вычислений контура сопровождения.
- Неподтверждённые кандидаты не создают отдельных LK/GMC/tracker задач и не конкурируют с подтверждёнными треками за вычислительные ресурсы.
- Для карантина новых объектов переиспользовать **уже существующий LK** в текущем GMC/tracking pipeline; второй независимый LK-модуль и дублирующий расчёт не добавлять.
- Длительность карантина адаптировать по качеству и устойчивости уже доступных LK-наблюдений, с учётом согласованности движения с GMC и повторных детекций. Не вводить фиксированное правило на 5–8 кадров.
- Первое обнаружение и весь период карантина полностью невидимы в пользовательском overlay: не рисовать рамку, подпись или маркер; не разрешать выбор цели и tap-to-follow.
- После подтверждения кандидат впервые становится видимым и допускается в обычное сопровождение. Кратковременные/нестабильные ложные детекции удаляются без появления на экране.
- Частота сопровождения повышается только из-за подтверждённых треков и реального ухудшения их состояния (например, высокая скорость или потеря качества LK), вплоть до каждого кадра; после стабилизации автоматически снижается.
- Шумовые кандидаты не должны форсировать cadence даже при массовых ложных срабатываниях. Ограничения/ранжирование кандидатов не должны приводить к слепому правилу «оставить первые N» и терять качественные реальные объекты.

### Статус
- **Specified:** требования и архитектурное разделение записаны в журнал.
- **Implemented:** нет — это план следующего этапа, исходники этим обновлением не менялись.
- **CI passed:** не запускался для этой записи.
- **Physical-device verified:** не проверено.
- Существующие правила проекта сохраняются: никаких legacy/compatibility/fallback маршрутов; при недоступности целевого пути — явная ошибка/fail-closed. GPU-задачи GMC, YOLO и Present остаются изолированными.

---

## ADPF этап 2 — worker CPU accounting и Present GPU timestamps (2026-12-30)

### Implemented
- GMC, YOLO Vulkan-preprocess и Rust tracker workers измеряют CPU duration непосредственно на своих executor threads через `Debug.threadCpuTimeNanos()`. Значения привязаны к текущему frame result; CPU не выводится как `wall-GPU`.
- ADPF CPU duration теперь учитывает измеренный inference caller + GMC + YOLO preprocess + tracker CPU. Для Android WorkDuration aggregate CPU duration ограничивается frame work-period wall duration.
- В Vulkan video-present command buffer добавлены timestamp queries вокруг GPU rendering. Query pool создаётся вместе с presentation resources, очищается и переиспользуется после завершения предыдущего presentation fence; измерение пропускается, если queue family не поддерживает timestamps.
- Последний завершённый Present GPU interval выводится отдельно как `presentGpuIntervalMs`.
- Present interval пока **не включается** в ADPF `actualGpuDuration`: текущий JNI present contract не передаёт frame sequence/timestamp, поэтому последний завершённый present нельзя достоверно сопоставить с текущим ADPF frame. Это telemetry-only, а не ложная корреляция.
- Capture/UVC copy CPU также пока не включён: он выполняется до `VideoFrame.receivedAtNs`/preprocess work period и требует отдельной инструментализации capture source, чтобы правильно привязать CPU sample к frame.

### Проверка и статус

### CI trigger attempt
- Temporary push trigger was enabled only for commit `d8ef271c5484a76b4aebeebd02971b0e49b824c2`, then immediately removed in commit `69eec03d1fdff22513045aaac55e976e09524af4`.
- GitHub Actions run #1774 (`52785507430`) was created but completed `failure` with `total_count=0` jobs. No build job ran, so this is **not** a Kotlin/C++ compiler result and provides no compile validation.
- Verified current workflow YAML is restored to `workflow_dispatch` only. No persistent push trigger remains.
- Implemented: commits `4a46b58`, `56e2412`, `e93b6d7`, `7647370`, `f7c988c`, `f0ed12f` в `feature/adpf-gpu-workload-hints`.
- Static source review: Kotlin worker samples и native query-pool lifecycle добавлены; **компиляция ещё не подтверждена**.
- CI passed: **не проверено**. Android workflow остаётся manual-only; workflow_dispatch через доступный GitHub action connector недоступен.
- Physical-device verified: **не проверено**. Нужен Fold 7 прогон, где одновременно видны `gmcGpuIntervalMs`, `yoloGpuIntervalMs`, `presentGpuIntervalMs`, `adpfWorkerCpuNs`, `cpuNs`, GPU MHz и frame sequence.
- Следующий P2: добавить frame-correlated capture/copy CPU accounting и передавать frame identity в presentation telemetry; только после этого решать, можно ли включать Present GPU duration в ADPF WorkDuration без двойного учёта overlap.

## Этап 2026-12-30 — ADPF GPU workload reporting (P1)

### Реализовано в ветке `feature/adpf-gpu-workload-hints`
- Новая ветка создана от `feature/gpu-queue-isolation-experiments`; `main` не затронут.
- Добавлен `AdpfGpuWorkloadSession` в `:ai-backend-litert`. Используется публичный Android API `PerformanceHintManager` и API 35 `WorkDuration` / `reportActualWorkDuration(WorkDuration)`.
- Целевой бюджет ADPF: **13,333,333 ns** (60 Hz с 20% резервом относительно 16,67 ms frame budget). Это performance target, а не установка фиксированной частоты.
- Сессия включает долгоживущие GMC Vulkan, YOLO Vulkan и Rust postprocess worker TID; inference worker добавляется через `Session.setThreads()` при первом prepared inference.
- GPU duration берётся только из реальных Vulkan timestamp-полей `gmcGpuIntervalMs` и `yoloGpuIntervalMs`. CPU duration передаётся как 0 (не измерялась), а не выдумывается из wall time. Полный цикл измеряется от `preprocessStartedNs` до завершения результата.
- Если ADPF session или валидные GPU timestamps недоступны, записывается явный статус; root/sysfs фиксация частоты, dummy workload и fallback-маршруты не добавляются.
- Test Lab передаёт application context в VisDrone backend. ADPF статус и отчёт на каждый CV frame попадают в `cv_frame_result` diagnostics.
- В публичном Android Java API нет `MODE_GPU_LOAD_UP`; реализация не использует несуществующий метод.

### Статус проверки
- Implemented: commits `079277a`, `2888b00`, `2f5b804`, `500dca4`, `f38ddb2`, `a2a8b77` в `feature/adpf-gpu-workload-hints`.
- CI passed: **не проверено**. Временный push-trigger включался и сразу возвращён к manual-only; для trigger commit GitHub Actions run не появился. Android compile/build ещё не подтверждены.
- Physical-device verified: **не проверено**. Нужен Fold 7 прогон с ADPF status, GPU clock, GMC/YOLO GPU intervals, pipeline wall/frame age, температурой и током.
- Ограничение: WorkDuration GPU reporting зависит от реализации ADPF/HAL прошивки; наличие Android API само по себе не доказывает, что Samsung HAL изменит GPU DVFS. Проверять только по фактической частоте и длительности GPU.

# DroneGCS — журнал работ

> Единая точка фиксации состояния проекта: что сделано, что проверено, что осталось и откуда продолжать. Обновлять этот файл после каждого существенного этапа, коммита, результата CI и проверки на устройстве.

## Этап 2026-12-30 — Vulkan dedicated presentation queue (P0)

### Аудит и уточнение логов
- В `vulkan_yuv_preprocessor.cpp` поле `computeQueueCount=2` формируется литералом и означает две compute-очереди: GMC index 0 и YOLO preprocessing index 1. Оно **не** сообщает общее число очередей, созданных для VkDevice.
- Для family 0 число доступных очередей отдельно выводится как `family0AvailableQueueCount`, а число запрошенных — как `family0RequestedQueueCount`. При наличии минимум трёх очередей исходник запрашивает три.
- До правки очередь index 2 уже была первым кандидатом present, но оставался опасный fallback: GMC queue 0 предварительно назначалась как `presentationQueue`, а оба submit-пути подменяли отсутствующую presentation queue на GMC queue.
- `presentationQueueFamily` и `presentationQueueIndex` уже выводились в событии `SWAPCHAIN_READY`; теперь они дополнительно включены в GMC timing trace.

### Сделано в исходниках
- Удалено предварительное назначение GMC queue как presentation queue; начальное состояние — `VK_NULL_HANDLE` / `UINT32_MAX`.
- Сохранён приоритет family 0 / queue index 2, если эта очередь создана и family поддерживает GRAPHICS. Очереди GMC 0 и YOLO 1 исключены из списка кандидатов; отдельная graphics family остаётся допустимым вариантом.
- Удалён queue-0 fallback из video-present и clear-present submit paths. При отсутствии отдельной очереди возвращается явный FAIL.
- Обычные submit/present операции продолжают использовать mutex конкретной очереди через `queueSubmitMutexFor`. `QueueSubmitLocks` оставлен для операций ожидания/замены/уничтожения presentation resources, где выполняется `vkDeviceWaitIdle`.
- В GMC timing trace добавлены фактические `presentationQueueFamily` и `presentationQueueIndex`; добавлен комментарий, фиксирующий семантику `computeQueueCount=2`.
- Проверка dedicated queue выполняется до `vkAcquireNextImageKHR` в video-present и clear-present путях: fail-closed не оставляет уже acquired swapchain image в незавершённом состоянии.

### Статус проверки
- Implemented: source commits `68aaaee32a70969c2e2d107b59ee9fded557dd13` и `b6c357ad0f329d0b4c454236c1d435b7f9df110e` в ветке `feature/colab-training-auto-recovery`.
- CI passed: **не проверено**. Workflow Android настроен на ручной запуск; сборка не запускалась.
- Server verified: GitHub source update подтверждён; компиляция/тесты на сервере не выполнялись.
- Physical-device verified: **не проверено**. Нужен Fold 7 runtime прогон с подтверждением `presentationQueueIndex=2` (либо отдельной graphics family), отсутствия fallback, GMC/YOLO intervals, queue wait, GPU MHz и present-CB timing.
- A/B present ON/OFF уже выполнен ранее по сообщению пользователя; повторять его для доказательства самого факта регрессии не требуется. Новый контроль должен сравнить present ON на отдельной очереди с историческим ON и OFF на сопоставимых сборках.
- Прогноз GMC 3–6 ms и queue_wait <15 ms остаётся гипотезой, не критерием подтверждённого результата.

### Следующие этапы
- [ ] P1: overlay geometry fallback при потере swapchain; проверить rotation/crop/scale и добавить `geometry_source`.
- [ ] P2: tracker noise — запрет spawn из low-score recovery, min-box, cross-class NMS, геометрический tie-break и ограниченный recovery pool с диагностикой.
- [ ] P3: измерить CPU time/migration/frequency copy-thread; только затем менять приоритет. GPU deinterleave — отдельная задача с проверкой реального buffer import/lifetime/synchronization.
- [ ] P4: адаптивный cadence после P2; не вводить фиксированные режимы T/D.
- [ ] P5: исследовать AHB sampled-image только после P0 runtime measurement и проверки реального backing storage USB source.
- [ ] Для каждого этапа отдельно фиксировать source, CI, server и physical-device status; не заявлять ускорение без измерения.

## Текущее состояние

- Дата последнего обновления: 2026-12-30.
- Репозиторий: `IgorZaharchuk/DroneGCS`.
- Рабочая ветка для текущего P0: `feature/colab-training-auto-recovery`.
- Последний source commit P0: `b6c357ad0f329d0b4c454236c1d435b7f9df110e`; документация обновлена отдельными commit `cdf06fc34e9c6cccbc3dee64708166d69247553d` и `f44e3d982763c40542aabf25a2eb81ff16da8947`.
- PR #22 остаётся Draft/open и не слит; `main` не изменялся. Слияние запрещено без отдельной команды пользователя «сливаем».
- Android CI workflow `.github/workflows/android.yml` — только `workflow_dispatch`; постоянный push-trigger запрещён.
- Сборки Android выполняются GitHub Actions; локальная Android/NDK-сборка не требуется.
- Устройство для основной проверки: Samsung Galaxy Z Fold 7 (SM-F966B, Snapdragon 8 Elite / SM8750, Android 17). S21+ Exynos 2100 — вторичная совместимость.

## Этап 2026-12-26 — устранение задержек MediaCodec video-file и исправление измерения GPU overlap

### Сделано в исходниках (CI и устройство ещё не проверены)

1. `VirtualVideoSource`: вместо миллионов абсолютных `ByteBuffer.get(index)` для каждого кадра используется bulk row copy для pixelStride=1 и bulk row read + stride extraction для interleaved chroma.
2. Добавлен ограниченный пул direct YUV plane buffers (максимум 32 MiB pooled capacity). Буферы возвращаются в пул только из `VideoFrame.close()`, то есть после завершения всех shared-frame leases; двойное освобождение защищено AtomicBoolean.
3. В диагностику источника добавлены allocation/reuse/pooled-bytes counters. Это направлено на снижение CPU overhead и churn direct/native memory при 1080p playback.
4. В Test Lab добавлены lifecycle-события `onPause`, `onStop`, `onDestroy` и явный `SurfaceHolder.surfaceDestroyed` с состояниями finishing/configuration change, Surface validity и счётчиками кадров. Периодический video-file progress теперь содержит playback lag, состояние Surface и source timing summary.
5. GPU overlap больше не сравнивает только два глобальных последних timestamp-интервала. Native runtime хранит bounded history до 256 GMC/YOLO dispatch intervals с уникальными dispatch IDs, GPU ticks, valid bits, timestamp period, host submit и fence-wait timestamps.
6. Пересечение GMC↔YOLO рассчитывается по всем сопоставимым cross-queue парам в rolling 5-second window. Несопоставимые timestamp domains и неоднозначные wrap intervals исключаются и отражаются отдельными counters/reasons. Отображаются числа событий/пар, dispatch IDs и host submit/fence-wait durations.
7. Не менялись видеогеометрия, shader/presentation path, CENTER_CROP, rotation, viewport, object overlays, GMC/YOLO алгоритмы, HTP, tracker, cadence и queue selection. GMC остаётся на Family 0 Queue 0, YOLO preprocessing — на Family 0 Queue 1; fallback не добавлялся.
8. Исправлена обработка неуспешного YOLO timestamp query: невалидные нулевые интервалы не попадают в rolling history.

### Проверки

- Implemented: изменения внесены в `VirtualVideoSource.kt`, `CameraAiTestActivity.kt` и `vulkan_yuv_preprocessor.cpp`; WORK_LOG актуализирован.
- CI run #1700 (`51916662125`) создан на push-коммите `387850b650625392bcbf74db4a524261c8b4e3f8`; на момент записи выполнялись unit tests. Он содержит код до последней корректировки: YOLO timestamp interval теперь записывается в историю только при успешном `vkGetQueryPoolResults`; точный latest HEAD требует отдельной сборки.
- CI passed: **не подтверждено**; результат #1700 ожидается, точный latest HEAD требует повторного запуска после завершения #1700.
- Physical-device verified: **не проверено**. Нужны повторные длительные video-file runs на Galaxy Z Fold 7 и новый диагностический ZIP.
- Причина предыдущего lifecycle завершения пока не доказана. Новые lifecycle-события должны отличить реальный Surface/Activity lifecycle transition от пользовательского выхода; оптимизация plane copy/pool должна проверить влияние на throughput и stale drops.
- Нулевой GPU overlap до новой сборки не считается достоверным доказательством сериализации. Новый rolling-history metric ещё требует Fold 7 runtime measurements.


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
- Исторический CI #1041 (`50892236440`), commit `9c7e54a`: completed/success; это старая базовая сборка, не текущая проверка ветки.
- CI #1352 (`51259849599`), commit `3c648621`: completed/success; содержит автоматическое встраивание pinned W8A8 model package, но не последние изменения GMC.
- CI #1353 (`51263132766`), commit `3463814`: проверяет GMC Y-plane и строгий GPU evidence gate; на момент обновления WORK_LOG ещё in_progress.
- CI #1354 (`51263252883`), commit `dc16d342`: workflow создан для исправления timestamp parser; на момент обновления WORK_LOG pending.
- Ни #1353, ни #1354 пока не подтверждены как успешные сборки. Устройство Fold 7 требует отдельного live UVC W8A8 PASS; виртуальный клип/FP32 benchmark этого не заменяет.

## Что сделать дальше — актуальный TODO

### P0 — закрыть live VisDrone/W8A8 и ABI evidence
- [ ] Дождаться успешного CI для HEAD после коммита `dc16d342`; проверить оба APK и native compile.
- [ ] На Z Fold 7 выполнить live UVC PASS именно для импортированного W8A8 package / 1024 input (не принимать старый FP32 virtual-video архив как замену).
- [ ] Зафиксировать модель profile/SHA, HTP init, фактические HTP stage timings, detector output [1,14,21504], P3 [1,128,128,128], 512 descriptor values/detection и tracker result.
- [ ] Добавить/проверить сквозной Kotlin → JNI → Rust test для VisDrone descriptor length 512. Rust сейчас принимает 256 legacy и 512 VisDrone; unit tests на 512/511 уже есть.
- [ ] Исправить и покрыть тестом разбор Vulkan timestamp string: первый stage начинается после `gpuTimestampMs=`, а не в начале строки.
- [ ] Вывести GPU current/max frequency рядом с GMC metrics; недоступные значения оставлять N/A, не подменять нулём.

### P1 — GMC latency и достоверность метрик
- [ ] Снять baseline 400 pairs / WIN=21 на одинаковом клипе и температурном состоянии.
- [ ] Отдельным фактором испытать 400→128 pairs с mask detection boxes; не менять WIN=21 одновременно.
- [ ] Сохранять LK valid pairs, GPU dispatch/timestamps, GPU busy/frequency и thermal рядом с GMC wall time.
- [ ] Проверить, что HTP prep/write/run/read в benchmark CSV заполняются; пустые поля не трактовать как нулевую длительность.
- [ ] Рассматривать GPU/HTP overlap только после получения корректных baseline и раздельных stage timings; текущий detect() выполняет GMC и HTP последовательно.

### P2 — поле зрения и продуктовая готовность
- [ ] Сравнить bottom-centered 1024 crop с full-frame/multi-ROI на obstacle сценариях; не менять live crop без GT/latency сравнения.
- [ ] Получить object-GT track metrics хотя бы для одного размеченного клипа; REAPPEARED proxy не считать MOTA/IDF1.
- [ ] Разгрузить UvcCaptureActivity только при наличии конкретной границы ответственности; не дробить код на мелкие модули.
- [ ] Сохранить изоляцию Test Lab/Production и не менять Production CameraX/NV21 путь ради Test Lab экспериментов.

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


## Этап 2026-12-21 — CI #1041 и аудит native optimization flags

### CI подтверждён
- Run #1041 (`50892236440`), commit `9c7e54a`, branch `feature/testlab-production-parity`: completed / success, attempt 1.
- Job `Build debug and Test Lab APKs`: все шаги success; оба APK опубликованы artifacts.
- PR #15 открыт; base — `feature/production-gpu-gmc-yolo26`, не `main`. Не сливать без команды «сливаем».
- Это JVM/Rust unit tests и сборка, не instrumented-тесты и не исполнение на Fold 7.

### Debug / -O0 hypothesis
- Проверены `app/build.gradle.kts`, `ai-preprocess/build.gradle.kts`, `testlab/build.gradle.kts`: явного CMAKE_BUILD_TYPE override нет.
- `ai-preprocess/src/main/cpp/CMakeLists.txt` задаёт для `dronegcs_yuv_preprocess` явный `-O3 -ffast-math -fno-exceptions -fno-rtti`. В target входят `vulkan_compute_backend.cpp` и `vulkan_yuv_preprocessor.cpp`, а также остальные native preprocessing/GMC orchestration sources из `add_library`.
- Поэтому предположение, что основной native target автоматически остаётся на `-O0` из-за Debug variant, не подтверждается CMake декларациями. Parity-sensitive YUV sources отдельно используют `-fno-fast-math;-ffp-contract=off`; reducer — `-fno-fast-math`. GLSL compute shaders компилируются `glslc -O`.
- Остаётся проверить фактические compiler invocations: CMake зависимости LiteRT/Abseil/FlatBuffers могут иметь собственные Debug flags; также важно увидеть итоговый порядок флагов для GMC/Vulkan translation units. Для окончательной проверки нужен compile_commands.json или verbose build log из CI.

### Следующие действия
- Не менять число GMC points, resolution или stride на основании гипотезы о `-O0`; для основного native target уже явно задан `-O3`.
- Не делать Release rebuild только ради этой гипотезы, пока не проверены реальные compiler invocations.
- На устройстве отдельно измерить CPU host time, JNI/copy/synchronization, GPU timestamps и GPU wait; runtime/thermal проверка на Z Fold 7 ещё не выполнена.


## Этап 2026-12-22 — USB YUYV runtime и исправление публикации CI artifacts

### Физическая проверка — результат сообщил пользователь
- USB capture adapter VID:PID `345f:2130`, вход negotiated MJPEG 1920×1080.
- Raw callback: YUYV 1920×1080, 4,147,200 bytes; 4,306 frames, 30.1 FPS, min 29.9, median interval 33.1 ms, max 36.7 ms, long gaps 0.
- Callback duration 0.58 ms average / 4.50 ms max; App CPU 21.3%, battery temperature 33.2°C.
- AI: submitted 4,310, replaced 1,312, processed 2,997, failed/dropped 0; 3 tracks. Reported E2E 37.47 ms, HTP run 8.86 ms, GPU GMC 19.50 ms, LK 15.97 ms, 400 valid LK pairs, identityFallback=false.
- UVC PROBE/COMMIT reports 60 FPS interval, but observed callback cadence is about 30 FPS. Sensor timestamp is unavailable; 60 FPS capture is not confirmed.
- The same report still displayed old NV21/YUV_420_888 diagnostic labels. Current source at `c67d4e7` reports actual PixelFormat; verify with a fresh APK before concluding that runtime used NV21.

### CI #1045 — точная причина failure
- Run #1045 (`50901177259`), commit `c67d4e7`: Rust tests, AI/preprocessing/YOLO unit tests and both APK assemble tasks succeeded; Gradle reported `BUILD SUCCESSFUL`.
- Failure occurred only at `Upload native compile commands`: artifact path is under hidden directory `ai-preprocess/.cxx/`, while actions/upload-artifact@v4 defaults to `include-hidden-files: false`. The preceding native flags inspection had successfully read compile databases and printed actual compiler invocations; upload action then excluded the hidden path and failed with “No files were found”.
- This is a CI artifact-upload configuration bug, not an Android/Kotlin/C++ compilation failure. APK verification/upload steps were skipped because the artifact step failed.

### Исправление
- В workflow `.github/workflows/android.yml` включить `include-hidden-files: true` для native compile commands artifact. Не ослаблять native flags inspection и не превращать её в warning: фактическая проверка compiler invocations должна остаться обязательной.- После фикса дождаться полного CI success и проверить, что оба APK artifacts и native compile commands artifact опубликованы.
- До нового CI результата не считать сборку/публикацию закрытой.


## Этап 2026-12-22 — механический контроль Production/Test Lab parity

### Изменения в коде
- Test Lab больше не запускает собственную Cargo-компиляцию tracker в testlab/tracker-rust/target. Задача :testlab:preBuild зависит от единственной задачи :app:buildProductionUltralyticsTracker, а Test Lab APK получает тот же staged .so, что и Production APK.
- Добавлен scripts/check_testlab_parity.py:
  - режим resources проверяет, что каждый файл из Production app/src/main/res и app/src/main/assets существует в Test Lab по тому же относительному пути и совпадает побайтно;
  - режим tracker-apks извлекает tracker из обоих APK, требует ровно одну копию в каждом и сравнивает SHA-256.
- Workflow запускает проверку ресурсов после подготовки моделей/assets и до сборки; сравнение tracker APK выполняется после обеих сборок.
- Дополнительные исследовательские assets Test Lab разрешены: проверяется именно Production-подмножество. Это сохраняет отдельные Test Lab модели и virtual-video.

### Статус проверки
- Изменения записаны в ветку; CI и runtime ещё не подтверждены на момент этой записи.
- Требуется проверить, что имя Test Lab APK совпадает с путём workflow artifact (testlab-debug.apk), обе APK собираются, ресурсная проверка проходит, tracker SHA-256 совпадают.
- Физическая проверка на Z Fold 7 не выполнялась в рамках этого этапа.


## Этап 2026-12-22 — Release APK и восстановление диагностических логов

### Решение по сборке
- Production и Test Lab переводятся на Android Release APK; Debug APK больше не является основным полевым артефактом.
- Release оставляет диагностический код и подробные stack traces: R8/minify и shrinkResources отключены, native debug symbols сохраняются.
- APK подписывается debug signing key только для установки/полевого тестирования. Это не production signing key и не готовая публикационная подпись.
- CMake Release должен включать оптимизацию для LiteRT/Abseil/FlatBuffers; workflow проверяет фактические compile_commands.json. JVM unit tests остаются на Debug task, поскольку это отдельный тестовый этап.
- Для vulkan_yuv_preprocessor.cpp явно отключается fast-math: std::isfinite guards должны оставаться корректными.
### Диагностические логи
- Периодические USB capture/AI и CameraX AI metric events учащаются с 5 до 1 секунды. В CameraX event дополнительно записываются sensor→analyzer, analyzer→preprocess и preprocess→inference задержки, а также acquire/reject counters.
- Файл вида .pending-...-dronegcs-....log.txt — это незавершённая MediaStore-запись с IS_PENDING=1. При штатном закрытии AppFileLogger сбрасывает флаг, но при убийстве процесса/аварийном завершении closeCurrentFile не вызывается, и Android оставляет запись под временным именем.
- На следующем запуске AppFileLogger теперь ищет pending entries в Downloads/DroneGCS, добавляет маркер восстановления и пытается финализировать их, сохраняя уже записанную часть лога.
- Проверка CI и физическое поведение recovery/Release APK пока не подтверждены. После CI проверить APK на Fold 7, в том числе аварийное завершение процесса с включённым логированием и восстановление pending файла при следующем запуске.

- Уточнено имя новых файлов: `dronegcs-YYYY-MM-DD.log.txt`, чтобы оно совпадало с фактическим text/plain расширением MediaStore и не создавало второй файл из-за поиска по `.log`.


## Этап 2026-12-22 — разбор предупреждений CI #1049

### Подтверждённый результат
- CI #1049 завершился success на commit d766c335792ad72ebb3b033ea3239fc35976fa16.
- Опубликованы Release artifacts: DroneGCS-LiteRT-QNN-release (122650421 bytes), DroneGCS-Test-Lab-release (163132176 bytes), DroneGCS-native-compile-commands (20774 bytes).
- Resource parity, tracker binary SHA-256 parity, Kotlin/Rust/native build and APK packaging steps завершились успешно.
- Названия двух workflow steps оставались от Debug-сборки; исправлены на Release, чтобы не путать интерфейс Actions с фактическими задачами assembleRelease и release artifact paths.

### Классификация предупреждений
- Реальные сторонние C warnings: LAME VbrTag.c signed negative shift (undefined behavior), tautological array-pointer comparison, fabs(int). Это legacy MP3 код из uvc/libnative; не относится к YUV/HTP/GMC горячему пути, но signed shift требует отдельного безопасного исправления/проверки.
- LiteRT export: калибровка INT8 использует 128 изображений, тогда как exporter рекомендует более 300. Это не ошибка сборки, но потенциально влияет на качество quantization; увеличить калибровочный набор и повторно сравнить accuracy прежде чем менять production model.
- Ultralytics: end2end=False deprecated; заменить на nms=None в скрипте экспорта после проверки совместимости закреплённой версии.
- Android/Gradle: deprecated legacy variant APIs, android DSL и gradle.properties flags; обновлять отдельно, не подавлять все предупреждения глобально.
- AUSBC 3.6.0 и Android framework: много deprecated API warnings в upstream UVC library; обновление должно быть отдельной задачей с USB regression tests.
- Остальное: Node punycode/url.parse, sdkmanager CLI, OpenCL FetchContent_Populate, Rust dead_code и cache miss — в основном tooling/dependency maintenance, не runtime failure.
- Dataset coco128 path warning самоустраняется скачиванием архива; затем найдено 128 calibration images.
- Не подавлять предупреждения глобально: сначала устранять реальные UB и недостаточную калибровку, затем обновлять build tooling/upstream dependencies.
- Следующие задачи: проверить фактические Release APK на Z Fold 7; отдельно улучшить INT8 calibration dataset и устранить LAME signed-shift UB с регрессионным тестом.


## Этап 2026-12-22 — адресное исправление предупреждений CI #1049

### Изменения в коде
- Добавлен идемпотентный скрипт `scripts/patch_uvc_lame_warnings.py`; он применяется после распаковки закреплённого AUSBC upstream и включён в cache key подготовленного UVC.
- В LAME `VbrTag.c` исправляется маска битового поля: вместо сдвига отрицательного signed значения используется unsigned арифметика с явной 8-битной записью. Ширина полей сохраняется (все вызовы макроса используют ширину 1–8 бит).
- В обоих экспортерах YOLO26n (`FP32 P3` и `W8A8 P3`) устаревший `end2end=False` заменён на `nms=None`, как рекомендует закреплённый Ultralytics 8.4.248.
- Не увеличивать 128-image INT8 calibration вслепую: предупреждение указывает на возможный риск качества, но новый детерминированный набор >300 изображений должен сопровождаться сравнением mAP/recall/score calibration до изменения Production модели.

### Проверки и ограничения
- Результат CI для этого этапа фиксируется после нового workflow.
- Предупреждения Gradle/AGP legacy DSL, AUSBC Android API, SDK Manager CLI, Node actions и OpenCL CMake не подавлены и не считаются исправленными; их следует устранять отдельными совместимыми миграциями.
- LAME `fabs(int)` и tautological array-pointer diagnostics требуют сверки с фактически собранными исходниками: предупреждающие строки CI #1049 не совпали с исходными line offsets upstream snapshot. Не делать текстовые замены по предположительным строкам.


## Этап 2026-12-22 — дополнительная чистка предупреждений Gradle и LAME

- Убран заведомо всегда истинный null-check для VBRTAGDATA.toc: это фиксированный массив, а наличие TOC в потоке уже проверено через TOC_FLAG. Уточнены устаревшие комментарии в заголовке.
- В собственных Gradle scripts заменены deprecated Project.android на типизированные ApplicationExtension / LibraryExtension, устаревший delegated task registration — на tasks.register, а srcDir(...) — на directories.add(...).
- Удалён устаревший android.sourceset.disallowProvider=false после перевода наших source-set путей на конкретные File entries. Совместимые флаги android.builtInKotlin=false и android.newDsl=false оставлены: их удаление требует отдельной миграции Kotlin plugin и AGP DSL.
- GitHub Actions cache обновлён до actions/cache@v6, artifact upload — до actions/upload-artifact@v7 (Node.js 24). Сохранён include-hidden-files: true для compile_commands.json.
- Не менялись production model weights/calibration dataset: предупреждение о 128 INT8 calibration images остаётся до получения >300 разнообразных calibration images и подтверждения mAP/recall. Не подавлялись сторонние AUSBC/Android deprecation warnings и OpenCL CMake developer warning.
- Полный результат проверки всех изменений — workflow для коммита этого этапа; до его завершения не считать Gradle/API миграции подтверждёнными.


## Этап 2026-12-22 — LAME numeric warnings и LiteRT OpenCL CMake

- Расширен идемпотентный LAME patch: `SET_OPTION` и `EQ` приводят значения к `double` до `fabs`, сохраняя исходную проверку близости и устраняя `fabs(int)` diagnostics; проверяются anchors, чтобы upstream drift останавливал подготовку, а не оставлял частичный patch.
- Добавлен `scripts/patch_litert_opencl_cmake.py`: в распакованном LiteRT 2.4.1 SDK только для `opencl_headers` вызов устаревшей пары GetProperties/Populate заменяется на `FetchContent_MakeAvailable`. Остальные content downloads и license wrapper не меняются.
- Скрипт запускается сразу после распаковки LiteRT SDK в CI. Изменения не затрагивают Android runtime и UVC USB data path.
- Предупреждения Kotlin deprecated API в AUSBC остаются отдельной миграцией: pinned AUSBC 3.6.0 помечает устаревшими публичные CameraInfo/CameraStatus/CameraRequest APIs, но внутренние UVC/Camera1/Camera2 strategies всё ещё зависят от этих типов. Удалять их или подавлять предупреждения глобально небезопасно; нужен отдельный API migration с тестами USB discovery/permission/open/preview/close.
- INT8 calibration candidate будет сформирован отдельно от Production: текущие 128 COCO128 сцен не будут заменены моделью на аугментированных данных без quality gate. Сначала подготовить >300 детерминированных calibration views, затем сравнить candidate с текущей моделью на фиксированном holdout.


## Этап 2026-12-22 — отдельный INT8 calibration candidate

- Добавлен отдельный W8A8 candidate exporter для 960/1280: формирует 448 calibration images — 128 размеченных COCO128 сцен плюс 320 равномерно выбранных кадров из виртуального видео DroneGCS. Видео-кадры имеют пустые labels: они участвуют только в representative-data calibration, не в supervised training.
- Candidate сохраняется отдельно в `build/yolo-calibration-candidate/` и загружается как отдельный CI artifact. Текущий Production W8A8 asset, который экспортируется старым 128-image pipeline, не заменяется этим candidate до сравнения accuracy на фиксированном holdout.
- Следующий quality gate: сравнить FP32 baseline, текущий 128-image W8A8 и candidate на одном и том же COCO holdout; проверить mAP50-95, recall, confidence calibration и разницу P3 embeddings на тех же входах. Только после прохождения порогов рассматривать promotion.


## Этап 2026-12-22 — AUSBC Android API deprecations

- Добавлен идемпотентный `scripts/patch_uvc_android_api.py` для закреплённого AUSBC 3.6.0.
- Удалены недостижимые при minSdk 29 ветки MediaCodec `inputBuffers`/`outputBuffers`; используются `getInputBuffer()` / `getOutputBuffer()`.
- Старый AudioTrack constructor заменён на `AudioTrack.Builder` с эквивалентными USAGE_MEDIA / CONTENT_TYPE_MUSIC, sample rate, channel mask, encoding, buffer size и transfer mode.
- `Resources.getColor()` заменён на `ContextCompat.getColor()` в двух custom views; `PackageInfo.versionCode` — на `longVersionCode`.
- Скрипт вызывается при подготовке AUSBC и включён в cache key. Legacy AUSBC camera strategy types (CameraInfo/CameraStatus/ICameraStrategy), `getRunningServices`, screen wake lock и некоторые display/codec constants требуют более крупной API миграции и не были замаскированы suppress-аннотациями.

- Дополнительно: `patch_uvc_android_api.py` включён в cache invalidation для подготовленного AUSBC; исправлена Python-строка диагностики INT8 candidate, чтобы сохранить корректный синтаксис f-string.

- CI #1053 поймал несовместимость AGP 9.6: `SourceDirectories.directories.add()` принимает `String`, а не `File`. Все новые Gradle source-set entries приведены к `.absolutePath`; проверка повторяется на новом HEAD.

- Дополнительно заменён deprecated `PreferenceManager` в AUSBC streaming config на `SharedPreferences` с тем же стандартным именем файла (`<package>_preferences`); при null context getter возвращает default URL, setter безопасно ничего не делает.

- Candidate exporter перенесён после загрузки virtual-video asset, чтобы выборка кадров выполнялась из проверенного по SHA256 файла.


## Этап 2026-12-22 — исправление CI #1061: COCO128 annotations и calibration-only dataset

- CI #1061 (`50980913599`) на HEAD `648f64da7493e67783a411cefdd583633a17e212` завершился failure на шаге `Export separate INT8 calibration candidate`; предыдущие экспорты YOLO26n FP32/W8A8 и staging virtual-video прошли.
- Причина не в случайной порче runner cache: официальный COCO128 archive имеет известную upstream-ошибку соответствия изображений и labels. В частности, для `000000000250.jpg` отсутствует `000000000250.txt`; в архиве также отмечены другие пропущенные/осиротевшие пары (Ultralytics issue #21615). Поэтому нельзя восстанавливать отсутствующие annotations пустыми файлами или объявлять изображения размеченными.
- Предыдущий workaround с генерацией пустых COCO/video label-файлов отменён. Calibration candidate — только representative-data calibration, не supervised training: exporter копирует изображения, но не копирует и не генерирует ни одного label-файла. COCO128 в журнале и выводе скрипта обозначается как unlabeled calibration imagery, не как 128 labeled scenes.
- В candidate остаётся 448 реальных изображений: 128 COCO128 + 320 равномерно выбранных кадров проверенного virtual-video. Production model/runtime не меняются. Следующий gate — CI должен пройти оба candidate экспорта 960/1280, Release APK build и artifact upload; затем отдельное сравнение accuracy до возможного promotion.
- Физическая проверка на Z Fold 7 не выполнялась.

## Решение 2026-12-22 — расширение perception: segmentation + detection + depth

- Пользователь подтвердил направление для DroneGCS: оставить YOLO detection для отдельных объектов и исследовать semantic segmentation для геометрии окружения; оценку глубины/дистанции вести отдельным слоем. Это решение относится к Test Lab и исследовательской ветке; Production detector/runtime/guidance и CameraX не менять.
- Датасеты-кандидаты: UAVid — основной источник aerial/oblique urban scenes (building, tree, low vegetation, road и др.); Semantic Drone Dataset — дополнительный источник для tree, wall, fence/fence-pole и obstacle; Cityscapes — дополнительный источник классов wall/pole/vegetation/building с автомобильной перспективой. Перед загрузкой/обучением отдельно проверить актуальные лицензии, условия использования и точную схему классов каждого набора.
- Не смешивать несовместимые label taxonomies напрямую. Следующий подготовительный этап: инвентаризировать классы, разрешения, перспективу, разметку и лицензии; определить единую внутреннюю taxonomy и явную таблицу mapping/ignore labels. Делить train/val/test по исходным видео/сценам/локациям, не по случайным соседним кадрам, чтобы исключить leakage.
- Целевые классы окружения для первого эксперимента: building/facade, wall, tree, low vegetation/bush, pole, fence, road/ground, free-space/unknown. Разделять pole и fence-pole только если разметка и качество данных позволяют; не объявлять отсутствующий класс размеченным и не создавать фиктивные labels.
- YOLO остаётся для instance/object detection (person, vehicle, bicycle, signs и другие необходимые отдельные объекты). Semantic segmentation исследуется для пиксельных областей окружения. Не заменять текущую YOLO-модель до отдельного quality/performance gate.
- Depth/distance: сначала оценить доступные варианты на текущей однокамерной UVC-перспективе. Monocular depth даёт относительную геометрию и сам по себе не гарантирует метрическую дистанцию; для безопасной навигации потребуется калибровка/масштабирование и консервативная проверка, а при необходимости — отдельный дальномер/стереоисточник. GMC/optical flow не считать самостоятельным дальномером.
- Для Z Fold 7 сначала сравнить компактные segmentation-модели и runtime/backend на реальном HTP/GPU пути; измерить end-to-end latency, frame age, память, thermal, качество границ и recall тонких/малых препятствий. Не предполагать заранее, что любая LiteRT segmentation-модель будет эффективно исполняться на HTP.
- До утверждения архитектуры собрать реальные UVC-кадры с разных дистанций, высот, углов, освещения и фонов; разметить отдельный holdout. Проверять отдельно стены/фасады, стволы и тонкие столбы/опоры, ветви/листву, провода и свободные проходы. Для проводов и тонких объектов предусмотреть отдельную оценку recall, так как coarse segmentation может их терять.
- Статус: принято как направление и внесено в план; код, веса, датасеты и Production не менялись. CI #1063 для HEAD b43b37c всё ещё pending; физическая проверка на Z Fold 7 для этого направления не проводилась.


## Аудит датасетов 2026-12-22 — semantic segmentation и depth

### Подтверждённые схемы и пригодность
- UAVid 2020 — основной кандидат для aerial/oblique urban segmentation: 4K UAV video, 42 sequences (20 train / 7 val / 15 test), 8 semantic classes: building, road, static car, tree, low vegetation, human, moving car, background clutter. Это image-level semantic labeling без instance separation. В опубликованной taxonomy нет отдельных wall/pole/fence. Официальная страница рекомендует UAVid2020 и сообщает о test ground truth availability. Источники: https://uavid.nl/ ; https://research.utwente.nl/en/datasets/uavid-dataset/
- Semantic Drone Dataset — полезен для дополнительных понятий tree, grass, other vegetation, paved area, roof, wall, fence, fence-pole, window, door, obstacle; pixel-accurate masks. Но это nadir/top-down imagery домов на высоте 5–30 м, 400 public training images и 200 private test images. Поэтому не считать его представительным для forward/oblique FPV. fence-pole не эквивалентен generic utility/lighting pole; не переименовывать в pole без собственной проверки. Источник: https://ivc.tugraz.at/research-project/semantic-drone-dataset/
- Cityscapes — полезен для wall, pole, pole group, fence, building, vegetation, road, sidewalk и traffic infrastructure. Официальный набор содержит 5,000 finely annotated frames и 20,000 coarsely annotated frames; автомобильная перспектива отличается от UAV. Fine split по Ultralytics documentation: 2,975 train / 500 val / 1,525 test. Источники: https://www.cityscapes-dataset.com/ ; https://www.cityscapes-dataset.com/dataset-overview/ ; https://docs.ultralytics.com/datasets/semantic/cityscapes
- UAVid-depth существует как отдельный self-supervised monocular-depth набор на основе UAVid videos. Для части test frames есть reference depth из photogrammetric point clouds; это не означает плотную метрическую ground truth для всех кадров. Также опубликован под NC-SA условиями. Источник: https://b2find.eudat.eu/dataset/26f15d45-d352-5987-8730-00fecec9ac0f

### Лицензии — существенный блокер для коммерческого применения
- UAVid и UAVid-depth: CC BY-NC-SA 4.0 — attribution, non-commercial, share-alike. Не считать допустимым использование для коммерческого продукта или распространение производной модели без отдельного разрешения.
- Semantic Drone Dataset: собственные условия TU Graz разрешают non-commercial research/teaching/publication/personal experimentation; запрещают коммерческое использование датасета и derivative works, а также распространение датасета/модификаций. Производные абстрактные модели допускаются при условии, что по ним нельзя восстановить данные, но non-commercial ограничение остаётся.
- Cityscapes: non-commercial license; доступ только после регистрации, условия предусматривают научную/исследовательскую цель и аффилиацию с организацией, ведущей научную деятельность; запрещено коммерческое использование датасета и derivative works. Нельзя считать его пригодным для коммерческого DroneGCS релиза без отдельного письменного разрешения.
- Практический вывод: эти три набора годятся для исследовательского Test Lab benchmark/прототипа только при соблюдении их условий. Для модели, предназначенной для коммерческого использования/распространения, нужен отдельный license clearance или собственный dataset с правами на обучение и распространение. До такого решения не переносить обученные на этих данных веса в Production. Источники лицензий: https://uavid.nl/ ; https://ivc.tugraz.at/research-project/semantic-drone-dataset/ ; https://www.cityscapes-dataset.com/license/

### Предлагаемая внутренняя taxonomy и mapping policy- building: UAVid building; Semantic Drone roof — отдельный класс/не автоматически building; Cityscapes building.
- wall: Semantic Drone wall + Cityscapes wall; UAVid не размечает отдельно.
- tree: UAVid tree + Semantic Drone tree; Cityscapes vegetation слишком широкая категория, не использовать как точный tree label.
- low_vegetation: UAVid low vegetation + Semantic Drone grass/other vegetation только после визуального согласования; не смешивать автоматически с tree.
- pole: Cityscapes pole; Semantic Drone fence-pole сохранять как отдельную source label/кандидат, не сливать с utility pole.
- fence: Semantic Drone fence + Cityscapes fence.
- road_ground: UAVid road + Cityscapes road/sidewalk с сохранением раздельных source labels до решения о слиянии; Semantic Drone paved area не всегда равно road.
- obstacle: Semantic Drone obstacle слишком общий класс; держать отдельно/ignore до изучения примеров и определения annotation policy.
- free_space не создавать как произвольную смесь семантических классов. Сначала выводить traversability из проверенной taxonomy и геометрии; unknown/void — ignore label, а не обучаемый класс.
- Для всех источников хранить исходный label ID/name и явный mapping в canonical IDs. Необозначенные в исходном датасете классы всегда переводить в ignore (255), никогда не генерировать фиктивные маски/аннотации.

### Следующий инженерный шаг
- Получить/проверить архивы и их фактическую структуру; написать read-only dataset audit, который считает изображения/маски, размеры, уникальные label IDs, частоты классов, пустые/повреждённые пары и визуализирует overlay. Не изменять исходные данные.
- Разделять UAVid по sequence, Semantic Drone по house/location, Cityscapes по официальным split; собственные UVC кадры делить по flight/session/location, а не случайными соседними кадрами.
- Собрать отдельный DroneGCS UVC holdout с forward/oblique camera perspective, включить стены/фасады, деревья/стволы, тонкие столбы/опоры, заборы, ветви/провода и свободные проходы. Тонкие объекты оценивать отдельным recall/IoU и не полагаться только на mIoU.
- Не начинать supervised mixed-dataset training до проверки реальных label masks и прав использования. YOLO detection/Production/CameraX не менять; никакие веса и APK на этом этапе не создавались.
- Статус: публичные официальные схемы/условия изучены по страницам источников; архивы локально не скачивались и не проверялись, юридическое заключение не получено, CI и физические тесты к этому аудиту не относятся.


### CI status correction 2026-12-22
- Follow-up verification: Android CI #1062 (run 50982768501, SHA a6ec57b) and #1063 (run 50983169095, SHA b43b37c) both ended with conclusion cancelled, not success. #1062 was for the earlier SHA and never validated b43b37c; #1063 was the run associated with b43b37c and was also cancelled.
- Documentation-only audit commit 530b31e has no associated pull_request workflow run. Therefore the INT8 calibration exporter fix at b43b37c remains unverified by CI; do not treat the candidate exports or Release APK build as passed. Next code-bearing change must obtain a fresh complete CI run on the updated branch head.

## Решение 2026-12-22 — Forward Collision Perception (Test Lab only)

- Пользователь подтвердил целевую постановку: DroneGCS должен оценивать не универсальную сцену «что находится вокруг», а препятствия, способные пересечь объём предполагаемого движения дрона. Рабочее название направления — Forward Collision Perception.
- Приоритет — передняя/косая FPV-перспектива и swept volume траектории. Объекты, находящиеся строго сверху и не пересекающие планируемую траекторию/манёвр, не являются приоритетом обнаружения. Однако нависающие ветви, провода, козырьки и другие объекты, пересекающие объём движения при подъёме, снижении или манёвре, должны учитываться.
- Слои Test Lab: (1) текущий YOLO detection для отдельных объектов; (2) semantic segmentation для стен/фасадов, деревьев/стволов/растительности, столбов, заборов, дорог/поверхностей; (3) отдельная depth/geometry estimation; (4) fusion в obstacle/traversability representation относительно направления и предполагаемой траектории. Free-space не обучать как произвольный класс — выводить из проверенной геометрии, taxonomy и uncertainty.
- Тонкие и малоконтрастные препятствия (провода, ветви, тонкие опоры) — отдельная quality-метрика/holdout; не считать высокий mIoU достаточным. Проверять recall по объектам/сегментам, геометрическую ошибку, frame age и end-to-end latency.
- Monocular depth — только оценка относительной геометрии, пока отдельно не подтверждены масштаб/метрическая точность и устойчивость. GMC/optical flow не использовать как самостоятельный дальномер. До физического safety validation не выдавать obstacle map за сертифицированную систему предотвращения столкновений.
- Датасеты UAVid, Semantic Drone Dataset и Cityscapes разрешено рассматривать для некоммерческого исследовательского Test Lab при соблюдении соответствующих лицензий и условий доступа. Это не снимает ограничений на распространение исходных данных/производных наборов/моделей; условия каждой лицензии соблюдать отдельно. Никаких архивов или весов в этом решении не скачивали/не создавали.
- Ограничения неизменны: Test Lab only; Production YOLO26n, HTP runtime, guidance и CameraX не менять; не переносить веса в Production без отдельного quality и license gate.
- Статус: архитектурная постановка согласована пользователем; код, датасеты, веса и APK не менялись; CI и физические тесты не запускались.


## Этап 2026-12-22 — read-only аудит semantic-segmentation датасетов

### Подготовлено
- Добавлен `testlab/scripts/audit_segmentation_dataset.py`. Скрипт инвентаризирует изображения и маски из двух указанных директорий, сопоставляет пары по относительному пути/имени (с настраиваемыми суффиксами), считает отсутствующие и осиротевшие маски, дубликаты ключей, повреждённые файлы, размеры, форматы и суммарный объём исходников.
- Для масок считает частоты исходных индексных ID либо RGB-цветов и долю каждого значения в пикселях. Не назначает имена классов и не строит автоматический mapping — это будет сделано только после проверки оригинальных label schemas.
- По запросу создаёт отдельные визуальные overlay-файлы и JSON-отчёт. Выходные пути запрещено размещать внутри каталогов исходных изображений/масок; исходные файлы открываются только для чтения. Цвета overlay для индексных масок — только визуальные, не официальная палитра датасета.
- Добавлены unit tests для pairing с suffix, подсчёта indexed/RGB масок и проверки, что overlay не изменяет исходное изображение.
- В Android workflow добавлены py_compile и unittest для нового инструмента. Это изменение скрипта и CI-конфигурации, поэтому соответствующий CI запускается; Android Release APK в рамках этого этапа отдельно не собирался локально.
- Пример для Cityscapes labelIds: `python testlab/scripts/audit_segmentation_dataset.py --images /data/cityscapes/leftImg8bit/train --masks /data/cityscapes/gtFine/train --image-suffix _leftImg8bit --mask-suffix _gtFine_labelIds --json /reports/cityscapes.json --overlay-dir /reports/cityscapes-overlays`. Для других наборов сначала нужно указать их фактические корни и суффиксы после просмотра архива.

### Статус
- Коммиты инструмента/тестов/workflow: `ca90bf7`, `ff1c5ff`, `0cd9c62`, `02cef1a`.
- CI #1071 (`50985488092`) запущен на HEAD `02cef1a295f7e2564afd7d020af0ccbef0edf1d9`; на момент записи ожидает выполнения. Предыдущие промежуточные runs #1068–#1070 отменены при обновлении ветки и не считаются проверкой текущего HEAD.
- В GitHub tree нет архивов UAVid, Semantic Drone Dataset или Cityscapes; фактические маски и image/mask пары пока не аудированы. Скрипт подготовлен, но запуск на реальных данных ещё не выполнен.
- Изменения только в Test Lab tooling/CI и документации. Production detector/runtime/guidance/CameraX, APK и model weights не менялись. Физических тестов на Z Fold 7 не было.



## Решение 2026-12-22 — UAV/FPV instance detection, tracking и Tap-to-Follow (Test Lab only)

### Требование пользователя
- Нужна система, которая обнаруживает отдельные объекты, назначает им устойчивые track ID, позволяет выбрать конкретный объект тапом и продолжает сопровождать именно его.
- COCO больше не использовать как taxonomy, источник обучающих данных или набор весов для нового detection-направления. Исключить бытовые классы (посуда, игрушки/медведи и прочие нерелевантные предметы).
- Production detector/runtime/guidance/CameraX не менять; исследование и интеграция — только Test Lab.

### Предварительная canonical taxonomy
Разделять классы на два назначения, не смешивать semantic regions и отдельные экземпляры:

1. **Trackable / Tap-to-Follow entities**
   - person (объединяет VisDrone pedestrian + people; pose estimation не требуется);
   - bicycle;
   - motorcycle;
   - road_vehicle (car, van, truck, bus и другие дорожные транспортные средства; при необходимости подклассы сохраняются в model source metadata);
   - other_drone (отдельный целевой класс, отсутствует в VisDrone — нужны собственные forward-FPV примеры и разметка).

2. **Forward obstacle perception**
   - pole/support, wire/cable, branch, fence и отдельные выступающие препятствия — отдельные instance classes только там, где прямоугольная/instance-разметка действительно имеет смысл;
   - building/facade, wall, tree/vegetation, road/ground и крупные поверхности/области — преимущественно semantic segmentation, а не искусственные отдельные bounding boxes;
   - wires, thin poles и branches требуют отдельного FPV holdout и отдельной object-level recall/precision оценки. Не считать их покрытыми UAVid/VisDrone автоматически.

- Не добавлять kitchenware, furniture, toys, teddy bear, бытовую электронику и другие COCO-only классы.
- Free-space не делать детектируемым классом; выводить его из геометрии, segmentation, depth и uncertainty.
- Tap выбирает конкретный track ID, а не только класс. Запрещено незаметно перескакивать на другой объект после потери выбранного ID. Состояния target lock должны различать OK/WEAK/LOST; автоматическое переключение личности запрещено.
- Tracking-контур сравнить на реальном UVC видео: существующий Ultralytics multi-object tracker и отдельный single-object lock (ранее рассматривался NanoTrack). Detection используется для первичного обнаружения и контролируемой повторной идентификации; окончательный выбор по Fold 7 A/B-метрикам, а не по названию алгоритма. Pose estimation не требуется.

### Кандидат на стартовый detection checkpoint — только для Test Lab benchmark
- Найден `betty0/uav-traffic-vision`: YOLO26s, обученный на VisDrone2019-DET; доступны `yolo26s_visdrone_640.pt`, `yolo26s_visdrone_1024.pt` и ONNX для 640.
- Источник: https://huggingface.co/betty0/uav-traffic-vision
- 10 source classes: pedestrian, people, bicycle, car, van, truck, tricycle, awning-tricycle, bus, motor. Внутренний mapping выше должен объединить pedestrian/people в person, motor в motorcycle, дорожные vehicle subtypes — в road_vehicle, сохраняя исходный class ID/name для аудита.
- В model card приведены результаты на VisDrone2019-DET val (548 изображений): YOLO26s 640 direct AP50 0.380 / AP@[.5:.95] 0.222; 1024 direct AP50 0.480 / AP@[.5:.95] 0.291; 640 + SAHI AP50 0.465 / AP@[.5:.95] 0.269. Это метрики автора на aerial VisDrone validation, не прогноз качества на forward FPV и не результаты на Fold 7.
- VisDrone покрывает aerial/drone imagery и имеет отдельные video detection, single-object tracking и multi-object tracking задачи; опубликованный benchmark включает 288 видео-клипов и 10,209 статических изображений. Источник: https://github.com/VisDrone/VisDrone-Dataset
- Ограничения: VisDrone преимущественно aerial/oblique сверху, не гарантирует сходство с низкой forward-FPV перспективой; не содержит classes wall/tree trunk/pole/wire/branch/other_drone. Поэтому checkpoint — только стартовый baseline для объектов людей/транспорта, не финальная модель и не obstacle detector.
- Model card указывает academic/research-only restriction для VisDrone и унаследованное ограничение для весов. До включения/распространения весов требуется отдельная проверка условий; не считать, что «некоммерческое» автоматически означает разрешённое любое личное использование.
- Текущий YOLO26s checkpoint имеет end-to-end NMS-free output contract (фиксированный output `(1, 300, 6)` по model card), тогда как текущий DroneGCS detector/benchmark использует raw channels-first YOLO tensor и собственный decoder. Это не drop-in замена: потребуется отдельный output adapter и проверка HTP export/quantization, P3 compatibility и tracking integration. Desktop RTX/CPU цифры из model card нельзя переносить на Snapdragon 8 Elite.
- Другой найденный YOLO26s aerial checkpoint `1at33/yolo26s-aerial-uav` имеет только четыре competition-specific classes (Vehicle, Person, UAP, UAI), причём UAP/UAI — разметка парковочной/посадочной зоны TEKNOFEST, а не универсальные препятствия; не выбирать его как основной detector. Источник: https://huggingface.co/1at33/yolo26s-aerial-uav

### Следующие действия
1. Сначала проверить VisDrone source annotations/video splits и точные условия доступа/использования; архивы пока не скачивать.
2. Зафиксировать canonical class mapping и подготовить read-only audit для detection labels, включая исходные class IDs, размеры bbox, tiny-object доли, ignored regions и пропущенные пары.
3. Подготовить DroneGCS forward/oblique UVC holdout: person, bicycle, motorcycle, road vehicles, other drones, plus pole/wire/branch/fence cases. Делить по полётам/сессиям/локациям, не по соседним кадрам.
4. На одинаковых кадрах сравнить 640/1024 YOLO26s VisDrone baseline и собственный FPV fine-tune candidate; оценивать per-class precision/recall, tiny/thin object recall, ID switches, IDF1/HOTA, track fragmentation, tap-lock continuity, frame age, end-to-end latency, memory и thermal на Z Fold 7.
5. Отдельно проверить экспорт в поддерживаемый HTP runtime. Не менять существующий Production checkpoint и не переносить candidate weights в Production до quality + license gate.
6. UAVid YOLO26n-sem оставить отдельным semantic контуром; он не заменяет instance detector и не даёт отдельные track IDs.

### Статус
- Выполнен read-only просмотр текущей ветки и кода: HEAD перед этой записью `18d001e401a1824b2f5246fe0dd99f02a50a640f`; текущий Production detector `TrackedYoloDetector` и Test Lab video benchmark всё ещё ссылаются на `CocoLabels` / 80 классов. Ничего из этого не изменялось.
- Предварительная taxonomy и кандидат VisDrone YOLO26s описаны как исследовательская отправная точка, не как окончательный выбор модели/весов.
- Код, labels, веса, датасеты и APK не менялись; CI и физические тесты не запускались. Это документационное обновление.

## Дополнение 2026-12-22 — ресурсный бюджет detection / tracking / segmentation (Z Fold 7, Test Lab only)

### Принципы
- Оптимизировать не максимальный FPS отдельной модели, а устойчивый end-to-end frame age и непрерывность выбранного track ID на Galaxy Z Fold 7 (Snapdragon 8 Elite / SM8750).
- Не запускать detection, semantic segmentation и depth одновременно на каждом кадре. Использовать ограниченное планирование inference; тяжёлые задачи не должны создавать конкурирующие очереди на HTP/GPU или задерживать preview/Follow.
- Tracking обновлять на каждом подходящем новом кадре по доступным признакам/движению; detector вызывать реже, адаптивно — для обновления набора объектов и восстановления после потери уверенности. Не считать, что tracker может бесконечно сопровождать объект без повторной детекции.
- Semantic segmentation UAVid YOLO26n-sem — отдельный редкий контур контекста сцены; он не блокирует detection/tracking и не участвует в Tap-to-Follow identity.
- Начальная точка benchmark для instance detection — сначала 640, затем 1024 только если измерения показывают приемлемые latency, memory и thermal. YOLO26s VisDrone — кандидат для сравнения, не утверждённая production-модель; дополнительно проверить, есть ли подходящий YOLO26n checkpoint/возможность компактного fine-tune.
- Переиспользовать текущий raw UVC YUYV → Vulkan preprocessing и существующий HTP путь, где это технически совместимо. Не добавлять YUV→Bitmap→Tensor, лишние CPU readback/copies или неограниченные очереди. Любые копии и FastRPC transfer явно измерять; не заявлять zero-copy.
- Ограничить количество кадров в очереди; при перегрузке отбрасывать устаревшие кадры, а не увеличивать frame age. Буферы/тензоры/outputs переиспользовать в bounded pools.
- Не допускать скрытого CPU fallback для основного inference. CPU/GPU postprocessing допустим только после измерения его доли и влияния на энергопотребление/температуру.
- Thermal-aware деградация должна сохранять приоритет выбранной цели: сначала уменьшать частоту semantic segmentation и фоновых задач, затем адаптировать частоту/размер detector; не сбрасывать target lock и не переключать ID. Конкретные пороги и профили определить измерениями на устройстве, не выдумывать заранее.
- Не назначать целевые FPS/latency как уже достижимые. Сначала снять baseline на одинаковом UVC holdout и контролируемом thermal state.

### Обязательные метрики
- Capture FPS, detector FPS, tracker update FPS, segmentation FPS; frame age и end-to-end latency (p50/p95), dropped/stale frames и queue depth.
- HTP inference, preprocessing, FastRPC transfer, postprocessing/NMS/decode, tracker update и segmentation — отдельно по времени.
- Peak/steady RAM, native/direct buffer pool occupancy, CPU/GPU/HTP utilization (если доступно), battery/power и thermal status/throttling.
- Detection precision/recall по каждому нужному классу; tiny/thin-object recall; IDF1/HOTA, ID switches, fragmentation, target-lock continuity и reacquisition без смены личности.
- Проверять устойчивость длительным прогоном, а не только коротким benchmark; сравнивать результаты при одинаковой температуре/сцене и не выдавать CI за физический тест.

### Порядок экспериментов
1. Снять baseline текущего Test Lab raw UVC pipeline и tracker без новой segmentation нагрузки.
2. Проверить компактный detection checkpoint на 640 и HTP совместимость; только затем сравнить 1024 и более крупные варианты.
3. Подобрать интервал detector refresh по качеству треков и ID stability; tracker должен работать между детекциями.
4. Добавить UAVid YOLO26n-sem с низкой частотой запуска и измерить его добавочную нагрузку. Если он ухудшает frame age/target lock, уменьшить частоту или отключить в профиле Follow.
5. Depth/geometry добавлять только после отдельного бюджета и benchmark; не включать все модели одновременно по умолчанию.
6. Выбрать режимы Normal / Follow-priority / Thermal-degraded только на основании измерений Fold 7.

### Статус
- Пользователь подтвердил, что ограниченные ресурсы телефона должны быть обязательным архитектурным ограничением.
- Это дополнение к плану Test Lab; реализация, веса, APK и физические тесты не выполнялись.
- Изменяется только WORK_LOG.md; Android build/CI не требуется по принятому правилу документационных изменений.

## Решение 2026-12-22 — compute-saving central ROI для Forward Collision Perception (Test Lab only)

### Подтверждённый пользователем принцип
- Главная цель ROI — снизить суммарную вычислительную нагрузку и frame age, а не добавить новые модели/стадии ради анализа зон.
- Полный видеопросмотр UVC остаётся 1920×1080. Для AI анализируется центральная область кадра по направлению движения; границы ROI должны подбираться экспериментально на forward-FPV материалах, а не фиксироваться без проверки.
- ROI нужно применять как можно раньше в существующем raw YUYV → Vulkan preprocessing → HTP pipeline: предпочтительно читать/сэмплировать нужную область непосредственно при подготовке входного тензора, не создавать отдельную полноразмерную копию/crop buffer и не добавлять YUV→Bitmap или дополнительный CPU round-trip.
- Это одна и та же detector-инференсная задача на меньшем количестве исходных пикселей, а не отдельная нейросеть для ROI/периферии. Не добавлять постоянный второй inference для боковых зон.
- Существующий tracker продолжает обновлять выбранные track IDs между запусками detector; не запускать дополнительный detector на каждом кадре. Выбранная цель не должна терять lock только из-за выхода за границы центрального ROI: политику удержания/повторного захвата проверить отдельно, без незаметного переключения ID.
- Пользователь указал, что препятствия в пределах примерно 2 м обычно несущественны относительно габаритов и направления полёта; исключение — кроны, ветви и нависающая растительность, которые могут пересекать объём винтов/корпуса. Не реализовывать жёсткий отсев «всё ближе 2 м» без надёжной геометрической оценки: monocular depth сама по себе не подтверждает метрическое расстояние.
- Боковые/верхние области имеют контекстный приоритет, если пересекают swept volume при повороте, подъёме, снижении или манёвре. Их обработка не должна превращаться в постоянную дополнительную модель или конкурирующую очередь; сначала проверить возможность учёта расширенного/смещённого ROI в том же preprocessing/inference запуске.

### Разрешение и критерии эксперимента
- Это уточнение имеет приоритет над более ранним предварительным пунктом «начать с 640»: 640×640 не использовать как фиксированный рабочий режим и не считать предпочтительным baseline.
- Сравнить ROI preprocessing с входами модели 1280 и 960; 640 оставить только нижним диагностическим ориентиром, если потребуется контроль цены вычислений. Полный preview не уменьшать.
- На одинаковом наборе forward-FPV/UVC кадров сравнить полный кадр и центральные ROI с несколькими разумными границами. Измерять preprocessing и HTP latency, E2E/frame age p50/p95, CPU/GPU/HTP, RAM/buffer copies, thermal, а также recall мелких/тонких препятствий и стабильность выбранного track ID.
- ROI считается улучшением только если снижает end-to-end вычислительную стоимость/задержку без неприемлемой потери recall для столбов, проводов, ветвей, стволов и других препятствий, пересекающих траекторию. Отдельно проверять кроны/нависающие ветви в ближней зоне.
- Не назначать ROI 70% или границу 2 м окончательными параметрами до измерений на Fold 7 и размеченном holdout.

### Статус и ограничения
- Пользователь подтвердил этот compute-first подход. На данном этапе зафиксировано архитектурное решение; код, модели, веса и APK не менялись.
- Следующий шаг перед реализацией: read-only inspect существующего Test Lab YUYV/Vulkan preprocessing и tensor layout, затем спроектировать ROI как параметр уже существующего preprocess path без отдельного inference/copy. Любая реализация — Test Lab only.
- Production detector/runtime/guidance/CameraX не менять. Для документационного изменения Android build/CI не требуется; физическое преимущество ROI пока не подтверждено и должно быть измерено на Galaxy Z Fold 7.

## Решение 2026-12-22 — замена COCO на VisDrone для instance detection (Test Lab only)

### Подтверждённое направление
- Для нового UAV/FPV instance-detection направления в Test Lab заменить COCO taxonomy/weights на VisDrone-based detector и соответствующую UAV-oriented taxonomy. Бытовые COCO-классы (посуда, игрушки, мебель и т. п.) не входят в целевой набор.
- Это относится к новому Test Lab detection/tracking/Tap-to-Follow контуру. Существующий Production detector, его COCO labels/weights, runtime, guidance и CameraX не менять.
- VisDrone — стартовая база для обнаружения отдельных людей и дорожного транспорта, но не полный набор классов препятствий. Source labels сохранять; canonical mapping: pedestrian + people → person; bicycle → bicycle; motor → motorcycle; car/van/truck/bus и tricycle variants → road_vehicle с сохранением исходного подкласса в metadata.
- VisDrone не покрывает необходимые forward-FPV классы other_drone, pole/support, wire/cable, branch, fence, wall/facade и tree/trunk. Для них нужны собственные forward/oblique FPV данные и разметка либо отдельные проверенные источники; не объявлять их покрытыми VisDrone и не подменять household/COCO classes.
- UAVid semantic segmentation остаётся отдельным контуром контекста сцены и не заменяет instance detector или tracker. Semantic surfaces и instance entities не смешивать.
- Текущий Test Lab код всё ещё содержит ссылки на CocoLabels / 80 классов согласно предыдущему read-only аудиту. Эта запись фиксирует решение, но не означает, что замена уже реализована.
- Перед заменой кода проверить VisDrone annotations, ignored regions, video tracking splits, модельный output contract, HTP export/quantization compatibility и точные license/access terms. Не скачивать/включать веса в APK до проверки условий и технической совместимости.
- Оценивать candidate на forward-FPV holdout, а не только на VisDrone metrics: per-class precision/recall, tiny-object recall, thin-obstacle recall на отдельном наборе, IDF1/HOTA, ID switches, target-lock continuity, frame age/latency и thermal на Fold 7.
- Сохранить ранее принятое compute-first ROI решение: центральный ROI должен уменьшать стоимость preprocessing/inference в существующем pipeline; не добавлять второй постоянный detector или дополнительные inference ради периферии. Сравнить 1280 и 960; 640 — только диагностический нижний ориентир.

### Статус
- Пользователь подтвердил замену COCO на VisDrone для нового Test Lab instance-detection направления.
- На этом этапе изменяется только документация. Код, labels, веса, APK и Production не менялись; Android build/CI не запускались и для Markdown-only изменения не требуются.
- Следующий инженерный шаг: read-only аудит всех Test Lab references на CocoLabels/80-class assumptions и VisDrone annotation/model contract; после аудита подготовить ограниченный план миграции без изменения Production.

## Решение 2026-12-22 — collision-threat semantics и упрощённая транспортная taxonomy

### Основная цель
- Forward Collision Perception решает задачу обнаружения и оценки угрозы столкновения для движущегося дрона, а не универсального распознавания сцены и не подробной классификации транспортных средств.
- Класс объекта — вспомогательный признак. Уровень угрозы определяется в первую очередь геометрией объекта, его положением относительно текущей/прогнозируемой траектории, пересечением swept volume корпуса и винтов, относительным движением и достоверностью оценки.
- Само по себе название класса не задаёт опасность: объект вне траектории может быть безопасен, а небольшой объект на пересекающей траектории — критичен.
- Индивидуальные объекты и track IDs по-прежнему нужны для сопровождения, tap-to-select и Follow; упрощение taxonomy не отменяет instance detection и tracking.

### Canonical instance taxonomy — согласованное упрощение
- `person` — отдельные люди и группы людей.
- `two_wheeler` — велосипеды, мотоциклы, мопеды, скутеры, трициклы и другие сопоставимые малые двухколёсные/трёхколёсные средства передвижения. Не выделять bicycle, motorcycle, moped, scooter и tricycle в отдельные runtime-классы.
- `road_vehicle` — прочий дорожный транспорт: легковые автомобили, фургоны, грузовики, автобусы и аналогичные транспортные средства.
- `other_drone` — другие дроны.
- `pole`, `wire`, `branch`, `tree`, `wall`, `fence` — отдельные категории физических препятствий, поскольку их геометрия и риск контакта для FPV могут существенно отличаться.
- Это функциональная taxonomy DroneGCS, а не буквальное копирование классов одного датасета. Исходные dataset class IDs/names и subclass metadata сохранять для аудита, обучения и раздельной оценки качества; не передавать эти различия в основной runtime taxonomy без доказанной пользы для threat assessment.
- Для VisDrone mapping: `bicycle`, `motor`, `tricycle` и `awning-tricycle` сводить к `two_wheeler`; `car`, `van`, `truck`, `bus` — к `road_vehicle`; исходные labels сохранять. `pedestrian` и `people` → `person`.

### Оценка угрозы и ограничения
- Threat assessment должна учитывать пересечение прогнозируемой траектории и swept volume, относительное движение, размер/форму объекта и uncertainty. Не выводить угрозу только из class ID или confidence score.
- Не считать monocular depth гарантией метрической дистанции; геометрию и дальность необходимо валидировать отдельно.
- Тонкие препятствия (провода, ветви, тонкие опоры) требуют отдельного контроля recall; их нельзя считать покрытыми одной лишь VisDrone.
- Сохранить compute-first принцип: оценка угрозы должна переиспользовать существующие detection/tracking/preprocessing стадии и не добавлять постоянные параллельные inference без измеренного выигрыша.
- Это архитектурное решение и taxonomy, а не заявление о готовой или сертифицированной системе предотвращения столкновений.

### Область действия и статус миграции
- COCO не является целевым направлением DroneGCS. Пользователь разрешил планировать миграцию и Test Lab, и Production на VisDrone-based / FPV-oriented detection. Это supersedes прежние формулировки в исторических записях, ограничивавшие миграцию только Test Lab или запрещавшие менять Production.
- Разрешение не означает немедленную замену Production assets/runtime: сначала полный read-only аудит, единый detector contract/taxonomy, проверка model output, HTP/P3/tracker compatibility, качества на forward-FPV holdout и лицензий; затем поэтапное внедрение с отдельной проверкой.
- Код, labels, веса, APK и runtime этим документационным решением не менялись. Android build/CI не запускались: изменение только Markdown, что соответствует принятому правилу проекта.
- PR #15 остаётся без слияния; сливать только после отдельной команды пользователя «сливаем».



## Этап 2026-12-22 — единый detector / threat contract

### Документ подготовлен
- Добавлен `docs/forward-collision-detector-contract.md` (commit `a1ff3d69bf61b802ffe34f843aeff809f6b2a6f6`).
- Зафиксированы назначение Forward Collision Perception, canonical taxonomy и VisDrone mapping, требования к versioned model manifest, input/output tensor contract, canonical mapping до class-aware NMS, P3/descriptor/tracker compatibility, threat assessment, resource scheduling, метрики и последовательные acceptance gates.
- Спецификация охватывает общий целевой контракт для Test Lab и Production, но не означает, что миграция уже выполнена или что Production cutover разрешён к немедленному запуску.
- Указано, что нынешние P3 64 channels / descriptor 256 / INT8 scale 0.020, zero-point -114 — ограничения текущей реализации, а не универсальные свойства новой модели. Их нужно описывать в manifest и проверять на целевом HTP.
- Указано, что threat assessment ещё отсутствует в runtime: текущие detection/tracking/GMC не дают сами по себе validated 3D swept-volume collision prediction.
- Зафиксирована последовательность: Gate 0 contract/provenance → Gate 1 Test Lab adapter + physical validation → Gate 2 отдельный Production plan и approval → Gate 3 Production rollout.
- `two_wheeler` сохранён как ранее согласованное имя, но отмечена семантическая неоднозначность из-за включения трициклов. До фиксации taxonomy manifest требуется отдельно решить, оставить его или переименовать в `light_vehicle` / `small_road_vehicle`; самовольно менять runtime taxonomy нельзя.

### Проверки и статус
- Перед записью сверены branch HEAD и актуальный WORK_LOG. Исходный HEAD: `86308372bcacb119247507c5ad3e03f797735efe`.
- Спецификация добавлена отдельным Markdown-файлом; код, labels, model weights, Gradle, workflow, APK и runtime не менялись.
- Android build / CI не запускались: этап docs-only, по принятому правилу проекта сборка не требуется.
- Физические проверки на Galaxy Z Fold 7 не выполнялись.
- PR #15 остаётся draft/open и не слит; слияние только по явной команде пользователя «сливаем».

### Следующий шаг
- Согласовать имя canonical класса для малых/лёгких транспортных средств (`two_wheeler` или более точное `light_vehicle`).
- Затем перейти к Gate 0: уточнить manifest schema и conformance tests на основе текущих реальных tensor outputs/HTP экспортёров, не меняя Production runtime.


## Этап 2026-12-22 — утверждено имя canonical класса light_vehicle

- По решению пользователя canonical runtime label `two_wheeler` заменён на `light_vehicle`.
- `light_vehicle` объединяет bicycle, motorcycle, moped, scooter, tricycle и сопоставимый лёгкий транспорт.
- VisDrone mapping: `bicycle`, `motor`, `tricycle`, `awning-tricycle` → `light_vehicle`; исходные class ID/name и subclass metadata сохраняются для аудита.
- Обновлены taxonomy table, VisDrone mapping, naming decision и Gate 0 в `docs/forward-collision-detector-contract.md`.
- Runtime taxonomy manifest и код пока не создавались/не менялись; numeric class ID остаются provisional до фиксации versioned manifest.
- Изменение docs-only. Android build / CI не запускались; физические проверки на Fold 7 не выполнялись.


## Этап 2026-12-22 — предложена manifest schema v1 и conformance test plan

- Сверен фактический HEAD ветки: 2637d073974e848cb99b786750e8633e236a15e5; рабочая ветка — feature/testlab-production-parity.
- В docs/forward-collision-detector-contract.md добавлены proposed JSON Schema Draft 2020-12 для model manifest, межполевые инварианты, статические/экспортные/adapter/HTP conformance tests и обязательные negative fixtures.
- Схема описывает provenance/checksums, taxonomy, input/output tensors, decoder semantics, NMS, tracker descriptor/P3, quantization и input profiles. Не предполагает COCO=80 и не считает VisDrone output (1,300,6) совместимым с текущим raw [1,4+C,N] путём.
- Числовые taxonomy IDs/version намеренно не заморожены: сначала требуется отдельное явное решение. light_vehicle остаётся утверждённым canonical label.
- Legacy P3 [1,64,H/8,W/8], descriptor 256 и INT8 quantization scale 0.020 / zero-point -114 описаны как текущие ограничения, а не значения по умолчанию новой схемы.
- Это docs-only изменение. Код, модели, веса, assets, Gradle, workflow, APK и Production runtime не менялись. Android build/CI не запускались; физическая проверка Fold 7 не выполнялась.
- PR #15 остаётся draft/open и не слит.

### Следующий шаг
- Проверить предложенную схему на одном реальном экспортированном YOLO26n W8A8 artifact и зафиксировать фактические tensor names/metadata, не делая выводов о HTP-совместимости без запуска на Fold 7.

- Уточнение схемы после самопроверки: artifact SHA-256 и semantic для каждого input/output tensor теперь обязательны на уровне JSON Schema, а не только описаны как cross-field gate.


## Этап 2026-12-22 — инспекция реального Production YOLO26n W8A8 artifact

- Из успешного GitHub Actions run 50974421948 (source commit d766c335792ad72ebb3b033ea3239fc35976fa16) скачан Production Release APK и извлечён assets/yolo26n-1280-w8a8-ultralytics-tracker.tflite.
- Размер модели: 3,346,880 bytes; SHA-256: bda09b25b59f7ba8b33494d2bf0c4eb4e50e21d5008b97f1d66adc7686f4860c. SHA/размер совпали с экспортным логом того же CI run.
- Независимая инспекция TFLite FlatBuffer подтвердила main-subgraph:
  - input serving_default_args_0: [1,3,1280,1280], FP32, NCHW;
  - detections serving_default_output_0_output: [1,84,33600], FP32, NCH;
  - P3 serving_default_output_1_output_quantized: [1,64,160,160], INT8, per-tensor scale 0.02013753168284893, zero-point -114.
- Экспортный лог: Ultralytics 8.4.248, litert_torch 0.12.0, yolo26n.pt, 1280, batch=1, CPU export, embed=1, NMS disabled, W8A8 quantization; calibration coco128.yaml (128 images). CI сообщил 505 quantized internal INT8 tensors.
- Detection tensor [1,84,33600] подтверждает старый 80-class COCO контракт: 4 box channels + 80 class channels. P3 64 channels × 4 sample points = 256 descriptor, то есть текущий tracker интерфейс в этом артефакте сохранён.
- Фактический P3 scale 0.02013753168284893, а не ровно 0.020; runtime принимает его по tolerance. В будущем manifest хранить точное значение артефакта, не округлённую глобальную константу.
- В документ добавлен artifact inspection snapshot, реальные tensor names/layout/dtype/quantization и уточнены enum layouts (NCH) и symbolic dimensions (A/K/D).
- Ограничения provenance: CI не записал SHA-256/revision исходного yolo26n.pt; полный dataset/license provenance и точные preprocessing color/normalization contract также не подтверждены. Поэтому полноценный Production manifest пока намеренно не создаётся.
- Экспортный verifier вызывает allocate_tensors и проверяет метаданные, но не запускает deterministic inference smoke test. Это остаётся gap conformance suite.
- Успешный APK собран с commit d766c335..., не с текущим HEAD. В текущем export script отличие от той версии — замена deprecated end2end=False на nms=None; Production detector Kotlin source hash совпадает. Это не доказывает byte-identical артефакт для текущего HEAD. CI run для текущего HEAD 9f55c2d... на момент проверки ещё не завершён.
- Это docs-only запись по фактической инспекции ранее собранного артефакта. Код, model assets в Git, APK и Production runtime не менялись; вручную Android build/CI для этого этапа не запускался. PR workflow автоматически поставил в очередь run 51006053798 для более раннего commit f066fd1... (на момент проверки шёл export W8A8); run 51007059742 для docs commit был отменён. Это PR-level CI, вызванный совокупным diff PR, а не отдельным запуском сборки по этой задаче. Текущий HEAD e3ebde1... ещё не имеет завершённого CI/artifact. Физический HTP/Fold 7 тест не выполнялся. PR #15 не слит.

### Следующий шаг
- Дождаться успешного CI для текущего HEAD и сверить SHA-256/metadata нового Production APK model artifact. Затем закрыть provenance gaps: pin checkpoint revision/hash, dataset/license source and exact preprocessing contract. После этого можно формировать первый complete manifest; HTP qualification всё равно требует физического Fold 7.


## Этап 2026-12-22 — исправление падения CI при подготовке LiteRT SDK

- Проверен упавший workflow run `51006053798`, job `157470434681` (`Build Production and Test Lab release APKs`). Все шаги до подготовки LiteRT SDK прошли; сборка остановилась на шаге `Download LiteRT 2.4.1 C++ SDK and matching Android runtime`.
- Точная ошибка: `PermissionError: [Errno 13] Permission denied` при записи в `build/litert-2.4.1/litert_cc_sdk/opencl_headers.cmake`. Файл из ZIP-архива SDK распакован без owner-write, а `scripts/patch_litert_opencl_cmake.py` пытался выполнить `Path.write_text()` напрямую.
- Это ошибка подготовки SDK в CI, не ошибка Android/Kotlin/C++ компиляции: Android SDK setup, Gradle, тесты и APK build были пропущены после раннего failure.
- Исправлен `scripts/patch_litert_opencl_cmake.py`: если патч действительно требуется, перед записью добавляется owner-write bit; если файл уже содержит целевой FetchContent вызов, повторная запись не выполняется. Проверка уникальности файла и anchor осталась fail-closed.
- Commit исправления: `a6c987b04af7d66d61a6d4a9a61ce3467eda7d9c`.
- Повторная GitHub Actions проверка после исправления ещё не подтверждена. Не считать сборку исправленной до полного успешного workflow и публикации обоих APK artifacts.
- PR #15 остаётся draft/open и не слит; слияние только по явной команде пользователя «сливаем».

## Этап 2026-12-22 — исправление Gradle SourceSet в Android-RootCore

- Разобран run #1089 (`51026874606`), job `157540762589`. LiteRT SDK download/patch теперь проходит; Rust tracker tests прошли (21 passed, 5 ignored).
- Сборка остановилась на конфигурации `external/Android-RootCore/root-core/build.gradle.kts`: современный Android Gradle Plugin запрещает передавать `Provider<Directory>` в Android SourceSet API (`assets.srcDir`).
- В upstream репозитории `IgorZaharchuk/Android-RootCore` исправлено объявление assets source directory: теперь передаётся конкретный `File` через `generatedRootCoreAssets.get().asFile`. Существующая явная зависимость `preBuild -> extractRootCoreBootstrapDex` сохранена, поэтому генерация assets остаётся упорядоченной до сборки.
- Upstream commit: `5124a3c6659a0a686761a977a59c99fb3b2215cc` (ветка `main`).
- Следующий шаг — обновить gitlink submodule в DroneGCS и прогнать CI. Само исправление пока не считается проверенным сборкой; Android APK и физические проверки не подтверждены.
- PR #15 остаётся draft/open и не слит.

## Этап 2026-12-22 — CI после исправления Android-RootCore

- GitHub Actions run #1091 (`51037331205`) для commit `27f1e30cab7b7a393fd35461ae48561bf00370ac` завершился успешно.
- Успешно прошли загрузка/подготовка LiteRT SDK, AI core/preprocessing/YOLO unit tests, сборка Production и Test Lab Release APK, проверка native compile flags, проверка упаковки Qualcomm HTP libraries и идентичности tracker binary в обоих APK.
- Оба Release APK успешно загружены как workflow artifacts.
- Исправление `Provider<Directory>` в Android-RootCore подтверждено полным CI workflow.
- Это подтверждение CI-сборки, не физического запуска или проверки на Galaxy Z Fold 7.
- PR #15 остаётся draft/open; merge не выполнялся.


## Этап 2026-12-22 — принято решение перейти с COCO на VisDrone

- Пользователь утвердил VisDrone2019-DET как основную целевую detection-базу для новой модели в Test Lab и Production. COCO больше не является целевой taxonomy/calibration базой этого детектора.
- COCO-pretrained checkpoint допустим только как initialization для transfer learning; итоговая модель должна быть обучена/дообучена на исходных 10 классах VisDrone. COCO128 и COCO labels запрещены как calibration set для VisDrone-модели.
- Сохранено разделение исходных VisDrone class ID/name и canonical runtime labels. Mapping выполняется до class-aware NMS и tracker: pedestrian+people→person; bicycle+motor+tricycle+awning-tricycle→light_vehicle; car+van+truck+bus→road_vehicle. Предварительное правило агрегации score — max по source classes внутри canonical class; требует unit tests и проверки качества.
- VisDrone не покрывает other_drone, pole, wire, branch, tree, wall, fence в нужном forward-FPV домене. Нельзя заявлять эти классы поддержанными без отдельной разметки/источников.
- Отмечен licensing gap: официальные материалы VisDrone/Ultralytics не дают ясного license grant для VisDrone2019-DET. До распространения dataset/annotations/derived bundles нужно получить и зафиксировать условия правообладателя; non-commercial intent сам по себе не заменяет лицензию.
- Обновлён `docs/forward-collision-detector-contract.md`, раздел 13: training/data policy, canonical mapping, manifest/P3/HTP acceptance и Gate 0–3.
- Это docs-only фиксация решения. Dataset, weights, model assets, runtime, Gradle, workflow и APK не менялись; Android build/CI не запускались. Физических тестов на Fold 7 в этом этапе нет.
- Production migration разрешена как целевое направление, но cutover не автоматический: сначала Gate 0, затем Test Lab Gate 1 и проверка качества/HTP/P3/tracker; после этого отдельный Production diff и rollback plan.
- PR #15 остаётся draft/open и не слит; команда «сливаем» не поступала.

### Следующий шаг
- Начать Gate 0: проверить доступные VisDrone-DET архивы и их точные права/происхождение, закрепить split/checksum inventory, затем написать read-only audit + deterministic annotation conversion tests. Не запускать training/export до завершения dataset audit.

## Уточнение 2026-12-22 — source class сохраняется отдельно от canonical group

- Пользователь подтвердил, что объединение VisDrone 10 source classes в 3 canonical groups не должно уничтожать исходную классификацию.
- Детектор сохраняет исходные class ID/name; canonical group добавляется как отдельное поле. Например: `source_class=bicycle`, `canonical_class=light_vehicle`.
- Canonical group используется как стабильная категория для class-aware NMS и tracker association. Изменение source class между кадрами само по себе не должно разрывать трек, если геометрия и движение подтверждают непрерывность объекта.
- Source class и его историю сохранять в detection/track metadata; downstream threat assessment может использовать подкласс, если его практическая польза подтверждена измерениями.
- Обновлён `docs/forward-collision-detector-contract.md`: разделы VisDrone mapping, detection output contract и P3/tracker contract уточнены в соответствии с этим принципом.
- Это docs-only изменение. Код, модель, labels, веса, APK и Production runtime не менялись; Android build/CI и физические тесты на Fold 7 не запускались.
- PR #15 не слит; для слияния по-прежнему требуется явная команда пользователя «сливаем».


## Начат Gate 0 — VisDrone-DET source audit и annotation contract (2026-12-22)

- Сверен актуальный HEAD рабочей ветки: `ba1ca80c050610a8effd45a9a72b77a8a07dece8`; PR #15 остаётся draft/open и не слит.
- Официальный VisDrone README подтверждает отдельные DET архивы train (1.44 GB), val (0.07 GB), test-dev (0.28 GB); test-dev GT доступен. Текущий upstream README revision: `4364e8265275dfa44fd8f767b5180af58580194d`.
- Уточнён исходный annotation contract по официальному VisDrone toolkit/формату: 8 целочисленных полей `left,top,width,height,score,category,truncation,occlusion`; category 0 = ignored regions, 1..10 = обучаемые классы, 11 = others; GT score 0 означает ignore, 1 — учитывать; truncation 0/1, occlusion 0/1/2.
- Это важно: «10 классов» — только IDs 1..10. IDs 0 и 11 нельзя ошибочно обучать как дополнительные классы. Ultralytics converter отбрасывает ignored regions; наш аудит/конвертер также явно исключает category 11 и GT score=0, сохраняя исходные 10 source classes.
- Начата реализация read-only audit и детерминированного YOLO label conversion в `testlab/scripts/audit_visdrone_det.py` с unit tests в `testlab/scripts/test_audit_visdrone_det.py`. Конвертер выдаёт training IDs 0..9 (source ID - 1), не выполняет canonical merge; canonical mapping остаётся runtime-stage до NMS.
- Архивы пока не скачаны/не проверены локально; archive SHA-256, фактический inventory train/val/test-dev, license/access terms и полный аудит ещё не закрыты. Training/export не запускались.
- Изменения кода и тестов требуют CI; после коммита должен быть проверен GitHub Actions. Физических проверок Fold 7 на этом этапе нет.


## Gate 0 correction — degenerate VisDrone boxes (2026-12-22)

- Повторная сверка официального описания GT и опубликованного raw split metadata выявила три нулевых по площади bbox в train. Поэтому read-only parser теперь допускает width/height = 0 для корректного аудита исходного набора, но продолжает отклонять отрицательные размеры.
- YOLO conversion исключает zero-area boxes из training labels; audit отдельно считает их в `zero_area_box_rows`. Исходные annotations не переписываются.
- Уточнено различие category 0 (ignored regions), category 11 (others) и GT score=0. В 10-class training labels допускаются только source category 1..10 с score=1 и ненулевой площадью; canonical 3-group mapping не применяется.
- Добавлен unit test на zero-area rows и отрицательные размеры. Изменения требуют повторного CI; текущий workflow run для предыдущего commit `75a397b...` ещё выполняется и не покрывает этот correction.
- Источники: официальный формат аннотации из ответа команды VisDrone и проверка raw split metadata; Ultralytics подтверждает 10-class protocol и исключение ignored/others. Архивы train/val пока не загружены и не прошли локальный audit; training/export не запускались.

## Gate 0 guardrail — explicit split roles (2026-12-22)

- CLI audit теперь требует явный `--split-name train|val|test-dev`; роль split записывается в JSON report.
- Для `test-dev` запрещена генерация YOLO training labels: этот split остаётся evaluation-only. Train и val допускают отдельную конвертацию; калибровочный набор будет выделяться только из разрешённых train/val материалов после аудита и отдельной фиксации.
- Добавлен unit test, подтверждающий, что test-dev можно аудировать, но нельзя конвертировать в training labels.
- Кодовые изменения ожидают GitHub Actions на актуальном HEAD. Ни один VisDrone архив пока не загружен; model training/export не запускались.

## Предварительный shortlist готовых VisDrone detector checkpoints (2026-12-22)

### Основной кандидат для Test Lab
- Выбран для первичной технической проверки: `EdgeFirst/visdrone-yolo26-det`, вариант YOLO26n. Причина — совпадает семейство архитектуры с текущим DroneGCS YOLO26 pipeline и модельная карта заявляет ровно 10 исходных VisDrone-DET классов.
- В опубликованной ONNX FP32 validation на VisDrone val (548 изображений): Nano 640 — APs 10.32%, AP 18.38%, AP50 32.52%; Nano 1280 — APs 20.68%, AP 29.14%, AP50 47.93%; Nano 1344x768 — APs 21.57%, AP 30.49%, AP50 49.68%. Это авторские reference metrics, не наши независимые результаты и не forward-FPV/Fold 7 метрики.
- Для первого A/B сравнения рассмотреть 1280 square (проще сопоставить с текущим preprocessing) и 1344x768 (выше опубликованный APs и ближе к широкому FPV кадру). Решение о размере принимать после проверки памяти, времени и качества на одинаковых кадрах.
- Model card публикует Qualcomm QNN артефакты, но явно маркирует их как offline-compiled для Dragonwing IQ-9075 / Hexagon v73 и указывает, что они загружаются только на IQ-9075. Эти файлы нельзя считать совместимыми с Galaxy Z Fold 7. Для Fold 7 потребуется platform-neutral ONNX FP16/FP32 и отдельная компиляция/валидация под доступный QNN runtime/HTP на целевом устройстве.
- До интеграции обязательно инспектировать реальный ONNX graph: input/output names, shape, layout, dtype, box/score encoding, class order, NMS behavior. Отдельно проверить наличие/отсутствие P3 output и совместимость с текущим tracker descriptor contract. Нельзя считать готовую модель drop-in заменой текущему артефакту DroneGCS, у которого фактически измерены detection output [1,84,33600] и P3 [1,64,160,160] INT8.

### Резервные кандидаты
- `EdgeFirst/visdrone-yolo11-det` — также 10 классов, есть ONNX FP16/FP32 и различные input variants; интересен для сравнения accuracy, но требует отдельной проверки output/P3 contract и имеет меньший приоритет из-за отличия архитектуры от текущего YOLO26 runtime.
- `Polymanius/skyPeak-11n` — YOLO11n, 10 классов, обучена на полном VisDrone train, 960 px; автор сообщает VisDrone val mAP50=0.425 и mAP50-95=0.248. Дополнительный baseline, если EdgeFirst export не подойдёт.
- `dronefreak/visdrone-yolo11n` пока не включать в первый shortlist: модельная карта описывает 10 VisDrone классов, но также включает `others` как одиннадцатый class entry (с нулевым AP). Это расходится с нашим строгим 10-class source contract и требует выяснения фактического class count/output.

### Лицензии и ограничения
- Model cards EdgeFirst и Polymanius указывают AGPL-3.0 для весов/производной модели; EdgeFirst отдельно указывает CC BY-NC 4.0 для собственных validation results/card metadata. Эти лицензии не взаимозаменяемы.
- Model cards ссылаются на ограничения VisDrone dataset (в частности, CC BY-NC-SA 3.0), но официальные условия доступа/использования датасета всё ещё требуют отдельного подтверждения. Не публиковать веса, dataset copies, annotations или derived bundles до закрытия license/provenance gate.
- Никакие сторонние веса/датасеты пока не скачивались и не добавлялись в репозиторий. Production, Test Lab runtime, APK и model assets не менялись.

### Источники и текущий статус
- EdgeFirst YOLO26 VisDrone model card: https://huggingface.co/EdgeFirst/visdrone-yolo26-det
- EdgeFirst YOLO11 VisDrone model card: https://huggingface.co/EdgeFirst/visdrone-yolo11-det
- Polymanius YOLO11n model card: https://huggingface.co/Polymanius/skyPeak-11n
- dronefreak YOLO11n model card: https://huggingface.co/dronefreak/visdrone-yolo11n
- На момент записи branch HEAD = `f448a50cfbc440817ce6ec5c594b4882e67b7b0b`; GitHub Actions run `51060079503` для этого SHA находится в pending. Предыдущий run `51052918314` относится к старому SHA `75a397b...` и не заменяет проверку актуального HEAD.
- Это docs-only запись: Android build/CI и физический тест Fold 7 для неё не требуются. Модельный download, graph inspection и HTP execution ещё не выполнялись.

## Уточнение по EdgeFirst VisDrone YOLO26n: input variants и ONNX contract (2026-12-22)

- Повторно изучена актуальная model card `EdgeFirst/visdrone-yolo26-det` и документация EdgeFirst Model Metadata / Ultralytics export.
- Важное уточнение по вариантам:
  - `1280/` — full-frame weights, один проход 1280×1280.
  - `1344x768/` — веса обучались на 640×640 tiles, но inference выполняется одним проходом по полному кадру 1344×768. Это не тот же checkpoint, что 1280 full-frame.
  - `tiled/` — tiled inference/SAHI: кадр режется на 640×640 patches, каждый прогоняется отдельно, затем результаты объединяются; latency зависит от количества tiles.
- Опубликованные Nano ONNX FP32 val metrics:
  - 1280 full-frame: APs 20.68%, AP 29.14%, AP50 47.93%.
  - 1344×768 tiled-trained/full-frame-inference: APs 21.57%, AP 30.49%, AP50 49.68%.
  - 640 full-frame: APs 10.32%, AP 18.38%, AP50 32.52%.
  Это self-reported результаты EdgeFirst на VisDrone2019-DET val (548 изображений), не независимый DroneGCS benchmark и не forward-FPV/Fold 7 метрики.
- В model card перечислены ONNX FP16 и FP32 artifacts для обоих вариантов, а также INT8 TFLite и аппаратно-специфичные QNN артефакты. Для QNN прямо указано: offline-compiled Hexagon v73 context binary, загружается только на Qualcomm Dragonwing IQ-9075; не использовать как готовую модель для Galaxy Z Fold 7.
- EdgeFirst указывает, что ONNX содержит встроенную `edgefirst` metadata property и `labels`; это позволит извлечь training session/dataset/calibration/converter provenance и class names после получения файла.
- Общая документация EdgeFirst metadata описывает logical outputs и физические tensors; Ultralytics YOLO26 output зависит от export path: raw one-to-many обычно `[1, 4+nc, N]`, end-to-end NMS-free — `[1, max_det, 6]`. Для 10 VisDrone classes raw output обычно имеет 14 каналов, но это только ожидаемая форма по общему export contract, не подтверждённая инспекцией конкретного EdgeFirst файла.
- Model card не подтверждает наличие P3 feature output в публикуемых ONNX. Поэтому до получения файла считать P3 отсутствующим/неизвестным; не рассчитывать на совместимость с существующим tracker descriptor `[1,64,160,160]`. Если P3 не экспортирован, это отдельная адаптация/пересмотр tracker descriptor, не повод синтезировать или переинтерпретировать tensor.
- Для первого технического benchmark держать два независимых кандидата: 1280 full-frame и 1344×768 tiled-trained/full-frame-inference. Не объединять их в один вариант. Сравнить на одинаковом FPV holdout с учётом small-object recall, end-to-end latency, peak memory и thermal stability.
- Текущая среда выполнения не смогла получить бинарный ONNX с Hugging Face (сетевое разрешение имени недоступно); файл не скачан, SHA-256 и фактические input/output tensors не проверены. Следующий шаг — запуск read-only inspector на бинарном артефакте в GitHub Actions runner либо в доступной пользователю среде. Не заявлять, что P3/HTP/реальный output contract уже проверены.
- Источники:
  - https://huggingface.co/EdgeFirst/visdrone-yolo26-det
  - https://doc.edgefirst.ai/test/models/metadata/
  - https://docs.ultralytics.com/guides/end2end-detection/
- Изменение только в WORK_LOG.md; Android build/CI не запускался по правилу docs-only. На момент проверки branch HEAD до этой записи: `a1ad25c50cbd3f3d1bef56be3e28e0d354b4685e`; run `51062458223` для этого docs commit был pending. Production/Test Lab runtime, model assets, APK и физические проверки Fold 7 не менялись.


## Этап 2026-12-22 — реальная инспекция EdgeFirst VisDrone YOLO26n ONNX

### Инструменты и CI
- Добавлен `testlab/scripts/inspect_visdrone_onnx.py`: скачивает два публичных FP16 ONNX из pinned Hugging Face revision, вычисляет SHA-256, проверяет ONNX graph и сохраняет метаданные/формы входов и выходов. Веса находятся только во временной директории runner.
- Добавлены unit tests `testlab/scripts/test_inspect_visdrone_onnx.py` и отдельный workflow `.github/workflows/visdrone-model-inspection.yml` (push по целевым путям + workflow_dispatch). Android build в этом workflow не запускается.
- Workflow run #1 (`51063459990`), commit `91b88b1f7488a8d8c914bde27fb1d866b504caf2`: **completed / success**. Успешны установка ONNX 1.19.0, все 6 unit tests, загрузка/проверка обоих ONNX и публикация metadata-only artifact `visdrone-onnx-inspection` (artifact ID `17547449281`, срок хранения 14 дней).
- Hugging Face revision prefix `ed4f6e7` разрешён в полный immutable commit `ed4f6e79529666a452b3f89021a403a663e389d1`. Ни один ONNX файл не добавлен в Git или сохранён в workflow artifact.

### Фактический ONNX contract

| Параметр | 1280 full-frame | 1344×768 tiled-trained / whole-frame inference |
|---|---|---|
| SHA-256 | `0c5d150edf50e54baf01fc7b32c1debb180a0f243925d44739640845e998cd92` | `4d15647e7c5b14e4208a0e1d895419c9e0ed4c375a3ab542aec15c1090472c8b` |
| Размер | 5,284,968 bytes | 5,136,892 bytes |
| Input | `images`, FLOAT16, `[1,3,1280,1280]` | `images`, FLOAT16, `[1,3,768,1344]` |
| Output | `output0`, FLOAT16, `[1,14,33600]` | `output0`, FLOAT16, `[1,14,21168]` |
| Classes | 10, exact match | 10, exact match |
| External P3 | отсутствует | отсутствует |

- В обоих артефактах ONNX IR v7, opset 13, decoder metadata `yolo26`, `end2end=false`, `normalized=true`, `encoding=direct`, `score_format=per_class`, class-aware NMS. Metadata задаёт channels 0..4 как boxes и 4..14 как per-class scores с sigmoid; NMS должен выполняться внешним postprocessor.
- Input metadata указывает RGB, letterbox и unsigned normalization. Нужна отдельная проверка числового preprocessing parity перед интеграцией; одного описания metadata недостаточно.
- Оба output — raw detection tensor с 4 box channels + 10 class scores, а не end-to-end `[1,max_det,6]`. Существующий COCO detector output contract нельзя переиспользовать без адаптации декодера и class mapping.
- В обоих ONNX graph ровно один внешний output `output0`; rank-4 feature output отсутствует. В metadata есть strides [8,16,32] и подсказка detection head, но это не экспорт P3 tensor. Текущий DroneGCS tracker descriptor `[1,64,160,160]` **не совместим как готовый внешний output**. Нельзя извлекать его из внутренних узлов без отдельного graph surgery/export и повторной валидации.
- Для 1280 output count 33,600; для 1344×768 — 21,168. В обоих случаях 14 каналов соответствуют 4 box + 10 source classes.
- Labels из ONNX metadata точно совпадают с нашим source class order: pedestrian, people, bicycle, car, van, truck, tricycle, awning-tricycle, bus, motor.

### Решения и ограничения
- Модельный контракт теперь фактически известен, но **это не означает runtime compatibility**: accuracy на FPV holdout, preprocessing parity, NMS parity, HTP/QNN compilation, memory/latency/thermal и Fold 7 ещё не проверялись.
- Ни один из двух вариантов пока не выбран победителем. Сравнение качества/скорости на одинаковом FPV holdout остаётся следующим этапом.
- HF API cardData сообщает `agpl-3.0`; учитывать AGPL-3.0 как лицензию модели до отдельной юридической проверки. Не смешивать её с CC BY-NC-4.0, указанной в BibTeX citation/model-card material для публикационных результатов. Датасетный rights/access gate остаётся открытым.
- Production, Test Lab runtime, Android assets и текущий production detector не менялись. PR #15 остаётся draft/open; не сливать без команды «сливаем».
- Отдельный Android CI run для PR может выполняться из-за существующего PR trigger; его статус нужно оценивать независимо от успешного специализированного ONNX inspection workflow.

### Источники и артефакт
- Model card: https://huggingface.co/EdgeFirst/visdrone-yolo26-det
- Pinned repository revision: https://huggingface.co/EdgeFirst/visdrone-yolo26-det/tree/ed4f6e79529666a452b3f89021a403a663e389d1
- Inspection workflow: https://github.com/IgorZaharchuk/DroneGCS/actions/runs/51063459990
- Artifact: `visdrone-onnx-inspection` (JSON report only; 14-day retention).
- Branch HEAD на момент добавления записи: `91b88b1f7488a8d8c914bde27fb1d866b504caf2`.


## Этап 2026-12-22 — проверка возможности восстановить P3 для VisDrone YOLO26

### Подтверждено по исходникам DroneGCS
- В проекте уже есть экспорт YOLO26 с P3 через Ultralytics `embed=1`: `testlab/scripts/prepare_ultralytics_tracker_models.py` (FP32) и `testlab/scripts/prepare_yolo26_w8a8_1280.py` (W8A8). Оба экспортируют модель из PyTorch checkpoint `.pt`, затем проверяют два LiteRT outputs: detections и P3.
- Текущий ожидаемый COCO detection output — `[1,84,N]` (4 box + 80 classes); текущий P3 контракт — `[1,64,H/8,W/8]`. Это исследовательский экспорт в Test Lab, не доказательство VisDrone совместимости.
- Production `TrackedYoloDetector.kt` жёстко настроен на 80 COCO классов и текущий 1280 W8A8 asset. Его нельзя переключать на VisDrone простым изменением числа классов: нужен отдельный VisDrone model profile, decoder/class mapping, HTP P3 quantization validation и rollback plan. Ничего из этого в рамках этапа не менялось.

### Подтверждено по Ultralytics
- Документация Ultralytics описывает `embed=1` как добавление первого Detect feature map (самый мелкий stride, обычно stride 8) дополнительным выходом после detection output. Это даёт технический путь получить P3 из исходного PyTorch Detect checkpoint без второго backbone pass.
- Каналы feature map и совместимость с HTP не гарантируются общим описанием: для VisDrone checkpoint необходимо измерить фактическую форму/тип P3 и отдельно экспортировать/проверить FP32 и W8A8 LiteRT.

### Блокер для EdgeFirst VisDrone checkpoint
- Публичный EdgeFirst VisDrone model repository содержит опубликованные ONNX/TFLite артефакты и training-session ссылку; опубликованный ONNX не содержит внешнего P3 output.
- В доступной публичной файловой структуре не обнаружен PyTorch `.pt` checkpoint. Training-session page открывается как JS-only приложение; наличие downloadable PyTorch checkpoint из доступных материалов не подтверждено.
- Нельзя применить `embed=1` постфактум к опубликованному ONNX: этот параметр применяется при экспорте исходной модели. Не следует извлекать произвольный внутренний ONNX узел и объявлять его P3 без подтверждения producer semantics и повторной проверки.
- Следующий gate: получить исходный VisDrone YOLO26 PyTorch checkpoint с правом его использования/экспорта (например, подтверждённый artifact из EdgeFirst Studio) либо после закрытия dataset rights gate обучить собственный VisDrone checkpoint. Затем выполнить отдельный Test Lab export probe с `embed=1`: detection output `[1,14,N]`, P3 output фактической формы, сравнение detection parity с reference ONNX, FP32/W8A8 quantization metadata и HTP compilation/runtime. До этого tracker descriptor не менять.

### Вывод и статус
- **Технически P3 экспорт поддерживается Ultralytics; наличие P3 в конкретном EdgeFirst VisDrone checkpoint пока не доказано и публичный .pt не найден.** Это не архитектурный тупик, а вопрос доступа к исходному checkpoint и его экспортируемости.
- Документационные/исследовательские изменения only; Android build/CI не запускался. Production, Test Lab runtime/assets, PR merge state и физические проверки Fold 7 не менялись.
- Источники: https://docs.ultralytics.com/modes/export/ ; https://huggingface.co/EdgeFirst/visdrone-yolo26-det ; https://doc.edgefirst.ai/latest/models/ultralytics/ ; https://edgefirst.studio/public/p-a30/exp-be1/trainings

## Этап 2026-12-22 — начальная геометрия VisDrone ROI для Test Lab

- Пользователь утвердил для горизонтального кадра 1920×1080 квадратный ROI 1024×1024, центрированный по X и максимально смещённый вниз: left=448, top=56, right=1472, bottom=1080. Боковые области вне ROI зарезервированы под телеметрию ArduPilot и не должны участвовать в детекции; полный видеопоток остаётся без обрезки.
- В ai-preprocess добавлен SourcePixelCrop: проверяет границы/чётность 4:2:0, строит bottom-centered square crop и переводит crop-local normalized boxes обратно в normalized coordinates полного исходного кадра.
- Добавлены четыре unit tests: точная геометрия 1920×1080 → 1024×1024, обратное преобразование координат, отказ при неподходящей высоте и нечётном размере.
- Коммиты: e3d57cfc29df29970ff4311ac95466231549f00f (geometry helper), 2952567cf947e15d0eb535f9d0620e0a149caaa1 (unit tests). Изменения только в общей библиотеке preprocessing и пока не подключены к detector runtime; Production поведение не меняется.
- Важно: это первый кодовый шаг, не готовая VisDrone интеграция. Текущий CameraAiTestActivity напрямую создаёт Production TrackedYoloDetector (COCO/80 classes), а testlab собирает shared app source. Следующий шаг — выделить отдельный Test Lab VisDrone detector/profile и подключить ROI в существующий GPU preprocessing без NV21/Bitmap/дополнительной копии; Production detector оставить нетронутым.
- Текущий checkpoint yolo26s_visdrone_1024.pt не обнаружен среди доступных файлов текущего рабочего окружения. Ранее сообщённые hash/metadata не заменяют бинарный файл для безопасного export probe. До экспорта не выполнять torch.load(weights_only=False) и не встраивать checkpoint в Git/APK.
- Android CI для этих Kotlin changes должен проверить :ai-preprocess:testDebugUnitTest и обе Release APK; результат CI пока не подтверждён. Физический запуск на Z Fold 7 не выполнялся. PR #15 остаётся draft/open и не слит.

## Этап: физическое разделение Test Lab и Production

- Коммит: `4ba67da6cffcbfc105d947d17449a0b14211418f`.
- Ветка: `feature/testlab-production-parity`.
- Test Lab теперь владеет исходниками диагностического интерфейса и инструментов: `MainActivity` (USB/UVC-панель), `CameraAiTestActivity`, `UvcCaptureActivity`, `DeviceDiagnostics`, `AppFileLogger`. Они перемещены в `:testlab` и больше не компилируются из `:app`.
- `:testlab` больше не подключает весь каталог `app/src/main/java`; это устраняет случайное попадание тестовых Activity в Production APK.
- В `:app` создан отдельный минимальный Compose-экран-заготовка. Production-манифест содержит только launcher Activity; удалены camera permission, USB host feature и регистрации тестовых Activity.
- Из Production Gradle dependencies удалены CameraX, Fragment и AUSBC/UVC. Общие AI-модули и единый Rust tracker JNI build остаются подключёнными к Production и Test Lab.
- Test Lab сохраняет CameraX, AUSBC/UVC, диагностические экраны, root/device telemetry и тестовый каталог.
- Проверка исходников/манифестов выполнена чтением GitHub после коммита. Android CI для нового коммита ещё не подтверждён; физическая проверка на Z Fold 7 не выполнялась.
- Production APK намеренно остаётся минимальной оболочкой и не предназначен для полётной эксплуатации до завершения Test Lab и отдельной приёмки.

## Этап 2026-12-22 — VisDrone: исходная таксономия и canonical NMS

- Коммит: `91f041f20df154bd55f809f39fbd2e910f0108c2`.
- Добавлен `VisDroneLabels` с точным порядком 10 исходных классов VisDrone-DET (zero-based индексы модели соответствуют category ID 1..10 минус 1).
- Зафиксированы три канонические группы: person (pedestrian, people), light_vehicle (bicycle, tricycle, awning-tricycle, motor), road_vehicle (car, van, truck, bus).
- В `YoloDecoderConfig` добавлен необязательный `classGroupIds`; NMS может подавлять межподклассовые дубликаты внутри одной канонической группы, сохраняя исходный `Detection.classId` и label у выбранной детекции.
- Добавлены тесты: bicycle/tricycle объединяются для NMS без потери source class; pedestrian/car остаются разными группами при геометрическом перекрытии.
- Это первый алгоритмический слой миграции, не подключение новой модели: `TrackedYoloDetector` пока остаётся COCO/80-class, а Test Lab runtime пока не переключён на VisDrone.
- Tracker association пока не переведён на canonical IDs: сначала нужно согласовать передачу canonical ID в tracker без потери source-class metadata/history. Не подменять source class canonical ID в Detection.
- HTP/QNN, P3 и preprocessing ROI ещё не интегрированы в модельный runtime; не использовать COCO P3 quantization contract для VisDrone.
- CI для коммита запущен автоматически; результат ожидается. Физический Z Fold 7 не проверялся.

## 2026-12-22 — VisDrone CI correction and canonical NMS completion

- Android CI #1114 (`51073107039`) for `499d84f` failed before Android compilation, in `python -m unittest discover -s testlab/scripts -p 'test_*.py'`.
- Exact failures: the audit counted a zero-area source-class row as a valid training row; a zero-area conversion fixture expected a Y center inconsistent with its source coordinates.
- Fixed valid-row accounting to exclude zero-width/zero-height boxes while retaining them in the raw audit counters. Corrected the fixture coordinates. Commits: `5fd7102b129c10345ac96c754cbb92d7897dcb19`, `205815058e5679877c4bb7be30271b734f9a434a`.
- Found and fixed a second NMS wiring gap: canonical `classGroupIds` had been passed to loose recovery NMS but not to the regular tracker-candidate NMS. Both passes now use the same configured canonical grouping. Added a decoder test proving pedestrian/people duplicates collapse in both candidate sets while retaining the winning source class. Commits: `d8ebff106c4d6aa744919377a4fb53c6ccf2c0e1`, `bb64381bdcd246d7bfabeedcc206d0182689a4a2`.
- Current branch head verified as `bb64381bdcd246d7bfabeedcc206d0182689a4a2`. No new Actions run for the corrective commits was visible at the time of this update; therefore the fixes are committed but not yet CI-verified.
- Tracker association remains exact source-class matching in Rust. Next change must pass canonical IDs to association while preserving source class and subclass history in the app-visible track metadata. Do not treat this as complete yet.
- `TrackedYoloDetector` remains COCO/80-class. No VisDrone model has been wired into Test Lab, and no Production cutover has occurred.
- The approved bottom-centred 1024×1024 ROI helper exists and is unit-tested, but is not yet applied to the live Vulkan YUV→HTP path. HTP/P3 export contract for the chosen VisDrone checkpoint is still a prerequisite.
- No physical Fold 7 test was performed during this step.


## 2026-12-22 — VisDrone canonical tracker identity contract

- Added optional canonical association IDs to the shared Kotlin-to-Rust tracker adapter. `UltralyticsTrackerSession.update(..., classGroupIds=...)` maps both regular detections and recovery candidates to canonical IDs in the native rows; original `Detection.classId` and labels are never overwritten.
- Added shared `TrackerClassMapping` and bounded `TrackClassHistory` utilities. A stable canonical ID can retain an ordered source-subclass transition history (for example pedestrian -> people -> pedestrian); repeated observations of the same subclass do not duplicate history. A canonical-group change for one track ID is rejected.
- Extended `Detection` with backward-compatible optional `canonicalClassId` and `sourceClassHistory` metadata fields.
- Added JVM unit tests for canonical mapping, invalid source IDs, subclass transitions, canonical identity stability, reset, and bounded history storage.
- This is a reusable contract only: current `TrackedYoloDetector` remains COCO/80-class and does not pass VisDrone mappings. No VisDrone model/runtime cutover, P3/HTP changes, ROI integration, or Production behavior changes are included.
- Android CI must verify this code change. No physical Z Fold 7 test has been performed.


## 2026-12-22 — Полный отказ от COCO и переход на VisDrone

- Пользователь отменил прежнюю стратегию хранения COCO для отката и одобрил полную миграцию: COCO-модели, веса, калибровочные наборы, конфигурации и резервные runtime-пути не должны оставаться в Production, Test Lab, CI или репозитории.
- Удалён прежний Android CI путь, который скачивал стандартный `yolo26n.pt`, экспортировал COCO FP32/W8A8 P3-модели, копировал W8A8 asset в Production и создавал INT8 calibration из COCO128 + кадров тестового видео. Теперь CI подготавливает только тестовое видео и запускает общие проверки/сборку.
- Удалены COCO-специфичный `CocoLabels`, старый 80-классовый COCO `TrackedYoloDetector` и три скрипта экспорта/калибровки стандартного YOLO26n.
- Добавлен явный `VisDroneDetector` runtime gate. Он не загружает старые веса и не выполняет ложную подмену: до безопасного экспорта VisDrone checkpoint с проверенными detection/P3 tensor contracts и HTP совместимостью Test Lab показывает понятную причину недоступности инференса. COCO fallback отсутствует.
- Phone Camera AI Test UI переименован под VisDrone. Общий YoloDecoder, NMS, source taxonomy, preprocessing и Rust tracker остаются общими и не удаляются только из-за прежнего использования с COCO.
- Это миграционный шаг, не готовый VisDrone inference runtime. Требуется повторно загрузить VisDrone checkpoint для безопасного export probe; прежний файл не доступен в текущем рабочем окружении. Не использовать небезопасный pickle load.
- Android CI для нового commit должен подтвердить Python tests, Kotlin tests, оба Release APK и проверку состава APK. Физический Z Fold 7 test не выполнялся. PR #15 остаётся draft/open и не слит.

## 2026-12-22 — Fix VisDrone migration CI compilation

- Android CI run #1120 reached the release build after Python tooling, dataset audit, QAIRT/LiteRT staging, tracker extraction tests, and AI core/preprocess/YOLO unit tests passed.
- The build failed in `:ai-backend-litert:compileReleaseKotlin`: `UltralyticsTrackerSession.kt` referenced `TrackerClassMapping` from `:ai-core` without importing it.
- Added the missing `ru.dronegcs.ai.core.TrackerClassMapping` import. No behavior or model contract changed.
- Commit: `2f127a6ac664826e25438276676401115f5225c2`. Awaiting a fresh Android CI result; this fix is not considered validated until the new run passes.
## 2026-12-22 — Continue complete COCO-to-VisDrone migration

- CI #1120 failed at Kotlin compilation because :ai-backend-litert referenced TrackerClassMapping without importing it. Added the missing import in commit 2f127a6; the next CI #1121 was cancelled while the branch continued changing, so it is not a validation result.
- Found a remaining COCO-only path missed by the first cleanup: UltralyticsTrackerVideoBenchmark.kt still imported CocoLabels, assumed 80 classes, and referenced legacy YOLO26n FP32/W8A8 profiles. Replaced that benchmark implementation with an explicit SKIP gate until a validated VisDrone model and its actual P3/HTP contract are staged. No COCO model is relabelled as VisDrone.
- Bounded source-class history per track to 32 transitions in addition to the 2048-track LRU bound; added a unit test for truncation.
- Connected source-class history to the shared LiteRT tracker adapter when a canonical class mapping is supplied. Matched detections retain original source IDs; predicted outputs (detectionIndex < 0) recover metadata by track ID. Tracker reset, close, and non-increasing source PTS clear history. Canonical output IDs are checked against the supplied mapping.
- Commits for this tranche: f1961d8 (bounded history), 12704c6 (history test), 8170a78 (tracker metadata integration), 64029c2 (canonical ID verification fix), 67fcc58 (remove legacy COCO benchmark profiles).
- CI #1127 is running against the benchmark cleanup commit. Earlier CI #1121 was cancelled; neither run is yet a successful build validation.
- The active VisDroneDetector remains a deliberate readiness gate, not a working inference backend. The uploaded YOLO26s VisDrone checkpoint has been re-confirmed in the workspace by SHA-256, but no safe ONNX export or P3/HTP/device validation has been completed. The old EdgeFirst inspection workflow is a separate candidate inspection and is not evidence that the user's YOLO26s checkpoint is export-ready.
- Added a temporary GitHub Actions cleanup workflow with Actions-write permission scoped to one job. It found and deleted all four remaining legacy COCO YOLO26n model cache entries (the two retired FP32 P3 and two W8A8 P3 keys). The cleanup job completed successfully; QAIRT, Android SDK, and AUSBC caches were not targeted.
- The temporary cache-cleanup workflow is removed after its successful one-time run; only its audit result remains in this work log.
## 2026-12-22 — Preserve VisDrone source subclasses on NMS recovery

- Review of the Rust tracker output showed that regular matched hits carry a detection index, but NMS-recovered hits intentionally return `detectionIndex = -1`. The first metadata integration therefore retained the prior source subclass for recovery hits and could miss a genuine source-class transition.
- Added a conservative recovery-candidate resolver in `ai-core`: it requires matching confidence, the same canonical class group, minimum IoU 0.25, and an unambiguous best-IoU margin of 0.05. Ambiguous or unsupported matches do not guess a source subclass.
- The LiteRT tracker adapter now resolves source subclass metadata for recovered hits and records valid transitions in the same bounded track history. Native association still uses canonical class IDs; original source classes remain metadata only.
- Added unit tests for successful recovery matching, ambiguous overlapping candidates, and confidence mismatch. Android CI is required to validate the Kotlin changes; no local Gradle/Android build has been claimed.
- Commits: `ca13175` (recovery source-class resolver), `4a2aa67` (tests), `d857cbd` (LiteRT adapter integration).


## 2026-12-22 — Fix Test Lab detector reference after COCO removal
- Android CI #1134 failed at `:testlab:compileReleaseKotlin`: `UvcCaptureActivity.kt` still imported and instantiated the removed `TrackedYoloDetector` (two unresolved references).
- Replaced the stale reference with the shared `VisDroneDetector` readiness gate. Updated UVC AI status/log text so it no longer claims a YOLO26n COCO runtime is initializing; the UI now reports that VisDrone inference remains gated until a validated export is staged.
- Preserved the intentional no-COCO-fallback behavior. This is a compile fix and status correction, not a claim that VisDrone inference is operational.
- Validation: pending Android CI on this commit.


## 2026-12-22 — Recover old detector pipeline as migration reference

- Retrieved the deleted `TrackedYoloDetector.kt` implementation from PR #15's full patch (not by restoring it to the branch). This confirms the prior runtime sequence: direct NV21/YUV420 frame input → Vulkan CHW preprocessing → persistent FastRPC HTP inference → profiled YOLO decode/NMS → optional P3 descriptor sampling → Vulkan GPU GMC → shared `UltralyticsTrackerSession` → tracked overlay detections.
- The old implementation is not safe to restore unchanged: it hardcodes 80 COCO classes, COCO labels, 1280 input, an 80-class output buffer, COCO-specific INT8 P3 quantization (scale 0.020, zero point -114), and a P3 64-channel descriptor contract. None of those model-specific values may be carried into VisDrone without actual export evidence.
- The reusable native API has both a one-output FastRPC HTP initializer and a separate detection+P3 initializer. This matters because the inspected EdgeFirst VisDrone ONNX candidate exposes only the detection output and no external P3 tensor; its model graph does not qualify for the old P3 path. A VisDrone export with a validated P3 output would be a different model contract and must be inspected independently.
- The old pipeline is therefore retained only as an architectural reference. No COCO source, model, config, weight, cache, or fallback has been restored. No new detector implementation was committed in this step.
- Next engineering gate: choose and safely export the exact VisDrone checkpoint; inspect actual LiteRT input/output tensor types, shapes, quantization and preprocessing parity; determine whether a valid P3 output exists. Then implement the matching one-output or detection+P3 adapter, wire canonical class groups into the tracker, and integrate the approved bottom-centred 1024×1024 ROI into the live preprocessing path. Until then, `VisDroneDetector` remains a readiness gate and inference is not operational.
- No Android CI or physical Z Fold 7 test was run for this documentation-only audit.

## 2026-12-22 — Повторная сверка VisDrone с актуальным YUYV трактом Test Lab

### Исправление предыдущей записи
- Предыдущий раздел «Recover old detector pipeline as migration reference» описывает историческую реализацию из PR #15. Упоминание NV21/YUV420 в той последовательности **не является описанием текущего входного тракта Test Lab**.
- Не использовать извлечённый из истории PR NV21 pipeline как основу реализации VisDrone. COCO runtime и его model-specific допущения не восстанавливать.

### Актуальное состояние исходников на HEAD `91773cfbd7a5a24159e3ca088348f1d2b7482358`
- Рабочая ветка: `feature/testlab-production-parity`; PR #15 остаётся draft/open, не слит.
- Test Lab UVC path находится в `testlab/src/main/java/ru/dronegcs/UvcCaptureActivity.kt`:
  - raw callback принимает только packed YUYV;
  - кадры копируются в ограниченный пул direct buffers;
  - `UvcYuyvVideoFrame` передаёт YUYV frame в AI processor;
  - текущий `startUsbAiProcessor()` создаёт `VisDroneDetector`, который пока является readiness gate и не выполняет инференс.
- Общий preprocessing API в `ai-preprocess/.../VulkanYuvPreprocessor.kt` содержит актуальный метод `runReducedCopyYuyvHtp()`: packed UVC YUYV → Vulkan CHW FP32 → одна передача входа в persistent FastRPC HTP session. Также есть `processGmcFrameYuyvDirect()` для YUYV GMC.
- В том же общем API остаются NV21 методы для других/legacy consumers; их наличие не означает, что Test Lab использует NV21. Не удалять общие API механически без аудита Production и всех call sites.
- `ai-backend-litert/.../UltralyticsTrackerSession.kt` и Rust tracker/JNI присутствуют. Однако текущий `VisDroneDetector` не вызывает decoder, HTP inference или tracker; рабочая цепочка detector → decoder/NMS → tracker → overlay пока не восстановлена.
- `YoloDecoder` и `VisDroneLabels` поддерживают 10 source classes и canonical grouping. Это не доказывает, что реальный export tensor contract уже соответствует конфигурации decoder.
- Существующий bottom-centred 1024×1024 ROI helper не подтверждён как подключённый к live YUYV → Vulkan → HTP path.

### CI и артефакты
- Android CI run #1136, run ID `51097909743`, commit `91773cfbd7a5a24159e3ca088348f1d2b7482358`, event `pull_request`: на момент сверки status=pending, conclusion=null. Это не результат сборки.
- PR #15: open, draft, unmerged; head совпадает с `91773cfbd7a5a24159e3ca088348f1d2b7482358`.
- В текущем runtime `/mnt/data/yolo26s_visdrone_1024.pt` отсутствует; checkpoint нельзя экспортировать в этой сессии без повторного предоставления файла. Ранее выполненная статическая инспекция checkpoint не заменяет ONNX/LiteRT export или tensor-contract validation.

### Следующий инженерный шаг
1. Получить точный VisDrone checkpoint снова в доступном рабочем окружении и подтвердить SHA-256/provenance/licensing; не выполнять небезопасный pickle load.
2. Выполнить безопасный export/inspection и зафиксировать реальные input/output names, shapes, dtypes, quantization, preprocessing contract и наличие/отсутствие P3.
3. На основании фактического export contract реализовать detector adapter поверх **текущего YUYV → Vulkan → FastRPC HTP API**, а не NV21 пути. Затем соединить decoder/NMS, canonical class mapping, shared tracker и overlay.
4. Подключить согласованный 1024×1024 ROI в live YUYV preprocessing без Bitmap и лишней промежуточной копии; сохранить full-frame coordinate mapping.
5. Обновить журнал после каждого существенного коммита и записывать CI/device evidence отдельно.

### Статус проверки
- Проверены GitHub branch HEAD, PR #15, актуальные UVC activity, VisDrone readiness gate, shared tracker adapter, VisDrone labels/decoder и preprocessing API.
- Не выполнялись изменения runtime-кода, export checkpoint, Android build или физический тест Fold 7 в этом шаге.

## 2026-12-22 — Журнал скорректирован после сверки актуального тракта

- Коммит `1c0c0c51cf5f0652401d3512195af04243d33afb` добавил сверку текущего YUYV pipeline Test Lab и исправил неоднозначность предыдущего раздела об историческом NV21 detector.
- После этого journal-only commit отдельного Android CI run для нового HEAD не обнаружено; runtime-код не менялся, сборка не заявляется.
- Предыдущий Android CI #1136 (`51097909743`) относился к HEAD `91773cfbd7a5a24159e3ca088348f1d2b7482358`, на момент последней проверки был pending. Не переносить его статус на новый docs-only HEAD.
- Текущий журнал является источником правды по входному тракту: Test Lab использует packed YUYV → Vulkan → FastRPC HTP; исторический NV21 pipeline из PR не является основой VisDrone runtime.

## 2026-12-22 — YOLO26s VisDrone checkpoint re-received and safely inspected

- User re-uploaded `yolo26s_visdrone_1024.pt`; exact mounted path: `/mnt/data/yolo26s_visdrone_1024.pt`.
- File size: 20,355,205 bytes. SHA-256: `1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679` (matches the earlier recorded checkpoint hash).
- Container: PyTorch 2.10.0+cpu; Ultralytics, ONNX and ONNX Runtime are not installed.
- Static ZIP/pickle inspection found 718 archive entries and the Ultralytics 8.4.90 model metadata.
- Safe metadata deserialization succeeded with `weights_only=True` and an explicit allowlist of inert stand-in classes matching the checkpoint's Ultralytics globals plus standard PyTorch module classes. No arbitrary model code was executed; `weights_only=False` was not used.
- Confirmed metadata:
  - model scale `s`, input channels 3, `nc=10`, `end2end=true`, `reg_max=1`, `no=14`, `nl=3`, strides [8,16,32];
  - source labels: pedestrian, people, bicycle, car, van, truck, tricycle, awning-tricycle, bus, motor;
  - Detect head consumes internal feature levels from model layers [16,19,22]. This proves three internal detection scales, **not** an externally exported P3 descriptor tensor;
  - training args record `imgsz=1024`, batch 24, epochs 100, model `yolo26s.pt`, VisDrone.yaml, `format=torchscript`, `nms=false`, `agnostic_nms=false`, `max_det=300`;
  - checkpoint metadata reports precision 0.60744, recall 0.48402, mAP50 0.48412, mAP50-95 0.29291. These are checkpoint-reported validation metrics, not independently reproduced or FPV/Fold 7 results;
  - checkpoint `epoch=-1`, EMA is absent, and embedded git provenance fields are null. Exact source repository/owner provenance therefore remains unresolved;
  - embedded license field says AGPL-3.0. This does not resolve separate VisDrone dataset/weights restrictions; no redistribution or public staging is authorized by this inspection.
- No ONNX or LiteRT export was produced. Actual exported input/output names, shapes, dtypes, quantization, NMS semantics, preprocessing parity, HTP compilation, P3 availability and Fold 7 performance remain unverified.
- Next gate: obtain a trusted, pinned Ultralytics 8.4.90 export environment and export this exact checkpoint without putting weights into the public repo or Actions artifacts. Then inspect the produced model and compare preprocessing/output parity before implementing the YUYV → Vulkan → FastRPC HTP VisDrone adapter.
- No runtime source was changed and no Android CI/device test was run in this step.

## 2026-12-22 — CI status after checkpoint inspection journal commit

- Android CI run `51099754226` (workflow: Android CI) was created for HEAD `9c942c28dddbf3277d1f1d2a31d77e5a280e37f2`.
- Status at the latest query: `pending`; conclusion is null. Do not report build success or failure until the run completes.
- This HEAD contains documentation/PR-description updates only; no model export or runtime implementation was committed.


## 2026-12-22 — аудит реального VisDrone HTP/P3/tracker контракта

### Подтверждено по текущему HEAD `d8167bfc60982ae01a0e14f7bdc6a2666b6a994d`

- Текущий Test Lab путь остаётся packed YUYV → ограниченный DirectByteBuffer pool → Vulkan CHW FP32 → persistent FastRPC HTP. Метод `VulkanYuvPreprocessor.runReducedCopyYuyvHtp()` вызывает именно YUYV native entry point; NV21 entry point не является его частью.
- В `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp` уже есть отдельный FastRPC HTP initializer с P3: `initializeFastRpcReducedCopyHtpSessionWithP3()`. Он требует два model outputs: output 0 для detections и output 1 для P3.
- Текущая native P3 проверка жёстко требует `[1,64,inputSize/8,inputSize/8]`, P3 dtype FP32 или INT8 с per-tensor quantization для INT8. Инициализатор принимает только inputSize 960 или 1280.
- Текущий Rust tracker в `testlab/tracker-rust/src/lib.rs` жёстко задаёт `DESCRIPTOR_LEN = 256`: четыре sample points × 64 channels. Kotlin `UltralyticsTrackerSession` уже принимает P3 descriptor array и передаёт его в JNI, но это само по себе не снимает native Rust length constraint.
- Текущая ветка больше не содержит старые `testlab/scripts/prepare_ultralytics_tracker_models.py` и `prepare_yolo26_w8a8_1280.py`; эти пути существуют в исторических commit refs, но отсутствуют в recursive tree актуального HEAD. Исторический exporter нельзя считать действующим workflow.
- Безопасная статическая инспекция повторно загруженного YOLO26s checkpoint подтвердила 10 классов, `end2end=true`, три Detect scale и модельный input size 1024. В инертном metadata view layer 16 (P3 feed в Detect head) имеет внутренний `cv2.conv` output width 128. Это **не** доказывает форму внешнего LiteRT P3 output: она должна быть измерена после export. Не фиксировать 128 как внешний контракт до этого измерения.
- Следовательно, нельзя подключить этот checkpoint к текущему HTP/tracker простым изменением `CocoLabels` на `VisDroneLabels`: возможны сразу три реальные несовместимости — input profile 1024 против native 960/1280, P3 channel width против текущих 64, descriptor length против текущих 256. Все три требуют export evidence и/или явной versioned adapter, а не silent reshape/truncate/pad.

### Текущие состояния

- `VisDroneDetector` всё ещё readiness gate: не вызывает HTP inference, `YoloDecoder`, NMS или tracker. Detector → decoder/NMS → tracker → overlay не восстановлен.
- Checkpoint не экспортирован; внешние LiteRT tensor names/shapes/dtypes/quantization и точный P3 output contract не установлены.
- Android CI run #1140, ID `51099816573`, для HEAD `d8167bfc60982ae01a0e14f7bdc6a2666b6a994d`: status `pending`, conclusion null на момент сверки. Это не build success.
- PR #15 остаётся open/Draft/unmerged.

### Следующий инженерный шаг

- Подготовить отдельный VisDrone exporter/inspector, принимающий локальный checkpoint по явному пути и не копирующий веса в Git/Actions artifacts. Экспортировать сначала FP32 LiteRT с detector + P3, проверить реальный tensor contract и provenance. Только после этого определить минимальные изменения HTP input profile, P3 channel handling и Rust descriptor contract.
- Сохранить Test Lab YUYV → Vulkan → FastRPC HTP путь; не возвращать NV21/Bitmap. Не включать веса в публичный репозиторий и не менять Production runtime на этом этапе.

### Изменения и проверки этого этапа

- Runtime source, model assets, Gradle и workflows не менялись.
- Выполнен read-only audit Kotlin/C++/Rust interfaces и safe checkpoint metadata. Небезопасный `torch.load(weights_only=False)` не использовался.
- Android CI/device test не запускались в рамках этого read-only этапа; CI #1140 остаётся отдельным pending workflow.


## 2026-12-22 — уточнение механизма экспорта P3 по Ultralytics 8.4.90

- Проверены upstream исходники Ultralytics tag `v8.4.90`: `BaseModel._predict_once(embed=...)` применяет `adaptive_avg_pool2d(..., (1,1))` к выбранным layer outputs и возвращает pooled embeddings. Это не spatial P3 map.
- В том же upstream `Detect.forward()` в export mode возвращает detection tensor; в обычном режиме возвращает пару `(detections, preds)`, где `preds["feats"]` содержит feature maps Detect head. Сам `Exporter` выставляет `Detect.export=True` перед dry run.
- Следовательно, историческая подпись старого DroneGCS script `embed=1 (P3)` не является доказательством spatial P3 output. Нельзя переносить её как рабочую схему экспорта. Нужен явный export wrapper/hook, который возвращает detection tensor и именно stride-8 feature map из входного списка Detect, после чего LiteRT graph нужно независимо проверить.
- Ultralytics 8.4.90 exporter для LiteRT сам отключает end2end branch, если формат не поддерживает его; это надо подтвердить в конкретном export log и выходном graph. Не подменять этим фактическую проверку output.
- Это read-only анализ upstream исходников и текущего экспортного API. Runtime-код, скрипты, weights, Gradle и workflows не менялись. Следующий шаг — подготовить воспроизводимый checkpoint-path exporter с явным P3 output wrapper и metadata-only verification; экспорт пока не выполнялся.


## 2026-12-22 — добавлен безопасный двухвыходный VisDrone YOLO26 LiteRT exporter

### Реализация

- Добавлен `testlab/scripts/export_visdrone_yolo26_litert.py`.
- Checkpoint открывается только через `torch.load(weights_only=True)`, с SHA-256 pin и точным allowlist реально обнаруженных PyTorch/Ultralytics globals. `weights_only=False` не используется.
- Проверяется точный SHA checkpoint `1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679`, класс `DetectionModel`, YOLO26 end2end Detect head и порядок всех 10 исходных VisDrone classes.
- Wrapper получает именно one-to-one branch Detect head и возвращает два выхода:
  1. raw decoded detections `[1,14,N]` через `Detect._inference(one2one)`, без NMS; xyxy pixel coordinates + 10 sigmoid scores;
  2. пространственную P3 feature map `one2one["feats"][0]`, не pooled `embed`.
- Для square input 1024 кандидатное число вычисляется как сумма трёх stride grids, ожидается 21,504. P3 grid ожидается 128×128; channel count считывается из реальной модели, не зашит как 64/128.
- Экспорт начинается с FP32. После экспорта LiteRT Interpreter обязан прочитать фактические input/output names, shapes, dtypes и quantization parameters. Manifest содержит SHA исходного checkpoint и экспортированной модели. Если граф не имеет ровно двух ожидаемых выходов или формы отличаются от PyTorch wrapper, exporter завершается ошибкой.
- Веса и полученный LiteRT файл остаются локально у запускающего пользователя; скрипт не загружает их в GitHub или CI.
- Workflow Android CI добавил exporter в обязательный `py_compile` список.

### Границы проверки

- Текущий Python runtime не содержит Ultralytics, litert-torch и ai-edge-litert; сеть для установки пакетов из него недоступна. Поэтому реальный export и LiteRT Interpreter inspection пока **не запускались**.
- Exporter и его allowlist пока не прошли исполняемый тест в pinned Ultralytics 8.4.90 environment. Android CI может проверить только синтаксис этого скрипта, не ML export semantics.
- Следующий шаг — дождаться CI для commit `b12746d20a8b8d77a71a09dffee9e3fdb033855c`, затем запустить exporter в бесплатной локальной/Colab среде с pinned dependencies и предоставленным checkpoint. До реального manifest не менять HTP P3 channel/shape contract или Rust descriptor length.
- Runtime detector/tracker chain всё ещё не подключена: `VisDroneDetector` остаётся readiness gate. Production не менялся.
- PR #15 остаётся open/Draft/unmerged.


### Дополнение к exporter: shape contract unit tests

- Вычисление числа кандидатов вынесено в чистую функцию: 1024 → 21,504; 1280 → 33,600.
- Добавлен `testlab/scripts/test_export_visdrone_yolo26_litert.py`: проверяет оба числа, ограничение input multiple-of-32, валидный 10-class raw output + spatial P3, отклонение неверного числа attributes/candidates и pooled `1×1` вместо P3.
- Арифметика обоих профилей независимо проверена в текущем Python runtime. Полный unittest из репозитория и py_compile пока ожидают GitHub Actions; exporter dependencies в текущем runtime отсутствуют.
- После добавления тестов реальный export по-прежнему не выполнялся. Никаких изменений HTP/Rust tracker или Production не сделано.


### Проверка согласованности входа с текущим YUYV pipeline

- Проверен актуальный `ai-preprocess/src/main/cpp/shaders/vulkan_yuv.comp`: packed YUYV branch читает YUYV byte order, применяет BT.601 limited-range conversion и записывает три float planes в порядке R, G, B. Это подтверждает exporter input contract RGB/NCHW; NV21 не является источником текущего Test Lab callback.
- Проверен `VulkanYuvPreprocessor.kt`: `runReducedCopyYuyvHtp()` по умолчанию использует pad `114f/255f`; native `letterbox()` делает centered padding, shader использует half-pixel bilinear sampling.
- Manifest exporter дополнен этими деталями; pad указан как runtime default, поскольку вызывающий код может передать другое значение.
- Важное незакрытое ограничение подтверждено повторно: `runVulkanYuyvToTensor()` сейчас разрешает только inputSize 960/1280. Одобренный ROI 1024×1024 пока нельзя подключить к этому native entry point без изменения профиля.
- Эти проверки read-only, кроме manifest metadata. HTP implementation и tracker ABI не менялись.


### CI queue status на момент сверки

- Для текущего HEAD `184126406f6fec876d0759893d3624c0c36bbf18` создан Android CI run #1151, ID `51104549784`, status `pending`.
- Предыдущий run #1144, ID `51101070155`, относится к старому commit `43e417d437dc24d0a2aff9251823d9b031654d95`. Rust tracker tests и AI core/preprocess/YOLO unit tests прошли; Release APK build ещё выполнялся. Этот run не содержит новый exporter и его shape tests.
- Более ранние queued runs отменялись GitHub до создания job. Нельзя считать их результатом проверки текущего HEAD.



## 2026-12-22 — добавлен бесплатный Google Colab workflow для экспорта VisDrone YOLO26s

- Добавлен notebook `testlab/notebooks/export_visdrone_yolo26_litert_colab.ipynb` (commit `9f053fe8e44701a9fceccff49525c1a87390ac1b`).
- Notebook загружает checkpoint непосредственно в Colab через upload widget, сверяет точный SHA-256 `1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679`, затем скачивает exporter из закреплённого commit `49d3160d6358475ed156521b118df09f2f3ebc0e`.
- Зависимости зафиксированы: Ultralytics 8.4.90, LiteRT Torch 0.12.0, ai-edge-litert 2.5.0. Целевой экспорт — FP32 LiteRT, 1024×1024, detections + spatial P3; после экспорта notebook проверяет manifest и ожидаемую форму detections [1,14,21504], а также spatial P3 128×128 без предположения о числе каналов.
- На скачивание предлагаются только `.tflite` и JSON manifest. Checkpoint не коммитится и не передаётся в GitHub Actions.
- Важно: notebook пока **не запускался в Colab**. Установка зависимостей, совместимость pinned LiteRT Torch с этим конкретным exporter и фактический export ещё не подтверждены. Это подготовленный воспроизводимый запуск, а не уже полученная модель.
- CI #1152 (run `51104674673`) был создан для предыдущего HEAD `49d3160...` и оставался pending при последней проверке; этот статус не является проверкой notebook commit. Новый CI после commit `9f053fe...` ещё требуется проверить.
- Runtime detector/tracker chain, Vulkan YUYV 1024 input profile, HTP P3 ABI и Rust descriptor ABI не менялись. PR #15 остаётся open/Draft/unmerged.


## Этап 2026-12-22 — адаптация HTP/P3/tracker под экспорт VisDrone YOLO26s 1024

### Подтверждённый экспортный контракт
- Пользовательский Colab export завершён; переданные в чат артефакты сверены по manifest:
  - checkpoint SHA-256: `1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679`;
  - LiteRT model SHA-256: `9c58174a1abf03d81ad504d7b78163fe96b5289e06793d5402db75b09c19d2b8`;
  - input [1,3,1024,1024] FP32;
  - detections [1,14,21504] FP32;
  - P3 [1,128,128,128] FP32, NCHW, stride 8.
- Manifest contract asserts RGB/NCHW FP32 [0,1], YUYV BT.601 limited-range → RGB, centered half-pixel bilinear letterbox, pad 114/255 by default. Previous read-only source audit found the Test Lab Vulkan shader and current YUYV path consistent with these semantics.
- No model weights or LiteRT artifact were added to the public repository or APK; licensing/provenance gate remains separate.

### Code changes
- `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp`:
  - packed YUYV Vulkan preprocessing now accepts 1024 alongside existing 960/1280 profiles;
  - persistent FastRPC HTP initializer now accepts 1024;
  - strict two-output P3 validation accepts the existing 64-channel and new 128-channel NCHW stride-8 maps, with element/byte counts derived from the declared channel dimension.
- `testlab/tracker-rust/src/lib.rs`:
  - tracker descriptor rows now accept 256 values (4×64 legacy profile) or 512 values (4×128 VisDrone profile);
  - invalid/incomplete descriptor rows remain fail-closed;
  - added tests for accepting 512-value VisDrone descriptors and rejecting 511-value incomplete descriptors;
  - upstream tracker keeps its existing 64-dimensional scene appearance pooling; a 512-value full descriptor is retained for per-candidate appearance matching.
- The C++ P3 sampler already derives channel count from the HTP tensor and samples four points directly from the locked HTP output buffer; only sampled descriptors are copied to Java/Rust. No full 8 MiB FP32 P3 frame copy to CPU was added.

### Commits and validation
- `bb47cde744f6ccaac08dd8e24912341b7bb53541` — HTP input/P3 contract adaptation.
- `b04671ddde4ca4fec82198795fbed6326c164dcf` — Rust tracker accepts 128-channel descriptors and tests.
- `170b47a95f0edbdfb8b6602a958410b799e80860` — corrected the HTP initializer's 1024 profile guard after source reinspection.
- `f58aaf844a2e357bcd65b82f74559ff8507d2b4f` — descriptor constants/documentation.
- `e27b89f940d901bcbca6f37f30818fab3e175535` — clarified invalid descriptor-size handling and added an explicit regression test for the legacy 256-value descriptor, alongside the 512-value VisDrone test.
- Static source re-read confirms the final initializer accepts 960/1024/1280 and P3 validation accepts 64/128 channels. No local Cargo/Android build was run. GitHub Actions run for these commits was not returned by the workflow-run lookup at the time of this log entry; Rust tests and Android Release builds are therefore **not yet verified**.
- Test Lab detector remains a readiness gate; this change does not yet wire model loading → HTP inference → decoder/NMS → P3 sampling → tracker → overlay. No physical Fold 7 HTP execution or performance measurement has occurred.
- PR #15 remains draft/open and unmerged.

## Этап 2026-12-22 — исправление P3 scene-feature pooling для 128 каналов

### Найденная проблема
- При повторном аудите testlab/tracker-rust/src/ultralytics_tracker.rs обнаружено, что старый scene-feature pooling делил полный дескриптор на группы длиной descriptor_len / 64.
- Для VisDrone дескриптора 4×128 это усредняло соседние группы из point-major буфера, смешивая разные каналы и пространственные точки. Полный дескриптор для appearance matching оставался 512-мерным, но вспомогательный scene descriptor формировался некорректно.

### Исправление
- Добавлена функция pool_four_point_descriptor(): усредняет каждый канал отдельно по четырём пространственным точкам.
- Для legacy 4×64 получается 64-мерный scene descriptor; для VisDrone 4×128 — 128-мерный. Полный нормализованный дескриптор не меняется и продолжает участвовать в matching.
- Добавлены Rust unit tests на точное усреднение каналов и сохранение 128-мерной размерности.

### Проверки и статус
- Коммит: ee8003a397d36562105e603a728352bb70bc9f02.
- До этого изменения Android CI run #1160 (51114122409) для HEAD 816b6260539f888c3708de122355be944776f814 был in_progress; на момент записи ожидал шага Python environment setup. Этот run не покрывает новый commit.
- Новый CI для ee8003a ещё не подтверждён. Rust tests, Android Release APKs и runtime/device HTP execution остаются непроверенными.
- Полная цепочка VisDrone inference → decoder/NMS → P3 sampler → tracker → overlay всё ещё не подключена: VisDroneDetector остаётся readiness gate.
- Следующий шаг: получить зелёный CI для pooling fix, затем реализовать отдельный Test Lab runtime adapter с явным staging пути к локально импортированной модели; подключить raw YUYV → HTP detections/P3 → decoder/NMS → sampled P3 → common tracker → overlay, без NV21/Bitmap/COCO fallback. Не включать веса в Git/CI/APK по умолчанию.
- PR #15 остаётся draft/open; не сливать без команды пользователя «сливаем».


## 2026-12-22 — восстановлена рабочая цепочка VisDrone HTP → decoder/NMS → P3 → tracker

> Этот раздел актуализирует более ранние записи выше, где VisDroneDetector ещё назывался readiness gate. Текущее состояние кода описано ниже.

### Реализация
- Кодовый HEAD до этой записи: `66a99422fed9d0c51bed9677996cbb127a86d7fc`; PR #15 остаётся Draft/open/unmerged.
- `VisDroneDetector` теперь реализует общий backend:
  - вход packed YUYV UVC или CameraX YUV420_888;
  - GPU GMC по полному исходному кадру;
  - bottom-centred crop 1024×1024, без Bitmap/NV21;
  - Vulkan YUV → CHW FP32 и persistent FastRPC HTP inference;
  - строгая проверка detection output [1,14,21504] и P3 [1,128,128,128];
  - YOLO decoder с десятью VisDrone source classes, class-group NMS и отдельным recovery candidate set;
  - выборка четырёх P3 точек на detection, 512 float values на detection;
  - общий Rust tracker получает crop-mapped full-source boxes, P3 descriptors, GMC flow и canonical class groups;
  - track outputs возвращаются в общий Detection contract для существующего Test Lab overlay.
- Для input 1024 добавлена поддержка YUV420 в Vulkan native path. YUYV path 1024 уже поддерживал; HTP initializer также поддерживает 1024.
- ROI соответствует принятой геометрии для 1920×1080: x=448..1472, y=56..1080. Добавлены plane byte offsets и inverse box mapping для 0/90/180/270 градусов.
- Большие detection/GMC buffers переиспользуются между кадрами; GMC flow очищается перед каждым кадром.
- HTP session replacement в UVC Test Lab сериализован: новый backend запускается только после завершения закрытия предыдущего. В LatestFrameProcessor close callbacks теперь ожидают фактического закрытия detector resources; добавлен regression test для повторного close callback.

### Модель и поставка
- Добавлен Test Lab SAF import для `yolo26s_visdrone_1024.tflite` в private app storage:
  `files/models/visdrone/yolo26s_visdrone_1024.tflite`.
- Import принимает только точный SHA-256 `9c58174a1abf03d81ad504d7b78163fe96b5289e06793d5402db75b09c19d2b8`; временный файл проверяется до активации. Модель не добавлена в Git, CI artifacts или APK.
- UVC diagnostics получил кнопку «Модель»; CameraX Test Lab использует тот же private model path.
- Production UI остаётся минимальным; общий backend доступен обоим variants, а Test Lab import/UI остаются в Test Lab source set.

### Добавленные тесты и CI
- `SourcePixelCropTest`: ROI geometry, YUYV/YUV420 byte offsets, inverse 90-degree mapping, invalid crop/rotation.
- `VisDroneYolo26ProfileTest`: точный output shape/length, 10-class decoder contract, P3 quarter-box sample points и identity crop transform.
- `LatestFrameProcessorTest`: close callback вызывается после фактического закрытия ресурсов, включая повторный вызов после завершения.
- Android CI run #1178 (`51119719882`) для code HEAD `66a99422...` на момент этой записи находится в progress на Python/QAIRT setup; unit tests и Release APK build для этого HEAD ещё не подтверждены.
- Run #1172 для предыдущего code HEAD выполнил AI core/preprocess/YOLO unit tests успешно, но был отменён во время Release APK build после нового push. Run #1163 ранее прошёл unit tests, но Release build упал из-за Maven Central HTTP 429 при скачивании зависимостей; это внешняя rate-limit ошибка, не compile diagnostic.
- Не запускались локальные Cargo/Android builds в этой сессии. Нет физической проверки HTP, P3 output order, модели, overlay, FPS/latency или качества на Galaxy Z Fold 7.

### Следующий шаг
- Дождаться CI на актуальном HEAD, исправить compile/test failures, если появятся.
- После зелёной сборки импортировать зафиксированный TFLite в Test Lab и проверить на Fold 7: HTP full non-CPU delegation, фактические output shapes/order, P3 sampler, tracker association, overlay coordinates, FPS/latency и стабильность с UVC YUYV.
- Не включать веса в Git/CI/APK и не подключать Test Lab UI к Production. Не сливать PR без команды «сливаем».


### Follow-up after runtime integration log
- Последний code commit: `d026918c739b9562309d225c81ff5a04854f7ff1` — `VisDroneDetector` теперь создаёт один `YoloOutputTensor`, валидирует его и передаёт тот же объект decoder; это убирает повторное создание wrapper на каждом кадре без изменения tensor contract.
- CI run #1178 для предыдущего code HEAD был отменён после следующего push. Run #1179 для commit `7a441b0...` находился в Python/QAIRT setup; run #1180 для code HEAD `d026918...` был pending. Ни один из них на момент записи не подтвердил unit tests или Release APK build для последнего code HEAD.
- Run #1172 подтвердил AI core/preprocess/YOLO unit tests, но Release APK build был отменён до завершения.
- Это follow-up не меняет модель, ROI, decoder, P3 или tracker semantics. Физический HTP runtime на Fold 7 по-прежнему не проверен.

## 2026-12-22 — CI #1181: успешная сборка VisDrone Test Lab

### Подтверждено GitHub Actions
- PR #15, ветка `feature/testlab-production-parity`, HEAD на момент проверки: `c45d4bfa647c052afff01d8b3e676ba9999b1179`; последний code commit: `d026918c739b9562309d225c81ff5a04854f7ff1`.
- Android CI run #1181, ID `51120725528`: completed / success.
- Единственная job `Build Production and Test Lab release APKs` завершилась успешно; все steps success.
- Успешно выполнены AI core/preprocessing/YOLO unit tests, Production и Test Lab Release APK builds, native compiler flags inspection, публикация native compile commands, проверка количества HTP libraries, проверка идентичности tracker binary в двух APK.
- Опубликованы artifacts: `DroneGCS-Test-Lab-release` (ID `17574982045`), `DroneGCS-LiteRT-QNN-release` (ID `17573818579`), `DroneGCS-native-compile-commands` (ID `17575975675`). Артефакты на момент проверки не expired.

### Что это подтверждает и чего не подтверждает
- Подтверждены компиляция и упаковка обоих Release APK, автоматические unit tests и CI-проверки упаковки.
- Это **не** instrumented/device test: HTP delegate initialization, фактический порядок detection/P3 outputs, инференс модели на Snapdragon 8 Elite, P3 sampling, tracker association, overlay, FPS/latency и thermal stability на Z Fold 7 ещё не подтверждены на устройстве.
- Проверенная модель остаётся внешним пользовательским файлом с SHA-256 `9c58174a1abf03d81ad504d7b78163fe96b5289e06793d5402db75b09c19d2b8`; она не включена в APK/CI artifacts.

### Следующий шаг
- Скачать artifact `DroneGCS-Test-Lab-release` из run #1181, установить Test Lab Release APK на Galaxy Z Fold 7 и импортировать `yolo26s_visdrone_1024.tflite` через кнопку «Модель». Import должен принять только ожидаемый SHA-256.
- После импорта запустить Test Lab на USB YUYV источнике и проверить HTP initialization/inference, обе выходные тензорные формы и фактический порядок detection/P3, ненулевые P3 descriptors, detections/tracks/overlay и диагностику задержек/дропов.
- Отдельно проверить CameraX YUV420 input path; не смешивать его результаты с UVC YUYV.
- Зафиксировать точные результаты и логи в этом журнале после пользовательской проверки. Не считать CI результатом runtime-теста.
- PR #15 остаётся open/Draft/unmerged. Не сливать без явной команды пользователя «сливаем».

## 2026-12-22 — импорт VisDrone-модели перенесён на главный экран Test Lab

### Изменения
- В `testlab/src/main/java/ru/dronegcs/MainActivity.kt` добавлен главный экранный пункт импорта VisDrone-модели через Android document picker.
- Импорт использует существующий `VisDroneModelStore.importModel()`: модель копируется в private storage Test Lab и принимается только при точном ожидаемом SHA-256. В UI показывается состояние «импортирована»; повторный импорт позволяет заменить модель после успешной проверки.
- После выбора файла показывается Toast с результатом; событие и ошибка записываются в app log.
- Путь phone-camera больше не ссылается на UVC-панель: `CameraAiTestActivity` теперь объясняет, что модель нужно импортировать с главного экрана.
- USB/UVC импорт в диагностической панели пока оставлен как альтернативный способ; Production source set не менялся.

### Проверки и ограничения
- Проверены актуальные исходники главного экрана, CameraX activity и `VisDroneModelStore` на ветке `feature/testlab-production-parity`; callback импортера использует существующую проверку SHA-256.
- Коммиты: `1709f1495d486c11c8b76d538515fea56b632f82` (home screen import), `e8d7c3d2d4e5f0caea377b23b358e4d90f8e2ff6` (phone-camera guidance).
- Локальная Android-сборка и device test в этой сессии не запускались. CI для новых коммитов ожидает проверки; нельзя считать предыдущий зелёный CI #1181 проверкой этих изменений.
- Следующий шаг: дождаться CI для текущего HEAD, скачать свежий Test Lab APK, открыть главный экран → Import VisDrone model → выбрать `yolo26s_visdrone_1024.tflite`; затем открыть phone camera AI test. На устройстве отдельно подтвердить успешный импорт и HTP initialization/inference.
- PR #15 остаётся open/Draft/unmerged. Не сливать без явной команды пользователя «сливаем».


## 2026-12-22 — упрощена запись файловых логов Test Lab

### Изменения
- `testlab/src/main/java/ru/dronegcs/AppFileLogger.kt` переведён с ручной записи через MediaStore на стандартный `java.util.logging.Logger` + `FileHandler`.
- Логи пишутся в отдельные файлы `dronegcs-%g.log` в app-specific Documents/DroneGCS/logs; включены стандартное дописывание и ротация: 4 MiB × 3 файла.
- Сохранены существующий API `AppFileLogger.log/isEnabled/setEnabled` и фоновая очередь, чтобы вызовы из camera/UI потоков не ждали диск. Удалены самодельные MediaStore/IS_PENDING/recovery/retention/file-writer механизмы.
- Старые `.pending-*` файлы в Downloads не мигрируются и не удаляются; изменение влияет на новые записи.

### Проверки и ограничения
- Проверены актуальные branch и исходник до изменения: `feature/testlab-production-parity`, HEAD `195091172977118ceb5cdc2105c724ef6e4d8054`.
- Коммиты реализации: `b6e34e32bb906c66f1227877901300797796816e` (переход на FileHandler), `1def7edc8801fc32c203556ea9770379633e805f` (соответствие INFO/WARN/ERROR/DEBUG уровням java.util.logging).
- Android build, unit tests и запуск на Z Fold 7 ещё не выполнялись; совместимость FileHandler и фактическое расположение файла должны быть подтверждены CI и устройством.
- PR #15 остаётся open/Draft/unmerged. Не сливать без явной команды пользователя «сливаем».


## 2026-12-22 — полноценный VisDrone benchmark на перекрёстке с виртуальным движением камеры

### Исправлено состояние старого теста
- UltralyticsTrackerVideoBenchmark больше не является заглушкой со статусом SKIP и больше не описывает удалённый COCO/YOLO26n benchmark.
- Старый GmcCameraMotionBenchmark оставлен как отдельный GMC qualification: он измеряет GPU LK/Rust RANSAC по точной геометрии, но его синтетическая одиночная детекция не считается проверкой качества VisDrone tracker.
- В Test Catalog теперь указан новый end-to-end VisDrone test.

### Источник видео
- Проверено, что в дереве текущей ветки не было testlab/src/main/assets/virtual-video/testvideo-v1.mp4, хотя VirtualVideoSource ожидал этот asset.
- Видео берётся из опубликованного GitHub Release Testvideo: Screen_Recording_20261217_111637_YouTube.mp4.
- Размер закреплён: 20,549,518 bytes; SHA-256 закреплён: 5fde84dc63832eb28099b0ed3b690896479feca7ce43d69e339b5fe7c1ea3f42.
- VirtualVideoSource скачивает видео в app cache только при отсутствии корректной копии и проверяет точный размер и SHA-256 до передачи MediaExtractor. Повреждённая/неполная копия не используется.

### Новый end-to-end прогон
- Настоящая imported VisDrone YOLO26s 1024 FP32 LiteRT model; inference через существующий persistent FastRPC HTP session.
- Используется реальный VisDroneDetector: HTP inference → VisDrone decoder/NMS → P3 sampling → общий Production Rust tracker. В тест не внедряются синтетические detection boxes.
- Видеокадры получают известное виртуальное движение камеры: static baseline, pan sweep, yaw/roll, zoom-in, combined maneuver и jitter/reversal.
- На каждый сценарий: 8 warm-up + 80 измеряемых кадров. Между сценариями сбрасываются только GMC/tracker temporal state; дорогая HTP session остаётся открытой.
- VisDroneDetector.resetTrackingState() добавлен для такого безопасного reset без повторной инициализации HTP.
- CSV ultralytics-tracker-video.csv содержит per-frame/per-track строки: source class, canonical class, source-class history, confidence, normalized box, track ID, NEW/CONTINUED/REAPPEARED/NO_TRACK, наблюдаемую длительность track ID и gap между наблюдениями; также decoder candidate counters, P3 descriptor count, GMC valid pairs, HTP stage timings, video decode/warp/detector latency, frame age и thermal state.
- CSV уже входит в существующий Test Lab ZIP archive exporter.

### Честные ограничения метрик
- Видео не содержит object-ID annotations/ground truth. Поэтому benchmark не объявляет ID switches, MOTA или IDF1 и не выдаёт наблюдаемую непрерывность track ID за истинную object identity.
- Внутренние tracker hits/misses и detection-to-track IoU/association score пока не экспортируются Production tracker API; CSV фиксирует доступные внешние наблюдения и candidate counters, а не выдумывает недоступные значения.
- Существующий offline VirtualVideoSource декодирует YUV и выдаёт NV21; benchmark применяет виртуальный warp, формирует direct Y/U/V buffers и передаёт detector кадр как YUV_420_888. Это отдельный offline test adapter, не замена и не fallback для live UVC YUYV path. Decode/conversion и warp timings записываются отдельно от detector latency.

### Коммиты
- be8bd77a181c0f72a83688a5a71089892e08bcda — реальный VisDrone virtual-camera benchmark вместо заглушки.
- 6209d4a2ccceeac388f5d79b117d7957df1bfac7 — загрузка pinned intersection video release.
- 153954fd8e54e63847be01447faaeb4297abcf75 — безопасный tracker/GMC reset между сценариями.
- 51da13b73bc0e1cd9f7e11dc2b4d2002ead0fc60 — обновлено описание Test Catalog.
- 891013f4a6a16ea493201b7ae034d0c22f5078e6 — безопасная замена повреждённого cache-файла после checksum verification.
- 4fb6e1cc06eb141a0bdf751205e6fafccb31a7c3 — добавлены video decode/frame-age метрики.
- 69ca024f788735cf414a909d94243a85738d461a — добавлены observed track age/gap и явная фиксация отсутствия object ground truth.
- Кодовый HEAD перед этой записью: 69ca024f788735cf414a909d94243a85738d461a; PR #15 остаётся Draft/open/unmerged.

### Проверки и следующий шаг
- Проверены актуальные исходники Test Catalog, VirtualVideoSource, VisDroneDetector, UltralyticsTrackerSession и новый benchmark на текущей ветке.
- На момент записи не запускались локальная Android-сборка, unit tests, GitHub Actions для нового HEAD или прогон на Galaxy Z Fold 7. Нельзя считать реализацию скомпилированной или runtime-проверенной.
- Следующий шаг: получить полный зелёный Android CI; если Kotlin/Gradle compile обнаружит ошибки — исправить их и повторить CI. Затем на Fold 7 импортировать проверенную VisDrone модель, запустить benchmark, дождаться всех шести сценариев и проверить CSV/ZIP.
- Отдельно проверить реальную длительность/размер release video и thermal guard на устройстве. Не считать CPU warp временем production pipeline; live UVC latency оценивается отдельно.
- PR #15 не сливать без явной команды пользователя «сливаем».


### Follow-up: validation semantics and final source geometry
- d28faa2443bd79de135edfbfd11fcb494cb030d3 — severe thermal state and unavailable video download are reported as SKIP, not algorithm FAIL.
- 957812368875ca805b5fb96945cf8207d819486c — virtual camera pose now uses decoded frame dimensions and fails closed if MediaFormat metadata differs from actual decoded dimensions.
- Latest code HEAD before this log update: 957812368875ca805b5fb96945cf8207d819486c.
- Android CI run #1195 (51145723210) was created for PR #15 but was still pending at the last status check; its workflow head SHA is the PR merge commit, while the PR head contains the benchmark commits. Runs #1191–#1194 were cancelled by newer pushes and do not verify the final code.
- No local Android/Gradle build, device execution, model inference, or video download on a physical Fold 7 has been performed in this stage.


## 2026-12-22 — убран лишний NV21 из виртуального VisDrone benchmark

### Исправление после замечания
- Предыдущая реализация действительно делала лишний круг: MediaCodec YUV_420_888 → NV21 → повторное разложение на Y/U/V. Для VisDrone он не нужен и противоречил активному формату backend.
- VirtualVideoSource теперь копирует три плоскости MediaCodec Image непосредственно в три независимых direct ByteBuffer и отдаёт PixelFormat.YUV_420_888. NV21 packing, Vulkan YUV→NV21 conversion и CPU parity-конвертер из этого тестового источника удалены.
- UltralyticsTrackerVideoBenchmark теперь применяет виртуальный transform независимо к Y/U/V плоскостям и передаёт полученный YUV_420_888 прямо в VisDroneDetector. Дополнительного NV21 формата и повторного разложения больше нет.
- Плоскости копируются в независимую память до release MediaCodec Image; это необходимо, чтобы декодер мог повторно использовать свой буфер. После копирования каждая плоскость имеет pixelStride=1 и плотный rowStride.
- Время копирования плоскостей измеряется отдельно; виртуальный warp также измеряется отдельно. Это offline benchmark, не live UVC pipeline.
- Проверка размера выполняется по фактическому crop кадра от MediaCodec, а не требует совпадения crop-размера с MediaFormat coded dimensions.

### Коммиты
- 4575b1d9ef8c3e2f250953615511ef261d8209c6 — VirtualVideoSource: выдавать native planar YUV420.
- 3d2c87da3673c09837f950f7bb544dfb2297e0b1 — виртуальный warp напрямую по Y/U/V плоскостям.
- ed592091c080c55e334ac336fad6ff7043e998bf — проверять фактический размер декодированного crop.
- 6f0b9a0fea00c4ab9965fd143e21adcb5d45cd00 — корректно измерять время копирования YUV-плоскостей.
- Последний code HEAD: 6f0b9a0fea00c4ab9965fd143e21adcb5d45cd00.

### Проверки
- Повторно прочитаны актуальные VirtualVideoSource.kt, UltralyticsTrackerVideoBenchmark.kt, VisDroneDetector.kt и VideoFrame.kt; подтверждён контракт трёх direct YUV_420_888 плоскостей и поддержка этого формата в detector.
- Поиск по двум изменённым файлам не обнаруживает NV21-конвертеров или warpNv21; единственное упоминание NV21 в benchmark — поясняющий комментарий, что упаковка не выполняется.
- Android CI #1201 (51147837640) для обновлённого PR #15 на момент записи pending. Более ранние #1199/#1200 отменены последующими pushes; они не являются проверкой итогового HEAD.
- Локальная Gradle-сборка и запуск на Galaxy Z Fold 7 не выполнялись. Поэтому компиляция и runtime остаются неподтверждёнными.
- PR #15 остаётся open/Draft/unmerged; не сливать без явной команды пользователя «сливаем».


## 2026-12-22 — исправлена Kotlin-компиляция CSV VisDrone benchmark

- Android CI run #1203 (51147956889) для PR #15 завершился failure на задаче `Build Production and Test Lab release APKs`, шаг `Build DroneGCS and Test Lab Release APKs`, Gradle task `:testlab:compileReleaseKotlin`.
- Причина: CSV сериализация использовала `?.let(::fmt)` для nullable Float-полей confidence/box, тогда как helper `fmt` принимал только Double. Kotlin не мог вывести тип результата и сообщал `Cannot infer type for type parameter 'R'` / `Inapplicable candidate: fun fmt(value: Double)` на строках 228–229.
- Исправление: добавлена перегрузка `fmt(Float)`, которая приводит значение к Double и использует единое форматирование. Сами значения и формат CSV не меняются.
- Предшествующие шаги CI прошли: подготовка SDK/QAIRT/LiteRT, Rust tracker extraction/tests (26 passed, 5 ignored), AI core/preprocess/YOLO unit tests. Сборка упала именно на Kotlin compile Test Lab; APK upload и последующие проверки были пропущены.
- Исправление отправлено отдельным коммитом `6aa227f20c6fe4364c9c9f2287761ddbbdbac41f`. Новый CI для этого HEAD ещё не подтверждён.
- Кодовый HEAD после исправления: `6aa227f20c6fe4364c9c9f2287761ddbbdbac41f`. PR #15 остаётся Draft/open/unmerged. Локальная Gradle-сборка и запуск на Galaxy Z Fold 7 не выполнялись.


## 2026-12-22 — строгая диагностика Vulkan GMC compute stages и сокращение тестов

### Изменения
- В ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp расширен timestamp query pool с 8 до 9 точек. GPU timestamps теперь отдельно измеряют sorting, select, pyramid, Scharr и LK; corner response остаётся отдельным интервалом. Ранее sorting и select были объединены в один интервал, а LK мог выглядеть как интервал без фактического dispatch.
- Добавлены фактические счётчики вызовов vkCmdDispatch для sort, pyramid, Scharr и LK, а также число LK points. Нулевой LK dispatch больше не отправляется; лог явно сообщает lkDispatchCount=0 и lkExecuted=no, если для предыдущего кадра нет точек.
- GMC camera-motion benchmark теперь требует доступных GPU timestamps и ненулевых dispatch counts для corner response, sorting, pyramid, Scharr и LK на каждом измеряемом кадре. Отсутствие доказательства исполнения переводит тест в FAIL; CPU fallback не добавлялся.
- CSV GMC benchmark сохраняет полный gpuTimestampMs и dispatches диагностический payload для каждого кадра.
- VisDroneDetector добавляет gmcGpuStages в diagnostics, а UltralyticsTrackerVideoBenchmark сохраняет полный diagnostics string в отдельной CSV колонке diagnostics_raw.
- Удалён из Test Catalog и репозитория дублирующий GmcLkMicrobenchmark, который повторял конфигурационные прогоны workgroup/early-exit. Оставлены отдельная GMC camera-motion qualification и полноценный VisDrone HTP + shared Rust tracker benchmark.

### Проверки и ограничения
- Проверены актуальные исходники после изменений: native Vulkan GMC, GMC camera-motion benchmark, VisDroneDetector, UltralyticsTrackerVideoBenchmark и TestCatalog. Статически подтверждены 9 timestamp queries, отдельные метки пяти обязательных GPU stages, dispatch counters, fail-closed проверки в GMC benchmark, CSV logging и отсутствие удалённого microbenchmark в каталоге.
- Коммиты: native stage instrumentation b111f48dac080906fcd030257b75cd31049db59e; GMC test logging/validation 255a59f00ba368dc7b577f60b4b1f4bbc5077194; detector diagnostics cb211b7daf2a0651485e0b9788fe398b3276fcbb; VisDrone benchmark CSV ba1a21f3def03be982238202f96d1f5a50a17de5; catalog cleanup 293a261e5976457276b0f7d0f1468b9c88d43441; redundant test deletion f470b9097fc517b832e74811bfaa54fc6df0269c.
- Локальная C++/Kotlin/Gradle сборка, unit tests и запуск на Galaxy Z Fold 7 в этой сессии не выполнялись. Это пока статически проверенные изменения, а не доказательство корректной работы на GPU.
- Следующий шаг: дождаться Android CI на новом HEAD, затем запустить GMC camera-motion qualification и VisDrone video benchmark на Fold 7. Проверить CSV: gpuTimestampMs должен содержать отдельные corner, sorting, pyramid, scharr, lk; dispatches должен содержать положительные counts для всех пяти stages на измеряемых кадрах. Сверить GPU timing с реальными runtime логами.
- PR #15 остаётся open/Draft/unmerged. Не сливать без явной команды пользователя «сливаем».


### Follow-up: explicit queue completion and timestamp validation
- Native GMC timing payload now starts with gpuSubmit=ok and gpuFence=signaled; these markers are emitted only after vkQueueSubmit and vkWaitForFences both succeed and timestamp query results are read successfully.
- The corner stage is named cornerResponse in the payload. The GMC qualification validates all five stage timestamps (cornerResponse, sorting, pyramid, Scharr, LK) and requires positive dispatch counts for cornerResponse, sort, pyramid, Scharr and LK on measured frames.
- Follow-up commits: a72dac233e2c5ead7cedfedac5782965ba216568 (explicit GPU submit/fence markers and stage label); 79f30e385141f888ce398d3587a568a65a63e181 (test requires submit/fence proof and all five stage timestamps).
- Android CI run #1209 (51163869994) for the latest branch HEAD is pending. No compile or device pass is claimed until it completes.

- Follow-up correctness fix: the first GMC frame intentionally seeds temporal history and cannot execute LK. The qualification therefore requires LK dispatch from frame 1 onward, while still requiring timestamp slots to be present on the seed frame. Commit: 66bd19e484f3862d10cf9132d020f15facac7ff3.

- CI status refresh: runs #1209–#1211 were cancelled by subsequent pushes. Android CI #1212 (run ID 51163989670) targets the latest journal HEAD 84138c9c0529ad79be52673ec9b833e8f8e8c621 and is pending; this is the run to use for compile validation.

## Этап 2026-12-23 — сквозные тайминги, thermal и публикация логов

### Изменения в коде
- `VisDroneDetector` измеряет monotonic wall time по этапам: ожидание от callback arrival до начала обработки (`queueWaitMs`), полный detector processing (`pipelineMs`), GMC wall time, HTP/preprocess+write+run+read wall time, decode/NMS, P3 sampling, Rust tracker update и mapping результата. Также записывается `captureToResultMs`; это callback-arrival → detector result, а не UVC sensor latency.
- В AI diagnostics сохранены исходные HTP stage metrics и GPU GMC timestamps/dispatch counters. `trackerWallMs` — общий wall time Rust tracker update; внутренние RANSAC и association пока не разделены, поскольку текущий JNI API не отдаёт отдельные тайминги.
- UVC UI теперь считает возраст от `VideoFrame.receivedAtNs` (время callback arrival), а не полагается на source timestamp; дополнительно пишет `overlay_delivery_ms` и `capture_to_overlay_ms` раз в секунду.
- Добавлена запись Android thermal status и battery temperature каждые 5 секунд, пока открыт UVC экран и включено файловое логирование. Battery temperature обозначается отдельно и не выдаётся за температуру SoC.
- Формат файла изменён на одну компактную строку на событие: timestamp, severity, event/details. Лишнее многострочное оформление JDK SimpleFormatter убрано; строки с пользовательскими переводами строк нормализуются.
- Ротация исходных файлов остаётся ограниченной: 4 MiB × 3 файла. Текущий `dronegcs-0.log` публикуется через MediaStore в `Download/DroneGCS/dronegcs-live.log` сразу при включении, затем каждые 15 секунд и при выключении логирования. Для старых Android ниже API 29 публичная публикация этим механизмом не выполняется; app-private log остаётся.
- Логгер не пишет per-frame события: AI и overlay summary ограничены одним событием в секунду, thermal — одним событием в 5 секунд; ошибки/события жизненного цикла остаются событийными.

### Проверки и ограничения
- Изменения внесены напрямую в `feature/testlab-production-parity`; PR #15 остаётся открытым и не слитым.
- На момент записи локальная Android/NDK-сборка и физическая проверка Fold 7 не выполнялись. CI для самого последнего HEAD ещё требуется дождаться; отдельные промежуточные workflow отменялись новыми push.
- Сквозные значения фиксируются как wall-clock elapsed; они не суммируются с вложенными GPU timestamp интервалами. GPU-подтверждение остаётся в `gmcGpuStages`.
- Все три ротационных сегмента публикуются через MediaStore в `Download/DroneGCS`: активный `dronegcs-live.log` и два предыдущих `dronegcs-1.log` / `dronegcs-2.log`; устаревшие публичные записи удаляются, если соответствующий сегмент больше не существует. Публикация/доступ к Downloads и сохранение URI требуют runtime-проверки на Fold 7.
- Внутренние RANSAC и Rust association timing пока объединены в `trackerWallMs`; отдельные тайминги потребуют расширить Rust/JNI API.
- Не проверено, что фактический runtime APK на Fold 7 обновлён до этих коммитов; старые установленные APK не содержат новые поля.

### Уточнение после финального source commit
- Финальный commit исходников этого этапа: `5c78c8a29e2a9752be01205d8e16f9a0788dd3bf` (проверка доступности сохранённого MediaStore URI перед повторным использованием).
- Android CI #1222 для source HEAD `5c78c8a` был отменён после следующего PR update. Android CI #1223 (`51171421152`) запущен на documentation HEAD `372f77b` (кодовая часть совпадает с source HEAD `5c78c8a`); на момент последней проверки job `Build Production and Test Lab release APKs` был `in_progress`. Предыдущие промежуточные workflow отменены superseding PR updates.
- Журнал обновлён отдельным documentation commit; поскольку workflow настроен с `paths-ignore: **/*.md`, обновление только WORK_LOG не должно запускать повторную Android-сборку.
- Никаких утверждений о runtime-проверке Downloads/MediaStore, thermal API, Vulkan timestamps или FPS на Fold 7 не делается до установки свежего APK и сбора нового лога.


### Дополнение: ротационные сегменты в Downloads
- Публикация в `Download/DroneGCS` расширена на все три сегмента ротации (4 MiB каждый), а не только на активный. URI сохраняются отдельно для каждого сегмента; существующий URI прежнего `dronegcs-live.log` мигрируется при первом обновлении. Исходная ротация app-private остаётся источником данных.
- Последний source commit: `4363b392bb4b15554191e46c95a9e9ecc6bab1a7`. CI для этого последнего изменения ещё ожидает запуска/завершения; не считать сборку подтверждённой до результата.


## Этап 2026-12-23 — периодическая телеметрия устройства через RootCore

### Сделано в коде (CI и устройство ещё не подтверждены)
- Добавлен `DeviceTelemetryManager` в Test Lab. Сэмплирование каждые 5 секунд на протяжении активности UVC экрана; при выключенном file logging сбор/запись пропускается.
- Подключён уже имеющийся submodule `external/Android-RootCore`, закреплённый на commit `5124a3c6659a0a686761a977a59c99fb3b2215cc` (RootCore 0.13.0). Новая копия или повторная зависимость не добавлялись.
- Добавлен root-side `RootTelemetryReader`: только чтение заранее заданных `/proc` и sysfs интерфейсов; нет параметра произвольного пути и нет запуска shell-команд.
- RootCore policy выдаёт только `CREATE` и `INVOKE`, без `READ` и `WRITE`. RootCore сам по себе не является sandbox для вызовов: вызываемый код приложения доверенный, поэтому root helper должен оставаться фиксированным и read-only.
- Логируются:
  - CPU total/per-core utilization по разнице счётчиков `/proc/stat`;
  - CPU cpufreq текущие значения по CPU/policy (sysfs raw kHz);
  - app CPU time, нормализованный на число ядер;
  - app PSS и system total/available RAM;
  - Adreno/KGSL utilization: прямой `gpu_busy_percentage`, иначе delta `gpubusy`, если интерфейс доступен;
  - GPU current frequency как raw значение с источником;
  - GPU/HTP/NPU devfreq counters/frequency/governor/load там, где драйвер их публикует; busy/total delta используется для utilization, если оба счётчика есть;
  - thermal zone type/temp (raw значения и имена зон), Android thermal status и battery temperature.
- При недоступности root-прав или конкретного sysfs интерфейса записывается `unavailable`; RootCore повторно запрашивается не чаще одного раза за 30 секунд. Первое root-разрешение может показать запрос менеджера root.
- Для Android thermal status добавлен отдельный callback: изменение логируется сразу, не ожидая очередного 5-секундного snapshot.
- Телеметрия подключена к lifecycle `UvcCaptureActivity`; Test Lab only. Production APK/Activity не изменялись.

### Ограничения до проверки на устройстве
- Наличие конкретных KGSL/devfreq/HTP sysfs nodes на SM8750 не подтверждено этим изменением. Если драйвер не экспортирует счётчик, лог честно покажет `unavailable`; GPU/HTP цифры не синтезируются.
- `gpu_freq_raw` и thermal zone temperatures сохраняются как raw sysfs значения вместе с источником/именем зоны; единицы/семантику конкретного драйвера нужно подтвердить на Fold 7.
- RootCore root grant, загрузка класса из app ClassLoader, чтение реальных KGSL/HTP nodes, стабильность Binder сэмплирования и накладные расходы ещё не проверены на физическом Z Fold 7.
- На момент записи Android CI run #1231 (`51176104533`) был pending. Успешная компиляция/сборка для этого кода пока не заявляется.

### Следующий шаг
- Дождаться CI #1231; исправить compile/test failures, если появятся.
- Установить Test Lab APK на SM-F966B, выдать RootCore разрешение и проверить лог: root uid, cpu/per-core, KGSL utilization/frequency, devfreq HTP, thermal zones, RAM.
- По фактическому выводу sysfs уточнить whitelist и подписи/единицы счётчиков. Не объявлять GPU/HTP telemetry complete, пока конкретные метрики не подтверждены на устройстве.


### Уточнение после первичного review
- CPU total/per-core delta считает только первые восемь полей `/proc/stat`, не включает guest/guest_nice повторно.
- Добавлен вывод строки модели KGSL GPU, если драйвер её предоставляет.
- Последний CI для актуального кода ожидает запуска/завершения; предыдущие runs отменялись новыми push и не являются подтверждением сборки.


### Lifecycle refinement
- Sampler теперь переиспользуется между пересозданиями UVC Activity: `onStop` переводит его в idle, не создавая гонку закрытия RootCore-сессии с повторным `onStart`.
- Если Activity остаётся неактивной 30 секунд, RootCore Binder session закрывается; при повторном `onStart` отложенное закрытие отменяется логически через active-state check.
- Сэмплы выполняются только пока UVC Activity активна и file logging включён.


## Этап 2026-12-23 — спецификация VisDrone W8A8 / Qualcomm HTP

### Проверенное исходное состояние
- Перед документационным commit кодовый HEAD ветки был `0c8d44af97bb14483e0d108e48cfcb37dd4f91e8`; актуальный HEAD после добавления спецификации — `70f559a395f069d72eab984c7c778b7532eb1046`.
- `testlab/scripts/export_visdrone_yolo26_litert.py` реализует FP32 экспорт двух выходов YOLO26 (raw detections и spatial P3) и записывает фактические tensor dtype/shape/quantization metadata. W8A8 calibration/export flow в проверенных файлах отсутствует.
- Colab notebook описывает только 1024 FP32 экспорт.
- `VisDroneDetector` явно сообщает об инициализации 1024 FP32 двухвыходной FastRPC HTP session; native preprocessing подаёт FP32 input. QAIRT 2.52.0 и LiteRT Qualcomm plugin уже подготавливаются в CI.
- Для 1024 текущий detection contract — `[1,14,21504]`; P3 — spatial NCHW stride-8, число каналов берётся из фактической модели, а не должно быть захардкожено в новом exporter.
- Android CI #1238 (run ID `51176573649`) на кодовом HEAD `0c8d44a` был pending при проверке. Documentation commit `70f559a` не меняет Android source; workflow имеет `paths-ignore: **/*.md`, поэтому отдельная сборка от документационного commit не ожидается.

### Зафиксированное решение
- Добавлен `docs/visdrone-w8a8-validation-plan.md` с модельным профилем, требованиями к calibration data, reproducible export/manifest, HTP partition proof, paired quality evaluation, P3/tracker validation, latency/thermal gates и порядком внедрения.
- Первый кандидат — 1024 W8A8. FP32 остаётся только Test Lab reference.
- 960 W8A8 допускается только как отдельный калиброванный и полностью проверенный профиль; автоматического fallback нет.
- W8A16/W16A32 исследуются только при доказанном регрессе от W8A8 quantization.
- Никаких Production runtime switches, CPU inference fallback, FP32 Production fallback или COCO assets не добавлялось.
- Promotion в Production возможен только после заранее установленных порогов качества, P3/tracker, доказательства HTP execution, Fold 7 latency/thermal qualification и отдельного одобрения пользователя.

### Проверки и ограничения
- Проверены исходники exporter, Colab notebook, detector initialization, Gradle dependency и CI workflow; изменения этого этапа — документация.
- W8A8 exporter/calibration pipeline ещё не реализован; калибровочный набор и annotated hold-out dataset в репозитории не обнаружены/не проверены как доступные. Нельзя заявлять о созданной или выполненной калибровке.
- Не выполнялись локальные Gradle/NDK build, Python unit tests, экспорт модели, HTP inference или физические испытания на Z Fold 7 в рамках этого этапа.
- PR #15 остаётся open/Draft/unmerged. Не сливать без явной команды пользователя «сливаем».

### Следующая реализация
1. Реализовать audit/validator калибровочного набора с SHA-256, frame IDs, source/session separation и проверкой покрытия; не создавать фиктивные данные.
2. Добавить отдельный pinned W8A8 exporter/calibration path, сохранив текущий FP32 reference exporter.
3. Автоматически проверить detection/P3 contract, quantization metadata и numerical parity.
4. Встроить paired FP32-vs-W8A8 quality/P3/tracker benchmark и строгую HTP partition/execution telemetry в Test Lab.
5. Только после host tests — выполнить физическую HTP/thermal qualification на SM-F966B.


## Этап 2026-12-23 — первая реализация VisDrone YOLO26s W8A8

### Что реализовано в ветке

- Добавлен `testlab/scripts/audit_visdrone_calibration.py`:
  - проверяет manifest schema `dronegcs.visdrone-calibration.v1`;
  - требует минимум 300 уникальных изображений;
  - проверяет SHA-256 каждого изображения, читаемость, размеры и отсутствие path traversal;
  - требует оба источника: VisDrone и реальные Walksnail/UVC кадры, минимум две source sessions;
  - сохраняет manifest SHA-256, frame IDs, source/session provenance и размеры.
- Добавлены unit tests `test_audit_visdrone_calibration.py` для корректного набора, duplicate IDs, checksum mismatch, отсутствующего источника, выхода пути за каталог и недостаточного количества кадров.
- В `testlab/scripts/export_visdrone_yolo26_litert.py` добавлен отдельный `--precision w8a8`:
  - исходный FP32 export path сохранён для reference и не переименован в W8A8;
  - W8A8 выполняется через static `static_wi8_ai8` recipe LiteRT Quantizer с calibration samples;
  - FP32 graph-boundary input/output сохраняются для существующего Vulkan/FastRPC FP32 ABI; внутренние веса/активации квантуются INT8;
  - exporter проверяет фактические input/output dtype, detection/P3 shapes и наличие внутренних INT8 tensors, записывает quantization metadata, calibration manifest hash, ordered frame IDs, sessions, toolchain versions и model hash;
  - W8A8 detection xyxy нормализуются в [0,1] до quantization, чтобы общий INT8 activation scale не подавил диапазон class scores. FP32 reference по-прежнему выдаёт координаты в model pixels.
- Добавлен `testlab/scripts/requirements-visdrone-export.txt` с pinned export toolchain: Ultralytics 8.4.90, LiteRT Torch 0.12.0, LiteRT 2.5.0, AI Edge Quantizer 0.10.1, Pillow 12.1.0.
- Colab notebook переведён с FP32 export на W8A8 1024: upload checkpoint + calibration ZIP, manifest audit, static quantization, output tensor assertions и скачивание model/sidecar.
- Android CI syntax validation расширена на новый calibration audit и tests. Автоматический Android build workflow для source changes остаётся общим; quantized weights/calibration images не добавляются в GitHub или APK.
- Обновлён `docs/visdrone-w8a8-validation-plan.md`: отмечены завершённые source этапы и незакрытые runtime gates.

### Существенное ограничение — runtime ещё не переведён

- W8A8 export сохраняет FP32 input/output ABI, но detection box units у него `normalized_0_1`; текущий `VisDroneYolo26Profile`/decoder ожидает `model_pixels`.
- Поэтому W8A8 candidate **нельзя импортировать в текущий Test Lab detector**, пока не добавлен manifest-driven runtime adapter, который проверяет model/manifest hashes и восстанавливает xyxy в 1024 model pixels до decoder. Текущий `VisDroneModelStore` всё ещё проверяет фиксированный SHA старого FP32 model; он не принимает W8A8 package.
- Не выполнена Production-переключалка. Нет CPU inference fallback, FP32 Production fallback, автоматического 960 fallback или COCO пути.
- Калибровочный bundle, annotated held-out quality set и W8A8 model artifact в репозитории не обнаружены и пользователем ещё не предоставлены. Никакая калибровка/модель не была фактически создана.

### Проверки и CI

- Изменения записаны в ветку `feature/testlab-production-parity`; PR #15 остаётся open / Draft / unmerged.
- Промежуточные Android CI runs `51178862025`, `51179007031`, `51179028294`, `51179093696`, `51179152754`, `51179227436` и `51179242368` были отменены последующими PR updates (superseded), это не failures сборки и не подтверждение тестов.
- Промежуточные Android CI runs `51179313158`, `51179398746`, `51179612452`, `51180166216` и `51180330419` были отменены superseding PR updates; ни один из них не является compile/test success.
- Последний Android CI run `51180452992` для code HEAD `1dfda86` был `pending` в очереди при последней проверке. Он включает W8A8 package importer, runtime coordinate restoration, Main/UVC UI changes и Python tooling. До его завершения compile/test success не заявляется.
- Локальные Python unit tests, локальный Gradle/NDK build, LiteRT export, calibration, HTP execution, numerical parity, P3/tracker benchmark и физическая проверка на SM-F966B в этом этапе не запускались.
- Никаких утверждений о W8A8 quality, HTP delegation или ускорении на устройстве не делается.

### Следующий инженерный шаг

1. Довести manifest-driven W8A8 runtime adapter и безопасный импорт model + sidecar; сохранить FP32 только как Test Lab reference, не как Production fallback.
2. Добавить тесты normalized-coordinate restoration и проверки SHA/profile/tensor contracts на Android стороне.
3. После получения реального calibration bundle выполнить export в Colab и проверить manifest; не подменять отсутствующие кадры синтетическими.
4. Выполнить paired FP32/W8A8 numerical + annotated quality + P3/tracker tests, затем доказать HTP partition/execute на Fold 7.
5. Только после этого обсуждать Production profile promotion; PR #15 не сливать без команды «сливаем».

## Этап 2026-12-23 — W8A8 package import и live runtime adapter

### Реализовано в коде

- VisDroneModelStore теперь различает активную live-модель yolo26s_visdrone_1024_w8a8.tflite с sidecar manifest и отдельную FP32 reference-модель yolo26s_visdrone_1024_fp32_reference.tflite.
- W8A8 импортируется одним ZIP-пакетом с ровно двумя entry: model.tflite и manifest.json. ZIP не распаковывается по произвольным путям; entry names строго allowlist, model ограничен 64 MiB, manifest — 2 MiB.
- До активации W8A8 importer проверяет checkpoint/model/calibration SHA-256, pinned toolchain versions, static W8A8 scheme, число внутренних INT8 tensors, минимум 300 frame IDs, уникальность IDs, оба источника (VisDrone + Walksnail/UVC), минимум две сессии, точный preprocessing profile, FP32 boundary dtype, detection [1,14,21504], P3 [1,C,128,128], normalized xyxy contract и stride 8.
- Замену модели и sidecar выполняет транзакционно с backup/restore. FP32 .tflite импортируется только в отдельное reference-хранилище; он не заменяет live-модель и не используется как fallback.
- VisDroneYolo26Profile.restoreNormalizedDetectionCoordinates восстанавливает четыре xyxy planes из [0,1] в 1024 model pixels до существующего decoder. Scores и P3 не меняются; добавлен unit test, включая проверку NaN и неизменности score.
- VisDroneDetector требует W8A8 manifest, проверяет profile/checkpoint/model hash, static W8A8 и output contracts; затем использует существующий FastRPC HTP/P3 путь и восстанавливает координаты. Нет FP32/CPU inference fallback.
- Main screen и UVC import UI различают W8A8 active и FP32 reference; live UVC запуск fail-closed без W8A8. MainActivity обновляет статус после возврата из Test Lab.
- Colab notebook формирует импортируемый ZIP с model + manifest.

### Проверки и незакрытые gates

- Все перечисленные изменения записаны в ветку feature/testlab-production-parity; PR #15 остаётся open / Draft / unmerged.
- Android CI run 51180452992 для code HEAD 1dfda86 ожидал запуска при последней проверке. Предыдущие workflow runs отменены superseding PR updates.
- Не выполнялись локальный Gradle/NDK build, Python unit tests, W8A8 export, calibration, HTP inference, paired numerical/quality/P3/tracker benchmark или физическая проверка на SM-F966B.
- Пользовательский calibration ZIP отсутствует. Поэтому ни один W8A8 model artifact не создан и не импортирован; текущая реализация — кодовая готовность, а не подтверждённая модель/ускорение.
- HTP partition/execute telemetry и Qualcomm plugin compatibility для quantized graph на Fold 7 ещё не доказаны.

### Следующий шаг

1. Дождаться CI 51180452992; устранить compile/test failures, если они появятся.
2. Получить calibration ZIP: не менее 300 уникальных кадров, VisDrone + реальные Walksnail/UVC, отдельные sessions, SHA-256 и точный preprocessing manifest.
3. Выполнить W8A8 export в Colab, импортировать ZIP в Test Lab и проверить manifest/model hash.
4. На Fold 7 доказать HTP partition/execute, затем провести paired quality, P3/tracker, latency/frame-age и 3–5 минут thermal tests.
5. Не переключать Production и не сливать PR #15 до всех gates и явного одобрения пользователя.

## Этап 2026-12-23 — калибровка W8A8 на существующем видео перекрёстка

### Принятое ограничение данных

- По последнему решению пользователя для текущего W8A8 эксперимента используется только существующий закреплённый Testvideo `testvideo-v1.mp4`; новые видео и дополнительный смешанный датасет не требуются.
- Calibration: ровно 300 кадров, 20 FPS, временной сегмент [0, 15) секунд.
- Held-out comparison: отдельные 300 кадров, 20 FPS, [20, 35) секунд. Сегменты не пересекаются; они принадлежат одному исходному видео и одной сцене.
- Это single-scene эксперимент. Он не подтверждает generalization на другие перекрёстки, камеры, освещение или домены. Сам видеоклип не содержит приложенной ground-truth разметки, поэтому без отдельной разметки нельзя заявлять precision/recall/AP; на held-out можно выполнять парное FP32↔W8A8 сравнение и анализ детекций/P3/треков.

### Изменения в коде

- Добавлен `testlab/scripts/prepare_intersection_calibration.py`: загрузка или использование локального `testvideo-v1.mp4`, проверка точного размера 20,549,518 bytes и SHA-256 `5fde84dc...c1ea3f42`, извлечение 300 кадров из [0,15)s и 300 кадров из [20,35)s через ffmpeg с частотой 20 FPS. Изображения и два JSON manifest создаются локально/в Colab; в Git не добавляются.
- `audit_visdrone_calibration.py` теперь поддерживает отдельный профиль `intersection-single-video-v1`: фиксирует один source/session, проверяет точный pinned video identity, каждый timestamp с шагом 50 ms, 300 кадров в каждом сегменте, SHA-256 каждого изображения, уникальные ID и отсутствие пересечения по ID и image hash между calibration и held-out. Прежний mixed profile не удалён, но для этого W8A8 пакета Android importer его не принимает.
- W8A8 exporter записывает в sidecar dataset profile, video SHA, calibration segment, held-out manifest SHA, held-out frame count и segment.
- `VisDroneModelStore` принимает W8A8 package только с утверждённым intersection profile, точными сегментами/счётчиками и pinned video SHA. FP32 по-прежнему хранится только как отдельная reference-модель, не как fallback.
- Добавлены unit tests для успешного single-video split и отказа при overlap; CI Python syntax-check включает новый extractor.
- Colab notebook больше не требует вручную собирать calibration ZIP. Он скачивает pinned extractor, получает оба disjoint набора из Testvideo release, запускает audit и экспортирует W8A8. Notebook закреплён за проверенным code commit `12a0afc83b2156ad3e20ee7715819f4b94298922`.

### Проверки и фактический статус

- Последний code/documentation HEAD до этой записи: `9259c7ba388fcc0302936fcfd82ede38a65bb03a`.
- Android workflow run `51181999626` для этого HEAD: **pending** при обновлении журнала. Более ранние runs по промежуточным коммитам отменены superseding PR updates; они не являются успешными проверками.
- Локальные Python unit tests, запуск ffmpeg extractor, Colab export, генерация W8A8 модели, импорт пакета, Gradle/NDK build и проверка на SM-F966B в этом этапе не выполнялись.
- Следовательно, калибровочный набор ещё не создан, W8A8 модель ещё не экспортирована, HTP execution и quality/performance не подтверждены.
- PR #15 остаётся open / Draft / unmerged; не сливать без отдельной команды пользователя «сливаем».

### Следующие действия

1. Дождаться CI `51181999626`; проверить Python audit tests и оба APK build jobs. Исправлять только по фактическим ошибкам CI.
2. Запустить обновлённый Colab notebook с пользовательским `yolo26s_visdrone_1024.pt`; проверить, что ffmpeg извлёк ровно 300 + 300 кадров и audit прошёл.
3. Выполнить W8A8 export, сохранить приватный package/sidecar и импортировать в Test Lab.
4. На held-out сегменте выполнить paired FP32/W8A8 output/P3/tracker comparison. Не публиковать precision/recall/AP без разметки.
5. Доказать строгий HTP partition/execute и провести Fold 7 latency/thermal test. Production не переключать до прохождения gates и отдельного одобрения пользователя.


### Поправка после notebook review

- В финальной проверке Colab notebook обнаружен и исправлен отсутствовавший `zipfile` import в ячейке упаковки model+manifest. Уточнён текст: runtime adapter уже реализован в Test Lab, но экспорт/импорт на фактической W8A8 модели ещё не проверены.
- Code HEAD с этой поправкой: `4bece595bba43920804fab2c419fe755a5510be1`.
- Новый workflow для последнего HEAD ожидает запуска/завершения; до проверки jobs статус остаётся unverified. Предыдущий run `51182079684` относился к HEAD до этой notebook-only поправки.


### CI расширен до фактической проверки извлечения кадров

- Workflow теперь после проверки SHA-256 исходного Testvideo запускает ffmpeg extractor на том же файле из CI assets, создаёт calibration/evaluation manifests во временном каталоге runner и выполняет полный audit. Извлечённые изображения не коммитятся и не публикуются как artifacts.
- Это должно подтвердить точные 300 + 300 кадров, timestamps и disjointness на реальном pinned MP4, а не только синтаксис Python. W8A8 export всё равно требует приватный checkpoint и запускается отдельно в Colab.
- Изменение workflow: commit `35d811800cc1c76b1adfebb76233783cbadf798b`. Результат CI для него ещё не получен.


## Этап 2026-12-23 — переход W8A8 calibration на официальный VisDrone-VID

### Решение и источник данных
- Пользователь подтвердил замену single-intersection calibration на официальные VisDrone-VID train/val.
- Официальный репозиторий VisDrone публикует VID train archive (7.53 GB) и val archive (1.49 GB), оба с Google Drive links: https://github.com/VisDrone/VisDrone-Dataset.
- Train используется только для calibration; val — отдельный held-out split. Пересечение sequence IDs запрещено. testvideo-v1.mp4 остаётся отдельным target-scene тестом, не calibration source.
- Архивы не скачивались и реальная структура zip не была проверена на извлечённых данных в рамках этого этапа.

### Изменения в исходниках
- Добавлен testlab/scripts/prepare_visdrone_vid_calibration.py: принимает распакованные train/val roots, проверяет структуру sequences/annotations, парсит исходные 10-полевые VID annotations, детерминированно выбирает кадры с покрытием последовательностей, копирует выбранные изображения и аннотации в bundle и записывает SHA-256, frame index, source class IDs/names и object metadata.
- Обновлён audit_visdrone_calibration.py: новый профиль visdrone-vid-train-val-v1, минимум 300 кадров на split, проверка image/annotation SHA-256, split labels, уникальных IDs и отсутствия sequence/frame/image overlap.
- Обновлён W8A8 exporter: sidecar manifest записывает train/val sequence IDs/counts и исходные class object counts.
- Обновлён VisDroneModelStore.kt: импорт W8A8 теперь требует VID train/val profile и sequence-disjointness вместо intersection-only source SHA/segment.
- Colab notebook переключён на официальные Google Drive archive IDs: train 1NSNapZQHar22OYzQYuXCugA3QlMndzvw, val 1xuG7Z3IhVfGGKMe3Yj6RnrFHqo_d2a1B; скрипты pinned к code commit 98545993795db9b1e0a5782907bbfae147a52ae2.
- Обновлён docs/visdrone-w8a8-validation-plan.md; intersection-only protocol явно superseded.

### Что реально проверено
- Проверены GitHub branch HEAD, PR #15 и файлы до внесения изменений; рабочая ветка осталась feature/testlab-production-parity.
- Кодовые изменения отправлены последовательными GitHub commits. Python syntax/tests, реальный ZIP extraction, Colab export, Android build/CI, W8A8 import, HTP execution, quality/P3/tracker comparison и Fold 7 runtime в этой сессии не запускались.
- Colab notebook cell structure была исправлена после первой правки; требуется проверить notebook JSON/cell execution end-to-end.
- Ожидается CI на итоговый HEAD. Не считать W8A8 package квалифицированным до реального dataset audit, export, held-out quality и Fold 7 HTP proof.

### Следующие действия
- [ ] Проверить официальный ZIP layout на реальном архиве: sequence directory names, annotation filenames, frame index base and field semantics. Если layout отличается, адаптировать loader fail-closed.
- [ ] Добавить/запустить unit tests на sampler, parser, annotation integrity, sequence leakage и class counts.
- [ ] Проверить notebook JSON и выполнить Colab flow на реальных архивных данных.
- [ ] Убедиться, что manifest schema совпадает между exporter, Kotlin importer и notebook assertions.
- [ ] Дождаться CI и проверить точные jobs/steps.
- [ ] Выполнить FP32-vs-W8A8 held-out evaluation и затем HTP/thermal qualification на SM-F966B.
- [ ] Не сливать PR #15 без отдельной команды пользователя «сливаем».

### Текущая точка записи
- HEAD до этого WORK_LOG commit: 4c68e003734130223171588ca75a6ec79e0dbc5e.
- PR #15 остаётся Draft/open/unmerged.


### Дополнение 2026-12-23 — тесты, CI workflow и финальная сверка notebook
- Добавлен test_prepare_visdrone_vid_calibration.py: sampler exact count/sequence coverage, VID annotation parsing with original class IDs, valid disjoint train/val audit, and explicit sequence-leakage rejection.
- Android CI syntax step now includes the VID preparation script and its tests; unittest discovery runs the new test file. The old intersection extraction/audit stage was removed from Android CI; the pinned intersection clip remains staged only as the separate Test Lab target-scene asset.
- Colab notebook JSON parsed successfully through GitHub fetch; all 16 cells have valid code/markdown types. The download, extraction, prep, audit, export and verification cells are present. This is structural JSON inspection only, not Colab execution.
- A workflow attempt for intermediate commit b56e994a failed before creating jobs because a temporary YAML step name contained an unquoted colon. That invalid step was removed in b17fa277; later workflow runs for intermediate commits were cancelled as newer commits arrived.
- Latest observed Android CI run #1305 (51183801684) is pending for commit ee79987bb5123de9c58ad5bb39c82ae7882feb42. It has not yet produced a success result at this log update.
- No local Python tests, real VisDrone archive extraction, Colab export, Android build, HTP/device test or quality evaluation is claimed.

- Current branch HEAD before this log update: ee79987bb5123de9c58ad5bb39c82ae7882feb42.


### Финальная фиксация notebook и CI на 2026-12-23
- Исправлен порядок Colab notebook: восстановлена отдельная загрузка и SHA-256 проверка checkpoint; затем идут официальные train/val archive download, extraction, calibration prep/audit, W8A8 export, manifest assertions и ZIP packaging.
- Проверен JSON notebook через JSON.parse; 16 cells, типы code/markdown согласованы. Это не execution notebook.
- Последний проверенный PR snapshot: #15 open, Draft, merged=false; head совпадает с branch HEAD.
- Android CI run #1307 (51183929704) для HEAD 9bca7a11e8d3f5acd95cc0cfc72fc12a95924821 находится в pending. Предыдущие промежуточные PR runs были cancelled из-за последовательных обновлений ветки; run #1301 был failure из-за временного YAML step name с colon, уже удалённого. Не выдавать ни один из этих runs за успешную проверку.
- До завершения #1307 нет CI подтверждения текущего Android build/test. Реальный VisDrone archive/Colab export и Fold 7 HTP/quality checks всё ещё не выполнялись.


## Дополнение 2026-12-23 — сверка W8A8 manifest contract и Colab notebook

- Повторно проверены branch HEAD, PR #15 и актуальные файлы на ветке. Перед этим исправлением HEAD был `2668785a4d2855a116a929d74f640de862ef20dc`; PR #15 оставался open / Draft / unmerged.
- Подтверждён Android CI run #1308 (`51183993868`) для HEAD `2668785a4d2855a116a929d74f640de862ef20dc`: conclusion **success**. Успешны Python syntax validation, `unittest discover -s testlab/scripts -p 'test_*.py'`, Rust tracker tests, AI/preprocessing/YOLO unit tests, сборки Production и Test Lab APK, native compile checks и проверки упаковки HTP/tracker. Это подтверждает CI на указанном HEAD, но не проверяет новую правку notebook ниже.
- В Colab notebook обнаружено несоответствие: подготовка данных уже создавала 400 train + 400 val кадров с профилем `visdrone-vid-train-val-v1`, а финальная assertion cell всё ещё требовала старый `intersection-single-video-v1` и 300 held-out кадров. Такая проверка гарантированно останавливала бы notebook после экспорта.
- Исправлена assertion cell: ожидаются VID train/val profile, ровно 400 + 400 кадров, непересекающиеся sequence IDs, согласованные sequence counts, источник calibration `visdrone_vid` и валидные SHA-256 обоих manifests; сохранены проверки tensor contract и model SHA-256.
- Добавлен `testlab/scripts/test_visdrone_colab_notebook.py` с regression checks для JSON/cell structure и VID manifest contract. Workflow syntax step включает этот файл; общий unittest discovery автоматически запускает его.
- Изменения notebook, regression test и workflow отправлены отдельными последовательными коммитами. На момент этой записи CI после этих новых изменений ещё не завершился; regression test не объявляется пройденным до нового CI run.
- Реальные Google Drive ZIP архивы VisDrone-VID не скачивались и не распаковывались; Colab end-to-end, W8A8 export, paired evaluation, импорт и HTP execution на SM-F966B не выполнялись.
- Перед добавлением этой записи branch HEAD: `8689fb6d4693e47620a248ccf53622392bb7d17d`. PR #15 остаётся open / Draft / unmerged; merge не выполнялся.


## Дополнение 2026-12-23 — Colab Python 3.13

- Пользователь запустил W8A8 Colab notebook в Google Colab с CPython 3.13.18; выполнение останавливалось на нашей собственной guard-проверке, которая запрещала все версии начиная с 3.13.
- Проверены опубликованные пакеты: PyPI для `ai-edge-litert==2.5.0` содержит CPython 3.13 manylinux x86_64 wheel; PyTorch публикует CPython 3.13 manylinux x86_64 wheels; `ai-edge-quantizer==0.10.1` объявляет Python >=3.10 и классификатор 3.13; `litert-torch==0.12.0` публикует универсальный py3-none-any wheel. Это подтверждает наличие подходящих артефактов, но не заменяет установку и запуск всего набора в Colab.
- Notebook guard расширен на CPython 3.11–3.13 (верхняя граница теперь <3.14); обновлено сообщение об ошибке. Notebook теперь загружает exporter/audit scripts с code commit `ac396a51a087555a9ac1fe2a14b07bf3b114079e`.
- В exporter docstring и `requirements-visdrone-export.txt` отражена поддержка Python 3.13. Добавлен regression test, проверяющий guard и pinned code commit.
- Изменения: `4ceb6c7` (exporter docstring), `ac396a5` (requirements), `5f3717b` (notebook), `f7f76e3` (regression test). Перед этой записью HEAD ветки: `f7f76e365f2dc2cf36331fbfa394b3075a8da457`.
- Реальная установка зависимостей, импорт torch/Ultralytics/LiteRT, запуск notebook и W8A8 export в Colab не выполнялись. Поэтому Python 3.13 теперь разрешён по опубликованной совместимости пакетов, но end-to-end совместимость ещё не подтверждена.
- PR #15 остаётся Draft/open/unmerged. Слияние не выполнялось.

## Этап 2026-12-23 — исправление конфликта зависимостей Colab W8A8

### Причина
- Пользовательский Colab запуск на CPython 3.13 прошёл проверку версии Python и начал установку пакетов.
- Установка остановилась на несовместимой тройке: `ai-edge-quantizer==0.10.1` требует строго `ai-edge-litert==2.3.0`, тогда как ноутбук закреплял `ai-edge-litert==2.5.0`, а `litert-torch==0.12.0` требует линейку `litert-quantizer==0.13.*`.
- Это не проблема Python 3.13 и не ошибка pip. Старый `ai-edge-quantizer` deprecated; проект переименован в LiteRT Quantizer.

### Исправлено в ветке
- `testlab/scripts/requirements-visdrone-export.txt`: заменён старый пакет на `litert-quantizer==0.13.0`.
- `testlab/notebooks/export_visdrone_yolo26_litert_colab.ipynb`: pip install теперь устанавливает `litert-quantizer==0.13.0` совместно с `litert-torch==0.12.0` и `ai-edge-litert==2.5.0`.
- `testlab/scripts/export_visdrone_yolo26_litert.py`: Python import переведён с `ai_edge_quantizer` на `litert_quantizer`; API quantizer/recipe/qtyping сохранён.
- `testlab/scripts/test_visdrone_colab_notebook.py`: добавлены проверки закреплённой версии и нового import, а также запрет старого пакета.
- Официальная миграция Google указывает, что API не изменился, изменились имя пакета и import namespace.

### Проверка / ограничения
- Проверены актуальные файлы и SHA на `feature/testlab-production-parity`; правки находятся в PR #15, который остаётся Draft/open/unmerged.
- Colab dependency installation, exporter execution, W8A8 calibration/export и runtime validation ещё не запускались после исправления. Не считать конфликт закрытым на уровне реального Colab install до успешного повторного запуска ячейки установки.
- Следующий шаг: открыть свежую версию notebook из ветки и повторно выполнить установочную ячейку; ожидаемые pins — `litert-torch==0.12.0`, `ai-edge-litert==2.5.0`, `litert-quantizer==0.13.0`.

### Дополнительная синхронизация manifest/runtime
- Экспортёр также закрепляет `litert-quantizer==0.13.0` в проверке toolchain и записывает manifest key `litert_quantizer`; старые package/import/version identifiers удалены из активного exporter path.
- `VisDroneModelStore.kt` проверяет тот же ключ и версию `0.13.0`, чтобы новый Colab manifest принимался Test Lab и не отвергался старой проверкой `ai_edge_quantizer=0.10.1`.
- Colab notebook закреплён на exporter source commit `3168effebffa2076f483597a2d2a2e441f0f938a`, содержащем новый import, package version и manifest schema.
- Регрессионный тест проверяет новый pip pin, отсутствие старого package name и актуальный pinned source commit.
- Текущий branch HEAD после этих синхронизаций проверяется отдельно; установка пакетов и запуск тестов/экспортёра ещё не подтверждены.



## Дополнение 2026-12-23 — Colab fallback для VisDrone-VID архивов

- Пользователь сообщил, что Google Drive блокирует скачивание официального VisDrone-VID train ZIP сообщением `Too many users have viewed or downloaded this file recently`; архивы не должны требовать промежуточного скачивания на личный компьютер.
- В `testlab/notebooks/export_visdrone_yolo26_litert_colab.ipynb` изменена только секция получения train/val архивов: Colab сначала скачивает их непосредственно в runtime; при ошибке/неполном ZIP удаляет локальный повреждённый файл и предлагает fallback через подключённый Google Drive.
- Fallback ожидает пользовательские копии официальных архивов с исходными именами в `MyDrive/DroneGCS/visdrone/`. Архивы извлекаются из этой папки непосредственно в Colab runtime; перенос на локальный компьютер не нужен. Существующие валидные ZIP в runtime переиспользуются.
- Добавлена проверка читаемости ZIP до извлечения и сохранена проверка путей архива против path traversal. Контракт датасета не менялся: официальный VID train для калибровки, val для held-out оценки, по 400 кадров; экспортёр и manifest contract не менялись.
- Добавлен regression test для прямого Colab download, Drive mount fallback, очистки неполного ZIP и отсутствия `files.upload()`-пути для датасета.
- Изменения notebook и regression test отправлены коммитами `65bb456c18a6651cd53e8b99f307eb92ddb3c9c9` и `aa449d62250c51ab4a156546054823bba426fad9`.
- Структурная проверка notebook JSON и регрессионный тест должны быть выполнены отдельно; Colab execution, реальные архивы, распаковка, calibration prep/audit и W8A8 export пока не запускались. Не считать Drive fallback проверенным на реальных архивах до пользовательского запуска.
- Branch HEAD перед этим журналирующим обновлением: `aa449d62250c51ab4a156546054823bba426fad9`. PR #15 остаётся open / Draft / unmerged; слияние не выполнялось.

- Дополнительная структурная проверка после исправления regression assertion: notebook успешно разобран как JSON; 16 cells; прямое скачивание, Drive fallback, путь fallback, очистка неполного файла и safe extraction присутствуют. Проверка отсутствия `files.upload()` ограничена dataset cell, не затрагивает отдельную загрузку checkpoint. Это статическая проверка содержимого, не запуск теста.


## Дополнение 2026-12-23 — альтернативная загрузка VisDrone-VID в одной ячейке

- По просьбе пользователя изменена только кодовая ячейка №2 (index 7) в `testlab/notebooks/export_visdrone_yolo26_litert_colab.ipynb`; остальные 15 ячеек не изменялись.
- Порядок получения каждого ZIP: официальный Google Drive VisDrone → закреплённая ревизия стороннего Hugging Face mirror `AndriiDemk/visDrone_copy@1468f1a` → пользовательская копия в `MyDrive/DroneGCS/visdrone/`.
- Mirror не является официальным хостом VisDrone. Скачанный файл проверяется как ZIP; после распаковки сохраняется проверка traversal-путей и поиск точных train/val каталогов. SHA-256 исходных архивов mirror не закреплён, поэтому происхождение зеркальных байтов не подтверждено криптографически; calibration audit далее проверит изображения/аннотации и split leakage, но это не заменяет сверку архива с официальным оригиналом.
- Проверено статически: JSON notebook разбирается, структура остаётся 16 ячеек, изменён только source ячейки index 7, новая последовательность fallback присутствует. Ячейка не запускалась в Colab; реальная загрузка, CRC-проверка распаковкой и dataset audit ещё не подтверждены.
- Notebook commit: 9ff61230af86fa294a29de5ff523bcdfc8ff76c5. PR #15 остаётся без слияния; merge не выполнялся.


## Дополнение 2026-12-23 — исправление Invalid Notebook

- Пользователь сообщил, что Colab отклоняет notebook с ошибкой schema validation на Markdown cell 8.
- Сверка с предыдущей версией показала, что несколько Markdown-ячеек содержали недопустимые поля code-cell `execution_count` и `outputs`. Эти поля удалены из Markdown-ячеек; текст и порядок ячеек сохранены.
- Исправлены только метаданные Markdown-ячеек (индексы 0, 4, 6, 8, 10, 13, 15); кодовая ячейка загрузки VisDrone не менялась.
- Статическая проверка JSON и основных nbformat cell invariants: issues: cell 9: missing code fields. Реальное открытие в Google Colab/nbformat не выполнялось.
- Commit: 4dea2055a7048e389213f38bb1652a6ff649bcfc. PR #15 остаётся Draft/open/unmerged.


- Дополнительная проверка после нормализации code cell 9: все 16 ячеек имеют допустимый cell type/source; Markdown cells не содержат code-only fields; все code cells имеют `execution_count` и массив `outputs`. Результат: PASS. Commit notebook: 3791c2e5140646fc642afb07612be6acf8fecc37. Это статическая проверка структуры, не запуск nbformat/Colab.


## Дополнение 2026-12-23 — диагностика GitHub Runner для VisDrone-VID

- По согласию пользователя добавлен отдельный workflow `.github/workflows/visdrone-runner-diagnostic.yml`, не связанный со сборкой Android и не запускающий экспорт/калибровку. Изначально добавлен `workflow_dispatch`; поскольку workflow ещё не находится в default branch, GitHub не публикует его как доступный ручной запуск. Чтобы не сливать PR ради диагностики, добавлен ограниченный `push` trigger только для ветки `feature/testlab-production-parity` и только при изменении самого диагностического workflow. `workflow_dispatch` оставлен для последующего использования после попадания файла в default branch.
- Workflow фиксирует фактический размер и свободное место корневого диска GitHub-hosted Ubuntu Runner до и после сетевых проверок.
- Для официальных Google Drive IDs train/val и закреплённого Hugging Face mirror `AndriiDemk/visDrone_copy@1468f1a` выполняются только HTTP Range-запросы байтов 0–3. Ответ закрывается после чтения четырёх байтов; полная загрузка 9-ГБ архивов не выполняется.
- Проверяется ZIP signature, HTTP status, Content-Range/Content-Length (если сервер сообщает размер), конечный host. Google Drive HTML interstitial/quota response не считается прямым ZIP. Сводка записывается в GitHub Actions Step Summary.
- Важно: сообщённый размер — размер сжатого ZIP. Workflow явно не утверждает, что этого дискового места хватит для распаковки и экспорта: uncompressed sizes/central directory и пиковое потребление диска ещё не измеряются. Диагностика должна дать фактические размеры/доступность и свободное место, после чего решается вопрос о runner большего диска или потоковой/выборочной обработке.
- Безопасность: workflow имеет только `contents: read`, не использует secrets, не записывает данные в репозиторий и не скачивает архивы целиком.
- Статическая проверка: workflow создан и повторно прочитан из GitHub; проверены ручной trigger, URLs/IDs, Range: bytes=0-3, немедленное закрытие response, сводка и отсутствие шагов распаковки/экспорта. Сам workflow ещё не запускался; результат Runner capacity/source probe отсутствует.
- Workflow commits: `2da9b279b89940c360aa73ccca29e134ca74b8a8`, `619fc9abf3337f2df88628e6e76ee699fd10e197`, финальная настройка trigger/path/concurrency — `171baef1bcf08ad029acf30e045aca535a80b850`. Push последнего workflow-коммита должен запустить диагностику; фактический run status нужно проверить отдельно. PR #15 остаётся Draft/open/unmerged; merge не выполнялся.
- Следующий шаг: запустить Actions → “VisDrone Runner capacity diagnostic” → Run workflow и прислать/проверить сводку. Не запускать Colab и не скачивать архивы на телефон/ПК.


- Дополнительная проверка trigger: workflow запускается только при изменении самого файла диагностики в ветке `feature/testlab-production-parity`; обычные изменения кода/WORK_LOG не запускают повторную диагностику. Concurrency настроен на отмену устаревшего запуска при обновлении workflow.


## Результат GitHub Runner diagnostic — 2026-12-23

- Run #2: `51229692784`, commit `171baef1bcf08ad029acf30e045aca535a80b850`, conclusion success. GitHub-hosted Ubuntu 26.04 Runner: root disk 145 GiB total, 86 GiB available (59 GiB used).
- Проверка источников без полной загрузки: Hugging Face pinned mirror `AndriiDemk/visDrone_copy@1468f1a` вернул ZIP signature и корректный HTTP Range для обоих архивов. Compressed sizes: train 7.53 GiB, val 1.49 GiB, total 9.02 GiB. Official Google Drive для обоих архивов возвращает HTML/interstitial, прямой ZIP response сейчас недоступен.
- Ни один полный архив не скачивался; probes прочитали только первые четыре байта и закрыли соединение.
- Для точного расчёта распакованного объёма добавлен bounded ZIP central-directory Range parser. Run #3: `51229906300`, commit `59f2cf208fefb9cf21599a2ac790f9f9adfae6fc`, conclusion success, но оба CDN tail range ответа не позволили найти ZIP EOCD signature. Поэтому uncompressed sizes не получены. Это ограничение metadata probe/CDN response, а не доказательство повреждения ZIP: первоначальный Range response показал ZIP signature, но полная CRC/extraction проверка не выполнялась.
- Вывод: стандартный Runner имеет большой запас для скачивания 9.02 GiB (86 GiB свободно на измеренном образе). Возможность безопасно распаковать оба архива и выполнить экспорт пока не подтверждена, потому что суммарный uncompressed size неизвестен. Не запускать полную загрузку/экспорт до отдельной проверки этого размера или ограниченного пробного извлечения.
- Workflow остаётся только диагностическим, не меняет Android CI и не скачивает архивы целиком. Run #3 статически/операционно подтвердил доступность источника и дисковый объём, но не распаковку.
- PR #15 остаётся Draft/open/unmerged. Не сливать без явной команды пользователя «сливаем».


## 2026-12-23 — автоматическая упаковка W8A8 в Test Lab APK

- Добавлен путь первого запуска для установки W8A8 ZIP из `assets/visdrone/w8a8-package.zip` через существующий транзакционный `VisDroneModelStore` importer. Проверка manifest/SHA/контрактов остаётся общей с ручным импортом; FP32 не используется как fallback.
- В `testlab/build.gradle.kts` ZIP добавлен в no-compress assets. Production APK не затрагивается: ресурс находится только в модуле Test Lab.
- В Android CI добавлен необязательный input `visdrone_w8a8_drive_file_id` для ручного запуска workflow. Если передан ID публично доступного Google Drive ZIP, workflow скачивает только этот файл, проверяет структуру ZIP, профиль, SHA-256, W8A8 scheme и минимальные размеры calibration/held-out наборов, затем кладёт ZIP в Test Lab assets до сборки.
- Публичный доступ требуется только конкретному ZIP-файлу; папку Google Drive открывать не нужно. ID не является секретом, потому что файл намеренно публичный. В APK нет Google Drive URL, ID или полномочий доступа.
- Обычные PR/push сборки без input продолжают работать без встроенной модели; ручной импорт ZIP остаётся доступен.
- Проверки Kotlin/Gradle/CI и реальная сборка APK после этих изменений ещё не запускались. Не подтверждено на устройстве; требуется успешный GitHub Actions run и проверка Test Lab на Fold 7.

- Colab notebook package cell now creates the exact two-entry W8A8 ZIP directly in `MyDrive/DroneGCS/visdrone-calibration/` rather than triggering a browser download. The user can share only this ZIP file and pass its Drive file ID to Android CI.


## 2026-12-23 — исправление CI regression test

- Проверен Android CI run `51248834940` на commit `ae844e827728db4c8f4ef3cafaf2b22c5f81a1ed`: job остановился на шаге `Validate Python patch and model tooling syntax`, до Android/Gradle сборки.
- Причина: в `testlab/scripts/test_visdrone_colab_notebook.py` строка проверки содержала буквальные символы `\\n` после Python-выражения, что вызвало `SyntaxError: unexpected character after line continuation character` (строка 48).
- Исправлено на две обычные Python-строки: сборка `dataset_cell` и отдельный `assertNotIn`.
- Новый commit с исправлением теста: `57cdcfd51fdc306d5b451600c440e727cdf8c218`.
- Проверка workflow ещё не повторена на новом commit; Kotlin/Gradle/APK build и тест устройства пока не подтверждены.
- PR #15 остаётся Draft/open/unmerged.


## 2026-12-23 — исправление устаревших проверок Colab notebook в CI

- Проверены Android CI runs #1346 (`51250333697`) и #1347 (`51250363080`): оба завершились failure до Android/Gradle сборки.
- В #1347 шаги Python syntax/model tooling прошли успешно; упал следующий шаг `Test read-only segmentation dataset audit`, потому что regression test искал старые английские фразы `Downloading directly to Colab` и `Create a copy of the official archive in your Google Drive`, тогда как актуальный notebook содержит соответствующие инструкции на русском.
- Исправлен `testlab/scripts/test_visdrone_colab_notebook.py`: проверки теперь сверяют реальные русские формулировки и точное имя `local_archive.unlink()`. Контракт dataset cell, Drive fallback и отсутствие `files.upload()` сохранены.
- Test fix commit: `63046a8e29a6c3749d04491e8998abe31917a766`.
- Новый CI после этого исправления ещё не завершён; не утверждать, что Android APK собраны. Google Drive W8A8 ZIP пользователя пока не проверен CI и не встроен в APK.
- PR #15 остаётся Draft/open/unmerged; слияние не выполнялось.


## 2026-12-23 — автоматическое встраивание W8A8 в каждую Test Lab сборку

- Убран ручной workflow_dispatch input для Google Drive ID. Android CI теперь всегда скачивает W8A8 ZIP по закреплённому file ID 11-9abvvnYKMKRZGSj_QZ5B5mmk_zMhAY; пользователю не требуется вводить ID или выполнять отдельный ручной запуск с параметром.
- В workflow закреплён ожидаемый SHA-256 модели f3912dd2c5e4b4bae23d449a7e48c0e4ecec2dfe73ed387e362d3e7fb28bba9d, полученный в успешном CI run #1351. Проверка сверяет хэш модели одновременно с manifest и с этим pin, помимо прежних проверок ZIP, W8A8, профиля, схемы квантования и объёмов calibration/held-out.
- ZIP копируется в testlab/src/main/assets/visdrone/w8a8-package.zip до Gradle сборки. Ранее реализованная установка через VisDroneModelStore на первом запуске остаётся без изменений. Ресурс остаётся только в Test Lab APK; Production APK не получает модель или Drive ID.
- Это изменение workflow и фиксации источника; после коммита требуется новый Android CI run. До его успешного завершения нельзя утверждать, что новая конфигурация скачала файл и собрала APK. Автоматическая установка на Fold 7 также требует повторной проверки после установки нового APK.
- Основа: branch HEAD до изменения 4edc1be42ed4cf6d871ba807420e595cb7d69d7f; PR #15 остаётся open/unmerged. Слияние не выполнялось.


## 2026-12-23 — исправление GMC и строгая GPU-проверка видеопайплайна

- Исправлена причина падения `gmc-camera-motion-benchmark`: MediaCodec источник выдаёт YUV_420_888 с тремя плоскостями, а GMC harness ошибочно вызывал `frame.planes.single()`. Теперь тест явно проверяет три плоскости, берёт Y-плоскость и проверяет `pixelStride=1`; U/V не подменяют луму.
- В `ultralytics-tracker-video-benchmark` добавлен обязательный per-frame GPU evidence gate на каждом декодированном кадре (включая warm-up): успешный Vulkan queue submit, signaled fence, доступные GPU timestamp intervals и ненулевые dispatch counts для half-gray, corner response, compaction, sort, select, pyramid, Scharr и LK (LK после первого кадра).
- Integrated benchmark теперь завершается FAIL, если GPU GMC не исполнил требуемые стадии. Сам факт `Vulkan READY`, наличие Adreno или HTP PASS больше не позволяют пройти этот тест.
- CSV расширен колонками фактического GMC wall time, GPU stage timestamps и dispatch counters. Сводка показывает detector и GPU-GMC p50/p95/p99/max. Существующие HTP diagnostics, P3, реальные VisDrone detections и общий Production Rust tracker остаются в том же прогоне на `testvideo-v1.mp4`.
- Синтетический affine GMC harness сохраняет точную ground truth и Rust RANSAC проверку; он использует Y plane исходного YUV420 кадра, а не требует ошибочно одноплоскостный VideoFrame.
- Изменены только Test Lab benchmark sources и этот журнал; Production source sets/runtime не менялись. Кодовые изменения подготовлены для CI; Android/NDK build, JVM tests и проверка на Fold 7 ещё не запускались на момент записи.
- PR #15 остаётся Draft/open/unmerged. Слияние не выполнялось.


## 2026-12-23 — аудит Квина: VisDrone runtime contracts и Test Lab priorities

- Проверен актуальный Rust tracker в HEAD `dc16d342`: `DESCRIPTOR_LEN=256` остаётся legacy, `VISDRONE_DESCRIPTOR_LEN=512` принимается отдельной веткой; есть unit tests для 512 и отказа на 511. H4 как текущий length mismatch не подтверждён. Сквозной Kotlin/JNI/Rust acceptance всё ещё нужен.
- Подтверждено по `VisDroneDetector`: live model hard-gate — W8A8 manifest/SHA, input 1024, detection output [1,14,21504], P3 [1,C,128,128]; profile задаёт C=128 и 512 P3 descriptor values/detection. Runtime path GMC → HTP последовательный. Crop остаётся bottom-centered 1024.
- В GPU evidence parser обнаружено несоответствие: native строка начинает timestamp section с `gpuTimestampMs=half:`, а Kotlin regex искал первый stage только после начала строки/разделителя. Исправлен regex, чтобы он принимал префикс `gpuTimestampMs=`; требуется CI и runtime подтверждение.
- Переписан актуальный TODO: W8A8 live UVC device PASS и descriptor ABI evidence — P0; GMC 400→128 — только отдельный P1 эксперимент после baseline; overlap не планировать до раздельных метрик; crop/full-frame и object-GT — P2.
- Устройство, W8A8 live UVC, HTP stage timings и GPU current/max frequency не проверялись этим аудитом кода. CI #1353/#1354 на момент записи не завершены. PR #15 остаётся draft/open/unmerged.


## 2026-12-23 — GMC LK feature-count experiment: 400 → 128

- По live USB telemetry Fold 7 baseline: GMC wall 25.12 ms, GPU LK 20.693 ms, 400 valid LK pairs; остальные параметры LK оставлены без изменений (WIN=21, WG128, tileMode=3, scalar loads, full 30 iterations).
- В нативном Vulkan GMC изменён лимит materialized feature points с 400 до 128: selected-points buffers, per-frame point count и status string. Candidate ranking остаётся прежним (32768 candidates); shader selection dispatch теперь ровно 128 invocations. Vulkan selection dispatch использует 2 workgroups × 64 lanes.
- Flow ABI сохраняет прежнюю раскладку: 5 float на пару, зарезервированный максимум 400 записей и диагностический хвост с offset 2000 floats. Это предотвращает смещение существующих GPU iteration metrics; в Rust/Kotlin передаются только фактические 128 пар.
- Test Lab synthetic GMC benchmark и test-only Rust CPU reference синхронизированы на 128 точек. WIN=21, pyramid levels, LK iterations, sort mode, workgroup и tile cache не менялись.
- Изменены: Vulkan native GMC, selection shader, synthetic benchmark, Rust test reference и этот журнал. Проверка на Fold 7 ещё не выполнялась; ожидается CI build и затем повторный live USB прогон с записью lkPoints, validLK, gmcWallMs, RANSAC inliers и tracking continuity.
- Это экспериментальная конфигурация, не доказательство улучшения: при недостаточном числе/распределении углов RANSAC может стать менее устойчивым. PR #15 остаётся Draft/open/unmerged; merge не выполнялся.


## Этап 2026-12-23 — live UVC logging и GMC 128

- Текущая рабочая ветка на момент изменения: `feature/testlab-production-parity`; исходный HEAD: `161f960ebafd02dd2f72b14a961448665126d5ae`.
- Конфигурация GPU GMC оставлена на 128 точках; алгоритмический откат к 400 не выполнялся. В live AI event добавляется явная метка `gmc_target_pairs=128`.
- Исправлен разрыв экспорта: Test Lab ZIP теперь включает snapshot существующего `AppFileLogger` в `app-live-logs/`. Перед чтением выполняется flush на том же serial executor логгера; новый logger/benchmark не создаётся.
- Live UVC AI event раз в секунду теперь содержит class-wise counts, число tracked объектов и компактный detection trace (label, track ID, confidence), а также backend diagnostics. Это позволит отличать detector misses от потерь track association по логам.
- Изменения внесены в код через GitHub API. Локальные compile/tests и Android CI ещё не запускались/не подтверждены; Fold 7 runtime validation не выполнялась.


## 2026-12-23 — live baseline закрыт: VisDrone W8A8 + GPU GMC 128

- Источник измерений: предоставленный пользователем агрегированный отчёт Grok по live USB UVC-сессии 11:04–11:09; около 5 минут, примерно 3,800 обработанных кадров, 286 steady-state samples после warm-up. Это агрегат внешнего отчёта, а не повторный разбор сырого ZIP/JSONL в этой записи.
- Контракт, указанный в логе: `model=VisDrone-YOLO26s-W8A8`; FastRPC HTP + P3 + Rust tracker; HTP BURST, VTCM MAX; P3 C=128, grid 128×128; GMC target pairs=128, LK points=128, valid pairs=128; YUYV → Vulkan CHW FP32 → one memcpy → HTP; `nonCpuFullyAccelerated=yes`; failed=0.
- Steady-state latency (ms): frame age p50/p95/max = 19.3/20.4/45; pipeline = 18.8/20.0/36; queue wait = 0.5/0.6/9; GMC wall = 9.3/9.6/11.5; LK = 5.6/5.7/7.8; HTP wall = 7.9/8.4/16; HTP run = 5.4/5.7/12. Decode/P3/tracker typical ≈0.5/0.3/0.6. First-frame GMC cold start ≈443 ms is warm-up and excluded from steady-state.
- Capture/queue: capture ≈30 FPS; ≈3,800 processed frames; replaced 203 of ≈4,000 submitted (≈5%, mainly startup); failed=0, dropped=0, long gaps=0. Replaced is latest-frame queue replacement, not failed processing.
- Thermal/GPU observations in the report: thermal NONE → LIGHT → MODERATE; battery 31.6 → 35.8°C; GPU utilization 16–34%; frequency observations 222/443/1200 MHz. Five-minute thermal result is MODERATE, not SEVERE; this is not a long-duration thermal qualification.
- Tracking observation: car, van, truck, bus and people classes appeared; track IDs showed continuity in the sampled real video. No ground-truth labels were used, so this is not detector recall/precision or tracking-accuracy validation.
- Comparison with prior 400-pair sample (age ≈53 ms, pipeline ≈37 ms, GMC ≈25 ms, LK ≈21 ms, HTP run ≈5.5 ms) is cross-session and not a controlled A/B. It supports the direction of improvement but not a formal speedup claim.
- Decision: keep 128 GMC pairs as current Test Lab live baseline; retain WIN=21 and current network. Do not test 64 pairs or change model/network until hard-scene evidence. Next validation: 1–2 difficult real scenes (fast yaw, low contrast, small/distant people), assess track continuity and recovery/fallback. Product follow-up after that: tap-to-lock follow.
- Status: live W8A8/GMC128 runtime path is evidenced by the supplied report and is the current Test Lab production-candidate baseline; it is not yet a general Production qualification or ground-truth accuracy result. No new device test was run by this repository update.


## 2026-12-23 — CI #1360: исправление контракта Colab notebook

- Android CI run #1360 (`51286256830`) на `main`, commit `e05125de2df7f44f5a20e4d8e66006cc149af64f`, завершился failure на шаге `Test read-only segmentation dataset audit`; до Gradle/Android сборки workflow не дошёл.
- Причина: `test_visdrone_colab_notebook.py` жёстко ожидал ровно 16 ячеек, а актуальный Colab notebook содержит 17. Содержательные проверки Python version, dataset fallback и VisDrone-VID manifest до этого места не сигнализировали об ошибках.
- В `feature/tap-to-lock-target` исправлен тест: структура теперь требует минимум 16 ячеек, допустимые типы `code/markdown` и list-valued source у каждой ячейки. Это сохраняет проверку корректной структуры, не привязывая контракт к случайному точному количеству ячеек.
- Commit исправления теста: `ae4025c405460265601c0f9535f33b636099769a`. Commit восстановления/обновления WORK_LOG: будет указан после записи.
- CI после исправления ещё не запускался/не подтверждён. Android APK build, native compile и устройство не проверены.


## 2026-12-23 — архитектурный аудит: Test Lab и Production разведены в документации

- Проверено состояние `main` и рабочей ветки по GitHub-файлам и коммитам. Перед этим изменением рабочая ветка `feature/tap-to-lock-target` находилась на `0c08133458a94d154571eee4dd9da5621c1cdbb3`; `main` не изменяется.
- Подтверждено: `app/src/main/java/ru/dronegcs/MainActivity.kt` — минимальная Production shell с явным статусом NOT READY. Это текущая архитектурная граница, а не случайно потерянный Test Lab экран.
- Подтверждено: Test Lab владеет диагностическими Activity; `testlab/build.gradle.kts` не подключает старое дерево `app/src/main/java`. Общий CV/runtime находится в отдельных модулях.
- Подтверждено: Test Lab получает общий tracker .so, собираемый Gradle-задачей Production. Это один общий native tracker build; наличие общего .so не доказывает, что Production shell уже вызывает полный live pipeline.
- Подтверждено: Test Lab release использует debug signing config и пока предназначен для контролируемых полевых проверок, не для публичной дистрибуции.
- Исправлен `docs/DRONEGCS_RUNTIME_CONFIGURATION.txt`: документ теперь описывает текущий Test Lab runtime отдельно от Production integration gates. Удалены устаревшие утверждения о текущем COCO/YOLO26n, 400 GMC points и работающем Production UVC Activity; зафиксированы VisDrone-YOLO26s-W8A8, input 1024, output [1,14,21504], P3 C=128 / 128x128, YUYV Test Lab path и GMC top-K=128 / WIN=21.
- Зафиксировано, что Production UVC формат/путь должен быть повторно проверен при интеграции; Test Lab YUYV не является доказательством Production YUYV. Исторический Production NV21 path нельзя переносить в статус текущего работающего pipeline без проверки исходников.
- Отдельный файл roadmap по поиску в доступных GitHub results не найден; актуальные следующие шаги и acceptance gates внесены в runtime document и этот журнал. Исторические TODO выше не удалялись, но их старые Production/runtime статусы не следует считать актуальными.
- Не менялись алгоритм GMC, 128-point selection, WIN=21, модель, Rust tracker или Android source sets. На устройстве и CI после документационных изменений проверки не запускались; этот commit является только документационным.
- Production `main` не менялся; merge не выполнялся.


## 2026-12-23 — PR #16 открыт для повторного CI после исправления #1360

- Создан Draft PR #16: `feature/tap-to-lock-target` → `main`. PR автоматически синхронизируется с последним HEAD рабочей ветки; точный HEAD смотреть в PR.
- PR включает исправление `test_visdrone_colab_notebook.py` (коммит `ae4025c405460265601c0f9535f33b636099769a`) и документационные обновления runtime/WORK_LOG.
- Причина открытия PR: workflow `.github/workflows/android.yml` запускается для `pull_request`, тогда как push trigger ограничен `main`; docs-only commits игнорируются через `paths-ignore`. Поэтому PR нужен, чтобы выполнить CI с исправленным тестом без изменения `main`.
- PR #16 открыт как Draft и не слит. `main` остаётся на `e05125de2df7f44f5a20e4d8e66006cc149af64f`.
- На момент последней проверки GitHub Actions run не появился в доступных результатах, а combined commit status вернул пустой список. CI пока НЕ подтверждён. Не считать исправление проверенным и не утверждать, что Android APK/Gradle/native build прошли.
- Изменения runtime-кода, GMC, 128-point selection, WIN=21, модели и tracker отсутствуют. Fold 7 не проверялся.

## 2026-12-23 — Adaptive sparse CV cadence candidate

User approved decoupling camera/video rate from CV and adaptive reduction of detector/tracker work while tracks remain stable.

Implemented on branch `feature/adaptive-cv-cadence` (not merged):
- Added `AdaptiveCvCadenceController`: search mode samples CV at 20 Hz and YOLO at 10 Hz; after 2 seconds with at least one continuously retained track ID it reduces to 15 Hz CV / 5 Hz YOLO. Losing all reportable tracks immediately restores search cadence and forces YOLO on the next selected CV frame.
- Added a motion-triggered boost: mean valid GPU GMC flow displacement >= 8 px at half resolution restores search cadence for at least 1 second and forces YOLO on the next selected CV frame; flow validity flags are scanned across all 128 sparse records. Threshold is provisional and must be tuned from Fold 7 logs.
- UVC raw YUYV callback gates frame copies before the bounded CV buffer pool. The independent camera preview/display callback is unchanged.
- Added `CadencedDetector` and an optional cadence gate to `LatestFrameProcessor`.
- Split `VisDroneDetector` behavior: GPU GMC and the existing Rust tracker advance on every selected CV frame; HTP YOLO, decode and P3 sampling run only when the detector scheduler says so. Tracker-only updates pass empty detections and preserve source PTS.
- Rust tracker now emits established motion-predicted tracks for up to 350 ms after their last detector observation, with confidence decay. This is necessary because the upstream tracker previously returned no visible hits on empty-detection frames. The existing tracker remains the only tracker.
- JNI output is bounded by the caller-provided arrays.
- Added Kotlin cadence-controller tests (including class-specific loss, forced reacquisition, motion boost and processor gating) and a Rust test for prediction horizon. Updated runtime configuration documentation.

Preserved: VisDrone-YOLO26s-W8A8, GMC top-K=128, WIN=21, HTP FastRPC path, Vulkan GMC, no CPU fallback, no COCO. No Production Activity/source-set changes.

Validation status at log entry:
- No Android build, Gradle tests, Cargo tests, GitHub Actions run, or Fold 7 device test has yet been run for this branch.
- CI must verify Kotlin compilation, Rust compilation/tests, Production/Test Lab APK packaging, and shared tracker packaging.
- Device validation must compare dense vs adaptive cadence on identical recordings; specifically verify class-wise people/car detection, track-ID continuity, reacquisition, GMC motion boost behavior, measured CV FPS vs YOLO FPS, frame age, queue replacements, CPU/GPU/HTP and thermal behavior.
- 60 FPS is a video target only; this implementation intentionally does not promise 60 FPS CV.
- Stable-mode entry is class-aware: every previously represented VisDrone class must retain at least one of its prior track IDs. Loss of a class (for example, people disappearing while cars remain) resets to search cadence and forces YOLO on the next selected CV frame.

CI correction after the initial Rust check:
- Run #1378 compiled the Rust tracker and found one type mismatch in the new prediction output: corners() returns [f64; 4], while JNI Hit.xyxy stores [f32; 4].
- Fixed by explicitly converting each predicted coordinate to f32.
- The same run stopped before Kotlin unit tests and Android/Gradle APK builds. Do not treat those as passed.
- A fresh CI run on the corrected branch head is required; Fold 7 validation remains pending.

Additional diagnostic separation:
- InferenceResult now exposes YOLO candidates independently from Rust-tracked/predicted objects. UVC metrics log per-class YOLO candidate counts/confidences and per-class track IDs separately. This allows a later Fold 7 archive to distinguish detector misses (no person candidate) from tracker association/continuity loss (person candidate present, track absent or ID changed).
- When YOLO produces candidates for a class but the tracker emits no track for that class, cadence also boosts and forces another detector pass. This prevents a stable car track from hiding person candidates that fail association.

CI run #1394 (commit f4ba7e4) reached the Rust tracker tests and failed:
- 26 passed, 1 failed, 5 ignored.
- Existing regression test `test_ultralytics_tracker_follows_appearance_between_two_tracks` expected only the matched track [1], but received [1, 2].
- Root cause: the new motion-prediction output appended stale-but-established unmatched tracks even on frames where YOLO had run and supplied non-empty detections. Prediction is intended only for detector-skipped frames.
- Fix on this branch: emit motion-predicted hits only when the current detector input is empty (`dets.is_empty()`). This preserves the existing detector-frame association behavior while keeping short-gap predictions between YOLO passes.
- Commit: `bb7c9cf076e55419e02fa9aa6290b4f48ca1a143`.
- The failed run stopped at Rust tests; Kotlin tests and Android/Gradle APK builds were not reached. Await CI for the fix; no device validation yet.

## 2026-12-23 — Test Lab: произвольный видеофайл как третий источник (начальная реализация)

- Создана рабочая ветка `feature/testlab-video-file-source` от adaptive CV cadence candidate; `main` не изменялся, merge не выполнялся.
- В `TestCatalog` оставлены только идентификация устройства и аппаратная инвентаризация MediaCodec/Vulkan/HardwareBuffer. Удалены из сборки Test Lab прежние фиксированный intersection tracker benchmark и синтетический GMC camera-motion benchmark; каталог больше не запускает эти тесты.
- `VirtualVideoSource` теперь принимает пользовательский Android content URI через `MediaExtractor.setDataSource(context, uri, null)`, декодирует MediaCodec output в три плоскости YUV_420_888 и выдаёт общий `VideoFrame`. Жёстко заданный URL/размер/SHA intersection video удалён.
- Добавлен Test-Lab-only `VideoFileAiTestActivity`: системный `OpenDocument` picker открывает `video/*`; видео отображается через `VideoView` с синхронными Pause/Resume controls, параллельный MediaCodec decoder подаёт YUV_420_888 кадры в `VisDroneDetector`; подключён существующий `AdaptiveCvCadenceController`: search 20 Hz GMC/tracker + 10 Hz YOLO, stable 15 Hz GMC/tracker + 5 Hz YOLO. Overlay рисует bbox, класс, confidence и track ID с учётом rotation metadata. Кнопка повторно инициализирует текущую W8A8 модель/HTP detector без перезапуска приложения.
- В `VirtualVideoSource` добавлены события открытия/закрытия источника, codec/MIME, разрешение, rotation, FPS/duration, PTS, число декодированных кадров и среднее время копирования YUV-плоскостей. В `TestLabActivity` добавлен собственный video/* picker, чтобы системная телеметрия продолжала собираться в фоне во время просмотра файла. Каждая выбранная CV/GMC/tracker итерация логируется с признаком запуска YOLO, режимом adaptive cadence, motion magnitude, классами YOLO candidates/tracks и полными backend diagnostics. События идут через существующий `AppFileLogger`, поэтому попадают в его rotating live logs и далее в тот же `DroneGCS-TestLab-*.zip`; отдельный архив не создаётся. `telemetry.jsonl` дополнен manufacturer/model/device/hardware/board, Android/API, ABI, CPU cores, app version и Git SHA, а также продолжает содержать timestamped CPU/GPU/HTP/RAM/temperature/battery/thermal и RootCore telemetry.
- Ограничения текущего промежуточного состояния: видео отображается отдельным `VideoView`, а AI использует отдельный MediaCodec decode экземпляр; синхронизация overlay с playback ещё не откалибрована. AI уже использует `AdaptiveCvCadenceController`; единый общий source abstraction для USB/phone/file ещё не завершён; segmentation masks/free-space не реализованы. Это не следует считать завершённой общей архитектурой трёх источников.
- Ветка ещё не прошла CI: Kotlin compile/unit tests, Rust tests, Production/Test Lab APK packaging пока не подтверждены. Физическая проверка на Galaxy Z Fold 7 не выполнялась. Не заявлять работоспособность на устройстве до проверки.
- Production source sets и `main` не менялись.

## 2026-12-23 — исправление первой Kotlin-сборки video-file source

- GitHub Actions run #1412 на commit `d9d8319` прошёл Python validation, подготовку модели/SDK и AI core/preprocess/YOLO unit tests, но остановился на `:testlab:compileReleaseKotlin`.
- Ошибки были локализованы в `VideoFileAiTestActivity.kt`: имя `overlay` внутри `FrameLayout.apply` разрешалось как Android `ViewGroup.overlay`, из-за чего `addView` получал не View; отдельный блок после `runOnUiThread` Kotlin интерпретировал как trailing lambda.
- Исправлено явное обращение к полю Activity через `this@VideoFileAiTestActivity.overlay`; лишний блок вокруг per-frame logger вызова убран.
- Commit с исправлением: `3ff9af49210727164db34f06a2a1af3fac847c0e`.
- Повторная Android CI сборка для нового HEAD ещё не подтверждена. Не считать APK собранными; физическая проверка Fold 7 также не выполнялась.

## 2026-12-23 — общий экран камеры телефона и видеофайла (этап 1)

**Implemented**
- Выбор видеофайла из Test Lab теперь открывает CameraAiTestActivity с исходным content URI; отдельный VideoFileAiTestActivity удалён из AndroidManifest и из исходников.
- В CameraAiTestActivity добавлен VideoView в тот же preview-контейнер, поверх которого остаётся существующий DetectionOverlayView и та же панель диагностики. При выборе файла PreviewView скрывается; при выборе камеры телефона используется прежний CameraX Preview.
- В заголовке панели добавлен переключатель «Видеофайл / Камера». При смене источника текущий LatestFrameProcessor закрывается через closeAsync до запуска нового экземпляра, чтобы не перекрывать HTP sessions.
- Инициализация VisDroneDetector и LatestFrameProcessor вынесена в общий createAiProcessor(). И телефонная камера, и файл подают VideoFrame в один и тот же экземпляр LatestFrameProcessor; для file mode отдельный HTP detector не создаётся.
- Общий AdaptiveCvCadenceController управляет отбором CV-кадров и запуском YOLO: search 20/10 Hz, stable 15/5 Hz, class-aware reacquisition и motion boost. Камера и файл используют одинаковые cadence gates.
- Файл декодируется VirtualVideoSource в YUV_420_888; кадры подаются по PTS, устаревшие более чем на 250 ms кадры отбрасываются. Воспроизведение и AI пока используют отдельные decoder instances, но overlay, диагностика и AI processor принадлежат одному экрану.
- Логирование выбора/декодирования файла, cadence, счётчиков очереди и ошибок идёт через существующий AppFileLogger; отдельный ZIP/exporter не добавлялся.

**Ограничения / следующий этап**
- USB/UVC пока остаётся в UvcCaptureActivity/UvcCaptureFragment со своим UI и LatestFrameProcessor. Полное объединение всех трёх источников ещё НЕ реализовано. Следующий этап — встроить UVC lifecycle/preview в общий экран и свести его на тот же AI processor, не ломая AUSBC permission/reconnect/format handling.
- Синхронизация второго file decoder с VideoView через PTS — предварительная; точность overlay, seek/pause/resume и codec/resource contention требуют CI и физической проверки.
- Не проверено на Galaxy Z Fold 7. Не заявлять, что файл/камера или UVC прошли device validation.

**Validation status**
- Implemented: код этапа 1 записан в feature/testlab-video-file-source; main не менялся, PR #18 остаётся Draft.
- CI passed: НЕТ подтверждённого CI run для нового HEAD.
- Physical device verified: НЕТ.


## 2026-12-23 — исправление CI #1423: общий экран камеры/видеофайла

- GitHub Actions run #1423 (51389073327) на HEAD d6878c4985972f8444b461d8296cb62284a7ba1f завершился ошибкой :testlab:compileReleaseKotlin. Подготовка SDK/модели и AI core/preprocess/YOLO unit tests прошли.
- Ошибка 1: top-level DetectionOverlayView обращался к selectedVideoUri, который является полем CameraAiTestActivity и недоступен из этого класса. Исправлено явным свойством fitCenter, которое устанавливает Activity; overlay больше не зависит от внутреннего состояния Activity.
- Ошибка 2: legacy TestLabActivity.onActivityResult всё ещё запускал удалённый VideoFileAiTestActivity. Переключён на CameraAiTestActivity с тем же URI и grant flag.
- Implemented: оба compile blocker исправлены в feature branch; main не менялся, PR #18 остаётся Draft.
- CI passed: исправление ещё не проверено новым GitHub Actions run.
- Physical device verified: НЕТ; Galaxy Z Fold 7 не тестировался.



## 2026-12-23 — исправление воспроизведения видео и отображения YOLO

- По диагностике пользователя: первый результат имел queueWait≈4517 ms, captureToResult≈5203 ms, GMC wall≈662 ms, HTP≈20 ms; YOLO вернул 59 tracker candidates, но tracker output был пустым. PTS видео не является системным monotonic timestamp, поэтому Frame age ранее отображался NaN.
- Видеофайл теперь не запускает ни VideoView, ни YUV decode/pacing до callback PASS от инициализации VisDrone/Vulkan/HTP; это исключает накопление/замену кадров во время нескольких секунд старта HTP.
- Overlay теперь показывает YOLO candidate boxes, когда detector выполнился, но tracker ещё не выдал подтверждённые tracks. Диагностика отдельно показывает Tracks и YOLO boxes.
- Для VIDEO_PTS Frame age считается от времени получения декодированного кадра до результата; дополнительно показывается queue wait. Сравнение PTS с SystemClock не используется.
- Adaptive cadence теперь принимает первый кадр с PTS=0 вместо его отбрасывания.
- При изменении ориентации/позы Fold в file mode запрашивается повторный layout VideoView и overlay; камера продолжает использовать прежнюю CameraX rotation ветку.
- **Implemented:** изменения внесены в PR #18 feature branch. main не менялся, PR остаётся Draft.
- **CI passed:** ещё не проверено новым run.
- **Physical device verified:** только пользовательский тест выявил проблему; исправление на Fold 7 ещё не проверено.


## 2026-12-23 — video-file YUV input diagnostics (phase 1)

**Implemented on `feature/testlab-video-file-source`**
- Added bounded, deterministic Y/U/V plane probes in `VirtualVideoSource` for the first three decoded frames and then every 30 frames. Each probe records direct-buffer status, capacity, sampled min/max/mean/standard deviation and FNV-style sample hash, together with frame index, PTS, dimensions and average plane-copy time. Sampling is bounded to at most 2048 bytes per plane and does not scan or copy the complete frame a second time.
- Added exact YUV420 input-contract fields to VisDrone inference diagnostics: direct-buffer flags, positions, limits, row/pixel strides, selected crop origin/size, rotation, PTS and monotonic receive timestamp. These values accompany the native Vulkan/HTP report in the existing per-frame diagnostics and therefore flow through the existing Test Lab logger/ZIP.
- This is intended to distinguish bad/empty/repeated MediaCodec planes from incorrect crop/stride/offset arguments at the Kotlin-to-native Vulkan boundary. It does not yet prove the post-Vulkan CHW FP32 tensor contents; that requires native-side instrumentation immediately after Vulkan readback and before the FastRPC copy.

**Validation**
- Implemented: yes; commits `8c1da1b` and `24676d4` on PR #18 branch.
- CI passed: not yet checked for these commits.
- Physical device verified: no; Fold 7 test still required.
- `main` unchanged; PR #18 remains Draft and unmerged. GMC selection remains 128.


### Video-file diagnostics — post-Vulkan tensor proof

- Added native-side bounded sampling immediately after `runVulkanYuv420ToTensor()` and before the FastRPC input copy. The HTP report now includes CHW FP32 sample count, min/max/mean/stddev, deterministic hash and `valid=yes/no`.
- The probe fails the YUV420 HTP path if the mapped CHW tensor is missing or contains no finite samples. The validity flag additionally checks finite sample coverage, normalized range tolerance and non-zero variance; this is diagnostic evidence, not a substitute for visual reference comparison.
- Probe reads at most 2048 evenly spaced float values, avoiding a full extra tensor pass.
- This completes the main boundary evidence: MediaCodec Y/U/V plane probes → exact JNI input positions/limits/strides/crop → native Vulkan CHW readback probe → existing FastRPC stage timings and HTP output.
- CI and Fold 7 validation remain pending; `main` unchanged, PR #18 Draft/unmerged, GMC top-K remains 128.


### CI 1430 correction
- CI 1430 exposed two native compile errors: the CHW probe had been inserted into the legacy NV21 function rather than the YUV420 HTP function, and the mapped output is `void*`.
- Moved the probe into `runReducedCopyYuv420Htp()`, immediately after successful Vulkan YUV420 preprocessing and before FastRPC input copy; added an explicit `const float*` cast for the mapped CHW buffer.
- The legacy NV21 path no longer contains or references the diagnostic probe.
- Implemented: yes (`2a1472b`); CI passed: pending; physical Fold 7 verification: pending. Main unchanged; PR #18 remains unmerged; GMC top-K remains 128.


### CI 1431 correction — Kotlin YUV crop diagnostics
- CI 1431 failed in `VisDroneDetector.kt:375`: the diagnostic string invoked `SourcePixelCrop.width` and `height` as functions, although they are integer properties. This was the only reported Kotlin compilation error; the preceding AI core/preprocess/YOLO unit-test step completed successfully.
- Replaced `crop.width()` / `crop.height()` with the property accesses `crop.width` / `crop.height` in the YUV input diagnostic.
- Implemented: yes, commit `5721fbc` on `feature/testlab-video-file-source`. CI passed: pending a new Actions run. Physical Fold 7 verification: pending. `main` unchanged; PR #18 remains Draft/unmerged; GMC top-K remains 128.

## 2026-12-23 — расширение диагностики CV/GMC/video (PR #18)

Implemented:
- Исправлено форматирование capture_ai_metrics: .format() ранее применялся только к последнему фрагменту конкатенации, оставляя первые placeholders буквальными.
- Добавлено событие cv_frame_result на каждый завершённый CV update: source, sequence, PTS и monotonic timestamps, решение запуска YOLO, размеры/rotation, frame age, queue wait, все YOLO candidate boxes, tracker boxes/IDs, class history и полный backend stage report. Используется тот же AppFileLogger и существующий ZIP.
- Video probe теперь пишет реальный Media.Image.cropRect, row/pixel strides всех плоскостей и delta PTS.
- GMC native report сообщает причину пропуска LK: no_previous_frame, no_previous_points, pyramid_level_count_changed, pyramid_dimensions_changed или flow_output_missing; также пишет previous point count и current selected points.

Validation: implemented on feature branch; CI pending; Fold 7 verification pending. main unchanged; PR #18 remains Draft/unmerged; GMC top-K=128, WIN=21 and W8A8 unchanged.
### Дополнение — host-side GMC timings, video demux accounting и сохранность логов

- Native GMC теперь отдельно измеряет host-side input copy/flush, descriptor update, command-buffer recording, submit+fence wait, query readback и total wall time. GPU timestamp stages остаются отдельно. Это позволит локализовать большой gmcWallMs при коротком GPU compute времени.
- GMC отчёт содержит LK skip reason, previous point count и current selected point count; selected count выводится как значение, не как адрес указателя.
- Video source считает compressed extractor samples/bytes, first/last input PTS, last decoded output PTS и EOS flags. Это позволит сопоставить реальный диапазон demux/decode с заявленной duration из MediaFormat.
- Увеличен rotating AppFileLogger ring: 4 файла по 8 MiB (32 MiB суммарно), все файлы по-прежнему включаются в тот же Test Lab ZIP и публикуются в Download/DroneGCS.
- Validation: CI run for the initial diagnostics commit is running; subsequent native/video/logger commits require the latest-head run. No physical Fold 7 verification yet.
- Дополнительно добавлены счётчики capture/acquired/submitted/replaced/rejected в per-frame trace и отдельное событие cv_overlay_applied после фактического применения результата на UI thread. Теперь можно отличить: кадр не дошёл до CV, результат не сформирован, или результат сформирован, но overlay не применён.
- Расширенный AppFileLogger ring: 4×8 MiB; при экспорте все rotating logs остаются в app-live-logs внутри того же ZIP.
- Исправлен lifetime в диагностике MediaCodec: cropRect и plane strides теперь копируются в локальные значения до image.use/releaseOutputBuffer; логирование не обращается к уже освобождённому Image.

- Host-side GMC timing further split into buffer allocation/ensure, luma copy+flush, descriptor update, pre-command fence/reset synchronization, command recording, submit+fence wait and query readback. This avoids mislabelling allocation or prior-fence stalls as GPU compute.


## 2026-12-24 — достоверная диагностика фактических UVC/CV/YOLO частот

**Implemented on `feature/testlab-video-file-source`**
- Исправлено неверное позиционное форматирование `uvc_ai_metrics`: значения detector average FPS, frame age и GMC motion больше не подставляются в чужие поля. Строка теперь собирается из именованных величин.
- Cadence UVC теперь использует монотонное время прихода callback (`elapsedRealtimeNanos`) как timestamp CV-кадра. AUSBC timestamp сохраняется отдельно для диагностики и проверяется на нулевые и немонотонные значения; cadence больше не зависит от неизвестной clock domain UVC-библиотеки.
- Добавлены независимые счётчики входящих UVC callbacks, CV gate accepted/rejected, отказов буферного пула, фактически submitted frames, завершённых CV updates, YOLO gate requested/skipped и завершённых YOLO inference.
- Добавлены rolling rates за измерительное окно, lifetime YOLO average, totals, processor replaced/failed/dropped и timestamp anomaly counters. Частоты отбора, отправки, завершения и реального YOLO больше не смешиваются.
- Логируется snapshot cadence controller: текущие интервалы CV/YOLO, stable/search, forced-next-detector и остаток motion boost. UI показывает rolling rates и независимые счётчики.
- Все данные идут через существующий AppFileLogger в тот же диагностический ZIP; отдельный экспорт не добавлен.

**Validation**
- Implemented: изменения внесены в PR #18 feature branch; `main` не менялся, PR #18 остаётся Draft.
- CI passed: не проверено новым Actions run.
- Physical device verified: нет; требуется новый ZIP с Fold 7.


## 2026-12-24 — экспорт диагностического ZIP с главного экрана

**Implemented**
- На главном экране Test Lab добавлена кнопка «Скопировать логи в ZIP». Она вызывает тот же `TestLabArchiveExporter`, сохраняет архив `DroneGCS-TestLab-*.zip` в `Downloads/DroneGCS` и включает текущие rotating AppFileLogger logs через существующий `writeArchiveEntries`.
- Для экспорта с главного экрана используется тот же формат ZIP и те же файлы сессии/телеметрии/CSV, если они уже существуют; отдельный logger и отдельный формат архива не создаются.
- Кнопка блокируется на время фонового экспорта; пользователю показывается результат или ошибка.

**Validation**
- Implemented: изменения внесены в `feature/testlab-video-file-source`; `main` не менялся, PR #18 остаётся Draft.
- CI passed: ожидает новый GitHub Actions run.
- Physical device verified: нет.
- TFT/TFLite refresh button: в текущем дереве PR #18 не найдено соответствующей кнопки или строки; требуется точное название/экран, чтобы удалить именно нужный элемент, не затронув USB refresh.


## 2026-12-24 — единый AI pipeline для CameraX, UVC и видеофайла

**Implemented**
- Добавлен `SharedAiPipeline` в `ai-core`: он централизует `LatestFrameProcessor`, `AdaptiveCvCadenceController`, detector cadence, обновление состояния треков и lifecycle закрытия backend. Источник передаёт только `VideoFrame` и callback решения gate.
- Phone CameraX, USB/UVC и MediaCodec video-file теперь используют один и тот же класс AI pipeline. Убраны раздельные вызовы `onTrackingResult` и раздельная настройка detector gate из source activities; UVC сохраняет свои счётчики фактических YOLO gate decisions через общий callback.
- Все три источника применяют один и тот же `shouldAcceptFrame(timestampNs)` перед передачей кадра в общий worker. CameraX закрывает отклонённый ImageProxy до создания VideoFrame; UVC отклоняет кадр до копирования в свой ограниченный YUYV buffer pool.
- Video-file source теперь вызывает общий frame gate сразу после получения PTS и до `getOutputImage()` / YUV plane copy. MediaCodec продолжает получать и освобождать все output buffers для непрерывного декодирования, но YUV плоскости копируются только для cadence-selected кадров.
- `VideoFrame` остаётся единым source-independent контрактом с явным владением буфером через `close()`; YUYV и YUV_420_888 сохраняют свои прямые backend paths. Формат не переводится в Bitmap/NV21/RGB.

**Оставшиеся границы**
- USB/UVC preview и lifecycle пока остаются в отдельном AUSBC Fragment/Activity; общий именно AI processing path, не единый экран. Следующий отдельный этап — объединить presentation/lifecycle, не ломая USB permission, reconnect, AUSBC и CameraX lifecycle.
- Принятые MediaCodec YUV кадры пока всё ещё копируются в direct buffers; это безопасно для текущего асинхронного processor lifetime. Ненужные кадры больше не копируются. Zero-copy удержание MediaCodec Image потребует отдельного ref-count/decoder-close протокола и пока не включено.
- Video-file playback и AI по-прежнему используют два декодера (VideoView + MediaCodec); это не менялось.

**Validation**
- Implemented: изменения на `feature/testlab-video-file-source`; `main` не менялся, PR #18 остаётся Draft/unmerged.
- CI passed: pending для HEAD после унификации.
- Physical device verified: нет; Fold 7 ещё не проверен на этом изменении.


## 2026-12-24 — Unified Test Lab capture screen (implementation in progress)

- **Implemented in PR #18:** UVC session/permission/reconnect/format-negotiation host logic is now in `UvcCaptureHostActivity`, a base class of `CameraAiTestActivity`; the standalone `UvcCaptureActivity` screen is removed. USB entry from Test Lab routes to the shared capture Activity. The shared capture layout owns the UVC fragment container and shows USB permission/retry status in a source-specific bottom overlay; the UVC fragment's detailed diagnostics panel and its model/copy controls are not yet consolidated into the shared diagnostics panel. Phone Camera and Video File remain in the same capture Activity; source changes restart that same screen with a source-mode extra so the previous AI pipeline can close before the new source starts.
- **CI-passed:** pending; no build result is claimed.
- **Physical-device-verified:** pending; no Fold 7 USB validation is claimed.
- **Follow-up required:** consolidate the UVC fragment's detailed USB metrics and model/copy controls into the shared diagnostics panel; verify Phone/USB/Video switching, permission/reconnect and format retry on device.


## 2026-12-24 — Fix CI Kotlin failure after USB host move

- **CI failure diagnosed:** Android CI run `51447651745` failed in `:testlab:compileReleaseKotlin` at `UvcCaptureHostActivity.kt:754`; the moved legacy packed-NV21 callback called a non-existent `SharedAiPipeline.submit` method.
- **Correction implemented in PR #18:** removed the obsolete packed-NV21-to-AI callback. USB AI remains on the raw YUYV GPU preprocessing path; no NV21 AI fallback is introduced.
- **CI-passed:** pending rerun for commit `823cdc1d06fa2a7c6f3943392724741dbebf8245`.
- **Physical-device-verified:** pending.

## 2026-12-24 — Per-result track history CSV

Implemented on `feature/testlab-video-file-source` (PR #18, Draft; not merged):
- Added `track-history.csv` to the existing Test Lab diagnostic ZIP when AppFileLogger recording is enabled.
- Captures every completed AI result from phone camera, selected video file, and USB/UVC: source, sequence, source-frame timestamp, received/inference timestamps, detector-executed flag, frame dimensions, track ID, source/canonical class, label, confidence, pixel and normalized box coordinates, and source-class history.
- Emits a frame-marker row when a result contains no detections, so gaps can be distinguished from absent samples.
- CSV writes are serialized on the existing AppFileLogger executor; archive export waits for the same logger queue before copying the CSV. No new logger, ZIP, or export workflow was introduced.
- Per-screen history is reset when the unified capture screen is created. CSV growth is bounded at 64 MiB.
- No changes to CV/YOLO cadence, GMC point count, tracker association, model, or Production source sets.

Validation status:
- Implemented in code: commit `1c77a08845b25ed5ba03c952e6f993f8746cc8bc`.
- CI: pending; no workflow run or combined status is visible yet for this commit.
- Physical-device verification: not yet performed for CSV creation/content/archive inclusion.
- PR #18 remains Draft and unmerged; `main` unchanged.



## 2026-12-24 — compact category icons and cadence/GMC diagnostics

Implemented on `feature/testlab-video-file-source` (PR #18):
- Detection overlay draws a compact canonical-category pictogram plus track ID instead of the full source-class label and confidence. Category icons represent person, light vehicle, and road vehicle; source class names and confidence remain in diagnostics.
- The existing canonical mapping already groups VisDrone `pedestrian` and `people` into `PERSON`; source taxonomy and model labels are unchanged.
- Adaptive cadence counts detector runs, interval skips, and forced runs; diagnostics include the last detector decision and the latest reason tracking returned to search/reacquisition mode. These values are attached to each inference result and flow into the existing live logs/ZIP.
- GMC diagnostics independently count valid flags in the 128 output slots, finite flow pairs, and non-zero flow pairs, alongside the native returned pair count. This distinguishes the native return count from the number of populated/usable output records.
- Preserved model, HTP/Vulkan path, 128-point GMC configuration, tracker association and cadence thresholds. No Production source-set changes.

Validation:
- Implemented: yes, in PR #18.
- CI passed: pending a new GitHub Actions run for this commit.
- Physical-device verified: no; requires a new Test Lab APK and repeat of the same intersection clip.


## 2026-12-24 — canonical-class continuity and transient-miss grace

**Implemented on `feature/testlab-video-file-source` (PR #18, Draft)**
- Shared AI cadence now groups active tracks and YOLO candidates by `canonicalClassId ?: classId`. VisDrone source labels remain unchanged in detections/history; only cadence continuity uses canonical association classes. This prevents source-taxonomy flicker (including pedestrian/people) from being interpreted as loss of an entire class.
- Adaptive continuity now tolerates one consecutive result update where a previously represented class/track identity is absent. The prior identity snapshot is retained during that grace update; if the next result restores continuity, stable cadence continues without an unnecessary detector force.
- Persistent loss on the second consecutive result forces detector reacquisition and restarts the stability window. Loss of all active tracks, a YOLO candidate without an associated track, and strong GMC motion retain their immediate reacquisition behavior.
- Added unit tests for transient class loss, persistent class loss, and ID replacement with the grace window. Added the current miss streak to cadence diagnostics.
- Model, HTP/Vulkan backend, GMC top-K=128, GMC thresholds, and Rust tracker association are unchanged. Production source sets are untouched.

**Validation**
- Implemented: source and tests updated on PR #18 branch.
- CI passed: pending a new Actions run for the resulting head.
- Physical-device verified: no; repeat the intersection clip on Fold 7 and compare forced YOLO rate.
- `main` unchanged; PR #18 remains Draft and unmerged.

## 2026-12-24 — CI #1476 test correction

- CI #1476 reached Kotlin compilation and ran 25 AI-core unit tests; one assertion failed in `replacementOfAllTrackIdsRestartsStabilityWindow`.
- Root cause was the test timeline, not production logic: it expected stable tracking at 3.0 s even though the previous stable window began at 1.0 s and the configured 2.0 s threshold had not yet elapsed at 2.9 s. The first ID replacement at 3.0 s therefore correctly entered grace while tracking was still unstable.
- Corrected the test to establish stable tracking at 3.0 s first, then replace the ID at 3.1 s (one-result grace), verify persistent replacement resets stability at 3.2 s, and verify stability is regained after the full 2.0 s window at 5.2 s.
- Implemented: test correction committed as `df1a628` on `feature/testlab-video-file-source`.
- CI passed: pending a new Actions run for the corrected head.
- Physical-device verified: no. `main` unchanged; PR #18 remains Draft and unmerged.


## 2026-12-24 — stop detector forcing on unmatched pre-association candidates

**Implemented on `feature/testlab-video-file-source` (PR #18, Draft)**
- Removed the immediate reacquisition trigger for a YOLO candidate class that has no active Rust track. `yoloCandidates` are emitted before Rust association, so unmatched boxes can be duplicates, low-quality detections, or background objects; they are not sufficient evidence that an existing track was lost.
- Kept the unmatched-candidate signal as telemetry: `untracked_yolo_candidate_classes` reports the number of candidate classes absent from the active track set on the latest detector-executed result.
- Preserved immediate reacquisition when all active tracks disappear, persistent class/track-ID continuity loss after the configured grace result, and GMC motion boost. Detector and tracker intervals, model, HTP/Vulkan path, and GMC 128 configuration are unchanged.
- Updated the cadence unit test to verify that an unmatched candidate does not break stable tracking or force the next detector run, and that the diagnostic count is emitted.

**Validation**
- Implemented: committed to PR #18 feature branch; `main` unchanged, PR #18 remains Draft/unmerged.
- CI passed: pending a new Actions run for the latest head.
- Physical-device verified: no; repeat the same intersection video test on Fold 7 and compare `detector_forced`, `detector_skips`, and actual detector FPS.


## 2026-12-24 — Center video-file playback and remove legacy NV21 AI path

**Implemented on `fix/video-centering-remove-nv21-ai` (not merged)**
- Centered the file VideoView in its FrameLayout using Gravity.CENTER and set a black background. Android's aspect-preserving VideoView measurement can now leave symmetric FIT_CENTER letterboxing rather than pinning the reduced SurfaceView at the top-left.
- Removed the unused UVC NV21 buffer pool and VideoFrame wrapper; UVC AI remains on the direct packed YUYV path.
- Removed NV21 from active source/detector dispatch while retaining the generic `PixelFormat.NV21` + `Yuv420Reader` utility compatibility path (including tests).
- Removed the unused scalar/NEON NV21 translation unit, its CMake inclusion, and the Kotlin/JNI NV21 preprocessing and reduced-copy HTP APIs.
- Removed the NV21 shader read branch and YUV420-to-NV21 output/repack path. The Vulkan shader retains YUYV packed input and three-plane YUV420 input.
- Replaced obsolete COCO/YOLO26n/NV21 architecture documentation with the current VisDrone/YUYV/YUV420/128-point GMC contract.

**Validation**
- Implemented: source changes are on `fix/video-centering-remove-nv21-ai`; final audit pending.
- CI passed: pending; no build result is claimed.
- Physical-device verified: no; video centering and USB/camera/video input paths still require Fold 7 validation.
- main unchanged; no PR merged.

**Audit correction**
- Restored the generic `PixelFormat.NV21` enum member because `Yuv420Reader` still deliberately supports NV21 and its tests exercise that layout. This does not re-enable NV21 on active AI sources or restore the removed NV21 Vulkan/HTP APIs.
- GMC audit: the half-gray shader indexes luma as `y * rowStride + x * pixelStride`; the native YUYV JNI entry passes `pixelStride=2`, and the UVC frame adapter declares `rowStride=width*2, pixelStride=2`. This path is structurally correct; no YUYV chroma contamination is indicated by the inspected code.
- File playback audit: the AI source does pace selected PTS against its own monotonic wall clock and drops frames over 250 ms late. However, that clock starts independently of MediaPlayer/VideoView, so it is not synchronized to the displayed playback clock. A shared MediaCodec decode feeding both display and AI remains the robust fix.


## 2026-12-24 — remove NV21 completely and share one video-file decode

**Implemented on `fix/video-centering-remove-nv21-ai` (PR #21, Draft)**

- Removed `PixelFormat.NV21` from the AI frame contract.
- Removed the NV21 read and validation branches from `Yuv420Reader`; its supported layouts are now YUV_420_888 and packed YUYV.
- Removed NV21-only reader tests and changed the plane-overrun test to exercise the remaining YUV_420_888 contract.
- Updated the architecture and video-input documents so they no longer describe NV21 as a supported DroneGCS frame format.
- Replaced the independent `VideoView` playback decoder with `VideoFileGlView`, a GLES2 renderer that displays the same decoded YUV_420_888 `VideoFrame` instance submitted to the AI pipeline by `VirtualVideoSource`.
- The file is decoded once by the existing MediaCodec source. The frame's Y/U/V planes are shared with the display renderer and Vulkan/HTP preprocessing; the display conversion is performed by a GPU shader. No Bitmap, CPU RGB conversion, NV21 repack, or second display decoder is introduced.
- The GL renderer centers the aspect-preserving image in a black viewport and applies source rotation metadata. Detection overlay remains in the same centered FIT_CENTER view area.

**Validation**
- Implemented: source and documentation edits committed to PR #21.
- CI passed: pending; no build or test result is claimed.
- Physical-device verified: no; renderer orientation, colors, pacing, overlay alignment, and lifecycle need Fold 7 playback validation.
- `main` unchanged; PR #21 remains Draft and unmerged.

## 2026-12-24 — unified Vulkan video and multitasking architecture started

**Branch:** `feature/unified-vulkan-video`, based on PR #21 head `f64a38d52e9f6f2f743a0a3c572dc2640b47b2af`. PR #21 remains Draft/unmerged; `main` unchanged.

### Implemented
- Added `docs/unified-vulkan-video.md` defining one Vulkan presentation/compute backend for file, CameraX and UVC inputs.
- Added roadmap milestones 2A/2B for Vulkan presentation, UVC YUYV + MJPEG retention, CameraX/MediaCodec HardwareBuffer evaluation, shared preprocessing, bounded concurrent workers and multi-task scheduling.
- Explicitly retained MJPEG as a first-class UVC format; hardware JPEG decode is conditional on actual availability and measured benefit.
- Defined independent capture, presentation, detector, GMC/tracker, telemetry and logging work with bounded latest-frame queues. Initial cadence targets remain detector 5–10 Hz and GMC/tracker 15–20 Hz, subject to device measurements.

### Not implemented yet
- No Vulkan Android surface/swapchain or presentation renderer has been added.
- The current video-file renderer in PR #21 is still GLES2; current compute Vulkan runtime is not yet a presentation backend.
- CameraX and UVC capture code has not been rewritten.
- No MJPEG hardware decoder capability has been confirmed on Fold 7.
- No fused display+CHW compute pass, AHardwareBuffer import path or multi-task scheduler has been implemented.

### Validation
- Implemented: architecture and roadmap documentation committed on `feature/unified-vulkan-video`.
- CI passed: not yet run for this branch.
- Physical Galaxy Z Fold 7 verified: no.
- Performance regression status: unknown until implementation and equivalent device benchmarks.

### Next engineering step
Audit Vulkan instance/device extensions, queue families, surface creation, swapchain lifecycle, shader/build pipeline and existing YUYV/YUV420 preprocessing. Then implement the smallest Vulkan presentation proof for file playback before adapting CameraX or UVC. Preserve both UVC formats and current capture paths until the new adapters pass parity and performance tests.

### Vulkan presentation prerequisite audit
- Confirmed in `vulkan_compute_backend.cpp`: current runtime creates a Vulkan 1.0 instance without Android surface extensions and selects a compute-capable queue, preferring compute-only.
- No Android surface/swapchain setup or present-queue support is present in the inspected compute runtime.
- Confirmed in `vulkan_yuv_preprocessor.cpp`: the diagnostic reports whether `VK_ANDROID_external_memory_android_hardware_buffer` is advertised, but the inspected code does not import CameraX/MediaCodec HardwareBuffers into Vulkan images.
- Existing Vulkan preprocessing and CHW path must remain stable while a separate presentation-capable runtime is introduced.
- Audit documented in `docs/unified-vulkan-video.md`. This is source inspection only; no build/CI/device result.

## 2026-12-24 — Android Vulkan surface/swapchain qualification slice

**Branch:** `feature/unified-vulkan-video`.

### Implemented
- Added `VulkanPresentationProbe` Kotlin API accepting an Android `Surface`.
- Added native Android Vulkan qualification path: enables `VK_KHR_surface` + `VK_KHR_android_surface`, creates `VkSurfaceKHR`, finds a graphics queue with present support and `VK_KHR_swapchain`, queries formats/capabilities/FIFO mode, creates and releases a swapchain.
- Added the native source to the existing `dronegcs_yuv_preprocess` library. Existing compute runtime source and JNI contracts were not modified.
- The probe reports capability/creation diagnostics; it does not yet submit rendering commands and is not wired as the active video renderer.

### Not implemented
- No Vulkan draw/compute-to-swapchain rendering loop, image acquisition/presentation, resize/recreate loop or frame pacing yet.
- Existing GLES2 file renderer remains active.
- CameraX/UVC capture paths are unchanged; YUYV and MJPEG handling are not yet modified.
- No MJPEG hardware decoder or CameraX/MediaCodec AHardwareBuffer import has been implemented.
- Multi-task scheduler and bounded worker queues remain roadmap work.

### Validation
- Source changes committed; Android NDK/CMake compilation and CI are pending.
- Runtime Surface/swapchain qualification on Galaxy Z Fold 7 has not been run.
- Performance is unknown; no renderer has been replaced and no regression is claimed.

### Next step
- Run Android build/CI on this branch, fix compile/integration issues, then add a small Vulkan clear/present loop and lifecycle/resize handling before adapting video frames. Do not remove GLES until Vulkan presentation is device-verified and measured.



## 2026-12-24 — Fix stale native compile audit on unified Vulkan branch

**Branch:** `feature/unified-vulkan-video` (PR #22, Draft; `main` unchanged).

- CI run #1543 successfully built the Production and Test Lab Release APKs, then failed in the post-build native compile-command audit.
- The audit still required `nv21_preprocessor.cpp`, although the active native target intentionally no longer includes that translation unit. This stale assertion contradicted the NV21 removal recorded above.
- Updated the audit's required translation units to include the new `vulkan_video_presentation_probe.cpp` and removed the obsolete NV21 requirement. Added an explicit guard that fails if the removed NV21 translation unit reappears in the active compile database.
- Kept the existing Release optimization, dependency optimization and `-fno-fast-math` checks intact.

### Validation
- Implemented: workflow audit updated on this branch.
- CI passed: pending a new Actions run; run #1543 remains failed because it tested the previous workflow revision.
- APK compilation: Production and Test Lab Release APK build steps passed in run #1543, but the complete workflow did not pass.
- Physical Galaxy Z Fold 7 verification: not performed.

## 2026-12-24 — Functional subsystem contracts added to unified architecture roadmap

**Branch:** `feature/unified-vulkan-video` (PR #22, Draft; `main` unchanged).

### Agreed architecture scope

This extends the existing unified Vulkan/video and bounded-concurrency roadmap; it does not create a second worker plan or a separate journal.

**Shared execution infrastructure — do not create one thread per feature**
- Keep a small number of bounded execution domains for capture/presentation, perception workloads, flight/control I/O, and diagnostics/scheduling. Reuse these executors and queues across feature modules.
- Each module exposes an explicit lifecycle, input/output contract, state, cancellation/stop behavior, timestamps, error reporting and diagnostics.
- Use bounded queues, latest-frame replacement where freshness matters, explicit frame/buffer ownership, and no unbounded backlog.
- Functional modules are not synonymous with threads. Segmentation, obstacle assessment and target-following logic must not each spawn their own worker by default.

**Perception Engine**
- Object detection: retain the existing VisDrone YOLO/HTP path and adaptive detector cadence.
- GMC and visual tracking: retain the existing GPU GMC + Rust tracker path and current target-following foundation.
- Segmentation: define a module contract for masks/classes/confidence and frame association; initial implementation state is `NOT_IMPLEMENTED`.
- Obstacle assessment / avoidance perception: define a contract for obstacle regions, free-space/risk estimates and confidence; initial state is `NOT_IMPLEMENTED`. This is perception/advisory only, not autonomous motor control.
- Target following: define target selection, identity continuity, loss/reacquisition and output geometry contracts; integrate the existing tracker rather than creating a duplicate tracking engine.

**Flight Engine**
- MAVLink: preserve and extend the existing transport/session boundary; define typed telemetry, command, heartbeat, link-state and capability interfaces. Do not create a parallel MAVLink stack.
- Navigation: define position, route, waypoint and guidance-state contracts; initial state `NOT_IMPLEMENTED` where no implementation exists.
- Mission Manager: define mission/task lifecycle and state transitions; initial state `NOT_IMPLEMENTED`.
- Flight Guidance: consume perception/navigation outputs and produce bounded guidance requests through the existing ArduPilot/MAVLink boundary. No direct motor control; all actual flight commands remain subject to ArduPilot modes, pilot/RC authority and explicit safety gates.
- Obstacle avoidance remains disabled/advisory until perception quality, command limits, failsafe behavior and physical validation are established.

**Cross-cutting services**
- Source Manager: own source selection/switching across video file, CameraX and UVC without duplicating capture workers.
- Lifecycle/scheduler: coordinate start/stop, overload and thermal-aware cadence across existing execution domains; do not introduce a dedicated thread for every lifecycle or scheduling concern.
- Telemetry/logging: reuse the existing diagnostics and ZIP export pipeline. Do not add a separate logger, archive or export path.

### Implementation status and sequencing

- These functional module contracts are roadmap/interface work only; segmentation, autonomous obstacle avoidance, navigation, mission management and new flight-guidance algorithms are **not implemented** by this journal entry.
- Existing YOLO, GMC/Rust tracking and MAVLink code must be audited and reused before introducing replacements.
- Implement contracts and state reporting first, then connect one subsystem at a time behind explicit capability/status flags. A stub must report `NOT_IMPLEMENTED` / `DISABLED`, never synthetic READY state or fabricated metrics.
- Keep the existing unified Vulkan work in the same roadmap: real Vulkan presentation and shared file/CameraX/UVC input path; preserve YUYV and MJPEG; evaluate hardware decode/AHardwareBuffer import based on actual capability and measurements; bounded capture/presentation/detector/tracker/diagnostics scheduling; remove GLES only as part of the working Vulkan cutover, per the user's latest direction.
- No separate Vulkan test UI or standalone feature-specific worker farm is to be added. Validate using the real video sources and the existing diagnostics/ZIP flow.

### Validation

- Implemented: this entry records the agreed architecture and scope only; no functional module code is claimed.
- CI passed: not applicable to this documentation-only entry unless a workflow is run.
- Physical Galaxy Z Fold 7 verified: no new verification is claimed.
- `main` unchanged; PR #22 remains Draft and unmerged.

## 2026-12-24 — End-to-end unified video, Vulkan and AI frame graph

**Branch:** `feature/unified-vulkan-video` (PR #22 Draft; `main` unchanged).

- Confirmed target architecture: source-specific adapters for MediaCodec video files, CameraX, UVC YUYV and UVC MJPEG feed one normalized, ownership-safe frame contract and bounded frame pool.
- Vulkan is the common GPU backend for source import/upload, YUV conversion, crop/rotation/scaling, AI preprocessing and on-screen presentation. A shared/fused GPU pass may feed display and AI from one source read when measurements justify it; otherwise use separate GPU passes without CPU Bitmap/RGB intermediates.
- Preserve the existing YOLO26 VisDrone W8A8 → FastRPC → HTP contract, adaptive detector scheduling, GMC 128 and Rust tracker. Detection and tracking remain independent of display cadence; tap-to-follow builds on the existing tracker rather than adding a second tracker.
- Reserve functional interfaces for segmentation and obstacle assessment. They remain explicitly `NOT_IMPLEMENTED` / disabled until implemented; obstacle assessment is advisory and does not directly command motors.
- Preserve MAVLink as the existing flight transport boundary; navigation, mission management and flight guidance integrate through typed interfaces and ArduPilot safety gates, not a parallel MAVLink stack.
- Keep a small number of bounded execution domains; functional modules do not each receive a dedicated thread. Reuse diagnostics and the existing ZIP logger.
- Final target removes GLES as a renderer/fallback during the working Vulkan cutover. No separate Vulkan test UI is planned; real video sources and existing diagnostics are the validation path.

**Status distinction**
- Implemented in this commit: architecture documentation and roadmap clarification only.
- Runtime implementation: Vulkan presentation and full source-adapter integration are still pending; this entry does not claim YOLO/tracker changes or a completed unified runtime.
- CI passed: not run for this documentation update.
- Physical Galaxy Z Fold 7 verification: not performed for this architecture update.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Current-source audit for unified Vulkan frame graph
- Confirmed the existing source-independent `VideoFrame` contract, adaptive `SharedAiPipeline`, and latest-frame replacement. The current contract is single-owner and lacks GPU handles, multi-consumer leases, crop/color metadata and source identity; this must be addressed before sharing frames between display and AI.
- Video file: MediaCodec decodes once, but `VirtualVideoSource` copies YUV Image planes into direct buffers before releasing the codec output. The same resulting frame currently reaches GLES2 display and AI.
- CameraX: Preview and ImageAnalysis are separate use cases; PreviewView displays the preview while only ImageAnalysis enters AI. ImageProxy ownership currently ends when the AI worker closes its VideoFrame.
- UVC: MJPEG is requested first and YUYV is the retry. Raw AI callback currently accepts only YUYV; MJPEG stays on the AUSBC preview path. YUYV uses a bounded three-buffer pool.
- Vulkan presentation remains only Surface/swapchain qualification; there is no acquire/draw/present loop. Existing compute Vulkan remains a separate runtime.
- Sequencing: establish multi-consumer frame leases; implement real Vulkan present lifecycle; migrate shared MediaCodec file display first; then CameraX preview+analysis together; then UVC YUYV and decoded MJPEG. Keep capture paths and GLES until each live replacement path is functional; do not claim zero-copy without actual import/sync evidence.
- Implemented: source audit and sequencing recorded in `docs/unified-vulkan-video.md` and this journal only. No runtime code changed in this audit commit.
- CI passed: not run (documentation-only update).
- Physical Galaxy Z Fold 7 verified: no.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Shared frame lifetime primitive

- Implemented `ai-core/SharedVideoFrame.kt`: a reference-counted owner that issues independent `VideoFrame` leases to consumers. Closing the creator prevents further acquisitions; the underlying source frame is closed exactly once after the creator and all issued leases release.
- Added `SharedVideoFrameTest.kt` covering display/AI lifetime overlap, idempotent close, owner shutdown and rejection of late consumers.
- This is the ownership primitive only. Existing MediaCodec, CameraX, UVC and renderer call sites are not yet migrated; no claim of an end-to-end shared Vulkan path is made.
- CI/build: not run in this environment.
- Physical Galaxy Z Fold 7 verification: not performed.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Shared MediaCodec frame dispatch

- Integrated `SharedVideoFrame` into the MediaCodec playback dispatch in `CameraAiTestActivity`: every decoded frame now creates independent display and AI leases; the owner reference is released immediately after dispatch.
- The display lease is transferred to the renderer; the AI lease is transferred only when the existing adaptive cadence accepts the frame. Skipped AI frames no longer interfere with display ownership.
- Updated the current renderer's frame replacement and clear operations to run on its render thread and close the previous lease only after earlier draw work on that thread has completed. This also fixes the previous-frame lease leak.
- This is a safe shared-ownership integration on the existing temporary GLES renderer. It is not the final renderer; GLES removal remains blocked on a functioning Vulkan YUV presentation path.
- CI/build: not run in this environment.
- Physical Galaxy Z Fold 7 verification: not performed.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Решение: единый Vulkan video path без GLES промежуточного этапа

- Пользователь подтвердил: GLES можно удалить до первого device test; проверка на Galaxy Z Fold 7 начнётся только после перевода всех источников на единый Vulkan path.
- Обязательные источники: MediaCodec/video file, CameraX, UVC YUYV и UVC MJPEG. MJPEG декодируется в общий кадр; каждый источник подключается тонким адаптером без отдельного renderer/preview pipeline.
- Общий кадр должен иметь единое владение и lifetime для display и AI; не создавать отдельные копии/конвейеры только ради отображения.
- GLES/GLSurfaceView и CameraX PreviewView не сохраняются как fallback. Их удаление выполняется в рамках полной миграции источников, до device validation.
- Предыдущая запись о сохранении GLES до функционального Vulkan пути заменена этим решением пользователя.
- Статус реализации на момент записи: Vulkan presentation probe всё ещё только создаёт Surface/swapchain; render/acquire/present loop и YUV upload отсутствуют. Все четыре источника ещё не подключены к Vulkan presentation.
- CI/build: не запускались для этого решения.
- Физическая проверка Galaxy Z Fold 7: отложена до завершения миграции всех четырёх источников.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Удаление GLES renderer и CameraX Preview

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Implemented
- Удалён `VideoFileGlView`: приложение больше не содержит собственного `GLSurfaceView`/GLES2 renderer для MediaCodec playback.
- Из `CameraAiTestActivity` удалены `PreviewView`, CameraX `Preview` use case и связанный detection overlay. CameraX продолжает захват через единственный `ImageAnalysis` use case; YUV кадры по-прежнему поступают в существующий AI pipeline.
- Camera2 capture metadata callback и запрос AE FPS перенесены на конфигурацию `ImageAnalysis`; отдельная Preview session больше не создаётся.
- MediaCodec file source продолжает paced decode, но больше не создаёт display lease и передаёт кадр только AI при принятии cadence; пропущенный кадр закрывается.
- Удалена зависимость `androidx.camera:camera-view` из Test Lab.
- Отображение для CameraX и video file временно отключено намеренно. Это не Vulkan renderer и не завершённый общий видеотракт.

### Остаток миграции
- UVC в `UvcCaptureHostActivity` пока использует AUSBC `RenderMode.NORMAL` с `AspectRatioTextureView`; это не GLES/OpenGL render mode, но отдельное UVC preview surface ещё не объединено с общим Vulkan frame path.
- Vulkan presentation пока остаётся qualification probe: полноценного acquire/draw/present loop и подключения всех четырёх источников ещё нет.
- `SharedVideoFrame` primitive сохранён для последующего общего владения кадром; текущие display call sites удалены.

### Validation
- Implemented: изменения исходников и Gradle dependency записаны в этой ветке.
- CI/build: не запускались после этих изменений; успешная сборка не заявляется.
- Physical Galaxy Z Fold 7 verification: не выполнялась и остаётся отложенной до полной миграции всех источников.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Единая точка fan-out для источников видео

**Branch:** feature/unified-vulkan-video, PR #22 Draft; main unchanged.

### Implemented
- Добавлен ai-core/VideoFrameRouter.kt: один принятый source frame получает независимые reference-counted leases для каждого подписчика; исходный кадр закрывается после освобождения всех leases. Router не создаёт собственных потоков или неограниченных очередей.
- Добавлены unit tests для двух потребителей, независимого lifetime, отказа потребителя, закрытия без подписчиков и unsubscribe.
- CameraX ImageAnalysis, MediaCodec video-file source и UVC raw YUYV теперь передают принятые кадры через один и тот же router перед SharedAiPipeline. Существующие cadence gates и bounded latest-frame AI worker сохранены.
- AUSBC UVC preview surface и detection overlay удалены. getCameraView() и getCameraViewContainer() возвращают null для offscreen capture; AspectRatioTextureView, IPreviewDataCallBack/NV21 callback и отдельный preview overlay больше не используются.
- Добавлена явная диагностика неизвестного raw UVC pixel format; неизвестные форматы не маскируются под YUYV и не отправляются в AI.

### Не завершено
- Router — это общий ownership/fan-out слой, а не Vulkan renderer. Ни один subscriber ещё не выполняет Vulkan presentation.
- UVC YUYV подключён. UVC MJPEG пока не подключён: текущий доступный raw callback не подтверждён как источник сжатых JPEG access units; старый NV21 preview callback удалён и как AI fallback не возвращён. При неподдерживаемом raw format приложение пишет NOT_IMPLEMENTED.
- MediaCodec и CameraX уже используют общий router, но Vulkan image import/upload и общий GPU frame handle ещё не реализованы.
- UVC offscreen capture остаётся на AUSBC capture engine; полный переход с AUSBC на собственный UVC transport/native source adapter не завершён.

### Validation
- Implemented: router, unit tests и подключения CameraX/file/UVC YUYV внесены в ветку.
- CI/build: Android CI для актуальной серии изменений ещё выполняется/ожидает; успешная сборка и прохождение unit tests пока не подтверждены.
- Physical Galaxy Z Fold 7 verification: не выполнялась по согласованному условию — только после полной миграции всех источников.
- PR #22 остаётся Draft/unmerged; main не изменён.


## 2026-12-24 — Fix UVC AI report compile failure

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

- CI run #1566 (`51653528203`), HEAD `706ca1c01d711456edae4bf73e49e3371238ed45`: AI core, preprocessing and YOLO unit-test step passed; Release APK build failed at `:testlab:compileReleaseKotlin`.
- Exact compiler errors in `UvcCaptureHostActivity.kt:1150`: an accidental concatenation assigned `latestAiReport` and then referenced an undeclared `overlayState`, producing unresolved-reference and syntax errors.
- Fixed the UI result callback to assign `latestAiReport = text` and then update `aiStatsText.text` once. No overlay state is fabricated or appended.
- Fix committed as `112ec3ae5254f51b1b0ba222a1c3c1c58cd8336f`.

### Validation
- Implemented: Kotlin source fix committed.
- CI: run #1566 remains failed for the previous commit; a fresh run for this fix is required. No successful APK build is claimed yet.
- Physical Galaxy Z Fold 7 verification: not performed; remains deferred until all video sources use the unified Vulkan path.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Синхронизация рамки с текущим видеокадром

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Принятое поведение
- YOLO выдаёт новые детекции с адаптивной частотой; его результат всегда привязан к capture timestamp и идентификатору исходного кадра.
- GMC и существующий Rust tracker сопровождают цель между детекциями; частота сопровождения не привязана к частоте отображения и не должна блокировать presentation.
- Перед отрисовкой рамка должна быть приведена к timestamp отображаемого кадра: использовать актуальное состояние трекера/промежуточные tracking updates и ограниченную по времени motion prediction, а не безусловно рисовать координаты из последнего завершившегося YOLO кадра.
- Vulkan presentation композитит рамку с текущим видеокадром. При превышении допустимого возраста результата, потере трека или низкой уверенности stale overlay скрывается; рамка не должна зависать на старой позиции.
- Результаты AI с более старым timestamp не могут перезаписывать более новое состояние цели. Координаты и transform должны учитывать crop, rotation и отображаемую геометрию.
- Метрики должны отдельно фиксировать capture→AI-result age и capture→presentation latency, а также возраст overlay в момент показа.

### Статус
- Принято пользователем как целевое поведение архитектуры.
- Реализация timestamp-aware tracker state, prediction и Vulkan overlay ещё не заявляется; требуется аудит текущего tracker output/API перед изменениями кода.
- CI: не запускался для этой записи.
- Физическая проверка Galaxy Z Fold 7: не выполнялась; по согласованному условию отложена до готовности всех четырёх источников на Vulkan.
- PR #22 остаётся Draft/unmerged; `main` не изменён.

### 2026-12-24 — Подготовка общего Vulkan runtime к presentation

- Изменён production `vulkan_yuv_preprocessor.cpp`: Vulkan instance теперь запрашивает `VK_KHR_surface` и `VK_KHR_android_surface`; инициализация проверяет доступность расширений.
- Выбор GPU/очереди ограничен семейством с `COMPUTE + GRAPHICS` и поддержкой `VK_KHR_swapchain`; расширение включается при создании того же `VkDevice`, который использует YUV/GMC.
- Это только подготовительный шаг к единому runtime. Surface, проверка present support для конкретного Android Surface, swapchain и реальный вывод кадров ещё не подключены; старый qualify-only probe пока остаётся отдельным.
- Следующий шаг: передать Surface в уже созданный runtime и создать swapchain на его instance/device; после этого удалить отдельное создание Vulkan instance/device из probe.
- Реализация: commit `e220e667a2eb79e8a0fde1423b0d636417cbaccb`. CI и физическая проверка Fold 7 — не подтверждены.


## 2026-12-24 — Разделение Vulkan queue для compute и presentation

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

- Production Vulkan device теперь запрашивает до двух очередей из выбранного семейства COMPUTE+GRAPHICS: queue 0 остаётся для существующих YUV/GMC compute операций, queue 1 резервируется для будущего presentation.
- Если GPU предоставляет только одну очередь в этом семействе, runtime сохраняет совместимость и явно использует ту же очередь для presentation; queue-level overlap на таком устройстве не гарантируется.
- Это убирает архитектурное требование отправлять presentation в ту же очередь, что и compute, когда драйвер предоставляет вторую очередь. Это ещё не реализует параллельный submit/present: Surface, проверка present support, отдельные command resources и lifecycle swapchain пока не подключены.
- Глобальный `gMutex`, общий compute command buffer/fence и синхронные ожидания текущего YUV/GMC пути пока сохраняются. Они будут разделены по владению ресурсами при подключении presentation; преждевременно снимать mutex нельзя — сейчас compute buffers и descriptors общие.

### Validation
- Implemented: резервирование queue 1 при наличии; compute остаётся на queue 0.
- CI/build: не подтверждены для этого commit.
- Physical Galaxy Z Fold 7 verification: не выполнялась.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Взаимоисключающие этапы детекции и сопровождения в одном кадре

- Зафиксирован контракт VisDrone frame transaction: GMC выполняется первым; на кадре детекции затем последовательно выполняются HTP/YOLO и decode; только после готовности результатов вызывается tracker.update. На промежуточном кадре HTP/YOLO полностью пропускается, GMC и tracker продолжают сопровождение.
- Детектор и трекер не запускаются параллельно над одним кадром. Разные кадры могут поступать независимо, но общий detector scratch state, GMC history и tracker state остаются сериализованными. Это не вводит отдельные потоки для детектора и трекера.
- Добавлен unit test, удерживающий обработку первого кадра и проверяющий, что второй frame transaction не входит в CV обработку до освобождения первого; максимальная одновременная активность должна быть 1.

### Validation
- Implemented: явный последовательный порядок в VisDroneDetector; unit test добавлен.
- CI/build: не подтверждены.
- Physical Galaxy Z Fold 7 verification: не выполнялась.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Приоритет: завершить единый Vulkan-видеотракт

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

- По последнему решению пользователя временное чередование YOLO/HTP и GMC/tracker откладывается. Сейчас не расширяем AI scheduler и не меняем алгоритм VisDrone.
- Главный приоритет — довести видео до работающего общего Vulkan пути для всех источников: MediaCodec/video file, CameraX, UVC YUYV и UVC MJPEG.
- GLES/GLSurfaceView и CameraX PreviewView не возвращать даже как временный fallback. Пользователь допускает временное отсутствие картинки до завершения общего Vulkan renderer.
- Следующая последовательность реализации: (1) полноценный Vulkan acquire/render/present lifecycle на существующем Android Surface; (2) вывод общего YUV/YUYV кадра через Vulkan без CPU RGB/Bitmap; (3) подключить единый frame ownership/router к display и AI; (4) адаптировать MediaCodec, CameraX, UVC YUYV; (5) реализовать реальный UVC MJPEG decode→общий frame; (6) закрыть resize/recreate/lifecycle и только затем проводить сквозную проверку.
- Не считать текущий `VulkanPresentationProbe` готовым renderer: он создаёт отдельные instance/device/swapchain и не acquire/render/present кадры. Следующая реализация должна устранить этот разрыв и не оставлять отдельный probe runtime в финальном пути.
- Не заявлять zero-copy для AHardwareBuffer до подтверждённого import, synchronization и lifetime на устройстве. Допустимый первый рабочий путь — bounded upload/staging без CPU RGB-конверсии.
- AI scheduling, включая разнесение тяжёлых YOLO и GMC операций во времени, вернётся после того, как все источники и отображение будут на едином Vulkan тракте.

### Validation
- Это запись о смене текущего приоритета; нового runtime-кода этим изменением не заявляется.
- CI/build: не запускались.
- Физическая проверка Galaxy Z Fold 7: отложена до готовности всех четырёх источников на Vulkan.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Согласование Vulkan roadmap с решением о раннем удалении GLES

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

- Обновлён `docs/unified-vulkan-video.md` (commit `ece4e45221113f4f334ffabd9d957ccb0819a6ae`): удалено противоречивое требование сохранять GLES до готовности Vulkan.
- Зафиксировано, что GLES/GLSurfaceView и CameraX PreviewView не являются fallback и могут быть удалены заранее; временное отсутствие изображения допустимо.
- Исправлен порядок реализации: сначала подключить Android Surface и полноценный acquire/submit/present к production Vulkan device, затем общий frame graph и миграция MediaCodec, CameraX, UVC YUYV и UVC MJPEG.
- Добавлен актуальный аудит: production runtime уже включает Android surface extensions, swapchain extension и резервирует до двух COMPUTE+GRAPHICS очередей, но пока не создаёт Surface/swapchain и не выполняет acquire/render/present. Отдельный probe по-прежнему создаёт собственные instance/device и не является renderer.
- Уточнено, что router/leases уже существуют, однако общей Vulkan display+AI frame graph ещё нет; UVC MJPEG decode также не реализован.
- Следующий технический шаг — определить lifecycle production Surface в реальном UI и передать его в тот же Vulkan runtime до его инициализации; проверить present support выбранного queue family для конкретного Surface. Нельзя считать заранее выбранную graphics+compute очередь автоматически present-capable.
- Не заявлять zero-copy: bounded staging/upload остаётся допустимым первым путём.

### Validation
- Implemented: только документация и аудит; runtime код этим коммитом не менялся.
- CI/build: не запускались.
- Physical Galaxy Z Fold 7 verification: не выполнялась и остаётся отложенной до миграции всех четырёх источников.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Передача полного source cadence в общий frame router

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Implemented
- CameraX ImageAnalysis больше не отбрасывает кадры по AI cadence до публикации. Каждый полученный ImageProxy оборачивается в VideoFrame и передаётся в общий VideoFrameRouter.
- MediaCodec video-file source публикует каждый paced decoded frame; source-level вызов `shouldAcceptFrame` удалён.
- UVC raw YUYV callback копирует каждый callback frame в bounded Kotlin-owned buffer pool и публикует его в VideoFrameRouter. Native callback memory не переживает callback.
- AI cadence перенесён на AI subscriber router: он вызывает `shouldAcceptFrame(timestampNs)`, передаёт принятый lease в LatestFrameProcessor и закрывает пропущенный lease.
- Обновлён `docs/unified-vulkan-video.md`: зафиксировано, что router теперь получает source cadence, а Vulkan display subscriber ещё не подключён.
- Детектор/GMC алгоритмы и их частоты не менялись; это перенос точки фильтрации, чтобы будущий display consumer не терял кадры вместе с AI.

### Не реализовано
- Vulkan presentation Surface/swapchain/acquire/render/present.
- Display subscriber и Vulkan frame upload/import.
- UVC MJPEG decode-to-common-frame.
- Общий source graph пока не выводит видео на экран; изменение только подготавливает корректный fan-out.

### Validation
- Implemented: изменения CameraX/file/UVC source routing и AI subscriber committed; docs updated.
- CI/build: для HEAD `cebe7f24057d577d3460f19df722701233946fd6` запущен Android CI run #1580 (`51658898057`), статус `pending` на момент проверки. Предыдущий run #1579 для промежуточного HEAD отменён; compile success для текущего HEAD пока не подтверждён.
- Physical Galaxy Z Fold 7 verification: не выполнялась и остаётся отложенной до завершения всех четырёх источников.
- PR #22 остаётся Draft/unmerged; `main` не изменён.


## 2026-12-24 — Production Vulkan Surface и swapchain

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Implemented
- В production `Runtime` добавлены владельцы `ANativeWindow`, `VkSurfaceKHR`, `VkSwapchainKHR`, список swapchain images, format и extent.
- Добавлен JNI lifecycle: attach Android `Surface`, создание `VkAndroidSurfaceKHR` на существующем `VkInstance`, проверка present support выбранной COMPUTE+GRAPHICS queue family для конкретной Surface, запрос capabilities/formats и создание FIFO swapchain.
- Добавлены корректное освобождение native-window reference, swapchain и surface при detach/runtime destruction.
- `VulkanYuvPreprocessor` предоставляет Kotlin attach/detach API.
- Существующая Test Lab source activity содержит SurfaceView за диагностическими overlay; callbacks подключают Surface к тому же production Vulkan runtime, не создавая отдельный Vulkan device.
- Surface lifecycle callbacks выполняются через существующий camera executor, отдельный поток под renderer не добавлялся.

### Точная граница готовности
- Реализовано: production-device Android Surface attachment и swapchain creation/recreation/destroy.
- Ещё не реализовано: swapchain image views/framebuffers, render pass/pipeline, acquire, command submission, YUV upload/conversion и `vkQueuePresentKHR`. Поэтому изображение пока не выводится; `SWAPCHAIN_READY` означает только успешную привязку Surface и создание swapchain.
- Выбор physical device/queue family пока происходит до получения конкретной Surface; после attach выполняется проверка present support и явный отказ при несовместимости. Автоматический повторный выбор present-capable device/family ещё не реализован.
- Реальные source frames ещё не подключены к display subscriber. MJPEG decode по-прежнему отсутствует.

### Validation
- Android CI/build для текущего набора изменений ожидает GitHub Actions; compile success не заявлять до завершения.
- Galaxy Z Fold 7 физически не проверялся.
- PR #22 Draft/unmerged; `main` unchanged.


## 2026-12-24 — GitHub Actions переведены на ручной запуск

- Удалены автоматические триггеры `push` и `pull_request` из `.github/workflows/android.yml`, `visdrone-model-inspection.yml` и `visdrone-runner-diagnostic.yml`.
- Для этих workflows оставлен только `workflow_dispatch`. Коммиты и обновления PR больше не должны автоматически запускать Android build или вспомогательные VisDrone jobs.
- Android CI запускать вручную только после существенных изменений, затрагивающих компиляцию/ресурсы/нативный код, или перед контрольной точкой PR. Документационные и мелкие последовательные коммиты не требуют запуска.
- Уже запущенные workflow не останавливаются этим изменением; новый trigger policy действует на последующие события.
- `main` не изменён; изменения находятся в `feature/unified-vulkan-video`, PR #22 остаётся Draft.


## 2026-12-24 — Подготовка независимой синхронизации Vulkan presentation/compute

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Implemented
- В production `Runtime` добавлены отдельные `presentationMutex` и `queueSubmitMutex`.
- Surface/swapchain attach, recreate и detach теперь сериализуются через `presentationMutex`, отдельно от долгих compute/HTP операций.
- Оба существующих места `vkQueueSubmit` для compute/GMC защищены коротким `queueSubmitMutex`, чтобы будущий presentation submit/present мог соблюдать Vulkan external host synchronization без захвата долгого `gMutex`.
- Добавлен shared/exclusive runtime lifetime gate: будущая presentation frame entry point должна брать shared lock, а shutdown берёт exclusive lock до уничтожения runtime.
- В `docs/unified-vulkan-video.md` зафиксирован контракт использования этих блокировок и ограничение однопоточной очереди.

### Граница готовности
- Это подготовка синхронизации, а не renderer: acquire, image views/framebuffers, render pass/pipeline, upload/conversion, отдельные presentation command buffers/semaphores/fences и `vkQueuePresentKHR` ещё не реализованы.
- Существующие compute/GMC вызовы пока остаются под `gMutex` и используют прежние command buffer/fence. Будущий display submit не должен брать этот mutex.
- При одном VkQueue GPU-команды всё равно будут исполняться последовательно; при двух очередях возможно независимое исполнение, но overlap ещё не проверен.

### Validation
- Implemented: изменения native synchronization и документация записаны в PR #22.
- CI/build: не запускались; workflow остаются только с ручным запуском.
- Physical Galaxy Z Fold 7 verification: не выполнялась и остаётся отложенной до миграции всех четырёх источников.
- PR #22 Draft/unmerged; `main` unchanged.


## 2026-12-24 — Реализован Vulkan acquire / submit / present plumbing

**Branch:** `feature/unified-vulkan-video`, PR #22 Draft; `main` unchanged.

### Implemented
- Для каждого swapchain image создаются image view, framebuffer и отдельный command buffer.
- Добавлен presentation render pass, который переводит изображение в `PRESENT_SRC_KHR`.
- Добавлены acquire semaphore, render-finished semaphore на каждый swapchain image и отдельный presentation fence.
- Добавлен JNI/Kotlin API `presentClearFrame()`: `vkAcquireNextImageKHR` → clear render pass → `vkQueueSubmit` → `vkQueuePresentKHR` на том же production Vulkan device.
- Surface/swapchain recreate и detach освобождают presentation resources после ожидания device idle.
- Presentation не захватывает долгий compute `gMutex`; использует runtime lifetime shared lock, presentation mutex и короткий queue host-sync lock.
- Вызов не ждёт GPU: fence проверяется с timeout 0, acquire также с timeout 0; при занятости возвращается `DROPPED`. На первом этапе допускается одна presentation submission in-flight.

### Граница готовности
- Это clear-frame plumbing, а не вывод видео: нет загрузки YUV/YUYV, нет sampling/convert shader, нет display subscriber для `SharedVideoFrame`.
- `presentClearFrame()` пока является квалификационным API; реальный источник кадров ещё не подключён и экран не заявляется как работающий видеовывод.
- Обработка `OUT_OF_DATE` инвалидирует swapchain и требует повторного attach/recreate. Полноценная обработка `SURFACE_LOST`, rotation и lifecycle recovery остаётся отдельной задачей.

### Validation
- Implemented: native command resources, acquire/submit/present entry point, Kotlin API, docs и WORK_LOG обновлены в PR #22.
- CI/build: не запускались; workflow ручные.
- Physical Galaxy Z Fold 7 verification: не выполнялась.
- PR #22 Draft/unmerged; `main` unchanged.


## 2026-12-24 — Подготовка подключения shared frame к Vulkan presentation

### Проверено по текущему коду
- `VideoFrame` передаёт width/height, pixel format, timestamp, rotation и список прямых ByteBuffer-плоскостей с byte rowStride/pixelStride. Для YUV_420_888 это три плоскости; для UVC YUYV — одна packed plane.
- `SharedVideoFrame` и `VideoFrameRouter` уже обеспечивают независимые leases для каждого consumer. Router синхронно вызывает подписчиков и сам не создаёт очередей/потоков; поэтому display consumer должен немедленно передавать lease в bounded latest-frame slot и освобождать заменённый кадр.
- В activity пока зарегистрирован только AI subscriber. SurfaceView подключён к production Vulkan runtime, но display subscriber отсутствует.
- Текущий presentation render pass очищает swapchain image. Он не читает source planes; JNI `presentClearFrame()` не принимает кадр и не является видеовыводом.

### Следующая реализация — без второго конвейера
1. Добавить один display subscriber к тому же `VideoFrameRouter`, что уже публикует кадры источников и обслуживает AI. Subscriber принимает только ownership lease, заменяет pending lease в bounded latest-frame slot и не блокирует source callback ожиданием GPU.
2. Добавить JNI контракт кадра с явной проверкой формата/размеров/stride/position/limit и timestamp. Не передавать Java-объекты в native асинхронно после закрытия lease.
3. На production Vulkan device добавить bounded staging/upload resources и GPU YUV sampling/conversion graphics pipeline. Для YUV_420_888 учитывать независимые rowStride/pixelStride и chroma layout; для YUYV — packed Y0-U-Y1-V. Не конвертировать в CPU RGB/Bitmap.
4. Удерживать frame lease до завершения GPU чтения staging/upload источника, затем освобождать его; swapchain acquire/present остаётся non-blocking и не захватывает долгий compute `gMutex`.
5. После этого включить общий display subscriber для MediaCodec, CameraX и UVC YUYV; UVC MJPEG подключать только после явного decode-to-common-frame адаптера.

### Важные ограничения
- Не копировать ByteBuffer в асинхронный JNI вызов и сразу закрывать lease: это создаст use-after-release для CameraX/UVC.
- Не добавлять worker на каждый consumer и не создавать отдельный preview/render pipeline. Для display нужен bounded latest-frame slot; потеря промежуточных кадров допустима.
- Не считать очередь/submit доказательством GPU overlap. При общей очереди порядок исполнения определяется Vulkan queue; не ждать HTP/GMC на CPU.

### Validation
- Это source inspection и фиксация следующего implementation contract; код GPU upload, sampling shader и display subscriber в этом шаге не добавлялись.
- CI/build не запускались; workflow ручные.
- Galaxy Z Fold 7 физически не проверялся.
- PR #22 остаётся Draft/unmerged; `main` unchanged.


## 2026-12-24 — Bounded latest-frame handoff для display

### Implemented
- Добавлен `LatestVideoFrameSlot` в `ai-core`: ровно один pending lease, новый кадр атомарно заменяет старый, заменённый lease закрывается вне lock.
- `takeLatest()` передаёт ownership вызывающему renderer; slot не закрывает уже переданный кадр. Renderer обязан удерживать lease до окончания последнего CPU/native чтения или отдельного GPU completion handoff.
- Закрытие slot освобождает pending lease; предложения после закрытия отклоняются с немедленным освобождением входящего lease.
- Добавлены счётчики offered/replaced/taken/rejected и unit tests для replacement, ownership transfer, close и rejected offer.

### Not yet implemented
- Slot пока не зарегистрирован как subscriber в `CameraAiTestActivity`: текущий native API не умеет принимать/копировать source planes для presentation. Подписка сейчас удерживала бы CameraX ImageProxy без потребителя и могла бы исчерпать ImageAnalysis buffer pool.
- Нет JNI upload contract, staging buffer, YUV/YUYV sampling shader или draw pass с кадром. Никакой источник пока не выводится на экран.
- Следующая безопасная задача — реализовать native upload/draw с чётким синхронным копированием plane data в bounded GPU staging memory; только после этого подключать slot consumer и подписку.

### Validation
- Добавлены unit tests, но они не запускались: нет доступного build runner в текущем GitHub-инструментарии, CI workflows остаются manual.
- Android build/CI не подтверждены; Fold 7 физически не проверялся.
- PR #22 Draft/unmerged; `main` unchanged.


## 2026-12-24 — Vulkan video sampling shader foundation

### Implemented
- Added a fullscreen-triangle vertex shader; it requires no vertex buffer or CPU-side geometry upload.
- Added a fragment shader that reads source bytes from a storage buffer and supports both independently-strided YUV_420_888 planes and packed YUYV (Y0-U-Y1-V).
- The fragment shader exposes BT.601/BT.709 and limited/full-range selection explicitly rather than silently assuming one color matrix/range.
- Added CMake shader compilation and SPIR-V embedding for both shaders on the existing native Vulkan build target.

### Not yet implemented
- The shaders are compiled into generated headers but are not yet instantiated as a graphics pipeline or bound to the swapchain render pass.
- No bounded presentation staging buffer, JNI frame-upload entry point, GPU draw call, or display subscriber has been added in this step. The current clear-only presentation behavior is unchanged.
- The source frame contract still needs explicit color metadata before adapters can select BT.601/BT.709 and range correctly. Until then, a future JNI entry point must require an explicit choice or use a documented source-specific default.

### Validation
- Source/CMake edits committed; no local Android/NDK build or shader compiler run was available through the current GitHub connector.
- CI was not dispatched; Fold 7 was not tested.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Production Vulkan video graphics pipeline foundation

### Implemented
- Connected the generated vertex/fragment SPIR-V headers to `vulkan_yuv_preprocessor.cpp`; the native target already depends on the shader-generation target.
- Added the 64-byte fragment push-constant contract matching the shader's 16 integer fields.
- Created the video graphics descriptor-set layout (fragment-stage storage buffer), descriptor pool/set, shader modules, pipeline layout and graphics pipeline on the existing production `VkDevice` and the existing presentation render pass.
- Configured a vertex-buffer-free triangle-list pipeline with dynamic viewport/scissor, no culling and a single-sample color attachment.
- Added presentation pipeline teardown before render-pass destruction so swapchain recreation does not leave a pipeline referencing a destroyed render pass.
- Allocated a minimal initialized storage-buffer binding so descriptor/pipeline creation is valid before frame upload is introduced.

### Not yet implemented
- The presentation command buffer still records only the clear render pass; no `vkCmdBindPipeline`, descriptor bind, push constants or `vkCmdDraw` for source frames has been wired into the present path.
- No JNI source-frame upload API or bounded per-frame staging capacity exists yet. The initial 4-byte buffer is only a valid descriptor binding, not a frame buffer.
- No display subscriber is connected; no source video is shown.

### Validation
- Source edits committed to `feature/unified-vulkan-video`; no local NDK/CMake/GLSL compiler run was available through the GitHub connector.
- Android CI was not dispatched; Fold 7 was not tested.
- PR #22 remains Draft/unmerged; `main` unchanged.


## 2026-12-24 — Vulkan source-frame upload, draw and bounded display fan-out

### Implemented
- Added native JNI entry points for direct-buffer YUV_420_888 and packed YUYV presentation. Every plane validates direct-buffer capacity, explicit position/limit, dimensions, row stride and pixel stride before any read.
- Source planes are copied synchronously into one persistently mapped Vulkan storage buffer on the existing production VkDevice. The aggregate upload is capped at 16 MiB and checked against maxStorageBufferRange. Plane offsets are four-byte aligned for the fragment shader's uint-word byte reads.
- The previous presentation fence is polled before any staging-buffer write/reallocation. If the previous GPU submission is still active, the frame is dropped without touching the buffer. A reallocated storage buffer causes its descriptor set binding to be rewritten.
- Added host-write to fragment-shader-read buffer visibility, graphics pipeline/descriptor binding, 68-byte push constants, dynamic aspect-fit viewport, source rotation (0/90/180/270), and fullscreen-triangle vkCmdDraw(3,1,0,0), followed by the existing non-blocking acquire/submit/present sequence.
- The fragment shader supports independent Y/U/V strides, YUYV Y0-U-Y1-V unpacking, BT.601/BT.709 and limited/full range. The API defaults to BT.601 limited range until adapters provide source color metadata.
- Added Kotlin presentation APIs and connected CameraX/MediaCodec frames to a one-entry LatestVideoFrameSlot display subscriber. A single presentation execution domain drains the slot; source callbacks only offer/replace leases. The UVC fragment forwards its own router's display lease to the same activity renderer. MediaCodec file playback now starts independently of HTP initialization; the AI subscriber drops its lease until the detector is ready, while display continues.
- The native JNI call completes its source-plane copy before returning, so the renderer closes the frame lease immediately afterward. Pending frames are replaced and closed; there is no unbounded presentation queue or worker-per-feature.

### Remaining source coverage
- CameraX YUV_420_888, MediaCodec YUV_420_888 and raw UVC YUYV now have display subscriber wiring.
- UVC MJPEG transport is already decoded by the pinned AUSBC/libuvc native preview loop via `uvc_mjpeg2yuyv` before `do_capture_callback`. The raw callback is dispatched from that post-decode callback and therefore receives packed YUYV, regardless of whether the negotiated USB transport is MJPEG or YUYV. The frame then enters the same bounded UVC YUYV pool, VideoFrameRouter and Vulkan YUYV upload path. The earlier `MJPEG NOT_IMPLEMENTED` status was incorrect and has been corrected in Test Lab diagnostics and the UVC patch script.
- Source-specific color standard/range metadata is not yet propagated; the presentation API currently uses BT.601 limited defaults.
- Rotation is applied in the shader; the viewport preserves source aspect ratio with letterboxing.

### Validation / boundary
- Static source checks verified the JNI/Kotlin API names and parameter shape, 68-byte C++/GLSL push-constant contract, shader rotation fields, draw call, host-to-fragment barrier, descriptor update on buffer replacement, fence-before-write ordering, and CameraX/file/UVC display routing.
- These are source-level checks only. Android/NDK build, GLSL compilation, unit tests and GitHub Actions were not run; no compile or CI pass is claimed.
- Galaxy Z Fold 7 has not been physically tested. No live video output is claimed until build and device validation.
- PR #22 remains Draft/unmerged on feature/unified-vulkan-video; main is unchanged.


## 2026-12-25 — UVC MJPEG common-frame confirmation and Vulkan surface recovery

### UVC MJPEG / YUYV
- Inspected the pinned AndroidUSBCamera/libuvc source used by `scripts/prepare_uvc.sh`. In MJPEG transport mode, the native preview loop calls `uvc_mjpeg2yuyv(frame_mjpeg, frame)` before enqueueing the decoded frame to the capture callback. YUYV transport already enters that callback as YUYV.
- The raw callback patch dispatches from `do_capture_callback`, after that decode step. Thus both MJPEG and YUYV USB transport modes deliver packed YUYV to the existing bounded UVC frame pool, router and Vulkan upload API. No second decoder or display pipeline is required.
- Corrected the UVC callback/interface comments and Test Lab diagnostics. Logs now distinguish requested transport format from decoded YUYV pixel format; removed the incorrect `MJPEG NOT_IMPLEMENTED` status.

### Vulkan surface and swapchain recovery
- Runtime now retains the requested Surface dimensions alongside the ANativeWindow.
- Added same-device/same-queue-family Android Surface recreation for `VK_ERROR_SURFACE_LOST_KHR` from both video and clear-frame acquire/present paths. Recovery destroys stale frame/swapchain resources, recreates `VkSurfaceKHR` from the retained ANativeWindow, rechecks present support and rebuilds the FIFO swapchain/resources.
- `VK_SUBOPTIMAL_KHR` returned by acquire is now treated as a swapchain-recreation request, even if queue present subsequently succeeds.
- Test Lab retains the active Surface and its dimensions. When presentation returns `RECREATE_REQUIRED` (including out-of-date/suboptimal), the presentation drain reattaches the same active Surface and logs the recovery result. Surface destruction clears the retained Kotlin reference before native detach is queued.

### Validation boundary
- Source inspection confirms the pinned MJPEG-to-YUYV decode order and the raw callback's post-decode insertion point.
- Static checks cover surface-lost branches, requested extent retention, acquire-suboptimal handling, and Kotlin reattach handling. No Android/NDK build, GLSL compile, CI, unit tests or Fold 7 physical validation were run.
- Surface recreation is implemented but remains unverified on an Android device. Queue-family/device reselection after a present-support failure is not implemented; recovery explicitly rechecks the existing queue family and reports failure if it cannot present.


## 2026-12-25 — Propagate source YUV color metadata into Vulkan presentation

### Shared frame contract
- Added `colorStandard`, `fullRange` and `colorMetadataSource` to `VideoFrame`. Existing producers remain source-compatible through explicit BT.601 limited fallback defaults.
- Shared reference-counted leases forward all three fields unchanged. Added a unit test asserting BT.709/full-range metadata survives owner closure and independent display/AI leases.

### Source adapters
- CameraX reads the wrapped Android `Image.dataSpace` on API 33+ and maps BT.601/BT.709 plus full/limited range. Missing dataspace is explicitly logged as a BT.601 limited assumption.
- MediaCodec file playback prefers decoded output `Image.dataSpace`; if absent, it uses the decoder output `MediaFormat` color standard/range/transfer keys (captured on `INFO_OUTPUT_FORMAT_CHANGED`). Metadata is attached to each shared frame and included in decode diagnostics.
- UVC's current AUSBC/libuvc callback does not expose a dataspace/color-matching descriptor. It therefore carries BT.601 limited as an explicit assumption, with that provenance recorded in first-frame and periodic capture logs; this is not represented as hardware-reported metadata.

### Shader compatibility boundary
- The display subscriber now passes per-frame standard/range into both YUV420 and YUYV Vulkan presentation calls; the native shader already consumes these fields.
- BT.2020 and non-SDR transfer metadata are marked `UNSUPPORTED` instead of silently converted using BT.601/BT.709 coefficients. Native validation rejects those frames until an HDR/BT.2020-capable shader is implemented.
- Partial metadata preserves recognized fields and explicitly marks the BT.601 limited fallback for missing fields.

### Validation
- Static source checks verified frame contract/lease propagation, CameraX and MediaCodec metadata extraction, decoder output-format updates, UVC fallback provenance, display argument propagation, and native rejection of unsupported standards.
- Added a SharedVideoFrame unit test for metadata propagation; tests have not been executed. Android/NDK build, lint, CI and physical device validation have not been run.


## 2026-12-25 — Parse UVC color matching descriptors for the selected stream

### Root cause and native parser
- The pinned AUSBC/libuvc source defined UVC descriptor subtype `UVC_VS_COLORFORMAT (0x0D)` but explicitly left it unsupported in `uvc_parse_vs`. The selected UVC format therefore lost its colorimetry before it reached Test Lab.
- Added a reproducible `scripts/patch_uvc_color_metadata.py` patch, invoked by `scripts/prepare_uvc.sh` after the raw-frame callback patch. It adds color-matching fields to `uvc_format_desc_t` and parses the descriptor's three defined bytes: `bColorPrimaries`, `bTransferCharacteristics`, and `bMatrixCoefficients`.
- The parser associates the descriptor with the immediately preceding format descriptor. After UVC PROBE negotiation, `UVCPreview` resolves the selected streaming interface and format index and retains those descriptor values for the active stream.

### Frame callback and mapping
- Extended the raw decoded-YUYV JNI callback with the three raw UVC color-matching values; `-1` means the descriptor was absent.
- Test Lab maps recognized BT.709 and SMPTE 170M/BT.601 matrix/primaries/transfer combinations into the shared frame color contract. Unspecified fields remain visible in provenance. Conflicting or unsupported values (including PQ transfer) are marked `UNSUPPORTED`, which the SDR Vulkan path rejects.
- The UVC color-matching descriptor contains no full/limited quantization-range field. The current UVC adapter therefore retains `fullRange=false` only as a clearly labeled limited-range assumption; raw descriptor values and the assumption are logged on first frame and in periodic capture diagnostics.
- Added pure mapper tests for BT.709, BT.601/SMPTE 170M, PQ rejection, inconsistent metadata, and absent descriptors. Descriptor mapping is cached for the active UVC stream, avoiding per-frame mapping allocations.

### Validation status
- Static source checks passed for build-script integration, descriptor parsing, selected-format lookup, extended JNI signature, Kotlin propagation, diagnostic provenance, and bounded frame-pool handoff.
- Confirmed against the pinned upstream source that the format struct is zero-initialized, the color descriptor parser switch previously skipped subtype 0x0D, and the negotiated stream control carries both interface and format indices.
- Tests have not been executed. Native compilation, Android build, CI, and Fold 7/Walksnail validation remain outstanding.

## 2026-12-25 — Keep UVC color descriptor access behind libuvc public API

### Compile-readiness correction
- Reviewing the pinned upstream headers showed that `UVCPreview.cpp` includes the public `libuvc.h`, while `uvc_device_handle_t` is opaque there and `uvc_streaming_interface_t` is an internal type. Directly walking `mDeviceHandle->info` from the Android camera layer would not compile.
- Reworked the patch generator to expose `uvc_get_stream_color_matching()` as a small public libuvc API. Its implementation lives in `device.c`, where internal device/stream descriptor types are available. `UVCPreview.cpp` now calls this API using the negotiated `uvc_stream_ctrl_t`; it no longer accesses libuvc internals.
- Corrected escaped patch-template strings and retained idempotent application. The prepare order remains raw callback patch first, color metadata patch second.
- Static review confirms the public declaration follows the stream-control type declaration, and the native callback continues to pass all three descriptor values through the extended JNI signature.
- This is a source-level correction, not a successful native build. The generated patch has not yet been executed against a clean checkout and compiled; CI and physical device validation remain outstanding.

## 2026-12-25 — Tighten UVC colorimetry acceptance

- Rechecked the UVC colorimetry code points instead of treating every BT.601-adjacent matrix as interchangeable. The mapper now accepts BT.709 (1/1/1) and SMPTE 170M (6/6/6), plus explicitly partial unspecified fields; BT.470-6 System B,G (5/5/5) is rejected rather than silently mapped to BT.601.
- Added a unit test for that rejection. Unit tests remain unexecuted because this connected GitHub session cannot run the repository's Android/Gradle toolchain.
- Confirmed upstream format descriptors are allocated with `calloc(1, sizeof(*format))`, so the new descriptor-present flag is zero for formats without a color descriptor.

## 2026-12-25 — UVC clean-source patch anchor audit

- Compared the patch templates against the pinned AUSBC/libuvc source at `09df386a46e6aef22e4a020105246b2c9805ed05`. Confirmed the raw callback constructor/capture anchors, UVC color parser switch, format descriptor field anchor, callback signature transition, and single selected-format negotiation anchor.
- Found and fixed a real generator mismatch: the color metadata patch expected tab-indented callback code, while the preceding raw-callback patch emits space-indented code. The color patch now matches the exact emitted callback body, so the ordered preparation pipeline no longer stops at that anchor.
- Fixed `patch_uvc_raw_callback.py` idempotency: it now recognizes the complete inserted block before counting the original anchor, preventing duplicate members/methods if the patch is re-applied to an already patched source tree.
- The current validation is a remote source-anchor audit only. A clean checkout could not be cloned into this execution environment (DNS/network resolution for github.com is unavailable), and the GitHub connection does not expose a workflow-dispatch action. Therefore the patch scripts have not been executed against a clean filesystem and no NDK/Gradle compilation is claimed.


## 2026-12-25 — Remove per-frame collection allocations from YUV420 adapters

### Implemented
- Replaced both YUV420 direct-buffer checks in `VulkanYuvPreprocessor.kt` with direct boolean checks on Y, U and V buffers.
- Removed temporary `listOf(...)` allocation and collection traversal from the Vulkan display upload adapter and the reduced-copy HTP YUV420 adapter. JNI signatures, plane positions/limits, strides and ownership remain unchanged.

### Validation
- Source-level check confirms neither YUV420 hot-path adapter creates a temporary list for direct-buffer validation.
- Android/NDK build, unit tests, CI and physical-device validation were not run in this step.
- Changes remain on `feature/unified-vulkan-video`; PR #22 remains Draft and `main` is unchanged.


## 2026-12-25 — Vulkan queue and presentation synchronization audit

### Source-level findings
- Confirmed the runtime creates queue 0 for existing YUV/GMC compute work and reserves queue 1 from the same COMPUTE+GRAPHICS family when that family exposes at least two queues. Presentation falls back to queue 0 on single-queue families; two handles do not prove physical overlap.
- Confirmed presentation frame resources are torn down after `vkDeviceWaitIdle`; teardown destroys the acquire semaphore, presentation fence, and every per-swapchain-image render-finished semaphore. This prevents a signaled acquire semaphore from being reused after an aborted acquired-frame path once swapchain invalidation completes.
- Confirmed the per-frame upload buffer is guarded by a non-blocking poll of the presentation fence before overwrite/reallocation. Queue submit/present host calls are externally synchronized by `queueSubmitMutex`; presentation lifecycle is serialized by `presentationMutex`.
- Confirmed the current device/family is selected before an Android Surface is attached. At attach/recovery, `vkGetPhysicalDeviceSurfaceSupportKHR` checks only that already-selected family; unsupported present returns a hard failure. There is no physical-device or queue-family reselection, and swapchain images currently use EXCLUSIVE sharing for that single family.

### Decision / remaining work
- Do not claim automatic present-capable device/family selection or queue-level overlap. Correctly supporting alternate present families requires creating/requesting their queues at device creation and using a presentation command pool plus appropriate swapchain sharing, or moving device selection until a Surface is available. This is a structural change and should be implemented as a coherent unit, not a local fallback that reuses an unrequested queue.
- No code changes to native queue selection were made in this audit because the current runtime's device/resource ownership makes a safe fallback a broader initialization change.
- Android/NDK build, validation layers, CI and physical-device tests were not run.


## 2026-12-25 — Vulkan queue and presentation synchronization audit

### Source-level findings
- Confirmed the runtime creates queue 0 for existing YUV/GMC compute work and reserves queue 1 from the same COMPUTE+GRAPHICS family when that family exposes at least two queues. Presentation falls back to queue 0 on single-queue families; two handles do not prove physical overlap.
- Confirmed presentation frame resources are torn down after `vkDeviceWaitIdle`; teardown destroys the acquire semaphore, presentation fence, and every per-swapchain-image render-finished semaphore. This prevents a signaled acquire semaphore from being reused after an aborted acquired-frame path once swapchain invalidation completes.
- Confirmed the per-frame upload buffer is guarded by a non-blocking poll of the presentation fence before overwrite/reallocation. Queue submit/present host calls are externally synchronized by `queueSubmitMutex`; presentation lifecycle is serialized by `presentationMutex`.
- Confirmed the current device/family is selected before an Android Surface is attached. At attach/recovery, `vkGetPhysicalDeviceSurfaceSupportKHR` checks only that already-selected family; unsupported present returns a hard failure. There is no physical-device or queue-family reselection, and swapchain images currently use EXCLUSIVE sharing for that single family.

### Decision / remaining work
- Do not claim automatic present-capable device/family selection or queue-level overlap. Correctly supporting alternate present families requires creating/requesting their queues at device creation and using a presentation command pool plus appropriate swapchain sharing, or moving device selection until a Surface is available. This is a structural change and should be implemented as a coherent unit, not a local fallback that reuses an unrequested queue.
- No code changes to native queue selection were made in this audit because the current runtime's device/resource ownership makes a safe fallback a broader initialization change.
- Android/NDK build, validation layers, CI and physical-device tests were not run.


## 2026-12-25 — Reserve and select Surface-present-capable graphics queues

### Implemented in native Vulkan runtime
- During logical-device creation, keep the selected COMPUTE+GRAPHICS family and request its existing compute queue count (up to two), plus queue 0 from every other GRAPHICS-capable family on that same physical device.
- Store the requested graphics queue handles as presentation candidates. At Android Surface attach/recovery, query `vkGetPhysicalDeviceSurfaceSupportKHR` for each candidate and prefer the compute family when it also supports present; otherwise select the first graphics family that does.
- Bind the presentation command pool to the selected presentation family. The compute/GMC command pool and queue remain bound to the original compute family. Swapchain images are only rendered/presented on the selected presentation family; the host-written presentation upload buffer is not used by compute.
- A single queue in the compute family remains supported; if it is also present-capable, it is selected. If no requested GRAPHICS family on the selected physical device supports the Surface, attach returns an explicit failure.

### Scope and limitations
- This removes the old assumption that the COMPUTE+GRAPHICS family itself must support presentation, and allows a distinct graphics/present family on the already-selected physical device.
- It does not yet retry a different physical device if the selected device has no present-capable graphics family. Doing that correctly requires Surface-aware physical-device selection before logical-device creation (or deferred runtime/device initialization); it is not safe to swap physical devices after compute/GMC resources have been created.
- Queue-family selection and resource wiring were verified by source inspection only. No Android/NDK build, Vulkan validation-layer run, CI, or Fold 7 test was performed.


## 2026-12-25 — Select the Vulkan physical device against the initial Android Surface

### Implemented
- Added a Surface-aware first-initialization path to the native Vulkan runtime. When nativeAttachPresentationSurface is the first call that creates the runtime, it transfers the acquired ANativeWindow reference into Runtime, creates VkSurfaceKHR immediately after VkInstance, and only then enumerates/selects physical devices.
- Physical-device candidates must provide the existing COMPUTE+GRAPHICS family for YUV/GMC and at least one GRAPHICS queue family for which vkGetPhysicalDeviceSurfaceSupportKHR reports present support for that exact Surface. Devices without both capabilities are skipped before vkCreateDevice.
- Logical-device creation still requests the compute family and every graphics family. The later swapchain attach chooses the first present-capable candidate, preferring the compute family, and binds presentation resources to that family. Compute/GMC remain on the original compute family.
- Added physicalDeviceSelectedWithSurface and report field surfaceAwarePhysicalSelection=yes|no; this records whether the Surface existed during physical-device selection, not merely whether a Surface is attached afterward.

### Important lifecycle boundary
- This path is Surface-aware only if the initial Surface attach creates the Vulkan runtime. If another native call has already created a headless runtime, the later attach can still use a present-capable queue on that selected device, but it cannot retroactively select a different physical device; diagnostics correctly report surfaceAwarePhysicalSelection=no. Recreating a live device after AI/GMC resources exist is intentionally not attempted.
- The Test Lab currently queues Surface attach on its camera executor and starts the source after setContentView; runtime call ordering still needs Android lifecycle/device validation to confirm Surface attach wins the first-runtime race on target devices. No GLES fallback was added.

### Validation boundary
- Static source checks confirm Surface creation precedes physical-device enumeration in the initial-Surface path, device candidates are filtered by present support on that Surface, and the status field distinguishes true surface-aware selection from late attachment.
- Android/NDK build, Vulkan validation layers, unit tests, GitHub Actions and Galaxy Z Fold 7 physical validation were not run. No compile, CI or live-video pass is claimed.
- Changes remain on feature/unified-vulkan-video / Draft PR #22; main is unchanged.


### Test Lab Surface-first startup ordering
- Changed CameraAiTestActivity so phone camera, USB/UVC and MediaCodec file sources are not started immediately after setContentView. The source-start callback is held until the Surface attach task has attempted native Vulkan initialization, then dispatched back to the UI thread.
- This serializes the first native runtime creation behind the real Surface attach in the Test Lab, preventing the file source's independent executor or early camera frames from winning the lazy-runtime race and creating a headless VkDevice first.
- If Surface-aware initialization fails, capture startup still proceeds after the failure is logged; AI/headless operation can therefore continue, but display remains unavailable until a compatible runtime/Surface is established.
- This ordering is source-reviewed only; Android lifecycle timing, all three source modes, and actual physical-device selection still require device validation.


### Follow-up audit — first-runtime call ordering across source modes
- Enumerated native runtime() call sites in the Vulkan JNI implementation. Runtime creation occurs on frame preprocessing/GMC/presentation and diagnostic entry points; the Test Lab source startup is now held until the Surface attach task completes.
- Confirmed CameraAiTestActivity calls createAiProcessor only from startVideoFile and CameraX startCamera; both are reachable through pendingSourceStart after the Surface attach attempt. MediaCodec decoding begins only after createAiProcessor is started.
- Confirmed the USB path inherits UvcCaptureHostActivity: startUvcCapture only requests permission and starts the UVC fragment after pendingSourceStart; the fragment starts its AI processor only on the UVC camera OPENED callback. Thus UVC AI/runtime work also follows the Surface attach attempt in this activity.
- Source-switch buttons may start a replacement source later, but by then the activity's initial Surface attach has already been attempted. Surface recreation/destroy callbacks remain serialized through cameraExecutor.
- This is a source-ordering audit, not a runtime timing proof. It does not cover unrelated screens/components that may initialize the shared native Vulkan singleton before entering CameraAiTestActivity.


## 2026-12-25 — Android build preflight: include UVC color-metadata patch in CI

### Found and fixed before build
- Auditing the manual Android workflow against the recent UVC VS_COLORFORMAT work found that scripts/prepare_uvc.sh invokes scripts/patch_uvc_color_metadata.py, but the workflow's Python syntax-check list did not include that script.
- More importantly, the prepared AUSBC cache key did not hash patch_uvc_color_metadata.py. A restored cache could therefore contain native UVC sources prepared before the color-metadata patch while the workflow skipped prepare_uvc.sh because the cached module directories already existed.
- Added patch_uvc_color_metadata.py to the workflow py_compile list and to the AUSBC cache hash. The changed cache key forces a cache miss for the old prepared source tree and makes the preparation step apply the color-metadata patch before compilation.

### Validation / execution
- Source-level workflow checks confirm the patch script is now present in both py_compile and the cache key; prepare_uvc.sh invokes it after the raw callback patch.
- The Android workflow is manual-only (workflow_dispatch). The available GitHub connection exposes workflow-run reads and failed-job reruns, but no workflow_dispatch action; no current-head Android/NDK build was started. No build pass is claimed.
- Changes remain on feature/unified-vulkan-video / Draft PR #22; main is unchanged.

## 2026-12-25 — Unify UVC with the host video-frame router

### Audit finding and correction
- Source audit found that CameraX and MediaCodec published into the CameraAiTestActivity router, while UVC still owned a second VideoFrameRouter and forwarded display leases through an extra subscription. Although both reached the same Vulkan renderer, this was not the agreed single fan-out point.
- Moved router ownership to UvcCaptureHostActivity, the common host inherited by CameraAiTestActivity.
- CameraX and MediaCodec continue publishing to that inherited router. UVC now publishes its decoded YUYV frames directly to the same router and registers its AI subscriber on that router. The host's existing display subscriber receives UVC frames directly; the extra UVC display-forwarding subscription and fragment-local router were removed.
- The common host closes the router at activity destruction; the UVC fragment only unregisters its own AI subscription during teardown.

### Static review
- Confirmed one VideoFrameRouter() construction remains in the source host.
- Confirmed CameraX, MediaCodec and UVC publish to / subscribe from the same inherited router.
- Confirmed UVC no longer declares a local router or a display-forwarding subscription.
- Existing Vulkan upload/draw path performs bounded staging-buffer upload, host-write to fragment-read barrier, fullscreen draw, acquire/submit/present; aspect-fit viewport and source rotation are present in source.
- Surface-aware physical-device selection, queue-family selection and swapchain recovery remain source-reviewed only; live Surface timing and Vulkan synchronization still require Android/device validation.

### Validation status
- Android CI #1589 completed successfully for Production and Test Lab Release APKs on the temporary-trigger commit 93d15158634bdc2b3e7c34197caf2fc229b69a98. This run predates the shared-router correction and does not validate these latest Kotlin edits.
- The shared-router correction is committed on this PR branch; a fresh Android CI run is required before claiming it compiles.
- Physical Galaxy Z Fold 7 verification: not performed.
- PR #22 remains Draft/unmerged; main unchanged.

## 2026-12-25 — Refresh unified video implementation status

- Updated the opening status snapshot in docs/unified-vulkan-video.md to reflect the implementation now present in source: one shared router across CameraX/MediaCodec/UVC, latest-frame display handoff, production Vulkan upload/draw/present, UVC MJPEG native decode, and Surface/swapchain recovery paths.
- Explicitly documented the remaining limits: no AHardwareBuffer/zero-copy claim, UVC range is assumed limited because the descriptor does not report it, surface/recovery behavior is not physically verified, and Fold 7 validation remains outstanding.
- Android CI #1590 continues validating the shared-router code correction; this documentation-only commit does not change compiled sources.
- PR #22 remains Draft/unmerged; main unchanged.

## 2026-12-25 — Carry source-frame identity through AI inference

### Implemented
- Added a monotonic sequence number at the common VideoFrameRouter publication boundary. Every consumer lease for the same published frame observes the same sequence; subsequent routed frames receive increasing sequence numbers.
- Preserved the sequence through SharedVideoFrame leases and the prepared-frame contract.
- Added frameSequenceNumber to InferenceResult. LatestFrameProcessor stamps results from the source/prepared frame identity rather than relying on individual detector backends to copy it correctly.
- Added hard timestamp invariants for both classic and pipelined detector paths: a result timestamp must equal the timestamp of the source frame it claims to represent. A mismatch fails that frame instead of silently delivering mis-associated detections.
- Added tests for shared lease sequence identity, end-to-end sequence propagation through classic inference, and rejection of mismatched result timestamps.

### Validation status
- Implemented: committed on feature/unified-vulkan-video; PR #22 remains Draft and unmerged.
- CI: pending for these source and test changes. Earlier Android CI #1590 success predates this work and is not evidence for it.
- Physical Galaxy Z Fold 7 verification: not performed.
- No Vulkan mutex/resource changes have been made yet. gMutex, the shared compute command buffer/fence, descriptor sets and GMC buffers remain unchanged. The next step is explicit prepared-slot ownership assertions, followed by the two-slot Vulkan preprocessing resource split.
- main unchanged.


### Follow-up — enforce frame identity at the tracker boundary
- VisDroneDetector now passes the router-assigned sequence with the source PTS into UltralyticsTrackerSession and returns the same sequence in InferenceResult.
- UltralyticsTrackerSession rejects non-increasing non-zero sequence numbers and resets its sequence epoch when the tracker session is reset or closed.
- Extended the JNI nativeUpdate ABI to carry the sequence into the Rust tracker. The Rust Tracker stores the last non-zero sequence, rejects repeats/out-of-order updates, and clears sequence state on reset. Existing Rust update() callers retain compatibility through a zero-sequence wrapper.
- Added a Rust unit test for duplicate sequence rejection.
- Static ABI review confirms Java declaration, Kotlin invocation and Rust JNI argument order all include sequenceNumber immediately after ptsNs.
- Validation for these additional Kotlin/JNI/Rust changes is pending a fresh Android CI run; the already-running #51677682247 began before these follow-up commits and does not validate them.

### Vulkan validation-layer audit
- The production Vulkan instance creation currently enables only VK_KHR_surface and VK_KHR_android_surface. It does not enumerate/enable VK_LAYER_KHRONOS_validation, VK_EXT_debug_utils, or synchronization validation features.
- Therefore synchronization validation is not currently active in Test Lab. Enabling it requires confirming the Android validation-layer package is available and adding a Test Lab-only opt-in before vkCreateInstance; do not assume the layer exists on the Fold 7 system image.
- No Vulkan command pool, descriptor set, fence, or gMutex ownership changes have been made yet.


### CI execution for sequence work
- Android CI run #51677682247 was triggered on the first sequence-invariant commit. Its Rust/AI unit-test steps completed successfully; Production/Test Lab APK build remains in progress. This run predates the subsequent Kotlin/JNI/Rust tracker-sequence extension and does not validate those later changes.
- A second Android CI run #51678177461 was queued from the commit containing the tracker/JNI/Rust sequence extension. It is pending behind the earlier run.
- The workflow file has been restored and verified as workflow_dispatch-only. No automatic push trigger remains.


## 2026-12-25 — Separate GMC Vulkan execution state

### Implemented
- Added a dedicated GMC VkCommandPool, primary VkCommandBuffer and initially-signaled VkFence to Runtime. GMC initialization creates this execution state independently of the preprocessing command pool/buffer/fence.
- Rewired every command recording, reset, submit and fence wait inside runGmcCornerPipeline to use the GMC-owned command buffer/fence. The preprocessing dispatch path continues to use Runtime.commandPool/command/fence.
- Runtime teardown destroys the GMC fence and command pool before VkDevice destruction. GMC buffers, descriptor sets, query pool and temporal pyramid/point state remain a single serialized GMC context; flow output is copied to the caller's JNI array after the GMC fence before the context is reused.
- Both execution paths still submit to the existing compute VkQueue; queueSubmitMutex remains the only host lock around vkQueueSubmit. No additional Vulkan queue was created.

### Not yet implemented / safety boundary
- The outer JNI entry points still hold gMutex for the complete operation. This change therefore separates Vulkan command-pool/command-buffer/fence ownership but does not yet enable concurrent GMC and HTP execution.
- Preprocessing still has one input/output buffer pair and one descriptor set. A two-slot pipeline must allocate per-slot input/output buffers, command resources and descriptor sets before overlapping preprocessing submissions.
- GMC's single result buffer and temporal state are safe only while GMC calls remain serialized and the result is copied to the frame context before return.
- Descriptor sets are already distinct between preprocessing and GMC, and GMC has a separate set for each pipeline stage; there is no shared descriptor set between those two paths. Per-slot preprocessing descriptor sets are still required for two frames in flight.
- Synchronization validation is not enabled yet. No gMutex relaxation, GPU/NPU overlap claim, CI pass, or physical-device validation is made by this commit.


### Follow-up — separate GMC and HTP execution locks
- Added a Runtime-owned `gmcMutex` for the single temporal GMC context. Both GMC frame entry points now acquire a shared Runtime lifetime lock, initialize Runtime/GMC briefly under `gMutex`, then execute under `gmcMutex` without holding `gMutex`. GMC reset, tuning setters, status and timing reads are serialized with the same context.
- Added a dedicated GMC diagnostic string. GMC initialization, buffer allocation/flush/invalidate, command recording, submit and fence errors no longer write the preprocessing/presentation Runtime error string.
- Added a Runtime-owned `preprocessMutex` for the existing single preprocessing input/output pair, descriptor set, command buffer and fence. Both reduced-copy paths hold it only through Vulkan preprocessing, CHW readback/probe and the one FastRPC input copy; they release it before synchronous `CompiledModel::Run()`.
- Added `gHtpMutex` to protect the single LiteRT reduced-copy session and its input/output buffers. HTP JNI calls hold a shared Runtime lifetime lock, acquire the HTP session lock, briefly look up Runtime under `gMutex`, and do not hold `gMutex` during inference. Shutdown takes the exclusive lifetime lock and therefore waits for in-flight HTP/GMC operations before destroying Runtime/session state.
- The direct YUV420 and AHWB qualification paths also serialize access to the shared preprocessing buffers. Preprocessing diagnostics now have their own error string.
- Presentation swapchain invalidation, detach, recreation and device-idle waits now hold `queueSubmitMutex` across the wait/resource teardown so they cannot race concurrent compute queue submissions.

### Current concurrency boundary
- Implemented: GMC GPU work can now be submitted while the synchronous HTP `Run()` is in progress. The two paths have separate command pools/buffers/fences, descriptor sets, data buffers and error channels; they share the compute VkQueue and serialize host submit calls with `queueSubmitMutex`.
- Not implemented: the preprocessing path still has one input/output buffer pair and one descriptor set, protected by `preprocessMutex`. `gHtpMutex` serializes the single LiteRT session. Therefore preprocessing of frame N+1 does not yet overlap HTP inference for frame N; two preallocated preprocessing slots and the FREE/FILLING/READY/IN_FLIGHT/READING state machine remain the next step.
- No extra Vulkan queue, RunAsync, GMC double-buffering, or algorithm changes were introduced. GMC remains a single serialized temporal context and its result is copied to the JNI caller before reuse.
- Synchronization validation layers remain disabled/not implemented. The new native changes are awaiting a fresh Android CI run; no physical Fold 7 test has been performed.


### Build feedback and correction
- Android CI run #51678527647 failed in native compilation because the GMC command-pool create-info variable reused the name `gmcPoolInfo` already assigned to `VkDescriptorPoolCreateInfo`. Renamed the command-pool variable to `gmcCommandPoolInfo` and verified the descriptor-pool and command-pool calls now receive distinct Vulkan create-info types.
- A follow-up source audit found the `ensureBuffer` forward declaration still described the old four-argument overload after adding the optional error channel. Aligned declaration and definition so early presentation calls and later per-path diagnostic calls resolve to the same five-parameter function.
- Android CI #51679375526 was cancelled while queued. #51679484214 is running on the command-pool rename but predates the `ensureBuffer` declaration fix. #51679571850 is queued from the current source containing both corrections and the GMC/HTP lock split.
- Android workflow restored to `workflow_dispatch` only after each manual trigger. No automatic push trigger remains.


### Final lock/lifetime audit after concurrency split
- All three presentation JNI entry points now read `gRuntime` under a brief `gMutex` lookup while retaining their shared Runtime lifetime lock. This prevents a race with first-time Runtime creation from the HTP path.
- Added explicit null guards before resetting per-path preprocessing diagnostics in both YUYV and YUV420 conversion entry points.
- Verified in source: every compute/presentation `vkQueueSubmit` and `vkQueuePresentKHR` is protected by `queueSubmitMutex`; device-idle presentation teardown/recreation holds that mutex; GMC command recording has no references to the preprocessing command buffer/fence; GMC and preprocessing error strings are separate; HTP releases `preprocessMutex` before synchronous HTP `Run()`.
- Important limitation: these changes remove native lock/resource serialization between GMC and HTP, but do not add a dedicated GMC worker or change Kotlin scheduling. Actual overlap requires independent caller threads and has not been measured. The next implementation step remains two preallocated preprocessing slots so frame N+1 can preprocess while frame N is in HTP inference.
- The current Android CI runs were triggered before the latest null-guard and presentation Runtime-lookup fixes. A fresh run is required for the exact latest source.


## 2026-12-25 — Two-slot Vulkan preprocessing and pipelined VisDrone inference

### Implemented
- Added two bounded preprocessing slots to the production Vulkan Runtime. Each slot owns its own VkCommandPool, VkCommandBuffer, VkFence, VkDescriptorSet, mapped input buffer and mapped output tensor buffer. Command pools and descriptor sets are no longer shared between the two frame-preparation operations.
- Added explicit slot states and checked transitions: FREE -> FILLING -> IN_FLIGHT -> READY -> READING -> FREE. Failed Vulkan command/fence paths poison the affected slot rather than reusing uncertain resources. Prepared tokens bind the slot to the exact source PTS and sequence number.
- Added YUYV and YUV_420_888 slot-preparation JNI APIs. HTP consumption verifies token, PTS and sequence; it copies the prepared tensor once into the FastRPC input, releases the slot immediately after that copy, and only then calls synchronous LiteRT HTP Run(). The NPU can therefore remain busy while the other Vulkan slot is prepared.
- GMC retains one serialized execution context with its own command pool/command buffer/fence and mutex. Its small result is copied into a per-frame Kotlin FloatArray before the next GMC invocation; no second GMC buffer set was added.
- No second Vulkan queue was introduced. Compute and GMC use the existing queue, with queueSubmitMutex covering only host submit calls. Fence waits occur outside that submit lock. Runtime lifetime is protected separately.
- Converted VisDroneDetector from one synchronized detect() transaction to PipelinedDetector: the existing preprocess executor performs GMC plus optional Vulkan tensor preparation; the existing inference executor consumes the prepared slot, runs HTP, decodes, samples P3 and updates the Rust tracker.
- Applied the existing detector cadence callback to PipelinedDetector preprocessing. GMC still runs on accepted CV frames even when YOLO is skipped or a preprocessing slot is unavailable; those frames still reach the tracker with their per-frame GMC result.
- LatestFrameProcessor now drops newer source frames before preprocessing while a prepared GMC frame is waiting for inference. It no longer replaces an already-preprocessed frame, because doing so would advance GMC history without delivering the corresponding warp to the tracker. Source-side latest-frame replacement remains bounded.
- Non-fatal HTP preparation/inference, decode and P3 failures are reported in diagnostics while the tracker still receives the current GMC update. GMC input failure resets GMC history and schedules tracker reset on the serialized inference stage.
- Added rolling performance diagnostics: completed-result throughput, p95 frame age, preprocess-stage occupancy and inference-stage occupancy. Per-frame VisDrone diagnostics also retain preprocess, GMC, HTP, decode, P3 and tracker durations.
- Added Test Lab-only opt-in for VK_LAYER_KHRONOS_validation with VK_VALIDATION_FEATURE_ENABLE_SYNCHRONIZATION_VALIDATION_EXT. The request is made before SurfaceView creation. Runtime checks whether the layer and required extensions are exposed; it reports ACTIVE_SYNC or an explicit unavailable/fallback status instead of assuming the layer is installed. Validation warnings/errors are collected and appended to inference diagnostics for the shared Test Lab archive.

### Validation status
- Implemented on feature/unified-vulkan-video. PR #22 remains Draft and unmerged; main unchanged.
- The previous Android CI #516798 passed before the two-slot/pipelined/validation changes and does not validate this implementation. A fresh Android CI run is required.
- Static source checks confirm JNI declarations match Kotlin APIs, two independent slot resources exist, slot PTS/sequence is verified, and the slot is released before synchronous HTP Run().
- Vulkan synchronization validation is requested by Test Lab but is only ACTIVE if the Android Vulkan loader exposes VK_LAYER_KHRONOS_validation plus the required extensions. Device availability has not been confirmed.
- Galaxy Z Fold 7 physical verification has not been performed. No overlap, throughput, p95 or validation-layer result is claimed as device-measured.


### Follow-up lock and validation audit
- Moved the legacy native YUV processing entry point off gMutex for its full GPU dispatch: it now holds the Runtime lifetime shared lock, performs a short Runtime lookup under gMutex, then serializes shared legacy buffers/command state with preprocessMutex.
- GMC timing/status queries and all six GMC configuration setters now acquire the Runtime pointer under gMutex and release the global lock before waiting on gmcMutex. Runtime lifetime remains protected while those operations run.
- Test Lab now starts its archive session before logging the synchronization-validation request, so the request/status is captured in the same diagnostic ZIP. If a Runtime already exists, the request is retained for the next Runtime creation.
- Android CI #51682611343: Rust tracker tests and AI Core/preprocess/YOLO unit tests passed; APK build failed on two C++ integration errors in the new slot/validation JNI code (literal escaped line breaks in the JNI block and one extra YUV420 slot-call argument). Both source errors have been corrected on the feature branch. This run does not validate the corrected HEAD; a fresh Android CI run is required.


## 2026-12-25 — UVC orientation heuristic audit (superseded)
- The earlier UVC-only aspect-ratio heuristic was not a valid orientation source and did not solve the all-source orientation issue. It has been removed from the current branch.
- Orientation must come from source metadata: CameraX ImageProxy rotation, MediaCodec track KEY_ROTATION, or an explicit UVC source orientation setting when one is available. Surface/source aspect-ratio comparison is not used to guess a rotation.
- The previous USB-only diagnostics-panel workaround did not restore the PR #20 shared diagnostics architecture. This regression was subsequently corrected in the shared diagnostics restoration section below.

## 2026-12-25 — Shared Vulkan detection overlay and source rotation contract
### Implemented
- Restored an Activity-owned detection overlay above the shared Vulkan SurfaceView. It consumes tracked detections (or YOLO candidates when no tracks are available) from the existing shared AI result and logs cv_overlay_applied with frame geometry and box counts.
- Overlay coordinates are transformed for the source rotation and mapped using aspect-fit geometry to match the Vulkan presentation viewport. Detector, GMC and tracker coordinates remain in native source space.
- Removed the UVC-only aspect-ratio rotation guess. The common Vulkan display path now passes each VideoFrame.rotationDegrees unchanged for both YUV420 and YUYV. MediaCodec already supplies track KEY_ROTATION; CameraX supplies ImageProxy.imageInfo.rotationDegrees. UVC remains 0° unless a real source orientation value is provided; it is not guessed from screen dimensions.
### Validation status
- Source changes committed to feature/unified-vulkan-video; PR #22 remains Draft and unmerged, main untouched.
- No Android build/CI result has yet validated this exact commit. No physical Fold 7 validation has been performed.
- Restored the PR #20 diagnostics ownership pattern: UVC fragment no longer attaches its own diagnostics panel or constructs a separate AI pipeline. It publishes USB device/mode/frame timing/CPU/temperature metrics to the Activity-owned common panel.
- USB, CameraX and MediaCodec now use the single Activity-owned SharedAiPipeline subscription to the shared frame router. UVC remains capture-only and publishes frames into that router; the Activity applies the same AI cadence and overlay path.
- UVC OPENED/CLOSED/clear lifecycle callbacks now reset and recreate the Activity-owned pipeline around disconnect/reconnect and format retry. A source-switch guard prevents a pending reconnect callback from restarting USB AI after switching to camera/file.
- The overlay is refreshed for every AI result, not throttled by the 500 ms diagnostics text refresh.
- The UVC fragment root is transparent so its capture-only host does not obscure the Vulkan SurfaceView.
- Remaining: validate the display rotation direction and overlay alignment on device for CameraX, file and UVC; verify USB source switching/reconnect with the shared Activity pipeline.


## 2026-12-25 — concurrent GMC and YOLO Vulkan stages
### Implemented
- Split the frame preprocessing orchestration into dedicated single-thread GMC and YOLO Vulkan workers. Both tasks are launched for the same retained source frame before either result is joined; the frame lease is not released until both tasks complete.
- GMC remains serialized across frames to preserve its temporal pyramid/point history. YOLO preprocessing remains independently serialized and uses the existing two-slot ownership state machine. PTS and router sequence validation are unchanged.
- The Vulkan device now requests up to two queues from the selected COMPUTE+GRAPHICS family. GMC submits on queue index 0; YOLO slot preprocessing submits on queue index 1 when the device exposes it. Devices exposing only one queue use an explicit same-queue fallback. Presentation candidates use queue index 0 and do not consume the YOLO queue.
- queueSubmitMutex still protects host access to Vulkan queue submission/presentation calls; it is not held while either stage waits on its own fence.
- Added per-slot YOLO timestamp queries and retained GMC GPU timestamps. The per-frame diagnostics now report queue separation, GMC/YOLO GPU intervals, measured overlap duration, and whether overlap was actually detected. Timestamp values are consumed/reset per frame to avoid stale reports.
- If GMC fails after YOLO has reserved a prepared slot, the slot is explicitly released before the tracker reset path returns.
### Validation status
- Implemented in source on feature/unified-vulkan-video; PR #22 remains Draft and unmerged; main unchanged.
- Static source checks confirm separate worker submission/join, independent queue selection where available, per-slot timestamp query creation/readback, and explicit one-queue fallback.
- Android compilation, native build, unit tests and CI have not yet validated this exact source state. No compile pass is claimed.
- No Galaxy Z Fold 7 physical-device run has been performed. Actual GPU overlap is not claimed until diagnostics show gmcYoloGpuOverlapDetected=yes on the device.


### GPU timestamp validity guard
- Added explicit per-stage query-result validity flags. A zero-valued hardware timestamp is no longer mistaken for an unavailable query; overlap is calculated only when both GMC and YOLO query reads succeeded for the current frame.
- This is a source-level instrumentation correction; it still requires Android native compilation and Fold 7 runtime confirmation.


## 2026-12-25 — prepared-frame wrapper compatibility fix
### Implemented
- The shared pipelined processor wraps prepared frames to carry the router-assigned sequence number. That wrapper is now represented by the explicit `DelegatingPreparedAiFrame` contract.
- VisDroneDetector unwraps metadata-only prepared-frame views before accessing its backend-owned PreparedFrame payload, while checking that wrapper and payload sequence numbers match.
- This preserves router sequence enforcement and prepared-slot ownership/close delegation; it does not bypass sequence checks or change YOLO, GMC, HTP, or tracker behavior.
### Validation
- Source-level cause confirmed against the on-device diagnostic: the prior concrete cast rejected `SequencedPreparedAiFrame` before inference.
- Android CI/unit tests for this correction are pending. No device retest has been performed.


## 2026-12-25 — restore robust video-file orientation metadata resolution
### Implemented
- MediaCodec file playback now resolves container orientation from both MediaExtractor track metadata and MediaMetadataRetriever. A non-zero container rotation takes precedence; track KEY_ROTATION remains the fallback.
- If the decoder publishes a non-zero KEY_ROTATION only in its output MediaFormat, the source adopts it and records the source in the shared log. A codec default zero never erases a non-zero container value.
- Diagnostics include extractor rotation, retriever rotation, selected rotation and provenance. The existing Vulkan presentation path receives the resolved frame rotation; no screen-aspect heuristic or hard-coded angle was introduced.
- The prepared-frame type fix is already present in this branch: VisDroneDetector unwraps DelegatingPreparedAiFrame and verifies sequence identity before accessing the backend-owned prepared payload.
### Validation
- Source changes only. Android/NDK build, unit tests and CI have not yet been run for this orientation update.
- No physical Galaxy Z Fold 7 verification has been performed. Vulkan viewport placement/orientation still requires visual confirmation; the existing presentation viewport remains centered FIT_CENTER and is not changed by this metadata fix.


## 2026-12-25 — Android CI #1606 for video orientation and prepared-frame fixes
### Validation passed
- Android CI run #1606 completed successfully for source snapshot `937e73228659b90883651b6b0d1ec2eca9fa5507`. Its application/source tree is the same as commit `8ffd029eb13f6ab2056f12809f1e7c85dc95c914`; the only temporary difference was enabling a branch-scoped push trigger to start the workflow.
- Passed: Python tooling validation and 41 Python tests; Rust tracker tests; AI core, preprocessing and YOLO unit tests; Production and Test Lab Release APK builds; native compile-command checks; Qualcomm HTP library packaging checks; Production/Test Lab tracker-binary parity checks.
- Artifacts uploaded: `DroneGCS-LiteRT-QNN-release`, `DroneGCS-Test-Lab-release`, and `DroneGCS-native-compile-commands`.
- The workflow was restored immediately after dispatch to manual-only `workflow_dispatch`; current branch head retains that manual-only configuration.
### Not verified
- No physical Galaxy Z Fold 7 test has been performed. Video-file rotation, viewport placement, USB presentation, detection overlay rendering and runtime stability remain unverified on hardware.
- CI success confirms compilation/tests and packaging only; it does not establish that the video orientation/position issue is visually fixed on device.

## 2026-12-25 — Fold-aware video viewport sizing

### Implemented
- Kept the video layer independent from Activity orientation and diagnostic-panel layout; no Activity orientation lock is introduced.
- Confirmed the production Vulkan presentation viewport uses the actual swapchain Surface extent and the source frame's post-rotation dimensions to calculate centered FIT_CENTER. The detection overlay uses the same source rotation and aspect-fit geometry.
- No fixed 16:9 viewport or source crop is introduced. Folded/unfolded display ratios are allowed to vary; the source aspect ratio is preserved.
- Added explicit layout/invalidation refresh for the video SurfaceView and detection overlay on Activity configuration changes, including video-file playback. Added viewport diagnostics on Surface size changes and configuration changes, including measured aspect ratio.

### Validation status
- Implemented in source on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- Source inspection confirms the native viewport and overlay both use dynamic aspect-fit geometry. Android build/CI for this follow-up is pending.
- No Galaxy Z Fold 7 folded/unfolded physical verification is claimed.


## 2026-12-25 — landscape home-screen scrolling

### Implemented
- The Test Lab home screen's outer Compose Column now uses a remembered vertical scroll state, so the complete screen can be scrolled in landscape and on the unfolded Fold display.
- Replaced the nested same-axis LazyColumn used for the short USB-device list with a regular Column. This avoids placing a vertically scrolling lazy list inside the newly vertically scrolling parent and keeps all lower action buttons reachable.
- No Activity orientation lock or video orientation behavior was changed by this UI fix.

### Validation status
- Source change committed on `feature/unified-vulkan-video`.
- Android build/CI and physical-device verification are pending; no build pass is claimed.


## 2026-12-25 — camera landscape presentation rotation

### Implemented
- Added an explicit landscape-only video target rotation. When the display is landscape, the video target follows landscape-left or landscape-right; when the display becomes portrait, the last landscape direction is retained (default landscape-left at startup). The Activity itself is not orientation-locked.
- CameraX ImageAnalysis uses this landscape target, updated before use-case rebinding after configuration changes.
- Added one presentation-boundary transform for every source: CameraX rotation (relative to its landscape ImageAnalysis target), video-file container/decoder rotation, and UVC source rotation are mapped from the retained landscape coordinate system into the current SurfaceView display coordinates.
- The same resolved transform is used by Vulkan video and the detection overlay. The AI frame's original source rotation and preprocessing contract are unchanged.
- Dynamic Surface dimensions and FIT_CENTER remain in force; no fixed 16:9 viewport, crop or stretch was introduced.
- Added diagnostics for source rotation, retained landscape target, SurfaceView display rotation and final presentation rotation, plus unit tests for portrait retention, both landscape directions and transform normalization.

### Validation status
- Implemented and committed on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- Unit tests and Android CI for this exact source state are pending. No compile or CI pass is claimed.
- No Galaxy Z Fold 7 visual verification has been performed. Camera, USB, file, folded and unfolded display orientation still require on-device confirmation.

## 2026-12-25 — retry Vulkan video Surface attachment

- **Implemented:** The shared video presentation worker now retries attaching the current valid Android Surface when a frame returns `NOT_READY`, instead of silently dropping frames indefinitely after an unsuccessful initial attach. Recovery outcomes are rate-limited in the diagnostic log. The live diagnostics panel now shows Vulkan presentation counts (`presented/dropped/failed`) alongside AI metrics.
- **Scope:** Presentation recovery/diagnostics only. No changes to UVC capture, frame routing ownership, VisDrone/HTP, GMC, Rust tracker, or AI cadence.
- **CI passed:** Pending; no build/test pass is claimed for this commit.
- **Physical device verified:** No. Galaxy Z Fold 7 USB video output still requires a fresh on-device check.


## 2026-12-25 — temporary Android CI push trigger
- Temporarily enabled a push trigger restricted to `feature/unified-vulkan-video` so the current branch can be built without enabling pushes on other branches.
- This is a CI-dispatch workaround only; it will be reverted to manual-only `workflow_dispatch` as soon as the build run is confirmed.
- CI result: pending; no build success is claimed.


### CI trigger attempt result
- The branch-scoped push trigger was enabled and then restored to manual-only; GitHub created no run for either trigger commit.
- Cause identified: `feature/unified-vulkan-video` is not the repository default branch (`main`). GitHub requires the workflow definition for push events to exist on the default branch, so a branch-only workflow edit cannot activate this push event.
- The default branch was not modified because the project constraint is to keep `main` unchanged. The current feature-branch workflow is back to `workflow_dispatch` only.


## 2026-12-25 — Android CI #1614 dispatched for landscape orientation and Vulkan Surface retry
- Temporarily changed only `.github/workflows/android.yml` on `main` to allow a push event from `feature/unified-vulkan-video`; no application code or merge was made to `main`.
- Enabled the same branch-scoped push trigger on the feature branch and triggered Android CI run #1614 (run ID `51734437117`), head `36b83568ad74f573ce77338c7f8b5e34e4aeeb39`.
- Immediately after GitHub confirmed the run existed, restored the normal `main` triggers and restored the feature branch workflow to manual-only `workflow_dispatch`.
- Current run state at documentation time: pending/queued; no jobs had started yet. CI pass is not claimed.
- The run's source snapshot includes the landscape presentation rotation, landscape home-screen scrolling, Vulkan `NOT_READY` Surface retry, and diagnostics counters. It does not establish physical Fold 7 verification.
- Temporary trigger commits on `main`: `12d4fcce` (enable) and `500a59ce` (restore). No source files or app behavior on `main` were changed.


## 2026-12-25 — fix CameraX rebind rotation compile error

- Implemented: corrected the CameraX rebind path to calculate `cameraDisplayRotationDegrees` from the active `landscapeVideoTargetRotationDegrees`; removed an out-of-scope `displayRotationDegrees` reference reported by CI run #1614.
- CI passed: pending a new Android CI run.
- Physical device verified: no; Fold 7 verification remains pending.


## 2026-12-25 — Android CI #1617 passed for landscape presentation and Surface retry

### CI passed
- Android CI run #1617 (51735957995) completed successfully. The Build Production and Test Lab release APKs job passed.
- The run built source snapshot 5eba213960e260e9100c331ac9e1b5944ac69735. Its only difference from the restored feature-branch HEAD f58d347a1ab05069a4a06683bf5c2c8df7907f4d is the temporary workflow push trigger; application source and build inputs are unchanged.
- Release APK artifacts uploaded: DroneGCS-LiteRT-QNN-release and DroneGCS-Test-Lab-release; native compile commands artifact also uploaded.
- The workflow was restored to manual-only workflow_dispatch immediately after the run was created. Current feature-branch workflow was re-read and contains only workflow_dispatch.

### Scope and limits
- This CI run covers the CameraX landscape rebind compile correction, landscape presentation transform, shared Vulkan presentation retry and current branch source.
- CI confirms build/tests and APK packaging; it does not confirm video output or orientation visually on a device.
- Physical Galaxy Z Fold 7 verification remains pending for CameraX, USB/UVC, file playback, overlay alignment, folded/unfolded viewport behavior and landscape home-screen scrolling.
- PR #22 remains Draft and unmerged. main application source remains unchanged.


## 2026-12-25 — принудительный landscape для видеорежима

### Сделано в коде
- В `CameraAiTestActivity` установлен `requestedOrientation = SCREEN_ORIENTATION_SENSOR_LANDSCAPE` при входе в экран просмотра видео.
- Android теперь получает прямое требование держать Activity и экран в landscape (обычный или обратный landscape); portrait-положение датчика не должно переключать видеорежим в portrait.
- Правило применяется к общему экрану просмотра для CameraX, USB/UVC и видеофайлов. Это именно блокировка ориентации Activity, а не только поворот текстуры/Surface.
- Предыдущий Surface/Vulkan transform оставлен без изменений до отдельного анализа, чтобы не смешивать исправление системной ориентации с геометрией изображения.
- AI, GMC, YOLO, HTP, tracker и cadence не менялись.

### Проверка
- Реализация записана в commit `a1ee129d50237757abb1e4b5f80ae7877a07b303`.
- CI: Android run #1620 (`51757875435`) запущен на snapshot `f7258e22a09bbc3bf1fed38989f630f9a90c385a`; на момент записи выполняется. После постановки run workflow восстановлен к `workflow_dispatch` only на feature branch и исходному `main`-only push trigger на `main`.
- Физическая проверка на Galaxy Z Fold 7: pending. Требуется проверить, что экран остаётся landscape при повороте телефона в portrait в режиме USB, CameraX и файла, а после выхода из видеорежима предыдущий экран снова управляет ориентацией.
- PR #22 остаётся Draft и не слит; `main` не изменялся.


## 2026-12-25 — UVC YUYV display color-metadata fallback

### Найденная причина в коде
- UVC callback публикует кадры YUYV в `sharedVideoFrameRouter`; CameraAiTestActivity подписан на тот же router и отправляет `PixelFormat.YUYV` в `presentYuyvFrame`. Значит, путь передачи кадров в UI существует.
- Native `presentVideoFrame` принимает для SDR shader только `colorStandard=0` (BT.601) или `1` (BT.709), а при значении `2` (`VideoColorMetadata.UNSUPPORTED`) возвращает `FAIL | Invalid video dimensions or color metadata` до Vulkan draw/present.
- UVC descriptor parser намеренно может выдавать `UNSUPPORTED` для неизвестных matrix/primaries/transfer. До исправления это могло оставлять чёрный экран при исправном USB capture и растущих frame counters. Точный фактический descriptor Fold 7 ещё не подтверждён пользовательским ZIP; добавлен runtime лог для подтверждения.

### Реализация
- Для отображения только добавлено нормализующее SDR-правило: сохранять BT.601/BT.709, неизвестный/unsupported стандарт отображать как BT.709 для HD (>=1280x720) и BT.601 для SD.
- Исходные `frame.colorStandard`, `fullRange` и `colorMetadataSource` не меняются и продолжают передаваться AI-конвейеру без подмены.
- Добавлен одноразовый лог `video_display_color_fallback` с исходным стандартом, выбранным стандартом и источником метаданных.
- `vulkan_video_flow` теперь включает формат, frame-slot counters и исходный/выбранный color standard, чтобы отделить проблему маршрутизации от ошибки Vulkan presentation.
- Добавлены unit tests для passthrough поддерживаемых стандартов и HD/SD fallback.
- Не менялись USB capture, формат YUYV, AI cadence, GMC, YOLO, HTP, Rust tracker или Vulkan shader.

### Проверка
- CI: Android run #1623 (`51758838708`) queued for snapshot `0f79c90f45422459360ea029277b6e957c6d4e43`; it will run after earlier feature run #1620 completes. Feature workflow is restored to `workflow_dispatch` only and `main` to its original `main`-only push trigger.
- Fold 7 physical USB display verification: pending.
- Отдельная принудительная landscape правка остаётся в том же feature branch; PR #22 Draft, `main` не содержит application changes.


## 2026-12-25 — USB YUYV presentation fallback wiring and image flip

### Implemented
- Fixed the YUYV display call to pass the already-resolved presentation color standard, matching the YUV_420_888 path. Previously the HD/SD SDR fallback was calculated and logged but accidentally bypassed for packed USB YUYV; unsupported source metadata could therefore still be rejected by native Vulkan presentation on every frame.
- Added a presentation-only 180° rotation offset. The same transform is used by Vulkan output and detection overlay; original frame rotation and AI input metadata remain unchanged.
- Added/updated unit tests for the 180° presentation transform and normalized angles.
- No changes to UVC capture, VisDrone inference, HTP, GMC, Rust tracker, AI cadence, or source-frame metadata.

### Validation
- Source changes committed on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; no application source change was made to `main`.
- Android CI for this exact source state: pending.
- Physical Galaxy Z Fold 7 USB display verification: pending. The user-provided panel confirms active UVC frames (about 30 FPS) but reports Vulkan `presented=0 / failed=450`; it does not include the native per-frame failure string. The YUYV color-standard bypass is a concrete code defect consistent with this failure pattern; runtime confirmation is still required.


## 2026-12-25 — correct sideways video after landscape Activity lock

### Implemented
- The previous presentation formula still subtracted the physical display rotation from a retained landscape target. With the Activity now locked to landscape, this double-applied Android's natural/display rotation and could leave 1920×1080 frames rotated sideways (90°/270°), even when source diagnostics reported rotation=0°.
- Presentation now uses the source/container rotation plus the requested 180° image flip only. It no longer applies the device display rotation a second time. This keeps 1920×1080 landscape video landscape and flips it without altering capture buffers or AI preprocessing metadata.
- Added the final presentation angle, landscape target and Surface display rotation to the visible diagnostics panel, so the effective transform is directly observable for file, camera and USB sources.
- Updated unit tests for locked-landscape behavior and display-rotation independence.
- No changes to UVC capture, MediaCodec decode, CameraX acquisition, VisDrone, HTP, GMC, Rust tracker or AI cadence.

### Validation
- Source committed on feature/unified-vulkan-video; PR #22 remains Draft and unmerged.
- Android CI and physical Fold 7 visual verification are pending.


## 2026-12-25 — correct landscape presentation direction (90° / 270°)

### Implemented
- Corrected the previous 180° image flip: presentation now combines the source/container rotation with the active landscape target selected by Android (90° or 270°). A source with rotation=0° is presented at 90° in landscape-left and 270° in landscape-right.
- The physical Surface rotation is not subtracted a second time. The target direction follows the retained landscape target and remains stable while Android reports a portrait transition.
- Vulkan presentation and the detection overlay use the same presentation-only angle. Source frame rotation and AI preprocessing metadata remain unchanged.
- This correction supersedes the earlier entry describing a fixed 180° flip. No changes to USB capture, MediaCodec, CameraX acquisition, VisDrone, HTP, GMC, Rust tracker or AI cadence.

### Validation
- Android CI #1629 (51776566809) succeeded, but built the earlier incorrect 180° transform and is not validation of this correction.
- Updated unit tests cover both 90° and 270° landscape directions, source-rotation composition and angle normalization. A fresh Android CI build is still required.
- Physical Galaxy Z Fold 7 verification remains pending; no visual pass is claimed.
- PR #22 remains Draft and unmerged; application changes stay on feature/unified-vulkan-video.


## 2026-12-25 — Vulkan presentation geometry diagnostics

### Implemented
- Extended the successful native Vulkan presentation result with the exact source dimensions, presentation rotation, post-rotation dimensions, swapchain extent, computed viewport size/origin, and source/surface aspect ratios.
- Appended that native geometry report to the existing rate-limited `vulkan_video_flow` event. It therefore travels in the same Test Lab diagnostic ZIP; no separate log or export was introduced.
- Diagnostic-only change: no viewport math, shader transform, source frame, AI input, detector cadence, VisDrone, GMC, HTP or Rust tracker behavior was changed.

### Validation
- Implemented on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` application source is untouched.
- Android CI/build and Galaxy Z Fold 7 visual verification are pending. This change gathers the exact dimensions needed to identify whether the portrait extent or aspect calculation causes the centered vertical compression; it does not yet claim the display defect is fixed.


## 2026-12-25 — Require Full HD 16:9 CameraX source

### Implemented
- CameraX ImageAnalysis now requires the exact 1920×1080 YUV_420_888 stream and a 16:9 aspect-ratio strategy; the previous closest-resolution fallback is removed.
- Before binding, Test Lab records the camera's advertised YUV_420_888 output sizes and explicitly rejects the camera mode if 1920×1080 is not advertised.
- After binding, the negotiated ImageAnalysis resolution is checked against exactly 1920×1080. A silent 1440×1080 downgrade can no longer be reported as a successful Full HD mode.
- The shared full-resolution frame remains the presentation source. The existing independent AI preprocessing crop and VisDrone/HTP path are unchanged.

### Validation status
- Implemented in source on `feature/unified-vulkan-video`.
- Android compile/CI not yet run; CameraX API compatibility and exact stream negotiation still require build validation.
- Galaxy Z Fold 7 runtime verification is pending. No device-level 1920×1080 result is claimed.


## 2026-12-25 — CameraX Full HD selector compile correction

### Validation
- Android CI run #1636 reached `:testlab:compileReleaseKotlin` and failed on the initial AspectRatioStrategy constructor/constants.
- Corrected the selector to the CameraX 1.5 API: `AspectRatioStrategy(RATIO_16_9, FALLBACK_RULE_AUTO)`; the independent resolution strategy remains exact 1920×1080 with no resolution fallback.
- No APK was produced by run #1636. The corrected source is awaiting a fresh Android CI build.


## 2026-12-25 — CameraX 16:9 constant compatibility correction

- **Implemented:** Corrected the CameraX aspect-ratio selector to use `androidx.camera.core.AspectRatio.RATIO_16_9`; `AspectRatioStrategy` supplies the fallback policy. The requested analysis resolution remains strict at 1920×1080 with `FALLBACK_RULE_NONE`, and the post-bind exact-size check remains in place.
- **CI passed:** Pending a new Android CI run. Previous run #1641 failed at `:testlab:compileReleaseKotlin` because `AspectRatioStrategy.RATIO_16_9` does not exist in the pinned CameraX API.
- **Physical device verified:** Pending; no Fold 7 validation is claimed.

## 2026-12-25 — Vulkan Surface transform and overlay geometry diagnostics

### Implemented
- Native successful-frame presentation diagnostics now include Android window dimensions, the exact VkSurfaceCapabilitiesKHR.currentTransform value used as VkSwapchainCreateInfoKHR.preTransform, and the existing source/rotated-source/swapchain/viewport geometry.
- The detection overlay now logs its actual View bounds, source dimensions, presentation rotation, computed FIT_CENTER rectangle, and scale whenever that geometry changes.
- Both events use the existing AppFileLogger session archive; no separate log or ZIP export was introduced.
- Diagnostic-only: no viewport formula, Surface transform, shader, source frame, overlay drawing coordinates, AI crop, detector cadence, VisDrone, GMC, HTP, or Rust tracker behavior was changed.

### Validation status
- Implemented on feature/unified-vulkan-video; PR #22 remains Draft and unmerged; main application source is untouched.
- Android CI/build pending. Physical Galaxy Z Fold 7 verification pending; no display fix or visual pass is claimed.


## 2026-12-25 — remove duplicate landscape rotation from Vulkan presentation

### Implemented
- Fixed the shared presentation rotation resolver: it now preserves the source/container rotation instead of adding the absolute Android landscape target (90°/270°) a second time.
- CameraX frames are already oriented relative to the active landscape target; UVC and file frames carry their own source/container rotation. Adding the absolute display target made a normal 1920×1080 frame appear portrait to Vulkan's aspect-fit calculation, producing a narrow centered viewport.
- Vulkan display and detection overlay continue to use the same resolved presentation rotation. AI source rotation, frame buffers, preprocessing crop, detector cadence, VisDrone, HTP, GMC and Rust tracker are unchanged.
- Added unit tests for zero-rotation landscape input, preservation of explicit source rotations and angle normalization.

### Validation status
- Source updated on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- Orientation-only Android CI runs #1652 and #1653 completed successfully, including Production and Test Lab APK builds and unit tests. Physical Galaxy Z Fold 7 visual verification remains pending.
- Galaxy Z Fold 7 visual verification is pending for USB/UVC, CameraX and video-file sources. The runtime geometry diagnostics already added to the same diagnostic ZIP can confirm the resulting viewport and overlay rectangle after installation.


## 2026-12-25 — remove legacy CPU/NEON YUV preprocessing paths

### Implemented
- Removed the unused Kotlin per-pixel YUV reader/letterbox implementation, including its CPU RGB conversion and interpolation path.
- Removed the legacy native scalar/NEON YUV preprocessor and its JNI entry points.
- Removed the legacy native source/header and its CMake compilation/linkage.
- Reduced `NativeYuvPreprocessor` to a native Vulkan/HTP runtime loader; it no longer exposes CPU or NEON conversion methods.
- Kept the active VisDrone pipeline unchanged: YUYV and YUV_420_888 enter Vulkan preprocessing, then the prepared tensor is copied once to FastRPC and inferred on HTP. Vulkan errors remain explicit; no compute backend switch was added.
- Did not change GMC, Rust tracking, detection cadence, camera/UVC capture, display orientation, or AI crop.

### Validation status
- Source changes are on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged. No application source changes were made to `main`.
- CI #1665 passed AI core/preprocessing/YOLO unit tests and built both APKs, but its final compile-command audit failed because the workflow still expected the deleted CPU source. The allowlist is corrected; latest full validation is queued as #1677.
- Fold 7 runtime verification of USB/UVC, CameraX and video-file paths remains pending.


### Additional audit — managed TensorBuffer qualification
- Removed the dormant managed YUV420 qualification entry point that converted YUV with the old CPU/NEON implementation before HTP.
- The managed Vulkan YUV420 qualification entry point now accepts only route 1: Vulkan preprocessing followed by exactly one tensor copy. Staging-copy and NEON-copy variants are rejected. This is a separate qualification API; production inference uses the strict FastRPC-only session.
- The active VisDrone production path remains the prepared Vulkan slot → one FastRPC copy → HTP path.

- The native YOLO score-reducer is used by YoloDecoder; it was restored after tracing that call site. The VisDrone profile now requires native score reduction and fails explicitly rather than switching to Kotlin score scanning when the native reducer is unavailable.


### Strict VisDrone output decoding
- Added `LetterboxTransform` as geometry-only metadata; removed CPU RGB letterbox/pixel conversion remains deleted.
- Restored the native score-reduction kernel required by the active YoloDecoder call site.
- The VisDrone profile uses the default strict native score-reduction policy. Unsupported output layout or native reducer failure raises an explicit error instead of entering the Kotlin score-scanning branch.
- Generic decoder configurations remain available for isolated tests; the active VisDrone production profile is strict.

- Made native score reduction the default for `YoloDecoderConfig`; generic Kotlin score scanning is now an explicit opt-in used only by generic decoder unit tests. The VisDrone production profile explicitly keeps strict native mode.

- Restricted the generic Kotlin score-scanning path to an internal test-only opt-in. Production modules cannot enable it; the default decoder now fails explicitly if native score reduction is ineligible or unavailable. Added a unit test proving unsupported production layout is rejected instead of falling back.

- Removed the unused non-strict HTP initializer that allowed the managed allocator to select DMA-BUF. Only explicit FastRPC initializers remain exposed to Kotlin; the active VisDrone session continues to use the FastRPC+P3 initializer.

- The native HTP session constructor is now FastRPC-only internally: it requires FastRPC support, explicitly allocates a FastRPC TensorBuffer, verifies the returned type, and obtains only the FastRPC handle. The former automatic FastRPC/DMA-BUF selection has been removed from the persistent inference session.

- Updated the native compile-command audit to expect only active Vulkan translation units and the required native YOLO score reducer; the deleted legacy `yuv_preprocessor.cpp` is no longer required by CI.

- The restored NEON score reducer is the required native post-HTP candidate-score reduction stage for the active VisDrone output contract; it is not a fallback for Vulkan preprocessing, HTP inference, or GMC. Production decoding fails if that native stage is unavailable.


## Этап 2026-12-25 — повторное исправление Vulkan video orientation

### Причина по live-логу Fold 7
- Video file выдаёт `1920x1080`, source rotation `0°`, landscape target `90°`, Surface rotation `90°`, но приложение передавало в Vulkan presentation rotation `0°`.
- Предыдущая правка нормализовала source rotation, но не компенсировала Vulkan/Android Surface pre-transform. Поэтому frame aspect/UV оставались в source orientation, а presentation engine дополнительно применял transform Surface.

### Изменено в коде
- `resolveLandscapePresentationRotationDegrees` теперь вычисляет эффективный угол как source rotation минус rotation Surface pre-transform (нормализованный угол).
- Один и тот же resolver применяется к Vulkan display и detection overlay; исходные frame metadata и AI preprocessing не меняются.
- Добавлены unit tests для Surface 90°/270°, composition с source rotation, identity transform и нормализации углов.
- Изменены только presentation rotation helper, его вызов в Test Lab Activity и тесты. Capture, decoder, AI cadence, VisDrone, HTP, GMC и Rust tracker не менялись.

### Статус проверки
- Implemented: изменения записаны в feature branch.
- CI: ожидает запуска; build/test пока не подтверждены.
- Physical device: требуется повторная проверка video file, UVC и CameraX на Fold 7. До этого исправление не считается подтверждённым на устройстве.
- PR #22 остаётся Draft; merge не выполнялся.


## 2026-12-25 — shared live Vulkan presentation diagnostics

### Implemented
- Connected the existing source-diagnostics panel to the common Vulkan presentation drain, not only the UVC-specific diagnostics callback.
- Video-file, CameraX and UVC frames now publish source type, pixel format, frame dimensions, source rotation, effective presentation rotation, presented/dropped/failed counters, and the native presentation result. When the native result contains swapchain/viewport geometry, that geometry is visible in the panel as well.
- UI updates are throttled to at most once per second; frame presentation remains on its existing executor and the UI update is posted asynchronously.
- The same native report continues to be written to the existing rate-limited `vulkan_video_flow` event and therefore the same diagnostic ZIP. No separate log or export was introduced.
- No changes to presentation rotation math, viewport math, shader transforms, source buffers, AI scheduling/cadence, VisDrone, HTP, GMC or Rust tracking.

### Validation status
- Implemented on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` remains untouched.
- Android CI/build: pending.
- Physical Galaxy Z Fold 7 verification: pending. This change makes the native geometry report visible for file/CameraX/UVC; it does not claim that the squeezed/upside-down image is fixed.

## Этап 2026-12-25 — обязательные раздельные Vulkan compute queues

### Сделано в коде
- В production Vulkan runtime зафиксирован контракт: только queue family 0; она обязана иметь минимум две очереди с `VK_QUEUE_COMPUTE_BIT`.
- Queue family 0 / queue 0 назначена GMC; queue family 0 / queue 1 назначена YOLO preprocessing.
- Удалён shared-queue fallback: `preprocessQueue` больше не инициализируется как GMC queue, а любой preprocessing submit отправляется только в queue 1.
- После `vkCreateDevice` проверяются оба `VkQueue` handle: если любой null или handles совпадают, runtime завершается с явной ошибкой.
- Если family 0 отсутствует, не имеет compute capability или предоставляет меньше двух очередей, Vulkan runtime завершается с понятной ошибкой. Другие families не используются для обхода обязательного контракта.
- При наличии третьей очереди family 0 / queue 2 предпочтительна для presentation. Если её нет, сначала выбирается отдельная graphics/present family; только presentation может использовать GMC queue 0 как последний вариант. GMC и YOLO всегда остаются раздельными.
- Диагностика swapchain и GPU timings показывает доступное число очередей family 0, запрошенное число, индексы GMC/YOLO и фактическую presentation family/index.
- Native code commits: `fefbabcb3bb5a3c5f9afa978893b74d46529ba51`, `7afbb2cb69dc8594151d809a516edae5afd8137a`, `438f997e1fdaa56ae17bb055ef2a614e0c45c38d`.
- Regression guard: `d97bec57d17ce5904b1d7c2990cd6571899e1cb6`; CI wiring: `d9ecdea6f351e780fc2614d1b23ddf060594abde`. Workflow restored to manual-only after triggering run #1683.

### Статус проверки
- Implemented: изменения внесены в `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp`.
- CI: Android CI #1683 (`51831772521`) запущен на исходнике с queue-contract regression guard; сам guard и Python syntax validation уже завершились успешно. Полная Android/NDK сборка ещё выполняется.
- Physical-device verified: **не подтверждено**; на Galaxy Z Fold 7 ещё нужно проверить runtime diagnostics и фактические family 0 queue properties.
- Source audit: GMC submit использует queue 0; YOLO preprocessing submit использует queue 1; ожидания fence не выполняются под queue-submit mutex. Отдельные command pools/buffers/fences сохранены.
- Между этими задачами нет общего GPU output buffer: обе задачи используют собственные execution resources. Поэтому межочередная semaphore dependency не добавляется там, где нет producer→consumer зависимости; host queue calls остаются externally synchronized, а завершение каждой задачи подтверждается её fence.


## 2026-12-25 — compose Vulkan shader and Surface transforms for video geometry

### Implemented
- Corrected the shared native presentation geometry calculation. The shader rotation counter-transforms the Android Surface orientation, while the Vulkan presentation engine applies the swapchain `currentTransform`; viewport aspect must therefore use their composed angle, not the shader angle alone.
- For the reported Fold 7 case (shader rotation 270°, Vulkan currentTransform ROTATE_90), the composed display rotation is 0°. The viewport now uses the original 1920×1080 landscape geometry instead of the erroneous 1080×1920 portrait geometry.
- Added explicit transform decoding for Vulkan IDENTITY/ROTATE_90/ROTATE_180/ROTATE_270. Unsupported/mirrored transform values fail visibly instead of producing guessed geometry.
- Native presentation diagnostics now include shader rotation, surface-transform rotation and composed display rotation.
- Added regression-guard checks for composed-transform geometry. GMC/YOLO queue assignment and submit paths were not changed: Family 0 Queue 0 remains GMC and Family 0 Queue 1 remains YOLO preprocessing.

### Validation status
- Implemented on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- Static source/guard and Android CI validation are pending.
- Physical Fold 7 visual verification and measured GMC/YOLO GPU overlap remain pending. The existing diagnostic reports separate queues but currently measures zero GPU overlap; this change does not claim that overlap is fixed.


## 2026-12-25 — correct displayed image rotation direction

### Implemented
- Corrected the actual presentation rotation passed by the shared video presentation drain to the Vulkan YUV420/YUYV display shader: surface rotation is now composed in the same direction (addition), not inverse direction (subtraction).
- For the reported source rotation 0° and Surface rotation 90° case, the shader now receives 90° instead of 270°. This changes the rendered image itself, not only diagnostic text. The same resolver feeds the detection overlay so image and overlay geometry remain aligned.
- Updated rotation unit tests for 90°/270° direction and source-angle composition. AI/source frame metadata, capture, viewport geometry calculation, queue assignment, VisDrone, GMC, HTP, Rust tracker and detector cadence are unchanged.

### Validation status
- Implemented on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- Unit tests and Android CI: pending.
- Physical Galaxy Z Fold 7 visual verification: pending; the next live video-file/UVC/CameraX run must confirm the image is upright and correctly fitted.


## 2026-12-25 — Разделение host-синхронизации Vulkan очередей

### Сделано в коде
- Удалён общий `queueSubmitMutex`, который сериализовал вызовы `vkQueueSubmit` GMC, YOLO и presentation даже для разных `VkQueue`.
- Введены отдельные host mutex для GMC queue 0, YOLO queue 1 и presentation. Выбор mutex для submit/present выполняется по фактическому `VkQueue` handle: если presentation использует тот же handle, что compute queue, он корректно разделяет именно его mutex.
- Операции `vkDeviceWaitIdle` и перестройка swapchain берут все три queue mutex в deadlock-safe порядке, чтобы не допустить submit во время lifecycle-операции. Обычные submit/fence waits не удерживают чужие queue mutex.
- Добавлены отдельные host-метрики для GMC и YOLO: ожидание queue lock, длительность вызова `vkQueueSubmit`, ожидание собственного completion fence.
- Исправлена некорректная метрика перекрытия: базовые Vulkan timestamp query values разных очередей нельзя напрямую сравнивать без калиброванной общей временной шкалы. Теперь длительности каждой очереди остаются раздельными, а cross-queue overlap явно помечается `unavailable`, а не выдаётся ложный ноль/положительный результат.
- Обновлён статический guard очередей: проверяет отдельные mutex, выбор по handle и запрет общего mutex.

### Проверка
- Implemented: изменения внесены в `feature/unified-vulkan-video`; source commit: 95231d3623fe22ed0ceaaa3224533753df91daa6; guard commit: 33fd14753ebe85d5cc585e9d4702d6a80a00c31e.
- CI passed: ожидает новой Android CI сборки; пока не подтверждено.
- Physical-device verified: нет. Требуется запуск на Galaxy Z Fold 7 и сравнение `gmcQueueLockWaitMs`, `yoloQueueLockWaitMs`, submit/fence timings; реальное GPU overlap пока не измеряется, пока не добавлена/подтверждена калибровка timestamp clock domain.


## 2026-12-25 — Fullscreen video and exact detection-overlay geometry

### Сделано в коде
- Vulkan presentation переключён с `FIT_CENTER` на aspect-preserving `CENTER_CROP`: viewport масштабируется до заполнения всего swapchain, а scissor обрезает только выход за экран. Пропорции кадра не растягиваются; для широкого Fold часть исходного изображения по вертикали будет обрезана, как у обычного fullscreen video.
- Native report теперь помечает `fit=CENTER_CROP` и отдаёт точные `swapchain`, `viewport`, `viewport_origin` и `composed_display_rotation`.
- Detection overlay больше не рассчитывает собственный FIT_CENTER прямоугольник. Он использует геометрию, фактически применённую Vulkan, включая composed rotation, fractional viewport values и масштаб между swapchain pixels и Android View pixels.
- Рамки обрезаются границами view вместе с видеокадром. Если native geometry не получена или размеры source не совпадают с AI frame, overlay не рисует потенциально неверные рамки.
- Добавлена проверка Vulkan viewport bounds до отправки draw command; при неподдерживаемой геометрии возвращается явная ошибка, а не искажение изображения.
- Статический queue/presentation guard расширен проверками CENTER_CROP.

### Проверка
- Implemented: native presentation commit `a8f0c9ae8434e7d53a3354f446a0751f0a545703`; overlay commits `6805faa9d83aae4134f7912e4f3fa44b802a02c1`, `ab0a259dbf6012b9f7a2c550222ecb93230a601`; guard commit `fcc57e8162eb608495a9032b71c6481e3361cbf2`.
- CI passed: ожидает отдельной Android CI сборки; не подтверждено.
- Physical-device verified: нет. На Galaxy Z Fold 7 нужно проверить fullscreen crop и совпадение рамок на USB/UVC, CameraX и видеофайле.


## Этап 2026-12-25 — единый display transform и overlay

- Ветка: `feature/unified-vulkan-video`; PR #22 остаётся Draft, `main` не изменяется.
- В Kotlin display shader теперь получает только rotation исходного кадра. Поворот Android Surface не применяется повторно в приложении: swapchain `currentTransform` остаётся единственным системным transform.
- Native Vulkan уже рассчитывает `CENTER_CROP` по итоговой композиции source rotation + swapchain transform. При Surface 2520×1080 и итоговой ориентации 180° для источника 1920×1080 ожидается viewport около 2520×1417 с origin около 0,-168, а не FIT_CENTER 1920×1080 с боковыми полями.
- Overlay продолжает использовать native-reported composed rotation и точные viewport bounds; source-space detection boxes и AI metadata не изменяются.
- Добавлены unit tests: surface transform не должен менять shader source rotation.
- Implemented: изменение Kotlin rotation policy и тестов.
- CI passed: pending; Android build не запускался в рамках этой записи.
- Physical-device verified: pending; Fold 7 визуальная проверка обязательна.


## Этап 2026-12-25 — максимальное разрешение CameraX и high-resolution video

### Сделано в коде
- CameraX Test Lab теперь выбирает максимальный по числу пикселей размер из Camera2 `YUV_420_888` output sizes; ограничение 1920×1080 и принудительное 16:9 удалены.
- CameraX получает точный выбранный размер через `ResolutionStrategy.FALLBACK_RULE_NONE`. После bind фактический размер сверяется с выбранным максимумом; несоответствие приводит к явной ошибке, без тихого downgrade.
- Добавлен unit test выбора максимального YUV-размера, включая случай, когда максимальный размер имеет другое соотношение сторон.
- Vulkan presentation staging limit увеличен с 16 MiB до 64 MiB для high-resolution YUV/YUYV. Дополнительно остаётся проверка фактического `maxStorageBufferRange` выбранного GPU; превышение завершается явной ошибкой.
- `VirtualVideoSource` уже конфигурирует MediaCodec исходным `MediaFormat` без заданного output downscale и публикует реальные размеры декодированного `Image.cropRect`; отдельный искусственный лимит 1080p в этом пути не обнаружен. Сохраняется фактический decoded-frame size в диагностике.

### Статус проверки
- Изменения записаны в `feature/unified-vulkan-video`; Android CI для этих коммитов ещё не запускался.
- Unit tests добавлены, но пока не выполнены.
- Galaxy Z Fold 7 физическая проверка максимального CameraX потока и high-resolution video не выполнялась.
- `main` не изменялся; PR #22 остаётся Draft.


### Follow-up test wiring
- Выбор максимального CameraX размера вынесен на чистые Kotlin value-типы, чтобы unit tests не зависели от Android framework stubs.
- Manual Android CI дополнен запуском `:testlab:testDebugUnitTest`; автоматические push/PR triggers не добавлялись.


## Этап 2026-12-25 — единый CENTER_CROP и точные рамки объектов

### Сделано в коде
- Подтверждён единый native Vulkan presentation path: CameraX, USB/UVC и видеофайлы подают кадры в один renderer; native viewport вычисляется только по правилу `CENTER_CROP` и явно возвращает `viewport`, `viewport_origin`, `swapchain` и composed rotation.
- Режим `FIT_CENTER` в этом пути отсутствует. Экран всегда заполняется; области кадра вне видимой области crop не показываются.
- Вычисление координат рамок вынесено в общий pure Kotlin mapper. Он использует исходные normalized source-frame boxes, composed source+swapchain rotation и точный viewport из native Vulkan report, затем клиппит рамки по границам видимой области.
- Overlay не меняет AI boxes, YOLO crop, tracker или detector metadata. Геометрия сбрасывается при изменении Surface и обновляется по фактическому успешному Vulkan presentation report.
- Добавлены unit tests для 0/90/180/270 градусов, CENTER_CROP viewport, частично видимых и полностью обрезанных объектов, а также несовпадения размеров source frame.

### Статус проверки
- Код и unit tests добавлены в `feature/unified-vulkan-video`.
- Android CI для этой ревизии ещё не запускался; тесты пока не подтверждены выполнением.
- Визуальная проверка рамок на Galaxy Z Fold 7 ещё не выполнялась.
- `main` не изменялся; PR #22 остаётся Draft.

### Cross-queue GPU overlap measurement (2026-12-25)
- Source audit confirmed that VisDroneDetector submits GMC and YOLO tensor preprocessing to independent single-thread workers for the same retained frame; each worker waits only for its own queue fence. GMC temporal order remains serialized.
- Vulkan core timestamps alone are not sufficient to compare timestamps from separate queues/submissions. The native runtime now enables `VK_EXT_calibrated_timestamps` or `VK_KHR_calibrated_timestamps` when the selected Vulkan 1.1+ device advertises one.
- When that extension is enabled and both query sets are valid, diagnostics compute the intersection of the GMC and YOLO GPU timestamp intervals. Otherwise overlap is explicitly `unavailable` with a reason; no zero-overlap claim is emitted.
- This is diagnostics-only and does not alter queue selection, scheduling, GMC, YOLO, HTP, or fallback policy. The mandatory Family 0 Queue 0/1 contract remains unchanged.
- The display subscriber uses a separate presentation executor and latest-frame slot; presentation polls its own fence with zero timeout and drops a busy frame rather than waiting on AI work.
- Source changes are not yet compiled or CI-tested. No Fold 7 validation or measured positive GPU overlap is claimed.


## CI guard correction — calibrated cross-queue overlap (2026-12-25)

- **Implemented:** Updated `scripts/check_vulkan_queue_contract.py` to validate the current overlap diagnostics (`crossQueueTimestampsComparable`, `gmcYoloGpuOverlapMeasured`, and the dynamic unavailable reason) instead of requiring the obsolete hard-coded `uncalibrated-cross-queue-timestamps` string. No runtime queue selection, scheduling, GMC, YOLO, or HTP behavior changed.
- **CI passed:** Pending a new Android workflow run.
- **Physical-device verified:** Not verified; no new Fold 7 run was performed.
- **Previous CI failure:** Android CI run #1691 stopped at “Enforce mandatory Vulkan compute queue separation” because the static guard still expected the old diagnostic literal. Android/Gradle compilation did not start.


## Test Lab Kotlin compile fix — detection overlay setter (2026-12-25)

- Implemented: corrected the two stale `DetectionOverlayView.setDetections` calls in `CameraAiTestActivity.kt` to match the current three-argument signature. No AI cadence, detector, tracker, Vulkan queue, or presentation geometry behavior changed.
- CI passed: pending a new Android workflow run. Previous run #1692 passed the Vulkan queue guard, dataset audit, VisDrone packaging checks, resource mirroring, QAIRT/LiteRT staging, and Rust tracker tests; it then failed at `:testlab:compileDebugKotlin` on the two extra arguments.
- Physical-device verified: not verified.


## ARMv7 native compile fix — timestamp interval intersection (2026-12-26)

- **Implemented:** Replaced the signed __int128 interval intersection in vulkan_yuv_preprocessor.cpp with overflow-safe branch arithmetic over non-negative durations. This preserves the timestamp overlap calculation while compiling on 32-bit ARM/armeabi-v7a; no queue, scheduling, GMC, YOLO, HTP, or fallback behavior changed.
- **CI passed:** Pending a new Android workflow run. Previous run #1693 passed queue-contract and dataset checks, VisDrone packaging, resource mirroring, QAIRT/LiteRT staging, Rust tracker tests, and AI unit tests; native compilation then failed because NDK Clang does not support __int128 for the ARMv7 target.
- **Physical-device verified:** Not verified; no new Fold 7 run was performed.


## Vulkan video presentation rotation/crop consistency fix (2026-12-26)

- **Implemented:** The native presentation viewport was sized from `composedDisplayRotationDegrees` (source rotation plus Vulkan surface transform), but the fragment shader still received only the source `rotationDegrees`. The shader therefore sampled an unrotated landscape frame through a portrait-sized CENTER_CROP viewport, producing a narrow central strip enlarged across the screen. The shader now receives the same composed rotation used by viewport geometry. Diagnostics now report source and shader rotations separately.
- **CI passed:** Pending a new Android workflow run. This is a native C++/GLSL presentation-path change; no detector, GMC, tracker, HTP, AI crop, or scheduling behavior changed.
- **Physical-device verified:** Not verified. The reported Fold 7 log is the pre-fix observation; a new on-device run is required to confirm upright orientation, full-frame composition, and image quality.


## Vulkan presentation transform separation — all video sources (2026-12-26)

- Implemented: unified native Vulkan presentation now keeps swapchain `preTransform=IDENTITY` when the surface advertises identity support. Android applies its current surface transform after rendering; the video shader and CENTER_CROP geometry use only the source frame rotation. This prevents a display/surface rotation from changing a landscape source into a portrait crop. If identity preTransform is unsupported, swapchain creation now fails explicitly instead of presenting a wrongly rotated/zoomed image.
- Scope: shared native `presentVideoFrame` path, so the correction applies to CameraX/phone camera, USB/UVC, and decoded video files. CENTER_CROP remains enabled. No AI crop, YOLO, GMC, tracker, HTP, scheduling, or queue-parallelism changes.
- CI passed: pending a new Android workflow run.
- Physical-device verified: not verified; retest all three source types on Fold 7 after CI succeeds.


## CI guard alignment — Vulkan identity pre-transform (2026-12-26)

- Implemented: replaced the obsolete CI invariant that required surface rotation to be composed into shader UV rotation. The guard now requires swapchain `preTransform=IDENTITY`, source-only shader rotation, and explicit failure when identity preTransform is unsupported. Corrected the runtime diagnostic from the stale `swapchain_pre_transform=currentTransform` label to `IDENTITY`.
- CI passed: pending a fresh Android workflow run; run #1696 failed in the static contract guard before Android/Gradle compilation.
- Physical-device verified: not verified.

## Video-file playback progress surfaced before first AI result (2026-12-26)

- Implemented: the video-file playback loop now refreshes the diagnostics panel at first published frame and then at most twice per second. It displays MediaCodec decoded/published frame counts, PTS, Vulkan presented/dropped/failed counters, and detector initialization stage before the first AI result. This is UI/observability-only; decoder format, PTS pacing, frame ownership, AI cadence, Vulkan queues, and no-fallback policy are unchanged.
- CI passed: pending; Android workflow remains manual-only and was not triggered.
- Physical-device verified: not verified. A short playback test and diagnostic ZIP are still required to identify why the file stream freezes.


## Vulkan video presentation: keep SUBOPTIMAL frames visible (2026-12-26)

- **Implemented:** The shared native video presenter no longer invalidates and destroys the swapchain when `vkAcquireNextImageKHR` or `vkQueuePresentKHR` reports `VK_SUBOPTIMAL_KHR`. A suboptimal acquire is still used for rendering; a suboptimal present is counted as a presented frame. Both states are exposed as `acquire_suboptimal` and `present_suboptimal` in the native `PRESENTED` report. Immediate recreation remains reserved for `VK_ERROR_OUT_OF_DATE_KHR`; surface-lost and other errors retain explicit handling.
- **Overlay path:** Successful presentation now returns the geometry report, allowing the existing overlay path to update `PresentationViewportGeometry`. AI results continue to update detections independently; existing `cv_overlay_applied` and `video_overlay_geometry` diagnostics record boxes and mapped geometry.
- **Scope:** Native shared presentation only. No changes to VisDrone, HTP, GMC, Rust tracker, AI cadence, compute queue separation, source adapters, or fallback policy. `main` is untouched; PR #22 remains Draft.
- **CI passed:** Pending; no workflow run was started. Android/NDK compilation and native checks have not yet been run.
- **Physical-device verified:** Not verified. A new Fold 7 test must confirm nonzero presented frames, live video, and visible boxes.

## External-display Vulkan recovery and overlay diagnostics (2026-12-26)

### Implemented
- The shared video presenter now reports the exact Vulkan operation/result when acquire or present returns `VK_ERROR_OUT_OF_DATE_KHR`, together with swapchain extent, Android native-window extent, requested surface dimensions, current surface transform, and acquired image index where applicable. This replaces generic recreation messages that concealed whether acquire or present invalidated the swapchain.
- The clear-frame qualification entry point now follows the same `VK_SUBOPTIMAL_KHR` policy as normal video presentation: suboptimal acquire/present is accepted as a presentable frame and reported separately; only `VK_ERROR_OUT_OF_DATE_KHR` requests immediate recreation.
- `DetectionOverlayView` now logs its actual Android View size, source dimensions, swapchain dimensions, number of boxes received, number mapped to visible rectangles, and number not visible. It explicitly records missing presentation geometry, source/swapchain mismatch, and view-size changes. Repeated identical diagnostics are suppressed.
- No changes to detector cadence, VisDrone, HTP, GMC, Rust tracker, compute queue selection/separation, frame routing, or fallback policy.

### Validation status
- Implemented on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- CI passed: pending; no workflow was dispatched. Android/Kotlin and NDK compilation have not been run for this revision.
- Physical-device verified: not yet. The next external-screen run must capture the exact acquire/present Vulkan result and `video_overlay_mapping` event. The unfolded-screen result supplied by the user confirms the working reference path (286 presented, 3 dropped, 80 YOLO boxes, visible overlay).

## One-time CI trigger (2026-12-26)
- A single push-triggered Android CI run was requested for `feature/unified-vulkan-video` after the external-display Vulkan recovery and overlay diagnostics changes.
- The workflow push trigger is temporary and will be removed immediately after the trigger commit; the workflow returns to manual-only (`workflow_dispatch`).


## Native UVC frame ingress — remove Kotlin full-frame copy (2026-12-26)

### Implemented
- Replaced the Kotlin ByteBuffer.allocateDirect pool and buffer.put(view) YUYV copy with a three-slot native-owned frame pool in dronegcs_yuv_preprocess.
- JNI validates the callback-scoped direct buffer range, performs one bounded native memcpy into a reusable native slot, and returns a direct ByteBuffer view. No frame payload is copied by Kotlin.
- The slot remains leased through the shared VideoFrameRouter fan-out and is released only when the source frame's final lease closes. Slot exhaustion and allocation failure reject the frame explicitly; there is no fallback path.
- Added a 32 MiB per-frame bound and capture diagnostics identifying copy_path=native_memcpy_to_bounded_slot and kotlin_payload_copy=no.
- Scope is UVC source ingress only. CameraX, MediaCodec, presentation geometry, Vulkan queue assignment, GMC, YOLO, tracker, HTP, and AI cadence are unchanged.
- This is not zero-copy: one native memcpy remains from callback-scoped UVC memory into a retained native slot. Vulkan upload remains a separate existing stage.

### Validation status
- Implemented: committed on feature/unified-vulkan-video; PR #22 remains Draft and unmerged; main unchanged.
- CI passed: Android CI #1704 (run 51925956420) completed successfully on the source tree containing this change. Kotlin/AI unit tests, native NDK compilation, both Release APK builds, native compile-command inspection, HTP packaging and tracker parity all passed. Artifacts: Test Lab APK 17903701569; Production APK 17902904098; native compile commands 17903676587.
- Physical-device verified: not verified. Fold 7 USB retest must confirm stable capture, no slot starvation, video presentation, detections/overlay, and compare callback overhead/app CPU before and after.


## Native UVC pool allocation fix after CI #1702 (2026-12-26)

- CI #1702 reached NDK compilation and failed only in vulkan_yuv_preprocessor.cpp: the target is built with -fno-exceptions, so try/catch around std::vector::resize was rejected by Clang.
- Replaced vector growth with bounded unique_ptr storage allocated using new (std::nothrow); slot capacity is retained for reuse. Native memcpy, lease lifetime, three-slot bound and Kotlin no-copy path are unchanged.
- Added a static CI assertion that native slot allocation remains exception-free.
- CI passed: Android CI #1704 (run 51925956420) completed successfully after this exception-free allocation fix and the corrected static guard. Physical-device verified: not verified.

- CI #1703 stopped at the newly added static guard because its direct-buffer assertion still expected vector::data() after the exception-free storage change to unique_ptr::get(). Corrected the guard; the C++ compile step was not reached in #1703.


## CameraX maximum-resolution GMC correction (2026-12-26)

### Root cause
- Fold 7 CameraX reports 4080x3060 YUV_420_888. Native GMC previously used a fixed 1/2-size analysis grid (2040x1530 = 3.12 MP) and rejected anything above 2 MP in runGmcCornerPipeline(), before Vulkan GMC dispatch. JNI converted that failure into the generic "gpuTimestamp=failed" / "GPU GMC failed" result; detector/tracker work was then skipped/reset.
- The display and CameraX capture were not the failure: capture ran at ~59 FPS, Vulkan presentation succeeded, and the W8A8 HTP invocation reported ~0.9 ms.

### Implemented
- Keep the existing half-resolution GMC grid unchanged for sources whose half-size is <=2 MP.
- For larger sources, choose the largest aspect-preserving integer analysis grid at or below 2 MP (4080x3060 -> 1632x1224), then use the existing GPU luma resampler, corner selection and LK pipeline.
- Convert LK point coordinates back into the existing nominal half-resolution coordinate system before Rust RANSAC, preserving its established full-resolution translation convention. No tracker/Rust API or AI crop changes.
- Add native diagnostics for source grid, actual GMC analysis grid and flow-coordinate scale.
- Add a static CI contract test for the adaptive grid, coordinate conversion and resampler support.
- Camera display remains at source resolution; AI crop remains unchanged. No CPU fallback, no queue sharing, no YOLO/HTP or cadence changes.

### Validation status
- Implemented: committed on feature/unified-vulkan-video; CI run #1705 was triggered on the same source tree (trigger-only workflow commit does not change application sources).
- CI passed: Android CI #1705 (run 51934070699) completed successfully. Adaptive GMC contract guard, AI core/preprocess/YOLO tests, native NDK build, Production and Test Lab Release APKs, native compile-flag inspection, HTP packaging and tracker parity all passed. Artifacts: Test Lab APK 17906782552; LiteRT-QNN release 17906463902; native compile commands 17906134873.
- Physical-device verified: not verified.
- Physical-device verified: not verified; retest Phone camera AI test on Fold 7 and confirm nonzero GMC pairs, detectorExecuted=true, YOLO boxes and tracks.


## CameraX viewport-adaptive capture resolution (2026-12-26)

### Implemented
- CameraX YUV_420_888 no longer requests the camera's maximum advertised stream by default.
- The target is the measured SurfaceView pixel extent for the active Fold display. The selector prefers the closest aspect ratio among advertised streams whose pixel area covers the viewport, then chooses the closest area; if no sufficiently large stream exists, it selects the closest-aspect available stream and explicitly logs undersized=true.
- CameraX is asked for the selected advertised size with FALLBACK_RULE_NONE; a different negotiated size fails explicitly.
- A changed Surface pixel extent triggers a CameraX session restart so the inner and cover displays negotiate independently. Surface resize and selected/actual stream dimensions are logged.
- MediaCodec files, USB/UVC, Vulkan presentation, CENTER_CROP geometry, AI crop, GMC, YOLO, tracker, HTP and detection cadence are unchanged.
- Added a static CI contract guard for viewport sizing, exact negotiation, undersized diagnostics and Surface-resize reconfiguration.

### Validation status
- Implemented: committed on feature/unified-vulkan-video; PR #22 remains Draft and unmerged; main unchanged.
- CI passed: pending. Kotlin compilation, Test Lab unit tests and both Release APK builds have not yet been run for this change.
- Physical-device verified: not verified. Fold 7 validation must test both cover and unfolded displays, confirm the logged viewport/selected/actual YUV dimensions, stable capture and successful AI/GMC/YOLO/tracker operation.

## GPU / CPU / HTP worker separation and overlap telemetry (2026-12-26)

### Implemented
- Preserved persistent single-thread workers for ordered GMC submission and YOLO Vulkan preprocessing; the inference executor remains the serialized HTP owner.
- Added a persistent dedicated CPU postprocess worker for Rust tracker updates. Tracker updates remain serialized and protected by the existing tracker lock; this is a worker separation, not a CPU fallback for GPU/HTP stages.
- Kept the latest-frame queues bounded: at most one source frame and one prepared frame wait. Stale source frames are dropped before GMC when a prepared frame is waiting, preserving the GMC-to-tracker temporal association.
- Preserved frame sequence and PTS checks through the prepared-frame wrapper and detector result. Vulkan slot tokens continue to bind the exact source sequence/timestamp and are released only after the HTP input copy/consumer lifecycle.
- Added rolling `preprocessInferenceOverlapMs` and `preprocessInferenceOverlapPct` based on monotonic host intervals, alongside throughput, p95 frame age and per-stage occupancy. Added a concurrency test that blocks inference frame N while preprocessing frame N+1 and asserts a measured nonzero interval intersection.
- The existing native calibrated GPU timestamp path continues to report GMC↔YOLO queue overlap only when calibrated timestamps and both query sets are valid. Host-stage overlap is not represented as proof of hardware GPU/NPU overlap.

### Validation status
- Implemented: committed on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- CI passed: pending a fresh Android CI run for the CPU worker, overlap metric/test and CameraX compile correction.
- Physical-device verified: not verified. Fold 7 telemetry must be captured with logging enabled to establish actual GPU/NPU overlap, stage occupancy, throughput and p95 frame age.


## Kotlin tracker-worker compilation correction (2026-12-26)

### Implemented
- Made the Rust tracker worker submission use an explicit `Callable<List<NativeTrackedDetection>>` and declared the returned list type. This removes Kotlin SAM-overload/type-inference ambiguity at the `Future.get()` boundary without changing tracker behavior, ordering, queue policy, or AI cadence.

### Validation status
- Implemented: committed on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- CI passed: pending a fresh Android CI run. CI #1707 failed at `:ai-backend-litert:compileDebugKotlin` in `VisDroneDetector.kt:530`; the AI unit-test/build step stopped before APK assembly. The failure was a Kotlin receiver/type-inference error at `tracked.mapNotNull` after the executor submission.
- Physical-device verified: not verified. No APK was produced by CI #1707.


## GPU telemetry restart and devfreq fallback (2026-12-26)

### Implemented
- Fixed `DeviceTelemetryManager.start()`: restarting the sampler after `stop()` now reactivates the existing scheduled worker instead of returning while it remains inactive. The RootCore session is still closed only after the existing idle grace period.
- Live GPU utilization now uses this priority: driver `gpu_busy_percentage`, delta of KGSL `gpubusy`, then delta of KGSL/devfreq `busy_time / total_time`. The source is recorded explicitly; unavailable remains unavailable rather than being fabricated.
- Live logs now include raw/current GPU frequency, maximum frequency, and current/max percentage when both counters are available. RootTelemetryReader now reads KGSL/devfreq min/max frequency counters as well.
- Test Lab UI now falls back to RootCore GPU devfreq counter deltas when the direct KGSL busy-percentage node is unavailable. NPU fallback remains separate.
- Sampling cadence remains unchanged: 5 seconds for live device telemetry and the existing 250 ms RootCore Test Lab probe. No GMC, Vulkan queue, Present, HTP, detector, tracker, or scheduling behavior changed.

### Validation status
- Implemented: committed on `feature/unified-vulkan-video`; PR #22 remains Draft and unmerged; `main` unchanged.
- CI passed: pending. No Android workflow was started for these changes.
- Physical-device verified: not verified. A Fold 7 run with live logging enabled is required to confirm sampler restart after Activity recreation, populated GPU utilization/frequency fields, and correct UI fallback.


## Per-frame Vulkan presentation latency instrumentation (2026-12-26)

### Audit findings
- VideoFrameRouter assigns a monotonically increasing sequenceNumber to each published frame and preserves its source timestamp and receivedAtNs across display/AI leases. LatestFrameProcessor preserves the same sequence through preprocessing and InferenceResult.
- The common detector already records preprocessing, queue waits, GMC host/GPU stage timings, HTP, decode, P3, tracker, result mapping, and capture/delivery-to-result timing. Native GMC uses a 9-point Vulkan timestamp query pool (start + eight stage boundaries); results are read only after the GMC fence has completed. Host queue-lock wait, submit-call duration and fence-wait duration are measured separately.
- The production Vulkan presentation JNI path previously had no frame identity or capture/delivery timestamp in its report. PRESENTED means vkQueuePresentKHR returned success/suboptimal after queue submission; it is not a physical display/photon timestamp.
- The inference worker still formats backend diagnostics per result, and LatestFrameProcessor synchronously updates rolling metrics and appends a metrics string before invoking the result callback. This remains a known instrumentation overhead to remove in a subsequent change; no claim is made that the entire tracing path is now allocation-free.

### Implemented
- Added a fixed-capacity 512-sample presentation latency ring in the Test Lab camera/file/UVC activity. The single presentation worker writes primitive frame identity/timestamp/latency values; percentile sorting and formatting occur only when the diagnostics UI requests a snapshot.
- The ring records router frameSequenceNumber, source timestamp, source delivery receivedAtNs, and monotonic host times around the native presentation call. It reports p50/p95 for receivedAtNs → successful vkQueuePresentKHR return and for the presentation call itself.
- The metric is explicitly labelled received→present submit; it does not mislabel file PTS as elapsedRealtimeNanos, and it does not claim physical scanout latency. Source timestamps are retained alongside frame sequence for future source-clock normalization.
- No changes to frame cadence, queues, presentation scheduling, GMC, YOLO, HTP, tracker, or buffer ownership. main remains unchanged; PR #22 remains Draft and unmerged.

### Validation status
- Implemented: committed on feature/unified-vulkan-video in f081aef, e1f472a and 732f2bf (seqlock-style slot publication protects concurrent snapshots).
- CI passed: pending; no Android workflow was started.
- Physical-device verified: not verified. Fold 7 logging must confirm populated samples and compare tracing overhead before/after. Full cross-stage fixed-ring tracing and removal of per-result diagnostic string construction remain outstanding.


## KGSL steady-state GPU telemetry diagnostic test (2026-12-26)

### Implemented
- Added a `Performance` test to the Test Lab diagnostics catalog: `gpu-steady-state`.
- The test samples through the existing privileged RootCore UID-0 telemetry channel, not app-UID sysfs reads: KGSL/devfreq current and maximum GPU frequency, direct `gpu_busy_percentage` where readable, and cumulative `busy_time`/`total_time` counters for 30 one-second intervals.
- The report includes sample count, current-frequency min/p50/max, maximum frequency, direct busy p50/max, integrated busy percentage derived from devfreq counter deltas, and a frequency histogram.
- The test is intentionally a telemetry-capture test, not a GMC performance pass/fail test. Its report explicitly says to run it separately for each Present × cadence condition. RootCore access failures or an incomplete 30-sample window produce SKIP. Fewer than 10 readable samples produces SKIP rather than a misleading PASS.
- Sampling runs on the Test Lab test executor, not the video/inference worker. It does not change GMC, Vulkan queues, presentation, AI cadence, or scheduling.

### Validation status
- Implemented: commits `f046074`, `eb15df2`, `33b5171`, `50654db`, `a174819`, `2286336`, `95d1160`, `6df9b5a`, `fa55db0`, `8dfbbc8`, `20744bf`, `dcf3cd7`, `b061f51` and `1e80879` on `feature/unified-vulkan-video`.
- CI passed: pending; no Android workflow was started.
- Physical-device verified: not verified. The test must be run on Fold 7 and its output captured separately for each A/B condition. This test alone does not automate the Present × cadence matrix or establish the LK regression root cause.


## GMC Present × cadence A/B diagnostics (2026-12-26)

### Implemented
- Added diagnostic controls to the shared CameraX/file/UVC video diagnostics panel: `Present ON/OFF` and cadence cycling `adaptive → 20/10 Hz → 15/5 Hz → adaptive` (tracker/detector).
- Present OFF bypasses the native Vulkan presentation call while the source frame continues through the common AI pipeline; it is an intentional A/B condition, not a production fallback. Frames are still released normally. The panel reports intentional presentation skips separately from drops/failures.
- Added fixed cadence overrides to `AdaptiveCvCadenceController`, limited to the explicit diagnostic setter. Default adaptive behavior is unchanged until the user selects a diagnostic cadence. In fixed diagnostic mode, reacquisition/motion-forced detector bypass is suppressed after the initial detector run so the 10 Hz or 5 Hz detector interval remains controlled. Changing a condition resets cadence state and the presentation sample ring/counters.
- Added the Test Lab `Performance → GPU steady-state` test: 30 one-second samples of KGSL current/max frequency, direct busy percentage, and devfreq busy/total counter deltas. It reports frequency histogram, integrated busy percentage, and Android thermal-state histogram; an incomplete 30-sample window or insufficient RootCore access yields SKIP. PASS means telemetry was captured, not that GMC performance passed.
- The video diagnostic panel instructs the operator to keep source/resolution identical, use 128 LK points, discard warmup, and collect at least 300 samples with `lkExecuted=yes` for each condition. Run the 30-second GPU telemetry test separately for each Present × cadence condition.
- No automatic pass/fail claim for LK performance is made. GMC point count, Vulkan queue topology, HTP, preprocessing, tracker implementation, and normal adaptive cadence defaults are unchanged.

### A/B matrix
1. Present ON + cadence 20/10 Hz.
2. Present OFF + cadence 20/10 Hz.
3. Present ON + cadence 15/5 Hz.
4. Present OFF + cadence 15/5 Hz.

Keep device/source/resolution/scene and thermal starting conditions comparable. For each cell: warm up, collect 300+ `lkExecuted=yes` samples at 128 points, record LK GPU timestamp, full GMC GPU interval, host fence wait, current/max GPU frequency and busy percentage. Do not compare first-frame/no-LK samples.

### Validation status
- Implemented: commits `f046074`, `eb15df2`, `33b5171`, `50654db`, `a174819`, `2286336`, `95d1160`, `6df9b5a`, `fa55db0`, `8dfbbc8`, `20744bf`, `dcf3cd7`, `b061f51` and `1e80879` on `feature/unified-vulkan-video`.
- CI passed: pending; no Android workflow was started.
- Physical-device verified: not verified. The A/B controls and telemetry test still require a Fold 7 run; no GMC regression fix is claimed.


## Remove temporary video A/B controls (2026-12-27)

### Implemented
- Removed the temporary `Present ON/OFF` and cadence-cycling buttons from the CameraX/file/UVC video diagnostics panel.
- Restored the normal runtime behavior: Vulkan video presentation is always attempted, and `AdaptiveCvCadenceController` remains on its default adaptive policy. Diagnostic frame/presentation measurements remain visible; only the A/B controls and their condition labels were removed.
- Change committed on `feature/unified-vulkan-video`: `68f46812d97cdc51f5b8b9a8e1882eae13be9302`.

### Validation status
- Implemented: yes; source checked to confirm no references to the removed control state or buttons remain.
- CI passed: pending; no build was started.
- Physical-device verified: not verified.


## Repair Colab training notebook recovery (2026-12-27)

### Implemented
- Restored the notebook's Python cells as real multiline source; the prior branch version had collapsed each code cell into one line and was not runnable.
- Added Drive-persisted BDD annotation-index cache and a validated archive of generated training labels/manifests.
- Added in-process resumable Ultralytics checkpoints approximately every 120 seconds, atomic Drive publication, recovery ZIP validation/rotation, progress metadata, and dataset scan-cache archiving.
- Updated the notebook instructions to distinguish source dataset ZIPs from actual model checkpoints and explain the recovery/restart behavior.
- Committed on `feature/colab-training-auto-recovery`; `main` was not changed.

### Validation status
- Implemented: yes.
- Notebook JSON re-read from GitHub; 20 cells and 13 code cells present. All code cells are multiline; no flattened one-line code cells remain. Recovery/index/cache markers are present.
- CI / Colab runtime training: not run. Python-cell execution, GPU training, Drive upload behavior, and resume-from-checkpoint still require a Colab runtime test.
- Physical-device verified: not applicable.

## Colab T4 training throughput tuning (2026-12-28)

### Implemented
- Kept the training geometry and data contract unchanged: YOLO26n, 1088×1088 input, 1080×1080 center crop with 4-pixel padding, all VisDrone + BDD100K training images, 50/50 source sampling, five canonical classes, AMP enabled, 80-epoch target, and COCO weights for initialization only.
- Changed fresh-run Ultralytics batch selection from fixed 8 to automatic `batch=-1`, allowing Ultralytics to estimate a safe batch for the runtime GPU VRAM. A resumed checkpoint retains its saved training arguments; existing checkpoint state is not silently rewritten.
- Selected DataLoader workers conservatively from the runtime CPU count, bounded to 2–4. Kept `cache=False` to avoid materializing the full 100k+ image set into Colab RAM/disk.
- Added runtime GPU model/VRAM and CPU/worker diagnostics, plus per-epoch elapsed time, dataset sample throughput, and peak CUDA allocated/reserved memory telemetry.
- CUDA remains mandatory; CPU fallback is explicitly rejected before training. Drive checkpoint/recovery behavior remains in place.
- Updated the notebook's usage notes to explain the T4-oriented profile and telemetry.

### Validation status
- Implemented: committed on `feature/colab-training-auto-recovery` in commit `57e9ec259f6293b362790d42599d24e00fdd9053`; `main` unchanged.
- Static notebook structure: update generated valid JSON from the existing 20-cell notebook and preserved all cell IDs; Python cell execution and Ultralytics callback/API compatibility have not been tested in Colab.
- CI / Colab training: not run. Auto-batch memory fit, measured epoch speed, Drive upload reliability, and resume behavior require a live T4 Colab run.
- Physical-device verified: not applicable.



## Colab AUTO GPU with CPU checkpoint fallback (2026-12-28)

### Implemented
- Added `DEVICE_MODE='AUTO'`: use CUDA when available; if a Colab session reconnects without CUDA, resume the latest Drive checkpoint on CPU.
- CPU recovery uses batch 2, AMP disabled, and zero DataLoader workers. The unchanged 1088×1088 input, full VisDrone + BDD100K data, 50/50 sampling, five classes and 80-epoch target are preserved. Ultralytics gradient accumulation is relied on to keep the nominal effective batch near its configured target; the actual batch/device remain visible in run args.
- Added a `DeviceAwareTrainer` for the pinned Ultralytics 8.4.90 API so AMP is explicitly disabled on CPU resume; the pinned trainer source confirms `device`, `batch` and `workers` can be overridden when resuming.
- Guarded CUDA-only memory telemetry so CPU mode does not call CUDA memory APIs.
- A forcibly terminated Colab runtime cannot migrate an active optimizer/model process to CPU in-place. The fallback takes effect after reconnect: rerun setup/preparation and the training cell, which resumes from the latest Drive checkpoint (periodic checkpoint interval remains about 120 seconds).

### Validation status
- Implemented: committed on `feature/colab-training-auto-recovery`; `main` unchanged.
- Static validation: notebook JSON and cell structure checked after update; source-level checks cover AUTO device selection, CPU resume overrides, AMP disablement and CUDA telemetry guards.
- CI / Colab execution: not run. The first live Colab test must verify CPU fresh-start, GPU-to-CPU checkpoint resume, optimizer/scaler restoration and Drive checkpoint publication. Do not treat fallback as runtime-verified until that test passes.
- Physical-device verified: not applicable.


### Follow-up validation — AUTO fallback notebook
- Repaired the notebook cell-source serialization and re-read the committed notebook from GitHub: valid JSON, 20 cells, 13 code cells, all code cells retain multiline source.
- Confirmed the CPU-safe CUDA telemetry guards and both fresh-start/resume device-selection paths are present.
- Checked the pinned Ultralytics `v8.4.90` source: `DetectionTrainer` is exported by the detection package; resume permits `device`, `batch` and `workers` overrides. The custom trainer explicitly turns AMP off for CPU resume because AMP is not in that version's resume override allowlist.
- This is source/API inspection only. No Python cell execution, live CPU training, T4 training, checkpoint migration, or Colab Drive test has been performed.


## Colab per-source automatic quality gate and early stopping (2026-12-28)

### Implemented
- Added a source-separated, deterministic epoch-validation sample with equal numbers of VisDrone and BDD100K images. The two sources are evaluated independently after each saved epoch, so one dataset cannot hide a weak result on the other.
- Added a configurable quality gate: minimum epoch 20; per-source mAP50 >= 0.45, mAP50-95 >= 0.22, precision >= 0.40 and recall >= 0.40; all four metrics must pass on both sources for two consecutive epochs before early stopping.
- Kept the hard maximum at 80 epochs and retained the ordinary plateau patience separately. The notebook disables Ultralytics' duplicate built-in validation and uses the source-specific quality callback instead, avoiding a third redundant validation pass each epoch.
- Persists quality-gate streak/metrics and the best mean-mAP50-95 checkpoint to Drive. The final validation cell still evaluates each complete source validation split, not only the smaller per-epoch samples.
- Training datasets, 50/50 source sampling, 1088 input size, crop/padding geometry, model, and GPU/CPU recovery policy are unchanged.

### Validation status
- Implemented: committed on `feature/colab-training-auto-recovery`; `main` unchanged.
- Static validation: notebook re-fetched from GitHub and parsed as valid nbformat 4 JSON; 20 cells and 20 unique cell IDs. Verified presence of the source-separated gate, all thresholds, minimum epoch, two-epoch streak, early-stop flag, Drive state/best checkpoint, resume-time validation policy, and full-split final validation.
- CI / Colab execution: not run. The first Colab run must confirm that the pinned Ultralytics 8.4.90 `on_model_save` callback runs after the epoch checkpoint is available, source-specific `val()` returns the expected metric keys, early stopping triggers correctly, and the gate state/checkpoint survive reconnect/resume. Do not treat the quality gate as runtime-verified until that test passes.
- Physical-device verified: not applicable.

## 2026-12-28 — адаптивное сокращение BDD100K в Colab

### Сделано в ноутбуке (runtime ещё не проверен)

- В ноутбук yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_COLAB.ipynb добавлен Colab-этап анализа BDD100K train до преобразования изображений.
- Выборка не ограничивается заранее заданным количеством. Алгоритм строит признаки по пяти целевым классам и трём диапазонам видимого размера объекта, учитывает фоновые кадры, затем ранжирует изображения по редкости покрытия и останавливается, когда достигаются доступные целевые уровни покрытия.
- Для удаления почти одинаковых кадров используется 64-bit difference hash; сравнение выполняется только между изображениями с одинаковым набором class/scale признаков. В группе оставляется кадр с большим числом объектов.
- Выбранный список и JSON-отчёт сохраняются в Google Drive (training_cache/bdd_adaptive_selection_v1.json и bdd_adaptive_selection_report.json) и повторно используются при совпадении сигнатуры исходных изображений и JSON-разметки.
- Подготовленные старые BDD train-пары, не входящие в новую выборку, удаляются только из производного каталога prepared; исходные архивы и RAW-датасет не изменяются.
- Полный BDD100K validation и полный VisDrone train/validation сохраняются. Полные validation YAML имеют собственные файлы и не перезаписываются уменьшенными epoch quality-gate YAML.
- В архив derivative indexes добавлены selection manifest/report и отдельные full-validation index/YAML.
- Баланс источников 50/50, разрешение 1088, классы, модель и целевой лимит 80 эпох не менялись.

### Проверки и ограничения

- Implemented: изменения внесены в feature branch feature/colab-training-auto-recovery; main не изменялся.
- Static structure: notebook JSON повторно загружен и разобран; стабильные cell IDs сохранены. Проверены точки интеграции selection до BDD train conversion, очистка stale prepared train-файлов и раздельные full/quality validation YAML.
- Colab runtime: **не проверен**. Фактическое число выбранных кадров, время анализа, корректность near-duplicate группировки и влияние на mAP должны быть получены при первом запуске Colab.
- Нельзя обещать отсутствие потери качества до обучения и сравнения на полном validation. Пороговые уровни покрытия являются стартовой эвристикой, а не эмпирически подтверждённым оптимумом.
- При запуске нужно проверить итоговый JSON selection report и полный source-separated validation; если качество проседает, выборку следует расширить/пересчитать и продолжить с checkpoint.

- Follow-up static review clarified the persistence order: BDD annotation pickle caches are written while labels are indexed; adaptive selection JSON/report are written immediately after BDD train selection; the consolidated training index ZIP is created only after both source conversions and the balanced manifest/full-validation indexes exist. Fixed ZIP member paths so Drive-resident selection JSON/report are stored under training_cache/ rather than incorrectly applying OUT-relative paths.


## 2026-12-28 — staged Drive persistence for Colab preprocessing

### Implemented
- Added independent Drive archives for each prepared source split:
  - `training_cache/prepared_visdrone_train_stage_v1.zip`
  - `training_cache/prepared_visdrone_val_stage_v1.zip`
  - `training_cache/prepared_bdd_train_stage_v1.zip`
  - `training_cache/prepared_bdd_val_stage_v1.zip`
- Each stage archive contains the transformed 1088×1088 JPEGs, matching YOLO label files, and `stage_manifest.json` with source/configuration signature, file paths/sizes, split counts and preprocessing geometry.
- VisDrone train is archived immediately after conversion, then VisDrone val. BDD train and full BDD validation are archived independently after their respective conversions. A Colab reconnect can restore each matching stage and skip its image conversion; missing, corrupt or signature-mismatched archives trigger a rebuild from the retained original source archives.
- Stage ZIPs use ZIP CRC verification and file-size checks. They are written to a temporary Drive path, validated, then published with `os.replace`, so an existing valid stage archive is not replaced by a failed/incomplete new one.
- Kept the consolidated `training_indexes_v2.zip` for text labels/indexes/manifests; it remains a separate, later step after both datasets and the balanced manifest are ready. The original source ZIPs remain untouched.
- Updated the notebook's Drive persistence instructions and end-of-session storage audit. Added progress bars while archiving/restoring prepared files.

### Validation status
- Implemented: committed on `feature/colab-training-auto-recovery`; `main` unchanged.
- Static validation: notebook re-fetched from GitHub and parsed as valid nbformat 4 JSON; 20 cells, 13 code cells and 20 unique cell IDs. Verified stage signature generation, per-split save/restore hooks for VisDrone and BDD100K, CRC validation, atomic publication, full BDD validation path and retention of the consolidated index archive.
- Colab runtime: **not tested**. Archive sizes, Google Drive FUSE write/rename behavior, time/space requirements, interrupted upload recovery and actual reconnect/restore must be verified in the first Colab run. Prepared-data archives contain transformed images and can be large; sufficient Drive quota is required.
- Python cells were not executed in this environment; static structure checks are not a substitute for a live Colab test.
- CI passed: not run. Physical-device verified: not applicable.


## 2026-12-28 — verified source-archive cleanup and prepared-stage-only recovery

### Implemented
- Made the four transformed per-split stage ZIPs the canonical recovery inputs. On a new Colab session, the setup cell preflights their CRC and manifest/configuration before deciding whether original source ZIPs need to be downloaded/extracted.
- VisDrone and BDD conversion now attempt a verified prepared-stage restore before accessing RAW source images or annotation files. A matching stage therefore restores without requiring the original image archives.
- After both train and validation stages for a source are present and pass ZIP CRC plus manifest/configuration/pair-count checks, the notebook deletes only that source's known original Drive ZIPs (vis_train.zip, vis_val.zip; bdd_images.zip, bdd_labels.zip) and its temporary extracted /content RAW directory. If either stage is missing or invalid, deletion is refused and source archives are retained.
- BDD annotation pickle caches, adaptive selection JSON/report, transformed stage archives, consolidated training indexes, and model checkpoints are retained. Full BDD validation and all existing training geometry/sampling/quality-gate settings are unchanged.
- Added an end-of-session audit showing retained source ZIPs and verification status for all four prepared stages.
- Replaced the deprecated Pillow getdata() use with get_flattened_data() where available, retaining a compatibility fallback.

### Validation status
- Implemented: notebook updated on feature/colab-training-auto-recovery; main unchanged.
- Static validation: re-fetched and parsed as nbformat 4 JSON; 20 cells, 13 code cells, unique cell IDs. Verified source-stage preflight, guarded source deletion, restore-before-RAW access for both datasets, full BDD validation retention, and the Pillow compatibility change.
- Colab runtime / Drive deletion / restore: NOT tested. The current already-running Colab kernel has the previous cell definitions loaded; this update will apply on the next execution of the notebook. Do not manually delete source archives until the current run's four stage archives are independently confirmed valid.
- CI passed: not run. Physical-device verified: not applicable.

- Follow-up static review: stage member names are materialized once per verification pass, avoiding repeated ZIP directory enumeration for every file in large dataset stages.


## 2026-12-28 — BDD100K post-crop adaptive selector v2

### Implemented
- Replaced the previous static rarity ranking and class/scale-signature dHash deduplication with a deterministic lazy-greedy selector whose marginal gain is recalculated against the remaining feature deficits.
- BDD boxes are clipped and measured after the same aspect-preserving resize and exact 1080×1080 center crop used by the training converter. Fully cropped or degenerate boxes do not contribute to selection features.
- Selection features now include visible canonical classes, post-crop object-size bands, per-class instance-count bands, vertical object-position bands, background frames, and coarse brightness/contrast/saturation/edge bins as weak scene-diversity proxies.
- Targets are proportional to the available feature frequency with minimum coverage floors. If a rare feature has fewer examples than its floor, all available examples in that bin are retained. The selector has no arbitrary fixed total-image quota.
- Disabled perceptual-hash deletion. Similar-looking sequential frames are no longer discarded automatically. The report records zero auto-deleted near duplicates and reports candidate/selected per-class instance counts, feature frequencies, targets and achieved coverage.
- Added a versioned selection cache and prepared_bdd_train_stage_v2.zip; the old BDD train stage is retired only after the new stage passes ZIP CRC and manifest checks. BDD validation remains full, VisDrone train/validation remain unchanged, and 50/50 source sampling is unchanged.
- Updated notebook instructions and the consolidated index archive to retain the v2 selection report.

### Validation status
- Implemented: notebook changes committed on feature/colab-training-auto-recovery; main unchanged. Notebook commits: 6cae4a5, 45aedda, 4a3d1a3, 0235bbe, bcce0e2.
- Static validation: latest notebook re-fetched from GitHub and parsed as valid nbformat 4 JSON; 20 cells and 20 unique cell IDs. Verified multiline source for modified code cells, post-crop geometry, lazy-greedy selector, rare-bin retention, disabled dHash deletion, v2 cache/stage paths, guarded retirement of the old stage, v2 report archiving, unchanged VisDrone conversion, full BDD validation and unchanged 50/50 sampling.
- Python execution / Colab runtime: NOT tested. The selector's actual selected count, runtime, memory use, prepared-stage restore, and resulting per-source mAP must be measured in Colab. No training or quality improvement is claimed.
- Important runtime note: the already-running Colab kernel retains its previously loaded code. These notebook changes apply only after reloading/re-executing the updated notebook. The currently running conversion/training session is not modified remotely.
- CI passed: not run. Physical-device verified: not applicable.


### Follow-up — BDD v2 prepared-stage restore safety
- Fixed the reconnect path so BDD train/validation stages are restored before attempting to locate RAW source folders; this is required because the source archives and extracted RAW tree are intentionally removed after both prepared stages validate.
- BDD train v2 manifests now carry the explicit selector version. Setup preflight, prepared-stage restore and stage verification reject a train archive with a missing/mismatched selector version. The old v1 train stage is removed only after the v2 archive has passed CRC and manifest checks.
- Re-fetched the latest notebook and checked that setup preflight, stage writer/reader/verifier and BDD converter agree on the v2 archive/version contract. Colab execution remains untested.


## 2026-12-28 — Repair malformed VisDrone notebook cell source
- Fixed the notebook serialization bug that concatenated separate VisDrone Python statements into one physical line. The VisDrone cell source had been stored as an array of line strings without newline terminators; normalized it into a single multiline source string with explicit line breaks.
- Found and repaired the same malformed line-array encoding in the cleanup code cell. Audited all 20 cells: no remaining multi-element source arrays with missing line separators.
- Re-fetched the committed notebook and verified valid JSON, 20 cells, and the VisDrone function/statement boundaries (`VIS_NAMES`, `VIS_MAP`, `find_vis`, `convert_vis`) are on separate lines.
- This is a notebook serialization/static check only. No Colab Python execution or training was run; user must reload the updated notebook and rerun the corrected cell.


## 2026-12-28 — Fix prepared-stage pair counting for nested split directories
- Diagnosed the VisDrone train stage failure after conversion reported 6,471 images and 284,867 boxes: `save_pair()` writes to `OUT/<source>/images/<split>/` and `labels/<split>/`, but `save_prepared_stage()` classified files using `p.parent.name == 'images'/'labels'`. For these files, `p.parent.name` is the split name (for example, `train`), so both lists were incorrectly empty.
- Corrected classification to inspect `p.parent.parent.name`, matching the actual directory layout. This preserves the already converted files and allows the stage writer to validate image/label stems before creating the ZIP.
- Notebook fix committed on `feature/colab-training-auto-recovery`; `main` unchanged. The user-reported Colab run has not yet been rerun, so archive creation, CRC verification, and cleanup remain runtime-unverified. Do not claim a prepared archive exists until Colab prints `PREPARED_STAGE_SAVED`.


## 2026-12-28 — Harden VisDrone split conversion and stage verification

### Implemented
- Hardened the VisDrone conversion cell so a missing/empty image or annotation directory fails immediately with the exact source path instead of reaching stage archiving and failing later with a misleading missing prepared-folder error.
- Added per-split source/output count checks: every source image must produce one prepared JPEG and one label file before the archive is written.
- After writing a stage, the notebook now re-runs the archive verifier. The cell finishes with an explicit train+val verification summary and refuses to continue if either stage is invalid.
- A valid existing stage is restored and re-verified without reconverting it. The train stage already created by the user's run remains reusable; the val stage is converted independently.
- Removed saved cell outputs from the modified code cell so Colab does not display stale success/error output as if it came from the updated source.

### Validation status
- Implemented: commit 4774996 on feature/colab-training-auto-recovery; main unchanged.
- Static validation: updated notebook was parsed as JSON before commit; the VisDrone cell now has explicit nonempty source checks, per-split output-pair checks, post-save CRC/manifest verification, and a final two-stage assertion.
- Colab runtime: not run here. The next Colab execution must confirm VISDRONE_STAGES_VERIFIED with both values True. The previously reported train archive is preserved/reused; no claim is made that val has been generated yet.
- CI passed: not run. Physical-device verified: not applicable.


## 2026-12-28 — one-click Colab preparation and training launcher

### Implemented
- Added a separate Colab notebook `yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_ONE_CLICK.ipynb` with a single launch cell. It installs the pinned Ultralytics/LiteRT dependencies, downloads the versioned launcher script, mounts Google Drive, checks all four prepared dataset stage ZIPs (CRC + source/split/1088 crop/pad/classes/BDD selector manifest) and `training_indexes_v2.zip`, restores the prepared stages, regenerates balanced training/validation manifests, and starts training.
- The fast-start path requires all four prepared stages and stops before source download/conversion if an archive is missing, corrupt, or mismatched. It checks for at least 18 GB free local Colab disk before restoring the prepared dataset.
- Added `yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_ONE_CLICK.py`, generated from the canonical notebook setup/preparation/training cells, as the launcher payload.
- Fresh training now passes `ACTIVE_BATCH` and `ACTIVE_WORKERS` to Ultralytics (fixing the prior CPU AutoBatch mismatch where `batch=-1` could reach a CPU run despite the configured CPU batch of 2).
- A fresh run is blocked when CUDA is unavailable; CPU remains permitted only when resuming an existing Drive checkpoint. This avoids accidentally starting a very slow 80-epoch CPU training session.
- Added a link to the one-click notebook in the main notebook introduction. The original notebook remains available for manual preparation, validation and export workflows. `main` was not changed.

### Validation status
- Implemented: committed on `feature/colab-training-auto-recovery`.
- Static validation: notebook and launcher files were created/updated through GitHub. The fast-start notebook contains one executable launch cell; the launcher payload contains Drive stage/index preflight, prepared-stage restore calls, manifest generation and training entry point. The canonical training cell now uses the active device-specific batch/worker values and blocks fresh CPU-only training.
- Colab runtime: **not run here**. User must open the new notebook, select a GPU runtime, and run its single cell. Package installation, Google Drive authorization, archive restore throughput, CUDA availability, and training startup remain runtime-unverified.
- CI: not run. Physical-device verified: not applicable.


## 2026-12-28 — One-click Colab: compact Drive metrics and final results

### Implemented
- Added `TEST_MODE=True` to the one-click notebook. CPU-safe test mode runs dependency setup, Drive stage/index CRC and manifest preflight, prepared-stage restore, balanced manifest/YAML generation, then exits before YOLO import/model initialization/training. Set it to `False` for actual training or checkpoint resume.
- Added compact Drive metrics under `DroneGCS/YOLO26n_Hybrid_W8A8_1088/training_metrics/`: latest `results.csv`, per-epoch `epoch_metrics.jsonl`, `training_state.json`, and mirrored quality-gate state. Snapshots are atomically replaced and updated after epoch saves and periodic recovery checkpoints.
- Kept periodic recovery checkpoints and added the compact metrics snapshot to the recovery cadence; model checkpoints remain separately available as `last.pt`, `best.pt`, and the quality-best checkpoint.
- At training completion, publish final `best.pt`/`last.pt`, final CSV and args, quality-gate state, training curves when plotting dependencies/columns are available, a final manifest, and CRC-verified `training_results_final.zip`.
- Final bundle contains compact logs/configuration/plots and does not duplicate large model weights; weights remain separate Drive files.

### Validation status
- Implemented on `feature/colab-training-auto-recovery`; `main` unchanged.
- Static checks to run before considering this complete: Python syntax compilation for launcher, notebook JSON/nbformat structure, TEST_MODE exit ordering, and presence of periodic/final Drive publication hooks.
- Colab runtime, Drive FUSE atomic replace behavior, interruption/reconnect, final bundle contents and GPU training are not yet runtime-verified. No CI or physical-device validation claimed.


## 2026-12-28 — Fix prepared-stage image discovery in One-click test

- Colab TEST_MODE completed Drive archive CRC/manifest checks and restored all four prepared stages, but failed at split discovery with `Empty bdd train/val split`.
- Root cause in launcher: `source_images()` searched only immediate children matching lowercase `*.jpg`. It did not handle nested restored paths or `.jpeg`/uppercase suffixes.
- Changed discovery to recursive traversal with case-normalized `.jpg/.jpeg/.png` suffix handling and added diagnostic output when a restored split directory has no discoverable images.
- Next runtime check: rerun One-click with `TEST_MODE=True`. User's successful archive preflight and restore are confirmed; successful manifest creation is not yet confirmed.


## 2026-12-28 — Normalize BDD prepared-stage archive paths during restore

- Follow-up Colab TEST_MODE diagnostics isolated the remaining failure: the BDD train v2 archive stores paths relative to its BDD working directory (images/train/..., labels/train/...), while BDD val v1 stores paths with the source prefix (bdd/images/val/..., bdd/labels/val/...). Both archives pass CRC and manifest checks, but the original restore code wrote train files to prepared/images/train instead of prepared/bdd/images/train.
- Updated restore_prepared_stage() with a safe canonical path mapper: for BDD only, archive paths beginning with images/ or labels/ are restored under OUT/bdd/; already-prefixed validation paths remain unchanged. ZIP member lookup still uses the original archive path, and path traversal checks remain in place.
- This is a path-layout compatibility fix; it does not rewrite or require re-uploading the Drive archives.

### Validation status
- Implemented and committed on feature/colab-training-auto-recovery; main unchanged.
- Static replacement checks confirmed the canonicalizer is present, ZIP reads use the original member path, and the old direct restore mapping is gone.
- Colab TEST_MODE rerun is still required to confirm BDD train and val discovery, balanced manifests/YAML generation, and the TEST_MODE_PREPARATION_OK terminal marker. No training, CI, or physical-device validation is claimed.

## 2026-12-28 — YOLO26n Hybrid Colab training corrections

- Updated `yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_ONE_CLICK.py` on `feature/colab-training-auto-recovery`.
- Replaced T4 AutoBatch probing (`batch=-1`) with fixed `batch=3`, matching the batch selected by the observed Tesla T4 run and avoiding repeated CUDA OOM probes during startup.
- Kept the per-epoch source-specific quality gate on deterministic balanced 548-image VisDrone and 548-image BDD subsets. `val=False` remains intentional because the custom checkpoint callback performs that gate; it is not an absence of all validation.
- Added a final full-split validation pass for the selected best checkpoint: all 548 VisDrone validation images and all 10,000 BDD validation images. Results are atomically written to `full_validation_metrics.json` in the Drive run directory.
- OUC-UAV-DET remains disabled because its archive/source schema has not been verified; current source mix remains the previously accepted 50/50 VisDrone/BDD configuration.
- Status: source updated; CI/runtime execution and new Colab validation results are pending. No claim of successful training or model-quality validation is made.


## 2026-12-28 — ограничение первого YOLO26n Hybrid прохода

- Первый обучающий проход сокращён с 80 до 5 эпох при сохранении фиксированного `batch=3`, `imgsz=1088` и текущего состава данных. По наблюдавшейся скорости около 1.8 batch/s это ориентировочно около 12 часов вместо порядка 190 часов; фактическое время зависит от Colab GPU и validation.
- `QUALITY_MIN_EPOCH` снижен с 20 до 3; quality gate остаётся активным и может остановить проход раньше после двух последовательных успешных проверок по обоим источникам.
- Для восстановления из `last.pt` `DeviceAwareTrainer.check_resume()` теперь явно переопределяет `epochs=5`, поскольку Ultralytics иначе восстанавливает исходную цель эпох из checkpoint. Это ограничивает также продолжение уже начатого 80-эпохового запуска.
- Это короткий первичный проход для получения и оценки checkpoint, а не утверждение о полной сходимости модели. Полные source-specific validation метрики после обучения остаются обязательными.
- Изменения записаны в Python launcher и One-Click notebook. CI и фактический Colab запуск не выполнялись.


## 2026-12-28 — Colab resume guard after invalid COCO8 run
- User-provided Colab log showed the Drive `last.pt` was a stripped, non-resumable artifact. Ultralytics silently fell back to a fresh run and, because the resume call omitted `data`, selected its default `coco8.yaml`. The run trained only 2 batches/epoch and produced zero validation metrics; it is not valid VisDrone+BDD training evidence.
- Updated the one-click launcher to verify checkpoint epoch/optimizer state and the saved dataset path before allowing resume. Invalid checkpoints are quarantined on Drive with related stale best/quality/metrics files; the old local run directory is cleared before a fresh start.
- Fresh training now validates the generated `data.yaml` class contract and balanced training manifest before invoking Ultralytics with explicit `data=DATA_YAML`. This prevents a silent fallback to coco8.
- Commit: `01a3815b8a7c704ee28d313dc9da8a676467883b` on `feature/colab-training-auto-recovery`.
- Verification status: launcher source updated on GitHub; CI not run; Colab rerun not yet performed; no model-quality or physical-device validation claimed.

- Follow-up: changed the notebook's code-cell default from `TEST_MODE = True` to `False`, so opening the current one-click notebook runs the guarded training path rather than preparation-only mode. Commit: `27d19c1c379c4b1c62736cd78f634634c58f181b`. Colab execution remains unverified.


## 2026-12-28 — Stop stale one-click launcher from silently running COCO8

### Incident and root cause
- The user-provided 2026-12-28 Colab log again showed a non-resumable Drive `last.pt` being loaded as the model, Ultralytics falling back to `resume=False` and defaulting to `data=coco8.yaml`. The run trained only four COCO8 images for five epochs; VisDrone/BDD metrics were all zero. These weights are invalid and must not be exported or calibrated.
- The current GitHub launcher source already contained a fresh-start guard and explicit `data=DATA_YAML`, but its fetched source was 63,024 characters while the launcher actually executed in the user's log reported 60,676 characters and emitted none of the guard markers. This proves the running Colab session did not execute the current guarded launcher. The mutable branch-based raw URL allowed a stale launcher response to be used; the earlier fix was therefore not reliably deployed to the running notebook.
- The fetched one-click notebook also still had `TEST_MODE=True` in its committed default, despite the user's run reporting `ONE_CLICK_TEST_MODE False`; this indicates the running copy had been manually changed or differed from the current committed notebook.

### Implemented
- Added a unique launcher build marker `2026-12-28-training-guard-v2`.
- Strengthened fresh-training preflight: validate generated VisDrone+BDD class contract, both train and validation manifests, every training image path, and a plausible full balanced manifest size before calling Ultralytics.
- Updated the one-click notebook to use `TEST_MODE=False` by default and download the launcher from immutable commit `20fe58dfe999c4f023054751829b31ff3666abaa`, rather than a mutable branch URL.
- Notebook now rejects the downloaded launcher unless the unique build marker and fresh-training preflight marker are present and the source length is at least 62,000 characters. A stale cached launcher must fail before training/GPU work.
- Commits on `feature/colab-training-auto-recovery`: launcher `20fe58dfe999c4f023054751829b31ff3666abaa`; notebook `386e6162a2a697eecb9ff4d1d4cab1be8e88d5ca`. `main` unchanged.

### Validation status
- Implemented: launcher and notebook updated on the feature branch.
- Static source checks: notebook JSON parsed after edit; the immutable commit URL, `TEST_MODE=False`, build-marker check and stale-launcher rejection are present. Launcher source contains the fresh dataset/image preflight and existing explicit `data=DATA_YAML` fresh-training call.
- Not yet verified: actual Colab download returns the pinned launcher; Python runtime execution; a genuine VisDrone+BDD training epoch; model quality; CI. Do not treat the five-epoch COCO8 artifact from the user's log as valid.
- Re-run instruction: reload the updated notebook from GitHub (do not reuse an old Colab tab/cell), run its single cell, and confirm output includes `DRONEGCS_LAUNCHER_BUILD 2026-12-28-training-guard-v2` and `FRESH_TRAINING_PREFLIGHT_OK` before any epoch begins. It must not contain `data=coco8.yaml`, `model=.../last.pt` for a fresh run, or a stale launcher length.


## 2026-12-28 — Disable unsafe Ultralytics resume path after repeated COCO8 fallback

### Implemented
- Root cause from the latest user log: the launcher accepted a Drive checkpoint based on a weak check (optimizer is not None), then called model.train(resume=True). Ultralytics rejected that checkpoint as non-resumable and fell back to a fresh run while retaining the checkpoint model path; because resume does not pass the generated dataset YAML, Ultralytics selected its default coco8.yaml. The fresh-training preflight was conditional on fresh_start, so it was skipped on this bad resume path.
- Removed the resume branch from this one-click experiment entirely. Every run now quarantines prior checkpoints/metrics, clears the stale local run directory, initializes only from yolo26n.pt, and calls the single model.train() with explicit data=str(DATA_YAML).
- Moved the dataset/class/manifest checks to an unconditional pre-training gate. It verifies the generated VisDrone+BDD YAML, five-class contract, balanced manifest path, validation manifest, all image paths, plausible sample count, CUDA availability, and absence of COCO paths. A last-moment TRAIN_CALL_GUARD_OK is printed immediately before the only training call.
- Updated the notebook to download the new launcher from immutable commit 6a4333a62bb2616abaa348eb6e677e1529f88ec9.

### Validation status
- Implemented on feature/colab-training-auto-recovery; main unchanged. Launcher commit: 6a4333a62bb2616abaa348eb6e677e1529f88ec9; notebook pin commit: d135823194fa2fb4bb205405ebc15fc8464dab6d.
- Static source review: one model.train() call remains and it explicitly passes the generated data YAML; no executable resume=True training branch remains; unconditional preflight and immediate call guard are present.
- Colab execution, Python runtime validation, training epoch, model quality, CI, and physical-device validation: NOT verified. Do not start GPU training until the notebook is reloaded and the log reaches FRESH_TRAINING_PREFLIGHT_OK and TRAIN_CALL_GUARD_OK; Ultralytics args must show the generated data.yaml, never coco8.yaml.


## 2026-12-28 — Delete invalid COCO8 artifacts before fresh Colab training

### Implemented
- Changed the one-click launcher from quarantining the failed COCO8 run to deleting only its invalid training outputs: Drive `last.pt`, `best.pt`, quality checkpoint/state, compact metrics, full-validation metrics, recovery ZIPs, epoch recovery ZIPs, and known final metric/report files.
- Preserved the prepared VisDrone/BDD stage archives, `training_indexes_v2.zip`, source/prepared dataset archives, and dataset cache. The cleanup does not recurse into or remove `training_cache/`.
- Removed the now-unneeded recovery-checkpoint extraction from the startup cleanup path. Fresh training still starts only from `yolo26n.pt`, runs the unconditional VisDrone+BDD preflight, and passes explicit `data=DATA_YAML`.
- Updated the one-click notebook to pin the immutable launcher commit and require build marker `2026-12-28-training-guard-v3-delete-invalid-artifacts`.

### Validation status
- Implemented on `feature/colab-training-auto-recovery`; `main` unchanged.
- Launcher commit: `1c5f201c26fde099bc8ec78249abd3304fb22e7c`; notebook pin commit: `733f27a0f0eb56249ec67ea27b1a5e3ff289321f`.
- Static checks: launcher cleanup block was replaced; notebook JSON parses and pins the exact immutable launcher commit/build marker.
- Colab execution and actual Drive deletion: NOT yet verified. On the next fresh notebook run, confirm output includes `INVALID_COCO8_TRAINING_STATE_CLEANED` and the individual `DELETED_...` lines. Prepared dataset archives/indexes are intended to remain untouched.
- CI, model training/quality, and physical-device validation: not run.


## 2026-12-28 — Restore verified Colab training recovery (v4)

### Implemented
- Removed the startup cleanup that deleted Drive checkpoints, recovery ZIPs, quality-gate state, and training metrics. Startup no longer treats all prior training artifacts as invalid COCO8 output.
- Added strict recovery validation: ZIP CRC, manifest contract, sequence, Ultralytics version, model-init/imgsz contract, five class names, model weights, optimizer state, and AMP GradScaler state.
- Recovery selection now checks both recovery_latest.zip and recovery_previous.zip, chooses the highest valid manifest sequence, and extracts the checkpoint to a fresh local /content/dronegcs_recovery/ path without overwriting Drive artifacts. Standalone last.pt is a validated fallback only when no valid archive exists.
- Added a DeviceAwareTrainer.resume_training() override for Ultralytics 8.4.90. Its stock resume implementation rejects epoch=-1 (start_epoch=0); the override explicitly restores optimizer, GradScaler, EMA, and best-fitness state, then replays the interrupted epoch from its beginning. Scheduler is reset to epoch-start by Ultralytics' normal setup. This is intentionally not exact batch/RNG/sampler resume.
- Recovery archive publication now deserializes and validates the checkpoint before replacing recovery_latest.zip; rotation to recovery_previous.zip uses a temporary copy and ZIP verification. Invalid old latest archives do not block publishing a newly verified archive.
- Fixed restoration of the quality-gate best score to read the persisted best_mean_map5095 field.
- Final best-checkpoint selection prefers the local run's best checkpoint and validates a quality-gate checkpoint before selecting it, avoiding accidental use of stale incompatible Drive weights.
- Updated the notebook's immutable launcher URL and required build marker to 2026-12-28-training-recovery-v4-verified-resume.

### Validation status
- Implemented on feature/colab-training-auto-recovery; main unchanged; no merge performed.
- Launcher commit: 8acd0bfdd159bfdccd77a3ffce7814068372bb27.
- Notebook pin commit: 1b7664bc85b2d47c3dcbf52cf4cabd5c17e3ee0d.
- Static review against Ultralytics v8.4.90 source confirmed its stock resume_training() asserts start_epoch > 0, while the custom recovery checkpoint intentionally uses epoch=-1. The new override handles this specific start-at-epoch-zero case and calls the pinned trainer's _load_checkpoint_state().
- Not yet verified: Python syntax/runtime execution in Colab, actual recovery resume from the user's sequence-30 archive, a complete training epoch, per-source validation, model quality, or export. Do not start a GPU run until the updated notebook is reloaded and its build marker is confirmed. First verify the log prints RECOVERY_SELECTED with sequence 30 and then RECOVERY_RESUME_OK; if it prints TRAIN_MODE=FRESH_INITIALIZATION, stop before training because the saved archive was not selected.
- The current recovery preserves optimizer and scaler state, but does not restore exact batch position, RNG, or balanced-sampler position. The interrupted epoch is replayed from its beginning with the saved optimizer/EMA state. No claim of exact resume is made.


### Recovery v5 follow-up
- Static review of Ultralytics v8.4.90 showed YOLO26 end-to-end models also require the criterion update counter to be reinitialized on resume. Added this to the epoch-zero recovery override to match the stock resume path's end-to-end handling.
- Final launcher build marker: 2026-12-28-training-recovery-v5-yolo26-criterion.
- Final launcher commit: e6ef7c17b53237c40b724e6a3332696414b3f9b2.
- Final notebook pin commit: 4781b273295deb1c04e2bc82e005227d76a95e67.
- Python/Colab execution remains pending; this follow-up is source-level only.


### Recovery v6 follow-up
- Fixed validation for subsequent recovery cycles: Ultralytics rewrites train_args.model to the resumed checkpoint path. The validator now accepts only the original yolo26n.pt initialization or the launcher's known local recovery checkpoint filenames, rather than rejecting every checkpoint after the first resume.
- New recovery manifests also record model_init, imgsz, classes, and source datasets.
- Final launcher commit: d1aa97a501af77a1c6904d6a3e51d4e4c2e01d86.
- Final notebook pin commit: 58bf97726acdd30b19c6717ad44d34f236e1051d.
- Runtime verification remains pending.


### Recovery v7 follow-up
- Removed a reference to LOGGER from the standalone launcher; it was not imported in the notebook's global namespace. Resume confirmation now uses print(), avoiding a NameError after restoring checkpoint state.
- Final launcher build marker: 2026-12-28-training-recovery-v7-logger-fix.
- Final launcher commit: a963fed0e34234bf22c4ec6f518ef236d30e151d.
- Final notebook pin commit: f8ce009d4baf4b130656dde6754f1a6cc14f7745.
- Runtime verification remains pending.


### Recovery v8 follow-up
- Added a fail-closed startup guard: if any recovery archive or standalone last.pt exists but none passes validation, the launcher aborts instead of silently starting fresh training. Fresh initialization is allowed only when no prior recovery artifacts exist.
- Final launcher build marker: 2026-12-28-training-recovery-v8-fail-closed.
- Final launcher commit: 81b9ad368c29c1bca3e978babe41bdbb8b38f04f.
- Final notebook pin commit: d1fd8d70427388c94ce971a7d01750fcda23152e.
- Runtime verification remains pending.


### Recovery v9 follow-up — CPU recovery preflight ordering
- Root cause of the user's CPU run: the launcher checked `if not USE_CUDA` and raised the training guard **before** calling `find_recovery_checkpoint()`. Therefore the recovery archives were never scanned; `FRESH_TRAINING_PREFLIGHT_OK` was followed by the expected CPU training block. This was an ordering bug, not evidence that sequence 30 was corrupt or absent.
- Moved recovery discovery/validation ahead of the CUDA guard. A CPU-only run now scans both recovery ZIPs, validates the manifest and deserializes the checkpoint (including model/classes/imgsz/optimizer contract), prints `RECOVERY_SELECTED` and `RECOVERY_CPU_PREFLIGHT_OK`, then stops before model training. CPU fresh initialization remains blocked. A GPU run proceeds to resume the selected checkpoint; fresh initialization is still allowed only when no recovery artifacts exist.
- Drive recovery archives and metrics are read-only during this preflight; no ZIP rotation, deletion, or overwrite is performed.
- Launcher build marker: `2026-12-28-training-recovery-v9-cpu-recovery-preflight`.
- Launcher commit: `34022c3d82c70d23254949f40b5536d838d5413d`.
- Notebook pin commit: `529dd579e18bed2235a6a7b2272de5911a1c77b3`, pinned to the immutable launcher commit above.
- Validation status: source-level patch and notebook pin updated; Colab execution, sequence-30 selection, GPU resume, completed epoch, quality, export, CI, and physical-device validation remain pending.


### Immers.cloud Tesla A10 migration — 2026-12-29
- Added `yolo26n-hybrid-colab/DroneGCS_YOLO26n_Hybrid_W8A8_1088_A10.py`, adapted from the canonical v9 one-click recovery launcher rather than the older notebook-only resume logic.
- Preserved the v9 recovery contract and its checkpoint compatibility settings (`EPOCHS=5`, `BATCH=3`, model/classes/imgsz, optimizer/AMP state validation, interrupted-epoch replay). Do not silently change the epoch target or initialize fresh weights.
- A10 launcher uses the persistent `/home/ubuntu/dronegcs-work` volume, copies only prepared VisDrone/BDD100K stages, indexes and recovery artifacts from Google Drive via rclone, and uploads new checkpoints/metrics back to Drive after recovery saves.
- Added Tesla A10 CUDA guard and two modes: default `DRONEGCS_MODE=preflight` performs strict data/checkpoint validation plus an isolated short training smoke test; `DRONEGCS_MODE=resume` continues only from the validated prior checkpoint. Missing/invalid recovery state blocks training.
- Replaced the A10 notebook body with a thin front end to the canonical A10 launcher. The original Colab notebook and `main` were not changed.
- Validation status: GitHub source fetch and structural checks completed; **A10 runtime smoke test, checkpoint selection, resumed epoch, Drive upload, validation and export remain pending** because this session has no shell/SSH access to the Immers.cloud VM. Do not mark the A10 run as tested until server logs show `A10_RECOVERY_TRAINING_SMOKE_PASS`, `RECOVERY_RESUME_OK`, and `DRIVE_RECOVERY_OK`.

- Final A10 launcher commit: `11ae85e91f7dba39ea5f82ddd688425e751b88cf`; branch head confirmed at this commit. Final recovery/metrics bundles are also mirrored back to the same Drive folder.


## 2026-12-29 — A10 recovery backup moved from Google Drive OAuth to Swedish VDS

### Implemented on `feature/colab-training-auto-recovery`
- Removed the A10 launcher's hard dependency on the unusable Google Drive OAuth/rclone remote. Prepared datasets and indexes are consumed from the existing A10 persistent-volume mirror.
- Added a restricted SSH/rsync backup target for `hiplet-156991` (`185.153.181.90`), using the existing A10 key `~/.ssh/dronegcs_backup`. The VDS key is restricted by `rrsync -wo` to `/home/zip/dronegcs-backups`; no shell or port forwarding is granted.
- Backup filenames are flattened/namespaced to avoid requiring remote directory creation. Transfers use rsync checksums and its temporary-file/rename publication behavior.
- Added an early backup-channel probe and initial seeding of the current recovery ZIP/state before the smoke test or real resume. Periodic recovery, best weights, quality state and compact metrics now sync to the VDS on the existing 120-second cadence.
- Added import of the already downloaded `recovery_inspection/recovery_latest.zip` into the launcher's canonical local checkpoint path when it is not already present. The checkpoint itself is not modified by this copy.
- Updated the A10 notebook instructions and verification markers to describe the local prepared-data path and Swedish VDS backup instead of rclone/Google Drive.

### Verified evidence
- The user manually transferred a 34-byte test file from A10 to the VDS using the dedicated SSH key and `rsync`.
- SHA256 matched on both machines: `a4d06f9f269e92127d0a5419e90272153e38cbc77f5aed648ac9ad26f43fe0d2`.
- The VDS confirmed the file landed under `/home/zip/dronegcs-backups/`.
- The user confirmed all four prepared VisDrone/BDD stage ZIPs and `training_indexes_v2.zip` were downloaded to A10 and passed ZIP CRC validation.

### Commits and validation status
- Launcher: `c7236d912f11157d34d87f5dd96725a475e0a958`.
- A10 notebook: `13593c3d24efe565921301263fa5de78bf2a410b`.
- This WORK_LOG update is being committed separately after those source updates.
- Implemented: GitHub source updated on the feature branch; `main` unchanged and no PR merged.
- Static source checks: rclone references and old `sync_to_drive` calls removed from the launcher; VDS channel probe, initial recovery seed and periodic rsync callbacks are present.
- Not yet verified: launcher Python compilation/runtime on A10, actual rsync upload from the launcher, recovery sequence selection after import, smoke test, resumed training epoch, model quality, CI, or export. Do not claim training has started or passed.
- The VDS key is write-only. This is sufficient for off-machine backup publication; automated restoration to a newly provisioned A10 would require a separately authorized read-only key. Existing A10 persistent-volume recovery remains local.


### A10 VDS launcher follow-up
- Replaced all remaining recovery callback references with `sync_to_vds` and removed stale Drive-specific preflight/log wording from the launcher. Local prepared-stage/cache paths remain under the existing persistent-volume directory; the VDS receives recovery outputs only.
- Final launcher source commit after this follow-up: `6e6eb426e17c35b7af4ba58b70d4baf3c364e37d`.
- Notebook commit remains `13593c3d24efe565921301263fa5de78bf2a410b`.
- Static GitHub re-fetch confirms: zero rclone references, zero old `sync_to_drive` calls, six VDS sync references, four VDS save-timer references, and valid notebook JSON.
- Runtime compilation and launcher-driven VDS upload remain pending on A10.


### A10 resume path correction — 2026-12-29
- The first background resume attempt exited before training because Ultralytics 8.4.90 restored the checkpoint's Colab save_dir (/content/dronegcs_runs/yolo26n_hybrid_1088) and attempted to create its weights directory on the A10 VM.
- Updated DeviceAwareTrainer.check_resume() on feature/colab-training-auto-recovery to override project, name, save_dir, and exist_ok after the base resume arguments are restored and before BaseTrainer.__init__ computes self.save_dir/self.wdir. The output is pinned to the A10 local run directory; checkpoint tensors, optimizer, scaler and EMA are not edited.
- Added an explicit RESUME_OUTPUT_PATH_OVERRIDE log marker.
- Launcher commit: 2bee0745432e88a4e4384353ea653939b992ce67.
- Validation: fetched the exact Ultralytics 8.4.90 BaseTrainer.__init__, check_resume, and get_save_dir source. Confirmed check_resume restores checkpoint args, then BaseTrainer.__init__ derives save_dir and creates weights; setting args.save_dir after super().check_resume() redirects this mkdir before it occurs. GitHub re-fetch confirms the patch is present.
- Not yet verified: Python compile on A10, trainer initialization with the real recovery checkpoint, restoration of optimizer/scaler/EMA, RECOVERY_RESUME_OK, or any training batches. The failed process is confirmed exited; GPU was idle. Do not start paid training until the A10 path-only validation succeeds.
- main and pull requests remain unchanged; recovery sequence 30 and its VDS backup remain preserved.


### CPU-only A10 resume path probe — 2026-12-29
- Added DRONEGCS_MODE=resume_path_check to the A10 launcher. It selects and validates the real recovery checkpoint, invokes the actual DeviceAwareTrainer.check_resume() against it, and asserts project/name/save_dir resolve to the A10 run directory.
- The probe exits before VDS initial seeding, CUDA training guard, YOLO model construction, optimizer restoration, or any training. It performs no GPU training and does not modify checkpoint bytes.
- Launcher commit: 0a559d482c4715b804066287c3ae0ce498b2f125.
- Pending: A10 py_compile and execution of resume_path_check. This probe is the required gate before another paid training launch.


## 2026-12-29 — A10 one-batch recovery diagnostic
- Added `DRONEGCS_MODE=resume_batch_check` on `feature/colab-training-auto-recovery`; it performs a real Ultralytics resume from the selected recovery checkpoint on Tesla A10, validates optimizer state-count restoration plus AMP scaler and EMA availability, and stops immediately after the first training batch.
- The diagnostic uses a dedicated `resume_diagnostics/sequence_30_batch_check` output directory, one tiny dataset fraction, zero DataLoader workers, `save=False`, and does not register production recovery/epoch callbacks. It hashes the local checkpoint and durable recovery archive before/after to detect mutation.
- The stop sentinel derives from `BaseException` so it cannot be swallowed by ordinary trainer exception handlers; if the expected first-batch marker is not reached, the diagnostic exits as failure rather than authorizing a normal resume.
- Validation status: source updated; syntax/runtime verification on the A10 is pending. This is not a full training run and does not establish physical-device validation.


### A10 resume diagnostic stop-condition correction — 2026-12-29
- The interrupted `resume_batch_check` reached backward on batch 452 without stopping. Inspection of the exact Ultralytics 8.4.90 `BaseTrainer` source identified the defect: that version does not define `trainer.batch_i`, so the diagnostic callback's `getattr(..., -1)` guard returned on every batch.
- Replaced the nonexistent batch-index check with a `DeviceAwareTrainer.run_callbacks()` override that counts the guaranteed `on_train_batch_end` events and raises the diagnostic sentinel after the first completed batch. The first-batch marker records the event ordinal rather than reading a nonexistent trainer attribute.
- Explicitly force diagnostic-only `save=False`, `save_period=0`, `val=False`, `plots=False`, `fraction=0.0001`, and `workers=0` after `super().check_resume()`, because Ultralytics restores these values from checkpoint args and does not honor all call-site overrides during resume.
- Launcher commit: `6c0bc03de9d37beb60f6923a124212fcb4753e60`.
- Validation: exact Ultralytics 8.4.90 source inspection confirms the callback event is invoked after each completed batch and that `trainer.batch_i` is absent. GitHub source update completed. Python compilation and A10 runtime verification are pending; do not start full resume until the corrected `resume_batch_check` prints `A10_RESUME_BATCH_CHECK_PASS`.
- The user's interrupted process is confirmed exited and A10 GPU memory is 0 MiB. The sequence-30 archive/checkpoint have not yet been re-hashed after the diagnostic. No changes to `main`, no PR merge, and no Fold 7 validation.


### A10 one-batch recovery diagnostic — runtime PASS (2026-12-29)
- User executed the corrected resume_batch_check on the Immers.cloud Tesla A10 using launcher build 2026-12-29-a10-v11-resume-batch-check.
- Runtime markers observed: A10_RESUME_STATE_RESTORE_PASS, A10_RESUME_FIRST_BATCH_OK, and A10_RESUME_BATCH_CHECK_PASS.
- The real sequence-30 checkpoint restored EMA, all 366 optimizer states, and AMP GradScaler state; the first completed batch reached on_train_batch_end.
- Diagnostic exited immediately after that batch. It reported checkpoint_unchanged=true, recovery_archive_unchanged=true, save_enabled=false, and production_callbacks_disabled=true.
- The run's diagnostic profile intentionally used workers=0, fraction=0.0001, save=False, and no validation. Its 1.43 GiB reported GPU memory and single-batch duration are not representative of full training throughput or normal GPU utilization.
- Status: corrected one-batch resume diagnostic runtime passed on A10. Full resumed training, throughput tuning, model quality, export, CI, and Fold 7 physical-device validation remain unverified. Do not infer full-resume safety solely from this diagnostic.


### A10 isolated throughput benchmark mode — implemented (2026-12-29)
- Added DRONEGCS_MODE=performance_benchmark to the A10 launcher on feature/colab-training-auto-recovery.
- The benchmark tests four profiles: batch/workers 3/4, 4/6, 6/6, and 6/8. Each profile reloads the selected sequence-30 model weights into a fresh in-memory YOLO instance, creates a fresh optimizer, excludes four warm-up batches, and measures the next 20 completed batches at 1088 resolution with AMP.
- The diagnostic stops after batch 24 via a BaseException sentinel. It does not resume optimizer state, run validation, register production recovery callbacks, save model/checkpoint files, or seed/update the VDS backup. It verifies SHA256 of the local recovery checkpoint and recovery_latest.zip before and after all profiles.
- Reported metrics include images/sec, elapsed measurement time, peak allocated/reserved VRAM, and average process CPU cores consumed including DataLoader worker CPU time. GPU utilization should be observed separately with nvidia-smi dmon during the run.
- Launcher commit: 7f043eb59873ab2e49d7ca008978fcaa85167b2d.
- Static GitHub re-fetch confirms all four configurations, 4+20 batch stop, weights-only load (resume=False), save=False, and before/after checkpoint/archive hash guards are present.
- Pending: Python compilation and runtime on the A10. This benchmark has not yet been executed; no throughput conclusions or full-training parameter changes are authorized by this source-only update. Main remains unchanged; no PR merge.

- Launcher build marker advanced to 2026-12-29-a10-v12-performance-benchmark in follow-up commit 75f2b928f80c3cedaf4760644a76ef38930a19fb; this is the exact launcher revision to pull for the benchmark.


## 2026-12-29 — A10 benchmark output isolation correction

- **Observed runtime discrepancy:** the completed four-profile benchmark used the requested batch/worker values, but Ultralytics checkpoint argument restoration overrode `epochs=1`, `project`, and `name`. Logs showed `epochs=5` and the normal recovery run directory rather than the isolated benchmark directory.
- **Correction implemented on `feature/colab-training-auto-recovery`:** `DeviceAwareTrainer.check_resume()` now has a dedicated `performance_benchmark` branch that reapplies the explicit benchmark `project`, `name`, `epochs`, and `exist_ok` overrides after checkpoint argument restoration. Benchmark output is directed to `performance_benchmarks/b{batch}_w{workers}`; the regular recovery-resume path remains separate.
- **Commit:** `60cd472b41a93adb1c7bae0e79360c56f21108df`.
- **Verification status:** source edit committed; A10 rerun and isolated-directory verification are still pending. The prior benchmark throughput measurements remain valid as short-run comparative measurements for the batch/worker combinations, but that run did not satisfy output-directory isolation.
- **Safety:** do not start full training or change the recovery batch size based on this correction. Preserve sequence-30 checkpoint and `recovery_latest.zip`; no changes to `main` or PR merge.


## 2026-12-29 — A10 benchmark rerun: output isolation verified

- **Runtime:** user reran `DRONEGCS_MODE=performance_benchmark` on Tesla A10 after commit `562eb2c9`.
- **Isolation verified in all four trainer logs:** `epochs=1`; project `/home/ubuntu/dronegcs-work/yolo26n_hybrid_1088/performance_benchmarks`; names `b3_w4`, `b4_w6`, `b6_w6`, `b6_w8`. `save=False`, `save_period=0`, `val=False`, `resume=False`.
- **Results (20 measured batches after 4 warm-up batches):**
  - batch 3 / workers 4: 19.07 images/s; peak reserved VRAM 1.51 GB.
  - batch 4 / workers 6: 22.42 images/s; peak reserved VRAM 2.08 GB.
  - batch 6 / workers 6: 31.51 images/s; peak reserved VRAM 3.13 GB.
  - batch 6 / workers 8: 26.13 images/s; peak reserved VRAM 3.01 GB.
- **Final marker:** `A10_PERFORMANCE_BENCHMARK_PASS`; local checkpoint and durable recovery archive both reported unchanged.
- **Interpretation:** batch 6 / workers 6 was the fastest of these short profiles (about 65% higher measured throughput than batch 3 / workers 4); workers 8 reduced throughput versus workers 6. This is a weights-only microbenchmark with a fresh optimizer, 2% data fraction, no validation, and no checkpoint save. It does not validate optimizer-resume behavior at batch 6 and is not sufficient to change the recovery training batch.
- **Status:** A10 benchmark runtime PASS and output isolation PASS, based on user-provided terminal output. Full recovery resume/training and Fold 7 device validation remain unverified. Keep recovery batch at 3 until a separate no-save resume diagnostic establishes safe batch-6 optimizer-state handling.


## 2026-12-29 — Isolated batch-6 recovery diagnostic added
- Added a separate `DRONEGCS_MODE=resume_batch6_check` path on `feature/colab-training-auto-recovery`; the existing `resume_batch_check` path and production recovery batch setting remain unchanged.
- The new diagnostic uses the validated sequence-30 recovery checkpoint, restores optimizer/AMP GradScaler/EMA through the real Ultralytics resume path, explicitly pins trainer batch size to 6 and workers to 0, and stops after the first completed batch.
- Output is isolated under `resume_diagnostics/sequence_30_batch6_check`; diagnostic-only `save=False`, `save_period=0`, `val=False`, `plots=False`, tiny data fraction, and production recovery callbacks disabled. Local checkpoint and durable archive SHA256 guards are retained.
- It does not seed or write to the VDS backup and does not change `BATCH=3` for actual recovery training. Passing this diagnostic would establish only that the restored state can execute one batch of size 6; it would not prove equivalent optimization dynamics or authorize changing the real training batch.
- Launcher commits: `43892f2f3781d6faac67dfe2087e035c9326462a` (new mode) and `86199e3a9a612c38c095eaf5077510215db07665` (explicit trainer batch pin).
- Validation status: GitHub source update completed; A10 `py_compile` and runtime execution are pending. Do not start full training until the A10 run prints `A10_RESUME_STATE_RESTORE_PASS`, `A10_RESUME_FIRST_BATCH_OK`, and `A10_RESUME_BATCH_CHECK_PASS` with batch size 6 and unchanged checkpoint/archive hashes.
- `main` unchanged; no PR merged; Fold 7 physical-device validation remains unverified.

- Read-only safeguard follow-up: the shared initial VDS seeding block is now explicitly skipped for both one-batch diagnostic modes, so `resume_batch6_check` performs no VDS upload or remote mutation. Launcher commit: `ddd867b68ef5f2dfd0ca8b386fe96d3232d1efc8`.


## 2026-12-29 — Batch-6 diagnostic mode whitelist correction
- User ran `resume_batch6_check`; the launcher passed Python compilation, restored/verified prepared datasets, selected recovery sequence 30, then stopped at the global `DRONEGCS_MODE` allowlist before model construction, optimizer restoration, or training.
- Added `resume_batch6_check` to the global mode allowlist and updated the error message. Launcher commit: `e28507018f6aef635ab1140daa70f39639d50b25`.
- User-provided output confirms this attempt did not reach `A10_RESUME_STATE_RESTORE_PASS` or execute a training batch. No evidence of checkpoint/archive mutation was reported; do not mark the diagnostic as passed.
- Next validation: pull feature branch, rerun `py_compile`, then rerun the same `DRONEGCS_MODE=resume_batch6_check` command. Full training remains blocked pending all three diagnostic pass markers and unchanged SHA256 guards.


## 2026-12-29 — Batch-6 diagnostic: verify actual tensor batch size

- User's first corrected `resume_batch6_check` run restored all 366 optimizer states, AMP GradScaler and EMA, completed one optimizer step, and confirmed both recovery hashes unchanged. However, the `fraction=0.0001` dataset subset contained only five images, so the log did not prove that the executed tensor batch had six images.
- Updated the diagnostic on `feature/colab-training-auto-recovery`: increased the diagnostic fraction to `0.0003` (still a tiny no-save subset) and added a hard assertion against the actual `self.batch['img'].shape[0]` at `on_train_batch_end`. The expected size is six for `resume_batch6_check`; the result marker now reports both actual and expected batch sizes. The ordinary `resume_batch_check` continues to assert its configured batch size.
- Launcher build marker: `2026-12-29-a10-v13-batch6-fullbatch-check`.
- Launcher commit: `d1a9aefbdd44d8d74be7be20efb05500d2f776e0`.
- Validation still required on A10: pull the feature branch, run `py_compile`, then rerun `DRONEGCS_MODE=resume_batch6_check`. A valid pass must show `actual_batch_size: 6` in `A10_RESUME_FIRST_BATCH_OK` and `A10_RESUME_BATCH_CHECK_PASS`, with both recovery hashes unchanged.
- This remains a one-batch diagnostic only. It does not authorize changing the real recovery profile from batch 3 to batch 6 or starting full training. `main`, PR state, and sequence-30 recovery artifacts remain untouched by this source update.


## 2026-12-29 — Correct batch-size instrumentation for Ultralytics 8.4.90

- The v13 A10 run restored all 366 optimizer states, GradScaler and EMA, and the loader scanned 14 images with a three-batch epoch at configured batch 6. The new assertion failed because `self.batch` is not populated by Ultralytics 8.4.90 at `on_train_batch_end`; it reported 0. This was an instrumentation error, not evidence of a batch-size or optimizer-resume failure.
- Replaced the invalid `self.batch` lookup with capture in `DeviceAwareTrainer.preprocess_batch(batch)`, recording the incoming `batch['img'].shape[0]`. The end-of-batch diagnostic now asserts that captured tensor size equals six and includes it in both pass markers.
- Launcher build marker: `2026-12-29-a10-v14-preprocess-batch-capture`.
- Launcher commit: `d34dc6f86b3ddc35609362938ef7b95a81d3cdae`.
- A10 `py_compile` and rerun are pending. The failed v13 run did not reach its final hash-check marker, so unchanged recovery hashes were not verified by that run. It had `save=False`, and the assertion occurred after one in-memory training step; do not treat it as a checkpoint write. Reverify hashes on the next diagnostic pass.
- No full recovery training started. Keep production recovery batch at 3 pending the corrected test. `main` and PR state unchanged.


## 2026-12-29 — Ten-batch batch-6 recovery diagnostic

- User-provided A10 v14 output passed: sequence-30 recovery restored all 366 optimizer states, GradScaler and EMA; the actual preprocessed first tensor batch was 6 images; the run completed its diagnostic stop; local checkpoint and durable recovery archive SHA256 guards both passed unchanged.
- Added a separate `DRONEGCS_MODE=resume_batch6_multi_check` on `feature/colab-training-auto-recovery`. It resumes the same sequence-30 checkpoint and validates ten consecutive completed batches, asserting every preprocessed tensor batch has size 6 and rechecking optimizer state, GradScaler and EMA at the end.
- The diagnostic subset is increased to `fraction=0.002` so the loader has enough samples for ten full batches. It uses `workers=0`, `save=False`, `save_period=0`, `val=False`, `plots=False`, isolated output directory `resume_diagnostics/sequence_30_batch6_multi_check`, and no production recovery callbacks or VDS uploads. It hashes the local checkpoint and `recovery_latest.zip` before/after, failing if either changes.
- It emits `A10_RESUME_FIRST_BATCH_OK`, `A10_RESUME_MULTI_BATCH_OK` (ten batches and ten sizes of 6), and the final `A10_RESUME_BATCH_CHECK_PASS` with unchanged artifact guards.
- Launcher build marker: `2026-12-29-a10-v15-batch6-ten-step-resume-check`. Launcher commit: `5a808f040d2208b45f1302f1c995a7317eb3c2b7`.
- Pending: A10 `py_compile` and runtime execution. This is still a no-save diagnostic, not full training. Keep the actual recovery batch at 3 until the ten-batch result is reviewed; no changes to `main` or PR merge. Fold 7 physical-device validation remains unverified.

- Read-only refinement: the diagnostic modes now skip the VDS probe upload as well as the initial recovery-artifact seeding, so the ten-batch check does not write to the VDS at all. Launcher follow-up commit: `e96269878e1c0a8074f2abb3f2caa1961689436b`.


## 2026-12-29 — A10 ten-batch batch-6 recovery diagnostic PASS

- User-provided A10 v15 runtime output confirms `py_compile` completed without errors and launcher marker `2026-12-29-a10-v15-batch6-ten-step-resume-check` ran.
- Recovery sequence 30 restored all 366/366 optimizer states, GradScaler state, and EMA.
- Ten consecutive optimizer steps completed. The instrumentation captured all ten incoming preprocessed image tensors and verified every batch had exactly 6 images: `batch_sizes=[6,6,6,6,6,6,6,6,6,6]`.
- `A10_RESUME_MULTI_BATCH_OK` reported `completed_batches=10`, `expected_batches=10`, final optimizer state count 366, GradScaler state keys present, and final EMA present.
- Final `A10_RESUME_BATCH_CHECK_PASS`: `checkpoint_unchanged=true`, `recovery_archive_unchanged=true`, `save_enabled=false`, `production_callbacks_disabled=true`.
- This establishes a successful ten-step batch-6 recovery-state diagnostic on the A10, not a full epoch or full training run. The checkpoint epoch remains -1 with interrupted epoch 1 replayed from its beginning; this is not exact mid-epoch continuation.
- Recommended next gate: a short no-save stability run at batch 6 over a substantially larger sample (e.g. 100 consecutive batches), then review loss/throughput/VRAM and recovery behavior before authorizing the full resumed training. Do not silently change the production recovery batch or start full training. No changes to `main`; PR remains untouched; Fold 7 physical validation remains unverified.



## 2026-12-29 — 100-step batch-6 recovery stability diagnostic added

- Added isolated `DRONEGCS_MODE=resume_batch6_100_check` to the A10 launcher on `feature/colab-training-auto-recovery`.
- The mode resumes the sequence-30 recovery checkpoint through the real Ultralytics recovery path, verifies optimizer/GradScaler/EMA restoration, and executes exactly 100 consecutive optimizer steps with every incoming preprocessed image tensor asserted to contain six images.
- Uses `fraction=0.02` (about 950 of the 47,492 balanced training images, sufficient for 100 full batches), `workers=0`, `save=False`, `save_period=0`, `val=False`, `plots=False`, and isolated output `resume_diagnostics/sequence_30_batch6_100_check`.
- Diagnostic mode skips the VDS preflight probe, initial VDS artifact seeding, and all production recovery/quality callbacks. It hashes the local checkpoint and durable `recovery_latest.zip` before and after the run and fails if either changes. It does not change the production `BATCH=3` setting or start full training.
- Expected runtime markers: `A10_RESUME_STATE_RESTORE_PASS`, `A10_RESUME_FIRST_BATCH_OK`, `A10_RESUME_MULTI_BATCH_OK` with `completed_batches=100` and 100 batch sizes of 6, then `A10_RESUME_BATCH_CHECK_PASS` with both artifact hashes unchanged.
- Launcher build marker: `2026-12-29-a10-v16-batch6-100-step-resume-check`. Launcher commit: `0640f482aaadd21633fc98a503ace95918d966ed`.
- Pending A10 `py_compile` and runtime execution. This is a stability diagnostic, not full training or a definitive production-throughput test; workers are intentionally set to zero to isolate recovery-state stability. Review loss/throughput/VRAM and the final integrity marker before deciding whether to authorize the real recovery batch change from 3 to 6.
- `main` unchanged; no PR merged; Fold 7 physical-device validation remains unverified.



## 2026-12-29 — 100-step diagnostic allowlist correction

- User's first v16 A10 attempt passed `py_compile`, restored/verified prepared VisDrone + BDD stages and selected sequence-30 recovery checkpoint, but exited at the global `DRONEGCS_MODE` allowlist before model construction or optimizer restoration. The new mode had been added to diagnostic guards and trainer logic but omitted from this separate global allowlist.
- Added `resume_batch6_100_check` to the global allowlist and its error text. Launcher commit: `e3d3dcc4dd7069c7c4ad00a3aaa9364ddb363faa`.
- The failed attempt did not reach any training batch and did not report checkpoint/archive hash checks; it is not a diagnostic pass. It used the read-only path and skipped VDS preflight; no training was started.
- Next: pull the feature branch, rerun `py_compile`, then rerun the same `resume_batch6_100_check` command. Require the complete 100-batch marker and unchanged local/archive SHA256 guards.
- Production recovery batch remains 3. No changes to `main`, no PR merge, Fold 7 physical validation remains unverified.


## 2026-12-29 — 500-step batch-6 / four-worker recovery diagnostic

- Added isolated `DRONEGCS_MODE=resume_batch6_500_workers4_check` on `feature/colab-training-auto-recovery`.
- The mode resumes the sequence-30 checkpoint through Ultralytics' real resume path and executes exactly 500 consecutive optimizer steps with batch size 6 and DataLoader workers=4. It uses a 7% subset of the balanced 47,492-image manifest (enough for more than 500 full batches), 1088px input, AMP, and the same prepared VisDrone + BDD100K data.
- The diagnostic-only overrides are enforced after checkpoint argument restoration: batch=6, workers=4, fraction=0.07, epochs=1, `save=False`, `save_period=0`, `val=False`, `plots=False`, and isolated output under `resume_diagnostics/sequence_30_batch6_500_workers4_check`.
- The mode skips VDS probe/initial backup writes and production recovery/quality callbacks. It hashes the local sequence-30 checkpoint and durable `recovery_latest.zip` before/after, and must finish with both unchanged. It asserts every preprocessed tensor batch has exactly six images and verifies optimizer state, GradScaler and EMA at the end.
- Required A10 markers: `A10_RESUME_STATE_RESTORE_PASS`, `A10_RESUME_FIRST_BATCH_OK`, `A10_RESUME_MULTI_BATCH_OK` with `completed_batches=500`, then `A10_RESUME_BATCH_CHECK_PASS` with `checkpoint_unchanged=true`, `recovery_archive_unchanged=true`, and `save_enabled=false`.
- Launcher build marker: `2026-12-29-a10-v17-batch6-500-workers4-check`. Launcher commits: `318787cbbcd78a9fe2afe1481125b1bac0b82809` (initial mode) and `4482f170acecd90877e81ae6b77c64cd87205484` (mode-guard and resume-override correction).
- Pending A10 `py_compile` and runtime execution. This is the final planned batch-6/DataLoader gate before deciding the production recovery batch. Do not start full training or alter the production batch until the result is reviewed. Sequence 30 remains protected; `main` and PR state unchanged; Fold 7 physical validation remains unverified.


## 2026-12-29 — A10 batch-6 / 500-step diagnostic worker correction
- Corrected the isolated 500-step recovery diagnostic from `workers=4` to `workers=6`, matching the previously measured A10 microbenchmark: batch 6 / workers 6 reached 31.51 images/s, while batch 6 / workers 8 reached 26.13 images/s. Batch 6 / workers 4 was not benchmarked, so it was not justified as the preferred setting.
- Renamed the mode to `resume_batch6_500_workers6_check`; both the trainer resume overrides and `model.train()` arguments now pin six workers. The diagnostic remains batch 6, 500 completed batches, fraction 0.07, no validation, no checkpoint saving, production callbacks disabled, and SHA256 protection for the sequence-30 checkpoint and recovery archive.
- Scope: `feature/colab-training-auto-recovery` only. Runtime/py_compile pending on A10; no training or device validation claimed.


## 2026-12-29 — Select measured A10 profile for full recovery training
- Updated the production recovery-training profile to `batch=6`, `workers=6` (five epochs, 1088 input, AMP), matching the best measured A10 microbenchmark configuration at 31.51 images/s. The prior `batch=3`, `workers=4` defaults were conservative placeholders and did not reflect the measured optimum.
- Added an explicit `resume`-mode pin in `DeviceAwareTrainer.check_resume()` so Ultralytics cannot silently restore the old checkpoint's batch/worker settings over the A10 values passed to `model.train()`.
- The 500-step read-only diagnostic is separately configured as `resume_batch6_500_workers6_check`; full recovery training is still not started. A10 py_compile/runtime validation of the revised v18 launcher is pending. Recovery sequence 30 and its durable archive remain protected; no main-branch or PR changes.


## 2026-12-29 — A10 batch-6 / workers-6 500-step resume diagnostic PASS
- User-run v18 launcher passed `python3 -m py_compile` and the real A10 `resume_batch6_500_workers6_check` diagnostic.
- Runtime confirmed Tesla A10, batch=6, DataLoader workers=6, imgsz=1088, AMP enabled; restored sequence-30 recovery state with 366/366 optimizer entries, GradScaler state, and EMA.
- Completed exactly 500 training-batch callbacks; all 500 observed tensor batch sizes were 6. Final optimizer state count remained 366; scaler and EMA remained present.
- Final `A10_RESUME_BATCH_CHECK_PASS`: local checkpoint unchanged, durable recovery archive unchanged, saving disabled, production callbacks disabled. Diagnostic elapsed approximately 84 seconds for the 500-step segment; this is not full-epoch/full-training evidence.
- A10 syntax/runtime diagnostic PASS. Full five-epoch recovery training has not yet started; no model-quality or Fold 7 device result claimed.


## 2026-12-29 — Simplify Test Lab and add same-video cadence comparison

- Replaced the old stepwise adaptive cadence transition with a linear 2-second ramp from search cadence (T20/D10) to stable cadence (T15/D5). The interpolation is calculated independently for tracker and detector intervals from the continuous-track start time; camera capture and presentation remain independent.
- Removed the old diagnostic fixed-cadence override API. The only fixed cadence left is the isolated A/B reference configuration: T15/D10, matching the strongest prior cadence-matrix candidate. That reference disables track-loss reacquisition bursts so it remains a genuine fixed-rate comparator; the adaptive pass retains normal reacquisition behavior.
- Added a Test Lab video A/B flow. The selected URI is decoded twice from the beginning through the same MediaCodec → YUV_420_888 → Vulkan → HTP pipeline: first fixed T15/D10, then adaptive. The archive logs per-pass decoded/published frames, detector runs, track observations, inference/frame-age p50/p95, and pipeline processed/replaced/failed/dropped counts.
- Removed the completed one-shot Test Lab checks and their runner/checkpoint UI: device identity check, read-only hardware qualification inventory, and GPU steady-state sampler. Removed their catalog and dedicated test-only implementations. Existing persistent session logs, telemetry JSONL, prior last_report content, and archive export paths remain; historical test evidence is not erased.
- Source changes are on `feature/colab-training-auto-recovery` only. No `main` changes and no PR merge.
- Validation status: source edits committed; Gradle compilation, unit-test execution, CI build, A/B runtime execution, and Fold 7 physical-device verification are pending. Do not mark the cadence comparison as measured until both passes complete on the same selected video and the exported per-pass summaries are reviewed.


## 2026-12-29 — Track lifecycle classification and FOV-aware reacquisition

- Added source-frame lifecycle classification using tracked normalized boxes, source width/height, monotonic timestamps, and GMC camera-motion magnitude.
- New confirmed tracker IDs emit `new_track_acquired`; a new ID at an image boundary is additionally marked `object_entered_fov`. Nearby same-class ID hand-offs are classified as `track_id_reassigned` and mapped into cadence continuity rather than treated as a new/lost object.
- A boundary exit requires outward box movement at one of the four source-frame edges. If a track disappears after an outward boundary trajectory, it is classified as `exited_fov`. One missing result is retained as grace; an interior disappearance is reported as `temporarily_lost`, with a later `track_reacquired` event if it returns.
- Strong GMC camera motion suppresses edge-exit classification for that update. Source-buffer coordinates are used consistently; preview rotation does not alter FOV classification.
- Cadence now drops confirmed exited IDs from continuity checks and enters periodic search mode after all tracked objects leave the FOV. It does not force the detector on every subsequent empty frame; the normal search scan continues so new entrants can be acquired. Interior track loss still permits one forced reacquisition before returning to periodic search.
- Added regression tests for all four edges, interior occlusion/loss, nearby ID reassignment, camera-motion suppression, boundary acquisition, smooth T/D ramp, and no repeated forced detector run after FOV exit.
- The focused A/B test remains fixed T15/D10 versus adaptive on the same selected video replayed from the beginning. Per-pass output includes measured tracker/detector Hz, p50/p95 inference and frame-age latency, track observations, and pipeline counters; the combined result is appended to the prior Test Lab report rather than replacing it.
- Validation status remains source-only: Gradle compilation, unit-test execution, CI build, same-video A/B runtime, and physical Fold 7 verification have not yet been run. `main` remains unchanged; no PR was merged.


- Follow-up refinement: lifecycle classification now emits an explicit old-ID → new-ID mapping for nearby same-class tracker hand-offs; the cadence controller consumes it so an ID switch does not trigger a false reacquisition. If frame dimensions are unavailable, active track IDs pass through unchanged rather than being dropped.
- Final source scan of the changed Kotlin files found no remaining references to the deleted test runner/catalog, old fixed-cadence override, or removed diagnostic classes. The deleted test implementation files are absent from the branch tree.
- The latest branch head has no associated GitHub Actions push run. A local checkout could not be established in this session; compile and unit-test status therefore remains pending, not passed.


## 2026-12-29 — Extend same-video comparison with adaptive GMC 32/128 early-exit

- Expanded the replay test from two to four passes, always replaying the same selected video from the beginning through the same MediaCodec → Vulkan → HTP pipeline:
  1. Fixed T15/D10 reference with GMC LK 128 and full iterations.
  2. Adaptive T20→15 / D10→5 with GMC LK 128 and full iterations.
  3. Adaptive cadence with GMC LK 32 and convergence early-exit enabled.
  4. Adaptive cadence with GMC LK 128 and convergence early-exit enabled.
- The requested GMC comparison is isolated: passes 3 and 4 differ only in LK workgroup variant (32 vs 128); both use early-exit and the same adaptive T/D controller.
- GMC workgroup and early-exit settings are applied between closed pipeline passes on the camera executor, after the presentation Surface has initialized the Vulkan runtime and before the next AI pipeline is created. The test records whether both native settings were accepted and the native GMC status; a rejected setting aborts the comparison rather than silently testing the wrong variant.
- Added per-pass counters for YOLO candidates, unique track IDs, tracks with 3+ observations, median observations per ID, median/p95 track lifetime, FOV exits, interior losses, reacquisitions, inference latency, frame age, and pipeline processed/replaced/failed/dropped counts.
- Results are appended to the existing Test Lab report and exported session logs; the old report is preserved.
- Validation is still pending: no Gradle compilation, unit-test execution, CI build, actual four-pass video replay, or physical Fold 7 test has been completed for this change.
- All changes remain on `feature/colab-training-auto-recovery`; `main` is unchanged and no PR was merged.

## 2026-12-29 — One-shot Android CI build

- Triggered exactly one Android CI run for `feature/colab-training-auto-recovery` using a temporary push trigger scoped only to this WORK_LOG update; the workflow trigger is restored to `workflow_dispatch` immediately afterward.
- Build validation covers the current four-pass adaptive cadence + GMC 32/128 early-exit comparison source. Results must be read from the Actions run; source changes are not considered compile-verified until it completes.


## 2026-12-29 — Replace inaccessible VisDrone W8A8 package source

### Package verification

- Received `visdrone_yolo26s_1024_w8a8_package.zip` as a conversation attachment and inspected the exact uploaded bytes.
- ZIP integrity test passed; archive contains exactly `manifest.json` and `model.tflite` (no extra entries).
- Archive SHA-256: `8554f9398b04099b9e0c05d4ccce604002968865c56b182bf9d138b1ddb42709`.
- Model size: 10,277,408 bytes; actual model SHA-256 `f3912dd2c5e4b4bae23d449a7e48c0e4ecec2dfe73ed387e362d3e7fb28bba9d` matches both the manifest and the existing CI pin. TFLite FlatBuffer header is valid (`TFL3`).
- Manifest profile/precision: `visdrone-yolo26s-1024-w8a8` / `w8a8`; checkpoint SHA-256 `1695b3de737b5884fb8d1616147124ad7514e19c0fd21968c5eee48bc6b1b679`; Ultralytics `8.4.90`.
- Contract verified from manifest: FP32 NCHW RGB input `[1,3,1024,1024]`; detections `[1,14,21504]` with normalized XYXY + 10 scores, no NMS; P3 `[1,128,128,128]`; internal static W8A8 recipe `static_wi8_ai8`; calibration/held-out frame counts `400/400`; calibration profile `visdrone-vid-train-val-v1`.

### CI source update

- Updated only the pinned `DRIVE_FILE_ID` in `.github/workflows/android.yml` to the user-provided direct file ID `1blq7hMtBhGHhsVLsnLWAoiD_03j9_3ch`.
- Preserved the expected model SHA-256 and all package/manifest/calibration gates unchanged. No checksum bypass or model substitution.
- The new Drive link's public-download permission cannot be tested from this environment; GitHub Actions will be the definitive check that `gdown` can retrieve it.
- Implemented: package bytes verified locally; workflow source updated on `feature/colab-training-auto-recovery`.
- Tests/CI: not yet run. APK compilation and artifacts: not yet verified. Fold 7: not tested.
- `main` was not modified.


## 2026-12-29 — One-shot Android CI retry after package source repair

- Retrying Android CI once after locally verifying the uploaded W8A8 ZIP and updating the pinned Drive file ID.
- Temporary push trigger is restricted to this exact branch and `WORK_LOG.md`; it will be removed immediately after the triggering commit.
- This run validates the current feature-branch source plus the new Drive download. No APK/build success is assumed until Actions reports completion.


## 2026-12-29 — Resume hybrid training with adaptive plateau stopping

- Updated the A10 launcher to resume the existing recovery checkpoint with the optimizer/AMP/EMA state and an 80-epoch training horizon; existing recovery manifests from the prior 5-epoch run remain accepted.
- Replaced the old two-consecutive-passes stop condition with adaptive plateau stopping on the mean VisDrone + BDD mAP50-95 from the balanced per-epoch validation subset. The score is smoothed over the latest 3 epochs; stopping is allowed only after epoch 20 and 12 consecutive epochs without an improvement of at least 0.0015.
- The previous quality thresholds remain reported as diagnostics but no longer terminate training. Ultralytics' independent patience stop is disabled so only the adaptive controller decides early stopping.
- Best raw-score checkpoint selection, periodic recovery archives, optimizer-state validation, VDS backup, and full validation/reporting are retained.
- Implemented in source: launcher build `2026-12-29-a10-v19-adaptive-80`, commit `d45c29288cddfcec72051b8e913c24835d724650`.
- Execution status: not started from this session. No live A10 shell/remote execution tool is available here, so no claim is made that training has resumed. The user must run the launcher on the existing A10 VM.
- Validation status: source edit committed; Python syntax check, A10 resume preflight, actual training, adaptive-stop behavior, and post-resume metrics remain pending. `main` unchanged.


## 2026-12-29 — Add detached A10 restart procedure

- Added `resume_a10_adaptive.sh` to stop only processes whose command line matches the exact hybrid A10 launcher, first with SIGTERM and then SIGKILL after a 30-second grace period.
- The script switches to `feature/colab-training-auto-recovery`, refuses to pull over a dirty working tree, fast-forwards from origin, verifies the activation script and launcher, then starts the adaptive resume in a detached `nohup setsid` session.
- stdout/stderr are persisted under `/home/ubuntu/dronegcs-work/logs/`; PID is written under `/home/ubuntu/dronegcs-work/run/`.
- Script commit: `579f367f874b57d416ad91e586d14ab3e9f053a4`.
- Execution remains pending: no SSH/remote shell access is available in this ChatGPT session. The old process has not been killed and the new process has not been started or verified.
- `main` unchanged. The script's stop/start behavior has not yet been exercised on the A10 VM.


## 2026-12-29 — A10 detached restart path correction

- User ran `resume_a10_adaptive.sh`; the detached child exited because `activate.sh` changed the working directory to `/home/ubuntu/dronegcs-work`, while the launcher was invoked using a repository-relative path.
- Corrected the child command to return to `/home/ubuntu/DroneGCS` after environment activation and invoke the launcher via its absolute repository path.
- Commit: `ef61f77c2b1e09bd76dce7b61b034910048ee105`.
- Runtime status: the attempted child process exited during startup; this correction is committed but has not yet been executed on the A10 VM. Training is not confirmed running. The output did not report finding an old launcher PID, so termination of an earlier process is not confirmed.


## 2026-12-29 — Diagnose A10 optimizer resume group mismatch

- User confirmed the detached resume process exited; the log's primary failure remains PyTorch ValueError: loaded state dict has a different number of parameter groups.
- Inspected last_sequence_136.pt: epoch 2 (zero-based), 3 saved optimizer groups, 366 optimizer state entries, AMP scaler present, EMA present. Saved group sizes are 126/114/126; the prior startup log printed a current MuSGD grouping of 114/126/126, so group count alone does not yet explain the failure.
- Added a safe resume_optimizer_probe mode to the A10 launcher. It reports saved/current group counts, parameter counts and numel, learning rates, weight decay, optimizer type, state counts, and AMP/EMA presence, then exits before any training batch or checkpoint write.
- Added probe_a10_optimizer_resume.sh; it refuses to interfere if the launcher is already running, fast-forwards the feature branch, activates the A10 environment, and runs only the diagnostic mode.
- Source commit: ff92f5ceb9553019643ea674941453ab6df9d890; probe script commit: 36c38629a978c8d7562fc4b89586110457eab40e.
- Execution status: diagnostic has not yet been run on A10. Training remains stopped; no checkpoint was modified. Do not start the full adaptive resume until the probe identifies the exact group mismatch and the state-preserving restore path is validated.
- main unchanged.


## 2026-12-29 — A10 optimizer mismatch diagnosed and corrected in source
- Read-only A10 probe confirmed the selected recovery checkpoint is epoch 2 with 366 optimizer states, AMP scaler and EMA present. Saved optimizer state has 3 AdamW-style groups (126/114/126); current `optimizer=auto` constructed MuSGD with 8 groups (including empty/split Muon groups), causing PyTorch's parameter-group mismatch.
- Pinned `self.args.optimizer='AdamW'` after `super().check_resume()` and before trainer optimizer construction, matching the checkpoint's saved optimizer family and 3-group layout. No optimizer state was discarded; no checkpoint was modified; no training was started.
- Commit: `4b7e3a8f161472bea0ca28dcc800ca67297db5b1`.
- Status: source change committed; A10 pull, read-only optimizer probe confirmation (3 current groups), actual optimizer/scaler/EMA restore, and resumed training remain unverified. `main` unchanged.


## 2026-12-29 — A10 optimizer group layout confirmed; restore probe added
- A10 read-only probe after AdamW pin confirmed saved/current group counts 3/3 and parameter counts 126/114/126. Current pre-load LR/weight-decay differ from checkpoint values, as expected before `load_state_dict`; this still requires checking the post-load values.
- Added `resume_optimizer_restore_probe` mode: calls the real checkpoint-state loader, then asserts all 366 optimizer states, AMP scaler state and EMA are restored, prints post-restore group hyperparameters, and exits before any training batch. No checkpoint writes are enabled.
- `probe_a10_optimizer_resume.sh` accepts the restore-probe mode as its first argument.
- Commits: `09ad77b` (restore probe), `d334ac0` (script mode).
- Status: source committed; A10 execution and state restore remain unverified. `main` unchanged.


## 2026-12-29 — Добавлена защищённая read-only панель A10 training
- Добавлен scripts/training_dashboard.py: лёгкий HTTP-сервер на Python standard library, Basic Auth, обновление интерфейса каждые 5 секунд. Показывает состояние adaptive-resume PID, epoch marker из training log, последние строки лога, results.csv (если найден), GPU utilization/temperature/VRAM через nvidia-smi, host load/RAM/disk и имя последнего локального checkpoint.
- Добавлен install_training_dashboard.sh: команды install/start/stop/status, detached запуск, случайный пароль, каталог конфигурации с правами 0700 и файл пароля 0600.
- Безопасность: сервер принудительно bind только на 127.0.0.1; удалённый доступ рассчитан через SSH tunnel. Нет endpoint-ов управления обучением, запуска shell-команд или изменения checkpoint.
- Добавлена инструкция TRAINING_DASHBOARD.md.
- Коммиты файлов: 4fc28c3 (dashboard), 5e8a9d5 (installer), ca1a7a2 (docs), последующая правка shell defaults — 17ab655.
- Проверки: файлы записаны в feature branch; installer и сервер ещё не запускались на A10. Python syntax/runtime, browser login, live metrics и сохранение процесса после SSH logout пока не проверены. CI не запускался. main не изменялся.

- Installer safety follow-up: PID is now checked against the dashboard command line before reporting, reusing, or stopping it; unrelated processes cannot be killed via a stale PID file. Commit: 578ab30.

 
## 2026-12-29 — Исправлен жизненный цикл видео в Test Lab (после сборки #1753)
- В `CameraAiTestActivity` добавлен жёсткий предел просмотра 60 000 мс на одну сессию для file/CameraX/UVC. По истечении времени Activity закрывается, что запускает штатную очистку источника, подписок, pipeline и Surface.
- После EOF обычного видеофайла декодер закрывается через `use`, затем выполняется явное повторное подключение текущего Vulkan presentation Surface и создаётся новый `VirtualVideoSource` с начала файла. Это повторяется только в пределах 60-секундной сессии.
- После каждого прохода GMC/cadence перед следующим проходом заново подключается Vulkan Surface; после четвёртого прохода AI pipeline закрыт, Surface восстановлен и запускается preview-only replay до истечения общей минуты.
- Добавлена чистая политика `VideoViewingSessionPolicy` и unit tests на границу 60 секунд, превышение лимита и некорректные monotonic timestamps.
- Коммиты: Activity lifecycle/replay `8e74dd1`, policy `f12b552`, tests `e75c6a7`, Surface reattach per pass `be44df8`, Kotlin interpolation fix `1c1af73`.
- Статус проверки: изменения закоммичены в `feature/colab-training-auto-recovery`; CI/Gradle и физический повторный тест на Galaxy Z Fold 7 ещё не выполнены. Сборка #1753 остаётся успешной для прежнего исходника, но не содержит этого исправления. `main` не менялся.

- Одноразовый CI для проверки этого исправления запускается отдельным push-trigger по изменению WORK_LOG; после запуска trigger будет возвращён к manual-only. Это не меняет `main`.

- Последующее усиление лимита: дедлайн 60 секунд сохраняется при пересоздании Activity, а при его наступлении CameraX unbind и UVC capture stop вызываются до закрытия экрана. Commit: 938ce80.

- Одноразовый CI #1755 проверяет итоговое состояние после сохранения deadline и остановки CameraX/UVC; trigger будет сразу восстановлен в manual-only.

- CI: run #1754 (`ef9aeca`) запущен на промежуточном состоянии до persistence-hardening; run #1755 (`a11ec88`) создан для итогового состояния после commit `938ce80`. Временный push-trigger восстановлен к `workflow_dispatch` commit `9ef0fa6`. На момент записи #1755 ожидает очередь, #1754 выполняется. `main` не изменялся.


## 2026-12-29 — Исправлен таймер четырёхпроходного просмотра
- Уточнение требования: ограничение 60 секунд относится к каждому из четырёх cadence/GMC тестов отдельно, а не ко всей четырёхпроходной сессии.
- При запуске каждого прохода prepareCadenceComparisonPass отменяется предыдущий watchdog и создаётся новый дедлайн на 60 секунд: cadence_pass_1_of_4 … cadence_pass_4_of_4.
- После завершения четвёртого прохода запускается ещё один независимый 60-секундный дедлайн для post_comparison_preview.
- Текущий стартовый timestamp и имя фазы сохраняются при пересоздании Activity; таймер текущего теста не обнуляется поворотом/пересозданием.
- Обычный одиночный просмотр CameraX/UVC/файла по-прежнему ограничен одной минутой.
- Unit test дополнен проверкой пяти независимых окон (четыре теста + preview) с проверкой границы 59 999/60 000 мс.
- Коммиты: Activity 6e6b2e1; policy docs 71a9ab6; unit test a8001cf.
- Статус: изменения исходников закоммичены в feature/colab-training-auto-recovery; Gradle/CI и физическая проверка на Galaxy Z Fold 7 ещё не выполнены. Ранее поставленный CI #1755 собран на предыдущем SHA и не проверяет это исправление. main не менялся.

- CI verification for the per-phase timer fix: a one-shot push trigger is temporarily enabled only for this feature branch and WORK_LOG.md; it will be restored to manual-only immediately after the run is created.
- CI #1756 (`52577471474`) создан на commit `c911230` с исправленным per-phase timer; на момент проверки ожидает запуска из-за очереди после #1754. Временный push-trigger возвращён к `workflow_dispatch` commit `3277a2b`. `main` unchanged.


## 2026-12-29 — Исправлен переход между четырьмя GMC-проходами по таймауту
- Причина возврата на главный экран: 60-секундный watchdog каждого cadence-прохода всё ещё вызывал stopVideoViewingSession(), который закрывал Activity целиком. Это не соответствовало требованию.
- Теперь при таймауте cadence-прохода выставляется отдельный filePlaybackStopRequested; декодирующий цикл корректно закрывает текущий кадр/источник и передаёт частичные метрики в finishCadenceComparisonPass(). Следующий проход стартует автоматически, без finish Activity.
- 60-секундный бюджет cadence-прохода начинается с фактического старта воспроизведения, а не с подготовки GMC/HTP; таймер отменяется при обычном EOF. Каждый следующий проход получает собственный дедлайн. Восстановленный истёкший дедлайн также завершает только текущий проход.
- После четвёртого прохода остаётся отдельный 60-секундный preview; его таймаут завершает Activity штатно.
- Изменения: commits `99b1652`, `8876290`, `ba5c8cb`. Проверка исходника выполнена чтением изменённых участков; CI ещё не запущен на этих SHA, физическая проверка Fold 7 не выполнена.
- Для проверки исправления запущен временный push-trigger только на feature/colab-training-auto-recovery и изменение WORK_LOG.md; после создания run workflow возвращается к workflow_dispatch.
- CI #1757 (`52586003221`) создан на коде с исправленным переходом по таймауту; сейчас queued. Workflow возвращён к manual-only commit `b36ddd3`. Предыдущий CI #1756 успешно собрал APK, но не содержал исправления перехода на следующий тест. `main` не изменён.


## 2026-12-29 — Перезапуск Activity между четырьмя GMC-проходами
- Исправлен жизненный цикл сравнения: после закрытия AI pipeline текущий проход сохраняет сводку и передаёт следующему Activity исходный URI, номер прохода и накопленные результаты. Следующая Activity запускается только из onDestroy предыдущей, после остановки декодирующего executor и отсоединения Vulkan presentation Surface.
- Каждый из четырёх проходов получает отдельную Activity и отдельный лимит 60 секунд; после 4/4 запускается отдельная preview-only Activity на 60 секунд без повторной инициализации AI pipeline.
- Все четыре варианта используют адаптивное управление cadence; фиксированный T15/D10 вариант удалён. Сравниваются только GMC workgroup и early-exit.
- Изменения находятся в feature/colab-training-auto-recovery. Android CI ещё не запущен для этого состояния; Gradle compilation, последовательность Activity и фактическое освобождение Surface пока не подтверждены на CI/устройстве. main не изменялся.


- Android CI #1758 (52588077799) запущен временным push-trigger на commit c48bebf, который содержит реализацию Activity restart. Workflow сразу возвращён к workflow_dispatch only; временная отметка удалена. На момент записи build выполняется; CI result и физическая проверка Fold 7 ещё не подтверждены.


## 2026-12-29 — Training panel: HTTPS и управление Start/Stop
- Расширен `scripts/training_dashboard.py`: панель слушает HTTPS, требует Basic Auth, показывает GPU/system/log status, добавлены POST endpoints Start/Stop.
- Start запускает только фиксированный A10 launcher с `DRONEGCS_MODE=resume` и отказывается запускать второй экземпляр; установка панели сама обучение не стартует.
- Stop отправляет SIGINT группе процесса и ждёт до 30 секунд; SIGKILL не применяется. Checkpoint при остановке зависит от фактического поведения trainer и требует проверки на A10.
- `install_training_dashboard.sh` создаёт самоподписанный TLS-сертификат с SAN публичного IP, случайный пароль, сохраняет секреты локально с ограниченными правами. Порт 8765; firewall автоматически не меняется.
- Нет Pause; нет произвольного shell endpoint. Документация обновлена.
- Проверки: изменения записаны в feature branch. Установка, Python runtime, TLS/browser, firewall reachability, Start/Stop, сохранение checkpoint и optimizer resume на A10 ещё не проверены. Установка не должна запускать обучение. `main` не изменялся.


## 2026-12-29 — Добавлена публичная HTTPS-панель A10 training
- Добавлены `scripts/training_panel_server.py` и `scripts/install_training_panel.sh`: HTTPS/TLS 1.2+, Basic Auth, self-signed сертификат с IP SAN, случайный пароль, мониторинг процесса/GPU/RAM/лога и кнопки Start/Stop.
- Start запускает фиксированный launcher в режиме `DRONEGCS_MODE=resume`, не создаёт второй процесс, если launcher уже работает. Stop отправляет SIGINT и ждёт до 180 секунд; принудительное убийство не выполняется. Проверка сохранения checkpoint после SIGINT обязательна.
- Установка не запускает обучение и не меняет SSH/UFW. Панель слушает TCP 8443; порт нужно разрешить в firewall/security group провайдера.
- Коммиты server `34d9f988`, installer `e6b2d33b` в feature/colab-training-auto-recovery. A10 runtime/TLS/auth/Start/Stop и checkpoint-on-SIGINT пока не проверены. `main` не изменялся.


- Дополнительная защита Start: перед запуском сканируется `/proc` на любой уже работающий экземпляр фиксированного A10 launcher, включая процесс, запущенный старым `resume_a10_adaptive.sh`; второй процесс не создаётся. Commit `2e8dd2c3`.
## 2026-12-29 — Исправлена матрица cadence: Adaptive против фиксированных частот

- Предыдущая четырёхпроходная серия была некорректной для цели cadence: все четыре прохода использовали `AdaptiveCvCadenceController()`, а менялись только GMC WG/early-exit. Эта серия не проверяла преимущество адаптивной частоты.
- Заменена на три прохода одного и того же видео/full UI с отдельным Activity на каждый проход:
  1. `ADAPTIVE` — существующий adaptive controller без изменения его search/stable профиля.
  2. `FIXED_T15_D10` — tracker 15 Hz, detector 10 Hz.
  3. `FIXED_T20_D10` — tracker 20 Hz, detector 10 Hz.
- Present оставлен неизменным и не включён в сравнение повторно.
- GMC зафиксирован одинаково для всех проходов: `lk_workgroup=128`, `early_exit=false`.
- Для fixed-reference режимов добавлен фазовый аккумулятор по временным меткам исходных кадров. Он сохраняет дробное соотношение частот (например, 20 Hz на источнике 30 fps чередует интервалы в 1 и 2 кадра), вместо ошибочного округления 50 ms до каждого второго кадра и фактических 15 Hz.
- Fixed reference отключает внеплановый detector reacquisition после потери треков, чтобы контрольный режим действительно измерял заданную частоту; первоначальный запуск detector остаётся принудительным для первичного поиска.
- В отчёт добавлены target и measured tracker/detector Hz, p50 фактических интервалов, IDs3+, потери/повторные захваты, inference/frame age и pipeline counters.
- Добавлены unit tests для fixed 15/10 и 20/10 на синтетическом 30 fps timestamp stream. Ожидаемые counts: около 150/100 и 200/100 обновлений за 10 секунд.
- Коммиты: controller fixed-rate scheduler `d49dc91`, Activity matrix `fb740b0`, cadence tests `a3842c8`, fractional phase correction `5afda32`, test class correction `9c11374` + `04260f7`, timestamp-reset reacquisition `9d5463e`.
- Статус: изменения закоммичены в `feature/colab-training-auto-recovery`. Unit tests, Gradle compilation, Android CI и физический прогон на Galaxy Z Fold 7 ещё не выполнены. Результат эффективности Adaptive пока не известен — его даст только новый прогон. `main` не изменялся.

- Последующая проверка fixed scheduler выявила и исправила две граничные ошибки до CI: фазовый остаток теперь сохраняется по modulo (20 Hz на 30 fps даёт 200 tracker / 100 detector обновлений за 10 секунд), а PTS=0 корректно считается допустимой временной меткой. P50 интервалов в Activity также измеряется с sentinel, поддерживающим нулевой PTS.
- Дополнительные коммиты после первоначальной записи: `b342fd7`, `02fc2c6`, `29f78ef`, `c0ed48a`.
- Локальный изолированный Kotlin harness для алгоритма fixed-rate scheduler скомпилирован `kotlinc` и показал 20/10 → 200/100 и 15/10 → 150/100 на 30 fps / 10 s. Это не Gradle unit-test run и не Android build; исходные project tests и CI остаются непроверенными.


## 2026-12-29 — Добавлен четвёртый GMC A/B проход WG32 + early-exit
- Сохранены три cadence-прохода на одинаковом базовом GMC: Adaptive WG128/early_exit=0, Fixed T15/D10 WG128/early_exit=0 и Fixed T20/D10 WG128/early_exit=0.
- Добавлен четвёртый проход `ADAPTIVE_WG32_E1`: тот же адаптивный cadence controller, но GMC `lk_workgroup=32` и `early_exit=true`. Это изолирует влияние нового GMC профиля относительно первого Adaptive WG128/E0 прохода.
- Каждый проход по-прежнему использует отдельный Activity с перезапуском между проходами; источник воспроизводится с начала. Present остаётся неизменным. После четвёртого прохода запускается отдельный preview.
- В логах каждого прохода фиксируются фактически заданные GMC параметры и cadence targets; итоговый отчёт теперь четырёхпроходный.
- Статус: исходник обновлён в `feature/colab-training-auto-recovery`, commit `e0eefe5a763426cba2c7de2ac2754d276c09ab89`. Gradle/unit tests, Android CI и физический прогон на Fold 7 ещё не выполнялись. `main` не изменялся.


## 2026-12-29 — Добавлен пятый AI-only проход для оценки влияния Present

- К четырём существующим проходам добавлен пятый: `ADAPTIVE_WG128_E0_PRESENT_OFF`.
- Пятый проход повторяет настройки первого прохода: adaptive cadence, GMC workgroup 128, `early_exit=false`; меняется только Present.
- Present отключается на уровне потребителя кадров: display subscription не создаётся, Vulkan presentation Surface/swapchain не подключается и `vkQueuePresentKHR` не вызывается. Декодирование исходного видео, Vulkan compute/preprocessing, YOLO/HTP, GMC и Rust tracker остаются активными.
- В конфигурационном логе и итоговой сводке фиксируются `present_enabled=false`, факт отсутствия display subscription и нулевые display counters; это позволяет сопоставить пятый проход с первым и оценить влияние именно display/Present нагрузки.
- Финальный preview после пятого прохода не запускается: после сохранения результатов Activity закрывается и освобождает ресурсы.
- Изменён файл `testlab/src/main/java/ru/dronegcs/CameraAiTestActivity.kt`, commit `0efe5c917f2095002901e6bccdc0351ca1dbb84f`.
- Статус: исходник обновлён в `feature/colab-training-auto-recovery`. Gradle/unit tests, Android CI и физический прогон на Galaxy Z Fold 7 ещё не выполнены. Не считать AI/HTP/GMC/tracker runtime pass подтверждённым до получения пятого тестового архива. `main` не изменялся.

- Follow-up commit `9533ab4736e165e4a61c1341df6c327dba03ae8f`: после пятого прохода отчёт сохраняется и Activity завершается; preview replay удалён из автоматической последовательности.


## 2026-12-30 — Восстановлены скрипты HTTPS-панели A10 в рабочей ветке

- Серверный checkout на A10 был синхронизирован с origin (2127086), но в Git tree ветки отсутствовали scripts/training_panel_server.py и scripts/install_training_panel.sh; sparse-checkout выключен. Это подтвердили git ls-tree на сервере.
- В feature/colab-training-auto-recovery повторно добавлены HTTPS-панель и installer. Серверный скрипт дополнительно исправляет поиск процессов в /proc (обработка NUL-разделителей командной строки).
- Безопасность запуска: по умолчанию кнопка Start и API запуска обучения заблокированы; разрешение требует явного DRONEGCS_PANEL_ALLOW_START=1. Installer не задаёт этот флаг. Stop доступен только для остановки существующего процесса.
- Панель по-прежнему показывает GPU/температуру/VRAM/RAM и журнал; блок training metrics пока placeholder, не реальная визуализация results.csv.
- На A10 подтверждены checkout feature/colab-training-auto-recovery, HEAD=origin HEAD 2127086, CUDA PyTorch 2.14.1+cu126, torch.cuda.is_available()=True, GPU NVIDIA A10. Panel process и listener :8443 отсутствуют.
- Файлы пока только добавлены в GitHub; установка и HTTP/TLS/API-проверка на сервере не выполнены. Обучение не запускалось. yolo26n.pt и __pycache__ на сервере не трогали. main не изменялся.


## 2026-12-30 — Подключены live training metrics к A10 HTTPS-панели

- Панель теперь читает последнюю строку Ultralytics `results.csv` из основного A10 run: `/home/ubuntu/dronegcs-work/yolo26n_hybrid_1088/runs/yolo26n_hybrid_1088/results.csv`; если локальный файл ещё отсутствует, проверяется durable-копия в `drive/DroneGCS/YOLO26n_Hybrid_W8A8_1088/training_metrics/results.csv`.
- Из CSV извлекаются epoch, loss-поля, precision, recall и mAP-поля; показываются источник и время изменения файла. Обновление идёт вместе с существующим polling раз в 5 секунд. Пустой/отсутствующий CSV отображается явно, без выдуманных нулевых метрик.
- Изменён `scripts/training_panel_server.py`, commits `9f85136`, `bb4dc90`, `bf4ec8e`. Start guard сохранён: без `DRONEGCS_PANEL_ALLOW_START=1` запуск обучения заблокирован; installer этот флаг не выставляет.
- Проверка содержимого GitHub-файла выполнена; Python compile, HTTP/API smoke test после обновления и отображение на внешнем телефоне ещё не выполнены. Обучение не запускалось. `main` не изменялся.


## 2026-12-30 — Разделены training и validation metrics в A10-панели

- В dashboard metrics block добавлены отдельные секции TRAINING METRICS и VALIDATION METRICS.
- Из results.csv в training секцию попадают только train/* loss-поля; epoch остаётся отдельным статусным значением.
- Validation секция явно показывает N/A с причиной: launcher использует val=False для epoch-by-epoch training. Нулевые validation-поля Ultralytics CSV больше не выдаются за измеренное качество.
- Если CSV отсутствует, API возвращает пустые training values и отдельный N/A для validation.
- Изменён scripts/training_panel_server.py, commit 1a428dd1f3392704e42d5d5f0ad66201a0c398f2.
- Исходник обновлён в feature/colab-training-auto-recovery; Python compile и HTTP/API smoke test после обновления ещё не выполнены. A10 training не запускалось; Start guard остаётся включённым (без DRONEGCS_PANEL_ALLOW_START=1 запуск заблокирован). main не изменялся.


## 2026-12-30 — Подключена финальная full-split validation к A10-панели

- Панель отдельно читает `drive/DroneGCS/YOLO26n_Hybrid_W8A8_1088/full_validation_metrics.json`, который launcher атомарно записывает после полной финальной оценки VisDrone и BDD100K.
- API возвращает отдельный объект `full_validation`; значения mAP50, mAP50-95, precision, recall и число изображений валидируются по типам. Отсутствующий файл отображается как N/A, повреждённый JSON — как ошибка чтения; нулевые значения не подставляются.
- Dashboard показывает три независимых блока: training losses из results.csv, per-epoch validation как N/A (val=False), и FULL VALIDATION (FINAL) по источникам VisDrone/BDD, когда файл появится.
- Путь файла подтверждён по launcher: `DRIVE_OUT/full_validation_metrics.json`, где `DRIVE_OUT=/home/ubuntu/dronegcs-work/drive/DroneGCS/YOLO26n_Hybrid_W8A8_1088`.
- Изменён `scripts/training_panel_server.py`. Требуется pull и restart панели на A10; Python compile и API/UI smoke test новой версии ещё не выполнены. Текущий validation JSON не ожидается, поскольку обучение остановлено на epoch 4 до финальной оценки. Обучение не запускалось; Start guard не менялся; `main` не изменялся.

## Этап 2026-12-30 — systemd для A10 training panel и разрешение ручного старта

- Добавлен systemd unit `scripts/dronegcs-training-panel.service`: запуск от пользователя ubuntu, автозапуск после boot, автоматический restart при аварийном завершении, журналирование в journald.
- Installer `scripts/install_training_panel.sh` теперь устанавливает unit, выполняет daemon-reload и включает/запускает сервис.
- В unit задано `DRONEGCS_PANEL_ALLOW_START=1`: кнопка «Старт обучения» будет доступна после перехода панели под systemd. Установка/перезапуск панели **не запускает обучение**; запуск возможен только отдельным нажатием в UI.
- Сохранены HTTPS, Basic Auth и существующие сертификат/пароль. Installer откажется стартовать сервис, если порт занят старым ручным процессом, чтобы не завершать неизвестный процесс автоматически.
- Проверки на сервере: **ожидаются** после pull и установки сервиса. До этого момента нельзя считать systemd service установленным или Start button включённой.
- Обучение не запускалось; `main` не изменялся.


## 2026-12-30 — Restore adaptive stopping state compatibly

- Fixed A10 launcher recovery of adaptive early-stop state: prefer the canonical nested `adaptive_stopping` object, with backward-compatible fallback to legacy top-level aliases.
- For older quality-state files that predate adaptive stopping, seed the smoothing history from the recorded per-source mAP50-95 metrics and reset the no-improvement counter rather than interpreting the legacy quality-gate streak as plateau history.
- The 80-epoch value remains a hard upper bound; adaptive plateau stopping remains active from epoch 20 with a 12-epoch patience and 0.0015 minimum smoothed mAP50-95 improvement.
- Committed on `feature/colab-training-auto-recovery`; not merged to `main`. CI and live training validation are pending. No training was started by this change.

## 2026-12-30 — Постоянный пароль HTTPS-панели A10

- Installer `install_training_dashboard.sh` теперь использует фиксированный путь `/home/ubuntu/.config/dronegcs-training-dashboard/password`, независимо от того, запущен он от `ubuntu` или через `sudo`; это исключает создание второго пароля в `/root/.config/...` при запуске с другим `HOME`.
- Пароль создаётся только если файл отсутствует или пуст. При обычном restart/install существующий пароль сохраняется.
- Убрана печать самого пароля в вывод установщика; вместо него показывается путь к файлу.
- Изменён файл `install_training_dashboard.sh` в `feature/colab-training-auto-recovery`. CI, `bash -n`, повторный запуск installer и проверка входа на A10 ещё не выполнены. Текущий пароль на сервере не менялся этим коммитом; `main` не изменялся.


## 2026-12-30 — Исправление отображения статуса A10 dashboard

- scripts/training_dashboard.py теперь восстанавливает PID обучения, если PID-файл пустой или устарел: проверяет сохранённый PID, затем ищет точный путь launcher в /proc и атомарно обновляет PID-файл.
- Блок «Состояние» вместо сырых JSON-объектов показывает понятные поля: статус, PID, эпоха, batch, процент эпохи, GPU, температура, VRAM и load average.
- Область логов получила отдельную увеличенную прокрутку; при автообновлении сохраняется позиция чтения, если пользователь не находится внизу лога.
- Commit 6070f3d6c100857c98dcc6c91c3cd685b5d46f60 в feature/colab-training-auto-recovery; main не изменялся.
- Статус: implemented in GitHub. Pull на A10, Python compile, restart dashboard, API/UI проверка — pending. Текущее обучение PID 10909 не перезапускалось и не останавливалось этим изменением.


## 2026-12-30 — Исправление истории логов и отображения эпохи A10 dashboard

- Исправлен разбор training log: символы CR и LF теперь оба считаются границами строк. История tqdm больше не схлопывается в одну последнюю строку; API сохраняет до 500 строк / 30 KB.
- Добавлен fallback для epoch/total_epochs/batch/batches из Ultralytics tqdm output, если sidecar `training-progress.json` отсутствует или временно недоступен. При наличии sidecar он остаётся приоритетным источником.
- Commit исходника: `a7b07d7f3e831a7416c8e7cf694c1613f23afb05` в `feature/colab-training-auto-recovery`.
- Статус: implemented in GitHub; pull, Python compile, dashboard restart и browser/API verification на A10 ожидаются. CI не запускался. Обучение PID 10909 не перезапускать и не останавливать. `main` не изменялся.


## 2026-12-30 — systemd service для A10 training dashboard

- Добавлен unit-файл `deploy/systemd/dronegcs-training-dashboard.service`: запуск от пользователя `ubuntu`, рабочая директория репозитория, HTTPS на 8443, существующие password/cert/key paths, автоматический restart при аварийном завершении.
- Сервис управляет только `scripts/training_dashboard.py`; training launcher/PID 10909 не включён в unit и не затрагивается.
- Коммит unit-файла: aba0cda3d641a1e03b4106b9833c79f7cc8d45ad в `feature/colab-training-auto-recovery`; `main` не изменялся.
- Статус: unit добавлен в GitHub; установка и `systemd-analyze verify`, запуск сервиса, HTTPS/API и browser verification на A10 — pending. CI не запускался. Обучение PID 10909 не останавливалось и не перезапускалось.


## 2026-12-30 — Проверен systemd и HTTPS A10 training dashboard

- На A10 подтверждено: `dronegcs-training-dashboard.service` имеет состояние `enabled` и `active`.
- Порт TCP 8443 слушает процесс PID 12629, запущенный точной командой `/usr/bin/python3 -u /home/ubuntu/DroneGCS/scripts/training_dashboard.py ...` из systemd unit.
- Локальный HTTPS smoke test без Basic Auth вернул HTTP 401 — ожидаемый ответ, подтверждающий доступность HTTPS endpoint и требование авторизации.
- Training PID 10909 отдельно проверен через `ps`: процесс остаётся активным (STAT Rsl); dashboard migration его не останавливала и не перезапускала.
- Server verified: systemd enabled/active, listener и HTTPS 401 подтверждены пользователем на A10.
- Browser/UI authenticated verification и reboot persistence test: не выполнялись. CI: не запускался. Physical-device verification: не относится к этому dashboard этапу.
- Изменения документируются в `feature/colab-training-auto-recovery`; `main` не изменялся.


## 2026-12-30 — Исправлено поле Epoch в A10 dashboard

- Исправлена плитка `Epoch`: теперь приоритетно используется `progress.epoch`, а верхнеуровневое `epoch` остаётся резервным источником.
- Причина: API публикует эпоху из progress sidecar в `progress.epoch`, но плитка читала только верхнеуровневое `epoch`, которое может быть пустым, когда лог не содержит отдельного совпадения regex.
- Source commit: 44bd8a64f085b5421b882869a4146dde6b15c327 в `feature/colab-training-auto-recovery`.
- Требуются pull на A10, Python compile, restart только dashboard systemd service и authenticated API/browser verification. CI не запускался.
- Training PID 10909 не останавливать и не перезапускать. `main` не изменялся.


## 2026-12-30 — Убрано дублирование статуса эпохи в A10 dashboard

- Верхняя progress-панель остаётся единственным местом отображения текущей эпохи, batch и процента.
- Плитка `Epoch` удалена из сетки карточек.
- Из блока `Состояние` убраны повторяющиеся строки эпохи, batch и процента; оставлены PID и системные/GPU-метрики.
- Source commit: 841f00bbe5686f3099c00e62cfc1cddd361dba17 в `feature/colab-training-auto-recovery`.
- Требуются pull, Python compile, restart только dashboard service и browser verification. CI не запускался.
- Training PID 10909 не трогать; `main` не изменялся.


## 2026-12-30 — Удалён дублирующий блок «Состояние» из A10 dashboard

- Полностью удалена HTML-секция «Состояние» и её JavaScript-заполнение.
- В интерфейсе остаются: верхняя панель прогресса эпохи/batch/процента, кнопки управления, системные плитки (процесс, GPU, GPU load, температура, VRAM) и последний лог. Повторяющиеся PID/GPU/VRAM/load average больше не выводятся отдельным блоком.
- API-поля process/system сохранены; удалена только избыточная визуальная секция.
- Source commit: a0ad37f4316741d4da3b9799d7a74649b416b5ec в feature/colab-training-auto-recovery.
- Статус: implemented in GitHub. Pull на A10, Python compile, restart только dronegcs-training-dashboard.service и authenticated browser/UI verification — pending. CI не запускался.
- Обучение PID 10909 не останавливалось и не перезапускалось. Пароль панели не менялся. main не изменялся.


## 2026-12-30 — Новые строки лога A10 dashboard сверху

- API tail сохраняет последние до 500 строк / 30 KB, но теперь возвращает их в обратном хронологическом порядке: самые свежие события отображаются первыми (сверху).
- Автопрокрутка обновлена под новый порядок: если пользователь находится у верхней границы, после polling остаётся сверху; при чтении более старых строк позиция прокрутки сохраняется.
- Source commit: b782aaa44a9f1ecb03d250b20b8a5ede84d08970 в `feature/colab-training-auto-recovery`.
- Статус: implemented in GitHub. Pull на A10, Python compile, restart только `dronegcs-training-dashboard.service` и browser/UI verification — pending. CI не запускался.
- Training PID 10909 не останавливался и не перезапускался. `main` не изменялся.


## 2026-12-30 — Исправлена регрессия API после сортировки лога сверху вниз

- Исправлена ошибка форматирования в `tail()`: перенос строки между комментарием и `return` был записан как буквальная последовательность `\\n`, из-за чего `return` комментировался, а функция возвращала `None`.
- API status теперь дополнительно нормализует пустой результат `tail()` в пустую строку перед regex-разбором, чтобы отсутствие лога не приводило к падению запроса.
- Source commit: c8da2106bd99008bbfe3a0916c07922f725e6e0c в `feature/colab-training-auto-recovery`.
- Статус: исправление опубликовано в GitHub; pull, Python compile, dashboard-only restart и локальный authenticated API smoke test на A10 ожидаются. CI не запускался.
- Training PID 10909 не останавливался и не перезапускался. `main` не изменялся.


## 2026-12-30 — Диагностика аппаратного GPU scheduling для Present

- В отдельной ветке `feature/present-gpu-partition-probe` добавлен startup/trace probe: vendor/device/driver/API, queue-family count/flags/queue count/timestamp bits и Surface present support для каждого family.
- Отдельно проверяется наличие `VK_ARM_scheduling_controls`, `VK_ARM_shader_core_builtins`, `VK_QCOM_queue_perf_hint` и `VK_QCOM_tile_shading`. Probe не трактует queue index/family как физическую GPU-группу и не заявляет, что Qualcomm queue performance hint обеспечивает partitioning.
- Диагностика включена в native trace и `SWAPCHAIN_READY` report. Добавлены статические проверки контракта в `scripts/check_vulkan_queue_contract.py`.
- Текущий выбор очередей и production routing не менялись: это диагностический этап, до получения реальных возможностей Fold 7 нельзя безопасно назначить Present во вторую аппаратную группу.
- Статус: source changes committed in GitHub; Android native compile, checker execution, CI, runtime log collection и Fold 7 verification pending. Не запускались сборки и физические тесты. `main` не изменялся; A10 training не затрагивалось.


## 2026-12-30 — Ручная GPU scheduling / LPAC диагностика в Test Lab

### Сделано
- Добавлен JNI-вызов `nativeGpuSchedulingProbe()`: по запросу перечисляет Vulkan physical devices, device name/type/vendor/device ID, API/driver versions, все device extensions и свойства каждой queue family.
- Если production Vulkan runtime уже активен, probe использует его физическое устройство и текущую Surface (если подключена), не создавая второй Vulkan device. Если runtime отсутствует, создаёт временный Vulkan instance только для перечисления GPU capabilities; видеопоток, swapchain и HTP не запускаются.
- Убран автоматический сбор GPU scheduling probe при инициализации Vulkan и из постоянного GMC trace / SWAPCHAIN_READY. Сбор выполняется только по кнопке.
- В окне Test Lab добавлена кнопка «Снять GPU scheduling / LPAC probe». Результат попадает в журнал Test Lab, отчёт, диагностический ZIP и, если включён AppFileLogger, в Download/DroneGCS.
- В отчёт явно включены ограничения: публичный Vulkan API не раскрывает управление LPAC и не предоставляет назначение на физический GPU slice. Это диагностический статус, а не утверждение, что LPAC выключен.
- Статический checker расширен проверкой ручного JNI-вызова, отсутствия автоматического запуска и присутствия кнопки в Test Lab.

### Статус проверки
- Implemented: изменения в `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp`, `ai-preprocess/src/main/java/ru/dronegcs/ai/preprocess/VulkanYuvPreprocessor.kt`, `testlab/src/main/java/ru/dronegcs/testlab/TestLabActivity.kt` и `scripts/check_vulkan_queue_contract.py`.
- Source commits: `40ca37bdaff1b8b12d79842d712089496339040f`, `392f1593f3e9f52db139026e175b85b6b78a1647`, `19399df87d2787f5121f1a8484676c0f2b6e72f8`; checker commit: `004bae6f0eb951a049515d12ea1643c05a663179`.
- Static checker: добавлены проверки, запуск ещё не выполнен.
- Native/Android build, CI и Fold 7 runtime: не проверены.
- LPAC KGSL kernel-driver interface: не подтверждён этим Vulkan probe; требуется отдельное чтение доступных драйверных интерфейсов на устройстве или сопоставление с точной версией Samsung KGSL.
- `main` и активное обучение не затронуты.

### Дополнение — чтение KGSL интерфейсов по кнопке
- Кнопка теперь дополнительно вызывает существующий RootCore read-only audit() через сериализованный RootCore executor.
- Расширен инвентарь одним уровнем содержимого /sys/class/kgsl/kgsl-3d0, /sys/kernel/debug/kgsl и /sys/kernel/debug/kgsl/kgsl-3d0. Это позволяет обнаружить доступные на конкретной прошивке vendor-specific файлы/узлы, не предполагая заранее их имена.
- Проверка строго read-only: фиксируется доступность/читаемость и короткие образцы файлов; никаких записей в sysfs/debugfs и тестов записи не выполняется.
- Результат Vulkan + KGSL объединяется в сохранённый GPU probe, попадает в отчёт/ZIP и в live log (если включён).
- Дополнительные source commits: RootCore audit 3d94ea9af70187de80e30b823bda6ebb9da69e58, Test Lab wiring 4fd0723fd02c4d135b890c89642d3aeb19a55078; checker commit 64479e0dba6e001a5fc44fc49c06916adb024ba4.
- Сборка, checker execution, CI и физический запуск по-прежнему не проверены.

### Исправление нестабильного unit-теста overlap
- Причина первой CI-ошибки: LatestFrameProcessorTest.measuresPreprocessOverlapWithPreviousInference проверял очень короткое пересечение стадий, полагаясь на планирование потоков; тест мог завершить inference до регистрации preprocess interval.
- Тест синхронизирован latch-барьерами: второй preprocess удерживается активным, пока завершается первая inference; только после фиксации её результата preprocess отпускается. Это проверяет реальное пересечение интервалов без изменения production-кода и без ослабления assertion.
- Изменение теста: aa997b1b3fd74231c0ad59a3d7d95cc6fd68546.
- Повторный Android CI run: 52735907697, head 019424422bd25c041a6383f855edcf2257d6573a. На момент записи queued; trigger push удалён отдельным коммитом 00619892c82f4ea3fbbcfd54e17144e522ab26b7.
- Результат повторного CI, APK build и device verification ожидаются.


### Исправление Kotlin-компиляции RootCore GPU audit
- Повторный CI run `52735907697` завершился failure на `:testlab:compileDebugKotlin`, а не на unit-тестах. Ошибки: unresolved references `rootTelemetryStatus` (строки 117 и 120) и `rootTelemetrySnapshot` (строка 118) в `RootCoreTelemetry.kt`.
- Причина: GPU audit использовал имена состояния, которые не были объявлены в классе. Исправлено локальным `connectStatus` внутри задачи executor; callback `connect()` обновляет статус, snapshot здесь не нужен. Поведение подключения и read-only audit не менялись.
- Fix commit: `0339609402d9255858e38fdd611609a2f15a2619` на `feature/present-gpu-partition-probe`.
- Повторная CI проверка после исправления ожидается; APK и Fold 7 runtime пока не подтверждены.


## 2026-12-30 — Многоступенчатый read-only GPU load test

- В Test Lab добавлена кнопка «GPU test: idle → CV + Present».
- Этап 1: 10 секунд idle baseline, 1 sample/s.
- Этап 2: оператор вручную подтверждает, что видео/CV/Present уже запущены; затем собираются 30 секунд нагрузки, 1 sample/s.
- Каждый sample запрашивает через RootCore только чтение KGSL gpuclk, gpu_busy_percentage, gpu_clock_stats и /proc/<pid>/stat. Запись в sysfs/debugfs не выполняется; force-clock, min-frequency, Vulkan queue routing и global priority не меняются.
- Отчёт сохраняет все raw samples обеих фаз в Test Lab preferences, журнал и основной Test Lab report; AppFileLogger получает короткую запись о завершении.
- Цель — сопоставить idle и CV+Present и получить clock-stat deltas из сырых первых/последних samples. Это диагностический сбор, не автоматический A/B Present OFF/ON и не тест global priority.
- Источник: commits 70bfd5ad1f211c9a9368d3e7feb3e5a2e098692e, dce66b5dcf36a7f16b7d9165b1ec1c0907ef1079, 7d918ab26ae2cf0aff4c19eaa3863ff14dadc718, cab95d3922d22a10a30169f3bbfdd09edda5fde0 в feature/present-gpu-partition-probe.
- Статус: source changes committed; Android CI run 52745586446 (head 9aaa903340e9a42f774c76290b5e7edb36b32ed6) запущен, на последней проверке выполнялся checkout. Kotlin/Java compile, native build, unit tests, APK и Fold 7 runtime пока не подтверждены. Временный push trigger восстановлен в manual-only commit 49fc9ad22f024e53d1579b564cdb0d7ac4818ce2. main не изменялся. Обучение A10 не затрагивалось.


## 2026-12-30 — Конкретная GPU experiment matrix

- Добавлена отдельная кнопка Test Lab «GPU experiment matrix · 5 stages».
- A: Present ON, штатная конфигурация; B: Present ON с 30 fps; C: Present ON с уменьшенным примерно вдвое разрешением; D: Present OFF как контроль полного отключения presentation branch; A2: повтор исходной конфигурации для оценки thermal/DVFS drift.
- Каждый этап требует подтверждения оператора и собирает 20 секунд KGSL samples с интервалом 1 с. Оператор может пропустить этап, если соответствующая настройка недоступна. Источник/сцена и адаптивный GMC должны оставаться неизменными.
- Отчёт содержит raw KGSL samples, хвост Test Lab app log, thermal status, факт пропуска и идентификатор изменяемого параметра; включён в основной Test Lab report и AppFileLogger.
- KGSL probe дополнен чтением обоих интерфейсов busy (`gpu_busy_percentage` и `gpubusy`) и `gpu_clock_stats`. Все операции read-only.
- Global priority HIGH, queue family 1 и forced DVFS выделены как отложенные эксперименты: первый требует отдельного Vulkan queue-create/query instrumentation; второй — корректной проверки ownership/synchronization; третий не автоматизируется и не выполняет sysfs writes.
- Изменения: 7440e930ce2748f5aca40c8d192e94c67fb5b90d, 71fdc9bdce4e1d8a5b8580e483cb1bdf1fb1e571, 7e9c300436aca90c68eccf3a6664d3d39c8f5baf, 0e643ad628a542ddcc6dc023da331f6ba13e696e.
- CI run 52746081394 (head 592006ab70e3e9de7e0efab273b21125a6c66e87) запущен после исправления checker; на последней проверке выполнялся шаг Install Vulkan shader compiler. Workflow возвращён к manual-only commit 56a27bf9922d2b915e097055a06b57dcf1dc36ed. APK и runtime Fold 7 пока не подтверждены. `main` и A10 training не затрагивались.


## 2026-12-30 — Реальный эксперимент разделения GMC / YOLO по Queue Family

- По требованию убрана из Test Lab UI бесполезная матрица Present ON/OFF, cadence и resolution, а также отдельная idle→CV KGSL sampling кнопка. Она не доказывала изоляцию GPU-задач.
- Создана отдельная ветка `feature/gpu-queue-isolation-experiments` от `feature/present-gpu-partition-probe`; `main` не затронут.
- Реализован экспериментальный маршрут prepared YOLO preprocessing:
  - GMC остаётся на `qf0 / queue0`.
  - Legacy/compatibility preprocess остаётся на `qf0 / queue1`.
  - Prepared YOLO slots получают отдельную очередь из первого отдельного COMPUTE-only family (на Fold 7 ожидается `qf1 / queue0`).
  - Отсутствие отдельной compute-only family приводит к явному fail-closed; скрытого возврата prepared YOLO на qf0 нет.
  - Буферы, используемые обеими family, создаются с `VK_SHARING_MODE_CONCURRENT` для qf0 + экспериментальной family, поэтому ownership transfer между ними не требуется. Queue submission имеет отдельный host mutex.
  - Command pools prepared YOLO создаются для экспериментальной family. Timestamp pool используется только если family сообщает ненулевой `timestampValidBits`.
- Добавлена Test Lab кнопка `GPU queue isolation · qf0 GMC / qf1 YOLO`: снимает последний фактический queue-family ID YOLO, GMC/YOLO GPU intervals, queue-lock/fence wait и cross-queue overlap. Trace требует, чтобы live CV/HTP уже работали.
- Static checker обновлён под новый маршрут. Global priority HIGH и аппаратное физическое partitioning пока не реализованы; разные queue families всё ещё не являются доказательством отдельных физических GPU engines.
- Коммиты ветки: `b5bfad51ef3e68fe536ad4963750e842f31a57d8`, `7b65ef9d4e023fd8a94678eb656a035bb3d39fb0`, `daeffed8cc75314cdd1d86928783e6788619fd49`, `47647569460172cbd02794cebd11092baffd161e`, `133e07c24546fbc90686ff42ff9756e7a51c077e`, `35a8adbe57a8ea8d73934ad609d6f59870c108c1`, `61185a9f720466284307af47ac6a7599dfe73d0f`, `f18587c0cd23131052c7daa591d0d1bc02a92f10`, `2c084d1e2a87b0ee36c4c85f8030858ea6a18c3c`.
- Статус на момент записи: source committed; checker, Kotlin/native compile, Android CI и Fold 7 runtime ещё не подтверждены. Не считать изоляцию аппаратно доказанной до реального теста на устройстве. A10 training и `main` не затронуты.

- CI correction: run `52747907893` (head `56a9198bd387e85fce5c3b54f70242517c37f18c`) failed at the static queue contract checker because the checker expected an active-route marker in the now-removed matrix report. The live qf1 trace header now explicitly identifies `preparedYoloRoute=ACTIVE_EXPERIMENTAL_ROUTE` (fix `fb011d10dbdf520ba68cc3278bd4d29caf9fd004`). This was a checker/test-contract failure, not a Kotlin or native compiler result; compile stages had not started. A new CI run is required for the corrected head.

- Повторный Android CI run `52748087573`, head `36645fbc82c443eec5a43dfd3a45f341f7e9e6c7`, поставлен в очередь после checker fix. Workflow сразу возвращён к manual-only отдельным commit `3ddda03edbfa8e0740611c619dbe532781a0827e`. Результат сборки пока не известен.

- После checker correction run `52748087573` (head `36645fbc82c443eec5a43dfd3a45f341f7e9e6c7`) прошёл static contract checker и все последующие source/dataset checks. На последнем poll выполнялся `Cache Android SDK packages`; APK/native compilation ещё не начались.
- Последующие commits после первоначального списка: `61185a9f720466284307af47ac6a7599dfe73d0f` (удаление старых UI тестов), `f18587c0cd23131052c7daa591d0d1bc02a92f10` (checker cleanup), `2c084d1e2a87b0ee36c4c85f8030858ea6a18c3c` (queue family capture без зависимости от timestamps), `40d435bf169274a2f423c9ebf8521a02c1f4c31b` (уточнение qf routing comments), `d9743646da9c0e87a7cc8e94dc87a0c6cf1ad0c3` (trace включён в report), `3f407ef90bc3991acf9f7f29bf74ec121a8284c4` (trace newline), `fb011d10dbdf520ba68cc3278bd4d29caf9fd004` (active qf1 route marker), `dc0610119e0dc44cce40344a5e8def0d7d7fc642` (CI failure/fix record), `36645fbc82c443eec5a43dfd3a45f341f7e9e6c7` (temporary CI trigger), `3ddda03edbfa8e0740611c619dbe532781a0827e` (restore manual-only workflow), `817c643093e30cca0add0b2f89f63c793bc06187` (CI run record).

- CI `52748087573`: после успешных static/source checks перешёл через SDK setup и на последнем poll выполнял `Set up Gradle`; build APK/native compile пока не завершён. Job logs endpoint вернул BlobNotFound, поэтому точный внутренний прогресс шага недоступен. Не заявлять compile success.
- Даже при успешном build это докажет только корректность реализации Vulkan queue-family маршрута. Отдельный физический Adreno engine/partition может быть подтверждён только замерами на Fold 7 и vendor-specific доказательством; qf1 сама по себе не гарантирует аппаратную изоляцию.


## 2026-12-30 — Удаление qf0 preprocessing route и жёсткое разделение GPU задач

### Реализация
- Удалён legacy/compatibility маршрут YOLO preprocessing через qf0/queue1: поле очереди, mutex, выбор очереди, диагностические идентификаторы и conditional submit.
- Все вызовы YOLO preprocessing (включая прямой dispatch без prepared slot) направлены только в отдельную COMPUTE-only queue family / queue 0. Command pool прямого и slot preprocessing создаются для этой же family.
- GMC остаётся только на qf0/queue0. qf0/queue1 зарезервирована исключительно для presentation; она не используется compute/preprocessing.
- Если отдельная COMPUTE-only family недоступна, Vulkan runtime завершается с явной ошибкой; возврата на qf0 нет.
- Обновлён статический контрактный checker: он требует отдельный YOLO route и запрещает любые ссылки на прежнюю qf0 preprocessing queue.

### Проверка
- Implemented: изменения исходника и checker опубликованы в этой ветке.
- Static checker, Kotlin/native build, Android CI и runtime на Fold 7: пока не запускались/не подтверждены.
- Физическая независимость Adreno engines не заявляется: Vulkan queue-family separation подтверждает логическую маршрутизацию, но не гарантирует отдельные физические GPU partitions.
- `main` и активное обучение не затронуты.


### CI status update — GPU queue isolation
- Android CI run 52753651714 (run 1770) passed the Vulkan queue contract checker and subsequent UVC/GMC/CameraX/static dataset-audit checks; at this update it was still running during Android SDK package caching, so native compilation, unit tests and APK build were not yet confirmed.
- The first run 52753593501 (run 1769) failed at the queue checker because it used the earlier checker revision; it is superseded by run 1770 and is not evidence of a compiler failure.
- Final diagnostic-only source/checker refinements were pushed after run 1770. Run 52753816101 (run 1771) was queued against the latest source; result pending. Workflow trigger was restored to manual-only immediately after each temporary push-triggered run.


## 2026-12-30 — ADPF accounting correction (experimental 5 ms profile)

### Implemented
- ADPF now uses an explicitly labelled experimental 5,000,000 ns target for the first mechanism test. This is not the product target; the 13.33 ms product profile remains a later step after the 5 ms behavior is measured.
- Captures PerformanceHintManager.getPreferredUpdateRateNanos() and includes it in each successful report.
- Measures CPU time with Debug.threadCpuTimeNanos() on the actual detectPrepared caller thread. It does not estimate CPU as wall time minus GPU time.
- Each report states its measurement boundary: CPU is inference-caller-only; worker CPU and capture/copy CPU are not included.
- GPU duration is explicitly labelled GMC + YOLO Vulkan only. Present GPU timestamps are not available in this detector-side report and are not represented as measured.
- Reports registered worker TIDs and inference caller TID for auditability.

### Verification status
- Implemented: AdpfGpuWorkloadSession.kt updated on feature/adpf-gpu-workload-hints.
- Android/Kotlin compile, unit tests, Android CI and physical Fold 7 measurement: not run / not verified in this change.
- The 5 ms target is an experimental ADPF deadline request, not a guaranteed GPU frequency or performance mode.
- main, the GPU queue isolation branch and active A10 training were not modified.

- Android CI validation requested for this ADPF revision; a temporary push trigger was scoped to this feature branch and the ADPF source/WORK_LOG paths, then restored to manual-only immediately after triggering.

- CI trigger caveat: no workflow run was returned for the scoped push-trigger commit when queried. Therefore Android CI must be treated as not started/not verified; the workflow YAML is confirmed restored to workflow_dispatch-only.

- CI validation trigger marker for ADPF worker/present accounting.

- CI marker: ADPF nullable-manager compile fix validation.

### CI failure analysis and Kotlin fix (2026-12-30)
- Android CI run #1775 failed in `:ai-backend-litert:compileDebugKotlin`, not in native Vulkan compilation or unit-test assertions.
- Exact compiler diagnostic: `AdpfGpuWorkloadSession.kt:53:20 Only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type PerformanceHintManager?`.
- Root cause: Kotlin did not retain the nullable `manager` smart-cast inside the `runCatching` lambda. Fixed by capturing `val hintManager = manager ?: return status` before entering the lambda and invoking `createHintSession` on that non-null local.
- Updated stale class KDoc to reflect the now-included measured GMC, YOLO-preprocess and tracker executor CPU samples; capture/copy remains excluded.
- Fix commit: `224ed7e1f18dc1cd2a9122589f5372f58daf2ed4`.
- Validation run #1776 (`52787904986`) was queued from marker commit `66508c037850cf9b912e4c69fbfe291bae89b71f`; awaiting result at log update time.
- Workflow was restored to `workflow_dispatch` only in `62183b326b852a459dc93ae60a6a333a38ecb0a6`.


## 2026-12-30 — Adaptive candidate quarantine: implementation slice 1

- Branch: `feature/adaptive-tracking-lk-quarantine`; based on ADPF branch; `main` untouched.
- Implemented `CandidateQuarantine` in `ai-core`: bounded serial candidate state, confidence/association evidence, candidate-local support from the already existing GMC/LK flow rows (five-float records, half-resolution source coordinates), adaptive evidence-based confirmation, bounded stale-state expiry, evidence-ranked capacity handling, and diagnostics.
- Wired quarantine before Rust tracker births in `VisDroneDetector`. First observations and pending candidates are not passed to the tracker or returned as visible detections. Existing confirmed-track detections are allowed through; recovery candidates remain on the existing recovery association input and are not used to create births.
- P3 descriptors are filtered to the admitted detection indices so tracker feature rows remain aligned.
- Added deterministic unit tests for hidden first observation, LK-supported confirmation, repeated-evidence confirmation when LK support is absent, LK advancement on non-detector frames, pass-through of existing confirmed tracks, and bounded evidence-ranked overflow.
- Important limitation: existing LK is scene-wide sparse flow, not an object-specific optical-flow tracker. The quarantine samples points already inside each candidate ROI; small/low-texture objects can have no local LK points and therefore require stronger repeated detector evidence. No second LK module was added.
- Status: implementation committed; targeted tests and Android CI not yet run; no physical-device verification. Adaptive confirmed-track cadence redesign remains a separate next slice; the current cadence controller still contains legacy fixed-rate reference parameters and global GMC-motion boosting and must not be treated as final.


## 2026-12-30 — Adaptive confirmed-track cadence: implementation slice 2

- Replaced the controller's optional fixed T/D reference mode with adaptive-only scheduling. Removed fixed interval constructor parameters and fixed-rate diagnostic mode.
- Tracking and YOLO schedules remain independent. Unconfirmed YOLO candidates are retained only in diagnostic counters and do not influence either schedule.
- Confirmed track cadence now rises to every accepted source frame when confirmed-track motion is high, confidence is low, LK support/coherence is poor, or a confirmed track is temporarily missing within lifecycle grace. Stable, high-quality tracks ramp back toward the lower update rate.
- Added LK support/coherence fields to `Detection`; values are sampled from the already computed GMC/LK rows inside each confirmed track ROI. No new LK dispatch or per-candidate jobs.
- Detector cadence accelerates independently for low-confidence confirmed tracks, with a bounded urgency hold; track speed/LK urgency does not force YOLO to run every tracking frame.
- `SharedAiPipeline` now passes confirmed detections to cadence; global GMC camera motion no longer drives tracking or detector cadence.
- Added controller tests for source-rate urgency, stable adaptive cadence, low-confidence detector acceleration, candidate-count isolation, and reacquisition after track loss.
- Status: code committed; CI run #1777 was started against the earlier quarantine-only snapshot and is still in progress at the time of this log update. The latest cadence commits are not yet CI-validated. No physical-device verification.


### CI checkpoint — Android CI #1777
- The AI core / preprocessing / YOLO unit-test step completed successfully on the earlier quarantine-only snapshot.
- The full Production + Test Lab APK build for #1777 is still running; this run predates the confirmed-track cadence rewrite and therefore does not validate the current branch head.


### Overlay / target-selection audit
- Found and removed a Test Lab overlay fallback that drew raw `yoloCandidates` whenever the confirmed tracker list was empty.
- Overlay now receives only `result.detections` (Rust-confirmed tracks). Raw candidates remain available only for diagnostics/archive traces; they cannot flash on screen or enter tap-to-follow through the overlay.


### CI checkpoint update
- Android CI #1777 completed its unit-test step and full Production + Test Lab release APK build successfully, including native compile-flag inspection and tracker/HTP packaging checks. It validated the quarantine-only snapshot, not the later cadence/overlay changes.
- Android CI #1778 was cancelled before validation.
- Android CI #1779 is queued for the latest quarantine + adaptive cadence + overlay changes. Workflow trigger has been restored to manual-only; no persistent push trigger remains.


### Confirmed-track quality coupling
- Poor/absent local LK support on a confirmed track now raises tracking to source-frame cadence and independently shortens the detector interval for a bounded reacquisition window. High track speed raises tracking cadence but does not by itself force YOLO.
- Added a test assertion that LK degradation accelerates detector cadence independently of the tracking update path.


### Final source-audit checkpoint for this slice
- Confirmed-track observation gaps within lifecycle grace now accelerate both tracking and detector schedules; the new unit test covers that case.
- The latest validation marker is Android CI #1781; it includes the observation-gap test and LK-driven detector urgency. The workflow YAML is verified back to `workflow_dispatch` only.
- #1777 passed full build for the earlier quarantine-only snapshot. #1779 is validating the adaptive cadence/overlay snapshot; #1781 is queued for the latest source. No physical-device verification has been performed.


### CI failure and corrective cleanup
- Android CI #1779 reached Kotlin compilation and failed because `CameraAiTestActivity` still instantiated the removed fixed-rate controller parameters.
- Source audit showed those parameters belonged to two explicit `FIXED_T15_D10` / `FIXED_T20_D10` comparison passes, not to the new controller itself.
- Removed both fixed cadence passes and all fixed-rate target fields from the Test Lab comparison. Retained a three-pass adaptive-only comparison for GMC workgroup/early-exit and Present on/off. The adaptive controller is now the only cadence mode in Test Lab.
- #1781 predates this cleanup and is not expected to validate it; a new CI run is required. No physical-device verification.


### CI run #1781
- #1781 failed at the same two stale `fixedTrackerIntervalNs` / `fixedDetectorIntervalNs` references in Test Lab; this run was triggered before the A/B configuration removal commit.
- Android CI #1782 is now running against the snapshot that removes those references and all fixed T/D passes. The workflow trigger is restored to manual-only.


### Scenario reset correctness
- Added `CandidateQuarantine.reset()` and wired it into `VisDroneDetector.resetTrackingState()`, clearing pending candidates and prior confirmed-track boxes when Test Lab switches independent video scenarios.
- Added a unit test proving a pending candidate cannot carry evidence across a scenario reset.


### Quarantine epoch isolation
- Quarantine now resets on non-monotonic source timestamps, invalidating pending evidence across a source epoch boundary.
- Prepared-frame tracker resets also clear quarantine and prior confirmed-track boxes.
- LK rows with non-finite validity flags are ignored.
- Added a unit test for non-monotonic timestamp reset.


### CI checkpoint #1782
- The AI core / preprocessing / YOLO unit-test step passed after removal of fixed cadence A/B passes.
- Production + Test Lab APK build is in progress. This snapshot predates the final quarantine reset/epoch-isolation additions; #1783 will validate those latest changes.


### LK sampling allocation reduction
- Replaced per-point temporary list creation with direct finite-checked float reads in candidate-local LK sampling. This keeps the bounded serial CPU scan lightweight when the pending pool is full.


### Confirmed-track epoch reset
- `VisDroneDetector` now clears both pending quarantine evidence and the confirmed-track bypass cache on non-monotonic source PTS or a prepared-frame tracker reset. This prevents a stale prior-epoch box from bypassing quarantine.


### Latest validation queue
- Android CI #1784 is queued against the latest source, including reset on non-monotonic PTS, clearing the confirmed-track bypass cache, the additional quarantine reset tests, and low-allocation LK sampling.
- #1782 has passed AI core / preprocessing / YOLO unit tests; its APK build remains in progress. #1784 will be the validation run for the latest branch snapshot.


## 2026-12-30 — Correct detection debounce: LK removed from admission

### Evidence and correction
- Test Lab archive from build #1784 (gitCommit=3eb0a09193f263702491772ea05b57989cf29cf6) is a runtime log archive, not evidence that the latest source changes passed CI.
- In that archive, YOLO executed and returned candidate boxes (for example 48 on the first logged CV result), while the quarantine counters showed pending candidates and zero visible detections. This localizes the observed regression after YOLO decode, in candidate admission/tracker input.
- User clarified the intended architecture: **LK is only for adaptive cadence of confirmed tracks. It must not decide whether a new object is detected or admitted.** Detection debounce is a time-based anti-flicker guard.

### Implemented on feature/adaptive-tracking-lk-quarantine
- Replaced LK-dependent candidate confirmation with time-based debounce using repeated detector observations, canonical class family and box IoU only.
- New candidates remain hidden until at least two detector observations span the minimum presence duration (default 120 ms). A gap longer than 500 ms expires the pending candidate; skipped detector frames do not create or confirm candidates.
- Removed GMC/LK rows, LK support and LK coherence from the candidate-admission API and decision.
- Moved existing GMC/LK box-local quality measurement into the separate ExistingLkFlowQuality helper. It is consumed only when constructing already-confirmed track detections for adaptive cadence.
- Kept the bounded candidate pool, evidence-ranked overflow handling, confirmed-track bypass, scenario reset and non-monotonic timestamp epoch reset.
- Updated detector integration and debounce unit tests, including stationary detections with no LK evidence and short-lived flicker rejection.

### Status
- **Implemented:** commits f2eb2cd4, 1fa875d4, 9ff16ee3, c72472c4, 35b274bf, 8a1b0412 on this feature branch.
- **CI passed:** not yet run for these commits. The #1784 archive is runtime evidence from its own APK, not a CI result for this fix.
- **Physical-device verified:** not yet verified after this correction.
- main remains untouched; no PR or merge created.

## ADPF per-frame timing correction — 30 Dec 2026

- **Implemented:** native Vulkan GPU interval records now carry the source `frameSequenceNumber` for GMC and prepared YOLO dispatches. A per-frame query returns the GMC/YOLO GPU interval union only when calibrated cross-queue timestamps and compatible timestamp domains are available; overlap is subtracted using the existing wrap-aware interval intersection helper. Missing or incompatible measurements return an explicit unavailable reason.
- **Implemented:** GMC JNI now accepts and forwards the source frame sequence. Kotlin `PreparedFrame` captures a separate `SystemClock.uptimeNanos()` start timestamp for the ADPF work period; ADPF uses an uptime-based end timestamp as well.
- **Implemented:** ADPF no longer parses the global rolling GPU timing string, sums unrelated latest intervals, or reports `Debug.threadCpuTimeNanos()` as CPU duration. Until per-frame CPU wall-work spans are instrumented, CPU duration is explicitly zero and diagnostics say `cpuCoverage=NOT_YET_MEASURED`. Frames without exact GPU correlation are skipped rather than reported with guessed timings.
- **Not yet verified:** Android/native compilation and CI for these changes. No physical-device verification has been performed. The 5 ms target remains experimental and is not accepted as a product target.
- **Additional hardening:** GMC history reset now clears the bounded GPU interval history, preventing a reused source sequence from matching a stale record. ADPF diagnostics expose the exact frame sequence and explicitly mark Present GPU time as excluded because it is not correlated to that frame.

- **CI feedback:** Android CI #1786 (`52806447435`) reached Kotlin compilation and failed on one stale diagnostics reference to the removed `adpfWorkerCpuNs` variable. The reference was removed in `90de0849`. CI #1788 (`52806974697`) was queued for the corrected branch snapshot; no CI pass is claimed yet.


## 2026-12-30 — Candidate quarantine: remove hard 500 ms gap reset

### Implemented
- Removed the 500 ms maximum-observation-gap parameter and expiry path from `CandidateQuarantine`.
- A candidate's debounce window now survives arbitrarily long intervals without detector observations; the next matching observation is evaluated against its original first-seen timestamp.
- Pending candidates remain hidden and are still bounded by the existing capacity/evidence-ranked overflow policy. A single transient observation is not admitted merely because time passes; another matching detector observation is still required.
- Diagnostics now explicitly report `candidate_debounce_gap_reset=DISABLED`.
- Updated unit tests: a long detector gap no longer resets the debounce window; a one-observation candidate remains hidden and pending rather than being expired by a 500 ms timer.

### Verification
- Implemented: commits `efeebba1` and `e0ed27e7` on `feature/adaptive-tracking-lk-quarantine`.
- CI: not yet run for this change.
- Physical-device verification: not performed.
- `main` untouched; no merge or PR created.


## 2026-12-30 — Candidate quarantine: switch from elapsed time to detection count

### Implemented
- Removed the 120 ms minimum-presence requirement and all candidate first-seen/last-seen debounce timing state.
- New candidates now require **three matching YOLO observations** by default. Matching still requires the same canonical class family and IoU >= 0.10; one candidate can be matched at most once per detector execution.
- A long gap between YOLO executions does not erase prior matching observations. Time is still used only to detect non-monotonic source timestamps / a new source epoch, not to confirm a candidate.
- First and second observations remain hidden and are not passed to Rust Tracker or overlay. The third matching observation is admitted.
- Existing confirmed-track detections continue to bypass new-object quarantine. LK remains excluded from candidate admission and is reserved for confirmed-track cadence.
- Diagnostics now report `candidate_quarantine_required_observations=3` and `candidate_quarantine_confirmation=YOLO_OBSERVATION_COUNT`.

### Tests updated
- Three matching detections are required regardless of elapsed time.
- Stationary candidates confirm without LK evidence.
- A single transient detection remains hidden.
- A long detector gap preserves the prior observation but does not reduce the three-observation requirement.
- Skipped detector frames do not count as observations.

### Verification
- Implemented: commits `2cdb2bb5` (logic) and `86382f4d` (tests) on `feature/adaptive-tracking-lk-quarantine`.
- CI: not yet run for this change.
- Physical-device verification: not performed.
- `main` untouched; no merge or PR created.


## 2026-12-30 — Remove duplicate candidate quarantine; Rust owns confirmation

### Implemented on `feature/adaptive-tracking-lk-quarantine`
- Removed `CandidateQuarantine` from the VisDrone detection path. No Kotlin-side candidate admission gate remains.
- Every decoded YOLO tracker candidate now reaches the Rust tracker, including the first observation. P3 descriptors remain aligned with the complete unfiltered candidate list.
- Rust is the single owner of tentative/established track lifecycle. Kotlin builds `InferenceResult.detections` only from native `Hit` rows; the Rust tracker emits a hit for a new identity only when its internal `credible/ready/pending` checks allow it, and its prediction/recovery paths are restricted to previously reported established identities.
- Overlay and target-selection consumers receive `InferenceResult.detections`, not raw `yoloCandidates`; raw YOLO candidates remain diagnostics only.
- Preserved `ExistingLkFlowQuality` as a separate helper. It measures the already-computed GMC/LK rows inside returned track boxes and is used only for confirmed-track cadence; it does not participate in detection admission.
- Deleted `CandidateQuarantine.kt` and its obsolete three-observation unit tests. Moved `ExistingLkFlowQuality` into its own source file. No compatibility or fallback route was added.
- Tracker diagnostics now state `trackerVisibility=RUST_ESTABLISHED_ONLY`.

### Verification
- Implemented: source changes committed on `feature/adaptive-tracking-lk-quarantine`; `main` untouched; no PR or merge created.
- CI passed: pending for this change.
- Physical-device verified: not performed.


### Follow-up validation notes — 2026-12-30
- Added the package declaration and Kotlin math imports to the extracted `ExistingLkFlowQuality.kt` helper in commit `08c5e1ee`.
- Android CI run #1789 (`52809167164`) passed, but it validates the earlier three-observation quarantine snapshot, not this removal.
- Run `52811743940` was triggered against the first removal snapshot before the helper package fix; it is not the final validation target.
- Run `52811852403` was triggered against corrected source commit `d24a02382be43d457bbad788816e8901b499f42b`; it is pending/queued at the time of this log update.
- The temporary branch-scoped push trigger was removed immediately; `.github/workflows/android.yml` is restored to `workflow_dispatch` only.
- Static source review confirms no remaining `CandidateQuarantine` source or test paths, raw YOLO candidates feed Rust, and Test Lab overlay reads only `InferenceResult.detections`. No physical-device test has been performed.


## 2026-12-30 — Test Lab GPU telemetry sampling at 1 Hz

### Implemented
- Reused the existing RootCore read-only RootTelemetryReader; no second root execution path or caller-controlled sysfs path was introduced.
- Changed the Test Lab DeviceTelemetryManager sampling interval from 5 seconds to 1 second. Existing KGSL gpuclk/gpubusy, devfreq frequency/utilization, CPU frequency, and thermal-zone reads are now sampled on that cadence while file logging is enabled.
- Added monotonic elapsedRealtime and uptime millisecond timestamps to each device_telemetry record so samples can be aligned with ADPF/frame timing without relying only on wall-clock log timestamps.
- Root telemetry remains in the :testlab module; no Production source or runtime dependency was changed. RootCore access remains read-only and the existing 30-second connection retry policy is unchanged.
- Sampling uses the existing single-thread scheduleWithFixedDelay worker; if a sample itself takes longer than one second, the actual cadence will be slower rather than overlapping root reads.

### Verification
- Implemented: commit 02c97c21b78793122ac9851be09a515bc443801b on feature/adaptive-tracking-lk-quarantine.
- CI-passed: not yet run for this change.
- Physical-device-verified: not yet verified; actual Fold 7 sysfs readability and observed 1 Hz cadence still require a live Test Lab archive.
- main untouched; no PR or merge created.

### CI validation for 1 Hz telemetry
- Android CI run #1790 (run ID 52820268887) was triggered by a temporary branch-scoped push trigger against commit da527b26f48d8f42d6da73d5ab9189175b7069b6, which contains the telemetry change. The trigger was immediately removed in commit 6c182fe73753ff52851a039e440f854294711db2; workflow_dispatch-only configuration was re-verified.
- At this log update, CI run #1790 is in progress; no CI pass is claimed yet.


## 2026-12-30 — Vulkan global priority experiment (Quinn P2)

### Implemented
- Added a mandatory capability query for `VK_EXT_global_priority` + `VK_EXT_global_priority_query` on the selected GMC queue family, using `vkGetPhysicalDeviceQueueFamilyProperties2`.
- Requests the highest advertised qf0 priority in order REALTIME, HIGH, MEDIUM. If REALTIME is explicitly rejected with `VK_ERROR_NOT_PERMITTED_EXT`, retries HIGH only when the query advertised HIGH; if an elevated priority is rejected, retries the Vulkan default MEDIUM with no priority pNext. Other device-creation errors fail initialization.
- Records the accepted family priority as `qf0_global_priority` in SWAPCHAIN_READY diagnostics. This is intentionally named qf0, not GMC-only: Vulkan global priority is attached to the queue-family create info, so it applies to both qf0/queue0 (GMC) and qf0/queue1 (Present) on this topology.
- No backend, queue-family, or processing-path fallback was introduced. If the required query extensions or queue-family query are unavailable, initialization fails explicitly.
- P3 review: the working branch already has no preassigned presentation queue, no GMC/YOLO queue fallback, and uses per-queue submit locks for normal Present submit/present. Its qf0/queue1 is the dedicated Present queue; excluding qf0 indices 0 and 1 as proposed in the main-branch patch would remove the only known presentation candidate on the Fold 7 topology. No P3 source change was made.
- P1/P4 were not transplanted: the working branch cadence controller and Rust tracker path differ materially from the main snapshot Quinn audited; the current branch has no `motionMagnitudePx` motion-boost block, and recent user direction is to keep tracker/filter admission frozen. P5/P6 require locating and reviewing their current branch call sites; the proposed `wallNs - gpuNs` CPU estimate is not accepted because concurrent GPU/CPU work and waits make it non-equivalent to measured CPU execution.

### Verification
- Implemented: commits `de96f43d1bd23b7e275fbf5143e62bd4d1ff7883`, `99ef617d7127e38d91bb29b1a4e0e104342cb125`, `1d6d9e4ac681ab6c2e9ed62e1551c8005bf31778` on `feature/adaptive-tracking-lk-quarantine`.
- CI-passed: not yet run for this change.
- Physical-device-verified: not performed; the accepted priority and any GPU-frequency response must be read from a live Fold 7 run.
- `main` untouched; no PR or merge created.


### CI trigger outcome
- Temporarily enabled a push trigger scoped only to `feature/adaptive-tracking-lk-quarantine` in commit `92cd10e3a893e59c3778bdb6a4061796284ee383`, then restored `workflow_dispatch`-only in commit `d59a08af5829e9de63e0e26ff92bfa54c319a16f`.
- The GitHub API-created commit did not produce a push workflow run (no run associated with the marker commit and no combined status checks). The workflow trigger is restored; CI remains unverified. No build success is claimed.


## 2026-12-30 — Branch-aware review of Quinn P1–P6

### Audit findings against the actual working branch
- P1: rejected as a direct transplant. `main` still has the old `motionMagnitudePx >= 8px` block that forces YOLO on every motion result. This branch replaced it with confirmed-track speed/confidence/LK-quality urgency and independent tracker/detector schedules. Reintroducing the old motion signal and 1-second hold would regress the current policy. Existing forced reacquisition remains tied to initial search, track loss, continuity loss, and timestamp reset; no cadence/filter policy change was made in this audit.
- P2: retained as an experiment, but its scope is qf0-family priority, not GMC-only priority. Vulkan queue global priority is attached to the queue-family create info; on this device topology qf0 includes GMC queue0 and Present queue1. The proposed three `VkDeviceQueueCreateInfo` entries all naming the same family are not transplanted. Current implementation uses one queue-create info per requested family and reports `qf0_global_priority`. A successful device creation proves only that the driver accepted the requested family priority; it does not prove a GPU clock increase or GMC-only scheduling boost.
- P3: already implemented on this branch. Presentation queue starts null, only qf0/index1 is considered as the dedicated Present queue on the current graphics family, GMC and isolated YOLO queues are excluded, Present returns an explicit failure if no dedicated queue is available, and normal submits use per-queue locks. Quinn's suggested exclusion of qf0 indices 0 and 1 would also remove the currently allocated Present candidate. No P3 source change made.
- P4: no new pre-tracker filter added. Rust already separates high-score track birth from low-score recovery: new tracks require `reportable(d)` and the birth policy based on `seed=max(low_thresh,new_thresh)`; NMS-dropped recovery boxes are considered only when existing tracks are present and are used to update/re-associate those tracks, not to create births. The proposed 6x12 px minimum and cross-class IoU suppression could erase small distant drone detections; the existing Rust lifecycle remains authoritative. Tracker/filter admission remains frozen per user direction.
- P5: confirmed current behavior: overlay returns without drawing when native presentation geometry is null. A synthesized CENTER_CROP geometry is not yet safe to apply because the native geometry includes the Surface currentTransform; the fallback must preserve the composed rotation/transform, not just source rotation. No guessed geometry was introduced. Keep this as an open issue until the fallback transform can be derived and tested.
- P6: target remains experimental 5 ms. The YUV/YOLO preprocessing executor is already registered in the ADPF session, and its measured thread CPU time includes the native preparation/copy work; GMC and tracker workers are also registered. Replaced the previous zero CPU duration with the sum of actual per-thread CPU measurements from GMC, YOLO preprocessing, tracker, and inference caller. Did not use `wallNs - gpuNs`. This is cumulative thread CPU time, not a GPU-frequency guarantee.

### Verification
- Implemented: measured CPU reporting in `AdpfGpuWorkloadSession.kt` and `VisDroneDetector.kt`; source commits `410433fb6fd95eae9e87d9c8ae44bf140fbb90da` and `47120ab50bcbbe3e6a11d300fdff776c84eeab1e`.
- CI-passed: not yet run for the P2/P6 source changes.
- Physical-device-verified: not performed. Need confirm the live `qf0_global_priority` value and compare GPU frequency/busy with identical Present/GMC/YOLO workload.
- P1/P3/P4: source audit only; no code change.
- P5: confirmed defect, implementation deferred pending exact composed-transform handling.
- `main` untouched; no PR or merge created.


## 2026-12-31 — Experimental Vulkan queue-role swap: GMC qf1, YOLO qf0

### Implemented
- Swapped queue roles on `feature/adaptive-tracking-lk-quarantine`: GMC uses qf1/queue0 (the dedicated compute-only family); YOLO preprocessing uses qf0/queue0; Present uses qf0/queue1.
- Device creation now requests one queue from the GMC family (qf1) and two queues from qf0. Initialization fails closed unless qf0 exposes at least two GRAPHICS+COMPUTE queues and qf1 exposes a COMPUTE-only queue. No queue-family or backend fallback was added.
- Moved the existing GMC Global Priority request/query to qf1. The diagnostic is now `gmc_global_priority`; the priority applies to the GMC family only. YOLO and Present remain on qf0 at normal queue-family priority.
- Reused the existing queue handles, command pools, per-queue submit mutexes, and concurrent buffer sharing: GMC resources belong to qf1; prepared YOLO resources belong to qf0; Present command pool belongs to the selected qf0 presentation queue.
- Separated Present timestamp valid-bit handling from GMC timestamps. Present now reads the valid-bit count of its selected presentation family rather than incorrectly reusing GMC's qf1 timestamp width.
- Updated Test Lab queue-topology trace labels and the static Vulkan queue contract checker for the new role assignment.
- No changes to GMC/YOLO algorithms, Rust tracker, detector cadence, ADPF policy, UVC copy path, or qf2 transfer usage.

### Verification
- Implemented: native queue routing commit `c03abc2a408da7a9d2d70b32ba2366f4e3c61f89`, diagnostics `14a8d5a9eed64c0478b2f5540fe557d98a3eca66`, qf1 pinning `c648c03341c4f332d86b24315d298e2482ece068`, Test Lab labels `f46c90d2f5d00cfa41c0caed450b3697c0306af0`, static checker `47752670fb02fefb6278c17dad0d176034bff306`.
- CI-passed: not yet run for this queue-role swap.
- Physical-device-verified: not yet verified on Galaxy Z Fold 7. Must confirm SWAPCHAIN_READY reports GMC family 1/index 0, YOLO family 0/index 0, Present family 0/index 1, plus live qf1 global-priority result and stable presentation.
- `main` untouched; no PR or merge created.

### CI trigger for queue-role swap
- Temporarily enabled a push trigger scoped only to `feature/adaptive-tracking-lk-quarantine` in commit `9a08ac3155dcc3373208237b84f0db1d0c60b847`; Android CI run #1794 (ID `52841345793`) started against that commit, which includes the queue-role swap and contract updates.
- Immediately restored `.github/workflows/android.yml` to `workflow_dispatch` only in commit `b4acb7d159b95d336ef73ada419fad136ecff8aa`; the branch workflow has been re-fetched and confirmed manual-only.
- CI status at this log update: run #1794 in progress. The run is not yet a pass.
 
## 2026-12-31 — Correct finite-point dispatch for Vulkan LK

### Implemented
- Read back the GPU compact-stage candidate counter only after the GMC fence, with an explicit compute/transfer-to-host memory barrier and non-coherent invalidate.
- Added candidateCount and finiteSelectedPoints to the GMC timing trace. finiteSelectedPoints is min(candidateCount, 128) for a non-overflowed compact list; overflow (candidateCount > 32768) yields zero because the select shader deliberately writes NaN to every slot in that case.
- Corrected the LK dispatch contract: gmcPointCounts[slot] now stores the actual finite selected prefix, not the fixed capacity 128. The next frame dispatches LK only for those valid points; NaN-padded workgroups are no longer dispatched.
- Preserved the fixed 128-slot / 5-float Rust flow-output ABI. Unused records remain zero; only the valid prefix is copied and converted.
- Did not change the LK math, workgroup size, queue priorities, queue topology, candidate sorting, or the 128-point capacity.

### Verification
- Implemented: 295e2a4227a11c5fa4dc92e97d433d6fa740010b (candidate counter visibility/readback and telemetry); e1e3b078b80237dfd404e0984b80dd541467b306 (finite-prefix LK dispatch).
- CI-passed: pending Android CI run #1795 (run ID 52849778151), queued against the source changes; no pass claimed.
- Physical-device-verified: not yet verified on Galaxy Z Fold 7. Validate candidateCount, finiteSelectedPoints, lkPoints, and gmcFinitePairs on the same clip under qf0 and qf1.
- The temporary push trigger was restored immediately; the workflow is manual-only again.
- main untouched; no PR or merge created.

### Follow-up — Enable convergence-based LK early exit
- Confirmed the LK shader already implements convergence exits, but the native production default was disabled (earlyExitMode=0); the Kotlin/native setter also existed.
- Enabled the existing convergence-based early exit by default (gmcLkEarlyExit=1). No new LK algorithm or fallback path was introduced.
- The shader exits when the update magnitude is below EPS or when consecutive updates satisfy the existing oscillation/convergence test. This may reduce average iterations, but tracking accuracy and latency impact still require the same-clip A/B check.
- Implemented: 58f56a74e04f91b6c45adea9da44992affdf55bb.
- CI-passed: pending; the earlier Android CI #1795 was queued before this follow-up commit and does not validate it.
- Physical-device-verified: not yet verified.


## 2026-12-31 — Declare DroneGCS as a game

### Implemented
- Added `android:appCategory="game"` to the Production app manifest and the Test Lab manifest so both installed variants declare the game category to Android.
- Kept the change limited to manifest metadata. No root-dependent controls, KGSL sysfs writes, governor changes, or frequency locks were added.
- GMC Global Priority on the dedicated qf1 remains part of the existing Vulkan queue-role implementation (see commits `c03abc2a408da7a9d2d70b32ba2366f4e3c61f89` and `c648c03341c4f332d86b24315d298e2482ece068`); this was not duplicated or changed in this manifest-only update.

### Verification
- Implemented: Production manifest commit `b2b45596768d2c67fbc2540dc81bcff474303e19`; Test Lab manifest commit `77228cdc1145f0591383774cc09d26c6e1ffaec6`.
- CI-passed: not yet verified for these manifest changes.
- Physical-device-verified: not yet verified. After installing the build, check whether Android/Game Booster recognizes the package as a game and whether the selected Game Booster performance profile changes GPU behavior under Present ON.
- qf1 global-priority runtime result remains unverified on Galaxy Z Fold 7; verify the live `gmc_global_priority` diagnostic reports the actual applied priority (not merely requested) and compare GMC latency.
- `main` untouched; no PR or merge created.


## 2026-12-31 — Require HIGH global priority for GMC qf1

### Implemented
- GMC's dedicated qf1 now selects only `VK_QUEUE_GLOBAL_PRIORITY_HIGH_EXT` from the queue family's advertised priorities.
- Removed the REALTIME-first selection and the silent retry that removed the priority request and created a default/MEDIUM device.
- If qf1 does not advertise HIGH, or `vkCreateDevice` rejects the HIGH request, Vulkan initialization now fails with an explicit diagnostic. `HIGH_APPLIED` is emitted only after successful device creation with the HIGH queue-create pNext.
- Existing queue topology is unchanged: GMC qf1/queue0, YOLO qf0/queue0, Present qf0/queue1.
- No root access, KGSL sysfs writes, or GPU frequency locks added.

### Verification
- Implemented: commit `a87cf2ead1c60d463b89196736922d94b5a37626`.
- CI-passed: not yet. The Android workflow on this branch is `workflow_dispatch` only; no dispatch action is available in this session.
- Physical-device-verified: not yet. Fold 7 must report `gmc_global_priority=HIGH_APPLIED`; otherwise capture the explicit init error and driver-advertised priorities.
- `main` untouched; no merge created.


## 2026-12-31 — Keep Vulkan video presentation alive when GMC HIGH priority is unavailable

### Implemented
- Corrected the strict GMC HIGH-priority initialization change after build 1799 showed decoded/published video frames but zero presented frames and a Vulkan runtime that had not been created.
- GMC HIGH remains requested when the driver advertises it. If the priority extensions/query are unavailable, HIGH is not advertised, or Android policy rejects the HIGH queue-create request, initialization now preserves the shared Vulkan device and records an explicit non-HIGH diagnostic state.
- A rejected HIGH request retries device creation without the optional priority pNext; it never reports `HIGH_APPLIED` unless device creation succeeded with HIGH.
- Video presentation, YOLO, and GMC continue to use the same Vulkan device and the existing queue topology. No CPU GMC fallback, root access, KGSL sysfs writes, or GPU frequency locks were added.

### Verification
- Implemented: commit `d6815c1be22e5dcbf5ae12d0d7699757c593642c`.
- CI-passed: pending.
- Physical-device-verified: pending. On Fold 7, confirm video `presented` increases, `dropped` no longer accumulates continuously, and inspect `gmc_global_priority`. If HIGH is rejected, the status must explicitly show the medium-default priority state; do not treat it as HIGH.
- main untouched; no PR or merge created.


## 2026-12-31 — Set permanent Android application IDs

### Implemented
- Production `applicationId` is now `com.dronegcs`.
- Test Lab `applicationId` is now `com.dronegcs.testlab`, preserving side-by-side installation.
- Kept the existing Kotlin/Android `namespace` values (`ru.dronegcs` and `ru.dronegcs.testlab`) unchanged. These are source/resource namespaces, not the installed package IDs; keeping them avoids an unrelated R/BuildConfig/source-package migration.
- No manifest component class names or source package declarations were changed.

### Verification
- Implemented: commits `ddc98dcbb32a5f7e6170590006a4320e746f2a18` (Production) and `1ce9cef59ca2c2bd6180213832bbbccbdd9a89ef` (Test Lab) on `feature/adaptive-tracking-lk-quarantine`.
- CI-passed: pending; no build result is claimed for these application ID changes.
- Physical-device-verified: pending; install/upgrade behavior has not been tested on Galaxy Z Fold 7.
- `main` untouched; no PR or merge created.


## 2026-12-31 — Restore legacy package IDs and enforce stable release signing

### Implemented
- Restored Production `applicationId = ru.dronegcs` and Test Lab `applicationId = ru.dronegcs.testlab`; Kotlin namespaces remain unchanged.
- Both APKs now derive monotonically increasing CI version codes from GitHub Actions run number and attempt, so later builds can be installed as updates rather than being rejected as older versions.
- Added a dedicated `stableRelease` signing configuration in both application modules, sourced only from the Android keystore path/password/alias environment variables. Local builds without these values retain the existing debug-signing behavior.
- Android CI now requires the repository Actions secrets `ANDROID_KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`; it decodes the single persistent keystore into the runner temp directory and signs both Release APKs with it. CI fails before Release assembly if any secret is missing; it no longer silently emits a CI Release APK under an ephemeral runner debug certificate.

### Verification and remaining signing prerequisite
- Implemented: Production ID/version/signing commits `7e262d2`, `ed6a440`; Test Lab ID/version/signing commits `cfc2fac`, `552665a`; workflow commits `0296d50`, `9a9f932`.
- CI-passed: pending. No new build was started for this change.
- Physical-device-verified: pending.
- The persistent keystore has **not** been provisioned and the four GitHub Actions secrets have **not** been configured in this session. Release CI is intentionally blocked until the same long-lived keystore is supplied.
- Before claiming seamless update compatibility with an already-installed APK, compare its signing-certificate SHA-256 fingerprint with the persistent keystore certificate. If the currently installed build was signed by a disposable GitHub runner debug key and that private key is unavailable, Android requires a one-time uninstall/reinstall to move to the new stable certificate; subsequent updates will work in place.
- `main` untouched; no PR or merge created.


## 2026-12-31 — Rebalance Vulkan queue roles: YOLO QF1, GMC QF0/queue2

### Implemented
- Reassigned YOLO preprocessing to the dedicated compute-only QF1/queue0.
- Reassigned GMC to the universal graphics+compute QF0/queue2; Present remains QF0/queue1.
- Device creation now requests three QF0 queues and one QF1 queue. QF0 queue 0 is intentionally reserved/unused; queue indices are explicit in runtime state and diagnostics.
- Global priority is queried/requested for QF0 as a family. If HIGH is advertised and accepted, all QF0 queues share HIGH; if Android rejects the request, device creation retries at the default priority and reports the rejection. QF1 stays at its supported MEDIUM/default priority. No attempt is made to assign different global priorities to queues in the same family.
- Updated queue-family ownership for GMC and YOLO command pools, queue handles, presentation candidate selection, timestamp-family selection, and buffer-sharing diagnostics. No queue-family fallback was added.

### Verification
- Implemented: source changes committed on `feature/vulkan-queue-role-rebalance`; source-level consistency checks passed.
- CI-passed: not yet run.
- Physical-device-verified: not yet verified on Galaxy Z Fold 7. Must confirm runtime reports YOLO QF1/queue0, Present QF0/queue1, GMC QF0/queue2, and actual `gmc_global_priority` result. Compare same-workload GMC/YOLO/present latency and frame age; no performance gain is claimed.
- `main` untouched; focused PR only.


## 2026-12-31 — Test Lab HWC output diagnostics (CG-008)

### Implemented
- Added a Test Lab entry point for public AHardwareBuffer format/usage qualification at 1920×1080 and 1280×720, covering RGBA/RGBX, YUV420, P010 and P210 where the Android API level exposes them.
- Probe checks both `HardwareBuffer.isSupported` and an actual allocation/release attempt for GPU-sampled + composer-overlay usage, with and without CPU_WRITE_OFTEN.
- Added SurfaceFlinger layer-inventory and Perfetto capture instructions to the Test Lab copy/report flow.
- Corrected the Test Lab GPU queue trace labels and expected routing to GMC QF0/queue2, YOLO QF1/queue0, Present QF0/queue1, with QF0 family priority scope.
- Diagnostics explicitly state that allocation support is not proof of HWC DEVICE composition; Java probe does not expose vendor stride and does not submit a SurfaceControl buffer.

### Verification
- Implemented: source changes committed on `feature/testlab-hwc-output-diagnostics`.
- CI-passed: not run.
- Physical-device-verified: not run.
- Remaining CG-008 work: run the SurfaceControl child-layer buffer submission probe on Fold 7 and capture actual DEVICE/CLIENT composition on inner and cover displays. No production renderer or UVC/AI frame path changed.
- Queue-role implementation remains in draft PR #40; this branch is stacked on that queue branch.


## 2026-12-31 — CG-008: SurfaceControl test-layer submission

### Implemented
- Added a Test Lab-only button that creates a uniquely named child SurfaceControl layer under the activity root layer.
- Produces a visible RGBA test pattern through an ImageReader CPU-writable Surface, then submits its AHardwareBuffer using the public API 33 SurfaceControl.Transaction.setBuffer overload with a release callback.
- Clears the submitted buffer in a subsequent transaction and waits for the release callback. The callback waits for the supplied SyncFence before closing the Image and ImageReader. If the callback is delayed, the callback retains the resources instead of recycling/freeing the buffer early.
- Reports the exact SurfaceFlinger layer name, API level, buffer format/size/usage, submission result, release-callback state, and explicitly marks composition type as requiring SurfaceFlinger/Perfetto inspection.
- Added the SurfaceControl probe result to the Test Lab report archive. Updated capture instructions to find the exact diagnostic layer and inspect DEVICE vs CLIENT/MIXED.
- Fixed malformed Kotlin source in the first HWC probe slice: literal escaped newline fragments in the API-gated format block and output separator were replaced with valid Kotlin newlines.
- Uses public Android framework APIs only; no private VNDK or Production/UVC renderer changes.

### Verification
- Implemented: source committed on `feature/testlab-hwc-output-diagnostics`; commits include `1ed65c7`, `76d1539`, and `533564d`.
- Source inspection: UI button/report wiring and resource-lifetime path checked against Android API documentation. The probe is gated to API 33+ because the Java SurfaceControl setBuffer release-callback overload and SyncFence are API 33.
- CI-passed: not run; no Android compile/build was triggered.
- Physical-device-verified: not run. Must execute on Galaxy Z Fold 7 separately on cover and inner displays, then inspect the reported layer in SurfaceFlinger and Perfetto. No HWC DEVICE result or performance gain is claimed.
- Production renderer, UVC frame path, and AI/GMC queue routing were not changed in this stage. PR #42 remains draft and PR #40 remains unmerged.


### CG-008 implementation correction — direct HardwareBuffer producer
- **Correction:** the initial Java ImageReader-based producer sketch was not retained. Android's ImageReader documentation limits non-PRIVATE image formats to CPU_READ usage combinations and warns that CPU_WRITE usage can violate producer assumptions; therefore it is not a valid general producer for the requested CPU_WRITE + GPU_SAMPLED_IMAGE + COMPOSER_OVERLAY allocation.
- Replaced it with a Test Lab-only NDK helper: allocate the exact public RGBA HardwareBuffer usage combination in Java, fill the buffer with `AHardwareBuffer_lock/unlock`, and wait for the CPU unlock fence before SurfaceControl submission.
- The Test Lab module now builds a separate `libdronegcs_testlab_hwc.so`; this native helper is not added to the Production module. The SurfaceControl release callback waits for the compositor release SyncFence before closing the Java HardwareBuffer.
- Implemented source files: `testlab/src/main/cpp/CMakeLists.txt`, `testlab/src/main/cpp/HwcBufferWriter.cpp`, updated `testlab/build.gradle.kts` and `HwcOutputDiagnostics.kt`.
- **Verification:** source-only. No Android/NDK build, CI run, or Fold 7 test has been performed. The exact usage combination may be unsupported by the device; in that case the probe reports the capability/allocation failure without falling back to an incompatible buffer.


### CG-008 release-error safety addendum
- If the SurfaceControl release callback's SyncFence wait returns false or throws, the probe now retains the HardwareBuffer in a process-lifetime guarded collection instead of closing/recycling it without proof of safe release.
- Normal release closes the buffer only after the release fence signals (or is invalid, which Android treats as already signaled).
- This is intentionally a bounded one-buffer diagnostic leak only on a fence-error path; it favors memory safety over reclaiming a buffer whose compositor ownership is uncertain.

## 2026-12-31 — Repair stale Vulkan queue-contract CI gate after run #1806

### Finding
- Android CI run #1806 (53026095345) failed in step Enforce mandatory Vulkan compute queue separation, before Gradle/Android compilation. The step reported seven missing invariants.
- The checker still encoded the previous topology (GMC on a dedicated compute-only family and YOLO on QF0/queue0), while the source and Test Lab trace had already been updated to the approved topology: GMC QF0/queue2, YOLO QF1/queue0, Present QF0/queue1.
- The failed run therefore exposed a stale CI contract, not a compiler error. All later build/test/artifact steps were skipped; no APKs were produced by run #1806.

### Implemented
- Updated scripts/check_vulkan_queue_contract.py to assert the current queue roles, queue indices, QF0 three-queue/QF1 one-queue request, QF1 compute-only capability, and QF0 family-scoped priority request.
- Updated Test Lab trace assertions to require GMC QF0/queue2, YOLO QF1/queue0, Present QF0/queue1 and the QF0 family priority scope.
- Preserved fail-closed queue selection and all existing queue ownership, mutex, buffer-sharing, timestamp, and presentation checks. No runtime queue assignment or priority behavior was changed by this CI repair.

### Verification
- Implemented: checker updates committed as 5deca19 and 23c64be on feature/testlab-hwc-output-diagnostics.
- CI-passed: pending rerun; the revised checker has not yet been executed by CI.
- Physical-device-verified: not verified. Queue routing and actual QF0 HIGH application still require Fold 7 runtime evidence.
- Run #1806: failed at the stale static contract check; Android compilation and APK packaging did not run.
- main untouched; PR #42 remains draft and PR #40 remains unmerged.

## 2026-12-31 — Android CI #1807: SurfaceControl Kotlin compile failure

### Finding
- Android CI run #1807 (`53027001222`) passed the revised Vulkan queue-contract gate and all preceding static/source checks.
- It failed in `:testlab:compileDebugKotlin` in `HwcOutputDiagnostics.kt`: `decor.rootSurfaceControl` is an `AttachedSurfaceControl`, not a `SurfaceControl`; `Transaction.show()` and `Transaction.remove()` are not available in the compile SDK public API. The associated type-inference errors were cascades from those unresolved calls.
- Unit-test and APK/signing/package steps after Test Lab compilation were skipped; no APK artifacts were produced.

### Implemented
- Updated the Test Lab probe to create the child `SurfaceControl` without an invalid parent argument and attach it through `AttachedSurfaceControl.buildReparentTransaction(child)`.
- Replaced `Transaction.show()` with public `setVisibility(child, true)`.
- Replaced `Transaction.remove()` with `setVisibility(child, false)` followed by `reparent(child, null)` before releasing the layer.
- The diagnostic remains Test Lab-only; no Production renderer, AI input path, or runtime Vulkan queue assignment was changed.

### Verification
- Implemented: Kotlin source fix committed as `0f48d5d` on `feature/testlab-hwc-output-diagnostics`.
- CI-passed: pending a fresh Actions run; the fix has not yet been compiled by CI.
- Physical-device-verified: not verified. HWC composition and release-fence behavior still require Fold 7 testing.
- Run #1807: failed at Test Lab Kotlin compilation; no APKs produced.
- `main` untouched; PR #42 remains draft.


## 2026-12-31 — Android CI #1808: nullable SurfaceControl transaction

### Finding
- Android CI run #1808 (`53033510333`) passed all static/source gates, Rust tracker tests (28 passed, 5 ignored), and reached `:testlab:compileDebugKotlin`.
- Kotlin compilation failed at `HwcOutputDiagnostics.kt:138`: `AttachedSurfaceControl.buildReparentTransaction(child)` returns a nullable `SurfaceControl.Transaction?`; the code invoked `.apply()` without handling null.
- The Android unit-test task and all APK/signing/artifact steps were skipped. No APKs were produced.

### Implemented
- Changed the probe to require a non-null reparent transaction with `checkNotNull(...)` and a diagnostic error message before applying it.
- This is fail-closed: if Android cannot create the transaction, the probe reports failure instead of continuing with an unattached diagnostic layer.
- No Production renderer, UVC/AI frame path, or Vulkan queue routing changed.

### Verification
- Implemented: source fix committed as `4797043` on `feature/testlab-hwc-output-diagnostics`.
- CI-passed: pending a new Android CI run.
- Physical-device-verified: not verified; HWC composition and release-fence behavior still require Fold 7 testing.
- Run #1808: failed at Test Lab Kotlin compilation; no APKs produced.
- `main` untouched; PR #42 remains draft.


## 2027-01-01 — CG-008: CI and first Fold 7 HWC buffer submission evidence

### CI-passed
- Android CI run #1809 (`53034432490`) completed with conclusion `success` on trigger commit `61eec0af64f45d6a5af070eb94410fa6dc04d95c`.
- The single Android job, “Build Production and Test Lab release APKs”, concluded success.
- Both release artifacts were produced: `DroneGCS-LiteRT-QNN-release` and `DroneGCS-Test-Lab-release`. Native compile-commands artifact was also produced.
- The workflow trigger was restored to `workflow_dispatch` in commit `6082bc2`; current feature branch head is `6082bc2da09011d9072da55f5334253d9841ec7d`.
- This establishes CI/build success for the tested source snapshot. It does not establish HWC DEVICE composition.

### Physical-device-verified
- Inspected user-provided Test Lab archive `DroneGCS-TestLab-20261231-235527.zip`.
- Report identifies app version `0.1.1809`, build type `release`, trigger commit `61eec0af64f45d6a5af070eb94410fa6dc04d95c`, device `samsung SM-F966B`, Android 17 / API 37.
- Public HardwareBuffer support checks and actual allocations succeeded for RGBA_8888, RGBX_8888, YCBCR_420_888 and YCBCR_P010 at 1920×1080 and 1280×720, for the reported GPU-sampled + composer-overlay usage combinations, including the CPU-write variant. YCBCR_P210 was reported unsupported.
- SurfaceControl probe submitted a 640×360 RGBA_8888 buffer with CPU_WRITE_OFTEN + GPU_SAMPLED_IMAGE + COMPOSER_OVERLAY. CPU unlock fence signaled; submission succeeded; release callback arrived; release fence signaled before the buffer was released. The report and live log each contain two successful submissions.
- Exact reported layer for the later submission: `DroneGCS-HWC-Probe-895721416`.

### Still unverified / next gate
- HWC composition type for the probe layer is not readable through the app API. DEVICE vs CLIENT/MIXED remains unverified; allocation and successful submission are not proof of hardware overlay composition.
- Capture `dumpsys SurfaceFlinger` and Perfetto while the probe layer is visible, and inspect this exact layer. Repeat separately on cover and inner displays.
- UVC source-to-HWC buffer production, sustained video cadence, coexistence with UI overlays, and any GPU/AI/GMC performance gain remain unverified.
- No Production renderer migration or UVC/AI frame-path change is included. PR #42 remains draft; `main` untouched.


## 2027-01-01 — CG-008: extend HWC composition capture window

### Implemented
- Extended the Test Lab SurfaceControl probe's visible-buffer window from 1.5 s to 10 s so an external adb/Perfetto capture can inspect the named layer while it is actually present.
- Updated the in-app capture instructions to start capture immediately before tapping the submission test and inspect the exact layer name reported by the probe.
- The buffer is still cleared only after the capture window, and its lifetime remains gated by the compositor release callback/fence. This changes only the Test Lab diagnostic probe; no Production renderer or UVC/AI frame path is modified.

### Verification
- Implemented: commit `a35e35b` on `feature/testlab-hwc-output-diagnostics`.
- CI-passed: pending a fresh Android CI run for this change.
- Physical-device-verified: the earlier 1.5 s probe's buffer submission/release path was verified on SM-F966B / Android 17 API 37. The new 10 s capture window has not yet been device-tested.
- Acceptance still requires SurfaceFlinger/Perfetto proof of DEVICE vs CLIENT/MIXED composition for the exact probe layer, separately on cover and inner displays.
- `main` untouched; PR #42 remains draft.


## 2027-01-01 — Experimental Test Lab SurfaceControl live video output

### Implemented (source-level; CI pending)
- Created isolated branch `feature/testlab-buffer-output-experimental` from `50d3a020`; Production APK and `main` are unchanged.
- Added a Test Lab SurfaceControl child-layer renderer consuming the existing shared `VideoFrameRouter` display subscription, so UVC YUYV, CameraX YUV_420_888 and routed file frames use the same output backend.
- Added native YUYV/YUV420-to-RGBA_8888 conversion with source row/pixel strides, BT.601/BT.709 and full/limited range handling, plus source rotation.
- Added a three-buffer RGBA AHardwareBuffer pool. A buffer is returned only after SurfaceControl's release callback and SyncFence wait; pool exhaustion is an explicit dropped-frame result.
- Replaced the Test Lab Vulkan present call with SurfaceControl submission. Submission/conversion failures are reported; there is no silent GPU fallback. AI subscriptions, UVC capture, router, detector and GMC code were not changed.
- This CPU conversion path is experimental and may increase CPU/memory bandwidth. SurfaceControl submission does not prove HWC DEVICE composition.

### Verification
- Implemented: source commits `3c41453`, `e65c230`, `14961a5`, `2494898`, `26f64a8`, `f56e70a` on `feature/testlab-buffer-output-experimental`.
- CI-passed: pending.
- Physical-device-verified: pending; no claim for live output on SM-F966B.
- SurfaceFlinger/Perfetto DEVICE vs CLIENT/MIXED composition: pending.
- `main` untouched; PR #42 remains draft.

### Follow-up hardening — 2027-01-01
- Replaced hidden/non-SDK `SurfaceControl.Transaction.setMatrix` with public API `setScale` (API 33), preserving the calculated CENTER_CROP position/scale.
- Added fixed-point YUV conversion to reduce CPU cost, explicit AHardwareBuffer allocation failures, source-plane bounds validation, and release-worker shutdown only after compositor callbacks drain.
- Updated the Test Lab display labels and viewport diagnostics to identify BUFFER/SurfaceControl rather than Vulkan Present.
- Additional source commits: `950bd08`, `faf2be8`, `a014ab8`, `cb19fb4`, `c002b85`, `4fbb239`, `3cf1890`, `0b9ff5d`, `ddcd154`.
- CI run #1811 failed at Kotlin compilation because the first implementation called non-public `setMatrix`; corrected to public `setScale`. Run #1812 tests the intermediate fix; run #1814 is queued for the final buffer allocation/fence implementation. CI-passed remains pending.


### CI result — Android CI #1814 (2027-01-01)
- Run #1814 (`53044205584`) completed with conclusion `success`; job “Build Production and Test Lab release APKs” succeeded.
- Both release APK artifact bundles were uploaded: `DroneGCS-LiteRT-QNN-release` and `DroneGCS-Test-Lab-release`. Native compile-commands artifact was also uploaded.
- The successful run built the source snapshot at `1b7b5261d526a5b4b52a1096b2d739a8d6a5281c`; the current PR head differs only by subsequent documentation updates.
- CI gates, unit tests, Kotlin/NDK compilation, release assembly, native packaging checks and artifact uploads all completed successfully.
- Physical-device verification of live UVC/CameraX/file output remains pending. HWC DEVICE vs CLIENT/MIXED composition remains unverified; requires SurfaceFlinger/Perfetto capture.
- PR #43 remains draft and unmerged; `main` is untouched. Workflow is restored to manual-only `workflow_dispatch`.
- Artifact retention expires 2027-01-14. Download from https://github.com/IgorZaharchuk/DroneGCS/actions/runs/53044205584.


### Fold 7 live Test Lab archive — build 0.1.1814 (2027-01-01)

- Inspected user-provided archive `DroneGCS-TestLab-20270101-013708.zip`; report confirms appVersion `0.1.1814`, release, commit `1b7b5261d526a5b4b52a1096b2d739a8d6a5281c`, Samsung SM-F966B / Android 17 API 37.
- **Live output verified for a video-file source only:** 1920×1080 `YUV_420_888` was converted to `RGBA_8888` and submitted through `backend=SurfaceControl`. End-of-session lifecycle reports `display_presented=1790`, `display_dropped=0`; source reports 1791 decoded, 1790 published, 0 stale drops and 0 processing failures over ~59.7 s. Intermediate renderer snapshots also report 0 dropped / 0 failed and signaled CPU-write fences.
- Source cadence averaged ~30.0 FPS; AI cadence averaged ~27.8 FPS with mean reported inference ~6.16 ms and mean frame age ~36.4 ms. Device telemetry during the run: system CPU mean ~19.1%, app CPU mean ~15.2%, app PSS ~327–367 MB; thermal status stayed NONE and battery temperature was 26.0–26.8°C. These are whole-app measurements; the renderer's own CPU conversion duration is not separately instrumented.
- File-source YUV plane-copy average was ~7.85 ms; this is source plane-copy telemetry, not a direct measurement of SurfaceControl RGBA conversion time.
- **Overlay integration defect found:** all 761 `video_overlay_mapping` events report `reason=presentation_geometry_missing`, with `swapchain=0x0` and `boxesMapped=0`. Although the SurfaceControl renderer reports valid source/viewport geometry in `buffer_video_flow`, that geometry is not reaching the overlay mapping contract. Thus live buffer presentation works, but AI boxes are not being mapped/rendered correctly in this run. Fix this before treating the experiment as functionally complete.
- **Not tested by this archive:** USB device count was 0; there is no UVC session. CameraX is also not exercised. Do not generalize this result to all sources.
- The separate synthetic HWC probe succeeded (640×360 RGBA_8888 submitted; release callback and fence signaled), but its composition field remains `not-readable-from-app-api`. No SurfaceFlinger/Perfetto trace was included, so HWC DEVICE vs CLIENT/MIXED is still unverified.
- Status: live file-source BUFFER/SurfaceControl output is physically verified; overlay geometry is failing; UVC/CameraX and actual HWC composition remain unverified. No Production migration or `main` change.


### 2027-01-01 — Selected-object / YOLO ROI overlays and read-only performance telemetry (PR #43)

- **Scope authorized by user:** Test Lab only. Preserve the existing green detection-box styling and labels. Add a distinct selected-object highlight and a thin square outline for the exact 1024×1024 VisDrone preprocessing crop. Keep AI input, detector cadence, GMC/LK algorithms and scheduling, tracker behavior, Production, and `main` unchanged.
- **Overlay implementation (source):**
  - Added tap hit-testing against the same source-to-SurfaceControl presentation transform used for drawing. Tapping a tracked detection selects its Rust track ID; tapping empty video clears selection.
  - Selected track receives a separate amber outline while the existing green detection box and label rendering remain unchanged. Selection persists by track ID as the existing tracker updates detections.
  - Added a thin dashed blue ROI outline derived from `SourcePixelCrop.bottomCenteredSquare(sourceWidth, sourceHeight, 1024)`, the same crop policy used by `VisDroneDetector`; mapping applies presentation rotation and CENTER_CROP geometry.
  - Added `video_selected_object_event`, `video_selected_object_tracking`, and `video_detection_roi` events with IDs, source-normalized box coordinates, confidence, crop bounds, display mapping and presence state.
  - Fixed SurfaceControl geometry parser delimiter handling: native renderer reports semicolon-separated fields without spaces, so the prior parser pattern requiring `"; "` returned null geometry. Parser now accepts semicolon with optional whitespace.
- **Performance telemetry (source):**
  - Reused the existing one-second `DeviceTelemetryManager` / RootCore `RootTelemetryReader` read-only path. Added GPU target/min/max clocks, governor, raw KGSL busy counters and deltas, raw busy percentage and GPU clock stats; added CPU policy min/max/governor. Missing values are emitted as `UNAVAILABLE`. No sysfs/debugfs writes or frequency/governor control were added.
  - Added per-result `cv_stage_timing` records with frame identity/timestamps, preprocessing duration, HTP inference duration, frame age, detector cadence state, track/candidate counts, and backend GMC/LK/tracker diagnostics.
  - Added SurfaceControl RGBA conversion, submission and total present-call timings to renderer reports. Existing presentation latency window remains in place.
- **Changes:** `CameraAiTestActivity.kt`, `SurfaceControlVideoOutput.kt`, `RootTelemetryReader.kt`, `DeviceTelemetryManager.kt`.
- **Validation status:** source edits committed on `feature/testlab-buffer-output-experimental`; no Gradle/NDK build or CI run has yet validated these latest commits. No new Fold 7 archive is available, so no physical-device verification is claimed. PR #43 remains Draft; `main` untouched.
- **Follow-up acceptance:** verify the parser no longer emits `presentation_geometry_missing` on valid SurfaceControl reports; visually confirm existing detection boxes are unchanged, selected-object highlight follows the selected track, and ROI exactly overlays the active 1024×1024 crop; inspect one-second GPU time series and per-frame GMC/LK/YOLO/display timings in a new Fold 7 archive.


### 2027-01-01 — CI #1815 compile feedback and source corrections

- Android CI run #1815 (`53054556272`) checked out the earlier implementation snapshot at temporary push-trigger commit `27690a4d248959b5f79f76b1aa518b8194da1107`.
- Python contract checks and Rust tracker tests passed (28 passed, 5 ignored). The run failed in `:testlab:compileDebugKotlin` before APK assembly.
- Compiler findings: invalid Kotlin newline escape literals in the new timing logger; tap hit-testing assumed the mapper's `PresentationOverlayRect` had `contains/width/height`; ROI/selected drawing passed `PresentationOverlayRect` where Canvas requires `RectF`.
- Corrections committed on the branch: use valid Kotlin newline/carriage-return character literals; calculate hit containment/area from the mapped rectangle's edges; explicitly convert mapped ROI and selected rectangles to `RectF`.
- Additional latest-source telemetry now includes raw GPU devfreq busy/total counters and deltas, available frequency table, throttle/power-level fields and GPU-typed thermal zones. SurfaceControl geometry parser also accepts the initial `PRESENTED |` prefix as well as semicolon field separators.
- **Current status:** source corrections committed; a fresh Android/NDK CI run against the latest branch head is required. No APK or device verification is claimed from failed run #1815.


### 2027-01-01 — Final timing and selection lifecycle details; CI #1817 queued

- Added explicit `lk_gpu_ms`, `lk_executed`, `lk_points`, previous LK point count, GMC GPU stage timestamps, and a clearly labelled sum of GPU stage durations to each `cv_stage_timing` record. The raw backend diagnostics remain attached so individual `gpuTimestampMs` stages and host/fence timings are retained without lossy parsing.
- Added `gmc_gpu_interval_ms` as an explicit field when the backend exposes it; if absent, it is `UNAVAILABLE` and the raw per-stage timestamp series remains available. The stage sum is not mislabeled as the full wall interval.
- Selected-object state is cleared and logged when the UVC source stops, the AI pipeline errors/stops, or the capture source changes, preventing a reused Rust track ID from highlighting an unrelated object after source reset.
- Root telemetry logs UID 0 only when RootCore data is actually returned; otherwise it logs `UNAVAILABLE`. It remains one-second, RootCore/KernelSU read-only sampling.
- No net diff remains in shared `ai-preprocess` native source; Production and AI/GMC/LK execution paths remain unchanged. PR #43 changed files remain Test Lab plus coordination/work log only.
- CI #1816 (`53055091416`) passed unit-test phase and is building release APKs from a slightly earlier source snapshot. CI #1817 (`53055885260`) is queued for the latest source after the final timing/selection changes. No latest-source APK or Fold 7 verification is claimed until #1817 finishes.


### 2027-01-01 — Approved next-stage plan: Vulkan queues, dead-code cleanup and unified ADPF manager

#### Architecture decisions recorded

- Current-build scope remains limited to the existing video pipeline, GMC/LK/Rust tracker, YOLO, Vulkan queue work, Test Lab diagnostics and UVC validation.
- Target Vulkan topology:
  - GMC: QF0 / queue2; request HIGH global priority where supported and accepted, and report actual applied state.
  - YOLO: QF1 / queue0.
  - Vulkan Present is to be removed from the target path, including its queue/submission/resources and obsolete code once source references and ownership are audited.
  - QF0 / queue1 remains unused; no work is submitted there.
- A repository-wide dead-code audit is required. Check Kotlin/Java, JNI/native registration, reflection, manifests, generated bindings, Gradle source sets, runtime-loaded assets, tests and workflows before deletion. Preserve Production/Test Lab boundaries and the VisDrone-only contract.
- Replace the earlier idea of independent ADPF controllers with one extensible **Adaptive Performance Manager (APM)**. Modules publish workload telemetry; only the APM coordinates performance hints.
- Current-build workload profiles: GMC/LK/Rust tracker and YOLO. Keep their cadence, deadline, priority and rolling statistics independent while coordinating concurrent requests through one manager.
- Per-workload telemetry: `processingTime`, `frameAge`, measured `cpuTime` / `gpuTime`, independent `deadlineMisses`, workload deadline/budget, cadence, priority and execution state; maintain p50/p90/p95 distributions.
- `processingTime` is the primary compute-performance feedback. `frameAge` is a separate urgency and pipeline-latency signal. High frame age with low processing time must trigger queue/capture/buffer/fence diagnosis rather than blindly requesting more frequency.
- CPU/GPU timings attribute the compute bottleneck. Deadline misses remain separately counted and must not be hidden by average timings.
- Never pass `frameAge` directly as ADPF `targetWorkDuration`; target work duration describes execution work, not capture or queue age.
- Use hysteresis, smoothing, bounded hint transitions and gradual downshifts after sustained headroom. Thermal constraints take precedence. No root, `su`, KGSL sysfs writes, governor writes or fixed-frequency assumptions for performance control.
- The APM interface may support future workload registration, but Segmentation, Orientation and Depth are explicitly **out of scope for the current build**. Do not add their models, runtime, dependencies or execution paths now.

#### GitHub issue tracking

- Updated [#39 — Finalize Vulkan queues and remove Present from the target path](https://github.com/IgorZaharchuk/DroneGCS/issues/39) to the current target topology.
- Created [#44 — Unified Adaptive Performance Manager with workload-aware ADPF](https://github.com/IgorZaharchuk/DroneGCS/issues/44).
- Created [#45 — Audit and remove obsolete code and dependencies](https://github.com/IgorZaharchuk/DroneGCS/issues/45).

#### Status

- **Specified / agreed:** architecture and scope recorded; future AI modules deferred.
- **Implemented:** no code changes are claimed by this planning entry.
- **CI-passed:** not applicable; no build was started for this entry.
- **Physical-device-verified:** not verified by this entry.
- Journal update is on `feature/testlab-buffer-output-experimental`; `main` remains untouched. PR #43 remains Draft and is not merged.
- Next: execute the focused source audits and implementations tracked by issues #39, #45 and #44 in the agreed order. Do not change workflow triggers or dispatch a build without separate approval.


### 2027-01-01 — Implementation pass through current-build stages 1–6

#### 1. Vulkan compute-only runtime / Present removal

- Removed Android Vulkan surface and swapchain ownership from `ai-preprocess/src/main/cpp/vulkan_yuv_preprocessor.cpp`.
- Removed `vkQueuePresentKHR`, presentation resources, presentation queue/submit lock, Android native-window JNI attach/detach/present entry points and the Kotlin Surface API.
- Removed the standalone Vulkan presentation probe, its Kotlin wrapper, presentation shaders and CMake references.
- Target queues: GMC QF0/queue2; YOLO QF1/queue0.
- QF0/queue1 is allocated but never retrieved or used because Vulkan queue indices are contiguous and QF0/queue2 requires requesting queueCount=3. QF0/queue0 is also reserved/unused.
- QF0 global priority is family-scoped. HIGH is requested only when advertised and accepted; do not describe it as a per-queue-only property.
- Updated the static queue contract script, Test Lab queue trace and CI compile-command audit to match the compute-only runtime.

#### 2. Dead-code cleanup

- Removed the proven-obsolete Vulkan presentation implementation, presentation JNI/API, presentation shaders and presentation probe.
- Removed the old Test Lab Vulkan Surface recovery path; SurfaceControl recovery now recreates only the Test Lab child layer.
- Renamed SurfaceControl submission status to `DISPLAY_SUBMITTED` and removed stale swapchain geometry terminology.
- Broader repository audit remains open: JNI/reflection/manifest reachability, duplicate GMC/LK/tracker paths, unused dependencies and Production/Test Lab APK contents still require review.

#### 3. Unified Adaptive Performance Manager

- Added `AdaptiveWorkloadController` in `:ai-core` and one `AdaptivePerformanceManager` in `:ai-backend-litert`; only one Android ADPF session is created.
- Current profiles: GMC/LK/Rust tracker and YOLO. Their cadence, work budget, processing deadline, frame-age budget and p50/p90/p95 remain independent.
- Added per-workload processing time, frame age, CPU/GPU timings, rolling and cumulative deadline misses, cadence, target budget and priority to APM telemetry.
- GMC and YOLO samples from one completed frame are batched before one controller decision. Age-trend hysteresis advances only when that workload supplies a new sample.
- Processing p90/deadline pressure and deadline misses tighten target work duration. Rising/high frame age with low processing time raises pipeline-backlog urgency without blindly tightening the ADPF target.
- `frameAge` is never passed to `targetWorkDuration`; ADPF receives measured execution work.
- GPU timing is accepted only when correlated to the exact frame sequence and within the measured processing interval. Missing GPU timestamps do not suppress CPU/total-work reporting.
- Android `PowerManager` thermal status is a controller input. Moderate status reduces boost aggressiveness; SEVERE or higher prevents more aggressive hints and returns to the workload baseline.
- Added unit tests for compute pressure, backlog-only age, rising age, deadline accounting, thermal limit, independent workloads and future registry extensibility.

#### 4. GMC / LK / YOLO / Rust tracker

- Existing adaptive cadence remains: GMC/LK/tracker 20 Hz search / 15 Hz stable; YOLO 10 Hz search / 5 Hz stable.
- APM receives GMC wall + tracker wall/CPU/GPU and YOLO preprocessing wall + HTP/decode/P3 wall/CPU/GPU separately.
- Existing explicit GMC/LK/Rust/YOLO stage timing and selected-track overlay work remains in the feature branch.
- Runtime cadence and timing improvements are not yet CI/device-verified.

#### 5. HWC / SurfaceFlinger diagnostics

- Test Lab SurfaceControl child-layer output remains diagnostic-only; Production display routing was not migrated to HWC.
- Added read-only RootCore `dumpsys SurfaceFlinger` capture for `DroneGCS-TestLab-BufferVideo` every 10 seconds while Test Lab device telemetry/logging is active.
- Log records layer presence, parseable DEVICE/CLIENT/MIXED composition hint and bounded raw context. No DEVICE result is claimed without device evidence.

#### 6. Walksnail UVC validation instrumentation

- Existing 60-second Test Lab viewing limit and UVC capture/AI/thermal logging remain the validation path.
- Periodic SurfaceFlinger snapshots are added to the same device telemetry log.
- The 60-second Fold 7 session and archive inspection have **not** been run in this implementation pass.

#### GitHub tracking

- Updated #39 Vulkan compute-only queue / Present removal.
- Updated #41 Test Lab SurfaceControl / HWC and SurfaceFlinger verification.
- Updated #44 unified APM / workload-aware ADPF.
- Updated #45 partial dead-code cleanup; full audit remains open.
- Created #46 for 60-second Walksnail UVC and complete device validation.
- Updated Draft PR #43 description; PR remains Draft and unmerged.

#### Evidence status

- **Implemented in source:** stages 1, the specified portion of 2, APM instrumentation in 3, telemetry integration in 4, and periodic SurfaceFlinger sampling in 5/6.
- **CI-passed:** not yet; a fresh run against the latest source is required.
- **Physical-device-verified:** not yet; no new Fold 7 archive is available.
- `main` untouched. No merge performed.


### Additional orphan-code audit — standalone Vulkan smoke backend

- Audited all 52 Kotlin/Java production and Test Lab source files in the active branch for references to `VulkanComputeBackend`, `NativeYuvPreprocessor` and `NativeYoloScoreReducer`.
- `VulkanComputeBackend` had no call sites outside its own wrapper; its JNI implementation and smoke shader were only linked by that orphan wrapper.
- Removed `VulkanComputeBackend.kt`, `vulkan_compute_backend.cpp` and `vulkan_smoke.comp`; removed their CMake shader/build entries and CI compile-command expectation.
- Kept `NativeYuvPreprocessor` as the active shared-library loader used by `VulkanYuvPreprocessor` and the active NEON YOLO score reducer. Kept `NativeYoloScoreReducer` because `YoloDecoder` calls it.
- Extended `scripts/check_vulkan_queue_contract.py` to fail if the removed smoke/presentation sources or CMake references return.
- This is a source-reference audit, not a claim that the full repository dead-code audit is complete.


### 2027-01-01 — CI #1818 feedback and test correction

- Android CI run #1818 (`53116758349`) checked out source snapshot `a06252d1`.
- Python syntax and the Vulkan queue-contract check passed, along with the other pre-build static contract checks.
- Gradle reached `:testlab:compileDebugUnitTestKotlin` and failed because `VideoPresentationRotationTest.kt` still used the old `swapchainWidth/swapchainHeight` constructor names after the SurfaceView geometry rename.
- Corrected the test to use `surfaceViewWidth/surfaceViewHeight`.
- This run predates the subsequent orphan Vulkan smoke-backend removal and latest queue-contract guard; a fresh CI run against the current branch head is still required.
- No APK was assembled; no CI pass or device verification is claimed.


### 2027-01-01 — CI #1819 native compile feedback and corrections

- Android CI run #1819 (`53117318732`) passed Python/static contract checks and the AI-core, preprocessing, YOLO and Test Lab unit-test phase, including the SurfaceView geometry test correction.
- Release native compilation then failed in `vulkan_yuv_preprocessor.cpp`:
  1. `Runtime.queueCount` field had been removed while its diagnostics/initialization still referenced it.
  2. `VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME` was no longer exposed after removing the Android surface platform macro.
  3. Five orphan JNI export declarations remained after deleting the five Vulkan presentation JNI functions.
- Corrections on the current branch: restored the QF0 queue-count metadata field; use the literal AHWB extension name for extension enumeration without re-enabling Android surface declarations; removed the orphan JNI declarations while retaining the valid `nativeShutdown` export.
- The CI #1819 snapshot predates the latest QF0 queue0/queue1 diagnostic wording and final deadline-miss sample-window safeguards. A fresh CI run against the current branch head is required.
- No APK from #1819 is considered a validated release; no physical-device verification is claimed.


### 2027-01-01 — CI #1820 Kotlin feedback and correction

- Android CI run #1820 (`53117994852`) passed the Python/static contract checks and setup stages, then failed at `:ai-core:compileDebugKotlin`.
- The new `AdaptiveWorkloadStats.sampleCount` field had been inserted twice in the data class and twice in its named constructor arguments, causing conflicting declarations and ambiguous references.
- Removed the duplicate property and duplicate constructor argument. The single `sampleCount` remains in stats and is logged once per workload.
- This correction is on the current branch; CI #1821 is required to validate it together with the latest APM WorkDuration, thermal, cadence and upstream-delay changes.
- No APK was assembled and no device verification is claimed from #1820.


### Production / Test Lab boundary audit clarification

- Verified `app/src/main/java/ru/dronegcs/MainActivity.kt` is intentionally a minimal non-operational Production shell; its source comment explicitly gates Production integration on Test Lab validation. It is not dead code.
- Production still depends on shared `:ai-core`, `:ai-preprocess`, `:ai-yolo` and `:ai-backend-litert`; Test Lab separately owns USB/UVC, CameraX diagnostics, RootCore and HWC/SurfaceFlinger tooling.
- Preserve this boundary. The remaining cleanup audit must inspect actual release APK contents and ensure Test Lab-only diagnostics do not leak into Production; do not remove shared AI modules solely because the current shell does not invoke them.


### 2027-01-01 — CI #1821 deadline-miss test feedback

- Android CI run #1821 (`53118425096`) passed all static contract checks and compiled the updated Kotlin/Java sources.
- The AI-core unit-test phase reported one failure: the old deadline-miss test still expected a single first-sample outlier to trigger `DEADLINE_MISSES`, while the controller now requires at least four samples for a 5% rate escalation (or three misses).
- Updated the test to use a four-sample window with one miss (25% rate), and assert the rolling sample count, window miss count, cumulative miss count and rate.
- This test correction is on the current branch; CI #1822 is required to validate the updated test and continue through native/release APK builds.
- No APK from #1821 is considered validated; no physical-device verification is claimed.


### APM final contract refinements — current branch

- Workload staleness now follows each profile's stable cadence: GMC/LK/tracker 66.7 ms (two-cadence expiry), YOLO 200 ms (two-cadence expiry). The manager does not use a fixed 500 ms stale timeout for both.
- Deadline-miss escalation requires at least four samples with a 5% miss rate, or three misses in the rolling window. Single early outliers remain visible in rolling/cumulative counters.
- Added per-frame `upstreamDelayEstimateNs = max(frameAge - processingTime, 0)` to help identify capture/queue/buffer delay when frame age is high but processing is cheap. This is diagnostic only and never feeds `targetWorkDuration`.
- The manager continues to report total processing duration even when CPU/GPU components are unavailable. If ADPF session creation is unavailable, it still computes and logs workload telemetry with `NO_ADPF_SESSION`, without claiming a hint was applied.
- For API 35 `WorkDuration`, report total processing wall time and exact-frame-correlated GPU duration. CPU thread-time is retained as diagnostic telemetry but not passed as CPU wall duration; the API CPU component remains unavailable (0) until actual CPU wall intervals are measured. API 31–34 receives total measured work duration.
- Frame-age urgency is emitted as `PIPELINE_BACKLOG` with the upstream-delay estimate; it does not blindly tighten performance hints or claim to change OS thread priority.


### 2027-01-01 — CI #1822 interim status

- CI run #1822 (`53118870065`) passed all static contract checks, the read-only dataset audit, VisDrone package checks, and the AI-core / preprocessing / YOLO / Test Lab unit-test phase.
- Production and Test Lab Release APK assembly is currently in progress.
- The run is not marked CI-passed until release assembly, native compile-flag inspection, HTP packaging checks, tracker-binary parity checks and artifact uploads all complete successfully.
- Workflow trigger was restored to `workflow_dispatch` after the one-off push validation.


## 2027-01-01 — GMC queue simplification: QF0/queue0

### Implemented in source (CI pending)
- GMC now uses **QF0/queue0**. YOLO remains on **QF1/queue0**.
- Device creation requests exactly one queue from QF0 and one from QF1. Unused QF0 queue1/queue2 are no longer allocated.
- Separate queue handles, command pools, fences and submit mutexes remain. QF0 family-scoped global-priority request remains attached to the GMC family create info; QF1 remains dedicated compute-only.
- Updated native topology diagnostics, Test Lab queue trace and scripts/check_vulkan_queue_contract.py to enforce the new contract.
- No changes to GMC/LK algorithms, shader work, YOLO cadence, cross-queue synchronization, HTP, Production or main.

### Rationale and verification
- The previous QF0/queue2 assignment only existed because the former Vulkan Present path used queue1. After Present removal, requesting three QF0 queues solely to reach queue2 had no demonstrated benefit. Queue0 is not inherently faster than queue2; this is a queue-allocation simplification, not a performance claim.
- CI/static contract and release APK build: pending.
- Fold 7 runtime verification: pending. Confirm gmcQueueIndex=0, yoloQueueIndex=0 with different family IDs; compare GMC/LK GPU time, YOLO GPU time, queue wait and frame age. No device result or speedup is claimed.
- PR #43 remains Draft and unmerged; main remains untouched.


## 2027-01-01 — Test Lab obsolete benchmark removal (source changes)

- Removed the obsolete Test Lab T15/D10-versus-adaptive video A/B entry and its three-pass implementation (legacy WG32/early-exit and display-off variants).
- Removed the associated Activity relaunch chain, per-pass comparison counters and stale comparison report path. The ordinary video-file AI test remains a single adaptive VisDrone/HTP session with display enabled.
- Renamed the Test Lab entry point to “Open Test Lab diagnostics”; no production AI/GMC/HTP pipeline or runtime cadence settings were changed.
- Kept the GPU scheduling/KGSL read-only audit, live GMC/YOLO queue trace, HardwareBuffer capability probe and SurfaceControl submission probe: each still covers an unverified diagnostic contract (GPU/driver inventory, actual queue/timing snapshot, supported allocation matrix, and buffer submission/release respectively).
- Source cleanup only. CI/build and Fold 7 runtime verification pending; no device result is claimed.


## 2027-01-01 — ADPF and HWC DEVICE diagnostics added (source changes)

- Added a Test Lab ADPF `PerformanceHintManager` session probe (API 31+): creates a session on its worker thread, reports 30 measured work periods, exercises target-work-duration updates, respects the platform preferred update interval, records thermal state and API errors, and closes the session. The report explicitly distinguishes API acceptance from an observed Power HAL / CPU-GPU frequency response.
- Added an HWC DEVICE evidence input/analyzer. It correlates pasted SurfaceFlinger/Perfetto text with the exact generated `DroneGCS-HWC-Probe-*` layer and only marks DEVICE evidence when an explicit composition-type field says `DEVICE`; CLIENT/MIXED or missing layer/type remain unproven/inconclusive.
- Existing HardwareBuffer allocation and SurfaceControl submission probes remain separate prerequisites; neither is treated as proof of DEVICE composition. Evidence and reports are included in Test Lab logs/ZIP.
- Source changes only; CI/build and Fold 7 runtime verification pending. No ADPF Power HAL response or HWC DEVICE composition is claimed yet.


## 2027-01-01 — Camera AI field-of-view regression correction

### Findings
- The camera analysis stream was selected against the physical Fold viewport dimensions/aspect ratio. On the unfolded near-square display this could select a higher-resolution or 4:3 YUV stream than the 1920x1080 video-file path.
- VisDroneDetector used a fixed 1024x1024 source-pixel crop for every source resolution. The crop is passed to the actual Vulkan YUV/YUYV prepared-slot preprocessing path; it is not merely an overlay marker. At higher camera resolutions this reduced the normalized scene area seen by YOLO, while the video file retained its expected 1920x1080 field of view.
- The overlay independently recomputed the same crop and therefore displayed the reduced camera ROI accurately; enlarging the drawn box would not have fixed inference coverage.

### Implemented
- CameraX analysis resolution selection is now anchored to a landscape 1920x1080 reference profile, not the physical Fold display viewport. The measured display viewport is still tracked separately for reconfiguration and presentation.
- Added SourcePixelCrop.visDroneProfileCrop: source crop dimensions scale with the source resolution while preserving the canonical 1920x1080 field of view, then the existing Vulkan preprocessing resizes the crop to the fixed 1024x1024 model tensor.
- Both the detector actual YUV/YUYV input crop and the visible ROI overlay use the same helper, preventing geometry drift.
- Added unit tests for 3840x2160 and 1280x720 sources, including normalized crop-coordinate equivalence to the canonical 1920x1080 profile.
- No changes to YOLO model/tensor contract, HTP, P3, GMC/LK point cap, tracker, cadence, Vulkan queues or Production app.

### Verification
- Implemented: source and unit-test changes on feature/testlab-buffer-output-experimental.
- CI-passed: pending.
- Physical-device-verified: pending; confirm camera stream selection, full ROI coverage and detection response across the unfolded/cover displays on Galaxy Z Fold 7.
- main untouched; PR #43 remains Draft and unmerged.


## 2027-01-01 — Unified full-height square AI crop for all input sources

### Implemented
- Replaced the source-resolution-dependent VisDrone training-FOV crop with one canonical SourcePixelCrop.fullHeightCenteredSquare geometry.
- Landscape sources use the full source height and a horizontally centred square (top=0); portrait sources use the full source width and centre vertically; square sources use the complete frame. Chroma alignment remains even.
- VisDroneDetector uses this crop before the existing Vulkan YUV/YUYV preprocessing. CameraX, video-file and USB/UVC all feed this same detector, so all three now share identical ROI semantics and the fixed 1024×1024 tensor contract.
- Camera Test Lab ROI overlay uses the same helper. Detection coordinates continue to map from crop-local coordinates back into the original unrotated source frame before tracking and display.
- Added unit coverage for 1920×1080 USB/video, 3968×1700 wide camera, 3040×2736 unfolded camera, square and portrait sources, source-coordinate restoration, rotation and YUYV/YUV420 plane offsets.
- Current model/runtime input remains 1024×1024. The future 1088×1088 model size is not applied to tensors, buffers or preprocessing.

### Build diagnostics retained
- Test Lab includes the ADPF PerformanceHintManager session test with 30 measured samples and target-duration updates.
- Test Lab includes HardwareBuffer capability testing and SurfaceControl submission plus automatic RootCore dumpsys SurfaceFlinger capture / exact probe-layer DEVICE evidence analysis.
- These tests are part of the Test Lab APK and CI unit/build validation; their presence does not imply ADPF Power HAL response or HWC DEVICE composition has been physically confirmed.

### Verification
- Implemented: source and unit-test changes committed to feature/testlab-buffer-output-experimental.
- CI-passed: pending a successful Android CI run against this source head.
- Physical-device-verified: pending camera, video-file and Walksnail USB/UVC sessions on Galaxy Z Fold 7; HWC DEVICE and ADPF behavior also remain pending physical evidence.
- main untouched; Draft PR #43 remains unmerged.


### Follow-up — CameraX selector / CI static guard
- The first CI attempt for this slice (#1842, commit c0766a2) stopped at the existing CameraX static contract because the earlier 1920×1080 profile selector no longer matched the new resolution-independent full-height crop.
- Restored CameraX YUV stream selection against the measured SurfaceView viewport. The full-height square crop now makes detector framing independent of source resolution/aspect ratio, so there is no need to force a 1920×1080 analysis stream.
- Restored the viewport-based selector and updated all diagnostics to remove the obsolete 1920×1080 target. Static source checks for the CameraX selector now match the workflow guard. Final source head before this journal update: 79e29391278ee4d484ecc69734ced8190a29f28b. CI #1842 failed on the earlier pre-correction commit c0766a2; no CI result is available for the corrected source head.
