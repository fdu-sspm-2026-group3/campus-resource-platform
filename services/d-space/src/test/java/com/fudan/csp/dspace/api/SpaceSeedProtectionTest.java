package com.fudan.csp.dspace.api;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.testcontainers.containers.PostgreSQLContainer;
import static org.assertj.core.api.Assertions.assertThat;

class SpaceSeedProtectionTest extends ManagementHttpFixture {
    @Autowired Flyway configured;
    @TempDir Path temporary;

    private Path scripts(String directory, boolean baseline, int round) throws Exception {
        Path target=Files.createDirectory(temporary.resolve(directory));
        for(var resource:new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/*.sql")) {
            String name=resource.getFilename();
            if(baseline && name.startsWith("V") && Integer.parseInt(name.split("__")[0].substring(1))>6) continue;
            String body=new String(resource.getInputStream().readAllBytes(),StandardCharsets.UTF_8);
            if(round>0 && name.equals("R__seed_space.sql")) body+="\n-- protection acceptance round "+round+" "+UUID.randomUUID()+"\n";
            Files.writeString(target.resolve(name),body,StandardCharsets.UTF_8);
        }
        return target;
    }
    private Flyway flyway(Path location,String url,String user,String password) {
        return Flyway.configure().dataSource(url,user,password).locations("filesystem:"+location)
                .callbacks(configured.getConfiguration().getCallbacks()).cleanDisabled(true).load();
    }
    private void replay(int round) throws Exception {
        var replay=flyway(scripts("round-"+round,false,round),PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
        assertThat(replay.migrate().migrationsExecuted).isEqualTo(1);
        assertThat(replay.migrate().migrationsExecuted).isZero();
    }
    @Test void req_p_023_seedReplayPreservesChangedWindowAndClearedRules() throws Exception {
        long room=jdbc.queryForObject("SELECT min(id) FROM room",Long.class);
        jdbc.update("UPDATE room_weekly_open_window SET start_minute=600 WHERE id="
                +"(SELECT min(id) FROM room_weekly_open_window WHERE room_id=?)",room);
        int windows=jdbc.queryForObject("SELECT count(*) FROM room_weekly_open_window",Integer.class);
        replay(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_weekly_open_window",Integer.class)).isEqualTo(windows);
        var body=(ObjectNode)JSON.readTree(roomBody());
        body.put("name","图书馆一层自习室"); body.put("location","图书馆1层"); body.putArray("weeklyOpenWindows");
        expect(call("PUT","/api/d/space/v2/rooms/"+room,body.toString(),key),200);
        replay(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_weekly_open_window WHERE room_id=? AND deleted_at IS NULL",
                Integer.class,room)).isZero();
    }
    @Test void req_p_023_seedReplayPreservesRoomRenameAndGlobalRegistrationAndManagementCanStillWrite() throws Exception {
        long room=jdbc.queryForObject("SELECT min(id) FROM room",Long.class);
        long seat=jdbc.queryForObject("SELECT min(id) FROM seat WHERE room_id=?",Long.class,room);
        String legacy=jdbc.queryForObject("SELECT seat_no FROM seat WHERE id=?",String.class,seat);
        String number="R"+room+"-"+legacy+"-"+UUID.randomUUID();
        var saved=expect(call("PUT","/api/d/space/v2/seats/"+seat,
                "{\"seatNo\":\""+number+"\",\"powerSocketType\":\"RAIL\",\"active\":false}",key),200);
        assertThat(saved.path("legacySeatNo").asText()).isEqualTo(legacy);
        var body=(ObjectNode)JSON.readTree(roomBody()); body.put("name","管理员重新命名"); body.put("roomType","LAB");
        expect(call("PUT","/api/d/space/v2/rooms/"+room,body.toString(),key),200);
        int rooms=jdbc.queryForObject("SELECT count(*) FROM room",Integer.class);
        int seats=jdbc.queryForObject("SELECT count(*) FROM seat",Integer.class);
        replay(1); replay(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room",Integer.class)).isEqualTo(rooms);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat",Integer.class)).isEqualTo(seats);
        assertThat(jdbc.queryForObject("SELECT global_seat_no FROM seat WHERE id=?",String.class,seat)).isEqualTo(number);
        assertThat(jdbc.queryForObject("SELECT active FROM seat WHERE id=?",Boolean.class,seat)).isFalse();
        assertThat(expect(call("GET","/api/d/space/v2/consumer/rooms/"+room,null,null),200).path("type").asText()).isEqualTo("LAB");
        body.put("name","再次管理维护");
        expect(call("PUT","/api/d/space/v2/rooms/"+room,body.toString(),UUID.randomUUID().toString()),200);
    }
    @Test void req_p_022_v6UpgradeRetainsEditedDataAndEmptyInitialSeedRemainsComplete() throws Exception {
        try(var upgrade=new PostgreSQLContainer<>("postgres:16-alpine")) {
            upgrade.start();
            var baseline=flyway(scripts("baseline",true,0),upgrade.getJdbcUrl(),upgrade.getUsername(),upgrade.getPassword());
            baseline.migrate();
            var db=new org.springframework.jdbc.core.JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    upgrade.getJdbcUrl(),upgrade.getUsername(),upgrade.getPassword()));
            db.update("UPDATE room_weekly_open_window SET start_minute=600 WHERE id=(SELECT min(id) FROM room_weekly_open_window)");
            var latest=flyway(scripts("upgrade",false,1),upgrade.getJdbcUrl(),upgrade.getUsername(),upgrade.getPassword());
            latest.migrate();
            assertThat(db.queryForObject("SELECT count(*) FROM room_weekly_open_window",Integer.class)).isEqualTo(21);
            assertThat(db.queryForObject("SELECT count(*) FROM room_weekly_open_window WHERE start_minute=600",Integer.class)).isEqualTo(1);
            assertThat(latest.migrate().migrationsExecuted).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room",Integer.class)).isGreaterThanOrEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM seat",Integer.class)).isGreaterThanOrEqualTo(9);
    }
    @Test void req_p_023_guardMarkerRollsBackWithFailedSeedAndAutocommitIsRejected() throws Exception {
        var guard=java.util.Arrays.stream(configured.getConfiguration().getCallbacks())
                .filter(callback -> callback.getCallbackName().equals("preserve-original-space-seed")).findFirst().orElseThrow();
        try(var connection=java.sql.DriverManager.getConnection(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword())) {
            var context=(org.flywaydb.core.api.callback.Context)java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(),new Class[]{org.flywaydb.core.api.callback.Context.class},
                    (proxy,method,args) -> method.getName().equals("getConnection")?connection:null);
            connection.setAutoCommit(false);
            guard.handle(org.flywaydb.core.api.callback.Event.BEFORE_EACH_MIGRATE,context);
            try(var statement=connection.createStatement()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> statement.execute("SELECT 1/0"))
                        .isInstanceOf(java.sql.SQLException.class);
                connection.rollback();
                try(var result=statement.executeQuery("SELECT current_setting('csp.original_space_seed',true)")) {
                    result.next(); assertThat(result.getString(1)).isNotEqualTo("on");
                }
            }
            connection.setAutoCommit(true);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    guard.handle(org.flywaydb.core.api.callback.Event.BEFORE_EACH_MIGRATE,context))
                    .isInstanceOf(org.flywaydb.core.api.FlywayException.class);
        }
    }
}
