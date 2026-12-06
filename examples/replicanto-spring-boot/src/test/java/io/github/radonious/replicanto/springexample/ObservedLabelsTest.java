package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.postgres.AutomaticOrSet;
import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.CrdtState;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.OperationMismatchException;
import kotlin.jvm.internal.StringCompanionObject;
import kotlinx.serialization.KSerializer;
import kotlinx.serialization.builtins.BuiltinSerializersKt;
import kotlinx.serialization.descriptors.SerialDescriptor;
import kotlinx.serialization.encoding.Decoder;
import kotlinx.serialization.encoding.Encoder;
import org.flywaydb.core.Flyway;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.BootstrapServiceRegistryBuilder;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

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
            var before = a.snapshot(id);
            var unrecognized = new OrSet<String>("different-history");
            unrecognized.add("backend");
            var unrelated = new JpaOrSetSnapshot<>("project", id, "labels", "{}", unrecognized.snapshot());
            assertThrows(IllegalArgumentException.class,
                    () -> a.apply((adapter, field) -> adapter.setLabels(field, id, operation, unrelated, target)));
            assertEquals(before, a.snapshot(id));
            a.rollback((adapter, field) -> adapter.setLabels(field, id, operation, form, target));
            assertEquals(before, a.snapshot(id));
            assertEquals(CommandResult.APPLIED,
                    a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, target)));
            var result = a.snapshot(id);
            a.receive(form);
            assertEquals(CommandResult.ALREADY_APPLIED,
                    a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, target)));
            assertThrows(OperationMismatchException.class,
                    () -> a.apply((adapter, field) -> adapter.setLabels(field, id, operation, form, Set.of())));
            var otherId = UUID.randomUUID();
            a.apply((adapter, field) -> adapter.create(field, otherId, UUID.randomUUID(), "{}", "urgent"));
            a.apply((adapter, field) -> adapter.add(field, otherId, UUID.randomUUID(), "obsolete"));
            var otherBefore = a.snapshot(otherId);
            assertThrowsExactly(IllegalArgumentException.class,
                    () -> a.apply((adapter, field) -> adapter.setLabels(field, otherId, UUID.randomUUID(), form, target)));
            assertEquals(otherBefore, a.snapshot(otherId));
            assertEquals(result, a.snapshot(id));
            b.receive(result);
            assertEquals(result, b.snapshot(id));
            assertEquals(Set.of("urgent", "backend", "peer"),
                    a.apply((adapter, field) -> adapter.read(field, id)));
            assertEquals(result.getState(), b.snapshot(id).getState());
        }
    }

    @Test
    void retriesWhenACompatibleSerializerChangesObjectKeyOrder() {
        var id = UUID.randomUUID();
        var operation = UUID.randomUUID();
        var firstCodec = objectSerializer(false);
        var secondCodec = objectSerializer(true);
        var desired = Set.of("backend");
        try (var a = Node.open("A", 55433, false)) {
            a.apply(firstCodec, (adapter, field) -> adapter.create(field, id, UUID.randomUUID(), "{}", "urgent"));
            var form = a.apply(firstCodec, (adapter, field) -> adapter.exportSnapshot(field, id));
            assertNotEquals(new OrSetSnapshotJson<>(firstCodec).encode(form.getState()),
                    new OrSetSnapshotJson<>(secondCodec).encode(form.getState()));
            assertEquals(CommandResult.APPLIED,
                    a.apply(firstCodec, (adapter, field) -> adapter.setLabels(field, id, operation, form, desired)));
            assertEquals(CommandResult.ALREADY_APPLIED,
                    a.apply(secondCodec, (adapter, field) -> adapter.setLabels(field, id, operation, form, desired)));
            assertEquals(desired, a.apply(secondCodec, (adapter, field) -> adapter.read(field, id)));
        }
    }

    private static KSerializer<String> objectSerializer(boolean reverse) {
        var strings = BuiltinSerializersKt.serializer(StringCompanionObject.INSTANCE);
        var objectCodec = BuiltinSerializersKt.MapSerializer(strings, strings);
        return new KSerializer<>() {
            @Override
            public SerialDescriptor getDescriptor() {
                return objectCodec.getDescriptor();
            }

            @Override
            public String deserialize(Decoder decoder) {
                return objectCodec.deserialize(decoder).get("value");
            }

            @Override
            public void serialize(Encoder encoder, String value) {
                var fields = new LinkedHashMap<String, String>();
                if (reverse) fields.put("type", "label");
                fields.put("value", value);
                if (!reverse) fields.put("type", "label");
                objectCodec.serialize(encoder, fields);
            }
        };
    }

    private record Node(String replica, Flyway migrations, SessionFactory factory) implements AutoCloseable {
        static Node open(String replica, int port) {
            return open(replica, port, true);
        }

        static Node open(String replica, int port, boolean automatic) {
            var url = System.getenv().getOrDefault("REPLICANTO_JDBC_" + replica + "_URL",
                    "jdbc:postgresql://127.0.0.1:" + port + "/replicanto");
            var schema = "observed_" + UUID.randomUUID().toString().replace("-", "");
            var migration = Flyway.configure().dataSource(url, "replicanto", "replicanto_local")
                    .schemas(schema).locations("classpath:db/migration", "classpath:db/project").cleanDisabled(false).load();
            migration.migrate();
            var bootstrap = new BootstrapServiceRegistryBuilder();
            if (automatic) bootstrap.applyIntegrator(new AutomaticOrSet(replica));
            var registry = new StandardServiceRegistryBuilder(bootstrap.build())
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
            return factory.fromTransaction(session -> withAdapter(session, work));
        }

        <R> R apply(KSerializer<String> codec,
                    BiFunction<HibernateOrSetAdapter, JpaOrSetField<Project, String>, R> work) {
            return factory.fromTransaction(session -> withAdapter(session, labels(session, codec), work));
        }

        void rollback(BiFunction<HibernateOrSetAdapter, JpaOrSetField<Project, String>, CommandResult> work) {
            try (var session = factory.openSession()) {
                var transaction = session.beginTransaction();
                try {
                    assertEquals(CommandResult.APPLIED, withAdapter(session, work));
                    session.flush();
                } finally {
                    transaction.rollback();
                }
            }
        }

        private <R> R withAdapter(Session session,
                                  BiFunction<HibernateOrSetAdapter, JpaOrSetField<Project, String>, R> work) {
            return withAdapter(session, labels(session, null), work);
        }

        private <R> R withAdapter(Session session, JpaOrSetField<Project, String> field,
                                  BiFunction<HibernateOrSetAdapter, JpaOrSetField<Project, String>, R> work) {
            var adapter = new HibernateOrSetAdapter(session, replica, new JpaOrSetRegistry(session.getMetamodel(), field));
            return work.apply(adapter, field);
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

        private static JpaOrSetField<Project, String> labels(Session session, KSerializer<String> codec) {
            var meta = session.getMetamodel();
            var mapping = JpaReplicatedEntity.fromAnnotations(meta, Project.class, entity -> "{}",
                    (id, creation) -> new Project(id, "Проект"));
            if (codec == null) return JpaOrSetField.fromAnnotatedStrings(meta, mapping, "labels", Project::labels, Project::replaceLabels);
            return new JpaOrSetField<>(mapping, "labels", codec, Project::labels, Project::replaceLabels);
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
