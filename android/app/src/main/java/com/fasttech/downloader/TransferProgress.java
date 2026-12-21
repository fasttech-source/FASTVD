package com.fasttech.downloader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

final class TransferProgress {
    private static final String FORMAT_FIELDS = "format_id,filesize,filesize_approx,tbr,abr,vbr";
    static final String PLAN_TEMPLATE = "before_dl:FAST_PLAN:"
        + "[%(.{id,title,ext,height,playlist_index,playlist_autonumber,n_entries,playlist_count,duration," + FORMAT_FIELDS
        + "})j,%(requested_formats.:.{" + FORMAT_FIELDS + "}|null)j]";
    static final String PROGRESS_TEMPLATE = "download:FAST_PROGRESS:[%(info.{format_id})j,"
        + "%(progress.{_percent,eta,speed,downloaded_bytes,total_bytes,total_bytes_estimate,fragment_index,fragment_count,status})j]";
    static final String FILE_TEMPLATE = "after_move:FAST_FILE:%(filepath)j";

    record Snapshot(double percent, boolean indeterminate, double downloadedBytes, double totalBytes,
                    boolean sizeEstimated, int playlistItem, int playlistCount, double speed, double seconds) {}

    private static final class Track {
        final String id;
        double bytes, total, estimate;

        Track(String id) { this.id = id; }
    }

    private final boolean playlist;
    private List<Track> tracks = new ArrayList<>();
    private String entryKey = "";
    private int playlistItem, playlistCount;
    private double percent, speed;
    private double eta = Double.NaN;

    TransferProgress(boolean playlist) { this.playlist = playlist; }

    void resetSpeed() {
        speed = 0;
        eta = Double.NaN;
    }

    private static double positive(double value) { return Double.isFinite(value) && value > 0 ? value : 0; }

    private Track find(String id) {
        for (Track track : tracks) if (track.id.equals(id)) return track;
        return null;
    }

    void plan(JSONObject entry, JSONArray formats) {
        playlistItem = playlist ? entry.optInt("playlist_autonumber", entry.optInt("playlist_index")) : 0;
        playlistCount = playlistItem > 0 ? entry.optInt("n_entries", entry.optInt("playlist_count")) : 0;
        String key = playlistItem + ":" + entry.optString("id", entry.optString("title"));
        if (!key.equals(entryKey)) {
            entryKey = key;
            percent = 0;
            resetSpeed();
            tracks.clear();
        }
        List<Track> selected = new ArrayList<>();
        if (formats != null) {
            for (int i = 0; i < formats.length(); i++) {
                JSONObject format = formats.optJSONObject(i);
                if (format != null) selected.add(plannedTrack(entry, format));
            }
        }
        if (selected.isEmpty()) selected.add(plannedTrack(entry, entry));
        tracks = selected;
    }

    private Track plannedTrack(JSONObject entry, JSONObject format) {
        String id = format.optString("format_id");
        Track track = find(id);
        if (track == null) track = new Track(id);
        if (track.total == 0) track.total = positive(format.optDouble("filesize"));
        if (track.estimate == 0) {
            track.estimate = positive(format.optDouble("filesize_approx"));
            if (track.estimate == 0) {
                double bitrate = positive(format.optDouble("tbr"));
                if (bitrate == 0) bitrate = positive(format.optDouble("abr")) + positive(format.optDouble("vbr"));
                track.estimate = positive(entry.optDouble("duration")) * bitrate * 125;
            }
        }
        return track;
    }

    Snapshot update(JSONObject format, JSONObject progress) {
        String id = format.optString("format_id");
        Track track = find(id);
        if (track == null) {
            // Some downloaders give progress for the merged format ID.
            track = tracks.size() == 1 ? tracks.get(0) : new Track(id);
            tracks.clear();
            tracks.add(track);
        }
        boolean finished = "finished".equals(progress.optString("status"));
        double size = positive(progress.optDouble("total_bytes"));
        double bytes = positive(progress.optDouble("downloaded_bytes"));
        if (bytes == 0 && finished) bytes = size;
        track.bytes = Math.max(track.bytes, bytes);
        if (finished && track.bytes > 0) track.total = bytes > 0 ? bytes : track.bytes;
        else if (size > 0) track.total = size;
        double estimate = positive(progress.optDouble("total_bytes_estimate"));
        if (estimate > 0) track.estimate = estimate;
        else if (track.estimate == 0) {
            double fraction = positive(progress.optDouble("_percent")) / 100;
            if (fraction == 0) fraction = positive(progress.optDouble("fragment_index") / progress.optDouble("fragment_count"));
            if (fraction > 0) track.estimate = bytes / fraction;
        }
        double rate = positive(progress.optDouble("speed"));
        if (rate > 0) speed = rate;
        eta = tracks.size() == 1 ? progress.optDouble("eta") : Double.NaN;
        return snapshot();
    }

    Snapshot snapshot() {
        double downloaded = 0;
        double total = 0;
        boolean known = !tracks.isEmpty();
        boolean estimated = false;
        for (Track track : tracks) {
            downloaded += track.bytes;
            double size = track.total > 0 ? track.total : track.estimate > track.bytes ? track.estimate : 0;
            known &= size > 0;
            estimated |= track.total == 0 && size > 0;
            total += Math.max(size, track.bytes);
        }
        if (known) percent = Math.max(percent, Math.min(99.9, 100 * downloaded / total));
        double seconds = known && speed > 0 ? (total - downloaded) / speed : eta;
        return new Snapshot(percent, !known && percent == 0, downloaded, known ? total : 0,
            known && estimated, playlistItem, playlistCount, speed, seconds);
    }
}
