'use strict';

const $ = id => document.getElementById(id);
const systemTheme = matchMedia('(prefers-color-scheme: dark)');
const defaultQualities = ['2160p', '1440p', '1080p', '720p', '580p', '480p', '360p', '240p'];
let settings = {theme: 'system', block: true, folder: '', language: 'en', logs: false};
let catalog;
let language = 'en';
let appVersion = '2.0.3';
let sizeFormat = new Intl.NumberFormat(language, {maximumFractionDigits: 2});
let percentFormat = new Intl.NumberFormat(language, {style: 'percent'});
let pluralRules = new Intl.PluralRules(language);
let mode = 'link';
let startingDownload = false;
let page = 'https://www.google.com/';
let pageLoading = false;
let statusMessage = '';
let browserMessage = '';
let downloadNoticeText = '';
let backgroundMessage = '';
let appUpdate = {state: 'idle'};
let engineUpdate = {state: 'idle'};
let updateNoticeTimer;
const completionNoticeDuration = 5000;
let showInstalledSize = false;
let installedSize;
let cancelId;
const downloadRows = new Map();
let qualityToken = 0;
let inspection;
let debounce;
const slowQualityCheckDelay = 15000;
const logClock = new Intl.DateTimeFormat(undefined, {hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false});
const logLines = [];
let lastLogLine;
let logRenderPending = false;

function t(key, values = {}, fallback = '') {
  const text = catalog?.messages?.[language]?.[key] ?? catalog?.messages?.en?.[key] ?? fallback;
  return text.replace(/\{(\w+)\}/g, (token, name) => values[name] ?? token);
}

function displayMessage(message = '') {
  if (!message) return '';
  const id = catalog?.aliases?.[message] ?? message;
  return t(id, {}, language === 'en' ? message : t('error.mediaOperation', {}, message));
}

function translateNodes(root) {
  for (const element of root.querySelectorAll('[data-i18n]')) {
    element.textContent = t(element.dataset.i18n, {}, element.textContent);
  }
  for (const [attribute, marker] of [['aria-label', 'aria'], ['title', 'title'], ['placeholder', 'placeholder']]) {
    const name = 'data-' + marker + '-i18n';
    for (const element of root.querySelectorAll('[' + name + ']')) {
      element.setAttribute(attribute, t(element.getAttribute(name), {}, element.getAttribute(attribute) || ''));
    }
  }
}

function applyLanguage(value) {
  if (!catalog) return;
  language = Object.hasOwn(catalog.messages, value) ? value : 'en';
  document.documentElement.lang = language;
  document.documentElement.dir = ['fa-AF', 'ps-AF'].includes(language) ? 'rtl' : 'ltr';
  sizeFormat = new Intl.NumberFormat(language, {maximumFractionDigits: 2});
  percentFormat = new Intl.NumberFormat(language, {style: 'percent'});
  pluralRules = new Intl.PluralRules(language);
  translateNodes(document);
  const footer = $('versionFooter');
  const brand = footer.querySelector('bdi');
  const [beforeBrand, afterBrand = ''] = t('app.footer', {version: appVersion}).split('FAST Technologies©');
  footer.replaceChildren(beforeBrand, brand, afterBrand);
  const values = Array.from($('quality').options, option => option.value).filter(value => value !== 'Auto');
  fillQualities(values);
  for (const row of downloadRows.values()) renderDownload(row.download);
  renderStatus();
  browserStatus(browserMessage);
  downloadNotice(downloadNoticeText);
  $('backgroundStatus').textContent = displayMessage(backgroundMessage);
  renderInstalledSize();
  renderUpdates();
  if ($('updateDialog').open) renderUpdateDetails();
}

