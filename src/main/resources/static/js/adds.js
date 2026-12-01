/* ADDS shared front-end helpers: API calls, header/footer, login modal, formatting. Vanilla JS. */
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
  const FOOTER = 'ADDS is a student demonstration project. Payments are simulated. No real tickets are issued.';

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
    return { status: res.status, ok: res.ok, data: data || {} };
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

  /* Header, demo strip and footer are injected so every page carries the demo notice. */
  function chrome(active) {
    const head = document.createElement('div');
    head.innerHTML =
      '<div class="demo-strip" role="note"><div class="wrap"><b>Demo:</b> synthetic trains and fares, simulated payment, ' +
      'simulated Aadhaar and OTP. Nothing here is a real ticket.</div></div>' +
      '<header class="topbar"><div class="wrap">' +
      '<a class="logo" href="/index.html" aria-label="ADDS home"><span class="logo-mark" aria-hidden="true">ADDS</span>' +
      '<span>ADDS<small>Railway reservation demo</small></span></a>' +
      '<span class="clock" id="adds-clock" title="Server time (Asia/Kolkata)"></span>' +
      '<nav class="nav" aria-label="Main">' +
      '<a href="/index.html" data-k="home">Trains</a>' +
      '<a href="/bookings.html" data-k="bookings">My Bookings</a>' +
      '<a href="/index.html#pnr" data-k="pnr">PNR Status</a>' +
      '<a href="/account.html" data-k="account">My Account</a>' +
      '<a href="/admin.html" data-k="admin">Admin (demo)</a>' +
      '<span class="who" id="adds-who"></span>' +
      '<button class="btn-nav" id="adds-auth" type="button">Login / Register</button>' +
      '</nav></div></header>';
    document.body.prepend(head);
    const a = head.querySelector('[data-k="' + active + '"]');
    if (a) a.classList.add('active');
    const foot = document.createElement('footer');
    foot.className = 'demo';
    foot.innerHTML = '<div class="wrap"><b>' + esc(FOOTER) + '</b><br>ADDS is not affiliated with any railway or ticketing ' +
      'operator. Stations come from a public 2016 dataset; trains, timetables, fares and berths are synthetic. ' +
      'Rules are a demo configuration and some are marked "to be verified".</div>';
    document.body.append(foot);
    modalSetup();
    document.getElementById('adds-auth').addEventListener('click', async () => {
      if (me) {
        await api('POST', '/api/auth/logout');
        me = null;
        renderWho();
        location.href = '/index.html';
      } else {
        openLogin();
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
    w.textContent = me ? 'Welcome ' + me.name + (me.aadhaarVerified ? ' (Aadhaar demo-verified)' : '') : '';
    b.textContent = me ? 'Logout' : 'Login / Register';
  }

  /* Login modal (also used before booking). */
  let loginResolve = null;
  function modalSetup() {
    const m = document.createElement('div');
    m.className = 'modal-back';
    m.id = 'adds-login';
    m.innerHTML =
      '<div class="modal" role="dialog" aria-modal="true" aria-labelledby="adds-login-t">' +
      '<div class="modal-h"><span id="adds-login-t">LOGIN</span><button type="button" aria-label="Close" data-x>&times;</button></div>' +
      '<form class="modal-b" id="adds-login-f">' +
      '<label class="f" for="lg-email">Email</label><input class="in" id="lg-email" type="email" autocomplete="username" required>' +
      '<label class="f" for="lg-pass">Password</label><input class="in" id="lg-pass" type="password" autocomplete="current-password" required>' +
      '<div id="lg-msg"></div>' +
      '<button class="btn btn-primary" style="width:100%" type="submit">SIGN IN</button>' +
      '<p class="hint">Demo accounts: demo1@adds-demo.invalid ... demo5@adds-demo.invalid, password adds-demo-2026. ' +
      'New here? <a href="/account.html#register">Register</a>.</p></form></div>';
    document.body.append(m);
    m.querySelector('[data-x]').addEventListener('click', () => closeLogin(null));
    m.addEventListener('click', e => { if (e.target === m) closeLogin(null); });
    document.addEventListener('keydown', e => { if (e.key === 'Escape' && m.classList.contains('show')) closeLogin(null); });
    m.querySelector('form').addEventListener('submit', async e => {
      e.preventDefault();
      const r = await api('POST', '/api/auth/login', { email: m.querySelector('#lg-email').value.trim(), password: m.querySelector('#lg-pass').value });
      if (!r.ok) { showError(m.querySelector('#lg-msg'), r); return; }
      me = r.data;
      renderWho();
      m.querySelector('#lg-pass').value = '';
      closeLogin(me);
    });
  }
  function openLogin() {
    const m = document.getElementById('adds-login');
    m.querySelector('#lg-msg').innerHTML = '';
    m.classList.add('show');
    setTimeout(() => m.querySelector('#lg-email').focus(), 0);
    return new Promise(res => { loginResolve = res; });
  }
  function closeLogin(user) {
    document.getElementById('adds-login').classList.remove('show');
    if (loginResolve) { loginResolve(user); loginResolve = null; }
  }
  async function requireLogin() { return me || openLogin(); }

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
    params, errText, showError, chrome, setServerTime, requireLogin, openLogin, stationInput, code,
    get me() { return me; }, refreshMe };
})();
