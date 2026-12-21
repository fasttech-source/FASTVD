const {contextBridge, ipcRenderer} = require('electron');

contextBridge.exposeInMainWorld('fast', {
  call: (action, data) => ipcRenderer.invoke('fast:call', action, data),
  listen: callback => ipcRenderer.on('fast:event', (_, value) => callback(value))
});
