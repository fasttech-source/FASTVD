'use strict';

const {app, BrowserWindow, WebContentsView, clipboard, dialog, ipcMain, nativeTheme, net, session, shell, webFrameMain} = require('electron');
const {execFile, spawn} = require('node:child_process');
const {promisify} = require('node:util');
const {randomUUID} = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const {pathToFileURL} = require('node:url');
const {TransferProgress, planTemplate, progressTemplate, fileTemplate} = require('./progress');
const {accessFailure, networkFailure, retryDelay} = require('./recovery');
const {AppUpdater, latestRelease, selectEngineRelease, downloadReleaseAsset, hasPartialUpdate, fifteenDays} = require('./updates');
const locales = require('../ui/locales.json');
const execFileAsync = promisify(execFile);

if (!app.requestSingleInstanceLock()) {
  app.quit();
  return;
}

const ui = path.join(__dirname, '../ui');
const enginePlugins = path.join(__dirname, '../engine-plugins');
const uiUrl = pathToFileURL(path.join(ui, 'index.html')).href;
const google = 'https://www.google.com/';
const qualityTimeout = 45000;
const qualityCacheMs = 120000;
const maxInfoBytes = 8 * 1024 * 1024;
const maxTransfers = 3;
const downloads = new Map();
const mediaExtension = /\.(?:mp4|m4v|webm|mkv|mov|avi|mpg|mpeg|mts|m2ts|ts|3gp|3g2|ogv|flv|f4v|asf|wmv|mp3|m4a|mka|aac|flac|wav|wma|ogg|oga|opus|weba|aif|aiff)$/i;
const tools = app.isPackaged ? path.join(process.resourcesPath, 'tools') : path.join(__dirname, 'tools');
const win = process.platform === 'win32';
const installedIcon = win && app.isPackaged && path.join(process.resourcesPath, 'FAST Video Downloader.ico');
const appIcon = installedIcon && fs.existsSync(installedIcon) ? installedIcon : path.join(__dirname, 'fast.ico');
const exe = name => name + (win ? '.exe' : '');
const binary = name => {
  if (name === 'yt-dlp' && updatePath && fs.existsSync(updatePath)) return updatePath;
  const bundled = path.join(tools, exe(name));
  return fs.existsSync(bundled) ? bundled : exe(name);
};
let window, browser, settingsPath, historyPath, settings, inspection, recentQuality, startup;
let domains, browserMedia;
let browsingActive = false;
let closing = false;
let updatePath, updating = false;
let appUpdater;
let engineRelease;
let installedSize;

function text(id) {
  return locales.messages[settings?.language]?.[id] ?? locales.messages.en[id] ?? id;
}

async function refreshPinnedShortcutIcons() {
  if (appIcon !== installedIcon) return;
  const folder = path.join(app.getPath('appData'), 'Microsoft', 'Internet Explorer',
    'Quick Launch', 'User Pinned', 'TaskBar');
  const entries = await fs.promises.readdir(folder, {withFileTypes: true}).catch(() => []);
  const executable = path.normalize(app.getPath('exe')).toLowerCase();
  for (const entry of entries) {
    if (!entry.isFile() || !entry.name.toLowerCase().endsWith('.lnk')) continue;
    const shortcut = path.join(folder, entry.name);
    try {
      const {target, icon, iconIndex} = shell.readShortcutLink(shortcut);
      if (!target || path.normalize(target).toLowerCase() !== executable) continue;
      if (icon?.toLowerCase() === appIcon.toLowerCase() && iconIndex === 0) continue;
      shell.writeShortcutLink(shortcut, 'update', {icon: appIcon, iconIndex: 0});
    } catch (error) {
      diagnostic('Could not refresh a taskbar shortcut: ' + error.message);
    }
  }
}

function engineStatus(state, details) {
  emit({type: 'engineUpdate', state, ...details});
}

async function checkEngineUpdate() {
  try {
    const [{stdout}, release] = await Promise.all([
      execFileAsync(binary('yt-dlp'), ['--ignore-config', '--version'], {windowsHide: true, timeout: 15000}),
      latestRelease('yt-dlp/yt-dlp'),
    ]);
    engineRelease = selectEngineRelease(release, stdout.trim());
    if (engineRelease) {
      engineStatus('available');
      if (await hasPartialUpdate(engineRelease, updatePath)) void updateEngine();
    }
  } catch (error) {
    diagnostic('Download engine update check failed: ' + error.message);
  }
}

async function updateEngine() {
  const release = engineRelease;
  if (!win || !release || updating) return;
  if (hasJobs() || inspection || appUpdater?.state === 'installing') {
    engineStatus('available', {message: 'error.busy'});
    return;
  }
  updating = true;
  engineStatus('downloading', {total: release.size});
  try {
    await fs.promises.mkdir(path.dirname(updatePath), {recursive: true});
    await downloadReleaseAsset(release, updatePath, (bytes, speed) => {
      engineStatus('downloading', {bytes, speed, total: release.size});
    });
    engineRelease = null;
    engineStatus('updated', {completedAt: Date.now()});
  } catch (error) {
    diagnostic('Download engine update failed: ' + error.message);
    engineStatus('available', {message: 'engine.failed'});
  } finally { recentQuality = null; updating = false; }
}

