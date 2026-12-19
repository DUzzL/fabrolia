"""Launch a real production Fabric client and require a playable local world."""

import argparse
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from contextlib import suppress
from pathlib import Path
from zipfile import BadZipFile, ZipFile

from runtime import LOADER, MINECRAFT, Runtime, prepare


FIXTURE = Path(__file__).resolve().parent
FIXTURE_ID = "fabrolia_client_smoke"
CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "fabrolia-client" / MINECRAFT


def mod_id(path: Path) -> str | None:
    with ZipFile(path) as jar:
        try:
            metadata = jar.read("fabric.mod.json")
        except KeyError:
            return None
    # Fabric accepts literal newlines in metadata descriptions.
    return json.loads(metadata, strict=False)["id"]


def stage_mods(jar: Path | None, extra: Path | None) -> tuple[list[Path], Path | None, bool]:
    mods = []
    api = None
    vmp = False
    if extra is not None:
        mods.extend(sorted(path for path in extra.glob("*.jar") if path.is_file()))
        if not mods:
            raise RuntimeError(f"No mod JARs in {extra}")
        for path in mods:
            identifier = mod_id(path)
            if identifier == "vmp":
                vmp = True
            if identifier in {"fabrolia", FIXTURE_ID}:
                raise RuntimeError(f"Unexpected {identifier} in the extra mod folder: {path}")
            if identifier == "fabric-api":
                if api is not None:
                    raise RuntimeError(f"Use only one Fabric API JAR: {api}, {path}")
                api = path
    if jar is not None:
        if mod_id(jar) != "fabrolia":
            raise RuntimeError(f"Not a Fabrolia Fabric JAR: {jar}")
        mods.append(jar)
    return mods, api, vmp


def java_command(name: str) -> str:
    home = os.environ.get("JAVA_HOME")
    return str(Path(home).resolve() / "bin" / name) if home else name


def fixture_jar(runtime: Runtime, api: Path, output: Path, environment: dict[str, str]) -> None:
    loader = next(path for path in runtime.classpath if path.name == f"fabric-loader-{LOADER}.jar")
    with tempfile.TemporaryDirectory(dir=output, prefix="compile-") as scratch:
        work = Path(scratch)
        classpath = runtime.classpath.copy()
        for path, prefixes in (
            (api, ("fabric-api-base-", "fabric-lifecycle-events-v1-")),
            (loader, ("mixinextras-fabric-",)),
        ):
            with ZipFile(path) as archive:
                for prefix in prefixes:
                    entries = [name for name in archive.namelist()
                               if name.startswith(f"META-INF/jars/{prefix}") and name.endswith(".jar")]
                    if len(entries) != 1:
                        raise RuntimeError(f"Expected one embedded {prefix} library in {path}")
                    classpath.append(Path(archive.extract(entries[0], work)))

        classes = work / "classes"
        sources = sorted(FIXTURE.glob("*.java"))
        with (output / "compile.log").open("w", encoding="utf-8") as log:
            subprocess.run([java_command("javac"), "--release", "25", "-proc:none", "-d", str(classes),
                            "-classpath", os.pathsep.join(map(str, classpath)), *map(str, sources)],
                           cwd=output, env=environment, stdout=log, stderr=subprocess.STDOUT,
                           check=True, timeout=40)
        with ZipFile(output / "mods" / f"{FIXTURE_ID}.jar", "x") as jar:
            for path in sorted(classes.rglob("*.class")):
                jar.write(path, path.relative_to(classes))
            for name in ("fabric.mod.json", "client-smoke.mixins.json"):
                jar.write(FIXTURE / name, name)


