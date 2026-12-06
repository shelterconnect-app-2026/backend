package org.shelterconnect.api;

import java.sql.*;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

@Tag("postgres")
class PublicImportPriorityUpgradePostgresTest {
    @ParameterizedTest @ValueSource(booleans={true,false})
    void v36ChangesDiscoveryWithoutChangingPermissionSwitchLeaseItemsOrSavedDogs(boolean enabled) throws Exception {
        SchemaMigrationTest.migratePostgres();
        String base=System.getenv("TEST_DB_URL"),user=System.getenv("TEST_DB_USERNAME"),password=System.getenv("TEST_DB_PASSWORD");
        org.shelterconnect.sample.SampleDataLoader.validateTarget(base);
        if(!base.endsWith("/shelter_test"))throw new IllegalArgumentException("Use disposable shelter_test");
        String database="shelter_priority_upgrade_"+UUID.randomUUID().toString().replace("-","");
        String url=base.substring(0,base.lastIndexOf('/')+1)+database;
        try(var admin=DriverManager.getConnection(base,user,password);var ddl=admin.createStatement()) {
            ddl.execute("CREATE DATABASE "+database);
            try {
                Flyway.configure().dataSource(url,user,password).schemas("shelter").defaultSchema("shelter").target("35").load().migrate();
                try(var connection=DriverManager.getConnection(url,user,password);var sql=connection.createStatement()) {
                    sql.execute("INSERT INTO shelter.app_users(id,display_name) VALUES ('11111111-1111-4111-8111-111111111111','검증 담당자')");
                    sql.execute("INSERT INTO shelter.shelters(id,name,region) VALUES ('22222222-2222-4222-8222-222222222222','보존할 보호소','테스트')");
                    sql.execute("INSERT INTO shelter.dogs(shelter_id,name,avatar_key) VALUES ('22222222-2222-4222-8222-222222222222','기존 강아지','preserve-sprite')");
                    sql.execute("INSERT INTO shelter.asset_source_permissions(id,shelter_id,source_key,source_kind,permission_note,recorded_by) VALUES ('33333333-3333-4333-8333-333333333333','22222222-2222-4222-8222-222222222222','public-api-auto-v1','SHELTER','테스트','11111111-1111-4111-8111-111111111111')");
                    sql.execute("UPDATE shelter.public_import_control SET enabled="+enabled+",permission_id='33333333-3333-4333-8333-333333333333',daily_limit=0,care_cursor='345472202300001',page_no=9,scan_date='2026-11-01',lease_token='44444444-4444-4444-8444-444444444444',lease_until=now()+interval '10 minutes',last_error='IMPORT_TEST_PRESERVED'");
                    for(int i=0;i<4;i++)sql.execute("INSERT INTO shelter.public_import_items(animal_id,permission_id,source_record,stage,checkpoint) VALUES ('"+(442418202600100L+i)+"','33333333-3333-4333-8333-333333333333','{\"happenDt\":\"20261101\"}','"+new String[]{"DISCOVERED","REGISTERED","FAILED","PUBLISHED"}[i]+"','{\"preserve\":true}')");
                    String items=value(sql,"SELECT jsonb_agg(to_jsonb(i) ORDER BY animal_id)::text FROM shelter.public_import_items i");
                    String lease=value(sql,"SELECT lease_until::text FROM shelter.public_import_control");
                    var after=Flyway.configure().dataSource(url,user,password).schemas("shelter").defaultSchema("shelter").load();
                    assertThat(after.migrate().migrationsExecuted).isEqualTo(1);assertThat(after.migrate().migrationsExecuted).isZero();
                    assertThat(value(sql,"SELECT jsonb_agg(to_jsonb(i) ORDER BY animal_id)::text FROM shelter.public_import_items i")).isEqualTo(items);
                    assertThat(value(sql,"SELECT enabled::text||'|'||daily_limit||'|'||permission_id::text||'|'||lease_token::text||'|'||last_error FROM shelter.public_import_control"))
                        .isEqualTo(enabled+"|0|33333333-3333-4333-8333-333333333333|44444444-4444-4444-8444-444444444444|IMPORT_TEST_PRESERVED");
                    assertThat(value(sql,"SELECT lease_until::text FROM shelter.public_import_control")).isEqualTo(lease);
                    assertThat(value(sql,"SELECT (scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date AND scan_anchor=scan_date AND page_no=1 AND next_priority_refresh_at>now())::text FROM shelter.public_import_control")).isEqualTo("true");
                    assertThat(value(sql,"SELECT name||'|'||avatar_key||'|'||is_public::text FROM shelter.dogs")).isEqualTo("기존 강아지|preserve-sprite|false");
                    assertThat(value(sql,"SELECT has_table_privilege('anon','shelter.public_import_items','SELECT')::text||'|'||has_table_privilege('authenticated','shelter.public_import_control','UPDATE')::text")).isEqualTo("false|false");
                }
            } finally {ddl.execute("DROP DATABASE "+database);}
        }
    }
    String value(Statement statement,String query) throws SQLException {
        try(var rows=statement.executeQuery(query)){rows.next();return rows.getString(1);}
    }
}
