package io.github.yawasau.speedbackup.webview;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** In-memory credentials scoped to the share URLs returned by one discovery request. */
final class DiscoveryCredentials {
    static final class Value {
        final String user;
        final String password;
        Value(String user, String password) { this.user = user; this.password = password; }
    }
    private final Set<String> urls = new HashSet<>();
    private Value value;
    void remember(Collection<String> resolvedUrls, String user, String password) {
        clear();
        urls.addAll(resolvedUrls);
        if (!urls.isEmpty()) value = new Value(user, password);
    }
    Value forUrl(String url) { return urls.contains(url) ? value : null; }
    void clear() { urls.clear(); value = null; }
}
