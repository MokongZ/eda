package com.eda.service;

import com.eda.delivery.protocol.JdbcFixtureReceiver;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.exception.ConcurrentExtractionException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class LaneCoordinatorTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;
    private String digest(String s) {var d=new ReceiverProtocol.Digester("fixture-plan"); d.add(s);return d.finish();}
    private JdbcLaneCoordinator coordinator() {return new JdbcLaneCoordinator(jdbc,tm,Clock.systemUTC(),Duration.ofMinutes(1));}

    @Test
    void durablePendingBlocksOtherRunAndAbortedSequenceDoesNotAdvanceBaseline() {
        var l=new JdbcLaneCoordinator.LaneKey("test-"+UUID.randomUUID(),"A","fixture");
        var c=coordinator();
        c.initialize(l,1);
        var a=c.claim(l,1,100,digest("first"),"owner1");
        assertThrows(ConcurrentExtractionException.class,()->c.claim(l,1,101,digest("second"),"other"));
        c.releaseAttempt(a);
        var b=coordinator().claim(l,1,100,digest("first"),"owner2");
        assertEquals(a.batchId(),b.batchId());
        assertEquals(a.sequence(),b.sequence());
        assertTrue(b.epoch()>a.epoch());
        assertThrows(ConcurrentExtractionException.class,()->c.heartbeat(a));
        var receiver=new JdbcFixtureReceiver(jdbc,tm);
        var abort=receiver.abortUnclaimed(b.receiverKey(),b.planDigest());
        assertEquals(JdbcLaneCoordinator.Confirmation.NEWLY_CONFIRMED,c.confirmTerminal(b,abort));
        assertEquals(JdbcLaneCoordinator.Confirmation.ALREADY_CONFIRMED,c.confirmTerminal(b,abort));
        assertThrows(ConcurrentExtractionException.class,()->c.claim(l,1,100,digest("first"),"terminal"));
        assertEquals(1,c.state(l).consumedSequence());
        assertEquals(0,c.state(l).committedBaselineSequence());
        var second=coordinator().claim(l,1,101,digest("second"),"owner3");
        assertEquals(2,second.sequence());
        String manifest=ReceiverProtocol.manifestDigest(List.of());
        var claim=c.arm(second,manifest,List.of(),"snapshot2",null);
        receiver.claim(claim);
        c.confirmTerminal(second,receiver.finish(claim));
        assertEquals(2,c.state(l).consumedSequence());
        assertEquals(2,c.state(l).committedBaselineSequence());
        assertNull(c.state(l).pending());
        assertEquals(JdbcLaneCoordinator.Confirmation.ALREADY_CONFIRMED,c.confirmTerminal(b,abort));
        assertEquals(2,c.state(l).committedBaselineSequence());
        var otherLane=new JdbcLaneCoordinator.LaneKey(l.sourceId(),"B",l.targetId());
        c.initialize(otherLane,1);
        assertThrows(ConcurrentExtractionException.class,()->c.claim(otherLane,1,100,digest("first"),"wrong-lane"));
        var wrongRun=new JdbcLaneCoordinator.Attempt(l,999,b.sequence(),b.batchId(),b.epoch(),b.ownerToken(),b.planDigest());
        assertThrows(ConcurrentExtractionException.class,()->c.confirmTerminal(wrongRun,abort));
    }
    @Test
    void armedButUnclaimedAbortConsumesSequenceNotBaseline() {
        var lane=new JdbcLaneCoordinator.LaneKey("armed-"+UUID.randomUUID(),"A","fixture");
        var c=coordinator(); c.initialize(lane,1);
        var a=c.claim(lane,1,200,digest("plan"),"first");
        c.arm(a,ReceiverProtocol.manifestDigest(List.of()),List.of(),"snapshot",null);
        var receiver=new JdbcFixtureReceiver(jdbc,tm);
        var abort=receiver.abortUnclaimed(a.receiverKey(),a.planDigest());
        // Simulate caller losing response and restarting its attempt before local confirmation.
        c.releaseAttempt(a);
        var b=coordinator().claim(lane,1,200,digest("plan"),"after-restart");
        var receipt=receiver.terminal(lane.id(),b.sequence()).orElseThrow();
        assertEquals(abort,receipt);
        assertEquals(JdbcLaneCoordinator.Confirmation.NEWLY_CONFIRMED,c.confirmTerminal(b,receipt));
        assertEquals(1,c.state(lane).consumedSequence());
        assertEquals(0,c.state(lane).committedBaselineSequence());
        assertEquals(2,c.claim(lane,1,201,digest("new"),"next").sequence());
    }
}
