"""Compile the production ambiguous-MOVE decision against a fake stat transport."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'dex/app/src/main/kotlin/com/xayah/dex/WebDavUtil.kt'


class MoveConfirmationTest(unittest.TestCase):
    def test_actual_decision(self):
        code = SOURCE.read_text(encoding='utf-8')
        start = code.index('    private fun mutationVerifiedAfterAmbiguous(')
        decision = code[start:code.index('    private fun move(', start)]
        fixture = '''
data class DavEntry(val length:Long, val etag:String, val isDirectory:Boolean=false)
var src:Pair<Int,DavEntry?>=404 to null
var dst:Pair<Int,DavEntry?>=200 to null
private fun isTransientWebDavCode(code:Int) = code in listOf(0, 503)
private fun infoLog(line:String) {}
private fun statDav(user:String, pass:String, url:String) = if(url=="part") src else dst
'''.replace('?>=', '?> = ') + decision + '''
fun main() {
    val known=DavEntry(4096, "\\\"staged-object\\\"")
    fun recovered(before:DavEntry=known) = mutationVerifiedAfterAmbiguous("", "", before, "part", "final", "MOVE", 503, null)
    dst=200 to known
    check(recovered())
    for (unknown in listOf(0, 401, 403, 500, 503)) { src=unknown to null; check(!recovered()) }
    src=200 to known; check(!recovered())
    src=404 to null
    for (validator in listOf("", "W/\\\"weak\\\"", "unquoted")) {
        val weak=DavEntry(4096,validator); dst=200 to weak; check(!recovered(weak))
    }
    dst=200 to known.copy(etag="\\\"old-object\\\""); check(!recovered())
    dst=200 to known.copy(length=4095); check(!recovered())
    dst=200 to known.copy(length=-1); check(!recovered(known.copy(length=-1)))
    dst=404 to null; check(!recovered())
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            kt = tmp / 'Fixture.kt'; kt.write_text(fixture, encoding='utf-8')
            jar = tmp / 'fixture.jar'
            compiler = shutil.which('kotlinc')
            if compiler:
                subprocess.run([compiler, str(kt), '-include-runtime', '-d', str(jar)], check=True)
                subprocess.run(['java', '-jar', str(jar)], check=True)
            else:
                # The app build already resolves this compiler and its runtime.
                cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'caches/modules-2/files-2.1'
                def dep(group, artifact, version):
                    return str(next((cache / group / artifact / version).glob(f'*/{artifact}-{version}.jar')))
                version = '2.4.21'
                deps = [dep('org.jetbrains.kotlin', a, version) for a in ('kotlin-compiler-embeddable', 'kotlin-stdlib', 'kotlin-reflect', 'kotlin-script-runtime')]
                deps += [dep('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.9.0'), dep('org.jetbrains', 'annotations', '26.0.2')]
                subprocess.run(['java', '-cp', os.pathsep.join(deps), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler', '-no-stdlib', '-no-reflect', '-classpath', deps[1], '-d', str(jar), str(kt)], check=True)
                subprocess.run(['java', '-cp', os.pathsep.join([str(jar), deps[1]]), 'FixtureKt'], check=True)


if __name__ == '__main__':
    unittest.main()
