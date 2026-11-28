package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.HibernateIncidentAdapter;
import io.github.radonious.replicanto.postgres.TeamNotFoundException;
import io.github.radonious.replicanto.postgres.TeamSnapshot;
import io.github.radonious.replicanto.postgres.TeamView;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
class IncidentService {
    private final HibernateIncidentAdapter adapter;

    // Spring передаёт прокси EntityManager, связанный с текущей транзакцией.
    IncidentService(EntityManager entityManager, @Value("${replicanto.replica-id}") String replicaId) {
        adapter = new HibernateIncidentAdapter(entityManager, replicaId);
    }

    @Transactional
    public CommandResult create(UUID teamId, UUID operationId, String name, String incidentId) {
        return adapter.create(teamId, operationId, name, incidentId);
    }

    @Transactional
    public CommandResult activate(UUID teamId, UUID operationId, String incidentId) {
        return adapter.activate(teamId, operationId, incidentId);
    }

    @Transactional
    public CommandResult close(UUID teamId, UUID operationId, String incidentId) {
        return adapter.close(teamId, operationId, incidentId);
    }

    @Transactional(readOnly = true)
    public TeamView read(UUID teamId) {
        var team = adapter.read(teamId);
        if (team == null) {
            throw new TeamNotFoundException(teamId);
        }
        return team;
    }

    @Transactional(readOnly = true)
    public TeamSnapshot exportSnapshot(UUID teamId) {
        var snapshot = adapter.exportSnapshot(teamId);
        if (snapshot == null) {
            throw new TeamNotFoundException(teamId);
        }
        return snapshot;
    }

    @Transactional
    public void importSnapshot(TeamSnapshot snapshot) {
        adapter.importSnapshot(snapshot);
    }
}
