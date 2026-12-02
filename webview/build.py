from pathlib import Path
import argparse
import subprocess,os,json,hashlib,zipfile,re,sys,shutil
parser=argparse.ArgumentParser()
parser.add_argument('--online', action='store_true', help='Allow Gradle to resolve missing APK dependencies')
options=parser.parse_args()
S=Path(__file__).resolve().parent
sdk=Path(os.environ.get('ANDROID_HOME',str(Path.home()/'AppData/Local/Android/Sdk')))
os.environ['ANDROID_HOME']=str(sdk)
jdk=Path(os.environ.get('JAVA_HOME','C:/Program Files/Android/Android Studio/jbr'))
bt=sdk/'build-tools/37.0.0';jar=sdk/'platforms/android-36/android.jar'
out=S/'out';out.mkdir(exist_ok=True)
keydir=Path(os.environ.get('SPEEDBACKUP_SIGNING_DIR',str(Path.home()/'.codex/speedbackup-signing')));keydir.mkdir(exist_ok=True,parents=True)
password=keydir/'password';key=keydir/'webview-release.p12'
def run(args):
 r=subprocess.run([str(a) for a in args],capture_output=True)
 if r.returncode:raise RuntimeError(r.stderr.decode(errors='replace')+r.stdout.decode(errors='replace'))
 return r.stdout.decode(errors='replace')
embedded=S/'embedded';embedded.mkdir(exist_ok=True)
inputs=['../dex/release-version.properties','build.py','gradlew','gradlew.bat','MainActivity.java','AndroidManifest.xml','build.gradle.kts','settings.gradle.kts','gradle.properties','app/build.gradle.kts','gradle/wrapper/gradle-wrapper.properties','gradle/wrapper/gradle-wrapper.jar']
inputs += [p.relative_to(S).as_posix() for base in ['res','app/src','third_party'] for p in sorted((S/base).rglob('*')) if p.is_file()]
inputs += ['../dex/app/src/main/java/com/xayah/dex/' + name for name in ['SpeedBackupIcons.java','UnixHttpConnection.java']]
inputs += ["../start.sh","../backup_settings.json"] + ["../tools/"+n for n in ["speednative","classes.dex","tools.sh","busybox","cmd","dex_check.sh","find","keycheck","smbclient","soc.json","tar","zstd"]]
source_hashes={n:hashlib.sha256((S/n).read_bytes()).hexdigest() for n in inputs}
properties = dict(line.split('=', 1) for line in
                  (S.parent/'dex/release-version.properties').read_text().splitlines()
                  if line.strip() and not line.startswith('#'))
release = properties['build']
delivery = out / ('SpeedBackup-' + release + '.apk')

# Source exports include the runtime Dex even when local Gradle build receipts
# are absent. Check the version marker in the actual binary to be packaged.
sys.path.insert(0, str(S.parent/'ci'))
from check_dex_apk import dex_strings
from runtime_hashes import MANIFEST, parse_manifest, verify_apk, verify_files
runtime_hashes = parse_manifest(MANIFEST.read_bytes())
verify_files(S.parent/'tools', runtime_hashes)
marker = f"{properties['version']} build={release}"
if marker not in dex_strings((S.parent/'tools/classes.dex').read_bytes()):
 raise RuntimeError(f'Backend DEX does not match {marker}. Run the root build.ps1 with -JavaHome to rebuild.')

def apk_version(apk):
 badging=run([bt/'aapt2.exe','dump','badging',apk])
 match=re.search(r"^package: name='io\.github\.yawasau\.speedbackup\.webview' versionCode='([0-9]+)' versionName='([^']+)'",badging,re.M)
 if not match or match.groups() != (properties['versionCode'], release):
  raise RuntimeError(f'APK manifest does not match {release} ({properties["versionCode"]})')
 with zipfile.ZipFile(apk) as archive:
  verify_apk(archive, runtime_hashes)
 return int(match.group(1))

pinned=re.search(r'CERT="([0-9a-f]{64})"',(S.parent/'dex/app/src/main/java/com/xayah/dex/AppListReturn.java').read_text()).group(1)
if not key.exists():
 apk=embedded/'speedbackup-webview.apk';meta=json.loads((embedded/'metadata.json').read_text())
 if meta['sources']!=source_hashes or meta['apk_sha256']!=hashlib.sha256(apk.read_bytes()).hexdigest():raise RuntimeError('Embedded APK is stale; rebuild with the release signing identity')
 verify=run([jdk/'bin/java.exe','-jar',bt/'lib/apksigner.jar','verify','--verbose','--print-certs',apk])
 cert=next(l.rsplit(': ',1)[1] for l in verify.splitlines() if 'certificate SHA-256 digest:' in l)
 if cert!=pinned:raise RuntimeError('Embedded APK signing identity mismatch')
 apk_version(apk)
 shutil.copyfile(apk, delivery)
 print('Verified signed standalone APK', delivery)
 sys.exit(0)
# Compose dependencies are shrunk with R8; private signing stays outside Gradle.
os.environ['JAVA_HOME']=str(jdk)
gradle=[S/'gradlew.bat','-p',S,':app:assembleRelease','--console=plain']
if not options.online:
 gradle.append('--offline')
run(gradle)
unsigned=S/'app/build/outputs/apk/release/app-release-unsigned.apk'
aligned=out/'aligned.apk'
run([bt/'zipalign.exe','-f','4',unsigned,aligned])
apk=out/'speedbackup-webview.apk'
run([jdk/'bin/java.exe','-jar',bt/'lib/apksigner.jar','sign','--ks',key,'--ks-key-alias','webview','--ks-pass','file:'+str(password),'--out',apk,aligned])
verify=run([jdk/'bin/java.exe','-jar',bt/'lib/apksigner.jar','verify','--verbose','--print-certs',apk]);(out/'verify.txt').write_text(verify)
cert=next(l.rsplit(': ',1)[1] for l in verify.splitlines() if 'certificate SHA-256 digest:' in l)
import re
pinned=re.search(r'CERT="([0-9a-f]{64})"',(S.parent/'dex/app/src/main/java/com/xayah/dex/AppListReturn.java').read_text()).group(1)
if cert!=pinned:raise RuntimeError('Signing certificate differs from pinned Dex identity; do not publish')
meta={'sources':source_hashes,'version':apk_version(apk),'protocol':1,'package':'io.github.yawasau.speedbackup.webview','certificate_sha256':cert,'apk_sha256':hashlib.sha256(apk.read_bytes()).hexdigest()}
(out/'metadata.json').write_text(json.dumps(meta,indent=2)+'\n')
shutil.copyfile(apk,embedded/apk.name);shutil.copyfile(out/'metadata.json',embedded/'metadata.json')
shutil.copyfile(apk, delivery)
print('Signed standalone APK', delivery, 'bytes', delivery.stat().st_size, 'SHA256', meta['apk_sha256'])