def isolated_environment(output: Path) -> dict[str, str]:
    home = output / "home"
    home.mkdir()
    runtime = output / "xdg-runtime"
    runtime.mkdir(mode=0o700)
    environment = os.environ.copy()
    for name in ("DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY", "_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS"):
        environment.pop(name, None)
    environment.update({
        "HOME": str(home),
        "XDG_CACHE_HOME": str(home / ".cache"),
        "XDG_CONFIG_HOME": str(home / ".config"),
        "XDG_DATA_HOME": str(home / ".local/share"),
        "XDG_RUNTIME_DIR": str(runtime),
        "XDG_STATE_HOME": str(home / ".local/state"),
        "LIBGL_ALWAYS_SOFTWARE": "1",
        "SDL_VIDEODRIVER": "x11",
        "ALSOFT_DRIVERS": "null",
    })
    environment.setdefault("VK_LOADER_DRIVERS_SELECT", "lvp*")
    return environment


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
           timeout: int, hold_login: bool, hold_main_simulation: bool, expect_fabrolia: bool,
           vmp_tracking: bool | None) -> None:
    (output / "options.txt").write_text(
        "onboardAccessibility:false\npauseOnLostFocus:false\nrenderDistance:5\nsimulationDistance:5\nmaxFps:30\n",
        encoding="utf-8",
    )
    native = output / "natives"
    native.mkdir()
    command = [
        "xvfb-run", "-a", "-e", str(output / "xvfb.log"), "-s", "-screen 0 1024x768x24 -nolisten tcp",
        java_command("java"), "-Xmx4G", "-XX:ActiveProcessorCount=4", "-XX:-CreateCoredumpOnCrash",
        "-XX:+UnlockDiagnosticVMOptions", "-XX:-UseBASE64Intrinsics", "--enable-native-access=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED", "--add-modules=jdk.incubator.vector",
        "-Djava.awt.headless=true", f"-Duser.home={environment['HOME']}", "-Duser.language=en", "-Duser.country=US",
        f"-Dlog4j.configurationFile={runtime.log_config.as_uri()}", f"-Djava.library.path={native / 'java'}",
        f"-Djna.tmpdir={native / 'jna'}", f"-Dorg.lwjgl.system.SharedLibraryExtractPath={native / 'lwjgl'}",
        f"-Dio.netty.native.workdir={native / 'netty'}", f"-XX:ErrorFile={output / 'hs_err_pid%p.log'}",
        f"-Dfabrolia.compat.holdLoginEventLoop={str(hold_login).lower()}",
        f"-Dfabrolia.compat.holdMainChunkSimulation={str(hold_main_simulation).lower()}",
        f"-Dfabrolia.compat.expectFabrolia={str(expect_fabrolia).lower()}",
        f"-Dfabrolia.compat.vmpTracking={str(vmp_tracking).lower()}",
        "-cp", os.pathsep.join(map(str, runtime.classpath)), "net.fabricmc.loader.impl.launch.knot.KnotClient",
        "--username", "FabroliaCI", "--accessToken", "0", "--offlineDeveloperMode", "--version", MINECRAFT,
        "--gameDir", str(output), "--assetsDir", str(runtime.assets), "--assetIndex", runtime.asset_index,
        "--versionType", "release", "--width", "854", "--height", "480",
    ]
    with (output / "client.log").open("w", encoding="utf-8") as log:
        with subprocess.Popen(command, cwd=output, env=environment, stdout=log, stderr=subprocess.STDOUT,
                              start_new_session=True) as process:
            try:
                code = wait_for_client(process, output, timeout)
            except (OSError, RuntimeError, KeyboardInterrupt):
                # Reaping xvfb-run alone could leave the JVM or Xvfb live.
                with suppress(ProcessLookupError):
                    os.killpg(process.pid, signal.SIGKILL)
                process.wait()
                raise
    if any((output / "crash-reports").glob("*.txt")) or any(output.glob("hs_err_pid*.log")):
        raise RuntimeError("Client produced a crash report")
    if code != 0:
        raise RuntimeError(f"Client exited with status {code}")
    evidence = output / "login.json"
    if not evidence.is_file():
        raise RuntimeError("Client exited without an observed singleplayer login and tick progress")
    stopped = saved = False
    with (output / "logs" / "latest.log").open(encoding="utf-8", errors="replace") as log:
        for line in log:
            if "without the packet context present" in line:
                raise RuntimeError("A chunk packet was built without the Polymer recipient context")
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
    if hold_login and not (output / "login-gate.txt").is_file():
        raise RuntimeError("Client joined, but the controlled login interleaving did not run")
    result = evidence.read_text(encoding="utf-8").strip()
    if hold_main_simulation and json.loads(result).get("islandSpawnBeforeMainSimulation") is not True:
        raise RuntimeError("Client joined, but did not complete island spawning before Main's chunk simulation")
    print("Singleplayer login passed:", result, flush=True)


