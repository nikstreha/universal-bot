from abc import ABC, abstractmethod
from collections.abc import Sequence

from universal_bot.domain.entity.stored_file import StoredFile
from universal_bot.domain.enum.file.state import FileState
from universal_bot.domain.value_object.file.object_key import ObjectKey
from universal_bot.domain.value_object.file.sha256 import SHA256Digest
from universal_bot.domain.value_object.file.size import FileSize
from universal_bot.domain.value_object.stored_file.id import StoredFileId
from universal_bot.domain.value_object.time.timestamp import Timestamp
from universal_bot.domain.value_object.user.id import TelegramUserId


class IStoredFileWriter(ABC):
    @abstractmethod
    async def add(self, *, entity: StoredFile) -> None: ...

    @abstractmethod
    async def find_by_id(self, *, key: StoredFileId) -> StoredFile | None: ...

    @abstractmethod
    async def find_active_photo(
        self, *, owner_id: TelegramUserId, sha256: SHA256Digest, size: FileSize
    ) -> StoredFile | None: ...

    @abstractmethod
    async def retire_original(
        self, *, key: ObjectKey, delete_after: Timestamp
    ) -> None: ...

    @abstractmethod
    async def list_retired_originals(
        self, *, at: Timestamp, limit: int
    ) -> list[ObjectKey]: ...

    @abstractmethod
    async def forget_retired_original(self, *, key: ObjectKey) -> None: ...

    @abstractmethod
    async def list_due_for_purge(
        self, *, states: Sequence[FileState], purge_before: Timestamp
    ) -> list[StoredFile]: ...

    @abstractmethod
    async def delete(self, *, entity: StoredFile) -> None: ...
