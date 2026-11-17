"""Validate Java 25/OpenJ9 hot-tier JIT and packaged MyBatis, with all networking disabled.

The probe requests hot optimization to exercise that compiler path deterministically;
the production runtime retains the default adaptive JIT policy.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import zipfile


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar',required=True,type=Path)
    parser.add_argument('--runtime-image',required=True)
    parser.add_argument('--work-dir',required=True,type=Path)
    parser.add_argument('--javac',default='javac')
    args=parser.parse_args()
    repo=Path(__file__).resolve().parents[1]
    work=args.work_dir.resolve()
    if work==repo or repo in work.parents:parser.error('Use a private work directory outside this checkout')
    if work.exists() and any(work.iterdir()):parser.error('Use an empty work directory to avoid mixing JIT evidence')
    work.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(args.jar) as archive:
        libs=[n for n in archive.namelist() if re.fullmatch(r'BOOT-INF/lib/mybatis-\d[^/]+\.jar',n)]
        if len(libs)!=1:raise RuntimeError('Expected one packaged MyBatis core JAR')
        library=work/Path(libs[0]).name
        library.write_bytes(archive.read(libs[0]))
    subprocess.run([args.javac,'-cp',str(library),'-d',str(work/'classes'),str(repo/'scripts/jvm/MyBatisJitProbe.java')],check=True)
    output=work/'probe.log'
    with output.open('wb') as out:
        result=subprocess.run(['docker','run','--rm','--network','none','--cpus','4','--memory','4g',
            '--mount',f'type=bind,source={work},target=/probe','--workdir','/probe','--entrypoint','java',
            args.runtime_image,'-Xms256m','-Xmx1g','-Xshareclasses:none','-Xjit:optlevel=hot,verbose={compileEnd},vlog=/probe/jit',
            '-cp',f'/probe/classes:/probe/{library.name}','org.apache.ibatis.scripting.xmltags.MyBatisJitProbe'],
            stdout=out,stderr=subprocess.STDOUT,timeout=180)
    text=output.read_text(encoding='utf-8',errors='replace')
    lines=[line for file in work.glob('jit*') if file.is_file() for line in file.read_text(encoding='utf-8',errors='replace').splitlines()]
    compiled=[line for line in lines if line.startswith('+') and 'org/apache/ibatis/' in line]
    optimized=[line for line in lines if line.startswith('+') and re.search(r'\((?:hot|very-hot|scorching)\)',line)]
    passed=result.returncode==0 and 'MYBATIS_JIT_PROBE_OK' in text and bool(compiled) and bool(optimized)
    evidence=dict(result='PASS' if passed else 'FAIL',exitCode=result.returncode,runtimeImage=args.runtime_image,
        jarSha256=hashlib.sha256(args.jar.read_bytes()).hexdigest(),mybatis=library.name,
        mybatisCompilations=len(compiled),optimizedCompilations=len(optimized),
        summary=[line for line in text.splitlines() if 'MYBATIS_JIT_PROBE_OK' in line])
    (work/'evidence.json').write_text(json.dumps(evidence,indent=2),encoding='utf-8')
    print(json.dumps(evidence),flush=True)
    if not passed:raise SystemExit(1)


if __name__=='__main__':main()
