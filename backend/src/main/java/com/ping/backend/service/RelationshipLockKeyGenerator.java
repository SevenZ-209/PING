package com.ping.backend.service;

import com.ping.backend.entity.UserPair;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

@Component
public class RelationshipLockKeyGenerator {

    private static final byte[] NAMESPACE =
            "ping:relationship:v1".getBytes(StandardCharsets.UTF_8);

    private static final int SERIALIZED_LENGTH = 53;

    public long generate(UserPair pair) {
        Objects.requireNonNull(pair, "pair is required");

        ByteBuffer serialized = ByteBuffer
                .allocate(SERIALIZED_LENGTH)
                .order(ByteOrder.BIG_ENDIAN);

        serialized.put(NAMESPACE);
        serialized.put((byte) 0);
        putUuid(serialized, pair.lowId());
        putUuid(serialized, pair.highId());

        byte[] digest = sha256(serialized.array());

        return ByteBuffer.wrap(digest)
                .order(ByteOrder.BIG_ENDIAN)
                .getLong();
    }

    private void putUuid(ByteBuffer target, UUID value) {
        target.putLong(value.getMostSignificantBits());
        target.putLong(value.getLeastSignificantBits());
    }

    private byte[] sha256(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 is not available",
                    exception
            );
        }
    }
}
