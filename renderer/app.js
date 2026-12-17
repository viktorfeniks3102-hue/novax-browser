'use strict';
const $ = (s) => document.querySelector(s);
const nx = window.nx;
const state = { tabs: [], activeId: null, settings: {}, panelOpen: false };

if (nx.platform === 'darwin') document.body.classList.add('mac');

const el = (tag, props = {}, ...kids) => {
  const n = Object.assign(document.createElement(tag), props);
  for (const k of kids) n.append(k);
  return n;
};

// ------------------------------------------------------------------ вкладки
function renderTabs() {
  const box = $('#tabs');
  box.replaceChildren();
  for (const t of state.tabs) {
    const icon = t.favicon ? el('img', { src: t.favicon, alt: '' }) : el('span', { className: 'dot' });
    const tab = el('div', {
      className: 'tab' + (t.id === state.activeId ? ' active' : '') + (t.sleeping ? ' sleeping' : '') + (t.loading ? ' loading' : ''),
      title: t.sleeping ? t.title + ' (спит)' : t.title,
    },
    icon,
    el('span', { className: 'title' }, (t.sleeping ? '💤 ' : '') + (t.audible ? '🔊 ' : '') + t.title),
    el('button', { className: 'close', textContent: '×', title: 'Закрыть' }));
    tab.addEventListener('click', (e) => {
      if (e.target.classList.contains('close')) nx.send('tab:close', t.id);
      else nx.send('tab:activate', t.id);
    });
    tab.addEventListener('auxclick', (e) => { if (e.button === 1) nx.send('tab:close', t.id); });
    box.append(tab);
  }
  const a = state.tabs.find((t) => t.id === state.activeId);
  $('#back').disabled = !(a && a.canBack);
  $('#forward').disabled = !(a && a.canForward);
  $('#reload').textContent = a && a.loading ? '✕' : '⟳';
  $('#reload').title = a && a.loading ? 'Остановить' : 'Обновить';
  const url = $('#url');
  if (a && document.activeElement !== url) url.value = a.url;
}

nx.on('tabs:update', ({ tabs, activeId }) => { state.tabs = tabs; state.activeId = activeId; renderTabs(); });

$('#newtab').onclick = () => nx.send('tab:new');
$('#back').onclick = () => nx.send('nav:back');
$('#forward').onclick = () => nx.send('nav:forward');
$('#reload').onclick = () => {
  const a = state.tabs.find((t) => t.id === state.activeId);
  nx.send(a && a.loading ? 'nav:stop' : 'nav:reload');
};
$('#url').addEventListener('keydown', (e) => {
  if (e.key === 'Enter') { nx.send('nav:go', e.target.value); e.target.blur(); }
  if (e.key === 'Escape') { e.target.blur(); renderTabs(); }
});
$('#url').addEventListener('focus', (e) => e.target.select());
nx.on('ui:focus-url', () => $('#url').focus());

for (const b of document.querySelectorAll('.side-btn[data-url]')) {
  b.onclick = () => nx.send('tab:new', b.dataset.url);
}

// ------------------------------------------------------------------ GX Control
function togglePanel(open = !state.panelOpen) {
  state.panelOpen = open;
  $('#panel').hidden = !open;
  $('#gx-btn').classList.toggle('on', open);
  nx.send('ui:panel', open ? 340 : 0);
}
$('#gx-btn').onclick = () => togglePanel();
nx.on('ui:toggle-panel', () => togglePanel());

function applySettings(s) {
  state.settings = s;
  $('#set-cpu').value = String(s.cpuLimit);
  $('#set-ram').value = String(s.ramLimitMB);
  $('#set-sleep').value = String(s.tabSleepMin);
  $('#set-adblock').checked = !!s.adblock;
}
nx.on('settings', applySettings);
nx.invoke('settings:get').then(applySettings).catch(() => {});

$('#set-cpu').onchange = (e) => nx.send('settings:set', { cpuLimit: +e.target.value });
$('#set-sleep').onchange = (e) => nx.send('settings:set', { tabSleepMin: +e.target.value });
$('#set-adblock').onchange = (e) => nx.send('settings:set', { adblock: e.target.checked });
$('#set-ram').onchange = (e) => {
  nx.send('settings:set', { ramLimitMB: +e.target.value });
  $('#ram-hint').hidden = false;
};
$('#restart').onclick = () => nx.send('app:restart');

