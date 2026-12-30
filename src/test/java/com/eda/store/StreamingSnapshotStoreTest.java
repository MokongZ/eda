package com.eda.store;

import com.eda.domain.model.ExternalResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StreamingSnapshotStoreTest {
    @TempDir Path tmp;
    private ExternalResource record(int n){
        String id=String.format("%07d",n);
        return new ExternalResource("fixture",id,"Record","title","content",null,false,null,null,Map.of(),List.of());
    }

    @Test
    void multipleSortRunsMergeInOrderAndCloseRemovesStaging() throws Exception {
        var store=new LocalSnapshotStore(tmp.resolve("store"));
        Path raw=tmp.resolve("raw");
        var input=new ArrayList<ExternalResource>();
        for(int i=5000;i>=1;i--)input.add(record(i)); // crosses CHUNK_RECORDS=4096
        SnapshotRawWriter.write(raw,"batch","A",input,1000);
        var meta=store.ingest(raw,1,"ds","A");
        try(var cursor=store.openResources(meta.snapshotId())){
            assertTrue(cursor.hasNext());
            assertEquals("0000001",cursor.next().externalId());
        }
        try(var children=Files.list(tmp.resolve("store"))){
            assertFalse(children.anyMatch(p->p.getFileName().toString().startsWith(".eda-sort-")));
        }
        try(var cursor=store.openResources(meta.snapshotId())){
            int i=0;
            while(cursor.hasNext())assertEquals(String.format("%07d",++i),cursor.next().externalId());
            assertEquals(5000,i);
        }
    }

    @Test
    void detectsDuplicateIdentityAcrossExternalSortRuns() {
        var store=new LocalSnapshotStore(tmp.resolve("store"));
        var input=new ArrayList<ExternalResource>();
        for(int i=1;i<=5000;i++)input.add(record(i));
        input.add(record(1));
        Path raw=tmp.resolve("bad");
        SnapshotRawWriter.write(raw,"batch","A",input,1000);
        assertThrows(SnapshotInvalidException.class,()->store.ingest(raw,1,"ds","A"));
    }
    @Test
    void giantSmallTokenRecordAndMalformedUnicodeAreRejectedBeforeCommit() throws Exception {
        var store=new LocalSnapshotStore(tmp.resolve("store"));
        Path raw=tmp.resolve("oversized");
        Files.createDirectories(raw);
        Files.writeString(raw.resolve("metadata.json"),"{\"batchId\":\"oversized\",\"scopeKey\":\"A\",\"partCount\":1,\"recordCount\":1}");
        StringBuilder b=new StringBuilder("[{\"containerKey\":\"c\",\"externalId\":\"1\",\"resourceType\":\"R\",\"attributes\":{");
        for(int i=0;i<50000;i++){
            if(i>0)b.append(',');
            b.append('\"').append("k").append(i).append("\":\"v\"");
        }
        b.append("}}]");
        Files.writeString(raw.resolve("part_0.json"),b);
        assertThrows(SnapshotInvalidException.class,()->store.ingest(raw,1,"ds","A"));
        Files.writeString(raw.resolve("part_0.json"),"[{\"containerKey\":\"c\",\"externalId\":\"1\",\"resourceType\":\"R\",\"title\":\"\\uD800\"}]");
        assertThrows(SnapshotInvalidException.class,()->store.ingest(raw,2,"ds","A"));
    }
}
