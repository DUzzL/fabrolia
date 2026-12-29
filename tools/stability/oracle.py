"""Content-addressed vanilla observations for complete scenario groups."""

import ast
import hashlib
from importlib.util import resolve_name
import json
from pathlib import Path
import re
import tempfile


_KEY = re.compile(r'[0-9a-f]{64}')


def _encode(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()


def _file_digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def _case_sources(root, module):
    parts = module.split('.')
    if parts[0] != 'cases':
        return
    path = root
    for part in parts:
        path /= part
        if (init := path / '__init__.py').is_file():
            yield init
        elif (source := path.with_suffix('.py')).is_file():
            yield source
            return


def _dependencies(path, package, data):
    for node in ast.walk(ast.parse(data, filename=str(path))):
        match node:
            case ast.Import(names=names):
                yield from (item.name for item in names)
            case ast.ImportFrom(module=module, level=level, names=names):
                if level:
                    try:
                        module = resolve_name('.' * level + (module or ''), package)
                    except ImportError:
                        continue
                if module == 'cases' or module.startswith('cases.'):
                    yield module
                    yield from (f'{module}.{item.name}' for item in names if item.name != '*')
            # The lab locates case-local fixtures with Path(__file__).with_name(...).
            case ast.Call(
                func=ast.Attribute(
                    value=ast.Call(func=ast.Name(id='Path'), args=[ast.Name(id='__file__')], keywords=[]),
                    attr='with_name',
                ),
                args=[ast.Constant(value=str(name))], keywords=[],
            ):
                yield path.with_name(name)


def _valid_values(values):
    return isinstance(values, dict) and bool(values) and all(
        isinstance(case, str) and case.isidentifier()
        and isinstance(observations, dict) and observations
        and all(isinstance(label, str) and label for label in observations)
        for case, observations in values.items()
    )


def _unique_object(pairs):
    value = dict(pairs)
    if len(value) != len(pairs):
        raise ValueError('Duplicate JSON keys')
    return value


def _checksum(key, encoded):
    digest = hashlib.sha256(key.encode('ascii'))
    digest.update(encoded)
    return digest.hexdigest()


class Oracle:
    def __init__(self, directory: Path, root: Path, vanilla_sha: str, java: str,
                 rounds: int, tick_rate: int, processors: int, *, workload=None):
        self.directory = directory
        self.root = root
        harness = {path.name: _file_digest(path) for path in root.iterdir()
                   if path.suffix in {'.py', '.java'} and path.is_file()}
        self.inputs = (vanilla_sha, java, rounds, tick_rate, processors, harness)
        if workload is not None:
            self.inputs += (workload,)

    def key(self, cases: tuple[str, ...]) -> str:
        if any(not name.isidentifier() for name in cases):
            raise ValueError('Expected case module names')
        files = {}
        pending = [f'cases.{name}' for name in cases]
        seen = set()
        fixtures = set()
        while pending:
            module = pending.pop()
            if module in seen:
                continue
            seen.add(module)
            for path in _case_sources(self.root, module):
                relative = path.relative_to(self.root)
                name = relative.as_posix()
                if name in files:
                    continue
                data = path.read_bytes()
                files[name] = hashlib.sha256(data).hexdigest()
                for dependency in _dependencies(path, '.'.join(relative.parent.parts), data):
                    if isinstance(dependency, Path):
                        fixtures.add(dependency)
                    else:
                        pending.append(dependency)
        for path in fixtures:
            name = path.relative_to(self.root).as_posix()
            if name not in files and path.is_file():
                files[name] = _file_digest(path)
        return hashlib.sha256(_encode([self.inputs, cases, files])).hexdigest()

    def load(self, key: str, cases: tuple[str, ...]) -> dict[str, dict] | None:
        if not _KEY.fullmatch(key):
            return None
        try:
            entry = json.loads((self.directory / f'{key}.json').read_bytes(), object_pairs_hook=_unique_object)
            if not isinstance(entry, dict) or entry.keys() != {'key', 'checksum', 'values'} or entry['key'] != key:
                return None
            values = entry['values']
            if not _valid_values(values) or values.keys() != set(cases):
                return None
            if entry['checksum'] == _checksum(key, _encode(values)):
                return values
        except (OSError, ValueError, RecursionError):
            pass
        return None

    def save(self, key: str, values: dict) -> None:
        if not _KEY.fullmatch(key) or not _valid_values(values):
            raise ValueError('Expected an oracle key and nonempty observations per case')
        encoded = _encode(values)
        # The key and checksum are both hex; reuse the values bytes without re-encoding.
        header = f'{{"key":"{key}","checksum":"{_checksum(key, encoded)}","values":'.encode('ascii')
        self.directory.mkdir(parents=True, exist_ok=True)
        pending = tempfile.NamedTemporaryFile('wb', dir=self.directory, prefix='.oracle-', suffix='.tmp', delete=False)
        path = Path(pending.name)
        try:
            with pending:
                pending.write(header)
                pending.write(encoded)
                pending.write(b'}\n')
            path.replace(self.directory / f'{key}.json')
        finally:
            path.unlink(missing_ok=True)