nx.on('metrics', (m) => {
  $('#cpu-val').textContent = Math.round(m.cpu) + '%';
  $('#cpu-bar').style.width = Math.min(100, m.cpu / 2) + '%';
  $('#ram-val').textContent = Math.round(m.memMB) + ' МБ';
  $('#ram-bar').style.width = Math.min(100, m.memMB / 80) + '%';
  $('#shield').textContent = '🛡 ' + m.blocked;
  if (!state.panelOpen) return;
  const hot = $('#hot');
  hot.replaceChildren();
  for (const t of [...m.tabs].sort((a, b) => b.memMB - a.memMB)) {
    const row = el('div', { className: 'hot-row' },
      el('span', { className: 't', title: t.title }, t.title),
      el('span', { className: 'n' }, `${Math.round(t.cpu)}% · ${Math.round(t.memMB)} МБ`));
    if (!t.active) {
      const b = el('button', { className: 'small', textContent: '💤', title: 'Усыпить' });
      b.onclick = () => nx.send('tab:sleep', t.id);
      row.append(b);
    }
    hot.append(row);
  }
});

const PERM_NAMES = { media: 'камера / микрофон', geolocation: 'геолокация', notifications: 'уведомления', 'clipboard-read': 'буфер обмена' };
nx.on('perms:list', (list) => {
  const box = $('#perms');
  box.replaceChildren();
  if (!list.length) { box.append(el('p', { className: 'hint' }, 'Пока ничего не запомнено.')); return; }
  for (const p of list) {
    const [origin, perm] = p.key.split('|');
    const row = el('div', { className: 'perm-row' },
      el('span', { className: 't', title: p.key }, `${p.allowed ? '✅' : '⛔'} ${origin} — ${PERM_NAMES[perm] || perm}`));
    const b = el('button', { className: 'small', textContent: '✕', title: 'Сбросить' });
    b.onclick = () => nx.send('perm:revoke', p.key);
    row.append(b);
    box.append(row);
  }
});

// ------------------------------------------------------------------ модальные окна
function openModal(card) {
  const m = $('#modal');
  m.replaceChildren(card);
  m.hidden = false;
  nx.send('ui:overlay', true);
}
function closeModal() {
  $('#modal').hidden = true;
  $('#modal').replaceChildren();
  nx.send('ui:overlay', false);
}

nx.on('display:request', (sources) => {
  let chosen = null;
  const grid = el('div', { className: 'grid' });
  const share = el('button', { className: 'btn primary', textContent: 'Поделиться', disabled: true });
  for (const s of sources) {
    const b = el('button', { className: 'src' }, el('img', { src: s.thumb, alt: '' }), el('span', {}, (s.isScreen ? '🖥 ' : '🗔 ') + s.name));
    b.onclick = () => {
      chosen = s.id;
      grid.querySelectorAll('.src').forEach((x) => x.classList.remove('sel'));
      b.classList.add('sel');
      share.disabled = false;
    };
    grid.append(b);
  }
  const cancel = el('button', { className: 'btn', textContent: 'Отмена' });
  const done = (id) => { closeModal(); nx.send('display:answer', id); };
  cancel.onclick = () => done(null);
  share.onclick = () => done(chosen);
  openModal(el('div', { className: 'card' },
    el('h3', {}, 'Демонстрация экрана'),
    el('p', {}, 'Сайт просит показать ваш экран или окно. Выберите, что именно.'),
    grid,
    el('div', { className: 'actions' }, cancel, share)));
});

nx.on('perm:request', ({ id, origin, permission, mediaTypes }) => {
  let what = PERM_NAMES[permission] || permission;
  if (permission === 'media' && mediaTypes.length) {
    what = mediaTypes.map((x) => (x === 'video' ? 'камера' : 'микрофон')).join(' и ');
  }
  const remember = el('input', { type: 'checkbox', checked: true });
  const answer = (allow) => { closeModal(); nx.send('perm:answer', id, allow, remember.checked); };
  const deny = el('button', { className: 'btn', textContent: 'Запретить' });
  const allow = el('button', { className: 'btn primary', textContent: 'Разрешить' });
  deny.onclick = () => answer(false);
  allow.onclick = () => answer(true);
  openModal(el('div', { className: 'card' },
    el('h3', {}, 'Запрос разрешения'),
    el('p', {}, `${origin || 'Сайт'} хочет получить доступ: ${what}.`),
    el('div', { className: 'actions' },
      el('label', { className: 'remember' }, remember, 'Запомнить'), deny, allow)));
});

window.addEventListener('keydown', (e) => {
  if (e.key === 'Escape' && state.panelOpen && $('#modal').hidden) togglePanel(false);
});
