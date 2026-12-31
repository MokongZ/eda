import com.eda.product.MappingDraftV1;
import com.eda.product.MappingDraftV1.*;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1.*;
import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class MappingDraftV1Smoke {
    static int checks;
    static final Key ITEM=Key.resource("catalog","Item","I1");
    static final Key SUPPLIER=Key.resource("catalog","Supplier","S1");
    static final Key LINK=new Key(Subject.RELATION,"catalog","Item","I1","OUT","supplied-by","catalog","Supplier","S1","L1");
    static final Shape I=Shape.of(ITEM),S=Shape.of(SUPPLIER),L=Shape.of(LINK);
    static void check(boolean ok){checks++;if(!ok)throw new AssertionError("check "+checks);}
    static void rejects(Runnable r){try{r.run();throw new AssertionError("expected rejection");}catch(IllegalArgumentException yes){checks++;}}
    static FieldSpec f(String n,Type t,boolean r,boolean nullable){return new FieldSpec(n,t,r,nullable);}
    static RuleSpec r(String target,String source,Op op,AbsentPolicy missing,AbsentPolicy explicitNull){return new RuleSpec(target,source,op,missing,explicitNull);}
    static RuleSpec required(String target,String source,Op op){return r(target,source,op,AbsentPolicy.ERROR,AbsentPolicy.ERROR);}
    static CanonicalTypedValue v(Type t,Object value){return new CanonicalTypedValue(t,value);}
    static MappingDraftV1 draft(boolean reverse){
        var itemSource=new EntitySpec(I,List.of(f("item_name",Type.STRING,true,false),f("quantity",Type.STRING,true,false),
                f("optional",Type.STRING,false,true),f("available",Type.STRING,true,false)));
        var itemTarget=new EntitySpec(I,List.of(f("name",Type.STRING,true,false),f("quantity",Type.INTEGER,true,false),
                f("optional_note",Type.STRING,false,true),f("available",Type.BOOLEAN,true,false)));
        var supplier=new EntitySpec(S,List.of(f("supplier_name",Type.STRING,true,false)));
        var link=new EntitySpec(L,List.of(f("status",Type.STRING,false,true)));
        var fields=new ArrayList<RuleSpec>(List.of(required("name","item_name",Op.TRIM_ASCII),required("quantity","quantity",Op.STRING_TO_INTEGER),
                r("optional_note","optional",Op.COPY,AbsentPolicy.OMIT,AbsentPolicy.NULL),required("available","available",Op.STRING_TO_BOOLEAN)));
        var maps=new ArrayList<EntityRules>(List.of(new EntityRules(I,fields),new EntityRules(S,List.of(required("supplier_name","supplier_name",Op.COPY))),
                new EntityRules(L,List.of(r("status","status",Op.COPY,AbsentPolicy.OMIT,AbsentPolicy.NULL)))));
        var src=new ArrayList<EntitySpec>(List.of(itemSource,supplier,link));var dst=new ArrayList<EntitySpec>(List.of(itemTarget,supplier,link));
        if(reverse){Collections.reverse(src);Collections.reverse(dst);Collections.reverse(fields);Collections.reverse(maps);maps.set(2,new EntityRules(I,fields));}
        return new MappingDraftV1(new ModelDraft("source-model",src),new ModelDraft("target-model",dst),maps);
    }
    static void write(DataOutputStream o,String s)throws IOException{
        if(s==null){o.writeInt(-1);return;}byte[] b=s.getBytes(StandardCharsets.UTF_8);o.writeInt(b.length);o.write(b);
    }
    static void shape(DataOutputStream o,Shape s)throws IOException{
        write(o,s.subject().name());write(o,s.container());write(o,s.resourceType());write(o,s.direction());
        write(o,s.relationType());write(o,s.targetContainer());write(o,s.targetResourceType());
    }
    // Creates semantically equivalent but noncanonical source shape ordering.
    static byte[] unordered(Compiled c)throws IOException{
        var b=new ByteArrayOutputStream();try(var o=new DataOutputStream(b)){
            write(o,"eda-product-mapping-draft-v1");write(o,c.digest());
            var ms=List.of(c.draft().source(),c.draft().target());
            for(int n=0;n<ms.size();n++){
                var m=ms.get(n);write(o,m.modelId());o.writeInt(m.entities().size());
                var entities=new ArrayList<>(m.entities());if(n==0)Collections.reverse(entities);
                for(var e:entities){
                    shape(o,e.shape());o.writeInt(e.fields().size());
                    for(var f:e.fields()){write(o,f.name());write(o,f.type().name());o.writeByte(f.required()?1:0);o.writeByte(f.nullable()?1:0);}
                }
            }
            o.writeInt(c.draft().mappings().size());
            for(var m:c.draft().mappings()){
                shape(o,m.shape());o.writeInt(m.rules().size());
                for(var r:m.rules()){
                    write(o,r.targetField());write(o,r.sourceField());write(o,r.operation().name());write(o,r.onMissing().name());write(o,r.onNull().name());
                }
            }
        }
        return b.toByteArray();
    }
    static MappingDraftV1 oversized(){
        var entities=new ArrayList<EntitySpec>();var mappings=new ArrayList<EntityRules>();
        for(int sh=0;sh<5;sh++){
            Shape shape=Shape.of(Key.resource("catalog","Entity"+sh,"x"));
            var fields=new ArrayList<FieldSpec>();var rules=new ArrayList<RuleSpec>();
            for(int f=0;f<200;f++){
                String field="f"+"x".repeat(120)+f;
                fields.add(f(field,Type.STRING,false,true));
                rules.add(r(field,field,Op.COPY,AbsentPolicy.OMIT,AbsentPolicy.NULL));
            }
            entities.add(new EntitySpec(shape,fields));mappings.add(new EntityRules(shape,rules));
        }
        return new MappingDraftV1(new ModelDraft("big-source",entities),new ModelDraft("big-target",entities),mappings);
    }
    public static void main(String[] args)throws Exception{
        Compiled c=MappingDraftV1.encode(draft(false));
        Compiled reordered=MappingDraftV1.encode(draft(true));
        check(c.digest().equals(reordered.digest()));check(Arrays.equals(c.bytes(),reordered.bytes()));
        check(c.bytes().length<MappingDraftV1.MAX_BYTES);
        Compiled decoded=MappingDraftV1.decode(c.bytes());
        check(c.digest().equals(decoded.digest())&&decoded.mapping().digest().equals(decoded.digest()));
        check(Arrays.equals(c.bytes(),decoded.bytes())&&c.draft().equals(decoded.draft()));
        byte[] caller=c.bytes();caller[0]=9;check(c.bytes()[0]!=9);
        byte[] original=c.bytes();Compiled defensive=MappingDraftV1.decode(original);original[0]=9;check(defensive.bytes()[0]!=9);
        var raw=new Projection(List.of(new Entry(ITEM,ProjectionPayload.encode(Map.of("item_name",v(Type.STRING,"  Notebook "),"quantity",v(Type.STRING,"7"),"available",v(Type.STRING,"true")))),
            new Entry(SUPPLIER,ProjectionPayload.encode(Map.of("supplier_name",v(Type.STRING,"Office Supplies")))),new Entry(LINK,ProjectionPayload.encode(Map.of("status",v(Type.NULL,null))))));
        var mapped=decoded.mapping().transform(raw);
        check(mapped.entries().keySet().equals(raw.entries().keySet()));
        Map<String,CanonicalTypedValue> payload=mapped.entries().get(ITEM.identity()).payload().fields();
        check(payload.get("name").value().equals("Notebook")&&payload.get("quantity").type()==Type.INTEGER&&payload.get("quantity").value().equals("7"));
        check(payload.get("available").type()==Type.BOOLEAN&&payload.get("available").value().equals(true));
        check(!payload.containsKey("optional_note")&&!payload.containsKey("item_name"));
        check(mapped.entries().get(LINK.identity()).payload().fields().get("status").type()==Type.NULL);
        rejects(()->decoded.mapping().map(ITEM,ProjectionPayload.encode(Map.of("item_name",v(Type.STRING,"Book"),"quantity",v(Type.STRING,"1e2"),"available",v(Type.STRING,"true")))));
        rejects(()->new RuleSpec("t","s",Op.CONSTANT,AbsentPolicy.ERROR,AbsentPolicy.ERROR));
        rejects(()->new RuleSpec("t","s",Op.DICTIONARY,AbsentPolicy.ERROR,AbsentPolicy.ERROR));
        rejects(()->new RuleSpec("t","s",Op.COPY,AbsentPolicy.DEFAULT,AbsentPolicy.ERROR));
        rejects(()->new RuleSpec("t","s",Op.COPY,AbsentPolicy.ERROR,AbsentPolicy.DEFAULT));
        var invalid=new MappingDraftV1(c.draft().source(),c.draft().target(),List.of());
        rejects(()->MappingDraftV1.encode(invalid));
        var mismatchedModel=new MappingDraftV1(c.draft().source(),new ModelDraft("wrong",List.of()),c.draft().mappings());
        rejects(()->MappingDraftV1.encode(mismatchedModel));
        // Mutating wire version, canonical digest, length, UTF-8, truncation and trailing bytes must fail closed.
        byte[] wrongVersion=c.bytes();wrongVersion[4]='z';rejects(()->MappingDraftV1.decode(wrongVersion));
        byte[] wrongDigest=c.bytes();int digestOffset=4+"eda-product-mapping-draft-v1".getBytes(StandardCharsets.UTF_8).length+4;
        wrongDigest[digestOffset]=wrongDigest[digestOffset]=='0'?(byte)'1':(byte)'0';rejects(()->MappingDraftV1.decode(wrongDigest));
        byte[] tooLong=c.bytes();ByteBuffer.wrap(tooLong).putInt(Integer.MAX_VALUE);rejects(()->MappingDraftV1.decode(tooLong));
        byte[] malformed=c.bytes();malformed[4]=(byte)0xff;rejects(()->MappingDraftV1.decode(malformed));
        byte[] trailing=Arrays.copyOf(c.bytes(),c.bytes().length+1);rejects(()->MappingDraftV1.decode(trailing));
        byte[] truncated=Arrays.copyOf(c.bytes(),c.bytes().length-1);rejects(()->MappingDraftV1.decode(truncated));
        rejects(()->MappingDraftV1.decode(new byte[MappingDraftV1.MAX_BYTES+1]));
        byte[] badOrder=unordered(c);check(!Arrays.equals(badOrder,c.bytes()));rejects(()->MappingDraftV1.decode(badOrder));
        rejects(()->MappingDraftV1.encode(oversized()));
        try{c.draft().mappings().clear();throw new AssertionError("mutable normalized mappings");}catch(UnsupportedOperationException yes){checks++;}
        try{c.draft().source().entities().clear();throw new AssertionError("mutable normalized model");}catch(UnsupportedOperationException yes){checks++;}
        System.out.println("MappingDraftV1Smoke checks="+checks+"; strict canonical bytes; no durable registry, Spring, raw source or target writes");
    }
}
