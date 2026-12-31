package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2;
import com.eda.delivery.protocol.PlatformWireV2.Subject;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1.AbsentPolicy;
import com.eda.product.LowCodeMappingV1.Op;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;

/**
 * P9-B closed mapping configuration subset for management/storage.
 * Validates by compiling through actual LowCodeMappingV1. No JSON parser,
 * registry, database, credentials, scripts, source reads, target writes or authorization.
 * Callers must cap request bodies BEFORE JSON deserialization and authorize
 * source/target fields, version publication and preview separately.
 */
public record MappingDraftV1(ModelDraft source,ModelDraft target,List<EntityRules> mappings) {
    public static final int MAX_BYTES=256*1024;
    private static final String MAGIC="eda-product-mapping-draft-v1";
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    public MappingDraftV1 {
        Objects.requireNonNull(source);Objects.requireNonNull(target);
        Objects.requireNonNull(mappings);require(mappings.size()<=BusinessMetadataV1.MAX_SHAPES,"mapping shape cap");
        var sorted=new TreeMap<Shape,EntityRules>();int rules=0;
        for(EntityRules map:mappings){
            Objects.requireNonNull(map);
            require(sorted.size()<BusinessMetadataV1.MAX_SHAPES,"mapping shape cap");
            require(sorted.putIfAbsent(map.shape(),map)==null,"duplicate mapping shape");
            rules+=map.rules().size();require(rules<=BusinessMetadataV1.MAX_MODEL_FIELDS,"mapping rules cap");
        }
        mappings=List.copyOf(sorted.values());
    }
    /** Model constructor validates all shapes, field metadata and total field count. */
    public record ModelDraft(String modelId,List<EntitySpec> entities){
        public ModelDraft{
            Model normalized=new Model(modelId,entities);
            modelId=normalized.modelId();entities=List.copyOf(normalized.entities().values());
        }
        Model compile(){return new Model(modelId,entities);}
    }
    public record EntityRules(Shape shape,List<RuleSpec> rules){
        public EntityRules{
            Objects.requireNonNull(shape);Objects.requireNonNull(rules);
            require(rules.size()<=PlatformWireV2.MAX_FIELDS,"mapping field cap");
            var sorted=new TreeMap<String,RuleSpec>();
            for(RuleSpec rule:rules){
                Objects.requireNonNull(rule);
                require(sorted.size()<PlatformWireV2.MAX_FIELDS,"mapping field cap");
                require(sorted.putIfAbsent(rule.targetField(),rule)==null,"duplicate target field");
            }
            rules=List.copyOf(sorted.values());
        }
    }
    /** COPY covers both same-name copy and explicit rename. No constants/dictionaries/default literals exposed. */
    public record RuleSpec(String targetField,String sourceField,Op operation,AbsentPolicy onMissing,AbsentPolicy onNull){
        public RuleSpec{
            BusinessMetadataV1.field(targetField);BusinessMetadataV1.field(sourceField);
            Objects.requireNonNull(operation);Objects.requireNonNull(onMissing);Objects.requireNonNull(onNull);
            switch(operation){
                case COPY,TRIM_ASCII,STRING_TO_INTEGER,STRING_TO_DECIMAL,STRING_TO_BOOLEAN,
                        INTEGER_TO_DECIMAL,DECIMAL_TO_INTEGER,INTEGER_TO_STRING,DECIMAL_TO_STRING,BOOLEAN_TO_STRING -> {}
                default->throw new IllegalArgumentException("operation not supported by management subset");
            }
            require(onMissing!=AbsentPolicy.DEFAULT&&onNull!=AbsentPolicy.DEFAULT,"default literals not exposed by management subset");
        }
        LowCodeMappingV1.Rule compile(){return LowCodeMappingV1.Rule.from(targetField,sourceField,operation,onMissing,onNull,null);}
    }
    /** Compiled and byte-consistent definition. Private creation, defensive bytes copy, immutable mapping/draft. */
    public static final class Compiled {
        private final MappingDraftV1 draft;
        private final LowCodeMappingV1 mapping;
        private final byte[] bytes;
        private Compiled(MappingDraftV1 draft,LowCodeMappingV1 mapping,byte[] bytes){
            this.draft=draft;this.mapping=mapping;this.bytes=bytes.clone();
        }
        public MappingDraftV1 draft(){return draft;}
        public LowCodeMappingV1 mapping(){return mapping;}
        /** Exact engine mapping content digest (includes both model digests and all rules). */
        public String digest(){return mapping.digest();}
        public byte[] bytes(){return bytes.clone();}
    }
    private LowCodeMappingV1 compile(){
        var list=new ArrayList<LowCodeMappingV1.EntityMapping>();
        for(EntityRules map:mappings){
            var rules=new ArrayList<LowCodeMappingV1.Rule>();
            for(RuleSpec rule:map.rules())rules.add(rule.compile());
            list.add(new LowCodeMappingV1.EntityMapping(map.shape(),rules));
        }
        return new LowCodeMappingV1(source.compile(),target.compile(),list);
    }
    private static final class CappedOutput extends ByteArrayOutputStream {
        @Override public synchronized void write(int b){
            require(count<MAX_BYTES,"mapping draft byte cap");super.write(b);
        }
        @Override public synchronized void write(byte[] b,int off,int len){
            Objects.checkFromIndexSize(off,len,b.length);
            require(len<=MAX_BYTES-count,"mapping draft byte cap");super.write(b,off,len);
        }
    }
    private static byte[] utf8(String value,int max)throws CharacterCodingException{
        // Pre-bound UTF-16 length before encoding to avoid a large temporary buffer.
        require(value.length()<=max,"mapping draft string cap");
        ByteBuffer buffer=StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(value));
        require(buffer.remaining()<=max,"mapping draft string cap");
        byte[] result=new byte[buffer.remaining()];buffer.get(result);return result;
    }
    private static void writeString(DataOutputStream out,String value,int max,boolean nullable)throws IOException{
        if(value==null){require(nullable,"required string missing");out.writeInt(-1);return;}
        byte[] bytes=utf8(value,max);out.writeInt(bytes.length);out.write(bytes);
    }
    private static void shape(DataOutputStream o,Shape s)throws IOException{
        writeString(o,s.subject().name(),16,false);writeString(o,s.container(),256,false);writeString(o,s.resourceType(),128,false);
        writeString(o,s.direction(),16,true);writeString(o,s.relationType(),128,true);
        writeString(o,s.targetContainer(),256,true);writeString(o,s.targetResourceType(),128,true);
    }
    private static void model(DataOutputStream o,Model m)throws IOException{
        writeString(o,m.modelId(),128,false);o.writeInt(m.entities().size());
        for(EntitySpec entity:m.entities().values()){
            shape(o,entity.shape());o.writeInt(entity.fields().size());
            for(FieldSpec f:entity.fields()){
                writeString(o,f.name(),128,false);writeString(o,f.type().name(),16,false);
                o.writeByte(f.required()?1:0);o.writeByte(f.nullable()?1:0);
            }
        }
    }
    /** Canonical order comes from actual validated engine model/mapping, never input list order. */
    public static Compiled encode(MappingDraftV1 draft){
        Objects.requireNonNull(draft);LowCodeMappingV1 mapping=draft.compile();
        try{
            var raw=new CappedOutput();
            try(var o=new DataOutputStream(raw)){
                writeString(o,MAGIC,64,false);
                writeString(o,mapping.digest(),64,false);
                model(o,mapping.sourceModel());model(o,mapping.targetModel());
                o.writeInt(mapping.mappings().size());
                for(var m:mapping.mappings().values()){
                    shape(o,m.shape());o.writeInt(m.rules().size());
                    for(var r:m.rules()){
                        writeString(o,r.targetField(),128,false);writeString(o,r.sourceField(),128,false);
                        writeString(o,r.operation().name(),32,false);
                        writeString(o,r.onMissing().name(),16,false);writeString(o,r.onNull().name(),16,false);
                    }
                }
            }
            return new Compiled(draft,mapping,raw.toByteArray());
        }catch(IOException invalid){throw new IllegalArgumentException("invalid mapping draft encoding",invalid);}
    }
    private static String readString(DataInputStream in,int max,boolean nullable)throws IOException{
        int n=in.readInt();
        if(n==-1){require(nullable,"required string missing");return null;}
        require(n>=0&&n<=max&&n<=in.available(),"invalid mapping draft string length");
        byte[] raw=in.readNBytes(n);require(raw.length==n,"truncated mapping draft string");
        return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
    }
    private static int count(DataInputStream in,int max)throws IOException{
        int n=in.readInt();require(n>=0&&n<=max,"invalid mapping draft count");return n;
    }
    private static boolean bool(DataInputStream in)throws IOException{
        int n=in.readUnsignedByte();require(n==0||n==1,"noncanonical boolean");return n==1;
    }
    private static Shape shape(DataInputStream i)throws IOException{
        return new Shape(Subject.valueOf(readString(i,16,false)),readString(i,256,false),readString(i,128,false),
                readString(i,16,true),readString(i,128,true),readString(i,256,true),readString(i,128,true));
    }
    private static ModelDraft model(DataInputStream i)throws IOException{
        String id=readString(i,128,false);
        int shapes=count(i,BusinessMetadataV1.MAX_SHAPES),total=0;
        var entities=new ArrayList<EntitySpec>(shapes);
        for(int n=0;n<shapes;n++){
            Shape s=shape(i);int fields=count(i,PlatformWireV2.MAX_FIELDS);
            total+=fields;require(total<=BusinessMetadataV1.MAX_MODEL_FIELDS,"model field cap");
            var list=new ArrayList<FieldSpec>(fields);
            for(int f=0;f<fields;f++)
                list.add(new FieldSpec(readString(i,128,false),Type.valueOf(readString(i,16,false)),bool(i),bool(i)));
            entities.add(new EntitySpec(s,list));
        }
        return new ModelDraft(id,entities);
    }
    /** Decode only strict canonical bytes from durable storage. No permissive reorder/unknown version acceptance. */
    public static Compiled decode(byte[] supplied){
        Objects.requireNonNull(supplied);require(supplied.length<=MAX_BYTES,"mapping draft byte cap");
        byte[] bytes=supplied.clone();
        try(var i=new DataInputStream(new ByteArrayInputStream(bytes))){
            require(MAGIC.equals(readString(i,64,false)),"unknown mapping draft version");
            String expected=readString(i,64,false);ReceiverProtocol.requireDigest(expected);
            ModelDraft source=model(i),target=model(i);
            int shapes=count(i,BusinessMetadataV1.MAX_SHAPES),total=0;
            var mappings=new ArrayList<EntityRules>(shapes);
            for(int n=0;n<shapes;n++){
                Shape s=shape(i);int rules=count(i,PlatformWireV2.MAX_FIELDS);
                total+=rules;require(total<=BusinessMetadataV1.MAX_MODEL_FIELDS,"mapping rules cap");
                var list=new ArrayList<RuleSpec>(rules);
                for(int r=0;r<rules;r++)list.add(new RuleSpec(readString(i,128,false),readString(i,128,false),
                        Op.valueOf(readString(i,32,false)),AbsentPolicy.valueOf(readString(i,16,false)),
                        AbsentPolicy.valueOf(readString(i,16,false))));
                mappings.add(new EntityRules(s,list));
            }
            require(i.available()==0,"trailing mapping draft bytes");
            Compiled canonical=encode(new MappingDraftV1(source,target,mappings));
            require(expected.equals(canonical.digest()),"mapping digest mismatch");
            require(Arrays.equals(bytes,canonical.bytes),"noncanonical mapping draft");
            return canonical;
        }catch(IOException invalid){throw new IllegalArgumentException("truncated or malformed mapping draft",invalid);}
    }
}
