from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "stability"))
from runtime import _Jar, _fetch, prepare as prepare_stability

DEFAULT_CACHE = Path.home() / ".cache" / "fabrolia-stability" / "26.4"

# This release reproduces the early load without a synthetic Mixin plugin.
_LIBJF = _Jar(
    "libjf-26.4.1.jar",
    "https://cdn.modrinth.com/data/WKwQAwke/versions/ARljqOgf/libjf-26.4.1.jar",
    "9ce9958cabe67382bb371adea0f2dd178e7dffe5532c426fc209de3453080b6d",
)


def prepare(cache: Path, offline: bool) -> tuple[list[Path], list[Path], Path]:
    cache = cache.expanduser().resolve()
    runtime = prepare_stability(cache, {"lithium"}, offline)
    return runtime["classpath"], runtime["lithium"], _fetch(cache, _LIBJF, offline)
