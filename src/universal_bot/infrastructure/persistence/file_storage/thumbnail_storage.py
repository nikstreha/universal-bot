import asyncio
import os
import re
import shutil
import tempfile
from contextlib import suppress
from pathlib import Path
from typing import BinaryIO

from universal_bot.application.exception.infrastructure.file_storage import (
    StorageFullError,
    StorageUnavailableError,
)
from universal_bot.application.port.persistence.file_storage.object_storage import (
    IObjectStorage,
    IObjectStream,
)
from universal_bot.domain.common.guard import ensure
from universal_bot.infrastructure.persistence.file_storage.error import (
    storage_operation,
)

THUMBNAIL_KEY_RE = re.compile(
    r"^owners/\d+/\d{4}/\d{2}/\d{2}/files/[0-9a-fA-F-]+/thumbnail-\d+\.jpg$"
)


class LocalFileStream(IObjectStream):
    def __init__(self, handle: BinaryIO, remaining: int | None = None) -> None:
        self._handle = handle
        self._remaining = remaining
        self._closed = False

    @storage_operation
    async def read(self, size: int = -1) -> bytes:
        if self._closed or self._remaining == 0:
            return b""
        to_read = size
        if self._remaining is not None:
            to_read = self._remaining if size < 0 else min(size, self._remaining)
        chunk = await asyncio.to_thread(self._handle.read, to_read)
        if self._remaining is not None:
            self._remaining = max(0, self._remaining - len(chunk))
        return chunk

    async def close(self) -> None:
        if not self._closed:
            self._closed = True
            await asyncio.to_thread(self._handle.close)


class ThumbnailLocalStorage(IObjectStorage):
    """Stores thumbnails on a local SSD directory while keeping originals in S3.

    Reads fall back to the underlying S3 storage if a thumbnail has not been
    migrated yet, enabling zero-downtime migration.
    """

    def __init__(
        self,
        delegate: IObjectStorage,
        root: Path,
        min_free_bytes: int = 1024**3,
    ) -> None:
        self._delegate = delegate
        self._root = root.resolve()
        self._min_free_bytes = min_free_bytes

    @staticmethod
    def _is_thumbnail(key: str) -> bool:
        return bool(THUMBNAIL_KEY_RE.fullmatch(key))

    def _resolve(self, key: str) -> Path:
        path = (self._root / key).resolve()
        ensure(
            path.is_relative_to(self._root),
            StorageUnavailableError,
            "Неверный путь миниатюры",
        )
        return path

    def _write_atomic(self, path: Path, data: bytes) -> None:
        ensure(
            self._root.is_dir(),
            StorageUnavailableError,
            "Каталог миниатюр недоступен",
        )
        ensure(
            shutil.disk_usage(self._root).free > len(data) + self._min_free_bytes,
            StorageFullError,
            "Недостаточно места для миниатюр",
        )
        path.parent.mkdir(parents=True, exist_ok=True)
        tmp_path: str | None = None
        try:
            with tempfile.NamedTemporaryFile(
                dir=path.parent, prefix=".tmp-", delete=False
            ) as tmp:
                tmp_path = tmp.name
                tmp.write(data)
                tmp.flush()
            os.replace(tmp_path, path)
            tmp_path = None
        finally:
            if tmp_path is not None:
                with suppress(OSError):
                    os.unlink(tmp_path)

    def _delete_local(self, path: Path) -> None:
        path.unlink(missing_ok=True)
        parent = path.parent
        while parent != self._root and parent.is_relative_to(self._root):
            try:
                parent.rmdir()
            except OSError:
                break
            parent = parent.parent

    @storage_operation
    async def ready(self) -> None:
        await self._delegate.ready()
        ensure(
            await asyncio.to_thread(self._root.is_dir),
            StorageUnavailableError,
            "Каталог миниатюр недоступен",
        )

    async def guard(self, needed: int = 0) -> None:
        await self._delegate.guard(needed)

    @storage_operation
    async def put(
        self, key: str, data: bytes, mime: str = "application/octet-stream"
    ) -> None:
        if self._is_thumbnail(key):
            await asyncio.to_thread(self._write_atomic, self._resolve(key), data)
            return
        await self._delegate.put(key, data, mime)

    async def compose(self, key: str, parts: list[str]) -> None:
        await self._delegate.compose(key, parts)

    @storage_operation
    async def read(self, key: str, offset: int = 0, length: int = 0) -> IObjectStream:
        if offset < 0 or length < 0:
            raise ValueError("Range must be non-negative")
        if self._is_thumbnail(key):
            path = self._resolve(key)

            def _open() -> BinaryIO:
                handle = path.open("rb")
                if offset:
                    handle.seek(offset)
                return handle

            try:
                handle = await asyncio.to_thread(_open)
                return LocalFileStream(handle, length or None)
            except FileNotFoundError:
                pass
        return await self._delegate.read(key, offset, length)

    @storage_operation
    async def size(self, key: str) -> int:
        if self._is_thumbnail(key):
            path = self._resolve(key)
            try:
                return (await asyncio.to_thread(path.stat)).st_size
            except FileNotFoundError:
                pass
        return await self._delegate.size(key)

    @storage_operation
    async def delete(self, key: str) -> None:
        if self._is_thumbnail(key):
            await asyncio.to_thread(self._delete_local, self._resolve(key))
        await self._delegate.delete(key)

    async def download(self, key: str, path: str) -> None:
        await self._delegate.download(key, path)

    async def close(self, response: IObjectStream) -> None:
        await response.close()

    async def inspect(self, key: str) -> tuple[int, str, bytes]:
        return await self._delegate.inspect(key)