def show_failure(error: Exception, output: Path | None = None) -> int:
    print(f"Client fixture failed: {error}", file=sys.stderr)
    if output is not None:
        print(f"Evidence: {output}", file=sys.stderr)
        for path in (output / "logs/latest.log", output / "client.log", output / "compile.log"):
            if path.is_file() and path.stat().st_size:
                with path.open("rb") as stream:
                    stream.seek(max(0, path.stat().st_size - 32768))
                    lines = stream.read().decode("utf-8", errors="replace").splitlines()
                print("\n".join(lines[-70:]), file=sys.stderr)
                break
    return 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    selection = parser.add_mutually_exclusive_group(required=True)
    selection.add_argument("--jar", type=Path, help="Fabrolia release or candidate JAR")
    selection.add_argument("--without-fabrolia", action="store_true", help="Run the same test without Fabrolia")
    selection.add_argument("--prepare-only", action="store_true", help="Warm the verified client download cache")
    parser.add_argument("--extra-mods", type=Path, help="Folder containing staged mod JARs (optional Fabric API override)")
    parser.add_argument("--launcher-cache", type=Path, help="Read-only PrismLauncher shared downloads to seed the cache")
    parser.add_argument("--cache", type=Path, default=CACHE, help="Shared directory for verified client downloads")
    parser.add_argument("--output", type=Path, help="New isolated game and evidence directory")
    parser.add_argument("--timeout", type=int, default=240, help="Maximum client runtime in seconds (default: 240)")
    parser.add_argument("--hold-login-event-loop", action="store_true", help="Exercise the controlled login interleaving")
    parser.add_argument("--disable-vmp-tracking", action="store_true",
                        help="Run installed VMP without its optional optimized entity tracker")
    parser.add_argument("--hold-main-chunk-simulation", action="store_true",
                        help="Require an island spawn before the first Main chunk simulation")
    args = parser.parse_args()
    cache = args.cache.expanduser().resolve()
    launcher = args.launcher_cache.expanduser().resolve() if args.launcher_cache else None
    if launcher is not None and (not launcher.is_dir() or cache.is_relative_to(launcher)):
        parser.error("--launcher-cache must be an existing directory outside the writable cache")
    if args.prepare_only:
        if (args.output or args.extra_mods or args.hold_login_event_loop
                or args.hold_main_chunk_simulation or args.disable_vmp_tracking):
            parser.error("--prepare-only does not launch a game")
        try:
            prepare(cache, launcher)
        except (OSError, RuntimeError, ValueError) as error:
            return show_failure(error)
        print(f"Minecraft {MINECRAFT} / Fabric Loader {LOADER} cache ready: {cache}")
        return 0
    if args.output is None or args.timeout <= 0:
        parser.error("A new --output directory and positive --timeout are required")
    if args.hold_main_chunk_simulation and args.jar is None:
        parser.error("--hold-main-chunk-simulation requires --jar")
    if not shutil.which("xvfb-run"):
        parser.error("xvfb-run is required (install Xvfb and xauth)")

    output = args.output.expanduser().resolve()
    if launcher is not None and output.is_relative_to(launcher):
        parser.error("--output must not be in the launcher's shared directory")
    jar = args.jar.expanduser().resolve() if args.jar else None
    extra = args.extra_mods.expanduser().resolve() if args.extra_mods else None
    try:
        output.mkdir(parents=True)
    except OSError as error:
        return show_failure(error)
    try:
        mods, api, vmp = stage_mods(jar, extra)
        if args.disable_vmp_tracking:
            if not vmp:
                raise ValueError("--disable-vmp-tracking needs VMP in --extra-mods")
            (output / "config").mkdir()
            (output / "config" / "vmp.properties").write_text("use_optimized_entity_tracking=false\n")
        runtime = prepare(cache, launcher, default_api=api is None)
        if api is None:
            api = runtime.fabric_api
            mods.append(api)
        destination = output / "mods"
        destination.mkdir()
        for path in mods:
            target = destination / path.name
            if target.exists():
                raise RuntimeError(f"Duplicate mod filename: {path.name}")
            shutil.copyfile(path, target)
        environment = isolated_environment(output)
        fixture_jar(runtime, destination / api.name, output, environment)
        print(f"Launching Minecraft {MINECRAFT} / Fabric Loader {LOADER} in {output}", flush=True)
        launch(runtime, output, environment, timeout=args.timeout, hold_login=args.hold_login_event_loop,
               hold_main_simulation=args.hold_main_chunk_simulation, expect_fabrolia=jar is not None,
               vmp_tracking=not args.disable_vmp_tracking if vmp else None)
    except (OSError, RuntimeError, ValueError, BadZipFile, subprocess.SubprocessError) as error:
        return show_failure(error, output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
