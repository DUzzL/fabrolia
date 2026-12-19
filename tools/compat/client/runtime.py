"""Stage the pinned production Linux client; no launcher profile is required."""

import hashlib
import json
import platform
import tempfile
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import quote
from urllib.request import Request, urlopen


MINECRAFT = "26.4"
LOADER = "0.20.1"
# The release index supplies this content-addressed version manifest. The
# pinned manifest in turn verifies the client, its libraries and asset index.
_VERSION_SHA1 = "3a6156214e8e872d28b5b9e8a0ec6d668db7508c"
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
_API_NAME = "fabric-api-0.169.3+26.4.jar"
_API_URL = "https://cdn.modrinth.com/data/P7dR8mSH/versions/QTMtwM7B/" + quote(_API_NAME)
_API_SHA256 = "53b9c4db99453483854381d6147f1ae4865aed50c348a38c3108765e04cdf926"


@dataclass(frozen=True)
class Runtime:
    classpath: list[Path]
    assets: Path
    asset_index: str
    log_config: Path
    fabric_api: Path


def _store(source, path: Path, algorithm: str, expected: str) -> bool:
    path.parent.mkdir(parents=True, exist_ok=True)
    output = tempfile.NamedTemporaryFile(dir=path.parent, prefix=f".{path.name}.", suffix=".part", delete=False)
    temporary = Path(output.name)
    try:
        digest = hashlib.new(algorithm)
        with output:
            while chunk := source.read(1024 * 1024):
                digest.update(chunk)
                output.write(chunk)
        if digest.hexdigest() != expected:
            return False
        temporary.replace(path)
        return True
    finally:
        temporary.unlink(missing_ok=True)


def _fetch(path: Path, url: str, digest: str, seed: Path | None = None) -> Path:
    algorithm = "sha1" if len(digest) == 40 else "sha256"
    if path.is_file():
        with path.open("rb") as existing:
            if hashlib.file_digest(existing, algorithm).hexdigest() == digest:
                return path
    # Prism's shared downloads may seed our cache, but Minecraft never reads
    # or writes the user's launcher tree while running this fixture.
    if seed is not None and seed.is_file():
        with seed.open("rb") as source:
            if _store(source, path, algorithm, digest):
                return path
    request = Request(url, headers={"User-Agent": "Fabrolia-client-compat/1.0"})
    try:
        with urlopen(request, timeout=40) as source:
            if not _store(source, path, algorithm, digest):
                raise RuntimeError(f"{algorithm} mismatch for {url} (expected {digest})")
    except OSError as error:
        raise RuntimeError(f"Could not download {url}: {error}") from error
    return path


def _maven_path(coordinates: str) -> str:
    group, name, version = coordinates.split(":")
    return f"{group.replace('.', '/')}/{name}/{version}/{name}-{version}.jar"


def _linux_library(library: dict) -> bool:
    # These are the only rule forms in the pinned manifest. Linux natives
    # are regular artifacts on the classpath, extracted by their libraries.
    rules = library.get("rules", ())
    return not rules or any(rule == {"action": "allow", "os": {"name": "linux"}} for rule in rules)


def _prism_path(library: dict) -> str:
    group, name, version, *classifier = library["name"].split(":")
    if group == "org.lwjgl" and classifier:
        return _maven_path(f"{group}:{name}-{classifier[0]}:{version}")
    return library["downloads"]["artifact"]["path"]


def prepare(cache: Path, launcher_cache: Path | None, *, default_api: bool = True) -> Runtime:
    if platform.system() != "Linux" or platform.machine() != "x86_64":
        raise RuntimeError("This client fixture targets Linux x86_64 with Xvfb and Mesa")

    def cached(relative: str, url: str, digest: str, *, prism: str | None = None) -> Path:
        seed = launcher_cache / (prism or relative) if launcher_cache is not None else None
        return _fetch(cache / relative, url, digest, seed)

    version_path = cached(f"{MINECRAFT}.json",
                          f"https://piston-meta.mojang.com/v1/packages/{_VERSION_SHA1}/{MINECRAFT}.json",
                          _VERSION_SHA1)
    version = json.loads(version_path.read_text(encoding="utf-8"))
    client = version["downloads"]["client"]
    client_path = cached(f"minecraft-{MINECRAFT}-client.jar", client["url"], client["sha1"],
                         prism=f"libraries/com/mojang/minecraft/{MINECRAFT}/minecraft-{MINECRAFT}-client.jar")

    classpath = []
    for library in version["libraries"]:
        if _linux_library(library):
            artifact = library["downloads"]["artifact"]
            classpath.append(cached(f"libraries/{artifact['path']}", artifact["url"], artifact["sha1"],
                                    prism=f"libraries/{_prism_path(library)}"))
    for coordinates, digest in _FABRIC_LIBRARIES:
        relative = _maven_path(coordinates)
        classpath.append(cached(f"libraries/{relative}", "https://maven.fabricmc.net/" + quote(relative), digest))
    classpath.append(client_path)

    logging = version["logging"]["client"]["file"]
    log_config = cached(f"assets/log_configs/{logging['id']}", logging["url"], logging["sha1"])

    asset = version["assetIndex"]
    index = cached(f"assets/indexes/{asset['id']}.json", asset["url"], asset["sha1"])
    hashes = {obj["hash"] for obj in json.loads(index.read_text(encoding="utf-8"))["objects"].values()}

    def prepare_asset(digest: str) -> None:
        relative = f"{digest[:2]}/{digest}"
        cached(f"assets/objects/{relative}", f"https://resources.download.minecraft.net/{relative}", digest)

    with ThreadPoolExecutor(max_workers=16) as executor:
        for _ in executor.map(prepare_asset, sorted(hashes)):
            pass

    api_path = cache / _API_NAME
    if default_api:
        _fetch(api_path, _API_URL, _API_SHA256)
    return Runtime(classpath, cache / "assets", asset["id"], log_config, api_path)
