'use strict';
const {
  app, BrowserWindow, WebContentsView, ipcMain, session, desktopCapturer, Menu,
} = require('electron');
const path = require('path');
const fs = require('fs');
const { pathToFileURL } = require('url');

// ---------------------------------------------------------------- constants
const TOP = 84;   // высота полосы вкладок (40) + панели навигации (44)
const SIDE = 58;  // ширина боковой GX-панели
const NEWTAB = pathToFileURL(path.join(__dirname, 'renderer', 'newtab.html')).href;

const AD_HOSTS = [
  'doubleclick.net', 'googlesyndication.com', 'googleadservices.com', 'adservice.google.com',
  'adnxs.com', 'taboola.com', 'outbrain.com', 'criteo.com', 'criteo.net', 'pubmatic.com',
  'rubiconproject.com', 'scorecardresearch.com', 'amazon-adsystem.com', 'moatads.com',
  'adsrvr.org', 'openx.net', '2mdn.net', 'popads.net', 'propellerads.com',
];

const DEFAULTS = {
  ramLimitMB: 0,      // лимит JS-кучи на процесс (нужен перезапуск)
  cpuLimit: 0,        // % одного ядра; при превышении усыпляется самая тяжёлая фоновая вкладка
  tabSleepMin: 10,    // автоусыпление фоновых вкладок
  adblock: true,
  searchEngine: 'https://duckduckgo.com/?q=',
};

// ---------------------------------------------------------------- settings
const settingsFile = path.join(app.getPath('userData'), 'settings.json');
function loadSettings() {
  try { return { ...DEFAULTS, ...JSON.parse(fs.readFileSync(settingsFile, 'utf8')) }; }
  catch { return { ...DEFAULTS }; }
}
function saveSettings() {
  try {
    fs.mkdirSync(path.dirname(settingsFile), { recursive: true });
    fs.writeFileSync(settingsFile, JSON.stringify(settings, null, 2));
  } catch (e) { console.error('settings save failed', e); }
}
let settings = loadSettings();

if (settings.ramLimitMB > 0) {
  app.commandLine.appendSwitch('js-flags', `--max-old-space-size=${settings.ramLimitMB}`);
}
if (process.platform === 'linux') {
  // демонстрация экрана на Wayland через PipeWire
  app.commandLine.appendSwitch('enable-features', 'WebRTCPipeWireCapturer');
}

// ---------------------------------------------------------------- state
let win = null;
let ui = null;                 // webContents интерфейса браузера
const tabs = new Map();        // id -> tab
let activeId = null;
let nextId = 1;
let overlay = false;           // модальное окно поверх страницы
let panelW = 0;                // ширина открытой панели GX Control
let blockedCount = 0;

const permStore = new Map();   // "origin|permission" -> boolean (на время сессии)
const pendingPerms = new Map();
let permSeq = 1;
let pendingDisplay = null;     // { callback, sources }

// ---------------------------------------------------------------- helpers
const alive = (wc) => wc && !wc.isDestroyed();
const sendUI = (ch, ...a) => { if (alive(ui)) ui.send(ch, ...a); };
const activeTab = () => tabs.get(activeId);
const activeWC = () => { const t = activeTab(); return t && t.view && alive(t.view.webContents) ? t.view.webContents : null; };

function normalize(input) {
  input = String(input || '').trim();
  if (!input) return NEWTAB;
  if (/^(https?|file|about):/i.test(input)) return input;
  if (/^localhost(:\d+)?(\/|$)/i.test(input)) return 'http://' + input;
  if (!/\s/.test(input) && /^[^\s/]+\.[^\s/]{2,}(\/.*)?$/.test(input)) return 'https://' + input;
  return settings.searchEngine + encodeURIComponent(input);
}

// ---------------------------------------------------------------- layout
function layout() {
  const t = activeTab();
  if (!win || !t || !t.view) return;
  const [w, h] = win.getContentSize();
  if (t.fs) t.view.setBounds({ x: 0, y: 0, width: w, height: h });
  else t.view.setBounds({ x: SIDE, y: TOP, width: Math.max(0, w - SIDE - panelW), height: Math.max(0, h - TOP) });
}

function setOverlay(on) {
  overlay = !!on;
  const t = activeTab();
  if (t && t.view) t.view.setVisible(!overlay);
}

