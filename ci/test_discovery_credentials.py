"""Exercise production transient credentials across multi-share selection boundaries."""
from pathlib import Path
import os,subprocess,tempfile
R=Path(__file__).resolve().parents[1]
source=R/'webview/app/src/main/java/DiscoveryCredentials.java'
discovery=(source.parent/'NativeDiscovery.kt').read_text(encoding='utf8')
editor=(source.parent/'NativeEditorPage.kt').read_text(encoding='utf8')
assert 'credentials.remember(resolvedUrls,user,password)' in discovery
assert 'credentials.forUrl(endpoint.url)' in discovery
assert 'closed=true\n        credentials.clear()' in discovery
assert 'val entered=scan.credentialsFor(endpoint)' in editor
assert 'val savedEndpoint=endpoint.url==value("${prefix}_url")' in editor
assert 'entered?.user?:if(savedEndpoint)value("${prefix}_remote_user") else ""' in editor
assert 'entered?.password?:if(savedEndpoint)value("${prefix}_remote_pass") else ""' in editor
probe='''package io.github.yawasau.speedbackup.webview;
import java.util.*;
public class CredentialsProbe {
 static void check(boolean b){if(!b)throw new AssertionError();}
 public static void main(String[] ignored){
  DiscoveryCredentials state=new DiscoveryCredentials();
  String a="smb://host/share-a/",b="smb://host/share-b/",other="smb://other/share-a/";
  ArrayList<String> urls=new ArrayList<>(Arrays.asList(a,b));
  state.remember(urls,"alice","test-password"); urls.clear();
  for(String url:Arrays.asList(a,b)){
   DiscoveryCredentials.Value v=state.forUrl(url);
   check(v!=null&&v.user.equals("alice")&&v.password.equals("test-password"));
  }
  check(state.forUrl(other)==null);check(state.forUrl("smb://host/unlisted/")==null);
  DiscoveryCredentials.Value captured=state.forUrl(a);state.clear();
  check(state.forUrl(a)==null&&captured.user.equals("alice"));
  state.remember(Arrays.asList(b),"bob","second-password");
  check(state.forUrl(a)==null&&state.forUrl(b).user.equals("bob"));
  state.remember(Collections.emptyList(),"unused","unused");check(state.forUrl(b)==null);
  check(new DiscoveryCredentials().forUrl(a)==null);
  System.out.println("DISCOVERY_CREDENTIALS_PASS shares/scope/clear/replacement/session");
 }
}'''
home=os.environ.get('JAVA_HOME');exe=lambda n:str(Path(home)/'bin'/(n+('.exe' if os.name=='nt' else ''))) if home else n
with tempfile.TemporaryDirectory() as d:
    p=Path(d)/'CredentialsProbe.java';p.write_text(probe,encoding='utf8')
    subprocess.run([exe('javac'),'-encoding','UTF-8','-d',d,str(source),str(p)],check=True)
    subprocess.run([exe('java'),'-cp',d,'io.github.yawasau.speedbackup.webview.CredentialsProbe'],check=True)
