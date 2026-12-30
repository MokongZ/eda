package com.eda.diff;

import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import com.eda.util.ContentHasher;

import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/** Streaming two-pointer merge on (containerKey, externalId, resourceType), independently diffing links. */
public final class SnapshotDiffDetector implements ChangeDetector {
    public static final Comparator<ExternalResource> IDENTITY_ORDER=SnapshotDiffDetector::compareKey;

    @Override
    public Stats detect(Iterator<ExternalResource> previous, Iterator<ExternalResource> current,
                        Consumer<ExternalChange> sink){
        Objects.requireNonNull(sink);
        Peekable prev=new Peekable(previous);
        Peekable curr=new Peekable(current);
        Counts counts=new Counts();
        Consumer<ExternalChange> counted=change->{
            counts.add(change.changeType());
            sink.accept(change);
        };
        while(prev.hasNext()||curr.hasNext()){
            ExternalResource p=prev.peek(), c=curr.peek();
            if(p==null){
                counted.accept(ExternalChange.ofResource(ChangeType.CREATE,c,null,ContentHasher.hash(c)));
                links(null,c,counted);
                curr.next();
            }else if(c==null){
                links(p,null,counted);
                counted.accept(ExternalChange.ofResource(ChangeType.DELETE,p,ContentHasher.hash(p),null));
                prev.next();
            }else{
                int cmp=compareKey(p,c);
                if(cmp<0){
                    links(p,null,counted);
                    counted.accept(ExternalChange.ofResource(ChangeType.DELETE,p,ContentHasher.hash(p),null));
                    prev.next();
                }else if(cmp>0){
                    counted.accept(ExternalChange.ofResource(ChangeType.CREATE,c,null,ContentHasher.hash(c)));
                    links(null,c,counted);
                    curr.next();
                }else{
                    String before=ContentHasher.hash(p),after=ContentHasher.hash(c);
                    if(!before.equals(after))counted.accept(ExternalChange.ofResource(ChangeType.UPDATE,c,before,after));
                    links(p,c,counted);
                    prev.next();curr.next();
                }
            }
        }
        return new Stats(counts.created,counts.updated,counts.deleted);
    }

    /** Per-owner link set is bounded by validated record size; global phases are ordered in staging. */
    private static void links(ExternalResource previous,ExternalResource current,Consumer<ExternalChange> sink){
        Map<String,ExternalRelation> p=linkMap(previous), c=linkMap(current);
        var keys=new TreeSet<>(p.keySet());keys.addAll(c.keySet());
        for(String key:keys){
            ExternalRelation left=p.get(key),right=c.get(key);
            if(left==null){
                sink.accept(ExternalChange.ofRelation(ChangeType.CREATE,current,right,null,ContentHasher.relationHash(right)));
            }else if(right==null){
                sink.accept(ExternalChange.ofRelation(ChangeType.DELETE,previous,left,ContentHasher.relationHash(left),null));
            }else{
                String before=ContentHasher.relationHash(left),after=ContentHasher.relationHash(right);
                if(!before.equals(after))sink.accept(ExternalChange.ofRelation(ChangeType.UPDATE,current,right,before,after));
            }
        }
    }

    private static Map<String,ExternalRelation> linkMap(ExternalResource resource){
        var map=new TreeMap<String,ExternalRelation>();
        if(resource==null||resource.relations()==null)return map;
        var stableIds=new java.util.HashSet<String>();
        for(ExternalRelation link:resource.relations()){
            String id=ContentHasher.relationIdentity(link);
            if(link.relationId()!=null && !stableIds.add(link.relationId()))
                throw new IllegalArgumentException("stable link identity repeated within owner observation");
            if(map.putIfAbsent(id,link)!=null)throw new IllegalArgumentException("ambiguous duplicate relation identity");
        }
        return map;
    }

    static int compareKey(ExternalResource a,ExternalResource b){
        int c=safe(a.containerKey()).compareTo(safe(b.containerKey()));
        if(c!=0)return c;
        c=safe(a.externalId()).compareTo(safe(b.externalId()));
        if(c!=0)return c;
        return safe(a.resourceType()).compareTo(safe(b.resourceType()));
    }

    private static String safe(String s){return s==null?"":s;}
    private static final class Counts{
        long created,updated,deleted;
        void add(ChangeType t){switch(t){case CREATE->created++;case UPDATE->updated++;case DELETE->deleted++;}}
    }
    private static final class Peekable{
        final Iterator<ExternalResource> delegate;
        ExternalResource head;
        Peekable(Iterator<ExternalResource> delegate){this.delegate=delegate;}
        boolean hasNext(){return head!=null||delegate.hasNext();}
        ExternalResource peek(){if(head==null&&delegate.hasNext())head=delegate.next();return head;}
        ExternalResource next(){if(head==null){if(!delegate.hasNext())throw new NoSuchElementException();return delegate.next();}
            ExternalResource value=head;head=null;return value;}
    }
}
