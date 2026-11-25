package com.fudan.csp.didentity.infrastructure;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.springframework.stereotype.Component;

/** SQL V6 reads this transaction-local flag; no persistent mode or grant history is rewritten. */
@Component
public final class IdentitySeedGuardCallback extends BaseCallback {
    @Override public String getCallbackName() { return "identity-seed-guard"; }

    @Override public boolean supports(Event event, Context context) {
        return (event == Event.BEFORE_EACH_MIGRATE || event == Event.AFTER_EACH_MIGRATE)
                && context != null && context.getMigrationInfo() != null
                && context.getMigrationInfo().getScript().matches("R__seed_[A-Za-z0-9_]+\\.sql");
    }

    @Override public void handle(Event event, Context context) {
        try {
            // A local flag would vanish before an autocommit seed; reject rather than restore grants.
            if (context.getConnection().getAutoCommit()) {
                throw new FlywayException("Identity seeds require a transactional Flyway execution");
            }
            try (var statement = context.getConnection().prepareStatement(
                    "SELECT set_config('csp.identity_seed', ?, true)")) {
                statement.setString(1, event == Event.BEFORE_EACH_MIGRATE ? "on" : "off");
                statement.execute();
            }
        } catch (java.sql.SQLException error) {
            throw new FlywayException("Cannot set identity seed transaction guard", error);
        }
        // A failed PostgreSQL statement aborts its transaction: SET LOCAL rolls back with that seed.
        // Do not execute cleanup SQL inside the aborted transaction and mask the migration error.
    }
}
