package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.jev.JevAssessment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The door's X-Task-Type vocabulary and the classifier's task set are two literals that must
 * agree: a hint the door accepts but Jev does not know becomes {@code invalid_hint} - the first
 * candidate, silently - and the TypeScript contract test (catalog against JevAssessment.TASKS)
 * cannot see the door's list. One line closes it.
 */
class TaskTypeHintVocabularyTest {

    @Test
    @DisplayName("HINT_VOCABULARY is exactly JevAssessment.TASKS minus 'unknown'")
    void theDoorAndTheClassifierAgree() {
        assertThat(TaskTypeClassifier.HINT_VOCABULARY).containsExactlyInAnyOrderElementsOf(
                JevAssessment.TASKS.stream().filter(t -> !t.equals("unknown")).collect(Collectors.toSet()));
    }
}
