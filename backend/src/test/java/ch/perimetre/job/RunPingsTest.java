package ch.perimetre.job;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class RunPingsTest {

    private final HealthcheckPinger pinger = mock(HealthcheckPinger.class);

    @Test
    void aRunThatEndsWithoutAResultStillPingsFail() {
        assertThatThrownBy(() -> {
            try (RunPings pings = RunPings.start(pinger, true)) {
                throw new StackOverflowError(); // an Error: no catch (RuntimeException) would see it
            }
        }).isInstanceOf(StackOverflowError.class);

        InOrder order = inOrder(pinger);
        order.verify(pinger).start();
        order.verify(pinger).fail(contains("without reporting a result"));
    }

    @Test
    void exactlyOneEndSignal() {
        try (RunPings pings = RunPings.start(pinger, true)) {
            pings.success("ok");
            pings.fail("late");
        }

        verify(pinger).success("ok");
        verify(pinger, never()).fail(anyString());
    }

    @Test
    void aFailureIsReportedOnce() {
        try (RunPings pings = RunPings.start(pinger, true)) {
            pings.fail("SITG 503");
        }

        verify(pinger).fail("SITG 503");
        verify(pinger, never()).success(anyString());
    }

    @Test
    void disabledSendsNothing() {
        try (RunPings pings = RunPings.start(pinger, false)) {
            pings.success("ok");
        }

        verifyNoInteractions(pinger);
    }
}
