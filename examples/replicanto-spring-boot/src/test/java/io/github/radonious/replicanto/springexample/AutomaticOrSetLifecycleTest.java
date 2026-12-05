package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.postgres.AutomaticOrSet;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedOrSet;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutomaticOrSetLifecycleTest {
    private static final String JDBC_URL = System.getenv()
            .getOrDefault("REPLICANTO_JDBC_A_URL", "jdbc:postgresql://127.0.0.1:55433/replicanto");
    private static final String PEER_URL = System.getenv()
            .getOrDefault("REPLICANTO_JDBC_B_URL", "jdbc:postgresql://127.0.0.1:55434/replicanto");
    private static SessionFactory factory;
    private static Flyway flyway;
    private static String schema;

    @BeforeAll
    static void start() throws SQLException {
        schema = "auto_lifecycle_" + UUID.randomUUID().toString().replace("-", "");
        flyway = migration(schema);
        flyway.migrate();
        createTable(schema, "review_ticket", "id", "labels");
        factory = openFactory(schema, false);
    }

    private static Flyway migration(String schema) {
        return migration(JDBC_URL, schema);
    }

    private static Flyway migration(String url, String schema) {
        return Flyway.configure().dataSource(url, "replicanto", "replicanto_local")
                .schemas(schema).locations("classpath:db/replicanto").cleanDisabled(false).load();
    }

    private static void createTable(String schemaSql, String table, String key, String labels) throws SQLException {
        createTable(JDBC_URL, schemaSql, table, key, labels);
    }

    private static void createTable(String url, String schemaSql, String table, String key, String labels) throws SQLException {
        var target = schemaSql + "." + table;
        // Миграция читает id из записи триггера независимо от имени ключа в Hibernate.
        var triggerKey = key.equals("id") ? "" : ", id uuid generated always as (" + key + ") stored";
        try (var db = DriverManager.getConnection(url, "replicanto", "replicanto_local"); var sql = db.createStatement()) {
            sql.execute("create table " + target + " (" + key + " uuid primary key, name text, status text, "
                    + labels + " jsonb not null" + triggerKey + ")");
            sql.execute("create trigger review_ticket_identity after insert or delete or update of " + key + " on "
                    + target + " for each row execute function " + schemaSql + ".replicanto_register_entity('review-ticket')");
        }
    }

    private static SessionFactory openFactory(String schema, boolean quoteIdentifiers) {
        return openFactory(JDBC_URL, schema, "A", quoteIdentifiers);
    }

    private static SessionFactory openFactory(String url, String schema, String replicaId, boolean quoteIdentifiers) {
        var registry = new StandardServiceRegistryBuilder(
                new BootstrapServiceRegistryBuilder().applyIntegrator(new AutomaticOrSet(replicaId)).build())
                .applySetting("jakarta.persistence.jdbc.url", url)
                .applySetting("jakarta.persistence.jdbc.user", "replicanto")
                .applySetting("jakarta.persistence.jdbc.password", "replicanto_local")
                .applySetting("hibernate.jdbc.batch_size", 20)
                .applySetting("hibernate.globally_quoted_identifiers", quoteIdentifiers)
                .applySetting("hibernate.default_schema", schema).build();
        try {
            return new MetadataSources(registry).addAnnotatedClass(Ticket.class).addAnnotatedClass(CrdtState.class)
                    .addAnnotatedClassName("io.github.radonious.replicanto.postgres.AppliedOperation")
                    .buildMetadata().buildSessionFactory();
        } catch (RuntimeException failure) {
            StandardServiceRegistryBuilder.destroy(registry);
            throw failure;
        }
    }

    @AfterAll
    static void stop() {
        if (factory != null) factory.close();
        if (flyway != null) flyway.clean();
    }

    @Test
    void initializesExistingRowsAndRollsBackRegistrationTogetherWithSnapshot() throws SQLException {
        var existing = UUID.randomUUID();
        var empty = UUID.randomUUID();
        try (var db = DriverManager.getConnection(JDBC_URL, "replicanto", "replicanto_local")) {
            db.setAutoCommit(false);
            try (var sql = db.createStatement()) {
                sql.execute("alter table " + schema + ".review_ticket disable trigger review_ticket_identity");
                sql.execute("insert into " + schema + ".review_ticket(id, labels) values ('" + existing
                        + "', '[\"urgent\"]'), ('" + empty + "', '[]')");
                sql.execute("alter table " + schema + ".review_ticket enable trigger review_ticket_identity");
            }
            db.commit();
        }

        try (var session = factory.openSession()) {
            assertThrows(IllegalStateException.class,
                    () -> AutomaticOrSet.initializeExisting(session, Ticket.class, existing, "labels"));
            var transaction = session.beginTransaction();
            assertTrue(AutomaticOrSet.initializeExisting(session, Ticket.class, existing, "labels"));
            transaction.rollback();
        }

        factory.inTransaction(session -> {
            for (var table : Set.of("replicanto_entity", "replicanto_crdt_state")) {
                assertEquals(0L, session.createNativeQuery("select count(*) from " + schema + "." + table
                                + " where entity_id = :id", Long.class).setParameter("id", existing).getSingleResult());
            }
            assertTrue(AutomaticOrSet.initializeExisting(session, Ticket.class, existing, "labels"));
            assertTrue(AutomaticOrSet.initializeExisting(session, Ticket.class, empty, "labels"));
        });
        String original = snapshot(existing);
        factory.inTransaction(session ->
                assertFalse(AutomaticOrSet.initializeExisting(session, Ticket.class, existing, "labels")));
        assertEquals(original, snapshot(existing));
        assertStored(existing, Set.of("urgent"));
        assertStored(empty, Set.of());

        var peerSchema = "auto_peer_" + UUID.randomUUID().toString().replace("-", "");
        var peerMigration = migration(PEER_URL, peerSchema);
        peerMigration.migrate();
        try {
            createTable(PEER_URL, peerSchema, "review_ticket", "id", "labels");
            try (var peer = openFactory(PEER_URL, peerSchema, "B", false)) {
                var bootstrap = exportLabels(factory, "A", existing);
                importLabels(peer, "B", bootstrap);
                peer.inTransaction(session -> session.find(Ticket.class, existing).labels.add("backend"));
                factory.inTransaction(session -> session.find(Ticket.class, existing).labels.remove("urgent"));
                var fromA = exportLabels(factory, "A", existing);
                importLabels(factory, "A", exportLabels(peer, "B", existing));
                importLabels(peer, "B", fromA);
                assertStored(existing, Set.of("backend"));
                assertStored(peer, peerSchema, "review_ticket", "id", "labels", existing, Set.of("backend"));
                assertEquals(exportLabels(factory, "A", existing), exportLabels(peer, "B", existing));
            }
        } finally {
            peerMigration.clean();
        }
    }

    private static JpaOrSetField<Ticket, String> labels(Session session) {
        var meta = session.getMetamodel();
        var mapping = JpaReplicatedEntity.fromAnnotations(meta, Ticket.class, entity -> "{}",
                (uuid, creation) -> new Ticket(uuid));
        return JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", ticket -> ticket.labels,
                (ticket, values) -> ticket.labels = values);
    }

    private static JpaOrSetSnapshot<String> exportLabels(SessionFactory source, String replica, UUID id) {
        return source.fromTransaction(session -> {
            var field = labels(session);
            var adapter = new HibernateOrSetAdapter(session, replica, new JpaOrSetRegistry(session.getMetamodel(), field));
            return adapter.exportSnapshot(field, id);
        });
    }

    private static void importLabels(SessionFactory target, String replica, JpaOrSetSnapshot<String> snapshot) {
        target.inTransaction(session -> {
            var field = labels(session);
            var adapter = new HibernateOrSetAdapter(session, replica, new JpaOrSetRegistry(session.getMetamodel(), field));
            adapter.importSnapshot(field, snapshot);
        });
    }

    private static String snapshot(UUID id) {
        return factory.fromTransaction(session -> session.createNativeQuery(
                "select cast(snapshot as text) from " + schema + ".replicanto_crdt_state where entity_id = :id",
                String.class).setParameter("id", id).getSingleResult());
    }

    @Test
    void labelsAndAnotherDirtyFieldDoNotOverwriteConcurrentStatus() {
        var id = insert("initial");
        try (var first = factory.openSession()) {
            var tx = first.beginTransaction();
            var ticket = first.find(Ticket.class, id);
            factory.inTransaction(second -> second.find(Ticket.class, id).status = "ARCHIVED");
            ticket.labels.add("local");
            ticket.name = "renamed";
            tx.commit();
        }
        factory.inTransaction(session -> {
            var ticket = session.find(Ticket.class, id);
            assertEquals("ARCHIVED", ticket.status);
            assertEquals("renamed", ticket.name);
        });
        assertStored(id, Set.of("initial", "local"));
    }

    @Test
    void rejectsAnotherEntitiesTrackedSet() {
        var left = insert("left");
        var right = insert("right");
        assertThrows(IllegalStateException.class, () -> factory.inTransaction(session -> {
            var first = session.find(Ticket.class, left);
            var second = session.find(Ticket.class, right);
            first.labels = second.labels;
            second.labels.remove("right");
            session.flush();
        }));
        assertStored(left, Set.of("left"));
        assertStored(right, Set.of("right"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsReplacingTheManagedSetBeforeTheFirstFlush(boolean repeatPersist) {
        assertThrows(IllegalStateException.class, () -> factory.inTransaction(session -> {
            var ticket = new Ticket(UUID.randomUUID());
            session.persist(ticket);
            ticket.labels = new LinkedHashSet<>(Set.of("replacement"));
            if (repeatPersist) session.persist(ticket);
            session.flush();
        }));
    }

    @Test
    void usesHibernateSqlNamesForUnquotedUppercaseIdentifiers() {
        var id = insert("initial");
        factory.inTransaction(session -> session.find(Ticket.class, id).labels.add("upper"));
        assertStored(id, Set.of("initial", "upper"));
    }

    @Test
    void usesHibernateDefaultSchemaWithGloballyQuotedIdentifiers() throws SQLException {
        var mixedSchema = "Auto_Quoted_" + UUID.randomUUID().toString().replace("-", "");
        var schemaSql = "\"" + mixedSchema + "\"";
        var quotedMigration = migration(mixedSchema);
        quotedMigration.migrate();
        try {
            createTable(schemaSql, "\"REVIEW_TICKET\"", "\"ID\"", "\"LABELS\"");
            try (var quotedFactory = openFactory(mixedSchema, true)) {
                var id = UUID.randomUUID();
                quotedFactory.inTransaction(session -> session.persist(new Ticket(id)));
                quotedFactory.inTransaction(session -> session.find(Ticket.class, id).labels.add("quoted"));
                assertStored(quotedFactory, schemaSql, "\"REVIEW_TICKET\"", "\"ID\"", "\"LABELS\"", id, Set.of("quoted"));
            }
        } finally {
            quotedMigration.clean();
        }
    }

    @Test
    void keepsPreUpdateChangesInBothRepresentations() {
        var id = insert("initial");
        factory.inTransaction(session -> {
            var ticket = session.find(Ticket.class, id);
            ticket.name = "renamed";
            ticket.updateLabel = true;
        });
        assertStored(id, Set.of("initial", "pre-update"));
    }

    @Test
    void firesPreUpdateForAChangeToLabelsAlone() {
        var id = insert("initial");
        factory.inTransaction(session -> {
            var ticket = session.find(Ticket.class, id);
            ticket.updateLabel = true;
            ticket.labels.add("local");
        });
        assertStored(id, Set.of("initial", "local", "pre-update"));
    }

    @Test
    void acceptsAnInitialSetCreatedByPrePersist() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            var ticket = new Ticket(id);
            ticket.labels = null;
            session.persist(ticket);
            var labels = ticket.labels;
            session.flush();
            assertSame(labels, ticket.labels);
            assertTrue(labels.add("after-flush"));
        });
        assertStored(id, Set.of("pre-persist", "after-flush"));
    }

    @Test
    void keepsPostPersistChangesInBothRepresentations() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            var ticket = new Ticket(id);
            ticket.insertLabel = true;
            session.persist(ticket);
        });
        assertStored(id, Set.of("post-persist"));
    }

    @Test
    void postPersistChangesDoNotTriggerPreUpdateOnTheNextFlush() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            var ticket = new Ticket(id);
            ticket.insertLabel = true;
            ticket.updateLabel = true;
            session.persist(ticket);
            session.flush();
            session.flush();
        });
        assertStored(id, Set.of("post-persist"));
    }

    @Test
    void keepsTheManagedSetReferenceAcrossTheFirstFlush() {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            var ticket = new Ticket(id);
            session.persist(ticket);
            var labels = ticket.labels;
            session.flush();
            assertSame(labels, ticket.labels);
            assertTrue(labels.add("after-flush"));
        });
        assertStored(id, Set.of("after-flush"));
    }

    private static UUID insert(String label) {
        var id = UUID.randomUUID();
        factory.inTransaction(session -> {
            var ticket = new Ticket(id);
            ticket.labels.add(label);
            session.persist(ticket);
        });
        return id;
    }

    private static void assertStored(UUID id, Set<String> expected) {
        assertStored(factory, schema, "review_ticket", "id", "labels", id, expected);
    }

    private static void assertStored(SessionFactory factory, String schema, String table, String key, String labels,
                                     UUID id, Set<String> expected) {
        factory.inTransaction(session -> {
            var row = session.createNativeQuery("select jsonb_array_elements_text(" + labels + ") from " + schema
                    + "." + table + " where " + key + " = :id", String.class).setParameter("id", id).getResultList();
            var persisted = session.createNativeQuery("select cast(snapshot as text) from " + schema
                    + ".replicanto_crdt_state where entity_id = :id", String.class).setParameter("id", id).getSingleResult();
            var restored = new OrSet<String>("read");
            restored.merge(OrSetSnapshotJson.forStrings().decode(persisted));
            assertEquals(expected, restored.read());
            assertEquals(expected, session.find(Ticket.class, id).labels);
            assertEquals(expected, Set.copyOf(row));
        });
    }

    @Entity
    @Table(name = "REVIEW_TICKET")
    @ReplicatedEntity(type = "review-ticket", table = "review_ticket", primaryKeyConstraint = "review_ticket_pkey")
    static class Ticket {
        @Id @Column(name = "ID") UUID id;
        String name = "initial";
        String status;
        @Column(name = "LABELS") @JdbcTypeCode(SqlTypes.JSON) @ReplicatedOrSet(id = "labels")
        Set<String> labels = new LinkedHashSet<>();
        @Transient boolean insertLabel;
        @Transient boolean updateLabel;

        protected Ticket() {}
        Ticket(UUID id) { this.id = id; }

        @PrePersist void beforeInsert() {
            if (labels == null) labels = new LinkedHashSet<>(Set.of("pre-persist"));
        }

        @PostPersist void afterInsert() {
            if (insertLabel) labels.add("post-persist");
        }

        @PreUpdate void beforeUpdate() {
            if (updateLabel) labels.add("pre-update");
        }
    }
}
