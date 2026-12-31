package com.eda.product;

import com.eda.delivery.protocol.PlatformWireV2;
import com.eda.delivery.protocol.PlatformWireV2.Key;
import com.eda.delivery.protocol.PlatformWireV2.Subject;
import com.eda.delivery.protocol.PlatformWireV2.ProjectionPayload;
import com.eda.delivery.protocol.ReceiverProtocol;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.platform.PlatformPlanningV2.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * P8 discovery/preview of a previously authorized, pinned full reference observation.
 * Not a connector, source read, authorization layer, or proof of source authority.
 */
public final class BusinessMetadataV1 {
    private BusinessMetadataV1(){}
    public static final int MAX_SHAPES=128,MAX_MODEL_FIELDS=4096,MAX_PREVIEW_ROWS=20,
        MAX_PREVIEW_FIELDS=16,MAX_PREVIEW_VALUE_BYTES=256;
    public static final long MAX_PREVIEW_BYTES=65536;
    private static void require(boolean ok,String reason){if(!ok)throw new IllegalArgumentException(reason);}
    static boolean scalar(Type type){
        return type==Type.NULL||type==Type.STRING||type==Type.BOOLEAN||type==Type.INTEGER||type==Type.DECIMAL;
    }
    static String field(String name){
        // Reuse the actual wire grammar so the approved schema cannot authorize an unencodable field.
        require(name!=null,"field name required");
        ProjectionPayload.encode(Map.of(name,new CanonicalTypedValue(Type.NULL,null)));
        return name;
    }
    private static String ident(String text,int cap){
        require(text!=null&&!text.isBlank()&&text.length()<=cap
            &&text.getBytes(StandardCharsets.UTF_8).length<=cap
            &&text.equals(text.strip())&&text.codePoints().noneMatch(c->Character.isISOControl(c)||c>=0xd800&&c<=0xdfff),
            "invalid metadata identifier");return text;
    }
    /** Entity shape is a precise grouping of existing keys, never inferred from payload fields. */
    public record Shape(Subject subject,String container,String resourceType,String direction,String relationType,
                        String targetContainer,String targetResourceType) implements Comparable<Shape>{
        public Shape{
            Objects.requireNonNull(subject);
            // Wire Key validation provides exact same Unicode/length constraints as existing projections.
            new Key(subject,container,resourceType,"metadata-key",direction,relationType,targetContainer,
                targetResourceType,subject==Subject.RELATION?"metadata-endpoint":null,
                subject==Subject.RELATION?"metadata-relation":null);
        }
        public static Shape of(Key k){
            Objects.requireNonNull(k);
            return new Shape(k.subject(),k.container(),k.resourceType(),k.direction(),k.relationType(),
                k.targetContainer(),k.targetResourceType());
        }
        public String digest(){var d=new ReceiverProtocol.Digester("eda-product-shape-v1");add(d);return d.finish();}
        void add(ReceiverProtocol.Digester d){
            for(String s:new String[]{subject.name(),container,resourceType,direction,relationType,targetContainer,targetResourceType})d.add(s);
        }
        @Override public int compareTo(Shape s){
            // Exact total ordering independent of hash collisions and default locale.
            int c=subject.compareTo(s.subject);if(c!=0)return c;
            var comp=Comparator.nullsFirst(Comparator.<String>naturalOrder());
            String[] a={container,resourceType,direction,relationType,targetContainer,targetResourceType};
            String[] b={s.container,s.resourceType,s.direction,s.relationType,s.targetContainer,s.targetResourceType};
            for(int i=0;i<a.length;i++){c=comp.compare(a[i],b[i]);if(c!=0)return c;}return 0;
        }
    }
    public record FieldObservation(String name,int present,int missing,int explicitNull,Set<Type> observedTypes){
        public FieldObservation{
            field(name);require(present>=0&&missing>=0&&explicitNull>=0&&explicitNull<=present,"invalid observation count");
            Objects.requireNonNull(observedTypes);
            EnumSet<Type> ordered=EnumSet.noneOf(Type.class);ordered.addAll(observedTypes);
            observedTypes=Collections.unmodifiableSet(ordered);
            require(observedTypes.stream().allMatch(BusinessMetadataV1::scalar),"unsupported observed scalar");
        }
    }
    public record ShapeObservation(Shape shape,int records,List<FieldObservation> fields){
        public ShapeObservation{
            Objects.requireNonNull(shape);require(records>0,"empty shape");
            fields=List.copyOf(fields);require(fields.size()<=MAX_MODEL_FIELDS,"metadata field cap");
        }
    }
    public record Discovery(String sourceId,String scopeKey,String registrationVersion,long ordinal,String revision,
                            String projectionDigest,List<ShapeObservation> shapes){
        public Discovery{shapes=List.copyOf(shapes);}
    }
    private static class Count{
        int present,explicitNull;
        final EnumSet<Type> types=EnumSet.noneOf(Type.class);
        void accept(CanonicalTypedValue v){
            require(scalar(v.type()),"unsupported observed scalar");
            present++;if(v.type()==Type.NULL)explicitNull++;types.add(v.type());
        }
    }
    private static class ShapeCounts{int records;final Map<String,Count> fields=new TreeMap<>();}
    /** Scans complete pinned projection, with separate count and strict shape/field caps. Values never returned. */
    public static Discovery discover(FullReferenceObservation observation){
        Objects.requireNonNull(observation);
        Map<Shape,ShapeCounts> counts=new TreeMap<>();
        int fieldCount=0;
        for(Entry entry:observation.sourceProjection().entries().values()){
            Shape shape=Shape.of(entry.key());ShapeCounts group=counts.get(shape);
            if(group==null){require(counts.size()<MAX_SHAPES,"metadata shape cap");group=new ShapeCounts();counts.put(shape,group);}
            group.records++;
            for(var field:entry.payload().fields().entrySet()){
                Count count=group.fields.get(field.getKey());
                if(count==null){
                    require(++fieldCount<=MAX_MODEL_FIELDS,"metadata field cap");
                    require(group.fields.size()<PlatformWireV2.MAX_FIELDS,"shape field cap");
                    count=new Count();group.fields.put(field.getKey(),count);
                }
                count.accept(field.getValue());
            }
        }
        List<ShapeObservation> result=new ArrayList<>();
        counts.forEach((shape,group)->{
            List<FieldObservation> fields=new ArrayList<>();
            group.fields.forEach((name,c)->fields.add(new FieldObservation(name,c.present,group.records-c.present,c.explicitNull,c.types)));
            result.add(new ShapeObservation(shape,group.records,fields));
        });
        return new Discovery(observation.sourceId(),observation.scopeKey(),observation.registrationVersion(),
            observation.ordinal(),observation.revision(),observation.sourceProjection().digest(),result);
    }
    public enum PreviewState { MISSING,NULL,VALUE,REDACTED_OVERSIZE }
    public record Cell(String field,PreviewState state,Type type,String text){}
    public record PreviewRow(String identityDigest,List<Cell> cells){
        public PreviewRow{cells=List.copyOf(cells);}
    }
    public record Preview(String projectionDigest,Shape shape,int matchedRows,List<PreviewRow> rows){
        public Preview{rows=List.copyOf(rows);}
    }
    /**
     * Explicit field allowlist is the caller's responsibility: server must first authorize observation,
     * shape and all chosen fields. No raw Key values or undisclosed fields are included.
     * Values above per-cell cap are REDACTED (never silently truncated).
     */
    public record ObservationPreview(String sourceId,String scopeKey,String registrationVersion,long ordinal,
                                     String revision,Preview projection){
        public ObservationPreview{Objects.requireNonNull(projection);}
        public String projectionDigest(){return projection.projectionDigest();}
        public int matchedRows(){return projection.matchedRows();}
        public List<PreviewRow> rows(){return projection.rows();}
    }
    public static ObservationPreview preview(FullReferenceObservation observation,Shape shape,Set<String> allowedFields,int maxRows){
        Objects.requireNonNull(observation);
        return new ObservationPreview(observation.sourceId(),observation.scopeKey(),observation.registrationVersion(),
            observation.ordinal(),observation.revision(),previewProjection(observation.sourceProjection(),shape,allowedFields,maxRows));
    }
    static Preview previewProjection(Projection projection,Shape shape,Set<String> allowedFields,int maxRows){
        Objects.requireNonNull(projection);Objects.requireNonNull(shape);Objects.requireNonNull(allowedFields);
        require(maxRows>=0&&maxRows<=MAX_PREVIEW_ROWS,"preview row cap");
        require(allowedFields.size()<=MAX_PREVIEW_FIELDS,"preview field cap");
        List<String> fields=new ArrayList<>();
        for(String f:allowedFields){require(fields.size()<MAX_PREVIEW_FIELDS,"preview field cap");fields.add(field(f));}
        Collections.sort(fields);
        int matched=0;long budget=0;
        List<PreviewRow> rows=new ArrayList<>();
        for(Entry entry:projection.entries().values()){
            if(!Shape.of(entry.key()).equals(shape))continue;
            matched++;
            if(rows.size()>=maxRows)continue;
            List<Cell> cells=new ArrayList<>();
            Map<String,CanonicalTypedValue> values=entry.payload().fields();
            for(String f:fields){
                CanonicalTypedValue v=values.get(f);
                Cell c;
                if(v==null)c=new Cell(f,PreviewState.MISSING,null,null);
                else if(v.type()==Type.NULL)c=new Cell(f,PreviewState.NULL,Type.NULL,null);
                else{
                    String text=v.value().toString();
                    c=text.getBytes(StandardCharsets.UTF_8).length>MAX_PREVIEW_VALUE_BYTES?
                        new Cell(f,PreviewState.REDACTED_OVERSIZE,v.type(),null):new Cell(f,PreviewState.VALUE,v.type(),text);
                }
                // Include conservative fixed representation overhead; API must enforce encoded response cap too.
                budget+=64L+f.getBytes(StandardCharsets.UTF_8).length+
                    (c.text()==null?0:c.text().getBytes(StandardCharsets.UTF_8).length);
                require(budget<=MAX_PREVIEW_BYTES,"preview byte cap");
                cells.add(c);
            }
            budget+=96;require(budget<=MAX_PREVIEW_BYTES,"preview byte cap");
            rows.add(new PreviewRow(entry.key().identity(),cells));
        }
        return new Preview(projection.digest(),shape,matched,rows);
    }

