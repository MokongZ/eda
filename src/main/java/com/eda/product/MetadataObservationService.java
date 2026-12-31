package com.eda.product;

import com.eda.platform.PlatformPlanningV2.*;
import java.util.concurrent.Semaphore;

/** P8-A bounded reference metadata entrypoint. Process-local cap; no target or durable source-head mutation. */
public final class MetadataObservationService {
    private final Semaphore permits=new Semaphore(1);
    public static final class Busy extends RuntimeException { public Busy(){super("metadata observation busy");} }
    public BusinessMetadataV1.Discovery discover(Catalog catalog,Principal principal,Selection selection){
        if(!permits.tryAcquire())throw new Busy();
        try{return BusinessMetadataV1.discover(catalog.observeReference(principal,selection));}
        finally{permits.release();}
    }
}
