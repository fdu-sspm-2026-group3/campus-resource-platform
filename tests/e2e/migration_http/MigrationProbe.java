import com.fasterxml.jackson.databind.ObjectMapper;
import org.flywaydb.core.Flyway;
import java.nio.file.*;
import java.sql.*;
import java.util.*;

/** Test-only migration probe; never loads services or accesses a non-test database. */
public class MigrationProbe {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> DATABASES = Set.of(
            "db_d_identity_test", "db_d_space_test", "db_d_notify_test", "db_m1_test", "db_m2_test", "db_m3_test");

    public static void main(String[] args) throws Exception {
        String url = System.getenv("MIGRATION_DB_URL"), password = System.getenv("MIGRATION_DB_PASSWORD");
        String database = url == null ? "" : url.substring(url.lastIndexOf('/') + 1);
        if (!DATABASES.contains(database) || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/db_[a-z0-9_]+_test"))
            throw new IllegalArgumentException("Only isolated local test databases are supported");
        Map<String, Object> result;
        if (args[0].equals("migrate")) {
            var callbacks = new ArrayList<org.flywaydb.core.api.callback.Callback>();
            for (int i=2; i<args.length; i++)
                callbacks.add((org.flywaydb.core.api.callback.Callback)Class.forName(args[i]).getConstructor().newInstance());
            var flyway = Flyway.configure().dataSource(url, "csp", password)
                    .locations("filesystem:" + Path.of(args[1]).toAbsolutePath())
                    .placeholderReplacement(!database.equals("db_d_notify_test"))
                    .callbacks(callbacks.toArray(org.flywaydb.core.api.callback.Callback[]::new))
                    .placeholders(Map.of("m2DemoRoomId", "0")).cleanDisabled(true).load();
            var migration = flyway.migrate();
            var info = flyway.info();
            result = new LinkedHashMap<>();
            result.put("executed", migration.migrationsExecuted);
            result.put("version", info.current() == null ? null : info.current().getVersion().toString());
            result.put("pending", info.pending().length);
            result.put("flywayVersion", "10.10.0");
            result.put("callbacks", callbacks.stream().map(cb -> cb.getClass().getName()).toList());
        } else {
            try (var c = DriverManager.getConnection(url, "csp", password)) {
                result = switch (args[0]) {
                    case "snapshot" -> snapshot(c, args.length > 1 ? Path.of(args[1]) : null);
                    case "fixture" -> fixture(c, database);
                    case "inventory" -> inventory(c, database);
                    default -> throw new IllegalArgumentException("Unknown probe operation");
                };
            }
        }
        System.out.println("MIGRATION_RESULT=" + JSON.writeValueAsString(result));
    }

    private static List<Map<String, Object>> rows(Connection c, String sql) throws SQLException {
        var out = new ArrayList<Map<String, Object>>();
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            int count = r.getMetaData().getColumnCount();
            while (r.next()) {
                var row = new LinkedHashMap<String, Object>();
                for (int i = 1; i <= count; i++) row.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                out.add(row);
            }
        }
        return out;
    }

    private static String identifier(String raw) {
        if (!raw.matches("[a-z][a-z0-9_]*")) throw new IllegalArgumentException("Unsafe identifier");
        return "\"" + raw + "\"";
    }

