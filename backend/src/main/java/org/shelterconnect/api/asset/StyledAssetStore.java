package org.shelterconnect.api.asset;

import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.shelterconnect.api.auth.*;
import org.shelterconnect.api.behavior.BehaviorService;
import org.shelterconnect.api.behavior.BehaviorGenerationPlan;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Durable native-pixel state machine. Transactions never perform network or image work. */
@Service
public class StyledAssetStore {
    @io.swagger.v3.oas.annotations.media.Schema(name="StyledAssetStep")
    public record Step(String label,String action,String direction,String status,JsonNode result,JsonNode qualityReport,int repairCount,JsonNode learningRecovery) {}
    @io.swagger.v3.oas.annotations.media.Schema(name="StyledAssetJob")
    public record Job(UUID id,UUID dogId,String status,String failureCode,String pipelineVersion,List<Step> steps,JsonNode seedReview,
                      List<String> actionPlan,JsonNode generationPlan,JsonNode qualityPolicy,JsonNode qualityApproval) {
        public List<String> availableActions() { return actionPlan.stream().filter(a->!a.equals("BASE")).toList(); }
        public boolean complete() {
            if(actionPlan.size()<4 || !actionPlan.getFirst().equals("BASE") || new HashSet<>(actionPlan).size()!=actionPlan.size()
                || !availableActions().containsAll(BehaviorGenerationPlan.BASE)
                || !StyledSpriteCodec.ACTIONS.containsAll(availableActions())) return false;
            var expected=new HashSet<String>();expected.add("character");
            for(String a:availableActions())for(String d:StyledSpriteCodec.DIRECTIONS)expected.add(a.toLowerCase(Locale.ROOT)+"-"+d);
            return steps.size()==expected.size() && steps.stream().allMatch(step->step.status().equals("SUCCEEDED")
                && step.result()!=null && expected.remove(step.label())) && expected.isEmpty();
        }
    }
    record Work(UUID id,UUID dogId,UUID token,String label,String action,String direction,String status,UUID providerId,
                Instant submittedAt,String bucket,String key,JsonNode traits,JsonNode providerResult,JsonNode result,JsonNode qualityReport,int repairCount,JsonNode qualityPolicy) {
        boolean character() { return action.equals("BASE"); }
        String prefix() { return dogId+"/"+id+"/native-32/"; }
    }
    @org.springframework.beans.factory.annotation.Value("${app.assets.visual-warnings-only:true}") private boolean visualWarningsOnly;
    private final JdbcClient jdbc;private final JsonMapper json;private final ShelterAccessService access;
    private final AccountService accounts;private final AssetProperties properties;private final AssetStore legacy;private final BehaviorService behaviors;private final StyledLessonStore lessons;
    public StyledAssetStore(JdbcClient jdbc,JsonMapper json,ShelterAccessService access,AccountService accounts,AssetProperties properties,AssetStore legacy,BehaviorService behaviors,StyledLessonStore lessons) {
        this.jdbc=jdbc;this.json=json;this.access=access;this.accounts=accounts;this.properties=properties;this.legacy=legacy;this.behaviors=behaviors;this.lessons=lessons;
    }
    @Transactional public Job request(UUID subject,UUID dog,JsonNode body) {
        access.requireDogForWrite(subject,dog);properties.requireEnabled();AssetInput.fields(body,"photoId","traits");
        UUID photo=AssetInput.id(body,"photoId");JsonNode traits=body.has("traits")?
            StyledSpriteCodec.validateTraits(body.path("traits")):StyledPhotoInput.pending(json);
        if(jdbc.sql("SELECT id FROM shelter.dog_photos WHERE id=:p AND dog_id=:d").param("p",photo).param("d",dog).query(UUID.class).optional().isEmpty()) throw missing();
        legacy.validPhoto(photo,null,true);
        // Canonical field ordering makes JSON object order irrelevant. Review prose does not buy another generation.
        var canonical=new TreeMap<String,Object>();traits.properties().forEach(e->{if(!e.getKey().equals("reviewNote"))canonical.put(e.getKey(),e.getValue());});
        // A replay of an old full-pack request must not silently buy a second pack after upgrade.
        String oldSelection=StyledSpriteCodec.sha(json.writeValueAsBytes(canonical));
        var old=jdbc.sql("SELECT id FROM shelter.asset_jobs WHERE photo_id=:p AND pipeline_version=:v AND selection_key=:s AND behavior_plan IS NULL")
            .param("p",photo).param("v",StyledSpriteCodec.VERSION).param("s",oldSelection).query(UUID.class).optional();
        if(old.isPresent())return job(old.get());
        var selected=behaviors.assetSelection(dog);
        canonical.put("behaviorPolicy",selected.generationPlan().policyVersion());canonical.put("behaviorRevision",selected.revision());
        canonical.put("actions",selected.actions());
        String selection=StyledSpriteCodec.sha(json.writeValueAsBytes(canonical));
        var existing=jdbc.sql("SELECT id FROM shelter.asset_jobs WHERE photo_id=:p AND pipeline_version=:v AND selection_key=:s")
            .param("p",photo).param("v",StyledSpriteCodec.VERSION).param("s",selection).query(UUID.class).optional();
        if(existing.isPresent()) return job(existing.get());
        var plan=selected.actions();
        UUID id=jdbc.sql("""
            INSERT INTO shelter.asset_jobs(photo_id,dog_id,shelter_id,permission_id,pipeline_version,selection_key,action_plan,styled_input,behavior_revision,behavior_plan,quality_policy)
            SELECT p.id,p.dog_id,coalesce(d.management_shelter_id,d.shelter_id),b.permission_id,:v,:s,CAST(:plan AS jsonb),CAST(:input AS jsonb),:revision,CAST(:behavior AS jsonb),CAST(:quality AS jsonb)
            FROM shelter.dog_photos p JOIN shelter.dogs d ON d.id=p.dog_id JOIN shelter.asset_photo_sources b ON b.photo_id=p.id WHERE p.id=:p
            ON CONFLICT(photo_id,pipeline_version,selection_key) DO UPDATE SET photo_id=EXCLUDED.photo_id RETURNING id
            """).param("p",photo).param("v",StyledSpriteCodec.VERSION).param("s",selection).param("plan",json.writeValueAsString(plan))
            .param("input",json.writeValueAsString(traits)).param("revision",selected.revision(),java.sql.Types.INTEGER)
            .param("behavior",json.writeValueAsString(selected.generationPlan())).param("quality",json.writeValueAsString(StyledAssetPolicy.current(json,visualWarningsOnly))).query(UUID.class).single();
        insert(id,0,"character","BASE",null);int ordinal=1;
        for(String action:selected.generationPlan().selectedActions()) for(String direction:StyledSpriteCodec.DIRECTIONS)
            insert(id,ordinal++,action.toLowerCase(Locale.ROOT)+"-"+direction,action,direction);
        return job(id);
    }
    /** Internal automatic-import path: opt in atomically before the worker can see a new job. */
    @Transactional public Job requestImmediatePublication(UUID subject,UUID dog,JsonNode body) {
        var j=request(subject,dog,body);
        if(jdbc.sql("""
            SELECT i.animal_id FROM shelter.public_import_items i JOIN shelter.asset_jobs j ON j.dog_id=i.dog_id
            WHERE j.id=:id AND i.dog_id=:dog AND i.stage='BEHAVIOR_READY' AND i.job_id IS NULL AND i.permission_id=j.permission_id
            """).param("id",j.id()).param("dog",dog).query(String.class).optional().isEmpty())throw new AssetException(409,"IMPORT_SCOPE_REQUIRED");
        if(!StyledVisualWarnings.enabled(j.qualityPolicy()) || j.qualityPolicy().path("referenceOnly").asBoolean()
            || !j.status().equals("QUEUED") || j.steps().stream().anyMatch(step->!step.status().equals("PENDING")))
            throw new AssetException(409,"IMPORT_PUBLICATION_POLICY_REQUIRED");
        jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('publicationMode',:mode) WHERE id=:id")
            .param("mode",StyledGenerationPublication.VERSION).param("id",j.id()).update();
        return job(j.id());
    }
    /** No approval state is needed by the importer: completed files become deliverable here. */
    @Transactional public Job completedForPublication(UUID subject,UUID dog,UUID id) {
        access.requireDogForWrite(subject,dog);lock(id);legacy.valid(id,true);var j=job(id);
        if(!j.dogId().equals(dog) || jdbc.sql("SELECT animal_id FROM shelter.public_import_items WHERE dog_id=:d AND job_id=:j AND stage='QUEUED'")
            .param("d",dog).param("j",id).query(String.class).optional().isEmpty())throw new AssetException(409,"IMPORT_SCOPE_REQUIRED");
        if(!Set.of("QUEUED","RUNNING","REVIEW").contains(j.status()) || !j.complete())return j;
        if(!StyledGenerationPublication.enabled(j.qualityPolicy()))throw new AssetException(409,"IMPORT_PUBLICATION_POLICY_REQUIRED");
        if(jdbc.sql("SELECT coalesce(lease_until>now(),false) FROM shelter.asset_jobs WHERE id=:id").param("id",id).query(Boolean.class).single())return null;
        finishPack(j);return job(id);
    }
    /** Append confirmed missing actions to a private approved pack without touching its saved pixels. */
    @Transactional public Job extendActions(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedBehaviorRevision","expectedActionPlan","expectedSeedHashes");
        UUID request=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000);
        var revision=body.path("expectedBehaviorRevision");
        if(note.length()<20 || !revision.isIntegralNumber() || revision.asLong()<1 || revision.asLong()>Integer.MAX_VALUE
            || !body.path("expectedActionPlan").isArray() || !body.path("expectedSeedHashes").isObject())throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        // Reopening an in-use public pack would temporarily remove it from the app's approved manifest.
        if(!jdbc.sql("SELECT NOT is_public FROM shelter.dogs WHERE id=:d").param("d",dog).query(Boolean.class).single())
            throw new AssetException(409,"ACTION_EXTENSION_REQUIRES_PRIVATE_DOG");
        var policy=j.qualityPolicy();if(policy==null)throw new AssetException(409,"ACTION_EXTENSION_NOT_ALLOWED");
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",request.toString()).put("note",note);
        var history=policy.path("actionExtensions").isArray()?policy.path("actionExtensions").deepCopy():json.createArrayNode();
        for(var event:history)if(event.at("/request/requestId").asText().equals(request.toString())) {
            if(!event.path("request").equals(canonical))throw new AssetException(409,"ACTION_EXTENSION_REPLAY_CONFLICT");
            return j;
        }
        if(!j.status().equals("APPROVED") || !j.complete() || j.qualityApproval()==null
            || !StyledVisualWarnings.enabled(policy) || !automaticSeedPassed(j)
            || !StyledAutoApproval.pack(j,json) || !lessonsBound(id,false))throw new AssetException(409,"ACTION_EXTENSION_NOT_ALLOWED");
        if(!body.path("expectedActionPlan").equals(json.valueToTree(j.actionPlan()))
            || !body.path("expectedSeedHashes").equals(j.steps().getFirst().result().path("hashes")))
            throw new AssetException(409,"ACTION_EXTENSION_STALE");
        var selected=behaviors.assetSelection(dog);
        if(!"CONFIRMED".equals(selected.generationPlan().basis()) || !Objects.equals(selected.revision(),revision.asInt()))
            throw new AssetException(409,"ACTION_EXTENSION_BEHAVIOR_STALE");
        if(!selected.actions().containsAll(j.actionPlan()))throw new AssetException(409,"ACTION_EXTENSION_CANNOT_REMOVE_ACTIONS");
        var added=selected.actions().stream().filter(a->!j.actionPlan().contains(a)).toList();
        if(added.isEmpty())throw new AssetException(409,"ACTION_EXTENSION_NO_MISSING_ACTIONS");
        var event=json.createObjectNode().put("requestedBy",actor.userId().toString()).put("at",Instant.now().toString());
        event.set("request",canonical);event.set("addedActions",json.valueToTree(added));
        event.set("previousActionPlan",json.valueToTree(j.actionPlan()));event.set("previousGenerationPlan",j.generationPlan());
        event.set("previousApproval",j.qualityApproval());
        ((tools.jackson.databind.node.ArrayNode)history).add(event);
        int ordinal=jdbc.sql("SELECT max(ordinal)+1 FROM shelter.styled_asset_steps WHERE job_id=:j").param("j",id).query(Integer.class).single();
        for(String action:added)for(String direction:StyledSpriteCodec.DIRECTIONS)
            insert(id,ordinal++,action.toLowerCase(Locale.ROOT)+"-"+direction,action,direction);
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET action_plan=CAST(:plan AS jsonb),behavior_plan=CAST(:behavior AS jsonb),behavior_revision=:revision,
              quality_policy=quality_policy || jsonb_build_object('actionExtensions',CAST(:history AS jsonb)),
              status='QUEUED',quality_approval=NULL,reviewed_by=NULL,reviewed_at=NULL,failure_code=NULL,
              next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:j
            """).param("plan",json.writeValueAsString(selected.actions())).param("behavior",json.writeValueAsString(selected.generationPlan()))
            .param("revision",selected.revision()).param("history",json.writeValueAsString(history)).param("j",id).update();
        return job(id);
    }
    private void insert(UUID id,int ordinal,String label,String action,String direction) {
        jdbc.sql("INSERT INTO shelter.styled_asset_steps(job_id,ordinal,label,action,direction) VALUES (:id,:o,:l,:a,:d) ON CONFLICT DO NOTHING")
            .param("id",id).param("o",ordinal).param("l",label).param("a",action).param("d",direction,java.sql.Types.VARCHAR).update();
    }
    public record ReferencePhoto(String bucket,String key) {}
    @Transactional public ReferencePhoto referencePhoto(UUID subject,UUID dog,UUID photo) {
        access.requireDogForWrite(subject,dog);properties.requireEnabled();legacy.validPhoto(photo,null,true);
        return jdbc.sql("SELECT storage_bucket,storage_key FROM shelter.dog_photos WHERE id=:p AND dog_id=:d")
            .param("p",photo).param("d",dog).query((r,n)->new ReferencePhoto(r.getString(1),r.getString(2))).optional().orElseThrow(StyledAssetStore::missing);
    }
    @Transactional public Optional<Job> referenceExisting(UUID subject,UUID dog,UUID photo,String selection,JsonNode body) {
        referencePhoto(subject,dog,photo);
        var existing=jdbc.sql("SELECT id FROM shelter.asset_jobs WHERE photo_id=:p AND pipeline_version=:v AND selection_key=:s")
            .param("p",photo).param("v",StyledSpriteCodec.VERSION).param("s",selection).query(UUID.class).optional();
        return existing.map(id->{var j=job(id);var input=j.qualityPolicy().path("referenceInput");
            if(!input.path("assessment").equals(body.path("assessment")) || !input.path("issues").equals(body.path("issues")))throw new AssetException(409,"SEED_EXAMPLE_ASSESSMENT_CONFLICT");
            return j;});
    }
    @Transactional public Job referenceInsert(UUID subject,UUID dog,UUID photo,UUID id,String selection,JsonNode body,JsonNode result) {
        var actor=access.requireDogForWrite(subject,dog);referencePhoto(subject,dog,photo);
        var policy=new HashMap<String,Object>(StyledAssetPolicy.current(json,visualWarningsOnly));policy.remove("automaticApproval");policy.remove("seedMotionMargin");policy.remove("seedTailEvidenceVersion");policy.put("referenceOnly",true);policy.put("referenceInput",body);
        policy.put("referenceRecordedBy",actor.userId().toString());policy.put("referenceRecordedAt",Instant.now().toString());
        var inserted=jdbc.sql("""
            INSERT INTO shelter.asset_jobs(id,photo_id,dog_id,shelter_id,permission_id,pipeline_version,selection_key,action_plan,styled_input,quality_policy)
            SELECT :id,p.id,p.dog_id,coalesce(d.management_shelter_id,d.shelter_id),b.permission_id,:v,:s,'["BASE"]'::jsonb,'{}'::jsonb,CAST(:q AS jsonb)
            FROM shelter.dog_photos p JOIN shelter.dogs d ON d.id=p.dog_id JOIN shelter.asset_photo_sources b ON b.photo_id=p.id WHERE p.id=:p
            ON CONFLICT(photo_id,pipeline_version,selection_key) DO NOTHING RETURNING id
            """).param("id",id).param("p",photo).param("v",StyledSpriteCodec.VERSION).param("s",selection).param("q",json.writeValueAsString(policy)).query(UUID.class).optional();
        if(inserted.isEmpty())return referenceExisting(subject,dog,photo,selection,body).orElseThrow(StyledAssetStore::missing);
        jdbc.sql("INSERT INTO shelter.styled_asset_steps(job_id,ordinal,label,action,status,result) VALUES(:id,0,'character','BASE','CHECKING',CAST(:r AS jsonb))")
            .param("id",id).param("r",json.writeValueAsString(result)).update();
        return job(id);
    }
    @Transactional(readOnly=true) public Job read(UUID subject,UUID dog,UUID id) {
        access.requireDog(subject,dog);var job=job(id);if(!job.dogId().equals(dog))throw missing();return job;
    }
    @Transactional(readOnly=true) public boolean isStyled(UUID id) {
        return jdbc.sql("SELECT count(*) FROM shelter.asset_jobs WHERE id=:id AND pipeline_version=:v").param("id",id).param("v",StyledSpriteCodec.VERSION).query(Integer.class).single()==1;
    }
    @Transactional(readOnly=true) public Job forManifest(UUID id) { legacy.valid(id,false);return job(id); }
    @Transactional(readOnly=true) public Job warningImages(UUID subject,UUID dog,UUID id) {var j=read(subject,dog,id);legacy.valid(id,false);return j;}
    @Transactional(readOnly=true) public Job preview(UUID subject,UUID dog,UUID id) {
        var j=read(subject,dog,id);legacy.valid(id,false);
        if(!Set.of("SEED_REVIEW","REVIEW","APPROVED","REJECTED").contains(j.status()))throw new AssetException(409,"ASSET_NOT_READY");return j;
    }
    @Transactional public Job review(UUID subject,UUID dog,UUID id,JsonNode body,boolean seed) {
        var actor=access.requireDogForWrite(subject,dog);AssetInput.fields(body,"decision","note","expectedSeedHashes");
        String decision=AssetInput.text(body,"decision",16),note=AssetInput.text(body,"note",2000);
        if(!Set.of("APPROVE","REJECT").contains(decision) || note.length()<20)throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        boolean reference=j.qualityPolicy()!=null && j.qualityPolicy().path("referenceOnly").asBoolean();
        if(reference && (!seed || (decision.equals("APPROVE") && !j.qualityPolicy().at("/referenceInput/assessment").asText().equals("POSITIVE"))))
            throw new AssetException(409,"SEED_EXAMPLE_REVIEW_NOT_ALLOWED");
        if(!j.status().equals(seed?"SEED_REVIEW":"REVIEW"))throw new AssetException(409,"ASSET_NOT_READY");
        var base=j.steps().getFirst().result();
        if(base==null || !base.path("hashes").equals(body.path("expectedSeedHashes")))throw new AssetException(409,"SEED_REVIEW_STALE");
        if(decision.equals("APPROVE") && !seedQualityPassed(j))throw new AssetException(409,"SEED_QUALITY_REVIEW_REQUIRED");
        if(!seed && !j.complete()) throw new AssetException(409,"ASSET_NOT_READY");
        if(!seed && decision.equals("APPROVE") && !qualityPassed(j))throw new AssetException(409,"QUALITY_REVIEW_REQUIRED");
        if(seed && decision.equals("APPROVE")) {
            jdbc.sql("UPDATE shelter.asset_jobs SET seed_review=CAST(:r AS jsonb),status=:status,next_run_at=now() WHERE id=:id")
                .param("status",reference?"SEED_REVIEW":"QUEUED").param("r",json.writeValueAsString(Map.of("hashes",base.path("hashes"),"reviewedBy",actor.userId(),"note",note,"reviewedAt",Instant.now())))
                .param("id",id).update();
        } else jdbc.sql("UPDATE shelter.asset_jobs SET status=:s,reviewed_by=:u,reviewed_at=now() WHERE id=:id")
            .param("s",decision.equals("APPROVE")?"APPROVED":"REJECTED").param("u",actor.userId()).param("id",id).update();
        return job(id);
    }
    /** Existing unapproved packs are audited once, with successful clips reused byte-for-byte. */
    @Transactional public Job repair(UUID subject,UUID dog,UUID id,JsonNode body) {
        access.requireDogForWrite(subject,dog);properties.requireEnabled();AssetInput.fields(body,"note","expectedSeedHashes");
        if(AssetInput.text(body,"note",2000).length()<20)throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        if(j.steps().isEmpty() || j.steps().getFirst().result()==null || !j.steps().getFirst().result().path("hashes").equals(body.path("expectedSeedHashes")))throw new AssetException(409,"SEED_REVIEW_STALE");
        if(j.qualityPolicy()!=null)return j; // Replay never resets the paid repair budget.
        if(!j.status().equals("REVIEW") || !j.complete())throw new AssetException(409,"ASSET_REPAIR_NOT_ALLOWED");
        jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=CAST(:q AS jsonb),status='QUEUED',failure_code=NULL,next_run_at=now() WHERE id=:id")
            .param("q",json.writeValueAsString(StyledAssetPolicy.legacyMotion(json))).param("id",id).update();
        jdbc.sql("UPDATE shelter.styled_asset_steps SET status='CHECKING' WHERE job_id=:id AND action<>'BASE'").param("id",id).update();
        return job(id);
    }
    /** Explicitly audit a completed, unapproved pack after rules change; never reset paid attempts. */
    @Transactional public Job recheck(UUID subject,UUID dog,UUID id,JsonNode body) {
        access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"note","expectedSeedHashes","expectedRulesSha256","evidenceOnly","expectedSheetHashes");
        if(body.has("evidenceOnly") && !body.path("evidenceOnly").isBoolean())throw AssetException.invalid();
        String note=AssetInput.text(body,"note",2000),expected=AssetInput.text(body,"expectedRulesSha256",64);
        if(note.length()<20 || !expected.matches("[a-f0-9]{64}"))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        if(j.steps().isEmpty() || j.steps().getFirst().result()==null ||
            !j.steps().getFirst().result().path("hashes").equals(body.path("expectedSeedHashes")))
            throw new AssetException(409,"SEED_REVIEW_STALE");
        if(body.path("evidenceOnly").asBoolean()) {
            var sheets=body.path("expectedSheetHashes");
            if(j.qualityPolicy()==null || !j.complete() || !Set.of("REVIEW","APPROVED").contains(j.status())
                || !expected.equals(StyledSpriteCodec.qualityRulesSha()) || !expected.equals(j.qualityPolicy().path("rulesSha256").asText())
                || !automaticSeedPassed(j) || !historicallyApprovedSeed(j) || !qualityPassed(j))throw new AssetException(409,"QUALITY_EVIDENCE_RECHECK_NOT_ALLOWED");
            if(!sheets.isObject() || sheets.size()!=j.steps().size()-1 || j.steps().stream().skip(1)
                .anyMatch(step->!step.result().path("sha256").equals(sheets.path(step.label()))))throw new AssetException(409,"QUALITY_RECHECK_STALE");
            if(!j.status().equals("APPROVED"))finishPack(j);
            return job(id);
        }
        if(body.has("expectedSheetHashes"))throw AssetException.invalid();
        boolean failedRecheck=failedSeedRecheck(j);
        if(j.qualityPolicy()==null || (!failedRecheck && !Set.of("SEED_REVIEW","REVIEW","QUEUED","RUNNING").contains(j.status())))
            throw new AssetException(409,"QUALITY_RECHECK_NOT_ALLOWED");
        String current=StyledSpriteCodec.qualityRulesSha(),pinned=j.qualityPolicy().path("rulesSha256").asText();
        if(!failedRecheck && current.equals(pinned) && expected.equals(j.qualityPolicy().path("recheckFromRulesSha256").asText()))return j;
        if(!expected.equals(pinned))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        if(current.equals(pinned))throw new AssetException(409,"QUALITY_RULES_UNCHANGED");
        boolean seedOnly=j.status().equals("SEED_REVIEW") || failedRecheck,recheckSeed=j.qualityPolicy().has("seedQualityVersion");
        if(seedOnly?(!recheckSeed || (!failedRecheck && !j.steps().getFirst().status().equals("SUCCEEDED"))):
                (!j.status().equals("REVIEW") || !j.complete()))throw new AssetException(409,"QUALITY_RECHECK_NOT_ALLOWED");
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'qualityRecheck',true,'providerJobId',provider_job_id,'result',result,
              'quality',quality_report,'repairCount',repair_count,'learnedLessons',learned_lessons)),
              quality_report=NULL,learned_lessons='[]'::jsonb,status='CHECKING'
            WHERE job_id=:id AND ((:seedOnly AND action='BASE') OR (NOT :seedOnly AND (action<>'BASE' OR :recheckSeed)))
            """).param("id",id).param("seedOnly",seedOnly).param("recheckSeed",recheckSeed).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || CAST(:policy AS jsonb) ||
              jsonb_build_object('recheckFromRulesSha256',:previous,'recheckNote',:note,'recheckedAt',now()),
              seed_review=CASE WHEN :recheckSeed THEN NULL ELSE seed_review END,
              status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("policy",json.writeValueAsString(StyledRecovery.enabled(j.qualityPolicy())?StyledAssetPolicy.current(json,StyledVisualWarnings.enabled(j.qualityPolicy())):recheckSeed?StyledAssetPolicy.legacySeed(json):StyledAssetPolicy.legacyMotion(json)))
                .param("recheckSeed",recheckSeed).param("previous",expected).param("note",note).param("id",id).update();
        return job(id);
    }
    /** One explicit continuation of a held BASE; retains both receipts and the original repair limit. */
    @Transactional public Job resumeSeedRepair(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedRulesSha256");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000);
        String expected=AssetInput.text(body,"expectedRulesSha256",64);var hashes=body.path("expectedSeedHashes");
        if(note.length()<20 || !expected.matches("[a-f0-9]{64}") || !hashes.isObject() || hashes.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!hashes.path(d).asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        var sorted=new TreeMap<String,String>();hashes.properties().forEach(e->sorted.put(e.getKey(),e.getValue().asText()));
        var canonical=new TreeMap<String,Object>();canonical.put("note",note);canonical.put("hashes",sorted);canonical.put("rules",expected);
        String sha=StyledSpriteCodec.sha(json.writeValueAsBytes(canonical));
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        var policy=j.qualityPolicy();
        if(policy==null)throw new AssetException(409,"SEED_REPAIR_RESUME_NOT_ALLOWED");
        var prior=policy.path("seedRepairResume");
        if(!prior.isMissingNode()) {
            if(prior.path("requestId").asText().equals(requestId.toString()) && prior.path("seedHashes").equals(hashes)
                && prior.path("previousRulesSha256").asText().equals(expected) && prior.path("note").asText().equals(note))return j;
            throw new AssetException(409,"SEED_REPAIR_RESUME_ALREADY_REQUESTED");
        }
        if(!j.status().equals("SEED_REVIEW") || !StyledSeedRepair.enabled(policy) || policy.path("referenceOnly").asBoolean()
            || j.steps().isEmpty() || !StyledAutoApproval.enabled(policy))throw new AssetException(409,"SEED_REPAIR_RESUME_NOT_ALLOWED");
        var base=j.steps().getFirst();
        if(!base.action().equals("BASE") || !base.status().equals("SUCCEEDED") || base.result()==null
            || !hashes.equals(base.result().path("hashes")))throw new AssetException(409,"SEED_REVIEW_STALE");
        if(!expected.equals(policy.path("rulesSha256").asText()))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        if(base.repairCount()>=StyledRecovery.limit(policy,true))throw new AssetException(409,"SEED_REPAIR_BUDGET_EXHAUSTED");
        if(j.steps().stream().anyMatch(s->!s.action().equals("BASE") && (!s.status().equals("PENDING") || s.repairCount()!=0 || s.result()!=null))
            || jdbc.sql("SELECT count(*) FROM shelter.styled_asset_steps WHERE job_id=:id AND action<>'BASE' AND (provider_job_id IS NOT NULL OR submitted_at IS NOT NULL OR provider_result IS NOT NULL OR jsonb_array_length(attempt_history)>0)")
                .param("id",id).query(Integer.class).single()!=0)throw new AssetException(409,"SEED_REPAIR_MOTIONS_ALREADY_STARTED");
        var grant=json.createObjectNode().put("requestId",requestId.toString()).put("requestSha256",sha)
            .put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString())
            .put("startingRepairCount",base.repairCount()).put("repairLimit",StyledRecovery.limit(policy,true))
            .put("rulesSha256",StyledSpriteCodec.qualityRulesSha()).put("previousRulesSha256",expected).put("note",note);
        grant.set("seedHashes",hashes);
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'seedRepairResume',true,'providerJobId',provider_job_id,'result',result,'quality',quality_report,
              'repairCount',repair_count,'learnedLessons',learned_lessons)),quality_report=NULL,learned_lessons='[]'::jsonb,status='CHECKING'
            WHERE job_id=:id AND action='BASE'
            """).param("id",id).update();
        // Do not replace the policy with defaults: the original limits remain authoritative.
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('rulesSha256',:rules,'rulesRevision',:revision,'seedRepairResume',CAST(:grant AS jsonb)),
              seed_review=NULL,status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("rules",StyledSpriteCodec.qualityRulesSha()).param("revision",StyledSpriteCodec.qualityRules(json).path("revision").asText()).param("grant",json.writeValueAsString(grant)).param("id",id).update();
        return job(id);
    }
    static boolean seedResumeAllowed(Work w) {
        if(!w.character() || !w.status().equals("CHECKING") || w.qualityPolicy()==null || w.result()==null)return false;
        var grant=w.qualityPolicy().path("seedRepairResume");
        return grant.path("requestId").asText().matches("[a-f0-9-]{36}")
            && grant.path("rulesSha256").asText().equals(StyledSpriteCodec.qualityRulesSha())
            && grant.path("seedHashes").equals(w.result().path("hashes"))
            && grant.path("startingRepairCount").asInt(-1)==w.repairCount()
            && grant.path("repairLimit").asInt(-1)==StyledRecovery.limit(w.qualityPolicy(),true);
    }
    /** Reobserve a held complete pack under changed rules, authorizing only selected remaining budgets. */
    @Transactional public Job resumeMotionRepair(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedSheetHashes","expectedRulesSha256");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000);
        String expected=AssetInput.text(body,"expectedRulesSha256",64);var seeds=body.path("expectedSeedHashes");var sheets=body.path("expectedSheetHashes");
        if(note.length()<20 || !expected.matches("[a-f0-9]{64}") || !seeds.isObject() || seeds.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!seeds.path(d).asText().matches("[a-f0-9]{64}"))
            || !sheets.isObject() || sheets.isEmpty() || sheets.size()>StyledSpriteCodec.ACTIONS.size()*StyledSpriteCodec.DIRECTIONS.size()
            || sheets.valueStream().anyMatch(n->!n.asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);var policy=j.qualityPolicy();
        if(policy==null)throw new AssetException(409,"MOTION_REPAIR_RESUME_NOT_ALLOWED");
        var prior=policy.path("motionRepairResume");var history=json.createArrayNode();
        if(policy.path("motionRepairResumeHistory").isArray())history.addAll((tools.jackson.databind.node.ArrayNode)policy.path("motionRepairResumeHistory"));
        if(!prior.isMissingNode())history.add(prior);
        for(var previous:history)if(previous.path("requestId").asText().equals(requestId.toString())) {
            if(previous.path("seedHashes").equals(seeds) && previous.path("sheetHashes").equals(sheets)
                && previous.path("previousRulesSha256").asText().equals(expected) && previous.path("note").asText().equals(note))return j;
            throw new AssetException(409,"MOTION_REPAIR_RESUME_ALREADY_REQUESTED");
        }
        // One bounded continuation per new rules revision; older requests remain immutable and replayable.
        if(history.valueStream().anyMatch(p->p.path("rulesSha256").asText().equals(StyledSpriteCodec.qualityRulesSha())))
            throw new AssetException(409,"MOTION_REPAIR_RESUME_ALREADY_REQUESTED");
        if(!j.status().equals("REVIEW") || !j.complete() || !StyledRecovery.enabled(policy) || !StyledAutoApproval.enabled(policy)
            || j.qualityApproval()!=null || !historicallyApprovedSeed(j))
            throw new AssetException(409,"MOTION_REPAIR_RESUME_NOT_ALLOWED");
        if(!seeds.equals(j.steps().getFirst().result().path("hashes")) || !seeds.equals(j.seedReview().path("hashes")))
            throw new AssetException(409,"SEED_REVIEW_STALE");
        if(!expected.equals(policy.path("rulesSha256").asText()))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        if(expected.equals(StyledSpriteCodec.qualityRulesSha()))throw new AssetException(409,"QUALITY_RULES_UNCHANGED");
        var plans=json.createObjectNode();
        for(var e:sheets.properties()) {
            var step=j.steps().stream().filter(s->s.label().equals(e.getKey()) && !s.action().equals("BASE")).findFirst().orElseThrow(AssetException::invalid);
            if(!e.getValue().asText().equals(step.result().path("sha256").asText()) || !boundQuality(step,policy)
                || step.qualityReport().path("passed").asBoolean())throw new AssetException(409,"MOTION_REPAIR_RESUME_STALE");
            int limit=StyledRecovery.limit(policy,false);
            if(step.repairCount()>limit || (step.repairCount()==limit && (!step.action().equals("IDLE") || StyledIdleHold.derived(step.result()))))
                throw new AssetException(409,"MOTION_REPAIR_BUDGET_EXHAUSTED");
            plans.putObject(step.label()).put("sha256",e.getValue().asText()).put("startingRepairCount",step.repairCount()).put("repairLimit",limit);
        }
        var grant=json.createObjectNode().put("requestId",requestId.toString()).put("requestedBy",actor.userId().toString())
            .put("requestedAt",Instant.now().toString()).put("rulesSha256",StyledSpriteCodec.qualityRulesSha()).put("previousRulesSha256",expected).put("note",note);
        grant.set("seedHashes",seeds);grant.set("sheetHashes",sheets);grant.set("plans",plans);
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'motionRepairResume',true,'providerJobId',provider_job_id,'result',result,'quality',quality_report,
              'repairCount',repair_count,'learnedLessons',learned_lessons)),quality_report=NULL,learned_lessons='[]'::jsonb,status='CHECKING'
            WHERE job_id=:id
            """).param("id",id).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('rulesSha256',:rules,'rulesRevision',:revision,
              'motionRepairResume',CAST(:grant AS jsonb),'motionRepairResumeHistory',CAST(:history AS jsonb),'idleHoldVersion',:hold),seed_review=NULL,status='QUEUED',failure_code=NULL,
              next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("rules",StyledSpriteCodec.qualityRulesSha()).param("revision",StyledSpriteCodec.qualityRules(json).path("revision").asText())
            .param("grant",json.writeValueAsString(grant)).param("history",json.writeValueAsString(history)).param("hold",StyledIdleHold.VERSION).param("id",id).update();
        return job(id);
    }
    /** Same-rule continuation uses the exact saved report and only selected failed clips. */
    @Transactional public Job repairMotionCandidate(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedSheetHashes","expectedReviewHashes","expectedRulesSha256");
        UUID request=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000),rules=AssetInput.text(body,"expectedRulesSha256",64);
        var seeds=body.path("expectedSeedHashes");var sheets=body.path("expectedSheetHashes");var reviews=body.path("expectedReviewHashes");
        if(note.length()<20 || !rules.matches("[a-f0-9]{64}") || !seeds.isObject() || seeds.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!seeds.path(d).asText().matches("[a-f0-9]{64}"))
            || !sheets.isObject() || sheets.isEmpty() || sheets.size()>StyledSpriteCodec.ACTIONS.size()*StyledSpriteCodec.DIRECTIONS.size() || !reviews.isObject() || !reviews.propertyNames().equals(sheets.propertyNames())
            || sheets.valueStream().anyMatch(v->!v.asText().matches("[a-f0-9]{64}")) || reviews.valueStream().anyMatch(v->!v.asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        var policy=j.qualityPolicy();if(policy==null)throw new AssetException(409,"MOTION_CANDIDATE_NOT_ALLOWED");
        var grants=json.createArrayNode();if(policy.path("motionCandidateResumes").isArray())grants.addAll((tools.jackson.databind.node.ArrayNode)policy.path("motionCandidateResumes"));
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",request.toString());
        for(var g:grants)if(g.at("/request/requestId").asText().equals(request.toString())) {
            if(g.path("request").equals(canonical))return j;throw new AssetException(409,"MOTION_CANDIDATE_ALREADY_REQUESTED");
        }
        if(!j.status().equals("REVIEW") || !j.complete() || j.qualityApproval()!=null || !StyledRecovery.enabled(policy)
            || !automaticSeedPassed(j) || !historicallyApprovedSeed(j))throw new AssetException(409,"MOTION_CANDIDATE_NOT_ALLOWED");
        if(!rules.equals(StyledSpriteCodec.qualityRulesSha()) || !rules.equals(policy.path("rulesSha256").asText())
            || !seeds.equals(j.steps().getFirst().result().path("hashes")))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        var plans=json.createObjectNode();
        for(var e:sheets.properties()) {
            var step=j.steps().stream().filter(x->x.label().equals(e.getKey()) && !x.action().equals("BASE")).findFirst().orElseThrow(AssetException::invalid);
            var q=step.qualityReport();
            if(!boundQuality(step,policy) || !e.getValue().equals(step.result().path("sha256")) || q.path("passed").asBoolean()
                || !reviews.path(step.label()).asText().equals(StyledAutoApproval.digest(q,json)) || !q.path("seedHashes").equals(seeds)
                || !step.action().equals(q.path("action").asText()) || !step.direction().equals(q.path("direction").asText()))throw new AssetException(409,"MOTION_CANDIDATE_STALE");
            if(grants.valueStream().anyMatch(g->g.at("/request/expectedSheetHashes/"+step.label()).equals(e.getValue())
                && g.at("/request/expectedReviewHashes/"+step.label()).equals(reviews.path(step.label()))))throw new AssetException(409,"MOTION_CANDIDATE_ALREADY_REQUESTED");
            int limit=StyledRecovery.limit(policy,false);
            boolean raw=step.result().has("rawEdit") && !q.at("/restoredReview/passed").asBoolean() && StyledRawMotion.genuinePass(q.path("rawEditReview"),step.action());
            boolean hold=step.action().equals("IDLE") && step.repairCount()==limit && !StyledIdleHold.derived(step.result())
                && StyledIdleHold.VERSION.equals(policy.path("idleHoldVersion").asText())
                && (StyledIdleHold.motionOnlyFailure(q) || StyledIdleHold.stillnessOnlyConflict(q) || StyledIdleHold.paletteOnlyConflict(q) || StyledIdleHold.replaceableFailure(q));
            if(!raw && !hold && (step.repairCount()>=limit || StyledIdleHold.derived(step.result())))throw new AssetException(409,"MOTION_REPAIR_BUDGET_EXHAUSTED");
            if(!raw && !hold && StyledMotionReview.unresolved(q) && StyledConfirmedMotionRepair.plan(q,step.action(),json)==null
                && (StyledMotionCandidate.plan(q,step.action(),json)==null || candidateUsed(id,step.label())))
                throw new AssetException(409,"MOTION_CANDIDATE_NO_EDIT_TARGET");
            plans.putObject(step.label()).put("sha256",e.getValue().asText()).put("reviewSha256",reviews.path(step.label()).asText())
                .put("startingRepairCount",step.repairCount()).put("repairLimit",limit);
        }
        var grant=grants.addObject().put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString()).put("rulesSha256",rules);
        grant.set("request",canonical);grant.set("plans",plans);
        for(String label:sheets.propertyNames())jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'motionCandidateResume',true,'result',result,'quality',quality_report,'repairCount',repair_count)),status='CHECKING'
            WHERE job_id=:id AND label=:label AND status='SUCCEEDED'
            """).param("id",id).param("label",label).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('motionCandidateVersion',:version,'motionCandidateResumes',CAST(:grants AS jsonb)),
              status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("version",StyledMotionCandidate.VERSION).param("grants",json.writeValueAsString(grants)).param("id",id).update();
        return job(id);
    }
    private boolean candidateUsed(UUID job,String label) {
        return jdbc.sql("SELECT EXISTS(SELECT 1 FROM shelter.styled_asset_steps s,jsonb_array_elements(s.attempt_history) a WHERE s.job_id=:id AND s.label=:label AND a->>'unconfirmedMotionCandidate'='true')")
            .param("id",job).param("label",label).query(Boolean.class).single();
    }
    /** Resume only a stored motion's malformed response, without granting a generation or resetting quality. */
    @Transactional public Job resumeQualityResponse(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedSheetSha256","expectedRulesSha256","label");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000),label=AssetInput.text(body,"label",80);
        String rules=AssetInput.text(body,"expectedRulesSha256",64),sheet=AssetInput.text(body,"expectedSheetSha256",64);var seeds=body.path("expectedSeedHashes");
        if(note.length()<20 || !rules.matches("[a-f0-9]{64}") || !sheet.matches("[a-f0-9]{64}") || !seeds.isObject() || seeds.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!seeds.path(d).asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);var policy=j.qualityPolicy();
        if(policy==null)throw new AssetException(409,"QUALITY_RESPONSE_RESUME_NOT_ALLOWED");
        var grants=json.createArrayNode();if(policy.path("qualityResponseResumes").isArray())grants.addAll((tools.jackson.databind.node.ArrayNode)policy.path("qualityResponseResumes"));
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",requestId.toString());
        for(var grant:grants)if(grant.path("request").path("requestId").asText().equalsIgnoreCase(requestId.toString())) {
            var recorded=(tools.jackson.databind.node.ObjectNode)grant.path("request").deepCopy();recorded.put("requestId",requestId.toString());
            if(recorded.equals(canonical))return j;throw new AssetException(409,"QUALITY_RESPONSE_RESUME_ALREADY_REQUESTED");
        }
        if(grants.valueStream().anyMatch(g->g.path("request").path("label").asText().equals(label)
            && g.path("responseProtocolVersion").asText().equals(StyledMotionReview.RESPONSE_VERSION)))
            throw new AssetException(409,"QUALITY_RESPONSE_RESUME_ALREADY_REQUESTED");
        if(!j.status().equals("FAILED") || !"QUALITY_MOTION_RESPONSE_INVALID".equals(j.failureCode()) || j.qualityApproval()!=null
            || !automaticSeedPassed(j) || !historicallyApprovedSeed(j) || policy.path("referenceOnly").asBoolean())
            throw new AssetException(409,"QUALITY_RESPONSE_RESUME_NOT_ALLOWED");
        if(!rules.equals(StyledSpriteCodec.qualityRulesSha()) || !rules.equals(policy.path("rulesSha256").asText())
            || !seeds.equals(j.steps().getFirst().result().path("hashes")))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        var failed=j.steps().stream().filter(s->s.status().equals("FAILED")).toList();
        if(failed.size()!=1 || !failed.getFirst().label().equals(label) || failed.getFirst().action().equals("BASE"))throw new AssetException(409,"QUALITY_RESPONSE_RESUME_NOT_ALLOWED");
        var step=failed.getFirst();
        if(step.result()==null || !sheet.equals(step.result().path("sha256").asText()) || step.qualityReport()==null
            || !Set.of("STARTED","RESPONSE_INVALID").contains(step.qualityReport().path("status").asText()))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        var grant=grants.addObject().put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString())
            .put("responseProtocolVersion",StyledMotionReview.RESPONSE_VERSION).put("startingRepairCount",step.repairCount());grant.set("request",canonical);
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'qualityResponseResume',true,'result',result,'quality',quality_report,'repairCount',repair_count)),quality_report=NULL,status='CHECKING'
            WHERE job_id=:id AND label=:l AND status='FAILED'
            """).param("id",id).param("l",label).update();
        jdbc.sql("UPDATE shelter.styled_learning_recoveries SET state='QUEUED',reason='RESPONSE_FORMAT_RESUME',updated_at=now() WHERE job_id=:id AND label=:l AND state='FAILED' AND reason='QUALITY_MOTION_RESPONSE_INVALID'")
            .param("id",id).param("l",label).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('qualityResponseResumes',CAST(:g AS jsonb)),
              status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("g",json.writeValueAsString(grants)).param("id",id).update();return job(id);
    }
    /** Resume a known, pre-purchase legacy prompt failure once after a composer upgrade. */
    @Transactional public Job resumePrompt(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","label","expectedSeedHashes","expectedRulesSha256","expectedPromptInputSha256");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000),label=AssetInput.text(body,"label",80);
        String rules=AssetInput.text(body,"expectedRulesSha256",64),input=AssetInput.text(body,"expectedPromptInputSha256",64);var seeds=body.path("expectedSeedHashes");
        if(note.length()<20 || !rules.matches("[a-f0-9]{64}") || !input.matches("[a-f0-9]{64}") || !seeds.isObject() || seeds.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!seeds.path(d).asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);var policy=j.qualityPolicy();
        if(policy==null)throw new AssetException(409,"PROMPT_RESUME_NOT_ALLOWED");
        var grants=json.createArrayNode();if(policy.path("promptResumes").isArray())grants.addAll((tools.jackson.databind.node.ArrayNode)policy.path("promptResumes"));
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",requestId.toString());
        for(var grant:grants)if(grant.path("request").path("requestId").asText().equalsIgnoreCase(requestId.toString())) {
            var recorded=(tools.jackson.databind.node.ObjectNode)grant.path("request").deepCopy();recorded.put("requestId",requestId.toString());
            if(recorded.equals(canonical))return j;throw new AssetException(409,"PROMPT_RESUME_ALREADY_REQUESTED");
        }
        if(grants.valueStream().anyMatch(g->g.path("request").path("label").asText().equals(label)
            && g.path("composerVersion").asText().equals(StyledLessonPromptAgent.VERSION)))throw new AssetException(409,"PROMPT_RESUME_ALREADY_REQUESTED");
        if(!j.status().equals("FAILED") || !Set.of("LESSON_PROMPT_INVALID","LESSON_PROMPT_MEANING_LOST").contains(Objects.toString(j.failureCode(),""))
            || j.qualityApproval()!=null || !automaticSeedPassed(j) || !recordedSeedApproval(j) || policy.path("referenceOnly").asBoolean()
            || j.steps().stream().anyMatch(s->!Set.of("SUCCEEDED","FAILED","PENDING").contains(s.status())))
            throw new AssetException(409,"PROMPT_RESUME_NOT_ALLOWED");
        if(!rules.equals(StyledSpriteCodec.qualityRulesSha()) || !rules.equals(policy.path("rulesSha256").asText())
            || !seeds.equals(j.steps().getFirst().result().path("hashes")))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        var failed=j.steps().stream().filter(s->s.status().equals("FAILED")).toList();
        if(failed.size()!=1 || !failed.getFirst().label().equals(label) || failed.getFirst().action().equals("BASE"))throw new AssetException(409,"PROMPT_RESUME_NOT_ALLOWED");
        // No provider receipt/reservation may exist for the failed current attempt. Earlier paid attempts remain archived.
        int clean=jdbc.sql("""
            SELECT count(*) FROM shelter.styled_asset_steps WHERE job_id=:j AND label=:l
              AND provider_job_id IS NULL AND provider_result IS NULL AND submitted_at IS NULL AND result IS NULL
              AND (request_sha256 IS NULL OR (request_sha256=attempt_history->-1->>'requestSha256'
                AND attempt_history->-1->'result'->>'sha256' IS NOT NULL AND attempt_history->-1->>'providerJobId' IS NOT NULL))
            """)
            .param("j",id).param("l",label).query(Integer.class).single();
        int known=jdbc.sql("""
            SELECT count(*) FROM shelter.styled_lesson_prompts p JOIN shelter.styled_asset_steps s ON s.job_id=p.job_id AND s.label=p.label
            WHERE p.job_id=:j AND p.label=:l AND p.input_sha256=:h AND p.state='FAILED' AND p.failure_code=:code
              AND p.input->>'version' IN ('all-lessons-compact-v1','complete-prompt-compact-v2','complete-prompt-compact-v3','complete-prompt-compact-v4','complete-prompt-compact-v5','complete-prompt-compact-v5/visual-warnings-v1','complete-prompt-compact-v6','complete-prompt-compact-v6/visual-warnings-v1') AND p.input->'lessons'=s.learned_lessons
              AND p.input_sha256=(SELECT input_sha256 FROM shelter.styled_lesson_prompts WHERE job_id=:j AND label=:l ORDER BY created_at DESC LIMIT 1)
            """)
            .param("j",id).param("l",label).param("h",input).param("code",j.failureCode()).query(Integer.class).single();
        if(clean!=1 || known!=1)throw new AssetException(409,"PROMPT_RESUME_NOT_ALLOWED");
        var grant=grants.addObject().put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString())
            .put("composerVersion",StyledLessonPromptAgent.VERSION).put("startingRepairCount",failed.getFirst().repairCount());grant.set("request",canonical);
        // Keep the last image attempt intact: repair paths read it as their source.
        jdbc.sql("UPDATE shelter.styled_asset_steps SET status='PENDING' WHERE job_id=:j AND label=:l AND status='FAILED'")
            .param("j",id).param("l",label).update();
        jdbc.sql("UPDATE shelter.styled_learning_recoveries SET state='QUEUED',reason='PROMPT_VERSION_RESUME',updated_at=now() WHERE job_id=:j AND label=:l AND state='FAILED' AND reason=:code")
            .param("j",id).param("l",label).param("code",j.failureCode()).update();
        jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('promptResumes',CAST(:g AS jsonb)),status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:j")
            .param("g",json.writeValueAsString(grants)).param("j",id).update();return job(id);
    }
    /** Explicit per-job product-policy change. Existing approved packs and paid receipts stay immutable. */
    @Transactional public Job visualWarnings(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedRulesSha256");
        UUID request=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000),rules=AssetInput.text(body,"expectedRulesSha256",64);
        if(note.length()<20 || !rules.matches("[a-f0-9]{64}"))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        var policy=j.qualityPolicy();var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",request.toString());
        if(policy==null)throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
        if(policy.has("visualWarningTransition")) {
            if(policy.at("/visualWarningTransition/request").equals(canonical))return j;
            throw new AssetException(409,"VISUAL_WARNING_TRANSITION_CONFLICT");
        }
        if(StyledVisualWarnings.enabled(policy) || policy.path("referenceOnly").asBoolean() || !StyledRecovery.enabled(policy)
            || !StyledAutoApproval.enabled(policy) || j.qualityApproval()!=null
            || !Set.of("SEED_REVIEW","REVIEW","FAILED").contains(j.status())
            || j.steps().isEmpty() || j.steps().getFirst().result()==null
            || j.steps().stream().anyMatch(s->!Set.of("SUCCEEDED","FAILED","PENDING").contains(s.status())))
            throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
        if(!rules.equals(StyledSpriteCodec.qualityRulesSha()) || !rules.equals(policy.path("rulesSha256").asText())
            || !body.path("expectedSeedHashes").equals(j.steps().getFirst().result().path("hashes")))throw new AssetException(409,"QUALITY_RECHECK_STALE");
        if(j.status().equals("FAILED") && !Set.of("LESSON_PROMPT_INVALID","LESSON_PROMPT_MEANING_LOST").contains(Objects.toString(j.failureCode(),"")))
            throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
        for(var s:j.steps()) {
            if(s.status().equals("SUCCEEDED"))continue;
            if(s.action().equals("BASE"))throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
            var row=jdbc.sql("""
                SELECT jsonb_build_object('provider',provider_job_id,'request',request_sha256,'submitted',submitted_at,
                  'providerResult',provider_result,'result',result,'history',attempt_history)::text
                FROM shelter.styled_asset_steps WHERE job_id=:j AND label=:l
                """).param("j",id).param("l",s.label()).query(String.class).single();var saved=json.readTree(row);
            if(!saved.path("provider").isNull() || !saved.path("submitted").isNull() || !saved.path("providerResult").isNull() || !saved.path("result").isNull())
                throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
            if(s.status().equals("PENDING") && s.repairCount()==0 && saved.path("request").isNull())continue;
            // Only a proven pre-purchase prompt failure can reuse the last definitively completed image.
            var history=saved.path("history");var last=history.isEmpty()?json.createObjectNode():history.get(history.size()-1);
            var image=last.path("result");var report=last.path("quality");
            int known=jdbc.sql("""
                SELECT count(*) FROM shelter.styled_lesson_prompts p JOIN shelter.styled_asset_steps s ON s.job_id=p.job_id AND s.label=p.label
                WHERE p.job_id=:j AND p.label=:l AND p.state='FAILED' AND p.failure_code=:code AND p.input->'lessons'=s.learned_lessons
                  AND p.input_sha256=(SELECT input_sha256 FROM shelter.styled_lesson_prompts WHERE job_id=:j AND label=:l ORDER BY created_at DESC LIMIT 1)
                """).param("j",id).param("l",s.label()).param("code",j.failureCode(),java.sql.Types.VARCHAR).query(Integer.class).single();
            if(!s.status().equals("FAILED") || known!=1 || !last.path("providerJobId").asText().matches("[a-fA-F0-9-]{36}")
                || (!saved.path("request").isNull() && !saved.path("request").equals(last.path("requestSha256")))
                || image.path("frameSize").asInt()!=40 || image.path("frameCount").asInt()!=9
                || !image.path("sha256").asText().matches("[a-f0-9]{64}") || !image.path("sha256").equals(report.path("inputSha256"))
                || !image.path("key").asText().startsWith(dog+"/"+id+"/native-32/sheets/"))throw new AssetException(409,"VISUAL_WARNING_TRANSITION_NOT_ALLOWED");
            jdbc.sql("""
                UPDATE shelter.styled_asset_steps SET result=CAST(:r AS jsonb),quality_report=NULL,status='CHECKING',request_sha256=NULL,
                  attempt_history=attempt_history || jsonb_build_array(jsonb_build_object('visualWarningReuse',true,'requestId',:request,'priorQuality',quality_report,'at',now()))
                WHERE job_id=:j AND label=:l
                """).param("r",json.writeValueAsString(image)).param("request",request.toString()).param("j",id).param("l",s.label()).update();
        }
        var next=(tools.jackson.databind.node.ObjectNode)policy.deepCopy();next.put("visualWarnings",StyledVisualWarnings.VERSION);
        next.putObject("visualWarningTransition").put("requestedBy",actor.userId().toString()).put("at",Instant.now().toString()).set("request",canonical);
        // Retain valid strict reports unchanged. An unresolved seed gets one advisory observation of its saved bytes.
        if(!StyledVisualWarnings.seed(new Job(j.id(),j.dogId(),j.status(),j.failureCode(),j.pipelineVersion(),j.steps(),j.seedReview(),j.actionPlan(),j.generationPlan(),next,j.qualityApproval()),json))
            jdbc.sql("UPDATE shelter.styled_asset_steps SET status='CHECKING',attempt_history=attempt_history || jsonb_build_array(jsonb_build_object('visualWarningSeedReview',true,'quality',quality_report,'result',result)),quality_report=NULL WHERE job_id=:j AND action='BASE'").param("j",id).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=CAST(:p AS jsonb),status='QUEUED',failure_code=NULL,
              next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:j
            """).param("p",json.writeValueAsString(next)).param("j",id).update();return job(id);
    }
    private Step failedTimeoutStep(Job j) {
        if(!j.status().equals("FAILED") || !"QUALITY_AI_TIMEOUT".equals(j.failureCode()) || j.qualityApproval()!=null
            || j.qualityPolicy()==null || j.qualityPolicy().path("referenceOnly").asBoolean()
            || !StyledRecovery.enabled(j.qualityPolicy()) || !StyledAutoApproval.enabled(j.qualityPolicy()) || !historicallyApprovedSeed(j))
            throw new AssetException(409,"QUALITY_TIMEOUT_RESUME_NOT_ALLOWED");
        var failed=j.steps().stream().filter(s->s.status().equals("FAILED")).toList();
        if(failed.size()!=1 || failed.getFirst().action().equals("BASE")
            || j.steps().stream().anyMatch(s->!Set.of("SUCCEEDED","FAILED","PENDING").contains(s.status())))
            throw new AssetException(409,"QUALITY_TIMEOUT_RESUME_NOT_ALLOWED");
        return failed.getFirst();
    }
    /** Expose only hashes and progress; the cached provider image stays private on the server. */
    @Transactional public JsonNode qualityTimeoutCheckpoint(UUID subject,UUID dog,UUID id) {
        access.requireDogForWrite(subject,dog);properties.requireEnabled();lock(id);var j=job(id);
        if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);var step=failedTimeoutStep(j);
        var saved=timeoutCheckpoint(id,step.label());if(!StyledQualityTimeout.started(saved))throw new AssetException(409,"QUALITY_TIMEOUT_CHECKPOINT_MISSING");
        var value=json.createObjectNode().put("label",step.label()).put("phase",saved.path("phase").asText())
            .put("checkpointSha256",StyledAutoApproval.digest(saved.path("payload"),json)).put("repairCount",step.repairCount())
            .put("retriesUsed",timeoutRetries(id,step.label())).put("retryLimit",StyledQualityTimeout.LIMIT)
            .put("rulesSha256",j.qualityPolicy().path("rulesSha256").asText()).put("currentRulesSha256",StyledSpriteCodec.qualityRulesSha());
        value.set("seedHashes",j.steps().getFirst().result().path("hashes"));return value;
    }
    /** A scoped continuation, never an operator reset or a new image submission. */
    @Transactional public Job resumeQualityTimeout(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","label","expectedSeedHashes","expectedCheckpointSha256","expectedSheetHashes","expectedRulesSha256");
        UUID request=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000),label=AssetInput.text(body,"label",80);
        String rules=AssetInput.text(body,"expectedRulesSha256",64),digest=AssetInput.text(body,"expectedCheckpointSha256",64);
        var seeds=body.path("expectedSeedHashes");var sheets=body.path("expectedSheetHashes");
        if(note.length()<20 || !rules.matches("[a-f0-9]{64}") || !digest.matches("[a-f0-9]{64}") || !seeds.isObject() || seeds.size()!=4
            || StyledSpriteCodec.DIRECTIONS.stream().anyMatch(d->!seeds.path(d).asText().matches("[a-f0-9]{64}"))
            || !sheets.isObject() || sheets.size()>StyledSpriteCodec.ACTIONS.size()*StyledSpriteCodec.DIRECTIONS.size() || sheets.valueStream().anyMatch(s->!s.asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);var policy=j.qualityPolicy();
        var grants=json.createArrayNode();if(policy!=null && policy.path("qualityTimeoutResumes").isArray())grants.addAll((tools.jackson.databind.node.ArrayNode)policy.path("qualityTimeoutResumes"));
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",request.toString());
        for(var g:grants)if(g.at("/request/requestId").asText().equals(request.toString())) {
            if(g.path("request").equals(canonical))return j;throw new AssetException(409,"QUALITY_TIMEOUT_RESUME_ALREADY_REQUESTED");
        }
        var step=failedTimeoutStep(j);var saved=timeoutCheckpoint(id,label);int used=timeoutRetries(id,label);
        if(!step.label().equals(label) || !StyledQualityTimeout.started(saved)
            || !digest.equals(StyledAutoApproval.digest(saved.path("payload"),json))
            || !seeds.equals(j.steps().getFirst().result().path("hashes")) || !rules.equals(policy.path("rulesSha256").asText()))
            throw new AssetException(409,"QUALITY_TIMEOUT_RESUME_STALE");
        if(used>=StyledQualityTimeout.LIMIT || grants.valueStream().anyMatch(g->g.at("/request/label").asText().equals(label)))
            throw new AssetException(409,"QUALITY_TIMEOUT_RETRIES_EXHAUSTED");
        boolean changed=!rules.equals(StyledSpriteCodec.qualityRulesSha());
        if(!changed && !sheets.isEmpty())throw new AssetException(409,"QUALITY_RULES_UNCHANGED");
        var plans=json.createObjectNode();
        for(var entry:sheets.properties()) {
            var held=j.steps().stream().filter(s->s.label().equals(entry.getKey()) && !s.action().equals("BASE") && s.status().equals("SUCCEEDED")).findFirst().orElseThrow(AssetException::invalid);
            if(!boundQuality(held,policy) || held.qualityReport().path("passed").asBoolean()
                || !entry.getValue().equals(held.result().path("sha256")))throw new AssetException(409,"MOTION_REPAIR_RESUME_STALE");
            int limit=StyledRecovery.limit(policy,false);
            if(held.repairCount()>=limit || StyledIdleHold.derived(held.result()))throw new AssetException(409,"MOTION_REPAIR_BUDGET_EXHAUSTED");
            plans.putObject(held.label()).put("sha256",entry.getValue().asText()).put("startingRepairCount",held.repairCount()).put("repairLimit",limit);
        }
        var grant=grants.addObject().put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString())
            .put("rulesSha256",StyledSpriteCodec.qualityRulesSha()).put("startingRepairCount",step.repairCount()).put("checkpointPhase",saved.path("phase").asText());
        grant.set("request",canonical);grant.set("plans",plans);grant.set("previousSeedApproval",j.seedReview());
        if(changed)jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'qualityTimeoutRulesRecheck',true,'result',result,'quality',quality_report,'repairCount',repair_count,'learnedLessons',learned_lessons)),
              quality_report=NULL,learned_lessons='[]'::jsonb,status='CHECKING' WHERE job_id=:id AND status='SUCCEEDED'
            """).param("id",id).update();
        int delay=StyledQualityTimeout.delay(used);recordTimeoutRetry(id,label,saved,used,delay,true);
        jdbc.sql("""
            UPDATE shelter.styled_learning_recoveries SET state='QUEUED',reason='QUALITY_TIMEOUT_RESUME',updated_at=now()
            WHERE job_id=:id AND label=:l AND state='FAILED' AND reason='QUALITY_AI_TIMEOUT'
            """).param("id",id).param("l",label).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('qualityTimeoutResumes',CAST(:grants AS jsonb),
              'qualityTimeoutVersion',:version,'rulesSha256',:rules,'rulesRevision',:revision),
              seed_review=CASE WHEN :changed THEN NULL ELSE seed_review END,status='QUEUED',failure_code=NULL,
              next_run_at=now()+(:delay * interval '1 second'),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("grants",json.writeValueAsString(grants)).param("version",StyledQualityTimeout.VERSION).param("rules",StyledSpriteCodec.qualityRulesSha())
            .param("revision",StyledSpriteCodec.qualityRules(json).path("revision").asText()).param("changed",changed).param("delay",delay).param("id",id).update();
        return job(id);
    }
    private boolean historicallyApprovedSeed(Job j) {
        return recordedSeedApproval(j) && j.steps().getFirst().qualityReport().path("passed").asBoolean();
    }
    private boolean recordedSeedApproval(Job j) {
        if(j.steps().isEmpty() || j.seedReview()==null)return false;
        var base=j.steps().getFirst();var r=base.qualityReport();var approval=j.seedReview();
        // The caller also enforces its current policy. WARN_ONLY approval keeps
        // a warning truthful; it does not require manufacturing a visual pass.
        return base.result()!=null && r!=null
            && r.path("rulesSha256").equals(j.qualityPolicy().path("rulesSha256"))
            && approval.path("actor").asText().equals("SYSTEM") && approval.path("decision").asText().equals("APPROVE")
            && approval.path("hashes").equals(base.result().path("hashes"))
            && approval.path("reportSha256").asText().equals(StyledAutoApproval.digest(r,json));
    }
    static boolean motionResumeAllowed(Work w) {
        if(w.character() || !w.status().equals("CHECKING") || w.qualityPolicy()==null || w.result()==null)return false;
        for(var grant:w.qualityPolicy().path("qualityTimeoutResumes")) {
            var plan=grant.path("plans").path(w.label());
            if(StyledQualityTimeout.enabled(w.qualityPolicy()) && grant.path("rulesSha256").asText().equals(StyledSpriteCodec.qualityRulesSha())
                && plan.path("sha256").equals(w.result().path("sha256")) && plan.path("startingRepairCount").asInt(-1)==w.repairCount()
                && plan.path("repairLimit").asInt(-1)==StyledRecovery.limit(w.qualityPolicy(),false))return true;
        }
        for(var g:w.qualityPolicy().path("motionCandidateResumes")) {
            var p=g.path("plans").path(w.label());
            if(StyledMotionCandidate.enabled(w.qualityPolicy()) && g.path("rulesSha256").asText().equals(StyledSpriteCodec.qualityRulesSha())
                && p.path("sha256").equals(w.result().path("sha256")) && p.path("startingRepairCount").asInt(-1)==w.repairCount()
                && p.path("repairLimit").asInt(-1)==StyledRecovery.limit(w.qualityPolicy(),false) && w.qualityReport()!=null
                && p.path("reviewSha256").asText().equals(StyledAutoApproval.digest(w.qualityReport(),JsonMapper.builder().build())))return true;
        }
        var grant=w.qualityPolicy().path("motionRepairResume");var plan=grant.path("plans").path(w.label());
        return grant.path("requestId").asText().matches("[a-f0-9-]{36}")
            && grant.path("rulesSha256").asText().equals(StyledSpriteCodec.qualityRulesSha())
            && plan.path("sha256").equals(w.result().path("sha256"))
            && plan.path("startingRepairCount").asInt(-1)==w.repairCount()
            && plan.path("repairLimit").asInt(-1)==StyledRecovery.limit(w.qualityPolicy(),false);
    }
    /** Adopt the separately reviewed provider image, never relabel the rejected postprocessed image. */
    @Transactional public boolean adoptRawMotion(Work w,JsonNode previousReport,JsonNode previous,StyledRawMotion.Candidate candidate) {
        if(!authorized(w))return true;
        if(!StyledRawMotion.eligible(w,previousReport,previous))return false;
        var j=job(w.id());var seeds=j.steps().getFirst().result().path("hashes");
        if(!automaticSeedPassed(j) || !historicallyApprovedSeed(j)
            || !StyledRawMotion.bound(candidate.result(),candidate.report(),seeds,w.direction(),json)
            || !previous.path("sha256").equals(candidate.result().at("/derivation/sourceMotionSha256"))
            || !previous.at("/rawEdit/sha256").equals(candidate.result().path("sha256"))
            || !previousReport.path("rawEditReview").equals(candidate.result().at("/derivation/rawProviderReview")))
            throw new AssetException(409,"RAW_MOTION_SOURCE_CHANGED");
        int changed=jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'rawMotionAdoption',true,'providerJobId',provider_job_id,'submittedAt',submitted_at,'requestSha256',request_sha256,
              'result',CAST(:r AS jsonb),'quality',CAST(:q AS jsonb),'repairCount',repair_count,'learnedLessons',learned_lessons)),
              quality_report=CAST(:checked AS jsonb) WHERE job_id=:id AND label=:l AND status IN ('PERSISTING','CHECKING')
            """).param("r",json.writeValueAsString(previous)).param("q",json.writeValueAsString(previousReport))
            .param("checked",json.writeValueAsString(candidate.report())).param("id",w.id()).param("l",w.label()).update();
        if(changed!=1)throw new AssetException(409,"RAW_MOTION_STATE_CHANGED");
        // This outer transaction commits the chosen report, result and pack decision atomically.
        success(w,candidate.result());return true;
    }

    @Transactional public boolean idleHoldCheckpoint(Work w,JsonNode report,JsonNode previous,JsonNode derived) {
        if(!authorized(w))return true;
        if(!StyledIdleHold.eligible(w,report,previous))return false;
        var j=job(w.id());var base=j.steps().getFirst().result();
        if(!automaticSeedPassed(j) || j.seedReview()==null || !j.seedReview().path("hashes").equals(base.path("hashes"))
            || !base.path("hashes").equals(derived.at("/derivation/seedHashes")) || !StyledIdleHold.derived(derived)
            || !previous.path("sha256").equals(derived.at("/derivation/sourceMotionSha256")))throw new AssetException(409,"IDLE_HOLD_SOURCE_CHANGED");
        int changed=jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'idleHoldFallback',true,'providerJobId',provider_job_id,'submittedAt',submitted_at,'requestSha256',request_sha256,
              'result',CAST(:r AS jsonb),'quality',CAST(:q AS jsonb),'repairCount',repair_count,'learnedLessons',learned_lessons)),
              status='PERSISTING',provider_job_id=NULL,submitted_at=NULL,request_sha256=NULL,provider_result=CAST(:d AS jsonb),
              result=NULL,quality_report=NULL WHERE job_id=:id AND label=:l AND status IN ('PERSISTING','CHECKING')
            """).param("r",json.writeValueAsString(previous)).param("q",json.writeValueAsString(report)).param("d",json.writeValueAsString(derived))
            .param("id",w.id()).param("l",w.label()).update();
        if(changed!=1)throw new AssetException(409,"IDLE_HOLD_STATE_CHANGED");
        defer(w,0);return true;
    }

    /** Resume only the recorded pre-vision recheck failure, after a new rule deployment. */
    private boolean failedSeedRecheck(Job j) {
        if(!j.status().equals("FAILED") || !"RECOVERY_INPUT_CHANGED".equals(j.failureCode())
            || !StyledRecovery.enabled(j.qualityPolicy()) || !StyledSeedRepair.enabled(j.qualityPolicy())
            || !j.qualityPolicy().path("recheckFromRulesSha256").asText().matches("[a-f0-9]{64}") || j.steps().isEmpty())return false;
        var base=j.steps().getFirst();
        if(!base.action().equals("BASE") || !base.status().equals("FAILED") || base.repairCount()<1
            || base.result()==null || base.qualityReport()!=null)return false;
        var history=jdbc.sql("SELECT attempt_history->-1 FROM shelter.styled_asset_steps WHERE job_id=:id AND action='BASE'")
            .param("id",j.id()).query(String.class).optional().orElse(null);
        if(history==null)return false;var previous=json.readTree(history);
        return previous.path("qualityRecheck").asBoolean() && previous.path("repairCount").asInt(-1)==base.repairCount()
            && previous.path("result").equals(base.result());
    }
    /** Explicit, hash-bound continuations are bounded per clip/strategy; old requests never buy another attempt. */
    @Transactional public Job continueRepair(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedSeedHashes","expectedSheetHashes");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000);
        var expected=body.path("expectedSheetHashes");
        if(note.length()<20 || !expected.isObject() || expected.isEmpty() || expected.size()>StyledSpriteCodec.ACTIONS.size()*StyledSpriteCodec.DIRECTIONS.size()
            || expected.properties().stream().anyMatch(e->!e.getValue().isTextual() || !e.getValue().asText().matches("[a-f0-9]{64}")))throw AssetException.invalid();
        var canonical=new TreeMap<String,Object>();canonical.put("note",note);
        for(String field:List.of("expectedSeedHashes","expectedSheetHashes")) {
            var sorted=new TreeMap<String,String>();body.path(field).properties().forEach(e->sorted.put(e.getKey(),e.getValue().asText()));canonical.put(field,sorted);
        }
        String requestSha=StyledSpriteCodec.sha(json.writeValueAsBytes(canonical));
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        var policy=j.qualityPolicy();
        if(policy==null)throw new AssetException(409,"MOTION_CONTINUATION_NOT_ALLOWED");
        var prior=policy.path("repairContinuation");
        var grants=new ArrayList<JsonNode>();
        var history=policy.path("repairContinuationHistory");
        if(!history.isMissingNode()) {
            if(!history.isArray() || history.size()>64)throw new AssetException(409,"MOTION_CONTINUATION_NOT_ALLOWED");
            history.forEach(grants::add);
        }
        if(!prior.isMissingNode())grants.add(prior);
        for(var grant:grants)if(grant.path("requestId").asText().equals(requestId.toString())) {
            if(grant.path("requestSha256").asText().equals(requestSha))return j;
            throw new AssetException(409,"MOTION_CONTINUATION_IDEMPOTENCY_CONFLICT");
        }
        if(!j.status().equals("REVIEW") || !j.complete() || policy.path("referenceOnly").asBoolean()
            || !StyledSpriteCodec.qualityRulesSha().equals(policy.path("rulesSha256").asText()))throw new AssetException(409,"MOTION_CONTINUATION_NOT_ALLOWED");
        var seeds=j.steps().getFirst().result().path("hashes");
        if(!seeds.equals(body.path("expectedSeedHashes")) || j.seedReview()==null || !seeds.equals(j.seedReview().path("hashes")) || !seedQualityPassed(j))
            throw new AssetException(409,"SEED_REVIEW_STALE");
        var plans=new TreeMap<String,Map<String,Object>>();
        for(var item:expected.properties()) {
            var step=j.steps().stream().filter(s->s.label().equals(item.getKey())).findFirst().orElseThrow(AssetException::invalid);
            if(step.action().equals("BASE") || step.qualityReport()==null || step.qualityReport().path("passed").asBoolean()
                || !item.getValue().asText().equals(step.result().path("sha256").asText())
                || !boundQuality(step,policy))throw new AssetException(409,"MOTION_CONTINUATION_STALE");
            var used=grants.stream().map(g->g.path("plans").path(step.label())).filter(JsonNode::isObject).toList();
            boolean first=step.repairCount()==2 && used.isEmpty();
            boolean mirroredIdle=step.action().equals("IDLE") && step.repairCount()==3 && used.size()==1
                && used.getFirst().path("attempt").asInt()==3
                && StyledSpriteCodec.MIRROR_VERSION.equals(used.getFirst().path("strategy").asText())
                && StyledSpriteCodec.MIRROR_VERSION.equals(step.result().at("/derivation/strategy").asText())
                && step.qualityReport().path("issues").isArray() && !step.qualityReport().path("issues").isEmpty()
                && step.qualityReport().path("issues").valueStream().allMatch(n->n.asText().equals("IDLE_MOTION"));
            if(!first && !mirroredIdle)throw new AssetException(409,"MOTION_CONTINUATION_ALREADY_USED");
            var plan=new TreeMap<String,Object>();plan.put("attempt",step.repairCount()+1);plan.put("previousSha256",item.getValue().asText());
            String opposite=step.direction().equals("west")?"east":step.direction().equals("east")?"west":"";
            var source=j.steps().stream().filter(s->s.action().equals(step.action()) && opposite.equals(s.direction())
                && s.qualityReport()!=null && s.qualityReport().path("passed").asBoolean() && boundQuality(s,policy)).findFirst();
            // A quiet idle uses its own approved pose; do not inherit another clip's internal shading/leg movement.
            if(step.action().equals("IDLE"))plan.put("strategy",StyledSpriteCodec.SEED_IDLE_VERSION);
            else if(!opposite.isEmpty() && Set.of("WALK","SIT").contains(step.action()) && source.isPresent()) {
                plan.put("strategy",StyledSpriteCodec.MIRROR_VERSION);plan.put("sourceLabel",source.get().label());
                plan.put("sourceDirection",opposite);plan.put("sourceSha256",source.get().result().path("sha256").asText());
            } else throw new AssetException(409,"MOTION_CONTINUATION_SOURCE_REQUIRED");
            plans.put(step.label(),plan);
        }
        var grant=Map.of("requestId",requestId,"requestSha256",requestSha,"note",note,"requestedBy",actor.userId(),
            "requestedAt",Instant.now(),"seedHashes",seeds,"plans",plans);
        for(String label:plans.keySet())jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'continuationRequestId',CAST(:request AS text),'providerJobId',provider_job_id,'submittedAt',submitted_at,
              'requestSha256',request_sha256,'result',result,'quality',quality_report,'repairCount',repair_count,'learnedLessons',learned_lessons)),
              repair_count=:attempt,status='PENDING',provider_job_id=NULL,submitted_at=NULL,request_sha256=NULL,provider_result=NULL,
              result=NULL,learned_lessons='[]'::jsonb WHERE job_id=:id AND label=:l
            """).param("request",requestId.toString()).param("attempt",plans.get(label).get("attempt")).param("id",id).param("l",label).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('repairContinuation',CAST(:g AS jsonb),'repairContinuationHistory',CAST(:history AS jsonb)),
              status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("g",json.writeValueAsString(grant)).param("history",json.writeValueAsString(grants)).param("id",id).update();
        return job(id);
    }
    private boolean boundQuality(Step step,JsonNode policy) {
        return step.result()!=null && step.qualityReport()!=null
            && step.result().path("sha256").asText().equals(step.qualityReport().path("inputSha256").asText())
            && policy.path("rulesSha256").asText().equals(step.qualityReport().path("rulesSha256").asText());
    }
    private boolean seedQualityPassed(Job j) {
        if(StyledGenerationPublication.enabled(j.qualityPolicy()))return StyledGenerationPublication.seed(j);
        if(StyledVisualWarnings.enabled(j.qualityPolicy()))return StyledVisualWarnings.seed(j,json);
        var step=j.steps().getFirst();return StyledSeedQualityAgent.passed(step.qualityReport(),step.result()==null?json.createObjectNode():step.result().path("hashes"),j.qualityPolicy());
    }
    private boolean qualityPassed(Job j) {if(StyledVisualWarnings.enabled(j.qualityPolicy()))return StyledVisualWarnings.pack(j,json);return seedQualityPassed(j) && (j.qualityPolicy()==null || j.steps().stream().skip(1).allMatch(s->s.qualityReport()!=null && s.qualityReport().path("passed").asBoolean()));}
    private boolean automaticSeedPassed(Job j) {
        if(StyledGenerationPublication.enabled(j.qualityPolicy()))return StyledGenerationPublication.seed(j);
        if(!StyledAutoApproval.seed(j,json) || !lessonsBound(j.id(),true))return false;
        String expected=jdbc.sql("SELECT styled_input->>'sourcePhotoSha256' FROM shelter.asset_jobs WHERE id=:id")
            .param("id",j.id()).query(String.class).single();
        return j.steps().getFirst().qualityReport().path("photoSha256").asText().equals(expected);
    }
    private boolean lessonsBound(UUID id,boolean seedOnly) {
        return jdbc.sql("""
            SELECT count(*) FROM shelter.styled_asset_steps s WHERE s.job_id=:id AND (:seedOnly=false OR s.action='BASE')
              AND (s.quality_report->'learnedLessons' IS DISTINCT FROM s.learned_lessons
                OR EXISTS(SELECT 1 FROM jsonb_array_elements(s.learned_lessons) item
                  WHERE NOT EXISTS(SELECT 1 FROM shelter.styled_quality_lessons l WHERE l.id::text=item->>'id'
                    AND l.status='ACTIVE' AND l.candidate_sha256=item->>'sha256')))
            """).param("id",id).param("seedOnly",seedOnly).query(Integer.class).single()==0;
    }
    private void approveSeeds(Job j) {
        JsonNode evidence;
        if(StyledGenerationPublication.enabled(j.qualityPolicy())) {
            evidence=StyledGenerationPublication.seedBinding(j,json,j.qualityPolicy().at("/photoPreparation/photoSha256").asText());
        } else evidence=StyledAutoApproval.seedEvidence(j,json);
        jdbc.sql("UPDATE shelter.asset_jobs SET seed_review=CAST(:r AS jsonb) WHERE id=:id")
            .param("r",json.writeValueAsString(evidence)).param("id",j.id()).update();
    }
    private Job normalizeRawEvidence(Job j) {
        for(var step:j.steps().subList(1,j.steps().size())) {
            var r=step.result();var q=step.qualityReport();var seeds=j.steps().getFirst().result().path("hashes");
            if(!StyledRawMotion.derived(r) || StyledRawMotion.bound(r,q,seeds,step.direction(),json))continue;
            var history=jdbc.sql("SELECT attempt_history::text FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:label")
                .param("id",j.id()).param("label",step.label()).query(String.class).single();
            for(var archive:json.readTree(history)) {
                var normalized=StyledRawMotion.normalizeLegacy(r,q,seeds,step.direction(),archive,json);if(normalized==null)continue;
                jdbc.sql("""
                    UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
                      'rawEvidenceNormalization',true,'result',result,'quality',quality_report,'repairCount',repair_count)),result=CAST(:r AS jsonb)
                    WHERE job_id=:id AND label=:label
                    """).param("r",json.writeValueAsString(normalized)).param("id",j.id()).param("label",step.label()).update();break;
            }
        }
        return job(j.id());
    }
    private void finishPack(Job j) {
        if(StyledGenerationPublication.enabled(j.qualityPolicy())) {
            if(!StyledGenerationPublication.pack(j)){status(j.id(),"FAILED","IMPORT_GENERATED_FILES_INVALID");return;}
            if(j.seedReview()==null || !j.seedReview().path("hashes").equals(j.steps().getFirst().result().path("hashes"))) {
                approveSeeds(j);j=job(j.id());
            }
            jdbc.sql("""
                UPDATE shelter.asset_jobs SET status='APPROVED',quality_approval=CAST(:e AS jsonb),reviewed_by=NULL,
                  reviewed_at=now(),failure_code=NULL,lease_token=NULL,lease_until=NULL WHERE id=:id
                """).param("e",StyledGenerationPublication.delivery(j,json).toString()).param("id",j.id()).update();
            jdbc.sql("UPDATE shelter.public_import_items SET next_run_at=now() WHERE job_id=:id AND stage='QUEUED'")
                .param("id",j.id()).update();return;
        }
        if(!StyledVisualWarnings.enabled(j.qualityPolicy()) && automaticSeedPassed(j) && j.complete() && qualityPassed(j))j=normalizeRawEvidence(j);
        if(automaticSeedPassed(j) && StyledAutoApproval.pack(j,json) && lessonsBound(j.id(),false)) {
            jdbc.sql("""
                UPDATE shelter.asset_jobs SET status='APPROVED',quality_approval=CAST(:a AS jsonb),
                  reviewed_by=NULL,reviewed_at=now(),failure_code=NULL,lease_token=NULL,lease_until=NULL WHERE id=:id
                """).param("a",json.writeValueAsString(StyledAutoApproval.packEvidence(j,json))).param("id",j.id()).update();
        } else status(j.id(),"REVIEW",qualityPassed(j)?
            (StyledAutoApproval.enabled(j.qualityPolicy())?"AUTO_APPROVAL_EVIDENCE_REQUIRED":null):
                j.steps().stream().skip(1).anyMatch(s->StyledMotionReview.unresolved(s.qualityReport()))?"MOTION_OBSERVATION_UNCERTAIN":"QUALITY_REPAIR_EXHAUSTED");
    }
    @Transactional public Job recover(UUID subject,UUID id,JsonNode body) {
        operator(subject);properties.requireEnabled();lock(id);legacy.valid(id,true);var j=job(id);
        AssetInput.fields(body,"providerJobId");
        if("PROVIDER_JOB_FAILED".equals(j.failureCode()) && jdbc.sql("SELECT count(*) FROM shelter.styled_learning_recoveries WHERE job_id=:j AND state='FAILED' AND required_lessons<>'[]'::jsonb")
            .param("j",id).query(Integer.class).single()>0)throw new AssetException(409,"LEARNING_PROVIDER_RETRY_FORBIDDEN");
        if(j.status().equals("OUTCOME_UNKNOWN")) {
            UUID provider=AssetInput.id(body,"providerJobId");
            jdbc.sql("UPDATE shelter.styled_asset_steps SET status='WAITING',provider_job_id=:p,submitted_at=now() WHERE job_id=:id AND status='OUTCOME_UNKNOWN'")
                .param("p",provider).param("id",id).update();
        } else if(j.status().equals("FAILED") && !body.has("providerJobId")) {
            if(j.failureCode()!=null && j.failureCode().startsWith("QUALITY_")) {
                jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=quality_policy-'contractStarted' WHERE id=:id").param("id",id).update();
                jdbc.sql("UPDATE shelter.styled_asset_steps SET quality_report=NULL WHERE job_id=:id AND status='FAILED' AND quality_report->>'status'='STARTED'").param("id",id).update();
            }
            if("PROVIDER_JOB_FAILED".equals(j.failureCode())) jdbc.sql("""
                UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
                  'providerJobId',provider_job_id,'submittedAt',submitted_at,'requestSha256',request_sha256,'status','FAILED')),
                  provider_job_id=NULL,submitted_at=NULL
                WHERE job_id=:id AND status='FAILED' AND provider_result IS NULL
                """).param("id",id).update();
            jdbc.sql("""
                UPDATE shelter.styled_asset_steps SET status=CASE WHEN provider_result IS NOT NULL THEN 'PERSISTING'
                  WHEN result IS NOT NULL THEN 'CHECKING'
                  WHEN provider_job_id IS NOT NULL THEN 'WAITING' ELSE 'PENDING' END
                WHERE job_id=:id AND status='FAILED'
                """).param("id",id).update();
        } else throw new AssetException(409,"ASSET_RETRY_NOT_ALLOWED");
        // Resume only the reserved learned attempt, retaining its required rules through an explicit recovery.
        jdbc.sql("UPDATE shelter.styled_learning_recoveries SET state='QUEUED',reason='EXPLICIT_ATTEMPT_RECOVERY',updated_at=now() WHERE job_id=:j AND state='FAILED' AND required_lessons<>'[]'::jsonb")
            .param("j",id).update();
        jdbc.sql("UPDATE shelter.asset_jobs SET status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id").param("id",id).update();
        return job(id);
    }
    @Transactional public Work claim() {
        var id=jdbc.sql("""
            SELECT id FROM shelter.asset_jobs WHERE pipeline_version=:v AND status IN ('QUEUED','RUNNING')
              AND (next_run_at<=now() OR failure_code='DAILY_REQUEST_LIMIT')
              AND (lease_until IS NULL OR lease_until<now()) ORDER BY next_run_at,id FOR UPDATE SKIP LOCKED LIMIT 1
            """).param("v",StyledSpriteCodec.VERSION).query(UUID.class).optional();
        if(id.isEmpty())return null;
        if(!validOrCancel(id.get()))return null;
        UUID token=UUID.randomUUID();
        jdbc.sql("UPDATE shelter.asset_jobs SET status='RUNNING',lease_token=:t,lease_until=now()+interval '5 minutes',failure_code=CASE WHEN failure_code IN ('DAILY_REQUEST_LIMIT','PUBLIC_SOURCE_LINK_REQUIRED') THEN NULL ELSE failure_code END WHERE id=:id").param("t",token).param("id",id.get()).update();
        var w=jdbc.sql("""
            SELECT j.id,j.dog_id,j.styled_input::text,j.quality_policy::text,s.*,b.storage_bucket,b.storage_key
            FROM shelter.asset_jobs j JOIN shelter.styled_asset_steps s ON s.job_id=j.id JOIN shelter.asset_photo_sources b ON b.photo_id=j.photo_id
            WHERE j.id=:id AND s.status<>'SUCCEEDED' ORDER BY s.ordinal LIMIT 1
            """).param("id",id.get()).query((r,n)->new Work(id.get(),r.getObject("dog_id",UUID.class),token,r.getString("label"),r.getString("action"),r.getString("direction"),r.getString("status"),r.getObject("provider_job_id",UUID.class),
                r.getTimestamp("submitted_at")==null?null:r.getTimestamp("submitted_at").toInstant(),r.getString("storage_bucket"),r.getString("storage_key"),json.readTree(r.getString("styled_input")),node(r.getString("provider_result")),node(r.getString("result")),node(r.getString("quality_report")),r.getInt("repair_count"),node(r.getString("quality_policy")))).optional();
        if(w.isEmpty()) {
            var j=job(id.get());if(j.complete())finishPack(j);else status(id.get(),"FAILED","ACTION_PLAN_INCOMPLETE");return null;
        }
        if(w.get().status().equals("SUBMITTING")) { fail(w.get(),true,"SUBMISSION_INTERRUPTED");return null; }
        if(!w.get().character()) {
            var j=job(id.get());
            if(!seedQualityPassed(j)) {status(id.get(),"SEED_REVIEW","SEED_QUALITY_REVIEW_REQUIRED");return null;}
            if(StyledAutoApproval.enabled(j.qualityPolicy())) {
                if(!automaticSeedPassed(j)) {status(id.get(),"SEED_REVIEW","AUTO_APPROVAL_EVIDENCE_REQUIRED");return null;}
                if(j.seedReview()==null || !j.seedReview().path("hashes").equals(j.steps().getFirst().result().path("hashes"))) {
                    approveSeeds(j);j=job(id.get());
                }
            }
            if(j.seedReview()==null || !j.seedReview().path("hashes").equals(j.steps().getFirst().result().path("hashes"))) {
                status(id.get(),"SEED_REVIEW","SEED_REVIEW_REQUIRED");return null;
            }
        }
        return w.get();
    }
    @Transactional public boolean authorized(Work w) {
        if(!owned(w) || !validOrCancel(w.id()))return false;
        // A withdrawn/ended automatic import may finish polling an already paid receipt,
        // but cannot submit another sprite or photo analysis. Ordinary staff jobs are unchanged.
        if(w.status().equals("PENDING") && jdbc.sql("""
            SELECT EXISTS(SELECT 1 FROM shelter.public_import_items i
              JOIN shelter.dogs d ON d.id=i.dog_id JOIN shelter.shelters s ON s.id=d.shelter_id
              JOIN shelter.public_animal_sources a ON a.dog_id=d.id
              CROSS JOIN shelter.public_import_control c
              WHERE i.job_id=:id AND (i.stage<>'QUEUED' OR NOT c.enabled OR c.permission_id<>i.permission_id
                OR d.archived_at IS NOT NULL OR d.is_public OR d.adoption_status<>'PAUSED'
                OR d.updated_at<>CAST(i.checkpoint->>'registeredVersion' AS timestamptz)
                OR NOT s.is_public OR s.approval_status<>'APPROVED'
                OR a.sync_status IN ('ENDED','MISSING','SHELTER_CHANGED')))
            """).param("id",w.id()).query(Boolean.class).single()) {
            fail(w,false,"IMPORT_SOURCE_NOT_ACTIVE");return false;
        }
        return true;
    }
    /** Explicitly retry only an interrupted, unobserved photo analysis before any sprite purchase. */
    @Transactional public Job resumePhotoAnalysis(UUID subject,UUID dog,UUID id,JsonNode body) {
        var actor=access.requireDogForWrite(subject,dog);properties.requireEnabled();
        AssetInput.fields(body,"requestId","note","expectedPhotoSha256","expectedStartedAt");
        UUID requestId=AssetInput.id(body,"requestId");String note=AssetInput.text(body,"note",2000);
        String photoSha=AssetInput.text(body,"expectedPhotoSha256",64),started=AssetInput.text(body,"expectedStartedAt",60);
        if(note.length()<20 || !photoSha.matches("[a-f0-9]{64}"))throw AssetException.invalid();
        lock(id);var j=job(id);if(!j.dogId().equals(dog))throw missing();legacy.valid(id,true);
        var policy=j.qualityPolicy();if(policy==null)throw new AssetException(409,"PHOTO_ANALYSIS_RESUME_NOT_ALLOWED");
        var grants=json.createArrayNode();if(policy.path("photoAnalysisResumes").isArray())grants.addAll((tools.jackson.databind.node.ArrayNode)policy.path("photoAnalysisResumes"));
        var canonical=(tools.jackson.databind.node.ObjectNode)body.deepCopy();canonical.put("requestId",requestId.toString());
        for(var grant:grants)if(grant.path("request").path("requestId").asText().equalsIgnoreCase(requestId.toString())) {
            if(grant.path("request").equals(canonical))return j;
            throw new AssetException(409,"PHOTO_ANALYSIS_RESUME_ALREADY_REQUESTED");
        }
        var checkpoint=policy.path("photoPreparation");
        if(!j.status().equals("FAILED") || !"STYLED_PHOTO_ANALYSIS_INTERRUPTED".equals(j.failureCode())
            || j.seedReview()!=null || j.qualityApproval()!=null || j.steps().isEmpty()
            || !StyledPhotoInput.VERSION.equals(checkpoint.path("version").asText())
            || !"STARTED".equals(checkpoint.path("status").asText()) || checkpoint.has("analysis")
            || checkpoint.path("attempts").asInt()!=grants.size()+1
            || !photoSha.equals(checkpoint.path("photoSha256").asText()) || !started.equals(checkpoint.path("startedAt").asText())
            || grants.valueStream().anyMatch(g->g.path("checkpoint").path("startedAt").asText().equals(started)))
            throw new AssetException(409,"PHOTO_ANALYSIS_RESUME_NOT_ALLOWED");
        int clean=jdbc.sql("""
            SELECT count(*) FROM shelter.styled_asset_steps WHERE job_id=:id
              AND ((action='BASE' AND status='FAILED') OR (action<>'BASE' AND status='PENDING'))
              AND provider_job_id IS NULL AND submitted_at IS NULL AND request_sha256 IS NULL
              AND provider_result IS NULL AND result IS NULL AND quality_report IS NULL
              AND repair_count=0 AND attempt_history='[]'::jsonb
            """).param("id",id).query(Integer.class).single();
        int untouched=jdbc.sql("""
            SELECT count(*) FROM shelter.asset_jobs WHERE id=:id AND styled_input=CAST(:pending AS jsonb)
              AND NOT EXISTS (SELECT 1 FROM shelter.asset_submissions WHERE job_id=:id)
            """).param("id",id).param("pending",json.writeValueAsString(StyledPhotoInput.pending(json))).query(Integer.class).single();
        if(clean!=j.steps().size() || untouched!=1)throw new AssetException(409,"PHOTO_ANALYSIS_RESUME_NOT_ALLOWED");
        var grant=grants.addObject().put("requestedBy",actor.userId().toString()).put("requestedAt",Instant.now().toString());
        grant.set("request",canonical);grant.set("checkpoint",checkpoint);
        jdbc.sql("UPDATE shelter.styled_asset_steps SET status='PENDING' WHERE job_id=:id AND action='BASE' AND status='FAILED'").param("id",id).update();
        jdbc.sql("""
            UPDATE shelter.asset_jobs SET quality_policy=(quality_policy-'photoPreparation') || jsonb_build_object('photoAnalysisResumes',CAST(:g AS jsonb)),
              status='QUEUED',failure_code=NULL,next_run_at=now(),lease_token=NULL,lease_until=NULL WHERE id=:id
            """).param("g",json.writeValueAsString(grants)).param("id",id).update();return job(id);
    }
    @Transactional public boolean beginPhotoInput(Work w,String model,String photoSha) {
        if(!authorized(w))return false;
        if(!w.character() || !w.status().equals("PENDING") || !StyledPhotoInput.pending(w.traits()))throw AssetException.invalid();
        var current=job(w.id()).qualityPolicy();
        if(current.has("photoPreparation"))throw new AssetException(409,"STYLED_PHOTO_ANALYSIS_INTERRUPTED");
        var resumes=current.path("photoAnalysisResumes");
        if(resumes.isArray() && !resumes.isEmpty()
            && !photoSha.equals(resumes.get(resumes.size()-1).path("request").path("expectedPhotoSha256").asText()))
            throw new AssetException(409,"PHOTO_APPEARANCE_SOURCE_CHANGED");
        var record=Map.of("status","STARTED","version",StyledPhotoInput.VERSION,"model",model,
            "photoSha256",photoSha,"attempts",resumes.size()+1,"startedAt",Instant.now().toString());
        return jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=quality_policy || jsonb_build_object('photoPreparation',CAST(:p AS jsonb)) WHERE id=:id AND NOT jsonb_exists(quality_policy,'photoPreparation')")
            .param("p",json.writeValueAsString(record)).param("id",w.id()).update()==1;
    }
    @Transactional public boolean photoInputObserved(Work w,JsonNode analysis) {
        if(!authorized(w))return false;
        return jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=jsonb_set(quality_policy,'{photoPreparation}',(quality_policy->'photoPreparation') || jsonb_build_object('analysis',CAST(:a AS jsonb))) WHERE id=:id AND quality_policy#>>'{photoPreparation,status}'='STARTED'")
            .param("a",json.writeValueAsString(analysis)).param("id",w.id()).update()==1;
    }
    @Transactional public boolean photoInputReady(Work w,JsonNode traits) {
        if(!authorized(w))return false;
        StyledSpriteCodec.validateTraits(traits);
        int changed=jdbc.sql("""
            UPDATE shelter.asset_jobs SET styled_input=CAST(:traits AS jsonb),
              quality_policy=jsonb_set(quality_policy,'{photoPreparation}',(quality_policy->'photoPreparation') ||
                jsonb_build_object('status','READY','completedAt',:at,'traitsSha256',:sha))
            WHERE id=:id AND styled_input=CAST(:pending AS jsonb)
              AND quality_policy#>>'{photoPreparation,status}'='STARTED'
              AND quality_policy#>>'{photoPreparation,photoSha256}'=:photo
              AND jsonb_exists(quality_policy->'photoPreparation','analysis')
            """).param("traits",json.writeValueAsString(traits)).param("at",Instant.now().toString())
            .param("sha",StyledSpriteCodec.sha(json.writeValueAsBytes(traits))).param("pending",json.writeValueAsString(w.traits()))
            .param("photo",traits.path("sourcePhotoSha256").asText()).param("id",w.id()).update();
        if(changed!=1)throw new AssetException(409,"PHOTO_APPEARANCE_SOURCE_CHANGED");
        defer(w,0);return true;
    }
    @Transactional public boolean reserve(Work w,JsonNode payload) {
        if(!authorized(w))return false;
        if(w.qualityPolicy()!=null && w.qualityPolicy().path("referenceOnly").asBoolean())throw new AssetException(409,"SEED_EXAMPLE_GENERATION_FORBIDDEN");
        // A rollback stops the next submission even if it races with payload construction.
        int disabled=jdbc.sql("""
            SELECT count(*) FROM shelter.styled_asset_steps s, jsonb_array_elements(s.learned_lessons) item
            WHERE s.job_id=:j AND s.label=:l AND NOT EXISTS(SELECT 1 FROM shelter.styled_quality_lessons q
              WHERE q.id::text=item->>'id' AND q.status='ACTIVE' AND q.candidate_sha256=item->>'sha256')
            """).param("j",w.id()).param("l",w.label()).query(Integer.class).single();
        var pinned=lessons.pinned(w);
        if(!pinned.isEmpty()) {
            if(!lessons.authorized(w,pinned))throw new AssetException(409,"LESSON_SOURCE_CHANGED");
            String sha=StyledSpriteCodec.sha(payload.path("description").asText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            int ready=jdbc.sql("SELECT count(*) FROM shelter.styled_lesson_prompts WHERE job_id=:j AND label=:l AND state='READY' AND lessons_sha256=:lessons AND description_sha256=:description")
                .param("j",w.id()).param("l",w.label()).param("lessons",StyledSpriteCodec.sha(json.writeValueAsBytes(pinned))).param("description",sha).query(Integer.class).single();
            if(ready==0)throw new AssetException(409,"LEARNED_RULE_NOT_APPLIED");
        }
        var recovery=learningRecovery(w);
        if(!recovery.isEmpty()) {
            var required=recovery.path("requiredLessons");
            boolean applied=disabled==0 && !required.isEmpty() && required.valueStream().allMatch(r->pinned.valueStream().anyMatch(p->
                p.path("id").equals(r.path("id")) && p.path("sha256").equals(r.path("sha256"))));
            if(!applied)throw new AssetException(409,"LEARNED_RULE_NOT_APPLIED");
        }
        if(disabled>0){defer(w,0);return false;}
        if(jdbc.sql("UPDATE shelter.styled_asset_steps SET status='SUBMITTING',submitted_at=now(),request_sha256=:h WHERE job_id=:id AND label=:l AND status='PENDING'")
            .param("h",StyledSpriteCodec.sha(json.writeValueAsBytes(payload))).param("id",w.id()).param("l",w.label()).update()!=1)return false;
        jdbc.sql("INSERT INTO shelter.asset_submissions(job_id,action) VALUES (:id,:a)").param("id",w.id()).param("a",w.action()).update();return true;
    }
    @Transactional public void accepted(Work w,UUID provider) {
        // Record an acknowledgement even if permissions were revoked during the remote POST.
        // Never revive a cancelled/reviewed job, and never discard a known paid job ID.
        jdbc.sql("UPDATE shelter.styled_asset_steps SET provider_job_id=:p,status='WAITING' WHERE job_id=:id AND label=:l AND status IN ('SUBMITTING','OUTCOME_UNKNOWN') AND provider_job_id IS NULL")
            .param("p",provider).param("id",w.id()).param("l",w.label()).update();
        if(owned(w))defer(w,5);
    }
    @Transactional public void checkpoint(Work w,JsonNode result) {
        if(!authorized(w))return;
        jdbc.sql("UPDATE shelter.styled_asset_steps SET provider_result=CAST(:r AS jsonb),status='PERSISTING' WHERE job_id=:id AND label=:l AND status='WAITING'")
            .param("r",json.writeValueAsString(result)).param("id",w.id()).param("l",w.label()).update();
    }
    @Transactional public JsonNode seed(Work w) {
        if(!authorized(w))throw new AssetException(409,"ASSET_LEASE_LOST");
        return job(w.id()).steps().getFirst().result();
    }
    @Transactional public JsonNode previousAttempt(Work w) {
        if(!authorized(w))throw new AssetException(409,"ASSET_LEASE_LOST");
        var previous=jdbc.sql("SELECT attempt_history->-1 FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:l")
            .param("id",w.id()).param("l",w.label()).query(String.class).single();
        if(previous==null)throw new AssetException(409,"TAIL_EDIT_INPUT_MISSING");
        var result=json.readTree(previous).path("result");
        if(!result.path("key").asText().startsWith(w.prefix()+"sheets/") || !result.path("sha256").asText().matches("[a-f0-9]{64}"))
            throw new AssetException(409,"TAIL_EDIT_INPUT_INVALID");
        return result;
    }
    @Transactional public JsonNode previousRecoveryBase(Work w) {
        if(!authorized(w))throw new AssetException(409,"ASSET_LEASE_LOST");
        if(!w.character() || !StyledRecovery.enabled(w.qualityPolicy()) || w.repairCount()<1)throw new AssetException(409,"RECOVERY_INPUT_INVALID");
        var history=jdbc.sql("SELECT attempt_history->-1 FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:l")
            .param("id",w.id()).param("l",w.label()).query(String.class).single();
        if(history==null)throw new AssetException(409,"RECOVERY_INPUT_INVALID");var prior=json.readTree(history);
        if(prior.path("repairCount").asInt()!=w.repairCount()-1)throw new AssetException(409,"RECOVERY_INPUT_CHANGED");return prior;
    }
    /** The archived attempt remains stable when the current quality report is replaced on resume. */
    @Transactional public JsonNode previousSeedEyeAttempt(Work w) {
        if(!authorized(w))throw new AssetException(409,"ASSET_LEASE_LOST");
        var empty=json.createObjectNode();
        if(!w.character() || w.status().equals("CHECKING") || w.repairCount()<1 || w.repairCount()>2
            || w.qualityPolicy()==null || w.qualityPolicy().path("referenceOnly").asBoolean()
            || !StyledSeedEyeRepair.VERSION.equals(w.qualityPolicy().path("seedEyeRepair").asText()))return empty;
        var history=jdbc.sql("SELECT attempt_history->-1 FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:l")
            .param("id",w.id()).param("l",w.label()).query(String.class).single();
        if(history==null)throw StyledSeedEyeRepair.invalid();
        var previous=json.readTree(history);var report=previous.path("quality");var plan=report.path("eyeRepairPlan");
        if(!StyledSeedEyeRepair.VERSION.equals(plan.path("version").asText()))return empty;
        if(previous.path("repairCount").asInt()!=w.repairCount()-1 || StyledSeedEyeRepair.failedViews(report).isEmpty()
            || !StyledSpriteCodec.qualityRulesSha().equals(report.path("rulesSha256").asText())
            || !plan.path("sourceBinding").asText().equals(StyledSeedQualityAgent.hashBinding(previous.at("/result/hashes"))))throw StyledSeedEyeRepair.invalid();
        for(String d:StyledSpriteCodec.DIRECTIONS)if(!previous.at("/result/keys/"+d).asText().startsWith(w.prefix()+"directions/")
            || !previous.at("/result/hashes/"+d).asText().matches("[a-f0-9]{64}"))throw StyledSeedEyeRepair.invalid();
        return previous;
    }
    @Transactional public JsonNode mirrorSource(Work w) {
        if(!authorized(w))throw new AssetException(409,"ASSET_LEASE_LOST");
        var plan=w.qualityPolicy().at("/repairContinuation/plans/"+w.label());var j=job(w.id());
        var source=j.steps().stream().filter(s->s.label().equals(plan.path("sourceLabel").asText())).findFirst().orElseThrow(AssetException::invalid);
        if(!source.status().equals("SUCCEEDED") || !source.action().equals(w.action()) || !source.qualityReport().path("passed").asBoolean()
            || !boundQuality(source,j.qualityPolicy()) || !source.result().path("sha256").asText().equals(plan.path("sourceSha256").asText()))
            throw new AssetException(409,"MOTION_CONTINUATION_SOURCE_CHANGED");
        return source.result();
    }
    @Transactional public void derivedCheckpoint(Work w,JsonNode result) {
        if(!authorized(w))return;
        if(!StyledAssetWorker.mirrorRepair(w))throw new AssetException(409,"MOTION_CONTINUATION_NOT_ALLOWED");
        jdbc.sql("UPDATE shelter.styled_asset_steps SET provider_result=CAST(:r AS jsonb),status='PERSISTING' WHERE job_id=:id AND label=:l AND status='PENDING'")
            .param("r",json.writeValueAsString(result)).param("id",w.id()).param("l",w.label()).update();
        defer(w,0);
    }
    @Transactional public boolean startContract(Work w) {
        if(!authorized(w))return false;
        if(w.qualityPolicy().has("contractStarted"))throw new AssetException(409,"QUALITY_CONTRACT_INTERRUPTED");
        return jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=quality_policy || '{\"contractStarted\":true}'::jsonb WHERE id=:id AND NOT jsonb_exists(quality_policy,'contractStarted')")
            .param("id",w.id()).update()==1;
    }
    @Transactional public void contract(Work w,JsonNode contract) {
        if(!authorized(w))return;
        jdbc.sql("UPDATE shelter.asset_jobs SET quality_policy=(quality_policy-'contractStarted') || jsonb_build_object('contract',CAST(:c AS jsonb)) WHERE id=:id")
            .param("c",json.writeValueAsString(contract)).param("id",w.id()).update();
    }
    @Transactional public boolean startQuality(Work w) {
        if(!authorized(w))return false;
        if(w.qualityReport()!=null && w.qualityReport().path("status").asText().equals("STARTED"))throw new AssetException(409,"QUALITY_REVIEW_INTERRUPTED");
        jdbc.sql("UPDATE shelter.styled_asset_steps SET quality_report='{\"status\":\"STARTED\"}'::jsonb WHERE job_id=:id AND label=:l")
            .param("id",w.id()).param("l",w.label()).update();return true;
    }
    /** Reload the durable phase: a WAITING claim may already have saved its provider response. */
    private JsonNode timeoutCheckpoint(UUID id,String label) {
        return jdbc.sql("""
            SELECT jsonb_build_object('phase',CASE WHEN provider_result IS NOT NULL THEN 'PERSISTING' ELSE 'CHECKING' END,
              'payload',COALESCE(provider_result,result),'quality',quality_report,'status',status,'repairCount',repair_count,
              'providerJobId',provider_job_id,'requestSha256',request_sha256)::text
            FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:l
            """).param("id",id).param("l",label).query(String.class).optional().map(json::readTree).orElse(json.createObjectNode());
    }
    private int timeoutRetries(UUID id,String label) {
        return jdbc.sql("""
            SELECT count(*) FROM shelter.styled_asset_steps s,jsonb_array_elements(s.attempt_history) a
            WHERE s.job_id=:id AND s.label=:l AND a->>'qualityTimeoutRetry'='true'
            """).param("id",id).param("l",label).query(Integer.class).single();
    }
    private void recordTimeoutRetry(UUID id,String label,JsonNode checkpoint,int used,int delay,boolean resumed) {
        var event=json.createObjectNode().put("qualityTimeoutRetry",true).put("version",StyledQualityTimeout.VERSION)
            .put("reason","QUALITY_AI_TIMEOUT").put("attempt",used+1).put("delaySeconds",delay).put("resumed",resumed)
            .put("at",Instant.now().toString()).put("rulesSha256",StyledSpriteCodec.qualityRulesSha())
            .put("payloadSha256",StyledAutoApproval.digest(checkpoint.path("payload"),json));
        for(String field:List.of("phase","quality","repairCount","providerJobId","requestSha256"))event.set(field,checkpoint.path(field));
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(CAST(:event AS jsonb)),
              quality_report=NULL,status=:phase WHERE job_id=:id AND label=:l
            """).param("event",json.writeValueAsString(event)).param("phase",checkpoint.path("phase").asText()).param("id",id).param("l",label).update();
    }
    @Transactional public boolean retryQualityTimeout(Work w,String code) {
        if(!"QUALITY_AI_TIMEOUT".equals(code) || !StyledQualityTimeout.enabled(w.qualityPolicy()))return false;
        if(!authorized(w))return true;
        var checkpoint=timeoutCheckpoint(w.id(),w.label());int used=timeoutRetries(w.id(),w.label());
        if(!StyledQualityTimeout.started(checkpoint) || !Set.of("PERSISTING","CHECKING").contains(checkpoint.path("status").asText())
            || used>=StyledQualityTimeout.LIMIT)return false;
        int delay=StyledQualityTimeout.delay(used);recordTimeoutRetry(w.id(),w.label(),checkpoint,used,delay,false);
        defer(w,delay);return true;
    }
    @Transactional public void quality(Work w,JsonNode report) {
        if(!authorized(w))return;
        jdbc.sql("UPDATE shelter.styled_asset_steps SET quality_report=CAST(:r AS jsonb) WHERE job_id=:id AND label=:l")
            .param("r",json.writeValueAsString(report)).param("id",w.id()).param("l",w.label()).update();
    }
    /** Preserve the definitive provider result before queuing a bounded structural retry. */
    @Transactional public void structuralFailure(Work w,JsonNode report,JsonNode result) {
        if(!authorized(w))return;
        if(!w.character() || w.status().equals("CHECKING") || !StyledStructuralRecovery.report(report)
            || !result.path("quarantined").asBoolean()
            || !report.path("inputSha256").asText().equals(StyledSeedQualityAgent.hashBinding(result.path("hashes"))))
            throw new AssetException(409,"STRUCTURAL_RECOVERY_INPUT_INVALID");
        jdbc.sql("UPDATE shelter.styled_asset_steps SET result=CAST(:r AS jsonb),quality_report=CAST(:q AS jsonb) WHERE job_id=:id AND label=:l AND status='PERSISTING'")
            .param("r",json.writeValueAsString(result)).param("q",json.writeValueAsString(report)).param("id",w.id()).param("l",w.label()).update();
        if(StyledStructuralRecovery.enabled(w.qualityPolicy()) && retryQuality(w,report,result))return;
        fail(w,false,"STYLED_ALPHA_INVALID");
    }
    @Transactional public boolean retryQuality(Work w,JsonNode report,JsonNode result) {
        if(!authorized(w))return true;
        if(StyledVisualWarnings.enabled(w.qualityPolicy()))return false;
        // Explicit rechecks judge the stored bytes, even if a new rule finds a defect with budget left.
        if(w.status().equals("CHECKING") && !seedResumeAllowed(w) && !motionResumeAllowed(w))return false;
        if(w.character() && StyledCoatReview.unresolved(report))return false;
        var confirmedPlan=w.character()?null:StyledConfirmedMotionRepair.plan(report,w.action(),json);
        boolean candidate=!w.character() && StyledMotionReview.unresolved(report) && confirmedPlan==null;
        var candidatePlan=candidate?StyledMotionCandidate.plan(report,w.action(),json):null;
        if(candidate && (!StyledMotionCandidate.enabled(w.qualityPolicy()) || candidatePlan==null || candidateUsed(w.id(),w.label())))return false;
        if(w.qualityPolicy()!=null && w.qualityPolicy().path("referenceOnly").asBoolean())return false;
        if(StyledIdleHold.derived(result))return false; // Static fallback is reviewed once, never converted into another paid edit.
        if(report.path("passed").asBoolean() || w.repairCount()>=StyledRecovery.limit(w.qualityPolicy(),w.character()))return false;
        if(w.character() && !StyledStructuralRecovery.report(report) && StyledSeedRepair.enabled(w.qualityPolicy()) && !"READY".equals(report.at("/seedRepairPlan/status").asText()))return false;
        // The provider finished definitively. Archive the receipt and image before buying a corrective attempt.
        jdbc.sql("""
            UPDATE shelter.styled_asset_steps SET attempt_history=attempt_history || jsonb_build_array(jsonb_build_object(
              'providerJobId',provider_job_id,'submittedAt',submitted_at,'requestSha256',request_sha256,
              'result',CAST(:r AS jsonb),'quality',CAST(:q AS jsonb),'repairCount',repair_count,'learnedLessons',learned_lessons,
              'idleSeedRestart',:idleRestart,'unconfirmedMotionCandidate',:candidate,'candidatePlan',CAST(:plan AS jsonb),'confirmedRepairPlan',CAST(:confirmed AS jsonb))),
              repair_count=repair_count+1,status='PENDING',provider_job_id=NULL,submitted_at=NULL,provider_result=NULL,
              result=NULL,quality_report=CAST(:q AS jsonb) WHERE job_id=:id AND label=:l
            """).param("r",json.writeValueAsString(result)).param("q",json.writeValueAsString(report)).param("candidate",candidate)
            .param("idleRestart",w.action().equals("IDLE") && w.repairCount()==0 && StyledIdleRestart.VERSION.equals(w.qualityPolicy().path("idleSeedRestart").asText()) && StyledIdleRestart.confirmed(report))
            .param("plan",json.writeValueAsString(candidatePlan)).param("confirmed",json.writeValueAsString(confirmedPlan)).param("id",w.id()).param("l",w.label()).update();
        defer(w,0);return true;
    }
    @Transactional public void success(Work w,JsonNode result) {
        if(!authorized(w))return;
        jdbc.sql("UPDATE shelter.styled_asset_steps SET result=CAST(:r AS jsonb),provider_result=NULL,status='SUCCEEDED' WHERE job_id=:id AND label=:l AND status IN ('PERSISTING','CHECKING')")
            .param("r",json.writeValueAsString(result)).param("id",w.id()).param("l",w.label()).update();
        jdbc.sql("UPDATE shelter.styled_learning_recoveries SET state=CASE WHEN (SELECT quality_report->>'passed' FROM shelter.styled_asset_steps WHERE job_id=:id AND label=:l)='true' THEN 'COMPLETED' ELSE 'EXHAUSTED' END,reason='LEARNED_ATTEMPT_REVIEWED',updated_at=now() WHERE job_id=:id AND label=:l AND state='QUEUED'")
            .param("id",w.id()).param("l",w.label()).update();
        var j=job(w.id());
        if(w.character()) {
            if(automaticSeedPassed(j)) {
                approveSeeds(j);status(w.id(),"QUEUED",null);
                jdbc.sql("UPDATE shelter.asset_jobs SET next_run_at=now() WHERE id=:id").param("id",w.id()).update();
            } else status(w.id(),"SEED_REVIEW",seedQualityPassed(j)?
                (StyledAutoApproval.enabled(j.qualityPolicy())?"AUTO_APPROVAL_EVIDENCE_REQUIRED":null):((StyledTailAnatomy.unresolved(j.steps().get(0).qualityReport()) || StyledCoatReview.unresolved(j.steps().get(0).qualityReport()))?"SEED_OBSERVATION_UNCERTAIN":"SEED_QUALITY_REVIEW_REQUIRED"));
        }
        else if(j.complete())finishPack(j);
        else defer(w,0);
    }
    @Transactional public void defer(Work w,int seconds) {
        if(!owned(w))return;
        jdbc.sql("UPDATE shelter.asset_jobs SET lease_token=NULL,lease_until=NULL,next_run_at=now()+(:s * interval '1 second'),failure_code=NULL WHERE id=:id")
            .param("s",seconds).param("id",w.id()).update();
    }
    @Transactional public void fail(Work w,boolean unknown,String code) {
        if(!owned(w))return;
        jdbc.sql("UPDATE shelter.styled_learning_recoveries SET state='FAILED',reason=:reason,updated_at=now() WHERE job_id=:id AND label=:l AND state='QUEUED'")
            .param("reason",code).param("id",w.id()).param("l",w.label()).update();
        String state=unknown?"OUTCOME_UNKNOWN":"FAILED";
        jdbc.sql("UPDATE shelter.styled_asset_steps SET status=:s WHERE job_id=:id AND label=:l").param("s",state).param("id",w.id()).param("l",w.label()).update();
        status(w.id(),state,code);
    }
    private void status(UUID id,String status,String code) {
        jdbc.sql("UPDATE shelter.asset_jobs SET status=:s,failure_code=:c,lease_token=NULL,lease_until=NULL WHERE id=:id")
            .param("s",status).param("c",code,java.sql.Types.VARCHAR).param("id",id).update();
    }
    private boolean validOrCancel(UUID id) {
        try { legacy.valid(id,true);return true; }
        catch(AssetException e) { legacy.invalidSource(id,e);return false; }
    }
    private boolean owned(Work w) { return jdbc.sql("SELECT id FROM shelter.asset_jobs WHERE id=:id AND lease_token=:t AND lease_until>now() AND status='RUNNING' FOR UPDATE")
        .param("id",w.id()).param("t",w.token()).query(UUID.class).optional().isPresent(); }
    private void lock(UUID id) { if(jdbc.sql("SELECT id FROM shelter.asset_jobs WHERE id=:id AND pipeline_version=:v FOR UPDATE").param("id",id).param("v",StyledSpriteCodec.VERSION).query(UUID.class).optional().isEmpty())throw missing(); }
    private void operator(UUID subject) { if(!accounts.lockProfile(subject,false).role().equals("OPERATOR"))throw new AssetException(403,"FORBIDDEN"); }
    @Transactional(readOnly=true) public JsonNode learningRecovery(Work w) {
        return jdbc.sql("SELECT jsonb_build_object('requiredLessons',required_lessons)::text FROM shelter.styled_learning_recoveries WHERE job_id=:j AND label=:l AND state='QUEUED'")
            .param("j",w.id()).param("l",w.label()).query(String.class).optional().map(json::readTree).orElse(json.createObjectNode());
    }
    private Job job(UUID id) {
        var steps=jdbc.sql("SELECT s.label,s.action,s.direction,s.status,s.result::text,s.quality_report::text,s.repair_count,(SELECT jsonb_build_object('state',r.state,'reason',r.reason,'requiredLessons',r.required_lessons,'referenceReport',r.reference_report)::text FROM shelter.styled_learning_recoveries r WHERE r.job_id=s.job_id AND r.label=s.label) FROM shelter.styled_asset_steps s WHERE s.job_id=:id ORDER BY s.ordinal").param("id",id)
            .query((r,n)->new Step(r.getString(1),r.getString(2),r.getString(3),r.getString(4),node(r.getString(5)),node(r.getString(6)),r.getInt(7),node(r.getString(8)))).list();
        return jdbc.sql("SELECT dog_id,status,failure_code,seed_review::text,action_plan::text,behavior_plan::text,quality_policy::text,quality_approval::text FROM shelter.asset_jobs WHERE id=:id AND pipeline_version=:v")
            .param("id",id).param("v",StyledSpriteCodec.VERSION).query((r,n)->new Job(id,r.getObject(1,UUID.class),r.getString(2),r.getString(3),StyledSpriteCodec.VERSION,steps,r.getString(4)==null?null:json.readTree(r.getString(4)),
                json.readTree(r.getString(5)).valueStream().map(JsonNode::asText).toList(),node(r.getString(6)),node(r.getString(7)),node(r.getString(8)))).optional().orElseThrow(StyledAssetStore::missing);
    }
    private JsonNode node(String value){return value==null?null:json.readTree(value);}
    private static AssetException missing() { return new AssetException(404,"ASSET_NOT_FOUND"); }
}
