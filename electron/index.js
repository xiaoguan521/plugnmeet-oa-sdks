'use strict';

const {
  supportsLoopbackAudio,
  buildDisplayMediaCallbackPayload,
  formatCapturerSources,
  showScreenPicker,
} = require('./picker');

const ALLOWED_PERMISSIONS = new Set([
  'media',
  'mediaKeySystem',
  'display-capture',
  'clipboard-read',
  'clipboard-sanitized-write',
  'notifications',
  'fullscreen',
]);

// Track per-session state so multiple meeting windows sharing defaultSession cooperate cleanly.
const sessionStates = new WeakMap();
const attachedWindows = new WeakSet();
const warmedOriginsBySession = new WeakMap();
const activeWarmupAbortersBySession = new WeakMap();
const openMeetingWindowsBySession = new WeakMap();
const powerSaveStatesByBlocker = new WeakMap();

/**
 * Decode a JWT payload (middle segment) without verifying signature.
 * Used purely for extracting room_id / user_id to deduplicate open windows.
 *
 * @param {string} token
 * @returns {Record<string, unknown>|null}
 */
function decodeJwtPayload(token) {
  if (!token || typeof token !== 'string') return null;
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[1]) return null;
  try {
    const b64 = parts[1].replace(/-/g, '+').replace(/_/g, '/');
    const padded = b64 + '='.repeat((4 - (b64.length % 4)) % 4);
    const json = Buffer.from(padded, 'base64').toString('utf8');
    const parsed = JSON.parse(json);
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

/**
 * Build a stable deduplication key for a meeting join URL.
 * When `access_token` is a valid JWT containing `room_id` and `user_id`/`sub`,
 * deduplicates by `(origin, pathname, room_id, user_id)` so re-issued tokens
 * for the same host/user in the same room focus the existing window instead of
 * opening a duplicate window. Falls back to exact `access_token` or full URL.
 *
 * @param {string} rawUrl
 * @returns {string}
 */
function buildMeetingWindowKey(rawUrl) {
  if (!rawUrl || typeof rawUrl !== 'string') return '';
  try {
    const u = new URL(rawUrl.trim());
    if (u.protocol !== 'https:' && u.protocol !== 'http:') {
      return '';
    }
    const token = u.searchParams.get('access_token');
    const base = `${u.origin.toLowerCase()}${u.pathname}`;
    if (token) {
      const payload = decodeJwtPayload(token);
      const roomId = payload && typeof payload.room_id === 'string' ? payload.room_id.trim() : '';
      const userId =
        (payload && typeof payload.user_id === 'string' && payload.user_id.trim()) ||
        (payload && typeof payload.sub === 'string' && payload.sub.trim()) ||
        '';
      if (roomId && userId) {
        return `${base}#room=${encodeURIComponent(roomId)}&user=${encodeURIComponent(userId)}`;
      }
      return `${base}?access_token=${token}`;
    }
    u.hash = '';
    return `${u.origin.toLowerCase()}${u.pathname}${u.search}`;
  } catch {
    return '';
  }
}

function acquirePowerSaveBlocker(powerSaveBlocker, win) {
  if (!powerSaveBlocker || typeof powerSaveBlocker.start !== 'function' || !win) {
    return;
  }
  let entry = powerSaveStatesByBlocker.get(powerSaveBlocker);
  if (!entry) {
    entry = { windows: new Set(), blockerId: null };
    powerSaveStatesByBlocker.set(powerSaveBlocker, entry);
  }
  entry.windows.add(win);
  if (entry.blockerId === null) {
    try {
      entry.blockerId = powerSaveBlocker.start('prevent-display-sleep');
    } catch {
      entry.blockerId = null;
    }
  }
}

function releasePowerSaveBlocker(powerSaveBlocker, win) {
  if (!powerSaveBlocker || !win) {
    return;
  }
  const entry = powerSaveStatesByBlocker.get(powerSaveBlocker);
  if (!entry) {
    return;
  }
  entry.windows.delete(win);
  if (entry.windows.size === 0 && entry.blockerId !== null) {
    const id = entry.blockerId;
    entry.blockerId = null;
    try {
      const started =
        typeof powerSaveBlocker.isStarted === 'function' ? powerSaveBlocker.isStarted(id) : true;
      if (started && typeof powerSaveBlocker.stop === 'function') {
        powerSaveBlocker.stop(id);
      }
    } catch {
      // ignore
    }
  }
}

function focusExistingWindow(win) {
  if (!win || (typeof win.isDestroyed === 'function' && win.isDestroyed())) {
    return false;
  }
  try {
    if (typeof win.isMinimized === 'function' && win.isMinimized() && typeof win.restore === 'function') {
      win.restore();
    }
    if (typeof win.isVisible === 'function' && !win.isVisible() && typeof win.show === 'function') {
      win.show();
    }
    if (typeof win.moveTop === 'function') {
      win.moveTop();
    }
    if (typeof win.focus === 'function') {
      win.focus();
    }
    return true;
  } catch {
    return false;
  }
}

function abortActiveWarmupsForSession(ses) {
  if (!ses) return;
  const aborters = activeWarmupAbortersBySession.get(ses);
  if (!aborters || aborters.size === 0) return;
  for (const abort of Array.from(aborters)) {
    try {
      abort();
    } catch {
      // ignore
    }
  }
  aborters.clear();
}

/**
 * Extract normalized origin (`scheme://host[:port]`) from a URL string.
 * Returns empty string if input is invalid.
 *
 * @param {string} rawUrl
 * @returns {string}
 */
function normalizeOrigin(rawUrl) {
  if (!rawUrl || typeof rawUrl !== 'string') return '';
  const trimmed = rawUrl.trim();
  if (trimmed === '*') return '*';
  try {
    const u = new URL(trimmed);
    if (u.protocol !== 'https:' && u.protocol !== 'http:') {
      return '';
    }
    return u.origin.toLowerCase();
  } catch {
    return '';
  }
}

/**
 * Check whether a requesting URL/origin is permitted by the allowedOrigins set.
 *
 * @param {string} requestingUrl
 * @param {Set<string>} allowedOrigins
 * @returns {boolean}
 */
function isOriginAllowed(requestingUrl, allowedOrigins) {
  if (!allowedOrigins || allowedOrigins.size === 0) {
    return false;
  }
  if (allowedOrigins.has('*')) {
    return true;
  }
  const origin = normalizeOrigin(requestingUrl);
  return Boolean(origin && allowedOrigins.has(origin));
}

function getElectron(override) {
  if (override) return override;
  return require('electron');
}

function findOwningMeetingWindow(electron, request, fallbackWin) {
  if (electron.BrowserWindow && typeof electron.BrowserWindow.getAllWindows === 'function') {
    const reqTop = request && request.frame ? request.frame.top || request.frame : null;
    const reqUrl = (request && request.frame && request.frame.url) || '';
    const all = electron.BrowserWindow.getAllWindows();
    if (reqTop) {
      for (const w of all) {
        if (!w || (typeof w.isDestroyed === 'function' && w.isDestroyed())) continue;
        if (w.webContents && w.webContents.mainFrame === reqTop) {
          return w;
        }
      }
    }
    if (reqUrl) {
      for (const w of all) {
        if (!w || (typeof w.isDestroyed === 'function' && w.isDestroyed())) continue;
        if (w.webContents && typeof w.webContents.getURL === 'function' && w.webContents.getURL() === reqUrl) {
          return w;
        }
      }
    }
  }
  if (fallbackWin && (typeof fallbackWin.isDestroyed !== 'function' || !fallbackWin.isDestroyed())) {
    return fallbackWin;
  }
  if (electron.BrowserWindow && typeof electron.BrowserWindow.getFocusedWindow === 'function') {
    const focused = electron.BrowserWindow.getFocusedWindow();
    if (focused && (typeof focused.isDestroyed !== 'function' || !focused.isDestroyed())) {
      return focused;
    }
  }
  return null;
}

function ensureSessionConfigured(ses, electron, opts) {
  const hasExplicitOrigins = Array.isArray(opts.allowedOrigins) && opts.allowedOrigins.length > 0;
  let state = sessionStates.get(ses);
  if (!state) {
    state = {
      allowedOrigins: new Set(),
      explicitAllowList: hasExplicitOrigins,
      pickerActive: false,
      activePickerWin: null,
      allowAudioLoopback: opts.allowAudioLoopback !== false,
      platform: opts.platform || process.platform,
      fallbackPermissionRequestHandler: opts.fallbackPermissionRequestHandler || null,
      fallbackPermissionCheckHandler: opts.fallbackPermissionCheckHandler || null,
      onError: typeof opts.onError === 'function' ? opts.onError : null,
      lastMeetingWindow: null,
    };
    sessionStates.set(ses, state);

    // 1. Register Display Media (Screen Share) handler for Electron 17+ / 22+
    if (typeof ses.setDisplayMediaRequestHandler === 'function') {
      ses.setDisplayMediaRequestHandler(async (request, callback) => {
        const frameUrl =
          (request && request.frame && request.frame.url) ||
          (request && request.securityOrigin) ||
          '';

        // Verify request origin against allowedOrigins when configured.
        if (state.allowedOrigins.size > 0 && !isOriginAllowed(frameUrl, state.allowedOrigins)) {
          callback({});
          return;
        }

        if (state.pickerActive) {
          if (
            state.activePickerWin &&
            (typeof state.activePickerWin.isDestroyed !== 'function' || !state.activePickerWin.isDestroyed()) &&
            typeof state.activePickerWin.focus === 'function'
          ) {
            state.activePickerWin.focus();
          }
          callback({});
          return;
        }

        state.pickerActive = true;
        try {
          const parentWin = findOwningMeetingWindow(electron, request, state.lastMeetingWindow);

          const picked = await showScreenPicker(electron, {
            parent: parentWin,
            platform: state.platform,
            allowAudioLoopback: state.allowAudioLoopback,
            onPickerCreated: (pickerWin) => {
              state.activePickerWin = pickerWin;
            },
          });

          if (!picked || !picked.source) {
            callback({});
            return;
          }

          callback(
            buildDisplayMediaCallbackPayload(picked.source, picked.shareAudio, state.platform),
          );
        } catch (err) {
          // Always invoke callback so renderer's getDisplayMedia() Promise never hangs.
          if (typeof state.onError === 'function') {
            state.onError(err);
          }
          callback({});
        } finally {
          state.activePickerWin = null;
          state.pickerActive = false;
        }
      });
    }

    // 2. Register Permission Request Handler (camera, mic, screen share, clipboard)
    if (typeof ses.setPermissionRequestHandler === 'function') {
      ses.setPermissionRequestHandler((webContents, permission, callback, details) => {
        const reqOrigin =
          (details && (details.requestingUrl || details.securityOrigin)) ||
          (webContents && typeof webContents.getURL === 'function' ? webContents.getURL() : '');

        if (ALLOWED_PERMISSIONS.has(permission) && isOriginAllowed(reqOrigin, state.allowedOrigins)) {
          callback(true);
          return;
        }

        if (typeof state.fallbackPermissionRequestHandler === 'function') {
          state.fallbackPermissionRequestHandler(webContents, permission, callback, details);
          return;
        }
        callback(false);
      });
    }

    // 3. Register Permission Check Handler
    if (typeof ses.setPermissionCheckHandler === 'function') {
      ses.setPermissionCheckHandler((webContents, permission, requestingOrigin, details) => {
        const reqOrigin =
          requestingOrigin ||
          (details && details.securityOrigin) ||
          (webContents && typeof webContents.getURL === 'function' ? webContents.getURL() : '');

        if (ALLOWED_PERMISSIONS.has(permission) && isOriginAllowed(reqOrigin, state.allowedOrigins)) {
          return true;
        }

        if (typeof state.fallbackPermissionCheckHandler === 'function') {
          return state.fallbackPermissionCheckHandler(webContents, permission, requestingOrigin, details);
        }
        return false;
      });
    }
  } else {
    // Update mutable options when re-attached
    if (hasExplicitOrigins) {
      state.explicitAllowList = true;
    }
    if (typeof opts.allowAudioLoopback === 'boolean') {
      state.allowAudioLoopback = opts.allowAudioLoopback;
    }
    if (opts.fallbackPermissionRequestHandler) {
      state.fallbackPermissionRequestHandler = opts.fallbackPermissionRequestHandler;
    }
    if (opts.fallbackPermissionCheckHandler) {
      state.fallbackPermissionCheckHandler = opts.fallbackPermissionCheckHandler;
    }
    if (typeof opts.onError === 'function') {
      state.onError = opts.onError;
    }
  }

  for (const raw of opts.allowedOrigins || []) {
    const norm = normalizeOrigin(raw);
    if (norm) {
      state.allowedOrigins.add(norm);
    }
  }
  for (const raw of opts._autoOrigins || []) {
    const norm = normalizeOrigin(raw);
    if (norm) {
      state.allowedOrigins.add(norm);
    }
  }

  return state;
}

/**
 * Attach PlugNmeet screen-sharing picker, media permissions, leave-guard confirmation,
 * and external link handling to an existing Electron BrowserWindow.
 *
 * @param {import('electron').BrowserWindow} win
 * @param {object} [options]
 * @param {string[]} [options.allowedOrigins] Allowed meeting origins, e.g. ['https://meet.example.com']
 * @param {string} [options.meetingUrl] Optional initial meeting URL (its origin is auto-allowed)
 * @param {boolean} [options.allowAudioLoopback=true] Allow Windows system audio capture checkbox
 * @param {boolean} [options.enableLeaveConfirm=true] Show native confirmation when meeting triggers beforeunload
 * @param {boolean} [options.openExternalLinks=true] Open http(s) popups via shell.openExternal
 * @param {Function} [options.fallbackPermissionRequestHandler]
 * @param {Function} [options.fallbackPermissionCheckHandler]
 * @param {Function} [options.onError]
 * @param {object} [options._electron] Internal dependency injection for unit tests
 * @returns {import('electron').BrowserWindow}
 */
function attachPlugNmeetToWindow(win, options = {}) {
  if (!win || !win.webContents) {
    throw new Error('attachPlugNmeetToWindow: a valid Electron BrowserWindow is required');
  }

  const electron = getElectron(options._electron);
  const { dialog, shell, powerSaveBlocker } = electron;
  const webContents = win.webContents;
  const ses = webContents.session;

  const explicitOrigins = Array.isArray(options.allowedOrigins) ? [...options.allowedOrigins] : [];
  const autoOrigins = [];
  if (options.meetingUrl) {
    autoOrigins.push(options.meetingUrl);
  }
  if (typeof webContents.getURL === 'function') {
    const currentUrl = webContents.getURL();
    if (currentUrl) {
      autoOrigins.push(currentUrl);
    }
  }

  const state = ensureSessionConfigured(ses, electron, {
    ...options,
    allowedOrigins: explicitOrigins,
    _autoOrigins: autoOrigins,
  });
  state.lastMeetingWindow = win;

  // Cancel any in-flight background warmup on this session so it never competes
  // with the real meeting window for Chromium's per-origin socket pool / WebSocket.
  abortActiveWarmupsForSession(ses);

  // When called directly via attachPlugNmeetToWindow (not openPlugNmeetWindow, which awaits
  // setProxy before loadURL), apply proxyConfig right away.
  if (!options._skipAttachProxy && options.proxyConfig && typeof ses.setProxy === 'function') {
    Promise.resolve(ses.setProxy(options.proxyConfig)).catch((err) => {
      if (typeof state.onError === 'function') {
        state.onError(err);
      }
    });
  }

  if (attachedWindows.has(win)) {
    return win;
  }
  attachedWindows.add(win);

  const shouldPreventSleep = options.preventDisplaySleep !== false;
  if (shouldPreventSleep) {
    acquirePowerSaveBlocker(powerSaveBlocker, win);
  }

  const injectSdkMarker = () => {
    if (typeof webContents.executeJavaScript === 'function') {
      Promise.resolve(webContents.executeJavaScript('window.__PNM_ELECTRON_SDK__ = true;')).catch(
        () => {},
      );
    }
  };

  // When OA didn't lock down an explicit allowedOrigins allowlist, automatically trust the final
  // main-frame origin after 302 redirects (e.g. OA relay URL -> https://meet.example.com/?access_token=...).
  if (typeof webContents.on === 'function') {
    const trustMainFrameOrigin = (navUrl) => {
      if (state.explicitAllowList) return;
      const norm = normalizeOrigin(navUrl);
      if (norm) {
        state.allowedOrigins.add(norm);
      }
    };
    webContents.on('did-start-navigation', (_event, navUrl, _isInPlace, isMainFrame) => {
      if (isMainFrame) trustMainFrameOrigin(navUrl);
    });
    webContents.on('did-redirect-navigation', (_event, navUrl, _isInPlace, isMainFrame) => {
      if (isMainFrame) trustMainFrameOrigin(navUrl);
    });
    webContents.on('did-navigate', (_event, navUrl) => {
      trustMainFrameOrigin(navUrl);
    });
    webContents.on('dom-ready', injectSdkMarker);
    webContents.on('did-fail-load', (_event, errorCode, errorDescription, validatedURL, isMainFrame) => {
      if (isMainFrame && errorCode !== -3 && typeof state.onError === 'function') {
        state.onError(new Error(`Meeting page failed to load (${errorCode}): ${errorDescription} [${validatedURL}]`));
      }
    });
    if (options.enableCrashRecovery !== false) {
      let crashDialogOpen = false;
      webContents.on('render-process-gone', (_event, details) => {
        const reason = (details && details.reason) || 'crashed';
        if (reason === 'clean-exit') {
          return;
        }
        if (typeof state.onError === 'function') {
          state.onError(new Error(`Meeting renderer process gone: ${reason}`));
        }
        if (crashDialogOpen || (typeof win.isDestroyed === 'function' && win.isDestroyed())) {
          return;
        }
        if (dialog && typeof dialog.showMessageBox === 'function') {
          crashDialogOpen = true;
          Promise.resolve(
            dialog.showMessageBox(win, {
              type: 'warning',
              buttons: ['重新加载', '关闭窗口'],
              defaultId: 0,
              cancelId: 1,
              noLink: true,
              title: '会议画面异常中断',
              message: '会议页面进程异常退出，是否重新加载以恢复会议？',
              detail: `异常原因：${reason}。\n若重新加载提示令牌已过期，请关闭窗口后在 OA 重新点击进入即可回到原会议。`,
            }),
          )
            .then((res) => {
              if (typeof win.isDestroyed === 'function' && win.isDestroyed()) return;
              if (res && res.response === 0) {
                if (typeof win.reload === 'function') {
                  win.reload();
                } else if (typeof webContents.reload === 'function') {
                  webContents.reload();
                }
              } else if (typeof win.destroy === 'function') {
                win.destroy();
              }
            })
            .catch(() => {})
            .finally(() => {
              crashDialogOpen = false;
            });
        }
      });
    }
  }
  // If attachPlugNmeetToWindow is called after the page has already finished loading,
  // inject the desktop marker immediately so leave/end auto-close still works.
  if (
    typeof webContents.isLoading === 'function' &&
    !webContents.isLoading() &&
    typeof webContents.getURL === 'function' &&
    webContents.getURL()
  ) {
    injectSdkMarker();
  }

  // Handle close button ("×") gracefully:
  // 1) Ask the in-meeting web UI to open its built-in Leave/End Meeting modal so hosts
  //    can choose "End meeting for all" vs "Leave" and connections close cleanly.
  // 2) Once the user confirms Leave/End, the page sets __PNM_ALLOW_WINDOW_CLOSE__ = true
  //    and calls window.close(), which closes immediately without another prompt.
  // 3) For older web builds without pnm:request-close listener, falls back to will-prevent-unload.
  if (options.enableLeaveConfirm !== false && typeof webContents.on === 'function') {
    let allowDirectClose = false;
    let skipUnloadPrompt = false;
    let closeProbeInFlight = false;

    if (typeof win.on === 'function' && typeof webContents.executeJavaScript === 'function') {
      win.on('close', (event) => {
        if (allowDirectClose) {
          return;
        }
        if (closeProbeInFlight) {
          event.preventDefault();
          return;
        }
        event.preventDefault();
        closeProbeInFlight = true;

        const probeScript = `(() => {
          try {
            if (window.__PNM_ALLOW_WINDOW_CLOSE__) return 'allow-direct';
            const ev = new CustomEvent('pnm:request-close', { cancelable: true });
            return window.dispatchEvent(ev) ? 'unhandled' : 'handled';
          } catch (_) {
            return 'unhandled';
          }
        })()`;

        let settled = false;
        const finishProbe = (outcome) => {
          if (settled) return;
          settled = true;
          closeProbeInFlight = false;
          if (outcome === 'handled') {
            return;
          }
          allowDirectClose = true;
          skipUnloadPrompt = outcome === 'allow-direct';
          if (typeof win.isDestroyed !== 'function' || !win.isDestroyed()) {
            if (typeof win.close === 'function') {
              win.close();
            } else if (typeof win.destroy === 'function') {
              win.destroy();
            }
          }
        };

        const timer = setTimeout(() => finishProbe('unhandled'), 600);
        Promise.resolve(webContents.executeJavaScript(probeScript))
          .then((res) => {
            clearTimeout(timer);
            finishProbe(res === 'handled' || res === 'allow-direct' ? res : 'unhandled');
          })
          .catch(() => {
            clearTimeout(timer);
            finishProbe('unhandled');
          });
      });
    }

    webContents.on('will-prevent-unload', (event) => {
      if (skipUnloadPrompt) {
        event.preventDefault();
        return;
      }
      if (!dialog || typeof dialog.showMessageBoxSync !== 'function') {
        event.preventDefault();
        return;
      }
      const choice = dialog.showMessageBoxSync(win, {
        type: 'question',
        buttons: ['留在会议', '退出会议'],
        defaultId: 0,
        cancelId: 0,
        noLink: true,
        title: '离开会议确认',
        message: '您当前仍在视频会议中',
        detail: '关闭窗口将直接退出当前会议，确认要离开吗？',
      });
      // Index 1 = "退出会议": preventDefault() tells Electron to ignore beforeunload and close.
      if (choice === 1) {
        event.preventDefault();
      } else {
        // User chose "留在会议": reset allowDirectClose so subsequent "×" clicks still prompt.
        allowDirectClose = false;
      }
    });
  }

  // Open external http(s) links (downloads, attachments) in default browser instead of blank Electron popups.
  if (options.openExternalLinks !== false && typeof webContents.setWindowOpenHandler === 'function') {
    webContents.setWindowOpenHandler(({ url }) => {
      if (typeof url === 'string' && /^https?:\/\//i.test(url)) {
        if (shell && typeof shell.openExternal === 'function') {
          void shell.openExternal(url);
        }
        return { action: 'deny' };
      }
      return { action: 'deny' };
    });
  }

  if (typeof win.on === 'function') {
    win.on('closed', () => {
      if (shouldPreventSleep) {
        releasePowerSaveBlocker(powerSaveBlocker, win);
      }
      if (state.lastMeetingWindow === win) {
        state.lastMeetingWindow = null;
      }
      if (typeof options.onClosed === 'function') {
        try {
          options.onClosed();
        } catch {
          // ignore
        }
      }
    });
  }

  return win;
}

/**
 * Convenience helper: create a dedicated meeting BrowserWindow, attach all PlugNmeet
 * Electron capabilities (screen picker, permissions, leave guard), and load the join URL.
 *
 * @param {string} joinUrl Full meeting URL, e.g. https://meet.example.com/?access_token=...
 * @param {object} [options]
 * @param {string} [options.title='视频会议']
 * @param {number} [options.width=1280]
 * @param {number} [options.height=800]
 * @param {number} [options.minWidth=960]
 * @param {number} [options.minHeight=640]
 * @param {import('electron').BrowserWindow} [options.parent]
 * @param {string} [options.partition] Optional isolated Electron session partition, e.g. 'persist:plugnmeet'
 * @param {object} [options.browserWindowOptions] Extra BrowserWindow constructor overrides
 * @param {string[]} [options.allowedOrigins]
 * @param {boolean} [options.allowAudioLoopback=true]
 * @param {boolean} [options.enableLeaveConfirm=true]
 * @param {boolean} [options.openExternalLinks=true]
 * @param {object} [options._electron] Internal dependency injection for unit tests
 * @returns {import('electron').BrowserWindow}
 */
function openPlugNmeetWindow(joinUrl, options = {}) {
  const origin = normalizeOrigin(joinUrl);
  if (!origin) {
    throw new Error('openPlugNmeetWindow: joinUrl must be a valid http(s) URL');
  }

  const extra = { ...(options.browserWindowOptions || {}) };
  const extraWebPrefs = extra.webPreferences || {};
  delete extra.webPreferences;

  const effectivePartition = options.partition || extraWebPrefs.partition;

  const electron = getElectron(options._electron);
  const { BrowserWindow, session } = electron;
  const targetSession =
    session && effectivePartition
      ? session.fromPartition(effectivePartition)
      : session && session.defaultSession;

  const reuseExisting = options.reuseExistingWindow !== false;
  const dedupKey = reuseExisting && targetSession ? buildMeetingWindowKey(joinUrl) : '';
  let sessionWindowMap = dedupKey ? openMeetingWindowsBySession.get(targetSession) : null;
  if (dedupKey && sessionWindowMap) {
    const existing = sessionWindowMap.get(dedupKey);
    if (existing && focusExistingWindow(existing)) {
      return existing;
    }
    sessionWindowMap.delete(dedupKey);
  }

  // Always open as an independent top-level window by default (own taskbar icon,
  // freely switchable behind/in front of OA main window, not hidden when OA minimizes).
  // Only bind to a parent window if caller explicitly opts in via attachToParent: true.
  const explicitParent = options.attachToParent === true ? options.parent || extra.parent : undefined;
  delete extra.parent;
  if (options.attachToParent !== true) {
    delete extra.modal;
  }

  const win = new BrowserWindow({
    title: options.title || '视频会议',
    width: options.width || 1280,
    height: options.height || 800,
    minWidth: options.minWidth || 960,
    minHeight: options.minHeight || 640,
    parent: explicitParent,
    modal: false,
    skipTaskbar: false,
    autoHideMenuBar: true,
    backgroundColor: '#14161a',
    ...(options.icon ? { icon: options.icon } : {}),
    ...extra,
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      ...(effectivePartition ? { partition: effectivePartition } : {}),
      ...extraWebPrefs,
    },
  });

  if (typeof win.setMenuBarVisibility === 'function') {
    win.setMenuBarVisibility(false);
  }

  attachPlugNmeetToWindow(win, {
    ...options,
    meetingUrl: joinUrl,
    _skipAttachProxy: Boolean(options.proxyConfig),
  });

  if (dedupKey && targetSession) {
    if (!sessionWindowMap) {
      sessionWindowMap = new Map();
      openMeetingWindowsBySession.set(targetSession, sessionWindowMap);
    }
    sessionWindowMap.set(dedupKey, win);
    if (typeof win.on === 'function') {
      win.on('closed', () => {
        if (sessionWindowMap.get(dedupKey) === win) {
          sessionWindowMap.delete(dedupKey);
        }
      });
    }
  }

  const winSes = win.webContents && win.webContents.session;
  const startLoad = () => {
    if (typeof win.isDestroyed === 'function' && win.isDestroyed()) {
      return;
    }
    void win.loadURL(joinUrl);
  };
  if (options.proxyConfig && winSes && typeof winSes.setProxy === 'function') {
    Promise.resolve(winSes.setProxy(options.proxyConfig))
      .catch((err) => {
        if (typeof options.onError === 'function') {
          options.onError(err);
        }
      })
      .finally(startLoad);
  } else {
    startLoad();
  }
  return win;
}

