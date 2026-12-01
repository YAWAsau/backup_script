package com.xayah.dex;

import android.net.Uri;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.util.Objects;

/** Public encoded URI text for new backups and a reader for old AOSP reflection output. */
final class WifiUriAdapter extends TypeAdapter<Uri> {
    static final String UNSUPPORTED = "WIFI_URI_LEGACY_UNSUPPORTED";
    static final String UNREPRESENTABLE = "WIFI_URI_NOT_ROUNDTRIPPABLE";
    private static final String NOT_CACHED = "NOT CACHED";

    @Override public void write(JsonWriter out, Uri uri) throws IOException {
        String encoded = uri.toString();
        if (sameValue(uri, Uri.parse(encoded))) {
            out.value(encoded);
            return;
        }
        // A builder can retain component distinctions which disappear from
        // toString(), such as a present but empty query. Validate the fallback
        // before writing any part of this object.
        String scheme = uri.getScheme();
        String authority = uri.getEncodedAuthority();
        String path = uri.getEncodedPath();
        String query = uri.getEncodedQuery();
        String ssp = uri.getEncodedSchemeSpecificPart();
        String fragment = uri.getEncodedFragment();
        boolean hierarchical = uri.isHierarchical();
        Uri candidate = build(hierarchical, scheme, authority, path, query, ssp, fragment);
        if (!sameValue(uri, candidate)) throw new IllegalArgumentException(UNREPRESENTABLE);
        out.beginObject();
        if (scheme != null) out.name("scheme").value(scheme);
        if (hierarchical) {
            writePart(out, "authority", authority);
            writePart(out, "path", path);
            writePart(out, "query", query);
        } else {
            writePart(out, "ssp", ssp);
        }
        writePart(out, "fragment", fragment);
        out.endObject();
    }

    private static void writePart(JsonWriter out, String name, String encoded) throws IOException {
        out.name(name).beginObject();
        if (encoded != null) {
            out.name("encoded").value(encoded);
            if (NOT_CACHED.equals(encoded)) out.name("mCanonicalRepresentation").value(1);
        }
        out.endObject();
    }

    private static boolean sameValue(Uri a, Uri b) {
        return a.toString().equals(b.toString()) && a.isHierarchical() == b.isHierarchical()
                && Objects.equals(a.getScheme(), b.getScheme())
                && Objects.equals(a.getEncodedSchemeSpecificPart(), b.getEncodedSchemeSpecificPart())
                && Objects.equals(a.getEncodedAuthority(), b.getEncodedAuthority())
                && Objects.equals(a.getEncodedPath(), b.getEncodedPath())
                && Objects.equals(a.getEncodedQuery(), b.getEncodedQuery())
                && Objects.equals(a.getEncodedFragment(), b.getEncodedFragment());
    }

    private static Uri build(boolean hierarchical, String scheme, String authority, String path,
            String query, String ssp, String fragment) {
        Uri.Builder builder = new Uri.Builder().scheme(scheme).encodedFragment(fragment);
        if (hierarchical) builder.encodedAuthority(authority).encodedPath(path).encodedQuery(query);
        else builder.encodedOpaquePart(ssp);
        return builder.build();
    }

    @Override public Uri read(JsonReader in) throws IOException {
        if (in.peek() == JsonToken.STRING) return Uri.parse(in.nextString());
        JsonObject legacy = readObject(in, false);
        String raw = text(legacy, "uriString");
        if (legacy.has("cachedSsi") || legacy.has("cachedFsi")) {
            // Only StringUri has these index caches. Its uriString is final;
            // even the literal text "NOT CACHED" is a valid URI in this form.
            if (raw == null || legacy.has("cachedString")) throw invalid();
            verifyIndex(legacy, "cachedSsi", raw.indexOf(':'));
            verifyIndex(legacy, "cachedFsi", raw.indexOf('#', Math.max(0, raw.indexOf(':'))));
            return Uri.parse(raw);
        }
        if (raw != null && !NOT_CACHED.equals(raw) && legacy.size() == 1) return Uri.parse(raw);

        String scheme = text(legacy, "scheme");
        StringBuilder uri = new StringBuilder();
        if (scheme != null) uri.append(scheme).append(':');
        String cached;
        boolean hierarchical = legacy.has("authority") && legacy.has("path") && legacy.has("query") && legacy.has("fragment");
        String authority = null;
        String path = null;
        String query = null;
        String ssp;
        if (hierarchical) {
            if (legacy.has("cachedString")) throw invalid();
            cached = raw;
            authority = part(legacy, "authority");
            path = part(legacy, "path");
            query = part(legacy, "query");
            int sspStart = uri.length();
            if (authority != null) uri.append("//").append(authority);
            if (path != null) uri.append(path);
            if (query != null && !query.isEmpty()) uri.append('?').append(query);
            ssp = uri.substring(sspStart);
            if (legacy.has("ssp") && !ssp.equals(part(legacy, "ssp"))) throw invalid();
        } else if (scheme != null && legacy.has("ssp") && legacy.has("fragment") && !legacy.has("uriString")
                && !legacy.has("authority") && !legacy.has("path") && !legacy.has("query")) {
            cached = text(legacy, "cachedString");
            ssp = part(legacy, "ssp");
            if (ssp == null) throw invalid();
            uri.append(ssp);
        } else {
            throw invalid();
        }
        String fragment = part(legacy, "fragment");
        if (fragment != null && !fragment.isEmpty()) uri.append('#').append(fragment);
        String result = uri.toString();
        if (cached != null && !NOT_CACHED.equals(cached) && !cached.equals(result)) throw invalid();
        // Preserve component boundaries, including a builder's empty query
        // or a hierarchical URI with a scheme and an empty path ("foo:").
        Uri restored = build(hierarchical, scheme, authority, path, query, ssp, fragment);
        if (!restored.toString().equals(result) || restored.isHierarchical() != hierarchical
                || !Objects.equals(restored.getScheme(), scheme)
                || !Objects.equals(restored.getEncodedSchemeSpecificPart(), ssp)
                || !Objects.equals(restored.getEncodedAuthority(), authority)
                || !Objects.equals(restored.getEncodedPath(), path)
                || !Objects.equals(restored.getEncodedQuery(), query)
                || !Objects.equals(restored.getEncodedFragment(), fragment)) throw invalid();
        return restored;
    }

