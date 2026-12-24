#!/usr/bin/env python3
"""Run a candidate Fabrolia JAR in a real Fabric client together with the pinned mod pack."""

import argparse
import json
import os
import shutil
import signal
import subprocess
import sys
import time
from contextlib import suppress
from pathlib import Path
from zipfile import BadZipFile, ZipFile

from runtime import LOADER, MINECRAFT, Runtime, fetch_all, prepare


ROOT = Path(__file__).resolve().parent
FIXTURE = ROOT / "fixture"
PACK = ROOT / "pack.json"
FULL_PACK_SIZE = 104


def select_mods(profile: str) -> list[dict]:
    entries = json.loads(PACK.read_text(encoding="utf-8"))
    identifiers = {entry["id"] for entry in entries}
    names = {entry["name"] for entry in entries}
    if len(entries) != FULL_PACK_SIZE or len(identifiers) != FULL_PACK_SIZE or len(names) != FULL_PACK_SIZE:
        raise ValueError(f"{PACK.name} must list {FULL_PACK_SIZE} mods with unique ids and file names")
    if "fabrolia" in identifiers:
        raise ValueError(f"{PACK.name} must not contain Fabrolia; the candidate JAR provides it")
    for name in names:
        if Path(name).name != name or not name.endswith(".jar"):
            raise ValueError(f"Not an enabled mod JAR file name: {name}")
    selected = [entry for entry in entries if profile == "full" or entry["focused"]]
    if not any(entry["id"] == "fabric-api" for entry in selected):
        raise ValueError(f"The {profile} pack must include Fabric API")
    return selected


def mod_id(path: Path) -> str:
    with ZipFile(path) as jar:
        # Fabric accepts literal newlines in metadata descriptions.
        return json.loads(jar.read("fabric.mod.json"), strict=False)["id"]


def download_mods(cache: Path, selected: list[dict]) -> list[Path]:
    paths = fetch_all((cache / "mods" / entry["name"], entry["url"], entry["sha512"]) for entry in selected)
    for entry, path in zip(selected, paths, strict=True):
        if (actual := mod_id(path)) != entry["id"]:
            raise ValueError(f"{path.name} declares mod id {actual}, expected {entry['id']}")
    return paths


def java_command(name: str) -> str:
    home = os.environ.get("JAVA_HOME")
    command = shutil.which(name, path=os.path.join(home, "bin") if home else None)
    if command is None:
        raise RuntimeError(f"{name} not found (Java 25 is required)")
    return str(Path(command).resolve())


def isolated_environment(output: Path) -> dict[str, str]:
    """An allowlisted environment: third-party mods must not see CI variables or user files."""
    home = output / "home"
    xdg_runtime = output / "xdg-runtime"
    temporary = output / "tmp"
    home.mkdir()
    xdg_runtime.mkdir(mode=0o700)
    temporary.mkdir()
    return {
        "PATH": os.environ.get("PATH", os.defpath),
        "LANG": "C.UTF-8",
        "HOME": str(home),
        "TMPDIR": str(temporary),
        "XDG_CACHE_HOME": str(home / ".cache"),
        "XDG_CONFIG_HOME": str(home / ".config"),
        "XDG_DATA_HOME": str(home / ".local/share"),
        "XDG_STATE_HOME": str(home / ".local/state"),
        "XDG_RUNTIME_DIR": str(xdg_runtime),
        "LIBGL_ALWAYS_SOFTWARE": "1",
        "SDL_VIDEODRIVER": "x11",
        "ALSOFT_DRIVERS": "null",
        "VK_LOADER_DRIVERS_SELECT": "lvp*",
    }


def compile_fixture(runtime: Runtime, fabric_api: Path, mods: list[Path], output: Path,
                    environment: dict[str, str]) -> None:
    work = output / "compile"
    classes = work / "classes"
    classes.mkdir(parents=True)
    nested = []
    # One directory per outer JAR keeps embedded file names from colliding.
    for directory, archive_path, prefix in (
        ("fabric-api", fabric_api, "META-INF/jars/"),
        ("mixinextras", runtime.loader, "META-INF/jars/mixinextras-fabric-"),
    ):
        with ZipFile(archive_path) as archive:
            entries = [name for name in archive.namelist() if name.startswith(prefix) and name.endswith(".jar")]
            if not entries:
                raise RuntimeError(f"No embedded {directory} libraries in {archive_path.name}")
            nested.extend(Path(archive.extract(name, work / directory)) for name in entries)

    sources = sorted(FIXTURE.rglob("*.java"))
    classpath = os.pathsep.join(map(str, [*runtime.classpath, *nested, *mods]))
    with (output / "compile.log").open("wb") as log:
        subprocess.run([java_command("javac"), "--release", "25", "-proc:none", "-d", str(classes),
                        "-classpath", classpath, *map(str, sources)],
                       cwd=output, env=environment, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=300)
    with ZipFile(output / "mods" / "fabrolia-modcheck-fixture.jar", "x") as jar:
        for path in sorted(classes.rglob("*.class")):
            jar.write(path, path.relative_to(classes))
        for path in sorted(FIXTURE.glob("*.json")):
            jar.write(path, path.name)


