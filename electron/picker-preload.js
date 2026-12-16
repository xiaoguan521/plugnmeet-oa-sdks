'use strict';

const { contextBridge, ipcRenderer } = require('electron');

function getRequestId() {
  const params = new URLSearchParams(window.location.search);
  return params.get('reqId') || '';
}

const reqId = getRequestId();

contextBridge.exposeInMainWorld('pnmPicker', {
  getSources: () => ipcRenderer.invoke(`pnm-picker:${reqId}:get-sources`),
  confirm: (payload) => ipcRenderer.send(`pnm-picker:${reqId}:confirm`, payload),
  cancel: () => ipcRenderer.send(`pnm-picker:${reqId}:cancel`),
});
