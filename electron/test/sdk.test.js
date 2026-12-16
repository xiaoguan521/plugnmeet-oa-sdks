'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { EventEmitter } = require('node:events');

const sdk = require('../index');

function createMockElectron({
  platform = 'win32',
  macScreenStatus = 'granted',
  sources = [],
  sourcesError = null,
  failLoad = false,
} = {}) {
  const ipcHandlers = new Map();
  const ipcEmitter = new EventEmitter();
  const appEmitter = new EventEmitter();
  const createdWindows = [];
  const messageBoxes = [];
  const externalUrls = [];
  let shouldFailLoad = failLoad;
  const activeBlockers = new Set();
  let nextBlockerId = 1;
  const powerSaveBlocker = {
    starts: [],
    stops: [],
    start(type) {
      const id = nextBlockerId++;
      this.starts.push({ id, type });
      activeBlockers.add(id);
      return id;
    },
    stop(id) {
      this.stops.push(id);
      activeBlockers.delete(id);
    },
    isStarted(id) {
      return activeBlockers.has(id);
    },
  };

  class FakeSession {
    constructor() {
      this.displayMediaHandler = null;
      this.permReqHandler = null;
      this.permCheckHandler = null;
      this.preconnects = [];
      this.proxyConfigs = [];
    }
    setDisplayMediaRequestHandler(fn) {
      this.displayMediaHandler = fn;
    }
    setPermissionRequestHandler(fn) {
      this.permReqHandler = fn;
    }
    setPermissionCheckHandler(fn) {
      this.permCheckHandler = fn;
    }
    preconnect(opts) {
      this.preconnects.push(opts);
    }
    async setProxy(cfg) {
      this.proxyConfigs.push(cfg);
    }
  }

  const defaultSession = new FakeSession();
  const partitions = new Map();
  const session = {
    defaultSession,
    fromPartition(name) {
      if (!partitions.has(name)) partitions.set(name, new FakeSession());
      return partitions.get(name);
    },
  };

  class FakeWebContents extends EventEmitter {
    constructor(ses) {
      super();
      this.session = ses || defaultSession;
      this._url = '';
      this.windowOpenHandler = null;
      this.execScripts = [];
      this.closeProbeResult = 'unhandled';
    }
    getURL() {
      return this._url;
    }
    setWindowOpenHandler(fn) {
      this.windowOpenHandler = fn;
    }
    setAudioMuted(muted) {
      this.muted = muted;
    }
    async executeJavaScript(code) {
      this.execScripts.push(code);
      if (code.includes('pnm:request-close')) {
        return this.closeProbeResult;
      }
      return undefined;
    }
  }

  class FakeBrowserWindow extends EventEmitter {
    constructor(opts) {
      super();
      this.opts = opts;
      this.destroyed = false;
      this.shown = false;
      this.minimized = false;
      this.restored = 0;
      this.focused = 0;
      this.reloaded = 0;
      this.loadedFile = null;
      this.loadedQuery = null;
      this.loadedUrl = null;
      this.webContents = new FakeWebContents(
        opts && opts.webPreferences && opts.webPreferences.partition
          ? session.fromPartition(opts.webPreferences.partition)
          : defaultSession,
      );
      createdWindows.push(this);
    }
    setMenuBarVisibility() {}
    isDestroyed() {
      return this.destroyed;
    }
    destroy() {
      this.destroyed = true;
    }
    isMinimized() {
      return this.minimized;
    }
    restore() {
      this.minimized = false;
      this.restored += 1;
    }
    isVisible() {
      return true;
    }
    focus() {
      this.focused += 1;
    }
    reload() {
      this.reloaded += 1;
    }
    getMediaSourceId() {
      return 'window:picker-self:0';
    }
    show() {
      this.shown = true;
    }
    close() {
      if (!this.destroyed) {
        this.destroyed = true;
        this.emit('closed');
      }
    }
    async loadFile(filePath, opts) {
      this.loadedFile = filePath;
      this.loadedQuery = opts && opts.query;
      this.emit('ready-to-show');
    }
    async loadURL(url) {
      this.loadedUrl = url;
      this.webContents._url = url;
      if (shouldFailLoad) {
        this.webContents.emit('did-fail-load');
        return;
      }
      this.webContents.emit('did-finish-load');
    }
  }

  FakeBrowserWindow.getFocusedWindow = () => createdWindows[0] || null;
  FakeBrowserWindow.fromWebContents = () => createdWindows[0] || null;
  FakeBrowserWindow.getAllWindows = () => createdWindows;

  const ipcMain = {
    handle(ch, fn) {
      ipcHandlers.set(ch, fn);
    },
    removeHandler(ch) {
      ipcHandlers.delete(ch);
    },
    on(ch, fn) {
      ipcEmitter.on(ch, fn);
    },
    removeListener(ch, fn) {
      ipcEmitter.removeListener(ch, fn);
    },
  };

  const dialog = {
    nextSyncChoice: 0,
    nextAsyncChoice: 0,
    showMessageBoxSync(_win, opts) {
      messageBoxes.push(opts);
      return this.nextSyncChoice;
    },
    async showMessageBox(_win, opts) {
      messageBoxes.push(opts);
      return { response: this.nextAsyncChoice };
    },
  };

  const electron = {
    app: appEmitter,
    BrowserWindow: FakeBrowserWindow,
    session,
    powerSaveBlocker,
    desktopCapturer: {
      async getSources() {
        if (sourcesError) {
          throw sourcesError;
        }
        return sources;
      },
    },
    ipcMain,
    dialog,
    shell: {
      openExternal(url) {
        externalUrls.push(url);
        return Promise.resolve();
      },
    },
    systemPreferences: {
      getMediaAccessStatus() {
        return macScreenStatus;
      },
    },
  };

  return {
    electron,
    app: appEmitter,
    defaultSession,
    powerSaveBlocker,
    ipcHandlers,
    ipcEmitter,
    createdWindows,
    messageBoxes,
    externalUrls,
    platform,
    setFailLoad(flag) {
      shouldFailLoad = flag;
    },
  };
}