    private static Map<String, Object> snapshot(Connection c, Path projection) throws Exception {
        c.setAutoCommit(false);
        c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        c.setReadOnly(true);
        var columns = new TreeMap<String, List<String>>();
        for (var row : rows(c, "SELECT table_name,column_name FROM information_schema.columns WHERE table_schema='public'"
                + " AND table_name IN(SELECT tablename FROM pg_tables WHERE schemaname='public')"
                + " AND table_name<>'flyway_schema_history' ORDER BY table_name,ordinal_position"))
            columns.computeIfAbsent(row.get("table_name").toString(), ignored -> new ArrayList<>())
                    .add(row.get("column_name").toString());
        Map<String, List<String>> selected = columns;
        if (projection != null) {
            selected = JSON.readValue(Files.readString(projection),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, List<String>>>() {});
        }
        var tables = new TreeMap<String, Object>();
        for (var entry : selected.entrySet()) {
            var names = entry.getValue().stream().map(MigrationProbe::identifier).toList();
            var data = rows(c, "SELECT count(*) AS rows,md5(COALESCE(string_agg(value,E'\\n' ORDER BY value),'')) AS digest"
                    + " FROM(SELECT row_to_json(t)::text AS value FROM(SELECT " + String.join(",", names)
                    + " FROM " + identifier(entry.getKey()) + ") t) d");
            var fingerprints = rows(c, "SELECT md5(row_to_json(t)::text) AS digest,count(*) AS occurrences"
                    + " FROM(SELECT " + String.join(",", names) + " FROM " + identifier(entry.getKey())
                    + ") t GROUP BY digest ORDER BY digest");
            data.get(0).put("rowFingerprints", fingerprints);
            tables.put(entry.getKey(), data.get(0));
        }
        var schema = new TreeMap<String, Object>();
        schema.put("columns", rows(c, "SELECT table_name,column_name,data_type,udt_name,is_nullable,column_default,"
                + "character_maximum_length FROM information_schema.columns WHERE table_schema='public'"
                + " AND table_name<>'flyway_schema_history' ORDER BY table_name,ordinal_position"));
        schema.put("constraints", rows(c, "SELECT rel.relname,c.conname,pg_get_constraintdef(c.oid) AS definition"
                + " FROM pg_constraint c JOIN pg_class rel ON rel.oid=c.conrelid JOIN pg_namespace n ON n.oid=rel.relnamespace"
                + " WHERE n.nspname='public' AND rel.relname<>'flyway_schema_history' ORDER BY rel.relname,c.conname"));
        schema.put("indexes", rows(c, "SELECT tablename,indexname,indexdef FROM pg_indexes WHERE schemaname='public'"
                + " AND tablename<>'flyway_schema_history' ORDER BY tablename,indexname"));
        schema.put("functions", rows(c, "SELECT p.proname,pg_get_functiondef(p.oid) AS definition FROM pg_proc p"
                + " JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='public' AND p.prokind='f' ORDER BY p.proname"));
        schema.put("views", rows(c, "SELECT viewname,definition FROM pg_views WHERE schemaname='public' ORDER BY viewname"));
        schema.put("triggers", rows(c, "SELECT rel.relname,t.tgname,pg_get_triggerdef(t.oid) AS definition"
                + " FROM pg_trigger t JOIN pg_class rel ON rel.oid=t.tgrelid JOIN pg_namespace n ON n.oid=rel.relnamespace"
                + " WHERE n.nspname='public' AND NOT t.tgisinternal ORDER BY rel.relname,t.tgname"));
        String schemaDigest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(JSON.writeValueAsBytes(schema)));
        var sequences = new TreeMap<String, Object>();
        for (var row : rows(c, "SELECT sequencename FROM pg_sequences WHERE schemaname='public' ORDER BY sequencename")) {
            String name = row.get("sequencename").toString();
            sequences.put(name, rows(c, "SELECT last_value,is_called FROM " + identifier(name)).get(0));
        }
        var history = rows(c, "SELECT version,description,type,script,checksum,success FROM flyway_schema_history"
                + " ORDER BY installed_rank");
        c.commit();
        return Map.of("tables", tables, "columns", columns, "schemaDigest", schemaDigest,
                "sequences", sequences, "history", history);
    }

    private static Map<String, Object> fixture(Connection c, String database) throws SQLException {
        c.setAutoCommit(false);
        var commands = switch (database) {
            case "db_d_identity_test" -> List.of(
                "UPDATE system_config SET config_value='\"acceptance-business\"'::jsonb,version=version+1 WHERE config_key='deploy.window'",
                "UPDATE app_user SET enabled=FALSE WHERE id=(SELECT min(id) FROM app_user)",
                "UPDATE role_permission SET deleted_at='2026-11-25T00:00:00Z' WHERE id=(SELECT min(id) FROM role_permission)");
            case "db_d_space_test" -> List.of(
                "UPDATE room SET capacity=999,active=FALSE WHERE id=(SELECT min(id) FROM room)",
                "UPDATE seat SET active=FALSE WHERE id=(SELECT min(id) FROM seat)",
                "UPDATE room_weekly_open_window SET start_minute=600 WHERE id=(SELECT min(id) FROM room_weekly_open_window)");
            case "db_d_notify_test" -> List.of(
                "UPDATE notify_channel_config SET enabled=FALSE,priority=999 WHERE code='LOG'",
                "UPDATE notify_template SET enabled=FALSE,body='acceptance-business-template' WHERE id=(SELECT min(id) FROM notify_template)");
            case "db_m1_test" -> List.of(
                "INSERT INTO seat_reservation(seat_id,room_id,user_id,time_from,time_to,status,idempotency_key)"
                + " VALUES(990001,990001,990001,'2027-01-01T00:00:00Z','2027-01-01T01:00:00Z','CANCELLED','migration-acceptance')");
            case "db_m2_test" -> List.of(
                "INSERT INTO room_booking(room_id,applicant_id,booking_date,time_from,time_to,purpose,"
                + "expected_attendees,contact_phone,status) VALUES(990001,990001,'2027-01-01',"
                + "'2027-01-01T00:00:00Z','2027-01-01T01:00:00Z','migration-acceptance',1,'test-only','CANCELLED')");
            case "db_m3_test" -> List.of(
                "INSERT INTO tickets(ticket_no,room_id,category,description,contact_phone,reporter_id)"
                + " VALUES('T2026112500999',990001,'OTHER','migration acceptance test fixture','test-only',990001)");
            default -> throw new IllegalArgumentException("Unknown fixture database");
        };
        int affected = 0;
        try (var s = c.createStatement()) {
            for (String sql : commands) {
                int changes = s.executeUpdate(sql);
                if (changes < 1) throw new SQLException("Fixture did not change a real row");
                affected += changes;
            }
            c.commit();
        } catch (SQLException e) { c.rollback(); throw e; }
        return Map.of("fixtureAffectedRows", affected, "syntheticDataOnly", true);
    }

    private static Map<String, Object> inventory(Connection c, String database) throws SQLException {
        if (!database.equals("db_d_space_test")) return Map.of("applicable", false);
        return Map.of("duplicates", rows(c, "SELECT seat_no,count(*) AS seat_count FROM seat GROUP BY seat_no"
                        + " HAVING count(*)>1 ORDER BY seat_no"),
                "registered", rows(c, "SELECT count(*) AS count FROM seat WHERE global_seat_no IS NOT NULL").get(0),
                "pending", rows(c, "SELECT count(*) AS count FROM seat WHERE global_seat_no IS NULL").get(0),
                "seatCount", rows(c, "SELECT count(*) AS count FROM seat").get(0));
    }
}
