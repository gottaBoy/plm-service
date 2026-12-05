package cn.ibizlab.plm.wiki.publication

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

final class WikiShareCapability {
    static final long MAX_AGE_SECONDS = 600L
    private final byte[] key
    private final String audience

    WikiShareCapability(byte[] key, String audience) {
        if (key == null || key.length < 32 || key.length > 64
                || !(audience ==~ /[A-Za-z0-9_-]{1,128}\/wiki_public/)) {
            throw new SecurityException('Publication configuration unavailable')
        }
        this.key = Arrays.copyOf(key, key.length)
        this.audience = audience
    }

    static String nativeId(Object value) {
        if (!(value instanceof String) || !(value ==~ /[A-Za-z0-9_-]{1,128}/))
            throw new SecurityException('Invalid publication request')
        return (String) value
    }

    static String kind(Object value) {
        if (!['page', 'space'].contains(value)) throw new SecurityException('Invalid publication request')
        return (String) value
    }

    private static String revision(Object value) {
        if (!(value instanceof String) || !(value ==~ /[a-f0-9]{32}/))
            throw new SecurityException('Publication unavailable')
        return (String) value
    }

    private byte[] signature(String encoded) {
        Mac mac = Mac.getInstance('HmacSHA256')
        mac.init(new SecretKeySpec(key, 'HmacSHA256'))
        return mac.doFinal(encoded.getBytes(StandardCharsets.US_ASCII))
    }

    private static String encode(byte[] bytes) {
        Base64.urlEncoder.withoutPadding().encodeToString(bytes)
    }

    private static byte[] decode(String value) {
        if (!(value ==~ /[A-Za-z0-9_-]+/)) throw new SecurityException('Publication denied')
        byte[] bytes = Base64.urlDecoder.decode(value)
        if (encode(bytes) != value) throw new SecurityException('Publication denied')
        return bytes
    }

    String issue(String kind, String id, String revision, long nowSeconds) {
        String payload = ['1', audience, WikiShareCapability.kind(kind), nativeId(id), WikiShareCapability.revision(revision),
                Long.toString(nowSeconds + MAX_AGE_SECONDS)].join('|')
        String encoded = encode(payload.getBytes(StandardCharsets.US_ASCII))
        return encoded + '.' + encode(signature(encoded))
    }

    void verify(String token, String kind, String id, String currentRevision, long nowSeconds) {
        try {
            if (token == null || token.length() > 1024) throw new SecurityException()
            String[] parts = token.split('\\.', -1)
            if (parts.length != 2 || !MessageDigest.isEqual(signature(parts[0]), decode(parts[1])))
                throw new SecurityException()
            String payload = new String(decode(parts[0]), StandardCharsets.US_ASCII)
            String[] fields = payload.split('\\|', -1)
            if (fields.length != 6 || fields[0] != '1' || fields[1] != audience
                    || fields[2] != WikiShareCapability.kind(kind) || fields[3] != nativeId(id)
                    || fields[4] != WikiShareCapability.revision(currentRevision) || !(fields[5] ==~ /[1-9][0-9]{0,11}/))
                throw new SecurityException()
            long expires = Long.parseLong(fields[5])
            if (expires <= nowSeconds || expires > nowSeconds + MAX_AGE_SECONDS)
                throw new SecurityException()
        } catch (Exception ignored) {
            throw new SecurityException('Publication denied')
        }
    }

    static boolean equalPassword(String supplied, String actual) {
        if (supplied == null || actual == null || supplied.length() > 256 || actual.length() > 256) return false
        return MessageDigest.isEqual(supplied.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8))
    }
}
