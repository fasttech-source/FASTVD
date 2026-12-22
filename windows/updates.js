'use strict';

const {createReadStream} = require('node:fs');
const fs = require('node:fs/promises');
const {createHash} = require('node:crypto');
const {spawn} = require('node:child_process');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

const repository = 'fasttech-source/FASTVD';
const engineRepository = 'yt-dlp/yt-dlp';
const fifteenDays = 15 * 24 * 60 * 60 * 1000;
const downloadHosts = new Set(['github.com', 'release-assets.githubusercontent.com', 'objects.githubusercontent.com']);

function versionOf(tag) {
  const match = /^v?(\d{1,4}\.\d{1,2}\.\d{1,4})$/.exec(tag || '');
  return match?.[1];
}

function newerVersion(candidate, current) {
  const a = versionOf(candidate)?.split('.').map(Number);
  const b = versionOf(current)?.split('.').map(Number);
  if (!a || !b) return false;
  for (let index = 0; index < a.length; index++) {
    if (a[index] !== b[index]) return a[index] > b[index];
  }
  return false;
}

async function latestRelease(repo) {
  const response = await fetch('https://api.github.com/repos/' + repo + '/releases/latest', {
    headers: {Accept: 'application/vnd.github+json', 'User-Agent': 'FAST-Video-Downloader'},
    signal: AbortSignal.timeout(15000),
  });
  if (response.status === 404) return null;
  if (!response.ok) throw new Error('GitHub release check returned HTTP ' + response.status);
  return response.json();
}

function selectAsset(release, repo, filename) {
  const version = versionOf(release?.tag_name);
  if (!version || release.prerelease || release.draft) return null;
  const asset = release.assets?.find(item => item.name === filename);
  if (!asset || !Number.isSafeInteger(asset.size) || asset.size <= 0 || asset.size > 2_147_483_648
      || !/^sha256:[\da-f]{64}$/i.test(asset.digest || '')) return null;
  const url = 'https://github.com/' + repo + '/releases/download/' + release.tag_name + '/' + filename;
  if (asset.browser_download_url !== url) return null;
  return {version, size: asset.size, url, digest: asset.digest.slice(7).toLowerCase()};
}

function selectEngineRelease(release, current) {
  if (!newerVersion(release?.tag_name, current)) return null;
  return selectAsset(release, engineRepository, 'yt-dlp.exe');
}

function selectInstaller(release, current, extension) {
  const version = versionOf(release?.tag_name);
  if (!newerVersion(version, current)) return null;
  const asset = selectAsset(release, repository, 'FAST-Video-Downloader-' + version + '.' + extension);
  if (!asset) return null;

  const body = typeof release.body === 'string' ? release.body : '';
  let notes = {};
  const embedded = /<!--\s*fastvd-notes\s*([\s\S]*?)\s*-->/.exec(body);
  if (embedded?.[1].length <= 50000) {
    try {
      const parsed = JSON.parse(embedded[1]);
      for (const locale of ['en', 'fr-FR', 'es-ES', 'ru-RU', 'zh-Hans', 'fa-AF', 'ps-AF']) {
        if (typeof parsed?.[locale] === 'string') notes[locale] = parsed[locale].slice(0, 3000);
      }
    } catch {}
  }
  notes.en ||= body.replace(/<!--[\s\S]*?-->/g, '').trim().slice(0, 3000);
  return {...asset, notes};
}

async function openReleaseDownload(url, signal, offset) {
  for (let redirects = 0; redirects < 6; redirects++) {
    const destination = new URL(url);
    if (destination.protocol !== 'https:' || !downloadHosts.has(destination.hostname)
        || destination.username || destination.password) throw new Error('Unexpected installer download host');
    const headers = {'Accept-Encoding': 'identity'};
    if (offset) headers.Range = 'bytes=' + offset + '-';
    const response = await fetch(destination, {redirect: 'manual', signal, headers});
    if ([301, 302, 303, 307, 308].includes(response.status)) {
      const location = response.headers.get('location');
      await response.body?.cancel();
      if (!location) break;
      url = new URL(location, destination).href;
    } else if (response.ok && response.body) return response;
    else {
      await response.body?.cancel();
      throw Object.assign(new Error('Update download returned HTTP ' + response.status),
        {retryable: response.status >= 500 || response.status === 429});
    }
  }
  throw new Error('Too many installer download redirects');
}

async function matchesFile(filename, release) {
  try {
    if ((await fs.stat(filename)).size !== release.size) return false;
    const hash = createHash('sha256');
    for await (const chunk of createReadStream(filename)) hash.update(chunk);
    return hash.digest('hex') === release.digest;
  } catch {
    return false;
  }
}

const partialPath = (release, filename) => filename + '.' + release.digest + '.part';

async function hasPartialUpdate(release, filename) {
  return fs.stat(partialPath(release, filename)).then(stat => stat.isFile(), () => false);
}

