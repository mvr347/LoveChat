# LoveChat — заметки для Claude

- **`DatabaseManager.close()`: дренаж очереди раньше флага.** `notReady()` читает `isShuttingDown`; флаг до `awaitTermination` молча
  отбрасывал все записи из очереди при каждом рестарте. Порядок: `shutdown` -> `awaitTermination` -> `flushMessageCounts` -> флаг ->
  закрытие соединения. Сброс счётчиков делать только если очередь реально опустела.
- Ветка по умолчанию — `master`. Тесты БД: sqlite-jdbc подключён с областью `test`.