    private static String part(JsonObject uri, String name) {
        JsonElement value = uri.get(name);
        if (value == null || !value.isJsonObject()) throw invalid();
        JsonObject part = value.getAsJsonObject();
        String encoded = text(part, "encoded");
        String decoded = text(part, "decoded");
        String representation = text(part, "mCanonicalRepresentation");
        boolean path = name.equals("path");
        // Android 11–14 record whether encoded or decoded is authoritative.
        // Other releases use a reference-identity sentinel that old JSON
        // reduced to an ordinary string. Reject undecidable combinations.
        if (representation != null) {
            if ("1".equals(representation)) {
                if (decoded != null && !NOT_CACHED.equals(decoded) && !decoded.equals(Uri.decode(encoded))) throw invalid();
                return encoded;
            }
            if (!"2".equals(representation)) throw invalid();
            String canonical = Uri.encode(decoded, path ? "/" : null);
            if (encoded != null && !NOT_CACHED.equals(encoded) && !encoded.equals(canonical)) throw invalid();
            return canonical;
        }
        if (NOT_CACHED.equals(encoded) && NOT_CACHED.equals(decoded)) throw invalid();
        if (encoded != null && !NOT_CACHED.equals(encoded)) {
            if (decoded != null && !NOT_CACHED.equals(decoded) && !decoded.equals(Uri.decode(encoded))) throw invalid();
            return encoded;
        }
        if (decoded != null && !NOT_CACHED.equals(decoded)) return Uri.encode(decoded, path ? "/" : null);
        if (encoded == null && decoded == null) return null; // AOSP null Part, with null fields omitted.
        throw invalid();
    }

    private static void verifyIndex(JsonObject obj, String name, int expected) {
        String index = text(obj, name);
        if (obj.has(name) && !"-2".equals(index) && !Integer.toString(expected).equals(index)) throw invalid();
    }

    // Only two levels of legacy fields carry URI semantics. Read their types
    // strictly, reject duplicates and ignore only identified derived caches.
    private static JsonObject readObject(JsonReader in, boolean part) throws IOException {
        if (in.peek() != JsonToken.BEGIN_OBJECT) throw invalid();
        JsonObject fields = new JsonObject();
        in.beginObject();
        while (in.hasNext()) {
            String key = in.nextName();
            if (fields.has(key)) throw invalid();
            if ((part && key.equals("pathSegments")) || (!part &&
                    (key.equals("host") || key.equals("port") || key.equals("userInfo")))) {
                in.skipValue();
                fields.add(key, JsonNull.INSTANCE);
            } else if (!part && (key.equals("ssp") || key.equals("authority") || key.equals("path")
                    || key.equals("query") || key.equals("fragment"))) {
                fields.add(key, readObject(in, true));
            } else if ((!part && (key.equals("cachedSsi") || key.equals("cachedFsi")))
                    || (part && key.equals("mCanonicalRepresentation"))) {
                if (in.peek() != JsonToken.NUMBER) throw invalid();
                fields.addProperty(key, in.nextString());
            } else if ((!part && (key.equals("uriString") || key.equals("cachedString") || key.equals("scheme")))
                    || (part && (key.equals("encoded") || key.equals("decoded")))) {
                if (in.peek() == JsonToken.NULL) {
                    in.nextNull();
                    fields.add(key, JsonNull.INSTANCE);
                } else {
                    if (in.peek() != JsonToken.STRING) throw invalid();
                    fields.addProperty(key, in.nextString());
                }
            } else {
                throw invalid();
            }
        }
        in.endObject();
        return fields;
    }

    private static String text(JsonObject fields, String key) {
        JsonElement value = fields.get(key);
        return value == null || value.isJsonNull() ? null : value.getAsString();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException(UNSUPPORTED);
    }
}
