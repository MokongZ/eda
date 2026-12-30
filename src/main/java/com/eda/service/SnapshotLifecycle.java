package com.eda.service;

/** Single-process fixture safety: publication-to-reference and deletion share this monitor.
 *  Multi-process production publication/GC must use durable storage/DB coordination.
 */
final class SnapshotLifecycle {
    static final Object MONITOR = new Object();
    private SnapshotLifecycle() {}
}
