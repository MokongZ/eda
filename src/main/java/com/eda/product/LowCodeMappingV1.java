package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.ProjectionPayload;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import com.eda.product.BusinessMetadataV1.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** P9 bounded, content-addressed and deterministic scalar mapping. No scripts or arbitrary expression evaluation. */
public final class LowCodeMappingV1 implements ProjectionMapper {
    public static final int MAX_DICTIONARY_ENTRIES=256,MAX_TOTAL_DICTIONARY_ENTRIES=4096,MAX_LITERAL_BYTES=1024;
    public static final long MAX_CONFIG_BYTES=2L*1024*1024;
    public enum Op {
        COPY,TRIM_ASCII,STRING_TO_INTEGER,STRING_TO_DECIMAL,STRING_TO_BOOLEAN,
        INTEGER_TO_DECIMAL,DECIMAL_TO_INTEGER,INTEGER_TO_STRING,DECIMAL_TO_STRING,
        BOOLEAN_TO_STRING,DICTIONARY,CONSTANT
    }
    public enum AbsentPolicy { ERROR, OMIT, NULL, DEFAULT }
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    private static int utf8(String text){return text.getBytes(StandardCharsets.UTF_8).length;}
    private static CanonicalTypedValue typed(Type type,Object value){return new CanonicalTypedValue(type,value);}
    private static CanonicalTypedValue literal(CanonicalTypedValue v){
        Objects.requireNonNull(v);require(BusinessMetadataV1.scalar(v.type()),"unsupported constant");
        // Confirm that the literal is itself an encodable wire value.
        ProjectionPayload.encode(Map.of("literal",v));
        require(v.value()==null||utf8(v.value().toString())<=MAX_LITERAL_BYTES,"mapping literal cap");
        return v;
    }
    private static long literalBytes(CanonicalTypedValue v){return v==null?0:32L+(v.value()==null?0:utf8(v.value().toString()));}
    /** All policies are explicit. DEFAULT uses the typed fallback value, including explicit NULL if approved. */
    public record Rule(String targetField,String sourceField,Op operation,AbsentPolicy onMissing,
                       AbsentPolicy onNull,CanonicalTypedValue fallback,CanonicalTypedValue constant,
                       Map<String,CanonicalTypedValue> dictionary){
        public Rule{
            BusinessMetadataV1.field(targetField);Objects.requireNonNull(operation);
            Objects.requireNonNull(onMissing);Objects.requireNonNull(onNull);Objects.requireNonNull(dictionary);
            if(operation==Op.CONSTANT){
                require(sourceField==null&&onMissing==AbsentPolicy.ERROR&&onNull==AbsentPolicy.ERROR&&fallback==null
                    &&dictionary.isEmpty(),"constant must not specify source or absent handling");
                constant=literal(constant);
            }else{
                BusinessMetadataV1.field(sourceField);require(constant==null,"unexpected constant");
                boolean usesDefault=onMissing==AbsentPolicy.DEFAULT||onNull==AbsentPolicy.DEFAULT;
                require(usesDefault==(fallback!=null),"explicit default value required or unexpected");
                if(fallback!=null)fallback=literal(fallback);
            }
            require(dictionary.size()<=MAX_DICTIONARY_ENTRIES,"dictionary size cap");
            var ordered=new TreeMap<String,CanonicalTypedValue>();
            if(operation==Op.DICTIONARY){
                require(!dictionary.isEmpty(),"dictionary required");
                for(var e:dictionary.entrySet()){
                    require(ordered.size()<MAX_DICTIONARY_ENTRIES,"dictionary size cap");
                    String key=Objects.requireNonNull(e.getKey());
                    require(utf8(key)<=MAX_LITERAL_BYTES,"dictionary key cap");
                    ProjectionPayload.encode(Map.of("key",typed(Type.STRING,key)));
                    require(ordered.putIfAbsent(key,literal(e.getValue()))==null,"duplicate dictionary key");
                }
            }else require(dictionary.isEmpty(),"dictionary only valid for dictionary operation");
            dictionary=Collections.unmodifiableMap(ordered);
        }
        public static Rule from(String target,String source,Op op,AbsentPolicy missing,AbsentPolicy explicitNull,
                                CanonicalTypedValue fallback){
            return new Rule(target,source,op,missing,explicitNull,fallback,null,Map.of());
        }
        public static Rule constant(String target,CanonicalTypedValue v){
            return new Rule(target,null,Op.CONSTANT,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null,v,Map.of());
        }
        void add(ReceiverProtocol.Digester d){
            d.add(targetField);d.add(sourceField);d.add(operation.name());d.add(onMissing.name());d.add(onNull.name());
            d.add(fallback==null?null:fallback.digest());d.add(constant==null?null:constant.digest());
            d.add(Integer.toString(dictionary.size()));
            dictionary.forEach((k,v)->{d.add(k);d.add(v.digest());});
        }
        long estimatedBytes(){
            long size=256L+utf8(targetField)+(sourceField==null?0:utf8(sourceField))+literalBytes(fallback)+literalBytes(constant);
            for(var e:dictionary.entrySet())size+=64L+utf8(e.getKey())+literalBytes(e.getValue());
            return size;
        }
    }
    public record EntityMapping(Shape shape,List<Rule> rules){
        public EntityMapping{
            Objects.requireNonNull(shape);Objects.requireNonNull(rules);
            require(rules.size()<=com.eda.delivery.protocol.PlatformWireV2.MAX_FIELDS,"mapping field cap");
            var unique=new TreeMap<String,Rule>();
            for(Rule rule:rules){
                Objects.requireNonNull(rule);require(unique.size()<com.eda.delivery.protocol.PlatformWireV2.MAX_FIELDS,"mapping field cap");
                require(unique.putIfAbsent(rule.targetField(),rule)==null,"duplicate target mapping");
            }
            rules=List.copyOf(unique.values());
        }
    }
    private final Model sourceModel,targetModel;
    private final Map<Shape,EntityMapping> mappings;
    private final String digest;