async function transferPartial(release, partial, offset, progress) {
  const abort = new AbortController();
  let timeout;
  const watch = () => {
    clearTimeout(timeout);
    timeout = setTimeout(() => abort.abort(), 35000);
  };
  watch();
  try {
    const response = await openReleaseDownload(release.url, abort.signal, offset);
    const append = response.status === 206;
    const range = /^bytes (\d+)-(\d+)\/(\d+)$/i.exec(response.headers.get('content-range') || '');
    if ((response.status !== 200 && !append) ||
        (append && (!range || Number(range[1]) !== offset || Number(range[2]) < offset ||
          Number(range[2]) >= release.size || Number(range[3]) !== release.size))) {
      throw new Error('update.invalidFile');
    }
    let bytes = append ? offset : 0;
    let last = performance.now();
    let lastBytes = bytes;
    let speed = 0;
    progress(bytes, 0);
    const file = await fs.open(partial, append ? 'a' : 'w');
    try {
      for await (const chunk of response.body) {
        watch();
        bytes += chunk.byteLength;
        if (bytes > release.size) throw new Error('update.invalidFile');
        await file.writeFile(chunk);
        const now = performance.now();
        if (now - last >= 250) {
          speed = Math.round(1000 * (bytes - lastBytes) / (now - last));
          lastBytes = bytes;
          last = now;
          progress(bytes, speed);
        }
      }
    } finally { await file.close(); }
    if (bytes !== release.size) throw Object.assign(new Error('Update transfer interrupted'), {retryable: true});
    if (bytes !== lastBytes) progress(bytes, speed || Math.round(1000 * (bytes - lastBytes) / Math.max(1, performance.now() - last)));
  } finally {
    abort.abort();
    clearTimeout(timeout);
  }
}

async function downloadReleaseAsset(release, filename, progress) {
  const partial = partialPath(release, filename);
  await fs.appendFile(partial, '');
  for (let attempt = 0; ; attempt++) {
    try {
      const {size} = await fs.stat(partial);
      if (size > release.size) throw new Error('update.invalidFile');
      progress(size, 0);
      if (size < release.size) await transferPartial(release, partial, size, progress);
      if (!await matchesFile(partial, release)) throw new Error('update.invalidFile');
      await fs.rename(partial, filename);
      return;
    } catch (error) {
      if (error.message === 'update.invalidFile') await fs.rm(partial, {force: true});
      if (attempt >= 2 || !(error.retryable || error.name === 'AbortError' || error instanceof TypeError)) throw error;
      await delay(2000 * (attempt + 1));
    }
  }
}

function runInstaller(installer, executable) {
  const powershell = path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', 'WindowsPowerShell', 'v1.0', 'powershell.exe');
  const script = [
    "$ErrorActionPreference = 'Stop'",
    '$options = "/S /FASTUPDATE=" + $env:FAST_UPDATE_PID + " /D=" + $env:FAST_UPDATE_DIR',
    '$setup = Start-Process -FilePath $env:FAST_UPDATE_INSTALLER -ArgumentList $options -Verb RunAs -PassThru',
    "[Console]::WriteLine('FAST_UPDATE_STARTED')",
    '$setup.WaitForExit()',
    'Start-Process -FilePath $env:FAST_UPDATE_EXE',
  ].join('\n');
  return new Promise((resolve, reject) => {
    const child = spawn(powershell, ['-NoProfile', '-NonInteractive', '-Command', script], {
      detached: true,
      windowsHide: true,
      stdio: ['ignore', 'pipe', 'ignore'],
      env: {...process.env, FAST_UPDATE_PID: String(process.pid), FAST_UPDATE_INSTALLER: installer,
        FAST_UPDATE_DIR: path.dirname(executable), FAST_UPDATE_EXE: executable},
    });
    let output = '';
    child.stdout.setEncoding('utf8').on('data', data => {
      output += data;
      if (output.includes('FAST_UPDATE_STARTED')) {
        child.stdout.destroy();
        child.unref();
        resolve();
      }
    });
    child.once('error', reject);
    child.once('exit', code => reject(new Error('Installer launcher exited with code ' + code)));
  });
}

class AppUpdater {
  constructor({version, folder, notify, log}) {
    this.version = version;
    this.folder = folder;
    this.notify = notify;
    this.log = log;
    this.state = 'idle';
    this.release = null;
  }

  show(state, detail = {}) {
    this.state = state;
    const release = this.release && {version: this.release.version, size: this.release.size, notes: this.release.notes};
    this.notify({type: 'appUpdate', state, release, ...detail});
  }

  filename() {
    return path.join(this.folder, 'FAST-Video-Downloader-' + this.release.version + '.exe');
  }

  async check(snoozedUntil) {
    try {
      this.release = selectInstaller(await latestRelease(repository), this.version, 'exe');
      if (!this.release || snoozedUntil > Date.now()) return;
      this.show(await matchesFile(this.filename(), this.release) ? 'ready' : 'available');
      if (this.state === 'available' && await hasPartialUpdate(this.release, this.filename())) void this.download();
    } catch (error) {
      this.log('App update check failed: ' + error.message);
    }
  }

  dismiss() {
    if (this.state !== 'available') return false;
    this.show('idle');
    return true;
  }

  async download() {
    if (this.state !== 'available' || !this.release) return;
    this.show('preparing');
    try {
      await fs.mkdir(this.folder, {recursive: true});
      await downloadReleaseAsset(this.release, this.filename(), (bytes, speed) => {
        this.show('downloading', {bytes, speed, total: this.release.size});
      });
      this.show('ready', {completedAt: Date.now()});
    } catch (error) {
      this.log('App update download failed: ' + error.message);
      this.show('available', {message: error.message === 'update.invalidFile' ? error.message : 'update.downloadFailed'});
    }
  }

  async install(executable) {
    if (this.state !== 'ready') return false;
    this.show('installing');
    if (!await matchesFile(this.filename(), this.release)) {
      this.show('available', {message: 'update.invalidFile'});
      return false;
    }
    try {
      await runInstaller(this.filename(), executable);
      return true;
    } catch (error) {
      this.log('App installer could not start: ' + error.message);
      this.show('ready', {message: 'update.installFailed'});
      return false;
    }
  }
}

module.exports = {AppUpdater, latestRelease, newerVersion, selectInstaller, selectEngineRelease, downloadReleaseAsset, hasPartialUpdate, fifteenDays};
