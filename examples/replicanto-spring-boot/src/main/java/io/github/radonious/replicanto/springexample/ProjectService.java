package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.HibernateOrSetAdapter;
import io.github.radonious.replicanto.postgres.JpaOrSetField;
import io.github.radonious.replicanto.postgres.JpaOrSetRegistry;
import io.github.radonious.replicanto.postgres.JpaOrSetSnapshot;
import io.github.radonious.replicanto.postgres.JpaReplicatedEntity;
import io.github.radonious.replicanto.postgres.ReplicatedEntityNotFoundException;
import jakarta.persistence.EntityManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;
import java.util.UUID;

@Service
class ProjectService {
    private final EntityManager entityManager;
    private final HibernateOrSetAdapter adapter;
    private final JpaOrSetField<Project, String> labels;
    private final ObjectMapper json;

    ProjectService(EntityManager entityManager, ObjectMapper json, @Value("${replicanto.replica-id}") String replicaId) {
        this.entityManager = entityManager;
        this.json = json;
        var metamodel = entityManager.getMetamodel();
        var mapping = JpaReplicatedEntity.fromAnnotations(
                metamodel, Project.class, project -> creation(project.name()),
                (id, data) -> new Project(id, creationName(data))
        );
        labels = JpaOrSetField.fromAnnotatedStrings(metamodel, mapping, "labels", Project::labels, Project::replaceLabels);
        adapter = new HibernateOrSetAdapter(entityManager, replicaId,
                new JpaOrSetRegistry(entityManager.getMetamodel(), labels));
    }

    @Transactional
    public CommandResult create(UUID id, UUID operationId, String name, String initialLabel) {
        return adapter.create(labels, id, operationId, creation(name), initialLabel);
    }

    @Transactional
    public CommandResult add(UUID id, UUID operationId, String label) {
        return adapter.add(labels, id, operationId, label);
    }

    @Transactional
    public CommandResult remove(UUID id, UUID operationId, String label) {
        return adapter.remove(labels, id, operationId, label);
    }

    @Transactional(readOnly = true)
    public ProjectView read(UUID id) {
        var project = entityManager.find(Project.class, id);
        if (project == null) throw new ReplicatedEntityNotFoundException("project", id);
        return new ProjectView(project.id(), project.name(), project.labels());
    }

    @Transactional(readOnly = true)
    public JpaOrSetSnapshot<String> exportSnapshot(UUID id) {
        var snapshot = adapter.exportSnapshot(labels, id);
        if (snapshot == null) throw new ReplicatedEntityNotFoundException("project", id);
        return snapshot;
    }

    @Transactional
    public void importSnapshot(JpaOrSetSnapshot<String> snapshot) {
        adapter.importSnapshot(labels, snapshot);
    }

    private String creation(String name) {
        return json.createObjectNode().put("name", name).toString();
    }

    private String creationName(String data) {
        var object = json.readTree(data);
        var name = object.get("name");
        if (object.size() != 1 || name == null || !name.isString() || name.asString().isBlank()) {
            throw new IllegalArgumentException("Данные создания проекта должны содержать название.");
        }
        return name.asString();
    }

    record ProjectView(UUID id, String name, Set<String> labels) {}
}