app.on('second-instance', () => {
  if (!window || window.isDestroyed()) return;
  if (window.isMinimized()) window.restore();
  if (!window.isVisible()) window.show();
  window.focus();
});

function emit(event) {
  if (window && !window.isDestroyed()) window.webContents.send('fast:event', event);
}

function publishDownload(current, fields) {
  current.row = {type: 'download', id: current.id, state: current.state, title: current.title,
    format: current.displayFormat, quality: current.displayQuality, canOpen: Boolean(current.lastFile),
    playlist: current.playlist, savedBytes: current.savedBytes, ...fields};
  emit(current.row);
}

function activity(current, state, message) {
  current.state = state;
  const metrics = current.progress.snapshot();
  publishDownload(current, {...metrics, message, progress: state === 'completed' ? 100 : metrics.progress,
    indeterminate: state === 'running' && metrics.indeterminate, bytesPerSecond: 0, remainingSeconds: undefined});
}

function hasJobs() {
  return [...downloads.values()].some(current => ['queued', 'running', 'stopping', 'waiting', 'paused', 'saving'].includes(current.state));
}

function formatName(file) {
  return path.extname(file).slice(1).toUpperCase();
}

function completedJobs() {
  return [...downloads.values()].filter(current => current.state === 'completed');
}

function writeHistory(rows) {
  fs.writeFileSync(historyPath + '.tmp', JSON.stringify(rows));
  fs.renameSync(historyPath + '.tmp', historyPath);
}

function restoreHistory(saved) {
  let rows = [];
  if (saved) {
    try { rows = JSON.parse(saved); } catch {}
  } else if (canOpenFile(settings.lastFile)) {
    const file = settings.lastFile;
    const title = path.basename(file, path.extname(file));
    rows = [{id: randomUUID(), title, format: formatName(file), quality: title.match(/\((\d+p)\)$/)?.[1], file}];
  }
  for (const row of Array.isArray(rows) ? rows : []) {
    if (!row || typeof row.id !== 'string' || typeof row.title !== 'string') continue;
    const lastFile = canOpenFile(row.file) ? row.file : null;
    downloads.set(row.id, {...row, state: 'completed', lastFile,
      row: {...row, type: 'download', state: 'completed', message: 'Download complete.', progress: 100,
        file: undefined, canOpen: Boolean(lastFile)}});
  }
}

function diagnostic(message) {
  if (settings?.logs === true && message.trim()) emit({type: 'diagnostic', message});
}

function canOpenFile(file) {
  if (typeof file !== 'string' || !path.isAbsolute(file) || !mediaExtension.test(file)) return false;
  try { return fs.lstatSync(file).isFile(); } catch { return false; }
}

function rememberOutput(current, payload) {
  let file;
  try { file = JSON.parse(payload); } catch { return; }
  if (!canOpenFile(file)) return;
  if (path.relative(current.directory, path.dirname(file)) === '') current.files.add(file);
}

function readLines(stream, onLine) {
  let pending = '';
  stream.setEncoding('utf8').on('data', chunk => {
    const lines = (pending + chunk).split(/\r\n?|\n/);
    pending = lines.pop().slice(-8000);
    for (const line of lines) {
      if (line.trim()) onLine(line.slice(0, 8000));
    }
  });
  stream.on('end', () => {
    if (pending.trim()) onLine(pending);
  });
}

async function loadStartup() {
  settingsPath = path.join(app.getPath('userData'), 'settings.json');
  historyPath = path.join(app.getPath('userData'), 'downloads.json');
  updatePath = path.join(app.getPath('userData'), 'engine', exe('yt-dlp'));
  settings = {theme: 'system', block: true, folder: app.getPath('videos'), language: 'en', logs: false};
  const [saved, history, blocked, media] = await Promise.all([
    fs.promises.readFile(settingsPath, 'utf8').catch(() => null),
    fs.promises.readFile(historyPath, 'utf8').catch(() => null),
    fs.promises.readFile(path.join(ui, 'domains.txt'), 'utf8'),
    fs.promises.readFile(path.join(ui, 'browser-media.js'), 'utf8')
  ]);
  if (saved) {
    try { settings = {...settings, ...JSON.parse(saved)}; } catch {}
  }
  restoreHistory(history);
  domains = blocked.trim().split(/\r?\n/);
  browserMedia = media;
  if (win) {
    if (app.isPackaged) {
      appUpdater = new AppUpdater({version: app.getVersion(), folder: path.join(app.getPath('userData'), 'app-updates'),
        notify: emit, log: diagnostic});
      void appUpdater.check(Number(settings.updateSnoozedUntil) || 0);
    }
    void checkEngineUpdate();
  }
  const startupLog = settings.logs === true
    ? 'FAST Video Downloader ' + app.getVersion() + ' started (' + process.platform + ', ' + process.arch + ').'
    : undefined;
  return {settings, locales, version: app.getVersion(), showInstalledSize: win && app.isPackaged,
    startupLog, downloads: [...downloads.values()].map(current => current.row)};
}

