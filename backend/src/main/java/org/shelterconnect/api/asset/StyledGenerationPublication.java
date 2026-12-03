package org.shelterconnect.api.asset;

import java.time.Instant;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Delivery readiness of generated files, independent of aesthetic reviews and approval decisions. */
final class StyledGenerationPublication {
    static final String VERSION="generation-complete-v1";
    static boolean enabled(JsonNode policy) {
        return policy!=null && VERSION.equals(policy.path("publicationMode").asText())
            && StyledVisualWarnings.enabled(policy) && !policy.path("referenceOnly").asBoolean();
    }
    static boolean seed(StyledAssetStore.Job job) {
        if(!enabled(job.qualityPolicy()) || job.steps().isEmpty()
            || !"READY".equals(job.qualityPolicy().at("/photoPreparation/status").asText())
            || !sha(job.qualityPolicy().at("/photoPreparation/photoSha256")))return false;
        var s=job.steps().getFirst();var result=s.result();
        if(!s.label().equals("character") || !s.action().equals("BASE") || !s.status().equals("SUCCEEDED")
            || result==null || result.path("quarantined").asBoolean()
            || !result.path("hashes").isObject() || result.path("hashes").size()!=4
            || !result.path("keys").isObject() || result.path("keys").size()!=4)return false;
        for(String direction:StyledSpriteCodec.DIRECTIONS)
            if(!sha(result.at("/hashes/"+direction)) || !key(result.at("/keys/"+direction),prefix(job)+"directions/"))return false;
        return true;
    }
    static boolean pack(StyledAssetStore.Job job) {
        if(!seed(job) || !job.complete() || job.actionPlan().contains("TAIL_WAG"))return false;
        for(var s:job.steps().subList(1,job.steps().size())) {
            var r=s.result();
            if(r==null || !s.label().equals(s.action().toLowerCase(Locale.ROOT)+"-"+s.direction())
                || !key(r.path("key"),prefix(job)+"sheets/") || !sha(r.path("sha256"))
                || r.path("frameSize").asInt()!=40 || r.path("frameCount").asInt()!=9
                || !sha(r.path("motionSeedSha256")) || !r.path("frameHashes").isArray()
                || r.path("frameHashes").size()!=9 || r.path("frameHashes").valueStream().anyMatch(h->!sha(h)))return false;
        }
        return true;
    }
    static JsonNode seedBinding(StyledAssetStore.Job job,JsonMapper json,String sourcePhoto) {
        var out=json.createObjectNode().put("version",VERSION).put("actor","SYSTEM").put("approvalRequired",false)
            .put("basis","GENERATED_FILES").put("sourcePhotoSha256",sourcePhoto).put("recordedAt",Instant.now().toString());
        out.set("hashes",job.steps().getFirst().result().path("hashes"));return out;
    }
    static JsonNode delivery(StyledAssetStore.Job job,JsonMapper json) {
        // Existing DB/clients use APPROVED as the playable-pack value. Preserve that wire/storage
        // contract, while explicitly recording that no human or AI approval was required/performed.
        var out=json.createObjectNode().put("version",StyledAutoApproval.VERSION).put("actor","SYSTEM")
            .put("decision","APPROVE").put("stage","FINAL").put("jobId",job.id().toString())
            .put("approvedAt",Instant.now().toString()).put("rulesSha256",job.qualityPolicy().path("rulesSha256").asText())
            .put("publicationMode",VERSION).put("approvalRequired",false).put("approvalBasis","GENERATION_COMPLETE_ONLY")
            .put("visualReviewEnforced",false);
        out.set("actionPlan",json.valueToTree(job.actionPlan()));out.set("seedReview",job.seedReview());
        var steps=out.putArray("steps");
        for(var step:job.steps()) {
            var item=steps.addObject().put("label",step.label()).put("resultSha256",StyledAutoApproval.digest(step.result(),json));
            if(step.qualityReport()!=null)item.put("warningReportSha256",StyledAutoApproval.digest(step.qualityReport(),json));
        }
        return out;
    }
    private static String prefix(StyledAssetStore.Job job){return job.dogId()+"/"+job.id()+"/native-32/";}
    private static boolean key(JsonNode value,String prefix){String key=value.asText();return key.startsWith(prefix) && !key.contains("..") && !key.contains("\\");}
    private static boolean sha(JsonNode value){return value.isString() && value.asText().matches("[a-f0-9]{64}");}
}
