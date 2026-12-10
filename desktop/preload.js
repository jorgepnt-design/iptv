const { contextBridge } = require('electron');
contextBridge.exposeInMainWorld('pintoDesktop', { version: '1.0.0' });
