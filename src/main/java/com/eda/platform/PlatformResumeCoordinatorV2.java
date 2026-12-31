package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.platform.PlatformPlanningV2.*;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * B2-P4 trusted server-side RESUME-ONLY coordinator.
 * No public endpoint/new-request acceptance, no source reread or remapping.
 * Requires actual Pg-validated ledger/migration, retained content-addressed
 * historical config, fresh trusted authorization, and a reference target.
 */
public final class PlatformResumeCoordinatorV2 {
    public enum Mode { EXECUTE, ABORT, RECONCILE }
    public enum State { CONFIRMED, ALREADY_CONFIRMED, NO_TERMINAL_PENDING }
    public record Outcome(State state,TerminalEvidence receipt) {}
    /** Resolver is trusted server-owned authentication/authorization, never a client DTO. */
    @FunctionalInterface public interface CurrentPrincipal { Principal resolve(); }
    private final Catalog catalog;
    private final JdbcPlatformLedger ledger;
    private final CurrentPrincipal auth;
    private final Duration leaseTtl;
    public PlatformResumeCoordinatorV2(Catalog catalog,JdbcPlatformLedger ledger,CurrentPrincipal auth,Duration leaseTtl){
        this.catalog=Objects.requireNonNull(catalog);this.ledger=Objects.requireNonNull(ledger);
        this.auth=Objects.requireNonNull(auth);this.leaseTtl=Objects.requireNonNull(leaseTtl);
        if(leaseTtl.getSeconds()<30||leaseTtl.getSeconds()>120||leaseTtl.getNano()!=0)
            throw new IllegalArgumentException("reference coordinator needs bounded lease 30–120s");
    }
    private static Permission permission(Mode mode){
        return switch(Objects.requireNonNull(mode)){
            case EXECUTE->Permission.EXECUTE;case ABORT->Permission.ABORT;case RECONCILE->Permission.RECONCILE;
        };
    }
    private Principal current(){return Objects.requireNonNull(auth.resolve(),"current principal unavailable");}
    private Principal fresh(String actorId){
        Principal principal=current();
        if(!principal.id().equals(actorId))throw new IllegalArgumentException("resume authentication subject changed");
        return principal;
    }
    /**
     * Derive lane from an authorized configured Selection (not caller-chosen lane
     * identity); only then load the exact existing sequence.
     */
    public Outcome resume(Selection selection,long sequence,Mode mode){
        if(sequence<=0)throw new IllegalArgumentException("existing run sequence required");
        Permission permission=permission(mode);
        Principal principal=current();
        String actorId=principal.id();
        if(mode==Mode.EXECUTE)catalog.authorize(principal,selection,Permission.PLAN);
        Binding binding=catalog.authorize(principal,selection,permission);
        JdbcPlatformLedger.VerifiedFrozen persisted=ledger.loadFrozen(binding.route(),sequence);
        FrozenRun run=catalog.restore(fresh(actorId),ledger,persisted,permission);
        if(persisted.terminal().isPresent())return new Outcome(State.ALREADY_CONFIRMED,persisted.terminal().orElseThrow());
        catalog.checkPermission(fresh(actorId),run,permission);
        JdbcPlatformLedger.Lease lease;
        try{lease=ledger.acquire(binding.route().laneId(),sequence,leaseTtl);}
        catch(RuntimeException uncertain){
            // Acquisition may race a completed run or have an unknown commit. Exact authorized
            // reload only: no remote operation or guessed new lease/sequence.
            try{
                catalog.checkPermission(fresh(actorId),run,permission);
                JdbcPlatformLedger.VerifiedFrozen exact=ledger.loadFrozen(binding.route(),sequence);
                FrozenRun verified=catalog.restore(fresh(actorId),ledger,exact,permission);
                if(verified.manifest().equals(run.manifest())&&exact.terminal().isPresent())
                    return new Outcome(State.ALREADY_CONFIRMED,exact.terminal().orElseThrow());
            }catch(RuntimeException pending){uncertain.addSuppressed(pending);}
            throw new IllegalStateException("exact frozen lease acquisition unconfirmed; retain sequence",uncertain);
        }
        if(!lease.manifest().equals(run.manifest()))throw new IllegalStateException("frozen manifest changed; reconcile exact run");
        Claim claim=run.claim(lease.epoch());Checkpoint prior=run.prior();
        try{
            // Exact terminal lookup precedes *any* receiver mutation under the adopted lease.
            lease=heartbeat(actorId,run,permission,lease);
            Optional<TerminalEvidence> existing=catalog.existingTerminal(fresh(actorId),run,claim,permission);
            if(existing.isPresent())return confirm(actorId,run,claim,prior,lease,existing.get().kind(),permission);
            if(mode==Mode.RECONCILE){
                // No remote mutation in this mode. No exact receipt yet; same run remains pending.
                catalog.checkPermission(fresh(actorId),run,permission);ledger.release(lease);
                return new Outcome(State.NO_TERMINAL_PENDING,null);
            }
            lease=heartbeat(actorId,run,permission,lease);
            if(mode==Mode.ABORT){
                // Reference receiver claim has no visible business effect: fence/stage reservation only.
                catalog.claimForAbort(fresh(actorId),run,claim,prior);
                lease=heartbeat(actorId,run,permission,lease);
                catalog.abort(fresh(actorId),run,claim,prior);
                return confirm(actorId,run,claim,prior,lease,TerminalKind.ABORTED,permission);
            }
            catalog.claim(fresh(actorId),run,claim,prior);
            for(Batch batch:run.manifest().batches()){
                lease=heartbeat(actorId,run,permission,lease);
                catalog.apply(fresh(actorId),run,claim,prior,batch);
            }
            lease=heartbeat(actorId,run,permission,lease);
            catalog.finish(fresh(actorId),run,claim,prior);
            return confirm(actorId,run,claim,prior,lease,TerminalKind.FINISHED,permission);
        }catch(RuntimeException uncertain){
            // Unknown target *or* DB commit result. Never create a new sequence, refetch
            // source, remap, or release a potentially in-flight target mutation.
            // First reload the exact durable plan; terminal row may already have committed.
            try{
                catalog.checkPermission(fresh(actorId),run,permission);
                JdbcPlatformLedger.VerifiedFrozen exact=ledger.loadFrozen(binding.route(),sequence);
                FrozenRun verified=catalog.restore(fresh(actorId),ledger,exact,permission);
                if(!verified.manifest().equals(run.manifest()))throw new IllegalStateException("persisted manifest changed");
                if(exact.terminal().isPresent())return new Outcome(State.ALREADY_CONFIRMED,exact.terminal().orElseThrow());
                // Target read only, same epoch/plan. A later wake can adopt if lease expired.
                lease=heartbeat(actorId,run,permission,lease);
                var terminal=catalog.existingTerminal(fresh(actorId),run,claim,permission);
                if(terminal.isPresent())return confirm(actorId,run,claim,prior,lease,terminal.get().kind(),permission);
            }catch(RuntimeException pending){uncertain.addSuppressed(pending);}
            throw new IllegalStateException("existing frozen run outcome not confirmed; retain sequence and reconcile",uncertain);
        }
    }
    private JdbcPlatformLedger.Lease heartbeat(String actorId,FrozenRun run,Permission permission,JdbcPlatformLedger.Lease lease){
        catalog.checkPermission(fresh(actorId),run,permission);
        return ledger.heartbeat(lease,leaseTtl);
    }
    private Outcome confirm(String actorId,FrozenRun run,Claim claim,Checkpoint prior,JdbcPlatformLedger.Lease lease,TerminalKind kind,Permission permission){
        lease=heartbeat(actorId,run,permission,lease);
        // Catalog reads *authenticated existing terminal* again; checksum alone isn't auth.
        Confirmation confirmation=catalog.confirm(fresh(actorId),run,claim,prior,kind);
        JdbcPlatformLedger.Result result=ledger.confirm(lease,confirmation);
        return new Outcome(result==JdbcPlatformLedger.Result.CONFIRMED?State.CONFIRMED:State.ALREADY_CONFIRMED,confirmation.receipt());
    }
}
