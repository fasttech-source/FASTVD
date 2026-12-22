package com.fasttech.downloader;

import android.content.Context;
import com.yausername.youtubedl_android.YoutubeDL;
import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class BundledYtDlp {
    private static final String RELEASE = "2026.11.23";
    private static final BigInteger BUNDLED_SHA256 =
        new BigInteger("e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256", 16);
    private static final Pattern VERSION = Pattern.compile("__version__ = '([0-9.]+)'");

    private BundledYtDlp() {}

    private static File installedFile(Context context) {
        File directory = new File(context.getNoBackupFilesDir(), YoutubeDL.baseName + "/" + YoutubeDL.ytdlpDirName);
        return new File(directory, YoutubeDL.ytdlpBin);
    }

    static String installedVersion(Context context) {
        return currentVersion(installedFile(context));
    }

    static String installIfOlder(Context context) throws IOException {
        File installed = installedFile(context);
        File directory = installed.getParentFile();
        String version = currentVersion(installed);
        if (version != null && (!RELEASE.equals(version) || hasBundledDigest(installed))) return version;

        Files.createDirectories(directory.toPath());
        File staged = File.createTempFile("yt-dlp-", ".tmp", directory);
        try {
            MessageDigest digest = sha256();
            try (DigestInputStream source = new DigestInputStream(
                context.getResources().openRawResource(R.raw.ytdlp), digest)) {
                Files.copy(source, staged.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            if (!BUNDLED_SHA256.equals(new BigInteger(1, digest.digest()))) {
                throw new IOException("The bundled download engine failed its SHA-256 checksum.");
            }
            Files.move(staged.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return RELEASE;
        } finally {
            Files.deleteIfExists(staged.toPath());
        }
    }

    private static File partial(Context context, AppUpdates.Asset asset) {
        return new File(installedFile(context).getParentFile(), "yt-dlp-" + asset.digest() + ".part");
    }

    static boolean hasPartial(Context context, AppUpdates.Asset asset) {
        return partial(context, asset).isFile();
    }

    static void update(Context context, AppUpdates.Asset asset, AppUpdates.Progress progress, Runnable installing)
        throws Exception {
        File installed = installedFile(context);
        File directory = installed.getParentFile();
        Files.createDirectories(directory.toPath());
        File staged = partial(context, asset);
        AppUpdates.downloadAsset(asset, staged, progress);
        installing.run();
        if (!asset.version().equals(currentVersion(staged))) {
            Files.deleteIfExists(staged.toPath());
            throw new IOException("The downloaded engine version does not match the release.");
        }
        Files.move(staged.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static String currentVersion(File file) {
        if (!file.isFile()) return null;
        try (BufferedInputStream input = new BufferedInputStream(Files.newInputStream(file.toPath()))) {
            input.mark(2);
            if (input.read() == '#' && input.read() == '!') {
                // The official zipapp starts with a shell launcher line before the ZIP.
                int next = input.read();
                for (int count = 1; count < 256 && next != -1 && next != '\n'; count++) {
                    next = input.read();
                }
                if (next != '\n') return null;
            } else {
                input.reset();
            }
            try (ZipInputStream archive = new ZipInputStream(input)) {
                for (ZipEntry entry; (entry = archive.getNextEntry()) != null; ) {
                    if (!"yt_dlp/version.py".equals(entry.getName())) continue;
                    BufferedReader reader = new BufferedReader(new InputStreamReader(archive, StandardCharsets.UTF_8));
                    for (String line; (line = reader.readLine()) != null; ) {
                        Matcher match = VERSION.matcher(line);
                        if (match.matches() && atLeastBundledVersion(match.group(1))) return match.group(1);
                    }
                    return null;
                }
            }
        } catch (IOException | NumberFormatException ignored) {
            // Replace an incomplete or unreadable engine with the bundled copy.
        }
        return null;
    }

    private static boolean hasBundledDigest(File file) throws IOException {
        MessageDigest digest = sha256();
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[16384];
            for (int count; (count = input.read(buffer)) != -1; ) digest.update(buffer, 0, count);
        }
        return BUNDLED_SHA256.equals(new BigInteger(1, digest.digest()));
    }

    private static MessageDigest sha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IOException("Could not initialize the download engine checksum.", error);
        }
    }

    private static boolean atLeastBundledVersion(String version) {
        String[] installed = version.split("\\.");
        String[] bundled = RELEASE.split("\\.");
        if (installed.length < bundled.length) return false;
        for (int index = 0; index < bundled.length; index++) {
            int comparison = Integer.compare(Integer.parseInt(installed[index]), Integer.parseInt(bundled[index]));
            if (comparison != 0) return comparison > 0;
        }
        return true;
    }
}
