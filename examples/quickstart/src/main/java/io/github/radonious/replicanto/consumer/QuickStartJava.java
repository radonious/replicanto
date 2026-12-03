package io.github.radonious.replicanto.consumer;

import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import java.util.Set;

public class QuickStartJava {
    public static void main(String[] args) {
        var a = new OrSet<String>("A");
        var b = new OrSet<String>("B");
        var json = OrSetSnapshotJson.forStrings();

        a.add("I42");
        String first = json.encode(a.snapshot());
        b.merge(json.decode(first));

        a.remove("I42");
        b.add("I42");
        a.merge(json.decode(json.encode(b.snapshot())));
        b.merge(json.decode(json.encode(a.snapshot())));
        if (!a.read().equals(Set.of("I42")) || !b.read().equals(a.read())) {
            throw new IllegalStateException("Обе реплики должны сохранить конкурентное добавление.");
        }

        a.remove("I42");
        b.merge(json.decode(json.encode(a.snapshot())));
        b.merge(json.decode(first));
        if (!a.read().isEmpty() || !b.read().isEmpty()) {
            throw new IllegalStateException("Старый снимок не должен восстановить удалённый элемент.");
        }
    }
}
