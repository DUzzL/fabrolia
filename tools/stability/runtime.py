"""Prepare verified stock Minecraft 26.4 and Fabric runtime JARs.

Keep downloaded JARs (the basenames in the pins below) at the cache root.
Fabric's extracted Minecraft JARs are derived from the official bundler and
can be recreated offline. Pinning both downloads and derived files prevents
partial or stale cache entries from changing what a comparison launches.
"""

import hashlib
import tempfile
from collections.abc import Iterator
from pathlib import Path
from typing import BinaryIO, NamedTuple
from urllib.parse import quote
from urllib.request import Request, urlopen
from zipfile import ZipFile


class _Jar(NamedTuple):
    name: str
    url: str
    sha256: str


# Mojang's 26.4 version manifest gives the URL and SHA-1. The SHA-256 is
# from the unmodified bundler matching that manifest.
_SERVER = _Jar(
    "minecraft-server-26.4.jar",
    "https://piston-data.mojang.com/v1/objects/61082a6d523bb729ae1e775a0c3c74bdee576c27/server.jar",
    "1b7108022d738aa558ae4834cc361f9fc0082f63b9d4962f21b191866e62465d",
)


def _fabric_maven(group: str, artifact: str, version: str, sha256: str) -> _Jar:
    filename = f"{artifact}-{version}.jar"
    relative = f"{group.replace('.', '/')}/{artifact}/{version}/{filename}"
    return _Jar(filename, "https://maven.fabricmc.net/" + quote(relative), sha256)


# https://meta.fabricmc.net/v2/versions/loader/26.4/0.20.1/server/json
# Preserve the server profile's library order; no development dependencies.
_LOADER = (
    _fabric_maven("org.ow2.asm", "asm", "9.10.1",
                  "ed825d10ab1399c8c0cb669e688cf0c8c82629b4c8399b58352b68e92ca10fcb"),
    _fabric_maven("org.ow2.asm", "asm-analysis", "9.10.1",
                  "dede75a21306b65974ecd8f87114ff6970f09fb794157a4ca09ab25c888c2bfc"),
    _fabric_maven("org.ow2.asm", "asm-commons", "9.10.1",
                  "6d0abefb7cbf972ea16edb37ec14835372505063a45f976ab7ea889ed9497895"),
    _fabric_maven("org.ow2.asm", "asm-tree", "9.10.1",
                  "3dfb0d5b6a106cd40b5b250e39935fbf2f927f4477546a5369a3ac609cf0506b"),
    _fabric_maven("org.ow2.asm", "asm-util", "9.10.1",
                  "1bb99d091fba2597dc6d51193e9bbcf0d8447e7ed96bd8f0198b18152f09655c"),
    _fabric_maven("net.fabricmc", "sponge-mixin", "0.17.5+mixin.0.8.7",
                  "03f0065023bfc3045d71bfb99872451d9ad5a0800a5a0dac34ab8c7d5c134f5d"),
    _fabric_maven("net.fabricmc", "fabric-loader", "0.20.1",
                  "d0c5a082e07410aaff9de7ab196aa6b4236002870f9ba3ad5c1260fcce5110ad"),
)

# SHA-256 pins from local release JARs matching Modrinth's published SHA-512.
_FABRIC_API = _Jar(
    "fabric-api-0.169.3+26.4.jar",
    "https://cdn.modrinth.com/data/P7dR8mSH/versions/QTMtwM7B/fabric-api-0.169.3%2B26.4.jar",
    "53b9c4db99453483854381d6147f1ae4865aed50c348a38c3108765e04cdf926",
)
_C2ME = _Jar(
    "c2me-fabric-mc26.4-0.4.2-alpha.0.159.jar",
    "https://cdn.modrinth.com/data/VSNURh3q/versions/2OBXCS1e/c2me-fabric-mc26.4-0.4.2-alpha.0.159.jar",
    "09b629dcb0d1de177adb4a2a056439ba4123fad5b7dcce9ab9554cb92f0bc4fd",
)
_LITHIUM = _Jar(
    "lithium-fabric-0.27.0+mc26.4.jar",
    "https://cdn.modrinth.com/data/gvQqBUqZ/versions/TeGISspc/lithium-fabric-0.27.0%2Bmc26.4.jar",
    "22a9a63d9df653e8c9efcb197f7c816e925109dcb5a84d695ee7f4400f449e1f",
)
_PER_PLAYER_SPAWNS = _Jar(
    "fabric-per-player-spawns-3.2.2.jar",
    "https://cdn.modrinth.com/data/mHrFHOJ0/versions/SzwoxDvG/fabric-per-player-spawns-3.2.2.jar",
    "f238327bd53a0e92583ffe91afd5d2c95f715a8a3792886e34a70a84a21cce07",
)
_POLYMER = _Jar(
    "polymer-bundled-0.19.1+26.4.1.jar",
    "https://cdn.modrinth.com/data/xGdtZczs/versions/OquOpVc8/polymer-bundled-0.19.1%2B26.4.1.jar",
    "e651a6c055bac1ed8b12f3b8b4433ac09a75de75fe290ff3d98611261e7a971d",
)
_PROFILE_MODS = {
    "fabric": (_FABRIC_API,),
    "c2me": (_FABRIC_API, _C2ME),
    "lithium": (_FABRIC_API, _C2ME, _LITHIUM),
    "ppps": (_FABRIC_API, _PER_PLAYER_SPAWNS),
    "stack": (_FABRIC_API, _C2ME, _LITHIUM, _PER_PLAYER_SPAWNS),
    "polymer": (_FABRIC_API, _POLYMER),
}


