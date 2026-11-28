package io.github.radonious.replicanto.postgres

import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.io.Serializable
import java.util.UUID

@Entity
@Table(name = "team")
internal class Team(
    @Id
    val id: UUID,
    @Column(nullable = false, columnDefinition = "text")
    val name: String,
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "active_incidents", nullable = false)
    var activeIncidents: String,
)

@Embeddable
internal data class CrdtFieldId(
    @Column(name = "entity_type", columnDefinition = "text")
    val entityType: String,
    @Column(name = "entity_id")
    val entityId: UUID,
    @Column(name = "field_id", columnDefinition = "text")
    val fieldId: String,
) : Serializable {
    companion object {
        fun activeIncidents(teamId: UUID) = CrdtFieldId("team", teamId, "active_incidents")
    }
}

@Entity
@Table(name = "replicanto_crdt_state")
internal class CrdtState(
    @EmbeddedId
    val id: CrdtFieldId,
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    var snapshot: String,
)

@Entity
@Table(name = "replicanto_applied_operation")
internal class AppliedOperation(
    @Id
    @Column(name = "operation_id")
    val operationId: UUID,
    @Column(name = "entity_type", nullable = false, columnDefinition = "text")
    val entityType: String,
    @Column(name = "entity_id", nullable = false)
    val entityId: UUID,
    @Column(name = "field_id", nullable = false, columnDefinition = "text")
    val fieldId: String,
    @Column(name = "command_name", nullable = false, columnDefinition = "text")
    val commandName: String,
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "command_params", nullable = false)
    val commandParams: String,
)