test('normalizeOrigin and isOriginAllowed enforce strict origin matching', () => {
  assert.equal(sdk.normalizeOrigin('https://Meet.Example.com:443/room?a=1'), 'https://meet.example.com');
  assert.equal(sdk.normalizeOrigin('javascript:alert(1)'), '');
  assert.equal(sdk.normalizeOrigin('*'), '*');

  const allowed = new Set(['https://meet.example.com']);
  assert.equal(sdk.isOriginAllowed('https://meet.example.com/?access_token=abc', allowed), true);
  assert.equal(sdk.isOriginAllowed('https://evil.example.com/', allowed), false);
  assert.equal(sdk.isOriginAllowed('https://anything.test/', new Set(['*'])), true);
});

test('buildDisplayMediaCallbackPayload only attaches loopback audio on Windows', () => {
  const src = { id: 'screen:0:0', name: 'Entire screen' };
  assert.deepEqual(sdk.buildDisplayMediaCallbackPayload(src, true, 'win32'), {
    video: src,
    audio: 'loopback',
  });
  assert.deepEqual(sdk.buildDisplayMediaCallbackPayload(src, false, 'win32'), {
    video: src,
  });
  // macOS & Linux (UOS / Kylin) must NOT attach loopback audio in Electron 22
  assert.deepEqual(sdk.buildDisplayMediaCallbackPayload(src, true, 'darwin'), {
    video: src,
  });
  assert.deepEqual(sdk.buildDisplayMediaCallbackPayload(src, true, 'linux'), {
    video: src,
  });
  assert.deepEqual(sdk.buildDisplayMediaCallbackPayload(null, true, 'win32'), {});
});

