package org.shelterconnect.api;

import java.sql.*;
import java.util.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;

@Tag("postgres")
class PublicShelterPostgresTest {
    Connection db;final JsonMapper json=new JsonMapper();
    UUID actor,scope,permission,token;String care,other;
    @BeforeAll static void migrate() throws Exception {SchemaMigrationTest.migratePostgres();}
    @BeforeEach void fixture() throws Exception {
        db=DriverManager.getConnection(System.getenv("TEST_DB_URL"),System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"));db.setAutoCommit(false);
        actor=UUID.randomUUID();scope=UUID.randomUUID();permission=UUID.randomUUID();token=UUID.randomUUID();
        care=PublicRegistrationPostgresTest.number();other=PublicRegistrationPostgresTest.number();
        exec("INSERT INTO shelter.app_users(id,display_name,auth_provider,auth_subject) VALUES (?,'목록 갱신 담당자','directory-test',?)",actor,UUID.randomUUID().toString());
        exec("INSERT INTO shelter.shelters(id,name,region,approval_status,reviewed_by,reviewed_at) VALUES (?,'관리 보호소','test','APPROVED',?,now())",scope,actor);
        exec("INSERT INTO shelter.shelter_memberships(user_id,shelter_id,role,status) VALUES (?,?,'STAFF','ACTIVE')",actor,scope);
        exec("INSERT INTO shelter.asset_source_permissions(id,shelter_id,source_key,source_kind,permission_note,derivatives_allowed,pixellab_allowed,auto_generate,recorded_by) VALUES (?,?,'public-api-auto-v1','SHELTER','테스트 자동 수집 허가',true,true,false,?)",permission,scope,actor);
        exec("UPDATE shelter.public_import_control SET enabled=true,permission_id=?,lease_token=NULL,lease_until=NULL",permission);
        exec("UPDATE shelter.public_shelter_sync_control SET lease_token=?,lease_until=now()+interval '15 minutes',next_run_at=now()",token);
    }
    @AfterEach void rollback() throws Exception {if(db!=null){db.rollback();db.close();}}
    void exec(String sql,Object... args) throws SQLException {try(var stmt=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)stmt.setObject(i+1,args[i]);stmt.execute();}}
    String one(String sql,Object... args) throws SQLException {try(var stmt=db.prepareStatement(sql)){for(int i=0;i<args.length;i++)stmt.setObject(i+1,args[i]);try(var rs=stmt.executeQuery()){assertThat(rs.next()).isTrue();return rs.getString(1);}}}
    String records(String... pairs) {
        var rows=json.createArrayNode();for(int i=0;i<pairs.length;i+=2)rows.addObject().put("careRegNo",pairs[i]).put("careNm",pairs[i+1]).put("orgNm","서울특별시").putArray("jurisdictions");
        return rows.toString();
    }
    void lease() throws SQLException {exec("UPDATE shelter.public_shelter_sync_control SET lease_token=?,lease_until=now()+interval '15 minutes'",token);}
    String apply(String records) throws SQLException {return one("SELECT shelter.refresh_public_shelters(?,'directory-test',?::jsonb)::text",token,records);}
    void runtime() throws SQLException {exec("SET LOCAL ROLE shelter_runtime");}
    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="PUBLIC_SHELTER_CAPTURE",matches=".+")
    void capturedGovernmentDirectoryIsStoredOnceWithMapsAndNoAnimalChanges() throws Exception {
        var file=java.nio.file.Path.of(System.getenv("PUBLIC_SHELTER_CAPTURE")).resolveSibling("normalized-shelters.json");
        String records=java.nio.file.Files.readString(file);var rows=json.readTree(records);
        int dogs=Integer.parseInt(one("SELECT count(*) FROM shelter.dogs"));runtime();
        assertThat(json.readTree(apply(records)).path("shelters").asInt()).isEqualTo(rows.size());
        assertThat(one("SELECT count(*) FROM shelter.dogs")).isEqualTo(Integer.toString(dogs));
        assertThat(one("SELECT count(*) FROM shelter.public_shelter_sources WHERE care_reg_no IN (SELECT x->>'careRegNo' FROM jsonb_array_elements(?::jsonb) x)",records)).isEqualTo(Integer.toString(rows.size()));
        assertThat(one("SELECT count(*) FROM shelter.shelter_maps WHERE shelter_id IN (SELECT shelter_id FROM shelter.public_shelter_sources WHERE care_reg_no IN (SELECT x->>'careRegNo' FROM jsonb_array_elements(?::jsonb) x))",records)).isEqualTo(Integer.toString(rows.size()*3));
        exec("RESET ROLE");lease();runtime();assertThat(json.readTree(apply(records)).path("added").asInt()).isZero();
    }
    @Test void runtimeAddsOfficialSheltersPubliclyWithMapsButNoMembershipOrGeneration() throws Exception {
        runtime();var result=json.readTree(apply(records(care,"신규 보호소")));
        assertThat(result.path("added").asInt()).isEqualTo(1);
        assertThat(one("SELECT approval_status||':'||is_public::text FROM shelter.shelters WHERE public_care_reg_no=?",care)).isEqualTo("APPROVED:true");
        assertThat(one("SELECT reviewed_by::text FROM shelter.shelters WHERE public_care_reg_no=?",care)).isEqualTo(actor.toString());
        assertThat(one("SELECT count(*) FROM shelter.shelter_maps m JOIN shelter.shelters s ON s.id=m.shelter_id WHERE s.public_care_reg_no=?",care)).isEqualTo("3");
        assertThat(one("SELECT count(*) FROM shelter.shelter_memberships m JOIN shelter.shelters s ON s.id=m.shelter_id WHERE s.public_care_reg_no=?",care)).isEqualTo("0");
        assertThat(one("SELECT count(*) FROM shelter.dogs d JOIN shelter.shelters s ON s.id=d.shelter_id WHERE s.public_care_reg_no=?",care)).isEqualTo("0");
    }
    @Test void refreshPreservesExistingIdentityPrivateReviewContactCoordinatesAndMapChoice() throws Exception {
        UUID saved=UUID.randomUUID();
        exec("INSERT INTO shelter.shelters(id,name,region,address,contact_phone,latitude,longitude,public_care_reg_no,approval_status,is_public,map_key) VALUES (?,'과거 명칭','정확한 지역','기존 주소','02-000-0000',37.5,127.1,?,'SUSPENDED',false,'operator-map')",saved,care);
        runtime();var first=json.readTree(apply(records(care,"현재 보호소")));
        assertThat(first.path("added").asInt()).isZero();assertThat(first.path("renamed").asInt()).isEqualTo(1);
        assertThat(one("SELECT id::text FROM shelter.shelters WHERE public_care_reg_no=?",care)).isEqualTo(saved.toString());
        assertThat(one("SELECT name||'|'||region||'|'||address||'|'||contact_phone||'|'||map_key||'|'||approval_status||'|'||is_public::text FROM shelter.shelters WHERE id=?",saved))
            .isEqualTo("현재 보호소|정확한 지역|기존 주소|02-000-0000|operator-map|SUSPENDED|false");
        assertThat(one("SELECT latitude::text||','||longitude::text FROM shelter.shelters WHERE id=?",saved)).isEqualTo("37.500000,127.100000");
        exec("RESET ROLE");lease();runtime();var second=json.readTree(apply(records(care,"현재 보호소")));
        assertThat(second.path("added").asInt()).isZero();assertThat(second.path("renamed").asInt()).isZero();
        assertThat(one("SELECT count(*) FROM shelter.public_shelter_sources WHERE care_reg_no=?",care)).isEqualTo("1");
    }
    @Test void missingSheltersAreKeptAndACompleteRefreshMakesDiscoveryDue() throws Exception {
        exec("INSERT INTO shelter.shelters(name,region,public_care_reg_no) VALUES ('이전 목록 보호소','test',?)",other);
        exec("UPDATE shelter.public_import_control SET care_cursor='999999999999999',page_no=6,next_scan_at=now()+interval '6 hours'");
        runtime();apply(records(care,"발견 보호소"));
        assertThat(one("SELECT count(*) FROM shelter.shelters WHERE public_care_reg_no=?",other)).isEqualTo("1");
        assertThat(one("SELECT care_cursor||':'||page_no FROM shelter.public_import_control")).isEqualTo(":1");
        assertThat(one("SELECT last_success_at IS NOT NULL AND last_error IS NULL FROM shelter.public_shelter_sync_control")).isEqualTo("t");
    }
    @Test void freshAnimalSourcesUpdateAddressAndPhoneWithoutPublishingOrMovingTheDog() throws Exception {
        UUID dog=UUID.randomUUID(),saved=UUID.randomUUID();String animal=PublicRegistrationPostgresTest.number();
        exec("INSERT INTO shelter.shelters(id,name,region,public_care_reg_no) VALUES (?,'목록 이름','서울특별시',?)",saved,care);
        exec("INSERT INTO shelter.dogs(id,shelter_id,name,avatar_key) VALUES (?,?,'원본 강아지','fixture')",dog,saved);
        String record=json.createObjectNode().put("careRegNo",care).put("desertionNo",animal).put("careNm","공공 최신 이름").put("orgNm","서울특별시 강남구").put("careAddr","최신 주소").put("careTel","02-111-2222").toString();
        exec("INSERT INTO shelter.public_animal_sources(dog_id,animal_id,shelter_id,care_reg_no,source_record,fetched_at) VALUES (?,?,?,?,?::jsonb,now())",dog,animal,saved,care,record);
        runtime();one("SELECT shelter.refresh_public_shelter_details(?)",dog);
        assertThat(one("SELECT address||':'||contact_phone FROM shelter.shelters WHERE id=?",saved)).isEqualTo("최신 주소:02-111-2222");
        assertThat(one("SELECT shelter_id::text||':'||is_public::text FROM shelter.dogs WHERE id=?",dog)).isEqualTo(saved+":false");
        assertThat(one("SELECT approval_status||':'||is_public::text FROM shelter.shelters WHERE id=?",saved)).isEqualTo("PENDING:false");
    }
    @Test void revokedPermissionWrongIssuerExpiredLeaseAndInvalidSnapshotsCannotApproveShelters() throws Exception {
        exec("UPDATE shelter.asset_source_permissions SET revoked_at=now() WHERE id=?",permission);
        var save=db.setSavepoint();runtime();assertThatThrownBy(()->apply(records(care,"금지"))).hasMessageContaining("PUBLIC_SHELTER_PERMISSION_REQUIRED");db.rollback(save);
        exec("UPDATE shelter.asset_source_permissions SET revoked_at=NULL WHERE id=?",permission);
        save=db.setSavepoint();runtime();assertThatThrownBy(()->one("SELECT shelter.refresh_public_shelters(?,'another-issuer',?::jsonb)",token,records(care,"금지"))).hasMessageContaining("PUBLIC_SHELTER_PERMISSION_REQUIRED");db.rollback(save);
        exec("UPDATE shelter.public_shelter_sync_control SET lease_until=now()-interval '1 second'");
        save=db.setSavepoint();runtime();assertThatThrownBy(()->apply(records(care,"금지"))).hasMessageContaining("PUBLIC_SHELTER_LEASE_LOST");db.rollback(save);lease();
        for(String input:List.of("[]",records(care,"첫째",care,"중복"),records("not-a-code","잘못된 보호소"))) {
            save=db.setSavepoint();runtime();assertThatThrownBy(()->apply(input)).hasMessageContaining("PUBLIC_SHELTER_INVALID");db.rollback(save);
            assertThat(one("SELECT count(*) FROM shelter.public_shelter_sources WHERE care_reg_no=?",care)).isEqualTo("0");
        }
    }
}
