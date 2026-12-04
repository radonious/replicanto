package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.AutomaticOrSet;
import io.github.radonious.replicanto.postgres.HibernateIncidentAdapter;
import org.hibernate.jpa.boot.spi.IntegratorProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import java.util.List;

@SpringBootApplication
@EntityScan(basePackageClasses = {HibernateIncidentAdapter.class, Project.class})
public class IncidentApplication {
    @Bean
    HibernatePropertiesCustomizer registerAutomaticOrSet(@Value("${replicanto.replica-id}") String replicaId) {
        return properties -> properties.put("hibernate.integrator_provider",
                (IntegratorProvider) () -> List.of(new AutomaticOrSet(replicaId)));
    }

    public static void main(String[] args) {
        SpringApplication.run(IncidentApplication.class, args);
    }
}
