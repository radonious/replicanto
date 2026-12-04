package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.OrSetTag;
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.postgres.AutomaticOrSet;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import org.flywaydb.core.Flyway;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;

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
                project.replaceLabels(Set.of("urgent", "keep"));
                session.persist(project);
                session.persist(new Project(UUID.randomUUID(), "Вторая запись в пакете"));
                session.flush();
                session.flush();
            });
            factory.inTransaction(session -> {
                var project = session.find(Project.class, id);
                assertEquals(Set.of("urgent", "keep"), project.labels());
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
                    assertTrue(labels.remove("urgent"));
                    assertTrue(labels.addAll(Set.of("urgent", "backend")));
                });
                project.editableLabels().clear();
                first.flush();
                first.flush();
                transaction.commit();
            }
            factory.inTransaction(session -> {
                var project = session.find(Project.class, id);
                var labels = project.editableLabels();
                assertEquals(Set.of("urgent", "backend"), labels);
                assertFalse(labels.add("backend"));
                assertFalse(labels.remove("missing"));
                assertTrue(labels.addAll(Set.of("one", "two", "three")));
                assertTrue(labels.removeAll(Set.of("urgent", "one")));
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
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
            flyway.clean();
        }
    }
}
