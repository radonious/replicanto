package io.github.radonious.replicanto.postgres

import com.sun.net.httpserver.HttpServer
import io.github.radonious.replicanto.CrdtSnapshotJson
import io.github.radonious.replicanto.GCounter
import io.github.radonious.replicanto.GSet
import io.github.radonious.replicanto.LwwRegister
import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.OrSetSnapshotJson
import io.github.radonious.replicanto.PnCounter
import io.github.radonious.replicanto.ReplicatedText
import io.github.radonious.replicanto.sync.CrdtSyncCodecs
import io.github.radonious.replicanto.sync.HttpSyncHandler
import io.github.radonious.replicanto.sync.HttpSyncTransport
import io.github.radonious.replicanto.sync.PeerSync
import io.github.radonious.replicanto.sync.SyncCodec
import io.github.radonious.replicanto.sync.SyncMode
import io.github.radonious.replicanto.sync.SyncObjectId
import io.github.radonious.replicanto.sync.SyncResult
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Persistence
import kotlinx.serialization.builtins.serializer
import org.flywaydb.core.Flyway
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class BuiltInSyncPostgresTest {
    @Test
    fun fullAndDeltaExchangeConvergeForAllBuiltInTypes() {
        val suffix = UUID.randomUUID().toString().replace("-", "")
        val leftDb = StandDatabase("A", "sync_a_$suffix")
        val rightSide = if (System.getenv("REPLICANTO_JDBC_B_URL").isNullOrBlank()) "A" else "B"
        val rightDb = StandDatabase(rightSide, "sync_b_$suffix")
        try {
            initialize(leftDb).use { leftFactory ->
                initialize(rightDb).use { rightFactory ->
                    val cases = cases()
                    val codecs = cases.associate { it.type to it.codec }
                    val left = PeerSync("A", HibernatePeerSyncStore(leftFactory, leftDb.schema), codecs)
                    val right = PeerSync("B", HibernatePeerSyncStore(rightFactory, rightDb.schema), codecs)
                    val catalog = HibernateSyncObjectCatalog(leftFactory, "A", snapshotTypes = codecs.keys, schema = leftDb.schema)
                    assertEquals(emptySet(), catalog.objects().toSet())
                    withHttpNode(left) { leftUrl ->
                        withHttpNode(right) { rightUrl ->
                            HttpClient.newHttpClient().use { client ->
                                val toLeft = HttpSyncTransport(leftUrl, client)
                                val toRight = HttpSyncTransport(rightUrl, client)
                                for (case in cases) {
                                    val results = SyncMode.entries.map { mode ->
                                        val id = SyncObjectId(case.type, mode.name)
                                        left.updateLocal(id) { case.seed }
                                        assertEquals(true, id in catalog.objects())
                                        assertEquals(SyncResult.FULL, left.exchange("B", id, mode, toRight), case.type)
                                        left.updateLocal(id) { case.left }
                                        right.updateLocal(id) { case.right }
                                        assertEquals(
                                            if (mode == SyncMode.FULL) SyncResult.FULL else SyncResult.DELTA,
                                            left.exchange("B", id, mode, toRight),
                                            case.type,
                                        )
                                        assertEquals(SyncResult.FULL, right.exchange("A", id, mode, toLeft), case.type)
                                        val merged = left.readLocal(id)
                                        assertContentEquals(right.readLocal(id), merged, case.type)
                                        merged
                                    }
                                    assertContentEquals(results[0], results[1], case.type)
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            try {
                rightDb.clean()
            } finally {
                leftDb.clean()
            }
        }
    }

    private fun initialize(db: StandDatabase): EntityManagerFactory {
        Flyway.configure().dataSource(db.url, db.user, db.password)
            .schemas(db.schema).locations("classpath:db/replicanto").load().migrate()
        return Persistence.createEntityManagerFactory(
            "replicanto-postgres",
            mapOf(
                "jakarta.persistence.jdbc.url" to db.url,
                "jakarta.persistence.jdbc.user" to db.user,
                "jakarta.persistence.jdbc.password" to db.password,
                "hibernate.default_schema" to db.schema,
            ),
        )
    }

    private fun withHttpNode(sync: PeerSync, action: (URI) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/sync", HttpSyncHandler(sync))
            server.start()
            action(URI.create("http://127.0.0.1:${server.address.port}/sync"))
        } finally {
            server.stop(0)
        }
    }

    private fun cases(): List<Case> {
        val strings = String.serializer()
        val orSet = OrSet<String>("A").apply { add("initial") }
        val gSet = GSet<String>().apply { add("initial") }
        val gCounter = GCounter("A").apply { increment(2) }
        val pnCounter = PnCounter("A").apply { increment(9) }
        val register = LwwRegister<String>("A").apply { write("initial") }
        val text = ReplicatedText("A").apply { insert(0, "X") }
        return listOf(
            case("or-set", CrdtSyncCodecs.orSet(strings), OrSetSnapshotJson.forStrings()::encode,
                orSet.snapshot(), orSet.apply { remove("initial") }.snapshot(),
                OrSet<String>("B").apply { add("right") }.snapshot()),
            case("g-set", CrdtSyncCodecs.gSet(strings), CrdtSnapshotJson.gSetForStrings()::encode,
                gSet.snapshot(), gSet.apply { add("left") }.snapshot(), GSet<String>().apply { add("right") }.snapshot()),
            case("g-counter", CrdtSyncCodecs.gCounter(), CrdtSnapshotJson.gCounter()::encode,
                gCounter.snapshot(), gCounter.apply { increment(7) }.snapshot(), GCounter("B").apply { increment(3) }.snapshot()),
            case("pn-counter", CrdtSyncCodecs.pnCounter(), CrdtSnapshotJson.pnCounter()::encode,
                pnCounter.snapshot(), pnCounter.apply { decrement(4) }.snapshot(), PnCounter("B").apply { increment(5) }.snapshot()),
            case("register", CrdtSyncCodecs.lwwRegister(strings), CrdtSnapshotJson.lwwRegisterForStrings()::encode,
                register.snapshot(), register.apply { write("left") }.snapshot(), LwwRegister<String>("B").apply { write("right") }.snapshot()),
            case("text", CrdtSyncCodecs.text(), CrdtSnapshotJson.text()::encode,
                text.snapshot(), text.apply { insert(1, "A") }.snapshot(), ReplicatedText("B").apply { insert(0, "B") }.snapshot()),
        )
    }

    private fun <S> case(type: String, codec: SyncCodec, encode: (S) -> String, seed: S, left: S, right: S): Case =
        Case(type, codec, encode(seed).encodeToByteArray(), encode(left).encodeToByteArray(), encode(right).encodeToByteArray())

    private data class Case(val type: String, val codec: SyncCodec, val seed: ByteArray, val left: ByteArray, val right: ByteArray)
}
