"""Standalone Incision compatibility probes. No Gradle, network, server or agent."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


HERE = Path(__file__).resolve().parent
PREFIX = 'taboolib/module/incision/'
PACKAGES = ('annotation', 'api', 'dsl', 'gate')
JAVA = Path(os.environ['JAVA_HOME']) / 'bin' if 'JAVA_HOME' in os.environ else Path()
CACHE = Path(os.getenv('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches/modules-2/files-2.1'


def artifact(group, name, version):
    path = CACHE / group / name / version
    jars = list(path.glob(f'*/{name}-{version}.jar'))
    if len(jars) != 1:
        raise ValueError(f'Expected one cached {name}-{version}.jar under {path}, found {len(jars)}')
    return jars[0]


def kotlin(name):
    return artifact('org.jetbrains.kotlin', 'kotlin-' + name, '1.8.22')


def cp(*parts):
    return os.pathsep.join(map(str, parts))


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def source_hashes():
    return {name: digest(HERE / name) for name in ('JavaClient.java', 'KotlinClient.kt')}


def signatures(runtime):
    """Keep descriptors paired with declaring class and member, including $default."""
    if runtime.is_dir():
        files = [p.relative_to(runtime).as_posix() for p in (runtime / PREFIX).rglob('*.class')]
    else:
        with zipfile.ZipFile(runtime) as jar:
            files = jar.namelist()
    classes = sorted(f[:-6].replace('/', '.') for f in files if f.endswith('.class') and
                     f.startswith(tuple(PREFIX + p + '/' for p in PACKAGES)))
    if not classes:
        raise ValueError(f'No Incision API classes in {runtime}')
    result = {}
    for i in range(0, len(classes), 50):
        output = subprocess.check_output([JAVA / 'javap', '-protected', '-constants', '-s',
                                          '-classpath', runtime, *classes[i:i+50]], text=True)
        for line in output.splitlines():
            if line.endswith(' {'):
                public = line.startswith(('public ', 'protected '))
                if public:
                    result[line] = []
                    members = result[line]
            elif line.startswith('  public ') or line.startswith('  protected '):
                member = line.strip()
            elif line.startswith('    descriptor:') and public:
                members.append(member + ' ' + line.strip())
    if not result:
        raise ValueError('No public class declarations found in javap output')
    return result


def compare(before, after):
    failures = []
    for owner, members in before.items():
        if owner not in after:
            failures.append('missing/changed class: ' + owner)
            continue
        for member in sorted(set(members) - set(after[owner])):
            failures.append(f'removed or changed: {owner} {member}')
        for member in sorted(set(after[owner]) - set(members)):
            if ' abstract ' in member:
                failures.append(f'new abstract member: {owner} {member}')
    if failures:
        raise ValueError('\n'.join(failures))
    print(f'PASS ABI {len(before)} classes, {sum(map(len, before.values()))} members')


def compile_clients(runtime, output):
    # Compiler-only dependencies must never leak into the runtime or fixture classpath.
    compiler = cp(kotlin('compiler-embeddable'), kotlin('script-runtime'), kotlin('stdlib'),
                  artifact('org.jetbrains.kotlin', 'kotlin-reflect', '1.6.10'),
                  artifact('org.jetbrains.intellij.deps', 'trove4j', '1.0.20200330'),
                  artifact('org.jetbrains', 'annotations', '13.0'))
    api = cp(runtime, kotlin('stdlib'))
    with tempfile.TemporaryDirectory() as d:
        subprocess.run([JAVA / 'javac', '--release', '8', '-Xlint:all,-options', '-Werror', '-proc:none',
                        '-classpath', api, '-d', d, HERE / 'JavaClient.java'], check=True)
        subprocess.run([JAVA / 'java', '-cp', compiler, 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
                        '-no-stdlib', '-no-reflect', '-jvm-target', '1.8', '-Werror', '-classpath', api,
                        '-d', d, HERE / 'KotlinClient.kt'], check=True)
        with zipfile.ZipFile(output, 'x') as jar:
            for f in sorted(Path(d).rglob('*.class')):
                jar.writestr(zipfile.ZipInfo(f.relative_to(d).as_posix()), f.read_bytes())


def exercise(runtime, clients, label):
    for name in ('JavaClient', 'KotlinClient'):
        subprocess.run([JAVA / 'java', '-Xverify:all', '-cp', cp(clients, runtime, kotlin('stdlib')),
                        'compat.' + name, runtime], check=True)
    print(f'PASS {label}: Java + Kotlin on {runtime}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['freeze', 'check', 'abi'])
    parser.add_argument('snapshot', type=Path)
    parser.add_argument('runtime', type=Path, help='Incision classes directory or unrelocated JAR')
    args = parser.parse_args()
    runtime = args.runtime.resolve(strict=True)
    clients = args.snapshot / 'clients.jar'
    metadata = args.snapshot / 'snapshot.json'
    if args.mode == 'freeze':
        if args.snapshot.exists():
            raise ValueError(f'Refusing to replace an existing snapshot: {args.snapshot}')
        abi = signatures(runtime)
        with tempfile.TemporaryDirectory() as d:
            frozen = Path(d) / clients.name
            compile_clients(runtime, frozen)
            exercise(runtime, frozen, 'baseline')
            args.snapshot.mkdir(parents=True)
            clients.write_bytes(frozen.read_bytes())
        info = {'baseline': str(runtime), 'sha256': digest(clients), 'sources': source_hashes(), 'abi': abi}
        metadata.write_text(json.dumps(info, indent=2) + '\n', encoding='utf-8')
        print('Frozen clients SHA-256:', info['sha256'])
        return
    info = json.loads(metadata.read_text(encoding='utf-8'))
    compare(info['abi'], signatures(runtime))
    if args.mode == 'abi':
        return
    if digest(clients) != info['sha256']:
        raise ValueError('Frozen clients SHA-256 mismatch')
    exercise(runtime, clients, 'old binaries (no baseline runtime)')
    if source_hashes() != info['sources']:
        raise ValueError('Fixture sources changed; restore the exact sources used by freeze')
    with tempfile.TemporaryDirectory() as d:
        rebuilt = Path(d) / 'source.jar'
        compile_clients(runtime, rebuilt)
        exercise(runtime, rebuilt, 'unchanged source (-Werror)')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as error:
        sys.exit(f'FAIL: {error}')
