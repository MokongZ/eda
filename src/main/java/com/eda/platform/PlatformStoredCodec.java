package com.eda.platform;

import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.enums.AccessMode;
import com.eda.platform.PlatformPlanningV2.Entry;
import com.eda.platform.PlatformPlanningV2.Projection;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Bounded, canonical persisted reference manifest/projection framing. No Java object serialization. */
public final class PlatformStoredCodec {
    public static final int MAX_MANIFEST_BYTES=16*1024*1024,MAX_PROJECTION_BYTES=40*1024*1024,MAX_BATCH_BYTES=1536*1024;
    private PlatformStoredCodec(){}
    private static void check(boolean ok,String message){if(!ok)throw new IllegalArgumentException(message);}
    @FunctionalInterface private interface Writer{void write(DataOutputStream out)throws IOException;}
    @FunctionalInterface private interface Parser<T>{T read(DataInputStream in)throws IOException;}
    private static final class Bounded extends ByteArrayOutputStream{
        final int limit;
        Bounded(int limit){this.limit=limit;}
        @Override public synchronized void write(int b){check(count<limit,"persisted frame cap");super.write(b);}
        @Override public synchronized void write(byte[] b,int off,int n){check(n>=0&&n<=limit-count,"persisted frame cap");super.write(b,off,n);}
    }
    private static byte[] encode(int limit,Writer writer){
        try{var raw=new Bounded(limit);try(var out=new DataOutputStream(raw)){writer.write(out);}return raw.toByteArray();}
        catch(IOException e){throw new IllegalArgumentException("invalid persisted frame",e);}
    }
    private static <T>T decode(byte[] supplied,int cap,Parser<T> parser){
        check(supplied!=null&&supplied.length<=cap,"persisted frame cap");
        try(var in=new DataInputStream(new ByteArrayInputStream(supplied.clone()))){
            T value=parser.read(in);check(in.available()==0,"trailing stored bytes");return value;
        }catch(IOException e){throw new IllegalArgumentException("invalid stored frame",e);}
    }
    private static void text(DataOutputStream out,String value)throws IOException{
        if(value==null){out.writeInt(-1);return;}
        check(value.length()<=8192,"stored text cap");
        ByteBuffer b=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
        int n=b.remaining();check(n<=8192,"stored text cap");byte[] raw=new byte[n];b.get(raw);bytes(out,raw);
    }
    private static void bytes(DataOutputStream out,byte[] raw)throws IOException{
        if(raw==null){out.writeInt(-1);return;}
        out.writeInt(raw.length);out.write(raw);
    }
    private static byte[] bytes(DataInputStream in,boolean nullable,int limit)throws IOException{
        int n=in.readInt();if(n==-1&&nullable)return null;
        check(n>=0&&n<=limit&&n<=in.available(),"stored byte length");byte[] raw=in.readNBytes(n);
        check(raw.length==n,"truncated stored bytes");return raw;
    }
    private static String text(DataInputStream in,boolean nullable)throws IOException{
        byte[] raw=bytes(in,nullable,8192);if(raw==null)return null;
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
    }
    private static void prefix(DataInputStream in,String domain)throws IOException{
        check(domain.equals(text(in,false)),"stored codec version mismatch");
    }
    private static String req(DataInputStream in)throws IOException{return text(in,false);}
    private static void key(DataOutputStream out,Key k)throws IOException{
        for(String f:new String[]{k.subject().name(),k.container(),k.resourceType(),k.id(),k.direction(),k.relationType(),
                k.targetContainer(),k.targetResourceType(),k.targetId(),k.relationId()})text(out,f);
    }
    private static Key key(DataInputStream in)throws IOException{
        return new Key(Subject.valueOf(req(in)),req(in),req(in),req(in),text(in,true),text(in,true),
                text(in,true),text(in,true),text(in,true),text(in,true));
    }
    public static byte[] encodeKey(Key k){return encode(8192,out->{text(out,"eda-v2-stored-key");key(out,k);});}
    public static byte[] encodeProjection(Projection p){
        return encode(MAX_PROJECTION_BYTES,out->{
            text(out,"eda-v2-stored-projection");out.writeInt(p.entries().size());
            for(Entry e:p.entries().values()){key(out,e.key());bytes(out,e.payload().bytes());}
            text(out,p.digest());
        });
    }
    public static Projection decodeProjection(byte[] supplied){
        check(supplied!=null&&supplied.length<=MAX_PROJECTION_BYTES,"stored projection cap");byte[] raw=supplied.clone();
        Projection p=decode(raw,MAX_PROJECTION_BYTES,in->{
            prefix(in,"eda-v2-stored-projection");int n=in.readInt();
            check(n>=0&&n<=PlatformPlanningV2.MAX_PROJECTION_KEYS,"stored projection row cap");
            List<Entry> entries=new ArrayList<>();long used=0;
            for(int i=0;i<n;i++){
                Key k=key(in);byte[] payload=bytes(in,false,256*1024);
                used+=payload.length;check(used<=PlatformPlanningV2.MAX_PROJECTION_PAYLOAD_BYTES,"stored projection payload cap");
                entries.add(new Entry(k,ProjectionPayload.decode(payload)));
            }
            var result=new Projection(entries);check(result.digest().equals(req(in)),"stored projection digest mismatch");return result;
        });
        check(Arrays.equals(raw,encodeProjection(p)),"noncanonical stored projection");return p;
    }
    private static void plan(DataOutputStream out,Plan p)throws IOException{
        Route r=p.route();
        for(String f:new String[]{r.sourceId(),r.scopeKey(),r.accessMode().name(),r.targetId(),r.physicalTargetId(),r.partition(),
                p.sourceRegistrationVersion(),p.targetRegistrationVersion(),p.mappingVersion(),p.sourceRevision(),p.sourceSnapshotDigest()})text(out,f);
        out.writeLong(p.priorSuccessSequence());text(out,p.priorProjectionDigest());text(out,p.nextProjectionDigest());text(out,p.digest());
    }
    private static Plan plan(DataInputStream in)throws IOException{
        Route r=new Route(req(in),req(in),AccessMode.valueOf(req(in)),req(in),req(in),req(in));
        Plan p=new Plan(r,req(in),req(in),req(in),req(in),req(in),in.readLong(),text(in,true),req(in));
        check(p.digest().equals(req(in)),"stored plan digest mismatch");return p;
    }
    public static byte[] encodeBatch(Batch batch){
        return encode(MAX_BATCH_BYTES,out->{
            text(out,"eda-v2-stored-batch");out.writeInt(batch.ordinal());out.writeInt(batch.events().size());
            for(Event e:batch.events()){key(out,e.key());text(out,e.operation().name());text(out,e.beforeDigest());
                bytes(out,e.after()==null?null:e.after().bytes());text(out,e.id());text(out,e.digest());}
            text(out,batch.digest());
        });
    }
    private static Batch decodeBatch(Plan p,long seq,String batchId,byte[] raw){
        Batch b=decode(raw,MAX_BATCH_BYTES,in->{
            prefix(in,"eda-v2-stored-batch");int ordinal=in.readInt(),n=in.readInt();
            check(n>0&&n<=100,"stored batch event cap");List<Event> events=new ArrayList<>();
            for(int i=0;i<n;i++){
                Key k=key(in);Operation op=Operation.valueOf(req(in));String before=text(in,true);byte[] after=bytes(in,true,256*1024);
                Event e=new Event(p,seq,batchId,k,op,before,after==null?null:ProjectionPayload.decode(after));
                check(e.id().equals(req(in))&&e.digest().equals(req(in)),"stored event digest mismatch");events.add(e);
            }
            Batch result=new Batch(ordinal,events);check(result.digest().equals(req(in)),"stored batch digest mismatch");return result;
        });
        check(Arrays.equals(raw,encodeBatch(b)),"noncanonical stored batch");return b;
    }
    public static byte[] encodeManifest(Manifest m){
        return encode(MAX_MANIFEST_BYTES,out->{
            text(out,"eda-v2-stored-manifest");plan(out,m.plan());
            out.writeLong(m.sequence());text(out,m.batchId());out.writeInt(m.batches().size());
            for(Batch b:m.batches())bytes(out,encodeBatch(b));text(out,m.digest());
        });
    }
    public static Manifest decodeManifest(byte[] supplied){
        check(supplied!=null&&supplied.length<=MAX_MANIFEST_BYTES,"stored manifest cap");byte[] raw=supplied.clone();
        Manifest m=decode(raw,MAX_MANIFEST_BYTES,in->{
            prefix(in,"eda-v2-stored-manifest");Plan p=plan(in);long seq=in.readLong();String batchId=req(in);
            int n=in.readInt();check(n>=0&&n<=64,"stored batch cap");
            List<Batch> batches=new ArrayList<>();long payload=0;int events=0;
            for(int i=0;i<n;i++){
                Batch b=decodeBatch(p,seq,batchId,bytes(in,false,MAX_BATCH_BYTES));
                for(Event e:b.events()){events++;payload+=e.after()==null?0:e.after().size();
                    check(events<=2000&&payload<=8L*1024*1024,"stored manifest aggregate cap");}
                batches.add(b);
            }
            Manifest result=new Manifest(p,seq,batchId,batches);check(result.digest().equals(req(in)),"stored manifest digest mismatch");return result;
        });
        check(Arrays.equals(raw,encodeManifest(m)),"noncanonical stored manifest");return m;
    }
}
