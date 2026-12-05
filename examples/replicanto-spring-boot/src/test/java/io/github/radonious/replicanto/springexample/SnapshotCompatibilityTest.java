package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateAnnotatedCrdt;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedOrSet;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.flywaydb.core.Flyway;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.type.SqlTypes;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SnapshotCompatibilityTest {
    @Test
    void exchangesLegacyFieldsInBothDirectionsAndPreservesTheNewField() {
        var oldUrl = System.getenv().getOrDefault("REPLICANTO_JDBC_A_URL", "jdbc:postgresql://127.0.0.1:55433/replicanto");
        var newUrl = System.getenv().getOrDefault("REPLICANTO_JDBC_B_URL", "jdbc:postgresql://127.0.0.1:55434/replicanto");
        var oldDatabase = migrate(oldUrl, "5");
        var newDatabase = migrate(newUrl, "latest");
        var id = UUID.randomUUID();
        var legacyFields = Set.of("labels");
        try {
            try (var old = open(oldDatabase, oldUrl, LegacyProject.class);
                 var upgraded = open(newDatabase, newUrl, Project.class)) {
                old.inTransaction(session -> {
                    session.persist(new LegacyProject(id, "{}"));
                    issue(legacy(session), id, "labels", "add", "{\"element\":\"old\"}");
                });
                var first = old.fromTransaction(session -> legacy(session).exportSnapshot(id));
                assertThrows(IllegalArgumentException.class,
                        () -> upgraded.inTransaction(session -> current(session, "B").importSnapshot(id, first)));
                upgraded.inTransaction(session -> current(session, "B").importSnapshot(id, first, legacyFields));
                assertEquals("", upgraded.fromTransaction(session -> session.find(Project.class, id).view().description()));

                upgraded.inTransaction(session -> {
                    var adapter = current(session, "B");
                    issue(adapter, id, "description", "insert", "{\"index\":0,\"text\":\"new description\"}");
                    issue(adapter, id, "labels", "add", "{\"element\":\"new\"}");
                });
                var compatible = upgraded.fromTransaction(session -> current(session, "B").exportSnapshot(id, legacyFields));
                old.inTransaction(session -> legacy(session).importSnapshot(id, compatible));
                assertEquals(Set.of("old", "new"), old.fromTransaction(session -> session.find(LegacyProject.class, id).labels));

                old.inTransaction(session -> issue(legacy(session), id, "labels", "remove", "{\"element\":\"old\"}"));
                var later = old.fromTransaction(session -> legacy(session).exportSnapshot(id));
                upgraded.inTransaction(session -> current(session, "B").importSnapshot(id, later, legacyFields));
                var state = upgraded.fromTransaction(session -> session.find(Project.class, id).view());
                assertEquals(Set.of("new"), state.labels());
                assertEquals("new description", state.description());
            }
            oldDatabase.migrate();
            try (var upgradedOld = open(oldDatabase, oldUrl, Project.class);
                 var upgraded = open(newDatabase, newUrl, Project.class)) {
                var snapshot = upgraded.fromTransaction(session -> current(session, "B").exportSnapshot(id));
                upgradedOld.inTransaction(session -> current(session, "A").importSnapshot(id, snapshot));
                var state = upgradedOld.fromTransaction(session -> session.find(Project.class, id).view());
                assertEquals(Set.of("new"), state.labels());
                assertEquals("new description", state.description());
            }
        } finally {
            oldDatabase.clean();
            newDatabase.clean();
        }
    }

    private static void issue(HibernateAnnotatedCrdt<?> adapter, UUID id, String field, String action, String json) {
        adapter.command(id, UUID.randomUUID(), field, action, json);
    }

    private static Flyway migrate(String url, String target) {
        var schema = "snapshot_compat_" + UUID.randomUUID().toString().replace("-", "");
        var builder = Flyway.configure().dataSource(url, "replicanto", "replicanto_local")
                .schemas(schema).locations("classpath:db/migration", "classpath:db/project").cleanDisabled(false);
        var migration = builder.target(target).load();
        migration.migrate();
        return builder.target("latest").load();
    }

    private static SessionFactory open(Flyway db, String url, Class<?> entity) {
        var registry = new StandardServiceRegistryBuilder()
                .applySetting("jakarta.persistence.jdbc.url", url)
                .applySetting("jakarta.persistence.jdbc.user", "replicanto")
                .applySetting("jakarta.persistence.jdbc.password", "replicanto_local")
                .applySetting("hibernate.default_schema", db.getConfiguration().getSchemas()[0]).build();
        try {
            return new MetadataSources(registry).addAnnotatedClass(entity).addAnnotatedClass(CrdtState.class)
                    .addAnnotatedClassName("io.github.radonious.replicanto.postgres.AppliedOperation")
                    .buildMetadata().buildSessionFactory();
        } catch (RuntimeException failure) {
            StandardServiceRegistryBuilder.destroy(registry);
            throw failure;
        }
    }

    private static HibernateAnnotatedCrdt<LegacyProject> legacy(Session session) {
        return adapter(session, "A", LegacyProject.class, LegacyProject::new, entity -> entity.labels,
                (entity, value) -> entity.labels = value);
    }

    private static HibernateAnnotatedCrdt<Project> current(Session session, String replicaId) {
        return adapter(session, replicaId, Project.class, Project::new, Project::labels, Project::replaceLabels);
    }

    private static <T> HibernateAnnotatedCrdt<T> adapter(Session session, String replicaId, Class<T> type,
                                                        BiFunction<UUID, String, T> construct,
                                                        Function<T, Set<String>> read,
                                                        BiConsumer<T, Set<String>> write) {
        var meta = session.getMetamodel();
        var mapping = JpaReplicatedEntity.fromAnnotations(meta, type, entity -> "{}", construct);
        var labels = JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", read, write);
        return new HibernateAnnotatedCrdt<>(session, replicaId, mapping, List.of(labels));
    }

    @Entity
    @Table(name = "project")
    @ReplicatedEntity(type = "project", table = "project", primaryKeyConstraint = "project_pkey")
    static class LegacyProject {
        @Id UUID id;
        String name;
        @Column(nullable = false)
        @JdbcTypeCode(SqlTypes.JSON)
        @ReplicatedOrSet(id = "labels")
        Set<String> labels = new LinkedHashSet<>();

        protected LegacyProject() {}

        LegacyProject(UUID id, String name) {
            this.id = id;
            this.name = name;
        }
    }
}
