use super::{Host, Manifest, process::Group};
use jarvis_plugin_sdk::process::rpc::{PROTOCOL, Peer};
use serde_json::{Map, Value, json};
use std::{
    os::unix::process::ExitStatusExt,
    path::Path,
    process::Stdio,
    sync::{Arc, Weak},
    time::Duration,
};
use tokio::{process::Command, sync::watch};

pub struct Official {
    peer: Peer,
    exited: watch::Receiver<bool>,
    has_settings: bool,
}

impl Official {
    pub async fn start(
        manifest: Manifest,
        dir: &Path,
        host: Weak<Host>,
        settings: Map<String, Value>,
    ) -> Result<Arc<Self>, String> {
        let has_settings = !manifest.settings.is_empty();
        let exe = dir.join(&manifest.main);
        if !exe.symlink_metadata().is_ok_and(|entry| entry.is_file()) {
            return Err("Бинарник плагина отсутствует".into());
        }
        let exe = exe.canonicalize().map_err(|error| error.to_string())?;
        let data = dir.join("data");
        let core = host.upgrade().ok_or("Ядро завершилось")?;
        let core_data = core
            .data_dir
            .canonicalize()
            .map_err(|error| error.to_string())?;
        let info = (core.hooks.info)();
        drop(core);
        tokio::fs::create_dir_all(&data)
            .await
            .map_err(|error| error.to_string())?;
        #[cfg(target_os = "android")]
        let exe = if manifest.kind == "rust" {
            super::android_rust_plugin_exe(&exe, dir, &data)?
        } else {
            exe
        };
        let stderr_path = data.join("stderr.log");
        if std::fs::metadata(&stderr_path).is_ok_and(|m| m.len() > 256 * 1024) {
            let _ = std::fs::remove_file(&stderr_path);
        }
        let stderr_file = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&stderr_path)
            .ok();
        let (mut child, mut group) = Group::spawn(
            Command::new(crate::android_dns::plugin_exe(&exe, &data).await)
                .current_dir(data)
                .env_clear()
                .envs(android_player_environment(&core_data))
                .stdin(Stdio::piped())
                .stdout(Stdio::piped())
                .stderr(stderr_file.map_or(Stdio::inherit(), Stdio::from))
                .kill_on_drop(true),
        )
        .map_err(|error| format!("Не удалось запустить {}: {error}", manifest.name))?;
        let input = child.stdin.take().ok_or("Нет stdin плагина")?;
        let output = child.stdout.take().ok_or("Нет stdout плагина")?;
        let id = manifest.id.clone();
        let exit_host = host.clone();
        let exit_manifest = manifest.clone();
        let output_stream = Arc::new(tokio::sync::Mutex::new(None));
        let peer = Peer::open(
            output,
            input,
            Box::new(move |_, method, params| {
                let host = host.clone();
                let manifest = manifest.clone();
                let output_stream = output_stream.clone();
                Box::pin(async move {
                    let host = host.upgrade().ok_or("Ядро завершилось")?;
                    if !host.official(&manifest.id) {
                        return Err("Требуется официальный плагин".into());
                    }
                    if (manifest.id == "youtube" || manifest.provides("music")) && method == "music.pcm" {
                        let mut stream = output_stream.lock().await;
                        return crate::multiroom::PluginOutput::route(&mut stream, params).await;
                    }
                    if (manifest.id == "chatgpt" && method == "voice.event")
                        || ((manifest.provides("youtube") || manifest.provides("music"))
                            && matches!(
                                method.as_str(),
                                "music.state" | "music.play" | "music.related_end"
                            ))
                    {
                        (host.hooks.event)(&manifest, &method, params);
                        return Ok(Value::Null);
                    }
                    (host.hooks.request)(manifest.id, method, params).await
                })
            }),
        );
        let (done, exited) = watch::channel(false);
        let link = peer.clone();
        tokio::spawn(async move {
            let status = tokio::select! {
                waited = child.wait() => waited,
                _ = link.closed() => {
                    log::info!("плагин {}: peer закрыт — добиваю процесс", exit_manifest.id);
                    let _ = child.kill().await;
                    child.wait().await
                }
            };
            match &status {
                Ok(s) => log::info!(
                    "плагин {}: процесс завершился (code={:?}, signal={:?})",
                    exit_manifest.id,
                    s.code(),
                    s.signal()
                ),
                Err(error) => {
                    log::info!("плагин {}: wait err: {error}", exit_manifest.id);
                }
            }
            group.kill();
            link.close();
            done.send_replace(true);
            if let Some(host) = exit_host.upgrade() {
                host.refresh_wake_training();
                if exit_manifest.provides("vpn") {
                    host.vpn_changed.notify_one();
                }
                if exit_manifest.provides("music") || exit_manifest.provides("youtube") {
                    (host.hooks.event)(&exit_manifest, "exit", Value::Null);
                }
            }
        });
        let handshake = peer
            .call(
                "init",
                json!({"api":PROTOCOL,"id":id,"info":info,"core_data":core_data,"settings":settings}),
                Duration::from_secs(5),
            )
            .await;
        match handshake {
            Ok(reply) if reply["api"] == PROTOCOL => Ok(Arc::new(Self { peer, exited, has_settings })),
            _ => {
                peer.close();
                Err(handshake
                    .err()
                    .unwrap_or_else(|| "Несовместимый API Rust-плагина".into()))
            }
        }
    }

    pub fn configure(&self, settings: Map<String, Value>) {
        if !self.has_settings {
            return;
        }
        let peer = self.peer.clone();
        tokio::spawn(async move {
            let _ = peer
                .call("configure", Value::Object(settings), Duration::from_secs(5))
                .await;
        });
    }

    pub fn running(&self) -> bool {
        self.peer.running()
    }

    pub async fn request(
        &self,
        method: &str,
        params: Value,
        timeout: Duration,
    ) -> Result<Value, String> {
        self.peer.call(method, params, timeout).await
    }

    pub async fn stop(&self) {
        let _ = self
            .request("shutdown", Value::Null, Duration::from_millis(600))
            .await;
        self.peer.close();
        let _ = self.exited.clone().wait_for(|done| *done).await;
    }
}

fn android_player_environment(core_data: &Path) -> Vec<(&'static str, std::ffi::OsString)> {
    if !cfg!(target_os = "android") || !core_data.join("aplay").is_file() {
        return Vec::new();
    }
    let mut path = core_data.as_os_str().to_os_string();
    path.push(":/system/bin");
    vec![("PATH", path), ("YJ_DIR",core_data.as_os_str().to_os_string())]
}
