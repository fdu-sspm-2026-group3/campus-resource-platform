package com.fudan.csp.dspace.infrastructure;

import java.sql.SQLException;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.callback.*;
import org.springframework.stereotype.Component;

/** Scope the merged demo seed to one initialization; never flag an ordinary API connection. */
@Component
public class SpaceSeedReplayGuard implements Callback {
    @Override public boolean supports(Event event, Context context) {
        return (event==Event.BEFORE_EACH_MIGRATE || event==Event.AFTER_EACH_MIGRATE)
                && context!=null && context.getMigrationInfo()!=null
                && "R__seed_space.sql".equals(context.getMigrationInfo().getScript());
    }
    @Override public boolean canHandleInTransaction(Event event, Context context) { return true; }
    @Override public void handle(Event event, Context context) {
        try {
            if(context.getConnection().getAutoCommit())
                throw new FlywayException("Original space seeds require a transaction");
            try(var statement=context.getConnection().createStatement()) {
            try(var result=statement.executeQuery("SELECT to_regclass('space_seed_initialization') IS NOT NULL")) {
                result.next(); if(!result.getBoolean(1)) return; // A deliberately older Flyway target predates V7
            }
            if(event==Event.BEFORE_EACH_MIGRATE) {
                statement.execute("SELECT set_config('csp.original_space_seed','on',true)");
            } else {
                statement.executeUpdate("UPDATE space_seed_initialization SET initialized=TRUE WHERE id=1 AND NOT initialized");
                statement.execute("SELECT set_config('csp.original_space_seed','off',true)");
            }
            }
        } catch(SQLException failure) { throw new FlywayException("Original space seed protection failed",failure); }
    }
    @Override public String getCallbackName() { return "preserve-original-space-seed"; }
}