async function directorySize(directory) {
  let size = 0;
  for (const entry of await fs.promises.readdir(directory, {withFileTypes: true})) {
    const filename = path.join(directory, entry.name);
    if (entry.isDirectory()) size += await directorySize(filename);
    else if (entry.isFile()) size += (await fs.promises.lstat(filename)).size;
  }
  return size;
}

function httpUrl(value) {
  const url = new URL(value);
  if (!['http:', 'https:'].includes(url.protocol) || !url.hostname || url.username || url.password) {
    throw new Error('Enter a valid HTTP or HTTPS URL.');
  }
  return url;
}

function denied(url) {
  const host = url.hostname.toLowerCase().replace(/\.$/, '');
  return domains.some(domain => host === domain || host.endsWith('.' + domain));
}

function safeSearch(url) {
  if (settings.block && ['google.com', 'www.google.com'].includes(url.hostname) && url.pathname === '/search') {
    url.searchParams.set('safe', 'active');
  }
  return url.href;
}

function checkedUrl(value, block = settings.block) {
  const url = httpUrl(value);
  if (block && denied(url)) throw new Error('Blocked by the adult-content setting.');
  return url;
}

function navigate(value) {
  const url = checkedUrl(value);
  browser.webContents.loadURL(safeSearch(url)).catch(() => {
    // did-fail-load reports failures for both typed and clicked URLs.
  });
}

function applyBrowserMedia(frame) {
  if (!frame) return;
  try {
    frame.executeJavaScript(browserMedia + '\nwindow.__fastSetBrowserActive(' + browsingActive + ');').catch(() => {});
  } catch {
    // A frame can detach during navigation.
  }
}

function setBrowsingActive(active) {
  if (active) createBrowser();
  if (!browser || browsingActive === active) return;
  browsingActive = active;
  const contents = browser.webContents;
  contents.setAudioMuted(!active);
  for (const frame of contents.mainFrame.framesInSubtree) applyBrowserMedia(frame);
}

function createBrowser() {
  if (browser) return;
  const partition = session.fromPartition('persist:fast-browser');
  partition.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
  partition.setPermissionCheckHandler(() => false);
  partition.webRequest.onBeforeRequest((details, callback) => {
    if (!settings.block) return callback({});
    const url = new URL(details.url);
    if (denied(url)) {
      if (details.resourceType === 'mainFrame') emit({type: 'page', message: 'Blocked by the adult-content setting.'});
      return callback({cancel: true});
    }
    const destination = safeSearch(url);
    callback(destination === details.url ? {} : {redirectURL: destination});
  });
  partition.on('will-download', event => {
    event.preventDefault();
    emit({type: 'page', message: 'Use page link to download media through FAST.'});
  });
  browser = new WebContentsView({webPreferences: {session: partition, sandbox: true, nodeIntegration: false, contextIsolation: true}});
  browser.setVisible(false);
  window.contentView.addChildView(browser);
  const contents = browser.webContents;
  contents.on('did-frame-finish-load', (_event, _mainFrame, processId, routingId) => {
    if (!browsingActive) applyBrowserMedia(webFrameMain.fromId(processId, routingId));
  });
  contents.on('will-frame-navigate', event => {
    try { httpUrl(event.url); }
    catch { event.preventDefault(); }
  });
  contents.setWindowOpenHandler(({url}) => {
    try { navigate(url); } catch (error) { emit({type: 'page', message: error.message}); }
    return {action: 'deny'};
  });
  const pageChanged = (_event, url, mainFrame = true) => {
    if (url.startsWith('http') && mainFrame === true) emit({type: 'page', url});
  };
  contents.on('did-start-navigation', ({isMainFrame, isSameDocument}) => {
    if (isMainFrame && !isSameDocument) emit({type: 'page', loading: true});
  });
  contents.on('did-fail-load', (_event, code, description, url, mainFrame) => {
    if (mainFrame && code !== -3 && code !== -20) emit({type: 'page', message: 'Could not open this page.'});
  });
  contents.on('did-navigate', (_event, url) => pageChanged(null, url));
  contents.on('did-navigate-in-page', pageChanged);
  navigate(google);
}

function common(block, lookup = false, retrying = false) {
  const args = ['--ignore-config', '--no-color', '--compat-options', 'no-certifi',
    '--plugin-dirs', enginePlugins,
    '--socket-timeout', retrying ? '18' : lookup ? '10' : '12',
    '--retries', lookup ? '0' : '1', '--extractor-retries', '0'];
  if (block) args.push('--age-limit', '17');
  if (fs.existsSync(path.join(tools, exe('deno')))) {
    args.push('--js-runtimes', 'deno:' + binary('deno'));
  }
  return args;
}

function startEngine(args) {
  return spawn(binary('yt-dlp'), args, {
    windowsHide: true,
    detached: !win,
    env: {...process.env, PYTHONIOENCODING: 'utf-8'}
  });
}

function stopEngine(processHandle) {
  if (!processHandle?.pid || processHandle.exitCode !== null || processHandle.signalCode !== null) return;
  if (win) {
    const killer = spawn('taskkill.exe', ['/pid', String(processHandle.pid), '/T', '/F'], {windowsHide: true});
    killer.on('error', () => processHandle.kill());
    killer.on('close', code => { if (code && processHandle.exitCode === null) processHandle.kill(); });
  } else {
    try { process.kill(-processHandle.pid, 'SIGTERM'); } catch {}
  }
}