def wait_for_client(process: subprocess.Popen, output: Path, timeout: int) -> int:
    deadline = time.monotonic() + timeout
    while True:
        try:
            return process.wait(timeout=max(0, min(1, deadline - time.monotonic())))
        except subprocess.TimeoutExpired as error:
            for report in (output / "crash-reports").glob("*-server.txt"):
                # Wait for vanilla's announcement, after the report has been closed.
                saved = f"This crash report has been saved to: {report}".encode()
                with (output / "client.log").open("rb") as log:
                    if any(saved in line for line in log):
                        raise RuntimeError(f"Integrated server saved a crash report: {report}")
            if time.monotonic() >= deadline:
                raise RuntimeError(f"Client did not stop within {timeout} seconds") from error


def launch(runtime: Runtime, output: Path, environment: dict[str, str], *,
           profile: str, expected_mods: list[str], timeout: int) -> None:
    (output / "options.txt").write_text(
        "onboardAccessibility:false\npauseOnLostFocus:false\nrenderDistance:5\nsimulationDistance:7\nmaxFps:30\n",
        encoding="utf-8",
    )
    native = output / "natives"
    native.mkdir()
    command = [
        "xvfb-run", "-a", "-e", str(output / "xvfb.log"), "-s", "-screen 0 1024x768x24 -nolisten tcp",
        java_command("java"), "-Xmx6G", "-XX:ActiveProcessorCount=4", "-XX:-CreateCoredumpOnCrash",
        "-XX:+UnlockDiagnosticVMOptions", "-XX:-UseBASE64Intrinsics", "--enable-native-access=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED", "-XX:StackShadowPages=32",
        "--add-modules=jdk.incubator.vector", "-Djava.awt.headless=true", f"-Duser.home={environment['HOME']}",
        f"-Djava.io.tmpdir={environment['TMPDIR']}", "-Duser.language=en", "-Duser.country=US",
        f"-Dlog4j.configurationFile={runtime.log_config.as_uri()}", f"-Djava.library.path={native / 'java'}",
        f"-Djna.tmpdir={native / 'jna'}", f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native / 'lwjgl'}",
        f"-Dio.netty.native.workdir={native / 'netty'}", f"-XX:ErrorFile={output / 'hs_err_pid%p.log'}",
        f"-Dfabrolia.test.pack={profile}", f"-Dfabrolia.test.expectedMods={','.join(expected_mods)}",
        f"-Dfabrolia.crowd.verify={str(profile == 'full').lower()}",
        "-cp", os.pathsep.join(map(str, runtime.classpath)), "net.fabricmc.loader.impl.launch.knot.KnotClient",
        "--username", "FabroliaCI", "--accessToken", "0", "--offlineDeveloperMode", "--version", MINECRAFT,
        "--gameDir", str(output), "--assetsDir", str(runtime.assets), "--assetIndex", runtime.asset_index,
        "--versionType", "release", "--width", "854", "--height", "480",
    ]
    with (output / "client.log").open("wb") as log:
        process = subprocess.Popen(command, cwd=output, env=environment, stdin=subprocess.DEVNULL, stdout=log,
                                   stderr=subprocess.STDOUT, start_new_session=True)
        try:
            code = wait_for_client(process, output, timeout)
        finally:
            # Reaping xvfb-run alone could leave the JVM, Xvfb or processes started by mods live.
            with suppress(ProcessLookupError):
                os.killpg(process.pid, signal.SIGKILL)
            process.wait()
    check_result(output, code)


