package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.OrSetTag;
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.postgres.AutomaticOrSet;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.OperationMismatchException;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import org.flywaydb.core.Flyway;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutomaticOrSetTest {
    @Test
    void initializesJsonbSetAndSnapshotOnInsert() {
        var url = System.getenv().getOrDefault("REPLICANTO_JDBC_A_URL", "jdbc:postgresql://127.0.0.1:55433/replicanto");
        var schema = "auto_" + UUID.randomUUID().toString().replace("-", "");
        var flyway = Flyway.configure().dataSource(url, "replicanto", "replicanto_local")
                .schemas(schema).locations("classpath:db/replicanto", "classpath:db/project").cleanDisabled(false).load();
        flyway.migrate();
        var bootstrap = new BootstrapServiceRegistryBuilder().applyIntegrator(new AutomaticOrSet("A")).build();
        var registry = new StandardServiceRegistryBuilder(bootstrap)
                .applySetting("jakarta.persistence.jdbc.url", url)
                .applySetting("jakarta.persistence.jdbc.user", "replicanto")
                .applySetting("jakarta.persistence.jdbc.password", "replicanto_local")
                .applySetting("hibernate.jdbc.batch_size", 20)
                .applySetting("hibernate.default_schema", schema).build();
        try (var factory = new MetadataSources(registry).addAnnotatedClass(Project.class).addAnnotatedClass(CrdtState.class)
                .addAnnotatedClassName("io.github.radonious.replicanto.postgres.AppliedOperation")
                .buildMetadata().buildSessionFactory()) {
            var id = UUID.randomUUID();
            factory.inTransaction(session -> {
                var project = new Project(id, "Проект");
                project.replaceLabels(Set.of("milk", "keep"));
                session.persist(project);
                session.persist(new Project(UUID.randomUUID(), "Вторая запись в пакете"));
                session.flush();
                session.flush();
            });
            factory.inTransaction(session -> {
                var project = session.find(Project.class, id);
                assertEquals(Set.of("milk", "keep"), project.labels());
                assertEquals("TrackedSet", project.editableLabels().getClass().getSimpleName());
                var snapshot = session.createNativeQuery(
                        "select cast(snapshot as text) from " + schema + ".replicanto_crdt_state where entity_id = :id", String.class)
                        .setParameter("id", id).getSingleResult();
                var additions = OrSetSnapshotJson.forStrings().decode(snapshot).getAdditions();
                assertEquals(Set.of(new OrSetTag("A", 1), new OrSetTag("A", 2)),
                        additions.stream().map(entry -> entry.getTag()).collect(java.util.stream.Collectors.toSet()));
                var restored = new OrSet<String>("read");
                restored.merge(OrSetSnapshotJson.forStrings().decode(snapshot));
                assertEquals(project.labels(), restored.read());
            });
            try (var first = factory.openSession()) {
                var transaction = first.beginTransaction();
                var project = first.find(Project.class, id);
                factory.inTransaction(second -> {
                    var labels = second.find(Project.class, id).editableLabels();
                    assertTrue(labels.remove("milk"));
                    assertTrue(labels.addAll(Set.of("milk", "backend")));
                });
                project.editableLabels().clear();
                first.flush();
                first.flush();
                transaction.commit();
            }
            factory.inTransaction(session -> {
                var project = session.find(Project.class, id);
                var labels = project.editableLabels();
                assertEquals(Set.of("milk", "backend"), labels);
                assertFalse(labels.add("backend"));
                assertFalse(labels.remove("missing"));
                assertTrue(labels.addAll(Set.of("one", "two", "three")));
                assertTrue(labels.removeAll(Set.of("milk", "one")));
                assertTrue(labels.retainAll(Set.of("backend", "two")));
                var it = labels.iterator();
                while (it.hasNext()) {
                    if (it.next().equals("two")) it.remove();
                }
                session.flush();
                assertEquals(Set.of("backend"), labels);
            });
            try (var session = factory.openSession()) {
                var transaction = session.beginTransaction();
                var detached = session.find(Project.class, id);
                session.detach(detached);
                detached.editableLabels().add("detached");
                assertThrows(IllegalArgumentException.class, () -> session.merge(detached));
                transaction.rollback();
            }
            try (var session = factory.openSession()) {
                var transaction = session.beginTransaction();
                var labels = session.find(Project.class, id).editableLabels();
                labels.clear();
                labels.add("rollback");
                session.flush();
                transaction.rollback();
            }
            factory.inTransaction(session -> assertEquals(Set.of("backend"), session.find(Project.class, id).labels()));
            var rolledBack = UUID.randomUUID();
            try (var session = factory.openSession()) {
                var transaction = session.beginTransaction();
                var project = new Project(rolledBack, "Откат");
                project.replaceLabels(Set.of("discard"));
                session.persist(project);
                session.flush();
                transaction.rollback();
            }
            factory.inTransaction(session -> {
                var count = session.createNativeQuery(
                        "select count(*) from " + schema + ".replicanto_crdt_state where entity_id = :id", Long.class)
                        .setParameter("id", rolledBack).getSingleResult();
                assertEquals(0L, count);
            });
            var importedId = UUID.randomUUID();
            var incoming = new OrSet<String>("B");
            incoming.add("obsolete");
            incoming.remove("obsolete");
            factory.inTransaction(session -> {
                var meta = session.getMetamodel();
                var mapping = JpaReplicatedEntity.fromAnnotations(meta, Project.class, entity -> "{}",
                        (uuid, creation) -> new Project(uuid, "Полученный проект"));
                var labels = JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", Project::labels, Project::replaceLabels);
                var adapter = new HibernateOrSetAdapter(session, "A", new JpaOrSetRegistry(meta, labels));
                adapter.create(labels, UUID.randomUUID(), UUID.randomUUID(), "{}", "explicit");
                adapter.importSnapshot(labels, new JpaOrSetSnapshot<>("project", importedId, "labels", "{}", incoming.snapshot()));
            });
            factory.inTransaction(session -> {
                var stored = session.createNativeQuery(
                        "select cast(snapshot as text) from " + schema + ".replicanto_crdt_state where entity_id = :id", String.class)
                        .setParameter("id", importedId).getSingleResult();
                assertEquals(incoming.snapshot(), OrSetSnapshotJson.forStrings().decode(stored));
            });
            verifyBatchEdit(factory, schema);
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
            flyway.clean();
        }
    }

    private static void verifyBatchEdit(SessionFactory factory, String schema) {
        var id = UUID.randomUUID();
        var operation = UUID.randomUUID();
        var other = new OrSet<String>("B");
        factory.inTransaction(session -> {
            var field = labels(session);
            var adapter = adapter(session, field);
            adapter.create(field, id, UUID.randomUUID(), "{}", "urgent");
        });
        var original = factory.fromTransaction(session -> batchSnapshot(session, id));
        other.merge(original.getState());
        other.remove("urgent");
        other.add("urgent");

        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            var field = labels(session);
            assertEquals(CommandResult.APPLIED, adapter(session, field)
                    .edit(field, id, operation, Set.of("backend", "database"), Set.of("urgent")));
            session.flush();
            tx.rollback();
        }
        assertEquals(original, factory.fromTransaction(session -> batchSnapshot(session, id)));

        factory.inTransaction(session -> {
            var field = labels(session);
            var adapter = adapter(session, field);
            assertEquals(CommandResult.APPLIED, adapter.edit(field, id, operation,
                    new LinkedHashSet<>(List.of("backend", "database")), Set.of("urgent")));
        });
        var edited = factory.fromTransaction(session -> batchSnapshot(session, id));
        assertEquals(original.getState().getAdditions().stream().map(entry -> entry.getTag())
                .collect(java.util.stream.Collectors.toSet()), edited.getState().getRemovedTags());
        assertEquals(Set.of("backend", "database"),
                factory.fromTransaction(session -> session.find(Project.class, id).labels()));
        factory.inTransaction(session -> {
            var field = labels(session);
            var adapter = adapter(session, field);
            adapter.importSnapshot(field, new JpaOrSetSnapshot<>("project", id, "labels", "{}", other.snapshot()));
        });
        var after = factory.fromTransaction(session -> batchSnapshot(session, id));
        factory.inTransaction(session -> {
            var field = labels(session);
            var adapter = adapter(session, field);
            assertEquals(CommandResult.ALREADY_APPLIED, adapter.edit(field, id, operation,
                    new LinkedHashSet<>(List.of("database", "backend")), Set.of("urgent")));
            assertThrows(OperationMismatchException.class,
                    () -> adapter.edit(field, id, operation, Set.of("backend"), Set.of("urgent")));
            assertThrows(IllegalArgumentException.class,
                    () -> adapter.edit(field, id, UUID.randomUUID(), Set.of("urgent"), Set.of("urgent")));
            assertEquals(Set.of("urgent", "backend", "database"), session.find(Project.class, id).labels());
            assertEquals(1L, session.createNativeQuery("select count(*) from " + schema
                    + ".replicanto_applied_operation where operation_id = :id", Long.class)
                    .setParameter("id", operation).getSingleResult());
        });
        assertEquals(after, factory.fromTransaction(session -> batchSnapshot(session, id)));
    }

    private static JpaOrSetField<Project, String> labels(Session session) {
        var meta = session.getMetamodel();
        var mapping = JpaReplicatedEntity.fromAnnotations(meta, Project.class, entity -> "{}",
                (uuid, creation) -> new Project(uuid, "Проект"));
        return JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", Project::labels, Project::replaceLabels);
    }

    private static HibernateOrSetAdapter adapter(Session session, JpaOrSetField<Project, String> field) {
        return new HibernateOrSetAdapter(session, "A", new JpaOrSetRegistry(session.getMetamodel(), field));
    }

    private static JpaOrSetSnapshot<String> batchSnapshot(Session session, UUID id) {
        var field = labels(session);
        return adapter(session, field).exportSnapshot(field, id);
    }
}
