package com.fasttech.downloader;

import static com.fasttech.downloader.DownloadController.message;
import static com.fasttech.downloader.DownloadController.obj;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.pm.PackageManager;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.Gravity;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import androidx.core.content.FileProvider;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import com.yausername.youtubedl_android.YoutubeDL;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    private static final String HOME = "https://www.google.com/";
    private static final int CHOOSE_FOLDER = 30;
    private static final int ENABLE_NOTIFICATIONS = 31;
    private static final int ALLOW_APP_UPDATE = 32;
    private static final int INSTALL_APP_UPDATE = 33;
    private static final int FOLDER_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION |
        Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final ExecutorService engineTasks = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private DownloadController downloads;
    private AppUpdates appUpdates;
    private LocaleText localeText;
    private File pendingInstaller;
    private volatile boolean engineAvailable;
    private final Consumer<JSONObject> appUpdateEvents = this::emit;
    private final Consumer<JSONObject> downloadEvents = event -> {
        if ("backgroundPolicy".equals(event.optString("type"))) showBackgroundStatus(event.optString("message"));
        else emit(event);
    };
    private FrameLayout root;
    private View nativeStartup;
    private WebView ui;
    private WebView browser;
    private AlertDialog exitDialog;
    private volatile List<String> blockedDomains = Collections.emptyList();
    private volatile String browserMedia;
    private boolean browsingActive;
    private boolean documentStartScript;
    private boolean closeSettingsOnStart;
    private int settingsRequest;
    private volatile boolean closed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("fast", MODE_PRIVATE);
        localeText = new LocaleText(this);
        downloads = DownloadController.get(this);
        appUpdates = AppUpdates.get(this);
        appUpdates.observe(appUpdateEvents);
        downloads.observe(downloadEvents);
        root = new FrameLayout(this);
        showNativeStartup();
        setContentView(root);
        root.getViewTreeObserver().addOnDrawListener(new ViewTreeObserver.OnDrawListener() {
            private boolean scheduled;

            @Override public void onDraw() {
                if (scheduled) return;
                scheduled = true;
                root.post(() -> {
                    root.getViewTreeObserver().removeOnDrawListener(this);
                    if (!closed) openInterface();
                });
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void showNativeStartup() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
        root.setBackgroundColor(dark ? 0xff101622 : 0xfff4f6fb);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(20), 0, dp(20), 0);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.fast);
        panel.addView(icon, new LinearLayout.LayoutParams(dp(60), dp(60)));
        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(22);
        title.setTextColor(dark ? 0xffedf2ff : 0xff17243c);
        LinearLayout.LayoutParams titleBounds = new LinearLayout.LayoutParams(-2, -2);
        titleBounds.topMargin = dp(16);
        panel.addView(title, titleBounds);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setIndeterminateTintList(ColorStateList.valueOf(dark ? 0xff9bbaff : 0xff255bd6));
        bar.setContentDescription(localeText.text("startup.progress"));
        LinearLayout.LayoutParams barBounds = new LinearLayout.LayoutParams(dp(224), dp(10));
        barBounds.topMargin = dp(24);
        panel.addView(bar, barBounds);
        root.addView(panel, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        nativeStartup = panel;
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void openInterface() {
        ui = new WebView(this);
        ui.setBackgroundColor(android.graphics.Color.TRANSPARENT);
        ui.getSettings().setJavaScriptEnabled(true);
        ui.getSettings().setAllowFileAccess(false);
        ui.getSettings().setAllowContentAccess(false);
        ui.getSettings().setBlockNetworkLoads(true);
        ui.setWebChromeClient(new android.webkit.WebChromeClient());
        ui.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return true;
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (nativeStartup != null) {
                    root.removeView(nativeStartup);
                    nativeStartup = null;
                }
            }
        });
        ui.addJavascriptInterface(new Bridge(), "FastAndroid");
        root.addView(ui, 0, new FrameLayout.LayoutParams(-1, -1));
        ui.loadUrl("file:///android_asset/index.html");
    }

    @Override protected void onDestroy() {
        closed = true;
        if (exitDialog != null) exitDialog.dismiss();
        downloads.unobserve(downloadEvents);
        appUpdates.unobserve(appUpdateEvents);
        if (pendingInstaller != null) appUpdates.installReturned("");
        downloads.cancelInspection(null);
        engineTasks.shutdown();
        if (browser != null) {
            root.removeView(browser);
            browser.destroy();
        }
        if (ui != null) {
            root.removeView(ui);
            ui.destroy();
        }
        super.onDestroy();
    }

    @Override protected void onStart() {
        super.onStart();
        if (closeSettingsOnStart) {
            closeSettingsOnStart = false;
            emit(obj("type", "closeSettings"));
        }
        downloads.setVisible(true);
    }

    @Override protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) {
            closeSettingsOnStart = settingsRequest == 0;
            downloads.setVisible(false);
        }
    }

    @Override public void onBackPressed() {
        if (ui == null) {
            confirmExit();
            return;
        }
        ui.evaluateJavascript("!!(window.fastDismissDialog && window.fastDismissDialog())", dismissed -> {
            if (!closed && !isFinishing() && !"true".equals(dismissed)) confirmExit();
        });
    }

    private void confirmExit() {
        if (!downloads.hasJob() || downloads.cancelling()) {
            super.onBackPressed();
            return;
        }
        if (exitDialog != null && exitDialog.isShowing()) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle(localeText.text("exit.title"))
            .setMessage(localeText.text("exit.warning"))
            .setNegativeButton(localeText.text("exit.keepOpen"), null)
            .setPositiveButton(localeText.text("exit.cancelDownloads"), (dialog, button) -> {
                downloads.cancelAll();
                finish();
            });
        if (downloads.background()) {
            builder.setNeutralButton(localeText.text("exit.background"), (dialog, button) -> moveTaskToBack(true));
        }
        exitDialog = builder.show();
    }

    private void toggleBackground(boolean enabled) {
        if (enabled && Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            settingsRequest = ENABLE_NOTIFICATIONS;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, ENABLE_NOTIFICATIONS);
        } else {
            downloads.setBackground(enabled);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == ENABLE_NOTIFICATIONS) {
            settingsRequest = 0;
            downloads.setBackground(true);
        }
    }

    private void showBackgroundStatus(String text) {
        emit(obj("type", "background", "value", settings(), "message", text));
    }

    private void openFile(String id) {
        Uri file = downloads.fileFor(id);
        try {
            String type = file == null ? null : getContentResolver().getType(file);
            if (type == null) {
                downloads.forgetFile(id);
                throw new IOException("The saved file is no longer available.");
            }
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(file, type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException error) {
            showFileError("No installed app can open this file.");
        } catch (IOException | SecurityException error) {
            showFileError(message(error));
        }
    }

    private void openDownloadFolder() {
        String selected = folder();
        Uri location;
        if (selected.isEmpty()) {
            location = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents",
                "primary:" + android.os.Environment.DIRECTORY_DOWNLOADS + "/FAST Video Downloader");
        } else {
            Uri tree = Uri.parse(selected);
            location = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        }
        try {
            Intent open = new Intent(Intent.ACTION_VIEW).setDataAndType(location, DocumentsContract.Document.MIME_TYPE_DIR);
            if (!selected.isEmpty()) open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(open);
        } catch (ActivityNotFoundException | SecurityException error) {
            try { startActivity(new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)); }
            catch (ActivityNotFoundException | SecurityException unavailable) {
                showFileError("No installed app can open the download folder.");
            }
        }
    }

    private void showFileError(String text) {
        new AlertDialog.Builder(this).setMessage(localeText.message(text)).setPositiveButton(localeText.text("dialog.ok"), null).show();
    }

    private String readAsset(String name) throws IOException {
        try (var input = getAssets().open(name)) {
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new String(output.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void startUp() {
        emit(obj("type", "startup", "progress", 55, "message", "Preparing the download engine…"));
        String failure = null;
        try {
            blockedDomains = Arrays.asList(readAsset("domains.txt").trim().split("\\R"));
            browserMedia = readAsset("browser-media.js");
            downloads.initEngine(() -> emit(obj("type", "startup", "progress", 80,
                "message", "Preparing media tools…")));
        } catch (Exception error) {
            downloads.diagnosticFailure("Engine setup failed", error);
            failure = "Setup could not finish. Try a download again to retry the engine.";
        }
        emit(obj("type", "startup", "done", true, "message", failure));
        checkEngineUpdate();
    }

    private void checkEngineUpdate() {
        try {
            JSONObject latest = AppUpdates.latestRelease("yt-dlp/yt-dlp");
            engineAvailable = AppUpdates.newerVersion(latest.optString("tag_name"), BundledYtDlp.installedVersion(this));
            if (engineAvailable) engineStatus("available", "");
        } catch (Exception error) {
            downloads.diagnosticFailure("Download engine update check failed", error);
        }
    }

    private void engineStatus(String state, String message) {
        emit(obj("type", "engineUpdate", "state", state, "message", message));
    }

    private void updateEngine() {
        if (closed || !engineAvailable || downloads.updating) return;
        if (downloads.hasJob() || downloads.hasInspection() || appUpdates.installing()) {
            engineStatus("available", "error.busy");
            return;
        }
        downloads.updating = true;
        engineStatus("downloading", "");
        engineTasks.execute(() -> {
            try {
                downloads.initEngine(null);
                downloads.engine.updateYoutubeDL(getApplicationContext(), YoutubeDL.UpdateChannel._STABLE);
                engineAvailable = false;
                engineStatus("updated", "");
            } catch (Exception error) {
                downloads.diagnosticFailure("Engine update failed", error);
                engineStatus("available", "engine.failed");
            } finally {
                downloads.updateFinished();
            }
        });
    }

    private void installAppUpdate() {
        if (downloads.hasJob() || downloads.updating) return;
        appUpdates.prepareInstall(file -> runOnUiThread(() -> launchAppInstaller(file)));
    }

    private void launchAppInstaller(File file) {
        if (closed || isFinishing()) {
            appUpdates.installReturned("");
            return;
        }
        if (downloads.hasJob()) {
            appUpdates.installReturned("update.waitForMedia");
            return;
        }
        pendingInstaller = file;
        try {
            if (!getPackageManager().canRequestPackageInstalls()) {
                startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())), ALLOW_APP_UPDATE);
                return;
            }
            Uri content = FileProvider.getUriForFile(this, getPackageName() + ".updates", file);
            Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE).setData(content)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, INSTALL_APP_UPDATE);
        } catch (RuntimeException error) {
            pendingInstaller = null;
            downloads.diagnosticFailure("App installer could not start", error);
            appUpdates.installReturned("update.installFailed");
        }
    }

    private void emit(JSONObject event) {
        runOnUiThread(() -> {
            if (!closed && ui != null) ui.evaluateJavascript("window.fastEvent && window.fastEvent(" + event + ")", null);
        });
    }

    private void page(String url, String message) {
        emit(obj("type", "page", "url", url, "message", message));
    }

    private boolean block() { return prefs.getBoolean("block", true); }
    private String folder() { return prefs.getString("folder", ""); }

    private JSONObject settings() {
        return obj("theme", prefs.getString("theme", "system"), "block", block(),
            "folder", prefs.getString("folderLabel", "Downloads / FAST Video Downloader"),
            "background", downloads.background(), "language", localeText.language());
    }

    private static boolean isWeb(Uri uri) {
        return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
            && uri.getHost() != null && !uri.getHost().isEmpty() && uri.getUserInfo() == null;
    }

    private boolean denied(Uri uri) {
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        for (String domain : blockedDomains) {
            if (host.equals(domain) || host.endsWith("." + domain)) return true;
        }
        return false;
    }

    private String checked(String value) {
        Uri uri = Uri.parse(value);
        if (!isWeb(uri)) throw new IllegalArgumentException("Enter a valid HTTP or HTTPS URL.");
        if (block() && denied(uri)) throw new IllegalArgumentException("Blocked by the adult-content setting.");
        return uri.toString();
    }

    private Uri safeSearch(Uri uri) {
        if (!block() || !isWeb(uri) || !"/search".equals(uri.getPath())
            || !Arrays.asList("google.com", "www.google.com").contains(uri.getHost().toLowerCase(Locale.ROOT))
            || "active".equals(uri.getQueryParameter("safe")) && uri.getQueryParameters("safe").size() == 1) return uri;
        Uri.Builder result = uri.buildUpon().clearQuery();
        for (String key : uri.getQueryParameterNames()) {
            if (!"safe".equals(key)) {
                for (String value : uri.getQueryParameters(key)) result.appendQueryParameter(key, value);
            }
        }
        return result.appendQueryParameter("safe", "active").build();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void openBrowser() {
        if (browser != null) return;
        browser = new WebView(this);
        browser.getSettings().setJavaScriptEnabled(true);
        browser.getSettings().setDomStorageEnabled(true);
        browser.getSettings().setAllowFileAccess(false);
        browser.getSettings().setAllowContentAccess(false);
        if (browserMedia != null && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(browser, browserMedia, Collections.singleton("*"));
            documentStartScript = true;
        }
        browser.setVisibility(View.GONE);
        browser.setDownloadListener((url, agent, disposition, mime, length) ->
            page(null, "Use page link to download media through FAST."));
        browser.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (!isWeb(uri) || block() && denied(uri)) {
                    if (request.isForMainFrame()) page(null, isWeb(uri)
                        ? "Blocked by the adult-content setting." : "Only HTTP and HTTPS pages are supported.");
                    return true;
                }
                Uri safe = safeSearch(uri);
                if (request.isForMainFrame() && !safe.equals(uri)) {
                    view.loadUrl(safe.toString());
                    return true;
                }
                return false;
            }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (block() && denied(request.getUrl())) {
                    if (request.isForMainFrame()) page(null, "Blocked by the adult-content setting.");
                    return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
                }
                return null;
            }
            @Override public void onPageStarted(WebView view, String url, android.graphics.Bitmap icon) {
                if (isWeb(Uri.parse(url))) emit(obj("type", "page", "loading", true));
            }
            @Override public void doUpdateVisitedHistory(WebView view, String url, boolean reload) {
                if (isWeb(Uri.parse(url))) page(url, null);
            }
            @Override public void onPageFinished(WebView view, String url) {
                if (!browsingActive) applyBrowserMedia();
            }
            @Override public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                if (request.isForMainFrame()) page(null, "Could not open this page.");
            }
        });
        root.addView(browser, new FrameLayout.LayoutParams(1, 1));
        browser.loadUrl(HOME);
    }

    private void applyBrowserMedia() {
        if (browserMedia == null) return;
        String command = "window.__fastSetBrowserActive && window.__fastSetBrowserActive(" + browsingActive + ");";
        browser.evaluateJavascript(documentStartScript ? command : browserMedia + "\n" + command, null);
    }

    private void setBrowsingActive(boolean active) {
        if (browsingActive == active) return;
        browsingActive = active;
        if (active) openBrowser();
        if (browser == null) return;
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) WebViewCompat.setAudioMuted(browser, !active);
        if (active) browser.onResume();
        applyBrowserMedia();
        if (!active) browser.onPause();
    }

    private void browserBounds(JSONObject data) {
        if (browser == null) return;
        if (!data.optBoolean("visible")) {
            browser.setVisibility(View.GONE);
            return;
        }
        FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(
            Math.max(1, dp(data.optInt("width"))),
            Math.max(1, dp(data.optInt("height"))));
        bounds.leftMargin = dp(data.optInt("x"));
        bounds.topMargin = dp(data.optInt("y"));
        browser.setLayoutParams(bounds);
        browser.setVisibility(View.VISIBLE);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ALLOW_APP_UPDATE) {
            File installer = pendingInstaller;
            if (installer != null && getPackageManager().canRequestPackageInstalls()) launchAppInstaller(installer);
            else {
                pendingInstaller = null;
                appUpdates.installReturned("update.androidPrompt");
            }
            return;
        }
        if (request == INSTALL_APP_UPDATE) {
            pendingInstaller = null;
            appUpdates.installReturned("");
            return;
        }
        if (request != CHOOSE_FOLDER) return;
        settingsRequest = 0;
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri));
        try {
            int flags = data.getFlags();
            if ((flags & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == 0) throw new SecurityException("The selected folder is read-only.");
            if ((flags & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0) {
                getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } else {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            }
            String label = DocumentsContract.getTreeDocumentId(uri);
            try (var cursor = getContentResolver().query(doc, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) label = cursor.getString(0);
            }
            prefs.edit().putString("folder", uri.toString()).putString("folderLabel", label).apply();
            emit(obj("type", "settings", "value", settings()));
        } catch (Exception error) {
            showFileError(message(error));
        }
    }

    private final class Bridge {
        @JavascriptInterface public String call(String action, String json) {
            try {
                JSONObject data = new JSONObject(json);
                switch (action) {
                    case "startup":
                        engineTasks.execute(MainActivity.this::startUp);
                        appUpdates.check();
                        runOnUiThread(downloads::publishDownloads);
                        return obj("settings", settings(), "pending", true, "locales", localeText.catalog(),
                            "version", appUpdates.version(), "appUpdate", appUpdates.snapshot()).toString();
                    case "defaultFolder":
                        prefs.edit().remove("folder").remove("folderLabel").apply();
                        return settings().toString();
                    case "save": {
                        String theme = data.optString("theme");
                        boolean prior = block();
                        prefs.edit().putBoolean("block", data.optBoolean("block"))
                            .putString("theme", Arrays.asList("light", "dark").contains(theme) ? theme : "system")
                            .putString("language", localeText.supported(data.optString("language", "en"))).apply();
                        if (block() && !prior) runOnUiThread(() -> {
                            if (browser != null && browser.getUrl() != null) {
                                Uri uri = Uri.parse(browser.getUrl());
                                browser.loadUrl(denied(uri) ? HOME : safeSearch(uri).toString());
                            }
                        });
                        return settings().toString();
                    }
                    case "choose": runOnUiThread(() -> {
                        settingsRequest = CHOOSE_FOLDER;
                        try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                            .addFlags(FOLDER_FLAGS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), CHOOSE_FOLDER); }
                        catch (android.content.ActivityNotFoundException error) {
                            settingsRequest = 0;
                            showFileError("This device has no folder picker.");
                        }
                    }); return settings().toString();
                    case "updateEngine": runOnUiThread(MainActivity.this::updateEngine); break;
                    case "snoozeUpdate": appUpdates.snooze(); break;
                    case "downloadAppUpdate": appUpdates.download(); break;
                    case "installAppUpdate": runOnUiThread(MainActivity.this::installAppUpdate); break;
                    case "openFile": runOnUiThread(() -> openFile(data.optString("id"))); break;
                    case "openFolder": runOnUiThread(MainActivity.this::openDownloadFolder); break;
                    case "clearHistory": runOnUiThread(downloads::clearHistory); break;
                    case "background":
                        runOnUiThread(() -> toggleBackground(data.optBoolean("enabled")));
                        return obj("pending", true).toString();
                    case "copyLog": {
                        String text = data.optString("text", "");
                        if (text.length() > 160000) throw new IllegalArgumentException("Invalid log text.");
                        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                        if (clipboard == null) throw new IllegalStateException("Clipboard unavailable.");
                        runOnUiThread(() -> clipboard.setPrimaryClip(ClipData.newPlainText("Download log", text)));
                        break;
                    }
                    case "browseActive": runOnUiThread(() -> setBrowsingActive(data.optBoolean("active"))); break;
                    case "bounds": runOnUiThread(() -> browserBounds(data)); break;
                    case "go": {
                        String url = safeSearch(Uri.parse(checked(data.optString("url")))).toString();
                        runOnUiThread(() -> { openBrowser(); browser.loadUrl(url); });
                        break;
                    }
                    case "back": runOnUiThread(() -> { if (browser != null && browser.canGoBack()) browser.goBack(); }); break;
                    case "forward": runOnUiThread(() -> { if (browser != null && browser.canGoForward()) browser.goForward(); }); break;
                    case "inspect": {
                        String url = checked(data.optString("url"));
                        int token = data.optInt("token");
                        boolean restrict = block();
                        runOnUiThread(() -> downloads.inspect(url, token, restrict, data.optBoolean("refresh")));
                        break;
                    }
                    case "cancelInspect": runOnUiThread(() -> downloads.cancelInspection(data.optInt("token"))); break;
                    case "start": {
                        String url = checked(data.optString("url"));
                        String destination = folder();
                        boolean restrict = block();
                        runOnUiThread(() -> {
                            if (appUpdates.installing()) {
                                emit(obj("type", "notice", "message", "Wait until the current media operation finishes."));
                                return;
                            }
                            try { downloads.start(data, url, destination, restrict); }
                            catch (Exception error) {
                                downloads.diagnosticFailure("Could not start download", error);
                                emit(obj("type", "notice", "message", message(error)));
                            }
                        });
                        break;
                    }
                    case "pause": runOnUiThread(() -> downloads.pause(data.optString("id"))); break;
                    case "resume": runOnUiThread(() -> downloads.resume(data.optString("id"))); break;
                    case "cancel": runOnUiThread(() -> downloads.cancel(data.optString("id"))); break;
                    default: throw new IllegalArgumentException("Unknown action.");
                }
                return obj("ok", true).toString();
            } catch (Exception error) { return obj("error", message(error)).toString(); }
        }
    }
}
