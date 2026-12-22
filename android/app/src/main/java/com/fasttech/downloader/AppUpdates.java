package com.fasttech.downloader;

import static com.fasttech.downloader.DownloadController.obj;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AppUpdates {
    private static final String REPO = "fasttech-source/FASTVD";
    private static final long SNOOZE_MS = 15L * 24 * 60 * 60 * 1000;
    private static final Pattern VERSION = Pattern.compile("v?([0-9]{1,4}\\.[0-9]{1,2}\\.[0-9]{1,4})");
    private static final Pattern NOTES = Pattern.compile("<!--\\s*fastvd-notes\\s*(.*?)\\s*-->", Pattern.DOTALL);
    private static final Set<String> DOWNLOAD_HOSTS =
        new HashSet<>(Arrays.asList("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"));
    private static AppUpdates instance;

    record Asset(String version, long size, String url, String digest) {}

    interface Progress {
        void report(long bytes, long speed);
    }

    private record Release(Asset asset, JSONObject notes) {
        JSONObject display() { return obj("version", asset.version, "size", asset.size, "notes", notes); }
    }

    private final Context context;
    private final SharedPreferences prefs;
    private final File directory;
    private final File partialDirectory;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<Consumer<JSONObject>> listeners = new CopyOnWriteArraySet<>();
    private final String version;
    private final long versionCode;
    private volatile Release release;
    private volatile String state = "idle";
    private volatile JSONObject event = obj("type", "appUpdate", "state", "idle");
    private boolean checking;

    static synchronized AppUpdates get(Context context) {
        if (instance == null) instance = new AppUpdates(context.getApplicationContext());
        return instance;
    }

    private AppUpdates(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences("fast", Context.MODE_PRIVATE);
        directory = new File(context.getCacheDir(), "app-updates");
        partialDirectory = new File(context.getFilesDir(), "app-update-parts");
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            version = info.versionName;
            versionCode = info.getLongVersionCode();
        } catch (PackageManager.NameNotFoundException error) {
            throw new IllegalStateException(error);
        }
    }

    String version() { return version; }
    JSONObject snapshot() { return event; }
    boolean installing() { return "installing".equals(state); }
    void observe(Consumer<JSONObject> listener) { listeners.add(listener); }
    void unobserve(Consumer<JSONObject> listener) { listeners.remove(listener); }

    private void show(String next, String message, long bytes, long total, long speed) {
        long completedAt = "ready".equals(next) && "downloading".equals(state) ? System.currentTimeMillis() : 0;
        state = next;
        Release candidate = release;
        event = obj("type", "appUpdate", "state", next, "release", candidate == null ? null : candidate.display(),
            "message", message, "bytes", bytes, "total", total, "speed", speed, "completedAt", completedAt);
        for (Consumer<JSONObject> listener : listeners) listener.accept(event);
    }

    private void show(String next, String message) {
        show(next, message, 0, 0, 0);
    }

    static boolean newerVersion(String candidate, String current) {
        Matcher a = VERSION.matcher(candidate == null ? "" : candidate);
        Matcher b = VERSION.matcher(current == null ? "" : current);
        if (!a.matches() || !b.matches()) return false;
        String[] left = a.group(1).split("\\.");
        String[] right = b.group(1).split("\\.");
        for (int i = 0; i < left.length; i++) {
            int comparison = Integer.compare(Integer.parseInt(left[i]), Integer.parseInt(right[i]));
            if (comparison != 0) return comparison > 0;
        }
        return false;
    }

    static JSONObject latestRelease(String repository) throws Exception {
        URL url = new URL("https://api.github.com/repos/" + repository + "/releases/latest");
        HttpURLConnection connection = connection(url);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        try {
            int status = connection.getResponseCode();
            if (status == 404) return new JSONObject();
            if (status != 200) throw new IOException("GitHub release check returned HTTP " + status);
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int amount; (amount = input.read(buffer)) != -1;) {
                    if (output.size() + amount > 2_000_000) throw new IOException("Release metadata is too large");
                    output.write(buffer, 0, amount);
                }
                return new JSONObject(output.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection connection(URL url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(30000);
        connection.setRequestProperty("User-Agent", "FAST-Video-Downloader");
        return connection;
    }

    private static HttpURLConnection openInstaller(String address, long offset) throws IOException {
        URL url = new URL(address);
        for (int i = 0; i < 6; i++) {
            if (!"https".equals(url.getProtocol()) || !DOWNLOAD_HOSTS.contains(url.getHost()) || url.getUserInfo() != null) {
                throw new IOException("Unexpected installer download host");
            }
            HttpURLConnection request = connection(url);
            request.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) request.setRequestProperty("Range", "bytes=" + offset + "-");
            int status;
            try { status = request.getResponseCode(); }
            catch (IOException error) { request.disconnect(); throw error; }
            if (status == 200 || status == 206) return request;
            String location = request.getHeaderField("Location");
            request.disconnect();
            if (!Arrays.asList(301, 302, 303, 307, 308).contains(status) || location == null) {
                if (status >= 500 || status == 429) throw new InterruptedTransfer("Update download returned HTTP " + status);
                throw new IOException("Update download returned HTTP " + status);
            }
            url = new URL(url, location);
        }
        throw new IOException("Too many installer download redirects");
    }

    static Asset selectAsset(JSONObject info, String repository, String name) {
        String tag = info.optString("tag_name");
        Matcher matcher = VERSION.matcher(tag);
        if (!matcher.matches() || info.optBoolean("draft") || info.optBoolean("prerelease")) return null;
        JSONArray assets = info.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !name.equals(asset.optString("name"))) continue;
            long size = asset.optLong("size");
            String url = "https://github.com/" + repository + "/releases/download/" + tag + "/" + name;
            String digest = asset.optString("digest");
            if (size <= 0 || size > 2_147_483_648L || !url.equals(asset.optString("browser_download_url"))
                || !digest.matches("sha256:[0-9a-fA-F]{64}")) return null;
            return new Asset(matcher.group(1), size, url, digest.substring(7).toLowerCase(Locale.ROOT));
        }
        return null;
    }

    private Release select(JSONObject info) throws Exception {
        String tag = info.optString("tag_name");
        if (!newerVersion(tag, version)) return null;
        Asset asset = selectAsset(info, REPO, "FAST-Video-Downloader-" + tag.replaceFirst("^v", "") + ".apk");
        if (asset == null) return null;
        String body = info.optString("body");
        JSONObject notes = new JSONObject();
        Matcher embedded = NOTES.matcher(body);
        if (embedded.find() && embedded.group(1).length() <= 50000) {
            try {
                JSONObject supplied = new JSONObject(embedded.group(1));
                for (String locale : new String[]{"en", "fr-FR", "es-ES", "ru-RU", "zh-Hans", "fa-AF", "ps-AF"}) {
                    Object value = supplied.opt(locale);
                    if (value instanceof String text) notes.put(locale, limit(text));
                }
            } catch (org.json.JSONException ignored) {}
        }
        if (notes.optString("en").isEmpty()) notes.put("en", limit(body.replaceAll("(?s)<!--.*?-->", "").trim()));
        return new Release(asset, notes);
    }

    private static String limit(String value) {
        return value.substring(0, Math.min(value.length(), 3000));
    }

    synchronized void check() {
        if (checking || Arrays.asList("preparing", "downloading", "installing").contains(state)) return;
        checking = true;
        worker.execute(() -> {
            boolean resume = false;
            try {
                release = select(latestRelease(REPO));
                if (release != null && prefs.getLong("updateSnoozedUntil", 0) <= System.currentTimeMillis()) {
                    show(matches(installer(release), release) ? "ready" : "available", "");
                    resume = "available".equals(state) && partial(release).isFile();
                } else show("idle", "");
            } catch (Exception error) {
                DownloadController.get(context).diagnosticFailure("App update check failed", error);
            } finally {
                synchronized (this) { checking = false; }
            }
            if (resume) new android.os.Handler(android.os.Looper.getMainLooper()).post(this::download);
        });
    }

    synchronized void snooze() {
        if (!"available".equals(state)) return;
        prefs.edit().putLong("updateSnoozedUntil", System.currentTimeMillis() + SNOOZE_MS).apply();
        show("idle", "");
    }

    private File installer(Release candidate) {
        return new File(directory, "FAST-Video-Downloader-" + candidate.asset.version + ".apk");
    }

    private File partial(Release candidate) {
        return new File(partialDirectory, candidate.asset.digest + ".part");
    }

    synchronized void resumePending() {
        if ("available".equals(state) && release != null && partial(release).isFile()) download();
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(Character.forDigit((value & 0xf0) >>> 4, 16)).append(Character.forDigit(value & 0xf, 16));
        }
        return text.toString();
    }

    private boolean matches(File file, Release candidate) {
        Asset asset = candidate.asset;
        if (file.length() != asset.size) return false;
        try (InputStream input = Files.newInputStream(file.toPath())) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int amount; (amount = input.read(buffer)) != -1;) hash.update(buffer, 0, amount);
            if (!hex(hash.digest()).equals(asset.digest)) return false;
            PackageInfo uploaded = context.getPackageManager().getPackageArchiveInfo(file.getAbsolutePath(), 0);
            return uploaded != null && context.getPackageName().equals(uploaded.packageName)
                && asset.version.equals(uploaded.versionName) && uploaded.getLongVersionCode() > versionCode;
        } catch (Exception error) {
            return false;
        }
    }

    synchronized void download() {
        Release candidate = release;
        if (checking || !"available".equals(state) || candidate == null) return;
        show("preparing", "");
        UpdateService.begin(context);
        worker.execute(() -> {
            try { transfer(candidate); }
            finally { UpdateService.end(); }
        });
    }

    private static final Pattern RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)");

    private static final class InterruptedTransfer extends IOException {
        InterruptedTransfer(String message) { super(message); }
    }

    static void downloadAsset(Asset asset, File staged, Progress progress) throws Exception {
        if (!staged.exists() && !staged.createNewFile()) throw new IOException("Could not save update checkpoint");
        for (int attempt = 0; ; attempt++) {
            try {
                long offset = staged.length();
                if (offset > asset.size) throw new IOException("update.invalidFile");
                progress.report(offset, 0);
                if (offset < asset.size) transferPartial(asset, staged, offset, progress);
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                try (InputStream input = Files.newInputStream(staged.toPath())) {
                    byte[] buffer = new byte[65536];
                    for (int amount; (amount = input.read(buffer)) != -1;) hash.update(buffer, 0, amount);
                }
                if (!hex(hash.digest()).equals(asset.digest)) throw new IOException("update.invalidFile");
                return;
            } catch (IOException error) {
                if ("update.invalidFile".equals(error.getMessage())) Files.deleteIfExists(staged.toPath());
                boolean retryable = error instanceof InterruptedTransfer || error instanceof java.net.SocketException
                    || error instanceof java.net.SocketTimeoutException || error instanceof java.net.UnknownHostException
                    || error instanceof java.io.EOFException || error instanceof java.net.ProtocolException;
                if (attempt >= 2 || !retryable) throw error;
                Thread.sleep(2000L * (attempt + 1));
            }
        }
    }

    private static void transferPartial(Asset asset, File staged, long offset, Progress progress) throws IOException {
        HttpURLConnection request = openInstaller(asset.url, offset);
        try {
            boolean append = request.getResponseCode() == 206;
            String header = request.getHeaderField("Content-Range");
            Matcher range = RANGE.matcher(header == null ? "" : header);
            if (append && (!range.matches() || !range.group(1).equals(Long.toString(offset))
                || !range.group(3).equals(Long.toString(asset.size))
                || range.group(2).length() > 10 || Long.parseLong(range.group(2)) < offset
                || Long.parseLong(range.group(2)) >= asset.size)) throw new IOException("update.invalidFile");
            long bytes = append ? offset : 0;
            long last = android.os.SystemClock.elapsedRealtime();
            long lastBytes = bytes;
            long speed = 0;
            progress.report(bytes, 0);
            try (InputStream input = request.getInputStream(); FileOutputStream output = new FileOutputStream(staged, append)) {
                byte[] buffer = new byte[65536];
                for (int amount; (amount = input.read(buffer)) != -1;) {
                    bytes += amount;
                    if (bytes > asset.size) throw new IOException("update.invalidFile");
                    output.write(buffer, 0, amount);
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - last >= 250) {
                        speed = 1000 * (bytes - lastBytes) / (now - last);
                        lastBytes = bytes;
                        last = now;
                        progress.report(bytes, speed);
                    }
                }
            }
            if (bytes != asset.size) throw new InterruptedTransfer("Update transfer interrupted");
            if (bytes != lastBytes) {
                long elapsed = Math.max(1, android.os.SystemClock.elapsedRealtime() - last);
                progress.report(bytes, speed > 0 ? speed : 1000 * (bytes - lastBytes) / elapsed);
            }
        } finally { request.disconnect(); }
    }

    private void transfer(Release candidate) {
        Asset asset = candidate.asset;
        File staged = partial(candidate);
        try {
            Files.createDirectories(directory.toPath());
            Files.createDirectories(partialDirectory.toPath());
            downloadAsset(asset, staged, (bytes, speed) -> show("downloading", "", bytes, asset.size, speed));
            File target = installer(candidate);
            Files.move(staged.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            if (!matches(target, candidate)) {
                target.delete();
                throw new IOException("update.invalidFile");
            }
            show("ready", "");
        } catch (Exception error) {
            DownloadController.get(context).diagnosticFailure("App update download failed", error);
            show("available", "update.invalidFile".equals(error.getMessage()) ? "update.invalidFile" : "update.downloadFailed");
        }
    }

    synchronized void prepareInstall(Consumer<File> onReady) {
        Release candidate = release;
        if (!"ready".equals(state) || candidate == null) return;
        show("installing", "");
        worker.execute(() -> {
            File target = installer(candidate);
            if (matches(target, candidate)) onReady.accept(target);
            else show("available", "update.invalidFile");
        });
    }

    void installReturned(String message) {
        if (installing()) show("ready", message);
    }
}