function cancelInspection(token = inspection?.token) {
  if (!inspection || token !== inspection.token) return;
  stopProbe(inspection);
  inspection = null;
}

function stopProbe(probe) {
  probe.done = true;
  clearTimeout(probe.deadline);
  stopEngine(probe.child);
  sendQualities(probe.token, [], true, 'Quality check stopped.');
}

function mediaFailure(stderr, checkingQualities = false) {
  if (/Aparat has disabled downloads for this video/i.test(stderr)) return 'Aparat has disabled downloads for this video.';
  if (/(?:DRM[ -]protected|DRM protection|protected by DRM)/i.test(stderr)) return 'This video is protected by DRM.';
  if (/(?:HTTP Error 429|too many requests)/i.test(stderr)) return 'The site is limiting requests. Try again later.';
  if (accessFailure(stderr)) {
    return 'The site requires sign-in or refused the media request.';
  }
  if (/(?:Unsupported URL|no video could be found|HTTP Error 404)/i.test(stderr)) {
    return 'No downloadable video was found on this page. Try a direct video link.';
  }
  if (/(?:Requested format is not available|No video formats found)/i.test(stderr)) {
    return 'The selected format or quality is unavailable. Try Auto or another format.';
  }
  if (networkFailure(stderr)) {
    return 'Could not reach the media site. Check your connection and try again.';
  }
  return checkingQualities
    ? 'Could not check qualities. Try again or choose a quality manually.'
    : 'Download failed. Check the link or try another format.';
}

function qualityFor(url, block) {
  if (recentQuality && recentQuality.expires <= Date.now()) recentQuality = null;
  return recentQuality?.url === url && recentQuality.block === block ? recentQuality : null;
}

function sendQualities(token, values, retry = false, message) {
  emit({type: 'qualities', token, values, retry, message: message || (values.length
    ? 'Available qualities updated.' : 'No video qualities were reported. You can still download with Auto.')});
}

function inspect({url, token, refresh}) {
  if (updating) throw new Error('Wait until the engine update finishes.');
  const link = checkedUrl(url).href;
  const block = settings.block;
  cancelInspection();
  const cached = !refresh && qualityFor(link, block);
  if (cached) return sendQualities(token, cached.values);
  if (!net.isOnline()) return sendQualities(token, [], true, 'No internet connection. Try again when connected.');
  const child = startEngine([...common(block, true), '--no-playlist', '--playlist-items', '1',
    '--lazy-playlist', '--no-check-formats', '--skip-download',
    '--dump-json', '--', link]);
  const current = {url: link, block, child, token, deadline: null};
  inspection = current;
  function complete(values, retry, message, connectionError = false, metadata) {
    if (current.done) return;
    current.done = true;
    clearTimeout(current.deadline);
    if (inspection === current) inspection = null;
    sendQualities(token, values, retry, message);
    const owner = current.owner;
    if (owner?.probe !== current) return;
    owner.probe = null;
    owner.cached = metadata;
    if (!owner.active) return;
    if (connectionError) waitForConnection(owner);
    else runJob(owner);
  }
  const deadline = setTimeout(() => {
    stopEngine(child);
    complete([], true, 'Quality check timed out. Try again or choose a quality manually.');
  }, qualityTimeout);
  current.deadline = deadline;
  let stdout = '';
  let stderr = '';
  let oversized = false;
  child.stdout.setEncoding('utf8').on('data', data => {
    if (oversized) return;
    if (stdout.length + data.length <= maxInfoBytes) stdout += data;
    else { oversized = true; stdout = ''; }
  });
  readLines(child.stderr, line => {
    stderr = (stderr + line + '\n').slice(-6000);
    diagnostic(line);
  });
  let failedToStart = false;
  child.on('error', error => { failedToStart = true; diagnostic('yt-dlp could not start: ' + error.message); });
  child.on('close', code => {
    if (current.done) return;
    if (code !== 0) {
      complete([], true, failedToStart ? 'Could not start the download engine.' : mediaFailure(stderr, true),
        !failedToStart && networkFailure(stderr));
      return;
    }
    let values = [];
    let metadata;
    try {
      const raw = stdout.trim().split('\n', 1)[0];
      const info = JSON.parse(raw);
      const hasFormats = Array.isArray(info.formats) && info.formats.length > 0;
      const formats = hasFormats ? info.formats : [info];
      values = [...new Set(formats.filter(format => format.height && format.vcodec !== 'none')
        .map(format => format.height))].sort((a, b) => b - a).map(height => height + 'p');
      if ((hasFormats || info.url) && !info.is_live) {
        metadata = {url: link, block, values, raw, title: info.title, expires: Date.now() + qualityCacheMs};
        recentQuality = metadata;
      }
    } catch {}
    complete(values, false, undefined, false, metadata);
  });
}

