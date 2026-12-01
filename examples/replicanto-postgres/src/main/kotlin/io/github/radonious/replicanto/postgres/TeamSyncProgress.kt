package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSetSnapshot
import io.github.radonious.replicanto.OrSetSnapshotJson
import jakarta.persistence.EntityManager
import java.net.URI
import java.sql.DriverManager
import java.util.UUID

internal const val SYNC_REVISION_HEADER = "X-Replicanto-Sync-Revision"
internal const val SYNC_BASE_HEADER = "X-Replicanto-Sync-Base"

internal data class VersionedTeam(val snapshot: TeamSnapshot, val revision: Long)
internal data class AcknowledgedTeam(val state: OrSetSnapshot<String>, val revision: Long)

internal class TeamSyncProgress(private val config: ReplicaConfig) {
    private val codec = OrSetSnapshotJson.forStrings()
    private val schema = config.schema

    fun current(id: UUID): VersionedTeam? = connect().use { connection ->
        connection.prepareStatement(
            """
            select t.name, s.snapshot, s.sync_revision from $schema.team t
            join $schema.replicanto_crdt_state s on s.entity_id = t.id
            where t.id = ? and s.entity_type = 'team' and s.field_id = 'active_incidents'
            """.trimIndent(),
        ).use { statement ->
            statement.setObject(1, id)
            statement.executeQuery().use { row ->
                if (!row.next()) null else VersionedTeam(
                    TeamSnapshot(id, row.getString(1), codec.decode(row.getString(2))), row.getLong(3),
                )
            }
        }
    }

    fun acknowledged(peer: URI, id: UUID): AcknowledgedTeam? = connect().use { connection ->
        connection.prepareStatement(
            "select snapshot, revision from $schema.replicanto_sync_ack where peer_url = ? and team_id = ?",
        ).use { statement ->
            statement.setString(1, peer.toString())
            statement.setObject(2, id)
            statement.executeQuery().use { row ->
                if (row.next()) AcknowledgedTeam(codec.decode(row.getString(1)), row.getLong(2)) else null
            }
        }
    }

    fun acknowledge(peer: URI, versioned: VersionedTeam) {
        connect().use { connection ->
            connection.prepareStatement(
                """
                insert into $schema.replicanto_sync_ack as ack (peer_url, team_id, revision, snapshot)
                values (?, ?, ?, cast(? as jsonb))
                on conflict (peer_url, team_id) do update set revision = excluded.revision, snapshot = excluded.snapshot
                where ack.revision < excluded.revision
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, peer.toString())
                statement.setObject(2, versioned.snapshot.teamId)
                statement.setLong(3, versioned.revision)
                statement.setString(4, codec.encode(versioned.snapshot.activeIncidents))
                statement.executeUpdate()
            }
        }
    }

    private fun connect() = DriverManager.getConnection(config.jdbcUrl, config.jdbcUser, config.jdbcPassword)
}

internal fun EntityManager.receivedRevision(schema: String, senderId: String, teamId: UUID): Long? =
    createNativeQuery("select revision from $schema.replicanto_sync_receipt where sender_id = :sender and team_id = :team")
        .setParameter("sender", senderId)
        .setParameter("team", teamId)
        .resultList.singleOrNull()?.let { (it as Number).toLong() }

internal fun EntityManager.recordReceivedRevision(schema: String, senderId: String, teamId: UUID, revision: Long) {
    createNativeQuery(
        """
        insert into $schema.replicanto_sync_receipt as receipt (sender_id, team_id, revision)
        values (:sender, :team, :revision)
        on conflict (sender_id, team_id) do update set revision = greatest(receipt.revision, excluded.revision)
        """.trimIndent(),
    ).setParameter("sender", senderId)
        .setParameter("team", teamId)
        .setParameter("revision", revision)
        .executeUpdate()
}
