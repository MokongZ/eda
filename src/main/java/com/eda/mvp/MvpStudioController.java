package com.eda.mvp;

import com.eda.mvp.MvpAssociationService.*;
import com.eda.mvp.MvpDataSourceService.*;
import com.eda.mvp.MvpMappingAssemblyService.*;
import com.eda.mvp.MvpModelService.*;
import com.eda.mvp.MvpScheduleService.*;
import com.eda.product.BusinessMetadataV1.Discovery;
import com.eda.web.security.ApiAccess;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/mvp")
@ConditionalOnProperty(prefix = "eda.mvp", name = "enabled", havingValue = "true")
public class MvpStudioController {
    private final MvpDataSourceService dataSources;
    private final MvpModelService models;
    private final MvpMappingAssemblyService mappings;
    private final MvpAssociationService associations;
    private final MvpScheduleService schedules;

    public MvpStudioController(
            MvpDataSourceService dataSources,
            MvpModelService models,
            MvpMappingAssemblyService mappings,
            MvpAssociationService associations,
            MvpScheduleService schedules
    ) {
        this.dataSources = dataSources;
        this.models = models;
        this.mappings = mappings;
        this.associations = associations;
        this.schedules = schedules;
    }

    public record DataSourceCatalog(
            List<String> allowedEndpoints,
            List<String> credentialRefs,
            List<DataSourceView> datasources
    ) {}

    @GetMapping("/datasources")
    public DataSourceCatalog listDataSources() {
        var actor = ApiAccess.current();
        boolean isAdmin = actor.roles().contains(com.eda.config.ApiSecurityProperties.Role.SOURCE_ADMIN);
        return new DataSourceCatalog(
                isAdmin ? dataSources.allowedEndpoints() : List.of(),
                isAdmin ? dataSources.credentialRefs() : List.of(),
                dataSources.list(actor)
        );
    }

    @PostMapping("/datasources")
    public DataSourceView createDataSource(@RequestBody DataSourceDraft draft) {
        return dataSources.save(ApiAccess.current(), true, draft);
    }

    @PutMapping("/datasources/{id}")
    public DataSourceView updateDataSource(@PathVariable String id, @RequestBody DataSourceDraft draft) {
        if (!id.equals(draft.id())) throw new IllegalArgumentException("datasource id mismatch");
        return dataSources.save(ApiAccess.current(), false, draft);
    }

    @PostMapping("/datasources/test")
    public ConnectionTestReport testAdhocDataSource(@RequestBody DataSourceDraft draft) {
        return dataSources.testAdhoc(ApiAccess.current(), draft);
    }

    @PostMapping("/datasources/{id}/test")
    public ConnectionTestReport testSavedDataSource(@PathVariable String id) {
        return dataSources.testSaved(ApiAccess.current(), id);
    }

    @PostMapping("/datasources/{id}/publish")
    public DataSourceView publishDataSource(@PathVariable String id, @RequestParam int expected) {
        return dataSources.transition(ApiAccess.current(), id, expected, true);
    }

    @PostMapping("/datasources/{id}/disable")
    public DataSourceView disableDataSource(@PathVariable String id, @RequestParam int expected) {
        return dataSources.transition(ApiAccess.current(), id, expected, false);
    }

    @PostMapping("/datasources/{id}/discover")
    public Discovery discoverDataSource(@PathVariable String id) {
        return dataSources.discover(ApiAccess.current(), id);
    }

    @GetMapping("/models")
    public List<ModelView> listModels() {
        return models.list(ApiAccess.current());
    }

    @PostMapping("/models")
    public ModelView createModel(@RequestBody ModelDraft draft) {
        return models.save(ApiAccess.current(), true, draft);
    }

    @PutMapping("/models/{id}")
    public ModelView updateModel(@PathVariable String id, @RequestBody ModelDraft draft) {
        if (!id.equals(draft.id())) throw new IllegalArgumentException("model id mismatch");
        return models.save(ApiAccess.current(), false, draft);
    }

    @PostMapping("/models/{id}/publish")
    public ModelView publishModel(@PathVariable String id, @RequestParam int expected) {
        return models.transition(ApiAccess.current(), id, expected, true);
    }

    @PostMapping("/models/{id}/disable")
    public ModelView disableModel(@PathVariable String id, @RequestParam int expected) {
        return models.transition(ApiAccess.current(), id, expected, false);
    }

    @GetMapping("/mappings")
    public List<BindingView> listMappings() {
        return mappings.listBindings(ApiAccess.current());
    }

    @PostMapping("/mappings/preview")
    public MappingPreviewReport previewMapping(@RequestBody MappingRequest req) {
        return mappings.preview(ApiAccess.current(), req);
    }

    @PostMapping("/mappings/assemble")
    public AssembleResult assembleMapping(@RequestBody AssembleRequest req) {
        return mappings.assemble(ApiAccess.current(), req);
    }

    @GetMapping("/associations")
    public List<RuleView> listAssociations() {
        return associations.list(ApiAccess.current());
    }

    @PostMapping("/associations")
    public RuleView saveAssociation(@RequestBody RuleDraft draft) {
        return associations.saveAndPublish(ApiAccess.current(), draft);
    }

    @PostMapping("/associations/{id}/evaluate")
    public RuleView evaluateAssociation(@PathVariable String id) {
        return associations.evaluateManual(ApiAccess.current(), id);
    }

    @GetMapping("/schedules/{pipelineId}")
    public Map<String, Object> getSchedule(@PathVariable String pipelineId) {
        return schedules.get(ApiAccess.current(), pipelineId)
                .<Map<String, Object>>map(s -> Map.of("configured", true, "schedule", s))
                .orElseGet(() -> Map.of("configured", false));
    }

    @PutMapping("/schedules/{pipelineId}")
    public ScheduleView configureSchedule(@PathVariable String pipelineId, @RequestBody ScheduleRequest req) {
        return schedules.configure(ApiAccess.current(), pipelineId, req);
    }
}