/**
 * Silently warm up DNS/TLS connection and HTTP disk cache for the meeting origin
 * while OA desktop client sits idle after startup.
 *
 * - Runs `session.preconnect()` to establish TCP/TLS sockets ahead of time.
 * - Optionally loads the bare meeting origin `/` (without access_token, so no room
 *   or media permission is requested) in a hidden, muted BrowserWindow so all
 *   immutable JS/CSS/font bundles are cached to disk, then immediately destroys the
 *   window (zero resident memory).
 *
 * @param {string} meetingOrigin Meeting URL or origin, e.g. 'https://meet.example.com'
 * @param {object} [options]
 * @param {string} [options.partition] Session partition matching openPlugNmeetWindow (e.g. 'persist:plugnmeet')
 * @param {boolean} [options.preloadAssets=true] Also cache JS/CSS assets into Chromium disk cache
 * @param {number} [options.delayMs=3000] Delay before starting warmup so OA boot is unaffected
 * @param {number} [options.settleMs=1500] Wait time after did-finish-load before destroying hidden window
 * @param {number} [options.timeoutMs=15000] Hard timeout before destroying hidden window
 * @param {object} [options._electron] Internal dependency injection for unit tests
 * @returns {Promise<boolean>} Resolves true if warmup ran, false if skipped/already warmed
 */
