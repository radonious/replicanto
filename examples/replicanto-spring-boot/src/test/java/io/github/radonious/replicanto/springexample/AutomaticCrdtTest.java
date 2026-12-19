package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.AutomaticCrdt;
import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.CrdtKind;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateAnnotatedCrdt;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedCrdt;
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
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.type.SqlTypes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutomaticCrdtTest {
    private static final String JDBC_URL = System.getenv()
            .getOrDefault("REPLICANTO_JDBC_A_URL", "jdbc:postgresql://127.0.0.1:55433/replicanto");
    private static final Set<String> FIELDS = Set.of("labels", "balance", "visits", "contributors", "status", "description");
    private static Flyway migration;
    private static Flyway peerMigration;
    private static SessionFactory factory;
    private static SessionFactory peer;

    @BeforeAll
    static void start() {
        migration = migrate();
        peerMigration = migrate();
        factory = open(migration, "A");
        peer = open(peerMigration, "B");
    }

    @AfterAll
    static void stop() {
        if (factory != null) factory.close();
        if (peer != null) peer.close();
        if (migration != null) migration.clean();
        if (peerMigration != null) peerMigration.clean();
    }

    @Test
    void persistsAndEditsAllSixTypesThroughOrdinaryFields() {
        var id = insert();
        factory.inTransaction(session -> {
            var stored = snapshots(session, id);
            assertEquals(FIELDS, stored.keySet());
            var project = session.find(Entry.class, id);
            assertInitial(project);
            project.labels.add("local");
            project.labels.remove("initial");
            project.balance -= 3;
            project.visits += 5;
            project.contributors.add("local");
            project.status = "ready";
            project.description = "1🎉2";
            session.flush();
            var edited = snapshots(session, id);
            assertEquals(FIELDS, edited.keySet());
            assertTrue(FIELDS.stream().allMatch(field -> !stored.get(field).equals(edited.get(field))));
            session.flush();
            assertEquals(edited, snapshots(session, id));
        });
        factory.inTransaction(session -> {
            var project = session.find(Entry.class, id);
            assertEquals(Set.of("local"), project.labels);
            assertEquals(7, project.balance);
            assertEquals(8, project.visits);
            assertEquals(Set.of("initial", "local"), project.contributors);
            assertEquals("ready", project.status);
            assertEquals("1🎉2", project.description);
        });
    }

    @Test
    void concurrentSessionsPreserveChangesRelativeToLoadedValues() {
        var id = insert();
        try (var stale = factory.openSession()) {
            var tx = stale.beginTransaction();
            var older = stale.find(Entry.class, id);
            factory.inTransaction(session -> {
                var newer = session.find(Entry.class, id);
                newer.balance += 7;
                newer.visits += 4;
                newer.labels.add("remote");
                newer.contributors.add("remote");
                newer.description = "A😀B✨";
                newer.status = "approved";
                newer.name = "concurrent";
            });
            older.balance -= 2;
            older.visits += 5;
            older.labels.add("local");
            older.contributors.add("local");
            older.description = "👋A😀B";
            stale.flush();
            stale.flush();
            tx.commit();
        }
        factory.inTransaction(session -> {
            var project = session.find(Entry.class, id);
            assertEquals(15, project.balance);
            assertEquals(12, project.visits);
            assertEquals(Set.of("initial", "remote", "local"), project.labels);
            assertEquals(Set.of("initial", "remote", "local"), project.contributors);
            assertEquals("👋A😀B✨", project.description);
            assertEquals("approved", project.status);
            assertEquals("concurrent", project.name);
        });
    }

    @Test
    void rejectsUnsupportedGrowOnlyAndRegisterEditsAndRestoresAfterRollback() {
        var id = insert();
        var before = factory.fromTransaction(session -> snapshots(session, id));
        rejectEdit(id, project -> project.visits--);
        rejectEdit(id, project -> project.contributors.remove("initial"));
        rejectEdit(id, project -> project.status = null);
        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            var project = session.find(Entry.class, id);
            project.balance = -7;
            project.visits += 3;
            project.contributors.add("rollback");
            project.labels.clear();
            project.status = "rollback";
            project.description = "discard";
            session.flush();
            tx.rollback();
        }
        factory.inTransaction(session -> {
            assertEquals(before, snapshots(session, id));
            assertInitial(session.find(Entry.class, id));
        });
        var rolledBack = UUID.randomUUID();
        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            session.persist(initial(rolledBack));
            session.flush();
            tx.rollback();
        }
        factory.inTransaction(session -> assertTrue(snapshots(session, rolledBack).isEmpty()));
    }

    @Test
    void initializesExistingFieldsExactlyOnce() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> session.doWork(connection -> {
            var sql = "insert into " + schema(migration) + ".project"
                    + "(id,name,labels,balance,visits,contributors,status,description)"
                    + " values (?, 'initial', '[\"initial\"]', 10, 3, '[\"initial\"]', 'draft', 'A😀B')";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setObject(1, id);
                statement.executeUpdate();
            }
        }));
        try (var session = factory.openSession()) {
            assertThrows(IllegalStateException.class, () -> AutomaticCrdt.initializeExisting(session, Entry.class, id, "visits"));
            var tx = session.beginTransaction();
            for (var field : FIELDS) {
                assertTrue(AutomaticCrdt.initializeExisting(session, Entry.class, id, field));
            }
            tx.rollback();
        }
        factory.inTransaction(session -> {
            assertTrue(snapshots(session, id).isEmpty());
            for (var field : FIELDS) {
                assertTrue(AutomaticCrdt.initializeExisting(session, Entry.class, id, field));
            }
        });
        var initialized = factory.fromTransaction(session -> snapshots(session, id));
        factory.inTransaction(session -> {
            for (var field : FIELDS) {
                assertFalse(AutomaticCrdt.initializeExisting(session, Entry.class, id, field));
            }
            assertEquals(initialized, snapshots(session, id));
            assertInitial(session.find(Entry.class, id));
        });
    }

    @Test
    void importsFirstDeliveryWithoutGeneratingLocalOperationsAndMixesExplicitCommandsWithAutomaticChanges() {
        var id = insert();
        var source = factory.fromTransaction(session -> snapshots(session, id));
        var exported = factory.fromTransaction(session -> adapter(session, "A").exportSnapshot(id));
        peer.inTransaction(session -> {
            adapter(session, "B").importSnapshot(id, exported);
            session.flush();
            assertEquals(source, snapshots(session, id));
            adapter(session, "B").importSnapshot(id, exported);
            session.flush();
            assertEquals(source, snapshots(session, id));
            assertInitial(session.find(Entry.class, id));
        });
        var operation = UUID.randomUUID();
        peer.inTransaction(session -> {
            var adapter = adapter(session, "B");
            assertEquals(CommandResult.APPLIED,
                    adapter.command(id, operation, "visits", "increment", "{\"amount\":2}"));
            session.flush();
            var project = session.find(Entry.class, id);
            assertEquals(5, project.visits);
            project.visits += 4;
            project.description = "A😀B peer";
            session.flush();
            session.flush();
            assertEquals(9, project.visits);
            assertEquals(CommandResult.ALREADY_APPLIED,
                    adapter.command(id, operation, "visits", "increment", "{\"amount\":2}"));
        });
        var back = peer.fromTransaction(session -> adapter(session, "B").exportSnapshot(id));
        factory.inTransaction(session -> adapter(session, "A").importSnapshot(id, back));
        factory.inTransaction(session -> {
            assertEquals(9, session.find(Entry.class, id).visits);
            assertEquals("A😀B peer", session.find(Entry.class, id).description);
        });
        var peerSnapshots = peer.fromTransaction(session -> snapshots(session, id));
        var localSnapshots = factory.fromTransaction(session -> snapshots(session, id));
        assertEquals(peerSnapshots, localSnapshots);
    }

    private static void rejectEdit(UUID id, Consumer<Entry> edit) {
        try (var session = factory.openSession()) {
            var tx = session.beginTransaction();
            edit.accept(session.find(Entry.class, id));
            var exception = assertThrows(RuntimeException.class, session::flush);
            Throwable cause = exception;
            while (cause.getCause() != null) cause = cause.getCause();
            assertInstanceOf(IllegalArgumentException.class, cause);
            tx.rollback();
        }
    }

    private static UUID insert() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            session.persist(initial(id));
            session.flush();
            session.flush();
        });
        return id;
    }

    private static Entry initial(UUID id) {
        var project = new Entry(id, "initial");
        project.labels.add("initial");
        project.balance = 10;
        project.visits = 3;
        project.contributors.add("initial");
        project.status = "draft";
        project.description = "A😀B";
        return project;
    }

    private static void assertInitial(Entry project) {
        assertEquals(Set.of("initial"), project.labels);
        assertEquals(10, project.balance);
        assertEquals(3, project.visits);
        assertEquals(Set.of("initial"), project.contributors);
        assertEquals("draft", project.status);
        assertEquals("A😀B", project.description);
    }

    private static Map<String, String> snapshots(Session session, UUID id) {
        var schema = session.getSessionFactory().getProperties().get("hibernate.default_schema");
        var rows = session.createNativeQuery("select field_id, cast(snapshot as text) from " + schema
                        + ".replicanto_crdt_state where entity_id = :id", Object[].class)
                .setParameter("id", id).getResultList();
        var result = new LinkedHashMap<String, String>();
        for (var row : rows) result.put((String) row[0], (String) row[1]);
        return result;
    }

    private static HibernateAnnotatedCrdt<Entry> adapter(Session session, String replica) {
        var meta = session.getMetamodel();
        var mapping = JpaReplicatedEntity.fromAnnotations(meta, Entry.class, project -> "{}",
                (id, creation) -> new Entry(id, "initial"));
        var labels = JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", project -> Set.copyOf(project.labels),
                (project, values) -> project.labels = new LinkedHashSet<>(values));
        return new HibernateAnnotatedCrdt<>(session, replica, mapping, List.of(labels));
    }

    private static Flyway migrate() {
        var schema = "auto_crdt_" + UUID.randomUUID().toString().replace("-", "");
        var flyway = Flyway.configure().dataSource(JDBC_URL, "replicanto", "replicanto_local")
                .schemas(schema).locations("classpath:db/replicanto", "classpath:db/project").cleanDisabled(false).load();
        flyway.migrate();
        return flyway;
    }

    private static String schema(Flyway db) {
        return db.getConfiguration().getSchemas()[0];
    }

    private static SessionFactory open(Flyway db, String replica) {
        var bootstrap = new BootstrapServiceRegistryBuilder().applyIntegrator(new AutomaticCrdt(replica)).build();
        var registry = new StandardServiceRegistryBuilder(bootstrap)
                .applySetting("jakarta.persistence.jdbc.url", JDBC_URL)
                .applySetting("jakarta.persistence.jdbc.user", "replicanto")
                .applySetting("jakarta.persistence.jdbc.password", "replicanto_local")
                .applySetting("hibernate.jdbc.batch_size", 20)
                .applySetting("hibernate.default_schema", schema(db)).build();
        try {
            return new MetadataSources(registry).addAnnotatedClass(Entry.class).addAnnotatedClass(CrdtState.class)
                    .addAnnotatedClassName("io.github.radonious.replicanto.postgres.AppliedOperation")
                    .buildMetadata().buildSessionFactory();
        } catch (RuntimeException failure) {
            StandardServiceRegistryBuilder.destroy(registry);
            throw failure;
        }
    }

    @Entity
    @Table(name = "project")
    @ReplicatedEntity(type = "project", table = "project", primaryKeyConstraint = "project_pkey")
    static class Entry {
        @Id UUID id;
        @Column(nullable = false) String name;
        @Column(nullable = false)
        @JdbcTypeCode(SqlTypes.JSON)
        @ReplicatedOrSet(id = "labels") Set<String> labels = new LinkedHashSet<>();
        @ReplicatedCrdt(id = "balance", kind = CrdtKind.PN_COUNTER) long balance;
        @ReplicatedCrdt(id = "visits", kind = CrdtKind.G_COUNTER) long visits;
        @Column(nullable = false)
        @JdbcTypeCode(SqlTypes.JSON)
        @ReplicatedCrdt(id = "contributors", kind = CrdtKind.G_SET) Set<String> contributors = new LinkedHashSet<>();
        @ReplicatedCrdt(id = "status", kind = CrdtKind.LWW_REGISTER) String status;
        @Column(nullable = false)
        @ReplicatedCrdt(id = "description", kind = CrdtKind.REPLICATED_TEXT) String description = "";

        protected Entry() {}

        Entry(UUID id, String name) {
            this.id = id;
            this.name = name;
        }
    }
}
