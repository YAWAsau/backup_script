from pathlib import Path
import re, shutil, subprocess, tempfile
r=Path(__file__).resolve().parents[1]
s=(r/'tools/tools.sh').read_text(encoding='utf8')
formatter=re.search(r"_size_format_awk='(.*?)\n'",s,re.S).group(1)
rows=[line.split('\t') for line in (r/'ci/fixtures/size_display.tsv').read_text().splitlines()]
awk=shutil.which('awk') or 'C:/Program Files/Git/usr/bin/awk.exe'
p=subprocess.run([awk,formatter+'\n{print human($0)}'],input='\n'.join(x[0] for x in rows)+'\n',text=True,capture_output=True,check=True)
assert p.stdout.splitlines()==[x[1] for x in rows],p.stdout
with tempfile.TemporaryDirectory() as d:
    exe=Path(d)/'display-test.exe'
    subprocess.run(['rustc','--edition=2021','--test',str(r/'rust/src/display_size.rs'),'-o',str(exe)],check=True)
    subprocess.run([str(exe)],check=True)
print('SIZE_FORMAT_PASS AWK/Rust shared22golden vectors')
