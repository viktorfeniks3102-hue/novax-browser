'use strict';
const { contextBridge, ipcRenderer } = require('electron');

const SEND = new Set([
  'tab:new', 'tab:close', 'tab:activate', 'tab:sleep',
  'nav:go', 'nav:back', 'nav:forward', 'nav:reload', 'nav:stop',
  'ui:overlay', 'ui:panel',
  'settings:set', 'display:answer', 'perm:answer', 'perm:revoke', 'app:restart',
]);
const RECEIVE = new Set([
  'tabs:update', 'metrics', 'settings', 'perms:list',
  'display:request', 'perm:request', 'ui:focus-url', 'ui:toggle-panel',
]);

contextBridge.exposeInMainWorld('nx', {
  platform: process.platform,
  send: (ch, ...args) => { if (SEND.has(ch)) ipcRenderer.send(ch, ...args); },
  invoke: (ch, ...args) => (ch === 'settings:get' ? ipcRenderer.invoke(ch, ...args) : Promise.reject(new Error('blocked'))),
  on: (ch, fn) => { if (RECEIVE.has(ch)) ipcRenderer.on(ch, (_e, ...args) => fn(...args)); },
});
