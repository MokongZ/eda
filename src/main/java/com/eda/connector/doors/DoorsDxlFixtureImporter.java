package com.eda.connector.doors;

import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionScope;
import com.eda.store.LocalSnapshotStore;
import com.eda.store.SnapshotRawWriter;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Offline, non-authoritative DOORS Classic 9.6 DXL export fixture importer.
 * Format evidence: MokongZ/doors-demo DxlTsvParser, export_scope.dxl and
 * export_snapshot.dxl. No source polling or production delivery.
 * The legacy format cannot prove FULL coverage, typed attributes, or link
 * identity. Never use the output as authoritative data. It is a v1 fixture.
 */
public final class DoorsDxlFixtureImporter {
    private static final Charset GBK = Charset.forName("GBK");
    private static final ObjectMapper JSON = LocalSnapshotStore.defaultMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_PART_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PARTS = 256;
    private static final int MAX_ROWS = 60_000;
    private static final int MAX_FIELD = 16_384;
    private static final String OBJECTS = "abs\tid\tlevel\tdeleted\tmodified\tcreatedOn\tcreatedBy\tparentAbs\theading\ttext";
    private static final String LINKS = "ownerAbs\totherAbs\tdirection";
    private static final String RICH_LINKS = LINKS + "\trelationType\totherModule";
    private static final Map<String,String> HEADERS = Map.of(
            "objects", OBJECTS, "attributes", "abs\tname\tvalue",
            "links", LINKS, "baselines", "major\tminor\tsuffix\tuser\tdate\tannotation",
            "views", "name");
    private DoorsDxlFixtureImporter() {}

    /** Explicit module allowlist is required; result is suitable only for isolated fixture inspection. */
    public static final class Fixture {
        private final String batchId, scope;
        private final List<ExternalResource> resources;
        private Fixture(String batchId,String scope,List<ExternalResource> resources){
            this.batchId=batchId;this.scope=scope;this.resources=List.copyOf(resources);
        }
        public String batchId(){return batchId;}
        public String scope(){return scope;}
        public List<ExternalResource> resources(){return resources;}
    }