function jobArgs(current, cachedInfo, capture) {
  // A missing height is common for direct links and HTML video sources.
  const height = /^\d{2,5}p$/.test(current.quality) ? '[height<=?' + parseInt(current.quality, 10) + ']' : '';
  const video = 'bv*' + height + '+ba/b' + height + '/bv*' + height;
  const args = [...common(current.block, false, current.failures > 0), current.playlist ? '--yes-playlist' : '--no-playlist',
    '--lazy-playlist', '--continue', '--newline', '--no-simulate', '--windows-filenames', '--no-overwrites',
    '--concurrent-fragments', '4', '--fragment-retries', '1', '--abort-on-unavailable-fragments',
    '--download-archive', current.archive, '-P', current.directory, '-o',
    '%(title).150B [%(id)s]' + (current.format === 'mp3' ? ' (audio)' :
      height ? ' (' + current.quality + ')' : '') + '.%(ext)s',
    '--print', planTemplate, '--print', fileTemplate, '--no-quiet',
    '--progress-template', progressTemplate,
    '--progress-template', 'postprocess:FAST_PROCESSING', '--progress', '--progress-delta', '0.25'];
  if (!current.playlist) args.push('--playlist-items', '1');
  if (capture) args.push('--print-to-file', 'before_dl:%()j', capture.replaceAll('%', '%%'));
  const ffmpeg = path.join(tools, exe('ffmpeg'));
  if (fs.existsSync(ffmpeg)) args.push('--ffmpeg-location', tools);
  if (current.format === 'mp3') args.push('-f', 'bestaudio/best', '-x', '--audio-format', 'mp3', '--audio-quality', '192K');
  else if (current.format === 'mp4') args.push('-f',
    'bv*[ext=mp4]' + height + '+ba[ext=m4a]/b[ext=mp4]' + height + '/' + video,
    '--merge-output-format', 'mp4', '--recode-video', 'mp4');
  else args.push('-f', video);
  return cachedInfo ? [...args, '--load-info-json', cachedInfo] : [...args, '--', current.url];
}

function clearRetry(current) {
  clearTimeout(current.retry);
  current.retry = null;
}

function scheduleRetry(current, delay) {
  if (current.retry || !net.isOnline()) return;
  current.retry = setTimeout(() => {
    current.retry = null;
    if (current.state === 'waiting' && net.isOnline()) enqueue(current, true);
  }, delay);
}

function occupySlots() {
  if (closing) return;
  let slots = maxTransfers - [...downloads.values()].filter(current => current.active).length;
  for (const current of downloads.values()) {
    if (slots <= 0) break;
    if (current.state !== 'queued') continue;
    slots--;
    current.active = true;
    if (!net.isOnline()) {
      abandonProbe(current);
      waitForConnection(current);
    } else if (current.probe) activity(current, 'running', 'Finding available streams…');
    else runJob(current, current.resuming);
  }
}

function enqueue(current, resume = false) {
  if (closing) return;
  clearRetry(current);
  current.resuming = resume;
  activity(current, 'queued', resume ? 'Queued to resume.' : 'Queued for download.');
  occupySlots();
}

function releaseSlot(current) {
  current.active = false;
  queueMicrotask(occupySlots);
}

function waitForConnection(current) {
  clearRetry(current);
  if (current.intent !== 'waiting') current.failures++;
  current.intent = 'waiting';
  activity(current, 'waiting', 'Connection lost. Waiting to resume…');
  releaseSlot(current);
  scheduleRetry(current, retryDelay(current.failures - 1));
}

function abandonProbe(current) {
  if (!current.probe) return false;
  stopProbe(current.probe);
  current.probe = null;
  return true;
}

function checkConnection(current) {
  const online = net.isOnline();
  if (!online && current.state === 'running' && !current.intent && !current.processing) {
    current.intent = 'network';
    activity(current, 'stopping', 'Connection lost. Keeping your progress…');
    if (abandonProbe(current)) waitForConnection(current);
    else stopEngine(current.child);
  }
  if (online && current.state === 'waiting' && (!current.wasOnline || !current.retry)) {
    clearRetry(current);
    scheduleRetry(current, 500);
  }
  current.wasOnline = online;
}

function startJob(data) {
  const url = checkedUrl(data.url);
  const playlist = data.playlist === true;
  const cached = !playlist && qualityFor(url.href, settings.block);
  const folder = path.resolve(settings.folder);
  fs.mkdirSync(folder, {recursive: true});
  const directory = fs.mkdtempSync(path.join(folder, '.fast-'));
  const id = randomUUID();
  const current = {...data, id, url: url.href, folder, directory, block: settings.block, playlist, cached,
    title: cached?.title || url.hostname, displayFormat: data.format === 'best' ? 'Video' : data.format.toUpperCase(),
    displayQuality: data.format === 'mp3' ? '192 kbps' : data.quality,
    archive: path.join(directory, 'archive.txt'), progress: new TransferProgress(playlist),
    attempts: 0, failures: 0, files: new Set()};
  downloads.set(id, current);
  current.monitor = setInterval(() => checkConnection(current), 1000);
  current.wasOnline = net.isOnline();
  if (inspection?.url === current.url && inspection.block === current.block) {
    if (playlist) cancelInspection();
    else {
      current.probe = inspection;
      inspection.owner = current;
      inspection = null;
    }
  }
  enqueue(current);
}

