# Сторож io.sdk (root-демон)

На Станции Макс голосовой помощник работает в привилегированном приложении `com.yandex.io.sdk` (uid 10039). Иногда оно залипает: однопоточный воркер виснет, и облако («Дом с Алисой») видит станцию офлайн. Приложение `local.yajarvis.max` (u0_a61) это детектит, но убить процесс io.sdk само не может — для этого нужен root-демон.

## Зачем нужен root

App-uid не может эскалировать привилегии: `CapBnd` пуст, `su`/`setuid`/`setcap` нет, `/data` смонтирован `nosuid`. Поэтому оба штатных рычага не работают:

- `am crash` падает с exit 255 — `crashApplicationWithType` требует разрешение `FORCE_STOP_PACKAGES` (signature|privileged), а debug-подпись его не имеет.
- Залипший воркер не трекается AMS (на пакет `com.yandex.io.sdk` один `ProcessRecord`), поэтому ни `am crash <pid>`, ни `am kill` до него не досягают.

Единственный работающий рычаг — прямой `kill(pid)` от root.

## Архитектура

1. **Детект и kill-файл.** `io_sdk.rs` (в `libjarvis.so`) детектит пропажу облака и атомарно кладёт pid цели в kill-файл `files/io-sdk-guard.pid` (`write_atomic`: temp+rename). Цель — залипший воркер (PPid==tgid, Threads==1, State==R), иначе главный процесс io.sdk.
2. **Root-демон.** `guard.sh` (его запускает init из `io-sdk-guard.rc`) раз в 5 секунд читает kill-файл, удаляет его и выполняет `kill -9` цели.
3. **Рестарт.** После `kill -9` главного процесса AMS перезапускает io.sdk примерно за 2 секунды.

Init-сервис описан по образцу `station-ssh`/`maxswitch`: `user root`, `seclabel u:r:shell:s0`, `on property:sys.boot_completed=1`.

## Требования

- Android 9 (yandexstation_2) с root.
- `/odm` примонтирован в rw и переживает перезагрузку — там лежит `io-sdk-guard.rc`.
- SELinux permissive (или политика, разрешающая `shell:s0` слать сигнал процессам io.sdk).
- Приложение пишет kill-файл атомарно (temp+rename), демон читает и удаляет его.

## Ограничения безопасности

- Демон работает от root, но убивает только pid из kill-файла: значение проверяется на число, каталог `/proc/<pid>` существует, иначе только лог.
- `seclabel u:r:shell:s0` — тот же контекст, что у `station_ssh_boot` и `maxswitch`; новых привилегий init-сервис не добавляет.
- App-uid по-прежнему не может ни убить io.sdk, ни эскалировать права — весь root-рычаг сосредоточен в одном скрипте.
- `/data` `nosuid`: setuid-бинарники не помогают, поэтому именно init-путь от root.

## Деплой

Артефакты лежат в репозитории в `station/` (там же `jarvisd.sh` и `S98jarvisd`):

| Файл | Куда | Права |
| :--- | :--- | :--- |
| `station/guard.sh` | `/data/local/io-sdk-guard/guard.sh` | 0755 |
| `station/io-sdk-guard.rc` | `/odm/etc/init/io-sdk-guard.rc` | 0644 |

Kill-файл: `/data/user/0/local.yajarvis.max/files/io-sdk-guard.pid`.

`android/build.sh` собирает только APK, поэтому guard-артефакты деплоятся вручную (scp/adb), а не из сборки.

## Результаты испытаний после перезагрузки

Станция перезагружена 30 дек 2026 (22:44 MSK). Все испытания пройдены:

- **Init сам поднял сторож**: `init.svc.io_sdk_guard=running`, guard pid 5827 (PPid=1, root), в `guard.log` запись «22:45:13 guard: start pid=5827». Ручной запуск больше не нужен.
- **Kill-механизм**: pid 7284 записан в kill-файл → «22:46:28 kill -9 7284 (m.yandex.io.sdk)» (за ≤5с) → io.sdk перезапустился как 7795 (AMS ~2с) → kill-файл потреблён.
- **Все службы пережили ребут**: app 6180 (BootReceiver), libjarvis 6214, плагины `.max-arm64`, io.sdk 7795 (tcp est=7 + tcp6 est=3, alice-запросы, WebSocket HomeAssistant), MaxSwitch 5737, dropbear 5780, API :8080.
- **Микрофон и голос**: `speaker.mic=True`, `muted=False`, `wake_model=True`; recording-конфиги uid 10061 (app) и 10039 (io.sdk ×2), два VQE-record потока (BUILTIN_MIC, preproc).

Норма для Макс (не регресс): `alice_running=False`, `vqe_socket=False`, `mics.levels=[]`. На Станции Макс нет quasar-демона `maind` (Алиса встроена в io.sdk), а `STAT_PATH` (`/tmp/jarvisd/mics.txt`) не существует — это Linux-станционные фичи.

Юнит-тесты io_sdk проходят на дереве main+сторож (4/4, включая `write_kill_file_for_root_guard`); полный хост-прогон — 1376 passed, 0 failed.