package com.eda.store;

import com.eda.diff.SnapshotDiffDetector;
import com.eda.domain.model.ExternalResource;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.util.TokenBuffer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.stream.Stream;

/** Bounded file-backed external sort for unordered legacy fixture snapshot parts. */
final class ExternalResourceSorter {
    static final int MAX_RECORD_BYTES=256*1024;
    private static final long CHUNK_BYTES=32L*1024*1024;
    private static final int CHUNK_RECORDS=4096;
    private static final int FAN_IN=16;
    private static final long SORT_QUOTA=2L*1024*1024*1024;
    private static final long FREE_RESERVE=16L*1024*1024;
    private static final System.Logger LOG=System.getLogger(ExternalResourceSorter.class.getName());
    private final ObjectMapper mapper;
    private final ObjectReader records;

    ExternalResourceSorter(ObjectMapper mapper) {
        this.mapper=mapper.copy();
        this.mapper.getFactory().setStreamReadConstraints(StreamReadConstraints.builder()
                .maxStringLength(MAX_RECORD_BYTES).maxNestingDepth(64).maxNumberLength(256).build());
        this.records=this.mapper.readerFor(ExternalResource.class).without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    record Sorted(SnapshotStore.ResourceCursor cursor,long resourceCount,long relationCount) implements AutoCloseable {
        @Override public void close(){cursor.close();}
    }
    private record Row(ExternalResource value,byte[] bytes){}
    private static final class Counter {long records;long relations;}

    Sorted sort(Path dir,int partCount,long expectedCount) {
        Path work=null;
        try {
            work=Files.createTempDirectory(dir.toAbsolutePath().getParent(),".eda-sort-");
            Budget budget=new Budget(work);
            Counter counters=new Counter();
            var runs=new ArrayList<Path>();
            var buffer=new ArrayList<Row>(CHUNK_RECORDS);
            long[] chunk={0};
            for(int part=0;part<partCount;part++) {
                Path file=dir.resolve(LocalSnapshotStore.PART_PREFIX+part+".json");
                scan(file,value->{
                    if(value==null || blank(value.containerKey()) || blank(value.externalId()) || blank(value.resourceType()))
                        throw new SnapshotInvalidException("invalid resource identity");
                    try {
                        com.eda.util.ContentHasher.requireUnicodeScalar(value.containerKey());
                        com.eda.util.ContentHasher.requireUnicodeScalar(value.externalId());
                        com.eda.util.ContentHasher.hash(value);
                        if(value.relations()!=null){
                            var identities=new java.util.HashSet<String>();
                            var stableIds=new java.util.HashSet<String>();
                            for(var relation:value.relations()){
                                if(relation==null)throw new SnapshotInvalidException("null relation");
                                if(relation.relationId()!=null && !stableIds.add(relation.relationId())
                                        || !identities.add(com.eda.util.ContentHasher.relationIdentity(relation)))
                                    throw new SnapshotInvalidException("ambiguous duplicate relation identity");
                                com.eda.util.ContentHasher.relationHash(relation);
                            }
                        }
                    }catch(IllegalArgumentException invalid){
                        throw new SnapshotInvalidException("invalid canonical resource or relation",invalid);
                    }
                    byte[] encoded=mapper.writeValueAsBytes(value);
                    if(encoded.length>MAX_RECORD_BYTES)throw new SnapshotInvalidException("resource exceeds record size limit");
                    if(!buffer.isEmpty() && (chunk[0]+encoded.length>CHUNK_BYTES || buffer.size()>=CHUNK_RECORDS)){
                        runs.add(flush(buffer,budget));
                        chunk[0]=0;
                    }
                    buffer.add(new Row(value,encoded));
                    chunk[0]+=encoded.length;
                    counters.records=Math.incrementExact(counters.records);
                    if(value.relations()!=null)counters.relations=Math.addExact(counters.relations,value.relations().size());
                });
            }
            if(counters.records!=expectedCount)throw new SnapshotInvalidException("recordCount mismatch");
            if(!buffer.isEmpty())runs.add(flush(buffer,budget));
            if(runs.isEmpty())runs.add(Files.createTempFile(work,"run-",".jsonl"));
            List<Path> current=runs;
            while(current.size()>1) {
                var next=new ArrayList<Path>();
                for(int start=0;start<current.size();start+=FAN_IN){
                    List<Path> group=current.subList(start,Math.min(start+FAN_IN,current.size()));
                    if(group.size()==1){next.add(group.get(0));continue;}
                    Path merged=merge(group,budget);
                    next.add(merged);
                    for(Path file:group)budget.delete(file);
                }
                current=next;
            }
            var cursor=new Cursor(work,current.get(0));
            work=null; // cursor owns cleanup from this point, including early close.
            return new Sorted(cursor,counters.records,counters.relations);
        }catch(IOException e){
            throw new SnapshotInvalidException("external sort failed",e);
        }finally{
            if(work!=null)cleanup(work);
        }
    }

    @FunctionalInterface private interface RecordConsumer {void accept(ExternalResource value)throws IOException;}

    /** Parses one object at a time and explicitly validates array framing and trailing content. */
    void scan(Path part,RecordConsumer consumer)throws IOException {
        if(!Files.isRegularFile(part,LinkOption.NOFOLLOW_LINKS))throw new SnapshotInvalidException("missing part");
        try(InputStream in=new BufferedInputStream(Files.newInputStream(part,LinkOption.NOFOLLOW_LINKS));
            JsonParser p=mapper.getFactory().createParser(in)){
            if(p.nextToken()!=JsonToken.START_ARRAY)throw new SnapshotInvalidException("part must be an array");
            JsonToken token;
            while((token=p.nextToken())!=JsonToken.END_ARRAY){
                if(token!=JsonToken.START_OBJECT)throw new SnapshotInvalidException("part item must be an object");
                // Bound raw token count and byte window BEFORE binding a resource object.
                // A large array of tiny fields cannot allocate an unbounded map/list.
                long start=p.currentTokenLocation().getByteOffset();
                int depth=0, tokens=0;
                try(TokenBuffer buffer=new TokenBuffer(p)) {
                    do {
                        JsonToken current=p.currentToken();
                        if(current==null)throw new SnapshotInvalidException("truncated resource");
                        if(++tokens>32768)throw new SnapshotInvalidException("resource exceeds token limit");
                        if(current.isStructStart())depth++;
                        if(current.isStructEnd())depth--;
                        buffer.copyCurrentEvent(p);
                        long end=p.currentLocation().getByteOffset();
                        if(start>=0 && end>=start && end-start>MAX_RECORD_BYTES)
                            throw new SnapshotInvalidException("resource exceeds record size limit");
                        if(depth==0)break;
                        p.nextToken();
                    }while(true);
                    try(JsonParser buffered=buffer.asParser(mapper)){
                        if(buffered.nextToken()!=JsonToken.START_OBJECT)throw new SnapshotInvalidException("invalid resource object");
                        consumer.accept(records.readValue(buffered));
                    }
                }
            }
            if(p.nextToken()!=null)throw new SnapshotInvalidException("unexpected trailing part content");
        }
    }

    long count(Path dir,int partCount)throws IOException{
        long[] count={0};
        for(int i=0;i<partCount;i++)scan(dir.resolve(LocalSnapshotStore.PART_PREFIX+i+".json"),value->count[0]++);
        return count[0];
    }

    private Path flush(List<Row> buffer,Budget budget)throws IOException{
        buffer.sort(Comparator.comparing(Row::value,SnapshotDiffDetector.IDENTITY_ORDER));
        Path out=Files.createTempFile(budget.root,"run-",".jsonl");
        try(OutputStream target=new BufferedOutputStream(Files.newOutputStream(out,StandardOpenOption.WRITE))){
            ExternalResource last=null;
            for(Row row:buffer){
                requireDistinct(last,row.value());
                budget.write(target,row.bytes());
                last=row.value();
            }
        }
        buffer.clear();
        return out;
    }

    private Path merge(List<Path> group,Budget budget)throws IOException{
        Path out=Files.createTempFile(budget.root,"merge-",".jsonl");
        List<RunReader> readers=new ArrayList<>();
        PriorityQueue<RunReader> heap=new PriorityQueue<>(Comparator.comparing(r->r.current,SnapshotDiffDetector.IDENTITY_ORDER));
        try(OutputStream target=new BufferedOutputStream(Files.newOutputStream(out,StandardOpenOption.WRITE))){
            for(Path in:group){
                RunReader reader=new RunReader(in);
                readers.add(reader);
                if(reader.advance())heap.add(reader);
            }
            ExternalResource last=null;
            while(!heap.isEmpty()){
                RunReader reader=heap.remove();
                requireDistinct(last,reader.current);
                budget.write(target,reader.line.getBytes(StandardCharsets.UTF_8));
                last=reader.current;
                if(reader.advance())heap.add(reader);
            }
        }finally{
            IOException error=null;
            for(RunReader r:readers){
                try{r.close();}catch(IOException e){if(error==null)error=e;else error.addSuppressed(e);}
            }
            if(error!=null)LOG.log(System.Logger.Level.WARNING,"sort reader close failed",error);
        }
        return out;
    }

    private static void requireDistinct(ExternalResource last,ExternalResource next){
        if(last!=null && SnapshotDiffDetector.IDENTITY_ORDER.compare(last,next)>=0)
            throw new SnapshotInvalidException("duplicate or unordered resource identity");
    }
    private static boolean blank(String s){return s==null||s.isBlank();}

    private final class RunReader implements AutoCloseable {
        final BufferedReader reader;
        String line;
        ExternalResource current;
        RunReader(Path path)throws IOException{reader=Files.newBufferedReader(path,StandardCharsets.UTF_8);}
        boolean advance()throws IOException{
            line=reader.readLine();
            if(line==null){current=null;return false;}
            if(line.getBytes(StandardCharsets.UTF_8).length>MAX_RECORD_BYTES)throw new SnapshotInvalidException("sort record too large");
            current=mapper.readValue(line,ExternalResource.class);
            return true;
        }
        @Override public void close()throws IOException{reader.close();}
    }

    private final class Cursor implements SnapshotStore.ResourceCursor {
        final Path work;
        final RunReader input;
        boolean ready;
        boolean closed;
        Cursor(Path work,Path file)throws IOException{this.work=work;this.input=new RunReader(file);}
        @Override public boolean hasNext(){
            if(closed)return false;
            if(ready)return true;
            try{
                ready=input.advance();
                if(!ready)close();
                return ready;
            }catch(IOException | RuntimeException e){
                close();
                throw new SnapshotInvalidException("cannot read sorted resource cursor",e);
            }
        }
        @Override public ExternalResource next(){
            if(!hasNext())throw new NoSuchElementException();
            ready=false;
            return input.current;
        }
        @Override public void close(){
            if(closed)return;
            closed=true;
            try{input.close();}catch(IOException e){LOG.log(System.Logger.Level.WARNING,"sort cursor close failed",e);}
            cleanup(work);
        }
    }

    private static final class Budget {
        final Path root;
        long bytes;
        Budget(Path root){this.root=root;}
        void write(OutputStream out,byte[] data)throws IOException{
            long n=data.length+1L;
            if(n>SORT_QUOTA-bytes || Files.getFileStore(root).getUsableSpace()<n+FREE_RESERVE)
                throw new SnapshotInvalidException("sort disk budget exhausted");
            out.write(data);out.write('\n');bytes+=n;
        }
        void delete(Path file)throws IOException{
            long size=Files.size(file);Files.delete(file);bytes-=size;
        }
    }

    private static void cleanup(Path work){
        try(Stream<Path> paths=Files.walk(work)){
            for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);
        }catch(IOException e){LOG.log(System.Logger.Level.WARNING,"sort staging cleanup failed",e);}
    }
}
