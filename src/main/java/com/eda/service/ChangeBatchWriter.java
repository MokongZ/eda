package com.eda.service;

import com.eda.domain.model.ExternalChange;
import com.eda.exception.EdaException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Bounded change staging buffer. Caller persists every flushed batch in a fenced DB transaction. */
final class ChangeBatchWriter implements Consumer<ExternalChange> {
    private static final int MAX_ROWS=500;
    private static final int MAX_BYTES=4*1024*1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Consumer<List<ExternalChange>> flushTo;
    private final ArrayList<ExternalChange> buffer=new ArrayList<>(MAX_ROWS);
    private final long maxTotalRows,maxTotalBytes;
    private final int maxBatches;
    private int bytes,batches;
    private long totalRows,totalBytes;
    static final class QuotaExceeded extends EdaException {QuotaExceeded(String message){super(message);}}
    ChangeBatchWriter(Consumer<List<ExternalChange>> flushTo){this(50_000_000L,2L*1024*1024*1024,100_000,flushTo);}
    ChangeBatchWriter(long maxRows,long maxBytes,int maxBatches,Consumer<List<ExternalChange>> flushTo){
        if(maxRows<1||maxRows>50_000_000L||maxBytes<1||maxBatches<1||maxBatches>100_000)
            throw new IllegalArgumentException("invalid stage budget");
        this.maxTotalRows=maxRows;this.maxTotalBytes=maxBytes;this.maxBatches=maxBatches;this.flushTo=flushTo;
    }
    @Override public void accept(ExternalChange c){
        int size;
        try{size=JSON.writeValueAsBytes(c).length;}
        catch(com.fasterxml.jackson.core.JsonProcessingException e){throw new EdaException("invalid change encoding",e);}
        if(size>MAX_BYTES||totalRows>=maxTotalRows||size>maxTotalBytes-totalBytes)
            throw new QuotaExceeded("change stage quota exhausted");
        if(!buffer.isEmpty() && (buffer.size()>=MAX_ROWS || size>MAX_BYTES-bytes))flush();
        buffer.add(c);bytes+=size;totalRows++;totalBytes+=size;
    }
    void flush(){
        if(buffer.isEmpty())return;
        if(batches>=maxBatches)throw new QuotaExceeded("change stage batch quota exhausted");
        flushTo.accept(List.copyOf(buffer));
        batches++;
        buffer.clear();bytes=0;
    }
}
