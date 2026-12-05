package io.github.yawasau.speedbackup.webview;

import com.xayah.dex.UnixHttpConnection;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** Authenticated loopback transport. Never accepts redirects or arbitrary URLs. */
final class NativeApi implements AutoCloseable {
    static final int MAX_BYTES = 8 * 1024 * 1024;
    final String origin;
    final String identity;
    private final String token;
    private final Set<HttpURLConnection> active = new HashSet<>();
    private boolean closed;
    volatile java.util.function.Consumer<String> diagnostic;

    NativeApi(String address) {
        try {
            URI uri = new URI(address);
            if (!"unix".equals(uri.getScheme()) || uri.getHost()==null || !uri.getHost().matches("sb-ui-[0-9a-f]{64}")
                    || uri.getPort() != -1 || uri.getRawUserInfo() != null
                    || !"/".equals(uri.getRawPath()) || uri.getRawQuery() != null
                    || uri.getRawFragment() == null || !uri.getRawFragment().matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Invalid local session");
            origin = "unix://" + uri.getHost();
            token = uri.getRawFragment();
            identity = origin + "#" + token;
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException("Invalid local session", e);
        }
    }

    NativeApi fork() { NativeApi api=new NativeApi(origin + "/#" + token);api.diagnostic=diagnostic;return api; }

    void exportDiagnostics(java.io.OutputStream out, String source) throws IOException {
        HttpURLConnection c=new UnixHttpConnection(origin+"/api/diagnostic-export");
        synchronized(this){if(closed)throw new IOException("Session closed");active.add(c);}
        try {
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(5000);c.setReadTimeout(30000);
            c.setRequestProperty("X-SpeedBackup-Token",token);
            if(!source.isEmpty())c.setRequestProperty("X-SpeedBackup-Diagnostic-Archive",source);
            if(c.getResponseCode()!=200)throw new IOException("無法讀取完整除錯包，請重新進入日誌頁");
            long expected=c.getContentLengthLong();
            if(expected<=0||expected>1024L*1024*1024)throw new IOException("Invalid archive size");
            long total=0;byte[] buffer=new byte[65536];
            try(InputStream in=c.getInputStream()){int n;while((n=in.read(buffer))!=-1){total+=n;if(total>expected)throw new IOException("Archive length changed");out.write(buffer,0,n);}}
            if(total!=expected)throw new IOException("除錯包傳輸不完整");
            out.flush();
        } finally {synchronized(this){active.remove(c);}c.disconnect();}
    }

    String get(String route) throws IOException { return request(route, null); }
    String post(String route, String body) throws IOException {
        if (body == null) throw new IllegalArgumentException("Missing request body");
        return request(route, body);
    }

    private String request(String route, String body) throws IOException {
        return request(route, body, -1);
    }

    String sizes(long knownRevision) throws IOException {
        return request("sizes", null, knownRevision);
    }

    private String request(String route, String body, long knownRevision) throws IOException {
        if (route == null || !route.matches("[a-z][a-z0-9-]{0,63}"))
            throw new IllegalArgumentException("Invalid API route");
        final boolean trace = android.util.Log.isLoggable("SpeedBackupTiming", android.util.Log.DEBUG);
        if (trace) android.os.Trace.beginSection("NativeApi." + route);
        try {
            return requestUntraced(route, body, knownRevision);
        } finally {
            if (trace) android.os.Trace.endSection();
        }
    }

    private String requestUntraced(String route, String body, long knownRevision) throws IOException {
        final long started = android.os.SystemClock.elapsedRealtime();
        byte[] input = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        if (input != null && input.length > MAX_BYTES) throw new IOException("Request too large");
        HttpURLConnection connection = new UnixHttpConnection(origin + "/api/" + route);
        synchronized (this) {
            if (closed) { connection.disconnect(); throw new IOException("Session closed"); }
            active.add(connection);
        }
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            boolean monitor = "process-monitor".equals(route);
            int responseLimit = monitor ? 65536 : MAX_BYTES;
            connection.setConnectTimeout(monitor ? 2000 : 18000);
            connection.setReadTimeout(monitor ? 2000 : 18000);
            connection.setRequestProperty("X-SpeedBackup-Token", token);
            connection.setRequestProperty("Content-Type", "text/plain;charset=UTF-8");
            if ("sizes".equals(route)) connection.setRequestProperty("X-Size-Wait","1");
            if (knownRevision >= 0) connection.setRequestProperty("X-Size-Revision", Long.toString(knownRevision));
            connection.setRequestProperty("Cache-Control", "no-store");
            connection.setRequestMethod(input == null ? "GET" : "POST");
            if (input != null) {
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(input.length);
                try (java.io.OutputStream out = connection.getOutputStream()) { out.write(input); }
            }
            int status = connection.getResponseCode();
            // A root endpoint must never forward session credentials to another origin.
            if (status >= 300 && status < 400) throw new IOException("API redirect rejected");
            if (connection.getContentLengthLong() > responseLimit) throw new IOException("API response too large");
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            String text = stream == null ? "" : boundedRead(stream, responseLimit);
            synchronized (this) { if (closed) throw new IOException("Session closed"); }
            if (status < 200 || status >= 300) {
                if ("timeline".equals(route) && status == 409) {
                    String reason = timelineReason(text);
                    android.util.Log.w("SpeedBackupNative", "timeline catalog rejected: " + reason);
                    if (diagnostic != null) diagnostic.accept("native-transport:timeline:409:" + reason);
                }
                throw new ApiFailure(status, text);
            }
            return text;
        } catch (IOException e) {
            java.util.function.Consumer<String> sink=diagnostic;
            if(sink!=null&&!"diagnostic".equals(route))try{sink.accept("native-transport:"+route+":"+(e instanceof UnixHttpConnection.TransportFailure?((UnixHttpConnection.TransportFailure)e).detail:e instanceof ApiFailure?Integer.toString(((ApiFailure)e).status):e.getClass().getSimpleName()));}catch(RuntimeException ignored){}
            throw e;
        } finally {
            synchronized (this) { active.remove(connection); }
            connection.disconnect();
            if(android.util.Log.isLoggable("SpeedBackupTiming",android.util.Log.DEBUG))
                android.util.Log.d("SpeedBackupTiming", "api="+route+" elapsedMs="+(android.os.SystemClock.elapsedRealtime()-started));
        }
    }