    /**
     * Models and rules are immutable, sorted and fully declared. Every target field requires a rule,
     * source fields not selected by a rule are intentionally dropped. Every entity shape remains unchanged.
     */
    public LowCodeMappingV1(Model sourceModel,Model targetModel,List<EntityMapping> mappings){
        this.sourceModel=Objects.requireNonNull(sourceModel);this.targetModel=Objects.requireNonNull(targetModel);
        Objects.requireNonNull(mappings);require(mappings.size()<=BusinessMetadataV1.MAX_SHAPES,"mapping shape cap");
        require(sourceModel.entities().keySet().equals(targetModel.entities().keySet()),"shape/identity change disallowed");
        var ordered=new TreeMap<Shape,EntityMapping>();
        int totalRules=0,dictionaryEntries=0;long bytes=0;
        for(EntityMapping map:mappings){
            Objects.requireNonNull(map);
            require(ordered.size()<BusinessMetadataV1.MAX_SHAPES,"mapping shape cap");
            require(ordered.putIfAbsent(map.shape(),map)==null,"duplicate mapping shape");
            Map<String,FieldSpec> source=sourceModel.requireShape(map.shape()).byName();
            Map<String,FieldSpec> target=targetModel.requireShape(map.shape()).byName();
            Set<String> names=new HashSet<>();
            for(Rule rule:map.rules()){
                require(++totalRules<=BusinessMetadataV1.MAX_MODEL_FIELDS,"mapping rules cap");
                dictionaryEntries+=rule.dictionary().size();require(dictionaryEntries<=MAX_TOTAL_DICTIONARY_ENTRIES,"aggregate dictionary cap");
                bytes+=rule.estimatedBytes();require(bytes<=MAX_CONFIG_BYTES,"aggregate mapping byte cap");
                FieldSpec to=target.get(rule.targetField());require(to!=null,"unknown target field");
                require(names.add(rule.targetField()),"duplicate target rule");validateRule(rule,source,to);
            }
            require(names.equals(target.keySet()),"each target field requires a mapping");
        }
        require(ordered.keySet().equals(sourceModel.entities().keySet()),"each declared shape requires mapping");
        this.mappings=Collections.unmodifiableMap(ordered);
        var d=new ReceiverProtocol.Digester("eda-product-low-code-mapping-v1");
        d.add(sourceModel.digest());d.add(targetModel.digest());d.add(Integer.toString(ordered.size()));
        for(EntityMapping e:ordered.values()){
            e.shape().add(d);d.add(Integer.toString(e.rules().size()));for(Rule r:e.rules())r.add(d);
        }
        digest=d.finish();
    }
    public String digest(){return digest;}
    public Model sourceModel(){return sourceModel;}
    public Model targetModel(){return targetModel;}
    public Map<Shape,EntityMapping> mappings(){return mappings;}
    private static void checkPolicy(AbsentPolicy p,CanonicalTypedValue fallback,FieldSpec to){
        switch(p){
            case OMIT->require(!to.required(),"required target field cannot omit");
            case NULL->to.validate(typed(Type.NULL,null));
            case DEFAULT->to.validate(fallback);
            case ERROR->{}
        }
    }
    private static void validateRule(Rule rule,Map<String,FieldSpec> source,FieldSpec to){
        if(rule.operation()==Op.CONSTANT){to.validate(rule.constant());return;}
        FieldSpec from=source.get(rule.sourceField());require(from!=null,"unknown source field");
        checkPolicy(rule.onMissing(),rule.fallback(),to);checkPolicy(rule.onNull(),rule.fallback(),to);
        if(from.type()==Type.NULL){
            // NULL-only sources cannot yield any non-null scalar. Make the operation explicit.
            require(rule.operation()==Op.COPY,"NULL-only source supports copy policies only");return;
        }
        Type expected=switch(rule.operation()){
            case COPY->from.type();
            case TRIM_ASCII->{require(from.type()==Type.STRING,"trim expects string");yield Type.STRING;}
            case STRING_TO_INTEGER->{require(from.type()==Type.STRING,"expected string");yield Type.INTEGER;}
            case STRING_TO_DECIMAL->{require(from.type()==Type.STRING,"expected string");yield Type.DECIMAL;}
            case STRING_TO_BOOLEAN->{require(from.type()==Type.STRING,"expected string");yield Type.BOOLEAN;}
            case INTEGER_TO_DECIMAL->{require(from.type()==Type.INTEGER,"expected integer");yield Type.DECIMAL;}
            case DECIMAL_TO_INTEGER->{require(from.type()==Type.DECIMAL,"expected decimal");yield Type.INTEGER;}
            case INTEGER_TO_STRING->{require(from.type()==Type.INTEGER,"expected integer");yield Type.STRING;}
            case DECIMAL_TO_STRING->{require(from.type()==Type.DECIMAL,"expected decimal");yield Type.STRING;}
            case BOOLEAN_TO_STRING->{require(from.type()==Type.BOOLEAN,"expected boolean");yield Type.STRING;}
            case DICTIONARY->{
                require(from.type()==Type.STRING,"dictionary expects string");
                for(var value:rule.dictionary().values())to.validate(value);
                yield to.type();
            }
            case CONSTANT->throw new IllegalStateException("validated separately");
        };
        require(to.type()==expected,"mapping output type mismatch");
    }
    private static CanonicalTypedValue missing(AbsentPolicy policy,CanonicalTypedValue fallback){
        return switch(policy){
            case ERROR->throw new IllegalArgumentException("missing or null selected field");
            case OMIT->null;
            case NULL->typed(Type.NULL,null);
            case DEFAULT->Objects.requireNonNull(fallback);
        };
    }
    private static boolean asciiWhite(char c){return c==' '||c=='\t'||c=='\n'||c=='\r'||c=='\f';}
    private static String trimAscii(String text){
        int a=0,b=text.length();while(a<b&&asciiWhite(text.charAt(a)))a++;while(b>a&&asciiWhite(text.charAt(b-1)))b--;
        return text.substring(a,b);
    }
    private static String exactNumber(String s,boolean decimal){
        // No exponents, leading plus/zeros, locale-dependent punctuation or whitespace; exact canonical numeric grammar.
        require(s.length()<=10003,"numeric length cap");
        String grammar=decimal?"-?(0|[1-9][0-9]*)(\\.[0-9]+)?":"-?(0|[1-9][0-9]*)";
        require(s.matches(grammar)&&s.chars().filter(c->c>='0'&&c<='9').count()<=10000,"invalid exact number");
        return s;
    }
    private static CanonicalTypedValue convert(Rule rule,Map<String,CanonicalTypedValue> fields){
        if(rule.operation()==Op.CONSTANT)return rule.constant();
        CanonicalTypedValue v=fields.get(rule.sourceField());
        if(v==null||v.type()==Type.MISSING)return missing(rule.onMissing(),rule.fallback());
        if(v.type()==Type.NULL)return missing(rule.onNull(),rule.fallback());
        String text=v.value().toString();
        return switch(rule.operation()){
            case COPY->v;
            case TRIM_ASCII->typed(Type.STRING,trimAscii(text));
            case STRING_TO_INTEGER->typed(Type.INTEGER,exactNumber(text,false));
            case STRING_TO_DECIMAL->typed(Type.DECIMAL,exactNumber(text,true));
            case STRING_TO_BOOLEAN->{
                require(text.equals("true")||text.equals("false"),"invalid exact boolean");yield typed(Type.BOOLEAN,Boolean.valueOf(text));
            }
            case INTEGER_TO_DECIMAL->typed(Type.DECIMAL,text);
            case DECIMAL_TO_INTEGER->{
                try{yield typed(Type.INTEGER,new BigDecimal(text).toBigIntegerExact());}
                catch(ArithmeticException e){throw new IllegalArgumentException("lossy decimal to integer",e);}
            }
            case INTEGER_TO_STRING,DECIMAL_TO_STRING,BOOLEAN_TO_STRING->typed(Type.STRING,text);
            case DICTIONARY->{CanonicalTypedValue value=rule.dictionary().get(text);require(value!=null,"unmapped dictionary value");yield value;}
            case CONSTANT->throw new IllegalStateException("validated separately");
        };
    }
    /** Compatible with existing Planner's per-row payload mapper; key is never modified. */
    @Override public ProjectionPayload map(Key key,ProjectionPayload source){
        sourceModel.validate(key,source);
        EntityMapping mapping=mappings.get(Shape.of(key));
        require(mapping!=null,"undeclared mapping shape");
        Map<String,CanonicalTypedValue> fields=source.fields(),target=new TreeMap<>();
        // Exact canonical wire length is additive over fields with a fixed header. Serialize only
        // one candidate at a time, using the actual codec for UTF-8 lengths, validation and caps.
        // Reject before retaining another converted value (e.g., copies/trims of a large string).
        int header=ProjectionPayload.encode(Map.of()).size();long total=header;
        for(Rule rule:mapping.rules()){
            CanonicalTypedValue value=convert(rule,fields);
            if(value!=null){
                int fieldBytes=ProjectionPayload.encode(Map.of(rule.targetField(),value)).size()-header;
                total+=fieldBytes;
                require(total<=com.eda.delivery.protocol.PlatformWireV2.MAX_PAYLOAD_BYTES,"mapped payload byte cap");
                target.put(rule.targetField(),value);
            }
        }
        ProjectionPayload result=ProjectionPayload.encode(target);
        require(result.size()==total,"mapped wire size mismatch");
        targetModel.validate(key,result);return result;
    }
    public record MappingPreview(String sourceId,String scopeKey,String registrationVersion,long ordinal,
                                 String revision,String sourceProjectionDigest,String mappingDigest,
                                 String outputProjectionDigest,Preview targetFields){}
    /**
     * Full dry-run of the pinned observation, then bounded target-field preview. No publish, target write
     * or fabricated source observation. Callers must authorize the source, shape and preview fields.
     */
    public MappingPreview preview(FullReferenceObservation observation,Shape shape,Set<String> allowedTargetFields,int maxRows){
        Objects.requireNonNull(observation);require(allowedTargetFields!=null,"target field allowlist required");
        Map<String,FieldSpec> declared=targetModel.requireShape(shape).byName();
        require(allowedTargetFields.size()<=BusinessMetadataV1.MAX_PREVIEW_FIELDS,"preview field cap");
        require(declared.keySet().containsAll(allowedTargetFields),"undeclared preview target field");
        require(maxRows>=0&&maxRows<=BusinessMetadataV1.MAX_PREVIEW_ROWS,"preview row cap");
        Projection transformed=transform(observation.sourceProjection());
        return new MappingPreview(observation.sourceId(),observation.scopeKey(),observation.registrationVersion(),
            observation.ordinal(),observation.revision(),observation.sourceProjection().digest(),digest,transformed.digest(),
            BusinessMetadataV1.previewProjection(transformed,shape,allowedTargetFields,maxRows));
    }
    /** All-or-nothing: creates a new projection only if every row is valid, and preserves all exact keys. */
    public Projection transform(Projection source){
        Objects.requireNonNull(source);List<Entry> output=new ArrayList<>();
        // Bound accumulated payload before retaining the full list, rather than only in Projection constructor.
        long bytes=0;
        for(Entry e:source.entries().values()){
            ProjectionPayload value=map(e.key(),e.payload());
            bytes+=value.size();require(bytes<=com.eda.platform.PlatformPlanningV2.MAX_PROJECTION_PAYLOAD_BYTES,"mapped projection byte cap");
            output.add(new Entry(e.key(),value));
        }
        return new Projection(output);
    }
}