function prepareMediaInfo(current) {
  if (current.playlist) return {};
  const probe = current.attempts === 0 && current.failures === 0
    && (current.cached?.expires > Date.now() ? current.cached : qualityFor(current.url, current.block));
  current.cached = null;
  const raw = current.resumeInfo || probe?.raw;
  if (probe?.title) current.title = probe.title;
  let capture;
  try {
    current.infoDirectory ??= fs.mkdtempSync(path.join(app.getPath('temp'), 'fast-streams-'));
    capture = path.join(current.infoDirectory, `capture-${current.attempts}.jsonl`);
    fs.writeFileSync(capture, '', {mode: 0o600});
  } catch {
    return {};
  }
  if (!raw) return {capture};
  const cached = path.join(current.infoDirectory, `load-${current.attempts}.json`);
  try {
    fs.writeFileSync(cached, raw, {mode: 0o600});
    diagnostic(current.resumeInfo ? 'Reusing the current download’s media links.' : 'Reusing the recent quality check.');
    return {cached, capture};
  } catch {
    return {capture};
  }
}

function retainMediaInfo(current, capture) {
  if (!capture) return;
  try {
    if (fs.statSync(capture).size > maxInfoBytes) return;
    const lines = fs.readFileSync(capture, 'utf8').trim().split('\n');
    const raw = lines[lines.length - 1];
    const info = JSON.parse(raw);
    if (!info.is_live && (info.formats?.length || info.url)) current.resumeInfo = raw;
  } catch {}
}

function hasPartialMedia(current) {
  if (current.row?.downloadedBytes > 0 || current.files.size) return true;
  try { return fs.readdirSync(current.directory).some(name => /\.(?:part(?:-Frag\d+)?|ytdl)$/.test(name)); }
  catch { return false; }
}

function runJob(current, resume = false) {
  clearRetry(current);
  if (!net.isOnline()) return waitForConnection(current);
  const {cached, capture} = prepareMediaInfo(current);
  current.attempts++;
  current.intent = null;
  current.processing = false;
  current.progress.speed = 0;
  current.progress.eta = undefined;
  activity(current, 'running', resume ? 'Resuming download…' : cached ? 'Starting transfer…' : 'Connecting to the media site…');
  const child = startEngine(jobArgs(current, cached, capture));
  current.child = child;
  let stderr = '';
  let failedToStart = false;
  let engineRefreshed = false;
  readLines(child.stdout, line => {
    if (line.startsWith('FAST_FILE:')) {
      rememberOutput(current, line.slice('FAST_FILE:'.length));
      return;
    }
    if (current.intent) return;
    if (line.startsWith("[info] Writing '%()j' to:")) return;
    if (line === 'FAST_PROCESSING') {
      current.processing = true;
      activity(current, 'running', 'Processing media…');
    } else if (line.startsWith('FAST_PLAN:') || line.startsWith('FAST_PROGRESS:')) {
      let data;
      try { data = JSON.parse(line.slice(line.indexOf(':') + 1)); } catch { return; }
      if (!Array.isArray(data) || !data[0]) return;
      current.processing = false;
      if (line.startsWith('FAST_PLAN:')) {
        const info = data[0];
        if (info.title) current.title = info.title;
        if (current.format === 'best' && info.ext) current.displayFormat = info.ext.toUpperCase();
        if (current.format !== 'mp3' && info.height > 0) current.displayQuality = info.height + 'p';
        if (data[1] === null || Array.isArray(data[1])) current.progress.plan(...data);
        activity(current, 'running', 'Starting transfer…');
      } else if (data[1]) {
        const next = current.progress.update(...data);
        if (next.downloadedBytes > current.row.downloadedBytes) current.failures = 0;
        publishDownload(current, {phase: 'download', ...next});
      }
    } else {
      const playlistTitle = current.playlist && line.match(/^\[download\] Downloading playlist: (.+)$/)?.[1];
      if (playlistTitle && !current.progress.playlistItem) {
        current.title = playlistTitle;
        activity(current, 'running', 'Finding the first playlist item…');
      }
      diagnostic(line);
    }
  });
  readLines(child.stderr, line => {
    if (line.includes('The info failed to download:') && line.includes('; trying with URL ')) engineRefreshed = true;
    stderr = (stderr + line + '\n').slice(-6000);
    if (!current.intent) diagnostic(line);
  });
  child.on('error', error => { failedToStart = true; diagnostic('yt-dlp could not start: ' + error.message); });
  child.on('close', code => {
    if (cached) fs.promises.rm(cached, {force: true}).catch(() => {});
    retainMediaInfo(current, capture);
    if (capture) fs.promises.rm(capture, {force: true}).catch(() => {});
    current.child = null;
    if (current.intent === 'cancel') finishJob(current, 'cancelled', 'Download cancelled.');
    else if (current.intent === 'pause' && code !== 0) {
      activity(current, 'paused', 'Download paused.');
      releaseSlot(current);
    } else if (code === 0 && current.files.size) saveFiles(current);
    else if (current.intent === 'network' || !failedToStart && networkFailure(stderr)) waitForConnection(current);
    else if (cached && !engineRefreshed && !failedToStart) {
      current.resumeInfo = null;
      diagnostic('Refreshing the media links.');
      runJob(current, resume);
    } else if (!failedToStart && accessFailure(stderr) && hasPartialMedia(current)) {
      current.resumeInfo = null;
      current.intent = 'paused';
      activity(current, 'paused', 'The site refused access. Partial download kept.');
      releaseSlot(current);
    } else {
      const failure = failedToStart ? 'Could not start the download engine.'
        : code === 0 ? 'No media file was available. Check the link or content filter.' : mediaFailure(stderr);
      saveFiles(current, failure);
    }
  });
}

