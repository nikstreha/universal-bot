from collections.abc import Sequence

from sqlalchemy import delete, insert, select

from universal_bot.application.port.persistence.repository.stored_file.writer import (
    IStoredFileWriter,
)
from universal_bot.domain.common.util import convert_to_primitive
from universal_bot.domain.entity.stored_file import StoredFile
from universal_bot.domain.enum.file.media_kind import MediaKind
from universal_bot.domain.enum.file.state import FileState
from universal_bot.domain.value_object.file.object_key import ObjectKey
from universal_bot.domain.value_object.file.sha256 import SHA256Digest
from universal_bot.domain.value_object.file.size import FileSize
from universal_bot.domain.value_object.stored_file.id import StoredFileId
from universal_bot.domain.value_object.time.timestamp import Timestamp
from universal_bot.domain.value_object.user.id import TelegramUserId
from universal_bot.infrastructure.persistence.sqla.table.file import (
    file_table,
    retired_photo_original_table,
)
from universal_bot.infrastructure.persistence.sqla.type import WriterSession


class SQLAStoredFileWriter(IStoredFileWriter):
    def __init__(self, session: WriterSession) -> None:
        self._session = session

    async def add(self, *, entity: StoredFile) -> None:
        self._session.add(entity)
        await self._session.flush()

    async def find_by_id(self, *, key: StoredFileId) -> StoredFile | None:
        key_raw = convert_to_primitive(key)
        return await self._session.get(StoredFile, key_raw)

    async def find_active_photo(
        self, *, owner_id: TelegramUserId, sha256: SHA256Digest, size: FileSize
    ) -> StoredFile | None:
        statement = (
            select(StoredFile)
            .where(
                file_table.c.owner_id == owner_id.value,
                file_table.c.state == FileState.ACTIVE,
                file_table.c.media_kind == MediaKind.PHOTO,
                file_table.c.sha256 == sha256.value,
                file_table.c.size_bytes == size.value,
            )
            .order_by(file_table.c.created_at, file_table.c.id)
            .limit(1)
        )
        return (await self._session.scalars(statement)).first()

    async def retire_original(self, *, key: ObjectKey, delete_after: Timestamp) -> None:
        await self._session.execute(
            insert(retired_photo_original_table).values(
                object_key=key.value, delete_after=delete_after.value
            )
        )

    async def list_retired_originals(
        self, *, at: Timestamp, limit: int
    ) -> list[ObjectKey]:
        table = retired_photo_original_table
        statement = (
            select(table.c.object_key)
            .where(table.c.delete_after <= at.value)
            .order_by(table.c.delete_after, table.c.object_key)
            .limit(limit)
        )
        return [ObjectKey(key) for key in await self._session.scalars(statement)]

    async def forget_retired_original(self, *, key: ObjectKey) -> None:
        table = retired_photo_original_table
        await self._session.execute(
            delete(table).where(table.c.object_key == key.value)
        )

    async def list_due_for_purge(
        self, *, states: Sequence[FileState], purge_before: Timestamp
    ) -> list[StoredFile]:
        states_raw = convert_to_primitive(states)
        purge_before_raw = convert_to_primitive(purge_before)
        statement = select(StoredFile)
        statement = statement.where(
            file_table.c.state.in_(states_raw),
            file_table.c.purge_after < purge_before_raw,
        )
        return list(await self._session.scalars(statement))

    async def delete(self, *, entity: StoredFile) -> None:
        await self._session.delete(entity)
