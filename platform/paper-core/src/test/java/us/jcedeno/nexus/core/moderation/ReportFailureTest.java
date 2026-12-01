package us.jcedeno.nexus.core.moderation;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import us.jcedeno.nexus.client.NexusRpcException;

class ReportFailureTest {
    static Stream<Arguments> failures() {
        var limited = new NexusRpcException("resource_exhausted", "too many recent reports from this player", 429, null);
        var duplicate = new NexusRpcException("already_exists", "this player was already reported for this recently", 409, null);
        return Stream.of(
            Arguments.of(limited, ReportFailure.COOLDOWN),
            Arguments.of(new CompletionException(limited), ReportFailure.COOLDOWN),
            Arguments.of(new CompletionException(new ExecutionException(limited)), ReportFailure.COOLDOWN),
            Arguments.of(duplicate, ReportFailure.DUPLICATE),
            Arguments.of(new CompletionException(duplicate), ReportFailure.DUPLICATE),
            Arguments.of(new NexusRpcException("unavailable", "RPC transport is closed"), ReportFailure.FAILED),
            Arguments.of(new NexusRpcException("permission_denied", "server role is limited to its own scope", 403, null), ReportFailure.FAILED),
            Arguments.of(new NexusRpcException("invalid_argument", "a player cannot report themselves", 400, null), ReportFailure.FAILED),
            Arguments.of(new IllegalStateException("resource_exhausted"), ReportFailure.FAILED),
            Arguments.of(new CompletionException(null, null), ReportFailure.FAILED)
        );
    }

    @ParameterizedTest
    @MethodSource("failures")
    void classifiesReportLimitsByConnectCode(Throwable failure, ReportFailure expected) {
        assertThat(ReportFailure.of(failure)).isEqualTo(expected);
    }

    @Test
    void everyFailureHasADistinctBundledMessage() throws IOException {
        try (var reader = new InputStreamReader(
            getClass().getResourceAsStream("/lang/en_US.yml"), StandardCharsets.UTF_8)) {
            var lang = YamlConfiguration.loadConfiguration(reader);
            assertThat(Stream.of(ReportFailure.values()).map(ReportFailure::messageKey).map(lang::getString))
                .doesNotContainNull().doesNotHaveDuplicates();
        }
    }
}