def check_result(output: Path, code: int) -> None:
    if any((output / "crash-reports").glob("*.txt")) or any(output.glob("hs_err_pid*.log")):
        raise RuntimeError("Client produced a crash report")
    if code != 0:
        raise RuntimeError(f"Client exited with status {code}")
    evidence = output / "result.json"
    if not evidence.is_file():
        raise RuntimeError("Client exited without writing its success proof")
    result = json.loads(evidence.read_bytes())
    if (not isinstance(result, dict) or result.get("attachment") is not True
            or any(type(result.get(key)) is not int or result[key] <= 0
                   for key in ("clientTicks", "serverTicks", "villagers"))):
        raise RuntimeError(f"Incomplete success proof: {result}")

    with (output / "client.log").open(encoding="utf-8", errors="replace") as log:
        for line in log:
            event = line.lower()
            if ('logger="' in event and 'fabrolia' in event.partition('logger="')[2].partition('"')[0]
                    and ('level="error"' in event or 'level="fatal"' in event)):
                raise RuntimeError(f"Fabrolia logged a failure: {line.strip()[:400]}")

    stopped = saved = False
    with (output / "logs" / "latest.log").open(encoding="utf-8", errors="replace") as log:
        for line in log:
            if ("/ERROR]" in line or "/FATAL]" in line) and any(
                    marker in line.lower() for marker in ("[fabrolia", "[ticket-safety]", "mixin apply",
                                                          "mixin prepare", "failed to save", "exception saving")):
                raise RuntimeError(f"Server or mod compatibility error: {line.strip()[:400]}")
            if "Stopping server" in line:
                stopped = True
            if stopped and "Saving worlds" in line:
                saved = True
    if not saved:
        raise RuntimeError("Missing integrated server stop/save")
    print("Client check passed:", json.dumps(result), flush=True)


def show_failure(error: Exception, output: Path | None = None) -> int:
    print(f"Client check failed: {error}", file=sys.stderr)
    if output is None:
        return 1
    print(f"Evidence: {output}", file=sys.stderr)
    # A crash report states its cause first; logs state it last.
    reports = [*output.glob("crash-reports/*.txt"), *output.glob("hs_err_pid*.log")]
    logs = [output / name for name in ("compile.log", "xvfb.log", "client.log", "logs/latest.log")]
    for path, from_start in [*((path, True) for path in reports), *((path, False) for path in logs)]:
        if not path.is_file() or not path.stat().st_size:
            continue
        with path.open("rb") as stream:
            if not from_start:
                stream.seek(max(0, path.stat().st_size - 32768))
            lines = stream.read(32768).decode("utf-8", errors="replace").splitlines()
        print(f"--- {path.relative_to(output)} ---", file=sys.stderr)
        print("\n".join(lines[:100] if from_start else lines[-70:]), file=sys.stderr)
    return 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, required=True, help="Fabrolia candidate JAR")
    parser.add_argument("--output", type=Path, required=True, help="New isolated game and evidence directory")
    parser.add_argument("--cache", type=Path, required=True, help="Directory for verified downloads")
    parser.add_argument("--pack", choices=("focused", "full"), required=True)
    parser.add_argument("--prepare-only", action="store_true", help="Only fill the download cache")
    parser.add_argument("--timeout", type=int, default=900, help="Maximum client runtime in seconds (default: 900)")
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error("--timeout must be positive")
    if not args.prepare_only:
        if os.environ.get("MC_EULA") != "true":
            parser.error("Set MC_EULA=true to accept the Minecraft EULA before launching")
        if not shutil.which("xvfb-run"):
            parser.error("xvfb-run is required (install Xvfb and xauth)")
    # CI cancellation must still unwind, or the game's separate process group would survive.
    signal.signal(signal.SIGTERM, lambda number, _: sys.exit(128 + number))
    jar = args.jar.expanduser().resolve()
    cache = args.cache.expanduser().resolve()
    output = None
    try:
        if mod_id(jar) != "fabrolia":
            raise ValueError(f"Not a Fabrolia Fabric JAR: {jar}")
        selected = select_mods(args.pack)
        if not args.prepare_only:
            directory = args.output.expanduser().resolve()
            directory.mkdir(parents=True)
            output = directory
        runtime = prepare(cache)
        downloads = download_mods(cache, selected)
        if output is None:
            print(f"Minecraft {MINECRAFT} / Fabric Loader {LOADER} / {args.pack} pack cached in {cache}")
            return 0

        destination = output / "mods"
        destination.mkdir()
        mods = [destination / "fabrolia-candidate.jar", *(destination / path.name for path in downloads)]
        for source, target in zip((jar, *downloads), mods, strict=True):
            shutil.copyfile(source, target)
        fabric_api = next(destination / entry["name"] for entry in selected if entry["id"] == "fabric-api")
        if args.pack == "focused":
            # Exercise the opt-in activation scan here; the full profile uses mod defaults.
            config = output / "config" / "servercore"
            config.mkdir(parents=True)
            (config / "config.yml").write_text("activation-range:\n  enabled: true\n", encoding="utf-8")
        environment = isolated_environment(output)
        compile_fixture(runtime, fabric_api, mods, output, environment)
        print(f"Launching Minecraft {MINECRAFT} with the {args.pack} pack ({len(selected)} mods) in {output}",
              flush=True)
        launch(runtime, output, environment, profile=args.pack,
               expected_mods=[*(entry["id"] for entry in selected), "fabrolia"], timeout=args.timeout)
    except (OSError, RuntimeError, ValueError, KeyError, BadZipFile, subprocess.SubprocessError) as error:
        return show_failure(error, output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
