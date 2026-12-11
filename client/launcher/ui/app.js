(() => {
  'use strict';

  const LOG_LIMIT = 500;
  const BUSY_LIMIT_MS = 120000;
  const POLL_STALE_MS = 15000;
  const POLL_STARTING_MS = 1000;
  const POLL_WATCHED_MS = 3000;
  const POLL_IDLE_MS = 15000;
  const STORE_STATUS_MS = 60000;
  const COLLAPSED_KEY = 'projectx.collapsedAccounts';
  const VIEWS = ['play', 'clients', 'scheduler', 'store', 'logs', 'settings'];

  const $ = (id) => document.getElementById(id);
  const railQuery = window.matchMedia('(min-width: 900px)');

  const state = {
    config: null,
    sessions: [],
    clients: null,
    characters: new Map(),
    asked: new Set(),
    selected: new Set(),
    launching: null,
    scheduler: { running: false, message: '', index: null, total: null },
    view: 'play',
    busyClients: new Map(),
    busyStore: new Map(),
    pollTimer: 0,
    pollSentAt: 0,
    store: { signedIn: false, known: false, name: null, base: '', pairing: null, account: null, error: null },
    storeScripts: null,
    storeError: null,
    storeAsked: false,
    launcher: { status: null, updating: false, failed: false, message: '' },
    signInAnswered: false,
    collapsed: loadCollapsed(),
    clientCards: { main: new Map(), rail: new Map() },
    editor: null,
    pendingSettings: new Map(),
  };

  function send(type, fields) {
    const message = Object.assign({ type }, fields || {});
    try {
      window.ipc.postMessage(JSON.stringify(message));
    } catch (e) {
      console.error('Could not reach the launcher', e);
    }
  }

  function el(tag, options, children) {
    const node = document.createElement(tag);
    const opts = options || {};
    if (opts.class) node.className = opts.class;
    if (opts.text !== undefined && opts.text !== null) node.textContent = String(opts.text);
    if (opts.attrs) {
      for (const [name, value] of Object.entries(opts.attrs)) {
        if (value !== false && value !== null && value !== undefined) node.setAttribute(name, value === true ? '' : String(value));
      }
    }
    if (opts.on) {
      for (const [name, handler] of Object.entries(opts.on)) node.addEventListener(name, handler);
    }
    for (const child of children || []) {
      if (child !== null && child !== undefined && child !== false) node.append(child);
    }
    return node;
  }

  function icon(name, cls) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('class', cls || 'btn-icon');
    svg.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS('http://www.w3.org/2000/svg', 'use');
    use.setAttribute('href', '#' + name);
    svg.append(use);
    return svg;
  }

  function button(label, cls, onClick, extra) {
    return el('button', Object.assign({ class: 'btn btn-small ' + (cls || ''), text: label, attrs: { type: 'button' }, on: { click: onClick } }, extra || {}));
  }

  function plural(count, one, many) {
    return count + ' ' + (count === 1 ? one : many || one + 's');
  }

  function number(value) {
    return Number(value).toLocaleString('en-GB');
  }

  function pad(value) {
    return String(value).padStart(2, '0');
  }

  function clockTime(date) {
    return pad(date.getHours()) + ':' + pad(date.getMinutes());
  }

  function expiryText(iso) {
    const date = new Date(iso);
    if (Number.isNaN(date.getTime())) return String(iso);
    const now = new Date();
    if (date.toDateString() === now.toDateString()) return clockTime(date);
    const options = { day: 'numeric', month: 'short' };
    if (date.getFullYear() !== now.getFullYear()) options.year = 'numeric';
    return date.toLocaleDateString('en-GB', options) + ', ' + clockTime(date);
  }

  function setHidden(node, hidden) {
    node.hidden = Boolean(hidden);
  }

  function loadCollapsed() {
    try {
      const saved = JSON.parse(window.localStorage.getItem(COLLAPSED_KEY) || '[]');
      return new Set(Array.isArray(saved) ? saved.map(String) : []);
    } catch (e) {
      return new Set();
    }
  }

  function saveCollapsed() {
    try {
      window.localStorage.setItem(COLLAPSED_KEY, JSON.stringify([...state.collapsed]));
    } catch (e) {
      return;
    }
  }

  function unfold(userId) {
    if (state.collapsed.delete(userId)) saveCollapsed();
  }


  function log(text, kind) {
    const list = $('status-log');
    const pinned = list.scrollHeight - list.scrollTop - list.clientHeight < 24;
    const entry = el('div', { class: 'log-entry' + (kind ? ' ' + kind : '') }, [
      el('span', { class: 'log-time', text: clockTime(new Date()) + ':' + pad(new Date().getSeconds()) }),
      el('span', { class: 'log-text', text }),
    ]);
    list.append(entry);
    while (list.childElementCount > LOG_LIMIT) list.firstElementChild.remove();
    if (pinned) list.scrollTop = list.scrollHeight;
    for (const line of [$('statusbar'), $('launch-status')]) {
      line.textContent = text;
      line.classList.toggle('success', kind === 'success');
      line.classList.toggle('error', kind === 'error');
    }
  }

  function clearLog() {
    $('status-log').replaceChildren();
    for (const line of [$('statusbar'), $('launch-status')]) {
      line.textContent = '';
      line.classList.remove('success', 'error');
    }
  }


  function setView(view) {
    if (!VIEWS.includes(view)) return;
    state.view = view;
    $('content').dataset.view = view;
    for (const link of document.querySelectorAll('.nav-link[data-view]')) {
      link.classList.toggle('is-active', link.dataset.view === view);
    }
    for (const name of VIEWS) setHidden($(name + '-view'), name !== view);
    if (view === 'clients') requestClients(true);
    if (view === 'store') {
      send('store_status');
      requestStoreScripts();
    }
    if (view === 'settings') loadSettingsForm();
    if (view === 'scheduler') drawScheduler();
    schedulePoll();
  }


  function allCharacters() {
    const list = [];
    for (const session of state.sessions) {
      for (const account of session.accounts || []) list.push({ session, account });
    }
    return list;
  }

  function namedCharacters() {
    return allCharacters().filter(({ account }) => account.displayName);
  }

  function characterName(account) {
    return account.displayName || '';
  }

  function heroTarget() {
    const first = state.sessions[0];
    if (first && first.last_account_id) {
      const last = (first.accounts || []).find((a) => a.accountId === first.last_account_id);
      if (last) return { session: first, account: last };
    }
    return namedCharacters()[0] || null;
  }

  function greeting() {
    const hour = new Date().getHours();
    const part = hour < 12 ? 'morning' : hour < 18 ? 'afternoon' : 'evening';
    const name = (state.store.signedIn && state.store.name) || (state.sessions[0] && state.sessions[0].display_name);
    return name ? 'Good ' + part + ', ' + name : 'Welcome back';
  }

  function drawHero() {
    $('hero-greeting').textContent = greeting();
    const hasAccounts = state.sessions.length > 0;
    $('hero-subtitle').textContent = hasAccounts
      ? 'Press Play on a character, or tick several and launch them one after another.'
      : 'Log in with your Jagex account to bring your characters here.';
    const target = heroTarget();
    const play = $('btn-hero-play');
    setHidden(play, !target);
    if (target) {
      $('hero-play-label').textContent = 'Play ' + (characterName(target.account) || 'unnamed character');
      play.disabled = Boolean(state.launching);
    }
    const login = $('btn-login');
    login.classList.toggle('btn-primary', !hasAccounts);
    login.classList.toggle('btn-glass', hasAccounts);
    login.textContent = hasAccounts ? '+ Add account' : 'Login with Jagex';
  }

  function drawStats() {
    const characters = allCharacters().length;
    let text = plural(state.sessions.length, 'account') + ' · ' + plural(characters, 'character');
    if (state.clients) text += ' · ' + state.clients.length + ' running';
    $('topbar-stats').textContent = text;
  }

  function portrait(account) {
    const info = state.characters.get(account.accountId);
    const face = el('span', { class: 'avatar char-face', attrs: { 'data-account-id': account.accountId } });
    fillPortrait(face, account, info);
    return face;
  }

  function fillPortrait(face, account, info) {
    face.replaceChildren();
    if (info && info.avatar) {
      face.classList.remove('is-blank');
      face.append(el('img', { attrs: { src: info.avatar, alt: '' } }));
    } else {
      face.classList.add('is-blank');
      face.textContent = (characterName(account) || '?').charAt(0).toUpperCase();
    }
  }

  function metaText(account) {
    const info = state.characters.get(account.accountId);
    if (info && info.total !== undefined && info.rank !== undefined) return 'Total ' + number(info.total) + ' · Rank ' + number(info.rank);
    if (info && info.total !== undefined) return 'Total ' + number(info.total);
    return account.displayName ? 'RuneScape character' : 'Name not set yet';
  }

  function toggleSelected(accountId) {
    if (state.scheduler.running) return;
    if (state.selected.has(accountId)) state.selected.delete(accountId);
    else state.selected.add(accountId);
    drawAccounts();
    drawScheduler();
  }

  function characterCard(session, account) {
    const id = account.accountId;
    const named = Boolean(account.displayName);
    const selected = state.selected.has(id);
    const tick = el('button', {
      class: 'tick',
      attrs: { type: 'button', role: 'checkbox', 'aria-checked': selected ? 'true' : 'false', 'aria-label': 'Choose ' + (characterName(account) || 'character'), disabled: !named || state.scheduler.running },
      on: { click: () => toggleSelected(id) },
    }, [el('span', { class: 'tick-mark', text: '✓', attrs: { 'aria-hidden': 'true' } })]);
    const isLast = session.last_account_id === id;
    const launchingThis = state.launching === id;
    const play = el('button', {
      class: 'btn btn-small card-play',
      attrs: { type: 'button', disabled: Boolean(state.launching) },
      on: { click: () => launchCharacter(session, account) },
    }, [icon('i-play'), launchingThis ? 'Launching…' : 'Play']);
    return el('div', { class: 'account-card' + (selected ? ' selected' : '') }, [
      tick,
      portrait(account),
      el('div', { class: 'card-main' }, [
        el('span', { class: 'card-name', text: characterName(account) || 'Unnamed character' }),
        el('span', { class: 'card-meta', text: metaText(account), attrs: { 'data-meta-for': id } }),
      ]),
      el('div', { class: 'card-side' }, [isLast ? el('span', { class: 'status-pill last', text: 'Last played' }) : null, play]),
    ]);
  }

  function toggleGroup(userId) {
    if (state.collapsed.has(userId)) state.collapsed.delete(userId);
    else state.collapsed.add(userId);
    saveCollapsed();
    drawAccounts();
  }

  function accountGroup(session) {
    const open = !state.collapsed.has(session.user_id);
    const accounts = session.accounts || [];
    const head = el('div', {
      class: 'group-head',
      attrs: { role: 'button', tabindex: '0', 'aria-expanded': open ? 'true' : 'false' },
      on: {
        click: (event) => {
          if (!event.target.closest('.group-logout')) toggleGroup(session.user_id);
        },
        keydown: (event) => {
          if ((event.key === 'Enter' || event.key === ' ') && event.target === event.currentTarget) {
            event.preventDefault();
            toggleGroup(session.user_id);
          }
        },
      },
    }, [
      icon('i-chevron', 'chev'),
      el('span', { class: 'group-name', text: session.display_name }),
      el('span', { class: 'group-meta', text: plural(accounts.length, 'character') }),
      el('button', {
        class: 'btn btn-small btn-danger group-logout',
        text: 'Log out',
        attrs: { type: 'button', disabled: Boolean(state.launching) },
        on: { click: () => send('logout', { user_id: session.user_id }) },
      }),
    ]);
    const body = !open
      ? null
      : accounts.length
        ? el('div', { class: 'account-grid' }, accounts.map((account) => characterCard(session, account)))
        : el('p', { class: 'empty', text: 'No characters on this account yet.' });
    return el('section', { class: 'group' + (open ? ' is-open' : '') }, [head, body]);
  }

  function askCharacterInfo() {
    for (const { account } of namedCharacters()) {
      if (state.asked.has(account.accountId)) continue;
      state.asked.add(account.accountId);
      send('character_info', { account_id: account.accountId, display_name: account.displayName });
    }
  }

  function dropMissingSelections() {
    const ids = new Set(allCharacters().map(({ account }) => account.accountId));
    for (const id of [...state.selected]) if (!ids.has(id)) state.selected.delete(id);
  }

  function drawAccounts() {
    dropMissingSelections();
    $('accounts-list').replaceChildren(...state.sessions.map(accountGroup));
    setHidden($('accounts-empty'), state.sessions.length > 0);
    const named = namedCharacters();
    const selectAll = $('btn-select-all');
    setHidden(selectAll, named.length === 0);
    selectAll.disabled = state.scheduler.running;
    selectAll.textContent = named.length && named.every(({ account }) => state.selected.has(account.accountId)) ? 'Clear selection' : 'Select all';
    const expand = $('btn-expand-all');
    setHidden(expand, state.sessions.length === 0);
    expand.textContent = state.sessions.every((s) => !state.collapsed.has(s.user_id)) ? 'Collapse all' : 'Expand all';
    drawHero();
    drawStats();
    drawLaunchBar();
    askCharacterInfo();
  }

  function selectAll() {
    const named = namedCharacters();
    const everything = named.every(({ account }) => state.selected.has(account.accountId));
    state.selected.clear();
    if (!everything) for (const { account } of named) state.selected.add(account.accountId);
    drawAccounts();
    drawScheduler();
  }

  function expandAll() {
    const allOpen = state.sessions.every((s) => !state.collapsed.has(s.user_id));
    for (const session of state.sessions) {
      if (allOpen) state.collapsed.add(session.user_id);
      else state.collapsed.delete(session.user_id);
    }
    saveCollapsed();
    drawAccounts();
  }

  function launchCharacter(session, account) {
    if (state.launching) return;
    state.launching = account.accountId;
    session.last_account_id = account.accountId;
    send('launch', { account_id: account.accountId, display_name: account.displayName || '' });
    drawAccounts();
  }

  function updateCharacter(info) {
    const known = state.characters.get(info.account_id) || {};
    const merged = Object.assign(known, info);
    state.characters.set(info.account_id, merged);
    const match = allCharacters().find(({ account }) => account.accountId === info.account_id);
    if (!match) return;
    for (const face of document.querySelectorAll('.char-face')) {
      if (face.dataset.accountId === info.account_id) fillPortrait(face, match.account, merged);
    }
    for (const meta of document.querySelectorAll('[data-meta-for]')) {
      if (meta.dataset.metaFor === info.account_id) meta.textContent = metaText(match.account);
    }
  }


  function gapSeconds() {
    const value = Math.round(Number($('launch-gap').value));
    return Number.isFinite(value) && value >= 0 ? Math.min(value, 3600) : 0;
  }

  function schedulerPosition() {
    const s = state.scheduler;
    return s.index !== null && s.index !== undefined && s.total ? ' (' + (s.index + 1) + '/' + s.total + ')' : '';
  }

  function drawLaunchBar() {
    const launch = $('btn-launch');
    if (state.scheduler.running) {
      $('launch-label').textContent = 'Launching in turn';
      $('launch-sub').textContent = state.scheduler.message + schedulerPosition();
      launch.textContent = 'Stop';
      launch.classList.add('btn-danger');
      launch.classList.remove('btn-primary');
      launch.disabled = false;
      return;
    }
    const count = state.selected.size;
    $('launch-label').textContent = count ? plural(count, 'character') + ' selected' : 'No characters selected';
    $('launch-sub').textContent = 'They start one after another, ' + gapSeconds() + ' s apart';
    launch.textContent = 'Launch';
    launch.classList.add('btn-primary');
    launch.classList.remove('btn-danger');
    launch.disabled = count === 0;
  }

  function scheduledAccounts() {
    return namedCharacters()
      .filter(({ account }) => state.selected.has(account.accountId))
      .map(({ account }) => ({ account_id: account.accountId, display_name: account.displayName }));
  }

  function startScheduler() {
    const accounts = scheduledAccounts();
    if (!accounts.length) {
      log('Tick at least one character first.', 'error');
      return;
    }
    send('scheduler_start', { accounts, delay_seconds: gapSeconds(), repeat: $('sched-repeat').checked });
  }

  function onLaunchButton() {
    if (state.scheduler.running) send('scheduler_stop');
    else startScheduler();
  }

  function syncGap(source) {
    const value = source.value;
    for (const input of [$('launch-gap'), $('sched-delay')]) if (input !== source) input.value = value;
    drawLaunchBar();
  }

  function planFor(accountId) {
    const plans = state.config && state.config.character_plans;
    return plans ? plans[accountId] || null : null;
  }

  function minutesLabel(minutes) {
    return minutes % 60 === 0 && minutes >= 60 ? minutes / 60 + 'h' : minutes + ' min';
  }

  function planSummary(plan) {
    if (!plan) return 'No script plan';
    const parts = [];
    const steps = (plan.steps || []).map((s) => s.script + ' ' + s.min_minutes + '-' + s.max_minutes + ' min').join(' › ');
    if (steps) parts.push(steps + (plan.repeat ? ' (repeats)' : ''));
    for (const timed of plan.timed || []) {
      const every = timed.every_min_minutes % 60 === 0 && timed.every_min_minutes >= 60 ? 'every ' + timed.every_min_minutes / 60 + 'h' : 'every ' + timed.every_min_minutes + ' min';
      parts.push(timed.script + ' ' + every);
    }
    if (plan.breaks) parts.push('breaks');
    if (plan.play_hours) parts.push(plan.play_hours.start + '-' + plan.play_hours.end);
    return parts.join(' · ') || 'No script plan';
  }

  function schedulerRow(session, account) {
    const id = account.accountId;
    const plan = planFor(id);
    const toggle = el('input', {
      class: 'switch',
      attrs: { type: 'checkbox', disabled: state.scheduler.running },
      on: { change: () => toggleSelected(id) },
    });
    toggle.checked = state.selected.has(id);
    const edit = el('button', {
      class: 'btn btn-small',
      text: plan ? 'Edit plan' : 'Set up plan',
      attrs: { type: 'button' },
      on: {
        click: (event) => {
          event.preventDefault();
          openPlanEditor(id);
        },
      },
    });
    return el('label', { class: 'toggle-row' }, [
      el('span', { class: 'toggle-text' }, [
        el('span', { class: 'toggle-title', text: account.displayName }),
        el('small', { class: 'toggle-note', text: session.display_name }),
        el('small', { class: 'toggle-note plan-summary', text: planSummary(plan) }),
      ]),
      edit,
      toggle,
    ]);
  }

  function drawScheduler() {
    const rows = namedCharacters().map(({ session, account }) => schedulerRow(session, account));
    $('scheduler-list').replaceChildren(...rows);
    setHidden($('scheduler-empty'), rows.length > 0);
    const running = state.scheduler.running;
    $('btn-scheduler-start').disabled = running;
    $('btn-scheduler-stop').disabled = !running;
    const notice = $('scheduler-status');
    setHidden(notice, !state.scheduler.message);
    notice.textContent = state.scheduler.message + schedulerPosition();
    notice.classList.toggle('notice-warn', running);
  }

  function onSchedulerStatus(event) {
    state.scheduler = { running: Boolean(event.running), message: event.message || '', index: event.index ?? null, total: event.total ?? null };
    log('Scheduler: ' + state.scheduler.message);
    drawScheduler();
    drawAccounts();
  }


  function pollInterval() {
    if (state.clients && state.clients.some((c) => c.state === 'starting')) return POLL_STARTING_MS;
    if (state.view === 'clients' || railQuery.matches) return POLL_WATCHED_MS;
    return POLL_IDLE_MS;
  }

  function schedulePoll() {
    window.clearTimeout(state.pollTimer);
    if (!state.config) return;
    state.pollTimer = window.setTimeout(() => {
      requestClients(false);
      schedulePoll();
    }, pollInterval());
  }

  function requestClients(force) {
    if (!force && state.pollSentAt && Date.now() - state.pollSentAt < POLL_STALE_MS) return;
    state.pollSentAt = Date.now();
    send('list_clients');
  }

  function isBusy(map, key) {
    const since = map.get(key);
    if (since === undefined) return false;
    if (Date.now() - since < BUSY_LIMIT_MS) return true;
    map.delete(key);
    return false;
  }

  function markBusy(map, key, redraw) {
    map.set(key, Date.now());
    window.setTimeout(redraw, BUSY_LIMIT_MS + 50);
    redraw();
  }

  function clientAction(type, pid, extra) {
    send(type, Object.assign({ pid }, extra || {}));
    markBusy(state.busyClients, pid, drawClients);
  }

  function badgeFor(clientState) {
    switch (clientState) {
      case 'active': return ['Active', 'badge badge-active'];
      case 'unloaded': return ['Disabled', 'badge'];
      case 'not-injected': return ['Not injected', 'badge'];
      case 'starting': return ['Injecting', 'badge badge-starting'];
      default: return ['Error', 'badge badge-error'];
    }
  }

  function sessionLabel(session) {
    if (session.state === 'in game') return 'In game';
    if (session.state === 'lobby') return 'In the lobby';
    return 'Loading';
  }

  function planIdle(plan) {
    return !plan || String(plan.detail || '').startsWith('Finished');
  }

  function savedPlans() {
    const plans = (state.config && state.config.character_plans) || {};
    return Object.entries(plans).filter(([, plan]) => plan && plan.name);
  }

  function planPicker(client) {
    const plans = savedPlans();
    const player = client.session && client.session.player ? client.session.player.toLowerCase() : '';
    const select = el('select', { class: 'input input-small plan-picker', attrs: { 'aria-label': 'Plan to run' } },
      plans.map(([id, plan]) => el('option', { text: plan.name + "'s plan", attrs: { value: id } })));
    const match = plans.find(([, plan]) => plan.name.toLowerCase() === player);
    if (match) select.value = match[0];
    const run = button('Run plan', '', () => {
      const plan = planFor(select.value);
      if (plan) clientAction('run_plan', client.pid, { plan });
    });
    return [select, run];
  }

  function sessionButton(client) {
    const last = client.session.last || '';
    const pending = last === 'logging in' || last === 'logging out';
    const inGame = client.session.state === 'in game';
    let label = inGame ? 'Log out' : 'Log in';
    if (last === 'logging in') label = 'Logging in…';
    if (last === 'logging out') label = 'Logging out…';
    return button(label, '', () => clientAction('session_action', client.pid, { log_in: !inGame }), { attrs: { type: 'button', disabled: pending } });
  }

  function clientButtons(client, busy) {
    const buttons = [];
    if (client.state === 'not-injected' || client.state === 'unloaded') {
      buttons.push(button('Inject', 'btn-primary', () => clientAction('inject_client', client.pid)));
    }
    if (client.state === 'active') {
      buttons.push(button('Reinject', '', () => clientAction('reinject_client', client.pid)));
      buttons.push(button('Uninject', 'btn-danger', () => clientAction('uninject_client', client.pid)));
      if (client.session && planIdle(client.plan)) buttons.push(sessionButton(client));
      if (client.plan) buttons.push(button('Stop plan', 'btn-danger', () => clientAction('stop_plan', client.pid)));
      else if (savedPlans().length) buttons.push(...planPicker(client));
    }
    if (busy) for (const b of buttons) b.disabled = true;
    return buttons.length ? el('div', { class: 'run-buttons' }, buttons) : null;
  }

  function clientScriptLine(client) {
    if (client.state !== 'active') return 'No engine loaded';
    const parts = [];
    if (client.session) parts.push(sessionLabel(client.session));
    if (client.version) parts.push('engine v' + client.version);
    parts.push(plural(client.reloads || 0, 'reload'));
    return parts.join(' · ');
  }

  function clientCard(client, busy) {
    const [badgeText, badgeClass] = badgeFor(client.state);
    const player = client.session && client.session.player;
    const notes = [];
    if (client.plan) notes.push(el('p', { class: 'run-note', text: 'Plan ' + client.plan.name + ': ' + client.plan.detail }));
    if (client.detail) notes.push(el('p', { class: 'run-note run-error', text: client.detail }));
    if (client.plan && client.plan.problem) notes.push(el('p', { class: 'run-note run-error', text: client.plan.problem }));
    if (client.session && String(client.session.last || '').startsWith('failed')) {
      notes.push(el('p', { class: 'run-note run-error', text: 'Last log in/out ' + client.session.last }));
    }
    return el('div', { class: 'run-card' + (busy ? ' is-busy' : '') }, [
      el('div', { class: 'run-top' }, [
        el('span', { class: 'run-name', text: player ? player + ' · client ' + client.pid : 'Client ' + client.pid }),
        el('span', { class: badgeClass, text: badgeText }),
      ]),
      el('p', { class: 'run-script', text: clientScriptLine(client) }),
      ...notes,
      clientButtons(client, busy),
    ]);
  }

  function cardKey(client, busy) {
    return JSON.stringify([client.pid, client.state, client.version, client.reloads, client.detail, client.plan, client.session, savedPlans().length, busy]);
  }

  function drawClientList(container, cache) {
    const clients = state.clients || [];
    const seen = new Set();
    const nodes = clients.map((client) => {
      const busy = isBusy(state.busyClients, client.pid);
      const key = cardKey(client, busy);
      seen.add(client.pid);
      const cached = cache.get(client.pid);
      if (cached && cached.key === key) return cached.node;
      const node = clientCard(client, busy);
      cache.set(client.pid, { key, node });
      return node;
    });
    for (const pid of [...cache.keys()]) if (!seen.has(pid)) cache.delete(pid);
    nodes.forEach((node, index) => {
      if (container.children[index] !== node) container.insertBefore(node, container.children[index] || null);
    });
    while (container.children.length > nodes.length) container.lastElementChild.remove();
  }

  function drawClients() {
    drawClientList($('clients-list'), state.clientCards.main);
    drawClientList($('running-list'), state.clientCards.rail);
    const count = state.clients ? state.clients.length : 0;
    setHidden($('clients-empty'), count > 0);
    setHidden($('running-empty'), count > 0);
    const badge = $('nav-clients-count');
    badge.textContent = String(count);
    setHidden(badge, count === 0);
    drawStats();
  }

  function onClientsList(event) {
    state.pollSentAt = 0;
    state.clients = Array.isArray(event.clients) ? event.clients : [];
    const pids = new Set(state.clients.map((c) => c.pid));
    for (const pid of [...state.busyClients.keys()]) if (!pids.has(pid)) state.busyClients.delete(pid);
    drawClients();
    schedulePoll();
  }

  function onClientResult(event) {
    state.busyClients.delete(event.pid);
    log('pid ' + event.pid + ': ' + event.message, event.ok ? 'success' : 'error');
    drawClients();
  }


  function blankStep(timed) {
    return timed
      ? { script: '', min: 10, max: 15, everyMin: 240, everyMax: 250, runFirst: false, preset: '', limit: '', settings: {} }
      : { script: '', min: 30, max: 60, preset: '', limit: '', settings: {} };
  }

  function stepFromPlan(step, timed) {
    const row = {
      script: step.script || '',
      min: step.min_minutes,
      max: step.max_minutes,
      preset: step.preset ?? '',
      limit: step.daily_limit_minutes ?? '',
      settings: Object.assign({}, step.settings || {}),
    };
    if (timed) Object.assign(row, { everyMin: step.every_min_minutes, everyMax: step.every_max_minutes, runFirst: Boolean(step.run_first) });
    return row;
  }

  function characterById(accountId) {
    return allCharacters().find(({ account }) => account.accountId === accountId) || null;
  }

  function fillPlanForm(plan) {
    const editor = state.editor;
    editor.steps = plan ? (plan.steps || []).map((s) => stepFromPlan(s, false)) : [blankStep(false)];
    editor.timed = plan ? (plan.timed || []).map((s) => stepFromPlan(s, true)) : [];
    $('plan-repeat').checked = plan ? Boolean(plan.repeat) : true;
    $('plan-pause-min').value = plan ? plan.pause_min_seconds : 15;
    $('plan-pause-max').value = plan ? plan.pause_max_seconds : 90;
    const breaks = plan && plan.breaks;
    $('plan-breaks').checked = Boolean(breaks);
    $('plan-break-every-min').value = breaks ? breaks.every_min_minutes : 60;
    $('plan-break-every-max').value = breaks ? breaks.every_max_minutes : 120;
    $('plan-break-min').value = breaks ? breaks.min_minutes : 5;
    $('plan-break-max').value = breaks ? breaks.max_minutes : 20;
    const hours = plan && plan.play_hours;
    $('plan-hours').checked = Boolean(hours);
    $('plan-hours-start').value = hours ? hours.start : '09:00';
    $('plan-hours-end').value = hours ? hours.end : '23:00';
    const failure = (plan && plan.on_failure) || { notify: true, limit: 3, stop: false };
    $('plan-fail-notify').checked = failure.notify !== false;
    $('plan-fail-limit').value = failure.limit ?? 3;
    $('plan-fail-then').value = failure.stop ? 'stop' : 'skip';
    syncPlanGroups();
    drawPlanRows();
    setHidden($('plan-error'), true);
  }

  function fillCopyPicker(accountId) {
    const picker = $('plan-copy');
    const others = savedPlans().filter(([id]) => id !== accountId);
    picker.replaceChildren(el('option', { text: 'Another character…', attrs: { value: '' } }),
      ...others.map(([id, plan]) => el('option', { text: plan.name + "'s plan", attrs: { value: id } })));
    setHidden(picker.closest('.plan-copy'), others.length === 0);
  }

  function openPlanEditor(accountId) {
    const match = characterById(accountId);
    if (!match || !state.config) return;
    state.editor = { accountId, name: match.account.displayName, steps: [], timed: [], openSettings: null };
    $('plan-title').textContent = match.account.displayName + "'s script plan";
    const existing = planFor(accountId);
    setHidden($('btn-plan-delete'), !existing);
    fillCopyPicker(accountId);
    fillPlanForm(existing);
    fillScriptNames();
    requestStoreScripts();
    setHidden($('plan-card'), false);
    $('plan-card').scrollIntoView({ behavior: 'smooth', block: 'start' });
  }

  function closePlanEditor() {
    state.editor = null;
    setHidden($('plan-card'), true);
  }

  function syncPlanGroups() {
    setHidden($('plan-breaks-fields'), !$('plan-breaks').checked);
    setHidden($('plan-hours-fields'), !$('plan-hours').checked);
  }

  function numberInput(value, min, max, onChange, label) {
    const input = el('input', { class: 'input input-small', attrs: { type: 'number', min, max, 'aria-label': label } });
    input.value = value === '' || value === undefined || value === null ? '' : String(value);
    input.addEventListener('input', () => onChange(input.value === '' ? '' : Number(input.value)));
    return input;
  }

  function settingsLabel(row) {
    const count = Object.keys(row.settings || {}).length;
    return count ? 'Settings (' + count + ')' : 'Settings';
  }

  function moveRow(list, index, delta) {
    const target = index + delta;
    if (target < 0 || target >= list.length) return;
    [list[index], list[target]] = [list[target], list[index]];
    drawPlanRows();
  }

  function stepRow(row, index, list, timed) {
    const panel = el('div', { class: 'plan-settings', attrs: { hidden: true } });
    const settingsButton = button(settingsLabel(row), '', () => toggleSettings(row, panel, settingsButton));
    const script = el('input', { class: 'input plan-script', attrs: { list: 'script-names', placeholder: 'Script name', 'data-role': 'script', 'aria-label': 'Script' } });
    script.value = row.script;
    script.addEventListener('input', () => {
      row.script = script.value;
      row.settings = {};
      settingsButton.textContent = settingsLabel(row);
      setHidden(panel, true);
    });
    const main = el('div', { class: 'plan-step-main' }, [
      script,
      el('span', { class: 'plan-range' }, [
        numberInput(row.min, 1, 1440, (v) => { row.min = v; }, 'Shortest run in minutes'),
        el('span', { class: 'muted', text: 'to' }),
        numberInput(row.max, 1, 1440, (v) => { row.max = v; }, 'Longest run in minutes'),
        el('span', { class: 'muted', text: 'min' }),
      ]),
      timed ? null : button('↑', 'plan-move', () => moveRow(list, index, -1), { attrs: { type: 'button', 'aria-label': 'Move up', disabled: index === 0 } }),
      timed ? null : button('↓', 'plan-move', () => moveRow(list, index, 1), { attrs: { type: 'button', 'aria-label': 'Move down', disabled: index === list.length - 1 } }),
      settingsButton,
      button('Remove', 'btn-danger', () => {
        list.splice(index, 1);
        drawPlanRows();
      }),
    ]);
    const extra = el('div', { class: 'plan-step-extra' });
    if (timed) {
      const first = el('input', { attrs: { type: 'checkbox', 'data-role': 'run-first' } });
      first.checked = Boolean(row.runFirst);
      first.addEventListener('change', () => { row.runFirst = first.checked; });
      extra.append(
        el('span', { class: 'muted', text: 'every' }),
        numberInput(row.everyMin, 5, 10080, (v) => { row.everyMin = v; }, 'Shortest gap in minutes'),
        el('span', { class: 'muted', text: 'to' }),
        numberInput(row.everyMax, 5, 10080, (v) => { row.everyMax = v; }, 'Longest gap in minutes'),
        el('span', { class: 'muted', text: 'min' }),
        el('label', { class: 'plan-inline' }, [first, el('span', { text: 'at start' })]),
      );
    }
    extra.append(
      el('span', { class: 'muted', text: 'bank preset' }),
      numberInput(row.preset, 1, 18, (v) => { row.preset = v; }, 'Bank preset'),
      el('span', { class: 'muted', text: 'daily cap' }),
      numberInput(row.limit, 1, 1440, (v) => { row.limit = v; }, 'Daily cap in minutes'),
      el('span', { class: 'muted', text: 'min' }),
    );
    return el('div', { class: 'plan-step' }, [main, extra, panel]);
  }

  function drawPlanRows() {
    const editor = state.editor;
    if (!editor) return;
    $('plan-steps').replaceChildren(...editor.steps.map((row, i) => stepRow(row, i, editor.steps, false)));
    $('plan-timed').replaceChildren(...editor.timed.map((row, i) => stepRow(row, i, editor.timed, true)));
  }

  function fillScriptNames() {
    const names = (state.storeScripts || []).filter((s) => s.owned).map((s) => s.name).sort((a, b) => a.localeCompare(b));
    $('script-names').replaceChildren(...[...new Set(names)].map((name) => el('option', { attrs: { value: name } })));
  }

  function settingsClient() {
    const active = (state.clients || []).filter((c) => c.state === 'active');
    const name = state.editor ? state.editor.name.toLowerCase() : '';
    return active.find((c) => c.session && String(c.session.player || '').toLowerCase() === name) || active[0] || null;
  }

  function settingsMessage(panel, text) {
    panel.replaceChildren(el('p', { class: 'plan-settings-note', text }));
  }

  function toggleSettings(row, panel, settingsButton) {
    if (!panel.hidden) {
      setHidden(panel, true);
      return;
    }
    setHidden(panel, false);
    const script = row.script.trim();
    if (!script) return settingsMessage(panel, 'Pick a script first.');
    const client = settingsClient();
    if (!client) return settingsMessage(panel, 'Start a client with the engine loaded to see this script’s settings.');
    settingsMessage(panel, 'Loading settings…');
    const key = script.toLowerCase();
    const waiting = state.pendingSettings.get(key) || [];
    waiting.push((event) => drawSettings(row, panel, settingsButton, event));
    state.pendingSettings.set(key, waiting);
    send('script_settings', { pid: client.pid, script });
  }

  function settingControl(field, row, settingsButton) {
    const key = field.key;
    const current = Object.prototype.hasOwnProperty.call(row.settings, key) ? row.settings[key] : field.value;
    const store = (value) => {
      row.settings[key] = value;
      settingsButton.textContent = settingsLabel(row);
    };
    if (field.kind === 'bool') {
      const input = el('input', { class: 'switch', attrs: { type: 'checkbox' } });
      input.checked = Boolean(current);
      input.addEventListener('change', () => store(input.checked));
      return input;
    }
    if (field.kind === 'int') {
      const bound = (v) => (typeof v === 'number' && Math.abs(v) <= 1e9 ? v : null);
      const input = el('input', { class: 'input input-small', attrs: { type: 'number', min: bound(field.min), max: bound(field.max) } });
      input.value = current ?? '';
      input.addEventListener('input', () => { if (input.value !== '') store(Number(input.value)); });
      return input;
    }
    if (field.kind === 'choice') {
      const select = el('select', { class: 'input input-small' }, (field.choices || []).map((choice) => el('option', { text: choice, attrs: { value: choice } })));
      select.value = current ?? '';
      select.addEventListener('change', () => store(select.value));
      return select;
    }
    const input = el('input', { class: 'input input-small', attrs: { type: 'text', spellcheck: 'false' } });
    input.value = current ?? '';
    input.addEventListener('input', () => store(input.value));
    return input;
  }

  function drawSettings(row, panel, settingsButton, event) {
    if (event.error) return settingsMessage(panel, event.error);
    const fields = (Array.isArray(event.fields) ? event.fields : []).filter((f) => f.kind !== 'other');
    if (!fields.length) return settingsMessage(panel, 'This script has no settings.');
    const items = [el('p', { class: 'plan-settings-note', text: 'Changes here apply only when this plan runs ' + (event.name || row.script) + '.' })];
    for (const field of fields) {
      if (field.kind === 'section') {
        items.push(el('h4', { class: 'plan-settings-section', text: field.name }));
        continue;
      }
      items.push(el('label', { class: 'toggle-row plan-setting' }, [
        el('span', { class: 'toggle-text' }, [
          el('span', { class: 'toggle-title', text: field.name }),
          field.description ? el('small', { class: 'toggle-note', text: field.description }) : null,
        ]),
        settingControl(field, row, settingsButton),
      ]));
    }
    items.push(button('Use my saved settings', 'plan-reset', () => {
      row.settings = {};
      settingsButton.textContent = settingsLabel(row);
      drawSettings(row, panel, settingsButton, event);
    }));
    panel.replaceChildren(...items);
  }

  function onScriptSettings(event) {
    const key = String(event.script || '').toLowerCase();
    const waiting = state.pendingSettings.get(key) || [];
    state.pendingSettings.delete(key);
    for (const answer of waiting) answer(event);
  }

  function within(value, min, max) {
    return typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max;
  }

  function optionalWithin(value, min, max) {
    return value === '' || value === null || value === undefined || within(value, min, max);
  }

  function readNumber(id) {
    const raw = $(id).value;
    return raw === '' ? NaN : Number(raw);
  }

  function stepProblem(row, label) {
    if (!within(row.min, 1, 1440) || !within(row.max, 1, 1440)) return label + ' must run between 1 and 1440 minutes.';
    if (row.min > row.max) return label + ': the shortest run is longer than the longest.';
    if (!optionalWithin(row.preset, 1, 18)) return label + ': the bank preset must be 1 to 18.';
    if (!optionalWithin(row.limit, 1, 1440)) return label + ': the daily cap must be 1 to 1440 minutes.';
    return null;
  }

  function planProblem(editor) {
    const steps = editor.steps.filter((r) => r.script.trim());
    const timed = editor.timed.filter((r) => r.script.trim());
    if (!steps.length && !timed.length) return 'Add at least one script.';
    for (const row of steps.concat(timed)) {
      const problem = stepProblem(row, row.script.trim());
      if (problem) return problem;
    }
    for (const row of timed) {
      if (!within(row.everyMin, 5, 10080) || !within(row.everyMax, 5, 10080)) return row.script.trim() + ' must run every 5 to 10080 minutes.';
      if (row.everyMin > row.everyMax) return row.script.trim() + ': the shorter gap must come first.';
    }
    const pauseMin = readNumber('plan-pause-min');
    const pauseMax = readNumber('plan-pause-max');
    if (!within(pauseMin, 0, 600) || !within(pauseMax, 0, 600)) return 'The pause between scripts must be 0 to 600 seconds.';
    if (pauseMin > pauseMax) return 'The shorter pause must come first.';
    if ($('plan-breaks').checked) {
      const everyMin = readNumber('plan-break-every-min');
      const everyMax = readNumber('plan-break-every-max');
      const lengthMin = readNumber('plan-break-min');
      const lengthMax = readNumber('plan-break-max');
      if (!within(everyMin, 10, 1440) || !within(everyMax, 10, 1440)) return 'Breaks come after 10 to 1440 minutes of play.';
      if (everyMin > everyMax) return 'Breaks: the shorter stretch of play must come first.';
      if (!within(lengthMin, 1, 1440) || !within(lengthMax, 1, 1440)) return 'A break lasts 1 to 1440 minutes.';
      if (lengthMin > lengthMax) return 'Breaks: the shorter break must come first.';
    }
    if ($('plan-hours').checked) {
      const start = $('plan-hours-start').value;
      const end = $('plan-hours-end').value;
      if (!start || !end) return 'Play hours need a start and an end.';
      if (start === end) return 'Play hours need a start and an end that differ.';
    }
    if (!within(readNumber('plan-fail-limit'), 0, 100)) return 'The failure limit must be 0 to 100.';
    return null;
  }

  function planStep(row) {
    const step = { script: row.script.trim(), min_minutes: row.min, max_minutes: row.max };
    if (Object.keys(row.settings || {}).length) step.settings = Object.assign({}, row.settings);
    if (row.preset !== '' && row.preset !== null && row.preset !== undefined) step.preset = row.preset;
    if (row.limit !== '' && row.limit !== null && row.limit !== undefined) step.daily_limit_minutes = row.limit;
    return step;
  }

  function buildPlan(editor) {
    const plan = {
      name: editor.name,
      steps: editor.steps.filter((r) => r.script.trim()).map(planStep),
      repeat: $('plan-repeat').checked,
      pause_min_seconds: readNumber('plan-pause-min'),
      pause_max_seconds: readNumber('plan-pause-max'),
    };
    const timed = editor.timed.filter((r) => r.script.trim()).map((row) => Object.assign(planStep(row), {
      every_min_minutes: row.everyMin,
      every_max_minutes: row.everyMax,
      run_first: Boolean(row.runFirst),
    }));
    if (timed.length) plan.timed = timed;
    if ($('plan-breaks').checked) {
      plan.breaks = {
        every_min_minutes: readNumber('plan-break-every-min'),
        every_max_minutes: readNumber('plan-break-every-max'),
        min_minutes: readNumber('plan-break-min'),
        max_minutes: readNumber('plan-break-max'),
      };
    }
    if ($('plan-hours').checked) plan.play_hours = { start: $('plan-hours-start').value, end: $('plan-hours-end').value };
    plan.on_failure = { notify: $('plan-fail-notify').checked, limit: readNumber('plan-fail-limit'), stop: $('plan-fail-then').value === 'stop' };
    return plan;
  }

  function savePlan(event) {
    event.preventDefault();
    const editor = state.editor;
    if (!editor) return;
    const problem = planProblem(editor);
    const notice = $('plan-error');
    setHidden(notice, !problem);
    notice.textContent = problem || '';
    if (problem) return;
    state.config.character_plans = state.config.character_plans || {};
    state.config.character_plans[editor.accountId] = buildPlan(editor);
    send('save_config', { config: state.config });
    closePlanEditor();
    drawScheduler();
    drawClients();
  }

  function deletePlan() {
    const editor = state.editor;
    if (!editor || !state.config.character_plans) return;
    delete state.config.character_plans[editor.accountId];
    send('save_config', { config: state.config });
    closePlanEditor();
    drawScheduler();
    drawClients();
  }

  function copyPlan() {
    const source = planFor($('plan-copy').value);
    if (!source || !state.editor) return;
    fillPlanForm(source);
    $('plan-copy').value = '';
  }


  function requestStoreScripts() {
    if (state.view !== 'store' && state.storeAsked) return;
    state.storeAsked = true;
    send('store_scripts');
  }

  function storeBadges(script) {
    const badges = [];
    const add = (text, cls) => badges.push(el('span', { class: 'badge' + (cls ? ' ' + cls : ''), text }));
    if (script.free) add('Free', 'badge-ok');
    if (script.pending) add('Trial ready', 'badge-ok');
    if (script.owned) add(script.trial ? 'Trial' : script.free ? 'Claimed' : 'Owned', 'badge-ok');
    else add(script.free ? 'Not claimed' : 'Not owned', 'badge-warn');
    if (script.sale_percent && !script.free) add(script.sale_percent + '% off', 'badge-starting');
    if (script.installable && script.install_state === 'current') add('Installed', 'badge-ok');
    if (script.installable && script.install_state === 'outdated') add('Update available', 'badge-warn');
    if (script.installable && script.install_state === 'in_game' && script.owned) add('Loads in game', 'badge-active');
    return badges;
  }

  function priceText(script) {
    if (script.free) return 'Free · 30 days, renews free';
    const p = script.prices;
    if (p) return p.week + ' X a week · ' + p.fortnight + ' X a fortnight · ' + p.month + ' X a month';
    return 'See the store';
  }

  function metaItem(label, value) {
    return el('span', { class: 'store-meta-item' }, [label + ' ', el('b', { text: value })]);
  }

  function storeActions(script) {
    const actions = [];
    const inGame = script.install_state === 'in_game';
    if (script.owned && script.installable && !inGame) {
      const busy = isBusy(state.busyStore, script.internal_name);
      const label = busy ? 'Working…' : script.install_state === 'missing' ? 'Install' : script.install_state === 'outdated' ? 'Update' : 'Reinstall';
      actions.push(button(label, 'btn-primary', () => {
        send('store_install', { internal_name: script.internal_name });
        markBusy(state.busyStore, script.internal_name, drawStoreList);
      }, { attrs: { type: 'button', disabled: busy } }));
    }
    if (script.store_url) {
      const label = script.owned ? (script.free ? 'Renew free' : 'View') : script.free ? 'Get it free' : 'Buy';
      actions.push(button(label, script.owned ? '' : 'btn-strong', () => send('open_url', { url: script.store_url })));
    }
    return actions;
  }

  function storeCard(script) {
    const inGame = script.install_state === 'in_game';
    const meta = [metaItem('Price', priceText(script))];
    if (script.installable) meta.push(metaItem('Version', 'v' + script.version));
    if (script.owned && script.expires_at && !script.pending) meta.push(metaItem(script.trial ? 'Trial ends' : 'Until', expiryText(script.expires_at)));
    const notes = [];
    if (script.pending) {
      notes.push(el('p', { class: 'store-desc', text: 'Your trial hour starts when you launch the game with Project X.' + (inGame ? '' : ' Install it first.') }));
    }
    if (inGame && script.installable) {
      notes.push(el('p', { class: 'store-desc', text: 'Downloads into the game each time you start it. Nothing is saved on your PC.' }));
    }
    return el('div', { class: 'store-card' }, [
      el('h3', { class: 'store-name', text: script.name }),
      el('div', { class: 'store-badges' }, storeBadges(script)),
      el('div', { class: 'store-meta' }, meta),
      ...notes,
      el('div', { class: 'store-actions' }, storeActions(script)),
    ]);
  }

  function drawStoreList() {
    const scripts = state.storeScripts || [];
    $('store-list').replaceChildren(...scripts.map(storeCard));
    const error = $('store-error');
    setHidden(error, !state.storeError);
    error.textContent = state.storeError || '';
    setHidden($('store-empty'), !(state.storeScripts && !scripts.length && !state.storeError));
  }

  function onStoreScripts(event) {
    state.storeScripts = Array.isArray(event.scripts) ? event.scripts : [];
    state.storeError = event.error || null;
    if (event.error) log(event.error, 'error');
    drawStoreList();
    if (state.editor) fillScriptNames();
  }

  function onStoreResult(event) {
    state.busyStore.delete(event.internal_name);
    log(event.message, event.ok ? 'success' : 'error');
    drawStoreList();
  }

  function balanceText(cents) {
    const value = cents / 100;
    return (Number.isInteger(value) ? String(value) : value.toFixed(2)) + ' X';
  }

  function storeOrigin(base) {
    return String(base || '').replace(/^[a-z]+:\/\//i, '');
  }

  function drawUserCard() {
    const s = state.store;
    const account = s.account;
    $('user-name').textContent = s.signedIn ? s.name || 'Signed in' : 'Not signed in';
    $('user-name').title = s.signedIn ? s.name || '' : '';
    const tier = $('user-tier');
    setHidden(tier, !(account && account.membership));
    tier.textContent = (account && account.membership) || '';
    setHidden($('user-developer'), !(account && account.developer));
    const hasBalance = account && typeof account.balance_cents === 'number';
    setHidden($('user-balance-row'), !hasBalance);
    $('user-balance').textContent = hasBalance ? balanceText(account.balance_cents) : '';
    const sub = $('user-sub');
    sub.textContent = s.pairing ? 'Approve code ' + s.pairing.code + ' in your browser.' : s.signedIn ? 'Store linked. Your scripts install here.' : 'Sign in so the scripts you buy install here.';
    setHidden(sub, Boolean(account) && !s.pairing);
    const signIn = $('btn-user-sign-in');
    setHidden(signIn, s.signedIn);
    signIn.disabled = Boolean(s.pairing);
    $('user-sign-in-label').textContent = s.pairing ? 'Waiting…' : 'Sign in';
    setHidden($('btn-user-sign-out'), !s.signedIn);
  }

  function drawStoreAccount() {
    const s = state.store;
    $('store-account').textContent = s.signedIn ? s.name || 'Signed in' : 'Not signed in';
    $('store-origin').textContent = storeOrigin(s.base) || '…';
    const signIn = $('btn-store-sign-in');
    setHidden(signIn, s.signedIn);
    signIn.disabled = Boolean(s.pairing);
    $('store-sign-in-label').textContent = s.pairing ? 'Waiting for approval…' : 'Sign in with Discord';
    setHidden($('btn-store-sign-out'), !s.signedIn);
    const pairing = $('store-pairing');
    setHidden(pairing, !s.pairing);
    if (s.pairing) {
      $('store-code').textContent = s.pairing.code;
      $('store-pairing-link').dataset.url = s.pairing.url;
    }
  }

  function signInDialogOpen() {
    return $('sign-in-dialog').open;
  }

  function openSignInDialog() {
    const dialog = $('sign-in-dialog');
    if (dialog.open) return;
    try {
      dialog.showModal();
    } catch (e) {
      dialog.setAttribute('open', '');
    }
  }

  function closeSignInDialog() {
    const dialog = $('sign-in-dialog');
    if (dialog.open) dialog.close();
  }

  function drawSignInDialog() {
    const s = state.store;
    if (s.signedIn) {
      closeSignInDialog();
      return;
    }
    const waiting = $('sign-in-waiting');
    setHidden(waiting, !s.pairing);
    if (s.pairing) {
      $('sign-in-code').textContent = s.pairing.code;
      $('sign-in-reopen').dataset.url = s.pairing.url;
    }
    const error = $('sign-in-error');
    setHidden(error, !s.error);
    error.textContent = s.error || '';
    const go = $('sign-in-go');
    go.disabled = Boolean(s.pairing);
    $('sign-in-go-label').textContent = s.pairing ? 'Waiting for approval…' : 'Sign in with Discord';
    if (s.known && !state.signInAnswered) openSignInDialog();
  }

  function onStoreStatus(event) {
    const before = state.store.signedIn;
    state.store = {
      signedIn: Boolean(event.signed_in),
      known: true,
      name: event.name || null,
      base: event.store || '',
      pairing: event.pairing || null,
      account: event.account || null,
      error: event.error || null,
    };
    if (event.error) log(event.error, 'error');
    if (!before && state.store.signedIn) log('Signed in to the store as ' + (state.store.name || 'your account'), 'success');
    drawUserCard();
    drawStoreAccount();
    drawSignInDialog();
    drawHero();
  }

  function storeSignIn() {
    send('store_sign_in');
  }

  function storeSignOut() {
    state.signInAnswered = true;
    send('store_sign_out');
  }

  function dismissSignIn() {
    state.signInAnswered = true;
    closeSignInDialog();
  }

  function openPairingLink(event) {
    event.preventDefault();
    const url = event.currentTarget.dataset.url;
    if (url) send('open_url', { url });
  }


  function sizeText(bytes) {
    if (!bytes) return '';
    return bytes >= 1048576 ? (bytes / 1048576).toFixed(1) + ' MB' : Math.max(1, Math.round(bytes / 1024)) + ' KB';
  }

  function drawLauncherStatus() {
    const l = state.launcher;
    const status = l.status;
    const line = $('client-status');
    const update = status && status.launcher_update;
    let text = 'Launcher v' + (status ? status.launcher_version : '');
    if (status && update) text = 'v' + status.launcher_version + ' · update available';
    else if (status && status.release_tag) text = 'v' + status.launcher_version + ' · up to date';
    $('sidebar-version').textContent = status ? text : 'Launcher';
    line.classList.toggle('ok', Boolean(status && status.release_tag && !update));
    line.classList.toggle('warn', Boolean(update));
    const strip = $('launcher-update');
    setHidden(strip, !update);
    if (!update) return;
    const parts = ['You have ' + status.launcher_version, status.release_tag || 'latest', sizeText(update.size)].filter(Boolean);
    $('launcher-update-detail').textContent = l.updating || l.failed ? l.message : parts.join(' · ');
    const btn = $('btn-launcher-update');
    btn.disabled = l.updating;
    $('btn-launcher-update-label').textContent = l.failed ? 'Open download page' : l.updating ? 'Updating...' : 'Update';
  }

  function onUpdateButton() {
    const l = state.launcher;
    const update = l.status && l.status.launcher_update;
    if (!update) return;
    if (l.failed) {
      const url = update.page || update.url;
      if (url) send('open_url', { url });
      return;
    }
    l.updating = true;
    l.message = 'Starting the update…';
    send('launcher_update_install');
    drawLauncherStatus();
  }

  function onUpdateProgress(event) {
    const l = state.launcher;
    l.message = event.message || '';
    l.updating = event.stage === 'downloading' || event.stage === 'restarting';
    if (event.stage === 'failed') {
      l.failed = true;
      log(event.message, 'error');
    }
    drawLauncherStatus();
  }


  function loadSettingsForm() {
    const config = state.config || {};
    $('chk-close-after').checked = Boolean(config.close_after_launch);
    $('chk-auto-inject').checked = Boolean(config.auto_inject_projectx);
    $('chk-debug-logging').checked = Boolean(config.debug_logging);
    $('inp-launch-cmd').value = config.custom_launch_command || '';
  }

  function saveSettings() {
    if (!state.config) return;
    const command = $('inp-launch-cmd').value.trim();
    Object.assign(state.config, {
      close_after_launch: $('chk-close-after').checked,
      auto_inject_projectx: $('chk-auto-inject').checked,
      debug_logging: $('chk-debug-logging').checked,
      custom_launch_command: command ? command : null,
    });
    send('save_config', { config: state.config });
  }


  function onInit(event) {
    state.config = event.config || {};
    state.sessions = Array.isArray(event.sessions) ? event.sessions : [];
    loadSettingsForm();
    drawAccounts();
    drawScheduler();
    log('Launcher ready');
    send('launcher_status');
    requestClients(true);
    schedulePoll();
  }

  function onLoginComplete(event) {
    const session = event.session;
    state.sessions = state.sessions.filter((s) => s.user_id !== session.user_id).concat([session]);
    unfold(session.user_id);
    log('Logged in as ' + session.display_name, 'success');
    drawAccounts();
    drawScheduler();
  }

  function onLogoutComplete(event) {
    state.sessions = state.sessions.filter((s) => s.user_id !== event.user_id);
    unfold(event.user_id);
    log('Logged out');
    drawAccounts();
    drawScheduler();
  }

  function finishLaunch() {
    state.launching = null;
    drawAccounts();
  }

  const handlers = {
    init: onInit,
    sessions_updated: (e) => {
      state.sessions = Array.isArray(e.sessions) ? e.sessions : [];
      drawAccounts();
      drawScheduler();
    },
    login_complete: onLoginComplete,
    login_error: (e) => log(e.message, 'error'),
    logout_complete: onLogoutComplete,
    character_info: updateCharacter,
    scheduler_status: onSchedulerStatus,
    launch_status: (e) => log(e.message),
    launch_complete: () => {
      finishLaunch();
      log('Game launched', 'success');
      requestClients(true);
    },
    launch_error: (e) => {
      finishLaunch();
      log(e.message, 'error');
    },
    config_saved: () => log('Settings saved', 'success'),
    save_failed: (e) => log(e.message, 'error'),
    clients_list: onClientsList,
    client_control_result: onClientResult,
    launcher_status: (e) => {
      state.launcher.status = e.status || null;
      drawLauncherStatus();
    },
    launcher_update_progress: onUpdateProgress,
    store_status: onStoreStatus,
    store_scripts: onStoreScripts,
    store_result: onStoreResult,
    script_settings: onScriptSettings,
  };

  window.__projectx_callback = (event) => {
    const handler = event && handlers[event.type];
    if (!handler) return;
    try {
      handler(event);
    } catch (e) {
      console.error('Could not handle ' + event.type, e);
    }
  };


  function wire() {
    for (const link of document.querySelectorAll('.nav-link[data-view]')) {
      link.addEventListener('click', () => setView(link.dataset.view));
    }
    $('btn-login').addEventListener('click', () => send('login'));
    $('btn-hero-play').addEventListener('click', () => {
      const target = heroTarget();
      if (target) launchCharacter(target.session, target.account);
    });
    $('btn-select-all').addEventListener('click', selectAll);
    $('btn-expand-all').addEventListener('click', expandAll);
    $('btn-launch').addEventListener('click', onLaunchButton);
    $('launch-gap').addEventListener('input', (e) => syncGap(e.target));
    $('sched-delay').addEventListener('input', (e) => syncGap(e.target));
    $('btn-scheduler-start').addEventListener('click', startScheduler);
    $('btn-scheduler-stop').addEventListener('click', () => send('scheduler_stop'));
    for (const id of ['btn-refresh-clients', 'btn-side-refresh']) $(id).addEventListener('click', () => requestClients(true));
    $('plan-editor').addEventListener('submit', savePlan);
    $('btn-plan-cancel').addEventListener('click', closePlanEditor);
    $('btn-plan-delete').addEventListener('click', deletePlan);
    $('btn-plan-add-step').addEventListener('click', () => {
      if (!state.editor) return;
      state.editor.steps.push(blankStep(false));
      drawPlanRows();
    });
    $('btn-plan-add-timed').addEventListener('click', () => {
      if (!state.editor) return;
      state.editor.timed.push(blankStep(true));
      drawPlanRows();
    });
    $('plan-breaks').addEventListener('change', syncPlanGroups);
    $('plan-hours').addEventListener('change', syncPlanGroups);
    $('plan-copy').addEventListener('change', copyPlan);
    $('btn-store-page').addEventListener('click', () => {
      if (state.store.base) send('open_url', { url: state.store.base.replace(/\/+$/, '') + '/rs3/store' });
    });
    $('btn-store-refresh').addEventListener('click', () => {
      send('store_status');
      send('store_scripts');
    });
    for (const id of ['btn-store-sign-in', 'btn-user-sign-in', 'sign-in-go']) $(id).addEventListener('click', storeSignIn);
    for (const id of ['btn-store-sign-out', 'btn-user-sign-out']) $(id).addEventListener('click', storeSignOut);
    for (const id of ['store-pairing-link', 'sign-in-reopen']) $(id).addEventListener('click', openPairingLink);
    $('sign-in-later').addEventListener('click', dismissSignIn);
    $('sign-in-dialog').addEventListener('cancel', (event) => {
      event.preventDefault();
      dismissSignIn();
    });
    $('btn-clear-logs').addEventListener('click', clearLog);
    $('btn-reset-settings').addEventListener('click', loadSettingsForm);
    $('btn-save-settings').addEventListener('click', saveSettings);
    $('btn-launcher-update').addEventListener('click', onUpdateButton);
    document.addEventListener('keydown', (event) => {
      if (event.key === 'Escape' && !signInDialogOpen() && state.view !== 'play') setView('play');
    });
    railQuery.addEventListener('change', schedulePoll);
    window.setInterval(() => {
      if (state.store.signedIn && document.visibilityState === 'visible') send('store_status');
    }, STORE_STATUS_MS);
  }

  wire();
  drawAccounts();
  drawLauncherStatus();
  send('ready');
})();
