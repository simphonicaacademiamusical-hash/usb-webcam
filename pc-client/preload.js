const { contextBridge, ipcRenderer } = require('electron');

const ALLOWED = ['status', 'log'];

contextBridge.exposeInMainWorld('api', {
  start: (opts) => ipcRenderer.invoke('start', opts),
  stop: () => ipcRenderer.invoke('stop'),
  on: (channel, cb) => {
    if (!ALLOWED.includes(channel)) return;
    ipcRenderer.on(channel, (_e, data) => cb(data));
  },
});