function warmupPlugNmeet(meetingOrigin, options = {}) {
  const origin = normalizeOrigin(meetingOrigin);
  if (!origin || origin === '*') {
    return Promise.resolve(false);
  }

  const electron = getElectron(options._electron);
  const { BrowserWindow, session, app } = electron;
  if (!session) {
    return Promise.resolve(false);
  }

  const ses = options.partition
    ? session.fromPartition(options.partition)
    : session.defaultSession;
  if (!ses) {
    return Promise.resolve(false);
  }

  const delayMs = typeof options.delayMs === 'number' ? Math.max(0, options.delayMs) : 3000;
  const settleMs = typeof options.settleMs === 'number' ? Math.max(0, options.settleMs) : 1500;
  const timeoutMs = typeof options.timeoutMs === 'number' ? Math.max(1000, options.timeoutMs) : 15000;
  const preloadAssets = options.preloadAssets !== false;
  const enablePreconnect = options.preconnect === true;
  if (!preloadAssets && !enablePreconnect) {
    return Promise.resolve(false);
  }
  const targetLevel = preloadAssets && BrowserWindow ? 2 : 1;

  let warmed = warmedOriginsBySession.get(ses);
  if (!warmed) {
    warmed = new Map();
    warmedOriginsBySession.set(ses, warmed);
  }
  const prevLevel = warmed.get(origin) || 0;
  if (prevLevel >= targetLevel) {
    return Promise.resolve(false);
  }
  // Reserve targetLevel immediately to deduplicate concurrent calls; roll back on failure/abort.
  warmed.set(origin, targetLevel);

  const rollback = () => {
    if (prevLevel > 0) {
      warmed.set(origin, prevLevel);
    } else {
      warmed.delete(origin);
    }
  };

  return new Promise((resolve) => {
    let done = false;
    let delayTimer = null;
    let settleTimer = null;
    let hardTimer = null;
    let warmWin = null;

    let aborters = activeWarmupAbortersBySession.get(ses);
    if (!aborters) {
      aborters = new Set();
      activeWarmupAbortersBySession.set(ses, aborters);
    }

    const detachAppQuit = () => {
      if (app && typeof app.removeListener === 'function') {
        app.removeListener('before-quit', onBeforeQuit);
      }
      aborters.delete(onBeforeQuit);
    };

    const finish = (succeeded) => {
      if (done) return;
      done = true;
      detachAppQuit();
      if (delayTimer) clearTimeout(delayTimer);
      if (settleTimer) clearTimeout(settleTimer);
      if (hardTimer) clearTimeout(hardTimer);
      if (warmWin && (typeof warmWin.isDestroyed !== 'function' || !warmWin.isDestroyed())) {
        try {
          if (typeof warmWin.destroy === 'function') {
            warmWin.destroy();
          } else if (typeof warmWin.close === 'function') {
            warmWin.close();
          }
        } catch {
          // ignore
        }
      }
      if (!succeeded) {
        rollback();
      }
      resolve(succeeded);
    };

    const onBeforeQuit = () => finish(false);
    aborters.add(onBeforeQuit);
    if (app && typeof app.once === 'function') {
      app.once('before-quit', onBeforeQuit);
    }

    const proceedWarmup = () => {
      if (done) return;
      if (enablePreconnect) {
        try {
          if (typeof ses.preconnect === 'function') {
            ses.preconnect({ url: origin, numSockets: 2 });
          }
        } catch {
          // Ignore preconnect errors on older platforms
        }
      }

      if (!preloadAssets || !BrowserWindow) {
        finish(true);
        return;
      }

      try {
        warmWin = new BrowserWindow({
          show: false,
          width: 400,
          height: 300,
          skipTaskbar: true,
          webPreferences: {
            contextIsolation: true,
            nodeIntegration: false,
            sandbox: true,
            backgroundThrottling: false,
            ...(options.partition ? { partition: options.partition } : {}),
          },
        });
        if (warmWin.webContents) {
          if (typeof warmWin.webContents.setAudioMuted === 'function') {
            warmWin.webContents.setAudioMuted(true);
          }
          if (typeof warmWin.webContents.setWindowOpenHandler === 'function') {
            warmWin.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
          }
          if (typeof warmWin.webContents.once === 'function') {
            warmWin.webContents.once('did-finish-load', () => {
              if (done) return;
              settleTimer = setTimeout(() => finish(true), settleMs);
            });
            warmWin.webContents.once('did-fail-load', () => finish(false));
          }
        }
        hardTimer = setTimeout(() => finish(false), timeoutMs);
        const loadResult = warmWin.loadURL(origin + '/');
        if (loadResult && typeof loadResult.catch === 'function') {
          loadResult.catch(() => finish(false));
        }
      } catch {
        finish(false);
      }
    };

    const startWarmup = () => {
      if (done) return;
      if (options.proxyConfig && typeof ses.setProxy === 'function') {
        Promise.resolve(ses.setProxy(options.proxyConfig)).catch(() => {}).finally(proceedWarmup);
      } else {
        proceedWarmup();
      }
    };

    if (delayMs === 0) {
      startWarmup();
    } else {
      delayTimer = setTimeout(startWarmup, delayMs);
    }
  });
}

module.exports = {
  openPlugNmeetWindow,
  attachPlugNmeetToWindow,
  warmupPlugNmeet,
  // Exported for advanced usage / testing
  normalizeOrigin,
  buildMeetingWindowKey,
  isOriginAllowed,
  supportsLoopbackAudio,
  buildDisplayMediaCallbackPayload,
  formatCapturerSources,
  showScreenPicker,
};
