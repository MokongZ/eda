package com.eda.web;

import com.eda.config.ApiSecurityProperties;
import com.eda.web.security.ApiAuthenticationFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ControlIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    static final String API = "/api/control/pipelines";
    static final String DRAFT = """
            {"route":{"engine":"drop","source":"local-drop","scope":"%s","mode":"DROP","target":"offline-fixture-v1"},
            "title":"Inventory","description":"test","expected":0}
            """;

    @Test void publishedVersionSurvivesEditAndDuplicateLaunch() throws Exception {
        String draft = DRAFT.formatted(UUID.randomUUID());
        var data = mvc.perform(post(API).contentType("application/json").content(draft))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String path = API + "/" + mapper.readTree(data).get("id").asText();
        String reqId = UUID.randomUUID().toString();
        String launch = "{\"version\":2,\"requestId\":\"" + reqId + "\"}";
        mvc.perform(post(path + "/runs").contentType("application/json").content(launch)).andExpect(status().isConflict());
        mvc.perform(post(path + "/publish?expected=1")).andExpect(status().isOk()).andExpect(jsonPath("$.active").value(2));
        mvc.perform(post(path + "/publish?expected=1")).andExpect(status().isConflict());
        mvc.perform(put(path).contentType("application/json").content(draft.replace(":0}", ":2}")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active").value(2));
        for (int i = 0; i < 2; i++) mvc.perform(post(path + "/runs").contentType("application/json").content(launch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.nativeId").exists());
        mvc.perform(get(path + "/runs")).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(post(path + "/runs/" + reqId + "/recover?action=RECONCILE"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.result.nativeId").exists());
        mvc.perform(post(path + "/runs/" + reqId + "/recover?action=CANCEL"))
                .andExpect(status().isConflict());
        mvc.perform(post(path + "/disable?expected=3")).andExpect(status().isOk());
        mvc.perform(get(path + "/history")).andExpect(jsonPath("$.length()").value(4));
        mvc.perform(post(path + "/runs").contentType("application/json")
                .content("{\"version\":2,\"requestId\":\"" + UUID.randomUUID() + "\"}")).andExpect(status().isConflict());
    }

    @Test void sameRequestIdAcrossDifferentPipelinesIsIsolated() throws Exception {
        String sharedRequestId = UUID.randomUUID().toString();
        String launch = "{\"version\":2,\"requestId\":\"" + sharedRequestId + "\"}";
        for (int i = 0; i < 2; i++) {
            String draft = DRAFT.formatted("scope-" + UUID.randomUUID());
            String id = mapper.readTree(mvc.perform(post(API).contentType("application/json").content(draft))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("id").asText();
            mvc.perform(post(API + "/" + id + "/publish?expected=1")).andExpect(status().isOk());
            mvc.perform(post(API + "/" + id + "/runs").contentType("application/json").content(launch))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(sharedRequestId))
                    .andExpect(jsonPath("$.result.nativeId").exists());
        }
    }

    @Test void cannotInventConnectorOrTarget() throws Exception {
        for (String draft : new String[]{DRAFT.replace("local-drop", "not-registered"), DRAFT.replace("offline-fixture-v1", "other")}) {
            mvc.perform(post(API).contentType("application/json").content(draft.formatted("inventory")))
                    .andExpect(status().is4xxClientError());
        }
    }

    @Test void defaultDisabledFilterRejectsConsoleShell() throws Exception {
        var filter = new ApiAuthenticationFilter(
                new ApiSecurityProperties(false, List.of()), new MockEnvironment(), false, false, false, false, false);
        var req = new MockHttpServletRequest("GET", "/console/index.html");
        req.setSecure(true);
        var res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());
        assertEquals(401, res.getStatus());
    }

    @Test void workspaceListsDropChoiceAndConsoleAssetsWhenBuilt() throws Exception {
        mvc.perform(get("/api/control"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles").isArray())
                .andExpect(jsonPath("$.routes[0].engine").value("drop"))
                .andExpect(jsonPath("$.routes[0].source").value("local-drop"))
                .andExpect(jsonPath("$.routes[0].target").value("offline-fixture-v1"));
        if (new ClassPathResource("static/console/index.html").exists()) {
            mvc.perform(get("/console/index.html"))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("/console/app.js")))
                    .andExpect(content().string(containsString("/console/app.css")));
            mvc.perform(get("/console/app.js")).andExpect(status().isOk());
            mvc.perform(get("/console/app.css")).andExpect(status().isOk());
        }
        // Default-closed verification: eda.mvp.enabled=false disables Stage 2 controllers by default
        mvc.perform(get("/api/mvp/datasources")).andExpect(status().isNotFound());
        mvc.perform(get("/api/data/models")).andExpect(status().isNotFound());
    }
}
