'use strict';

const formatFields = 'format_id,filesize,filesize_approx,tbr,abr,vbr';
const entryFields = `id,title,ext,height,playlist_index,playlist_autonumber,n_entries,playlist_count,duration,${formatFields}`;
const planTemplate = `before_dl:FAST_PLAN:[%(.{${entryFields}})j,%(requested_formats.:.{${formatFields}}|null)j]`;
const progressTemplate = 'download:FAST_PROGRESS:[%(info.{format_id})j,'
  + '%(progress.{_percent,eta,speed,downloaded_bytes,total_bytes,total_bytes_estimate,fragment_index,fragment_count,status})j]';
const fileTemplate = 'after_move:FAST_FILE:%(filepath)j';
const positive = value => Number.isFinite(value) && value > 0 ? value : 0;

class TransferProgress {
  constructor(playlist) {
    this.playlist = playlist;
    this.percent = 0;
    this.speed = 0;
    this.tracks = [];
  }

  plan(entry, formats) {
    this.playlistItem = this.playlist ? entry.playlist_autonumber || entry.playlist_index : undefined;
    this.playlistCount = this.playlistItem ? entry.n_entries || entry.playlist_count : undefined;
    const key = `${this.playlistItem || 0}:${entry.id || entry.title || ''}`;
    if (key !== this.entryKey) {
      this.entryKey = key;
      this.percent = 0;
      this.speed = 0;
      this.eta = undefined;
      this.tracks = [];
    }
    const selected = formats?.length ? formats : [entry];
    this.tracks = selected.map(format => {
      const track = this.tracks.find(value => value.id === format.format_id)
        || {id: format.format_id, bytes: 0, total: 0, estimate: 0};
      track.total ||= positive(format.filesize);
      track.estimate ||= positive(format.filesize_approx) || positive(entry.duration)
        * (positive(format.tbr) || positive(format.abr) + positive(format.vbr)) * 125;
      return track;
    });
  }

  update(format, progress) {
    let track = this.tracks.find(value => value.id === format.format_id);
    if (!track) {
      // A downloader that reports a combined stream uses the whole format ID.
      track = this.tracks.length === 1 ? this.tracks[0] : {id: format.format_id, bytes: 0, total: 0, estimate: 0};
      this.tracks = [track];
    }
    const finished = progress.status === 'finished';
    const size = positive(progress.total_bytes);
    const bytes = positive(progress.downloaded_bytes) || (finished ? size : 0);
    track.bytes = Math.max(track.bytes, bytes);
    track.total = (finished && (bytes || track.bytes)) || size || track.total;
    const fraction = positive(progress._percent) / 100 || positive(progress.fragment_index / progress.fragment_count);
    track.estimate = positive(progress.total_bytes_estimate) || track.estimate || (fraction > 0 ? bytes / fraction : 0);
    this.speed = positive(progress.speed) || this.speed;
    this.eta = this.tracks.length === 1 && Number.isFinite(progress.eta) && progress.eta >= 0 ? progress.eta : undefined;
    return this.snapshot();
  }

  snapshot() {
    let downloadedBytes = 0;
    let totalBytes = 0;
    let totalKnown = this.tracks.length > 0;
    let sizeEstimated = false;
    for (const track of this.tracks) {
      downloadedBytes += track.bytes;
      const size = track.total || (track.estimate > track.bytes ? track.estimate : 0);
      totalKnown &&= size > 0;
      sizeEstimated ||= !track.total && size > 0;
      totalBytes += Math.max(size, track.bytes);
    }
    if (totalKnown) this.percent = Math.max(this.percent, Math.min(99.9, 100 * downloadedBytes / totalBytes));
    return {progress: this.percent, indeterminate: !totalKnown && this.percent === 0,
      downloadedBytes, totalBytes: totalKnown ? totalBytes : undefined, sizeEstimated: totalKnown && sizeEstimated,
      playlistItem: this.playlistItem, playlistCount: this.playlistCount, bytesPerSecond: this.speed,
      remainingSeconds: totalKnown && this.speed > 0 ? (totalBytes - downloadedBytes) / this.speed : this.eta};
  }
}

module.exports = {TransferProgress, planTemplate, progressTemplate, fileTemplate};
