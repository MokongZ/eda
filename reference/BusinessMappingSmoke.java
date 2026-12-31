import com.eda.delivery.protocol.PlatformWireV2.*;
import com.eda.domain.model.CanonicalTypedValue;
import com.eda.domain.model.CanonicalTypedValue.Type;
import com.eda.product.BusinessMetadataV1;
import com.eda.product.BusinessMetadataV1.*;
import com.eda.product.LowCodeMappingV1;
import com.eda.product.LowCodeMappingV1.*;
import com.eda.platform.PlatformPlanningV2.*;
import java.util.*;

public final class BusinessMappingSmoke {
    private static int checks;
    private static void check(boolean ok,String reason){checks++;if(!ok)throw new AssertionError(reason);}
    private static void fails(Runnable r,String reason){checks++;try{r.run();throw new AssertionError("accepted: "+reason);}catch(IllegalArgumentException expected){}}
    private static CanonicalTypedValue v(Type t,Object o){return new CanonicalTypedValue(t,o);}
    private static ProjectionPayload p(Map<String,CanonicalTypedValue> m){return ProjectionPayload.encode(m);}
    private static FieldSpec f(String name,Type t,boolean req,boolean nullable){return new FieldSpec(name,t,req,nullable);}
    private static Rule rule(String target,String source,Op op,AbsentPolicy miss,AbsentPolicy nil,CanonicalTypedValue fallback){
        return Rule.from(target,source,op,miss,nil,fallback);
    }
    public static void main(String[] args){
        Key pen=Key.resource("stock","Item","pen"), paper=Key.resource("stock","Item","paper"),
            supplier=Key.resource("stock","Supplier","S1");
        Key relation=new Key(Subject.RELATION,"stock","Item","pen","OUT","suppliedBy","stock","Supplier","S1","r1");
        Shape itemShape=Shape.of(pen),supplierShape=Shape.of(supplier),relShape=Shape.of(relation);
        String longValue="x".repeat(300);
        Entry one=new Entry(pen,p(Map.of("name",v(Type.STRING,"  Blue pen "), "qty",v(Type.STRING,"12"),
            "price",v(Type.STRING,"2.50"),"shelf",v(Type.NULL,null),"active",v(Type.STRING,"true"),
            "category",v(Type.STRING,"S"),"note",v(Type.STRING,longValue))));
        Entry two=new Entry(paper,p(Map.of("name",v(Type.STRING,"Paper"),"qty",v(Type.STRING,"50"),
            "price",v(Type.STRING,"0.99"),"active",v(Type.STRING,"false"),"category",v(Type.STRING,"P"))));
        Entry vendor=new Entry(supplier,p(Map.of("name",v(Type.STRING,"Office Supplies"))));
        Entry link=new Entry(relation,p(Map.of("note",v(Type.STRING,"primary"))));
        Projection source=new Projection(List.of(one,two,vendor,link));
        FullReferenceObservation obs=new FullReferenceObservation("office-csv","stock","a".repeat(64),1,"revision-1",source);
        var discovered=BusinessMetadataV1.discover(obs);
        check(discovered.projectionDigest().equals(source.digest()),"exact projection provenance");
        check(discovered.shapes().size()==3,"separate shapes");
        var items=discovered.shapes().stream().filter(x->x.shape().equals(itemShape)).findFirst().orElseThrow();
        check(items.records()==2,"item record count");
        var shelf=items.fields().stream().filter(x->x.name().equals("shelf")).findFirst().orElseThrow();
        check(shelf.present()==1&&shelf.missing()==1&&shelf.explicitNull()==1,"distinct missing/null counts");
        check(shelf.observedTypes().equals(Set.of(Type.NULL)),"null-only observation");
        var metadataEmpty=BusinessMetadataV1.discover(new FullReferenceObservation("office-csv","stock","a".repeat(64),2,"revision-2",Projection.empty()));
        check(metadataEmpty.shapes().isEmpty(),"empty observation not inferred schema");
        var preview=BusinessMetadataV1.preview(obs,itemShape,Set.of("shelf","note"),2);
        check(preview.matchedRows()==2&&preview.rows().size()==2,"bounded exact shape preview");
        var otherObservation=new FullReferenceObservation("other-source","different-scope","b".repeat(64),22,"another-revision",source);
        var otherPreview=BusinessMetadataV1.preview(otherObservation,itemShape,Set.of("shelf","note"),2);
        check(preview.projectionDigest().equals(otherPreview.projectionDigest())&&!preview.sourceId().equals(otherPreview.sourceId())
            &&!preview.scopeKey().equals(otherPreview.scopeKey())&&!preview.registrationVersion().equals(otherPreview.registrationVersion())
            &&preview.ordinal()!=otherPreview.ordinal()&&!preview.revision().equals(otherPreview.revision()),"equal projection cannot misattribute observation");

        check(preview.rows().stream().flatMap(x->x.cells().stream()).anyMatch(c->c.state()==PreviewState.MISSING),"preview missing");
        check(preview.rows().stream().flatMap(x->x.cells().stream()).anyMatch(c->c.state()==PreviewState.NULL),"preview null");
        check(preview.rows().stream().flatMap(x->x.cells().stream()).anyMatch(c->c.state()==PreviewState.REDACTED_OVERSIZE&&c.text()==null),"oversize preview is redacted");
        check(preview.rows().stream().allMatch(x->x.cells().stream().map(Cell::field).toList().equals(List.of("note","shelf"))),"explicit fields only");
        check(BusinessMetadataV1.preview(obs,itemShape,Set.of(),2).rows().stream().allMatch(x->x.cells().isEmpty()),"no raw field data by default");
        fails(()->BusinessMetadataV1.preview(obs,itemShape,Set.of("name"),21),"preview row cap");
        EntitySpec sourceItems=new EntitySpec(itemShape,List.of(
            f("name",Type.STRING,true,false),f("qty",Type.STRING,true,false),f("price",Type.STRING,true,false),
            f("shelf",Type.STRING,false,true),f("active",Type.STRING,true,false),f("category",Type.STRING,true,false),
            f("note",Type.STRING,false,false)));
        EntitySpec sourceSupplier=new EntitySpec(supplierShape,List.of(f("name",Type.STRING,true,false)));
        EntitySpec sourceRel=new EntitySpec(relShape,List.of(f("note",Type.STRING,true,false)));
        List<EntitySpec> declared=new ArrayList<>(List.of(sourceItems,sourceSupplier,sourceRel));
        Model sourceModel=new Model("office-source-model",declared);
        declared.clear();
        check(sourceModel.entities().size()==3,"immutable model defensive copy");
        sourceModel.validate(source);
        check(sourceModel.digest().equals(new Model("office-source-model",List.of(sourceRel,sourceSupplier,sourceItems)).digest()),"order-independent model digest");
        check(!sourceModel.digest().equals(new Model("other-model",List.of(sourceItems,sourceSupplier,sourceRel)).digest()),"model identity digest");
        EntitySpec targetItems=new EntitySpec(itemShape,List.of(
            f("title",Type.STRING,true,false),f("count",Type.INTEGER,true,false),f("unitPrice",Type.DECIMAL,true,false),
            f("shelf",Type.STRING,false,true),f("active",Type.BOOLEAN,true,false),f("categoryName",Type.STRING,true,false),
            f("currency",Type.STRING,true,false)));
        Model targetModel=new Model("office-target-model",List.of(targetItems,sourceSupplier,sourceRel));
        Rule dictionary=new Rule("categoryName","category",Op.DICTIONARY,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null,null,
            Map.of("S",v(Type.STRING,"Stationery"),"P",v(Type.STRING,"Paper goods")));
        List<Rule> rules=new ArrayList<>(List.of(
            rule("title","name",Op.TRIM_ASCII,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            rule("count","qty",Op.STRING_TO_INTEGER,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            rule("unitPrice","price",Op.STRING_TO_DECIMAL,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            rule("shelf","shelf",Op.COPY,AbsentPolicy.OMIT,AbsentPolicy.NULL,null),
            rule("active","active",Op.STRING_TO_BOOLEAN,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            dictionary,Rule.constant("currency",v(Type.STRING,"CNY"))));
        EntityMapping itemsMap=new EntityMapping(itemShape,rules);
        EntityMapping vendorMap=new EntityMapping(supplierShape,List.of(rule("name","name",Op.COPY,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null)));
        EntityMapping relationMap=new EntityMapping(relShape,List.of(rule("note","note",Op.COPY,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null)));
        var mapping=new LowCodeMappingV1(sourceModel,targetModel,List.of(itemsMap,vendorMap,relationMap));
        Collections.reverse(rules);
        var reordered=new LowCodeMappingV1(sourceModel,targetModel,List.of(relationMap,vendorMap,new EntityMapping(itemShape,rules)));
        check(mapping.digest().equals(reordered.digest()),"stable mapping digest");
        Projection output=mapping.transform(source);targetModel.validate(output);
        check(output.entries().keySet().equals(source.entries().keySet()),"identity set preserved");
        check(output.entries().get(relation.identity()).key().equals(relation),"relation endpoints preserved");
        var first=output.entries().get(pen.identity()).payload().fields();
        var second=output.entries().get(paper.identity()).payload().fields();
        check(first.get("title").value().equals("Blue pen"),"explicit ASCII trim");
        check(first.get("count").type()==Type.INTEGER&&first.get("count").value().equals("12"),"exact integer");
        check(first.get("unitPrice").type()==Type.DECIMAL&&first.get("unitPrice").value().equals("2.5"),"exact decimal");
        check(first.get("shelf").type()==Type.NULL&&!second.containsKey("shelf"),"explicit null vs omitted");
        check(first.get("active").value().equals(true)&&second.get("active").value().equals(false),"strict bool");
        check(first.get("categoryName").value().equals("Stationery")&&second.get("categoryName").value().equals("Paper goods"),"dictionary");
        check(first.get("currency").value().equals("CNY")&&!first.containsKey("note"),"constant and explicit select");
        check(mapping.map(pen,one.payload()).equals(output.entries().get(pen.identity()).payload()),"planner compatible per-row payload");
        check(mapping.transform(source).digest().equals(output.digest()),"deterministic repeat");
        // Existing P5 planning entry point with the actual P9 mapper, not a replacement planner.
        TargetTransport untouchedTarget=new TargetTransport(){
            private AssertionError called(){return new AssertionError("dry planning touched target");}
            public Optional<TerminalEvidence> terminal(Claim c){throw called();}
            public void claim(Claim c){throw called();}
            public String apply(Claim c,Batch b){throw called();}
            public TerminalEvidence finish(Claim c){throw called();}
            public TerminalEvidence abort(Claim c){throw called();}
        };
        var registration=new SourceRegistration(obs.sourceId(),obs.registrationVersion(),
            com.eda.domain.enums.AccessMode.BATCH,Set.of("stock"),scope->obs);
        var target=new TargetRegistration("target","b".repeat(64),"physical","stock",untouchedTarget);
        var binding=new Binding(registration,"stock",target,new MapperRegistration(mapping.digest(),mapping));
        var selection=binding.selection();
        var owner=new Principal("operator",Set.of(new Grant(selection,Permission.PLAN)));
        var frozen=new Catalog(List.of(binding)).plan(owner,selection,Checkpoint.initial(binding.route()),"batch-1");
        check(frozen.next().digest().equals(output.digest())&&frozen.sourceDigest().equals(source.digest()),"existing planner uses exact P9 output");
        check(frozen.manifest().plan().mappingVersion().equals(mapping.digest())&&frozen.manifest().plan().nextProjectionDigest().equals(output.digest()),"actual plan freezes mapping and output digests");
        check(frozen.manifest().batches().stream().mapToInt(b->b.events().size()).sum()==source.entries().size(),"planned creates preserve each resource/relation");

        var mappingPreview=mapping.preview(obs,itemShape,Set.of("title","shelf"),2);
        check(mappingPreview.sourceProjectionDigest().equals(source.digest())&&mappingPreview.mappingDigest().equals(mapping.digest())
            &&mappingPreview.outputProjectionDigest().equals(output.digest()),"dry-run preview bound to exact input/mapping/output");
        check(mappingPreview.targetFields().rows().stream().allMatch(row->row.cells().stream().map(Cell::field).toList().equals(List.of("shelf","title"))),"mapped preview explicit fields");
        fails(()->mapping.preview(obs,itemShape,Set.of("note"),2),"unselected field cannot leak through mapped preview");

        check(source.entries().get(pen.identity()).payload().fields().containsKey("note"),"source immutable");
        var changed=new HashMap<>(one.payload().fields());
        changed.put("qty",v(Type.STRING,"1e4"));
        fails(()->mapping.map(pen,p(changed)),"reject exponent");
        changed.put("qty",v(Type.STRING,"0002"));
        fails(()->mapping.map(pen,p(changed)),"reject noncanonical integer");
        changed.put("qty",v(Type.STRING,"2.0"));
        fails(()->mapping.map(pen,p(changed)),"reject fractional integer text even if exact");
        changed.put("qty",v(Type.STRING,"12"));changed.put("active",v(Type.STRING,"TRUE"));
        fails(()->mapping.map(pen,p(changed)),"strict boolean");
        changed.put("active",v(Type.STRING,"true"));changed.put("category",v(Type.STRING,"?"));
        fails(()->mapping.map(pen,p(changed)),"unknown dictionary key");
        changed.put("category",v(Type.STRING,"S"));changed.put("qty",v(Type.INTEGER,12));
        fails(()->mapping.map(pen,p(changed)),"source type drift");
        changed.put("qty",v(Type.STRING,"12"));changed.put("surprise",v(Type.STRING,"x"));
        fails(()->mapping.map(pen,p(changed)),"undeclared source field");
        changed.remove("surprise");changed.remove("name");
        fails(()->mapping.map(pen,p(changed)),"missing source required");
        fails(()->mapping.map(Key.resource("stock","unknown","x"),one.payload()),"undeclared shape");
        // A single invalid row prevents a complete projection from being returned.
        Entry invalid=new Entry(paper,p(changed));
        fails(()->mapping.transform(new Projection(List.of(one,invalid,vendor,link))),"all-or-nothing");
        var badRules=new ArrayList<>(rules);
        badRules.removeIf(r->r.targetField().equals("count"));
        badRules.add(rule("count","qty",Op.STRING_TO_INTEGER,AbsentPolicy.OMIT,AbsentPolicy.ERROR,null));
        fails(()->new LowCodeMappingV1(sourceModel,targetModel,List.of(new EntityMapping(itemShape,badRules),vendorMap,relationMap)),"required target cannot omit");
        fails(()->new LowCodeMappingV1(sourceModel,targetModel,List.of(itemsMap,vendorMap)),"all shapes mapped");
        fails(()->new EntitySpec(itemShape,List.of(f("same",Type.STRING,true,false),f("same",Type.STRING,false,false))),"duplicate model field");
        fails(()->new Model("wrong-shapes",List.of(sourceItems,sourceItems)),"duplicate model shape");
        fails(()->new FieldSpec("x",Type.DATE,true,false),"unsupported wire type");
        fails(()->Rule.constant("long",v(Type.STRING,"a".repeat(1025))),"literal cap");
        // Actual integer/decimal conversions reject rounding; explicit defaults distinguish missing/null.
        Key test=Key.resource("test","Quantity","q");Shape q=Shape.of(test);
        Model ms=new Model("s",List.of(new EntitySpec(q,List.of(f("v",Type.DECIMAL,false,true)))));
        Model mt=new Model("t",List.of(new EntitySpec(q,List.of(f("n",Type.INTEGER,true,true)))));
        var exact=new LowCodeMappingV1(ms,mt,List.of(new EntityMapping(q,List.of(rule("n","v",Op.DECIMAL_TO_INTEGER,AbsentPolicy.DEFAULT,AbsentPolicy.NULL,v(Type.INTEGER,7))))));
        check(exact.map(test,p(Map.of())).fields().get("n").value().equals("7"),"explicit missing default");
        check(exact.map(test,p(Map.of("v",v(Type.NULL,null)))).fields().get("n").type()==Type.NULL,"null distinct from default");
        check(exact.map(test,p(Map.of("v",v(Type.DECIMAL,"2.00")))).fields().get("n").value().equals("2"),"exact decimal to integer");
        fails(()->exact.map(test,p(Map.of("v",v(Type.DECIMAL,"2.01")))),"reject rounding");
        // Copy/trim amplification must fail before retaining more than the real per-row wire cap.
        Model largeIn=new Model("large-in",List.of(new EntitySpec(q,List.of(f("long",Type.STRING,true,false)))));
        Model largeOut=new Model("large-out",List.of(new EntitySpec(q,List.of(
            f("a",Type.STRING,true,false),f("b",Type.STRING,true,false),f("c",Type.STRING,true,false)))));
        var amplification=new LowCodeMappingV1(largeIn,largeOut,List.of(new EntityMapping(q,List.of(
            rule("a","long",Op.TRIM_ASCII,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            rule("b","long",Op.TRIM_ASCII,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null),
            rule("c","long",Op.TRIM_ASCII,AbsentPolicy.ERROR,AbsentPolicy.ERROR,null)))));
        fails(()->amplification.map(test,p(Map.of("long",v(Type.STRING," "+"x".repeat(100000)+" ")))),"per-row mapping byte amplification");
        // Bounds and heterogeneous observations.
        List<Entry> shapes=new ArrayList<>();
        for(int i=0;i<=BusinessMetadataV1.MAX_SHAPES;i++)shapes.add(new Entry(Key.resource("table"+i,"Item","x"),p(Map.of())));
        fails(()->BusinessMetadataV1.discover(new FullReferenceObservation("src","scope","v",1,"r",new Projection(shapes))),"metadata shape cap");
        var mixedSource=new Projection(List.of(new Entry(pen,p(Map.of("qty",v(Type.STRING,"12")))),
            new Entry(paper,p(Map.of("qty",v(Type.INTEGER,2))))));
        var mixed=BusinessMetadataV1.discover(new FullReferenceObservation("src","scope","v",1,"r",mixedSource));
        check(mixed.shapes().get(0).fields().get(0).observedTypes().equals(Set.of(Type.STRING,Type.INTEGER)),"heterogeneous observed types retained");
        check(mapping.transform(Projection.empty()).entries().isEmpty(),"empty input stays empty, no source authority claim");
        System.out.println("BusinessMappingSmoke checks="+checks+" metadata + immutable models + safe declarative mapping");
    }
}
