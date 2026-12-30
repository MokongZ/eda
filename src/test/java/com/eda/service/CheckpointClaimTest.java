package com.eda.service;

import com.eda.domain.enums.AccessMode;
import com.eda.domain.model.ExtractionCheckpoint;
import com.eda.persistence.CheckpointRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ActiveProfiles("test")
class CheckpointClaimTest {
    @Autowired CheckpointRepository repository;

    @Test
    void onlyOneWorkerClaimsNewScopeAndStaleOwnerCannotCommit() throws Exception {
        String source = "claim-" + UUID.randomUUID();
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                return repository.claim(source, "A", AccessMode.DROP, 1);
            });
            var second = pool.submit(() -> {
                start.await();
                return repository.claim(source, "A", AccessMode.DROP, 2);
            });
            start.countDown();
            Optional<ExtractionCheckpoint> a = first.get(10, TimeUnit.SECONDS);
            Optional<ExtractionCheckpoint> b = second.get(10, TimeUnit.SECONDS);
            assertEquals(1, (a.isPresent() ? 1 : 0) + (b.isPresent() ? 1 : 0));
            var original = a.orElseGet(b::orElseThrow);
            long oldRun = original.lastRunId();
            original.status("IDLE");
            original.lastSuccessSnapshotId("snap-fixture");
            assertTrue(repository.saveOwned(original, oldRun));
            ExtractionCheckpoint next = repository.claim(source, "A", AccessMode.DROP, 3).orElseThrow();
            assertEquals("snap-fixture", next.lastSuccessSnapshotId());
            original.lastSuccessSnapshotId("wrong-late");
            assertFalse(repository.saveOwned(original, oldRun));
            next.status("IDLE");
            assertTrue(repository.saveOwned(next, 3));
            assertEquals("snap-fixture", repository.findBy(source, "A", AccessMode.DROP).orElseThrow().lastSuccessSnapshotId());
        } finally {
            pool.shutdownNow();
        }
    }
}
