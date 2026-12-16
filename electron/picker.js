'use strict';

const crypto = require('crypto');
const path = require('path');

const PICKER_WINDOW_TITLE = '选择要共享的内容';

/**
 * Determine whether the current OS supports Electron 22 loopback system audio.
 * Electron 22 supports `audio: 'loopback'` reliably on Windows; passing it on
 * macOS or Linux causes getDisplayMedia to reject.
 *
 * @param {string} [platform=process.platform]
 * @returns {boolean}
 */
function supportsLoopbackAudio(platform = process.platform) {
  return platform === 'win32';
}

/**
 * Build the payload passed to Electron's display media request callback.
 *
 * @param {object|null} source Electron DesktopCapturerSource
 * @param {boolean} shareAudio Whether the user checked "share computer audio"
 * @param {string} [platform=process.platform]
 * @returns {object}
 */
function buildDisplayMediaCallbackPayload(source, shareAudio, platform = process.platform) {
  if (!source) {
    return {};
  }
  const payload = { video: source };
  if (shareAudio && supportsLoopbackAudio(platform)) {
    payload.audio = 'loopback';
  }
  return payload;
}

/**
 * Filter and serialize DesktopCapturerSource list for the picker UI.
 *
 * @param {Array} sources Raw sources returned by desktopCapturer.getSources
 * @param {string[]} [excludeSourceIds] Media source IDs to exclude (e.g. picker window itself)
 * @returns {Array<{id:string,name:string,kind:'screen'|'window',thumbnailDataUrl:string,appIconDataUrl:string}>}
 */
function formatCapturerSources(sources, excludeSourceIds = []) {
  const excluded = new Set((excludeSourceIds || []).filter(Boolean));
  const out = [];
  let screenIndex = 0;

  for (const src of sources || []) {
    if (!src || !src.id) continue;
    if (excluded.has(src.id)) continue;
    if (src.name === PICKER_WINDOW_TITLE) continue;

    const kind = String(src.id).startsWith('screen:') ? 'screen' : 'window';
    let name = (src.name || '').trim();
    if (kind === 'screen') {
      screenIndex += 1;
      if (!name || /^entire screen$/i.test(name) || /^screen\s*\d+$/i.test(name)) {
        name = `屏幕 ${screenIndex}`;
      }
    } else if (!name) {
      name = '未命名窗口';
    }

    const thumbnailDataUrl =
      src.thumbnail && typeof src.thumbnail.isEmpty === 'function' && !src.thumbnail.isEmpty()
        ? src.thumbnail.toDataURL()
        : '';
    const appIconDataUrl =
      src.appIcon && typeof src.appIcon.isEmpty === 'function' && !src.appIcon.isEmpty()
        ? src.appIcon.toDataURL()
        : '';

    out.push({
      id: src.id,
      name,
      kind,
      thumbnailDataUrl,
      appIconDataUrl,
    });
  }
  return out;
}

/**
 * Open a modal screen/window picker window and resolve with the chosen source.
 *
 * @param {object} deps Electron module references ({ BrowserWindow, desktopCapturer, ipcMain, dialog, systemPreferences })
 * @param {object} [options]
 * @param {import('electron').BrowserWindow|null} [options.parent]
 * @param {string} [options.platform]
 * @param {boolean} [options.allowAudioLoopback=true]
 * @returns {Promise<{source: object, shareAudio: boolean}|null>}
 */