test('formatCapturerSources filters self picker window and normalizes names', () => {
  const mkImg = (val) => ({
    isEmpty: () => !val,
    toDataURL: () => val,
  });
  const list = sdk.formatCapturerSources(
    [
      { id: 'screen:0:0', name: 'Entire Screen', thumbnail: mkImg('data:image/png;base64,AAA') },
      { id: 'window:picker-self:0', name: 'OA Picker', thumbnail: mkImg('data:image/png;base64,BBB') },
      { id: 'window:100:0', name: 'WPS 文档', thumbnail: mkImg('data:image/png;base64,CCC'), appIcon: mkImg('data:image/png;base64,ICO') },
    ],
    ['window:picker-self:0'],
  );

  assert.equal(list.length, 2);
  assert.equal(list[0].kind, 'screen');
  assert.equal(list[0].name, '屏幕 1');
  assert.equal(list[1].kind, 'window');
  assert.equal(list[1].name, 'WPS 文档');
  assert.equal(list[1].appIconDataUrl, 'data:image/png;base64,ICO');
});

test('openPlugNmeetWindow end-to-end: permissions, picker confirm, leave guard, external links', async () => {
  const srcScreen = {
    id: 'screen:1:0',
    name: 'Screen 1',
    thumbnail: { isEmpty: () => false, toDataURL: () => 'data:image/png;base64,S1' },
  };
  const mock = createMockElectron({ platform: 'win32', sources: [srcScreen] });

  const win = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=tok123', {
    _electron: mock.electron,
    platform: 'win32',
  });

  assert.equal(win.loadedUrl, 'https://meet.example.com/?access_token=tok123');
  assert.ok(mock.defaultSession.displayMediaHandler);
  assert.ok(mock.defaultSession.permReqHandler);

  // 1. Permission allowed for meeting origin, denied for unrelated origin
  let permGranted = null;
  mock.defaultSession.permReqHandler(win.webContents, 'media', (ok) => {
    permGranted = ok;
  }, { requestingUrl: 'https://meet.example.com/' });
  assert.equal(permGranted, true);

  mock.defaultSession.permReqHandler(win.webContents, 'media', (ok) => {
    permGranted = ok;
  }, { requestingUrl: 'https://other.example.com/' });
  assert.equal(permGranted, false);

  // 2. Display media request opens picker, confirms selection with Windows loopback audio
  const callbackPromise = new Promise((resolve) => {
    mock.defaultSession.displayMediaHandler(
      { frame: { url: 'https://meet.example.com/' } },
      resolve,
    );
  });

  // Wait a tick for picker window creation
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(mock.createdWindows.length, 2);
  const pickerWin = mock.createdWindows[1];
  const reqId = pickerWin.loadedQuery.reqId;
  assert.ok(reqId);

  const fetched = await mock.ipcHandlers.get(`pnm-picker:${reqId}:get-sources`)();
  assert.equal(fetched.supportsAudioLoopback, true);
  assert.equal(fetched.sources.length, 1);

  mock.ipcEmitter.emit(`pnm-picker:${reqId}:confirm`, {}, { sourceId: 'screen:1:0', shareAudio: true });
  const payload = await callbackPromise;
  assert.equal(payload.video, srcScreen);
  assert.equal(payload.audio, 'loopback');
  // IPC handler cleaned up after picker closes
  assert.equal(mock.ipcHandlers.has(`pnm-picker:${reqId}:get-sources`), false);

  // 3. Leave confirmation: choice 0 stays, choice 1 allows close (event.preventDefault)
  let prevented = false;
  mock.electron.dialog.nextSyncChoice = 0;
  win.webContents.emit('will-prevent-unload', { preventDefault: () => { prevented = true; } });
  assert.equal(prevented, false);

  mock.electron.dialog.nextSyncChoice = 1;
  win.webContents.emit('will-prevent-unload', { preventDefault: () => { prevented = true; } });
  assert.equal(prevented, true);

  // 4. External link handler routes http(s) to shell.openExternal
  const res = win.webContents.windowOpenHandler({ url: 'https://meet.example.com/download/recording/abc' });
  assert.deepEqual(res, { action: 'deny' });
  assert.deepEqual(mock.externalUrls, ['https://meet.example.com/download/recording/abc']);
});

