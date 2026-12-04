package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static io.github.radonious.replicanto.springexample.ReplicationErrors.requireFields;

@RestController
@RequestMapping("/projects")
class ProjectController {
    private final ProjectService service;
    private final ObjectMapper json;
    private final OrSetSnapshotJson<String> codec = OrSetSnapshotJson.forStrings();

    ProjectController(ProjectService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @PostMapping
    CommandResponse create(@RequestBody CreateProject input) {
        requireFields(input.id(), input.operationId(), input.name(), input.label());
        return new CommandResponse(service.create(input.id(), input.operationId(), input.name(), input.label()));
    }

    @PostMapping("/managed")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createManaged(@RequestBody ManagedProject input) {
        requireFields(input.id(), input.name(), input.labels());
        service.createManaged(input.id(), input.name(), input.labels());
    }

    @PostMapping("/{id}/managed-labels")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void editManagedLabels(@PathVariable UUID id, @RequestBody ManagedLabels input) {
        requireFields(input.add(), input.remove());
        service.editManagedLabels(id, input.add(), input.remove());
    }

    @PostMapping("/{id}/add-label")
    CommandResponse add(@PathVariable UUID id, @RequestBody LabelCommand input) {
        requireFields(input.operationId(), input.label());
        return new CommandResponse(service.add(id, input.operationId(), input.label()));
    }

    @PostMapping("/{id}/remove-label")
    CommandResponse remove(@PathVariable UUID id, @RequestBody LabelCommand input) {
        requireFields(input.operationId(), input.label());
        return new CommandResponse(service.remove(id, input.operationId(), input.label()));
    }

    @GetMapping("/{id}")
    ProjectService.ProjectView read(@PathVariable UUID id) {
        return service.read(id);
    }

    @GetMapping("/{id}/snapshot")
    Snapshot exportSnapshot(@PathVariable UUID id) {
        var snapshot = service.exportSnapshot(id);
        return new Snapshot(snapshot.getEntityType(), id, snapshot.getFieldId(),
                json.readTree(snapshot.getCreationJson()), json.readTree(codec.encode(snapshot.getState())));
    }

    @PutMapping("/{id}/snapshot")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void importSnapshot(@PathVariable UUID id, @RequestBody Snapshot input) {
        requireFields(input.type(), input.field(), input.creation(), input.state());
        if (!id.equals(input.id())) {
            throw new IllegalArgumentException("UUID снимка должен совпадать с маршрутом.");
        }
        service.importSnapshot(new JpaOrSetSnapshot<>(input.type(), id, input.field(),
                input.creation().toString(), codec.decode(input.state().toString())));
    }

    @GetMapping
    List<ProjectService.ProjectView> listActive() {
        return service.listActive();
    }

    @PostMapping("/{id}/fields/{field}/{operation}")
    CommandResponse command(@PathVariable UUID id, @PathVariable String field, @PathVariable String operation,
                            @RequestBody FieldCommand input) {
        requireFields(input.operationId(), input.parameters());
        return new CommandResponse(service.command(id, input.operationId(), field, operation, input.parameters().toString()));
    }

    @GetMapping("/{id}/full-snapshot")
    JsonNode exportFull(@PathVariable UUID id) {
        return json.readTree(service.exportFull(id));
    }

    @PutMapping("/{id}/full-snapshot")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void importFull(@PathVariable UUID id, @RequestBody JsonNode snapshot) {
        service.importFull(id, snapshot.toString());
    }

    record FieldCommand(UUID operationId, JsonNode parameters) {}
    record CreateProject(UUID id, UUID operationId, String name, String label) {}
    record LabelCommand(UUID operationId, String label) {}
    record ManagedProject(UUID id, String name, Set<String> labels) {}
    record ManagedLabels(Set<String> add, Set<String> remove) {}
    record CommandResponse(CommandResult result) {}
    record Snapshot(String type, UUID id, String field, JsonNode creation, JsonNode state) {}
}
