#!/system/bin/sh
# Root-сторож io.sdk (io-sdk-guard.rc, стартует из init от root).
#
# Сторож приложения (io_sdk.rs в libjarvis.so) детектит пропажу облака («Дом с Алисой»
# видит станцию офлайн) и кладёт pid процесса, которого нужно убить, в kill-файл: залипший
# однопоточный воркер, иначе главный процесс io.sdk. Здесь этот pid убивается.
#
# Почему root: приложение (u0_a61) имеет пустой CapBnd и без su/setuid/setcap — не может
# послать сигнал процессам io.sdk (uid 10039); залипший воркер AMS не трекает, поэтому ни
# `am crash`, ни `am kill` до него не досягают. init запускает этот скрипт от root
# (user root, seclabel u:r:shell:s0 — как station_ssh_boot / maxswitch).
#
# Kill-файл: /data/user/0/local.yajarvis.max/files/io-sdk-guard.pid — пишет приложение
# атомарно (write_atomic: temp+rename); путь зашит в io_sdk.rs (write_kill).
KILL=/data/user/0/local.yajarvis.max/files/io-sdk-guard.pid
DIR=/data/local/io-sdk-guard
LOG=$DIR/guard.log

mkdir -p "$DIR" 2>/dev/null

log() {
    echo "$(date '+%m-%d %H:%M:%S') $1" >> "$LOG"
}

log "guard: start pid=$$"

while true; do
    if [ -f "$KILL" ]; then
        PID=$(cat "$KILL" 2>/dev/null)
        rm -f "$KILL"
        case "$PID" in
            ''|*[!0-9]*) ;;
            *)
                if [ -d "/proc/$PID" ]; then
                    NM=$(cat "/proc/$PID/comm" 2>/dev/null)
                    if kill -9 "$PID" 2>/dev/null; then
                        log "kill -9 $PID ($NM)"
                    else
                        log "kill -9 $PID ($NM): ошибка"
                    fi
                else
                    log "pid=$PID уже мёртв — пропускаю"
                fi
                ;;
        esac
    fi
    sleep 5
done
