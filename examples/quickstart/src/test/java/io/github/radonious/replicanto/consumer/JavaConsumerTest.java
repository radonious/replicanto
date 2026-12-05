package io.github.radonious.replicanto.consumer;

import io.github.radonious.replicanto.CrdtSnapshotJson;
import io.github.radonious.replicanto.GCounter;
import io.github.radonious.replicanto.GSet;
import io.github.radonious.replicanto.LwwRegister;
import io.github.radonious.replicanto.PnCounter;
import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetAddition;
import io.github.radonious.replicanto.OrSetSnapshot;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import io.github.radonious.replicanto.OrSetTag;
import io.github.radonious.replicanto.ReplicatedText;
import kotlinx.serialization.KSerializer;
import kotlinx.serialization.descriptors.PrimitiveKind;
import kotlinx.serialization.descriptors.SerialDescriptor;
import kotlinx.serialization.descriptors.SerialDescriptorsKt;
import kotlinx.serialization.encoding.Decoder;
import kotlinx.serialization.encoding.Encoder;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JavaConsumerTest {
    @Test
    void runsQuickStart() {
        QuickStartJava.main(new String[0]);
    }

    @Test
    void mergesIndependentCounterIncrements() {
        var json = CrdtSnapshotJson.gCounter();
        var first = new GCounter("A");
        var second = new GCounter("B");
        first.increment(2);
        second.increment(3);
        second.merge(json.decode(json.encode(first.snapshot())));
        assertEquals(5L, second.read());
    }

    @Test
    void exchangesGrowOnlySetSnapshots() {
        var codec = CrdtSnapshotJson.gSetForStrings();
        var a = new GSet<String>();
        var b = new GSet<String>();
        a.add("alpha");
        b.add("beta");
        b.merge(codec.decode(codec.encode(a.snapshot())));
        assertEquals(Set.of("alpha", "beta"), b.read());
    }

    @Test
    void exchangesSignedCounterSnapshots() {
        var codec = CrdtSnapshotJson.pnCounter();
        var a = new PnCounter("A");
        var b = new PnCounter("B");
        a.increment(7);
        b.decrement(4);
        var snapshot = codec.decode(codec.encode(a.snapshot()));
        b.merge(snapshot);
        b.merge(snapshot);
        assertEquals(3L, b.read());
    }

    @Test
    void exchangesRegisterSnapshots() {
        var codec = CrdtSnapshotJson.lwwRegisterForStrings();
        var a = new LwwRegister<String>("A");
        var b = new LwwRegister<String>("B");
        a.write("draft");
        b.write("active");
        a.merge(codec.decode(codec.encode(b.snapshot())));
        b.merge(codec.decode(codec.encode(a.snapshot())));
        assertEquals("active", a.read());
        assertEquals("active", b.read());
    }

    @Test
    void exchangesSnapshotsUsingPublicApi() {
        OrSetSnapshotJson<String> json = OrSetSnapshotJson.forStrings();
        OrSet<String> a = new OrSet<>("A");
        OrSet<String> b = new OrSet<>("B");

        a.add("milk");
        String old = json.encode(a.snapshot());
        b.merge(json.decode(old));
        Set<String> visible = b.read();
        assertEquals(Set.of("milk"), visible);

        b.remove("milk");
        a.merge(json.decode(json.encode(b.snapshot())));
        a.merge(json.decode(old));
        b.merge(json.decode(old));
        assertEquals(Set.of(), a.read());
        assertEquals(Set.of(), b.read());

        OrSetSnapshot<String> snapshot = a.snapshot();
        Set<OrSetAddition<String>> additions = snapshot.getAdditions();
        Set<OrSetTag> removed = snapshot.getRemovedTags();
        assertEquals(Set.of(new OrSetAddition<>("milk", new OrSetTag("A", 1))), additions);
        assertEquals(Set.of(new OrSetTag("A", 1)), removed);
        assertEquals(snapshot, b.snapshot());
    }

    @Test
    void exchangesTextSnapshots() {
        var codec = CrdtSnapshotJson.text();
        var a = new ReplicatedText("A");
        var b = new ReplicatedText("B");
        a.insert(0, "A");
        b.merge(codec.decode(codec.encode(a.snapshot())));
        b.insert(1, "B");
        a.merge(codec.decode(codec.encode(b.snapshot())));
        assertEquals("AB", a.read());
        assertEquals(a.snapshot(), b.snapshot());
    }

    @Test
    void exchangesObservedRemoveSetDeltas() {
        var codec = CrdtSnapshotJson.orSetDeltaForStrings();
        var sender = new OrSet<String>("A");
        var receiver = new OrSet<String>("B");
        sender.add("alpha");
        var base = sender.snapshot();
        receiver.merge(base);

        sender.remove("alpha");
        var delta = codec.decode(codec.encode(sender.deltaSince(base)));
        assertTrue(receiver.mergeDelta(delta));
        assertEquals(Set.of(), receiver.read());
        assertEquals(sender.snapshot(), receiver.snapshot());
    }

    @Test
    void acceptsASerializerWrittenInJavaForAnApplicationType() {
        var serializer = new KSerializer<Label>() {
            @Override
            public SerialDescriptor getDescriptor() {
                return SerialDescriptorsKt.PrimitiveSerialDescriptor("consumer.Label", PrimitiveKind.STRING.INSTANCE);
            }

            @Override
            public Label deserialize(Decoder decoder) {
                return new Label(decoder.decodeString());
            }

            @Override
            public void serialize(Encoder encoder, Label value) {
                encoder.encodeString(value.value());
            }
        };
        var codec = CrdtSnapshotJson.gSet(serializer);
        var sender = new GSet<Label>();
        var receiver = new GSet<Label>();
        sender.add(new Label("custom"));
        receiver.merge(codec.decode(codec.encode(sender.snapshot())));
        assertEquals(Set.of(new Label("custom")), receiver.read());
    }

    private record Label(String value) {}
}
