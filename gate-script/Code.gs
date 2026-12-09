/**
 * eyespeak: промокоды, токены устройств и выдача списка серверов.
 *
 * Настройка (один раз, в браузере):
 * 1. script.google.com → «Создать проект» → вставь весь этот файл.
 * 2. Настройки проекта → «Свойства скрипта» → добавь GH_TOKEN = classic-токен GitHub с галочкой «gist».
 * 3. В этом же гисте (e16553…) должен лежать файл codes.txt с промокодами, по одному в строке.
 * 4. «Развернуть» → «Новое развёртывание» → «Веб-приложение», «Выполнять от имени: Я», «Доступ: Все».
 *    При обновлении кода потом: «Управление развёртываниями» → карандаш → «Новая версия», URL не меняется.
 */

const MAIN_GIST_ID = 'e16553d5c5c959f256cc9423d603e837';
const MAIN_FILE = 'sub.txt';
const CODES_GIST_ID = 'e16553d5c5c959f256cc9423d603e837';
const CODES_FILE = 'codes.txt';
const BACKUP_URLS = [
  'https://raw.githubusercontent.com/PizdukMod/PizdukVPN/refs/heads/main/sub',
  'https://raw.githubusercontent.com/s0ulcoil/HavenVPN/refs/heads/main/Haven',
  'https://raw.githubusercontent.com/ALIILAPRO/v2rayNG-Config/main/server.txt',
  'https://raw.githubusercontent.com/ermaozi/get_subscribe/main/subscribe/v2ray.txt'
];
const TOKENS_KEY = 'TOKENS';

function doGet(e) {
  const p = (e && e.parameter) || {};
  if (p.action === 'sources') return sources(p.token);
  return checkCode(p.code);
}

/** Проверка промокода: при успехе сжигаем код и выдаём токен устройства. */
function checkCode(raw) {
  const code = String(raw || '').trim().toUpperCase();
  if (!code) return json({ ok: false });

  const lock = LockService.getScriptLock();
  lock.waitLock(25000);
  try {
    const headers = ghHeaders();
    if (!headers) return json({ ok: false, error: 'no token' });
    const api = 'https://api.github.com/gists/' + CODES_GIST_ID;

    const gistResp = UrlFetchApp.fetch(api, { headers: headers, muteHttpExceptions: true });
    if (gistResp.getResponseCode() !== 200) return json({ ok: false, error: 'gist read' });
    const file = JSON.parse(gistResp.getContentText()).files[CODES_FILE];
    if (!file) return json({ ok: false, error: 'no codes file' });

    const lines = file.content.split('\n');
    const idx = lines.findIndex(function (l) { return l.trim().toUpperCase() === code; });
    if (idx < 0) return json({ ok: false });

    // код найден: сжигаем его
    lines.splice(idx, 1);
    const payload = { files: {} };
    payload.files[CODES_FILE] = { content: lines.join('\n') };
    const patch = UrlFetchApp.fetch(api, {
      method: 'patch',
      headers: headers,
      contentType: 'application/json',
      payload: JSON.stringify(payload),
      muteHttpExceptions: true
    });
    if (patch.getResponseCode() !== 200) return json({ ok: false, error: 'gist write' });

    // выдаём токен устройства: по нему потом отдаём список серверов
    const token = Utilities.getUuid();
    const tokens = readTokens();
    tokens.push(token);
    PropertiesService.getScriptProperties().setProperty(TOKENS_KEY, JSON.stringify(tokens));
    return json({ ok: true, token: token });
  } catch (err) {
    return json({ ok: false, error: String(err) });
  } finally {
    lock.releaseLock();
  }
}

/** Список серверов: только для устройств с токеном. */
function sources(token) {
  if (!token || readTokens().indexOf(token) < 0) return json({ ok: false });
  try {
    const main = fetchMain();
    const backup = BACKUP_URLS.map(function (u) {
      try {
        const r = UrlFetchApp.fetch(u, { muteHttpExceptions: true });
        return r.getResponseCode() === 200 ? r.getContentText() : '';
      } catch (err) {
        return '';
      }
    });
    return json({ ok: true, main: main, backup: backup });
  } catch (err) {
    return json({ ok: false, error: String(err) });
  }
}

function fetchMain() {
  const headers = ghHeaders();
  if (!headers) return '';
  const resp = UrlFetchApp.fetch('https://api.github.com/gists/' + MAIN_GIST_ID, {
    headers: headers, muteHttpExceptions: true
  });
  if (resp.getResponseCode() !== 200) return '';
  const file = JSON.parse(resp.getContentText()).files[MAIN_FILE];
  if (!file) return '';
  if (!file.truncated) return file.content;
  // большой файл: API отдаёт обрезанным, берём целиком по raw_url
  return UrlFetchApp.fetch(file.raw_url, { headers: headers, muteHttpExceptions: true }).getContentText();
}

function readTokens() {
  return JSON.parse(PropertiesService.getScriptProperties().getProperty(TOKENS_KEY) || '[]');
}

function ghHeaders() {
  const token = PropertiesService.getScriptProperties().getProperty('GH_TOKEN');
  if (!token) return null;
  return {
    Authorization: 'token ' + token,
    Accept: 'application/vnd.github+json',
    'User-Agent': 'eyespeak-gate'
  };
}

function json(obj) {
  return ContentService.createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
