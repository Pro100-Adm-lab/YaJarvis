//! Сторож io.sdk: чинит «офлайн» станции в «Доме с Алисой».
//!
//! Причина: однопоточный дочерний процесс io.sdk (корутин-воркер «DefaultDispatch») залипает
//! в busy-loop и блокирует облачный стек — у станции пропадают сокеты в облако Яндекса, и
//! «Дом с Алисой» видит её офлайн, хотя LAN/WAN/WiFi в порядке. Сам io.sdk не восстанавливается:
//! воркер залипает, главный процесс живёт.
//!
//! На этой прошивке приложение (u0_a61) имеет пустой CapBnd и без su/setuid/setcap — оно не
//! может послать сигнал процессам io.sdk (uid 10039), а залипший воркер AMS не трекает: ни
//! `am crash`, ни `am kill` до него не досягают (AMS итерирует только трекаемые процессы).
//! Рабочий рычаг — root-сторож: init (io-sdk-guard.rc в /odm/etc/init) запускает guard.sh от
//! root, тот поллит kill-файл и убивает записанный там pid. Сторож (этот модуль) кладёт цель
//! туда: залипшего воркера, иначе главный процесс io.sdk (kill -9 main → AMS перезапускает его
//! за секунды, bound-сервисы переподключаются).
//!
//! Детект (io.sdk здесь ищется по comm, как в home/zigbee.rs):
//! - облако = ESTABLISHED-сокеты в :443 с uid io.sdk. Считаются по колонке uid в /proc/net/tcp{,6}:
//!   fd io.sdk приложению не читается (dr-x------ чужого uid), а uid виден.
//! - залипший = дочерний процесс io.sdk (PPid==tgid) с Threads==1 и State==R; у здорового io.sdk
//!   таких детей нет.
//! Propало облако (две проверки подряд, период 60с) → kill-файл для root-сторожа. Не чаще
//! раза в полчаса.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use std::time::{Duration, Instant};

const PERIOD: Duration = Duration::from_secs(60);
/// Подряд плохих проверок перед ремонтом (около двух минут).
const BAD_CHECKS: u32 = 2;
/// Минимальный промежуток между ремонтами.
const MIN_GAP: u64 = 30 * 60;
/// Порт облака Яндекса в /proc/net/tcp (шестнадцатеричный).
const CLOUD_PORT: &str = "01BB";
/// TCP_ESTABLISHED в /proc/net/tcp.
const ESTABLISHED: &str = "01";

/// Главный процесс io.sdk: (tgid, uid). Ищется по comm (оканчивается на «io.sdk»), как
/// home/zigbee.rs. uid стабилен между перезапусками, его кэшируют вызывающие.
fn discover() -> Option<(i32, u32)> {
    let dir = std::fs::read_dir("/proc").ok()?;
    for e in dir.flatten() {
        let Ok(pid) = e.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        let Ok(comm) = std::fs::read_to_string(e.path().join("comm")) else {
            continue;
        };
        if !comm.trim().ends_with("io.sdk") {
            continue;
        }
        let Ok(status) = std::fs::read_to_string(e.path().join("status")) else {
            continue;
        };
        let uid = status
            .lines()
            .find_map(|l| l.strip_prefix("Uid:"))
            .and_then(|v| v.split_whitespace().next())
            .and_then(|s| s.parse().ok());
        return uid.map(|u| (pid, u));
    }
    None
}

/// Залипший однопоточный воркер io.sdk: дочерний процесс (PPid==tgid) с Threads==1 и State==R.
fn stuck_child(tgid: i32) -> Option<i32> {
    let dir = std::fs::read_dir("/proc").ok()?;
    for e in dir.flatten() {
        let Ok(pid) = e.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        if pid == tgid {
            continue;
        }
        let Ok(status) = std::fs::read_to_string(e.path().join("status")) else {
            continue;
        };
        if field_i32(&status, "PPid:") != Some(tgid) {
            continue;
        }
        let running = status
            .lines()
            .find_map(|l| l.strip_prefix("State:"))
            .is_some_and(|v| v.trim().starts_with('R'));
        if field_i32(&status, "Threads:") == Some(1) && running {
            return Some(pid);
        }
    }
    None
}

fn field_i32(status: &str, prefix: &str) -> Option<i32> {
    status
        .lines()
        .find_map(|l| l.strip_prefix(prefix))
        .and_then(|v| v.trim().parse().ok())
}

/// ESTABLISHED-сокеты в `port` для `uid` в одном файле /proc/net/tcp{,6}.
/// Колонки: sl, local_address, rem_address, st, tx_rx, tr_tm, retrnsmt, uid, timeout, inode.
fn established_to(text: &str, uid: u32, port: &str) -> usize {
    text.lines()
        .skip(1)
        .filter(|l| {
            let f: Vec<&str> = l.split_whitespace().collect();
            f.len() >= 8
                && f[3] == ESTABLISHED
                && f[7].parse::<u32>() == Ok(uid)
                && f[2].rsplit(':').next().is_some_and(|p| p.eq_ignore_ascii_case(port))
        })
        .count()
}

/// Сокеты в облако: ESTABLISHED в :443 с uid io.sdk (tcp + tcp6).
fn cloud_sockets(uid: u32) -> usize {
    ["/proc/net/tcp", "/proc/net/tcp6"]
        .iter()
        .filter_map(|p| std::fs::read_to_string(p).ok())
        .map(|t| established_to(&t, uid, CLOUD_PORT))
        .sum()
}

