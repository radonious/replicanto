package io.github.radonious.replicanto.consumer

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson

fun main() {
    val a = OrSet<String>("A")
    val b = OrSet<String>("B")
    val json = OrSetSnapshotJson.forStrings()

    a.add("milk")
    b.merge(json.decode(json.encode(a.snapshot())))

    a.remove("milk")
    b.add("apples")

    val fromA = json.encode(a.snapshot())
    val fromB = json.encode(b.snapshot())
    a.merge(json.decode(fromB))
    b.merge(json.decode(fromA))

    check(a.read() == setOf("apples"))
    check(b.read() == a.read())
    println(a.read()) // [apples]
}
