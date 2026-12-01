import importlib.util,json,tempfile,unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

spec=importlib.util.spec_from_file_location('release',Path(__file__).resolve().parents[1]/'release.py')
release=importlib.util.module_from_spec(spec);spec.loader.exec_module(release)

class ReleaseWorkflowTests(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory();self.root=Path(self.tmp.name)
        self.patch=patch.object(release,'ROOT',self.root);self.patch.start()
        files={'tools/tools.sh':'new','VERSION':'v2\n','versions.properties':'build=v2\n','source-package.json':json.dumps({'files':['tools/tools.sh','versions.properties','VERSION','source-package.json']}),'webview/embedded/metadata.json':json.dumps({'version':2})}
        for n in release.ARTIFACTS:files.setdefault(n,'artifact')
        for n,v in files.items():
            p=self.root/n;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(v)
        self.hashes={n:release.digest((self.root/n).read_bytes()) for n in release.inventory()}
        self.logs=self.root/'logs';self.logs.mkdir();(self.logs/'verified-hashes.json').write_text(json.dumps(self.hashes))
        self.review=self.root/'review.json';self.review.write_text(json.dumps({'result':'APPROVED','_reviewed_hashes':self.hashes}))
        self.args=SimpleNamespace(logs=self.logs,review=[self.review],output=self.root/'out')
    def tearDown(self):self.patch.stop();self.tmp.cleanup()
    def test_verified_apk_and_no_overwrite(self):
        release.package(self.args)
        self.assertEqual([p.name for p in self.args.output.iterdir()], ['SpeedBackup-v2.apk'])
        self.assertEqual((self.args.output/'SpeedBackup-v2.apk').read_bytes(), (self.root/'webview/embedded/speedbackup-webview.apk').read_bytes())
        with self.assertRaises(FileExistsError):release.package(self.args)
    def test_changed_sources_invalidate_build(self):
        (self.root/'tools/tools.sh').write_text('later edit')
        with self.assertRaisesRegex(ValueError,'verified build'):release.package(self.args)
    def test_review_must_match_snapshot(self):
        self.review.write_text(json.dumps({'result':'APPROVED','_reviewed_hashes':{}}))
        with self.assertRaisesRegex(ValueError,'source snapshot'):release.package(self.args)
    def test_failed_review_cannot_ship(self):
        self.review.write_text(json.dumps({'result':'NOT APPROVED','_reviewed_hashes':self.hashes}))
        with self.assertRaisesRegex(ValueError,'APPROVED'):release.package(self.args)
    def test_build_delegates_generation_and_license_import_to_root(self):
        args=SimpleNamespace(logs=self.logs,java_home=self.root/'java',signing_dir=self.root/'signing',license_metadata=[self.root/'ui.json',self.root/'dex.json'])
        with patch.object(release,'verify_signing_identity') as signer,patch.object(release,'run') as run,patch.object(release,'verify') as verify:
            release.build(args)
        signer.assert_called_once_with(args.java_home,args.signing_dir)
        run.assert_called_once();verify.assert_called_once_with(args)
        command=run.call_args.args[0]
        self.assertIn(str(self.root/'build.ps1'),command)
        self.assertEqual(command[command.index('-WebviewLicenseMetadata')+1],str(args.license_metadata[0].resolve()))
        self.assertEqual(command[command.index('-DexLicenseMetadata')+1],str(args.license_metadata[1].resolve()))
    def test_changed_apk_rejects_package(self):
        (self.root/'webview/embedded/speedbackup-webview.apk').write_bytes(b'changed after verification')
        with self.assertRaisesRegex(ValueError,'verified build'):release.package(self.args)
        self.assertFalse(self.args.output.exists())

    def test_missing_signer_stops_build(self):
        args=SimpleNamespace(java_home=self.root/'java',signing_dir=self.root/'absent')
        with patch.object(release,'run') as run:
            with self.assertRaisesRegex(ValueError,'signing identity missing'):release.build(args)
        run.assert_not_called()
if __name__=='__main__':unittest.main()