test('macOS denied screen recording permission shows guidance dialog and resolves empty callback', async () => {
  const mock = createMockElectron({ platform: 'darwin', macScreenStatus: 'denied' });
  sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=tok', {
    _electron: mock.electron,
    platform: 'darwin',
  });

  const payload = await new Promise((resolve) => {
    mock.defaultSession.displayMediaHandler(
      { frame: { url: 'https://meet.example.com/' } },
      resolve,
    );
  });

  assert.deepEqual(payload, {});
  assert.equal(mock.messageBoxes.length, 1);
  assert.match(mock.messageBoxes[0].message, /屏幕录制权限/);
  assert.equal(
    mock.externalUrls[0],
    'x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture',
  );
});

test('302 redirect from OA relay URL to meeting origin auto-trusts final origin when no explicit allowlist', () => {
  const mock = createMockElectron({ platform: 'linux' });
  const win = sdk.openPlugNmeetWindow('https://oa.internal/meeting/join?id=123', {
    _electron: mock.electron,
    platform: 'linux',
  });

  // Simulate 302 redirect to actual PlugNmeet meeting origin
  win.webContents.emit(
    'did-redirect-navigation',
    {},
    'https://meet.example.com/?access_token=abc',
    false,
    true,
  );

  let granted = false;
  mock.defaultSession.permReqHandler(
    win.webContents,
    'media',
    (ok) => {
      granted = ok;
    },
    { requestingUrl: 'https://meet.example.com/' },
  );
  assert.equal(granted, true);
});

test('Linux picker uses alwaysOnTop instead of modal, focuses existing picker on re-trigger, and validates IPC sender', async () => {
  const srcScreen = {
    id: 'screen:0:0',
    name: 'Screen 1',
    thumbnail: { isEmpty: () => false, toDataURL: () => 'data:image/png;base64,S1' },
  };
  const mock = createMockElectron({ platform: 'linux', sources: [srcScreen] });
  const win = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=tok', {
    _electron: mock.electron,
    platform: 'linux',
  });

  const firstShare = new Promise((resolve) => {
    mock.defaultSession.displayMediaHandler({ frame: { url: 'https://meet.example.com/' } }, resolve);
  });
  await new Promise((r) => setTimeout(r, 10));

  const pickerWin = mock.createdWindows[1];
  assert.equal(pickerWin.opts.modal, false);
  assert.equal(pickerWin.opts.alwaysOnTop, true);

  // Re-triggering while picker is open focuses existing picker and resolves second callback cleanly
  const secondPayload = await new Promise((resolve) => {
    mock.defaultSession.displayMediaHandler({ frame: { url: 'https://meet.example.com/' } }, resolve);
  });
  assert.deepEqual(secondPayload, {});
  assert.equal(pickerWin.focused, 1);

  // Spoofed sender from another webContents is rejected
  const reqId = pickerWin.loadedQuery.reqId;
  const spoofed = await mock.ipcHandlers.get(`pnm-picker:${reqId}:get-sources`)({ sender: win.webContents });
  assert.deepEqual(spoofed.sources, []);

  // Legitimate sender succeeds and Linux strips audio loopback
  const realRes = await mock.ipcHandlers.get(`pnm-picker:${reqId}:get-sources`)({ sender: pickerWin.webContents });
  assert.equal(realRes.supportsAudioLoopback, false);
  assert.equal(realRes.sources.length, 1);

  mock.ipcEmitter.emit(
    `pnm-picker:${reqId}:confirm`,
    { sender: pickerWin.webContents },
    { sourceId: 'screen:0:0', shareAudio: true },
  );
  const firstPayload = await firstShare;
  assert.deepEqual(firstPayload, { video: srcScreen });
});

