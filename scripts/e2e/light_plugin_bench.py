"""Run from any directory: python scripts/e2e/light_plugin_bench.py NEW_OUTPUT_DIR (JDK 17+)."""
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from datetime import datetime, timezone

root = Path(__file__).resolve().parents[2]
out = Path(sys.argv[1]).resolve()
out.mkdir(parents=True, exist_ok=False)
wrapper = root / ('gradlew.bat' if os.name == 'nt' else 'gradlew')
cp_log = subprocess.check_output([str(wrapper), ':platform:platform-bukkit:printTestClasspath', '--quiet'], cwd=root, text=True, errors='replace')
cp = next(line.split('=', 1)[1] for line in cp_log.splitlines() if line.startswith('TABOOLIB_TEST_CP='))
files = sorted((root/'common/common-light-plugin/src/main').rglob('*'))
jar_source = Path(__file__).with_name('LightPluginBench.java')
summary = {'started': datetime.now(timezone.utc).isoformat(), 'commit': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=root, text=True).strip(),
           'light_sources_sha256': {str(p.relative_to(root)): hashlib.sha256(p.read_bytes()).hexdigest() for p in files if p.is_file()}, 'runs': []}
java_bin = Path(os.environ['JAVA_HOME'])/'bin' if 'JAVA_HOME' in os.environ else None
cmd = lambda name: str(java_bin/name) if java_bin else name
with tempfile.TemporaryDirectory() as temp:
    scratch = Path(temp)
    # Argfiles avoid the Windows process command line limit on the full Bukkit test classpath.
    def args(name, values):
        path = scratch/name
        path.write_text('\n'.join('"'+str(v).replace('\\','/')+'"' for v in values), encoding='utf-8')
        return '@'+str(path)
    subprocess.run([cmd('javac'), args('compile.args', ['-encoding','UTF-8','-proc:none','-cp',cp,'-d',scratch,jar_source])], check=True)
    samples = [(10,20,False),(100,100,False),(300,300,False),(100,5,True)]
    for fork in range(3):
        for n,reloads,fanout in samples[fork:]+samples[:fork]:
            label=f'{n}-{"fanout" if fanout else "independent"}-{fork+1}'
            with tempfile.TemporaryDirectory(dir=scratch) as cwd:
                launch=args('run.args',['-Xms256m','-Xmx768m','-cp',str(scratch)+os.pathsep+cp,'LightPluginBench',n,reloads,str(fanout).lower(),out/(label+'.csv')]);
                proc=subprocess.run([cmd('java'),launch],cwd=cwd,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=240)
                text=proc.stdout.decode('utf-8','replace'); (out/(label+'.log')).write_bytes(proc.stdout)
                if proc.returncode: raise RuntimeError(label+' failed:\n'+text[-4000:])
                marker=re.search(r'BENCH refs=(\d+) live=(\d+) staged=(\d+) jvm=(\S+) heap=(\d+)',text)
                if not marker: raise RuntimeError('Missing measurement: '+label)
                refs,live,staged,jvm,heap=marker.groups()
                summary['runs'].append(dict(label=label,n=n,reloads=reloads,fanout=fanout,fork=fork+1,refs=int(refs),live=int(live),staged=int(staged),jvm=jvm,heap=int(heap)))
                (out/'runs.json').write_text(json.dumps(summary,indent=2),encoding='utf-8');print('PASS',label,marker.group(),flush=True)
