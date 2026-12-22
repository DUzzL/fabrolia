"""Verified, launcher-free cache of the production Linux Minecraft client."""

import hashlib
import json
import platform
import tempfile
import time
from collections.abc import Iterable
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPException
from pathlib import Path
from typing import NamedTuple
from urllib.parse import quote
from urllib.request import Request, urlopen


MINECRAFT = "26.4.1"
LOADER = "0.20.1"
# This content-addressed manifest verifies the client, its libraries and the asset index.
_VERSION_SHA1 = "2e78ccd27d8b41f8450ba452a9d47689ee544578"
# Fabric's production profile (not the development launcher classpath).
_FABRIC_LIBRARIES = (
    ("org.ow2.asm:asm:9.10.1", "ed825d10ab1399c8c0cb669e688cf0c8c82629b4c8399b58352b68e92ca10fcb"),
    ("org.ow2.asm:asm-analysis:9.10.1", "dede75a21306b65974ecd8f87114ff6970f09fb794157a4ca09ab25c888c2bfc"),
    ("org.ow2.asm:asm-commons:9.10.1", "6d0abefb7cbf972ea16edb37ec14835372505063a45f976ab7ea889ed9497895"),
    ("org.ow2.asm:asm-tree:9.10.1", "3dfb0d5b6a106cd40b5b250e39935fbf2f927f4477546a5369a3ac609cf0506b"),
    ("org.ow2.asm:asm-util:9.10.1", "1bb99d091fba2597dc6d51193e9bbcf0d8447e7ed96bd8f0198b18152f09655c"),
    ("net.fabricmc:sponge-mixin:0.17.5+mixin.0.8.7", "03f0065023bfc3045d71bfb99872451d9ad5a0800a5a0dac34ab8c7d5c134f5d"),
    (f"net.fabricmc:fabric-loader:{LOADER}", "d0c5a082e07410aaff9de7ab196aa6b4236002870f9ba3ad5c1260fcce5110ad"),
)
_ALGORITHMS = {40: "sha1", 64: "sha256", 128: "sha512"}
_SOCKET_TIMEOUT = 40
_DOWNLOAD_TIMEOUT = 600


class Runtime(NamedTuple):
    classpath: list[Path]
    assets: Path
    asset_index: str
    log_config: Path
    loader: Path


def fetch(path: Path, url: str, digest: str) -> Path:
    """Return path once it matches digest, downloading and atomically replacing it otherwise."""
    algorithm = _ALGORITHMS[len(digest)]
    if path.is_file():
        with path.open("rb") as cached:
            if hashlib.file_digest(cached, algorithm).hexdigest() == digest:
                return path
    path.parent.mkdir(parents=True, exist_ok=True)
    deadline = time.monotonic() + _DOWNLOAD_TIMEOUT
    checksum = hashlib.new(algorithm)
    output = tempfile.NamedTemporaryFile(dir=path.parent, prefix=".", suffix=".part", delete=False)
    partial = Path(output.name)
    try:
        request = Request(url, headers={"User-Agent": "Fabrolia-modcheck/1.0"})
        try:
            with output, urlopen(request, timeout=_SOCKET_TIMEOUT) as source:
                # read1 returns after one socket read, so a trickling server cannot outlast the deadline.
                while chunk := source.read1(1024 * 1024):
                    if time.monotonic() > deadline:
                        raise TimeoutError(f"exceeded {_DOWNLOAD_TIMEOUT} seconds")
                    checksum.update(chunk)
                    output.write(chunk)
        except (OSError, HTTPException) as error:
            raise RuntimeError(f"Could not download {url}: {error}") from error
        if checksum.hexdigest() != digest:
            raise RuntimeError(f"{algorithm} mismatch for {url} (expected {digest})")
        partial.replace(path)
    finally:
        partial.unlink(missing_ok=True)
    return path


def fetch_all(downloads: Iterable[tuple[Path, str, str]]) -> list[Path]:
    with ThreadPoolExecutor(max_workers=16) as executor:
        return list(executor.map(lambda download: fetch(*download), downloads))


def _linux_library(library: dict) -> bool:
    # These are the only rule forms in the pinned manifest.
    rules = library.get("rules", ())
    return not rules or {"action": "allow", "os": {"name": "linux"}} in rules


def prepare(cache: Path) -> Runtime:
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        raise RuntimeError("The client check targets Linux x86_64 with Xvfb and Mesa")

    version_path = fetch(cache / f"{MINECRAFT}.json",
                         f"https://piston-meta.mojang.com/v1/packages/{_VERSION_SHA1}/{MINECRAFT}.json",
                         _VERSION_SHA1)
    version = json.loads(version_path.read_bytes())

    libraries = []
    for library in version["libraries"]:
        if _linux_library(library):
            artifact = library["downloads"]["artifact"]
            libraries.append((cache / "libraries" / artifact["path"], artifact["url"], artifact["sha1"]))
    for coordinates, digest in _FABRIC_LIBRARIES:
        group, name, release = coordinates.split(":")
        relative = f"{group.replace('.', '/')}/{name}/{release}/{name}-{release}.jar"
        libraries.append((cache / "libraries" / relative, "https://maven.fabricmc.net/" + quote(relative), digest))
    client = version["downloads"]["client"]
    libraries.append((cache / f"minecraft-{MINECRAFT}-client.jar", client["url"], client["sha1"]))
    classpath = fetch_all(libraries)
    loader = next(path for path in classpath if path.name == f"fabric-loader-{LOADER}.jar")

    logging = version["logging"]["client"]["file"]
    log_config = fetch(cache / "assets/log_configs" / logging["id"], logging["url"], logging["sha1"])

    asset = version["assetIndex"]
    index = fetch(cache / f"assets/indexes/{asset['id']}.json", asset["url"], asset["sha1"])
    hashes = {entry["hash"] for entry in json.loads(index.read_bytes())["objects"].values()}
    fetch_all((cache / "assets/objects" / digest[:2] / digest,
               f"https://resources.download.minecraft.net/{digest[:2]}/{digest}", digest)
              for digest in hashes)
    return Runtime(classpath, cache / "assets", asset["id"], log_config, loader)
