package org.shelterconnect.api.asset;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.*;

class StyledGenerationPublicationTest {
    final JsonMapper json=new JsonMapper();final UUID dog=UUID.randomUUID(),id=UUID.randomUUID();
    final String sha="a".repeat(64);
    StyledAssetStore.Job pack() {
        var policy=json.valueToTree(StyledAssetPolicy.current(json,true));((ObjectNode)policy).put("publicationMode",StyledGenerationPublication.VERSION);
        ((ObjectNode)policy).putObject("photoPreparation").put("status","READY").put("photoSha256",sha);
        var base=json.createObjectNode();var keys=base.putObject("keys");var hashes=base.putObject("hashes");
        for(String d:StyledSpriteCodec.DIRECTIONS){keys.put(d,dog+"/"+id+"/native-32/directions/"+d+".png");hashes.put(d,sha);}
        var steps=new ArrayList<StyledAssetStore.Step>();steps.add(new StyledAssetStore.Step("character","BASE",null,"SUCCEEDED",base,null,0,null));
        for(String a:List.of("IDLE","WALK","SIT"))for(String d:StyledSpriteCodec.DIRECTIONS) {
            var result=json.createObjectNode().put("key",dog+"/"+id+"/native-32/sheets/"+a+"-"+d+".png").put("sha256",sha)
                .put("frameSize",40).put("frameCount",9).put("motionSeedSha256",sha);var frames=result.putArray("frameHashes");for(int i=0;i<9;i++)frames.add(sha);
            steps.add(new StyledAssetStore.Step(a.toLowerCase(Locale.ROOT)+"-"+d,a,d,"SUCCEEDED",result,null,0,null));
        }
        return new StyledAssetStore.Job(id,dog,"REVIEW",null,StyledSpriteCodec.VERSION,steps,null,List.of("BASE","IDLE","WALK","SIT"),null,policy,null);
    }
    @Test void completedFilesAreReadyWithoutAQualityApprovalOrVisualReport() {
        var job=pack();assertThat(StyledAutoApproval.pack(job,json)).isFalse();
        assertThat(StyledGenerationPublication.seed(job)).isTrue();assertThat(StyledGenerationPublication.pack(job)).isTrue();
        var binding=StyledGenerationPublication.seedBinding(job,json,sha);
        assertThat(binding.path("approvalRequired").asBoolean(true)).isFalse();
        assertThat(binding.has("decision")).isFalse();
        var evidence=StyledGenerationPublication.delivery(job,json);
        assertThat(evidence.path("approvalBasis").asText()).isEqualTo("GENERATION_COMPLETE_ONLY");
        assertThat(evidence.path("approvalRequired").asBoolean(true)).isFalse();
        assertThat(evidence.path("visualReviewEnforced").asBoolean(true)).isFalse();
        assertThat(evidence.has("passed")).isFalse();
    }
    @Test void missingOrMalformedGeneratedFilesCannotBeDelivered() {
        var job=pack();((ObjectNode)job.steps().get(1).result()).put("frameCount",8);
        assertThat(StyledGenerationPublication.pack(job)).isFalse();
        job=pack();((ObjectNode)job.steps().getFirst().result().path("keys")).put("south","foreign/file.png");
        assertThat(StyledGenerationPublication.seed(job)).isFalse();
        job=pack();((ObjectNode)job.steps().get(1).result()).put("sha256","bad");
        assertThat(StyledGenerationPublication.pack(job)).isFalse();
        job=pack();((ObjectNode)job.steps().getFirst().result()).put("quarantined",true);
        assertThat(StyledGenerationPublication.pack(job)).isFalse();
    }
    @Test void manualAndStrictPolicyJobsKeepTheirExistingReviewPolicy() {
        var job=pack();((ObjectNode)job.qualityPolicy()).remove("publicationMode");
        assertThat(StyledGenerationPublication.enabled(job.qualityPolicy())).isFalse();
        ((ObjectNode)job.qualityPolicy()).put("publicationMode",StyledGenerationPublication.VERSION).remove("visualWarnings");
        assertThat(StyledGenerationPublication.enabled(job.qualityPolicy())).isFalse();
    }
}
