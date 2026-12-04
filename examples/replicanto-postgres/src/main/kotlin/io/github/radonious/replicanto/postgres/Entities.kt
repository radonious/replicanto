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
