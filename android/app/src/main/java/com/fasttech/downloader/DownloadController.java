package com.fasttech.downloader;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import kotlin.Unit;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

final class DownloadController {
    static final String DEFAULT_DOWNLOAD_PATH = Environment.DIRECTORY_DOWNLOADS + "/FAST Video Downloader";
    private static final String APARAT_PLUGIN = "fast-aparat/yt_dlp_plugins/extractor/aparat.py";
    private static final String ENGINE_REPOSITORY = "yt-dlp/yt-dlp";
    private static final long QUALITY_TIMEOUT_MS = 45_000;
    private static final long QUALITY_CACHE_MS = 120_000;
    private static final int MAX_INFO_BYTES = 8 * 1024 * 1024;
    private static final int MAX_TRANSFERS = 3;
    private static DownloadController instance;

    static synchronized DownloadController get(Context context) {
        if (instance == null) instance = new DownloadController(context.getApplicationContext());
        return instance;
    }

    private static final class Job {
        String id = UUID.randomUUID().toString();
        final String url, format, quality, folder;
        final boolean playlist, block;
        final File directory;
        final TransferProgress progress;
        final Set<File> files = new LinkedHashSet<>();
        volatile String intent = "";
        volatile String processId;
        Uri lastFile;
        Inspection probe;
        QualityCache cached;
        String resumeInfo;
        Runnable retry;
        int attempts, failures;
        boolean processing, active, resuming;
        String state = "queued";
        String title;
        String displayFormat, displayQuality;
        long savedBytes;
        volatile JSONObject row;

        Job(JSONObject options, String url, String folder, boolean block, File directory) {
            this.url = url;
            this.folder = folder;
            this.block = block;
            this.directory = directory;
            title = Uri.parse(url).getHost();
            format = options.optString("format");
            quality = options.optString("quality");
            playlist = options.optBoolean("playlist");
            progress = new TransferProgress(playlist);
            displayFormat = "best".equals(format) ? "Video" : format.toUpperCase(Locale.ROOT);
            displayQuality = "mp3".equals(format) ? "192 kbps" : quality;
        }

        boolean unfinished() {
            return !"completed".equals(state) && !"cancelled".equals(state) && !"failed".equals(state);
        }
    }

    private static final class Inspection {
        final String url;
        final int token;
        final boolean block;
        Future<?> task;
        Runnable deadline;
        Job owner;
        boolean done;

        Inspection(String url, int token, boolean block) {
            this.url = url;
            this.token = token;
            this.block = block;
        }
    }

    private record QualityCache(String url, boolean block, JSONArray values, String info, String title, long expires) {}

    private final Context context;
    private final SharedPreferences prefs;
    private final YoutubeDL engine = YoutubeDL.getInstance();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newFixedThreadPool(MAX_TRANSFERS);
    private final ExecutorService controls = Executors.newFixedThreadPool(MAX_TRANSFERS);
    private final ExecutorService probes = Executors.newFixedThreadPool(MAX_TRANSFERS + 1);
    private final ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback connectionCallback;
    private final Runnable networkChanged = this::checkConnection;
    private boolean visible;
    private boolean wasOnline;
    private volatile Inspection inspection;
    private QualityCache recentQuality;
    private final Set<Consumer<JSONObject>> listeners = new LinkedHashSet<>();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private boolean ready;
    private String enginePluginDirectory;
    private AppUpdates.Asset engineRelease;
    private volatile JSONObject engineUpdate = obj("type", "engineUpdate", "state", "idle");
    volatile boolean updating;

    private DownloadController(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences("fast", Context.MODE_PRIVATE);
        connectivity = context.getSystemService(ConnectivityManager.class);
        restoreHistory();
    }

    void observe(Consumer<JSONObject> listener) { listeners.add(listener); }
    void unobserve(Consumer<JSONObject> listener) { listeners.remove(listener); }
    boolean hasJob() { return jobs.values().stream().anyMatch(Job::unfinished); }
    boolean cancelling() { return hasJob() && jobs.values().stream().filter(Job::unfinished)
        .allMatch(current -> "cancel".equals(current.intent)); }
    boolean background() { return prefs.getBoolean("background", false); }
    boolean logsEnabled() { return prefs.getBoolean("logs", false); }
    JSONObject engineSnapshot() { return engineUpdate; }

    void publishDownloads() {
        JSONArray rows = new JSONArray();
        for (Job current : jobs.values()) rows.put(current.row);
        publish(obj("type", "downloads", "items", rows));
    }

    JSONObject notificationStatus() {
        int count = 0;
        int percent = 0;
        double speed = 0;
        boolean awake = false;
        JSONObject single = null;
        for (Job current : jobs.values()) {
            if (!current.unfinished()) continue;
            JSONObject row = current.row;
            single = row;
            count++;
            percent += row.optInt("progress");
            speed += row.optDouble("bytesPerSecond", 0);
            awake |= current.active;
        }
        if (count == 1) return single;
        return obj("count", count, "active", awake, "progress", count > 0 ? percent / count : 0,
            "bytesPerSecond", speed, "message", count + " downloads");
    }