async function showScreenPicker(deps, options = {}) {
  const { BrowserWindow, desktopCapturer, ipcMain, dialog, systemPreferences, shell } = deps;
  const platform = options.platform || process.platform;
  const parent = options.parent && !options.parent.isDestroyed() ? options.parent : null;

  // On macOS, check screen recording permission up front to avoid blank desktop confusion.
  if (platform === 'darwin' && systemPreferences && typeof systemPreferences.getMediaAccessStatus === 'function') {
    const status = systemPreferences.getMediaAccessStatus('screen');
    if (status === 'denied' || status === 'restricted') {
      if (dialog && typeof dialog.showMessageBox === 'function') {
        const res = await dialog.showMessageBox(parent || undefined, {
          type: 'warning',
          title: '需要屏幕录制权限',
          message: '当前应用未获得 macOS 屏幕录制权限，无法共享屏幕。',
          detail:
            '请打开「系统设置 → 隐私与安全性 → 屏幕与系统音频录制」，勾选本应用并重启客户端后再试。',
          buttons: ['前往系统设置', '取消'],
          defaultId: 0,
          cancelId: 1,
        });
        if (res && res.response === 0 && shell && typeof shell.openExternal === 'function') {
          void shell.openExternal(
            'x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture',
          );
        }
      }
      return null;
    }
  }

  const reqId = crypto.randomBytes(8).toString('hex');
  const getSourcesChannel = `pnm-picker:${reqId}:get-sources`;
  const confirmChannel = `pnm-picker:${reqId}:confirm`;
  const cancelChannel = `pnm-picker:${reqId}:cancel`;

  const canLoopback = options.allowAudioLoopback !== false && supportsLoopbackAudio(platform);

  return new Promise((resolve) => {
    let settled = false;
    let latestRawSources = [];

    const useModal = Boolean(parent) && platform === 'win32';
    const pickerWin = new BrowserWindow({
      title: PICKER_WINDOW_TITLE,
      width: 760,
      height: 540,
      minWidth: 560,
      minHeight: 420,
      parent: parent || undefined,
      modal: useModal,
      alwaysOnTop: !useModal,
      show: false,
      resizable: true,
      minimizable: false,
      maximizable: false,
      autoHideMenuBar: true,
      backgroundColor: '#14161a',
      webPreferences: {
        preload: path.join(__dirname, 'picker-preload.js'),
        contextIsolation: true,
        nodeIntegration: false,
        sandbox: true,
      },
    });

    if (typeof options.onPickerCreated === 'function') {
      options.onPickerCreated(pickerWin);
    }

    if (typeof pickerWin.setMenuBarVisibility === 'function') {
      pickerWin.setMenuBarVisibility(false);
    }

    const isFromPicker = (event) => !event || !event.sender || event.sender === pickerWin.webContents;

    const cleanup = () => {
      ipcMain.removeHandler(getSourcesChannel);
      ipcMain.removeListener(confirmChannel, onConfirm);
      ipcMain.removeListener(cancelChannel, onCancel);
    };

    const finish = (result) => {
      if (settled) return;
      settled = true;
      cleanup();
      if (!pickerWin.isDestroyed()) {
        pickerWin.close();
      }
      resolve(result);
    };

    const onConfirm = (event, payload) => {
      if (!isFromPicker(event)) return;
      const sourceId = payload && payload.sourceId;
      const shareAudio = Boolean(payload && payload.shareAudio) && canLoopback;
      const matched = latestRawSources.find((s) => s.id === sourceId) || null;
      if (!matched) {
        finish(null);
        return;
      }
      finish({ source: matched, shareAudio });
    };

    const onCancel = (event) => {
      if (!isFromPicker(event)) return;
      finish(null);
    };

    ipcMain.handle(getSourcesChannel, async (event) => {
      if (!isFromPicker(event)) {
        return { sources: [], supportsAudioLoopback: false, platform };
      }
      try {
        const rawSources = await desktopCapturer.getSources({
          types: ['screen', 'window'],
          thumbnailSize: { width: 320, height: 180 },
          fetchWindowIcons: true,
        });
        latestRawSources = rawSources || [];
        const excludeIds = [];
        if (!pickerWin.isDestroyed() && typeof pickerWin.getMediaSourceId === 'function') {
          try {
            excludeIds.push(pickerWin.getMediaSourceId());
          } catch {
            // ignore
          }
        }
        return {
          sources: formatCapturerSources(latestRawSources, excludeIds),
          supportsAudioLoopback: canLoopback,
          platform,
        };
      } catch (err) {
        latestRawSources = [];
        return {
          sources: [],
          supportsAudioLoopback: canLoopback,
          platform,
          error: err && err.message ? err.message : String(err),
        };
      }
    });

    ipcMain.on(confirmChannel, onConfirm);
    ipcMain.on(cancelChannel, onCancel);

    pickerWin.once('ready-to-show', () => {
      if (!pickerWin.isDestroyed()) {
        pickerWin.show();
      }
    });

    pickerWin.on('closed', () => {
      if (!settled) {
        settled = true;
        cleanup();
        resolve(null);
      }
    });

    const pickerFile = path.join(__dirname, 'picker.html');
    pickerWin.loadFile(pickerFile, { query: { reqId } }).catch(() => {
      finish(null);
    });
  });
}

module.exports = {
  PICKER_WINDOW_TITLE,
  supportsLoopbackAudio,
  buildDisplayMediaCallbackPayload,
  formatCapturerSources,
  showScreenPicker,
};