// ---------------------------------------------------------------- tabs
function ensureView(t) {
  if (t.view) return;
  const view = new WebContentsView({
    webPreferences: { contextIsolation: true, sandbox: true, nodeIntegration: false, spellcheck: true },
  });
  const wc = view.webContents;
  t.view = view;
  t.sleeping = false;
  win.contentView.addChildView(view);
  view.setVisible(false);

  wc.setWindowOpenHandler(({ url }) => { createTab(url); return { action: 'deny' }; });
  wc.on('page-title-updated', (_e, title) => { t.title = title; sendTabs(); });
  wc.on('did-navigate', (_e, u) => { t.url = u; sendTabs(); });
  wc.on('did-navigate-in-page', (_e, u) => { t.url = u; sendTabs(); });
  wc.on('page-favicon-updated', (_e, f) => { t.favicon = f[0] || ''; sendTabs(); });
  wc.on('did-start-loading', () => { t.loading = true; sendTabs(); });
  wc.on('did-stop-loading', () => { t.loading = false; sendTabs(); });
  wc.on('enter-html-full-screen', () => { t.fs = true; win.setFullScreen(true); layout(); });
  wc.on('leave-html-full-screen', () => { t.fs = false; win.setFullScreen(false); layout(); });

  wc.loadURL(t.url).catch(() => {});
}

function createTab(url = NEWTAB) {
  const t = {
    id: nextId++, url, title: '', favicon: '', loading: false,
    sleeping: false, fs: false, lastActive: Date.now(), view: null,
  };
  tabs.set(t.id, t);
  activateTab(t.id);
  return t;
}

function activateTab(id) {
  const t = tabs.get(id);
  if (!t) return;
  const prev = activeTab();
  if (prev && prev !== t && prev.view) prev.view.setVisible(false);
  activeId = id;
  t.lastActive = Date.now();
  ensureView(t);
  t.view.setVisible(!overlay);
  layout();
  if (!overlay) t.view.webContents.focus();
  sendTabs();
}

function sleepTab(id) {
  const t = tabs.get(id);
  if (!t || !t.view || id === activeId) return;
  if (alive(t.view.webContents)) {
    const u = t.view.webContents.getURL();
    if (u) t.url = u;
    win.contentView.removeChildView(t.view);
    t.view.webContents.close();
  }
  t.view = null;
  t.sleeping = true;
  t.loading = false;
  sendTabs();
}

function closeTab(id) {
  const t = tabs.get(id);
  if (!t) return;
  const ids = [...tabs.keys()];
  const idx = ids.indexOf(id);
  if (t.view) {
    win.contentView.removeChildView(t.view);
    if (alive(t.view.webContents)) t.view.webContents.close();
  }
  tabs.delete(id);
  if (tabs.size === 0) { activeId = null; createTab(NEWTAB); return; }
  if (activeId === id) {
    const rest = [...tabs.keys()];
    activateTab(rest[Math.min(idx, rest.length - 1)]);
  } else sendTabs();
}

function cycleTab(dir) {
  const ids = [...tabs.keys()];
  if (ids.length < 2) return;
  const i = ids.indexOf(activeId);
  activateTab(ids[(i + dir + ids.length) % ids.length]);
}

let tabsTimer = null;
function sendTabs() {
  if (tabsTimer) return;
  tabsTimer = setTimeout(() => {
    tabsTimer = null;
    if (!alive(ui)) return;
    const list = [...tabs.values()].map((t) => {
      const wc = t.view && alive(t.view.webContents) ? t.view.webContents : null;
      const isNew = t.url === NEWTAB;
      const nav = wc && wc.navigationHistory;
      return {
        id: t.id,
        title: isNew ? 'Новая вкладка' : (t.title || t.url),
        url: isNew ? '' : t.url,
        favicon: t.favicon,
        loading: t.loading,
        sleeping: t.sleeping,
        audible: wc ? wc.isCurrentlyAudible() : false,
        canBack: t.id === activeId && nav ? nav.canGoBack() : false,
        canForward: t.id === activeId && nav ? nav.canGoForward() : false,
      };
    });
    sendUI('tabs:update', { tabs: list, activeId });
  }, 30);
}

