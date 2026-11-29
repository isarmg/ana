#!/usr/bin/env python3
"""Bind the actual release runtime graph to its final staged native files."""
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import tarfile
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def clean_environment():
    return {key: value for key, value in os.environ.items()
            if not any(part in key.upper() for part in ('SIGNING', 'PASSWORD', 'PRIVATE_KEY', 'TOKEN', 'SECRET'))}


def run(command, cwd, environment):
    return subprocess.check_output(command, cwd=cwd, env=environment,
                                   stdin=subprocess.DEVNULL, timeout=1800).decode().strip()


@contextmanager
def release_tools(source=ROOT):
    directory = source / 'tools/release-support'
    scripts = directory / 'scripts'
    names = sorted(path.stem for path in scripts.glob('*.py'))
    if not names:
        raise ValueError('release support scripts are missing from the product source')
    previous_modules = {name: sys.modules.pop(name) for name in names if name in sys.modules}
    previous_path = sys.path[:]
    previous_bytecode = sys.dont_write_bytecode
    sys.path.insert(0, str(scripts))
    sys.dont_write_bytecode = True
    try:
        yield directory
    finally:
        sys.path[:] = previous_path
        sys.dont_write_bytecode = previous_bytecode
        for name in names:
            sys.modules.pop(name, None)
        sys.modules.update(previous_modules)


def exported_source(destination, revision, environment, paths=()):
    if not re.fullmatch('[0-9a-f]{40}', revision) or run(['git', 'rev-parse', 'HEAD'], ROOT, environment) != revision or run(['git', 'status', '--porcelain', '--untracked-files=all'], ROOT, environment):
        raise ValueError('runtime inventory requires the exact clean compiled source')
    archive = destination.parent / 'source.tar'
    run(['git', '-c', 'core.autocrlf=false', 'archive', '--format=tar', '--output', str(archive), revision, *paths], ROOT, environment)
    destination.mkdir(mode=0o700)
    with tarfile.open(archive) as source:
        for entry in source:
            path = PurePosixPath(entry.name)
            if path.is_absolute() or '..' in path.parts or not (entry.isdir() or entry.isfile()):
                raise ValueError('release source export contains an uncontrolled path')
            source.extract(entry, destination, filter='data')
    archive.unlink()
    return destination


@contextmanager
def exported_release_tools(revision, environment):
    with tempfile.TemporaryDirectory(prefix='ana-release-support-') as temporary:
        destination = Path(temporary).resolve(strict=True) / 'source'
        source = exported_source(destination, revision, environment, ('tools/release-support',))
        with release_tools(source) as tools:
            yield tools


def file_binding(stage, value):
    if set(value) != {'path', 'archive_entry'}:
        raise ValueError('runtime file binding differs from its current contract')
    path = PurePosixPath(value['path'])
    if path.is_absolute() or str(path) != value['path'] or '..' in path.parts or '\\' in value['path']:
        raise ValueError('runtime file binding must stay within the release stage')
    item = dict(value)
    if item['archive_entry'] is None:
        with (stage / str(path)).open('rb') as source:
            item['sha256'] = hashlib.file_digest(source, 'sha256').hexdigest()
    else:
        entry = PurePosixPath(item['archive_entry'])
        if entry.is_absolute() or str(entry) != item['archive_entry'] or '..' in entry.parts or '\\' in item['archive_entry']:
            raise ValueError('runtime archive entry must be canonical')
        with zipfile.ZipFile(stage / str(path)) as archive:
            with archive.open(item['archive_entry']) as source:
                item['sha256'] = hashlib.file_digest(source, 'sha256').hexdigest()
    return item


def generate(stage, *, product, version, revision, target, root_name,
             runtime_files, components=(), manifest_relative='Cargo.toml',
             additional_runtime_graphs=()):
    """Inventory the actual runtime files in the final mobile delivery."""
    stage = Path(stage).resolve(strict=True)
    environment = clean_environment()
    (stage / 'share').mkdir(mode=0o755, exist_ok=True)
    (stage / 'share').chmod(0o755)
    with tempfile.TemporaryDirectory(prefix=product + '-release-inventory-') as temporary, ExitStack() as tools:
        private = Path(temporary).resolve(strict=True)
        source = exported_source(private / 'source', revision, environment)
        tools.enter_context(release_tools(source))
        import sbom as producer
        import release_sbom as finalizer
        manifest = PurePosixPath(manifest_relative)
        if manifest.is_absolute() or str(manifest) != manifest_relative or '..' in manifest.parts or '\\' in manifest_relative:
            raise ValueError('release Cargo manifest must be within the exported source')
        bom = producer.produce_runtime_cargo_bom(source, source / manifest_relative,
            root_name, stage, 'runtime', [(source, revision)], target=target,
            environment=environment)
        runtime_bindings=[file_binding(stage,value) for value in runtime_files]
        all_components=list(components)
        normalized=json.loads(bom.read_text(encoding='utf-8'))
        if any(item.get('name')=='libsqlite3-sys' for item in normalized.get('components',[])):
            import sqlite_receipt as native
            all_components.append(native.record(source,stage,'runtime',files=runtime_bindings))
        root = normalized['metadata']['component']['bom-ref']
        receipt = {'format_version': 1,
                   'runtime_roots': [{'ref': root, 'files': runtime_bindings}],
                   'components': all_components}
        boms=[bom]
        for graph in additional_runtime_graphs:
            if set(graph)!={'bom','files'}:
                raise ValueError('additional runtime graph differs from its current contract')
            path=Path(graph['bom']).resolve(strict=True)
            if not path.is_relative_to(stage):
                raise ValueError('additional runtime graph must be in the final release stage')
            root=json.loads(path.read_text(encoding='utf-8'))['metadata']['component']['bom-ref']
            boms.append(path)
            receipt['runtime_roots'].append({'ref':root,'files':[
                file_binding(stage,value) for value in graph['files']]})
        receipt_path = private / 'external-components.json'
        receipt_path.write_text(json.dumps(receipt),encoding='utf-8')
        result = finalizer.finalize(stage, boms, receipt_path, product, version, revision, target)
    if run(['git', 'rev-parse', 'HEAD'], ROOT, environment) != revision or run(['git', 'status', '--porcelain', '--untracked-files=all'], ROOT, environment):
        raise ValueError('source changed while computing the release inventory')
    return result