test('warmupPlugNmeet caches assets via hidden window without default preconnect, supports opt-in preconnect, and deduplicates', async () => {
  const mock = createMockElectron({ platform: 'win32' });
  const ran1 = await sdk.warmupPlugNmeet('https://meet.example.com/some-path', {
    partition: 'persist:plugnmeet',
    delayMs: 0,
    settleMs: 10,
    timeoutMs: 1000,
    _electron: mock.electron,
  });
  assert.equal(ran1, true);

  const ses = mock.electron.session.fromPartition('persist:plugnmeet');
  // Preconnect is disabled by default to avoid Chromium 108 socket pool contention
  assert.equal(ses.preconnects.length, 0);
  assert.equal(mock.createdWindows.length, 1);
  const warmWin = mock.createdWindows[0];
  assert.equal(warmWin.opts.show, false);
  assert.equal(warmWin.loadedUrl, 'https://meet.example.com/');
  assert.equal(warmWin.webContents.muted, true);
  assert.equal(warmWin.isDestroyed(), true);

  // Calling again for same session + origin is deduplicated
  const ran2 = await sdk.warmupPlugNmeet('https://meet.example.com', {
    partition: 'persist:plugnmeet',
    delayMs: 0,
    _electron: mock.electron,
  });
  assert.equal(ran2, false);
  assert.equal(mock.createdWindows.length, 1);
  assert.deepEqual(warmWin.webContents.windowOpenHandler({ url: 'https://evil.example' }), {
    action: 'deny',
  });

  // Explicit preconnect: true invokes session.preconnect
  const ran3 = await sdk.warmupPlugNmeet('https://meet2.example.com', {
    partition: 'persist:plugnmeet',
    delayMs: 0,
    preloadAssets: false,
    preconnect: true,
    _electron: mock.electron,
  });
  assert.equal(ran3, true);
  assert.equal(ses.preconnects.length, 1);
  assert.equal(ses.preconnects[0].url, 'https://meet2.example.com');
});

test('warmupPlugNmeet rolls back on load failure, allows upgrade from preconnect-only, and aborts on before-quit', async () => {
  const mock = createMockElectron({ platform: 'win32', failLoad: true });

  // First attempt fails -> returns false and rolls back so a retry can succeed
  const failed = await sdk.warmupPlugNmeet('https://meet.example.com', {
    delayMs: 0,
    settleMs: 10,
    _electron: mock.electron,
  });
  assert.equal(failed, false);
  assert.equal(mock.createdWindows.length, 1);
  assert.equal(mock.createdWindows[0].isDestroyed(), true);

  // No-op (preloadAssets: false without preconnect: true) returns false without reserving cache
  const noop = await sdk.warmupPlugNmeet('https://meet.example.com', {
    delayMs: 0,
    preloadAssets: false,
    _electron: mock.electron,
  });
  assert.equal(noop, false);

  // Preconnect-only succeeds (level 1), then full preloadAssets upgrades to level 2
  const netOnly = await sdk.warmupPlugNmeet('https://meet.example.com', {
    delayMs: 0,
    preloadAssets: false,
    preconnect: true,
    _electron: mock.electron,
  });
  assert.equal(netOnly, true);
  assert.equal(mock.createdWindows.length, 1);

  mock.setFailLoad(false);
  const upgraded = await sdk.warmupPlugNmeet('https://meet.example.com', {
    delayMs: 0,
    settleMs: 10,
    preloadAssets: true,
    _electron: mock.electron,
  });
  assert.equal(upgraded, true);
  assert.equal(mock.createdWindows.length, 2);
  assert.equal(mock.createdWindows[1].isDestroyed(), true);

  // Aborting during delayMs via app before-quit prevents creating a window
  const quitMock = createMockElectron({ platform: 'win32' });
  const pending = sdk.warmupPlugNmeet('https://meet.example.com', {
    delayMs: 5000,
    _electron: quitMock.electron,
  });
  quitMock.app.emit('before-quit');
  const aborted = await pending;
  assert.equal(aborted, false);
  assert.equal(quitMock.createdWindows.length, 0);
});

