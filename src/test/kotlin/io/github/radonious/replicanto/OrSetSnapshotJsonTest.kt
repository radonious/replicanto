package io.github.radonious.replicanto

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OrSetSnapshotJsonTest {
    private val codec = OrSetSnapshotJson(String.serializer())

    @Test
    fun versionOneStoresAdditionsAndRemovalTags() {
        val payload = """
            {
              "version": 1,
              "additions": [
                {"element":"I42","tag":{"replicaId":"A","counter":1}},
                {"element":"I42","tag":{"replicaId":"B","counter":1}}
              ],
              "removedTags": [{"replicaId":"A","counter":1}]
            }
        """.trimIndent()
        val expected = OrSetSnapshot(
            additions = setOf(OrSetAddition("I42", OrSetTag("A", 1)), OrSetAddition("I42", OrSetTag("B", 1))),
            removedTags = setOf(OrSetTag("A", 1)),
        )

        assertEquals(expected, codec.decode(payload))
        val fixture = Json.parseToJsonElement(payload).jsonObject
        val encoded = Json.parseToJsonElement(codec.encode(expected)).jsonObject
        assertEquals(fixture.keys, encoded.keys)
        assertEquals(fixture["version"], encoded["version"])
        for (field in listOf("additions", "removedTags")) {
            assertEquals(fixture.getValue(field).jsonArray.toSet(), encoded.getValue(field).jsonArray.toSet())
        }
    }

    @Test
    fun emptySnapshotRoundTrips() {
        val snapshot = OrSet<String>("A").snapshot()

        assertEquals(snapshot, codec.decode(codec.encode(snapshot)))
    }

    @Test
    fun counterRoundTripsWithoutLosingPrecision() {
        val tag = OrSetTag("A", Long.MAX_VALUE)
        val snapshot = OrSetSnapshot(setOf(OrSetAddition("I42", tag)), setOf(tag))

        assertEquals(snapshot, codec.decode(codec.encode(snapshot)))
    }

    @Test
    fun bothTagPositionsRequirePositiveJsonLongs() {
        fun payload(additionCounter: String, removalCounter: String) = """
            {
              "version": 1,
              "additions": [{"element":"I42","tag":{"replicaId":"A","counter":$additionCounter}}],
              "removedTags": [{"replicaId":"A","counter":$removalCounter}]
            }
        """.trimIndent()

        for (counter in listOf("\"1\"", "0", "-1", "1.0", "1e0", "true", "null", "01", "+1", "9223372036854775808")) {
            assertFailsWith<SerializationException>("additions: $counter") { codec.decode(payload(counter, "1")) }
            assertFailsWith<SerializationException>("removedTags: $counter") { codec.decode(payload("1", counter)) }
        }
    }

    @Test
    fun restoredRemovalTagsSuppressOldSnapshot() {
        val original = OrSet<String>("A")
        original.add("I42")
        val oldPayload = codec.encode(original.snapshot())
        original.remove("I42")
        val deleted = original.snapshot()

        val restored = OrSet<String>("A")
        restored.merge(codec.decode(codec.encode(deleted)))
        restored.merge(codec.decode(oldPayload))

        assertTrue(restored.read().isEmpty())
        assertEquals(deleted, restored.snapshot())
        restored.add("I42")
        assertEquals(setOf("I42"), restored.read())
        assertContains(restored.snapshot().additions, OrSetAddition("I42", OrSetTag("A", 2)))
    }

    @Test
    fun unsupportedVersionIsRejectedBeforeReadingItsState() {
        val error = assertFailsWith<SerializationException> { codec.decode("""{"version":2}""") }

        assertContains(error.message.orEmpty(), "Unsupported OR-Set snapshot version: 2")
    }

    @Test
    fun versionAndBothStateComponentsAreRequired() {
        assertFailsWith<SerializationException> { codec.decode("""{"additions":[],"removedTags":[]}""") }
        assertFailsWith<SerializationException> { codec.decode("""{"version":"1","additions":[],"removedTags":[]}""") }
        assertFailsWith<SerializationException> { codec.decode("""{"version":1,"additions":[]}""") }
        assertFailsWith<SerializationException> { codec.decode("""{"version":1,"removedTags":[]}""") }
    }

    @Test
    fun removalTagMustReferToAnAddition() {
        val invalid = OrSetSnapshot<String>(emptySet(), setOf(OrSetTag("A", 1)))
        val payload = """{"version":1,"additions":[],"removedTags":[{"replicaId":"A","counter":1}]}"""

        assertFailsWith<IllegalArgumentException> { codec.encode(invalid) }
        assertFailsWith<IllegalArgumentException> { codec.decode(payload) }
    }
}
