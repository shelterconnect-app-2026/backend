package org.shelterconnect.api;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.shelterconnect.api.asset.*;
import org.shelterconnect.api.auth.*;
import org.shelterconnect.api.behavior.BehaviorSuggestionProvider;
import org.shelterconnect.api.importing.*;
import org.shelterconnect.api.management.PublicAnimalClient;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@Tag("postgres")
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@SpringBootTest(properties={"app.assets.enabled=true","app.assets.api-key=test-key","app.assets.storage-secret=sb_secret_testing",
    "app.ai.enabled=true","app.ai.api-key=test-key","app.assets.visual-warnings-only=true","app.public-sync.enabled=false"})
@ActiveProfiles("test") @Import(JwtTestConfiguration.class)
class PublicImportPostgresTest {
    @Autowired org.springframework.test.web.servlet.MockMvc mvc;@Autowired org.springframework.transaction.PlatformTransactionManager transactions;@Autowired JdbcTemplate jdbc;@Autowired JsonMapper json;@Autowired JwtTestSupport tokens;
    @Autowired org.shelterconnect.api.behavior.BehaviorSuggestionRunner behaviorRunner;@Autowired StyledAssetWorker assetWorker;@Autowired PublicImportStore store;@Autowired PublicImportWorker worker;@Autowired StyledAssetStore assets;
    @MockitoBean PublicAnimalClient government;@MockitoBean PublicImportPhotoClient photoClient;
    @MockitoBean PhotoAppearanceProvider appearance;@MockitoBean AssetStorage storage;@MockitoBean BehaviorSuggestionProvider suggestions;
    UUID actor,subject,scope,shelter,permission;String care,animal;ObjectNode record;
    @BeforeAll static void migrate() throws Exception {SchemaMigrationTest.migratePostgres();}
    @BeforeEach void setup() throws Exception {
        actor=UUID.randomUUID();subject=UUID.randomUUID();scope=UUID.randomUUID();shelter=UUID.randomUUID();permission=UUID.randomUUID();
        care=PublicRegistrationPostgresTest.number();animal=PublicRegistrationPostgresTest.number();
        jdbc.update("INSERT INTO shelter.app_users(id,display_name,auth_provider,auth_subject) VALUES (?,'자동화 테스트 담당자',?,?)",actor,tokens.properties.providerKey(),subject.toString());
        jdbc.update("INSERT INTO shelter.shelters(id,name,region,approval_status,reviewed_by,reviewed_at,is_public) VALUES (?,'관리 범위','test','APPROVED',?,now(),false)",scope,actor);
        jdbc.update("INSERT INTO shelter.shelters(id,name,region,approval_status,reviewed_by,reviewed_at,is_public,public_care_reg_no) VALUES (?,'실제 보호소','test','APPROVED',?,now(),true,?)",shelter,actor,care);
        jdbc.update("INSERT INTO shelter.shelter_memberships(user_id,shelter_id,role,status) VALUES (?,?,'STAFF','ACTIVE')",actor,scope);
        jdbc.update("INSERT INTO shelter.asset_source_permissions(id,shelter_id,source_key,source_kind,permission_note,derivatives_allowed,pixellab_allowed,auto_generate,recorded_by) VALUES (?,?,'public-api-auto-v1','SHELTER','운영자 자동 수집 허가',true,true,false,?)",permission,scope,actor);
        jdbc.update("UPDATE shelter.public_import_control SET enabled=true,permission_id=?,daily_limit=10,lease_token=NULL,lease_until=NULL,care_cursor=?,page_no=1,scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date,scan_anchor=(now() AT TIME ZONE 'Asia/Seoul')::date,next_priority_refresh_at=now()+interval '6 hours',next_scan_at=now(),last_error=NULL",permission,care);
        record=json.createObjectNode().put("desertionNo",animal).put("upKindCd","417000").put("careRegNo",care).put("careNm","실제 보호소")
            .put("careAddr","강원특별자치도 춘천시 테스트 주소").put("orgNm","강원특별자치도 춘천시").put("careTel","033-000-0000")
            .put("happenDt",LocalDate.now(ZoneId.of("Asia/Seoul")).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE))
            .put("processState","보호중").put("popfile1","https://openapi.animal.go.kr/photo.jpg").put("specialMark","사나움").put("kindNm","[개] 믹스견");
        when(government.configured()).thenReturn(true);when(government.fetch(animal)).thenReturn(record);
        when(government.lookup(eq(animal),anyString())).thenReturn(record);
        when(government.discoverProtectedOn(any(),eq(1))).thenAnswer(call->new PublicAnimalClient.Page(
            call.getArgument(0).equals(LocalDate.parse(record.path("happenDt").asText(),java.time.format.DateTimeFormatter.BASIC_ISO_DATE))?List.of(record):List.of(),false));
        var image=new BufferedImage(32,32,BufferedImage.TYPE_INT_RGB);var bytes=new ByteArrayOutputStream();ImageIO.write(image,"png",bytes);
        when(photoClient.fetch(anyString())).thenReturn(bytes.toByteArray());
        when(suggestions.suggest(anyList())).thenAnswer(inv->{
            var observations=(List<BehaviorSuggestionProvider.Observation>)inv.getArgument(0);
            return json.valueToTree(Map.of("traits",List.of(Map.of("code","AGGRESSIVE","observationId",observations.getFirst().id(),"quote","사나움"))));
        });
    }
    @AfterEach void cleanup() {
        jdbc.update("UPDATE shelter.public_import_control SET enabled=false,permission_id=NULL,lease_token=NULL,lease_until=NULL");
        jdbc.update("DELETE FROM shelter.public_import_events WHERE animal_id IN (SELECT animal_id FROM shelter.public_import_items WHERE permission_id=?)",permission);
        jdbc.update("DELETE FROM shelter.public_import_items WHERE permission_id=?",permission);
        var dogs=jdbc.queryForList("SELECT id FROM shelter.dogs WHERE coalesce(management_shelter_id,shelter_id)=?",UUID.class,scope);
        for(UUID dog:dogs) {
            jdbc.update("DELETE FROM shelter.styled_asset_steps WHERE job_id IN (SELECT id FROM shelter.asset_jobs WHERE dog_id=?)",dog);
            jdbc.update("DELETE FROM shelter.asset_jobs WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.behavior_suggestions WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.dog_behavior_profiles WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.dog_observations WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.asset_photo_sources WHERE photo_id IN (SELECT id FROM shelter.dog_photos WHERE dog_id=?)",dog);
            jdbc.update("DELETE FROM shelter.photo_upload_requests WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.dog_photos WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.public_animal_sync_events WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.public_animal_sources WHERE dog_id=?",dog);
            jdbc.update("DELETE FROM shelter.dogs WHERE id=?",dog);
        }
        jdbc.update("DELETE FROM shelter.asset_source_permissions WHERE id=?",permission);
        jdbc.update("DELETE FROM shelter.shelter_memberships WHERE user_id=?",actor);
        jdbc.update("DELETE FROM shelter.shelters WHERE id IN (?,?)",scope,shelter);
        jdbc.update("DELETE FROM shelter.app_users WHERE id=?",actor);
    }
    void due(){jdbc.update("UPDATE shelter.public_import_items SET next_run_at=now() WHERE permission_id=?",permission);}
    void tick(){due();worker.tick();}
    String stage(){return jdbc.queryForObject("SELECT stage FROM shelter.public_import_items WHERE animal_id=?",String.class,animal);}
    UUID dog(){return jdbc.queryForObject("SELECT dog_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);}
    @Test void onlyOperatorsCanReadTheImportStatus() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/operations/public-import"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isUnauthorized());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/operations/public-import").header("Authorization","Bearer "+tokens.token(subject)))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
        jdbc.update("UPDATE shelter.app_users SET role='OPERATOR' WHERE id=?",actor);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/operations/public-import").header("Authorization","Bearer "+tokens.token(subject)))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.queue.control.dailyLimit").value(10))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.publicationMode").value("GENERATION_COMPLETE"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.approvalRequired").value(false))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.discoveryScope").value("RECENT_THREE_MONTHS_PROTECTED"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.lookbackMonths").value(3))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.generationOrder").value("NEWEST_RESCUE_FIRST"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.discoveryOrder").value("NATIONAL_RESCUE_DATE_DESC"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.queue.shelterSync").exists());
    }
    @Test void newSourceRunsThroughRealRegistrationPhotoEvidenceBehaviorAndOneNoTailJob() {
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status->{
            jdbc.execute("SET LOCAL ROLE shelter_runtime");
            for(int i=0;i<7;i++)tick();
        });
        assertThat(stage()).isEqualTo("QUEUED");
        UUID dog=dog();assertThat(jdbc.queryForObject("SELECT shelter_id FROM shelter.dogs WHERE id=?",UUID.class,dog)).isEqualTo(shelter);
        assertThat(jdbc.queryForObject("SELECT is_public FROM shelter.dogs WHERE id=?",Boolean.class,dog)).isFalse();
        UUID job=jdbc.queryForObject("SELECT job_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);
        var pack=assets.read(subject,dog,job);
        assertThat(pack.actionPlan()).contains("GROWL").doesNotContain("TAIL_WAG");
        assertThat(pack.qualityPolicy().path("visualWarnings").asText()).isEqualTo("visual-warnings-v1");
        assertThat(pack.qualityPolicy().path("publicationMode").asText()).isEqualTo("generation-complete-v1");
        assertThat(pack.steps()).hasSize(17);
        tick();tick();verify(suggestions,times(1)).suggest(anyList());verify(storage,times(1)).putPhoto(eq(dog),anyString(),any());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.asset_jobs WHERE dog_id=?",Integer.class,dog)).isEqualTo(1);
    }
    void queued() {for(int i=0;i<7;i++)tick();assertThat(stage()).isEqualTo("QUEUED");}
    void approvedFixture() {
        jdbc.update("UPDATE shelter.styled_asset_steps SET status='SUCCEEDED',result='{}'::jsonb WHERE job_id=(SELECT job_id FROM shelter.public_import_items WHERE animal_id=?)",animal);
        jdbc.update("UPDATE shelter.asset_jobs SET status='APPROVED',reviewed_by=?,reviewed_at=now() WHERE id=(SELECT job_id FROM shelter.public_import_items WHERE animal_id=?)",actor,animal);
        jdbc.update("UPDATE shelter.public_animal_sources SET sync_status='ACTIVE',checked_at=now(),last_error=NULL WHERE dog_id=?",dog());
    }
    @Test void previouslyPlayablePackRemainsCompatibleWithPublication() {
        queued();approvedFixture();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status->{
            jdbc.execute("SET LOCAL ROLE shelter_runtime");tick();
        });
        assertThat(stage()).isEqualTo("PUBLISHED");
        assertThat(jdbc.queryForObject("SELECT is_public FROM shelter.dogs WHERE id=?",Boolean.class,dog())).isTrue();
        assertThat(jdbc.queryForObject("SELECT adoption_status FROM shelter.dogs WHERE id=?",String.class,dog())).isEqualTo("AVAILABLE");
    }
    void generatedFixture() {
        UUID job=jdbc.queryForObject("SELECT job_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);
        var original=assets.read(subject,dog(),job);String sha="b".repeat(64),prefix=dog()+"/"+job+"/native-32/";
        jdbc.update("UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('photoPreparation',jsonb_build_object('status','READY','photoSha256',?)) WHERE id=?",sha,job);
        var base=json.createObjectNode();var keys=base.putObject("keys");var hashes=base.putObject("hashes");
        for(String d:List.of("south","north","east","west")){keys.put(d,prefix+"directions/"+d+".png");hashes.put(d,sha);}
        for(var step:original.steps()) {
            var result=base;
            if(!step.action().equals("BASE")) {
                result=json.createObjectNode().put("key",prefix+"sheets/"+step.label()+".png").put("sha256",sha).put("frameSize",40).put("frameCount",9).put("motionSeedSha256",sha);
                var frames=result.putArray("frameHashes");for(int i=0;i<9;i++)frames.add(sha);
            }
            jdbc.update("UPDATE shelter.styled_asset_steps SET status='SUCCEEDED',result=CAST(? AS jsonb),quality_report=NULL WHERE job_id=? AND label=?",result.toString(),job,step.label());
        }
        jdbc.update("UPDATE shelter.asset_jobs SET status='REVIEW',reviewed_by=NULL,reviewed_at=NULL,quality_approval=NULL,seed_review=NULL WHERE id=?",job);
        jdbc.update("UPDATE shelter.public_animal_sources SET sync_status='ACTIVE',checked_at=now(),last_error=NULL WHERE dog_id=?",dog());
    }
    @Test void completionPublishesWithoutAnyHumanOrAiApprovalAndPreservesWarnings() throws Exception {
        queued();generatedFixture();
        UUID job=jdbc.queryForObject("SELECT job_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);
        jdbc.update("UPDATE shelter.styled_asset_steps SET quality_report='{\"reviewStatus\":\"UNAVAILABLE\",\"qualityWarnings\":[{\"code\":\"OBSERVATION_UNCERTAIN\"}]}'::jsonb WHERE job_id=? AND action='BASE'",job);
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status->{
            jdbc.execute("SET LOCAL ROLE shelter_runtime");tick();
        });
        assertThat(stage()).isEqualTo("PUBLISHED");
        var delivered=assets.read(subject,dog(),job);
        assertThat(delivered.qualityApproval().path("approvalBasis").asText()).isEqualTo("GENERATION_COMPLETE_ONLY");
        assertThat(delivered.qualityApproval().path("approvalRequired").asBoolean(true)).isFalse();
        assertThat(delivered.seedReview().path("approvalRequired").asBoolean(true)).isFalse();
        assertThat(delivered.steps().getFirst().qualityReport().path("reviewStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(jdbc.queryForObject("SELECT reviewed_by IS NULL FROM shelter.asset_jobs WHERE id=?",Boolean.class,job)).isTrue();
        when(storage.sign(anyList())).thenAnswer(inv->{
            var links=new LinkedHashMap<String,String>();for(String key:(List<String>)inv.getArgument(0))links.put(key,"https://assets.example.invalid/"+key);return links;
        });
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/v1/dogs/"+dog()+"/assets?atlas=false"))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.mapDirections.DOWN.WALK.frameCount").value(9))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.baseUrl").isString())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.quality").doesNotExist());
        tick();assertThat(stage()).isEqualTo("PUBLISHED");verify(suggestions,times(1)).suggest(anyList());
    }
    @Test void aGeneratedBaseContinuesToMotionWithoutAReviewDecision() {
        queued();generatedFixture();
        UUID job=jdbc.queryForObject("SELECT job_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);
        var base=assets.read(subject,dog(),job).steps().getFirst().result();
        jdbc.update("UPDATE shelter.styled_asset_steps SET status='PENDING',result=NULL WHERE job_id=?",job);
        jdbc.update("UPDATE shelter.styled_asset_steps SET status='CHECKING' WHERE job_id=? AND action='BASE'",job);
        jdbc.update("UPDATE shelter.asset_jobs SET status='QUEUED',next_run_at=now() WHERE id=?",job);
        var work=assets.claim();assertThat(work).isNotNull();assets.success(work,base);
        var continued=assets.read(subject,dog(),job);
        assertThat(continued.status()).isEqualTo("QUEUED");
        assertThat(continued.seedReview().path("approvalRequired").asBoolean(true)).isFalse();
        assertThat(continued.steps().getFirst().qualityReport()).isNull();
        assertThat(continued.steps().subList(1,continued.steps().size())).allMatch(step->step.status().equals("PENDING"));
    }
    @Test void incompleteFilesAndUnknownProviderOutcomeAreNotPublished() {
        queued();generatedFixture();
        UUID job=jdbc.queryForObject("SELECT job_id FROM shelter.public_import_items WHERE animal_id=?",UUID.class,animal);
        jdbc.update("UPDATE shelter.styled_asset_steps SET status='PENDING',result=NULL WHERE job_id=? AND label='walk-south'",job);
        jdbc.update("UPDATE shelter.asset_jobs SET status='RUNNING' WHERE id=?",job);tick();
        assertThat(stage()).isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT is_public FROM shelter.dogs WHERE id=?",Boolean.class,dog())).isFalse();
        jdbc.update("UPDATE shelter.asset_jobs SET status='OUTCOME_UNKNOWN' WHERE id=?",job);tick();
        assertThat(stage()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT enabled FROM shelter.public_import_control",Boolean.class)).isFalse();
    }
    @Test void manualChangesPreventAutomaticPublication() {
        queued();approvedFixture();jdbc.update("UPDATE shelter.dogs SET name='운영자가 수정한 이름' WHERE id=?",dog());tick();
        assertThat(stage()).isEqualTo("SKIPPED");
        assertThat(jdbc.queryForObject("SELECT failure_code FROM shelter.public_import_items WHERE animal_id=?",String.class,animal)).isEqualTo("IMPORT_DOG_OR_SOURCE_CHANGED");
        assertThat(jdbc.queryForObject("SELECT is_public FROM shelter.dogs WHERE id=?",Boolean.class,dog())).isFalse();
    }
    @Test void protectionEndingStopsFurtherPhotoOrSpritePurchasesAndRetainsTheJob() {
        queued();jdbc.update("UPDATE shelter.public_animal_sources SET sync_status='ENDED' WHERE dog_id=?",dog());assetWorker.tick();
        assertThat(jdbc.queryForObject("SELECT status FROM shelter.asset_jobs WHERE dog_id=?",String.class,dog())).isEqualTo("FAILED");
        verifyNoInteractions(appearance);assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.styled_asset_steps WHERE job_id=(SELECT job_id FROM shelter.public_import_items WHERE animal_id=?)",Integer.class,animal)).isEqualTo(17);
    }
    @Test void restartAfterPaidBehaviorCompletionReusesTheSameResponseAndObservation() {
        for(int i=0;i<4;i++)tick();assertThat(stage()).isEqualTo("OBSERVED");
        var checkpoint=json.readTree(jdbc.queryForObject("SELECT checkpoint::text FROM shelter.public_import_items WHERE animal_id=?",String.class,animal));
        UUID request=UUID.nameUUIDFromBytes(("public-api-auto-v1:"+animal+":behavior").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var body=json.createObjectNode().put("clientRequestId",request.toString()).put("expectedRevision",0);
        body.putArray("evidenceObservationIds").add(checkpoint.path("observationId").asText());
        // Provider reply was committed, then the process ended before the importer confirmed/checkpointed it.
        assertThat(behaviorRunner.suggest(subject,dog(),body).status()).isEqualTo("COMPLETED");
        tick();assertThat(stage()).isEqualTo("BEHAVIOR_READY");verify(suggestions,times(1)).suggest(anyList());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.dog_observations WHERE dog_id=?",Integer.class,dog())).isEqualTo(1);
    }
    @Test void repeatedDiscoveryLeaseExpiryAndDailyAdmissionCapCannotDuplicateOrOverspend() {
        var w=store.claim();assertThat(w).isNotNull();assertThat(store.claim()).isNull();
        var scan=store.scan(w);store.admit(w,scan,new PublicAnimalClient.Page(List.of(record),false));
        store.admit(w,scan,new PublicAnimalClient.Page(List.of(record),false));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.public_import_items WHERE permission_id=?",Integer.class,permission)).isEqualTo(1);
        jdbc.update("UPDATE shelter.public_import_control SET daily_limit=1,lease_until=now()-interval '1 second'");
        var second=store.claim();assertThat(second).isNotNull();
        assertThatThrownBy(()->store.checkpoint(w,"FAILED",json.createObjectNode(),null,null,"IMPORT_TEST",0)).hasMessage("IMPORT_LEASE_LOST");
        assertThat(store.scan(second)).isNull();store.release(second.token());
    }
    @Test void zeroDailyLimitAdmitsPastTenAndContinuesThroughMorePagesWithoutDuplicates() {
        jdbc.update("UPDATE shelter.public_import_control SET daily_limit=0");
        var w=store.claim();var scan=store.scan(w);var rows=new ArrayList<tools.jackson.databind.JsonNode>();
        for(int i=0;i<20;i++)rows.add(record.deepCopy().put("desertionNo",String.format("%015d",Long.parseLong(animal)+i)));
        store.admit(w,scan,new PublicAnimalClient.Page(rows,true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.public_import_items WHERE permission_id=?",Integer.class,permission)).isEqualTo(20);
        jdbc.update("UPDATE shelter.public_import_control SET next_scan_at=now()");
        var next=store.scan(w);assertThat(next.page()).isEqualTo(2);
        var extra=record.deepCopy().put("desertionNo",String.format("%015d",Long.parseLong(animal)+20));
        store.admit(w,next,new PublicAnimalClient.Page(List.of(rows.getFirst(),extra),false));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.public_import_items WHERE permission_id=?",Integer.class,permission)).isEqualTo(21);
        assertThat(store.status().at("/control/dailyLimitUnlimited").asBoolean()).isTrue();
        store.release(w.token());
    }
    @Test void anOlderAlreadyGeneratedDogUsesItsRecordedRescueDateWhenPublishing() {
        queued();generatedFixture();record.put("happenDt","20250110");
        jdbc.update("UPDATE shelter.public_import_items SET source_record=jsonb_set(source_record,'{happenDt}','\"20250110\"') WHERE animal_id=?",animal);
        when(government.lookup(animal,"20250110")).thenReturn(record);
        tick();assertThat(stage()).isEqualTo("PUBLISHED");
        verify(government).lookup(animal,"20250110");
        verify(government).discoverProtectedOn(any(),eq(1));
    }
    @Test void anIdenticalSubjectFromAnOldAuthenticationIssuerCannotAuthorizeAutomaticImports() {
        jdbc.update("UPDATE shelter.app_users SET auth_provider='sb:old-provider' WHERE id=?",actor);
        assertThat(store.claim()).isNull();
        assertThat(jdbc.queryForObject("SELECT last_error FROM shelter.public_import_control",String.class)).isEqualTo("IMPORT_PERMISSION_REQUIRED");
        verifyNoInteractions(suggestions,photoClient,storage);
    }
    @Test void interruptedGovernmentPaginationRestartsTheSameRescueDateWithoutAdvancingPastAnimals() {
        var w=store.claim();jdbc.update("UPDATE shelter.public_import_control SET page_no=3");
        store.controlError(w.token(),"IMPORT_SOURCE_UNAVAILABLE");store.release(w.token());
        assertThat(jdbc.queryForObject("SELECT page_no FROM shelter.public_import_control",Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date FROM shelter.public_import_control",Boolean.class)).isTrue();
        assertThat(jdbc.queryForObject("SELECT next_scan_at>now() FROM shelter.public_import_control",Boolean.class)).isTrue();
    }
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"종료(입양)","종료(반환)","종료(안락사)","종료(자연사)"})
    void endedOrUnapprovedSheltersAndRevokedPermissionsCannotReachPaidGeneration(String ended) {
        tick();record.put("processState",ended);tick();
        assertThat(stage()).isEqualTo("SKIPPED");verifyNoInteractions(suggestions,photoClient,storage);
        assertThat(dog()).isNull();
        jdbc.update("UPDATE shelter.asset_source_permissions SET revoked_at=now() WHERE id=?",permission);
        assertThat(store.claim()).isNull();
        assertThat(jdbc.queryForObject("SELECT last_error FROM shelter.public_import_control",String.class)).isEqualTo("IMPORT_PERMISSION_REQUIRED");
    }
    @Test void failedPaidBehaviorIsRecordedAndNeverRetriedAutomatically() {
        doThrow(new RuntimeException("Ambiguous network failure")).when(suggestions).suggest(anyList());
        for(int i=0;i<6;i++)tick();
        assertThat(stage()).isEqualTo("FAILED");tick();tick();verify(suggestions,times(1)).suggest(anyList());
        assertThat(jdbc.queryForObject("SELECT failure_code FROM shelter.behavior_suggestions WHERE dog_id=?",String.class,dog())).isEqualTo("SUGGESTION_INTERRUPTED");
    }
    @Test void atomicStageFailureRollsBackBothRegistrationAndCheckpoint() {
        tick();var w=store.claim();
        assertThatThrownBy(()->store.atomic(w,()->{
            jdbc.update("UPDATE shelter.public_import_items SET stage='REGISTERED' WHERE animal_id=?",animal);
            store.checkpoint(w,"REGISTERED",json.createObjectNode(),null,null,null,0);return true;
        })).hasMessage("IMPORT_CHECKPOINT_CHANGED");
        assertThat(stage()).isEqualTo("DISCOVERED");store.release(w.token());
    }
    void discovered(String id,LocalDate date) {
        var source=record.deepCopy().put("desertionNo",id).put("happenDt",date.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        jdbc.update("INSERT INTO shelter.public_import_items(animal_id,permission_id,source_record) VALUES (?,?,?::jsonb)",id,permission,source.toString());
    }
    LocalDate today(){return LocalDate.now(ZoneId.of("Asia/Seoul"));}
    @Test void unscannedRecentDatesBlockAnOlderPreexistingQueueEntry() {
        String old=PublicRegistrationPostgresTest.number();discovered(old,today().minusDays(50));
        var w=store.claim();assertThat(w.animal()).isNull();
        var scan=store.scan(w);assertThat(scan.date()).isEqualTo(today());
        store.admit(w,scan,new PublicAnimalClient.Page(List.of(record),false));store.release(w.token());
        var next=store.claim();assertThat(next.animal()).isEqualTo(animal);store.release(next.token());
        assertThat(jdbc.queryForObject("SELECT stage FROM shelter.public_import_items WHERE animal_id=?",String.class,old)).isEqualTo("DISCOVERED");
    }
    @Test void discoveryDateRatherThanEnqueueOrderSelectsPendingAnimals() {
        String old=PublicRegistrationPostgresTest.number();discovered(old,today().minusDays(10));discovered(animal,today());
        jdbc.update("UPDATE shelter.public_import_items SET created_at=now()-interval '2 hours' WHERE animal_id=?",old);
        var w=store.claim();assertThat(w.animal()).isEqualTo(animal);store.release(w.token());
    }
    @Test void alreadyStartedOlderAnimalAndItsWaitCannotBePreemptedByANewerOne() {
        String old=PublicRegistrationPostgresTest.number();discovered(old,today().minusDays(60));discovered(animal,today());
        jdbc.update("UPDATE shelter.public_import_items SET stage='REGISTERED',checkpoint='{\"resume\":true}' WHERE animal_id=?",old);
        jdbc.update("UPDATE shelter.public_import_control SET next_priority_refresh_at=now()-interval '1 second'");
        var w=store.claim();assertThat(w.animal()).isEqualTo(old);assertThat(w.checkpoint().path("resume").asBoolean()).isTrue();store.release(w.token());
        jdbc.update("UPDATE shelter.public_import_items SET next_run_at=now()+interval '1 hour' WHERE animal_id=?",old);
        var wait=store.claim();assertThat(wait.animal()).isEqualTo("WAIT");store.release(wait.token());
        assertThat(jdbc.queryForObject("SELECT next_priority_refresh_at<now() FROM shelter.public_import_control",Boolean.class)).isTrue();
    }
    @Test void newestDatesAreRefreshedAfterSixHoursBeforeAnotherAnimalStarts() {
        discovered(animal,today().minusDays(30));
        jdbc.update("UPDATE shelter.public_import_control SET scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date-40,page_no=7,next_scan_at=now()+interval '1 hour',next_priority_refresh_at=now()-interval '1 second'");
        var w=store.claim();assertThat(w.animal()).isNull();
        var scan=store.scan(w);assertThat(scan.date()).isEqualTo(today());assertThat(scan.page()).isOne();
        assertThat(jdbc.queryForObject("SELECT next_priority_refresh_at>now()+interval '5 hours' FROM shelter.public_import_control",Boolean.class)).isTrue();store.release(w.token());
    }
    @Test void nationalDatePagesAdmitOtherPublicSheltersButNotPrivateOrUnknownOnes() {
        String privateCare=PublicRegistrationPostgresTest.number(),unknownCare=PublicRegistrationPostgresTest.number();
        jdbc.update("UPDATE shelter.shelters SET public_care_reg_no=? WHERE id=?",privateCare,scope);
        var privateRow=record.deepCopy().put("desertionNo",PublicRegistrationPostgresTest.number()).put("careRegNo",privateCare);
        var unknownRow=record.deepCopy().put("desertionNo",PublicRegistrationPostgresTest.number()).put("careRegNo",unknownCare);
        var w=store.claim();store.admit(w,store.scan(w),new PublicAnimalClient.Page(List.of(privateRow,record,unknownRow),false));store.release(w.token());
        assertThat(jdbc.queryForList("SELECT animal_id FROM shelter.public_import_items WHERE permission_id=?",String.class,permission)).containsExactly(animal);
    }
    @Test void anEmptyDateMovesBackOneDayAndTheThreeMonthBoundaryIsInclusive() {
        var w=store.claim();var first=store.scan(w);store.admit(w,first,new PublicAnimalClient.Page(List.of(),false));store.release(w.token());
        assertThat(jdbc.queryForObject("SELECT scan_date=(now() AT TIME ZONE 'Asia/Seoul')::date-1 FROM shelter.public_import_control",Boolean.class)).isTrue();
        jdbc.update("UPDATE shelter.public_import_control SET scan_date=(scan_anchor-interval '3 months')::date,next_scan_at=now()");
        w=store.claim();assertThat(store.scan(w).date()).isEqualTo(today().minusMonths(3));
        store.admit(w,store.scan(w),new PublicAnimalClient.Page(List.of(),false));store.release(w.token());
        w=store.claim();assertThat(w.animal()).isEqualTo("WAIT");assertThat(store.scan(w)).isNull();store.release(w.token());
    }
    @Test void aMismatchedDateRollsBackTheEntireNationalPage() {
        var w=store.claim();var wrong=record.deepCopy().put("happenDt","20250110");
        assertThatThrownBy(()->store.admit(w,store.scan(w),new PublicAnimalClient.Page(List.of(record,wrong),false))).hasMessage("IMPORT_SOURCE_DATE_MISMATCH");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM shelter.public_import_items WHERE permission_id=?",Integer.class,permission)).isZero();store.release(w.token());
    }
    @Test void aPreviouslyQueuedButNowOutOfWindowAnimalIsSkippedWithoutBuyingImages() {
        discovered(animal,today().minusMonths(3).minusDays(1));
        jdbc.update("UPDATE shelter.public_import_control SET scan_date=(scan_anchor-interval '3 months')::date-1");
        record.put("happenDt",today().minusMonths(3).minusDays(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE));
        worker.tick();assertThat(stage()).isEqualTo("SKIPPED");
        assertThat(jdbc.queryForObject("SELECT failure_code FROM shelter.public_import_items WHERE animal_id=?",String.class,animal)).isEqualTo("IMPORT_SOURCE_OUTSIDE_WINDOW");
        verifyNoInteractions(suggestions,photoClient,storage);
    }

}