async function saveOutput(folder, file) {
  const extension = path.extname(file);
  const stem = path.basename(file, extension);
  // Reserve each filename atomically so simultaneous jobs cannot overwrite each other.
  for (let copy = 1; ; copy++) {
    const destination = path.join(folder, stem + (copy === 1 ? '' : ' (' + copy + ')') + extension);
    try {
      try { await fs.promises.link(file, destination); }
      catch (error) {
        if (!['EXDEV', 'EPERM', 'ENOTSUP', 'EOPNOTSUPP', 'ENOSYS', 'EINVAL'].includes(error.code)) throw error;
        await fs.promises.copyFile(file, destination, fs.constants.COPYFILE_EXCL);
      }
      return destination;
    } catch (error) {
      if (error.code !== 'EEXIST') throw error;
    }
  }
}

async function saveFiles(current, failure) {
  if (!current.files.size) {
    finishJob(current, 'failed', failure);
    return;
  }
  current.intent = 'saving';
  activity(current, 'saving', 'Saving media…');
  try {
    for (const file of current.files) {
      if (current.intent === 'cancel') break;
      const size = (await fs.promises.stat(file)).size;
      current.lastFile = await saveOutput(current.folder, file);
      current.displayFormat = formatName(current.lastFile);
      current.savedBytes = (current.savedBytes || 0) + size;
    }
  } catch (error) {
    diagnostic(error.message);
    failure = 'Could not save all media. Check the download folder.';
  }
  if (current.intent === 'cancel') finishJob(current, 'cancelled', 'Download cancelled.');
  else if (failure) finishJob(current, 'failed', failure);
  else finishJob(current, 'completed', 'Download complete.');
}

function finishJob(current, state, message) {
  clearRetry(current);
  clearInterval(current.monitor);
  activity(current, state, message);
  if (state === 'completed') {
    try { writeHistory(completedJobs().map(row => ({...row.row, file: row.lastFile}))); }
    catch (error) { diagnostic('Could not save history: ' + error.message); }
  }
  releaseSlot(current);
  current.resumeInfo = null;
  current.cached = null;
  if (current.infoDirectory) fs.promises.rm(current.infoDirectory, {recursive: true, force: true}).catch(() => {});
  fs.promises.rm(current.directory, {recursive: true, force: true}).catch(() => {});
  if (closing && !hasJobs() && window && !window.isDestroyed()) window.close();
}

function pauseJob(current) {
  if (current?.state !== 'running' || current.intent) return;
  current.intent = 'pause';
  if (abandonProbe(current)) {
    activity(current, 'paused', 'Download paused.');
    releaseSlot(current);
  } else {
    activity(current, 'stopping', 'Pausing…');
    stopEngine(current.child);
  }
}

function cancelJob(current) {
  if (!current || !['queued', 'running', 'stopping', 'paused', 'waiting', 'saving'].includes(current.state)
      || current.intent === 'cancel') return;
  if (['queued', 'paused', 'waiting'].includes(current.state) || abandonProbe(current)) {
    abandonProbe(current);
    finishJob(current, 'cancelled', 'Download cancelled.');
  } else {
    const saving = current.state === 'saving';
    current.intent = 'cancel';
    activity(current, 'stopping', 'Cancelling…');
    if (!saving) stopEngine(current.child);
  }
}

app.whenReady().then(() => {
  window = new BrowserWindow({
    width: 920, height: 755, minWidth: 390, minHeight: 500, title: 'FAST Video Downloader',
    autoHideMenuBar: true, icon: appIcon,
    backgroundColor: nativeTheme.shouldUseDarkColors ? '#101622' : '#f4f6fb',
    webPreferences: {preload: path.join(__dirname, 'preload.js'), sandbox: true, contextIsolation: true}
  });
  window.webContents.setWindowOpenHandler(() => ({action: 'deny'}));
  window.webContents.on('will-navigate', event => event.preventDefault());
  window.webContents.on('will-attach-webview', event => event.preventDefault());
  window.on('close', event => {
    if (!hasJobs()) return;
    event.preventDefault();
    if (closing) return;
    if (dialog.showMessageBoxSync(window, {
      type: 'question', message: text('exit.warning'),
      buttons: [text('exit.keepOpen'), text('exit.cancelDownloads')], defaultId: 0, cancelId: 0,
    }) !== 1) return;
    closing = true;
    for (const current of downloads.values()) cancelJob(current);
  });
  window.on('closed', () => {
    cancelInspection();
    browser?.webContents.close();
  });
  window.webContents.once('did-finish-load', refreshPinnedShortcutIcons);
  window.loadFile(path.join(ui, 'index.html'));
});

