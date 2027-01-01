package local.yajarvis;

import android.app.*;
import android.content.*;
import android.os.*;
import android.system.Os;
import android.system.OsConstants;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

public final class StationService extends Service {
    static volatile boolean running, ready;
    static volatile String status = "", base = "", panelUrl = "", webview = "";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean closed;
    // clean() вызывают и onDestroy() (UI-поток), и finally boot()-потока: при остановке
    // фоновый micRetry() может ещё идти. Guard — ровно один проход.
    private final java.util.concurrent.atomic.AtomicBoolean cleaned =
        new java.util.concurrent.atomic.AtomicBoolean();
    private boolean polling;
    private volatile boolean micCaptured;
    // Previous "talking" state seen by poll(); the false -> true edge re-acquires
    // the microphone (the service asks StationAudio to reopen the recorder).
    private boolean lastTalking;
    private java.lang.Process core;
    private StationAudio audio;
    private MediaVolume volume;
    private android.media.AudioManager media;
    private long mediaSince;
    private Wake wake;
    private Overlay overlay;
    private long showUntil;
    private int failures;
    private Overlay.State previous;
    private String previousDetail = "";
    private long nextOverlayRefresh;
    private long activationErrorUntil;

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
    @Override
    public void onCreate() {
        super.onCreate();
        media = getSystemService(android.media.AudioManager.class);
        overlay = new Overlay(this, this::onButton);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(
            new NotificationChannel("voice", "Ассистент", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(
            this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(
            this, 1, new Intent(this, StationService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        startForeground(1,
            new Notification.Builder(this, "voice")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("YaJarvis · микрофон включён")
                .setContentText("Ожидание слова «Джарвис»")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Остановить", stop).build())
                .build());
        running = true;
        status = "Запуск ядра…";
        worker.execute(this::boot);
    }
    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "stop".equals(intent.getAction()))
            stopSelf();
        if (intent != null && "talk".equals(intent.getAction()) && ready)
            worker.execute(() -> activate(true));
        return START_NOT_STICKY;
    }
    private JSONObject control(int command) throws Exception {
        return control(command, null);
    }

    private JSONObject control(int command, String phrase) throws Exception {
        try (android.net.LocalSocket socket = new android.net.LocalSocket()) {
            socket.connect(
                new android.net.LocalSocketAddress(new File(getFilesDir(), "control.sock").getPath(),
                    android.net.LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(3000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeByte(command);
            if (command == 3 || command == 5) {
                byte[] text = phrase.getBytes(StandardCharsets.UTF_8);
                out.writeShort(text.length);
                out.write(text);
            }
            BufferedReader reader =
                new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            return new JSONObject(reader.readLine());
        }
    }
    private void copyIfMissing(File from, File to) throws IOException {
        copyStream(new FileInputStream(from), to);
    }
    private void copyAssetIfMissing(String name, File to) throws IOException {
        copyStream(getAssets().open(name), to);
    }
    private static void copyStream(InputStream in, File to) throws IOException {
        if (to.isFile() && to.length() > 0)
            return;
        File parent = to.getParentFile();
        if (parent != null)
            parent.mkdirs();
        try (InputStream src = in; FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
    private void boot() {
        String step = "подготовка";
        boolean retry = core != null || audio != null;
        try {
            File dir = getFilesDir();
            if (retry) {
                // Повторный запуск после падения ядра: освобождаем микрофон и сокеты.
                ready = false;
                if (wake != null)
                    wake.interrupt();
                if (audio != null)
                    audio.close();
                if (core != null)
                    core.destroyForcibly();
                if (volume != null)
                    volume.close();
                audio = null;
                wake = null;
                core = null;
                volume = null;
            }
            volume = new MediaVolume(this);
            String libs = getApplicationInfo().nativeLibraryDir;
            File link = new File(dir, "aplay");
            if (!link.exists() || !link.getCanonicalPath().equals(libs + "/libaplay.so")) {
                link.delete();
                Os.symlink(libs + "/libaplay.so", link.toString());
            }
            for (String file : new String[] {"oww.bin", "wake.bin", "wake_oww.bin"}) {
                try (InputStream in = getAssets().open(file);
                     FileOutputStream out = new FileOutputStream(new File(dir, file))) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            // Биометрия: libtflite/libiconv система уже распаковала в nativeLibraryDir,
            // модели ECAPA лежат в assets; jarvis-bio ищет их в files/ (busybox unzip
            // от имени приложения ничего не извлекает, поэтому копия здесь).
            copyIfMissing(new File(libs, "libtflite.so"), new File(dir, "quasar-libs/libtflite.so"));
            copyIfMissing(new File(libs, "libiconv.so"), new File(dir, "quasar-libs/libiconv.so"));
            copyAssetIfMissing("bio/body.tflite", new File(dir, "bio_lingware/tflite-online-ecapa-tdnn-frontend/body.tflite"));
            copyAssetIfMissing("bio/head.tflite", new File(dir, "bio_lingware/tflite-online-ecapa-tdnn-frontend/head.tflite"));
            copyAssetIfMissing("bio/config.json", new File(dir, "bio_lingware/tflite-online-ecapa-tdnn-frontend/config.json"));
            // RNNT-распознавание: модели из assets в каталог quasar — их читает
            // rnnt_models::installed(). Копия best-effort: если моделей ещё нет в APK
            // (Миди не отдала), молчим и rnnt_available остаётся false.
            File rnntDir = new File("/data/quasar/data/custom_asr_lingware_models/max/rnnt_recognizer");
            for (String f : new String[] {"encoder_fp32_opt_pc.tflite", "decoder_fp32_opt_pc.tflite", "joint_fp32_opt_pc.tflite", "subword_dict.txt"}) {
                try {
                    copyAssetIfMissing("rnnt/" + f, new File(rnntDir, f));
                } catch (IOException ignored) {
                }
            }
            String addr;
            try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                addr = "127.0.0.1:" + s.getLocalPort();
            }
            base = "http://" + addr;
            step = "ядро";
            ProcessBuilder pb = new ProcessBuilder(libs + "/libjarvis.so", "-listen", addr, "-data",
                dir.toString(), "-mic", new File(dir, "mic.sock").toString());
            pb.directory(dir);
            pb.environment().put("PATH", dir + ":/system/bin");
            pb.environment().put("YJ_DIR", dir.toString());
            pb.environment().put("TZ", TimeZone.getDefault().getID());
            // DNS для musl-статических Rust-плагинов: свойства net.dns* упразднены (Android 8+),
            // а плагин не ходит в dnsproxyd — нужен resolv.conf. APK отдаёт серверы активного
            // интерфейса через YJ_DNS (ConnectivityManager, без android.permission.DUMP).
            try {
                android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
                android.net.Network network = cm != null ? cm.getActiveNetwork() : null;
                android.net.LinkProperties linkProps = network != null ? cm.getLinkProperties(network) : null;
                List<InetAddress> servers = linkProps != null ? linkProps.getDnsServers() : null;
                if (servers != null && !servers.isEmpty()) {
                    StringBuilder dns = new StringBuilder();
                    for (InetAddress address : servers) {
                        if (dns.length() > 0) dns.append(',');
                        dns.append(address.getHostAddress());
                    }
                    pb.environment().put("YJ_DNS", dns.toString());
                }
            } catch (Exception ignored) {
            }
            // Сторож ядра пишет отметки и порт панели рядом с этим файлом.
            pb.environment().put("JARVIS_READY_PATH", new File(dir, "ready").toString());
            pb.redirectError(new File("/dev/null")).redirectOutput(new File("/dev/null"));
            core = pb.start();
            core.getOutputStream().close();
            // Сторож ядра: если оно умерло само (сторож, паника) — поднимаем заново,
            // не дожидаясь, пока poll по пяти провалам похоронит весь сервис.
            final java.lang.Process me = core;
            new Thread(() -> {
                try {
                    me.waitFor();
                } catch (InterruptedException stopped) {
                    return;
                }
                if (!closed && core == me)
                    worker.execute(this::boot);
            }, "YaJarvis supervise").start();
            step = "запуск сервера";
            for (int i = 0; i < 80; i++) {
                if (!core.isAlive())
                    throw new IOException("exit " + core.exitValue());
                try {
                    control(0);
                    break;
                } catch (IOException ignored) {
                }
                Thread.sleep(125);
            }
            if (!core.isAlive() || closed)
                return;
            webview = control(2).getString("webview");
            step = "микрофон";
            audio = new StationAudio(
                dir, msg -> android.util.Log.w("YaStation", "Audio error: " + msg.split(":")[0]));
            wake = new Wake(this,
                ()
                    -> {
                    if (!closed)
                        worker.execute(() -> activate(false));
                },
                phrase -> {
                    if (!closed)
                        worker.execute(() -> {
                            if (closed || !ready || !wake.enabled)
                                return;
                            try {
                                displayIndicators(control(3, phrase), false);
                            } catch (Exception ignored) {
                                status = "Не удалось выполнить локальную команду";
                            }
                        });
                });
            audio.onPcm = wake::accept;
            micCaptured = false;
            worker.execute(this::micRetry);
            wake.start();
            ready = true;
            getSystemService(NotificationManager.class).cancel(BootReceiver.NOTICE);
            if (!polling) {
                polling = true;
                worker.scheduleWithFixedDelay(this::poll, 0, 300, TimeUnit.MILLISECONDS);
            }
        } catch (Exception ex) {
            if (!closed)
                fail(step, ex);
        } finally {
            if (closed)
                clean();
        }
    }
    // Микрофон не должен ронять ядро: гейт MaxSwitch на штатной прошивке (Android 9)
    // может держать рекордер io.sdk (Алисы) открытым до двух минут и дольше после
    // перезапусков. Ядро стартует сразу, а захват микрофона повторяется в фоне
    // каждые 2 с до первого успеха. Wake-поток идемтит без PCM и оживёт сам.
    private void micRetry() {
        if (closed || micCaptured)
            return;
        try {
            audio.start();
            micCaptured = true;
            if (status.startsWith("Без микрофона"))
                status = "";
            android.util.Log.i("YaStation", "микрофон захвачен");
        } catch (Exception e) {
            if (closed)
                return;
            if (status.isEmpty())
                status = "Без микрофона · повтор…";
            android.util.Log.w("YaStation", "микрофон не готов: " + e.getClass().getSimpleName());
            worker.schedule(this::micRetry, 2, TimeUnit.SECONDS);
        }
    }
    private void fail(String step, Exception ex) {
        status = "Ошибка · " + step + " (" + ex.getClass().getSimpleName() + ")";
        android.util.Log.e("YaStation", status + (ex instanceof IOException ? " " + ex.getMessage() : ""));
        if (closed)
            return;
        if (core == null || core.isAlive())
            ui.post(this::stopSelf);
        // Мёртвое ядро поднимет поток-наблюдатель, сервис не глушим.
    }
    private void activate(boolean manual) {
        try {
            if (closed || !ready)
                return;
            JSONObject s = control(0);
            if (s.optBoolean("talking") || (!manual && !s.optBoolean("wake")))
                return;
            showUntil = SystemClock.elapsedRealtime() + 1600;
            activationErrorUntil = 0;
            displayIndicators(s, false);
            control(1);
        } catch (Exception e) {
            status = "Не удалось начать разговор";
            showUntil = 0;
            activationErrorUntil = SystemClock.elapsedRealtime() + 2300;
        }
    }

    private String lastTimer = "";
    private boolean lastExternal;
    private String selectedTimer = "", visibleTimer = "";
    private boolean external, visibleExternal;
    private long externalPausedUntil;

    private void onButton(String action) {
        if (closed || !ready)
            return;
        String id = visibleTimer;
        boolean externalPlayer = visibleExternal;
        worker.execute(() -> {
            if (closed || !ready)
                return;
            try {
                if ("timerStop".equals(action)) {
                    if (!id.isEmpty())
                        control(5, "timerStop:" + id);
                } else if ("voiceStop".equals(action)) {
                    showUntil = activationErrorUntil = 0;
                    control(5, action);
                } else if (externalPlayer) {
                    int key;
                    switch (action) {
                        case "pause":
                            key = 127;
                            externalPausedUntil = SystemClock.elapsedRealtime() + 30000;
                            break;
                        case "resume":
                            key = 126;
                            externalPausedUntil = 0;
                            break;
                        case "stop":
                            key = 86;
                            externalPausedUntil = 0;
                            break;
                        case "next":
                            key = 87;
                            break;
                        case "prev":
                            key = 88;
                            break;
                        default:
                            return;
                    }
                    media.dispatchMediaKeyEvent(
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key));
                    media.dispatchMediaKeyEvent(
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key));
                } else {
                    control(5, action);
                }
                poll();
            } catch (Exception failure) {
                activationErrorUntil = SystemClock.elapsedRealtime() + 1800;
            }
        });
    }

    private void display(Overlay.State state, String detail) {
        String id = selectedTimer;
        boolean systemPlayer = external;
        long now = SystemClock.elapsedRealtime();
        if (previous == state && previousDetail.equals(detail) && id.equals(lastTimer)
            && systemPlayer == lastExternal
            && (state == null || now < nextOverlayRefresh))
            return;
        lastTimer = id;
        lastExternal = systemPlayer;
        previous = state;
        previousDetail = detail;
        nextOverlayRefresh = now + 2000;
        ui.post(() -> {
            visibleTimer = id;
            visibleExternal = systemPlayer;
            if (!closed)
                overlay.show(state, detail);
        });
    }

    private void displayIndicators(JSONObject snapshot, boolean busy) {
        String ringing = snapshot.isNull("ringing") ? "" : snapshot.optString("ringing");
        JSONObject timer = snapshot.optJSONObject("timer");
        JSONObject music = snapshot.optJSONObject("music");
        selectedTimer = !snapshot.isNull("ringing_id") ? snapshot.optString("ringing_id")
            : timer == null                            ? ""
                                                       : timer.optString("id");
        external = false;
        String phase = snapshot.optString("phase");
        String led = snapshot.optString("led");
        long now = SystemClock.elapsedRealtime();


        // Android reports media activity without exposing notification contents.
        // Ignore our own voice output and short UI sounds.
        if (media == null || audio == null || audio.hasLocalOutput() || !media.isMusicActive()) {
            mediaSince = 0;
        } else if (mediaSince == 0) {
            mediaSince = now;
        }

        if ("timer".equals(ringing) || (timer != null && timer.optBoolean("ringing"))) {
            display(Overlay.State.TIMER_RINGING, "");
        } else if ("reminder".equals(ringing)) {
            display(Overlay.State.REMINDER, "");
        } else if ("alarm".equals(ringing) || "alarm".equals(phase) || "alarm".equals(led)) {
            display(Overlay.State.ALARM, "");
        } else if (now < activationErrorUntil) {
            display(Overlay.State.ERROR, "Запуск разговора");
        } else if ("error".equals(led) || "error".equals(phase)) {
            display(Overlay.State.ERROR, "");
        } else if ("listening".equals(phase)) {
            display(Overlay.State.LISTENING, "");
        } else if ("thinking".equals(phase)) {
            display(Overlay.State.THINKING, "");
        } else if ("speaking".equals(phase)) {
            display(Overlay.State.SPEAKING, "");
        } else if (busy || now < showUntil) {
            display(Overlay.State.CONNECTING, "");
        } else if ("bluetooth".equals(led) || "bluetooth".equals(phase)) {
            display(Overlay.State.BLUETOOTH, "");
        } else if (timer != null) {
            display(timer.optBoolean("paused") ? Overlay.State.TIMER_PAUSED : Overlay.State.TIMER,
                formatCountdown(timer.optLong("seconds")));
        } else if (music != null && music.optBoolean("playing")) {
            display(music.optBoolean("buffering") ? Overlay.State.MUSIC_LOADING : Overlay.State.MUSIC,
                trackTitle(music));
        } else if (mediaSince != 0 && now - mediaSince >= 1000) {
            external = true;
            display(Overlay.State.MUSIC, "");
        } else if (music != null && music.optBoolean("paused")) {
            display(Overlay.State.MUSIC_PAUSED, trackTitle(music));
        } else if (externalPausedUntil > now) {
            external = true;
            display(Overlay.State.MUSIC_PAUSED, "");
        } else if (snapshot.optBoolean("muted")) {
            display(Overlay.State.MUTED, "");
        } else {
            display(null, "");
        }
    }

    private static String formatCountdown(long seconds) {
        long remaining = Math.max(0, seconds);
        if (remaining >= 3600) {
            return String.format(
                Locale.ROOT, "%d:%02d:%02d", remaining / 3600, remaining / 60 % 60, remaining % 60);
        }
        return String.format(Locale.ROOT, "%02d:%02d", remaining / 60, remaining % 60);
    }

    private static String trackTitle(JSONObject music) {
        return music.isNull("title") ? "" : music.optString("title").trim();
    }
    private void poll() {
        try {
            JSONObject s = control(0);
            wake.commands = s.optBoolean("commands");
            panelUrl = s.isNull("panel") ? "" : s.optString("panel");
            failures = 0;
            boolean busy = s.getBoolean("talking");
            // A fresh voice turn is the cue to take the microphone back: the
            // recorder may have been released for a quiet room (StationAudio).
            if (busy && !lastTalking && audio != null)
                audio.requestReacquire();
            lastTalking = busy;
            wake.enabled = !busy && s.optBoolean("wake");
            if (busy)
                showUntil = 0;
            displayIndicators(s, busy);
            status = s.optBoolean("needsLogin")
                ? "Для GPT-Live войдите в ChatGPT в разделе «Голос и ИИ». Микрофон включён."
                : busy                 ? "Идёт разговор"
                : !s.optBoolean("mic") ? "Нет сигнала микрофона"
                : !wake.enabled        ? "Активация отключена"
                : wake.loaded          ? "Слушаю «Джарвис» · Vosk"
                                       : "Слушаю «Джарвис»";
        } catch (Exception e) {
            if (++failures >= 5 && !closed)
                fail("связь с ядром", e);
        }
    }
    private void clean() {
        if (!cleaned.compareAndSet(false, true))
            return;
        if (wake != null)
            wake.interrupt();
        if (audio != null)
            audio.close();
        if (core != null)
            core.destroyForcibly();
        if (volume != null)
            volume.close();
        resumeUartHolders();
    }
    // Страховка: если координатор поставил держателя ttyS4 (io.sdk / maind) на паузу
    // и ядро было убито без shutdown(), снимаем паузу — иначе держатель останется
    // замороженным до перезагрузки. Зеркало Rust uart_holders + resume (comm-фолбэк).
    private void resumeUartHolders() {
        File[] procs = new File("/proc").listFiles();
        if (procs == null)
            return;
        for (File p : procs) {
            if (!p.getName().matches("\\d+"))
                continue;
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                     new java.io.FileReader(new File(p, "comm")))) {
                String comm = r.readLine();
                if (comm != null && (comm.trim().equals("maind") || comm.trim().endsWith("io.sdk"))) {
                    int pid = Integer.parseInt(p.getName());
                    try {
                        Os.kill(pid, OsConstants.SIGCONT);
                        android.util.Log.i("YaStation", "resumeUartHolders: SIGCONT -> " + pid + " (" + comm.trim() + ")");
                    } catch (Exception e) {
                        // cross-uid (io.sdk имеет другой uid приложения): EPERM —
                        // держатель, возможно, и не наш; журналируем вместо молчания.
                        android.util.Log.w("YaStation", "resumeUartHolders: SIGCONT " + pid + " (" + comm.trim() + ") failed: " + e);
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }
    @Override
    public void onDestroy() {
        closed = true;
        ready = running = false;
        panelUrl = webview = "";
        overlay.close();
        worker.shutdownNow();
        clean();
        super.onDestroy();
    }
}
