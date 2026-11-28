package io.github.radonious.replicanto.springexample;

import io.github.radonious.replicanto.postgres.OperationMismatchException;
import io.github.radonious.replicanto.postgres.ReplicatedEntityConflictException;
import io.github.radonious.replicanto.postgres.ReplicatedEntityInsertRaceException;
import io.github.radonious.replicanto.postgres.ReplicatedEntityNotFoundException;
import io.github.radonious.replicanto.postgres.TeamConflictException;
import io.github.radonious.replicanto.postgres.TeamInsertRaceException;
import io.github.radonious.replicanto.postgres.TeamNotFoundException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class ReplicationErrors {
    @ExceptionHandler({TeamNotFoundException.class, ReplicatedEntityNotFoundException.class})
    ProblemDetail notFound(IllegalArgumentException failure) {
        return problem(HttpStatus.NOT_FOUND, failure);
    }

    @ExceptionHandler({OperationMismatchException.class, TeamConflictException.class, ReplicatedEntityConflictException.class})
    ProblemDetail conflict(IllegalArgumentException failure) {
        return problem(HttpStatus.CONFLICT, failure);
    }

    @ExceptionHandler({TeamInsertRaceException.class, ReplicatedEntityInsertRaceException.class})
    ProblemDetail retry(RuntimeException failure) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, failure);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalidInput(IllegalArgumentException failure) {
        return problem(HttpStatus.BAD_REQUEST, failure);
    }

    static void requireFields(Object... fields) {
        for (var field : fields) {
            if (field == null) {
                throw new IllegalArgumentException("Заполните все обязательные поля запроса.");
            }
        }
    }

    private static ProblemDetail problem(HttpStatus status, RuntimeException failure) {
        return ProblemDetail.forStatusAndDetail(status, failure.getMessage());
    }
}