app.on('window-all-closed', () => app.quit());

ipcMain.handle('fast:call', async (event, action, data = {}) => {
  if (event.sender !== window?.webContents || event.senderFrame?.url !== uiUrl) return {error: 'Request denied.'};
  try {
    switch (action) {
      case 'startup':
        startup ??= loadStartup();
        return await startup;
      case 'choose': {
        const pick = await dialog.showOpenDialog(window, {properties: ['openDirectory', 'createDirectory'], defaultPath: settings.folder});
        if (!pick.canceled) {
          settings = {...settings, folder: pick.filePaths[0]};
          fs.writeFileSync(settingsPath, JSON.stringify(settings));
        }
        return settings;
      }
      case 'defaultFolder':
        settings = {...settings, folder: app.getPath('videos')};
        fs.writeFileSync(settingsPath, JSON.stringify(settings));
        return settings;
      case 'save': {
        const blockChanged = settings.block !== (data.block === true);
        const language = Object.hasOwn(locales.messages, data.language) ? data.language : 'en';
        const logs = typeof data.logs === 'boolean' ? data.logs : settings.logs === true;
        const saved = {...settings, theme: ['light', 'dark'].includes(data.theme) ? data.theme : 'system',
          block: data.block === true, language, logs};
        fs.writeFileSync(settingsPath + '.tmp', JSON.stringify(saved));
        fs.renameSync(settingsPath + '.tmp', settingsPath);
        settings = saved;
        if (browser && settings.block && blockChanged) {
          try { navigate(browser.webContents.getURL() || google); }
          catch { navigate(google); }
        }
        return settings;
      }
      case 'installedSize':
        if (!win || !app.isPackaged) break;
        installedSize ??= directorySize(path.dirname(app.getPath('exe'))).catch(error => {
          diagnostic('Could not measure the installed app size: ' + error.message);
          return null;
        });
        return {bytes: await installedSize};
      case 'snoozeUpdate':
        if (appUpdater?.state === 'available') {
          const snoozed = {...settings, updateSnoozedUntil: Date.now() + fifteenDays};
          fs.writeFileSync(settingsPath, JSON.stringify(snoozed));
          settings = snoozed;
          appUpdater.dismiss();
        }
        break;
      case 'downloadAppUpdate':
        void appUpdater?.download();
        break;
      case 'installAppUpdate':
        if (!appUpdater || appUpdater.state !== 'ready') break;
        if (hasJobs() || updating) {
          appUpdater.show('ready', {message: updating ? 'error.waitEngine' : 'update.waitForMedia'});
          break;
        }
        cancelInspection();
        if (await appUpdater.install(app.getPath('exe'))) app.quit();
        break;
      case 'updateEngine': await updateEngine(); break;
      case 'openFile': {
        const current = downloads.get(data.id);
        if (!canOpenFile(current?.lastFile)) {
          if (current) {
            current.lastFile = null;
            publishDownload(current, {...current.row, canOpen: false});
          }
          throw new Error('The saved file is no longer available.');
        }
        const message = await shell.openPath(current.lastFile);
        if (message) throw new Error(message);
        break;
      }
      case 'openFolder': {
        await fs.promises.mkdir(settings.folder, {recursive: true});
        const message = await shell.openPath(settings.folder);
        if (message) throw new Error(message);
        break;
      }
      case 'clearHistory':
        writeHistory([]);
        for (const current of completedJobs()) downloads.delete(current.id);
        emit({type: 'historyCleared'});
        break;
      case 'copyLog':
        if (settings.logs !== true) return {ok: false};
        if (typeof data.text !== 'string' || data.text.length > 160000) throw new Error('Invalid log text.');
        clipboard.writeText(data.text);
        break;
      case 'browseActive': setBrowsingActive(data.active === true); break;
      case 'bounds': {
        if (!browser) break;
        const {x, y, width, height, visible} = data;
        if (visible && [x, y, width, height].every(Number.isSafeInteger) && width > 0 && height > 0) {
          browser.setBounds({x, y, width, height});
          browser.setVisible(true);
        } else browser.setVisible(false);
        break;
      }
      case 'go': createBrowser(); navigate(data.url); break;
      case 'back': if (browser?.webContents.navigationHistory.canGoBack()) browser.webContents.navigationHistory.goBack(); break;
      case 'forward': if (browser?.webContents.navigationHistory.canGoForward()) browser.webContents.navigationHistory.goForward(); break;
      case 'inspect': inspect(data); break;
      case 'cancelInspect': cancelInspection(data.token); break;
      case 'start':
        if (closing || updating || appUpdater?.state === 'installing') throw new Error('Wait until the current media operation finishes.');
        startJob(data);
        break;
      case 'pause': pauseJob(downloads.get(data.id)); break;
      case 'resume': {
        const current = downloads.get(data.id);
        if (current && ['paused', 'waiting'].includes(current.state)) enqueue(current, true);
        break;
      }
      case 'cancel': cancelJob(downloads.get(data.id)); break;
      default: throw new Error('Unknown action.');
    }
    return {ok: true};
  } catch (error) {
    return {error: error.message};
  }
});
