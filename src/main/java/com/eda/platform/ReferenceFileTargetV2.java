package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.platform.PlatformPlanningV2.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Independent local reference filesystem target. One bounded state file is the
 * business projection AND receiver ledger. Not production/HA/shared-filesystem support.
 * Stable lock, force temp, atomic replace, force directory and its pre-existing parent; unknown result => exact reload.
 */
public final class ReferenceFileTargetV2 implements TargetTransport {
    private static final int MAX_STATE=64*1024*1024,MAX_TERMINALS=1000;
    private static final ReentrantLock JVM_LOCK=new ReentrantLock(); // conservative: serialize local roots in this JVM
    private final Path root,lock,state;
    private final Route route;
    enum FaultPoint { BEFORE_RENAME,AFTER_RENAME }
    @FunctionalInterface interface Fault { void at(FaultPoint p)throws IOException; }
    private final Fault fault;
    @FunctionalInterface private interface Operation<T>{T run(State state)throws IOException;}

    public ReferenceFileTargetV2(Path directory,Route route,boolean create){this(directory,route,create,p->{});}
    ReferenceFileTargetV2(Path directory,Route route,boolean create,Fault fault){
        this.route=Objects.requireNonNull(route);this.fault=Objects.requireNonNull(fault);
        try{
            Path dir=directory.toAbsolutePath().normalize();
            check(dir.getParent()!=null&&Files.isDirectory(dir.getParent()),"pre-existing parent required");
            if(create)Files.createDirectory(dir,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            check(Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS)&&!Files.isSymbolicLink(dir),"private directory required");
            root=dir.toRealPath();
            check(root.getParent()!=null,"target root must have a pre-existing parent");
            var perms=Files.getPosixFilePermissions(root,LinkOption.NOFOLLOW_LINKS);
            check(perms.stream().noneMatch(p->p.name().startsWith("GROUP_")||p.name().startsWith("OTHERS_")),"target directory not private");
            lock=root.resolve("stable.lock");state=root.resolve("target-state.bin");
            if(create){
                Files.createFile(lock,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                withLock(()->{check(!Files.exists(state,LinkOption.NOFOLLOW_LINKS),"target already initialized");
                    save(new State(0,0,0,Projection.empty(),null,0,List.of()));return null;});
            }else withLock(()->{read();forceCurrent();return null;});
        }catch(IOException e){throw unknown(e);}
    }
    private static void check(boolean b,String why){if(!b)throw new IllegalArgumentException(why);}
    private static IllegalStateException unknown(Exception e){return new IllegalStateException("file target outcome unconfirmed; reload exact claim",e);}
    private static String sha(byte[] bytes){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    @FunctionalInterface private interface Locked<T>{T run()throws IOException;}
    private <T>T withLock(Locked<T> task)throws IOException{
        boolean jvm=false;
        try{
            jvm=JVM_LOCK.tryLock(5,TimeUnit.SECONDS);check(jvm,"local target lock deadline");
            check(Files.isRegularFile(lock,LinkOption.NOFOLLOW_LINKS),"stable target lock missing");
            try(FileChannel channel=FileChannel.open(lock,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                FileLock acquired=null;
                while(acquired==null&&System.nanoTime()<deadline){acquired=channel.tryLock();if(acquired==null)Thread.sleep(25);}
                check(acquired!=null,"cross-process target lock deadline");
                try(FileLock held=acquired){check(held.isValid(),"invalid target lock");return task.run();}
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("target lock interrupted",interrupted);}
        finally{if(jvm)JVM_LOCK.unlock();}
    }
    private <T>T locked(Operation<T> work){
        try{return withLock(()->{State s=read();forceCurrent();return work.run(s);});}
        catch(IOException e){throw unknown(e);}
    }
    private record State(long consumed,long success,long epoch,Projection projection,Manifest pending,int applied,List<TerminalEvidence> receipts){}
    private static final class Bounded extends ByteArrayOutputStream{
        @Override public synchronized void write(int b){check(count<MAX_STATE,"state byte cap");super.write(b);}
        @Override public synchronized void write(byte[] b,int off,int n){check(n>=0&&n<=MAX_STATE-count,"state byte cap");super.write(b,off,n);}
    }
    private static void bytes(DataOutputStream s,byte[] b)throws IOException{
        if(b==null){s.writeInt(-1);return;}check(b.length<=MAX_STATE,"state field cap");s.writeInt(b.length);s.write(b);
    }
    private static byte[] bytes(DataInputStream s,boolean nullable,int cap)throws IOException{
        int n=s.readInt();if(n==-1&&nullable)return null;
        check(n>=0&&n<=cap&&n<=s.available(),"state field length");byte[] b=s.readNBytes(n);check(b.length==n,"truncated state");return b;
    }
    private static void text(DataOutputStream s,String v)throws IOException{
        if(v==null){bytes(s,null);return;}
        ByteBuffer b=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(java.nio.CharBuffer.wrap(v));
        check(b.remaining()<=4096,"state text cap");byte[] a=new byte[b.remaining()];b.get(a);bytes(s,a);
    }
    private static String text(DataInputStream s,boolean nullable)throws IOException{
        byte[] b=bytes(s,nullable,4096);
        if(b==null)return null;
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString();
    }
    private static void receipt(DataOutputStream s,TerminalEvidence t)throws IOException{
        text(s,t.laneId());text(s,t.planDigest());s.writeLong(t.sequence());text(s,t.batchId());s.writeLong(t.receiverEpoch());
        text(s,t.manifestDigest());text(s,t.kind().name());s.writeLong(t.committedSuccessSequence());text(s,t.committedProjectionDigest());text(s,t.receiptId());
    }
    private static TerminalEvidence receipt(DataInputStream s)throws IOException{
        return new TerminalEvidence(text(s,false),text(s,false),s.readLong(),text(s,false),s.readLong(),text(s,false),
                TerminalKind.valueOf(text(s,false)),s.readLong(),text(s,true),text(s,false));
    }
    private byte[] encode(State st)throws IOException{
        var raw=new Bounded();
        try(var out=new DataOutputStream(raw)){
            text(out,"eda-reference-file-body-v2");text(out,route.laneId());
            out.writeLong(st.consumed);out.writeLong(st.success);out.writeLong(st.epoch);
            bytes(out,PlatformStoredCodec.encodeProjection(st.projection));
            bytes(out,st.pending==null?null:PlatformStoredCodec.encodeManifest(st.pending));
            out.writeInt(st.applied);out.writeInt(st.receipts.size());
            for(var r:st.receipts)receipt(out,r);
        }
        byte[] body=raw.toByteArray();
        var wrapped=new Bounded();
        try(var out=new DataOutputStream(wrapped)){text(out,"eda-reference-file-state-v2");bytes(out,body);text(out,sha(body));}
        return wrapped.toByteArray();
    }
    private State decode(byte[] raw)throws IOException{
        byte[] body;
        try(var in=new DataInputStream(new ByteArrayInputStream(raw))){
            check("eda-reference-file-state-v2".equals(text(in,false)),"state version mismatch");
            body=bytes(in,false,MAX_STATE);
            check(sha(body).equals(text(in,false))&&in.available()==0,"state digest or trailing bytes");
        }
        State st;
        try(var in=new DataInputStream(new ByteArrayInputStream(body))){
            check("eda-reference-file-body-v2".equals(text(in,false))&&route.laneId().equals(text(in,false)),"state route mismatch");
            long consumed=in.readLong(),success=in.readLong(),epoch=in.readLong();
            Projection projection=PlatformStoredCodec.decodeProjection(bytes(in,false,PlatformStoredCodec.MAX_PROJECTION_BYTES));
            byte[] m=bytes(in,true,PlatformStoredCodec.MAX_MANIFEST_BYTES);
            Manifest pending=m==null?null:PlatformStoredCodec.decodeManifest(m);
            int applied=in.readInt(),count=in.readInt();check(count>=0&&count<=MAX_TERMINALS,"terminal retention cap");
            var receipts=new ArrayList<TerminalEvidence>();for(int i=0;i<count;i++)receipts.add(receipt(in));
            check(in.available()==0,"trailing state body");
            st=new State(consumed,success,epoch,projection,pending,applied,List.copyOf(receipts));
        }
        validate(st);
        check(Arrays.equals(raw,encode(st)),"noncanonical state bytes");
        return st;
    }
    private static String receiptDigest(TerminalEvidence r){
        var d=new ReceiverProtocol.Digester("eda-platform-terminal-v2");
        for(String f:new String[]{r.laneId(),r.planDigest(),Long.toString(r.sequence()),r.batchId(),Long.toString(r.receiverEpoch()),
                r.manifestDigest(),r.kind().name(),Long.toString(r.committedSuccessSequence()),r.committedProjectionDigest()})d.add(f);
        return d.finish();
    }
    private void validate(State s){
        check(s.consumed>=0&&s.consumed<=MAX_TERMINALS&&s.consumed==s.receipts.size()&&s.success>=0&&s.success<=s.consumed&&s.epoch>=0,
                "invalid state sequences");
        long success=0,epoch=0,seq=0;String projection=null;
        for(TerminalEvidence t:s.receipts){
            check(t.laneId().equals(route.laneId())&&t.sequence()==++seq&&t.receiverEpoch()>epoch
                    &&t.receiptId().equals(receiptDigest(t)),"terminal history drift");
            epoch=t.receiverEpoch();
            if(t.kind()==TerminalKind.FINISHED){
                check(t.committedSuccessSequence()==seq&&t.committedProjectionDigest()!=null,"success receipt mismatch");
                success=seq;projection=t.committedProjectionDigest();
            }else check(t.committedSuccessSequence()==success&&Objects.equals(t.committedProjectionDigest(),projection),"abort moved success baseline");
        }
        check(success==s.success&&s.epoch>=epoch&&(success==0?s.projection.entries().isEmpty():s.projection.digest().equals(projection)),"state projection baseline drift");
        if(s.pending==null)check(s.applied==0&&s.epoch==epoch,"unclaimed staging or epoch");
        else{
            baseline(s,s.pending);
            check(s.epoch>epoch&&s.applied>=0&&s.applied<=s.pending.batches().size(),"pending state drift");
        }
    }
    private void baseline(State st,Manifest m){
        Plan p=m.plan();
        check(p.route().equals(route)&&m.sequence()==st.consumed+1&&m.sequence()<=MAX_TERMINALS
                &&p.priorSuccessSequence()==st.success
                &&Objects.equals(p.priorProjectionDigest(),st.success==0?null:st.projection.digest()),"file target prior projection/sequence mismatch");
    }
    private State read()throws IOException{
        check(Files.isRegularFile(state,LinkOption.NOFOLLOW_LINKS),"state missing; no implicit initialization");
        long n=Files.size(state);check(n>0&&n<=MAX_STATE,"state byte cap");
        try(InputStream in=Files.newInputStream(state,LinkOption.NOFOLLOW_LINKS)){
            byte[] raw=in.readNBytes((int)n+1);check(raw.length==n,"state file changed");
            return decode(raw);
        }
    }
    private void forceDirectory()throws IOException{
        try(FileChannel dir=FileChannel.open(root,StandardOpenOption.READ)){dir.force(true);}
        // Parent must pre-exist and be durable. Force its entry for this root before any ACK.
        try(FileChannel parent=FileChannel.open(root.getParent(),StandardOpenOption.READ)){parent.force(true);}
    }
    private void forceCurrent()throws IOException{
        try(FileChannel file=FileChannel.open(state,StandardOpenOption.READ,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){file.force(true);}
        forceDirectory();
    }
    private void save(State next)throws IOException{
        validate(next);byte[] raw=encode(next);
        Path temp=Files.createTempFile(root,".pending-",".bin",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try{
            try(FileChannel file=FileChannel.open(temp,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
                ByteBuffer buf=ByteBuffer.wrap(raw);while(buf.hasRemaining())file.write(buf);file.force(true);
            }
            fault.at(FaultPoint.BEFORE_RENAME);
            Files.move(temp,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            fault.at(FaultPoint.AFTER_RENAME);
            forceDirectory();
        }finally{Files.deleteIfExists(temp);}
    }
    private Optional<TerminalEvidence> terminal(State s,Claim c){
        check(c.manifest().plan().route().equals(route),"file target route mismatch");
        long seq=c.manifest().sequence();
        if(seq>s.consumed)return Optional.empty();
        TerminalEvidence t=s.receipts.get((int)seq-1);t.verifyExact(c);return Optional.of(t);
    }
    @Override public Optional<TerminalEvidence> terminal(Claim c){return locked(s->terminal(s,c));}
    @Override public void claim(Claim c){
        locked(s->{
            check(terminal(s,c).isEmpty(),"exact terminal exists");
            baseline(s,c.manifest());
            if(s.pending==null){
                check(c.epoch()>s.epoch,"stale file target epoch");
                save(new State(s.consumed,s.success,c.epoch(),s.projection,c.manifest(),0,s.receipts));
            }else{
                check(s.pending.equals(c.manifest())&&c.epoch()>=s.epoch,"pending claim/fence mismatch");
                if(c.epoch()>s.epoch)save(new State(s.consumed,s.success,c.epoch(),s.projection,s.pending,s.applied,s.receipts));
            }
            return null;
        });
    }
    private void active(State s,Claim c){check(s.pending!=null&&s.pending.equals(c.manifest())&&s.epoch==c.epoch(),"inactive or stale file claim");}
    @Override public String apply(Claim c,Batch batch){
        return locked(s->{
            active(s,c);
            check(batch.ordinal()<s.pending.batches().size()&&s.pending.batches().get(batch.ordinal()).equals(batch),"batch not frozen");
            if(batch.ordinal()==s.applied){
                save(new State(s.consumed,s.success,s.epoch,s.projection,s.pending,s.applied+1,s.receipts));
            }else check(batch.ordinal()<s.applied,"noncontiguous staging");
            return batch.digest();
        });
    }
    private Projection effect(State s){
        var rows=new TreeMap<>(s.projection.entries());
        for(Batch b:s.pending.batches())for(Event e:b.events()){
            String key=e.key().identity();Entry old=rows.get(key);
            check(Objects.equals(old==null?null:old.payload().digest(),e.beforeDigest()),"file target prior payload mismatch");
            if(old!=null)check(old.key().equals(e.key()),"file target key mismatch");
            if(e.operation()==com.eda.delivery.protocol.PlatformWireV2.Operation.DELETE){check(old!=null,"delete missing");rows.remove(key);}
            else{
                check((old==null)==(e.operation()==com.eda.delivery.protocol.PlatformWireV2.Operation.CREATE),"invalid target upsert");
                rows.put(key,new Entry(e.key(),e.after()));
            }
            check(rows.size()<=PlatformPlanningV2.MAX_PROJECTION_KEYS,"file target live key cap");
        }
        Projection next=new Projection(new ArrayList<>(rows.values()));
        check(next.digest().equals(s.pending.plan().nextProjectionDigest()),"file target next projection mismatch");return next;
    }
    private TerminalEvidence finalizeClaim(Claim c,TerminalKind kind){
        return locked(s->{
            Optional<TerminalEvidence> prior=terminal(s,c);
            if(prior.isPresent()){
                TerminalEvidence t=prior.get();
                check(t.kind()==kind&&t.receiverEpoch()==c.epoch(),"terminal kind/attempt mismatch");return t;
            }
            active(s,c);baseline(s,c.manifest());
            Projection next=s.projection;
            if(kind==TerminalKind.FINISHED){check(s.applied==s.pending.batches().size(),"incomplete staged manifest");next=effect(s);}
            TerminalEvidence terminal=TerminalEvidence.of(c,kind);
            var list=new ArrayList<>(s.receipts);list.add(terminal);
            save(new State(c.manifest().sequence(),terminal.committedSuccessSequence(),s.epoch,next,null,0,List.copyOf(list)));
            return terminal;
        });
    }
    @Override public TerminalEvidence finish(Claim c){return finalizeClaim(c,TerminalKind.FINISHED);}
    @Override public TerminalEvidence abort(Claim c){return finalizeClaim(c,TerminalKind.ABORTED);}
    public record Snapshot(long consumed,long successful,long epoch,Projection projection,int terminalCount){}
    /** Trusted local observer only; validated state file, not raw ledger public endpoint. */
    public Snapshot inspect(){return locked(s->new Snapshot(s.consumed,s.success,s.epoch,s.projection,s.receipts.size()));}
}
