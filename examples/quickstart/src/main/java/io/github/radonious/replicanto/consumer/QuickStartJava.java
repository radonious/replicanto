package io.github.radonious.replicanto.consumer;

import io.github.radonious.replicanto.OrSet;
import io.github.radonious.replicanto.OrSetSnapshotJson;
import java.util.Set;

public class QuickStartJava {
    public static void main(String[] args) {
        var a = new OrSet<String>("A");
        var b = new OrSet<String>("B");
        var json = OrSetSnapshotJson.forStrings();

        a.add("milk");
        b.merge(json.decode(json.encode(a.snapshot())));

        a.remove("milk");
        b.add("apples");

        String fromA = json.encode(a.snapshot());
        String fromB = json.encode(b.snapshot());
        a.merge(json.decode(fromB));
        b.merge(json.decode(fromA));

        if (!a.read().equals(Set.of("apples")) || !b.read().equals(a.read())) {
            throw new IllegalStateException("В обоих списках должны остаться только яблоки.");
        }
        System.out.println(a.read()); // [apples]
    }
}
