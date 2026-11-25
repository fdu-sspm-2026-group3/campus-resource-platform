package com.fudan.csp.m3ticket.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fudan.csp.m3ticket.domain.ErrorCode;
import com.fudan.csp.m3ticket.domain.ManagementException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class M3ManagementRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    public M3ManagementRepository(JdbcTemplate jdbc, ObjectMapper json) { this.jdbc = jdbc; this.json = json; }

    public record Coverage(long userId, boolean enabled, List<String> categories, List<Long> roomIds) {}
    public record Receipt(String fingerprint, String response) {}

    /** Serialize all intentions by actor, including different target resources with the same key. */
    public void lockActor(long actor) {
        jdbc.queryForList("SELECT pg_advisory_xact_lock(?)", actor);
    }
    public Optional<Receipt> receipt(long actor, String key, String fingerprint) {
        var rows = jdbc.query("SELECT request_fingerprint,response::text FROM m3_admin_receipts"
                        + " WHERE operator_id=? AND idempotency_key=?",
                (rs, n) -> new Receipt(rs.getString(1), rs.getString(2)), actor, key);
        if (!rows.isEmpty() && !rows.get(0).fingerprint().equals(fingerprint)) {
            throw new ManagementException(ErrorCode.CONFLICT, 409, "幂等键已用于不同管理意图");
        }
        return rows.stream().findFirst();
    }
    public long saveReceipt(long actor, String key, String fingerprint, Object response, Instant now) {
        return jdbc.queryForObject("INSERT INTO m3_admin_receipts(operator_id,idempotency_key,"
                        + "request_fingerprint,response,created_at) VALUES (?,?,?,?::jsonb,?) RETURNING id",
                Long.class, actor, key, fingerprint, encode(response), now.atOffset(ZoneOffset.UTC));
    }
    public void saveCoverage(Coverage row, Instant now) {
        jdbc.update("INSERT INTO m3_repairers(user_id,enabled,categories,room_ids,updated_at)"
                        + " VALUES (?,?,?::jsonb,?::jsonb,?) ON CONFLICT(user_id) DO UPDATE SET"
                        + " enabled=excluded.enabled,categories=excluded.categories,room_ids=excluded.room_ids,"
                        + " updated_at=excluded.updated_at",
                row.userId(), row.enabled(), encode(row.categories()), encode(row.roomIds()), now.atOffset(ZoneOffset.UTC));
    }
    public List<Coverage> coverages() {
        return jdbc.query("SELECT user_id,enabled,categories::text,room_ids::text FROM m3_repairers ORDER BY user_id",
                (rs, n) -> new Coverage(rs.getLong(1), rs.getBoolean(2),
                        decodeList(rs.getString(3), String.class), decodeList(rs.getString(4), Long.class)));
    }
    public <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (Exception invalid) { throw new IllegalStateException("管理回执无法读取", invalid); }
    }
    public String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception invalid) { throw new IllegalStateException("管理快照无法保存", invalid); }
    }
    private <T> List<T> decodeList(String value, Class<T> type) {
        try { return json.readValue(value, json.getTypeFactory().constructCollectionType(List.class, type)); }
        catch (Exception invalid) { throw new IllegalStateException("维修覆盖无法读取", invalid); }
    }
}