function appendLog(message) {
  if (settings.logs !== true || typeof message !== 'string' || !message.trim()) return;
  const sanitized = message
    .replace(/https?:\/\/[^\s<>"']+/gi, value => {
      try { return new URL(value).origin; } catch { return '[URL]'; }
    })
    .replace(/(\b[A-Z]:[\\/]Users[\\/])[^\\/\r\n"']+/gi, '$1[user]')
    .replace(/(\/(?:home|Users)\/)[^/\s"']+/g, '$1[user]')
    .replace(/\b(Authorization|Cookie|Set-Cookie)\s*:[^\r\n]*/gi, '$1: [hidden]')
    .replace(/\u001b\[[0-9;]*[A-Za-z]/g, '');
  const time = logClock.format(new Date());
  for (const rawLine of sanitized.split(/\r?\n/)) {
    const line = rawLine.trim().slice(0, 800);
    if (!line || line === lastLogLine) continue;
    logLines.push('[' + time + '] ' + line);
    lastLogLine = line;
  }
  if (logLines.length > 180) logLines.splice(0, logLines.length - 180);
  if ($('preferences').open && !logRenderPending) {
    logRenderPending = true;
    requestAnimationFrame(() => {
      logRenderPending = false;
      renderDownloadLog();
    });
  }
}

function renderDownloadLog() {
  const field = $('downloadLog');
  const atBottom = field.scrollHeight - field.clientHeight - field.scrollTop < 8;
  const scroll = field.scrollTop;
  const {selectionStart, selectionEnd} = field;
  field.value = logLines.join('\n');
  if (document.activeElement === field) field.setSelectionRange(selectionStart, selectionEnd);
  field.scrollTop = atBottom ? field.scrollHeight : scroll;
  $('copyLog').disabled = logLines.length === 0;
  $('clearLog').disabled = logLines.length === 0;
}

async function call(action, data = {}) {
  try {
    const result = window.fast
      ? await window.fast.call(action, data)
      : JSON.parse(window.FastAndroid.call(action, JSON.stringify(data)));
    if (result?.error) throw new Error(result.error);
    return result;
  } catch (error) {
    if (action === 'inspect') return {error: error.message};
    if (['cancelInspect', 'copyLog', 'installedSize', 'downloadAppUpdate', 'installAppUpdate', 'snoozeUpdate', 'updateEngine'].includes(action)) return null;
    if (['go', 'bounds', 'browseActive', 'back', 'forward'].includes(action)) {
      setPageLoading(false);
      browserStatus(error.message);
    } else {
      appendLog(error.message);
      if (['openFile', 'openFolder', 'clearHistory', 'pause', 'resume', 'cancel'].includes(action)) {
        downloadNotice(error.message);
      } else if ($('preferences').open) alert(displayMessage(error.message));
      else showStatus(error.message);
    }
    return null;
  }
}

function renderStatus() {
  const checking = inspection;
  const message = checking ? t('quality.checking', {}, 'Checking qualities, please wait') : displayMessage(statusMessage);
  $('status').hidden = !message;
  if ($('statusMessage').textContent !== message) $('statusMessage').textContent = message;
  $('checkingDots').textContent = checking ? '.'.repeat(inspection.dots) : '';
}

function showStatus(message) {
  statusMessage = message;
  renderStatus();
}

function duration(seconds) {
  if (!Number.isFinite(seconds) || seconds < 0) return '';
  const total = Math.ceil(seconds);
  const units = [[Math.floor(total / 3600), 'hours'], [Math.floor(total / 60) % 60, 'minutes'], [total % 60, 'seconds']];
  const parts = units.filter(([count]) => count > 0)
    .map(([count, unit]) => t('time.' + unit + '.' + pluralRules.select(count), {count: sizeFormat.format(count)}));
  if (parts.length === 3) return t('time.list.three', {first: parts[0], second: parts[1], third: parts[2]});
  if (parts.length === 2) return t('time.list.two', {first: parts[0], second: parts[1]});
  return parts[0] || t('time.seconds.' + pluralRules.select(0), {count: sizeFormat.format(0)});
}

function formatBytes(bytes) {
  const units = ['byte', 'kilobyte', 'megabyte', 'gigabyte', 'terabyte'];
  const defaults = ['B', 'KB', 'MB', 'GB', 'TB'];
  let unit = 0;
  while (bytes >= 1000 && unit < units.length - 1) {
    bytes /= 1000;
    unit++;
  }
  const value = sizeFormat.format(bytes);
  const label = t('unit.' + units[unit], {}, defaults[unit]);
  return t('format.size', {value, unit: label}, value + ' ' + label);
}

function leftToRight(text) {
  return document.documentElement.dir === 'rtl' ? '\u2066' + text + '\u2069' : text;
}

function downloadSize({downloadedBytes = 0, totalBytes, sizeEstimated, savedBytes, state}) {
  if (state === 'completed') return savedBytes > 0 ? t('format.savedSize', {size: formatBytes(savedBytes)}) : '';
  const downloaded = formatBytes(downloadedBytes);
  if (totalBytes > 0) {
    let total = formatBytes(totalBytes);
    if (sizeEstimated) total = t('format.sizeEstimated', {size: leftToRight(total)});
    return leftToRight(t('format.progressSize', {downloaded, total}));
  }
  return downloadedBytes > 0 ? t('format.progressSizeUnknown', {downloaded: leftToRight(downloaded)}) : '';
}

function downloadMessage(download) {
  const size = downloadSize(download);
  if (download.phase !== 'download') return [displayMessage(download.message), size].filter(Boolean).join(' | ');
  const time = duration(download.remainingSeconds);
  const speed = download.bytesPerSecond > 0
    ? leftToRight(t('format.speed', {size: formatBytes(download.bytesPerSecond)})) : '';
  const details = [time, size].filter(Boolean).join(' ');
  return [details, speed].filter(Boolean).join(' | ');
}

function downloadNotice(message = '') {
  downloadNoticeText = message;
  $('downloadNotice').textContent = displayMessage(message);
  $('downloadNotice').hidden = !message;
}

function shortTitle(title) {
  const words = title.trim().split(/\s+/);
  return words.length > 7 ? words.slice(0, 7).join(' ') + '…' : title;
}

function refreshDownloadActions() {
  $('emptyDownloads').hidden = downloadRows.size > 0;
  $('clearHistory').disabled = !Array.from(downloadRows.values()).some(row => row.state === 'completed');
  renderUpdates();
}

function renderDownload(download) {
  const {id, title, format, quality, state, progress, indeterminate, canOpen} = download;
  let row = downloadRows.get(id);
  const changed = !row || row.state !== state;
  if (!row) {
    const element = $('downloadTemplate').content.firstElementChild.cloneNode(true);
    element.dataset.downloadId = id;
    row = {
      element, name: element.querySelector('.fileName'), details: element.querySelector('.downloadDetails'),
      toggle: element.querySelector('.jobToggle'), cancel: element.querySelector('.jobCancel'),
      open: element.querySelector('.jobOpen'), progress: element.querySelector('progress'),
      percent: element.querySelector('.progressPercent'), status: element.querySelector('.jobStatus'),
    };
    row.toggle.onclick = () => call(row.toggle.dataset.icon === 'pause' ? 'pause' : 'resume', {id});
    row.cancel.onclick = () => {
      cancelId = id;
      $('cancelName').textContent = row.name.textContent;
      $('confirmCancel').returnValue = 'keep';
      $('confirmCancel').showModal();
      browserBounds();
    };
    row.open.onclick = () => call('openFile', {id});
    translateNodes(row.element);
    downloadRows.set(id, row);
    $('downloadRows').prepend(element);
  }
  row.download = download;
  row.state = state;
  row.element.dataset.state = state;
  const displayTitle = title === 'Last saved download' ? t('history.previous', {}, title) : title;
  if (row.name.title !== displayTitle) {
    row.name.title = displayTitle;
    row.name.textContent = shortTitle(displayTitle);
  }
  const item = download.playlistItem > 0 && state !== 'completed'
    ? t(download.playlistCount > 0 ? 'format.playlistCount' : 'format.playlistItem',
      {current: sizeFormat.format(download.playlistItem), total: sizeFormat.format(download.playlistCount)}) : '';
  const displayedFormat = format === 'Video' ? t('format.video', {}, format) : format;
  const displayedQuality = quality === '192 kbps' ? t('format.bitrate', {rate: 192}, quality)
    : quality === 'Auto' ? t('quality.auto', {}, quality) : quality;
  row.details.textContent = [displayedFormat, displayedQuality, download.playlist && t('download.playlistBadge'), item].filter(Boolean).join(' · ');
  if (indeterminate) row.progress.removeAttribute('value');
  else row.progress.value = progress;
  const unknown = indeterminate || progress === 0 && download.downloadedBytes > 0 && !(download.totalBytes > 0);
  row.percent.textContent = unknown ? '—' : progress > 0 && progress < 1
    ? t('format.percentSmall', {percent: percentFormat.format(.01)}, '<1%') : percentFormat.format(Math.floor(progress) / 100);
  const message = downloadMessage(download);
  row.status.textContent = message;
  row.status.hidden = !message;
  const canResume = state === 'paused' || state === 'waiting';
  row.toggle.hidden = !canResume && state !== 'running';
  row.toggle.dataset.icon = canResume ? 'resume' : 'pause';
  row.toggle.title = canResume ? t('download.resume', {}, 'Resume download') : t('download.pause', {}, 'Pause download');
  row.toggle.setAttribute('aria-label', row.toggle.title);
  row.cancel.hidden = !['queued', 'running', 'paused', 'waiting', 'saving'].includes(state);
  row.open.hidden = !canOpen;
  if (changed) {
    refreshDownloadActions();
    if (download.message) appendLog(download.message);
  }
  if (row.cancel.hidden && cancelId === id && $('confirmCancel').open) $('confirmCancel').close('keep');
}

function fillQualities(values) {
  const selected = $('quality').value;
  $('quality').replaceChildren(new Option(t('quality.auto', {}, 'Auto'), 'Auto'), ...values.map(value => {
    const height = /^(\d+)p$/.exec(value)?.[1];
    return new Option(height ? t('format.resolution', {height}, value) : value, value);
  }));
  if (['Auto', ...values].includes(selected)) $('quality').value = selected;
}

function applySettings(value) {
  if (!value) return;
  settings = value;
  if (catalog && language !== (value.language || 'en')) applyLanguage(value.language || 'en');
  $('theme').value = value.theme;
  $('language').value = language;
  $('block').checked = value.block;
  $('folder').textContent = value.folder === 'Downloads / FAST Video Downloader'
    ? t('settings.androidDefaultPath', {}, value.folder) : value.folder;
  $('backgroundOption').hidden = typeof value.background !== 'boolean';
  $('background').checked = value.background === true;
  $('enableLogs').checked = value.logs === true;
  $('logDetails').hidden = value.logs !== true;
  if (value.logs && $('preferences').open) renderDownloadLog();
  document.documentElement.dataset.theme = value.theme === 'system'
    ? (systemTheme.matches ? 'dark' : 'light')
    : value.theme;
}

function renderInstalledSize() {
  $('installedSizeOption').hidden = !showInstalledSize;
  $('installedSize').textContent = installedSize === undefined ? '…'
    : installedSize === null ? '—' : formatBytes(installedSize);
}

function browserStatus(message = '') {
  browserMessage = message;
  $('browserStatus').textContent = displayMessage(message);
  $('browserStatus').hidden = !message;
}

function updateBlocked() {
  return ['downloading', 'installing'].includes(engineUpdate.state) || startingDownload || Array.from(downloadRows.values()).some(row =>
    !['completed', 'cancelled', 'failed'].includes(row.state));
}

function renderUpdateDetails() {
  const release = appUpdate.release;
  if (!release) return;
  $('updateVersion').textContent = t('update.version', {version: release.version});
  $('updateSize').textContent = t('update.size', {size: formatBytes(release.size)});
  $('updateNotes').textContent = release.notes?.[language] || release.notes?.en || t('update.changesUnavailable');
}

function renderUpdateProgress(id, prefix, {state, bytes = 0, total = 0, speed = 0}) {
  const panel = $(id);
  panel.hidden = !['preparing', 'downloading', 'installing'].includes(state);
  if (panel.hidden) return;
  const downloading = state === 'downloading';
  const label = t(prefix + state);
  const phase = panel.querySelector('.updatePhase');
  if (phase.textContent !== label) phase.textContent = label;
  const bar = panel.querySelector('progress');
  const percent = panel.querySelector('.progressPercent');
  const hasTotal = downloading && total > 0;
  if (hasTotal) {
    bar.value = Math.min(100, Math.floor(100 * bytes / total));
    percent.textContent = percentFormat.format(bar.value / 100);
  } else {
    bar.removeAttribute('value');
  }
  percent.hidden = !hasTotal;
  const transfer = panel.querySelector('.updateTransfer');
  transfer.hidden = !downloading;
  if (downloading) {
    transfer.textContent = t(hasTotal ? 'update.progress' : 'update.progressUnknown', {
      downloaded: leftToRight(formatBytes(bytes)), total: leftToRight(formatBytes(total)),
      speed: leftToRight(t('format.speed', {size: formatBytes(speed)})),
    });
  }
}

function renderUpdates() {
  clearTimeout(updateNoticeTimer);
  const now = Date.now();
  const ready = appUpdate.state === 'ready';
  const available = appUpdate.state === 'available';
  const blocked = ready && updateBlocked();
  const appNoticeTime = ready ? (appUpdate.completedAt || 0) + completionNoticeDuration - now : 0;
  const engineNoticeTime = engineUpdate.state === 'updated'
    ? (engineUpdate.completedAt || 0) + completionNoticeDuration - now : 0;
  const expirations = [appNoticeTime, engineNoticeTime].filter(time => time > 0);
  if (expirations.length) updateNoticeTimer = setTimeout(renderUpdates, Math.min(...expirations));

  $('appUpdate').hidden = !(ready || available);
  $('appUpdate').disabled = blocked;
  $('appUpdate').textContent = t(ready ? 'update.restart' : 'update.available');
  renderUpdateProgress('appUpdateProgress', 'update.', appUpdate);
  const engineBusy = ['downloading', 'installing'].includes(engineUpdate.state);
  let appNotice = appUpdate.message || '';
  if (!appNotice && appNoticeTime > 0) appNotice = 'update.downloaded';
  if (!appNotice && blocked) appNotice = engineBusy ? 'error.waitEngine' : 'update.waitForMedia';
  $('appUpdateNotice').hidden = !appNotice;
  $('appUpdateNotice').textContent = t(appNotice);
  $('engineUpdate').hidden = engineUpdate.state !== 'available';
  $('engineUpdate').textContent = t('engine.available');
  renderUpdateProgress('engineUpdateProgress', 'engine.', engineUpdate);
  const engineNotice = engineUpdate.message || (engineNoticeTime > 0 ? 'engine.updated' : '');
  $('engineStatus').hidden = !engineNotice;
  $('engineStatus').textContent = t(engineNotice);
}

function setPageLoading(value) {
  pageLoading = value;
  $('use').disabled = value;
}

function go(url) {
  setPageLoading(true);
  call('go', {url});
}

function receive(event) {
  switch (event.type) {
    case 'startup':
      if (event.done) finishStartup(event.message);
      else {
        $('startupProgress').value = event.progress;
        $('startupStatus').textContent = displayMessage(event.message);
      }
      break;
    case 'download':
      renderDownload(event);
      break;
    case 'downloads':
      for (const download of event.items) renderDownload(download);
      break;
    case 'historyCleared':
      for (const [id, row] of downloadRows) {
        if (row.state !== 'completed') continue;
        row.element.remove();
        downloadRows.delete(id);
      }
      refreshDownloadActions();
      break;
    case 'notice':
      showStatus(event.message);
      appendLog(event.message);
      break;
    case 'diagnostic':
      appendLog(event.message);
      break;
    case 'qualities':
      finishInspection(event.token, event.message, event.values);
      break;
    case 'settings':
      applySettings(event.value);
      break;
    case 'closeSettings':
      if ($('preferences').open) $('preferences').close();
      break;
    case 'background':
      applySettings(event.value);
      $('background').disabled = false;
      backgroundMessage = event.message || '';
      $('backgroundStatus').textContent = displayMessage(backgroundMessage);
      break;
    case 'appUpdate':
      appUpdate = event;
      renderUpdates();
      break;
    case 'engineUpdate':
      engineUpdate = event;
      renderUpdates();
      break;
    case 'page':
      setPageLoading(event.loading === true);
      if (event.url) {
        page = event.url;
        $('address').value = page;
      }
      browserStatus(event.message);
      break;
  }
}

window.fastEvent = receive;
window.fast?.listen(receive);
window.fastDismissDialog = () => {
  if ($('confirmCancel').open) $('confirmCancel').close('keep');
  else if ($('updateDialog').open) $('updateDialog').close('dismiss');
  else if ($('preferences').open) $('preferences').close();
  else return false;
  return true;
};

function browserBounds() {
  if (mode !== 'browse' || $('preferences').open || $('updateDialog').open || $('confirmCancel').open) {
    call('bounds', {visible: false});
    return;
  }
  const rect = $('browserSurface').getBoundingClientRect();
  const y = Math.max(rect.top + 1, $('addressForm').getBoundingClientRect().bottom + 4);
  const bottom = Math.min(rect.bottom - 1, innerHeight);
  call('bounds', {visible: bottom > y, x: Math.ceil(rect.x + 1), y: Math.ceil(y),
    width: Math.max(1, Math.floor(rect.width - 2)), height: Math.max(1, Math.floor(bottom - y))});
}

function switchMode(value) {
  if (mode === value) return;
  mode = value;
  $('download').hidden = value !== 'link';
  $('browse').hidden = value !== 'browse';
  $('linkTab').setAttribute('aria-pressed', value === 'link');
  $('browseTab').setAttribute('aria-pressed', value === 'browse');
  call('browseActive', {active: value === 'browse'});
  browserBounds();
}

function linkIsValid(value) {
  try { return ['http:', 'https:'].includes(new URL(value).protocol); }
  catch { return false; }
}

function syncDownloadForm() {
  const checking = Boolean(inspection || debounce);
  $('format').disabled = checking;
  $('quality').disabled = checking || $('format').value === 'mp3';
  $('start').disabled = checking || startingDownload;
}

function stopInspection(cancel = false) {
  if (!inspection) return;
  const {token, slowTimer, ticker} = inspection;
  inspection = undefined;
  clearTimeout(slowTimer);
  clearInterval(ticker);
  if (cancel) call('cancelInspect', {token});
}

function finishInspection(token, message, values = []) {
  if (inspection?.token !== token) return;
  stopInspection();
  if (values.length) fillQualities(values);
  $('check').disabled = false;
  syncDownloadForm();
  appendLog(message);
  showStatus(message);
}

async function inspect(refresh = false) {
  clearTimeout(debounce);
  debounce = undefined;
  const url = $('url').value.trim();
  if (!linkIsValid(url)) {
    syncDownloadForm();
    showStatus('Enter a valid HTTP or HTTPS link.');
    return;
  }
  stopInspection(true);
  const token = ++qualityToken;
  const slowTimer = setTimeout(() => {
    appendLog('Quality check is still running after 15 seconds.');
  }, slowQualityCheckDelay);
  const ticker = setInterval(() => {
    inspection.dots = inspection.dots % 3 + 1;
    renderStatus();
  }, 450);
  inspection = {token, slowTimer, ticker, dots: 1};
  $('check').disabled = true;
  syncDownloadForm();
  appendLog('Checking qualities for ' + new URL(url).hostname + '.');
  renderStatus();
  const result = await call('inspect', {url, token, refresh});
  if (!result || result.error) {
    finishInspection(token, result?.error || 'Could not check qualities. You can still choose a quality manually.');
  }
}

$('url').addEventListener('input', () => {
  clearTimeout(debounce);
  debounce = undefined;
  stopInspection(true);
  fillQualities(defaultQualities);
  $('check').disabled = true;
  showStatus('');
  if (linkIsValid($('url').value.trim())) debounce = setTimeout(inspect, 500);
  syncDownloadForm();
});
$('check').onclick = () => inspect(true);
$('format').onchange = syncDownloadForm;
$('form').onsubmit = async event => {
  event.preventDefault();
  if (startingDownload || inspection || debounce) return;
  const url = $('url').value.trim();
  if (!linkIsValid(url)) return showStatus('Enter a valid HTTP or HTTPS link.');
  if ($('check').disabled) {
    void inspect();
    return;
  }
  startingDownload = true;
  syncDownloadForm();
  renderUpdates();
  showStatus('');
  const format = catalog?.messages?.en?.[$('format').selectedOptions[0].dataset.i18n] || $('format').value;
  const playlist = $('playlist').checked;
  const quality = $('format').value === 'mp3' ? '192 kbps' : $('quality').value;
  appendLog('Download requested from ' + new URL(url).hostname + ' (' + format + ', ' + quality
    + (playlist ? ', full playlist' : '') + ').');
  try {
    await call('start', {url, format: $('format').value, quality: $('quality').value, playlist});
  } finally {
    startingDownload = false;
    syncDownloadForm();
    renderUpdates();
  }
};
$('confirmCancel').addEventListener('close', () => {
  if ($('confirmCancel').returnValue === 'cancel' && cancelId) call('cancel', {id: cancelId});
  cancelId = null;
  browserBounds();
});
$('openFolder').onclick = () => { downloadNotice(); call('openFolder'); };
$('clearHistory').onclick = () => { downloadNotice(); call('clearHistory'); };
$('linkTab').onclick = () => switchMode('link');
$('browseTab').onclick = () => switchMode('browse');
$('back').onclick = () => call('back');
$('forward').onclick = () => call('forward');
$('home').onclick = () => go('https://www.google.com/');
$('addressForm').onsubmit = event => {
  event.preventDefault();
  const input = $('address').value.trim();
  if (!input) return;
  const url = linkIsValid(input) ? input : /^[^\s/]+\.[^\s/]+(?:\/\S*)?$/.test(input)
    ? 'https://' + input : 'https://www.google.com/search?q=' + encodeURIComponent(input);
  go(url);
};
$('use').onclick = () => {
  if (pageLoading) return;
  $('url').value = page;
  $('url').dispatchEvent(new Event('input'));
  switchMode('link');
  $('url').focus();
};
$('settings').onclick = async () => {
  $('preferences').showModal();
  if (settings.logs) {
    renderDownloadLog();
    $('downloadLog').scrollTop = $('downloadLog').scrollHeight;
  }
  $('logStatus').textContent = '';
  delete $('logStatus').dataset.i18n;
  browserBounds();
  if (showInstalledSize && installedSize === undefined) {
    const result = await call('installedSize');
    installedSize = result?.bytes ?? null;
    renderInstalledSize();
  }
};
$('close').onclick = () => $('preferences').close();
$('preferences').addEventListener('close', browserBounds);
$('choose').onclick = async () => applySettings(await call('choose'));
$('defaultFolder').onclick = async () => applySettings(await call('defaultFolder'));
async function saveSettings() {
  const updated = await call('save', {theme: $('theme').value, block: $('block').checked,
    language: $('language').value, logs: $('enableLogs').checked});
  applySettings(updated || settings);
}
$('theme').onchange = saveSettings;
$('block').onchange = $('theme').onchange;
$('language').onchange = saveSettings;
$('enableLogs').onchange = saveSettings;
$('background').onchange = async () => {
  $('background').disabled = true;
  backgroundMessage = '';
  $('backgroundStatus').textContent = '';
  if (!(await call('background', {enabled: $('background').checked}))?.pending) {
    $('background').disabled = false;
    applySettings(settings);
  }
};
$('appUpdate').onclick = async () => {
  if (appUpdate.state === 'ready') {
    if (!updateBlocked()) await call('installAppUpdate');
    return;
  }
  if (!appUpdate.release) return;
  $('updateSnooze').checked = false;
  $('updateDialog').returnValue = '';
  renderUpdateDetails();
  $('updateDialog').showModal();
  browserBounds();
};
$('updateDialog').addEventListener('close', async () => {
  browserBounds();
  if ($('updateDialog').returnValue === 'download') await call('downloadAppUpdate');
  else if ($('updateDialog').returnValue === 'cancel' && $('updateSnooze').checked) await call('snoozeUpdate');
});
$('engineUpdate').onclick = () => call('updateEngine');

function logStatus(key) {
  $('logStatus').dataset.i18n = key;
  $('logStatus').textContent = t(key);
}
$('copyLog').onclick = async () => {
  const result = await call('copyLog', {text: logLines.join('\n')});
  logStatus(result?.ok ? 'log.copied' : 'log.copyFailed');
};
$('clearLog').onclick = () => {
  logLines.length = 0;
  lastLogLine = undefined;
  renderDownloadLog();
  logStatus('log.cleared');
};
systemTheme.addEventListener('change', () => applySettings(settings));
window.addEventListener('resize', browserBounds);
window.addEventListener('scroll', browserBounds, {passive: true});
new ResizeObserver(browserBounds).observe($('browserSurface'));
fillQualities(defaultQualities);
applySettings(settings);

function finishStartup(message) {
  $('startup').hidden = true;
  $('application').hidden = false;
  if (message) {
    showStatus(message);
    appendLog(message);
  }
}

async function startup() {
  $('startupProgress').value = 35;
  $('startupStatus').textContent = t('startup.loadingSettings', {}, 'Loading settings…');
  const result = await call('startup');
  catalog = result?.locales;
  appVersion = result?.version || appVersion;
  showInstalledSize = result?.showInstalledSize === true;
  applyLanguage(result?.settings?.language || 'en');
  if (result?.settings) applySettings(result.settings);
  appendLog(result?.startupLog);
  if (result?.appUpdate && appUpdate.state === 'idle') receive(result.appUpdate);
  if (result?.engineUpdate && engineUpdate.state === 'idle') receive(result.engineUpdate);
  if (result?.downloads) receive({type: 'downloads', items: result.downloads});
  if (!result?.pending) finishStartup(result?.message);
}

requestAnimationFrame(() => requestAnimationFrame(startup));
