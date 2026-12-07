package com.subhub.app.points;

import com.subhub.app.remote.RemoteProtocol;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Current shop previews, kept outside item quotes, inventory and history. */
final class PointsShopIcons {
    static final int MAX_PAGE = 4;
    static final int MAX_IMAGE_TEXT = ((PointsIconImage.MAX_BYTES + 2) / 3) * 4;
    static final int MAX_STORAGE = PointsLedger.MAX_ITEMS * (2 * MAX_IMAGE_TEXT + 180) + 128;
    static final PointsShopIcons EMPTY = new PointsShopIcons(Map.of(), Map.of());

    private final Map<String, String> refs;
    private final Map<String, String> images;

    private PointsShopIcons(Map<String, String> refs, Map<String, String> images) {
        this.refs = Map.copyOf(refs);
        this.images = Map.copyOf(images);
    }

    PointsShopIcons set(String item, String encoded) throws JSONException {
        PointsLedger.id(item);
        var next = new LinkedHashMap<>(refs);
        var contents = new LinkedHashMap<>(images);
        if (encoded.isEmpty()) next.remove(item);
        else {
            String digest = imageDigest(encoded);
            next.put(item, digest);
            contents.put(digest, encoded);
        }
        return retain(next, contents);
    }

    PointsShopIcons omit(Set<String> hidden) {
        if (java.util.Collections.disjoint(refs.keySet(), hidden)) return this;
        var visible = new LinkedHashMap<>(refs);
        visible.keySet().removeAll(hidden);
        return retain(visible, images);
    }

    Map<String, String> previews(Set<String> shopItems) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String id : shopItems) {
            String digest = refs.get(id);
            if (digest != null) result.put(id, images.get(digest));
        }
        return Map.copyOf(result);
    }

    JSONObject manifest() { return new JSONObject(refs); }

    static Map<String, String> readManifest(JSONObject value) throws JSONException {
        if (value.length() > PointsLedger.MAX_ITEMS) throw new JSONException("Too many Points shop icons");
        Map<String, String> result = new LinkedHashMap<>();
        for (var keys = value.keys(); keys.hasNext();) {
            String item = keys.next();
            result.put(PointsLedger.id(item), digest(value.get(item)));
        }
        return result;
    }

    List<String> wanted(Map<String, String> offered) {
        List<String> missing = offered.values().stream().distinct().sorted().filter(hash -> !images.containsKey(hash))
                .limit(MAX_PAGE).collect(Collectors.toList());
        return Collections.unmodifiableList(missing);
    }

    JSONObject page(JSONArray requested) throws JSONException {
        if (requested.length() > MAX_PAGE) throw new JSONException("Too many Points shop icon requests");
        JSONObject data = new JSONObject();
        for (int i = 0; i < requested.length(); i++) {
            String hash = digest(requested.get(i));
            String image = images.get(hash);
            if (image == null || data.has(hash)) throw new JSONException("Unmatched Points shop icon request");
            data.put(hash, image);
        }
        return data;
    }

    PointsShopIcons accept(Map<String, String> offered, List<String> requested, JSONObject page,
            Predicate<String> validImage) throws JSONException {
        if (page.length() != requested.size()) throw new JSONException("Incomplete Points shop icon page");
        var contents = new LinkedHashMap<>(images);
        for (String hash : requested) contents.put(hash, verifiedImage(page, hash, validImage));
        return retain(offered, contents);
    }

    static String verifiedImage(JSONObject page, String hash, Predicate<String> validImage) throws JSONException {
        String encoded = image(page.get(hash));
        if (!hash.equals(imageDigest(encoded)) || !validImage.test(encoded))
            throw new JSONException("Invalid Points shop icon image");
        return encoded;
    }

    PointsShopIcons reconcile(Map<String, String> offered, Map<String, String> verified) {
        var available = new LinkedHashMap<>(images);
        available.putAll(verified);
        var visible = new LinkedHashMap<String, String>();
        offered.forEach((item, hash) -> {
            String retained = available.containsKey(hash) ? hash : refs.get(item);
            if (retained != null) visible.put(item, retained);
        });
        return retain(visible, available);
    }

    private static PointsShopIcons retain(Map<String, String> candidates, Map<String, String> available) {
        Map<String, String> next = new LinkedHashMap<>();
        Map<String, String> contents = new LinkedHashMap<>();
        candidates.forEach((item, hash) -> {
            if (available.containsKey(hash)) {
                next.put(item, hash);
                contents.put(hash, available.get(hash));
            }
        });
        return new PointsShopIcons(next, contents);
    }

    String head() throws JSONException {
        return refs.isEmpty() ? "" : RemoteProtocol.sha256(RemoteProtocol.canonical(manifest())
                .getBytes(StandardCharsets.UTF_8));
    }

    String pack() throws JSONException {
        if (refs.isEmpty()) return "";
        String result = head() + "\n" + new JSONObject().put("items", manifest())
                .put("images", new JSONObject(images));
        if (result.length() > MAX_STORAGE) throw new JSONException("Points shop icon storage exceeds its limit");
        return result;
    }

    static String packedHead(String packed) {
        if (packed.length() > MAX_STORAGE || packed.length() <= 65 || packed.charAt(64) != '\n') return "";
        String candidate = packed.substring(0, 64);
        return candidate.matches("[0-9a-f]{64}") ? candidate : "";
    }

    static PointsShopIcons unpack(String packed) throws JSONException {
        if (packed.isEmpty()) return EMPTY;
        String head = packedHead(packed);
        if (head.isEmpty()) throw new JSONException("Invalid Points shop icon storage");
        JSONObject data = new JSONObject(packed.substring(65));
        Map<String, String> refs = readManifest(data.getJSONObject("items"));
        Set<String> digests = new HashSet<>(refs.values());
        JSONObject encoded = data.getJSONObject("images");
        if (encoded.length() != digests.size()) throw new JSONException("Incomplete Points shop icon storage");
        Map<String, String> contents = new LinkedHashMap<>();
        for (String hash : digests) contents.put(hash, image(encoded.get(hash)));
        PointsShopIcons icons = new PointsShopIcons(refs, contents);
        if (!head.equals(icons.head())) throw new JSONException("Invalid Points shop icon reference");
        return icons;
    }

    private static String image(Object value) throws JSONException {
        if (!(value instanceof String text) || text.isEmpty() || text.length() > MAX_IMAGE_TEXT)
            throw new JSONException("Invalid Points shop icon image size");
        return text;
    }

    private static String imageDigest(String encoded) {
        return RemoteProtocol.sha256(encoded.getBytes(StandardCharsets.UTF_8));
    }

    private static String digest(Object value) throws JSONException {
        if (!(value instanceof String hash) || !hash.matches("[0-9a-f]{64}"))
            throw new JSONException("Invalid Points shop icon digest");
        return hash;
    }
}