test('openPlugNmeetWindow enforces independent window by default, delegates close to in-page modal, and aborts active warmup', async () => {
  const mock = createMockElectron({ platform: 'win32' });
  const fakeParent = new mock.electron.BrowserWindow({ title: 'OA Main' });

  // Start a delayed warmup on the same partition
  const warmupPromise = sdk.warmupPlugNmeet('https://meet.example.com', {
    partition: 'persist:plugnmeet',
    delayMs: 5000,
    _electron: mock.electron,
  });

  // Even if caller passes parent, window stays independent unless attachToParent: true
  const win = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=abc', {
    parent: fakeParent,
    partition: 'persist:plugnmeet',
    proxyConfig: { mode: 'direct' },
    _electron: mock.electron,
  });

  assert.equal(win.opts.parent, undefined);
  assert.equal(win.opts.modal, false);
  assert.equal(win.opts.skipTaskbar, false);

  // Opening a real meeting window immediately aborts any in-flight warmup on that session
  const warmupRan = await warmupPromise;
  assert.equal(warmupRan, false);

  const ses = mock.electron.session.fromPartition('persist:plugnmeet');
  assert.deepEqual(ses.proxyConfigs, [{ mode: 'direct' }]);

  // 1) Clicking "×" when in-meeting page handles pnm:request-close keeps window open
  win.webContents.closeProbeResult = 'handled';
  let prevented = false;
  win.emit('close', { preventDefault: () => { prevented = true; } });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(prevented, true);
  assert.equal(win.isDestroyed(), false);

  // 2) After user clicks Leave/End Meeting, page marks __PNM_ALLOW_WINDOW_CLOSE__ -> allow-direct closes window cleanly
  win.webContents.closeProbeResult = 'allow-direct';
  win.emit('close', { preventDefault: () => {} });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(win.isDestroyed(), true);
});

test('openPlugNmeetWindow reuses and focuses existing window for same URL and token, and allows reopen after close', () => {
  const mock = createMockElectron({ platform: 'win32' });
  const url = 'https://meet.example.com/?access_token=dup-tok-1';

  const win1 = sdk.openPlugNmeetWindow(url, { _electron: mock.electron });
  win1.minimized = true;

  // Opening same origin + path + access_token (even with extra param or hash) reuses win1
  const win2 = sdk.openPlugNmeetWindow('https://MEET.EXAMPLE.COM/?foo=1&access_token=dup-tok-1#top', {
    _electron: mock.electron,
  });
  assert.equal(win2, win1);
  assert.equal(mock.createdWindows.length, 1);
  assert.equal(win1.restored, 1);
  assert.equal(win1.focused, 1);

  // Different token opens a separate window
  const win3 = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=dup-tok-2', {
    _electron: mock.electron,
  });
  assert.notEqual(win3, win1);
  assert.equal(mock.createdWindows.length, 2);

  // Closing win1 clears cache so reopening url creates a fresh window
  win1.close();
  const win4 = sdk.openPlugNmeetWindow(url, { _electron: mock.electron });
  assert.notEqual(win4, win1);
  assert.equal(mock.createdWindows.length, 3);
});

