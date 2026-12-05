package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.OperationMismatchException;
import org.flywaydb.core.Flyway;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ObservedLabelsTest {
    @Test
    void keepsTheConcurrentReadditionAndCommitsOtherFormChanges() {
        var id = UUID.randomUUID();
        var operation = UUID.randomUUID();
        try (var a = Node.open("A", 55433); var b = Node.open("B", 55434)) {
            a.apply((adapter, field) -> adapter.create(field, id, UUID.randomUUID(), "{}", "urgent"));
            a.apply((adapter, field) -> adapter.add(field, id, UUID.randomUUID(), "obsolete"));
            var form = a.snapshot(id);
            b.receive(form);
            b.apply((adapter, field) -> adapter.remove(field, id, UUID.randomUUID(), "urgent"));
            b.apply((adapter, field) -> adapter.add(field, id, UUID.randomUUID(), "urgent"));
            b.apply((adapter, field) -> adapter.add(field, id, UUID.randomUUID(), "peer"));
            a.receive(b.snapshot(id));

            var target = Set.of("backend");
            assertEquals(CommandResult.APPLIED,
                    a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, target)));
            var result = a.snapshot(id);
            a.receive(form);
            assertEquals(CommandResult.ALREADY_APPLIED,
                    a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, target)));
            assertThrows(OperationMismatchException.class,
                    () -> a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, Set.of())));
            assertThrows(IllegalArgumentException.class,
                    () -> a.apply((adapter, field) -> adapter.setLabels(field, UUID.randomUUID(), operation, form, target)));
            assertEquals(result, a.snapshot(id));
            b.receive(result);
            assertEquals(result, b.snapshot(id));
            assertEquals(Set.of("urgent", "backend", "peer"),
                    a.apply((adapter, field) -> adapter.read(field, id)));
            assertEquals(result.getState(), b.snapshot(id).getState());
        }
    }

    private record Node(String replica, Flyway migrations, SessionFactory factory) implements AutoCloseable {
        static Node open(String replica, int port) {
            var url = System.getenv().getOrDefault("REPLICANTO_JDBC_" + replica + "_URL",
                    "jdbc:postgresql://127.0.0.1:" + port + "/replicanto");
            var schema = "observed_" + UUID.randomUUID().toString().replace("-", "");
            var migration = Flyway.configure().dataSource(url, "replicanto", "replicanto_local")
                    .schemas(schema).locations("classpath:db/migration", "classpath:db/project").cleanDisabled(false).load();
            migration.migrate();
            var registry = new StandardServiceRegistryBuilder()
                    .applySetting("jakarta.persistence.jdbc.url", url)
                    .applySetting("jakarta.persistence.jdbc.user", "replicanto")
                    .applySetting("jakarta.persistence.jdbc.password", "replicanto_local")
                    .applySetting("hibernate.default_schema", schema).build();
            try {
                var factory = new MetadataSources(registry).addAnnotatedClass(Project.class).addAnnotatedClass(CrdtState.class)
                        .addAnnotatedClassName("io.github.radonious.replicanto.postgres.AppliedOperation")
                        .buildMetadata().buildSessionFactory();
                return new Node(replica, migration, factory);
            } catch (RuntimeException failure) {
                StandardServiceRegistryBuilder.destroy(registry);
                migration.clean();
                throw failure;
            }
        }

        <R> R apply(BiFunction<HibernateOrSetAdapter, JpaOrSetField<Project, String>, R> work) {
            return factory.fromTransaction(session -> {
                var field = labels(session);
                var adapter = new HibernateOrSetAdapter(session, replica, new JpaOrSetRegistry(session.getMetamodel(), field));
                return work.apply(adapter, field);
            });
        }

        JpaOrSetSnapshot<String> snapshot(UUID id) {
            return apply((adapter, field) -> adapter.exportSnapshot(field, id));
        }

        void receive(JpaOrSetSnapshot<String> snapshot) {
            apply((adapter, field) -> {
                adapter.importSnapshot(field, snapshot);
                return null;
            });
        }

        private static JpaOrSetField<Project, String> labels(Session session) {
            var meta = session.getMetamodel();
            var mapping = JpaReplicatedEntity.fromAnnotations(meta, Project.class, entity -> "{}",
                    (id, creation) -> new Project(id, "Проект"));
            return JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", Project::labels, Project::replaceLabels);
        }

        @Override public void close() {
            try {
                factory.close();
            } finally {
                migrations.clean();
            }
        }
    }
}
