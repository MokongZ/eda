package com.eda.connector.doors;

import com.eda.domain.model.ExternalResource;
import com.eda.store.LocalSnapshotStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class DoorsDxlFixtureImporterTest {
    private static final Charset GBK=Charset.forName("GBK");
    @TempDir Path tmp;
    private static final String SCOPE="/sample/module";
    private static final String METADATA="{\"batchId\":\"test\",\"recordCount\":2,\"partCount\":1}";
    private static final String PART=String.join("\n",
            "#module\t"+SCOPE,"#type\tFormal","#count\t2",
            "#section\tobjects","abs\tid\tlevel\tdeleted\tmodified\tcreatedOn\tcreatedBy\tparentAbs\theading\ttext",
            "1\tA1\t1\tfalse\tfalse\t1 January 2026\treader\t\t示例\t正文",
            "2\tA2\t2\ttrue\ttrue\t1 January 2026\treader\tA1\t子项\t详情",
            "#section\tlinks","ownerAbs\totherAbs\tdirection",
            "#section\tattributes","abs\tname\tvalue","A2\tPriority\tHigh",
            "#section\tbaselines","major\tminor\tsuffix\tuser\tdate\tannotation","0\t1\t\treader\tdate\tnote",
            "#section\tviews","name","Simple view","");
    private Path input(String metadata,String part) throws Exception {
        Path dir=Files.createTempDirectory(tmp,"dxl-");
        Files.writeString(dir.resolve("metadata.json"),metadata,GBK);
        Files.writeString(dir.resolve("part_0.txt"),part,GBK);
        return dir;
    }
    @Test void parsesFixtureAndWritesStoreCompatibleZip() throws Exception {
        var fixture=DoorsDxlFixtureImporter.parse(input(METADATA,PART),SCOPE,Set.of(SCOPE));
        assertEquals(5,fixture.resources().size());
        ExternalResource r=fixture.resources().stream().filter(x->x.resourceType().equals("REQUIREMENT")&&x.externalId().equals("2")).findFirst().orElseThrow();
        assertEquals("1",r.parentExternalId());
        assertTrue(r.deleted());
        assertEquals("子项",r.title());
        assertEquals("High",r.attributes().get("doors:attribute:Priority"));
        assertEquals("1 January 2026",r.attributes().get("doors:createdOn"));
        assertNull(r.createdAt());
        Path zip=tmp.resolve("fixture.zip");
        DoorsDxlFixtureImporter.writeZip(fixture,zip);
        Path extracted=Files.createDirectory(tmp.resolve("raw"));
        try(ZipFile archive=new ZipFile(zip.toFile())){
            assertEquals(Set.of("snapshot_doors_fixture/metadata.json","snapshot_doors_fixture/part_0.json"),Set.copyOf(archive.stream().map(e->e.getName()).toList()));
            for(var e:archive.stream().toList())try(var stream=archive.getInputStream(e)){
                Files.copy(stream,extracted.resolve(e.getName().substring("snapshot_doors_fixture/".length())));
            }
        }
        assertEquals(5,LocalSnapshotStore.validateRawBundle(extracted).recordCount());
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(com.eda.web.security.ApiAccess.class.getName()+".principal",
                new com.eda.config.ApiSecurityProperties.Token("test","0".repeat(64),
                    java.util.Set.of(com.eda.config.ApiSecurityProperties.Role.INGESTOR),
                    java.util.List.of(new com.eda.config.ApiSecurityProperties.Grant("*","*","*"))));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try{
            var auto=org.mockito.Mockito.mock(com.eda.service.DropAutoExtractService.class);
            Path drop=tmp.resolve("drop");
            var controller=new com.eda.web.SnapshotDropController(
                    new com.eda.config.SnapshotProperties(tmp.resolve("store").toString(),7,drop.toString()),auto);
            var response=controller.upload(new org.springframework.mock.web.MockMultipartFile("file",Files.readAllBytes(zip)));
            assertEquals(Boolean.TRUE,response.get("ok"));
            String ref=(String)response.get("bundleRef");
            assertEquals(5,LocalSnapshotStore.validateRawBundle(drop.resolve(ref)).recordCount());
            org.mockito.Mockito.verify(auto).triggerForBatch(drop,ref);
        }finally{
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
        byte[] before=Files.readAllBytes(zip);
        assertThrows(java.io.IOException.class,()->DoorsDxlFixtureImporter.writeZip(fixture,zip));
        assertArrayEquals(before,Files.readAllBytes(zip));
    }
    @Test void rejectsUnknownOrIncompleteCoverageAndAmbiguousFields() throws Exception {
        List<String> bad=List.of(PART.replace("#count\t2","#count\t1"),
                PART.replace("#type\tFormal","#type\tunreadable"),
                PART.replace("A2\tPriority\tHigh","unknown\tPriority\tHigh"),
                PART.replace("A2\tPriority\tHigh","A2\tPriority\tHigh\nA2\tPriority\tLow"),
                PART.replace("子项\t详情","子项\t详情\tmore"),
                PART.replace("子项\t详情","子项\t详情\n续行"),
                PART.replace("ownerAbs\totherAbs\tdirection\n","ownerAbs\totherAbs\tdirection\nA2\t1\tOUT\n"),
                PART.replace("#section\tviews\nname\nSimple view\n",""),
                PART.replace("A1\t子项","missing\t子项"));
        for(String p:bad)
            assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(input(METADATA,p),SCOPE,Set.of(SCOPE)));
        for(String m:List.of(METADATA.replace("2","3"),METADATA.replace("\"partCount\":1","\"partCount\":0"),
                "{\"batchId\":\"test\",\"recordCount\":2,\"partCount\":1,\"scope\":\""+SCOPE+"\",\"failedCount\":1}",
                "{\"batchId\":\"test\",\"recordCount\":2,\"partCount\":1,\"scope\":\""+SCOPE+"\"}"))
            assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(input(m,PART),SCOPE,Set.of(SCOPE)));
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(input(METADATA,PART),"/other",Set.of("/other")));
    }

    @Test void checksNativeScopeAuditIncludingEmptyModule() throws Exception{
        String group="/sample",empty="/sample/empty";
        String metadata="{\"batchId\":\"scope-test\",\"scope\":\""+group+"\",\"module\":\""+group+
                "\",\"recordCount\":2,\"partCount\":2,\"failedCount\":0}";
        String emptyPart=String.join("\n","#module\t"+empty,"#type\tFormal","#count\t0",
                "#section\tobjects","abs\tid\tlevel\tdeleted\tmodified\tcreatedOn\tcreatedBy\tparentAbs\theading\ttext",
                "#section\tlinks","ownerAbs\totherAbs\tdirection","#section\tattributes","abs\tname\tvalue",
                "#section\tbaselines","major\tminor\tsuffix\tuser\tdate\tannotation","#section\tviews","name","");
        Path dir=input(metadata,PART);
        Files.writeString(dir.resolve("part_1.txt"),emptyPart,GBK);
        Path audit=dir.resolve("scope_result.txt");
        String valid="OK\tpart_0.txt\t"+SCOPE+"\t2\nEMPTY\tpart_1.txt\t"+empty+"\t0\n";
        Files.writeString(audit,valid,GBK);
        assertEquals(6,DoorsDxlFixtureImporter.parse(dir,group,Set.of(SCOPE,empty)).resources().size());
        for(String bad:List.of(valid.replace("OK","FAIL"),valid.replace("\t2\n","\t1\n"),
                valid.replace(empty,"/other"), valid.substring(0,valid.indexOf("EMPTY")), valid+valid,
                valid.replace("EMPTY","OK"),valid.replace("part_1.txt","part_0.txt"))){
            Files.writeString(audit,bad,GBK);
            assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(dir,group,Set.of(SCOPE,empty)));
        }
        Files.delete(audit);
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(dir,group,Set.of(SCOPE,empty)));
    }
    @Test void rejectsFieldsBeyondStorageBounds() throws Exception{
        Path valid=input(METADATA,PART);
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(valid,"s".repeat(257),Set.of(SCOPE)));
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(valid,SCOPE,Set.of("m".repeat(256))));
        String richHeader="ownerAbs\totherAbs\tdirection\trelationType\totherModule\n";
        for(String malformed:List.of(
                PART.replace("Simple view","v".repeat(256)),
                PART.replace("0\t1\t\treader","0\t1\t"+"s".repeat(252)+"\treader"),
                PART.replace("ownerAbs\totherAbs\tdirection\n",richHeader+"A2\t1\tOUT\t"+"r".repeat(129)+"\t"+SCOPE+"\n"),
                PART.replace("ownerAbs\totherAbs\tdirection\n",richHeader+"A2\t1\tOUT\treferences\t"+"m".repeat(513)+"\n"))){
            assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(input(METADATA,malformed),SCOPE,Set.of(SCOPE)));
        }
        String allowed=PART.replace("Simple view","v".repeat(255));
        assertEquals(5,DoorsDxlFixtureImporter.parse(input(METADATA,allowed),SCOPE,Set.of(SCOPE)).resources().size());
    }

    @Test void rejectsMalformedGbkAndUnlistedPart() throws Exception {
        Path dir=input(METADATA,PART);
        Files.write(dir.resolve("part_0.txt"),new byte[]{(byte)0x81});
        assertThrows(java.nio.charset.CharacterCodingException.class,()->DoorsDxlFixtureImporter.parse(dir,SCOPE,Set.of(SCOPE)));
        Path another=input(METADATA,PART);
        Files.writeString(another.resolve("part_1.txt"),"unexpected");
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(another,SCOPE,Set.of(SCOPE)));
    }
    @Test void richLinkRequiresBothEndpointModuleAndType() throws Exception {
        String enriched=PART.replace("ownerAbs\totherAbs\tdirection\n",
                "ownerAbs\totherAbs\tdirection\trelationType\totherModule\nA2\t1\tOUT\treferences\t"+SCOPE+"\n");
        var fixture=DoorsDxlFixtureImporter.parse(input(METADATA,enriched),SCOPE,Set.of(SCOPE));
        var r=fixture.resources().stream().filter(x->x.externalId().equals("2")).findFirst().orElseThrow();
        assertEquals(1,r.relations().size());
        assertEquals("VISIBLE",r.relations().get(0).targetVisibility());
        assertEquals("1",r.relations().get(0).targetExternalId());
        assertEquals(SCOPE,r.relations().get(0).targetContainerKey());
        String duplicate=enriched.replace("#section\tattributes","A2\t1\tOUT\treferences\t"+SCOPE+"\n#section\tattributes");
        assertThrows(IllegalArgumentException.class,()->DoorsDxlFixtureImporter.parse(input(METADATA,duplicate),SCOPE,Set.of(SCOPE)));
    }
}