// ---------------------------------------------------------------- session: adblock, permissions, screen share
function setupSession() {
  const ses = session.defaultSession;

  ses.webRequest.onBeforeRequest((details, cb) => {
    if (settings.adblock) {
      try {
        const h = new URL(details.url).hostname;
        if (AD_HOSTS.some((d) => h === d || h.endsWith('.' + d))) { blockedCount++; return cb({ cancel: true }); }
      } catch { /* ignore */ }
    }
    cb({});
  });

  const AUTO_ALLOW = new Set(['fullscreen', 'clipboard-sanitized-write', 'pointerLock', 'display-capture']);
  const ASK = new Set(['media', 'geolocation', 'notifications', 'clipboard-read']);

  ses.setPermissionCheckHandler((wc, permission, origin) => {
    if (wc === ui) return false;
    if (AUTO_ALLOW.has(permission)) return true;
    return permStore.get(`${origin}|${permission}`) === true;
  });

  ses.setPermissionRequestHandler((wc, permission, callback, details) => {
    if (wc === ui) return callback(false);
    if (AUTO_ALLOW.has(permission)) return callback(true);
    if (!ASK.has(permission)) return callback(false);

    let origin = '';
    try { origin = new URL(details.requestingUrl || wc.getURL()).origin; } catch { /* ignore */ }
    const key = `${origin}|${permission}`;
    if (permStore.has(key)) return callback(permStore.get(key));

    const id = permSeq++;
    pendingPerms.set(id, { callback, key });
    setOverlay(true);
    sendUI('perm:request', { id, origin, permission, mediaTypes: details.mediaTypes || [] });
  });

  // Демонстрация экрана: показываем собственный выбор экрана/окна
  ses.setDisplayMediaRequestHandler(async (_request, callback) => {
    try {
      const sources = await desktopCapturer.getSources({
        types: ['screen', 'window'],
        thumbnailSize: { width: 320, height: 200 },
        fetchWindowIcons: false,
      });
      if (!sources.length) return callback({});
      pendingDisplay = { callback, sources };
      setOverlay(true);
      sendUI('display:request', sources.map((s) => ({
        id: s.id, name: s.name, isScreen: s.id.startsWith('screen:'), thumb: s.thumbnail.toDataURL(),
      })));
    } catch (e) {
      console.error('desktopCapturer failed', e);
      callback({});
    }
  }, { useSystemPicker: false });
}

function sendPerms() {
  sendUI('perms:list', [...permStore.entries()].map(([key, allowed]) => ({ key, allowed })));
}

// ---------------------------------------------------------------- metrics / CPU limiter
function collectMetrics() {
  if (!alive(ui)) return;
  const m = app.getAppMetrics();
  let cpu = 0; let memKB = 0;
  for (const p of m) { cpu += p.cpu.percentCPUUsage; memKB += p.memory.workingSetSize; }

  const perTab = [...tabs.values()].filter((t) => t.view && alive(t.view.webContents)).map((t) => {
    const p = m.find((x) => x.pid === t.view.webContents.getOSProcessId());
    return {
      id: t.id,
      title: t.url === NEWTAB ? 'Новая вкладка' : (t.title || t.url),
      cpu: p ? p.cpu.percentCPUUsage : 0,
      memMB: p ? p.memory.workingSetSize / 1024 : 0,
      active: t.id === activeId,
    };
  });

  if (settings.cpuLimit > 0 && cpu > settings.cpuLimit) {
    const victim = perTab
      .filter((x) => !x.active && !tabs.get(x.id).view.webContents.isCurrentlyAudible())
      .sort((a, b) => b.cpu - a.cpu)[0];
    if (victim && victim.cpu > 1) sleepTab(victim.id);
  }

  sendUI('metrics', { cpu, memMB: memKB / 1024, tabs: perTab, blocked: blockedCount });
}

// ---------------------------------------------------------------- menu
function buildMenu() {
  const isMac = process.platform === 'darwin';
  const zoom = (d) => { const wc = activeWC(); if (wc) wc.setZoomLevel(d === 0 ? 0 : wc.getZoomLevel() + d); };
  const template = [
    ...(isMac ? [{ role: 'appMenu' }, { role: 'editMenu' }] : []),
    {
      label: 'Вкладки',
      submenu: [
        { label: 'Новая вкладка', accelerator: 'CmdOrCtrl+T', click: () => createTab(NEWTAB) },
        { label: 'Закрыть вкладку', accelerator: 'CmdOrCtrl+W', click: () => activeId && closeTab(activeId) },
        { label: 'Адресная строка', accelerator: 'CmdOrCtrl+L', click: () => sendUI('ui:focus-url') },
        { label: 'Обновить', accelerator: 'CmdOrCtrl+R', click: () => { const wc = activeWC(); if (wc) wc.reload(); } },
        { label: 'Следующая вкладка', accelerator: 'Ctrl+Tab', click: () => cycleTab(1) },
        { label: 'Предыдущая вкладка', accelerator: 'Ctrl+Shift+Tab', click: () => cycleTab(-1) },
        { label: 'GX Control', accelerator: 'CmdOrCtrl+Shift+G', click: () => sendUI('ui:toggle-panel') },
      ],
    },
    {
      label: 'Вид',
      submenu: [
        { label: 'Приблизить', accelerator: 'CmdOrCtrl+=', click: () => zoom(0.5) },
        { label: 'Отдалить', accelerator: 'CmdOrCtrl+-', click: () => zoom(-0.5) },
        { label: 'Сбросить масштаб', accelerator: 'CmdOrCtrl+0', click: () => zoom(0) },
        { label: 'Инструменты разработчика', accelerator: 'F12', click: () => { const wc = activeWC(); if (wc) wc.toggleDevTools(); } },
        { role: 'togglefullscreen' },
      ],
    },
  ];
  Menu.setApplicationMenu(Menu.buildFromTemplate(template));
}