    Uri fileFor(String id) {
        Job current = jobs.get(id);
        return current == null ? null : current.lastFile;
    }

    void forgetFile(String id) {
        Job current = jobs.get(id);
        if (current == null) return;
        current.lastFile = null;
        activity(current, current.state, current.row.optString("message"));
        saveHistory();
    }

    private void restoreHistory() {
        String history = prefs.getString("downloadHistory", null);
        JSONArray rows = new JSONArray();
        if (history != null) {
            try { rows = new JSONArray(history); } catch (org.json.JSONException ignored) {}
        } else {
            String previous = prefs.getString("lastFile", "");
            if (!previous.isEmpty()) {
                Uri uri = Uri.parse(previous);
                String type = null;
                try { type = context.getContentResolver().getType(uri); }
                catch (SecurityException | IllegalArgumentException ignored) {}
                if (type != null) rows.put(obj("id", UUID.randomUUID().toString(), "title", "Last saved download",
                    "file", previous, "format", type.substring(type.indexOf('/') + 1).toUpperCase(Locale.ROOT)));
            }
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || row.optString("id").isEmpty()) continue;
            Job current = new Job(row, "", "", false, null);
            current.id = row.optString("id");
            current.title = row.optString("title");
            current.displayFormat = row.optString("format");
            current.displayQuality = row.optString("quality");
            current.savedBytes = row.optLong("savedBytes");
            String file = row.optString("file");
            if (!file.isEmpty()) current.lastFile = Uri.parse(file);
            jobs.put(current.id, current);
            activity(current, "completed", "Download complete.");
        }
    }

    private void saveHistory() {
        JSONArray rows = new JSONArray();
        for (Job current : jobs.values()) {
            if ("completed".equals(current.state)) rows.put(obj("id", current.id, "title", current.title,
                "format", current.displayFormat, "quality", current.displayQuality,
                "playlist", current.playlist, "savedBytes", current.savedBytes,
                "file", current.lastFile == null ? "" : current.lastFile.toString()));
        }
        prefs.edit().putString("downloadHistory", rows.toString()).remove("lastFile").apply();
    }

    void clearHistory() {
        if (!prefs.edit().putString("downloadHistory", "[]").remove("lastFile").commit()) {
            publish(obj("type", "notice", "message", "Could not clear download history."));
            return;
        }
        jobs.values().removeIf(current -> "completed".equals(current.state));
        publish(obj("type", "historyCleared"));
    }

    private void publish(JSONObject event) {
        for (Consumer<JSONObject> listener : listeners) listener.accept(event);
    }

    private void sendDownload(Job current, String message, TransferProgress.Snapshot metrics, boolean transferring) {
        double seconds = metrics.seconds();
        current.row = obj("type", "download", "id", current.id, "state", current.state, "title", current.title,
            "format", current.displayFormat, "quality", current.displayQuality, "canOpen", current.lastFile != null,
            "active", current.active, "message", message, "progress", "completed".equals(current.state) ? 100 : metrics.percent(),
            "indeterminate", "running".equals(current.state) && metrics.indeterminate(),
            "playlist", current.playlist, "playlistItem", metrics.playlistItem(), "playlistCount", metrics.playlistCount(),
            "downloadedBytes", metrics.downloadedBytes(), "totalBytes", metrics.totalBytes(),
            "sizeEstimated", metrics.sizeEstimated(), "savedBytes", current.savedBytes,
            "phase", transferring ? "download" : null, "bytesPerSecond", transferring ? metrics.speed() : 0,
            "remainingSeconds", transferring && Double.isFinite(seconds) && seconds >= 0 ? seconds : null);
        publish(current.row);
    }

    private void activity(Job current, String state, String message) {
        current.state = state;
        sendDownload(current, message, current.progress.snapshot(), false);
    }

    void diagnostic(String text) {
        if (!logsEnabled() || text == null || text.trim().isEmpty()) return;
        JSONObject event = obj("type", "diagnostic", "message", text.substring(Math.max(0, text.length() - 7000)));
        main.post(() -> {
            if (logsEnabled()) publish(event);
        });
    }

    void diagnosticFailure(String operation, Exception error) {
        if (!logsEnabled()) return;
        diagnostic(operation + ": " + error.getClass().getSimpleName() + "\n" + message(error));
        Throwable cause = error.getCause();
        if (cause != null) diagnostic("Caused by " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
    }

    synchronized void initEngine(Runnable preparingMedia) throws Exception {
        if (ready) return;
        String version = BundledYtDlp.installIfOlder(context);
        engine.init(context);
        if (preparingMedia != null) preparingMedia.run();
        FFmpeg.getInstance().init(context);
        Path plugins = context.getNoBackupFilesDir().toPath().resolve("engine-plugins");
        Path aparat = plugins.resolve(APARAT_PLUGIN);
        try (InputStream asset = context.getAssets().open(APARAT_PLUGIN)) {
            Files.createDirectories(aparat.getParent());
            Files.copy(asset, aparat, StandardCopyOption.REPLACE_EXISTING);
            enginePluginDirectory = plugins.toString();
        } catch (IOException error) {
            diagnosticFailure("Aparat support could not be initialized", error);
        }
        ready = true;
        diagnostic("Android download engine ready (yt-dlp " + version + ").");
    }

    private YoutubeDLRequest common(String url, boolean restrict, boolean lookup, boolean retrying) {
        YoutubeDLRequest request = url == null ? new YoutubeDLRequest(Collections.emptyList()) : new YoutubeDLRequest(url);
        request.addOption("--ignore-config").addOption("--no-color")
            .addOption("--cache-dir", new File(context.getCacheDir(), "yt-dlp").getAbsolutePath())
            .addOption("--socket-timeout", retrying ? 18 : lookup ? 10 : 12)
            .addOption("--retries", lookup ? 0 : 1)
            .addOption("--extractor-retries", 0);
        if (enginePluginDirectory != null) request.addOption("--plugin-dirs", enginePluginDirectory);
        if (restrict) request.addOption("--age-limit", 17);
        return request;
    }

    private QualityCache qualityFor(String url, boolean block) {
        if (recentQuality != null && recentQuality.expires() <= SystemClock.elapsedRealtime()) recentQuality = null;
        return recentQuality != null && recentQuality.url().equals(url) && recentQuality.block() == block
            ? recentQuality : null;
    }

    private void sendQualities(int token, JSONArray values, String message, boolean retry) {
        if (message == null) message = values.length() > 0
            ? "Available qualities updated." : "No video qualities were reported. You can still download with Auto.";
        publish(obj("type", "qualities", "token", token, "values", values, "message", message, "retry", retry));
    }

    void inspect(String url, int token, boolean block, boolean refresh) {
        if (updating) {
            sendQualities(token, new JSONArray(), "Wait until the engine update finishes.", true);
            return;
        }
        cancelInspection(null);
        QualityCache cached = refresh ? null : qualityFor(url, block);
        if (cached != null) {
            sendQualities(token, cached.values(), null, false);
            return;
        }
        if (!online()) {
            sendQualities(token, new JSONArray(), "No internet connection. Try again when connected.", true);
            return;
        }
        Inspection current = new Inspection(url, token, block);
        inspection = current;
        current.deadline = () -> {
            current.task.cancel(true);
            completeInspection(current, new JSONArray(), null,
                "Quality check timed out. Try again or choose a quality manually.", false);
        };
        current.task = probes.submit(() -> findQualities(current));
        main.postDelayed(current.deadline, QUALITY_TIMEOUT_MS);
    }

    void cancelInspection(Integer token) {
        Inspection current = inspection;
        if (current == null || token != null && current.token != token) return;
        inspection = null;
        stopProbe(current);
    }

    private void stopProbe(Inspection current) {
        current.done = true;
        main.removeCallbacks(current.deadline);
        current.task.cancel(true);
        sendQualities(current.token, new JSONArray(), "Quality check stopped.", true);
    }

    private void findQualities(Inspection current) {
        JSONArray values = new JSONArray();
        QualityCache cached = null;
        String failure = null;
        boolean network = false;
        try {
            initEngine(null);
            if (Thread.currentThread().isInterrupted()) return;
            YoutubeDLRequest request = common(current.url, current.block, true, false)
                .addOption("--no-playlist").addOption("--playlist-items", "1").addOption("--lazy-playlist")
                .addOption("--no-check-formats").addOption("--skip-download").addOption("--dump-json");
            YoutubeDLResponse response = engine.execute(request, "inspect-" + UUID.randomUUID(), false, null);
            diagnostic(response.getErr());
            String raw = response.getOut().trim();
            int end = raw.indexOf('\n');
            if (end >= 0) raw = raw.substring(0, end);
            if (!raw.isEmpty() && raw.length() <= MAX_INFO_BYTES) {
                JSONObject metadata = new JSONObject(raw);
                JSONArray formats = metadata.optJSONArray("formats");
                boolean hasFormats = formats != null && formats.length() > 0;
                if (!hasFormats) formats = new JSONArray().put(metadata);
                TreeSet<Integer> heights = new TreeSet<>(Collections.reverseOrder());
                for (int i = 0; i < formats.length(); i++) {
                    JSONObject format = formats.optJSONObject(i);
                    if (format != null && format.optInt("height") > 0 && !"none".equals(format.optString("vcodec"))) {
                        heights.add(format.optInt("height"));
                    }
                }
                for (int height : heights) values.put(height + "p");
                if ((hasFormats || !metadata.optString("url").isEmpty()) && !metadata.optBoolean("is_live")) {
                    cached = new QualityCache(current.url, current.block, values, raw, metadata.optString("title"),
                        SystemClock.elapsedRealtime() + QUALITY_CACHE_MS);
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception error) {
            diagnosticFailure("Quality check failed", error);
            network = networkFailure(error);
            failure = mediaFailure(error, true);
        }
        QualityCache discovered = cached;
        String message = failure;
        boolean connectionError = network;
        main.post(() -> completeInspection(current, values, discovered, message, connectionError));
    }

    private void completeInspection(Inspection current, JSONArray values, QualityCache cached, String failure, boolean network) {
        if (current.done) return;
        current.done = true;
        main.removeCallbacks(current.deadline);
        if (cached != null) recentQuality = cached;
        if (inspection == current) inspection = null;
        sendQualities(current.token, values, failure, failure != null);
        Job owner = current.owner;
        if (owner == null || owner.probe != current) return;
        owner.probe = null;
        owner.cached = cached;
        if (!owner.active) return;
        if (network) waitForConnection(owner);
        else runDownload(owner, false);
    }

    void checkEngineUpdate() {
        JSONObject previous = engineUpdate;
        if (updating) return;
        try {
            JSONObject latest = AppUpdates.latestRelease(ENGINE_REPOSITORY);
            if (!AppUpdates.newerVersion(latest.optString("tag_name"), BundledYtDlp.installedVersion(context))) return;
            AppUpdates.Asset release = AppUpdates.selectAsset(latest, ENGINE_REPOSITORY, "yt-dlp");
            if (release == null) return;
            main.post(() -> {
                if (updating || engineUpdate != previous) return;
                engineRelease = release;
                engineStatus("available", "");
                if (BundledYtDlp.hasPartial(context, release)) updateEngine(AppUpdates.get(context).installing());
            });
        } catch (Exception error) {
            diagnosticFailure("Download engine update check failed", error);
        }
    }

    void updateEngine(boolean appInstalling) {
        AppUpdates.Asset release = engineRelease;
        if (release == null || updating) return;
        if (hasJob() || inspection != null || appInstalling) {
            engineStatus("available", "error.busy");
            return;
        }
        updating = true;
        UpdateService.begin(context);
        engineStatus("downloading", "", 0, release.size(), 0);
        worker.execute(() -> {
            try {
                BundledYtDlp.update(context, release,
                    (bytes, speed) -> main.post(() -> engineStatus("downloading", "", bytes, release.size(), speed)),
                    () -> main.post(() -> engineStatus("installing", "")));
                main.post(() -> finishEngineUpdate(true));
            } catch (Exception error) {
                diagnosticFailure("Engine update failed", error);
                main.post(() -> finishEngineUpdate(false));
            } finally {
                UpdateService.end();
            }
        });
    }

    void resumePendingEngine() {
        if (engineRelease != null && BundledYtDlp.hasPartial(context, engineRelease)) {
            updateEngine(AppUpdates.get(context).installing());
        }
    }

    private void finishEngineUpdate(boolean success) {
        recentQuality = null;
        updating = false;
        if (success) {
            engineRelease = null;
            engineStatus("updated", "");
        } else engineStatus("available", "engine.failed");
    }

    private void engineStatus(String state, String message) {
        engineStatus(state, message, 0, 0, 0);
    }

    private void engineStatus(String state, String message, long bytes, long total, long speed) {
        long completedAt = "updated".equals(state) ? System.currentTimeMillis() : 0;
        engineUpdate = obj("type", "engineUpdate", "state", state, "message", message,
            "bytes", bytes, "total", total, "speed", speed, "completedAt", completedAt);
        publish(engineUpdate);
    }

    private boolean online() {
        if (connectivity == null) return true;
        Network network = connectivity.getActiveNetwork();
        NetworkCapabilities capabilities = network == null ? null : connectivity.getNetworkCapabilities(network);
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private void watchConnection() {
        wasOnline = online();
        if (connectivity == null) return;
        connectionCallback = new ConnectivityManager.NetworkCallback() {
            private void changed() {
                main.removeCallbacks(networkChanged);
                main.postDelayed(networkChanged, 400);
            }

            @Override public void onAvailable(Network network) { changed(); }
            @Override public void onLost(Network network) { changed(); }
        };
        try {
            connectivity.registerDefaultNetworkCallback(connectionCallback);
        } catch (RuntimeException error) {
            connectionCallback = null;
            diagnosticFailure("Could not watch the network connection", error);
        }
    }

    private void stopWatching() {
        main.removeCallbacks(networkChanged);
        if (connectionCallback != null) {
            connectivity.unregisterNetworkCallback(connectionCallback);
            connectionCallback = null;
        }
    }

    void setVisible(boolean value) {
        visible = value;
        for (Job current : jobs.values()) {
            if (value && "waiting".equals(current.state)) scheduleRetry(current, 500);
            if (!value && !background()) {
                clearRetry(current);
                pause(current.id);
            }
        }
        if (value) occupySlots();
    }

    private void clearRetry(Job current) {
        if (current.retry != null) main.removeCallbacks(current.retry);
        current.retry = null;
    }

    private void scheduleRetry(Job current, long delay) {
        if (current.retry != null || (!visible && !background()) || !online()) return;
        current.retry = () -> {
            current.retry = null;
            if ("waiting".equals(current.state) && (visible || background()) && online()) enqueue(current, true);
        };
        main.postDelayed(current.retry, delay);
    }

    private void waitForConnection(Job current) {
        clearRetry(current);
        if (!"waiting".equals(current.intent)) current.failures++;
        current.intent = "waiting";
        releaseSlot(current);
        activity(current, "waiting", "Connection lost. Waiting to resume…");
        scheduleRetry(current, NetworkRecovery.delay(current.failures - 1));
    }

    private boolean abandonProbe(Job current) {
        if (current.probe == null) return false;
        stopProbe(current.probe);
        current.probe = null;
        return true;
    }

    private void checkConnection() {
        boolean connected = online();
        for (Job current : jobs.values()) {
            if (!connected && "running".equals(current.state) && current.intent.isEmpty() && !current.processing) {
                current.intent = "network";
                activity(current, "stopping", "Connection lost. Keeping your progress…");
                if (abandonProbe(current)) waitForConnection(current);
                else stopProcess(current, "network");
            }
            if (connected && "waiting".equals(current.state) && (!wasOnline || current.retry == null)) {
                clearRetry(current);
                scheduleRetry(current, 500);
            }
        }
        wasOnline = connected;
    }

    void setBackground(boolean enabled) {
        String notice = null;
        if (enabled && !DownloadService.notificationsAllowed(context)) {
            enabled = false;
            notice = "Allow FAST notifications in Android Settings to run downloads in the background.";
        }
        prefs.edit().putBoolean("background", enabled).apply();
        if (enabled && hasJob()) {
            try {
                context.startForegroundService(new Intent(context, DownloadService.class));
            } catch (RuntimeException error) {
                prefs.edit().putBoolean("background", false).apply();
                notice = "Could not start background downloads. Keep FAST open during the download.";
                diagnosticFailure("Could not start the download notification", error);
            }
        }
        if (background()) {
            for (Job current : jobs.values()) if ("waiting".equals(current.state)) scheduleRetry(current, 500);
            occupySlots();
        }
        publish(obj("type", "backgroundPolicy", "message", notice));
    }

    private void occupySlots() {
        if (!visible && !background()) return;
        int slots = MAX_TRANSFERS - (int)jobs.values().stream().filter(current -> current.active).count();
        for (Job current : jobs.values()) {
            if (slots <= 0) break;
            if (!"queued".equals(current.state)) continue;
            slots--;
            current.active = true;
            if (!online()) {
                abandonProbe(current);
                waitForConnection(current);
            } else if (current.probe != null) activity(current, "running", "Finding available streams…");
            else runDownload(current, current.resuming);
        }
    }

    private void enqueue(Job current, boolean resume) {
        clearRetry(current);
        current.resuming = resume;
        activity(current, "queued", resume ? "Queued to resume." : "Queued for download.");
        occupySlots();
    }

    private void releaseSlot(Job current) {
        current.active = false;
        main.post(this::occupySlots);
    }

    void start(JSONObject data, String url, String folder, boolean block) throws IOException {
        if (updating) throw new IllegalStateException("A download engine update is already active.");
        boolean first = !hasJob();
        File directory = Files.createTempDirectory(context.getCacheDir().toPath(), "fast-").toFile();
        Job current = new Job(data, url, folder, block, directory);
        current.cached = current.playlist ? null : qualityFor(url, block);
        if (current.cached != null && !current.cached.title().isEmpty()) current.title = current.cached.title();
        jobs.put(current.id, current);
        if (first) watchConnection();
        if (inspection != null && inspection.url.equals(url) && inspection.block == block) {
            if (current.playlist) cancelInspection(null);
            else {
                current.probe = inspection;
                inspection.owner = current;
                inspection = null;
            }
        }
        enqueue(current, false);
        if (first && background()) setBackground(true);
    }

    void pause(String id) {
        Job current = jobs.get(id);
        if (current == null || !"running".equals(current.state) || !current.intent.isEmpty()) return;
        if (abandonProbe(current)) {
            current.intent = "paused";
            releaseSlot(current);
            activity(current, "paused", "Download paused.");
        } else {
            current.intent = "pause";
            activity(current, "stopping", "Pausing…");
            stopProcess(current, "pause");
        }
    }

    void resume(String id) {
        Job current = jobs.get(id);
        if (current != null && ("paused".equals(current.state) || "waiting".equals(current.state))) enqueue(current, true);
    }

    void cancelAll() {
        for (Job current : jobs.values()) cancel(current.id);
    }

    void cancel(String id) {
        Job current = jobs.get(id);
        if (current == null || !current.unfinished() || "cancel".equals(current.intent)) return;
        clearRetry(current);
        boolean saving = "saving".equals(current.state);
        boolean stop = current.active && !abandonProbe(current);
        current.intent = "cancel";
        activity(current, "stopping", "Cancelling…");
        if (!stop) {
            abandonProbe(current);
            worker.execute(() -> cleanUp(current, "cancelled", "Download cancelled."));
        } else if (!saving) stopProcess(current, "cancel");
    }

    private void stopProcess(Job current, String intent) {
        String id = current.processId;
        if (id == null) return;
        controls.execute(() -> {
            for (int tries = 0; tries < 100 && id.equals(current.processId) && intent.equals(current.intent); tries++) {
                if (engine.destroyProcessById(id)) return;
                try { Thread.sleep(50); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); return; }
            }
        });
    }

    private YoutubeDLRequest downloadRequest(Job current, File cachedInfo, File capture, boolean retrying) {
        String quality = current.quality;
        // Direct media can lack a reported height.
        String cap = quality.matches("\\d{2,5}p") ? "[height<=?" + quality.substring(0, quality.length() - 1) + "]" : "";
        String video = "bv*" + cap + "+ba/b" + cap + "/bv*" + cap;
        YoutubeDLRequest request = common(cachedInfo == null ? current.url : null, current.block, false, retrying)
            .addOption(current.playlist ? "--yes-playlist" : "--no-playlist")
            .addOption("--lazy-playlist").addOption("--continue").addOption("--newline").addOption("--no-overwrites").addOption("--windows-filenames")
            .addOption("--concurrent-fragments", 4).addOption("--fragment-retries", 1)
            .addOption("--abort-on-unavailable-fragments")
            .addOption("--no-simulate").addOption("--progress").addOption("--progress-delta", "0.25")
            .addOption("--print", TransferProgress.PLAN_TEMPLATE).addOption("--print", TransferProgress.FILE_TEMPLATE)
            .addOption("--no-quiet").addOption("--progress-template", TransferProgress.PROGRESS_TEMPLATE)
            .addOption("--progress-template", "postprocess:FAST_PROCESSING")
            .addOption("--download-archive", new File(current.directory, "archive.txt").getAbsolutePath())
            .addOption("-P", current.directory.getAbsolutePath()).addOption("-o", "%(title).150B [%(id)s].%(ext)s");
        if (cachedInfo != null) request.addOption("--load-info-json", cachedInfo.getAbsolutePath());
        if (capture != null) request.addCommands(Arrays.asList("--print-to-file", "before_dl:%()j",
            capture.getAbsolutePath().replace("%", "%%")));
        if (!current.playlist) request.addOption("--playlist-items", "1");
        switch (current.format) {
            case "mp3":
                request.addOption("-f", "bestaudio/best").addOption("-x").addOption("--audio-format", "mp3").addOption("--audio-quality", "192K");
                break;
            case "mp4":
                request.addOption("-f", "bv*[ext=mp4]" + cap + "+ba[ext=m4a]/b[ext=mp4]" + cap + "/" + video)
                    .addOption("--merge-output-format", "mp4").addOption("--recode-video", "mp4");
                break;
            default: request.addOption("-f", video);
        }
        return request;
    }

    private void reportEngineOutput(Job current, String line) {
        if (line.startsWith("FAST_FILE:")) {
            try {
                Object value = new JSONTokener(line.substring("FAST_FILE:".length())).nextValue();
                if (value instanceof String path) {
                    File file = new File(path).getCanonicalFile();
                    if (current.directory.getCanonicalFile().equals(file.getParentFile()) && file.isFile()) current.files.add(file);
                }
            } catch (IOException | org.json.JSONException ignored) {}
            return;
        }
        if (!current.intent.isEmpty() || line.startsWith("[info] Writing '%()j' to:")) return;
        if ("FAST_PROCESSING".equals(line)) {
            main.post(() -> {
                if (current.active && current.intent.isEmpty()) {
                    current.processing = true;
                    activity(current, "running", "Processing media…");
                }
            });
        } else if (line.startsWith("FAST_PLAN:") || line.startsWith("FAST_PROGRESS:")) {
            try {
                JSONArray data = new JSONArray(line.substring(line.indexOf(':') + 1));
                main.post(() -> {
                    if (!current.active || !current.intent.isEmpty()) return;
                    JSONObject info = data.optJSONObject(0);
                    if (info == null) return;
                    current.processing = false;
                    if (line.startsWith("FAST_PLAN:")) {
                        current.title = info.optString("title", current.title);
                        String extension = info.optString("ext");
                        if ("best".equals(current.format) && !extension.isEmpty()) {
                            current.displayFormat = extension.toUpperCase(Locale.ROOT);
                        }
                        if (!"mp3".equals(current.format) && info.optInt("height") > 0) {
                            current.displayQuality = info.optInt("height") + "p";
                        }
                        current.progress.plan(info, data.optJSONArray(1));
                        activity(current, "running", "Starting transfer…");
                    } else if (data.optJSONObject(1) != null) {
                        TransferProgress.Snapshot progress = current.progress.update(info, data.optJSONObject(1));
                        if (progress.downloadedBytes() > current.row.optDouble("downloadedBytes", 0)) current.failures = 0;
                        sendDownload(current, null, progress, true);
                    }
                });
            } catch (org.json.JSONException ignored) {}
        } else {
            String playlistPrefix = "[download] Downloading playlist: ";
            if (current.playlist && line.startsWith(playlistPrefix)) {
                main.post(() -> {
                    if (!current.active || !current.intent.isEmpty() || current.progress.snapshot().playlistItem() > 0) return;
                    current.title = line.substring(playlistPrefix.length());
                    activity(current, "running", "Finding the first playlist item…");
                });
            }
            diagnostic(line);
        }
    }

    private void runDownload(Job current, boolean resume) {
        clearRetry(current);
        if (!online()) {
            waitForConnection(current);
            return;
        }
        boolean retrying = current.failures > 0;
        QualityCache cachedProbe = current.cached;
        current.cached = null;
        QualityCache metadata = !current.playlist && current.attempts == 0 && !retrying
            ? cachedProbe != null && cachedProbe.expires() > SystemClock.elapsedRealtime()
                ? cachedProbe : qualityFor(current.url, current.block)
            : null;
        boolean usingResumeInfo = current.resumeInfo != null;
        String info = usingResumeInfo ? current.resumeInfo : metadata == null ? null : metadata.info();
        if (metadata != null && !metadata.title().isEmpty()) current.title = metadata.title();
        current.attempts++;
        current.intent = "";
        current.processing = false;
        current.progress.resetSpeed();
        String id = UUID.randomUUID().toString();
        current.processId = id;
        String preparing = info == null ? "Connecting to the media site…" : "Starting transfer…";
        activity(current, "running", resume ? "Resuming download…" : preparing);
        worker.execute(() -> {
            String failure = null;
            String details = "";
            File capture = makeStreamCapture(current);
            File cached = writeCachedInfo(current, info);
            if (cached != null) diagnostic(usingResumeInfo ? "Reusing the current download’s media links."
                : "Reusing the recent quality check.");
            try {
                initEngine(null);
                if (current.intent.isEmpty()) {
                    YoutubeDLResponse response = engine.execute(downloadRequest(current, cached, capture, retrying), id, false, (percent, eta, line) -> {
                        reportEngineOutput(current, line.trim());
                        return Unit.INSTANCE;
                    });
                    diagnostic(response.getErr());
                }
            } catch (Exception error) {
                if (current.intent.isEmpty()) diagnosticFailure("Download failed", error);
                details = errorDetails(error);
                failure = mediaFailure(error, false);
            } finally {
                if (cached != null) cached.delete();
            }
            String result = failure;
            String error = details;
            String captured = readMediaInfo(capture);
            if (capture != null) capture.delete();
            main.post(() -> {
                if (captured != null) current.resumeInfo = captured;
                transferEnded(current, result, error, cached != null);
            });
        });
    }

    private File makeStreamCapture(Job current) {
        if (current.playlist) return null;
        // The stage directory lives in app-private cache storage.
        try { return File.createTempFile("stream-capture-", ".jsonl", current.directory); }
        catch (IOException error) { return null; }
    }

    private String readMediaInfo(File capture) {
        if (capture == null || capture.length() > MAX_INFO_BYTES) return null;
        try {
            String text = new String(Files.readAllBytes(capture.toPath()), StandardCharsets.UTF_8).trim();
            String raw = text.substring(text.lastIndexOf('\n') + 1);
            JSONObject info = new JSONObject(raw);
            JSONArray formats = info.optJSONArray("formats");
            if (!info.optBoolean("is_live") && (formats != null && formats.length() > 0 || !info.optString("url").isEmpty())) {
                return raw;
            }
        } catch (IOException | org.json.JSONException ignored) {}
        return null;
    }

    private File writeCachedInfo(Job current, String info) {
        if (info == null) return null;
        File file = new File(current.directory, "stream-info.json");
        try {
            Files.write(file.toPath(), info.getBytes(StandardCharsets.UTF_8));
            return file;
        } catch (IOException error) {
            file.delete();
            return null;
        }
    }

    private boolean hasPartialMedia(Job current) {
        if (current.row.optDouble("downloadedBytes", 0) > 0 || !current.files.isEmpty()) return true;
        String[] parts = current.directory.list((folder, name) -> name.matches(".*\\.(?:part(?:-Frag\\d+)?|ytdl)$"));
        return parts != null && parts.length > 0;
    }

    private void transferEnded(Job current, String failure, String details, boolean cached) {
        if (!current.active) return;
        current.processId = null;
        if ("pause".equals(current.intent)) {
            current.intent = "paused";
            releaseSlot(current);
            activity(current, "paused", "Download paused.");
            return;
        }
        if ("cancel".equals(current.intent)) {
            worker.execute(() -> cleanUp(current, "cancelled", "Download cancelled."));
            return;
        }
        if (NetworkRecovery.retryable(details) || "network".equals(current.intent) && (failure != null || current.files.isEmpty())) {
            waitForConnection(current);
            return;
        }
        if (failure != null && cached && !(details.contains("The info failed to download:") && details.contains("; trying with URL "))) {
            current.resumeInfo = null;
            diagnostic("Refreshing the media links.");
            runDownload(current, current.resuming);
            return;
        }
        if (NetworkRecovery.accessDenied(details) && hasPartialMedia(current)) {
            current.resumeInfo = null;
            current.intent = "paused";
            releaseSlot(current);
            activity(current, "paused", "The site refused access. Partial download kept.");
            return;
        }
        current.intent = "saving";
        activity(current, "saving", "Saving media…");
        worker.execute(() -> saveFiles(current, failure));
    }

    private void saveFiles(Job current, String transferError) {
        String statusText;
        String state = "failed";
        try {
            for (File file : current.files) {
                requireNotCancelled(current);
                if (file.isFile()) {
                    current.lastFile = export(current, file);
                    current.savedBytes += file.length();
                    String name = file.getName();
                    current.displayFormat = name.substring(name.lastIndexOf('.') + 1).toUpperCase(Locale.ROOT);
                }
            }
            requireNotCancelled(current);
            if (current.lastFile != null && transferError == null) {
                statusText = "Download complete.";
                state = "completed";
            } else if (current.lastFile != null) {
                statusText = "Some files were saved. The playlist download did not finish.";
            } else {
                statusText = transferError != null ? transferError : "No media file was available. Check the link or content filter.";
            }
        } catch (CancellationException error) {
            state = "cancelled";
            statusText = "Download cancelled.";
        } catch (Exception error) {
            diagnosticFailure("Could not save the media", error);
            statusText = "Could not save all media. Choose a writable folder and retry.";
        }
        cleanUp(current, state, statusText);
    }

    private void cleanUp(Job current, String state, String text) {
        File[] files = current.directory.listFiles();
        if (files != null) for (File file : files) file.delete();
        current.directory.delete();
        main.post(() -> {
            current.resumeInfo = null;
            current.cached = null;
            releaseSlot(current);
            activity(current, state, text);
            if ("completed".equals(state)) saveHistory();
            if (!hasJob()) stopWatching();
        });
    }

    private static void requireNotCancelled(Job current) {
        if ("cancel".equals(current.intent)) throw new CancellationException();
    }

    private Uri export(Job current, File file) throws IOException {
        String name = file.getName();
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
        if (type == null) type = "application/octet-stream";
        boolean custom = !current.folder.isEmpty();
        Uri destination;
        if (custom) {
            Uri tree = Uri.parse(current.folder);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            destination = DocumentsContract.createDocument(context.getContentResolver(), parent, type, name);
        } else {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, name);
            values.put(MediaStore.Downloads.MIME_TYPE, type);
            values.put(MediaStore.Downloads.RELATIVE_PATH, DEFAULT_DOWNLOAD_PATH);
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            destination = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        }
        if (destination == null) throw new IOException("Could not create " + name);
        try {
            try (InputStream input = Files.newInputStream(file.toPath());
                 OutputStream output = context.getContentResolver().openOutputStream(destination, "w")) {
                if (output == null) throw new IOException("Could not open " + name);
                byte[] buffer = new byte[128 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    requireNotCancelled(current);
                    output.write(buffer, 0, count);
                }
            }
            requireNotCancelled(current);
            if (!custom) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.IS_PENDING, 0);
                context.getContentResolver().update(destination, values, null, null);
            }
            return destination;
        } catch (IOException | RuntimeException error) {
            try {
                if (custom) DocumentsContract.deleteDocument(context.getContentResolver(), destination);
                else context.getContentResolver().delete(destination, null, null);
            } catch (IOException | RuntimeException ignored) {}
            throw error;
        }
    }

    static String mediaFailure(Exception error, boolean checkingQualities) {
        String detail = message(error).toLowerCase(Locale.ROOT);
        if (detail.contains("aparat has disabled downloads for this video")) {
            return "Aparat has disabled downloads for this video.";
        }
        if (detail.contains("drm protected") || detail.contains("drm protection") || detail.contains("drm-protected")
            || detail.contains("protected by drm")) {
            return "This video is protected by DRM.";
        }
        if (detail.contains("http error 429") || detail.contains("too many requests")) {
            return "The site is limiting requests. Try again later.";
        }
        if (NetworkRecovery.accessDenied(errorDetails(error))) {
            return "The site requires sign-in or refused the media request.";
        }
        if (detail.contains("unsupported url") || detail.contains("no video could be found") || detail.contains("http error 404")) {
            return "No downloadable video was found on this page. Try a direct video link.";
        }
        if (detail.contains("requested format is not available") || detail.contains("no video formats found")) {
            return "The selected format or quality is unavailable. Try Auto or another format.";
        }
        if (networkFailure(error)) {
            return "Could not reach the media site. Check your connection and try again.";
        }
        return checkingQualities ? "Could not check qualities. Try again or choose a quality manually."
            : "Download failed. Check the link or try another format.";
    }

    private static boolean networkFailure(Exception error) {
        return NetworkRecovery.retryable(errorDetails(error));
    }

    private static String errorDetails(Exception error) {
        String detail = error.getMessage();
        Throwable cause = error.getCause();
        return (detail == null ? "" : detail) + (cause == null ? "" : "\n" + cause);
    }

    static String message(Exception error) {
        String detail = error.getMessage();
        if (detail == null || detail.trim().isEmpty()) return "The media operation failed.";
        return detail.length() <= 2500 ? detail.trim() : detail.substring(detail.length() - 2500).trim();
    }

    static JSONObject obj(Object... pairs) {
        JSONObject value = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) value.put((String)pairs[i], pairs[i + 1]);
        } catch (org.json.JSONException error) { throw new IllegalArgumentException(error); }
        return value;
    }
}