test('openPlugNmeetWindow awaits setProxy before loadURL and supports partition inside browserWindowOptions', async () => {
  const mock = createMockElectron({ platform: 'win32' });
  const events = [];
  const ses = mock.electron.session.fromPartition('persist:custom');
  ses.setProxy = async (cfg) => {
    await new Promise((r) => setTimeout(r, 15));
    ses.proxyConfigs.push(cfg);
    events.push('proxy-ready');
  };

  const OrigBrowserWindow = mock.electron.BrowserWindow;
  class TrackingBrowserWindow extends OrigBrowserWindow {
    async loadURL(url) {
      events.push('load-url');
      return super.loadURL(url);
    }
  }
  mock.electron.BrowserWindow = TrackingBrowserWindow;

  const url = 'https://meet.example.com/?access_token=proxy-order-tok';
  const win1 = sdk.openPlugNmeetWindow(url, {
    proxyConfig: { mode: 'direct' },
    browserWindowOptions: { webPreferences: { partition: 'persist:custom' } },
    _electron: mock.electron,
  });

  // Immediately before setProxy resolves, loadURL has NOT fired yet
  assert.deepEqual(events, []);
  await new Promise((r) => setTimeout(r, 30));
  assert.deepEqual(events, ['proxy-ready', 'load-url']);

  // Deduplication works even when partition was passed inside browserWindowOptions.webPreferences
  const win2 = sdk.openPlugNmeetWindow(url, {
    browserWindowOptions: { webPreferences: { partition: 'persist:custom' } },
    _electron: mock.electron,
  });
  assert.equal(win2, win1);
});

test('picker.html inline script has valid JavaScript syntax', () => {
  const html = fs.readFileSync(path.join(__dirname, '..', 'picker.html'), 'utf8');
  const match = html.match(/<script>([\s\S]*?)<\/script>/);
  assert.ok(match, 'picker.html should contain inline script');
  // eslint-disable-next-line no-new-func
  assert.doesNotThrow(() => new Function(match[1]));
});

function makeFakeJwt(payloadObj) {
  const b64url = (obj) =>
    Buffer.from(JSON.stringify(obj), 'utf8')
      .toString('base64')
      .replace(/=/g, '')
      .replace(/\+/g, '-')
      .replace(/\//g, '_');
  return `${b64url({ alg: 'HS256', typ: 'JWT' })}.${b64url(payloadObj)}.fake_sig`;
}

test('openPlugNmeetWindow deduplicates re-issued JWT tokens for the same room_id and user_id', () => {
  const mock = createMockElectron({ platform: 'win32' });
  const tok1 = makeFakeJwt({ room_id: 'room-888', user_id: 'host-1', exp: 1800000100 });
  const tok2 = makeFakeJwt({ room_id: 'room-888', user_id: '', sub: 'host-1', exp: 1800000900 });
  const tokOtherRoom = makeFakeJwt({ room_id: 'room-999', user_id: 'host-1', exp: 1800000900 });

  assert.equal(
    sdk.buildMeetingWindowKey(`https://meet.example.com/?access_token=${tok1}`),
    sdk.buildMeetingWindowKey(`https://meet.example.com/?access_token=${tok2}`),
  );

  const win1 = sdk.openPlugNmeetWindow(`https://meet.example.com/?access_token=${tok1}`, {
    _electron: mock.electron,
  });
  win1.minimized = true;

  // Re-issued token for same room + user focuses existing window instead of opening duplicate
  const win2 = sdk.openPlugNmeetWindow(`https://meet.example.com/?access_token=${tok2}`, {
    _electron: mock.electron,
  });
  assert.equal(win2, win1);
  assert.equal(mock.createdWindows.length, 1);
  assert.equal(win1.restored, 1);
  assert.equal(win1.focused, 1);

  // Different room opens a separate window
  const win3 = sdk.openPlugNmeetWindow(`https://meet.example.com/?access_token=${tokOtherRoom}`, {
    _electron: mock.electron,
  });
  assert.notEqual(win3, win1);
  assert.equal(mock.createdWindows.length, 2);
});

test('powerSaveBlocker ref-counts open meeting windows, forwards icon, and invokes onClosed', () => {
  const mock = createMockElectron({ platform: 'win32' });
  let closedCount = 0;

  const win1 = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=ps-1', {
    icon: '/tmp/meet.ico',
    onClosed: () => {
      closedCount += 1;
    },
    _electron: mock.electron,
  });
  assert.equal(win1.opts.icon, '/tmp/meet.ico');
  assert.equal(mock.powerSaveBlocker.starts.length, 1);
  assert.equal(mock.powerSaveBlocker.starts[0].type, 'prevent-display-sleep');
  assert.equal(mock.powerSaveBlocker.stops.length, 0);

  const win2 = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=ps-2', {
    _electron: mock.electron,
  });
  // Second window reuses active blocker
  assert.equal(mock.powerSaveBlocker.starts.length, 1);

  // Closing first window fires onClosed but keeps blocker active until all meeting windows close
  win1.close();
  assert.equal(closedCount, 1);
  assert.equal(mock.powerSaveBlocker.stops.length, 0);

  // Closing last window releases powerSaveBlocker
  win2.close();
  assert.deepEqual(mock.powerSaveBlocker.stops, [mock.powerSaveBlocker.starts[0].id]);
});

