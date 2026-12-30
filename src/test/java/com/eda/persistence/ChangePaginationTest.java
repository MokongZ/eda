package com.eda.persistence;

import com.eda.domain.enums.ChangeType;
import com.eda.domain.enums.ExtractionType;
import com.eda.domain.enums.TriggerType;
import com.eda.domain.model.ExternalChange;
import com.eda.domain.model.ExternalRelation;
import com.eda.domain.model.ExternalResource;
import com.eda.domain.model.ExtractionRun;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ChangePaginationTest {
    @Autowired ChangeRepository changes;
    @Autowired RunRepository runs;
    @Test
    void boundedExclusiveCursorOrdersDependencyPhases() {
        var run=new ExtractionRun("page-"+UUID.randomUUID(),"A",ExtractionType.FULL,TriggerType.MANUAL);
        runs.insert(run);
        var resource=new ExternalResource("c","one","R","title","body",null,false,null,null,Map.of(),List.of());
        var link=new ExternalRelation("OUT","related","c","two",null,"R","l","OUT_OF_SCOPE",Map.of());
        changes.saveAll(run.id(),"drop",run.dataSourceId(),List.of(
                ExternalChange.ofResource(ChangeType.DELETE,resource,"a",null),
                ExternalChange.ofRelation(ChangeType.CREATE,resource,link,null,"b"),
                ExternalChange.ofResource(ChangeType.CREATE,resource,null,"c"),
                ExternalChange.ofRelation(ChangeType.DELETE,resource,link,"d",null)));
        var page1=changes.pageByRunId(run.id(),-1,0,2);
        assertEquals(List.of(0,1),page1.stream().map(ChangeRepository.ChangeRow::phase).toList());
        var last=page1.get(1);
        var page2=changes.pageByRunId(run.id(),last.phase(),last.id(),2);
        assertEquals(List.of(2,3),page2.stream().map(ChangeRepository.ChangeRow::phase).toList());
        last=page2.get(1);
        assertTrue(changes.pageByRunId(run.id(),last.phase(),last.id(),2).isEmpty());
    }
}