def _cached_sha256(path: Path) -> str | None:
    try:
        with path.open("rb") as jar:
            return hashlib.file_digest(jar, "sha256").hexdigest()
    except FileNotFoundError:
        return None


def _store(source: BinaryIO, path: Path, expected: str) -> None:
    # Publish only verified bytes, with a separate same-directory staging file
    # for each writer. Concurrent preparations of this pin may share a cache.
    path.parent.mkdir(parents=True, exist_ok=True)
    output = tempfile.NamedTemporaryFile(dir=path.parent, prefix=f".{path.name}.",
                                         suffix=".part", delete=False)
    temporary = Path(output.name)
    try:
        with output:
            digest = hashlib.sha256()
            while chunk := source.read(1024 * 1024):
                digest.update(chunk)
                output.write(chunk)
        actual = digest.hexdigest()
        if actual != expected:
            raise RuntimeError(f"SHA-256 mismatch for {path}: expected {expected}, got {actual}")
        temporary.replace(path)
    finally:
        temporary.unlink(missing_ok=True)


def _fetch(cache: Path, jar: _Jar, offline: bool) -> Path:
    path = cache / jar.name
    actual = _cached_sha256(path)
    if actual == jar.sha256:
        return path
    if offline:
        problem = "is missing" if actual is None else f"has SHA-256 {actual}"
        raise RuntimeError(
            f"Offline runtime cache: {path} {problem}; expected SHA-256 {jar.sha256}. "
            f"Preload the JAR from {jar.url} or rerun online."
        )
    request = Request(jar.url, headers={"User-Agent": "Fabrolia-stability/1.0"})
    try:
        with urlopen(request, timeout=30) as source:
            _store(source, path, jar.sha256)
    except OSError as error:
        raise RuntimeError(f"Could not cache {jar.url} at {path}: {error}") from error
    return path


def _bundled_jars(cache: Path, bundler: Path) -> Iterator[Path]:
    # The outer JAR is pinned; its two manifests supply the paths, order and
    # SHA-256s for every nested JAR without an independent library download.
    root = cache / "minecraft-26.4"
    with ZipFile(bundler) as archive:
        for section in ("versions", "libraries"):
            manifest = archive.read(f"META-INF/{section}.list").decode("utf-8")
            for row in manifest.splitlines():
                expected, _, filename = row.split("\t")
                path = root / section / filename
                if _cached_sha256(path) != expected:
                    with archive.open(f"META-INF/{section}/{filename}") as source:
                        _store(source, path, expected)
                yield path


def prepare(cache: Path, profiles: set[str], offline: bool) -> dict[str, list[Path]]:
    """Return the bundler, optional KnotServer classpath, and requested stock mods.

    Call once in the parent before launching any worlds. The caller supplies
    Fabrolia separately. Offline mode verifies all needed cache inputs and
    never attempts a download.
    """
    unknown = profiles - {"vanilla", *_PROFILE_MODS}
    if unknown:
        raise ValueError(f"Unknown runtime profiles: {', '.join(sorted(unknown))}")
    if not profiles:
        return {}

    cache = cache.expanduser().resolve()
    bundler = _fetch(cache, _SERVER, offline)
    runtime = {"vanilla": [bundler]}
    if profiles == {"vanilla"}:
        return runtime

    classpath = runtime["classpath"] = [_fetch(cache, jar, offline) for jar in _LOADER]
    stock: dict[_Jar, Path] = {}
    for profile, mods in _PROFILE_MODS.items():
        if profile not in profiles:
            continue
        paths = runtime[profile] = []
        for jar in mods:
            if jar not in stock:
                stock[jar] = _fetch(cache, jar, offline)
            paths.append(stock[jar])
    classpath.extend(_bundled_jars(cache, bundler))
    return runtime
