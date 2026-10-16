package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.config.RoutingProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-OBJECTIVE-IS-A-BANDIT-PROPERTY (16 Oct 2026): the effective view reports a group's objective only for a
 * {@code strategy: bandit} group - balanced when none is written, cost when chosen - and nothing for any other strategy,
 * where an objective would mean nothing (startup refuses one there). Mutation: report objectiveOrDefault() for every
 * group: red. (The shipped routing.yml has one group, a bandit, so the API test alone cannot see this.)
 */
class GroupDtoObjectiveTest {

    static final List<RoutingProperties.Candidate> ONE = List.of(new RoutingProperties.Candidate("p", "m", 1));

    @Test
    void anObjectiveIsReportedForABanditGroupOnly() {
        assertThat(ControlEffectiveService.toDto(new RoutingProperties.ModelGroup("bandit", ONE)).objective())
                .isEqualTo("balanced");
        assertThat(ControlEffectiveService.toDto(new RoutingProperties.ModelGroup("bandit", ONE, null, null, null, null,
                null, "cost")).objective()).isEqualTo("cost");
        assertThat(ControlEffectiveService.toDto(new RoutingProperties.ModelGroup("priority", ONE)).objective()).isNull();
        assertThat(ControlEffectiveService.toDto(new RoutingProperties.ModelGroup(null, ONE)).objective()).isNull();
    }
}
