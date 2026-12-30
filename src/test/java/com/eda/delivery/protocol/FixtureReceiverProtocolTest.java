package com.eda.delivery.protocol;

import com.eda.exception.ConcurrentExtractionException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest
@ActiveProfiles("test")
class FixtureReceiverProtocolTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    private JdbcFixtureReceiver receiver() {return new JdbcFixtureReceiver(jdbc, transactionManager);}
    private static String digest(String value) {
        ReceiverProtocol.Digester d = new ReceiverProtocol.Digester("test");
        d.add(value);
        return d.finish();
    }

    @Test
    void abortedSequenceConsumedAndRestartedReceiverCanDeliverNext() {
        String lane = UUID.randomUUID().toString();
        var k1 = new ReceiverProtocol.Key(lane, 1, "batch1", 1);
        var abort = receiver().abortUnclaimed(k1,digest("plan1"));
        assertEquals(ReceiverProtocol.TerminalKind.ABORTED,abort.kind());
        assertEquals(abort,receiver().terminal(lane,1).orElseThrow());
        assertEquals(abort,receiver().abortUnclaimed(k1,digest("plan1")));
        assertEquals(0L,jdbc.queryForObject("SELECT baseline_sequence FROM fixture_receiver_lane WHERE lane_id=?",Long.class,lane));
        assertEquals(1L,jdbc.queryForObject("SELECT consumed_sequence FROM fixture_receiver_lane WHERE lane_id=?",Long.class,lane));
        var batch = new ReceiverProtocol.Batch(0,List.of(new ReceiverProtocol.Event(digest("evt"),digest("payload"))));
        var claims = new ReceiverProtocol.Claim(k1,ReceiverProtocol.manifestDigest(List.of(batch.digest())),List.of(batch.digest()));
        assertThrows(ConcurrentExtractionException.class, () -> receiver().claim(claims));
        var k2 = new ReceiverProtocol.Key(lane,2,"batch2",2);
        var c2 = new ReceiverProtocol.Claim(k2,ReceiverProtocol.manifestDigest(List.of(batch.digest())),List.of(batch.digest()));
        receiver().claim(c2);
        assertEquals(batch.digest(),receiver().apply(c2,batch));
        var receipt=receiver().finish(c2);
        assertEquals(receipt,receiver().finish(c2));
        assertEquals(2L,jdbc.queryForObject("SELECT baseline_sequence FROM fixture_receiver_lane WHERE lane_id=?",Long.class,lane));
        assertEquals(2L,jdbc.queryForObject("SELECT consumed_sequence FROM fixture_receiver_lane WHERE lane_id=?",Long.class,lane));
    }

    @Test
    void staleWorkerAndChangedDigestRejectedPartialEffectsPreventAbort() {
        String lane=UUID.randomUUID().toString();
        var k1 = new ReceiverProtocol.Key(lane,1,"same",1);
        var e1 = new ReceiverProtocol.Event(digest("event1"),digest("payload1"));
        var e2 = new ReceiverProtocol.Event(digest("event2"),digest("payload2"));
        var b0 = new ReceiverProtocol.Batch(0,List.of(e1));
        var b1 = new ReceiverProtocol.Batch(1,List.of(e2));
        String manifest=ReceiverProtocol.manifestDigest(List.of(b0.digest(),b1.digest()));
        var c1 = new ReceiverProtocol.Claim(k1,manifest,List.of(b0.digest(),b1.digest()));
        receiver().claim(c1);
        var poisoned=new ReceiverProtocol.Batch(0,List.of(new ReceiverProtocol.Event(e1.eventId(),digest("poison"))));
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c1,poisoned));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_event WHERE lane_id=?",Long.class,lane));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_batch WHERE lane_id=?",Long.class,lane));
        receiver().apply(c1,b0);
        var k2 = new ReceiverProtocol.Key(lane,1,"same",2);
        var c2 = new ReceiverProtocol.Claim(k2,manifest,List.of(b0.digest(),b1.digest()));
        receiver().claim(c2);
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c1,b1));
        assertThrows(ConcurrentExtractionException.class,()->receiver().finish(c1));
        assertThrows(ConcurrentExtractionException.class,()->receiver().abortClaimed(c2));
        var different=new ReceiverProtocol.Batch(0,List.of(new ReceiverProtocol.Event(e1.eventId(),digest("different"))));
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c2,different));
        receiver().apply(c2,b0);
        receiver().apply(c2,b1);
        receiver().finish(c2);
        assertEquals(2L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_event WHERE lane_id=?",Long.class,lane));
    }
    @Test
    void duplicateEventsAndUnknownLaneAreStableConflicts() {
        String lane=UUID.randomUUID().toString();
        var key=new ReceiverProtocol.Key(lane,1,"dup",1);
        var e=new ReceiverProtocol.Event(digest("same-event"),digest("value"));
        var duplicated=new ReceiverProtocol.Batch(0,List.of(e,e));
        var c=new ReceiverProtocol.Claim(key,ReceiverProtocol.manifestDigest(List.of(duplicated.digest())),List.of(duplicated.digest()));
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c,duplicated));
        receiver().claim(c);
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c,duplicated));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_event WHERE lane_id=?",Long.class,lane));
        assertEquals(ReceiverProtocol.TerminalKind.ABORTED,receiver().abortClaimed(c).kind());

        var k2=new ReceiverProtocol.Key(lane,2,"cross",2);
        var b0=new ReceiverProtocol.Batch(0,List.of(e));
        var b1=new ReceiverProtocol.Batch(1,List.of(e));
        var c2=new ReceiverProtocol.Claim(k2,ReceiverProtocol.manifestDigest(List.of(b0.digest(),b1.digest())),List.of(b0.digest(),b1.digest()));
        receiver().claim(c2);
        receiver().apply(c2,b0);
        assertThrows(ConcurrentExtractionException.class,()->receiver().apply(c2,b1));
        assertEquals(b0.digest(),receiver().apply(c2,b0));
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM fixture_receiver_event WHERE lane_id=? AND delivery_sequence=2",Long.class,lane));
    }
}