    // Refresh requests verification; it must not gate observation of existing metadata.
    void observeRemoteHealth(java.util.function.Consumer<String> event) throws IOException {
        try { post("remote-refresh", ""); }
        catch(IOException error) {
            if(diagnostic!=null)diagnostic.accept("health-refresh:"+error.getClass().getSimpleName());
        }
        remoteHealth(event);
    }

    void remoteHealth(java.util.function.Consumer<String> event) throws IOException {
        HttpURLConnection c=new UnixHttpConnection(origin+"/api/remote-health");
        synchronized(this){if(closed)throw new IOException("Session closed");active.add(c);}
        try {
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(5000);c.setReadTimeout(0);
            c.setRequestProperty("X-SpeedBackup-Token",token);
            if(c.getResponseCode()!=200)throw new IOException("Health stream unavailable");
            try(java.io.Reader reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8))){
                StringBuilder line=new StringBuilder();int value;
                while((value=reader.read())!=-1){
                    // Wi-Fi metadata alone allows 4 KiB; include all daemon rows and display fields.
                    if(line.length()>16*1024)throw new IOException("Health event too large");
                    if(value=='\n'){if(line.length()>0)event.accept(line.toString());line.setLength(0);}else line.append((char)value);
                }
            }
            throw new IOException("Health stream closed");
        }finally{synchronized(this){active.remove(c);}c.disconnect();}
    }

    void followSpeedTest(java.util.function.Consumer<String> event) throws InterruptedException {
        long delayMs = 250;
        while (true) {
            synchronized (this) { if (closed) return; }
            try {
                speedTestStream(event);
            } catch (IOException disconnected) {
                // Refresh once after a failed connection or an orderly EOF.
            }
            synchronized (this) { if (closed) return; }
            try {
                event.accept(get("speedtest"));
                delayMs = 250;
            } catch (IOException unavailable) {
                delayMs = Math.min(4000, delayMs * 2);
            }
            synchronized (this) {
                if (closed) return;
                wait(delayMs);
            }
        }
    }

    private void speedTestStream(java.util.function.Consumer<String> event) throws IOException {
        HttpURLConnection c=new UnixHttpConnection(origin+"/api/speedtest-stream");
        synchronized(this){if(closed)throw new IOException("Session closed");active.add(c);}
        try {
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(5000);c.setReadTimeout(0);
            c.setRequestProperty("X-SpeedBackup-Token",token);
            if(c.getResponseCode()!=200)throw new IOException("SpeedTest stream unavailable");
            try(java.io.Reader reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8))){
                StringBuilder line=new StringBuilder();int value;
                while((value=reader.read())!=-1){
                    if(line.length()>32*1024)throw new IOException("SpeedTest event too large");
                    if(value=='\n'){if(line.length()>0)event.accept(line.toString());line.setLength(0);}else line.append((char)value);
                }
            }
        }finally{synchronized(this){active.remove(c);}c.disconnect();}
    }

    // Event-driven Rust discovery stream. No LAN sockets, DNS or credentials here.
    void discovery(String id, boolean fresh, java.util.function.Consumer<String> event) throws IOException {
        if(!id.matches("[0-9a-f]{32}"))throw new IOException("Invalid discovery id");
        HttpURLConnection c=new UnixHttpConnection(origin+"/api/discovery");
        synchronized(this){if(closed){c.disconnect();throw new IOException("Session closed");}active.add(c);}
        try {
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(5000);c.setReadTimeout(18000);
            c.setRequestProperty("X-SpeedBackup-Token",token);c.setRequestProperty("Content-Type","text/plain;charset=UTF-8");
            c.setRequestMethod("POST");c.setDoOutput(true);
            byte[] body=("{\"id\":\""+id+"\",\"fresh\":"+fresh+"}").getBytes(StandardCharsets.UTF_8);c.setFixedLengthStreamingMode(body.length);
            try(java.io.OutputStream out=c.getOutputStream()){out.write(body);}
            int status=c.getResponseCode();if(status!=200)throw new ApiFailure(status,"Discovery unavailable");
            try(java.io.Reader reader=new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8))){
                StringBuilder line=new StringBuilder();int total=0;int value;
                while((value=reader.read())!=-1){
                    if(++total>16*1024*1024||line.length()>262144)throw new IOException("Discovery response too large");
                    if(value=='\n'){if(line.length()>0)event.accept(line.toString());line.setLength(0);}else line.append((char)value);
                }
                if(line.length()!=0)throw new IOException("Incomplete discovery event");
            }
        } finally {synchronized(this){active.remove(c);}c.disconnect();}
    }

    // Separate bounded binary transport; text APIs keep their smaller limit.
    void systemWallpaper(int userId, java.io.File target) throws IOException {
        if(userId<0 || userId>9999)throw new IOException("Invalid user");
        HttpURLConnection c=new UnixHttpConnection(origin+"/api/system-wallpaper");
        synchronized(this){if(closed){c.disconnect();throw new IOException("Session closed");}active.add(c);}
        try {
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);c.setConnectTimeout(5000);c.setReadTimeout(18000);
            c.setRequestProperty("X-SpeedBackup-Token",token);c.setRequestProperty("Content-Type","text/plain;charset=UTF-8");
            c.setRequestMethod("POST");c.setDoOutput(true);
            byte[] body=Integer.toString(userId).getBytes(StandardCharsets.UTF_8);c.setFixedLengthStreamingMode(body.length);
            try(java.io.OutputStream out=c.getOutputStream()){out.write(body);}
            int status=c.getResponseCode();if(status!=200)throw new ApiFailure(status,"System wallpaper unavailable");
            long size=c.getContentLengthLong();if(size<1 || size>32L*1024*1024)throw new IOException("Invalid wallpaper size");
            long total=0;
            try(InputStream in=c.getInputStream();java.io.OutputStream out=new java.io.FileOutputStream(target)){
                byte[] buffer=new byte[65536];for(int n;(n=in.read(buffer))!=-1;){total+=n;if(total>size)throw new IOException("Wallpaper too large");out.write(buffer,0,n);}
            }
            if(total!=size)throw new IOException("Incomplete wallpaper");
            synchronized(this){if(closed)throw new IOException("Session closed");}
        }finally{synchronized(this){active.remove(c);}c.disconnect();}
    }

    private static String boundedRead(InputStream stream, int limit) throws IOException {
        try (InputStream in = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[16384];
            for (int read; (read = in.read(buffer)) != -1;) {
                if (out.size() > limit - read) throw new IOException("API response too large");
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    @Override public void close() {
        HttpURLConnection[] connections;
        synchronized (this) {
            closed = true;
            notifyAll();
            connections = active.toArray(new HttpURLConnection[0]);
            active.clear();
        }
        for (HttpURLConnection connection : connections) connection.disconnect();
    }

    static String timelineReason(String body) {
        switch (body) {
            case "timeline selection unavailable": return "report-not-configured";
            case "timeline selection identity": return "report-identity";
            case "時間軸帳號選項讀取失敗；請重新同步後再設定跨帳號恢復。": return "account-options-prepare-failed";
            case "清單仍在變更，請稍後重試": return "catalog-changing";
            case "需要一般檔案": return "catalog-not-regular";
            case "清單格式不支援": return "catalog-format";
            case "清單過大": return "catalog-too-large";
            case "清單必須是 UTF-8": return "catalog-encoding";
            default:
                java.util.regex.Matcher errno = java.util.regex.Pattern.compile("\\(os error ([0-9]{1,5})\\)$").matcher(body);
                return errno.find() ? "catalog-errno-" + errno.group(1) : "unrecognized-backend-response";
        }
    }

    static final class ApiFailure extends IOException {
        final int status;
        ApiFailure(int status, String reason) {
            super(reason.isEmpty() ? "API request failed (" + status + ")" : reason.substring(0, Math.min(reason.length(), 8192)));
            this.status = status;
        }
    }
}
