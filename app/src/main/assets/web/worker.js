// Фоновая проверка: приложение открывает эту страницу в невидимом WebView по расписанию.
const B = window.AuroraBridge;
let finished = false;

function finish(ok, error) {
  // Общий флаг с классическим обработчиком из worker.html: workerDone вызывается ровно один раз.
  if (typeof window.__auroraWorkerDone === 'function') {
    window.__auroraWorkerDone(ok, error);
    return;
  }
  if (finished) return;
  finished = true;
  if (!ok) console.error('фоновая проверка', error);
  try {
    B.workerDone(ok);
  } catch (e) {
    console.error('workerDone', e);
  }
}

// Необработанная ошибка или отклонённый промис до workerDone не должны оставлять
// фоновую задачу ждать таймаут — сразу сообщаем Java-стороне о неудаче.
window.addEventListener('error', (e) => finish(false, e.error || e.message));
window.addEventListener('unhandledrejection', (e) => finish(false, e.reason));

// Модули подключаем динамически: так ошибка их загрузки тоже приведёт к workerDone(false),
// а не оставит Java-задачу ждать таймаут.
import('./refresh.js')
  .then(({ refresh }) => refresh('alarm'))
  .then(
    () => finish(true),
    (e) => finish(false, e),
  );
