// Фоновая проверка данных: по таймеру и по кнопке «Обновить».

import { SOURCES, loadSource, groupOf } from './lib/sources.js';
import { computeState, levelOf } from './lib/model.js';
import { loadSettings, withDefaults, saveSettings } from './lib/settings.js';
import * as F from './lib/format.js';
import { isMuted } from './lib/mute.js';
import { MIN, refreshPlan, usableExtracts, locKeyOf, settingsKey } from './lib/policy.js';
import { buildNotifications } from './lib/notify.js';

// Отметка для lib/settings.js: запись настроек из фонового контекста идёт напрямую,
// а из popup и страницы настроек — через эту фоновую страницу, чтобы правки не терялись.
globalThis.__auroraBackground = true;

const ALARM = 'refresh';
let running = null;
let queued = null;

chrome.runtime.onInstalled.addListener(async () => {
  await schedule();
  refresh('install');
});

chrome.runtime.onStartup.addListener(async () => {
  await schedule();
  refresh('startup');
});

chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === ALARM) refresh('alarm');
});

chrome.storage.onChanged.addListener((changes, area) => {
  if (area !== 'local' || !changes.settings) return;
  const o = withDefaults(changes.settings.oldValue);
  const n = withDefaults(changes.settings.newValue);
  schedule();
  const moved = o.location.lat !== n.location.lat || o.location.lon !== n.location.lon;
  if (moved || o.useClouds !== n.useClouds || o.flareMinClass !== n.flareMinClass) {
    // Сразу пересчитать по уже загруженным данным, потом догрузить то, что зависит от места.
    recompute().finally(() => refresh('open', { again: true }));
  } else if (o.location.name !== n.location.name) {
    recompute();
  }
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg?.type === 'saveSettings') {
    saveSettings(msg.patch).then(
      (settings) => sendResponse({ ok: true, settings }),
      (e) => sendResponse({ ok: false, error: String(e?.message || e) }),
    );
    return true;
  }
  if (msg?.type !== 'refresh') return false;
  // Из popup — «open» (тяжёлые живые данные только по возрасту); ручной полный запуск — reason: 'manual'.
  const reason = typeof msg.reason === 'string' && msg.reason ? msg.reason : 'open';
  // Если сейчас идёт фоновая (лёгкая) проверка или другое обновление, запрос из popup
  // ставим в очередь, иначе open вернул бы чужой результат без тяжёлых wind/ovation.
  refresh(reason, { again: reason !== 'alarm' }).then(
    () => sendResponse({ ok: true }),
    (e) => sendResponse({ ok: false, error: String(e?.message || e) }),
  );
  return true;
});

chrome.notifications.onClicked.addListener((id) => {
  chrome.notifications.clear(id);
  if (chrome.action.openPopup) chrome.action.openPopup().catch(() => {});
});

async function schedule() {
  const s = await loadSettings();
  const cur = await chrome.alarms.get(ALARM);
  if (!cur || cur.periodInMinutes !== s.intervalMin) {
    await chrome.alarms.clear(ALARM);
    chrome.alarms.create(ALARM, { delayInMinutes: s.intervalMin, periodInMinutes: s.intervalMin });
  }
}

/**
 * again: настройки поменялись — если обновление уже идёт (со старым местом), запустить ещё одно после него.
 */
function refresh(reason, { again = false } = {}) {
  if (!running) {
    running = doRefresh(reason).finally(() => (running = null));
    return running;
  }
  if (!again) return running;
  if (!queued) {
    queued = running
      .catch(() => null)
      .then(() => {
        queued = null;
        return refresh(reason);
      });
  }
  return queued;
}

/** Мгновенный пересчёт без сети — после смены места или названия. */
async function recompute() {
  const settings = await loadSettings();
  const { extracts } = await chrome.storage.local.get('extracts');
  if (!extracts) return;
  const state = computeState({ now: Date.now(), settings, extracts: usableExtracts(extracts, settings) });
  state.settingsKey = settingsKey(settings);
  await chrome.storage.local.set({ state });
  await updateBadge(state);
}

