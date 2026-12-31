package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.BusinessQualityV1.*;
import java.util.*;

/** Pure audit-lineage evidence, not authenticated/durable audit storage, nor permission to advance checkpoint. */
public final class RunLineageV1 {
    private RunLineageV1(){}
    public enum ReceiptState { NO_RECEIPT, CHECKSUM_BOUND_FINISHED, CHECKSUM_BOUND_ABORTED }
    public enum PinKind { SOURCE_PROJECTION,TARGET_PROJECTION,SOURCE_REGISTRATION,TARGET_REGISTRATION,
        SOURCE_MODEL,TARGET_MODEL,MAPPING,QUALITY_POLICY,QUALITY_REPORT,PLAN,MANIFEST,TERMINAL_RECEIPT }
    public record PinCandidate(PinKind kind,String digest){
        public PinCandidate{Objects.requireNonNull(kind);ReceiverProtocol.requireDigest(digest);}
    }
    public static final class Evidence {
        private final BindingEvidence binding;
        private final String reportDigest;
        private final boolean hardGatePassed;
        private final int hardViolations,warnings;
        private final Long observedClaimEpoch;
        private final ReceiptState receiptState;
        private final Long receiptEpoch,committedSuccessSequence;
        private final String receiptId,committedProjectionDigest;
        private final List<PinCandidate> pinCandidates;
        private final String digest;
        private Evidence(Report report,Long epoch,TerminalEvidence terminal,List<PinCandidate> pins){
            binding=report.binding();reportDigest=report.digest();hardGatePassed=report.passesHardGate();
            hardViolations=report.hardViolations();warnings=report.warningViolations();
            observedClaimEpoch=epoch;
            receiptState=terminal==null?ReceiptState.NO_RECEIPT:
                terminal.kind()==TerminalKind.FINISHED?ReceiptState.CHECKSUM_BOUND_FINISHED:ReceiptState.CHECKSUM_BOUND_ABORTED;
            receiptEpoch=terminal==null?null:terminal.receiverEpoch();
            committedSuccessSequence=terminal==null?null:terminal.committedSuccessSequence();
            receiptId=terminal==null?null:terminal.receiptId();
            committedProjectionDigest=terminal==null?null:terminal.committedProjectionDigest();
            pinCandidates=List.copyOf(pins);
            var d=new ReceiverProtocol.Digester("eda-product-run-lineage-v1");
            binding.add(d);d.add(reportDigest);d.add(Boolean.toString(hardGatePassed));
            d.add(Integer.toString(hardViolations));d.add(Integer.toString(warnings));
            d.add(epoch==null?null:epoch.toString());d.add(receiptState.name());
            d.add(receiptEpoch==null?null:receiptEpoch.toString());d.add(receiptId);
            d.add(committedSuccessSequence==null?null:committedSuccessSequence.toString());d.add(committedProjectionDigest);
            d.add(Integer.toString(pins.size()));
            for(PinCandidate pin:pins){d.add(pin.kind().name());d.add(pin.digest());}
            digest=d.finish();
        }
        public BindingEvidence binding(){return binding;}
        public String qualityReportDigest(){return reportDigest;}
        public boolean hardGatePassed(){return hardGatePassed;}
        public int hardViolations(){return hardViolations;}
        public int warningViolations(){return warnings;}
        public Long observedClaimEpoch(){return observedClaimEpoch;}
        public ReceiptState receiptState(){return receiptState;}
        public Long receiptEpoch(){return receiptEpoch;}
        public String receiptId(){return receiptId;}
        public Long committedSuccessSequence(){return committedSuccessSequence;}
        public String committedProjectionDigest(){return committedProjectionDigest;}
        /** A purported FINISHED receipt while hard checks failed must be visible, not silently marked healthy. */
        public boolean hardGateConflict(){return !hardGatePassed&&receiptState==ReceiptState.CHECKSUM_BOUND_FINISHED;}
        /** All candidates require durable GC pin references and an authorized transactional lifecycle later. */
        public List<PinCandidate> pinCandidates(){return pinCandidates;}
        public String digest(){return digest;}
    }
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static void add(Set<PinCandidate> pins,PinKind kind,String digest){
        if(digest!=null)pins.add(new PinCandidate(kind,digest));
    }
    /**
     * report is generated from the exact local candidate. trustedObservedEpoch is supplied by the
     * authorized coordinator from its claim, never taken from an untrusted receipt. verifyExact
     * checks binding and checksum only; receipt can be fabricated by anyone, so the state explicitly
     * says CHECKSUM_BOUND, not authenticated/durable/confirmed. This method has no side effects.
     */
    public static Evidence assemble(FrozenRun run,String trustedExpectedPolicyDigest,Report report,
                                    Long trustedObservedEpoch,TerminalEvidence terminal){
        Objects.requireNonNull(report);Objects.requireNonNull(run);
        ReceiverProtocol.requireDigest(trustedExpectedPolicyDigest);
        BindingEvidence b=report.binding();BusinessQualityV1.verifyRunBinding(b,run);
        require(b.policyDigest().equals(trustedExpectedPolicyDigest),"quality report is not the expected approved policy");
        require(trustedObservedEpoch==null||trustedObservedEpoch>0,"invalid claim epoch");
        if(terminal!=null){
            require(trustedObservedEpoch!=null,"receipt requires externally trusted claim epoch");
            terminal.verifyExact(run.claim(trustedObservedEpoch));
        }
        var pins=new TreeSet<PinCandidate>(Comparator.comparing(PinCandidate::kind).thenComparing(PinCandidate::digest));
        add(pins,PinKind.SOURCE_PROJECTION,b.sourceProjectionDigest());
        add(pins,PinKind.TARGET_PROJECTION,b.priorTargetProjectionDigest());
        add(pins,PinKind.TARGET_PROJECTION,b.nextTargetProjectionDigest());
        add(pins,PinKind.SOURCE_REGISTRATION,b.sourceRegistrationVersion());
        add(pins,PinKind.TARGET_REGISTRATION,b.targetRegistrationVersion());
        add(pins,PinKind.SOURCE_MODEL,b.sourceModelDigest());
        add(pins,PinKind.TARGET_MODEL,b.targetModelDigest());
        add(pins,PinKind.MAPPING,b.mappingDigest());
        add(pins,PinKind.QUALITY_POLICY,b.policyDigest());
        add(pins,PinKind.QUALITY_REPORT,report.digest());
        add(pins,PinKind.PLAN,b.planDigest());
        add(pins,PinKind.MANIFEST,b.manifestDigest());
        if(run.prior().successfulSequence()>0){
            add(pins,PinKind.SOURCE_PROJECTION,run.prior().sourceDigest());
            add(pins,PinKind.SOURCE_REGISTRATION,run.prior().sourceRegistrationVersion());
            add(pins,PinKind.MAPPING,run.prior().mappingVersion());
            add(pins,PinKind.TARGET_PROJECTION,run.prior().projection().digest());
        }
        if(terminal!=null){
            add(pins,PinKind.TERMINAL_RECEIPT,terminal.receiptId());
            add(pins,PinKind.TARGET_PROJECTION,terminal.committedProjectionDigest());
        }
        return new Evidence(report,trustedObservedEpoch,terminal,List.copyOf(pins));
    }
}
