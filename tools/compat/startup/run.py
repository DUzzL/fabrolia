"""Reproduce the fastutil early-load crash through production Fabric/Knot."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
from zipfile import ZIP_DEFLATED, ZipFile

from startup_runtime import DEFAULT_CACHE, prepare

_FIXTURE = Path(__file__).resolve().parent / "fixture"
_PROBE_PASS = "[fabrolia-startup] fastutil synchronization verified"


def _jdk(tool: str) -> str:
    if home := os.environ.get("JAVA_HOME"):
        return str(Path(home).resolve() / "bin" / tool)
    return tool


def _build_fixture(output: Path, classpath: str) -> Path:
    classes = output / "probe-classes"
    subprocess.run(
        [_jdk("javac"), "-proc:none", "--release", "25", "-cp", classpath,
         "-d", str(classes), *map(str, sorted(_FIXTURE.glob("*.java")))],
        check=True, timeout=30,
    )
    probe = output / "startup-probe.jar"
    with ZipFile(probe, "w", ZIP_DEFLATED) as archive:
        for path in sorted(classes.rglob("*.class")):
            archive.write(path, path.relative_to(classes).as_posix())
        for path in sorted(_FIXTURE.glob("*.json")):
            archive.write(path, path.name)
    return probe


def _check_startup(root: Path, classpath: str, mods: list[Path], early: bool) -> None:
    root.mkdir()
    log = root / "output.log"
    with log.open("wb") as output:
        try:
            result = subprocess.run(
                [_jdk("java"), "-Xmx1G", "-XX:ActiveProcessorCount=4", "-Djava.awt.headless=true",
                 f"-Dfabric.addMods={os.pathsep.join(map(str, mods))}",
                 f"-Dfabrolia.startup.preload={str(early).lower()}", "-cp", classpath,
                 "net.fabricmc.loader.impl.launch.knot.KnotServer", "--help", "--nogui"],
                cwd=root, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT,
                timeout=45,
            )
        except subprocess.TimeoutExpired as error:
            raise RuntimeError(f"{root.name}: Knot did not exit within 45 seconds; see {log}") from error

    text = log.read_text(encoding="utf-8", errors="replace")
    if (early and "FAILED during PREPARE" in text and "MixinTargetAlreadyLoadedException" in text
            and "target it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap was loaded too early" in text):
        raise RuntimeError(f"{root.name}: reproduced Object2LongOpenHashMap Mixin PREPARE crash; see {log}")
    if result.returncode != 0:
        print("\n".join(text.splitlines()[-30:]), file=sys.stderr)
        raise RuntimeError(f"{root.name}: Knot exited {result.returncode}; see {log}")
    # A loader may report a failed transformation and still reach --help.
    for line in text.splitlines():
        if "/ERROR]" in line or "/FATAL]" in line or "MixinTargetAlreadyLoadedException" in line:
            raise RuntimeError(f"{root.name}: {line}; see {log}")
    if _PROBE_PASS not in text or "--initSettings" not in text:
        raise RuntimeError(f"{root.name}: missing synchronization probe or Minecraft help; see {log}")
    print(f"{root.name}: Knot started and fastutil synchronization verified ({log})", flush=True)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="Fabric release or candidate JAR")
    parser.add_argument("--output", type=Path, required=True, help="New directory for isolated runs and logs")
    parser.add_argument("--cache", type=Path, default=DEFAULT_CACHE, help="Verified runtime JAR cache")
    parser.add_argument("--offline", action="store_true", help="Use only already cached runtime JARs")
    args = parser.parse_args()
    try:
        candidate = args.jar.expanduser().resolve(strict=True)
        output = args.output.expanduser().resolve()
        output.mkdir(parents=True)
        libraries, stock, libjf = prepare(args.cache, args.offline)
        classpath = os.pathsep.join(map(str, libraries))
        probe = _build_fixture(output, classpath)
        mods = [*stock, candidate, probe]
        # --help reaches the real Minecraft entrypoint but never opens a world or listener.
        _check_startup(output / "normal", classpath, mods, early=False)
        _check_startup(output / "early-load", classpath, [*mods, libjf], early=True)
    except (OSError, RuntimeError, subprocess.SubprocessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
