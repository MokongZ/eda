package com.eda.delivery.protocol;

import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.domain.enums.AccessMode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * B2-P0 bounded, vendor-neutral payload wire primitives.
 * Deliberately NOT a wired transport, registered target, persisted coordinator or
 * authorization check. The fixture v1 protocol remains unchanged.
 */
public final class PlatformWireV2 {
    public static final int MAX_PAYLOAD_BYTES=256*1024, MAX_FIELDS=256;
    public static final int MAX_BATCHES=64, MAX_BATCH_EVENTS=100, MAX_EVENTS=2000;
    public static final long MAX_BATCH_PAYLOAD_BYTES=1024L*1024, MAX_MANIFEST_PAYLOAD_BYTES=8L*1024*1024;
    private static final String CODEC="eda-platform-projection-scalar-v2";
    private PlatformWireV2(){}

    private static void require(boolean ok,String why){
        if(!ok)throw new IllegalArgumentException(why);
    }
    private static byte[] utf8(String value){
        Objects.requireNonNull(value);
        try{
            ByteBuffer b=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
            byte[] out=new byte[b.remaining()];b.get(out);return out;
        }catch(CharacterCodingException e){throw new IllegalArgumentException("invalid Unicode scalar",e);}
    }
    // Wire grammar deliberately specifies code points rather than language-dependent trim/isBlank.
    private static boolean control(int cp){return cp<=0x1F||(cp>=0x7F&&cp<=0x9F);}
    private static boolean edgeSpace(int cp){return cp==0x20||cp==0xA0||cp==0x1680||
            (cp>=0x2000&&cp<=0x200A)||cp==0x2028||cp==0x2029||cp==0x202F||cp==0x205F||cp==0x3000;}
    private static String text(String value,int max){
        require(value!=null&&!value.isEmpty()&&value.length()<=max
                &&value.codePoints().noneMatch(PlatformWireV2::control)
                &&!edgeSpace(value.codePointAt(0))&&!edgeSpace(value.codePointBefore(value.length())),"invalid identity");
        require(utf8(value).length<=max,"identity byte cap");
        return value;
    }
    private static String hash(String value){ReceiverProtocol.requireDigest(value);return value;}
    private static String maybeHash(String value){return value==null?null:hash(value);}
    private static String sha(byte[] bytes){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static String framed(String domain,String... vals){
        var d=new ReceiverProtocol.Digester(domain);
        for(String val:vals)d.add(val);
        return d.finish();
    }
    private static String n(long value){
        require(value>0,"positive sequence/epoch required");
        return Long.toString(value);
    }
    private static final Comparator<String> KEY_ORDER=(a,b)->Arrays.compareUnsigned(utf8(a),utf8(b));
    /** Marker for the initial empty projection; full projection computation belongs to mapper/receiver. */
    public static String emptyProjectionDigest(){return framed("eda-platform-projection-state-v2","0");}
    // The final JSON/HTTP frame must have its own actual encoded-byte cap; these limits count payload bytes.
    private static final List<Type> SCALARS=List.of(Type.NULL,Type.STRING,Type.BOOLEAN,Type.INTEGER,Type.DECIMAL);

    /**
     * Exact canonical binary encoding: i32 BE UTF-8 length + bytes, -1 for null,
     * then domain, i32 field count, repeated key/type/value. Fields order by
     * unsigned UTF-8 byte order. MISSING means omit, explicit NULL is encoded.
     * Other domain types MUST be negotiated/implemented before use, not coerced.
     */
    public static final class ProjectionPayload {
        private final byte[] encoded;
        private final String digest;
        private ProjectionPayload(byte[] encoded){
            this.encoded=encoded.clone();this.digest=sha(this.encoded);
        }
        public static ProjectionPayload encode(Map<String,CanonicalTypedValue> values){
            Objects.requireNonNull(values);
            require(values.size()<=MAX_FIELDS,"too many projection fields");
            // Defensive snapshot: the map is never retained.
            var sorted=new TreeMap<String,CanonicalTypedValue>(KEY_ORDER);
            int count=0;
            var seen=new HashSet<String>();
            for(var entry:values.entrySet()){
                require(++count<=MAX_FIELDS,"too many projection fields");
                String key=text(entry.getKey(),128);
                var value=Objects.requireNonNull(entry.getValue());
                require(seen.add(key),"duplicate projection key");
                require(value.type()==Type.MISSING||SCALARS.contains(value.type()),"unnegotiated projection value type");
                if(value.type()!=Type.MISSING)sorted.put(key,value);
            }
            try{
                var output=new ByteArrayOutputStream();
                try(var stream=new DataOutputStream(output)){
                    writeString(stream,CODEC);stream.writeInt(sorted.size());
                    for(var e:sorted.entrySet()){
                        writeString(stream,e.getKey());writeString(stream,e.getValue().type().name());
                        Object scalar=e.getValue().value();
                        String value=scalar==null?null:scalar.toString();
                        validateScalar(e.getValue().type(),value);
                        writeString(stream,value);
                        require(output.size()<=MAX_PAYLOAD_BYTES,"projection payload too large");
                    }
                }
                byte[] raw=output.toByteArray();
                require(raw.length<=MAX_PAYLOAD_BYTES,"projection payload too large");
                return new ProjectionPayload(raw);
            }catch(IOException invalid){throw new IllegalStateException("memory codec failed",invalid);}
        }
        /** Accept only canonical, bounded bytes; no alternative encodings or unknown types. */
        public static ProjectionPayload decode(byte[] supplied){
            Objects.requireNonNull(supplied);
            require(supplied.length<=MAX_PAYLOAD_BYTES,"projection payload too large");
            byte[] raw=supplied.clone();
            Map<String,CanonicalTypedValue> decoded=decodeFields(raw);
            ProjectionPayload normalized=encode(decoded);
            require(Arrays.equals(normalized.encoded,raw),"noncanonical projection payload");
            return normalized;
        }
        public byte[] bytes(){return encoded.clone();}
        public int size(){return encoded.length;}
        public String digest(){return digest;}
        public Map<String,CanonicalTypedValue> fields(){return Map.copyOf(decodeFields(encoded));}
        @Override public boolean equals(Object other){return other instanceof ProjectionPayload p&&Arrays.equals(encoded,p.encoded);}
        @Override public int hashCode(){return Arrays.hashCode(encoded);}

        private static Map<String,CanonicalTypedValue> decodeFields(byte[] raw){
            try(var stream=new DataInputStream(new ByteArrayInputStream(raw))){
                require(CODEC.equals(readString(stream,false)),"projection codec version mismatch");
                int count=stream.readInt();require(count>=0&&count<=MAX_FIELDS,"invalid projection field count");
                var values=new LinkedHashMap<String,CanonicalTypedValue>();
                String prior=null;
                for(int i=0;i<count;i++){
                    String key=text(readString(stream,false),128);
                    require(prior==null||KEY_ORDER.compare(prior,key)<0,"duplicate or unsorted projection field");
                    prior=key;
                    Type type=Type.valueOf(readString(stream,false));require(SCALARS.contains(type),"unsupported projection scalar");
                    String rawValue=readString(stream,true);
                    validateScalar(type,rawValue);
                    Object value=switch(type){
                        case NULL->{require(rawValue==null,"null payload");yield null;}
                        case BOOLEAN->{require("true".equals(rawValue)||"false".equals(rawValue),"invalid boolean");yield Boolean.valueOf(rawValue);}
                        case STRING,INTEGER,DECIMAL->{require(rawValue!=null,"missing scalar payload");yield rawValue;}
                        default->throw new IllegalArgumentException("unsupported scalar");
                    };
                    values.put(key,new CanonicalTypedValue(type,value));
                }
                require(stream.available()==0,"unexpected trailing bytes");
                return values;
            }catch(IOException invalid){throw new IllegalArgumentException("invalid projection encoding",invalid);}
        }
        private static void validateScalar(Type type,String value){
            if(type==Type.INTEGER||type==Type.DECIMAL){
                require(value!=null&&value.length()<=10003,"numeric wire length cap");
                String grammar=type==Type.INTEGER?"-?(0|[1-9][0-9]*)":"-?(0|[1-9][0-9]*)(\\.[0-9]*[1-9])?";
                require(value.matches(grammar)&&!value.equals("-0")&&
                        value.chars().filter(c->c>='0'&&c<='9').count()<=10000,"noncanonical or oversized number");
            }
        }
        private static void writeString(DataOutputStream stream,String text)throws IOException{
            if(text==null){stream.writeInt(-1);return;}
            require(text.length()<=MAX_PAYLOAD_BYTES,"string too large");
            byte[] bytes=utf8(text);
            require(bytes.length<=MAX_PAYLOAD_BYTES,"string too large");
            stream.writeInt(bytes.length);stream.write(bytes);
        }
        private static String readString(DataInputStream stream,boolean nullable)throws IOException{
            int length=stream.readInt();
            if(length==-1&&nullable)return null;
            require(length>=0&&length<=MAX_PAYLOAD_BYTES&&length<=stream.available(),"invalid string length");
            byte[] bytes=stream.readNBytes(length);
            require(bytes.length==length,"truncated projection string");
            try{
                return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            }catch(CharacterCodingException invalid){throw new IllegalArgumentException("invalid UTF-8",invalid);}
        }
    }

    /** Target physical identity and partition are stable server registration IDs, never endpoint/credential strings. */
    public record Route(String sourceId,String scopeKey,AccessMode accessMode,String targetId,
                        String physicalTargetId,String partition) {
        public Route{
            text(sourceId,128);text(scopeKey,512);Objects.requireNonNull(accessMode);
            text(targetId,128);text(physicalTargetId,128);text(partition,128);
        }
        public String laneId(){return framed("eda-platform-lane-v2",sourceId,scopeKey,accessMode.name(),
                targetId,physicalTargetId,partition);}
    }

    /** Frozen configuration and target projection lineage; mapping change does not change the lane ID. */
    public record Plan(Route route,String sourceRegistrationVersion,String targetRegistrationVersion,
                       String mappingVersion,String sourceRevision,String sourceSnapshotDigest,
                       long priorSuccessSequence,String priorProjectionDigest,String nextProjectionDigest) {
        public Plan{
            Objects.requireNonNull(route);text(sourceRegistrationVersion,128);text(targetRegistrationVersion,128);
            text(mappingVersion,128);text(sourceRevision,128);hash(sourceSnapshotDigest);
            require(priorSuccessSequence>=0&&((priorSuccessSequence==0)==(priorProjectionDigest==null)),"invalid prior target baseline");
            maybeHash(priorProjectionDigest);hash(nextProjectionDigest);
        }
        public String digest(){return framed("eda-platform-plan-v2",route.laneId(),sourceRegistrationVersion,
                targetRegistrationVersion,mappingVersion,sourceRevision,sourceSnapshotDigest,
                Long.toString(priorSuccessSequence),priorProjectionDigest,nextProjectionDigest);}
    }

    public enum Subject { RESOURCE,RELATION }
    public enum Operation { CREATE,UPDATE,DELETE }
    public enum TerminalKind { FINISHED,ABORTED }

    public record Key(Subject subject,String container,String resourceType,String id,String direction,String relationType,
                      String targetContainer,String targetResourceType,String targetId,String relationId) {
        public Key{
            Objects.requireNonNull(subject);
            text(container,256);text(resourceType,128);text(id,256);
            if(subject==Subject.RESOURCE){
                require(direction==null&&relationType==null&&targetContainer==null&&targetResourceType==null
                                &&targetId==null&&relationId==null,"resource key has relationship fields");
            }else{
                require("OUT".equals(direction)||"IN".equals(direction),"invalid relation direction");
                text(relationType,128);text(targetContainer,256);text(targetResourceType,128);
                text(targetId,256);text(relationId,256);
            }
        }
        public static Key resource(String container,String type,String id){return new Key(Subject.RESOURCE,container,type,id,
                null,null,null,null,null,null);}
        public String identity(){return framed("eda-platform-business-key-v2",subject.name(),container,resourceType,id,
                direction,relationType,targetContainer,targetResourceType,targetId,relationId);}
    }

    /** Receiver must compare actual current target value to beforeDigest in the business transaction. */
    public record Event(Plan plan,long sequence,String batchId,Key key,Operation operation,
                        String beforeDigest,ProjectionPayload after) {
        public Event{
            Objects.requireNonNull(plan);n(sequence);text(batchId,128);
            Objects.requireNonNull(key);Objects.requireNonNull(operation);
            switch(operation){
                case CREATE -> require(beforeDigest==null&&after!=null,"invalid create");
                case UPDATE -> {hash(beforeDigest);require(after!=null&&!beforeDigest.equals(after.digest()),"invalid update");}
                case DELETE -> {hash(beforeDigest);require(after==null,"invalid delete");}
            }
        }
        public String afterDigest(){return after==null?null:after.digest();}
        public int phase(){return key.subject==Subject.RESOURCE?(operation==Operation.DELETE?3:0):
                (operation==Operation.DELETE?1:2);}
        public String id(){return framed("eda-platform-event-id-v2",plan.digest(),n(sequence),batchId,key.identity(),
                operation.name(),beforeDigest,afterDigest());}
        public String digest(){return framed("eda-platform-event-v2",id(),key.identity(),operation.name(),beforeDigest,afterDigest());}
        private long payloadBytes(){return after==null?0:after.size();}
    }

    public record Batch(int ordinal,List<Event> events) {
        public Batch{
            require(ordinal>=0&&ordinal<MAX_BATCHES,"batch ordinal");
            events=List.copyOf(events);
            require(!events.isEmpty()&&events.size()<=MAX_BATCH_EVENTS,"batch event cap");
            long bytes=0;int phase=-1;
            var unique=new HashSet<String>();
            Event first=events.get(0);
            for(Event e:events){
                require(e.plan.equals(first.plan)&&e.sequence==first.sequence&&e.batchId.equals(first.batchId),"mixed batch identity");
                require(e.phase()>=phase&&unique.add(e.key.identity()),"duplicate key or phase regression");
                phase=e.phase();bytes+=e.payloadBytes();require(bytes<=MAX_BATCH_PAYLOAD_BYTES,"batch payload cap");
            }
        }
        public String digest(){
            var d=new ReceiverProtocol.Digester("eda-platform-batch-v2");
            d.add(Integer.toString(ordinal));d.add(Integer.toString(events.size()));
            for(Event e:events)d.add(e.digest());
            return d.finish();
        }
    }

    /** Reference bounded builder; real coordinator persists batches and their digests before arming. */
    public record Manifest(Plan plan,long sequence,String batchId,List<Batch> batches) {
        public Manifest{
            Objects.requireNonNull(plan);n(sequence);text(batchId,128);batches=List.copyOf(batches);
            require(batches.size()<=MAX_BATCHES,"manifest batch cap");
            require(plan.priorSuccessSequence<sequence,"target baseline must precede candidate sequence");
            if(batches.isEmpty()){
                String expected=plan.priorSuccessSequence>0?plan.priorProjectionDigest:emptyProjectionDigest();
                require(expected.equals(plan.nextProjectionDigest),"empty manifest cannot change projection");
            }
            int count=0,phase=-1;long bytes=0;
            var unique=new HashSet<String>();
            for(int i=0;i<batches.size();i++){
                Batch batch=batches.get(i);
                require(batch.ordinal==i,"noncontiguous manifest");
                for(Event e:batch.events){
                    require(e.plan.equals(plan)&&e.sequence==sequence&&e.batchId.equals(batchId),"manifest route mismatch");
                    require(e.phase()>=phase&&unique.add(e.key.identity()),"duplicate manifest key or phase regression");
                    phase=e.phase();count++;bytes+=e.payloadBytes();
                    require(count<=MAX_EVENTS&&bytes<=MAX_MANIFEST_PAYLOAD_BYTES,"manifest aggregate cap");
                }
            }
        }
        public List<String> orderedBatchDigests(){return batches.stream().map(Batch::digest).toList();}
        public String digest(){
            var d=new ReceiverProtocol.Digester("eda-platform-manifest-v2");
            d.add(plan.digest());d.add(n(sequence));d.add(batchId);d.add(Integer.toString(batches.size()));
            for(String value:orderedBatchDigests())d.add(value);
            return d.finish();
        }
    }

    /** Epoch fences attempts, not content: adoption keeps the exact manifest digest. */
    public record Claim(Manifest manifest,long epoch) {
        public Claim{Objects.requireNonNull(manifest);n(epoch);}
    }

    /**
     * Terminal checksum binds content and lineage, not an authentication signature.
     * Real receivers authenticate transport, persist evidence in the same business transaction,
     * and enforce lane-sequence/epoch before any mutation.
     */
    public record TerminalEvidence(String laneId,String planDigest,long sequence,String batchId,long receiverEpoch,
                                   String manifestDigest,TerminalKind kind,long committedSuccessSequence,String committedProjectionDigest,String receiptId) {
        public TerminalEvidence{
            hash(laneId);hash(planDigest);n(sequence);text(batchId,128);n(receiverEpoch);hash(manifestDigest);
            Objects.requireNonNull(kind);require(committedSuccessSequence>=0&&((committedSuccessSequence==0)==(committedProjectionDigest==null)),
                    "invalid terminal success baseline");maybeHash(committedProjectionDigest);hash(receiptId);
        }
        public static TerminalEvidence of(Claim claim,TerminalKind kind){
            Manifest m=claim.manifest;
            Plan p=m.plan;
            Objects.requireNonNull(kind);
            String baseline=kind==TerminalKind.FINISHED?p.nextProjectionDigest:p.priorProjectionDigest;
            long success=kind==TerminalKind.FINISHED?m.sequence:p.priorSuccessSequence;
            String lane=p.route.laneId(),plan=p.digest(),md=m.digest();
            String receipt=checksum(lane,plan,m.sequence,m.batchId,claim.epoch,md,kind,success,baseline);
            return new TerminalEvidence(lane,plan,m.sequence,m.batchId,claim.epoch,md,kind,success,baseline,receipt);
        }
        /** An older committed terminal may be observed by a newer fenced attempt; never used to authorize a write. */
        public void verifyExact(Claim claim){
            Manifest m=claim.manifest;Plan p=m.plan;
            require(laneId.equals(p.route.laneId())&&planDigest.equals(p.digest())&&sequence==m.sequence
                    &&batchId.equals(m.batchId)&&receiverEpoch<=claim.epoch&&manifestDigest.equals(m.digest()),"terminal identity mismatch");
            require(committedSuccessSequence==(kind==TerminalKind.FINISHED?m.sequence:p.priorSuccessSequence)&&
                    Objects.equals(committedProjectionDigest,kind==TerminalKind.FINISHED?p.nextProjectionDigest:p.priorProjectionDigest),
                    "terminal projection mismatch");
            require(receiptId.equals(checksum(laneId,planDigest,sequence,batchId,receiverEpoch,manifestDigest,kind,committedSuccessSequence,committedProjectionDigest)),
                    "terminal checksum mismatch");
        }
        public void verifyExact(Claim claim,TerminalKind expected){
            require(kind==expected,"unexpected terminal kind");
            verifyExact(claim);
        }
        private static String checksum(String lane,String plan,long seq,String batch,long epoch,String manifest,
                                       TerminalKind kind,long success,String projection){
            return framed("eda-platform-terminal-v2",lane,plan,n(seq),batch,n(epoch),manifest,kind.name(),Long.toString(success),projection);
        }
    }
}
