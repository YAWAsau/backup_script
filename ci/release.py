"""Local release entry point: snapshot, ordered build, and reviewed APK packaging."""
from pathlib import Path
import argparse,hashlib,json,os,re,subprocess,sys
ROOT=Path(__file__).resolve().parent.parent
ARTIFACTS={'tools/classes.dex','tools/speednative','webview/embedded/speedbackup-webview.apk','webview/embedded/metadata.json'}
def digest(data):return hashlib.sha256(data).hexdigest()
def inventory():
    names=set(json.loads((ROOT/'source-package.json').read_text(encoding='utf8'))['files'])|ARTIFACTS
    for name in names:
        if name.startswith(('/', '\\')) or '..' in Path(name).parts:raise ValueError('Unsafe inventory path')
    return names
def snapshot(target):
    if target.exists():raise ValueError('Baseline already exists')
    hashes={n:digest((ROOT/n).read_bytes()) for n in sorted(inventory())}
    target.parent.mkdir(parents=True,exist_ok=True);target.write_text(json.dumps(hashes,indent=2)+'\n',encoding='utf8')
def run(command,log):
    print('Running',log.name,flush=True)
    with log.open('w',encoding='utf8') as out:subprocess.run(command,cwd=ROOT,stdout=out,stderr=subprocess.STDOUT,check=True)
def verify_signing_identity(java_home,signing_dir):
    # Release builds must reuse the pinned identity, before configure_signing can repin it.
    signing_dir=signing_dir.resolve()
    key=signing_dir/'webview-release.p12';password=signing_dir/'password'
    if not key.is_file() or not password.is_file():raise ValueError('Release signing identity missing; restore the original key and password')
    pins=re.findall(r'CERT="([0-9a-f]{64})"',(ROOT/'dex/app/src/main/java/com/xayah/dex/AppListReturn.java').read_text(encoding='utf8'))
    if len(pins)!=1:raise ValueError('Missing or ambiguous release certificate pin')
    keytool=java_home.resolve()/'bin'/('keytool.exe' if os.name=='nt' else 'keytool')
    certificate=subprocess.check_output([str(keytool),'-exportcert','-keystore',str(key),'-storepass:file',str(password),'-alias','webview'])
    if digest(certificate)!=pins[0]:raise ValueError('Release signing certificate mismatch; use the original signing directory. Source pin was not changed.')

def build(args):
    verify_signing_identity(args.java_home,args.signing_dir)
    args.logs.mkdir(parents=True,exist_ok=True)
    command=['pwsh','-NoProfile','-File',str(ROOT/'build.ps1'),'-JavaHome',str(args.java_home.resolve()),'-SigningDir',str(args.signing_dir.resolve()),'-Offline']
    if args.license_metadata:
        command+=['-WebviewLicenseMetadata',str(args.license_metadata[0].resolve()),'-DexLicenseMetadata',str(args.license_metadata[1].resolve())]
    run(command,args.logs/'components-build.log')
    verify(args)
def verify(args):
    args.logs.mkdir(parents=True,exist_ok=True)
    run([sys.executable,'-X','utf8',str(ROOT/'ci/check_repository.py'),'check'],args.logs/'repository-build.log')
    # Packaging rejects stale build evidence even if an old log says PASS.
    (args.logs/'verified-hashes.json').write_text(json.dumps({n:digest((ROOT/n).read_bytes()) for n in sorted(inventory())}),encoding='utf8')
def review(args):
    before={n:digest((ROOT/n).read_bytes()) for n in inventory()}
    if args.output.exists():raise ValueError('Review output already exists')
    command=[str(args.claude_exe.resolve()),'-p','--model','sonnet','--effort','medium','--safe-mode','--tools','Read,Grep,Glob','--allowedTools','Read,Grep,Glob','--permission-mode','dontAsk','--output-format','json','--no-session-persistence']
    result=subprocess.run(command,input=args.prompt.read_text(encoding='utf8'),text=True,encoding='utf8',capture_output=True,cwd=ROOT,check=True,env={**os.environ,'CLAUDE_CODE_MAX_OUTPUT_TOKENS':'6000'})
    data=json.loads(result.stdout)
    after={n:digest((ROOT/n).read_bytes()) for n in inventory()}
    if after!=before:raise ValueError('Sources changed during review')
    data['_reviewed_hashes']=before
    args.output.write_text(json.dumps(data,ensure_ascii=False,indent=2)+'\n',encoding='utf8')
    print(data.get('result',''),flush=True)
def package(args):
    verified=json.loads((args.logs/'verified-hashes.json').read_text(encoding='utf8'))
    current={n:digest((ROOT/n).read_bytes()) for n in inventory()}
    if current!=verified:raise ValueError('Sources/artifacts changed since verified build')
    for path in args.review:
        review=json.loads(path.read_text(encoding='utf8'))
        if review.get('is_error') or not re.match(r'^\s*(?:\*\*)?APPROVED\b',review.get('result','')) or review.get('permission_denials'):
            raise ValueError('Review must be successful and explicitly APPROVED')
        if review.get('_reviewed_hashes')!=current:raise ValueError('Review belongs to another source snapshot')
    version=(ROOT/'VERSION').read_text().strip()
    apk=(ROOT/'webview/embedded/speedbackup-webview.apk').read_bytes()
    args.output.mkdir(parents=True,exist_ok=True)
    target=args.output/f'SpeedBackup-{version}.apk'
    with target.open('xb') as out:out.write(apk)
    print(target,digest(apk),flush=True)
def main():
    parser=argparse.ArgumentParser();sub=parser.add_subparsers(dest='command',required=True)
    p=sub.add_parser('snapshot');p.add_argument('--output',type=Path,required=True)
    p=sub.add_parser('build');p.add_argument('--logs',type=Path,required=True);p.add_argument('--java-home',type=Path,required=True);p.add_argument('--signing-dir',type=Path,required=True);p.add_argument('--license-metadata',type=Path,nargs=2)
    p=sub.add_parser('review');p.add_argument('--claude-exe',type=Path,required=True);p.add_argument('--prompt',type=Path,required=True);p.add_argument('--output',type=Path,required=True)
    p=sub.add_parser('verify');p.add_argument('--logs',type=Path,required=True)
    p=sub.add_parser('package');p.add_argument('--logs',type=Path,required=True);p.add_argument('--review',type=Path,action='append',required=True);p.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    if args.command=='snapshot':snapshot(args.output)
    elif args.command=='build':build(args)
    elif args.command=='review':review(args)
    elif args.command=='verify':verify(args)
    else:package(args)
if __name__=='__main__':main()
