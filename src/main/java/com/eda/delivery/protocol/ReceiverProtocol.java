package com.eda.delivery.protocol;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Receiver protocol. Implementations must apply business data and ledger receipt in the same
 * receiver-side transaction. Fixture implementations must not be treated as real delivery.
 */
public interface ReceiverProtocol {
    enum TerminalKind { FINISHED, ABORTED }

    record Key(String laneId, long sequence, String batchId, long epoch) {
        public Key {
            if (laneId == null || laneId.isBlank() || batchId == null || batchId.isBlank()
                    || laneId.length() > 128 || batchId.length() > 128 || sequence < 1 || epoch < 1) {
                throw new IllegalArgumentException("invalid delivery key");
            }
        }
    }

    record Claim(Key key, String manifestDigest, List<String> orderedBatchDigests) {
        public Claim {
            Objects.requireNonNull(key);
            orderedBatchDigests = List.copyOf(orderedBatchDigests);
            requireDigest(manifestDigest);
            if (!ReceiverProtocol.manifestDigest(orderedBatchDigests).equals(manifestDigest)) {
                throw new IllegalArgumentException("manifest does not commit to ordered batch digests");
            }
        }
        public int batchCount() {return orderedBatchDigests.size();}
    }

    /** Fixture events carry a stable event id and digest; real adapters resolve authorized payload references. */
    record Event(String eventId, String payloadDigest) {
        public Event {
            requireDigest(eventId);
            requireDigest(payloadDigest);
        }
    }

    record Batch(int ordinal, List<Event> events) {
        public Batch {
            if (ordinal < 0) throw new IllegalArgumentException("negative ordinal");
            events = List.copyOf(events);
            if (events.isEmpty() || events.size() > 500) throw new IllegalArgumentException("invalid batch size");
        }

        public String digest() {
            Digester d = new Digester("eda-receiver-batch-v1");
            d.add(Integer.toString(ordinal));
            d.add(Integer.toString(events.size()));
            for (Event e : events) {
                d.add(e.eventId());
                d.add(e.payloadDigest());
            }
            return d.finish();
        }
    }

    record TerminalReceipt(String laneId, long sequence, String batchId, TerminalKind kind,
                           String digest, String receiptId) {}

    void claim(Claim claim);
    String apply(Claim claim, Batch batch);
    TerminalReceipt finish(Claim claim);
    TerminalReceipt abortClaimed(Claim claim);
    TerminalReceipt abortUnclaimed(Key key, String frozenPlanDigest);
    java.util.Optional<TerminalReceipt> terminal(String laneId, long sequence);

    static String manifestDigest(List<String> orderedBatchDigests) {
        Digester d = new Digester("eda-receiver-manifest-v1");
        d.add(Integer.toString(orderedBatchDigests.size()));
        for (String digest : orderedBatchDigests) {
            requireDigest(digest);
            d.add(digest);
        }
        return d.finish();
    }

    static void requireDigest(String value) {
        if (value == null || !value.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("invalid sha256 digest");
        }
    }

    /** Length-enclosed UTF-8 SHA-256 input, with explicit domain separation. */
    final class Digester {
        private final MessageDigest digest;
        public Digester(String domain) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
            add(domain);
        }
        public void add(String value) {
            if (value == null) {
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
                return;
            }
            try {
                ByteBuffer bytes=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
                digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.remaining()).array());
                digest.update(bytes);
            }catch(CharacterCodingException invalid){throw new IllegalArgumentException("invalid Unicode scalar",invalid);}
        }
        public String finish() {
            return HexFormat.of().formatHex(digest.digest());
        }
    }
}
