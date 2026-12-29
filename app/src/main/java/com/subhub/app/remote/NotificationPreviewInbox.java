package com.subhub.app.remote;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONObject;

/** Transient paired preview escrow; neither plaintext nor keys live in the receiving inbox. */
final class NotificationPreviewInbox {
    static final int CAPACITY = 16;
    static final long TTL_MS = PairedNotificationSignal.TTL_MS;
    static final int MAX_ENCODED = 4096;
    static final String CAPABILITY = "notificationPreviewV1";
    static final String REQUEST_KEY = "notification_preview_key";
    private static final SecureRandom RANDOM = new SecureRandom();

    record Scope(String identity, String generation) {
        Scope {
            RemoteProtocol.peerId(identity);
            RemoteProtocol.identifier(generation);
        }
    }

    record Envelope(String id, String cipher) {
        Envelope {
            if (id == null || !id.matches("[0-9a-f]{32}") || cipher == null || cipher.length() > MAX_ENCODED)
                throw new IllegalArgumentException("Invalid notification envelope");
            byte[] decoded = Base64.getDecoder().decode(cipher);
            if (decoded.length < 29 || !Base64.getEncoder().encodeToString(decoded).equals(cipher))
                throw new IllegalArgumentException("Invalid notification envelope");
        }
    }

    record Preview(String id, String title, String detail) {}
    record Released(byte[] key, long observedExpiry) {}
    private record Source(Scope scope, long epoch, long postedAt, byte[] key, long expires) {}
    private record Received(Scope scope, Envelope envelope, long expires) {}
    private final Map<String, Source> source = new LinkedHashMap<>();
    private final Map<String, Received> receiver = new LinkedHashMap<>();
    private long revokeVersion;

    synchronized long sourceVersion() { return revokeVersion; }

    synchronized Envelope seal(Scope scope, long epoch, long postedAt, String title, String detail,
            long now, long expectedVersion) throws Exception {
        prune(now);
        if (expectedVersion != revokeVersion || epoch <= 0 || !valid(title, detail)) return null;
        byte[] key = new byte[32], nonce = new byte[12], randomId = new byte[16];
        RANDOM.nextBytes(key); RANDOM.nextBytes(nonce); RANDOM.nextBytes(randomId);
        String id = com.subhub.app.util.LowercaseHex.encode(randomId);
        byte[] plain = new JSONObject().put("title", title).put("detail", detail).toString().getBytes(StandardCharsets.UTF_8);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad(scope.generation(), id));
            byte[] sealed = cipher.doFinal(plain);
            byte[] packed = new byte[12 + sealed.length];
            System.arraycopy(nonce, 0, packed, 0, 12);
            System.arraycopy(sealed, 0, packed, 12, sealed.length);
            Envelope envelope = new Envelope(id, Base64.getEncoder().encodeToString(packed));
            if (source.size() >= CAPACITY) eraseSource(source.keySet().iterator().next());
            source.put(id, new Source(scope, epoch, postedAt, key, now + TTL_MS));
            key = null;
            return envelope;
        } finally {
            Arrays.fill(plain, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    synchronized Released key(Scope scope, long epoch, String id, long consentSince, long now) {
        prune(now);
        Source selected = source.get(id);
        if (selected == null || !selected.scope().equals(scope) || selected.epoch() != epoch
                || consentSince <= 0 || selected.postedAt() < consentSince) return null;
        return new Released(selected.key().clone(), selected.expires());
    }

    synchronized void keep(Scope scope, Envelope envelope, long now) {
        prune(now);
        if (receiver.containsKey(envelope.id())) return;
        if (receiver.size() >= CAPACITY) receiver.remove(receiver.keySet().iterator().next());
        receiver.put(envelope.id(), new Received(scope, envelope, now + TTL_MS));
    }

    synchronized List<Envelope> pending(Scope scope, long now) {
        prune(now);
        ArrayList<Envelope> output = new ArrayList<>();
        for (Received value : receiver.values()) if (value.scope().equals(scope)) output.add(value.envelope());
        return List.copyOf(output);
    }

    synchronized long deadline(Scope scope, Envelope envelope, long now) {
        prune(now);
        Received current = receiver.get(envelope.id());
        return current != null && current.scope().equals(scope) && current.envelope().equals(envelope)
                ? current.expires() : 0;
    }

    static Preview open(String generation, Envelope envelope, byte[] key) throws Exception {
        if (key.length != 32) throw new IllegalArgumentException("Invalid key");
        byte[] packed = Base64.getDecoder().decode(envelope.cipher());
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, packed, 0, 12));
        cipher.updateAAD(aad(generation, envelope.id()));
        byte[] plain = cipher.doFinal(packed, 12, packed.length - 12);
        try {
            JSONObject preview = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            String title = preview.getString("title"), detail = preview.getString("detail");
            if (preview.length() != 2 || !valid(title, detail)) throw new IllegalArgumentException("Invalid preview");
            return new Preview(envelope.id(), title, detail);
        } finally { Arrays.fill(plain, (byte) 0); }
    }

    synchronized void clearSource() {
        revokeVersion++;
        for (Source value : source.values()) Arrays.fill(value.key(), (byte) 0);
        source.clear();
    }

    synchronized void remove(Scope scope) {
        source.entrySet().removeIf(entry -> {
            if (!entry.getValue().scope().equals(scope)) return false;
            Arrays.fill(entry.getValue().key(), (byte) 0);
            return true;
        });
        receiver.entrySet().removeIf(entry -> entry.getValue().scope().equals(scope));
    }

    synchronized void prune(long now) {
        source.entrySet().removeIf(entry -> {
            if (entry.getValue().expires() > now) return false;
            Arrays.fill(entry.getValue().key(), (byte) 0);
            return true;
        });
        receiver.entrySet().removeIf(entry -> entry.getValue().expires() <= now);
    }

    private void eraseSource(String id) { Arrays.fill(source.remove(id).key(), (byte) 0); }

    private static byte[] aad(String generation, String id) {
        return ("subhub-notification-preview-v1:" + RemoteProtocol.identifier(generation) + ":" + id)
                .getBytes(StandardCharsets.UTF_8);
    }

    private static boolean valid(String title, String detail) {
        return title != null && detail != null && title.length() <= 120 && detail.length() <= 360
                && !(title.isEmpty() && detail.isEmpty());
    }
}
