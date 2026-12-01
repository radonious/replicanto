package io.github.radonious.replicanto.springexample;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import io.github.radonious.replicanto.postgres.ReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedOrSet;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

@Entity
@ReplicatedEntity(type = "project", table = "project", primaryKeyConstraint = "project_pkey")
@Table(name = "project")
public class Project {
    @Id
    private UUID id;
    @Column(nullable = false, columnDefinition = "text")
    private String name;
    @Column(nullable = false)
    @JdbcTypeCode(SqlTypes.JSON)
    @ReplicatedOrSet(id = "labels")
    private Set<String> labels = new LinkedHashSet<>();

    protected Project() {
    }

    Project(UUID id, String name) {
        this.id = id;
        this.name = name;
    }

    UUID id() {
        return id;
    }

    String name() {
        return name;
    }

    Set<String> labels() {
        return Set.copyOf(labels);
    }

    void replaceLabels(Set<String> visible) {
        labels = new LinkedHashSet<>(visible);
    }
}
