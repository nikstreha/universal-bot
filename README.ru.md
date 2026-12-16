# storage

**Русский** | [English](README.md)

Приватный self-hosted сервер для фото, видео и файлов с Android-приложением. Вход подтверждается в Telegram, доступ выдаёт администратор. У каждого пользователя своя изолированная галерея.

Из приложения можно копировать файлы на сервер или переносить их с телефона. При переносе приложение проверяет серверные копии по SHA-256 перед удалением оригиналов. На сервере фото с одинаковыми байтами в одной галерее обновляют существующую карточку. Бот также расшифровывает голосовые и аудиосообщения через Whisper.

## Архитектура

- **API** (`api`) — FastAPI HTTP API (`/api/v1`): вход, загрузка частями, потоковая отдача с byte ranges, каталог галереи и корзина. Слушает `127.0.0.1:7000`, наружу публикуется через Nginx.
- **Telegram-бот** (`bot`) — подтверждение входа, управление whitelist/заявками на доступ и приём аудио на транскрибацию (polling или webhook).
- **Worker** (`worker`) — сборка загрузок, генерация миниатюр фото/видео (Pillow + `pillow-heif` + `ffmpeg`), проверка целостности, очистка корзины и транскрибация через `faster-whisper` (GPU или CPU).
- **SQLite + Garage (S3)** — SQLite (WAL) хранит метаданные, сессии, права и очереди задач; Garage хранит оригиналы и временные части загрузок в раздельных bucket.
- **Хранение миниатюр на SSD (опционально)** — при заданном `APP__FILE_STORAGE__THUMBNAIL_DIR` миниатюры пишутся и читаются с локального SSD (в `api` монтируется только на чтение, в `worker` на запись) с автоматическим fallback в Garage для ещё не перенесённых превью.

## Production

На сервере с настроенными Garage и файлами окружения:

```bash
docker compose -f compose.production.yml up -d --build --wait
```

Compose прогоняет миграции SQLite (`alembic upgrade head`) перед запуском `api`, `bot` и `worker`. Перед запуском убедись, что каталоги на хосте (включая `THUMBNAIL_DIR`, если используется) созданы с владельцем `10001:10001`.

Для переноса существующих миниатюр из Garage на локальный SSD после редеплоя:

```bash
docker compose -f compose.production.yml exec -T worker \
  python - --workers 8 --delete-from-s3 < scripts/migrate_thumbnails_to_ssd.py
```

## Локальный запуск

Для разработки используется [docker-compose.yml](docker-compose.yml). Настройки берутся из [.env.example](.env.example). Перед запуском нужно настроить Garage и задать в `.env` ключи доступа, путь к конфигурации Garage и параметры Telegram.
Для worker на CPU выстави `APP__ASR__DEVICE=cpu` и `APP__ASR__COMPUTE_TYPE=int8`.

```bash
docker compose up -d --build
```

Чтобы запустить и Telegram-бота, добавь `--profile telegram` перед `up`.
Сборка мобильного клиента описана в [mobile/README.ru.md](mobile/README.ru.md).
