#!/usr/bin/env python3
"""Verify and attach the Windows preview to the Murmwick web application."""

import argparse
import ctypes
import fcntl
import grp
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

ASSET = "Murmwick-Windows-x64-Setup.exe"
MANIFEST = "murmwick-windows.json"
CHECKSUM = ASSET + ".sha256"
FILES = (ASSET, CHECKSUM, MANIFEST)
SOURCE = "Murmwick-Windows-Source.zip"
SOURCE_CHECKSUM = SOURCE + ".sha256"
PREVIEW_PATH = "windows/preview"
QWEN_FILE = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
QWEN_SHA = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"


def digest(file):
    result = hashlib.sha256()
    with file.open("rb") as stream:
        while block := stream.read(1024 * 1024):
            result.update(block)
    return result.hexdigest()


def metadata(source):
    manifest = json.loads((source / MANIFEST).read_text(encoding="utf-8-sig"))
    version = manifest["version"]
    if (not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version)
            or manifest["platform"] != "windows" or manifest["architecture"] != "x64"
            or manifest["asset"] != ASSET or manifest["bytes"] != (source / ASSET).stat().st_size
            or (source / CHECKSUM).read_text(encoding="ascii").split() != [manifest["sha256"], ASSET]
            or digest(source / ASSET) != manifest["sha256"]):
        raise SystemExit("Windows release files did not match the manifest.")
    if "sourceAsset" in manifest:
        if (manifest["sourceAsset"] != SOURCE or manifest["sourceBytes"] != (source / SOURCE).stat().st_size
                or (source / SOURCE_CHECKSUM).read_text(encoding="ascii").split() != [manifest["sourceSha256"], SOURCE]
                or digest(source / SOURCE) != manifest["sourceSha256"]):
            raise SystemExit("Windows source archive did not match the manifest.")
    return manifest


def release_files(release):
    return FILES + ((SOURCE, SOURCE_CHECKSUM) if "sourceAsset" in release else ())


