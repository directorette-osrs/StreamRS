package io.streamrs;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;

/**
 * Stands in for the player's click when the launcher runs against its own loopback fixture server. It never
 * allows screenshots, full container snapshots or WebSocket delivery, and never overrides a saved decision.
 */
final class FixtureApproval
{
    private FixtureApproval()
    {
    }

    static void apply(StreamSession session, LocalState state, URI fixture, Instant now)
    {
        synchronized (session)
        {
            StreamSession.View view = session.view();
            if (view.account == null || view.active == null || view.pending || !fixture.toString().equals(view.configUrl)
                || !view.active.containerEvidence.isEmpty() || EventConfig.isSocket(view.active.uploadUrl)
                || !FixtureEndpoint.isLoopback(fixture) || !FixtureEndpoint.isLoopback(view.active.uploadUrl)
                || state.approval(LocalState.binding(view.account, fixture, view.active)) != null)
            {
                return;
            }
            Map<String, Boolean> permissions = new HashMap<>();
            view.active.categories.forEach(category ->
                permissions.put(category, !category.equals(ObservationType.SCREENSHOTS)));
            session.approve(view, now.plus(7, ChronoUnit.DAYS), permissions);
        }
    }
}
