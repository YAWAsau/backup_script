"""Run the production path/diagnostic helper on a host JVM; no Android data involved."""
from pathlib import Path
import os, shutil, subprocess, tempfile
root=Path(__file__).resolve().parents[1]
java_home=os.environ.get('JAVA_HOME')
java=Path(java_home)/'bin' if java_home else Path(shutil.which('javac') or '').parent
if not java_home and not shutil.which('javac'):
    raise SystemExit('Timeline path tests require a JDK: set JAVA_HOME or add javac/java to PATH')
source=root/'dex/app/src/main/java/com/xayah/dex/TimelinePaths.java'
harness=r'''package com.xayah.dex;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
public class TimelinePathsTest {
 public static void main(String[] args) throws Exception {
  for(String user: new String[]{"0","10","999","21474"}) {
   for(String suffix:new String[]{"/.speedbackup/timeline","/.speedbackup_timeline"}) {
   File base=new File("/data/user/"+user+"/io.github.yawasau.speedbackup.webview/files"+suffix);
   String socket=TimelinePaths.socket(new File(base,"run-0123456789abcdef"));
   if(socket.getBytes(StandardCharsets.UTF_8).length>=108)throw new AssertionError(socket);
   }
  }
  File old=new File("/data/user/0/io.github.yawasau.speedbackup.webview/files/.speedbackup/timeline/run-8949037306973834390");
  if(!TimelinePaths.socket(old).endsWith(File.separator+"c"))throw new AssertionError("legacy directory lost");
  for(String prefix:new String[]{"x","界"}) {
   File tooLong=new File(args[0],prefix.repeat(108));
   try {TimelinePaths.socket(tooLong);throw new AssertionError("accepted overlong UTF-8 path");}
   catch(IOException expected){if(!expected.getMessage().equals("timeline_socket_path_too_long"))throw expected;}
  }
  boolean posix=FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
  if(posix) {
  File base=new File(args[0],"runs");Files.createDirectory(base.toPath());
  Set<String> names=new HashSet<>();
  for(int i=0;i<100;i++) {
   File work=TimelinePaths.createWork(base);
   if(!work.isDirectory()||!names.add(work.getName())||!work.getName().matches("run-[a-f0-9]{16}"))throw new AssertionError(work);
   if(!Files.getPosixFilePermissions(work.toPath()).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))throw new AssertionError("not private");
   Files.delete(work.toPath());
  }
  Files.delete(base.toPath());
  }
  if(!TimelinePaths.failureReason(new IOException("timeline_complete_freeze_required:native_freeze_uncertain")).contains(":native_freeze_uncertain"))throw new AssertionError("lost reason");
  for(String privateText:new String[]{"/private/account.db","timeline_bad:/private/account.db","timeline_bad:mail@example.com"})
   if(!TimelinePaths.failureReason(new IOException(privateText)).equals("IOException"))throw new AssertionError("private diagnostic leaked");
  System.out.println("TIMELINE_PATHS_PASS users=4 roots=2 overlongUtf8Rejected=true legacy=true privacy=true POSIX_creation_checked="+posix+"");
 }
}
'''
with tempfile.TemporaryDirectory(prefix='tl-') as temporary:
    base=Path(temporary); test=base/'TimelinePathsTest.java';test.write_text(harness,encoding='utf8')
    subprocess.run([str(java/'javac'),'-encoding','UTF-8','-d',temporary,str(source),str(test)],check=True)
    if os.environ.get('TIMELINE_TEST_EXPORT'):
        export=Path(os.environ['TIMELINE_TEST_EXPORT']);export.mkdir(parents=True,exist_ok=True)
        shutil.copy2(test,export/test.name)
        for compiled in base.rglob('*.class'):
            target=export/compiled.relative_to(base);target.parent.mkdir(parents=True,exist_ok=True);shutil.copy2(compiled,target)
    subprocess.run([str(java/'java'),'-cp',temporary,'com.xayah.dex.TimelinePathsTest',temporary],check=True)
