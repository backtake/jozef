'use strict';

const $ = (id) => document.getElementById(id);
const LOGIN_ERRORS = {
  cancelled: 'Logowanie przerwane. Możesz spróbować jeszcze raz.',
  expired: 'Logowanie trwało zbyt długo. Spróbuj jeszcze raz.',
  denied: 'To konto Google nie ma dostępu do tego Jozefa.',
  setup: 'Logowanie Google nie jest jeszcze skonfigurowane.',
  failed: 'Google nie potwierdził logowania. Spróbuj jeszcze raz.',
};

let me = null;
let busy = false;
let recognition = null;
let pollTimer = null;

// ─── Server ────────────────────────────────────────────────

class ApiError extends Error {
  constructor(status, message) { super(message); this.status = status; }
}

async function api(path, body) {
  let response;
  try {
    response = await fetch(path, body === undefined ? {} : {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0, 'Brak połączenia.');
  }
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new ApiError(response.status, data.error || 'Coś poszło nie tak.');
  return data;
}

// ─── Conversation ──────────────────────────────────────────

function addMessage(role, text) {
  $('welcome').hidden = true;
  const el = document.createElement('div');
  el.className = 'msg ' + role;
  el.textContent = text;
  $('messages').append(el);
  scrollDown();
}

function scrollDown() {
  $('chat').scrollTop = $('chat').scrollHeight;
}

function addChoices(confirmId) {
  removeChoices();
  if (!confirmId) return;
  const box = document.createElement('div');
  box.className = 'choices';
  for (const [label, yes] of [['Tak', true], ['Nie', false]]) {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = label;
    if (yes) button.className = 'yes';
    button.addEventListener('click', () => exchange('/api/confirm', { confirmId, yes }, label, false));
    box.append(button);
  }
  $('messages').append(box);
  scrollDown();
}

function removeChoices() {
  document.querySelectorAll('.choices').forEach((el) => el.remove());
}

function setBusy(value) {
  busy = value;
  document.body.classList.toggle('thinking', value);
  $('send').disabled = value;
  $('status').textContent = value ? 'Myślę…' : '';
  document.querySelector('.typing')?.remove();
  if (value) {
    const el = document.createElement('div');
    el.className = 'typing';
    el.append(document.createElement('i'), document.createElement('i'), document.createElement('i'));
    $('messages').append(el);
    scrollDown();
  }
}

/** Sends one message or button answer and shows the reply. */
async function exchange(path, body, shown, spoken) {
  if (busy) return;
  clearTimeout(pollTimer);
  stopSpeaking();
  removeChoices();
  addMessage('user', shown);
  setBusy(true);
  try {
    const reply = await api(path, body);
    setBusy(false);
    addMessage('assistant', reply.text);
    addChoices(reply.confirmId);
    if (spoken || $('speak').checked) speak(reply.text);
  } catch (e) {
    setBusy(false);
    if (e.status === 401) return start();
    if (e.status === 0) {
      // The phone lost the connection, but Jozef may have got the message and be working on it.
      // Never resend: that could do something twice. Show what the server knows instead.
      return loadHistory().catch(showOffline);
    }
    addMessage('error', e.message);
    if (e.status === 409) pollTimer = setTimeout(() => loadHistory().catch(showOffline), 3000);
  }
}

async function loadHistory() {
  const history = await api('/api/history');
  $('offline').hidden = true;
  $('messages').replaceChildren();
  for (const turn of history.turns) addMessage(turn.role === 'user' ? 'user' : 'assistant', turn.text);
  $('welcome').hidden = history.turns.length > 0 || history.busy;
  setBusy(history.busy);
  addChoices(history.confirmId);
  clearTimeout(pollTimer);
  if (history.busy) pollTimer = setTimeout(() => loadHistory().catch(showOffline), 2000);
}

function showOffline(e) {
  if (e && e.status === 401) return start();
  setBusy(false);
  $('offline').hidden = false;
}

function sendTyped(text, spoken) {
  const message = text.trim();
  if (!message || busy) return;
  $('input').value = '';
  fitInput();
  exchange('/api/chat', { message }, message, spoken);
}

// ─── Voice (the phone's own speech recognition and voice) ──

function stopSpeaking() {
  if ('speechSynthesis' in window) speechSynthesis.cancel();
}

function speak(text) {
  if (!('speechSynthesis' in window)) return;
  const utterance = new SpeechSynthesisUtterance(text);
  utterance.lang = 'pl-PL';
  const voice = speechSynthesis.getVoices().find((v) => v.lang.replace('_', '-').startsWith('pl'));
  if (voice) utterance.voice = voice;
  speechSynthesis.speak(utterance);
}

function setUpVoice() {
  const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition;
  if (!Recognition || !window.isSecureContext) return;
  $('mic').hidden = false;
  $('mic').addEventListener('click', () => {
    if (recognition) return recognition.stop();
    if (busy) return;
    stopSpeaking();
    // iPhone only lets a page speak later if it spoke during a tap.
    if ('speechSynthesis' in window) speechSynthesis.speak(new SpeechSynthesisUtterance(''));
    let heard = '';
    let problem = '';
    recognition = new Recognition();
    recognition.lang = 'pl-PL';
    recognition.interimResults = true;
    recognition.onresult = (event) => {
      heard = Array.from(event.results, (r) => r[0].transcript).join('');
      $('input').value = heard;
      fitInput();
    };
    recognition.onerror = (event) => {
      problem = event.error === 'not-allowed' || event.error === 'service-not-allowed'
        ? 'Zezwól na mikrofon w ustawieniach przeglądarki'
        : event.error === 'no-speech' ? 'Nic nie usłyszałem' : 'Rozpoznawanie mowy nie działa';
    };
    recognition.onend = () => {
      recognition = null;
      document.body.classList.remove('listening');
      $('mic').setAttribute('aria-label', 'Mów');
      $('status').textContent = problem;
      if (!problem) sendTyped(heard, true);
    };
    try {
      recognition.start();
      document.body.classList.add('listening');
      $('mic').setAttribute('aria-label', 'Zakończ mówienie');
      $('status').textContent = 'Słucham…';
    } catch {
      recognition = null;
      $('status').textContent = 'Rozpoznawanie mowy nie działa';
    }
  });
}

// ─── Screens ───────────────────────────────────────────────

function showLogin() {
  $('app').hidden = true;
  $('login').hidden = false;
  $('google').hidden = !me.googleAvailable;
  $('google-why').hidden = !me.googleAvailable;
  $('google-missing').hidden = me.googleAvailable;
  $('demo').hidden = !me.demoAvailable;
  const error = new URLSearchParams(location.search).get('error');
  if (error) {
    $('login-error').textContent = LOGIN_ERRORS[error] || LOGIN_ERRORS.failed;
    $('login-error').hidden = false;
    history.replaceState(null, '', '/');
  }
}

async function showApp() {
  $('login').hidden = true;
  $('app').hidden = false;
  const error = new URLSearchParams(location.search).get('error');
  if (error) history.replaceState(null, '', '/');

  const hour = new Date().getHours();
  const hello = hour >= 5 && hour < 18 ? 'Dzień dobry' : 'Dobry wieczór';
  $('greeting').textContent = hello + '.';
  $('account').textContent = me.demo ? 'Tryb próbny' : me.email;
  $('connections').replaceChildren(...[['Kalendarz', me.calendar], ['Gmail', me.gmail]].map(([name, on]) => {
    const li = document.createElement('li');
    li.textContent = name + ': ' + (on ? 'połączony' : 'niepołączony');
    return li;
  }));
  $('connect').hidden = !me.googleAvailable || (me.calendar && me.gmail);

  const ideas = [];
  if (me.calendar) ideas.push('Co mam dziś w kalendarzu?');
  if (me.gmail) ideas.push('Pokaż ostatnie maile');
  ideas.push('Zapamiętaj, że w piątek odbieram paczkę', 'Wymyśl szybką kolację z makaronem');
  if (!me.calendar) ideas.push('Co potrafisz?');
  $('suggestions').replaceChildren(...ideas.map((idea) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = idea;
    button.addEventListener('click', () => sendTyped(idea, false));
    return button;
  }));
  await loadHistory();
  if (error) addMessage('error', LOGIN_ERRORS[error] || LOGIN_ERRORS.failed);
}

