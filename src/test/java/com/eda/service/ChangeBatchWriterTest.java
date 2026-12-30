package com.eda.service;

import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalResource;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ChangeBatchWriterTest {
    @Test
    void stagedChangeSinkNeverExceedsRowBound() {
        var sizes=new ArrayList<Integer>();
        var writer=new ChangeBatchWriter(batch->sizes.add(batch.size()));
        for(int i=0;i<1001;i++){
            var resource=new ExternalResource("c","id"+i,"R","title","data",null,false,null,null,Map.of(),List.of());
            writer.accept(ExternalChange.ofResource(ChangeType.CREATE,resource,null,"digest"));
        }
        writer.flush();
        assertEquals(List.of(500,500,1),sizes);
    }
    @Test
    void cumulativeRowLimitStopsBeforeSecondPartialFlushAndChecksBytes() {
        var sizes=new ArrayList<Integer>();
        var writer=new ChangeBatchWriter(600,10_000_000,100,batch->sizes.add(batch.size()));
        for(int i=0;i<600;i++){
            var resource=new ExternalResource("c","id"+i,"R","title","data",null,false,null,null,Map.of(),List.of());
            writer.accept(ExternalChange.ofResource(ChangeType.CREATE,resource,null,"digest"));
        }
        var resource=new ExternalResource("c","last","R","title","data",null,false,null,null,Map.of(),List.of());
        assertThrows(ChangeBatchWriter.QuotaExceeded.class,()->writer.accept(ExternalChange.ofResource(ChangeType.CREATE,resource,null,"digest")));
        assertEquals(List.of(500),sizes);
        sizes.clear();
        var bounded=new ChangeBatchWriter(batch->sizes.add(batch.size()));
        for(int i=0;i<3;i++)bounded.accept(new ExternalChange(com.eda.domain.enums.ChangeSubjectType.RESOURCE,
                ChangeType.CREATE,"R","c","id"+i,null,null,null,null,"digest","x".repeat(2_200_000)));
        bounded.flush();
        assertEquals(List.of(1,1,1),sizes);
    }
    @Test
    void cumulativeBytesAndBatchCapsAlsoStopFurtherWrites() {
        var sizes=new ArrayList<Integer>();
        var event=new ExternalChange(com.eda.domain.enums.ChangeSubjectType.RESOURCE,
                ChangeType.CREATE,"R","c","id",null,null,null,null,"digest","x".repeat(1000));
        var bytes=new ChangeBatchWriter(10,2000,10,batch->sizes.add(batch.size()));
        bytes.accept(event);
        bytes.flush();
        assertThrows(ChangeBatchWriter.QuotaExceeded.class,()->bytes.accept(event));
        assertEquals(List.of(1),sizes);
        sizes.clear();
        var batches=new ChangeBatchWriter(10,100_000,1,batch->sizes.add(batch.size()));
        batches.accept(event);batches.flush();batches.accept(event);
        assertThrows(ChangeBatchWriter.QuotaExceeded.class,batches::flush);
        assertEquals(List.of(1),sizes);
    }
}
