package com.eda.mvp;

import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.ProjectionPayload;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.FullReferenceObservation;
import com.eda.platform.PlatformPlanningV2.Projection;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

/**
 * Structured, allowlisted read-only REST JSON source connector.
 * Enforces GET-only, no redirects, bounded response bytes, and strict scalar typing.
 */
public final class RestJsonSource {
    public static final int MAX_HTTP_BYTES = 4 * 1024 * 1024;
    private static final int MAX_NESTED_JSON_BYTES = 4096;
    private static final String PATH_PATTERN = "/[A-Za-z0-9/_.-]{0,255}";
    private static final String POINTER_PATTERN = "(/[A-Za-z0-9_.-]+)*";

    private static final ObjectMapper STRICT_JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS);

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public enum AuthMode { NONE, BEARER }

    public record Config(
            String scheme,
            String host,
            int port,
            String path,
            String itemsPointer,
            List<String> idFields,
            AuthMode authMode,
            String credentialRef
    ) {
        public Config {
            scheme = scheme == null ? "" : scheme.strip().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                throw new IllegalArgumentException("scheme must be http or https");
            }
            host = EndpointGuard.normalizeHost(host);
            if (port < 1 || port > 65535) throw new IllegalArgumentException("invalid port");
            path = (path == null || path.isBlank()) ? "/" : path.strip();
            if (!path.matches(PATH_PATTERN) || path.contains("..") || path.contains("//")) {
                throw new IllegalArgumentException("invalid REST path");
            }
            itemsPointer = (itemsPointer == null) ? "" : itemsPointer.strip();
            if (!itemsPointer.isEmpty() && !itemsPointer.matches(POINTER_PATTERN)) {
                throw new IllegalArgumentException("itemsPointer must be empty or RFC 6901 pointer like /items");
            }
            if (idFields == null || idFields.isEmpty() || idFields.size() > 4) {
                throw new IllegalArgumentException("1 to 4 idFields required");
            }
            List<String> cleanedIds = new ArrayList<>(idFields.size());
            Set<String> seen = new HashSet<>();
            for (String f : idFields) {
                String c = f == null ? "" : f.strip();
                if (c.isEmpty() || c.length() > 128) throw new IllegalArgumentException("invalid idField");
                if (!seen.add(c)) throw new IllegalArgumentException("duplicate idField");
                cleanedIds.add(c);
            }
            idFields = List.copyOf(cleanedIds);
            authMode = authMode == null ? AuthMode.NONE : authMode;
            if (authMode == AuthMode.BEARER) {
                EndpointGuard.validateCredentialRef(credentialRef);
            } else {
                if (credentialRef != null && !credentialRef.isBlank()) {
                    throw new IllegalArgumentException("credentialRef must be omitted when authMode is NONE");
                }
                credentialRef = null;
            }
        }

        public String containerKey() {
            return path;
        }

        public String digest() {
            var d = new ReceiverProtocol.Digester("eda-mvp-rest-source-v1");
            d.add(scheme);
            d.add(host);
            d.add(Integer.toString(port));
            d.add(path);
            d.add(itemsPointer);
            d.add(Integer.toString(idFields.size()));
            idFields.forEach(d::add);
            d.add(authMode.name());
            d.add(credentialRef);
            return d.finish();
        }
    }

    public record ConnectionCheck(boolean ok, String endpoint, int recordCount, List<String> sampleFields) {}

    private static JsonNode fetchArray(Config cfg, EndpointGuard guard) {
        EndpointGuard.PinnedEndpoint pinned = guard.checkHttpEndpoint(cfg.scheme(), cfg.host(), cfg.port());
        String targetHost = ("http".equals(cfg.scheme()) || EndpointGuard.isNumericIpLiteral(pinned.originalHost()))
                ? pinned.dialUriHost()
                : EndpointGuard.formatUriHost(pinned.originalHost());
        URI uri = URI.create(cfg.scheme() + "://" + targetHost + ":" + pinned.port() + cfg.path());
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET();
        if (cfg.authMode() == AuthMode.BEARER) {
            String token = guard.resolveSecret(cfg.credentialRef());
            builder.header("Authorization", "Bearer " + token);
        }
        byte[] raw;
        try {
            HttpResponse<InputStream> resp = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() != 200) {
                throw new IllegalArgumentException("REST endpoint returned HTTP " + resp.statusCode());
            }
            try (InputStream in = resp.body()) {
                raw = readBounded(in, MAX_HTTP_BYTES);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("REST request interrupted");
        } catch (IOException e) {
            throw new IllegalArgumentException("REST connection failed");
        }

        JsonNode root;
        try {
            root = STRICT_JSON.readTree(raw);
        } catch (IOException e) {
            throw new IllegalArgumentException("REST response is not valid JSON");
        }
        JsonNode target = cfg.itemsPointer().isEmpty() ? root : root.at(cfg.itemsPointer());
        if (target == null || !target.isArray()) {
            throw new IllegalArgumentException("JSON payload at pointer is not an array");
        }
        if (target.size() > PlatformPlanningV2.MAX_PROJECTION_KEYS) {
            throw new IllegalArgumentException("REST array exceeds MVP snapshot row cap");
        }
        return target;
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (n > maxBytes - out.size()) {
                throw new IllegalArgumentException("REST response exceeds 4 MiB safety cap");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    public static ConnectionCheck testConnection(Config cfg, EndpointGuard guard) {
        JsonNode array = fetchArray(cfg, guard);
        Set<String> fieldSet = new TreeSet<>();
        for (JsonNode item : array) {
            if (!item.isObject()) {
                throw new IllegalArgumentException("REST array item must be a JSON object");
            }
            for (String idField : cfg.idFields()) {
                JsonNode idVal = item.get(idField);
                if (idVal == null || idVal.isNull() || !idVal.isValueNode() || idVal.asText().isBlank()) {
                    throw new IllegalArgumentException("missing or blank idField in REST record: " + idField);
                }
            }
            item.fieldNames().forEachRemaining(fieldSet::add);
        }
        return new ConnectionCheck(
                true,
                cfg.scheme() + "://" + EndpointGuard.formatUriHost(cfg.host()) + ":" + cfg.port() + cfg.path(),
                array.size(),
                List.copyOf(fieldSet)
        );
    }

    public static FullReferenceObservation readObservation(
            String sourceId,
            String scopeKey,
            String resourceType,
            String registrationVersion,
            long ordinal,
            Config cfg,
            EndpointGuard guard
    ) {
        JsonNode array = fetchArray(cfg, guard);
        List<Entry> entries = new ArrayList<>(array.size());
        for (JsonNode item : array) {
            if (!item.isObject()) {
                throw new IllegalArgumentException("REST array item must be a JSON object");
            }
            String recordId = extractRecordKey(item, cfg.idFields());
            Map<String, CanonicalTypedValue> fields = new TreeMap<>();
            var it = item.fields();
            while (it.hasNext()) {
                var field = it.next();
                fields.put(field.getKey(), toTypedValue(field.getValue()));
            }
            entries.add(new Entry(
                    Key.resource(cfg.containerKey(), resourceType, recordId),
                    ProjectionPayload.encode(fields)
            ));
        }
        Projection projection = new Projection(entries);
        String revision = "rest-" + projection.digest().substring(0, 24);
        return new FullReferenceObservation(sourceId, scopeKey, registrationVersion, ordinal, revision, projection);
    }

    private static String extractRecordKey(JsonNode obj, List<String> idFields) {
        if (idFields.size() == 1) {
            JsonNode v = obj.get(idFields.get(0));
            if (v == null || v.isNull() || !v.isValueNode()) {
                throw new IllegalArgumentException("missing scalar idField: " + idFields.get(0));
            }
            String text = v.asText().strip();
            if (text.isEmpty()) throw new IllegalArgumentException("blank idField: " + idFields.get(0));
            return text;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < idFields.size(); i++) {
            JsonNode v = obj.get(idFields.get(i));
            if (v == null || v.isNull() || !v.isValueNode()) {
                throw new IllegalArgumentException("missing composite idField: " + idFields.get(i));
            }
            String part = v.asText().strip();
            if (part.isEmpty()) throw new IllegalArgumentException("blank composite idField: " + idFields.get(i));
            if (i > 0) sb.append('|');
            sb.append(part.length()).append(':').append(part);
        }
        return sb.toString();
    }

    static CanonicalTypedValue toTypedValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return new CanonicalTypedValue(Type.NULL, null);
        }
        if (node.isBoolean()) {
            return new CanonicalTypedValue(Type.BOOLEAN, node.booleanValue());
        }
        if (node.isIntegralNumber()) {
            return new CanonicalTypedValue(Type.INTEGER, node.bigIntegerValue().toString());
        }
        if (node.isNumber()) {
            BigDecimal dec = node.decimalValue();
            return new CanonicalTypedValue(Type.DECIMAL, PostgresJdbcSource.canonicalDecimal(dec));
        }
        if (node.isTextual()) {
            return new CanonicalTypedValue(Type.STRING, node.textValue());
        }
        try {
            String nested = STRICT_JSON.writeValueAsString(node);
            if (nested.getBytes(StandardCharsets.UTF_8).length > MAX_NESTED_JSON_BYTES) {
                throw new IllegalArgumentException("nested JSON field exceeds 4 KiB cap");
            }
            return new CanonicalTypedValue(Type.STRING, nested);
        } catch (IOException e) {
            throw new IllegalArgumentException("failed to serialize nested JSON value");
        }
    }
}
