import { DEFAULT_PLACE, normalizePlaces } from './places.js';

export const DEFAULTS = {
  intervalMin: 15,
  // Выбранное место. Хранится для расчёта, а сам список — в places.
  location: { name: DEFAULT_PLACE.name, lat: DEFAULT_PLACE.lat, lon: DEFAULT_PLACE.lon },
  places: [{ ...DEFAULT_PLACE }],
  placeId: DEFAULT_PLACE.id,
  flareMinClass: 'M1',
  useClouds: true,
  notifyFlares: true,
  notifyArrivals: true,
  notifyNow: true,
  notifyNight: true,
  notifyPausedUntil: null, // null — включены, число — выключены до этого времени, 'forever' — совсем
};

export const INTERVALS = [10, 15, 30, 60, 180];

export function withDefaults(saved) {
  const s = { ...DEFAULTS, ...(saved || {}) };
  const { places, placeId } = normalizePlaces(saved);
  s.places = places;
  s.placeId = placeId;
  const p = places.find((x) => x.id === placeId);
  s.location = { name: p.name, lat: p.lat, lon: p.lon };
  if (!INTERVALS.includes(Number(s.intervalMin))) s.intervalMin = DEFAULTS.intervalMin;
  if (s.notifyPausedUntil !== 'forever' && typeof s.notifyPausedUntil !== 'number') s.notifyPausedUntil = null;
  return s;
}

export async function loadSettings() {
  const { settings } = await chrome.storage.local.get('settings');
  return withDefaults(settings);
}

let pendingSave = Promise.resolve();

const usesBackground = () =>
  globalThis.__auroraBackground !== true &&
  typeof chrome !== 'undefined' &&
  !!chrome.runtime &&
  typeof chrome.runtime.sendMessage === 'function' &&
  typeof chrome.runtime.id === 'string';

/** Запись настроек в этом контексте: вызовы выполняются строго по очереди, чтобы не терять правки. */
function applySettings(patch) {
  const run = async () => {
    const current = await loadSettings();
    const delta = typeof patch === 'function' ? patch(current) : patch;
    const next = withDefaults({ ...current, ...(delta || {}) });
    await chrome.storage.local.set({ settings: next });
    return next;
  };
  const p = pendingSave.then(run, run);
  pendingSave = p.then(
    () => null,
    () => null,
  );
  return p;
}

/**
 * Сохраняет изменения. Место выбирается через placeId и places, settings.location пересчитывается само.
 * Принимает объект-патч или функцию(current) → патч.
 */
export async function saveSettings(patch) {
  // В расширении пишем через фоновую страницу: она одна, поэтому правки из popup, страницы
  // настроек и экрана не перетирают друг друга. В Android-приложении и внутри фона — локально.
  if (typeof patch !== 'function' && usesBackground()) {
    try {
      const res = await chrome.runtime.sendMessage({ type: 'saveSettings', patch });
      if (res?.ok) return res.settings;
    } catch (e) {
      // Фоновая страница недоступна — сохраняем сами.
    }
  }
  return applySettings(patch);
}