async function start() {
  try {
    me = await api('/api/me');
    $('offline').hidden = true;
    if (me.signedIn) await showApp(); else showLogin();
  } catch (e) {
    showOffline(e.status === 401 ? null : e);
  }
}

function fitInput() {
  const input = $('input');
  input.style.height = 'auto';
  input.style.height = input.scrollHeight + 'px';
}

function toggleMenu(open) {
  $('menu').hidden = !open;
  $('menu-button').setAttribute('aria-expanded', String(open));
}

// ─── Wiring ────────────────────────────────────────────────

$('composer').addEventListener('submit', (event) => {
  event.preventDefault();
  sendTyped($('input').value, false);
});
$('input').addEventListener('input', fitInput);
$('input').addEventListener('keydown', (event) => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    sendTyped($('input').value, false);
  }
});
$('menu-button').addEventListener('click', () => toggleMenu($('menu').hidden));
document.addEventListener('click', (event) => {
  if (!$('menu').contains(event.target) && !$('menu-button').contains(event.target)) toggleMenu(false);
});
document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape') toggleMenu(false);
});
$('reset').addEventListener('click', async () => {
  toggleMenu(false);
  stopSpeaking();
  try {
    await api('/api/reset', {});
    await loadHistory();
  } catch (e) {
    if (e.status === 0 || e.status === 401) showOffline(e); else addMessage('error', e.message);
  }
});
$('logout').addEventListener('click', async () => {
  toggleMenu(false);
  stopSpeaking();
  try {
    await api('/api/logout', {});
    $('messages').replaceChildren();
    await start();
  } catch (e) {
    showOffline(e);
  }
});
$('demo').addEventListener('click', async () => {
  try {
    await api('/api/demo', {});
    await start();
  } catch (e) {
    $('login-error').textContent = e.message;
    $('login-error').hidden = false;
  }
});
$('retry').addEventListener('click', start);

try { $('speak').checked = localStorage.getItem('speak') === '1'; } catch { /* private mode */ }
$('speak').addEventListener('change', () => {
  if (!$('speak').checked) stopSpeaking();
  try { localStorage.setItem('speak', $('speak').checked ? '1' : '0'); } catch { /* private mode */ }
});
document.addEventListener('visibilitychange', () => {
  // Back in the app: an answer may have arrived, or another device may have continued the conversation.
  if (!document.hidden && me?.signedIn && !busy && !recognition) loadHistory().catch(showOffline);
});

setUpVoice();
start();
if ('serviceWorker' in navigator) navigator.serviceWorker.register('/sw.js').catch(() => {});
