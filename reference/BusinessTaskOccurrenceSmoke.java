import com.eda.product.BusinessTaskOccurrence;
import com.eda.product.BusinessTaskOccurrence.*;
import com.eda.delivery.protocol.PlatformWireV2.Route;
import com.eda.domain.enums.AccessMode;
import java.time.*;
import java.util.*;

public final class BusinessTaskOccurrenceSmoke {
    static int checks;
    static final Route ROUTE=new Route("inventory-source","office",AccessMode.API,"inventory-target","warehouse-db","p1");
    static final String SRC="a".repeat(64),TGT="b".repeat(64),MODEL="c".repeat(64),MAP="d".repeat(64),ASSOC="e".repeat(64),PRODUCER_V="f".repeat(64);
    static final Instant ANCHOR=Instant.parse("2026-01-01T00:00:00Z"),OCC=Instant.parse("2026-12-31T00:00:00Z");
    static final Instant NOW=OCC.plusSeconds(45);
    static final Schedule SCHEDULE=new Schedule(ANCHOR,60,Duration.ofMinutes(5));
    static final ProducerRegistration PRODUCER=new ProducerRegistration("office-publisher",PRODUCER_V,ROUTE.sourceId(),ROUTE.scopeKey(),Duration.ofMinutes(10));
    static final Set<Trigger> ALL=Set.of(Trigger.MANUAL,Trigger.SCHEDULE,Trigger.PUSH);
    // Test authority stubs only, never production authorizers.
    static final ActorVerifier GRANTED=(d,t,a)->true;
    static final ProducerVerifier VERIFIED=(d,p)->true;
    static final Definition D=definition(MAP,"automation-account",ROUTE,PRODUCER,SCHEDULE,ALL);
    static final String KEY="manual-idempotency-00001";
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();throw new AssertionError("expected rejection");}catch(IllegalArgumentException yes){checks++;}}
    static Definition definition(String mapping,String actor,Route route,ProducerRegistration producer,Schedule schedule,Set<Trigger> triggers){
        return new Definition("stock-sync",route,SRC,TGT,MODEL,mapping,ASSOC,triggers,schedule,producer,actor);
    }
    static PushEvidence message(String id,String snapshot,Instant capture){
        return new PushEvidence(PRODUCER.producerId(),PRODUCER.registrationVersion(),ROUTE.sourceId(),ROUTE.scopeKey(),SRC,id,7,"r7",snapshot,"1".repeat(64),capture);
    }
    public static void main(String[] args){
        Definition restart=definition(MAP,"automation-account",ROUTE,PRODUCER,SCHEDULE,new HashSet<>(ALL));
        check(restart.version().equals(D.version())&&restart.familyDigest().equals(D.familyDigest()));
        Candidate manual=BusinessTaskOccurrence.manual(D,"operator",KEY,GRANTED);
        Candidate duplicate=BusinessTaskOccurrence.manual(restart,"operator",KEY,GRANTED);
        check(manual.identity().equals(duplicate.identity())&&manual.descriptorDigest().equals(duplicate.descriptorDigest()));
        check(BusinessTaskOccurrence.compare(null,manual)==Comparison.NEW_OCCURRENCE);
        check(BusinessTaskOccurrence.compare(manual,duplicate)==Comparison.EXACT_REPLAY);
        check(manual.p6IdempotencyKey().matches("[a-f0-9]{64}")&&!manual.p6IdempotencyKey().contains(KEY));
        check(!manual.identity().equals(BusinessTaskOccurrence.manual(D,"another-operator",KEY,GRANTED).identity()));
        check(!manual.identity().equals(BusinessTaskOccurrence.manual(D,"operator",KEY+"x",GRANTED).identity()));
        rejects(()->BusinessTaskOccurrence.manual(D,"operator","short",GRANTED));
        rejects(()->BusinessTaskOccurrence.manual(D,"operator",KEY,(d,t,a)->false));

        // Version drift does not create a new occurrence. Descriptor conflict forces exact prior lookup.
        Definition changedMapping=definition("0".repeat(64),"automation-account",ROUTE,PRODUCER,SCHEDULE,ALL);
        BusinessTaskOccurrence.requireSameFamily(D,changedMapping);
        Candidate changedManual=BusinessTaskOccurrence.manual(changedMapping,"operator",KEY,GRANTED);
        check(!changedMapping.version().equals(D.version())&&manual.identity().equals(changedManual.identity()));
        check(BusinessTaskOccurrence.compare(manual,changedManual)==Comparison.CONFLICT);
        rejects(()->BusinessTaskOccurrence.compare(manual,BusinessTaskOccurrence.manual(D,"operator",KEY+"other",GRANTED)));
        Route moved=new Route(ROUTE.sourceId(),ROUTE.scopeKey(),ROUTE.accessMode(),ROUTE.targetId(),ROUTE.physicalTargetId(),"p2");
        Definition otherRoute=definition(MAP,"automation-account",moved,PRODUCER,SCHEDULE,ALL);
        rejects(()->BusinessTaskOccurrence.requireSameFamily(D,otherRoute));
        check(BusinessTaskOccurrence.compare(manual,BusinessTaskOccurrence.manual(otherRoute,"operator",KEY,GRANTED))==Comparison.CONFLICT);
        Definition otherActor=definition(MAP,"other-automation-account",ROUTE,PRODUCER,SCHEDULE,ALL);
        rejects(()->BusinessTaskOccurrence.requireSameFamily(D,otherActor));

        Candidate scheduled=BusinessTaskOccurrence.scheduled(D,OCC,NOW,GRANTED);
        check(scheduled.actor().equals("automation-account")&&scheduled.identity().trigger()==Trigger.SCHEDULE);
        Candidate scheduleAfterRestart=BusinessTaskOccurrence.scheduled(restart,OCC,NOW.plusSeconds(30),GRANTED);
        check(scheduled.identity().equals(scheduleAfterRestart.identity())&&scheduled.descriptorDigest().equals(scheduleAfterRestart.descriptorDigest()));
        check(BusinessTaskOccurrence.compare(scheduled,scheduleAfterRestart)==Comparison.EXACT_REPLAY);
        check(!scheduled.identity().equals(manual.identity()));
        check(scheduled.identity().equals(BusinessTaskOccurrence.scheduledIdentity("stock-sync",OCC)));
        // UTC schedule is elapsed seconds even around DST: explicit absolute instant, no zone/calendar coercion.
        Instant dst1=OffsetDateTime.parse("2026-11-01T01:30:00-04:00").toInstant();
        Instant dst2=OffsetDateTime.parse("2026-11-01T01:30:00-05:00").toInstant();
        check(!BusinessTaskOccurrence.scheduledIdentity("stock-sync",dst1).equals(BusinessTaskOccurrence.scheduledIdentity("stock-sync",dst2)));
        check(SCHEDULE.boundary(dst1)&&SCHEDULE.boundary(dst2));
        check(!BusinessTaskOccurrence.scheduled(D,OCC.plusSeconds(60),NOW.plusSeconds(60),GRANTED).identity().equals(scheduled.identity()));
        rejects(()->BusinessTaskOccurrence.scheduled(D,OCC.plusSeconds(1),NOW,GRANTED));
        rejects(()->BusinessTaskOccurrence.scheduled(D,OCC.plusNanos(1),NOW,GRANTED));
        rejects(()->BusinessTaskOccurrence.scheduled(D,OCC,NOW.plus(Duration.ofHours(1)),GRANTED));
        rejects(()->BusinessTaskOccurrence.scheduled(D,OCC.plusSeconds(60),NOW,GRANTED));
        rejects(()->BusinessTaskOccurrence.scheduled(D,OCC,NOW,(d,t,a)->false));
        // Old occurrence identity remains calculable, so a durable prior lookup can resume exact old claim before fresh-candidate rejection.
        check(scheduled.identity().equals(BusinessTaskOccurrence.scheduledIdentity("stock-sync",OCC)));
        Definition scheduleChanged=definition(MAP,"automation-account",ROUTE,PRODUCER,new Schedule(ANCHOR,120,Duration.ofMinutes(5)),ALL);
        BusinessTaskOccurrence.requireSameFamily(D,scheduleChanged);
        check(BusinessTaskOccurrence.compare(scheduled,BusinessTaskOccurrence.scheduled(scheduleChanged,OCC,NOW,GRANTED))==Comparison.CONFLICT);
        rejects(()->new Schedule(ANCHOR,1,Duration.ofMinutes(1)));
        rejects(()->new Schedule(ANCHOR,Long.MAX_VALUE,Duration.ofMinutes(1)));
        rejects(()->new Schedule(ANCHOR,60,Duration.ZERO));
        rejects(()->new Schedule(ANCHOR.plusNanos(1),60,Duration.ofMinutes(1)));

        PushEvidence msg=message("office-event-7","2".repeat(64),OCC);
        Candidate push=BusinessTaskOccurrence.push(D,msg,NOW,GRANTED,VERIFIED);
        check(push.actor().equals("automation-account")&&push.identity().trigger()==Trigger.PUSH);
        check(push.descriptorDigest().equals(BusinessTaskOccurrence.push(restart,msg,NOW.plusSeconds(10),GRANTED,VERIFIED).descriptorDigest()));
        check(BusinessTaskOccurrence.compare(push,BusinessTaskOccurrence.push(restart,msg,NOW,GRANTED,VERIFIED))==Comparison.EXACT_REPLAY);
        check(!push.identity().equals(scheduled.identity()));
        check(push.identity().equals(BusinessTaskOccurrence.pushIdentity(D.taskId(),msg.producerId(),msg.sourceId(),msg.scope(),msg.messageId())));
        check(!push.identity().equals(BusinessTaskOccurrence.pushIdentity(D.taskId(),msg.producerId(),msg.sourceId(),"other",msg.messageId())));
        check(!push.identity().equals(BusinessTaskOccurrence.pushIdentity(D.taskId(),"other-publisher",msg.sourceId(),msg.scope(),msg.messageId())));
        check(!push.identity().equals(BusinessTaskOccurrence.push(D,message("office-event-8","2".repeat(64),OCC),NOW,GRANTED,VERIFIED).identity()));
        // If app trust verifier improperly allowed same ID with different payload, the persistent claim descriptor detects conflict.
        Candidate altered=BusinessTaskOccurrence.push(D,message(msg.messageId(),"3".repeat(64),OCC),NOW,GRANTED,VERIFIED);
        check(altered.identity().equals(push.identity())&&BusinessTaskOccurrence.compare(push,altered)==Comparison.CONFLICT);
        Candidate alteredCapture=BusinessTaskOccurrence.push(D,message(msg.messageId(),"2".repeat(64),OCC.plusSeconds(1)),NOW,GRANTED,VERIFIED);
        check(alteredCapture.identity().equals(push.identity())&&BusinessTaskOccurrence.compare(push,alteredCapture)==Comparison.CONFLICT);
        rejects(()->BusinessTaskOccurrence.push(D,msg,NOW,GRANTED,(d,p)->false));
        rejects(()->BusinessTaskOccurrence.push(D,msg,NOW,(d,t,a)->false,VERIFIED));
        rejects(()->BusinessTaskOccurrence.push(D,msg,NOW.plus(Duration.ofDays(1)),GRANTED,VERIFIED));
        rejects(()->BusinessTaskOccurrence.push(D,message("future","2".repeat(64),NOW.plusSeconds(1)),NOW,GRANTED,VERIFIED));
        rejects(()->BusinessTaskOccurrence.push(D,new PushEvidence(msg.producerId(),msg.producerVersion(),msg.sourceId(),"wrong",SRC,msg.messageId(),7,"r7",msg.snapshotDigest(),msg.coverageDigest(),OCC),NOW,GRANTED,VERIFIED));
        rejects(()->BusinessTaskOccurrence.push(D,new PushEvidence(msg.producerId(),msg.producerVersion(),msg.sourceId(),msg.scope(),"9".repeat(64),msg.messageId(),7,"r7",msg.snapshotDigest(),msg.coverageDigest(),OCC),NOW,GRANTED,VERIFIED));
        ProducerRegistration rotated=new ProducerRegistration(PRODUCER.producerId(),"7".repeat(64),PRODUCER.sourceId(),PRODUCER.scope(),PRODUCER.maxAge());
        Definition newProducerVersion=definition(MAP,"automation-account",ROUTE,rotated,SCHEDULE,ALL);
        BusinessTaskOccurrence.requireSameFamily(D,newProducerVersion);
        PushEvidence rotatedEvidence=new PushEvidence(msg.producerId(),rotated.registrationVersion(),msg.sourceId(),msg.scope(),SRC,msg.messageId(),7,"r7",msg.snapshotDigest(),msg.coverageDigest(),OCC);
        Candidate rotatedCandidate=BusinessTaskOccurrence.push(newProducerVersion,rotatedEvidence,NOW,GRANTED,VERIFIED);
        check(rotatedCandidate.identity().equals(push.identity())&&BusinessTaskOccurrence.compare(push,rotatedCandidate)==Comparison.CONFLICT);
        ProducerRegistration anotherProducer=new ProducerRegistration("new-publisher",PRODUCER_V,ROUTE.sourceId(),ROUTE.scopeKey(),Duration.ofMinutes(10));
        rejects(()->BusinessTaskOccurrence.requireSameFamily(D,definition(MAP,"automation-account",ROUTE,anotherProducer,SCHEDULE,ALL)));
        rejects(()->BusinessTaskOccurrence.push(D,rotatedEvidence,NOW,GRANTED,VERIFIED));
        rejects(()->new PushEvidence(msg.producerId(),msg.producerVersion(),msg.sourceId(),msg.scope(),SRC,msg.messageId(),0,"r0",msg.snapshotDigest(),msg.coverageDigest(),OCC));
        rejects(()->definition(MAP,"automation-account",ROUTE,PRODUCER,null,ALL));
        rejects(()->definition(MAP,null,ROUTE,PRODUCER,SCHEDULE,ALL));
        rejects(()->definition(MAP,"automation-account",ROUTE,new ProducerRegistration("p",PRODUCER_V,"other",ROUTE.scopeKey(),Duration.ofMinutes(1)),SCHEDULE,ALL));
        Definition manualOnly=definition(MAP,null,ROUTE,null,null,Set.of(Trigger.MANUAL));
        check(manualOnly.extraction()==Extraction.FULL_REFERENCE);
        rejects(()->BusinessTaskOccurrence.scheduled(manualOnly,OCC,NOW,GRANTED));
        rejects(()->BusinessTaskOccurrence.push(manualOnly,msg,NOW,GRANTED,VERIFIED));
        rejects(()->definition(MAP,null,new Route("s","scope",AccessMode.API,"offline-fixture-v1","target","partition"),null,null,Set.of(Trigger.MANUAL)));
        try{D.triggers().clear();throw new AssertionError("mutable trigger set");}catch(UnsupportedOperationException yes){checks++;}
        System.out.println("BusinessTaskOccurrenceSmoke checks="+checks+"; pure stable trigger identity only; no scheduler, durable claims, DELTA or live delivery");
    }
}
