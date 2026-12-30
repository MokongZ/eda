package com.eda.diff;

import com.eda.domain.enums.ChangeSubjectType;
import com.eda.domain.enums.ChangeType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RelationDiffTest {
    private ExternalResource res(List<ExternalRelation> links){
        return new ExternalResource("module-a","owner","Requirement","title","body",null,false,null,null,Map.of(),links);
    }

    private ExternalRelation link(String stableId,String version){
        return new ExternalRelation("OUT","related","module-b","target",version,"Record",stableId,"OUT_OF_SCOPE",Map.of());
    }

    @Test
    void distinctParallelLinksAndVersionChangesAreIndependentSubjects() {
        var a=res(List.of(link("l1","1"),link("l2","1")));
        var b=res(List.of(link("l2","2"),link("l3","1")));
        var out=new ArrayList<ExternalChange>();
        var stats=new SnapshotDiffDetector().detect(List.of(a).iterator(),List.of(b).iterator(),out::add);
        assertEquals(1,stats.created());
        assertEquals(1,stats.updated());
        assertEquals(1,stats.deleted());
        assertTrue(out.stream().allMatch(c->c.subjectType()==ChangeSubjectType.RELATION));
        assertTrue(out.stream().anyMatch(c->c.changeType()==ChangeType.DELETE && "l1".equals(c.relationId())));
        assertTrue(out.stream().anyMatch(c->c.changeType()==ChangeType.UPDATE && "l2".equals(c.relationId())));
        assertTrue(out.stream().anyMatch(c->c.changeType()==ChangeType.CREATE && "l3".equals(c.relationId())));
        assertTrue(out.stream().allMatch(c->"module-b".equals(c.targetContainerKey())));
    }

    @Test
    void duplicateEndpointWithoutDistinctStableIdsIsRejected() {
        var link=new ExternalRelation("OUT","related","other","target",null);
        var bad=res(List.of(link,link));
        assertThrows(IllegalArgumentException.class,()->new SnapshotDiffDetector().detect(
                List.<ExternalResource>of().iterator(),List.of(bad).iterator(),c->{}));
    }
    @Test
    void stableIdIsUniqueWithinOwnerAndChangedEndpointCreatesAndDeletes() {
        var left=link("stable","1");
        var right=new ExternalRelation("OUT","related","module-c","new-target","1","Record","stable","OUT_OF_SCOPE",Map.of());
        var out=new ArrayList<ExternalChange>();
        var stats=new SnapshotDiffDetector().detect(List.of(res(List.of(left))).iterator(),List.of(res(List.of(right))).iterator(),out::add);
        assertEquals(1,stats.created());
        assertEquals(1,stats.deleted());
        assertEquals(0,stats.updated());
        assertTrue(out.stream().allMatch(e->e.subjectType()==ChangeSubjectType.RELATION));
        assertThrows(IllegalArgumentException.class,()->new SnapshotDiffDetector().detect(
                List.<ExternalResource>of().iterator(),List.of(res(List.of(left,right))).iterator(),c->{}));
    }
}