test('render-process-gone prompts recovery and reloads or closes on user choice', async () => {
  const mock = createMockElectron({ platform: 'win32' });
  const errors = [];
  const win = sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=crash-1', {
    onError: (e) => errors.push(e),
    _electron: mock.electron,
  });

  // clean-exit does not prompt
  win.webContents.emit('render-process-gone', {}, { reason: 'clean-exit' });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(mock.messageBoxes.length, 0);

  // crashed + user chooses "重新加载" (0) -> calls win.reload(); concurrent second crash does not stack dialogs
  let resolveBox;
  const origShowBox = mock.electron.dialog.showMessageBox.bind(mock.electron.dialog);
  mock.electron.dialog.showMessageBox = (_w, opts) => {
    mock.messageBoxes.push(opts);
    return new Promise((r) => {
      resolveBox = r;
    });
  };
  win.webContents.emit('render-process-gone', {}, { reason: 'crashed' });
  win.webContents.emit('render-process-gone', {}, { reason: 'crashed' });
  assert.equal(mock.messageBoxes.length, 1);
  assert.match(mock.messageBoxes[0].title, /异常中断/);
  resolveBox({ response: 0 });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(win.reloaded, 1);
  assert.equal(win.isDestroyed(), false);
  assert.equal(errors.length, 2);

  mock.electron.dialog.showMessageBox = origShowBox;
  // oom + user chooses "关闭窗口" (1) -> destroys window
  mock.electron.dialog.nextAsyncChoice = 1;
  win.webContents.emit('render-process-gone', {}, { reason: 'oom' });
  await new Promise((r) => setTimeout(r, 10));
  assert.equal(win.isDestroyed(), true);
});

test('Linux screen picker returns structured error & platform hint when getSources fails', async () => {
  const mock = createMockElectron({
    platform: 'linux',
    sourcesError: new Error('PipeWire portal unavailable'),
  });
  sdk.openPlugNmeetWindow('https://meet.example.com/?access_token=linux-1', {
    platform: 'linux',
    _electron: mock.electron,
  });

  const sharePromise = new Promise((resolve) => {
    mock.defaultSession.displayMediaHandler({ frame: { url: 'https://meet.example.com/' } }, resolve);
  });
  await new Promise((r) => setTimeout(r, 10));

  const pickerWin = mock.createdWindows[1];
  const reqId = pickerWin.loadedQuery.reqId;
  const res = await mock.ipcHandlers.get(`pnm-picker:${reqId}:get-sources`)({
    sender: pickerWin.webContents,
  });
  assert.equal(res.platform, 'linux');
  assert.deepEqual(res.sources, []);
  assert.match(res.error, /PipeWire portal unavailable/);

  mock.ipcEmitter.emit(`pnm-picker:${reqId}:cancel`, { sender: pickerWin.webContents });
  assert.deepEqual(await sharePromise, {});
});
