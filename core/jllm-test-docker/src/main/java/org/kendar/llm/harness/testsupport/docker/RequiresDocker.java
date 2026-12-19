package org.kendar.llm.harness.testsupport.docker;

import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Skips the test class or method unless {@link DockerEndpoints#resolve()} finds a daemon. The one skip decision for
 * every docker-dependent test.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@ExtendWith(RequiresDocker.Condition.class)
public @interface RequiresDocker {

    final class Condition implements ExecutionCondition {
        @Override
        public org.junit.jupiter.api.extension.ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
            return DockerEndpoints.resolve()
                    .map(e -> org.junit.jupiter.api.extension.ConditionEvaluationResult.enabled(
                            "docker at " + e.uri() + " (" + e.source() + ")"))
                    .orElseGet(() -> org.junit.jupiter.api.extension.ConditionEvaluationResult.disabled(
                            "no docker daemon answers (" + DockerEndpoints.describe() + ")"));
        }
    }
}
