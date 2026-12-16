# storage

[Русский](README.ru.md) | **English**

A private self-hosted server for photos, videos, and files with a companion Android app. Sign-in is confirmed through Telegram, and access is granted by the administrator. Every user has an isolated gallery.

From the Android app you can copy files to the server or move them off the phone. Before deleting originals in move mode, the app verifies the server copies by SHA-256. Uploading a photo with identical bytes in the same gallery updates the existing record instead of creating a duplicate. The Telegram bot also transcribes voice and audio messages using Whisper.

## Architecture

- **API** (`api`) — FastAPI HTTP API (`/api/v1`) serving auth, chunked uploads, streaming downloads with byte ranges, gallery catalog, and trash. Listens on `127.0.0.1:7000` behind Nginx.
- **Telegram bot** (`bot`) — handles login confirmation, whitelist/access-request moderation, and incoming audio for transcription (polling or webhook).
- **Worker** (`worker`) — finalizes uploaded parts, generates photo/video thumbnails (Pillow + `pillow-heif` + `ffmpeg`), runs integrity checks, purges expired trash, and transcribes audio via `faster-whisper` (GPU or CPU).
- **SQLite + Garage (S3)** — SQLite (WAL) stores metadata, sessions, permissions, and job queues; Garage stores originals and staging upload parts in separate buckets.
- **Optional SSD thumbnail store** — setting `APP__FILE_STORAGE__THUMBNAIL_DIR` stores thumbnails on a local SSD (mounted read-only in `api`, read-write in `worker`) with automatic fallback to Garage for unmigrated thumbnails.

## Production

On a server with provisioned Garage and runtime env files:

```bash
docker compose -f compose.production.yml up -d --build --wait
```

Compose runs SQLite migrations (`alembic upgrade head`) before starting `api`, `bot`, and `worker`. Ensure the host directories (including `THUMBNAIL_DIR` if used) exist with UID/GID `10001:10001` before starting.

To migrate existing thumbnails from Garage to the local SSD directory after deploying:

```bash
docker compose -f compose.production.yml exec -T worker \
  python - --workers 8 --delete-from-s3 < scripts/migrate_thumbnails_to_ssd.py
```

## Local development

Local development uses [docker-compose.yml](docker-compose.yml) and [.env.example](.env.example). Provision Garage first and set access keys, Garage config path, and Telegram parameters in `.env`.
For CPU-only worker runs, set `APP__ASR__DEVICE=cpu` and `APP__ASR__COMPUTE_TYPE=int8`.

```bash
docker compose up -d --build
```

To also start the Telegram bot, add `--profile telegram` before `up`.
Android client setup and build instructions are in [mobile/README.md](mobile/README.md).
