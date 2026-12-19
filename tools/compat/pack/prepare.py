"""Prepare the pinned third-party mods for a Minecraft 26.4 client run."""

import argparse
import hashlib
import json
import tempfile
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from urllib.request import Request, urlopen


_COMPAT = Path(__file__).resolve().parents[1]
_USER_AGENT = "Fabrolia/compatibility-regression (https://github.com/DUzzL/fabrolia)"


def _download(path: Path, url: str, expected: str) -> None:
    try:
        with path.open("rb") as existing:
            if hashlib.file_digest(existing, "sha512").hexdigest() == expected:
                return
    except FileNotFoundError:
        pass

    request = Request(url, headers={"User-Agent": _USER_AGENT})
    with urlopen(request, timeout=45) as response:
        output = tempfile.NamedTemporaryFile(dir=path.parent, suffix=".part", delete=False)
        temporary = Path(output.name)
        try:
            digest = hashlib.sha512()
            with output:
                while chunk := response.read(1024 * 1024):
                    digest.update(chunk)
                    output.write(chunk)
            actual = digest.hexdigest()
            if actual != expected:
                raise ValueError(f"SHA-512 mismatch: expected {expected}, got {actual}")
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def main() -> None:
    parser = argparse.ArgumentParser(
        description=__doc__,
        epilog="Use a separate staging directory for each profile. Add Fabrolia after staging.",
    )
    parser.add_argument("mods_dir", type=Path, help="destination for only the selected profile's jars")
    parser.add_argument(
        "--profile",
        choices=("core", "software", "full", "combined", "extended"),
        default="core",
        help=(
            "core: compact CI pack (default); software: report without Better Clouds "
            "and the Sodium/Iris stack; full: all reported third-party jars (844 MiB); "
            "combined: technical, content, world, client and server mods; "
            "extended: combine with the full report except conflicting additions"
        ),
    )
    args = parser.parse_args()

    with (_COMPAT / "client" / "mods.json").open(encoding="utf-8") as manifest:
        mods = json.load(manifest)
    if args.profile != "core":
        with (_COMPAT / "pack" / "mods.json").open(encoding="utf-8") as manifest:
            report = json.load(manifest)["mods"]
        if args.profile in ("combined", "extended"):
            with (_COMPAT / "pack" / "additional.json").open(encoding="utf-8") as manifest:
                additional = json.load(manifest)
            if args.profile == "combined":
                by_name = {mod["filename"]: mod for mod in report}
                mods.extend(by_name[name] for name in additional["report_dependencies"])
            else:
                # Ecologics registry loading fails with the full set even without Fabrolia.
                mods.extend(report)
            mods.extend(mod for mod in additional["mods"]
                        if args.profile == "combined" or not mod.get("combined_only"))
        else:
            mods.extend(mod for mod in report if args.profile == "full" or not mod.get("exclude_from_software"))

    args.mods_dir.mkdir(parents=True, exist_ok=True)
    expected = {args.mods_dir / mod["filename"] for mod in mods}
    if len(expected) != len(mods):
        parser.error(f"Duplicate jar names in the {args.profile} manifest")
    unexpected = sorted(
        str(path.relative_to(args.mods_dir))
        for path in args.mods_dir.rglob("*")
        if path.suffix.lower() == ".jar" and path not in expected
    )
    if unexpected:
        parser.error(f"{args.mods_dir} contains jars outside the {args.profile} profile: {', '.join(unexpected)}")

    with ThreadPoolExecutor(max_workers=8) as pool:
        downloads = {
            pool.submit(_download, args.mods_dir / mod["filename"], mod["url"], mod["sha512"]): mod["filename"]
            for mod in mods
        }
        for download in as_completed(downloads):
            try:
                download.result()
            except (OSError, ValueError) as error:
                parser.exit(1, f"Could not prepare {downloads[download]}: {error}\n")
    print(f"Prepared {len(mods)} pinned {args.profile} mods in {args.mods_dir}")


if __name__ == "__main__":
    main()
