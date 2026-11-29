"""Index matching photos and keep track of originals replaced during upload."""

import sqlalchemy as sa
from alembic import op

revision = "8a92f1a50d7c"
down_revision = "74c1be9ef203"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_index(
        "ix_file_photo_match",
        "file",
        ["owner_id", "state", "media_kind", "sha256", "size_bytes"],
    )
    op.create_table(
        "retired_photo_original",
        sa.Column("object_key", sa.String(), nullable=False),
        sa.Column("delete_after", sa.Integer(), nullable=False),
        sa.PrimaryKeyConstraint("object_key", name=op.f("pk_retired_photo_original")),
    )
    op.create_index(
        "ix_retired_photo_original_delete_after",
        "retired_photo_original",
        ["delete_after"],
    )


def downgrade() -> None:
    op.drop_index(
        "ix_retired_photo_original_delete_after", table_name="retired_photo_original"
    )
    op.drop_table("retired_photo_original")
    op.drop_index("ix_file_photo_match", table_name="file")
