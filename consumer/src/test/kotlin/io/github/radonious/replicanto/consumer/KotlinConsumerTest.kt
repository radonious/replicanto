package io.github.radonious.replicanto.consumer

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetAddition
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.OrSetTag
import kotlin.test.Test
import kotlin.test.assertEquals

class KotlinConsumerTest {
    @Test
    fun runsQuickStart() {
        main()
    }

    @Test
    fun restoresCounterFromPreviouslySavedVersionOne() {
        val saved = checkNotNull(javaClass.getResource("/orset-v1-removed-a1.json")).readText()
        val json = OrSetSnapshotJson.forStrings()
        val a = OrSet<String>("A")
        a.merge(json.decode(saved))
        assertEquals(emptySet(), a.read())

        a.add("I99")
        val written = json.encode(a.snapshot())
        a.merge(json.decode(saved))
        assertEquals(setOf("I99"), a.read())
        assertEquals(setOf(OrSetTag("A", 1)), a.snapshot().removedTags)
        assertEquals(
            setOf(OrSetAddition("I42", OrSetTag("A", 1)), OrSetAddition("I99", OrSetTag("A", 2))),
            json.decode(written).additions,
        )
    }
}