async function doRefresh(reason) {
  const now = Date.now();
  const settings = await loadSettings();
  const stored = await chrome.storage.local.get(['extracts', 'seen', 'sources', 'busy']);
  // Фоновая проверка не мешает уже идущему обновлению с экрана.
  if (reason === 'alarm' && stored.busy && now - stored.busy.since < 2 * MIN) return null;

  const extracts = stored.extracts || {};
  const prevSources = stored.sources || {};
  await chrome.storage.local.set({ busy: { since: now, reason } });
  try {
    // Та же политика LIVE/SLOW/due, что и в приложении: в фоне качаем только лёгкие устаревшие источники.
    const { active, locKey, todo } = refreshPlan(settings, extracts, reason, now);
    const results = await Promise.allSettled(todo.map((s) => loadSource(s, now, settings, extracts[s.key])));

    const sources = {};
    for (const s of active) if (!todo.includes(s) && prevSources[s.key]) sources[s.key] = prevSources[s.key];
    todo.forEach((s, i) => {
      const r = results[i];
      const base = { group: s.group, label: s.label, at: now };
      if (r.status === 'fulfilled') {
        extracts[s.key] = { data: r.value, at: now, loc: s.perLocation ? locKey : null };
        sources[s.key] = { ...base, group: groupOf(s, r.value), ok: true };
      } else {
        // Старые данные для другого места не годятся.
        if (s.perLocation && extracts[s.key]?.loc !== locKey) delete extracts[s.key];
        sources[s.key] = {
          ...base,
          ok: false,
          error: r.reason?.message || String(r.reason),
          lastOk: extracts[s.key]?.at ?? null,
        };
      }
    });
    for (const s of SOURCES) if (s.enabled && !s.enabled(settings)) delete extracts[s.key];

    // Пока шла загрузка, выбрали другое место: данные сохраняем, а пересчёт сделает следующее обновление.
    const latest = await loadSettings();
    if (locKeyOf(latest) !== locKey) {
      await chrome.storage.local.set({ extracts });
      console.info(`обновление (${reason}): место сменилось во время загрузки, пересчёт — следующим обновлением`);
      return null;
    }

    const state = computeState({ now, settings, extracts: usableExtracts(extracts, settings) });
    state.settingsKey = settingsKey(settings);
    const failed = todo.filter((s, i) => results[i].status !== 'fulfilled');
    console.info(
      `обновление (${reason}): загружено ${todo.length - failed.length} из ${todo.length}` +
        (failed.length ? `; ошибки: ${failed.map((s) => `${s.key} — ${sources[s.key].error}`).join(', ')}` : ''),
    );
    await chrome.storage.local.set({ extracts, state, sources, lastRefresh: now });
    await updateBadge(state);
    await notifyAll(state, settings, stored.seen);
    return state;
  } finally {
    await chrome.storage.local.set({ busy: null });
  }
}

// ───────────── Значок на панели ─────────────

const BADGE = { none: '#4B5480', low: '#4B5480', medium: '#3E6FC2', good: '#1F9D6B', high: '#7C4DDB' };

async function updateBadge(state) {
  const kp = state.now.kp;
  const tonight = state.nights[0];
  const level = (state.now.dark > 0 ? state.now.level : tonight?.level || state.now.level) || levelOf(0);
  await chrome.action.setBadgeText({ text: Number.isFinite(kp) ? String(Math.round(kp)) : '' });
  await chrome.action.setBadgeBackgroundColor({ color: BADGE[level?.key] || BADGE.none });
  if (chrome.action.setBadgeTextColor) await chrome.action.setBadgeTextColor({ color: '#FFFFFF' }).catch(() => {});

  const parts = [`Сияние: ${state.location.name}`];
  if (Number.isFinite(kp)) parts.push(`Kp сейчас ${F.num(kp)}, шанс ${(state.now.level || level).label}`);
  if (tonight?.best) parts.push(`Лучшее время ${F.nightLabel(tonight.start, tonight.end, state.computedAt)}: ${F.range5(tonight.best.start, tonight.best.end)}`);
  await chrome.action.setTitle({ title: parts.join('\n') });
}

// ───────────── Уведомления ─────────────

async function notifyAll(state, settings, seenStored) {
  const { seen, out, firstRun } = buildNotifications(state, settings, seenStored);
  await chrome.storage.local.set({ seen });
  if (firstRun) return; // при первой установке не засыпаем уведомлениями о старых событиях
  // Пауза: события отмечены как увиденные, но не показываются — после паузы не будет лавины старых.
  if (isMuted(settings, state.computedAt)) return;
  for (const n of out) {
    chrome.notifications.create(n.id, {
      type: 'basic',
      iconUrl: 'icons/icon128.png',
      title: n.title,
      message: n.message,
      priority: 1,
    });
  }
}
