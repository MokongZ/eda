package com.eda.platform;

import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.JdbcPlatformLedger.Reservation;
import com.eda.platform.JdbcPlatformLedger.RequestState;
import com.eda.platform.PlatformPlanningV2.*;
import java.time.Duration;
import java.util.Objects;

/**
 * P6 application entry for configured reference routes. Accept reserves before
 * observation; execute/reconcile/abort resume the same immutable plan only.
 * Legacy fixture execution remains separate and cannot advance v2 checkpoints.
 */
public final class PlatformRunServiceV2 {
    public record RunView(String runId,long sequence,String state,String terminalKind,String receiptId){}
    /** Bounded local-ledger evidence, not a fresh remote authentication or durable quality evaluation. */
    public record LineageView(String evidenceState,String qualityState,String laneId,String runId,long sequence,
                              String sourceRegistrationVersion,long sourceOrdinal,String sourceRevision,String sourceProjectionDigest,
                              String targetRegistrationVersion,String mappingVersion,String manifestDigest,String priorTargetProjectionDigest,
                              String nextTargetProjectionDigest,int batches,long events,String terminalKind,String receiptId,
                              Long committedSuccessSequence,String committedProjectionDigest){}
    private final Catalog catalog;
    private final JdbcPlatformLedger ledger;
    public PlatformRunServiceV2(Catalog catalog,JdbcPlatformLedger ledger){
        this.catalog=Objects.requireNonNull(catalog);this.ledger=Objects.requireNonNull(ledger);
    }
    private static void require(boolean value,String message){if(!value)throw new IllegalArgumentException(message);}
    private static Principal current(PlatformResumeCoordinatorV2.CurrentPrincipal actor){
        return Objects.requireNonNull(actor.resolve(),"authenticated principal required");
    }
    private static String keyDigest(String key){
        require(key!=null&&key.matches("[A-Za-z0-9_-]{16,128}"),"bounded idempotency key required");
        var d=new ReceiverProtocol.Digester("eda-v2-request-key");d.add(key);return d.finish();
    }
    private Binding planPermission(Principal actor,Selection selection){
        Binding binding=catalog.authorize(actor,selection,Permission.PLAN);
        require(binding==catalog.authorize(actor,selection,Permission.EXECUTE),"active route changed");
        return binding;
    }
    private static boolean sameVersion(Binding b,Reservation r){
        return b.route().equals(r.route())&&b.sourceVersion().equals(r.sourceVersion())
                &&b.targetVersion().equals(r.targetVersion())&&b.mappingVersion().equals(r.mappingVersion());
    }
    private RunView view(Reservation r){
        if(r.state()!=RequestState.FROZEN)return new RunView(r.runId(),r.sequence(),r.state().name(),null,null);
        var exact=ledger.loadFrozen(r.route(),r.sequence());
        require(exact.runId().equals(r.runId()),"request/frozen identity mismatch");
        var terminal=exact.terminal();
        if(terminal.isEmpty())return new RunView(r.runId(),r.sequence(),"FROZEN",null,null);
        var receipt=terminal.orElseThrow();
        return new RunView(r.runId(),r.sequence(),"TERMINAL",receipt.kind().name(),receipt.receiptId());
    }
    /** Accepting a request freezes payload but does not write to target; call execute explicitly. */
    public RunView accept(Selection selection,String idempotencyKey,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Principal first=current(auth);
        Binding binding=planPermission(first,selection);
        String digest=keyDigest(idempotencyKey);
        // If DB reply is uncertain, do not guess or automatically reserve a different request.
        Reservation r=ledger.reserve(binding,first.id(),digest);
        if(r.state()!=RequestState.RESERVED)return view(r);
        require(sameVersion(binding,r),"reserved historical config changed; explicitly cancel before new key");
        try{
            Checkpoint prior=ledger.loadCheckpoint(binding.route());
            require(prior.consumed()==r.sequence()-1,"reserved checkpoint changed");
            FrozenRun run=catalog.plan(first,selection,prior,r.runId());
            Principal fresh=current(auth);
            require(fresh.id().equals(first.id())&&planPermission(fresh,selection)==binding,"authorization or binding changed");
            ledger.freezeReserved(run,r);
            return view(ledger.requestByKey(binding.route(),first.id(),digest));
        }catch(RuntimeException uncertain){
            // A parallel planner may have won, an operator may have cancelled, or COMMIT
            // may have completed without reply. Resolve only the same authorized request.
            try{
                Principal fresh=current(auth);
                require(fresh.id().equals(first.id())&&planPermission(fresh,selection)==binding,"authorization changed");
                Reservation exact=ledger.requestByKey(binding.route(),first.id(),digest);
                require(exact.runId().equals(r.runId()),"request identity changed");
                if(exact.state()!=RequestState.RESERVED)return view(exact);
            }catch(RuntimeException pending){uncertain.addSuppressed(pending);}
            throw new IllegalStateException("request not confirmed frozen; retry same idempotency key or cancel exact reservation",uncertain);
        }
    }
    private Reservation exact(Selection selection,String runId,long sequence,Principal actor,Permission permission){
        Binding binding=catalog.authorize(actor,selection,permission);
        Reservation request=ledger.requestById(binding.route(),runId);
        require(request.sequence()==sequence,"request sequence mismatch");
        return request;
    }
    public RunView status(Selection selection,String runId,long sequence,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        return view(exact(selection,runId,sequence,current(auth),Permission.OBSERVE));
    }
    /** Resolve lost accept reply or planning failure without reading the source again. */
    public RunView statusByKey(Selection selection,String idempotencyKey,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Principal actor=current(auth);
        Binding binding=planPermission(actor,selection);
        return view(ledger.requestByKey(binding.route(),actor.id(),keyDigest(idempotencyKey)));
    }
    /**
     * Exact key lookup for control-plane recovery without conflating auth failure and absence.
     * The initiating principal with PLAN+EXECUTE or an authorized lane operator (ABORT) may resolve
     * the exact reservation owned by initiatingPrincipal without reading the source.
     */
    public java.util.Optional<RunView> findByKeyForRecovery(Selection selection,String initiatingPrincipal,
            String idempotencyKey,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        require(initiatingPrincipal!=null&&!initiatingPrincipal.isBlank(),"initiating principal required");
        Principal actor=current(auth);
        Binding binding=actor.id().equals(initiatingPrincipal)
                &&actor.grants().contains(new Grant(selection,Permission.PLAN))
                &&actor.grants().contains(new Grant(selection,Permission.EXECUTE))
                ? planPermission(actor,selection)
                : catalog.authorize(actor,selection,Permission.ABORT);
        return ledger.findRequestByKey(binding.route(),initiatingPrincipal,keyDigest(idempotencyKey)).map(this::view);
    }
    /** Gives authorized lane operators the exact run ID needed for cancelling abandoned reservations. */
    public java.util.Optional<RunView> pending(Selection selection,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Binding binding=catalog.authorize(current(auth),selection,Permission.ABORT);
        return ledger.pendingReservation(binding.route()).map(this::view);
    }
    public java.util.Optional<RunView> pendingRequest(Selection selection,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Principal actor=current(auth);
        Permission permission=actor.grants().contains(new Grant(selection,Permission.OBSERVE))
                ? Permission.OBSERVE : Permission.ABORT;
        Binding binding=catalog.authorize(actor,selection,permission);
        return ledger.pendingRequest(binding.route()).map(this::view);
    }
    public JdbcPlatformLedger.Usage capacity(Selection selection,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        return ledger.capacity(catalog.authorize(current(auth),selection,Permission.OBSERVE).route());
    }
    public LineageView lineage(Selection selection,String runId,long sequence,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Reservation request=exact(selection,runId,sequence,current(auth),Permission.OBSERVE);
        require(request.state()==RequestState.FROZEN,"lineage requires a frozen request");
        var persisted=ledger.loadFrozen(request.route(),sequence);
        require(persisted.runId().equals(runId),"request/frozen identity mismatch");
        var manifest=persisted.manifest();var plan=manifest.plan();var terminal=persisted.terminal().orElse(null);
        return new LineageView("VERIFIED_LOCAL_LEDGER","NOT_EVALUATED",request.route().laneId(),runId,sequence,
                persisted.sourceVersion(),persisted.sourceOrdinal(),persisted.sourceRevision(),persisted.sourceDigest(),
                plan.targetRegistrationVersion(),plan.mappingVersion(),manifest.digest(),plan.priorProjectionDigest(),
                plan.nextProjectionDigest(),manifest.batches().size(),manifest.batches().stream().mapToLong(b->b.events().size()).sum(),
                terminal==null?null:terminal.kind().name(),terminal==null?null:terminal.receiptId(),terminal==null?null:terminal.committedSuccessSequence(),
                terminal==null?null:terminal.committedProjectionDigest());
    }
    public RunView cancel(Selection selection,String runId,long sequence,PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Principal actor=current(auth);
        Reservation r=exact(selection,runId,sequence,actor,Permission.ABORT);
        Principal fresh=current(auth);
        require(actor.id().equals(fresh.id()),"authorization changed");
        catalog.authorize(fresh,selection,Permission.ABORT);
        return view(ledger.cancelReservation(r.route(),runId,sequence));
    }
    public RunView resume(Selection selection,String runId,long sequence,PlatformResumeCoordinatorV2.Mode mode,
                          PlatformResumeCoordinatorV2.CurrentPrincipal auth){
        Permission permission=switch(mode){
            case EXECUTE->Permission.EXECUTE;case RECONCILE->Permission.RECONCILE;case ABORT->Permission.ABORT;
        };
        Principal actor=current(auth);
        Reservation r=exact(selection,runId,sequence,actor,permission);
        require(r.state()==RequestState.FROZEN,"only frozen request can resume");
        if(mode==PlatformResumeCoordinatorV2.Mode.EXECUTE)
            require(r.principal().equals(actor.id())&&planPermission(actor,selection).route().equals(r.route()),
                    "original actor must retain planning and execution permissions");
        var coordinator=new PlatformResumeCoordinatorV2(catalog,ledger,()->{
            Principal fresh=current(auth);
            require(actor.id().equals(fresh.id()),"authorization changed");
            return fresh;
        },Duration.ofSeconds(60));
        coordinator.resume(selection,sequence,mode);
        Principal fresh=current(auth);
        require(actor.id().equals(fresh.id()),"authorization changed");
        return view(exact(selection,runId,sequence,fresh,permission));
    }
}
