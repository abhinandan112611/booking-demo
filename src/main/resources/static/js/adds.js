/* ADDS shared front-end helpers: API calls, header/footer, login redirect, formatting. Vanilla JS. */
'use strict';

const ADDS = (() => {
  const CLASS_NAMES = {
    '1A': 'AC First Class (1A)', '2A': 'AC 2 Tier (2A)', '3A': 'AC 3 Tier (3A)', '3E': 'AC 3 Economy (3E)',
    'CC': 'AC Chair Car (CC)', 'SL': 'Sleeper (SL)', '2S': 'Second Sitting (2S)'
  };
  const CLASS_ORDER = ['1A', '2A', '3A', '3E', 'CC', 'SL', '2S'];
  const BERTHS = {
    SL: ['LB', 'MB', 'UB', 'SL', 'SU'], '3A': ['LB', 'MB', 'UB', 'SL', 'SU'], '3E': ['LB', 'MB', 'UB', 'SL', 'SU'],
    '2A': ['LB', 'UB', 'SL', 'SU'], '1A': ['LB', 'UB'], CC: ['WS', 'MS', 'AS'], '2S': ['WS', 'MS', 'AS']
  };
  const BERTH_NAMES = { LB: 'Lower', MB: 'Middle', UB: 'Upper', SL: 'Side Lower', SU: 'Side Upper',
    WS: 'Window', MS: 'Middle', AS: 'Aisle', NONE: 'No Preference' };
  const FOOTER = 'ADDS is a student project with synthetic data. Payments, Aadhaar and OTP are simulated.';

  let me = null;
  let serverOffsetMs = 0;

  function esc(s) {
    return String(s ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  async function api(method, url, body, headers) {
    const opt = { method, headers: Object.assign({ 'Accept': 'application/json' }, headers || {}), credentials: 'same-origin' };
    if (body !== undefined) {
      opt.headers['Content-Type'] = 'application/json';
      opt.body = JSON.stringify(body);
    }
    let res;
    try {
      res = await fetch(url, opt);
    } catch (e) {
      return { status: 0, ok: false, data: { message: 'The server could not be reached.' } };
    }
    let data = null;
    const text = await res.text();
    if (text) {
      try { data = JSON.parse(text); } catch (e) { data = { message: text.slice(0, 200) }; }
    }
    // retryAfter: seconds from the Retry-After header (login protection answers), or null.
    const ra = Number(res.headers.get('Retry-After'));
    return { status: res.status, ok: res.ok, data: data || {}, retryAfter: ra > 0 ? ra : null };
  }

  function key() {
    if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
    return 'k-' + Date.now() + '-' + Math.random().toString(16).slice(2);
  }

  function money(v) {
    const n = Number(v);
    return isFinite(n) ? '₹ ' + n.toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) : '-';
  }
  function d(v) { return v ? new Date(String(v).length <= 10 ? v + 'T00:00:00' : v) : null; }
  function time(v) { const x = d(v); return x ? x.toTimeString().slice(0, 5) : '-'; }
  function day(v) {
    const x = d(v);
    return x ? x.toLocaleDateString('en-GB', { weekday: 'short', day: '2-digit', month: 'short' }) : '-';
  }
  function longDay(v) {
    const x = d(v);
    return x ? x.toLocaleDateString('en-GB', { weekday: 'short', day: '2-digit', month: 'short', year: 'numeric' }) : '-';
  }
  function stamp(v) { const x = d(v); return x ? longDay(v) + ' ' + x.toTimeString().slice(0, 5) : '-'; }
  function dur(min) { return Math.floor(min / 60) + 'h ' + String(min % 60).padStart(2, '0') + 'm'; }
  function iso(date) {
    const z = new Date(date.getTime() - date.getTimezoneOffset() * 60000);
    return z.toISOString().slice(0, 10);
  }
  function params() { return new URLSearchParams(location.search); }
  function errText(r) {
    const m = (r.data && r.data.message) || 'Something went wrong (' + r.status + ').';
    return r.data && r.data.error ? m + ' [' + r.data.error + ']' : m;
  }
  function showError(el, r) { el.innerHTML = '<div class="err">' + esc(typeof r === 'string' ? r : errText(r)) + '</div>'; }

  /* Header and footer are injected so every page carries the same chrome and the one-line footer. */
  function chrome(active) {
    const head = document.createElement('div');
    head.innerHTML =
      '<header class="topbar"><div class="wrap">' +
      '<a class="logo" href="/index.html" aria-label="ADDS home"><span class="logo-mark" aria-hidden="true">ADDS</span>' +
      '<span>ADDS</span></a>' +
      '<span class="clock" id="adds-clock" title="Server time (Asia/Kolkata)"></span>' +
      '<nav class="nav" aria-label="Main">' +
      '<a href="/index.html" data-k="home">Trains</a>' +
      '<a href="/bookings.html" data-k="bookings">My Bookings</a>' +
      '<a href="/index.html#pnr" data-k="pnr">PNR Status</a>' +
      '<a href="/account.html" data-k="account">My Account</a>' +
      '<a href="/admin.html" data-k="admin">Admin</a>' +
      '<span class="who" id="adds-who"></span>' +
      '<button class="btn-nav" id="adds-auth" type="button">Login</button>' +
      '</nav></div></header>';
    document.body.prepend(head);
    const a = head.querySelector('[data-k="' + active + '"]');
    if (a) a.classList.add('active');
    const foot = document.createElement('footer');
    foot.className = 'site';
    foot.innerHTML = '<div class="wrap">' + esc(FOOTER) + '</div>';
    document.body.append(foot);
    document.getElementById('adds-auth').addEventListener('click', async () => {
      if (me) {
        await api('POST', '/api/auth/logout');
        me = null;
        renderWho();
        location.href = '/index.html';
      } else {
        goLogin();
      }
    });
    tickClock();
    setInterval(tickClock, 1000);
    return refreshMe();
  }

  function setServerTime(v) {
    const x = d(v);
    if (x) serverOffsetMs = x.getTime() - Date.now();
  }
  function tickClock() {
    const el = document.getElementById('adds-clock');
    if (!el) return;
    const now = new Date(Date.now() + serverOffsetMs);
    el.textContent = now.toLocaleDateString('en-GB', { day: '2-digit', month: 'short', year: 'numeric' }).replace(/ /g, '-') +
      ' [' + now.toTimeString().slice(0, 8) + ']';
  }

  async function refreshMe() {
    const r = await api('GET', '/api/me');
    me = r.ok ? r.data : null;
    renderWho();
    const h = await api('GET', '/api/health');
    if (h.ok && h.data.serverTime) setServerTime(h.data.serverTime);
    return me;
  }
  function renderWho() {
    const w = document.getElementById('adds-who');
    const b = document.getElementById('adds-auth');
    if (!w || !b) return;
    w.textContent = me ? 'Welcome ' + me.name + (me.aadhaarVerified ? ' (Aadhaar verified)' : '') : '';
    b.textContent = me ? 'Logout' : 'Login';
  }

  /* Login lives on its own page (login.html). Pages that need a session send the visitor there with
     ?next=<this page>, and login.html returns to it afterwards. next is only ever a same-site path
     (starts with one "/", not "//" or "/\"), so it cannot redirect to another site. */
  function safeNext(v) {
    const s = String(v || '');
    if (!/^\/(?![\/\\])/.test(s)) return null;
    if (/^\/(login|register)\.html/.test(s)) return null;
    return s;
  }
  function loginUrl(next) {
    const n = safeNext(next === undefined ? location.pathname + location.search + location.hash : next);
    return '/login.html' + (n ? '?next=' + encodeURIComponent(n) : '');
  }
  function goLogin(next) { location.href = loginUrl(next); }
  /* Returns the user when signed in; otherwise redirects to login.html and returns null. */
  async function requireLogin(next) {
    if (me) return me;
    goLogin(next);
    return null;
  }

  /* Station autocomplete: "NAME - CODE" values in a datalist; code() reads the code back. */
  function stationInput(input) {
    const list = document.createElement('datalist');
    list.id = input.id + '-list';
    input.setAttribute('list', list.id);
    input.after(list);
    let t = null;
    input.addEventListener('input', () => {
      clearTimeout(t);
      const q = input.value.trim();
      if (q.length < 2 || / - [A-Z0-9]{2,6}$/.test(q)) return;
      t = setTimeout(async () => {
        const r = await api('GET', '/api/stations?q=' + encodeURIComponent(q));
        if (!r.ok || !Array.isArray(r.data)) return;
        list.innerHTML = r.data.map(s => '<option value="' + esc(s.name + ' - ' + s.code) + '">').join('');
      }, 200);
    });
  }
  function code(v) {
    const s = String(v || '').trim();
    const m = s.match(/ - ([A-Z0-9]{2,6})$/);
    return (m ? m[1] : s).toUpperCase();
  }

  return { CLASS_NAMES, CLASS_ORDER, BERTHS, BERTH_NAMES, FOOTER, esc, api, key, money, time, day, longDay, stamp, dur, iso,
    params, errText, showError, chrome, setServerTime, requireLogin, goLogin, loginUrl, safeNext, stationInput, code,
    get me() { return me; }, refreshMe };
})();
