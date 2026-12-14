// Тексты и дедупликация уведомлений — общие для приложения и расширения.
// Чистые функции (без chrome.*): доставку выполняет вызывающая сторона.

import * as F from './format.js';
import { HOUR, flareFlux, flareDedupCandidates, flareDedupKey } from './model.js';

export const EMPTY_SEEN = { flares: [], arrivals: {}, nowAt: 0, nightKey: '' };

const roundTo = (ms, min) => Math.round(ms / (min * 60000)) * min * 60000;

/** Новые уведомления и обновлённая память о показанном. */
export function buildNotifications(state, settings, seenStored) {
  const firstRun = !seenStored;
  // Копируем массивы/объекты: иначе при первом запуске push попал бы в общий EMPTY_SEEN
  // и испортил бы следующий первый запуск в этом же процессе.
  const seen = {
    ...EMPTY_SEEN,
    ...(seenStored || {}),
    flares: Array.isArray(seenStored?.flares) ? [...seenStored.flares] : [],
    arrivals: seenStored?.arrivals && typeof seenStored.arrivals === 'object' ? { ...seenStored.arrivals } : {},
  };
  const now = state.computedAt;
  const out = [];

  // Вспышки: ключ стабильный — класс и округлённый пик, а не ID (NOAA-ID меняется на DONKI-ID).
  const minFlux = flareFlux(settings.flareMinClass) || 1e-5;
  for (const e of state.events) {
    if (e.type !== 'flare' || e.flux < minFlux || now - e.peak > 24 * HOUR) continue;
    const key = e.dedupKey || flareDedupKey(e.peak, e.cls);
    const candidates = flareDedupCandidates(e.peak, e.cls);
    // В старом seen лежали ID событий (noaa:… или flrID). Учитываем их, чтобы после
    // обновления не пришло повторное уведомление о той же вспышке, и переносим в новый ключ.
    const legacy = e.id != null && seen.flares.includes(e.id);
    if (legacy || candidates.some((k) => seen.flares.includes(k))) {
      if (!seen.flares.includes(key)) seen.flares.push(key);
      continue;
    }
    seen.flares.push(key);
    if (settings.notifyFlares) {
      out.push({
        id: `flare:${key}`,
        title: `Вспышка ${e.cls} на Солнце`,
        message:
          `${F.dayTime(e.peak)} мск${e.source ? `, область ${e.source}` : ''}. ` +
          (e.farSide
            ? 'Вспышка у края диска: выброс, скорее всего, пройдёт мимо Земли.'
            : 'Если выброс пойдёт к Земле, сияние ориентировочно через 1–3 суток.'),
      });
    }
  }
  seen.flares = seen.flares.slice(-60);

  // Прилёты: ключ — сам выброс (отсортированные CME-ID), а не ID прогона ENLIL.
  for (const a of state.arrivals) {
    if (!a.arrival || a.arrivedAt || a.arrival < now - 6 * HOUR) continue;
    const key = a.dedupKey || a.key;
    // Старый seen хранил прилёты по a.key (run:… или cme:…) — проверяем и его
    // на время перехода, чтобы не показать повторно уже отправленный прилёт.
    const legacyKey = a.key !== key && seen.arrivals[a.key] != null ? a.key : null;
    const prev = seen.arrivals[key] ?? (legacyKey ? seen.arrivals[legacyKey] : null);
    if (prev && Math.abs(prev - a.arrival) < 3 * HOUR) {
      if (seen.arrivals[key] == null) seen.arrivals[key] = a.arrival;
      continue;
    }
    seen.arrivals[key] = a.arrival;
    if (!settings.notifyArrivals) continue;
    const ev = state.events.find((e) => e.prediction?.key === a.key);
    const w = ev?.watch?.find((x) => x.best) || ev?.watch?.[0];
    const kp = a.kpRange ? `, ожидается Kp ${a.kpRange[0]}–${a.kpRange[1]}` : '';
    const from = a.flares.length ? ` после вспышки ${a.flares.join(', ')}` : '';
    out.push({
      id: `arrival:${key}`,
      title: a.kind === 'hit' ? `Выброс${from} идёт к Земле` : `Выброс${from} заденет Землю краем`,
      message:
        `Прилёт около ${F.dayTime(roundTo(a.arrival, 15))} мск (±${a.errH} ч)${kp}.` +
        (w ? ` Смотреть ${F.nightLabel(w.start, w.end, now)}${w.best ? `, лучше ${F.range5(w.best.start, w.best.end)}` : ''}.` : ''),
    });
  }
  for (const k of Object.keys(seen.arrivals)) if (seen.arrivals[k] < now - 4 * 24 * HOUR) delete seen.arrivals[k];

  if (state.now.dark > 0 && state.now.chanceKnown !== false && state.now.chance >= 0.5 && now - seen.nowAt > 4 * HOUR) {
    seen.nowAt = now;
    if (settings.notifyNow) {
      out.push({
        id: 'now',
        title: 'Сияние: хорошие шансы прямо сейчас',
        message: `Kp ${F.num(state.now.kp)}${Number.isFinite(state.now.bz) ? `, Bz ${F.signed(state.now.bz)} нТл` : ''}. Смотрите на север, подальше от городских огней.`,
      });
    }
  }

  const tonight = state.nights.find((n) => n.end > now && n.start - now < 6 * HOUR && n.maxScore >= 0.5);
  if (tonight) {
    const key = F.nightShort(tonight.start);
    if (seen.nightKey !== key) {
      seen.nightKey = key;
      if (settings.notifyNight && tonight.start > now) {
        const clouds = Number.isFinite(tonight.cloudMean) ? `, облачность около ${Math.round(tonight.cloudMean / 10) * 10}%` : '';
        out.push({
          id: `night:${key}`,
          title: `Шанс увидеть сияние ${F.nightLabel(tonight.start, tonight.end, now)}: ${tonight.level.label}`,
          message: `Лучшее время ${F.range5(tonight.best.start, tonight.best.end)}, Kp до ${F.num(tonight.kpMax)}${clouds}.`,
        });
      }
    }
  }

  return { seen, out, firstRun };
}
