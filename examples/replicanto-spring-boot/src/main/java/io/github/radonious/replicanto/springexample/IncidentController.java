package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.TeamSnapshot;
import io.github.radonious.replicanto.postgres.TeamView;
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

import java.util.UUID;

import static io.github.radonious.replicanto.springexample.ReplicationErrors.requireFields;

@RestController
@RequestMapping("/teams")
class IncidentController {
    private final IncidentService service;
    private final ObjectMapper json;
    private final OrSetSnapshotJson<String> codec = OrSetSnapshotJson.forStrings();

    IncidentController(IncidentService service, ObjectMapper json) {
        this.service = service;
        this.json = json;
    }

    @PostMapping
    CommandResponse create(@RequestBody CreateTeam input) {
        requireFields(input.id(), input.operationId(), input.name(), input.incidentId());
        return new CommandResponse(service.create(input.id(), input.operationId(), input.name(), input.incidentId()));
    }

    @PostMapping("/{id}/activate")
    CommandResponse activate(@PathVariable UUID id, @RequestBody IncidentCommand input) {
        requireFields(input.operationId(), input.incidentId());
        return new CommandResponse(service.activate(id, input.operationId(), input.incidentId()));
    }

    @PostMapping("/{id}/close")
    CommandResponse close(@PathVariable UUID id, @RequestBody IncidentCommand input) {
        requireFields(input.operationId(), input.incidentId());
        return new CommandResponse(service.close(id, input.operationId(), input.incidentId()));
    }

    @GetMapping("/{id}")
    TeamView read(@PathVariable UUID id) {
        return service.read(id);
    }

    @GetMapping("/{id}/snapshot")
    Snapshot exportSnapshot(@PathVariable UUID id) {
        var snapshot = service.exportSnapshot(id);
        return new Snapshot("team", id, snapshot.getName(), json.readTree(codec.encode(snapshot.getActiveIncidents())));
    }

    @PutMapping("/{id}/snapshot")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void importSnapshot(@PathVariable UUID id, @RequestBody Snapshot input) {
        requireFields(input.name(), input.activeIncidents());
        if (!"team".equals(input.type()) || !id.equals(input.id())) {
            throw new IllegalArgumentException("Тип и UUID снимка должны совпадать с маршрутом.");
        }
        service.importSnapshot(new TeamSnapshot(id, input.name(), codec.decode(input.activeIncidents().toString())));
    }

    record CreateTeam(UUID id, UUID operationId, String name, String incidentId) {}
    record IncidentCommand(UUID operationId, String incidentId) {}
    record CommandResponse(CommandResult result) {}
    record Snapshot(String type, UUID id, String name, JsonNode activeIncidents) {}
}
