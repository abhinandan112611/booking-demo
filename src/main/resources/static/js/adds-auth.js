/* ADDS login/register form rules (Step 13b). Loaded by login.html and register.html after adds.js.
   The rules copy the server's rules in booking.railway.AuthService EXACTLY (AuthFormRulesParityTest compares
   the patterns and limits below with the Java source). The server stays authoritative: it checks everything
   again, and its 400/409 answers are shown next to the matching field. */
'use strict';

const ADDS_AUTH = (() => {
  // Same pattern text as AuthService.EMAIL / NAME / MOBILE.
  const EMAIL = /^[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,180}\.[A-Za-z]{2,24}$/;
  const NAME = /^[A-Za-z]+( [A-Za-z]+)*$/;
  const MOBILE = /^[0-9]{10}$/;
  const NAME_MAX = 60;
  const EMAIL_MAX = 254;
  const PASSWORD_MIN = 8;
  const PASSWORD_MAX_BYTES = 72;

  // Java String.trim(): removes characters up to U+0020 at both ends (not other Unicode spaces).
  function javaTrim(s) { return String(s ?? '').replace(/^[\x00-\x20]+|[\x00-\x20]+$/g, ''); }
  // Java String.isBlank(): only Character.isWhitespace characters (no-break spaces do not count).
  const JAVA_WS = /^[\t\n\u000B\f\r\u001C-\u001F \u1680\u2000-\u2006\u2008-\u200A\u2028\u2029\u205F\u3000]*$/;
  function javaBlank(s) { return JAVA_WS.test(String(s ?? '')); }
  function utf8Bytes(s) { return new TextEncoder().encode(String(s ?? '')).length; }

  /* Register checks, in the server's order. Each returns '' when valid, else the message shown under the field. */
  function checkName(v) {
    const n = javaTrim(v);
    if (n === '') return 'Enter your full name.';
    if (n.length > NAME_MAX) return 'Name: at most 60 characters.';
    if (!NAME.test(n)) return 'Name: letters A-Z only, with single spaces between words (no digits, dots or hyphens).';
    return '';
  }
  function checkEmail(v) {
    const e = javaTrim(v).toLowerCase();
    if (e === '') return 'Enter your email address.';
    if (e.length > EMAIL_MAX) return 'Email: at most 254 characters.';
    if (!EMAIL.test(e)) return 'Enter an email like name@example.com.';
    return '';
  }
  function checkMobile(v) {
    if (javaBlank(v)) return '';
    if (!MOBILE.test(javaTrim(v))) return 'Mobile: exactly 10 digits (0-9), no spaces, no +91; or leave it empty.';
    return '';
  }
  function checkPassword(v) {
    const p = String(v ?? '');
    if (p === '') return 'Enter a password.';
    if (p.length < PASSWORD_MIN) return 'Password: at least 8 characters (now ' + p.length + ').';
    if (utf8Bytes(p) > PASSWORD_MAX_BYTES) return 'Password: too long (more than 72 bytes; letters outside A-Z count as 2 to 4).';
    return '';
  }
  /* Login checks: only "given" and email format; the server answers every wrong login with one 401. */
  function checkLoginEmail(v) {
    const e = javaTrim(v);
    if (e === '') return 'Enter your email address.';
    if (e.length > EMAIL_MAX || !EMAIL.test(e)) return 'Enter an email like name@example.com.';
    return '';
  }
  function checkLoginPassword(v) { return String(v ?? '') === '' ? 'Enter your password.' : ''; }

  /* The value sent to the API, prepared like the server would. */
  function registerBody(name, email, mobile, password) {
    return { name: javaTrim(name), email: javaTrim(email), mobile: javaBlank(mobile) ? null : javaTrim(mobile), password: String(password ?? '') };
  }

  /* Inline field errors: <p class="field-err" id="<input id>-err" role="alert"> under each input. */
  function setError(input, msg, html) {
    const el = document.getElementById(input.id + '-err');
    if (html) el.innerHTML = html; else el.textContent = msg || '';
    input.setAttribute('aria-invalid', msg || html ? 'true' : 'false');
    input.classList.toggle('in-bad', !!(msg || html));
  }
  /* Wires blur/input validation for one field; returns a function that validates it now. */
  function bind(input, check) {
    let touched = false;
    const run = () => { const m = check(input.value); setError(input, m); return m === ''; };
    input.addEventListener('input', () => {
      touched = true;
      if (input.getAttribute('aria-invalid') === 'true') run();   // clear the error as soon as it is fixed
    });
    input.addEventListener('blur', () => { if (touched || input.value !== '') run(); });
    return run;
  }
  /* Show/hide toggle for a password input. */
  function passwordToggle(button, input) {
    button.addEventListener('click', () => {
      const show = input.type === 'password';
      input.type = show ? 'text' : 'password';
      button.textContent = show ? 'Hide' : 'Show';
      button.setAttribute('aria-pressed', show ? 'true' : 'false');
      button.setAttribute('aria-label', show ? 'Hide password' : 'Show password');
      input.focus();
    });
  }

  /* ---- Login protection answers (LoginProtectionService). The server decides; the page only explains. ---- */

  /* "45 seconds", "4 min 05 s", "23 h 59 min". */
  function waitText(sec) {
    const s = Math.max(0, Math.ceil(Number(sec) || 0));
    if (s < 60) return s + (s === 1 ? ' second' : ' seconds');
    if (s < 3600) return Math.floor(s / 60) + ' min ' + String(s % 60).padStart(2, '0') + ' s';
    return Math.floor(s / 3600) + ' h ' + String(Math.floor(s % 3600 / 60)).padStart(2, '0') + ' min';
  }
  /* The wait of an answer: body retry_after_seconds first, then the Retry-After header. */
  function retryOf(r) {
    const b = r && r.data ? Number(r.data.retry_after_seconds) : 0;
    return b > 0 ? b : (r && r.retryAfter) || null;
  }
  /* Text for each code; {wait} is replaced by the live countdown. Never says whether an email is registered. */
  const PROTECTION_TEXT = {
    INVALID_CREDENTIALS: 'Email or password is incorrect.',
    TOO_SOON: 'Please wait {wait} before trying again.',
    ACCOUNT_LOCKED: 'Too many failed attempts. Sign-in for this email is locked. Try again in {wait}.',
    IP_BLOCKED: 'Requests from your network address are blocked. Try again in {wait}.',
    IP_BLOCKED_NO_EXPIRY: 'Requests from your network address have been blocked by an administrator.',
    RATE_LIMITED: 'Too many requests from your network address. Please wait {wait}.',
    CAPTCHA_REQUIRED: 'Please type the characters from the picture, then sign in again.',
    CAPTCHA_INVALID: 'The characters did not match, or the picture had expired. Please try the new picture.'
  };
  /* Shows the text for an answer in el (class err, or notice for waits) with a live countdown. Returns a
     controller {active(), seconds(), stop()}; done() runs when the wait is over. */
  function showProtection(el, r, done) {
    const code = (r.data && (r.data.code || r.data.error)) || '';
    let left = retryOf(r);
    let tpl = PROTECTION_TEXT[code] || null;
    if (code === 'IP_BLOCKED' && !left) tpl = PROTECTION_TEXT.IP_BLOCKED_NO_EXPIRY;
    if (r.status === 401) tpl = PROTECTION_TEXT.INVALID_CREDENTIALS + (left ? ' You can try again in {wait}.' : '');
    if (!tpl) { el.innerHTML = '<div class="err">' + ADDS.esc(ADDS.errText(r)) + '</div>'; return { active: () => false, seconds: () => 0, stop() {} }; }
    const box = left && code !== 'ACCOUNT_LOCKED' && code !== 'IP_BLOCKED' && r.status !== 401 ? 'notice' : 'err';
    let timer = null;
    const render = () => {
      el.innerHTML = '<div class="' + box + '" data-code="' + ADDS.esc(code) + '">' +
        ADDS.esc(tpl).replace('{wait}', '<span class="timer" id="wait-left">' + ADDS.esc(waitText(left)) + '</span>') + '</div>';
    };
    render();
    if (left) {
      const until = Date.now() + left * 1000;
      timer = setInterval(() => {
        left = Math.ceil((until - Date.now()) / 1000);
        if (left <= 0) {
          clearInterval(timer);
          timer = null;
          left = 0;
          el.innerHTML = '<div class="okbox">You can try again now.</div>';
          if (done) done();
          return;
        }
        const w = el.querySelector('#wait-left');
        if (w) w.textContent = waitText(left); else render();
      }, 1000);
    }
    return { active: () => timer !== null, seconds: () => left, stop() { if (timer) clearInterval(timer); timer = null; } };
  }

  return { EMAIL, NAME, MOBILE, NAME_MAX, EMAIL_MAX, PASSWORD_MIN, PASSWORD_MAX_BYTES, javaTrim, javaBlank, utf8Bytes,
    checkName, checkEmail, checkMobile, checkPassword, checkLoginEmail, checkLoginPassword, registerBody,
    setError, bind, passwordToggle, waitText, retryOf, showProtection, PROTECTION_TEXT };
})();