    public static Fixture parse(Path directory, String expectedScope, Set<String> expectedModules)
            throws IOException {
        canonical(expectedScope, "scope",256);
        if (expectedModules == null || expectedModules.isEmpty() || expectedModules.size() > MAX_PARTS)
            throw invalid("explicit nonempty module allowlist required");
        Set<String> modules = Set.copyOf(expectedModules);
        for (String module : modules) canonical(module, "module",255);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw invalid("input must be a real directory");
        Budget budget = new Budget();
        JsonNode md = JSON.readTree(read(directory.resolve("metadata.json"), 64*1024, budget));
        if (md == null || !md.isObject()) throw invalid("metadata must be a JSON object");
        Set<String> allowed = Set.of("batchId","scope","module","recordCount","partCount","failedCount");
        for (Iterator<String> it=md.fieldNames();it.hasNext();)
            if (!allowed.contains(it.next())) throw invalid("unsupported metadata field");
        String batch = md.path("batchId").isTextual() ? md.path("batchId").textValue() : null;
        canonical(batch, "batch",128-"doors-fixture:".length());
        int parts = count(md,"partCount",MAX_PARTS);
        int records = count(md,"recordCount",MAX_ROWS);
        if (parts == 0 || parts != modules.size()) throw invalid("incomplete module part coverage");
        boolean scopeExport=md.has("scope")||md.has("module")||md.has("failedCount");
        if(scopeExport){
            if(count(md,"failedCount",MAX_PARTS)!=0) throw invalid("export has failed parts");
            for(String k:List.of("scope","module")){
                if(!md.path(k).isTextual()||!expectedScope.equals(md.path(k).textValue()))
                    throw invalid("declared scope mismatch");
            }
        }else if(parts!=1||!modules.contains(expectedScope)){
            throw invalid("single-module metadata requires exact module path as scope");
        }
        Set<String> entries = new HashSet<>();
        entries.add("metadata.json");
        if(scopeExport)entries.add("scope_result.txt");
        for(int p=0;p<parts;p++) entries.add("part_"+p+".txt");
        try(var paths=Files.list(directory)) {
            for(Iterator<Path> it=paths.iterator();it.hasNext();) {
                Path p=it.next();
                if(!entries.remove(p.getFileName().toString()) || !Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                    throw invalid("unexpected or unsafe DXL directory entry");
            }
        }
        if(!entries.isEmpty()) throw invalid("missing DXL part");
        Map<String,Module> parsed = new LinkedHashMap<>();
        Map<String,Audit> audit=scopeExport?readAudit(read(directory.resolve("scope_result.txt"),512*1024,budget),parts):Map.of();
        long actual=0;
        for(int p=0;p<parts;p++) {
            String filename="part_"+p+".txt";
            Module module = part(read(directory.resolve(filename),MAX_PART_BYTES,budget),budget);
            if(scopeExport){
                Audit item=audit.get(filename);
                if(item==null||!item.module.equals(module.path)||item.count!=module.objects.size())
                    throw invalid("audit conflicts with part");
            }
            if (!modules.contains(module.path) || parsed.putIfAbsent(module.path,module)!=null)
                throw invalid("unknown or duplicate module");
            actual+=module.objects.size();
        }
        if(actual!=records || !parsed.keySet().equals(modules)) throw invalid("declared count or module set mismatch");
        List<ExternalResource> result=new ArrayList<>();
        for(Module m: parsed.values()) {
            result.add(new ExternalResource(m.path, m.path, "MODULE",m.path,null,null,false,null,null,
                    Map.of("doors:moduleType","Formal"),List.of()));
            for(Obj o: m.objects.values()) {
                List<ExternalRelation> relations=new ArrayList<>();
                for(Link link:o.links) {
                    Module target=parsed.get(link.module);
                    String visibility=target==null ? "OUT_OF_SCOPE" : target.byAbs.containsKey(link.otherAbs) ? "VISIBLE" : "UNKNOWN";
                    relations.add(new ExternalRelation(link.direction,link.type,link.module,link.otherAbs,null,
                            "REQUIREMENT",null,visibility,Map.of()));
                }
                String parent=null;
                if(!o.parent.isEmpty()) {
                    Obj po=m.objects.get(o.parent);
                    if(po==null || po.abs.equals(o.abs) || po.level!=o.level-1) throw invalid("invalid or absent parent");
                    parent=po.abs;
                } else if(o.level!=1) throw invalid("missing parent for non-root object");
                result.add(new ExternalResource(m.path,o.abs,"REQUIREMENT",o.heading,o.text,parent,o.deleted,null,null,
                        Map.copyOf(o.attrs),List.copyOf(relations)));
            }
            for(String[] row:m.baselines) {
                String key=row[0]+"."+row[1]+":"+row[2];
                result.add(new ExternalResource(m.path,key,"DOORS_BASELINE",key,row[5],null,false,null,null,
                        Map.of("doors:user",row[3],"doors:date",row[4]),List.of()));
            }
            for(String view:m.views)
                result.add(new ExternalResource(m.path,view,"DOORS_VIEW",view,null,null,false,null,null,Map.of(),List.of()));
        }
        return new Fixture("doors-fixture:"+batch,expectedScope,result);
    }

    /** Convert to an EDA v1 ZIP without registering any production source or writing any target. */
    public static void writeZip(Fixture fixture, Path output) throws IOException {
        Path target=output.toAbsolutePath().normalize();
        Path parent=target.getParent();
        if(parent==null || !Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS))
            throw invalid("output parent must exist");
        // Use a private temporary stage, validate before exposing any ZIP.
        Path stage=Files.createTempDirectory(parent,".doors-fixture-");
        Path temp=null;
        try {
            SnapshotRawWriter.write(stage,fixture.batchId(),fixture.scope(),fixture.resources(),50);
            LocalSnapshotStore.validateRawBundle(stage);
            temp=Files.createTempFile(parent,".doors-fixture-",".zip");
            try(ZipOutputStream zip=new ZipOutputStream(Files.newOutputStream(temp));
                var files=Files.list(stage)) {
                for(Path f: files.sorted().toList()) {
                    zip.putNextEntry(new ZipEntry("snapshot_doors_fixture/"+f.getFileName()));
                    Files.copy(f,zip);
                    zip.closeEntry();
                }
            }
            // No overwrite: move without REPLACE_EXISTING.
            Files.move(temp,target);
            temp=null;
        } finally {
            if(temp!=null) Files.deleteIfExists(temp);
            try(var all=Files.walk(stage)) {
                for(Path p:all.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    /** Usage: --fixture-only input-directory output.zip scope module [module ...]. */
    public static void main(String[] args) throws IOException {
        if(args.length<5 || !"--fixture-only".equals(args[0]))
            throw invalid("usage: --fixture-only input-directory output.zip scope module [module ...]");
        Set<String> modules=new LinkedHashSet<>(Arrays.asList(args).subList(4,args.length));
        if(modules.size()!=args.length-4) throw invalid("duplicate allowlist module");
        writeZip(parse(Path.of(args[1]),args[3],modules),Path.of(args[2]));
    }

    private static Module part(String input,Budget budget) {
        // Legacy unescaped TSV cannot safely distinguish lines containing embedded
        // newlines from rows. Deliberately reject non-exact-width/unknown lines
        // rather than reconciling damaged data by heuristics.
        if(!input.endsWith("\n")) throw invalid("DXL part is truncated or lacks final newline");
        Iterator<String> lines=input.lines().iterator();
        String path=meta(next(lines),"module");
        canonical(path,"module",255);
        if(!"Formal".equals(meta(next(lines),"type"))) throw invalid("non-formal or unreadable module");
        int declared=positiveOrZero(meta(next(lines),"count"),MAX_ROWS);
        Map<String,List<String[]>> sections=new LinkedHashMap<>();
        String section=null;
        int columns=0;
        while(lines.hasNext()){
            String line=lines.next();
            if(line.length()>MAX_FIELD*10)throw invalid("oversized TSV line");
            if(line.startsWith("#section\t")){
                section=meta(line,"section");
                String expected=HEADERS.get(section);
                if(expected==null || sections.putIfAbsent(section,new ArrayList<>())!=null)
                    throw invalid("unknown, duplicate or incomplete section");
                String header=next(lines);
                if(!header.equals(expected) && !(section.equals("links") && header.equals(RICH_LINKS)))
                    throw invalid("unsupported section header");
                columns=header.split("\t",-1).length;
                continue;
            }
            if(section==null || line.startsWith("#") || line.isEmpty())
                throw invalid("ambiguous TSV record or control line");
            budget.row();
            long tabs=line.chars().filter(ch->ch=='\t').count();
            if(tabs!=columns-1) throw invalid("ambiguous TSV field width or continuation");
            String[] row=line.split("\t",-1);
            for(String value:row) {
                if(value.length()>MAX_FIELD || value.codePoints().anyMatch(Character::isISOControl))
                    throw invalid("oversized or invalid TSV field");
            }
            sections.get(section).add(row);
        }
        if(!sections.keySet().equals(HEADERS.keySet()) || sections.get("objects").size()!=declared)
            throw invalid("missing sections or declared object count mismatch");
        Module m=new Module(path);
        for(String[] r:sections.get("objects")) {
            String abs=positive(r[0]); canonical(r[1],"object identifier",255);
            int level=positiveOrZero(r[2],1_000);
            if(level==0) throw invalid("invalid object level");
            Obj o=new Obj(abs,level,bool(r[3]),r[7],r[8],r[9]);
            if(!r[7].isEmpty()) canonical(r[7],"parent identifier",255);
            o.attrs.put("doors:identifier",r[1]);o.attrs.put("doors:level",r[2]);o.attrs.put("doors:modified",Boolean.toString(bool(r[4])));
            o.attrs.put("doors:createdOn",r[5]);o.attrs.put("doors:createdBy",r[6]);
            if(m.objects.putIfAbsent(r[1],o)!=null || m.byAbs.putIfAbsent(abs,o)!=null)
                throw invalid("duplicate object identity");
        }
        for(String[] r:sections.get("attributes")){
            Obj o=m.objects.get(r[0]); canonical(r[1],"attribute name",512);
            if(o==null || o.attrs.putIfAbsent("doors:attribute:"+r[1],r[2])!=null)
                throw invalid("unknown attribute owner or duplicate attribute");
        }
        for(String[] r:sections.get("links")){
            if(r.length!=5) throw invalid("legacy link lacks target module and relation type; cannot infer endpoint");
            Obj o=m.objects.get(r[0]);
            if(o==null || !Set.of("OUT","IN").contains(r[2])) throw invalid("invalid link owner or direction");
            canonical(r[3],"relation type",128);canonical(r[4],"target module",512);
            Link l=new Link(positive(r[1]),r[2],r[3],r[4]);
            if(!o.links.add(l)) throw invalid("duplicate ambiguous link without stable link ID");
        }
        Set<String> baselineIds=new HashSet<>();
        for(String[] r:sections.get("baselines")){
            positiveOrZero(r[0],Integer.MAX_VALUE);positiveOrZero(r[1],Integer.MAX_VALUE);
            if(!r[2].isEmpty()) canonical(r[2],"baseline suffix",255);
            String identity=r[0]+"."+r[1]+":"+r[2];
            canonical(identity,"baseline identity",255);
            if(!baselineIds.add(identity)) throw invalid("duplicate baseline");
            m.baselines.add(r);
        }
        for(String[] r:sections.get("views")){
            canonical(r[0],"view",255);
            if(!m.views.add(r[0])) throw invalid("duplicate view");
        }
        return m;
    }

    private record Audit(String module,int count){}
    private static Map<String,Audit> readAudit(String text,int parts){
        if(!text.endsWith("\n"))throw invalid("truncated scope result");
        Map<String,Audit> result=new HashMap<>();
        Iterator<String> lines=text.lines().iterator();
        while(lines.hasNext()){
            String line=lines.next();
            if(line.length()>1024||line.chars().filter(c->c=='\t').count()!=3)
                throw invalid("invalid scope result row");
            String[] values=line.split("\t",-1);
            String status=values[0],filename=values[1],module=values[2];
            if(!Set.of("OK","EMPTY").contains(status)||!filename.matches("part_(0|[1-9][0-9]{0,2})\\.txt"))
                throw invalid("failed or invalid scope result");
            int index=positiveOrZero(filename.substring(5,filename.length()-4),MAX_PARTS-1);
            if(index>=parts)throw invalid("unexpected scope result part");
            canonical(module,"audit module",255);
            int count=positiveOrZero(values[3],MAX_ROWS);
            if(status.equals("EMPTY")?count!=0:count==0)throw invalid("invalid scope result status count");
            if(result.putIfAbsent(filename,new Audit(module,count))!=null)throw invalid("duplicate scope result part");
        }
        if(result.size()!=parts)throw invalid("scope result coverage incomplete");
        return result;
    }

    private static String read(Path path,int max,Budget budget) throws IOException {
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)) throw invalid("missing or unsafe export file");
        int limit=Math.min(max,MAX_BYTES-budget.bytes);
        byte[] bytes;
        try(var stream=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            bytes=stream.readNBytes(limit+1);
        }
        if(bytes.length>limit) throw invalid("export byte quota exceeded");
        budget.bytes+=bytes.length;
        return GBK.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    private static String next(Iterator<String> lines){
        if(!lines.hasNext()) throw invalid("incomplete TSV section");
        return lines.next();
    }
    private static String meta(String row,String key){
        if(row.length()>2048 || row.chars().filter(ch->ch=='\t').count()!=1)
            throw invalid("invalid metadata line");
        String[] v=row.split("\t",-1);
        if(v.length!=2 || !v[0].equals("#"+key)) throw invalid("unexpected DXL metadata line");
        return v[1];
    }
    private static int count(JsonNode md,String key,int max) {
        JsonNode v=md.path(key);
        if(!v.isIntegralNumber()||!v.canConvertToInt()||v.intValue()<0||v.intValue()>max)
            throw invalid("invalid metadata count");
        return v.intValue();
    }
    private static int positiveOrZero(String s,int max){
        try {
            if(!s.matches("0|[1-9][0-9]{0,9}")) throw invalid("invalid decimal");
            long n=Long.parseLong(s);
            if(n>max) throw invalid("decimal outside range");
            return (int)n;
        } catch(NumberFormatException e){throw invalid("invalid decimal");}
    }
    private static String positive(String s){
        try{
            if(!s.matches("[1-9][0-9]{0,18}") || Long.parseLong(s)<=0) throw invalid("invalid absolute number");
            return s;
        }catch(NumberFormatException e){throw invalid("invalid absolute number");}
    }
    private static boolean bool(String s) {
        if("true".equals(s)) return true;
        if("false".equals(s)) return false;
        throw invalid("invalid boolean");
    }
    private static void canonical(String s,String name,int limit){
        if(!ExtractionScope.isCanonical(s)||s.length()>limit) throw invalid("invalid "+name);
    }
    private static IllegalArgumentException invalid(String reason){return new IllegalArgumentException(reason);}
    private static final class Budget{
        int bytes,rows;
        void row(){if(++rows>MAX_ROWS)throw invalid("export row quota exceeded");}
    }
    private static final class Module{
        final String path;
        final Map<String,Obj> objects=new LinkedHashMap<>(), byAbs=new HashMap<>();
        final List<String[]> baselines=new ArrayList<>();
        final Set<String> views=new LinkedHashSet<>();
        Module(String path){this.path=path;}
    }
    private static final class Obj{
        final String abs,parent,heading,text;
        final int level;
        final boolean deleted;
        final Map<String,String> attrs=new LinkedHashMap<>();
        final Set<Link> links=new LinkedHashSet<>();
        Obj(String abs,int level,boolean deleted,String parent,String heading,String text){
            this.abs=abs;this.level=level;this.deleted=deleted;this.parent=parent;this.heading=heading;this.text=text;
        }
    }
    private record Link(String otherAbs,String direction,String type,String module){}
}
