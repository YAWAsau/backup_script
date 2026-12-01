"""Exercise the production Rust partial-profile merge and its shell admission rules."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest

from archive_attempt_test import ROOT, function


class PartialProfileTest(unittest.TestCase):
    def test_partial_profile(self):
        src = (ROOT / 'rust/src/profile.rs').read_text(encoding='utf-8')
        # Compile the real ordered JSON representation and pure merge with the
        # host rustc. Android libc and the Android applet binary are not required.
        value = src[src.index('#[derive(Clone, Debug)]'):src.index('#[path = "json_parse.rs"]')]
        methods = src[src.index('impl V {'):src.index('fn alt(')]
        merge = src[src.index('fn merge_published_fields('):src.index('fn stage_published_fields(')]
        self.assertIn('Some("stage-published-fields") if args.len() == 8', src)
        checks = r'''
fn field(s: &str) -> V { V::String(s.into()) }
fn map(v: &[(&str, V)]) -> V {
    V::Object(v.iter().map(|(k,v)| (k.to_string(),v.clone())).collect())
}
fn fixture(new: bool) -> V {
    let version=if new {"new"} else {"old"};
    let bytes=if new {"20"} else {"10"};
    let app=map(&[("PackageName",field("com.q.app")),("apk_version",field(version)),
                  ("keystore",field(if new {"true"} else {"false"})),("app_state",field(version))]);
    let mut data=map(&[("Size",field(bytes)),("change_fingerprint",field(version)),("custom",field(version))]);
    if !new {data.put("archive_input_bytes",field("10"));}
    map(&[("Q",app),("user",data.clone()),("user_de",data),("Backup time",field(version))])
}
fn f<'a>(doc: &'a V,k: &str,v: &str)->Option<&'a str>{ doc.get(k)?.get(v)?.text() }
fn main() {
    let old=fixture(false); let new=fixture(true);
    let partial=merge_published_fields(old.clone(),&new,"Q","com.q.app"," apk user_de").unwrap();
    assert_eq!(f(&partial,"Q","apk_version"),Some("new")); assert_eq!(f(&partial,"Q","keystore"),Some("false"));
    assert_eq!(f(&partial,"Q","app_state"),Some("old")); assert_eq!(partial.get("Backup time").unwrap().text(),Some("old"));
    assert_eq!(partial.get("user").unwrap().emit(false,0),old.get("user").unwrap().emit(false,0));
    assert_eq!(f(&partial,"user_de","Size"),Some("20"));assert_eq!(f(&partial,"user_de","custom"),Some("old"));
    assert_eq!(f(&partial,"user_de","change_fingerprint"),Some("new"));assert_eq!(f(&partial,"user_de","archive_input_bytes"),None);
    let only_user=merge_published_fields(old.clone(),&new,"Q","com.q.app","user").unwrap();
    assert_eq!(f(&only_user,"Q","keystore"),Some("true"));assert_eq!(f(&only_user,"Q","apk_version"),Some("old"));
    for bad in ["","apk timeline","key/../../other"] {
        assert!(merge_published_fields(old.clone(),&new,"Q","com.q.app",bad).is_err());
    }
    assert!(merge_published_fields(obj(),&new,"Q","com.q.app","apk").is_err());
    assert!(merge_published_fields(old.clone(),&new,"Q","other.app","apk").is_err());
    let mut dup=old.clone(); if let V::Object(v)=&mut dup {v.push(("Q".into(),obj()));}
    assert!(merge_published_fields(dup,&new,"Q","com.q.app","apk").is_err());
}
'''
        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            source = tmp / 'fixture.rs'
            exe = tmp / ('fixture.exe' if os.name == 'nt' else 'fixture')
            source.write_text(value + methods + merge + checks, encoding='utf-8')
            subprocess.run(['rustc', '--edition', '2021', '-A', 'dead_code', str(source), '-o', str(exe)], check=True)
            subprocess.run([str(exe)], check=True)

    def test_shell_requires_known_seed_and_only_guard_failures(self):
        bash = shutil.which('bash') or str(Path(os.environ.get('ProgramFiles', '')) / 'Git/bin/bash.exe')
        harness = r'''
set -eu
TMPDIR=$PWD; _APP_CONFIRMED_FIELDS=' apk user_de'; _APP_GUARD_REJECTIONS=1
_backup_guard_invalid() { return 1; }; _remote_stream_fatal_active() { return 1; }; _speed_debug_log() { :; }
_appdetails_bundle_seed_state_file() { echo state; }; _appdetails_bundle_seed_app_list_file() { echo names; }
_appdetails_bundle_remote_json_path() { echo seed; }; _appdetails_bundle_mark_dirty() { echo dirty >> report; }
_speedscan_cmd() { [[ "$*" = 'profile stage-published-fields seed current Q com.q.app  apk user_de' ]]; }
printf 'Q\n' > .stream_failed; printf ok > seed; printf ok > current; printf 'ok\n' >state; printf 'Q\n' >names
_appdetails_stage_confirmed_siblings Q com.q.app current || exit 1
[[ $(cat report) = dirty ]] || exit 2
: > report
_APP_PARTIAL_UNCERTAIN=1; if _appdetails_stage_confirmed_siblings Q com.q.app current; then exit 3; fi; _APP_PARTIAL_UNCERTAIN=0
echo Q >> .stream_failed; if _appdetails_stage_confirmed_siblings Q com.q.app current; then exit 4; fi
printf 'Q\n' > .stream_failed; echo missing > state
if _appdetails_stage_confirmed_siblings Q com.q.app current; then exit 5; fi
echo ok > state; echo Other > names
if _appdetails_stage_confirmed_siblings Q com.q.app current; then exit 6; fi
echo Q > names; SPEEDBACKUP_STOP_REQUESTED=1
if _appdetails_stage_confirmed_siblings Q com.q.app current; then exit 7; fi
[[ ! -s report ]] || exit 8
'''
        with tempfile.TemporaryDirectory() as directory:
            subprocess.run([bash, '-s'], cwd=directory, input=(function('_appdetails_stage_confirmed_siblings') + harness).encode(), check=True)


if __name__ == '__main__':
    unittest.main()
