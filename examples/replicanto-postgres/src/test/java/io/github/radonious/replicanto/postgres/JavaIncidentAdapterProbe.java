package io.github.radonious.replicanto.postgres;

import jakarta.persistence.EntityManager;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public final class JavaIncidentAdapterProbe {
    private JavaIncidentAdapterProbe() {}

    public static void createAndRepeat(EntityManager manager, UUID teamId, UUID operationId, String name) {
        HibernateIncidentAdapter adapter = new HibernateIncidentAdapter(manager, "A");
        assertEquals(CommandResult.APPLIED, adapter.create(teamId, operationId, name, "email-outage"));
        assertEquals(CommandResult.ALREADY_APPLIED, adapter.create(teamId, operationId, name, "email-outage"));
        assertThrows(OperationMismatchException.class, () -> adapter.create(teamId, operationId, name, "I99"));
        assertEquals(Set.of("email-outage"), adapter.read(teamId).getActiveIncidents());
    }
}