def bundle_source(assets, repository):
    release = metadata(assets)
    commit = release["commit"]
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        raise SystemExit("Expected an exact source commit from the verified Windows build.")
    with tempfile.NamedTemporaryFile(prefix=".source-", suffix=".zip", dir=assets) as temporary:
        subprocess.run(["git", "-C", str(repository), "archive", "--format=zip",
                        "--output=" + temporary.name, commit, "desktop", "src/main/resources/catalog.json"], check=True)
        with zipfile.ZipFile(temporary.name, "a", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("SOURCE-COMMIT.txt", commit + "\n")
        path = assets / SOURCE
        shutil.copyfile(temporary.name, path)
    sha = digest(path)
    (assets / SOURCE_CHECKSUM).write_text(f"{sha}  {SOURCE}\n", encoding="ascii")
    release.update(sourceAsset=SOURCE, sourceSha256=sha, sourceBytes=path.stat().st_size)
    (assets / MANIFEST).write_text(json.dumps(release, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    metadata(assets)
    print(f"{SOURCE} · {path.stat().st_size} bytes · {sha}")


def create_directory(path, group):
    if path.is_symlink():
        raise SystemExit(f"Directory is a symlink: {path}")
    if not path.exists():
        path.mkdir(mode=0o750)
        os.chown(path, 0, group)
    if not path.is_dir():
        raise SystemExit(f"Expected a directory: {path}")


def attach_qwen(downloads, archive, source, assets, group):
    # Keep the immutable weights across webapp replacements and reuse the same inode.
    cache = archive / "models"
    create_directory(cache, group)
    cached = cache / QWEN_SHA
    if cached.is_symlink():
        raise SystemExit("Invalid model cache path.")
    if not cached.exists():
        if source is None:
            return
        with tempfile.NamedTemporaryFile(dir=cache) as staged:
            with source.open("rb") as model:
                shutil.copyfileobj(model, staged, 1024 * 1024)
            staged.flush()
            if staged.tell() != 491400032 or digest(Path(staged.name)) != QWEN_SHA:
                raise SystemExit("The Qwen model did not match the pinned upstream weights.")
            os.fchmod(staged.fileno(), 0o640)
            os.fchown(staged.fileno(), 0, group)
            os.fsync(staged.fileno())
            os.link(staged.name, cached)
    elif digest(cached) != QWEN_SHA:
        raise SystemExit("The cached Qwen model differs from its pinned digest.")
    public = downloads / "models"
    create_directory(public, group)
    create_directory(public / QWEN_SHA, group)
    target = public / QWEN_SHA / QWEN_FILE
    if target.is_symlink() or (target.exists() and not target.samefile(cached)):
        raise SystemExit("Unexpected public model file.")
    if not target.exists():
        os.link(cached, target)

    # Direct downloads receive the same upstream license as the installed app.
    license_file = cache / "qwen2.5-LICENSE.txt"
    license_sha = "832dd9e00a68dd83b3c3fb9f5588dad7dcf337a0db50f7d9483f310cd292e92e"
    if not license_file.exists():
        with zipfile.ZipFile(assets / SOURCE) as bundle:
            license_text = bundle.read("desktop/Assets/OfflineQwen/qwen-license.txt")
        if hashlib.sha256(license_text).hexdigest() != license_sha:
            raise SystemExit("Unexpected Qwen license in the Windows source bundle.")
        atomic_write(license_file, license_text, group)
    if license_file.is_symlink() or digest(license_file) != license_sha:
        raise SystemExit("Invalid Qwen license in the archive.")
    public_license = target.with_name("LICENSE.txt")
    if public_license.is_symlink() or (public_license.exists() and not public_license.samefile(license_file)):
        raise SystemExit("Unexpected public Qwen license.")
    if not public_license.exists():
        os.link(license_file, public_license)


def atomic_write(target, data, group):
    fd, name = tempfile.mkstemp(prefix=".murmwick-download-", dir=target.parent)
    try:
        with os.fdopen(fd, "wb") as stream:
            os.fchown(stream.fileno(), 0, group)
            os.fchmod(stream.fileno(), 0o640)
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(name, target)
    finally:
        if os.path.exists(name):
            os.unlink(name)


def exchange_directories(left, right):
    at_cwd, exchange = -100, 2  # Linux AT_FDCWD and RENAME_EXCHANGE.
    rename = ctypes.CDLL(None, use_errno=True).renameat2
    rename.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    rename.restype = ctypes.c_int
    if rename(at_cwd, os.fsencode(left), at_cwd, os.fsencode(right), exchange) != 0:
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error), right)


def attach_preview(downloads, archived, release, group, expected_sha):
    target = downloads / PREVIEW_PATH
    create_directory(target.parent, group)
    if target.is_symlink():
        raise SystemExit("The Windows preview directory is a symlink.")
    replacing = target.exists()
    if replacing:
        if any((target / asset).is_symlink() for asset in FILES + (SOURCE, SOURCE_CHECKSUM)):
            raise SystemExit("The Windows preview contains a symlink.")
        current = metadata(target)
        if current == release:
            return
        if current["sha256"] != expected_sha:
            raise SystemExit("The current installer did not match --expect-preview-sha256.")

    with tempfile.TemporaryDirectory(prefix=".incoming-", dir=target.parent) as temp:
        staging = Path(temp) / "preview"
        create_directory(staging, group)
        for asset in release_files(release):
            os.link(archived / asset, staging / asset)
        if replacing:
            exchange_directories(staging, target)
        else:
            staging.rename(target)


def publish(args):
    if os.geteuid() != 0:
        raise SystemExit("Run as the Murmwick deployment owner (root).")
    group = grp.getgrnam("tomcat").gr_gid
    create_directory(args.archive, group)
    with (args.archive / "publish.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        publish_locked(args, group)


def publish_locked(args, group):
    release = metadata(args.assets)
    version = release["version"]
    downloads = args.webapp / "downloads"
    create_directory(downloads, group)

    page = old_page = old_page_hash = None
    page_assets = {}
    landing = downloads / "index.html"
    if args.page:
        page = args.page.read_bytes()
        expected_links = [f'href="{PREVIEW_PATH}/{asset}"'.encode("ascii") for asset in (ASSET, CHECKSUM)]
        if any(page.count(link) not in (1, 2) for link in expected_links) or landing.is_symlink():
            raise SystemExit("The page must link to the verified Windows preview and its checksum.")
        if SOURCE.encode("ascii") in page and "sourceAsset" not in release:
            raise SystemExit("The download page needs the source archive from the verified release.")
        if "sourceAsset" in release and any(page.count(f'href="{PREVIEW_PATH}/{asset}"'.encode("ascii")) != 1
                                             for asset in (SOURCE, SOURCE_CHECKSUM)):
            raise SystemExit("The page must link to the Windows source archive and its checksum.")
        for name, reference in (("download.css", b'href="download.css"'), ("download.js", b'src="download.js"')):
            if reference in page and (file := args.page.with_name(name)).is_file():
                target = downloads / name
                if target.is_symlink():
                    raise SystemExit(f"Download page asset is a symlink: {target}")
                content = file.read_bytes()
                if content != (target.read_bytes() if target.exists() else None):
                    page_assets[target] = content
        old_page = landing.read_bytes()
        old_page_hash = hashlib.sha256(old_page).hexdigest()
        if page != old_page and old_page_hash != args.expect_page_sha256:
            raise SystemExit("The current download page changed. Check the live contents.")

    archived = args.archive / version
    if archived.is_symlink():
        raise SystemExit("The release archive path is a symlink.")
    if not archived.exists():
        staging = Path(tempfile.mkdtemp(prefix=".incoming-", dir=args.archive))
        try:
            os.chown(staging, 0, group)
            staging.chmod(0o750)
            for asset in release_files(release):
                target = staging / asset
                shutil.copyfile(args.assets / asset, target)
                os.chown(target, 0, group)
                target.chmod(0o640)
            if metadata(staging) != release:
                raise SystemExit("Archived release verification failed.")
            staging.rename(archived)
        finally:
            if staging.exists():
                shutil.rmtree(staging)
    elif metadata(archived) != release:
        raise SystemExit("An archive for this version already contains different files.")

    if args.qwen_model or (args.archive / "models" / QWEN_SHA).exists():
        attach_qwen(downloads, args.archive, args.qwen_model, args.assets, group)
    attach_preview(downloads, archived, release, group, args.expect_preview_sha256)
    for target, content in page_assets.items():
        atomic_write(target, content, group)
    if page is not None and page != old_page:
        if landing.is_symlink() or digest(landing) != old_page_hash:
            raise SystemExit("The current download page changed. Check the live contents.")
        preimage = args.archive / f"page-before-{old_page_hash}.html"
        if not preimage.exists():
            atomic_write(preimage, old_page, group)
        atomic_write(landing, page, group)
    print(f"Murmwick Windows preview: {release['bytes']} bytes, SHA-256 {release['sha256']}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--assets", type=Path, required=True)
    parser.add_argument("--webapp", type=Path, default=Path("/var/lib/codex-validation/tomcat-atomic/webapps/murmwick"))
    parser.add_argument("--archive", type=Path, default=Path("/var/lib/codex-validation/murmwick-windows-releases"))
    parser.add_argument("--page", type=Path)
    parser.add_argument("--qwen-model", type=Path, help="Mirror the pinned optional offline model beside the Windows download")
    parser.add_argument("--expect-page-sha256")
    parser.add_argument("--expect-preview-sha256", help="Current installer digest when changing the preview")
    parser.add_argument("--source-tree", type=Path, help="Package a Windows source ZIP from the verified build's commit")
    options = parser.parse_args()
    if options.source_tree:
        bundle_source(options.assets, options.source_tree)
    else:
        publish(options)