/// Kill-файл для root-сторожа: pid процесса, которого нужно убить. Демон (io-sdk-guard.rc →
/// guard.sh, стартует от root через init) поллит файл и убивает цель. Атомарная запись —
/// демон не прочитает недописанный файл. Путь зашит в guard.sh (KILL=...): files-каталог
/// приложения.
fn write_kill(data_dir: &std::path::Path, pid: i32) -> std::io::Result<()> {
    crate::settings::write_atomic(
        &data_dir.join("io-sdk-guard.pid"),
        pid.to_string().as_bytes(),
        0o600,
    )
}

pub fn spawn(data_dir: std::path::PathBuf) {
    let _ = std::thread::Builder::new()
        .name("io-sdk-watch".into())
        .spawn(move || {
            let mut iosdk: Option<(i32, u32)> = None;
            let mut bad: u32 = 0;
            let mut last_fix: Option<Instant> = None;
            let mut refused = false;
            loop {
                std::thread::sleep(PERIOD);
                if iosdk.is_none() {
                    iosdk = discover();
                }
                let Some((_, uid)) = iosdk else {
                    // io.sdk ещё не появился — не наша поломка, отсчёт сбрасываем.
                    bad = 0;
                    refused = false;
                    continue;
                };
                if cloud_sockets(uid) > 0 {
                    bad = 0;
                    refused = false;
                    continue;
                }
                bad += 1;
                if bad < BAD_CHECKS {
                    continue;
                }
                bad = 0;
                if last_fix.is_some_and(|at| at.elapsed().as_secs() < MIN_GAP) {
                    if !std::mem::replace(&mut refused, true) {
                        log::warn!("сторож io.sdk: облако пропало, но недавно уже перезапускал — не повторяю");
                    }
                    continue;
                }
                refused = false;
                last_fix = Some(Instant::now());
                // Диагностика к моменту ремонта: обновить tgid (io.sdk мог перезапуститься или
                // умереть) и поискать залипшего воркера — он и есть причина пропажи облака.
                iosdk = discover();
                let (why, target) = match iosdk {
                    Some((tgid, _)) => {
                        let worker = stuck_child(tgid);
                        let why = match worker {
                            Some(pid) => format!("завис однопоточный воркер pid={pid}, облака нет"),
                            None => "пропало облако, воркера нет".to_string(),
                        };
                        // Цель: воркер, иначе главный процесс io.sdk (перезапуск через kill -9).
                        (why, Some(worker.unwrap_or(tgid)))
                    }
                    None => ("пропало облако, io.sdk пропал".to_string(), None),
                };
                match target {
                    Some(pid) => {
                        log::warn!("сторож io.sdk: {why} — прошу root-сторожа убить pid={pid}");
                        if let Err(e) = write_kill(&data_dir, pid) {
                            log::warn!("сторож io.sdk: kill-файл не записан: {e}");
                        }
                    }
                    None => log::warn!("сторож io.sdk: {why} — AMS перезапустит io.sdk сам"),
                }
            }
        });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn counts_established_cloud_sockets_by_uid() {
        let text = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n\
            0: 9232A8C0:C5AC 2DC1B4D5:01BB 01 0:0 0:0 0 10039 0 123\n\
            1: 9232A8C0:90B0 4D86088D:01BB 01 0:0 0:0 0 10039 0 124\n\
            2: 0100007F:8923 00000000:0000 0A 0:0 0:0 0 10061 0 125\n\
            3: 9232A8C0:8A96 50CCB4D5:0050 01 0:0 0:0 0 10039 0 126\n";
        // Два :443 ESTABLISHED для uid 10039; строка 2 — LISTEN чужого uid, строка 3 — порт :80.
        assert_eq!(established_to(text, 10039, "01BB"), 2);
        assert_eq!(established_to(text, 10061, "01BB"), 0);
    }

    #[test]
    fn ignores_non_established_and_other_ports() {
        let text = "  sl  local_address rem_address   st ...\n\
            0: 9232A8C0:C5AC 2DC1B4D5:01BB 06 0:0 0:0 0 10039 0 1\n\
            1: 9232A8C0:90B0 4D86088D:0050 01 0:0 0:0 0 10039 0 2\n";
        // Строка 0 — TIME_WAIT (st=06), строка 1 — порт :80, не облако.
        assert_eq!(established_to(text, 10039, "01BB"), 0);
    }

    #[test]
    fn write_kill_file_for_root_guard() {
        let dir = std::env::temp_dir().join(format!("jarvis-iosdk-kill-{}", crate::settings::rand_hex(6)));
        std::fs::create_dir_all(&dir).unwrap();
        write_kill(&dir, 1763).unwrap();
        let text = std::fs::read_to_string(dir.join("io-sdk-guard.pid")).unwrap();
        assert_eq!(text, "1763");
        std::fs::remove_dir_all(&dir).ok();
    }

    #[test]
    fn parses_status_fields() {
        let status = "Name:\tm.yandex.io.sdk\nState:\tR (running)\nTgid:\t4223\nPPid:\t3111\nThreads:\t1\nUid:\t10039\t10039\t10039\t10039\n";
        assert_eq!(field_i32(status, "PPid:"), Some(3111));
        assert_eq!(field_i32(status, "Threads:"), Some(1));
        assert!(status
            .lines()
            .find_map(|l| l.strip_prefix("State:"))
            .is_some_and(|v| v.trim().starts_with('R')));
    }
}