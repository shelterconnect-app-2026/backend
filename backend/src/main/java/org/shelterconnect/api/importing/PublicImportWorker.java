package org.shelterconnect.api.importing;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Service;
import org.shelterconnect.api.asset.*;
import org.shelterconnect.api.behavior.*;
import org.shelterconnect.api.management.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.shelterconnect.api.importing.PublicImportStore.Work;

@Service
public class PublicImportWorker {
    private final PublicImportStore store;private final PublicAnimalClient client;private final PublicImportPhotoClient photos;
    private final PublicDogRegistration registration;private final ManagementService dogs;private final ImportedPhotoService uploads;
    private final BehaviorSuggestionRunner suggestions;private final BehaviorService behavior;private final StyledAssetStore assets;
    private final JsonMapper json;private final org.shelterconnect.api.auth.ShelterAccessService access;
    public PublicImportWorker(PublicImportStore store,PublicAnimalClient client,PublicImportPhotoClient photos,
        PublicDogRegistration registration,ManagementService dogs,ImportedPhotoService uploads,BehaviorSuggestionRunner suggestions,
        BehaviorService behavior,StyledAssetStore assets,JsonMapper json,org.shelterconnect.api.auth.ShelterAccessService access) {
        this.store=store;this.client=client;this.photos=photos;this.registration=registration;this.dogs=dogs;this.uploads=uploads;
        this.access=access;this.suggestions=suggestions;this.behavior=behavior;this.assets=assets;this.json=json;
    }
    public void tick() {
        if(!client.configured())return;
        var w=store.claim();if(w==null)return;
        try {
            if("WAIT".equals(w.animal()))return;
            if(w.animal()==null) {
                var scan=store.scan(w);if(scan!=null)store.admit(w,scan,client.discoverProtectedOn(scan.date(),scan.page()));
                return;
            }
            advance(w);
        } catch(RuntimeException failure) {
            // Only an allowlisted machine code is persisted. Never serialize HTTP URLs, SQL or provider responses.
            String code=errorCode(failure);
            if(w.animal()==null)store.controlError(w.token(),code);
            else if(!"WAIT".equals(w.animal())) {
                var data=w.checkpoint().deepCopy();int attempts=data.path("networkRetries").asInt();
                boolean retry=Set.of("IMPORT_SOURCE_UNAVAILABLE","IMPORT_PHOTO_DOWNLOAD_FAILED").contains(code) && attempts<3;
                if(retry)data.put("networkRetries",attempts+1);
                store.checkpoint(w,retry?w.stage():"FAILED",data,w.dog(),w.job(),code,retry?1800:0);
            }
        } finally {store.release(w.token());}
    }
    static String errorCode(RuntimeException failure) {
        String code=failure.getMessage();
        return code!=null && code.matches("(?:IMPORT_|PIXELLAB_|STYLED_|PHOTO_|ASSET_|AI_|BEHAVIOR_|QUALITY_|PUBLIC_SOURCE_)[A-Z0-9_]{1,48}")?code:"IMPORT_STAGE_FAILED";
    }
    private void advance(Work w) {
        var data=w.checkpoint().deepCopy();
        if(!store.eligibleCare(w.source().path("careRegNo").asText())) {save(w,"SKIPPED",data,"IMPORT_SHELTER_NOT_PUBLIC");return;}
        if(w.dog()!=null && store.lifecycleChanged(w)) {save(w,"SKIPPED",data,"IMPORT_DOG_OR_SOURCE_CHANGED");return;}
        switch(w.stage()) {
            case "DISCOVERED" -> {
                if(store.activeJobExists()) {waitFor(w,data);return;}
                var record=source(w);
                if(!sameActive(w,record)){save(w,"SKIPPED",data,"IMPORT_SOURCE_NOT_ACTIVE");return;}
                if(!inDiscoveryWindow(record,java.time.LocalDate.now(java.time.ZoneId.of("Asia/Seoul")))) {
                    save(w,"SKIPPED",data,"IMPORT_SOURCE_OUTSIDE_WINDOW");return;
                }
                PublicImportPhotoClient.uri(record.path("popfile1").asText());
                var body=json.createObjectNode().put("shelterId",w.scope().toString()).put("publicAnimalId",w.animal())
                    .put("name",name(record)).put("avatarKey","public-"+w.animal()).put("breed",trim(record.path("kindNm").asText("강아지"),120))
                    .put("sex",switch(record.path("sexCd").asText()){case "M"->"MALE";case "F"->"FEMALE";default->"UNKNOWN";})
                    .put("isPublic",false).put("adoptionStatus","PAUSED").put("introduction","공공 보호 동물 정보. 공고번호: "+trim(record.path("noticeNo").asText(),100));
                store.atomic(w,()->{
                    var dog=registration.createVerified(w.subject(),body,record);
                    data.put("registeredVersion",dog.updatedAt().toString());data.set("registeredSource",record);
                    store.checkpoint(w,"REGISTERED",data,dog.id(),null,null,0);return true;
                });
            }
            case "REGISTERED" -> {
                var metadata=json.createObjectNode().put("clientUploadId",request(w,"photo").toString()).put("permissionId",w.permission().toString())
                    .put("rightsConfirmed",true).put("rightsNote","공공 API 자동 등록 허가 public-api-auto-v1; 동물번호 "+w.animal()+"; 원본과 생성 내역 보존");
                UUID photo=uploads.upload(w.subject(),w.dog(),metadata,photos.fetch(data.path("registeredSource").path("popfile1").asText()));
                data.put("photoId",photo.toString());save(w,"PHOTO_STORED",data,null);
            }
            case "PHOTO_STORED" -> store.atomic(w,()->{
                String mark=data.path("registeredSource").path("specialMark").asText().strip();
                if(mark.isBlank())mark="공공 API에 별도 행동 특징이 기재되어 있지 않음.";
                var body=json.createObjectNode().put("category","OTHER").put("content",trim(mark,4000)).put("observedAt",Instant.now().minusSeconds(1).toString())
                    .put("sourceNote","공공 API 원문 전재(직접 관찰 아님); 자동 등록 정책 public-api-auto-v1; 동물번호 "+w.animal()).put("status","CONFIRMED");
                var observation=dogs.createObservation(w.subject(),w.dog().toString(),body);
                data.put("observationId",observation.id().toString());save(w,"OBSERVED",data,null);return true;
            });
            case "OBSERVED" -> {
                var body=json.createObjectNode().put("clientRequestId",request(w,"behavior").toString()).put("expectedRevision",0);
                body.putArray("evidenceObservationIds").add(data.path("observationId").asText());
                var result=suggestions.suggest(w.subject(),w.dog(),body);
                if("PENDING".equals(result.status())){waitFor(w,data);return;}
                if(!"COMPLETED".equals(result.status())){save(w,"FAILED",data,"IMPORT_BEHAVIOR_"+safeCode(result.failureCode()));return;}
                data.put("behaviorRevision",result.result().at("/profile/revision").asInt());
                store.atomic(w,()->{
                    behavior.confirm(w.subject(),w.dog().toString(),json.createObjectNode().put("expectedRevision",data.path("behaviorRevision").asInt()));
                    save(w,"BEHAVIOR_READY",data,null);return true;
                });
            }
            case "BEHAVIOR_READY" -> {
                if(store.activeJobExists()){waitFor(w,data);return;}
                var record=source(w);
                if(!sameActive(w,record)){save(w,"SKIPPED",data,"IMPORT_SOURCE_NOT_ACTIVE");return;}
                store.atomic(w,()->{
                    var job=assets.requestImmediatePublication(w.subject(),w.dog(),json.createObjectNode().put("photoId",data.path("photoId").asText()));
                    if(job.actionPlan().contains("TAIL_WAG") || !"visual-warnings-v1".equals(job.qualityPolicy().path("visualWarnings").asText()))
                        throw new IllegalStateException("IMPORT_POLICY_MISMATCH");
                    store.checkpoint(w,"QUEUED",data,w.dog(),job.id(),null,30);return true;
                });
            }
            case "QUEUED" -> {
                var job=assets.completedForPublication(w.subject(),w.dog(),w.job());
                if(job==null){waitFor(w,data);return;}
                if(Set.of("FAILED","OUTCOME_UNKNOWN","CANCELLED","REJECTED","SEED_REVIEW").contains(job.status())) {
                    save(w,"FAILED",data,"IMPORT_ASSET_"+safeCode(job.failureCode()==null?job.status():job.failureCode()));
                    if(Set.of("PIXELLAB_HTTP_401","PIXELLAB_HTTP_402","PIXELLAB_HTTP_403","PIXELLAB_HTTP_429").contains(Objects.toString(job.failureCode(),"")))
                        store.pause(w.token(),"IMPORT_PROVIDER_ACCESS_OR_LIMIT");
                    else if("OUTCOME_UNKNOWN".equals(job.status()))store.pause(w.token(),"IMPORT_PROVIDER_OUTCOME_UNKNOWN");
                    return;
                }
                if(!job.complete()){waitFor(w,data);return;}
                if(job.actionPlan().contains("TAIL_WAG"))throw new IllegalStateException("IMPORT_PACK_INCOMPLETE");
                var record=source(w);
                if(!sameActive(w,record)){save(w,"SKIPPED",data,"IMPORT_SOURCE_NOT_ACTIVE");return;}
                store.atomic(w,()->{
                    access.requireDogForWrite(w.subject(),w.dog());
                    var dog=dogs.dog(w.subject(),w.dog().toString());
                    if(dog.isPublic() || !"PAUSED".equals(dog.adoptionStatus()) || !dog.updatedAt().toString().equals(data.path("registeredVersion").asText()))
                        throw new IllegalStateException("IMPORT_DOG_EDITED");
                    store.requirePublishableSource(w);
                    var current=assets.completedForPublication(w.subject(),w.dog(),w.job());
                    if(current==null || !current.complete() || Set.of("FAILED","OUTCOME_UNKNOWN","CANCELLED","REJECTED","SEED_REVIEW").contains(current.status()))
                        throw new IllegalStateException("IMPORT_GENERATED_FILES_CHANGED");
                    dogs.updateDog(w.subject(),w.dog().toString(),json.createObjectNode().put("expectedUpdatedAt",dog.updatedAt().toString())
                        .put("isPublic",true).put("adoptionStatus","AVAILABLE"));
                    save(w,"PUBLISHED",data,null);return true;
                });
            }
            default -> throw new IllegalStateException("IMPORT_STAGE_UNKNOWN");
        }
    }
    private JsonNode source(Work w) {
        try {return client.lookup(w.animal(),w.source().path("happenDt").asText());}
        catch(RuntimeException failure){throw new IllegalStateException("IMPORT_SOURCE_UNAVAILABLE");}
    }
    private void save(Work w,String stage,ObjectNode data,String code){store.checkpoint(w,stage,data,w.dog(),w.job(),code,0);}
    private void waitFor(Work w,ObjectNode data){store.checkpoint(w,w.stage(),data,w.dog(),w.job(),null,30);}
    static boolean sameActive(Work w,JsonNode record) {
        return record!=null && w.animal().equals(record.path("desertionNo").asText())
            && w.source().path("careRegNo").asText().equals(record.path("careRegNo").asText())
            && Set.of("보호중","공고중").contains(record.path("processState").asText());
    }
    static boolean inDiscoveryWindow(JsonNode record,java.time.LocalDate today) {
        try {
            var date=java.time.LocalDate.parse(record.path("happenDt").asText(),java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
            return !date.isAfter(today) && !date.isBefore(today.minusMonths(3));
        } catch(RuntimeException invalid) {return false;}
    }
    static UUID request(Work w,String stage){return UUID.nameUUIDFromBytes(("public-api-auto-v1:"+w.animal()+":"+stage).getBytes(StandardCharsets.UTF_8));}
    static String name(JsonNode record){return trim(record.path("kindNm").asText("강아지").replace("[개]","").strip(),55)+" "+record.path("desertionNo").asText().substring(11);}
    static String trim(String text,int max){return text.length()>max?text.substring(0,max):text;}
    static String safeCode(String code){return code!=null&&code.matches("[A-Z0-9_]{1,38}")?code:"FAILED";}
}
