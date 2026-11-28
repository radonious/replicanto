package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.HibernateIncidentAdapter;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;

@SpringBootApplication
@EntityScan(basePackageClasses = {HibernateIncidentAdapter.class, Project.class})
public class IncidentApplication {
    public static void main(String[] args) {
        SpringApplication.run(IncidentApplication.class, args);
    }
}
