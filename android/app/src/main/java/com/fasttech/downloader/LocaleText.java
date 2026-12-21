package com.fasttech.downloader;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

final class LocaleText {
    private static JSONObject catalog;
    private final Context context;

    LocaleText(Context context) {
        this.context = context;
    }

    JSONObject catalog() {
        synchronized (LocaleText.class) {
            if (catalog != null) return catalog;
            try (InputStream input = context.getAssets().open("locales.json")) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) output.write(buffer, 0, count);
                catalog = new JSONObject(output.toString(StandardCharsets.UTF_8.name()));
            } catch (Exception error) {
                throw new IllegalStateException("The translation catalog could not be loaded", error);
            }
            return catalog;
        }
    }

    String supported(String value) {
        return catalog().optJSONObject("messages").has(value) ? value : "en";
    }

    String language() {
        return supported(context.getSharedPreferences("fast", Context.MODE_PRIVATE).getString("language", "en"));
    }

    String text(String key, Object... values) {
        JSONObject messages = catalog().optJSONObject("messages");
        String result = messages.optJSONObject(language()).optString(key, messages.optJSONObject("en").optString(key, key));
        for (int i = 0; i < values.length; i += 2) {
            result = result.replace("{" + values[i] + "}", String.valueOf(values[i + 1]));
        }
        return result;
    }

    String message(String message) {
        String key = catalog().optJSONObject("aliases").optString(message);
        if (!key.isEmpty()) return text(key);
        if (catalog().optJSONObject("messages").optJSONObject("en").has(message)) return text(message);
        return "en".equals(language()) ? message : text("error.mediaOperation");
    }
}