    /** Explicit approved field contract, not inferred by discovery. */
    public record FieldSpec(String name,Type type,boolean required,boolean nullable){
        public FieldSpec{
            field(name);require(scalar(type),"unsupported model type");
            require(type!=Type.NULL||nullable,"NULL-only field must be nullable");
        }
        void validate(CanonicalTypedValue value){
            if(value==null||value.type()==Type.MISSING){require(!required,"missing required field");return;}
            if(value.type()==Type.NULL){require(nullable,"null disallowed");return;}
            require(value.type()==type,"field type mismatch");
        }
    }
    public record EntitySpec(Shape shape,List<FieldSpec> fields){
        public EntitySpec{
            Objects.requireNonNull(shape);Objects.requireNonNull(fields);
            require(fields.size()<=PlatformWireV2.MAX_FIELDS,"shape field cap");
            Map<String,FieldSpec> unique=new TreeMap<>();
            for(FieldSpec f:fields){require(unique.size()<PlatformWireV2.MAX_FIELDS,"shape field cap");Objects.requireNonNull(f);require(unique.putIfAbsent(f.name(),f)==null,"duplicate field");}
            fields=List.copyOf(unique.values());
        }
        public Map<String,FieldSpec> byName(){
            Map<String,FieldSpec> map=new TreeMap<>();for(FieldSpec f:fields)map.put(f.name(),f);return Collections.unmodifiableMap(map);
        }
    }
    /**
     * Immutable fully declared model. Model digest includes model identity, shape, field names,
     * scalar types, presence/nullability. Does not alter key/identity/relationship endpoints.
     * No dynamic registry or version publication here.
     */
    public static final class Model{
        private final String modelId;
        private final Map<Shape,EntitySpec> entities;
        private final String digest;
        public Model(String modelId,List<EntitySpec> entities){
            this.modelId=ident(modelId,128);Objects.requireNonNull(entities);require(entities.size()<=MAX_SHAPES,"model shape cap");
            var ordered=new TreeMap<Shape,EntitySpec>();int fields=0;
            for(EntitySpec e:entities){
                Objects.requireNonNull(e);require(ordered.size()<MAX_SHAPES,"model shape cap");
                require(ordered.putIfAbsent(e.shape(),e)==null,"duplicate model shape");
                fields+=e.fields().size();require(fields<=MAX_MODEL_FIELDS,"model field cap");
            }
            this.entities=Collections.unmodifiableMap(ordered);
            var d=new ReceiverProtocol.Digester("eda-product-business-model-v1");
            d.add(this.modelId);d.add(Integer.toString(ordered.size()));
            for(EntitySpec e:ordered.values()){
                e.shape().add(d);d.add(Integer.toString(e.fields().size()));
                for(FieldSpec f:e.fields()){d.add(f.name());d.add(f.type().name());d.add(Boolean.toString(f.required()));d.add(Boolean.toString(f.nullable()));}
            }
            this.digest=d.finish();
        }
        public String modelId(){return modelId;}
        public String digest(){return digest;}
        public Map<Shape,EntitySpec> entities(){return entities;}
        public EntitySpec requireShape(Shape shape){
            EntitySpec e=entities.get(shape);require(e!=null,"undeclared entity shape");return e;
        }
        public void validate(Key key,ProjectionPayload payload){
            Map<String,FieldSpec> fields=requireShape(Shape.of(key)).byName();
            Map<String,CanonicalTypedValue> actual=Objects.requireNonNull(payload).fields();
            for(String f:actual.keySet())require(fields.containsKey(f),"undeclared field");
            fields.forEach((name,spec)->spec.validate(actual.get(name)));
        }
        public void validate(Projection projection){
            Objects.requireNonNull(projection);for(Entry entry:projection.entries().values())validate(entry.key(),entry.payload());
        }
    }
}
