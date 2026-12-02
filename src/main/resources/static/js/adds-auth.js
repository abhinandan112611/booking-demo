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

  return { EMAIL, NAME, MOBILE, NAME_MAX, EMAIL_MAX, PASSWORD_MIN, PASSWORD_MAX_BYTES, javaTrim, javaBlank, utf8Bytes,
    checkName, checkEmail, checkMobile, checkPassword, checkLoginEmail, checkLoginPassword, registerBody,
    setError, bind, passwordToggle };
})();
