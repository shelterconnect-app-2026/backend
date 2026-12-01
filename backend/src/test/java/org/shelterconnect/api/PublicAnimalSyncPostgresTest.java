package org.shelterconnect.api;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.shelterconnect.api.management.PublicAnimalSyncStore;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;

@Tag("postgres")
class PublicAnimalSyncPostgresTest {
    static JdbcTemplate jdbc;static PublicAnimalSyncStore store;static TransactionTemplate tx;
    UUID dog,shelter,user,session;String animal,care;
    // Always include sub-microsecond digits, even on macOS clocks that only return microseconds.
    final Instant start=Instant.now().minus(Duration.ofDays(3)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).plusNanos(123456789);
    @BeforeAll static void setup() throws Exception {
        SchemaMigrationTest.migratePostgres();
        var ds=new DriverManagerDataSource(System.getenv("TEST_DB_URL"),System.getenv("TEST_DB_USERNAME"),System.getenv("TEST_DB_PASSWORD"));
        jdbc=new JdbcTemplate(ds);var manager=new DataSourceTransactionManager(ds);
        store=new PublicAnimalSyncStore(JdbcClient.create(ds),manager);tx=new TransactionTemplate(manager);
    }
    @BeforeEach void fixture() {
        dog=UUID.randomUUID();shelter=UUID.randomUUID();user=UUID.randomUUID();session=UUID.randomUUID();
        animal=PublicRegistrationPostgresTest.number();care=PublicRegistrationPostgresTest.number();
        jdbc.update("INSERT INTO shelter.app_users(id,display_name) VALUES (?,'sync test')",user);
        jdbc.update("INSERT INTO shelter.shelters(id,name,region,approval_status,reviewed_by,reviewed_at,is_public) VALUES (?,'sync shelter','test','APPROVED',?,now(),true)",shelter,user);
        jdbc.update("INSERT INTO shelter.dogs(id,shelter_id,name,avatar_key,is_public,adoption_status) VALUES (?,?,'sync dog','saved-sprite',true,'AVAILABLE')",dog,shelter);
        jdbc.update("INSERT INTO shelter.public_animal_sources(dog_id,animal_id,shelter_id,care_reg_no,source_record,fetched_at) VALUES (?,?,?,?,CAST(? AS jsonb),now())",dog,animal,shelter,care,record("보호중").toString());
        jdbc.update("INSERT INTO shelter.chat_sessions(id,user_id,dog_id) VALUES (?,?,?)",session,user,dog);
    }
    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM shelter.public_animal_sync_events WHERE dog_id=?",dog);
        jdbc.update("DELETE FROM shelter.public_animal_sources WHERE dog_id=?",dog);
        jdbc.update("DELETE FROM shelter.chat_sessions WHERE id=?",session);
        jdbc.update("DELETE FROM shelter.dogs WHERE id=?",dog);
        jdbc.update("DELETE FROM shelter.shelters WHERE id=?",shelter);
        jdbc.update("DELETE FROM shelter.app_users WHERE id=?",user);
    }
    ObjectNode record(String state) {return new JsonMapper().createObjectNode().put("desertionNo",animal).put("careRegNo",care).put("processState",state).put("happenDt","20261015");}
    PublicAnimalSyncStore.Work claim() {
        jdbc.update("UPDATE shelter.public_animal_sources SET next_check_at=now()-interval '1 second' WHERE dog_id=?",dog);
        return store.claim();
    }
    boolean visible() {return jdbc.queryForObject("SELECT is_public FROM shelter.dogs WHERE id=?",Boolean.class,dog);}
    String state() {return jdbc.queryForObject("SELECT sync_status FROM shelter.public_animal_sources WHERE dog_id=?",String.class,dog);}
    int missing() {return jdbc.queryForObject("SELECT missing_count FROM shelter.public_animal_sources WHERE dog_id=?",Integer.class,dog);}
    void finish(String status,Instant time) {store.finish(claim(),status==null?null:record(status),null,time);}
    @Test void endedDogIsHiddenButSpriteIdentityAndConversationSurvive() {
        var catalog=new org.shelterconnect.api.catalog.CatalogRepository(JdbcClient.create(jdbc.getDataSource()));
        assertThat(catalog.dogs(shelter,null,10)).hasSize(1);
        finish("종료(입양)",Instant.now());
        assertThat(catalog.dogs(shelter,null,10)).isEmpty();
        assertThat(catalog.dog(dog)).isEmpty();
        assertThat(visible()).isFalse();assertThat(state()).isEqualTo("ENDED");
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("ADOPTED");
        assertThat(jdbc.queryForObject("SELECT avatar_key FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("saved-sprite");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.chat_sessions WHERE id=?",Integer.class,session)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT outcome FROM shelter.public_animal_sync_events WHERE dog_id=?",String.class,dog)).isEqualTo("ENDED");
    }
    @Test void returnedDogIsPausedAndDirectPublicationIsBlockedEvenForStaleClients() {
        finish("종료(반환)",Instant.now());
        assertThat(visible()).isFalse();
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("PAUSED");
        assertThatThrownBy(()->jdbc.update("UPDATE shelter.dogs SET is_public=true WHERE id=?",dog)).hasMessageContaining("PUBLIC_SOURCE_NOT_ACTIVE");
    }
    @Test void missingRequiresThreeObservationsOverAtLeast24Hours() {
        finish(null,start);finish(null,start.plusSeconds(6*3600));finish(null,start.plusSeconds(12*3600));
        assertThat(visible()).isTrue();assertThat(missing()).isEqualTo(3);
        finish(null,start.plusSeconds(24*3600));
        assertThat(visible()).isFalse();assertThat(state()).isEqualTo("MISSING");
    }
    @Test void threeWellSpacedMissingResponsesHideTheDog() {
        finish(null,start);finish(null,start.plusSeconds(12*3600));finish(null,start.plusSeconds(24*3600));
        assertThat(visible()).isFalse();assertThat(missing()).isEqualTo(3);
    }
    @Test void transientFailureDoesNotCountAsMissingOrOverwriteTheSourceSnapshot() {
        finish(null,start);
        store.finish(claim(),null,"PUBLIC_SOURCE_UNAVAILABLE",Instant.now());
        assertThat(missing()).isEqualTo(1);assertThat(visible()).isTrue();
        assertThat(jdbc.queryForObject("SELECT source_record->>'processState' FROM shelter.public_animal_sources WHERE dog_id=?",String.class,dog)).isEqualTo("보호중");
        assertThat(jdbc.queryForObject("SELECT last_error FROM shelter.public_animal_sources WHERE dog_id=?",String.class,dog)).isEqualTo("PUBLIC_SOURCE_UNAVAILABLE");
    }
    @Test void foundDogResetsAbsenceAndRecoveryDoesNotRepublishOrUndoManualPause() {
        finish(null,start);finish(null,start.plusSeconds(12*3600));finish(null,start.plusSeconds(24*3600));
        finish("보호중",Instant.now());
        assertThat(state()).isEqualTo("ACTIVE");assertThat(missing()).isZero();assertThat(visible()).isFalse();
        jdbc.update("UPDATE shelter.dogs SET is_public=true WHERE id=?",dog);
        assertThat(visible()).isTrue();
    }
    @Test void governmentProtectionDoesNotOverrideManualAdoptionOrPrivateSetting() {
        jdbc.update("UPDATE shelter.dogs SET is_public=false,adoption_status='ADOPTED' WHERE id=?",dog);
        finish("보호중",Instant.now());
        assertThat(visible()).isFalse();
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("ADOPTED");
    }
    @Test void missingNeverLosesAnAdoptionButAnExplicitCorrectedEndStateIsReflected() {
        finish("종료(입양)",start);
        finish(null,start);finish(null,start.plusSeconds(12*3600));finish(null,start.plusSeconds(24*3600));
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("ADOPTED");
        finish("종료(반환)",Instant.now());
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog)).isEqualTo("PAUSED");
    }
    @Test void shelterTransferRequiresReviewAndDoesNotSilentlyMovePermissions() {
        store.finish(claim(),record("보호중").put("careRegNo","999999999999999"),null,Instant.now());
        assertThat(state()).isEqualTo("SHELTER_CHANGED");assertThat(visible()).isFalse();
        assertThat(jdbc.queryForObject("SELECT shelter_id FROM shelter.dogs WHERE id=?",UUID.class,dog)).isEqualTo(shelter);
    }
    @Test void staleClaimCannotApplyAfterRelinkingOrLeaseExpiry() {
        var work=claim();jdbc.update("UPDATE shelter.public_animal_sources SET linked_at=now()+interval '1 second' WHERE dog_id=?",dog);
        store.finish(work,record("종료(입양)"),null,Instant.now());assertThat(visible()).isTrue();
        work=claim();jdbc.update("UPDATE shelter.public_animal_sources SET sync_lease_until=now()-interval '1 second' WHERE dog_id=?",dog);
        store.finish(work,record("종료(반환)"),null,Instant.now());assertThat(visible()).isTrue();
    }
    @Test void sourceIsClaimedOnlyOnceAndCanBeRecoveredAfterCrash() {
        var first=claim();assertThat(first).isNotNull();assertThat(first.happenedOn()).isEqualTo("20261015");assertThat(store.claim()).isNull();
        jdbc.update("UPDATE shelter.public_animal_sources SET sync_lease_until=now()-interval '1 second' WHERE dog_id=?",dog);
        var second=claim();assertThat(second.token()).isNotEqualTo(first.token());
        store.finish(first,record("종료(입양)"),null,Instant.now());assertThat(visible()).isTrue();
        store.finish(second,record("공고중"),null,Instant.now());assertThat(state()).isEqualTo("ACTIVE");
    }
    @Test void runtimeRoleCanPollAndRecordEventsWithoutDeletingBusinessData() {
        tx.executeWithoutResult(status->{
            jdbc.execute("SET LOCAL ROLE shelter_runtime");
            store.finish(claim(),record("종료(반환)"),null,Instant.now());
        });
        assertThat(visible()).isFalse();assertThat(state()).isEqualTo("ENDED");
    }
}
