package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.CommandResult;
import io.github.radonious.replicanto.postgres.HibernateAnnotatedCrdt;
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

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
class ProjectService {
    private final EntityManager entityManager;
    private final HibernateOrSetAdapter adapter;
    private final JpaOrSetField<Project, String> labels;
    private final ObjectMapper json;
    private final HibernateAnnotatedCrdt<Project> annotated;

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
                new JpaOrSetRegistry(metamodel, labels));
        annotated = new HibernateAnnotatedCrdt<>(entityManager, replicaId, mapping, List.of(labels));
    }

    @Transactional
    public CommandResult create(UUID id, UUID operationId, String name, String initialLabel) {
        return adapter.create(labels, id, operationId, creation(name), initialLabel);
    }

    @Transactional
    public void createManaged(UUID id, String name, Set<String> initialLabels) {
        var project = new Project(id, name);
        project.editableLabels().addAll(initialLabels);
        entityManager.persist(project);
    }

    @Transactional
    public void editManagedLabels(UUID id, Set<String> add, Set<String> remove) {
        var project = entityManager.find(Project.class, id);
        if (project == null) throw new ReplicatedEntityNotFoundException("project", id);
        project.editableLabels().removeAll(remove);
        project.editableLabels().addAll(add);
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
        return project.view();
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

    @Transactional
    public CommandResult command(UUID id, UUID operationId, String field, String name, String parameters) {
        return annotated.command(id, operationId, field, name, parameters);
    }

    @Transactional(readOnly = true)
    public List<ProjectView> listActive() {
        return entityManager.createQuery(
                "select p from Project p where p.status is null or p.status <> :archived order by p.id", Project.class)
                .setParameter("archived", "ARCHIVED").getResultList().stream().map(Project::view).toList();
    }

    @Transactional
    public String exportFull(UUID id) {
        return annotated.exportSnapshot(id);
    }

    @Transactional
    public void importFull(UUID id, String snapshot) {
        annotated.importSnapshot(id, snapshot);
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

    record ProjectView(UUID id, String name, Set<String> labels, String status, long balance, long visits,
                       Set<String> contributors, String description) {}
}
