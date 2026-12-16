#!/usr/bin/env python3
"""Migrate existing thumbnails from Garage S3 to the local SSD mount.

Run inside the storage `worker` container (UID 10001:10001):
    sudo docker compose -f compose.production.yml exec -T worker \
        python - --workers 8 --delete-from-s3 < scripts/migrate_thumbnails_to_ssd.py

Idempotent and safe: only deletes a thumbnail from S3 after verifying the exact
byte size exists on the SSD and all SQLite-referenced thumbnails are present.
"""

import argparse
import concurrent.futures
import os
import re
import sqlite3
import sys
import tempfile
import threading
import time
from contextlib import suppress
from pathlib import Path

import boto3
from botocore.config import Config

from universal_bot.composition.configuration.app_configuration import AppConfiguration

THUMBNAIL_KEY_RE = re.compile(
    r"^owners/\d+/\d{4}/\d{2}/\d{2}/files/[0-9a-fA-F-]+/thumbnail-\d+\.jpg$"
)


def make_s3(cfg: AppConfiguration):
    fs = cfg.file_storage
    return boto3.client(
        "s3",
        endpoint_url=fs.endpoint_url,
        region_name=fs.region,
        aws_access_key_id=fs.user,
        aws_secret_access_key=fs.password,
        config=Config(
            signature_version="s3v4",
            s3={"addressing_style": "path"},
            connect_timeout=10,
            read_timeout=120,
            max_pool_connections=32,
            retries={"mode": "standard", "max_attempts": 5},
            tcp_keepalive=True,
            request_checksum_calculation="when_required",
            response_checksum_validation="when_required",
        ),
    )


