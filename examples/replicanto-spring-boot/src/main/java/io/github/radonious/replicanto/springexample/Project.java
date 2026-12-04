package io.github.radonious.replicanto.springexample;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import io.github.radonious.replicanto.postgres.CrdtKind;
import io.github.radonious.replicanto.postgres.ReplicatedCrdt;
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

    @Column(columnDefinition = "text")
    @ReplicatedCrdt(id = "status", kind = CrdtKind.LWW_REGISTER)
    private String status;
    @Column(nullable = false)
    @ReplicatedCrdt(id = "balance", kind = CrdtKind.PN_COUNTER)
    private long balance;
    @Column(nullable = false)
    @ReplicatedCrdt(id = "visits", kind = CrdtKind.G_COUNTER)
    private long visits;
    @Column(nullable = false)
    @JdbcTypeCode(SqlTypes.JSON)
    @ReplicatedCrdt(id = "contributors", kind = CrdtKind.G_SET)
    private Set<String> contributors = new LinkedHashSet<>();
    @Column(nullable = false, columnDefinition = "text")
    @ReplicatedCrdt(id = "description", kind = CrdtKind.REPLICATED_TEXT)
    private String description = "";

    ProjectService.ProjectView view() {
        return new ProjectService.ProjectView(id, name, labels(), status, balance, visits, Set.copyOf(contributors), description);
    }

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

    Set<String> editableLabels() {
        return labels;
    }

    void replaceLabels(Set<String> visible) {
        labels = new LinkedHashSet<>(visible);
    }
}
