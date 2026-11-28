package io.github.radonious.replicanto.consumer

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")
    val json = OrSetSnapshotJson.forStrings()

    a.add("I42")
    val first = json.encode(a.snapshot())
    b.merge(json.decode(first))

    a.remove("I42")
    b.add("I42")
    a.merge(json.decode(json.encode(b.snapshot())))
    b.merge(json.decode(json.encode(a.snapshot())))
    check(a.read() == setOf("I42"))
    check(b.read() == a.read())

    a.remove("I42")
    b.merge(json.decode(json.encode(a.snapshot())))
    b.merge(json.decode(first))
    check(a.read().isEmpty() && b.read().isEmpty())
}
