// Общая политика обновления источников для приложения и расширения.
// Простые функции без chrome.* — их можно проверять в Node.

import { SOURCES } from './sources.js';

export const MIN = 60000;

// Солнечный ветер и овал сияния весят несколько мегабайт, поэтому в фоне их не качаем:
// они нужны только для блока «Обстановка сейчас», когда экран открыт.
export const LIVE = new Set(['wind', 'ovation']);
// Тяжёлые «живые» источники обновляем только при открытом экране или вручную.
const LIVE_REASONS = new Set(['open', 'manual', 'settings']);
// Каталог NASA и облачность меняются медленно — хватит раз в час.
export const SLOW = { donkiFlr: 55, cmes: 55, ips: 55, clouds: 55 };
export const QUICK = 4;

export const locKeyOf = (s) => `${s.location.lat.toFixed(3)},${s.location.lon.toFixed(3)}`;
export const settingsKey = (s) =>
  [s.location.lat.toFixed(3), s.location.lon.toFixed(3), s.useClouds, s.flareMinClass].join('|');

const sourcesFor = (settings) => SOURCES.filter((s) => !s.enabled || s.enabled(settings));

/** Данные, которые годятся для этих настроек: облачность и овал — только для того же места. */
export function usableExtracts(extracts, settings) {
  const key = locKeyOf(settings);
  const out = {};
  for (const s of SOURCES) {
    const e = extracts?.[s.key];
    if (!e || (s.enabled && !s.enabled(settings)) || (s.perLocation && e.loc !== key)) continue;
    out[s.key] = e;
  }
  return out;
}

export function due(src, reason, ex, now) {
  if (reason === 'manual' || reason === 'settings') return true;
  const age = ex?.at ? (now - ex.at) / MIN : Infinity;
  if (LIVE.has(src.key)) return LIVE_REASONS.has(reason) && age > QUICK;
  if (SLOW[src.key]) return age > SLOW[src.key];
  return reason === 'alarm' ? age > 2 : age > QUICK;
}

/**
 * Какие источники пора обновить в этом запуске.
 * reason: 'manual' и 'settings' — всё; 'open' — экран открыт (живые + устаревшее);
 * 'alarm', 'startup', 'install' — только лёгкие источники.
 */
export function refreshPlan(settings, extracts, reason, now) {
  const active = sourcesFor(settings);
  const locKey = locKeyOf(settings);
  const todo = active.filter((s) => {
    const ex = extracts[s.key];
    // Данные для другого места — загрузить заново (тяжёлый овал в фоне не качаем и тогда).
    const moved = s.perLocation && ex && ex.loc !== locKey;
    if (moved && !(LIVE.has(s.key) && !LIVE_REASONS.has(reason))) return true;
    return due(s, reason, ex, now);
  });
  return { active, locKey, todo };
}

/** Устарели ли «живые» данные (ветер/овал) для показа блока «сейчас». */
export function liveStale(extracts, sources, now, maxMin = 10) {
  return [...LIVE].some((k) => {
    // Попытка загрузки (даже неудачная) отмечена в sources — не долбим сервер каждый тик.
    const last = Math.max(extracts?.[k]?.at || 0, sources?.[k]?.at || 0);
    return now - last > maxMin * MIN;
  });
}
