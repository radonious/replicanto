package io.github.radonious.replicanto.postgres

import io.github.radonious.replicanto.OrSet
import io.github.radonious.replicanto.sync.CrdtSyncCodecs
import jakarta.persistence.EntityManager
import jakarta.persistence.PersistenceException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

public class TeamConflictException(teamId: UUID) :
    IllegalArgumentException("Данные создания команды $teamId конфликтуют с сохранёнными.")

public class TeamNotFoundException(teamId: UUID) : IllegalArgumentException("Команда $teamId не найдена.")

/** Первый снимок или создание нужно повторить в новой транзакции. */
public class TeamInsertRaceException internal constructor(cause: Throwable) :
    PersistenceException("Другая транзакция уже создала строку команды.", cause)

/** Выполняет команды и обмен снимками для Team через общий адаптер OR-Set. */
public class HibernateIncidentAdapter(
    private val entityManager: EntityManager,
    replicaId: String,
) {
    private val adapter = HibernateOrSetAdapter(entityManager, replicaId, JpaOrSetRegistry(entityManager.metamodel, field))

    public fun create(teamId: UUID, operationId: UUID, name: String, incidentId: String): CommandResult = forTeam(teamId) {
        val params = buildJsonObject {
            put("name", name)
            put("incidentId", incidentId)
        }
        adapter.create(field, teamId, operationId, creation(name), incidentId, params)
    }

    public fun activate(teamId: UUID, operationId: UUID, incidentId: String): CommandResult =
        change(teamId, operationId, "activate", incidentId, OrSet<String>::add)

    public fun close(teamId: UUID, operationId: UUID, incidentId: String): CommandResult =
        change(teamId, operationId, "close", incidentId, OrSet<String>::remove)

    public fun read(teamId: UUID): TeamView? =
        entityManager.find(Team::class.java, teamId)?.let {
            TeamView(it.id, it.name, Json.decodeFromString(it.activeIncidents))
        }

    public fun exportSnapshot(teamId: UUID): TeamSnapshot? =
        adapter.exportSnapshot(field, teamId)?.let { TeamSnapshot(teamId, teamName(it.creationJson), it.state) }

    public fun importSnapshot(snapshot: TeamSnapshot): Unit = forTeam(snapshot.teamId) {
        require(snapshot.name.isNotBlank()) { "Нужно название команды." }
        adapter.importSnapshot(
            field,
            JpaOrSetSnapshot("team", snapshot.teamId, "active_incidents", creation(snapshot.name).toString(), snapshot.activeIncidents),
        )
    }

    internal fun teamIds(): List<UUID> =
        entityManager.createQuery("select t.id from Team t order by t.id", UUID::class.java).resultList

    private fun change(
        teamId: UUID, operationId: UUID, name: String, incidentId: String, mutate: (OrSet<String>, String) -> Unit,
    ): CommandResult = forTeam(teamId) {
        adapter.change(field, teamId, operationId, name, buildJsonObject { put("incidentId", incidentId) }) {
            mutate(it, incidentId)
        }
    }

    private inline fun <T> forTeam(id: UUID, work: () -> T): T = try {
        work()
    } catch (_: ReplicatedEntityNotFoundException) {
        throw TeamNotFoundException(id)
    } catch (_: ReplicatedEntityConflictException) {
        throw TeamConflictException(id)
    } catch (failure: ReplicatedEntityInsertRaceException) {
        throw TeamInsertRaceException(failure.cause ?: failure)
    }

    internal companion object {
        private val entity = JpaReplicatedEntity(
            "team", Team::class.java, Team::id, { creation(it.name).toString() },
            { id, json -> Team(id, teamName(json), "[]") }, "team", "team_pkey",
        )
        private val field = JpaOrSetField.forStrings(entity, "active_incidents", {
            Json.decodeFromString<Set<String>>(it.activeIncidents)
        }, { team, visible -> team.activeIncidents = Json.encodeToString(visible) })

        fun syncProfile(replicaId: String): HibernateAnnotatedSync<Team> = HibernateAnnotatedSync(
            replicaId, entity, listOf(field), mapOf("active_incidents" to CrdtSyncCodecs.orSet(String.serializer())),
        )

        private fun creation(name: String) = buildJsonObject { put("name", name) }

        private fun teamName(source: String): String = jsonObject(source, "name").string("name").also {
            require(it.isNotBlank()) { "Нужно название команды." }
        }
    }
}
