package dev.pointsman.gateway.cache.index;

import io.lettuce.core.RedisException;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.output.ComplexData;
import io.lettuce.core.output.ComplexOutput;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Decoder for our FT.SEARCH shape: count plus id, vec_score and meta; no WITHSCORES. */
record RedisSearchReply(long count, List<RedisSearchReply.Document> documents) {
    record Document(String id, double distance, String metadata) { }

    static ComplexOutput<String, byte[], ComplexData> output(RedisCodec<String, byte[]> codec) {
        // Lettuce 6.8.1 EncodedComplexOutput drops nulls, shifting map key/value pairs.
        // Ordinary ComplexOutput preserves scalar nulls. Preserve RESP2 null arrays too.
        // Return the structure unchanged: validation happens on the CALLER, after dispatch,
        // not inside the Netty command-completion callback.
        return new ComplexOutput<>(codec, data -> data) {
            @Override public void multiArray(int count) {
                if (count < 0) set((ByteBuffer) null);
                else super.multiArray(count);
            }
        };
    }

    static RedisSearchReply parse(ComplexData data) {
        List<Document> documents = new ArrayList<>();
        long count;
        int returned;
        if (data != null && data.isMap()) {
            Map<String, Object> reply = map(data);
            count = count(reply.get("total_results"));
            // A partial result caused by a server timeout is not a healthy cache miss.
            if (reply.containsKey("warning") && !list(reply.get("warning")).isEmpty()) {
                throw malformed("server returned search warnings");
            }
            List<Object> results = list(reply.get("results"));
            returned = results.size();
            for (Object result : results) {
                Map<String, Object> row = map(result);
                String id = text(row.get("id"));
                if (!row.containsKey("extra_attributes")) throw malformed("missing attributes");
                // Redis 7 can expire a document between matching its id and loading its hash.
                // Only this explicit null skips the row; keep every valid sibling in order.
                if (row.get("extra_attributes") == null) continue;
                documents.add(document(id, map(row.get("extra_attributes"))));
            }
        } else if (data != null && data.isList()) {
            List<Object> reply = data.getDynamicList();
            if (reply.isEmpty() || reply.size() % 2 != 1) throw malformed("invalid RESP2 result arity");
            count = count(reply.getFirst());
            returned = (reply.size() - 1) / 2;
            for (int i = 1; i < reply.size(); i += 2) {
                String id = text(reply.get(i));
                if (reply.get(i + 1) == null) continue;
                List<Object> fields = list(reply.get(i + 1));
                if (fields.size() % 2 != 0) throw malformed("invalid field arity");
                Map<String, Object> attributes = new LinkedHashMap<>();
                for (int j = 0; j < fields.size(); j += 2) {
                    put(attributes, text(fields.get(j)), fields.get(j + 1));
                }
                documents.add(document(id, attributes));
            }
        } else {
            throw malformed("missing result aggregate");
        }
        if (count < returned) throw malformed("count smaller than returned rows");
        return new RedisSearchReply(count, List.copyOf(documents));
    }

    private static Document document(String id, Map<String, Object> fields) {
        double distance;
        try {
            distance = Double.parseDouble(text(fields.get("vec_score")));
        } catch (NumberFormatException e) {
            throw malformed("invalid vector distance");
        }
        if (!Double.isFinite(distance)) throw malformed("non-finite vector distance");
        return new Document(id, distance, text(fields.get("meta")));
    }

    private static long count(Object value) {
        if (!(value instanceof Long number) || number < 0) throw malformed("invalid result count");
        return number;
    }

    private static List<Object> list(Object value) {
        if (!(value instanceof ComplexData data) || !data.isList()) throw malformed("expected array");
        return data.getDynamicList();
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof ComplexData data) || !data.isMap()) throw malformed("expected map");
        Map<String, Object> result = new LinkedHashMap<>();
        data.getDynamicMap().forEach((key, item) -> put(result, text(key), item));
        return result;
    }

    private static void put(Map<String, Object> map, String key, Object value) {
        if (map.containsKey(key)) throw malformed("duplicate field");
        map.put(key, value);
    }

    private static String text(Object value) {
        if (value instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
        if (value instanceof String string) return string;
        throw malformed("missing or non-text field");
    }

    private static RedisException malformed(String reason) {
        // Never include cache keys, tenant identifiers or stored content in errors.
        return new RedisException("Malformed FT.SEARCH reply: " + reason);
    }
}