// ---------------------------------------------------------------- window
function createWindow() {
  win = new BrowserWindow({
    width: 1360, height: 860, minWidth: 900, minHeight: 600,
    backgroundColor: '#0b0b10', title: 'NovaX', autoHideMenuBar: true,
    titleBarStyle: 'hidden',
    titleBarOverlay: { color: '#0b0b10', symbolColor: '#ffffff', height: 40 },
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, sandbox: true, nodeIntegration: false,
    },
  });
  ui = win.webContents;
  ui.setWindowOpenHandler(() => ({ action: 'deny' }));
  ui.on('will-navigate', (e) => e.preventDefault());
  win.on('resize', layout);
  win.on('enter-full-screen', layout);
  win.on('leave-full-screen', layout);
  win.on('closed', () => { win = null; ui = null; });
  ui.loadFile(path.join(__dirname, 'renderer', 'index.html'));
  ui.once('did-finish-load', () => { sendUI('settings', settings); createTab(NEWTAB); });
}

// ---------------------------------------------------------------- IPC
ipcMain.handle('settings:get', () => settings);
ipcMain.on('settings:set', (e, patch) => {
  if (e.sender !== ui || typeof patch !== 'object' || !patch) return;
  const allowed = Object.keys(DEFAULTS);
  for (const k of Object.keys(patch)) if (allowed.includes(k)) settings[k] = patch[k];
  saveSettings();
  sendUI('settings', settings);
});
ipcMain.on('tab:new', (e, url) => { if (e.sender === ui) createTab(url ? normalize(url) : NEWTAB); });
ipcMain.on('tab:close', (e, id) => { if (e.sender === ui) closeTab(id); });
ipcMain.on('tab:activate', (e, id) => { if (e.sender === ui) activateTab(id); });
ipcMain.on('tab:sleep', (e, id) => { if (e.sender === ui) sleepTab(id); });
ipcMain.on('nav:go', (e, input) => {
  if (e.sender !== ui) return;
  const t = activeTab();
  if (!t) return;
  t.url = normalize(input);
  if (t.view) t.view.webContents.loadURL(t.url).catch(() => {});
  else activateTab(t.id);
  sendTabs();
});
ipcMain.on('nav:back', (e) => { const wc = e.sender === ui && activeWC(); if (wc && wc.navigationHistory.canGoBack()) wc.navigationHistory.goBack(); });
ipcMain.on('nav:forward', (e) => { const wc = e.sender === ui && activeWC(); if (wc && wc.navigationHistory.canGoForward()) wc.navigationHistory.goForward(); });
ipcMain.on('nav:reload', (e) => { const wc = e.sender === ui && activeWC(); if (wc) wc.reload(); });
ipcMain.on('nav:stop', (e) => { const wc = e.sender === ui && activeWC(); if (wc) wc.stop(); });
ipcMain.on('ui:overlay', (e, on) => { if (e.sender === ui) setOverlay(on); });
ipcMain.on('ui:panel', (e, w) => { if (e.sender === ui) { panelW = Math.max(0, Math.min(500, Number(w) || 0)); layout(); } });
ipcMain.on('app:restart', (e) => { if (e.sender === ui) { app.relaunch(); app.exit(0); } });

ipcMain.on('display:answer', (e, id) => {
  if (e.sender !== ui || !pendingDisplay) return;
  const { callback, sources } = pendingDisplay;
  pendingDisplay = null;
  setOverlay(false);
  const src = sources.find((s) => s.id === id);
  if (!src) return callback({});
  callback(process.platform === 'win32' ? { video: src, audio: 'loopback' } : { video: src });
});

ipcMain.on('perm:answer', (e, id, allow, remember) => {
  if (e.sender !== ui) return;
  const p = pendingPerms.get(id);
  if (!p) return;
  pendingPerms.delete(id);
  setOverlay(false);
  if (remember) { permStore.set(p.key, !!allow); sendPerms(); }
  p.callback(!!allow);
});
ipcMain.on('perm:revoke', (e, key) => { if (e.sender === ui) { permStore.delete(key); sendPerms(); } });

// ---------------------------------------------------------------- lifecycle
app.whenReady().then(() => {
  setupSession();
  buildMenu();
  createWindow();
  setInterval(collectMetrics, 3000);
  setInterval(() => {
    if (!settings.tabSleepMin) return;
    const limit = settings.tabSleepMin * 60000;
    for (const t of tabs.values()) {
      if (t.id === activeId || !t.view || !alive(t.view.webContents)) continue;
      if (t.view.webContents.isCurrentlyAudible()) continue;
      if (Date.now() - t.lastActive > limit) sleepTab(t.id);
    }
  }, 30000);
});
app.on('window-all-closed', () => app.quit());