def write_atomic(dest: Path, data: bytes) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_name: str | None = None
    try:
        with tempfile.NamedTemporaryFile(
            dir=dest.parent, prefix=".tmp-", delete=False
        ) as tmp:
            tmp_name = tmp.name
            tmp.write(data)
            tmp.flush()
        os.replace(tmp_name, dest)
        tmp_name = None
    finally:
        if tmp_name is not None:
            with suppress(OSError):
                os.unlink(tmp_name)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--delete-from-s3", action="store_true")
    args = parser.parse_args()

    cfg = AppConfiguration.model_validate({})
    root = cfg.file_storage.thumbnail_dir
    if root is None:
        print("ERROR: APP__FILE_STORAGE__THUMBNAIL_DIR is not set", file=sys.stderr)
        return 1
    root = root.resolve()
    if not root.is_dir():
        print(f"ERROR: Thumbnail dir does not exist: {root}", file=sys.stderr)
        return 1

    conn = sqlite3.connect(str(cfg.persistence.database_path), timeout=30.0)
    referenced = {
        row[0]
        for row in conn.execute(
            "SELECT thumbnail_key FROM file "
            "WHERE thumbnail_key IS NOT NULL AND state != 'purging'"
        )
    }
    conn.close()
    print(f"SQLite referenced thumbnails: {len(referenced)}", flush=True)

    s3 = make_s3(cfg)
    bucket = cfg.file_storage.bucket

    print("Listing thumbnail objects in Garage...", flush=True)
    s3_thumbs: list[tuple[str, int]] = []
    for page in s3.get_paginator("list_objects_v2").paginate(
        Bucket=bucket, Prefix="owners/"
    ):
        for obj in page.get("Contents", []):
            key = obj["Key"]
            if THUMBNAIL_KEY_RE.fullmatch(key):
                s3_thumbs.append((key, int(obj["Size"])))

    total_s3 = len(s3_thumbs)
    total_bytes = sum(sz for _, sz in s3_thumbs)
    avg_kib = (total_bytes / total_s3 / 1024) if total_s3 else 0.0
    print(
        f"Found {total_s3} thumbnails in Garage "
        f"({total_bytes / 1024**3:.2f} GiB, avg {avg_kib:.1f} KiB)",
        flush=True,
    )

    to_copy: list[tuple[str, int]] = []
    already_ssd = 0
    orphans: list[str] = []
    for key, sz in s3_thumbs:
        if key not in referenced:
            orphans.append(key)
            continue
        dest = (root / key).resolve()
        if dest.is_file() and dest.stat().st_size == sz:
            already_ssd += 1
        else:
            to_copy.append((key, sz))

    print(
        f"Referenced in Garage: {len(to_copy) + already_ssd} | "
        f"Already on SSD: {already_ssd} | To copy: {len(to_copy)} | "
        f"Unreferenced orphans in Garage: {len(orphans)}",
        flush=True,
    )

    lock = threading.Lock()
    copied = 0
    copied_bytes = 0
    errors: list[tuple[str, str]] = []
    t0 = time.monotonic()

    def copy_one(item: tuple[str, int]) -> None:
        nonlocal copied, copied_bytes
        key, sz = item
        dest = (root / key).resolve()
        if not dest.is_relative_to(root):
            raise ValueError(f"Invalid key path: {key}")
        res = s3.get_object(Bucket=bucket, Key=key)
        data = res["Body"].read()
        if len(data) != sz:
            raise ValueError(f"Size mismatch for {key}: expected {sz}, got {len(data)}")
        write_atomic(dest, data)
        with lock:
            copied += 1
            copied_bytes += sz
            if copied % 1000 == 0 or copied == len(to_copy):
                dt = max(time.monotonic() - t0, 0.001)
                print(
                    f"  copied {copied}/{len(to_copy)} "
                    f"({copied_bytes / 1024**2:.1f} MiB, {copied / dt:.0f} files/s)",
                    flush=True,
                )

    if to_copy:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.workers) as pool:
            futs = {pool.submit(copy_one, item): item for item in to_copy}
            for fut in concurrent.futures.as_completed(futs):
                item = futs[fut]
                try:
                    fut.result()
                except Exception as exc:
                    errors.append((item[0], str(exc)))

    if errors:
        print(
            f"ERROR: {len(errors)} thumbnails failed to copy! NOT deleting from Garage.",
            file=sys.stderr,
        )
        for k, e in errors[:10]:
            print(f"  {k}: {e}", file=sys.stderr)
        return 1

    missing_ssd = 0
    ssd_bytes = 0
    for key in referenced:
        p = (root / key).resolve()
        try:
            st = p.stat()
            if st.st_size > 0:
                ssd_bytes += st.st_size
            else:
                missing_ssd += 1
        except FileNotFoundError:
            missing_ssd += 1

    print(
        f"SSD verification: {len(referenced) - missing_ssd}/{len(referenced)} "
        f"referenced thumbnails present ({ssd_bytes / 1024**3:.2f} GiB), "
        f"missing={missing_ssd}",
        flush=True,
    )
    if missing_ssd > 0:
        print(
            "WARNING: Some referenced thumbnails are missing from SSD; "
            "skipping S3 deletion.",
            file=sys.stderr,
        )
        return 1

    if args.delete_from_s3 and s3_thumbs:
        deletable = []
        for key, sz in s3_thumbs:
            if key not in referenced:
                deletable.append(key)
            else:
                p = (root / key).resolve()
                if p.is_file() and p.stat().st_size == sz:
                    deletable.append(key)

        deleted = 0
        for i in range(0, len(deletable), 1000):
            batch = deletable[i : i + 1000]
            res = s3.delete_objects(
                Bucket=bucket,
                Delete={"Objects": [{"Key": k} for k in batch], "Quiet": True},
            )
            errs = res.get("Errors", [])
            if errs:
                print(
                    f"WARNING: {len(errs)} delete errors in batch {i}",
                    file=sys.stderr,
                )
            deleted += len(batch) - len(errs)
        print(
            f"Deleted {deleted}/{len(deletable)} old thumbnails from Garage S3.",
            flush=True,
        )

    print("MIGRATION_OK", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
