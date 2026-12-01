import hashlib
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import release

class ReleaseSigningTests(unittest.TestCase):
    def test_release_checks_key_before_any_build_or_repin(self):
        from argparse import Namespace
        with patch.object(release, 'verify_signing_identity', side_effect=ValueError('mismatch')), patch.object(release, 'run') as run:
            with self.assertRaises(ValueError):
                release.build(Namespace(java_home=Path('jdk'), signing_dir=Path('key')))
            run.assert_not_called()

    def test_existing_matching_key_required(self):
        cert=b'public certificate fixture'
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);keydir=root/'keys';keydir.mkdir()
            host=root/'dex/app/src/main/java/com/xayah/dex/AppListReturn.java';host.parent.mkdir(parents=True)
            host.write_text('CERT="'+hashlib.sha256(cert).hexdigest()+'"', encoding='utf8')
            for name in ['webview-release.p12','password']:(keydir/name).write_text('fixture', encoding='utf8')
            before=host.read_bytes()
            with patch.object(release,'ROOT',root), patch.object(release.subprocess,'check_output',return_value=cert) as command:
                release.verify_signing_identity(root/'jdk',keydir)
                self.assertIn('-storepass:file', command.call_args[0][0])
                command.return_value=b'other certificate'
                with self.assertRaisesRegex(ValueError,'mismatch'):release.verify_signing_identity(root/'jdk',keydir)
                self.assertEqual(host.read_bytes(),before)
                command.reset_mock();(keydir/'password').unlink()
                with self.assertRaisesRegex(ValueError,'missing'):release.verify_signing_identity(root/'jdk',keydir)
                command.assert_not_called()

if __name__=='__main__':unittest.main()
