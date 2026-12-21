package com.eda.diff;

import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;
import com.eda.util.ContentHasher;

import java.util.Comparator;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Streaming two-pointer merge diff keyed by {@code (containerKey, externalId)}.
 *
 * <p>Both input streams must be sorted in {@link #IDENTITY_ORDER}.
 */
public final class SnapshotDiffDetector implements ChangeDetector {

    public static final Comparator<ExternalResource> IDENTITY_ORDER =
            SnapshotDiffDetector::compareKey;

    @Override
    public Stats detect(
            Iterator<ExternalResource> previous,
            Iterator<ExternalResource> current,
            Consumer<ExternalChange> sink) {
        Objects.requireNonNull(sink);
        Peekable prev = new Peekable(previous);
        Peekable curr = new Peekable(current);

        long created = 0;
        long updated = 0;
        long deleted = 0;
        while (prev.hasNext() || curr.hasNext()) {
            ExternalResource p = prev.peek();
            ExternalResource c = curr.peek();
            if (p == null) {
                created++;
                sink.accept(ExternalChange.ofResource(ChangeType.CREATE, c, null, ContentHasher.hash(c)));
                curr.next();
            } else if (c == null) {
                deleted++;
                sink.accept(ExternalChange.ofResource(ChangeType.DELETE, p, ContentHasher.hash(p), null));
                prev.next();
            } else {
                int cmp = compareKey(p, c);
                if (cmp < 0) {
                    deleted++;
                    sink.accept(ExternalChange.ofResource(ChangeType.DELETE, p, ContentHasher.hash(p), null));
                    prev.next();
                } else if (cmp > 0) {
                    created++;
                    sink.accept(ExternalChange.ofResource(ChangeType.CREATE, c, null, ContentHasher.hash(c)));
                    curr.next();
                } else {
                    String ph = ContentHasher.hash(p);
                    String ch = ContentHasher.hash(c);
                    if (!ph.equals(ch)) {
                        updated++;
                        sink.accept(ExternalChange.ofResource(ChangeType.UPDATE, c, ph, ch));
                    }
                    prev.next();
                    curr.next();
                }
            }
        }
        return new Stats(created, updated, deleted);
    }

    static int compareKey(ExternalResource a, ExternalResource b) {
        int c = safe(a.containerKey()).compareTo(safe(b.containerKey()));
        if (c != 0) {
            return c;
        }
        return safe(a.externalId()).compareTo(safe(b.externalId()));
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }

    private static final class Peekable {
        private final Iterator<ExternalResource> delegate;
        private ExternalResource head;

        Peekable(Iterator<ExternalResource> delegate) {
            this.delegate = delegate;
        }

        boolean hasNext() {
            return head != null || delegate.hasNext();
        }

        ExternalResource peek() {
            if (head == null && delegate.hasNext()) {
                head = delegate.next();
            }
            return head;
        }

        ExternalResource next() {
            if (head == null) {
                if (!delegate.hasNext()) {
                    throw new NoSuchElementException();
                }
                return delegate.next();
            }
            ExternalResource r = head;
            head = null;
            return r;
        }
    }
}
